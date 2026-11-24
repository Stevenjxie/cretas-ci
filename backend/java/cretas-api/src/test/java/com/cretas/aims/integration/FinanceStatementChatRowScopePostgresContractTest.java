package com.cretas.aims.integration;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolPriceViewTestSupport;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.workdesk.BalanceSheetQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.CashflowStatementQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.IncomeStatementQueryTool;
import com.cretas.aims.controller.finance.FinanceReportController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.AccountRepository;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.VoucherEntryRepository;
import com.cretas.aims.repository.VoucherRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.BalanceSheetService;
import com.cretas.aims.service.finance.CashFlowService;
import com.cretas.aims.service.finance.IncomeStatementService;
import com.cretas.aims.service.finance.ShipmentSkuMarginService;
import com.cretas.aims.service.finance.VoucherReportScope;
import com.cretas.aims.service.finance.VoucherRowScopeContext;
import com.cretas.aims.service.finance.VoucherRowScopeQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-INCOME-ROWSCOPE 真库: 同一期间两个制单人各有凭证。凭 AI 对话 ({@link ToolDispatchService#executeWithTool}
 * → 真工具 → 真报表服务 → 真仓储 SQL) 问三张报表, 与 REST ({@link FinanceReportController}) 同一账号逐字段相等。
 */
@SpringBootTest(classes = FinanceStatementChatRowScopePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
                "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.show-sql=false", "management.endpoint.health.validate-group-membership=false"})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@DisplayName("对话问三张报表: 只看到自己范围内的凭证, 与网页同一账号逐字段一致")
class FinanceStatementChatRowScopePostgresContractTest {

    private static final String SCHEMA = "statement_rowscope_" + UUID.randomUUID().toString().replace("-", "");
    private static final String FACTORY = "F-STATEMENT";
    private static final Set<String> TABLES = Set.of("users", "role_definitions", "vouchers", "voucher_entries", "accounts");
    private static final LocalDate TODAY = LocalDate.now();
    /** 三张表对外给的金额 / 明细 / 口径字段; 不含每次不同的生成时间。 */
    private static final Map<String, List<String>> FIELDS = Map.of(
            "income_statement_query", List.of("revenues", "costs", "expenses", "totalRevenue", "totalCost", "grossProfit",
                    "totalExpense", "operatingProfit", "incomeTax", "netProfit", "scopeApplied", "scopeLabel", "scopeNote"),
            "balance_sheet_query", List.of("assets", "liabilities", "equity", "totalAssets", "totalLiabilities",
                    "totalEquity", "totalLiabilitiesAndEquity", "balanceCheck", "scopeApplied", "scopeLabel", "scopeNote"),
            "cashflow_statement_query", List.of("operatingActivities", "investingActivities", "financingActivities",
                    "operatingNetCashFlow", "investingNetCashFlow", "financingNetCashFlow", "netIncreaseInCash",
                    "beginningCash", "endingCash", "scopeApplied", "scopeLabel", "scopeNote"));

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(UserRepository|RoleDefinitionRepository|VoucherRepository"
            + "|VoucherEntryRepository|AccountRepository)"))
    @Import({BusinessRowScope.class, DataScopeResolver.class, VoucherRowScopeQuery.class, VoucherReportScope.class,
            CashFlowService.class})
    static class Runtime {
        @Bean
        HibernatePropertiesCustomizer narrowSchema() {
            return FactoryShortageConfigPostgresContractTest.Runtime.createOnly(TABLES);
        }
    }

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> pgUrl()
                + "?currentSchema=" + SCHEMA + "&stringtype=unspecified&ApplicationName=cretas_statement_rowscope_test");
        registry.add("spring.datasource.username", FinanceStatementChatRowScopePostgresContractTest::pgUser);
        registry.add("spring.datasource.password", FinanceStatementChatRowScopePostgresContractTest::pgPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void dropPrivateSchema() throws Exception {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private static void schemaSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(pgUrl(), pgUser(), pgPassword());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String pgUser() { return System.getenv("CRETAS_WORKFLOW_PG_USER"); }
    private static String pgPassword() { return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""); }

    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private RoleDefinitionRepository roles;
    @Autowired private VoucherRepository vouchers;
    @Autowired private VoucherEntryRepository entries;
    @Autowired private AccountRepository accounts;
    @Autowired private BusinessRowScope businessRowScope;
    @Autowired private VoucherRowScopeQuery voucherRowScopeQuery;
    @Autowired private VoucherReportScope voucherReportScope;
    @Autowired private CashFlowService cash;

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final ExecutorService sseWorker = Executors.newSingleThreadExecutor();
    private FinanceReportController rest;
    private ToolDispatchService dispatch;
    private ToolCallRedundancyService redundancy;
    private Map<String, AbstractBusinessTool> tools;
    private long clerkA;
    private long clerkB;
    private long clerkNone;
    private long boss;
    private long fullScopeClerk;

    @BeforeEach
    void seed() {
        createSourceTables();
        for (String table : List.of("voucher_entries", "vouchers", "users", "factory_role_data_scopes", "sales_orders")) {
            jdbc.execute("DELETE FROM " + table);
        }
        clerkA = user("clerk-a", "finance_manager");
        clerkB = user("clerk-b", "finance_manager");
        clerkNone = user("clerk-none", "finance_manager");
        boss = user("boss", "factory_super_admin");
        fullScopeClerk = user("factory-wide-clerk", "finance_full");
        jdbc.update("INSERT INTO factory_role_data_scopes VALUES (?, 'finance_manager', 'SELF')", FACTORY);
        jdbc.update("INSERT INTO factory_role_data_scopes VALUES (?, 'finance_full', 'ALL')", FACTORY);
        // 收现 1000 / 成本 300 归 A; 收现 7000 / 成本 2000 归 B (凭证的归属取来源订单的制单人)
        voucher("A", clerkA, "1000", "300");
        voucher("B", clerkB, "7000", "2000");

        AccountingPeriodService periods = mock(AccountingPeriodService.class);
        IncomeStatementService income = new IncomeStatementService(entries, vouchers, accounts);
        BalanceSheetService balance = new BalanceSheetService(entries, vouchers, accounts, periods);
        rest = new FinanceReportController(balance, income, cash, mock(ShipmentSkuMarginService.class));
        ReflectionTestUtils.setField(rest, "businessRowScope", businessRowScope);
        ReflectionTestUtils.setField(rest, "voucherRowScopeQuery", voucherRowScopeQuery);
        var amountAccess = mock(com.cretas.aims.service.finance.StatementAmountAccess.class);
        // Role grants are covered by StatementAmountAccessContractTest; this class isolates the real PG row policy.
        when(amountAccess.canView(org.mockito.ArgumentMatchers.eq(FACTORY), any())).thenReturn(true);
        ReflectionTestUtils.setField(rest, "statementAmountAccess", amountAccess);

        IncomeStatementQueryTool incomeTool = new IncomeStatementQueryTool();
        ReflectionTestUtils.setField(incomeTool, "incomeStatementService", income);
        BalanceSheetQueryTool balanceTool = new BalanceSheetQueryTool();
        ReflectionTestUtils.setField(balanceTool, "balanceSheetService", balance);
        CashflowStatementQueryTool cashTool = new CashflowStatementQueryTool();
        ReflectionTestUtils.setField(cashTool, "cashFlowService", cash);
        tools = Map.of("income_statement_query", incomeTool, "balance_sheet_query", balanceTool,
                "cashflow_statement_query", cashTool);
        tools.values().forEach(tool -> {
            ReflectionTestUtils.setField(tool, "objectMapper", mapper);
            ReflectionTestUtils.setField(tool, "voucherReportScope", voucherReportScope);
            ReflectionTestUtils.setField(tool, "statementAmountAccess", amountAccess);
            ToolPriceViewTestSupport.callerSeesAllAmounts(tool);
        });

        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        redundancy = mock(ToolCallRedundancyService.class);
        dispatch = new ToolDispatchService(registry, mapper, mock(DashScopeClient.class),
                redundancy, mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
    }

    @AfterEach
    void cleanThread() {
        sseWorker.shutdownNow();
        RequestContextHolder.resetRequestAttributes();
        assertThat(VoucherRowScopeContext.currentCreators()).isNull();
    }

    @Test
    @DisplayName("受限账号经对话只看到自己的凭证, 全厂账号看到全部")
    void eachCallerSeesExactlyTheirOwnVouchers() throws Exception {
        assertIncome(ask("income_statement_query", clerkA, "finance_manager"), "1000", "300", "700");
        assertIncome(ask("income_statement_query", clerkB, "finance_manager"), "7000", "2000", "5000");
        assertIncome(ask("income_statement_query", boss, "factory_super_admin"), "8000", "2300", "5700");

        assertThat(amount(ask("balance_sheet_query", clerkA, "finance_manager"), "totalAssets")).isEqualByComparingTo("700");
        assertThat(amount(ask("balance_sheet_query", boss, "factory_super_admin"), "totalAssets")).isEqualByComparingTo("5700");
        assertThat(amount(ask("cashflow_statement_query", clerkA, "finance_manager"), "endingCash")).isEqualByComparingTo("1000");
        assertThat(amount(ask("cashflow_statement_query", boss, "factory_super_admin"), "endingCash")).isEqualByComparingTo("8000");
    }

    @Test
    @DisplayName("对话与 REST 同一账号: 三张表的合计 / 明细 / 口径逐字段相等, 请求线程与流式线程都一样")
    void chatEqualsRestFieldByFieldForEveryCaller() throws Exception {
        for (Map.Entry<Long, String> caller : Map.of(clerkA, "finance_manager", clerkB, "finance_manager",
                boss, "factory_super_admin", fullScopeClerk, "finance_full").entrySet()) {
            for (String tool : FIELDS.keySet()) {
                ObjectNode web = pick(tool, overRest(tool, caller.getKey(), caller.getValue()));
                assertThat(pick(tool, ask(tool, caller.getKey(), caller.getValue())))
                        .as("%s 请求线程 user=%s", tool, caller.getKey()).isEqualTo(web);
                assertThat(pick(tool, askOnSseWorker(tool, caller.getKey(), caller.getValue())))
                        .as("%s 流式线程 user=%s", tool, caller.getKey()).isEqualTo(web);
            }
        }
        // 阴性对照: 两个制单人的 web 结果确实不同, 上面的相等不是两边都空
        assertThat(pick("income_statement_query", overRest("income_statement_query", clerkA, "finance_manager")))
                .isNotEqualTo(pick("income_statement_query", overRest("income_statement_query", clerkB, "finance_manager")));
        for (String tool : FIELDS.keySet()) {
            assertThat(pick(tool, ask(tool, fullScopeClerk, "finance_full")))
                    .as("%s: explicitly full-scope finance account and admin see identical amounts", tool)
                    .isEqualTo(pick(tool, overRest(tool, boss, "factory_super_admin")));
        }
    }

    @Test
    void theSameSessionRecalculatesForCurrentVoucherScope() throws Exception {
        when(redundancy.isRedundant(anyString(), anyString(), anyMap())).thenReturn(true);
        when(redundancy.getCachedResult(anyString(), anyString(), anyMap())).thenReturn(java.util.Optional.of(
                "{\"success\":true,\"message\":\"存量全厂报表缓存\",\"data\":{\"data\":{\"totalRevenue\":8000}}}"));
        when(redundancy.recordToolCall(any())).thenAnswer(invocation -> {
            var call = invocation.getArgument(0, com.cretas.aims.entity.calibration.ToolCallRecord.class);
            call.setId(73L);
            return call;
        });

        for (String tool : FIELDS.keySet()) {
            ObjectNode wholeFactory = pick(tool, ask(tool, boss, "factory_super_admin"));
            ObjectNode restricted = pick(tool, ask(tool, clerkA, "finance_manager"));
            assertThat(restricted).isEqualTo(pick(tool, overRest(tool, clerkA, "finance_manager")))
                    .isNotEqualTo(wholeFactory);
            assertThat(restricted.path("scopeApplied").asBoolean()).isTrue();
        }
        verify(redundancy, times(6)).recordToolCall(any());
        verify(redundancy, never()).isRedundant(anyString(), anyString(), anyMap());
        verify(redundancy, never()).getCachedResult(anyString(), anyString(), anyMap());
        verify(redundancy, never()).cacheResult(anyString(), anyString(), anyMap(), anyString(), anyLong());
    }

    @Test
    @DisplayName("客户端上下文 / 工具参数里写老板的 id, 仍然只看到自己的")
    void aSpoofedIdentityStillSeesOnlyTheCallersVouchers() throws Exception {
        bind(clerkA, "finance_manager");
        IntentExecuteResponse response = dispatch.executeWithTool(tools.get("income_statement_query"), FACTORY,
                IntentExecuteRequest.builder().userInput("本月利润表")
                        .context(new java.util.HashMap<>(Map.of("userId", boss, "userRole", "factory_super_admin"))).build(),
                intent("income_statement_query"), clerkA, "finance_manager", null);
        assertIncome(payload(response), "1000", "300", "700");

        String raw = tools.get("income_statement_query").execute(
                ToolCall.of("t", "income_statement_query", "{\"userId\":" + boss + ",\"userRole\":\"factory_super_admin\"}"),
                Map.of("factoryId", FACTORY, "userId", clerkA, "userRole", "finance_manager"));
        assertIncome(mapper.readTree(raw).at("/data/data"), "1000", "300", "700");
    }

    @Test
    @DisplayName("没有身份 ⇒ 拒绝, 一个金额都不给")
    void withoutIdentityTheChatIsRefused() throws Exception {
        RequestContextHolder.resetRequestAttributes();
        for (String tool : tools.keySet()) {
            IntentExecuteResponse response = dispatch.executeWithTool(tools.get(tool), FACTORY,
                    IntentExecuteRequest.builder().userInput("本月报表").build(), intent(tool), null, "finance_manager", null);
            assertThat(response.getStatus()).as(tool).isNotEqualTo("SUCCESS");
            assertThat(mapper.writeValueAsString(response.getResultData())).as(tool).doesNotContain("total", "1000", "8000");
        }
    }

    @Test
    @DisplayName("范围内一张凭证都没有: 说自己范围内没有, 不说全厂没有; 全厂同期是有数的")
    void anEmptyScopeSaysSo() throws Exception {
        for (String tool : tools.keySet()) {
            bind(clerkNone, "finance_manager");
            IntentExecuteResponse response = dispatch.executeWithTool(tools.get(tool), FACTORY,
                    IntentExecuteRequest.builder().userInput("本月报表").build(), intent(tool), clerkNone, "finance_manager", null);
            assertThat(response.getMessage()).as(tool).contains("当前账号的数据范围内没有").contains("不代表全厂没有数据");
        }
        assertIncome(ask("income_statement_query", boss, "factory_super_admin"), "8000", "2300", "5700");
    }

    // ---- helpers ----

    private JsonNode ask(String tool, long userId, String role) throws Exception {
        bind(userId, role);
        try {
            return run(tool, userId, role);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    /** 与 SseStreamingService#executeStream 同样: 工作线程上没有请求, 只带捕获下来的已认证主体。 */
    private JsonNode askOnSseWorker(String tool, long userId, String role) throws Exception {
        return sseWorker.submit(() -> {
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor(userId, role))) {
                assertThat(RequestContextHolder.getRequestAttributes()).isNull();
                return run(tool, userId, role);
            }
        }).get();
    }

    private JsonNode run(String tool, long userId, String role) throws Exception {
        return payload(dispatch.executeWithTool(tools.get(tool), FACTORY,
                IntentExecuteRequest.builder().userInput("本月报表").build(), intent(tool), userId, role, null));
    }

    private JsonNode payload(IntentExecuteResponse response) throws Exception {
        assertThat(response.getStatus()).as(response.getMessage()).isEqualTo("SUCCESS");
        return mapper.readTree(mapper.writeValueAsString(response.getResultData())).get("data");
    }

    private JsonNode overRest(String tool, long userId, String role) throws Exception {
        bind(userId, role);
        try {
            int year = TODAY.getYear();
            int month = TODAY.getMonthValue();
            Object dto = switch (tool) {
                case "income_statement_query" -> rest.incomeStatement(FACTORY, year, month, year, month).getBody().getData();
                case "balance_sheet_query" -> rest.balanceSheet(FACTORY, year, month).getBody().getData();
                default -> rest.cashFlow(FACTORY, year, month, year, month).getBody().getData();
            };
            return mapper.readTree(mapper.writeValueAsString(dto));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private ObjectNode pick(String tool, JsonNode source) {
        ObjectNode picked = mapper.createObjectNode();
        for (String field : FIELDS.get(tool)) {
            assertThat(source.has(field)).as(tool + "." + field).isTrue();
            picked.set(field, source.get(field));
        }
        return picked;
    }

    private static void assertIncome(JsonNode data, String revenue, String cost, String profit) {
        assertThat(amount(data, "totalRevenue")).isEqualByComparingTo(revenue);
        assertThat(amount(data, "totalCost")).isEqualByComparingTo(cost);
        assertThat(amount(data, "netProfit")).isEqualByComparingTo(profit);
    }

    private static BigDecimal amount(JsonNode data, String field) {
        return new BigDecimal(data.get(field).asText());
    }

    private static AIIntentConfig intent(String tool) {
        return AIIntentConfig.builder().intentCode(tool.toUpperCase(java.util.Locale.ROOT)).intentCategory("ANALYSIS")
                .intentName("报表").toolName(tool).build();
    }

    private static AuthenticatedActor actor(long id, String role) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, FACTORY, role);
    }

    private static void bind(long id, String role) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(id, role));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private long user(String name, String role) {
        com.cretas.aims.entity.User user = new com.cretas.aims.entity.User();
        user.setFactoryId(FACTORY);
        user.setUsername(name);
        user.setPasswordHash("unused-test-fixture");
        user.setRoleCode(role);
        return users.saveAndFlush(user).getId();
    }

    private void voucher(String id, long owner, String cash, String cost) {
        jdbc.update("INSERT INTO sales_orders(id,factory_id,created_by) VALUES (?,?,?)", "SO-" + id, FACTORY, owner);
        jdbc.update("INSERT INTO vouchers(id,factory_id,voucher_number,voucher_type,voucher_date,source_business_type,"
                        + "source_business_id,total_debit,total_credit,status,created_by,created_at,updated_at) "
                        + "VALUES (?,?,?,'SALES_RECEIPT',?,'SALES_ORDER',?,?,?,'POSTED',?,now(),now())",
                "V-" + id, FACTORY, "N-" + id, TODAY, "SO-" + id, new BigDecimal(cash).add(new BigDecimal(cost)),
                new BigDecimal(cash).add(new BigDecimal(cost)), boss);
        entry(id, 1, "1002", "银行存款", cash, "0");
        entry(id, 2, "6001", "主营业务收入", "0", cash);
        entry(id, 3, "6401", "主营业务成本", cost, "0");
        entry(id, 4, "1405", "库存商品", "0", cost);
    }

    private void entry(String id, int line, String code, String name, String debit, String credit) {
        jdbc.update("INSERT INTO voucher_entries(id,voucher_id,line_no,subject_code,subject_name,debit,credit,created_at,updated_at) "
                + "VALUES (?,?,?,?,?,?,?,now(),now())", "E-" + id + line, "V-" + id, line, code, name,
                new BigDecimal(debit), new BigDecimal(credit));
    }

    /** 归属 SQL 引用的来源表: 只建它用到的列, 与 VoucherLedgerScopePostgresContractTest 同样。 */
    private void createSourceTables() {
        for (String ddl : List.of(
                "factory_role_data_scopes(factory_id varchar, role_code varchar, data_scope varchar)",
                "sales_orders(id varchar PRIMARY KEY, factory_id varchar, created_by bigint, deleted_at timestamp)",
                "purchase_orders(id varchar PRIMARY KEY, factory_id varchar, created_by bigint, deleted_at timestamp)",
                "sales_delivery_records(id varchar PRIMARY KEY, factory_id varchar, sales_order_id varchar, deleted_at timestamp)",
                "purchase_receive_records(id varchar PRIMARY KEY, factory_id varchar, purchase_order_id varchar, deleted_at timestamp)",
                "return_orders(id varchar PRIMARY KEY, factory_id varchar, return_type varchar, source_order_id varchar, "
                        + "created_by bigint, deleted_at timestamp, counterparty_id varchar)",
                "payment_requests(id varchar PRIMARY KEY, factory_id varchar, return_order_id varchar, sales_order_id varchar, "
                        + "source_type varchar, purchase_order_id varchar, customer_id varchar, deleted_at timestamp)",
                "internal_transfers(id varchar PRIMARY KEY, source_factory_id varchar, target_factory_id varchar, "
                        + "requested_by bigint, deleted_at timestamp)",
                "production_plans(id varchar PRIMARY KEY, factory_id varchar, created_by bigint, deleted_at timestamp)",
                "ar_ap_transactions(id varchar PRIMARY KEY, factory_id varchar, sales_order_id varchar, purchase_order_id varchar, "
                        + "source_type varchar, source_id varchar, operated_by bigint, deleted_at timestamp, "
                        + "transaction_type varchar, counterparty_type varchar, counterparty_id varchar)",
                "ar_ap_payment_allocations(id varchar PRIMARY KEY, factory_id varchar, payment_transaction_id varchar, "
                        + "payable_transaction_id varchar, deleted_at timestamp)")) {
            jdbc.execute("CREATE TABLE IF NOT EXISTS " + ddl);
        }
    }
}
