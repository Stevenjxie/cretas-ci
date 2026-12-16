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
        return "一般毛利和毛利率默认使用发货收入口径：查询本厂期间发货收入、发货成本、毛利和毛利率，默认本月。只有全厂合计，不能按渠道、客户、产品或其他条件筛选；"
                + "用户带了这类筛选时仍要把筛选条件填进对应参数，本工具会明确说明不支持，不会给出全厂数字。按产品看毛利使用 report_sku_gross_margin；按明确销售渠道查询销售订单明细的销售额、成本或毛利用 report_sales_margin_summary。已发货、发货口径、本月这类口径和时间说法不是筛选条件。利润表和净利润使用已过账利润表工具。";
    }
    @Override public Map<String, Object> getParametersSchema() {
        Map<String, Object> supported = new java.util.LinkedHashMap<>();
        supported.put("startDate", Map.of("type", "string", "format", "date", "description", "起始日期，含当天"));
        supported.put("endDate", Map.of("type", "string", "format", "date", "description", "结束日期，含当天"));
        supported.put("period", Map.of("type", "string", "description", "快捷周期 last_week、this_week、last_month、this_month；明确日期优先"));
        // Generic extraction may fill dates only. Scope belongs to the structured decision.
        return ReportToolSchemas.withOptionalExtraction(Map.of(
                com.cretas.aims.service.execution.ToolDispatchService.STRUCTURED_DATES, true,
                com.cretas.aims.service.execution.ToolDispatchService.EXTRACT_OPTIONAL_ONLY, List.of("startDate", "endDate"),
                "type", "object",
                "properties", UnsupportedScopeFilters.withDeclared(supported, UnsupportedScopeFilters.all()),
                "required", List.of()));
    }
    @Override protected List<String> getRequiredParameters() { return List.of(); }
    @Override protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        // Whole-factory only: a channel / customer / product / other filter is refused, never ignored.
        if (UnsupportedScopeFilters.requested(params, UnsupportedScopeFilters.all())) {
            return buildSimpleResult(com.cretas.aims.i18n.ChatReadMessages.text("shippedProfit.unsupportedDimensions"),
                    Map.of());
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
