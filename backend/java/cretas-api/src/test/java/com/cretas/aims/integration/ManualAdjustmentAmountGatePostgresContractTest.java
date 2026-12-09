package com.cretas.aims.integration;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.controller.finance.ArApController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.CreditStatus;
import com.cretas.aims.entity.enums.PaymentMethod;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.mapper.SupplierMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.CounterpartyAmountWriteGate;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.finance.FinancePaymentReferenceLock;
import com.cretas.aims.service.finance.FinanceRowScopeQuery;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.SupplierServiceImpl;
import com.cretas.aims.service.inventory.OpeningInventoryService;
import com.cretas.aims.service.report.ArApReportProjection;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/**
 * SEC-ADJUST-AMOUNT-1202 on isolated PostgreSQL: the real {@link ArApController} manual adjustment entries behind the
 * real permission interceptor and configuration rows, the real {@link ArApAmountAccess} decision and the real
 * transactional {@link ArApServiceImpl}. Read back from the database with JDBC.
 *
 * <ul>
 *   <li>without finance access the HTTP interceptor refuses submit and approval, leaving the ledger unchanged;</li>
 *   <li>finance rw without purchase-price access can submit; approval moves the balance and rejection does not;</li>
 *   <li>a synthetic finance-write-only permission still hits the independent amount gate;</li>
 *   <li>ledger postings (receivable, receipt) still move the balance with the no-view account as request actor.</li>
 * </ul>
 */
@SpringBootTest(classes = ManualAdjustmentAmountGatePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
                "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.show-sql=false", "spring.datasource.hikari.maximum-pool-size=3",
                "management.endpoint.health.validate-group-membership=false"})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ManualAdjustmentAmountGatePostgresContractTest {
    private static final String SCHEMA = "adjust_amount_" + UUID.randomUUID().toString().replace("-", "");
    private static final String FACTORY = "F-ADJ1202";
    private static final String BASE = "/api/mobile/" + FACTORY + "/finance";
    private static final Set<String> TABLES = Set.of("users", "role_definitions", "ar_ap_transactions",
            "factory_module_configs", "platform_role_permissions", "customers", "suppliers");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(UserRepository|RoleDefinitionRepository|ArApTransactionRepository"
            + "|FactoryModuleConfigRepository|PlatformRolePermissionRepository|CustomerRepository|SupplierRepository)"))
    @Import({PermissionServiceImpl.class, PriceVisibility.class, PriceFieldResponseAdvice.class, ArApAmountAccess.class,
            ArApReportProjection.class, ArApServiceImpl.class, FinanceRowScopeQuery.class,
            FinancePaymentReferenceLock.class, BusinessRowScope.class, DataScopeResolver.class,
            PermissionInterceptor.class, CustomerServiceImpl.class, SupplierServiceImpl.class,
            CustomerMapper.class, SupplierMapper.class})
    static class Runtime {
        @Bean HibernatePropertiesCustomizer narrowSchema() {
            return FactoryShortageConfigPostgresContractTest.Runtime.createOnly(TABLES);
        }
        @Bean ExcelUtil excelUtil() { return mock(ExcelUtil.class); }
        @Bean com.cretas.aims.repository.CustomerSalesUserHistoryRepository salesUserHistory() {
            return mock(com.cretas.aims.repository.CustomerSalesUserHistoryRepository.class);
        }
        @Bean com.cretas.aims.repository.inventory.SalesOrderRepository salesOrders() {
            return mock(com.cretas.aims.repository.inventory.SalesOrderRepository.class);
        }
        @Bean com.cretas.aims.repository.inventory.PurchaseOrderRepository purchaseOrders() {
            return mock(com.cretas.aims.repository.inventory.PurchaseOrderRepository.class);
        }
        @Bean com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository deliveries() {
            return mock(com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository.class);
        }
        @Bean com.cretas.aims.repository.inventory.PurchaseReceiveRecordRepository receives() {
            return mock(com.cretas.aims.repository.inventory.PurchaseReceiveRecordRepository.class);
        }
        @Bean com.cretas.aims.repository.inventory.ReturnOrderRepository returns() {
            return mock(com.cretas.aims.repository.inventory.ReturnOrderRepository.class);
        }
        @Bean com.cretas.aims.repository.finance.ArApPaymentAllocationRepository allocations() {
            return mock(com.cretas.aims.repository.finance.ArApPaymentAllocationRepository.class);
        }
        @Bean com.cretas.aims.repository.inventory.PaymentRequestRepository requests() {
            return mock(com.cretas.aims.repository.inventory.PaymentRequestRepository.class);
        }
        /** Manual adjustments check the accounting period (lazy dependency of ArApServiceImpl); every period is open. */
        @Bean com.cretas.aims.service.finance.AccountingPeriodService accountingPeriods() {
            return mock(com.cretas.aims.service.finance.AccountingPeriodService.class);
        }
    }

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> pgUrl() + "?currentSchema=" + SCHEMA + "&stringtype=unspecified");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", ManualAdjustmentAmountGatePostgresContractTest::pgPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void dropSchema() throws Exception { schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE"); }

    private static void schemaSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(pgUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"), pgPassword());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String pgPassword() { return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""); }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private CustomerRepository customers;
    @Autowired private FactoryModuleConfigRepository configs;
    @Autowired private PermissionServiceImpl permissions;
    @Autowired private PermissionInterceptor permissionInterceptor;
    @Autowired private PriceFieldResponseAdvice advice;
    @Autowired private ArApAmountAccess amountAccess;
    @Autowired private FinanceRowScopeQuery financeRowScopeQuery;
    @Autowired private ArApServiceImpl ledger;
    @Autowired private ObjectMapper mapper;
    private AuthenticatedActor submitter;
    private AuthenticatedActor approver;
    private AuthenticatedActor dispatcher;
    private AuthenticatedActor noFinance;
    private MockMvc http;

    @BeforeEach
    void seed() throws Exception {
        try (var connection = DriverManager.getConnection(pgUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"), pgPassword());
             var statement = connection.createStatement()) {
            connection.setSchema(SCHEMA);
            if (!connection.getMetaData().getTables(null, SCHEMA, "sales_orders", null).next()) {
                FinanceScopePostgresContractTest.createOwnershipSourceTables(statement);
            }
        }
        jdbc.execute("CREATE TABLE IF NOT EXISTS factory_role_data_scopes (factory_id varchar, role_code varchar, data_scope varchar)");
        for (String table : List.of("factory_role_data_scopes", "ar_ap_transactions", "customers", "suppliers",
                "users", "factory_module_configs")) {
            jdbc.execute("DELETE FROM " + table);
        }
        submitter = user("finance_manager", "submit");
        approver = user("finance_manager", "approve");
        dispatcher = user("dispatcher", "noamount");
        noFinance = user("production_manager", "denied");
        // the dispatcher holds finance rw (read_write + approve_adjustment) but is outside the price-view list
        configs.save(FactoryModuleConfig.builder().factoryId(FACTORY).moduleCode("finance")
                .roleModuleOverride(Map.of(
                        "finance_manager", Map.of("finance", "rw"),
                        "dispatcher", Map.of("finance", "rw"),
                        "production_manager", Map.of("finance", "-")))
                .build());
        permissions.invalidateCache();
        var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        when(thresholds.getString(FACTORY, com.cretas.aims.service.canvas.ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW,
                null)).thenReturn("");
        when(thresholds.getString(FACTORY, com.cretas.aims.service.canvas.ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW,
                null)).thenReturn("finance_manager");
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        jdbc.update("INSERT INTO factory_role_data_scopes VALUES (?, ?, 'ALL'), (?, ?, 'ALL')",
                FACTORY, "finance_manager", FACTORY, "dispatcher");
        seedCustomer();

        var mobile = mock(MobileService.class);
        for (AuthenticatedActor who : List.of(submitter, approver, dispatcher, noFinance)) {
            when(mobile.getUserFromToken("u" + who.id())).thenReturn(UserDTO.builder().id(who.id()).build());
        }
        var modules = mock(FactoryConfigService.class);
        when(modules.isModuleEnabled(org.mockito.ArgumentMatchers.eq(FACTORY), anyString())).thenReturn(true);
        var controller = new ArApController(ledger, mapper, mobile, modules, mock(OpeningInventoryService.class));
        ReflectionTestUtils.setField(controller, "financeRowScopeQuery", financeRowScopeQuery);
        ReflectionTestUtils.setField(controller, "amountAccess", amountAccess);
        http = standaloneSetup(controller)
                .setControllerAdvice(advice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(permissionInterceptor)
                .build();
    }

    @Test
    void submitWithoutAmountViewIsRefusedWithNoRowAndWithItCreatesOnePendingRow() throws Exception {
        assertThat(amountAccess.forActor(FACTORY, noFinance).wholeFactory()).as("fixture: no amount view").isFalse();
        assertThat(amountAccess.forActor(FACTORY, dispatcher).wholeFactory()).as("finance rw includes read").isTrue();
        assertThat(permissions.hasPermission(users.findById(dispatcher.id()).orElseThrow(),
                PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)).isFalse();
        assertThat(amountAccess.forActor(FACTORY, submitter).wholeFactory()).as("fixture: amount view").isTrue();
        assertDenied(send(submit("30"), noFinance));
        assertThat(adjustmentRows()).isZero();
        assertThat(balance()).isEqualByComparingTo("42");

        ok(send(submit("30"), dispatcher));
        assertThat(adjustmentRows()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT approval_status FROM ar_ap_transactions WHERE counterparty_id='C1'",
                String.class)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT amount FROM ar_ap_transactions WHERE counterparty_id='C1'",
                BigDecimal.class)).isEqualByComparingTo("30");
        assertThat(balance()).isEqualByComparingTo("42");
    }

    @Test
    void approveNeedsTheAmountViewAsWellAsApprovePermissionAndRejectDoesNot() throws Exception {
        String first = submitted();
        assertDenied(send(post(BASE + "/adjustment/" + first + "/approve"), noFinance));
        assertDenied(send(post(BASE + "/adjustments/batch-approve").contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[\"" + first + "\"]}"), noFinance));
        assertThat(status(first)).isEqualTo("PENDING");
        assertThat(balance()).isEqualByComparingTo("42");

        ok(send(post(BASE + "/adjustment/" + first + "/approve"), approver));
        assertThat(status(first)).isEqualTo("APPROVED");
        assertThat(balance()).isEqualByComparingTo("72");

        // negative control: rejecting keeps its existing permission only and leaves the balance
        String second = submitted();
        ok(send(post(BASE + "/adjustment/" + second + "/reject").param("reason", "录错了"), dispatcher));
        assertThat(status(second)).isEqualTo("REJECTED");
        assertThat(balance()).isEqualByComparingTo("72");
    }

    @Test
    void ledgerPostingsStillMoveTheBalanceWhileTheNoViewAccountIsTheRequestActor() throws Exception {
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, noFinance);
        request.setAttribute("userId", noFinance.id());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            assertThat(ArApAmountAccess.counterpartyOrDenied(amountAccess, FACTORY).wholeFactory())
                    .as("fixture: the bound actor cannot see or write amounts").isFalse();
            ledger.recordReceivable(FACTORY, "C1", null, new BigDecimal("150.00"), LocalDate.now().plusDays(30),
                    submitter.id(), "SEC-ADJUST 出库挂账回归");
            assertThat(balance()).isEqualByComparingTo("192");
            ledger.recordArPayment(FACTORY, "C1", null, new BigDecimal("100.00"), PaymentMethod.BANK_TRANSFER,
                    "ADJ1202-PAY-1", submitter.id(), "SEC-ADJUST 收款回归");
            assertThat(balance()).isEqualByComparingTo("92");
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_transactions WHERE counterparty_id='C1'",
                Integer.class)).isEqualTo(2);
    }

    // ------------------------------------------------------------------ helpers

    private MockHttpServletRequestBuilder submit(String amount) {
        return post(BASE + "/adjustment").param("counterpartyType", "CUSTOMER")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"counterpartyId\":\"C1\",\"amount\":" + amount + ",\"remark\":\"SEC-ADJUST 调整\"}");
    }

    private String submitted() throws Exception {
        MockHttpServletResponse response = send(submit("30"), submitter);
        ok(response);
        return mapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("data").path("id").asText();
    }

    private String status(String id) {
        return jdbc.queryForObject("SELECT approval_status FROM ar_ap_transactions WHERE id=?", String.class, id);
    }

    private int adjustmentRows() {
        return jdbc.queryForObject("SELECT count(*) FROM ar_ap_transactions WHERE counterparty_id='C1'", Integer.class);
    }

    private BigDecimal balance() {
        return jdbc.queryForObject("SELECT current_balance FROM customers WHERE id='C1' AND factory_id=?",
                BigDecimal.class, FACTORY);
    }

    private void assertDenied(MockHttpServletResponse response) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(403);
        JsonNode node = mapper.readTree(body);
        assertThat(node.path("success").asBoolean(true)).as(body).isFalse();
        assertThat(node.path("message").asText()).as(body).contains("您的角色", "财务管理", "权限");
        assertThat(node.path("meta").path("module").asText()).isEqualTo("finance");
        assertThat(node.path("meta").path("role").asText()).isEqualTo("production_manager");
    }

    @Test
    void amountGateRetainsItsOwnDenialForSyntheticWriteOnlyPermission() {
        var synthetic = mock(PermissionService.class);
        var actor = users.findById(dispatcher.id()).orElseThrow();
        when(synthetic.hasPermission(actor, "finance:read_write")).thenReturn(true);
        assertThat(synthetic.hasPermission(actor, "finance:read_write")).isTrue();
        var amounts = new ArApAmountAccess(new PriceVisibility(synthetic), users,
                new DataScopeResolver(users, mock(com.cretas.aims.repository.RoleDefinitionRepository.class), jdbc));
        try (var scope = AuthenticatedActor.trustedAsyncScope(dispatcher)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> CounterpartyAmountWriteGate.requireBalanceChange(amounts, FACTORY))
                    .hasMessageContaining("当前余额").hasMessageContaining(PermissionService.FINANCE_READ_PERMISSION)
                    .hasMessageContaining(PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION)
                    .hasMessageContaining(PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)
                    .isInstanceOfSatisfying(com.cretas.aims.exception.BusinessException.class, error -> {
                        assertThat(error.getCode()).isEqualTo(403);
                        assertThat(error.getErrorCode()).isEqualTo(CounterpartyAmountWriteGate.ERROR_CODE);
                    });
        }
    }

    private void ok(MockHttpServletResponse response) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        assertThat(mapper.readTree(body).path("success").asBoolean()).as(body).isTrue();
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, AuthenticatedActor actor)
            throws Exception {
        MockHttpServletResponse response = http.perform(request.header("Authorization", "Bearer u" + actor.id())
                .requestAttr("userId", actor.id())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
        System.out.println("ADJUST-AMOUNT-PG|" + actor.role() + "#" + actor.id() + "|" + response.getStatus() + "|"
                + response.getContentAsString(StandardCharsets.UTF_8));
        return response;
    }

    private void seedCustomer() {
        var c = new Customer();
        c.setId("C1");
        c.setFactoryId(FACTORY);
        c.setCustomerCode("CUS-ADJ1202");
        c.setCode("CUS-ADJ1202");
        c.setName("客户甲");
        c.setPhone("13800001111");
        c.setCreatedBy(submitter.id());
        c.setCreditLimit(new BigDecimal("200"));
        c.setCurrentBalance(new BigDecimal("42"));
        c.setCreditStatus(CreditStatus.NORMAL);
        c.setIsActive(true);
        customers.saveAndFlush(c);
    }

    private AuthenticatedActor user(String role, String tag) {
        User user = new User();
        user.setUsername(role + "-adj1202-" + tag);
        user.setPasswordHash("test-only");
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, users.save(user).getId(), FACTORY, role);
    }
}
