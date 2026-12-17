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
    void completionGuardIsRequiredForSpringInjection() throws Exception {
        var field = com.cretas.aims.service.impl.ProductionPlanServiceImpl.class.getDeclaredField("completionInspectionGuard");
        var annotation = field.getAnnotation(org.springframework.beans.factory.annotation.Autowired.class);
        assertNotNull(annotation);
        assertTrue(annotation.required());
    }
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
        var pending = new ProductionBatch(); pending.setId(9L);
        when(batches.findByFactoryIdAndProductionPlanId("A", "plan")).thenReturn(List.of(pending));
        when(thresholds.getString("A", ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND"))
                .thenReturn("REMIND");
        when(thresholds.getString("B", ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND"))
                .thenReturn("BLOCK");
        var warning = assertThrows(BusinessException.class, () -> guard.check("A", plan, false));
        assertEquals("COMPLETION_UNINSPECTED_CONFIRM_REQUIRED", warning.getErrorCode());
        assertEquals(List.of(9L), warning.getProductionBatchIds());
        assertFalse(guard.blocksAutomaticCompletion("A", plan));
        assertDoesNotThrow(() -> guard.check("A", plan, true));
        when(thresholds.getString("A", ThresholdKeys.PRODUCTION_COMPLETION_UNINSPECTED_MODE, "REMIND"))
                .thenReturn("BLOCK");
        var block = assertThrows(BusinessException.class, () -> guard.check("A", plan, true));
        assertEquals("COMPLETION_UNINSPECTED_BLOCKED", block.getErrorCode());
        assertTrue(guard.blocksAutomaticCompletion("A", plan));
        verify(thresholds, never()).getString(eq("B"), anyString(), anyString());
        var inspected = new ProductionBatch();
        inspected.setQualityStatus(QualityStatus.PASSED);
        when(batches.findByFactoryIdAndProductionPlanId("A", "plan")).thenReturn(List.of(inspected));
        assertDoesNotThrow(() -> guard.check("A", plan, false));
        product.setInspectionRequired(false);
        assertDoesNotThrow(() -> guard.check("A", plan, false));
    }

    @Test
    void emptyCancelledAndDeletedBatchesDoNotBlockInEitherMode() {
        var products = mock(ProductTypeRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var thresholds = mock(ThresholdResolverService.class);
        var guard = new CompletionInspectionGuard(products, batches, thresholds);
        var plan = new ProductionPlan(); plan.setId("p"); plan.setProductTypeId("sku");
        var product = new ProductType(); product.setInspectionRequired(true);
        when(products.findByIdAndFactoryId("sku", "F")).thenReturn(Optional.of(product));
        var cancelled = new ProductionBatch(); cancelled.setStatus(com.cretas.aims.entity.enums.ProductionBatchStatus.CANCELLED);
        var deleted = new ProductionBatch(); deleted.setDeletedAt(java.time.LocalDateTime.now());
        for (var mode : List.of("REMIND", "BLOCK")) {
            when(thresholds.getString(anyString(), anyString(), anyString())).thenReturn(mode);
            when(batches.findByFactoryIdAndProductionPlanId("F", "p")).thenReturn(List.of());
            assertDoesNotThrow(() -> guard.check("F", plan, false));
            when(batches.findByFactoryIdAndProductionPlanId("F", "p")).thenReturn(List.of(cancelled, deleted));
            assertDoesNotThrow(() -> guard.check("F", plan, false));
            assertFalse(guard.blocksAutomaticCompletion("F", plan));
        }
    }

    @Test
    void ongoingInspectionUsesAccurateWordingAndPolicyMatchesProductFlag() {
        var products = mock(ProductTypeRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var thresholds = mock(ThresholdResolverService.class);
        var guard = new CompletionInspectionGuard(products, batches, thresholds);
        var policy = new com.cretas.aims.service.quality.release.QcInspectionPolicy(products);
        var plan = new ProductionPlan(); plan.setId("p"); plan.setProductTypeId("sku");
        var product = new ProductType(); product.setName("产品");
        when(products.findByIdAndFactoryId("sku", "F")).thenReturn(Optional.of(product));
        var batch = new ProductionBatch(); batch.setId(5L);
        when(batches.findByFactoryIdAndProductionPlanId("F", "p")).thenReturn(List.of(batch));
        when(thresholds.getString(anyString(), anyString(), anyString())).thenReturn("REMIND");
        for (boolean required : List.of(false, true)) {
            product.setInspectionRequired(required);
            boolean held = policy.shouldHoldFinished("F", com.cretas.aims.service.quality.release.QcInspectionPolicy.OutputRef.ofProduct("sku"));
            assertEquals(required, held);
            if (!held) assertDoesNotThrow(() -> guard.check("F", plan, false));
            else for (var status : List.of(QualityStatus.INSPECTING, QualityStatus.NEEDS_REVIEW, QualityStatus.REWORK_REQUIRED, QualityStatus.REWORKING)) {
                batch.setQualityStatus(status);
                assertTrue(assertThrows(BusinessException.class, () -> guard.check("F", plan, false)).getMessage().contains("质检还没完成"));
            }
        }
        for (var localeAndText : java.util.Map.of("en-US", "not yet complete", "it-IT", "non è ancora completo", "zh-CN", "质检还没完成").entrySet()) {
            try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind(localeAndText.getKey())) {
                for (var mode : List.of("REMIND", "BLOCK")) {
                    when(thresholds.getString(anyString(), anyString(), anyString())).thenReturn(mode);
                    assertTrue(assertThrows(BusinessException.class, () -> guard.check("F", plan, false)).getMessage().contains(localeAndText.getValue()));
                }
            }
        }
    }
}
