package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.finance.InvoiceApproveTool;
import com.cretas.aims.ai.tool.impl.finance.PaymentRecordTool;
import com.cretas.aims.ai.tool.impl.sales.SalesRecordPaymentTool;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.controller.finance.ArApController;
import com.cretas.aims.controller.finance.PaymentRecordController;
import com.cretas.aims.controller.finance.PaymentWritePermission;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.config.FactoryConfigService;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import com.cretas.aims.service.finance.FinancePaymentReferenceLock;
import com.cretas.aims.service.finance.FinanceRowScopeQuery;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import java.util.Set;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.enums.InvoiceStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.finance.InvoiceRecord;
import com.cretas.aims.entity.intent.IntentPreviewToken;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.InvoiceRecordRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.OssService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.finance.InvoiceService;
import com.cretas.aims.service.finance.PaymentRecordService;
import com.cretas.aims.service.finance.impl.InvoiceServiceImpl;
import com.cretas.aims.service.finance.impl.PaymentRecordServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = FinancePreviewDispatchPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=6"
})
@Transactional
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FinancePreviewDispatchPostgresContractTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({ArApServiceImpl.class, FinancePaymentReferenceLock.class, SalesRecordPaymentTool.class,
            PaymentRecordServiceImpl.class, InvoiceServiceImpl.class, PaymentRecordTool.class, InvoiceApproveTool.class})
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }


    @Autowired JdbcTemplate jdbc;
    @Autowired SalesOrderRepository orders;
    @Autowired InvoiceRecordRepository invoices;
    @SpyBean PaymentRecordService payments;
    @SpyBean InvoiceService approvals;
    @Autowired SalesRecordPaymentTool quick;
    @MockBean FinanceRowScopeQuery rows;
    @MockBean OssService oss;
    @MockBean DataScopeResolver scopes;
    @Autowired PaymentRecordTool payment;
    @Autowired InvoiceApproveTool invoice;
    private final WriteGuardService guard = new WriteGuardService();
    private final User user = new User();
    private String orderId;
    private String invoiceId;

    private static final String FACTORY = "F006";
    private static final long USER = 42L;

    private final ObjectMapper mapper = new ObjectMapper();
    private final DashScopeClient model = mock(DashScopeClient.class);
    private ToolDispatchService dispatch;
    private final FactoryConfigService config = mock(FactoryConfigService.class);
    private final UserModuleAccessService access = mock(UserModuleAccessService.class);
    private final UserRepository users = mock(UserRepository.class);
    private PreviewTokenService previewTokenService;

    @BeforeEach
    void setUp() {
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        dispatch = new ToolDispatchService(
                registry,
                mapper,
                model,
                mock(ToolCallRedundancyService.class),
                mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class),
                mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class),
                mock(ParameterExtractionLearningService.class));
        previewTokenService = mock(PreviewTokenService.class);
        ReflectionTestUtils.setField(dispatch, "previewTokenService", previewTokenService);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", guard);
        when(previewTokenService.createBoundToken(any())).thenReturn(IntentPreviewToken.builder()
                .token("tok-1").commandDigest("digest-1").expiresAt(LocalDateTime.now().plusMinutes(5)).build());
        when(config.isModuleEnabled(FACTORY, "finance_ar")).thenReturn(true);
        when(access.canAccessModule(user, "finance_ar")).thenReturn(true);
        ReflectionTestUtils.setField(dispatch, "paymentWritePermission",
                new PaymentWritePermission(new FactoryModuleAccess(config, access, users), users));
        user.setId(USER);
        user.setFactoryId(FACTORY);
        when(users.findById(USER)).thenReturn(Optional.of(user));
        var permissions = mock(PermissionService.class);
        when(permissions.hasAnyPermission(any(), any(String[].class))).thenAnswer(call ->
                Arrays.stream((String[]) call.getRawArguments()[1]).anyMatch(GRANTS.get(user.getRoleCode())::contains));
        var rbac = new ToolRbacGuard();
        ReflectionTestUtils.setField(rbac, "userRepository", users);
        ReflectionTestUtils.setField(rbac, "permissionService", permissions);
        var enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", rbac);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", enforcer);
        var chain = new ToolPermissionChain(enforcer, mock(FrontlineAiWriteGrantService.class));
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", new WriteConversationAdmission(chain, registry, null));

        // Only the fixture bypasses unrelated factory/user FKs in the disposable database.
        jdbc.execute("set local session_replication_role = replica");
        jdbc.update("insert into customers(id, factory_id, code, customer_code, name, is_active, created_by, version, created_at, updated_at) "
                + "values ('C1','F006','C1','C1','QA客户',true,42,0,now(),now())");
        SalesOrder order = new SalesOrder();
        order.setId("QA-so");
        order.setFactoryId(FACTORY);
        order.setOrderNumber("SO-784");
        order.setCustomerId("C1");
        order.setCreatedBy(USER);
        order.setOrderDate(LocalDate.now());
        order.setStatus(SalesOrderStatus.FINANCE_APPROVED);
        order.setTotalAmount(new BigDecimal("100"));
        order.setPaidAmount(new BigDecimal("30"));
        orderId = orders.saveAndFlush(order).getId();
        InvoiceRecord inv = new InvoiceRecord();
        inv.setFactoryId(FACTORY);
        inv.setInvoiceNumber("INV-784");
        inv.setSalesOrderId(orderId);
        inv.setCustomerName("QA客户");
        inv.setAmount(BigDecimal.TEN);
        inv.setTotalAmount(BigDecimal.TEN);
        inv.setStatus(InvoiceStatus.REQUESTED);
        invoiceId = invoices.saveAndFlush(inv).getId();
        jdbc.execute("set local session_replication_role = origin");
        em.clear();
    }

    @Autowired EntityManager em;

    private static final Map<String, Set<String>> GRANTS = Map.of(
            "finance_manager", Set.of("finance:read_write"),
            "sales_manager", Set.of("sales:read_write"),
            "sales_with_finance", Set.of("sales:read_write", "finance:read_write"),
            "quality_manager", Set.of("quality:read_write"));

    static Set<String> roles() { return GRANTS.keySet(); }

    private IntentExecuteResponse call(ToolExecutor tool, boolean preview, String role, Map<String, Object> params) {
        String code = tool.getToolName().toUpperCase(Locale.ROOT);
        user.setRoleCode(role);
        var type = "platform_admin".equals(role) ? AuthenticatedActorType.PLATFORM_ADMIN : AuthenticatedActorType.FACTORY_USER;
        var actor = new AuthenticatedActor(type, USER, FACTORY, role);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var request = IntentExecuteRequest.builder().intentCode(code).previewOnly(preview)
                    .userInput(preview ? (tool == payment ? "给销售订单 " + orderId + " 登记一笔收款 20 元，备注 QA-x"
                            : tool == quick ? "客户 C1 快速收款 20 元" : "审核开票申请") : "确认")
                    .context(preview ? new HashMap<>(params) : guard.withServerConfirmation(new HashMap<>(params))).build();
            return dispatch.executeWithTool(tool, FACTORY, request, AIIntentConfig.builder()
                    .intentCode(code).intentName(tool.getDescription()).intentCategory("DATA_OPERATION")
                    .toolName(tool.getToolName()).build(), USER, role, null);
        }
    }

    private Map<String, Object> boundParameters() {
        var captor = ArgumentCaptor.forClass(PreviewTokenService.BoundTokenRequest.class);
        verify(previewTokenService).createBoundToken(captor.capture());
        return captor.getValue().parameters();
    }

    private int paymentCount() {
        em.flush();
        return jdbc.queryForObject("select count(*) from payment_records where factory_id='F006'", Integer.class);
    }

    @Test
    void migrationNarrowsOnlyTheStandardPaymentConfiguration() throws Exception {
        jdbc.execute("""
                CREATE TEMP TABLE ai_intent_configs (
                    id int primary key, intent_code text default 'FINANCE_PAYMENT_RECORD',
                    tool_name text default 'finance_payment_record', required_permission text,
                    factory_id text, deleted_at timestamp, updated_at timestamp
                ) ON COMMIT DROP
                """);
        jdbc.execute("""
                INSERT INTO ai_intent_configs(id, required_permission) VALUES
                (1, 'finance:read_write,sales:read_write'), (2, NULL), (3, 'custom:read_write'),
                (4, NULL), (5, NULL), (6, NULL)
                """);
        jdbc.update("update ai_intent_configs set deleted_at=now() where id=4");
        jdbc.update("update ai_intent_configs set tool_name='other' where id=5");
        jdbc.update("update ai_intent_configs set intent_code='OTHER' where id=6");
        String sql = new org.springframework.core.io.ClassPathResource(
                "db/flyway/V20261215_6784__finance_payment_record_permission.sql")
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        jdbc.execute(sql);
        jdbc.execute(sql);
        assertThat(jdbc.queryForList("select required_permission from ai_intent_configs order by id", String.class))
                .containsExactly("finance:read_write", "finance:read_write", "custom:read_write", null, null, null);
        assertThat(jdbc.queryForList("select old_required_permission from ai_payment_permission_bak_20261215 order by id",
                String.class)).containsExactly("finance:read_write,sales:read_write", null);
        jdbc.update("update ai_intent_configs set factory_id='F006' where id=2");
        jdbc.update("insert into ai_intent_configs(id, required_permission) values (7,'finance:read_write')");
        jdbc.update("insert into ai_payment_permission_bak_20261215(id) values (3),(4),(5),(6)");
        jdbc.update("update ai_intent_configs set required_permission='finance:read_write' where id in (4,5,6)");
        jdbc.update("update ai_intent_configs set tool_name='sales_record_payment' where id=5");
        String restore = new org.springframework.core.io.ClassPathResource(
                "db/flyway/V20261216_6794__restore_payment_page_permission.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        String eligible = "select count(*) from ai_intent_configs c join ai_payment_permission_bak_20261215 b "
                + "on c.id=b.id where c.factory_id is null and c.deleted_at is null "
                + "and c.intent_code='FINANCE_PAYMENT_RECORD' and c.tool_name='finance_payment_record' "
                + "and c.required_permission='finance:read_write'";
        String live = "select count(*) from ai_intent_configs where deleted_at is null";
        assertThat(jdbc.queryForObject(live, Integer.class)).isEqualTo(6);
        assertThat(jdbc.queryForObject(eligible, Integer.class)).isOne();
        jdbc.execute(restore);
        assertThat(jdbc.queryForObject(eligible, Integer.class)).isZero();
        assertThat(jdbc.queryForObject(live, Integer.class)).isEqualTo(6);
        jdbc.execute(restore);
        assertThat(jdbc.queryForList("select required_permission from ai_intent_configs order by id", String.class))
                .containsExactly("finance:read_write,sales:read_write", "finance:read_write", "custom:read_write",
                        "finance:read_write", "finance:read_write", "finance:read_write", "finance:read_write");
        assertThat(jdbc.queryForList("select id from ai_payment_permission_bak_20261216", Integer.class))
                .containsExactly(1);
    }

    @Test
    void qualityCannotPreviewOrConfirm() {
        var params = Map.<String,Object>of("salesOrderId", orderId, "amount", 20);
        for (boolean preview : List.of(true, false)) {
            assertThat(call(payment, preview, "quality_manager", params).getStatus()).isEqualTo("NO_PERMISSION");
        }
        verifyNoInteractions(previewTokenService);
        verify(payments, never()).recordPayment(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertThat(paymentCount()).isZero();
    }

    @Test
    void previewChecksBothPermissionsEvenWithoutConversationAdmission() {
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        assertThat(call(payment, true, "quality_manager", Map.of("salesOrderId", orderId, "amount", 20))
                .getStatus()).isEqualTo("PERMISSION_DENIED");
        assertThat(call(invoice, true, "sales_manager", Map.of("invoiceId", invoiceId))
                .getStatus()).isEqualTo("PERMISSION_DENIED");
        verifyNoInteractions(previewTokenService);
        verifyNoInteractions(payments, approvals);
        assertThat(paymentCount()).isZero();
    }

    @Test
    void platformActorCannotUseFactoryPaymentTools() {
        var params = Map.<String, Object>of("salesOrderId", orderId, "counterpartyId", "C1", "amount", 20);
        for (ToolExecutor tool : List.of(payment, quick)) {
            for (boolean preview : List.of(true, false)) {
                assertThat(call(tool, preview, "platform_admin", params).getStatus()).isEqualTo("NO_PERMISSION");
            }
        }
        verifyNoInteractions(previewTokenService);
        assertThat(paymentCount()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ar_ap_transactions where sales_order_id=?",
                Integer.class, orderId)).isZero();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void paymentModuleMatchesPageEvenWhenDisabledAfterPreview(boolean register) throws Exception {
        ToolExecutor tool = register ? payment : quick;
        var controller = register ? PaymentRecordController.class : ArApController.class;
        String method = register ? "recordPayment" : "recordArPayment";
        var endpoint = Arrays.stream(controller.getDeclaredMethods()).filter(m -> m.getName().equals(method))
                .findFirst().orElseThrow();
        var page = new ModuleEnabledInterceptor(config, access, users, mapper);
        var handler = new HandlerMethod(mock(controller), endpoint);
        var request = new MockHttpServletRequest("POST", "/api/mobile/" + FACTORY + "/receivable/payment");
        request.setAttribute("userId", USER);
        var params = Map.<String, Object>of("salesOrderId", orderId, "counterpartyId", "C1", "amount", 20);
        assertThat(page.preHandle(request, new MockHttpServletResponse(), handler)).isTrue();
        assertThat(call(tool, true, "finance_manager", params).getStatus())
                .isEqualTo(register ? "PREVIEW" : "PREVIEW_UNSUPPORTED");
        var bound = register ? boundParameters() : params;

        when(config.isModuleEnabled(FACTORY, "finance_ar")).thenReturn(false);
        var response = new MockHttpServletResponse();
        assertThat(page.preHandle(request, response, handler)).isFalse();
        assertThat(response.getStatus()).isEqualTo(400);
        var body = mapper.readTree(response.getContentAsString());
        for (boolean preview : List.of(true, false)) {
            var denied = call(tool, preview, "finance_manager", preview ? params : bound);
            assertThat(denied.getStatus()).isEqualTo("NO_PERMISSION");
            assertThat(denied.getMessage()).isEqualTo(body.get("message").asText());
            var data = mapper.valueToTree(denied.getResultData());
            assertThat(data.get("code")).isEqualTo(body.get("code"));
            assertThat(data.get("actionHint")).isEqualTo(body.get("actionHint"));
        }
        when(config.isModuleEnabled(FACTORY, "finance_ar")).thenReturn(true);
        when(access.canAccessModule(user, "finance_ar")).thenReturn(false);
        var noAccess = call(tool, true, "finance_manager", params);
        assertThat(noAccess.getStatus()).isEqualTo("NO_PERMISSION");
        assertThat(mapper.valueToTree(noAccess.getResultData()).path("code").asInt()).isEqualTo(403);
        if (register) verify(previewTokenService).createBoundToken(any());
        else verifyNoInteractions(previewTokenService);
        assertThat(paymentCount()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ar_ap_transactions where factory_id=? and sales_order_id=?",
                Integer.class, FACTORY, orderId)).isZero();
    }

    @ParameterizedTest
    @MethodSource("roles")
    void registrationMatchesPage(String role) {
        checkPage(role, payment, PaymentRecordController.class, "recordPayment", "payment_records");
    }

    @ParameterizedTest
    @MethodSource("roles")
    void quickMatchesPage(String role) {
        // A real AR posting updates the customer and checks its factory and creator foreign keys.
        var factory = new com.cretas.aims.entity.Factory();
        factory.setId(FACTORY);
        factory.setName("测试工厂");
        em.persist(factory);
        em.flush();
        jdbc.update("insert into users(id, factory_id, username, password_hash, is_active, created_at, updated_at) "
                + "values (42,'F006','QA-payment','!',true,now(),now())");
        checkPage(role, quick, ArApController.class, "recordArPayment", "ar_ap_transactions");
    }

    private void checkPage(String role, ToolExecutor tool, Class<?> controller, String method, String table) {
        var endpoint = Arrays.stream(controller.getDeclaredMethods()).filter(m -> m.getName().equals(method))
                .findFirst().orElseThrow();
        var rule = endpoint.getAnnotation(RequirePermission.class);
        if (rule == null) rule = controller.getAnnotation(RequirePermission.class);
        assertThat(rule.requireAll()).isFalse();
        boolean allowed = Arrays.stream(rule.value()).anyMatch(GRANTS.get(role)::contains);
        assertThat(allowed).isEqualTo(!role.equals("quality_manager") && (tool == payment || !role.equals("sales_manager")));
        var params = Map.<String, Object>of("salesOrderId", orderId, "counterpartyId", "C1", "amount", 20);
        String count = "select count(*) from " + table + " where factory_id='F006' and sales_order_id=?";
        var preview = call(tool, true, role, params);
        em.flush();
        assertThat(jdbc.queryForObject(count, Integer.class, orderId)).isZero();
        if (allowed) {
            // Quick receipt has no comparable before-state yet. Exercise write admission separately.
            assertThat(preview.getStatus()).as(preview.getMessage())
                    .isEqualTo(tool == quick ? "PREVIEW_UNSUPPORTED" : "PREVIEW");
            if (tool == quick) verifyNoInteractions(previewTokenService);
            var response = call(tool, false, role, tool == quick ? params : boundParameters());
            em.flush();
            assertThat(jdbc.queryForObject(count, Integer.class, orderId)).as(response.getMessage()).isOne();
        } else {
            for (var denied : List.of(preview, call(tool, false, role, params))) {
                assertThat(denied.getStatus()).as(denied.getMessage()).isEqualTo("NO_PERMISSION");
                assertThat(denied.getMessage()).contains("没有权限");
            }
            verifyNoInteractions(previewTokenService);
            em.flush();
            assertThat(jdbc.queryForObject(count, Integer.class, orderId)).isZero();
        }
    }

    @Test
    void completeRequiredInputsStillExtractRemark() throws Exception {
        when(model.chatWithTools(anyString(), anyString(), anyList())).thenReturn(new ChatCompletionResponse());
        when(model.hasToolCalls(any())).thenReturn(true);
        when(model.getFirstToolCall(any())).thenReturn(ToolCall.of("pay", "extract_parameters",
                mapper.writeValueAsString(Map.of("remark", "QA-x", "amount", 99, "salesOrderId", "OTHER"))));
        var preview = call(payment, true, "sales_manager", Map.of("salesOrderId", orderId, "amount", 20));
        assertThat(preview.getStatus()).as(preview.getMessage()).isEqualTo("PREVIEW");
        assertThat(preview.getConfirmableAction().getNewValues()).containsEntry("remark", "QA-x");
        assertThat(paymentCount()).isZero();
        var bound = boundParameters();
        assertThat(bound).containsEntry("salesOrderId", orderId).containsEntry("remark", "QA-x");
        call(payment, false, "sales_manager", bound);
        assertThat(paymentCount()).isOne();
        assertThat(jdbc.queryForMap("select remark, recorded_by from payment_records where factory_id='F006' "
                + "and sales_order_id=? and amount=20", orderId))
                .containsEntry("remark", "QA-x").containsEntry("recorded_by", USER);
        verify(model).chatWithTools(anyString(), anyString(), anyList());
    }

    @Test
    void paymentPreviewThenConfirm() throws Exception {
        when(model.chatWithTools(anyString(), anyString(), anyList())).thenReturn(new ChatCompletionResponse());
        when(model.hasToolCalls(any())).thenReturn(true);
        when(model.getFirstToolCall(any())).thenReturn(ToolCall.of("pay", "extract_parameters",
                mapper.writeValueAsString(Map.of("amount", 20, "remark", "QA-x"))));
        var result = call(payment, true, "finance_manager", Map.of("salesOrderId", orderId,
                "factoryId", "OTHER", "userId", 999, "paymentDate", "2026-12-15", "paymentMethod", "CASH"));
        assertThat(result.getStatus()).as(result.getMessage()).isEqualTo("PREVIEW");
        verify(model).chatWithTools(anyString(), anyString(), org.mockito.ArgumentMatchers.argThat(tools ->
                mapper.valueToTree(tools).toString().contains("备注 QA-x")));
        assertThat(result.getMessage()).contains("SO-784", "QA客户", "100", "30", "20", "CASH", "2026-12-15", "QA-x");
        assertThat(result.getConfirmableAction()).isNotNull();
        verify(payments, never()).recordPayment(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertThat(paymentCount()).isZero();
        var params = boundParameters();
        assertThat(params).containsEntry("remark", "QA-x").doesNotContainKey("paymentReference");
        var confirmed = call(payment, false, "finance_manager", params);
        assertThat(paymentCount()).as(confirmed.getMessage()).isOne();
        assertThat(jdbc.queryForMap("select recorded_by, remark, payment_reference from payment_records "
                + "where factory_id='F006' and sales_order_id=?", orderId))
                .containsEntry("recorded_by", USER).containsEntry("remark", "QA-x").containsEntry("payment_reference", null);
    }

    @Test
    void invoicePreviewThenConfirm() {
        var result = call(invoice, true, "finance_manager", Map.of("invoiceId", invoiceId,
                "factoryId", "OTHER", "userId", 999));
        assertThat(result.getStatus()).as(result.getMessage()).isEqualTo("PREVIEW");
        assertThat(result.getMessage()).contains(invoiceId, "INV-784", "SO-784", "QA客户", "10", "REQUESTED");
        verify(approvals, never()).approveInvoice(any(), any(), any(), any());
        em.flush();
        assertThat(jdbc.queryForObject("select status from invoice_records where id=?", String.class, invoiceId))
                .isEqualTo("REQUESTED");
        var confirmed = call(invoice, false, "finance_manager", boundParameters());
        em.flush();
        assertThat(jdbc.queryForMap("select reviewed_by, status from invoice_records where factory_id='F006' and id=?", invoiceId))
                .as(confirmed.getMessage()).containsEntry("reviewed_by", USER).containsEntry("status", "APPROVED");
    }

    @Test
    void foreignRecordsAreInvisible() {
        jdbc.execute("set local session_replication_role = replica");
        jdbc.update("update sales_orders set factory_id='OTHER' where id=?", orderId);
        jdbc.update("update invoice_records set factory_id='OTHER' where id=?", invoiceId);
        jdbc.execute("set local session_replication_role = origin");
        var p = call(payment, true, "finance_manager", Map.of("salesOrderId", orderId, "amount", 10, "factoryId", "OTHER"));
        var i = call(invoice, true, "finance_manager", Map.of("invoiceId", invoiceId, "factoryId", "OTHER"));
        for (var response : List.of(p, i)) {
            assertThat(response.getMessage()).contains("不存在").doesNotContain("QA客户");
            assertThat(response.getConfirmableAction()).isNull();
        }
        verifyNoInteractions(previewTokenService);
    }

    @Test
    void refusesNonPositiveAndOverBalance() {
        jdbc.update("""
                insert into ar_ap_transactions(id,factory_id,transaction_number,transaction_type,counterparty_type,
                    counterparty_id,sales_order_id,amount,balance_after,transaction_date,approval_status,
                    self_approved,version,created_at,updated_at)
                values ('QA-old',?,'QA-old','AR_PAYMENT','CUSTOMER','C1',?,-30,70,current_date,'APPROVED',false,0,now(),now())
                """, FACTORY, orderId);
        for (int amount : List.of(-1, 0, 71)) {
            var response = call(payment, true, "finance_manager", Map.of("salesOrderId", orderId, "amount", amount));
            assertThat(response.getMessage()).contains(amount > 0 ? "待收余额" : "大于");
            assertThat(response.getConfirmableAction()).isNull();
        }
        verifyNoInteractions(previewTokenService);
        assertThat(paymentCount()).isZero();
    }
}
