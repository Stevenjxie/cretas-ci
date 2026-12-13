package com.cretas.aims.ai.tool.impl.sop;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.OssConfig;
import com.cretas.aims.controller.SopController;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.sop.SopUploadResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.smartbi.AiAgentRule;
import com.cretas.aims.entity.smartbi.SkuComplexity;
import com.cretas.aims.event.SopUploadedEvent;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.smartbi.AiAgentRuleRepository;
import com.cretas.aims.repository.smartbi.SkuComplexityRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.OssService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.SopAgentOrchestrator;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.consent.ProcessSecretSampleFilter;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.impl.SopAgentOrchestratorImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.multipart.MultipartFile;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class SopUploadAnalysisContractTest {
    private static final String FACTORY = "F006";
    private static final String ROLE = "production_manager";
    private static final String STORAGE_URL = "https://media.example/F006/files/sop/upload";
    private static final String QUERY = "Signature=synthetic%2Bproof%3D&Expires=987654";
    private static final String READ_URL = STORAGE_URL + "?" + QUERY;
    private static final String PDF_TEXT = "步骤一 清洗原料\n步骤二 切分原料\n步骤三 装袋封口";
    private static final String STEPS = """
            {"steps":[{"name":"Wash"},{"name":"Cut"},{"name":"Pack"}],"metadata":{"productName":"Vegetables"}}
            """;
    private static final AuthenticatedActor UPLOADER =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, FACTORY, ROLE);

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final DashScopeClient model = mock(DashScopeClient.class);
    private final OssService oss = mock(OssService.class);
    private final AiAgentRuleRepository rules = mock(AiAgentRuleRepository.class);
    private final SkuComplexityRepository complexities = mock(SkuComplexityRepository.class);
    private final ChatCompletionResponse vision = mock(ChatCompletionResponse.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final SopParseDocumentTool parser = spy(new SopParseDocumentTool());
    private final SopAnalyzeComplexityTool analyzer = new SopAnalyzeComplexityTool();
    private SopController controller;
    private byte[] uploadedBytes;

    @BeforeEach
    void wireUploadFlow() throws Exception {
        SopAgentOrchestratorImpl orchestrator = new SopAgentOrchestratorImpl();
        PermissionService permissions = mock(PermissionService.class);
        UserRepository users = mock(UserRepository.class);
        ToolPermissionChain chain = mock(ToolPermissionChain.class);
        User user = new User();
        user.setId(UPLOADER.id());
        user.setFactoryId(FACTORY);
        user.setRoleCode(ROLE);
        user.setIsActive(true);
        when(users.findById(UPLOADER.id())).thenReturn(Optional.of(user));
        when(permissions.hasAnyPermission(user, SopAgentOrchestrator.UPLOAD_PERMISSION)).thenReturn(true);
        when(chain.denyReason(any(), eq(FACTORY), eq(ROLE), isNull(), anyMap())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(orchestrator, "objectMapper", mapper);
        ReflectionTestUtils.setField(orchestrator, "ruleRepository", rules);
        ReflectionTestUtils.setField(orchestrator, "toolRegistry", registry);
        ReflectionTestUtils.setField(orchestrator, "userRepository", users);
        ReflectionTestUtils.setField(orchestrator, "permissionService", permissions);
        ReflectionTestUtils.setField(orchestrator, "toolPermissionChain", chain);
        ReflectionTestUtils.setField(orchestrator, "writeGuardService", new WriteGuardService());

        SkuUpdateComplexityTool updater = new SkuUpdateComplexityTool();
        for (ToolExecutor tool : List.of(parser, analyzer, updater)) {
            ReflectionTestUtils.setField(tool, "objectMapper", mapper);
            when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        }
        ReflectionTestUtils.setField(parser, "dashScopeClient", model);
        ReflectionTestUtils.setField(parser, "dashScopeConfig", new DashScopeConfig());
        ReflectionTestUtils.setField(parser, "ossService", oss);
        ReflectionTestUtils.setField(analyzer, "dashScopeClient", model);
        ReflectionTestUtils.setField(updater, "skuComplexityRepository", complexities);
        ReflectionTestUtils.setField(updater, "eventPublisher", mock(ApplicationEventPublisher.class));
        when(complexities.save(any(SkuComplexity.class))).thenAnswer(call -> call.getArgument(0));
        when(model.chatCompletionForSopVision(eq(FACTORY), any())).thenReturn(vision);
        when(vision.getContent()).thenReturn(STEPS);
        when(model.chat(anyString(), anyString()))
                .thenReturn("{\"level\":2,\"reason\":\"Three steps\",\"stepCount\":3}");

        OssConfig config = mock(OssConfig.class);
        when(config.getAccessKeyId()).thenReturn("test-fixture");
        when(oss.isAvailable()).thenReturn(true);
        when(oss.uploadFile(any(), eq("sop"), eq(FACTORY))).thenAnswer(call -> {
            uploadedBytes = call.<MultipartFile>getArgument(0).getBytes();
            return STORAGE_URL;
        });
        when(oss.signBusinessRead(FACTORY, STORAGE_URL, "files/sop", "images/sop")).thenReturn(READ_URL);
        doAnswer(call -> new ByteArrayInputStream(uploadedBytes)).when(parser).openPdfStream(READ_URL);
        // Run the subscriber inline to make both paths observable in the same request.
        controller = new SopController(event -> orchestrator.handleSopUpload((SopUploadedEvent) event),
                config, oss, orchestrator);
    }

    @ParameterizedTest
    @CsvSource({"image/png,sop.png", "application/pdf,sop.pdf"})
    void signedVisionUploadRunsAllThreeStepsAndSavesOnce(String mime, String name) throws Exception {
        SopUploadResponse response = upload(mime, name, true);
        assertThat(response.getAnalysisResult().getSuccess()).isTrue();
        assertThat(parseOutput(response).path("stepCount").asInt()).isEqualTo(3);
        assertThat(parseOutput(response).path("content").asText()).contains("Wash", "Cut", "Pack", "Vegetables");
        verify(model).chatCompletionForSopVision(eq(FACTORY), any());
        verify(model).chat(anyString(), contains("Pack"));
        verify(complexities).save(argThat(sku -> sku.getFactoryId().equals(FACTORY)
                && sku.getSkuCode().equals("SKU1") && sku.getComplexityLevel() == 2 && sku.getStepCount() == 3));
    }

    @Test
    void signedTwoPageScanSendsBothRenderedImagesInPageOrder() throws Exception {
        var response = uploadPdf(PdfFixtures.scan(2));

        assertThat(response.getData().getAnalysisResult().getSuccess()).isTrue();
        assertThat(parseOutput(response.getData()).path("warning").isMissingNode()).isTrue();
        var images = capturedImages();
        assertThat(images).hasSize(2);
        var firstPage = new Color(images.get(0).getRGB(8, 8));
        var secondPage = new Color(images.get(1).getRGB(8, 8));
        assertThat(firstPage.getRed()).isGreaterThan(240);
        assertThat(firstPage.getBlue()).isLessThan(20);
        assertThat(secondPage.getBlue()).isGreaterThan(240);
        assertThat(secondPage.getRed()).isLessThan(20);
        verify(parser).openPdfStream(READ_URL);
        verify(complexities).save(any());
    }

    @Test
    void selectablePageNumberDoesNotSuppressScanOcr() throws Exception {
        var response = uploadPdf(PdfFixtures.scan(1, true));

        assertThat(response.getData().getAnalysisResult().getSuccess()).isTrue();
        assertThat(capturedImages()).hasSize(1);
        verify(complexities).save(any());
    }

    @ParameterizedTest
    @CsvSource({"unmanaged.pdf, PDF", "unmanaged.xlsx, XLSX", "unmanaged.png, IMAGE"})
    void manualAnalysisRequiresAnApprovedStorageReferenceForEveryFileType(String stored, String fileType) throws Exception {
        when(oss.signBusinessRead(FACTORY, stored, "files/sop", "images/sop"))
                .thenThrow(new BusinessException(404, "SOP object not found"));
        var args = Map.of("fileUrl", stored, "fileType", fileType, "forceOcr", true);
        var call = ToolCall.builder().id("forced-ocr").function(ToolCall.FunctionCall.builder()
                .name(parser.getToolName()).arguments(mapper.writeValueAsString(args)).build()).build();

        String result = parser.execute(call, Map.of("factoryId", FACTORY, "userId", UPLOADER.id()));

        assertThat(mapper.readTree(result).path("success").asBoolean()).isFalse();
        verify(oss).signBusinessRead(FACTORY, stored, "files/sop", "images/sop");
        verify(parser, never()).openPdfStream(anyString());
        verifyNoInteractions(model, complexities);
    }

    @Test
    void defaultLimitSendsOnlyFirstFiveOfSixPages() throws Exception {
        var response = uploadPdf(PdfFixtures.scan(6));

        assertThat(response.getData().getAnalysisResult().getSuccess()).isTrue();
        assertThat(capturedImages()).hasSize(5);
        assertThat(response.getMessage()).contains("前 5 页", "共 6 页", "SKU 复杂度未更新");
        verifyNoInteractions(complexities);
    }

    @Test
    void cannotConfigureAnUnboundedOcrPageCount() {
        assertThatThrownBy(() -> parser.setPdfOcrMaxPages(11))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reportsVisionUnavailabilitySeparatelyFromAnUnreadableScan() {
        when(vision.hasError()).thenReturn(true);
        assertPdfFailure(PdfFixtures.scan(1), "视觉分析服务暂时不可用", 503);
        verifyNoInteractions(complexities);
    }

    @ParameterizedTest
    @CsvSource({
            "zh-CN,前 1 页,共 2 页",
            "en-US,first 1 of 2,were analyzed",
            "it-IT,pagine iniziali,1 su 2"
    })
    void configuredLimitReportsPartialAnalysisInRequestLanguage(String language, String pages, String total)
            throws Exception {
        parser.setPdfOcrMaxPages(1);

        try (var ignored = RequestLocaleContext.bind(language)) {
            var response = uploadPdf(PdfFixtures.scan(2));
            assertThat(response.getData().getAnalysisResult().getSuccess()).isTrue();
            assertThat(response.getMessage()).contains(pages, total);
            assertThat(parseOutput(response.getData()).path("warning").asText()).isEqualTo(response.getMessage());
        }
        assertThat(capturedImages()).hasSize(1);
    }

    @Test
    void realTextPdfUsesTextExtractionWithoutVision() {
        when(model.chat(contains("文档解析专家"), contains(PdfFixtures.TEXT))).thenReturn(STEPS);

        var response = uploadPdf(PdfFixtures.text());

        assertThat(response.getData().getAnalysisResult().getSuccess()).isTrue();
        var parsed = parseOutput(response.getData());
        assertThat(parsed.path("content").asText().strip()).isEqualTo(PdfFixtures.TEXT);
        assertThat(parsed.path("parseMethod").asText()).isEqualTo("PDFBox文本提取");
        verify(model).chat(contains("文档解析专家"), contains(PdfFixtures.TEXT));
        verify(model, never()).chatCompletionForSopVision(anyString(), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "zh-CN|无法读取 SOP PDF|已加密|20 MiB 的分析上限|无法将 SOP PDF 页面转为图片",
            "en-US|could not be read|is encrypted|20 MiB analysis limit|could not be rendered",
            "it-IT|Impossibile leggere il PDF|è crittografato|limite di 20 MiB|Impossibile convertire in immagini"
    })
    void unreadablePdfsReturnSpecificLocalizedReasons(
            String language, String damaged, String encrypted, String oversized, String renderFailed) {
        try (var ignored = RequestLocaleContext.bind(language)) {
            assertPdfFailure(new byte[]{1, 2, 3}, damaged, 422);
            assertPdfFailure(PdfFixtures.encrypted("fixture-user"), encrypted, 422);
            assertPdfFailure(PdfFixtures.encrypted(""), encrypted, 422);
            assertPdfFailure(new byte[20 * 1024 * 1024 + 1], oversized, 413);
            assertPdfFailure(PdfFixtures.invalidPage(), renderFailed, 422);
        }
        verifyNoInteractions(model, complexities);
    }

    private void assertPdfFailure(byte[] bytes, String reason, int code) {
        var response = uploadPdf(bytes);
        var data = response.getData();

        assertThat(response.getMessage()).contains(reason).doesNotContain("SOP文档上传成功");
        assertThat(data.getFileUrl()).isEqualTo(STORAGE_URL);
        assertThat(data.getParseStatus()).isEqualTo("FAILED");
        assertThat(data.getAnalysisResult().getSuccess()).isFalse();
        assertThat(data.getAnalysisResult().getErrorMessage()).contains(reason);
        assertThat(mapper.valueToTree(data.getAnalysisResultMap()).at("/lastResult/errorCode").asInt())
                .isEqualTo(code);
    }

    private List<BufferedImage> capturedImages() throws Exception {
        var request = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        verify(model).chatCompletionForSopVision(eq(FACTORY), request.capture());
        assertThat(request.getValue().getModel()).isEqualTo(new DashScopeConfig().getVisionModel());
        String payload = mapper.writeValueAsString(request.getValue().getMessages());
        assertThat(payload).doesNotContain(READ_URL, STORAGE_URL, "synthetic");
        var parts = mapper.readTree(payload).get(0).get("content");
        List<BufferedImage> images = new ArrayList<>();
        for (JsonNode part : parts) {
            if ("image_url".equals(part.path("type").asText())) {
                String url = part.at("/image_url/url").asText();
                String prefix = "data:image/jpeg;base64,";
                assertThat(url).startsWith(prefix);
                byte[] jpeg = Base64.getDecoder().decode(url.substring(prefix.length()));
                var image = ImageIO.read(new ByteArrayInputStream(jpeg));
                assertThat(image).isNotNull();
                images.add(image);
            }
        }
        return images;
    }

    private ApiResponse<SopUploadResponse> uploadPdf(byte[] bytes) {
        return uploadResponse("application/pdf", "sop.pdf", true, UPLOADER, bytes);
    }

    @Test
    void echoedReadCredentialsAreRemovedFromOutputNextModelAndLogs(CapturedOutput logs) throws Exception {
        String encodedUrl = URLEncoder.encode(READ_URL, StandardCharsets.UTF_8);
        String encodedQuery = URLEncoder.encode(QUERY, StandardCharsets.UTF_8);
        String decodedQuery = "Signature=synthetic+proof=&Expires=987654";
        String mixedEncoding = "Sign%61ture%3Dsynthe%74ic%2bproof%3d&Exp%69res=98%37654";
        when(vision.getContent()).thenReturn(mapper.writeValueAsString(Map.of(
                "steps", List.of(Map.of("name", "Wash", "description", READ_URL + " " + encodedUrl)),
                "metadata", Map.of("notes", List.of(QUERY, encodedQuery, decodedQuery, "synthetic+proof=", mixedEncoding)))));

        SopUploadResponse response = upload("image/png", "sop.png", true);

        assertThat(response.getDisplayUrl()).isEqualTo(READ_URL);
        assertThat(response.getDisplayError()).isNull();
        assertThat(response.getAnalysisResult().getSuccess()).isTrue();
        assertThat(parseOutput(response).toString()).contains("Wash")
                .doesNotContain("synthetic", QUERY, encodedUrl, encodedQuery, decodedQuery, mixedEncoding);
        ObjectNode uploadFields = mapper.valueToTree(response);
        uploadFields.remove("displayUrl");
        assertThat(uploadFields.toString()).contains(STORAGE_URL)
                .doesNotContain("synthetic", "987654", mixedEncoding);
        var prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(model).chat(anyString(), prompt.capture());
        assertThat(prompt.getValue()).contains("Wash").doesNotContain("synthetic", "987654", mixedEncoding);
        assertThat(logs.getAll()).contains("sop_parse_document", "sku_update_complexity")
                .doesNotContain("synthetic", "987654", mixedEncoding);
    }

    @Test
    void signingFailureReturnsReadableDisplayError(CapturedOutput logs) {
        String message = "附件暂时打不开，请重试。";
        when(oss.signBusinessRead(FACTORY, STORAGE_URL, "files/sop", "images/sop"))
                .thenThrow(new BusinessException(503, message));

        SopUploadResponse response = upload("image/png", "sop.png", true);

        assertThat(response.getFileUrl()).isEqualTo(STORAGE_URL);
        assertThat(response.getDisplayUrl()).isNull();
        assertThat(response.getDisplayError()).isEqualTo(message);
        assertThat(logs.getAll()).doesNotContain(QUERY);
    }

    @Test
    void signedTextPdfUsesRulesWhenRedactionIsRefused() throws Exception {
        doReturn(PDF_TEXT).when(parser).extractPdfText(any());
        var protectedProducts = mock(ProcessSecretSampleFilter.class);
        when(protectedProducts.protectedProductNames(FACTORY)).thenThrow(new IllegalStateException("lookup failed"));
        var guard = new LlmEgressGuard(mapper, protectedProducts);
        ReflectionTestUtils.setField(parser, "llmEgressGuard", guard);
        ReflectionTestUtils.setField(analyzer, "llmEgressGuard", guard);

        SopUploadResponse response = upload("application/pdf", "sop.pdf", true);

        assertRuleAnalysisFromPdfText(response);
        assertThat(parseOutput(response).path("parseMethod").asText()).contains("未发给AI");
        verifyNoInteractions(model);
    }

    @Test
    void signedTextPdfUsesRulesWhenAiCallsFail() throws Exception {
        doReturn(PDF_TEXT).when(parser).extractPdfText(any());
        when(model.chat(anyString(), anyString())).thenThrow(new IllegalStateException("AI unavailable"));

        SopUploadResponse response = upload("application/pdf", "sop.pdf", true);

        assertRuleAnalysisFromPdfText(response);
        assertThat(parseOutput(response).path("parseMethod").asText()).contains("AI解析失败");
        verify(model).chat(contains("文档解析专家"), contains(PDF_TEXT));
        verify(model).chat(contains("复杂度分析专家"), contains(PDF_TEXT));
        verifyNoMoreInteractions(model);
    }

    @Test
    void signedTextPdfKeepsExtractedTextAndUsesModelSteps() throws Exception {
        doReturn(PDF_TEXT).when(parser).extractPdfText(any());
        when(model.chat(contains("文档解析专家"), contains(PDF_TEXT))).thenReturn(STEPS);

        ApiResponse<SopUploadResponse> upload = uploadResponse("application/pdf", "sop.pdf", true, UPLOADER);
        assertThat(upload.getSuccess()).isTrue();
        assertThat(upload.getMessage()).isEqualTo("SOP文档上传成功");
        assertThat(upload.getActionHint()).isNull();
        SopUploadResponse response = upload.getData();

        assertThat(response.getAnalysisResult().getSuccess()).isTrue();
        assertThat(parseOutput(response).path("content").asText()).isEqualTo(PDF_TEXT);
        assertThat(parseOutput(response).path("steps").findValuesAsText("name"))
                .containsExactly("Wash", "Cut", "Pack");
        verify(model).chat(contains("复杂度分析专家"), argThat(prompt -> prompt.contains(PDF_TEXT) && prompt.contains("Pack")));
        verify(complexities).save(argThat(sku -> sku.getStepCount() == 3));
    }

    @Test
    void signedTextPdfWithNonJsonModelReplyStillUsesExtractedText() throws Exception {
        doReturn(PDF_TEXT).when(parser).extractPdfText(any());
        when(model.chat(contains("文档解析专家"), contains(PDF_TEXT))).thenReturn("Unreadable " + READ_URL);
        when(model.chat(contains("复杂度分析专家"), anyString())).thenThrow(new IllegalStateException("AI unavailable"));

        SopUploadResponse response = upload("application/pdf", "sop.pdf", true);

        assertRuleAnalysisFromPdfText(response);
        assertThat(response.getAnalysisResultMap().toString()).doesNotContain(QUERY);
    }

    @Test
    void signedTextPdfScrubsReadLinkBeforeParsingAndComplexityAnalysis(CapturedOutput logs) throws Exception {
        String body = PDF_TEXT + "\n操作前确认工作台清洁，检查包装材料和封口设备。完成后按批次记录原料和成品数量。\n参考链接：";
        String encodedUrl = URLEncoder.encode(READ_URL, StandardCharsets.UTF_8);
        doReturn(body + READ_URL + "\n" + encodedUrl).when(parser).extractPdfText(any());
        when(model.chat(contains("文档解析专家"), anyString())).thenReturn(STEPS);

        SopUploadResponse response = upload("application/pdf", "sop.pdf", true);

        assertThat(response.getAnalysisResult().getSuccess()).isTrue();
        assertThat(parseOutput(response).path("content").asText()).isEqualTo(body + "\n");
        var prompt = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(model, times(2)).chat(anyString(), prompt.capture());
        assertThat(prompt.getAllValues()).allSatisfy(text -> assertThat(text).contains(body)
                .doesNotContain(READ_URL, encodedUrl, "synthetic", "987654"));
        assertThat(logs.getAll()).doesNotContain(READ_URL, encodedUrl, "synthetic", "987654");
    }

    private void assertRuleAnalysisFromPdfText(SopUploadResponse response) {
        assertThat(response.getAnalysisResult().getSuccess()).isTrue();
        assertThat(parseOutput(response).path("content").asText()).isEqualTo(PDF_TEXT);
        assertThat(parseOutput(response).path("steps").isEmpty()).isTrue();
        JsonNode outputs = mapper.valueToTree(response.getAnalysisResultMap());
        assertThat(outputs.at("/outputs/complexityResult/data/reason").asText()).contains("基于3个步骤");
        verify(complexities).save(argThat(sku -> sku.getFactoryId().equals(FACTORY)
                && sku.getSkuCode().equals("SKU1") && sku.getComplexityLevel() == 1 && sku.getStepCount() == 3));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "zh-CN|文件已保存，但没识别出可分析内容|请上传清晰的文字版 PDF 或图片后重试。",
            "en-US|The file was saved but no usable content was recognized.|Upload a PDF with selectable text or a clear image and try again.",
            "it-IT|Il file è stato salvato ma non è stato riconosciuto alcun contenuto analizzabile.|Carica un PDF con testo selezionabile o una foto leggibile e riprova."
    })
    void uploadReportsSavedFileSeparatelyFromUnrecognizedContent(String language, String message, String hint) {
        when(vision.getContent()).thenReturn("Unable to read");
        try (var ignored = RequestLocaleContext.bind(language)) {
            var response = uploadResponse("image/png", "blank.png", true, UPLOADER);
            assertThat(response.getMessage()).contains(message, hint);
            assertThat(response.getSuccess()).isTrue();
            assertThat(response.getActionHint()).isEqualTo(hint);
            assertThat(response.getData().getParseStatus()).isEqualTo("FAILED");
            assertThat(response.getData().getFileUrl()).isEqualTo(STORAGE_URL);
            assertThat(response.getData().getAnalysisResult().getSuccess()).isFalse();
        }
        verifyNoInteractions(complexities);
    }

    @Test
    void signedNonJsonIsAReadableParseFailure(CapturedOutput logs) {
        when(vision.getContent()).thenReturn("Unable to read " + READ_URL);

        SopUploadResponse response = upload("image/png", "sop.png", true);

        assertThat(response.getAnalysisResult().getSuccess()).isFalse();
        assertThat(response.getAnalysisResultMap()).containsEntry("failedStep", "sop_parse_document");
        assertThat(response.getAnalysisResult().getErrorMessage()).contains("识别", "图片");
        assertThat(response.getAnalysisResultMap().toString()).doesNotContain("synthetic");
        assertThat(logs.getAll()).doesNotContain("synthetic");
        verify(model, never()).chat(anyString(), anyString());
        verifyNoInteractions(complexities);
    }

    @Test
    void unsignedVisionKeepsLegacyContent() throws Exception {
        when(oss.signBusinessRead(FACTORY, STORAGE_URL, "files/sop", "images/sop")).thenReturn(STORAGE_URL);
        String original = "OCR prefix " + STEPS;
        when(vision.getContent()).thenReturn(original);

        SopUploadResponse response = upload("image/png", "sop.png", true);

        assertThat(response.getAnalysisResult().getSuccess()).isTrue();
        assertThat(parseOutput(response).path("content").asText()).isEqualTo(original);
    }

    @Test
    void encodedReadLinkIsNotReflectedByManualAnalysisOrDirectTool(CapturedOutput logs) throws Exception {
        String encodedLink = URLEncoder.encode(READ_URL, StandardCharsets.UTF_8);
        var args = Map.of("fileUrl", encodedLink, "fileType", "IMAGE", "skuCode", "SKU1");

        assertThatThrownBy(() -> controller.analyzeSop(FACTORY, args))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("链接格式无效")
                .hasMessageNotContaining("synthetic");

        ToolCall call = ToolCall.builder().id("encoded-read-link").function(ToolCall.FunctionCall.builder()
                .name(parser.getToolName()).arguments(mapper.writeValueAsString(args)).build()).build();
        String result = parser.execute(call, Map.of("factoryId", FACTORY, "userId", UPLOADER.id()));

        assertThat(mapper.readTree(result).path("success").asBoolean()).isFalse();
        assertThat(result).contains("链接格式无效").doesNotContain("synthetic", encodedLink);
        assertThat(logs.getAll()).doesNotContain("synthetic", encodedLink);
        verifyNoInteractions(model, complexities);
    }

    @ParameterizedTest
    @CsvSource({"zh-CN,分析 SOP 复杂度,文档内容", "en-US,Analyze SOP complexity,document content",
            "it-IT,Analisi della complessità della SOP,contenuto del documento"})
    void missingParameterFailureNamesStepAndInputInRequestLanguage(String language, String step, String input)
            throws Exception {
        SopParseDocumentTool emptyParser = mock(SopParseDocumentTool.class);
        when(emptyParser.getToolName()).thenReturn("sop_parse_document");
        when(emptyParser.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(emptyParser.execute(any(), anyMap())).thenReturn("{\"success\":true,\"data\":{\"steps\":[]}}");
        when(registry.getExecutor("sop_parse_document")).thenReturn(Optional.of(emptyParser));

        try (var ignored = RequestLocaleContext.bind(language)) {
            SopUploadResponse response = upload("image/png", "sop.png", true);
            assertThat(response.getAnalysisResult().getErrorMessage()).contains(step, input)
                    .doesNotContain("SopAnalyzeComplexityTool");
        }
        verifyNoInteractions(complexities);
    }

    @Test
    void asyncDefaultRunsOnceWhenSynchronousAnalysisIsDisabled() {
        SopUploadResponse response = upload("image/png", "sop.png", false);

        assertThat(response.getAnalysisResult()).isNull();
        verify(model).chatCompletionForSopVision(eq(FACTORY), any());
        verify(complexities).save(any());
    }

    @Test
    void asyncCustomRuleStillRunsWhenSynchronousAnalysisIsDisabled() throws Exception {
        AiAgentRule custom = new AiAgentRule();
        custom.setToolChainConfig("""
                {"tools":[{"toolName":"sop_parse_document","paramsMapping":{"fileUrl":"#{fileUrl}"}}]}
                """);
        when(rules.findByFactoryIdAndTriggerTypeAndIsActiveTrue(FACTORY, AiAgentRule.TRIGGER_SOP_UPLOAD))
                .thenReturn(List.of(custom));

        assertThat(upload("image/png", "sop.png", false).getAnalysisResult()).isNull();
        verify(model).chatCompletionForSopVision(eq(FACTORY), any());
        verify(model, never()).chat(anyString(), anyString());
        verifyNoInteractions(complexities);
    }

    @Test
    void uploaderFromAnotherFactoryCannotAnalyzeOrWrite() {
        var otherFactory = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, UPLOADER.id(), "F999", ROLE);
        SopUploadResponse response = upload("image/png", "sop.png", true, otherFactory);

        assertThat(response.getAnalysisResult().getSuccess()).isFalse();
        assertThat(response.getAnalysisResult().getErrorMessage()).contains("本厂用户");
        verifyNoInteractions(model, complexities);
    }

    private SopUploadResponse upload(String mime, String name, boolean autoAnalyze) {
        return upload(mime, name, autoAnalyze, UPLOADER);
    }

    private SopUploadResponse upload(String mime, String name, boolean autoAnalyze, AuthenticatedActor actor) {
        return uploadResponse(mime, name, autoAnalyze, actor).getData();
    }

    private ApiResponse<SopUploadResponse> uploadResponse(
            String mime, String name, boolean autoAnalyze, AuthenticatedActor actor) {
        byte[] bytes = "application/pdf".equals(mime) ? PdfFixtures.scan(1) : new byte[]{1};
        return uploadResponse(mime, name, autoAnalyze, actor, bytes);
    }

    private ApiResponse<SopUploadResponse> uploadResponse(
            String mime, String name, boolean autoAnalyze, AuthenticatedActor actor, byte[] bytes) {
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        return controller.uploadSop(FACTORY, new MockMultipartFile("file", name, mime, bytes),
                "SKU1", null, autoAnalyze, request);
    }

    private com.fasterxml.jackson.databind.JsonNode parseOutput(SopUploadResponse response) {
        return mapper.valueToTree(response.getAnalysisResultMap()).at("/outputs/parseResult/data");
    }

    private static final class PdfFixtures {
        static final String TEXT = "Step 1: Wash. Step 2: Cut. Step 3: Pack.";

        private PdfFixtures() {}

        static byte[] scan(int pages) {
            return scan(pages, false);
        }

        static byte[] scan(int pages, boolean pageNumber) {
            return write(document -> {
                for (int i = 0; i < pages; i++) {
                    PDPage page = new PDPage(new PDRectangle(120, 100));
                    document.addPage(page);
                    BufferedImage raster = new BufferedImage(120, 100, BufferedImage.TYPE_INT_RGB);
                    var graphics = raster.createGraphics();
                    try {
                        graphics.setColor(i % 2 == 0 ? Color.RED : Color.BLUE);
                        graphics.fillRect(0, 0, raster.getWidth(), raster.getHeight());
                    } finally {
                        graphics.dispose();
                    }
                    try (var drawing = new PDPageContentStream(document, page)) {
                        drawing.drawImage(LosslessFactory.createFromImage(document, raster), 0, 0);
                        if (pageNumber) {
                            drawing.beginText();
                            drawing.setFont(PDType1Font.HELVETICA, 12);
                            drawing.newLineAtOffset(50, 50);
                            drawing.showText("1");
                            drawing.endText();
                        }
                    }
                }
            });
        }

        static byte[] text() {
            return write(document -> {
                PDPage page = new PDPage();
                document.addPage(page);
                try (var drawing = new PDPageContentStream(document, page)) {
                    drawing.beginText();
                    drawing.setFont(PDType1Font.HELVETICA, 12);
                    drawing.newLineAtOffset(50, 700);
                    drawing.showText(TEXT);
                    drawing.endText();
                }
            });
        }

        static byte[] encrypted(String password) {
            return write(document -> {
                document.addPage(new PDPage());
                document.protect(new StandardProtectionPolicy("fixture-owner", password, new AccessPermission()));
            });
        }

        static byte[] invalidPage() {
            return write(document -> document.addPage(new PDPage(new PDRectangle(0, 100))));
        }

        private static byte[] write(PdfContent content) {
            try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
                content.addTo(document);
                document.save(bytes);
                return bytes.toByteArray();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @FunctionalInterface
        private interface PdfContent {
            void addTo(PDDocument document) throws IOException;
        }
    }
}
