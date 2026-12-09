package com.cretas.aims.service.inventory;

import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsAdjustmentLogRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.InternalTransferRepository;
import com.cretas.aims.service.inventory.impl.FinishedGoodsFeedServiceImpl;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.service.wip.impl.WipInventoryServiceImpl;
import java.math.BigDecimal;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FeedTenantIsolationContractTest {
    @Mock ProductTypeRepository products;
    @Mock FinishedGoodsBatchRepository finished;
    @Mock FinishedGoodsAdjustmentLogRepository adjustments;
    @Mock ProductFamilyResolver families;
    @Mock InternalTransferItemRepository transferItems;
    @Mock InternalTransferRepository transfers;
    @Mock IntermediateOwnershipGuard ownership;
    @Mock SemiFinishedInventoryRepository wip;
    @Mock SemiFinishedInventoryTransactionRepository transactions;
    @InjectMocks WipInventoryServiceImpl wipService;

    @Test void finishedGoodsDoesNotUseAnotherFactoryProductWeight() {
        var service = new FinishedGoodsFeedServiceImpl(finished, families, adjustments, products,
                transferItems, transfers, ownership);
        var row = new FinishedGoodsBatch();
        row.setProductTypeId("sku"); row.setUnit("盒");
        var foreign = new ProductType(); foreign.setFactoryId("B"); foreign.setGramsPerUnit(new BigDecimal("200"));
        var local = new ProductType(); local.setFactoryId("A"); local.setUnit("盒"); local.setGramsPerUnit(new BigDecimal("250"));
        lenient().when(products.findById("sku")).thenReturn(Optional.of(foreign));
        when(finished.findByFactoryIdAndBatchNumber("A", "batch")).thenReturn(Optional.of(row));
        when(products.findByIdAndFactoryId("sku", "A")).thenReturn(Optional.of(local), Optional.empty());
        assertThat(service.resolveFeedQtyInSourceUnit("A", "batch", BigDecimal.ONE)).isEqualByComparingTo("4");
        assertThat(service.resolveFeedQtyInSourceUnit("A", "batch", BigDecimal.ONE)).isNull();
        verify(products, never()).findById("sku");
    }

    @Test void semiFinishedDoesNotUseAnotherFactoryProductWeight() {
        var row = SemiFinishedInventory.builder().factoryId("A").productTypeId("sku").unit("盒").build();
        var foreign = new ProductType(); foreign.setFactoryId("B"); foreign.setGramsPerUnit(new BigDecimal("200"));
        var local = new ProductType(); local.setFactoryId("A"); local.setUnit("盒"); local.setGramsPerUnit(new BigDecimal("250"));
        lenient().when(products.findById("sku")).thenReturn(Optional.of(foreign));
        when(wip.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("A", "batch"))
                .thenReturn(Optional.of(row));
        when(products.findByIdAndFactoryId("sku", "A")).thenReturn(Optional.of(local), Optional.empty());
        assertThat(wipService.resolveSemiFeedQtyInSourceUnit("A", "batch", BigDecimal.ONE)).isEqualByComparingTo("4");
        assertThat(wipService.resolveSemiFeedQtyInSourceUnit("A", "batch", BigDecimal.ONE)).isNull();
        verify(products, never()).findById("sku");
    }

    @Test void finishedGoodsCostReadConvertsMassAndRejectsUnknown() {
        var service = new FinishedGoodsFeedServiceImpl(finished, families, adjustments, products,
                transferItems, transfers, ownership);
        var row = new FinishedGoodsBatch(); row.setUnit("g");
        when(finished.findByFactoryIdAndBatchNumber("A", "batch")).thenReturn(Optional.of(row));
        assertThat(service.resolveFeedQtyInSourceUnit("A", "batch", BigDecimal.ONE)).isEqualByComparingTo("1000");
        row.setUnit("unknown");
        assertThat(service.resolveFeedQtyInSourceUnit("A", "batch", BigDecimal.ONE)).isNull();
    }

    @Test void semiFinishedRejectsUnknownAndConvertsMass() {
        var row = SemiFinishedInventory.builder().factoryId("A").productTypeId("sku").unit("g").build();
        when(wip.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("A", "batch"))
                .thenReturn(Optional.of(row));
        assertThat(wipService.resolveSemiFeedQtyInSourceUnit("A", "batch", BigDecimal.ONE)).isEqualByComparingTo("1000");
        row.setUnit("unknown");
        assertThat(wipService.resolveSemiFeedQtyInSourceUnit("A", "batch", BigDecimal.ONE)).isNull();
        when(wip.findForUpdateByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("A", "batch"))
                .thenReturn(Optional.of(row));
        assertThatThrownBy(() -> wipService.consumeClerkSemiStrict("A", IntermediateOwnershipGuard.Owner.COMPANY,
                "batch", BigDecimal.ONE)).hasMessageContaining("未配置").hasMessageContaining("batch");
        row.setUnit(null);
        assertThatThrownBy(() -> wipService.consumeClerkSemiStrict("A", IntermediateOwnershipGuard.Owner.COMPANY,
                "batch", BigDecimal.ONE)).hasMessageContaining("kg → 未配置");
        verify(wip, never()).save(any());
    }
}
