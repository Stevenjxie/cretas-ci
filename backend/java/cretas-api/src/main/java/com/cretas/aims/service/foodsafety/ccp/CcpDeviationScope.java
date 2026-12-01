package com.cretas.aims.service.foodsafety.ccp;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.foodsafety.HaccpMonitoringRecord;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.entity.workflow.WorkflowTaskPort;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.workflow.WorkflowTaskPortRepository;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.lineage.LineageEdgeRecorder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 缺口 13 —— 一条 CCP 偏离<b>管到哪儿</b>: 出事的这一批 + 工艺图上它的下游 (Steve 2026-11-03 裁定)。
 *
 * <p>以前是「同一生产计划的全部产出」: 卤煮那一道偏离, 连更早的修油道产出也被扣成待检 (prod 实测
 * F006 计划 58c806d3: 第 2 道偏离, 第 1 道的在制批次 23832 / 半成品行 386 一起被扣)。上游的料在出事之前就产出了,
 * 不受这次偏离影响。
 *
 * <h2>判据 ({@link Scope#covers})</h2>
 * <ul>
 *   <li>产出在偏离那一道<b>之后</b>、且工艺图上从那一道走得到 (无工艺图 = 后面各道都算) → 管;</li>
 *   <li>产出就在偏离那一道 → 只管<b>这一批</b> (同一生产批次或同一批号), 同一道的别的批次不管;</li>
 *   <li>产出在更早的道 → 不管;</li>
 *   <li>不知道偏离在哪一道 / 不知道产出在哪一道 → 管 (宁可多挡, 与旧口径一致)。</li>
 * </ul>
 * 成品批次没有工序序 (整条链的终点) ⇒ 同计划的一律算下游。
 *
 * <p>扣留 ({@code QcDeviationHold})、挡放行与入账扣待检 ({@link CcpOpenDeviationLookup}) 都用这一个判据,
 * ⛔ 不在别处再写一遍。
 *
 * <h2>分不出工序时 (QC-HOLD-SCOPE-CONFIG-1201, Steve 2026-12-01: 两种都做成工厂配置)</h2>
 * 计划没有工艺单行、或偏离没写第几道时, 上面的判据退回「管」(同计划全扣)。这一档由工厂开关
 * {@code quality.ccp_deviation.hold_scope} 决定 (唯一读取处 {@link FactoryDisciplinePolicy#ccpDeviationHoldScope}):
 * <ul>
 *   <li>{@code WHOLE_PLAN} (默认, = 原行为): 同计划全扣;</li>
 *   <li>{@code AFFECTED_BATCH_ONLY}: 只扣出事这一批及其血缘下游 ({@link Affected});
 *       同计划能证明来自别的批次 (批次 id / 批号 / 别的批次的血缘下游) 的不扣, 来历不明的照扣;
 *       认不出出事的是计划里哪一批 (只有计划、批号对不上任何生产批次) ⇒ 仍整计划扣。</li>
 * </ul>
 * 有工艺单行且知道第几道时与开关无关, 行为不变。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CcpDeviationScope {

    /** 血缘下游最多走多少个节点; 超过 ⇒ 不敢断言「别的批次」, 按整计划扣。 */
    static final int LINEAGE_NODE_LIMIT = 5000;

    private final ProductionBatchRepository productionBatchRepo;
    private final WorkProcessTaskRepository taskRepo;
    private final WorkflowTaskPortRepository portRepo;
    private final ProcessSheetRowRepository sheetRowRepo;

    /** 工厂开关。required=false: 不注入 (旧单测) = 默认 WHOLE_PLAN, 即原行为。 */
    @Autowired(required = false)
    private FactoryDisciplinePolicy policy;

    /** 血缘边。required=false: 不注入时只扣出事这一批算不出下游 ⇒ 按整计划扣 (多扣不漏扣)。 */
    @Autowired(required = false)
    private BatchLineageEdgeRepository lineageRepo;

    public void setPolicy(FactoryDisciplinePolicy policy) {
        this.policy = policy;
    }

    public void setLineageRepo(BatchLineageEdgeRepository lineageRepo) {
        this.lineageRepo = lineageRepo;
    }

    /**
     * 「只扣出事这一批」档下, 出事这一批及其血缘下游 / 同计划别的批次及其血缘下游。
     * 产出先认「是出事这一批的」(管), 再认「能证明是别的批次的」(不管), 都认不出 = 来历不明 (管)。
     */
    public record Affected(Set<Long> productionBatchIds, Set<String> batchNumbers, Set<String> stockIds,
                           Set<Long> otherProductionBatchIds, Set<String> otherBatchNumbers,
                           Set<String> otherStockIds) {

        boolean covers(Collection<Long> itemBatchIds, Collection<String> itemBatchNos, String itemStockId) {
            if (intersects(itemBatchIds, productionBatchIds) || intersects(itemBatchNos, batchNumbers)
                    || (itemStockId != null && stockIds.contains(itemStockId))) {
                return true;
            }
            boolean provablyOther = intersects(itemBatchIds, otherProductionBatchIds)
                    || intersects(itemBatchNos, otherBatchNumbers)
                    || (itemStockId != null && otherStockIds.contains(itemStockId));
            return !provablyOther;
        }

        private static <T> boolean intersects(Collection<T> item, Set<T> set) {
            if (item == null || set.isEmpty()) {
                return false;
            }
            for (T t : item) {
                if (t != null && set.contains(t)) {
                    return true;
                }
            }
            return false;
        }
    }

    /**
     * 一条偏离的管辖范围。
     *
     * @param order      偏离在第几道; null = 不知道 ⇒ 全计划 (旧口径)
     * @param downstream 工艺图上从那一道走得到的更后的道; null = 无工艺图 ⇒ 后面各道都算
     * @param affected   非 null = 本厂选了「只扣出事这一批」且分不出工序 ⇒ 只按它判, 不看工序序
     */
    public record Scope(Integer order, Set<Integer> downstream, Long productionBatchId, String batchNumber,
                        Affected affected) {

        public static final Scope WHOLE_PLAN = new Scope(null, null, null, null);

        public Scope(Integer order, Set<Integer> downstream, Long productionBatchId, String batchNumber) {
            this(order, downstream, productionBatchId, batchNumber, null);
        }

        /** 某一笔产出 (在第 itemOrder 道, 属于这些生产批次 / 批号) 归不归这条偏离管。 */
        public boolean covers(Integer itemOrder, Collection<Long> itemBatchIds, Collection<String> itemBatchNos) {
            return covers(itemOrder, itemBatchIds, itemBatchNos, null);
        }

        /**
         * 同上, 另带库存批 id (成品批 / 在制库存批): 「只扣出事这一批」档按血缘认它是谁的下游。
         * 其余档位不看它。
         */
        public boolean covers(Integer itemOrder, Collection<Long> itemBatchIds, Collection<String> itemBatchNos,
                              String itemStockId) {
            if (affected != null) {
                return affected.covers(itemBatchIds, itemBatchNos, itemStockId);
            }
            if (order == null || itemOrder == null) {
                return true;
            }
            if (itemOrder > order) {
                return downstream == null || downstream.contains(itemOrder);
            }
            if (itemOrder.equals(order)) {
                return (productionBatchId != null && itemBatchIds != null && itemBatchIds.contains(productionBatchId))
                        || (batchNumber != null && itemBatchNos != null && itemBatchNos.contains(batchNumber));
            }
            return false;
        }
    }

    public Scope of(String factoryId, HaccpMonitoringRecord r) {
        return of(factoryId, r.getProductionPlanId(), r.getProcessOrder(), r.getProductionBatchId(), r.getBatchNumber());
    }

    public Scope of(String factoryId, String planId, Integer order, Long productionBatchId, String batchNumber) {
        if (holdScope(factoryId) == FactoryDisciplinePolicy.CcpDeviationHoldScope.AFFECTED_BATCH_ONLY
                && planId != null && !planId.isBlank()
                && (order == null || !planHasSheetRows(factoryId, planId))) {
            Affected affected = affectedOnly(factoryId, planId, productionBatchId, batchNumber);
            if (affected != null) {
                return new Scope(order, null, productionBatchId, batchNumber, affected);
            }
        }
        if (order == null) {
            return Scope.WHOLE_PLAN;
        }
        return new Scope(order, downstreamOrders(factoryId, planId, order), productionBatchId, batchNumber);
    }

    private FactoryDisciplinePolicy.CcpDeviationHoldScope holdScope(String factoryId) {
        return policy == null ? FactoryDisciplinePolicy.DEFAULT_CCP_DEVIATION_HOLD_SCOPE
                : policy.ccpDeviationHoldScope(factoryId);
    }

    /** 计划有没有工艺单行 (逐道录入)。有 ⇒ 知道第几道的偏离照旧按工序 + 工艺图判, 与开关无关。 */
    boolean planHasSheetRows(String factoryId, String planId) {
        return !sheetRowRepo.findByFactoryIdAndPlanId(factoryId, planId).isEmpty();
    }

    /**
     * 「只扣出事这一批」: 出事这一批 (偏离上的生产批次, 或批号对上的本计划生产批次) + 血缘下游;
     * 同计划别的生产批次 + 它们的血缘下游 (去掉也在出事批下游里的) 是「能证明不是」的。
     *
     * @return null = 认不出出事的是本计划哪一批 / 血缘缺仓储 / 下游超限 ⇒ 调用方按原口径 (整计划) 扣
     */
    Affected affectedOnly(String factoryId, String planId, Long productionBatchId, String batchNumber) {
        if (lineageRepo == null) {
            log.warn("[CCP偏离范围] 血缘仓储未注入, 只扣出事这一批算不出下游, 按整计划扣: factory={} plan={}",
                    factoryId, planId);
            return null;
        }
        Set<Long> ownIds = new HashSet<>();
        Set<String> ownNos = new HashSet<>();
        Set<Long> otherIds = new HashSet<>();
        Set<String> otherNos = new HashSet<>();
        String no = batchNumber == null || batchNumber.isBlank() ? null : batchNumber.trim();
        for (ProductionBatch pb : productionBatchRepo.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                factoryId, planId)) {
            boolean own = (productionBatchId != null && productionBatchId.equals(pb.getId()))
                    || (no != null && no.equals(pb.getBatchNumber()));
            (own ? ownIds : otherIds).add(pb.getId());
            if (pb.getBatchNumber() != null && !pb.getBatchNumber().isBlank()) {
                (own ? ownNos : otherNos).add(pb.getBatchNumber());
            }
        }
        if (ownIds.isEmpty()) {
            log.warn("[CCP偏离范围] 认不出出事的是计划里哪一批, 按整计划扣: factory={} plan={} pb={} batch={}",
                    factoryId, planId, productionBatchId, batchNumber);
            return null;
        }
        if (no != null) {
            ownNos.add(no);
        }
        Set<String> ownStock = new HashSet<>();
        if (!downstream(factoryId, ownIds, ownIds, ownStock)) {
            return null;
        }
        Set<String> otherStock = new HashSet<>();
        Set<Long> otherReach = new HashSet<>(otherIds);
        if (!downstream(factoryId, otherIds, otherReach, otherStock)) {
            return null;
        }
        otherReach.removeAll(ownIds);
        otherNos.removeAll(ownNos);
        otherStock.removeAll(ownStock);
        return new Affected(Set.copyOf(ownIds), Set.copyOf(ownNos), Set.copyOf(ownStock),
                Set.copyOf(otherReach), Set.copyOf(otherNos), Set.copyOf(otherStock));
    }

    /**
     * 从这些生产批次顺血缘边往下走 (本厂), 走到的生产批次进 pbOut, 库存批 (在制 / 成品) 进 stockOut。
     * @return false = 超过 {@link #LINEAGE_NODE_LIMIT}
     */
    private boolean downstream(String factoryId, Set<Long> start, Set<Long> pbOut, Set<String> stockOut) {
        Set<String> seen = new HashSet<>();
        Map<String, String> frontier = new LinkedHashMap<>();   // id -> type
        for (Long id : new java.util.ArrayList<>(start)) {
            frontier.put(String.valueOf(id), LineageEdgeRecorder.NODE_PRODUCTION_BATCH);
        }
        while (!frontier.isEmpty()) {
            Map<String, String> next = new LinkedHashMap<>();
            for (BatchLineageEdge e : lineageRepo.findByFactoryIdAndSourceIdIn(factoryId, frontier.keySet())) {
                if (!Objects.equals(frontier.get(e.getSourceId()), e.getSourceType())
                        || !seen.add(e.getTargetType() + ":" + e.getTargetId())) {
                    continue;
                }
                if (seen.size() > LINEAGE_NODE_LIMIT) {
                    log.warn("[CCP偏离范围] 血缘下游超过 {} 个节点, 按整计划扣: factory={}", LINEAGE_NODE_LIMIT, factoryId);
                    return false;
                }
                switch (e.getTargetType()) {
                    case LineageEdgeRecorder.NODE_PRODUCTION_BATCH -> {
                        try {
                            pbOut.add(Long.valueOf(e.getTargetId()));
                        } catch (NumberFormatException ignored) {
                            continue;
                        }
                    }
                    case LineageEdgeRecorder.NODE_MATERIAL_BATCH, LineageEdgeRecorder.NODE_FINISHED_BATCH ->
                            stockOut.add(e.getTargetId());
                    default -> {
                        continue;   // 出货记录等非库存节点: 不再往下
                    }
                }
                next.put(e.getTargetId(), e.getTargetType());
            }
            frontier = next;
        }
        return true;
    }

    /**
     * 工艺图上从第 {@code order} 道 (经产出料 → 投入料) 走得到的更后的道。
     * 计划没有工艺图 / 图里没有这一道 → null (调用方按「后面各道都算」)。
     */
    Set<Integer> downstreamOrders(String factoryId, String planId, int order) {
        if (planId == null || planId.isBlank()) {
            return null;
        }
        Map<Long, List<WorkProcessTask>> tasksByInstance = new LinkedHashMap<>();
        for (ProductionBatch pb : productionBatchRepo.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                factoryId, planId)) {
            for (WorkProcessTask t : taskRepo.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(
                    factoryId, pb.getId())) {
                if (t.getWorkflowInstanceId() != null) {
                    tasksByInstance.computeIfAbsent(t.getWorkflowInstanceId(), k -> new java.util.ArrayList<>()).add(t);
                }
            }
        }
        Set<Integer> out = new TreeSet<>();
        boolean found = false;
        for (Map.Entry<Long, List<WorkProcessTask>> e : tasksByInstance.entrySet()) {
            List<WorkflowTaskPort> ports = portRepo.findByFactoryIdAndWorkflowInstanceId(factoryId, e.getKey());
            Map<Long, Integer> orderOf = new HashMap<>();
            e.getValue().forEach(t -> orderOf.put(t.getId(), t.getProcessOrder()));
            Map<Long, Set<String>> outputsOf = new HashMap<>();
            Map<String, Set<Long>> consumersOf = new HashMap<>();
            for (WorkflowTaskPort p : ports) {
                if (p.getTaskId() == null || p.getMaterialNodeId() == null || !orderOf.containsKey(p.getTaskId())) {
                    continue;
                }
                if (p.getDirection() == WorkflowTaskPort.Direction.OUTPUT) {
                    outputsOf.computeIfAbsent(p.getTaskId(), k -> new HashSet<>()).add(p.getMaterialNodeId());
                } else if (p.getDirection() == WorkflowTaskPort.Direction.INPUT) {
                    consumersOf.computeIfAbsent(p.getMaterialNodeId(), k -> new HashSet<>()).add(p.getTaskId());
                }
            }
            Deque<Long> frontier = new ArrayDeque<>();
            orderOf.forEach((id, o) -> {
                if (Objects.equals(o, order) && outputsOf.containsKey(id)) {
                    frontier.add(id);
                }
            });
            if (frontier.isEmpty()) {
                continue;
            }
            found = true;
            Set<Long> seen = new HashSet<>(frontier);
            while (!frontier.isEmpty()) {
                Long t = frontier.poll();
                Integer from = orderOf.get(t);
                for (String m : outputsOf.getOrDefault(t, Set.of())) {
                    for (Long c : consumersOf.getOrDefault(m, Set.of())) {
                        Integer to = orderOf.get(c);
                        // 只往后走: 回投 (返工) 边指回更早的道, 不让它把上游也算进来
                        if (to == null || from == null || to <= from || !seen.add(c)) {
                            continue;
                        }
                        out.add(to);
                        frontier.add(c);
                    }
                }
            }
        }
        return found ? out : null;
    }

    /** 生产批次的产出在第几道: 逐道录入的在制批次 (CLERK_WIP) 看它那一行录入; 其它 (App 整计划批次) → null。 */
    public Integer orderOfProductionBatch(String factoryId, Long productionBatchId) {
        if (productionBatchId == null) {
            return null;
        }
        return sheetRowRepo.findByFactoryIdAndBatchId(factoryId, productionBatchId).stream()
                .map(ProcessSheetRow::getProcessOrder)
                .filter(Objects::nonNull)
                .min(Integer::compare)
                .orElse(null);
    }
}
