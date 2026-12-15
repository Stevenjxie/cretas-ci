package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.alert.AlertListTool;
import com.cretas.aims.ai.tool.impl.crm.OrderListTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderListTool;
import com.cretas.aims.ai.tool.impl.shipment.ShipmentQueryTool;
import com.cretas.aims.config.TimeNormalizationRules;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.ai.PreprocessedQuery;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.conversation.ConversationContext;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.repository.ShipmentRecordRepository;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.EquipmentAlertsService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.QueryPreprocessorService;
import com.cretas.aims.service.ShipmentRecordService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.SalesService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * ERP-S6-10 同因扫描: 对话里说的可选筛选到不了工具。
 *
 * <p>走对话真实使用的那一段 {@link ToolDispatchService#executeWithTool} (识别分支与短语直达分支在此汇合),
 * 真工具 + 桩服务, 请求里只有用户原话, 大模型桩不给任何参数 —— 断言工具调用服务时带上了句子里说的状态,
 * 以及短语直达分支 (matchResult == null) 也补上了「这个批次」「上个月」。
 */
@DisplayName("对话里说的可选筛选 → 工具参数 (ERP-S6-10 同因)")
class OptionalFilterChatEntryContractTest {

    private static final String F = "F-OPT-1";

    private final ObjectMapper mapper = new ObjectMapper();
    private DashScopeClient llm;
    private ToolDispatchService dispatch;

    @BeforeEach
    void setUp() {
        llm = mock(DashScopeClient.class);
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        dispatch = new ToolDispatchService(registry, mapper, llm, mock(ToolCallRedundancyService.class),
                mock(SelfCorrectionService.class), mock(CorrectionAgentService.class),
                mock(ExternalVerifierService.class), mock(ToolResultValidatorService.class),
                mock(ParameterExtractionLearningService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
    }

    // ------------------------------------------------------------------ 状态

    @Test
    void salesOrdersByTheStatusSaidInChinese() throws Exception {
        SalesService sales = mock(SalesService.class);
        when(sales.getSalesOrdersFiltered(anyString(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        OrderListTool tool = withMapper(new OrderListTool(sales));

        assertThat(run(tool, "ORDER_LIST", "查询已确认的销售订单", null).getStatus()).isEqualTo("SUCCESS");

        // 没说时间: 默认最近 7 天 (Steve 2026-11-12 口径 1)
        verify(sales).getSalesOrdersFiltered(eq(F), eq(SalesOrderStatus.CONFIRMED),
                eq(java.time.LocalDate.now().minusDays(6)), eq(java.time.LocalDate.now()), anyInt(), anyInt());
        // 性质: 主查询按日期过滤、不拿不限时间的整页 (size=20) 列表当结果; 默认窗口 0 条时只会另取最近 100 单找最近订单日期 (放宽逻辑)
        verify(sales, never()).getSalesOrders(anyString(), anyInt(), eq(20));
        // 状态不经模型 (上面的 CONFIRMED 来自句子里的词); 模型只被问 groupBy 这一个参数 (R12, 12-15), 桩什么都没回
        ArgumentCaptor<List<com.cretas.aims.ai.dto.Tool>> sent = ArgumentCaptor.forClass(List.class);
        verify(llm).chatWithTools(anyString(), anyString(), sent.capture());
        assertThat(mapper.writeValueAsString(sent.getValue())).contains("groupBy").doesNotContain("\"status\"", "startDate");
    }

    @Test
    void noStatusSaidMeansNoStatusFilter() throws Exception {
        SalesService sales = mock(SalesService.class);
        when(sales.getSalesOrdersFiltered(anyString(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        OrderListTool tool = withMapper(new OrderListTool(sales));

        assertThat(run(tool, "ORDER_LIST", "查询销售订单", null).getStatus()).isEqualTo("SUCCESS");

        // 没说状态 = 不按状态筛; 没说时间 = 默认最近 7 天 (Steve 2026-11-12 口径 1)
        verify(sales).getSalesOrdersFiltered(eq(F), isNull(), eq(java.time.LocalDate.now().minusDays(6)),
                eq(java.time.LocalDate.now()), anyInt(), anyInt());
        // 性质: 主查询按日期过滤、不拿不限时间的整页 (size=20) 列表当结果; 默认窗口 0 条时只会另取最近 100 单找最近订单日期 (放宽逻辑)
        verify(sales, never()).getSalesOrders(anyString(), anyInt(), eq(20));
    }

    @Test
    void aStatusSaidButNotRecognisedIsSaidBackAndNothingIsQueried() throws Exception {
        SalesService sales = mock(SalesService.class);
        OrderListTool tool = withMapper(new OrderListTool(sales));

        IntentExecuteResponse response = run(tool, "ORDER_LIST", "查询冻结状态的销售订单", null);

        assertThat(response.getStatus()).isNotEqualTo("SUCCESS");
        assertThat(String.valueOf(response.getMessage())).contains("冻结").contains("没有按状态查询")
                .contains("能查的状态").contains("已确认(CONFIRMED)").contains("已取消(CANCELLED)");
        verifyNoInteractions(sales);
    }

    private static final String NUMBER = "DEMO-20261105-DLV-024";

    private IntentExecuteResponse shipmentQuery(ShipmentRecordRepository records, String question,
                                                Map<String, String> arguments) throws Exception {
        var response = mock(com.cretas.aims.ai.dto.ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenReturn(com.cretas.aims.ai.dto.ToolCall.of(
                "test", "extract_parameters", mapper.writeValueAsString(arguments)));
        var tool = withMapper(new ShipmentQueryTool() {
            @Override
            protected Map<String, Object> doExecute(String factory, Map<String, Object> params,
                                                    Map<String, Object> context) throws Exception {
                var ignored = new java.util.HashMap<>(params);
                ignored.remove("shipmentNumber");
                return super.doExecute(factory, ignored, context);
            }
        });
        ReflectionTestUtils.setField(tool, "shipmentRecordService",
                new ShipmentRecordService(records, mock(com.cretas.aims.repository.CustomerRepository.class)));
        when(records.searchFiltered(eq(F), any(), any(), any(), any(), any()))
                .thenReturn(new PageImpl<>(List.of()));
        var intent = AIIntentConfig.builder().intentCode("SHIPMENT_QUERY").intentCategory("SHIPMENT")
                .intentName("查询出货").toolName(tool.getToolName()).build();
        return dispatch.executeWithTool(tool, F, IntentExecuteRequest.builder().userInput(question).build(),
                intent, 1L, "factory_super_admin", null);
    }

    @Test
    void shipmentNumberReachesFactoryScopedLookup() throws Exception {
        var records = mock(ShipmentRecordRepository.class);
        var record = new ShipmentRecord();
        record.setFactoryId(F);
        record.setShipmentNumber(NUMBER);
        record.setStatus("delivered");
        when(records.findByShipmentNumberAndFactoryId(NUMBER, F)).thenReturn(Optional.of(record));
        var reply = shipmentQuery(records, "查询出货，出货单号 " + NUMBER + "，列出单价和金额",
                Map.of("shipmentNumber", NUMBER));
        verify(records).findByShipmentNumberAndFactoryId(NUMBER, F);
        verify(records, never()).searchFiltered(any(), any(), any(), any(), any(), any());
        var data = mapper.valueToTree(reply.getResultData());
        assertThat(data.path("shipment").path("shipmentNumber").asText()).isEqualTo(NUMBER);
        assertThat(data.has("content")).isFalse();
        assertThat(new ResultFormatterServiceImpl().format(reply)).contains("1 条出货记录", NUMBER);
    }

    @Test
    void otherFactoryShipmentIsNotFoundWithoutListing() throws Exception {
        var records = mock(ShipmentRecordRepository.class);
        var other = new ShipmentRecord();
        other.setFactoryId("OTHER");
        other.setShipmentNumber(NUMBER);
        when(records.findByShipmentNumberAndFactoryId(NUMBER, "OTHER")).thenReturn(Optional.of(other));
        var reply = shipmentQuery(records, "查询出货单号 " + NUMBER, Map.of("shipmentNumber", NUMBER));
        verify(records).findByShipmentNumberAndFactoryId(NUMBER, F);
        verify(records, never()).searchFiltered(any(), any(), any(), any(), any(), any());
        assertThat(new ResultFormatterServiceImpl().format(reply)).contains("未找到", NUMBER);
    }

    @Test
    void absentShipmentNumberKeepsDefaultPage() throws Exception {
        var records = mock(ShipmentRecordRepository.class);
        var reply = shipmentQuery(records, "查询出货", Map.of());
        assertThat(reply.getStatus()).isEqualTo("SUCCESS");
        verify(records).searchFiltered(eq(F), isNull(), isNull(), isNull(), isNull(),
                eq(org.springframework.data.domain.PageRequest.of(0, 20)));
        verify(records, never()).findByShipmentNumberAndFactoryId(any(), any());
    }

    @Test
    void shipmentsByTheStatusSaid() throws Exception {
        ShipmentRecordService shipments = mock(ShipmentRecordService.class);
        when(shipments.searchFiltered(anyString(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new PageImpl<>(List.of()));
        ShipmentQueryTool tool = withMapper(new ShipmentQueryTool());
        ReflectionTestUtils.setField(tool, "shipmentRecordService", shipments);

        assertThat(run(tool, "SHIPMENT_QUERY", "看看已发货的出货单", null).getStatus()).isEqualTo("SUCCESS");

        verify(shipments).searchFiltered(eq(F), isNull(), eq("shipped"), isNull(), isNull(), anyInt(), anyInt());
        verify(shipments, never()).getByFactoryId(anyString(), anyInt(), anyInt());
    }

    @Test
    void anEmptyFilteredResultNamesTheFilterForAnyToolOnTheSharedMechanism() throws Exception {
        ShipmentRecordService shipments = mock(ShipmentRecordService.class);
        when(shipments.searchFiltered(anyString(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new PageImpl<>(List.of()));
        ShipmentQueryTool tool = withMapper(new ShipmentQueryTool());
        ReflectionTestUtils.setField(tool, "shipmentRecordService", shipments);

        IntentExecuteResponse response = run(tool, "SHIPMENT_QUERY", "看看已发货的出货单", null);
        String reply = new com.cretas.aims.service.impl.ResultFormatterServiceImpl().format(response);

        assertThat(reply).contains("没有状态为「已发货」的记录").contains("按状态筛选").doesNotContain("当前暂无出货记录");
    }

    @Test
    void purchaseOrdersByTheStatusSaid() throws Exception {
        PurchaseService purchases = mock(PurchaseService.class);
        when(purchases.searchPurchaseOrdersForChat(anyString(), any(), isNull(), isNull(), isNull(),
                org.mockito.ArgumentMatchers.anyBoolean(), anyInt(), anyInt()))
                .thenReturn(PageResponse.of(List.of(), 1, 10, 0L));
        PurchaseOrderListTool tool = withMapper(new PurchaseOrderListTool());
        ReflectionTestUtils.setField(tool, "purchaseService", purchases);
        var rowScope = com.cretas.aims.security.CustomerScopeTestFixture.unrestricted();
        org.mockito.Mockito.lenient().when(rowScope.recordAccessForExecution(anyString(), any(), any()))
                .thenAnswer(call -> new com.cretas.aims.security.BusinessRowScope.RecordAccess(null, call.getArgument(2), true));
        ReflectionTestUtils.setField(tool, "rowScope", rowScope);

        assertThat(run(tool, "PURCHASE_ORDER_LIST", "收货中的采购订单有哪些", null).getStatus()).isEqualTo("SUCCESS");

        verify(purchases).searchPurchaseOrdersForChat(eq(F), eq(PurchaseOrderStatus.PARTIAL_RECEIVED),
                isNull(), isNull(), isNull(), org.mockito.ArgumentMatchers.anyBoolean(), anyInt(), anyInt());
    }

    @Test
    void alertsByTheStatusSaid() throws Exception {
        EquipmentAlertsService alerts = mock(EquipmentAlertsService.class);
        when(alerts.getAlertList(anyString(), any(), any(), any(), any()))
                .thenReturn(PageResponse.of(List.of(), 1, 10, 0L));
        AlertListTool tool = withMapper(new AlertListTool());
        ReflectionTestUtils.setField(tool, "equipmentAlertsService", alerts);

        assertThat(run(tool, "ALERT_LIST", "未处理的告警有哪些", null).getStatus()).isEqualTo("SUCCESS");

        verify(alerts).getAlertList(eq(F), any(), any(), any(), eq("ACTIVE"));
    }

    // ------------------------------------------------------------------ 短语直达分支: 指代 + 时间

    @Test
    void theShortcutBranchFillsTheBatchReferenceAndTheTimeRange() throws Exception {
        materialExtractionSucceedsWithoutAdditionalParameters();
        MaterialBatchService batches = mock(MaterialBatchService.class);
        when(batches.getMaterialBatchList(anyString(), any(), any(MaterialBatchListFilter.class)))
                .thenReturn(PageResponse.of(List.of(), 1, 10, 0L));
        MaterialBatchQueryTool tool = withMapper(new MaterialBatchQueryTool());
        ReflectionTestUtils.setField(tool, "materialBatchService", batches);
        ReflectionTestUtils.setField(tool, "entityResolver", new com.cretas.aims.service.entity.FactoryEntityResolver(
                org.mockito.Mockito.mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class),
                org.mockito.Mockito.mock(com.cretas.aims.repository.intent.FlywheelMasterDataRepository.class)));

        QueryPreprocessorService preprocessor = mock(QueryPreprocessorService.class);
        PreprocessedQuery rules = PreprocessedQuery.builder()
                .originalInput("上个月这个批次的入库情况")
                .finalQuery("上个月这个批次的入库情况")
                .primaryTimeRange(TimeNormalizationRules.TimeRange.of(
                        LocalDateTime.of(2026, 10, 1, 0, 0), LocalDateTime.of(2026, 10, 31, 23, 59)))
                .build();
        when(preprocessor.preprocessRulesOnly("上个月这个批次的入库情况")).thenReturn(rules);
        ConversationContext session = new ConversationContext();
        ConversationMemoryService memory = mock(ConversationMemoryService.class);
        when(memory.getContext("S-1")).thenReturn(session);
        when(preprocessor.resolveReferences("上个月这个批次的入库情况", session)).thenReturn(
                QueryPreprocessorService.ReferenceResolutionResult.builder()
                        .hasResolutions(true)
                        .resolvedEntities(Map.of("这个批次", QueryPreprocessorService.ResolvedEntity.builder()
                                .entityType("BATCH").entityId("MB-9").entityName("B20261005-01").build()))
                        .build());
        ReflectionTestUtils.setField(dispatch, "queryPreprocessorService", preprocessor);
        ReflectionTestUtils.setField(dispatch, "conversationMemoryService", memory);

        // matchResult == null: 短语直达 / 显式意图分支
        assertThat(run(tool, "MATERIAL_BATCH_QUERY", "上个月这个批次的入库情况", "S-1").getStatus())
                .isEqualTo("SUCCESS");

        ArgumentCaptor<PageRequest> request = ArgumentCaptor.forClass(PageRequest.class);
        ArgumentCaptor<MaterialBatchListFilter> filter = ArgumentCaptor.forClass(MaterialBatchListFilter.class);
        verify(batches).getMaterialBatchList(eq(F), request.capture(), filter.capture());
        assertThat(request.getValue().getKeyword()).isEqualTo("B20261005-01");
        assertThat(filter.getValue().receiptFrom()).isEqualTo(LocalDate.of(2026, 10, 1));
        assertThat(filter.getValue().receiptTo()).isEqualTo(LocalDate.of(2026, 10, 31));
    }

    @Test
    void withoutASessionTheShortcutBranchStillFillsTheTimeRange() throws Exception {
        materialExtractionSucceedsWithoutAdditionalParameters();
        MaterialBatchService batches = mock(MaterialBatchService.class);
        when(batches.getMaterialBatchList(anyString(), any(), any(MaterialBatchListFilter.class)))
                .thenReturn(PageResponse.of(List.of(), 1, 10, 0L));
        MaterialBatchQueryTool tool = withMapper(new MaterialBatchQueryTool());
        ReflectionTestUtils.setField(tool, "materialBatchService", batches);
        ReflectionTestUtils.setField(tool, "entityResolver", new com.cretas.aims.service.entity.FactoryEntityResolver(
                org.mockito.Mockito.mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class),
                org.mockito.Mockito.mock(com.cretas.aims.repository.intent.FlywheelMasterDataRepository.class)));
        QueryPreprocessorService preprocessor = mock(QueryPreprocessorService.class);
        when(preprocessor.preprocessRulesOnly("上个月的原料批次")).thenReturn(PreprocessedQuery.builder()
                .originalInput("上个月的原料批次").finalQuery("上个月的原料批次")
                .primaryTimeRange(TimeNormalizationRules.TimeRange.of(
                        LocalDateTime.of(2026, 10, 1, 0, 0), LocalDateTime.of(2026, 10, 31, 23, 59)))
                .build());
        ReflectionTestUtils.setField(dispatch, "queryPreprocessorService", preprocessor);

        assertThat(run(tool, "MATERIAL_BATCH_QUERY", "上个月的原料批次", null).getStatus()).isEqualTo("SUCCESS");

        ArgumentCaptor<MaterialBatchListFilter> filter = ArgumentCaptor.forClass(MaterialBatchListFilter.class);
        verify(batches).getMaterialBatchList(eq(F), any(), filter.capture());
        assertThat(filter.getValue().receiptFrom()).isEqualTo(LocalDate.of(2026, 10, 1));
        verify(preprocessor, never()).resolveReferences(anyString(), any());
    }

    private void materialExtractionSucceedsWithoutAdditionalParameters() {
        var response = mock(com.cretas.aims.ai.dto.ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenReturn(com.cretas.aims.ai.dto.ToolCall.of("test", "extract_parameters", "{}"));
    }

    private <T extends ToolExecutor> T withMapper(T tool) {
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        if (tool instanceof OrderListTool)
            ReflectionTestUtils.setField(tool, "businessRowScope", com.cretas.aims.security.CustomerScopeTestFixture.unrestricted());
        return tool;
    }

    private IntentExecuteResponse run(ToolExecutor tool, String intentCode, String sentence, String sessionId)
            throws Exception {
        AIIntentConfig intent = AIIntentConfig.builder().intentCode(intentCode).intentCategory("QUERY")
                .intentName(intentCode).toolName(tool.getToolName()).build();
        return dispatch.executeWithTool(tool, F,
                IntentExecuteRequest.builder().userInput(sentence).sessionId(sessionId).build(),
                intent, 1L, "factory_super_admin", null);
    }
}
