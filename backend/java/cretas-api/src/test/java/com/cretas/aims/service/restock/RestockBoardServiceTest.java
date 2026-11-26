package com.cretas.aims.service.restock;

import com.cretas.aims.entity.MaterialProductConversion;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.repository.ConversionRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.ProductDemandProjection;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.service.restock.dto.RestockBoardDTO;
import com.cretas.aims.service.restock.dto.RestockHorizonDTO;
import com.cretas.aims.service.restock.dto.RestockHorizonProductRow;
import com.cretas.aims.service.restock.dto.RestockRow;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import com.cretas.aims.util.InventoryExpiry;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.cretas.aims.entity.factory.WarehouseCodes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("RestockBoardService")
class RestockBoardServiceTest {

    private static final String FACTORY_ID = "F006";
    private static final String BOX_UNIT = "\u76d2";
    private static final LocalDate JUNE_1 = LocalDate.of(2026, 6, 1);
    private static final LocalDate JUNE_2 = LocalDate.of(2026, 6, 2);
    private static final LocalDate JUNE_3 = LocalDate.of(2026, 6, 3);

    @Mock SalesOrderItemRepository salesOrderItemRepository;
    @Mock FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    @Mock com.cretas.aims.service.factory.WarehouseResolver warehouseResolver;
    @Mock SemiFinishedInventoryRepository semiFinishedInventoryRepository;
    @Mock ProductionPlanRepository productionPlanRepository;
    @Mock ProductTypeRepository productTypeRepository;
    @Mock ConversionRepository conversionRepository;
    @Mock MaterialBatchRepository materialBatchRepository;
    @InjectMocks RestockBoardService service;

    @Test
    @DisplayName("single-day board keeps original shortfall calculation")
    void singleDayShortfall() {
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_3), anyCollection()))
                .thenReturn(List.of(demand("PT-BEEF", "beef shank", BOX_UNIT, BOX_UNIT, "1473")));
        when(productTypeRepository.findById("PT-BEEF")).thenReturn(Optional.of(productType("200", "1.0")));
        when(finishedGoodsBatchRepository.findAvailableBatchesFefoAllWarehousesExcluding(FACTORY_ID, "PT-BEEF", WarehouseCodes.WH_RD))
                .thenReturn(List.of(boxBatch("1000")));
        when(semiFinishedInventoryRepository.sumAvailableByProduct(FACTORY_ID, "PT-BEEF")).thenReturn(BigDecimal.ZERO);
        when(productionPlanRepository.sumPlannedQuantityByProductAndStatuses(eq(FACTORY_ID), eq("PT-BEEF"), anyCollection()))
                .thenReturn(new BigDecimal("100"));

        RestockBoardDTO board = service.getRestockBoard(FACTORY_ID, JUNE_3);
        RestockRow row = board.getRows().get(0);

        assertEquals(0, new BigDecimal("373").compareTo(row.getShortfallQty()));
        assertEquals("SHORTFALL", row.getStatus());
        assertEquals(1, board.getSummary().getShortfallProducts());
    }

    @Test
    @DisplayName("WIP is converted with gramsPerUnit and wipToFgYield")
    void wipConversion() {
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_3), anyCollection()))
                .thenReturn(List.of(demand("PT-TONGUE", "pork tongue", BOX_UNIT, BOX_UNIT, "2000")));
        when(productTypeRepository.findById("PT-TONGUE")).thenReturn(Optional.of(productType("120", "0.9")));
        when(finishedGoodsBatchRepository.findAvailableBatchesFefoAllWarehousesExcluding(FACTORY_ID, "PT-TONGUE", WarehouseCodes.WH_RD))
                .thenReturn(List.of());
        when(semiFinishedInventoryRepository.sumAvailableByProduct(FACTORY_ID, "PT-TONGUE"))
                .thenReturn(new BigDecimal("150"));
        when(productionPlanRepository.sumPlannedQuantityByProductAndStatuses(eq(FACTORY_ID), eq("PT-TONGUE"), anyCollection()))
                .thenReturn(BigDecimal.ZERO);

        RestockRow row = service.getRestockBoard(FACTORY_ID, JUNE_3).getRows().get(0);

        assertEquals(0, new BigDecimal("1125.00").compareTo(row.getWipEstimatedQty()));
        assertTrue(row.isWipIsEstimated());
    }

    @Test
    @DisplayName("missing gramsPerUnit does not silently estimate WIP")
    void missingGramsWarning() {
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_3), anyCollection()))
                .thenReturn(List.of(demand("PT-X", "x", BOX_UNIT, BOX_UNIT, "100")));
        when(productTypeRepository.findById("PT-X")).thenReturn(Optional.of(productType(null, null)));
        when(finishedGoodsBatchRepository.findAvailableBatchesFefoAllWarehousesExcluding(FACTORY_ID, "PT-X", WarehouseCodes.WH_RD))
                .thenReturn(List.of());
        when(semiFinishedInventoryRepository.sumAvailableByProduct(FACTORY_ID, "PT-X"))
                .thenReturn(new BigDecimal("50"));
        when(productionPlanRepository.sumPlannedQuantityByProductAndStatuses(eq(FACTORY_ID), eq("PT-X"), anyCollection()))
                .thenReturn(BigDecimal.ZERO);

        RestockRow row = service.getRestockBoard(FACTORY_ID, JUNE_3).getRows().get(0);

        assertNull(row.getWipEstimatedQty());
        assertNotNull(row.getConversionWarning());
        assertTrue(row.getConversionWarning().contains("规格克重"));
    }

    @Test
    @DisplayName("horizon deducts daily demand in date order and keeps raw material estimate separate")
    void horizonDeductsAcrossDays() {
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_1), anyCollection()))
                .thenReturn(List.of(demand("PT-BEEF", "beef shank", BOX_UNIT, BOX_UNIT, "1912")));
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_2), anyCollection()))
                .thenReturn(List.of(demand("PT-BEEF", "beef shank", BOX_UNIT, BOX_UNIT, "159")));
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_3), anyCollection()))
                .thenReturn(List.of(demand("PT-BEEF", "beef shank", BOX_UNIT, BOX_UNIT, "1473")));
        when(productTypeRepository.findById("PT-BEEF")).thenReturn(Optional.of(productType("200", "0.8")));
        when(finishedGoodsBatchRepository.findAvailableBatchesFefoAllWarehousesExcluding(FACTORY_ID, "PT-BEEF", WarehouseCodes.WH_RD))
                .thenReturn(List.of(boxBatch("1000")));
        when(semiFinishedInventoryRepository.sumAvailableByProduct(FACTORY_ID, "PT-BEEF"))
                .thenReturn(new BigDecimal("100"));
        when(productionPlanRepository.sumPlannedQuantityByProductAndStatuses(eq(FACTORY_ID), eq("PT-BEEF"), anyCollection()))
                .thenReturn(new BigDecimal("500"));
        when(conversionRepository.findByFactoryIdAndProductTypeId(FACTORY_ID, "PT-BEEF"))
                .thenReturn(List.of(conversion("MAT-BEEF", "beef raw", "kg", "2.0")));
        when(materialBatchRepository.sumAvailableQuantityByMaterialType(FACTORY_ID, "MAT-BEEF"))
                .thenReturn(new BigDecimal("100"));

        RestockHorizonDTO horizon = service.getRestockHorizon(FACTORY_ID, JUNE_1, JUNE_3);
        RestockHorizonProductRow row = horizon.getRows().get(0);

        assertEquals(3, horizon.getDates().size());
        assertEquals(0, new BigDecimal("3544").compareTo(row.getTotalDemandQty()));
        assertEquals(0, new BigDecimal("400.00").compareTo(row.getWipEstimatedQty()));
        assertEquals(0, new BigDecimal("200.0").compareTo(row.getRawEstimatedFgQty()));
        assertEquals(0, new BigDecimal("1900.00").compareTo(row.getStartingCoverQty()));
        assertEquals(0, new BigDecimal("1644.00").compareTo(row.getEndingShortfallQty()));
        assertEquals("SHORTFALL", row.getDays().get(2).getStatus());
    }

    @Test
    @DisplayName("horizon warns instead of choosing a random active conversion")
    void horizonWarnsOnMultipleActiveConversions() {
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_1), anyCollection()))
                .thenReturn(List.of(demand("PT-BEEF", "beef shank", BOX_UNIT, BOX_UNIT, "100")));
        when(productTypeRepository.findById("PT-BEEF")).thenReturn(Optional.of(productType("200", "0.8")));
        when(finishedGoodsBatchRepository.findAvailableBatchesFefoAllWarehousesExcluding(FACTORY_ID, "PT-BEEF", WarehouseCodes.WH_RD))
                .thenReturn(List.of());
        when(semiFinishedInventoryRepository.sumAvailableByProduct(FACTORY_ID, "PT-BEEF"))
                .thenReturn(BigDecimal.ZERO);
        when(productionPlanRepository.sumPlannedQuantityByProductAndStatuses(eq(FACTORY_ID), eq("PT-BEEF"), anyCollection()))
                .thenReturn(BigDecimal.ZERO);
        when(conversionRepository.findByFactoryIdAndProductTypeId(FACTORY_ID, "PT-BEEF"))
                .thenReturn(List.of(
                        conversion("MAT-BEEF-1", "beef raw 1", "kg", "2.0"),
                        conversion("MAT-BEEF-2", "beef raw 2", "kg", "1.5")));

        RestockHorizonProductRow row = service.getRestockHorizon(FACTORY_ID, JUNE_1, JUNE_1).getRows().get(0);

        assertNull(row.getRawEstimatedFgQty());
        assertNotNull(row.getConversionWarning());
        assertTrue(row.getConversionWarning().contains("多个启用"));
    }

    @Test
    @DisplayName("fgShippableQty 取发货认的全部仓、不含过期")
    void fgShippableQtyUsesShipmentWarehouses() {
        when(warehouseResolver.salesShipmentWarehouseIds(FACTORY_ID, null))
                .thenReturn(java.util.Set.of("wh-fg", "wh-log"));
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_1), anyCollection()))
                .thenReturn(List.of(demand("PT-BEEF", "beef shank", BOX_UNIT, BOX_UNIT, "1912")));
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_2), anyCollection()))
                .thenReturn(List.of(demand("PT-BEEF", "beef shank", BOX_UNIT, BOX_UNIT, "159")));
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_3), anyCollection()))
                .thenReturn(List.of(demand("PT-BEEF", "beef shank", BOX_UNIT, BOX_UNIT, "0")));
        when(productTypeRepository.findById("PT-BEEF")).thenReturn(Optional.of(productType("200", "1.0")));
        var expired = boxBatch("300");
        expired.setWarehouseId("wh-fg");
        expired.setExpireDate(InventoryExpiry.today().minusDays(1));
        var shippable = boxBatch("200");
        shippable.setWarehouseId("wh-log");
        shippable.setExpireDate(InventoryExpiry.today());
        when(finishedGoodsBatchRepository.findAvailableBatchesFefoAllWarehousesExcluding(
                FACTORY_ID, "PT-BEEF", WarehouseCodes.WH_RD)).thenReturn(List.of(expired, shippable));
        when(semiFinishedInventoryRepository.sumAvailableByProduct(FACTORY_ID, "PT-BEEF")).thenReturn(BigDecimal.ZERO);
        when(productionPlanRepository.sumPlannedQuantityByProductAndStatuses(eq(FACTORY_ID), eq("PT-BEEF"), anyCollection()))
                .thenReturn(BigDecimal.ZERO);
        when(conversionRepository.findByFactoryIdAndProductTypeId(FACTORY_ID, "PT-BEEF"))
                .thenReturn(List.of());

        RestockHorizonProductRow row = service.getRestockHorizon(FACTORY_ID, JUNE_1, JUNE_3).getRows().get(0);

        // fgAvailableQty counts all warehouses (WH-LOG + WH-WKS = 500)
        assertEquals(0, new BigDecimal("500").compareTo(row.getFgAvailableQty()),
                "fgAvailableQty should count all warehouses (WH-LOG + WH-WKS)");
        assertEquals(0, new BigDecimal("200").compareTo(row.getFgShippableQty()),
                "fgShippableQty must use the shipment warehouses and skip expired stock");
        // startingCoverQty uses fgAvailableQty (not shippable), so coverage formula is unchanged
        assertEquals(0, new BigDecimal("500").compareTo(row.getStartingCoverQty()),
                "startingCoverQty (coverage formula) must be unchanged — uses fgAvailableQty not fgShippableQty");
    }

    @Test
    @DisplayName("horizon rejects inverted date range")
    void horizonRejectsInvertedRange() {
        try {
            service.getRestockHorizon(FACTORY_ID, JUNE_3, JUNE_1);
        } catch (IllegalArgumentException ex) {
            assertTrue(ex.getMessage().contains("endDate"));
            return;
        }
        throw new AssertionError("expected IllegalArgumentException");
    }

    @ParameterizedTest
    @CsvSource({"kg,1000,3,false", "kg,,0,true", "盒,,3,false"})
    void countsOnlyConvertibleAvailableStock(String unit, String grams, String expected, boolean excluded) {
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_1), anyCollection()))
                .thenReturn(List.of(demand("PT-X", "Product", BOX_UNIT, BOX_UNIT, "2")));
        when(productTypeRepository.findById("PT-X")).thenReturn(Optional.of(productType(grams, null)));
        when(warehouseResolver.salesShipmentWarehouseIds(FACTORY_ID, null)).thenReturn(Set.of("fg"));
        var batch = new FinishedGoodsBatch();
        batch.setUnit(unit);
        batch.setWarehouseId("fg");
        batch.setProducedQuantity(new BigDecimal("5"));
        batch.setReservedQuantity(new BigDecimal("2"));
        when(finishedGoodsBatchRepository.findAvailableBatchesFefoAllWarehousesExcluding(
                FACTORY_ID, "PT-X", WarehouseCodes.WH_RD)).thenReturn(List.of(batch));

        RestockHorizonProductRow row = service.getRestockHorizon(FACTORY_ID, JUNE_1, JUNE_1).getRows().getFirst();

        assertEquals(0, new BigDecimal(expected).compareTo(row.getFgAvailableQty()), "成品");
        assertEquals(0, new BigDecimal(expected).compareTo(row.getFgShippableQty()), "可发现货");
        assertEquals(0, new BigDecimal(excluded ? "2" : "0").compareTo(row.getEndingShortfallQty()), "缺口");
        assertEquals(excluded, row.getConversionWarning().contains("未计入看板"));
    }

    @Test
    void sumsLegacyGramsAndDifferentCasesUsingTheirOwnPackagingSnapshots() {
        when(salesOrderItemRepository.sumDemandByProductForDeliveryDate(eq(FACTORY_ID), eq(JUNE_1), anyCollection()))
                .thenReturn(List.of(demand("PT-X", "Product", BOX_UNIT, BOX_UNIT, "15")));
        when(productTypeRepository.findById("PT-X")).thenReturn(Optional.of(productType("500", null)));
        when(warehouseResolver.salesShipmentWarehouseIds(FACTORY_ID, null)).thenReturn(Set.of("fg"));
        var grams = new FinishedGoodsBatch();
        grams.setWarehouseId("fg");
        grams.setUnit("克");
        grams.setProducedQuantity(new BigDecimal("1500"));
        grams.setSampleConsumedQuantity(new BigDecimal("500"));
        var smallerCase = caseBatch("4");
        var largerCase = caseBatch("8");
        var unknownCase = caseBatch(null);
        when(finishedGoodsBatchRepository.findAvailableBatchesFefoAllWarehousesExcluding(
                FACTORY_ID, "PT-X", WarehouseCodes.WH_RD))
                .thenReturn(List.of(grams, smallerCase, largerCase, unknownCase));

        var row = service.getRestockHorizon(FACTORY_ID, JUNE_1, JUNE_1).getRows().getFirst();
        assertEquals(0, new BigDecimal("14").compareTo(row.getFgAvailableQty()));
        assertEquals(0, new BigDecimal("14").compareTo(row.getFgShippableQty()));
        assertEquals(0, BigDecimal.ONE.compareTo(row.getEndingShortfallQty()));
        assertTrue(row.getConversionWarning().contains("有 1 个成品批次"));
    }

    private static FinishedGoodsBatch caseBatch(String boxesPerCase) {
        var batch = new FinishedGoodsBatch();
        batch.setUnit("箱");
        batch.setWarehouseId("fg");
        batch.setProducedQuantity(BigDecimal.ONE);
        batch.setPackagingUnit("箱");
        batch.setPackagingBaseUnit(BOX_UNIT);
        batch.setPackagingFactor(boxesPerCase == null ? null : new BigDecimal(boxesPerCase));
        return batch;
    }

    private static FinishedGoodsBatch boxBatch(String quantity) {
        var batch = new FinishedGoodsBatch();
        batch.setUnit(BOX_UNIT);
        batch.setProducedQuantity(new BigDecimal(quantity));
        return batch;
    }

    private ProductDemandProjection demand(
            String id,
            String name,
            String minUnit,
            String maxUnit,
            String quantity) {
        return new ProductDemandProjection() {
            @Override public String getProductTypeId() { return id; }
            @Override public String getProductName() { return name; }
            @Override public String getMinUnit() { return minUnit; }
            @Override public String getMaxUnit() { return maxUnit; }
            @Override public BigDecimal getDemand() { return new BigDecimal(quantity); }
        };
    }

    private ProductType productType(String gramsPerUnit, String wipToFgYield) {
        ProductType productType = new ProductType();
        productType.setGramsPerUnit(gramsPerUnit == null ? null : new BigDecimal(gramsPerUnit));
        productType.setWipToFgYield(wipToFgYield == null ? null : new BigDecimal(wipToFgYield));
        return productType;
    }

    private MaterialProductConversion conversion(
            String materialTypeId,
            String materialName,
            String materialUnit,
            String conversionRate) {
        RawMaterialType materialType = new RawMaterialType();
        materialType.setId(materialTypeId);
        materialType.setName(materialName);
        materialType.setUnit(materialUnit);

        MaterialProductConversion conversion = new MaterialProductConversion();
        conversion.setMaterialTypeId(materialTypeId);
        conversion.setMaterialType(materialType);
        conversion.setConversionRate(new BigDecimal(conversionRate));
        conversion.setIsActive(true);
        return conversion;
    }
}
