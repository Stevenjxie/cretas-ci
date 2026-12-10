package com.cretas.aims.service.impl;

import com.cretas.aims.controller.ProductionPlanController;
import com.cretas.aims.dto.production.CreateProductionPlanRequest;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionPlanBatchUsage;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.factory.FactoryMaterialRequisition;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.outsource.OutsourceOrderLine;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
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
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.outsource.OutsourceOrderLineRepository;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProductionPlanOwnershipUpdateContractTest {
    private static final String FACTORY = "F-B659";
    private static final String PLAN = "P1";
    private static final String PRODUCT = "PT-B659";
    private static final String ORDER = "SO-NEW";

    private final ProductionPlanRepository plans = mock(ProductionPlanRepository.class);
    private final SalesOrderRepository orders = mock(SalesOrderRepository.class);
    private final MaterialConsumptionRepository consumptions = mock(MaterialConsumptionRepository.class);
    private final MaterialBatchRepository batches = mock(MaterialBatchRepository.class);
    private final ProductionPlanBatchUsageRepository batchUsages = mock(ProductionPlanBatchUsageRepository.class);
    private final ProcessSheetRowRepository processRows = mock(ProcessSheetRowRepository.class);
    private final OutsourceOrderLineRepository outsourceLines = mock(OutsourceOrderLineRepository.class);
    private final FactoryMaterialRequisitionRepository requisitions = mock(FactoryMaterialRequisitionRepository.class);

    private final ProductionPlanServiceImpl service = new ProductionPlanServiceImpl(
            plans, mock(ProductionBatchRepository.class), batches, consumptions,
            batchUsages, mock(ProductTypeRepository.class),
            new ProductionPlanMapper(), mock(ConversionRepository.class), mock(SchedulingService.class),
            mock(ProductionLineRepository.class), mock(UserRepository.class), mock(ExcelUtil.class),
            orders, mock(SalesOrderItemRepository.class));

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "factoryMaterialRequisitionRepository", requisitions);
        ReflectionTestUtils.setField(service, "processSheetRowRepository", processRows);
        ReflectionTestUtils.setField(service, "outsourceOrderLineRepository", outsourceLines);
        when(plans.save(any(ProductionPlan.class))).thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void manualPlanCanTakeOwnershipFromACustomerOrderBeforeProduction() {
        ProductionPlan plan = plan(PlanSourceType.MANUAL);
        service.updateProductionPlan(FACTORY, PLAN, customerOrder(MaterialSupplyMode.CUSTOMER_SUPPLIED));

        assertThat(plan.getSourceType()).isEqualTo(PlanSourceType.CUSTOMER_ORDER);
        assertThat(plan.getSourceOrderId()).isEqualTo(ORDER);
        assertThat(plan.getSourceOrderIds()).containsExactly(ORDER);
        assertTollSnapshot(plan, MaterialSupplyMode.CUSTOMER_SUPPLIED);
    }

    @Test
    void manualConversionClearsTheCustomerOwnershipSnapshot() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        CreateProductionPlanRequest request = manualRequest();
        request.setCustomerId("C-NEW");
        request.setProcessingMode(SalesProcessingMode.TOLL_PROCESSING);
        request.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        request.setOutputOwnership(InventoryOwnership.CUSTOMER_OWNED);
        service.updateProductionPlan(FACTORY, PLAN, request);

        assertThat(plan.getSourceType()).isEqualTo(PlanSourceType.MANUAL);
        assertThat(plan.getCustomerId()).isNull();
        assertThat(plan.getProcessingMode()).isNull();
        assertThat(plan.getMaterialSupplyMode()).isNull();
        assertThat(plan.getOutputOwnership()).isEqualTo(InventoryOwnership.COMPANY_OWNED);
    }

    @Test
    void legacyCustomerOrderPlanWithoutAPrimaryOrderTakesTheNewSnapshot() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        assertThat(plan.getSourceOrderId()).isNull();

        service.updateProductionPlan(FACTORY, PLAN, customerOrder(MaterialSupplyMode.FACTORY_SUPPLIED));

        assertThat(plan.getSourceOrderId()).isEqualTo(ORDER);
        assertTollSnapshot(plan, MaterialSupplyMode.FACTORY_SUPPLIED);
    }

    @Test
    void materialSupplyAloneCannotChangeAfterMaterialsAreIssued() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        plan.setCustomerId("C-NEW");
        plan.setMaterialSupplyMode(MaterialSupplyMode.FACTORY_SUPPLIED);
        FactoryMaterialRequisition requisition = new FactoryMaterialRequisition();
        requisition.setStatus(FactoryMaterialRequisition.Status.ISSUED);
        when(requisitions.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(FACTORY, PLAN))
                .thenReturn(List.of(requisition));

        assertOwnershipLocked(customerOrder(MaterialSupplyMode.CUSTOMER_SUPPLIED));
        assertTollSnapshot(plan, MaterialSupplyMode.FACTORY_SUPPLIED);
        assertThat(plan.getSourceOrderId()).isNull();
    }

    @Test
    void aPlanWithCostsCanChangeQuantityWhenItsSnapshotIsUnchanged() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        plan.setCustomerId("C-NEW");
        plan.setActualOtherCost(BigDecimal.ONE);
        CreateProductionPlanRequest request = customerOrder(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        request.setPlannedQuantity(BigDecimal.TEN);
        service.updateProductionPlan(FACTORY, PLAN, request);

        assertTollSnapshot(plan, MaterialSupplyMode.CUSTOMER_SUPPLIED);
        assertThat(plan.getPlannedQuantity()).isEqualByComparingTo(BigDecimal.TEN);
    }

    @Test
    void aLegacyPlanWithOutputCannotTakeAReplacementSnapshot() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        plan.setActualQuantity(BigDecimal.ONE);
        assertOwnershipLocked(customerOrder(MaterialSupplyMode.FACTORY_SUPPLIED));
    }

    @Test
    void aPlanWithConsumptionCannotBecomeCompanyOwned() {
        plan(PlanSourceType.CUSTOMER_ORDER);
        MaterialConsumption consumption = new MaterialConsumption();
        consumption.setFactoryId(FACTORY);
        when(consumptions.findByProductionPlanId(PLAN)).thenReturn(List.of(consumption));
        assertOwnershipLocked(manualRequest());
    }

    @Test
    void aManualPlanWithRecordedCostsCannotTakeACustomerContract() {
        ProductionPlan plan = plan(PlanSourceType.MANUAL);
        plan.setActualOtherCost(BigDecimal.ONE);
        assertOwnershipLocked(customerOrder(MaterialSupplyMode.CUSTOMER_SUPPLIED));
    }

    @Test
    void anUpdateThatOmitsSourceDoesNotAcceptSnapshotFields() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setCustomerId("C-NEW");
        request.setPlannedQuantity(BigDecimal.TEN);
        service.updateProductionPlan(FACTORY, PLAN, request);

        assertThat(plan.getCustomerId()).isEqualTo("C-OLD");
        assertThat(plan.getSourceType()).isEqualTo(PlanSourceType.CUSTOMER_ORDER);
        assertThat(plan.getPlannedQuantity()).isEqualByComparingTo(BigDecimal.TEN);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void webAdminQuantityEditPreservesCustomerInventoryOwnership(boolean hasProduction) throws Exception {
        ProductionPlan plan = plan(PlanSourceType.SAFETY_STOCK);
        plan.setCreatedBy(42L);
        BusinessRowScope rowScope = mock(BusinessRowScope.class);
        when(rowScope.creatorIds(FACTORY)).thenReturn(List.of(42L));
        ReflectionTestUtils.setField(service, "businessRowScope", rowScope);
        plan.setCustomerId("C-NEW");
        plan.setProcessingMode(SalesProcessingMode.TOLL_PROCESSING);
        plan.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        plan.setOutputOwnership(InventoryOwnership.CUSTOMER_OWNED);
        if (hasProduction) {
            plan.setActualQuantity(BigDecimal.ONE);
        }

        var controller = new ProductionPlanController(service, null, plans, null, null, null,
                orders, null, null, null, null, null);
        MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build()
                .perform(put("/api/mobile/{factoryId}/production-plans/{planId}", FACTORY, PLAN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "productTypeId": "PT-B659",
                                  "plannedQuantity": 10,
                                  "plannedDate": "2026-12-10",
                                  "sourceType": "SAFETY_STOCK",
                                  "sourceOrderIds": []
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.plannedQuantity").value(10));

        assertTollSnapshot(plan, MaterialSupplyMode.CUSTOMER_SUPPLIED);
    }

    @Test
    void explicitUnchangedManualSourcePreservesAnEmptyLegacySnapshotWithProduction() {
        ProductionPlan plan = plan(PlanSourceType.MANUAL);
        plan.setOutputOwnership(null);
        plan.setActualQuantity(BigDecimal.ONE);
        CreateProductionPlanRequest request = manualRequest();
        request.setPlannedQuantity(BigDecimal.TEN);

        assertThatCode(() -> service.updateProductionPlan(FACTORY, PLAN, request)).doesNotThrowAnyException();

        assertThat(plan.getPlannedQuantity()).isEqualByComparingTo(BigDecimal.TEN);
        assertThat(plan.getCustomerId()).isNull();
        assertThat(plan.getProcessingMode()).isNull();
        assertThat(plan.getMaterialSupplyMode()).isNull();
        assertThat(plan.getOutputOwnership()).isNull();
    }

    @Test
    void resendingTheSameSalesSourcesInADifferentOrderDoesNotRebuildALegacySnapshot() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        plan.setSourceOrderId(ORDER);
        plan.setSourceOrderIds(List.of(ORDER, "SO-EXTRA"));
        plan.setCustomerId(null);
        plan.setProcessingMode(null);
        plan.setMaterialSupplyMode(null);
        plan.setOutputOwnership(null);
        plan.setActualQuantity(BigDecimal.ONE);
        CreateProductionPlanRequest request = customerOrder(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        request.setSourceOrderIds(List.of("SO-EXTRA", ORDER));
        request.setPlannedQuantity(BigDecimal.TEN);

        assertThatCode(() -> service.updateProductionPlan(FACTORY, PLAN, request)).doesNotThrowAnyException();

        assertThat(plan.getPlannedQuantity()).isEqualByComparingTo(BigDecimal.TEN);
        assertThat(plan.getOutputOwnership()).isNull();
        assertThat(plan.getCustomerId()).isNull();
        assertThat(plan.getSourceOrderIds()).containsExactlyInAnyOrder(ORDER, "SO-EXTRA");
    }

    @Test
    void aSavedReportWithAMaterializedBatchBlocksOwnershipChange() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        savedReportWithBatch();

        assertOwnershipLocked(manualRequest());

        assertThat(plan.getCustomerId()).isEqualTo("C-OLD");
    }

    @Test
    void aBatchOnlyConsumptionBlocksOwnershipChange() {
        plan(PlanSourceType.CUSTOMER_ORDER);
        savedReportWithBatch();
        MaterialConsumption consumption = new MaterialConsumption();
        consumption.setFactoryId(FACTORY);
        consumption.setProductionBatchId(45L);
        assertThat(consumption.getProductionPlanId()).isNull();
        when(consumptions.findByFactoryIdAndProductionBatchIdInAndInterimSettledAtIsNull(FACTORY, List.of(45L)))
                .thenReturn(List.of(consumption));

        assertOwnershipLocked(manualRequest());
        verify(consumptions).findByFactoryIdAndProductionBatchIdInAndInterimSettledAtIsNull(FACTORY, List.of(45L));
    }

    @ParameterizedTest
    @ValueSource(strings = {"C-OLD", "C-NEW"})
    void aReservedBatchForAnotherCustomerOrOrderBlocksOwnershipChange(String batchCustomer) {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        reserveCustomerBatch(batchCustomer, "SO-OLD");
        CreateProductionPlanRequest request = customerOrder(MaterialSupplyMode.CUSTOMER_SUPPLIED);

        assertThatThrownBy(() -> service.updateProductionPlan(FACTORY, PLAN, request))
                .isInstanceOfSatisfying(BusinessException.class, exception -> {
                    assertThat(exception.getCode()).isEqualTo(409);
                    assertThat(exception.getErrorCode()).isEqualTo("PLAN_ASSIGNED_BATCH_OWNERSHIP_CONFLICT");
                    assertThat(exception.getActionHint()).contains("创建生产计划");
                    assertThat(exception.getMessage()).doesNotContain(PLAN, ORDER, "SO-OLD", batchCustomer);
                });
        assertThat(plan.getCustomerId()).isEqualTo("C-OLD");
        verify(plans, never()).save(any());
    }

    @Test
    void aCompatibleReservedBatchAllowsOwnershipChange() {
        ProductionPlan plan = plan(PlanSourceType.CUSTOMER_ORDER);
        reserveCustomerBatch("C-NEW", ORDER);

        service.updateProductionPlan(FACTORY, PLAN, customerOrder(MaterialSupplyMode.CUSTOMER_SUPPLIED));

        assertTollSnapshot(plan, MaterialSupplyMode.CUSTOMER_SUPPLIED);
    }

    @Test
    void aLinkedOutsourceLineBlocksOwnershipChange() {
        plan(PlanSourceType.CUSTOMER_ORDER);
        OutsourceOrderLine line = new OutsourceOrderLine();
        line.setFactoryId(FACTORY);
        line.setProductionPlanId(PLAN);
        when(outsourceLines.findByFactoryIdAndProductionPlanIdIn(FACTORY, List.of(PLAN)))
                .thenReturn(List.of(line));

        assertOwnershipLocked(manualRequest());
    }

    private void savedReportWithBatch() {
        ProcessSheetRow row = new ProcessSheetRow();
        row.setFactoryId(FACTORY);
        row.setPlanId(PLAN);
        row.setRowStatus("SAVED");
        row.setBatchId(45L);
        when(processRows.findByFactoryIdAndPlanId(FACTORY, PLAN)).thenReturn(List.of(row));
    }

    private void reserveCustomerBatch(String customerId, String orderId) {
        MaterialBatch batch = new MaterialBatch();
        batch.setId("MB-RESERVED");
        batch.setFactoryId(FACTORY);
        batch.setMaterialTypeId("RAW-TYPE");
        batch.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        batch.setOwnerCustomerId(customerId);
        batch.setSourceSalesOrderId(orderId);
        ProductionPlanBatchUsage usage = new ProductionPlanBatchUsage();
        usage.setProductionPlanId(PLAN);
        usage.setMaterialBatchId(batch.getId());
        when(batchUsages.findByProductionPlanId(PLAN)).thenReturn(List.of(usage));
        when(batches.findByIdAndFactoryId(batch.getId(), FACTORY)).thenReturn(Optional.of(batch));
    }

    private ProductionPlan plan(PlanSourceType sourceType) {
        ProductionPlan plan = new ProductionPlan();
        plan.setId(PLAN);
        plan.setFactoryId(FACTORY);
        plan.setProductTypeId(PRODUCT);
        plan.setPlannedQuantity(new BigDecimal("100"));
        plan.setPlannedUnit("kg");
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setStatus(ProductionPlanStatus.PENDING);
        plan.setSourceType(sourceType);
        if (sourceType == PlanSourceType.CUSTOMER_ORDER) {
            plan.setCustomerId("C-OLD");
            plan.setProcessingMode(SalesProcessingMode.TOLL_PROCESSING);
            plan.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
            plan.setOutputOwnership(InventoryOwnership.CUSTOMER_OWNED);
        } else {
            plan.setOutputOwnership(InventoryOwnership.COMPANY_OWNED);
        }
        when(plans.findById(PLAN)).thenReturn(Optional.of(plan));
        return plan;
    }

    private CreateProductionPlanRequest customerOrder(MaterialSupplyMode mode) {
        SalesOrder order = new SalesOrder();
        order.setId(ORDER);
        order.setFactoryId(FACTORY);
        order.setCustomerId("C-NEW");
        order.setProcessingMode(SalesProcessingMode.TOLL_PROCESSING);
        order.setMaterialSupplyMode(mode);
        order.setStatus(SalesOrderStatus.FINANCE_APPROVED);
        when(orders.findById(ORDER)).thenReturn(Optional.of(order));
        when(orders.lockStatusForUpdate(ORDER, FACTORY)).thenReturn(Optional.of(order.getStatus().name()));
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setSourceType(PlanSourceType.CUSTOMER_ORDER);
        request.setSourceOrderId(ORDER);
        return request;
    }

    private CreateProductionPlanRequest manualRequest() {
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setSourceType(PlanSourceType.MANUAL);
        return request;
    }

    private void assertOwnershipLocked(CreateProductionPlanRequest request) {
        assertThatThrownBy(() -> service.updateProductionPlan(FACTORY, PLAN, request))
                .isInstanceOfSatisfying(BusinessException.class, exception -> {
                    assertThat(exception.getCode()).isEqualTo(409);
                    assertThat(exception.getErrorCode()).isEqualTo("PLAN_OWNERSHIP_SNAPSHOT_LOCKED");
                    assertThat(exception.getActionHint()).contains("创建生产计划");
                    assertThat(exception.getMessage()).doesNotContain(PLAN, ORDER, "C-NEW");
                });
        verify(plans, never()).save(any());
    }

    private void assertTollSnapshot(ProductionPlan plan, MaterialSupplyMode mode) {
        assertThat(plan.getCustomerId()).isEqualTo("C-NEW");
        assertThat(plan.getProcessingMode()).isEqualTo(SalesProcessingMode.TOLL_PROCESSING);
        assertThat(plan.getMaterialSupplyMode()).isEqualTo(mode);
        assertThat(plan.getOutputOwnership()).isEqualTo(InventoryOwnership.CUSTOMER_OWNED);
    }
}
