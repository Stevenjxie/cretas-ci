package com.cretas.aims.ai.tool.impl.bom;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.bom.MaterialReplacementImpact;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.bom.BomReverseQueryService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.cretas.aims.service.processsecret.ProcessSecretRecipeGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 物料替换成本影响 (bom_reverse_query REPLACE_ANALYSIS): 成本差额 / 单价与 web 物料替换分析同一判定。
 * 原先文字里无条件写 {@code totalCostDelta=…}, 没有价格查看权限的账号也能在给大模型的上下文里看到成本差额。
 *
 * <p>走真实入口 {@code execute(ToolCall, context)}, 判定用真实 {@link PriceFieldResponseAdvice}, 权限只来自配置的权限码。
 */
@DisplayName("物料替换成本影响: 成本差额 / 单价按价格查看权限配置给, 看不到就不写、字段为空不为 0")
class BomReverseQueryToolPriceVisibilityContractTest {

    private static final long USER_ID = 1L;
    private static final String ROLE = "procurement_manager";
    private final ObjectMapper mapper = new ObjectMapper();

    @org.junit.jupiter.api.BeforeEach
    @AfterEach
    void priceContextMustNotLeak() {
        com.cretas.aims.security.PriceSensitiveContext.clear();
    }

    private static PriceFieldResponseAdvice priceViewFor(Set<String> held) {
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.hasPermission(any(User.class), anyString()))
                .thenAnswer(call -> held.contains(call.<String>getArgument(1)));
        when(permissions.hasConfiguredPermission(any(User.class), anyString(), any()))
                .thenAnswer(call -> held.contains(call.<String>getArgument(1)));
        UserRepository users = mock(UserRepository.class);
        User u = new User();
        u.setId(USER_ID);
        u.setFactoryId("F1");
        u.setRoleCode(ROLE);
        u.setIsActive(true);
        when(users.findById(USER_ID)).thenReturn(Optional.of(u));
        when(users.findByIdAndFactoryId(USER_ID, "F1")).thenReturn(Optional.of(u));
        PriceFieldResponseAdvice advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);
        ReflectionTestUtils.setField(advice, "objectMapper", new ObjectMapper().findAndRegisterModules()
                .registerModule(new PriceSensitiveJacksonConfig().priceSensitiveJacksonModule()));
        return advice;
    }

    /** 旧料 12.50 → 新料 9.75, 一个配方成本 88.80 → 70.10, 差额 -18.70。 */
    private static MaterialReplacementImpact impact() {
        MaterialReplacementImpact.RecipeImpact ri = new MaterialReplacementImpact.RecipeImpact();
        ri.setRecipeId("r1");
        ri.setProductName("卤牛肉");
        ri.setOldRecipeMaterialCost(new BigDecimal("88.80"));
        ri.setNewRecipeMaterialCost(new BigDecimal("70.10"));
        ri.setCostDelta(new BigDecimal("-18.70"));
        MaterialReplacementImpact impact = new MaterialReplacementImpact();
        impact.setOldMaterialId("OLD");
        impact.setNewMaterialId("NEW");
        impact.setOldUnitPrice(new BigDecimal("12.50"));
        impact.setNewUnitPrice(new BigDecimal("9.75"));
        impact.setTotalCostDelta(new BigDecimal("-18.70"));
        impact.setAffectedRecipeCount(1);
        impact.setRecipeBreakdown(new ArrayList<>(List.of(ri)));
        return impact;
    }

    private record Exit(String message, JsonNode data) { }

    private static AuthenticatedActor factoryActor() {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER_ID, "F1", ROLE);
    }

    private BomReverseQueryTool replacementTool(PriceFieldResponseAdvice priceView) {
        BomReverseQueryService reverse = mock(BomReverseQueryService.class);
        when(reverse.analyzeReplacement("F1", "OLD", "NEW")).thenReturn(impact());
        ProcessSecretRecipeGuard guard = mock(ProcessSecretRecipeGuard.class);
        when(guard.permitsFullContent(anyString(), anyString(), anyString())).thenReturn(true);
        BomReverseQueryTool tool = new BomReverseQueryTool();
        ReflectionTestUtils.setField(tool, "reverseQueryService", reverse);
        ReflectionTestUtils.setField(tool, "processSecretGuard", guard);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", priceView);
        return tool;
    }

    private Exit run(Set<String> held) throws Exception {
        var tool = replacementTool(priceViewFor(held));
        JsonNode r;
        try (var scope = AuthenticatedActor.trustedAsyncScope(factoryActor())) {
            r = mapper.readTree(tool.execute(ToolCall.of("t1", tool.getToolName(),
                            "{\"mode\":\"REPLACE_ANALYSIS\",\"materialId\":\"OLD\",\"newMaterialId\":\"NEW\"}"),
                    Map.of("factoryId", "F1", "userId", USER_ID, "userRole", ROLE)));
        }
        assertTrue(r.get("success").asBoolean(), r.toString());
        return new Exit(r.get("data").get("message").asText(), r.get("data").get("data"));
    }

    private static final List<String> TOP_PRICE_FIELDS = List.of("oldUnitPrice", "newUnitPrice", "totalCostDelta");
    private static final List<String> ROW_PRICE_FIELDS = List.of("oldRecipeMaterialCost", "newRecipeMaterialCost", "costDelta");

    @Test
    @DisplayName("无价格查看 (只有生产查看): 文字不写成本差额, 单价 / 差额 / 配方成本字段为空 (不是 0)")
    void withoutPriceViewNoCostDeltaInTextOrFields() throws Exception {
        Exit exit = run(Set.of("production:read"));

        assertTrue(exit.message().contains("按当前账号的权限配置不显示"), exit.message());
        assertTrue(exit.message().contains("1 BOM 受影响"), exit.message());
        for (String figure : List.of("18.7", "12.5", "9.75", "88.8", "70.1", "totalCostDelta=")) {
            assertFalse(exit.message().contains(figure), "文字里出现了 " + figure + ": " + exit.message());
        }
        JsonNode row = exit.data().get("recipeBreakdown").get(0);
        for (String f : TOP_PRICE_FIELDS) {
            assertTrue(exit.data().get(f).isNull(), f + " 应为空 (不是 0): " + exit.data());
        }
        for (String f : ROW_PRICE_FIELDS) {
            assertTrue(row.get(f).isNull(), f + " 应为空 (不是 0): " + row);
        }
        assertEquals("r1", row.get("recipeId").asText());
    }

    @Test
    @DisplayName("阳性对照 —— 有价格查看: 文字写成本差额, 字段都在")
    void withPriceViewCostDeltaPresent() throws Exception {
        Exit exit = run(Set.of("production:read", "procurement:price:view"));

        assertTrue(exit.message().contains("totalCostDelta=-18.70"), exit.message());
        assertEquals(0, exit.data().get("totalCostDelta").decimalValue().compareTo(new BigDecimal("-18.70")));
        assertEquals(0, exit.data().get("oldUnitPrice").decimalValue().compareTo(new BigDecimal("12.50")));
        assertEquals(0, exit.data().get("recipeBreakdown").get(0).get("costDelta").decimalValue()
                .compareTo(new BigDecimal("-18.70")));
    }

    @Test
    void authorizedReplacementThroughRealDispatch() throws Exception {
        var advice = priceViewFor(Set.of("production:read", PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION));
        var tool = replacementTool(advice);
        var registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory("F1", tool.getToolName())).thenReturn(true);
        var dispatch = new ToolDispatchService(registry, mapper, null,
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", advice);
        var guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", ReflectionTestUtils.getField(advice, "userRepository"));
        ReflectionTestUtils.setField(guard, "permissionService", ReflectionTestUtils.getField(advice, "permissionService"));
        var rbac = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(rbac, "rbacGuard", guard);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        var request = IntentExecuteRequest.builder().userInput("查询物料替换的成本影响")
                .context(Map.of("mode", "REPLACE_ANALYSIS", "materialId", "OLD", "newMaterialId", "NEW")).build();
        var intent = AIIntentConfig.builder().intentCode("BOM_REVERSE_QUERY")
                .intentName("BOM 反查").intentCategory("PRODUCTION").toolName(tool.getToolName()).build();

        try (var scope = AuthenticatedActor.trustedAsyncScope(factoryActor())) {
            var response = dispatch.executeWithTool(tool, "F1", request, intent, USER_ID, ROLE, null);
            assertEquals("SUCCESS", response.getStatus(), response.getMessage());
            var data = mapper.valueToTree(response.getResultData()).path("data");
            assertEquals(0, data.path("totalCostDelta").decimalValue().compareTo(new BigDecimal("-18.70")), data.toString());
            assertEquals(0, data.path("oldUnitPrice").decimalValue().compareTo(new BigDecimal("12.50")), data.toString());
            assertEquals(0, data.at("/recipeBreakdown/0/costDelta").decimalValue().compareTo(new BigDecimal("-18.70")), data.toString());
        }
    }

    @Test
    @DisplayName("口径就是 web 物料替换分析 DTO 上的注解值, 不写死角色")
    void specIsTheWebAnnotation() throws Exception {
        String web = MaterialReplacementImpact.class.getDeclaredField("totalCostDelta")
                .getAnnotation(PriceSensitive.class).permission();
        assertEquals(web, BomReverseQueryTool.COST_DELTA_SPEC);
    }

    @Test
    @DisplayName("MaterialReplacementImpact (含 RecipeImpact) 里所有 @PriceSensitive 字段口径相同 (工具只问 totalCostDelta 那一个)")
    void everyPriceSensitiveFieldSharesOneSpec() {
        Map<String, String> specs = new java.util.TreeMap<>();
        for (Class<?> c : List.of(MaterialReplacementImpact.class, MaterialReplacementImpact.RecipeImpact.class)) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                PriceSensitive ps = f.getAnnotation(PriceSensitive.class);
                if (ps != null) specs.put(c.getSimpleName() + "." + f.getName(), ps.permission());
            }
        }
        assertEquals(6, specs.size(), "@PriceSensitive 字段数变了, 复核本工具的置空清单 hideCostFields: " + specs);
        assertEquals(Set.of(BomReverseQueryTool.COST_DELTA_SPEC), Set.copyOf(specs.values()), specs.toString());
    }
}
