package com.cretas.aims.ai.tool.impl.workdesk;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolPriceViewTestSupport;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.finance.report.BalanceSheetDTO;
import com.cretas.aims.dto.finance.report.CashFlowDTO;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import com.cretas.aims.dto.skill.SkillContext;
import com.cretas.aims.dto.skill.SkillDefinition;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.execution.ToolPermissionChain;
import com.cretas.aims.service.finance.BalanceSheetService;
import com.cretas.aims.service.finance.CashFlowService;
import com.cretas.aims.service.finance.IncomeStatementService;
import com.cretas.aims.service.finance.VoucherReportScope;
import com.cretas.aims.service.finance.VoucherRowScopeContext;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.skill.impl.SkillExecutorImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * SEC-INCOME-ROWSCOPE: 三表 AI 工具按执行者的凭证行级范围生成, 与 web 报表同一份判定。
 * 走工具真实入口 {@code execute(ToolCall, context)} 和并行 Skill, 判定用真实 {@link BusinessRowScope};
 * 断言落在「报表生成那一刻, 当前线程上生效的制单人范围」。真库合计见 FinanceStatementChatRowScopePostgresContractTest。
 */
@DisplayName("三表 AI 工具: 按执行者的凭证行级范围, 身份拿不到就拒绝")
class FinanceStatementToolRowScopeContractTest {

    private static final String FACTORY = "F-ROWSCOPE";
    private static final long CLERK = 56L;
    private static final long BOSS = 1L;
    private static final String WHOLE_FACTORY = "WHOLE_FACTORY";

    private final ObjectMapper mapper = new ObjectMapper();
    private final DataScopeResolver resolver = mock(DataScopeResolver.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final BusinessRowScope rowScope = new BusinessRowScope(resolver, jdbc);
    /** 每次报表生成时线程上的范围: 受限 = 制单人列表, 全厂 = {@link #WHOLE_FACTORY}。 */
    private final List<Object> scopes = Collections.synchronizedList(new ArrayList<>());
    private IncomeStatementDTO income = incomeOf("1000", "300");
    private RuntimeException failure;
    private IncomeStatementQueryTool incomeTool;
    private Map<String, AbstractBusinessTool> tools;

    @BeforeEach
    void setUp() {
        VoucherReportScope scope = new VoucherReportScope(rowScope);
        // 出纳 CLERK: 工厂配了 finance_manager = 仅本人; BOSS: 全厂
        DataScopeContext clerk = user(CLERK, "finance_manager", DataScope.SELF);
        DataScopeContext boss = user(BOSS, "factory_super_admin", DataScope.ALL);
        when(resolver.resolve(CLERK)).thenReturn(clerk);
        when(resolver.resolve(BOSS)).thenReturn(boss);
        when(resolver.resolveCreatedByChain(clerk)).thenReturn(List.of(CLERK));
        when(jdbc.queryForObject(anyString(), eq(Long.class), eq(FACTORY), eq("finance_manager"))).thenReturn(1L);

        IncomeStatementService incomes = mock(IncomeStatementService.class);
        when(incomes.generate(anyString(), anyInt(), anyInt(), anyInt(), anyInt())).thenAnswer(c -> record(income.toBuilder()
                .startYear(c.getArgument(1)).startMonth(c.getArgument(2))
                .endYear(c.getArgument(3)).endMonth(c.getArgument(4)).build()));
        BalanceSheetService balances = mock(BalanceSheetService.class);
        when(balances.generate(anyString(), anyInt(), anyInt())).thenAnswer(c -> record(BalanceSheetDTO.builder()
                .factoryId(c.getArgument(0)).year(c.getArgument(1)).month(c.getArgument(2))
                .assets(List.of()).liabilities(List.of()).equity(List.of()).totalAssets(BigDecimal.ZERO)
                .totalLiabilities(BigDecimal.ZERO).totalEquity(BigDecimal.ZERO).build()));
        CashFlowService cashFlows = mock(CashFlowService.class);
        when(cashFlows.generate(anyString(), anyInt(), anyInt(), anyInt(), anyInt())).thenAnswer(c -> record(
                CashFlowDTO.builder().operatingActivities(List.of()).investingActivities(List.of())
                        .factoryId(c.getArgument(0)).startYear(c.getArgument(1)).startMonth(c.getArgument(2))
                        .endYear(c.getArgument(3)).endMonth(c.getArgument(4))
                        .financingActivities(List.of()).operatingNetCashFlow(BigDecimal.ZERO)
                        .investingNetCashFlow(BigDecimal.ZERO).financingNetCashFlow(BigDecimal.ZERO)
                        .netIncreaseInCash(BigDecimal.ZERO).beginningCash(BigDecimal.ZERO).endingCash(BigDecimal.ZERO)
                        .build()));

        incomeTool = new IncomeStatementQueryTool();
        ReflectionTestUtils.setField(incomeTool, "incomeStatementService", incomes);
        BalanceSheetQueryTool balanceTool = new BalanceSheetQueryTool();
        ReflectionTestUtils.setField(balanceTool, "balanceSheetService", balances);
        CashflowStatementQueryTool cashTool = new CashflowStatementQueryTool();
        ReflectionTestUtils.setField(cashTool, "cashFlowService", cashFlows);
        tools = new LinkedHashMap<>();
        for (AbstractBusinessTool tool : List.of(incomeTool, balanceTool, cashTool)) {
            ReflectionTestUtils.setField(tool, "objectMapper", mapper);
            ReflectionTestUtils.setField(tool, "voucherReportScope", scope);
            com.cretas.aims.service.finance.VoucherReportScopeTestSupport.callerCanViewAmounts(tool);
            ToolPriceViewTestSupport.callerSeesAllAmounts(tool);
            tools.put(tool.getToolName(), tool);
        }
    }

    @AfterEach
    void nothingLeaksToTheNextRequest() {
        RequestContextHolder.resetRequestAttributes();
        assertThat(VoucherRowScopeContext.currentCreators()).as("范围不许泄到下一次请求").isNull();
        assertThat(VoucherRowScopeContext.current()).isNull();
    }

    @Test
    @DisplayName("受限账号: 三张表都只按本人范围生成 (请求线程 / 流式工作线程), 全厂账号看全厂")
    void everyStatementIsGeneratedInTheCallersScope() throws Exception {
        for (AbstractBusinessTool tool : tools.values()) {
            scopes.clear();
            bindRequest(CLERK, "finance_manager");
            assertSuccess(call(tool, "{}", context(CLERK, "finance_manager")));
            RequestContextHolder.resetRequestAttributes();
            assertThat(scopes).as(tool.getToolName() + " 请求线程").containsExactly(List.of(CLERK));

            scopes.clear();
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor(CLERK, "finance_manager"))) {
                assertSuccess(call(tool, "{}", context(CLERK, "finance_manager")));
            }
            assertThat(scopes).as(tool.getToolName() + " 流式工作线程").containsExactly(List.of(CLERK));

            scopes.clear();
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor(BOSS, "factory_super_admin"))) {
                JsonNode data = assertSuccess(call(tool, "{}", context(BOSS, "factory_super_admin")));
                assertThat(data.at("/data/scopeApplied").asBoolean(true)).isFalse();
                assertThat(data.at("/data/scopeLabel").asText()).isEqualTo("全工厂凭证报表");
            }
            assertThat(scopes).as(tool.getToolName() + " 全厂").containsExactly(WHOLE_FACTORY);
        }
    }

    @Test
    @DisplayName("模型参数里写别人的 userId / 角色不改变范围 (MCP 等入口参数原样进工具)")
    void toolArgumentsCannotChooseTheIdentity() throws Exception {
        for (AbstractBusinessTool tool : tools.values()) {
            scopes.clear();
            assertSuccess(call(tool, "{\"userId\":1,\"user_id\":1,\"userRole\":\"factory_super_admin\"}",
                    context(CLERK, "finance_manager")));
            assertThat(scopes).as(tool.getToolName()).containsExactly(List.of(CLERK));
        }
    }

    @Test
    @DisplayName("身份拿不到 / 对不上 / 范围算不出 ⇒ 拒绝, 报表根本不生成")
    void withoutAProvableIdentityNothingIsGenerated() throws Exception {
        assertThatThrownBy(() -> rowScope.creatorIdsForExecution(FACTORY, null, "finance_manager"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(401));
        for (AbstractBusinessTool tool : tools.values()) {
            String name = tool.getToolName();
            Map<String, Object> anonymous = context(null, "finance_manager");
            assertRefused(name + " 没有 userId", call(tool, "{}", anonymous), 401);
            assertRefused(name + " 参数里的 userId 不能顶替", call(tool, "{\"userId\":1}", anonymous), 401);
            assertRefused(name + " 查无此人", call(tool, "{}", context(404L, "finance_manager")), 403);
            assertRefused(name + " 平台账号 id 撞上工厂用户", call(tool, "{}", context(BOSS, "super_admin")), 403);
            assertRefused(name + " 没有角色", call(tool, "{}", context(CLERK, null)), 403);

            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor(CLERK, "finance_manager"))) {
                assertRefused(name + " 上下文 userId 与登录账号不一致",
                        call(tool, "{}", context(BOSS, "factory_super_admin")), 403);
            }
            try (var ignored = AuthenticatedActor.trustedAsyncScope(new AuthenticatedActor(
                    AuthenticatedActorType.FACTORY_USER, CLERK, "OTHER-FACTORY", "finance_manager"))) {
                assertRefused(name + " 别厂账号", call(tool, "{}", context(CLERK, "finance_manager")), 403);
            }
            bindRequest(null, null);
            when(resolver.resolve(CLERK)).thenReturn(user(CLERK, "operator", DataScope.SELF));
            when(jdbc.queryForObject(anyString(), eq(Long.class), eq(FACTORY), eq("operator")))
                    .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("offline"));
            assertRefused(name + " 范围配置读不到", call(tool, "{}", context(CLERK, "operator")), 503);
            RequestContextHolder.resetRequestAttributes();
            DataScopeContext restored = user(CLERK, "finance_manager", DataScope.SELF);
            when(resolver.resolve(CLERK)).thenReturn(restored);
            when(resolver.resolveCreatedByChain(restored)).thenReturn(List.of(CLERK));
        }
        assertThat(scopes).as("拒绝时报表一次都没生成").isEmpty();
        // 阳性对照: 同一套夹具, 身份齐全就生成
        assertSuccess(call(incomeTool, "{}", context(CLERK, "finance_manager")));
        assertThat(scopes).containsExactly(List.of(CLERK));
    }

    @Test
    @DisplayName("嵌套 / 报表抛错之后, 外层范围原样还原")
    void theOuterScopeIsRestoredAfterNestingAndFailure() throws Exception {
        for (AbstractBusinessTool tool : tools.values()) {
            try (var outer = VoucherRowScopeContext.open(List.of("V1"), List.of(999L))) {
                failure = null;
                assertSuccess(call(tool, "{}", context(CLERK, "finance_manager")));
                assertThat(VoucherRowScopeContext.currentCreators()).containsExactly(999L);
                failure = new IllegalStateException("report blew up");
                assertThat(mapper.readTree(call(tool, "{}", context(CLERK, "finance_manager")))
                        .get("success").asBoolean()).isFalse();
                assertThat(VoucherRowScopeContext.currentCreators()).as(tool.getToolName()).containsExactly(999L);
                assertThat(VoucherRowScopeContext.current()).containsExactly("V1");
            }
            assertThat(VoucherRowScopeContext.currentCreators()).isNull();
            // 没有外层时, 抛错之后也要干净
            call(tool, "{}", context(CLERK, "finance_manager"));
            assertThat(VoucherRowScopeContext.currentCreators()).as(tool.getToolName()).isNull();
            failure = null;
        }
    }

    @Test
    @DisplayName("并行 Skill: 三个工具都在工作线程上按发起人的范围生成; 平台账号不因换线程丢身份")
    void parallelSkillWorkersKeepTheCallersIdentity() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        SkillExecutorImpl executor = skillExecutor(worker);
        try {
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor(CLERK, "finance_manager"))) {
                assertThat(executor.execute(threeStatements(), skillContext(CLERK, "finance_manager")).isSuccess()).isTrue();
            }
            assertThat(scopes).hasSize(3).containsOnly(List.of(CLERK));
            assertWorkerHasNoActor(worker);

            scopes.clear();
            try (var ignored = AuthenticatedActor.trustedAsyncScope(new AuthenticatedActor(
                    AuthenticatedActorType.PLATFORM_ADMIN, CLERK, null, "super_admin"))) {
                executor.execute(threeStatements(), skillContext(CLERK, "super_admin"));
            }
            assertThat(scopes).as("平台账号 id 与工厂用户相同, 按平台身份判, 不按那个工厂用户判")
                    .hasSize(3).containsOnly(WHOLE_FACTORY);
            assertWorkerHasNoActor(worker);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void reusedParallelWorkerClearsTheCallerWhenAToolThrows() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            long workerId = worker.submit(() -> Thread.currentThread().threadId()).get(5, TimeUnit.SECONDS);
            var actor = actor(CLERK, "finance_manager");
            var throwingTool = spy(incomeTool);
            var seen = new java.util.concurrent.atomic.AtomicReference<AuthenticatedActor>();
            doAnswer(invocation -> {
                seen.set(AuthenticatedActor.fromCurrentExecution().orElseThrow());
                throw new IllegalStateException("report execution interrupted");
            }).when(throwingTool).execute(any(ToolCall.class), anyMap());
            tools.put(incomeTool.getToolName(), throwingTool);
            SkillExecutorImpl executor = skillExecutor(worker);
            try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                assertThat(executor.execute(threeStatements(), skillContext(CLERK, "finance_manager")).isSuccess()).isFalse();
            }
            assertThat(seen).hasValue(actor);
            assertWorkerHasNoActor(worker);
            assertThat(worker.submit(() -> Thread.currentThread().threadId()).get(5, TimeUnit.SECONDS))
                    .isEqualTo(workerId);
        } finally {
            worker.shutdownNow();
        }
    }

    private static void assertWorkerHasNoActor(ExecutorService worker) throws Exception {
        assertThat(worker.submit(AuthenticatedActor::fromCurrentExecution).get(5, TimeUnit.SECONDS))
                .as("池线程再次运行任务时没有前一个调用者")
                .isEmpty();
    }

    @Test
    @DisplayName("受限范围内没有数据: 只说自己范围内没有, 最终展示文字也一样; 全厂账号仍说本期没有")
    void anEmptyScopeIsNotReportedAsAnEmptyFactory() throws Exception {
        income = incomeOf("0", "0");
        for (Map.Entry<String, AbstractBusinessTool> entry : tools.entrySet()) {
            JsonNode data = assertSuccess(call(entry.getValue(), "{}", context(CLERK, "finance_manager")));
            String message = data.get("message").asText();
            assertThat(message).contains("当前账号的数据范围内没有").contains("不代表全厂没有数据")
                    .doesNotContain("¥").doesNotContain("请先确认该期间的财务凭证已录入");
            String period = java.time.YearMonth.now().toString();
            assertThat(message).startsWith(period);
            assertThat(shown(entry.getKey(), data)).isEqualTo(message);
            assertThat(data.at("/data/scopeNote").asText()).contains("不等同完整法定报表");
        }
        String factoryWide = assertSuccess(call(incomeTool, "{}", context(BOSS, "factory_super_admin")))
                .get("message").asText();
        assertThat(factoryWide).contains("暂无已过账的利润表数据").doesNotContain("数据范围");
    }

    @Test
    @DisplayName("受限范围内缺成本: 不说全厂没过成本账, 不叫人去补录")
    void missingCostInScopeIsNotReportedAsAFactoryGap() throws Exception {
        income = incomeOf("1000", "0");
        JsonNode data = assertSuccess(call(incomeTool, "{}", context(CLERK, "finance_manager")));
        assertThat(data.get("message").asText()).contains("当前账号的数据范围内").contains("范围外是否有成本凭证不在本次统计内")
                .doesNotContain("请先补录");
        assertThat(shown("income_statement_query", data))
                .contains("当前账号的数据范围内", "营业收入 ¥1,000.00", "范围外是否有成本凭证不在本次统计内")
                .doesNotContain("请先补录", "毛利率 ", "净利率 ");
        assertThat(assertSuccess(call(incomeTool, "{}", context(BOSS, "factory_super_admin"))).get("message").asText())
                .contains("请先补录或同步成本凭证");
    }

    // ---- helpers ----

    private <T> T record(T dto) {
        List<Long> creators = VoucherRowScopeContext.currentCreators();
        scopes.add(creators == null ? WHOLE_FACTORY : creators);
        if (failure != null) {
            throw failure;
        }
        return dto;
    }

    private String shown(String tool, JsonNode data) {
        return new ResultFormatterServiceImpl().format(IntentExecuteResponse.builder()
                .intentCode(tool.toUpperCase(java.util.Locale.ROOT)).intentCategory("ANALYSIS").status("SUCCESS")
                .message(data.get("message").asText()).resultData(mapper.convertValue(data, Map.class)).build());
    }

    private static String call(AbstractBusinessTool tool, String arguments, Map<String, Object> context) throws Exception {
        return tool.execute(ToolCall.of("t", tool.getToolName(), arguments), context);
    }

    private JsonNode assertSuccess(String json) throws Exception {
        JsonNode result = mapper.readTree(json);
        assertThat(result.get("success").asBoolean()).as(json).isTrue();
        return result.get("data");
    }

    private void assertRefused(String why, String json, int code) throws Exception {
        JsonNode result = mapper.readTree(json);
        assertThat(result.get("success").asBoolean()).as(why + " " + json).isFalse();
        assertThat(result.path("errorCode").asInt()).as(why + " " + json).isEqualTo(code);
        assertThat(result.has("data")).as(why).isFalse();
    }

    private static Map<String, Object> context(Long userId, String role) {
        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", FACTORY);
        context.put("userId", userId);
        context.put("userRole", role);
        return context;
    }

    private static DataScopeContext user(long id, String role, DataScope scope) {
        return DataScopeContext.builder().userId(id).factoryId(FACTORY).roleCode(role).scope(scope).build();
    }

    private static AuthenticatedActor actor(long id, String role) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, FACTORY, role);
    }

    private static void bindRequest(Long id, String role) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (id != null) {
            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(id, role));
        }
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    private static IncomeStatementDTO incomeOf(String revenue, String cost) {
        BigDecimal r = new BigDecimal(revenue);
        BigDecimal c = new BigDecimal(cost);
        return IncomeStatementDTO.builder().factoryId(FACTORY).revenues(List.of()).expenses(List.of())
                .costs(c.signum() == 0 ? List.of() : List.of(BalanceSheetDTO.LineItem.builder()
                        .accountCode("6401").accountName("主营业务成本").amount(c).build()))
                .totalRevenue(r).totalCost(c).grossProfit(r.subtract(c)).totalExpense(BigDecimal.ZERO)
                .operatingProfit(r.subtract(c)).incomeTax(BigDecimal.ZERO).netProfit(r.subtract(c))
                .costDataAvailable(c.signum() != 0).build();
    }

    private SkillExecutorImpl skillExecutor(ExecutorService worker) {
        ToolRegistry registry = mock(ToolRegistry.class);
        tools.forEach((name, tool) -> {
            when(registry.getExecutor(name)).thenReturn(Optional.of(tool));
            when(registry.hasExecutor(name)).thenReturn(true);
        });
        when(registry.isToolEnabledForFactory(any(), any())).thenReturn(true);
        DashScopeClient llm = mock(DashScopeClient.class);
        when(llm.chat(any(), any())).thenReturn("{\"execution_order\":\"parallel\",\"tools_to_execute\":[]}");
        SkillExecutorImpl executor = new SkillExecutorImpl(registry, llm, mapper);
        ReflectionTestUtils.setField(executor, "executorService", worker);
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        when(rbac.isAllowed(any(), anyMap())).thenReturn(true);
        FrontlineAiWriteGrantService frontline = mock(FrontlineAiWriteGrantService.class);
        when(frontline.denyReason(any(), any(), any(), any())).thenReturn(Optional.empty());
        ReflectionTestUtils.setField(executor, "toolPermissionChain", new ToolPermissionChain(rbac, frontline));
        ReflectionTestUtils.setField(executor, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(executor, "maxToolsPerSkill", 10);
        ReflectionTestUtils.setField(executor, "toolTimeoutSeconds", 30);
        return executor;
    }

    private SkillDefinition threeStatements() {
        return SkillDefinition.builder().name("row-scope-three-statements").enabled(true)
                .tools(new ArrayList<>(tools.keySet())).build();
    }

    private static SkillContext skillContext(long userId, String role) {
        return SkillContext.builder().factoryId(FACTORY).userId(String.valueOf(userId)).userRole(role)
                .userQuery("三张报表").sessionId("s").extractedParams(new HashMap<>()).build();
    }
}
