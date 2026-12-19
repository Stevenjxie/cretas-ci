package com.cretas.aims.service.orchestration;

import com.cretas.aims.dto.orchestration.LineItemMatch;
import com.cretas.aims.dto.orchestration.MaterialCheckResult;
import com.cretas.aims.dto.orchestration.StockCheckResult;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.event.SalesOrderFinanceApprovedEvent;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.QualityInspectionService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.production.SalesOrderPlanQuantityNormalizer;
import com.cretas.aims.service.sales.SalesDeliveryBatchAllocationService;
import com.cretas.aims.service.sales.SellableLineDomainResolver.SellableDomain;
import com.cretas.aims.service.sales.SellableLineDomainResolver;
import com.cretas.aims.service.unit.TestUnitContractFactory;

import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PackagingLineConsistencyContractTest {
    private static final String FACTORY = "F006";
    private static final String SO_ID = "SO-20261219-0777";
    private static final String PRODUCT_ID = "PT-CASE";

    @Mock private PlatformTransactionManager transactionManager;
    @Mock private InventoryMatchingService inventoryMatchingService;
    @Mock private BomExpansionService bomExpansionService;
    @Mock private ProcurementSuggestionService procurementSuggestionService;
    @Mock private ProductionPlanRepository productionPlanRepository;
    @Mock private ProductionBatchRepository productionBatchRepository;
    @Mock private FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    @Mock private ApplicationEventPublisher applicationEventPublisher;
    @Mock private QualityInspectionService qualityInspectionService;
    @Mock private BatchConsumptionService batchConsumptionService;
    @Mock private ProductTypeRepository productTypeRepository;
    @Mock private SalesOrderRepository salesOrderRepository;
    @Mock private SellableLineDomainResolver sellableLineDomainResolver;
    @Mock private ProductionPlanService productionPlanService;

    @InjectMocks
    private SupplyChainOrchestrator orchestrator;

    // Common snapshot contract only. The planner additionally resolves aliases (case/箱),
    // while inventory still requires exact unit names. B777 does not change allocation rules.
    @ParameterizedTest
    @CsvSource({
            "箱,   箱,   kg, 6,   kg,   24",
            "case, case, g,  500, g,    2000",
            "box,  box,  克, 2.5, 克,   10",
            "kg,   箱,   kg, 6,   kg,   4",
            "box,  case, kg, 6,   box,  4",
            "箱,   ,     kg, 6,   箱,   4",
            "箱,   箱,    ,  6,   箱,   4",
            "箱,   箱,   kg,  ,   箱,   4",
            "箱,   箱,   kg, 0,   箱,   4",
            "箱,   箱,   kg, -2,  箱,   4"
    })
    void matchingAndAutoPlanRoundTrip(String lineUnit, String packagingUnit, String baseUnit,
                                      BigDecimal factor, String expectedUnit, BigDecimal expectedQuantity) {
        var normalizer = new SalesOrderPlanQuantityNormalizer(TestUnitContractFactory.contract());
        ReflectionTestUtils.setField(orchestrator, "salesOrderPlanQuantityNormalizer", normalizer);

        SalesOrder order = orderWithLine(lineUnit, packagingUnit, baseUnit, factor);
        when(salesOrderRepository.findByIdAndFactoryIdForUpdate(SO_ID, FACTORY)).thenReturn(Optional.of(order));

        StockCheckResult result = matchWithoutStock(order);
        assertThat(result.getLineItems()).hasSize(1);
        LineItemMatch line = result.getLineItems().get(0);
        assertThat(line.getSalesOrderItemId()).isEqualTo("777");
        assertThat(line.getMatchingUnit()).isEqualTo(expectedUnit);
        assertThat(line.getRequiredQuantity()).isEqualByComparingTo(expectedQuantity);
        assertThat(line.getShortfallQuantity()).isEqualByComparingTo(expectedQuantity);

        // Pass the real match into finance approval with no stock to reserve.
        when(inventoryMatchingService.checkAvailability(eq(FACTORY), eq(SO_ID), anyMap())).thenReturn(result);
        when(inventoryMatchingService.reserveStock(eq(FACTORY), eq(SO_ID), any(), eq(PRODUCT_ID),
                any(BigDecimal.class), any())).thenReturn(BigDecimal.ZERO);

        when(sellableLineDomainResolver.resolve(FACTORY, PRODUCT_ID)).thenReturn(SellableDomain.FINISHED_GOOD);
        ProductType pt = new ProductType();
        pt.setId(PRODUCT_ID);
        pt.setUnit(expectedUnit);
        when(productTypeRepository.findByIdAndFactoryId(PRODUCT_ID, FACTORY)).thenReturn(Optional.of(pt));
        when(productionPlanRepository.saveAndFlush(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));

        when(bomExpansionService.reportPickableAvailability(eq(FACTORY), any()))
                .thenReturn(mock(MaterialCheckResult.class));

        orchestrator.onSalesOrderFinanceApproved(new SalesOrderFinanceApprovedEvent(this, FACTORY, SO_ID, 1309L));

        ArgumentCaptor<ProductionPlan> captor = ArgumentCaptor.forClass(ProductionPlan.class);
        // Positive control: the plan really was created, otherwise the display assertions mean nothing.
        verify(productionPlanRepository, times(1)).saveAndFlush(captor.capture());
        ProductionPlan plan = captor.getValue();
        assertThat(plan.getSourceOrderItemId()).isEqualTo("777");
        assertThat(plan.getPlannedUnit()).isEqualTo(expectedUnit);
        assertThat(plan.getPlannedQuantity()).isEqualByComparingTo(expectedQuantity);
        assertThat(plan.getSourceDisplayUnit()).isEqualTo(lineUnit);
        assertThat(plan.getSourceDisplayQuantity()).isEqualByComparingTo("4");
    }

    private SalesOrder orderWithLine(String lineUnit, String packagingUnit, String baseUnit, BigDecimal factor) {
        SalesOrderItem item = new SalesOrderItem();
        item.setId(777L);
        item.setProductTypeId(PRODUCT_ID);
        item.setQuantity(new BigDecimal("4"));
        item.setUnit(lineUnit);
        item.setPackagingUnit(packagingUnit);
        item.setPackagingBaseUnit(baseUnit);
        item.setPackagingFactor(factor);
        SalesOrder order = new SalesOrder();
        order.setId(SO_ID);
        order.setFactoryId(FACTORY);
        order.setProcessingMode(SalesProcessingMode.STANDARD_SALE);
        order.setMaterialSupplyMode(MaterialSupplyMode.FACTORY_SUPPLIED);
        order.getItems().add(item);
        return order;
    }

    private StockCheckResult matchWithoutStock(SalesOrder order) {
        when(salesOrderRepository.findById(SO_ID)).thenReturn(Optional.of(order));
        var matcher = new InventoryMatchingService(salesOrderRepository, finishedGoodsBatchRepository,
                mock(WarehouseResolver.class),
                mock(FgReservationLedgerService.class),
                mock(SalesDeliveryBatchAllocationService.class));
        return matcher.checkAvailability(FACTORY, SO_ID, Map.of());
    }

    // Characterize the existing alias boundary separately, without treating it as a round trip.
    @ParameterizedTest
    @CsvSource({"case, 箱", "箱, case"})
    void plannerResolvesAliasesWhileInventoryUsesLiteralUnits(String unit, String packagingUnit) {
        SalesOrder order = orderWithLine(unit, packagingUnit, "kg", new BigDecimal("6"));
        var normalizer = new SalesOrderPlanQuantityNormalizer(TestUnitContractFactory.contract());
        assertThat(normalizer.isSoldInPackagingUnit(FACTORY, order.getItems().get(0))).isTrue();
        assertThat(matchWithoutStock(order).getLineItems()).singleElement().satisfies(line -> {
            assertThat(line.getMatchingUnit()).isEqualTo(unit);
            assertThat(line.getRequiredQuantity()).isEqualByComparingTo("4");
        });
    }
}
