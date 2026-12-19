package com.cretas.aims.service.quality.release;

import com.cretas.aims.i18n.InterfaceMessages;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.QualityStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.quality.QcReleaseRecord;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.quality.QcReleaseRecordRepository;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.quality.QualityDispositionInventoryService;
import com.cretas.aims.service.quality.QualityDispositionInventoryService.FlipDecision;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.cretas.aims.service.lineage.LineageEdgeRecorder.NODE_FINISHED_BATCH;
import static com.cretas.aims.service.lineage.LineageEdgeRecorder.NODE_MATERIAL_BATCH;
import static com.cretas.aims.service.lineage.LineageEdgeRecorder.NODE_PRODUCTION_BATCH;

/**
 * 质检放行 (缺口 11, owner 2026-10-25): 待检清单 + 放行 / 判不合格。
 *
 * <p>三种存货形态的「待检」状态见 {@link QcInspectionGuard}。放行动作:
 * <pre>
 *   半成品库行   inspectionStatus PENDING        → RELEASED / REJECTED
 *   在制批次     status INSPECTING                → AVAILABLE / DEFECTIVE
 *   成品批次     status PENDING_INSPECTION        → AVAILABLE / DEFECTIVE
 *   原料收货批次 status INSPECTING                → AVAILABLE / DEFECTIVE   (D-S411-04)
 * </pre>
 * 每次决定写一条 {@link QcReleaseRecord} (结论 + 放行人 + 放行时间)。
 *
 * <p>原料收货批次 (sourceDocType 不是 PRODUCTION_BATCH) 的状态翻转走
 * {@link QualityDispositionInventoryService#applyMaterialFlip} —— 与质检处置桥接同一份实现, 放行后发
 * {@code MaterialBatchReleasedEvent}, 缺料实例据此把「质检中」挪成「已放行」。判不合格 = DEFECTIVE
 * (与放行决策工具 / 在制批次判不合格同一状态)。
 *
 * <p>🔴 放行 (RELEASED) 之前问 {@link QcReleaseBlocker}: 该批次/计划有未处理的 CCP 偏离就拒绝
 * ({@code QC_RELEASE_BLOCKED_BY_CCP_DEVIATION}, 缺口 13)。判不合格 (REJECTED) 不受偏离影响 ——
 * 偏离本来就是判不合格的理由之一。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QcReleaseService {

    @Autowired
    private FinishedGoodsRecallGuard finishedGoodsRecallGuard;

    public static final String CODE_NOT_PENDING = "QC_RELEASE_NOT_PENDING";
    public static final String CODE_BLOCKED_BY_RECALL = "QC_RELEASE_BLOCKED_BY_RECALL";
    public static final String CODE_BLOCKED_BY_CCP = "QC_RELEASE_BLOCKED_BY_CCP_DEVIATION";
    public static final String CODE_INVALID = "QC_RELEASE_INVALID_REQUEST";
    private static final int CONCLUSION_MAX = 2000;

    private final SemiFinishedInventoryRepository semiRepo;
    private final MaterialBatchRepository materialBatchRepo;
    private final FinishedGoodsBatchRepository finishedGoodsRepo;
    private final ProductTypeRepository productTypeRepo;
    private final QcReleaseRecordRepository recordRepo;

    /** CCP 偏离挡放行 (缺口 13)。required=false: 未接 CCP 的环境 = 不挡。 */
    @Autowired(required = false)
    private QcReleaseBlocker releaseBlocker;

    /** 半成品判不合格时写 QC_REJECT 出库流水 (审查高 2: 不合格量按数量转出, 不洗白)。 */
    @Autowired(required = false)
    private com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository semiTxnRepo;

    /** 成品放行前查同计划是否有质检 FAILED 的生产批次 (审查中 5)。 */
    @Autowired(required = false)
    private com.cretas.aims.repository.ProductionBatchRepository productionBatchRepo;

    public static final String CODE_BLOCKED_BY_QC_FAILED = "QC_RELEASE_BLOCKED_BY_QC_FAILED";
    /** 这次要放的货出自报废批次 (Owner 2026-11-09: 报废批次只扣它自己的货)。 */
    public static final String CODE_BLOCKED_BY_SCRAPPED_BATCH = "QC_RELEASE_BLOCKED_BY_SCRAPPED_BATCH";
    /** 计划有报废批次而这批货分不清归属 (不猜)。 */
    public static final String CODE_OWNERSHIP_UNCLEAR = "QC_RELEASE_OWNERSHIP_UNCLEAR";
    /** 退样批次所在计划有批次在返工、还没复检结论 (N3-R2 F-4): 未处理, 409。 */
    public static final String CODE_SAMPLE_RETURN_PLAN_REWORK = "QC_SAMPLE_RETURN_PLAN_REWORK_PENDING";

    /** 成品归属判据要读血缘边; required=false 仅为手工构造的单测, 真要判归属时没注入会直接报错 (不当「分得清」)。 */
    @Autowired(required = false)
    private com.cretas.aims.repository.lineage.BatchLineageEdgeRepository batchLineageEdgeRepository;

    /** 测试 / 装配用。 */
    public void setBatchLineageEdgeRepository(com.cretas.aims.repository.lineage.BatchLineageEdgeRepository repo) {
        this.batchLineageEdgeRepository = repo;
    }

    /** 测试 / 装配用。 */
    public void setSemiTxnRepo(com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository repo) {
        this.semiTxnRepo = repo;
    }

    /** 测试 / 装配用。 */
    public void setProductionBatchRepo(com.cretas.aims.repository.ProductionBatchRepository repo) {
        this.productionBatchRepo = repo;
    }

    /** 待检分笔账: 放行 / 判不合格后这一行所有笔清零 (第二轮审查 H3)。 */
    @Autowired(required = false)
    private SemiQcHoldLots semiQcHoldLots;

    /** 测试 / 装配用。 */
    public void setSemiQcHoldLots(SemiQcHoldLots lots) {
        this.semiQcHoldLots = lots;
    }

    /** 原料收货批次的物料名 (D-S411-04)。非 final: 不改既有手工构造的测试; Spring 里必注入。 */
    @Autowired
    private RawMaterialTypeRepository rawMaterialTypeRepo;

    /** 原料放行后发 MaterialBatchReleasedEvent (缺料实例重算)。Spring 里必注入; 缺了原料放行直接报错, 不静默不发。 */
    @Autowired
    private ApplicationEventPublisher eventPublisher;

    /** 纪律排查 A3: 原料放行写放行台账。required=false 仅为单测; 未装配时原料放行拒绝 (fail-closed)。 */
    @Autowired(required = false)
    private com.cretas.aims.service.discipline.MaterialBatchReleaseGuard materialBatchReleaseGuard;

    /** 测试 / 装配用。 */
    public void setRawMaterialTypeRepo(RawMaterialTypeRepository repo) {
        this.rawMaterialTypeRepo = repo;
    }

    /** 测试 / 装配用。 */
    public void setEventPublisher(ApplicationEventPublisher publisher) {
        this.eventPublisher = publisher;
    }

    /** 一条待检。 */
    public record PendingItem(
            String targetType,
            String targetId,
            /** 给人看的形态: 半成品 / 在制半成品 / 成品 / 原料 */
            String formLabel,
            String batchNumber,
            String productTypeId,
            /** 产品名; 原料行是物料名 */
            String productName,
            BigDecimal quantity,
            String unit,
            /** 产出时间; 原料行是入库 (建批) 时间 */
            LocalDateTime producedAt,
            /** 挡放行的未处理 CCP 偏离条数 (0 = 可放行) */
            long openDeviationCount,
            /** 原料行的物料类型 id; 其它形态为 null */
            String materialTypeId) {
    }

    /** 放行请求。 */
    public record DecisionCommand(String targetType, String targetId, String decision, String conclusion) {
    }

    @Transactional(readOnly = true)
    public List<PendingItem> listPending(String factoryId) {
        // 审查低 11: 余额为 0 / 已耗尽的不进待办 (没有货可放, 列出来只会让质检员白点)。
        List<SemiFinishedInventory> semis = semiRepo.findByFactoryIdAndInspectionStatusForRelease(
                factoryId, SemiFinishedInventory.InspectionStatus.PENDING).stream()
                .filter(s -> SemiFinishedInventory.Status.AVAILABLE.equals(s.getStatus()))
                .filter(s -> pendingQuantityOf(s).signum() > 0)
                .toList();
        List<MaterialBatch> wips = materialBatchRepo.findWipBatchesByFactoryIdAndStatus(
                factoryId, MaterialBatchStatus.INSPECTING).stream()
                .filter(w -> w.getCurrentQuantity() != null && w.getCurrentQuantity().signum() > 0)
                .toList();
        List<FinishedGoodsBatch> fgs = finishedGoodsRepo.findByFactoryIdAndStatusForRelease(
                factoryId, FinishedGoodsBatch.Status.PENDING_INSPECTION).stream()
                .filter(f -> f.getAvailableQuantity() != null && f.getAvailableQuantity().signum() > 0)
                .toList();
        // D-S411-04: 原料收货批次「质检中」。按货架实物量 (含已预留的部分 —— 预留的货同样要先放行才能用) 判有没有货可放。
        List<MaterialBatch> raws = materialBatchRepo.findRawBatchesByFactoryIdAndStatus(
                factoryId, MaterialBatchStatus.INSPECTING).stream()
                .filter(QcReleaseService::isRawMaterialBatch)
                .filter(r -> r.getPhysicalQuantity().signum() > 0)
                .toList();
        Map<String, String> materialNames = rawMaterialNames(factoryId, raws);

        Set<String> productIds = new HashSet<>();
        semis.forEach(s -> productIds.add(s.getProductTypeId()));
        wips.forEach(w -> productIds.add(w.getProductTypeId()));
        fgs.forEach(f -> productIds.add(f.getProductTypeId()));
        productIds.remove(null);
        // 不用 Map.of(): 下面 names.get(产品 id) 的 id 可能为 null (副产 / 老在制批次), 不可变 Map get(null) 直接抛 NPE,
        // 整张待检清单打不开 (D-S411-04 写测试时撞到)
        Map<String, String> names = productIds.isEmpty() ? new java.util.HashMap<>()
                : productTypeRepo.findByFactoryIdAndIdIn(factoryId, productIds).stream()
                        .collect(Collectors.toMap(ProductType::getId, ProductType::getName, (a, b) -> a));

        List<PendingItem> out = new ArrayList<>();
        for (SemiFinishedInventory s : semis) {
            out.add(new PendingItem(QcReleaseRecord.TargetType.SEMI_FINISHED, String.valueOf(s.getId()), "半成品",
                    s.getIntermediateBatchNo(), s.getProductTypeId(), names.get(s.getProductTypeId()),
                    pendingQuantityOf(s), s.getUnit(), s.getUpdatedAt(),
                    openDeviations(factoryId, QcReleaseRecord.TargetType.SEMI_FINISHED, s, null, null), null));
        }
        for (MaterialBatch w : wips) {
            out.add(new PendingItem(QcReleaseRecord.TargetType.WIP_MATERIAL_BATCH, w.getId(), InterfaceMessages.text("qc.wip"),
                    w.getBatchNumber(), w.getProductTypeId(), names.get(w.getProductTypeId()),
                    w.getCurrentQuantity(), w.getQuantityUnit(), w.getCreatedAt(),
                    openDeviations(factoryId, QcReleaseRecord.TargetType.WIP_MATERIAL_BATCH, null, w, null), null));
        }
        for (FinishedGoodsBatch f : fgs) {
            out.add(new PendingItem(QcReleaseRecord.TargetType.FINISHED_GOODS, f.getId(), "成品",
                    f.getBatchNumber(), f.getProductTypeId(),
                    f.getProductName() != null ? f.getProductName() : names.get(f.getProductTypeId()),
                    f.getAvailableQuantity(), f.getUnit(), f.getCreatedAt(),
                    openDeviations(factoryId, QcReleaseRecord.TargetType.FINISHED_GOODS, null, null, f), null));
        }
        for (MaterialBatch r : raws) {
            // 原料收货不挂 CCP 偏离 (QcReleaseBlocker 只按生产批次 / 计划判), 偏离数恒 0
            out.add(new PendingItem(QcReleaseRecord.TargetType.RAW_MATERIAL_BATCH, r.getId(), "原料",
                    r.getBatchNumber(), null, materialNames.get(r.getMaterialTypeId()),
                    r.getPhysicalQuantity(), r.getQuantityUnit(), r.getCreatedAt(), 0L, r.getMaterialTypeId()));
        }
        out.sort(Comparator.comparing(PendingItem::producedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return out;
    }

    @Transactional
    public QcReleaseRecord decide(String factoryId, DecisionCommand cmd, Long userId, String userName) {
        validate(cmd, userId);
        String decision = cmd.decision().trim().toUpperCase();
        boolean release = QcReleaseRecord.Decision.RELEASED.equals(decision);
        String conclusion = cmd.conclusion().trim();

        QcReleaseRecord.QcReleaseRecordBuilder<?, ?> record = QcReleaseRecord.builder()
                .factoryId(factoryId)
                .targetType(cmd.targetType())
                .targetId(cmd.targetId())
                .decision(decision)
                .conclusion(conclusion)
                .releasedBy(userId)
                .releasedByName(userName)
                .releasedAt(LocalDateTime.now());

        switch (cmd.targetType()) {
            case QcReleaseRecord.TargetType.SEMI_FINISHED -> {
                Long id = parseLongId(cmd.targetId());
                SemiFinishedInventory s = semiRepo.findByIdAndFactoryIdForUpdate(id, factoryId)
                        .orElseThrow(() -> notFound("半成品库存行"));
                BigDecimal pending = pendingQuantityOf(s);
                if (!SemiFinishedInventory.InspectionStatus.PENDING.equals(s.getInspectionStatus())
                        || pending.signum() <= 0) {
                    throw notPending("半成品批次 " + s.getIntermediateBatchNo());
                }
                if (release) {
                    assertNoOpenDeviation(openDeviations(factoryId, cmd.targetType(), s, null, null),
                            s.getIntermediateBatchNo());
                    // 第二轮审查 M2: 与成品同一口径 —— 入过这一行的计划有批次质检 FAILED ⇒ 不能放行
                    SemiSources semiSources = semiProductionBatchIds(factoryId, s, pending);
                    Set<Long> sourceBatches = semiSources.batchIds();
                    String what = "半成品批次 " + s.getIntermediateBatchNo();
                    List<ScrappedRef> scrapped = assertPlansQcNotFailed(factoryId,
                            planIdsOf(factoryId, sourceBatches),
                            com.cretas.aims.service.foodsafety.ccp.CcpOpenDeviationLookup
                                    .planPrefixOfAnchor(s.getIntermediateBatchNo()), what);
                    if (!scrapped.isEmpty()) {
                        if (sourceBatches.isEmpty()) {
                            throw ownershipUnclear(what, "这一行待检认不出来自哪些生产批次");
                        }
                        // #1548 第二轮审查 2: 有一笔待检没记生产批次, 那一笔可能就是报废批的 —— 分不清就不放
                        if (semiSources.partlyUnknown()) {
                            throw ownershipUnclear(what, "这一行有待检数量没记来自哪个生产批次");
                        }
                        assertNotFromScrapped(scrapped, sourceBatches, what);
                    }
                } else {
                    // 审查高 2: 判不合格 = 把待检的那部分数量从可用余额里转出 (QC_REJECT 出库流水),
                    // 已放行的存量不动; 这一行回到「无待检」, 之后的新产出照常按需检进待检。
                    writeOffSemi(factoryId, s, pending, userId, "qc-reject:" + s.getId());
                }
                s.setInspectionStatus(null);
                s.setInspectionPendingQuantity(null);
                semiRepo.save(s);
                if (semiQcHoldLots != null) {
                    semiQcHoldLots.closeAll(factoryId, s.getId());   // 待检已处理完, 分笔账清零
                }
                record.batchNumber(s.getIntermediateBatchNo()).productTypeId(s.getProductTypeId())
                        .quantity(pending).unit(s.getUnit());
            }
            case QcReleaseRecord.TargetType.WIP_MATERIAL_BATCH -> {
                MaterialBatch w = materialBatchRepo.findByIdAndFactoryIdForUpdate(cmd.targetId(), factoryId)
                        .orElseThrow(() -> notFound("在制半成品批次"));
                if (!QcInspectionGuard.WIP_SOURCE_DOC_TYPE.equals(w.getSourceDocType())
                        || w.getStatus() != MaterialBatchStatus.INSPECTING) {
                    throw notPending("在制半成品批次 " + w.getBatchNumber());
                }
                if (release) {
                    assertNoOpenDeviation(openDeviations(factoryId, cmd.targetType(), null, w, null),
                            w.getBatchNumber());
                    // 第二轮审查 M2: 在制批次所在计划有批次质检 FAILED ⇒ 不能放行
                    assertWipPlanQcNotFailed(factoryId, w);
                }
                // #1590 遗留 M5: 被扣留 (冻结 / 偏离扣留) 的在制批次放行时还原扣留前状态
                w.setStatus(release ? MaterialBatchHoldService.releaseTarget(w, MaterialBatchStatus.AVAILABLE)
                        : MaterialBatchStatus.DEFECTIVE);
                materialBatchRepo.save(w);
                record.batchNumber(w.getBatchNumber()).productTypeId(w.getProductTypeId())
                        .quantity(w.getCurrentQuantity()).unit(w.getQuantityUnit());
            }
            case QcReleaseRecord.TargetType.FINISHED_GOODS -> {
                FinishedGoodsBatch f = finishedGoodsRepo.findByIdAndFactoryIdForUpdate(cmd.targetId(), factoryId)
                        .orElseThrow(() -> notFound("成品批次"));
                if (!FinishedGoodsBatch.Status.PENDING_INSPECTION.equals(f.getStatus())) {
                    throw notPending("成品批次 " + f.getBatchNumber());
                }
                if (release && finishedGoodsRecallGuard.hasRecallRecord(f)) {
                    throw new BusinessException(409, "成品批次 " + f.getBatchNumber() + " 关联召回，不能放行")
                            .withCode(CODE_BLOCKED_BY_RECALL)
                            .withHint("请到召回管理核对该批次的召回与处置记录")
                            .withSeverity("BLOCKING");
                }
                if (release) {
                    assertNoOpenDeviation(openDeviations(factoryId, cmd.targetType(), null, null, f),
                            f.getBatchNumber());
                    assertPlanQcNotFailed(factoryId, f);
                }
                f.setStatus(release ? FinishedGoodsBatch.Status.AVAILABLE : FinishedGoodsBatch.Status.DEFECTIVE);
                finishedGoodsRepo.save(f);
                record.batchNumber(f.getBatchNumber()).productTypeId(f.getProductTypeId())
                        .quantity(f.getAvailableQuantity()).unit(f.getUnit());
            }
            case QcReleaseRecord.TargetType.RAW_MATERIAL_BATCH -> {
                // 跨厂: 带 factoryId 查, 别厂批次与不存在一样 404, 一行不动
                MaterialBatch r = materialBatchRepo.findByIdAndFactoryIdForUpdate(cmd.targetId(), factoryId)
                        .orElseThrow(() -> notFound("原料批次"));
                if (!isRawMaterialBatch(r) || r.getStatus() != MaterialBatchStatus.INSPECTING) {
                    throw notPending("原料批次 " + r.getBatchNumber());
                }
                if (eventPublisher == null) {
                    // 放行不发事件 = 缺料实例停在「质检中」; 宁可不放也不静默漏发
                    throw new BusinessException(500, "原料放行缺少事件发布器, 不能放行").withCode(CODE_INVALID);
                }
                BigDecimal physical = r.getPhysicalQuantity();
                MaterialBatchStatus rawBefore = r.getStatus();
                MaterialBatchStatus rawTarget = release ? MaterialBatchStatus.AVAILABLE : MaterialBatchStatus.DEFECTIVE;
                if (release && materialBatchReleaseGuard == null) {
                    throw new BusinessException(500, "原料放行缺少放行台账, 不能放行 (纪律排查 A3)").withCode(CODE_INVALID);
                }
                FlipDecision flip = QualityDispositionInventoryService.applyMaterialFlip(materialBatchRepo,
                        eventPublisher, this, r, rawTarget);
                if (flip != FlipDecision.FLIP) {
                    // INSPECTING 原料对 AVAILABLE / DEFECTIVE 恒为 FLIP; 走到这里说明守卫口径变了, 不假装放行成功
                    throw notPending("原料批次 " + r.getBatchNumber());
                }
                if (release) {
                    // 纪律排查 A3: 质检放行页放行原料同样写放行台账 (与 qc_release_records 互补: 那张表只管质检放行页)
                    materialBatchReleaseGuard.recordIfRelease(factoryId, r, rawBefore, r.getStatus(),
                            com.cretas.aims.entity.material.MaterialBatchRelease.Channel.QC_RELEASE,
                            cmd.conclusion(), null, userId, null);
                }
                record.batchNumber(r.getBatchNumber()).quantity(physical).unit(r.getQuantityUnit());
            }
            default -> throw invalid("不支持的放行对象类型: " + cmd.targetType());
        }
        QcReleaseRecord saved = recordRepo.save(record.build());
        log.info("[质检放行] factory={} target={}:{} decision={} by={}",
                factoryId, cmd.targetType(), cmd.targetId(), decision, userId);
        return saved;
    }

    @Transactional(readOnly = true)
    public List<QcReleaseRecord> listRecords(String factoryId, String targetType, String targetId) {
        if (targetType != null && !targetType.isBlank() && targetId != null && !targetId.isBlank()) {
            return recordRepo.findByTarget(factoryId, targetType, targetId);
        }
        return recordRepo.findTop200ByFactoryIdOrderByReleasedAtDesc(factoryId);
    }

    // ==================== 内部 ====================

    private long openDeviations(String factoryId, String targetType, SemiFinishedInventory s,
                                MaterialBatch w, FinishedGoodsBatch f) {
        if (releaseBlocker == null) {
            return 0L;
        }
        return switch (targetType) {
            case QcReleaseRecord.TargetType.SEMI_FINISHED -> releaseBlocker.openDeviationsForSemi(factoryId, s);
            case QcReleaseRecord.TargetType.WIP_MATERIAL_BATCH -> releaseBlocker.openDeviationsForWipBatch(factoryId, w);
            case QcReleaseRecord.TargetType.FINISHED_GOODS -> releaseBlocker.openDeviationsForFinishedGoods(factoryId, f);
            default -> 0L;
        };
    }

    /** 半成品行的待检数量 (封顶为余额, 不低于 0)。 */
    static BigDecimal pendingQuantityOf(SemiFinishedInventory s) {
        BigDecimal pending = s.pendingInspectionQuantity();
        return pending == null ? BigDecimal.ZERO : pending;
    }

    /** 判不合格转出 (质检放行 / 时限超时处置共用): 写 QC_REJECT 出库流水, 不改已放行的存量。 */
    public void writeOffSemi(String factoryId, SemiFinishedInventory s, BigDecimal qty, Long userId, String sourceRef) {
        if (semiTxnRepo == null) {
            throw new BusinessException(500, "半成品不合格转出缺少流水仓储, 不能判定不合格").withCode(CODE_INVALID);
        }
        s.setConsumedQuantity((s.getConsumedQuantity() == null ? BigDecimal.ZERO : s.getConsumedQuantity()).add(qty));
        BigDecimal after = s.refreshAvailableQuantity();
        if (after.signum() <= 0 && !SemiFinishedInventory.Status.RETURNED.equals(s.getStatus())) {
            s.setStatus(SemiFinishedInventory.Status.DEPLETED);
        }
        semiTxnRepo.save(com.cretas.aims.entity.SemiFinishedInventoryTransaction.builder()
                .factoryId(factoryId)
                .semiFinishedId(s.getId())
                .txnType(com.cretas.aims.entity.SemiFinishedInventoryTransaction.TxnType.OUT)
                .sourceType(com.cretas.aims.entity.SemiFinishedInventoryTransaction.SourceType.QC_REJECT)
                .sourceRef(sourceRef)
                .quantity(qty.negate())
                .unitCostAtTxn(s.getUnitCost())
                .balanceAfter(after)
                .balanceCostAfter(s.getUnitCost())
                .operatorId(userId)
                .build());
    }

    /** 盘盈实物照常入账。调用方已锁定耗尽批次并排除召回和隔离来源，只有无扣留时才由数量规则恢复可售。 */
    public void applyStocktakePlanHold(String factoryId, FinishedGoodsBatch batch) {
        if (planQcFailed(() -> assertPlanQcNotFailed(factoryId, batch))) {
            batch.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        } else if (openDeviations(factoryId, QcReleaseRecord.TargetType.FINISHED_GOODS, null, null, batch) > 0) {
            batch.setStatus(FinishedGoodsBatch.Status.PENDING_INSPECTION);
        }
    }

    /** 发货 / 调拨调出共用。调用方须先锁定成品行。 */
    public void assertFinishedGoodsHoldsClear(String factoryId, FinishedGoodsBatch batch) {
        assertFinishedStockHoldsClear(factoryId, batch, null);
        assertPlanQcNotFailed(factoryId, batch);
        assertAncestorHoldsClear(factoryId, new LineageNode(NODE_FINISHED_BATCH, batch.getId()), null);
    }

    /**
     * 已耗尽成品批次退样时, 退回的量去哪 (QC-B290 N3, Steve 12-01 定 B)。
     * <ul>
     *   <li>本批或本厂血缘上游有未处理的 CCP 偏离, 或上游冻结待检 / 待检 / 待处置不良品 ⇒ 409 (原错误码和提示),
     *       数量不动 —— 扣留还没人处理, 不能先把货记回来;</li>
     *   <li>本计划有批次在返工 (需返工 / 返工中 / 返工完成待复检), 还没有最终结论 ⇒ 409
     *       ({@link #CODE_SAMPLE_RETURN_PLAN_REWORK}, N3-R2 F-4: 未处理 = 409);</li>
     *   <li>召回中 (本批或血缘上的生产批次 / 成品被召回冻结), 或本批计划质检不合格 (FAILED / 报废) ⇒ 返回 {@code true}:
     *       退回量恢复为不合格隔离 (DEFECTIVE), 走既有「成品报损」出口;</li>
     *   <li>两类同时成立 ⇒ 409 优先 (偏离还没处理)。</li>
     * </ul>
     * 本批自己的 DEFECTIVE 状态不算理由 (N3-R2 F-5: 第二笔退样时本批已是隔离, 要看隔离的原因是否仍成立)。
     * 调用方须先锁定成品行。
     */
    public boolean finishedGoodsSampleReturnNeedsQuarantine(String factoryId, FinishedGoodsBatch batch) {
        SampleReturnScan scan = new SampleReturnScan(batch.getId(), planSet(batch.getProductionPlanId()));
        assertFinishedStockHoldsClear(factoryId, batch, scan);
        assertAncestorHoldsClear(factoryId, new LineageNode(NODE_FINISHED_BATCH, batch.getId()), scan);
        assertOwnPlansNotAwaitingRework(factoryId, scan.ownPlans);
        if (planQcFailed(() -> assertPlanQcNotFailed(factoryId, batch))) {
            scan.quarantine = true;
        }
        return scan.quarantine;
    }

    /**
     * 已耗尽的原料或在制批次退样: 与 {@link #finishedGoodsSampleReturnNeedsQuarantine} 同一分法。
     * 返回 {@code true} = 血缘上有召回, 或 (在制) 本计划质检不合格 —— 与在制批次质检放行同一份计划级判据
     * ({@link #assertWipPlanQcNotFailed}, N3-R2 F-1: 不在血缘上的兄弟批次判了不合格也算); 退回量恢复为不合格隔离。
     * 批次自身判过不合格 (放行记录 / 工序超时复检) 由调用方按 {@link MaterialQcRejectionGuard} 另判。
     */
    public boolean materialSampleReturnNeedsQuarantine(String factoryId, MaterialBatch batch) {
        boolean wip = MaterialQcRejectionGuard.isWipBatch(batch);
        SampleReturnScan scan = new SampleReturnScan(batch.getId(), wip ? wipPlanIds(factoryId, batch) : java.util.Set.of());
        assertMaterialStockHoldsClear(factoryId, batch);
        assertAncestorHoldsClear(factoryId, new LineageNode(NODE_MATERIAL_BATCH, batch.getId()), scan);
        assertOwnPlansNotAwaitingRework(factoryId, scan.ownPlans);
        if (wip && planQcFailed(() -> assertWipPlanQcNotFailed(factoryId, batch))) {
            scan.quarantine = true;
        }
        return scan.quarantine;
    }

    /**
     * 计划级「质检不合格」判定 → 是否不合格 (N3-R2 F-6)。<b>只</b>包住计划级判据本身: 只认它会抛的三种错误码;
     * 上游扣留 / CCP 偏离的扫描一律在这里之外抛 409, 不许挪进来 (上游扣留与计划不合格共用错误码, 挪进来就会被静默洗成隔离)。
     */
    private static boolean planQcFailed(Runnable planLevelCheck) {
        try {
            planLevelCheck.run();
            return false;
        } catch (BusinessException e) {
            if (!CODE_BLOCKED_BY_QC_FAILED.equals(e.getErrorCode())
                    && !CODE_BLOCKED_BY_SCRAPPED_BATCH.equals(e.getErrorCode())
                    && !CODE_OWNERSHIP_UNCLEAR.equals(e.getErrorCode())) {
                throw e;
            }
            return true;
        }
    }

    /** 返工还没出最终结论的质检状态 (N3-R2 F-4)。返工完成 = 等复检 (QualityStatus 注释; 各仓储查询也按未解除算)。 */
    private static boolean awaitingRework(QualityStatus quality) {
        return quality == QualityStatus.REWORK_REQUIRED || quality == QualityStatus.REWORKING
                || quality == QualityStatus.REWORK_COMPLETED;
    }

    /** 退样批次自己的计划里有批次在返工 ⇒ 409 (未处理, 不能先把货记回来)。 */
    private void assertOwnPlansNotAwaitingRework(String factoryId, java.util.Set<String> ownPlans) {
        if (productionBatchRepo == null) {
            return;
        }
        for (String planId : ownPlans) {
            for (var state : productionBatchRepo.findQcStatesInPlan(factoryId, planId)) {
                if (awaitingRework(state.getQualityStatus())) {
                    throw planReworkPending(state.getBatchNumber());
                }
            }
        }
    }

    private static BusinessException planReworkPending(String batchNumber) {
        return new BusinessException(409, "本计划的生产批次 " + batchNumber + " 还在返工，没有复检结论，样品退回暂不能冲销")
                .withCode(CODE_SAMPLE_RETURN_PLAN_REWORK)
                .withHint("请等该批次返工复检出结论（放行或判不合格）后，再回来冲销样品退回")
                .withSeverity("BLOCKING");
    }

    /**
     * 退样分类时的扫描状态 (传 null = 发货 / 调拨: 任何扣留都 409)。
     * ownPlans: 退样批次自己的计划; 血缘上同计划的批次判了不合格就是「本计划质检失败」, 不是上游扣留。
     */
    private static final class SampleReturnScan {
        private final String rootId;
        private final java.util.Set<String> ownPlans;
        private boolean quarantine;

        private SampleReturnScan(String rootId, java.util.Set<String> ownPlans) {
            this.rootId = rootId;
            this.ownPlans = ownPlans;
        }
    }

    private static java.util.Set<String> planSet(String planId) {
        return planId == null || planId.isBlank() ? java.util.Set.of() : java.util.Set.of(planId);
    }

    /**
     * 原料 / 在制批次离开本仓 (调拨调出) 前的扣留检查: 本批次未处理的 CCP 偏离、冻结待检、不良品待处置,
     * 以及本厂血缘上游的扣留。与退样同一口径; factoryId 必须是批次所在 (调出) 工厂。
     */
    public void assertMaterialBatchHoldsClear(String factoryId, MaterialBatch batch) {
        assertMaterialStockHoldsClear(factoryId, batch);
        assertAncestorHoldsClear(factoryId, new LineageNode(NODE_MATERIAL_BATCH, batch.getId()), null);
    }

    /**
     * 成品本批或本厂血缘上游 (任意层) 有召回 (N3-R2 F-3)。与退样 / 发货扣留扫描同一条血缘遍历、同一份召回判据
     * ({@link #stockRecalled} / {@link #productionRecalled}); 只读, 不抛扣留。计划级放行用它挡住
     * 「别的计划上游召回 → 退样隔离」的成品, 不让放行把隔离洗回可售。
     */
    public boolean lineageUnderRecall(String factoryId, FinishedGoodsBatch batch) {
        if (stockRecalled(batch)) {
            return true;
        }
        boolean[] recalled = {false};
        walkAncestors(factoryId, new LineageNode(NODE_FINISHED_BATCH, batch.getId()), node -> {
            if (!recalled[0] && nodeRecalled(factoryId, node)) {
                recalled[0] = true;
            }
        });
        return recalled[0];
    }

    private boolean nodeRecalled(String factoryId, LineageNode node) {
        return switch (node.type()) {
            case NODE_FINISHED_BATCH -> finishedGoodsRepo.findByFactoryIdAndIdIn(factoryId, List.of(node.id()))
                    .stream().anyMatch(this::stockRecalled);
            case NODE_PRODUCTION_BATCH -> productionBatchRepo != null
                    && productionBatchRepo.findByIdAndFactoryId(Long.valueOf(node.id()), factoryId)
                    .map(production -> productionRecalled(factoryId, production)).orElse(false);
            default -> false;
        };
    }

    /** 成品召回判据 (唯一一份): 召回记录或召回冻结状态。 */
    private boolean stockRecalled(FinishedGoodsBatch stock) {
        return finishedGoodsRecallGuard.hasRecallRecord(stock) || FinishedGoodsBatch.Status.FROZEN.equals(stock.getStatus());
    }

    /** 生产批次召回判据 (唯一一份)。 */
    private boolean productionRecalled(String factoryId, com.cretas.aims.entity.ProductionBatch production) {
        return finishedGoodsRecallGuard.hasProductionRecall(factoryId, production.getId());
    }

    private void assertAncestorHoldsClear(String factoryId, LineageNode root, SampleReturnScan scan) {
        walkAncestors(factoryId, root, node -> assertLineageNodeHoldsClear(factoryId, node, scan));
    }

    /** 本厂血缘向上遍历 (不含 root 本身), 每个祖先节点访问一次。 */
    private void walkAncestors(String factoryId, LineageNode root, java.util.function.Consumer<LineageNode> visit) {
        var visited = new HashSet<LineageNode>();
        var pending = new ArrayDeque<LineageNode>();
        pending.add(root);
        while (!pending.isEmpty()) {
            LineageNode node = pending.removeFirst();
            if (!visited.add(node)) {
                continue;
            }
            if (!node.equals(root)) {
                visit.accept(node);
            }
            for (var edge : batchLineageEdgeRepository.findByFactoryIdAndTargetIdAndTargetType(
                    factoryId, node.id(), node.type())) {
                pending.addLast(new LineageNode(edge.getSourceType(), edge.getSourceId()));
            }
        }
    }

    private record LineageNode(String type, String id) {}

    private void assertFinishedStockHoldsClear(String factoryId, FinishedGoodsBatch batch, SampleReturnScan scan) {
        if (stockRecalled(batch)) {
            if (scan == null) {
                throw recallHold(batch.getBatchNumber());
            }
            scan.quarantine = true; // 召回中: 退样记回隔离; 偏离仍要往下查, 有就 409
        }
        assertNoOpenDeviation(openDeviations(factoryId, QcReleaseRecord.TargetType.FINISHED_GOODS,
                null, null, batch), batch.getBatchNumber());
        var releases = recordRepo.findByTarget(factoryId, QcReleaseRecord.TargetType.FINISHED_GOODS, batch.getId());
        boolean root = scan != null && batch.getId().equals(scan.rootId);
        boolean rejectedAtRelease = !releases.isEmpty()
                && QcReleaseRecord.Decision.REJECTED.equals(releases.get(0).getDecision());
        // 退样本批: 它自己的 DEFECTIVE 可能就是上一笔退样记的隔离 (F-5), 只认放行判退这一结论
        boolean rejected = rejectedAtRelease || (!root && FinishedGoodsBatch.Status.DEFECTIVE.equals(batch.getStatus()));
        if (scan != null && rejected && (root || (batch.getProductionPlanId() != null
                && scan.ownPlans.contains(batch.getProductionPlanId())))) {
            scan.quarantine = true; // 本批 / 本计划的成品判了不合格 = 质检失败
        } else if (FinishedGoodsBatch.Status.PENDING_INSPECTION.equals(batch.getStatus()) || rejected) {
            throw qualityHold(batch.getBatchNumber());
        }
    }

    private void assertLineageNodeHoldsClear(String factoryId, LineageNode node, SampleReturnScan scan) {
        switch (node.type()) {
            case NODE_FINISHED_BATCH -> finishedGoodsRepo.findByFactoryIdAndIdIn(factoryId, List.of(node.id()))
                    .forEach(stock -> assertFinishedStockHoldsClear(factoryId, stock, scan));
            case NODE_PRODUCTION_BATCH -> productionBatchRepo.findByIdAndFactoryId(Long.valueOf(node.id()), factoryId)
                    .ifPresent(production -> {
                        if (productionRecalled(factoryId, production)) {
                            if (scan == null) {
                                throw recallHold(production.getBatchNumber());
                            }
                            scan.quarantine = true; // 召回中; 偏离 / 待检仍按下面判
                        }
                        if (releaseBlocker != null) {
                            assertNoOpenDeviation(releaseBlocker.openDeviationsForProduction(factoryId, production),
                                    production.getBatchNumber());
                        }
                        QualityStatus quality = production.getQualityStatus();
                        boolean ownPlan = scan != null && production.getProductionPlanId() != null
                                && scan.ownPlans.contains(production.getProductionPlanId());
                        if (ownPlan && awaitingRework(quality)) {
                            throw planReworkPending(production.getBatchNumber()); // F-4: 返工未出结论 = 未处理
                        }
                        // F-4: 只有 FAILED / 报废 才是「本计划质检失败 → 隔离」
                        boolean ownPlanFailed = ownPlan
                                && (quality == QualityStatus.FAILED || quality == QualityStatus.SCRAPPED);
                        if (ownPlanFailed) {
                            scan.quarantine = true; // 本计划生产批次质检不合格 = 计划质检失败, 不是上游扣留
                        } else if (quality != null && (quality.isDispositionLocked()
                                || quality == QualityStatus.PENDING_INSPECTION || quality == QualityStatus.INSPECTING
                                || quality == QualityStatus.NEEDS_REVIEW)) {
                            throw qualityHold(production.getBatchNumber());
                        }
                    });
            case NODE_MATERIAL_BATCH -> materialBatchRepo.findByIdAndFactoryId(node.id(), factoryId)
                    .ifPresent(material -> assertMaterialStockHoldsClear(factoryId, material));
            default -> { /* 非库存节点只继续追溯，不参与扣留裁决。 */ }
        }
    }

    private void assertMaterialStockHoldsClear(String factoryId, MaterialBatch material) {
        if (releaseBlocker != null) {
            long open = MaterialQcRejectionGuard.isWipBatch(material)
                    ? releaseBlocker.openDeviationsForWipBatch(factoryId, material)
                    : releaseBlocker.openDeviationsForRawMaterial(factoryId, material);
            assertNoOpenDeviation(open, material.getBatchNumber());
        }
        // 只认未处理的扣留: 冻结待检 (HOLD) 和待处置的不良品。报废 (SCRAPPED) 是已经处理完的终态,
        // 剩料报废不代表早先领出去的部分有问题; 怀疑下游时走召回或冻结, 不让下游被隐式永久卡住 (QC-B290 B1)。
        if (MaterialBatchHoldService.HOLD_STATUS.equals(material.getStatus())
                || MaterialBatchStatus.DEFECTIVE.equals(material.getStatus())) {
            throw qualityHold(material.getBatchNumber());
        }
    }

    private static BusinessException recallHold(String batchNumber) {
        return new BusinessException(409, "批次 " + batchNumber + " 处于召回冻结或隔离")
                .withCode("QC_SAMPLE_RETURN_RECALL_HOLD")
                .withHint("请到「质量管理 → 召回管理」核对冻结批次及处置记录");
    }

    private static BusinessException qualityHold(String batchNumber) {
        return new BusinessException(409, "批次 " + batchNumber + " 处于质检扣留")
                .withCode("QC_RELEASE_BLOCKED_BY_QC_FAILED")
                .withHint("请到「质量管理」核对该批次的质检放行或不合格处置记录");
    }

    /**
     * 在制批次所在计划质检不合格 ⇒ 409 (第二轮审查 M2)。在制质检放行与在制退样 (N3-R2 F-1) 共用这一份计划级判据:
     * 计划里有批次判不合格 (不论在不在这个在制批次的血缘上) 就算; 报废批次只在这批在制出自它 (或认不出出处) 时算。
     */
    private void assertWipPlanQcNotFailed(String factoryId, MaterialBatch w) {
        String what = "在制半成品批次 " + w.getBatchNumber();
        List<ScrappedRef> scrapped = assertPlansQcNotFailed(factoryId, wipPlanIds(factoryId, w), null, what);
        if (!scrapped.isEmpty()) {
            Long source = wipSourceBatchId(w);
            if (source == null) {
                throw ownershipUnclear(what, "认不出它来自哪个生产批次");
            }
            assertNotFromScrapped(scrapped, Set.of(source), what);
        }
    }

    /** 审查中 5: 同计划有生产批次质检判 FAILED ⇒ 成品不能放行 (与质检失败隔离同一口径)。 */
    private void assertPlanQcNotFailed(String factoryId, FinishedGoodsBatch f) {
        if (f.getProductionPlanId() == null || f.getProductionPlanId().isBlank()) {
            return;
        }
        assertFinishedGoodsNotFromScrapped(factoryId, f,
                assertPlansQcNotFailed(factoryId, java.util.Set.of(f.getProductionPlanId()), null,
                        "成品批次 " + f.getBatchNumber()));
    }

    /**
     * 质检 FAILED 挡放行的<b>唯一判据</b> (成品 / 半成品行 / 在制批次共用, 第二轮审查 M2):
     * 这些计划 (或计划 id 以锚号里的前缀开头的计划) 里有生产批次质检判 FAILED ⇒ 拒绝放行。
     * 判不合格 (REJECTED) 不受影响 —— 质检失败的货本来就该判不合格。
     */
    private List<ScrappedRef> assertPlansQcNotFailed(
            String factoryId, java.util.Collection<String> planIds, String planIdPrefix, String what) {
        if (productionBatchRepo == null) {
            return List.of();
        }
        java.util.Set<String> plans = new java.util.LinkedHashSet<>();
        if (planIds != null) {
            planIds.stream().filter(p -> p != null && !p.isBlank()).forEach(plans::add);
        }
        boolean hasPrefix = planIdPrefix != null && !planIdPrefix.isBlank();
        if (plans.isEmpty() && !hasPrefix) {
            return List.of();
        }
        java.util.Collection<String> planArg = plans.isEmpty() ? java.util.Set.of("#NO-PLAN#") : plans;
        String prefixArg = hasPrefix ? com.cretas.aims.util.SqlLikeEscaper.escape(planIdPrefix) + "%" : "#NO-PREFIX#";
        // Owner 2026-11-09: 报废批次不挡同计划其它批次 —— 只有「不合格未解除且不是报废」的批次才整计划拒绝。
        // 一条语句数 (#1548 第二轮审查 4: 原来是「总数 − 报废清单长度」两条语句, 中间能被插进来)。
        long uncleared = productionBatchRepo.countUnclearedNotScrappedInPlans(factoryId, planArg, prefixArg);
        if (uncleared > 0) {
            throw new BusinessException(409, what + " 所在生产计划有批次质检不合格，不能放行")
                    .withCode(CODE_BLOCKED_BY_QC_FAILED)
                    .withHint("请到「质量管理 → 质检记录」复核该计划的不合格批次；确认不合格请选「不合格」")
                    .withSeverity("BLOCKING")
                    .withHintTarget("decision");
        }
        // 报废批次只用于归属判断: 这次要放的货是报废批的 (或分不清) 才拒。
        return productionBatchRepo.findScrappedInPlans(factoryId, planArg, prefixArg).stream()
                .map(ref -> new ScrappedRef(ref.getId(), ref.getBatchNumber()))
                .toList();
    }

    /** 计划范围里一个报废批次 (id + 批号)。 */
    private record ScrappedRef(Long id, String batchNumber) {
    }

    /** 这次要放的货出自报废批次 ⇒ 不放 (报废是终态, 它的货留在隔离)。 */
    private static void assertNotFromScrapped(List<ScrappedRef> scrapped,
                                              java.util.Collection<Long> sourceBatchIds, String what) {
        for (ScrappedRef b : scrapped) {
            if (sourceBatchIds.contains(b.id())) {
                throw new BusinessException(409, what + " 出自已判报废的生产批次 " + b.batchNumber() + "，不能放行")
                        .withCode(CODE_BLOCKED_BY_SCRAPPED_BATCH)
                        .withHint("报废是终态；这批货请选「不合格」，实物按废弃处理")
                        .withSeverity("BLOCKING")
                        .withHintTarget("decision");
            }
        }
    }

    /** 计划里有报废批次, 而这次要放的货分不清出自哪个批次 ⇒ 不放, 如实说原因 (不猜)。 */
    private static BusinessException ownershipUnclear(String what, String reason) {
        return new BusinessException(409, what + " 所在计划有已报废的批次，但" + reason
                + "，分不清这批货是不是报废批的，不能放行")
                .withCode(CODE_OWNERSHIP_UNCLEAR)
                .withHint("请先补齐这批货的生产批次血缘 (或核对批号), 再放行")
                .withSeverity("BLOCKING")
                .withHintTarget("decision");
    }

    /** 成品: 按计划级放行同一份归属判据 ({@link com.cretas.aims.service.quality.PlanGoodsOwnership})。 */
    private void assertFinishedGoodsNotFromScrapped(String factoryId, FinishedGoodsBatch f,
                                                    List<ScrappedRef> scrapped) {
        if (scrapped.isEmpty()) {
            return;
        }
        String what = "成品批次 " + f.getBatchNumber();
        List<com.cretas.aims.entity.ProductionBatch> planBatches = new ArrayList<>(
                productionBatchRepo.findByFactoryIdAndProductionPlanId(factoryId, f.getProductionPlanId()));
        for (ScrappedRef s : scrapped) {
            if (planBatches.stream().noneMatch(b -> java.util.Objects.equals(b.getId(), s.id()))) {
                com.cretas.aims.entity.ProductionBatch ref = new com.cretas.aims.entity.ProductionBatch();
                ref.setId(s.id());
                ref.setBatchNumber(s.batchNumber());
                planBatches.add(ref);
            }
        }
        var ownership = com.cretas.aims.service.quality.PlanGoodsOwnership.attribute(
                batchLineageEdgeRepository, factoryId, List.of(f), planBatches);
        if (ownership.outsidePlan() != null) {
            throw ownershipUnclear(what, ownership.outsidePlan());
        }
        Set<Long> sources = new HashSet<>(ownership.of(f));
        scrapped.stream().filter(s -> s.batchNumber() != null && s.batchNumber().equals(f.getBatchNumber()))
                .forEach(s -> sources.add(s.id()));
        assertNotFromScrapped(scrapped, sources, what);
        if (ownership.unknown() != null) {
            throw ownershipUnclear(what, ownership.unknown());
        }
    }

    /**
     * 这次要放行的待检来自哪些计划 (第三轮审查 H-1)。
     *
     * <p>App 半成品行按产品码跨计划、跨月一直累加: 拿这一行<b>历史上全部</b>入账的计划去判,
     * 3 月某计划质检 FAILED (那批货早已判不合格转出), 10 月的新待检就永远放不出。所以只看:
     * <ol>
     *   <li>当前未放行的分笔记下的生产批次 (分笔账在每次放行 / 判不合格时清零, 剩下的就是这次要放的);</li>
     *   <li>分笔覆盖不了全部待检时 (旧数据整行待检 / CCP 偏离整行扣留, 认不出是哪一笔), 退一步看
     *       上一次放行或判不合格<b>之后</b>、仍然有效的入账 (排除已被 REVERSE 冲掉的、已软删的报工)。</li>
     * </ol>
     * 计划 id 一次 IN 查询取出 (L-6)。逐道录入锚号行另按锚号里的计划前缀判 (调用方传入)。
     */
    private SemiSources semiProductionBatchIds(String factoryId, SemiFinishedInventory s, BigDecimal pending) {
        if (productionBatchRepo == null || s.getId() == null) {
            return new SemiSources(java.util.Set.of(), false);
        }
        java.util.Set<Long> pbIds = new java.util.LinkedHashSet<>();
        BigDecimal attributed = BigDecimal.ZERO;
        boolean partlyUnknown = false;
        if (semiQcHoldLots != null) {
            for (com.cretas.aims.entity.quality.SemiQcHoldLot lot : semiQcHoldLots.openLots(factoryId, s.getId())) {
                attributed = attributed.add(lot.getQuantityOpen());
                if (lot.getProductionBatchId() != null) {
                    pbIds.add(lot.getProductionBatchId());
                } else if (lot.getQuantityOpen() != null && lot.getQuantityOpen().signum() > 0) {
                    partlyUnknown = true;
                }
            }
        }
        if (attributed.compareTo(pending == null ? BigDecimal.ZERO : pending) < 0) {
            java.time.LocalDateTime since = recordRepo.findByTarget(factoryId,
                            QcReleaseRecord.TargetType.SEMI_FINISHED, String.valueOf(s.getId())).stream()
                    .map(QcReleaseRecord::getReleasedAt)
                    .filter(java.util.Objects::nonNull)
                    .findFirst()
                    .orElse(java.time.LocalDateTime.of(1970, 1, 1, 0, 0));
            List<Long> live = semiRepo.findLiveProductionBatchIdsPostedToSemiSince(factoryId, s.getId(), since);
            if (live != null) {
                pbIds.addAll(live);
            }
        }
        pbIds.remove(null);
        return new SemiSources(pbIds, partlyUnknown);
    }

    /** 半成品这一行待检来自的生产批次; partlyUnknown = 有一笔待检没记生产批次 (那一笔出处不明)。 */
    private record SemiSources(java.util.Set<Long> batchIds, boolean partlyUnknown) {
    }

    /** 这些生产批次所在计划 (一次 IN 查询, L-6)。 */
    private java.util.Set<String> planIdsOf(String factoryId, java.util.Set<Long> pbIds) {
        if (productionBatchRepo == null || pbIds.isEmpty()) {
            return java.util.Set.of();
        }
        return new java.util.LinkedHashSet<>(productionBatchRepo.findPlanIdsByIds(factoryId, pbIds));
    }

    /** 原料收货批次 = 不是在制 / 副产 (sourceDocType 不是 PRODUCTION_BATCH; null 的老数据算原料)。 */
    static boolean isRawMaterialBatch(MaterialBatch b) {
        return b != null && !QcInspectionGuard.WIP_SOURCE_DOC_TYPE.equals(b.getSourceDocType());
    }

    /** 原料批次的物料名 (一次 IN 查询)。批次本身已按工厂取出, 这里只按 id 取名字。 */
    private Map<String, String> rawMaterialNames(String factoryId, List<MaterialBatch> raws) {
        Set<String> ids = raws.stream().map(MaterialBatch::getMaterialTypeId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        Map<String, String> out = new java.util.HashMap<>();   // 不用 Map.of(): 物料 id 可能为 null, get(null) 会抛
        if (ids.isEmpty()) {
            return out;
        }
        if (rawMaterialTypeRepo == null) {
            throw new IllegalStateException("QcReleaseService 未注入 RawMaterialTypeRepository, 原料待检取不到物料名");
        }
        for (RawMaterialType t : rawMaterialTypeRepo.findByIdIn(ids)) {
            // findByIdIn 不带工厂 (仓储注释: 隔离由调用方逐行校验) —— 别厂的物料名不显示
            if (t.getName() != null && factoryId.equals(t.getFactoryId())) {
                out.putIfAbsent(t.getId(), t.getName());
            }
        }
        return out;
    }

    /** 在制批次的来源生产批次 id (sourceDocId); 认不出 = null。 */
    private static Long wipSourceBatchId(MaterialBatch w) {
        if (w.getSourceDocId() == null) {
            return null;
        }
        try {
            return Long.valueOf(w.getSourceDocId().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 在制批次 (sourceDocId = 生产批次 id) 所在计划。 */
    private java.util.Set<String> wipPlanIds(String factoryId, MaterialBatch w) {
        if (productionBatchRepo == null || w.getSourceDocId() == null) {
            return java.util.Set.of();
        }
        try {
            Long pbId = Long.valueOf(w.getSourceDocId().trim());
            return productionBatchRepo.findByIdAndFactoryId(pbId, factoryId)
                    .map(com.cretas.aims.entity.ProductionBatch::getProductionPlanId)
                    .map(java.util.Set::of)
                    .orElse(java.util.Set.of());
        } catch (NumberFormatException e) {
            return java.util.Set.of();
        }
    }

    private static void assertNoOpenDeviation(long open, String batchNumber) {
        if (open > 0) {
            throw new BusinessException(409, "批次 " + batchNumber + " 还有 " + open
                    + " 条未处理的 CCP 偏离，不能放行")
                    .withCode(CODE_BLOCKED_BY_CCP)
                    .withHint("请先在「质量管理 → CCP 监控记录」逐条填写纠偏措施并标记已处理，再回来放行；"
                            + "若决定不合格，可直接选「不合格」")
                    .withSeverity("BLOCKING")
                    .withHintTarget("decision");
        }
    }

    private static void validate(DecisionCommand cmd, Long userId) {
        if (userId == null) {
            throw new BusinessException(401, "未登录，无法放行").withCode(CODE_INVALID);
        }
        if (cmd == null || isBlank(cmd.targetType()) || isBlank(cmd.targetId())) {
            throw invalid("缺少放行对象 (targetType / targetId)");
        }
        if (isBlank(cmd.decision())) {
            throw invalid("请选择「放行」或「不合格」");
        }
        String d = cmd.decision().trim().toUpperCase();
        if (!QcReleaseRecord.Decision.RELEASED.equals(d) && !QcReleaseRecord.Decision.REJECTED.equals(d)) {
            throw invalid("放行决定只能是 RELEASED (放行) 或 REJECTED (不合格)");
        }
        if (isBlank(cmd.conclusion())) {
            throw new BusinessException(400, "请填写检验结论")
                    .withCode(CODE_INVALID)
                    .withHint("例如：感官正常、中心温度复测 78℃ 合格")
                    .withSeverity("BLOCKING")
                    .withHintTarget("conclusion");
        }
        if (cmd.conclusion().trim().length() > CONCLUSION_MAX) {
            throw invalid("检验结论最长 " + CONCLUSION_MAX + " 字");
        }
    }

    private static Long parseLongId(String id) {
        try {
            return Long.valueOf(id.trim());
        } catch (NumberFormatException e) {
            throw invalid("半成品库存行 id 不合法: " + id);
        }
    }

    private static BusinessException notFound(String what) {
        return new BusinessException(404, what + "不存在或不属于本工厂")
                .withCode(CODE_NOT_PENDING)
                .withHint("请刷新待检列表");
    }

    private static BusinessException notPending(String what) {
        return new BusinessException(409, what + " 当前不是待检状态，不能重复放行")
                .withCode(CODE_NOT_PENDING)
                .withHint("可能已被其他质检员处理，请刷新待检列表")
                .withSeverity("BLOCKING");
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, message).withCode(CODE_INVALID).withSeverity("BLOCKING");
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
