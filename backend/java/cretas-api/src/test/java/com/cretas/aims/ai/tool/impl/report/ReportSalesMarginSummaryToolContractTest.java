package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.cretas.aims.service.reports.OperatingReportGrossMarginQuery;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class ReportSalesMarginSummaryToolContractTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 11, 14);
    private final ObjectMapper mapper = new ObjectMapper();
    private ReportSalesMarginSummaryTool tool;
    private OperatingReportGrossMarginQuery query;

    @AfterEach
    void priceContextMustNotLeak() {
        assertFalse(AiBiToolTestSupport.clearPriceContextReportingLeak(), "测试后价格可见性上下文仍是隐藏态 = 泄漏");
    }

    @BeforeEach
    void setUp() {
        query = mock(OperatingReportGrossMarginQuery.class);
        tool = new ReportSalesMarginSummaryTool() {
            @Override
            protected LocalDate today() {
                return TODAY;
            }
        };
        ReflectionTestUtils.setField(tool, "marginQuery", query);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", AiBiToolTestSupport.priceView(true));
        ReflectionTestUtils.setField(tool, "llmCostScope", ProcessSecretLlmCostScope.standalone());
    }

    private static Map<String, Object> row(String id, String name, String revenue, String costedRevenue, String cost) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("product_type_id", id);
        r.put("product_name", name);
        r.put("unit", "kg");
        r.put("total_qty", new BigDecimal("10"));
        r.put("order_count", 1);
        r.put("line_count", 1);
        r.put("costed_line_count", cost == null ? 0 : 1);
        r.put("zero_cost_line_count", 0);
        r.put("missing_price_line_count", 0);
        r.put("revenue", new BigDecimal(revenue));
        r.put("costed_revenue", new BigDecimal(costedRevenue));
        r.put("cost", cost == null ? null : new BigDecimal(cost));
        return r;
    }

    private void stub(List<Map<String, Object>> rows) {
        when(query.fetch(eq("F1"), eq(LocalDate.of(2026, 11, 1)), eq(TODAY)))
                .thenReturn(OperatingReportGrossMarginQuery.payload(rows, false));
    }

    @Test
    void pendingCostBlocksPartialProfitEvenWithKnownProducts() throws Exception {
        var mixed = row("A", "mixed", "119", "20", "6");
        mixed.put("pending_count", 2);
        stub(List.of(mixed, row("B", "known", "20", "20", "6")));
        var result = run().path("data");
        var data = result.path("data");
        assertEquals(139.0, data.path("revenue").asDouble(), 0.001);
        assertEquals(2, data.path("pendingProductionCostCount").asInt());
        assertFalse(data.hasNonNull("grossProfit"));
        assertFalse(data.hasNonNull("marginRate"));
        assertEquals(ShippedGrossProfitDTO.COST_PENDING, data.path("costStatus").asText());
        assertTrue(result.path("message").asText().contains(
                com.cretas.aims.service.finance.FinanceReportText.say("shipped.unavailable.costPending", 2)));
    }

    private JsonNode run() throws Exception {
        return run("{}");
    }

    private JsonNode run(String args) throws Exception {
        return mapper.readTree(tool.execute(ToolCall.of("t1", "report_sales_margin_summary", args), Map.of("factoryId", "F1", "userId", 1L)));
    }

    @Test
    void explicitPreviousMonthDatesReachSalesQueryAndOverrideRelativePeriod() throws Exception {
        LocalDate start = LocalDate.of(2026, 10, 1);
        LocalDate end = LocalDate.of(2026, 10, 31);
        when(query.fetch("F1", start, end))
                .thenReturn(OperatingReportGrossMarginQuery.payload(
                        List.of(row("A", "卤牛肉", "230", "230", "100")), false));
        JsonNode properties = mapper.valueToTree(tool.getParametersSchema().get("properties"));
        assertEquals("date", properties.path("startDate").path("format").asText());
        assertEquals("date", properties.path("endDate").path("format").asText());

        String args = mapper.writeValueAsString(Map.of(
                "startDate", start.toString(), "endDate", end.toString(), "period", "this_month"));
        JsonNode result = mapper.readTree(tool.execute(
                ToolCall.of("t1", "report_sales_margin_summary", args), Map.of("factoryId", "F1", "userId", 1L)));
        JsonNode data = result.path("data").path("data");
        assertEquals(start.toString(), data.path("period").path("startDate").asText());
        assertEquals(end.toString(), data.path("period").path("endDate").asText());
        assertEquals(230.0, data.path("revenue").asDouble(), 0.001);
        verify(query).fetch("F1", start, end);
        verifyNoMoreInteractions(query);
    }

    @ParameterizedTest
    @CsvSource({
            "2026-10-31, 2026-10-01, 开始日期不能晚于结束日期",
            "2026-02-30, 2026-10-31, 日期格式应为 yyyy-MM-dd",
            "2026-10-01, 2026/10/31, 日期格式应为 yyyy-MM-dd"
    })
    void rejectsReversedOrInvalidDatesBeforeReadingSales(String start, String end, String error) throws Exception {
        JsonNode result = run(mapper.writeValueAsString(Map.of(
                "startDate", start, "endDate", end, "period", "this_month")));

        verifyNoInteractions(query);
        assertFalse(result.path("success").asBoolean(true), result::toString);
        assertTrue(result.path("error").asText().contains(error), result::toString);
    }

    private JsonNode run(Map<String, Object> params) throws Exception {
        return mapper.readTree(tool.execute(
                ToolCall.of("t1", "report_sales_margin_summary", mapper.writeValueAsString(params)),
                Map.of("factoryId", "F1", "userId", 1L)));
    }

    @ParameterizedTest
    @CsvSource({"customerName,某客户", "customerId,C1", "productName,某产品", "productId,P1", "sku,S1", "skuId,S1",
            "otherFilter,华东地区", "otherFilter,张三业务员"})
    void refusesCustomerProductOrOtherFilterInsteadOfReturningWholeFactoryFigures(String key, String value) throws Exception {
        when(query.fetch(eq("F1"), eq(LocalDate.of(2026, 10, 1)), eq(LocalDate.of(2026, 10, 31))))
                .thenReturn(OperatingReportGrossMarginQuery.payload(
                        List.of(row("system-sentinel", "系统哨兵", "2400", "2400", "1340")), false));
        JsonNode result = run(Map.of("startDate", "2026-10-01", "endDate", "2026-10-31", key, value)).path("data");
        assertTrue(result.path("message").asText().contains("不能按客户、产品或其他条件筛选"), result::toString);
        assertFalse(result.toString().contains("2400"), result::toString);
        assertFalse(result.toString().contains("1340"), result::toString);
        verifyNoInteractions(query);
        @SuppressWarnings("unchecked") Map<String, Object> properties =
                (Map<String, Object>) tool.getParametersSchema().get("properties");
        assertTrue(properties.containsKey(key), "refused filter must be declared so extraction can surface it: " + key);
    }

    @ParameterizedTest
    @CsvSource({
            "missing-channel,请指定一个明确的销售渠道",
            "missing-period,请指定完整的销售期间",
            "partial-period,请指定完整的销售期间"
    })
    void incompleteChannelScopeNeverReturnsWholeFactoryAmounts(String scenario, String refusal) throws Exception {
        var arguments = new LinkedHashMap<String, Object>();
        arguments.put("channelRequested", true);
        switch (scenario) {
            case "missing-channel" -> arguments.put("period", "last_month");
            case "missing-period" -> arguments.put("channel", "门店");
            case "partial-period" -> {
                arguments.put("channel", "门店");
                arguments.put("startDate", "2026-10-01");
            }
            default -> throw new AssertionError(scenario);
        }
        when(query.fetch("F1", LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)))
                .thenReturn(OperatingReportGrossMarginQuery.payload(
                        List.of(row("system-sentinel", "系统哨兵", "2400", "2400", "1340")), false));
        JsonNode result = run(arguments).path("data");
        assertTrue(result.path("message").asText().contains(refusal), result::toString);
        assertFalse(result.path("data").has("cost"), result::toString);
        verifyNoInteractions(query);
    }

    @Test
    void q31_usesSeptemberSalesLinesAndSubtractsCost() throws Exception {
        LocalDate start = LocalDate.of(2026, 9, 1);
        LocalDate end = LocalDate.of(2026, 9, 30);
        when(query.fetch("F1", start, end)).thenReturn(OperatingReportGrossMarginQuery.payload(List.of(
                row("A", "松子脆", "1440", "1440", "840"),
                row("B", "柚香片", "720", "720", "420"),
                row("C", "紫米丸", "250", "250", "165")), false));
        JsonNode result = run(Map.of("startDate", start.toString(), "endDate", end.toString())).path("data").path("data");
        System.out.println("Q31 source=" + result.path("source") + ", grossProfit=" + result.path("grossProfit"));
        assertEquals("sales_order_items", result.path("source").asText());
        assertEquals("sales_order_line", result.path("grain").asText());
        assertEquals(985.0, result.path("grossProfit").asDouble(), 0.001);
        org.mockito.Mockito.verify(query).fetch("F1", start, end);
    }

    @Test
    void revenueProfitAndMargin_matchHandComputed_withCoverage() throws Exception {
        // A: 收入1000 成本600 → 毛利400; B: 收入500 成本300 → 200; C: 收入200 无成本 (不进毛利)
        stub(List.of(row("A", "卤牛肉", "1000", "1000", "600"), row("B", "酱鸭", "500", "500", "300"), row("C", "鸭脖", "200", "0", null)));
        JsonNode r = run();
        JsonNode d = r.get("data").get("data");
        assertEquals(1700.0, d.get("revenue").asDouble(), 0.001);
        assertEquals(900.0, d.get("cost").asDouble(), 0.001);
        assertEquals(600.0, d.get("grossProfit").asDouble(), 0.001);   // 1500-900
        assertEquals(40.0, d.get("marginRate").asDouble(), 0.001);     // 600/1500
        assertEquals(88.24, d.get("costCoverage").asDouble(), 0.01);   // 1500/1700
        assertEquals("卤牛肉", d.get("products").get(0).get("productName").asText());
        assertEquals(1, d.get("charts").size());
        assertTrue(r.get("data").get("message").asText().contains("未回填成本的明细没有计入毛利"));
    }

    @Test
    void noCostAtAll_saysCannotComputeMargin() throws Exception {
        stub(List.of(row("C", "鸭脖", "200", "0", null)));
        JsonNode r = run();
        assertEquals(200.0, r.get("data").get("data").get("revenue").asDouble(), 0.001);
        assertFalse(r.get("data").get("data").has("marginRate") && !r.get("data").get("data").get("marginRate").isNull());
        assertTrue(r.get("data").get("message").asText().contains("算不出"));
    }

    @Test
    void noSales_saysNoneNotZero() throws Exception {
        stub(List.of());
        JsonNode r = run();
        assertTrue(r.get("data").get("message").asText().contains("没有可统计的销售记录"));
        assertFalse(r.get("data").get("data").has("revenue"));
    }

    @Test
    void callerWithoutPriceView_getsNoRateAndNoAmounts_andNoQueryRuns() throws Exception {
        // 毛利率与 web SKU 毛利同一口径 (价格查看): 看不到 ⇒ 整份不给 (#1788 审查 H1)
        ReflectionTestUtils.setField(tool, "priceView", AiBiToolTestSupport.priceView(false, false));
        JsonNode r = run();
        JsonNode d = r.get("data").get("data");
        assertFalse(d.has("revenue") || d.has("grossProfit") || d.has("marginRate") || d.has("charts"), d.toString());
        assertTrue(r.get("data").get("message").asText().contains("毛利率按当前账号的权限配置不显示"));
        org.mockito.Mockito.verify(query, org.mockito.Mockito.never()).fetch(any(), any(), any());
    }

    @Test
    void callerSeesSalesButNotMargin_stillGetsSalesAmount_noMarginNoCost() throws Exception {
        // 审查 M1: 「销售额是多少」改走本工具后, 能看销售额、看不到毛利的角色仍要有答案
        ReflectionTestUtils.setField(tool, "priceView", AiBiToolTestSupport.priceView(true, false));
        stub(List.of(row("A", "卤牛肉", "1000", "1000", "600")));
        JsonNode r = run();
        JsonNode d = r.get("data").get("data");
        String msg = r.get("data").get("message").asText();
        assertTrue(msg.contains("销售额 ¥1000"), msg);
        assertTrue(msg.contains("毛利按当前账号的权限配置不显示"), msg);
        assertFalse(d.has("grossProfit") || d.has("marginRate") || d.has("cost") || d.has("costCoverage") || d.has("charts"), d.toString());
        assertFalse(msg.contains("600") || msg.contains("40.0"), msg);
    }

    @Test
    void callerWithRateButWithoutAmountView_getsRateOnly_noAmountsNoCoverage() throws Exception {
        ReflectionTestUtils.setField(tool, "priceView", AiBiToolTestSupport.priceView(false, true));
        stub(List.of(row("A", "卤牛肉", "1000", "1000", "600")));
        JsonNode r = run();
        JsonNode d = r.get("data").get("data");
        // 金额 (销售额 / 成本 / 毛利) 与金额图不出; 成本覆盖率按它自己的键问 (遮挡层会清掉它) —— 字段、文字都没有
        assertFalse(d.has("revenue") || d.has("cost") || d.has("costedRevenue") || d.has("grossProfit")
                || d.has("charts") || d.has("costCoverage"), d.toString());
        String msg = r.get("data").get("message").asText();
        assertFalse(msg.contains("1000") || msg.contains("600") || msg.contains("400") || msg.contains("¥")
                || msg.contains("成本覆盖"), msg);
        assertTrue(msg.contains("金额按当前账号的权限配置不显示"), msg);
        assertEquals(40.0, d.get("marginRate").asDouble(), 0.001);
        assertTrue(msg.contains("毛利率 40.00%"), msg);
    }

    @Test
    void nonFinanceRoleIsDeniedByEnforcer_financeHolderAllowed() {
        assertEquals(ToolExecutor.AccessMode.READ, tool.getAccessMode());
        assertTrue(tool.requiresPermission());
        assertEquals(Set.of("finance:read", "finance:read_write"), tool.getRequiredPermissions());
        assertFalse(AiBiToolTestSupport.enforcerAllows(tool, Set.of("production:read", "analytics:read_write")));
        assertTrue(AiBiToolTestSupport.enforcerAllows(tool, Set.of("finance:read")));
    }

    @Test
    void protectedProductIsRemovedAndTotalsRecomputedOnRemainingRows_countIsRealProtectedOnly() throws Exception {
        ProcessSecretLlmCostScope scope = mock(ProcessSecretLlmCostScope.class);
        // B 是受保护产品; C 是与它同计划联产的普通产品 (withheld 但不是 protected, 不能计入保密产品个数)
        when(scope.forCurrentCaller("F1")).thenReturn(new ProcessSecretLlmCostScope.Excluded(
                Set.of("B"), Set.of(), Set.of("B"), Map.of(), Set.of("C")));
        ReflectionTestUtils.setField(tool, "llmCostScope", scope);
        stub(List.of(row("A", "卤牛肉", "1000", "1000", "600"), row("B", "酱鸭", "500", "500", "300"), row("C", "鸭脖", "200", "200", "100")));
        JsonNode r = run();
        JsonNode d = r.get("data").get("data");
        assertEquals(1000.0, d.get("revenue").asDouble(), 0.001);       // 只剩 A
        assertEquals(400.0, d.get("grossProfit").asDouble(), 0.001);
        assertEquals(1, d.get("excludedProductCount").asInt());          // 只数 B, 不数联产的 C
        String all = r.toString();
        assertFalse(all.contains("酱鸭") || all.contains("鸭脖"));
        assertTrue(r.get("data").get("message").asText().contains("不含 1 个保密产品"));
    }

    @Test
    void onlyAnchorRowRemovedWithNoProtectedProduct_saysNothingAboutSecrecy() throws Exception {
        ProcessSecretLlmCostScope scope = mock(ProcessSecretLlmCostScope.class);
        // C 只是计划锚点 / 联产普通产品: 被剔除, 但没有真正受保护的产品 (protected 为空)
        when(scope.forCurrentCaller("F1")).thenReturn(new ProcessSecretLlmCostScope.Excluded(
                Set.of(), Set.of(), Set.of(), Map.of(), Set.of("C")));
        ReflectionTestUtils.setField(tool, "llmCostScope", scope);
        stub(List.of(row("A", "卤牛肉", "1000", "1000", "600"), row("C", "鸭脖", "200", "200", "100")));
        JsonNode r = run();
        String msg = r.get("data").get("message").asText();
        assertFalse(msg.contains("保密"), msg);
        assertEquals(0, r.get("data").get("data").get("excludedProductCount").asInt());
        assertEquals(1000.0, r.get("data").get("data").get("revenue").asDouble(), 0.001);   // C 仍被剔除
    }
}
