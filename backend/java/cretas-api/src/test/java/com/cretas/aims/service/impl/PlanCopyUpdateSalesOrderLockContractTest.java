package com.cretas.aims.service.impl;

import com.cretas.aims.dto.production.CreateProductionPlanRequest;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.ConversionRepository;
import com.cretas.aims.repository.InvoiceRecordRepository;
import com.cretas.aims.repository.PaymentRecordRepository;
import com.cretas.aims.repository.finance.ArApTransactionRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.shortage.ShortageCaseEventRepository;
import com.cretas.aims.repository.shortage.ShortageCaseRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.inventory.impl.ApprovedSalesOrderCancellation;
import com.cretas.aims.service.scheduling.CancelledPlanScheduleCascade;
import org.springframework.test.util.ReflectionTestUtils;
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
import static org.mockito.ArgumentMatchers.eq;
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

    /**
     * 本厂的一张销售单: 锁内状态 + 实体 (客户 C-1, 迁移前的旧数据形状: 没有加工 / 供料合同)。
     * 只用于「锁了哪几张 / 锁内状态」类用例; 要验合并准入的用例用 {@link #contractOrder}。
     */
    private SalesOrder orderStatus(String id, String status) {
        when(orders.lockStatusForUpdate(id, F)).thenReturn(Optional.of(status));
        SalesOrder order = new SalesOrder();
        order.setId(id);
        order.setFactoryId(F);
        order.setOrderNumber("NO-" + id);
        order.setCustomerId("C-1");
        order.setStatus(SalesOrderStatus.valueOf(status));
        when(orders.findById(id)).thenReturn(Optional.of(order));
        return order;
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
        plan.setCustomerId("C-1");
        when(plans.findById("P1")).thenReturn(Optional.of(plan));
        return plan;
    }

    /** 新数据形状的销售单: 客户 C-1, 普通销售 + 工厂供料 (产出归公司)。 */
    private SalesOrder contractOrder(String id, String status) {
        SalesOrder order = orderStatus(id, status);
        order.setProcessingMode(SalesProcessingMode.STANDARD_SALE);
        order.setMaterialSupplyMode(MaterialSupplyMode.FACTORY_SUPPLIED);
        return order;
    }

    /**
     * 由 {@link #contractOrder} 那样的订单新建出来的客户订单计划: 客户与归属快照 =
     * 新建时 snapshotSalesOwnershipContract 冻结的那一份 (C-1 / 普通销售 / 工厂供料 / 产出归公司)。
     */
    private ProductionPlan customerOrderPlan(String primaryOrder, List<String> orderIds) {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER, primaryOrder, orderIds);
        plan.setProcessingMode(SalesProcessingMode.STANDARD_SALE);
        plan.setMaterialSupplyMode(MaterialSupplyMode.FACTORY_SUPPLIED);
        plan.setOutputOwnership(InventoryOwnership.COMPANY_OWNED);
        return plan;
    }

    /** 客户订单计划的修改请求: 明确给来源类型和主单, 合并单列表由用例自己设。 */
    private CreateProductionPlanRequest customerOrderUpdate(String primaryOrder, List<String> orderIds) {
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setSourceType(PlanSourceType.CUSTOMER_ORDER);
        request.setSourceOrderId(primaryOrder);
        request.setSourceOrderIds(orderIds);
        request.setPlannedQuantity(new BigDecimal("150"));
        return request;
    }

    private void assertMergeRefused(ProductionPlan plan, CreateProductionPlanRequest request,
                                    String errorCode, String orderInMessage) {
        List<String> linkedBefore = plan.getSourceOrderIds();
        assertThatThrownBy(() -> service.updateProductionPlan(F, "P1", request))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(errorCode);
                    assertThat(e.getMessage()).contains(orderInMessage);
                });
        verify(plans, never()).save(any());
        assertThat(plan.getSourceOrderIds()).isEqualTo(linkedBefore);
        assertThat(plan.getPlannedQuantity()).isEqualByComparingTo("100");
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
        ProductionPlan source = plan(PlanSourceType.CUSTOMER_ORDER, "SO-3", List.of("SO-3", "SO-1", "SO-2", "SO-1"));
        source.setProcessingMode(SalesProcessingMode.TOLL_PROCESSING);
        source.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        source.setOutputOwnership(InventoryOwnership.CUSTOMER_OWNED);
        orderStatus("SO-1", "FINANCE_APPROVED");
        orderStatus("SO-2", "PROCESSING");
        orderStatus("SO-3", "PARTIAL_DELIVERED");

        service.copyProductionPlan(F, "P1", 7L);

        InOrder order = inOrder(orders, plans);
        order.verify(orders).lockStatusForUpdate("SO-1", F);
        order.verify(orders).lockStatusForUpdate("SO-2", F);
        order.verify(orders).lockStatusForUpdate("SO-3", F);
        var saved = org.mockito.ArgumentCaptor.forClass(ProductionPlan.class);
        order.verify(plans).save(saved.capture());
        ProductionPlan copy = saved.getValue();
        assertThat(copy.getSourceType()).isEqualTo(source.getSourceType());
        assertThat(copy.getSourceOrderId()).isEqualTo(source.getSourceOrderId());
        assertThat(copy.getSourceOrderIds()).containsExactlyElementsOf(source.getSourceOrderIds());
        assertThat(copy.getCustomerId()).isEqualTo(source.getCustomerId());
        assertThat(copy.getProcessingMode()).isEqualTo(source.getProcessingMode());
        assertThat(copy.getMaterialSupplyMode()).isEqualTo(source.getMaterialSupplyMode());
        assertThat(copy.getOutputOwnership()).isEqualTo(source.getOutputOwnership());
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

    @Test
    void batchLocksLaterItemParentBeforeValidatingTheFirstOrder() {
        SalesOrderItem item = new SalesOrderItem();
        item.setSalesOrderId("SO-1");
        when(orderItems.findById(7L)).thenReturn(Optional.of(item));
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-2", "CANCELLED");
        CreateProductionPlanRequest first = customerOrderUpdate("SO-2", null);
        first.setProductTypeId(PRODUCT);
        CreateProductionPlanRequest second = customerOrderUpdate(null, null);
        second.setSourceOrderItemId("7");

        assertThatThrownBy(() -> service.batchCreateProductionPlans(F, List.of(first, second), 7L))
                .isInstanceOf(BusinessException.class).hasMessageContaining("无法排产");
        InOrder sequence = inOrder(orders);
        sequence.verify(orders).lockStatusForUpdate("SO-1", F);
        sequence.verify(orders).lockStatusForUpdate("SO-2", F);
        sequence.verify(orders).findById("SO-2");
        verify(plans, never()).save(any());
    }

    // ---------- 修改 ----------

    @Test
    void itemOnlyUpdateLocksItsParentBeforeThePlanAndNeverRelocksDuringBackfill() {
        ProductionPlan plan = plan(PlanSourceType.MANUAL, null, List.of());
        EntityManager em = mock(EntityManager.class);
        ReflectionTestUtils.setField(service, "entityManager", em);
        SalesOrderItem item = new SalesOrderItem();
        item.setSalesOrderId("SO-2");
        when(orderItems.findById(7L)).thenReturn(Optional.of(item));
        contractOrder("SO-2", "FINANCE_APPROVED");
        CreateProductionPlanRequest request = customerOrderUpdate(null, null);
        request.setSourceOrderItemId("7");

        service.updateProductionPlan(F, "P1", request);

        InOrder sequence = inOrder(orders, em, plans);
        sequence.verify(orders).lockStatusForUpdate("SO-2", F);
        sequence.verify(em).refresh(plan, LockModeType.PESSIMISTIC_WRITE);
        sequence.verify(plans).save(plan);
        verify(orders).lockStatusForUpdate(anyString(), anyString());
        assertThat(plan.getSourceOrderId()).isEqualTo("SO-2");
    }

    @Test
    void lateItemParentOutsideTheLockedSetRequiresRetryWithoutTakingAnotherLock() {
        plan(PlanSourceType.MANUAL, null, List.of());
        SalesOrderItem item = new SalesOrderItem();
        item.setSalesOrderId("SO-1");
        when(orderItems.findById(7L)).thenReturn(Optional.empty(), Optional.of(item));
        contractOrder("SO-1", "FINANCE_APPROVED");
        CreateProductionPlanRequest request = customerOrderUpdate(null, null);
        request.setSourceOrderItemId("7");

        assertThatThrownBy(() -> service.updateProductionPlan(F, "P1", request))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_SOURCE_ORDER_CHANGED"));
        verify(orders, never()).lockStatusForUpdate(anyString(), anyString());
        verify(plans, never()).save(any());
    }

    @Test
    void updateLocksTheOldAndTheNewOrdersInOneAscendingPassBeforeSaving() {
        // 保留主单 SO-3，并入同客户、同合同、已财审的 SO-1 与 SO-2。
        ProductionPlan plan = customerOrderPlan("SO-3", List.of("SO-3"));
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-2", "FINANCE_APPROVED");
        contractOrder("SO-3", "FINANCE_APPROVED");
        CreateProductionPlanRequest request = customerOrderUpdate("SO-3", List.of("SO-3", "SO-1", "SO-2"));

        service.updateProductionPlan(F, "P1", request);

        InOrder order = inOrder(orders, plans);
        order.verify(orders).lockStatusForUpdate("SO-1", F);
        order.verify(orders).lockStatusForUpdate("SO-2", F);
        order.verify(orders).lockStatusForUpdate("SO-3", F);
        order.verify(plans).save(plan);
        // 准入校验复用锁内状态，不允许计划锁之后再锁销售单。
        List<String> lockCalls = org.mockito.Mockito.mockingDetails(orders).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("lockStatusForUpdate"))
                .map(i -> (String) i.getArgument(0))
                .toList();
        assertThat(lockCalls).containsExactly("SO-1", "SO-2", "SO-3");
        assertThat(plan.getSourceType()).isEqualTo(PlanSourceType.CUSTOMER_ORDER);
        assertThat(plan.getSourceOrderId()).isEqualTo("SO-3");
        assertThat(plan.getSourceOrderIds()).containsExactly("SO-3", "SO-1", "SO-2");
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

    // ---------- M1: 修改时新并进来的额外单与新建同一道准入 ----------
    // 夹具形状: 计划 = 由新数据形状订单新建出来的客户订单计划 (customerOrderPlan), 订单 = contractOrder。
    // 每条拒绝用例只改一处, 并有 updateMergesInAnApprovedOrderOfTheSameCustomerAndContract 作阳性对照。

    @Test
    void updateMergesInAnApprovedOrderOfTheSameCustomerAndContract() {
        // 阳性对照: 同客户、同加工 / 供料合同、已过财审 ⇒ 并得进来
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-9", "FINANCE_APPROVED");

        service.updateProductionPlan(F, "P1", customerOrderUpdate("SO-1", List.of("SO-1", "SO-9")));

        verify(plans).save(plan);
        assertThat(plan.getSourceOrderIds()).containsExactly("SO-1", "SO-9");
        assertThat(plan.getPlannedQuantity()).isEqualByComparingTo("150");
        assertThat(plan.getCustomerId()).isEqualTo("C-1");
        assertThat(plan.getProcessingMode()).isEqualTo(SalesProcessingMode.STANDARD_SALE);
        assertThat(plan.getOutputOwnership()).isEqualTo(InventoryOwnership.COMPANY_OWNED);
    }

    @Test
    void updateMergesInALegacyOrderIntoAPlanCreatedFromLegacyOrders() {
        // 迁移前的旧数据: 订单没有加工 / 供料合同, 由它新建的计划快照是 (客户, null, null, 归属 null)。
        // 新建允许这种形状互相合并 (snapshotSalesOwnershipContract 的 legacy 分支), 修改同样允许。
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER, "SO-1", List.of("SO-1"));
        plan.setOutputOwnership(null);
        orderStatus("SO-1", "FINANCE_APPROVED");
        orderStatus("SO-9", "FINANCE_APPROVED");

        service.updateProductionPlan(F, "P1", customerOrderUpdate("SO-1", List.of("SO-1", "SO-9")));

        verify(plans).save(plan);
        assertThat(plan.getSourceOrderIds()).containsExactly("SO-1", "SO-9");
    }

    @Test
    void updateRefusesToMergeInAnOrderThatHasNotPassedFinanceApproval() {
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-9", "PENDING_FINANCE_REVIEW");
        CreateProductionPlanRequest request = customerOrderUpdate("SO-1", List.of("SO-1", "SO-9"));

        assertThatThrownBy(() -> service.updateProductionPlan(F, "P1", request))
                .isInstanceOf(BusinessException.class).hasMessageContaining("未通过财务审核");
        verify(plans, never()).save(any());
        assertThat(plan.getSourceOrderIds()).containsExactly("SO-1");
    }

    @Test
    void updateRefusesToMergeInAnOrderOfAnotherCustomer() {
        // 只改客户: 加工 / 供料合同与计划完全一致
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-9", "FINANCE_APPROVED").setCustomerId("C-OTHER");

        assertMergeRefused(plan, customerOrderUpdate("SO-1", List.of("SO-1", "SO-9")),
                "MERGED_SALES_OWNERSHIP_CONTRACT_MISMATCH", "SO-9");
    }

    @Test
    void updateRefusesToMergeInAnOrderWithADifferentProcessingMode() {
        // 只改加工模式: 同客户、同供料模式; 代加工的产出归客户, 不能并进产出归公司的计划
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-9", "FINANCE_APPROVED").setProcessingMode(SalesProcessingMode.TOLL_PROCESSING);

        assertMergeRefused(plan, customerOrderUpdate("SO-1", List.of("SO-1", "SO-9")),
                "MERGED_SALES_OWNERSHIP_CONTRACT_MISMATCH", "SO-9");
    }

    @Test
    void updateRefusesToMergeInAnOrderWithADifferentMaterialSupplyMode() {
        // 只改供料模式: 同客户、同加工模式
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-9", "FINANCE_APPROVED").setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);

        assertMergeRefused(plan, customerOrderUpdate("SO-1", List.of("SO-1", "SO-9")),
                "MERGED_SALES_OWNERSHIP_CONTRACT_MISMATCH", "SO-9");
    }

    @Test
    void updateRefusesToMergeInALegacyOrderWithoutAContractIntoAPlanThatHasOne() {
        // 旧数据形状的订单 (没有合同) 并不进有合同的计划: 归属说不清就不合并
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        contractOrder("SO-1", "FINANCE_APPROVED");
        orderStatus("SO-9", "FINANCE_APPROVED");

        assertMergeRefused(plan, customerOrderUpdate("SO-1", List.of("SO-1", "SO-9")),
                "MERGED_SALES_OWNERSHIP_CONTRACT_MISMATCH", "SO-9");
    }

    @Test
    void mergingOrdersCannotBeUsedToReplaceThePrimaryOrder() {
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-2", "FINANCE_APPROVED").setCustomerId("C-OTHER");
        contractOrder("SO-9", "FINANCE_APPROVED");

        assertMergeRefused(plan, customerOrderUpdate("SO-2", List.of("SO-2", "SO-9")),
                "PLAN_OWNERSHIP_SNAPSHOT_LOCKED", "销售订单来源或归属");
        assertThat(plan.getSourceOrderId()).isEqualTo("SO-1");
    }

    @Test
    void mergingOrdersCannotRewriteAnUnusedSnapshotEvenIfTheOrdersAgree() {
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        plan.setProcessingMode(SalesProcessingMode.TOLL_PROCESSING);
        plan.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        plan.setOutputOwnership(InventoryOwnership.CUSTOMER_OWNED);
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-9", "FINANCE_APPROVED");

        assertMergeRefused(plan, customerOrderUpdate("SO-1", List.of("SO-1", "SO-9")),
                "PLAN_OWNERSHIP_SNAPSHOT_LOCKED", "销售订单来源或归属");
        assertThat(plan.getProcessingMode()).isEqualTo(SalesProcessingMode.TOLL_PROCESSING);
        assertThat(plan.getMaterialSupplyMode()).isEqualTo(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        assertThat(plan.getOutputOwnership()).isEqualTo(InventoryOwnership.CUSTOMER_OWNED);
    }

    @Test
    void updateOfAManualPlanCannotMergeInExtraOrders() {
        // 手工 (非客户订单) 计划没有客户与加工 / 供料合同, 新建同样的输入一直被拒; 修改也拒, 并说清原因。
        // 计划带着从前客户订单留下的快照、SO-9 与那份快照完全一致: 只看旧快照会放行, 这里必须不放行。
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        plan.setSourceType(PlanSourceType.MANUAL);
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-9", "FINANCE_APPROVED");
        CreateProductionPlanRequest request = manualUpdate();
        request.setSourceOrderIds(List.of("SO-1", "SO-9"));

        assertMergeRefused(plan, request, "MERGED_SALES_ORDERS_REQUIRE_CUSTOMER_ORDER_PLAN", "SO-9");
    }

    @Test
    void aLegacyManualPlanWithAnOrderCannotReplaceItsPrimaryOrder() {
        ProductionPlan plan = customerOrderPlan("SO-1", List.of("SO-1"));
        plan.setSourceType(PlanSourceType.MANUAL);
        contractOrder("SO-1", "FINANCE_APPROVED");
        contractOrder("SO-9", "FINANCE_APPROVED");
        CreateProductionPlanRequest request = manualUpdate();
        request.setSourceOrderId("SO-9");
        request.setSourceOrderIds(List.of("SO-9"));

        assertMergeRefused(plan, request, "PLAN_OWNERSHIP_SNAPSHOT_LOCKED", "销售订单来源或归属");
        assertThat(plan.getSourceOrderId()).isEqualTo("SO-1");
    }

    @Test
    void updateDoesNotReCheckAnOrderThatWasAlreadyMergedIn() {
        // SO-9 早就并在计划上, 后来被驳回: 只加锁, 不因为它拦住改数量
        ProductionPlan plan = plan(PlanSourceType.MANUAL, "SO-1", List.of("SO-1", "SO-9"));
        orderStatus("SO-1", "FINANCE_APPROVED");
        orderStatus("SO-9", "FINANCE_REJECTED");
        CreateProductionPlanRequest request = manualUpdate();
        request.setSourceOrderIds(List.of("SO-1", "SO-9"));

        service.updateProductionPlan(F, "P1", request);

        verify(orders).lockStatusForUpdate("SO-9", F);
        verify(plans).save(plan);
    }

    // ---------- H1: 没给 sourceType 的修改不能把客户订单计划变成手工计划 ----------

    @Test
    void theRequestKnowsWhetherSourceTypeWasActuallySent() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        CreateProductionPlanRequest omitted = json.readValue("{\"plannedQuantity\":150}", CreateProductionPlanRequest.class);
        CreateProductionPlanRequest sent = json.readValue("{\"sourceType\":\"MANUAL\"}", CreateProductionPlanRequest.class);

        assertThat(omitted.isSourceTypeExplicit()).isFalse();
        assertThat(omitted.getSourceType()).as("新建仍按默认 MANUAL").isEqualTo(PlanSourceType.MANUAL);
        assertThat(sent.isSourceTypeExplicit()).isTrue();
        assertThat(new CreateProductionPlanRequest().isSourceTypeExplicit()).isFalse();
        assertThat(json.writeValueAsString(sent)).doesNotContain("sourceTypeExplicit");
    }

    /** 与 AI 工具 PlanUpdateTool.buildUpdateRequest 同形: 只带数量, 从不设置 sourceType。 */
    private CreateProductionPlanRequest quantityOnlyUpdate() {
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setProductTypeId(PRODUCT);
        request.setPlannedQuantity(new BigDecimal("150"));
        return request;
    }

    @Test
    void updateWithoutSourceTypeKeepsTheCustomerOrderSourceAndItsOrderLinks() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER, "SO-1", List.of("SO-1"));
        orderStatus("SO-1", "FINANCE_APPROVED");

        service.updateProductionPlan(F, "P1", quantityOnlyUpdate());

        verify(orders).lockStatusForUpdate("SO-1", F);
        verify(plans).save(plan);
        assertThat(plan.getPlannedQuantity()).isEqualByComparingTo("150");
        assertThat(plan.getSourceType()).isEqualTo(PlanSourceType.CUSTOMER_ORDER);
        assertThat(plan.getSourceOrderId()).isEqualTo("SO-1");
        assertThat(plan.getSourceOrderIds()).containsExactly("SO-1");
        assertThat(plan.getCustomerId()).isEqualTo("C-1");
    }

    @Test
    void explicitlyChangingALinkedPlanToManualIsRejected() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER, "SO-1", List.of("SO-1"));
        orderStatus("SO-1", "FINANCE_APPROVED");

        assertMergeRefused(plan, manualUpdate(), "PLAN_OWNERSHIP_SNAPSHOT_LOCKED", "销售订单来源或归属");
        assertThat(plan.getSourceType()).isEqualTo(PlanSourceType.CUSTOMER_ORDER);
    }

    /** 真的 ApprovedSalesOrderCancellation, 依赖全是桩: 只看它把这张计划归到「连带取消」还是「手工计划留下」。 */
    private ApprovedSalesOrderCancellation.Outcome cancelOrderSo1AfterApproval(
            ProductionPlan plan, ProductionPlanService planCanceller) {
        FactoryDisciplinePolicy policy = mock(FactoryDisciplinePolicy.class);
        when(policy.cancelApprovedSalesOrderAllowed(F)).thenReturn(true);
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.hasPermission(any(User.class), eq(PermissionService.SALES_ORDER_CANCEL_APPROVED_PERMISSION)))
                .thenReturn(true);
        UserRepository users = mock(UserRepository.class);
        when(users.findByIdAndFactoryId(7L, F)).thenReturn(Optional.of(new User()));
        CancelledPlanScheduleCascade cascade = mock(CancelledPlanScheduleCascade.class);
        when(cascade.summarize(F, "P1")).thenReturn(new CancelledPlanScheduleCascade.Outcome(0, 0));
        SalesOrder order = orders.findById("SO-1").orElseThrow();
        when(orders.findByIdAndFactoryIdForUpdate("SO-1", F)).thenReturn(Optional.of(order));
        when(plans.findByFactoryIdAndSourceOrderIdExact(F, "SO-1")).thenReturn(List.of(plan));

        ApprovedSalesOrderCancellation cancellation = new ApprovedSalesOrderCancellation(
                policy, orders, permissions, users,
                mock(SalesDeliveryRecordRepository.class), mock(ArApTransactionRepository.class),
                mock(PaymentRecordRepository.class), plans, planCanceller, cascade,
                mock(ShortageCaseRepository.class), mock(ShortageCaseEventRepository.class));
        ReflectionTestUtils.setField(cancellation, "invoiceRecordRepository", mock(InvoiceRecordRepository.class));
        ReflectionTestUtils.setField(cancellation, "materialBatchRepository", mock(MaterialBatchRepository.class));
        return cancellation.cancelDownstream(F, "SO-1", "客户撤单", 7L);
    }

    @Test
    void afterAnUpdateWithoutSourceTypeCancellingTheOrderStillCancelsThePlan() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER, "SO-1", List.of("SO-1"));
        orderStatus("SO-1", "FINANCE_APPROVED");
        service.updateProductionPlan(F, "P1", quantityOnlyUpdate());

        ProductionPlanService planCanceller = mock(ProductionPlanService.class);
        ApprovedSalesOrderCancellation.Outcome outcome = cancelOrderSo1AfterApproval(plan, planCanceller);

        verify(planCanceller).cancelProductionPlan(eq(F), eq("P1"), anyString(), eq(7L), eq("SO-1"));
        assertThat(outcome.cancelledPlanNumbers()).containsExactly("PLAN-B188");
        assertThat(outcome.manualPlansLeft()).isEmpty();
    }

    @Test
    void controlAHistoricalManualPlanWithALeftoverOrderIsExcludedFromOrderCancellation() {
        // 存量反例：直接构造修复前已经留下的 MANUAL + sourceOrderId 组合。
        ProductionPlan plan = plan(PlanSourceType.MANUAL, "SO-1", List.of("SO-1"));
        orderStatus("SO-1", "FINANCE_APPROVED");

        ProductionPlanService planCanceller = mock(ProductionPlanService.class);
        ApprovedSalesOrderCancellation.Outcome outcome = cancelOrderSo1AfterApproval(plan, planCanceller);

        verify(planCanceller, never()).cancelProductionPlan(any(), any(), any(), any(), any());
        assertThat(outcome.manualPlansLeft()).containsExactly("PLAN-B188");
    }
}
