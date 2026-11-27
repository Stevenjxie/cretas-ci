package com.cretas.aims.ai.tool.impl.sop;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.ai.dto.ChatCompletionRequest;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.event.SopUploadedEvent;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.OssService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.consent.ProcessSecretSampleFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * SOP 文档: 正文里的负责人、公司名、电话、本厂工艺保密产品名不发给模型, 结构化结果里换回真名。
 * 走真实入口 {@code tool.execute} (用 PDF 夹具和已提取的正文隔离模型脱敏流程)。
 */
class SopEgressRedactionTest {

    private static final String FACTORY = "F006";
    private static final String SOP = "秘制酱牛肉 卤制 SOP\n负责人：赵铁柱 13912345678\n供货单位 华东冷链商贸有限公司\n"
            + "第一步 解冻 2 小时; 第二步 卤制 40 分钟";

    private final ObjectMapper mapper = new ObjectMapper();
    private DashScopeClient llm;
    private ProcessSecretSampleFilter processSecret;

    @BeforeEach
    void setUp() {
        llm = mock(DashScopeClient.class);
        processSecret = mock(ProcessSecretSampleFilter.class);
        when(processSecret.protectedProductNames(FACTORY)).thenReturn(Set.of("秘制酱牛肉"));
    }

    private void wire(Object tool) {
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "dashScopeClient", llm);
        ReflectionTestUtils.setField(tool, "llmEgressGuard", new LlmEgressGuard(mapper, processSecret));
    }

    private static ToolCall call(String name, Map<String, Object> args) throws Exception {
        return ToolCall.builder().id("c1").function(ToolCall.FunctionCall.builder().name(name)
                .arguments(new ObjectMapper().writeValueAsString(args)).build()).build();
    }

    private static ByteArrayInputStream pdfStream() throws IOException {
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            document.addPage(new PDPage());
            document.save(bytes);
            return new ByteArrayInputStream(bytes.toByteArray());
        }
    }

    private void wirePdfRead(SopParseDocumentTool tool) throws IOException {
        wire(tool);
        OssService oss = mock(OssService.class);
        ReflectionTestUtils.setField(tool, "ossService", oss);
        String url = "https://oss.example/sop.pdf";
        String signed = url + "?test-signature=temporary";
        when(oss.signBusinessRead(FACTORY, url, "files/sop", "images/sop")).thenReturn(signed);
        doReturn(pdfStream()).when(tool).openPdfStream(signed);
    }

    @Test
    void pdfTextIsRedactedBeforeStructuringAndTheStepsShowRealNames() throws Exception {
        SopParseDocumentTool tool = spy(new SopParseDocumentTool());
        wirePdfRead(tool);
        doReturn(SOP).when(tool).extractPdfText(any());
        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        when(llm.chat(anyString(), sent.capture())).thenAnswer(inv -> {
            String p = inv.getArgument(1);
            String product = p.replaceAll("(?s).*?(\\[保密产品[A-Z]+]).*", "$1");
            return "{\"steps\":[{\"name\":\"卤制\",\"description\":\"" + product + " 卤制 40 分钟\"}],"
                    + "\"metadata\":{\"productName\":\"" + product + "\"}}";
        });

        String out = tool.execute(call(tool.getToolName(), Map.of("fileUrl", "https://oss.example/sop.pdf",
                "fileType", "PDF")), Map.of("factoryId", FACTORY, "userId", 1L));

        assertThat(sent.getValue()).doesNotContain("秘制酱牛肉", "赵铁柱", "13912345678", "华东冷链").contains("卤制 40 分钟");
        assertThat(out).contains("秘制酱牛肉 卤制 40 分钟").doesNotContain("[保密产品");
    }

    @Test
    void pdfTextIsNotSentWhenSecretLookupFails() throws Exception {
        when(processSecret.protectedProductNames(FACTORY)).thenThrow(new IllegalStateException("db down"));
        SopParseDocumentTool tool = spy(new SopParseDocumentTool());
        wirePdfRead(tool);
        doReturn(SOP).when(tool).extractPdfText(any());

        String out = tool.execute(call(tool.getToolName(), Map.of("fileUrl", "https://oss.example/sop.pdf",
                "fileType", "PDF")), Map.of("factoryId", FACTORY, "userId", 1L));

        verify(llm, never()).chat(anyString(), anyString());
        assertThat(out).contains("未发给 AI");
    }

    @Test
    void onlyTheMatchingSopUploadEventSignsForVisionAndTheResultKeepsTheStorageValue() throws Exception {
        SopParseDocumentTool tool = new SopParseDocumentTool();
        wire(tool);
        OssService oss = mock(OssService.class);
        ReflectionTestUtils.setField(tool, "ossService", oss);
        ReflectionTestUtils.setField(tool, "dashScopeConfig", new DashScopeConfig());
        String stored = "https://media.example/F006/images/sop/example.webp";
        String signed = stored + "?test-signature=temporary";
        when(oss.signBusinessRead(FACTORY, stored, "files/sop", "images/sop")).thenReturn(signed);
        ChatCompletionResponse vision = mock(ChatCompletionResponse.class);
        String escaped = signed.replace("/", "\\/").replace("?", "\\u003f");
        when(vision.getContent()).thenReturn("{\"steps\":[{\"name\":\"Valid step\",\"description\":\"" + escaped
                + "\"}],\"metadata\":{\"fileUrl\":\"" + signed + "\",\"echo\":[\"" + escaped + "\"]}}");
        ArgumentCaptor<ChatCompletionRequest> sent = ArgumentCaptor.forClass(ChatCompletionRequest.class);
        when(llm.chatCompletionForSopVision(eq(FACTORY), sent.capture())).thenReturn(vision);
        SopUploadedEvent upload = new SopUploadedEvent(this, FACTORY, "S1", stored, "IMAGE",
                "SKU1", null, new com.cretas.aims.security.AuthenticatedActor(
                        com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 1L, FACTORY,
                        "production_manager"), "example.webp");

        String out = tool.execute(call(tool.getToolName(), Map.of("fileUrl", stored)),
                Map.of("factoryId", FACTORY, "userId", 1L, SopUploadedEvent.class.getName(), upload));

        assertThat(mapper.writeValueAsString(sent.getValue())).contains(signed);
        assertThat(out).contains(stored, "Valid step").doesNotContain("test-signature");
        verify(oss).signBusinessRead(FACTORY, stored, "files/sop", "images/sop");

        tool.execute(call(tool.getToolName(), Map.of("fileUrl", stored, "fileType", "IMAGE")),
                Map.of("factoryId", FACTORY, "userId", 1L, SopUploadedEvent.class.getName(), Map.of("fileUrl", stored)));
        assertThat(mapper.writeValueAsString(sent.getValue())).contains(stored).doesNotContain("test-signature");
        verifyNoMoreInteractions(oss);
    }

    @Test
    void asyncSopOcrDoesNotTreatPlatformUploaderAsAFactoryUserWithTheSameId() throws Exception {
        var tool = new SopParseDocumentTool();
        wire(tool);
        var oss = mock(OssService.class);
        ReflectionTestUtils.setField(tool, "ossService", oss);
        ReflectionTestUtils.setField(tool, "dashScopeConfig", new DashScopeConfig());
        String stored = "https://media.example/F006/images/sop/example.webp";
        when(oss.signBusinessRead(FACTORY, stored, "files/sop", "images/sop")).thenReturn(stored);
        try (var server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("{\"choices\":[{\"message\":{\"content\":\"{}\"}}]}"));
            var client = new PythonLLMClient(server.url("/").toString().replaceFirst("/$", ""),
                    new OkHttpClient(), mapper);
            ReflectionTestUtils.setField(client, "warehouseVisionInternalSecret", "sop-test-only");
            ReflectionTestUtils.setField(tool, "dashScopeClient", new DashScopeClient(client));
            var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 1L, "PLATFORM", "super_admin");
            var event = new SopUploadedEvent(this, FACTORY, "S1", stored, "IMAGE", "SKU1", null, platform, "sop.webp");
            for (String fileUrl : Set.of(stored, "https://media.example/F006/images/sop/configured.png")) {
                tool.execute(call(tool.getToolName(), Map.of("fileUrl", fileUrl, "fileType", "IMAGE")),
                        Map.of("factoryId", FACTORY, "userId", 1L, SopUploadedEvent.class.getName(), event));
            }
            assertThat(server.getRequestCount()).isZero();
        }
    }

    @Test
    void complexityAnalysisIsRedactedAndFallsBackToRulesWhenLookupFails() throws Exception {
        SopAnalyzeComplexityTool tool = new SopAnalyzeComplexityTool();
        wire(tool);
        ArgumentCaptor<String> sent = ArgumentCaptor.forClass(String.class);
        when(llm.chat(anyString(), sent.capture())).thenReturn("{\"level\":2,\"reason\":\"步骤少\",\"stepCount\":2}");

        tool.execute(call(tool.getToolName(), Map.of("sopContent", SOP)), Map.of("factoryId", FACTORY, "userId", 1L));

        assertThat(sent.getValue()).doesNotContain("秘制酱牛肉", "赵铁柱", "13912345678", "华东冷链");

        when(processSecret.protectedProductNames(FACTORY)).thenThrow(new IllegalStateException("db down"));
        llm = mock(DashScopeClient.class);
        ReflectionTestUtils.setField(tool, "dashScopeClient", llm);
        String out = tool.execute(call(tool.getToolName(), Map.of("sopContent", SOP)),
                Map.of("factoryId", FACTORY, "userId", 1L));

        verify(llm, never()).chat(anyString(), anyString());
        assertThat(out).contains("\"success\":true");
    }
}
