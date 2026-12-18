package com.cretas.aims.service.orchestration;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.event.BatchCompletedEvent;
import com.cretas.aims.event.FinishedGoodsCreatedEvent;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.QualityInspectionService;
import com.cretas.aims.service.factory.WarehouseResolver;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("SupplyChainOrchestrator production settlement FG guard")
class SupplyChainOrchestratorSettlementGuardTest {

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
    @Mock private WarehouseResolver warehouseResolver;
    @Mock private org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Mock private com.cretas.aims.service.production.CompletionInspectionGuard completionInspectionGuard;

    @InjectMocks
    private SupplyChainOrchestrator orchestrator;

    @BeforeEach
    void injectFieldDependencies() {
        ReflectionTestUtils.setField(orchestrator, "warehouseResolver", warehouseResolver);
        ReflectionTestUtils.setField(orchestrator, "completionInspectionGuard", completionInspectionGuard);
    }

    @Test
    void blockInspectionPreventsAutomaticPlanCompletion() {
        ProductionBatch batch = completedBatch(203L, "F001");
        var plan = planWithLastBatch(batch);
        plan.setProductTypeId(batch.getProductTypeId());
        discipline(SWITCH_OFF);
        var product = new com.cretas.aims.entity.ProductType(); product.setInspectionRequired(true);
        when(productTypeRepository.findByIdAndFactoryId(batch.getProductTypeId(), "F001")).thenReturn(Optional.of(product));
        when(productionBatchRepository.findByFactoryIdAndProductionPlanId("F001", plan.getId())).thenReturn(java.util.List.of(batch));
        var thresholds = org.mockito.Mockito.mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        when(thresholds.getString(anyString(), anyString(), anyString())).thenReturn("BLOCK");
        ReflectionTestUtils.setField(orchestrator, "completionInspectionGuard",
                new com.cretas.aims.service.production.CompletionInspectionGuard(productTypeRepository, productionBatchRepository, thresholds));
        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));
        assertThat(plan.getStatus()).isEqualTo(ProductionPlanStatus.IN_PROGRESS);
        verify(applicationEventPublisher, never()).publishEvent(any(com.cretas.aims.event.ProductionCompletedEvent.class));
    }

    @Test
    @DisplayName("A7 开关开 (默认): 批次完工不按 BOM 自动扣料、不自动建成品 —— 扣料和入库都归结单, 否则同一批料扣两次")
    void batchCompleted_settlementFactorySkipsAutomaticConsumptionAndFinishedGoods() {
        ProductionBatch batch = completedBatch(101L, "F006");
        discipline(java.util.Map.of());

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        verify(batchConsumptionService, never()).autoConsumeForBatch(any());
        verify(batchConsumptionService, never()).autoConsumeForBatch(any(), any());
        verify(finishedGoodsBatchRepository, never()).findByFactoryIdAndBatchNumber(anyString(), anyString());
        verify(finishedGoodsBatchRepository, never()).save(any(FinishedGoodsBatch.class));
    }

    @Test
    @DisplayName("A7 switch off: batch completion still creates automatic FG")
    void batchCompleted_nonSettlementFactoryStillCreatesAutomaticFinishedGoods() {
        ProductionBatch batch = completedBatch(102L, "F001");
        discipline(SWITCH_OFF);
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(anyString(), anyString()))
                .thenReturn(Optional.empty());
        stubProduct(batch);
        when(warehouseResolver.resolveWorkshopId("F001")).thenReturn("WH-WKS-F001");
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class)))
                .thenAnswer(inv -> inv.getArgument(0));

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        verify(batchConsumptionService).autoConsumeForBatch(batch, batch.getActualQuantity());
        ArgumentCaptor<FinishedGoodsBatch> cap = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        verify(finishedGoodsBatchRepository).save(cap.capture());
        assertThat(cap.getValue().getFactoryId()).isEqualTo("F001");
        assertThat(cap.getValue().getProducedQuantity()).isEqualByComparingTo("25");
    }

    // ═══ 纪律排查 A7: 批次全部完工不能绕过「完工必须先结单」 (独立审查高 #1) ═══

    private static final java.util.Map<String, String> SWITCH_OFF = java.util.Map.of(
            com.cretas.aims.service.canvas.ThresholdKeys.PRODUCTION_COMPLETION_REQUIRE_SETTLEMENT, "0");

    private void discipline(java.util.Map<String, String> cfg) {
        ReflectionTestUtils.setField(orchestrator, "disciplinePolicy",
                com.cretas.aims.service.discipline.DisciplineFixtures.policy(cfg));
    }

    private com.cretas.aims.entity.ProductionPlan planWithLastBatch(ProductionBatch batch) {
        com.cretas.aims.entity.ProductionPlan plan = new com.cretas.aims.entity.ProductionPlan();
        plan.setId("PP-A7");
        plan.setFactoryId(batch.getFactoryId());
        plan.setPlannedUnit(batch.getUnit());
        plan.setPlanNumber("PP-A7");
        plan.setStatus(com.cretas.aims.entity.enums.ProductionPlanStatus.IN_PROGRESS);
        plan.setActualQuantity(BigDecimal.ZERO);
        batch.setProductionPlanId("PP-A7");
        when(productionPlanRepository.lockStatusForUpdate("PP-A7", batch.getFactoryId()))
                .thenAnswer(inv -> Optional.of(plan.getStatus().name()));
        when(productionPlanRepository.findByIdAndFactoryId("PP-A7", batch.getFactoryId()))
                .thenReturn(Optional.of(plan));
        when(productionBatchRepository.countByProductionPlanIdAndStatusNot(
                "PP-A7", ProductionBatchStatus.COMPLETED)).thenReturn(0L);   // 这是最后一个批次
        when(productionPlanRepository.save(any(com.cretas.aims.entity.ProductionPlan.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        return plan;
    }

    @Test
    @DisplayName("A7 开关开 (默认, F001 也一样): 最后一个批次完工, 计划不自动完工、不发完工事件, 不自动建成品 —— 等结单")
    void a7_switchOn_lastBatchDoesNotCompleteThePlan() {
        ProductionBatch batch = completedBatch(201L, "F001");
        com.cretas.aims.entity.ProductionPlan plan = planWithLastBatch(batch);
        discipline(java.util.Map.of());

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        assertThat(plan.getStatus()).isEqualTo(com.cretas.aims.entity.enums.ProductionPlanStatus.IN_PROGRESS);
        assertThat(plan.getEndTime()).isNull();
        assertThat(plan.getActualQuantity()).isEqualByComparingTo("25");   // 进度照常累加
        verify(finishedGoodsBatchRepository, never()).save(any(FinishedGoodsBatch.class));
        verify(applicationEventPublisher, never()).publishEvent(any(com.cretas.aims.event.ProductionCompletedEvent.class));
    }

    @Test
    @DisplayName("A7 阴性对照 开关关: 最后一个批次完工, 计划照旧自动完工并发完工事件, 自动建成品")
    void a7_switchOff_lastBatchCompletesThePlanAsBefore() {
        ProductionBatch batch = completedBatch(202L, "F001");
        com.cretas.aims.entity.ProductionPlan plan = planWithLastBatch(batch);
        discipline(SWITCH_OFF);
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(anyString(), anyString()))
                .thenReturn(Optional.empty());
        stubProduct(batch);
        when(warehouseResolver.resolveWorkshopId("F001")).thenReturn("WH-WKS-F001");
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class))).thenAnswer(inv -> inv.getArgument(0));

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        assertThat(plan.getStatus()).isEqualTo(com.cretas.aims.entity.enums.ProductionPlanStatus.COMPLETED);
        assertThat(plan.getEndTime()).isNotNull();
        verify(finishedGoodsBatchRepository).save(any(FinishedGoodsBatch.class));
        verify(applicationEventPublisher).publishEvent(any(com.cretas.aims.event.ProductionCompletedEvent.class));
    }

    private com.cretas.aims.entity.ProductionPlan customerOrderPlanWithLastBatch(ProductionBatch batch) {
        com.cretas.aims.entity.ProductionPlan plan = planWithLastBatch(batch);
        plan.setSourceType(com.cretas.aims.entity.enums.PlanSourceType.CUSTOMER_ORDER);
        plan.setSourceOrderId("SO-A7");
        return plan;
    }

    @Test
    @DisplayName("A7 开关开: 客户订单计划的批次完工没有建成品, 不发「成品已生成」事件 (触发链 / 出库不会被假事件驱动)")
    void a7_switchOn_customerOrderBatchDoesNotAnnounceFinishedGoods() {
        ProductionBatch batch = completedBatch(301L, "F001");
        customerOrderPlanWithLastBatch(batch);
        discipline(java.util.Map.of());

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        verify(applicationEventPublisher, never()).publishEvent(any(com.cretas.aims.event.FinishedGoodsCreatedEvent.class));
        verify(finishedGoodsBatchRepository, never()).save(any(FinishedGoodsBatch.class));
    }

    @Test
    @DisplayName("A7 阴性对照 开关关: 客户订单计划的批次完工照旧扣料、建成品并发「成品已生成」事件")
    void a7_switchOff_customerOrderBatchStillAnnouncesFinishedGoods() {
        ProductionBatch batch = completedBatch(302L, "F001");
        customerOrderPlanWithLastBatch(batch);
        discipline(SWITCH_OFF);
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(anyString(), anyString()))
                .thenReturn(Optional.empty());
        stubProduct(batch);
        when(warehouseResolver.resolveWorkshopId("F001")).thenReturn("WH-WKS-F001");
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class))).thenAnswer(inv -> inv.getArgument(0));

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        verify(batchConsumptionService).autoConsumeForBatch(batch, batch.getActualQuantity());
        ArgumentCaptor<org.springframework.context.ApplicationEvent> ev =
                ArgumentCaptor.forClass(org.springframework.context.ApplicationEvent.class);
        verify(applicationEventPublisher, org.mockito.Mockito.atLeastOnce()).publishEvent(ev.capture());
        assertThat(ev.getAllValues()).filteredOn(e -> e instanceof com.cretas.aims.event.FinishedGoodsCreatedEvent)
                .singleElement()
                .satisfies(e -> assertThat(((com.cretas.aims.event.FinishedGoodsCreatedEvent) e).getSourceOrderId())
                        .isEqualTo("SO-A7"));
    }

    @Test
    void lateBatchCompletionLeavesCancelledCustomerOrderPlanUntouched() {
        ProductionBatch batch = completedBatch(303L, "F001");
        var plan = customerOrderPlanWithLastBatch(batch);
        plan.setStatus(ProductionPlanStatus.CANCELLED);
        plan.setActualQuantity(new BigDecimal("7"));
        discipline(SWITCH_OFF);
        when(finishedGoodsBatchRepository.findByFactoryIdAndBatchNumber(anyString(), anyString()))
                .thenReturn(Optional.empty());
        stubProduct(batch);
        when(warehouseResolver.resolveWorkshopId(batch.getFactoryId())).thenReturn("WH-WKS-F001");
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class))).thenAnswer(inv -> inv.getArgument(0));

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        assertAll(
                () -> verify(productionPlanRepository).lockStatusForUpdate(plan.getId(), batch.getFactoryId()),
                () -> assertThat(plan.getStatus()).isEqualTo(ProductionPlanStatus.CANCELLED),
                () -> assertThat(plan.getActualQuantity()).isEqualByComparingTo("7"),
                () -> verify(productionPlanRepository, never()).save(plan),
                () -> verify(applicationEventPublisher, never()).publishEvent(any(FinishedGoodsCreatedEvent.class)));
    }

    private void stubProduct(ProductionBatch batch) {
        var product = new com.cretas.aims.entity.ProductType();
        product.setUnit(batch.getUnit());
        when(productTypeRepository.findByIdAndFactoryId(batch.getProductTypeId(), batch.getFactoryId()))
                .thenReturn(Optional.of(product));
    }

    private ProductionBatch completedBatch(long batchId, String factoryId) {
        ProductionBatch batch = new ProductionBatch();
        batch.setId(batchId);
        batch.setFactoryId(factoryId);
        batch.setProductTypeId("PT-SETTLEMENT-GUARD");
        batch.setProductName("Settlement Guard Product");
        batch.setGoodQuantity(new BigDecimal("25"));
        batch.setActualQuantity(new BigDecimal("25"));
        batch.setUnit("kg");
        batch.setStatus(ProductionBatchStatus.COMPLETED);
        return batch;
    }
}
