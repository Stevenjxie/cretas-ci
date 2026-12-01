package com.cretas.aims.service.quality.sample;

import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.Candidate;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.Portion;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.quality.QcSampleConsumption;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockPortion;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockType;
import com.cretas.aims.entity.quality.SemiQcHoldLot;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.foodsafety.ProcessTimeLimitEventRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsAdjustmentLogRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.quality.QcReleaseRecordRepository;
import com.cretas.aims.repository.quality.QcSampleStockMovementRepository;
import com.cretas.aims.repository.quality.SemiQcHoldLotRepository;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.quality.release.MaterialQcRejectionGuard;
import com.cretas.aims.service.quality.release.QcReleaseService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import org.hibernate.query.NativeQuery;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 三本库存账上的抽样扣减 / 冲销。每个方法都要求调用方在事务里; 先锁批次行再按库里的值重读,
 * 余额判断和写入都在锁内 —— 与发货、投料、报损、盘点走的是同一把行锁。
 *
 * <ul>
 *   <li>原料 / 在制批次: 记进已用量 (与报损同法), 不写 material_batch_adjustments
 *       (那张表的负数会被进销存算成盘亏金额, 而抽样不进费用);</li>
 *   <li>半成品库: 记进 adjustmentQuantity (不动 produced / consumed —— 它们喂凭证、成本和出成率),
 *       取自待检的同时核销对应待检量和分笔;</li>
 *   <li>成品库: 记进 sampleConsumedQuantity, 原始产量和已发货都不动。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
class QcSampleStock {

    static final String CODE_INSUFFICIENT = "QC_SAMPLE_STOCK_INSUFFICIENT";
    static final String CODE_STOCK_NOT_FOUND = "QC_SAMPLE_STOCK_NOT_FOUND";
    static final String CODE_STOCK_STATUS = "QC_SAMPLE_STOCK_STATUS";
    static final String CODE_PORTION = "QC_SAMPLE_PORTION_REQUIRED";
    static final String CODE_RETURN_BLOCKED = "QC_SAMPLE_RETURN_BLOCKED";
    /** 半成品流水的来源类型; 冲销同类型、正数量。 */
    static final String SEMI_REF_PREFIX = "qc-sample:";

    private static final Set<MaterialBatchStatus> UNSAMPLABLE = Set.of(MaterialBatchStatus.USED_UP,
            MaterialBatchStatus.DEPLETED, MaterialBatchStatus.SCRAPPED, MaterialBatchStatus.EXPIRED,
            MaterialBatchStatus.DEFECTIVE);
    /** 不良品 / 召回隔离的数量要守恒到处置, 不再从里面取样。 */
    private static final Set<String> SAMPLABLE_GOODS = Set.of(FinishedGoodsBatch.Status.AVAILABLE,
            FinishedGoodsBatch.Status.PENDING_INSPECTION, FinishedGoodsBatch.Status.FROZEN);
    private static final Set<String> DISPOSAL_LOGS = Set.of("SCRAP", "RETURN_TO_CUSTOMER");

    @PersistenceContext
    private EntityManager entityManager;

    private final MaterialBatchRepository materialBatchRepository;
    private final MaterialConsumptionRepository consumptionRepository;
    private final SemiFinishedInventoryRepository semiRepository;
    private final SemiFinishedInventoryTransactionRepository semiTransactionRepository;
    private final SemiQcHoldLotRepository holdLotRepository;
    private final FinishedGoodsBatchRepository finishedGoodsRepository;
    private final FinishedGoodsAdjustmentLogRepository adjustmentLogRepository;
    private final QcSampleStockMovementRepository movementRepository;
    private final QcReleaseRecordRepository qcReleaseRepository;
    private final ProcessTimeLimitEventRepository timeLimitRepository;
    private final ProductionBatchRepository productionBatchRepository;
    private final QcReleaseService qcReleaseService;
    private final FinishedGoodsRecallGuard finishedGoodsRecallGuard;

    /** 一次扣减或冲销在账上的结果。 */
    record Posting(BigDecimal before, BigDecimal after, String materialTypeId, String stockActionHint,
                   boolean returnQuarantined) {
        Posting(BigDecimal before, BigDecimal after, String materialTypeId) {
            this(before, after, materialTypeId, null, false);
        }

        Posting(BigDecimal before, BigDecimal after, String materialTypeId, String stockActionHint) {
            this(before, after, materialTypeId, stockActionHint, false);
        }
    }

    /** 锁定的库存批次的身份。 */
    record Locked(String batchNumber, String productTypeId, String unit, int scale, Object row) {}

    /** 按 id + 工厂加行锁并重读。别厂的批次和不存在的一样 404。 */
    Locked lock(String factoryId, StockType type, String stockId) {
        return switch (type) {
            case MATERIAL_BATCH -> {
                MaterialBatch batch = lockFresh(MaterialBatch.class, "material_batches", stockId, factoryId);
                yield new Locked(batch.getBatchNumber(), batch.getProductTypeId(), batch.getQuantityUnit(), 6, batch);
            }
            case SEMI_FINISHED -> {
                SemiFinishedInventory row = semiRepository.findByIdAndFactoryIdForUpdate(longId(stockId), factoryId)
                        .orElseThrow(QcSampleStock::notFound);
                yield new Locked(row.getIntermediateBatchNo(), row.getProductTypeId(), row.getUnit(), 2, row);
            }
            case FINISHED_GOODS -> {
                FinishedGoodsBatch batch = lockFresh(FinishedGoodsBatch.class, "finished_goods_batches", stockId, factoryId);
                yield new Locked(batch.getBatchNumber(), batch.getProductTypeId(), batch.getUnit(), 4, batch);
            }
        };
    }

    QcSampleConsumption lockConsumption(String factoryId, Long id) {
        return lockFreshOrNull(QcSampleConsumption.class, "qc_sample_consumptions", id, factoryId);
    }

    /** 能不能取这么多 (锁内判)。 */
    void assertTakeable(String factoryId, Locked locked, QcSampleSources.Source source, StockPortion portion,
                        Long holdLotId, BigDecimal quantity) {
        if (locked.row() instanceof MaterialBatch batch) {
            assertStatus(!UNSAMPLABLE.contains(batch.getStatus()), locked);
            assertEnough(locked, freeOf(factoryId, batch), quantity);
        } else if (locked.row() instanceof FinishedGoodsBatch batch) {
            assertStatus(SAMPLABLE_GOODS.contains(batch.getStatus()), locked);
            assertEnough(locked, batch.getAvailableQuantity(), quantity);
        } else if (locked.row() instanceof SemiFinishedInventory row) {
            assertStatus(!SemiFinishedInventory.Status.RETURNED.equals(row.getStatus())
                    && !SemiFinishedInventory.InspectionStatus.REJECTED.equals(row.getInspectionStatus()), locked);
            Portion match = portions(factoryId, row, source).stream()
                    .filter(p -> p.stockPortion() == portion && java.util.Objects.equals(p.holdLotId(), holdLotId))
                    .findFirst()
                    .orElseThrow(() -> new BusinessException(409, "半成品批次 " + locked.batchNumber()
                            + " 同时可能有待检和已放行的货，请明确样品取自哪一部分")
                            .withCode(CODE_PORTION)
                            .withHint("请重新选择来源批次，并选定已放行部分或具体的待检那一笔")
                            .withHintTarget("stockPortion"));
            assertEnough(locked, match.available(), quantity);
        }
    }

    Posting deduct(QcSampleConsumption c, Locked locked, Long operatorId) {
        BigDecimal quantity = c.getStockQuantity();
        if (locked.row() instanceof MaterialBatch batch) {
            BigDecimal before = batch.getPhysicalQuantity();
            batch.setUsedQuantity(nz(batch.getUsedQuantity()).add(quantity));
            batch.setLastUsedAt(LocalDateTime.now());
            batch.assertConsumptionInvariant();
            if (batch.getPhysicalQuantity().signum() <= 0) {
                batch.setStatus(MaterialBatchStatus.whenExhausted(batch.getStatus(), MaterialBatchStatus.USED_UP));
            }
            materialBatchRepository.saveAndFlush(batch);
            return new Posting(before, before.subtract(quantity), batch.getMaterialTypeId());
        }
        if (locked.row() instanceof FinishedGoodsBatch batch) {
            BigDecimal before = batch.physicalBalance();
            batch.setSampleConsumedQuantity(nz(batch.getSampleConsumedQuantity()).add(quantity));
            if (batch.physicalBalance().signum() <= 0 && FinishedGoodsBatch.Status.AVAILABLE.equals(batch.getStatus())) {
                batch.setStatus(FinishedGoodsBatch.Status.DEPLETED);
            }
            finishedGoodsRepository.saveAndFlush(batch);
            return new Posting(before, batch.physicalBalance(), null);
        }
        SemiFinishedInventory row = (SemiFinishedInventory) locked.row();
        BigDecimal before = row.computeBalance();
        if (c.getStockPortion() != StockPortion.RELEASED) {
            if (c.getStockPortion() == StockPortion.PENDING_LOT) {
                SemiQcHoldLot lot = openLot(c);
                lot.setQuantityOpen(lot.getQuantityOpen().subtract(quantity));
                holdLotRepository.saveAndFlush(lot);
            }
            if (row.getInspectionPendingQuantity() != null) {
                row.setInspectionPendingQuantity(row.getInspectionPendingQuantity().subtract(quantity).max(BigDecimal.ZERO));
            }
        }
        postSemi(c, row, quantity.negate(), operatorId);
        return new Posting(before, row.computeBalance(), null);
    }

    Posting giveBack(QcSampleConsumption c, Long operatorId) {
        // 与质检保持相同的锁序。用登记快照锁来源计划，并核实来源批次仍在计划内。
        String planId = c.getProductionPlanId();
        boolean sourceInPlan = c.getStockType() == StockType.FINISHED_GOODS
                && planId != null && !planId.isBlank() && c.getProductionBatchId() != null
                && productionBatchRepository.lockAllIdsInPlan(c.getFactoryId(), planId)
                        .contains(c.getProductionBatchId());
        Locked locked = lock(c.getFactoryId(), c.getStockType(), c.getStockId());
        BigDecimal quantity = c.getStockQuantity();
        if (locked.row() instanceof MaterialBatch batch) {
            if (batch.getStatus() == MaterialBatchStatus.SCRAPPED) {
                throw returnBlocked(locked, "已报废处置");
            }
            if (nz(batch.getUsedQuantity()).compareTo(quantity) < 0) {
                throw returnBlocked(locked, "的已用量少于要冲销的数量");
            }
            BigDecimal before = batch.getPhysicalQuantity();
            boolean quarantine = false;
            if (batch.getStatus() == MaterialBatchStatus.USED_UP || batch.getStatus() == MaterialBatchStatus.DEPLETED) {
                // QC-B290 N3 (Steve 12-01 定 B): 未处理的 CCP 偏离 / 上游扣留 409; 召回或质检不合格恢复为不良品隔离
                quarantine = qcReleaseService.materialSampleReturnNeedsQuarantine(c.getFactoryId(), batch);
                batch.setStatus(quarantine ? MaterialBatchStatus.DEFECTIVE
                        : MaterialQcRejectionGuard.statusWhenRestored(qcReleaseRepository, timeLimitRepository, batch));
            }
            batch.setUsedQuantity(nz(batch.getUsedQuantity()).subtract(quantity));
            materialBatchRepository.saveAndFlush(batch);
            // N3-R2 B-1: 「这次退样记回了隔离」在这里一次判定, 记在冲销流水上; 报损审批只认这个标记, 不看之后的状态
            return new Posting(before, before.add(quantity), batch.getMaterialTypeId(), null, quarantine);
        }
        if (locked.row() instanceof FinishedGoodsBatch batch) {
            if (FinishedGoodsBatch.Status.REVERSED.equals(batch.getStatus())) {
                throw returnBlocked(locked, "已撤回作废");
            }
            BigDecimal before = batch.physicalBalance();
            boolean restoringStock = FinishedGoodsBatch.Status.DEPLETED.equals(batch.getStatus())
                    && before.add(quantity).signum() > 0;
            boolean recalled = !restoringStock && finishedGoodsRecallGuard.hasRecallRecord(batch);
            boolean isolated = FinishedGoodsBatch.Status.DEFECTIVE.equals(batch.getStatus());
            if (isolated && disposed(batch)) {
                throw returnBlocked(locked, "已隔离为不良品");
            }
            if (FinishedGoodsBatch.Status.DEPLETED.equals(batch.getStatus()) && disposed(batch)) {
                throw returnBlocked(locked, "已报损处置完");
            }
            // QC-B290 N3 (Steve 12-01 定 B): 未处理的 CCP 偏离 / 上游扣留 409 (数量不动);
            // 召回中或计划质检不合格, 退回量恢复为不良品隔离, 走「成品报损」出口。
            // N3-R2 F-5: 已是隔离 (例如上一笔退样记回的) 时同样分类, 隔离理由仍成立就并入隔离量, 否则照旧拒绝。
            boolean quarantine = (restoringStock || (isolated && !recalled))
                    && qcReleaseService.finishedGoodsSampleReturnNeedsQuarantine(c.getFactoryId(), batch);
            if (isolated && !recalled && !quarantine) {
                throw returnBlocked(locked, "已隔离为不良品");
            }
            batch.setSampleConsumedQuantity(nz(batch.getSampleConsumedQuantity()).subtract(quantity));
            String stockActionHint = null;
            if (recalled) {
                batch.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
            } else if (quarantine) {
                batch.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
                stockActionHint = "该批处于召回或质检不合格，退样已记为不合格隔离。请在「成品报损」选择批次 "
                        + batch.getBatchNumber() + "，提交处置审批。";
            } else if (restoringStock) {
                // 旧批次缺计划或计划已经漂移时，计划级隔离扫不到该成品，不能恢复可售。
                if (sourceInPlan && planId.equals(batch.getProductionPlanId())) {
                    batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
                } else {
                    batch.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
                    stockActionHint = "该批缺少可核对的生产计划，退样已隔离。请在「成品报损」选择批次 "
                            + batch.getBatchNumber() + "，提交处置审批。";
                }
            }
            finishedGoodsRepository.saveAndFlush(batch);
            return new Posting(before, batch.physicalBalance(), null, stockActionHint);
        }
        SemiFinishedInventory row = (SemiFinishedInventory) locked.row();
        if (SemiFinishedInventory.Status.RETURNED.equals(row.getStatus())) {
            throw returnBlocked(locked, "已退回");
        }
        BigDecimal before = row.computeBalance();
        // 取自待检的, 或扣减之后这一行判过不合格的: 退回一律回到待检, 不因为退样变成可领
        if (c.getStockPortion() != StockPortion.RELEASED || rejectedSince(c)) {
            boolean wholeRowPending = SemiFinishedInventory.InspectionStatus.PENDING.equals(row.getInspectionStatus())
                    && row.getInspectionPendingQuantity() == null;
            if (!wholeRowPending) {
                BigDecimal pending = SemiFinishedInventory.InspectionStatus.PENDING.equals(row.getInspectionStatus())
                        ? row.getInspectionPendingQuantity() : BigDecimal.ZERO;
                row.setInspectionStatus(SemiFinishedInventory.InspectionStatus.PENDING);
                row.setInspectionPendingQuantity(nz(pending).add(quantity));
            }
            if (c.getHoldLotId() != null) {
                SemiQcHoldLot lot = holdLotRepository.findById(c.getHoldLotId())
                        .filter(l -> c.getFactoryId().equals(l.getFactoryId()))
                        .orElseThrow(QcSampleStock::notFound);
                lot.setQuantityOpen(lot.getQuantityOpen().add(quantity));
                holdLotRepository.saveAndFlush(lot);
            }
        }
        postSemi(c, row, quantity, operatorId);
        return new Posting(before, row.computeBalance(), null);
    }

    /** 给人选的候选 (只读, 不加锁)。没有可取量的批次不列。 */
    List<Candidate> candidates(String factoryId, QcSampleSources.Source source, QcSampleSources.Related related,
                               QcSampleSources names) {
        List<Candidate> result = new ArrayList<>();
        for (String id : related.materialBatchIds()) {
            materialBatchRepository.findByIdAndFactoryId(id, factoryId)
                    .filter(b -> !UNSAMPLABLE.contains(b.getStatus()))
                    .ifPresent(b -> add(result, new Candidate(StockType.MATERIAL_BATCH, b.getId(), b.getBatchNumber(),
                            names.itemName(factoryId, b), MaterialQcRejectionGuard.isWipBatch(b) ? "WIP" : "RAW",
                            b.getStatus() == null ? null : b.getStatus().name(), freeOf(factoryId, b),
                            b.getQuantityUnit(), 6, List.of())));
        }
        for (Long id : related.semiIds()) {
            semiRepository.findById(id)
                    .filter(r -> factoryId.equals(r.getFactoryId()) && r.getDeletedAt() == null
                            && !SemiFinishedInventory.Status.RETURNED.equals(r.getStatus())
                            && !SemiFinishedInventory.InspectionStatus.REJECTED.equals(r.getInspectionStatus()))
                    .ifPresent(r -> {
                        List<Portion> portions = portions(factoryId, r, source);
                        BigDecimal total = portions.stream().map(Portion::available).reduce(BigDecimal.ZERO, BigDecimal::add);
                        add(result, new Candidate(StockType.SEMI_FINISHED, String.valueOf(r.getId()),
                                r.getIntermediateBatchNo(), names.productName(factoryId, r.getProductTypeId()), "SEMI",
                                r.getInspectionStatus() == null ? r.getStatus() : r.getInspectionStatus(), total,
                                r.getUnit(), 2, portions));
                    });
        }
        for (String id : related.finishedGoodsIds()) {
            finishedGoodsRepository.findById(id)
                    .filter(b -> factoryId.equals(b.getFactoryId()) && SAMPLABLE_GOODS.contains(b.getStatus()))
                    .ifPresent(b -> add(result, new Candidate(StockType.FINISHED_GOODS, b.getId(), b.getBatchNumber(),
                            b.getProductName() != null ? b.getProductName() : names.productName(factoryId, b.getProductTypeId()),
                            "FINISHED", b.getStatus(), b.getAvailableQuantity(), b.getUnit(), 4, List.of())));
        }
        return result;
    }

    // ------------------------------------------------------------------ 内部

    private static void add(List<Candidate> result, Candidate candidate) {
        if (candidate.available() != null && candidate.available().signum() > 0) {
            result.add(candidate);
        }
    }

    /** 半成品行能取的几部分: 已放行、每笔待检、没有分笔的待检。 */
    private List<Portion> portions(String factoryId, SemiFinishedInventory row, QcSampleSources.Source source) {
        List<Portion> result = new ArrayList<>();
        addPortion(result, StockPortion.RELEASED, null, row.drawableBalance());
        BigDecimal pending = row.pendingInspectionQuantity();
        if (pending == null || pending.signum() <= 0) {
            return result;
        }
        BigDecimal lotted = BigDecimal.ZERO;
        for (SemiQcHoldLot lot : holdLotRepository.findOpenBySemi(factoryId, row.getId())) {
            lotted = lotted.add(lot.getQuantityOpen());
            if (QcSampleSources.lotBelongsTo(lot, source)) {
                addPortion(result, StockPortion.PENDING_LOT, lot.getId(), lot.getQuantityOpen().min(pending));
            }
        }
        addPortion(result, StockPortion.PENDING_UNLOTTED, null, pending.subtract(lotted));
        return result;
    }

    private static void addPortion(List<Portion> result, StockPortion portion, Long lotId, BigDecimal available) {
        if (available.signum() > 0) {
            result.add(new Portion(portion, lotId, available));
        }
    }

    /** 原料 / 在制批次现在真能取的量: 账面可用 − 报工已领但没过账的消耗。 */
    private BigDecimal freeOf(String factoryId, MaterialBatch batch) {
        BigDecimal free = batch.getCurrentQuantity();
        for (Object[] row : consumptionRepository.sumUnsettledConsumptionGroupedByBatch(factoryId, List.of(batch.getId()))) {
            free = free.subtract(row[1] == null ? BigDecimal.ZERO : new BigDecimal(row[1].toString()));
        }
        if (MaterialQcRejectionGuard.isWipBatch(batch)) {
            // 在制批次的下道投料只写消耗记录、可能不进已用量 (口径同 SettlementSemiStockingService)
            BigDecimal drawn = BigDecimal.ZERO;
            for (MaterialConsumption row : consumptionRepository.findByFactoryIdAndBatchId(factoryId, batch.getId())) {
                if (row.getQuantity() != null && row.getQuantity().signum() > 0) {
                    drawn = drawn.add(row.getQuantity());
                }
            }
            BigDecimal sampled = movementRepository.netConsumed(factoryId, StockType.MATERIAL_BATCH, batch.getId());
            BigDecimal usedByProduction = nz(batch.getUsedQuantity()).subtract(sampled).max(drawn);
            free = free.min(nz(batch.getReceiptQuantity()).subtract(nz(batch.getReservedQuantity()))
                    .subtract(usedByProduction).subtract(sampled));
        }
        return free.max(BigDecimal.ZERO);
    }

    private SemiQcHoldLot openLot(QcSampleConsumption c) {
        return holdLotRepository.findOpenBySemi(c.getFactoryId(), longId(c.getStockId())).stream()
                .filter(l -> l.getId().equals(c.getHoldLotId())).findFirst()
                .orElseThrow(() -> new BusinessException(409, "这笔待检已经放行、判定或撤销，不能再从里面扣样品")
                        .withCode(CODE_PORTION)
                        .withHint("请取消这条登记，按现在的库存重新选择来源"));
    }

    private void postSemi(QcSampleConsumption c, SemiFinishedInventory row, BigDecimal delta, Long operatorId) {
        row.setAdjustmentQuantity(nz(row.getAdjustmentQuantity()).add(delta));
        BigDecimal after = row.refreshAvailableQuantity();
        row.setStatus(after.signum() > 0 ? SemiFinishedInventory.Status.AVAILABLE : SemiFinishedInventory.Status.DEPLETED);
        semiRepository.saveAndFlush(row);
        semiTransactionRepository.save(SemiFinishedInventoryTransaction.builder()
                .factoryId(c.getFactoryId())
                .semiFinishedId(row.getId())
                .txnType(SemiFinishedInventoryTransaction.TxnType.ADJUST)
                .sourceType(SemiFinishedInventoryTransaction.SourceType.QC_SAMPLE_CONSUMPTION)
                .sourceRef(SEMI_REF_PREFIX + c.getId())
                .quantity(delta)
                .unitCostAtTxn(row.getUnitCost())
                .balanceAfter(after)
                .balanceCostAfter(row.getUnitCost())
                .operatorId(operatorId)
                .build());
    }

    private boolean rejectedSince(QcSampleConsumption c) {
        return semiTransactionRepository.findBySemiFinishedIdOrderByCreatedAtDesc(longId(c.getStockId())).stream()
                .anyMatch(t -> SemiFinishedInventoryTransaction.SourceType.QC_REJECT.equals(t.getSourceType())
                        && (c.getConfirmedAt() == null || !t.getCreatedAt().isBefore(c.getConfirmedAt())));
    }

    private boolean disposed(FinishedGoodsBatch batch) {
        for (FinishedGoodsAdjustmentLog entry : adjustmentLogRepository.findByBatchIdOrderByCreatedAtDesc(batch.getId())) {
            if (DISPOSAL_LOGS.contains(entry.getReferenceType())) {
                return true;
            }
        }
        return false;
    }

    private <T> T lockFresh(Class<T> type, String table, Object id, String factoryId) {
        T row = lockFreshOrNull(type, table, id, factoryId);
        if (row == null) {
            throw notFound();
        }
        return row;
    }

    /** 先用只取 id 的 FOR UPDATE 加锁, 再按库里的值重读 (理由见 SemiFinishedInventoryLockingRepositoryImpl)。 */
    private <T> T lockFreshOrNull(Class<T> type, String table, Object id, String factoryId) {
        if (entityManager.createNativeQuery("SELECT id FROM " + table
                        + " WHERE id = :id AND factory_id = :factoryId AND deleted_at IS NULL FOR UPDATE")
                .unwrap(NativeQuery.class).addSynchronizedEntityClass(type)
                .setParameter("id", id).setParameter("factoryId", factoryId).getResultList().isEmpty()) {
            return null;
        }
        T row = entityManager.find(type, id);
        entityManager.refresh(row);
        return row;
    }

    private static void assertStatus(boolean ok, Locked locked) {
        if (!ok) {
            throw new BusinessException(409, "批次 " + locked.batchNumber() + " 当前状态不能取样")
                    .withCode(CODE_STOCK_STATUS)
                    .withHint("请刷新后改选有实物、未报废隔离的批次")
                    .withHintTarget("stockId");
        }
    }

    private static void assertEnough(Locked locked, BigDecimal available, BigDecimal quantity) {
        if (quantity.compareTo(available) > 0) {
            String free = plain(available) + displayed(locked);
            throw new BusinessException(409, "批次 " + locked.batchNumber() + " 现在最多可取 " + free
                    + "，本次要取 " + plain(quantity) + displayed(locked))
                    .withCode(CODE_INSUFFICIENT)
                    .withHint("请核对实取数量，或改选实际取样的批次（最多 " + free + "）")
                    .withHintTarget("quantity");
        }
    }

    private static String displayed(Locked locked) {
        return locked.unit() == null ? "" : com.cretas.aims.service.unit.UnitDisplayNames.display(locked.unit());
    }

    private static BusinessException returnBlocked(Locked locked, String why) {
        return new BusinessException(409, "批次 " + locked.batchNumber() + " " + why + "，样品退回不能直接冲销")
                .withCode(CODE_RETURN_BLOCKED)
                .withHint("请把退回的样品随该批一起按现有处置流程处理");
    }

    private static BusinessException notFound() {
        return new BusinessException(404, "来源批次不存在或不属于当前工厂")
                .withCode(CODE_STOCK_NOT_FOUND)
                .withHint("请刷新后重新选择来源批次")
                .withHintTarget("stockId");
    }

    private static Long longId(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw notFound();
        }
    }

    private static BigDecimal nz(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static String plain(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }
}
