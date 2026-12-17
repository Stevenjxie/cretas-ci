package com.cretas.aims.service.production;

import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.QualityStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CompletionInspectionGuardContractTest {
    @Test
    void defaultRemindAndFactoryScopedBlock() {
        var products = mock(ProductTypeRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var thresholds = mock(ThresholdResolverService.class);
        var guard = new CompletionInspectionGuard(products, batches, thresholds);
        var plan = new ProductionPlan();
        plan.setId("plan");
        plan.setProductTypeId("product");
        var product = new ProductType();
        product.setInspectionRequired(true);
        when(products.findByIdAndFactoryId("product", "A")).thenReturn(Optional.of(product));
        when(thresholds.getString("A", ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND"))
                .thenReturn("REMIND");
        when(thresholds.getString("B", ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND"))
                .thenReturn("BLOCK");
        var warning = assertThrows(BusinessException.class, () -> guard.check("A", plan, false));
        assertEquals("COMPLETION_UNINSPECTED_CONFIRM_REQUIRED", warning.getErrorCode());
        assertDoesNotThrow(() -> guard.check("A", plan, true));
        when(thresholds.getString("A", ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND"))
                .thenReturn("BLOCK");
        var block = assertThrows(BusinessException.class, () -> guard.check("A", plan, true));
        assertEquals("COMPLETION_UNINSPECTED_BLOCKED", block.getErrorCode());
        verify(thresholds, never()).getString(eq("B"), anyString(), anyString());
        var inspected = new ProductionBatch();
        inspected.setQualityStatus(QualityStatus.PASSED);
        when(batches.findByFactoryIdAndProductionPlanId("A", "plan")).thenReturn(List.of(inspected));
        assertDoesNotThrow(() -> guard.check("A", plan, false));
        product.setInspectionRequired(false);
        assertDoesNotThrow(() -> guard.check("A", plan, false));
    }
}
