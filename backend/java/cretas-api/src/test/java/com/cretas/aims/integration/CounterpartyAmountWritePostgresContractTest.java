package com.cretas.aims.integration;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.crm.CustomerPurchaseHistoryTool;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.impl.crm.CustomerStatsTool;
import com.cretas.aims.ai.tool.impl.crm.OrderListTool;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.security.CustomerScopeTestFixture;
import com.cretas.aims.controller.CustomerController;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.inventory.CounterpartyLedgerSummaryService;
import com.cretas.aims.service.inventory.TradeCaliberSettings;
import com.cretas.aims.controller.SupplierController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Supplier;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.CreditStatus;
import com.cretas.aims.entity.enums.PaymentMethod;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.mapper.SupplierMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.SupplierRepository;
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
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionGate;
import com.cretas.aims.ai.tool.gateway.readperm.ReadPermModeResolver;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.SupplierService;
import com.cretas.aims.service.finance.FinancePaymentReferenceLock;
import com.cretas.aims.service.finance.FinanceRowScopeQuery;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.SupplierServiceImpl;
import com.cretas.aims.service.report.ArApReportProjection;
import com.cretas.aims.service.supplier.SupplierImportService;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.ByteArrayOutputStream;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/**
 * SEC-CREDIT-WRITE-AMOUNT-1202 (B577) on isolated PostgreSQL: the real transactional {@link CustomerServiceImpl} /
 * {@link SupplierServiceImpl} behind the real controllers, real permission configuration rows and the real
 * {@link ArApServiceImpl} postings. Read back from the database with JDBC, not from the returned DTO.
 *
 * <ul>
 *   <li>without the AR/AP amount view, a request that changes an amount field is a 403 and the whole row is
 *       unchanged in the database (the other fields of the same request too);</li>
 *   <li>absent / unchanged amount fields save normally (negative control);</li>
 *   <li>the finance account writes them (positive control);</li>
 *   <li>ledger postings (receivable on shipment, receipt) still move the balance while the same no-view account
 *       is the request actor (口径 8).</li>
 * </ul>
 */
@SpringBootTest(classes = CounterpartyAmountWritePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
                "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.show-sql=false", "spring.datasource.hikari.maximum-pool-size=3",
                "management.endpoint.health.validate-group-membership=false"})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class CounterpartyAmountWritePostgresContractTest {
    private static final String SCHEMA = "amount_write_" + UUID.randomUUID().toString().replace("-", "");
    private static final String FACTORY = "F-B577";
    private static final Set<String> TABLES = Set.of("users", "role_definitions", "ar_ap_transactions",
            "payment_records", "sales_orders", "sales_delivery_records", "purchase_orders",
            "purchase_receive_records", "ar_ap_payment_allocations", "payment_requests", "return_orders",
            "factory_module_configs", "platform_role_permissions", "customers", "suppliers");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(UserRepository|RoleDefinitionRepository|PaymentRecordRepository|ArApTransactionRepository"
            + "|FactoryModuleConfigRepository|PlatformRolePermissionRepository|CustomerRepository|SupplierRepository"
            + "|FactoryEntityDirectoryRepository)"))
    @Import({PermissionServiceImpl.class, PriceVisibility.class, PriceFieldResponseAdvice.class, ArApAmountAccess.class,
            ArApReportProjection.class, ArApServiceImpl.class, FinanceRowScopeQuery.class,
            FinancePaymentReferenceLock.class, BusinessRowScope.class, DataScopeResolver.class,
            PermissionInterceptor.class, CustomerServiceImpl.class, SupplierServiceImpl.class,
            CustomerMapper.class, SupplierMapper.class, CounterpartyLedgerSummaryService.class})
    static class Runtime {
        @Bean TradeCaliberSettings tradeCaliberSettings() { return mock(TradeCaliberSettings.class); }
        @Bean HibernatePropertiesCustomizer narrowSchema() {
            return FactoryShortageConfigPostgresContractTest.Runtime.createOnly(TABLES);
        }
        @Bean ExcelUtil excelUtil() { return new ExcelUtil(); }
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
    }

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> pgUrl() + "?currentSchema=" + SCHEMA + "&stringtype=unspecified");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", CounterpartyAmountWritePostgresContractTest::pgPassword);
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
    @Autowired private SupplierRepository suppliers;
    @Autowired private FactoryModuleConfigRepository configs;
    @Autowired private PermissionServiceImpl permissions;
    private com.cretas.aims.service.canvas.ThresholdResolverService thresholds;
    @Autowired private PermissionInterceptor permissionInterceptor;
    @Autowired private PriceFieldResponseAdvice advice;
    @Autowired private ArApAmountAccess amountAccess;
    @Autowired private BusinessRowScope rowScope;
    @Autowired private CustomerService customerService;
    @Autowired private FactoryEntityDirectoryRepository directory;
    @Autowired private SupplierService supplierService;
    @Autowired private ArApServiceImpl ledger;
    @Autowired private ObjectMapper mapper;
    private AuthenticatedActor sales;
    private AuthenticatedActor procurement;
    private AuthenticatedActor finance;
    private MockMvc http;

    @BeforeEach
    void seed() throws Exception {
        jdbc.execute("CREATE TABLE IF NOT EXISTS sales_order_items (sales_order_id varchar, product_name varchar,"
                + " quantity numeric, unit varchar, unit_price numeric, delivered_quantity numeric, deleted_at timestamp)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS factory_role_data_scopes (factory_id varchar, role_code varchar, data_scope varchar)");
        for (String table : List.of("sales_order_items", "sales_orders", "factory_role_data_scopes", "ar_ap_transactions", "customers", "suppliers",
                "users", "factory_module_configs")) {
            jdbc.execute("DELETE FROM " + table);
        }
        sales = user("sales_manager");
        procurement = user("procurement_manager");
        finance = user("finance_manager");
        // sales / procurement edit counterparties (module rw) but hold neither finance:read nor the AR/AP grant
        configs.save(FactoryModuleConfig.builder().factoryId(FACTORY).moduleCode("finance")
                .roleModuleOverride(Map.of(
                        "sales_manager", Map.of("sales", "rw", "finance", "-"),
                        "procurement_manager", Map.of("procurement", "rw", "finance", "-"),
                        "finance_manager", Map.of("finance", "rw", "sales", "rw", "procurement", "rw")))
                .build());
        permissions.invalidateCache();
        thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        when(thresholds.getString(FACTORY, com.cretas.aims.service.canvas.ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW,
                null)).thenReturn("");
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        jdbc.update("INSERT INTO factory_role_data_scopes VALUES (?, ?, 'ALL'), (?, ?, 'ALL'), (?, ?, 'ALL')",
                FACTORY, sales.role(), FACTORY, procurement.role(), FACTORY, finance.role());
        seedCustomer();
        seedSupplier();

        var mobile = mock(MobileService.class);
        when(mobile.getUserFromToken(anyString())).thenReturn(UserDTO.builder().id(finance.id()).build());
        var customerController = new CustomerController(customerService, mobile, null, null);
        ReflectionTestUtils.setField(customerController, "arApAmountAccess", amountAccess);
        ReflectionTestUtils.setField(customerController, "counterpartyRowScope", rowScope);
        var supplierController = new SupplierController(supplierService, mobile, null,
                mock(SupplierImportService.class), mapper);
        ReflectionTestUtils.setField(supplierController, "arApAmountAccess", amountAccess);
        ReflectionTestUtils.setField(supplierController, "counterpartyRowScope", rowScope);
        http = standaloneSetup(customerController, supplierController)
                .setControllerAdvice(advice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(permissionInterceptor)
                .build();
    }

    private void salesAmountRoles(String roles) {
        when(thresholds.getString(FACTORY, com.cretas.aims.service.canvas.ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW,
                null)).thenReturn(roles);
        permissions.invalidateCache();
    }

    @ParameterizedTest
    @ValueSource(strings = {"-", "r"})
    void readGateFollowsSalesAmountOverridesIndependentlyOfStatements(String salesRead) throws Exception {
        seedOrders();
        var env = new org.springframework.mock.env.MockEnvironment().withProperty(ReadPermModeResolver.PROPERTY, "enforce");
        var statements = new StatementAmountAccess(permissions, users);
        var gate = new ToolReadPermissionGate(new ReadPermModeResolver(env, null), null, users, permissions,
                new PriceVisibility(permissions), statements, mapper);
        var config = configs.findByFactoryIdAndConfigVersion(FACTORY, 1).get(0);
        var site = ToolInvocationEntry.Site.GOVERNED_GATEWAY;
        for (String level : List.of("-", "r", "-")) {
            config.setRoleModuleOverride(Map.of(sales.role(), Map.of("sales", "r", "finance", "-"),
                    finance.role(), Map.of("finance", "r", "sales", salesRead)));
            config = configs.saveAndFlush(config);
            salesAmountRoles("r".equals(level) ? "sales_manager,finance_manager" : "sales_manager");
            assertThat(statements.canView(FACTORY, sales.id())).isFalse();
            assertThat(permissions.hasPermission(users.findById(finance.id()).orElseThrow(), "finance:read")).isTrue();
            String raw = history(sales, "C1");
            assertThat(raw).contains("718.23", "2154.69");
            for (var actor : List.of(sales, finance)) {
                var ctx = Map.<String, Object>of("factoryId", FACTORY, "userId", actor.id(), "userRole", actor.role());
                boolean visible = actor == sales || "r".equals(level);
                String result = gate.afterRead(site, new CustomerPurchaseHistoryTool(), ctx, raw);
                assertThat(result.contains("718.23")).isEqualTo(visible);
                assertThat(result.contains("2154.69")).isEqualTo(visible);
                String stats = gate.afterRead(site, new CustomerStatsTool(), ctx,
                        "{\"contractAmount\":2986.24,\"averageOrderValue\":1493.12,\"totalSales\":2986.24}");
                assertThat(stats.contains("2986.24")).isEqualTo(visible);
                assertThat(stats.contains("1493.12")).isEqualTo(visible);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"-", "r"})
    void purchaseHistoryUsesSalesAmountEvenWhenFinanceReadIsGranted(String salesRead) throws Exception {
        seedOrders();
        var config = configs.findByFactoryIdAndConfigVersion(FACTORY, 1).get(0);
        for (String level : List.of("-", "r", "-")) {
            config.setRoleModuleOverride(Map.of(sales.role(), Map.of("sales", "r", "finance", "-"),
                    finance.role(), Map.of("finance", "r", "sales", salesRead)));
            config = configs.saveAndFlush(config);
            salesAmountRoles("r".equals(level) ? "sales_manager,finance_manager" : "sales_manager");
            assertThat(permissions.hasPermission(users.findById(finance.id()).orElseThrow(), "finance:read")).isTrue();
            assertHistory(finance, "r".equals(level));
            assertHistory(sales, true);
            assertStats(finance, "r".equals(level));
            assertStats(sales, true);
        }
    }

    private void seedOrders() {
        jdbc.update("INSERT INTO sales_orders(id,factory_id,order_number,order_date,status,customer_id,total_amount,invoiced_amount,"
                + " created_at,updated_at,created_by,version,vflag,customer_stock_fulfillment_mode)"
                + " VALUES ('SO1',?,'SO1',CURRENT_DATE,'CONFIRMED','C1',2154.69,0,"
                + " now(),now(),?,0,'UNCREATED','ORDER_DRIVEN'),"
                + " ('SO2',?,'SO2',CURRENT_DATE,'COMPLETED','C1',831.55,100,"
                + " now(),now(),?,0,'UNCREATED','ORDER_DRIVEN')", FACTORY, sales.id(), FACTORY, sales.id());
        jdbc.update("INSERT INTO sales_order_items VALUES ('SO1','苹果',3,'箱',718.23,1,NULL)");
    }

    @Test
    void missingActorAndPermissionInfoMasksBothCustomerTools() throws Exception {
        seedOrders();
        assertHistory(null, false);
        assertStats(null, false);
    }

    @Test
    void fallbackSalesReadWithoutSalesAmountMasksOrderListSummaryAndBothCustomerTools() throws Exception {
        seedOrders();
        configs.deleteAll();
        salesAmountRoles("");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM platform_role_permissions", Long.class)).isZero();
        assertThat(permissions.hasPermission(users.findById(sales.id()).orElseThrow(), "sales:read")).isTrue();
        assertThat(permissions.hasPermission(users.findById(sales.id()).orElseThrow(), "sales_amount:view")).isFalse();
        var service = mock(SalesService.class);
        var order = new SalesOrder();
        order.setCustomerName("C1");
        order.setTotalAmount(new BigDecimal("2154.69"));
        when(service.getSalesOrders(FACTORY, 1, OrderListTool.SUMMARY_PAGE_SIZE))
                .thenReturn(PageResponse.of(List.of(order), 1, OrderListTool.SUMMARY_PAGE_SIZE, 1L));
        var data = mapper.readTree(execute(new OrderListTool(service), sales, Map.of("groupBy", "customer"))).path("data");
        assertThat(data.path("rankBy").asText()).as(data.toString()).isEqualTo(OrderListTool.RANK_BY_COUNT);
        assertThat(data.at("/customerSummary/0/orderCount").asInt()).isOne();
        assertThat(data.at("/customerSummary/0").has(OrderListTool.CUSTOMER_AMOUNT)).isFalse();
        assertHistory(sales, false);
        assertStats(sales, false);
    }

    private void assertStats(AuthenticatedActor actor, boolean visible) throws Exception {
        var tool = new CustomerStatsTool();
        ReflectionTestUtils.setField(tool, "customerService", customerService);
        ReflectionTestUtils.setField(tool, "customerRepository", customers);
        ReflectionTestUtils.setField(tool, "arApAmountAccess", amountAccess);
        ReflectionTestUtils.setField(tool, "counterpartyRowScope", rowScope);
        String wire = execute(tool, actor, Map.of("customerId", "C1"));
        var stats = mapper.readTree(wire).at("/data/customerStatistics");
        assertThat(stats.path("totalOrders").asInt()).as(wire).isEqualTo(2);
        var amounts = Map.of("contractAmount", "2986.24", "totalSales", "2986.24", "averageOrderValue", "1493.12",
                "pendingShipmentAmount", "1436.46", "pendingInvoiceAmount", "731.55");
        amounts.forEach((key, value) -> {
            if (visible) {
                assertThat(stats.path(key).decimalValue()).as(key).isEqualByComparingTo(value);
            } else {
                assertThat(stats.path(key).asText()).as(key).isEqualTo("按权限不显示");
                assertThat(wire).doesNotContain(value);
            }
        });
        if (actor == sales) assertThat(stats.has("currentBalance")).isFalse();
    }

    private void assertHistory(AuthenticatedActor actor, boolean visible) throws Exception {
        String wire = history(actor, "C1");
        var row = mapper.readTree(wire).at("/data/purchaseHistory/0");
        assertThat(row.path("quantity").asInt()).as(wire).isEqualTo(3);
        if (visible) {
            assertThat(row.path("unitPrice").decimalValue()).isEqualByComparingTo("718.23");
            assertThat(row.path("amount").decimalValue()).isEqualByComparingTo("2154.69");
        } else {
            assertThat(row.path("unitPrice").asText()).isEqualTo("按权限不显示");
            assertThat(row.path("amount").asText()).isEqualTo("按权限不显示");
            assertThat(wire).doesNotContain("718.23", "2154.69");
        }
    }

    @Test
    void purchaseHistoryCannotDistinguishAnotherFactoryCustomerFromMissing() throws Exception {
        jdbc.update("UPDATE customers SET factory_id='OTHER' WHERE id='C1'");
        assertThat(customers.findByIdAndFactoryId("C1", "OTHER")).isPresent();
        var foreign = mapper.readTree(history(finance, "C1"));
        assertThat(foreign.path("status").asText()).as(foreign.toString()).isEqualTo("NEED_MORE_INFO");
        assertThat(foreign).isEqualTo(mapper.readTree(history(finance, "MISSING")));
    }

    private String history(AuthenticatedActor actor, String customerId) throws Exception {
        var tool = new CustomerPurchaseHistoryTool();
        CustomerService service = customerService;
        if (actor == null) {
            // The directory requires an actor. Supply PG rows before leaving the trusted scope,
            // then exercise the tool with no actor and no resolvable price identity.
            service = mock(CustomerService.class);
            try (var ignored = AuthenticatedActor.trustedAsyncScope(sales)) {
                var catalog = customerService.searchCustomersInActorScope(FACTORY, null);
                var rows = customerService.getCustomerPurchaseHistory(FACTORY, customerId);
                when(service.searchCustomersInActorScope(FACTORY, null)).thenReturn(catalog);
                when(service.getCustomerPurchaseHistory(FACTORY, customerId)).thenReturn(rows);
            }
        }
        ReflectionTestUtils.setField(tool, "customerService", service);
        ReflectionTestUtils.setField(tool, "entityResolver", new FactoryEntityResolver(directory, null));
        return execute(tool, actor, Map.of("customerId", customerId));
    }

    private String execute(AbstractBusinessTool tool, AuthenticatedActor actor, Map<String, Object> params) throws Exception {
        // Isolate the missing price identity from the independent row-scope rejection.
        ReflectionTestUtils.setField(tool, "businessRowScope", actor == null ? CustomerScopeTestFixture.unrestricted() : rowScope);
        ReflectionTestUtils.setField(tool, "priceView", advice);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        var call = ToolCall.builder().id(tool.getToolName()).function(ToolCall.FunctionCall.builder()
                .name(tool.getToolName()).arguments(mapper.writeValueAsString(params)).build()).build();
        if (actor == null) return tool.execute(call, Map.of("factoryId", FACTORY, "userId", Long.MAX_VALUE));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            return tool.execute(call, Map.of("factoryId", FACTORY, "userId", actor.id(), "userRole", actor.role()));
        }
    }

    @Test
    void customerPutWithoutAmountViewChangingTheLimitIsRefusedAndTheRowIsUnchangedInTheDatabase() throws Exception {
        assertThat(amountAccess.forActor(FACTORY, sales).wholeFactory()).as("fixture: sales has no amount view").isFalse();
        Map<String, Object> before = customerRow();
        MockHttpServletResponse denied = send(put("/api/mobile/" + FACTORY + "/customers/C1")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改名客户\",\"phone\":\"13911112222\",\"creditLimit\":12345}"), sales);
        assertDenied(denied);
        assertThat(customerRow()).isEqualTo(before);

        // negative control: same request without the limit, and with the stored limit echoed back, both save
        ok(send(put("/api/mobile/" + FACTORY + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改名客户\",\"creditLimit\":200.0,\"creditStatus\":\"WARNING\"}"), sales));
        Map<String, Object> after = customerRow();
        assertThat(after.get("name")).isEqualTo("改名客户");
        assertThat((BigDecimal) after.get("credit_limit")).isEqualByComparingTo("200");
        assertThat(after.get("credit_status")).isEqualTo("WARNING");

        // Positive control: finance can still write the limit and status.
        ok(send(put("/api/mobile/" + FACTORY + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":12345,\"creditStatus\":\"SUSPENDED\"}"), finance));
        after = customerRow();
        assertThat((BigDecimal) after.get("credit_limit")).isEqualByComparingTo("12345");
        assertThat(after.get("credit_status")).isEqualTo("SUSPENDED");
        assertThat((BigDecimal) after.get("current_balance")).isEqualByComparingTo("42");
    }

    @Test
    void directBalanceIsRefusedEvenForFinanceAndLeavesNoDatabaseChange() throws Exception {
        assertThat(permissions.hasPermission(users.findById(finance.id()).orElseThrow(), "finance:read_write"))
                .as("fixture: factory finance write permission").isTrue();
        assertThat(amountAccess.forActor(FACTORY, finance).wholeFactory()).isTrue();
        var before = customerRow();
        int ledgerBefore = ledgerCount();
        for (var actor : List.of(finance, sales)) {
            var response = send(put("/api/mobile/" + FACTORY + "/customers/C1/balance")
                    .param("balance", "-300"), actor);
            assertThat(customerRow()).as("customer row after direct PUT").isEqualTo(before);
            assertThat(ledgerCount()).isEqualTo(ledgerBefore);
            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                    .contains("CUSTOMER_BALANCE_DIRECT_WRITE_DISABLED", "POST /finance/adjustment");
        }
    }

    @Test
    void customerCreditLimitEndpointAndCreateAreRefusedWithoutAmountView() throws Exception {
        Map<String, Object> before = customerRow();
        assertDenied(send(put("/api/mobile/" + FACTORY + "/customers/C1/credit-limit").param("creditLimit", "1"), sales));
        assertThat(customerRow()).isEqualTo(before);
        int count = jdbc.queryForObject("SELECT count(*) FROM customers", Integer.class);
        assertDenied(send(post("/api/mobile/" + FACTORY + "/customers").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"新客户\",\"contactPerson\":\"王\",\"phone\":\"13900002222\",\"creditLimit\":5000}"),
                sales));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM customers", Integer.class)).isEqualTo(count);
    }

    @Test
    void excelBalanceRejectionLeavesAllRowsAndColumnsUnwritten() throws Exception {
        var before = customerRow();
        int ledgerBefore = ledgerCount();
        var response = send(multipart("/api/mobile/" + FACTORY + "/customers/import")
                .file(customerWorkbook(true)), finance);
        assertThat(importedCustomers()).as("no row or other field from the rejected workbook was persisted").isEmpty();
        assertThat(customerRow()).isEqualTo(before);
        assertThat(ledgerCount()).isEqualTo(ledgerBefore);
        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8))
                .contains("第3行", "当前余额", "POST /finance/adjustment");

        ok(send(multipart("/api/mobile/" + FACTORY + "/customers/import")
                .file(customerWorkbook(false)), finance));
        assertThat(importedCustomers()).hasSize(3).allSatisfy(row ->
                assertThat((BigDecimal) row.get("current_balance")).isEqualByComparingTo("0"));
        assertThat(importedCustomers().get(1)).containsEntry("phone", "13800000402");
        assertThat(customerRow()).isEqualTo(before);
        assertThat(ledgerCount()).isEqualTo(ledgerBefore);
    }

    private static MockMultipartFile customerWorkbook(boolean withBalance) throws Exception {
        try (var workbook = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet();
            var head = sheet.createRow(0);
            head.createCell(0).setCellValue("客户编码");
            head.createCell(1).setCellValue("客户名称");
            head.createCell(5).setCellValue("联系电话");
            head.createCell(10).setCellValue("当前余额");
            for (int i = 1; i <= 3; i++) {
                var row = sheet.createRow(i);
                row.createCell(0).setCellValue("IMPORT-B580-" + i);
                row.createCell(1).setCellValue("导入客户" + i);
                row.createCell(5).setCellValue("1380000040" + i);
            }
            if (withBalance) {
                sheet.getRow(2).createCell(10).setCellValue(50);
            }
            workbook.write(bytes);
            return new MockMultipartFile("file", "customers.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes.toByteArray());
        }
    }

    private List<Map<String, Object>> importedCustomers() {
        return jdbc.queryForList("SELECT * FROM customers WHERE factory_id=? AND id <> 'C1' ORDER BY customer_code", FACTORY);
    }

    private int ledgerCount() {
        return jdbc.queryForObject("SELECT count(*) FROM ar_ap_transactions WHERE factory_id=?", Integer.class, FACTORY);
    }

    @Test
    void supplierPutWithoutAmountViewChangingTheLimitIsRefusedWholeAndUnchangedValuesSave() throws Exception {
        Map<String, Object> before = supplierRow();
        assertDenied(send(put("/api/mobile/" + FACTORY + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改名供应商\",\"creditLimit\":12345}"), procurement));
        assertThat(supplierRow()).isEqualTo(before);

        ok(send(put("/api/mobile/" + FACTORY + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"改名供应商\",\"creditLimit\":500}"), procurement));
        ok(send(put("/api/mobile/" + FACTORY + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"13700001111\"}"), procurement));
        Map<String, Object> after = supplierRow();
        assertThat(after.get("name")).isEqualTo("改名供应商");
        assertThat(after.get("phone")).isEqualTo("13700001111");
        assertThat((BigDecimal) after.get("credit_limit")).isEqualByComparingTo("500");

        ok(send(put("/api/mobile/" + FACTORY + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":8888}"), finance));
        assertThat((BigDecimal) supplierRow().get("credit_limit")).isEqualByComparingTo("8888");
    }

    @Test
    void oldAppZeroEchoWithoutAmountViewSavesAndKeepsStoredLimitsWhileFinanceCanWriteZero() throws Exception {
        // P2-3: an App installed before the OTA sends the hidden credit limit back as 0 on every profile save
        jdbc.update("UPDATE customers SET credit_limit = 5000 WHERE id='C1' AND factory_id=?", FACTORY);
        jdbc.update("UPDATE suppliers SET credit_limit = 5000 WHERE id='S1' AND factory_id=?", FACTORY);

        ok(send(put("/api/mobile/" + FACTORY + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"老App客户\",\"phone\":\"13911113333\",\"creditLimit\":0}"), sales));
        Map<String, Object> customer = customerRow();
        assertThat(customer.get("name")).isEqualTo("老App客户");
        assertThat(customer.get("phone")).isEqualTo("13911113333");
        assertThat((BigDecimal) customer.get("credit_limit")).as("customer limit after old-App save")
                .isEqualByComparingTo("5000");

        ok(send(put("/api/mobile/" + FACTORY + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"老App供应商\",\"phone\":\"13700003333\",\"creditLimit\":0}"), procurement));
        Map<String, Object> supplier = supplierRow();
        assertThat(supplier.get("name")).isEqualTo("老App供应商");
        assertThat(supplier.get("phone")).isEqualTo("13700003333");
        assertThat((BigDecimal) supplier.get("credit_limit")).as("supplier limit after old-App save")
                .isEqualByComparingTo("5000");

        // a row without a limit (null) stays null
        jdbc.update("UPDATE suppliers SET credit_limit = NULL WHERE id='S1' AND factory_id=?", FACTORY);
        ok(send(put("/api/mobile/" + FACTORY + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"13700004444\",\"creditLimit\":0}"), procurement));
        assertThat(supplierRow().get("phone")).isEqualTo("13700004444");
        assertThat(supplierRow().get("credit_limit")).isNull();
        jdbc.update("UPDATE suppliers SET credit_limit = 5000 WHERE id='S1' AND factory_id=?", FACTORY);

        // a real new value is still refused and stores nothing
        Map<String, Object> customerBefore = customerRow();
        assertDenied(send(put("/api/mobile/" + FACTORY + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"不该存\",\"creditLimit\":6000}"), sales));
        assertThat(customerRow()).isEqualTo(customerBefore);
        Map<String, Object> supplierBefore = supplierRow();
        assertDenied(send(put("/api/mobile/" + FACTORY + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"不该存\",\"creditLimit\":6000}"), procurement));
        assertThat(supplierRow()).isEqualTo(supplierBefore);

        // the amount view writes 0 as 0
        ok(send(put("/api/mobile/" + FACTORY + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":0}"), finance));
        ok(send(put("/api/mobile/" + FACTORY + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":0}"), finance));
        assertThat((BigDecimal) customerRow().get("credit_limit")).isEqualByComparingTo("0");
        assertThat((BigDecimal) supplierRow().get("credit_limit")).isEqualByComparingTo("0");
    }

    @Test
    void ledgerPostingsStillMoveTheBalanceWhileTheNoViewAccountIsTheRequestActor() throws Exception {
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, sales);
        request.setAttribute("userId", sales.id());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            assertThat(ArApAmountAccess.counterpartyOrDenied(amountAccess, FACTORY).wholeFactory())
                    .as("fixture: the bound actor cannot see or write amounts").isFalse();
            ledger.recordReceivable(FACTORY, "C1", null, new BigDecimal("150.00"), LocalDate.now().plusDays(30),
                    finance.id(), "B577 出库挂账回归");
            assertThat((BigDecimal) customerRow().get("current_balance")).isEqualByComparingTo("192");
            ledger.recordArPayment(FACTORY, "C1", null, new BigDecimal("100.00"), PaymentMethod.BANK_TRANSFER,
                    "B577-PAY-1", finance.id(), "B577 收款回归");
            assertThat((BigDecimal) customerRow().get("current_balance")).isEqualByComparingTo("92");
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_transactions WHERE counterparty_id='C1'",
                Integer.class)).isEqualTo(2);
    }

    // ------------------------------------------------------------------ helpers

    private void assertDenied(MockHttpServletResponse response) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(403);
        JsonNode node = mapper.readTree(body);
        assertThat(node.path("success").asBoolean(true)).as(body).isFalse();
        assertThat(node.path("message").asText()).as(body)
                .contains(PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION)
                .contains(PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION);
        assertThat(body).contains(CounterpartyAmountWriteGate.ERROR_CODE);
    }

    private void ok(MockHttpServletResponse response) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        assertThat(mapper.readTree(body).path("success").asBoolean()).as(body).isTrue();
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, AuthenticatedActor actor)
            throws Exception {
        MockHttpServletResponse response = http.perform(request.requestAttr("userId", actor.id())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
        System.out.println("AMOUNT-WRITE-PG|" + actor.role() + "|" + response.getStatus() + "|"
                + response.getContentAsString(StandardCharsets.UTF_8));
        return response;
    }

    private Map<String, Object> customerRow() {
        return jdbc.queryForMap("SELECT name, phone, credit_limit, current_balance, credit_status, version "
                + "FROM customers WHERE id='C1' AND factory_id=?", FACTORY);
    }

    private Map<String, Object> supplierRow() {
        return jdbc.queryForMap("SELECT name, phone, credit_limit, current_balance, bank_account, version "
                + "FROM suppliers WHERE id='S1' AND factory_id=?", FACTORY);
    }

    private void seedCustomer() {
        var c = new Customer();
        c.setId("C1");
        c.setFactoryId(FACTORY);
        c.setCustomerCode("CUS-B577");
        c.setCode("CUS-B577");
        c.setName("客户甲");
        c.setPhone("13800001111");
        c.setCreatedBy(sales.id());
        c.setCreditLimit(new BigDecimal("200"));
        c.setCurrentBalance(new BigDecimal("42"));
        c.setCreditStatus(CreditStatus.WARNING);
        c.setIsActive(true);
        customers.saveAndFlush(c);
    }

    private void seedSupplier() {
        var s = new Supplier();
        s.setId("S1");
        s.setFactoryId(FACTORY);
        s.setSupplierCode("SUP-B577");
        s.setCode("SUP-B577");
        s.setName("供应商乙");
        s.setContactPerson("钱");
        s.setPhone("13700000000");
        s.setAddress("杭州市余杭区二号");
        s.setCreditLimit(new BigDecimal("500"));
        s.setCurrentBalance(new BigDecimal("77"));
        s.setBankAccount("6222000011112222");
        s.setCreatedBy(procurement.id());
        s.setIsActive(true);
        suppliers.saveAndFlush(s);
    }

    private AuthenticatedActor user(String role) {
        User user = new User();
        user.setUsername(role + "-b577");
        user.setPasswordHash("test-only");
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, users.save(user).getId(), FACTORY, role);
    }
}
