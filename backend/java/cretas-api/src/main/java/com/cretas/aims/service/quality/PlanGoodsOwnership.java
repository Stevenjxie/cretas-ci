package com.cretas.aims.service.quality;

import com.cretas.aims.dto.quality.FactoryRecallDTO.MatchBasis;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.SupportedLocale;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.repository.ProductionBatchRepository.RecallProducer;
import com.cretas.aims.service.lineage.LineageEdgeRecorder;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 成品属于计划里哪个生产批次 (Owner 2026-11-09 裁定) —— 计划级放行 ({@link QualityDispositionInventoryService})
 * 和质检放行 ({@code QcReleaseService}) 共用这一份判据, 不各写一份 (形态 D)。
 */
public final class PlanGoodsOwnership {

    private PlanGoodsOwnership() {
    }

    /**
     * 成品归属 (Owner 2026-11-09): 先用血缘边 PRODUCTION_TO_FINISHED; 边不全 (有的成品有边、有的没有) 或指向计划外
     * 算分不清; 一条边都没有时, 批号相同或计划只有一批算确定。⛔ 不按 SKU、不按时间先后猜。
     *
     * @return outsidePlan != null: 有边指向本计划以外的生产批次 (无论要不要区分都不放);
     *         unknown != null: 有成品分不清归属 (只在需要区分时才挡)
     */
    public static Ownership attribute(BatchLineageEdgeRepository batchLineageEdgeRepository, String factoryId,
                                      List<FinishedGoodsBatch> goods, List<ProductionBatch> planBatches) {
        return attribute(batchLineageEdgeRepository, factoryId, goods, planBatches, SupportedLocale.DEFAULT);
    }

    public static Ownership attribute(BatchLineageEdgeRepository batchLineageEdgeRepository, String factoryId,
                                      List<FinishedGoodsBatch> goods, List<ProductionBatch> planBatches,
                                      String language) {
        if (batchLineageEdgeRepository == null) {
            throw new IllegalStateException("血缘边仓储未注入，无法判断成品属于哪个生产批次");
        }
        Map<String, FinishedGoodsBatch> byId = new LinkedHashMap<>();
        goods.forEach(fg -> byId.put(fg.getId(), fg));
        Set<Long> planIds = new HashSet<>();
        planBatches.forEach(b -> planIds.add(b.getId()));
        Map<String, Set<Long>> edges = new HashMap<>();
        String outsidePlan = null;
        for (BatchLineageEdge edge : batchLineageEdgeRepository.findByFactoryIdAndTargetIdIn(factoryId, byId.keySet())) {
            if (!isProductionOutput(edge) || !byId.containsKey(edge.getTargetId())) {
                continue;
            }
            Long source = LineageEdgeRecorder.NODE_PRODUCTION_BATCH.equals(edge.getSourceType())
                    ? parseLong(edge.getSourceId()) : null;
            if (source == null || !planIds.contains(source)) {
                outsidePlan = ErrorMessages.textIn(language, "reportReversal.goodsLineageOutside",
                        "batch", String.valueOf(byId.get(edge.getTargetId()).getBatchNumber()));
                continue;
            }
            edges.computeIfAbsent(edge.getTargetId(), k -> new LinkedHashSet<>()).add(source);
        }
        Map<String, Set<Long>> owners = new HashMap<>();
        String unknown = null;
        for (FinishedGoodsBatch fg : goods) {
            Set<Long> fromEdges = edges.get(fg.getId());
            if (fromEdges != null) {
                owners.put(fg.getId(), fromEdges);
            } else if (!edges.isEmpty()) {
                unknown = ErrorMessages.textIn(language, "reportReversal.goodsLineageIncomplete",
                        "batch", String.valueOf(fg.getBatchNumber()));
            } else if (planBatches.size() == 1) {
                owners.put(fg.getId(), idSet(planBatches.get(0)));
            } else {
                ProductionBatch sameNumber = planBatches.stream()
                        .filter(b -> b.getBatchNumber() != null && b.getBatchNumber().equals(fg.getBatchNumber()))
                        .findFirst().orElse(null);
                if (sameNumber != null) {
                    owners.put(fg.getId(), idSet(sameNumber));
                } else {
                    unknown = ErrorMessages.textIn(language, "reportReversal.goodsLineageUnmatched",
                        "batch", String.valueOf(fg.getBatchNumber()));
                }
            }
        }
        return new Ownership(owners, unknown, outsidePlan);
    }

    static boolean isProductionOutput(BatchLineageEdge edge) {
        return LineageEdgeRecorder.EDGE_PRODUCTION_TO_FINISHED.equals(edge.getEdgeType())
                && LineageEdgeRecorder.NODE_FINISHED_BATCH.equals(edge.getTargetType());
    }

    /**
     * Recall projects one producer's relationship to each lot, including uncertain and shared
     * evidence. Shared lots can be displayed as a whole, but their quantity cannot be attributed
     * to one producer. Release callers continue to use the plan-wide `attribute` contract.
     */
    static RecallOwnership forRecall(ProductionBatch batch, FinishedGoodsBatch fg,
                                      List<BatchLineageEdge> incoming, List<RecallProducer> identities,
                                      boolean planHasProductionEvidence) {
        Set<String> producers = incoming.stream().filter(PlanGoodsOwnership::isProductionOutput)
                .filter(edge -> LineageEdgeRecorder.NODE_PRODUCTION_BATCH.equals(edge.getSourceType()))
                .map(BatchLineageEdge::getSourceId).collect(Collectors.toSet());
        boolean otherOrigin = incoming.stream().anyMatch(edge -> !isProductionOutput(edge)
                || !LineageEdgeRecorder.NODE_PRODUCTION_BATCH.equals(edge.getSourceType()));
        String plan = batch.getProductionPlanId();
        boolean inPlan = plan != null && !plan.isBlank() && plan.equals(fg.getProductionPlanId());
        boolean planAgrees = plan == null || fg.getProductionPlanId() == null || inPlan;
        boolean sameSku = batch.getProductTypeId() != null && !batch.getProductTypeId().isBlank()
                && batch.getProductTypeId().equals(fg.getProductTypeId());
        boolean sameNumber = batch.getBatchNumber().equals(fg.getBatchNumber());
        if (producers.contains(batch.getId().toString())) {
            if (producers.size() == 1 && planAgrees && !otherOrigin) return confirmed(MatchBasis.LINEAGE);
            return new RecallOwnership(MatchBasis.SHARED_LINEAGE,
                    RecallMessages.text("lot.shared"));
        }
        if (!producers.isEmpty()) {
            return sameNumber ? uncertain(RecallMessages.text("lot.numberConflict")) : null;
        }
        if (!sameSku || (!sameNumber && !inPlan)) return null;
        if (otherOrigin) return uncertain(RecallMessages.text("lot.otherSource"));
        if (identities.stream().anyMatch(p -> !Objects.equals(p.getId(), batch.getId())
                && fg.getBatchNumber().equals(p.getBatchNumber()))) return null;
        if (sameNumber && planAgrees) return confirmed(MatchBasis.BATCH_NUMBER);
        if (!inPlan) return null;
        if (planHasProductionEvidence) return uncertain(RecallMessages.text("lot.linkMissing"));
        List<RecallProducer> planProducers = identities.stream().filter(p -> plan.equals(p.getPlanId())).toList();
        if (planProducers.size() == 1 && planProducers.get(0).getEligible()
                && Objects.equals(planProducers.get(0).getId(), batch.getId())) {
            return confirmed(MatchBasis.UNIQUE_PLAN);
        }
        return uncertain(RecallMessages.text("lot.planAmbiguous"));
    }

    private static RecallOwnership confirmed(MatchBasis basis) {
        return new RecallOwnership(basis, null);
    }

    private static RecallOwnership uncertain(String reason) {
        return new RecallOwnership(MatchBasis.CANDIDATE, reason);
    }

    record RecallOwnership(MatchBasis basis, String reason) { }

    private static Set<Long> idSet(ProductionBatch batch) {
        return batch.getId() == null ? Set.of() : Set.of(batch.getId());
    }

    private static Long parseLong(String value) {
        try {
            return value == null ? null : Long.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public record Ownership(Map<String, Set<Long>> byGoods, String unknown, String outsidePlan) {
        public Set<Long> of(FinishedGoodsBatch fg) {
            return byGoods.getOrDefault(fg.getId(), Set.of());
        }
    }
}
