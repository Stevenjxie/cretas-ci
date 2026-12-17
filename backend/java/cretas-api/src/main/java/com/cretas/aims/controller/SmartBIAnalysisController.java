package com.cretas.aims.controller;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.smartbi.*;
import com.cretas.aims.entity.smartbi.enums.SmartBIIntent;
import com.cretas.aims.i18n.ChatReadMessages;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.IntentExecutorService;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.service.finance.ShippedGrossProfitChatQuery;
import com.cretas.aims.service.smartbi.*;
import com.cretas.aims.service.smartbi.GoldDashboardBuilder.GoldReadException;
import com.cretas.aims.util.DateRangeUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import com.cretas.aims.util.ErrorSanitizer;

/**
 * SmartBI Analysis Controller
 *
 * Hosts the SmartBI endpoints that remain on Java after the Phase 2A/2D
 * Java→Python migration: natural-language query and drill-down. Production /
 * quality analysis were random-mock placeholders and have been removed —
 * /analysis/production and /analysis/quality are served by Python (real gold
 * from agg_factory_batch_daily). The other migrated endpoints (sales,
 * department, region, finance, inventory, procurement, alerts, recommendations,
 * incentive plans, schema management, query templates) are routed to Python by
 * the nginx gateway and were removed in T6.5 Phase C.
 *
 * @author Cretas Team
 * @since 2026-02-11
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/smart-bi")
@Tag(name = "SmartBI Analysis", description = "SmartBI Analysis, Query and Drill-down API")
public class SmartBIAnalysisController {

    private final SalesAnalysisService salesAnalysisService;
    private final DepartmentAnalysisService departmentAnalysisService;
    private final RegionAnalysisService regionAnalysisService;
    private final FinanceAnalysisService financeAnalysisService;
    private final SmartBIIntentService intentService;
    private final InventoryHealthAnalysisService inventoryHealthAnalysisService;
    private final ProcurementAnalysisService procurementAnalysisService;
    private final SmartBIService smartBIService;

    @Autowired
    private InsightPriceAccess insightPrices;
    @Autowired
    private com.cretas.aims.service.finance.StatementAmountAccess statementAmounts;

    @Autowired
    private ShippedGrossProfitChatQuery shippedGrossProfitChatQuery;
    @Autowired
    private IntentExecutorService intentExecutorService;
    @Autowired(required = false)
    private com.cretas.aims.service.execution.UploadAnalysisEntryService uploadAnalysisEntry;
    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    public SmartBIAnalysisController(
            SalesAnalysisService salesAnalysisService,
            DepartmentAnalysisService departmentAnalysisService,
            RegionAnalysisService regionAnalysisService,
            FinanceAnalysisService financeAnalysisService,
            SmartBIIntentService intentService,
            InventoryHealthAnalysisService inventoryHealthAnalysisService,
            ProcurementAnalysisService procurementAnalysisService,
            @Autowired(required = false) SmartBIService smartBIService) {
        this.salesAnalysisService = salesAnalysisService;
        this.departmentAnalysisService = departmentAnalysisService;
        this.regionAnalysisService = regionAnalysisService;
        this.financeAnalysisService = financeAnalysisService;
        this.intentService = intentService;
        this.inventoryHealthAnalysisService = inventoryHealthAnalysisService;
        this.procurementAnalysisService = procurementAnalysisService;
        this.smartBIService = smartBIService;
    }

    // Production / Quality analysis endpoints removed: nginx routes
    // /analysis/production and /analysis/quality to Python (real gold from
    // agg_factory_batch_daily); the former Java random-mock implementations
    // were deleted in the SmartBI Python consolidation.

    // ==================== Natural Language Query ====================

    @RequirePermission({"analytics:read_write"})
    @PostMapping("/query")
    @Operation(summary = "Natural language query", description = "Query and analyze data through natural language")
    public ResponseEntity<ApiResponse<NLQueryResponse>> query(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @RequestBody NLQueryRequest request) {

        if (factoryId.isBlank()) {
            return ResponseEntity.badRequest().body(ApiResponse.error(400, "工厂参数不能为空"));
        }
        log.info("NL query: factoryId={}, query={}", factoryId,
                request.getEffectiveQuery() != null && request.getEffectiveQuery().length() > 50
                        ? request.getEffectiveQuery().substring(0, 50) + "..."
                        : request.getEffectiveQuery());

        try {
            long started = System.currentTimeMillis();
            request.setFactoryId(factoryId);

            // Gold-primary (Blacklake-sourced) factories keep the SmartBI analysis path: it is the only one that
            // reads Gold. The unified entry below answers from the factory's own tables, which for these factories
            // do not hold the sales and finance facts. A failed Gold check or read is surfaced, never answered
            // from another source.
            if (salesAnalysisService != null && salesAnalysisService.servesGoldPrimary(factoryId)) {
                NLQueryResponse answer = goldPrimaryAnswer(factoryId, request);
                if (answer != null && SmartBIIntent.QUERY_COST_ANALYSIS.getCode().equals(answer.getIntent())
                        && !InsightPriceAccess.costStructureAmountsVisible(factoryId, insightPrices)) {
                    var hidden = DashboardPriceProjection.restrict(answer);
                    hidden.setResponseText(DashboardPriceProjection.hiddenNotice());
                    hidden.setCharts(List.of(CostStructureChart.hidden()));
                    return ResponseEntity.ok(ApiResponse.success(hidden));
                }
                return ResponseEntity.ok(ApiResponse.success(projectAnswer(factoryId, answer, null)));
            }

            AuthenticatedActor actor = AuthenticatedActor.fromCurrentRequest()
                    .orElseThrow(() -> new IllegalStateException("Authenticated actor required"));
            if (!actor.hasFactoryBypass() && !factoryId.equals(actor.factoryId())) {
                throw new IllegalStateException("Authenticated actor does not belong to this factory");
            }
            if (smartBIService != null && !smartBIService.checkQuota(factoryId)) {
                throw new com.cretas.aims.exception.BusinessException(429, "今日查询配额已用完");
            }
            Map<String, Object> context = request.getContext() == null ? new HashMap<>()
                    : com.cretas.aims.ai.tool.WriteGuardService.withoutCallerConfirmation(request.getContext());
            if (request.getStartDate() != null) context.put("startDate", request.getStartDate().toString());
            if (request.getEndDate() != null) context.put("endDate", request.getEndDate().toString());
            IntentExecuteRequest unified = IntentExecuteRequest.builder()
                    .userInput(request.getEffectiveQuery()).sessionId(request.getSessionId())
                    .mode("READ").context(context).build();
            boolean verifiedUpload = false;
            Object uploadId = context.get("uploadId");
            if (uploadId != null) {
                if (uploadAnalysisEntry == null || !uploadAnalysisEntry.enabledFor(factoryId))
                    return ResponseEntity.ok(ApiResponse.error(ChatReadMessages.text("uploadedProfit.contextRequired")));
                long id;
                try { id = Long.parseLong(uploadId.toString()); }
                catch (NumberFormatException e) { return ResponseEntity.ok(ApiResponse.error(ChatReadMessages.text("uploadedProfit.contextRequired"))); }
                if (!uploadAnalysisEntry.verify(factoryId, id).ok())
                    return ResponseEntity.ok(ApiResponse.error(ChatReadMessages.text("uploadedProfit.contextRequired")));
                verifiedUpload = true;
            }
            com.cretas.aims.dto.ai.IntentExecuteResponse result;
            try (var uploadScope = verifiedUpload ? com.cretas.aims.service.execution.UploadedToolScope.open() : null) {
                result = intentExecutorService.execute(factoryId, unified, actor.id(), actor.role());
            }
            if (result == null) throw new IllegalStateException("AI decision did not return a result");
            com.cretas.aims.service.execution.CustomerTextSanitizer.sanitize(result);
            String text = result.getFormattedText() != null && !result.getFormattedText().isBlank()
                    ? result.getFormattedText() : result.getMessage();
            if (text == null || text.isBlank()) {
                return ResponseEntity.ok(ApiResponse.error("AI query did not return an answer"));
            }
            NLQueryResponse response = NLQueryResponse.builder()
                    .intent(result.getIntentCode()).intentCode(result.getIntentCode())
                    .responseText(text).message(result.getMessage()).data(result.getResultData())
                    .charts(unifiedCharts(result.getResultData()))
                    .needsClarification(result.getClarificationQuestions() != null && !result.getClarificationQuestions().isEmpty())
                    .clarificationQuestion(result.getClarificationQuestions() == null || result.getClarificationQuestions().isEmpty()
                            ? null : result.getClarificationQuestions().get(0)).build();
            String toolName = result.getMetadata() == null ? null :
                    java.util.Objects.toString(result.getMetadata().get("toolName"), null);
            NLQueryResponse projected = projectAnswer(factoryId, response, toolName);
            if (smartBIService != null) {
                smartBIService.recordUnifiedQuery(factoryId, actor.id(), request, result.getIntentCode(), toolName,
                        projected.getResponseText(), (int) (System.currentTimeMillis() - started));
            }
            return ResponseEntity.ok(ApiResponse.success(projected));
        } catch (GoldReadException e) {
            throw e;
        } catch (Exception e) {
            log.error("NL query failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Query failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    // ==================== Drill-Down ====================

    @RequirePermission({"analytics:read_write"})
    @PostMapping("/drill-down")
    @Operation(summary = "Data drill-down", description = "Multi-dimensional data drill-down analysis")
    public ResponseEntity<ApiResponse<Map<String, Object>>> drillDown(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @RequestBody DrillDownRequestDTO request) {

        log.info("Drill-down: factoryId={}, dimension={}, value={}", factoryId, request.getDimension(), request.getValue());

        try {
            if (smartBIService != null) {
                com.cretas.aims.dto.smartbi.DrillDownRequest dtoRequest =
                        com.cretas.aims.dto.smartbi.DrillDownRequest.builder()
                                .dimension(request.getDimension())
                                .filterValue(request.getValue())
                                .parentDimension(request.getParentDimension())
                                .parentValue(request.getParentValue())
                                .startDate(request.getStartDate())
                                .endDate(request.getEndDate())
                                .additionalFilters(request.getFilters() != null ? request.getFilters() : new HashMap<>())
                                .build();

                Map<String, Object> result = smartBIService.processDrillDown(factoryId, dtoRequest);
                return ResponseEntity.ok(ApiResponse.success(projectDrillDown(factoryId, result)));
            }

            Map<String, Object> result = new HashMap<>();
            result.put("dimension", request.getDimension());
            result.put("value", request.getValue());
            result.put("parentDimension", request.getParentDimension());

            LocalDate startDate = request.getStartDate() != null ? request.getStartDate() : DateRangeUtils.getStartDateOrDefault(null);
            LocalDate endDate = request.getEndDate() != null ? request.getEndDate() : DateRangeUtils.getEndDateOrDefault(null);

            switch (request.getDimension()) {
                case "region":
                    result.put("data", regionAnalysisService.getProvinceRanking(factoryId, request.getValue(), startDate, endDate));
                    result.put("nextDimension", "province");
                    break;
                case "province":
                    result.put("data", regionAnalysisService.getCityRanking(factoryId, request.getValue(), startDate, endDate));
                    result.put("nextDimension", "city");
                    break;
                case "department":
                    result.put("data", departmentAnalysisService.getDepartmentDetail(factoryId, request.getValue(), startDate, endDate));
                    result.put("nextDimension", "salesperson");
                    break;
                default:
                    result.put("message", "Unsupported drill-down dimension: " + request.getDimension());
            }

            return ResponseEntity.ok(ApiResponse.success(projectDrillDown(factoryId, result)));
        } catch (Exception e) {
            log.error("Drill-down failed", e);
            return ResponseEntity.ok(ApiResponse.error("Drill-down failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    // ==================== Internal DTOs ====================

    /**
     * Drill-down request DTO (controller-specific, maps to dto.smartbi.DrillDownRequest)
     */
    @Data
    public static class DrillDownRequestDTO {
        private String dimension;
        private String value;
        private String parentDimension;
        private String parentValue;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
        private LocalDate startDate;
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
        private LocalDate endDate;
        private Map<String, Object> filters;
    }

    /** The SmartBI analysis answer (Gold-aware services), unchanged from before the unified entry. */
    private NLQueryResponse goldPrimaryAnswer(String factoryId, NLQueryRequest request) {
        if (smartBIService != null) {
            return smartBIService.processQuery(factoryId, null, request);
        }
        IntentResult intentResult = intentService.recognizeIntent(request.getEffectiveQuery(), request.getContext());
        NLQueryResponse response = NLQueryResponse.builder()
                .intent(intentResult.getIntent() != null ? intentResult.getIntent().name() : "UNKNOWN")
                .parameters(intentResult.getParameters())
                .build();
        response.setResponseText(executeQueryByIntent(factoryId, intentResult, request));
        response.setFollowUpQuestions(generateFollowUpQuestions(intentResult));
        return response;
    }

    // ==================== Price projection ====================

    private List<ChartConfig> unifiedCharts(Object data) {
        if (data instanceof DashboardResponse dashboard) return dashboard.getChartList();
        if (!(data instanceof Map<?, ?> map)) return null;
        Object charts = map.get("charts");
        if (!(charts instanceof List<?> list)) return null;
        List<ChartConfig> result = new java.util.ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> chart) || !(chart.get("option") instanceof Map<?, ?> option)
                    || !(chart.get("type") instanceof String type) || type.isBlank()) continue;
            Map<String, Object> options = new HashMap<>();
            option.forEach((key, value) -> options.put(String.valueOf(key), value));
            result.add(ChartConfig.builder().chartType(type)
                    .title(chart.get("title") == null ? null : chart.get("title").toString()).options(options).build());
        }
        return result.isEmpty() ? null : result;
    }

    private boolean amountsVisible(String factoryId) {
        return InsightPriceAccess.platformDashboardReader().isPresent()
                || (insightPrices != null && insightPrices.current(factoryId));
    }

    private NLQueryResponse projectAnswer(String factoryId, NLQueryResponse answer, String toolName) {
        if (answer != null && "report_shipped_gross_profit".equals(toolName)) {
            if (insightPrices != null && insightPrices.currentFinance(factoryId)) return answer;
            if (insightPrices == null || !insightPrices.currentShippedRevenue(factoryId)) {
                return DashboardPriceProjection.restrict(answer);
            }
            // ShippedGrossProfitChatQuery renders the projected DTO. Do not forward raw tool
            // data, charts or a second unprojected message to a revenue-only reader.
            return NLQueryResponse.builder().intent(answer.getIntent()).intentCode(answer.getIntentCode())
                    .responseText(answer.getResponseText()).build();
        }
        if (answer != null && answer.getIntentCode() != null && java.util.Set.of("INCOME_STATEMENT_QUERY", "BALANCE_SHEET_QUERY",
                "CASHFLOW_STATEMENT_QUERY").contains(answer.getIntentCode())) {
            return statementAmounts != null && statementAmounts.canView(factoryId, null)
                    ? answer : DashboardPriceProjection.restrict(answer);
        }
        return amountsVisible(factoryId)
                ? answer : DashboardPriceProjection.restrict(answer);
    }

    private Map<String, Object> projectDrillDown(String factoryId, Map<String, Object> result) {
        if (result == null || amountsVisible(factoryId)) return result;
        Map<String, Object> view = DashboardPriceProjection.restrictTree(objectMapper.convertValue(result, Map.class));
        view.put("amountsHidden", true);
        return view;
    }

    // ==================== Helper Methods ====================

    private String executeQueryByIntent(String factoryId, IntentResult intentResult, NLQueryRequest request) {
        if (intentResult.getIntent() == null) {
            return "Sorry, I cannot understand your question. Please try rephrasing.";
        }

        try {
            com.cretas.aims.dto.smartbi.DateRange dateRange = intentService.parseTimeRange(request.getEffectiveQuery());
            LocalDate startDate = dateRange != null ? dateRange.getStartDate() : DateRangeUtils.getStartDateOrDefault(null);
            LocalDate endDate = dateRange != null ? dateRange.getEndDate() : DateRangeUtils.getEndDateOrDefault(null);

            if (ShippedGrossProfitChatQuery.handles(intentResult)) {
                return shippedGrossProfitChatQuery.answer(shippedGrossProfitChatQuery.load(factoryId, startDate, endDate));
            }

            switch (intentResult.getIntent()) {
                case QUERY_SALES_OVERVIEW:
                case QUERY_SALES_RANKING:
                case QUERY_SALES_TREND:
                    return generateSalesQueryResponse(factoryId, startDate, endDate);
                case QUERY_DEPARTMENT_PERFORMANCE:
                case COMPARE_DEPARTMENT:
                    return generateDepartmentQueryResponse(factoryId, startDate, endDate);
                case QUERY_REGION_ANALYSIS:
                case COMPARE_REGION:
                    return generateRegionQueryResponse(factoryId, startDate, endDate);
                case QUERY_FINANCE_OVERVIEW:
                case QUERY_PROFIT_ANALYSIS:
                case QUERY_COST_ANALYSIS:
                case QUERY_RECEIVABLE:
                    return generateFinanceQueryResponse(factoryId, startDate, endDate);
                case QUERY_OEE_OVERVIEW:
                case QUERY_PRODUCTION_EFFICIENCY:
                case QUERY_EQUIPMENT_UTILIZATION:
                    return generateProductionQueryResponse(factoryId, startDate, endDate);
                case QUERY_QUALITY_SUMMARY:
                case QUERY_DEFECT_ANALYSIS:
                case QUERY_REWORK_COST:
                    return generateQualityQueryResponse(factoryId, startDate, endDate);
                case QUERY_INVENTORY_HEALTH:
                case QUERY_EXPIRY_RISK:
                case QUERY_LOSS_ANALYSIS:
                    return generateInventoryQueryResponse(factoryId, startDate, endDate);
                case QUERY_PROCUREMENT_OVERVIEW:
                case QUERY_SUPPLIER_EVALUATION:
                case QUERY_PURCHASE_COST:
                    return generateProcurementQueryResponse(factoryId, startDate, endDate);
                default:
                    return "Query complete, please check the returned data.";
            }
        } catch (GoldReadException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Generate response text failed: {}", e.getMessage());
            return "Query complete, data returned.";
        }
    }

    private String generateSalesQueryResponse(String factoryId, LocalDate startDate, LocalDate endDate) {
        DashboardResponse dashboard = salesAnalysisService.getSalesOverview(factoryId, startDate, endDate);
        if (dashboard != null && dashboard.getKpiCards() != null && !dashboard.getKpiCards().isEmpty()) {
            KPICard salesKpi = dashboard.getKpiCards().stream()
                    .filter(k -> "TOTAL_SALES".equals(k.getKey())).findFirst().orElse(null);
            if (salesKpi != null && salesKpi.getRawValue() != null) {
                return String.format("During %s to %s, total sales were %s yuan.",
                        startDate, endDate, salesKpi.getRawValue().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
            }
        }
        return "Sales data retrieved, please check details.";
    }

    private String generateDepartmentQueryResponse(String factoryId, LocalDate startDate, LocalDate endDate) {
        List<RankingItem> ranking = departmentAnalysisService.getDepartmentRanking(factoryId, startDate, endDate);
        if (ranking != null && !ranking.isEmpty()) {
            RankingItem top = ranking.get(0);
            String valueStr = top.getValue() != null
                    ? top.getValue().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() : "0.00";
            return String.format("During %s to %s, %s ranked first with sales of %s yuan.",
                    startDate, endDate, top.getName(), valueStr);
        }
        return "Department data retrieved, please check details.";
    }

    private String generateRegionQueryResponse(String factoryId, LocalDate startDate, LocalDate endDate) {
        List<RankingItem> ranking = regionAnalysisService.getRegionRanking(factoryId, startDate, endDate);
        if (ranking != null && !ranking.isEmpty()) {
            RankingItem top = ranking.get(0);
            String valueStr = top.getValue() != null
                    ? top.getValue().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString() : "0.00";
            return String.format("During %s to %s, %s region ranked first with sales of %s yuan.",
                    startDate, endDate, top.getName(), valueStr);
        }
        return "Region data retrieved, please check details.";
    }

    private String generateFinanceQueryResponse(String factoryId, LocalDate startDate, LocalDate endDate) {
        List<MetricResult> metrics = financeAnalysisService.getProfitMetrics(factoryId, startDate, endDate);
        if (metrics != null && !metrics.isEmpty()) {
            MetricResult grossProfit = metrics.stream()
                    .filter(m -> "GROSS_PROFIT".equals(m.getMetricCode())).findFirst().orElse(null);
            if (grossProfit != null) {
                String coverageNotice = ChatReadMessages.profitCoverageNotice(grossProfit);
                if (coverageNotice != null) return coverageNotice;
                return ChatReadMessages.text("finance.uploadedGrossProfit",
                        startDate, endDate, grossProfit.getValue().setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
            }
        }
        return "Finance data retrieved, please check details.";
    }

    private String generateProductionQueryResponse(String factoryId, LocalDate startDate, LocalDate endDate) {
        // Production OEE is now served by Python (analysis/production, real gold). The
        // former Java OEE summary used a random-mock service (deleted); this NL helper
        // returns a generic pointer until the path is migrated to call Python.
        return "Production data retrieved, please check details.";
    }

    private String generateQualityQueryResponse(String factoryId, LocalDate startDate, LocalDate endDate) {
        // Quality FPY is now served by Python (analysis/quality, real gold). The former
        // Java FPY summary used a random-mock service (deleted); this NL helper returns a
        // generic pointer until the path is migrated to call Python.
        return "Quality data retrieved, please check details.";
    }

    private String generateInventoryQueryResponse(String factoryId, LocalDate startDate, LocalDate endDate) {
        DashboardResponse dashboard = inventoryHealthAnalysisService.getInventoryHealth(factoryId, startDate, endDate);
        if (dashboard != null && dashboard.getKpiCards() != null && !dashboard.getKpiCards().isEmpty()) {
            KPICard valueKpi = dashboard.getKpiCards().stream()
                    .filter(k -> "INVENTORY_VALUE".equals(k.getKey())).findFirst().orElse(null);
            if (valueKpi != null && valueKpi.getRawValue() != null) {
                return String.format("As of %s, inventory value is %.2f yuan.", endDate, valueKpi.getRawValue().doubleValue());
            }
        }
        return "Inventory data retrieved, please check details.";
    }

    private String generateProcurementQueryResponse(String factoryId, LocalDate startDate, LocalDate endDate) {
        DashboardResponse dashboard = procurementAnalysisService.getProcurementOverview(factoryId, startDate, endDate);
        if (dashboard != null && dashboard.getKpiCards() != null && !dashboard.getKpiCards().isEmpty()) {
            KPICard amountKpi = dashboard.getKpiCards().stream()
                    .filter(k -> "PROCUREMENT_AMOUNT".equals(k.getKey())).findFirst().orElse(null);
            if (amountKpi != null && amountKpi.getRawValue() != null) {
                return String.format("During %s to %s, total procurement was %.2f yuan.",
                        startDate, endDate, amountKpi.getRawValue().doubleValue());
            }
        }
        return "Procurement data retrieved, please check details.";
    }

    private List<String> generateFollowUpQuestions(IntentResult intentResult) {
        if (intentResult.getIntent() == null) {
            return List.of("What are this month's sales?", "Which department performs best?", "What's the regional sales ranking?");
        }

        if (intentResult.getIntent().isQueryIntent() && intentResult.getIntent().getCode().contains("sales")) {
            return List.of("Who is the top salesperson?", "What's the sales trend?", "Product sales ranking?");
        } else if (intentResult.getIntent().getCode().contains("dept") || intentResult.getIntent().getCode().contains("department")) {
            return List.of("Department completion rate?", "Per-capita output?", "Department sales trend?");
        } else if (intentResult.getIntent().getCode().contains("region")) {
            return List.of("Provincial sales?", "Region opportunity scores?", "Fastest growing region?");
        } else if (intentResult.getIntent().getCode().contains("finance") || intentResult.getIntent().getCode().contains("profit")
                || intentResult.getIntent().getCode().contains("cost") || intentResult.getIntent().getCode().contains("receivable")) {
            return List.of("Receivable aging distribution?", "Cost structure?", "Budget execution?");
        } else {
            return List.of("View more analysis", "Export report", "Set alerts");
        }
    }
}
