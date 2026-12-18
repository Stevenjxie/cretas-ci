package com.cretas.aims.ai.tool.gateway.readperm;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.entity.FactoryFeatureConfig;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ② 读工具权限: 判定口径 + 模式 + 挂在统一入口上的真实行为。
 * B365 复现: viewer 有 finance:read + analytics:read (能调 report_finance), 但按 AR/AP 页面判定看不到应收,
 * 影子日志/记录必须出现 WOULD_STRIP 应收 487004.35 那一项; shadow 不改返回, enforce 剔除。
 */
class ToolReadPermissionGateTest {

    private static final String FACTORY = "F006";
    private static final String B365 = "{\"success\":true,\"data\":{\"totalRevenue\":100.0,"
            + "\"accountsReceivable\":487004.35,\"rows\":[{\"name\":\"A\",\"receivableBalance\":1.5}]}}";

    private final MockEnvironment env = new MockEnvironment();
    private final FactoryFeatureConfigRepository features = mock(FactoryFeatureConfigRepository.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PriceVisibility prices = mock(PriceVisibility.class);
    private final StatementAmountAccess statements = mock(StatementAmountAccess.class);
    private User viewer;
    private ToolReadPermissionGate gate;
    /** 进入本测试前 JVM 里挂着的挂点 (可能是缓存的 Spring 上下文装的): 结束时复原它, 不置 null (B668)。 */
    private ToolInvocationEntry.ReadPermissionHook hookBefore;

    @BeforeEach
    void setUp() {
        hookBefore = ToolInvocationEntry.readPermissionHook();
        ReadPermShadowLedger.reset();
        viewer = new User();
        viewer.setId(7L);
        viewer.setFactoryId(FACTORY);
        viewer.setRoleCode("viewer");
        viewer.setIsActive(true);
        when(users.findById(7L)).thenReturn(Optional.of(viewer));
        when(permissions.hasAnyPermission(eq(viewer), any(String[].class))).thenReturn(true);
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(false);
        when(statements.canView(FACTORY, 7L)).thenReturn(true);
        when(features.findByFactoryIdAndModuleIdAndDeletedAtIsNull(anyString(), anyString())).thenReturn(Optional.empty());
        gate = new ToolReadPermissionGate(new ReadPermModeResolver(env, features), new WriteGuardService(), users,
                permissions, prices, statements, new ObjectMapper());
        gate.install();
    }

    @AfterEach
    void tearDown() {
        ToolInvocationEntry.installReadPermissionHook(hookBefore);
        ReadPermShadowLedger.reset();
    }

    @Test
    @DisplayName("B668 关闭时只卸下自己: 挂点是自己就卸, 已被别的闸替换就不动")
    void preDestroyUninstallsOnlyItsOwnHook() {
        assertThat(ToolInvocationEntry.readPermissionHook()).isSameAs(gate);
        gate.uninstall();
        assertThat(ToolInvocationEntry.readPermissionHook()).as("挂点仍是自己 -> 卸下").isNull();

        ToolReadPermissionGate other = new ToolReadPermissionGate(new ReadPermModeResolver(env, features),
                new WriteGuardService(), users, permissions, prices, statements, new ObjectMapper());
        other.install();
        gate.uninstall();
        assertThat(ToolInvocationEntry.readPermissionHook()).as("别的闸装上了 -> 旧闸关闭不清掉它").isSameAs(other);
    }

    private static ToolExecutor readTool(String name, Set<String> perms, String result) throws Exception {
        ToolExecutor t = mock(ToolExecutor.class);
        when(t.getToolName()).thenReturn(name);
        when(t.getActionType()).thenReturn(ToolExecutor.ActionType.READ);
        when(t.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(t.getRequiredPermissions()).thenReturn(perms);
        when(t.execute(any(), any())).thenReturn(result);
        return t;
    }

    @Test
    void purchaseTotalsAndSnapshotsUsePurchaseVisibilityInBothDirections() throws Exception {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        String data = """
                {"totalAmount":123,"items":[{"unitPrice":11,"taxAmountSnapshot":12,
                 "referencePrice":13,"lineAmountWithTax":14,"quantity":2}]}""";
        for (String name : List.of("purchase_order_list", "purchase_order_detail")) {
            when(prices.canViewPurchasePrices(viewer)).thenReturn(true);
            when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
            when(prices.canView(eq(viewer), any())).thenReturn(true);
            assertThat(run(readTool(name, Set.of(), data))).isEqualTo(data);
            when(prices.canViewPurchasePrices(viewer)).thenReturn(false);
            when(statements.canView(FACTORY, 7L)).thenReturn(true);
            assertThat(run(readTool(name, Set.of(), data))).isEqualTo("{\"items\":[{\"quantity\":2}]}");
        }
    }

    @Test
    void restrictedContainersSummariesAndExportsAreRemovedRegardlessOfOrder() throws Exception {
        String data = """
                {"summary":"private ¥42","data":[{"exportUrl":"private","message":"private ¥42",
                 "accountsReceivable":{"rows":[42]},"name":"kept"}],"export":{"file":"private"}}""";
        var tool = readTool("report_finance", Set.of(), data);
        assertThat(run(tool)).isEqualTo(data);
        assertThat(ReadPermShadowLedger.recent()).singleElement().satisfies(event ->
                assertThat(event.fields().toString()).contains("summary", "exportUrl"));
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        assertThat(run(tool)).isEqualTo("{\"data\":[{\"name\":\"kept\"}]}");
        for (String text : List.of("private ¥42", "\"private ¥42\"", "[\"private ¥42\"]", "{\"data\":\"private ¥42\"}")) {
            assertThat(run(readTool("report_finance", Set.of(), text))).doesNotContain("private");
        }
        assertThat(run(readTool("customer_list", Set.of(), data))).doesNotContain("private");
        assertThat(run(readTool("customer_list", Set.of(), "{\"message\":\"ok\"}"))).contains("ok");
    }

    @ParameterizedTest
    @ValueSource(strings = {"supplier_price_alert", "purchase_order_list", "purchase_order_detail"})
    void prefilteredTextSurvivesWithoutShadowNoise(String name) throws Exception {
        String data = """
                {"message":"共 2 项，价格无权限查看","data":[{"notice":"价格无权限查看","quantity":2}],
                 "summary":"暂无异常","notes":["正常","待确认"]}""";
        for (String mode : List.of("off", "shadow", "enforce")) {
            env.setProperty(ReadPermModeResolver.PROPERTY, mode);
            assertThat(run(readTool(name, Set.of(), data))).isEqualTo(data);
        }
        assertThat(ReadPermShadowLedger.evaluations()).isEqualTo(2);
        assertThat(ReadPermShadowLedger.recent()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"补贴 €12", "￥-20", "9.9 元", "USD 3", "12 SGD",
            "现价 12.5/kg", "90天均价 5", "单价：11", "1,234.56", "金额 43", "¥8", "5美元", "人民币 45", "4.2万"})
    void restrictedTextOnlyRemovesMatchingLeaves(String amount) throws Exception {
        String data = """
                {"message":"%s","summary":"正常","notes":["安全","%s"],"description":"待查看"}""".formatted(amount, amount);
        var tool = readTool("supplier_price_alert", Set.of(), data);
        env.setProperty(ReadPermModeResolver.PROPERTY, "off");
        assertThat(run(tool)).isEqualTo(data);
        assertThat(ReadPermShadowLedger.recent()).isEmpty();
        env.setProperty(ReadPermModeResolver.PROPERTY, "shadow");
        assertThat(run(tool)).isEqualTo(data);
        assertThat(ReadPermShadowLedger.recent()).singleElement().satisfies(event -> {
            assertThat(event.decision()).isEqualTo(ToolReadPermissionGate.Decision.WOULD_STRIP);
            assertThat(event.fields()).containsExactly("$.message[OPAQUE]", "$.notes[1][OPAQUE]");
        });
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        assertThat(run(tool)).isEqualTo("""
                {"summary":"正常","notes":["安全"],"description":"待查看"}""");
        when(prices.canViewPurchasePrices(viewer)).thenReturn(true);
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        when(prices.canView(eq(viewer), any())).thenReturn(true);
        assertThat(run(tool)).isEqualTo(data);
    }

    @Test
    void restrictedKeyDoesNotEraseSafeExplanation() throws Exception {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        assertThat(run(readTool("purchase_order_list", Set.of(),
                "{\"totalAmount\":18,\"message\":\"共 3 项，价格无权限查看\"}"))).isEqualTo("{\"message\":\"共 3 项，价格无权限查看\"}");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "单价是12.5", "单价约 12.5/kg", "售价 12.5",
            "报价 12.5", "原价12.5", "定价 12.5",
            "采购价从 11.8 涨至 13.2", "价格涨到 13.2", "均价在 12.5 左右",
            "毛利率 32.5%", "利润率 15%", "成本占比 40%",
            "gross margin 32%", "margin 32%", "销售额 12000",
            "营业额 12000", "总额 1200", "合计 1200",
            "余额 1200", "欠款 5000", "货款 1200",
            "运费 50", "费用 300", "税额 12",
            "回款 2000", "12块", "12.5块/斤",
            "一斤十二块五", "十二元五角", "单价十二点五",
            "1，234", "1 234.56", "12.5/kg",
            "unit price is 12.5", "price of 12.5", "total 1200",
            "balance 1200", "sales 1200", "value 1200",
            "{\"unitPrice\":12.5}", "{\"单价\":12.5}", "{\"totalAmount\": 1200}",
            "[{\"price\":12.5}]", "单价(元/kg)：12.5", "单价（元）12.5",
            "| 品名 | 单价 | 数量 |\n|---|---|---|\n| 面粉 | 12.50 | 3 |",
            "| 品名 | 单价(元) | 数量 |\n|---|---|---|\n| 面粉 | 12.50 | 3 |",
            "品名\t单价\t数量\n面粉\t12.50\t3",
            "面粉,12.50,3", "12.5", "发现 2 项异常，涨幅 12.5%",
            "近90天无异常", "第 2 批", "2 个 SKU",
            "2 lot", "十二块五", "单价(元)12.5",
            "共 2 项，价格无权限查看 12", "１２", "零",
            "〇", "两", "金额：壹仟贰佰元整", "兩萬", "廿元", "Ⅻ", "①", "¹²", "١٢"})
    void restrictedAnalysisNeverReleasesNumbers(String sample) throws Exception {
        viewer.setRoleCode("dispatcher");
        when(prices.canViewPurchasePrices(viewer)).thenReturn(true);
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        String data = new ObjectMapper().writeValueAsString(Map.of("analysis", sample));
        assertRestricted("report_cost_trend_analysis", data, "{}");
    }

    private void assertRestricted(String name, String data, String expected) throws Exception {
        assertRestricted(name, Set.of(), data, expected);
    }

    private void assertRestricted(String name, Set<String> permissions, String data, String expected) throws Exception {
        var tool = readTool(name, permissions, data);
        env.setProperty(ReadPermModeResolver.PROPERTY, "off");
        assertThat(run(tool)).isEqualTo(data);
        assertThat(ReadPermShadowLedger.recent()).isEmpty();
        env.setProperty(ReadPermModeResolver.PROPERTY, "shadow");
        assertThat(run(tool)).isEqualTo(data);
        assertThat(ReadPermShadowLedger.recent()).singleElement().satisfies(event -> {
            assertThat(event.mode()).isEqualTo(ReadPermModeResolver.Mode.SHADOW);
            assertThat(event.decision()).isEqualTo(ToolReadPermissionGate.Decision.WOULD_STRIP);
        });
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        assertThat(run(tool)).isEqualTo(expected);
    }

    @Test
    void noticesAreExactAndObjectsAreOpaque() throws Exception {
        assertThat(ToolReadPermissionGate.NOTICE_TEMPLATES).containsExactly("共 {n} 项，价格无权限查看");
        assertRestricted("supplier_price_alert", """
                {"summary":{"value":42},"analysis":{"label":"正常"},"content":{"value":12.5},
                 "message":42,"notes":["单价","12.5"],"formattedText":"共 23 项，价格无权限查看"}""",
                """
                {"notes":["单价"],"formattedText":"共 23 项，价格无权限查看"}""");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RECEIVABLE", "UNIT_PRICE"})
    void onlyReviewedNonMoneySkipsText(String hidden) throws Exception {
        when(prices.canViewPurchasePrices(viewer)).thenReturn(!hidden.equals("UNIT_PRICE"));
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(!hidden.equals("RECEIVABLE"));
        String data = "{\"message\":\"共 12 条\"}";
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        assertThat(run(readTool("system_go_back", Set.of(), data))).isEqualTo(data);
        assertThat(ReadPermShadowLedger.recent()).isEmpty();
        when(prices.canView(eq(viewer), any())).thenReturn(true);
        for (String name : List.of("order_list", "report_shipped_gross_profit", "supplier_price_alert",
                "processing_batch_list")) {
            ReadPermShadowLedger.reset();
            assertRestricted(name, data, "{}");
        }
    }

    @Test
    void missingRegistryFailsClosedEvenWithExecutorPermissions() throws Exception {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        for (Set<String> perms : List.of(Set.<String>of(), Set.of("sales:read"))) {
            assertThat(gate.afterRead(ToolInvocationEntry.Site.TOOL_DISPATCH_B,
                    readTool("unknown_read", perms, "{}"), ctx(), "金额12")).isEqualTo("{}");
        }
    }

    @Test
    void delegatedOutputScansEvenWhenOnlyCostIsHidden() throws Exception {
        when(prices.canViewPurchasePrices(viewer)).thenReturn(true);
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        when(prices.canView(viewer, PriceSensitive.SALES)).thenReturn(true);
        assertRestricted("customer_list", "{\"cost\":2,\"message\":\"12\"}", "{}");
    }

    @Test
    void purchaseStatisticsCannotRebuildPriceFromStatementAccess() throws Exception {
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        when(prices.canView(eq(viewer), any())).thenReturn(true);
        when(prices.canViewPurchasePrices(viewer)).thenReturn(false);
        assertRestricted("purchase_statistics",
                "{\"monthlyPurchaseAmount\":24,\"subtotal\":24,\"tax\":3,\"quantity\":2}",
                "{\"quantity\":2}");
    }

    @Test
    void purchaseHistoryCannotRebuildPrice() throws Exception {
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        when(prices.canView(eq(viewer), any())).thenReturn(true);
        when(prices.canViewPurchasePrices(viewer)).thenReturn(true);
        when(prices.canView(viewer, PriceSensitive.SALES)).thenReturn(false);
        assertRestricted("customer_purchase_history",
                "{\"rows\":[{\"amount\":24,\"unitPrice\":12,\"quantity\":2}],\"tax\":3,\"total\":24}",
                "{\"rows\":[{\"quantity\":2}]}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"shipment_query", "product_sales_ranking", "report_bom_cost",
            "report_cost_query", "purchase_order_list"})
    void quantityRequiresBothHiddenAndVisibleMoney(String name) throws Exception {
        String key = name.startsWith("report_") ? "cost" : "amount";
        String data = "{\"rows\":[{\"productName\":\"三文鱼\",\"quantity\":2.5,\"" + key + "\":35}]}";
        when(prices.canViewPurchasePrices(viewer)).thenReturn(true);
        when(prices.canView(eq(viewer), any())).thenReturn(true);
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        assertThat(run(readTool(name, Set.of(), data))).isEqualTo(data);
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(false);
        assertRestricted(name, data, data.replace("\"quantity\":2.5,", ""));
    }

    @Test
    void purchaseHistoryIsASalesContainer() throws Exception {
        when(statements.canView(FACTORY, 7L)).thenReturn(false);
        when(prices.canView(viewer, PriceSensitive.SALES)).thenReturn(true);
        assertRestricted("customer_purchase_history",
                "{\"purchaseHistory\":[{\"unitPrice\":12,\"amount\":24,\"quantity\":2}]}",
                "{\"purchaseHistory\":[{\"unitPrice\":12,\"amount\":24}]}");
    }

    @Test
    void salesDoesNotGrantPurchaseCostOrReceivable() throws Exception {
        when(statements.canView(FACTORY, 7L)).thenReturn(false);
        when(prices.canView(viewer, PriceSensitive.SALES)).thenReturn(true);
        assertRestricted("customer_stats", """
                {"totalSales":23,"averageOrderValue":23,"unitPrice":23,"amount":23,"purchasePrice":2,
                 "cost":4,"creditLimit":5,"currentBalance":6,"pendingCollection":7,"receivedAmount":8}""",
                """
                {"totalSales":23,"averageOrderValue":23,"unitPrice":23,"amount":23}""");
    }

    @Test
    void opaqueNumbersAreMaskedEvenWhenStatementAmountsAreVisible() throws Exception {
        assertRestricted("recall_loss_estimate", """
                {"frozenInventoryValue":33,"brandLoss":2.5,"rows":[{"futureKey":32},11],"totalCount":3}""",
                """
                {"rows":[{}],"totalCount":3}""");
    }

    @Test
    void exactNamesKeepChineseNumeralsButNeverPrices() throws Exception {
        assertThat(ToolReadPermissionGate.NAME_KEYS).containsExactly("customerName", "supplierName", "productName",
                "materialName", "batchName", "factoryName", "workshopName", "productTypeName");
        assertRestricted("order_list", """
                {"productName":"三文鱼","customerName":"三江食品","factoryName":"六膳门","remark":"三江食品",
                 "ProductName":"三文鱼","supplierName":"三元","workshopName":"价十二","batchName":"三USD",
                 "materialName":"￥三","productTypeName":"三１２","message":"六膳门"}""",
                """
                {"productName":"三文鱼","customerName":"三江食品","factoryName":"六膳门"}""");
    }

    @Test
    void currencyPrefixesAreNeverIds() throws Exception {
        assertThat(CurrencyPrefixes.CODES).hasSize(312);
        for (String code : CurrencyPrefixes.CODES) {
            assertThat(CurrencyPrefixes.matches(code + "_12")).as(code).isTrue();
        }
        assertRestricted("supplier_price_alert", """
                {"remark":"RMB1200","a":"CNY1200","b":"USD12","c":"RMB-1200","d":"Y12","e":"usd12",
                 "f":"rmb_1200","g":"元12","h":"yen12","i":"yuan12","j":"HKD500","k":"USD__12",
                 "id":"PO-2024-0012","factory":"F006","batch":"B12A"}""",
                """
                {"id":"PO-2024-0012","factory":"F006","batch":"B12A"}""");
    }

    @Test
    void quantitiesDependOnTheWholeRemainingTree() throws Exception {
        assertThat(ToolReadPermissionGate.QUANTITY_KEYS).containsExactly(
            "quantity", "outputQuantity", "totalOutput", "totalQuantity", "totalWeight", "totalVolume",
            "totalNetWeight", "totalGrossWeight", "totalActualQuantity", "totalPlannedQuantity",
            "totalGoodQuantity", "totalDefectQuantity");
        assertRestricted("report_finance", """
                {"amount":15,"rows":[{"quantity":2.5},{"totalWeight":3}],"child":{"outputQuantity":7}}""",
                "{\"amount\":15,\"rows\":[{},{}],\"child\":{}}");
        ReadPermShadowLedger.reset();
        assertRestricted("report_finance", """
                {"totalVolume":4,"rows":[{"totalOutput":2.5},{"child":{"amount":15}}]}""",
                "{\"rows\":[{},{\"child\":{\"amount\":15}}]}");
        ReadPermShadowLedger.reset();
        when(statements.canView(FACTORY, 7L)).thenReturn(false);
        assertRestricted("report_finance", """
                {"amount":15,"rows":[{"totalOutput":2.5}],"quantity":"2","totalCount":3}""",
                "{\"rows\":[{\"totalOutput\":2.5}],\"totalCount\":3}");
    }

    @Test
    void sharedNumeralsDriveTheGate() throws Exception {
        String chars = com.cretas.aims.util.ChineseNumerals.CHARACTERS;
        assertThat(chars).contains(com.cretas.aims.service.consent.TrainingValueRules.CN);
        for (char c : "壹贰叁肆伍陆柒捌玖拾佰仟萬億兩貳參陸廿卅卌半俩仨".toCharArray()) {
            assertThat(chars).contains(String.valueOf(c));
        }
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        for (char c : chars.toCharArray()) {
            assertThat(run(readTool("supplier_price_alert", Set.of(), "金额" + c))).as("字符 %s", c).isEqualTo("{}");
        }
    }

    @Test
    void onlyCompleteNonTextTokensSurvive() throws Exception {
        assertRestricted("supplier_price_alert", """
                {"id":"PO-2024-0012","day":"2026-12-16","at":"2026-12-16T10:30:00.123Z","time":"2026-12-16 10:30",
                 "a":"12.5","b":"¥12","c":"PO 12.5","d":"1,200","e":"PO12.5","f":"2026-12-16T¥12",
                 "message":"PO-2024-0012","analysis":"2026-12-16","notes":["PO-12"]}""",
                """
                {"id":"PO-2024-0012","day":"2026-12-16","at":"2026-12-16T10:30:00.123Z","time":"2026-12-16 10:30","notes":[]}""");
    }

    @Test
    void onlyExactIntegerCountsSurvive() throws Exception {
        assertThat(ToolReadPermissionGate.COUNT_KEYS).containsExactly(
            "totalCount", "totalPages", "totalElements", "totalRecords", "totalItems",
            "totalRows", "totalLines", "totalTasks", "totalBatches", "totalEmployees",
            "totalWorkers", "totalDevices", "totalEquipment", "totalProducts", "totalSuppliers",
            "totalShipments", "totalInspections", "totalAlerts", "totalIssues", "totalChecked",
            "totalSteps", "totalProcedures", "totalReports", "totalRules", "totalConfigs");
        when(statements.canView(FACTORY, 7L)).thenReturn(false);
        assertRestricted("report_finance", """
                {"totalCount":3,"a":{"totalCount":3.5},"b":{"totalCount":"3"},"totalAmount":3,"totalValue":3,
                 "TotalCount":3,"total_count":3,"totalCost":3,"totalExpense":3,"totalAssets":3,"totalLiabilities":3,
                 "totalEquity":3,"totalCredit":3,"totalDebit":3,"totalDiscount":3,"totalEstimatedLoss":3}""",
                """
                {"totalCount":3,"a":{},"b":{}}""");
    }

    @Test
    void reviewedMeasurementsAreScopedAndNeverOverrideMoney() throws Exception {
        assertThat(ToolReadPermissionGate.MEASURES).containsExactlyInAnyOrder(
                "actualQuantity", "plannedQuantity", "weight", "netWeight", "grossWeight", "count", "sampleSize");
        assertThat(ToolReadPermissionGate.RATIOS).containsExactlyInAnyOrder("passRate", "averagePassRate",
                "inspectionPassRatePct", "yield", "yieldRate", "yieldPercent", "yieldRatio", "defectRate",
                "completionPercent", "passRatio");
        assertThat(ToolReadPermissionGate.DAILY).containsExactlyInAnyOrder("dailyOutput", "dailyQuantity", "dailyWeight");
        String input = """
                {"currentPage":1,"batchId":41,"actualQuantity":42.5,"weight":3,"count":2,"passRate":98,"yieldRatio":0.8,
                 "dailyOutput":{"2026-12-16":350,"other":25},"other":{"2026-12-16":350},"priceId":9,
                 "actualQuantityText":"¥12","badId":4.5,"unknownRate":9}""";
        assertRestricted("processing_batch_list", Set.of("production:read"), input, """
                {"currentPage":1,"batchId":41,"actualQuantity":42.5,"weight":3,"count":2,"passRate":98,"yieldRatio":0.8,"dailyOutput":{"2026-12-16":350},"other":{}}""");
        ReadPermShadowLedger.reset();
        assertRestricted("report_finance", input, """
                {"dailyOutput":{},"other":{}}""");
    }

    @Test
    void disguisedMoneyAndVisibleSiblingsStayRestricted() throws Exception {
        assertRestricted("report_finance", """
                {"actualQuantity":1250.75,"plannedQuantity":"¥1250","quantity":"¥500","batchId":1250}""", "{}");
        ReadPermShadowLedger.reset();
        assertRestricted("processing_batch_list", Set.of("production:read"), """
                {"actualQuantity":2,"passRate":99,"batchId":8,"rows":[{"amount":12}]}""",
                "{\"rows\":[{\"amount\":12}]}");
    }

    @Test
    void leaveNotesAreWholeTemplates() throws Exception {
        assertRestricted("leave_balance_query", Set.of("hr:read"), """
                {"message":"年假剩余12小时","note":"请假2天","remark":"剩余8小时 ¥80","data":{"note":"请假2天补贴100元"}}""",
                """
                {"message":"年假剩余12小时","note":"请假2天","data":{}}""");
    }

    @Test
    void financeEchoRequiresCostVisibilityEvenWhenRevenueAndReceivablesAreVisible() throws Exception {
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        assertRestricted("report_finance", """
                {"data":{"totalRevenue":15000,"accountsReceivable":2300,"totalCost":11000},"message":"本月收入15000元"}""",
                """
                {"data":{"totalRevenue":15000,"accountsReceivable":2300}}""");
    }

    @Test
    void visibleAmountDisablesLeaveTextExemption() throws Exception {
        assertRestricted("leave_balance_query", Set.of("hr:read"), """
                {"amount":12,"note":"请假2天"}""", "{\"amount\":12}");
    }

    @Test
    void visibleAmountDisablesQualityTextExemptions() throws Exception {
        assertRestricted("quality_stats_query", """
                {"amount":12,"totalSampleSize":100,"totalPassCount":98,"totalFailCount":2,
                 "averagePassRate":"98.00%","message":"今日完成10次检验","summary":"共完成 10 次检验，合格率98%"}""",
                "{\"amount\":12}");
    }

    @Test
    void qualityStatsKeepOnlyWholeTemplatesAndIntegralInspectionCounts() throws Exception {
        // Fractional total* values fall back to AMOUNT, so deny it to exercise the integer-only exception.
        when(statements.canView(FACTORY, 7L)).thenReturn(false);
        assertRestricted("quality_stats_query", """
                {"totalSampleSize":100,"totalPassCount":98,"totalFailCount":2,"averagePassRate":"98.00%",
                 "message":"今日完成10次检验","summary":"共完成 10 次检验，合格率98%",
                 "invalid":{"totalSampleSize":100.5,"totalPassCount":98.5,"totalFailCount":1.5,
                            "averagePassRate":"101%","message":"今日完成10次检验 88","summary":"共完成 10 次检验，合格率98% ¥80"}}""",
                """
                {"totalSampleSize":100,"totalPassCount":98,"totalFailCount":2,"averagePassRate":"98.00%","message":"今日完成10次检验","summary":"共完成 10 次检验，合格率98%","invalid":{}}""");
    }

    @Test
    void onlyVisibleExactEchoesSurvive() throws Exception {
        String input = "{\"data\":{\"totalRevenue\":15000},\"message\":\"本月收入15000元\"}";
        assertRestricted("report_finance", input, "{\"data\":{\"totalRevenue\":15000}}");
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        when(prices.canView(eq(viewer), any())).thenReturn(true);
        for (String text : List.of("本月收入15001元", "本月收入15000元，单价80")) {
            ReadPermShadowLedger.reset();
            assertRestricted("report_finance", input.replace("本月收入15000元", text), "{\"data\":{\"totalRevenue\":15000}}");
        }
        ReadPermShadowLedger.reset();
        assertRestricted("order_list", "{\"orders\":[],\"total\":1,\"message\":\"查询到 1 个销售订单\"}",
                "{\"orders\":[],\"total\":1}");
    }

    @Test
    void leaveBalanceIsEarnedMinusUsedHours() throws Exception {
        assertRestricted("leave_balance_query", Set.of("hr:read", "hr:read_write"), """
                {"earnedHours":16,"usedHours":3.5,"balanceHours":12.5,"balance":12,"balanceHoursAmountBalance":4}""",
                """
                {"earnedHours":16,"usedHours":3.5,"balanceHours":12.5}""");
    }

    @Test
    void shadowAggregatesCategoriesWithoutLoggingFieldPaths() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ToolReadPermissionGate.class);
        var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        events.start();
        logger.addAppender(events);
        try {
            String data = """
                    {"amount":15,"rows":[{"quantity":2,"remark":"12","opaqueValue":43},{"quantity":4}]}""";
            assertThat(run(readTool("report_finance", Set.of(), data))).isEqualTo(data);
            assertThat(events.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(s -> s.contains("decision=WOULD_STRIP"))).singleElement().satisfies(line ->
                    assertThat(line).contains("tool=report_finance", "count=4", "QUANTITY=2", "OPAQUE=1", "UNKNOWN=1")
                            .doesNotContain("opaqueValue", "$.rows"));
            assertThat(ReadPermShadowLedger.recent()).singleElement().satisfies(event -> {
                assertThat(event.count()).isEqualTo(4);
                assertThat(event.fields()).contains("$.rows[0].opaqueValue[UNKNOWN]");
            });
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void shadowCountsAllPathsButOnlySamplesTen() throws Exception {
        String data = new ObjectMapper().writeValueAsString(java.util.Collections.nCopies(40, "12.5"));
        assertThat(run(readTool("supplier_price_alert", Set.of(), data))).isEqualTo(data);
        assertThat(ReadPermShadowLedger.recent()).singleElement().satisfies(event -> {
            assertThat(event.count()).isEqualTo(40);
            assertThat(event.fields()).hasSize(10).startsWith("$[39][OPAQUE]").endsWith("$[30][OPAQUE]");
        });
    }

    @Test
    void broadFragmentsAlsoProtectOverlappingFields() throws Exception {
        for (String key : List.of("weightedAvgPrice", "报价", "售价")) {
            assertThat(SensitiveField.classify(key)).contains(SensitiveField.UNIT_PRICE);
        }
        for (String key : List.of("balance", "余额")) {
            assertThat(SensitiveField.classify(key)).contains(SensitiveField.RECEIVABLE);
        }
        for (String key : List.of("subtotal", "合计", "总计")) {
            assertThat(SensitiveField.classify(key)).contains(SensitiveField.AMOUNT);
        }
        when(statements.canView(FACTORY, 7L)).thenReturn(false);
        when(prices.canViewPurchasePrices(viewer)).thenReturn(true);
        assertRestricted("report_finance", """
                {"totalPrice":1,"total":2,"合计":3,"总计":4,"余额":5,"balance":6,"price":7}""", "{\"price\":7}");
    }

    @Test
    void compoundAndPluralKeysKeepOrderedClassification() {
        for (String key : List.of("costs", "成本合计")) {
            assertThat(SensitiveField.classify(key)).as(key).contains(SensitiveField.COST);
        }
        for (String key : List.of("revenues", "amounts", "totalamount", "lineamount", "销售总金额")) {
            assertThat(SensitiveField.classify(key)).as(key).contains(SensitiveField.AMOUNT);
        }
        for (String key : List.of("unitCosts", "unit prices", "90天均价", "含税采购单价合计")) {
            assertThat(SensitiveField.classify(key)).as(key).contains(SensitiveField.UNIT_PRICE);
        }
        for (String key : List.of("receivables", "本期应收", "应收账款余额")) {
            assertThat(SensitiveField.classify(key)).as(key).contains(SensitiveField.RECEIVABLE);
        }
    }

    @Test
    void platformWithMatchingFactoryAndIdStillHasNoFactoryGrants() throws Exception {
        var context = ctx();
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.PLATFORM_ADMIN, 7L, FACTORY, "platform_admin"));
        assertThat(gate.denyReason(readTool("supplier_list", Set.of(), "{}"), context))
                .contains(ToolReadPermissionGate.DenyReason.UNKNOWN_ACTOR);
        verify(users, never()).findById(7L);
    }

    @Test
    void factorySubjectMustMatchContextFactory() throws Exception {
        var context = ctx();
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 7L, "OTHER", "viewer"));
        assertThat(gate.denyReason(readTool("supplier_list", Set.of(), "{}"), context))
                .contains(ToolReadPermissionGate.DenyReason.UNKNOWN_ACTOR);
    }

    @Test
    void factorySubjectMustMatchContextId() throws Exception {
        var context = ctx();
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 8L, FACTORY, "viewer"));
        assertThat(gate.denyReason(readTool("supplier_list", Set.of(), "{}"), context))
                .contains(ToolReadPermissionGate.DenyReason.UNKNOWN_ACTOR);
    }

    @Test
    void onlyReviewedLiteralNamesBypassClassification() {
        assertThat(SensitiveField.ALLOWLIST).containsExactly("costume", "收入库时间");
        for (String key : SensitiveField.ALLOWLIST) {
            assertThat(SensitiveField.classify(key)).as(key).isEmpty();
        }
        for (String key : List.of("Costume", "cost_ume", "costumeTotal")) {
            assertThat(SensitiveField.classify(key)).as(key).contains(SensitiveField.COST);
        }
        assertThat(SensitiveField.classify("收入库时间段")).contains(SensitiveField.AMOUNT);
    }

    @Test
    void monetaryFragmentsKeepConservativePriorityEvenOnAmbiguousKeys() {
        for (String key : List.of("total_amount", "gross-profit", "毛利率", "unprofitable")) {
            assertThat(SensitiveField.classify(key)).as(key).contains(SensitiveField.AMOUNT);
        }
        assertThat(SensitiveField.classify("yearAmount")).contains(SensitiveField.RECEIVABLE);
        assertThat(SensitiveField.classify("preceivable")).contains(SensitiveField.RECEIVABLE);
        assertThat(SensitiveField.classify("unitPriceless")).contains(SensitiveField.UNIT_PRICE);
        assertThat(SensitiveField.classify("ARAmount")).contains(SensitiveField.RECEIVABLE);
        assertThat(SensitiveField.classify("average_unit_price")).contains(SensitiveField.UNIT_PRICE);
    }

    @Test
    void roleOnlyReadsUseStoredRole() throws Exception {
        var tool = readTool("operation_log_query", Set.of(), "{}");
        when(tool.requiresPermission()).thenReturn(true);
        when(tool.hasPermission("permission_admin")).thenReturn(true);
        assertThat(gate.denyReason(tool, ctx())).contains(ToolReadPermissionGate.DenyReason.MISSING_PERMISSION);
        viewer.setRoleCode("permission_admin");
        assertThat(gate.denyReason(tool, ctx())).isEmpty();
    }

    @Test
    void typedPlatformAccountsStayUnapprovedEvenWithMatchingNumericIds() throws Exception {
        var tool = readTool("supplier_list", Set.of(), "{}");
        var platform = new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.PLATFORM_ADMIN, 7L, null, "platform_admin");
        var context = ctx();
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, platform);
        assertThat(gate.denyReason(tool, context)).contains(ToolReadPermissionGate.DenyReason.UNKNOWN_ACTOR);
        context.remove("factoryId");
        assertThat(gate.denyReason(tool, context)).contains(ToolReadPermissionGate.DenyReason.UNKNOWN_ACTOR);
    }

    private Map<String, Object> ctx() {
        Map<String, Object> c = new HashMap<>();
        c.put("factoryId", FACTORY);
        c.put("userId", 7L);
        c.put("userRole", viewer.getRoleCode());
        return c;
    }

    private String run(ToolExecutor tool) throws Exception {
        return ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.TOOL_DISPATCH_B, tool, ToolCall.of("1", tool.getToolName(), "{}"), ctx())
                .confirmRequired(new WriteGuardService(), Map.of())
                .role(Optional::empty));
    }

    @Test
    @DisplayName("B365 shadow(默认): 经统一入口执行, 记录 WOULD_STRIP 应收, 返回不变")
    void b365ShadowRecordsWouldStripReceivableAndKeepsResult() throws Exception {
        ToolExecutor tool = readTool("report_finance", Set.of("finance:read"), B365);
        String out = run(tool);
        assertThat(out).isEqualTo(B365);
        assertThat(ReadPermShadowLedger.evaluations()).as("判定必然跑过").isEqualTo(1);
        assertThat(ReadPermShadowLedger.recent()).singleElement().satisfies(e -> {
            assertThat(e.decision()).isEqualTo(ToolReadPermissionGate.Decision.WOULD_STRIP);
            assertThat(e.mode()).isEqualTo(ReadPermModeResolver.Mode.SHADOW);
            assertThat(e.toolName()).isEqualTo("report_finance");
            assertThat(e.fields()).containsExactly("$.data.accountsReceivable[RECEIVABLE]",
                    "$.data.rows[0].receivableBalance[RECEIVABLE]");
        });
    }

    @Test
    void statutoryStatementFieldsUseOnlyStatementAmountPermission() throws Exception {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        String data = "{\"revenue\":100,\"cost\":40,\"accountsReceivable\":20}";
        for (String name : java.util.List.of("income_statement_query", "balance_sheet_query", "cashflow_statement_query")) {
            assertThat(run(readTool(name, Set.of("finance:read"), data))).contains("revenue", "cost", "accountsReceivable");
            when(statements.canView(FACTORY, 7L)).thenReturn(false);
            assertThat(run(readTool(name, Set.of("finance:read"), data))).doesNotContain("revenue", "accountsReceivable");
            when(statements.canView(FACTORY, 7L)).thenReturn(true);
        }
    }

    @Test
    @DisplayName("enforce: 应收被剔除, 收入 (有报表金额权限) 保留")
    void enforceStripsReceivableOnly() throws Exception {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        ToolExecutor tool = readTool("report_finance", Set.of("finance:read"), B365);
        String out = run(tool);
        assertThat(out).doesNotContain("487004.35").doesNotContain("receivableBalance").contains("totalRevenue");
    }

    @Test
    void materialBatchAmountsUseConfiguredRestVisibilityInEnforceMode() throws Exception {
        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        var restVisibility = new PriceVisibility(permissions);
        new ToolReadPermissionGate(new ReadPermModeResolver(env, features), new WriteGuardService(), users,
                permissions, restVisibility, statements, new ObjectMapper()).install();
        var scenarios = Map.of("material_batch_query", "content", "material_batch_wip_query", "batches");
        for (var scenario : scenarios.entrySet()) {
            var mapper = new ObjectMapper();
            String slot = scenario.getValue();
            var result = mapper.createObjectNode();
            result.putObject("data").putArray(slot).addObject()
                    .put("unitPrice", 12).put("totalPrice", 36).put("totalValue", 24).put("receiptQuantity", 3).put("unknownNumber", 909)
                    .putObject("nested").put("unitPrice", 808);
            result.putObject("data." + slot + "[0]").put("unitPrice", 707);
            ToolExecutor tool = readTool(scenario.getKey(), Set.of("inventory:read"), result.toString());
            String rowPointer = "/data/" + slot + "/0";
            for (String grant : List.of("procurement:read", "finance:read", "none")) {
                boolean configured = !"none".equals(grant);
                viewer.setRoleCode(configured ? "viewer" : "warehouse_manager");
                when(permissions.hasConfiguredPermission(eq(viewer), eq("procurement:read"), any()))
                        .thenReturn("procurement:read".equals(grant));
                when(permissions.hasConfiguredPermission(eq(viewer), eq("finance:read"), any()))
                        .thenReturn("finance:read".equals(grant));
                assertThat(restVisibility.canView(viewer, PriceSensitive.PURCHASE_OR_FINANCE))
                        .isEqualTo(configured);
                String output = run(tool);
                assertThat(output).doesNotContain("909", "808", "707");
                var row = mapper.readTree(output).at(rowPointer);
                for (String field : Set.of("unitPrice", "totalPrice", "totalValue")) {
                    assertThat(row.path(field)).as("%s, configured=%s", field, configured)
                            .isEqualTo(configured ? result.at(rowPointer).path(field) : mapper.nullNode());
                }
                // ENFORCE continues to suppress unclassified numbers under partial visibility.
                assertThat(row.has("receiptQuantity")).isFalse();
            }
        }
    }

    @Test
    @DisplayName("阴性对照: 按 AR/AP 页面判定看得到的账号, 不记 would-strip")
    void visibleReceivableIsNotFlagged() throws Exception {
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        run(readTool("report_finance", Set.of("finance:read"), B365));
        assertThat(ReadPermShadowLedger.recent()).isEmpty();
        assertThat(ReadPermShadowLedger.evaluations()).isEqualTo(1);
    }

    @Test
    @DisplayName("未声明读工具: shadow 记 would-deny UNDECLARED 仍执行; enforce 拒绝且不执行")
    void undeclaredDefaultDeny() throws Exception {
        ToolExecutor tool = readTool("weather_lookup", Set.of(), "{\"success\":true}");
        assertThat(run(tool)).isEqualTo("{\"success\":true}");
        assertThat(ReadPermShadowLedger.recent()).singleElement().satisfies(e -> {
            assertThat(e.decision()).isEqualTo(ToolReadPermissionGate.Decision.WOULD_DENY);
            assertThat(e.reason()).isEqualTo("UNDECLARED");
        });

        env.setProperty(ReadPermModeResolver.PROPERTY, "enforce");
        ToolExecutor other = readTool("weather_lookup2", Set.of(), "{\"success\":true}");
        assertThatThrownBy(() -> run(other)).isInstanceOf(ToolInvocationEntry.Refused.class);
        verify(other, never()).execute(any(), any());
    }

    @Test
    @DisplayName("字段判定 = 页面判定: 应收跟 AR/AP 页面, 单价跟采购价权限, 报表金额跟报表金额权限")
    void fieldVisibilityFollowsPageDecisions() {
        assertThat(gate.canView(SensitiveField.RECEIVABLE, ctx())).isFalse();
        when(prices.canViewFinanceArApAmounts(viewer)).thenReturn(true);
        assertThat(gate.canView(SensitiveField.RECEIVABLE, ctx())).isTrue();
        when(prices.canViewPurchasePrices(viewer)).thenReturn(false);
        assertThat(gate.canView(SensitiveField.UNIT_PRICE, ctx())).isFalse();
        when(statements.canView(FACTORY, 7L)).thenReturn(false);
        assertThat(gate.canView(SensitiveField.AMOUNT, ctx())).isFalse();
    }

    @Test
    @DisplayName("off: 不判、不记")
    void offSkips() throws Exception {
        env.setProperty(ReadPermModeResolver.PROPERTY, "off");
        run(readTool("report_finance", Set.of("finance:read"), B365));
        assertThat(ReadPermShadowLedger.recent()).isEmpty();
        assertThat(ReadPermShadowLedger.evaluations()).isZero();
    }

    @Test
    @DisplayName("按工厂覆盖 + 热更新: 改 factory_feature_config 行, 缓存过期后生效, 不发版")
    void perFactoryOverrideIsHot() {
        long[] now = {0L};
        Clock clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return Instant.ofEpochMilli(now[0]); }
        };
        ReadPermModeResolver resolver = new ReadPermModeResolver(env, features, clock);
        assertThat(resolver.mode(FACTORY)).isEqualTo(ReadPermModeResolver.Mode.SHADOW);
        FactoryFeatureConfig row = new FactoryFeatureConfig();
        row.setFactoryId(FACTORY);
        row.setModuleId(ReadPermModeResolver.FACTORY_MODULE_ID);
        row.setEnabled(true);
        row.setConfig(new HashMap<>(Map.of("mode", "enforce")));
        when(features.findByFactoryIdAndModuleIdAndDeletedAtIsNull(FACTORY, ReadPermModeResolver.FACTORY_MODULE_ID))
                .thenReturn(Optional.of(row));
        assertThat(resolver.mode(FACTORY)).as("缓存未过期").isEqualTo(ReadPermModeResolver.Mode.SHADOW);
        now[0] += ReadPermModeResolver.CACHE_MILLIS;
        assertThat(resolver.mode(FACTORY)).isEqualTo(ReadPermModeResolver.Mode.ENFORCE);
        assertThat(resolver.mode("OTHER")).isEqualTo(ReadPermModeResolver.Mode.SHADOW);
        env.setProperty(ReadPermModeResolver.PROPERTY, "off");
        assertThat(resolver.mode("OTHER")).as("全局值每次读").isEqualTo(ReadPermModeResolver.Mode.OFF);
        env.setProperty(ReadPermModeResolver.PROPERTY, "bogus");
        assertThat(resolver.mode("OTHER")).as("认不出按 shadow").isEqualTo(ReadPermModeResolver.Mode.SHADOW);
    }

    @Test
    @DisplayName("执行人认不出 (跨厂) → UNKNOWN_ACTOR, 字段一律按不可见")
    void unknownActorIsNotVisible() throws Exception {
        viewer.setFactoryId("OTHER");
        run(readTool("report_finance", Set.of("finance:read"), B365));
        assertThat(ReadPermShadowLedger.recent()).extracting(ReadPermShadowLedger.Event::reason)
                .contains("UNKNOWN_ACTOR");
    }

    @Test
    @DisplayName("字段声明里的工具名都是真实存在的工具")
    void declaredToolNamesExist() throws Exception {
        Set<String> names = new java.util.HashSet<>();
        for (ToolExecutor t : ToolReadPermissionShadowProbeTest.readTools()) {
            names.add(t.getToolName());
        }
        assertThat(names).containsAll(ToolReadPermissionRegistry.FIELD_DECLARATIONS.keySet());
    }
}
