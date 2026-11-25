package com.cretas.aims.service.execution;

import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.conversation.ConversationContext;
import com.cretas.aims.dto.conversation.ConversationMessage;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.smartbi.enums.UploadStatus;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B355-S1A (第 2 轮): 上传表作为正常识别里的一个候选。入口是真实的 {@link UploadAnalysisEntryService}
 * (applies / verify / choseUpload / stream, SseStreamingService 在流入口的正常识别处按这几个方法调它);
 * 只替换最外层的库与 Python HTTP。
 */
@DisplayName("上传表分析入口: 开关 / 归属 / 识别结果 / 逐块转发 / 恰好一个终态")
class UploadAnalysisEntryServiceContractTest {

    private static final String FACTORY = "F006";
    private static final long UPLOAD_ID = 77L;
    private static final long USER = 1707L;
    private static final String ROLE = "factory_super_admin";
    private static final ObjectMapper JSON = new ObjectMapper();

    private ThresholdResolverService thresholds;
    private SmartBiPgExcelUploadRepository uploads;
    private PythonSmartBIClient smartBi;
    private UploadAnalysisEntryService entry;
    /** 对话记忆 (内存): getContext 返回当前消息表, addMessage 追加, 与生产同一份契约。 */
    private ConversationMemoryService memory;
    private final List<ConversationMessage> memoryMessages = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        thresholds = mock(ThresholdResolverService.class);
        when(thresholds.getString(eq(FACTORY), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), anyString()))
                .thenReturn("true");
        uploads = mock(SmartBiPgExcelUploadRepository.class);
        smartBi = mock(PythonSmartBIClient.class);
        ObjectProvider<SmartBiPgExcelUploadRepository> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(uploads);
        entry = new UploadAnalysisEntryService(thresholds, provider, smartBi);
        memory = mock(ConversationMemoryService.class);
        when(memory.getContext("s1")).thenAnswer(inv -> ConversationContext.builder()
                .sessionId("s1").factoryId(FACTORY).userId(USER).recentMessages(List.copyOf(memoryMessages)).build());
        doAnswer(inv -> { memoryMessages.add(inv.getArgument(1)); return null; }).when(memory).addMessage(eq("s1"), any());
        org.springframework.test.util.ReflectionTestUtils.setField(entry, "memory", memory);
        when(uploads.findById(UPLOAD_ID)).thenReturn(Optional.of(upload(FACTORY, UploadStatus.COMPLETED)));
    }

    private static SmartBiPgExcelUpload upload(String factory, UploadStatus status) {
        SmartBiPgExcelUpload u = new SmartBiPgExcelUpload();
        u.setId(UPLOAD_ID);
        u.setFactoryId(factory);
        u.setUploadStatus(status);
        u.setCreatedAt(LocalDateTime.now());
        return u;
    }

    private static IntentExecuteRequest.IntentExecuteRequestBuilder newContract() {
        return IntentExecuteRequest.builder().userInput("各产品的销售额占比")
                .contractVersion(1).uploadId(UPLOAD_ID).sourceScope("current_upload");
    }

    private static IntentMatchResult picked(String code, boolean confirm) {
        return IntentMatchResult.builder().userInput("q").confidence(0.9)
                .bestMatch(AIIntentConfig.builder().intentCode(code).build())
                .requiresConfirmation(confirm).build();
    }

    private static PythonSmartBIClient.GeneralAnalysisStreamEvent ev(String name, JsonNode data) {
        return new PythonSmartBIClient.GeneralAnalysisStreamEvent(name, data);
    }

    private void upstream(List<PythonSmartBIClient.GeneralAnalysisStreamEvent> events) throws IOException {
        doAnswer(call -> {
            PythonSmartBIClient.GeneralAnalysisEventConsumer consumer = call.getArgument(4);
            for (PythonSmartBIClient.GeneralAnalysisStreamEvent e : events) {
                consumer.onEvent(e);
            }
            return null;
        }).when(smartBi).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
    }

    // ---------- 开关 / 契约版本 / 伪造 intentCode ----------

    @Test
    @DisplayName("旧客户端(无契约字段) / 开关关 / system 来源 / 带 intentCode: 都不进新入口")
    void legacyAndDisabledAndForgedIntentCodeDoNotApply() {
        assertThat(entry.applies(FACTORY, IntentExecuteRequest.builder().userInput("x").build())).isFalse();
        assertThat(entry.applies(FACTORY, newContract().sourceScope("system").build())).isFalse();
        assertThat(entry.applies(FACTORY, newContract().intentCode("UPLOAD_ANALYSIS").build())).isFalse();
        when(thresholds.getString(eq(FACTORY), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), anyString()))
                .thenReturn("false");
        assertThat(entry.applies(FACTORY, newContract().build())).isFalse();
        when(thresholds.getString(eq(FACTORY), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), anyString()))
                .thenReturn("true");
        assertThat(entry.applies(FACTORY, newContract().build())).isTrue();   // 阳性对照
    }

    @Test
    @DisplayName("开关读取失败按关闭处理")
    void thresholdFailureMeansOff() {
        when(thresholds.getString(eq(FACTORY), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), anyString()))
                .thenThrow(new IllegalStateException("db down"));
        assertThat(entry.applies(FACTORY, newContract().build())).isFalse();
    }

    // ---------- 归属 / 状态 ----------

    @Test
    @DisplayName("他厂 / 不存在 / 没处理完的 uploadId: 同一句拒绝, 上传流 0 次")
    void crossFactoryMissingAndNotReadyAreDeniedIdentically() {
        when(uploads.findById(UPLOAD_ID)).thenReturn(Optional.of(upload("F999", UploadStatus.COMPLETED)));
        IntentExecuteResponse other = entry.verify(FACTORY, UPLOAD_ID).denial();
        when(uploads.findById(UPLOAD_ID)).thenReturn(Optional.empty());
        IntentExecuteResponse missing = entry.verify(FACTORY, UPLOAD_ID).denial();
        when(uploads.findById(UPLOAD_ID)).thenReturn(Optional.of(upload(FACTORY, UploadStatus.FAILED)));
        IntentExecuteResponse notReady = entry.verify(FACTORY, UPLOAD_ID).denial();

        assertThat(other.getMetadata()).containsEntry("reasonCode", "UPLOAD_SOURCE_DENIED");
        assertThat(other.getMessage()).isEqualTo(missing.getMessage()).isEqualTo(notReady.getMessage());
        when(uploads.findById(UPLOAD_ID)).thenReturn(Optional.of(upload(FACTORY, UploadStatus.COMPLETED)));
        assertThat(entry.verify(FACTORY, UPLOAD_ID).ok()).isTrue();   // 阳性对照
        verifyNoInteractions(smartBi);
    }

    @Test
    @DisplayName("执行前再验一次归属: 识别后 uploadId 被换成他厂的表, 上传流 0 次")
    void streamReverifiesOwnership() {
        when(uploads.findById(UPLOAD_ID)).thenReturn(Optional.of(upload("F999", UploadStatus.COMPLETED)));
        IntentExecuteResponse r = entry.stream(FACTORY, newContract().build(), USER, ROLE, UPLOAD_ID, (e, d) -> { });
        assertThat(r.getMetadata()).containsEntry("reasonCode", "UPLOAD_SOURCE_DENIED");
        verifyNoInteractions(smartBi);
    }

    // ---------- 这一次识别结果 ----------

    @Test
    @DisplayName("只有「选了上传表且不先问」才执行上传流; 系统能力 / 先问 / 写意图 / 空结果都不是")
    void onlyAConfidentUploadPickExecutes() {
        assertThat(UploadAnalysisEntryService.choseUpload(picked("UPLOAD_ANALYSIS", false))).isTrue();
        assertThat(UploadAnalysisEntryService.choseUpload(picked("UPLOAD_ANALYSIS", true))).isFalse();
        assertThat(UploadAnalysisEntryService.choseUpload(picked("SALES_REPORT", false))).isFalse();
        assertThat(UploadAnalysisEntryService.choseUpload(picked("WORK_REPORT_SUBMIT", false))).isFalse();
        assertThat(UploadAnalysisEntryService.choseUpload(IntentMatchResult.empty("q"))).isFalse();
        assertThat(UploadAnalysisEntryService.choseUpload(null)).isFalse();
    }

    // ---------- 上传流: 逐块转发, 恰好一个终态 ----------

    @Test
    @DisplayName("逐块转发 status/chunk/charts 按到达顺序先到客户端, 图表保留在终态 resultData; 追问带历史; 身份是服务端已验身份")
    void forwardsChunksAndChartsThenOneTerminal() throws Exception {
        upstream(List.of(
                ev("status", TextNode.valueOf("正在分析")),
                ev("chunk", TextNode.valueOf("A 占 ")),
                ev("chunk", TextNode.valueOf("60%")),
                ev("charts", JSON.readTree("[{\"type\":\"pie\"}]")),
                ev("done", JSON.readTree("{\"success\":true,\"answer\":\"A 占 60%\",\"charts\":[{\"type\":\"pie\"}]}"))));
        List<String> seen = new ArrayList<>();
        memoryMessages.add(tagged("上一问同一张表", UPLOAD_ID));
        IntentExecuteRequest req = newContract().sessionId("s1").build();

        IntentExecuteResponse r = entry.stream(FACTORY, req, USER, ROLE, UPLOAD_ID, (e, d) -> seen.add(e));

        assertThat(seen).containsExactly("progress", "chunk", "chunk", "charts");   // 终态由调用方发
        assertThat(r.getStatus()).isEqualTo("COMPLETED");
        assertThat(r.getMessage()).isEqualTo("A 占 60%");
        assertThat(String.valueOf(r.getResultData())).contains("pie");
        ArgumentCaptor<PythonSmartBIClient.GeneralAnalysisCall> call =
                ArgumentCaptor.forClass(PythonSmartBIClient.GeneralAnalysisCall.class);
        verify(smartBi, times(1)).streamGeneralAnalysis(eq(FACTORY), eq(String.valueOf(USER)), eq(ROLE), call.capture(), any());
        assertThat(call.getValue().sheetId()).isEqualTo(String.valueOf(UPLOAD_ID));
        assertThat(call.getValue().uploadExplicitlySelected()).isTrue();
        assertThat(String.valueOf(call.getValue().context())).contains("上一问同一张表");
    }

    private static ConversationMessage tagged(String text, Long uploadId) {
        ConversationMessage m = ConversationMessage.user(text);
        if (uploadId != null) {
            m.setMetadata(Map.of("uploadId", uploadId));
        }
        return m;
    }

    private String historyOfLastCall() throws Exception {
        ArgumentCaptor<PythonSmartBIClient.GeneralAnalysisCall> call =
                ArgumentCaptor.forClass(PythonSmartBIClient.GeneralAnalysisCall.class);
        verify(smartBi, org.mockito.Mockito.atLeastOnce())
                .streamGeneralAnalysis(anyString(), anyString(), anyString(), call.capture(), any());
        return String.valueOf(call.getValue().context());
    }

    @Test
    @DisplayName("换表(阴性): 记在别的 uploadId 下的回合 / 没有记录的旧回合, 都不进这张表的分析历史")
    void historyOfAnotherUploadOrUnrecordedTurnsIsNotCarried() throws Exception {
        upstream(List.of(ev("done", JSON.readTree("{\"success\":true,\"answer\":\"ok\"}"))));
        memoryMessages.add(tagged("旧表的问题", 99L));
        memoryMessages.add(tagged("没有记录的旧回合", null));
        memoryMessages.add(tagged("本表的问题", UPLOAD_ID));   // 阳性对照: 同一张表的回合要带上, 否则下面两条阴性断言可能是恒真

        entry.stream(FACTORY, newContract().sessionId("s1").userInput("这张表怎么样").build(),
                USER, ROLE, UPLOAD_ID, (e, d) -> { });

        assertThat(historyOfLastCall()).contains("本表的问题").doesNotContain("旧表的问题").doesNotContain("没有记录的旧回合");
    }

    @Test
    @DisplayName("历史条目的序列化形状带整数 upload_id (Python _selected_upload_context 只认这个标记), 否则历史到不了模型")
    void historyEntriesCarryAnIntegerUploadIdMarker() throws Exception {
        upstream(List.of(ev("done", JSON.readTree("{\"success\":true,\"answer\":\"ok\"}"))));
        memoryMessages.add(tagged("本表的问题", UPLOAD_ID));

        entry.stream(FACTORY, newContract().sessionId("s1").userInput("那第二名呢").build(),
                USER, ROLE, UPLOAD_ID, (e, d) -> { });

        ArgumentCaptor<PythonSmartBIClient.GeneralAnalysisCall> call =
                ArgumentCaptor.forClass(PythonSmartBIClient.GeneralAnalysisCall.class);
        verify(smartBi).streamGeneralAnalysis(anyString(), anyString(), anyString(), call.capture(), any());
        com.fasterxml.jackson.databind.JsonNode history =
                JSON.readTree(JSON.writeValueAsString(call.getValue().context())).path("history");
        assertThat(history.size()).isEqualTo(1);
        assertThat(history.get(0).path("role").asText()).isEqualTo("user");
        assertThat(history.get(0).path("content").asText()).isEqualTo("本表的问题");
        assertThat(history.get(0).path("upload_id").isIntegralNumber()).isTrue();
        assertThat(history.get(0).path("upload_id").asLong()).isEqualTo(UPLOAD_ID);
    }

    @Test
    @DisplayName("同一张表(阳性): 本轮用的 uploadId 记进会话历史, 下一轮追问带得到; 记的是用户自己的话")
    void thisTurnIsRecordedUnderItsUploadIdAndCarriedToTheNextTurn() throws Exception {
        upstream(List.of(ev("done", JSON.readTree("{\"success\":true,\"answer\":\"ok\"}"))));

        entry.stream(FACTORY, newContract().sessionId("s1").userInput("第一问").build(), USER, ROLE, UPLOAD_ID, (e, d) -> { });
        assertThat(memoryMessages).hasSize(1);
        assertThat(memoryMessages.get(0).getMetadata()).containsEntry("uploadId", UPLOAD_ID);
        entry.stream(FACTORY, newContract().sessionId("s1").userInput("第二问").build(), USER, ROLE, UPLOAD_ID, (e, d) -> { });

        assertThat(historyOfLastCall()).contains("第一问");
    }

    @Test
    @DisplayName("断流 / 没有 done / done.success=false: 各是一个失败终态, 断流时上传流只调 1 次")
    void brokenIncompleteAndUnsuccessfulStreamsAreOneFailureEach() throws Exception {
        doThrow(new IOException("down")).when(smartBi)
                .streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        assertThat(entry.stream(FACTORY, newContract().build(), USER, ROLE, UPLOAD_ID, (e, d) -> { }).getStatus())
                .isEqualTo("FAILED");
        verify(smartBi, times(1)).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());

        reset(smartBi);
        upstream(List.of(ev("chunk", TextNode.valueOf("半截"))));   // 无 done
        assertThat(entry.stream(FACTORY, newContract().build(), USER, ROLE, UPLOAD_ID, (e, d) -> { }).getStatus())
                .isEqualTo("FAILED");

        reset(smartBi);
        upstream(List.of(ev("done", JSON.readTree("{\"success\":false,\"answer\":\"x\"}"))));
        assertThat(entry.stream(FACTORY, newContract().build(), USER, ROLE, UPLOAD_ID, (e, d) -> { }).getStatus())
                .isEqualTo("FAILED");
    }

    @Test
    @DisplayName("客户端断开(转发抛错): 失败终态, 不重试")
    void clientGoneStopsWithoutRetry() throws Exception {
        upstream(List.of(ev("chunk", TextNode.valueOf("a")), ev("chunk", TextNode.valueOf("b"))));
        IntentExecuteResponse r = entry.stream(FACTORY, newContract().build(), USER, ROLE, UPLOAD_ID,
                (e, d) -> { throw new IOException("client gone"); });
        assertThat(r.getStatus()).isEqualTo("FAILED");
        verify(smartBi, times(1)).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("发 Python 的识别 JSON: 旧客户端 (无上传源) 不含 uploadSource 字段; 有已验证上传源时才带 {uploadId}")
    void oldClientRecognitionJsonHasNoUploadSourceField() throws Exception {
        // 类上 @JsonInclude(NON_NULL) 即生产序列化配置 (RestTemplate 用默认 ObjectMapper 属性)
        com.cretas.aims.dto.intent.PythonIntentMatchRequest old = com.cretas.aims.dto.intent.PythonIntentMatchRequest.builder()
                .query("查库存").factoryId(FACTORY).build();
        assertThat(JSON.writeValueAsString(old)).doesNotContain("uploadSource");
        com.cretas.aims.dto.intent.PythonIntentMatchRequest with = com.cretas.aims.dto.intent.PythonIntentMatchRequest.builder()
                .query("查库存").factoryId(FACTORY)
                .uploadSource(com.cretas.aims.dto.intent.PythonIntentMatchRequest.UploadSource.builder().uploadId(UPLOAD_ID).build())
                .build();
        assertThat(JSON.writeValueAsString(with)).contains("\"uploadSource\":{\"uploadId\":77}");   // 阳性对照
    }

    @Test
    @DisplayName("识别范围: 打开时本线程可见已验证的 id, 关闭后还原 (旧请求读到 null)")
    void recognitionScopeOpensAndRestores() {
        assertThat(UploadRecognitionScope.current()).isNull();
        try (UploadRecognitionScope scope = UploadRecognitionScope.open(UPLOAD_ID)) {
            assertThat(UploadRecognitionScope.current()).isEqualTo(UPLOAD_ID);
        }
        assertThat(UploadRecognitionScope.current()).isNull();
    }
}
