package com.cretas.aims.service.production;

import com.cretas.aims.service.processentry.IntermediateOwnershipGuard.Owner;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.dto.production.ProductionSettlementRequest;
import com.cretas.aims.dto.production.ProductionSettlementPrefillResponse;
import com.cretas.aims.dto.production.ProductionSettlementResponse;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.dto.production.ProductionTransitClearingRequest;
import com.cretas.aims.dto.production.ProductionWarehouseReceiptRequest;
import com.cretas.aims.dto.production.ProductionWarehouseReceiptResponse;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionInterimSettlement;
import com.cretas.aims.entity.ProductionSettlement;
import com.cretas.aims.entity.ProductionSettlementConsumption;
import com.cretas.aims.entity.ProductionSettlementOutputLine;
import com.cretas.aims.entity.ProductionTransitLedger;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.DefectCountOutcome;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.repository.ConversionRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionLineRepository;
import com.cretas.aims.repository.ProductionPlanBatchUsageRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionInterimSettlementRepository;
import com.cretas.aims.repository.ProductionSettlementConsumptionRepository;
import com.cretas.aims.repository.ProductionSettlementLaborRepository;
import com.cretas.aims.repository.ProductionSettlementRepository;
import com.cretas.aims.repository.ProductionSettlementOutputLineRepository;
import com.cretas.aims.repository.ProductionTransitLedgerRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.BomService;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.dto.yield.OrderCostBreakdownDTO;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.finance.ReturnedCostSynchronizationService;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.wip.WipLedgerEntries;
import com.cretas.aims.service.yield.OrderCostBreakdownService;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.argThat;

@DisplayName("ProductionPlan 六扇门结构化结单")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProductionPlanSettlementTest {

    private static final String FACTORY_ID = "F006";
    private static final String PLAN_ID = "PP-SETTLE-1";

    @Mock private ProductionPlanRepository productionPlanRepository;
    @Mock private ProductionBatchRepository productionBatchRepository;
    @Mock private MaterialBatchRepository materialBatchRepository;
    @Mock private MaterialConsumptionRepository materialConsumptionRepository;
    @Mock private ProductionPlanBatchUsageRepository planBatchUsageRepository;
    @Mock private ProductTypeRepository productTypeRepository;
    @Mock private ProductionPlanMapper productionPlanMapper;
    @Mock private ConversionRepository conversionRepository;
    @Mock private SchedulingService schedulingService;
    @Mock private ProductionLineRepository productionLineRepository;
    @Mock private UserRepository userRepository;
    @Mock private ExcelUtil excelUtil;
    @Mock private SalesOrderRepository salesOrderRepository;
    @Mock private SalesOrderItemRepository salesOrderItemRepository;
    @Mock private BomService bomService;
    @Mock private ProductionSettlementRepository productionSettlementRepository;
    @Mock private ProductionSettlementOutputLineRepository productionSettlementOutputLineRepository;
    @Mock private ProductionInterimSettlementRepository productionInterimSettlementRepository;
    @Mock private ProductionSettlementConsumptionRepository productionSettlementConsumptionRepository;
    @Mock private ProductionSettlementLaborRepository productionSettlementLaborRepository;
    @Mock private SemiFinishedInventoryRepository semiFinishedInventoryRepository;
    @Mock private SemiFinishedInventoryTransactionRepository semiFinishedInventoryTransactionRepository;
    @Mock private ProductionTransitLedgerRepository productionTransitLedgerRepository;
    @Mock private FinishedGoodsBatchRepository finishedGoodsBatchRepository;
    @Mock private WarehouseResolver warehouseResolver;
    @Mock private BomRecipeRepository bomRecipeRepository;
    @Mock private BomRecipeItemRepository bomRecipeItemRepository;
    @Mock private InventoryLowStockEventPublisher inventoryLowStockEventPublisher;
    @Mock private ApplicationEventPublisher applicationEventPublisher;
    @Mock private OrderCostBreakdownService orderCostBreakdownService;
    @Mock private ProductionCostConsistency productionCostConsistency;
    @Mock private ReturnedCostSynchronizationService returnedCostSynchronizationService;
    // R2 (2026-07-04): 结单族 process-row SFI/FG 投料扣减依赖 (其它测试不 set → null → deduct no-op, 零回归)
    @Mock private com.cretas.aims.repository.ProcessSheetRowRepository processSheetRowRepository;
    @Mock private com.cretas.aims.service.wip.WipInventoryService wipInventoryService;
    @Mock private com.cretas.aims.service.inventory.FinishedGoodsFeedService finishedGoodsFeedService;
    @Mock private WorkshopReportReservationService workshopReservationService;
    @Mock private com.cretas.aims.service.bom.BomWorkflowRevisionService bomWorkflowRevisionService;
    @Mock private CustomerSuppliedSettlementCoverageGuard customerSuppliedSettlementCoverageGuard;
    @Mock private RawMaterialTypeRepository rawMaterialTypeRepository;
    @Mock private com.cretas.aims.service.unit.UnitContractService unitContractService;

    private final com.fasterxml.jackson.databind.ObjectMapper r2Mapper =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private ProductionPlanServiceImpl service;

    @Mock private com.cretas.aims.service.production.ReportedOutputCostAllocationService reportedOutputCosts;

    private com.cretas.aims.security.AuthenticatedActor.ActorScope actorScope;

    @org.junit.jupiter.api.AfterEach
    void clearActor() {
        actorScope.close();
    }

    @BeforeEach
    void setUp() {
        actorScope = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(
                new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 10L, FACTORY_ID, "production_manager"));
        // 结单一律走悲观锁; 各用例只打桩 findByIdAndFactoryId 时, 取到的是同一个计划。
        org.mockito.Mockito.lenient().when(productionPlanRepository.findByIdForUpdate(PLAN_ID)).thenAnswer(invocation ->
                productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID));
        org.mockito.Mockito.lenient().when(unitContractService.storageUnit(anyString(), anyString())).thenAnswer(invocation ->
                com.cretas.aims.service.unit.impl.UnitContractServiceImpl
                        .crossLanguageCode(invocation.getArgument(1)));
        service = new ProductionPlanServiceImpl(
                productionPlanRepository, productionBatchRepository,
                materialBatchRepository, materialConsumptionRepository, planBatchUsageRepository,
                productTypeRepository, productionPlanMapper, conversionRepository, schedulingService,
                productionLineRepository, userRepository, excelUtil,
                salesOrderRepository, salesOrderItemRepository);
        // 人工补录要 production:read_write; 这里的用例不测权限本身
        com.cretas.aims.service.PermissionService permissionService =
                org.mockito.Mockito.mock(com.cretas.aims.service.PermissionService.class);
        org.mockito.Mockito.lenient().when(permissionService.hasPermission(any(), anyString())).thenReturn(true);
        org.mockito.Mockito.lenient().when(userRepository.findById(any()))
                .thenReturn(Optional.of(new com.cretas.aims.entity.User()));
        org.mockito.Mockito.lenient().when(userRepository.findByIdAndFactoryId(10L, FACTORY_ID))
                .thenAnswer(invocation -> userRepository.findById(10L));
        ReflectionTestUtils.setField(service, "permissionService", permissionService);
        ReflectionTestUtils.setField(service, "productionSettlementRepository", productionSettlementRepository);
        ReflectionTestUtils.setField(service, "intermediateOwnershipGuard", org.mockito.Mockito.mock(com.cretas.aims.service.processentry.IntermediateOwnershipGuard.class));
        ReflectionTestUtils.setField(service, "productionSettlementOutputLineRepository",
                productionSettlementOutputLineRepository);
        ReflectionTestUtils.setField(service, "productionInterimSettlementRepository", productionInterimSettlementRepository);
        ReflectionTestUtils.setField(service, "productionSettlementConsumptionRepository", productionSettlementConsumptionRepository);
        ReflectionTestUtils.setField(service, "productionSettlementLaborRepository", productionSettlementLaborRepository);
        ReflectionTestUtils.setField(service, "semiFinishedInventoryRepository", semiFinishedInventoryRepository);
        ReflectionTestUtils.setField(service, "semiFinishedInventoryTransactionRepository",
                semiFinishedInventoryTransactionRepository);
        when(semiFinishedInventoryTransactionRepository.save(any(SemiFinishedInventoryTransaction.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        ReflectionTestUtils.setField(service, "productionTransitLedgerRepository", productionTransitLedgerRepository);
        ReflectionTestUtils.setField(service, "finishedGoodsBatchRepository", finishedGoodsBatchRepository);
        // B325: 召回关联判断 (未召回 ⇒ false), 让结单/调入/调整走原有可售路径。
        ReflectionTestUtils.setField(service, "finishedGoodsRecallGuard",
                org.mockito.Mockito.mock(com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class));
        ReflectionTestUtils.setField(service, "warehouseResolver", warehouseResolver);
        ReflectionTestUtils.setField(service, "bomRecipeRepository", bomRecipeRepository);
        ReflectionTestUtils.setField(service, "bomRecipeItemRepository", bomRecipeItemRepository);
        ReflectionTestUtils.setField(service, "inventoryLowStockEventPublisher", inventoryLowStockEventPublisher);
        ReflectionTestUtils.setField(service, "applicationEventPublisher", applicationEventPublisher);
        ReflectionTestUtils.setField(service, "orderCostBreakdownService", orderCostBreakdownService);
        ReflectionTestUtils.setField(service, "productionCostConsistency", productionCostConsistency);
        ReflectionTestUtils.setField(service, "returnedCostSynchronizationService",
                returnedCostSynchronizationService);
        ReflectionTestUtils.setField(service, "processSheetRowRepository", processSheetRowRepository);
        ReflectionTestUtils.setField(service, "workshopReservationService", workshopReservationService);
        ReflectionTestUtils.setField(service, "customerSuppliedSettlementCoverageGuard",
                customerSuppliedSettlementCoverageGuard);
        ReflectionTestUtils.setField(service, "rawMaterialTypeRepository", rawMaterialTypeRepository);
        ReflectionTestUtils.setField(service, "unitContractService", unitContractService);
        lenient().when(conversionRepository.findAll()).thenReturn(Collections.emptyList());
        lenient().when(workshopReservationService.releaseForPlan(any(), any()))
                .thenReturn(BigDecimal.ZERO);
        lenient().when(customerSuppliedSettlementCoverageGuard.audit(any(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(2));
    }

    @Test void workflowSettlementReusesVerifiedReportedAllocationWhenBomHasNoRatio() {
        ProductionPlan plan = plan();
        var request = reportedAllocationRequest(plan);
        ReflectionTestUtils.setField(service, "reportedOutputCostAllocationService", reportedOutputCosts);
        when(reportedOutputCosts.resolve(FACTORY_ID, PLAN_ID, request.getTerminalOutputs()))
                .thenReturn(Map.of("FG-A", new BigDecimal("33.333333"), "FG-B", new BigDecimal("66.666667")));
        var settlement = new ProductionSettlement(); settlement.setId("SETTLEMENT-COST-REPORTED");
        ReflectionTestUtils.invokeMethod(service, "persistWorkflowSettlementOutputs", FACTORY_ID, plan, settlement, request);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ProductionSettlementOutputLine>> captured = ArgumentCaptor.forClass(List.class);
        verify(productionSettlementOutputLineRepository).saveAll(captured.capture());
        var lines = captured.getValue();
        assertEquals(2, lines.size());
        assertEquals(new BigDecimal("33.333333"), lines.get(0).getCostAllocationRatio());
        assertEquals(new BigDecimal("66.666667"), lines.get(1).getCostAllocationRatio());
        lines.forEach(line -> line.setReceivedQuantity(BigDecimal.ONE));
        ReflectionTestUtils.invokeMethod(service, "allocateWorkflowOutputCostsFromTotal", new BigDecimal("12"), lines);
        assertEquals(0, new BigDecimal("4").compareTo(lines.get(0).getAllocatedCost()));
        assertEquals(0, new BigDecimal("8").compareTo(lines.get(1).getAllocatedCost()));
        assertEquals(0, new BigDecimal("12").compareTo(lines.stream().map(ProductionSettlementOutputLine::getAllocatedCost)
                .reduce(BigDecimal.ZERO, BigDecimal::add)));
    }

    @Test void authoredBomRatiosRemainAuthoritativeWithoutReportedBridge() {
        ProductionPlan plan = plan(); var request = reportedAllocationRequest(plan);
        ReflectionTestUtils.setField(service, "reportedOutputCostAllocationService", reportedOutputCosts);
        bomRecipeRepository.findById("bom-reported-a").orElseThrow().setCostAllocationRatio(new BigDecimal("40"));
        bomRecipeRepository.findById("bom-reported-b").orElseThrow().setCostAllocationRatio(new BigDecimal("60"));
        var settlement = new ProductionSettlement(); settlement.setId("authored");
        ReflectionTestUtils.invokeMethod(service, "persistWorkflowSettlementOutputs", FACTORY_ID, plan, settlement, request);
        org.mockito.Mockito.verifyNoInteractions(reportedOutputCosts);
    }

    @Test void unverifiedReportedAllocationStopsSettlementBeforeOutputWrites() {
        ProductionPlan plan = plan(); var request = reportedAllocationRequest(plan);
        ReflectionTestUtils.setField(service, "reportedOutputCostAllocationService", reportedOutputCosts);
        when(reportedOutputCosts.resolve(FACTORY_ID, PLAN_ID, request.getTerminalOutputs()))
                .thenThrow(new BusinessException(409, "正式报工分摊事实无法核实"));
        assertThrows(BusinessException.class, () -> ReflectionTestUtils.invokeMethod(service,
                "persistWorkflowSettlementOutputs", FACTORY_ID, plan, new ProductionSettlement(), request));
        verify(productionSettlementOutputLineRepository, never()).saveAll(anyList());
    }

    private ProductionSettlementRequest reportedAllocationRequest(ProductionPlan plan) {
        ReflectionTestUtils.setField(service, "bomWorkflowRevisionService", bomWorkflowRevisionService);
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setSelectedWorkflowRevisionId(4403L); plan.setSelectedWorkflowRevisionHash("reported-hash");
        plan.setSelectedBomFamilyId("reported-family");
        plan.setSelectedBomRecipeIdsByProduct(Map.of("FG-A","bom-reported-a","FG-B","bom-reported-b"));
        plan.setSelectedBomVersionsByProduct(Map.of("FG-A",1,"FG-B",1));
        plan.setWorkflowOutputUnitsByProduct(Map.of("FG-A","盒","FG-B","盒"));
        List<ProductionSettlementRequest.OutputLine> outputs = new java.util.ArrayList<>();
        for (String suffix : List.of("A", "B")) {
            String sku = "FG-"+suffix, recipeId = "bom-reported-"+suffix.toLowerCase();
            var recipe = BomRecipe.builder().id(recipeId).factoryId(FACTORY_ID).productTypeId(sku).version(1)
                    .bomFamilyId("reported-family").workflowRevisionId(4403L).workflowRevisionHash("reported-hash")
                    .targetTerminalNodeId("terminal-"+suffix).outputRole(suffix.equals("A") ? BomRecipe.OutputRole.MAIN : BomRecipe.OutputRole.CO_PRODUCT)
                    .outputUnit("盒").build();
            org.mockito.Mockito.lenient().when(bomRecipeRepository.findById(recipeId)).thenReturn(Optional.of(recipe));
            org.mockito.Mockito.lenient().when(bomWorkflowRevisionService.resolveOutputCostPolicy(FACTORY_ID, recipe))
                    .thenReturn(com.cretas.aims.service.bom.BomWorkflowRevisionService.OutputCostPolicy.ALLOCATION_RATIO);
            outputs.add(ProductionSettlementRequest.OutputLine.builder().productTypeId(sku).batchNumber("BATCH-"+suffix)
                    .quantity(BigDecimal.ONE).unit("盒").materialNodeId("terminal-"+suffix).workflowPortId("port-"+suffix).build());
        }
        return ProductionSettlementRequest.builder().terminalOutputs(outputs).build();
    }

    @Test
    @DisplayName("F006 旧 complete 入口必须提示走核对结单")
    void completeProduction_f006RequiresSettlement() {
        ProductionPlan plan = plan();
        when(productionPlanRepository.lockStatusForUpdate(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan.getStatus().name()));
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.completeProduction(FACTORY_ID, PLAN_ID, new BigDecimal("90"), 1309L, null));

        assertEquals(409, ex.getCode());
        assertEquals("PRODUCTION_SETTLEMENT_REQUIRED", ex.getErrorCode());
        verify(productionBatchRepository, never()).findByFactoryIdAndProductionPlanId(any(), any());
    }

    @Test
    @DisplayName("超计划产量未选择原因时拒绝结单")
    void settleProduction_overPlanWithoutReason_rejected() {
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan()));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-1")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());

        ProductionSettlementRequest request = baseRequest();
        request.setActualFinishedQuantity(new BigDecimal("120"));
        request.setQuantityVarianceReason(null);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L));

        assertEquals("PRODUCTION_OVER_PLAN_REASON_REQUIRED", ex.getErrorCode());
        verify(productionSettlementRepository, never()).save(any());
    }

    @Test
    void settlementUninspectedWarningAndBlockPrecedeReservationRelease() {
        ProductionPlan plan = plan();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        var product = new com.cretas.aims.entity.ProductType();
        product.setInspectionRequired(true);
        when(productTypeRepository.findByIdAndFactoryId("PT-1", FACTORY_ID)).thenReturn(Optional.of(product));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID)).thenReturn(java.util.List.of(new com.cretas.aims.entity.ProductionBatch()));
        var thresholds = org.mockito.Mockito.mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        when(thresholds.getString(any(), any(), any())).thenReturn("REMIND", "BLOCK");
        ReflectionTestUtils.setField(service, "completionInspectionGuard",
                new CompletionInspectionGuard(productTypeRepository, productionBatchRepository, thresholds));
        var request = baseRequest();
        var warning = assertThrows(BusinessException.class, () -> service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L));
        assertEquals("COMPLETION_UNINSPECTED_CONFIRM_REQUIRED", warning.getErrorCode());
        verify(workshopReservationService, never()).releaseForPlan(any(), any());
        verify(productionSettlementRepository, never()).save(any());
        request.setConfirmUninspected(true);
        var block = assertThrows(BusinessException.class, () -> service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L));
        assertEquals("COMPLETION_UNINSPECTED_BLOCKED", block.getErrorCode());
        assertEquals(ProductionPlanStatus.IN_PROGRESS, plan.getStatus());
        verify(workshopReservationService, never()).releaseForPlan(any(), any());
    }

    @Test
    @DisplayName("结单保存原料+半成品+人效并完成计划")
    void settleProduction_validRequest_savesSettlementAndCompletesPlan() {
        ProductionPlan plan = plan();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-1")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        MaterialBatch batch = materialBatch();
        SemiFinishedInventory wip = wip();
        when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(materialBatchRepository.findByIdAndFactoryIdForUpdate("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(semiFinishedInventoryRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(wip));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        stubCurrentBom("RM-1");
        when(materialBatchRepository.save(any(MaterialBatch.class))).thenAnswer(inv -> inv.getArgument(0));
        when(semiFinishedInventoryRepository.save(any(SemiFinishedInventory.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementConsumptionRepository.saveAll(anyList()))
                .thenAnswer(inv -> assignSettlementConsumptionIds(inv.getArgument(0)));
        when(productionSettlementLaborRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        ProductionSettlementResponse response = service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L);

        assertEquals(ProductionPlanStatus.COMPLETED, plan.getStatus());
        assertEquals(new BigDecimal("90"), plan.getActualQuantity());
        assertEquals("PENDING_WAREHOUSE_RECEIPT", response.getPostingStatus());
        assertEquals(new BigDecimal("90"), response.getActualFinishedQuantity());
        assertTrue(response.getWarnings().get(0).contains("仓库确认实收"));
        assertEquals(new BigDecimal("16"), batch.getUsedQuantity());
        assertEquals(new BigDecimal("5"), wip.getConsumedQuantity());
        assertEquals(new BigDecimal("3"), wip.getAvailableQuantity());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ProductionSettlementConsumption>> consumptionCaptor =
                ArgumentCaptor.forClass((Class<List<ProductionSettlementConsumption>>) (Class<?>) List.class);
        verify(productionSettlementConsumptionRepository).saveAll(consumptionCaptor.capture());
        ProductionSettlementConsumption persistedSemi = consumptionCaptor.getValue().stream()
                .filter(line -> "SEMI_FINISHED".equals(line.getSourceType()))
                .findFirst().orElseThrow();
        assertEquals("WIP-001", persistedSemi.getBatchNumber());
        assertEquals("kg", persistedSemi.getUnit());
        ArgumentCaptor<SemiFinishedInventoryTransaction> outCaptor =
                ArgumentCaptor.forClass(SemiFinishedInventoryTransaction.class);
        verify(semiFinishedInventoryTransactionRepository).save(outCaptor.capture());
        SemiFinishedInventoryTransaction out = outCaptor.getValue();
        assertEquals(SemiFinishedInventoryTransaction.TxnType.OUT, out.getTxnType());
        assertEquals(SemiFinishedInventoryTransaction.SourceType.SECONDARY_CONSUME, out.getSourceType());
        assertEquals(new BigDecimal("-5"), out.getQuantity());
        assertEquals(new BigDecimal("3"), out.getBalanceAfter());
        assertEquals(10L, out.getOperatorId());
        assertTrue(out.getSourceRef().startsWith(WipLedgerEntries.SETTLEMENT_CONSUMPTION_REF_PREFIX));
        verify(productionSettlementLaborRepository).saveAll(anyList());
        verify(materialBatchRepository).save(batch);
        verify(semiFinishedInventoryRepository).save(wip);
        verify(inventoryLowStockEventPublisher).publishIfLowStock(FACTORY_ID, batch, "OUT");
        verify(applicationEventPublisher).publishEvent(argThat(event ->
                event instanceof com.cretas.aims.event.ProductionSettledEvent settled
                        && FACTORY_ID.equals(settled.getFactoryId())
                        && PLAN_ID.equals(settled.getPlanId())
                        && "PT-1".equals(settled.getProductTypeId())
                        && settled.getSettlementId() != null));
        // 结单族根修 (#1216↔#1217): plan() sourceType=null (非 SAFETY_STOCK) → 结单时给报工消耗行打戳,
        //   使 interimSettledAt IS NULL 统一 = 待扣减 (关单守卫/盘点减除据此对结单族不再误判)。
        verify(materialConsumptionRepository).stampInterimSettledForPlan(eq(FACTORY_ID), eq(PLAN_ID), any());
    }

    @Test
    @DisplayName("🔒🔒 Gap1: SAFETY_STOCK 存货计划走结单 → 400 拒绝 (须走小结; 结单的 postConsumptionToInventory 会再扣一次=原料双重扣减)")
    void settleProduction_safetyStockPlan_rejected() {
        // 存货生产 (SAFETY_STOCK) 逐批小结已扣 usedQuantity; 若放行结单, postConsumptionToInventory 再扣一次
        //   → 原料双重扣减 + 财务口径腐蚀。UI 隐藏结单按钮但 API 开放, 服务层必须锁死。此前只有 line 1619
        //   的防御性"不打戳"分支 (提前打戳会漏扣), 现在从前门直接 400 拒收, 该分支对 SAFETY_STOCK 不再可达。
        ProductionPlan plan = plan();
        plan.setSourceType(com.cretas.aims.entity.enums.PlanSourceType.SAFETY_STOCK);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-1")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L));

        assertEquals(400, ex.getCode(), "存货计划结单应 400");
        assertEquals("SAFETY_STOCK_MUST_INTERIM_SETTLE", ex.getErrorCode());
        // 关键: 越过守卫前就拒收 — 无任何扣减/入库/打戳副作用
        verify(productionSettlementRepository, never()).save(any());
        verify(materialBatchRepository, never()).save(any());
        verify(materialConsumptionRepository, never()).stampInterimSettledForPlan(any(), any(), any());
    }

    // ─────────────────────────────────────────────────────────────
    // R2 (2026-07-04): 结单族 process-row SFI/FG 投料严格扣减 (防 phantom 库存腐蚀)
    // ─────────────────────────────────────────────────────────────

    /** R2 wiring: 注入 process-row / SFI / FG 扣减依赖 + 结单保存链 stubs (plan 已 stub findByIdAndFactoryId)。 */
    private void wireR2(ProductionPlan plan, ProcessSheetRow... rows) {
        ReflectionTestUtils.setField(service, "processSheetRowRepository", processSheetRowRepository);
        ReflectionTestUtils.setField(service, "wipInventoryService", wipInventoryService);
        ReflectionTestUtils.setField(service, "intermediateOwnershipGuard", org.mockito.Mockito.mock(com.cretas.aims.service.processentry.IntermediateOwnershipGuard.class));
        ReflectionTestUtils.setField(service, "finishedGoodsFeedService", finishedGoodsFeedService);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-r2")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementConsumptionRepository.saveAll(anyList()))
                .thenAnswer(inv -> assignSettlementConsumptionIds(inv.getArgument(0)));
        when(productionSettlementLaborRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of(rows));
        // isCrossUnitPlan (validateSettlementRequest) → 空批次列表 → false (跳过超产裸比)
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(new java.util.ArrayList<>());
    }

    @SuppressWarnings("unchecked")
    private List<ProductionSettlementConsumption> assignSettlementConsumptionIds(Object value) {
        List<ProductionSettlementConsumption> lines = (List<ProductionSettlementConsumption>) value;
        long nextId = 1L;
        for (ProductionSettlementConsumption line : lines) {
            if (line.getId() == null) {
                line.setId(nextId++);
            }
        }
        return lines;
    }

    /** 结单请求: 无原料/半成品消耗行 (聚焦 process-row 投料扣减), finished 90 (<计划100, 无需超产原因)。 */
    private ProductionSettlementRequest r2Request(List<ProductionSettlementRequest.ConsumptionLine> semi) {
        return ProductionSettlementRequest.builder()
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .idempotencyKey("idem-r2")
                .actualFinishedQuantity(new BigDecimal("90"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO)
                .rawMaterialConsumptions(new java.util.ArrayList<>())
                .semiFinishedConsumptions(semi)
                .materialVarianceReason("无差异")        // 无原料消耗行时过 validateSettlementRequest
                .laborDeferredReason("工时稍后补录")       // 无工时段时过 validateSettlementRequest
                .laborSegments(new java.util.ArrayList<>())
                .build();
    }

    /** 一行 process-row: 单条 SFI 或 FG 投料 upstreamSource。 */
    private ProcessSheetRow feedRow(String srcBatchNo, String feedKg, boolean semi, boolean fg) {
        return feedRow(srcBatchNo, feedKg, semi, fg, fg);
    }

    private ProcessSheetRow feedRow(String srcBatchNo, String feedKg, boolean semi, boolean fg, boolean finishedOutput) {
        ProcessSheetRowRequest req = new ProcessSheetRowRequest();
        req.setClientRowId("r-" + srcBatchNo);
        req.setProcessCode("qidiao");
        req.setProcessOrder(9);
        req.setProductTypeId("PT-1");
        req.setFinished(finishedOutput);
        req.setOutputQuantity(new BigDecimal("10"));
        ProcessSheetRowRequest.UpstreamRef ref = new ProcessSheetRowRequest.UpstreamRef();
        ref.setSourceBatchNumber(srcBatchNo);
        ref.setFeedQuantityKg(new BigDecimal(feedKg));
        ref.setSemiFinished(semi);
        ref.setFinishedGoods(fg);
        req.setUpstreamSources(List.of(ref));
        ProcessSheetRow row = new ProcessSheetRow();
        row.setFactoryId(FACTORY_ID);
        row.setPlanId(PLAN_ID);
        row.setBatchId(555L);
        row.setBatchNumber("CLK-B-" + srcBatchNo);
        row.setRowStatus("SAVED");
        try {
            row.setRowPayload(r2Mapper.writeValueAsString(req));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return row;
    }

    @Test
    @DisplayName("R2 结单族: process-row 的 SFI/FG 投料被严格扣减 (防 phantom); prefill 留空的投料不再永不扣")
    void settleProduction_deductsProcessSheetSfiAndFgFeeds() {
        wireR2(plan(),
                feedRow("SFI-STOCK", "30", true, false),
                feedRow("FG-STOCK", "20", false, true));
        when(wipInventoryService.consumeClerkSemiStrict(eq(FACTORY_ID), any(), eq("SFI-STOCK"), any()))
                .thenAnswer(inv -> inv.getArgument(3));
        when(finishedGoodsFeedService.consumeForFeedStrict(eq(FACTORY_ID), any(), eq("FG-STOCK"), any(), eq("kg")))
                .thenAnswer(inv -> inv.getArgument(3));

        // 无手工 SFI 领用 → 自动从 process-row 扣
        service.settleProduction(FACTORY_ID, PLAN_ID, r2Request(new java.util.ArrayList<>()), 10L);

        verify(wipInventoryService).consumeClerkSemiStrict(FACTORY_ID, Owner.COMPANY, "SFI-STOCK", new BigDecimal("30"));
        verify(finishedGoodsFeedService).consumeForFeedStrict(FACTORY_ID, Owner.COMPANY, "FG-STOCK", new BigDecimal("20"), "kg");
    }

    @Test
    @DisplayName("R2 exactly-once: 正式报工已扣的回料在结单时不得二次扣减")
    void settleProduction_doesNotRedeductReworkConsumedAtSubmit() {
        ProcessSheetRow alreadyConsumed = feedRow("SFI-REWORK", "1", true, false);
        try {
            ProcessSheetRowRequest payload = r2Mapper.readValue(
                    alreadyConsumed.getRowPayload(), ProcessSheetRowRequest.class);
            payload.getUpstreamSources().get(0).setStockConsumedAtSubmit(true);
            payload.getUpstreamSources().get(0).setSemiFeedDeduction(
                    new ProcessSheetRowRequest.SemiFeedDeduction(BigDecimal.ONE, BigDecimal.ONE));
            alreadyConsumed.setRowPayload(r2Mapper.writeValueAsString(payload));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        wireR2(plan(), alreadyConsumed);

        service.settleProduction(FACTORY_ID, PLAN_ID, r2Request(new java.util.ArrayList<>()), 10L);

        verify(wipInventoryService, never()).consumeClerkSemiStrict(
                FACTORY_ID, Owner.COMPANY, "SFI-REWORK", new BigDecimal("1"));
    }

    @Test
    @DisplayName("R2 定点覆盖: 手工补录其他 SFI 不得全局跳过 process-row SFI 自动扣")
    void settleProduction_manualDifferentSemiDoesNotSkipAutoSfi() {
        wireR2(plan(),
                feedRow("SFI-STOCK", "30", true, false),
                feedRow("FG-STOCK", "20", false, true));
        when(finishedGoodsFeedService.consumeForFeedStrict(eq(FACTORY_ID), any(), eq("FG-STOCK"), any(), eq("kg")))
                .thenAnswer(inv -> inv.getArgument(3));
        // 手工补录的是 WIP-001，并非 process-row 的 SFI-STOCK；不得把无关自动扣一并跳过。
        SemiFinishedInventory wip = wip();
        when(semiFinishedInventoryRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(wip));
        when(semiFinishedInventoryRepository.save(any(SemiFinishedInventory.class))).thenAnswer(inv -> inv.getArgument(0));
        List<ProductionSettlementRequest.ConsumptionLine> manual = List.of(
                ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(7L).quantity(new BigDecimal("5")).unit("kg").build());

        service.settleProduction(FACTORY_ID, PLAN_ID, r2Request(manual), 10L);

        verify(wipInventoryService).consumeClerkSemiStrict(FACTORY_ID, Owner.COMPANY, "SFI-STOCK", new BigDecimal("30"));
        verify(finishedGoodsFeedService).consumeForFeedStrict(FACTORY_ID, Owner.COMPANY, "FG-STOCK", new BigDecimal("20"), "kg");
    }

    @Test
    @DisplayName("R2 定点覆盖: 手工补录同一 SFI 时仅跳过该来源自动扣")
    void settleProduction_manualMatchingSemiSkipsOnlyMatchingAutoSfi() {
        // 投入来自库存半成品，产出是本计划的正式成品批次，订单成本按产出批次读取投料行。
        ProcessSheetRow matching = feedRow("SFI-STOCK", "30", true, false, true);
        ProcessSheetRow other = feedRow("SFI-OTHER", "10", true, false, true);
        other.setBatchId(556L);
        wireR2(plan(), matching, other);
        ProductionBatch first = receiptBatch(matching.getBatchNumber(), "10");
        first.setId(matching.getBatchId());
        first.setBatchType("REGULAR");
        ProductionBatch second = receiptBatch(other.getBatchNumber(), "10");
        second.setId(other.getBatchId());
        second.setBatchType("REGULAR");
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(new java.util.ArrayList<>(List.of(first, second)));
        when(wipInventoryService.consumeClerkSemiStrict(eq(FACTORY_ID), any(), eq("SFI-OTHER"), any()))
                .thenAnswer(inv -> inv.getArgument(3));
        SemiFinishedInventory wip = wip();
        wip.setIntermediateBatchNo("SFI-STOCK");
        wip.setAvailableQuantity(new BigDecimal("40"));
        var source = org.mockito.Mockito.mock(SemiFinishedInventoryRepository.SourceRef.class);
        when(source.getFactoryId()).thenReturn(FACTORY_ID);
        when(source.getIntermediateBatchNo()).thenReturn("SFI-STOCK");
        when(source.getUnit()).thenReturn("kg");
        when(semiFinishedInventoryRepository.findSourceRefById(7L)).thenReturn(Optional.of(source));
        when(wipInventoryService.resolveSemiFeedQtyInSourceUnit(FACTORY_ID, "SFI-STOCK", new BigDecimal("30")))
                .thenReturn(new BigDecimal("30"));
        when(semiFinishedInventoryRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(wip));
        when(semiFinishedInventoryRepository.findById(7L)).thenReturn(Optional.of(wip));
        when(semiFinishedInventoryRepository.save(any(SemiFinishedInventory.class))).thenAnswer(inv -> inv.getArgument(0));
        List<ProductionSettlementRequest.ConsumptionLine> manual = List.of(
                ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(7L).quantity(new BigDecimal("30")).unit("kg").build());

        service.settleProduction(FACTORY_ID, PLAN_ID, r2Request(manual), 10L);

        verify(wipInventoryService, never()).consumeClerkSemiStrict(FACTORY_ID, Owner.COMPANY, "SFI-STOCK", new BigDecimal("30"));
        verify(wipInventoryService).consumeClerkSemiStrict(FACTORY_ID, Owner.COMPANY, "SFI-OTHER", new BigDecimal("10"));
        assertEquals(0, new BigDecimal("30").compareTo(wip.getConsumedQuantity()));
    }

    @Test
    @DisplayName("R2 守卫: SAFETY_STOCK 计划走结单不自动扣 process-row 投料 (扣减由小结完成, 防双扣)")
    void settleProduction_safetyStockDoesNotAutoDeductFeeds() {
        ProductionPlan plan = plan();
        plan.setSourceType(com.cretas.aims.entity.enums.PlanSourceType.SAFETY_STOCK);
        wireR2(plan, feedRow("SFI-STOCK", "30", true, false));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, r2Request(new java.util.ArrayList<>()), 10L));

        assertTrue(ex.getMessage().contains("小结"), "safety-stock settlement must direct users to batch settlement");
        verify(wipInventoryService, never()).consumeClerkSemiStrict(any(), any(), any(), any());
        verify(finishedGoodsFeedService, never()).consumeForFeedStrict(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("#1590 遗留: 结单实际领用的原料批次已被冻结 (质检中) / 判不合格 → 409 中文原因, 不扣料; 过期照扣")
    void settleProduction_heldOrDefectiveRawBatch_rejectedWithChineseReason() {
        for (com.cretas.aims.entity.enums.MaterialBatchStatus st : new com.cretas.aims.entity.enums.MaterialBatchStatus[]{
                com.cretas.aims.entity.enums.MaterialBatchStatus.INSPECTING,
                com.cretas.aims.entity.enums.MaterialBatchStatus.DEFECTIVE,
                com.cretas.aims.entity.enums.MaterialBatchStatus.EXPIRED}) {
            ProductionPlan plan = plan();
            when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
            when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                    FACTORY_ID, PLAN_ID, "idem-1")).thenReturn(Optional.empty());
            when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                    FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
            MaterialBatch batch = materialBatch();
            batch.setStatus(st);
            SemiFinishedInventory wip = wip();
            when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
            when(materialBatchRepository.findByIdAndFactoryIdForUpdate("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
            when(semiFinishedInventoryRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(wip));
            when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
            stubCurrentBom("RM-1");
            when(materialBatchRepository.save(any(MaterialBatch.class))).thenAnswer(inv -> inv.getArgument(0));
            when(semiFinishedInventoryRepository.save(any(SemiFinishedInventory.class))).thenAnswer(inv -> inv.getArgument(0));
            when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
            when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
            when(productionSettlementConsumptionRepository.saveAll(anyList()))
                    .thenAnswer(inv -> assignSettlementConsumptionIds(inv.getArgument(0)));
            when(productionSettlementLaborRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

            if (st == com.cretas.aims.entity.enums.MaterialBatchStatus.EXPIRED) {
                // 阳性对照: 过期由领料那一步把关, 结单补记已经发生的领用照扣 (与报工 assertReportable 同口径)
                service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L);
                assertEquals(new BigDecimal("16"), batch.getUsedQuantity());
                continue;
            }
            BigDecimal usedBefore = batch.getUsedQuantity();
            BusinessException ex = assertThrows(BusinessException.class,
                    () -> service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L), st.name());
            assertEquals(409, ex.getCode(), st.name());
            assertTrue(ex.getMessage().contains(st.getDisplayName()), ex.getMessage());
            assertTrue(ex.getActionHint() != null && ex.getActionHint().contains("撤销") && ex.getActionHint().contains("质检放行"),
                    "过账场景提示要说清怎么解: " + ex.getActionHint());
            assertEquals(0, batch.getUsedQuantity().compareTo(usedBefore), "不扣料: " + batch.getUsedQuantity());
        }
    }

    @Test
    @DisplayName("结单原料批次在无关仓库 (成品仓/研发库) 时拒绝扣料")
    void settleProduction_rawBatchInUnrelatedWarehouse_rejected() {
        // 无关仓库 = 非原料仓/物流仓 (isRawOrLogisticsWarehouse=false) 且非生产仓 (isWorkshopWarehouse=false),
        // 如成品仓 (FINISHED) / 研发库 (RD)。结单闸仍须拒收, 防结单从无关仓库扣错料。
        ProductionPlan plan = plan();
        MaterialBatch batch = materialBatch();
        batch.setWarehouseId("WH-FG-ID");
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-1")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        when(warehouseResolver.isRawOrLogisticsWarehouse(FACTORY_ID, "WH-FG-ID")).thenReturn(false);
        when(warehouseResolver.isWorkshopWarehouse(FACTORY_ID, "WH-FG-ID")).thenReturn(false);
        stubCurrentBom("RM-1");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L));

        assertEquals("PRODUCTION_RAW_WAREHOUSE_REQUIRED", ex.getErrorCode());
        verify(productionSettlementRepository, never()).save(any());
    }

    @Test
    @DisplayName("结单接受生产仓 (WORKSHOP/WH-WKS) 批次 — 领料→调拨→生产仓→报工→结单 料流打通")
    void settleProduction_workshopBatchFromRequisition_accepted() {
        // 料流对齐 (2026-07-03): 生产领料把原料从原料仓迁到生产仓 (WORKSHOP/WH-WKS) 后, 结单预填从报工
        //   materialBatchRefs 带入的正是该 WKS 批次。此前结单闸只认原料仓单一仓 → 自我 409 拒收 (预填产出被
        //   结单拒绝的矛盾)。现结单闸放行 WORKSHOP 类型仓批次, 与逐道报工闸 (ensureRawMaterialWarehouse) 对齐。
        ProductionPlan plan = plan();
        MaterialBatch batch = materialBatch();
        batch.setWarehouseId("WH-WKS-ID");
        SemiFinishedInventory wip = wip();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-1")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(materialBatchRepository.findByIdAndFactoryIdForUpdate("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(semiFinishedInventoryRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(wip));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        // 生产仓批次: isRawOrLogisticsWarehouse=false, isWorkshopWarehouse=true → 放行。
        when(warehouseResolver.isRawOrLogisticsWarehouse(FACTORY_ID, "WH-WKS-ID")).thenReturn(false);
        when(warehouseResolver.isWorkshopWarehouse(FACTORY_ID, "WH-WKS-ID")).thenReturn(true);
        stubCurrentBom("RM-1");
        when(materialBatchRepository.save(any(MaterialBatch.class))).thenAnswer(inv -> inv.getArgument(0));
        when(semiFinishedInventoryRepository.save(any(SemiFinishedInventory.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementConsumptionRepository.saveAll(anyList()))
                .thenAnswer(inv -> assignSettlementConsumptionIds(inv.getArgument(0)));
        when(productionSettlementLaborRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        ProductionSettlementResponse response = service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L);

        // 结单成功 (200, 非 409): 计划完成 + WKS 批次精确扣减 (4 已用 + 12 本次 = 16)。
        assertEquals(ProductionPlanStatus.COMPLETED, plan.getStatus());
        assertEquals(new BigDecimal("90"), response.getActualFinishedQuantity());
        assertEquals(new BigDecimal("16"), batch.getUsedQuantity());
        verify(materialBatchRepository).save(batch);
        // #1220 结单族打戳仍触发 (plan sourceType=null 非 SAFETY_STOCK)。
        verify(materialConsumptionRepository).stampInterimSettledForPlan(eq(FACTORY_ID), eq(PLAN_ID), any());
    }

    @Test
    @DisplayName("结单原料批次不属于当前 BOM 时拒绝扣料")
    void settleProduction_rawBatchNotInCurrentBom_rejected() {
        ProductionPlan plan = plan();
        MaterialBatch batch = materialBatch();
        batch.setMaterialTypeId("RM-NOT-IN-BOM");
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-1")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        stubCurrentBom("RM-1");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L));

        assertEquals("PRODUCTION_CONSUMPTION_NOT_IN_BOM", ex.getErrorCode());
        verify(productionSettlementRepository, never()).save(any());
    }

    @Test
    @DisplayName("混 SKU 逐道预填原料按行级产品 BOM 校验")
    void settleProduction_mixedSkuRawLineUsesLineProductTypeBom() {
        ProductionPlan plan = plan();
        MaterialBatch batch = materialBatch();
        batch.setMaterialTypeId("RM-2");
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-mixed")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(materialBatchRepository.findByIdAndFactoryIdForUpdate("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        stubCurrentBomFor("PT-1", "bom-1", "RM-1");
        stubCurrentBomFor("PT-2", "bom-2", "RM-2");
        when(materialBatchRepository.save(any(MaterialBatch.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementConsumptionRepository.saveAll(anyList()))
                .thenAnswer(inv -> assignSettlementConsumptionIds(inv.getArgument(0)));
        when(productionSettlementLaborRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        ProductionSettlementRequest request = ProductionSettlementRequest.builder()
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .idempotencyKey("idem-mixed")
                .actualFinishedQuantity(new BigDecimal("90"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO)
                .laborDeferredReason("工时稍后补录")
                .rawMaterialConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .materialBatchId("MB-1")
                        .productTypeId("PT-2")
                        .quantity(new BigDecimal("12"))
                        .unit("kg")
                        .build()))
                .build();

        ProductionSettlementResponse response = service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L);

        assertEquals("PENDING_WAREHOUSE_RECEIPT", response.getPostingStatus());
        assertEquals(ProductionPlanStatus.COMPLETED, plan.getStatus());
        assertEquals(new BigDecimal("16"), batch.getUsedQuantity());
        // 结单落库 (N1 之后投料明细会再保存一次, 守的是「落了库」不是「只 save 一次」)
        verify(productionSettlementRepository, org.mockito.Mockito.atLeastOnce()).save(any(ProductionSettlement.class));
    }

    @Test
    @DisplayName("计划已 pin BOM 时消费行 product identity 不得覆盖计划成品 BOM")
    void settleProduction_pinnedBomWinsOverConsumptionLineProductIdentity() {
        ProductionPlan plan = plan();
        plan.setSelectedBomRecipeId("bom-pinned-v1");
        plan.setSelectedBomVersion(1);
        MaterialBatch batch = materialBatch();

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-pinned")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(materialBatchRepository.findByIdAndFactoryIdForUpdate("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        stubPinnedBom("bom-pinned-v1", "PT-1", 1, "RM-1");
        when(materialBatchRepository.save(any(MaterialBatch.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementConsumptionRepository.saveAll(anyList()))
                .thenAnswer(inv -> assignSettlementConsumptionIds(inv.getArgument(0)));
        when(productionSettlementLaborRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        ProductionSettlementRequest request = rawOnlyRequest("idem-pinned", "RMT_1784467467288");
        ProductionSettlementResponse response = service.settleProduction(
                FACTORY_ID, PLAN_ID, request, 10L);

        assertEquals("PENDING_WAREHOUSE_RECEIPT", response.getPostingStatus());
        assertEquals(ProductionPlanStatus.COMPLETED, plan.getStatus());
        assertEquals(new BigDecimal("16"), batch.getUsedQuantity());
        verify(bomRecipeRepository).findById("bom-pinned-v1");
        verify(bomRecipeRepository, never())
                .findByFactoryIdAndProductTypeIdAndIsCurrentTrue(any(), any());
        verify(materialBatchRepository).save(batch);
        // 结单落库 (N1 之后投料明细会再保存一次, 守的是「落了库」不是「只 save 一次」)
        verify(productionSettlementRepository, org.mockito.Mockito.atLeastOnce()).save(any(ProductionSettlement.class));
    }

    @Test
    @DisplayName("只读 eligibility 与结单写路径共同使用计划 pinned BOM")
    void getSettlementBomEligibility_usesPinnedBomSourceOfTruth() {
        ProductionPlan plan = plan();
        plan.setSelectedBomRecipeId("bom-pinned-v1");
        plan.setSelectedBomVersion(1);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        stubPinnedBom("bom-pinned-v1", "PT-1", 1, "RM-1");

        var response = service.getSettlementBomEligibility(FACTORY_ID, PLAN_ID);

        assertTrue(response.isRestricted());
        assertTrue(response.isBomFound());
        assertEquals(List.of("RM-1"), response.getMaterialTypeIds());
        verify(bomRecipeRepository).findById("bom-pinned-v1");
        verify(bomRecipeRepository, never())
                .findByFactoryIdAndProductTypeIdAndIsCurrentTrue(any(), any());
    }

    @Test
    @DisplayName("多产出 Workflow 只读 eligibility 汇总整个 pinned BOM family")
    void getSettlementBomEligibility_multiOutputUnionsEveryPinnedRecipe() {
        ProductionPlan plan = workflowPlanWithTwoOutputs();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        stubWorkflowPinnedBom("bom-a", "FG-A", "terminal-a", "RM-A");
        stubWorkflowPinnedBom("bom-b", "FG-B", "terminal-b", "RM-B");

        var response = service.getSettlementBomEligibility(FACTORY_ID, PLAN_ID);

        assertTrue(response.isRestricted());
        assertTrue(response.isBomFound());
        assertTrue(response.getMaterialTypeIds().containsAll(List.of("RM-A", "RM-B")));
    }

    @Test
    @DisplayName("同 SKU 中间节点不能冒充 pinned Workflow 终端产出")
    void getSettlementPrefill_sameSkuIntermediateAndTerminal_usesExactTerminalNode() {
        ProductionPlan plan = workflowPlanWithTwoOutputs();
        plan.setSelectedBomRecipeIdsByProduct(Map.of("FG-A", "bom-a"));
        plan.setSelectedBomVersionsByProduct(Map.of("FG-A", 2));
        plan.setWorkflowOutputUnitsByProduct(Map.of("FG-A", "box"));
        plan.setTargetFinishedGoodIds(List.of("FG-A"));
        stubWorkflowPinnedBom("bom-a", "FG-A", "terminal-a", "RM-A");

        ProcessSheetRow intermediate = feedRow("WIP-A", "1", false, false);
        intermediate.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        intermediate.setRowPayload("""
                {"clientRowId":"middle","processCode":"cook","processOrder":1,
                 "productTypeId":"FG-A","batchNumber":"WIP-A","outputQuantity":99,
                 "outputUnit":"box","unit":"box","materialNodeId":"middle-a","workflowPortId":"middle-port"}
                """);
        ProcessSheetRow terminal = feedRow("FG-A-001", "2", false, false);
        terminal.setBatchNumber("FG-A-001");
        terminal.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        terminal.setRowPayload("""
                {"clientRowId":"terminal","processCode":"pack","processOrder":2,
                 "productTypeId":"FG-A","batchNumber":"FG-A-001","outputQuantity":5,
                 "outputUnit":"box","unit":"box","materialNodeId":"terminal-a","workflowPortId":"terminal-port"}
                """);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of());
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(intermediate, terminal));

        ProductionSettlementPrefillResponse response =
                service.getSettlementPrefill(FACTORY_ID, PLAN_ID);

        assertEquals(1, response.getPrefill().getTerminalOutputs().size());
        assertEquals("FG-A-001", response.getPrefill().getTerminalOutputs().get(0).getBatchNumber());
        assertEquals(new BigDecimal("5"), response.getPrefill().getActualFinishedQuantity());
    }

    @Test
    @DisplayName("多级 DAG 原料按 Workflow 输入槽聚合，同批不同端口不合并")
    void getSettlementPrefill_multiLevelDagPreservesRawInputSlotIdentity() {
        ProductionPlan plan = workflowPlanWithTwoOutputs();
        stubWorkflowPinnedBom("bom-a", "FG-A", "terminal-a", "RM-1");
        stubWorkflowPinnedBom("bom-b", "FG-B", "terminal-b", "RM-1");
        MaterialBatch batch = materialBatch();
        when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID))
                .thenReturn(Optional.of(batch));

        ProcessSheetRow outputA = feedRow("FG-A-001", "1", false, false);
        outputA.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        outputA.setRowPayload("""
                {"clientRowId":"out-a","processCode":"pack-a","processOrder":2,
                 "productTypeId":"FG-A","batchNumber":"FG-A-001","outputQuantity":2,
                 "outputUnit":"box","unit":"box","materialNodeId":"terminal-a","workflowPortId":"terminal-port-a",
                 "rawMaterialInputs":[{"materialBatchId":"MB-1","quantity":2,"unit":"kg",
                   "materialNodeId":"raw-node-FG-A","workflowPortId":"raw-port-FG-A"}]}
                """);
        ProcessSheetRow outputB = feedRow("FG-B-001", "2", false, false);
        outputB.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        outputB.setRowPayload("""
                {"clientRowId":"out-b","processCode":"pack-b","processOrder":2,
                 "productTypeId":"FG-B","batchNumber":"FG-B-001","outputQuantity":3,
                 "outputUnit":"kg","unit":"kg","materialNodeId":"terminal-b","workflowPortId":"terminal-port-b",
                 "rawMaterialInputs":[{"materialBatchId":"MB-1","quantity":3,"unit":"kg",
                   "materialNodeId":"raw-node-FG-B","workflowPortId":"raw-port-FG-B"}]}
                """);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of());
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(outputA, outputB));

        ProductionSettlementPrefillResponse response =
                service.getSettlementPrefill(FACTORY_ID, PLAN_ID);

        assertEquals(2, response.getPrefill().getRawMaterialConsumptions().size());
        assertTrue(response.getPrefill().getRawMaterialConsumptions().stream().anyMatch(line ->
                "raw-node-FG-A".equals(line.getWorkflowMaterialNodeId())
                        && "raw-port-FG-A".equals(line.getWorkflowInputPortId())
                        && new BigDecimal("2").equals(line.getQuantity())));
        assertTrue(response.getPrefill().getRawMaterialConsumptions().stream().anyMatch(line ->
                "raw-node-FG-B".equals(line.getWorkflowMaterialNodeId())
                        && "raw-port-FG-B".equals(line.getWorkflowInputPortId())
                        && new BigDecimal("3").equals(line.getQuantity())));
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(service,
                "workflowRecipeAllowsInput", FACTORY_ID, plan, "FG-A", "RM-1",
                "raw-node-FG-A", "raw-port-FG-A"));
        assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(service,
                "workflowRecipeAllowsInput", FACTORY_ID, plan, "FG-A", "RM-1",
                "raw-node-FG-A", "wrong-port"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "5,kg,5", "1234.5678,g,1.234568", "1234.5645,g,1.234565", "0.0004,g,0"
    })
    @DisplayName("工艺单原料整批预留仍保留该行，换算到库存单位后按六位四舍五入")
    void getSettlementPrefill_processSheetIncludesOwnReservation(String quantity, String unit, String expected) {
        ProductionPlan plan = workflowPlanWithTwoOutputs();
        stubWorkflowPinnedBom("bom-a", "FG-A", "terminal-a", "RM-1");
        stubWorkflowPinnedBom("bom-b", "FG-B", "terminal-b", "RM-B");
        MaterialBatch batch = materialBatch();
        batch.setReceiptQuantity(new BigDecimal("5"));
        batch.setUsedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(new BigDecimal("5"));
        when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID))
                .thenReturn(Optional.of(batch));
        if (!"0".equals(expected)) {
            when(workshopReservationService.reservedByPlanOnBatch(FACTORY_ID, PLAN_ID, "MB-1"))
                    .thenReturn(new BigDecimal("5"));
        }

        ProcessSheetRow row = feedRow("FG-A-001", "1", false, false);
        row.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        row.setRowPayload("""
                {"clientRowId":"own-reservation","processCode":"pack-a","processOrder":2,
                 "productTypeId":"FG-A","batchNumber":"FG-A-001","outputQuantity":1,
                 "outputUnit":"box","unit":"box","materialNodeId":"terminal-a","workflowPortId":"terminal-port-a",
                 "rawMaterialInputs":[{"materialBatchId":"MB-1","quantity":%s,"unit":"%s",
                   "materialNodeId":"raw-node-FG-A","workflowPortId":"raw-port-FG-A"}]}
                """.formatted(quantity, unit));
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of());
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(row));

        ProductionSettlementPrefillResponse response = service.getSettlementPrefill(FACTORY_ID, PLAN_ID);

        if ("0".equals(expected)) {
            assertTrue(response.getPrefill().getRawMaterialConsumptions().isEmpty());
            assertTrue(response.getAudit().getIssues().stream()
                    .anyMatch(issue -> "RAW_BATCH_QUANTITY_TOO_SMALL".equals(issue.getCode())));
            return;
        }
        assertEquals(1, response.getPrefill().getRawMaterialConsumptions().size());
        assertEquals(new BigDecimal(expected),
                response.getPrefill().getRawMaterialConsumptions().get(0).getQuantity());
        assertTrue(response.getAudit().getIssues().stream()
                .noneMatch(issue -> "RAW_BATCH_INSUFFICIENT".equals(issue.getCode())));
    }

    @Test
    @DisplayName("Workflow 逐产出数量最多四位小数，拒绝静默舍入")
    void workflowOutputQuantityScale_rejectsSilentRounding() {
        BigDecimal accepted = ReflectionTestUtils.invokeMethod(service,
                "requireInventoryQuantityScale", new BigDecimal("0.1234"),
                "WORKFLOW_OUTPUT_QUANTITY_SCALE_INVALID", "Workflow 报产数量");
        assertEquals(new BigDecimal("0.1234"), accepted);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> ReflectionTestUtils.invokeMethod(service,
                        "requireInventoryQuantityScale", new BigDecimal("0.12345"),
                        "WORKFLOW_OUTPUT_QUANTITY_SCALE_INVALID", "Workflow 报产数量"));
        assertEquals("WORKFLOW_OUTPUT_QUANTITY_SCALE_INVALID", ex.getErrorCode());
    }

    @Test
    @DisplayName("缺失或错配的 pinned BOM 在任何结单写入前 fail-closed")
    void settleProduction_missingPinnedBom_rejectedBeforeAnyWrite() {
        ProductionPlan plan = plan();
        plan.setSelectedBomRecipeId("bom-missing");
        plan.setSelectedBomVersion(1);
        MaterialBatch batch = materialBatch();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-pinned-missing")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(materialBatchRepository.findByIdAndFactoryId("MB-1", FACTORY_ID)).thenReturn(Optional.of(batch));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        when(bomRecipeRepository.findById("bom-missing")).thenReturn(Optional.empty());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(
                        FACTORY_ID, PLAN_ID,
                        rawOnlyRequest("idem-pinned-missing", "RMT_1784467467288"), 10L));

        assertEquals("PRODUCTION_BOM_REQUIRED", ex.getErrorCode());
        assertEquals(ProductionPlanStatus.IN_PROGRESS, plan.getStatus());
        verify(productionSettlementRepository, never()).save(any());
        verify(productionSettlementConsumptionRepository, never()).saveAll(anyList());
        verify(materialBatchRepository, never()).save(any());
        verify(productionPlanRepository, never()).save(any());
    }

    @Test
    @DisplayName("同一幂等键重复提交返回原结单")
    void settleProduction_sameIdempotency_returnsExistingSettlement() {
        var inspectionGuard = mock(CompletionInspectionGuard.class);
        ReflectionTestUtils.setField(service, "completionInspectionGuard", inspectionGuard);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan()));
        when(productionPlanRepository.findByIdForUpdate(PLAN_ID)).thenReturn(Optional.of(plan()));
        ProductionSettlement existing = new ProductionSettlement();
        existing.setId("settlement-1");
        existing.setFactoryId(FACTORY_ID);
        existing.setProductionPlanId(PLAN_ID);
        existing.setPlanNumber("P-001");
        existing.setPlannedQuantity(new BigDecimal("100"));
        existing.setActualFinishedQuantity(new BigDecimal("90"));
        existing.setActualSemiFinishedQuantity(BigDecimal.ZERO);
        existing.setPlanStatusAfter(ProductionPlanStatus.COMPLETED);
        existing.setPostingStatus("PENDING_WAREHOUSE_RECEIPT");
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-1")).thenReturn(Optional.of(existing));

        ProductionSettlementResponse response = service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L);

        assertEquals("settlement-1", response.getSettlementId());
        assertTrue(response.getWarnings().get(0).contains("已提交过"));
        var confirmedRetry = baseRequest(); confirmedRetry.setConfirm(true);
        assertEquals("settlement-1", service.settleProduction(FACTORY_ID, PLAN_ID, confirmedRetry, 10L).getSettlementId());
        verifyNoInteractions(inspectionGuard);
        org.mockito.Mockito.verifyNoInteractions(customerSuppliedSettlementCoverageGuard);
        verify(materialBatchRepository, never()).save(any());
        verify(productionSettlementConsumptionRepository, never()).saveAll(any());
        verify(productionSettlementRepository, never()).save(any());
    }

    @Test
    void alreadySettledTakesPrecedenceOverInspectionWarning() {
        var inspectionGuard = mock(CompletionInspectionGuard.class);
        ReflectionTestUtils.setField(service, "completionInspectionGuard", inspectionGuard);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan()));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(FACTORY_ID, PLAN_ID))
                .thenReturn(Optional.of(new ProductionSettlement()));
        var ex = assertThrows(BusinessException.class, () -> service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L));
        assertEquals("PRODUCTION_ALREADY_SETTLED", ex.getErrorCode());
        verifyNoInteractions(inspectionGuard);
    }

    @Test
    @DisplayName("confirmation-only settlement re-derives server facts and ignores client fact tampering")
    void settleProduction_confirmationOnly_rederivesServerFacts() {
        ProductionPlan plan = plan();
        ProcessSheetRow submitted = feedRow("IN-PLAN", "1", false, false);
        submitted.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        submitted.setRowPayload("""
                {"clientRowId":"confirmed-row","processCode":"pack","processOrder":1,"productTypeId":"PT-1","batchNumber":"FG-10","outputQuantity":10,"inputUnit":"kg","outputUnit":"box","unit":"box","laborSegments":[{"startTime":"08:00","endTime":"09:00","workerCount":1}]}
                """);
        ReflectionTestUtils.setField(service, "processSheetRowRepository", processSheetRowRepository);
        when(productionPlanRepository.findByIdForUpdate(PLAN_ID)).thenReturn(Optional.of(plan));
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of());
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of(submitted));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-confirm")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementConsumptionRepository.saveAll(anyList()))
                .thenAnswer(inv -> assignSettlementConsumptionIds(inv.getArgument(0)));
        when(productionSettlementLaborRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        ProductionSettlementRequest request = ProductionSettlementRequest.builder()
                .idempotencyKey("idem-confirm")
                .confirm(true)
                .materialVarianceReason("本计划无外部领料")
                // Non-Workflow confirmation must ignore caller production facts entirely.
                .semiFinishedConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(404L).quantity(new BigDecimal("999")).unit("kg").build()))
                .build();

        ProductionSettlementResponse response = service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L);

        assertEquals(new BigDecimal("10"), response.getActualFinishedQuantity());
        assertEquals("盒", response.getQuantityUnit());
        assertEquals(new BigDecimal("10"), plan.getActualQuantity());
        verify(semiFinishedInventoryRepository, never()).findByIdForUpdate(404L);
    }

    @Test
    @DisplayName("Workflow confirmation preserves only explicitly entered external WIP")
    void deriveConfirmedSettlementRequest_preservesManualWipOnly() {
        ProductionSettlementRequest serverFacts = ProductionSettlementRequest.builder()
                .actualFinishedQuantity(new BigDecimal("10"))
                .quantityUnit("box")
                .rawMaterialConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .materialBatchId("SERVER-RM")
                        .quantity(new BigDecimal("2"))
                        .unit("kg")
                        .build()))
                .laborSegments(List.of(ProductionSettlementRequest.LaborSegment.builder()
                        .workerName("server-worker").minutes(30).headcount(1).build()))
                .terminalOutputs(List.of(ProductionSettlementRequest.OutputLine.builder()
                        .productTypeId("SERVER-FG").batchNumber("SERVER-BATCH")
                        .quantity(new BigDecimal("10")).unit("box")
                        .materialNodeId("terminal").build()))
                .build();
        ProductionSettlementRequest manualWip = ProductionSettlementRequest.builder()
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .semiFinishedConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(349L).batchNumber("WIP-B10822-S1-1844")
                        .quantity(new BigDecimal("0.01")).unit("kg").build()))
                .actualFinishedQuantity(new BigDecimal("999"))
                .rawMaterialConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .materialBatchId("CALLER-RM").quantity(new BigDecimal("999")).unit("kg").build()))
                .laborSegments(List.of(ProductionSettlementRequest.LaborSegment.builder()
                        .workerName("caller-worker").minutes(999).headcount(9).build()))
                .terminalOutputs(List.of(ProductionSettlementRequest.OutputLine.builder()
                        .productTypeId("CALLER-FG").batchNumber("CALLER-BATCH")
                        .quantity(new BigDecimal("999")).unit("kg").materialNodeId("caller").build()))
                .idempotencyKey("manual-wip")
                .build();
        ProductionSettlementPrefillResponse prefill = ProductionSettlementPrefillResponse.builder()
                .prefill(serverFacts)
                .audit(ProductionSettlementPrefillResponse.Audit.builder().clean(true).build())
                .build();
        service = org.mockito.Mockito.spy(service);
        org.mockito.Mockito.doReturn(prefill).when(service).getSettlementPrefill(FACTORY_ID, PLAN_ID);

        ProductionSettlementRequest derived = ReflectionTestUtils.invokeMethod(
                service, "deriveConfirmedSettlementRequest", FACTORY_ID, PLAN_ID, manualWip, true);

        assertEquals(new BigDecimal("10"), derived.getActualFinishedQuantity());
        assertEquals("SERVER-RM", derived.getRawMaterialConsumptions().get(0).getMaterialBatchId());
        assertEquals("server-worker", derived.getLaborSegments().get(0).getWorkerName());
        assertEquals("SERVER-FG", derived.getTerminalOutputs().get(0).getProductTypeId());
        assertEquals(349L, derived.getSemiFinishedConsumptions().get(0).getSemiFinishedInventoryId());
    }

    @Test
    @DisplayName("confirmation-only settlement preserves explicit defect count without fabricating zero")
    void deriveConfirmedSettlementRequest_preservesExplicitDefectConclusion() {
        ProductionPlanServiceImpl base = service;

        ProductionSettlementRequest counted = ProductionSettlementRequest.builder()
                .idempotencyKey("defect-counted")
                .defectCountOutcome(DefectCountOutcome.COUNTED)
                .defectQuantity(new BigDecimal("1.2"))
                .build();
        ProductionSettlementRequest countedDerived = deriveQuality(base, counted);
        assertEquals(DefectCountOutcome.COUNTED, countedDerived.getDefectCountOutcome());
        assertEquals(new BigDecimal("1.2"), countedDerived.getDefectQuantity());

        ProductionSettlementRequest noneConfirmed = ProductionSettlementRequest.builder()
                .idempotencyKey("defect-none")
                .defectCountOutcome(DefectCountOutcome.NONE_CONFIRMED)
                .defectQuantity(BigDecimal.ZERO)
                .build();
        ProductionSettlementRequest noneDerived = deriveQuality(base, noneConfirmed);
        assertEquals(DefectCountOutcome.NONE_CONFIRMED, noneDerived.getDefectCountOutcome());
        assertEquals(BigDecimal.ZERO, noneDerived.getDefectQuantity());

        ProductionSettlementRequest omitted = ProductionSettlementRequest.builder()
                .idempotencyKey("defect-omitted")
                .build();
        ProductionSettlementRequest omittedDerived = deriveQuality(base, omitted);
        assertNull(omittedDerived.getDefectCountOutcome());
        assertNull(omittedDerived.getDefectQuantity());
    }

    @Test
    @DisplayName("confirmation-only settlement rejects inconsistent defect conclusion before reading facts")
    void deriveConfirmedSettlementRequest_rejectsInvalidDefectConclusionBeforeRead() {
        ProductionSettlementRequest invalid = ProductionSettlementRequest.builder()
                .idempotencyKey("defect-invalid")
                .defectCountOutcome(DefectCountOutcome.COUNTED)
                .build();
        ProductionPlanServiceImpl candidate = org.mockito.Mockito.spy(service);

        BusinessException error = assertThrows(BusinessException.class, () ->
                ReflectionTestUtils.invokeMethod(candidate, "deriveConfirmedSettlementRequest",
                        FACTORY_ID, PLAN_ID, invalid, false));

        assertEquals(400, error.getCode());
        verify(candidate, never()).getSettlementPrefill(FACTORY_ID, PLAN_ID);
    }

    @Test
    @DisplayName("process-sheet labor derivation preserves cross-midnight duration and worker fact")
    void deriveLaborSegmentsFromProcessSheetRows_preservesOvernightAndMissingHeadcount() throws Exception {
        com.cretas.aims.dto.processentry.LaborSegment overnight =
                new com.cretas.aims.dto.processentry.LaborSegment();
        overnight.setStartTime("23:50");
        overnight.setEndTime("00:20");
        overnight.setWorkerCount(0);
        com.cretas.aims.dto.processentry.LaborSegment missing =
                new com.cretas.aims.dto.processentry.LaborSegment();
        missing.setStartTime("08:00");
        missing.setEndTime("08:30");
        ProcessSheetRowRequest request = new ProcessSheetRowRequest();
        request.setLaborSegments(List.of(overnight, missing));

        Class<?> parsedType = Class.forName(
                ProductionPlanServiceImpl.class.getName() + "$ParsedProcessSheetRow");
        java.lang.reflect.Constructor<?> constructor = parsedType.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        Object parsed = constructor.newInstance(new ProcessSheetRow(), request);
        @SuppressWarnings("unchecked")
        List<ProductionSettlementRequest.LaborSegment> derived =
                (List<ProductionSettlementRequest.LaborSegment>) ReflectionTestUtils.invokeMethod(
                        service, "deriveLaborSegmentsFromProcessSheetRows", List.of(parsed));

        assertEquals(2, derived.size());
        assertEquals(30, derived.get(0).getMinutes());
        assertEquals(Integer.valueOf(0), derived.get(0).getHeadcount());
        assertEquals(30, derived.get(1).getMinutes());
        assertNull(derived.get(1).getHeadcount());

        List<com.cretas.aims.entity.ProductionSettlementLabor> persisted =
                ReflectionTestUtils.invokeMethod(service, "toLaborLines", FACTORY_ID, PLAN_ID,
                        "settlement-labor", derived);
        assertEquals(1, persisted.size());
        assertEquals(Integer.valueOf(0), persisted.get(0).getHeadcount());
    }

    @Test
    @DisplayName("receipt completion uses confirmed defect count to derive good/actual and preserves unknown")
    void markReceiptProductionBatchesCompleted_qualityThreeState() {
        ProductionBatch batch = receiptBatch("BATCH-QUALITY", "10");
        ProductionSettlement settlement = settled();
        settlement.setQuantityUnit("kg");
        settlement.setWarehouseReceivedQuantity(new BigDecimal("9"));
        settlement.setDefectCountOutcome(DefectCountOutcome.COUNTED);
        settlement.setDefectQuantity(BigDecimal.ONE);
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(batch));

        int changed = ReflectionTestUtils.invokeMethod(service,
                "markReceiptProductionBatchesCompleted", FACTORY_ID, PLAN_ID, settlement);

        assertEquals(1, changed);
        assertEquals(new BigDecimal("9"), batch.getGoodQuantity());
        assertEquals(BigDecimal.ONE, batch.getDefectQuantity());
        assertEquals(new BigDecimal("10"), batch.getActualQuantity());
        assertEquals(new BigDecimal("90.00"), batch.getYieldRate());

        ProductionBatch zeroDefectBatch = receiptBatch("BATCH-ZERO", "10");
        ProductionSettlement zeroDefect = settled();
        zeroDefect.setQuantityUnit("kg");
        zeroDefect.setWarehouseReceivedQuantity(new BigDecimal("10"));
        zeroDefect.setDefectCountOutcome(DefectCountOutcome.NONE_CONFIRMED);
        zeroDefect.setDefectQuantity(BigDecimal.ZERO);
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(zeroDefectBatch));

        ReflectionTestUtils.invokeMethod(service, "markReceiptProductionBatchesCompleted",
                FACTORY_ID, PLAN_ID, zeroDefect);

        assertEquals(new BigDecimal("10"), zeroDefectBatch.getGoodQuantity());
        assertEquals(BigDecimal.ZERO, zeroDefectBatch.getDefectQuantity());
        assertEquals(new BigDecimal("10"), zeroDefectBatch.getActualQuantity());

        ProductionBatch unknownBatch = receiptBatch("BATCH-UNKNOWN", "10");
        unknownBatch.setGoodQuantity(new BigDecimal("10"));
        unknownBatch.setDefectQuantity(BigDecimal.ZERO);
        ProductionSettlement unknown = settled();
        unknown.setQuantityUnit("kg");
        unknown.setWarehouseReceivedQuantity(new BigDecimal("10"));
        unknown.setDefectCountOutcome(null);
        unknown.setDefectQuantity(null);
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(unknownBatch));

        ReflectionTestUtils.invokeMethod(service, "markReceiptProductionBatchesCompleted",
                FACTORY_ID, PLAN_ID, unknown);

        assertEquals(new BigDecimal("10"), unknownBatch.getActualQuantity());
        assertNull(unknownBatch.getGoodQuantity());
        assertNull(unknownBatch.getDefectQuantity());
        assertNull(unknownBatch.getYieldRate());
    }

    @Test
    @DisplayName("receipt completion does not copy one plan defect count to multiple official batches")
    void markReceiptProductionBatchesCompleted_multipleBatchesLeavesQualityUnknown() {
        ProductionBatch first = receiptBatch("BATCH-1", "5");
        ProductionBatch second = receiptBatch("BATCH-2", "5");
        first.setGoodQuantity(new BigDecimal("5"));
        first.setDefectQuantity(BigDecimal.ZERO);
        second.setGoodQuantity(new BigDecimal("5"));
        second.setDefectQuantity(BigDecimal.ZERO);
        ProductionSettlement settlement = settled();
        settlement.setQuantityUnit("kg");
        settlement.setWarehouseReceivedQuantity(new BigDecimal("10"));
        settlement.setDefectCountOutcome(DefectCountOutcome.COUNTED);
        settlement.setDefectQuantity(BigDecimal.ONE);
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(first, second));

        ReflectionTestUtils.invokeMethod(service, "markReceiptProductionBatchesCompleted",
                FACTORY_ID, PLAN_ID, settlement);

        assertNull(first.getGoodQuantity());
        assertNull(first.getDefectQuantity());
        assertNull(second.getGoodQuantity());
        assertNull(second.getDefectQuantity());
    }

    @Test
    @DisplayName("receipt completion requires terminal output product identity to match the official batch")
    void markReceiptProductionBatchesCompleted_productMismatchLeavesQualityUnknown() {
        ProductionBatch batch = receiptBatch("BATCH-PRODUCT", "10");
        batch.setProductTypeId("PT-EXPECTED");
        ProductionSettlement settlement = settled();
        settlement.setQuantityUnit("kg");
        settlement.setWarehouseReceivedQuantity(new BigDecimal("9"));
        settlement.setDefectCountOutcome(DefectCountOutcome.COUNTED);
        settlement.setDefectQuantity(BigDecimal.ONE);
        ProductionSettlementOutputLine line = ProductionSettlementOutputLine.create();
        line.setProductTypeId("PT-OTHER");
        line.setReportedBatchNumber("BATCH-PRODUCT");
        line.setQuantityUnit("kg");
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(batch));
        when(productionSettlementOutputLineRepository
                .findByFactoryIdAndSettlementIdOrderByProductTypeIdAscReportedBatchNumberAsc(
                        FACTORY_ID, settlement.getId()))
                .thenReturn(List.of(line));

        ReflectionTestUtils.invokeMethod(service, "markReceiptProductionBatchesCompleted",
                FACTORY_ID, PLAN_ID, settlement);

        assertNull(batch.getGoodQuantity());
        assertNull(batch.getDefectQuantity());
        assertNull(batch.getYieldRate());
    }

    private ProductionBatch receiptBatch(String batchNumber, String quantity) {
        ProductionBatch batch = new ProductionBatch();
        batch.setId((long) batchNumber.hashCode());
        batch.setFactoryId(FACTORY_ID);
        batch.setProductionPlanId(PLAN_ID);
        batch.setBatchNumber(batchNumber);
        batch.setQuantity(new BigDecimal(quantity));
        batch.setUnit("kg");
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
        return batch;
    }

    private ProductionSettlementRequest deriveQuality(ProductionPlanServiceImpl base,
                                                      ProductionSettlementRequest confirmation) {
        ProductionSettlementRequest serverFacts = ProductionSettlementRequest.builder()
                .actualFinishedQuantity(new BigDecimal("10"))
                .quantityUnit("box")
                .build();
        ProductionSettlementPrefillResponse prefill = ProductionSettlementPrefillResponse.builder()
                .prefill(serverFacts)
                .audit(ProductionSettlementPrefillResponse.Audit.builder().clean(true).build())
                .build();
        ProductionPlanServiceImpl candidate = org.mockito.Mockito.spy(base);
        org.mockito.Mockito.doReturn(prefill).when(candidate).getSettlementPrefill(FACTORY_ID, PLAN_ID);
        return ReflectionTestUtils.invokeMethod(candidate, "deriveConfirmedSettlementRequest",
                FACTORY_ID, PLAN_ID, confirmation, false);
    }

    @Test
    @DisplayName("客供 Workflow 在结单校验前合并缺失的手工原料，不再静默丢弃")
    void settleProduction_customerWorkflow_routesManualRawThroughCoverageGuard() {
        ProductionPlan plan = workflowPlanWithSingleOutput();
        plan.setSkipProcessReporting(true);
        plan.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        ProductionSettlementRequest serverFacts = ProductionSettlementRequest.builder()
                .actualFinishedQuantity(BigDecimal.ONE)
                .quantityUnit("盒")
                .rawMaterialConsumptions(new java.util.ArrayList<>(List.of(
                        ProductionSettlementRequest.ConsumptionLine.builder()
                                .materialBatchId("reported-a").materialTypeId("raw-a")
                                .quantity(new BigDecimal("0.21")).unit("kg").build())))
                .laborSegments(List.of(ProductionSettlementRequest.LaborSegment.builder()
                        .workerName("server-worker").minutes(30).headcount(1).build()))
                .terminalOutputs(List.of(ProductionSettlementRequest.OutputLine.builder()
                        .productTypeId("FG-SKU-A").batchNumber("FG-WORKFLOW-001")
                        .quantity(BigDecimal.ONE).unit("盒").materialNodeId("terminal-a").build()))
                .build();
        ProductionSettlementPrefillResponse prefill = ProductionSettlementPrefillResponse.builder()
                .prefill(serverFacts)
                .audit(ProductionSettlementPrefillResponse.Audit.builder().clean(true).build())
                .build();
        ProductionSettlementRequest request = ProductionSettlementRequest.builder()
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .idempotencyKey("customer-manual-raw")
                .rawMaterialConsumptions(List.of(
                        ProductionSettlementRequest.ConsumptionLine.builder()
                                .materialBatchId("reported-a").quantity(new BigDecimal("0.21")).unit("kg").build(),
                        ProductionSettlementRequest.ConsumptionLine.builder()
                                .materialBatchId("manual-box").quantity(BigDecimal.ONE).unit("盒").build()))
                .build();
        service = org.mockito.Mockito.spy(service);
        org.mockito.Mockito.doReturn(prefill).when(service).getSettlementPrefill(FACTORY_ID, PLAN_ID);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "customer-manual-raw")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        org.mockito.Mockito.doThrow(new BusinessException(409, "coverage-guard-called")
                        .withCode("COVERAGE_GUARD_SENTINEL"))
                .when(customerSuppliedSettlementCoverageGuard)
                .mergeMissingManualRawConsumptions(FACTORY_ID, plan, serverFacts, request);

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L));

        assertEquals("COVERAGE_GUARD_SENTINEL", ex.getErrorCode());
        verify(customerSuppliedSettlementCoverageGuard)
                .mergeMissingManualRawConsumptions(FACTORY_ID, plan, serverFacts, request);
        verify(productionSettlementRepository, never()).save(any());
        verify(materialBatchRepository, never()).save(any());
    }

    // ==================== 2026-09-02 PROD 热修: 缺陷 38 第三处漏改 (结单) ====================
    // ProductionPlanServiceImpl:6161 assertMaterialBatchOwnershipMatchesPlan 一直调 3-arg 旧重载
    // (materialMainCategory=null -> 按最严格口径), 于是 COMPANY_OWNED 的辅料/包材在结单时被当
    // 客供原料核对客户血缘 -> prod PLAN-1788305552728-D94F7E22 结单报
    // "客供料只能用于同一客户、同一销售订单的生产计划"。已改调 4-arg, 大类从 RawMaterialType
    // 批量预取。下面三条覆盖: 阳性(客供 RAW 主料 + 工厂自有辅料/包材共存) / 阴性①(COMPANY_OWNED
    // RAW 仍拦, 38 号守卫不拆) / 阴性②(别的客户的 CUSTOMER_OWNED 主料仍拦)。

    @Test
    @DisplayName("🔒 阳性对照 (结单真实入口): 客供计划下 CUSTOMER_OWNED 主料 + COMPANY_OWNED 辅料/包材共同结单成功")
    void settleProduction_customerSuppliedPlan_allowsCompanyOwnedAuxiliaryAlongsideCustomerOwnedRawMaterial() {
        ProductionPlan plan = plan();
        plan.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        plan.setCustomerId("CUSTOMER-1");
        plan.setSourceOrderId("SO-1");
        plan.setSourceOrderItemId("ITEM-1");

        MaterialBatch rawBatch = materialBatch();
        rawBatch.setId("MB-RAW");
        rawBatch.setMaterialTypeId("RM-1");
        rawBatch.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        rawBatch.setOwnerCustomerId("CUSTOMER-1");
        rawBatch.setSourceSalesOrderId("SO-1");
        rawBatch.setSourceSalesOrderItemId("ITEM-1");

        MaterialBatch auxBatch = materialBatch();
        auxBatch.setId("MB-AUX");
        auxBatch.setMaterialTypeId("AUX-1");
        // COMPANY_OWNED 是 materialBatch() 默认值 —— 阳性对照的关键: 不伪装成客供。

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-toll")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(materialBatchRepository.findByIdAndFactoryId("MB-RAW", FACTORY_ID)).thenReturn(Optional.of(rawBatch));
        when(materialBatchRepository.findByIdAndFactoryIdForUpdate("MB-RAW", FACTORY_ID)).thenReturn(Optional.of(rawBatch));
        when(materialBatchRepository.findByIdAndFactoryId("MB-AUX", FACTORY_ID)).thenReturn(Optional.of(auxBatch));
        when(materialBatchRepository.findByIdAndFactoryIdForUpdate("MB-AUX", FACTORY_ID)).thenReturn(Optional.of(auxBatch));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        stubCurrentBomWithTwoItems("RM-1", "AUX-1");
        RawMaterialType rawType = rawMaterialType("RM-1", "原料");
        RawMaterialType auxType = rawMaterialType("AUX-1", "辅料");
        when(rawMaterialTypeRepository.findByIdIn(anyCollection())).thenReturn(List.of(rawType, auxType));
        when(materialBatchRepository.save(any(MaterialBatch.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementConsumptionRepository.saveAll(anyList()))
                .thenAnswer(inv -> assignSettlementConsumptionIds(inv.getArgument(0)));
        when(productionSettlementLaborRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        ProductionSettlementRequest request = ProductionSettlementRequest.builder()
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .idempotencyKey("idem-toll")
                .actualFinishedQuantity(new BigDecimal("90"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO)
                .laborDeferredReason("工时稍后补录")
                .rawMaterialConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .materialBatchId("MB-RAW").materialTypeId("RM-1")
                        .quantity(new BigDecimal("5")).unit("kg").build()))
                .auxiliaryConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .materialBatchId("MB-AUX").materialTypeId("AUX-1")
                        .quantity(new BigDecimal("2")).unit("kg").build()))
                .build();

        // 修复前: postMaterialBatchConsumption 里 3-arg 调用把 AUX-1 当原料核客户血缘 -> 409
        // CUSTOMER_SUPPLIED_MATERIAL_SCOPE_MISMATCH, 整单结不了。
        ProductionSettlementResponse response = service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L);

        assertEquals(ProductionPlanStatus.COMPLETED, plan.getStatus());
        assertEquals("PENDING_WAREHOUSE_RECEIPT", response.getPostingStatus());
        verify(materialBatchRepository).save(rawBatch);
        verify(materialBatchRepository).save(auxBatch);
        // 结单落库 (N1 之后投料明细会再保存一次, 守的是「落了库」不是「只 save 一次」)
        verify(productionSettlementRepository, org.mockito.Mockito.atLeastOnce()).save(any(ProductionSettlement.class));
    }

    @Test
    @DisplayName("🔒🔴 负控①(结单真实入口): COMPANY_OWNED 的 RAW 仍必须被拦 (缺陷 38 守卫不拆)")
    void settleProduction_customerSuppliedPlan_rejectsCompanyOwnedRawMaterial() {
        ProductionPlan plan = plan();
        plan.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        plan.setCustomerId("CUSTOMER-1");
        plan.setSourceOrderId("SO-1");
        plan.setSourceOrderItemId("ITEM-1");

        MaterialBatch companyRaw = materialBatch();
        companyRaw.setId("MB-RAW");
        companyRaw.setMaterialTypeId("RM-1");
        // ownership 保持 materialBatch() 默认值 COMPANY_OWNED —— RAW 大类不在放宽白名单里,
        // 即便批次是工厂自有也必须仍被拒。

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-toll-neg1")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(materialBatchRepository.findByIdAndFactoryId("MB-RAW", FACTORY_ID)).thenReturn(Optional.of(companyRaw));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        stubCurrentBom("RM-1");
        RawMaterialType rawType = rawMaterialType("RM-1", "原料");
        when(rawMaterialTypeRepository.findByIdIn(anyCollection())).thenReturn(List.of(rawType));

        ProductionSettlementRequest request = ProductionSettlementRequest.builder()
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .idempotencyKey("idem-toll-neg1")
                .actualFinishedQuantity(new BigDecimal("90"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO)
                .laborDeferredReason("工时稍后补录")
                .rawMaterialConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .materialBatchId("MB-RAW").materialTypeId("RM-1")
                        .quantity(new BigDecimal("5")).unit("kg").build()))
                .build();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L));

        // plan 是 CUSTOMER_SUPPLIED, 落进守卫的客供分支; RAW 大类不在放宽白名单里, 早退不成立,
        // 落回严格分支: ownership != CUSTOMER_OWNED 触发同一条 "客供料只能用于同一客户..." 拒绝。
        assertEquals("CUSTOMER_SUPPLIED_MATERIAL_SCOPE_MISMATCH", ex.getErrorCode());
        verify(productionSettlementRepository, never()).save(any());
    }

    @Test
    @DisplayName("🔒🔴 负控②(结单真实入口): 别的客户的 CUSTOMER_OWNED 主料仍必须被拦")
    void settleProduction_customerSuppliedPlan_rejectsOtherCustomersRawBatch() {
        ProductionPlan plan = plan();
        plan.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        plan.setCustomerId("CUSTOMER-1");
        plan.setSourceOrderId("SO-1");
        plan.setSourceOrderItemId("ITEM-1");

        MaterialBatch otherCustomerRaw = materialBatch();
        otherCustomerRaw.setId("MB-RAW");
        otherCustomerRaw.setMaterialTypeId("RM-1");
        otherCustomerRaw.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        otherCustomerRaw.setOwnerCustomerId("CUSTOMER-2"); // 别的客户
        otherCustomerRaw.setSourceSalesOrderId("SO-1");
        otherCustomerRaw.setSourceSalesOrderItemId("ITEM-1");

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-toll-neg2")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(materialBatchRepository.findByIdAndFactoryId("MB-RAW", FACTORY_ID)).thenReturn(Optional.of(otherCustomerRaw));
        when(warehouseResolver.resolveLogisticsId(FACTORY_ID)).thenReturn("WH-LOG-ID");
        stubCurrentBom("RM-1");
        RawMaterialType rawType = rawMaterialType("RM-1", "原料");
        when(rawMaterialTypeRepository.findByIdIn(anyCollection())).thenReturn(List.of(rawType));

        ProductionSettlementRequest request = ProductionSettlementRequest.builder()
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .idempotencyKey("idem-toll-neg2")
                .actualFinishedQuantity(new BigDecimal("90"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO)
                .laborDeferredReason("工时稍后补录")
                .rawMaterialConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .materialBatchId("MB-RAW").materialTypeId("RM-1")
                        .quantity(new BigDecimal("5")).unit("kg").build()))
                .build();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L));

        assertEquals("CUSTOMER_SUPPLIED_MATERIAL_SCOPE_MISMATCH", ex.getErrorCode());
        verify(productionSettlementRepository, never()).save(any());
    }

    private void stubCurrentBomWithTwoItems(String materialTypeIdA, String materialTypeIdB) {
        BomRecipe recipe = BomRecipe.builder()
                .id("bom-1")
                .factoryId(FACTORY_ID)
                .recipeCode("BOM-PT-1")
                .productTypeId("PT-1")
                .productName("Product")
                .outputQuantityPerUnit(BigDecimal.ONE)
                .build();
        BomRecipeItem itemA = BomRecipeItem.builder()
                .recipeId("bom-1").factoryId(FACTORY_ID)
                .materialTypeId(materialTypeIdA).standardQuantity(BigDecimal.ONE).unit("kg").build();
        BomRecipeItem itemB = BomRecipeItem.builder()
                .recipeId("bom-1").factoryId(FACTORY_ID)
                .materialTypeId(materialTypeIdB).standardQuantity(BigDecimal.ONE).unit("kg").build();
        when(bomRecipeRepository.findByFactoryIdAndProductTypeIdAndIsCurrentTrue(FACTORY_ID, "PT-1"))
                .thenReturn(Optional.of(recipe));
        when(bomRecipeItemRepository.findByRecipeIdOrderBySortOrderAsc("bom-1"))
                .thenReturn(List.of(itemA, itemB));
    }

    private RawMaterialType rawMaterialType(String materialTypeId, String category) {
        RawMaterialType type = new RawMaterialType();
        type.setId(materialTypeId);
        type.setFactoryId(FACTORY_ID);
        type.setCategory(category); // setCategory 连带算出 mainCategory, 与生产回填口径一致
        return type;
    }

    @Test
    @DisplayName("Workflow manual override carries external WIP through settlement row, deduction and exact OUT")
    void settleProduction_workflowManualWip_postsCanonicalConsumptionAndExactOut() {
        ProductionPlan plan = workflowPlanWithSingleOutput();
        plan.setSkipProcessReporting(true);
        SemiFinishedInventory wip = wip();
        wip.setIntermediateBatchNo("CANONICAL-WIP-BATCH");
        wip.setUnit("kg");

        ProductionSettlementRequest serverFacts = ProductionSettlementRequest.builder()
                .actualFinishedQuantity(new BigDecimal("10"))
                .quantityUnit("box")
                .rawMaterialConsumptions(new java.util.ArrayList<>())
                .semiFinishedConsumptions(new java.util.ArrayList<>())
                .laborSegments(List.of(ProductionSettlementRequest.LaborSegment.builder()
                        .workerName("server-worker").minutes(30).headcount(1).build()))
                .terminalOutputs(List.of(ProductionSettlementRequest.OutputLine.builder()
                        .productTypeId("FG-SKU-A").batchNumber("FG-WORKFLOW-001")
                        .quantity(new BigDecimal("10")).unit("box")
                        .materialNodeId("terminal-a").build()))
                .build();
        ProductionSettlementPrefillResponse prefill = ProductionSettlementPrefillResponse.builder()
                .prefill(serverFacts)
                .audit(ProductionSettlementPrefillResponse.Audit.builder().clean(true).build())
                .build();
        ProductionSettlementRequest request = ProductionSettlementRequest.builder()
                .idempotencyKey("workflow-manual-wip")
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .actualFinishedQuantity(new BigDecimal("999"))
                .semiFinishedConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(7L)
                        .batchNumber("SPOOFED-BATCH")
                        .quantity(new BigDecimal("5"))
                        .unit("box")
                        .build()))
                .laborSegments(List.of(ProductionSettlementRequest.LaborSegment.builder()
                        .workerName("caller-worker").minutes(999).headcount(9).build()))
                .build();

        service = org.mockito.Mockito.spy(service);
        ReflectionTestUtils.setField(service, "bomWorkflowRevisionService", bomWorkflowRevisionService);
        org.mockito.Mockito.doReturn(prefill).when(service).getSettlementPrefill(FACTORY_ID, PLAN_ID);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "workflow-manual-wip")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(semiFinishedInventoryRepository.findByIdForUpdate(7L)).thenReturn(Optional.of(wip));
        when(semiFinishedInventoryRepository.save(any(SemiFinishedInventory.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementConsumptionRepository.saveAll(anyList()))
                .thenAnswer(inv -> assignSettlementConsumptionIds(inv.getArgument(0)));
        when(productionSettlementLaborRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementOutputLineRepository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
        BomRecipe recipe = BomRecipe.builder()
                .id("bom-a").factoryId(FACTORY_ID).recipeCode("BOM-FG-SKU-A")
                .productTypeId("FG-SKU-A").productName("FG-SKU-A").version(2)
                .bomFamilyId("family-v3").workflowRevisionId(4403L)
                .workflowRevisionHash("revision-hash-v3").targetTerminalNodeId("terminal-a")
                .outputRole(BomRecipe.OutputRole.MAIN).costAllocationRatio(BigDecimal.ONE)
                .outputQuantityPerUnit(BigDecimal.ONE).outputUnit("box").build();
        when(bomRecipeRepository.findById("bom-a")).thenReturn(Optional.of(recipe));
        when(bomWorkflowRevisionService.resolveOutputCostPolicy(FACTORY_ID, recipe))
                .thenReturn(com.cretas.aims.service.bom.BomWorkflowRevisionService.OutputCostPolicy.ALLOCATION_RATIO);

        ProductionSettlementResponse response = service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L);

        assertEquals(new BigDecimal("10"), response.getActualFinishedQuantity());
        assertEquals(new BigDecimal("5"), wip.getConsumedQuantity());
        assertEquals(new BigDecimal("3"), wip.getAvailableQuantity());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ProductionSettlementConsumption>> consumptionCaptor =
                ArgumentCaptor.forClass((Class<List<ProductionSettlementConsumption>>) (Class<?>) List.class);
        verify(productionSettlementConsumptionRepository).saveAll(consumptionCaptor.capture());
        ProductionSettlementConsumption semi = consumptionCaptor.getValue().stream()
                .filter(line -> "SEMI_FINISHED".equals(line.getSourceType())).findFirst().orElseThrow();
        assertEquals("CANONICAL-WIP-BATCH", semi.getBatchNumber());
        assertEquals("kg", semi.getUnit());
        assertEquals(new BigDecimal("5"), semi.getQuantity());
        ArgumentCaptor<SemiFinishedInventoryTransaction> outCaptor =
                ArgumentCaptor.forClass(SemiFinishedInventoryTransaction.class);
        verify(semiFinishedInventoryTransactionRepository).save(outCaptor.capture());
        SemiFinishedInventoryTransaction out = outCaptor.getValue();
        assertEquals(new BigDecimal("-5"), out.getQuantity());
        assertEquals(WipLedgerEntries.SETTLEMENT_CONSUMPTION_REF_PREFIX
                        + semi.getSettlementId() + ":" + semi.getId(), out.getSourceRef());
        assertEquals("server-worker", serverFacts.getLaborSegments().get(0).getWorkerName());
        verify(semiFinishedInventoryRepository, times(2)).findByIdForUpdate(7L);
    }

    @Test
    @DisplayName("manual WIP validation fails closed before any settlement or OUT write")
    void appendConsumptionLines_manualWipInvalidInputs_writeNothing() {
        List<ProductionSettlementConsumption> target = new java.util.ArrayList<>();
        SemiFinishedInventory foreign = wip();
        foreign.setFactoryId("F007");
        when(semiFinishedInventoryRepository.findByIdForUpdate(7L))
                .thenReturn(Optional.of(foreign), Optional.empty(), Optional.of(wip()));

        assertThrows(BusinessException.class, () -> ReflectionTestUtils.invokeMethod(service,
                "appendConsumptionLines", FACTORY_ID, plan(), "SEMI_FINISHED",
                List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(7L).quantity(BigDecimal.ONE).unit("kg").build()), target,
                java.util.Map.of()));
        assertThrows(BusinessException.class, () -> ReflectionTestUtils.invokeMethod(service,
                "appendConsumptionLines", FACTORY_ID, plan(), "SEMI_FINISHED",
                List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(7L).quantity(BigDecimal.ONE).unit("kg").build()), target,
                java.util.Map.of()));
        assertThrows(BusinessException.class, () -> ReflectionTestUtils.invokeMethod(service,
                "appendConsumptionLines", FACTORY_ID, plan(), "SEMI_FINISHED",
                List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(7L).quantity(new BigDecimal("9")).unit("kg").build()), target,
                java.util.Map.of()));
        assertThrows(BusinessException.class, () -> ReflectionTestUtils.invokeMethod(service,
                "appendConsumptionLines", FACTORY_ID, plan(), "SEMI_FINISHED",
                java.util.Collections.singletonList(null), target, java.util.Map.of()));

        assertTrue(target.isEmpty());
        verify(productionSettlementRepository, never()).save(any());
        verify(productionSettlementConsumptionRepository, never()).saveAll(anyList());
        verify(semiFinishedInventoryRepository, never()).save(any());
        verify(semiFinishedInventoryTransactionRepository, never()).save(any());
    }

    @Test
    @DisplayName("历史结单单位为空时 GET 从末道正式报工只读恢复 canonical box")
    void getProductionSettlement_nullUnitRecoversSubmittedTerminalUnitReadOnly() {
        ProductionSettlement settlement = settled();
        settlement.setActualFinishedQuantity(new BigDecimal("5"));
        settlement.setQuantityUnit(null);
        ProcessSheetRow submitted = feedRow("FG-BOX", "1", false, false);
        submitted.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        submitted.setRowPayload("""
                {"clientRowId":"terminal-box","processCode":"pack","processOrder":2,"productTypeId":"PT-1","batchNumber":"FG-BOX","outputQuantity":5,"inputUnit":"kg","outputUnit":"box","unit":"box"}
                """);
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(submitted));

        ProductionSettlementResponse response = service.getProductionSettlement(FACTORY_ID, PLAN_ID);

        assertEquals("盒", response.getQuantityUnit());
        assertNull(settlement.getQuantityUnit(), "只读 GET 不应修改历史结单实体");
        verify(productionSettlementRepository, never()).save(any());
        verify(finishedGoodsBatchRepository, never()).save(any());
    }

    @Test
    @DisplayName("confirmation-only settlement cannot bypass server BLOCKER with client facts")
    void settleProduction_confirmationOnly_cannotBypassServerBlocker() {
        ProductionPlan plan = plan();
        ProcessSheetRow draft = feedRow("DRAFT", "1", false, false);
        draft.setSubmissionStatus(ProcessSheetRow.SUBMISSION_DRAFT);
        ReflectionTestUtils.setField(service, "processSheetRowRepository", processSheetRowRepository);
        when(productionPlanRepository.findByIdForUpdate(PLAN_ID)).thenReturn(Optional.of(plan));
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of());
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of(draft));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-blocked")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());

        ProductionSettlementRequest request = ProductionSettlementRequest.builder()
                .idempotencyKey("idem-blocked")
                .confirm(true)
                .actualFinishedQuantity(new BigDecimal("999"))
                .materialVarianceReason("伪造绕过")
                .laborDeferredReason("伪造绕过")
                .build();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, request, 10L));

        assertEquals("PRODUCTION_SETTLEMENT_BLOCKED", ex.getErrorCode());
        verify(productionSettlementRepository, never()).save(any());
    }

    @Test
    @DisplayName("active workflow cannot bypass submitted process reporting through legacy settle payload")
    void settleProduction_activeWorkflow_requiresSubmittedRows() {
        ProductionPlan plan = plan();
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setSelectedWorkflowId(99L);
        plan.setSkipProcessReporting(false);
        ProcessSheetRow draft = feedRow("DRAFT-WORKFLOW", "1", false, false);
        draft.setSubmissionStatus(ProcessSheetRow.SUBMISSION_DRAFT);
        ReflectionTestUtils.setField(service, "processSheetRowRepository", processSheetRowRepository);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of(draft));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndIdempotencyKeyAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID, "idem-1")).thenReturn(Optional.empty());
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.settleProduction(FACTORY_ID, PLAN_ID, baseRequest(), 10L));

        assertEquals("WORKFLOW_REPORTING_REQUIRED", ex.getErrorCode());
        verify(productionSettlementRepository, never()).save(any());
    }


    @Test
    @DisplayName("历史 null 结单确认入库沿末道 box 原子写回并生成 canonical box 成品")
    void confirmWarehouseReceipt_nullUnitUsesSubmittedTerminalBox() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        settlement.setActualFinishedQuantity(new BigDecimal("5"));
        settlement.setQuantityUnit(null);
        ProcessSheetRow submitted = feedRow("FG-BOX", "1", false, false);
        submitted.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        submitted.setRowPayload("""
                {"clientRowId":"terminal-box","processCode":"pack","processOrder":2,"productTypeId":"PT-1","batchNumber":"FG-BOX","outputQuantity":5,"inputUnit":"kg","outputUnit":"box","unit":"box"}
                """);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(submitted));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, "FG-P-001"))
                .thenReturn(Optional.empty());
        when(productTypeRepository.findByIdAndFactoryId("PT-1", FACTORY_ID)).thenReturn(Optional.empty());
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY_ID)).thenReturn("WH-FG-ID");
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class))).thenAnswer(inv -> {
            FinishedGoodsBatch batch = inv.getArgument(0);
            batch.setId("fg-box");
            return batch;
        });
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));

        ProductionWarehouseReceiptResponse response = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("receipt-box", "5", "盒", null, null), 11L);

        ArgumentCaptor<FinishedGoodsBatch> batchCaptor = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        verify(finishedGoodsBatchRepository).save(batchCaptor.capture());
        assertEquals("盒", response.getQuantityUnit());
        assertEquals("盒", settlement.getQuantityUnit());
        assertEquals("盒", batchCaptor.getValue().getUnit());
        assertEquals(new BigDecimal("5"), batchCaptor.getValue().getProducedQuantity());
    }

    @Test
    @DisplayName("仓库确认单位与末道 canonical 单位冲突时 fail closed 且不写库存")
    void confirmWarehouseReceipt_terminalUnitMismatchRejected() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        settlement.setActualFinishedQuantity(new BigDecimal("5"));
        settlement.setQuantityUnit(null);
        ProcessSheetRow submitted = feedRow("FG-BOX", "1", false, false);
        submitted.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        submitted.setRowPayload("""
                {"clientRowId":"terminal-box","processCode":"pack","processOrder":2,"productTypeId":"PT-1","batchNumber":"FG-BOX","outputQuantity":5,"inputUnit":"kg","outputUnit":"box","unit":"box"}
                """);
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(submitted));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("receipt-case", "5", "case", null, null), 11L));

        assertEquals("PRODUCTION_RECEIPT_UNIT_MISMATCH", ex.getErrorCode());
        verify(productionSettlementRepository, never()).save(any());
        verify(finishedGoodsBatchRepository, never()).save(any());
    }

    @Test
    @DisplayName("BY_STOCK 已小结停产计划补建唯一已过账元数据，刷新读取不重复创建")
    void bridgeByStockSettlement_thenReadIsIdempotent() {
        ProductionPlan plan = completedSafetyStockPlan();
        ProcessSheetRow row = submittedInterimRow();
        ProductionInterimSettlement interim = interimSettlement();
        FinishedGoodsBatch fg = interimFinishedGoods();
        AtomicReference<ProductionSettlement> stored = new AtomicReference<>();

        when(productionPlanRepository.findByIdForUpdate(PLAN_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of(row));
        when(productionInterimSettlementRepository
                .findByFactoryIdAndProductionPlanIdAndDeletedAtIsNullOrderBySessionSeqAsc(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(interim));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumberIn(
                FACTORY_ID, Set.of("FG-P-001-S1-PT-1"))).thenReturn(List.of(fg));
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> {
            ProductionSettlement saved = inv.getArgument(0);
            stored.set(saved);
            return saved;
        });

        ProductionSettlementResponse first = service.bridgeByStockSettlement(FACTORY_ID, PLAN_ID);
        ProductionSettlementResponse replay = service.bridgeByStockSettlement(FACTORY_ID, PLAN_ID);
        ProductionSettlementResponse refreshed = service.getProductionSettlement(FACTORY_ID, PLAN_ID);

        assertEquals(first.getSettlementId(), refreshed.getSettlementId());
        assertEquals(first.getSettlementId(), replay.getSettlementId());
        assertEquals("POSTED", first.getPostingStatus());
        assertEquals(new BigDecimal("5.0000"), first.getActualFinishedQuantity());
        assertEquals("盒", first.getQuantityUnit());
        assertEquals("fg-interim-1", first.getFinishedGoodsBatchId());
        verify(productionSettlementRepository, times(1)).save(any(ProductionSettlement.class));
        verify(finishedGoodsBatchRepository, never()).save(any());
        verify(materialBatchRepository, never()).save(any());
        verify(materialConsumptionRepository, never()).save(any());
        verify(processSheetRowRepository, never()).save(any());
    }

    @Test
    @DisplayName("结单状态 GET 保持只读，缺失记录不隐式补建其他历史计划")
    void getProductionSettlement_missingRemainsReadOnly() {
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());

        ProductionSettlementResponse response = service.getProductionSettlement(FACTORY_ID, PLAN_ID);

        assertFalse(response.getSettled());
        assertEquals(PLAN_ID, response.getProductionPlanId());
        verify(productionPlanRepository, never()).findByIdForUpdate(any());
        verify(productionSettlementRepository, never()).save(any());
    }

    @Test
    @DisplayName("BY_STOCK 仓库确认复用小结唯一 FG；同幂等键重放不建第二批次也不双入库")
    void confirmWarehouseReceipt_safetyStockReusesInterimFinishedGoodsAndIsIdempotent() {
        ProductionPlan plan = completedSafetyStockPlan();
        ProcessSheetRow row = submittedInterimRow();
        ProductionInterimSettlement interim = interimSettlement();
        FinishedGoodsBatch fg = interimFinishedGoods();
        AtomicReference<ProductionSettlement> stored = new AtomicReference<>();

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionPlanRepository.findByIdForUpdate(PLAN_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenAnswer(inv -> Optional.ofNullable(stored.get()));
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of(row));
        when(productionInterimSettlementRepository
                .findByFactoryIdAndProductionPlanIdAndDeletedAtIsNullOrderBySessionSeqAsc(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(interim));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumberIn(
                FACTORY_ID, Set.of("FG-P-001-S1-PT-1"))).thenReturn(List.of(fg));
        when(finishedGoodsBatchRepository.findById("fg-interim-1")).thenReturn(Optional.of(fg));
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> {
            ProductionSettlement saved = inv.getArgument(0);
            stored.set(saved);
            return saved;
        });
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(Collections.emptyList());

        ProductionWarehouseReceiptRequest request = receiptRequest("receipt-stock-1", "5", "盒", null, null);
        ProductionWarehouseReceiptResponse first = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, request, 11L);
        ProductionWarehouseReceiptResponse replay = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, request, 11L);

        assertEquals("POSTED", first.getPostingStatus());
        assertEquals("fg-interim-1", first.getFinishedGoodsBatchId());
        assertEquals("fg-interim-1", replay.getFinishedGoodsBatchId());
        assertEquals(0, new BigDecimal("5").compareTo(first.getWarehouseReceivedQuantity()));
        assertEquals("box", first.getQuantityUnit());
        verify(finishedGoodsBatchRepository, never()).save(any());
        verify(materialBatchRepository, never()).save(any());
        verify(materialConsumptionRepository, never()).save(any());
        verify(productionSettlementRepository, times(1)).save(any(ProductionSettlement.class));
    }

    @Test
    @DisplayName("BY_STOCK 历史桥接遇到未正式提交报工时明确拒绝且零库存写入")
    void bridgeByStockSettlement_safetyStockIncompleteRowsRejectedWithoutSideEffects() {
        ProductionPlan plan = completedSafetyStockPlan();
        ProcessSheetRow draft = submittedInterimRow();
        draft.setSubmissionStatus(ProcessSheetRow.SUBMISSION_DRAFT);

        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.empty());
        when(productionPlanRepository.findByIdForUpdate(PLAN_ID)).thenReturn(Optional.of(plan));
        when(processSheetRowRepository.findByFactoryIdAndPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of(draft));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.bridgeByStockSettlement(FACTORY_ID, PLAN_ID));

        assertEquals("BY_STOCK_SETTLEMENT_ROWS_INCOMPLETE", ex.getErrorCode());
        verify(productionSettlementRepository, never()).save(any());
        verify(finishedGoodsBatchRepository, never()).save(any());
        verify(materialBatchRepository, never()).save(any());
    }

    @Test
    @DisplayName("raw-centric multi-output receipt never creates a finished batch for the raw owner")
    void confirmWarehouseReceipt_rawCentricMultiOutput_doesNotCreateRawOwnerBatch() {
        ProductionPlan plan = plan();
        plan.setProductTypeId("RAW-OWNER");
        plan.setTargetFinishedGoodIds(List.of("FG-SKU-A", "FG-SKU-B"));
        ProductionSettlement settlement = settled();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.confirmWarehouseReceipt(
                        FACTORY_ID, PLAN_ID, receiptRequest("receipt-multi", "90", "kg", null, null), 11L));

        assertEquals("MULTI_OUTPUT_RECEIPT_REQUIRES_LINES", ex.getErrorCode());
        verify(finishedGoodsBatchRepository, never()).save(any());
    }

    @Test
    @DisplayName("Workflow receipt fails closed when immutable plan authority is incomplete")
    void confirmWarehouseReceipt_workflowAuthorityIncomplete_neverFallsBackToOwnerSku() {
        ProductionPlan plan = plan();
        plan.setProductTypeId("RAW-OWNER");
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setSelectedWorkflowId(44L);
        plan.setSelectedWorkflowVersion(3);
        ProductionSettlement settlement = settled();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.confirmWarehouseReceipt(
                        FACTORY_ID, PLAN_ID,
                        receiptRequest("receipt-workflow-incomplete", "90", "kg", null, null),
                        11L));

        assertEquals(409, ex.getCode());
        assertEquals("WORKFLOW_RECEIPT_AUTHORITY_INCOMPLETE", ex.getErrorCode());
        verify(productionSettlementOutputLineRepository, never())
                .lockByFactoryIdAndSettlementId(any(), any());
        verify(finishedGoodsBatchRepository, never()).save(any());
    }

    @Test
    @DisplayName("Workflow receipt requires server-derived output lines and never falls back to scalar receipt")
    void confirmWarehouseReceipt_workflowOutputLinesMissing_neverFallsBackToOwnerSku() {
        ProductionPlan plan = plan();
        plan.setProductTypeId("RAW-OWNER");
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setSelectedWorkflowId(44L);
        plan.setSelectedWorkflowVersion(3);
        plan.setSelectedWorkflowRevisionId(4403L);
        plan.setSelectedWorkflowRevisionHash("revision-hash-v3");
        plan.setSelectedBomFamilyId("family-v3");
        plan.setSelectedBomRecipeIdsByProduct(Map.of("FG-SKU-A", "bom-a"));
        plan.setSelectedBomVersionsByProduct(Map.of("FG-SKU-A", 2));
        plan.setWorkflowOutputUnitsByProduct(Map.of("FG-SKU-A", "kg"));
        plan.setTargetFinishedGoodIds(List.of("FG-SKU-A"));
        ProductionSettlement settlement = settled();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(productionSettlementOutputLineRepository.lockByFactoryIdAndSettlementId(
                FACTORY_ID, settlement.getId())).thenReturn(Collections.emptyList());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.confirmWarehouseReceipt(
                        FACTORY_ID, PLAN_ID,
                        receiptRequest("receipt-workflow-no-lines", "90", "kg", null, null),
                        11L));

        assertEquals(409, ex.getCode());
        assertEquals("WORKFLOW_RECEIPT_OUTPUT_LINES_REQUIRED", ex.getErrorCode());
        verify(finishedGoodsBatchRepository, never()).save(any());
        verify(productionSettlementRepository, never()).save(any());
    }

    @Test
    @DisplayName("Mixed-unit Workflow receipt persists only output lines and leaves scalar totals null")
    void confirmWarehouseReceipt_mixedUnits_neverAddsIncompatibleQuantities() {
        ProductionPlan plan = plan();
        plan.setProductTypeId("RAW-OWNER");
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setSelectedWorkflowId(44L);
        plan.setSelectedWorkflowVersion(3);
        plan.setSelectedWorkflowRevisionId(4403L);
        plan.setSelectedWorkflowRevisionHash("revision-hash-v3");
        plan.setSelectedBomFamilyId("family-v3");
        plan.setSelectedBomRecipeIdsByProduct(Map.of(
                "FG-SKU-A", "bom-a",
                "FG-SKU-B", "bom-b"));
        plan.setSelectedBomVersionsByProduct(Map.of(
                "FG-SKU-A", 2,
                "FG-SKU-B", 2));
        plan.setWorkflowOutputUnitsByProduct(Map.of(
                "FG-SKU-A", "kg",
                "FG-SKU-B", "box"));
        plan.setTargetFinishedGoodIds(List.of("FG-SKU-A", "FG-SKU-B"));

        ProductionSettlement settlement = settled();
        settlement.setActualFinishedQuantity(null);
        settlement.setQuantityUnit(null);
        ProductionSettlementOutputLine kgLine = workflowOutputLine(
                settlement, "FG-SKU-A", "FG-A-001", "kg", "bom-a", new BigDecimal("8"));
        ProductionSettlementOutputLine boxLine = workflowOutputLine(
                settlement, "FG-SKU-B", "FG-B-001", "box", "bom-b", new BigDecimal("3"));

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(productionSettlementOutputLineRepository.lockByFactoryIdAndSettlementId(
                FACTORY_ID, settlement.getId())).thenReturn(List.of(kgLine, boxLine));
        when(productTypeRepository.findByIdAndFactoryId(any(), eq(FACTORY_ID)))
                .thenAnswer(invocation -> {
                    ProductType product = new ProductType();
                    product.setId(invocation.getArgument(0));
                    product.setFactoryId(FACTORY_ID);
                    product.setName(invocation.getArgument(0));
                    product.setUnit("FG-SKU-A".equals(invocation.getArgument(0)) ? "kg" : "box");
                    return Optional.of(product);
                });
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY_ID)).thenReturn("WH-FG-ID");
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class)))
                .thenAnswer(invocation -> {
                    FinishedGoodsBatch batch = invocation.getArgument(0);
                    batch.setId("fg-" + batch.getProductTypeId());
                    return batch;
                });
        when(productionSettlementRepository.save(any(ProductionSettlement.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        ProductionWarehouseReceiptRequest request = new ProductionWarehouseReceiptRequest();
        request.setIdempotencyKey("receipt-mixed-units");
        request.setOutputLines(List.of(
                ProductionWarehouseReceiptRequest.ReceiptLine.builder()
                        .productTypeId("FG-SKU-A")
                        .batchNumber("FG-A-001")
                        .receivedQuantity(new BigDecimal("8"))
                        .quantityUnit("kg")
                        .build(),
                ProductionWarehouseReceiptRequest.ReceiptLine.builder()
                        .productTypeId("FG-SKU-B")
                        .batchNumber("FG-B-001")
                        .receivedQuantity(new BigDecimal("3"))
                        .quantityUnit("box")
                        .build()));

        ProductionWarehouseReceiptResponse response = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, request, 11L);

        assertNull(settlement.getWarehouseReceivedQuantity());
        assertNull(settlement.getWarehouseVarianceQuantity());
        assertNull(settlement.getQuantityUnit());
        assertNull(response.getProductionReportedQuantity());
        assertNull(response.getWarehouseReceivedQuantity());
        verify(finishedGoodsBatchRepository, times(2)).save(any(FinishedGoodsBatch.class));
    }

    @Test
    @DisplayName("Workflow 成品支持 6+3+1 分次入库，重放不重复增加，收齐后才完结")
    void confirmWarehouseReceipt_workflowOutput_supportsIncrementalReceipts() {
        ProductionPlan plan = workflowPlanWithSingleOutput();
        ProductionSettlement settlement = settled();
        settlement.setActualFinishedQuantity(new BigDecimal("10"));
        settlement.setQuantityUnit("box");
        ProductionSettlementOutputLine line = workflowOutputLine(
                settlement, "FG-SKU-A", "FG-SPLIT-001", "box", "bom-a", new BigDecimal("10"));
        java.util.concurrent.atomic.AtomicReference<FinishedGoodsBatch> storedBatch =
                new java.util.concurrent.atomic.AtomicReference<>();

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(productionSettlementOutputLineRepository.lockByFactoryIdAndSettlementId(
                FACTORY_ID, settlement.getId())).thenReturn(List.of(line));
        when(productionSettlementOutputLineRepository
                .findByFactoryIdAndSettlementIdOrderByProductTypeIdAscReportedBatchNumberAsc(
                        FACTORY_ID, settlement.getId())).thenReturn(List.of(line));
        when(productTypeRepository.findByIdAndFactoryId("FG-SKU-A", FACTORY_ID))
                .thenReturn(Optional.of(productType("FG-SKU-A", "box")));
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY_ID)).thenReturn("WH-FG-ID");
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, "FG-SPLIT-001"))
                .thenAnswer(invocation -> Optional.ofNullable(storedBatch.get()));
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class))).thenAnswer(invocation -> {
            FinishedGoodsBatch batch = invocation.getArgument(0);
            if (batch.getId() == null) batch.setId("fg-split-001");
            storedBatch.set(batch);
            return batch;
        });
        when(productionSettlementOutputLineRepository.saveAll(anyList()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(productionSettlementRepository.save(any(ProductionSettlement.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        ProductionWarehouseReceiptResponse first = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, workflowReceipt("split-6", "FG-SKU-A", "FG-SPLIT-001", "6"), 11L);
        assertEquals(0, new BigDecimal("6").compareTo(line.getReceivedQuantity()));
        assertEquals("PARTIALLY_RECEIVED", line.getStatus());
        ProductionWarehouseReceiptResponse replay = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, workflowReceipt("split-6", "FG-SKU-A", "FG-SPLIT-001", "6"), 11L);
        ProductionWarehouseReceiptResponse second = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, workflowReceipt("split-3", "FG-SKU-A", "FG-SPLIT-001", "3"), 11L);
        ProductionWarehouseReceiptResponse third = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, workflowReceipt("split-1", "FG-SKU-A", "FG-SPLIT-001", "1"), 11L);

        assertEquals("PENDING_WAREHOUSE_RECEIPT", first.getPostingStatus());
        assertEquals(0, new BigDecimal("4").compareTo(first.getVarianceQuantity()));
        assertEquals(0, new BigDecimal("6").compareTo(replay.getWarehouseReceivedQuantity()));
        assertEquals("PENDING_WAREHOUSE_RECEIPT", second.getPostingStatus());
        assertEquals(0, new BigDecimal("1").compareTo(second.getVarianceQuantity()));
        assertEquals("POSTED", third.getPostingStatus());
        assertEquals(0, BigDecimal.ZERO.compareTo(third.getVarianceQuantity()));
        assertEquals(0, new BigDecimal("10").compareTo(line.getReceivedQuantity()));
        assertEquals(0, new BigDecimal("10").compareTo(storedBatch.get().getProducedQuantity()));
        assertEquals("RECEIVED", line.getStatus());
        verify(finishedGoodsBatchRepository, times(3)).save(any(FinishedGoodsBatch.class));
    }

    @Test
    @DisplayName("Workflow 分次入库按报产数量稳定计算成本并同步既有成品库存与响应")
    void confirmWarehouseReceipt_workflowPartialReceipt_keepsReportedUnitCostInInventoryAndResponse() {
        ProductionPlan plan = workflowPlanWithSingleOutput();
        plan.setWorkflowOutputUnitsByProduct(Map.of("FG-SKU-A", "kg"));
        ProductionSettlement settlement = settled();
        settlement.setActualFinishedQuantity(new BigDecimal("0.02"));
        settlement.setQuantityUnit("kg");
        ProductionSettlementOutputLine line = workflowOutputLine(
                settlement, "FG-SKU-A", "FG-COST-001", "kg", "bom-a", new BigDecimal("0.02"));
        AtomicReference<FinishedGoodsBatch> storedBatch = new AtomicReference<>();

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(productionSettlementOutputLineRepository.lockByFactoryIdAndSettlementId(
                FACTORY_ID, settlement.getId())).thenReturn(List.of(line));
        when(productionSettlementOutputLineRepository
                .findByFactoryIdAndSettlementIdOrderByProductTypeIdAscReportedBatchNumberAsc(
                        FACTORY_ID, settlement.getId())).thenReturn(List.of(line));
        when(productTypeRepository.findByIdAndFactoryId("FG-SKU-A", FACTORY_ID))
                .thenReturn(Optional.of(productType("FG-SKU-A", "kg")));
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY_ID)).thenReturn("WH-FG-ID");
        when(orderCostBreakdownService.computeByPlan(FACTORY_ID, PLAN_ID, false))
                .thenReturn(OrderCostBreakdownDTO.builder().hasData(true)
                        .totalCost(new BigDecimal("0.56")).build())
                .thenReturn(OrderCostBreakdownDTO.builder().hasData(false).build());
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, "FG-COST-001"))
                .thenAnswer(invocation -> Optional.ofNullable(storedBatch.get()));
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class))).thenAnswer(invocation -> {
            FinishedGoodsBatch batch = invocation.getArgument(0);
            if (batch.getId() == null) batch.setId("fg-cost-001");
            storedBatch.set(batch);
            return batch;
        });
        when(productionSettlementOutputLineRepository.saveAll(anyList()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(productionSettlementRepository.save(any(ProductionSettlement.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        ProductionWarehouseReceiptResponse first = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, workflowReceipt("cost-1", "FG-SKU-A", "FG-COST-001", "0.01", "kg"), 11L);
        assertEquals(0, new BigDecimal("28").compareTo(line.getUnitCost()));
        assertEquals(0, new BigDecimal("28").compareTo(storedBatch.get().getUnitCost()));
        assertEquals(0, new BigDecimal("28").compareTo(first.getOutputLines().get(0).getUnitCost()));

        org.mockito.Mockito.doThrow(new BusinessException(409, "期间已关账")
                        .withCode("COST_PERIOD_NOT_OPEN"))
                .when(productionCostConsistency).assertChangeAllowed(FACTORY_ID, PLAN_ID);
        ProductionWarehouseReceiptResponse replay = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, workflowReceipt("cost-1", "FG-SKU-A", "FG-COST-001", "0.01", "kg"), 11L);
        assertEquals(0, new BigDecimal("28").compareTo(replay.getOutputLines().get(0).getUnitCost()));
        assertEquals(0, new BigDecimal("0.01").compareTo(storedBatch.get().getProducedQuantity()));
        org.mockito.Mockito.reset(productionCostConsistency);

        ProductionWarehouseReceiptResponse second = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, workflowReceipt("cost-2", "FG-SKU-A", "FG-COST-001", "0.01", "kg"), 11L);
        assertEquals(0, new BigDecimal("0.02").compareTo(storedBatch.get().getProducedQuantity()));
        assertNull(storedBatch.get().getUnitCost());
        assertNull(second.getOutputLines().get(0).getUnitCost());
        assertTrue(second.getWarnings().stream().anyMatch(message -> message.contains("单位成本留空")));
        verify(productionSettlementOutputLineRepository, times(2)).flush();
    }

    @Test
    @DisplayName("关账成本变更闸在结单锁和库存写入前拒绝仓库确认")
    void confirmWarehouseReceipt_costConsistencyGuardRejectsBeforeAnyReceiptWrite() {
        ProductionPlan plan = workflowPlanWithSingleOutput();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settled()));
        org.mockito.Mockito.doThrow(new BusinessException(409, "期间已关账")
                        .withCode("COST_PERIOD_NOT_OPEN"))
                .when(productionCostConsistency).assertChangeAllowed(FACTORY_ID, PLAN_ID);

        BusinessException error = assertThrows(BusinessException.class, () -> service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID,
                workflowReceipt("guarded", "FG-SKU-A", "FG-GUARDED", "0.01"), 11L));

        assertEquals("COST_PERIOD_NOT_OPEN", error.getErrorCode());
        verify(productionCostConsistency).assertChangeAllowed(FACTORY_ID, PLAN_ID);
        verify(productionSettlementRepository)
                .findByFactoryIdAndProductionPlanIdForUpdate(FACTORY_ID, PLAN_ID);
        verify(productionSettlementOutputLineRepository, never())
                .lockByFactoryIdAndSettlementId(anyString(), anyString());
        verify(productionSettlementRepository, never()).save(any(ProductionSettlement.class));
        verify(finishedGoodsBatchRepository, never()).save(any(FinishedGoodsBatch.class));
    }

    @Test
    @DisplayName("关账期间同幂等键重放直接返回原结果而不重新触发成本闸")
    void confirmWarehouseReceipt_sameIdempotencyReplayBypassesPeriodGuard() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        settlement.setWarehouseReceiptIdempotencyKey("already-received");
        settlement.setWarehouseReceivedQuantity(new BigDecimal("0.01"));
        settlement.setWarehouseReceivedAt(LocalDateTime.now());

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        org.mockito.Mockito.doThrow(new BusinessException(409, "期间已关账")
                        .withCode("COST_PERIOD_NOT_OPEN"))
                .when(productionCostConsistency).assertChangeAllowed(FACTORY_ID, PLAN_ID);

        ProductionWarehouseReceiptResponse response = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("already-received", "0.01", "kg", null, null), 11L);

        assertEquals(settlement.getPostingStatus(), response.getPostingStatus());
        verify(productionCostConsistency, never()).assertChangeAllowed(FACTORY_ID, PLAN_ID);
        verify(productionSettlementRepository, never()).save(any(ProductionSettlement.class));
        verify(finishedGoodsBatchRepository, never()).save(any(FinishedGoodsBatch.class));
    }

    @Test
    @DisplayName("既有成品成本数值变更同步退货链，等值 scale 变化不重复同步")
    void existingFinishedGoodsCostChangeSynchronizesDescendantsButIgnoresScaleOnlyChange() {
        ProductionPlan plan = workflowPlanWithSingleOutput();
        plan.setWorkflowOutputUnitsByProduct(Map.of("FG-SKU-A", "kg"));
        ProductionSettlement settlement = settled();
        ProductionSettlementOutputLine output = workflowOutputLine(
                settlement, "FG-SKU-A", "FG-SYNC-001", "kg", "bom-a", new BigDecimal("0.02"));
        output.setReceivedQuantity(new BigDecimal("0.02"));
        output.setUnitCost(new BigDecimal("28.000000"));
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setId("fg-sync-001");
        batch.setFactoryId(FACTORY_ID);
        batch.setProductionPlanId(PLAN_ID);
        batch.setProductTypeId("FG-SKU-A");
        batch.setBatchNumber("FG-SYNC-001");
        batch.setUnit("kg");
        batch.setProducedQuantity(new BigDecimal("0.01"));
        batch.setUnitCost(new BigDecimal("27.00"));
        batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);

        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, "FG-SYNC-001"))
                .thenReturn(Optional.of(batch));
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));

        ReflectionTestUtils.invokeMethod(service, "createFinishedGoodsForOutputLine",
                plan, settlement, output, new BigDecimal("0.01"), 11L);
        verify(returnedCostSynchronizationService).synchronize(
                eq(FACTORY_ID), eq(batch), eq(new BigDecimal("27.00")), eq(11L));
        verify(productionCostConsistency).invalidateCostIndicators(FACTORY_ID);

        org.mockito.Mockito.clearInvocations(returnedCostSynchronizationService, productionCostConsistency);
        batch.setUnitCost(new BigDecimal("28.0000"));
        output.setUnitCost(new BigDecimal("28.000000"));
        ReflectionTestUtils.invokeMethod(service, "createFinishedGoodsForOutputLine",
                plan, settlement, output, new BigDecimal("0.01"), 11L);
        verify(returnedCostSynchronizationService, never()).synchronize(
                anyString(), any(FinishedGoodsBatch.class), any(BigDecimal.class), any());
        verify(productionCostConsistency, never()).invalidateCostIndicators(anyString());

        batch.setProducedQuantity(new BigDecimal("0.01"));
        output.setReceivedQuantity(new BigDecimal("0.02"));
        output.setUnitCost(null);
        org.mockito.Mockito.doThrow(new BusinessException(409, "下游数量证据不一致")
                        .withCode("RECEIPT_COST_CLEAR_DOWNSTREAM_FACTS"))
                .when(returnedCostSynchronizationService)
                .assertCanClearAuthoritativeCost(anyString(), any(FinishedGoodsBatch.class), any(BigDecimal.class));
        assertThrows(BusinessException.class, () -> ReflectionTestUtils.invokeMethod(
                service, "createFinishedGoodsForOutputLine", plan, settlement, output,
                new BigDecimal("0.01"), 11L));
        verify(returnedCostSynchronizationService).assertCanClearAuthoritativeCost(
                eq(FACTORY_ID), eq(batch), eq(new BigDecimal("0.01")));
        assertEquals(0, new BigDecimal("0.01").compareTo(batch.getProducedQuantity()));
        assertEquals(0, new BigDecimal("28.0000").compareTo(batch.getUnitCost()));
        verify(finishedGoodsBatchRepository, times(2)).save(any(FinishedGoodsBatch.class));
    }

    @Test
    @DisplayName("Workflow 分次入库累计超收原子拒绝且库存与结单均不写")
    void confirmWarehouseReceipt_workflowOutput_overReceiptRejectedWithoutPartialWrite() {
        ProductionPlan plan = workflowPlanWithSingleOutput();
        ProductionSettlement settlement = settled();
        ProductionSettlementOutputLine line = workflowOutputLine(
                settlement, "FG-SKU-A", "FG-SPLIT-OVER", "box", "bom-a", new BigDecimal("10"));
        line.setReceivedQuantity(new BigDecimal("9"));
        line.setStatus("PARTIALLY_RECEIVED");

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID))
                .thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(productionSettlementOutputLineRepository.lockByFactoryIdAndSettlementId(
                FACTORY_ID, settlement.getId())).thenReturn(List.of(line));

        BusinessException ex = assertThrows(BusinessException.class, () -> service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, workflowReceipt("split-over", "FG-SKU-A", "FG-SPLIT-OVER", "2"), 11L));

        assertEquals("RECEIPT_EXCEEDS_PRODUCTION_REPORTED", ex.getErrorCode());
        assertEquals(new BigDecimal("9"), line.getReceivedQuantity());
        verify(finishedGoodsBatchRepository, never()).save(any());
        verify(productionSettlementOutputLineRepository, never()).saveAll(anyList());
        verify(productionSettlementRepository, never()).save(any());
    }

    @Test
    @DisplayName("🔴 结单族成本传导: 仓库确认实收成品 unitCost = 计划权威生产成本 / 入库量 (非 null)")
    void confirmWarehouseReceipt_propagatesUnitCost() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, "FG-P-001"))
                .thenReturn(Optional.empty());
        when(productTypeRepository.findByIdAndFactoryId("PT-1", FACTORY_ID)).thenReturn(Optional.empty());
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY_ID)).thenReturn("WH-FG-ID");
        // 权威生产成本 900, 入库 90 → unitCost = 900/90 = 10.0000 (与 SAFETY_STOCK 小结同基准)。
        when(orderCostBreakdownService.computeByPlan(FACTORY_ID, PLAN_ID, false))
                .thenReturn(OrderCostBreakdownDTO.builder()
                        .hasData(true).totalCost(new BigDecimal("900")).build());
        ArgumentCaptor<FinishedGoodsBatch> captor = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        when(finishedGoodsBatchRepository.save(captor.capture())).thenAnswer(inv -> {
            FinishedGoodsBatch batch = inv.getArgument(0);
            batch.setId("fg-1");
            return batch;
        });
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));

        service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("receipt-1", "90", "kg", null, null), 11L);

        FinishedGoodsBatch saved = captor.getValue();
        assertEquals("WH-FG-ID", saved.getWarehouseId());
        assertEquals(0, new BigDecimal("10.0000").compareTo(saved.getUnitCost()),
                "结单族成品应携带传导成本 10.0000, 而非 null");
    }

    @Test
    @DisplayName("结单入库的成品带来源订单和计划 (别单预留靠它认出这批货是谁的)")
    void confirmWarehouseReceipt_carriesTheSourceOrder() {
        ProductionPlan plan = plan();
        plan.setSourceOrderId("SO-SOURCE");
        ProductionSettlement settlement = settled();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, "FG-P-001"))
                .thenReturn(Optional.empty());
        when(productTypeRepository.findByIdAndFactoryId("PT-1", FACTORY_ID)).thenReturn(Optional.empty());
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY_ID)).thenReturn("WH-FG-ID");
        when(orderCostBreakdownService.computeByPlan(FACTORY_ID, PLAN_ID, false))
                .thenReturn(OrderCostBreakdownDTO.builder()
                        .hasData(true).totalCost(BigDecimal.ZERO).build());
        ArgumentCaptor<FinishedGoodsBatch> captor = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        when(finishedGoodsBatchRepository.save(captor.capture())).thenAnswer(inv -> {
            FinishedGoodsBatch batch = inv.getArgument(0);
            batch.setId("fg-1");
            return batch;
        });
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));

        service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("receipt-1", "90", "kg", null, null), 11L);

        assertEquals("SO-SOURCE", captor.getValue().getSourceSalesOrderId());
        assertEquals(PLAN_ID, captor.getValue().getProductionPlanId());
    }

    @Test
    @DisplayName("🔴 结单族成本传导诚实 null: 计划无成本基准 (总成本≤0 / 全未定价) → unitCost null 不伪造 ¥0")
    void confirmWarehouseReceipt_honestNullWhenNoCostBasis() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, "FG-P-001"))
                .thenReturn(Optional.empty());
        when(productTypeRepository.findByIdAndFactoryId("PT-1", FACTORY_ID)).thenReturn(Optional.empty());
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY_ID)).thenReturn("WH-FG-ID");
        // 权威成本 0 (全部投入未定价 / 无批次) → 诚实 null, 期末 COGS 结转 honest-null 排除。
        when(orderCostBreakdownService.computeByPlan(FACTORY_ID, PLAN_ID, false))
                .thenReturn(OrderCostBreakdownDTO.builder()
                        .hasData(true).totalCost(BigDecimal.ZERO).build());
        ArgumentCaptor<FinishedGoodsBatch> captor = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        when(finishedGoodsBatchRepository.save(captor.capture())).thenAnswer(inv -> {
            FinishedGoodsBatch batch = inv.getArgument(0);
            batch.setId("fg-1");
            return batch;
        });
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));

        service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("receipt-1", "90", "kg", null, null), 11L);

        assertNull(captor.getValue().getUnitCost(), "无成本基准时 unitCost 必须诚实 null, 不伪造 ¥0");
    }

    @Test
    @DisplayName("已结单成本重算: 良品0.99 + 回料0.01 共担成本, 两者单位成本逐格相等")
    void recalculateSettledPlanCosts_propagatesOneSharedUnitCostToGoodAndRework() {
        ProductionPlan plan = plan();
        plan.setStatus(ProductionPlanStatus.COMPLETED);
        ProductionSettlement settlement = settled();
        settlement.setPostingStatus("POSTED");
        ProductionSettlementOutputLine line = workflowOutputLine(
                settlement, "PT-1", "FG-P-001", "kg", "bom-1", new BigDecimal("0.99"));
        line.setReceivedQuantity(new BigDecimal("0.99"));
        line.setFinishedGoodsBatchId("fg-1");
        FinishedGoodsBatch fg = new FinishedGoodsBatch();
        fg.setId("fg-1");
        fg.setFactoryId(FACTORY_ID);
        fg.setProductionPlanId(PLAN_ID);
        SemiFinishedInventory rework = SemiFinishedInventory.builder()
                .id(366L).factoryId(FACTORY_ID).batchId(10882L)
                .intermediateBatchNo("REWORK-1").isRework(true)
                .producedQuantity(new BigDecimal("0.01"))
                .consumedQuantity(BigDecimal.ZERO).availableQuantity(new BigDecimal("0.01"))
                .build();
        ProductionBatch batch = new ProductionBatch();
        batch.setId(10882L);
        batch.setFactoryId(FACTORY_ID);
        batch.setProductionPlanId(PLAN_ID);
        batch.setActualQuantity(BigDecimal.ONE);
        batch.setGoodQuantity(BigDecimal.ONE);
        batch.setUnit("kg");

        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(FACTORY_ID, PLAN_ID))
                .thenReturn(Optional.of(settlement));
        when(productionSettlementOutputLineRepository.lockByFactoryIdAndSettlementId(FACTORY_ID, settlement.getId()))
                .thenReturn(List.of(line));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID))
                .thenReturn(List.of(batch));
        when(semiFinishedInventoryRepository.findByFactoryIdAndBatchIdAndDeletedAtIsNull(FACTORY_ID, 10882L))
                .thenReturn(List.of(rework));
        when(finishedGoodsBatchRepository.findByIdAndFactoryIdForUpdate("fg-1", FACTORY_ID))
                .thenReturn(Optional.of(fg));
        when(orderCostBreakdownService.computeByPlan(FACTORY_ID, PLAN_ID, false))
                .thenReturn(OrderCostBreakdownDTO.builder()
                        .hasData(true).totalCost(new BigDecimal("30.00"))
                        .rawMaterialCost(new BigDecimal("30.00"))
                        .laborCost(BigDecimal.ZERO).seasoningCost(BigDecimal.ZERO)
                        .packagingCost(BigDecimal.ZERO).build());

        var result = service.recalculateSettledPlanCosts(FACTORY_ID, PLAN_ID);

        assertEquals(0, new BigDecimal("30.0000").compareTo(result.getSharedUnitCost()));
        assertEquals(0, line.getUnitCost().compareTo(rework.getUnitCost()),
                "良品与回料必须写入同一个量化后的单位成本");
        assertEquals(0, new BigDecimal("30.0000").compareTo(fg.getUnitCost()));
        assertEquals(0, new BigDecimal("0.30").compareTo(rework.getAccumulatedCost()));
        assertEquals(1, result.getFinishedGoodsBatchCount());
        assertEquals(1, result.getReworkWipCount());
        verify(productionSettlementOutputLineRepository).saveAll(List.of(line));
        verify(semiFinishedInventoryRepository).saveAll(List.of(rework));
        verify(finishedGoodsBatchRepository).save(fg);
    }

    @Test
    void recalculateMultiOutput_doesNotCopyPlanPoolIntoEachReportedBatch() {
        ProductionPlan plan = plan(); plan.setStatus(ProductionPlanStatus.COMPLETED);
        ProductionSettlement settlement = settled(); settlement.setPostingStatus("POSTED");
        var a = workflowOutputLine(settlement, "PT-A", "A", "盒", "bom-a", BigDecimal.ONE);
        var b = workflowOutputLine(settlement, "PT-B", "B", "盒", "bom-b", BigDecimal.ONE);
        a.setCostAllocationRatio(new BigDecimal("40")); b.setCostAllocationRatio(new BigDecimal("60"));
        a.setReceivedQuantity(BigDecimal.ONE); b.setReceivedQuantity(BigDecimal.ONE);
        a.setFinishedGoodsBatchId("fg-a"); b.setFinishedGoodsBatchId("fg-b");
        var ba = new ProductionBatch(); ba.setId(300L); ba.setTotalCost(new BigDecimal("12.4"));
        var bb = new ProductionBatch(); bb.setId(301L); bb.setTotalCost(new BigDecimal("18.6"));
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(FACTORY_ID, PLAN_ID))
                .thenReturn(Optional.of(settlement));
        when(productionSettlementOutputLineRepository.lockByFactoryIdAndSettlementId(FACTORY_ID, settlement.getId()))
                .thenReturn(List.of(a,b));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of(ba,bb));
        for (var id : List.of("fg-a","fg-b")) {
            var fg = new FinishedGoodsBatch(); fg.setId(id); fg.setFactoryId(FACTORY_ID); fg.setProductionPlanId(PLAN_ID);
            when(finishedGoodsBatchRepository.findByIdAndFactoryIdForUpdate(id, FACTORY_ID)).thenReturn(Optional.of(fg));
        }
        when(orderCostBreakdownService.computeByPlan(FACTORY_ID, PLAN_ID, false))
                .thenReturn(OrderCostBreakdownDTO.builder().hasData(true).totalCost(new BigDecimal("31"))
                        .rawMaterialCost(new BigDecimal("30")).packagingCost(BigDecimal.ONE).build());
        service.recalculateSettledPlanCosts(FACTORY_ID, PLAN_ID);
        assertEquals(0, new BigDecimal("31").compareTo(a.getAllocatedCost().add(b.getAllocatedCost())));
        assertEquals(0, new BigDecimal("12.4").compareTo(ba.getTotalCost()));
        assertEquals(0, new BigDecimal("18.6").compareTo(bb.getTotalCost()));
        verify(productionBatchRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("仓库实收短少超过10kg容差时生成中转挂账")
    void confirmWarehouseReceipt_shortBeyondTolerance_createsTransitLedger() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, "FG-P-001"))
                .thenReturn(Optional.empty());
        when(productTypeRepository.findByIdAndFactoryId("PT-1", FACTORY_ID)).thenReturn(Optional.empty());
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY_ID)).thenReturn("WH-FG-ID");
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class))).thenAnswer(inv -> {
            FinishedGoodsBatch batch = inv.getArgument(0);
            batch.setId("fg-1");
            return batch;
        });
        when(productionTransitLedgerRepository.save(any(ProductionTransitLedger.class))).thenAnswer(inv -> {
            ProductionTransitLedger ledger = inv.getArgument(0);
            ledger.setId("ledger-1");
            return ledger;
        });
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));

        ProductionWarehouseReceiptResponse response = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("receipt-2", "70", "kg", "仓库实收短少", "WAREHOUSE"), 11L);

        assertEquals("PENDING_CLEARING", response.getPostingStatus());
        assertEquals("fg-1", response.getFinishedGoodsBatchId());
        assertEquals("ledger-1", response.getTransitLedgerId());
        assertEquals(new BigDecimal("20"), response.getVarianceQuantity());
        assertTrue(response.getWarnings().get(0).contains("中转挂账"));
    }

    @Test
    @DisplayName("仓库实收短少超过容差但责任侧待核对时拒绝确认")
    void confirmWarehouseReceipt_shortBeyondTolerancePendingResponsibility_rejected() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.confirmWarehouseReceipt(
                        FACTORY_ID, PLAN_ID,
                        receiptRequest("receipt-3", "70", "kg", "仓库实收短少", "PENDING"),
                        11L));

        assertEquals("PRODUCTION_RECEIPT_RESPONSIBILITY_REQUIRED", ex.getErrorCode());
        verify(finishedGoodsBatchRepository, never()).save(any());
        verify(productionTransitLedgerRepository, never()).save(any());
    }

    @Test
    @DisplayName("中转挂账清账后结单状态回到已过账")
    void clearProductionTransitLedger_resolvesOpenLedgerAndPostsSettlement() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        settlement.setPostingStatus("PENDING_CLEARING");
        ProductionTransitLedger ledger = new ProductionTransitLedger();
        ledger.setId("ledger-1");
        ledger.setFactoryId(FACTORY_ID);
        ledger.setSettlementId("settlement-1");
        ledger.setStatus("OPEN");
        ledger.setNote("仓库实收短少");
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(productionTransitLedgerRepository.findOpenByFactoryIdAndSettlementIdForUpdate(
                FACTORY_ID, "settlement-1", "OPEN")).thenReturn(Optional.of(ledger));
        when(productionTransitLedgerRepository.save(any(ProductionTransitLedger.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        ProductionTransitClearingRequest request = new ProductionTransitClearingRequest("仓库侧已处理", "盘点后确认");

        ProductionWarehouseReceiptResponse response =
                service.clearProductionTransitLedger(FACTORY_ID, PLAN_ID, request, 12L);

        assertEquals("POSTED", response.getPostingStatus());
        assertEquals("RESOLVED", ledger.getStatus());
        assertEquals("POSTED", settlement.getPostingStatus());
        assertTrue(ledger.getNote().contains("仓库侧已处理"));
    }

    @Test
    @DisplayName("同一仓库确认幂等键重复提交返回原入库结果")
    void confirmWarehouseReceipt_sameIdempotencyAfterReceipt_returnsExisting() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        settlement.setWarehouseReceivedAt(java.time.LocalDateTime.now());
        settlement.setWarehouseReceiptIdempotencyKey("receipt-1");
        settlement.setWarehouseReceivedQuantity(new BigDecimal("90"));
        settlement.setWarehouseVarianceQuantity(BigDecimal.ZERO);
        settlement.setPostingStatus("POSTED");
        settlement.setFinishedGoodsBatchId("fg-1");
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));

        ProductionWarehouseReceiptResponse response = service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("receipt-1", "90", "kg", null, null), 11L);

        assertEquals("POSTED", response.getPostingStatus());
        assertEquals("fg-1", response.getFinishedGoodsBatchId());
        verify(finishedGoodsBatchRepository, never()).save(any());
        verify(productionTransitLedgerRepository, never()).save(any());
    }

    private ProductionPlan completedSafetyStockPlan() {
        ProductionPlan plan = plan();
        plan.setSourceType(com.cretas.aims.entity.enums.PlanSourceType.SAFETY_STOCK);
        plan.setStatus(ProductionPlanStatus.COMPLETED);
        plan.setPlannedQuantity(new BigDecimal("5"));
        plan.setPlannedUnit("盒");
        return plan;
    }

    private ProcessSheetRow submittedInterimRow() {
        ProcessSheetRow row = new ProcessSheetRow();
        row.setFactoryId(FACTORY_ID);
        row.setPlanId(PLAN_ID);
        row.setClientRowId("row-1");
        row.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        row.setInterimSettledAt(LocalDateTime.of(2026, 7, 20, 5, 32));
        return row;
    }

    private ProductionInterimSettlement interimSettlement() {
        return ProductionInterimSettlement.builder()
                .id("interim-1")
                .factoryId(FACTORY_ID)
                .productionPlanId(PLAN_ID)
                .sessionSeq(1)
                .postedAt(LocalDateTime.of(2026, 7, 20, 5, 32))
                .postedBy(10L)
                .summary(Map.of(
                        "sessionSeq", 1,
                        "finishedQuantity", new BigDecimal("5"),
                        "finishedGoodsBatchNumbers", List.of("FG-P-001-S1-PT-1")))
                .build();
    }

    private FinishedGoodsBatch interimFinishedGoods() {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setId("fg-interim-1");
        batch.setFactoryId(FACTORY_ID);
        batch.setProductionPlanId(PLAN_ID);
        batch.setBatchNumber("FG-P-001-S1-PT-1");
        batch.setProductTypeId("PT-1");
        batch.setProducedQuantity(new BigDecimal("5.0000"));
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setUnit("box");
        batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        return batch;
    }

    private ProductionPlan plan() {
        ProductionPlan plan = new ProductionPlan();
        plan.setId(PLAN_ID);
        plan.setFactoryId(FACTORY_ID);
        plan.setPlanNumber("P-001");
        plan.setProductTypeId("PT-1");
        plan.setPlannedQuantity(new BigDecimal("100"));
        plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
        return plan;
    }

    private ProductionSettlementRequest baseRequest() {
        return ProductionSettlementRequest.builder()
                .idempotencyKey("idem-1")
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .actualFinishedQuantity(new BigDecimal("90"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO)
                .rawMaterialConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .materialBatchId("MB-1")
                        .quantity(new BigDecimal("12"))
                        .unit("kg")
                        .build()))
                .semiFinishedConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .semiFinishedInventoryId(7L)
                        .quantity(new BigDecimal("5"))
                        .unit("kg")
                        .build()))
                .laborSegments(List.of(ProductionSettlementRequest.LaborSegment.builder()
                        .workerName("operator")
                        .minutes(120)
                        .headcount(2)
                        .build()))
                .build();
    }

    private ProductionSettlement settled() {
        ProductionSettlement settlement = new ProductionSettlement();
        settlement.setId("settlement-1");
        settlement.setFactoryId(FACTORY_ID);
        settlement.setProductionPlanId(PLAN_ID);
        settlement.setPlanNumber("P-001");
        settlement.setPlannedQuantity(new BigDecimal("100"));
        settlement.setActualFinishedQuantity(new BigDecimal("90"));
        settlement.setActualSemiFinishedQuantity(BigDecimal.ZERO);
        settlement.setQuantityUnit("kg");
        settlement.setPlanStatusAfter(ProductionPlanStatus.COMPLETED);
        settlement.setPostingStatus("PENDING_WAREHOUSE_RECEIPT");
        return settlement;
    }

    private ProductionSettlementOutputLine workflowOutputLine(
            ProductionSettlement settlement,
            String productTypeId,
            String batchNumber,
            String unit,
            String recipeId,
            BigDecimal quantity) {
        ProductionSettlementOutputLine line = ProductionSettlementOutputLine.create();
        line.setFactoryId(FACTORY_ID);
        line.setSettlementId(settlement.getId());
        line.setProductionPlanId(PLAN_ID);
        line.setProductTypeId(productTypeId);
        line.setReportedBatchNumber(batchNumber);
        line.setReportedQuantity(quantity);
        line.setQuantityUnit(unit);
        line.setBomFamilyId("family-v3");
        line.setBomRecipeId(recipeId);
        line.setBomRecipeVersion(2);
        line.setTargetTerminalNodeId("terminal-" + productTypeId);
        line.setOutputRole(BomRecipe.OutputRole.MAIN);
        line.setCostAllocationRatio(BigDecimal.ONE);
        return line;
    }

    private ProductionWarehouseReceiptRequest receiptRequest(String key, String quantity, String unit,
                                                            String reason, String responsibilitySide) {
        ProductionWarehouseReceiptRequest request = new ProductionWarehouseReceiptRequest();
        request.setIdempotencyKey(key);
        request.setReceivedQuantity(new BigDecimal(quantity));
        request.setQuantityUnit(unit);
        request.setVarianceReason(reason);
        request.setResponsibilitySide(responsibilitySide);
        return request;
    }

    private MaterialBatch materialBatch() {
        MaterialBatch batch = new MaterialBatch();
        batch.setId("MB-1");
        batch.setFactoryId(FACTORY_ID);
        batch.setBatchNumber("B-001");
        batch.setMaterialTypeId("RM-1");
        batch.setReceiptQuantity(new BigDecimal("30"));
        batch.setUsedQuantity(new BigDecimal("4"));
        batch.setReservedQuantity(new BigDecimal("1"));
        batch.setQuantityUnit("kg");
        batch.setWarehouseId("WH-LOG-ID");
        batch.setStatus(MaterialBatchStatus.AVAILABLE);
        return batch;
    }

    private void stubCurrentBom(String materialTypeId) {
        stubCurrentBomFor("PT-1", "bom-1", materialTypeId);
    }

    private void stubCurrentBomFor(String productTypeId, String recipeId, String materialTypeId) {
        BomRecipe recipe = BomRecipe.builder()
                .id(recipeId)
                .factoryId(FACTORY_ID)
                .recipeCode("BOM-" + productTypeId)
                .productTypeId(productTypeId)
                .productName("Product")
                .outputQuantityPerUnit(BigDecimal.ONE)
                .build();
        BomRecipeItem item = BomRecipeItem.builder()
                .recipeId(recipeId)
                .factoryId(FACTORY_ID)
                .materialTypeId(materialTypeId)
                .standardQuantity(BigDecimal.ONE)
                .unit("kg")
                .build();
        when(bomRecipeRepository.findByFactoryIdAndProductTypeIdAndIsCurrentTrue(FACTORY_ID, productTypeId))
                .thenReturn(Optional.of(recipe));
        when(bomRecipeItemRepository.findByRecipeIdOrderBySortOrderAsc(recipeId))
                .thenReturn(List.of(item));
    }

    private void stubPinnedBom(String recipeId, String productTypeId, int version, String materialTypeId) {
        BomRecipe recipe = BomRecipe.builder()
                .id(recipeId)
                .factoryId(FACTORY_ID)
                .recipeCode("BOM-PINNED-" + productTypeId)
                .productTypeId(productTypeId)
                .productName("Pinned Product")
                .version(version)
                .outputQuantityPerUnit(BigDecimal.ONE)
                .build();
        BomRecipeItem item = BomRecipeItem.builder()
                .recipeId(recipeId)
                .factoryId(FACTORY_ID)
                .materialTypeId(materialTypeId)
                .standardQuantity(BigDecimal.ONE)
                .unit("kg")
                .build();
        org.mockito.Mockito.lenient().when(bomRecipeRepository.findById(recipeId)).thenReturn(Optional.of(recipe));
        when(bomRecipeItemRepository.findByRecipeIdOrderBySortOrderAsc(recipeId))
                .thenReturn(List.of(item));
    }

    private ProductionPlan workflowPlanWithTwoOutputs() {
        ProductionPlan plan = plan();
        plan.setProductTypeId("RAW-OWNER");
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setSelectedWorkflowId(44L);
        plan.setSelectedWorkflowVersion(3);
        plan.setSelectedWorkflowRevisionId(4403L);
        plan.setSelectedWorkflowRevisionHash("revision-hash-v3");
        plan.setSelectedBomFamilyId("family-v3");
        plan.setSelectedBomRecipeIdsByProduct(Map.of("FG-A", "bom-a", "FG-B", "bom-b"));
        plan.setSelectedBomVersionsByProduct(Map.of("FG-A", 2, "FG-B", 2));
        plan.setWorkflowOutputUnitsByProduct(Map.of("FG-A", "box", "FG-B", "kg"));
        plan.setTargetFinishedGoodIds(List.of("FG-A", "FG-B"));
        return plan;
    }

    private ProductionPlan workflowPlanWithSingleOutput() {
        ProductionPlan plan = plan();
        plan.setProductTypeId("RAW-OWNER");
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setSelectedWorkflowId(44L);
        plan.setSelectedWorkflowVersion(3);
        plan.setSelectedWorkflowRevisionId(4403L);
        plan.setSelectedWorkflowRevisionHash("revision-hash-v3");
        plan.setSelectedBomFamilyId("family-v3");
        plan.setSelectedBomRecipeIdsByProduct(Map.of("FG-SKU-A", "bom-a"));
        plan.setSelectedBomVersionsByProduct(Map.of("FG-SKU-A", 2));
        plan.setWorkflowOutputUnitsByProduct(Map.of("FG-SKU-A", "box"));
        plan.setTargetFinishedGoodIds(List.of("FG-SKU-A"));
        return plan;
    }

    private ProductType productType(String id, String unit) {
        ProductType product = new ProductType();
        product.setId(id);
        product.setFactoryId(FACTORY_ID);
        product.setName(id);
        product.setUnit(unit);
        return product;
    }

    private ProductionWarehouseReceiptRequest workflowReceipt(
            String key, String productTypeId, String batchNumber, String quantity) {
        return workflowReceipt(key, productTypeId, batchNumber, quantity, "box");
    }

    private ProductionWarehouseReceiptRequest workflowReceipt(
            String key, String productTypeId, String batchNumber, String quantity, String unit) {
        ProductionWarehouseReceiptRequest request = new ProductionWarehouseReceiptRequest();
        request.setIdempotencyKey(key);
        request.setOutputLines(List.of(ProductionWarehouseReceiptRequest.ReceiptLine.builder()
                .productTypeId(productTypeId)
                .batchNumber(batchNumber)
                .receivedQuantity(new BigDecimal(quantity))
                .quantityUnit(unit)
                .build()));
        return request;
    }

    private void stubWorkflowPinnedBom(String recipeId,
                                       String productTypeId,
                                       String terminalNodeId,
                                       String materialTypeId) {
        BomRecipe recipe = BomRecipe.builder()
                .id(recipeId)
                .factoryId(FACTORY_ID)
                .recipeCode("BOM-WORKFLOW-" + productTypeId)
                .productTypeId(productTypeId)
                .productName(productTypeId)
                .version(2)
                .bomFamilyId("family-v3")
                .workflowRevisionId(4403L)
                .workflowRevisionHash("revision-hash-v3")
                .targetTerminalNodeId(terminalNodeId)
                .outputRole(BomRecipe.OutputRole.MAIN)
                .costAllocationRatio(BigDecimal.ONE)
                .outputQuantityPerUnit(BigDecimal.ONE)
                .outputUnit("FG-B".equals(productTypeId) ? "kg" : "box")
                .build();
        BomRecipeItem item = BomRecipeItem.builder()
                .recipeId(recipeId)
                .factoryId(FACTORY_ID)
                .materialTypeId(materialTypeId)
                .workflowMaterialNodeId("raw-node-" + productTypeId)
                .workflowInputPortId("raw-port-" + productTypeId)
                .standardQuantity(BigDecimal.ONE)
                .unit("kg")
                .build();
        org.mockito.Mockito.lenient().when(bomRecipeRepository.findById(recipeId)).thenReturn(Optional.of(recipe));
        when(bomRecipeItemRepository.findByRecipeIdOrderBySortOrderAsc(recipeId))
                .thenReturn(List.of(item));
    }

    private ProductionSettlementRequest rawOnlyRequest(String idempotencyKey, String lineProductTypeId) {
        return ProductionSettlementRequest.builder()
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("测试人工补录")
                .idempotencyKey(idempotencyKey)
                .actualFinishedQuantity(new BigDecimal("90"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO)
                .rawMaterialConsumptions(List.of(ProductionSettlementRequest.ConsumptionLine.builder()
                        .materialBatchId("MB-1")
                        .productTypeId(lineProductTypeId)
                        .quantity(new BigDecimal("12"))
                        .unit("kg")
                        .build()))
                .laborDeferredReason("工时稍后补录")
                .build();
    }

    private SemiFinishedInventory wip() {
        return SemiFinishedInventory.builder()
                .id(7L)
                .factoryId(FACTORY_ID)
                .intermediateBatchNo("WIP-001")
                .unit("kg")
                .consumedQuantity(BigDecimal.ZERO)
                .availableQuantity(new BigDecimal("8"))
                .status(SemiFinishedInventory.Status.AVAILABLE)
                .build();
    }

    // ═══════════════ 纪律排查 A7 / A11 (2026-11-10): 由工厂配置, 不写死 ═══════════════

    private void discipline(java.util.Map<String, String> cfg) {
        ReflectionTestUtils.setField(service, "disciplinePolicy",
                com.cretas.aims.service.discipline.DisciplineFixtures.policy(cfg));
        when(productionPlanMapper.toDTO(any(ProductionPlan.class)))
                .thenAnswer(inv -> new com.cretas.aims.dto.production.ProductionPlanDTO());
    }

    private static final java.util.Map<String, String> DIRECT_COMPLETE = java.util.Map.of(
            com.cretas.aims.service.canvas.ThresholdKeys.PRODUCTION_COMPLETION_REQUIRE_SETTLEMENT, "0");

    @Test
    @DisplayName("A7 默认开: 任何工厂 (不只 F006) 直接完工都要求先结单")
    void a7_defaultRequiresSettlementForEveryFactory() {
        discipline(java.util.Map.of());
        ProductionPlan p = plan();
        p.setFactoryId("F001");
        when(productionPlanRepository.lockStatusForUpdate(PLAN_ID, "F001")).thenReturn(Optional.of(p.getStatus().name()));
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, "F001")).thenReturn(Optional.of(p));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.completeProduction("F001", PLAN_ID, new BigDecimal("90"), 1309L, null));
        assertEquals("PRODUCTION_SETTLEMENT_REQUIRED", ex.getErrorCode());
        assertEquals(ProductionPlanStatus.IN_PROGRESS, p.getStatus());
        verify(productionPlanRepository, never()).save(any());
    }

    @Test
    @DisplayName("A7 非默认: 工厂关掉开关后可直接完工 —— F006 也不再被写死拦住")
    void a7_switchOffAllowsDirectCompletionEvenForF006() {
        discipline(DIRECT_COMPLETE);
        ProductionPlan p = plan();
        when(productionPlanRepository.lockStatusForUpdate(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(p.getStatus().name()));
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(p));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of());

        service.completeProduction(FACTORY_ID, PLAN_ID, new BigDecimal("90"), 1309L, null);

        assertEquals(ProductionPlanStatus.COMPLETED, p.getStatus());
        org.junit.jupiter.api.Assertions.assertNull(p.getOverPlanReason(), "没超产不该记超产原因");
    }

    @Test
    @DisplayName("A7 直接完工超产: 不填原因 → 409 且计划不动; 填了原因 → 完成并记下原因")
    void a7_directCompletionOverPlanNeedsReason() {
        discipline(DIRECT_COMPLETE);
        ProductionPlan p = plan(); // 计划 100
        when(productionPlanRepository.lockStatusForUpdate(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(p.getStatus().name()));
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(p));
        when(productionPlanRepository.save(any(ProductionPlan.class))).thenAnswer(inv -> inv.getArgument(0));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId(FACTORY_ID, PLAN_ID)).thenReturn(List.of());

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.completeProduction(FACTORY_ID, PLAN_ID, new BigDecimal("120"), 1309L, "  "));
        assertEquals("PRODUCTION_OVER_PLAN_REASON_REQUIRED", ex.getErrorCode());
        assertEquals(ProductionPlanStatus.IN_PROGRESS, p.getStatus());
        verify(productionPlanRepository, never()).save(any());

        service.completeProduction(FACTORY_ID, PLAN_ID, new BigDecimal("120"), 1309L, "客户追加 20 箱");
        assertEquals(ProductionPlanStatus.COMPLETED, p.getStatus());
        assertEquals("客户追加 20 箱", p.getOverPlanReason());
    }

    // ── A11 仓库多收 (报产 90kg, 称重容差 10kg) ─────────────────────────────

    private ProductionSettlement a11Setup() {
        ProductionPlan plan = plan();
        ProductionSettlement settlement = settled();
        when(productionPlanRepository.findByIdAndFactoryId(PLAN_ID, FACTORY_ID)).thenReturn(Optional.of(plan));
        when(productionSettlementRepository.findByFactoryIdAndProductionPlanIdForUpdate(
                FACTORY_ID, PLAN_ID)).thenReturn(Optional.of(settlement));
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(FACTORY_ID, "FG-P-001"))
                .thenReturn(Optional.empty());
        when(productTypeRepository.findByIdAndFactoryId("PT-1", FACTORY_ID)).thenReturn(Optional.empty());
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY_ID)).thenReturn("WH-FG-ID");
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class))).thenAnswer(inv -> {
            FinishedGoodsBatch batch = inv.getArgument(0);
            batch.setId("fg-1");
            return batch;
        });
        when(productionTransitLedgerRepository.save(any(ProductionTransitLedger.class))).thenAnswer(inv -> {
            ProductionTransitLedger ledger = inv.getArgument(0);
            ledger.setId("ledger-1");
            return ledger;
        });
        when(productionSettlementRepository.save(any(ProductionSettlement.class))).thenAnswer(inv -> inv.getArgument(0));
        return settlement;
    }

    @Test
    @DisplayName("A11 默认 BLOCK (= 原口径): 多收 30kg 即使填了原因和责任方也硬拦, 不建成品")
    void a11_defaultBlocksOverReceipt() {
        discipline(java.util.Map.of());
        a11Setup();
        BusinessException ex = assertThrows(BusinessException.class, () -> service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("r-a11-1", "120", "kg", "报工少报", "PRODUCTION"), 11L));
        assertEquals("RECEIPT_EXCEEDS_PRODUCTION_REPORTED", ex.getErrorCode());
        verify(finishedGoodsBatchRepository, never()).save(any());
        verify(productionTransitLedgerRepository, never()).save(any());
    }

    @Test
    @DisplayName("A11 一律填原因放行: 不填原因 409 / 不选责任方 409 / 都填了 → 入库并按负差异进中转挂账")
    void a11_alwaysWithReasonNeedsReasonAndResponsibility() {
        discipline(java.util.Map.of(
                com.cretas.aims.service.canvas.ThresholdKeys.PRODUCTION_RECEIPT_OVER_RECEIVE_MODE, "ALWAYS_WITH_REASON"));
        a11Setup();
        assertEquals("PRODUCTION_RECEIPT_VARIANCE_REASON_REQUIRED", assertThrows(BusinessException.class,
                () -> service.confirmWarehouseReceipt(FACTORY_ID, PLAN_ID,
                        receiptRequest("r-a11-2", "120", "kg", null, "PRODUCTION"), 11L)).getErrorCode());
        assertEquals("PRODUCTION_RECEIPT_RESPONSIBILITY_REQUIRED", assertThrows(BusinessException.class,
                () -> service.confirmWarehouseReceipt(FACTORY_ID, PLAN_ID,
                        receiptRequest("r-a11-3", "120", "kg", "报工少报", "PENDING"), 11L)).getErrorCode());
        verify(finishedGoodsBatchRepository, never()).save(any());

        ProductionWarehouseReceiptResponse response = service.confirmWarehouseReceipt(FACTORY_ID, PLAN_ID,
                receiptRequest("r-a11-4", "120", "kg", "报工少报", "PRODUCTION"), 11L);
        assertEquals("PENDING_CLEARING", response.getPostingStatus());
        assertEquals("ledger-1", response.getTransitLedgerId());
        assertEquals(0, new BigDecimal("-30").compareTo(response.getVarianceQuantity()));
        org.mockito.ArgumentCaptor<ProductionTransitLedger> ledger =
                org.mockito.ArgumentCaptor.forClass(ProductionTransitLedger.class);
        verify(productionTransitLedgerRepository).save(ledger.capture());
        assertEquals("PRODUCTION", ledger.getValue().getResponsibilitySide());
        assertEquals("报工少报", ledger.getValue().getVarianceReason());
    }

    @Test
    @DisplayName("A11 比例内填原因放行 (50%): 多收 30kg (33%) 填原因可收; 阴性对照: 多收 50kg (56%) 仍拦")
    void a11_withinRate() {
        discipline(java.util.Map.of(
                com.cretas.aims.service.canvas.ThresholdKeys.PRODUCTION_RECEIPT_OVER_RECEIVE_MODE, "WITHIN_RATE",
                com.cretas.aims.service.canvas.ThresholdKeys.PRODUCTION_RECEIPT_OVER_RECEIVE_RATE, "0.5"));
        a11Setup();
        BusinessException ex = assertThrows(BusinessException.class, () -> service.confirmWarehouseReceipt(
                FACTORY_ID, PLAN_ID, receiptRequest("r-a11-5", "140", "kg", "报工少报", "PRODUCTION"), 11L));
        assertEquals("RECEIPT_EXCEEDS_PRODUCTION_REPORTED", ex.getErrorCode());
        assertTrue(ex.getMessage().contains("50%"), ex.getMessage());
        verify(finishedGoodsBatchRepository, never()).save(any());

        ProductionWarehouseReceiptResponse ok = service.confirmWarehouseReceipt(FACTORY_ID, PLAN_ID,
                receiptRequest("r-a11-6", "120", "kg", "报工少报", "WAREHOUSE"), 11L);
        assertEquals("PENDING_CLEARING", ok.getPostingStatus());
    }
}
