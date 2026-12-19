package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.F006BossQuestionClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.alert.AlertListTool;
import com.cretas.aims.ai.tool.impl.crm.OrderListTool;
import com.cretas.aims.ai.tool.impl.crm.OrderQueryTool;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.ai.tool.impl.foodsafety.BatchTraceByCustomerDateTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.impl.material.MaterialExpiringAlertTool;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderListTool;
import com.cretas.aims.ai.tool.impl.quality.QualityCheckQueryTool;
import com.cretas.aims.ai.tool.impl.report.ReportAnomalyTool;
import com.cretas.aims.ai.tool.impl.report.ReportBatchYieldRankTool;
import com.cretas.aims.ai.tool.impl.shipment.ShipmentQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.MaterialDisposalRecommendationTool;
import com.cretas.aims.config.ColloquialMappings;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.config.TimeNormalizationRules;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.equipment.EquipmentAlertDTO;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.material.MaterialBatchDTO;
import com.cretas.aims.dto.material.MaterialBatchListFilter;
import com.cretas.aims.dto.traceability.TraceabilityDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ShipmentRecordRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.AnalysisRouterService;
import com.cretas.aims.service.EquipmentAlertsService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.QualityInspectionService;
import com.cretas.aims.service.SemanticCacheService;
import com.cretas.aims.service.ShipmentRecordService;
import com.cretas.aims.service.TraceabilityService;
import com.cretas.aims.service.trace.SalesOrderTraceService;
import com.cretas.aims.ai.tool.impl.shipment.TraceBatchTool;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.impl.QueryPreprocessorServiceImpl;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.yield.YieldAnalysisService;
import com.cretas.aims.service.yield.balance.MaterialBalanceCalculator;
import com.cretas.aims.service.yield.balance.MaterialBalanceService;
import com.cretas.aims.service.yield.balance.MaterialBalanceThresholdProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 对话里说的时间要真的用在查询上 (S6 验收 2026-11-03, F006):
 * 「查询上个月的销售订单」返回全部 538 条, 「查询昨天的质检记录」「查询上个月的出货记录」queryConditions 都是空的。
 *
 * <p>走对话真实使用的 {@link ToolDispatchService#executeWithTool} + <b>真的规则预处理</b>
 * ({@link QueryPreprocessorServiceImpl#preprocessRulesOnly}, 把「上个月」「昨天」归一成日期) + 真工具 + 桩服务。
 * 两条分支都走: 识别分支 (matchResult 带预处理结果) 与短语直达分支 (matchResult == null)。
 * 重复调用缓存 (ToolCallRedundancyService) 是桩, 每个样本都真跑工具 —— 线上同一会话 5 分钟内的同一句会被
 * 重放 (cached:true), 那是重放不是筛选结果。
 */
@DisplayName("对话里说的时间 → 工具按时间过滤 (S6 验收 2026-11-03)")
class DateFilterChatEntryContractTest {

    private static final String F = "F-DATE-1";
    private static final String ROLE = "factory_super_admin";
    private static final LocalDate LOSS_TODAY = LocalDate.of(2026, 11, 19);

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private ToolDispatchService dispatch;
    private ToolRegistry registry;
    private QueryPreprocessorServiceImpl preprocessor;

    private final LocalDate lastMonthStart = LocalDate.now().minusMonths(1).withDayOfMonth(1);
    private final LocalDate lastMonthEnd = lastMonthStart.withDayOfMonth(lastMonthStart.lengthOfMonth());
    private final LocalDate yesterday = LocalDate.now().minusDays(1);

    @BeforeEach
    void setUp() {
        registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        DashScopeClient llm = mock(DashScopeClient.class);
        CustomerExtractionModelStub.install(llm);
        dispatch = new ToolDispatchService(registry, mapper, llm,
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        CustomerExtractionModelStub.allowOriginalText(dispatch);
        org.springframework.test.util.ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        preprocessor = new QueryPreprocessorServiceImpl(new TimeNormalizationRules(), new ColloquialMappings(),
                null, null, mapper, null, null);
        ReflectionTestUtils.setField(dispatch, "queryPreprocessorService", preprocessor);
    }

    // ------------------------------------------------------------------ 销售订单

    @ParameterizedTest
    @ValueSource(strings = {"2026年11月1日至2026年11月24日", "2026-11-01 至 2026-11-24", "2026年11月1日至24日"})
    void explicitOrderDatesWinOverTheDefaultWindow(String dates) throws Exception {
        SalesService sales = salesReturning();
        IntentExecuteResponse response = run(withMapper(new OrderListTool(sales)), "ORDER_LIST", "CRM",
                "查询" + dates + "的销售订单，按下单时间从近到远列第一页", true, ROLE);
        verify(sales).getSalesOrdersFiltered(F, null, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 24), 1, 20);
        verify(sales, never()).getSalesOrders(anyString(), anyInt(), anyInt());
        assertThat(mapper.writeValueAsString(response.getResultData()))
                .contains("appliedTimeRange", "2026-11-01", "2026-11-24");
        assertThat(response.getMessage()).doesNotContain("没说时间");
    }

    @Test
    void invalidExplicitOrderRangeAsksForCorrectionWithoutReadingOrders() throws Exception {
        SalesService sales = salesReturning();
        IntentExecuteResponse response = run(withMapper(new OrderListTool(sales)), "ORDER_LIST", "CRM",
                "查询2026年11月31日至2026年12月1日的销售订单", true, ROLE);
        assertThat(response.getStatus()).isEqualTo("FAILED");
        assertThat(response.getMessage()).contains("订单日期无效");
        verifyNoInteractions(sales);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "2024年11月8日,2024-11-08,2024-11-08",
            "2024-11-08,2024-11-08,2024-11-08",
            "2024/11/08,2024-11-08,2024-11-08",
            "２０２４／１１／０８～２０２４／１１／１０,2024-11-08,2024-11-10",
            "2024年2月,2024-02-01,2024-02-29",
            "2024-02,2024-02-01,2024-02-29",
            "2024年12月30日至1月2日,2024-12-30,2025-01-02",
            "2023年12月30日至2月29日,2023-12-30,2024-02-29"
    })
    void spokenCalendarDatesUseTheExactBounds(String phrase, LocalDate from, LocalDate to) throws Exception {
        SalesService sales = salesReturning();
        var response = run(withMapper(new OrderListTool(sales)), "ORDER_LIST", "CRM",
                "查询" + phrase + "的销售订单", true, ROLE);

        verify(sales).getSalesOrdersFiltered(F, null, from, to, 1, 20);
        verifyNoMoreInteractions(sales);
        assertThat(response.getMessage()).doesNotContain("没说时间");
        assertThat(mapper.writeValueAsString(response.getResultData()))
                .contains("appliedTimeRange", from.toString(), to.toString());
    }

    @Test
    void thisYearWithASpecificDayDoesNotQueryTheWholeYear() throws Exception {
        SalesService sales = salesReturning();
        LocalDate day = LocalDate.now().withDayOfYear(1);
        var response = run(withMapper(new OrderListTool(sales)), "ORDER_LIST", "CRM",
                "查询今年1月1日的销售订单", false, ROLE);

        verify(sales).getSalesOrdersFiltered(F, null, day, day, 1, 20);
        verifyNoMoreInteractions(sales);
        assertThat(mapper.writeValueAsString(response.getResultData())).contains("appliedTimeRange", day.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"2024/02/30", "上季度", "2024年11月8日到改天", "今年十三月二日", "国庆节"})
    void unparsedTimeNeverBroadensTheOrderQuery(String phrase) throws Exception {
        SalesService sales = salesReturning();
        var response = run(withMapper(new OrderListTool(sales)), "ORDER_LIST", "CRM",
                "查询" + phrase + "的销售订单", true, ROLE);

        assertThat(response.getStatus()).isEqualTo("FAILED");
        assertThat(response.getMessage()).contains("日期", "请");
        verifyNoInteractions(sales);
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void aFutureOrderDateQueriesOnlyItsExactWindow(boolean spoken, boolean hasDraft) throws Exception {
        LocalDate today = LocalDate.now();
        LocalDate future = today.plusDays(1);
        var older = draftOrder(today.minusMonths(6), "OLDER-ORDER");
        var draft = draftOrder(future, "FUTURE-DRAFT");
        var sales = salesWithOrders(hasDraft ? List.of(older, draft) : List.of(older));
        var tool = withMapper(new OrderListTool(sales));
        String result;
        if (spoken) {
            var response = run(tool, "ORDER_LIST", "CRM", "查询明天的销售订单", true, ROLE);
            assertThat(response.getMessage()).contains(hasDraft ? "1" : "0").doesNotContain("没说时间");
            result = mapper.writeValueAsString(response.getResultData());
            assertThat(result).contains(future.toString());
        } else {
            var call = new com.cretas.aims.ai.dto.ToolCall();
            var function = new com.cretas.aims.ai.dto.ToolCall.FunctionCall();
            function.setName(tool.getToolName());
            function.setArguments(mapper.writeValueAsString(Map.of("startDate", future.toString(), "endDate", future.toString())));
            call.setFunction(function);
            result = tool.execute(call, Map.of("factoryId", F, "userId", 42L));
            assertThat(mapper.readTree(result).at("/data/total").asLong(-1)).isEqualTo(hasDraft ? 1 : 0);
        }
        assertThat(result).doesNotContain("OLDER-ORDER", "windowNotice");
        if (hasDraft) assertThat(result).contains("FUTURE-DRAFT");
        else assertThat(result).doesNotContain("FUTURE-DRAFT");
        verify(sales).getSalesOrdersFiltered(F, null, future, future, 1, 20);
        verifyNoMoreInteractions(sales);
    }

    @Test
    void aCalendarDayWithoutTheDaySuffixDoesNotIncludeOtherDaysInTheMonth() throws Exception {
        LocalDate requested = LocalDate.of(LocalDate.now().getYear(), 11, 8);
        var sales = salesWithOrders(List.of(draftOrder(requested, "REQUESTED-DRAFT"),
                draftOrder(requested.plusDays(17), "OTHER-DRAFT")));
        var response = run(withMapper(new OrderListTool(sales)), "ORDER_LIST", "CRM",
                "查询11月8的销售订单", true, ROLE);

        assertThat(mapper.writeValueAsString(response.getResultData())).contains("REQUESTED-DRAFT")
                .doesNotContain("OTHER-DRAFT");
        verify(sales).getSalesOrdersFiltered(F, null, requested, requested, 1, 20);
        verifyNoMoreInteractions(sales);
    }

    private static SalesOrder draftOrder(LocalDate day, String orderNumber) {
        var order = new SalesOrder();
        order.setOrderDate(day);
        order.setOrderNumber(orderNumber);
        order.setStatus(SalesOrderStatus.DRAFT);
        return order;
    }

    private SalesService salesWithOrders(List<SalesOrder> orders) {
        var sales = mock(SalesService.class);
        when(sales.getSalesOrdersFiltered(eq(F), isNull(), any(), any(), anyInt(), anyInt())).thenAnswer(call -> {
            LocalDate from = call.getArgument(2);
            LocalDate to = call.getArgument(3);
            var matches = orders.stream()
                    .filter(order -> !order.getOrderDate().isBefore(from) && !order.getOrderDate().isAfter(to))
                    .toList();
            return PageResponse.of(matches, call.getArgument(4), call.getArgument(5), (long) matches.size());
        });
        return sales;
    }

    @Test
    void namedCustomerSearchListsEveryExactMatchWithACode() throws Exception {
        var customers = mock(com.cretas.aims.service.CustomerService.class);
        var cachedCalls = mock(com.cretas.aims.repository.calibration.ToolCallCacheRepository.class);
        var callRecords = mock(com.cretas.aims.repository.calibration.ToolCallRecordRepository.class);
        when(cachedCalls.findValidCache(anyString(), any())).thenReturn(Optional.of(
                com.cretas.aims.entity.calibration.ToolCallCache.builder()
                        .cachedResult("{\"success\":true,\"data\":{\"message\":\"旧缓存未按名筛选\"}}").build()));
        when(callRecords.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        var replay = new com.cretas.aims.service.calibration.impl.ToolCallRedundancyServiceImpl(callRecords, cachedCalls, mapper);
        ReflectionTestUtils.setField(dispatch, "redundancyService", replay);
        var directory = mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class);
        var resolver = new com.cretas.aims.service.entity.FactoryEntityResolver(directory,
                mock(com.cretas.aims.repository.intent.FlywheelMasterDataRepository.class));
        var candidates = new java.util.ArrayList<>(java.util.stream.IntStream.rangeClosed(1, 6)
                .mapToObj(i -> com.cretas.aims.dto.customer.CustomerDTO.builder()
                        .id("customer-" + i).name("华联").customerCode("HL-" + i)
                        .shippingAddress("测试地址").phone("18800009999").isActive(true).build())
                .toList());
        candidates.add(0, com.cretas.aims.dto.customer.CustomerDTO.builder()
                .id("near-id").name("华联食品").customerCode("NEAR-01").isActive(true).build());
        candidates.add(com.cretas.aims.dto.customer.CustomerDTO.builder()
                .id("other-id").name("远山").customerCode("OTHER-01").isActive(true).build());
        when(customers.searchCustomersInActorScope(F, null)).thenReturn(candidates);
        CustomerSearchTool tool = withMapper(new CustomerSearchTool());
        ReflectionTestUtils.setField(tool, "businessRowScope", com.cretas.aims.security.CustomerScopeTestFixture.unrestricted());
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "entityResolver", resolver);

        IntentExecuteResponse response = run(tool, "CUSTOMER_SEARCH", "CRM",
                "查询名叫华联的客户档案，有同名的请全部列出来", true, ROLE);

        verify(customers).searchCustomersInActorScope(F, null);
        verifyNoMoreInteractions(customers);
        verifyNoInteractions(directory);
        verifyNoInteractions(cachedCalls);
        assertThat(response.getMessage()).contains("华联", "HL-1", "HL-2", "HL-3", "HL-4", "HL-5", "HL-6")
                .doesNotContain("测试地址", "18800009999", "9999", "华联食品", "NEAR-01", "远山", "OTHER-01");
        var result = mapper.valueToTree(response.getResultData());
        assertThat(result.toString()).doesNotContain("测试地址", "18800009999", "华联食品", "NEAR-01", "远山", "OTHER-01");
        var matches = result.at("/data/_sameName");
        assertThat(matches.path("total").asInt()).isEqualTo(6);
        assertThat(matches.path("listed").findValuesAsText("id")).containsExactlyInAnyOrder(
                "customer-1", "customer-2", "customer-3", "customer-4", "customer-5", "customer-6");
    }

    @Test
    void twoCatalogTargetsAskForOneNameBeforeReadingAnyBatchOrArchive() throws Exception {
        var customers = mock(com.cretas.aims.service.CustomerService.class);
        var batches = mock(MaterialBatchService.class);
        var customerTool = withMapper(new CustomerSearchTool());
        ReflectionTestUtils.setField(customerTool, "businessRowScope", com.cretas.aims.security.CustomerScopeTestFixture.unrestricted());
        var materialTool = withMapper(new MaterialBatchQueryTool());
        ReflectionTestUtils.setField(customerTool, "customerService", customers);
        ReflectionTestUtils.setField(materialTool, "materialBatchService", batches);
        var directory = mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class);
        var resolver = new com.cretas.aims.service.entity.FactoryEntityResolver(directory,
                mock(com.cretas.aims.repository.intent.FlywheelMasterDataRepository.class));
        ReflectionTestUtils.setField(customerTool, "entityResolver", resolver);
        ReflectionTestUtils.setField(materialTool, "entityResolver", resolver);
        when(customers.searchCustomersInActorScope(F, null)).thenReturn(List.of(
                com.cretas.aims.dto.customer.CustomerDTO.builder().id("C1").name("华联").build(),
                com.cretas.aims.dto.customer.CustomerDTO.builder().id("C2").name("联华").build()));
        when(directory.findMaterialRows(F)).thenReturn(List.of(
                new Object[]{"M1", "鲜牛腱", "RM-01", "肉类", "kg", true},
                new Object[]{"M2", "食品盒", "RM-02", "包装", "个", true}));

        var customer = run(customerTool, "CUSTOMER_SEARCH", "CRM", "查询客户华联，联华的档案", true, ROLE);
        var material = run(materialTool, "MATERIAL_BATCH_QUERY", "MATERIAL", "查一下物料鲜牛腱，食品盒的档案", true, ROLE);

        assertThat(customer.getMessage()).contains("客户名称");
        assertThat(material.getMessage()).contains("物料名称");
        verify(customers).searchCustomersInActorScope(F, null);
        verifyNoMoreInteractions(customers);
        verify(directory).findMaterialRows(F);
        verifyNoInteractions(batches);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "101,F-DATE-1,SELF,OWN",
            "102,F-DATE-1,SELF,COLLEAGUE",
            "101,F-DATE-1,ALL,BOTH",
            "101,F-OTHER,SELF,DENIED",
            "101,F-DATE-1,MISSING,DENIED",
            "101,F-DATE-1,UNAUTHENTICATED,DENIED"
    })
    void customerArchiveSuggestionsAndLegacySearchUseTheAuthenticatedScope(
            long actorId, String factory, String scope, String expected) throws Exception {
        var repository = mock(com.cretas.aims.repository.CustomerRepository.class);
        var directory = mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class);
        var service = new com.cretas.aims.service.impl.CustomerServiceImpl(
                repository, new com.cretas.aims.mapper.CustomerMapper(), null);
        var own = customer(101L, F, "OWN");
        var colleague = customer(102L, F, "COLLEAGUE");
        var foreign = customer(103L, "F-OTHER", "FOREIGN");
        var rows = List.of(own, colleague, foreign);
        when(repository.searchByName(eq(F), anyString())).thenReturn(List.of(own, colleague));
        when(directory.findCustomerRows(F)).thenReturn(List.of(own, colleague).stream()
                .map(row -> new Object[]{row.getId(), row.getName(), row.getCustomerCode(), null, null, null, true})
                .toList());
        when(repository.searchByFiltersPaged(eq(F), any(), isNull(), isNull(), isNull(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(own, colleague)));
        when(repository.searchByFiltersPagedAndCreatedBy(eq(F), any(), isNull(), isNull(), isNull(), any(), any()))
                .thenAnswer(call -> new org.springframework.data.domain.PageImpl<>(rows.stream()
                        .filter(row -> F.equals(row.getFactoryId()) && row.getCreatedBy().equals(call.getArgument(5))).toList()));
        var resolver = mock(com.cretas.aims.security.DataScopeResolver.class);
        if (!List.of("MISSING", "UNAUTHENTICATED").contains(scope)) {
            when(resolver.resolve(actorId)).thenReturn(com.cretas.aims.security.DataScopeContext.builder()
                    .factoryId(factory).userId(actorId).roleCode(ROLE)
                    .scope(com.cretas.aims.entity.enums.DataScope.valueOf(scope)).build());
        }
        ReflectionTestUtils.setField(service, "dataScopeResolver", resolver);
        when(resolver.resolveCreatedByChain(any())).thenReturn(List.of(actorId));
        ReflectionTestUtils.setField(service, "businessRowScope", new com.cretas.aims.security.BusinessRowScope(resolver, mock(org.springframework.jdbc.core.JdbcTemplate.class)));
        var tool = withMapper(new CustomerSearchTool());
        ReflectionTestUtils.setField(tool, "customerService", service);
        ReflectionTestUtils.setField(tool, "businessRowScope", new com.cretas.aims.security.BusinessRowScope(resolver, mock(org.springframework.jdbc.core.JdbcTemplate.class)));
        ReflectionTestUtils.setField(tool, "entityResolver", new com.cretas.aims.service.entity.FactoryEntityResolver(
                directory, mock(com.cretas.aims.repository.intent.FlywheelMasterDataRepository.class)));
        var actor = "UNAUTHENTICATED".equals(scope) ? null
                : new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, actorId, factory, ROLE);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            for (String input : List.of("查询客户蓝桉公司的档案", "查询客户“蓝桉”的档案",
                    "搜索客户名为蓝桉公司", "列出本厂所有客户")) {
                AIIntentConfig intent = AIIntentConfig.builder().intentCode("CUSTOMER_SEARCH").intentCategory("CRM")
                        .intentName("CUSTOMER_SEARCH").toolName(tool.getToolName()).build();
                var match = IntentMatchResult.builder().preprocessedQuery(preprocessor.preprocessRulesOnly(input)).build();
                var response = dispatch.executeWithTool(tool, F, IntentExecuteRequest.builder().userInput(input).build(),
                        intent, actorId, ROLE, match);
                String data = mapper.writeValueAsString(response.getResultData());
                String text = response.getMessage() + " " + response.getFormattedText();
                assertThat(text + data).doesNotContain("FOREIGN");
                if ("DENIED".equals(expected)) {
                    assertThat(response.getStatus()).as(input)
                            .isEqualTo("UNAUTHENTICATED".equals(scope) ? "FAILED" : "PERMISSION_DENIED");
                    assertThat(text + data).doesNotContain("OWN", "COLLEAGUE");
                } else if ("SELF".equals(scope) && input.contains("“蓝桉”")) {
                    assertThat(text + data).doesNotContain("OWN", "COLLEAGUE");
                } else {
                    assertThat(data).as(input).contains("BOTH".equals(expected) ? "OWN" : expected);
                    if (input.contains("档案")) assertThat(text).as(input).contains("BOTH".equals(expected) ? "OWN" : expected);
                    if (input.contains("“蓝桉”")) assertThat(text).contains("没有名称正好是", "你是不是要找");
                    if (!"BOTH".equals(expected)) {
                        assertThat(text + data).as(input).doesNotContain("OWN".equals(expected) ? "COLLEAGUE" : "OWN");
                    } else {
                        assertThat(data).as(input).contains("COLLEAGUE");
                    }
                }
            }
        }
        if ("DENIED".equals(expected)) {
            verifyNoInteractions(repository, directory);
        } else if ("SELF".equals(scope)) {
            verify(repository, org.mockito.Mockito.times(4)).searchByFiltersPagedAndCreatedBy(
                    eq(F), isNull(), isNull(), isNull(), isNull(), eq(actorId), any());
            verify(repository, never()).searchByName(anyString(), anyString());
        }
    }

    private static com.cretas.aims.entity.Customer customer(long owner, String factory, String code) {
        var row = new com.cretas.aims.entity.Customer();
        row.setId("id-" + code);
        row.setFactoryId(factory);
        row.setCreatedBy(owner);
        row.setName("蓝桉公司");
        row.setCustomerCode(code);
        row.setIsActive(true);
        return row;
    }

    @ParameterizedTest
    @ValueSource(strings = {"查一下青禾的客户档案", "请问客户“青禾”的资料", "查一下叫青禾的客户档案"})
    void namedCustomerWithoutAUsableMatchNeverRunsTheLegacyBlankSearch(String input) throws Exception {
        var customers = mock(com.cretas.aims.service.CustomerService.class);
        var directory = mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class);
        var tool = withMapper(new CustomerSearchTool());
        ReflectionTestUtils.setField(tool, "businessRowScope", com.cretas.aims.security.CustomerScopeTestFixture.unrestricted());
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "entityResolver", new com.cretas.aims.service.entity.FactoryEntityResolver(
                directory, mock(com.cretas.aims.repository.intent.FlywheelMasterDataRepository.class)));

        var response = run(tool, "CUSTOMER_SEARCH", "CRM", input, true, ROLE);

        assertThat(response.getMessage()).contains("青禾", "没有找到");
        verify(customers).searchCustomersInActorScope(F, null);
        verifyNoMoreInteractions(customers);
        verifyNoInteractions(directory);
    }

    @ParameterizedTest(name = "识别分支={0}")
    @ValueSource(booleans = {true, false})
    void lastMonthSalesOrdersAreFilteredByOrderDate(boolean recognitionBranch) throws Exception {
        SalesService sales = salesReturning();
        IntentExecuteResponse response = run(withMapper(new OrderListTool(sales)), "ORDER_LIST", "CRM",
                "查询上个月的销售订单", recognitionBranch, "factory_super_admin");

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        verify(sales).getSalesOrdersFiltered(eq(F), isNull(), eq(lastMonthStart), eq(lastMonthEnd), anyInt(), anyInt());
        verify(sales, never()).getSalesOrders(anyString(), anyInt(), anyInt());
    }

    @Test
    void theSameSentenceWithoutATimeUsesTheStatedSevenDayDefault() throws Exception {
        SalesService sales = salesReturning();
        IntentExecuteResponse response = run(withMapper(new OrderListTool(sales)), "ORDER_LIST", "CRM", "查询销售订单",
                true, "factory_super_admin");

        // Steve 2026-11-12 口径 1: 没说时间 = 最近 7 天, 回复写明 (以前是不限时间、返回全部订单)
        verify(sales).getSalesOrdersFiltered(eq(F), isNull(), eq(LocalDate.now().minusDays(6)), eq(LocalDate.now()),
                anyInt(), anyInt());
        // 性质: 主查询按日期过滤、不拿不限时间的整页 (size=20) 列表当结果; 默认窗口 0 条时只会另取最近 100 单找最近订单日期 (放宽逻辑)
        verify(sales, never()).getSalesOrders(anyString(), anyInt(), eq(20));
        assertThat(String.valueOf(response.getMessage())).startsWith("没说时间，按最近 7 天");
    }

    @Test
    void aRangeTheUserNeverSaidIsNotAppliedNorReportedAsSaid() throws Exception {
        // 工作台实测 (C): 句子里没有时间, 识别分支带来的预处理结果却有一段日期 ("你说的是 2026-11-18 至 2026-11-18"),
        // 被当成用户说的时间用在查询上。原话没说时间 => 走默认最近 7 天, 不用那段日期。
        SalesService sales = salesReturning();
        OrderListTool tool = withMapper(new OrderListTool(sales));
        AIIntentConfig intent = AIIntentConfig.builder().intentCode("ORDER_LIST").intentCategory("CRM")
                .intentName("ORDER_LIST").toolName(tool.getToolName()).build();
        IntentMatchResult match = IntentMatchResult.builder()
                .preprocessedQuery(preprocessor.preprocessRulesOnly("查询今天的销售订单")).build();

        dispatch.executeWithTool(tool, F, IntentExecuteRequest.builder().userInput("查询销售订单").build(),
                intent, 1L, "factory_super_admin", match);

        verify(sales).getSalesOrdersFiltered(eq(F), isNull(), eq(LocalDate.now().minusDays(6)), eq(LocalDate.now()),
                anyInt(), anyInt());
        // 阴性对照: 原话真说了「今天」, 就按今天查
        SalesService sales2 = salesReturning();
        OrderListTool tool2 = withMapper(new OrderListTool(sales2));
        dispatch.executeWithTool(tool2, F, IntentExecuteRequest.builder().userInput("查询今天的销售订单").build(),
                intent, 1L, "factory_super_admin", match);
        verify(sales2).getSalesOrdersFiltered(eq(F), isNull(), eq(LocalDate.now()), eq(LocalDate.now()), anyInt(), anyInt());
    }

    @Test
    void financeReviewOrdersAreRefusedOnTheChatPathToRolesTheAppRefuses() throws Exception {
        SalesService sales = salesReturning();
        OrderListTool tool = withMapper(new OrderListTool(sales));

        IntentExecuteResponse refused = run(tool, "ORDER_LIST", "CRM", "查询待财务审核的销售订单", true, "viewer");
        // 工具里的 403 与 RBAC 拒绝同一个状态 (以前降成 FAILED, 对话里是业务码 400)
        assertThat(refused.getStatus()).isEqualTo("PERMISSION_DENIED");
        assertThat(String.valueOf(refused.getMessage())).contains("无权查看待财审销售单");
        verifyNoInteractions(sales);

        IntentExecuteResponse allowed = run(tool, "ORDER_LIST", "CRM", "查询待财务审核的销售订单", true, "finance_manager");
        assertThat(allowed.getStatus()).as(allowed.getMessage()).isEqualTo("SUCCESS");
        verify(sales).getSalesOrdersFiltered(eq(F), eq(SalesOrderStatus.PENDING_FINANCE_REVIEW),
                eq(LocalDate.now().minusDays(6)), eq(LocalDate.now()), anyInt(), anyInt());
    }

    // ------------------------------------------------------------------ 质检记录 / 出货记录

    private static final String TRACE_ORIGINAL = "9月20日发给上海连锁餐饮的酱卤牛肉是哪批原料做的";
    private static final String TRACE_SPACED = "9 月 20 日发给上海连锁餐饮的酱卤牛肉，是哪批原料做的？";
    private static final String TRACE_INTENT = "BATCH_TRACE_BY_CUSTOMER";
    private static final String TRACE_FACTORY = "F006";
    private static final String TRACE_BATCH = "DEMO-20261105-PB-001";

    @ParameterizedTest
    @CsvSource({TRACE_ORIGINAL + ",sales_manager", TRACE_ORIGINAL + ",factory_super_admin",
            TRACE_SPACED + ",sales_manager", TRACE_SPACED + ",factory_super_admin"})
    void customerTraceAppliesTheSameDayInTheOrdinaryReadEntry(String sentence, String role) throws Exception {
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        LocalDate date = today.withMonth(9).withDayOfMonth(20);
        if (date.isAfter(today)) {
            date = date.minusYears(1);
        }
        Customer customer = new Customer();
        customer.setId("trace-customer");
        customer.setFactoryId(TRACE_FACTORY);
        customer.setName("上海连锁餐饮");
        CustomerRepository customers = mock(CustomerRepository.class);
        when(customers.findByFactoryId(TRACE_FACTORY)).thenReturn(List.of(customer));
        ShipmentRecordRepository shipments = mock(ShipmentRecordRepository.class);
        when(shipments.findByFactoryIdAndCustomerIdOrderByShipmentDateDesc(TRACE_FACTORY, customer.getId()))
                .thenReturn(List.of(traceShipment(date.plusDays(1), "OTHER-BATCH"),
                        traceShipment(date, TRACE_BATCH)));
        TraceabilityService traceability = mock(TraceabilityService.class);
        TraceabilityDTO.MaterialInfo material = new TraceabilityDTO.MaterialInfo();
        material.setMaterialName("鲜牛腱");
        material.setBatchNumber("RM-TRACE-01");
        TraceabilityDTO.FullTraceResponse trace = new TraceabilityDTO.FullTraceResponse();
        trace.setMaterials(List.of(material));
        when(traceability.getFullTrace(TRACE_FACTORY, TRACE_BATCH)).thenReturn(trace);
        BatchTraceByCustomerDateTool tool = withMapper(new BatchTraceByCustomerDateTool());
        var guard = mock(com.cretas.aims.ai.tool.ToolRbacGuard.class);
        when(guard.hasAnyPermission(anyMap(), any(String[].class))).thenReturn(true);
        var rowScope = com.cretas.aims.security.CustomerScopeTestFixture.unrestricted();
        when(rowScope.recordAccessForExecution(anyString(), anyLong(), nullable(String.class)))
                .thenReturn(new com.cretas.aims.security.BusinessRowScope.RecordAccess(null, "sales", true));
        ReflectionTestUtils.setField(tool, "rbacGuard", guard);
        ReflectionTestUtils.setField(tool, "businessRowScope", rowScope);
        ReflectionTestUtils.setField(tool, "customerRepository", customers);
        ReflectionTestUtils.setField(tool, "shipmentRecordRepository", shipments);
        ReflectionTestUtils.setField(tool, "traceabilityService", traceability);

        IntentExecuteResponse response = executeTraceRead(sentence, role, tool);

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        assertThat(response.getIntentCode()).isEqualTo(TRACE_INTENT);
        assertThat(response.getMetadata()).containsEntry("toolName", tool.getToolName());
        var data = mapper.valueToTree(response.getResultData()).path("data");
        assertThat(data.path("date").asText()).isEqualTo(date.toString());
        assertThat(data.path("shipments").size()).isEqualTo(1);
        assertThat(data.path("shipments").get(0).path("shipmentNumber").asText()).isEqualTo("SH-" + date);
        assertThat(data.path("batchNumbers").get(0).asText()).isEqualTo(TRACE_BATCH);
        assertThat(data.path("materialTrace").toString()).contains("RM-TRACE-01");
        assertThat(response.getFormattedText()).contains(date.toString(), TRACE_BATCH, "RM-TRACE-01")
                .doesNotContain("时间筛选", "不限时间");
        assertThat(mapper.writeValueAsString(response.getResultData())).doesNotContain("timeRangeNotApplied");
        assertThat(mapper.writeValueAsString(response.getMetadata())).doesNotContain("timeRangeNotApplied");
        verify(traceability).getFullTrace(TRACE_FACTORY, TRACE_BATCH);
        verify(traceability, never()).getFullTrace(anyString(), eq("OTHER-BATCH"));
    }

    @Test
    void customerTraceStillWarnsWhenTheToolReceivesDateButDoesNotApplyIt() throws Exception {
        var tool = withMapper(new BatchTraceByCustomerDateTool() {
            @Override
            protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params,
                                                    Map<String, Object> context) {
                assertThat(params).containsEntry("date", "9月20日");
                return buildSimpleResult("查询完成", Map.of("date", params.get("date")));
            }
        });

        IntentExecuteResponse response = executeTraceRead(TRACE_SPACED, "sales_manager", tool);

        assertThat(response.getStatus()).isEqualTo("SUCCESS");
        assertThat(mapper.writeValueAsString(response.getResultData())).contains("timeRangeNotApplied")
                .doesNotContain("appliedTimeRange");
        assertThat(response.getFormattedText()).startsWith("注意：");
    }

    @Test
    void toolWithoutDateFilteringStillWarnsForTheRequestedRange() throws Exception {
        EquipmentAlertsService alerts = mock(EquipmentAlertsService.class);
        when(alerts.getAlertList(eq(F), any(PageRequest.class), any(), any(), any()))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        AlertListTool tool = withMapper(new AlertListTool());
        ReflectionTestUtils.setField(tool, "equipmentAlertsService", alerts);

        IntentExecuteResponse response = run(tool, "ALERT_LIST", "ALERT",
                "查询上个月的设备告警", true, ROLE);

        assertThat(response.getStatus()).isEqualTo("SUCCESS");
        var warning = mapper.valueToTree(response.getResultData()).path("timeRangeNotApplied");
        assertThat(warning.path("from").asText()).isEqualTo(lastMonthStart.toString());
        assertThat(warning.path("to").asText()).isEqualTo(lastMonthEnd.toString());
        assertThat(new ResultFormatterServiceImpl().format(response)).contains("不限时间");
        verify(alerts).getAlertList(eq(F), any(PageRequest.class), any(), any(), any());
    }

    private ShipmentRecord traceShipment(LocalDate date, String batch) {
        ShipmentRecord shipment = new ShipmentRecord();
        shipment.setShipmentNumber("SH-" + date);
        shipment.setShipmentDate(date);
        shipment.setProductName("酱卤牛肉");
        shipment.setBatchNumber(batch);
        return shipment;
    }

    @Test
    void batchTraceShowsTheLinkedCountsReturnedByTheTraceService() throws Exception {
        TraceabilityService traceability = mock(TraceabilityService.class);
        when(traceability.getBatchTrace(TRACE_FACTORY, TRACE_BATCH)).thenReturn(
                TraceabilityDTO.BatchTraceResponse.builder().materialCount(4).shipmentCount(1).build());
        TraceBatchTool tool = withMapper(new TraceBatchTool());
        ReflectionTestUtils.setField(tool, "traceabilityService", traceability);
        ReflectionTestUtils.setField(tool, "salesOrderTraceService", mock(SalesOrderTraceService.class));

        IntentExecuteResponse response = executeTraceRead(
                "追溯成品批次 " + TRACE_BATCH + " 的原料批次和出货记录", "factory_super_admin",
                tool, "TRACE_BATCH", "SHIPMENT", Map.of("batchNumber", TRACE_BATCH));

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        assertThat(response.getFormattedText()).contains(TRACE_BATCH, "关联原料记录：4 条", "出货记录：1 条");
        verify(traceability).getBatchTrace(TRACE_FACTORY, TRACE_BATCH);
    }

    private IntentExecuteResponse executeTraceRead(String sentence, String role, ToolExecutor tool) throws Exception {
        return executeTraceRead(sentence, role, tool, TRACE_INTENT, "QUERY",
                Map.of("date", "9月20日", "customerName", "上海连锁餐饮", "productName", "酱卤牛肉"));
    }

    private IntentExecuteResponse executeTraceRead(String sentence, String role, ToolExecutor tool,
                                                   String code, String category, Map<String, Object> parameters)
            throws Exception {
        AIIntentService recognizer = mock(AIIntentService.class);
        var intent = AIIntentConfig.builder().intentCode(code).intentName(code)
                .intentCategory(category).businessType("FACTORY").sensitivityLevel("LOW")
                .toolName(tool.getToolName()).build();
        when(recognizer.getIntentByCode(TRACE_FACTORY, code)).thenReturn(Optional.of(intent));
        when(recognizer.hasPermission(code, role)).thenReturn(true);
        when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        ToolDispatchService traceDispatch = spy(dispatch);
        doReturn(parameters)
                .when(traceDispatch).extractParametersWithLLM(eq(TRACE_FACTORY), anyString(), eq(tool), anyMap());
        when(recognizer.recognizeIntentWithConfidence(eq(sentence), eq(TRACE_FACTORY), eq(3), eq(1L),
                eq(role), isNull(), eq("READ"), any(), eq(List.of())))
                .thenReturn(selection(intent));
        SemanticCacheService cache = mock(SemanticCacheService.class);
        when(cache.queryCache(TRACE_FACTORY, sentence)).thenReturn(SemanticCacheHit.miss(0L));
        var sse = new SseStreamingService(recognizer, cache, initializedKnowledge(),
                mock(AnalysisRouterService.class), mapper.copy().findAndRegisterModules(), registry, traceDispatch,
                mock(DynamicToolSelectionService.class),
                mock(DashScopeClient.class), mock(DashScopeConfig.class));
        org.springframework.test.util.ReflectionTestUtils.setField(sse, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        BusinessTypeGate businessType = mock(BusinessTypeGate.class);
        when(businessType.resolveDomain(TRACE_FACTORY)).thenReturn("FACTORY");
        ReflectionTestUtils.setField(sse, "businessTypeGate", businessType);
        ReflectionTestUtils.setField(sse, "writeGuardService", new WriteGuardService());
        var formatter = new ResultFormatterServiceImpl();
        PriceFieldResponseAdvice priceView = mock(PriceFieldResponseAdvice.class);
        when(priceView.maskedViewFor(any(), eq(1L))).thenAnswer(invocation -> invocation.getArgument(0));
        ReflectionTestUtils.setField(formatter, "priceView", priceView);
        ReflectionTestUtils.setField(sse, "resultFormatterService", formatter);
        var steps = OrdinaryEntryPipeline.attachTurnSteps(sse);
        try (var actor = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, TRACE_FACTORY, role))) {
            IntentExecuteResponse response = new StreamTurnCollector(sse, steps).collect(TRACE_FACTORY,
                    IntentExecuteRequest.builder().mode("READ").userInput(sentence).build(), 1L, role);
            verify(recognizer, atLeastOnce()).hasPermission(code, role);
            return response;
        } finally {
            sse.destroy();
        }
    }

    @ParameterizedTest(name = "识别分支={0}")
    @ValueSource(booleans = {true, false})
    void yesterdaysInspectionsAreFilteredByInspectionDate(boolean recognitionBranch) throws Exception {
        QualityInspectionService inspections = mock(QualityInspectionService.class);
        PageResponse<QualityInspection> empty = new PageResponse<>();
        empty.setContent(List.of()); empty.setTotalElements(0L); empty.setTotalPages(0);
        when(inspections.getInspectionsFiltered(anyString(), any(), any(), any(), any(), any(), any(PageRequest.class)))
                .thenReturn(empty);
        QualityCheckQueryTool tool = withMapper(new QualityCheckQueryTool());
        ReflectionTestUtils.setField(tool, "qualityInspectionService", inspections);

        IntentExecuteResponse response = run(tool, "QUALITY_CHECK_QUERY", "QUALITY", "查询昨天的质检记录",
                recognitionBranch, "factory_super_admin");

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        verify(inspections).getInspectionsFiltered(eq(F), any(), isNull(), eq(yesterday), eq(yesterday), isNull(),
                any(PageRequest.class));
        // 0 条: 回复点名时间条件, 不是「暂无质检记录」
        String reply = new ResultFormatterServiceImpl().format(response);
        assertThat(reply).contains(yesterday.toString()).contains("按条件筛选");
    }

    @ParameterizedTest(name = "识别分支={0}")
    @ValueSource(booleans = {true, false})
    void lastMonthShipmentsAreFilteredByShipmentDate(boolean recognitionBranch) throws Exception {
        ShipmentRecordService shipments = mock(ShipmentRecordService.class);
        when(shipments.searchFiltered(anyString(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new PageImpl<>(List.of()));
        ShipmentQueryTool tool = withMapper(new ShipmentQueryTool());
        ReflectionTestUtils.setField(tool, "shipmentRecordService", shipments);

        IntentExecuteResponse response = run(tool, "SHIPMENT_QUERY", "SHIPMENT", "查询上个月的出货记录",
                recognitionBranch, "factory_super_admin");

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        verify(shipments).searchFiltered(eq(F), isNull(), isNull(), eq(lastMonthStart), eq(lastMonthEnd), anyInt(), anyInt());
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "需要，查一下 7 天内到期的批次|7|false",
            "需要，查一下 3 天内到期的批次|3|false",
            "查询7天内到期的原料|7|true",
            "7天内到期的原料|7|true",
            "查未来七天内到期的原料|7|true",
            "未来7天内有哪些原料到期|7|true",
            "7天内到期的批次|7|false",
            "一周内过期的原料|7|true",
            "查一下 7 天内到期的批次|7|false",
            "未来三天有哪些临期原料|3|false",
            "十天后有哪些原料到期|10|true"})
    void expiryQuestionPassesFutureWindowFromOriginalTextThroughDispatch(
            String question, int days, boolean recognitionBranch) throws Exception {
        LocalDate today = LocalDate.now();
        LocalDate end = today.plusDays(days);
        MaterialBatchService service = mock(MaterialBatchService.class);
        when(service.getExpiringBatches(F, days)).thenReturn(List.of(
                expiryBatch("今日到期", today), expiryBatch("后天批次", today.plusDays(2)),
                expiryBatch("末日到期", end),
                expiryBatch("超出范围", end.plusDays(1)), expiryBatch("昨日到期", today.minusDays(1))));
        MaterialExpiringAlertTool tool = withMapper(new MaterialExpiringAlertTool());
        ReflectionTestUtils.setField(tool, "materialBatchService", service);

        IntentExecuteResponse response = run(tool, "MATERIAL_EXPIRING_ALERT", "MATERIAL",
                question, recognitionBranch, "factory_super_admin");

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        verify(service).getExpiringBatches(F, days);
        String reply = new ResultFormatterServiceImpl().format(response);
        assertThat(reply).contains(today + " 至 " + end, "今日到期", "后天批次", "末日到期", "8kg")
                .doesNotContain("超出范围", "昨日到期", "不能按时间筛选");
        assertThat(preprocessor.preprocessRulesOnly(days + " 天内已发货的订单").getPrimaryTimeRange()
                .getEnd().toLocalDate()).isEqualTo(today);
    }

    @Test
    void recentReceiptsKeepTheirPastWindowThroughDispatch() throws Exception {
        LocalDate today = LocalDate.now();
        LocalDate start = today.minusDays(6);
        MaterialBatchService service = mock(MaterialBatchService.class);
        MaterialBatchListFilter filter = new MaterialBatchListFilter(null, start, today);
        when(service.getMaterialBatchList(eq(F), any(PageRequest.class), eq(filter)))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        MaterialBatchQueryTool tool = withMapper(new MaterialBatchQueryTool());
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        ReflectionTestUtils.setField(tool, "entityResolver", new com.cretas.aims.service.entity.FactoryEntityResolver(
                mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class),
                mock(com.cretas.aims.repository.intent.FlywheelMasterDataRepository.class)));

        var response = run(tool, "MATERIAL_BATCH_QUERY", "MATERIAL",
                "最近 7 天入库的批次", true, "factory_super_admin");

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        verify(service).getMaterialBatchList(eq(F), any(PageRequest.class), eq(filter));
    }

    private static MaterialBatchDTO expiryBatch(String name, LocalDate expiry) {
        MaterialBatchDTO batch = new MaterialBatchDTO();
        batch.setMaterialName(name);
        batch.setExpireDate(expiry);
        batch.setCurrentQuantity(new BigDecimal("8"));
        batch.setUnit("kg");
        return batch;
    }

    @Test
    void extractedDatesCannotOverwritePreboundDates() throws Exception {
        DashScopeClient llm = (DashScopeClient) ReflectionTestUtils.getField(dispatch, "dashScopeClient");
        var extraction = mock(com.cretas.aims.ai.dto.ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), org.mockito.ArgumentMatchers.anyList(), any())).thenReturn(extraction);
        when(llm.hasToolCalls(extraction)).thenReturn(true);
        when(llm.getFirstToolCall(extraction)).thenReturn(com.cretas.aims.ai.dto.ToolCall.of("test", "extract_parameters",
                "{\"startDate\":\"2026-11-24\",\"endDate\":\"2026-11-01\"}"));
        MaterialBatchService service = mock(MaterialBatchService.class);
        var filter = new MaterialBatchListFilter(null, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 24));
        when(service.getMaterialBatchList(eq(F), any(PageRequest.class), eq(filter)))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        MaterialBatchQueryTool tool = withMapper(new MaterialBatchQueryTool());
        ReflectionTestUtils.setField(tool, "materialBatchService", service);
        ReflectionTestUtils.setField(tool, "entityResolver", new com.cretas.aims.service.entity.FactoryEntityResolver(
                mock(com.cretas.aims.repository.FactoryEntityDirectoryRepository.class),
                mock(com.cretas.aims.repository.intent.FlywheelMasterDataRepository.class)));
        var response = run(tool, "MATERIAL_BATCH_QUERY", "MATERIAL",
                "2026-11-01 至 2026-11-24 入库的原料批次", true, ROLE);
        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        verify(service).getMaterialBatchList(eq(F), any(PageRequest.class), eq(filter));
    }

    @ParameterizedTest
    @ValueSource(strings = {"7 天内过期率是多少", "未来 7 天内的出货订单"})
    void unrelatedDateDimensionsKeepLegacyWindowAtDispatch(String question) throws Exception {
        LocalDate today = LocalDate.now();
        ShipmentRecordService shipments = mock(ShipmentRecordService.class);
        when(shipments.searchFiltered(anyString(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(new PageImpl<>(List.of()));
        ShipmentQueryTool tool = withMapper(new ShipmentQueryTool());
        ReflectionTestUtils.setField(tool, "shipmentRecordService", shipments);

        var response = run(tool, "SHIPMENT_QUERY", "SHIPMENT", question, true, "factory_super_admin");

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        verify(shipments).searchFiltered(eq(F), isNull(), isNull(),
                eq(today.minusDays(7)), eq(today), anyInt(), anyInt());
    }

    @Test
    void disposalQuestionShowsThisWeekQuantityDateAndAdviceThroughDispatch() throws Exception {
        LocalDate today = LocalDate.now();
        LocalDate weekEnd = today.with(java.time.DayOfWeek.SUNDAY);
        MaterialBatchRepository batches = mock(MaterialBatchRepository.class);
        when(batches.findExpiringBatches(F, weekEnd)).thenReturn(List.of(
                disposalBatch("本周批次", today), disposalBatch("下周批次", weekEnd.plusDays(1))));
        var tool = withMapper(new MaterialDisposalRecommendationTool());
        ReflectionTestUtils.setField(tool, "materialBatchRepository", batches);

        var response = run(tool, "MATERIAL_DISPOSAL_RECOMMENDATION", "MATERIAL",
                "这周有哪些原料快过期了？该怎么处理？", false, "factory_super_admin");

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        verify(batches).findExpiringBatches(F, weekEnd);
        assertThat(new ResultFormatterServiceImpl().format(response))
                .contains("本周批次", "20kg", "到期日 " + today, "建议立即降价")
                .doesNotContain("下周批次");
    }

    private static MaterialBatch disposalBatch(String name, LocalDate date) {
        var batch = new MaterialBatch();
        var type = new RawMaterialType();
        type.setName(name);
        batch.setMaterialType(type);
        batch.setBatchNumber(name);
        batch.setStatus(MaterialBatchStatus.AVAILABLE);
        batch.setExpireDate(date);
        batch.setQuantityUnit("kg");
        batch.setReceiptQuantity(new BigDecimal("100"));
        batch.setUsedQuantity(new BigDecimal("80"));
        batch.setReservedQuantity(BigDecimal.ZERO);
        return batch;
    }

    @Test
    void spokenOrderProgressUsesOnlyTheCallersFactoryAndOrderAtDispatch() throws Exception {
        var sales = mock(SalesService.class);
        var orders = mock(SalesOrderRepository.class);
        var deliveries = mock(SalesDeliveryRecordRepository.class);
        String number = "DEMO-20261105-SO-001";
        var own = new SalesOrder();
        own.setFactoryId(F);
        own.setId("own-order");
        own.setOrderNumber(number);
        own.setStatus(SalesOrderStatus.CANCELLED);
        own.setTotalAmount(new BigDecimal("100"));
        own.setPaidAmount(new BigDecimal("30"));
        when(sales.getSalesOrderById(F, number)).thenThrow(new ResourceNotFoundException("未找到"));
        when(sales.getSalesOrderById(F, own.getId())).thenReturn(own);
        when(orders.findByFactoryIdAndOrderNumber(F, number)).thenReturn(Optional.of(own));
        var other = new SalesOrder();
        other.setFactoryId("F-OTHER");
        other.setOrderNumber(number);
        other.setId("foreign-order");
        when(orders.findByFactoryIdAndOrderNumber("F-OTHER", number)).thenReturn(Optional.of(other));
        var shipped = new SalesDeliveryRecord();
        shipped.setStatus(SalesDeliveryStatus.SHIPPED);
        when(deliveries.findInProgressBySalesOrderId(eq(F), eq(own.getId()), any())).thenReturn(List.of(shipped));
        var foreignDelivered = new SalesDeliveryRecord();
        foreignDelivered.setStatus(SalesDeliveryStatus.DELIVERED);
        when(deliveries.findBySalesOrderId(own.getId())).thenReturn(List.of(shipped, foreignDelivered));
        when(sales.getDeliveryRecordsByOrder(F, own.getId())).thenReturn(List.of(shipped, foreignDelivered));

        var response = run(withMapper(new OrderQueryTool(sales, orders, deliveries)), "ORDER_STATUS", "CRM",
                number + " 这单到哪了？", false, "factory_super_admin");

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        verify(orders).findByFactoryIdAndOrderNumber(F, number);
        verify(orders, never()).findByFactoryIdAndOrderNumber("F-OTHER", number);
        verify(deliveries).findInProgressBySalesOrderId(F, own.getId(), List.of(SalesDeliveryStatus.values()));
        verify(deliveries, never()).findBySalesOrderId(anyString());
        assertThat(new ResultFormatterServiceImpl().format(response)).contains(number, "当前节点：已取消",
                "发货：已发货", "收款：已部分收款").doesNotContain("已签收", "foreign-order");
    }

    @Test
    void purchaseOrderPeriodReachesTheScopedSearch() throws Exception {
        PurchaseService purchases = mock(PurchaseService.class);
        when(purchases.searchPurchaseOrdersForChat(eq(F), isNull(), eq(lastMonthStart), eq(lastMonthEnd),
                isNull(), eq(false), anyInt(), anyInt())).thenReturn(PageResponse.of(List.of(), 1, 20, 15L));
        when(purchases.searchPurchaseOrdersForChat(eq(F), isNull(), isNull(), isNull(),
                isNull(), eq(false), anyInt(), anyInt())).thenReturn(PageResponse.of(List.of(), 1, 20, 103L));
        PurchaseOrderListTool tool = withMapper(new PurchaseOrderListTool());
        ReflectionTestUtils.setField(tool, "purchaseService", purchases);
        var rowScope = com.cretas.aims.security.CustomerScopeTestFixture.unrestricted();
        org.mockito.Mockito.lenient().when(rowScope.recordAccessForExecution(anyString(), any(), any()))
                .thenAnswer(call -> new com.cretas.aims.security.BusinessRowScope.RecordAccess(null, call.getArgument(2), true));
        ReflectionTestUtils.setField(tool, "rowScope", rowScope);

        IntentExecuteResponse response = run(tool, "PURCHASE_ORDER_LIST", "PROCUREMENT", "查询上个月的采购订单", true,
                "factory_super_admin");
        String reply = new ResultFormatterServiceImpl().format(response);

        assertThat(reply).contains("15 单", lastMonthStart.toString(), lastMonthEnd.toString())
                .doesNotContain("不限时间", "不能按时间筛选");
        verify(purchases).searchPurchaseOrdersForChat(F, null, lastMonthStart, lastMonthEnd, null, false, 1, 20);
        // 没指定时间时，同一行权查询仍返回全期单数。
        String plain = new ResultFormatterServiceImpl().format(
                run(tool, "PURCHASE_ORDER_LIST", "PROCUREMENT", "查询采购订单", true, "factory_super_admin"));
        assertThat(plain).contains("103 单").doesNotContain("不能按时间筛选");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "最近一个月有哪些损耗异常, 2026-10-19, false, true",
            "近30天有哪些损耗异常, 2026-10-21, false, true",
            "近 30 天，有哪些损耗异常, 2026-10-21, false, true",
            "最近有哪些损耗异常, 2026-10-21, true, true",
            "本周有哪些损耗异常, 2026-11-16, false, true",
            "最近有没有损耗异常, 2026-10-21, true, true",
            "有没有损耗异常, 2026-10-21, false, false",
            "这周有没有损耗异常, 2026-11-16, false, true",
            "本月有没有损耗异常, 2026-11-01, false, true",
            "近 30 天有没有损耗异常, 2026-10-21, false, true"
    })
    void lossAnomalySseAfterRecognitionQueriesAndReportsTheSameWindow(
            String sentence, String from, boolean widened, boolean timeStated) throws Exception {
        ProductionReportRepository reports = mock(ProductionReportRepository.class);
        when(reports.findYieldReportsForBalance(eq(F), any(), any(), eq(""), any(), any())).thenReturn(List.of(Map.of(
                "batch_number", "PB-POSITIVE", "report_date", LOSS_TODAY, "product_name", "酱牛肉",
                "process_name", "熟制杀菌", "input_quantity", BigDecimal.valueOf(100),
                "output_quantity", BigDecimal.valueOf(80), "input_unit", "kg", "output_unit", "kg")));
        AIIntentService recognizer = configureLossAnomalySse(reports);
        IntentExecuteResponse response = runSse(recognizer, sentence, yieldDecision(recognizer));

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        assertThat(response.getIntentCode()).as(sentence).isEqualTo("REPORT_BATCH_YIELD_RANK");
        verify(recognizer).recognizeIntentWithConfidence(
                eq(sentence), eq(F), eq(3), any(), eq(ROLE), any(), any(), any(), eq(List.of()));
        verify(reports).findYieldReportsForBalance(eq(F), eq(LocalDate.parse(from)), eq(LOSS_TODAY),
                eq(""), any(), any());
        var result = mapper.valueToTree(response.getResultData());
        var data = result.path("data");
        var period = data.path("period");
        var applied = result.path("appliedTimeRange");
        assertThat(period.path("startDate").asText()).isEqualTo(from);
        assertThat(period.path("endDate").asText()).isEqualTo(LOSS_TODAY.toString());
        if (timeStated) {
            assertThat(applied.path("from").asText()).isEqualTo(period.path("startDate").asText());
            assertThat(applied.path("to").asText()).isEqualTo(period.path("endDate").asText());
        } else {
            assertThat(applied.isMissingNode()).isTrue();
        }
        assertThat(data.path("windowWidened").asBoolean()).isEqualTo(widened);
        assertThat(data.path("view").asText()).isEqualTo("loss_anomaly");
        assertThat(data.path("abnormalCount").asInt()).isEqualTo(1);
        assertThat(response.getMessage()).contains(from + " 至 " + LOSS_TODAY, "PB-POSITIVE");
    }

    @Test
    void lossAnomalySseDistinguishesUnbatchedReportsFromNoReports() throws Exception {
        LocalDate start = LocalDate.of(2026, 11, 16);
        ProductionReportRepository reports = mock(ProductionReportRepository.class);
        when(reports.findYieldReportsForBalance(F, start, LOSS_TODAY, "",
                ProcessSecretAggregateExclusions.Scope.EMPTY.productTypeIdsOrSentinel(),
                ProcessSecretAggregateExclusions.Scope.EMPTY.planIdsOrSentinel()))
                .thenReturn(List.of(Map.of("report_date", LOSS_TODAY.minusDays(1)),
                        Map.of("report_date", LOSS_TODAY, "batch_number", " ")));
        when(reports.findYieldReportsForBalance(eq(F), any(), eq(start.minusDays(1)), eq(""), any(), any()))
                .thenReturn(List.of(Map.of("report_date", start.minusDays(1))));
        AIIntentService recognizer = configureLossAnomalySse(reports);
        IntentExecuteResponse response = runSse(recognizer, "本周有哪些损耗异常", yieldDecision(recognizer));

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        assertThat(response.getIntentCode()).isEqualTo("REPORT_BATCH_YIELD_RANK");
        assertThat(response.getMessage()).contains("有 2 条报工", "缺少批次号", "近一年有 1 条报工", "没法判断")
                .doesNotContain("没有任何报工记录", "近一年也没有报工记录");
        var data = mapper.valueToTree(response.getResultData()).path("data");
        assertThat(data.path("reportCountInWindow").asInt(-1)).isZero();
        assertThat(data.path("unbatchedReportCountInWindow").asInt(-1)).isEqualTo(2);
        assertThat(data.path("noReportsInWindow").isBoolean()).isTrue();
        assertThat(data.path("noReportsInWindow").asBoolean()).isFalse();
        assertThat(data.path("latestReportDate").isNull()).isTrue();
        assertThat(data.path("abnormalNearLatestReport").isNull()).isTrue();
    }

    @Test
    void lossAnomalyYesNoWithNoReportsStatesThePeriodAndDataGap() throws Exception {
        ProductionReportRepository reports = mock(ProductionReportRepository.class);
        AIIntentService recognizer = configureLossAnomalySse(reports);

        IntentExecuteResponse response = runSse(recognizer, "这周有没有损耗异常", yieldDecision(recognizer));

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        assertThat(response.getIntentCode()).isEqualTo("REPORT_BATCH_YIELD_RANK");
        var data = mapper.valueToTree(response.getResultData()).path("data");
        assertThat(data.path("view").asText()).isEqualTo("loss_anomaly");
        assertThat(data.path("noReportsInWindow").asBoolean()).isTrue();
        assertThat(response.getMessage()).contains("2026-11-16 至 2026-11-19", "没有任何报工记录",
                        "没法判断有没有损耗异常")
                .doesNotContain("没有损耗异常的批次工序");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "2026-11-16 至 2026-11-20 有没有损耗异常？, 2026-11-16, 2026-11-20",
            "2026年11月16日至2026年11月20日有哪些损耗异常？, 2026-11-16, 2026-11-20",
            "2026-08-27 至 2026-11-24 有没有损耗异常？, 2026-08-27, 2026-11-24"
    })
    void explicitLossAnomalyDatesReachTheEmptyWindowQuery(String sentence, LocalDate start, LocalDate end)
            throws Exception {
        DashScopeClient extractionClient = mock(DashScopeClient.class);
        ReflectionTestUtils.setField(dispatch, "dashScopeClient", extractionClient);
        ProductionReportRepository reports = mock(ProductionReportRepository.class);
        AIIntentService recognizer = mock(AIIntentService.class);
        // 前两条的截止日在今天之前，日期丢失而默认取今天时断言会失败。
        configureSseIntent(recognizer, "REPORT_BATCH_YIELD_RANK",
                lossAnomalyTool(reports, LocalDate.of(2026, 11, 24)));
        var selected = yieldDecision(recognizer);
        when(recognizer.recognizeIntentWithConfidence(eq(sentence), eq(F), eq(3), eq(1L), eq(ROLE),
                isNull(), eq("READ"), any(), eq(List.of()))).thenReturn(selected);
        IntentExecuteResponse response = executeSse(recognizer, initializedKnowledge(), sentence, true);
        verify(extractionClient, never()).chatWithTools(anyString(), anyString(), org.mockito.ArgumentMatchers.anyList());

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        assertThat(response.getIntentCode()).as(sentence).isEqualTo("REPORT_BATCH_YIELD_RANK");
        assertThat(response.getMetadata()).containsEntry("toolName", "report_batch_yield_rank");
        verify(recognizer).recognizeIntentWithConfidence(
                eq(sentence), eq(F), eq(3), any(), eq(ROLE), any(), any(), any(), eq(List.of()));
        verify(reports).findYieldReportsForBalance(eq(F), eq(start), eq(end), eq(""), any(), any());
        var result = mapper.valueToTree(response.getResultData());
        var data = result.path("data");
        assertThat(data.path("view").asText()).isEqualTo("loss_anomaly");
        assertThat(data.path("period").path("startDate").asText()).isEqualTo(start.toString());
        assertThat(data.path("period").path("endDate").asText()).isEqualTo(end.toString());
        assertThat(result.path("appliedTimeRange").path("from").asText()).isEqualTo(start.toString());
        assertThat(result.path("appliedTimeRange").path("to").asText()).isEqualTo(end.toString());
        assertThat(data.path("windowWidened").asBoolean()).isFalse();
        assertThat(data.path("reportCountInWindow").asInt(-1)).isZero();
        assertThat(data.path("noReportsInWindow").asBoolean()).isTrue();
        assertThat(response.getMessage()).contains(start + " 至 " + end, "没有任何报工记录", "没法判断")
                .doesNotContain("没有损耗异常的批次工序");
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            "2026-08-26 至 2026-11-24 有没有损耗异常？, 请缩短到 90 天以内",
            "1900-01-01 至 2000-12-31 有没有损耗异常？, 请缩短到 90 天以内",
            "2026-11-16 至 2026-11-25 有没有损耗异常？, 结束日期不能晚于今天（2026-11-24）",
            "2026年11月25日至2026年11月30日有哪些损耗异常？, 结束日期不能晚于今天（2026-11-24）"
    })
    void unsupportedExplicitLossAnomalyWindowsAskForNewDatesBeforeReadingReports(String sentence, String hint)
            throws Exception {
        ProductionReportRepository reports = mock(ProductionReportRepository.class);
        AIIntentService recognizer = mock(AIIntentService.class);
        configureSseIntent(recognizer, "REPORT_BATCH_YIELD_RANK",
                lossAnomalyTool(reports, LocalDate.of(2026, 11, 24)));

        var selected = yieldDecision(recognizer);
        when(recognizer.recognizeIntentWithConfidence(eq(sentence), eq(F), eq(3), eq(1L), eq(ROLE),
                isNull(), eq("READ"), any(), eq(List.of()))).thenReturn(selected);
        IntentExecuteResponse response = executeSse(recognizer, initializedKnowledge(), sentence, true);

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("NEED_CLARIFICATION");
        assertThat(response.getIntentCode()).isEqualTo("REPORT_BATCH_YIELD_RANK");
        assertThat(response.getMessage()).contains(hint);
        verify(recognizer, never()).recognizeIntentWithConfidence(
                anyString(), anyString(), anyInt(), any(), anyString(), any(), any(), any());
        verifyNoInteractions(reports);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
            "2026-11-16 至 2026-11-20 有没有异常？",
            "2026-11-16 至 2026-11-20 有没有损耗异常，顺便列出质检不合格",
            "2026年11月16日至2026年11月20日有哪些损耗异常？再查库存",
            "2026-11-20 至 2026-11-16 有没有损耗异常？",
            "2026年11月31日至2026年12月1日有哪些损耗异常？"
    })
    void explicitDatesDoNotShortcutOtherCompoundOrInvalidQuestions(String sentence) throws Exception {
        ProductionReportRepository reports = mock(ProductionReportRepository.class);
        AIIntentService recognizer = configureLossAnomalySse(reports);

        runSse(recognizer, sentence);

        verify(recognizer).recognizeIntentWithConfidence(eq(sentence), eq(F), eq(3), any(), eq(ROLE),
                any(), any(), any(), eq(List.of()));
        verifyNoInteractions(reports);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({
            // 原始基线的 Java 识别按告警列表处理这两条通用问法。
            "最近有没有异常, ALERT_LIST, alert_list",
            "有什么异常, ALERT_LIST, alert_list",
            "最近有哪些质检不合格, QUALITY_CHECK_QUERY, quality_check_query"
    })
    void otherQueriesStillDispatchTheRecognizedTool(String sentence, String code, String toolName) throws Exception {
        ProductionReportRepository reports = mock(ProductionReportRepository.class);
        ReportService reportService = mock(ReportService.class);
        when(reportService.getAnomalyReport(eq(F), any(), any())).thenReturn(Map.of("totalAnomalies", 1));
        ReportAnomalyTool anomaly = spy(withMapper(new ReportAnomalyTool()));
        ReflectionTestUtils.setField(anomaly, "reportService", reportService);
        QualityInspectionService inspections = mock(QualityInspectionService.class);
        when(inspections.getInspectionsFiltered(eq(F), any(), any(), any(), any(), any(), any(PageRequest.class)))
                .thenReturn(PageResponse.of(List.of(), 1, 10, 0L));
        QualityCheckQueryTool quality = spy(withMapper(new QualityCheckQueryTool()));
        ReflectionTestUtils.setField(quality, "qualityInspectionService", inspections);
        EquipmentAlertsService alerts = mock(EquipmentAlertsService.class);
        EquipmentAlertDTO alertRecord = new EquipmentAlertDTO();
        alertRecord.setId(28);
        alertRecord.setMessage("测试设备告警");
        when(alerts.getAlertList(eq(F), any(PageRequest.class), any(), any(), any()))
                .thenReturn(PageResponse.of(List.of(alertRecord), 1, 10, 1L));
        AlertListTool alert = spy(withMapper(new AlertListTool()));
        ReflectionTestUtils.setField(alert, "equipmentAlertsService", alerts);
        ReportBatchYieldRankTool yield = lossAnomalyTool(reports);

        AIIntentService recognizer = mock(AIIntentService.class);
        configureSseIntent(recognizer, "REPORT_ANOMALY", anomaly);
        configureSseIntent(recognizer, "QUALITY_CHECK_QUERY", quality);
        configureSseIntent(recognizer, "ALERT_LIST", alert);
        configureSseIntent(recognizer, "REPORT_BATCH_YIELD_RANK", yield);
        IntentExecuteResponse response = runSse(recognizer, sentence,
                selection(recognizer.getIntentByCode(F, code).orElseThrow()));
        List<String> executedTools = List.of(anomaly, quality, alert).stream()
                .filter(tool -> mockingDetails(tool).getInvocations().stream()
                        .anyMatch(invocation -> invocation.getMethod().getName().equals("execute")))
                .map(ToolExecutor::getToolName)
                .toList();
        System.out.printf("FIX-28-ROUTE-R2 query=%s status=%s intent=%s tools=%s message=%s%n",
                sentence, response.getStatus(), response.getIntentCode(), executedTools, response.getMessage());

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        assertThat(response.getIntentCode()).isEqualTo(code);
        assertThat(executedTools).containsExactly(toolName);
        var data = mapper.valueToTree(response.getResultData()).path("data");
        assertThat(data.path("view").asText()).isNotEqualTo("loss_anomaly");
        if ("ALERT_LIST".equals(code)) {
            verify(alerts).getAlertList(eq(F), any(PageRequest.class), any(), any(), any());
        } else {
            verify(inspections).getInspectionsFiltered(eq(F), any(), eq("FAIL"), any(), any(), any(),
                    any(PageRequest.class));
            assertThat(response.getMessage()).contains("不合格");
        }
        verifyNoInteractions(reports);
    }

    private static IntentMatchResult selection(AIIntentConfig intent) {
        return IntentMatchResult.builder().bestMatch(intent).confidence(0.96)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).build();
    }

    private IntentMatchResult yieldDecision(AIIntentService recognizer) {
        return selection(recognizer.getIntentByCode(F, "REPORT_BATCH_YIELD_RANK").orElseThrow());
    }

    @Test
    void lowestBatchYieldStaysInBatchRanking() throws Exception {
        ProductionReportRepository reports = mock(ProductionReportRepository.class);
        AIIntentService recognizer = configureLossAnomalySse(reports);

        IntentExecuteResponse response = runSse(recognizer, "出成率最低的批次", yieldDecision(recognizer));

        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        assertThat(response.getIntentCode()).isEqualTo("REPORT_BATCH_YIELD_RANK");
        var data = mapper.valueToTree(response.getResultData()).path("data");
        assertThat(data.path("order").asText()).isEqualTo("lowest");
        assertThat(data.has("rankedBatchCount")).isTrue();
        assertThat(data.path("view").asText()).isNotEqualTo("loss_anomaly");
        verifyNoInteractions(reports);
    }

    private IntentMatchResult recognitionTool(AIIntentService recognizer, String code, String toolName) throws Exception {
        ToolExecutor tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn(toolName);
        when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(tool.getParametersSchema()).thenReturn(Map.of("required", List.of()));
        when(tool.execute(any(), any())).thenReturn("{\"success\":true,\"data\":{\"message\":\"查询完成\"}}");
        configureSseIntent(recognizer, code, tool);
        return IntentMatchResult.builder().bestMatch(recognizer.getIntentByCode(F, code).orElseThrow())
                .confidence(0.96).matchMethod(IntentMatchResult.MatchMethod.SEMANTIC)
                .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND).build();
    }

    private AIIntentService configureLossAnomalySse(ProductionReportRepository reports) {
        AIIntentService recognizer = mock(AIIntentService.class);
        configureSseIntent(recognizer, "REPORT_BATCH_YIELD_RANK", lossAnomalyTool(reports));
        return recognizer;
    }

    private ReportBatchYieldRankTool lossAnomalyTool(ProductionReportRepository reports) {
        return lossAnomalyTool(reports, LOSS_TODAY);
    }

    private ReportBatchYieldRankTool lossAnomalyTool(ProductionReportRepository reports, LocalDate today) {
        ProcessSecretAggregateExclusions exclusions = mock(ProcessSecretAggregateExclusions.class);
        when(exclusions.forCurrentCaller(eq(F), anyString())).thenReturn(ProcessSecretAggregateExclusions.Scope.EMPTY);
        MaterialBalanceThresholdProvider thresholds = mock(MaterialBalanceThresholdProvider.class);
        when(thresholds.forFactory(F)).thenReturn(MaterialBalanceCalculator.Thresholds.DEFAULT);
        ReportBatchYieldRankTool tool = withMapper(new ReportBatchYieldRankTool() {
            @Override
            protected LocalDate today() {
                return today;
            }
        });
        ReflectionTestUtils.setField(tool, "batchRepository", mock(ProductionBatchRepository.class));
        ReflectionTestUtils.setField(tool, "yieldAnalysisService", mock(YieldAnalysisService.class));
        ReflectionTestUtils.setField(tool, "materialBalanceService",
                new MaterialBalanceService(reports, exclusions, thresholds, mapper));
        ReflectionTestUtils.setField(dispatch, "queryPreprocessorService", new QueryPreprocessorServiceImpl(
                new TimeNormalizationRules() {
                    @Override
                    public NormalizationResult extractAndReplace(String text, LocalDateTime now) {
                        return super.extractAndReplace(text, today.atTime(12, 0));
                    }
                }, new ColloquialMappings(), null, null, mapper, null, null));

        return tool;
    }

    @ParameterizedTest
    @ValueSource(strings = {"近两年销售额多少", "近两日销售额多少", "最近两年销售额多少", "近 30 天销售额多少"})
    void salesWithNewPrefixFormsReachesRecognitionWithoutShortcut(String sentence) throws Exception {
        AIIntentService recognizer = mock(AIIntentService.class);
        ToolExecutor sales = mock(ToolExecutor.class);
        when(sales.getToolName()).thenReturn("report_sales_margin_summary");
        configureSseIntent(recognizer, "REPORT_SALES_MARGIN_SUMMARY", sales);

        IntentExecuteResponse response = runSse(recognizer, sentence);

        verify(recognizer).recognizeIntentWithConfidence(eq(sentence), eq(F), eq(3), any(), eq(ROLE),
                any(), any(), any(), eq(List.of()));
        verify(recognizer, never()).getIntentByCode(F, "REPORT_SALES_MARGIN_SUMMARY");
        verify(registry, never()).getExecutor("report_sales_margin_summary");
        assertThat(response.getIntentRecognized()).isFalse();
    }

    // ------------------------------------------------------------------ helpers

    private void configureSseIntent(AIIntentService recognizer, String code, ToolExecutor tool) {
        AIIntentConfig intent = AIIntentConfig.builder().intentCode(code).intentName(code).intentCategory("QUERY")
                .businessType("FACTORY").sensitivityLevel("LOW").toolName(tool.getToolName()).build();
        when(recognizer.getIntentByCode(F, code)).thenReturn(Optional.of(intent));
        when(recognizer.hasPermission(code, ROLE)).thenReturn(true);
        when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
    }

    private IntentExecuteResponse runSse(AIIntentService recognizer, String sentence) throws Exception {
        return runSse(recognizer, sentence, IntentMatchResult.builder()
                .matchMethod(IntentMatchResult.MatchMethod.NONE)
                .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND)
                .build());
    }

    private IntentExecuteResponse runSse(AIIntentService recognizer, String sentence, IntentMatchResult recognition)
            throws Exception {
        when(recognizer.recognizeIntentWithConfidence(eq(sentence), eq(F), eq(3), any(), eq(ROLE),
                any(), any(), any(), eq(List.of()))).thenReturn(recognition);
        return executeSse(recognizer, initializedKnowledge(), sentence);
    }

    private static IntentKnowledgeBase initializedKnowledge() {
        IntentKnowledgeBase knowledge = new IntentKnowledgeBase();
        knowledge.initDefaults();
        return knowledge;
    }

    private IntentExecuteResponse executeSse(AIIntentService recognizer, IntentKnowledgeBase knowledge, String sentence)
            throws Exception {
        return executeSse(recognizer, knowledge, sentence, false);
    }

    private IntentExecuteResponse executeSse(AIIntentService recognizer, IntentKnowledgeBase knowledge,
                                             String sentence, boolean ordinaryRead) throws Exception {
        SemanticCacheService cache = mock(SemanticCacheService.class);
        when(cache.queryCache(F, sentence)).thenReturn(SemanticCacheHit.miss(0L));
        SseStreamingService sse = spy(new SseStreamingService(recognizer, cache, knowledge,
                mock(AnalysisRouterService.class), mapper.copy().findAndRegisterModules(), registry, dispatch,
                mock(DynamicToolSelectionService.class),
                mock(DashScopeClient.class), mock(DashScopeConfig.class)));
        org.springframework.test.util.ReflectionTestUtils.setField(sse, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        BusinessTypeGate businessType = mock(BusinessTypeGate.class);
        when(businessType.resolveDomain(F)).thenReturn("FACTORY");
        when(businessType.check(anyString(), any())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(sse, "businessTypeGate", businessType);
        ReflectionTestUtils.setField(sse, "writeGuardService", new WriteGuardService());
        IntentPermissionGate permissions = mock(IntentPermissionGate.class);
        when(permissions.check(any(), any(), anyString())).thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        ReflectionTestUtils.setField(sse, "intentPermissionGate", permissions);
        try {
            if (ordinaryRead) {
                var steps = OrdinaryEntryPipeline.attachTurnSteps(sse);
                try (var actor = AuthenticatedActor.trustedAsyncScope(
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, F, ROLE))) {
                    return new StreamTurnCollector(sse, steps).collect(F,
                            IntentExecuteRequest.builder().mode("READ").userInput(sentence).build(), 1L, ROLE);
                }
            }
            doNothing().when(sse).sendSseEvent(any(), anyString(), any());
            SseEmitter emitter = mock(SseEmitter.class);
            sse.executeStreamAsync(emitter, F, IntentExecuteRequest.builder().userInput(sentence).build(),
                    1L, ROLE, new F006BossQuestionClient.Cancellation());
            var event = ArgumentCaptor.forClass(Object.class);
            verify(sse).sendSseEvent(eq(emitter), eq("result"), event.capture());
            return (IntentExecuteResponse) event.getValue();
        } finally {
            sse.destroy();
        }
    }

    private SalesService salesReturning() {
        SalesService sales = mock(SalesService.class);
        when(sales.getSalesOrders(anyString(), anyInt(), anyInt())).thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        when(sales.getSalesOrdersFiltered(anyString(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        return sales;
    }

    private <T extends ToolExecutor> T withMapper(T tool) {
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        if (tool instanceof OrderListTool || tool instanceof OrderQueryTool)
            ReflectionTestUtils.setField(tool, "businessRowScope", com.cretas.aims.security.CustomerScopeTestFixture.unrestricted());
        return tool;
    }

    private IntentExecuteResponse run(ToolExecutor tool, String intentCode, String category, String sentence,
                                      boolean recognitionBranch, String role) throws Exception {
        AIIntentConfig intent = AIIntentConfig.builder().intentCode(intentCode).intentCategory(category)
                .intentName(intentCode).toolName(tool.getToolName()).build();
        IntentMatchResult match = recognitionBranch
                ? IntentMatchResult.builder().preprocessedQuery(preprocessor.preprocessRulesOnly(sentence)).build()
                : null;
        return dispatch.executeWithTool(tool, F, IntentExecuteRequest.builder().userInput(sentence).build(),
                intent, 1L, role, match);
    }
}
