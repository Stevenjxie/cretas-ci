package com.cretas.aims.service.impl;

import com.cretas.aims.dto.production.CreateProductionPlanRequest;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.repository.ConversionRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.cretas.aims.repository.ProductionPlanBatchUsageRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.production.WorkflowAuthorityTestFixture;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B188: 复制计划 / 改计划也要锁销售单 (与建计划、取消销售单同一把行锁 lockStatusForUpdate, 按 id 升序)。
 *
 * <p>这里只验「锁了哪几张、按什么顺序、在落库之前、锁内状态怎么用」; 真等锁、锁后重读计划由
 * {@code PlanCopyUpdateSalesOrderLockPostgresContractTest} 在真 PostgreSQL 上验。
 */
class PlanCopyUpdateSalesOrderLockContractTest {

    private static final String F = "F-B188";
    private static final String PRODUCT = "PT-B188";

    private final ProductionPlanRepository plans = mock(ProductionPlanRepository.class);
    private final SalesOrderRepository orders = mock(SalesOrderRepository.class);
    private final SalesOrderItemRepository orderItems = mock(SalesOrderItemRepository.class);
    private final ProductTypeRepository productTypes = mock(ProductTypeRepository.class);
    private final ConversionRepository conversions = mock(ConversionRepository.class);

    private ProductionPlanServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new ProductionPlanServiceImpl(
                plans, mock(ProductionBatchRepository.class),
                mock(MaterialBatchRepository.class), mock(MaterialConsumptionRepository.class),
                mock(ProductionPlanBatchUsageRepository.class),
                productTypes, new ProductionPlanMapper(), conversions, mock(SchedulingService.class),
                mock(ProductionLineRepository.class), mock(UserRepository.class), mock(ExcelUtil.class),
                orders, orderItems);
        WorkflowAuthorityTestFixture.install(service, F, PRODUCT);
        ProductType productType = new ProductType();
        productType.setId(PRODUCT);
        productType.setFactoryId(F);
        productType.setUnit("kg");
        when(productTypes.existsByIdAndFactoryId(PRODUCT, F)).thenReturn(true);
        when(productTypes.findByIdAndFactoryId(PRODUCT, F)).thenReturn(Optional.of(productType));
        when(conversions.findByFactoryIdAndProductTypeId(any(), any())).thenReturn(List.of());
        when(plans.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        // 没单独打桩的销售单 = 本厂读不到 (别厂 / 不存在), 与真库的 factory_id 过滤一致
        when(orders.lockStatusForUpdate(anyString(), anyString())).thenReturn(Optional.empty());
    }

    private void orderStatus(String id, String status) {
        when(orders.lockStatusForUpdate(id, F)).thenReturn(Optional.of(status));
    }

    private ProductionPlan plan(PlanSourceType sourceType, String primaryOrder, List<String> orderIds) {
        ProductionPlan plan = new ProductionPlan();
        plan.setId("P1");
        plan.setFactoryId(F);
        plan.setPlanNumber("PLAN-B188");
        plan.setProductTypeId(PRODUCT);
        plan.setPlannedQuantity(new BigDecimal("100"));
        plan.setPlannedUnit("kg");
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setStatus(ProductionPlanStatus.PENDING);
        plan.setIsLocked(false);
        plan.setSourceType(sourceType);
        plan.setSourceOrderId(primaryOrder);
        plan.setSourceOrderIds(orderIds);
        when(plans.findById("P1")).thenReturn(Optional.of(plan));
        return plan;
    }

    private CreateProductionPlanRequest manualUpdate() {
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setSourceType(PlanSourceType.MANUAL);
        request.setPlannedQuantity(new BigDecimal("150"));
        return request;
    }

    // ---------- 复制 ----------

    @Test
    void copyLocksEveryLinkedOrderInAscendingIdOrderBeforeSavingTheNewPlan() {
        plan(PlanSourceType.CUSTOMER_ORDER, "SO-3", List.of("SO-3", "SO-1", "SO-2", "SO-1"));
        orderStatus("SO-1", "FINANCE_APPROVED");
        orderStatus("SO-2", "PROCESSING");
        orderStatus("SO-3", "PARTIAL_DELIVERED");

        service.copyProductionPlan(F, "P1", 7L);

        InOrder order = inOrder(orders, plans);
        order.verify(orders).lockStatusForUpdate("SO-1", F);
        order.verify(orders).lockStatusForUpdate("SO-2", F);
        order.verify(orders).lockStatusForUpdate("SO-3", F);
        order.verify(plans).save(any(ProductionPlan.class));
    }

    @Test
    void copyRefusesWhenAnyLinkedOrderWasCancelledOrShortClosedUnderTheLock() {
        plan(PlanSourceType.CUSTOMER_ORDER, "SO-1", List.of("SO-1", "SO-2"));
        orderStatus("SO-1", "FINANCE_APPROVED");
        orderStatus("SO-2", "SHORT_CLOSED");

        assertThatThrownBy(() -> service.copyProductionPlan(F, "P1", 7L))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("PLAN_SOURCE_ORDER_NOT_LIVE");
                    assertThat(e.getMessage()).contains("SO-2");
                });
        verify(plans, never()).save(any());
    }

    @Test
    void copyOfACustomerOrderPlanUsesTheSameFinanceGateAsCreatingOne() {
        plan(PlanSourceType.CUSTOMER_ORDER, "SO-1", List.of("SO-1"));
        orderStatus("SO-1", "FINANCE_REJECTED");

        assertThatThrownBy(() -> service.copyProductionPlan(F, "P1", 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_SOURCE_ORDER_NOT_LIVE"));
        verify(plans, never()).save(any());
    }

    @Test
    void copyRefusesAnOrderThatIsNotReadableInThisFactory() {
        // 只有别厂有这张单: 本厂的锁内读是空 ⇒ 不能把新计划挂上去
        plan(PlanSourceType.MANUAL, "SO-OTHER-FACTORY", null);
        when(orders.lockStatusForUpdate("SO-OTHER-FACTORY", "F-OTHER")).thenReturn(Optional.of("FINANCE_APPROVED"));

        assertThatThrownBy(() -> service.copyProductionPlan(F, "P1", 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_SOURCE_ORDER_NOT_LIVE"));
        verify(orders).lockStatusForUpdate("SO-OTHER-FACTORY", F);
        verify(orders, never()).lockStatusForUpdate("SO-OTHER-FACTORY", "F-OTHER");
        verify(plans, never()).save(any());
    }

    // ---------- 修改 ----------

    @Test
    void updateLocksTheOldAndTheNewOrdersInOneAscendingPassBeforeSaving() {
        // 手工计划原来挂着已取消的 SO-3 (取消销售单时留下的), 现在改挂到 SO-1 并合并 SO-2
        ProductionPlan plan = plan(PlanSourceType.MANUAL, "SO-3", List.of("SO-3"));
        orderStatus("SO-1", "FINANCE_APPROVED");
        orderStatus("SO-2", "FINANCE_APPROVED");
        orderStatus("SO-3", "CANCELLED");
        CreateProductionPlanRequest request = manualUpdate();
        request.setSourceOrderId("SO-1");
        request.setSourceOrderIds(List.of("SO-1", "SO-2"));

        service.updateProductionPlan(F, "P1", request);

        InOrder order = inOrder(orders, plans);
        order.verify(orders).lockStatusForUpdate("SO-1", F);
        order.verify(orders).lockStatusForUpdate("SO-2", F);
        order.verify(orders).lockStatusForUpdate("SO-3", F);
        order.verify(plans).save(plan);
        assertThat(plan.getSourceOrderId()).isEqualTo("SO-1");
        assertThat(plan.getSourceOrderIds()).containsExactly("SO-1", "SO-2");
    }

    @Test
    void updateThatKeepsAnAlreadyCancelledOrderStillLocksItAndIsNotBlocked() {
        ProductionPlan plan = plan(PlanSourceType.MANUAL, "SO-3", List.of("SO-3"));
        orderStatus("SO-3", "CANCELLED");

        service.updateProductionPlan(F, "P1", manualUpdate());

        InOrder order = inOrder(orders, plans);
        order.verify(orders).lockStatusForUpdate("SO-3", F);
        order.verify(plans).save(plan);
        assertThat(plan.getPlannedQuantity()).isEqualByComparingTo("150");
    }

    @Test
    void updateRefusesToAttachAnOrderCancelledUnderTheLock() {
        ProductionPlan plan = plan(PlanSourceType.MANUAL, "SO-1", List.of("SO-1"));
        orderStatus("SO-1", "FINANCE_APPROVED");
        orderStatus("SO-2", "CANCELLED");
        CreateProductionPlanRequest request = manualUpdate();
        request.setSourceOrderIds(List.of("SO-1", "SO-2"));

        assertThatThrownBy(() -> service.updateProductionPlan(F, "P1", request))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("PLAN_SOURCE_ORDER_NOT_LIVE");
                    assertThat(e.getMessage()).contains("SO-2");
                });
        verify(plans, never()).save(any());
        assertThat(plan.getSourceOrderIds()).containsExactly("SO-1");
    }

    @Test
    void updateRefusesToAttachAnOrderThatIsNotReadableInThisFactory() {
        ProductionPlan plan = plan(PlanSourceType.MANUAL, "SO-1", List.of("SO-1"));
        orderStatus("SO-1", "FINANCE_APPROVED");
        when(orders.lockStatusForUpdate("SO-OTHER-FACTORY", "F-OTHER")).thenReturn(Optional.of("FINANCE_APPROVED"));
        CreateProductionPlanRequest request = manualUpdate();
        request.setSourceOrderIds(List.of("SO-1", "SO-OTHER-FACTORY"));

        assertThatThrownBy(() -> service.updateProductionPlan(F, "P1", request))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_SOURCE_ORDER_NOT_LIVE"));
        verify(orders).lockStatusForUpdate("SO-OTHER-FACTORY", F);
        verify(orders, never()).lockStatusForUpdate("SO-OTHER-FACTORY", "F-OTHER");
        verify(plans, never()).save(any());
        assertThat(plan.getSourceOrderIds()).containsExactly("SO-1");
    }

    @Test
    void updateOfAPlanThatIsNoLongerEditableNeverQueuesForOrderLocks() {
        ProductionPlan plan = plan(PlanSourceType.MANUAL, "SO-1", List.of("SO-1"));
        plan.setStatus(ProductionPlanStatus.CANCELLED);

        assertThatThrownBy(() -> service.updateProductionPlan(F, "P1", manualUpdate()))
                .isInstanceOf(BusinessException.class).hasMessageContaining("待处理");
        verify(orders, never()).lockStatusForUpdate(anyString(), anyString());
        verify(plans, never()).save(any());
    }
}
