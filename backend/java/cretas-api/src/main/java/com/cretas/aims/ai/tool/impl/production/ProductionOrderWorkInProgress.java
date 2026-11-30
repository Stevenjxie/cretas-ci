package com.cretas.aims.ai.tool.impl.production;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.repository.ProductionPlanRepository;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * In-progress production credited against the demand a subject can see (SEC-SURFACE R4).
 *
 * <p>One allocation rule for every scope: a batch whose source orders (production plan source orders
 * or the AI-recorded salesOrderId) are known is credited only against those orders' visible pending
 * quantity, capped per order; an unattributed batch counts when it was created inside the subject's
 * creator scope (full scope, creators == null, counts all of them as before). Work in progress that
 * supplies orders outside the visible demand is never subtracted from this subject's demand.</p>
 *
 * <p>B285-N1: the part of an attributed batch that exceeds its source orders' remaining visible demand is
 * the excess. By default (policy A) it is dropped. Only for full scope (creators == null) and only when the
 * resolved {@link ProductionWipOverflowPolicy} says so, the excess is counted like unattributed work in
 * progress and offsets other orders. A narrowed subject never gets it, whatever the switch says.</p>
 */
final class ProductionOrderWorkInProgress {
    static final Set<ProductionBatchStatus> ACTIVE = Set.of(
            ProductionBatchStatus.PLANNED,
            ProductionBatchStatus.PLANNING,
            ProductionBatchStatus.IN_PROGRESS,
            ProductionBatchStatus.PRODUCING,
            ProductionBatchStatus.PAUSED);

    private ProductionOrderWorkInProgress() {}

    /**
     * @param pendingByProduct productTypeId -> (visible orderId -> pending quantity)
     * @param creators null means full scope
     * @return productTypeId -> credited in-progress quantity within the subject's scope
     */
    static Credit credit(String factoryId, List<ProductionBatch> recent,
                         Map<String, Map<String, BigDecimal>> pendingByProduct,
                         List<Long> creators, ProductionPlanRepository plans, boolean overflowOffsetsOthers) {
        Map<String, BigDecimal> credited = new HashMap<>();
        Map<String, BigDecimal> excess = new HashMap<>();
        List<ProductionBatch> active = recent.stream()
                .filter(b -> b.getProductTypeId() != null && pendingByProduct.containsKey(b.getProductTypeId()))
                .filter(b -> b.getStatus() != null && ACTIVE.contains(b.getStatus()))
                .toList();
        Map<String, Set<String>> planSources = planSources(factoryId, active, plans);
        // Remaining capacity per visible order line, so attributed credit never exceeds that order's demand.
        Map<String, Map<String, BigDecimal>> capacity = new HashMap<>();
        pendingByProduct.forEach((product, orders) -> capacity.put(product, new HashMap<>(orders)));
        for (ProductionBatch b : active) {
            BigDecimal left = remaining(b);
            if (left.signum() <= 0) continue;
            String product = b.getProductTypeId();
            Set<String> sources = new TreeSet<>(planSources.getOrDefault(b.getProductionPlanId(), Set.of()));
            String recorded = recordedOrder(b);
            if (recorded != null) sources.add(recorded);
            if (sources.isEmpty()) {
                if (creators == null || b.getCreatedBy() != null && creators.contains(b.getCreatedBy())) {
                    credited.merge(product, left, BigDecimal::add);
                }
                continue;
            }
            Map<String, BigDecimal> orderCapacity = capacity.get(product);
            for (String order : sources) {
                BigDecimal cap = orderCapacity.get(order);
                if (cap == null || cap.signum() <= 0 || left.signum() <= 0) continue;
                BigDecimal take = left.min(cap);
                orderCapacity.put(order, cap.subtract(take));
                left = left.subtract(take);
                credited.merge(product, take, BigDecimal::add);
            }
            if (left.signum() > 0) {
                excess.merge(product, left, BigDecimal::add);
                // Overflow branch: full scope only, and only when the resolved policy allows it.
                if (creators == null && overflowOffsetsOthers) {
                    credited.merge(product, left, BigDecimal::add);
                }
            }
        }
        return new Credit(credited, excess);
    }

    /**
     * @param credited productTypeId -> in-progress quantity subtracted from the subject's demand
     * @param excess   productTypeId -> attributed in-progress quantity beyond its source orders' visible
     *                 remaining demand (reported for every policy; only meaningful to full scope callers)
     */
    record Credit(Map<String, BigDecimal> credited, Map<String, BigDecimal> excess) {
        boolean hasExcess() {
            return excess.values().stream().anyMatch(v -> v.signum() > 0);
        }
    }

    private static Map<String, Set<String>> planSources(String factoryId, List<ProductionBatch> batches,
                                                        ProductionPlanRepository plans) {
        List<String> ids = batches.stream().map(ProductionBatch::getProductionPlanId)
                .filter(id -> id != null && !id.isBlank()).distinct().toList();
        Map<String, Set<String>> sources = new HashMap<>();
        if (ids.isEmpty()) return sources;
        for (ProductionPlan plan : plans.findByFactoryIdAndIdIn(factoryId, ids)) {
            if (!factoryId.equals(plan.getFactoryId())) continue;
            Set<String> orders = new TreeSet<>();
            if (plan.getSourceOrderId() != null && !plan.getSourceOrderId().isBlank()) {
                orders.add(plan.getSourceOrderId());
            }
            if (plan.getSourceOrderIds() != null) {
                plan.getSourceOrderIds().stream().filter(id -> id != null && !id.isBlank()).forEach(orders::add);
            }
            sources.put(plan.getId(), orders);
        }
        return sources;
    }

    private static String recordedOrder(ProductionBatch b) {
        return b.getAiInvocationMetadata() != null
                && b.getAiInvocationMetadata().get("salesOrderId") instanceof String id
                && !id.isBlank() ? id : null;
    }

    private static BigDecimal remaining(ProductionBatch b) {
        BigDecimal planned = b.getPlannedQuantity() != null ? b.getPlannedQuantity() : BigDecimal.ZERO;
        BigDecimal actual = b.getActualQuantity() != null ? b.getActualQuantity() : BigDecimal.ZERO;
        return planned.subtract(actual).max(BigDecimal.ZERO);
    }
}
