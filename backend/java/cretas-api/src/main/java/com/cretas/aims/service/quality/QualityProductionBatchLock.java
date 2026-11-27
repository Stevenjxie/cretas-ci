package com.cretas.aims.service.quality;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.ProductionBatchRepository;
import jakarta.persistence.EntityManager;

import java.util.Objects;
import java.util.Optional;

final class QualityProductionBatchLock {
    private QualityProductionBatchLock() { }

    /** Match plan release: production batch IDs in order, followed by finished goods IDs. */
    static Optional<ProductionBatch> lock(ProductionBatchRepository batches, EntityManager em,
                                          String factoryId, Long batchId) {
        var existing = batches.findByIdAndFactoryId(batchId, factoryId);
        if (existing.isEmpty()) return existing;
        var batch = existing.get();
        String planId = batch.getProductionPlanId();
        if (planId == null || planId.isBlank()) {
            var locked = batches.findByIdAndFactoryIdForUpdate(batchId, factoryId);
            locked.ifPresent(row -> refreshPlan(em, row, planId));
            return locked;
        }
        if (!batches.lockAllIdsInPlan(factoryId, planId).contains(batchId)) {
            throw planChanged();
        }
        refreshPlan(em, batch, planId);
        return existing;
    }

    private static void refreshPlan(EntityManager em, ProductionBatch batch, String planId) {
        em.refresh(batch);
        if (!Objects.equals(planId, batch.getProductionPlanId())) {
            throw planChanged();
        }
    }

    private static BusinessException planChanged() {
        return new BusinessException(409, ErrorMessages.text("quality.batchPlanChanged"))
                .withCode("QUALITY_BATCH_PLAN_CHANGED")
                .withHint(ErrorMessages.text("quality.batchPlanChangedHint"));
    }
}
