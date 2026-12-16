package com.cretas.aims.ai.tool.impl.workdesk;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.controller.finance.FinanceReportController;
import com.cretas.aims.dto.finance.report.BalanceSheetDTO;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.finance.IncomeStatementService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 利润表 AI 工具的毛利 / 毛利率 / 金额可见性与 web 利润表同一判定 (#1788 漏网: 只读号拿到 grossMarginPercent / netMarginPercent)。
 * 三表金额查看权限由工厂配置，财务只读也可获授。
 *
 * <p>走工具真实入口 {@code execute(ToolCall, context)} 及财务报表控制器，
 * 校验工具原始结果和经 {@code maskedViewFor} 投影的结果。
 */
@DisplayName("利润表 AI 工具: 毛利率与金额按三表权限授权")
class IncomeStatementQueryToolPriceVisibilityContractTest {

    private static final long USER_ID = 1L;
    private static final Set<String> VIEWER = Set.of("finance:read", "production:read");
    private static final Set<String> STATEMENT_VIEW_FINANCE_READ = Set.of("finance:read",
            PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION);
    private static final Set<String> FINANCE_RW_LEGACY_PRICE_ONLY = Set.of("finance:read", "finance:read_write",
            "procurement:price:view");
    private static final Set<String> FINANCE_MANAGER = Set.of("finance:read", "finance:read_write",
            "procurement:price:view", PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION);

    /** 金额 / 毛利 / 利润及由它们算出的比率: 无权限时一个都不许出现在结果里。 */
    private static final List<String> MONEY_AND_RATE_KEYS = List.of(
            "revenues", "costs", "expenses", "totalRevenue", "totalCost", "grossProfit", "totalExpense",
            "operatingProfit", "incomeTax", "netProfit", "grossMarginPercent", "netMarginPercent");

    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void priceContextMustNotLeak() {
        com.cretas.aims.security.PriceSensitiveContext.clear();
    }

    private record Views(StatementAmountAccess access, PriceFieldResponseAdvice fallback) {}

    private static Views viewsFor(Set<String> held) {
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.hasPermission(any(User.class), anyString()))
                .thenAnswer(call -> held.contains(call.<String>getArgument(1)));
        when(permissions.hasConfiguredPermission(any(User.class), anyString(), any()))
                .thenAnswer(call -> held.contains(call.<String>getArgument(1)));
        UserRepository users = mock(UserRepository.class);
        User u = new User();
        u.setId(USER_ID);
        u.setFactoryId("F1");
        u.setRoleCode("whatever_role_name_is_not_the_criterion");
        when(users.findById(USER_ID)).thenReturn(Optional.of(u));
        when(users.findByIdAndFactoryId(USER_ID, "F1")).thenReturn(Optional.of(u));
        PriceFieldResponseAdvice advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);
        ReflectionTestUtils.setField(advice, "objectMapper", new ObjectMapper().findAndRegisterModules()
                .registerModule(new PriceSensitiveJacksonConfig().priceSensitiveJacksonModule()));
        return new Views(new StatementAmountAccess(permissions, users), advice);
    }

    /** 收入 100000 / 成本 60000 / 毛利 40000 (毛利率 40.00%) / 净利润 25000 (净利率 25.00%)。 */
    private static IncomeStatementService service() {
        IncomeStatementDTO dto = IncomeStatementDTO.builder()
                .factoryId("F1").startYear(2026).startMonth(11).endYear(2026).endMonth(11)
                .costDataAvailable(true)
                .grossMarginStatus(IncomeStatementDTO.GrossMarginStatus.CALCULABLE)
                .revenues(List.of()).costs(List.of(BalanceSheetDTO.LineItem.builder()
                        .accountCode("5401").accountName("主营业务成本").amount(new BigDecimal("60000")).build()))
                .expenses(List.of())
                .totalRevenue(new BigDecimal("100000")).totalCost(new BigDecimal("60000"))
                .grossProfit(new BigDecimal("40000")).totalExpense(new BigDecimal("10000"))
                .operatingProfit(new BigDecimal("30000")).incomeTax(new BigDecimal("5000"))
                .netProfit(new BigDecimal("25000")).generatedAt("2026-11-17T10:00:00").build();
        IncomeStatementService s = mock(IncomeStatementService.class);
        when(s.generate(anyString(), anyInt(), anyInt(), anyInt(), anyInt())).thenReturn(dto);
        return s;
    }

    private record Exit(String message, Map<String, Object> raw, Map<String, Object> masked) { }

    @SuppressWarnings("unchecked")
    private Exit run(Set<String> held, IncomeStatementService service) throws Exception {
        Views views = viewsFor(held);
        IncomeStatementQueryTool tool = new IncomeStatementQueryTool();
        ReflectionTestUtils.setField(tool, "incomeStatementService", service);
        com.cretas.aims.service.finance.VoucherReportScopeTestSupport.callerSeesWholeFactory(tool);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "statementAmountAccess", views.access());
        // 与 ToolDispatchService 直调分支同样: 执行期间记录按口径可见的属性, 执行后绑定到结果数据, 再经出口 maskedViewFor
        PriceSensitiveContext.startRecordingVisible();
        String json;
        java.util.Set<String> visibleKeys;
        try {
            json = tool.execute(ToolCall.of("t1", tool.getToolName(), "{\"startYear\":2026,\"startMonth\":11}"),
                    Map.of("factoryId", "F1", "userId", USER_ID));
        } finally {
            visibleKeys = PriceSensitiveContext.stopRecordingVisible();
        }
        JsonNode r = mapper.readTree(json);
        assertTrue(r.get("success").asBoolean(), r.toString());
        Map<String, Object> raw = mapper.convertValue(r.get("data").get("data"), Map.class);
        PriceSensitiveContext.approveKeys(raw, visibleKeys);
        return new Exit(r.get("data").get("message").asText(), raw,
                (Map<String, Object>) views.fallback().maskedViewFor(raw, USER_ID));
    }

    /** Compare the tool against the actual web controller projection. */
    private static boolean webShowsGrossProfit(Set<String> held) {
        var incomes = service();
        when(incomes.generate("F1", 2026, 11, 2026, 11, null)).thenAnswer(
                call -> incomes.generate("F1", 2026, 11, 2026, 11));
        var controller = new FinanceReportController(null, incomes, null,
                mock(com.cretas.aims.service.finance.ShipmentSkuMarginService.class));
        ReflectionTestUtils.setField(controller, "statementAmountAccess", viewsFor(held).access());
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER_ID, "F1", "finance_manager");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            return controller.incomeStatement("F1", 2026, 11, 2026, 11).getBody().getData().getGrossProfit() != null;
        }
    }

    private static void assertNoFigures(String message) {
        for (String figure : List.of("100000", "60000", "40000", "30000", "25000", "40.00", "25.00", "¥", "%")) {
            assertFalse(message.contains(figure), "文字里出现了 " + figure + ": " + message);
        }
    }

    @Test
    @DisplayName("只读号 (财务查看, 无价格查看): 毛利率 / 净利率 / 金额都不出现 (不是 0), 文字也不写, 不查库")
    void viewerWithoutPriceViewGetsNoMarginNoAmounts() throws Exception {
        IncomeStatementService service = service();
        Exit exit = run(VIEWER, service);

        assertEquals("没有查看报表金额的权限", exit.message());
        assertNoFigures(exit.message());
        for (Map<String, Object> data : List.of(exit.raw(), exit.masked())) {
            for (String key : MONEY_AND_RATE_KEYS) {
                assertFalse(data.containsKey(key), key + " 不该出现: " + data);
            }
            assertEquals(Boolean.TRUE, data.get("marginHidden"), data.toString());
            assertEquals(Boolean.TRUE, data.get("amountsHidden"), data.toString());
        }
        verify(service, never()).generate(anyString(), anyInt(), anyInt(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("财务读写和采购价格权限不能代替三表授权")
    void financeReadWriteWithOnlyLegacyPricePermissionGetsNoFigures() throws Exception {
        Exit exit = run(FINANCE_RW_LEGACY_PRICE_ONLY, service());
        assertNoFigures(exit.message());
        for (String key : MONEY_AND_RATE_KEYS) {
            assertFalse(exit.raw().containsKey(key), key + ": " + exit.raw());
        }
    }

    @Test
    @DisplayName("有财务只读和三表金额权限时，金额与毛利率通过后续 Map 投影")
    void statementViewFinanceReadSeesAmountsLikeWeb() throws Exception {
        Exit exit = run(STATEMENT_VIEW_FINANCE_READ, service());

        assertTrue(exit.message().contains("营业收入 ¥100000"), exit.message());
        assertTrue(exit.message().contains("毛利 ¥40000"), exit.message());
        assertTrue(exit.message().contains("净利率 25.00%"), exit.message());
        for (Map<String, Object> data : List.of(exit.raw(), exit.masked())) {
            String where = (data == exit.masked() ? "出口遮挡后: " : "原始结果: ") + data;
            for (String key : List.of("totalRevenue", "grossProfit", "netProfit", "grossMarginPercent")) {
                org.junit.jupiter.api.Assertions.assertNotNull(data.get(key), key + " 被剥掉了 —— " + where);
            }
            assertEquals(0, new BigDecimal(String.valueOf(data.get("totalRevenue"))).compareTo(new BigDecimal("100000")), where);
            assertEquals(0, new BigDecimal(String.valueOf(data.get("grossProfit"))).compareTo(new BigDecimal("40000")), where);
            assertEquals(0, new BigDecimal(String.valueOf(data.get("netProfit"))).compareTo(new BigDecimal("25000")), where);
            assertEquals(0, new BigDecimal(String.valueOf(data.get("grossMarginPercent"))).compareTo(new BigDecimal("40.00")), where);
            Object costLine = ((Map<?, ?>) ((List<?>) data.get("costs")).get(0)).get("amount");
            assertEquals(0, new BigDecimal(String.valueOf(costLine)).compareTo(new BigDecimal("60000")), where);
            assertFalse(data.containsKey("marginHidden") || data.containsKey("amountsHidden"), where);
        }
    }

    @Test
    @DisplayName("web 对照: 同一账号 web 利润表上毛利在不在, AI 就给不给 (只读号不给, 价格查看给)")
    void aiFollowsWebForEachAccount() throws Exception {
        for (Set<String> held : List.of(VIEWER, STATEMENT_VIEW_FINANCE_READ, FINANCE_RW_LEGACY_PRICE_ONLY, FINANCE_MANAGER)) {
            PriceSensitiveContext.clear();
            boolean web = webShowsGrossProfit(held);
            Exit exit = run(held, service());
            assertEquals(web, exit.masked().get("grossProfit") != null, held + " web=" + web + " ai=" + exit.masked());
            assertEquals(web, exit.message().contains("毛利 ¥40000"), held + ": " + exit.message());
        }
        assertFalse(webShowsGrossProfit(VIEWER));
        assertTrue(webShowsGrossProfit(STATEMENT_VIEW_FINANCE_READ));
    }

    @Test
    @DisplayName("阳性对照 —— 财务管理 + 价格查看: 金额、毛利率、净利率都在, 遮挡后也在")
    void financeManagerSeesEverything() throws Exception {
        Exit exit = run(FINANCE_MANAGER, service());

        assertTrue(exit.message().contains("毛利 ¥40000"), exit.message());
        assertTrue(exit.message().contains("净利率 25.00%"), exit.message());
        for (Map<String, Object> data : List.of(exit.raw(), exit.masked())) {
            assertEquals(0, new BigDecimal(String.valueOf(data.get("grossProfit"))).compareTo(new BigDecimal("40000")), data.toString());
            assertEquals(0, new BigDecimal(String.valueOf(data.get("grossMarginPercent"))).compareTo(new BigDecimal("40.00")), data.toString());
            assertFalse(data.containsKey("marginHidden") || data.containsKey("amountsHidden"), data.toString());
        }
    }

    @Test
    void aStatementGrantDoesNotGrantEntryToTheFinanceModule() throws Exception {
        Set<String> onlyStatement = Set.of(PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION);
        assertFalse(webShowsGrossProfit(onlyStatement));
        assertNoFigures(run(onlyStatement, service()).message());
    }

    @Test
    void legacyPricePermissionAloneNeverGrantsProfitAmountAccess() throws Exception {
        assertFalse(webShowsGrossProfit(FINANCE_RW_LEGACY_PRICE_ONLY));
        assertNoFigures(run(FINANCE_RW_LEGACY_PRICE_ONLY, service()).message());
    }
}
