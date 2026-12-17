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
        if (plan.getProductTypeId() == null || !products.findByIdAndFactoryId(plan.getProductTypeId(), factoryId)
                .map(p -> Boolean.TRUE.equals(p.getInspectionRequired())).orElse(false)) return;
        var linked = batches.findByFactoryIdAndProductionPlanId(factoryId, plan.getId());
        if (!linked.isEmpty() && linked.stream().allMatch(b -> {
            var status = b.getQualityStatus();
            return status != null && (status.isFinalized() || status.isPassed()
                    || status == com.cretas.aims.entity.enums.QualityStatus.FAILED);
        })) return;
        String mode = thresholds.getString(factoryId, ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND");
        if ("BLOCK".equalsIgnoreCase(mode == null ? "" : mode.trim())) {
            throw new BusinessException(409, ErrorMessages.text("productionPlan.uninspectedBlock"))
                    .withCode("COMPLETION_UNINSPECTED_BLOCKED")
                    .withHint(ErrorMessages.text("productionPlan.uninspectedBlockHint"));
        }
        if (!confirmed) {
            throw new BusinessException(409, ErrorMessages.text("productionPlan.uninspectedConfirm"))
                    .withCode("COMPLETION_UNINSPECTED_CONFIRM_REQUIRED")
                    .withHint(ErrorMessages.text("productionPlan.uninspectedConfirmHint"));
        }
    }
}
