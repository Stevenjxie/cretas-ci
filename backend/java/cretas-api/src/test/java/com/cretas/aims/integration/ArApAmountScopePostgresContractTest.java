package com.cretas.aims.integration;

import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceSensitiveContext;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.finance.FinanceStatsTool;
import com.cretas.aims.ai.tool.impl.report.ReportFinanceTool;
import com.cretas.aims.ai.tool.impl.report.ReportPaymentStatusTool;
import com.cretas.aims.ai.tool.impl.sales.PaymentStatusTool;
import com.cretas.aims.ai.tool.impl.workdesk.AccountsReceivableAgingTool;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.controller.ReportController;
import com.cretas.aims.controller.finance.ArApController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.calibration.ToolCallCache;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.ArApApprovalStatus;
import com.cretas.aims.entity.enums.ArApTransactionType;
import com.cretas.aims.entity.enums.CounterpartyType;
import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.mcp.MCPServerAdapter;
import com.cretas.aims.repository.*;
import com.cretas.aims.repository.calibration.ToolCallCacheRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.finance.ArApTransactionRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.execution.BusinessTypeGate;
import com.cretas.aims.service.execution.IntentExecutionOrchestrator;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.impl.ToolCallRedundancyServiceImpl;
import com.cretas.aims.service.execution.IntentTurnSharedSteps;
import com.cretas.aims.service.execution.SseStreamingService;
import com.cretas.aims.service.execution.StreamTurnCollector;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.execution.ToolReadPriceGuard;
import com.cretas.aims.service.execution.WorkdeskOutputSummarizer;
import com.cretas.aims.service.finance.FinanceRowScopeQuery;
import com.cretas.aims.service.finance.FinancePaymentReferenceLock;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.service.impl.ReportServiceImpl;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.report.ArApReportProjection;
import com.cretas.aims.service.report.impl.ProductionReportServiceImpl;
import com.cretas.aims.service.report.impl.ReportExportServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.cretas.aims.controller.SmartBIDashboardController;
import com.cretas.aims.config.AsyncConfig;
import com.cretas.aims.entity.smartbi.SmartBiFinanceData;
import com.cretas.aims.repository.smartbi.SmartBiFinanceDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.service.smartbi.impl.FinanceAnalysisServiceImpl;
import com.cretas.aims.service.smartbi.impl.MetricCalculatorServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.WorkbookFactory;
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
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

/** Real ledger, permission configuration, cache, HTTP advice and streamed finalization on isolated PostgreSQL. */
@SpringBootTest(classes = ArApAmountScopePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
                "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.show-sql=false", "spring.datasource.hikari.maximum-pool-size=3",
                "management.endpoint.health.validate-group-membership=false"})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ArApAmountScopePostgresContractTest {
    private static final String SCHEMA = "arap_amount_" + UUID.randomUUID().toString().replace("-", "");
    private static final String FACTORY = "F-ARAP";
    private static final LocalDate TODAY = LocalDate.now();
    private static final String DENIED = "没有查看往来金额的权限";
    private static final Map<String, String> AMOUNTS = Map.of("accountsReceivable", "12302.11",
            "accountsPayable", "5378.30", "customerPrepayments", "43.56");
    private static final Set<String> TABLES = Set.of("users", "role_definitions", "ar_ap_transactions",
            "factory_module_configs", "platform_role_permissions", "tool_call_cache", "tool_call_records");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(UserRepository|RoleDefinitionRepository|ArApTransactionRepository"
            + "|FactoryModuleConfigRepository|PlatformRolePermissionRepository|ToolCallCacheRepository|ToolCallRecordRepository)"))
    @Import({com.cretas.aims.config.PriceSensitiveJacksonConfig.class, PermissionServiceImpl.class, PriceVisibility.class, PriceFieldResponseAdvice.class, ArApAmountAccess.class,
            ArApReportProjection.class, ArApServiceImpl.class, FinanceRowScopeQuery.class,
            FinancePaymentReferenceLock.class,
            BusinessRowScope.class, DataScopeResolver.class, ToolCallRedundancyServiceImpl.class,
            ToolRbacGuard.class, ToolRbacEnforcer.class, PermissionInterceptor.class, AsyncConfig.class})
    static class Runtime {
        @Bean HibernatePropertiesCustomizer narrowSchema() {
            return FactoryShortageConfigPostgresContractTest.Runtime.createOnly(TABLES);
        }
        @Bean CustomerRepository customers() { return mock(CustomerRepository.class); }
        @Bean AsyncLedgerReader asyncLedgerReader(ArApService ledger) { return new AsyncLedgerReader(ledger); }
        @Bean SupplierRepository suppliers() { return mock(SupplierRepository.class); }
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

    static class AsyncLedgerReader {
        private final ArApService ledger;

        AsyncLedgerReader(ArApService ledger) { this.ledger = ledger; }

        @org.springframework.scheduling.annotation.Async("aiAnalysisExecutor")
        public java.util.concurrent.CompletableFuture<List<Map<String, Object>>> aging(String factoryId) {
            return java.util.concurrent.CompletableFuture.completedFuture(
                    ledger.getAgingAnalysis(factoryId, CounterpartyType.CUSTOMER));
        }
    }

    @Autowired AsyncLedgerReader asyncLedgerReader;

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> pgUrl()
                + "?currentSchema=" + SCHEMA + "&stringtype=unspecified");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", ArApAmountScopePostgresContractTest::pgPassword);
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

    @Autowired private FinanceRowScopeQuery financeScope;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private CustomerRepository customers;
    @Autowired private FactoryModuleConfigRepository configs;
    @Autowired private PermissionServiceImpl permissions;
    @Autowired private PermissionInterceptor permissionInterceptor;
    @Autowired private ArApServiceImpl ledger;
    @Autowired private ArApTransactionRepository ledgerRows;
    @Autowired private ArApReportProjection projection;
    @Autowired private ArApAmountAccess amountAccess;
    @Autowired private BusinessRowScope businessRowScope;
    @Autowired private PriceFieldResponseAdvice advice;
    @Autowired private ToolRbacEnforcer toolRbac;
    @Autowired private ToolCallRedundancyServiceImpl redundancy;
    @Autowired private ToolCallCacheRepository cacheRows;
    @Autowired private ObjectMapper mapper;
    private AuthenticatedActor finance;
    private AuthenticatedActor priceHidden;
    private AuthenticatedActor noLedger;
    private AuthenticatedActor platform;
    private FactoryModuleConfig grants;
    private MockMvc http;
    private ReportService reports;
    private ResultFormatterServiceImpl formatter;
    private ToolDispatchService dispatch;
    private ToolRegistry registry;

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
        jdbc.execute("DELETE FROM factory_role_data_scopes");
        for (String table : List.of("tool_call_cache", "tool_call_records", "ar_ap_transactions", "users", "factory_module_configs")) {
            jdbc.execute("DELETE FROM " + table);
        }
        finance = user("finance_manager");
        priceHidden = user("viewer");
        noLedger = user("procurement_manager");
        platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, priceHidden.id(), null, "platform_admin");
        grants = configs.save(FactoryModuleConfig.builder().factoryId(FACTORY).moduleCode("finance").build());
        setFinanceLevel("rw");
        addLedger(FACTORY, "ar", "CUSTOMER", "AR_INVOICE", "12345.67");
        addLedger(FACTORY, "ap", "SUPPLIER", "AP_INVOICE", "5433.19");
        addLedger(FACTORY, "ar-advance", "CUSTOMER", "AR_PAYMENT", "43.56");
        addLedger(FACTORY, "ap-advance", "SUPPLIER", "AP_PAYMENT", "54.89");
        addLedger("OTHER", "other-tenant", "CUSTOMER", "AR_INVOICE", "998877.66");

        ShipmentRecordRepository shipments = mock(ShipmentRecordRepository.class);
        when(shipments.calculateTotalRevenue(anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn(new BigDecimal("710.15"));
        ProductionReportServiceImpl production = new ProductionReportServiceImpl(
                mock(ProductionPlanRepository.class), mock(MaterialBatchRepository.class), users,
                mock(EquipmentRepository.class), mock(SupplierRepository.class), mock(CustomerRepository.class),
                null, null, mock(ProductionBatchRepository.class), mock(QualityInspectionRepository.class),
                shipments, mock(TimeClockRecordRepository.class), mock(ReworkRecordRepository.class),
                mock(SalesOrderRepository.class), mock(ProductionLineRepository.class), mock(FactorySettingsRepository.class));
        ReflectionTestUtils.setField(production, "arApReportProjection", projection);
        ReportExportServiceImpl exports = new ReportExportServiceImpl(production, null, null, null, null, null, null);
        reports = new ReportServiceImpl(null, exports, production, null, null);
        var mobile = mock(com.cretas.aims.service.MobileService.class);
        var writer = new com.cretas.aims.dto.user.UserDTO();
        writer.setId(priceHidden.id());
        when(mobile.getUserFromToken("fixture")).thenReturn(writer);
        var financeReader = new com.cretas.aims.dto.user.UserDTO();
        financeReader.setId(finance.id());
        when(mobile.getUserFromToken("sales-fixture")).thenReturn(financeReader);
        var arApController = new ArApController(ledger, mapper, mobile, null, null);
        ReflectionTestUtils.setField(arApController, "amountAccess", amountAccess);
        ReflectionTestUtils.setField(arApController, "financeRowScopeQuery", financeScope);
        var creditFixture = creditCustomers().findByIdAndFactoryId("CREDIT", FACTORY);
        when(customers.findByIdAndFactoryId("CREDIT", FACTORY)).thenReturn(creditFixture);
        var creditService = new com.cretas.aims.service.crm.impl.CustomerCreditCheckServiceImpl(customers);
        var priceMask = new PriceMaskResolver(mobile, users, permissions);
        http = standaloneSetup(new ReportController(reports, priceMask, null, null, null), arApController,
                new com.cretas.aims.controller.CustomerCreditController(creditService, amountAccess))
                .setControllerAdvice(advice, new com.cretas.aims.exception.GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(permissionInterceptor)
                .build();
        formatter = new ResultFormatterServiceImpl();
        ReflectionTestUtils.setField(formatter, "priceView", advice);
        registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        dispatch = new ToolDispatchService(registry, mapper, mock(DashScopeClient.class), redundancy,
                mock(SelfCorrectionService.class), mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), null);
        org.springframework.test.util.ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", toolRbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "viewer,r,false,false", "finance_manager,rw,false,true",
            "cashier,rw,false,true", "cashier,r,false,true", "cashier,r,true,false"
    })
    void ledgerExits(String role, String level, boolean revoke, boolean visible) throws Exception {
        var actor = switch (role) {
            case "viewer" -> priceHidden;
            case "finance_manager" -> finance;
            default -> user(role);
        };
        var overrides = new java.util.HashMap<>(grants.getRoleModuleOverride());
        overrides.put(role, Map.of("finance", level, "sales", "r", "analytics", "r"));
        grants.setRoleModuleOverride(overrides);
        grants = configs.save(grants);
        permissions.invalidateCache();
        jdbc.update("UPDATE ar_ap_transactions SET due_date=?, outstanding_amount=amount WHERE id='ar'", TODAY.minusDays(5));
        var original = ReflectionTestUtils.getField(permissions, "thresholdResolver");
        try {
            if (revoke) {
                var thresholds = mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
                when(thresholds.getString(FACTORY,
                        com.cretas.aims.service.canvas.ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null))
                        .thenReturn("");
                ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
            }
            org.junit.jupiter.api.Assertions.assertAll(
                    () -> checkMoney(getData(actor, "finance/overview"), "totalReceivable", "12302.11", visible),
                    () -> checkMoney(getData(actor, "finance/aging?counterpartyType=CUSTOMER").path(0),
                            "total", "12345.67", visible),
                    () -> checkMoney(getData(actor, "finance/statement?counterpartyType=CUSTOMER&counterpartyId=ar"
                            + "&startDate=" + TODAY + "&endDate=" + TODAY), "closingBalance", "12345.67", visible),
                    () -> checkMoney(getData(actor, "finance/transactions?counterpartyType=CUSTOMER&counterpartyId=ar"),
                            "amount", "12345.67", visible),
                    () -> checkMoney(getData(actor, "customers/CREDIT/credit-status"), "used", "9823.57", visible),
                    () -> assertFinanceEndpoint(getData(actor, "reports/finance"), visible),
                    () -> checkAgingTool(actor, visible),
                    () -> checkDashboard(actor, visible),
                    () -> checkPythonGrant(actor, visible),
                    () -> checkCollector(actor, visible),
                    () -> checkHistory(actor, visible));
        } finally {
            ReflectionTestUtils.setField(permissions, "thresholdResolver", original);
        }
    }

    @Test
    void hiddenAgingKeepsOwnerScopeAndNeverTurnsAnEmptyScopeIntoFactoryAccess() throws Exception {
        jdbc.update("INSERT INTO factory_role_data_scopes VALUES (?, 'viewer', 'SELF')", FACTORY);
        jdbc.update("UPDATE ar_ap_transactions SET operated_by=?, due_date=?, outstanding_amount=amount WHERE id='ar'",
                finance.id(), TODAY.minusDays(5));
        var path = "finance/aging?counterpartyType=CUSTOMER";
        assertThat(getData(priceHidden, path).isEmpty()).isTrue();
        addLedger(FACTORY, "own", "CUSTOMER", "AR_INVOICE", "9777.99");
        jdbc.update("UPDATE ar_ap_transactions SET operated_by=?, due_date=?, outstanding_amount=amount WHERE id='own'",
                priceHidden.id(), TODAY.minusDays(3));
        var rows = getData(priceHidden, path);
        assertThat(rows.size()).isOne();
        assertThat(rows.at("/0/counterpartyId").asText()).isEqualTo("own");
        checkMoney(rows.path(0), "total", "9777.99", false);
        assertThat(rows.toString()).doesNotContain("9777.99", "12345.67");
    }

    private void checkCollector(AuthenticatedActor actor, boolean visible) throws Exception {
        var margin = mock(com.cretas.aims.service.reports.OperatingReportGrossMarginQuery.class);
        when(margin.fetch(FACTORY, TODAY, TODAY)).thenReturn(Map.of("rank", List.of()));
        var income = mock(com.cretas.aims.service.finance.IncomeStatementService.class);
        var batches = mock(MaterialBatchRepository.class);
        when(batches.findByFactoryId(FACTORY, org.springframework.data.domain.Pageable.unpaged()))
                .thenReturn(org.springframework.data.domain.Page.empty());
        var collector = new com.cretas.aims.service.reports.OperatingReportCollector(
                mock(com.cretas.aims.client.PythonSmartBIClient.class), margin, ledger, income,
                mock(com.cretas.aims.service.MaterialBatchService.class), batches, mapper);
        ReflectionTestUtils.setField(collector, "arApAmounts", amountAccess);
        var context = mock(com.cretas.aims.service.reports.OperatingReportContext.class,
                org.mockito.Mockito.RETURNS_DEEP_STUBS);
        when(context.factoryId()).thenReturn(FACTORY);
        try (var ignored = ArApAmountAccess.bind(amountAccess.forActor(FACTORY, actor))) {
            var rows = collector.collect(context, "daily", TODAY, TODAY).aging();
            if (visible) assertThat((BigDecimal) rows.get(0).get("total")).isEqualByComparingTo("12345.67");
            else assertThat(rows).isEmpty();
        }
    }

    private void checkPythonGrant(AuthenticatedActor actor, boolean visible) {
        var bridge = new com.cretas.aims.controller.InternalPermissionCheckController(permissions, users);
        ReflectionTestUtils.setField(bridge, "amounts", amountAccess);
        ReflectionTestUtils.setField(bridge, "ledger", ledgerRows);
        var response = bridge.insightPriceView(FACTORY, actor.id(), actor.role(), "AR_AP");
        assertThat(response.getHeaders().getFirst("X-Insight-Price-Spec")).isEqualTo("AR_AP");
        assertThat(response.getBody().getData()).containsEntry("allowed", visible);
        assertThat(response.getBody().getData().containsKey("arLedger")).isEqualTo(visible);
        assertThat(bridge.insightPriceView(FACTORY, actor.id(), "wrong-role", "AR_AP").getBody().getData())
                .containsEntry("allowed", false);
    }

    private void checkAgingTool(AuthenticatedActor actor, boolean visible) throws Exception {
        var tool = new AccountsReceivableAgingTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "arApService", ledger);
        ReflectionTestUtils.setField(tool, "amountAccess", amountAccess);
        ReflectionTestUtils.setField(tool, "businessRowScope", businessRowScope);
        ReflectionTestUtils.setField(tool, "customerRepository", customers);
        var intent = AIIntentConfig.builder().intentCode("ACCOUNTS_RECEIVABLE_AGING").intentName("Aging")
                .intentCategory("REPORT").toolName(tool.getToolName()).build();
        var reply = stream(tool, intent, UUID.randomUUID().toString(), actor, "aging");
        var json = mapper.writeValueAsString(reply);
        if (visible) assertThat(json).contains("12345.67");
        else assertThat(json).doesNotContain("12345.67").contains(DENIED);
    }

    private static void checkMoney(JsonNode data, String key, String expected, boolean visible) {
        JsonNode row = key.equals("amount") ? data.at("/content/0") : data;
        if (visible) {
            assertThat(row.path(key).isNumber()).as("%s: %s", key, data).isTrue();
            assertThat(row.get(key).decimalValue()).isEqualByComparingTo(expected);
            assertThat(data.hasNonNull("arApAmountNotice")).isFalse();
        } else {
            assertThat(row.path(key).isNull()).as("%s: %s", key, data).isTrue();
            assertThat(data.path("arApAmountNotice").asText()).isEqualTo(DENIED);
        }
    }

    @Test
    void jsonAndCustomReportsUsePagePolicyAndPreserveOperatingReceipts() throws Exception {
        // Revenue requires an independent sales grant and an authenticated report request.
        var overrides = new java.util.HashMap<>(grants.getRoleModuleOverride());
        overrides.put("finance_manager", Map.of("finance", "rw", "analytics", "r", "sales", "r"));
        grants.setRoleModuleOverride(overrides);
        grants = configs.save(grants);
        permissions.invalidateCache();
        for (AuthenticatedActor actor : List.of(finance, priceHidden, noLedger, platform)) {
            boolean visible = actor == finance;
            JsonNode report = actor == finance ? salesAuthorizedReport(actor) : getData(actor, "reports/finance");
            assertFinanceEndpoint(report, visible);
            if (actor == platform) {
                // B646 (Steve 12-09): 平台账号跨厂看应收/应付总览、账龄金额遮盖并带提示, 笔数照常。
                // B647: 报表和自定义报表也遮盖。
                JsonNode overview = getData(actor, "finance/overview");
                assertThat(overview.path("receivableCount").isNumber()).as("overview was served: %s", overview).isTrue();
                for (String key : List.of("totalReceivable", "totalPayable", "netPosition", "overdueReceivable",
                        "overduePayable", "customerPrepayments")) {
                    assertThat(overview.path(key).isNull() || overview.path(key).isMissingNode())
                            .as("platform overview %s must be masked, got %s", key, overview.path(key)).isTrue();
                }
                // 非空转: 同一接口工厂财务角色看到几行, 平台账号就得是同样几行 (>0), 只是金额被遮。
                JsonNode financeTypes = getData(finance, "finance/overview").path("transactionsByType");
                assertThat(financeTypes.isArray() && financeTypes.size() > 0)
                        .as("fixture must produce by-type rows for the finance reader: %s", financeTypes).isTrue();
                assertThat(financeTypes.findValues("amount")).as("finance reader sees by-type amounts")
                        .isNotEmpty().allMatch(JsonNode::isNumber);
                assertThat(overview.path("transactionsByType").isArray()).isTrue();
                assertThat(overview.path("transactionsByType").size()).isEqualTo(financeTypes.size());
                for (JsonNode type : overview.path("transactionsByType")) {
                    assertThat(type.path("count").isNumber()).isTrue();
                    assertThat(type.path("amount").isNull() || type.path("amount").isMissingNode())
                            .as("platform by-type amount must be masked, got %s", type).isTrue();
                }
                assertThat(overview.path("arApAmountNotice").asText()).isEqualTo(DENIED);
                // 账龄只统计有未清金额的挂账单: 照 scopedAging 用例给 ar / ap 补到期日和未清金额, 断言完还原,
                // 不影响本用例后面的余额断言。
                var openItems = jdbc.queryForList(
                        "SELECT id, due_date, outstanding_amount FROM ar_ap_transactions WHERE id IN ('ar', 'ap')");
                assertThat(openItems).hasSize(2);
                assertThat(jdbc.update("UPDATE ar_ap_transactions SET due_date=?, outstanding_amount=amount WHERE id IN ('ar', 'ap')",
                        TODAY.minusDays(15))).isEqualTo(2);
                try {
                for (String counterpartyType : List.of("CUSTOMER", "SUPPLIER")) {
                    JsonNode financeAging = getData(finance, "finance/aging?counterpartyType=" + counterpartyType);
                    assertThat(financeAging.isArray() && financeAging.size() > 0)
                            .as("fixture must produce %s aging rows for the finance reader: %s", counterpartyType, financeAging).isTrue();
                    assertThat(financeAging.get(0).path("total").isNumber())
                            .as("finance reader sees the %s aging total: %s", counterpartyType, financeAging).isTrue();
                    JsonNode aging = getData(actor, "finance/aging?counterpartyType=" + counterpartyType);
                    assertThat(aging.isArray()).isTrue();
                    assertThat(aging.size()).as("platform sees the same %s aging rows, amounts masked", counterpartyType)
                            .isEqualTo(financeAging.size()).isGreaterThan(0);
                    for (JsonNode row : aging) {
                        for (String key : List.of("current", "days1_30", "days31_60", "days61_90", "days91_120", "days120plus", "total")) {
                            assertThat(row.path(key).isNull() || row.path(key).isMissingNode())
                                    .as("platform %s aging %s must be masked, got %s", counterpartyType, key, row).isTrue();
                        }
                        assertThat(row.path("arApAmountNotice").asText()).isEqualTo(DENIED);
                    }
                }
                } finally {
                    for (var item : openItems) {
                        jdbc.update("UPDATE ar_ap_transactions SET due_date=?, outstanding_amount=? WHERE id=?",
                                item.get("due_date"), item.get("outstanding_amount"), item.get("id"));
                    }
                }
            } else if (visible) {
                JsonNode overview = getData(actor, "finance/overview");
                assertThat(report.get("accountsReceivable")).isEqualTo(overview.get("totalReceivable"));
                assertThat(report.get("accountsPayable")).isEqualTo(overview.get("totalPayable"));
            } else {
                assertThat(report.path("accountsReceivable").isNull()).isTrue();
                assertThat(report.path("arApAmountNotice").asText()).isEqualTo(DENIED);
                assertThat(PriceSensitiveContext.shouldHide(PriceSensitive.PURCHASE))
                        .as("the denied HTTP response must release its purchase price mask on this worker")
                        .isFalse();
            }
            if (actor == finance) {
                assertThat(report.get("totalRevenue").decimalValue()).isEqualByComparingTo("710.15");
            } else if (actor == priceHidden) {
                assertThat(report.get("totalRevenue").isNull()).isTrue();
            }
            JsonNode response = mapper.readTree(http.perform(post("/api/mobile/{factoryId}/reports/custom", FACTORY)
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).requestAttr("userId", actor.id())
                            .contentType("application/json").content("{\"reportType\":\"finance\"}"))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertBalances(response.path("data").path("data"), visible);
        }
        setFinanceLevel("r");
        JsonNode readOnlyFinance = salesAuthorizedReport(finance);
        assertFinanceEndpoint(readOnlyFinance, false);
        assertThat(readOnlyFinance.get("totalRevenue").isNull()).isTrue();
        // Same account retains report entry via the original price grant but loses the finance page grant.
        grants.setRoleModuleOverride(Map.of("finance_manager", Map.of("finance", "-", "analytics", "r"),
                "viewer", Map.of("finance", "r", "analytics", "r", "sales", "r")));
        grants = configs.save(grants);
        assertFinanceEndpoint(getData(finance, "reports/finance"), false);
    }

    @Test
    void monthlyYearlyAndExcelKeepTheProjection() throws Exception {
        for (AuthenticatedActor actor : List.of(finance, priceHidden, noLedger, platform)) {
            var request = new org.springframework.mock.web.MockHttpServletRequest();
            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
            var previous = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(request));
            var decision = amountAccess.forActor(FACTORY, actor);
            try (var actorScope = AuthenticatedActor.trustedAsyncScope(actor);
                 var readScope = ArApAmountAccess.bind(decision)) {
                boolean visible = actor == finance;
                JsonNode month = mapper.valueToTree(reports.getMonthlyReport(FACTORY, TODAY.getYear(), TODAY.getMonthValue()));
                assertBalances(month.path("finance"), visible);
                JsonNode year = mapper.valueToTree(reports.getYearlyReport(FACTORY, TODAY.getYear()));
                assertBalances(year.path("yearFinance"), visible);
                year.path("monthlyTrend").forEach(period -> assertBalances(period.path("finance"), visible));
                String workbook = workbookText(reports.exportReportToExcel(FACTORY, "finance", Map.of()));
                if (visible) {
                    AMOUNTS.forEach((key, amount) -> assertThat(workbook).contains(key, amount));
                } else {
                    assertThat(workbook).contains(DENIED);
                    AMOUNTS.forEach((key, amount) -> assertThat(workbook).doesNotContain(key, amount));
                }
            } finally {
                org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(previous);
            }
        }
    }

    @Test
    void fourToolsAndStreamStayScopedInBothOrdersAndSkipOldCacheRows() throws Exception {
        for (AbstractBusinessTool tool : List.of(new ReportFinanceTool(), new FinanceStatsTool(),
                new ReportPaymentStatusTool(), new PaymentStatusTool())) {
            ReflectionTestUtils.setField(tool, "objectMapper", mapper);
            ReflectionTestUtils.setField(tool, "reportService", reports);
            AIIntentConfig intent = AIIntentConfig.builder().intentCode(tool.getToolName().toUpperCase(Locale.ROOT))
                    .intentName(tool.getToolName()).intentCategory("REPORT").toolName(tool.getToolName()).build();
            String session = UUID.randomUUID().toString();
            IntentExecuteResponse positive = ask(tool, intent, session, finance);
            assertBalances(financeData(positive), true);
            assertBalances(financeData(ask(tool, intent, session, priceHidden)), false);
            seedOldCache(session, tool.getToolName(), finance);
            IntentExecuteResponse denied = ask(tool, intent, session, noLedger);
            assertBalances(financeData(denied), false);
            assertThat(denied.getFormattedText()).contains(DENIED);
            assertThat(denied.getMessage()).contains(DENIED);
            setFinanceLevel("-");
            assertBalances(financeData(ask(tool, intent, session, finance)), false);
            setFinanceLevel("rw");
            assertBalances(financeData(ask(tool, intent, session, finance)), true);
            if (tool instanceof ReportFinanceTool) {
                assertBalances(financeData(stream(tool, intent, session, finance)), true);
                assertBalances(financeData(stream(tool, intent, session, priceHidden)), false);
                IntentExecuteResponse streamed = stream(tool, intent, session, noLedger);
                assertBalances(financeData(streamed), false);
                assertThat(streamed.getFormattedText()).contains(DENIED);
            }
        }
    }

    @Test
    void aScopedLedgerUsesTheSameOwnersOnTheRequestAndSseThreads() throws Exception {
        jdbc.update("INSERT INTO factory_role_data_scopes VALUES (?, 'finance_manager', 'SELF')", FACTORY);
        jdbc.update("UPDATE ar_ap_transactions SET operated_by=? WHERE factory_id=?", finance.id(), FACTORY);
        addLedger(FACTORY, "other-owner", "CUSTOMER", "AR_INVOICE", "1777.99");
        jdbc.update("UPDATE ar_ap_transactions SET operated_by=? WHERE id='other-owner'", priceHidden.id());
        assertBalances(getData(finance, "reports/finance"), true);
        assertThat(getData(finance, "finance/overview").path("totalReceivable").decimalValue()).isEqualByComparingTo("12302.11");
        var tool = new ReportFinanceTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "reportService", reports);
        var intent = AIIntentConfig.builder().intentCode("REPORT_FINANCE").intentName("Report")
                .intentCategory("REPORT").toolName(tool.getToolName()).build();
        assertBalances(financeData(stream(tool, intent, UUID.randomUUID().toString(), finance)), true);
        assertFinanceEndpoint(getData(platform, "reports/finance"), false);
    }

    @Test
    void noticesUseTheBoundLanguage() throws Exception {
        for (var language : Map.of("zh-CN", DENIED,
                "en-US", "You do not have permission to view receivable, payable, or advance balances.",
                "it-IT", "Non hai il permesso di visualizzare gli importi di crediti, debiti o anticipi.").entrySet()) {
            try (var scope = RequestLocaleContext.bind(language.getKey())) {
                assertThat(getData(noLedger, "reports/finance").path(ArApReportProjection.NOTICE).asText())
                        .isEqualTo(language.getValue());
            }
        }
    }

    @Test
    void salesCreditGrantDoesNotUnlockLedgerAmountsInAnAllowedReport() throws Exception {
        var sales = user("sales_manager");
        var moduleOverrides = new java.util.HashMap<>(grants.getRoleModuleOverride());
        moduleOverrides.put("sales_manager", Map.of("analytics", "r", "finance", "-", "sales", "rw"));
        grants.setRoleModuleOverride(moduleOverrides);
        configs.save(grants);
        permissions.invalidateCache();
        assertThat(getData(sales, "customers/CREDIT/credit-status").path("used").isNumber()).isTrue();
        assertFinanceEndpoint(getData(sales, "reports/finance"), false);
    }

    @Test
    void creditPrecheckReturnsOnlyTheDecisionForSales() throws Exception {
        var sales = user("sales_manager");
        var request = get("/api/mobile/{factoryId}/customers/CREDIT/credit-status", FACTORY)
                .param("requestedAmount", "10000").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, sales)
                .requestAttr("userId", sales.id());
        JsonNode result = mapper.readTree(http.perform(request).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        assertThat(result.path("exceeds").asBoolean()).isTrue();
        assertThat(result.path("used").isNumber()).isFalse();
        assertThat(result.path("available").isNumber()).isFalse();
        assertThat(result.path("suggestedAction").isTextual()).isFalse();
    }

    @Test
    void rejectedPaymentReturnsBusinessErrorWithoutDisclosingTheBalance() throws Exception {
        grants.setRoleModuleOverride(Map.of("viewer", Map.of("finance", "rw")));
        configs.save(grants);
        long before = ledgerRows.count();
        var reply = http.perform(post("/api/mobile/{factoryId}/finance/receivable/payment", FACTORY)
                        .header("Authorization", "Bearer fixture")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, priceHidden).requestAttr("userId", priceHidden.id())
                        .contentType("application/json").content("{\"counterpartyId\":\"CREDIT\",\"amount\":10000}"))
                .andExpect(status().isConflict()).andReturn().getResponse();
        assertThat(reply.getContentAsString(StandardCharsets.UTF_8))
                .contains("超过应收余额").doesNotContain("9823.57", "9,823.57");
        assertThat(ledgerRows.count()).isEqualTo(before);
    }

    @Test
    void agingAndOverdueRunAgainstOnlyCapturedSseOwnersAndRankingRequiresFactoryScope() throws Exception {
        jdbc.update("INSERT INTO factory_role_data_scopes VALUES (?, 'finance_manager', 'SELF')", FACTORY);
        jdbc.update("UPDATE ar_ap_transactions SET operated_by=?, due_date=?, outstanding_amount=amount WHERE id='ar'",
                finance.id(), TODAY.minusDays(15));
        addLedger(FACTORY, "other-owner", "CUSTOMER", "AR_INVOICE", "9777.99");
        jdbc.update("UPDATE ar_ap_transactions SET operated_by=?, due_date=?, outstanding_amount=amount WHERE id='other-owner'",
                priceHidden.id(), TODAY.minusDays(16));
        var tool = new AccountsReceivableAgingTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "arApService", ledger);
        ReflectionTestUtils.setField(tool, "amountAccess", amountAccess);
        ReflectionTestUtils.setField(tool, "businessRowScope", businessRowScope);
        var visibleCustomers = creditCustomers();
        var ownCustomer = new com.cretas.aims.entity.Customer();
        // Repository rows always carry their tenant; BusinessRowScope.isCustomerVisible checks it (9bf9f9d8ef).
        ownCustomer.setId("ar"); ownCustomer.setFactoryId(FACTORY); ownCustomer.setCreatedBy(finance.id());
        when(visibleCustomers.findByIdAndFactoryId("ar", FACTORY)).thenReturn(Optional.of(ownCustomer));
        // The other row's customer exists in this factory but belongs to another creator, so only the
        // captured SELF owner list (not a missing customer) can keep 9777.99 out of aging/overdue.
        var otherOwnerCustomer = new com.cretas.aims.entity.Customer();
        otherOwnerCustomer.setId("other-owner"); otherOwnerCustomer.setFactoryId(FACTORY);
        otherOwnerCustomer.setCreatedBy(priceHidden.id());
        when(visibleCustomers.findByIdAndFactoryId("other-owner", FACTORY)).thenReturn(Optional.of(otherOwnerCustomer));
        ReflectionTestUtils.setField(tool, "customerRepository", visibleCustomers);
        var intent = AIIntentConfig.builder().intentCode("ACCOUNTS_RECEIVABLE_AGING").intentName("Aging")
                .intentCategory("REPORT").toolName(tool.getToolName()).build();
        for (String view : List.of("aging", "overdue")) {
            var response = stream(tool, intent, UUID.randomUUID().toString(), finance, view);
            assertThat(response.getStatus()).as(response.getMessage()).isIn("SUCCESS", "COMPLETED");
            var json = mapper.writeValueAsString(response);
            assertThat(json).doesNotContain("9777.99", "other-owner");
            if ("aging".equals(view)) {
                assertThat(json).contains("12345.67");
            } else {
                var data = mapper.valueToTree(response.getResultData()).path("data");
                assertThat(data.path("overdueDocumentCount").asInt()).isEqualTo(1);
                assertThat(data.path("collectFirst").path(0).path("transactionNumber").asText()).isEqualTo("ar");
            }
        }
        var restricted = stream(tool, intent, UUID.randomUUID().toString(), finance, "owed");
        assertThat(mapper.writeValueAsString(restricted)).contains("scopeRestricted").doesNotContain("9777.99");
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, finance);
        var attrs = new org.springframework.web.context.request.ServletRequestAttributes(request);
        var sse = new SseStreamingService(null, null, null, null, mapper, registry, dispatch, null, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(sse, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ReflectionTestUtils.setField(sse, "arApAmountAccess", amountAccess);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(attrs);
        java.util.concurrent.CompletableFuture<List<Map<String, Object>>> future;
        java.util.concurrent.Future<List<Map<String, Object>>> parallelRead;
        try {
            future = asyncLedgerReader.aging(FACTORY);
            parallelRead = sse.getSseExecutor().submit(() -> ledger.getAgingAnalysis(FACTORY, CounterpartyType.CUSTOMER));
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
            sse.destroy();
        }
        assertThat(mapper.writeValueAsString(future.get(5, java.util.concurrent.TimeUnit.SECONDS)))
                .contains("12345.67").doesNotContain("9777.99");
        assertThat(mapper.writeValueAsString(parallelRead.get(5, java.util.concurrent.TimeUnit.SECONDS)))
                .contains("12345.67").doesNotContain("9777.99");
        jdbc.update("UPDATE factory_role_data_scopes SET data_scope=NULL WHERE factory_id=?", FACTORY);
        JsonNode overview = getData(finance, "finance/overview");
        assertThat(overview.get("totalReceivable").isNull()).isTrue();
        assertThat(overview.path("arApAmountNotice").asText()).isEqualTo(DENIED);
    }

    @Test
    void denialNoticeDoesNotReplaceAnAllowedOperatingRevenueReply() throws Exception {
        grants.setRoleModuleOverride(Map.of("viewer", Map.of("finance", "rw", "sales", "r", "analytics", "r"),
                "procurement_manager", Map.of("finance", "-", "analytics", "r", "procurement", "rw"),
                "finance_manager", Map.of("finance", "rw", "sales", "r", "analytics", "r")));
        configs.save(grants);
        permissions.invalidateCache();
        var tool = new ReportFinanceTool();
        ReflectionTestUtils.setField(tool, "priceView", advice);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "reportService", reports);
        var intent = AIIntentConfig.builder().intentCode("REPORT_FINANCE").intentName("Report")
                .intentCategory("REPORT").toolName(tool.getToolName()).build();
        String revenue = "本周经营报告正文，实际经营收入为 710.15 元，统计以本期已发货记录为准。";
        String withNotice = revenue + "\n" + DENIED;
        var cases = List.of(
                new ReplyCase("short-label", "汇总完成", revenue, revenue, revenue, withNotice, withNotice, false),
                new ReplyCase("empty-message", withNotice, "", withNotice, withNotice, withNotice, withNotice, false),
                new ReplyCase("placeholders", "查询完成", "操作已完成。", "查询完成", "操作已完成。", DENIED, DENIED, false),
                new ReplyCase("no-notice", revenue + "\n", revenue + "\n本周报告已生成。",
                        revenue + "\n", revenue + "\n本周报告已生成。", revenue + "\n", revenue + "\n本周报告已生成。", true));
        var realFormatter = formatter;
        var realPrices = (PriceVisibility) ReflectionTestUtils.getField(amountAccess, "prices");
        var deniedPrices = mock(PriceVisibility.class);
        // Under the 12-09 policy no real role can see revenue while being denied AR/AP amounts.
        try {
        for (String entry : List.of("ordinary", "sse")) {
            for (ReplyCase shape : cases) {
                var actor = shape.visible() ? finance : priceHidden;
                ReflectionTestUtils.setField(amountAccess, "prices", shape.visible() ? realPrices : deniedPrices);
                formatter = spy(realFormatter);
                var input = new AtomicReference<ReplyInput>();
                var summarizer = mock(WorkdeskOutputSummarizer.class);
                doAnswer(call -> {
                    call.callRealMethod();
                    IntentExecuteResponse reply = call.getArgument(0);
                    assertThat(reply.getFormattedText()).contains("710.15");
                    if (!shape.visible()) {
                        AMOUNTS.values().forEach(amount -> assertThat(reply.getFormattedText()).doesNotContain(amount));
                    }
                    reply.setFormattedText(shape.formatted());
                    reply.setMessage(shape.message());
                    return null;
                }).when(formatter).formatAndSet(any(), eq(actor.id()));
                doAnswer(call -> {
                    IntentExecuteResponse reply = call.getArgument(0);
                    input.set(new ReplyInput(financeData(reply), reply.getFormattedText(), reply.getMessage()));
                    return null;
                }).when(summarizer).apply(any(), eq(FACTORY));

                String session = UUID.randomUUID().toString();
                var response = entry.equals("sse") ? stream(tool, intent, session, actor, null, summarizer)
                        : ordinary(tool, intent, actor, summarizer);
                assertBalances(financeData(response), shape.visible());
                String sample = entry + " / " + shape.name();
                assertThat(response.getFormattedText()).as(sample).isEqualTo(shape.expectedFormatted());
                assertThat(response.getMessage()).as(sample).isEqualTo(shape.expectedMessage());
                verify(summarizer).apply(any(), eq(FACTORY));
                ReplyInput summary = input.get();
                assertBalances(summary.finance(), shape.visible());
                assertThat(summary.formatted()).as(sample + " summary input").isEqualTo(shape.summaryFormatted());
                assertThat(summary.message()).as(sample + " summary input").isEqualTo(shape.summaryMessage());
            }
        }
        } finally {
            ReflectionTestUtils.setField(amountAccess, "prices", realPrices);
            formatter = realFormatter;
        }
        for (String entry : List.of("ordinary", "sse")) {
            var response = entry.equals("sse") ? stream(tool, intent, UUID.randomUUID().toString(), noLedger, null)
                    : ordinary(tool, intent, noLedger, null);
            assertBalances(financeData(response), false);
            String json = mapper.writeValueAsString(response);
            assertThat(json).contains(DENIED).doesNotContain("710.15");
            AMOUNTS.values().forEach(amount -> assertThat(json).doesNotContain(amount));
        }
    }

    private record ReplyCase(String name, String formatted, String message, String summaryFormatted,
                             String summaryMessage, String expectedFormatted, String expectedMessage, boolean visible) {}

    private record ReplyInput(JsonNode finance, String formatted, String message) {}

    @Test
    void pendingOrdinaryAndStreamedReadsReplayWithTheCurrentLedgerDecision() throws Exception {
        enableUnifiedToolReadAccess();
        seedLedgerOwners();
        for (boolean streamed : List.of(false, true)) {
            for (boolean revoke : List.of(false, true)) {
                setFinanceLevel("rw");
                setLedgerScope("ALL");
                var tool = spy(ledgerReportTool());
                var calls = new AtomicInteger();
                doAnswer(call -> {
                    Object result = call.callRealMethod();
                    if (calls.incrementAndGet() == 1) changeLedgerAccess(revoke);
                    return result;
                }).when(tool).execute(any(ToolCall.class), anyMap());
                var summarizer = mock(WorkdeskOutputSummarizer.class);
                doAnswer(call -> {
                    IntentExecuteResponse reply = call.getArgument(0);
                    assertPublishedLedger(financeData(reply), revoke);
                    return null;
                }).when(summarizer).apply(any(), eq(FACTORY));
                var reply = financeTurn(streamed, tool, finance, UUID.randomUUID().toString(), summarizer);
                assertPublishedLedger(financeData(reply), revoke);
                verify(summarizer).apply(any(), eq(FACTORY));
                assertThat(calls.get()).isEqualTo(2);
                assertThat(mapper.writeValueAsString(reply)).doesNotContain("14080.10", "1777.99");
            }
        }
    }

    @Test
    void cacheHitIsRecheckedBeforePublishingAndReplayBypassesTheCache() throws Exception {
        enableUnifiedToolReadAccess();
        seedLedgerOwners();
        var cache = mock(ToolCallRedundancyService.class, delegatesTo(redundancy));
        ReflectionTestUtils.setField(dispatch, "redundancyService", cache);
        // Production finance tool names deliberately disable result caching. Exercise the same
        // report projection through a cacheable read name to cover the dispatch cache-hit branch.
        var tool = spy(ledgerReportTool());
        String cacheableName = "ledger_cache_probe";
        doReturn(cacheableName).when(tool).getToolName();
        var changeAfterHit = new AtomicReference<Runnable>();
        var hits = new AtomicInteger();
        doAnswer(call -> {
            Optional<String> hit = redundancy.getCachedResult(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            if (hit.isPresent()) {
                hits.incrementAndGet();
                Runnable change = changeAfterHit.getAndSet(null);
                if (change != null) change.run();
            }
            return hit;
        }).when(cache).getCachedResult(anyString(), eq(cacheableName), anyMap());
        for (boolean streamed : List.of(false, true)) {
            for (boolean revoke : List.of(false, true)) {
                setFinanceLevel("rw");
                setLedgerScope("ALL");
                String session = UUID.randomUUID().toString();
                var first = financeTurn(streamed, tool, finance, session, null);
                assertThat(financeData(first).path("accountsReceivable").decimalValue()).isEqualByComparingTo("14080.10");
                int beforeHits = hits.get();
                var stable = financeTurn(streamed, tool, finance, session, null);
                assertThat(stable.getMetadata()).containsEntry("cached", true);
                assertThat(hits.get()).isEqualTo(beforeHits + 1);
                changeAfterHit.set(() -> changeLedgerAccess(revoke));
                var updated = financeTurn(streamed, tool, finance, session, null);
                assertThat(hits.get()).isEqualTo(beforeHits + 2);
                assertThat(updated.getMetadata()).doesNotContainKey("cached");
                assertPublishedLedger(financeData(updated), revoke);
                assertThat(mapper.writeValueAsString(updated)).doesNotContain("14080.10", "1777.99");
            }
        }
    }

    @Test
    void aChangedOwnerSetReplaysEvenWhenTheLedgerModeIsStillOwners() throws Exception {
        enableUnifiedToolReadAccess();
        seedLedgerOwners();
        setLedgerScope("SELF_AND_BELOW");
        jdbc.update("UPDATE users SET reports_to=? WHERE id=?", finance.id(), priceHidden.id());
        var tool = spy(ledgerReportTool());
        var calls = new AtomicInteger();
        doAnswer(call -> {
            String result = (String) call.callRealMethod();
            if (calls.incrementAndGet() == 1) {
                assertThat(result).contains("14080.10");
                jdbc.update("UPDATE users SET reports_to=NULL WHERE id=?", priceHidden.id());
            }
            return result;
        }).when(tool).execute(any(ToolCall.class), anyMap());
        var reply = financeTurn(true, tool, finance, UUID.randomUUID().toString(), null);
        assertPublishedLedger(financeData(reply), false);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void aSecondScopeChangeReturnsARefusalAcrossTheThreeEntries() throws Exception {
        enableUnifiedToolReadAccess();
        seedLedgerOwners();
        for (String entry : List.of("ordinary", "sse", "mcp")) {
            setLedgerScope("ALL");
            var calls = new AtomicInteger();
            var tool = spy(ledgerReportTool());
            doAnswer(call -> {
                Object result = call.callRealMethod();
                setLedgerScope(calls.incrementAndGet() == 1 ? "SELF" : null);
                return result;
            }).when(tool).execute(any(ToolCall.class), anyMap());
            if (entry.equals("mcp")) {
                assertThat(mcp(tool, finance.id(), 403).path("error").path("message").asText())
                        .isEqualTo(ToolReadPriceGuard.CHANGED_MESSAGE);
            } else {
                var reply = financeTurn(entry.equals("sse"), tool, finance, UUID.randomUUID().toString(), null);
                assertThat(reply.getStatus()).isEqualTo("NO_PERMISSION");
                assertThat(reply.getMessage()).isEqualTo(ToolReadPriceGuard.CHANGED_MESSAGE);
                assertThat(reply.getResultData()).isNull();
            }
            assertThat(calls.get()).isEqualTo(2);
        }
    }

    @Test
    void typedPlatformAndFactoryActorsWithTheSameIdStayDistinctAndMcpUsesTheVerifiedFactoryUser() throws Exception {
        // Keep the factory half of the same-ID pair a positive control.
        var overrides = new java.util.HashMap<>(grants.getRoleModuleOverride());
        overrides.put("viewer", Map.of("finance", "rw", "analytics", "r", "sales", "r"));
        grants.setRoleModuleOverride(overrides);
        grants = configs.save(grants);
        permissions.invalidateCache();
        enableUnifiedToolReadAccess();
        seedLedgerOwners();
        setLedgerScope("ALL");
        var tool = ledgerReportTool();
        // #2179's finance module admission excludes platform users. Exercise both subjects
        // at the egress of a read without that module gate, using the real ledger projection.
        var identityProbe = spy(ledgerReportTool());
        doReturn("ledger_identity_probe").when(identityProbe).getToolName();
        doReturn(Set.of()).when(identityProbe).getRequiredPermissions();
        for (boolean streamed : List.of(false, true)) {
            var factory = financeTurn(streamed, identityProbe, priceHidden, UUID.randomUUID().toString(), null);
            assertThat(financeData(factory).path("accountsReceivable").decimalValue())
                    .isEqualByComparingTo("14080.10");
            assertBalances(financeData(financeTurn(streamed, identityProbe, noLedger, UUID.randomUUID().toString(), null)), false);
            var platformReply = financeTurn(streamed, identityProbe, platform, null, null);
            assertBalances(financeData(platformReply), false);
            assertThat(financeTurn(streamed, tool, platform, null, null).getStatus())
                    .isEqualTo("PERMISSION_DENIED");
        }
        assertThat(mcpFinance(tool, finance.id()).path("accountsReceivable").decimalValue())
                .isEqualByComparingTo("14080.10");
        assertThat(mcp(tool, Long.MAX_VALUE, 403).path("error").path("message").asText())
                .contains("principal is unavailable");
        for (boolean revoke : List.of(false, true)) {
            setFinanceLevel("rw");
            setLedgerScope("ALL");
            var changingTool = spy(ledgerReportTool());
            var calls = new AtomicInteger();
            doAnswer(call -> {
                Object result = call.callRealMethod();
                if (calls.incrementAndGet() == 1) changeLedgerAccess(revoke);
                return result;
            }).when(changingTool).execute(any(ToolCall.class), anyMap());
            assertPublishedLedger(mcpFinance(changingTool, finance.id()), revoke);
            assertThat(calls.get()).isEqualTo(2);
        }
    }

    private void seedLedgerOwners() {
        jdbc.update("UPDATE ar_ap_transactions SET operated_by=? WHERE factory_id=?", finance.id(), FACTORY);
        addLedger(FACTORY, "other-owner", "CUSTOMER", "AR_INVOICE", "1777.99");
        jdbc.update("UPDATE ar_ap_transactions SET operated_by=? WHERE id='other-owner'", priceHidden.id());
    }

    private void setLedgerScope(String scope) {
        jdbc.update("DELETE FROM factory_role_data_scopes WHERE factory_id=? AND role_code=?", FACTORY, finance.role());
        jdbc.update("INSERT INTO factory_role_data_scopes VALUES (?, ?, ?)", FACTORY, finance.role(), scope);
    }

    private void changeLedgerAccess(boolean revoke) {
        if (revoke) {
            setFinanceLevel("-");
        } else {
            setLedgerScope("SELF");
        }
    }

    private void enableUnifiedToolReadAccess() {
        ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", advice);
        ReflectionTestUtils.setField(dispatch, "arApAmountAccess", amountAccess);
    }

    private ReportFinanceTool ledgerReportTool() {
        var tool = new ReportFinanceTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", advice);
        ReflectionTestUtils.setField(tool, "reportService", reports);
        return tool;
    }

    private IntentExecuteResponse financeTurn(boolean streamed, AbstractBusinessTool tool, AuthenticatedActor actor,
                                              String session, WorkdeskOutputSummarizer summarizer) throws Exception {
        var intent = AIIntentConfig.builder().intentCode("REPORT_FINANCE").intentName("Report")
                .intentCategory("REPORT").toolName(tool.getToolName()).build();
        return streamed ? stream(tool, intent, session, actor, null, summarizer)
                : ordinary(tool, intent, actor, session, summarizer);
    }

    private JsonNode mcpFinance(ReportFinanceTool tool, long userId) throws Exception {
        var result = mcp(tool, userId, 200).path("result");
        assertThat(result.path("isError").asBoolean(true)).isFalse();
        return mapper.readTree(result.path("content").path(0).path("text").asText()).path("data").path("data");
    }

    private JsonNode mcp(ReportFinanceTool tool, long userId, int statusCode) throws Exception {
        String name = tool.getToolName();
        when(registry.getExecutor(name)).thenReturn(Optional.of(tool));
        var adapter = new MCPServerAdapter(registry, mapper, new WriteGuardService(), users, "pg-contract-key",
                FACTORY, Long.toString(userId), finance.role(), name);
        ReflectionTestUtils.setField(adapter, "toolPriceAdvice", advice);
        ReflectionTestUtils.setField(adapter, "arApAmountAccess", amountAccess);
        ReflectionTestUtils.setField(adapter, "toolPermissionChain",
                new ToolPermissionChain(toolRbac, mock(FrontlineAiWriteGrantService.class)));
        MockMvc mvc = standaloneSetup(adapter).setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        String body = mvc.perform(post("/api/mcp/tools/call").header("X-MCP-API-Key", "pg-contract-key")
                        .contentType("application/json").content(mapper.writeValueAsString(Map.of(
                                "jsonrpc", "2.0", "id", "ledger", "method", "tools/call", "params", Map.of(
                                        "name", name, "arguments", Map.of("period", "week"), "context",
                                        Map.of("userId", finance.id(), "userRole", "platform_admin"))))))
                .andExpect(status().is(statusCode)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(body);
    }

    private static void assertPublishedLedger(JsonNode report, boolean revoked) {
        assertBalances(report, !revoked);
        if (!revoked) assertThat(report.path("arApScopeApplied").asBoolean()).isTrue();
    }

    @Test
    void operatingReportHistoryAndDownloadsUseTheCurrentReadersLedgerDecision() throws Exception {
        for (String level : List.of("rw", "-", "rw")) {
            setFinanceLevel(level);
            checkHistory(finance, level.equals("rw"));
        }
    }

    private void checkHistory(AuthenticatedActor actor, boolean visible) throws Exception {
        var codec = new com.cretas.aims.service.reports.OperatingReportCodec(mapper);
        var projection = new com.cretas.aims.service.reports.OperatingReportProjection(codec);
        ReflectionTestUtils.setField(projection, "arApAmounts", amountAccess);
        var metric = new com.cretas.aims.service.reports.OperatingReportSnapshot.Metric(
                "aging.days91_120", "历史账龄", new BigDecimal("93114.27"), "元", null, null, "ar-ap/aging");
        var section = new com.cretas.aims.service.reports.OperatingReportSnapshot.Section(
                "aging", "应收账龄", true, "fixture", List.of(metric));
        var orders = new com.cretas.aims.service.reports.OperatingReportSnapshot.Section(
                "sales", "订单", false, "fixture", List.of(new com.cretas.aims.service.reports.OperatingReportSnapshot.Metric(
                        "sales.orderCount", "订单数", new BigDecimal("314"), "笔", null, null, "orders")));
        var conclusion = new com.cretas.aims.service.reports.OperatingReportSnapshot.Insight(
                com.cretas.aims.service.reports.OperatingReportSnapshot.InsightKind.NARRATIVE,
                null, null, "回款排查 {{aging.days91_120}}", List.of("aging.days91_120"));
        var snapshot = new com.cretas.aims.service.reports.OperatingReportSnapshot(
                com.cretas.aims.service.reports.OperatingReportSnapshot.SCHEMA,
                com.cretas.aims.service.reports.OperatingReportSnapshot.Status.SUCCESS,
                "weekly", "2026-11-01", "2026-11-07", "fixture", List.of(), List.of(section, orders),
                List.of(conclusion), null);
        var record = com.cretas.aims.entity.AIAnalysisResult.builder().id(42L).factoryId(FACTORY)
                .reportType("weekly").outputLocale("it-IT").expiresAt(LocalDateTime.now().plusDays(2))
                .analysisText(codec.encode(snapshot)).build();
        record.setCreatedAt(LocalDateTime.now());
        var store = mock(AIAnalysisResultRepository.class);
        when(store.findById(42L)).thenReturn(Optional.of(record));
        when(store.findByFactoryIdAndExpiresAtAfterOrderByCreatedAtDesc(
                org.mockito.ArgumentMatchers.eq(FACTORY), org.mockito.ArgumentMatchers.any())).thenReturn(List.of(record));
        var reader = mock(com.cretas.aims.service.reports.OperatingReportReadAccess.class);
        when(reader.canView(org.mockito.ArgumentMatchers.eq(FACTORY), org.mockito.ArgumentMatchers.any())).thenReturn(true);
        var generator = mock(com.cretas.aims.service.reports.OperatingReportGenerator.class);
        when(generator.isFactory(FACTORY)).thenReturn(true);
        var enterprise = new com.cretas.aims.service.AIEnterpriseService();
        ReflectionTestUtils.setField(enterprise, "operatingReports", generator);
        ReflectionTestUtils.setField(enterprise, "analysisResultRepository", store);
        ReflectionTestUtils.setField(enterprise, "operatingProjection", projection);
        ReflectionTestUtils.setField(enterprise, "operatingCodec", codec);
        // Production autowires the real row scope (required); this context has it backed by PostgreSQL.
        ReflectionTestUtils.setField(enterprise, "businessRowScope", businessRowScope);
        var controller = new com.cretas.aims.controller.AIController();
        ReflectionTestUtils.setField(controller, "aiEnterpriseService", enterprise);
        ReflectionTestUtils.setField(controller, "operatingReadAccess", reader);
        ReflectionTestUtils.setField(controller, "operatingReportExporter",
                new com.cretas.aims.service.reports.OperatingReportExporter());
        var entry = standaloneSetup(controller).build();
        for (String suffix : List.of("", "/42", "/42/export?format=pdf", "/42/export?format=pptx")) {
            var result = entry.perform(get("/api/mobile/{factoryId}/ai/reports" + suffix, FACTORY)
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                    .andExpect(status().isOk()).andReturn().getResponse();
            String text = historicalReportText(result.getContentAsByteArray(), suffix);
            assertThat(text.replace(",", "").contains("93114")).as(suffix + " for " + actor.role())
                    .isEqualTo(visible);
            if (suffix.equals("/42")) {
                assertThat(mapper.readTree(text).path("data").path("outputLocale").asText()).isEqualTo("it-IT");
            } else if (suffix.contains("format=")) {
                String name = org.springframework.http.ContentDisposition.parse(result.getHeader("Content-Disposition")).getFilename();
                String extension = suffix.substring(suffix.indexOf('=') + 1);
                assertThat(name).isEqualTo(com.cretas.aims.service.reports.OperatingReportOutputText.filename("it-IT", 42L) + "." + extension);
            }
        }
    }

    @Test
    void unifiedSmartBiDashboardUsesTheReadersLedgerDecisionInTheFinanceWorker() throws Exception {
        for (String level : List.of("rw", "-")) {
            setFinanceLevel(level);
            checkDashboard(finance, level.equals("rw"));
        }
    }

    @Test
    void currentReceivableUsesReportNetAndDistinguishesNoPostings() {
        assertThat(ledgerRows.currentReceivableOrNull(FACTORY)).isEqualByComparingTo(ledgerRows.sumReceivables(FACTORY));
        addLedger(FACTORY, "settle", "CUSTOMER", "AR_PAYMENT", "12302.11");
        assertThat(ledgerRows.currentReceivableOrNull(FACTORY)).isEqualByComparingTo("0");
        addLedger(FACTORY, "advance", "CUSTOMER", "AR_PAYMENT", "1.25");
        assertThat(ledgerRows.currentReceivableOrNull(FACTORY)).isEqualByComparingTo("-1.25");
        jdbc.update("UPDATE ar_ap_transactions SET deleted_at=now() WHERE factory_id=? AND counterparty_type='CUSTOMER'", FACTORY);
        assertThat(ledgerRows.currentReceivableOrNull(FACTORY)).isNull();
        addLedger(FACTORY, "pending", "CUSTOMER", "AR_ADJUSTMENT", "50");
        jdbc.update("UPDATE ar_ap_transactions SET approval_status='PENDING' WHERE id='pending'");
        assertThat(ledgerRows.currentReceivableOrNull(FACTORY)).isNull();
    }

    @Test
    void ledgerWinsUntilLastEffectiveArIsDeletedAndFailureNeverFallsBack() {
        var uploads = mock(SmartBiFinanceDataRepository.class);
        var first = new SmartBiFinanceData();
        first.setUploadId(1L);
        first.setReceivableAmount(new BigDecimal("999"));
        var latest = new SmartBiFinanceData();
        latest.setUploadId(7L);
        latest.setReceivableAmount(new BigDecimal("120"));
        latest.setCollectionAmount(new BigDecimal("20"));
        LocalDate end = LocalDate.of(2024, 2, 29);
        when(uploads.findByFactoryIdAndRecordTypeAndRecordDateBetween(
                FACTORY, com.cretas.aims.entity.smartbi.enums.RecordType.AR, LocalDate.of(2023, 2, 28), end))
                .thenReturn(List.of(first, latest));
        var service = new FinanceAnalysisServiceImpl(uploads, mock(SmartBiSalesDataRepository.class),
                new MetricCalculatorServiceImpl(), null, null);
        ReflectionTestUtils.setField(service, "arApAmounts", amountAccess);
        ReflectionTestUtils.setField(service, "ledger", ledgerRows);
        try (var ignored = ArApAmountAccess.bind(amountAccess.forActor(FACTORY, finance))) {
            var both = service.getReceivableMetrics(FACTORY, end);
            assertThat(both.get(0).getValue()).isEqualByComparingTo(ledgerRows.sumReceivables(FACTORY));
            assertThat(both.get(0).getArSource()).containsEntry("source", "LEDGER");
            assertThat(both.get(1).getValue()).isEqualByComparingTo("16.67");
            jdbc.update("UPDATE ar_ap_transactions SET deleted_at=now() WHERE factory_id=? AND counterparty_type='CUSTOMER'", FACTORY);
            var upload = service.getReceivableMetrics(FACTORY, end).get(0);
            assertThat(upload.getArSource()).containsEntry("source", "UPLOAD").containsEntry("uploadId", 7L);
            assertThat(upload.getValue()).isEqualByComparingTo("100");
            var failure = mock(ArApTransactionRepository.class);
            when(failure.currentReceivableOrNull(FACTORY)).thenThrow(new IllegalStateException());
            ReflectionTestUtils.setField(service, "ledger", failure);
            var unavailable = service.getReceivableMetrics(FACTORY, end).get(0);
            assertThat(unavailable.getValue()).isNull();
            assertThat(unavailable.getArSource()).containsEntry("status", "UNAVAILABLE");
        }
    }

    private void checkDashboard(AuthenticatedActor actor, boolean visible) throws Exception {
        var financeData = mock(SmartBiFinanceDataRepository.class);
        var row = new SmartBiFinanceData();
        row.setReceivableAmount(new BigDecimal("83112.27"));
        row.setCustomerName("historical-ar-customer");
        row.setRecordDate(TODAY.minusDays(5));
        row.setDueDate(TODAY.minusDays(4));
        when(financeData.findByFactoryIdAndRecordTypeAndRecordDateBetween(
                org.mockito.ArgumentMatchers.eq(FACTORY), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> "AR".equals(String.valueOf(call.getArgument(1, Object.class))) ? List.of(row) : List.of());
        var service = new FinanceAnalysisServiceImpl(financeData, mock(SmartBiSalesDataRepository.class),
                new MetricCalculatorServiceImpl(), null, null);
        ReflectionTestUtils.setField(service, "arApAmounts", amountAccess);
        ReflectionTestUtils.setField(service, "ledger", ledgerRows);
        try (var ignored = ArApAmountAccess.bind(amountAccess.forActor(FACTORY, actor))) {
            if (visible) {
                assertThat(mapper.writeValueAsString(service.getReceivableMetrics(FACTORY, TODAY))).contains("83112.27");
            } else {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.getReceivableMetrics(FACTORY, TODAY))
                        .isInstanceOf(com.cretas.aims.exception.BusinessException.class).hasMessage(DENIED);
                org.mockito.Mockito.verifyNoInteractions(financeData);
            }
        }
        var controller = new SmartBIDashboardController(null, null, null, service, null,
                null, null, null, null, null);
        ReflectionTestUtils.setField(controller, "arApAmounts", amountAccess);
        var priceAccess = mock(InsightPriceAccess.class);
        when(priceAccess.current(FACTORY)).thenReturn(true);
        ReflectionTestUtils.setField(controller, "insightPrices", priceAccess);
        var entry = standaloneSetup(controller).build();
        var response = entry.perform(get("/api/mobile/{factoryId}/smart-bi/dashboard", FACTORY)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andReturn().getResponse();
        JsonNode result = mapper.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("data").path("finance");
        assertThat(result.isObject()).isTrue();
        assertThat(result.toString().replace(",", "").contains("83112")).isEqualTo(visible);
        if (visible) {
            assertThat(result.path("arApAmountNotice").isTextual()).isFalse();
        } else {
            assertThat(result.path("arApAmountNotice").asText()).isEqualTo(DENIED);
        }
    }

    private static String historicalReportText(byte[] bytes, String suffix) throws Exception {
        if (suffix.endsWith("=pdf")) {
            var reader = new com.itextpdf.text.pdf.PdfReader(bytes);
            try {
                var text = new StringBuilder();
                for (int page = 1; page <= reader.getNumberOfPages(); page++) {
                    text.append(com.itextpdf.text.pdf.parser.PdfTextExtractor.getTextFromPage(reader, page));
                }
                return text.toString();
            } finally {
                reader.close();
            }
        }
        if (suffix.endsWith("=pptx")) {
            try (var slides = new org.apache.poi.xslf.usermodel.XMLSlideShow(new java.io.ByteArrayInputStream(bytes))) {
                return slides.getSlides().stream().flatMap(slide -> slide.getShapes().stream())
                        .filter(org.apache.poi.xslf.usermodel.XSLFTextShape.class::isInstance)
                        .map(org.apache.poi.xslf.usermodel.XSLFTextShape.class::cast)
                        .map(org.apache.poi.xslf.usermodel.XSLFTextShape::getText)
                        .collect(java.util.stream.Collectors.joining());
            }
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private CustomerRepository creditCustomers() {
        var customers = mock(CustomerRepository.class);
        var customer = new com.cretas.aims.entity.Customer();
        customer.setId("CREDIT");
        customer.setName("Credit fixture");
        customer.setCurrentBalance(new BigDecimal("9823.57"));
        customer.setCreditLimit(new BigDecimal("10000"));
        when(customers.findByIdAndFactoryId("CREDIT", FACTORY)).thenReturn(Optional.of(customer));
        return customers;
    }

    private JsonNode salesAuthorizedReport(AuthenticatedActor actor) throws Exception {
        return mapper.readTree(http.perform(get("/api/mobile/{factoryId}/reports/finance", FACTORY)
                        .header("Authorization", "Bearer sales-fixture")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).requestAttr("userId", actor.id()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).required("data");
    }

    private JsonNode getData(AuthenticatedActor actor, String path) throws Exception {
        return mapper.readTree(http.perform(get("/api/mobile/{factoryId}/" + path, FACTORY)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).requestAttr("userId", actor.id()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private AuthenticatedActor user(String role) {
        User user = new User();
        user.setUsername(role);
        user.setPasswordHash("test-only");
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, users.save(user).getId(), FACTORY, role);
    }

    private void setFinanceLevel(String level) {
        grants.setRoleModuleOverride(Map.of("finance_manager", Map.of("finance", level, "analytics", "r"),
                "viewer", Map.of("finance", "r", "analytics", "r", "sales", "r"),
                "procurement_manager", Map.of("finance", "-", "analytics", "r", "procurement", "rw")));
        grants = configs.save(grants);
        permissions.invalidateCache();
    }

    private void addLedger(String factory, String counterparty, String type, String transaction, String amount) {
        var row = new ArApTransaction();
        row.setId(counterparty);
        row.setFactoryId(factory);
        row.setTransactionNumber(counterparty);
        row.setCounterpartyId(counterparty);
        row.setCounterpartyName(counterparty);
        row.setCounterpartyType(CounterpartyType.valueOf(type));
        row.setTransactionType(ArApTransactionType.valueOf(transaction));
        row.setAmount(new BigDecimal(amount));
        row.setBalanceAfter(BigDecimal.ZERO);
        row.setTransactionDate(TODAY);
        row.setApprovalStatus(ArApApprovalStatus.APPROVED);
        ledgerRows.saveAndFlush(row);
    }

    private IntentExecuteResponse ask(AbstractBusinessTool tool, AIIntentConfig intent, String session, AuthenticatedActor actor) {
        var decision = amountAccess.forActor(FACTORY, actor);
        try (var scope = AuthenticatedActor.trustedAsyncScope(actor);
             var readScope = ArApAmountAccess.bind(decision)) {
            IntentExecuteResponse answer = dispatch.executeWithTool(tool, FACTORY, intentRequest(intent, session),
                    intent, actor.id(), actor.role(), null);
            boolean masked = IntentTurnSharedSteps.applyCallerPriceView(advice, answer, actor.id());
            formatter.formatAndSet(answer, actor.id());
            IntentTurnSharedSteps.applyTextFallback(answer, null, FACTORY, masked);
            return answer;
        }
    }

    private IntentExecuteResponse stream(AbstractBusinessTool tool, AIIntentConfig intent, String session,
                                         AuthenticatedActor actor) throws Exception {
        return stream(tool, intent, session, actor, null);
    }

    private IntentExecuteResponse stream(AbstractBusinessTool tool, AIIntentConfig intent, String session,
                                         AuthenticatedActor actor, String view) throws Exception {
        return stream(tool, intent, session, actor, view, null);
    }

    private IntentExecuteResponse ordinary(AbstractBusinessTool tool, AIIntentConfig intent,
                                           AuthenticatedActor actor, WorkdeskOutputSummarizer summarizer) throws Exception {
        return ordinary(tool, intent, actor, null, summarizer);
    }

    private IntentExecuteResponse ordinary(AbstractBusinessTool tool, AIIntentConfig intent,
                                           AuthenticatedActor actor, String session,
                                           WorkdeskOutputSummarizer summarizer) throws Exception {
        AIIntentService recognition = toolRecognition(tool, intent, actor);
        var orchestrator = new IntentExecutionOrchestrator(recognition, null, null, null, null, null,
                mapper, null, null, null, null, registry, null, null, null, null, null, dispatch, null, null);
        var config = mock(IntentConfigManagementService.class);
        when(config.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
        ReflectionTestUtils.setField(orchestrator, "configService", config);
        ReflectionTestUtils.setField(orchestrator, "businessTypeGate", factoryBusinessType(intent));
        ReflectionTestUtils.setField(orchestrator, "priceView", advice);
        ReflectionTestUtils.setField(orchestrator, "resultFormatterService", formatter);
        ReflectionTestUtils.setField(orchestrator, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(orchestrator, "workdeskOutputSummarizer", summarizer);
        var executor = new IntentExecutorServiceImpl(orchestrator, null, null, null);
        ReflectionTestUtils.setField(executor, "streamTurnCollector", new StreamTurnCollector(null, orchestrator));
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("fixture")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("fixture")).thenReturn(actor.role());
        MockMvc mvc = standaloneSetup(new AIIntentConfigController(recognition, executor, null, null, null, jwt, config))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
        String body = mvc.perform(post("/api/mobile/{factoryId}/ai-intents/execute", FACTORY)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).header("Authorization", "Bearer fixture")
                        .contentType("application/json").content(mapper.writeValueAsString(intentRequest(intent, session))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.treeToValue(mapper.readTree(body).path("data"), IntentExecuteResponse.class);
    }

    private AIIntentService toolRecognition(AbstractBusinessTool tool, AIIntentConfig intent, AuthenticatedActor actor) {
        AIIntentService recognition = mock(AIIntentService.class);
        when(recognition.getIntentByCode(FACTORY, intent.getIntentCode())).thenReturn(Optional.of(intent));
        when(recognition.getIntentByCode(intent.getIntentCode())).thenReturn(Optional.of(intent));
        when(recognition.hasPermission(intent.getIntentCode(), actor.role())).thenReturn(true);
        when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        return recognition;
    }

    private BusinessTypeGate factoryBusinessType(AIIntentConfig intent) {
        BusinessTypeGate typeGate = mock(BusinessTypeGate.class);
        when(typeGate.resolveDomain(FACTORY)).thenReturn("FACTORY");
        when(typeGate.check(FACTORY, intent)).thenReturn(Optional.empty());
        return typeGate;
    }

    private IntentExecuteResponse stream(AbstractBusinessTool tool, AIIntentConfig intent, String session,
                                         AuthenticatedActor actor, String view,
                                         WorkdeskOutputSummarizer summarizer) throws Exception {
        AIIntentService recognition = toolRecognition(tool, intent, actor);
        var sse = new SseStreamingService(recognition, null, null, null, mapper, registry, dispatch,
                null, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(sse, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ReflectionTestUtils.setField(sse, "businessTypeGate", factoryBusinessType(intent));
        ReflectionTestUtils.setField(sse, "priceView", advice);
        ReflectionTestUtils.setField(sse, "resultFormatterService", formatter);
        ReflectionTestUtils.setField(sse, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(sse, "arApAmountAccess", amountAccess);
        ReflectionTestUtils.setField(sse, "workdeskOutputSummarizer", summarizer);
        try {
            MockMvc streaming = standaloneSetup(new StreamEntry(sse))
                    .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper)).build();
            var payload = intentRequest(intent, session);
            if (view != null) payload.setContext(Map.of("view", view));
            var pending = streaming.perform(post("/stream").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType("application/json").content(mapper.writeValueAsString(payload)))
                    .andExpect(request().asyncStarted()).andReturn();
            pending.getAsyncResult(15000);
            String body = streaming.perform(asyncDispatch(pending)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(body).contains("event:complete");
            boolean result = false;
            for (String line : body.lines().toList()) {
                if (line.startsWith("event:")) result = line.equals("event:result");
                if (result && line.startsWith("data:")) {
                    return mapper.readValue(line.substring("data:".length()), IntentExecuteResponse.class);
                }
            }
            throw new AssertionError("No streamed result in " + body);
        } finally {
            sse.destroy();
        }
    }

    @RestController
    record StreamEntry(SseStreamingService service) {
        @PostMapping("/stream")
        SseEmitter stream(@RequestBody IntentExecuteRequest request, HttpServletRequest http) {
            AuthenticatedActor actor = AuthenticatedActor.current(http).orElseThrow();
            return service.executeStream(FACTORY, request, actor.id(), actor.role());
        }
    }

    private static IntentExecuteRequest intentRequest(AIIntentConfig intent, String session) {
        return IntentExecuteRequest.builder().intentCode(intent.getIntentCode()).userInput("查询")
                .context(Map.of("period", "week")).sessionId(session).build();
    }

    private void seedOldCache(String session, String tool, AuthenticatedActor actor) {
        String hash = jdbc.queryForObject("SELECT parameters_hash FROM tool_call_records WHERE session_id=? AND user_id=?",
                String.class, session, actor.id());
        String key = ToolCallCache.generateCacheKey(session, tool, hash);
        jdbc.update("""
                INSERT INTO tool_call_cache (cache_key, session_id, tool_name, parameters_hash,
                  cached_result, original_call_id, expires_at, hit_count)
                VALUES (?, ?, ?, ?, ?::jsonb, 1, ?, 0)
                ON CONFLICT (cache_key) DO UPDATE SET cached_result=EXCLUDED.cached_result, expires_at=EXCLUDED.expires_at
                """, key, session, tool, hash,
                "{\"success\":true,\"message\":\"stale amount 12302.11\",\"data\":{\"data\":{\"accountsReceivable\":12302.11}}}",
                LocalDateTime.now().plusMinutes(5));
        assertThat(cacheRows.findValidCache(key, LocalDateTime.now())).isPresent();
    }

    private JsonNode financeData(IntentExecuteResponse response) {
        assertThat(response.getStatus()).as("tool status: %s", response.getMessage()).isIn("SUCCESS", "COMPLETED");
        JsonNode data = mapper.valueToTree(response.getResultData());
        return data.has("financeData") ? data.path("financeData") : data.path("data");
    }

    private static void assertFinanceEndpoint(JsonNode report, boolean visible) {
        if (visible) {
            assertBalances(report, true);
            return;
        }
        AMOUNTS.keySet().forEach(key -> assertThat(report.path(key).isNull()).as(key).isTrue());
        assertThat(report.path(ArApReportProjection.NOTICE).asText()).isEqualTo(DENIED);
        assertThat(report.has("hasArApLedgerEntries")).isFalse();
        assertThat(report.has("arApLedgerEntryCount")).isFalse();
    }

    private static void assertBalances(JsonNode report, boolean visible) {
        assertThat(report.isObject()).isTrue();
        if (visible) {
            AMOUNTS.forEach((key, amount) ->
                    assertThat(report.path(key).isNumber()).as(key).isTrue());
            AMOUNTS.forEach((key, amount) ->
                    assertThat(report.path(key).decimalValue()).as(key).isEqualByComparingTo(amount));
            assertThat(report.has(ArApReportProjection.NOTICE)).isFalse();
        } else {
            AMOUNTS.keySet().forEach(key -> assertThat(report.has(key)).as(key).isFalse());
            assertThat(report.path(ArApReportProjection.NOTICE).asText()).isEqualTo(DENIED);
        }
    }

    private static String workbookText(byte[] bytes) throws Exception {
        var file = Files.createTempFile("arap-report-", ".xlsx");
        try {
            Files.write(file, bytes);
            var text = new StringBuilder();
            var cells = new DataFormatter(Locale.ROOT);
            try (var workbook = WorkbookFactory.create(file.toFile(), null, true)) {
                for (var row : workbook.getSheetAt(0)) {
                    for (var cell : row) {
                        text.append(cells.formatCellValue(cell)).append('\n');
                    }
                }
            }
            assertThat(text).isNotEmpty();
            return text.toString();
        } finally {
            Files.delete(file);
        }
    }
}
