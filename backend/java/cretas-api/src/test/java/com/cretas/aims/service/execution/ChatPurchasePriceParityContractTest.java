package com.cretas.aims.service.execution;

import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderListTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.security.PriceSensitiveSerializerModifier;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.inventory.PurchaseService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ERP-S6-PO-PRICE-OVERMASK-001 (acc-s6 prod retest of #1370, F006): f006_procurement_mgr (procurement rw,
 * finance「-」) 在对话里「查询采购单」看到 totalAmount / taxAmount 为 null, 而同一账号在 web 采购单列表看得到。
 *
 * <p>成因不在直调分支的价格口径 (那里按配置判定可见), 在响应层: 对话结果到响应层已是 Map, 响应层对 Map 只能按
 * 键名猜 —— Rule 2b 对没有 finance:read 的角色剥掉一切像金额的数字键; REST 的类型化列表只按 @PriceSensitive
 * 口径剥。修复后, 直调分支把「按口径判定可见、已写出」的价格属性绑定到那一份结果上, 响应层不再按键名剥它们。
 *
 * <p>本测试钉「同一个人, 对话里的采购价可见性 == REST 列表的可见性」, 覆盖 F006 的角色。权限判定用真
 * {@link PermissionServiceImpl}, L1 角色 × 模块级别与 prod 一致 (F006 没有这些角色的 L2 覆盖), 响应层用真
 * {@link PriceFieldResponseAdvice}, 序列化用注册了 {@link PriceSensitiveSerializerModifier} 的 ObjectMapper。
 */
@DisplayName("对话采购价可见性 == REST 列表可见性 (同一用户, F006 角色)")
class ChatPurchasePriceParityContractTest {

    private static final String F = "F006";
    /** prod L1 (platform_role_permissions) 里这些角色的 procurement / finance 级别。 */
    private static final Map<String, Map<String, String>> L1 = Map.of(
            "procurement_manager", Map.of("procurement", "rw", "finance", "-"),
            "finance_manager", Map.of("procurement", "-", "finance", "rw"),
            "sales_manager", Map.of("procurement", "-", "finance", "-", "sales", "rw"),
            "warehouse_manager", Map.of("procurement", "r", "finance", "-"),
            "viewer", Map.of("procurement", "r", "finance", "-", "sales", "r"),
            "cashier", Map.of("procurement", "r", "finance", "-"),
            "department_admin", Map.of("procurement", "r", "finance", "r"));

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .registerModule(new SimpleModule("PriceSensitiveModule")
                    .setSerializerModifier(new PriceSensitiveSerializerModifier()));
    private final UserRepository users = mock(UserRepository.class);
    private final Map<String, Long> idOf = new HashMap<>();
    private PermissionServiceImpl permissions;
    private PriceFieldResponseAdvice advice;
    private ToolDispatchService dispatch;
    private PurchaseOrderListTool tool;
    private PurchaseService purchases;
    private org.springframework.test.web.servlet.MockMvc restMvc;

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
        long id = 100;
        for (String role : List.of("factory_super_admin", "procurement_manager", "finance_manager",
                "sales_manager", "warehouse_manager", "viewer", "cashier", "dispatcher", "production_manager", "department_admin")) {
            User u = new User();
            u.setId(++id);
            u.setFactoryId(F);
            u.setUsername("parity-" + role);
            u.setRoleCode(role);
            u.setIsActive(true);
            when(users.findById(id)).thenReturn(Optional.of(u));
            org.mockito.Mockito.lenient().when(users.findByIdAndFactoryId(id, F)).thenReturn(Optional.of(u));
            idOf.put(role, id);
        }

        advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);

        purchases = mock(PurchaseService.class);
        when(purchases.getPurchaseOrderById(F, "PO-PARITY-1")).thenAnswer(inv -> order());
        var controller = new com.cretas.aims.controller.inventory.PurchaseController(purchases, null, null, permissions, users, null, null);
        restMvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new com.cretas.aims.config.PriceSensitiveContextFilter())
                .setControllerAdvice(advice)
                .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper))
                .build();
        when(purchases.searchPurchaseOrdersForChat(anyString(), isNull(), isNull(), isNull(), isNull(),
                org.mockito.ArgumentMatchers.anyBoolean(), anyInt(), anyInt()))
                .thenAnswer(inv -> PageResponse.of(List.of(order()), 1, 10, 1L));
        tool = new PurchaseOrderListTool();
        ReflectionTestUtils.setField(tool, "purchaseService", purchases);
        var rowScope = mock(com.cretas.aims.security.BusinessRowScope.class);
        org.mockito.Mockito.lenient().when(rowScope.recordAccessForExecution(anyString(), any(), any()))
                .thenAnswer(call -> new com.cretas.aims.security.BusinessRowScope.RecordAccess(null, call.getArgument(2), true));
        ReflectionTestUtils.setField(tool, "rowScope", rowScope);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", advice);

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
        ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", advice);
        ReflectionTestUtils.setField(dispatch, "pricePermissionService", permissions);
    }

    @AfterEach
    void clear() {
        PriceSensitiveContext.clear();
    }

    @ParameterizedTest(name = "{0}: 对话 == REST")
    @ValueSource(strings = {"factory_super_admin", "procurement_manager", "finance_manager",
            "sales_manager", "warehouse_manager", "viewer"})
    void chatPurchasePriceVisibilityEqualsRest(String role) throws Exception {
        Boolean rest = restSeesTotalAmount(role);
        Boolean chat = chatSeesTotalAmount(role);
        assertThat(chat).as("role=%s chat vs REST", role).isEqualTo(rest);
    }

    /** 缺陷本体: 配置给了采购读的采购主管 (finance「-」) 在对话里看得到采购价, 与 REST 一致。 */
    @Test
    void procurementManagerSeesPurchasePricesInChat() throws Exception {
        assertThat(restSeesTotalAmount("procurement_manager")).isTrue();
        assertThat(chatSeesTotalAmount("procurement_manager")).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"department_admin", "procurement_manager", "cashier"})
    void purchaseDetailToolAndRestAgreeOnUnitPrice(String role) throws Exception {
        var detail = new com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderDetailTool();
        ReflectionTestUtils.setField(detail, "purchaseService", purchases);
        ReflectionTestUtils.setField(detail, "objectMapper", mapper);
        ReflectionTestUtils.setField(detail, "priceView", advice);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role);
        try (var identity = AuthenticatedActor.trustedAsyncScope(actor);
             var userId = com.cretas.aims.utils.SecurityUtils.trustedUserIdScope(actor.id())) {
            var intent = AIIntentConfig.builder().intentCode("PURCHASE_ORDER_DETAIL")
                    .intentCategory("PROCUREMENT").intentName("采购详情").toolName("purchase_order_detail").build();
            var response = dispatch.executeWithTool(detail, F, IntentExecuteRequest.builder()
                    .userInput("查询采购详情").context(Map.of("orderId", "PO-PARITY-1")).build(),
                    intent, actor.id(), role, null);
            assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
            response = ToolReadPriceGuard.beforeSend(response, value -> {});
            JsonNode chat = writeThroughAdvice(ApiResponse.success(response), role).at("/data/resultData/order/items/0/unitPrice");
            JsonNode rest = restPo(role).at("/items/0/unitPrice");
            boolean expectedVisible = !role.equals("cashier");
            assertThat(!rest.isMissingNode() && !rest.isNull()).isEqualTo(expectedVisible);
            assertThat(!chat.isMissingNode() && !chat.isNull()).isEqualTo(expectedVisible);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"finance_manager", "sales_manager", "dispatcher", "production_manager", "department_admin"})
    void restoredDefaultsShowPurchasePricesOnBothEntrances(String role) throws Exception {
        assertThat(restSeesTotalAmount(role)).as("REST %s", role).isTrue();
        assertThat(chatSeesTotalAmount(role)).as("tool %s", role).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"cashier", "warehouse_manager", "viewer"})
    void defaultPurchasePriceHiddenOnBothEntrances(String role) throws Exception {
        assertThat(restSeesTotalAmount(role)).as("REST %s", role).isFalse();
        assertThat(chatSeesTotalAmount(role)).as("tool %s", role).isFalse();
    }

    @Test
    void configuredFinanceRoleSeesBothEntrances() throws Exception {
        var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        when(thresholds.getString(F, com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW, null))
                .thenReturn("procurement_manager,finance_manager");
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        assertThat(restSeesTotalAmount("finance_manager")).isTrue();
        assertThat(chatSeesTotalAmount("finance_manager")).isTrue();
    }

    @Test
    void personallyGrantedCashierSeesBothEntrances() throws Exception {
        var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        var row = new com.cretas.aims.entity.canvas.FactoryThreshold();
        row.setFactoryId(F);
        row.setThresholdValue(idOf.get("cashier").toString());
        String key = com.cretas.aims.service.canvas.ThresholdKeys.personalGrantKey(
                com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW);
        when(thresholds.resolve(F, key)).thenReturn(Optional.of(row));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        ReflectionTestUtils.setField(permissions, "userRepository", users);
        assertThat(restSeesTotalAmount("cashier")).isTrue();
        assertThat(chatSeesTotalAmount("cashier")).isTrue();
    }

    @Test
    void salesManagerStillSeesSalesOrderAmount() throws Exception {
        var sales = mock(com.cretas.aims.service.inventory.SalesService.class);
        var order = new com.cretas.aims.entity.inventory.SalesOrder();
        order.setTotalAmount(new BigDecimal("123.45"));
        when(sales.getSalesOrderById(F, "SO-1")).thenReturn(order);
        var controller = new com.cretas.aims.controller.inventory.SalesController(
                sales, null, permissions, users, null, null, null, null, null, null, null, null);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new com.cretas.aims.config.PriceSensitiveContextFilter())
                .setControllerAdvice(advice)
                .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper))
                .build();
        long id = idOf.get("sales_manager");
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, F, "sales_manager");
        var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .get("/api/mobile/" + F + "/sales/orders/SO-1")
                .requestAttr("userId", id).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(mapper.readTree(response.getContentAsByteArray()).at("/data/totalAmount").decimalValue())
                .isEqualByComparingTo("123.45");
    }

    @ParameterizedTest
    @ValueSource(strings = {"viewer", "procurement_manager"})
    void listAndDetailSeparateSalesFromCostThroughAdvice(String role) throws Exception {
        var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        when(thresholds.getString(F, com.cretas.aims.service.canvas.ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW, null))
                .thenReturn("viewer");
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var sales = mock(com.cretas.aims.service.inventory.SalesService.class);
        var controller = new com.cretas.aims.controller.inventory.SalesController(
                sales, null, permissions, users, null, null, null, null, null, null, null, null);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller)
                .addFilters(new com.cretas.aims.config.PriceSensitiveContextFilter())
                .setControllerAdvice(advice)
                .setMessageConverters(new org.springframework.http.converter.json.MappingJackson2HttpMessageConverter(mapper))
                .build();
        long id = idOf.get(role);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, F, role);
        for (boolean detail : List.of(false, true)) {
            var order = new com.cretas.aims.entity.inventory.SalesOrder();
            order.setTotalAmount(new BigDecimal("123.45"));
            order.setEstimatedCost(new BigDecimal("81.24"));
            if (detail) when(sales.getSalesOrderById(F, "SO-1")).thenReturn(order);
            else when(sales.getSalesOrders(F, (String) null, 1, 20)).thenReturn(
                    com.cretas.aims.dto.common.PageResponse.of(List.of(order), 1, 20, 1L));
            var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/api/mobile/" + F + "/sales/orders" + (detail ? "/SO-1" : ""))
                    .requestAttr("userId", id).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                    .andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(200);
            var row = mapper.readTree(response.getContentAsByteArray()).at(detail ? "/data" : "/data/content/0");
            if ("viewer".equals(role)) {
                assertThat(row.get("totalAmount").decimalValue()).isEqualByComparingTo("123.45");
                assertThat(row.get("estimatedCost").isNull()).isTrue();
            } else {
                assertThat(row.get("totalAmount").isNull()).isTrue();
                assertThat(row.get("estimatedCost").decimalValue()).isEqualByComparingTo("81.24");
            }
        }
    }

    @Test
    void cashierWithProcurementReadCannotSeePurchaseAmountThroughRealToolDispatch() throws Exception {
        assertThat(chatPo("cashier").path("orderNumber").asText()).isEqualTo("PO-1");
        assertThat(chatSeesTotalAmount("cashier")).isFalse();
        assertThat(chatSeesTotalAmount("procurement_manager")).isTrue();
    }

    @Test
    void cashierSummaryAndPendingToolsDoNotExposePurchaseAmount() throws Exception {
        var rowScope = mock(com.cretas.aims.security.BusinessRowScope.class);
        when(rowScope.recordAccessForExecution(anyString(), any(), any()))
                .thenAnswer(call -> new com.cretas.aims.security.BusinessRowScope.RecordAccess(null, call.getArgument(2), true));
        var ledger = mock(com.cretas.aims.service.listsummary.ListSummaryService.class);
        when(ledger.summarizePurchaseOrders(anyString(), any(), any(), isNull(), org.mockito.ArgumentMatchers.anyBoolean(), org.mockito.ArgumentMatchers.anyBoolean()))
                .thenAnswer(call -> new com.cretas.aims.service.listsummary.ListSummaryService.PurchaseOrderTotals(1,
                        call.<Boolean>getArgument(5) ? new BigDecimal("36.00") : null));
        var summary = new com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderPeriodSummaryTool(ledger, rowScope);
        ReflectionTestUtils.setField(summary, "objectMapper", mapper);
        ReflectionTestUtils.setField(summary, "priceView", advice);
        var engine = mock(com.cretas.aims.service.workflow.WorkflowEngineService.class);
        var instance = new com.cretas.aims.entity.workflow.ApprovalWorkflowInstance();
        instance.setId("OA-1");
        instance.setModuleCode("PURCHASE_ORDER");
        instance.setBusinessEntityId("PO-PARITY-1");
        when(engine.findPendingForRole(anyString(), anyString(), isNull(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(instance)));
        var poRepository = mock(com.cretas.aims.repository.inventory.PurchaseOrderRepository.class);
        when(poRepository.findAllById(any())).thenReturn(List.of(order()));
        var pending = new com.cretas.aims.ai.tool.impl.workflow.ApprovalPendingQueryTool();
        ReflectionTestUtils.setField(pending, "objectMapper", mapper);
        ReflectionTestUtils.setField(pending, "priceView", advice);
        ReflectionTestUtils.setField(pending, "workflowEngine", engine);
        ReflectionTestUtils.setField(pending, "purchaseOrderRepository", poRepository);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get("cashier"), F, "cashier");
        var context = Map.<String, Object>of("factoryId", F, "userId", actor.id(), "userRole", actor.role());
        try (var identity = AuthenticatedActor.trustedAsyncScope(actor);
             var bound = advice.toolPriceDecision(actor).bind()) {
            String result = summary.execute(com.cretas.aims.ai.dto.ToolCall.of("summary", summary.getToolName(),
                    "{\"startDate\":\"2026-10-01\",\"endDate\":\"2026-10-31\"}"), context);
            assertThat(result).contains("totalElements").doesNotContain("36.00", "orderAmount");
            String approvals = pending.execute(com.cretas.aims.ai.dto.ToolCall.of("pending", pending.getToolName(), "{}"), context);
            assertThat(approvals).contains("cashier", "PO-1").doesNotContain("36.00");
        }
    }

    /**
     * 换算系数不是钱 (S6 #1376 复测): PO 明细的 quantityToPriceFactor 名字里带 "Price", 以前被 Rule 2b
     * 当成金额剥掉 —— 采购主管对话里为 null, web 与超管为 1。每个角色, 对话 == REST, 且都看得到这个数。
     */
    @ParameterizedTest(name = "{0}: quantityToPriceFactor 对话 == REST")
    @ValueSource(strings = {"factory_super_admin", "procurement_manager", "finance_manager",
            "sales_manager", "warehouse_manager", "viewer"})
    void theQuantityToPriceFactorIsNotMaskedAsMoney(String role) throws Exception {
        JsonNode rest = restPo(role).at("/items/0/quantityToPriceFactor");
        JsonNode chat = chatPo(role).at("/items/0/quantityToPriceFactor");
        assertThat(chat.isMissingNode()).as("chat payload has the field").isFalse();
        assertThat(chat.toString()).as("role=%s chat vs REST", role).isEqualTo(rest.toString());
        assertThat(chat.decimalValue()).as("role=%s", role).isEqualByComparingTo("2");
    }

    /** A factory can revoke the sales manager's default purchase-price grant. */
    @Test
    void aRoleWithoutThePurchasePricePermissionStillGetsNull() throws Exception {
        var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        when(thresholds.getString(F, com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PURCHASE_PRICE_VIEW, null))
                .thenReturn("procurement_manager");
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        assertThat(chatSeesTotalAmount("sales_manager")).isFalse();
        assertThat(restSeesTotalAmount("sales_manager")).isFalse();
    }

    @Test
    void legacyDispatchDoesNotBorrowCollidingFactoryUsersPricePermission() {
        ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", null);
        var hidden = new java.util.ArrayList<Boolean>();
        when(purchases.searchPurchaseOrdersForChat(anyString(), isNull(), isNull(), isNull(), isNull(),
                org.mockito.ArgumentMatchers.anyBoolean(), anyInt(), anyInt())).thenAnswer(inv -> {
            hidden.add(PriceSensitiveContext.shouldHide(com.cretas.aims.security.PriceSensitive.PURCHASE));
            return PageResponse.of(List.of(order()), 1, 10, 1L);
        });
        long id = idOf.get("procurement_manager");
        var intent = AIIntentConfig.builder().intentCode("PURCHASE_ORDER_LIST")
                .intentCategory("PROCUREMENT").intentName("采购订单查询").toolName("purchase_order_list").build();
        for (var actor : List.of(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, F, "procurement_manager"),
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, id, null, "platform_admin"),
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, "F999", "procurement_manager"))) {
            try (var identity = AuthenticatedActor.trustedAsyncScope(actor);
                 var userId = com.cretas.aims.utils.SecurityUtils.trustedUserIdScope(id)) {
                var response = dispatch.executeWithTool(tool, F, IntentExecuteRequest.builder()
                        .userInput("查询采购单").build(), intent, id, actor.role(), null);
                assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
            }
        }
        assertThat(hidden).containsExactly(false, true, true);
    }

    // ------------------------------------------------------------------ the two paths

    private Boolean restSeesTotalAmount(String role) throws Exception {
        return !restPo(role).at("/totalAmount").isNull();
    }

    private Boolean chatSeesTotalAmount(String role) throws Exception {
        JsonNode amount = chatPo(role).at("/totalAmount");
        return !amount.isMissingNode() && !amount.isNull();
    }

    private JsonNode restPo(String role) throws Exception {
        try {
            long id = idOf.get(role);
            var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, F, role);
            var response = restMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .get("/api/mobile/" + F + "/purchase/orders/PO-PARITY-1")
                    .requestAttr("userId", id).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(200);
            return mapper.readTree(response.getContentAsByteArray()).at("/data");
        } finally {
            PriceSensitiveContext.clear();
        }
    }

    private JsonNode chatPo(String role) throws Exception {
        var actor = new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role);
        try (var identity = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(actor);
             var userId = com.cretas.aims.utils.SecurityUtils.trustedUserIdScope(actor.id())) {
            AIIntentConfig intent = AIIntentConfig.builder().intentCode("PURCHASE_ORDER_LIST")
                    .intentCategory("PROCUREMENT").intentName("采购订单查询").toolName("purchase_order_list").build();
            IntentExecuteResponse response = dispatch.executeWithTool(tool, F,
                    IntentExecuteRequest.builder().userInput("查询采购单").build(), intent, idOf.get(role), role, null);
            assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
            response = ToolReadPriceGuard.beforeSend(response, value -> {});
            return writeThroughAdvice(ApiResponse.success(response), role).at("/data/resultData/content/0");
        } finally {
            PriceSensitiveContext.clear();
        }
    }

    private JsonNode writeThroughAdvice(Object body, String role) throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.setAttribute("userId", idOf.get(role));
        req.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, null));
        Object stripped = advice.beforeBodyWrite(body, null, MediaType.APPLICATION_JSON, null,
                new ServletServerHttpRequest(req), new ServletServerHttpResponse(new MockHttpServletResponse()));
        return mapper.readTree(mapper.writeValueAsString(stripped));
    }

    private static PurchaseOrder order() {
        PurchaseOrder o = new PurchaseOrder();
        o.setId("PO-PARITY-1");
        o.setFactoryId(F);
        o.setOrderNumber("PO-1");
        o.setSupplierId("SUP-1");
        o.setOrderDate(LocalDate.of(2026, 10, 15));
        o.setStatus(PurchaseOrderStatus.COMPLETED);
        o.setTotalAmount(new BigDecimal("36.00"));
        o.setTaxAmount(new BigDecimal("4.68"));
        com.cretas.aims.entity.inventory.PurchaseOrderItem item = new com.cretas.aims.entity.inventory.PurchaseOrderItem();
        item.setMaterialTypeId("MT-1");
        item.setQuantity(new BigDecimal("12"));
        item.setUnitPrice(new BigDecimal("3.00"));
        item.setUnit("kg");
        item.setPriceUnit("箱");
        item.setQuantityToPriceFactor(new BigDecimal("2"));
        o.getItems().add(item);
        return o;
    }
}
