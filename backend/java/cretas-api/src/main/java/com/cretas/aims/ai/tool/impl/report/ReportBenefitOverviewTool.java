package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.OperationalCostVisibility;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.ReportService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.*;

/**
 * 经营效益概览 Tool
 *
 * 获取近30天的生产效率、KPI达标率等核心经营数据。
 * 对应意图: REPORT_BENEFIT_OVERVIEW
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-03-07
 */
@Slf4j
@Component
public class ReportBenefitOverviewTool extends AbstractBusinessTool {

    @Autowired
    private ReportService reportService;

    @Autowired
    private PriceMaskResolver priceMaskResolver;

    @Override
    public String getToolName() {
        return "report_benefit_overview";
    }

    @Override
    public String getDescription() {
        return "获取经营效益概览，包含近30天的生产效率、KPI达标率等核心经营数据。" +
                "适用场景：经营效益总览、效率与KPI综合分析。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("properties", Collections.emptyMap());
        schema.put("required", Collections.emptyList());
        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        log.info("执行经营效益概览查询 - 工厂ID: {}", factoryId);

        LocalDate startDate = LocalDate.now().minusDays(30);
        LocalDate endDate = LocalDate.now();

        Map<String, Object> efficiency = reportService.getEfficiencyAnalysisReport(factoryId, startDate, endDate);
        Map<String, Object> kpi = reportService.getKPIMetrics(factoryId, endDate);

        Map<String, Object> result = new HashMap<>();
        result.put("efficiency", efficiency);
        boolean masked = OperationalCostVisibility.masked(priceMaskResolver);
        result.put("kpi", masked ? OperationalCostVisibility.publicKpi(kpi) : kpi);
        result.put("period", startDate + " 至 " + endDate);
        result.put("message", "经营效益概览获取成功，包含近30天的生产效率、KPI达标率等核心经营数据。");

        if (masked) {
            result.put("message", (result.containsKey("message") ? result.get("message") + " " : "")
                    + OperationalCostVisibility.notice());
        }
        return result;
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    /**
     * S6 gated-data rule (2026-10-29): the AI / Skill path admits exactly who the direct API admits
     * for the same data; pinned by GatedDataToolAiPathPermissionTest.
     */
    @Override
    public java.util.Set<String> getRequiredPermissions() {
        return java.util.Set.of("finance:read", "finance:read_write", "procurement:price:view");
    }
}
