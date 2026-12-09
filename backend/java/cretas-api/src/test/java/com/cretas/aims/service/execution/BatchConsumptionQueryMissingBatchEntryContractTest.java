package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.material.BatchConsumptionQueryTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 12-09 F006 线上两次: 「各类原料实际消耗量」「各产品实际消耗的原料数量」被判到物料消耗查询,
 * 原话里没有批次号, 工具在 doExecute 里抛异常, 用户看到「参数验证失败」(终态 FAILED) 而不是一句追问。
 *
 * <p>走对话真实使用的 {@link ToolDispatchService#executeWithTool} + 真工具 {@link BatchConsumptionQueryTool}。
 * 同时钉住另一半: 这个工具没有必填项, 不声明「至少给一个」组就不会叫抽参模型, 原话里的批次号到不了工具。
 */
@DisplayName("物料消耗查询: 没给批次号是追问不是失败; 原话里的批次号能到工具")
class BatchConsumptionQueryMissingBatchEntryContractTest {

    private static final String F = "F006";

    private final ObjectMapper mapper = new ObjectMapper();
    private DashScopeClient llm;
    private ToolDispatchService dispatch;
    private BatchConsumptionQueryTool tool;
    private BatchConsumptionService consumption;
    private ProductionBatchRepository batches;

    @BeforeEach
    void setUp() {
        llm = mock(DashScopeClient.class);
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        ToolCallRedundancyService redundancy = mock(ToolCallRedundancyService.class);
        when(redundancy.computeParametersHash(anyMap())).thenReturn("hash");
        dispatch = new ToolDispatchService(registry, mapper, llm, redundancy,
                mock(SelfCorrectionService.class), mock(CorrectionAgentService.class),
                mock(ExternalVerifierService.class), mock(ToolResultValidatorService.class),
                mock(ParameterExtractionLearningService.class));
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission",
                mock(WriteConversationAdmission.class));
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());

        tool = new BatchConsumptionQueryTool();
        var guard = mock(com.cretas.aims.ai.tool.ToolRbacGuard.class);
        when(guard.hasAnyPermission(anyMap(), any(String[].class))).thenReturn(true);
        ReflectionTestUtils.setField(tool, "rbacGuard", guard);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        consumption = mock(BatchConsumptionService.class);
        batches = mock(ProductionBatchRepository.class);
        ReflectionTestUtils.setField(tool, "batchConsumptionService", consumption);
        ReflectionTestUtils.setField(tool, "productionBatchRepository", batches);

        ProductionBatch batch = mock(ProductionBatch.class);
        when(batch.getId()).thenReturn(42L);
        when(batches.findByFactoryIdAndBatchNumber(F, "PB-20261201-01")).thenReturn(Optional.of(batch));
        Map<String, Object> summary = new HashMap<>();
        summary.put("batchNumber", "PB-20261201-01");
        summary.put("items", java.util.List.of());
        when(consumption.getConsumptionSummary(F, 42L)).thenReturn(summary);
    }

    private void llmReturns(String argumentsJson) {
        ChatCompletionResponse resp = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(resp);
        when(llm.hasToolCalls(resp)).thenReturn(true);
        when(llm.getFirstToolCall(resp)).thenReturn(ToolCall.of("c1", "extract_parameters", argumentsJson));
    }

    private IntentExecuteResponse run(String said, Map<String, Object> context) throws Exception {
        AIIntentConfig intent = AIIntentConfig.builder().intentCode("BATCH_CONSUMPTION_QUERY")
                .intentCategory("DATA_QUERY").intentName("批次物料消耗查询").toolName(tool.getToolName()).build();
        return dispatch.executeWithTool(tool, F,
                IntentExecuteRequest.builder().userInput(said).context(context).build(),
                intent, 1L, "factory_super_admin", null);
    }

    @Test
    @DisplayName("原话没有批次号 → 追问是哪个生产批次 (NEED_MORE_INFO), 不报「参数验证失败」, 不去查消耗")
    void asksWhichBatchInsteadOfFailingWhenNoBatchWasSaid() throws Exception {
        llmReturns("{}");

        IntentExecuteResponse r = run("各类原料实际消耗量", new HashMap<>());

        verify(llm).chatWithTools(anyString(), anyString(), anyList());   // 真的走到了抽参 (硬约束 9)
        assertThat(r.getStatus()).as("终态: " + r.getMessage()).isEqualTo("NEED_MORE_INFO");
        assertThat(String.valueOf(r.getMessage()))
                .contains("生产批次")
                .doesNotContain("参数验证失败");
        verify(consumption, never()).getConsumptionSummary(anyString(), anyLong());
    }

    @Test
    @DisplayName("原话带批次号 → 抽参模型被叫到, 工具按该批次查到消耗")
    void batchNumberSaidInTheSentenceReachesTheTool() throws Exception {
        llmReturns("{\"batchNumber\":\"PB-20261201-01\"}");

        IntentExecuteResponse r = run("批次 PB-20261201-01 用了哪些料", new HashMap<>());

        verify(llm).chatWithTools(anyString(), anyString(), anyList());
        assertThat(r.getStatus()).as("终态: " + r.getMessage()).isEqualTo("SUCCESS");
        verify(batches).findByFactoryIdAndBatchNumber(F, "PB-20261201-01");
        verify(consumption).getConsumptionSummary(F, 42L);
    }

    @Test
    @DisplayName("对照: 批次号已在参数里 → 组已满足, 不多叫一次模型, 直接查")
    void noExtractionWhenTheBatchIsAlreadyBound() throws Exception {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("batchNumber", "PB-20261201-01");

        IntentExecuteResponse r = run("这批用了哪些料", ctx);

        verify(llm, never()).chatWithTools(anyString(), anyString(), anyList());
        assertThat(r.getStatus()).as("终态: " + r.getMessage()).isEqualTo("SUCCESS");
        verify(consumption).getConsumptionSummary(F, 42L);
    }
}
