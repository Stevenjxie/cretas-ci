package com.cretas.aims.service.quality.release;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.foodsafety.ccp.CcpDeviationScope;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 缺口 13 → 缺口 11 的连接: CCP 偏离一出现, 把<b>已经存在</b>的相关产出立刻扣成待检。
 *
 * <p>另一半 (偏离之后才入账的产出) 由 {@link QcInspectionPolicy} 在入账时按同一口径扣。
 * 口径与挡放行完全一致: 先按「批次号 或 同一生产计划」找候选, 再只留<b>出事这一批 + 工艺图下游</b>的
 * ({@link CcpDeviationScope.Scope#covers}, Steve 2026-11-03; 以前同计划全扣, 连偏离之前产出的上游也扣):
 * <ul>
 *   <li>半成品库行: 这些生产批次建的行 / 这些批次的报工入过的行 (App 半成品行按产品码跨批次累加) /
 *       批号命中的行 / 该计划的逐道录入锚行;</li>
 *   <li>在制批次 (WIP-CLK-W…): 该计划全部生产批次 (含 CLERK_WIP) 物化出来的, 只动 AVAILABLE;</li>
 *   <li>成品批次: 批号命中或同一计划, 只动 AVAILABLE。</li>
 * </ul>
 * 已判不合格 / 已耗尽 / 已发货的不动 —— 只把「还能被领走、被发走」的拦下来。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QcDeviationHold {

    private final SemiFinishedInventoryRepository semiRepo;
    private final MaterialBatchRepository materialBatchRepo;
    private final FinishedGoodsBatchRepository finishedGoodsRepo;
    private final ProductionBatchRepository productionBatchRepo;
    private final CcpDeviationScope deviationScope;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.ProductionPlanRepository planRepo;

    public void setPlanRepo(com.cretas.aims.repository.ProductionPlanRepository repo) {
        this.planRepo = repo;
    }

    /** 扣了多少 (给录入人看的回执)。 */
    public record HoldResult(int semiRows, int wipBatches, int finishedGoodsBatches) {
        public int total() {
            return semiRows + wipBatches + finishedGoodsBatches;
        }
    }

    /**
     * @param processOrder 偏离在第几道 (null = 不知道 ⇒ 同计划全扣, 旧口径)
     */
    public HoldResult holdForDeviation(String factoryId, String batchNumber, Long productionBatchId, String planId,
                                       Integer processOrder) {
        CcpDeviationScope.Scope scope = deviationScope.of(factoryId, planId, processOrder, productionBatchId, batchNumber);
        Set<String> batchNumbers = new LinkedHashSet<>();
        if (batchNumber != null && !batchNumber.isBlank()) {
            batchNumbers.add(batchNumber);
        }
        Set<Long> pbIds = new LinkedHashSet<>();
        if (productionBatchId != null) {
            pbIds.add(productionBatchId);
        }
        // 在制批次按它所在的道筛 (逐道录入的 CLK-W 一道一批); App 整计划批次 (推不出道) 留着, 它的半成品行下面按行上的道筛
        Set<Long> wipPbIds = new LinkedHashSet<>(pbIds);
        if (planId != null && !planId.isBlank()) {
            for (ProductionBatch pb : productionBatchRepo.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                    factoryId, planId)) {
                pbIds.add(pb.getId());
                if (pb.getBatchNumber() != null) {
                    batchNumbers.add(pb.getBatchNumber());
                }
                if (scope.covers(deviationScope.orderOfProductionBatch(factoryId, pb.getId()),
                        Set.of(pb.getId()), pb.getBatchNumber() == null ? Set.of() : Set.of(pb.getBatchNumber()))) {
                    wipPbIds.add(pb.getId());
                }
            }
        }

        // ── 半成品库行: 先只收集 id, 再加行锁读、锁内改 (审查中 8: 锁住之后不会有并发扣减插进来) ──
        Set<Long> semiIds = new LinkedHashSet<>();
        if (!pbIds.isEmpty()) {
            semiRepo.findByFactoryIdAndBatchIdInForHold(factoryId, pbIds).forEach(s -> semiIds.add(s.getId()));
            semiIds.addAll(semiRepo.findSemiIdsPostedByProductionBatches(factoryId, pbIds));
        }
        String anchorPrefix = planId == null || planId.isBlank()
                ? "#NO-ANCHOR#" : com.cretas.aims.service.wip.ClerkSemiAnchors.current(planId, "");
        // 哨兵值不能用 NUL 字符: PostgreSQL 文本里不允许 NUL 字节
        semiRepo.findByFactoryIdAndBatchNoOrAnchorPrefixForHold(factoryId,
                        batchNumbers.isEmpty() ? Set.of("#NO-BATCH#") : batchNumbers,
                        com.cretas.aims.util.SqlLikeEscaper.escape(anchorPrefix))
                .stream().filter(s -> batchNumbers.contains(s.getIntermediateBatchNo())
                        || isCurrentPlanAnchor(factoryId, planId, s))
                .forEach(s -> semiIds.add(s.getId()));
        if (planId != null && !planId.isBlank()
                && com.cretas.aims.service.wip.ClerkSemiAnchors.legacyOwnedSolelyBy(planRepo, factoryId, planId)) {
            semiRepo.findExactLegacyAnchorsForHold(factoryId, "CLK-SEMI-" + head8(planId) + "-")
                    .stream().filter(s -> isOwnedAnchor(factoryId, planId, s))
                    .forEach(s -> semiIds.add(s.getId()));
        }
        semiIds.remove(null);
        // App 半成品行按产品码跨批次累加, 行上 batchId 只是建行批次 ⇒ 出事批次入过账的行也算「这一批」的。
        // 「只扣出事这一批」档下出事批次可能只靠批号认出 (偏离没写生产批次 id): 用 Affected 认出的本批 (+血缘下游) 生产批次去查
        // (QC-F4-QUARANTINE-WH-1202 / F1 审查 F-1: 以前只拿 productionBatchId 查, 只有批号时别的批次建、出事批也入过账的行漏扣)
        Set<Long> ownBatchIds = new LinkedHashSet<>();
        if (productionBatchId != null) {
            ownBatchIds.add(productionBatchId);
        }
        if (scope.affected() != null) {
            ownBatchIds.addAll(scope.affected().productionBatchIds());
        }
        Set<Long> postedByOwnBatch = ownBatchIds.isEmpty() ? Set.of()
                : new java.util.HashSet<>(semiRepo.findSemiIdsPostedByProductionBatches(factoryId, ownBatchIds));
        int semiHeld = 0;
        for (SemiFinishedInventory s : semiIds.isEmpty() ? List.<SemiFinishedInventory>of()
                : semiRepo.lockForDeviationHold(factoryId, semiIds)) {
            Set<Long> rowBatchIds = new LinkedHashSet<>();
            if (s.getBatchId() != null) {
                rowBatchIds.add(s.getBatchId());
            }
            if (postedByOwnBatch.contains(s.getId())) {
                rowBatchIds.addAll(ownBatchIds);
            }
            Set<String> rowNos = s.getIntermediateBatchNo() == null ? Set.of() : Set.of(s.getIntermediateBatchNo());
            if (!scope.covers(s.getProcessOrder(), rowBatchIds, rowNos)) {
                continue;   // 更早的道 / 同一道的别的批次: 偏离之前就产出了, 不扣
            }
            if (holdWholeBalance(s)) {
                semiRepo.save(s);
                semiHeld++;
            }
        }

        // ── 在制批次: 该计划全部生产批次 (含 CLERK_WIP) 物化出来的, 只动 AVAILABLE ──
        int wipHeld = 0;
        if (!wipPbIds.isEmpty()) {
            for (MaterialBatch mb : materialBatchRepo.lockWipBatchesForDeviationHold(
                    factoryId, wipPbIds.stream().map(String::valueOf).toList())) {
                if (mb.getStatus() == MaterialBatchStatus.AVAILABLE) {
                    MaterialBatchHoldService.hold(mb);   // 记下扣留前状态 (M5), 放行时还原; 也让缺料不把它算成新供应 (M3)
                    materialBatchRepo.save(mb);
                    wipHeld++;
                }
            }
        }

        // ── 成品批次: 批号命中或同一计划, 只动 AVAILABLE (整条链的终点 ⇒ 不分道, 工序序传 null) ──
        // 归不归管仍问同一个判据: 只有工厂选了「只扣出事这一批」且分不出工序时, 才按批号 / 血缘排除别的批次的成品
        int fgHeld = 0;
        for (FinishedGoodsBatch fg : finishedGoodsRepo.lockForDeviationHold(factoryId,
                batchNumbers.isEmpty() ? Set.of("#NO-BATCH#") : batchNumbers,
                planId == null || planId.isBlank() ? Set.of("#NO-PLAN#") : Set.of(planId))) {
            if (!scope.covers(null, Set.of(), fg.getBatchNumber() == null ? Set.of() : Set.of(fg.getBatchNumber()),
                    fg.getId())) {
                continue;
            }
            if (FinishedGoodsBatch.Status.AVAILABLE.equals(fg.getStatus())) {
                fg.setStatus(FinishedGoodsBatch.Status.PENDING_INSPECTION);
                finishedGoodsRepo.save(fg);
                fgHeld++;
            }
        }
        HoldResult result = new HoldResult(semiHeld, wipHeld, fgHeld);
        log.warn("[CCP偏离扣留] factory={} batch={} pb={} plan={} 第{}道 下游{} → 半成品 {} / 在制 {} / 成品 {} 转待检",
                factoryId, batchNumber, productionBatchId, planId, processOrder, scope.downstream(),
                semiHeld, wipHeld, fgHeld);
        return result;
    }

    /**
     * 偏离归不到具体数量 ⇒ 整个余额转待检。已耗尽 / 余额为 0 / 已全额待检的行不动。
     * @return 是否改了这一行
     */
    static boolean holdWholeBalance(SemiFinishedInventory s) {
        if (s == null || !SemiFinishedInventory.Status.AVAILABLE.equals(s.getStatus())) {
            return false;
        }
        java.math.BigDecimal balance = s.computeBalance();
        if (balance.signum() <= 0) {
            return false;
        }
        java.math.BigDecimal pending = s.pendingInspectionQuantity();
        if (pending != null && pending.compareTo(balance) >= 0
                && s.getInspectionPendingQuantity() != null) {
            return false;
        }
        s.setInspectionStatus(SemiFinishedInventory.InspectionStatus.PENDING);
        s.setInspectionPendingQuantity(balance);
        return true;
    }

    private boolean isCurrentPlanAnchor(String factoryId, String planId, SemiFinishedInventory stock) {
        if (planId == null || !java.util.Objects.equals(stock.getIntermediateBatchNo(),
                com.cretas.aims.service.wip.ClerkSemiAnchors.current(planId, stock.getProductTypeId()))) {
            return false;
        }
        return isOwnedAnchor(factoryId, planId, stock);
    }

    private boolean isOwnedAnchor(String factoryId, String planId, SemiFinishedInventory stock) {
        if (planRepo == null) {
            throw new IllegalStateException("ProductionPlanRepository is required to resolve a clerk anchor");
        }
        var owner = com.cretas.aims.service.wip.ClerkSemiAnchors.owner(planRepo, factoryId, stock.getIntermediateBatchNo());
        if (!owner.resolved()) {
            throw new com.cretas.aims.exception.BusinessException(409, "半成品锚归属不明，无法执行 CCP 扣留");
        }
        return planId.equals(owner.planId());
    }

    private static String head8(String s) {
        return s.length() <= 8 ? s : s.substring(0, 8);
    }
}
