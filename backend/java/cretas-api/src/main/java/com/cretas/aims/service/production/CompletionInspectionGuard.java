package com.cretas.aims.service.production;

import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.i18n.ErrorMessages;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class CompletionInspectionGuard {
    private final ProductTypeRepository products;
    private final ProductionBatchRepository batches;
    private final ThresholdResolverService thresholds;

    public void check(String factoryId, ProductionPlan plan, boolean confirmed) {
        if (plan.getProductTypeId() == null) return;
        var product = products.findByIdAndFactoryId(plan.getProductTypeId(), factoryId).orElse(null);
        if (product == null || !Boolean.TRUE.equals(product.getInspectionRequired())) return;
        var linked = batches.findByFactoryIdAndProductionPlanId(factoryId, plan.getId()).stream()
                .filter(b -> b.getDeletedAt() == null && b.getStatus() != com.cretas.aims.entity.enums.ProductionBatchStatus.CANCELLED)
                .toList();
        if (linked.isEmpty() || linked.stream().allMatch(b -> {
            var status = b.getQualityStatus();
            return status != null && (status.isFinalized() || status.isPassed()
                    || status == com.cretas.aims.entity.enums.QualityStatus.FAILED);
        })) return;
        var ids = linked.stream().map(b -> b.getId()).filter(java.util.Objects::nonNull).sorted().toList();
        boolean inProgress = linked.stream().anyMatch(b -> java.util.EnumSet.of(
                com.cretas.aims.entity.enums.QualityStatus.INSPECTING,
                com.cretas.aims.entity.enums.QualityStatus.NEEDS_REVIEW,
                com.cretas.aims.entity.enums.QualityStatus.REWORK_REQUIRED,
                com.cretas.aims.entity.enums.QualityStatus.REWORKING).contains(b.getQualityStatus()));
        String mode = thresholds.getString(factoryId, ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND");
        var waiting = java.util.List.of(java.util.Map.of("productTypeId", plan.getProductTypeId(),
                "name", product.getName() == null ? plan.getProductTypeId() : product.getName()));
        if ("BLOCK".equalsIgnoreCase(mode == null ? "" : mode.trim())) {
            String key = inProgress ? "productionPlan.inspectionIncompleteBlock" : "productionPlan.uninspectedBlock";
            String message = ErrorMessages.text(key, "products", waiting.get(0).get("name"));
            throw new BusinessException(409, message)
                    .withCode("COMPLETION_UNINSPECTED_BLOCKED")
                    .withUninspectedProducts(waiting)
                    .withProductionBatchIds(ids)
                    .withHint(ErrorMessages.text("productionPlan.uninspectedBlockHint"));
        }
        if (!confirmed) {
            String key = inProgress ? "productionPlan.inspectionIncompleteConfirm" : "productionPlan.uninspectedConfirm";
            String message = ErrorMessages.text(key, "products", waiting.get(0).get("name"));
            throw new BusinessException(409, message)
                    .withCode("COMPLETION_UNINSPECTED_CONFIRM_REQUIRED")
                    .withUninspectedProducts(waiting)
                    .withProductionBatchIds(ids)
                    .withHint(ErrorMessages.text("productionPlan.uninspectedConfirmHint"));
        }
    }

    public boolean blocksAutomaticCompletion(String factoryId, ProductionPlan plan) {
        String mode = thresholds.getString(factoryId, ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND");
        if (!"BLOCK".equalsIgnoreCase(mode == null ? "" : mode.trim())) return false;
        try {
            check(factoryId, plan, true);
            return false;
        } catch (BusinessException e) {
            if ("COMPLETION_UNINSPECTED_BLOCKED".equals(e.getErrorCode())) return true;
            throw e;
        }
    }
}
