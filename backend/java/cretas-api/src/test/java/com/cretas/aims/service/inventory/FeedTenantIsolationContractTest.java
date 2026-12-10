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
import java.util.List;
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

    @Test void finishedGoodsDeductionAndCostUseSameMassUnit() {
        var service = new FinishedGoodsFeedServiceImpl(finished, families, adjustments, products,
                transferItems, transfers, ownership);
        var row = new FinishedGoodsBatch(); row.setProductTypeId("sku"); row.setUnit("g");
        row.setProducedQuantity(new BigDecimal("1000")); row.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        when(finished.findByFactoryIdAndBatchNumber("A", "batch")).thenReturn(Optional.of(row));
        when(finished.findByFactoryIdAndBatchNumberForUpdate("A", "batch")).thenReturn(Optional.of(row));
        assertThat(service.resolveFeedQtyInSourceUnit("A", "batch", new BigDecimal("0.5"))).isEqualByComparingTo("500");
        assertThat(service.consumeForFeedStrict("A", IntermediateOwnershipGuard.Owner.COMPANY,
                "batch", new BigDecimal("0.5"), "kg")).isEqualByComparingTo("500");
        assertThat(row.getProducedQuantity()).isEqualByComparingTo("500");
    }

    @Test void finishedGoodsDeductionRejectsMissingOrUnknownUnit() {
        var service = new FinishedGoodsFeedServiceImpl(finished, families, adjustments, products,
                transferItems, transfers, ownership);
        var row = new FinishedGoodsBatch(); row.setProducedQuantity(new BigDecimal("50"));
        row.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        when(finished.findByFactoryIdAndBatchNumberForUpdate("A", "batch")).thenReturn(Optional.of(row));
        assertThatThrownBy(() -> service.consumeForFeedStrict("A", IntermediateOwnershipGuard.Owner.COMPANY,
                "batch", BigDecimal.ONE, "kg")).hasMessageContaining("未配置").hasMessageContaining("batch");
        row.setUnit("unknown");
        assertThatThrownBy(() -> service.consumeForFeedStrict("A", IntermediateOwnershipGuard.Owner.COMPANY,
                "batch", BigDecimal.ONE, "unknown")).hasMessageContaining("未配置");
        assertThat(row.getProducedQuantity()).isEqualByComparingTo("50");
        verify(finished, never()).save(any());
    }

    @Test void recordedBoxWeightDoesNotProveTrayWeight() {
        var service = new FinishedGoodsFeedServiceImpl(finished, families, adjustments, products,
                transferItems, transfers, ownership);
        var product = new ProductType(); product.setUnit("盒"); product.setGramsPerUnit(new BigDecimal("250"));
        when(products.findByIdAndFactoryId("sku", "A")).thenReturn(Optional.of(product));
        var fg = new FinishedGoodsBatch(); fg.setProductTypeId("sku"); fg.setUnit("托盘");
        when(finished.findByFactoryIdAndBatchNumber("A", "batch")).thenReturn(Optional.of(fg));
        assertThat(service.resolveFeedQtyInSourceUnit("A", "batch", new BigDecimal("2.5"))).isNull();
        var semi = SemiFinishedInventory.builder().factoryId("A").productTypeId("sku").unit("托盘").build();
        when(wip.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("A", "batch"))
                .thenReturn(Optional.of(semi));
        assertThat(wipService.resolveSemiFeedQtyInSourceUnit("A", "batch", new BigDecimal("2.5"))).isNull();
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

    @Test void legacyReversalRequiresExactNativeQuantityForNonKgStock() {
        var row = SemiFinishedInventory.builder().factoryId("A").productTypeId("sku").unit("g")
                .producedQuantity(new BigDecimal("5000")).consumedQuantity(new BigDecimal("2000"))
                .availableQuantity(new BigDecimal("3000")).status(SemiFinishedInventory.Status.AVAILABLE).build();
        when(wip.findForUpdateByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("A", "batch"))
                .thenReturn(Optional.of(row));
        assertThatThrownBy(() -> wipService.restoreClerkSemiStrict("A", "batch", BigDecimal.ONE, "legacy", 1L))
                .isInstanceOfSatisfying(com.cretas.aims.exception.BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(409);
                    assertThat(error.getErrorCode()).isEqualTo("SFI_REVERSE_SNAPSHOT_REQUIRED");
                    assertThat(error.getMessage()).contains("缺少当时的单位换算记录").doesNotContain("batch");
                    assertThat(error.getActionHint()).contains("管理员");
                });
        assertThat(row.getConsumedQuantity()).isEqualByComparingTo("2000");
        verify(wip, never()).save(any());
        when(transactions.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        wipService.restoreClerkSemiExact("A", "batch", new BigDecimal("3"), "exact", 1L);
        assertThat(row.getConsumedQuantity()).isEqualByComparingTo("1997");
    }

    @Test void finishedGoodsListDoesNotExposeForeignProductWeight() {
        var service = new FinishedGoodsFeedServiceImpl(finished, families, adjustments, products,
                transferItems, transfers, ownership);
        var row = new FinishedGoodsBatch(); row.setProductTypeId("foreign-sku"); row.setUnit("盒");
        row.setProducedQuantity(BigDecimal.TEN); row.setBatchNumber("batch");
        var foreign = new ProductType(); foreign.setId("foreign-sku"); foreign.setFactoryId("B");
        foreign.setName("Foreign product"); foreign.setGramsPerUnit(new BigDecimal("200"));
        when(finished.findAvailableForFeedByFactory("A")).thenReturn(List.of(row));
        lenient().when(products.findByIdIn(anyCollection())).thenReturn(List.of(foreign));
        when(products.findByFactoryIdAndIdIn(eq("A"), anyCollection())).thenReturn(List.of());
        assertThat(service.listAvailableForFeed("A", null).get(0).getGramsPerUnit()).isNull();
        verify(products, never()).findByIdIn(anyCollection());
    }

    @Test void semiFinishedListDoesNotExposeForeignProductWeight() {
        var row = SemiFinishedInventory.builder().factoryId("A").productTypeId("foreign-sku").intermediateBatchNo("batch")
                .unit("盒").producedQuantity(BigDecimal.TEN).consumedQuantity(BigDecimal.ZERO)
                .availableQuantity(BigDecimal.TEN).status(SemiFinishedInventory.Status.AVAILABLE).build();
        var foreign = new ProductType(); foreign.setId("foreign-sku"); foreign.setFactoryId("B");
        foreign.setName("Foreign product"); foreign.setGramsPerUnit(new BigDecimal("200"));
        when(wip.findByFactoryIdForWeightView("A")).thenReturn(List.of(row));
        lenient().when(products.findByIdIn(anyCollection())).thenReturn(List.of(foreign));
        when(products.findByFactoryIdAndIdIn(eq("A"), anyCollection())).thenReturn(List.of());
        assertThat(wipService.listWipByFactory("A").get(0).getProductTypeName()).isNull();
        verify(products, never()).findByIdIn(anyCollection());
    }
}
