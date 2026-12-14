package com.cretas.aims.ai.tool.impl.report;

import com.cretas.aims.ai.tool.OperationalCostVisibility;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.BlacklakeSourceAnswer;
import com.cretas.aims.client.BlacklakeMetricClient;
import com.cretas.aims.ai.tool.impl.production.ProductionReadWindow;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Production Report Tool
 *
 * Provides production-related reports including output statistics,
 * production line efficiency, batch completion rates, and production trends.
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-07
 */
@Slf4j
@Component
public class ReportProductionTool extends AbstractBusinessTool {

    @Autowired
    private ReportService reportService;

    @Autowired
    private PriceMaskResolver priceMaskResolver;

    @Autowired
    private ExternalIntegrationService externalIntegrationService;

    @Autowired(required = false)
    private BlacklakeMetricClient blacklakeMetricClient;

    @Autowired
    @Qualifier("productionReadClock")
    private Clock clock;

    @Override
    public String getToolName() {
        return "report_production";
    }

    @Override
    public String getDescription() {
        return "获取生产报表，包含产量统计、生产线效率、批次完成率、生产趋势等数据。" +
                "适用场景：生产分析、产能评估、生产计划完成情况、班组产量对比。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        schema.put("x-llm-extract-optional", true);

        Map<String, Object> properties = new HashMap<>();

        // period: 时间周期（可选）
        Map<String, Object> period = new HashMap<>();
        period.put("type", "string");
        period.put("description", "时间周期：today(今日), week(本周), month(本月), quarter(本季度), year(本年)");
        period.put("enum", Arrays.asList("today", "week", "month", "quarter", "year"));
        period.put("default", "week");
        properties.put("period", period);

        // startDate: 开始日期（可选）
        Map<String, Object> startDate = new HashMap<>();
        startDate.put("type", "string");
        startDate.put("description", "开始日期，格式: yyyy-MM-dd");
        startDate.put("format", "date");
        properties.put("startDate", startDate);

        // endDate: 结束日期（可选）
        Map<String, Object> endDate = new HashMap<>();
        endDate.put("type", "string");
        endDate.put("description", "结束日期，格式: yyyy-MM-dd");
        endDate.put("format", "date");
        properties.put("endDate", endDate);

        schema.put("properties", properties);
        schema.put("required", Collections.emptyList());

        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return Collections.emptyList();
    }

    @Override protected boolean rejectUnknownReadFilters() { return true; }

    @Override
    protected List<String> validateRequiredParams(Map<String, Object> params) {
        if (params.containsKey("productionLineId")) return List.of("productionLineId");
        boolean start = params.containsKey("startDate");
        boolean end = params.containsKey("endDate");
        if (start != end) return List.of(start ? "endDate" : "startDate");
        try {
            if (start && LocalDate.parse(getString(params, "startDate")).isAfter(LocalDate.parse(getString(params, "endDate"))))
                return List.of("startDate", "endDate");
        } catch (RuntimeException e) {
            return List.of("startDate", "endDate");
        }
        if (params.containsKey("period") && (getString(params, "period") == null || (!getString(params, "period").isEmpty() && !Set.of("today", "week", "month", "quarter", "year").contains(getString(params, "period")))))
            return List.of("period");
        return List.of();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        log.info("执行生产报表查询 - 工厂ID: {}, 参数: {}", factoryId, params);

        // 解析时间参数
        String period = getString(params, "period", "week");
        if ("".equals(period)) period = "week";
        String startDateStr = getString(params, "startDate");
        String endDateStr = getString(params, "endDate");
        String productionLineId = getString(params, "productionLineId");

        // 计算日期范围
        LocalDate today = ProductionReadWindow.today(clock);
        LocalDate[] dateRange = calculateDateRange(period, startDateStr, endDateStr, today);
        LocalDate startDate = dateRange[0];
        LocalDate endDate = dateRange[1];

        // B476: 黑湖来源工厂的产量在黑湖快照里, 用结构化参数问 Python (成品入库良品量), 不读本系统表
        Map<String, Object> blacklake = BlacklakeSourceAnswer.answerIfBlacklake(externalIntegrationService,
                blacklakeMetricClient, factoryId, "good", null, startDate, endDate, "产量");
        if (blacklake != null) {
            blacklake.put("reportType", "PRODUCTION");
            blacklake.put("period", period);
            blacklake.put("generatedAt", today.format(DateTimeFormatter.ISO_DATE));
            return blacklake;
        }

        // 调用服务获取生产报表数据
        Map<String, Object> productionData = reportService.getProductionReport(factoryId, startDate, endDate);

        // 构建返回结果
        Map<String, Object> result = new HashMap<>();
        result.put("reportType", "PRODUCTION");
        result.put("period", period);
        result.put("startDate", startDate.format(DateTimeFormatter.ISO_DATE));
        result.put("endDate", endDate.format(DateTimeFormatter.ISO_DATE));
        result.put("generatedAt", today.format(DateTimeFormatter.ISO_DATE));
        if (OperationalCostVisibility.masked(priceMaskResolver)) {
            productionData = new HashMap<>(productionData);
            productionData.keySet().retainAll(List.of("totalOutput", "dailyOutput", "processSecretNote",
                    "excludedProtectedProductCount"));
        }
        result.put("data", productionData);

        // 添加查询条件摘要
        Map<String, Object> queryConditions = new HashMap<>();
        queryConditions.put("period", period);
        queryConditions.put("startDate", startDate.format(DateTimeFormatter.ISO_DATE));
        queryConditions.put("endDate", endDate.format(DateTimeFormatter.ISO_DATE));
        if (productionLineId != null) queryConditions.put("productionLineId", productionLineId);
        result.put("queryConditions", queryConditions);

        log.info("生产报表查询完成 - 工厂ID: {}, 日期范围: {} ~ {}", factoryId, startDate, endDate);

        return result;
    }

    /**
     * 根据period参数计算日期范围
     */
    private LocalDate[] calculateDateRange(String period, String startDateStr, String endDateStr, LocalDate today) {
        LocalDate startDate;
        LocalDate endDate = today;

        // 如果指定了日期范围，优先使用
        if (startDateStr != null && endDateStr != null) {
            startDate = LocalDate.parse(startDateStr);
            endDate = LocalDate.parse(endDateStr);
        } else {
            switch (period) {
                case "today":
                    startDate = today;
                    break;
                case "week":
                    startDate = today.minusWeeks(1);
                    break;
                case "month":
                    startDate = today.minusMonths(1);
                    break;
                case "quarter":
                    startDate = today.minusMonths(3);
                    break;
                case "year":
                    startDate = today.minusYears(1);
                    break;
                default:
                    startDate = today.minusWeeks(1);
            }
        }

        return new LocalDate[]{startDate, endDate};
    }

    @Override
    protected String getParameterQuestion(String paramName) {
        Map<String, String> questions = Map.of(
            "period", "请问您想查看哪个时间段的生产数据？可选：今日、本周、本月、本季度、本年。",
            "startDate", "请问报表的开始日期是？（格式：yyyy-MM-dd）",
            "endDate", "请问报表的结束日期是？（格式：yyyy-MM-dd）",
            "productionLineId", "此报表暂不支持按生产线筛选，请改用支持生产线筛选的查询。"
        );
        return questions.get(paramName);
    }

    @Override
    protected String getParameterDisplayName(String paramName) {
        Map<String, String> displayNames = Map.of(
            "period", "时间周期",
            "startDate", "开始日期",
            "endDate", "结束日期",
            "productionLineId", "生产线ID"
        );
        return displayNames.getOrDefault(paramName, paramName);
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    /**
     * S6 gated-data rule (2026-11-03): its data is served by endpoints gated with these codes (any-of), so the AI path admits the same callers;
     * pinned by GatedDataToolAiPathPermissionTest (strict sweep).
     */
    @Override
    public java.util.Set<String> getRequiredPermissions() {
        return java.util.Set.of("dashboard:read", "dashboard:read_write", "finance:read", "finance:read_write", "inventory:read", "inventory:read_write", "procurement:price:view", "production:read", "production:read_write", "quality:read", "quality:read_write", "warehouse:read", "warehouse:read_write");
    }
}
