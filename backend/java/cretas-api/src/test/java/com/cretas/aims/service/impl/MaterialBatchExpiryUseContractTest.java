package com.cretas.aims.service.impl;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.mapper.MaterialBatchMapper;
import com.cretas.aims.repository.*;
import com.cretas.aims.service.FuturePlanMatchingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.util.InventoryExpiry;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MaterialBatchExpiryUseContractTest {
    @Test
    void serviceEntriesUseShanghaiEndOfExpiryDay() {
        LocalDate expiry = LocalDate.of(2026, 12, 17);
        Instant before = Instant.parse("2026-12-17T15:59:59.999999999Z");
        Instant after = before.plusNanos(1);
        for (int route = 0; route < 4; route++) {
            runRoute(route, expiry, before, false);
            runRoute(route, expiry, after, true);
            runRoute(route, expiry.minusDays(1), before, true);
        }
    }

    private void runRoute(int route, LocalDate expiry, Instant instant, boolean rejected) {
        MaterialBatchRepository batches = mock(MaterialBatchRepository.class);
        ProductionPlanBatchUsageRepository usages = mock(ProductionPlanBatchUsageRepository.class);
        MaterialBatchServiceImpl service = new MaterialBatchServiceImpl(batches,
                mock(MaterialBatchAdjustmentRepository.class), mock(RawMaterialTypeRepository.class),
                mock(MaterialBatchMapper.class), mock(MaterialConsumptionRepository.class), usages,
                mock(ExcelUtil.class), mock(FuturePlanMatchingService.class));
        ReflectionTestUtils.setField(service, "inventoryLowStockEventPublisher", mock(InventoryLowStockEventPublisher.class));
        MaterialBatch batch = new MaterialBatch();
        batch.setId("B"); batch.setFactoryId("F"); batch.setBatchNumber("B");
        batch.setStatus(MaterialBatchStatus.AVAILABLE); batch.setExpireDate(expiry);
        batch.setReceiptQuantity(new BigDecimal("10")); batch.setUsedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(new BigDecimal("2"));
        when(batches.findById("B")).thenReturn(Optional.of(batch));
        when(batches.findByIdAndFactoryId("B", "F")).thenReturn(Optional.of(batch));
        Runnable action = switch (route) {
            case 0 -> () -> service.reserveBatchMaterial("F", "B", BigDecimal.ONE, null);
            case 1 -> () -> service.consumeBatchMaterial("F", "B", BigDecimal.ONE, null, 1L);
            case 2 -> () -> service.useBatchQuantity("F", "B", BigDecimal.ONE);
            default -> () -> service.useBatchMaterial("F", "B", BigDecimal.ONE, null, 1L);
        };
        try (MockedStatic<InventoryExpiry> clock = mockStatic(InventoryExpiry.class, CALLS_REAL_METHODS)) {
            clock.when(InventoryExpiry::today).thenReturn(instant.atZone(InventoryExpiry.BUSINESS_ZONE).toLocalDate());
            if (rejected) {
                BusinessException ex = assertThrows(BusinessException.class, action::run, "route " + route);
                assertEquals(409, ex.getCode());
                assertEquals(BigDecimal.ZERO, batch.getUsedQuantity());
                assertEquals(new BigDecimal("2"), batch.getReservedQuantity());
                verify(batches, never()).save(batch);
            } else {
                action.run();
                verify(batches).save(batch);
            }
        }
    }
}
