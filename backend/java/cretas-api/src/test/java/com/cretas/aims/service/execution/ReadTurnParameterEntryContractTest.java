package com.cretas.aims.service.execution;

import com.cretas.aims.ai.capability.FactoryCapabilityPackRegistry;
import com.cretas.aims.ai.capability.FactoryCapabilityPackRoutingPolicy;
import com.cretas.aims.ai.capability.FactoryCapabilityPackSelector;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.crm.OrderListTool;
import com.cretas.aims.ai.tool.impl.factorycatalog.ProductSalesRankingTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.impl.material.AbacaWeightSummaryTool;
import com.cretas.aims.ai.tool.impl.report.ReportInventoryTool;
import com.cretas.aims.config.ColloquialMappings;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.config.TimeNormalizationRules;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.conversation.ConversationMemory;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.conversation.ConversationMemoryRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.AgentOrchestrator;
import com.cretas.aims.service.AgenticRAGRouterService;
import com.cretas.aims.service.AnalysisRouterService;
import com.cretas.aims.service.ComplexityRouter;
import com.cretas.aims.service.ConversationService;
import com.cretas.aims.service.IntentSemanticsParser;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.QueryPreprocessorService;
import com.cretas.aims.service.ResultValidatorService;
import com.cretas.aims.service.RuleEngineService;
import com.cretas.aims.service.SemanticCacheService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.impl.ConversationMemoryServiceImpl;
import com.cretas.aims.service.impl.QueryPreprocessorServiceImpl;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.catalog.ProductSalesRankingService;
import com.cretas.aims.service.inventory.SalesService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * INTENT-DISTILL D1: 只读续句的参数来源优先级与分页, 跑在两个产品真实入口上:
 * 普通入口 {@link IntentExecutionOrchestrator#execute} 与 SSE {@code SseStreamingService#executeStreamAsync}。
 *
 * <p>入口之下全是真的: {@link ToolDispatchService}、规则时间归一、{@link ConversationMemoryServiceImpl}
 * (仓储换成内存表)、{@link OrderListTool} / {@link MaterialBatchQueryTool} / {@link ProductSalesRankingTool};
 * 只有识别 (模型) 和数据库服务是桩。识别桩按句子返回意图 —— 本测试守的是「识别之后参数怎么合并」。
 */
@DisplayName("只读续句: 本轮 > 同一目标已确认 > 默认; 页码只由程序给出 (两个入口)")
class ReadTurnParameterEntryContractTest {
    /** 同一 JVM 里别的测试可能留下「隐藏价格」的线程状态（线上由 PriceSensitiveContextFilter 清）。 */
    @org.junit.jupiter.api.BeforeEach
    @org.junit.jupiter.api.AfterEach
    void isolatePriceContext() {
        com.cretas.aims.security.PriceSensitiveContext.clear();
    }


    enum Entry { ORDINARY, SSE }

    private static final String FACTORY = "F006";
    private static final long USER = 1309L;
    private static final String ROLE = "factory_super_admin";
    private static final String SESSION = "d1-session";

    private final LocalDate today = LocalDate.now();
    private final LocalDate lastMonthStart = today.minusMonths(1).withDayOfMonth(1);
    private final LocalDate lastMonthEnd = lastMonthStart.withDayOfMonth(lastMonthStart.lengthOfMonth());
    private final LocalDate thisMonthStart = today.withDayOfMonth(1);
    private final LocalDate thisMonthEnd = today.withDayOfMonth(today.lengthOfMonth());
    private final LocalDate lastWeekStart = today.minusDays(6);

    @ParameterizedTest
    @EnumSource(Entry.class)
    void periodSuffixKeepsOrderDatesAndInvalidCalendarDaysStillFail(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        for (String text : List.of("查询本月期间的订单", "查询上周期间的订单", "查询2026-02-30的订单")) {
            h.recognize(text, h.orderList);
        }
        var month = h.say("查询本月期间的订单");
        assertThat(month.getStatus()).as(month.getMessage()).isEqualTo("SUCCESS");
        assertThat(h.mapper.writeValueAsString(month.getResultData())).contains("SO-1");
        var week = h.say("查询上周期间的订单");
        assertThat(week.getStatus()).as(week.getMessage()).isEqualTo("SUCCESS");
        LocalDate monday = today.with(java.time.DayOfWeek.MONDAY);
        verify(h.sales).getSalesOrdersFiltered(FACTORY, null, thisMonthStart, thisMonthEnd, 1, 20);
        verify(h.sales).getSalesOrdersFiltered(FACTORY, null, monday.minusWeeks(1), monday.minusDays(1), 1, 20);
        var invalid = h.say("查询2026-02-30的订单");
        assertThat(invalid.getStatus()).isEqualTo("FAILED");
        assertThat(invalid.getMessage()).contains("日期无效");
        verify(h.sales, times(2)).getSalesOrdersFiltered(anyString(), any(), any(), any(), anyInt(), anyInt());
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void verifiedOrderListHasLocalizedDatesAndRowsAtBothEntries(Entry entry) throws Exception {
        for (String[] sample : List.of(
                new String[]{"en-US", "List the orders during this month", "Sales orders from ", " to "},
                new String[]{"it-IT", "Elenca gli ordini di questo mese", "Ordini di vendita dal ", " al "},
                new String[]{"it-IT", "List the orders during this month", "Ordini di vendita dal ", " al "},
                new String[]{"en-US", "Elenca gli ordini di questo mese", "Sales orders from ", " to "})) {
            Harness h = new Harness(entry);
            h.bindPriceActor(ROLE);
            h.recognize(sample[1], h.orderList);
            try (var scope = RequestLocaleContext.bind(sample[0])) {
                var reply = h.say(sample[1]);
                assertThat(reply.getStatus()).as(reply.getMessage()).isEqualTo("SUCCESS");
                assertThat(reply.getIntentCode()).isEqualTo("ORDER_LIST");
                String summary = sample[2] + thisMonthStart + sample[3] + thisMonthEnd + ": 45.";
                String limit = "it-IT".equals(sample[0]) ? "Sono mostrati i primi 5 ordini di questa pagina."
                        : "Showing the first 5 orders on this page.";
                assertThat(reply.getMessage()).contains(summary, "SO-1", "SO-5", limit).doesNotContain("SO-6");
                assertThat(reply.getFormattedText()).contains(summary, "SO-1", "SO-5", limit).doesNotContain("SO-6");
                verify(h.sales).getSalesOrdersFiltered(FACTORY, null, thisMonthStart, thisMonthEnd, 1, 20);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void removedWeightRoutesKeepMainReply(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        for (var question : Map.of("本月入库重量", h.inventoryReport, "本月成品入库总重量是多少公斤", h.abacaWeight,
                "本月原料入库重量是多少", h.materialBatches).entrySet()) {
            h.recognize(question.getKey(), question.getValue());
            var reply = h.say(question.getKey());
            var evidence = Map.of("entry", entry.name(), "question", question.getKey(), "intent", reply.getIntentCode(),
                    "status", reply.getStatus(), "text", reply.getMessage(), "formatted",
                    java.util.Objects.toString(reply.getFormattedText(), ""));
            System.out.println("B291_PARITY " + h.mapper.writer().with(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII)
                    .writeValueAsString(evidence));
            assertThat(reply.getIntentCode()).isEqualTo(question.getValue().getIntentCode());
            assertThat(h.mapper.writeValueAsString(reply.getResultData())).doesNotContain("inboundWeightByUnit");
        }
        verify(h.reportService).getInventoryReport(eq(FACTORY), any());
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void exactReceiptReadStillRetriesAndRunsD7WithoutCaching(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        DashScopeClient extractionClient = mock(DashScopeClient.class);
        var extraction = mock(com.cretas.aims.ai.dto.ChatCompletionResponse.class);
        when(extractionClient.chatWithTools(anyString(), anyString(), org.mockito.ArgumentMatchers.anyList(), any())).thenReturn(extraction);
        when(extractionClient.hasToolCalls(extraction)).thenReturn(true);
        when(extractionClient.getFirstToolCall(extraction)).thenReturn(com.cretas.aims.ai.dto.ToolCall.of("test", "extract_parameters", "{}"));
        ReflectionTestUtils.setField(h.dispatch, "dashScopeClient", extractionClient);
        var extractionSchema = new HashMap<String, Object>(h.materialTool.getParametersSchema());
        extractionSchema.put("required", List.of("batchNumber"));
        org.mockito.Mockito.doReturn(extractionSchema).when(h.materialTool).getParametersSchema();
        String text = "今天入库的原料批次";
        h.recognize(text, h.materialBatches);
        var today = LocalDate.now();
        when(h.materials.getMaterialBatchList(eq(FACTORY), any(PageRequest.class),
                eq(new MaterialBatchListFilter(null, today, today)))).thenReturn(PageResponse.of(
                        List.of(MaterialBatchDTO.builder().batchNumber("RECEIPT-TODAY").build()), 1, 20, 1L));
        org.mockito.Mockito.doThrow(new IllegalStateException("temporary fixture failure")).doCallRealMethod()
                .when(h.materialTool).execute(any(), anyMap());
        when(h.correction.analyzeAndCorrect(eq(text), eq("material_batch_query"), anyMap(),
                eq("temporary fixture failure"), any(), eq(1)))
                .thenAnswer(call -> CorrectionAgentService.CorrectionResult.withCorrection("retry",
                        Map.copyOf(call.<Map<String, Object>>getArgument(2)), "RETRY", null, 1));
        org.mockito.Mockito.doReturn(false).when(h.dispatch).isResultClearlyValid(anyString());
        when(h.validator.validate(eq(text), eq("material_batch_query"), anyMap(), anyString()))
                .thenReturn(ToolResultValidatorService.ValidationResult.valid());
        var savedCall = new com.cretas.aims.entity.calibration.ToolCallRecord();
        savedCall.setId(1L);
        when(h.redundancy.recordToolCall(any())).thenReturn(savedCall);
        when(h.redundancy.isRedundant(eq(SESSION), eq("material_batch_query"), anyMap()))
                .thenReturn(true);
        when(h.redundancy.getCachedResult(eq(SESSION), eq("material_batch_query"), anyMap()))
                .thenReturn(java.util.Optional.of("{\"success\":true,\"message\":\"旧的全量批次\"}"));
        var reply = h.say(text);
        verify(extractionClient).chatWithTools(anyString(), anyString(), org.mockito.ArgumentMatchers.anyList(), any());
        assertThat(h.mapper.writeValueAsString(reply.getResultData())).contains("RECEIPT-TODAY");
        assertThat(reply.getMessage()).doesNotContain("旧的全量批次");
        verify(h.materialTool, times(2)).execute(any(), anyMap());
        verify(h.validator).validate(eq(text), eq("material_batch_query"), anyMap(), anyString());
        verify(h.redundancy, never()).isRedundant(eq(SESSION), eq("material_batch_query"), anyMap());
        verify(h.redundancy, never()).getCachedResult(eq(SESSION), eq("material_batch_query"), anyMap());
        verify(h.redundancy, never()).cacheResult(eq(SESSION), eq("material_batch_query"), anyMap(), anyString(), eq(1L));
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void receiptPaginationKeepsAbsoluteDatesAfterMidnight(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        String text = "今天入库的原料批次";
        var utc = java.time.ZoneOffset.UTC;
        var beforeMidnight = LocalDate.of(2026, 11, 24);
        ReflectionTestUtils.setField(h.dispatch, "receiptClock",
                java.time.Clock.fixed(beforeMidnight.atTime(23, 59).toInstant(utc), utc));
        h.recognize(text, h.materialBatches);
        h.recognize("下一页", h.paginationNext);
        var filter = new MaterialBatchListFilter(null, beforeMidnight, beforeMidnight);
        when(h.materials.getMaterialBatchList(eq(FACTORY), any(PageRequest.class), eq(filter))).thenAnswer(call -> {
            PageRequest page = call.getArgument(1);
            return PageResponse.of(List.of(MaterialBatchDTO.builder().batchNumber("RECEIPT-" + page.getPage()).build()),
                    page.getPage(), page.getSize(), page.getSize() + 1L);
        });
        var first = h.say(text);
        var snapshot = h.mapper.valueToTree(first.getMetadata().get("readQuery")).path("params");
        assertThat(snapshot.path("startDate").asText()).isEqualTo(beforeMidnight.toString());
        assertThat(snapshot.path("endDate").asText()).isEqualTo(beforeMidnight.toString());
        ReflectionTestUtils.setField(h.dispatch, "receiptClock",
                java.time.Clock.fixed(beforeMidnight.plusDays(1).atStartOfDay().toInstant(utc), utc));
        var second = h.say("下一页");
        assertThat(h.mapper.writeValueAsString(second.getResultData())).contains("RECEIPT-2").doesNotContain("RECEIPT-1");
        verify(h.materials).getMaterialBatchList(eq(FACTORY),
                org.mockito.ArgumentMatchers.argThat(page -> page.getPage() == 2), eq(filter));
    }

    // ------------------------------------------------------------------ 只改时间, 状态沿用

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("priceRoles")
    void materialBatchAmountsFollowWebPermissionAcrossFirstPageAndFollowUp(
            Entry entry, String role, boolean allowed) throws Exception {
        Harness h = new Harness(entry);
        h.mapper.disable(com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        h.bindPriceActorWithMaterialPermissions(role, "viewer".equals(role) && allowed);
        String question = "今天入库的原料批次";
        h.recognize(question, h.materialBatches);
        h.recognize("下一页", h.paginationNext);
        when(h.materials.getMaterialBatchList(eq(FACTORY), any(PageRequest.class),
                any(MaterialBatchListFilter.class))).thenAnswer(call -> {
            PageRequest page = call.getArgument(1);
            var row = MaterialBatchDTO.builder().batchNumber("PRICE-PAGE-" + page.getPage())
                    .receiptQuantity(new BigDecimal("27.5")).currentQuantity(new BigDecimal("13.5"))
                    .receiptDate(LocalDate.of(2026, 1, 10))
                    .unitPrice(new BigDecimal("43210.29")).totalValue(new BigDecimal("987654.31"))
                    .totalPrice(new BigDecimal("456783.42")).build();
            return PageResponse.of(List.of(row), page.getPage(), page.getSize(), page.getSize() + 1L);
        });
        var first = h.say(question);
        var next = h.say("下一页");
        if ("platform_admin".equals(role) || "no_factory".equals(role)) {
            assertThat(List.of(first, next)).allSatisfy(response -> {
                assertThat(response.getStatus()).isEqualTo("SESSION_OWNERSHIP_DENIED");
                assertThat(response.getResultData()).isNull();
            });
            verify(h.materials, never()).getMaterialBatchList(eq(FACTORY), any(PageRequest.class),
                    any(MaterialBatchListFilter.class));
            if (h.sse != null) h.sse.destroy();
            return;
        }
        for (var response : List.of(first, next)) {
            int page = response == first ? 1 : 2;
            assertThat(response.getStatus()).as("page=%s: %s", page, response.getMessage()).isEqualTo("SUCCESS");
            var wire = h.mapper.readTree(h.mapper.writeValueAsString(response));
            assertThat(wire.at("/resultData/currentPage").intValue()).isEqualTo(page);
            var row = wire.at("/resultData/content/0");
            assertThat(row.path("batchNumber").asText()).isEqualTo("PRICE-PAGE-" + page);
            assertThat(row.path("receiptQuantity").decimalValue()).isEqualByComparingTo("27.5");
            assertThat(row.path("currentQuantity").decimalValue()).isEqualByComparingTo("13.5");
            com.fasterxml.jackson.databind.JsonNode expectedDate = h.mapper.valueToTree(LocalDate.of(2026, 1, 10));
            assertThat(row.path("receiptDate")).isEqualTo(expectedDate);
            if (allowed) {
                assertThat(row.path("unitPrice").decimalValue()).isEqualByComparingTo("43210.29");
                assertThat(row.path("totalValue").decimalValue()).isEqualByComparingTo("987654.31");
                assertThat(row.path("totalPrice").decimalValue()).isEqualByComparingTo("456783.42");
            } else {
                assertThat(row.path("unitPrice").isNull()).isTrue();
                assertThat(row.path("totalValue").isNull()).isTrue();
                assertThat(row.path("totalPrice").isNull()).isTrue();
                assertThat(wire.toString()).doesNotContain("43210.29", "987654.31", "456783.42");
            }
            if (("viewer".equals(role) || "factory_super_admin".equals(role)) && page == 2) {
                System.out.printf("TOOL_PRICE_WEB_FIXTURE %s %s %s%n", entry, role, row);
            }
        }
        if (!allowed) {
            assertThat(h.mapper.writeValueAsString(h.memory.getContext(SESSION)))
                    .contains("PRICE-PAGE-2").doesNotContain("43210.29", "987654.31", "456783.42");
        }
        if (h.sse != null) h.sse.destroy();
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void oldUnscopedBatchCacheIsNeverReturned(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.bindPriceActor("viewer");
        String question = "查询原料批次";
        h.recognize(question, h.materialBatches);
        when(h.redundancy.isRedundant(eq(SESSION), eq("material_batch_query"), anyMap())).thenReturn(true);
        when(h.redundancy.getCachedResult(eq(SESSION), eq("material_batch_query"), anyMap()))
                .thenReturn(Optional.of("{\"success\":true,\"data\":{\"content\":[{\"totalValue\":998877.11}]}}"));
        when(h.materials.getMaterialBatchList(eq(FACTORY), any(PageRequest.class), any(MaterialBatchListFilter.class)))
                .thenReturn(PageResponse.of(List.of(MaterialBatchDTO.builder().batchNumber("LIVE-BATCH")
                        .totalValue(new BigDecimal("887766.11")).build()), 1, 20, 1L));
        var response = h.say(question);
        assertThat(h.mapper.writeValueAsString(response)).contains("LIVE-BATCH")
                .doesNotContain("998877.11", "887766.11");
        verify(h.redundancy).getCachedResult(eq(SESSION), eq("material_batch_query"), anyMap());
        verify(h.materials).getMaterialBatchList(eq(FACTORY), any(PageRequest.class), any(MaterialBatchListFilter.class));
        if (h.sse != null) h.sse.destroy();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void inventoryScopeAndPriceAccessAtExecute(boolean canSeePrices) throws Exception {
        Harness h = new Harness(Entry.ORDINARY);
        h.bindPriceActor("finance_manager", canSeePrices);
        // The report itself is price-gated. Replace the shared fixture's allow-all tool check.
        var guard = new com.cretas.aims.ai.tool.ToolRbacGuard();
        var permissions = (com.cretas.aims.service.impl.PermissionServiceImpl)
                ReflectionTestUtils.getField(h.activePriceAdvice, "permissionService");
        org.mockito.Mockito.doReturn(canSeePrices).when(permissions)
                .hasPermission(any(com.cretas.aims.entity.User.class), eq("finance:read"));
        ReflectionTestUtils.setField(guard, "userRepository",
                ReflectionTestUtils.getField(h.activePriceAdvice, "userRepository"));
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        var enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        ReflectionTestUtils.setField(h.dispatch, "toolRbacEnforcer", enforcer);
        h.matchMethod = IntentMatchResult.MatchMethod.LLM;
        String question = "成品当前库存";
        h.recognize(question, h.inventoryReport);
        when(h.reportService.getInventoryReport(eq(FACTORY), any()))
                .thenReturn(Map.of("totalValue", new BigDecimal("154373.28"), "totalBatches", 288));

        var pipeline = OrdinaryEntryPipeline.pipeline(h.orchestrator, new RecognitionHistoryResolver(h.memory));
        try {
            var facade = new com.cretas.aims.service.impl.IntentExecutorServiceImpl(h.orchestrator, pipeline, null, null);
            ReflectionTestUtils.setField(facade, "streamTurnCollector", new StreamTurnCollector(pipeline, h.orchestrator));
            var jwt = mock(com.cretas.aims.utils.JwtUtil.class);
            when(jwt.getUserIdFromToken("test-token")).thenReturn(USER);
            when(jwt.getRoleFromToken("test-token")).thenReturn(h.executionRole);
            var controller = new com.cretas.aims.controller.AIIntentConfigController(
                    h.recognizer, facade, null, null, null, jwt, mock(IntentConfigManagementService.class));
            var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                    .setControllerAdvice(h.activePriceAdvice).build();
            var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .post("/api/mobile/F006/ai-intents/execute")
                            .header("Authorization", "Bearer test-token")
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, h.currentActor)
                            .contentType("application/json")
                            .content(h.mapper.writeValueAsBytes(Map.of("userInput", question, "mode", "READ"))))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
                    .andReturn().getResponse().getContentAsByteArray();
            var reply = h.mapper.readTree(response).path("data");
            assertThat(reply.path("intentCode").asText()).as(reply.toString()).isEqualTo("REPORT_INVENTORY");
            if (!canSeePrices) {
                assertThat(reply.path("status").asText()).as(reply.toString()).isEqualTo("PERMISSION_DENIED");
                verify(h.reportService, never()).getInventoryReport(anyString(), any());
                assertThat(h.mapper.readTree(response).toString().replace(",", "")).doesNotContain("154373.28", "totalValue");
                return;
            }
            verify(h.reportService).getInventoryReport(eq(FACTORY), any());
            String text = reply.path("formattedText").asText();
            assertThat(text).as(reply.toString()).contains("288");
            assertThat(reply.at("/resultData/data/totalBatches").asInt()).isEqualTo(288);
            assertThat(text.replace(",", "")).contains("154373.28");
            assertThat(reply.at("/resultData/data/totalValue").decimalValue()).isEqualByComparingTo("154373.28");
            String scope = "原料库存（不含成品）";
            assertThat(text).contains(scope);
            assertThat(reply.path("message").asText()).contains(scope);
            assertThat(reply.at("/resultData/inventoryScope").asText()).isEqualTo(scope);
        } finally {
            pipeline.destroy();
        }
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> priceRoles() {
        var roles = Map.of("factory_super_admin", true, "finance_manager", true, "warehouse_manager", false,
                "viewer", false, "no_factory", false, "platform_admin", false);
        return java.util.Arrays.stream(Entry.values()).flatMap(entry -> java.util.stream.Stream.concat(
                roles.entrySet().stream()
                        .map(role -> org.junit.jupiter.params.provider.Arguments.of(entry, role.getKey(), role.getValue())),
                java.util.stream.Stream.of(org.junit.jupiter.params.provider.Arguments.of(entry, "viewer", true))));
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> priceCacheOrders() {
        return java.util.Arrays.stream(Entry.values()).flatMap(entry ->
                java.util.stream.Stream.of(true, false).flatMap(firstCanView ->
                        java.util.stream.Stream.of(
                                org.junit.jupiter.params.provider.Arguments.of(entry, firstCanView, false),
                                org.junit.jupiter.params.provider.Arguments.of(entry, firstCanView, true))));
    }

    private record BomCacheFixture(Harness h,
            com.cretas.aims.ai.tool.impl.report.ReportBomCostRankTool tool,
            com.cretas.aims.service.BomService bom, String question, BigDecimal amount,
            Map<Map<String, Object>, String> entries, java.util.concurrent.atomic.AtomicReference<Runnable> atLookup) {
        void assertPrice(IntentExecuteResponse response, boolean canView) throws Exception {
            assertThat(response.getStatus()).isEqualTo("SUCCESS");
            var wire = h.mapper.readTree(h.mapper.writeValueAsString(response));
            assertThat(wire.has("toolReadPriceGuard") || wire.has("toolReadPriceVerified")).isFalse();
            var table = wire.at("/resultData/data/rows");
            var chart = wire.at("/resultData/data/charts/0/option/series/0/data");
            if (canView) {
                assertThat(response.getMessage()).contains(amount.toPlainString());
                assertThat(response.getFormattedText()).contains(amount.toPlainString());
                assertThat(chart.path(0).decimalValue()).isEqualByComparingTo(amount);
                assertThat(table.at("/0/totalCost").decimalValue()).isEqualByComparingTo(amount);
            } else {
                assertThat(response.getMessage()).contains("按当前账号权限不显示").doesNotContain(amount.toPlainString());
                assertThat(response.getFormattedText()).contains("按当前账号权限不显示").doesNotContain(amount.toPlainString());
                assertThat(chart.isMissingNode()).isTrue();
                assertThat(table.isMissingNode()).isTrue();
            }
        }
    }

    private static BomCacheFixture bomCacheFixture(Entry entry) throws Exception {
        var h = new Harness(entry);
        // Keep the cache/replay contract on a cacheable test tool. The production rank always bypasses
        // this cache and is covered under its real name by OperationalCostToolsContractTest.
        var tool = org.mockito.Mockito.spy(new com.cretas.aims.ai.tool.impl.report.ReportBomCostRankTool());
        org.mockito.Mockito.doReturn("report_cache_fixture").when(tool).getToolName();
        var resolver = mock(com.cretas.aims.security.PriceMaskResolver.class);
        org.mockito.stubbing.Answer<Boolean> masked = call -> !h.activePriceAdvice.showsSpec(USER,
                com.cretas.aims.security.PriceFieldResponseAdvice.FINANCE_READ_PERMISSION);
        when(resolver.shouldMaskOperationalCost()).thenAnswer(masked);
        when(resolver.shouldMaskOperationalCost(org.mockito.ArgumentMatchers.nullable(String.class))).thenAnswer(masked);
        ReflectionTestUtils.setField(tool, "priceMaskResolver", resolver);
        String name = tool.getToolName();
        var products = mock(com.cretas.aims.repository.ProductTypeRepository.class);
        var bom = mock(com.cretas.aims.service.BomService.class);
        var product = new com.cretas.aims.entity.ProductType();
        product.setId("BOM-PRODUCT");
        product.setName("合成预制菜");
        when(products.findByFactoryIdAndIsActiveTrue(FACTORY)).thenReturn(List.of(product));
        var amount = new BigDecimal("41235.67");
        when(bom.getProductTypesWithBom(FACTORY)).thenReturn(List.of(product.getId()));
        when(bom.calculateProductCost(FACTORY, product.getId())).thenReturn(
                com.cretas.aims.dto.bom.BomCostSummaryDTO.builder().totalCost(amount).costUnit("元/盒")
                        .materialCosts(List.of(com.cretas.aims.dto.bom.BomCostSummaryDTO.MaterialCostItem.builder()
                                .materialName("合成包材").unitPrice(amount).subtotal(amount).build())).build());
        ReflectionTestUtils.setField(tool, "productTypeRepository", products);
        ReflectionTestUtils.setField(tool, "bomService", bom);
        ReflectionTestUtils.setField(tool, "objectMapper", h.mapper);
        String question = "查询本厂包材成本明细排行";
        h.recognize(question, Harness.intent("REPORT_BOM_COST_RANK", "BOM 成本排行", name));
        when(h.registry.getExecutor(name)).thenReturn(Optional.of(tool));
        var entries = new HashMap<Map<String, Object>, String>();
        var atLookup = new java.util.concurrent.atomic.AtomicReference<Runnable>();
        when(h.redundancy.isRedundant(eq(SESSION), eq(name), anyMap())).thenAnswer(call -> {
            Runnable transition = atLookup.getAndSet(null);
            if (transition != null) transition.run();
            return entries.containsKey(call.getArgument(2));
        });
        when(h.redundancy.getCachedResult(eq(SESSION), eq(name), anyMap()))
                .thenAnswer(call -> Optional.ofNullable(entries.get(call.getArgument(2))));
        when(h.redundancy.recordToolCall(any(com.cretas.aims.entity.calibration.ToolCallRecord.class)))
                .thenAnswer(call -> {
                    com.cretas.aims.entity.calibration.ToolCallRecord record = call.getArgument(0);
                    record.setId(1L);
                    return record;
                });
        org.mockito.Mockito.doAnswer(call -> {
            entries.put(new HashMap<>(call.getArgument(2)), call.getArgument(3));
            return null;
        }).when(h.redundancy).cacheResult(eq(SESSION), eq(name), anyMap(), anyString(), eq(1L));
        return new BomCacheFixture(h, tool, bom, question, amount, entries, atLookup);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("priceCacheOrders")
    void bomCostCacheUsesTheSameScopeForLookupAndWrite(Entry entry, boolean firstCanView, boolean keepRole)
            throws Exception {
        var fixture = bomCacheFixture(entry);
        var h = fixture.h();
        for (boolean canView : List.of(firstCanView, !firstCanView)) {
            if (keepRole) {
                h.bindPriceActor("viewer", canView);
            } else {
                h.bindPriceActor(canView ? ROLE : "viewer");
            }
            ReflectionTestUtils.setField(fixture.tool(), "priceView", h.activePriceAdvice);
            for (int i = 0; i < 2; i++) {
                fixture.assertPrice(h.say(fixture.question()), canView);
            }
        }
        assertThat(fixture.entries()).hasSize(2);
        verify(fixture.tool(), times(2)).execute(any(), anyMap());
        verify(fixture.bom()).calculateProductCost(FACTORY, "BOM-PRODUCT");
        if (h.sse != null) h.sse.destroy();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("priceCacheOrders")
    void midTurnPriceChangeRegeneratesTextChartAndTable(Entry entry, boolean initiallyGranted, boolean warm)
            throws Exception {
        var fixture = bomCacheFixture(entry);
        var h = fixture.h();
        var grant = new java.util.concurrent.atomic.AtomicBoolean(initiallyGranted);
        h.bindPriceActorWithPriceGrants("viewer", grant::get);
        ReflectionTestUtils.setField(fixture.tool(), "priceView", h.activePriceAdvice);
        if (warm) fixture.assertPrice(h.say(fixture.question()), initiallyGranted);

        fixture.atLookup().set(() -> grant.set(!initiallyGranted));
        var regenerated = h.say(fixture.question());
        assertThat(fixture.atLookup().get()).isNull();
        fixture.assertPrice(regenerated, !initiallyGranted);
        fixture.assertPrice(h.say(fixture.question()), !initiallyGranted);

        verify(fixture.tool(), times(2)).execute(any(), anyMap());
        verify(fixture.bom()).calculateProductCost(FACTORY, "BOM-PRODUCT");
        if (h.sse != null) h.sse.destroy();
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void publicationMasksEverythingIfPriceChangesDuringTheOneReplay(Entry entry) throws Exception {
        var fixture = bomCacheFixture(entry);
        var h = fixture.h();
        var grant = new java.util.concurrent.atomic.AtomicBoolean(true);
        h.bindPriceActorWithPriceGrants("viewer", grant::get);
        ReflectionTestUtils.setField(fixture.tool(), "priceView", h.activePriceAdvice);
        fixture.assertPrice(h.say(fixture.question()), true);

        fixture.atLookup().set(() -> grant.set(false));
        org.mockito.Mockito.doAnswer(call -> {
            Object result = call.callRealMethod();
            grant.set(true);
            return result;
        }).when(fixture.tool()).execute(any(), anyMap());
        var response = h.say(fixture.question());
        assertThat(response.getStatus()).isEqualTo("NO_PERMISSION");
        assertThat(response.getMessage()).contains("按当前账号权限不显示");
        assertThat(response.getFormattedText()).isEqualTo(response.getMessage());
        assertThat(response.getResultData()).isNull();
        assertThat(h.mapper.writeValueAsString(response)).doesNotContain(fixture.amount().toPlainString());
        verify(fixture.tool(), times(2)).execute(any(), anyMap());
        if (h.sse != null) h.sse.destroy();
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void malformedCachePayloadIsReplacedWithAReplayableResult(Entry entry) throws Exception {
        var fixture = bomCacheFixture(entry);
        var h = fixture.h();
        h.bindPriceActor(ROLE);
        ReflectionTestUtils.setField(fixture.tool(), "priceView", h.activePriceAdvice);
        fixture.assertPrice(h.say(fixture.question()), true);
        fixture.entries().replaceAll((key, value) ->
                "{\"payload\":\"not JSON\",\"visiblePriceKeys\":[]}");

        fixture.assertPrice(h.say(fixture.question()), true);
        assertThat(fixture.entries()).hasSize(1);
        var repaired = PriceScopedToolResult.read(h.mapper, fixture.entries().values().iterator().next());
        assertThat(repaired).isNotNull();
        fixture.assertPrice(h.say(fixture.question()), true);
        verify(fixture.tool(), times(2)).execute(any(), anyMap());
        if (h.sse != null) h.sse.destroy();
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void realReturnOrderEmptyPageKeepsItsMessageAndShape(Entry entry) throws Exception {
        var h = new Harness(entry);
        h.bindPriceActor("viewer");
        var tool = new com.cretas.aims.ai.tool.impl.returnorder.ReturnOrderListTool();
        var service = mock(com.cretas.aims.service.inventory.ReturnOrderService.class);
        when(service.getReturnOrders(eq(FACTORY), any(), any(), anyInt(), anyInt()))
                .thenReturn(PageResponse.of(List.of(), 1, 10, 0L));
        ReflectionTestUtils.setField(tool, "returnOrderService", service);
        ReflectionTestUtils.setField(tool, "objectMapper", h.mapper);
        ReflectionTestUtils.setField(tool, "priceView", ReflectionTestUtils.getField(h.materialTool, "priceView"));
        String question = "查询退货记录";
        h.recognize(question, Harness.intent("RETURN_ORDER_LIST", "退货列表", tool.getToolName()));
        when(h.registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        var result = h.say(question);
        assertThat(result.getStatus()).isEqualTo("SUCCESS");
        assertThat(result.getMessage()).contains("当前没有退货单记录");
        com.fasterxml.jackson.databind.JsonNode body = h.mapper.valueToTree(result.getResultData());
        assertThat(body.path("data")).isEqualTo(h.mapper.readTree("{\"content\":[],\"totalElements\":0}"));
        verify(service).getReturnOrders(eq(FACTORY), any(), any(), anyInt(), anyInt());
        if (h.sse != null) h.sse.destroy();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("「查上个月已确认的销售订单」→「时间改成本月」: 只改时间, 状态沿用, 页码回到默认")
    void correctingTheTimeKeepsTheConfirmedStatus(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("查上个月已确认的销售订单", h.orderList);
        h.recognize("时间改成本月", h.orderList);

        IntentExecuteResponse first = h.say("查上个月已确认的销售订单");
        IntentExecuteResponse second = h.say("时间改成本月");

        assertThat(first.getStatus()).as(first.getMessage()).isIn("SUCCESS", "COMPLETED");
        assertThat(second.getStatus()).as(second.getMessage()).isIn("SUCCESS", "COMPLETED");
        verify(h.sales).getSalesOrdersFiltered(eq(FACTORY), eq(SalesOrderStatus.CONFIRMED),
                eq(lastMonthStart), eq(lastMonthEnd), eq(1), eq(20));
        verify(h.sales).getSalesOrdersFiltered(eq(FACTORY), eq(SalesOrderStatus.CONFIRMED),
                eq(thisMonthStart), eq(thisMonthEnd), eq(1), eq(20));
        Map<String, Object> sources = sources(second);
        assertThat(sources).containsEntry("status", "INHERITED")
                .containsEntry("startDate", "CURRENT_TURN").containsEntry("endDate", "CURRENT_TURN")
                .containsEntry("page", "DEFAULT").containsEntry("size", "DEFAULT");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("本轮明确改了状态: 本轮的状态盖过上一轮的, 时间沿用")
    void anExplicitCorrectionWinsOverTheConfirmedValue(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("查上个月已确认的销售订单", h.orderList);
        h.recognize("改成已完成的", h.orderList);

        h.say("查上个月已确认的销售订单");
        IntentExecuteResponse second = h.say("改成已完成的");

        assertThat(second.getStatus()).as(second.getMessage()).isIn("SUCCESS", "COMPLETED");
        verify(h.sales).getSalesOrdersFiltered(eq(FACTORY), eq(SalesOrderStatus.COMPLETED),
                eq(lastMonthStart), eq(lastMonthEnd), eq(1), eq(20));
        assertThat(sources(second)).containsEntry("status", "CURRENT_TURN").containsEntry("startDate", "INHERITED");
    }

    // ------------------------------------------------------------------ 换目标不继承

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("「查上个月已确认的销售订单」→「查今天入库的原料」: 原料查询不继承订单的状态与时间")
    void switchingTargetInheritsNothing(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("查上个月已确认的销售订单", h.orderList);
        h.recognize("查今天入库的原料", h.materialBatches);

        h.say("查上个月已确认的销售订单");
        IntentExecuteResponse second = h.say("查今天入库的原料");

        assertThat(second.getStatus()).as(second.getMessage()).isIn("SUCCESS", "COMPLETED");
        ArgumentCaptor<PageRequest> page = ArgumentCaptor.forClass(PageRequest.class);
        ArgumentCaptor<MaterialBatchListFilter> filter = ArgumentCaptor.forClass(MaterialBatchListFilter.class);
        verify(h.materials).getMaterialBatchList(eq(FACTORY), page.capture(), filter.capture());
        assertThat(page.getValue().getStatus()).isNull();
        assertThat(filter.getValue().receiptFrom()).isEqualTo(today);
        assertThat(filter.getValue().receiptTo()).isEqualTo(today);
        assertThat(sources(second)).doesNotContainValue("INHERITED");
    }

    // ------------------------------------------------------------------ 分页

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("「每页 3 条」→「下一页」: 两页窗口各 3 条、不重叠, 第二页页码由服务端给出")
    void pageSizeThreeThenNextPageGivesTwoAdjacentWindows(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("查销售订单，每页3条", h.orderList);
        h.recognize("下一页", h.paginationNext);

        IntentExecuteResponse first = h.say("查销售订单，每页3条");
        IntentExecuteResponse second = h.say("下一页");

        assertThat(first.getStatus()).as(first.getMessage()).isIn("SUCCESS", "COMPLETED");
        assertThat(second.getStatus()).as(second.getMessage()).isIn("SUCCESS", "COMPLETED");
        // 没说时间 = 默认最近 7 天 (口径 1); 第二页沿用同一窗口
        verify(h.sales).getSalesOrdersFiltered(eq(FACTORY), isNull(), eq(lastWeekStart), eq(today), eq(1), eq(3));
        verify(h.sales).getSalesOrdersFiltered(eq(FACTORY), isNull(), eq(lastWeekStart), eq(today), eq(2), eq(3));
        verify(h.sales, never()).getSalesOrdersFiltered(anyString(), any(), any(), any(), anyInt(), eq(20));
        verify(h.sales, never()).getSalesOrders(anyString(), anyInt(), anyInt());
        List<String> pageOne = orderNumbers(first);
        List<String> pageTwo = orderNumbers(second);
        assertThat(pageOne).containsExactly("SO-1", "SO-2", "SO-3");
        assertThat(pageTwo).containsExactly("SO-4", "SO-5", "SO-6");
        assertThat(sources(first)).containsEntry("size", "CURRENT_TURN");
        assertThat(sources(second)).containsEntry("page", "SERVER_PAGE").containsEntry("size", "INHERITED");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("工具不支持按页查看: 明确拒绝, 不按默认分页悄悄执行")
    void pagingATooThatCannotPageIsRefused(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("上个月产品销售排行，看第2页", h.salesRanking);

        IntentExecuteResponse response = h.say("上个月产品销售排行，看第2页");

        assertThat(response.getStatus()).isEqualTo("PAGINATION_REFUSED");
        assertThat(response.getMessage()).isEqualTo("这页数据翻不了，请重新问一次。");
        verify(h.ranking, never()).rank(anyString(), any(), any());
    }

    // ------------------------------------------------------------------ 不支持的口径

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("「不是金额，是数量」按销量排名，并沿用上一轮日期")
    void correctedQuantityMetricUsesThePreviousDateRange(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        String amountQuestion = "上个月产品销售数量和金额排行，按销售金额排";
        h.recognize("上个月产品销售排行", h.salesRanking);
        h.recognize("不是金额，是数量", h.salesRanking);
        h.recognize(amountQuestion, h.salesRanking);
        org.mockito.Mockito.doReturn(Map.of("metric", "quantity")).when(h.dispatch)
                .extractParametersWithLLM(eq(FACTORY), eq("不是金额，是数量"), any(), anyMap());
        org.mockito.Mockito.doReturn(Map.of("metric", "amount")).when(h.dispatch)
                .extractParametersWithLLM(eq(FACTORY), org.mockito.ArgumentMatchers.contains("按销售金额排"), any(), anyMap());

        IntentExecuteResponse first = h.say("上个月产品销售排行");
        IntentExecuteResponse corrected = h.say("不是金额，是数量");
        IntentExecuteResponse both = h.say(amountQuestion);

        assertThat(first.getStatus()).as(first.getMessage()).isIn("SUCCESS", "COMPLETED");
        assertThat(corrected.getStatus()).as(corrected.getMessage()).isIn("SUCCESS", "COMPLETED");
        assertThat(first.getMessage()).contains("按销售金额排序");
        assertThat(corrected.getMessage()).contains("销售数量排行", "冻品A 10 kg");
        assertThat(corrected.getFormattedText()).contains("销售数量排行", "冻品A 10 kg");
        assertThat(String.valueOf(corrected.getResultData())).contains("冻品A", "rankingsByUnit");
        assertThat(corrected.getMetadata()).doesNotContainKey("readNotices");
        assertThat(sources(corrected)).containsEntry("startDate", "INHERITED").containsEntry("endDate", "INHERITED");
        assertThat(both.getStatus()).as(both.getMessage()).isIn("SUCCESS", "COMPLETED");
        assertThat(both.getMetadata()).doesNotContainKey("readNotices");
        assertThat(both.getMessage()).contains("按销售金额排序").doesNotContain("暂时只能");
        verify(h.ranking, times(2)).rank(eq(FACTORY), eq(lastMonthStart), eq(lastMonthEnd));
        verify(h.ranking).rankQuantity(eq(FACTORY), eq(lastMonthStart), eq(lastMonthEnd));
    }

    // ------------------------------------------------------------------ 口径 1 / 7: 默认时间与默认条数

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("口径 1+7「看看已确认的销售订单」: 没说时间按最近 7 天、每页 20 条, 回复写明时间与总条数")
    void unsaidTimeDefaultsToTheLastSevenDaysAndTwentyRowsWithTheTotal(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("看看已确认的销售订单", h.orderList);

        IntentExecuteResponse response = h.say("看看已确认的销售订单");

        assertThat(response.getStatus()).as(response.getMessage()).isIn("SUCCESS", "COMPLETED");
        verify(h.sales).getSalesOrdersFiltered(eq(FACTORY), eq(SalesOrderStatus.CONFIRMED),
                eq(lastWeekStart), eq(today), eq(1), eq(20));
        assertThat(sources(response)).containsEntry("startDate", "DEFAULT").containsEntry("endDate", "DEFAULT")
                .containsEntry("size", "DEFAULT").containsEntry("status", "CURRENT_TURN");
        String window = lastWeekStart + " 至 " + today;
        String expectedHead = "没说时间，按最近 7 天（" + window + "）查询。\n共 45 条，这里是第 1–20 条（每页 20 条）";
        assertThat(response.getMessage()).startsWith(expectedHead);
        assertThat(response.getFormattedText()).startsWith(expectedHead);
        assertThat(notices(response)).extracting(n -> n.get("kind"))
                .containsExactly("DEFAULT_TIME_RANGE", "PAGED_RESULT");
        assertThat(notices(response).get(1)).containsEntry("total", 45L).containsEntry("size", 20);
        assertThat(orderNumbers(response)).hasSize(20);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("口径 1 阴性对照: 说了时间就按说的时间, 不加默认时间说明")
    void saidTimeIsNotReplacedByTheDefault(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("查上个月的销售订单", h.orderList);

        IntentExecuteResponse response = h.say("查上个月的销售订单");

        assertThat(response.getStatus()).as(response.getMessage()).isIn("SUCCESS", "COMPLETED");
        verify(h.sales).getSalesOrdersFiltered(eq(FACTORY), isNull(), eq(lastMonthStart), eq(lastMonthEnd),
                eq(1), eq(20));
        assertThat(sources(response)).containsEntry("startDate", "CURRENT_TURN");
        assertThat(notices(response)).extracting(n -> n.get("kind")).containsExactly("PAGED_RESULT");
        assertThat(response.getMessage()).doesNotContain("没说时间");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("口径 7: 工具默认 10 条的列表 (原料批次) 在对话里也按 20 条一页; 不声明默认时间的工具不补时间")
    void listToolsWithASmallerDefaultPageAlsoShowTwenty(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("查原料批次", h.materialBatches);

        IntentExecuteResponse response = h.say("查原料批次");

        assertThat(response.getStatus()).as(response.getMessage()).isIn("SUCCESS", "COMPLETED");
        ArgumentCaptor<PageRequest> page = ArgumentCaptor.forClass(PageRequest.class);
        ArgumentCaptor<MaterialBatchListFilter> filter = ArgumentCaptor.forClass(MaterialBatchListFilter.class);
        verify(h.materials).getMaterialBatchList(eq(FACTORY), page.capture(), filter.capture());
        assertThat(page.getValue().getSize()).isEqualTo(20);
        assertThat(filter.getValue().receiptFrom()).isNull();
        assertThat(sources(response)).containsEntry("size", "DEFAULT");
    }

    // ------------------------------------------------------------------ 竞品拒答接线 (PR #1739 M1)

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("问竞争对手的成本: 走真实调度入口被拒 (EXTERNAL_DATA_REFUSED), 成本工具一次都没执行; 问本厂成本照常执行")
    void competitorCostQuestionIsRefusedAtTheEntryAndTheToolNeverRuns(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("竞争对手的卤牛肉成本是多少", h.costQuery);
        h.recognize("本月卤牛肉的总成本是多少", h.costQuery);
        h.recognize("本月卤牛肉成本和上月比", h.costQuery);

        IntentExecuteResponse refused = h.say("竞争对手的卤牛肉成本是多少");
        assertThat(refused.getStatus()).as(refused.getMessage()).isEqualTo("EXTERNAL_DATA_REFUSED");
        assertThat(refused.getMessage()).contains("未执行查询");
        verify(h.costTool, never()).execute(any(), anyMap());

        // 阴性对照: 同一个工具, 本厂问法 / 含「对比」「上月」字样都不拒, 工具真的被执行
        assertThat(h.say("本月卤牛肉的总成本是多少").getStatus()).isNotEqualTo("EXTERNAL_DATA_REFUSED");
        assertThat(h.say("本月卤牛肉成本和上月比").getStatus()).isNotEqualTo("EXTERNAL_DATA_REFUSED");
        verify(h.costTool, times(2)).execute(any(), anyMap());
    }

    // 个人工资明细拒答: 两个真实入口 (普通 + 流式) 都要在识别之前拒, 不落到任何意图 / 工具
    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("问「每个工人的工资是多少」: 两个入口都被拒 (PERSONAL_PAY_REFUSED), 工具一次都没执行; 问总人工成本不拒")
    void personalPayQuestionIsRefusedAtBothEntries(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("本月卤牛肉的总成本是多少", h.costQuery);

        IntentExecuteResponse refused = h.say("每个工人的工资是多少");
        assertThat(refused.getStatus()).as(refused.getMessage()).isEqualTo("PERSONAL_PAY_REFUSED");
        assertThat(refused.getMessage()).contains("不提供").contains("总人工成本");
        verify(h.costTool, never()).execute(any(), anyMap());

        // 阴性对照: 不含个人工资的问法照常执行
        assertThat(h.say("本月卤牛肉的总成本是多少").getStatus()).isNotEqualTo("PERSONAL_PAY_REFUSED");
        verify(h.costTool, times(1)).execute(any(), anyMap());
    }

    // PR #1739 N3: 识别入口把用户原话交给工具 (预处理后的 userInput 里「上月」已被换成日期区间, 工具判环比要读原话)
    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("成本查询: 工具拿到的参数里带用户原话 originalUserInput (和预处理后的 userInput 并存)")
    void costToolReceivesTheOriginalSentence(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        h.recognize("本月卤牛肉成本和上月比", h.costQuery);
        h.say("本月卤牛肉成本和上月比");
        ArgumentCaptor<com.cretas.aims.ai.dto.ToolCall> call = ArgumentCaptor.forClass(com.cretas.aims.ai.dto.ToolCall.class);
        verify(h.costTool).execute(call.capture(), anyMap());
        // 工具的参数 = ToolCall.arguments (JSON)
        assertThat(call.getValue().getFunction().getArguments())
                .contains("\"originalUserInput\":\"本月卤牛肉成本和上月比\"");
    }

    // ------------------------------------------------------------------ helpers

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sources(IntentExecuteResponse response) {
        assertThat(response.getMetadata()).as("metadata of %s", response.getStatus()).isNotNull();
        Object readQuery = response.getMetadata().get(ReadTurnParameters.METADATA_KEY);
        assertThat(readQuery).as("metadata.readQuery").isInstanceOf(Map.class);
        return (Map<String, Object>) ((Map<String, Object>) readQuery).get("sources");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> notices(IntentExecuteResponse response) {
        assertThat(response.getMetadata()).as("metadata of %s", response.getStatus()).isNotNull();
        Object notices = response.getMetadata().get("readNotices");
        assertThat(notices).as("metadata.readNotices").isInstanceOf(List.class);
        return (List<Map<String, Object>>) notices;
    }

    @SuppressWarnings("unchecked")
    private static List<String> orderNumbers(IntentExecuteResponse response) {
        Object data = response.getResultData();
        assertThat(data).isInstanceOf(Map.class);
        Map<String, Object> map = (Map<String, Object>) data;
        if (!map.containsKey("orders") && map.get("data") instanceof Map<?, ?> nested) {
            map = (Map<String, Object>) nested;
        }
        List<String> numbers = new ArrayList<>();
        for (Object row : (List<?>) map.get("orders")) {
            numbers.add(String.valueOf(((Map<?, ?>) row).get("orderNumber")));
        }
        return numbers;
    }

    private static final class Harness {
        private IntentMatchResult.MatchMethod matchMethod = IntentMatchResult.MatchMethod.KEYWORD;
        private final Entry entry;
        private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        private final List<Object[]> events = new ArrayList<>();
        private final AIIntentService recognizer = mock(AIIntentService.class);
        private final SemanticCacheService semanticCache = mock(SemanticCacheService.class);
        private final ToolRegistry registry = mock(ToolRegistry.class);
        private final SalesService sales = mock(SalesService.class);
        private final MaterialBatchService materials = mock(MaterialBatchService.class);
        private final ToolRbacEnforcer toolRbac = mock(ToolRbacEnforcer.class);
        private final MaterialBatchQueryTool materialTool = org.mockito.Mockito.spy(new MaterialBatchQueryTool());
        private final CorrectionAgentService correction = mock(CorrectionAgentService.class);
        private final ToolResultValidatorService validator = mock(ToolResultValidatorService.class);
        private final ReportService reportService = mock(ReportService.class);
        private final ToolCallRedundancyService redundancy = mock(ToolCallRedundancyService.class);
        private final ProductSalesRankingService ranking = mock(ProductSalesRankingService.class);
        private final Map<String, AIIntentConfig> byUtterance = new HashMap<>();
        private final Map<String, ConversationMemory> rows = new HashMap<>();
        private final ConversationMemoryServiceImpl memory;
        private final ToolDispatchService dispatch;
        private final AIIntentConfig orderList;
        private final AIIntentConfig materialBatches;
        private final AIIntentConfig inventoryReport;
        private final AIIntentConfig abacaWeight;
        private final AIIntentConfig salesRanking;
        private final AIIntentConfig paginationNext;
        private final AIIntentConfig costQuery;
        private final com.cretas.aims.ai.tool.impl.report.ReportCostQueryTool costTool =
                org.mockito.Mockito.spy(new com.cretas.aims.ai.tool.impl.report.ReportCostQueryTool());
        private IntentExecutionOrchestrator orchestrator;
        private SseStreamingService sse;
        private String executionRole = ROLE;
        private AuthenticatedActor currentActor = new AuthenticatedActor(
                AuthenticatedActorType.FACTORY_USER, USER, FACTORY, ROLE);
        private final com.cretas.aims.service.impl.ResultFormatterServiceImpl formatter =
                new com.cretas.aims.service.impl.ResultFormatterServiceImpl();
        private final SseEmitter emitter = mock(SseEmitter.class);
        private int sseResults;

        Harness(Entry entry) throws Exception {
            this.entry = entry;
            ConversationMemoryRepository repository = mock(ConversationMemoryRepository.class);
            when(repository.findBySessionId(anyString())).thenAnswer(call ->
                    Optional.ofNullable(rows.get(call.getArgument(0, String.class))));
            when(repository.save(any(ConversationMemory.class))).thenAnswer(call -> {
                ConversationMemory row = call.getArgument(0, ConversationMemory.class);
                rows.put(row.getSessionId(), row);
                return row;
            });
            memory = new ConversationMemoryServiceImpl(repository, null);
            ReflectionTestUtils.setField(memory, "windowSize", 10);
            ReflectionTestUtils.setField(memory, "summaryThreshold", 1000);
            ReflectionTestUtils.setField(memory, "expireMinutes", 60);
            memory.getOrCreateContext(FACTORY, USER, SESSION);

            OrderListTool orderTool = new OrderListTool(sales);
            ReflectionTestUtils.setField(orderTool, "businessRowScope", com.cretas.aims.security.CustomerScopeTestFixture.unrestricted());
            ReflectionTestUtils.setField(orderTool, "objectMapper", mapper);
            ReportInventoryTool inventory = new ReportInventoryTool();
            ReflectionTestUtils.setField(inventory, "objectMapper", mapper);
            ReflectionTestUtils.setField(inventory, "reportService", reportService);
            AbacaWeightSummaryTool abaca = new AbacaWeightSummaryTool();
            ReflectionTestUtils.setField(abaca, "objectMapper", mapper);
            when(reportService.getInventoryReport(eq(FACTORY), any())).thenReturn(Map.of("totalValue", 144628.28));
            ReflectionTestUtils.setField(materialTool, "objectMapper", mapper);
            ReflectionTestUtils.setField(materialTool, "materialBatchService", materials);
            ReflectionTestUtils.setField(materialTool, "entityResolver", new com.cretas.aims.service.entity.FactoryEntityResolver(
                    org.mockito.Mockito.mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class),
                    org.mockito.Mockito.mock(com.cretas.aims.repository.intent.FlywheelMasterDataRepository.class)));
            ProductSalesRankingTool rankingTool = new ProductSalesRankingTool(ranking);
            ReflectionTestUtils.setField(rankingTool, "objectMapper", mapper);
            org.mockito.Mockito.doReturn("{\"success\":true,\"message\":\"ok\"}").when(costTool).execute(any(), anyMap());
            for (ToolExecutor tool : List.<ToolExecutor>of(orderTool, materialTool, rankingTool, costTool, inventory, abaca)) {
                when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            }
            when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);

            when(semanticCache.queryCache(anyString(), anyString()))
                    .thenReturn(com.cretas.aims.dto.cache.SemanticCacheHit.miss(0L));
            stubSales();
            when(materials.getMaterialBatchList(anyString(), any(PageRequest.class), any(MaterialBatchListFilter.class)))
                    .thenReturn(PageResponse.of(List.of(), 1, 10, 0L));
            SalesOrderItemRepository.SalesRankingRow row = mock(SalesOrderItemRepository.SalesRankingRow.class);
            when(row.getProductName()).thenReturn("冻品A");
            when(row.getQuantity()).thenReturn(BigDecimal.TEN);
            when(row.getProductTypeId()).thenReturn("SKU-A");
            when(row.getQuantitiesByUnit()).thenReturn(Map.of("kg", BigDecimal.TEN));
            when(row.getAmount()).thenReturn(BigDecimal.valueOf(100));
            when(ranking.rank(anyString(), any(), any())).thenReturn(List.of(row));
            when(ranking.rankQuantity(anyString(), any(), any())).thenReturn(List.of(row));

            orderList = intent("ORDER_LIST", "销售订单查询", "order_list");
            materialBatches = intent("MATERIAL_BATCH_QUERY", "原料批次查询", "material_batch_query");
            inventoryReport = intent("REPORT_INVENTORY", "库存报表", "report_inventory");
            inventoryReport.setIntentCategory("REPORT");
            abacaWeight = intent("ABACA_WEIGHT_SUMMARY", "单批次称重", "abaca_weight_summary");
            abacaWeight.setIntentCategory("MATERIAL");
            salesRanking = intent("PRODUCT_SALES_RANKING", "产品销售排行", "product_sales_ranking");
            paginationNext = intent("PAGINATION_NEXT", "下一页", "pagination_next");
            costQuery = intent("COST_QUERY", "成本查询", "report_cost_query");
            for (AIIntentConfig intent : List.of(orderList, materialBatches, salesRanking, paginationNext, costQuery,
                    inventoryReport, abacaWeight)) {
                when(recognizer.getIntentByCode(FACTORY, intent.getIntentCode())).thenReturn(Optional.of(intent));
                when(recognizer.getIntentByCode(intent.getIntentCode())).thenReturn(Optional.of(intent));
                when(recognizer.hasPermission(intent.getIntentCode(), ROLE)).thenReturn(true);
                when(recognizer.hasPermission(FACTORY, intent.getIntentCode(), ROLE)).thenReturn(true);
            }
            when(recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                    any(), any())).thenAnswer(call -> matched(call.getArgument(0, String.class)));
            when(recognizer.recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), any(), any(),
                    any(), any(), any())).thenAnswer(call -> matched(call.getArgument(0, String.class)));

            when(redundancy.isRedundant(anyString(), anyString(), anyMap())).thenReturn(false);
            var extractionLlm = mock(DashScopeClient.class);
            var extraction = mock(com.cretas.aims.ai.dto.ChatCompletionResponse.class);
            when(extractionLlm.chatWithTools(anyString(), anyString(), org.mockito.ArgumentMatchers.anyList(), any())).thenReturn(extraction);
            when(extractionLlm.hasToolCalls(extraction)).thenReturn(true);
            when(extractionLlm.getFirstToolCall(extraction)).thenReturn(com.cretas.aims.ai.dto.ToolCall.of("test", "extract_parameters", "{}"));
            dispatch = org.mockito.Mockito.spy(new ToolDispatchService(registry, mapper, extractionLlm, redundancy,
                    mock(SelfCorrectionService.class), correction, mock(ExternalVerifierService.class), validator,
                    mock(ParameterExtractionLearningService.class)));
            org.springframework.test.util.ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
            ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
            when(toolRbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
            ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", toolRbac);
            ReflectionTestUtils.setField(dispatch, "queryPreprocessorService", new QueryPreprocessorServiceImpl(
                    new TimeNormalizationRules(), new ColloquialMappings(), null, null, mapper, null, null));
            ReflectionTestUtils.setField(dispatch, "conversationMemoryService", memory);
            com.cretas.aims.security.PriceFieldResponseAdvice priceView =
                    mock(com.cretas.aims.security.PriceFieldResponseAdvice.class);
            when(priceView.maskedViewFor(any(), any())).thenAnswer(call -> call.getArgument(0));
            ReflectionTestUtils.setField(formatter, "priceView", priceView);

            IntentPermissionGate gate = mock(IntentPermissionGate.class);
            when(gate.check(any(), any(), anyString())).thenReturn(IntentPermissionGate.PermissionCheck.allowed());
            BusinessTypeGate businessTypeGate = mock(BusinessTypeGate.class);
            when(businessTypeGate.check(anyString(), any())).thenReturn(Optional.empty());
            when(businessTypeGate.resolveDomain(FACTORY)).thenReturn("FACTORY");
            if (entry == Entry.ORDINARY) {
                orchestrator = new IntentExecutionOrchestrator(
                        recognizer, mock(IntentSemanticsParser.class), semanticCache,
                        mock(RuleEngineService.class), mock(ConversationService.class), memory,
                        mapper, mock(DashScopeClient.class), mock(DashScopeConfig.class),
                        mock(IntentKnowledgeBase.class), mock(AIAnalysisResultRepository.class), registry,
                        mock(AnalysisRouterService.class), mock(ComplexityRouter.class), mock(AgentOrchestrator.class),
                        mock(AgenticRAGRouterService.class), mock(ResultValidatorService.class), dispatch,
                        mock(DynamicToolSelectionService.class), mock(QueryPreprocessorService.class));
                ReflectionTestUtils.setField(orchestrator, "intentPermissionGate", gate);
                ReflectionTestUtils.setField(orchestrator, "writeGuardService", new WriteGuardService());
                IntentConfigManagementService config = mock(IntentConfigManagementService.class);
                when(config.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
                ReflectionTestUtils.setField(orchestrator, "configService", config);
                ReflectionTestUtils.setField(orchestrator, "businessTypeGate", businessTypeGate);
                ReflectionTestUtils.setField(orchestrator, "resultFormatterService", formatter);
                OrchestratorPriceViewTestSupport.callerSeesAllAmounts(orchestrator);
                FactoryAnalysisTestMetadata.bindNamedFactories(orchestrator);
            } else {
                FactoryRepository factories = mock(FactoryRepository.class);
                Factory factory = new Factory();
                factory.setId(FACTORY);
                factory.setType(FactoryType.FACTORY);
                factory.setIsActive(true);
                when(factories.findById(anyString())).thenReturn(Optional.of(factory));
                sse = org.mockito.Mockito.spy(new SseStreamingService(
                        recognizer, semanticCache, mock(IntentKnowledgeBase.class),
                        mock(AnalysisRouterService.class), mapper, registry, dispatch,
                        mock(DynamicToolSelectionService.class), mock(DashScopeClient.class), mock(DashScopeConfig.class)));
                org.springframework.test.util.ReflectionTestUtils.setField(sse, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
                ReflectionTestUtils.setField(sse, "factoryCapabilityPackRoutingPolicy", new FactoryCapabilityPackRoutingPolicy(
                        factories, new FactoryCapabilityPackSelector(new FactoryCapabilityPackRegistry()), false));
                ReflectionTestUtils.setField(sse, "writeGuardService", new WriteGuardService());
                ReflectionTestUtils.setField(sse, "businessTypeGate", businessTypeGate);
                ReflectionTestUtils.setField(sse, "intentPermissionGate", gate);
                ReflectionTestUtils.setField(sse, "conversationMemoryService", memory);
                ReflectionTestUtils.setField(sse, "resultFormatterService", formatter);
                // 生产接线: 管线每轮的共用步骤 (对话记忆 / readQuery 只有编排器那一份, PR-3)
                OrdinaryEntryPipeline.attachTurnSteps(sse);
                org.mockito.Mockito.doAnswer(call -> {
                    events.add(new Object[]{call.getArgument(1), call.getArgument(2)});
                    return null;
                }).when(sse).sendSseEvent(any(), anyString(), any());
            }
        }

        private void stubSales() {
            when(sales.getSalesOrders(anyString(), anyInt(), anyInt())).thenAnswer(call ->
                    page(call.getArgument(1, Integer.class), call.getArgument(2, Integer.class)));
            when(sales.getSalesOrdersFiltered(anyString(), any(), any(), any(), anyInt(), anyInt())).thenAnswer(call ->
                    page(call.getArgument(4, Integer.class), call.getArgument(5, Integer.class)));
        }

        /** 45 张订单 SO-1..SO-45, 按 (页码, 每页条数) 切出真实窗口。 */
        private static PageResponse<SalesOrder> page(int page, int size) {
            List<SalesOrder> rows = IntStream.rangeClosed((page - 1) * size + 1, Math.min(45, page * size))
                    .mapToObj(n -> {
                        SalesOrder order = new SalesOrder();
                        order.setId("id-" + n);
                        order.setOrderNumber("SO-" + n);
                        return order;
                    }).toList();
            return PageResponse.of(rows, page, size, 45L);
        }

        private static AIIntentConfig intent(String code, String name, String tool) {
            return AIIntentConfig.builder().intentCode(code).intentName(name).intentCategory("QUERY")
                    .businessType("FACTORY").sensitivityLevel("LOW").requiresApproval(false)
                    .toolName(tool).isActive(true).build();
        }

        void recognize(String utterance, AIIntentConfig intent) {
            byUtterance.put(utterance, intent);
        }

        private final com.cretas.aims.security.PriceFieldResponseAdvice activePriceAdvice =
                new com.cretas.aims.security.PriceFieldResponseAdvice();

        void bindPriceActor(String role) {
            bindPriceActor(role, null);
        }

        void bindPriceActor(String role, Boolean priceGrants) {
            bindPriceActorWithPriceGrants(role, priceGrants == null ? null : () -> priceGrants);
        }

        void bindPriceActorWithPriceGrants(String role, java.util.function.BooleanSupplier priceGrants) {
            bindPriceActor(role, priceGrants, false);
        }

        void bindPriceActorWithMaterialPermissions(String role, boolean configuredMaterialRead) {
            bindPriceActor(role, null, configuredMaterialRead);
        }

        private void bindPriceActor(String role, java.util.function.BooleanSupplier priceGrants,
                                    boolean configuredMaterialRead) {
            var users = mock(com.cretas.aims.repository.UserRepository.class);
            var permissions = new com.cretas.aims.service.impl.PermissionServiceImpl();
            if (priceGrants != null) {
                permissions = org.mockito.Mockito.spy(permissions);
                org.mockito.Mockito.doAnswer(call -> priceGrants.getAsBoolean()).when(permissions).hasPermission(
                        any(com.cretas.aims.entity.User.class),
                        eq(com.cretas.aims.security.PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION));
                org.mockito.Mockito.doAnswer(call -> priceGrants.getAsBoolean()).when(permissions).hasPermission(
                        any(com.cretas.aims.entity.User.class),
                        eq(com.cretas.aims.security.PriceFieldResponseAdvice.FINANCE_READ_PERMISSION));
            }
            var platform = mock(com.cretas.aims.repository.permission.PlatformRolePermissionRepository.class);
            ReflectionTestUtils.setField(permissions, "platformRepo", platform);
            ReflectionTestUtils.setField(permissions, "factoryConfigRepo",
                    mock(com.cretas.aims.repository.config.FactoryModuleConfigRepository.class));
            when(platform.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(anyString(), anyString())).thenAnswer(call -> {
                String module = call.getArgument(1);
                boolean materialAmountGrant = configuredMaterialRead && List.of("procurement", "finance").contains(module);
                if (!materialAmountGrant && !List.of("warehouse", "inventory").contains(module)) return Optional.empty();
                var row = new com.cretas.aims.entity.permission.PlatformRolePermission();
                row.setRoleCode(call.getArgument(0));
                row.setModuleCode(module);
                row.setPermissionLevel("r");
                return Optional.of(row);
            });
            var user = new com.cretas.aims.entity.User();
            user.setId(USER);
            user.setFactoryId("no_factory".equals(role) ? null : FACTORY);
            user.setIsActive(true);
            executionRole = "no_factory".equals(role) ? "finance_manager" : role;
            // A platform id can coincide with that of a factory director.
            user.setRoleCode("platform_admin".equals(role) ? ROLE : executionRole);
            when(users.findById(USER)).thenReturn(Optional.of(user));
            when(users.findByIdAndFactoryId(USER, FACTORY)).thenReturn(
                    "no_factory".equals(role) ? Optional.empty() : Optional.of(user));
            currentActor = new AuthenticatedActor("platform_admin".equals(role)
                    ? AuthenticatedActorType.PLATFORM_ADMIN : AuthenticatedActorType.FACTORY_USER,
                    USER, user.getFactoryId(), executionRole);
            when(recognizer.hasPermission(anyString(), eq(executionRole))).thenReturn(true);
            when(recognizer.hasPermission(eq(FACTORY), anyString(), eq(executionRole))).thenReturn(true);
            var advice = activePriceAdvice;
            ReflectionTestUtils.setField(advice, "userRepository", users);
            ReflectionTestUtils.setField(advice, "permissionService", permissions);
            ReflectionTestUtils.setField(advice, "objectMapper", mapper);
            ReflectionTestUtils.setField(materialTool, "priceView", advice);
            ReflectionTestUtils.setField(dispatch, "priceUserRepository", users);
            ReflectionTestUtils.setField(dispatch, "pricePermissionService", permissions);
            ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", advice);
            ReflectionTestUtils.setField(formatter, "priceView", advice);
            ReflectionTestUtils.setField(sse == null ? orchestrator : sse, "priceView", advice);
            if (sse != null) ReflectionTestUtils.setField(
                    ReflectionTestUtils.getField(sse, "turnSteps"), "priceView", advice);
        }

        private IntentMatchResult matched(String utterance) {
            AIIntentConfig intent = byUtterance.get(utterance);
            if (intent == null) return IntentMatchResult.empty(utterance);
            return IntentMatchResult.builder().bestMatch(intent).confidence(0.99d)
                    .matchMethod(matchMethod).userInput(utterance)
                    .requiresConfirmation(false).build();
        }

        IntentExecuteResponse say(String utterance) throws Exception {
            IntentExecuteRequest request = IntentExecuteRequest.builder().userInput(utterance).sessionId(SESSION).build();
            try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(currentActor)) {
                if (entry == Entry.ORDINARY) {
                    return OrdinaryEntryPipeline.execute(orchestrator, FACTORY, request, USER, executionRole,
                            new RecognitionHistoryResolver(memory));
                }
                ReflectionTestUtils.invokeMethod(sse, "executeStreamAsync", emitter, FACTORY, request, USER, executionRole);
            }
            Object result = null;
            for (int i = sseResults; i < events.size(); i++) {
                if ("result".equals(events.get(i)[0])) result = events.get(i)[1];
            }
            List<String> seen = events.subList(sseResults, events.size()).stream()
                    .map(e -> e[0] + "=" + String.valueOf(e[1]).substring(0, Math.min(300, String.valueOf(e[1]).length())))
                    .toList();
            sseResults = events.size();
            assertThat(result).as("SSE result event for %s; events=%s", utterance, seen)
                    .isInstanceOf(IntentExecuteResponse.class);
            return (IntentExecuteResponse) result;
        }
    }

    // 显式意图入口 (executeWithExplicitIntent, /execute/multi 的子意图也走它): 同一守卫
    @org.junit.jupiter.api.Test
    @DisplayName("显式意图入口: 个人工资问法同样被拒, 不执行任何工具")
    void personalPayQuestionIsRefusedAtTheExplicitIntentEntry() throws Exception {
        Harness h = new Harness(Entry.ORDINARY);
        IntentExecuteRequest request = IntentExecuteRequest.builder().userInput("每个工人的工资多少，本月人工成本多少")
                .intentCode("COST_QUERY").sessionId(SESSION).build();
        IntentExecuteResponse r;
        try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, ROLE))) {
            r = h.orchestrator.executeWithExplicitIntent(FACTORY, request, USER, ROLE);
        }
        assertThat(r.getStatus()).as(r.getMessage()).isEqualTo("PERSONAL_PAY_REFUSED");
        verify(h.costTool, never()).execute(any(), anyMap());
    }

    // ------------------------------------------------------------------ B609: 相对日期按工厂时区的「今天」

    /** 同一时刻 2026-11-25T02:00Z: 洛杉矶还是 11-24, 上海已是 11-25。默认「最近 7 天」必须跟工厂设置的时区走。 */
    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("B609: 没说时间的默认最近 7 天按工厂时区的今天算 (同一时刻, 洛杉矶厂与上海厂差一天)")
    void defaultRecentDaysFollowTheFactoryTimezoneAcrossMidnight(Entry entry) throws Exception {
        java.time.Instant instant = java.time.Instant.parse("2026-11-25T02:00:00Z");
        for (Object[] sample : List.of(
                new Object[]{"America/Los_Angeles", LocalDate.of(2026, 11, 24)},
                new Object[]{"Asia/Shanghai", LocalDate.of(2026, 11, 25)})) {
            Harness h = new Harness(entry);
            factoryClock(h, (String) sample[0], instant);
            LocalDate factoryToday = (LocalDate) sample[1];
            h.recognize("看看已确认的销售订单", h.orderList);

            IntentExecuteResponse response = h.say("看看已确认的销售订单");

            assertThat(response.getStatus()).as(response.getMessage()).isIn("SUCCESS", "COMPLETED");
            verify(h.sales).getSalesOrdersFiltered(eq(FACTORY), eq(SalesOrderStatus.CONFIRMED),
                    eq(factoryToday.minusDays(6)), eq(factoryToday), eq(1), eq(20));
            assertThat(response.getMessage()).as((String) sample[0])
                    .startsWith("没说时间，按最近 7 天（" + factoryToday.minusDays(6) + " 至 " + factoryToday + "）查询。");
        }
    }

    /** 同一时刻 2026-12-01T02:00Z: 洛杉矶还是 11-30 (上个月 = 10 月), 上海已是 12-01 (上个月 = 11 月)。 */
    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("B609: 原话里的相对时间 (上个月) 按工厂时区的今天换算")
    void saidRelativePeriodFollowsTheFactoryTimezoneAcrossMidnight(Entry entry) throws Exception {
        java.time.Instant instant = java.time.Instant.parse("2026-12-01T02:00:00Z");
        for (Object[] sample : List.of(
                new Object[]{"America/Los_Angeles", LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)},
                new Object[]{"Asia/Shanghai", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30)})) {
            Harness h = new Harness(entry);
            factoryClock(h, (String) sample[0], instant);
            h.recognize("上个月产品销售排行", h.salesRanking);

            IntentExecuteResponse response = h.say("上个月产品销售排行");

            assertThat(response.getStatus()).as(response.getMessage()).isIn("SUCCESS", "COMPLETED");
            verify(h.ranking).rank(eq(FACTORY), eq((LocalDate) sample[1]), eq((LocalDate) sample[2]));
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("B609: 工厂时区设置无效 → 明确拒绝, 不按别的时区出数")
    void invalidFactoryTimezoneIsRefusedInsteadOfGuessed(Entry entry) throws Exception {
        Harness h = new Harness(entry);
        factoryClock(h, "Mars/Olympus", java.time.Instant.parse("2026-11-25T02:00:00Z"));
        h.recognize("看看已确认的销售订单", h.orderList);

        IntentExecuteResponse response = h.say("看看已确认的销售订单");

        assertThat(response.getStatus()).isEqualTo("FAILED");
        assertThat(response.getMessage()).isEqualTo(ToolDispatchService.FACTORY_ZONE_INVALID);
        verify(h.sales, never()).getSalesOrdersFiltered(anyString(), any(), any(), any(), anyInt(), anyInt());
    }

    /**
     * 2.6 段 (原话里说了相对时间) 也必须拒绝: 不许回落到按服务器时间算出的预处理范围去出数。
     * 上面那条只走默认窗口; 这条走「上个月」, 守住 2.6 段 catch 的拒绝 (M6 变异: catch 改成回落 pq.getPrimaryTimeRange())。
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(Entry.class)
    @DisplayName("B609: 原话说了相对时间而工厂时区无效 → 明确拒绝, 不回落服务器时间范围出数")
    void invalidFactoryTimezoneRefusesSaidRelativePeriodInsteadOfServerRange(Entry entry) throws Exception {
        for (String invalidZone : List.of("Mars/Olympus", "UTC+25")) {
            Harness h = new Harness(entry);
            factoryClock(h, invalidZone, java.time.Instant.parse("2026-12-01T02:00:00Z"));
            h.recognize("上个月产品销售排行", h.salesRanking);

            IntentExecuteResponse response = h.say("上个月产品销售排行");

            assertThat(response.getStatus()).as(invalidZone + ": " + response.getMessage()).isEqualTo("FAILED");
            assertThat(response.getMessage()).as(invalidZone).isEqualTo(ToolDispatchService.FACTORY_ZONE_INVALID);
            verify(h.ranking, never()).rank(anyString(), any(), any());
        }
    }

    private static void factoryClock(Harness h, String timezone, java.time.Instant instant) {
        var settings = new com.cretas.aims.entity.FactorySettings();
        settings.setTimezone(timezone);
        var repository = mock(com.cretas.aims.repository.FactorySettingsRepository.class);
        when(repository.findByFactoryId(FACTORY)).thenReturn(Optional.of(settings));
        ReflectionTestUtils.setField(h.dispatch, "factorySettingsRepository", repository);
        ReflectionTestUtils.setField(h.dispatch, "factoryDateClock",
                java.time.Clock.fixed(instant, java.time.ZoneOffset.UTC));
    }
}
