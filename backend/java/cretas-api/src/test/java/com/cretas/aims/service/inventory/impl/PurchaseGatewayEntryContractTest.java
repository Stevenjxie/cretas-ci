package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.dto.inventory.CreatePurchaseOrderRequest;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.service.material.MaterialReferenceWriteGuard;
import com.cretas.aims.service.unit.CanonicalUnit;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.UnitConversionResult;
import com.cretas.aims.service.unit.UnitConversionStatus;
import com.cretas.aims.service.unit.UnitNormalizationResult;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PurchaseGatewayEntryContractTest {
    @Mock PurchaseOrderRepository orders;
    @Mock PurchaseOrderItemRepository items;
    @Mock SupplierRepository suppliers;
    @Mock RawMaterialTypeRepository materials;
    @Mock MaterialReferenceWriteGuard guard;
    @Mock UnitContractService units;

    @Test void createOrderReportsMissingConversionWithoutSavingLines() {
        var service = new PurchaseServiceImpl(orders, items, null, suppliers, materials,
                null, null, null, null, null, guard);
        ReflectionTestUtils.setField(service, "unitContractService", units);
        when(units.normalize(eq("A"), anyString())).thenAnswer(invocation -> {
            String value = invocation.getArgument(1);
            return new UnitNormalizationResult(value, value, new CanonicalUnit(value, null, value, BigDecimal.ONE, value, 4));
        });
        when(units.convert(eq(BigDecimal.ONE), any())).thenReturn(new UnitConversionResult(
                UnitConversionStatus.PRODUCT_CONVERSION_MISSING, null, "case", "kg", List.of(), null, null, null));
        var material = new RawMaterialType(); material.setId("material"); material.setFactoryId("A");
        material.setName("Flour"); material.setUnit("kg");
        when(materials.findByIdAndFactoryId("material", "A")).thenReturn(Optional.of(material));
        when(orders.countByFactoryIdAndDate(anyString(), any())).thenReturn(0L);
        when(orders.save(any(PurchaseOrder.class))).thenAnswer(invocation -> {
            PurchaseOrder order = invocation.getArgument(0); order.setId("po"); return order;
        });
        var line = new CreatePurchaseOrderRequest.PurchaseOrderItemDTO();
        line.setMaterialTypeId("material"); line.setMaterialName("Flour"); line.setQuantity(BigDecimal.ONE);
        line.setUnit("case"); line.setQuantityUnit("case"); line.setPriceUnit("kg");
        var request = new CreatePurchaseOrderRequest(); request.setOrderDate(LocalDate.of(2026, 1, 1));
        request.setItems(List.of(line));
        assertThatThrownBy(() -> service.createPurchaseOrder("A", request, 1L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("Flour")
                .hasMessageContaining("case").hasMessageContaining("kg").hasMessageContaining("未配置");
        verify(items, never()).saveAll(any());
        verify(materials, never()).findById("material");
    }
}
