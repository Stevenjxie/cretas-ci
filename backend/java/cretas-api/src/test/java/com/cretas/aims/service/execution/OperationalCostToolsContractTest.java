package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.impl.report.ReportProductionTool;
import com.cretas.aims.ai.tool.impl.report.ReportBomCostRankTool;
import com.cretas.aims.controller.ReportController;
import com.cretas.aims.dto.bom.BomCostSummaryDTO;
import com.cretas.aims.dto.report.PlanCostVarianceDTO;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.service.report.impl.ProductionReportServiceImpl;
import com.cretas.aims.service.impl.ReportServiceImpl;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.service.BomService;
import com.cretas.aims.service.production.PlanCostVarianceService;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.cretas.aims.ai.tool.impl.report.ReportProductionWeeklyComparisonTool;
import com.cretas.aims.ai.tool.impl.report.ReportFinanceTool;
import com.cretas.aims.ai.tool.impl.sales.PaymentStatusTool;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.processing.ProcessingBatchDetailTool;
import com.cretas.aims.ai.tool.impl.report.ReportBomCostTool;
import com.cretas.aims.ai.tool.impl.report.ReportTrendsTool;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.dto.ai.CostAIContext;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.ai.ProductionAIContext;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.security.PriceSensitiveSerializerModifier;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.impl.AIContextServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.cretas.aims.ai.tool.impl.supplyimpact.SupplyImpactQueryTool;
import com.cretas.aims.dto.supplyimpact.SupplyImpactDTO;
import com.cretas.aims.service.supplyimpact.SupplyImpactService;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OperationalCostToolsContractTest {
    private static final String F = "F006";
    private static final List<String> ROLES = List.of("finance_manager", "viewer");
    private final Map<String, Map<String, String>> levels = new HashMap<>();
    private final ProcessingBatchDetailTool batchTool = new ProcessingBatchDetailTool();
    private final ReportBomCostTool bom = new ReportBomCostTool();
    private final ReportTrendsTool trends = new ReportTrendsTool();
    private final ReportService reports = mock(ReportService.class);
    private final ProductionBatch batch = new ProductionBatch();
    private final CostAIContext product = CostAIContext.builder()
            .factoryId(F).productTypeId("PX").productName("Widget").batchCount(3)
            .totalQuantity(BigDecimal.TEN).bomTotalCost(new BigDecimal("836.42"))
            .bomMaterialCostRatio(new BigDecimal("57.13")).avgActualUnitCost(new BigDecimal("735.16"))
            .isCostIncreasing(true).build();
    private final ProductionAIContext factory = ProductionAIContext.builder()
            .excludedProtectedProductCount(1).totalOutput(BigDecimal.TEN).productCount(2)
            .totalCost(new BigDecimal("9876.54")).avgUnitCost(new BigDecimal("987.65"))
            .costBreakdown(Map.of("materials", new BigDecimal("48.61")))
            .topProductsByCost(List.of("rank-marker"))
            .productionByProduct(List.of(ProductionAIContext.ProductionWithCostDTO.builder()
                    .productName("Widget").totalQuantity(BigDecimal.TEN).bomUnitCost(new BigDecimal("836.42"))
                    .avgActualUnitCost(new BigDecimal("735.16")).costVarianceRate(new BigDecimal("31.72")).build()))
            .build();

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .registerModule(new SimpleModule("PriceSensitiveModule")
                    .setSerializerModifier(new PriceSensitiveSerializerModifier()));
    private final UserRepository users = mock(UserRepository.class);
    private final Map<String, Long> idOf = new HashMap<>();
    private final ToolCallRedundancyService redundancy = mock(ToolCallRedundancyService.class);
    private final PriceFieldResponseAdvice advice = new PriceFieldResponseAdvice();
    private ToolDispatchService dispatch;
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private PriceMaskResolver resolver;
    private final PermissionServiceImpl permissions = new PermissionServiceImpl();
    private final MobileService mobile = mock(MobileService.class);

    @BeforeEach
    void setUp() {
        PlatformRolePermissionRepository l1 = mock(PlatformRolePermissionRepository.class);
        FactoryModuleConfigRepository l2 = mock(FactoryModuleConfigRepository.class);
        ReflectionTestUtils.setField(permissions, "platformRepo", l1);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", l2);
        when(l2.findByFactoryIdAndConfigVersion(anyString(), anyInt())).thenReturn(List.of());
        when(l1.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(anyString(), anyString())).thenAnswer(inv -> {
            String level = levels.getOrDefault(inv.getArgument(0), Map.of()).get(inv.getArgument(1));
            if (level == null) return Optional.empty();
            PlatformRolePermission row = new PlatformRolePermission();
            row.setRoleCode(inv.getArgument(0));
            row.setModuleCode(inv.getArgument(1));
            row.setPermissionLevel(level);
            return Optional.of(row);
        });
        levels.put("finance_manager", Map.of("analytics", "rw", "finance", "rw"));
        // Isolate the cost gate even where analytics access has been granted independently.
        levels.put("viewer", Map.of("analytics", "rw", "finance", "r"));
        long id = 300;
        for (String role : List.of("finance_manager", "viewer", "sales_manager", "cashier", "warehouse_manager", "procurement_manager")) {
            User u = new User();
            u.setId(++id);
            u.setFactoryId(F);
            u.setUsername("cv-" + role);
            u.setRoleCode(role);
            u.setIsActive(true);
            when(users.findById(id)).thenReturn(Optional.of(u));
            when(users.findByIdAndFactoryId(id, F)).thenReturn(Optional.of(u));
            UserDTO dto = mock(UserDTO.class);
            when(dto.getId()).thenReturn(id);
            when(mobile.getUserFromToken(role)).thenReturn(dto);
            idOf.put(role, id);
        }

        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);
        ReflectionTestUtils.setField(advice, "objectMapper", mapper);
        resolver = new PriceMaskResolver(mobile, users, permissions);
        ReflectionTestUtils.setField(trends, "reportService", reports);
        when(reports.getTrendsDashboard(eq(F), anyString(), anyString(), anyInt())).thenReturn(Map.of(
                "productionTrend", List.of(Map.of("output", 82, "value", 82, "unitCost", 31.41)),
                "qualityTrend", List.of(Map.of("passRate", 93, "value", 93)),
                "materialTrend", List.of(Map.of("quantity", 4, "value", 861.21)),
                "equipmentTrend", List.of(Map.of("date", "2026-02-01", "value", 862.21)),
                "orderTrend", List.of(Map.of("orderCount", 3, "value", 863.21)),
                "costTrend", List.of(Map.of("value", 83.17, "totalCost", 83.17))));
        when(reports.getPeriodComparisonReport(eq(F), any(), any(), any(), any())).thenAnswer(inv ->
                new HashMap<>(Map.of("period1", new HashMap<>(Map.of("output", 80, "orderCount", 7, "cost", 100)),
                        "period2", new HashMap<>(Map.of("output", 120, "cost", 147.81, "costRatio", 52.36)),
                        "comparison", new HashMap<>(Map.of("outputChangeRate", 50, "costChangeRate", 47.81)))));
        for (var tool : List.of(batchTool, bom, trends)) {
            ReflectionTestUtils.setField(tool, "priceMaskResolver", resolver);
        }
        batch.setBatchNumber("BT-42");
        batch.setPlannedQuantity(BigDecimal.TEN);
        batch.setMaterialCost(new BigDecimal("361.21"));
        batch.setLaborCost(new BigDecimal("362.22"));
        batch.setEquipmentCost(new BigDecimal("363.23"));
        batch.setOtherCost(new BigDecimal("364.24"));
        batch.setTotalCost(new BigDecimal("1450.90"));
        batch.setUnitCost(new BigDecimal("145.09"));
        batch.setNotes("invoice 788.33");
        ProcessingService processing = mock(ProcessingService.class);
        when(processing.getBatchById(F, "BT-42")).thenReturn(batch);
        ReflectionTestUtils.setField(batchTool, "processingService", processing);
        ProcessSecretLlmCostScope scope = mock(ProcessSecretLlmCostScope.class);
        when(scope.forCurrentCaller(F)).thenReturn(ProcessSecretLlmCostScope.Excluded.NONE);
        var contexts = spy(new AIContextServiceImpl(null, null, null, null, scope));
        doReturn(product).when(contexts).buildCostContext(F, "PX", 10);
        doReturn(factory).when(contexts).buildProductionContextForAi(eq(F), any(), any());
        ReflectionTestUtils.setField(bom, "aiContextService", contexts);
        ReflectionTestUtils.setField(bom, "llmCostScope", scope);


        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        dispatch = new ToolDispatchService(registry, mapper, mock(DashScopeClient.class),
                redundancy, mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", advice);
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ToolRbacEnforcer rbac = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(rbac, "rbacGuard", guard);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(dispatch, "priceUserRepository", users);
        ReflectionTestUtils.setField(dispatch, "pricePermissionService", permissions);
    }

    @Test
    void trendsRespectRequestCostVisibility() throws Exception {
        levels.put("viewer", Map.of("analytics", "r", "finance", "r"));
        bind("finance_manager");
        var visible = call(trends, "finance_manager", Map.of());
        assertThat(visible.getStatus()).isEqualTo("SUCCESS");
        assertThat(mapper.writeValueAsString(visible.getResultData())).contains("100", "147.81", "47.81", "83.17");
        assertThat(mapper.writeValueAsString(visible.getResultData())).contains("861.21", "862.21", "863.21");
        assertThat(new ResultFormatterServiceImpl().format(visible)).contains("100", "147.81", "47.81%");
        bind("viewer");
        hiddenTrends("viewer");
        bind("finance_manager", false);
        hiddenTrends("finance_manager");
        RequestContextHolder.resetRequestAttributes();
        hiddenTrends("finance_manager");
        bind("finance_manager");
        when(mobile.getUserFromToken("finance_manager")).thenThrow(new IllegalStateException());
        hiddenTrends("finance_manager");
        PriceMaskResolver broken = mock(PriceMaskResolver.class);
        when(broken.shouldMaskOperationalCost(any())).thenThrow(new IllegalStateException());
        ReflectionTestUtils.setField(trends, "priceMaskResolver", broken);
        hiddenTrends("finance_manager");
        verify(redundancy, never()).isRedundant(anyString(), eq(trends.getToolName()), any());
    }

    private void hiddenTrends(String role) throws Exception {
        var response = call(trends, role, Map.of());
        assertThat(response.getStatus()).isEqualTo("SUCCESS");
        String display = new ResultFormatterServiceImpl().format(response);
        String payload = mapper.writeValueAsString(response);
        assertThat(payload + display).doesNotContain("上期 100", "147.81", "47.81", "83.17", "31.41", "52.36",
                "costTrend", "costChange", "unitCost", "costRatio", "成本：本期");
        assertThat(response.getMessage()).contains("当前权限下不显示成本金额");
        assertThat(display).contains("当前权限下不显示成本金额", "本期 120", "上期 80", "50%");
        var data = mapper.valueToTree(response.getResultData());
        assertThat(data.at("/comparison/period1/cost").isMissingNode()).isTrue();
        assertThat(data.at("/comparison/period2/cost").isMissingNode()).isTrue();
        assertThat(data.at("/comparison/period1/orderCount").asInt()).isEqualTo(7);
        assertThat(data.at("/data/qualityTrend/0/passRate").asInt()).isEqualTo(93);
        assertThat(data.at("/data/productionTrend/0/value").asInt()).isEqualTo(82);
        assertThat(data.at("/data/qualityTrend/0/value").asInt()).isEqualTo(93);
        assertThat(data.at("/data/materialTrend/0/quantity").asInt()).isEqualTo(4);
        assertThat(data.at("/data/orderTrend/0/orderCount").asInt()).isEqualTo(3);
        assertThat(payload + display).doesNotContain("861.21", "862.21", "863.21");
        assertThat(data.at("/data/productionTrend/0/output").asInt()).isEqualTo(82);
    }

    @Test
    void dailyCostSeriesIsHiddenEvenWithoutComparison() throws Exception {
        bind("viewer");
        var response = call(trends, "viewer", Map.of("metric", "COST"), "只要日序列，不比较");
        assertThat(response.getStatus()).isEqualTo("SUCCESS");
        var data = mapper.valueToTree(response.getResultData());
        assertThat(data.has("comparison")).isFalse();
        assertThat(data.path("metric").asText()).isEqualTo("COST");
        assertThat(mapper.writeValueAsString(response)).doesNotContain("83.17", "31.41", "costTrend", "unitCost");
        assertThat(new ResultFormatterServiceImpl().format(response)).contains("当前权限下不显示成本金额");
    }

    private static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> revenueCases() {
        return java.util.stream.Stream.of("sales", "finance", "custom", "report_finance", "payment_status",
                        "report_payment_status", "finance_stats")
                .flatMap(exit -> java.util.stream.Stream.of("viewer", "sales_manager", "finance_manager",
                                "warehouse_manager", "cashier")
                        .map(role -> org.junit.jupiter.params.provider.Arguments.of(exit, role)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @org.junit.jupiter.params.provider.MethodSource("revenueCases")
    void revenueVisibility(String exit, String role) throws Exception {
        boolean sales = List.of("viewer", "sales_manager", "finance_manager").contains(role);
        boolean cost = role.equals("finance_manager");
        // Grant report entry separately so even a caller without sales reaches the field decision.
        levels.put(role, Map.of("analytics", "r", "finance", cost ? "rw" : "r", "sales", sales ? "r" : "-"));
        var thresholds = mock(ThresholdResolverService.class);
        when(thresholds.getString(F, ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW, null))
                .thenReturn("sales_manager,finance_manager,cashier");
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var orders = new HashMap<>(Map.<String, Object>of("totalOrders", 2, "totalRevenue", 846.52, "averageOrderValue", 423.26));
        var finance = new HashMap<String, Object>(Map.of("totalRevenue", 846.52, "planCount", 7,
                "totalCost", 711.22, "totalProfit", 135.30));
        if (role.equals("cashier")) {
            finance.put("accountsReceivable", 581.12);
            finance.put("accountsPayable", 582.13);
        }
        if (role.equals("sales_manager")) finance.put("销售额", 846.52);
        when(reports.getFinanceReport(eq(F), any(), any())).thenReturn(finance);
        when(reports.getSalesReport(eq(F), any(), any())).thenReturn(orders);
        when(reports.getCustomReport(eq(F), any())).thenReturn(Map.of("data",
                Map.of("sales", orders, "finance", finance)));
        String json;
        if (List.of("sales", "finance", "custom").contains(exit)) {
            var controller = new ReportController(reports, resolver, null, null, null);
            var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(advice)
                    .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
            var path = "/api/mobile/" + F + "/reports/" + exit;
            var req = exit.equals("custom") ? post(path).contentType("application/json").content("{}") : get(path);
            var response = mvc.perform(req.header("Authorization", "Bearer " + role)
                    .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role)))
                    .andExpect(status().isOk()).andReturn().getResponse();
            var data = mapper.readTree(response.getContentAsByteArray()).required("data");
            json = data.toString();
            var order = exit.equals("custom") ? data.at("/data/sales") : data;
            var ledger = exit.equals("custom") ? data.at("/data/finance") : data;
            if (!exit.equals("finance")) {
                assertThat(order.path("totalOrders").asInt()).isEqualTo(2);
                assertThat(order.path("averageOrderValue").asDouble(-1)).isEqualTo(sales ? 423.26 : -1);
                assertThat(order.path("totalRevenue").asDouble(-1)).as(json).isEqualTo(sales ? 846.52 : -1);
            }
            if (!exit.equals("sales")) {
                assertThat(ledger.path("planCount").asInt()).isEqualTo(7);
                if (role.equals("cashier")) assertThat(json).contains("581.12", "582.13");
                if (role.equals("sales_manager")) assertThat(ledger.path("销售额").asDouble()).isEqualTo(846.52);
                assertThat(ledger.path("totalRevenue").asDouble(-1)).as(json).isEqualTo(sales ? 846.52 : -1);
            }
        } else {
            ToolExecutor tool = switch (exit) {
                case "report_finance" -> new ReportFinanceTool();
                case "payment_status" -> new PaymentStatusTool();
                case "report_payment_status" -> new com.cretas.aims.ai.tool.impl.report.ReportPaymentStatusTool();
                default -> new com.cretas.aims.ai.tool.impl.finance.FinanceStatsTool();
            };
            ReflectionTestUtils.setField(tool, "reportService", reports);
            if (!exit.equals("finance_stats")) ReflectionTestUtils.setField(tool, "priceMaskResolver", resolver);
            bind(role);
            var reply = call(tool, role, Map.of());
            assertThat(reply.getStatus()).as(reply.getMessage()).isEqualTo("SUCCESS");
            var view = advice.maskedViewFor(reply.getResultData(), idOf.get(role));
            json = mapper.writeValueAsString(view);
            assertThat(json).contains("planCount");
            if (sales) assertThat(json).contains("\"totalRevenue\":846.52");
            else assertThat(mapper.writeValueAsString(reply) + new ResultFormatterServiceImpl().format(reply))
                    .doesNotContain("846.52").contains("销售金额");
        }
        if (!sales) assertThat(json).doesNotContain("846.52", "423.26").contains("销售金额");
        if (!cost) assertThat(json).doesNotContain("711.22", "135.3");
    }

    @ParameterizedTest
    @ValueSource(strings = {"roe", "roa", "dupont", "liquidity", "solvency", "ratio"})
    void ratioRevenue(String key) throws Exception {
        reportGrants(false);
        when(reports.getFinanceReport(eq(F), any(), any())).thenReturn(Map.of(
                "totalRevenue", 846.52, "totalAssets", 2000, "totalProfit", 200,
                "totalEquity", 1000, "currentAssets", 200, "currentLiabilities", 120, "totalLiabilities", 500));
        ToolExecutor tool = switch (key) {
            case "roe" -> new com.cretas.aims.ai.tool.impl.finance.FinanceRoeTool();
            case "roa" -> new com.cretas.aims.ai.tool.impl.finance.FinanceRoaTool();
            case "dupont" -> new com.cretas.aims.ai.tool.impl.finance.FinanceDupontTool();
            case "liquidity" -> new com.cretas.aims.ai.tool.impl.finance.FinanceLiquidityTool();
            case "solvency" -> new com.cretas.aims.ai.tool.impl.finance.FinanceSolvencyTool();
            default -> new com.cretas.aims.ai.tool.impl.report.ReportFinanceRatioTool();
        };
        ReflectionTestUtils.setField(tool, "reportService", reports);
        String role = "procurement_manager";
        bind(role);
        var reply = call(tool, role, Map.of("ratioType", "DUPONT"));
        assertThat(reply.getStatus()).as(reply.getMessage()).isEqualTo("SUCCESS");
        assertThat(mapper.writeValueAsString(reply.getResultData())).contains("financeData", "销售金额")
                .doesNotContain("846.52", "assetTurnover");
    }

    @ParameterizedTest
    @CsvSource({"month,false", "month,true", "year,false", "year,true", "forecast,false", "forecast,true",
            "salesTwin,false", "salesTwin,true", "workshop,false", "workshop,true"})
    void nestedRevenue(String shape, boolean visible) throws Exception {
        String role = visible ? "sales_manager" : "warehouse_manager";
        levels.put(role, Map.of("analytics", "r", "dashboard", "r", "finance", "r", "sales", visible ? "r" : "-"));
        bind(role);
        var finance = Map.of("totalRevenue", 846.52, "totalCost", 711.22, "totalProfit", 135.30);
        Map<String, Object> report = switch (shape) {
            case "month" -> Map.of("finance", finance);
            case "year" -> Map.of("yearFinance", finance, "monthlyTrend", List.of(Map.of("finance", finance)));
            case "forecast" -> Map.of("avgDailyRevenue", 846.52, "expectedRevenue", 1693.04);
            default -> Map.of("totalRevenue", 846.52, "revenue", 415.21, "salesAmount", 431.31);
        };
        when(reports.getDashboardOverview(eq(F), anyString())).thenReturn(report);
        ToolExecutor tool = switch (shape) {
            case "salesTwin" -> new com.cretas.aims.ai.tool.impl.sales.SalesReportTool();
            case "workshop" -> new com.cretas.aims.ai.tool.impl.report.ReportWorkshopDailyTool();
            default -> new com.cretas.aims.ai.tool.impl.report.ReportSalesTool();
        };
        ReflectionTestUtils.setField(tool, "reportService", reports);
        var reply = call(tool, role, Map.of("period", shape.equals("year") ? "yearly" : "monthly"));
        assertThat(reply.getStatus()).as(reply.getMessage()).isEqualTo("SUCCESS");
        if (!visible) {
            assertThat(mapper.writeValueAsString(reply)).doesNotContain("846.52", "1693.04", "415.21", "431.31");
            assertThat(reply.getMessage()).contains("销售金额");
        }
        checkRevenue(mapper.writeValueAsString(advice.maskedViewFor(reply.getResultData(), idOf.get(role))), shape, visible);
        assertThat(report.toString()).contains("846.52");
    }

    @ParameterizedTest
    @CsvSource({"month,false", "month,true", "year,false", "year,true", "forecast,false", "forecast,true"})
    void nestedRestRevenue(String shape, boolean visible) throws Exception {
        String role = visible ? "sales_manager" : "warehouse_manager";
        levels.put(role, Map.of("analytics", "r", "finance", "r", "sales", visible ? "r" : "-"));
        bind(role);
        var finance = Map.of("totalRevenue", 846.52, "totalCost", 711.22, "totalProfit", 135.30);
        when(reports.getFinanceReport(eq(F), any(), any())).thenReturn(shape.equals("month")
                ? Map.of("finance", finance) : Map.of("yearFinance", finance, "monthlyTrend", List.of(Map.of("finance", finance))));
        when(reports.getForecastReport(F, "production", 2)).thenReturn(Map.of("avgDailyRevenue", 846.52, "expectedRevenue", 1693.04));
        var mvc = MockMvcBuilders.standaloneSetup(new ReportController(reports, resolver, null, null, null))
                .setControllerAdvice(advice).setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        var response = mvc.perform(get("/api/mobile/" + F + "/reports/" + (shape.equals("forecast") ? "forecast" : "finance"))
                .param("type", "production").param("days", "2").header("Authorization", "Bearer " + role)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role)))
                .andExpect(status().isOk()).andReturn().getResponse();
        checkRevenue(mapper.readTree(response.getContentAsByteArray()).required("data").toString(), shape, visible);
    }

    private void checkRevenue(String json, String shape, boolean visible) {
        assertThat(json).doesNotContain("711.22", "135.3");
        if (!visible) {
            assertThat(json).contains("销售金额").doesNotContain("846.52", "1693.04", "415.21", "431.31");
            return;
        }
        assertThat(json).contains("846.52");
        if (shape.equals("year")) assertThat(json.split("846[.]52", -1)).hasSize(3);
        if (shape.equals("forecast")) assertThat(json).contains("1693.04");
        if (shape.equals("salesTwin") || shape.equals("workshop")) assertThat(json).contains("415.21", "431.31");
    }

    @ParameterizedTest
    @CsvSource({"dupont,true", "dupont,false", "ratio,true", "ratio,false"})
    void revenueReason(String key, boolean present) throws Exception {
        reportGrants(false);
        var data = new HashMap<String, Object>(Map.of("totalAssets", 2000, "totalProfit", 200, "totalEquity", 1000));
        if (present) data.put("totalRevenue", 846.52);
        when(reports.getFinanceReport(eq(F), any(), any())).thenReturn(data);
        ToolExecutor tool = key.equals("dupont") ? new com.cretas.aims.ai.tool.impl.finance.FinanceDupontTool()
                : new com.cretas.aims.ai.tool.impl.report.ReportFinanceRatioTool();
        ReflectionTestUtils.setField(tool, "reportService", reports);
        bind("procurement_manager");
        var reply = call(tool, "procurement_manager", Map.of("ratioType", "DUPONT"));
        assertThat(reply.getStatus()).isEqualTo("SUCCESS");
        String json = mapper.writeValueAsString(reply.getResultData());
        if (present) assertThat(json).contains("按权限不显示").doesNotContain("数据不足", "营业收入", "dupontROE");
        else assertThat(json).contains("数据不足", "营业收入").doesNotContain("按权限不显示");
    }

    @ParameterizedTest
    @ValueSource(strings = {"report_sales", "report_dashboard_overview", "dashboard/overview", "customer_revenue_trend"})
    void dashboardAndCustomerSales(String exit) throws Exception {
        for (String role : List.of("warehouse_manager", "sales_manager")) {
            boolean visible = role.equals("sales_manager");
            levels.put(role, Map.of("dashboard", "r", "finance", "r", "sales", visible ? "r" : "-"));
            when(reports.getDashboardOverview(eq(F), anyString())).thenAnswer(i ->
                    new HashMap<>(Map.of("totalRevenue", 846.52, "completedBatches", 16)));
            bind(role);
            String json;
            if (exit.equals("dashboard/overview")) {
                var mvc = MockMvcBuilders.standaloneSetup(new ReportController(reports, resolver, null, null, null))
                        .setControllerAdvice(advice)
                        .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
                var response = mvc.perform(get("/api/mobile/" + F + "/reports/" + exit)
                        .header("Authorization", "Bearer " + role)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role)))
                        .andExpect(status().isOk()).andReturn().getResponse();
                json = mapper.readTree(response.getContentAsByteArray()).required("data").toString();
            } else {
                ToolExecutor tool;
                if (exit.equals("customer_revenue_trend")) {
                    tool = new com.cretas.aims.ai.tool.impl.workdesk.CustomerRevenueTrendTool();
                    var repo = mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class);
                    var order = new com.cretas.aims.entity.inventory.SalesOrder();
                    order.setOrderDate(java.time.LocalDate.now());
                    order.setTotalAmount(new BigDecimal("846.52"));
                    when(repo.findByFactoryIdAndDateRange(eq(F), any(), any())).thenReturn(List.of(order));
                    ReflectionTestUtils.setField(tool, "businessRowScope", mock(com.cretas.aims.security.BusinessRowScope.class));
                    ReflectionTestUtils.setField(tool, "salesOrderRepository", repo);
                } else {
                    tool = exit.equals("report_sales") ? new com.cretas.aims.ai.tool.impl.report.ReportSalesTool()
                            : new com.cretas.aims.ai.tool.impl.report.ReportDashboardOverviewTool();
                    ReflectionTestUtils.setField(tool, "reportService", reports);
                }
                var reply = call(tool, role, Map.of());
                assertThat(reply.getStatus()).as(reply.getMessage()).isEqualTo("SUCCESS");
                json = mapper.writeValueAsString(advice.maskedViewFor(reply.getResultData(), idOf.get(role)));
                if (!visible) assertThat(mapper.writeValueAsString(reply)).doesNotContain("846.52");
            }
            assertThat(json).contains(exit.equals("customer_revenue_trend") ? "orderCount" : "completedBatches");
            if (visible) assertThat(json).contains("846.52");
            else assertThat(json).contains("销售金额").doesNotContain("846.52", "changeFromPrevMonth");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sku", "summary"})
    void salesMarginRevenue(String mode) throws Exception {
        var query = mock(com.cretas.aims.service.reports.OperatingReportGrossMarginQuery.class);
        var row = new HashMap<String, Object>(Map.of("product_type_id", "A", "product_name", "Widget",
                "total_qty", BigDecimal.TEN, "order_count", 1, "line_count", 2, "costed_line_count", 2,
                "revenue", new BigDecimal("846.52"), "costed_revenue", new BigDecimal("846.52"),
                "cost", new BigDecimal("300.82")));
        when(query.fetch(eq(F), any(), any())).thenAnswer(i ->
                com.cretas.aims.service.reports.OperatingReportGrossMarginQuery.payload(
                        new java.util.ArrayList<>(List.of(row)), false));
        ToolExecutor tool;
        if (mode.equals("sku")) {
            tool = new com.cretas.aims.ai.tool.impl.report.SkuGrossMarginTool();
            ReflectionTestUtils.setField(tool, "productTypeRepository", mock(ProductTypeRepository.class));
            ReflectionTestUtils.setField(tool, "realizedQuery", query);
        } else {
            tool = new com.cretas.aims.ai.tool.impl.report.ReportSalesMarginSummaryTool();
            ReflectionTestUtils.setField(tool, "marginQuery", query);
        }
        ReflectionTestUtils.setField(tool, "llmCostScope", ProcessSecretLlmCostScope.standalone());
        reportGrants(true);
        for (String role : List.of("finance_manager", "procurement_manager")) {
            boolean sales = role.equals("procurement_manager");
            levels.put(role, Map.of("finance", sales ? "r" : "rw", "sales", sales ? "r" : "-"));
            bind(role);
            var reply = call(tool, role, Map.of());
            assertThat(reply.getStatus()).as(reply.getMessage()).isEqualTo("SUCCESS");
            String raw = mapper.writeValueAsString(reply);
            String view = mapper.writeValueAsString(advice.maskedViewFor(reply.getResultData(), idOf.get(role)));
            if (sales) assertThat(view).contains("846.52").doesNotContain("300.82");
            else assertThat(raw + view).contains("销售金额").doesNotContain("846.52");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shippedRevenue(boolean visible) throws Exception {
        String role = "finance_manager";
        levels.put(role, Map.of("finance", "rw", "sales", visible ? "r" : "-"));
        bind(role);
        var service = mock(com.cretas.aims.service.finance.ShipmentSkuMarginService.class);
        when(service.summarize(eq(F), any(), any())).thenReturn(
                com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO.builder().status("OK")
                        .periodStart(java.time.LocalDate.now()).periodEnd(java.time.LocalDate.now())
                        .revenue(new BigDecimal("846.52")).cost(new BigDecimal("300.82")).build());
        var rows = mock(com.cretas.aims.security.BusinessRowScope.class);
        when(rows.recordCreatorIds(F)).thenReturn(null);
        var prices = new com.cretas.aims.security.InsightPriceAccess(users,
                new com.cretas.aims.security.PriceVisibility(permissions));
        var query = new com.cretas.aims.service.finance.ShippedGrossProfitChatQuery(
                service, prices, rows, ProcessSecretLlmCostScope.standalone());
        var tool = new com.cretas.aims.ai.tool.impl.report.ReportShippedGrossProfitTool();
        ReflectionTestUtils.setField(tool, "query", query);
        var reply = call(tool, role, Map.of());
        assertThat(reply.getStatus()).as(reply.getMessage()).isEqualTo("SUCCESS");
        assertThat(reply.getMessage()).contains("300.82");
        if (visible) assertThat(reply.getMessage()).contains("846.52");
        else assertThat(mapper.writeValueAsString(reply)).contains("销售金额").doesNotContain("846.52");
    }

    private void reportGrants(boolean both) {
        levels.put("procurement_manager", Map.of("analytics", "rw", "finance", "r"));
        var thresholds = mock(ThresholdResolverService.class);
        when(thresholds.getString(F, ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW, null))
                .thenReturn(both ? "procurement_manager,finance_manager" : "procurement_manager");
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
    }

    @ParameterizedTest
    @CsvSource({"viewer,false,false", "procurement_manager,true,false",
            "finance_manager,false,true", "finance_manager,true,true"})
    void rankUsesCurrentCostGrant(String role, boolean price, boolean cost) throws Exception {
        reportGrants(price && cost);
        bind(role);
        var tool = new ReportBomCostRankTool();
        ReflectionTestUtils.setField(tool, "priceMaskResolver", resolver);
        var types = mock(ProductTypeRepository.class);
        var service = mock(BomService.class);
        var product = new ProductType();
        product.setId("PX");
        product.setName("Widget");
        var amount = new BigDecimal("845.73");
        when(types.findByFactoryIdAndIsActiveTrue(F)).thenReturn(List.of(product));
        when(service.getProductTypesWithBom(F)).thenReturn(List.of("PX"));
        when(service.calculateProductCost(F, "PX")).thenReturn(BomCostSummaryDTO.builder()
                .totalCost(amount).costUnit("元/盒").materialCosts(List.of(
                        BomCostSummaryDTO.MaterialCostItem.builder().subtotal(amount).build())).build());
        ReflectionTestUtils.setField(tool, "productTypeRepository", types);
        ReflectionTestUtils.setField(tool, "bomService", service);
        var result = call(tool, role, Map.of());
        assertThat(result.getStatus()).isEqualTo("SUCCESS");
        var data = mapper.valueToTree(result.getResultData()).path("data");
        if (cost) {
            assertThat(result.getMessage()).contains("845.73");
            assertThat(data.at("/rows/0/totalCost").decimalValue()).isEqualByComparingTo(amount);
            assertThat(data.at("/charts/0/option/series/0/data/0").decimalValue()).isEqualByComparingTo(amount);
            // A dispatch actor alone cannot replace the missing HTTP authorization header.
            bind(role, false);
            var missingHeader = call(tool, role, Map.of());
            assertThat(missingHeader.getMessage()).contains("按当前账号权限不显示");
            assertThat(mapper.writeValueAsString(missingHeader)).doesNotContain("845.73", "Widget");
        } else {
            assertThat(mapper.writeValueAsString(result)).doesNotContain("845.73", "Widget");
            assertThat(result.getMessage()).contains("按当前账号权限不显示");
            verify(service, never()).getProductTypesWithBom(anyString());
        }
        verify(redundancy, never()).isRedundant(anyString(), eq(tool.getToolName()), any());
        verify(redundancy, never()).cacheResult(anyString(), eq(tool.getToolName()), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"viewer,false", "procurement_manager,false", "finance_manager,false", "finance_manager,true"})
    void customSupplyChainPreservesRatingDistributions(String role, boolean both) throws Exception {
        reportGrants(both);
        var suppliers = mock(SupplierRepository.class);
        var customers = mock(CustomerRepository.class);
        when(suppliers.getSupplierRatingDistribution(F)).thenReturn(List.of(
                new Object[]{null, 3L}, new Object[]{5, 7L}));
        when(customers.getCustomerRatingDistribution(F)).thenReturn(List.of(
                new Object[]{1, 4L}, new Object[]{4, 9L}));
        var service = mock(ProductionReportServiceImpl.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service, "supplierRepository", suppliers);
        ReflectionTestUtils.setField(service, "customerRepository", customers);
        var facade = new ReportServiceImpl(null, null, service, null, null);
        var controller = new ReportController(facade, resolver, mock(PlanCostVarianceService.class),
                mock(ProductionPlanRepository.class), mock(ProcessSecretLlmCostScope.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(advice)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        PriceSensitiveContext.clear();
        var response = mvc.perform(post("/api/mobile/" + F + "/reports/custom")
                .contentType("application/json").content(mapper.writeValueAsString(Map.of("reportType", "supply_chain")))
                .header("Authorization", "Bearer " + role)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role)))
                .andExpect(status().isOk()).andReturn().getResponse();
        var data = mapper.readTree(response.getContentAsByteArray()).at("/data/data");
        assertThat(data.required("supplierRatingDistribution")).isEqualTo(
                mapper.valueToTree(Map.of(0, 3, 1, 0, 2, 0, 3, 0, 4, 0, 5, 7)));
        assertThat(data.required("customerRatingDistribution")).isEqualTo(
                mapper.valueToTree(Map.of(0, 0, 1, 4, 2, 0, 3, 0, 4, 9, 5, 0)));
    }

    @ParameterizedTest
    @CsvSource({"viewer,false,false,false", "procurement_manager,true,false,false",
            "finance_manager,false,true,false", "finance_manager,true,true,false", "viewer,false,false,true"})
    void reportWire(String role, boolean price, boolean cost, boolean sales) throws Exception {
        reportGrants(price && cost);
        if (sales) levels.put(role, Map.of("finance", "r", "sales", "r"));
        var plans = mock(ProductionPlanRepository.class);
        var variance = mock(PlanCostVarianceService.class);
        when(plans.findByIdAndFactoryId("P1", F)).thenReturn(Optional.of(new ProductionPlan()));
        var controller = new ReportController(reports, resolver, variance, plans, mock(ProcessSecretLlmCostScope.class));
        var mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(advice)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        var money = new BigDecimal("636.42");
        var unit = new BigDecimal("319.83");
        when(variance.computeForPlan(eq(F), eq("P1"), org.mockito.ArgumentMatchers.anyBoolean())).thenAnswer(inv -> {
            boolean masked = inv.getArgument(2);
            return PlanCostVarianceDTO.builder().planId("P1").priceMasked(masked).comparable(true)
                    .actualCost(money).standardCost(money).totalVariance(money).priceVariance(money)
                    .usageVariance(money).laborVariance(money).substituteVariance(money).varianceRate(money)
                    .recoveredMaterialNote(masked ? null : "636.42元")
                    .allocationMethods(List.of(PlanCostVarianceDTO.AllocationMethod.builder().outputs(List.of(
                            PlanCostVarianceDTO.AllocationOutput.builder().allocatedCost(money).build())).build()))
                    .lines(List.of(PlanCostVarianceDTO.Line.builder().lineType("MATERIAL").materialName("Flour").actualQuantity(BigDecimal.TEN)
                            .actualUnitPrice(masked ? null : unit).snapshotUnitPrice(masked ? null : unit)
                            .actualAmount(masked ? null : money).usageVariance(money).build(),
                            PlanCostVarianceDTO.Line.builder().lineType("LABOR")
                                    .snapshotUnitPrice(masked ? null : money).build())).build();
        });
        var inventory = Map.<String, Object>of("totalValue", 781.24, "totalBatches", 7);
        var orders = Map.<String, Object>of("averageOrderValue", 982.56, "totalOrders", 8);
        var forecast = Map.<String, Object>of("type", "cost", "forecastData", List.of(Map.of("value", 631.41)),
                "historicalSummary", Map.of("total", 632.42, "average", 633.43), "aiAnalysis", "634.44元",
                "reasoningContent", "635.45元");
        when(reports.getInventoryReport(eq(F), any())).thenReturn(inventory);
        when(reports.getSalesReport(eq(F), any(), any())).thenReturn(orders);
        when(reports.getForecastReport(F, "cost", 1)).thenReturn(forecast);
        when(reports.getForecastReport(F, "production", 1)).thenReturn(Map.of("type", "production",
                "forecastData", List.of(Map.of("value", 731.41))));
        when(reports.getCustomReport(F, Map.of("reportType", "sales"))).thenReturn(Map.of("data", orders));
        when(reports.getCustomReport(F, Map.of())).thenReturn(Map.of("data", Map.of(
                "sales", orders, "inventory", inventory, "forecast", forecast,
                "equipment", Map.of("totalValue", 137.89))));
        String root = "/api/mobile/" + F + "/reports/";
        var responses = new java.util.ArrayList<String>();
        for (var request : List.of(get(root + "cost-variance/plans/P1"), get(root + "inventory"),
                get(root + "sales"), get(root + "forecast?type=cost&days=1"),
                get(root + "forecast?type=production&days=1"),
                post(root + "custom").contentType("application/json").content("{}"),
                post(root + "custom").contentType("application/json").content(mapper.writeValueAsString(
                        Map.of("reportType", "sales"))))) {
            PriceSensitiveContext.clear();
            var response = mvc.perform(request.header("Authorization", "Bearer " + role)
                    .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role)))
                    .andExpect(status().isOk()).andReturn().getResponse();
            responses.add(mapper.readTree(response.getContentAsByteArray()).required("data").toString());
        }
        var plan = responses.get(0);
        assertThat(plan).contains("Flour", "actualQuantity", "P1");
        assertThat(plan.contains("319.83")).isEqualTo(price);
        assertThat(plan.contains("636.42")).isEqualTo(cost);
        var details = mapper.readTree(plan);
        assertThat(details.required("amountsHidden").asBoolean()).isEqualTo(!cost);
        assertThat(details.required("priceMasked").asBoolean()).isEqualTo(!price);
        for (String key : List.of("actualCost", "standardCost", "totalVariance", "priceVariance",
                "usageVariance", "laborVariance", "substituteVariance", "varianceRate")) {
            assertThat(details.path(key).isNumber()).as(key).isEqualTo(cost);
        }
        for (String key : List.of("snapshotUnitPrice", "actualUnitPrice")) {
            assertThat(details.at("/lines/0/" + key).isNumber()).as(key).isEqualTo(price);
        }
        verify(variance).computeForPlan(F, "P1", !price);
        assertThat(responses.get(1)).contains("totalBatches");
        assertThat(responses.get(2)).contains("totalOrders");
        assertThat(responses.get(4)).contains("731.41");
        assertThat(responses.get(5)).contains("137.89", "totalBatches", "totalOrders");
        for (int i : List.of(1, 5)) assertThat(responses.get(i).contains("781.24")).isEqualTo(price);
        for (int i : List.of(2, 5, 6)) assertThat(responses.get(i).contains("982.56")).isEqualTo(sales);
        for (int i : List.of(3, 5)) {
            for (String value : List.of("631.41", "632.42", "633.43", "634.44", "635.45")) {
                assertThat(responses.get(i).contains(value)).as(value).isEqualTo(cost);
            }
        }
    }

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
        PriceSensitiveContext.clear();
    }

    private void bind(String role) {
        bind(role, true);
    }

    private void bind(String role, boolean withHeader) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (withHeader) request.addHeader("Authorization", "Bearer " + role);
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private IntentExecuteResponse call(ToolExecutor tool, String role, Map<String, Object> params) {
        return call(tool, role, params, tool.getToolName());
    }

    private IntentExecuteResponse call(ToolExecutor tool, String role, Map<String, Object> params, String input) {
        ReflectionTestUtils.setField(tool, "priceView", advice);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        String name = tool.getToolName();
        var intent = AIIntentConfig.builder().intentCode(name.toUpperCase(java.util.Locale.ROOT))
                .intentCategory("REPORT").intentName(name).toolName(name).build();
        return dispatch.executeWithTool(tool, F, IntentExecuteRequest.builder()
                .userInput(input).context(new HashMap<>(params)).build(), intent, idOf.get(role), role, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"en-US", "it-IT"})
    void localizedNotice(String language) {
        bind("viewer");
        try (var ignored = RequestLocaleContext.bind(language)) {
            String expected = language.equals("en-US") ? "The amounts are hidden" : "Gli importi non sono visibili";
            assertThat(call(batchTool, "viewer", Map.of("batchId", "BT-42")).getMessage()).contains(expected);
            assertThat(call(bom, "viewer", Map.of()).getMessage()).contains(expected);
            var response = call(trends, "viewer", Map.of());
            assertThat(response.getMessage()).contains(expected);
            assertThat(new ResultFormatterServiceImpl().format(response)).contains(expected);
        }
    }

    @Test
    void defaultViewerCanReadBatchButCannotEnterBom() throws Exception {
        levels.put("viewer", Map.of("analytics", "r", "finance", "r"));
        bind("viewer");
        assertThat(batchTool.requiresPermission()).isFalse();
        hidden(call(batchTool, "viewer", Map.of("batchId", "BT-42")), "batch");
        var response = call(bom, "viewer", Map.of());
        assertThat(response.getStatus()).isEqualTo("PERMISSION_DENIED");
        assertThat(response.getResultData()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"batch", "product", "detail", "variance", "summary"})
    void costVisibility(String path) throws Exception {
        ToolExecutor tool = "batch".equals(path) ? batchTool : bom;
        Map<String, Object> params = switch (path) {
            case "batch" -> Map.of("batchId", "BT-42");
            case "product" -> Map.of("productTypeId", "PX");
            default -> Map.of("analysisType", path);
        };
        var cached = List.of(batch, product, factory);
        String before = mapper.writeValueAsString(cached);
        bind("viewer");
        hidden(call(tool, "viewer", params), path);
        bind("finance_manager");
        var visible = call(tool, "finance_manager", params);
        assertThat(visible.getStatus()).isEqualTo("SUCCESS");
        String json = mapper.writeValueAsString(visible);
        switch (path) {
            case "batch" -> assertThat(json).contains("361.21", "362.22", "363.23", "364.24", "1450.9", "145.09");
            case "product" -> assertThat(json).contains("¥836.42", "57.13%", "¥735.16");
            default -> assertThat(json).contains("¥9876.54", "¥987.65", "48.61%", "rank-marker");
        }
        // Same actor and cache fingerprint, but no authorization header on this request.
        bind("finance_manager", false);
        hidden(call(tool, "finance_manager", params), path);
        verify(redundancy, never()).isRedundant(anyString(), eq(tool.getToolName()), any());
        RequestContextHolder.resetRequestAttributes();
        hidden(call(tool, "finance_manager", params), path);
        bind("finance_manager");
        when(mobile.getUserFromToken("finance_manager")).thenThrow(new IllegalStateException());
        hidden(call(tool, "finance_manager", params), path);
        PriceMaskResolver broken = mock(PriceMaskResolver.class);
        when(broken.shouldMaskOperationalCost(any())).thenThrow(new IllegalStateException());
        ReflectionTestUtils.setField(tool, "priceMaskResolver", broken);
        hidden(call(tool, "finance_manager", params), path);
        assertThat(mapper.writeValueAsString(cached)).isEqualTo(before);
    }

    private void hidden(IntentExecuteResponse response, String path) throws Exception {
        String json = mapper.writeValueAsString(response);
        assertThat(response.getStatus()).as(json).isEqualTo("SUCCESS");
        assertThat(json).doesNotContain("361.21", "362.22", "363.23", "364.24", "1450.9", "145.09", "788.33",
                "836.42", "57.13", "735.16", "9876.54", "987.65", "48.61", "31.72", "rank-marker",
                "costData", "bomCost", "actualCost", "rankings", "costAnomalies", "¥");
        assertThat(response.getMessage()).contains("当前权限下不显示成本金额");
        if (!"batch".equals(path)) {
            assertThat(((Map<?, ?>) response.getResultData()).get("preformattedPrompt")).isEqualTo(response.getMessage());
        }
        Map<?, ?> data = (Map<?, ?>) response.getResultData();
        Map<?, ?> quantities = switch (path) {
            case "batch" -> (Map<?, ?>) data.get("productionData");
            case "product" -> data;
            default -> (Map<?, ?>) data.get("summary");
        };
        String quantityKey = switch (path) {
            case "batch" -> "plannedQuantity";
            case "product" -> "totalQuantity";
            default -> "totalOutput";
        };
        assertThat(quantities.get(quantityKey)).isEqualTo(10);
        assertThat(json).contains(switch (path) {
            case "batch" -> "BT-42";
            case "product" -> "Widget";
            default -> "excludedProtectedProductCount";
        });
    }

    @Test
    void trendsDeclareCost() {
        assertThat(com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionRegistry.resolve(trends)
                .orElseThrow().fields()).extracting(Enum::name).contains("COST");
    }

    @ParameterizedTest
    @CsvSource({"warehouse_manager,false,false", "procurement_manager,true,false",
            "finance_manager,false,true", "finance_manager,true,true"})
    void supplyPriceVisibility(String role, boolean price, boolean cost) throws Exception {
        levels.put("warehouse_manager", Map.of("analytics", "r", "finance", "r"));
        levels.put("procurement_manager", Map.of("procurement", "rw", "finance", "r"));
        var thresholds = mock(ThresholdResolverService.class);
        when(thresholds.getString(F, ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW, null))
                .thenReturn(price && cost ? "procurement_manager,finance_manager" : "procurement_manager");
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var service = mock(SupplyImpactService.class);
        var tool = new SupplyImpactQueryTool();
        ReflectionTestUtils.setField(tool, "supplyImpactService", service);
        ReflectionTestUtils.setField(tool, "priceMaskResolver", resolver);
        var source = SupplyImpactDTO.PriceView.builder().percent(BigDecimal.TEN)
                .currentUnitPrice(new BigDecimal("771.21"))
                .products(List.of(SupplyImpactDTO.ProductCostChange.builder().planNumber("PLAN-42")
                        .materialQuantityPerPlanUnit(new BigDecimal("775.21"))
                        .unitCostBefore(new BigDecimal("772.21")).unitCostDelta(new BigDecimal("773.21"))
                        .planCostDelta(new BigDecimal("774.21")).reason("采购价771.21，成本变化773.21").build()))
                .gaps(List.of(SupplyImpactDTO.Gap.builder().code("MATERIAL_NO_UNIT_PRICE")
                        .message("快照价771.21，计划成本变化774.21").build())).build();
        String original = mapper.writeValueAsString(source);
        when(service.price(eq(F), eq("M1"), any())).thenReturn(source);
        bind(role);
        var response = call(tool, role, Map.of("event", "price", "materialTypeId", "M1", "percent", 10));
        assertThat(response.getStatus()).isEqualTo("SUCCESS");
        String tree = mapper.writeValueAsString(response.getResultData());
        String display = new ResultFormatterServiceImpl().format(response);
        assertThat(tree).contains("PLAN-42", "MATERIAL_NO_UNIT_PRICE", "percent");
        assertThat(display).contains("影响分析完成");
        var analysis = mapper.readTree(tree).path("analysis");
        var product = analysis.path("products").get(0);
        assertThat(analysis.has("currentUnitPrice")).isEqualTo(price);
        for (String key : List.of("unitCostBefore", "unitCostDelta", "planCostDelta")) {
            assertThat(product.has(key)).as(key).isEqualTo(cost);
        }
        assertThat(product.has("materialQuantityPerPlanUnit")).isEqualTo(price && cost);
        assertThat(display.contains("采购单价按权限不显示")).isEqualTo(!price);
        assertThat(display.contains("产品成本按权限不显示")).isEqualTo(!cost);
        if (price) assertThat(analysis.path("currentUnitPrice").asText()).isEqualTo("771.21");
        else assertThat(tree + display).doesNotContain("771.21", "775.21");
        if (cost) {
            assertThat(product.path("unitCostBefore").asText()).isEqualTo("772.21");
            assertThat(product.path("unitCostDelta").asText()).isEqualTo("773.21");
            assertThat(product.path("planCostDelta").asText()).isEqualTo("774.21");
        } else assertThat(tree + display).doesNotContain("772.21", "773.21", "774.21");
        if (price && cost) {
            assertThat(tree).contains("采购价771.21", "快照价771.21", "775.21");
            RequestContextHolder.resetRequestAttributes();
            var anonymous = call(tool, role, Map.of("event", "price", "materialTypeId", "M1", "percent", 10));
            assertThat(mapper.writeValueAsString(anonymous.getResultData())
                    + new ResultFormatterServiceImpl().format(anonymous)).contains("PLAN-42")
                    .doesNotContain("771.21", "772.21", "773.21", "774.21", "775.21");
        } else assertThat(tree + display).doesNotContain("775.21", "采购价771.21", "快照价771.21");
        assertThat(mapper.writeValueAsString(source)).isEqualTo(original);
        verify(redundancy, never()).isRedundant(anyString(), eq(tool.getToolName()), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"production", "weekly", "finance", "payment", "reportPayment"})
    void reportVisibility(String key) throws Exception {
        levels.put("viewer", Map.of("analytics", "r", "finance", "r"));
        when(reports.getProductionReport(eq(F), any(), any())).thenReturn(Map.of("totalOutput", 82, "totalCost", 771.21));
        when(reports.getTrendAnalysisReport(eq(F), eq("cost"), anyInt())).thenReturn(Map.of("type", "cost",
                "trendData", List.of(Map.of("date", "2026-01-01", "value", 771.21))));
        when(reports.getFinanceReport(eq(F), any(), any())).thenReturn(Map.of(
                "planCount", 8, "totalCost", 771.21, "materialCost", 772.21, "laborCost", 773.21,
                "equipmentCost", 774.21, "otherCost", 775.21, "avgCostPerPlan", 776.21,
                "totalProfit", 777.21, "profitMargin", 78.21));
        ToolExecutor tool = switch (key) {
            case "production" -> new ReportProductionTool();
            case "weekly" -> new ReportProductionWeeklyComparisonTool();
            case "finance" -> new ReportFinanceTool();
            case "reportPayment" -> new com.cretas.aims.ai.tool.impl.report.ReportPaymentStatusTool();
            default -> new PaymentStatusTool();
        };
        Map<String, Object> params = key.equals("weekly") ? Map.of("type", "cost") : Map.of();
        if (key.equals("production")) ReflectionTestUtils.setField(tool, "clock", java.time.Clock.systemUTC());
        ReflectionTestUtils.setField(tool, "reportService", reports);
        ReflectionTestUtils.setField(tool, "priceMaskResolver", resolver);
        for (String role : ROLES) {
            bind(role);
            var response = call(tool, role, params);
            String tree = mapper.writeValueAsString(response.getResultData());
            String display = new ResultFormatterServiceImpl().format(response);
            assertThat(tree).as(key).contains(switch (key) {
                case "production" -> "totalOutput";
                case "weekly" -> "production_weekly_comparison";
                default -> "planCount";
            });
            assertThat(response.getStatus()).isEqualTo("SUCCESS");
            if (role.equals("finance_manager")) {
                assertThat(tree).contains("771.21");
                if (key.equals("finance")) assertThat(display).contains("777.21", "78.21%", "772.21");
            } else {
                assertThat(tree + display).doesNotContain("771.21", "772.21", "773.21", "774.21",
                        "775.21", "776.21", "777.21", "78.21", "totalCost", "totalProfit", "profitMargin");
            }
        }
        verify(redundancy, never()).isRedundant(anyString(), eq(tool.getToolName()), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"finance_manager", "viewer", "anonymous"})
    void streamedCost(String scenario) throws Exception {
        String role = scenario.equals("anonymous") ? "finance_manager" : scenario;
        levels.put("viewer", Map.of("analytics", "r", "finance", "r"));
        if (!scenario.equals("anonymous")) bind(role, false);
        var intents = mock(com.cretas.aims.service.AIIntentService.class);
        var intent = AIIntentConfig.builder().intentCode("REPORT_TRENDS").intentName("趋势")
                .toolName("report_trends").intentCategory("REPORT").isActive(true).build();
        when(intents.getIntentByCode(F, "REPORT_TRENDS")).thenReturn(Optional.of(intent));
        when(intents.hasPermission("REPORT_TRENDS", role)).thenReturn(true);
        when(registry.getExecutor("report_trends")).thenReturn(Optional.of(trends));
        ReflectionTestUtils.setField(trends, "priceView", advice);
        ReflectionTestUtils.setField(trends, "objectMapper", mapper);
        var sse = spy(new SseStreamingService(intents, null, new com.cretas.aims.config.IntentKnowledgeBase(),
                null, mapper, registry, dispatch, null, mock(DashScopeClient.class), new com.cretas.aims.config.DashScopeConfig()));
        ReflectionTestUtils.setField(sse, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        var factories = mock(com.cretas.aims.repository.FactoryRepository.class);
        var factoryRow = new com.cretas.aims.entity.Factory();
        factoryRow.setId(F);
        factoryRow.setType(com.cretas.aims.entity.enums.FactoryType.FACTORY);
        when(factories.findById(F)).thenReturn(Optional.of(factoryRow));
        ReflectionTestUtils.setField(sse, "factoryCapabilityPackRoutingPolicy",
                new com.cretas.aims.ai.capability.FactoryCapabilityPackRoutingPolicy(factories,
                        new com.cretas.aims.ai.capability.FactoryCapabilityPackSelector(
                                new com.cretas.aims.ai.capability.FactoryCapabilityPackRegistry()), false));
        var domain = mock(BusinessTypeGate.class);
        when(domain.resolveDomain(F)).thenReturn("FACTORY");
        ReflectionTestUtils.setField(sse, "businessTypeGate", domain);
        ReflectionTestUtils.setField(sse, "writeGuardService", new WriteGuardService());
        var result = new java.util.concurrent.CompletableFuture<String>();
        org.mockito.Mockito.doAnswer(inv -> {
            String event = inv.getArgument(1);
            if ("result".equals(event) || "error".equals(event)) result.complete(mapper.writeValueAsString(inv.getArgument(2)));
            return null;
        }).when(sse).sendSseEvent(any(), anyString(), any());
        try {
            sse.executeStream(F, IntentExecuteRequest.builder().intentCode("REPORT_TRENDS").userInput("趋势")
                    .context(new HashMap<>()).build(), idOf.get(role), role);
            String json = result.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(json).contains("SUCCESS", "productionTrend");
            if (scenario.equals("finance_manager")) assertThat(json).contains("83.17");
            else assertThat(json).doesNotContain("83.17", "costTrend");
        } finally {
            sse.destroy();
        }
    }
}
