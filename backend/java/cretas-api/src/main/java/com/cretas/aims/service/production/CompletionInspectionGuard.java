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
        var linked = batches.findByFactoryIdAndProductionPlanId(factoryId, plan.getId());
        if (!linked.isEmpty() && linked.stream().allMatch(b -> {
            var status = b.getQualityStatus();
            return status != null && (status.isFinalized() || status.isPassed()
                    || status == com.cretas.aims.entity.enums.QualityStatus.FAILED);
        })) return;
        String mode = thresholds.getString(factoryId, ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND");
        var waiting = java.util.List.of(java.util.Map.of("productTypeId", plan.getProductTypeId(),
                "name", product.getName() == null ? plan.getProductTypeId() : product.getName()));
        if ("BLOCK".equalsIgnoreCase(mode == null ? "" : mode.trim())) {
            throw new BusinessException(409, ErrorMessages.text("productionPlan.uninspectedBlock", "products", waiting.get(0).get("name")))
                    .withCode("COMPLETION_UNINSPECTED_BLOCKED")
                    .withUninspectedProducts(waiting)
                    .withHint(ErrorMessages.text("productionPlan.uninspectedBlockHint"));
        }
        if (!confirmed) {
            throw new BusinessException(409, ErrorMessages.text("productionPlan.uninspectedConfirm", "products", waiting.get(0).get("name")))
                    .withCode("COMPLETION_UNINSPECTED_CONFIRM_REQUIRED")
                    .withUninspectedProducts(waiting)
                    .withHint(ErrorMessages.text("productionPlan.uninspectedConfirmHint"));
        }
    }
}
