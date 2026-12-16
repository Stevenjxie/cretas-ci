package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.cretas.aims.service.reports.OperatingReportAssembler;
import com.cretas.aims.service.reports.OperatingReportGrossMarginQuery;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * 销售订单明细的期间销售额与毛利，可限定明确的销售渠道 (只读，对应意图 REPORT_SALES_MARGIN_SUMMARY)。
 *
 * <p>口径 = {@link SkuGrossMarginTool} 的「实际销售毛利」(同一条 {@link OperatingReportGrossMarginQuery} SQL):
 * 销售额 = 折后未税收入 (有售价的明细); 毛利 = 已回填成本明细的收入 − 成本, 并给成本覆盖率;
 * 缺成本的明细不当 0 成本进毛利。工艺保密产品对无权调用者整行剔除后汇总在剩余行上重算, 并说明。
 * 可见性与 SKU 毛利率、web SKU 毛利同一个判据 ({@link SkuGrossMarginTool#MARGIN_RATE_SPEC} / {@link SkuGrossMarginTool#MARGIN_AMOUNT_KEYS}):
 * 毛利率看不到 ⇒ 整份不给 (不查库); 毛利率看得到、金额看不到 ⇒ 只给毛利率, 金额字段 / 金额图 / 文字都不出;
 * 成本覆盖率与遮挡后的字段同进同出。
 */
@Component
public class ReportSalesMarginSummaryTool extends AbstractBusinessTool {

    static final int CHART_PRODUCTS = 8;
    /** Customer, product and any other narrowing condition; channel keeps its own schema entry and message. */
    private static final List<String> SCOPE_FILTERS;
    static {
        List<String> keys = new ArrayList<>(UnsupportedScopeFilters.ENTITY);
        keys.add(UnsupportedScopeFilters.OTHER);
        SCOPE_FILTERS = List.copyOf(keys);
    }
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    @Autowired
    private OperatingReportGrossMarginQuery marginQuery;

    @Autowired(required = false)
    private ProcessSecretLlmCostScope llmCostScope = ProcessSecretLlmCostScope.standalone();

    @Override
    public String getToolName() {
        return "report_sales_margin_summary";
    }

    @Override
    public String getDescription() {
        return "查询业务系统销售订单明细的折后未税销售额、销售成本、毛利金额、毛利率和成本覆盖率。"
                + "明确要查某个销售渠道的销售明细指标时选本工具，填写 channel 及完整起止日期或 period。渠道来自销售订单的显式渠道字段，与产品名、客户来源无关。"
                + "要求渠道口径时填 channelRequested=true，渠道原值或期间不明确就省略该值，执行器会请用户补充。全厂汇总未指定期间时默认本月。"
                + "按产品看毛利用 report_sku_gross_margin；一般全厂毛利或明确发货口径用 report_shipped_gross_profit；利润表和净利润用已过账利润表。"
                + "毛利只算已回填成本的明细。用户指定的客户、产品或其他限制仍须传入相应参数，由执行器说明支持范围。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        // The group decision supplies channel and scope. Generic extraction may fill dates only.
        return ReportToolSchemas.withOptionalExtraction(Map.of(
                com.cretas.aims.service.execution.ToolDispatchService.STRUCTURED_DATES, true,
                com.cretas.aims.service.execution.ToolDispatchService.EXTRACT_OPTIONAL_ONLY, List.of("startDate", "endDate"),
                "type", "object",
                "properties", UnsupportedScopeFilters.withDeclared(Map.of(
                        "startDate", Map.of("type", "string", "format", "date", "description", "所查销售期间的起始日期（含），yyyy-MM-dd"),
                        "endDate", Map.of("type", "string", "format", "date", "description", "所查销售期间的截止日期（含），yyyy-MM-dd"),
                        "period", Map.of("type", "string", "description", "快捷周期: last_week / this_week / this_month / last_month；与日期同时给时以日期为准"),
                        "channel", Map.of("type", "string", "description", "用户指定的单一实际销售渠道原值。与产品和客户来源是独立维度，未明确时省略"),
                        "channelRequested", Map.of("type", "boolean", "description", "用户要求按销售渠道查询时为 true，渠道原值缺失时也填 true；全厂合计时省略")
                ), SCOPE_FILTERS),
                "required", List.of()));
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    protected LocalDate today() {
        return LocalDate.now();
    }

    @Override
    @SuppressWarnings("unchecked")
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params,
                                            Map<String, Object> context) throws Exception {
        LocalDate today = today();
        String startText = blank(getString(params, "startDate"));
        String endText = blank(getString(params, "endDate"));
        String period = blank(getString(params, "period"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("source", "sales_order_items");
        data.put("grain", "sales_order_line");
        boolean channelRequested = params.containsKey("channel") || Boolean.TRUE.equals(params.get("channelRequested"));
        String channel = params.get("channel") instanceof String value
                && UnsupportedScopeFilters.requested(params, List.of(UnsupportedScopeFilters.CHANNEL)) ? value.strip() : null;
        // A customer / product / other filter is refused before any channel or period follow-up: asking for the
        // period first would let the next turn answer without the filter (BI-ASK-Q28-R3-1211).
        if (UnsupportedScopeFilters.requested(params, SCOPE_FILTERS)) {
            return buildSimpleResult(com.cretas.aims.i18n.ChatReadMessages.text("salesMargin.unsupportedDimensions"), data);
        }
        if (channelRequested && channel == null) {
            return buildSimpleResult("请指定一个明确的销售渠道，才能汇总渠道销售明细。", data);
        }
        if (channel != null && ((startText == null) != (endText == null) || (startText == null && period == null))) {
            return buildSimpleResult("请指定完整的销售期间（起止日期或相对周期），才能汇总渠道销售明细。", data);
        }
        LocalDate start;
        LocalDate end;
        if (startText != null || endText != null) {
            end = endText != null ? parse(endText) : today;
            start = startText != null ? parse(startText) : end.withDayOfMonth(1);
        } else if (period != null) {
            LocalDate[] r = ReportCostQueryTool.periodRange(period, today);
            start = r[0];
            end = r[1];
        } else {
            start = today.withDayOfMonth(1);
            end = today;
        }
        if (start.isAfter(end)) {
            throw new IllegalArgumentException("开始日期不能晚于结束日期");
        }
        boolean showAmounts = replyShowsAmounts(context, SkuGrossMarginTool.MARGIN_AMOUNT_KEYS);
        boolean showCoverage = replyShowsAmount(context, "costCoverage");

        data.put("period", Map.of("startDate", start.toString(), "endDate", end.toString()));
        if (channel != null) {
            data.put("channel", channel);
        }
        String heading = start + " 至 " + end + (channel == null ? "" : " 渠道「" + channel + "」");
        data.put("basis", "销售额 = 销售订单明细折后未税收入（有售价的明细）；毛利 = 已回填成本明细的收入 − 成本；与 SKU 毛利率「实际销售毛利」同口径");
        boolean priceView = replyShowsPriceSpec(context, SkuGrossMarginTool.MARGIN_RATE_SPEC);
        boolean marginHidden = !priceView || !replyShowsAmount(context, "marginRate");
        // 「销售额是多少」也走本工具 (#1853): 看不到毛利的角色, 销售额只要「revenue」本身看得见就照给, 毛利 / 成本 / 覆盖率一个字不写
        boolean salesOnly = marginHidden && (channel == null || priceView) && replyShowsAmount(context, "revenue");
        if (marginHidden && !salesOnly) {
            data.put("marginHidden", true);
            return buildSimpleResult(heading + " 的" + SkuGrossMarginTool.MARGIN_RATE_HIDDEN_MESSAGE, data);
        }

        ProcessSecretLlmCostScope.Excluded secret = llmCostScope == null
                ? ProcessSecretLlmCostScope.Excluded.NONE : llmCostScope.forCurrentCaller(factoryId);
        Map<String, Object> payload = channel == null ? marginQuery.fetch(factoryId, start, end)
                : marginQuery.fetchForChannel(factoryId, start, end, channel);
        Map<String, Object> view = OperatingReportGrossMarginQuery.withoutProducts(
                payload, secret.withheldProducts(), secret.protectedProductTypeIds(), false);
        Map<String, Object> summary = (Map<String, Object>) view.get("summary");
        List<Map<String, Object>> rank = (List<Map<String, Object>>) view.get("rank");
        int excludedRows = ((Number) view.get("excludedRowCount")).intValue();
        // 对外只报真正受保护的产品个数 (行数含计划锚点 / 同计划联产的普通产品, 会暴露联产结构)
        int excludedProtected = ((Number) view.get("excludedProtectedProductCount")).intValue();

        if (rank.isEmpty()) {
            if (channel != null && excludedProtected == 0) {
                return buildSimpleResult(heading + "的销售明细无法核验（渠道维度未启用或没有匹配记录），"
                        + "无法计算该渠道的销售额、成本或毛利。", data);
            }
            return buildSimpleResult(heading + " 没有可统计的销售记录"
                    + (excludedProtected > 0 ? "（" + ProcessSecretLlmCostScope.note(excludedProtected) + "）" : "")
                    + "，销售额和毛利无从计算。", data);
        }

        BigDecimal revenue = OperatingReportAssembler.number(summary.get("revenue"));
        BigDecimal costedRevenue = OperatingReportAssembler.number(summary.get("costedRevenue"));
        BigDecimal cost = OperatingReportAssembler.number(summary.get("cost"));
        BigDecimal profit = OperatingReportAssembler.number(summary.get("grossProfit"));
        BigDecimal margin = pct(OperatingReportAssembler.number(summary.get("marginRate")));
        BigDecimal coverage = pct(OperatingReportAssembler.number(summary.get("costCoverage")));

        data.put("productCount", summary.get("productCount"));
        data.put("excludedProductCount", excludedProtected);
        if (salesOnly) {
            data.put("marginHidden", true);
            data.put("revenue", money(revenue));
            StringBuilder only = new StringBuilder();
            only.append(heading).append(" 销售额 ¥").append(money(revenue)).append("（共 ")
                    .append(summary.get("productCount")).append(" 个产品）。毛利按当前账号的权限配置不显示。");
            if (excludedProtected > 0) {
                only.append("\n").append(ProcessSecretLlmCostScope.note(excludedProtected));
            }
            return buildSimpleResult(only.toString(), data);
        }
        int pending = OperatingReportGrossMarginQuery.pendingCount(summary);
        if (pending > 0) {
            data.put("pendingProductionCostCount", pending);
            data.put("costStatus", ShippedGrossProfitDTO.COST_PENDING);
        }
        if (!showAmounts) {
            return amountsHiddenResult(heading, summary, margin, showCoverage ? coverage : null, excludedProtected, rank, data);
        }
        data.put("revenue", money(revenue));
        data.put("costedRevenue", money(costedRevenue));
        data.put("cost", money(cost));
        data.put("grossProfit", money(profit));
        data.put("marginRate", margin);
        data.put("costCoverage", coverage);

        List<Map<String, Object>> byRevenue = new ArrayList<>(rank);
        byRevenue.sort((a, b) -> zero(OperatingReportAssembler.number(b.get("revenue")))
                .compareTo(zero(OperatingReportAssembler.number(a.get("revenue")))));
        List<Map<String, Object>> top = new ArrayList<>();
        for (Map<String, Object> r : byRevenue) {
            if (top.size() >= CHART_PRODUCTS) break;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("productTypeId", r.get("productTypeId"));
            row.put("productName", r.get("productName"));
            row.put("revenue", money(zero(OperatingReportAssembler.number(r.get("revenue")))));
            row.put("grossProfit", money(OperatingReportAssembler.number(r.get("grossProfit"))));
            row.put("pendingProductionCostCount", OperatingReportGrossMarginQuery.pendingCount(r));
            row.put("marginRate", pct(OperatingReportAssembler.number(r.get("marginRate"))));
            top.add(row);
        }
        data.put("products", top);
        data.put("charts", List.of(chart(top)));

        StringBuilder sb = new StringBuilder();
        sb.append(heading).append(" 销售额 ¥").append(money(revenue)).append("（共 ")
                .append(summary.get("productCount")).append(" 个产品）。");
        if (pending > 0) {
            sb.append("\n").append(OperatingReportGrossMarginQuery.pendingReason(pending));
        } else if (cost == null || margin == null) {
            sb.append("\n没有已回填成本的销售明细，毛利和毛利率算不出，不估算。");
        } else {
            sb.append("\n毛利 ¥").append(money(profit)).append("，毛利率 ").append(margin).append("%（已回填成本明细的收入 ¥")
                    .append(money(costedRevenue)).append("，成本 ¥").append(money(cost)).append("，成本覆盖 ")
                    .append(coverage).append("% 的销售额）。");
            if (coverage != null && coverage.compareTo(HUNDRED) < 0) {
                sb.append("未回填成本的明细没有计入毛利，实际毛利可能与此不同。");
            }
        }
        if (excludedProtected > 0) {
            sb.append("\n").append(ProcessSecretLlmCostScope.note(excludedProtected));
        }
        if (pending == 0) sb.append("\n口径：与 SKU 毛利率「实际销售毛利」一致（折后未税收入；毛利只算已回填成本的明细）。");
        return buildSimpleResult(sb.toString(), data);
    }

    /**
     * 过了工具门、但金额按权限配置看不到: 与 SKU 毛利率给同样多 —— 毛利率、成本覆盖率、各产品毛利率照给,
     * 销售额 / 成本 / 毛利金额字段不放、文字里不写、金额图不出。
     */
    private Map<String, Object> amountsHiddenResult(String heading, Map<String, Object> summary,
                                                    BigDecimal margin, BigDecimal coverage, int excludedProtected,
                                                    List<Map<String, Object>> rank, Map<String, Object> data) {
        data.put("marginRate", margin);
        if (coverage != null) {
            data.put("costCoverage", coverage);
        }
        data.put("amountsHidden", true);
        List<Map<String, Object>> products = new ArrayList<>();
        for (Map<String, Object> r : rank) {
            if (products.size() >= CHART_PRODUCTS) break;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("productTypeId", r.get("productTypeId"));
            row.put("productName", r.get("productName"));
            row.put("pendingProductionCostCount", OperatingReportGrossMarginQuery.pendingCount(r));
            row.put("marginRate", pct(OperatingReportAssembler.number(r.get("marginRate"))));
            products.add(row);
        }
        data.put("products", products);

        StringBuilder sb = new StringBuilder();
        sb.append(heading).append(" 共 ").append(summary.get("productCount")).append(" 个产品有销售。");
        int pending = OperatingReportGrossMarginQuery.pendingCount(summary);
        if (pending > 0) {
            sb.append("\n").append(OperatingReportGrossMarginQuery.pendingReason(pending));
        } else if (margin == null) {
            sb.append("\n没有已回填成本的销售明细，毛利率算不出，不估算。");
        } else {
            sb.append("\n毛利率 ").append(margin).append("%（只算已回填成本的明细");
            if (coverage != null) {
                // 成本覆盖率只在字段经遮挡层后仍在时才写 (文字与字段同进同出, #1788 审查 M2)
                sb.append("，成本覆盖 ").append(coverage).append("% 的销售额");
            }
            sb.append("）。未回填成本的明细不计入毛利。");
        }
        sb.append("\n销售额、成本、毛利金额按当前账号的权限配置不显示（毛利率与 web「SKU 毛利」同一判定照给）。");
        if (excludedProtected > 0) {
            sb.append("\n").append(ProcessSecretLlmCostScope.note(excludedProtected));
        }
        if (pending == 0) sb.append("\n口径：与 SKU 毛利率「实际销售毛利」一致（折后未税收入；毛利只算已回填成本的明细）。");
        return buildSimpleResult(sb.toString(), data);
    }

    private static Map<String, Object> chart(List<Map<String, Object>> top) {
        List<String> names = new ArrayList<>();
        List<BigDecimal> revenue = new ArrayList<>();
        List<BigDecimal> profit = new ArrayList<>();
        for (Map<String, Object> r : top) {
            names.add(String.valueOf(r.get("productName")));
            revenue.add((BigDecimal) r.get("revenue"));
            profit.add((BigDecimal) r.get("grossProfit"));
        }
        Map<String, Object> option = new LinkedHashMap<>();
        option.put("tooltip", Map.of("trigger", "axis"));
        option.put("legend", Map.of("bottom", 0));
        option.put("grid", Map.of("left", 60, "right", 20, "bottom", 80, "containLabel", true));
        option.put("xAxis", Map.of("type", "category", "data", names, "axisLabel", Map.of("interval", 0, "rotate", 25)));
        option.put("yAxis", Map.of("type", "value", "name", "元"));
        option.put("series", List.of(
                Map.of("type", "bar", "name", "销售额", "data", revenue),
                Map.of("type", "bar", "name", "毛利", "data", profit)));
        return Map.of("type", "bar", "title", "产品销售额与毛利（元，销售额前 " + top.size() + "）", "option", option);
    }

    private static BigDecimal zero(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static BigDecimal money(BigDecimal v) {
        return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
    }

    private static BigDecimal pct(BigDecimal ratio) {
        return ratio == null ? null : ratio.multiply(HUNDRED).setScale(2, RoundingMode.HALF_UP);
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static LocalDate parse(String s) {
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("日期格式应为 yyyy-MM-dd: " + s);
        }
    }

    /** 与 SKU 毛利率同口径 (web 财务模块门): finance:read | finance:read_write, 中央 ToolRbacEnforcer 判定。 */
    @Override
    public boolean requiresPermission() {
        return true;
    }

    @Override
    public Set<String> getRequiredPermissions() {
        return Set.of("finance:read", "finance:read_write");
    }

    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    @Override
    public ActionType getActionType() {
        return ActionType.READ;
    }

    @Override
    public RiskLevel getRiskLevel() {
        return RiskLevel.LOW;
    }

    @Override
    public boolean supportsPreview() {
        return false;
    }

    @Override
    public String getVersion() {
        return "1.0.0";
    }

    @Override
    public Set<String> getDomainTags() {
        return Set.of("report", "sales");
    }
}
