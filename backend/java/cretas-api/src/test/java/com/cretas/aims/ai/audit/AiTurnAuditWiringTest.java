package com.cretas.aims.ai.audit;

import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.dto.python.PythonGeneralAnalysisResponse;
import com.cretas.aims.entity.AIAuditLog;
import com.cretas.aims.service.AIAnalysisService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AI-LLM-TOOLS-P01-1130 L2 (4): Python {@code llmMeta} -> AIAnalysisService.analyzeCost (the entry
 * AIEnterpriseService calls before writing its audit row) -> {@link AiTurnAuditFields} -> AIAuditLog columns.
 * Unknown values must arrive as null, never 0.
 */
class AiTurnAuditWiringTest {

    private AIAnalysisService service;
    private PythonSmartBIClient pythonClient;

    @BeforeEach
    void setUp() {
        AiTurnTraceCleanupFilter.clearAll();
        service = new AIAnalysisService();
        pythonClient = mock(PythonSmartBIClient.class);
        DashScopeConfig dashScopeConfig = mock(DashScopeConfig.class);
        when(dashScopeConfig.isAvailable()).thenReturn(false);
        ReflectionTestUtils.setField(service, "dashScopeConfig", dashScopeConfig);
        ReflectionTestUtils.setField(service, "pythonSmartBIClient", pythonClient);
    }

    @AfterEach
    void tearDown() {
        AiTurnTraceCleanupFilter.clearAll();
    }

    private void pythonReturns(PythonGeneralAnalysisResponse response) throws Exception {
        when(pythonClient.analyzeGeneral(anyString(), anyString(), any())).thenReturn(response);
    }

    /** What AiTurnTraceCleanupFilter does at the start of every HTTP request. */
    private static void openHttpTurn() {
        AiTurnLlmUsage.beginTurn();
        AiTurnToolTrace.beginTurn();
    }

    private void analyze() {
        openHttpTurn();
        service.analyzeCost("FACTORY-AUDIT", 42L, "batch-1", new HashMap<>(), null, "看看这批成本", true, 50);
    }

    @Test
    void pythonModelMetaReachesTheAuditRow() throws Exception {
        // the wire format Python sends (smartbi/api/chat.py GeneralAnalysisResponse.llmMeta)
        PythonGeneralAnalysisResponse response = new ObjectMapper().readValue(
                "{\"success\":true,\"answer\":\"成本正常\",\"processing_time_ms\":1234,"
                        + "\"llmMeta\":{\"provider\":\"dashscope\",\"model\":\"qwen-plus\",\"inputTokens\":200,"
                        + "\"outputTokens\":50,\"latencyMs\":900,\"calls\":2}}",
                PythonGeneralAnalysisResponse.class);
        pythonReturns(response);

        analyze();
        AiTurnToolTrace.record("cost_batch_query", 37L, "OK");
        AIAuditLog row = AiTurnAuditFields.applyAndClear(new AIAuditLog());

        assertThat(row.getModelProvider()).isEqualTo("dashscope");
        assertThat(row.getModelName()).isEqualTo("qwen-plus");
        assertThat(row.getInputTokens()).isEqualTo(200);
        assertThat(row.getOutputTokens()).isEqualTo(50);
        assertThat(row.getToolCalls()).isEqualTo("[{\"tool\":\"cost_batch_query\",\"ms\":37,\"status\":\"OK\"}]");
        assertThat(row.getStageTimings())
                .contains("\"pythonMs\":1234").contains("\"llmMs\":900").contains("\"toolsMs\":37");
        assertThat(AiTurnLlmUsage.snapshot()).as("consumed after the row is written").isNull();
        assertThat(AiTurnToolTrace.snapshot()).isEmpty();
    }

    @Test
    void unknownUsageStaysNullNotZero() throws Exception {
        pythonReturns(PythonGeneralAnalysisResponse.builder().success(true).answer("成本正常")
                .llmMeta(PythonGeneralAnalysisResponse.LlmMeta.builder()
                        .provider("dashscope").model("qwen-plus").calls(1).build())
                .build());

        analyze();
        AIAuditLog row = AiTurnAuditFields.applyAndClear(new AIAuditLog());

        assertThat(row.getModelName()).isEqualTo("qwen-plus");
        assertThat(row.getInputTokens()).isNull();
        assertThat(row.getOutputTokens()).isNull();
        assertThat(row.getToolCalls()).isNull();
        assertThat(row.getStageTimings()).contains("\"llmMs\":null").contains("\"pythonMs\":null");
    }

    @Test
    void noModelCallLeavesModelColumnsNull() throws Exception {
        pythonReturns(PythonGeneralAnalysisResponse.builder().success(true).answer("成本正常").build());

        analyze();
        AIAuditLog row = AiTurnAuditFields.applyAndClear(new AIAuditLog());

        assertThat(row.getModelProvider()).isNull();
        assertThat(row.getModelName()).isNull();
        assertThat(row.getInputTokens()).isNull();
        assertThat(row.getOutputTokens()).isNull();
        assertThat(row.getStageTimings()).doesNotContain("llmMs");
    }

    // ---- review-fix 1: scheduled reports run on threads with no HTTP turn; nothing may pile up there ----

    private static PythonGeneralAnalysisResponse jobResponse(String model, int in, int out) {
        return PythonGeneralAnalysisResponse.builder().success(true).answer("成本正常").cacheToken("tok-" + model)
                .processingTimeMs(100)
                .llmMeta(PythonGeneralAnalysisResponse.LlmMeta.builder().provider("dashscope").model(model)
                        .inputTokens(in).outputTokens(out).calls(1).build())
                .build();
    }

    @Test
    void scheduledReportsOnTheSameThreadNeverCarryEarlierData() throws Exception {
        AiTurnTraceCleanupFilter.clearAll();   // scheduler thread: no HTTP filter, no turn
        when(pythonClient.analyzeGeneralForJob(anyString(), any()))
                .thenReturn(jobResponse("model-run-1", 111, 11))
                .thenReturn(jobResponse("model-run-2", 222, 22));

        service.analyzeScheduledCostReport("FACTORY-AUDIT", new HashMap<>(), "日报");
        assertThat(AiTurnLlmUsage.snapshot()).as("after the first scheduled report").isNull();
        AiTurnToolTrace.record("some_tool", 5L, "OK");

        service.analyzeScheduledCostReport("FACTORY-AUDIT", new HashMap<>(), "日报");
        assertThat(AiTurnLlmUsage.snapshot()).as("after the second scheduled report").isNull();
        assertThat(AiTurnToolTrace.snapshot()).isEmpty();

        // a request that later lands on this pooled thread starts clean
        openHttpTurn();
        AIAuditLog row = AiTurnAuditFields.applyAndClear(new AIAuditLog());
        assertThat(row.getModelName()).isNull();
        assertThat(row.getInputTokens()).isNull();
        assertThat(row.getToolCalls()).isNull();
    }

    @Test
    void positiveControlScheduledPathDoesReachTheRecorderWhenATurnIsOpen() throws Exception {
        when(pythonClient.analyzeGeneralForJob(anyString(), any())).thenReturn(jobResponse("model-run-1", 111, 11));
        openHttpTurn();

        service.analyzeScheduledCostReport("FACTORY-AUDIT", new HashMap<>(), "日报");

        assertThat(AiTurnLlmUsage.snapshot()).isNotNull();
        assertThat(AiTurnLlmUsage.snapshot().model()).isEqualTo("model-run-1");
    }
}
