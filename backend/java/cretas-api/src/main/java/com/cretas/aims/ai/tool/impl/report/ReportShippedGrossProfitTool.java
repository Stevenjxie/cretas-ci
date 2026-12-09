package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.service.finance.ShippedGrossProfitChatQuery;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Whole-factory shipped revenue and gross profit, with the same access checks as the report. */
@Component
public class ReportShippedGrossProfitTool extends AbstractBusinessTool {
    @Autowired private ShippedGrossProfitChatQuery query;

    @Override public String getToolName() { return "report_shipped_gross_profit"; }
    @Override public String getDescription() {
        return "一般毛利和毛利率默认使用发货收入口径，查询本厂期间发货收入、发货成本、毛利和毛利率，默认本月；仅支持全厂口径，不支持按渠道、客户或产品筛选。按维度查询应使用支持相应筛选的销售或产品工具。利润表和净利润使用已过账利润表工具。";
    }
    @Override public Map<String, Object> getParametersSchema() {
        return Map.of("type", "object", "properties", Map.ofEntries(
                Map.entry("startDate", Map.of("type", "string", "format", "date", "description", "起始日期，含当天")),
                Map.entry("endDate", Map.of("type", "string", "format", "date", "description", "结束日期，含当天")),
                Map.entry("period", Map.of("type", "string", "description", "快捷周期 last_week、this_week、last_month、this_month；明确日期优先")),
                Map.entry("channel", Map.of("type", "string", "description", "用户指定的渠道原文；此工具不支持该筛选")),
                Map.entry("customerId", Map.of("type", "string", "description", "用户指定的客户编号；此工具不支持该筛选")),
                Map.entry("customerName", Map.of("type", "string", "description", "用户指定的客户名称；此工具不支持该筛选")),
                Map.entry("productId", Map.of("type", "string", "description", "用户指定的产品编号；此工具不支持该筛选")),
                Map.entry("productName", Map.of("type", "string", "description", "用户指定的产品名称；此工具不支持该筛选")),
                Map.entry("sku", Map.of("type", "string", "description", "用户指定的 SKU；此工具不支持该筛选")),
                Map.entry("skuId", Map.of("type", "string", "description", "用户指定的 SKU 编号；此工具不支持该筛选")),
                Map.entry("otherFilter", Map.of("type", "string", "description", "用户指定的其他非时间筛选条件原文；此工具不支持"))), "required", List.of());
    }
    @Override protected List<String> getRequiredParameters() { return List.of(); }
    @Override protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        for (String dimension : List.of("channel", "customerId", "customerName", "productId", "productName", "sku", "skuId", "otherFilter")) {
            Object value = params.get(dimension);
            if (value != null && !value.toString().isBlank()) {
                return buildSimpleResult(com.cretas.aims.i18n.ChatReadMessages.text("shippedProfit.unsupportedDimensions"), Map.of());
            }
        }
        LocalDate today = LocalDate.now();
        String startText = getString(params, "startDate");
        String endText = getString(params, "endDate");
        LocalDate end = endText == null || endText.isBlank() ? today : LocalDate.parse(endText);
        LocalDate start = startText == null || startText.isBlank() ? end.withDayOfMonth(1) : LocalDate.parse(startText);
        String period = getString(params, "period");
        if ((startText == null || startText.isBlank()) && (endText == null || endText.isBlank())
                && period != null && !period.isBlank()) {
            LocalDate[] range = ReportCostQueryTool.periodRange(period, today);
            start = range[0];
            end = range[1];
        }
        ShippedGrossProfitDTO result = query.load(factoryId, start, end);
        return buildSimpleResult(query.answer(result), Map.of());
    }
    @Override public boolean requiresPermission() { return true; }
    @Override public Set<String> getRequiredPermissions() { return Set.of("finance:read", "finance:read_write"); }
    @Override public AccessMode getAccessMode() { return AccessMode.READ; }
}
