package com.cretas.aims.controller.finance;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.finance.RecordTransactionRequest;
import com.cretas.aims.dto.finance.ArApQueryResponses;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.cretas.aims.entity.enums.CounterpartyType;
import com.cretas.aims.entity.enums.PaymentMethod;
import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.utils.TokenUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.*;

import com.cretas.aims.annotation.RequirePermission;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.CounterpartyAmountWriteGate;
import com.cretas.aims.security.RowScopeSupported;
import com.cretas.aims.security.PriceScope;
import com.cretas.aims.security.PriceSensitive;

@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/finance")
@RequiredArgsConstructor
@Tag(name = "应收应付管理", description = "AR/AP 交易记录、对账单、账龄分析")
@RequirePermission("finance:read_write")
@RowScopeSupported
public class ArApController {

    private final ArApService arApService;
    private final ObjectMapper objectMapper;
    private final MobileService mobileService;
    /** R23 audit C4: conditional module check for /adjustment endpoint (counterpartyType-dependent). */
    private final FactoryConfigService factoryConfigService;
    private final com.cretas.aims.service.inventory.OpeningInventoryService openingInventoryService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.finance.FinanceRowScopeQuery financeRowScopeQuery;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ArApAmountAccess amountAccess;

    /**
     * AUD-5 B-A3 sister sweep batch 3 (edge audit 2026-05-20): explicit length caps mirror PG
     * column widths in {@code ar_ap_transactions} table (see {@link ArApTransaction}
     * {@code @Column(length=...)}). Without these, over-length input lets the request reach PG
     * and surfaces as {@code DataIntegrityViolationException} → generic 409 "数据处理异常".
     * Pre-check at controller boundary delivers a specific 400 with a hintTarget instead.
     *
     * <p>{@link RecordTransactionRequest} DTO has no {@code @Size} annotations, so the input
     * arrives unrestricted from Bean Validation. Controller-side pre-check is the safety net.
     *
     * <p>Mirrors PR #48 / PR #76 / PR #78 length-pre-check pattern.
     */
    private static final int PAYMENT_REFERENCE_MAX_LENGTH = 100;
    private static final int REMARK_MAX_LENGTH = 500;

    // ==================== 应收（AR） ====================

    @RequireModule("finance_ar")
    @PostMapping("/receivable")
    @Operation(summary = "记录应收挂账（销售出货）")
    public ApiResponse<ArApTransaction> recordReceivable(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody RecordTransactionRequest request) {
        // AUD-5 B-A3 sister sweep batch 3: length pre-check for paymentReference (100) + remark (500).
        validateRequestLengths(request);
        Long userId = extractUserId(authorization);
        ArApTransaction transaction = arApService.recordReceivable(
                factoryId, request.getCounterpartyId(), request.getOrderId(),
                request.getAmount(), request.getDueDate(), userId, request.getRemark());
        return ApiResponse.success("应收记录创建成功", projectTransaction(factoryId, transaction));
    }

    @RequireModule("finance_ar")
    @PostMapping("/receivable/payment")
    @RequirePermission(PaymentWritePermission.FINANCE)
    @Operation(summary = "记录客户付款（冲减应收）")
    public ApiResponse<ArApTransaction> recordArPayment(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody RecordTransactionRequest request) {
        // AUD-5 B-A3 sister sweep batch 3 (Rule 16: entry-point matrix — AR payment path).
        validateRequestLengths(request);
        Long userId = extractUserId(authorization);
        PaymentMethod method = request.getPaymentMethod() != null
                ? PaymentMethod.valueOf(request.getPaymentMethod()) : PaymentMethod.BANK_TRANSFER;
        // Issue #317 fix: thread orderId (SO id) into service so 快速收款 from SO row
        // persists salesOrderId on the AR_PAYMENT row + updates SO.paidAmount.
        ArApTransaction transaction = arApService.recordArPayment(
                factoryId, request.getCounterpartyId(), request.getOrderId(),
                request.getAmount(), method, request.getPaymentReference(),
                userId, request.getRemark());
        return ApiResponse.success("收款记录创建成功", projectTransaction(factoryId, transaction));
    }

    // ==================== 应付（AP） ====================

    // R23 audit C4: was @RequireModule("finance_ar") — but this endpoint records AP
    // (应付). Factory with only finance_ap enabled couldn't write payables; factory
    // with only finance_ar (no AP) could. Both directions wrong.
    @RequireModule("finance_ap")
    @PostMapping("/payable")
    @Operation(summary = "记录应付挂账（采购入库）")
    public ApiResponse<ArApTransaction> recordPayable(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody RecordTransactionRequest request) {
        // AUD-5 B-A3 sister sweep batch 3 (Rule 16: entry-point matrix — AP path).
        validateRequestLengths(request);
        Long userId = extractUserId(authorization);
        ArApTransaction transaction = arApService.recordPayable(
                factoryId, request.getCounterpartyId(), request.getOrderId(),
                request.getAmount(), request.getDueDate(), userId, request.getRemark());
        return ApiResponse.success("应付记录创建成功", projectTransaction(factoryId, transaction));
    }

    // R23 audit C4: was @RequireModule("finance_ar") — wrong, this is AP payment.
    @RequireModule("finance_ap")
    @PostMapping("/payable/payment")
    @Operation(summary = "记录向供应商付款（冲减应付）")
    public ApiResponse<ArApTransaction> recordApPayment(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody RecordTransactionRequest request) {
        // AUD-5 B-A3 sister sweep batch 3 (Rule 16: entry-point matrix — AP payment path).
        validateRequestLengths(request);
        Long userId = extractUserId(authorization);
        PaymentMethod method = request.getPaymentMethod() != null
                ? PaymentMethod.valueOf(request.getPaymentMethod()) : PaymentMethod.BANK_TRANSFER;
        ArApTransaction transaction = arApService.recordApPayment(
                factoryId, request.getCounterpartyId(), request.getAmount(),
                method, request.getPaymentReference(), userId, request.getRemark());
        return ApiResponse.success("付款记录创建成功", projectTransaction(factoryId, transaction));
    }

    // ==================== 手工调整 ====================

    // R23 audit C4: was @RequireModule("finance_ar") — but this endpoint dispatches by
    // counterpartyType (CUSTOMER → AR, SUPPLIER → AP). Static class-level annotation
    // can't capture the conditional. Module enforcement moved to service layer below
    // (the service throws "模块未启用" when counterpartyType doesn't match an enabled module).
    @PostMapping("/adjustment")
    @Operation(summary = "手工调整余额（PENDING — 需审批）")
    public ApiResponse<ArApTransaction> recordAdjustment(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam CounterpartyType counterpartyType,
            @Valid @RequestBody RecordTransactionRequest request) {
        // AUD-5 B-A3 sister sweep batch 3 (Rule 16: entry-point matrix — adjustment path).
        validateRequestLengths(request);
        // SEC-ADJUST-AMOUNT-1202: submitting a manual adjustment is a person changing the balance; the submitter
        // needs the same whole-factory counterparty amount view as reading it. Checked before anything is written.
        CounterpartyAmountWriteGate.requireBalanceChange(amountAccess, factoryId);
        Long userId = extractUserId(authorization);
        // R23 audit C4 conditional module check: AR adjustment needs finance_ar; AP needs finance_ap.
        String requiredModule = counterpartyType == CounterpartyType.CUSTOMER ? "finance_ar" : "finance_ap";
        if (!factoryConfigService.isModuleEnabled(factoryId, requiredModule)) {
            throw new com.cretas.aims.exception.BusinessException("模块 " + requiredModule + " 未启用");
        }
        ArApTransaction transaction = arApService.recordAdjustment(
                factoryId, counterpartyType, request.getCounterpartyId(),
                request.getAmount(), userId, request.getRemark());
        return ApiResponse.success("调整记录已提交, 等待审批", projectTransaction(factoryId, transaction));
    }

    /**
     * R23 audit C2: approve a PENDING adjustment. Applies amount delta to counterparty
     * balance + flips approval_status to APPROVED. Requires elevated permission
     * 'finance:approve_adjustment' (distinct from 'finance:read_write' that submits).
     * Approver must differ from submitter (4-eyes principle, enforced in service) —— 除非工厂开了
     * 「允许本人审批」, 此时 body {@code {"selfApprovalReason": "..."}} 必填 (红线 4)。
     */
    @RequirePermission("finance:approve_adjustment")
    @PostMapping("/adjustment/{transactionId}/approve")
    @Operation(summary = "审批通过手工调整（应用余额变动）")
    public ApiResponse<ArApTransaction> approveAdjustment(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String transactionId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody(required = false) Map<String, Object> body) {
        // SEC-ADJUST-AMOUNT-1202: approving applies the delta to the balance; finance:approve_adjustment (above)
        // and the amount view are both required. Checked before the service touches the row or the balance.
        CounterpartyAmountWriteGate.requireBalanceChange(amountAccess, factoryId);
        Long approverId = extractUserId(authorization);
        // 红线 4: 提交人本人审批时的原因; 不是本人时不传, 无 body 与改动前一致
        String selfApprovalReason = selfApprovalReasonFrom(body);
        ArApTransaction transaction = arApService.approveAdjustment(
                factoryId, transactionId, approverId, selfApprovalReason);
        return ApiResponse.success("调整已审批通过", projectTransaction(factoryId, transaction));
    }

    /**
     * 红线 4: 本人审批原因只接受字符串。对象/数字/数组用 {@code toString()} 会变成 "{}"、"1" 之类的非空串,
     * 绕过「原因必填」; 非字符串一律按没写原因处理 (本人审批时由开关抛 422 SELF_APPROVAL_REASON_REQUIRED)。
     */
    static String selfApprovalReasonFrom(Map<String, Object> body) {
        Object raw = body == null ? null : body.get("selfApprovalReason");
        return raw instanceof String text ? text : null;
    }

    /**
     * R23 audit C2: reject a PENDING adjustment. No balance change; remark gets reject reason appended.
     */
    @RequirePermission("finance:approve_adjustment")
    @PostMapping("/adjustment/{transactionId}/reject")
    @Operation(summary = "驳回手工调整")
    public ApiResponse<ArApTransaction> rejectAdjustment(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String transactionId,
            @RequestHeader("Authorization") String authorization,
            @RequestParam(required = false) String reason) {
        Long approverId = extractUserId(authorization);
        ArApTransaction transaction = arApService.rejectAdjustment(factoryId, transactionId, approverId, reason);
        return ApiResponse.success("调整已驳回", projectTransaction(factoryId, transaction));
    }

    // ==================== 查询 ====================

    @GetMapping("/transactions")
    @Operation(summary = "交易记录列表")
    @RequirePermission({"finance:read_write", "finance:read"})
    public ApiResponse<PageResponse<ArApTransaction>> listTransactions(
            @PathVariable @NotBlank String factoryId,
            @RequestParam(required = false) CounterpartyType counterpartyType,
            @RequestParam(required = false) String counterpartyId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        PageResponse<ArApTransaction> result = arApService.getTransactions(
                factoryId, counterpartyType, counterpartyId, page, size);
        return ledgerPage(factoryId, projectTransactions(factoryId, result, true));
    }

    /**
     * 应收单维度清单 (G6): 到期日 / 待收 / 逾期天数.
     * 逾期 = 待收为正且到期日已过; 待收为负(多收/冲减)、为零、未知(未对账)都不算逾期, overdueDays 为 0 或 null.
     */
    @GetMapping("/receivable-items")
    @Operation(summary = "应收单清单 (到期日/待收/逾期天数)")
    @RequirePermission({"finance:read_write", "finance:read"})
    @PriceScope(PriceSensitive.FINANCE)
    public ApiResponse<PageResponse<ArApQueryResponses.ReceivableItem>> listReceivableItems(
            @PathVariable @NotBlank String factoryId,
            @RequestParam(required = false) String counterpartyId,
            @RequestParam(defaultValue = "false") boolean overdueOnly,
            @RequestParam(defaultValue = "false") boolean unsettledOnly,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dueFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate dueTo,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        PageResponse<ArApTransaction> raw = arApService.getReceivableItems(
                factoryId, counterpartyId, overdueOnly, unsettledOnly, dueFrom, dueTo, page, size);
        PageResponse<ArApTransaction> projected = projectTransactions(factoryId, raw, true);
        LocalDate today = LocalDate.now();
        var rows = projected.getContent().stream().map(t -> receivableRow(t, today)).toList();
        return ledgerPage(factoryId, PageResponse.of(rows, page, size, projected.getTotalElements()));
    }

    private <T> ApiResponse<PageResponse<T>> ledgerPage(String factoryId, PageResponse<T> page) {
        if (!ArApAmountAccess.currentOrDenied(amountAccess, factoryId).visible()) {
            // @PriceSensitive masks each amount at serialization without changing managed entities.
            var masked = new ArApQueryResponses.MaskedPage<T>();
            org.springframework.beans.BeanUtils.copyProperties(page, masked);
            page = masked;
        }
        return ApiResponse.success("查询成功", page);
    }

    /** 逾期口径见 listReceivableItems; 静态便于单测. */
    static ArApQueryResponses.ReceivableItem receivableRow(ArApTransaction t, LocalDate today) {
        var row = new ArApQueryResponses.ReceivableItem();
        row.setId(t.getId());
        row.setTransactionNumber(t.getTransactionNumber());
        row.setCounterpartyId(t.getCounterpartyId());
        row.setCounterpartyName(t.getCounterpartyName());
        row.setSalesOrderId(t.getSalesOrderId());
        row.setTransactionDate(t.getTransactionDate());
        row.setDueDate(t.getDueDate());
        row.setAmount(t.getAmount());
        row.setSettledAmount(t.getSettledAmount());
        row.setOutstandingAmount(t.getOutstandingAmount());
        row.setPaymentStatus(t.getPaymentStatus());
        if (t.getOutstandingAmount() != null && t.getDueDate() != null) {
            boolean late = t.getOutstandingAmount().signum() > 0 && t.getDueDate().isBefore(today);
            row.setOverdue(late);
            row.setOverdueDays(late ? java.time.temporal.ChronoUnit.DAYS.between(t.getDueDate(), today) : 0L);
        }
        return row;
    }

    /**
     * R28 P2 (R23 P5 deferred): list PENDING adjustments awaiting approval.
     * AR_ADJUSTMENT + AP_ADJUSTMENT types where approval_status='PENDING'.
     * Read endpoint: accepts finance:read_write OR finance:read OR finance:approve_adjustment.
     * The approve_adjustment role needs read access to the queue to act on it.
     *
     * R29 P1: optional filters (counterpartyType / amount range / date range).
     * All omitted = full PENDING list (matches R28 behavior).
     */
    @GetMapping("/adjustments/pending")
    @Operation(summary = "待审批调整记录列表 (含筛选)")
    @RequirePermission({"finance:read_write", "finance:read", "finance:approve_adjustment"})
    public ApiResponse<PageResponse<ArApTransaction>> listPendingAdjustments(
            @PathVariable @NotBlank String factoryId,
            @RequestParam(required = false) CounterpartyType counterpartyType,
            @RequestParam(required = false) BigDecimal minAmount,
            @RequestParam(required = false) BigDecimal maxAmount,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate fromDate,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate toDate,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        PageResponse<ArApTransaction> result = arApService.getPendingAdjustments(
                factoryId, counterpartyType, minAmount, maxAmount, fromDate, toDate, page, size);
        return ledgerPage(factoryId, projectTransactions(factoryId, result, false));
    }

    /**
     * R29 P2: batch approve. Body shape: {ids: [String...]}. Returns
     * {requested, approvedCount, failedCount, failures: [{id, reason}...]}.
     * Per-id outcome — single failure (e.g., 4-eye violation) doesn't abort rest.
     */
    @RequirePermission("finance:approve_adjustment")
    @PostMapping("/adjustments/batch-approve")
    @Operation(summary = "批量审批调整 (最多 100 条)")
    public ApiResponse<Map<String, Object>> batchApproveAdjustments(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody Map<String, Object> body) {
        // SEC-ADJUST-AMOUNT-1202: whole batch refused up front (no per-item partial approvals) without the amount view.
        CounterpartyAmountWriteGate.requireBalanceChange(amountAccess, factoryId);
        Long approverId = extractUserId(authorization);
        @SuppressWarnings("unchecked")
        java.util.List<String> ids = (java.util.List<String>) body.get("ids");
        String selfApprovalReason = selfApprovalReasonFrom(body);
        Map<String, Object> result = arApService.batchApproveAdjustments(
                factoryId, ids, approverId, selfApprovalReason);
        return ApiResponse.success("批量审批完成", result);
    }

    /**
     * R29 P2: batch reject. Body: {ids: [...], reason: "..."}.
     */
    @RequirePermission("finance:approve_adjustment")
    @PostMapping("/adjustments/batch-reject")
    @Operation(summary = "批量驳回调整 (最多 100 条)")
    public ApiResponse<Map<String, Object>> batchRejectAdjustments(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @RequestBody Map<String, Object> body) {
        Long approverId = extractUserId(authorization);
        @SuppressWarnings("unchecked")
        java.util.List<String> ids = (java.util.List<String>) body.get("ids");
        String reason = body.get("reason") != null ? body.get("reason").toString() : null;
        Map<String, Object> result = arApService.batchRejectAdjustments(factoryId, ids, approverId, reason);
        return ApiResponse.success("批量驳回完成", result);
    }

    @GetMapping("/statement")
    @Operation(summary = "对账单（指定期间的交易明细+期初期末余额）")
    @RequirePermission({"finance:read_write", "finance:read"})
    public ApiResponse<ArApQueryResponses.Statement> getStatement(
            @PathVariable @NotBlank String factoryId,
            @RequestParam CounterpartyType counterpartyType,
            @RequestParam String counterpartyId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate) {
        Map<String, Object> statement = arApService.getStatement(
                factoryId, counterpartyType, counterpartyId, startDate, endDate);
        Map<String, Object> summary = new LinkedHashMap<>(statement);
        Object transactionRows = summary.remove("transactions");
        if (!(transactionRows instanceof List<?> rows)) {
            throw new IllegalStateException("Finance statement transactions are missing");
        }
        ArApQueryResponses.Statement response = objectMapper.convertValue(summary, ArApQueryResponses.Statement.class);
        if (!ArApAmountAccess.currentOrDenied(amountAccess, factoryId).visible()) {
            response.setArApAmountNotice(ArApAmountAccess.deniedMessage());
        }
        response.setTransactions(rows.stream().map(ArApTransaction.class::cast).toList());
        return ApiResponse.success("查询成功", response);
    }

    @GetMapping("/aging")
    @Operation(summary = "账龄分析（6桶）")
    @RequirePermission({"finance:read_write", "finance:read"})
    public ApiResponse<List<ArApQueryResponses.Aging>> getAgingAnalysis(
            @PathVariable @NotBlank String factoryId,
            @RequestParam CounterpartyType counterpartyType) {
        var decision = ArApAmountAccess.currentOrDenied(amountAccess, factoryId);
        var rowsOnly = decision.visible() || amountAccess == null ? decision : amountAccess.currentAgingRows(factoryId);
        if (rowsOnly == null || (!rowsOnly.visible() && !rowsOnly.rowsOnly())) {
            throw new BusinessException(403, ArApAmountAccess.deniedMessage());
        }
        // Preserve owner restrictions when a finance reader is allowed rows but no amounts.
        List<Map<String, Object>> aging = ArApAmountAccess.withDecision(rowsOnly,
                () -> arApService.getAgingAnalysis(factoryId, counterpartyType));
        String notice = decision.visible() ? null : ArApAmountAccess.deniedMessage();
        return ApiResponse.success(notice == null ? "查询成功" : notice, aging.stream()
                .map(row -> {
                    var item = objectMapper.convertValue(row, ArApQueryResponses.Aging.class);
                    item.setArApAmountNotice(notice);
                    return item;
                }).toList());
    }

    /**
     * B646: 平台账号跨厂读总览 / 账龄时金额由响应层遮盖 (除驾驶舱外一律遮盖)。带上同一句「无权限」提示,
     * 页面才知道金额是「按权限不显示」而不是 0。工厂账号返回 null (不带提示)。
     */
    private static String platformMaskNotice() {
        return com.cretas.aims.security.AuthenticatedActor.fromCurrentRequest()
                .filter(com.cretas.aims.security.AuthenticatedActor::isPlatformAdmin)
                .map(actor -> ArApAmountAccess.deniedMessage()).orElse(null);
    }

    @GetMapping("/overview")
    @Operation(summary = "财务概览（应收应付汇总）")
    @RequirePermission({"finance:read_write", "finance:read"})
    public ApiResponse<ArApQueryResponses.Overview> getFinanceOverview(
            @PathVariable @NotBlank String factoryId) {
        var decision = ArApAmountAccess.currentOrDenied(amountAccess, factoryId);
        // A platform actor gets counts and rows only: the service withholds every amount for this decision.
        if (!decision.visible()) {
            decision = ArApAmountAccess.rowsOnlyOrDenied(amountAccess, factoryId);
        }
        if (!decision.visible() && !decision.rowsOnly()) {
            var hidden = new ArApQueryResponses.Overview();
            hidden.setArApAmountNotice(ArApAmountAccess.deniedMessage());
            return ApiResponse.success(hidden);
        }
        Map<String, Object> overview = arApService.getFinanceRecordOverview(factoryId, decision);
        var response = objectMapper.convertValue(overview, ArApQueryResponses.Overview.class);
        String notice = platformMaskNotice();
        if (notice != null) response.setArApAmountNotice(notice);
        return ApiResponse.success("查询成功", response);
    }

    @GetMapping("/credit-check")
    @Operation(summary = "信用额度检查")
    @RequirePermission({"finance:read_write", "finance:read", "sales:read"})
    public ApiResponse<Map<String, Object>> checkCreditLimit(
            @PathVariable @NotBlank String factoryId,
            @RequestParam @NotBlank String customerId,
            @RequestParam BigDecimal amount) {
        requireAllFactoryScope(factoryId);
        boolean withinLimit = arApService.checkCreditLimit(factoryId, customerId, amount);
        return ApiResponse.success("查询成功", Map.of("withinCreditLimit", withinLimit));
    }

    // ==================== 内部方法 ====================

    private Long extractUserId(String authorization) {
        String token = TokenUtils.extractToken(authorization);
        return mobileService.getUserFromToken(token).getId();
    }

    private void requireAllFactoryScope(String factoryId) {
        if (financeRowScopeQuery == null) {
            if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() != null) {
                throw new BusinessException(503, "数据范围组件未就绪，访问已停止");
            }
            return;
        }
        financeRowScopeQuery.requireAll(factoryId);
    }

    private ArApTransaction projectTransaction(String factoryId, ArApTransaction transaction) {
        if (financeRowScopeQuery == null) {
            if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() != null) {
                throw new BusinessException(503, "数据范围组件未就绪，访问已停止");
            }
            return transaction;
        }
        return financeRowScopeQuery.responseTransaction(factoryId, transaction);
    }

    private PageResponse<ArApTransaction> projectTransactions(String factoryId,
                                                               PageResponse<ArApTransaction> transactions,
                                                               boolean recordScope) {
        if (financeRowScopeQuery == null) {
            if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() != null) {
                throw new BusinessException(503, "数据范围组件未就绪，访问已停止");
            }
            return transactions;
        }
        return recordScope ? financeRowScopeQuery.responseRecordTransactions(factoryId, transactions)
                : financeRowScopeQuery.responseTransactions(factoryId, transactions);
    }

    // ==================== 期初建账修正 (opening AP correction) ====================

    /**
     * 修正"误走采购入库建账"产生的幽灵应付 —— <b>管理员专用</b>。
     *
     * <p>客户把期初存货当采购入库录入 → 每个物料挂了供应商应付 (¥436k 幽灵应付), 但客户并不欠供应商钱。
     * 本操作红冲指定应付 + 补正确的期初凭证 (借 1403 / 贷 4001), <b>库存数量不动</b>。幂等 + 留痕。
     * 要修正哪几笔由 {@code apTransactionIds} 传入 (不硬编码任何租户/记录), organizer 审阅后对具体记录调用。</p>
     *
     * <p>权限: 覆盖类级 {@code finance:read_write}, 收紧到 {@code finance:approve_adjustment} (审批级, 4-眼)。</p>
     */
    @RequirePermission("finance:approve_adjustment")
    @RequireModule("finance_ap")
    @PostMapping("/opening/correct-misrouted-ap")
    @Operation(summary = "修正误走采购入库建账的幽灵应付 (红冲应付 + 补期初凭证, 库存不动) — 管理员专用")
    public ApiResponse<com.cretas.aims.dto.finance.OpeningApCorrectionResult> correctMisroutedOpeningAp(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody com.cretas.aims.dto.finance.OpeningApCorrectionRequest request) {
        requireAllFactoryScope(factoryId);
        // SEC-ADJUST review P1: the credit note lowers supplier.currentBalance and posts a voucher for any AP_INVOICE
        // in the factory, so it is a person changing the balance like approving an adjustment; the amount view is
        // required on top of finance:approve_adjustment. Checked before any reversal is looked up or written.
        CounterpartyAmountWriteGate.requireBalanceChange(amountAccess, factoryId);
        Long userId = extractUserId(authorization);
        log.info("期初建账修正(幽灵应付红冲): factoryId={}, apCount={}", factoryId,
                request.getApTransactionIds() != null ? request.getApTransactionIds().size() : 0);
        com.cretas.aims.dto.finance.OpeningApCorrectionResult result =
                openingInventoryService.correctMisroutedOpeningAp(factoryId, request, userId);
        return ApiResponse.success("幽灵应付修正完成", result);
    }

    // ==================== Boundary validators (AUD-5 B-A3 sister sweep batch 3) ====================

    /**
     * AUD-5 B-A3 sister sweep batch 3 (edge audit 2026-05-20): length pre-check for
     * {@code paymentReference} (PG VARCHAR 100) and {@code remark} (PG VARCHAR 500) on
     * all AR/AP write paths (receivable / receivable-payment / payable / payable-payment /
     * adjustment). Rule 16 entry-point matrix — all 5 entry points share this validator.
     *
     * <p>{@link RecordTransactionRequest} DTO has no {@code @Size} annotations, so without
     * this pre-check an over-length input reaches PG and surfaces as
     * {@link org.springframework.dao.DataIntegrityViolationException} → generic 409
     * "数据处理异常". Pre-check delivers a specific 400 with the actual vs allowed length.
     *
     * <p>Mirrors PR #48 / PR #78 pattern.
     */
    private void validateRequestLengths(RecordTransactionRequest request) {
        String paymentReference = request.getPaymentReference();
        if (paymentReference != null && paymentReference.length() > PAYMENT_REFERENCE_MAX_LENGTH) {
            throw new BusinessException(400,
                    "付款凭证号最长 " + PAYMENT_REFERENCE_MAX_LENGTH + " 字符 (当前 " + paymentReference.length() + ")")
                    .withHint("请使用更短的银行流水号/支付凭证号")
                    .withSeverity("warning")
                    .withHintTarget("paymentReference");
        }
        String remark = request.getRemark();
        if (remark != null && remark.length() > REMARK_MAX_LENGTH) {
            throw new BusinessException(400,
                    "备注最长 " + REMARK_MAX_LENGTH + " 字符 (当前 " + remark.length() + ")")
                    .withHint("请使用更短的备注 (上限 500 字符)")
                    .withSeverity("warning")
                    .withHintTarget("remark");
        }
    }
}
