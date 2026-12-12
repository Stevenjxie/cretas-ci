package com.cretas.aims.controller;

import com.cretas.aims.service.smartbi.GoldDashboardBuilder.GoldReadException;

import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.smartbi.*;
import com.cretas.aims.dto.smartbi.chart.AdaptiveChartRequest;
import com.cretas.aims.dto.smartbi.chart.AdaptiveChartResponse;
import com.cretas.aims.service.smartbi.*;
import com.cretas.aims.service.smartbi.chart.AdaptiveChartGenerator;
import com.cretas.aims.util.DateRangeUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.smartbi.CostStructureChart;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import com.cretas.aims.util.ErrorSanitizer;

/**
 * SmartBI Dashboard Controller
 *
 * Handles executive dashboard, unified dashboard, data date range,
 * and adaptive chart generation endpoints.
 * AUDIT-085: Extracted from SmartBIController to reduce file size.
 *
 * @author Cretas Team
 * @since 2026-02-11
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/smart-bi")
@Tag(name = "SmartBI Dashboard", description = "SmartBI Dashboard and chart generation API")
public class SmartBIDashboardController {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.security.ArApAmountAccess arApAmounts;

    private final SalesAnalysisService salesAnalysisService;
    private final DepartmentAnalysisService departmentAnalysisService;
    private final RegionAnalysisService regionAnalysisService;
    private final FinanceAnalysisService financeAnalysisService;
    private final InventoryHealthAnalysisService inventoryHealthAnalysisService;
    private final ProcurementAnalysisService procurementAnalysisService;
    private final RecommendationService recommendationService;
    private final SmartBIService smartBIService;

    @Autowired
    private InsightPriceAccess insightPrices;
    private final AdaptiveChartGenerator adaptiveChartGenerator;
    private final DynamicAnalysisService dynamicAnalysisService;
    // FIX-13 (Apr 16 2026): cache dashboard payload in smart_bi_pg_analysis_results
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.smartbi.postgres.SmartBiPgAnalysisResultRepository analysisResultRepository;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository pgUploadRepository;

    // Phase 9 Apr 24: SSE relay to Python /insights/custom/stream
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.client.AgentInsightsClient agentInsightsClient;
    @org.springframework.beans.factory.annotation.Autowired
    private com.fasterxml.jackson.databind.ObjectMapper cacheObjectMapper;

    @Autowired
    public SmartBIDashboardController(
            SalesAnalysisService salesAnalysisService,
            DepartmentAnalysisService departmentAnalysisService,
            RegionAnalysisService regionAnalysisService,
            FinanceAnalysisService financeAnalysisService,
            InventoryHealthAnalysisService inventoryHealthAnalysisService,
            ProcurementAnalysisService procurementAnalysisService,
            RecommendationService recommendationService,
            @Autowired(required = false) SmartBIService smartBIService,
            @Autowired(required = false) AdaptiveChartGenerator adaptiveChartGenerator,
            @Autowired(required = false) DynamicAnalysisService dynamicAnalysisService) {
        this.salesAnalysisService = salesAnalysisService;
        this.departmentAnalysisService = departmentAnalysisService;
        this.regionAnalysisService = regionAnalysisService;
        this.financeAnalysisService = financeAnalysisService;
        this.inventoryHealthAnalysisService = inventoryHealthAnalysisService;
        this.procurementAnalysisService = procurementAnalysisService;
        this.recommendationService = recommendationService;
        this.smartBIService = smartBIService;
        this.adaptiveChartGenerator = adaptiveChartGenerator;
        this.dynamicAnalysisService = dynamicAnalysisService;
    }

    @ModelAttribute
    void requireFactoryId(@PathVariable String factoryId) {
        if (factoryId.isBlank()) {
            throw new BlankFactoryIdException();
        }
    }

    @ExceptionHandler(BlankFactoryIdException.class)
    ResponseEntity<ApiResponse<Void>> handleBlankFactoryId() {
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON)
                .body(ApiResponse.error(400, "工厂参数不能为空"));
    }

    private static final class BlankFactoryIdException extends RuntimeException {}

    // ==================== Adaptive Chart Generation ====================

    @RequirePermission({"analytics:read_write"})
    @PostMapping("/generate-adaptive-charts")
    @Operation(summary = "Generate adaptive charts", description = "Auto-evaluate data and generate optimal chart configs")
    public ResponseEntity<ApiResponse<AdaptiveChartResponse>> generateAdaptiveCharts(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @RequestBody @Valid AdaptiveChartRequest request) {

        log.info("Generate adaptive charts: factoryId={}, uploadId={}", factoryId, request.getUploadId());

        if (adaptiveChartGenerator == null) {
            return ResponseEntity.ok(ApiResponse.error("Adaptive chart service not configured"));
        }

        try {
            AdaptiveChartResponse response = adaptiveChartGenerator.generateAdaptive(factoryId, request.getUploadId(), request);
            if (!amountsVisible(factoryId)) response = DashboardPriceProjection.restrict(response);
            String message = response.getCharts() != null && !response.getCharts().isEmpty()
                    ? String.format("Generated %d charts", response.getCharts().size())
                    : "Chart generation complete";
            return ResponseEntity.ok(ApiResponse.success(message, response));
        } catch (Exception e) {
            log.error("Generate adaptive charts failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Chart generation failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    @RequirePermission({"analytics:read_write"})
    @PostMapping("/generate-chart")
    @Operation(summary = "Quick generate single chart", description = "Generate single chart by specified type")
    public ResponseEntity<ApiResponse<AdaptiveChartResponse.GeneratedChart>> generateSingleChart(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Upload ID") @RequestParam Long uploadId,
            @Parameter(description = "Chart type: bar/line/pie/radar/treemap/waterfall/combo") @RequestParam String chartType,
            @Parameter(description = "Chart purpose description") @RequestParam(required = false) String purpose) {

        log.info("Quick generate chart: factoryId={}, uploadId={}, chartType={}", factoryId, uploadId, chartType);

        if (adaptiveChartGenerator == null) {
            return ResponseEntity.ok(ApiResponse.error("Adaptive chart service not configured"));
        }

        try {
            AdaptiveChartRequest request = AdaptiveChartRequest.builder()
                    .uploadId(uploadId)
                    .evaluateFirst(false)
                    .maxCharts(1)
                    .fusionEnabled(false)
                    .preferredChartType(chartType)
                    .build();

            AdaptiveChartResponse response = adaptiveChartGenerator.generateAdaptive(factoryId, uploadId, request);
            if (!amountsVisible(factoryId)) {
                response = DashboardPriceProjection.restrict(response);
                if (response.getCharts() == null || response.getCharts().isEmpty()) {
                    return ResponseEntity.ok(ApiResponse.error(DashboardPriceProjection.hiddenNotice()));
                }
            }

            if (response.getCharts() != null && !response.getCharts().isEmpty()) {
                return ResponseEntity.ok(ApiResponse.success("Chart generated", response.getCharts().get(0)));
            } else {
                return ResponseEntity.ok(ApiResponse.error("Failed to generate chart"));
            }
        } catch (Exception e) {
            log.error("Quick generate chart failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Chart generation failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    // ==================== Executive Dashboard ====================

    @RequirePermission({"analytics:read"})
    @GetMapping("/dashboard/executive")
    @Operation(summary = "Get executive dashboard", description = "Get comprehensive business analysis dashboard data")
    public ResponseEntity<ApiResponse<DashboardResponse>> getExecutiveDashboard(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Period: today/week/month/quarter/year")
            @RequestParam(defaultValue = "month") String period) {

        log.info("Get executive dashboard: factoryId={}, period={}", factoryId, period);

        try {
            if (smartBIService != null) {
                DashboardResponse dashboard = smartBIService.getExecutiveDashboard(factoryId, period);
                LocalDate[] dates = DateRangeUtils.getDateRangeByPeriod(period);
                LocalDate start = dashboard != null && dashboard.getStartDate() != null ? dashboard.getStartDate() : dates[0];
                LocalDate end = dashboard != null && dashboard.getEndDate() != null ? dashboard.getEndDate() : dates[1];
                return ResponseEntity.ok(ApiResponse.success(projectExecutive(factoryId, dashboard, start, end)));
            }

            LocalDate[] dateRange = DateRangeUtils.getDateRangeByPeriod(period);
            DashboardResponse dashboard = salesAnalysisService.getSalesOverview(factoryId, dateRange[0], dateRange[1]);
            return ResponseEntity.ok(ApiResponse.success(projectExecutive(factoryId, dashboard, dateRange[0], dateRange[1])));
        } catch (GoldReadException e) {
            throw e;
        } catch (Exception e) {
            log.error("Get executive dashboard failed: {}", e.getMessage(), e);
            DashboardResponse emptyDashboard = DashboardResponse.builder()
                    .kpiCards(java.util.Collections.emptyList())
                    .charts(java.util.Collections.emptyMap())
                    .rankings(java.util.Collections.emptyMap())
                    .aiInsights(java.util.Collections.emptyList())
                    .suggestions(java.util.Collections.emptyList())
                    .lastUpdated(java.time.LocalDateTime.now())
                    .build();
            return ResponseEntity.ok(ApiResponse.success(emptyDashboard));
        }
    }

    @RequirePermission({"analytics:read"})
    @GetMapping("/dashboard/executive/insights")
    @Operation(summary = "Get LLM insights for dashboard", description = "Async-loaded LLM insights, called after main dashboard renders")
    public ResponseEntity<ApiResponse<java.util.List<AIInsight>>> getDashboardLLMInsights(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Period: today/week/month/quarter/year")
            @RequestParam(defaultValue = "month") String period) {

        log.info("Get dashboard LLM insights: factoryId={}, period={}", factoryId, period);

        try {
            if (smartBIService != null) {
                java.util.List<AIInsight> insights = smartBIService.getDashboardLLMInsights(factoryId, period);
                return ResponseEntity.ok(ApiResponse.success(insights));
            }
            return ResponseEntity.ok(ApiResponse.success(java.util.Collections.emptyList()));
        } catch (Exception e) {
            log.error("Get dashboard LLM insights failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.success(java.util.Collections.emptyList()));
        }
    }

    @RequirePermission({"analytics:read"})
    @GetMapping("/dashboard/executive/insights/custom")
    @Operation(summary = "Agent layer LLM insights (custom range)",
               description = "Returns Gold-backed insights for an arbitrary date range. Returns 503 when insights are unavailable.")
    public ResponseEntity<ApiResponse<java.util.List<AIInsight>>> getDashboardLLMInsightsCustomRange(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Start date (yyyy-MM-dd)")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @Parameter(description = "End date (yyyy-MM-dd)")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {

        log.info("Get agent insights custom: factoryId={}, startDate={}, endDate={}",
                factoryId, startDate, endDate);

        if (startDate.isAfter(endDate)) {
            return ResponseEntity.badRequest().body(ApiResponse.error(400, switch (RequestLocaleContext.currentLanguage()) {
                case "en-US" -> "Choose an end date on or after the start date.";
                case "it-IT" -> "Scegli una data di fine uguale o successiva alla data di inizio.";
                default -> "请选择不早于开始日期的结束日期。";
            }));
        }
        if (smartBIService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.error(503, insightsUnavailableMessage()));
        }
        try {
            return ResponseEntity.ok(ApiResponse.success(
                    smartBIService.getDashboardLLMInsightsCustomRange(factoryId, startDate, endDate)));
        } catch (RuntimeException e) {
            log.warn("Agent insights custom failed for factory={}: {}", factoryId, e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(ApiResponse.error(503, insightsUnavailableMessage()));
        }
    }

    private String insightsUnavailableMessage() {
        return switch (RequestLocaleContext.currentLanguage()) {
            case "en-US" -> "Dashboard insights are unavailable. Please try again later.";
            case "it-IT" -> "Le analisi del cruscotto non sono disponibili. Riprova più tardi.";
            default -> "驾驶舱洞察暂不可用，请稍后重试。";
        };
    }

    /**
     * Phase 9 Apr 24: SSE streaming variant of /insights/custom.
     * Relays Python SSE stream to client. Client uses EventSource to
     * consume tokens as they arrive (~2-3s first byte vs 8-10s full).
     *
     * Response content-type: text/event-stream. Events are JSON per spec
     * in AgentOrchestrator.stream_insight (meta / delta / done / error).
     */
    @RequirePermission({"analytics:read"})
    @GetMapping(value = "/dashboard/executive/insights/custom/stream",
                produces = org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Streaming LLM insights (SSE)",
               description = "Server-sent-events relay to Python AgentOrchestrator. Each data: line is a JSON event.")
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter streamInsightsCustom(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {

        // 120s timeout — longer than Python's 90s read timeout on LLM
        org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter =
                new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(120_000L);

        if (agentInsightsClient == null) {
            try {
                emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                        .data("{\"type\":\"error\",\"message\":\"Agent layer not wired\"}"));
            } catch (java.io.IOException ignored) {}
            emitter.complete();
            return emitter;
        }

        // I1 fix (reviewer Apr 24): shared ref to Response + callbacks so
        // timeout/client-disconnect closes OkHttp resource (was leaking).
        final okhttp3.Response[] respRef = new okhttp3.Response[1];
        emitter.onTimeout(() -> { if (respRef[0] != null) respRef[0].close(); emitter.complete(); });
        emitter.onError((t) -> { if (respRef[0] != null) respRef[0].close(); });
        emitter.onCompletion(() -> { if (respRef[0] != null) respRef[0].close(); });

        // Capture the validated request actor before leaving the servlet thread.
        var actor = com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution().orElse(null);
        // Async pump from Python SSE → client SSE
        new Thread(RequestLocaleContext.capture(() -> {
            try (var scope = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(actor)) {
                respRef[0] = agentInsightsClient.streamInsightsCustom(factoryId, startDate, endDate, null);
                okhttp3.Response resp = respRef[0];
                if (resp == null || resp.body() == null) {
                    emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                            .data("{\"type\":\"error\",\"message\":\"upstream unreachable\"}"));
                    emitter.complete();
                    return;
                }
                java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(resp.body().byteStream(), java.nio.charset.StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    try {
                        emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                                .data(data.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                        org.springframework.http.MediaType.APPLICATION_JSON));
                    } catch (java.io.IOException ioe) {
                        // Client disconnected — break loop so OkHttp Response gets closed in finally
                        log.debug("SSE client disconnected for factory={}: {}", factoryId, ioe.getMessage());
                        break;
                    }
                }
                emitter.complete();
            } catch (Exception e) {
                log.warn("SSE relay failed for factory={}: {}", factoryId, e.getClass().getSimpleName());
                String message = insightsUnavailableMessage();
                try {
                    emitter.send(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.event()
                            .data(java.util.Map.of("type", "error", "message", message),
                                    org.springframework.http.MediaType.APPLICATION_JSON));
                } catch (java.io.IOException ignored) {}
                emitter.complete();
            } finally {
                if (respRef[0] != null) respRef[0].close();
            }
        }), "sse-relay-" + factoryId).start();

        return emitter;
    }

    @RequirePermission({"analytics:read"})
    @GetMapping("/dashboard/executive/custom")
    @Operation(summary = "Get custom date range dashboard", description = "Executive dashboard with specified date range")
    public ResponseEntity<ApiResponse<DashboardResponse>> getExecutiveDashboardCustomRange(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Start date (yyyy-MM-dd)")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @Parameter(description = "End date (yyyy-MM-dd)")
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {

        log.info("Get custom range dashboard: factoryId={}, startDate={}, endDate={}", factoryId, startDate, endDate);

        try {
            DashboardResponse dashboard = smartBIService.getExecutiveDashboardForRange(factoryId, startDate, endDate);
            return ResponseEntity.ok(ApiResponse.success(projectExecutive(factoryId, dashboard, startDate, endDate)));
        } catch (GoldReadException e) {
            throw e;
        } catch (Exception e) {
            log.error("Get custom range dashboard failed: {}", e.getMessage(), e);
            DashboardResponse emptyDashboard = DashboardResponse.builder()
                    .kpiCards(java.util.Collections.emptyList())
                    .charts(java.util.Collections.emptyMap())
                    .rankings(java.util.Collections.emptyMap())
                    .aiInsights(java.util.Collections.emptyList())
                    .suggestions(java.util.Collections.emptyList())
                    .lastUpdated(java.time.LocalDateTime.now())
                    .build();
            return ResponseEntity.ok(ApiResponse.success(emptyDashboard));
        }
    }

    private boolean amountsVisible(String factoryId) {
        return InsightPriceAccess.platformDashboardReader().isPresent()
                || (insightPrices != null && insightPrices.current(factoryId));
    }

    /** Read-time projection: the cached object stays whole, only this caller's copy loses amounts. */
    private DashboardResponse projectDashboard(String factoryId, DashboardResponse dashboard) {
        if (InsightPriceAccess.platformDashboardReader().isPresent()) {
            return projectPlatformDashboard(factoryId, dashboard);
        }
        return amountsVisible(factoryId) ? dashboard : DashboardPriceProjection.restrict(dashboard);
    }

    private DashboardResponse projectPlatformDashboard(String factoryId, DashboardResponse dashboard) {
        DashboardResponse sales = DashboardInsightProjection.restrict(dashboard);
        if (sales == null || sales.getCharts() == null || !InsightPriceAccess.platformCustomerDashboardRead(factoryId)) {
            return sales;
        }
        // Steve 2026-12-11: a platform reader sees every amount on the customer dashboard. The global
        // response mask stays in place; each chart of this section is approved as a chart (not by key name).
        return DashboardPriceProjection.platformSection(sales);
    }

    private DashboardResponse projectExecutive(String factoryId, DashboardResponse dashboard, LocalDate start, LocalDate end) {
        DashboardResponse sales = projectDashboard(factoryId, dashboard);
        if (sales == null || InsightPriceAccess.platformDashboardReader().isPresent()) {
            return sales;
        }
        ProcurementSummary procurement;
        try {
            procurement = procurementAnalysisService.getProcurementSummary(factoryId, start, end);
        } catch (Exception e) {
            log.warn("Get executive procurement summary failed: {}", ErrorSanitizer.sanitize(e));
            return sales;
        }
        if (procurement != null && !purchaseAmountsVisible(factoryId)) {
            procurement = procurement.hideAmounts();
        }
        return sales.toBuilder().procurement(procurement).build();
    }

    private boolean purchaseAmountsVisible(String factoryId) {
        return insightPrices != null && insightPrices.currentPurchase(factoryId);
    }

    /**
     * B692 cost-structure block: the one decision for who sees its amounts. A platform reader sees them on the
     * admitted customer-dashboard read of the path factory (Steve 2026-12-12); a factory reader needs the price
     * permission and the finance-column read. Shared by the read path (B694 R2: a reader who will be hidden causes
     * no cost-source read and no process-secret audit) and the projection below; do not copy it.
     */
    private boolean costStructureAmountsVisible(String factoryId) {
        // Factory reader: price permission AND the response mask's finance-column rule (R2 ruling 2026-12-12), so
        // every reader whose amounts the mask would null gets the hidden flag instead of silent nulls.
        return InsightPriceAccess.costStructureAmountsVisible(factoryId, insightPrices);
    }

    /** Hidden ⇒ only period + amountsHidden + hiddenReason, never 0. */
    private CostStructureSummary projectCostStructure(String factoryId, CostStructureSummary costStructure) {
        if (costStructure == null) return null;
        return costStructureAmountsVisible(factoryId)
                ? costStructure : costStructure.hideAmounts(DashboardPriceProjection.hiddenNotice());
    }

    private static CostStructureSummary costStructureHidden(String period, LocalDate startDate, LocalDate endDate) {
        return CostStructureSummary.builder().period(period).startDate(startDate).endDate(endDate).build()
                .hideAmounts(DashboardPriceProjection.hiddenNotice());
    }

    private CostStructureSummary readCostStructure(String factoryId, String period, LocalDate startDate, LocalDate endDate) {
        CostStructureSummary costStructure;
        try {
            costStructure = financeAnalysisService.getCostStructureSummary(factoryId, startDate, endDate);
        } catch (Exception e) {
            log.warn("Get cost structure failed: {}", ErrorSanitizer.sanitize(e));
            costStructure = null;
        }
        if (costStructure == null) {
            // A failed read is "unavailable", not 0.
            costStructure = CostStructureSummary.unavailable(
                    com.cretas.aims.service.finance.FinanceReportText.say("costStructure.unavailable.readFailed"));
        }
        return costStructure.toBuilder().period(period).startDate(startDate).endDate(endDate).build();
    }

    private static CostStructureSummary costStructureSourceFailed(String period, LocalDate startDate, LocalDate endDate) {
        return CostStructureSummary.unavailable(
                        com.cretas.aims.service.finance.FinanceReportText.say("costStructure.unavailable.sourceFailed"))
                .toBuilder().period(period).startDate(startDate).endDate(endDate).build();
    }

    private UnifiedDashboardResponse projectUnified(String factoryId, UnifiedDashboardResponse dashboard) {
        dashboard.setCostStructure(projectCostStructure(factoryId, dashboard.getCostStructure()));
        if (InsightPriceAccess.platformDashboardReader().isPresent()) {
            dashboard.setSales(projectPlatformDashboard(factoryId, dashboard.getSales()));
            // Purchase amounts are not part of the platform grant: the procurement section gets the same
            // projection as a factory reader without purchase permission (typed KPI / ranking amounts are
            // not covered by the response mask, so they are removed here).
            dashboard.setProcurement(DashboardPriceProjection.restrict(dashboard.getProcurement()));
            if (InsightPriceAccess.platformCustomerDashboardRead(factoryId)) {
                dashboard.setFinance(DashboardPriceProjection.platformSection(dashboard.getFinance()));
                dashboard.setInventory(DashboardPriceProjection.platformInventorySection(dashboard.getInventory()));
                dashboard.setProduction(DashboardPriceProjection.platformSection(dashboard.getProduction()));
                dashboard.setQuality(DashboardPriceProjection.platformSection(dashboard.getQuality()));
            }
            return attachCostChart(factoryId, dashboard);
        }
        if (!purchaseAmountsVisible(factoryId)) {
            dashboard.setProcurement(DashboardPriceProjection.restrict(dashboard.getProcurement()));
        } else if (dashboard.getProcurement() != null && dashboard.getProcurement().getCharts() != null) {
            // Preserve the independently authorized raw amount in these purchase chart rows.
            for (ChartConfig chart : dashboard.getProcurement().getCharts().values()) {
                if (chart.getData() != null) {
                    chart.getData().forEach(row -> PriceSensitiveContext.approveKeys(row, Set.of("amount")));
                }
            }
        }
        return attachCostChart(factoryId,
                amountsVisible(factoryId) ? dashboard : DashboardPriceProjection.restrictNonProcurement(dashboard));
    }

    private UnifiedDashboardResponse attachCostChart(String factoryId, UnifiedDashboardResponse dashboard) {
        // The pie and its status come from the block already authorized for this reader.
        var cost = dashboard.getCostStructure();
        // The block already carries the hidden flag. Keep the restricted finance chart list unchanged.
        if (dashboard.getFinance() != null && cost != null && !Boolean.TRUE.equals(cost.getAmountsHidden())) {
            var chart = CostStructureChart.from(cost);
            if (Boolean.TRUE.equals(cost.getAvailable()) && InsightPriceAccess.platformCustomerDashboardRead(factoryId)) {
                chart.getData().forEach(row -> PriceSensitiveContext.approveKeys(row, Set.of("value", "percentage")));
            }
            dashboard.setFinance(CostStructureChart.attach(dashboard.getFinance(), chart));
        }
        return dashboard;
    }

    private DynamicAnalysisService.DashboardResponse projectDynamic(
            String factoryId, DynamicAnalysisService.DashboardResponse dashboard) {
        return amountsVisible(factoryId) ? dashboard : DashboardPriceProjection.restrict(dashboard);
    }

    @RequirePermission({"analytics:read"})
    @GetMapping("/dashboard")
    @Operation(summary = "Get unified dashboard", description = "Aggregate all analysis dimensions into one-stop overview")
    public ResponseEntity<ApiResponse<UnifiedDashboardResponse>> getUnifiedDashboard(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Period: today/week/month/quarter/year")
            @RequestParam(defaultValue = "month") String period) {

        log.info("Get unified dashboard: factoryId={}, period={}", factoryId, period);
        long startTime = System.currentTimeMillis();

        try {
            if (smartBIService != null) {
                DashboardResponse dashboard = smartBIService.getExecutiveDashboard(factoryId, period);

                LocalDate[] dateRange = DateRangeUtils.getDateRangeByPeriod(period);
                LocalDate startDate = dateRange[0];
                LocalDate endDate = dateRange[1];

                UnifiedDashboardResponse response = UnifiedDashboardResponse.builder()
                        .period(period)
                        .startDate(startDate)
                        .endDate(endDate)
                        .sales(dashboard)
                        .generatedAt(java.time.LocalDateTime.now())
                        .dataVersion(String.valueOf(System.currentTimeMillis()))
                        .build();

                enrichUnifiedDashboard(response, factoryId, startDate, endDate, period);

                long elapsed = System.currentTimeMillis() - startTime;
                log.info("Unified dashboard generated (via SmartBIService): factoryId={}, period={}, elapsed={}ms", factoryId, period, elapsed);
                return ResponseEntity.ok(ApiResponse.success(projectUnified(factoryId, response)));
            }

            // Fallback
            log.info("SmartBIService not available, using fallback aggregation");
            LocalDate[] dateRange = DateRangeUtils.getDateRangeByPeriod(period);
            LocalDate startDate = dateRange[0];
            LocalDate endDate = dateRange[1];

            UnifiedDashboardResponse response = UnifiedDashboardResponse.builder()
                    .period(period)
                    .startDate(startDate)
                    .endDate(endDate)
                    .build();

            try { response.setSales(salesAnalysisService.getSalesOverview(factoryId, startDate, endDate)); }
            catch (GoldReadException e) { throw e; }
            catch (Exception e) { log.warn("Get sales data failed: {}", ErrorSanitizer.sanitize(e)); }

            enrichUnifiedDashboard(response, factoryId, startDate, endDate, period);

            response.setGeneratedAt(java.time.LocalDateTime.now());
            response.setDataVersion(String.valueOf(System.currentTimeMillis()));

            long elapsed = System.currentTimeMillis() - startTime;
            log.info("Unified dashboard generated (fallback): factoryId={}, period={}, elapsed={}ms", factoryId, period, elapsed);
            return ResponseEntity.ok(ApiResponse.success(projectUnified(factoryId, response)));
        } catch (GoldReadException e) {
            throw e;
        } catch (Exception e) {
            log.error("Get unified dashboard failed: {}", e.getMessage(), e);
            LocalDate[] fallbackRange = DateRangeUtils.getDateRangeByPeriod(period);
            UnifiedDashboardResponse emptyResponse = UnifiedDashboardResponse.builder()
                    .period(period)
                    .startDate(fallbackRange[0])
                    .endDate(fallbackRange[1])
                    .sales(DashboardResponse.builder()
                            .kpiCards(java.util.Collections.emptyList())
                            .charts(java.util.Collections.emptyMap())
                            .rankings(java.util.Collections.emptyMap())
                            .aiInsights(java.util.Collections.emptyList())
                            .suggestions(java.util.Collections.emptyList())
                            .lastUpdated(java.time.LocalDateTime.now())
                            .build())
                    .generatedAt(java.time.LocalDateTime.now())
                    .dataVersion(String.valueOf(System.currentTimeMillis()))
                    .build();
            return ResponseEntity.ok(ApiResponse.success(emptyResponse));
        }
    }

    // ==================== Lightweight KPI Endpoint ====================

    /**
     * AUDIT-052: Lightweight KPI-only query.
     * Returns only KPI cards without charts or AI insights.
     * Ideal for dashboard loading where only headline numbers are needed.
     */
    @RequirePermission({"analytics:read"})
    @GetMapping("/analysis/dynamic/kpis")
    @Operation(summary = "Get KPIs only", description = "Lightweight endpoint returning only KPI cards, no charts or AI insights")
    public ResponseEntity<ApiResponse<java.util.List<java.util.Map<String, Object>>>> getKPIsOnly(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Upload ID") @RequestParam Long uploadId) {

        log.info("Get KPIs only: factoryId={}, uploadId={}", factoryId, uploadId);

        if (dynamicAnalysisService == null) {
            return ResponseEntity.ok(ApiResponse.error("Dynamic analysis service not enabled"));
        }

        try {
            java.util.List<java.util.Map<String, Object>> kpis =
                    dynamicAnalysisService.getKPIsOnly(factoryId, uploadId);
            return ResponseEntity.ok(ApiResponse.success(
                    amountsVisible(factoryId) ? kpis : DashboardPriceProjection.cardMaps(kpis)));
        } catch (Exception e) {
            log.error("Get KPIs failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Get KPIs failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    // ==================== Dynamic Data Analysis ====================

    @RequirePermission({"analytics:read"})
    @GetMapping("/analysis/dynamic")
    @Operation(summary = "Dynamic data analysis", description = "Analyze uploaded Excel data, returns KPI cards, charts, and AI insights")
    public ResponseEntity<ApiResponse<DynamicAnalysisService.DashboardResponse>> analyzeDynamicData(
            @Parameter(description = "Factory ID") @PathVariable String factoryId,
            @Parameter(description = "Upload ID") @RequestParam Long uploadId,
            @Parameter(description = "Analysis type: auto/finance/sales/inventory") @RequestParam(defaultValue = "auto") String analysisType,
            @Parameter(description = "Bypass cache (for refresh button)") @RequestParam(defaultValue = "false") boolean forceRefresh) {

        log.info("Dynamic data analysis: factoryId={}, uploadId={}, type={}, forceRefresh={}",
                factoryId, uploadId, analysisType, forceRefresh);

        if (dynamicAnalysisService == null) {
            return ResponseEntity.ok(ApiResponse.error("Dynamic analysis service not enabled, set smartbi.postgres.enabled=true"));
        }

        String cacheType = "dashboard_" + analysisType;  // 'dashboard_auto'

        // Authorize the upload before touching the cache. A cache row keyed
        // only by uploadId could otherwise disclose another factory's result.
        if (!belongsToFactory(factoryId, uploadId)) {
            log.warn("拒绝跨工厂动态分析: factoryId={}, uploadId={}", factoryId, uploadId);
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.error("上传数据不属于当前工厂"));
        }

        // Cache lookup — serve from DB cache indefinitely; upload data is
        // immutable (each upload_id is an append-only snapshot) so the
        // analysis result for a given (uploadId, analysisType) never goes
        // stale without a new upload. Force-refresh still triggers recompute.
        // 7-day guardrail in case schema evolves between server upgrades.
        final long CACHE_TTL_SECONDS = 7L * 24 * 60 * 60;
        if (!forceRefresh && analysisResultRepository != null) {
            try {
                var cached = analysisResultRepository.findByFactoryIdAndUploadIdAndAnalysisType(
                        factoryId, uploadId, cacheType);
                if (cached.isPresent()) {
                    var row = cached.get();
                    long ageSec = java.time.Duration.between(row.getCreatedAt(), java.time.LocalDateTime.now()).getSeconds();
                    if (ageSec < CACHE_TTL_SECONDS) {
                        DynamicAnalysisService.DashboardResponse cachedResp = cacheObjectMapper.convertValue(
                                row.getAnalysisResult(), DynamicAnalysisService.DashboardResponse.class);
                        log.info("Dashboard cache HIT: uploadId={}, age={}s", uploadId, ageSec);
                        return ResponseEntity.ok(ApiResponse.success(projectDynamic(factoryId, cachedResp)));
                    } else {
                        log.info("Dashboard cache EXPIRED: uploadId={}, age={}s (>7d)", uploadId, ageSec);
                    }
                }
            } catch (Exception e) {
                log.warn("Cache lookup failed, falling back to live compute: {}", e.getMessage());
            }
        }

        try {
            DynamicAnalysisService.DashboardResponse result =
                    dynamicAnalysisService.analyzeDynamic(factoryId, uploadId, analysisType);
            if (result == null) {
                return ResponseEntity.ok(ApiResponse.error("Analysis result empty, please verify data was uploaded"));
            }

            // FIX-13 cache write — persist for next refresh (upsert)
            if (analysisResultRepository != null) {
                try {
                    @SuppressWarnings("unchecked")
                    java.util.Map<String, Object> resultMap = cacheObjectMapper.convertValue(result, java.util.Map.class);
                    var existing = analysisResultRepository.findByFactoryIdAndUploadIdAndAnalysisType(
                            factoryId, uploadId, cacheType);
                    var entity = existing.orElseGet(() ->
                            com.cretas.aims.entity.smartbi.postgres.SmartBiPgAnalysisResult.builder()
                                    .uploadId(uploadId).factoryId(factoryId).analysisType(cacheType).build());
                    entity.setAnalysisResult(resultMap);
                    entity.setCreatedAt(java.time.LocalDateTime.now());  // reset TTL on refresh
                    analysisResultRepository.save(entity);
                    log.info("Dashboard cache WRITE: uploadId={}", uploadId);
                } catch (Exception e) {
                    log.warn("Cache write failed (non-blocking): {}", e.getMessage());
                }
            }

            return ResponseEntity.ok(ApiResponse.success(projectDynamic(factoryId, result)));
        } catch (Exception e) {
            log.error("Dynamic data analysis failed: {}", e.getMessage(), e);
            return ResponseEntity.ok(ApiResponse.error("Analysis failed: " + ErrorSanitizer.sanitize(e)));
        }
    }

    // ==================== Helper Methods ====================

    private boolean belongsToFactory(String factoryId, Long uploadId) {
        return factoryId != null && uploadId != null && pgUploadRepository != null
                && pgUploadRepository.findById(uploadId)
                .map(upload -> factoryId.equals(upload.getFactoryId()))
                .orElse(false);
    }

    /**
     * Enrich unified dashboard with additional dimension data.
     *
     * RBAC FIX (Jun 2026): Capture RequestAttributes on the request thread before
     * handing off to background threads. GoldFinanceClient.currentUserRole() reads
     * RequestContextHolder (thread-local); child threads spawned by the ForkJoinPool
     * have no request context, so role resolves to null → Python strips revenue → ¥0.
     * We bind the captured attributes into each child thread and remove them on exit
     * to prevent context leaks between pooled-thread reuses.
     */
    private void enrichUnifiedDashboard(UnifiedDashboardResponse response, String factoryId,
                                         LocalDate startDate, LocalDate endDate, String period) {
        final RequestAttributes capturedAttrs = RequestContextHolder.getRequestAttributes();
        // The customer dashboard is the one place a platform actor keeps ledger amounts (#2072).
        var ledgerAccess = arApAmounts == null ? null : arApAmounts.currentForCustomerDashboard(factoryId);

        // Parallel enrichment — all queries are independent, each with its own try-catch
        java.util.concurrent.CompletableFuture<?>[] futures = {
            java.util.concurrent.CompletableFuture.runAsync(RequestLocaleContext.capture(() -> {
                if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                boolean financeFailed = false;
                try {
                    var finance = com.cretas.aims.security.ArApAmountAccess.withDecision(ledgerAccess,
                            () -> financeAnalysisService.getFinanceOverview(factoryId, startDate, endDate));
                    response.setFinance(finance);
                    // B694 P2: no answer is not an answer — a null overview short-circuits the cost block too.
                    financeFailed = finance == null;
                }
                // GoldReadException: the whole dashboard request fails (enrich rethrows it, the response object is
                // discarded), so no cost block is set or read here — the old set-before-rethrow had no effect.
                catch (GoldReadException e) { throw e; }
                catch (Exception e) {
                    log.warn("Get finance data failed: {}", ErrorSanitizer.sanitize(e));
                    financeFailed = true;
                }
                finally { if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes(); }
                // Cost structure is read only after finance answered: a failed or empty finance source short-circuits
                // it to "unavailable" without reading the cost source (R3). The cost read itself is bounded by
                // GoldFinanceClient.COST_STRUCTURE_TIMEOUT_MS (8 s), so running it after finance adds at most that.
                if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                try {
                    // A reader whose amounts will be hidden gets the hidden block directly: no cost-source read and no
                    // process-secret audit for a figure nobody will see (B694 R2).
                    if (!costStructureAmountsVisible(factoryId)) {
                        response.setCostStructure(costStructureHidden(period, startDate, endDate));
                    } else {
                        response.setCostStructure(financeFailed
                                ? costStructureSourceFailed(period, startDate, endDate)
                                : readCostStructure(factoryId, period, startDate, endDate));
                    }
                }
                finally { if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes(); }
            })),
            java.util.concurrent.CompletableFuture.runAsync(RequestLocaleContext.capture(() -> {
                if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                try { response.setInventory(inventoryHealthAnalysisService.getInventoryHealth(factoryId, startDate, endDate)); }
                catch (Exception e) { log.warn("Get inventory data failed: {}", ErrorSanitizer.sanitize(e)); }
                finally { if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes(); }
            })),
            // production / quality intentionally omitted here. The Java
            // Production/QualityAnalysisService were random-mock placeholders
            // (new Random(factoryId.hashCode())) that fabricated fake numbers on
            // the customer dashboard. Removed so these fields stay honestly empty
            // (null) until enrich is migrated to read the Python analysis endpoints
            // backed by real gold (agg_factory_batch_daily). See SmartBI consolidation plan.
            java.util.concurrent.CompletableFuture.runAsync(RequestLocaleContext.capture(() -> {
                if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                try { response.setProcurement(procurementAnalysisService.getProcurementOverview(factoryId, startDate, endDate)); }
                catch (Exception e) { log.warn("Get procurement data failed: {}", ErrorSanitizer.sanitize(e)); }
                finally { if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes(); }
            })),
            java.util.concurrent.CompletableFuture.runAsync(RequestLocaleContext.capture(() -> {
                if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                try { response.setDepartmentRanking(departmentAnalysisService.getDepartmentRanking(factoryId, startDate, endDate)); }
                catch (Exception e) { log.warn("Get department ranking failed: {}", ErrorSanitizer.sanitize(e)); }
                finally { if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes(); }
            })),
            java.util.concurrent.CompletableFuture.runAsync(RequestLocaleContext.capture(() -> {
                if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                try { response.setRegionRanking(regionAnalysisService.getRegionRanking(factoryId, startDate, endDate)); }
                catch (Exception e) { log.warn("Get region ranking failed: {}", ErrorSanitizer.sanitize(e)); }
                finally { if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes(); }
            })),
            java.util.concurrent.CompletableFuture.runAsync(RequestLocaleContext.capture(() -> {
                if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                try {
                    DateRangeUtils.DateRange range = DateRangeUtils.rangeByPeriod(period);
                    response.setAlerts(recommendationService.generateAllAlerts(factoryId, range));
                } catch (Exception e) { log.warn("Get alerts failed: {}", ErrorSanitizer.sanitize(e)); }
                finally { if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes(); }
            })),
            java.util.concurrent.CompletableFuture.runAsync(RequestLocaleContext.capture(() -> {
                if (capturedAttrs != null) RequestContextHolder.setRequestAttributes(capturedAttrs, true);
                try { response.setRecommendations(recommendationService.generateRecommendations(factoryId, "all")); }
                catch (Exception e) { log.warn("Get recommendations failed: {}", ErrorSanitizer.sanitize(e)); }
                finally { if (capturedAttrs != null) RequestContextHolder.resetRequestAttributes(); }
            }))
        };
        try {
            java.util.concurrent.CompletableFuture.allOf(futures).join();
        } catch (Exception e) {
            if (e.getCause() instanceof GoldReadException goldFailure) {
                throw goldFailure;
            }
            log.warn("Some enrichment tasks failed: {}", e.getMessage());
        }
    }
}
