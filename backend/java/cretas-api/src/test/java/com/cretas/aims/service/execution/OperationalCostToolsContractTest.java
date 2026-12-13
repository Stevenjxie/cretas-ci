package com.cretas.aims.service.execution;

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
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
    private final MobileService mobile = mock(MobileService.class);

    @BeforeEach
    void setUp() {
        PlatformRolePermissionRepository l1 = mock(PlatformRolePermissionRepository.class);
        FactoryModuleConfigRepository l2 = mock(FactoryModuleConfigRepository.class);
        var permissions = new PermissionServiceImpl();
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
        for (String role : ROLES) {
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
        PriceMaskResolver resolver = new PriceMaskResolver(mobile, users, permissions);
        ReflectionTestUtils.setField(trends, "reportService", reports);
        when(reports.getTrendsDashboard(eq(F), anyString(), anyString(), anyInt())).thenReturn(Map.of(
                "productionTrend", List.of(Map.of("output", 82, "unitCost", 31.41)),
                "qualityTrend", List.of(Map.of("passRate", 93)),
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

        ToolRegistry registry = mock(ToolRegistry.class);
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
}
