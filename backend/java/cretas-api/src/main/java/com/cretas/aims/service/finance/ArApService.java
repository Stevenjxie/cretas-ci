package com.cretas.aims.service.finance;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.enums.CounterpartyType;
import com.cretas.aims.entity.enums.PaymentMethod;
import com.cretas.aims.entity.finance.ArApTransaction;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

public interface ArApService {

    // ==================== 挂账（应收/应付产生） ====================

    /** 销售出货 → 产生应收（AR_INVOICE） */
    ArApTransaction recordReceivable(String factoryId, String customerId,
                                      String salesOrderId, BigDecimal amount,
                                      LocalDate dueDate, Long operatedBy, String remark);

    /**
     * 幂等、不抛异常的销售发货应收挂账 —— 供与调用方共享事务的自动化调用方使用
     * （{@code shipDelivery} 对同一 SO 多次分批发货的自动挂账）。
     *
     * <p><b>金额口径 (🔴🔒 2026-08-28 修复)</b>: {@code amount} 必须传<b>本次子发运单的实发金额</b>
     * （Σ 实际发货数量 × 单价, 即 {@code SalesDeliveryRecord.totalAmount}）, <b>不是</b> SO 的
     * 订单金额。旧实现按订单金额挂账, 而仓管在确认发货时可以覆盖【实际发货数量】
     * （{@code warehouseConfirmDelivery}, 客户原话「车装不下 / 现场少装」）—— 覆盖后重算的是
     * 发货单的 totalAmount, 应收取的却是订单金额, 两个数就此分家。prod 实测:
     * <ul>
     *   <li>超发 {@code SO-20260828-0012}: 订 2 盒 → 仓管填 5 → 库存真扣 5, 发运单 110.62,
     *       <b>应收只有 44.25</b>, 订单 COMPLETED ⇒ 3 盒没人收钱（<b>无条件错</b>）</li>
     *   <li>少发 {@code SO-20260828-0013}: 订 4 盒 → 仓管填 2 → 发运单 44.25,
     *       <b>应收 88.50</b> ⇒ 客户被多收（剩余永不发货时成为真多收）</li>
     * </ul>
     *
     * <p><b>幂等键 = (sourceType, sourceId) = 每张子发运单</b>（旧实现按 SO 幂等 → 分批发货只挂
     * 首笔订单全额）。同一发运单重复确认返回既有记录, 不重复挂账; 不同发运单各挂各的实发额,
     * 累计 = 实发总额。DB 侧由 {@code uk_aat_ar_invoice_per_shipment} 兜底
     * （V20261031_06 把「每 SO 一条」换成「每发运单一条」）。
     *
     * <p>⚠️ 只有子发运单会走到这里: {@code shipDelivery} 对 {@code record_role='MASTER'} 直接抛
     * 409「母发货单不能直接确认发货」, 所以母单不会重复挂一笔。
     *
     * <p>与 {@link #recordReceivable} 不同, 本方法对「预期的跳过条件」<b>绝不抛异常</b>:
     * 在共享 {@code @Transactional} 内抛异常会把事务标记为 rollback-only, 调用方外层 commit
     * 会抛 {@code UnexpectedRollbackException}（doomed-tx, 客户看到误导性 409, 且<b>货发不出去</b>）。
     * 这正是采购侧 2026-07-02 修过的同一个坑。因此本方法:
     * <ul>
     *   <li>该 (sourceType, sourceId) 已有 AR_INVOICE → 返回<b>既有记录</b>（幂等, 防双击）;</li>
     *   <li>金额缺失/非正（发运单无单价、实发为 0）、客户不存在、或 SO 状态不允许挂账
     *       → 返回 {@code null}（跳过）。发货不能被应收侧前置条件阻塞, 且金额缺失时
     *       <b>诚实不挂</b>（不伪造 0 应收, 也不回落到订单金额 —— 那正是本次要修的缺陷）;</li>
     *   <li>否则创建并返回新的 AR_INVOICE, 同时写入 {@code salesOrderId}（SO 溯源）
     *       与 {@code sourceType/sourceId}（幂等键）。</li>
     * </ul>
     *
     * <p>手工挂账入口（{@code ArApController /receivable}）仍用 {@link #recordReceivable},
     * 保留 409 防重复的防呆提示; 本方法仅用于发货自动挂账这类「不得阻塞主流程」的共享事务场景。
     *
     * @param amount     本次子发运单实发金额（Σ 实发数量 × 单价）, 非 SO 订单金额
     * @param sourceType 幂等来源类型, 发货挂账固定传 {@code "SALES_DELIVERY"}
     * @param sourceId   幂等来源 ID, 传子发运单 ID（{@code SalesDeliveryRecord.id}）
     */
    ArApTransaction recordReceivableIfAbsent(String factoryId, String customerId,
                                             String salesOrderId, String sourceType, String sourceId,
                                             BigDecimal amount,
                                             LocalDate dueDate, Long operatedBy, String remark);

    /** 采购入库 → 产生应付（AP_INVOICE） */
    ArApTransaction recordPayable(String factoryId, String supplierId,
                                   String purchaseOrderId, BigDecimal amount,
                                   LocalDate dueDate, Long operatedBy, String remark);

    /**
     * 幂等、不抛异常的采购入库应付挂账 — 供与调用方共享事务的自动化调用方使用
     * （如 confirmReceive 对同一 PO 多次分批入库的自动挂账）。
     *
     * <p><b>金额口径 (🔴🔒 2026-07-03 修复)</b>: {@code amount} 必须传<b>本次入库的实收金额</b>
     * (Σ 实收数量 × 单价, 即 {@code PurchaseReceiveRecord.totalAmount})，<b>不是</b> PO 的
     * 计划总额 {@code order.getTotalAmount()}。旧实现按 PO 计划总额挂账 —— 六膳门超收 130kg
     * (计划 100kg) 时应付被低计 (只挂 100×20=2000, 实收 130×20=2600, 差 600 永久漏挂)。
     * 现按每次入库单实收值分笔挂账 (per-receive incremental)，多次分批各挂各的实收值，
     * 累计 = 实收总额；超收/少收都据实反映。
     *
     * <p><b>幂等键改为 (sourceType, sourceId) = 每张入库单</b> (旧实现按 PO 幂等 → 分批只挂
     * 首笔全额)。同一入库单重复确认返回已存在记录，不重复挂账；不同入库单各挂各的实收值。
     *
     * <p>与 {@link #recordPayable} 不同，本方法对"预期的跳过条件"<b>绝不抛异常</b>：
     * 在共享 {@code @Transactional} 内抛异常会把事务标记为 rollback-only，调用方外层 commit
     * 会抛 {@code UnexpectedRollbackException}（doomed-tx，客户看到误导性 409）。因此本方法：
     * <ul>
     *   <li>当该 (sourceType, sourceId) 已有 AP_INVOICE 时返回<b>已存在的记录</b>（幂等 —
     *       同一入库单只挂一次，防双击/重复确认，金额不双计）；</li>
     *   <li>当金额缺失/非正（如入库单无单价、实收值为 0）、供应商不存在、或采购订单状态不允许
     *       挂账时返回 {@code null}（跳过）—— 收货入库不能被应付侧的前置条件阻塞，
     *       且金额缺失时诚实不挂 (不伪造 0 应付)；</li>
     *   <li>否则创建并返回新的 AP_INVOICE（与 recordPayable 成功路径一致），同时写入
     *       {@code purchaseOrderId} (PO 溯源) 与 {@code sourceType/sourceId} (幂等键)。</li>
     * </ul>
     *
     * <p>手工挂账入口（ArApController /payable）仍用 {@link #recordPayable}，保留 409 防重复的
     * 防呆提示；本方法仅用于收货自动挂账这类"不得阻塞主流程"的共享事务场景。
     *
     * @param amount 本次入库单实收金额 (Σ 实收数量 × 单价)，非 PO 计划总额
     * @param sourceType 幂等来源类型，收货挂账固定传 {@code "PURCHASE_RECEIVE"}
     * @param sourceId   幂等来源 ID，传入库单 ID ({@code PurchaseReceiveRecord.id})
     */
    ArApTransaction recordPayableIfAbsent(String factoryId, String supplierId,
                                          String purchaseOrderId, String sourceType, String sourceId,
                                          BigDecimal amount,
                                          LocalDate dueDate, Long operatedBy, String remark);

    /** Non-PO payable source, e.g. restaurant supplier delivery note. Idempotent by sourceType/sourceId. */
    ArApTransaction recordPayableFromSource(String factoryId, String supplierId,
                                            String sourceType, String sourceId,
                                            BigDecimal amount, LocalDate dueDate,
                                            Long operatedBy, String remark);

    /**
     * 红冲 (reverse) 一笔"误走采购入库建账"产生的幽灵应付挂账。
     *
     * <p>用于期初建账修正: 客户把期初存货当采购入库录入 → 每个物料挂了一笔供应商应付 (AP_INVOICE),
     * 但客户并不欠供应商钱。本方法对指定的 AP_INVOICE 建一笔<b>反向</b> AP_CREDIT_NOTE
     * (金额 = 原额取负), 把供应商应付余额减回去 —— 净额归零。会计侧的正确期初凭证
     * (借 1403 / 贷 4001) 由调用方 (OpeningInventoryService) 另行过账, 本方法只管应付台账。
     *
     * <p><b>幂等</b>: 以 {@code (sourceType=OPENING_AP_CORRECTION, sourceId=apTransactionId)} 为键 —— 同一笔应付
     * 重复调用返回<b>已有的红冲交易</b>, 不重复冲减余额。返回值的 {@code amount} 为负 (红冲额), 供调用方
     * 取绝对值补记期初凭证。
     *
     * <p>校验: 交易须存在、属于当前工厂、类型为 {@code AP_INVOICE} (供应商挂账); 否则抛业务异常。
     *
     * @return 红冲交易 (AP_CREDIT_NOTE); 若已红冲过则返回既有那笔 (幂等命中)
     */
    ArApTransaction reverseOpeningPayable(String factoryId, String apTransactionId,
                                          String reason, Long operatedBy);

    // ==================== 收付款（冲减应收/应付） ====================

    /**
     * 收到客户付款（AR_PAYMENT）
     *
     * Issue #317 fix: salesOrderId param added so 快速收款 from SO row persists
     * the link. Was orphan-receipt: SO.paidAmount stayed null, SO 收款记录 tab
     * '暂无数据', SO.paymentStatus stayed UNPAID. Pass null when payment is not
     * scoped to a SO (e.g. on-account customer prepayment).
     *
     * <p>🔴🔒 follow-up to #577 (2026-09-04): 当 salesOrderId 非空时, 本方法还会按 FIFO 把收款
     * 分配到该 SO 下状态已知的开放 AR_INVOICE, 维护它们的 settled_amount/outstanding_amount/
     * paymentStatus (mirrors AP 的 {@link com.cretas.aims.service.finance.PayableSettlementService},
     * 见 {@code ArApServiceImpl} 的 {@code applyPaymentToOpenArInvoices} 实现细节)。salesOrderId
     * 为空 (客户挂账预收款) 时不分配到任何发票, 仅体现在 Customer.currentBalance 上。
     */
    ArApTransaction recordArPayment(String factoryId, String customerId,
                                     String salesOrderId, BigDecimal amount,
                                     PaymentMethod method, String paymentReference,
                                     Long operatedBy, String remark);

    /** 已核实的登记收款，来源唯一，不与同额快速收款合并。 */
    ArApTransaction postVerifiedPayment(com.cretas.aims.entity.finance.PaymentRecord record, Long verifiedBy);

    /** 向供应商付款（AP_PAYMENT） */
    ArApTransaction recordApPayment(String factoryId, String supplierId,
                                     BigDecimal amount, PaymentMethod method,
                                     String paymentReference, Long operatedBy, String remark);

    // ==================== 手工调整（R23 audit C2: PENDING_APPROVAL workflow） ====================

    /**
     * R23 audit C2: creates AR_ADJUSTMENT/AP_ADJUSTMENT in PENDING state.
     * Customer/supplier balance is NOT mutated until approveAdjustment() runs.
     * Pre-R23 this immediately mutated balance — bypass of dual-control gate.
     */
    ArApTransaction recordAdjustment(String factoryId, CounterpartyType counterpartyType,
                                      String counterpartyId, BigDecimal amount,
                                      Long operatedBy, String remark);

    /**
     * #3(a) 退货资金链: 同 {@link #recordAdjustment(String, CounterpartyType, String, BigDecimal, Long, String)}
     * 但把调整挂到来源单据 ({@code sourceType}/{@code sourceId}), 使父单据被驳回时可级联撤销这条
     * 挂起的 PENDING 调整 (见 {@link #cancelPendingAdjustmentsBySource}). 余额同样在审批前不变动。
     */
    ArApTransaction recordAdjustment(String factoryId, CounterpartyType counterpartyType,
                                      String counterpartyId, BigDecimal amount,
                                      Long operatedBy, String remark,
                                      String sourceType, String sourceId);

    /**
     * #3(a) 退货资金链: 级联撤销某来源单据 (如退货单) 下所有<b>挂起 (PENDING)</b> 的 AR/AP 调整。
     *
     * <p>触发场景: 无货退款单在业务审批时已 {@link #recordAdjustment} 挂起一条 PENDING 冲减,
     * 若财务随后驳回该退货单, 这条 PENDING 调整必须一并作废, 否则它仍留在审批队列可被第 2 位
     * 审批人通过 → 为一张已驳回的退货单变动客户/供应商余额 (资金泄漏)。
     *
     * <p>语义: 系统级联作废, <b>非</b>手工 4-眼驳回 (不校验 operatedBy≠approvedBy), 因为这是父单据
     * 状态机驱动的撤销而非双人复核。余额不动, 调整行置 {@code REJECTED} (无 CANCELLED 枚举, 复用
     * REJECTED 保持 DB CHECK 兼容), remark 追加撤销原因。幂等: 无匹配 PENDING 行 → 返回 0, no-op。
     *
     * @return 被撤销的调整数量 (通常 0 或 1)
     */
    int cancelPendingAdjustmentsBySource(String factoryId, String sourceType, String sourceId,
                                         Long operatedBy, String reason);

    /**
     * R23 audit C2: approve a PENDING adjustment. Applies amount delta to counterparty
     * balance + flips approval_status to APPROVED. Requires elevated permission
     * (controller enforces 'finance:approve_adjustment'). Approver must differ from
     * operatedBy (4-eyes principle).
     */
    default ArApTransaction approveAdjustment(String factoryId, String transactionId, Long approvedBy) {
        return approveAdjustment(factoryId, transactionId, approvedBy, null);
    }

    /**
     * 同上, 带本人审批原因 (纪律排查红线 4, 2026-11-13): 提交人 = 审批人时, 工厂开了「允许本人审批」
     * 才放行, 且必须写原因; 放行后在调整记录上标 {@code selfApproved} 并保存原因。开关关 ⇒ 四眼照旧拒绝。
     * 不是本人时忽略 {@code selfApprovalReason}。
     */
    ArApTransaction approveAdjustment(String factoryId, String transactionId, Long approvedBy,
                                      String selfApprovalReason);

    /**
     * R23 audit C2: reject a PENDING adjustment. No balance change; row persists with
     * approval_status=REJECTED + approver + reject reason in remark (appended).
     *
     * <p>提交人驳回自己的调整同样受「允许本人审批」开关管 (与退款驳回同口径): 开关关 ⇒ 拒绝;
     * 开 ⇒ 驳回原因即本人审批原因, 必填, 并留痕。
     */
    ArApTransaction rejectAdjustment(String factoryId, String transactionId, Long approvedBy, String reason);

    // ==================== 查询 ====================

    /** 分页查询交易记录 */
    PageResponse<ArApTransaction> getTransactions(String factoryId,
                                                   CounterpartyType counterpartyType,
                                                   String counterpartyId,
                                                   int page, int size);

    /**
     * 应收单(AR_INVOICE)维度清单, 按到期日升序 (G6).
     * overdueOnly = 待收为正且到期日已过 (待收为负/为零/未知 都不算逾期); unsettledOnly = 待收为正.
     */
    PageResponse<ArApTransaction> getReceivableItems(String factoryId, String counterpartyId,
                                                     boolean overdueOnly, boolean unsettledOnly,
                                                     java.time.LocalDate dueFrom, java.time.LocalDate dueTo,
                                                     int page, int size);

    /**
     * R28 P2 (R23 P5 deferred): list PENDING adjustments awaiting approval.
     * Filters: factoryId + approval_status='PENDING' + transaction_type IN
     * (AR_ADJUSTMENT, AP_ADJUSTMENT). Sorted newest first (created_at DESC).
     */
    PageResponse<ArApTransaction> getPendingAdjustments(String factoryId, int page, int size);

    /**
     * R29 P1: list PENDING adjustments with filters. All filter params optional;
     * null skips the corresponding clause. counterpartyType filters CUSTOMER vs
     * SUPPLIER, amount range works on absolute amount, date range on createdAt.
     */
    PageResponse<ArApTransaction> getPendingAdjustments(
            String factoryId, CounterpartyType counterpartyType,
            BigDecimal minAmount, BigDecimal maxAmount,
            LocalDate fromDate, LocalDate toDate,
            int page, int size);

    /**
     * R29 P2 batch approve: process up to 100 PENDING adjustment ids, returning
     * per-id outcome. Atomic at the row level (each id is its own @Transactional
     * via approveAdjustment). 提交人本人的条目按工厂「允许本人审批」开关逐条处理 (红线 4):
     * 开关关 ⇒ 该条失败 (4 眼原则), 不影响别人的条目; 开关开 ⇒ 需本人审批原因, 有原因则通过并留痕
     * self_approved + 原因, 没原因该条以 422 SELF_APPROVAL_REASON_REQUIRED 失败。本重载不带原因。
     */
    default java.util.Map<String, Object> batchApproveAdjustments(
            String factoryId, java.util.List<String> transactionIds, Long approvedBy) {
        return batchApproveAdjustments(factoryId, transactionIds, approvedBy, null);
    }

    /** 批量审批, 带本人审批原因: 只对其中「提交人 = 审批人」的条目生效, 其余条目忽略。 */
    java.util.Map<String, Object> batchApproveAdjustments(
            String factoryId, java.util.List<String> transactionIds, Long approvedBy,
            String selfApprovalReason);

    /**
     * R29 P2 batch reject: same shape as batch approve. Reason applies to all.
     */
    java.util.Map<String, Object> batchRejectAdjustments(
            String factoryId, java.util.List<String> transactionIds,
            Long approvedBy, String reason);

    /** 对账单：指定期间的交易明细 + 期初/期末余额 */
    Map<String, Object> getStatement(String factoryId, CounterpartyType counterpartyType,
                                      String counterpartyId,
                                      LocalDate startDate, LocalDate endDate);

    /** 账龄分析（6桶） */
    List<Map<String, Object>> getAgingAnalysis(String factoryId, CounterpartyType counterpartyType);

    /**
     * 已逾期（到期日早于今天、未结清 &gt; 0）的应收单据明细，与 {@link #getAgingAnalysis} CUSTOMER 分支同源同范围同口径：
     * 各行 outstanding 之和 == 账龄各逾期桶之和。每行包含 transactionNumber、counterpartyId、counterpartyName、
     * outstanding、dueDate 和 daysOverdue。
     */
    List<Map<String, Object>> getOverdueReceivableDocuments(String factoryId);

    /** 财务概览统计 */
    Map<String, Object> getFinanceOverview(String factoryId);

    /** Overview for the AR/AP page, using the same effective ownership as its transaction list. */
    Map<String, Object> getFinanceRecordOverview(String factoryId, com.cretas.aims.security.ArApAmountAccess.Decision access);

    /** 信用检查：客户余额是否超过信用额度 */
    boolean checkCreditLimit(String factoryId, String customerId, BigDecimal additionalAmount);
}
