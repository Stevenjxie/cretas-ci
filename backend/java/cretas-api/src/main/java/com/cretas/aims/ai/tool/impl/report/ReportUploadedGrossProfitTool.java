package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.i18n.ChatReadMessages;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.service.finance.ShippedGrossProfitScope;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.cretas.aims.service.smartbi.FinanceAnalysisService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Explicitly requested uploaded-table profit, retaining its data-source and coverage notice. */
@Component
public class ReportUploadedGrossProfitTool extends AbstractBusinessTool {
    @Autowired private FinanceAnalysisService analysis;
    @Autowired private InsightPriceAccess prices;
    @Autowired private BusinessRowScope rows;
    @Autowired private ProcessSecretLlmCostScope secrets;

    @Override public String getToolName() { return "report_sheet_gross_profit"; }
    @Override public String getDescription() {
        return "仅在明确要求按上传的财务表或销售表计算毛利、利润分析时使用，只有整张表的期间合计，不能按渠道、客户、产品或其他条件筛选（带了筛选仍要填进对应参数，本工具会明确说明不支持）；“按上传的财务表”“上传的销售表”是本工具自己的数据来源，不是筛选条件；普通毛利使用发货毛利，净利润和利润表使用已过账利润表。";
    }
    @Override public Map<String, Object> getParametersSchema() {
        Map<String, Object> supported = new java.util.LinkedHashMap<>();
        supported.put("startDate", Map.of("type", "string", "format", "date"));
        supported.put("endDate", Map.of("type", "string", "format", "date"));
        supported.put("period", Map.of("type", "string", "description", "this_month、last_month、this_week、last_week"));
        // Extraction must stay on and fail closed: it is what carries a spoken filter to the refusal below,
        // and a failed extraction must not turn a filtered question into the whole-table figure.
        return ReportToolSchemas.withFailClosedExtraction(Map.of("type", "object",
                "properties", UnsupportedScopeFilters.withDeclared(supported, UnsupportedScopeFilters.all()),
                "required", List.of()));
    }
    @Override protected List<String> getRequiredParameters() { return List.of(); }
    @Override protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) {
        if (!com.cretas.aims.service.execution.UploadedToolScope.active()) {
            return buildSimpleResult(ChatReadMessages.text("uploadedProfit.contextRequired"), Map.of());
        }
        // Whole-table period totals only: a channel / customer / product / other filter is refused, never ignored.
        if (UnsupportedScopeFilters.requested(params, UnsupportedScopeFilters.all())) {
            return buildSimpleResult(ChatReadMessages.text("uploadedProfit.unsupportedDimensions"), Map.of());
        }
        boolean platform = com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution()
                .filter(com.cretas.aims.security.AuthenticatedActor::hasFactoryBypass).isPresent();
        if ((!platform && !prices.current(factoryId)) || !ShippedGrossProfitScope.permits(factoryId, rows, secrets)) {
            return buildSimpleResult(ChatReadMessages.text("uploadedProfit.hidden"), Map.of());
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
            start = range[0]; end = range[1];
        }
        if (end.isBefore(start) || !end.isBefore(start.plusYears(1))) {
            return buildSimpleResult(ChatReadMessages.text("shippedProfit.periodLimit"), Map.of());
        }
        var metric = analysis.getProfitMetrics(factoryId, start, end).stream()
                .filter(m -> "GROSS_PROFIT".equals(m.getMetricCode())).findFirst().orElse(null);
        String answer;
        if (metric == null) answer = ChatReadMessages.text("finance.profitUnavailable");
        else {
            answer = ChatReadMessages.profitCoverageNotice(metric);
            if (answer == null) answer = ChatReadMessages.text("finance.uploadedGrossProfit", start, end,
                    metric.getValue().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
        }
        return buildSimpleResult(answer, Map.of());
    }
    @Override public boolean requiresPermission() { return true; }
    @Override public Set<String> getRequiredPermissions() { return Set.of("finance:read", "sales:read"); }
    @Override public AccessMode getAccessMode() { return AccessMode.READ; }
}
