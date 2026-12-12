package com.cretas.aims.service.smartbi;

import com.cretas.aims.dto.smartbi.ChartConfig;
import com.cretas.aims.dto.smartbi.CostStructureSummary;
import com.cretas.aims.dto.smartbi.DashboardResponse;
import com.cretas.aims.service.finance.FinanceReportText;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Projects an authorized Gold summary into the existing pie chart shape. */
public final class CostStructureChart {
    private static final String TITLE = "成本结构分析";

    private CostStructureChart() {}

    public static ChartConfig hidden() {
        return ChartConfig.builder().options(Map.of("amountsHidden", true)).build();
    }

    public static ChartConfig from(CostStructureSummary cost) {
        if (Boolean.TRUE.equals(cost.getAmountsHidden())) return hidden();
        var chart = ChartConfig.builder().chartType("PIE").title(TITLE)
                .xAxisField("category").yAxisField("value");
        if (!Boolean.TRUE.equals(cost.getAvailable())) {
            String reason = cost.getUnavailableReason();
            if (reason == null) reason = FinanceReportText.say("costStructure.unavailable.readFailed");
            return chart.data(List.of()).options(Map.of(
                    "available", false, "unavailableReason", reason)).build();
        }
        BigDecimal total = cost.getTotalCost();
        return chart.data(List.of(
                        slice(FinanceAnalysisService.COST_CATEGORY_MATERIAL, cost.getMaterialCost(), total),
                        slice(FinanceAnalysisService.COST_CATEGORY_LABOR, cost.getLaborCost(), total),
                        slice(FinanceAnalysisService.COST_CATEGORY_OVERHEAD, cost.getOverheadCost(), total)))
                .options(Map.of("showPercentage", true, "colors", List.of("#5470c6", "#91cc75", "#fac858")))
                .build();
    }

    public static DashboardResponse attach(DashboardResponse dashboard, ChartConfig chart) {
        if (dashboard == null) return null;
        Map<String, ChartConfig> charts = new LinkedHashMap<>();
        if (dashboard.getCharts() != null) charts.putAll(dashboard.getCharts());
        charts.put(TITLE, chart);
        return dashboard.toBuilder().charts(charts).build();
    }

    private static Map<String, Object> slice(String category, BigDecimal value, BigDecimal total) {
        // A positive source total can round to zero at display precision.
        BigDecimal percentage = total.signum() > 0
                ? value.multiply(BigDecimal.valueOf(100)).divide(total, 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        return Map.of("category", category, "value", value, "percentage", percentage);
    }
}
