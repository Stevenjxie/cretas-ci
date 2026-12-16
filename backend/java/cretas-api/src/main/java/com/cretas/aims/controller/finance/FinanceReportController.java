package com.cretas.aims.controller.finance;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.finance.report.BalanceSheetDTO;
import com.cretas.aims.dto.finance.report.CashFlowDTO;
import com.cretas.aims.dto.finance.report.IncomeStatementDTO;
import com.cretas.aims.dto.finance.report.ShipmentSkuMarginDTO;
import com.cretas.aims.dto.finance.report.StatementAmountProjection;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.finance.BalanceSheetService;
import com.cretas.aims.service.finance.CashFlowService;
import com.cretas.aims.service.finance.IncomeStatementService;
import com.cretas.aims.service.finance.ShipmentSkuMarginService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import org.springframework.format.annotation.DateTimeFormat;
import java.time.LocalDate;
import com.cretas.aims.service.finance.VoucherReportScope;
import com.cretas.aims.service.finance.VoucherRowScopeQuery;
import com.cretas.aims.service.finance.VoucherRowScopeContext;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.RowScopeSupported;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.beans.factory.annotation.Autowired;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Sprint 7 T3 报表三表 (Balance Sheet / Income Statement / Cash Flow) REST API.
 *
 * <p>路径 <code>/api/mobile/{factoryId}/finance/report</code>:
 * <ul>
 *   <li>GET /balance-sheet?year=2026&month=5
 *       — 截至 month 月底的资产负债表</li>
 *   <li>GET /income-statement?startYear=2026&startMonth=1&endYear=2026&endMonth=5
 *       — 期间累计利润表 (1-5 月)</li>
 *   <li>GET /cash-flow?startYear=2026&startMonth=1&endYear=2026&endMonth=5
 *       — 期间累计现金流量表 (直接法)</li>
 * </ul>
 *
 * <p>财务读权限控制准入，三表金额另按工厂配置判定。
 *
 * @since 2026-05-20 Sprint 7 T3
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/finance/report")
@RequiredArgsConstructor
@RequirePermission({"finance:read", "finance:read_write"})
public class FinanceReportController {

    private final BalanceSheetService balanceSheetService;
    private final IncomeStatementService incomeStatementService;
    private final CashFlowService cashFlowService;
    private final ShipmentSkuMarginService shipmentSkuMarginService;

    @Autowired
    private StatementAmountAccess statementAmountAccess;

    @GetMapping("/statement-amount-access")
    @RequireModule("finance")
    @RowScopeSupported
    public ResponseEntity<ApiResponse<Boolean>> statementAmountAccess(@PathVariable String factoryId) {
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(ApiResponse.success(statementAmountAccess.canView(factoryId, null)));
    }

    @GetMapping("/shipment-sku-margin")
    public ResponseEntity<ApiResponse<ShipmentSkuMarginDTO>> shipmentSkuMargin(
            @PathVariable String factoryId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodStart,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodEnd) {
        ShipmentSkuMarginDTO report = shipmentSkuMarginService.generate(factoryId, periodStart, periodEnd);
        if (!statementAmountAccess.canView(factoryId, null)) {
            report = report.toBuilder().financialStatement(null).build();
        }
        return ResponseEntity.ok(ApiResponse.success(report));
    }

    /**
     * 经营分析「财务」区块的系统毛利，按工厂配置计算发货收入。
     * 与 {@code /shipment-sku-margin} 同一个服务、同一份收入行与成本来源; 算不全时按缺什么如实降级。
     * 金额按工厂权限配置的财务读权限可见 (S5-12 {@code @PriceScope}: 默认口径换成 finance:read, 由
     * PriceVisibility 只看配置判定); 无权时金额为 null, 状态 / 条数 / 原因照常返回。
     */
    @GetMapping("/shipped-gross-profit")
    @com.cretas.aims.security.PriceScope("finance:read")
    public ResponseEntity<ApiResponse<com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO>> shippedGrossProfit(
            @PathVariable String factoryId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodStart,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodEnd) {
        if (businessRowScope == null) {
            throw new BusinessException(503, "数据范围组件未就绪，访问已停止");
        }
        if (businessRowScope.recordCreatorIds(factoryId) != null) {
            throw new BusinessException(403, "当前数据范围不支持全厂发货毛利");
        }
        var report = shipmentSkuMarginService.summarize(factoryId, periodStart, periodEnd);
        if (!com.cretas.aims.service.finance.ShippedGrossProfitScope.permits(factoryId, businessRowScope, processSecretCosts)) {
            report.setRevenue(null);
            report.setCost(null);
            report.setGrossProfit(null);
            report.setMarginRate(null);
        }
        return ResponseEntity.ok(ApiResponse.success(report));
    }
    @Autowired(required = false)
    private com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope processSecretCosts;
    @Autowired(required = false)
    private BusinessRowScope businessRowScope;
    @Autowired(required = false)
    private VoucherRowScopeQuery voucherRowScopeQuery;

    /**
     * 资产负债表 (截至 year-month 月底余额).
     */
    @GetMapping("/balance-sheet")
    @RowScopeSupported
    public ResponseEntity<ApiResponse<BalanceSheetDTO>> balanceSheet(
            @PathVariable String factoryId,
            @RequestParam Integer year,
            @RequestParam Integer month) {
        java.util.List<Long> creators = scopedCreators(factoryId);
        ResponseEntity.BodyBuilder response = ResponseEntity.ok();
        addScopeHeader(response, creators);
        BalanceSheetDTO dto;
        try (VoucherRowScopeContext ignored = VoucherRowScopeContext.open(null, creators)) {
            dto = balanceSheetService.generate(factoryId, year, month, null);
        }
        VoucherReportScope.applyMetadata(dto, creators != null);
        return response.body(ApiResponse.success(statementAmountAccess.canView(factoryId, null)
                ? dto : StatementAmountProjection.withoutAmounts(dto)));
    }

    /**
     * 利润表 (期间累计).
     */
    @GetMapping("/income-statement")
    @RowScopeSupported
    public ResponseEntity<ApiResponse<IncomeStatementDTO>> incomeStatement(
            @PathVariable String factoryId,
            @RequestParam Integer startYear,
            @RequestParam Integer startMonth,
            @RequestParam Integer endYear,
            @RequestParam Integer endMonth) {
        java.util.List<Long> creators = scopedCreators(factoryId);
        ResponseEntity.BodyBuilder response = ResponseEntity.ok();
        addScopeHeader(response, creators);
        IncomeStatementDTO dto;
        try (VoucherRowScopeContext ignored = VoucherRowScopeContext.open(null, creators)) {
            dto = incomeStatementService.generate(
                    factoryId, startYear, startMonth, endYear, endMonth, null);
        }
        VoucherReportScope.applyMetadata(dto, creators != null);
        boolean visible = statementAmountAccess.canView(factoryId, null);
        // The adjustment ledger is factory-wide and has no voucher creator scope.
        if (visible && creators == null) {
            dto.setCostAdjustmentMessage(shipmentSkuMarginService.costAdjustmentMessage(factoryId,
                    LocalDate.of(startYear, startMonth, 1), java.time.YearMonth.of(endYear, endMonth).atEndOfMonth()));
        }
        return response.body(ApiResponse.success(visible ? dto : StatementAmountProjection.withoutAmounts(dto)));
    }

    /**
     * 现金流量表 (直接法, 期间累计).
     */
    @GetMapping("/cash-flow")
    @RowScopeSupported
    public ResponseEntity<ApiResponse<CashFlowDTO>> cashFlow(
            @PathVariable String factoryId,
            @RequestParam Integer startYear,
            @RequestParam Integer startMonth,
            @RequestParam Integer endYear,
            @RequestParam Integer endMonth) {
        java.util.List<Long> creators = scopedCreators(factoryId);
        ResponseEntity.BodyBuilder response = ResponseEntity.ok();
        addScopeHeader(response, creators);
        CashFlowDTO dto;
        try (VoucherRowScopeContext ignored = VoucherRowScopeContext.open(null, creators)) {
            dto = cashFlowService.generate(
                    factoryId, startYear, startMonth, endYear, endMonth, null);
        }
        VoucherReportScope.applyMetadata(dto, creators != null);
        return response.body(ApiResponse.success(statementAmountAccess.canView(factoryId, null)
                ? dto : StatementAmountProjection.withoutAmounts(dto)));
    }

    // -------------------------------------------------------------------------
    // Excel 导出端点
    // -------------------------------------------------------------------------

    /**
     * 导出资产负债表 xlsx.
     *
     * <p>GET /api/mobile/{factoryId}/finance/report/balance-sheet/export?year=2026&month=5
     */
    @GetMapping("/balance-sheet/export")
    @RequireModule("finance")
    @RowScopeSupported
    public void exportBalanceSheet(
            @PathVariable String factoryId,
            @RequestParam Integer year,
            @RequestParam Integer month,
            HttpServletResponse response) throws Exception {
        if (!statementAmountAccess.canView(factoryId, null)) {
            throw new BusinessException(403, StatementAmountAccess.deniedMessage());
        }
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        java.util.List<Long> creators = scopedCreators(factoryId);
        addScopeHeader(response, creators);
        String fileName;
        try (VoucherRowScopeContext ignored = VoucherRowScopeContext.open(null, creators)) {
            fileName = balanceSheetService.exportBalanceSheet(factoryId, year, month, response.getOutputStream(), null);
        }
        setAttachmentHeader(response, fileName);
        response.flushBuffer();
        log.info("[FinanceReport] balance-sheet export: factoryId={} year={} month={} file={}",
                factoryId, year, month, fileName);
    }

    /**
     * 导出现金流量表 xlsx.
     *
     * <p>GET /api/mobile/{factoryId}/finance/report/cash-flow/export?startYear=2026&startMonth=1&endYear=2026&endMonth=5
     */
    @GetMapping("/cash-flow/export")
    @RequireModule("finance")
    @RowScopeSupported
    public void exportCashFlow(
            @PathVariable String factoryId,
            @RequestParam Integer startYear,
            @RequestParam Integer startMonth,
            @RequestParam Integer endYear,
            @RequestParam Integer endMonth,
            HttpServletResponse response) throws Exception {
        if (!statementAmountAccess.canView(factoryId, null)) {
            throw new BusinessException(403, StatementAmountAccess.deniedMessage());
        }
        response.setContentType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        java.util.List<Long> creators = scopedCreators(factoryId);
        addScopeHeader(response, creators);
        String fileName;
        try (VoucherRowScopeContext ignored = VoucherRowScopeContext.open(null, creators)) {
            fileName = cashFlowService.exportCashFlow(
                    factoryId, startYear, startMonth, endYear, endMonth, response.getOutputStream(), null);
        }
        setAttachmentHeader(response, fileName);
        response.flushBuffer();
        log.info("[FinanceReport] cash-flow export: factoryId={} range={}-{} to {}-{} file={}",
                factoryId, startYear, startMonth, endYear, endMonth, fileName);
    }

    private void setAttachmentHeader(HttpServletResponse response, String fileName) {
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                "attachment; filename*=UTF-8''" + URLEncoder.encode(fileName, StandardCharsets.UTF_8));
    }

    private void addScopeHeader(ResponseEntity.BodyBuilder response, java.util.List<Long> creators) {
        if (creators != null) {
            response.header("X-Finance-Row-Scope", "RESTRICTED_SOURCE_OWNER_PROJECTION");
            response.header("X-Finance-Row-Scope-Note",
                    "Visible source-owner vouchers only; unknown or damaged sources excluded; not a complete statutory report");
        }
    }

    private void addScopeHeader(HttpServletResponse response, java.util.List<Long> creators) {
        if (creators != null) {
            response.setHeader("X-Finance-Row-Scope", "RESTRICTED_SOURCE_OWNER_PROJECTION");
            response.setHeader("X-Finance-Row-Scope-Note",
                    "Visible source-owner vouchers only; unknown or damaged sources excluded; not a complete statutory report");
        }
    }

    private java.util.List<Long> scopedCreators(String factoryId) {
        java.util.List<Long> creators = BusinessRowScope.creators(businessRowScope, factoryId);
        if (creators != null && voucherRowScopeQuery == null) {
            throw new com.cretas.aims.exception.BusinessException(503, "财务行级范围组件未就绪，访问已停止");
        }
        return creators;
    }
}
