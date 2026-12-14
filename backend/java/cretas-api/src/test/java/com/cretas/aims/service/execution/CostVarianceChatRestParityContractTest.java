package com.cretas.aims.service.execution;

import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.MobileService;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.report.ReportCostVarianceTool;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.controller.ReportController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.report.CostVarianceReportDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.security.PriceSensitiveSerializerModifier;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 同一个请求身份经真实权限服务、REST 控制器和工具调度后，文字与字段的成本可见性一致。 */
class CostVarianceChatRestParityContractTest {

    private static final String F = "F006";
    /** 覆盖只读 viewer 和没有报表入口权限的角色。 */
    private static final Map<String, Map<String, String>> L1 = Map.of(
            "finance_manager", Map.of("procurement", "-", "finance", "rw"),
            "department_admin", Map.of("procurement", "r", "finance", "r"),
            "procurement_manager", Map.of("procurement", "rw", "finance", "-"),
            "sales_manager", Map.of("procurement", "-", "finance", "-"),
            "warehouse_manager", Map.of("procurement", "r", "finance", "-"),
            "viewer", Map.of("procurement", "r", "finance", "r"));
    private static final List<String> ROLES = List.of("factory_super_admin", "finance_manager", "department_admin",
            "procurement_manager", "sales_manager", "warehouse_manager", "viewer");

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .registerModule(new SimpleModule("PriceSensitiveModule")
                    .setSerializerModifier(new PriceSensitiveSerializerModifier()));
    private final UserRepository users = mock(UserRepository.class);
    private final Map<String, Long> idOf = new HashMap<>();
    private PermissionServiceImpl permissions;
    private PriceFieldResponseAdvice advice;
    private ToolDispatchService dispatch;
    private ReportCostVarianceTool tool;
    private ReportController controller;
    private final CostVarianceReportDTO cached = report();

    @BeforeEach
    void setUp() {
        PlatformRolePermissionRepository l1 = mock(PlatformRolePermissionRepository.class);
        FactoryModuleConfigRepository l2 = mock(FactoryModuleConfigRepository.class);
        permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "platformRepo", l1);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", l2);
        when(l2.findByFactoryIdAndConfigVersion(anyString(), anyInt())).thenReturn(List.of());
        when(l1.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(anyString(), anyString())).thenAnswer(inv -> {
            String level = L1.getOrDefault(inv.getArgument(0), Map.of()).get(inv.getArgument(1));
            if (level == null) return Optional.empty();
            PlatformRolePermission row = new PlatformRolePermission();
            row.setRoleCode(inv.getArgument(0));
            row.setModuleCode(inv.getArgument(1));
            row.setPermissionLevel(level);
            return Optional.of(row);
        });
        MobileService mobile = mock(MobileService.class);
        long id = 300;
        for (String role : ROLES) {
            User u = new User();
            u.setId(++id);
            u.setFactoryId(F);
            u.setUsername("cv-" + role);
            u.setRoleCode(role);
            u.setIsActive(true);
            when(users.findById(id)).thenReturn(Optional.of(u));
            org.mockito.Mockito.lenient().when(users.findByIdAndFactoryId(id, F)).thenReturn(Optional.of(u));
            UserDTO dto = mock(UserDTO.class);
            when(dto.getId()).thenReturn(id);
            when(mobile.getUserFromToken(role)).thenReturn(dto);
            idOf.put(role, id);
        }

        advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);
        ReflectionTestUtils.setField(advice, "objectMapper", mapper);

        ReportService reports = mock(ReportService.class);
        when(reports.getCostVarianceReport(eq(F), any(), any())).thenReturn(cached);
        PriceMaskResolver resolver = new PriceMaskResolver(mobile, users, permissions);
        controller = new ReportController(reports, resolver, null, null, null);
        com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope costScope =
                mock(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.class);
        when(costScope.forCurrentCaller(F)).thenReturn(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Excluded.NONE);
        tool = new ReportCostVarianceTool();
        ReflectionTestUtils.setField(tool, "priceMaskResolver", resolver);
        ReflectionTestUtils.setField(tool, "reportService", reports);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", advice);
        ReflectionTestUtils.setField(tool, "llmCostScope", costScope);

        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        dispatch = new ToolDispatchService(registry, mapper, mock(DashScopeClient.class),
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(dispatch, "priceUserRepository", users);
        ReflectionTestUtils.setField(dispatch, "pricePermissionService", permissions);
    }

    @AfterEach
    void clear() {
        RequestContextHolder.resetRequestAttributes();
        PriceSensitiveContext.clear();
    }

    /** 门槛同一个: 对话工具的权限集合 == REST 控制器类上的 @RequirePermission。 */
    @Test
    void theChatToolAndTheRestEndpointHaveTheSameGate() {
        assertThat(tool.getRequiredPermissions()).containsExactlyInAnyOrderElementsOf(Set.of(restGate()));
    }

    @ParameterizedTest(name = "{0}: 对话 == REST")
    @ValueSource(strings = {"factory_super_admin", "finance_manager", "department_admin",
            "procurement_manager", "sales_manager", "warehouse_manager", "viewer"})
    void chatEqualsRestForEveryRole(String role) throws Exception {
        boolean passes = permissions.hasAnyPermission(users.findById(idOf.get(role)).orElseThrow(), restGate());
        if (Set.of("viewer", "finance_manager", "department_admin").contains(role)) {
            assertThat(passes).isTrue();
        }
        if (!passes) {
            // REST: 类上的 @RequirePermission 403; 对话: ToolRbacEnforcer 按同一个集合拒绝 (门槛同一个, 上一个测试钉住)
            return;
        }
        bind(role);
        JsonNode restData = restBody(role).path("data");
        IntentExecuteResponse chat = chat(role);
        JsonNode chatData = writeThroughAdvice(ApiResponse.success(chat), role).at("/data/resultData/data");
        boolean canReadCost = permissions.hasPermission(users.findById(idOf.get(role)).orElseThrow(), "finance:read_write");
        if ("finance_manager".equals(role)) assertThat(canReadCost).isTrue();
        if ("viewer".equals(role)) assertThat(canReadCost).isFalse();
        if (canReadCost) {
            assertThat(decimalOrNull(restData.path("totalActualCost"))).isEqualByComparingTo("3442.39");
            assertThat(decimalOrNull(chatData.path("totalActualCost"))).isEqualByComparingTo("3442.39");
            assertThat(chat.getMessage()).contains("实际总成本 ¥3442.39");
        } else {
            for (JsonNode data : List.of(restData, chatData)) {
                assertThat(data.path("amountsHidden").asBoolean()).isTrue();
                assertThat(data.path("batchCount").asInt()).isOne();
                assertThat(data.toString()).doesNotContain("3442.39", "98.76", "56.78");
            }
            assertHidden(chat);
        }
        // 批次口径写明是按创建日 (与成本查询按完工日不同, 演示题 Q14 两个批次数对不上却不说, #1810)
        assertThat(chat.getMessage()).as("口径说明 (role=%s)", role).contains("按批次创建日期统计");
    }


    @Test
    void departmentAdminCannotSeeTheCostInChatAndSomeRoleIsRefusedOnBothPaths() throws Exception {
        User deptAdmin = users.findById(idOf.get("department_admin")).orElseThrow();
        assertThat(permissions.hasPermission(deptAdmin, PriceFieldResponseAdvice.FINANCE_READ_PERMISSION))
                .as("前提: 部门管理员没有 finance:read_write (Rule 2b 会剥他)").isFalse();
        assertThat(permissions.hasAnyPermission(deptAdmin, restGate())).isTrue();
        bind("department_admin");
        assertHidden(chat("department_admin"));
        assertThat(decimalOrNull(writeThroughAdvice(ApiResponse.success(chat("department_admin")), "department_admin")
                .at("/data/resultData/data/totalActualCost"))).isNull();

        long refused = ROLES.stream()
                .filter(r -> !permissions.hasAnyPermission(users.findById(idOf.get(r)).orElseThrow(), restGate()))
                .count();
        assertThat(refused).as("阴性对照: 有角色过不了门槛 (REST 403 / 对话工具被拒)").isPositive();
    }

    // ── paths ──────────────────────────────────────────────────────────────

    private static String[] restGate() {
        return ReportController.class.getAnnotation(RequirePermission.class).value();
    }

    private JsonNode restBody(String role) throws Exception {
        try {
            return writeThroughAdvice(controller.getCostVarianceReport(F, null, null, "Bearer " + role), role);
        } finally {
            PriceSensitiveContext.clear();
        }
    }

    private void bind(String role) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer " + role);
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, null));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private void assertHidden(IntentExecuteResponse response) throws Exception {
        assertThat(response.getMessage()).contains("当前权限下不显示成本金额").doesNotContain("¥", "%");
        assertThat(mapper.writeValueAsString(response)).doesNotContain("3442.39", "98.76", "56.78", "731.49");
    }

    @ParameterizedTest
    @ValueSource(strings = {"en-US", "it-IT"})
    void hiddenNoticeUsesRequestLanguage(String language) throws Exception {
        bind("viewer");
        try (var ignored = RequestLocaleContext.bind(language)) {
            var response = chat("viewer");
            assertThat(response.getMessage()).contains("en-US".equals(language)
                    ? "The amounts are hidden" : "Gli importi non sono visibili");
            assertThat(mapper.writeValueAsString(response)).doesNotContain("3442.39", "98.76", "56.78");
        }
    }

    @Test
    void missingIdentityAndResolverFailureHideEvenForFinance() throws Exception {
        assertHidden(chat("finance_manager"));
        bind("finance_manager");
        PriceMaskResolver broken = mock(PriceMaskResolver.class);
        when(broken.shouldMaskOperationalCost(any())).thenThrow(new IllegalStateException());
        ReflectionTestUtils.setField(tool, "priceMaskResolver", broken);
        assertHidden(chat("finance_manager"));
    }

    @Test
    void thresholdCannotProbeHiddenRatesOrChangeSharedReport() throws Exception {
        cached.setComparable(true);
        cached.setComparabilityReason(null);
        cached.setTotalVarianceRate(new BigDecimal("56.78"));
        cached.setTotalVariance(new BigDecimal("731.49"));
        cached.setTotalBomCost(new BigDecimal("2710.90"));
        String original = mapper.writeValueAsString(cached);
        bind("viewer");
        assertHidden(chat("viewer"));
        var params = Map.<String, Object>of("varianceThreshold", 90);
        Map<String, Object> hidden = ReflectionTestUtils.invokeMethod(tool, "doExecute", F, params, Map.of());
        assertThat(mapper.valueToTree(hidden).at("/data/productVariances").size()).isOne();
        assertThat(mapper.writeValueAsString(hidden)).doesNotContain("56.78", "731.49", "98.76", "2710.9", "3442.39");
        bind("finance_manager");
        Map<String, Object> visible = ReflectionTestUtils.invokeMethod(tool, "doExecute", F, params, Map.of());
        assertThat(mapper.valueToTree(visible).at("/data/productVariances").size()).isZero();
        assertThat(visible.get("summary").toString()).contains("731.49", "56.78");
        assertThat(mapper.writeValueAsString(cached)).isEqualTo(original);
    }

    private IntentExecuteResponse chat(String role) {
        AIIntentConfig intent = AIIntentConfig.builder().intentCode("REPORT_COST_VARIANCE")
                .intentCategory("REPORT").intentName("成本差异").toolName("report_cost_variance").build();
        IntentExecuteResponse response = dispatch.executeWithTool(tool, F,
                IntentExecuteRequest.builder().userInput("成本差异").build(),
                intent, idOf.get(role), role, null);
        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        return response;
    }

    private JsonNode writeThroughAdvice(Object body, String role) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("userId", idOf.get(role));
        req.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, null));
        Object stripped = advice.beforeBodyWrite(body, null, MediaType.APPLICATION_JSON, null,
                new ServletServerHttpRequest(req), new ServletServerHttpResponse(new MockHttpServletResponse()));
        return mapper.readTree(mapper.writeValueAsString(stripped));
    }

    private static BigDecimal decimalOrNull(JsonNode node) {
        return node.isNumber() ? node.decimalValue() : null;
    }

    private static CostVarianceReportDTO report() {
        return CostVarianceReportDTO.builder()
                .comparable(false)
                .comparabilityReason(CostVarianceReportDTO.NO_INDEPENDENT_STANDARD_REASON)
                .totalActualCost(new BigDecimal("3442.39"))
                .productVariances(List.of(CostVarianceReportDTO.ProductCostVariance.builder()
                        .actualUnitCost(new BigDecimal("98.76")).varianceRate(new BigDecimal("56.78")).build()))
                .batchCount(1)
                .build();
    }
}
