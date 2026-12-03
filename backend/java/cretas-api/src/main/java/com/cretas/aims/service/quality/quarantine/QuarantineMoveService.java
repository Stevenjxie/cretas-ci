package com.cretas.aims.service.quality.quarantine;

import com.cretas.aims.entity.enums.TransferItemType;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.TransferType;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.inventory.WarehouseTransferMovement;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.InternalTransferRepository;
import com.cretas.aims.repository.inventory.WarehouseTransferMovementRepository;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy.QuarantineMoveMode;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.FinishedGoodsPackagingSnapshot;
import com.cretas.aims.service.inventory.FinishedGoodsReservationLock;
import com.cretas.aims.service.lineage.LineageEdgeRecorder;
import com.cretas.aims.service.quality.FactoryRecallService;
import com.cretas.aims.service.quality.release.QcReleaseService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * QC-F4-QUARANTINE-WH-1202: 把扣着的成品挪进本厂隔离仓。
 *
 * <h2>三种做法 (工厂开关 {@code quality.hold.quarantine_move_mode}, 读取处只有 {@link FactoryDisciplinePolicy})</h2>
 * <ul>
 *   <li>{@link QuarantineMoveMode#BLOCK} (默认 = 原行为): 扣着的货不移库; 专门通道 409, 普通调拨照旧 409。</li>
 *   <li>{@link QuarantineMoveMode#INHERIT_AND_ALLOW}: 普通同厂调拨指定这批、目标是隔离仓时放行 (也能走专门通道);
 *       新批继承计划、血缘 (同事务写 FINISHED_TRANSFER 边) 和原状态, 读回仍是扣着的。</li>
 *   <li>{@link QuarantineMoveMode#QUARANTINE_CHANNEL}: 只能走专门通道「移入隔离仓」; 新批继承计划和血缘,
 *       状态写成不合格 (DEFECTIVE, 既有枚举)。普通调拨仍 409。</li>
 * </ul>
 * 三种做法下, 目标不是本厂指定的隔离仓一律 409。
 *
 * <h2>没指定隔离仓</h2>
 * 一律不移库, 409 「未设置隔离仓，未移库」(中英意三语); 扣着的货只按状态挡发货和调拨。⛔ 不替工厂挑仓。
 *
 * <h2>记成一张同厂调拨</h2>
 * 每次移库建一张 {@code WAREHOUSE_TO_WAREHOUSE} 调拨单 (CONFIRMED) + 一行明细, 写一对等量的
 * DISPATCH / RECEIPT 移库流水; 源批 producedQuantity 减、隔离仓新批 producedQuantity 加,
 * 本厂成品总量守恒 (与同厂调拨同一口径)。准入锁在先、行锁在后。
 *
 * <h2>召回 / 退货处置中的批次不移 (F4-RECALL-LINK-1202, 保守方案)</h2>
 * 源批有在办 (未结案) 的召回关联 ({@link FactoryRecallService#hasActiveRecall}, 与召回放行拦截同一份判定),
 * 或是处置未结的退货回库批 ({@link FactoryRecallService#returnDispositionPending}) 时, 两种允许移库的做法、
 * 两个入口 (专门通道 / 普通调拨确认) 一律 409 {@link #CODE_IN_RECALL_OR_RETURN}: 不移库、不写流水。
 * 召回和退货的处置与结案按关联的那一批核数, 新批没有这些关联, 挪走了就对不上。召回结案、退货处置完后照常可移。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuarantineMoveService {

    public static final String CODE_NOT_DESIGNATED = "QUARANTINE_WAREHOUSE_NOT_SET";
    public static final String CODE_MODE_BLOCKED = "QUARANTINE_MOVE_BLOCKED_BY_MODE";
    public static final String CODE_NOT_QUARANTINE_TARGET = "QUARANTINE_TARGET_NOT_QUARANTINE";
    public static final String CODE_NOT_HELD = "QUARANTINE_BATCH_NOT_HELD";
    public static final String CODE_INSUFFICIENT = "QUARANTINE_INSUFFICIENT_QUANTITY";
    public static final String CODE_ALREADY_IN_QUARANTINE = "QUARANTINE_ALREADY_IN_QUARANTINE";
    public static final String CODE_INHERIT_PARTIAL = "QUARANTINE_INHERIT_PARTIAL_LINE";
    public static final String CODE_BATCH_NOT_FOUND = "QUARANTINE_BATCH_NOT_FOUND";
    public static final String CODE_IN_RECALL_OR_RETURN = "QUARANTINE_IN_RECALL_OR_RETURN";

    private final FinishedGoodsBatchRepository finishedGoods;
    private final InternalTransferRepository transfers;
    private final InternalTransferItemRepository transferItems;
    private final WarehouseTransferMovementRepository movements;
    private final FinishedGoodsReservationLock reservationLock;
    private final QcReleaseService qcReleaseService;
    private final FactoryDisciplinePolicy policy;
    private final WarehouseResolver warehouseResolver;
    private final LineageEdgeRecorder lineageEdgeRecorder;

    /** B291: 成品入库流水 (每次新建成品批次 / 追加实收在同一事务里写一行)。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService finishedGoodsInboundLedger;
    private final ApplicationEventPublisher eventPublisher;
    private final FactoryRecallService factoryRecallService;

    /** 一次移入隔离仓的结果。 */
    public record MoveResult(String transferId, String transferNumber, String sourceBatchId, String targetBatchId,
                             String targetWarehouseId, BigDecimal quantity, String targetStatus, String mode) {
    }

    /**
     * 专门通道「移入隔离仓」。
     *
     * @param targetWarehouseId 可空 = 移到本厂指定的隔离仓; 给了就必须就是那个仓, 否则 409
     */
    @Transactional
    public MoveResult moveHeldFinishedGoods(String factoryId, String batchId, BigDecimal quantity,
                                            String targetWarehouseId, Long userId) {
        if (quantity == null || quantity.signum() <= 0) {
            throw new BusinessException(400, "移入隔离仓的数量必须大于 0")
                    .withCode("QUARANTINE_QUANTITY_INVALID")
                    .withHint("请填写要移入隔离仓的数量")
                    .withHintTarget("quantity");
        }
        reservationLock.beforeMultiBatchWrite(factoryId);
        // F4-RECALL-LINK-1202 (审查 F-4): 隔离仓指定和移库方式在准入锁之后读, 缩短判定与使用之间的时间窗。
        //   只是缩短、没有消除: 写入隔离仓指定 / 移库方式的一方不拿这把准入锁 (模式读取还可能走阈值缓存)。
        // 没指定隔离仓 / 开关不让 / 目标不对, 一笔都不动 (此前没有任何写入, 抛出即整体回滚)。
        String quarantine = designatedOrRefuse(factoryId);
        QuarantineMoveMode mode = policy.quarantineMoveMode(factoryId);
        if (mode == QuarantineMoveMode.BLOCK) {
            throw new BusinessException(409, ErrorMessages.text("quarantine.modeBlocked"))
                    .withCode(CODE_MODE_BLOCKED)
                    .withHint(ErrorMessages.text("quarantine.modeBlockedHint"));
        }
        if (targetWarehouseId != null && !targetWarehouseId.isBlank()
                && !quarantine.equals(targetWarehouseId.trim())) {
            throw notQuarantineTarget(quarantine);
        }
        FinishedGoodsBatch source = finishedGoods.findByIdAndFactoryIdForUpdate(batchId, factoryId)
                .orElseThrow(() -> new BusinessException(404, "成品批次不存在")
                        .withCode(CODE_BATCH_NOT_FOUND)
                        .withHint("请刷新后重新选择批次"));
        assertMovable(factoryId, source, quarantine, quantity);

        InternalTransfer transfer = new InternalTransfer();
        transfer.setTransferNumber(transferNumber());
        transfer.setTransferType(TransferType.WAREHOUSE_TO_WAREHOUSE);
        transfer.setSourceFactoryId(factoryId);
        transfer.setTargetFactoryId(factoryId);
        transfer.setSourceWarehouseId(source.getWarehouseId());
        transfer.setTargetWarehouseId(quarantine);
        transfer.setTransferDate(LocalDate.now());
        transfer.setStatus(TransferStatus.CONFIRMED);
        transfer.setRequestedBy(userId);
        LocalDateTime now = LocalDateTime.now();
        transfer.setRequestedAt(now);
        transfer.setApprovedBy(userId);
        transfer.setApprovedAt(now);
        transfer.setShippedAt(now);
        transfer.setReceivedAt(now);
        transfer.setConfirmedAt(now);
        transfer.setProductionPlanId(source.getProductionPlanId());
        transfer.setRemark(transferRemark(mode));
        transfer = transfers.saveAndFlush(transfer);

        InternalTransferItem item = new InternalTransferItem();
        item.setTransferId(transfer.getId());
        item.setItemType(TransferItemType.FINISHED_GOODS);
        item.setProductTypeId(source.getProductTypeId());
        item.setItemName(source.getProductName());
        item.setQuantity(quantity);
        item.setUnit(source.getUnit());
        item.setUnitPrice(source.getUnitPrice());
        item.setSourceBatchId(source.getId());
        item = transferItems.saveAndFlush(item);

        String targetBatchId = moveLocked(factoryId, transfer, item, source, quantity, quarantine, mode, userId);
        transferItems.saveAndFlush(item);
        publishConfirmed(transfer);
        FinishedGoodsBatch target = finishedGoods.findById(targetBatchId).orElseThrow();
        log.info("扣留成品移入隔离仓: factoryId={} transfer={} {} -> {} qty={} mode={}",
                factoryId, transfer.getTransferNumber(), source.getId(), targetBatchId, quantity, mode);
        return new MoveResult(transfer.getId(), transfer.getTransferNumber(), source.getId(), targetBatchId,
                quarantine, quantity, target.getStatus(), mode.name());
    }

    /**
     * 普通同厂调拨的确认里调用 (调用方已拿准入锁): 只在 INHERIT_AND_ALLOW、目标就是本厂隔离仓、
     * 这一行指定了一个扣着的成品批时接手这一行并返回 {@code true}; 其它情况返回 {@code false} 交回普通流程
     * (扣着的批次在普通流程里照旧 409)。
     */
    public boolean inheritIntoQuarantine(InternalTransfer transfer, InternalTransferItem item, Long userId) {
        if (item.getItemType() != TransferItemType.FINISHED_GOODS || item.getSourceBatchId() == null
                || !Objects.equals(transfer.getSourceFactoryId(), transfer.getTargetFactoryId())) {
            return false;
        }
        String factoryId = transfer.getSourceFactoryId();
        if (policy.quarantineMoveMode(factoryId) != QuarantineMoveMode.INHERIT_AND_ALLOW) {
            return false;
        }
        Optional<String> quarantine = warehouseResolver.resolveQuarantineWarehouseId(factoryId);
        if (quarantine.isEmpty() || !quarantine.get().equals(transfer.getTargetWarehouseId())) {
            return false;
        }
        FinishedGoodsBatch source = finishedGoods.findByIdAndFactoryIdForUpdate(item.getSourceBatchId(), factoryId)
                .orElse(null);
        if (source == null || (transfer.getSourceWarehouseId() != null
                && !transfer.getSourceWarehouseId().equals(source.getWarehouseId()))
                || !Objects.equals(source.getProductTypeId(), item.getProductTypeId())
                || holdOf(factoryId, source) == null) {
            return false;
        }
        assertNotInRecallOrReturn(factoryId, source);
        if (item.getQuantity() == null || item.getQuantity().compareTo(source.getAvailableQuantity()) > 0) {
            throw new BusinessException(409, ErrorMessages.text("quarantine.inheritPartial"))
                    .withCode(CODE_INHERIT_PARTIAL)
                    .withHint(ErrorMessages.text("quarantine.inheritPartialHint"));
        }
        moveLocked(factoryId, transfer, item, source, item.getQuantity(), quarantine.get(),
                QuarantineMoveMode.INHERIT_AND_ALLOW, userId);
        return true;
    }

    /** 本厂当前指定的隔离仓; 没指定 → 409「未设置隔离仓，未移库」。 */
    public String designatedOrRefuse(String factoryId) {
        return warehouseResolver.resolveQuarantineWarehouseId(factoryId)
                .orElseThrow(() -> new BusinessException(409, ErrorMessages.text("quarantine.notDesignated"))
                        .withCode(CODE_NOT_DESIGNATED)
                        .withHint(ErrorMessages.text("quarantine.notDesignatedHint")));
    }

    // ------------------------------------------------------------------ 核心

    private void assertMovable(String factoryId, FinishedGoodsBatch source, String quarantine, BigDecimal quantity) {
        if (quarantine.equals(source.getWarehouseId())) {
            throw new BusinessException(409, ErrorMessages.text("quarantine.alreadyInQuarantine",
                    "batch", source.getBatchNumber()))
                    .withCode(CODE_ALREADY_IN_QUARANTINE)
                    .withHint(ErrorMessages.text("quarantine.alreadyInQuarantineHint"));
        }
        if (holdOf(factoryId, source) == null) {
            throw new BusinessException(409, ErrorMessages.text("quarantine.notHeld", "batch", source.getBatchNumber()))
                    .withCode(CODE_NOT_HELD)
                    .withHint(ErrorMessages.text("quarantine.notHeldHint"));
        }
        assertNotInRecallOrReturn(factoryId, source);
        BigDecimal available = source.getAvailableQuantity();
        if (quantity.compareTo(available) > 0) {
            throw new BusinessException(409, ErrorMessages.text("quarantine.insufficient",
                    "batch", source.getBatchNumber(), "available", available.stripTrailingZeros().toPlainString(),
                    "requested", quantity.stripTrailingZeros().toPlainString()))
                    .withCode(CODE_INSUFFICIENT)
                    .withHint(ErrorMessages.text("quarantine.insufficientHint"));
        }
    }

    /**
     * F4-RECALL-LINK-1202 (审查 F-2, 保守方案「拒绝」): 在办召回关联 / 处置未结的退货回库批不移入隔离仓。
     * 召回的处置与结案、退货的处置都按关联的那一批核数; 新批不带这些关联, 挪走了就对不上。调用方须已锁行。
     */
    private void assertNotInRecallOrReturn(String factoryId, FinishedGoodsBatch source) {
        if (factoryRecallService.hasActiveRecall(factoryId, source)
                || factoryRecallService.returnDispositionPending(source)) {
            throw new BusinessException(409, ErrorMessages.text("quarantine.inRecallOrReturn",
                    "batch", source.getBatchNumber()))
                    .withCode(CODE_IN_RECALL_OR_RETURN)
                    .withHint(ErrorMessages.text("quarantine.inRecallOrReturnHint"));
        }
    }

    /** 这批成品此刻为什么扣着 (与发货 / 调拨调出同一份判据); 没扣着返回 null。调用方须已锁行。 */
    private BusinessException holdOf(String factoryId, FinishedGoodsBatch batch) {
        try {
            qcReleaseService.assertFinishedGoodsHoldsClear(factoryId, batch);
            return null;
        } catch (BusinessException hold) {
            if (!Integer.valueOf(409).equals(hold.getCode())) {
                throw hold;
            }
            return hold;
        }
    }

    /**
     * 两种入口共用的那一份移库: 源批减、隔离仓新批加、同事务血缘边、一对等量流水。调用方已拿准入锁并锁住源批。
     */
    private String moveLocked(String factoryId, InternalTransfer transfer, InternalTransferItem item,
                              FinishedGoodsBatch source, BigDecimal quantity, String quarantine,
                              QuarantineMoveMode mode, Long userId) {
        String preMoveStatus = source.getStatus();
        source.setProducedQuantity(source.getProducedQuantity().subtract(quantity));
        // 移空了也只把 AVAILABLE 记成 DEPLETED: 待检 / 不合格 / 召回冻结的状态留在源批上,
        // 隔离仓新批经血缘边向上追溯时仍读得到「为什么扣着」。
        if (source.isDepleted() && FinishedGoodsBatch.Status.AVAILABLE.equals(preMoveStatus)) {
            source.setStatus(FinishedGoodsBatch.Status.DEPLETED);
        }
        finishedGoods.saveAndFlush(source);

        FinishedGoodsBatch target = new FinishedGoodsBatch();
        target.setFactoryId(factoryId);
        target.setBatchNumber(quarantineBatchNumber(source.getBatchNumber()));
        target.setProductTypeId(source.getProductTypeId());
        target.setProductName(source.getProductName());
        target.setProducedQuantity(quantity);
        target.setShippedQuantity(BigDecimal.ZERO);
        target.setReservedQuantity(BigDecimal.ZERO);
        target.setUnit(source.getUnit());
        target.setUnitPrice(source.getUnitPrice());
        target.setUnitCost(source.getUnitCost());
        FinishedGoodsPackagingSnapshot.copyFrom(source, target);
        target.setProductionDate(source.getProductionDate());
        target.setExpireDate(source.getExpireDate());
        target.setProductionPlanId(source.getProductionPlanId());
        target.setOwnership(source.getOwnership());
        target.setOwnerCustomerId(source.getOwnerCustomerId());
        target.setSourceSalesOrderId(source.getSourceSalesOrderId());
        target.setSourceSalesOrderItemId(source.getSourceSalesOrderItemId());
        target.setStatus(mode == QuarantineMoveMode.QUARANTINE_CHANNEL
                ? FinishedGoodsBatch.Status.DEFECTIVE : preMoveStatus);
        target.setCreatedBy(userId);
        target.setWarehouseId(quarantine);
        target.setRemark("由 " + source.getBatchNumber() + " 移入隔离仓 (调拨单 " + transfer.getTransferNumber() + ")");
        target = finishedGoods.saveAndFlush(target);
        // B291: 移入隔离仓新批, 记移隔离转入, 不算生产入库; 源批次原来的生产入库流水不动。
        com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService.recordVia(finishedGoodsInboundLedger, target, quantity,
                com.cretas.aims.entity.inventory.FinishedGoodsInboundLedger.SourceType.QUARANTINE_IN, "TRANSFER", transfer.getTransferNumber(), userId);

        lineageEdgeRecorder.recordFinishedTransferStrict(factoryId, source.getId(), target.getId(), quantity,
                source.getUnit(), userId, "quarantineMove:" + item.getId());

        String operationId = "QUARANTINE-" + UUID.randomUUID();
        movements.save(movement(factoryId, transfer, item, WarehouseTransferMovement.Kind.DISPATCH, operationId,
                source.getId(), target.getId(), quantity, source.getUnit(), userId));
        movements.save(movement(factoryId, transfer, item, WarehouseTransferMovement.Kind.RECEIPT, operationId,
                source.getId(), target.getId(), quantity, source.getUnit(), userId));

        item.setReceivedQuantity(quantity);
        item.setTargetBatchId(target.getId());
        return target.getId();
    }

    private static WarehouseTransferMovement movement(String factoryId, InternalTransfer transfer,
                                                      InternalTransferItem item, WarehouseTransferMovement.Kind kind,
                                                      String operationId, String sourceBatchId, String targetBatchId,
                                                      BigDecimal quantity, String unit, Long userId) {
        WarehouseTransferMovement m = new WarehouseTransferMovement();
        m.setFactoryId(factoryId);
        m.setTransferId(transfer.getId());
        m.setTransferItemId(item.getId());
        m.setKind(kind);
        m.setOperationId(operationId.substring(0, Math.min(64, operationId.length())));
        m.setRequestKey((kind == WarehouseTransferMovement.Kind.DISPATCH ? "QD-" : "QR-") + operationId.substring(11));
        m.setSourceBatchId(sourceBatchId);
        m.setTargetBatchId(targetBatchId);
        m.setQuantity(quantity);
        m.setUnit(unit == null || unit.isBlank() ? "-" : unit);
        m.setActorId(userId);
        return m;
    }

    private void publishConfirmed(InternalTransfer transfer) {
        try {
            eventPublisher.publishEvent(new com.cretas.aims.event.TransferConfirmedEvent(
                    this, transfer.getSourceFactoryId(), transfer.getId()));
        } catch (Exception e) {
            // 与普通调拨确认同一口径: 凭证可由财务补生成, 不把已完成的移库翻掉
            log.warn("发布隔离仓移库确认事件失败: transferId={}, err={}", transfer.getId(), e.getMessage());
        }
    }

    private static BusinessException notQuarantineTarget(String quarantine) {
        return new BusinessException(409, ErrorMessages.text("quarantine.notQuarantineTarget"))
                .withCode(CODE_NOT_QUARANTINE_TARGET)
                .withHint(ErrorMessages.text("quarantine.notQuarantineTargetHint", "warehouse", quarantine));
    }

    /**
     * 专门通道建的调拨单备注 (同厂、CONFIRMED、QTN- 单号)。F4-RECALL-LINK-1202 F-3: QUARANTINE_CHANNEL 的这一条
     * 是「隔离不合格新批」的来源标记, {@link com.cretas.aims.service.quality.FinishedGoodsRecallGuard#staysDefectiveOnRestore}
     * 据此让补量恢复入口不把它洗回可售。改文案即改判据, 两处同源。
     */
    public static String transferRemark(QuarantineMoveMode mode) {
        return "扣留成品移入隔离仓 (" + mode.name() + ")";
    }

    private static String transferNumber() {
        return "QTN-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-"
                + UUID.randomUUID().toString().substring(0, 8);
    }

    /** 新批号 = 原批号 + -Q + 随机后缀 (成品表 (factory_id, batch_number) 唯一; 列宽 64)。 */
    private static String quarantineBatchNumber(String sourceNumber) {
        String suffix = "-Q" + UUID.randomUUID().toString().substring(0, 6);
        String base = sourceNumber == null ? "FG" : sourceNumber;
        return (base.length() + suffix.length() > 64 ? base.substring(0, 64 - suffix.length()) : base) + suffix;
    }
}
