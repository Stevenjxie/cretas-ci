package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.TimeRangeFilter;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.workdesk.BalanceSheetQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.CashflowStatementQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.IncomeStatementQueryTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.finance.report.BalanceSheetDTO;
import com.cretas.aims.dto.finance.report.CashFlowDTO;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import com.cretas.aims.controller.AIPublicDemoController;
import com.cretas.aims.config.ColloquialMappings;
import com.cretas.aims.config.TimeNormalizationRules;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.auth.UserMenuPermission;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.auth.UserMenuPermissionRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.IntentExecutorService;
import com.cretas.aims.service.LinUCBService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.execution.IntentTurnSharedStepsEntryParityContractTest.Entry;
import com.cretas.aims.service.execution.IntentTurnSharedStepsEntryParityContractTest.Harness;
import com.cretas.aims.service.finance.BalanceSheetService;
import com.cretas.aims.service.finance.CashFlowService;
import com.cretas.aims.service.finance.IncomeStatementService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.cretas.aims.service.finance.VoucherReportScope;
import com.cretas.aims.service.finance.VoucherReportScopeTestSupport;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.QueryPreprocessorServiceImpl;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.platform.PlatformEmployeeModulePermissions;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.cretas.aims.utils.SecurityUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FinanceStatementReplyContractTest {
    private static final String FACTORY = "F006";
    private static final long FINANCE = 11L;
    private static final BigDecimal ASSETS = new BigDecimal("123456.78");
    private static final Map<String, BigDecimal> CASH_AMOUNTS = Map.of(
            "operatingNetCashFlow", ASSETS, "investingNetCashFlow", new BigDecimal("-2222.31"),
            "financingNetCashFlow", new BigDecimal("3333.42"), "netIncreaseInCash", new BigDecimal("124567.89"));
    private static final Pattern CURRENCY = Pattern.compile("¥(-?[0-9][0-9,]*(?:\\.[0-9]+)?)");
    private static final Pattern PERCENT = Pattern.compile("(-?[0-9]+(?:\\.[0-9]+)?)%");
    private static final List<String> MONEY_KEYS = List.of("totalAssets", "totalLiabilities", "totalEquity",
            "currentAssets", "accountsPayable", "totalRevenue", "totalCost", "grossProfit", "operatingProfit",
            "netProfit", "totalExpense", "incomeTax", "operatingInflow", "operatingOutflow", "investingInflow",
            "financingInflow", "netCashFlow", "operatingNetCashFlow", "investingNetCashFlow",
            "financingNetCashFlow", "netIncreaseInCash", "beginningCash", "endingCash");

    private enum Caller {
        OWNER(10L, "factory_super_admin", true),
        FINANCE_MANAGER(FINANCE, "finance_manager", true),
        CASHIER(12L, "cashier", false),
        PROCUREMENT(13L, "procurement_manager", false),
        DISPATCHER(14L, "dispatcher", true),
        FACTORY_PLATFORM_ROLE(15L, "platform_admin", true),
        ROW_SCOPED(16L, "finance_manager", true),
        NULL_VIEWER(FINANCE, "finance_manager", false),
        ROW_NULL_VIEWER(16L, "finance_manager", false),
        PERSONAL_FINANCE(17L, "viewer", false),
        RESTRICTED_CASHIER(18L, "cashier", false);

        final long userId;
        final String role;
        final boolean seesPrices;

        Caller(long userId, String role, boolean seesPrices) {
            this.userId = userId;
            this.role = role;
            this.seesPrices = seesPrices;
        }

        Long viewer() {
            return this == NULL_VIEWER || this == ROW_NULL_VIEWER ? null : userId;
        }

        boolean rowScoped() {
            return this == ROW_SCOPED || this == ROW_NULL_VIEWER || this == RESTRICTED_CASHIER;
        }


    }

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final ResultFormatterServiceImpl formatter = new ResultFormatterServiceImpl();
    private final UserRepository users = mock(UserRepository.class);
    private ToolDispatchService dispatcher;
    private StatementAmountAccess amountAccess;
    private final IntentPermissionGate intentGate = new IntentPermissionGate();
    private final PriceFieldResponseAdvice priceView = new PriceFieldResponseAdvice();

    @BeforeEach
    void setUp() {
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        for (Caller caller : Caller.values()) {
            when(users.findById(caller.userId)).thenReturn(Optional.of(user(caller.userId, caller.role)));
            when(users.findByIdAndFactoryId(caller.userId, FACTORY)).thenReturn(Optional.of(user(caller.userId, caller.role)));
        }
        FactoryModuleConfig config = new FactoryModuleConfig();
        config.setFactoryId(FACTORY);
        config.setRoleModuleOverride(Map.of("cashier", Map.of("finance", "rw"),
                "procurement_manager", Map.of("finance", "r"), "dispatcher", Map.of("finance", "r"),
                "viewer", Map.of("finance", "-")));
        FactoryModuleConfigRepository factoryConfig =
                (FactoryModuleConfigRepository) ReflectionTestUtils.getField(permissions, "factoryConfigRepo");
        when(factoryConfig.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(config));
        ReflectionTestUtils.setField(priceView, "permissionService", permissions);
        ReflectionTestUtils.setField(priceView, "userRepository", users);
        ReflectionTestUtils.setField(priceView, "objectMapper", mapper);
        ReflectionTestUtils.setField(formatter, "priceView", priceView);
        UserMenuPermissionRepository grants = mock(UserMenuPermissionRepository.class);
        when(grants.findByFactoryIdAndUserId(FACTORY, String.valueOf(Caller.PERSONAL_FINANCE.userId)))
                .thenReturn(List.of(financeGrant("read", UserMenuPermission.GrantType.GRANT),
                        financeGrant("write", UserMenuPermission.GrantType.REVOKE)));
        ReflectionTestUtils.setField(permissions, "employeeModulePermissions",
                new PlatformEmployeeModulePermissions(grants, users, null, null));
        assertThat(permissions.hasPermission(user(Caller.PERSONAL_FINANCE.userId, "viewer"), "finance:read")).isTrue();
        assertThat(permissions.hasPermission(user(Caller.PERSONAL_FINANCE.userId, "viewer"), "finance:read_write")).isFalse();
        assertThat(priceView.showsSpec(Caller.PERSONAL_FINANCE.userId, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)).isFalse();

        amountAccess = new StatementAmountAccess(permissions, users);
        ReflectionTestUtils.setField(formatter, "statementAmountAccess", amountAccess);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(new AuthenticatedActor(
                AuthenticatedActorType.FACTORY_USER, Caller.PROCUREMENT.userId, FACTORY, Caller.PROCUREMENT.role))) {
            assertThat(priceView.showsSpec(Caller.PROCUREMENT.userId, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)).isTrue();
        }
        assertThat(amountAccess.canView(FACTORY, Caller.PROCUREMENT.userId)).isFalse();
        assertThat(amountAccess.canView(FACTORY, Caller.DISPATCHER.userId)).isTrue();

        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ReflectionTestUtils.setField(intentGate, "rbacGuard", guard);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        dispatcher = new ToolDispatchService(registry, mapper, mock(DashScopeClient.class),
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        org.springframework.test.util.ReflectionTestUtils.setField(dispatcher, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
        ReflectionTestUtils.setField(dispatcher, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(dispatcher, "toolRbacEnforcer", enforcer);
        ReflectionTestUtils.setField(dispatcher, "priceUserRepository", users);
        ReflectionTestUtils.setField(dispatcher, "pricePermissionService", permissions);
    }

    private static UserMenuPermission financeGrant(String action, UserMenuPermission.GrantType type) {
        UserMenuPermission row = new UserMenuPermission();
        row.setMenuCode("platform.module.finance." + action);
        row.setGrantType(type);
        row.setGrantedBy("PLATFORM_ADMIN:1");
        return row;
    }

    @AfterEach
    void clearPriceScope() {
        PriceSensitiveContext.clear();
    }

    static Stream<Arguments> exitsAndViewers() {
        return Stream.of(Entry.values()).flatMap(entry ->
                Stream.of(Caller.values()).map(caller -> Arguments.of(entry, caller)));
    }

    @ParameterizedTest
    @MethodSource("exitsAndViewers")
    void statementAmountsComeOnlyFromTheFinalVisibleData(Entry entry, Caller caller) throws Exception {
        checkStatement(entry, caller, balanceTool(ASSETS, true), "{\"year\":2026,\"month\":5}", "totalAssets");
        checkStatement(entry, caller, positiveIncomeTool(),
                "{\"startYear\":2026,\"startMonth\":5}", "totalRevenue");
        checkStatement(entry, caller, cashTool(ASSETS), "{\"startYear\":2026,\"startMonth\":5,\"endMonth\":6}",
                "operatingNetCashFlow");
    }

    private void checkStatement(Entry entry, Caller caller, AbstractBusinessTool tool, String args,
                                String amountKey) throws Exception {
        PriceSensitiveContext.clear();
        IntentExecuteResponse result;
        if (caller.viewer() == null) {
            IntentExecuteResponse toolReply = execute(tool, args, caller);
            assertThat(toolReply.getStatus()).as("tool execution: %s", toolReply.getMessage()).isEqualTo("SUCCESS");
            assertThat(toolReply.getMessage()).contains(ASSETS.toPlainString());
            if (tool instanceof IncomeStatementQueryTool) {
                assertThat(PriceSensitiveContext.approvedKeys(toolReply.getResultData())).contains("totalRevenue");
            }
            result = replyAtExit(entry, caller, toolReply);
        } else {
            bindTool(tool, caller);
            String name = tool.getToolName();
            String code = statementIntent(name).getIntentCode();
            Harness harness = statementHarness(entry, code, name);
            harness.dispatcher = dispatcher;
            when(harness.toolRegistry.getExecutor(name)).thenReturn(Optional.of(tool));
            result = sendAtEntry(harness, actualRequest(code, args), caller,
                    entry == Entry.SSE ? new ResultEmitter() : null);
        }
        assertThat(result.getFormattedText()).contains("2026-05").doesNotEndWith(" / ");
        if (tool instanceof CashflowStatementQueryTool) {
            assertThat(result.getFormattedText()).contains("2026-05 至 2026-06");
        }
        if (!caller.seesPrices) {
            assertNoAmounts(result);
            assertThat(visibleData(result).path("scopeApplied").asBoolean()).isEqualTo(caller.rowScoped());
            return;
        }
        JsonNode data = visibleData(result);
        assertThat(data.path("scopeApplied").asBoolean()).isEqualTo(caller.rowScoped());
        assertThat(data.path(amountKey).decimalValue()).as("%s %s masked field", caller, amountKey)
                .isEqualByComparingTo(ASSETS);
        if (tool instanceof CashflowStatementQueryTool) {
            CASH_AMOUNTS.forEach((key, amount) ->
                    assertThat(data.path(key).decimalValue()).as(key).isEqualByComparingTo(amount));
            assertThat(result.getFormattedText()).contains("经营净额 ¥123,456.78", "投资净额 ¥-2,222.31",
                    "筹资净额 ¥3,333.42", "现金净增加 ¥124,567.89");
        }
        if (tool instanceof BalanceSheetQueryTool) {
            assertThat(result.getFormattedText()).contains("借贷不平衡", "期间未结账");
        }
        assertThat(amountsIn(result.getFormattedText())).anyMatch(n -> n.compareTo(ASSETS) == 0);
        if (tool instanceof IncomeStatementQueryTool) {
            assertThat(result.getFormattedText()).containsPattern("净利率 19(?:\\.0+)?%");
            assertThat(data.path("netMarginPercent").decimalValue()).isEqualByComparingTo("19.00");
        }
        assertAmountSubset(result);
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void balanceEmptyZeroAndNullRemainDistinct(Entry entry) throws Exception {
        for (BigDecimal total : new BigDecimal[]{null, BigDecimal.ZERO}) {
            IntentExecuteResponse empty = execute(balanceTool(total, false), "{\"year\":2026,\"month\":5}",
                    Caller.FINANCE_MANAGER);
            assertThat(empty.getMessage()).isEqualTo("2026-05 暂无资产负债表数据。");
            IntentExecuteResponse result = replyAtExit(entry, Caller.FINANCE_MANAGER, empty);
            assertThat(result.getFormattedText()).isEqualTo("2026-05 暂无资产负债表数据。");
            assertThat(visibleData(result).path("noPostedData").asBoolean()).isTrue();
            assertAmountSubset(result);
        }
        IntentExecuteResponse rowlessNonzero = execute(balanceTool(ASSETS, false), "{\"year\":2026,\"month\":5}",
                Caller.FINANCE_MANAGER);
        IntentExecuteResponse nonzeroResult = replyAtExit(entry, Caller.FINANCE_MANAGER, rowlessNonzero);
        assertThat(visibleData(nonzeroResult).has("noPostedData")).isFalse();
        assertThat(nonzeroResult.getFormattedText()).contains("总资产 ¥123,456.78").doesNotContain("暂无");
        assertAmountSubset(nonzeroResult);
        for (BigDecimal total : new BigDecimal[]{null, BigDecimal.ZERO}) {
            IntentExecuteResponse withRow = execute(balanceTool(total, true), "{\"year\":2026,\"month\":5}",
                    Caller.FINANCE_MANAGER);
            IntentExecuteResponse result = replyAtExit(entry, Caller.FINANCE_MANAGER, withRow);
            assertThat(visibleData(result).has("noPostedData")).isFalse();
            assertThat(result.getFormattedText()).contains("总负债 ¥0.00", "所有者权益 ¥0.00")
                    .doesNotContain("暂无", "¥null").doesNotEndWith(" / ");
            assertThat(result.getFormattedText().contains("总资产 ¥0.00")).isEqualTo(total != null);
            assertAmountSubset(result);
        }
    }

    static Stream<Arguments> emptyStatementsAtExits() {
        return Stream.of(Entry.values()).flatMap(entry -> Stream.of(
                        "INCOME_STATEMENT_QUERY", "BALANCE_SHEET_QUERY", "CASHFLOW_STATEMENT_QUERY")
                .flatMap(code -> Stream.of(false, true).map(empty -> Arguments.of(entry, code, empty))));
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void postedDataMarkerDistinguishesEmptyIncomeFromZeroAmounts(Entry entry) throws Exception {
        var empty = IncomeStatementDTO.builder().factoryId(FACTORY)
                .startYear(2026).startMonth(5).endYear(2026).endMonth(5)
                .totalRevenue(BigDecimal.ZERO).totalCost(BigDecimal.ZERO).totalExpense(BigDecimal.ZERO)
                .netProfit(BigDecimal.ZERO).build();
        IntentExecuteResponse reply = execute(incomeTool(empty), "{\"startYear\":2026,\"startMonth\":5}", Caller.FINANCE_MANAGER);
        assertThat(reply.getMessage()).contains("暂无已过账的利润表数据");
        IntentExecuteResponse result = replyAtExit(entry, Caller.FINANCE_MANAGER, reply);
        assertThat(visibleData(result).path("noPostedData").asBoolean()).isTrue();
        assertThat(visibleData(result).path("totalRevenue").decimalValue()).isEqualByComparingTo("0");
        assertThat(result.getFormattedText()).contains("2026-05", "暂无利润表数据").doesNotContain("¥");
        assertAmountSubset(result);
        var rows = List.of(BalanceSheetDTO.LineItem.builder().amount(ASSETS).build(),
                BalanceSheetDTO.LineItem.builder().amount(ASSETS.negate()).build());
        for (var posted : List.of(empty.toBuilder().revenues(rows).build(),
                empty.toBuilder().costs(rows).build(), empty.toBuilder().expenses(rows).build())) {
            var postedReply = execute(incomeTool(posted), "{\"startYear\":2026,\"startMonth\":5}", Caller.FINANCE_MANAGER);
            var answer = replyAtExit(entry, Caller.FINANCE_MANAGER, postedReply);
            assertThat(visibleData(answer).has("noPostedData")).isFalse();
            assertThat(answer.getFormattedText()).contains("2026-05 利润表", "营业收入 ¥0.00").doesNotContain("暂无");
        }
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void cashflowRequiresEmptyActivitiesAndZeroBalancesAndTotals(Entry entry) throws Exception {
        var zero = CashFlowDTO.builder().factoryId(FACTORY).startYear(2026).startMonth(5).endYear(2026).endMonth(6)
                .beginningCash(BigDecimal.ZERO).endingCash(BigDecimal.ZERO).operatingNetCashFlow(BigDecimal.ZERO)
                .investingNetCashFlow(BigDecimal.ZERO).financingNetCashFlow(BigDecimal.ZERO).netIncreaseInCash(BigDecimal.ZERO).build();
        var activity = List.of(CashFlowDTO.Activity.builder().inflow(ASSETS).outflow(ASSETS).netAmount(BigDecimal.ZERO).build());
        for (var report : List.of(zero, zero.toBuilder().operatingActivities(activity).build(),
                zero.toBuilder().investingActivities(activity).build(), zero.toBuilder().financingActivities(activity).build(),
                zero.toBuilder().beginningCash(ASSETS).build(), zero.toBuilder().endingCash(ASSETS).build(),
                zero.toBuilder().operatingNetCashFlow(ASSETS).build(), zero.toBuilder().investingNetCashFlow(ASSETS).build(),
                zero.toBuilder().financingNetCashFlow(ASSETS).build(), zero.toBuilder().netIncreaseInCash(ASSETS).build())) {
            var tool = cashTool(ASSETS);
            var service = (CashFlowService) ReflectionTestUtils.getField(tool, "cashFlowService");
            when(service.generate(FACTORY, 2026, 5, 2026, 6)).thenReturn(report);
            var raw = execute(tool, "{\"startYear\":2026,\"startMonth\":5,\"endMonth\":6}", Caller.FINANCE_MANAGER);
            var answer = replyAtExit(entry, Caller.FINANCE_MANAGER, raw);
            assertThat(visibleData(answer).has("noPostedData")).isEqualTo(report == zero);
            assertThat(answer.getFormattedText()).contains(report == zero ? "2026-05 至 2026-06 暂无现金流量表数据。" : "经营净额 ¥");
        }
    }

    @ParameterizedTest
    @MethodSource("emptyStatementsAtExits")
    void shortEmptyRepliesSurviveBothFallbacks(Entry entry, String code, boolean noPostedData) throws Exception {
        String staleMessage = "报表原始正文包含金额 ¥987654.32，最终格式化回复不得采用该原始正文。";
        IntentExecuteResponse reply = IntentExecuteResponse.builder().status("SUCCESS")
                .intentCode(code).intentCategory("ANALYSIS").message(staleMessage)
                .resultData(Map.of("data", Map.of("factoryId", FACTORY, "noPostedData", noPostedData))).build();
        IntentExecuteResponse result = replyAtExit(entry, noPostedData ? Caller.FINANCE_MANAGER : Caller.NULL_VIEWER, reply);

        String name = switch (code) {
            case "INCOME_STATEMENT_QUERY" -> "利润表";
            case "BALANCE_SHEET_QUERY" -> "资产负债表";
            default -> "现金流量表";
        };
        assertThat(result.getFormattedText()).isEqualTo(noPostedData
                ? "本期 暂无" + name + "数据。"
                : "本期 " + name + "：按当前账号权限不显示金额。");
        assertAmountSubset(result);
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void taxOnlyIncomeOverridesLegacyEmptyMarker(Entry entry) throws Exception {
        IncomeStatementQueryTool tool = incomeTool(IncomeStatementDTO.builder().factoryId(FACTORY)
                .startYear(2026).startMonth(5).endYear(2026).endMonth(5)
                .totalRevenue(BigDecimal.ZERO).totalCost(BigDecimal.ZERO).totalExpense(BigDecimal.ZERO)
                .incomeTax(new BigDecimal("75.25")).netProfit(new BigDecimal("-75.25")).build());
        IntentExecuteResponse reply = execute(tool, "{\"startYear\":2026,\"startMonth\":5}", Caller.FINANCE_MANAGER);
        assertThat(visibleData(reply).path("noPostedData").asBoolean()).isFalse();
        IntentExecuteResponse result = replyAtExit(entry, Caller.FINANCE_MANAGER, reply);
        assertThat(result.getFormattedText()).contains("净利润 ¥-75.25").doesNotContain("暂无", "净利率");
        assertThat(mapper.valueToTree(result.getResultData()).path("message").asText())
                .contains("净利润 ¥-75.25").doesNotContain("暂无", "净利率");
        assertAmountSubset(result);

        @SuppressWarnings("unchecked")
        Map<String, Object> facts = mapper.convertValue(visibleData(result), Map.class);
        facts.put("noPostedData", true);
        result.setResultData(Map.of("data", facts, "message", "旧工具文案：暂无已过账的利润表数据"));
        var legacy = replyAtExit(entry, Caller.FINANCE_MANAGER, result);
        assertThat(legacy.getFormattedText()).contains("净利润 ¥-75.25").doesNotContain("暂无", "净利率");
        assertAmountSubset(legacy);
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void monthEndMismatchShowsRequestedAndActualReportPeriod(Entry entry) throws Exception {
        var tool = balanceTool(ASSETS, true);
        bindTool(tool, Caller.FINANCE_MANAGER);
        var arguments = Map.of("year", 2026, "month", 5, "startDate", "2026-01-01", "endDate", "2026-01-14",
                TimeRangeFilter.SAID, "2026-01-01~2026-01-14");
        String raw = tool.execute(ToolCall.of("statement-period", tool.getToolName(), mapper.writeValueAsString(arguments)),
                Map.of("factoryId", FACTORY, "userId", FINANCE, "userRole", "finance_manager"));
        IntentExecuteResponse reply = dispatcher.parseToolResultToResponse(raw, statementIntent(tool.getToolName()));
        assertThat(TimeRangeFilter.notAppliedNotice(reply.getResultData())).contains("2026-01-01", "2026-01-14");
        IntentExecuteResponse result = replyAtExit(entry, Caller.FINANCE_MANAGER, reply);
        assertThat(result.getFormattedText()).doesNotContain("不能按时间筛选")
                .contains("按月末取数", "2026-01-01", "2026-01-14", "2026-05-31", "2026-05 资产负债表");
        assertThat(result.getMessage()).isEqualTo(result.getFormattedText());
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void declaredStatementCapabilitiesUseTheRequestedMonths(Entry entry) throws Exception {
        ReflectionTestUtils.setField(dispatcher, "queryPreprocessorService",
                new QueryPreprocessorServiceImpl(new TimeNormalizationRules(), new ColloquialMappings(),
                        null, null, mapper, null, null));
        dispatcher = spy(dispatcher);
        doReturn(Map.of("month", 1, "endMonth", 1, "startYear", 2025)).when(dispatcher)
                .extractParametersWithLLM(eq(FACTORY), anyString(), any(), any());
        assertStatementPeriod(entry, positiveIncomeTool(), "查询2026年5月的利润表", "2026-05-01 至 2026-05-31");
        assertStatementPeriod(entry, cashTool(ASSETS), "查询2026年5月至2026年6月的现金流量表", "2026-05-01 至 2026-06-30");
        assertStatementPeriod(entry, cashTool(ASSETS), "查询2026年5月至6月的现金流量表", "2026-05-01 至 2026-06-30");
        assertStatementPeriod(entry, balanceTool(ASSETS, true), "查询2026-04-01至2026-05-31的资产负债表", "2026-05-31 至 2026-05-31");
    }

    @Test
    void malformedAndReversedAbsolutePeriodsDoNotExecuteAStatement() {
        var tool = balanceTool(ASSETS, true);
        bindTool(tool, Caller.FINANCE_MANAGER);
        var intent = statementIntent(tool.getToolName());
        for (String question : List.of("查询2026年13月的资产负债表", "查询2026年6月至2026年5月的资产负债表")) {
            var request = IntentExecuteRequest.builder().intentCode(intent.getIntentCode()).userInput(question).build();
            var reply = dispatcher.executeWithTool(tool, FACTORY, request, intent, FINANCE, "finance_manager", null);
            assertThat(reply.getStatus()).isEqualTo("FAILED");
            assertThat(reply.getMessage()).contains("报表期间无效");
        }
        verifyNoInteractions(ReflectionTestUtils.getField(tool, "balanceSheetService"));
    }

    @Test
    void invalidIncomePeriodCarriesAnInternalAuditCodeBeforeToolInvocation() throws Exception {
        var tool = positiveIncomeTool();
        bindTool(tool, Caller.FINANCE_MANAGER);
        var intent = statementIntent(tool.getToolName());
        var request = IntentExecuteRequest.builder().intentCode(intent.getIntentCode())
                .userInput("查询2026年13月的利润表").build();
        var reply = dispatcher.executeWithTool(tool, FACTORY, request, intent, FINANCE, "finance_manager", null);
        assertThat(reply.getStatus()).isEqualTo("FAILED");
        assertThat(reply.getAuditFailureCode()).isEqualTo("period.invalid");
        assertThat(mapper.writeValueAsString(reply)).doesNotContain("auditFailureCode", "period.invalid");
        verifyNoInteractions(ReflectionTestUtils.getField(tool, "incomeStatementService"));
    }

    private void assertStatementPeriod(Entry entry, AbstractBusinessTool tool, String question, String appliedPeriod)
            throws Exception {
        bindTool(tool, Caller.FINANCE_MANAGER);
        var intent = statementIntent(tool.getToolName());
        var request = IntentExecuteRequest.builder().intentCode(intent.getIntentCode()).userInput(question).build();
        var reply = dispatcher.executeWithTool(tool, FACTORY, request, intent, FINANCE, "finance_manager", null);
        assertThat(reply.getStatus()).as(reply.getMessage()).isEqualTo("SUCCESS");
        assertThat(TimeRangeFilter.appliedLabel(reply.getResultData())).isEqualTo(appliedPeriod);
        assertThat(replyAtExit(entry, Caller.FINANCE_MANAGER, reply).getFormattedText())
                .doesNotContain("不能按时间筛选", "按整月取数", "按月末取数");
    }

    @Test
    void publicDemoReformatsAnAlreadyApprovedResultForTheAnonymousViewer() throws Exception {
        IntentExecuteResponse approved = execute(positiveIncomeTool(), "{\"startYear\":2026,\"startMonth\":5}",
                Caller.FINANCE_MANAGER);
        assertThat(PriceSensitiveContext.approvedKeys(approved.getResultData())).contains("totalRevenue");
        formatter.formatAndSet(approved, FINANCE);
        assertThat(approved.getFormattedText()).contains("营业收入 ¥123,456.78", "毛利率");

        AIIntentService recognizer = mock(AIIntentService.class);
        AIIntentConfig intent = statementIntent("income_statement_query");
        when(recognizer.recognizeIntentWithConfidence(anyString(), eq("F_DEMO"), eq(1), anyLong(),
                eq("viewer"), anyString())).thenReturn(IntentMatchResult.builder().bestMatch(intent)
                        .matchMethod(IntentMatchResult.MatchMethod.KEYWORD).confidence(0.99).build());
        IntentExecutorService executor = mock(IntentExecutorService.class);
        when(executor.execute(eq("F_DEMO"), any(IntentExecuteRequest.class), anyLong(), eq("viewer")))
                .thenReturn(approved);
        AIPublicDemoController controller = new AIPublicDemoController(recognizer, executor, formatter,
                mock(LinUCBService.class));
        var request = new AIPublicDemoController.DemoExecuteRequest();
        request.setUserInput("查看利润表");
        var http = new MockHttpServletRequest();
        http.setRemoteAddr("127.0.0.1");
        var body = controller.executeDemo(request, http).getBody();
        assertThat(body).isNotNull();
        assertThat(body.getData()).isSameAs(approved);
        assertNoAmounts(body.getData());
    }

    @Test
    void missingViewerRecordCannotUseExecutorApproval() throws Exception {
        IntentExecuteResponse approved = execute(positiveIncomeTool(), "{\"startYear\":2026,\"startMonth\":5}",
                Caller.FINANCE_MANAGER);
        assertThat(PriceSensitiveContext.approvedKeys(approved.getResultData())).contains("totalRevenue");
        formatter.formatAndSet(approved, 999L);
        assertNoAmounts(approved);
    }

    @Test
    void typedPlatformAndFactoryCashierSharingIdUseTheirOwnAmountPermissions() throws Exception {
        long sharedId = Caller.CASHIER.userId;
        AuthenticatedActor platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN,
                sharedId, null, "super_admin");
        AuthenticatedActor cashier = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,
                sharedId, FACTORY, Caller.CASHIER.role);
        String args = "{\"startYear\":2026,\"startMonth\":5}";
        var approved = execute(positiveIncomeTool(), args, Caller.FINANCE_MANAGER);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(platform)) {
            formatter.formatAndSet(approved, sharedId);
            assertThat(approved.getFormattedText()).contains("营业收入 ¥123,456.78").containsPattern("净利率 19(?:\\.0+)?%");
        }
        try (var ignored = AuthenticatedActor.trustedAsyncScope(cashier)) {
            formatter.formatAndSet(approved, sharedId);
            assertNoAmounts(approved);
        }
    }

    @Test
    void threeToolsAuthorizeTrustedPlatformWithoutLookingUpCollidingFactoryUser() throws Exception {
        long sharedId = Caller.CASHIER.userId;
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, sharedId, null, "super_admin");
        var context = Map.<String, Object>of("factoryId", FACTORY, "userId", sharedId, "userRole", "super_admin");
        var params = Map.of("year", 2026, "month", 5, "startYear", 2026, "startMonth", 5, "endMonth", 6);
        clearInvocations(users);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(platform)) {
            for (AbstractBusinessTool tool : List.of(balanceTool(ASSETS, true), cashTool(ASSETS), positiveIncomeTool())) {
                bindTool(tool, Caller.CASHIER);
                ReflectionTestUtils.setField(tool, "voucherReportScope", new VoucherReportScope(new BusinessRowScope(null, null)));
                var actualParams = new java.util.HashMap<String, Object>(params);
                if (tool instanceof IncomeStatementQueryTool) actualParams.put("endMonth", 5);
                String raw = tool.execute(ToolCall.of("statement-platform", tool.getToolName(),
                        mapper.writeValueAsString(actualParams)), context);
                JsonNode envelope = mapper.readTree(raw);
                assertThat(envelope.path("success").asBoolean()).as(raw).isTrue();
                assertThat(envelope.at("/data/data").has("amountsHidden")).isFalse();
                assertThat(envelope.at("/data/message").asText()).contains(ASSETS.toPlainString());
            }
        }
        var platformWithoutBypass = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, FINANCE, null, "auditor");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(platformWithoutBypass)) {
            assertThat(amountAccess.canView(FACTORY, FINANCE)).isFalse();
        }
        verifyNoInteractions(users);
    }

    static Stream<Arguments> foreignExits() {
        return Stream.of(Entry.values()).flatMap(entry ->
                Stream.of("en-US", "it-IT").map(locale -> Arguments.of(entry, locale)));
    }

    @ParameterizedTest
    @MethodSource("foreignExits")
    void foreignFallbackCannotRecoverCashAmountsDeniedByStatementGate(Entry entry, String locale) throws Exception {
        String args = "{\"startYear\":2026,\"startMonth\":5,\"endMonth\":6}";
        CashflowStatementQueryTool tool = cashTool(ASSETS);
        IntentExecuteResponse raw = execute(tool, args, Caller.FINANCE_MANAGER);
        assertThat(raw.getStatus()).isEqualTo("SUCCESS");
        JsonNode masked = mapper.valueToTree(priceView.maskedViewFor(raw.getResultData(), Caller.CASHIER.userId));
        CASH_AMOUNTS.forEach((key, amount) ->
                assertThat(masked.path("data").path(key).decimalValue()).as(key).isEqualByComparingTo(amount));
        DashScopeClient llm = mock(DashScopeClient.class);
        var summarizer = spy(new WorkdeskOutputSummarizer(llm, mapper));
        ReflectionTestUtils.setField(summarizer, "enabled", true);
        String name = tool.getToolName();
        String code = statementIntent(name).getIntentCode();
        Harness harness = statementHarness(entry, code, name);
        harness.dispatcher = spy(dispatcher);
        harness.workdeskSummarizer = summarizer;
        doAnswer(call -> {
            IntentExecuteResponse response = (IntentExecuteResponse) call.callRealMethod();
            response.setMetadata(Map.of("readNotices", List.of(Map.of("text", "按当前筛选条件查询财务报表。"))));
            return response;
        }).when(harness.dispatcher).executeWithTool(any(), eq(FACTORY), any(), any(), any(), any(), any());
        when(harness.toolRegistry.getExecutor(name)).thenReturn(Optional.of(tool));
        try (var ignored = RequestLocaleContext.bind(locale)) {
            IntentExecuteResponse result = sendAtEntry(harness, actualRequest(code, args), Caller.CASHIER,
                    entry == Entry.SSE ? new ResultEmitter() : null);
            verify(summarizer).apply(any(IntentExecuteResponse.class), eq(FACTORY));
            verifyNoInteractions(llm);
            assertThat(visibleData(result).path("actionHint").asText()).contains("type=cashflow");
            assertThat(visibleData(result).path("amountsHidden").asBoolean()).isTrue();
            CASH_AMOUNTS.keySet().forEach(key -> assertThat(visibleData(result).has(key)).as(key).isFalse());
            assertThat(result.getFormattedText()).isEqualTo(locale.equals("en-US")
                    ? "2026-05 – 2026-06 Cash flow statement: The amounts are hidden by the permissions for this account."
                    : "2026-05 – 2026-06 Rendiconto finanziario: Gli importi non sono visibili con le autorizzazioni di questo account.");
            assertThat(result.getMessage()).isEqualTo(result.getFormattedText());
        }
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void postedRevenueKeepsTheMissingCostWarning(Entry entry) throws Exception {
        IncomeStatementQueryTool tool = incomeTool(IncomeStatementDTO.builder().factoryId(FACTORY)
                .startYear(2026).startMonth(5).endYear(2026).endMonth(5).totalRevenue(ASSETS)
                .grossMarginStatus(IncomeStatementDTO.GrossMarginStatus.MISSING_COST_DATA).build());
        IntentExecuteResponse reply = execute(tool, "{\"startYear\":2026,\"startMonth\":5}", Caller.ROW_SCOPED);
        IntentExecuteResponse result = replyAtExit(entry, Caller.ROW_SCOPED, reply);
        assertThat(result.getFormattedText()).contains("当前账号的数据范围内", "营业收入 ¥123,456.78",
                "缺少已过账成本，无法计算利润和毛利率");
        assertAmountSubset(result);
    }

    private void assertNoAmounts(IntentExecuteResponse result) {
        assertThat(result.getFormattedText()).contains("按当前账号权限不显示金额").doesNotContain("暂无", "¥", "%");
        assertThat(result.getMessage()).isEqualTo(result.getFormattedText());
        JsonNode envelope = mapper.valueToTree(result.getResultData());
        assertThat(envelope.path("message").asText()).isEqualTo(result.getMessage());
        JsonNode data = envelope.path("data");
        assertThat(data.path("amountsHidden").asBoolean()).isTrue();
        assertThat(data.path("scopeApplied").isBoolean()).isTrue();
        assertThat(data.path("scopeLabel").asText()).isNotBlank();
        assertThat(data.path("scopeNote").asText()).isNotBlank();
        assertThat(data.path("actionHint").asText()).startsWith("/finance/three-statements?");
        if ("BALANCE_SHEET_QUERY".equals(result.getIntentCode())) {
            assertThat(data.path("year").asInt()).isEqualTo(2026);
            assertThat(data.path("month").asInt()).isEqualTo(5);
        } else {
            assertThat(data.path("startYear").asInt()).isEqualTo(2026);
            assertThat(data.path("startMonth").asInt()).isEqualTo(5);
            assertThat(data.path("endYear").asInt()).isEqualTo(2026);
            assertThat(data.path("endMonth").asInt()).isEqualTo(
                    "CASHFLOW_STATEMENT_QUERY".equals(result.getIntentCode()) ? 6 : 5);
        }
        if ("INCOME_STATEMENT_QUERY".equals(result.getIntentCode())) {
            assertThat(data.path("marginHidden").asBoolean()).isTrue();
        }
        assertThat(data.fieldNames()).toIterable().allMatch(List.of("factoryId", "year", "month",
                "startYear", "startMonth", "endYear", "endMonth", "periodStatus", "scopeApplied", "scopeLabel",
                "scopeNote", "actionHint", "amountsHidden", "marginHidden")::contains);
        assertThat(envelope.toString()).doesNotContain("123456.78", "123,456.78", "2222.31", "3333.42",
                "124567.89", "34567.89", "23456.78", "987654.32");
    }

    private IntentExecuteResponse replyAtExit(Entry entry, Caller caller, IntentExecuteResponse reply) throws Exception {
        String code = reply.getIntentCode();
        String tool = code.toLowerCase(java.util.Locale.ROOT);
        Harness harness = statementHarness(entry, code, tool);
        harness.toolReturns(reply);
        ResultEmitter wire = entry == Entry.SSE ? new ResultEmitter() : null;
        if (entry == Entry.ORDINARY && caller.viewer() == null) {
            // A missing viewer is only meaningful for an already executed result.
            IntentExecutionOrchestrator ordinary = harness.ordinary();
            boolean masked = ReflectionTestUtils.invokeMethod(ordinary, "applyCallerPriceView", reply, null);
            ReflectionTestUtils.invokeMethod(ordinary, "applyResultFormatting", reply, null);
            ReflectionTestUtils.invokeMethod(ordinary, "applyFormattedTextFallback", FACTORY, reply, masked);
            return reply;
        }
        if (entry == Entry.SSE && caller.viewer() == null) {
            // SSE rejects a missing principal at admission. Exercise its real successful-result
            // finalizer directly for the distinct case of a missing viewer on an existing result.
            SseStreamingService sse = harness.sse();
            try {
                doCallRealMethod().when(sse).sendSseEvent(wire, "result", reply);
                ReflectionTestUtils.invokeMethod(sse, "applySharedResultSteps",
                        reply, statementIntent(tool), tool, FACTORY, null);
                sse.sendSseEvent(wire, "result", reply);
                return wire.readResult();
            } finally {
                sse.destroy();
            }
        }
        IntentExecuteResponse result = sendAtEntry(harness, actualRequest(code, "{}"), caller, wire);
        assertThat(harness.executedIntents).containsExactly(code);
        return result;
    }

    private Harness statementHarness(Entry entry, String code, String tool) {
        Harness harness = new Harness(entry);
        harness.formatter = formatter;
        harness.priceView = priceView;
        harness.permissionGate = intentGate;
        AIIntentConfig intent = harness.intent(code, "财务报表", tool, "LOW", ToolExecutor.AccessMode.READ);
        intent.setIntentCategory("ANALYSIS");
        intent.setRequiredPermission("finance:read,finance:read_write");
        return harness;
    }

    private IntentExecuteResponse sendAtEntry(Harness harness, IntentExecuteRequest request, Caller caller,
                                             ResultEmitter wire) throws Exception {
        AuthenticatedActor actor = null;
        if (caller.viewer() != null) {
            actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, caller.userId, FACTORY, caller.role);
        }
        try (var ignored = SecurityUtils.trustedUserIdScope(caller.viewer())) {
            IntentExecuteResponse result = harness.send(request, caller.viewer(), caller.role, actor, wire);
            assertThat(result.getStatus()).as("entry: %s", result.getMessage()).isEqualTo("SUCCESS");
            return wire == null ? result : wire.readResult();
        } finally {
            if (harness.sse != null) harness.sse.destroy();
        }
    }

    private final class ResultEmitter extends SseEmitter {
        private final List<String> resultPayloads = new ArrayList<>();

        @Override
        public void send(SseEventBuilder builder) {
            var event = builder.build();
            if (event.stream().anyMatch(item -> String.valueOf(item.getData()).contains("event:result\n"))) {
                event.stream().map(SseEmitter.DataWithMediaType::getData)
                        .filter(item -> item instanceof String s && s.startsWith("{"))
                        .map(String.class::cast).forEach(resultPayloads::add);
            }
        }

        IntentExecuteResponse readResult() throws Exception {
            assertThat(resultPayloads).hasSize(1);
            return mapper.readValue(resultPayloads.getFirst(), IntentExecuteResponse.class);
        }
    }

    private JsonNode visibleData(IntentExecuteResponse response) {
        return mapper.valueToTree(response.getResultData()).path("data");
    }

    private static List<BigDecimal> amountsIn(String text) {
        return numericMatches(CURRENCY, text);
    }

    private static List<BigDecimal> numericMatches(Pattern pattern, String text) {
        return pattern.matcher(text).results()
                .map(match -> new BigDecimal(match.group(1).replace(",", ""))).toList();
    }

    private void assertAmountSubset(IntentExecuteResponse response) {
        assertThat(response.getFormattedText()).isNotBlank();
        assertThat(response.getMessage()).isEqualTo(response.getFormattedText());
        JsonNode data = visibleData(response);
        List<BigDecimal> visible = MONEY_KEYS.stream().map(data::path)
                .filter(JsonNode::isNumber).map(JsonNode::decimalValue).toList();
        assertThat(amountsIn(response.getFormattedText())).allSatisfy(amount ->
                assertThat(visible).as("visible data for %s", response.getFormattedText())
                        .anyMatch(n -> n.compareTo(amount) == 0));
        List<BigDecimal> ratios = Stream.of(data.path("grossMarginPercent"), data.path("netMarginPercent"))
                .filter(JsonNode::isNumber).map(JsonNode::decimalValue).toList();
        assertThat(numericMatches(PERCENT, response.getFormattedText())).allSatisfy(ratio ->
                assertThat(ratios).anyMatch(n -> n.compareTo(ratio) == 0));
    }

    private IncomeStatementQueryTool incomeTool(IncomeStatementDTO dto) {
        IncomeStatementQueryTool tool = new IncomeStatementQueryTool();
        IncomeStatementService service = mock(IncomeStatementService.class);
        when(service.generate(FACTORY, 2026, 5, 2026, 5)).thenReturn(dto);
        ReflectionTestUtils.setField(tool, "incomeStatementService", service);
        return tool;
    }

    private IncomeStatementQueryTool positiveIncomeTool() {
        return incomeTool(IncomeStatementDTO.builder().factoryId(FACTORY)
                .startYear(2026).startMonth(5).endYear(2026).endMonth(5)
                .totalRevenue(ASSETS).totalCost(BigDecimal.ONE).totalExpense(BigDecimal.ZERO)
                .grossProfit(new BigDecimal("34567.89")).netProfit(new BigDecimal("23456.78"))
                .grossMarginStatus(IncomeStatementDTO.GrossMarginStatus.CALCULABLE).build());
    }

    private CashflowStatementQueryTool cashTool(BigDecimal amount) {
        CashflowStatementQueryTool tool = new CashflowStatementQueryTool();
        CashFlowService service = mock(CashFlowService.class);
        when(service.generate(FACTORY, 2026, 5, 2026, 6)).thenReturn(CashFlowDTO.builder().factoryId(FACTORY)
                .startYear(2026).startMonth(5).endYear(2026).endMonth(6)
                .operatingNetCashFlow(amount).investingNetCashFlow(CASH_AMOUNTS.get("investingNetCashFlow"))
                .financingNetCashFlow(CASH_AMOUNTS.get("financingNetCashFlow"))
                .netIncreaseInCash(CASH_AMOUNTS.get("netIncreaseInCash")).endingCash(amount).build());
        ReflectionTestUtils.setField(tool, "cashFlowService", service);
        return tool;
    }

    private BalanceSheetQueryTool balanceTool(BigDecimal assets, boolean hasRow) {
        BalanceSheetQueryTool tool = new BalanceSheetQueryTool();
        BalanceSheetService service = mock(BalanceSheetService.class);
        List<BalanceSheetDTO.LineItem> rows = hasRow
                ? List.of(BalanceSheetDTO.LineItem.builder().accountCode("1001").amount(assets).build()) : List.of();
        when(service.generate(FACTORY, 2026, 5)).thenReturn(BalanceSheetDTO.builder()
                .factoryId(FACTORY).year(2026).month(5).assets(rows).liabilities(List.of()).equity(List.of())
                .totalAssets(assets).totalLiabilities(BigDecimal.ZERO).totalEquity(BigDecimal.ZERO)
                .balanceCheck(!hasRow).build());
        ReflectionTestUtils.setField(tool, "balanceSheetService", service);
        return tool;
    }

    private IntentExecuteResponse execute(AbstractBusinessTool tool, String arguments, Caller caller) throws Exception {
        bindTool(tool, caller);
        AIIntentConfig intent = statementIntent(tool.getToolName());
        return dispatcher.executeWithTool(tool, FACTORY, actualRequest(intent.getIntentCode(), arguments),
                intent, caller.userId, caller.role, null);
    }

    private IntentExecuteRequest actualRequest(String code, String arguments) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> filters = mapper.readValue(arguments, Map.class);
        return IntentExecuteRequest.builder().intentCode(code).userInput("查询财务报表").context(filters).build();
    }

    private void bindTool(AbstractBusinessTool tool, Caller caller) {
        if (caller.rowScoped()) {
            BusinessRowScope scope = mock(BusinessRowScope.class);
            when(scope.creatorIdsForExecution(FACTORY, caller.userId, caller.role)).thenReturn(List.of(caller.userId));
            ReflectionTestUtils.setField(tool, "voucherReportScope", new VoucherReportScope(scope));
        } else {
            VoucherReportScopeTestSupport.callerSeesWholeFactory(tool);
        }
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", priceView);
        ReflectionTestUtils.setField(tool, "statementAmountAccess", amountAccess);
    }

    private static AIIntentConfig statementIntent(String toolName) {
        return AIIntentConfig.builder().intentCode(toolName.toUpperCase(java.util.Locale.ROOT))
                .intentCategory("ANALYSIS").toolName(toolName).sensitivityLevel("LOW").build();
    }

    private static User user(long id, String role) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        return user;
    }
}
