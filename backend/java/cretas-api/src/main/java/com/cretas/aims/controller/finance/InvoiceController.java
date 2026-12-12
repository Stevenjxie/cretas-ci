package com.cretas.aims.controller.finance;

import com.cretas.aims.ai.client.AliyunModelAccess;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.entity.enums.InvoiceStatus;
import com.cretas.aims.entity.enums.InvoiceType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.finance.InvoiceService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;
import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.security.RowScopeSupported;
import com.cretas.aims.service.finance.FinanceRowScopeQuery;

/**
 * Bug #4 (P1 RBAC, 2026-04-18): Added class-level @RequirePermission so finance
 * endpoints reject dispatcher/operator/quality users who don't have finance:w.
 * Previously the controller had ZERO permission checks — any authenticated user
 * could POST /request, /request-from-order, /{id}/approve, etc and bypass UI
 * menu-hiding. Read-only endpoints (list/detail) accept finance:read fallback.
 * Matches pattern in ArApController.
 */
@RestController
@RequestMapping("/api/mobile/{factoryId}/finance/invoices")
@RequiredArgsConstructor
@RequirePermission("finance:read_write")
@RowScopeSupported
public class InvoiceController {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private FinanceRowScopeQuery financeRowScopeQuery;

    private final InvoiceService invoiceService;
    private final com.cretas.aims.repository.InvoiceRecordRepository invoiceRecordRepository;
    private final com.cretas.aims.security.DataScopeResolver dataScopeResolver;
    private final com.cretas.aims.service.OssService ossService;
    private final com.cretas.aims.repository.inventory.SalesOrderRepository salesOrderRepository;

    /** Sign only the stored PDF after checking both tenant and source-order data scope. */
    @GetMapping("/{invoiceId}/download-url")
    @RequirePermission({"finance:read_write", "finance:read", "sales:read_write", "sales:read"})
    public ResponseEntity<?> downloadUrl(@PathVariable String factoryId, @PathVariable String invoiceId) {
        var record = invoiceService.getInvoice(factoryId, invoiceId);
        if (record.getSalesOrderId() == null) throw new BusinessException(404, "发票缺少关联订单，无法授权下载");
        var order = salesOrderRepository.findById(record.getSalesOrderId())
                .filter(value -> factoryId.equals(value.getFactoryId()))
                .orElseThrow(() -> new BusinessException(404, "发票关联订单不存在或无权访问"));
        if (financeRowScopeQuery != null) {
            financeRowScopeQuery.requireSalesOrderOwner(factoryId, record.getSalesOrderId());
        } else {
            dataScopeResolver.assertCanAccess(factoryId, order.getCreatedBy());
        }
        if (record.getStatus() != InvoiceStatus.ISSUED || record.getInvoicePdfUrl() == null
                || record.getInvoicePdfUrl().isBlank()) {
            throw new BusinessException(409, "发票尚未出具或缺少PDF附件")
                    .withHint("请到销售订单的开票记录核对审核、出具状态；已出具但缺少PDF时请联系财务核对附件")
                    .withHintTarget("销售订单");
        }
        String url = ossService.signBusinessRead(factoryId, record.getInvoicePdfUrl(), "files/invoices", "images/invoices");
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore())
                .body(Map.of("success", true, "data", Map.of("url", url)));
    }

    @RequireModule("finance_ar")
    @PostMapping("/request")
    @RequirePermission({"finance:read_write", "sales:read_write"})
    public ResponseEntity<?> requestInvoice(
            @PathVariable String factoryId,
            @RequestBody Map<String, Object> body,
            @RequestAttribute(value = "userId", required = false) Long userId) {
        throw manualRequestGone();
    }

    /** 兼容墓碑：按订单手工申请已停用，保留明确 410，防止旧客户端静默误操作。 */
    @RequireModule("finance_ar")
    @PostMapping("/request-from-order")
    @RequirePermission({"finance:read_write", "sales:read_write"})
    public ResponseEntity<?> requestInvoiceFromOrder(
            @PathVariable String factoryId,
            @RequestBody Map<String, Object> body,
            @RequestAttribute(value = "userId", required = false) Long userId) {
        throw manualRequestGone();
    }

    private BusinessException manualRequestGone() {
        return new BusinessException(410, "手工开票申请入口已停用；销售订单全部发货完成后，系统会自动生成待审核开票记录")
                .withHint("请到销售开票工作台审核、驳回或开具系统生成的记录")
                .withHintTarget("销售开票");
    }

    @RequireModule("finance_ar")
    @PostMapping("/{invoiceId}/approve")
    @RequirePermission("finance:read_write")
    public ResponseEntity<?> approve(
            @PathVariable String factoryId,
            @PathVariable String invoiceId,
            @RequestBody(required = false) Map<String, String> body,
            @RequestAttribute(value = "userId", required = false) Long userId) {
        var record = invoiceService.approveInvoice(factoryId, invoiceId, userId,
                body != null ? body.get("notes") : null);
        return ResponseEntity.ok(Map.of("success", true, "data", record, "message", "开票申请已审核通过"));
    }

    @RequireModule("finance_ar")
    @PostMapping("/{invoiceId}/reject")
    @RequirePermission("finance:read_write")
    public ResponseEntity<?> reject(
            @PathVariable String factoryId,
            @PathVariable String invoiceId,
            @RequestBody Map<String, String> body,
            @RequestAttribute(value = "userId", required = false) Long userId) {
        var record = invoiceService.rejectInvoice(factoryId, invoiceId, userId, body.get("notes"));
        return ResponseEntity.ok(Map.of("success", true, "data", record, "message", "开票申请已驳回"));
    }

    @RequireModule("finance_ar")
    @PostMapping("/{invoiceId}/issue")
    @RequirePermission("finance:read_write")
    public ResponseEntity<?> issue(
            @PathVariable String factoryId,
            @PathVariable String invoiceId,
            @RequestPart(value = "file", required = false) MultipartFile pdfFile,
            @RequestAttribute(value = "userId", required = false) Long userId) {
        var record = invoiceService.issueInvoice(factoryId, invoiceId, pdfFile, userId);
        // Issuance already committed. Report the optional OCR failure without inviting a duplicate issue.
        String message = "发票已开具";
        if (record.getOcrErrorMessage() != null && record.getOcrErrorMessage().endsWith(AliyunModelAccess.VISION_DISABLED)) {
            message += "。" + AliyunModelAccess.VISION_DISABLED + "请手动核对发票信息。";
        }
        return ResponseEntity.ok(Map.of("success", true, "data", record, "message", message));
    }

    @GetMapping
    @RequirePermission({"finance:read_write", "finance:read", "sales:read_write", "sales:read"})
    public ResponseEntity<?> list(
            @PathVariable String factoryId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String invoiceType,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        InvoiceStatus s = status != null ? InvoiceStatus.valueOf(status) : null;
        InvoiceType t = invoiceType != null ? InvoiceType.valueOf(invoiceType) : null;
        // Native query (InvoiceRecordRepository.searchInvoices) hardcodes ORDER BY created_at DESC
        // itself — matches SystemLogRepository.searchLogs pattern; don't also pass a Sort here
        // (native query + Pageable Sort combo is untested and risks duplicate/invalid ORDER BY).
        var result = invoiceService.listInvoices(factoryId, s, t, PageRequest.of(page, size));
        return ResponseEntity.ok(Map.of("success", true, "data", result));
    }

    @GetMapping("/{invoiceId}")
    @RequirePermission({"finance:read_write", "finance:read", "sales:read_write", "sales:read"})
    public ResponseEntity<?> detail(@PathVariable String factoryId, @PathVariable String invoiceId) {
        return ResponseEntity.ok(Map.of("success", true, "data", invoiceService.getInvoice(factoryId, invoiceId)));
    }

    /** List all invoice records for a sales order — used by sales order detail page tab. */
    @GetMapping("/by-sales-order/{salesOrderId}")
    @RequirePermission({"finance:read_write", "finance:read", "sales:read_write", "sales:read"})
    public ResponseEntity<?> listBySalesOrder(@PathVariable String factoryId, @PathVariable String salesOrderId) {
        return ResponseEntity.ok(Map.of("success", true,
                "data", invoiceService.listInvoicesBySalesOrder(factoryId, salesOrderId)));
    }

    /**
     * Sprint 4 W1 S-CUSTOMER-TAB-1 — tab 15 (开票 by customer).
     * Paginated, newest first, soft-deleted excluded.
     */
    @GetMapping("/by-customer")
    @com.cretas.aims.annotation.DataScope("created_by")
    @RequirePermission({"finance:read_write", "finance:read", "sales:read_write", "sales:read"})
    public ResponseEntity<?> listByCustomer(
            @PathVariable String factoryId,
            @RequestParam String customerId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.max(1, Math.min(size, 200));
        var pageable = PageRequest.of(safePage - 1, safeSize);
        var owners = financeRowScopeQuery != null ? financeRowScopeQuery.recordCreators(factoryId) : null;
        var scope = com.cretas.aims.security.DataScopeContext.current();
        var p = owners != null && owners.isEmpty()
                ? org.springframework.data.domain.Page.<com.cretas.aims.entity.finance.InvoiceRecord>empty(pageable)
                : owners != null
                ? invoiceRecordRepository.findCustomerInvoicesInOrderScope(factoryId, customerId, owners, pageable)
                : scope != null && scope.isFiltered()
                ? invoiceRecordRepository.findCustomerInvoicesInOrderScope(
                    factoryId, customerId, dataScopeResolver.resolveCreatedByChain(scope), pageable)
                : invoiceRecordRepository.findByFactoryIdAndCustomerIdAndDeletedAtIsNullOrderByCreatedAtDesc(
                    factoryId, customerId, pageable);
        return ResponseEntity.ok(Map.of("success", true, "data", Map.of(
                "content", p.getContent(),
                "totalElements", p.getTotalElements(),
                "totalPages", p.getTotalPages(),
                "page", safePage,
                "size", safeSize
        )));
    }
}
