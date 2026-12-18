package com.cretas.aims.service.inventory;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.inventory.CreateDeliveryRequest;
import com.cretas.aims.dto.inventory.CreateDeliveryShipmentRequest;
import com.cretas.aims.dto.inventory.CreateSalesOrderRequest;
import com.cretas.aims.dto.inventory.SalesOrderReservationDTO;
import com.cretas.aims.dto.inventory.UpdateSalesOrderRequest;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction;

import java.util.List;
import java.util.Map;

public interface SalesService {

    // ==================== 销售订单 ====================

    SalesOrder createSalesOrder(String factoryId, CreateSalesOrderRequest request, Long userId);

    SalesOrder getSalesOrderById(String factoryId, String orderId);

    /** PRESTOCKED 销售订单当前生效的精确成品批次预留。 */
    List<SalesOrderReservationDTO> getActiveReservations(String factoryId, String orderId);

    PageResponse<SalesOrder> getSalesOrders(String factoryId, int page, int size);

    /** Bug G fix: keyword search overload (qa-prompt v2.3 Rule 12.1) */
    PageResponse<SalesOrder> getSalesOrders(String factoryId, String keyword, int page, int size);

    PageResponse<SalesOrder> getSalesOrdersByStatus(String factoryId, SalesOrderStatus status, int page, int size);

    /**
     * 按状态 / 订单日期筛选的销售订单列表 (每个条件可选, null = 不限), 在分页之前由数据库过滤, 并按 DataScope 收窄。
     * AI 工具 order_list / order_query 走这里 —— {@link #getSalesOrdersByStatus} 不按 DataScope 收窄。
     */
    PageResponse<SalesOrder> getSalesOrdersFiltered(String factoryId, SalesOrderStatus status,
                                                    java.time.LocalDate orderDateFrom, java.time.LocalDate orderDateTo,
                                                    int page, int size);
    PageResponse<SalesOrder> getSalesOrdersInExecutionScope(String factoryId, SalesOrderStatus status,
            java.time.LocalDate from, java.time.LocalDate to, int page, int size, Long userId, String role);

    /**
     * 同上, 但 {@code factoryWide=true} 时在核对调用者身份 (同一次 recordAccessForExecution, 401/403 照旧) 之后不按创建人收窄。
     * 只给已判定持有 {@code shipment:pending:view_all} 的「今日待发」用 (SEC-PERSON-GRANT-1202 Q3)。
     */
    PageResponse<SalesOrder> getSalesOrdersInExecutionScope(String factoryId, SalesOrderStatus status,
            java.time.LocalDate from, java.time.LocalDate to, int page, int size, Long userId, String role,
            boolean factoryWide);

    /**
     * 列表页服务端搜索: 关键词(订单号/客户/销售员/备注) + 状态 + 订单日期, 每项可选, 在分页之前由数据库过滤,
     * 总数随过滤变化, 按 DataScope 收窄。原型统一 DECISIONS 十九。
     */
    PageResponse<SalesOrder> searchSalesOrders(String factoryId, SalesOrderStatus status, String keyword,
                                               java.time.LocalDate orderDateFrom, java.time.LocalDate orderDateTo,
                                               int page, int size);

    SalesOrder confirmOrder(String factoryId, String orderId, Long initiatorUserId);

    /** 提交财务审核: CONFIRMED -> PENDING_FINANCE_REVIEW */
    SalesOrder submitForFinanceReview(String factoryId, String orderId, Long initiatorUserId);

    /** Apply an OA action and project the persisted workflow state back to the sales order. */
    SalesOrder applyWorkflowAction(String factoryId,
                                   String orderId,
                                   String instanceId,
                                   Long actorId,
                                   String actorRole,
                                   HistoryAction action,
                                   String notes);

    /**
     * AI 审批工具专用 (SEC-XT-FOLLOW F6): 锁住业务单后由引擎核对 {@code expectedNodeId} 仍是当前节点,
     * 变了 409 {@code OA_TASK_NODE_CHANGED}; 锁内实例已结束 409 {@code OA_TASK_ALREADY_ENDED},
     * 不原样返回当成功。{@code expectedNodeId} 为空同样 409, 不按当前节点猜。
     */
    SalesOrder applyWorkflowActionAtNode(String factoryId,
                                         String orderId,
                                         String instanceId,
                                         Long actorId,
                                         String actorRole,
                                         String expectedNodeId,
                                         HistoryAction action,
                                         String notes);

    /** 财务审核通过: PENDING_FINANCE_REVIEW -> FINANCE_APPROVED, 触发供应链联动 */
    SalesOrder financeApproveOrder(String factoryId, String orderId, String notes, Long reviewerId);

    /**
     * 六扇门 V1 §2.2 (audit fix 2026-04-26 #6): finance approve with optional
     * estimatedCost. If provided, persists to sales_orders.estimated_cost and
     * auto-computes estimated_profit = totalAmount - estimatedCost.
     */
    SalesOrder financeApproveOrder(String factoryId, String orderId, String notes,
                                    java.math.BigDecimal estimatedCost, Long reviewerId);

    /** 财务审核驳回: PENDING_FINANCE_REVIEW -> FINANCE_REJECTED */
    SalesOrder financeRejectOrder(String factoryId, String orderId, String reason, Long reviewerId);

    /**
     * Sprint4-H F-AR-1: 财务成本核算视图 — 拉 BOM 标准成本 + 当前预估成本 +
     * (订单完成后) 实际生产成本, 自动计算预估利润 vs 实际利润对比.
     */
    com.cretas.aims.dto.inventory.FinanceCostBreakdown getOrderCostBreakdown(String factoryId, String orderId);

    /**
     * 六扇门多段生产成本逐段分配 — 回溯成品←半成品←原料链, 逐段拆 料/人工/制费 +
     * 半成品 unitCost 逐段累积 (#713 移动均价) + 每盒贡献。
     *
     * <p>契合六扇门两点报工 (#718): 没有逐道工序数据, 成本按"段"
     * (原料→半1→半2→成品, 每段=一次两点报工转化=一行 SemiFinishedInventory) 分摊。
     * 两点报工人工"登下一期"未结时该段人工诚实 null。
     */
    com.cretas.aims.dto.inventory.MultiStageCostBreakdown getOrderMultiStageCost(String factoryId, String orderId);

    /**
     * B3 售价趋势 — 财审辅助决策.
     *
     * <p>返回该工厂该产品最近 N 笔成交销售订单的单价明细（非草稿/取消状态），
     * 供财务审核人员快速判断本单售价是否偏离历史水平。
     *
     * @param factoryId     工厂 ID
     * @param productTypeId 产品类型 ID
     * @param limit         最多返回条数（建议 8–12）
     * @return 按下单日期倒序的价格趋势 DTO 列表
     */
    java.util.List<com.cretas.aims.dto.inventory.SalesPriceTrendDTO> getProductPriceTrend(
            String factoryId, String productTypeId, int limit);

    SalesOrder updateSalesOrder(String factoryId, String orderId, UpdateSalesOrderRequest request);

    /**
     * Idempotently fills a missing source warehouse on one historical order item.
     * Existing non-matching values are never overwritten and the parent order is not updated.
     */
    SalesOrderItem repairMissingSourceWarehouse(
            String factoryId, String orderId, Long itemId, String sourceWarehouseCode);

    /**
     * 取消销售订单。
     *
     * @param factoryId 工厂 ID (租户隔离)
     * @param orderId   订单 ID
     * @param reason    取消原因 (E-FP-2 fool-proof Rule 3, 可为 null)。非空时追加到 remark
     *                  ("[取消原因: X]"), 便于事后追溯。
     */
    SalesOrder cancelOrder(String factoryId, String orderId, String reason);

    /**
     * 带操作人的取消。财务已批准的订单只有在本厂开了 sales.order.cancel_after_approval、操作人有
     * 「取消已批准销售单」权限、写了原因时才能取消, 并连带取消自动生成的生产计划与未开工排程。
     * 默认实现 = 不带操作人 (批准后的订单会被拒), 给测试替身用。
     */
    default SalesOrder cancelOrder(String factoryId, String orderId, String reason, Long operatorUserId) {
        return cancelOrder(factoryId, orderId, reason);
    }

    /** 本厂开了「财务批准后可取消」且当前用户有权限 ⇒ true (网页据此决定已批准订单上显不显示取消)。默认 false。 */
    default boolean mayCancelApprovedOrders(String factoryId, Long userId) {
        return false;
    }

    /** 最近一次 {@link #cancelOrder} 在当前线程上的连带取消说明 (没有连带 = null)。给控制器拼回执用。 */
    default String lastCancelSummary() {
        return null;
    }

    /**
     * 短交结案 (2026-09-04 owner 拍板): PARTIAL_DELIVERED 订单剩余数量确认不再发货，
     * 显式关闭为终态 {@code SalesOrderStatus.SHORT_CLOSED}。
     *
     * <p>拒绝条件: 订单不是 PARTIAL_DELIVERED (已 SHORT_CLOSED 时幂等直接返回)；
     * 订单仍有未终结的子发运单 (DRAFT/PENDING_WAREHOUSE_CONFIRM/PICKED，还可能继续
     * 发货)；订单已无缺口 (全部实发，等价于会自动流转 COMPLETED，不该走这条路)；
     * 未选择结案原因；原因为 OTHER 且未填补充说明。
     *
     * <p>关闭只终止订单剩余数量的后续发货，不回滚已经确认发出的库存/AR —— 已发货部分
     * 的应收金额本就按实发数量计算 (见 InvoiceServiceImpl#computeLineAmountForInvoice)，
     * 关闭后仍可为已发货部分正常开票 (SHORT_CLOSED 保留在 SO_INVOICEABLE 白名单内)。
     *
     * @param factoryId 工厂 ID (租户隔离)
     * @param orderId   订单 ID
     * @param request   结案原因 + 补充说明
     * @param userId    操作人
     */
    SalesOrder closeShortShipment(
            String factoryId, String orderId,
            com.cretas.aims.dto.inventory.CloseShortShipmentRequest request, Long userId);

    /**
     * 复制销售订单 — 基于现有订单创建新草稿 (#860 follow-up).
     *
     * <p>复制内容: 客户/订单日期(=今天)/要求交货日期/收货地址/折扣/备注/业务员/运费/extraFees/quoteId/
     * defaultTaxRate/defaultInvoiceType/items (产品/数量/单位/单价/折扣率/税率/规格/箱数/备注/sourceWarehouseCode).
     *
     * <p>不复制 (重置或重新生成): id / orderNumber (重新生成) / status (DRAFT) / createdBy (current user)
     * / confirmedAt / financeReview* / estimatedCost / estimatedProfit / actualShippedAmount
     * / deliveredQuantity / lockedQty / reservedQty / invoiceStatus / invoicedAmount / settlementFlag
     * / paidAmount / transportPlanStatus / deliveryReminderDate / contractFile* / vflag / markerColor.
     *
     * @throws com.cretas.aims.exception.ResourceNotFoundException 源订单不存在
     * @throws com.cretas.aims.exception.BusinessException 403 跨工厂访问
     */
    SalesOrder copySalesOrder(String factoryId, String sourceOrderId, Long userId);

    /**
     * 撤销销售订单 (软删除, DRAFT 或 FINANCE_REJECTED 状态).
     *
     * <p>触发 @SQLDelete 设 deleted_at — 订单在所有 @Where 查询中消失。
     * factoryId 隔离通过 getSalesOrderById(403) 保证。
     * 权限: sales:read_write (与 createSalesOrder 一致, MVP 无 creator-only 限制)。
     *
     * @throws com.cretas.aims.exception.ResourceNotFoundException 订单不存在
     * @throws com.cretas.aims.exception.BusinessException 403 跨工厂 / 409 不可撤销状态
     */
    void deleteDraftOrRejected(String factoryId, String orderId, Long userId);

    /** Draft-only contract used by the confirmed AI action. */
    void deleteDraft(String factoryId, String orderId, Long userId);

    // ==================== 发货/出库 ====================

    SalesDeliveryRecord createDeliveryRecord(String factoryId, CreateDeliveryRequest request, Long userId);

    SalesDeliveryRecord createDeliveryShipment(String factoryId, String parentDeliveryId,
                                                 CreateDeliveryShipmentRequest request, Long userId);

    List<SalesDeliveryRecord> getDeliveryShipments(String factoryId, String parentDeliveryId);

    SalesDeliveryRecord cancelDeliveryShipment(String factoryId, String parentDeliveryId,
                                                String shipmentId, Long userId);

    SalesDeliveryRecord shipDelivery(String factoryId, String deliveryId, Long userId);

    SalesDeliveryRecord confirmDelivered(String factoryId, String deliveryId);

    SalesDeliveryRecord getDeliveryRecordById(String factoryId, String deliveryId);

    PageResponse<SalesDeliveryRecord> getDeliveryRecords(String factoryId, int page, int size);

    List<SalesDeliveryRecord> getDeliveryRecordsByOrder(String factoryId, String salesOrderId);

    /**
     * Issue #740: list deliveries awaiting warehouse confirmation (DRAFT / PENDING_WAREHOUSE_CONFIRM /
     * PICKED). Warehouse staff view this to pick up sales-created drafts.
     */
    PageResponse<SalesDeliveryRecord> getPendingWarehouseDeliveries(String factoryId, int page, int size);

    /** Read-only warehouse history, always filtered by factory and terminal status. */
    PageResponse<SalesDeliveryRecord> getWarehouseDeliveryHistory(String factoryId, int page, int size);

    /**
     * Issue #740 warehouse-side confirm endpoint. Takes 实际发货数量 (actual quantities may differ
     * from sales-planned), updates items, then 扣库存 + 转 SHIPPED + auto AR. Mirrors
     * {@link #shipDelivery} but allows actual-quantity override.
     *
     * @param actualQuantities map of deliveryItemId (String) → actual qty (BigDecimal). Items
     *                        not in map keep the original deliveredQuantity.
     */
    SalesDeliveryRecord warehouseConfirmDelivery(String factoryId, String deliveryId,
                                                  java.util.Map<String, java.math.BigDecimal> actualQuantities,
                                                  Long userId);

    /** P0-NEW-1 上传签收凭证 (照片+签收人+备注) */
    SalesDeliveryRecord uploadDeliverySignature(String factoryId, String deliveryId,
                                                 List<String> photoUrls, String signedByName, String remark);

    // ==================== 成品库存 ====================

    PageResponse<FinishedGoodsBatch> getFinishedGoodsBatches(String factoryId, int page, int size);

    /**
     * Issue #786 follow-up to #761: single-item lookup for finished-goods detail page.
     * Previous detail.vue used FE list-filter fallback (TODO comment) — cross-page
     * miss, performance hit. This method enables direct fetch-by-ID.
     *
     * @throws com.cretas.aims.exception.ResourceNotFoundException 找不到该批次
     * @throws com.cretas.aims.exception.BusinessException 403 跨工厂访问
     */
    FinishedGoodsBatch getFinishedGoodsBatchById(String factoryId, String batchId);

    List<FinishedGoodsAdjustmentLog> getFinishedGoodsAdjustmentHistory(String factoryId, String batchId);

    List<FinishedGoodsBatch> getAvailableBatches(String factoryId, String productTypeId);

    /**
     * T4-D5 #572 Phase B-1: 按 sourceWarehouseCode 过滤的可用成品批次查询.
     *
     * <p>{@code sourceWarehouseCode} 为 null/空时回落到 WH-LOG (保持 D5 默认行为, 与 Phase A 一致).
     */
    List<FinishedGoodsBatch> getAvailableBatches(String factoryId, String productTypeId, String sourceWarehouseCode);

    FinishedGoodsBatch createFinishedGoodsBatch(String factoryId, FinishedGoodsBatch batch, Long userId);

    /**
     * T126 Phase 1 (F8) — 期初入库专用路径，发布 FinishedGoodsCreatedEvent 时设
     * {@code sourceType="OPENING"}，供监听者过滤批量期初条目。
     */
    FinishedGoodsBatch createOpeningFinishedGoodsBatch(String factoryId, FinishedGoodsBatch batch, Long userId);

    // ==================== T126 Phase 1: 成品库存 Web 闭环 ====================

    /**
     * PUT /finished-goods/{id} — 编辑元数据（备注/库位/过期日/成本单价）.
     * <p>⛔ producedQuantity 和 unit 不可通过此方法修改。
     *
     * @throws com.cretas.aims.exception.BusinessException 403 跨工厂, 409 乐观锁冲突
     */
    FinishedGoodsBatch editFinishedGoodsBatch(String factoryId, String batchId,
            com.cretas.aims.dto.inventory.EditFinishedGoodsRequest request, Long operatorId);

    /**
     * POST /finished-goods/{id}/adjust — 调整数量.
     * <p>可用量不得为负，否则抛 422。成功写 finished_goods_adjustment_log。
     *
     * @throws com.cretas.aims.exception.BusinessException 422 调整后可用量为负, 409 乐观锁冲突
     */
    FinishedGoodsBatch adjustFinishedGoodsQuantity(String factoryId, String batchId,
            com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest request, Long operatorId);

    /**
     * POST /finished-goods/{id}/void — 软删除（设 deleted_at）.
     * <p>有出库、预留、抽样消耗或有效小结引用时返回 409。
     */
    void voidFinishedGoodsBatch(String factoryId, String batchId, Long operatorId);

    // ==================== 公式计算 ====================

    Map<String, Object> computeOrderFormulas(String factoryId, String orderId);

    // ==================== 统计 ====================

    Map<String, Object> getSalesStatistics(String factoryId);
}
