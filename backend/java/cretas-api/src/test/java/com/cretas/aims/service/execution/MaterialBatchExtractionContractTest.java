package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.*;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.dto.ai.*;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.*;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MaterialBatchExtractionContractTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final DashScopeClient llm = mock(DashScopeClient.class);
    private final MaterialBatchService batches = mock(MaterialBatchService.class);
    private final FactoryEntityDirectoryRepository directory = mock(FactoryEntityDirectoryRepository.class);
    private ToolDispatchService dispatch;
    private MaterialBatchQueryTool tool;
    private ToolRbacEnforcer rbac;

    @BeforeEach void setup() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        ToolCallRedundancyService redundancy = mock(ToolCallRedundancyService.class);
        when(redundancy.computeParametersHash(anyMap())).thenReturn("hash");
        dispatch = new ToolDispatchService(registry, mapper, llm, redundancy, mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        tool = new MaterialBatchQueryTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "materialBatchService", batches);
        var resolver = new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class));
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);
        ReflectionTestUtils.setField(dispatch, "factoryEntityResolver", resolver);
        when(directory.findMaterialRows("F006")).thenReturn(List.of());
        when(batches.getMaterialBatchList(eq("F006"), any(), any())).thenReturn(PageResponse.of(List.of(), 1, 10, 0L));
    }

    private void returns(String json) {
        var response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenReturn(ToolCall.of("call", "extract_parameters", json));
    }

    private IntentExecuteResponse run(String input) throws Exception {
        var intent = AIIntentConfig.builder().intentCode("MATERIAL_BATCH_QUERY").intentCategory("QUERY")
                .intentName("原料批次").toolName(tool.getToolName()).build();
        return dispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder().userInput(input).context(Map.of()).build(),
                intent, 1L, "factory_super_admin", null);
    }

    @Test void unknownNameReachesQueryAndFormatter() throws Exception {
        returns("{\"materialName\":\"火星牛肉\"}");
        var result = run("查询火星牛肉的原料批次");
        assertThat(result.getStatus()).isEqualTo("SUCCESS");
        verify(llm).chatWithTools(anyString(), anyString(), anyList(), any());
        verify(batches).getMaterialBatchList(eq("F006"), argThat(p -> "火星牛肉".equals(p.getKeyword())), any(MaterialBatchListFilter.class));
        assertThat(String.valueOf(result.getResultData())).contains("火星牛肉");
        assertThat(new ResultFormatterServiceImpl().format(result)).contains("没有找到名为 火星牛肉 的原料批次（0 条）");
    }

    @Test void explicitAllUsesUnfilteredList() throws Exception {
        returns("{}");
        run("查询原料批次");
        verify(batches).getMaterialBatchList(eq("F006"), argThat(p -> p.getKeyword() == null), eq(MaterialBatchListFilter.NONE));
    }

    @Test void forcedExtractionWithoutToolCallNeverQueries() throws Exception {
        var response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(response);
        var result = run("查询原料批次");
        assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
        assertThat(result.getMessage()).contains("无法识别", "未执行查询");
        verify(llm).chatWithTools(anyString(), anyString(), anyList(), eq(
                Map.of("type", "function", "function", Map.of("name", "extract_parameters"))));
        verifyNoInteractions(batches);
    }

    @Test void filteredScopeWithoutUsableConditionNeverQueries() throws Exception {
        returns("{\"queryScope\":\"FILTERED\"}");
        var result = run("查询有条件的原料批次");
        assertThat(result.getMessage()).contains("条件无法识别");
        verifyNoInteractions(batches);
    }

    @Test void allScopeUsesUnfilteredList() throws Exception {
        returns("{\"queryScope\":\"ALL\"}");
        run("查询原料批次");
        verify(batches).getMaterialBatchList(eq("F006"), argThat(p -> p.getKeyword() == null), eq(MaterialBatchListFilter.NONE));
    }

    @Test void zeroResultNamesBothNameAndStatus() {
        var response = IntentExecuteResponse.builder().status("SUCCESS").intentCode("MATERIAL_BATCH_QUERY")
                .resultData(Map.of("content", List.of(), "totalElements", 0,
                        "queryConditions", Map.of("materialName", "青豆", "status", "EXPIRED"),
                        "appliedStatusFilter", Map.of("code", "EXPIRED", "label", "已过期"))).build();
        assertThat(new ResultFormatterServiceImpl().format(response))
                .isEqualTo("没有找到名为 青豆、状态为 已过期 的原料批次（0 条）");
    }

    @Test void extractionFailureNeverQueries() throws Exception {
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenThrow(new RuntimeException("timeout"));
        var result = run("查询火星牛肉的原料批次");
        assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
        verifyNoInteractions(batches);
    }

    // 点名原料后另有一次不限入库日期的合计查询 (STOCK-REMAINING-TOTAL-1215): 下面三条改为「每次都带同样的条件」
    @Test void knownNameReturnsTwoAndKeepsStatus() throws Exception {
        when(directory.findMaterialRows("F006")).thenReturn(Collections.singletonList(
                new Object[]{"M1", "QA-ACC1204-B290-原料", "M001", "肉类", "kg", true}));
        var rows = List.of(MaterialBatchDTO.builder().batchNumber("B1").build(), MaterialBatchDTO.builder().batchNumber("B2").build());
        when(batches.getMaterialBatchList(eq("F006"), any(), any())).thenReturn(PageResponse.of(rows, 1, 10, 2L));
        returns("{\"materialName\":\"QA-ACC1204-B290-原料\"}");
        var result = run("查询QA-ACC1204-B290-原料已过期的原料批次");
        assertThat(result.getStatus()).isEqualTo("SUCCESS");
        verify(batches, org.mockito.Mockito.atLeastOnce()).getMaterialBatchList(eq("F006"), argThat(p -> "EXPIRED".equals(p.getStatus())),
                argThat(f -> "M1".equals(f.materialTypeId())));
        assertThat(String.valueOf(result.getResultData())).contains("B1", "B2");
    }

    @Test void materialNameMisplacedInBatchNumberUsesExactFactoryMasterData() throws Exception {
        when(directory.findMaterialRows("F006")).thenReturn(Collections.singletonList(
                new Object[]{"M1", "QA-ACC1204-B290-原料", "M001", "肉类", "kg", true}));
        var rows = List.of(MaterialBatchDTO.builder().batchNumber("QA-ACC1204-B290-RAW-OK").build(),
                MaterialBatchDTO.builder().batchNumber("QA-ACC1204-B290-RAW-CCP").build());
        when(batches.getMaterialBatchList(eq("F006"), any(), any())).thenReturn(PageResponse.of(rows, 1, 10, 2L));
        returns("{\"batchNumber\":\"QA-ACC1204-B290-原料\"}");
        var result = run("查询QA-ACC1204-B290-原料的批次");
        verify(batches, org.mockito.Mockito.atLeastOnce()).getMaterialBatchList(eq("F006"), argThat(p -> p.getKeyword() == null && p.getStatus() == null),
                argThat(f -> "M1".equals(f.materialTypeId())));
        assertThat(String.valueOf(result.getResultData())).contains("QA-ACC1204-B290-RAW-OK", "QA-ACC1204-B290-RAW-CCP", "materialName");
    }

    @Test void productionBadExtractionMustNotInventStatus() throws Exception {
        when(directory.findMaterialRows("F006")).thenReturn(Collections.singletonList(
                new Object[]{"M1", "QA-ACC1204-B290-原料", "M001", "肉类", "kg", true}));
        var rows = List.of(MaterialBatchDTO.builder().batchNumber("QA-ACC1204-B290-RAW-OK").build(),
                MaterialBatchDTO.builder().batchNumber("QA-ACC1204-B290-RAW-CCP").build());
        when(batches.getMaterialBatchList(eq("F006"), any(), any())).thenReturn(PageResponse.of(rows, 1, 10, 2L));
        returns("{\"batchNumber\":\"QA-ACC1204-B290-原料\",\"status\":\"IN_STOCK\"}");
        var result = run("查询QA-ACC1204-B290-原料的批次");
        verify(batches, org.mockito.Mockito.atLeastOnce()).getMaterialBatchList(eq("F006"), argThat(p -> p.getKeyword() == null && p.getStatus() == null),
                argThat(f -> "M1".equals(f.materialTypeId())));
        assertThat(new ResultFormatterServiceImpl().format(result)).contains("QA-ACC1204-B290-RAW-OK", "QA-ACC1204-B290-RAW-CCP");
    }

    @Test void ambiguousStatusesReachToolWithClearMessage() throws Exception {
        returns("{\"status\":\"EXPIRED\"}");
        for (String input : List.of("快过期的原料批次", "已用完和已过期的批次")) {
            var result = run(input);
            String shown = String.valueOf(result.getMessage()) + " " + String.valueOf(result.getFormattedText());
            assertThat(shown).doesNotContain("请稍后重试");
            assertThat(shown).containsAnyOf("没认出", "请分开问");
        }
        verifyNoInteractions(batches);
    }

    @Test void unspokenRealMaterialInBatchNumberIsNotMoved() throws Exception {
        when(directory.findMaterialRows("F006")).thenReturn(Collections.singletonList(
                new Object[]{"M1", "青豆", "M001", "肉类", "kg", true}));
        returns("{\"batchNumber\":\"青豆\"}");
        run("查询原料批次");
        verify(batches).getMaterialBatchList(eq("F006"), argThat(p -> "青豆".equals(p.getKeyword())),
                argThat(f -> f.materialTypeId() == null));
    }

    @Test void existingStatusSurvivesDifferentUnspokenModelStatus() throws Exception {
        returns("{\"status\":\"EXPIRED\"}");
        var intent = AIIntentConfig.builder().intentCode("MATERIAL_BATCH_QUERY").intentCategory("QUERY")
                .intentName("原料批次").toolName(tool.getToolName()).build();
        dispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder().userInput("查询原料批次")
                .context(Map.of("status", "USED_UP")).build(), intent, 1L, "factory_super_admin", null);
        verify(batches).getMaterialBatchList(eq("F006"), argThat(p -> "USED_UP".equals(p.getStatus())), any());
    }

    @Test void criticCorrectionDropsAmbiguousStatusWithoutThrowing() {
        var params = new HashMap<String, Object>();
        params.put("userInput", "快过期的原料批次");
        ReflectionTestUtils.invokeMethod(dispatch, "replaceWithGroundedCorrection", params,
                Map.of("status", "EXPIRED"), tool, "F006", 1L, "factory_super_admin");
        assertThat(params).doesNotContainKey("status");
    }

    @Test void skillGlobalAndPlanGroundingDropAmbiguousStatus() throws Exception {
        var registry = mock(ToolRegistry.class);
        String name = "cold_chain_temp_query";
        when(registry.getExecutor(name)).thenReturn(Optional.of(tool));
        when(registry.hasExecutor(name)).thenReturn(true);
        var skill = com.cretas.aims.dto.skill.SkillDefinition.builder()
                .name("cold-chain-monitoring").tools(List.of(name)).build();
        var context = com.cretas.aims.dto.skill.SkillContext.builder()
                .factoryId("F006").userId("1").userRole("factory_super_admin")
                .userQuery("快过期的原料批次").build();
        var executor = new com.cretas.aims.service.skill.impl.SkillExecutorImpl(registry, llm, mapper);
        var plans = mapper.readTree("[{\"tool_name\":\"cold_chain_temp_query\",\"params\":{\"status\":\"EXPIRED\"}}]");
        Map<String, Object> result = ReflectionTestUtils.invokeMethod(executor, "groundSkillParameters", skill,
                context, Map.of("status", "EXPIRED", "_tools_to_execute", plans), Map.of());
        assertThat(result).doesNotContainKey("status");
        assertThat(((com.fasterxml.jackson.databind.JsonNode) result.get("_tools_to_execute"))
                .get(0).path("params").has("status")).isFalse();
    }

    @Test void realBatchNumberAndExplicitStatusRemainFilters() throws Exception {
        returns("{\"batchNumber\":\"BN-001\",\"status\":\"USED_UP\"}");
        run("查询批号BN-001已用完的批次");
        verify(batches).getMaterialBatchList(eq("F006"),
                argThat(p -> "BN-001".equals(p.getKeyword()) && "USED_UP".equals(p.getStatus())), any());
    }

    @Test void spokenStatusOverridesDifferentModelStatus() throws Exception {
        returns("{\"status\":\"IN_STOCK\"}");
        run("查询已用完的原料批次");
        verify(batches).getMaterialBatchList(eq("F006"), argThat(p -> "USED_UP".equals(p.getStatus())), any());
    }

    @Test void statusDescriptionForbidsDefaults() {
        var properties = (Map<?, ?>) tool.getParametersSchema().get("properties");
        var status = (Map<?, ?>) properties.get("status");
        assertThat(String.valueOf(status.get("description"))).contains("未提及状态必须省略", "不得默认或推测状态");
    }

    @Test void duplicateExtractedNamesAskForOneMaterial() throws Exception {
        when(directory.findMaterialRows("F006")).thenReturn(Arrays.asList(
                new Object[]{"M1", "青豆", "M001", "肉类", "kg", true},
                new Object[]{"M2", "青豆", "M002", "肉类", "kg", true}));
        returns("{\"materialName\":\"青豆\"}");
        var result = run("查询青豆的原料批次");
        assertThat(String.valueOf(result.getResultData())).contains("青豆");
        assertThat(new ResultFormatterServiceImpl().format(result)).contains("请选一个原料");
        verifyNoInteractions(batches);
    }

    @Test void duplicateNamedReadTargetsAskForOneMaterial() throws Exception {
        when(directory.findMaterialRows("F006")).thenReturn(Arrays.asList(
                new Object[]{"M1", "青豆", "M001", "肉类", "kg", true},
                new Object[]{"M2", "青豆", "M002", "肉类", "kg", true}));
        returns("{}");
        var result = run("查询青豆的原料批次");
        assertThat(String.valueOf(result.getResultData())).contains("青豆");
        assertThat(new ResultFormatterServiceImpl().format(result)).contains("请选一个原料");
        verifyNoInteractions(batches);
    }

    @Test void missingOrInventedModelResultCannotBroadenQuery() throws Exception {
        returns("{\"materialName\":\"模型编造\"}");
        var result = run("查询火星牛肉的原料批次");
        assertThat(result.getStatus()).isEqualTo("NEED_MORE_INFO");
        verifyNoInteractions(batches);
    }

    @Test void emptyPageDoesNotPretendTotalIsZero() {
        var response = IntentExecuteResponse.builder().status("SUCCESS").intentCode("MATERIAL_BATCH_QUERY")
                .intentCategory("MATERIAL").resultData(Map.of("content", List.of(), "totalElements", 2,
                        "queryConditions", Map.of("materialName", "青豆"))).build();
        assertThat(new ResultFormatterServiceImpl().format(response)).contains("共 2 条").doesNotContain("0 条");
    }

    @Test void serviceErrorNeverBecomesZeroResults() {
        var response = IntentExecuteResponse.builder().status("FAILED").intentCode("MATERIAL_BATCH_QUERY")
                .intentCategory("MATERIAL").message("查询服务失败")
                .resultData(Map.of("content", List.of(), "totalElements", 0,
                        "queryConditions", Map.of("materialName", "青豆"))).build();
        assertThat(new ResultFormatterServiceImpl().format(response)).isEqualTo("查询服务失败");
    }

    @Test void explicitNameAndBatchBothReachDatabaseFilters() throws Exception {
        returns("{\"materialName\":\"火星牛肉\",\"batchNumber\":\"BN-001\"}");
        run("查询「火星牛肉」批号BN-001的原料批次");
        verify(batches).getMaterialBatchList(eq("F006"), argThat(p -> "BN-001".equals(p.getKeyword())),
                argThat(f -> "火星牛肉".equals(f.additionalKeyword())));
    }

    @Test void delimitedUnknownNameIsPreservedEvenWhenModelReturnsNoName() throws Exception {
        returns("{}");
        run("查询原料「火星牛肉」的批次");
        verify(batches).getMaterialBatchList(eq("F006"), argThat(p -> "火星牛肉".equals(p.getKeyword())), any());
    }

    @Test void inventedTypeIdCannotReplaceLiteralName() throws Exception {
        returns("{\"materialName\":\"火星牛肉\",\"materialTypeId\":\"invented-id\"}");
        run("查询火星牛肉的原料批次");
        verify(batches).getMaterialBatchList(eq("F006"), argThat(p -> "火星牛肉".equals(p.getKeyword())),
                argThat(f -> f.materialTypeId() == null));
    }

    @Test void deniedOperatorCannotReachExtractionOrQuery() throws Exception {
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.deny("权限不足", Set.of("warehouse:read")));
        var intent = AIIntentConfig.builder().intentCode("MATERIAL_BATCH_QUERY").intentCategory("MATERIAL")
                .intentName("原料批次").toolName(tool.getToolName()).build();
        var response = dispatch.executeWithTool(tool, "F006", IntentExecuteRequest.builder()
                .userInput("查询原料批次").context(Map.of()).build(), intent, 1L, "operator", null);
        assertThat(response.getStatus()).isEqualTo("PERMISSION_DENIED");
        verifyNoInteractions(batches);
        verify(llm, never()).chatWithTools(anyString(), anyString(), anyList(), any());
    }
}
