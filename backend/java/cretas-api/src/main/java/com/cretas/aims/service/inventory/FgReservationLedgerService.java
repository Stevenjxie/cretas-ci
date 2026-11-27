package com.cretas.aims.service.inventory;

import com.cretas.aims.dto.inventory.SalesOrderReservationDTO;
import com.cretas.aims.entity.inventory.FgReservationLedger;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.inventory.FgReservationLedgerRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

/**
 * 成品预留台账服务 —— 维护
 * <pre>batch.reserved_quantity == Σ(该批次 ACTIVE 台账行 reserved_qty)</pre>
 * 这一核心不变式。
 *
 * <p>写路径分工 (关键):
 * <ul>
 *   <li><b>{@link #reserve}</b> —— 预留 (财审): batch.reserved += qty <em>并</em> 建 ACTIVE 台账行。
 *       两者由本方法一并完成, 是 reserved 的<b>唯一新增入口</b>。</li>
 *   <li><b>{@link #syncReleaseOnShipment}</b> —— 发货 Pass2 <em>镜像</em>: 只削减台账行,
 *       <b>不动 batch.reserved</b> (调用方 {@code applyShipment} 已经在同一事务里把 reserved 减了)。
 *       仅负责让台账跟上, 维持不变式。</li>
 *   <li><b>{@link #releaseAllForOrder}</b> —— 取消/整单完成<em>清扫</em>: 台账行 <em>与</em>
 *       batch.reserved 一起削减。这是修"孤儿"的关键 (取消不释放 / Pass1 从别批发货导致预留批永不释放)。</li>
 * </ul>
 *
 * @author Cretas Team
 * @since 2026-07-06
 */
@Service
@RequiredArgsConstructor
public class FgReservationLedgerService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.inventory.FinishedGoodsReservationLock finishedGoodsReservationLock;

    private static final Logger log = LoggerFactory.getLogger(FgReservationLedgerService.class);

    private final FgReservationLedgerRepository ledgerRepository;
    private final FinishedGoodsBatchRepository finishedGoodsBatchRepository;

    /**
     * 预留 (财审触发)。batch.reserved += qty <b>并</b> 建 ACTIVE 台账行 —— 二者原子一致。
     *
     * @param batch 已加载的成品批次实体 (调用方在同一事务内持有, 直接 mutate 保证与 @Version 一致)
     */
    @Transactional
    public void reserve(String factoryId, String salesOrderId, String salesOrderItemId,
                        FinishedGoodsBatch batch, BigDecimal qty) {
        if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
            return;
        }
        BigDecimal current = batch.getReservedQuantity() != null
                ? batch.getReservedQuantity() : BigDecimal.ZERO;
        batch.setReservedQuantity(current.add(qty));
        finishedGoodsBatchRepository.save(batch);

        FgReservationLedger row = new FgReservationLedger();
        row.setFactoryId(factoryId);
        row.setSalesOrderId(salesOrderId);
        row.setSalesOrderItemId(salesOrderItemId);
        row.setFinishedGoodsBatchId(batch.getId());
        row.setProductTypeId(batch.getProductTypeId());
        row.setReservedQty(qty);
        row.setStatus(FgReservationLedger.Status.ACTIVE);
        ledgerRepository.save(row);

        log.debug("预留台账入账: SO={}, batch={}, qty={}", salesOrderId, batch.getBatchNumber(), qty);
    }

    /**
     * 发货 Pass2 镜像 —— <b>只削台账, 不动 batch.reserved</b> (applyShipment 已减)。
     *
     * <p>削减顺序: 先削本 SO 在该批的 ACTIVE 行 (正确归属); 若本 SO 在该批不足 {@code qty}
     * (罕见: 多 SO 共批 / 归属漂移), 再削该批其它 ACTIVE 行 —— 保证 Σ台账 与已减的 reserved 对齐,
     * 维持不变式。返回实际削减量 (通常 == qty)。
     */
    @Transactional
    public BigDecimal syncReleaseOnShipment(String salesOrderId, String batchId, BigDecimal qty) {
        if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal remaining = qty;
        // Pass A: 本 SO 的行 (悲观锁串行)
        remaining = reduceRows(ledgerRepository.lockActiveBySalesOrderAndBatch(salesOrderId, batchId), remaining);
        // Pass B: 若还有剩 (本 SO 在该批不足), 削该批其它 ACTIVE 行, 兜底维持不变式
        if (remaining.compareTo(BigDecimal.ZERO) > 0) {
            remaining = reduceRows(ledgerRepository.lockActiveByBatch(batchId), remaining);
        }
        return qty.subtract(remaining);
    }

    /** 分配发货只冲减对应订单行的台账。调用方已持有批次写锁。 */
    @Transactional
    public void releaseAllocatedLine(String salesOrderId, String salesOrderItemId, FinishedGoodsBatch batch, BigDecimal qty) {
        var rows = ledgerRepository.lockActiveBySalesOrderAndBatch(salesOrderId, batch.getId()).stream()
                .filter(row -> batch.getFactoryId().equals(row.getFactoryId())
                        && salesOrderItemId.equals(row.getSalesOrderItemId())).toList();
        if (reduceRows(rows, qty).signum() > 0) {
            throw new BusinessException(409, ErrorMessages.text("inventory.allocatedReservationInsufficient"))
                    .withCode("FG_ALLOCATED_RESERVATION_INSUFFICIENT")
                    .withHint(ErrorMessages.text("inventory.allocatedReservationInsufficientHint"));
        }
    }

    @Transactional(readOnly = true)
    public BigDecimal activeReservedForLine(String salesOrderId, String salesOrderItemId, FinishedGoodsBatch batch) {
        BigDecimal reserved = batch.getReservedQuantity() == null ? BigDecimal.ZERO : batch.getReservedQuantity();
        return ledgerRepository.sumActiveReservedBySalesOrderItemAndBatch(
                        batch.getFactoryId(), salesOrderId, salesOrderItemId, batch.getId())
                .min(reserved).max(BigDecimal.ZERO);
    }

    /**
     * 整单清扫 (取消 / 完成) —— 释放某 SO 的<b>全部</b> ACTIVE 台账行, <b>并</b> 相应削减
     * 各自批次的 reserved。修孤儿的核心入口。
     *
     * @return 释放的总量 (跨批次求和)
     */
    @Transactional
    public BigDecimal releaseAllForOrder(String factoryId, String salesOrderId) {
        if (finishedGoodsReservationLock != null) {
            // Shipment and short-close already hold this lock.
            finishedGoodsReservationLock.beforeBackgroundMultiBatchWrite(factoryId);
        }
        return releaseLockedReservations(factoryId, salesOrderId);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void releaseAfterCancellation(String factoryId, String salesOrderId) {
        if (finishedGoodsReservationLock != null) {
            finishedGoodsReservationLock.beforeMultiBatchWrite(factoryId);
        }
        releaseLockedReservations(factoryId, salesOrderId);
    }

    private BigDecimal releaseLockedReservations(String factoryId, String salesOrderId) {
        // Shipment and approval use batch -> ledger as well. Lock all batch
        // rows first, including group-pool rows reserved by this order.
        var batches = finishedGoodsBatchRepository.lockStockReservedForOrder(factoryId, salesOrderId).stream()
                .collect(java.util.stream.Collectors.toMap(FinishedGoodsBatch::getId, batch -> batch));
        List<FgReservationLedger> rows = ledgerRepository.lockActiveBySalesOrderId(factoryId, salesOrderId);
        BigDecimal released = BigDecimal.ZERO;
        for (FgReservationLedger row : rows) {
            BigDecimal q = row.getReservedQty() != null ? row.getReservedQty() : BigDecimal.ZERO;
            if (q.compareTo(BigDecimal.ZERO) > 0) {
                decrementBatchReserved(batches.get(row.getFinishedGoodsBatchId()), row.getFinishedGoodsBatchId(), q);
                released = released.add(q);
            }
            row.setStatus(FgReservationLedger.Status.RELEASED);
            row.setReservedQty(BigDecimal.ZERO);
            ledgerRepository.save(row);
        }
        if (released.compareTo(BigDecimal.ZERO) > 0) {
            log.info("整单预留清扫: SO={}, 释放行数={}, 释放总量={}", salesOrderId, rows.size(), released);
        }
        return released;
    }

    @Transactional(readOnly = true)
    public BigDecimal getActiveReservedForOrderAndBatch(String salesOrderId, String batchId) {
        if (salesOrderId == null || batchId == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal quantity = ledgerRepository.sumActiveReservedBySalesOrderAndBatch(
                salesOrderId, batchId);
        return quantity != null ? quantity : BigDecimal.ZERO;
    }

    /**
     * 本单在该批可动用的预留：只认本单 ACTIVE 台账，封顶到批次预留量和实物余量。
     * 别的订单的预留不在内。
     */
    @Transactional(readOnly = true)
    public BigDecimal ownReservedIn(String salesOrderId, FinishedGoodsBatch batch) {
        BigDecimal reserved = batch.getReservedQuantity() != null ? batch.getReservedQuantity() : BigDecimal.ZERO;
        return getActiveReservedForOrderAndBatch(salesOrderId, batch.getId())
                .min(reserved).min(batch.physicalBalance()).max(BigDecimal.ZERO);
    }

    /**
     * 本单在该批能发的量：未预留 + 本单预留，先加再夹到 [0, 实存]。盘亏后未预留可能是负数（预留大于实存），
     * 先按实存封顶本单预留再相加会把盘亏的量扣两次。
     */
    @Transactional(readOnly = true)
    public BigDecimal shippableIn(String salesOrderId, FinishedGoodsBatch batch) {
        return batch.getAvailableQuantity()
                .add(getActiveReservedForOrderAndBatch(salesOrderId, batch.getId()))
                .min(batch.physicalBalance()).max(BigDecimal.ZERO);
    }

    /** 每个批次上各订单的 ACTIVE 预留：批次 id → 订单 id → 数量。 */
    @Transactional(readOnly = true)
    public java.util.Map<String, java.util.Map<String, BigDecimal>> activeReservedByBatchAndOrder(
            java.util.Collection<String> batchIds) {
        java.util.Map<String, java.util.Map<String, BigDecimal>> result = new java.util.HashMap<>();
        if (batchIds.isEmpty()) {
            return result;
        }
        for (Object[] row : ledgerRepository.sumActiveByBatchAndOrder(batchIds)) {
            result.computeIfAbsent((String) row[0], id -> new java.util.HashMap<>())
                    .put((String) row[1], (BigDecimal) row[2]);
        }
        return result;
    }

    /** 批次预留里没有任何台账行对应的部分（台账上线前的历史预留）。 */
    @Transactional(readOnly = true)
    public BigDecimal unledgeredReservedIn(FinishedGoodsBatch batch) {
        BigDecimal reserved = batch.getReservedQuantity() != null ? batch.getReservedQuantity() : BigDecimal.ZERO;
        BigDecimal ledgered = ledgerRepository.sumActiveReservedByBatch(batch.getId());
        return reserved.subtract(ledgered != null ? ledgered : BigDecimal.ZERO).max(BigDecimal.ZERO);
    }

    @Transactional(readOnly = true)
    public boolean hasActiveReservation(String salesOrderId, String batchId) {
        return getActiveReservedForOrderAndBatch(salesOrderId, batchId)
                .compareTo(BigDecimal.ZERO) > 0;
    }

    @Transactional(readOnly = true)
    public List<FgReservationLedger> findActiveRows(String factoryId, String salesOrderId) {
        return ledgerRepository.findBySalesOrderIdAndStatus(salesOrderId, FgReservationLedger.Status.ACTIVE)
                .stream()
                .filter(row -> factoryId.equals(row.getFactoryId()))
                .filter(row -> row.getReservedQty() != null && row.getReservedQty().signum() > 0)
                .toList();
    }

    /**
     * 返回一个工厂销售订单当前生效的精确预留批次；跨工厂或失去批次关联的行不会泄漏。
     */
    @Transactional(readOnly = true)
    public List<SalesOrderReservationDTO> listActiveReservations(String factoryId, String salesOrderId) {
        if (factoryId == null || salesOrderId == null) {
            return List.of();
        }
        return findActiveRows(factoryId, salesOrderId).stream()
                .map(row -> finishedGoodsBatchRepository.findById(row.getFinishedGoodsBatchId())
                        .filter(batch -> factoryId.equals(batch.getFactoryId()))
                        .map(batch -> SalesOrderReservationDTO.builder()
                                .reservationId(row.getId())
                                .salesOrderItemId(row.getSalesOrderItemId())
                                .finishedGoodsBatchId(batch.getId())
                                .batchNumber(batch.getBatchNumber())
                                .productTypeId(row.getProductTypeId())
                                .productName(batch.getProductName())
                                .reservedQuantity(row.getReservedQty())
                                .unit(batch.getUnit())
                                .status(row.getStatus())
                                .build())
                        .orElse(null))
                .filter(java.util.Objects::nonNull)
                .sorted(java.util.Comparator.comparing(
                        SalesOrderReservationDTO::getBatchNumber,
                        java.util.Comparator.nullsLast(String::compareTo)))
                .toList();
    }

    // ── helpers ──────────────────────────────────────────────────────────

    /** 从给定 ACTIVE 行列表中削减 remaining, 削尽的行置 RELEASED。返回未削完的余量。 */
    private BigDecimal reduceRows(List<FgReservationLedger> rows, BigDecimal remaining) {
        for (FgReservationLedger row : rows) {
            if (remaining.compareTo(BigDecimal.ZERO) <= 0) {
                break;
            }
            BigDecimal rowQty = row.getReservedQty() != null ? row.getReservedQty() : BigDecimal.ZERO;
            if (rowQty.compareTo(BigDecimal.ZERO) <= 0) {
                row.setStatus(FgReservationLedger.Status.RELEASED);
                ledgerRepository.save(row);
                continue;
            }
            BigDecimal take = rowQty.min(remaining);
            BigDecimal left = rowQty.subtract(take);
            row.setReservedQty(left);
            if (left.compareTo(BigDecimal.ZERO) <= 0) {
                row.setStatus(FgReservationLedger.Status.RELEASED);
            }
            ledgerRepository.save(row);
            remaining = remaining.subtract(take);
        }
        return remaining;
    }

    /** batch.reserved -= q (守 >= 0)。 */
    private void decrementBatchReserved(FinishedGoodsBatch batch, String batchId, BigDecimal q) {
        if (batch == null) {
            log.warn("预留清扫: 批次不存在, 跳过 reserved 削减: batchId={}", batchId);
            return;
        }
        BigDecimal current = batch.getReservedQuantity() != null
                ? batch.getReservedQuantity() : BigDecimal.ZERO;
        // 释放预留只会增大 available (不会 deplete), 故不改 status。
        batch.setReservedQuantity(current.subtract(q).max(BigDecimal.ZERO));
        finishedGoodsBatchRepository.save(batch);
    }
}
