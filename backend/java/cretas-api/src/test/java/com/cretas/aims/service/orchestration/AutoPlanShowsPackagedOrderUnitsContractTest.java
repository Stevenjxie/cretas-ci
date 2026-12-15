package com.cretas.aims.service.orchestration;

import com.cretas.aims.dto.orchestration.LineItemMatch;
import com.cretas.aims.dto.orchestration.StockCheckResult;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.event.SalesOrderFinanceApprovedEvent;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.QualityInspectionService;
import com.cretas.aims.service.sales.SellableLineDomainResolver;
import com.cretas.aims.service.sales.SellableLineDomainResolver.SellableDomain;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.service.production.SalesOrderPlanQuantityNormalizer;
import com.cretas.aims.service.unit.TestUnitContractFactory;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * B461: the auto-plan created on finance approval shows its quantity in the order line's units. The
 * planner must ask the unit contract (through {@link SalesOrderPlanQuantityNormalizer}) whether the line
 * is sold in its packaging unit. Here the line says {@code case} and its packaging snapshot stores
 * {@code 箱} (1 箱 = 6 kg); a raw string comparison treats them as different and shows 18 under "case".
 *
 * <p>Entry is the real {@link SupplyChainOrchestrator#onSalesOrderFinanceApproved}, with the real
 * normalizer over the test unit contract; wiring as in {@link AutoPlanCarriesOrderDeliveryDateContractTest}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("B461 自动计划按订单单位显示: case 与 箱 是同一单位")
class AutoPlanShowsPackagedOrderUnitsContractTest {

    private static final String FACTORY = "F006";
    private static final String SO_ID = "SO-20261215-0461";
    private static final String PRODUCT_ID = "PT-CASE";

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

    private ProductionPlan approve(String lineUnit, String packagingUnit) {
        ReflectionTestUtils.setField(orchestrator, "salesOrderPlanQuantityNormalizer",
                new SalesOrderPlanQuantityNormalizer(TestUnitContractFactory.contract()));

        SalesOrderItem item = new SalesOrderItem();
        item.setId(461L);
        item.setQuantity(new BigDecimal("4"));
        item.setUnit(lineUnit);
        item.setPackagingUnit(packagingUnit);
        item.setPackagingBaseUnit("kg");
        item.setPackagingFactor(new BigDecimal("6"));
        SalesOrder order = new SalesOrder();
        order.setId(SO_ID);
        order.setFactoryId(FACTORY);
        order.setProcessingMode(SalesProcessingMode.STANDARD_SALE);
        order.setMaterialSupplyMode(MaterialSupplyMode.FACTORY_SUPPLIED);
        order.getItems().add(item);
        when(salesOrderRepository.findByIdAndFactoryIdForUpdate(SO_ID, FACTORY)).thenReturn(Optional.of(order));

        LineItemMatch line = new LineItemMatch();
        line.setMatchingUnit("kg");
        line.setSalesOrderItemId("461");
        line.setProductTypeId(PRODUCT_ID);
        line.setProductTypeName("卤牛肉 6kg/箱");
        line.setRequiredQuantity(new BigDecimal("24"));
        line.setAvailableQuantity(new BigDecimal("6"));
        line.setShortfallQuantity(new BigDecimal("18"));
        StockCheckResult result = new StockCheckResult();
        result.setSalesOrderId(SO_ID);
        result.setLineItems(List.of(line));
        when(inventoryMatchingService.checkAvailability(eq(FACTORY), eq(SO_ID), anyMap())).thenReturn(result);
        when(inventoryMatchingService.reserveStock(eq(FACTORY), eq(SO_ID), any(), eq(PRODUCT_ID),
                any(BigDecimal.class), any())).thenReturn(new BigDecimal("6"));

        when(sellableLineDomainResolver.resolve(FACTORY, PRODUCT_ID)).thenReturn(SellableDomain.FINISHED_GOOD);
        ProductType pt = new ProductType();
        pt.setId(PRODUCT_ID);
        pt.setUnit("kg");
        when(productTypeRepository.findByIdAndFactoryId(PRODUCT_ID, FACTORY)).thenReturn(Optional.of(pt));
        when(productionPlanRepository.saveAndFlush(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));

        orchestrator.onSalesOrderFinanceApproved(new SalesOrderFinanceApprovedEvent(this, FACTORY, SO_ID, 1309L));

        ArgumentCaptor<ProductionPlan> captor = ArgumentCaptor.forClass(ProductionPlan.class);
        // Positive control: the plan really was created, otherwise the display assertions mean nothing.
        verify(productionPlanRepository, times(1)).saveAndFlush(captor.capture());
        ProductionPlan plan = captor.getValue();
        assertThat(plan.getSourceOrderItemId()).isEqualTo("461");
        return plan;
    }

    @Test
    @DisplayName("订单行写 case、包装快照写 箱 → 计划按 3 case 显示 (不是 18)")
    void aliasedPackagingUnitShowsThePlanInOrderUnits() {
        ProductionPlan plan = approve("case", "箱");

        assertThat(plan.getSourceDisplayUnit()).isEqualTo("case");
        assertThat(plan.getSourceDisplayQuantity()).isEqualByComparingTo("3");
    }

    @Test
    @DisplayName("阴性对照: 订单行按 kg 卖 → 显示 18 kg, 不除包装系数")
    void aLineSoldInTheBaseUnitIsNotDivided() {
        ProductionPlan plan = approve("kg", "箱");

        assertThat(plan.getSourceDisplayUnit()).isEqualTo("kg");
        assertThat(plan.getSourceDisplayQuantity()).isEqualByComparingTo("18");
    }
}
