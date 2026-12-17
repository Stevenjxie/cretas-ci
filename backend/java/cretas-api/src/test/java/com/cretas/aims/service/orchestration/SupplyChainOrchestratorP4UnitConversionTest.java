package com.cretas.aims.service.orchestration;

import com.cretas.aims.repository.product.ProductPackagingSpecRepository;
import com.cretas.aims.support.FinishedGoodsPackagingFixture;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.event.BatchCompletedEvent;
import com.cretas.aims.event.ProductionCompletedEvent;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.LinkArrayService;
import com.cretas.aims.service.QualityInspectionService;
import com.cretas.aims.service.asyncops.AsyncTaskFailureLedger;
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
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * P4 kg↔盒单位标准化 — SupplyChainOrchestrator.createFinishedGoodsFromBatch 单元测试
 *
 * <p>覆盖 4 个核心分支:
 * <ol>
 *   <li>kg 产出 + 产品 unit=盒 + gramsPerUnit 已配置 → 换算为盒入库</li>
 *   <li>盒 产出 + 产品 unit=盒 → 防双重换算, 原值入库</li>
 *   <li>kg 产出 + gramsPerUnit=null → 按原值入库并登记单位问题</li>
 *   <li>kg 产出 + 产品 unit≠盒 (如 kg 产品) → 不换算, 原值入库</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("P4 SupplyChainOrchestrator kg→盒换算")
class SupplyChainOrchestratorP4UnitConversionTest {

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
    @Mock private FactorySettingsRepository factorySettingsRepository;
    @Mock private AsyncTaskFailureLedger asyncTaskFailureLedger;
    @Mock private PlatformTransactionManager transactionManager;
    @Mock private com.cretas.aims.service.production.SecondaryPlanFeedService secondaryPlanFeedService;
    @Mock private com.cretas.aims.service.production.CompletionInspectionGuard completionInspectionGuard;

    @InjectMocks
    private SupplyChainOrchestrator orchestrator;

    @BeforeEach
    void injectFieldDependencies() {
        // warehouseResolver is @Autowired field injection (not in constructor),
        // @InjectMocks won't inject it — use ReflectionTestUtils
        ReflectionTestUtils.setField(orchestrator, "warehouseResolver", warehouseResolver);
        ReflectionTestUtils.setField(orchestrator, "asyncTaskFailureLedger", asyncTaskFailureLedger);
        ReflectionTestUtils.setField(orchestrator, "secondaryPlanFeedService", secondaryPlanFeedService);
        ReflectionTestUtils.setField(orchestrator, "completionInspectionGuard", completionInspectionGuard);
        // 纪律排查 A7: 这里测的是「不要求先结单」的工厂批次完工时自动建成品 / 结束计划, 显式配成开关关
            ReflectionTestUtils.setField(orchestrator, "disciplinePolicy", com.cretas.aims.service.discipline.DisciplineFixtures.policy(java.util.Map.of(
                com.cretas.aims.service.canvas.ThresholdKeys.PRODUCTION_COMPLETION_REQUIRE_SETTLEMENT, "0")));
    }

    // ---------- helpers ----------

    private ProductionBatch makeBatch(long batchId, String productTypeId, BigDecimal goodQty, String unit) {
        ProductionBatch b = new ProductionBatch();
        b.setId(batchId);
        b.setBatchNumber("QA-PB-" + batchId);
        b.setFactoryId("F006");
        b.setProductTypeId(productTypeId);
        b.setProductName("测试产品");
        b.setGoodQuantity(goodQty);
        b.setActualQuantity(goodQty);
        b.setUnit(unit);
        b.setStatus(ProductionBatchStatus.COMPLETED);
        return b;
    }

    private ProductType makeProductType(String unit, BigDecimal gramsPerUnit) {
        ProductType pt = new ProductType();
        pt.setUnit(unit);
        pt.setGramsPerUnit(gramsPerUnit);
        return pt;
    }

    private void stubCommon(ProductionBatch batch, ProductType productType) {
        // FG 幂等检查: 不存在同编号 → 允许创建
        when(factorySettingsRepository.findSkipProcessReportingDefaultByFactoryId(batch.getFactoryId()))
                .thenReturn(false);
        when(finishedGoodsBatchRepository
                .findByFactoryIdAndBatchNumber(anyString(), anyString()))
                .thenReturn(Optional.empty());
        // ProductType 查询
        if (productType != null) {
            when(productTypeRepository.findByIdAndFactoryId(batch.getProductTypeId(), batch.getFactoryId()))
                    .thenReturn(Optional.of(productType));
        } else {
            when(productTypeRepository.findByIdAndFactoryId(batch.getProductTypeId(), batch.getFactoryId()))
                    .thenReturn(Optional.empty());
        }
        // FG save 返回入参
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        // 批次质检: 无 supervisorId → 跳过 (不需要 qualityInspection mock)
        // warehouseResolver
        when(warehouseResolver.resolveWorkshopId(anyString())).thenReturn("WH-WKS-F006");
        // batchConsumptionService: fail-soft
        when(productionBatchRepository.countByProductionPlanIdAndStatusNot(any(), any()))
                .thenReturn(0L);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void batchCompletedFreezesSnapshotAfterUnitConversion(boolean configured) {
        ProductionBatch batch = makeBatch(10L, "PT-001", new BigDecimal("540"), "kg");
        stubCommon(batch, makeProductType("盒", new BigDecimal("120")));
        var spec = FinishedGoodsPackagingFixture.carton("F006", "PT-001", "盒");
        spec.setId("case-spec");
        var specs = org.mockito.Mockito.mock(ProductPackagingSpecRepository.class);
        when(specs.findByFactoryIdAndProductTypeIdAndActiveTrueOrderBySortOrderAscCreatedAtAsc("F006", "PT-001"))
                .thenReturn(configured ? java.util.List.of(spec) : java.util.List.of());
        ReflectionTestUtils.setField(orchestrator, "productPackagingSpecRepository", specs);
        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        ArgumentCaptor<FinishedGoodsBatch> cap = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        org.mockito.Mockito.verify(finishedGoodsBatchRepository).save(cap.capture());
        assertThat(cap.getValue().getUnit()).isEqualTo("盒");
        if (configured) {
            FinishedGoodsPackagingFixture.assertSnapshot(cap.getValue(), spec);
        } else {
            FinishedGoodsPackagingFixture.assertNoSnapshot(cap.getValue());
        }
    }

    // ---------- tests ----------

    @Test
    @DisplayName("Case1: 540kg + 产品unit=盒 + gramsPerUnit=120 → 4500.00盒入库")
    void case1_kgToBox_withGramsPerUnit() {
        ProductionBatch batch = makeBatch(1L, "PT-001",
                new BigDecimal("540"), "kg");
        ProductType pt = makeProductType("盒", new BigDecimal("120"));
        stubCommon(batch, pt);

        BatchCompletedEvent event = new BatchCompletedEvent(this, batch);
        orchestrator.onBatchCompleted(event);

        ArgumentCaptor<FinishedGoodsBatch> cap = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        org.mockito.Mockito.verify(finishedGoodsBatchRepository).save(cap.capture());
        FinishedGoodsBatch fg = cap.getValue();

        assertThat(fg.getUnit()).isEqualTo("盒");
        assertThat(fg.getProducedQuantity()).isEqualByComparingTo(new BigDecimal("4500.00"));
        assertThat(fg.getRemark()).contains("[P4]原kg=540");
        ArgumentCaptor<BigDecimal> productionQuantity = ArgumentCaptor.forClass(BigDecimal.class);
        org.mockito.Mockito.verify(batchConsumptionService).autoConsumeForBatch(
                org.mockito.ArgumentMatchers.eq(batch), productionQuantity.capture());
        assertThat(productionQuantity.getValue()).isEqualByComparingTo("4500");
        verify(batchConsumptionService, never()).raiseUnitConfigurationAlert(any(), any(), any(), any());
    }

    @Test
    @DisplayName("Case2: 4500盒产出 + 产品unit=盒 → 防双重换算, 4500盒直接入库")
    void case2_alreadyBox_noDoubleConversion() {
        ProductionBatch batch = makeBatch(2L, "PT-001",
                new BigDecimal("4500"), "盒");
        ProductType pt = makeProductType("盒", new BigDecimal("120"));
        stubCommon(batch, pt);

        BatchCompletedEvent event = new BatchCompletedEvent(this, batch);
        orchestrator.onBatchCompleted(event);

        ArgumentCaptor<FinishedGoodsBatch> cap = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        org.mockito.Mockito.verify(finishedGoodsBatchRepository).save(cap.capture());
        FinishedGoodsBatch fg = cap.getValue();

        assertThat(fg.getUnit()).isEqualTo("盒");
        assertThat(fg.getProducedQuantity()).isEqualByComparingTo(new BigDecimal("4500"));
        // 无换算 remark
        assertThat(fg.getRemark()).isNull();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.NullAndEmptySource
    @ValueSource(strings = {"0", "-120"})
    void kgToBoxWithoutPositiveGramsEntersInventoryInReportedUnit(String grams) {
        ProductionBatch batch = makeBatch(3L, "PT-001",
                new BigDecimal("540"), "kg");
        ProductType pt = makeProductType("盒", grams == null || grams.isEmpty() ? null : new BigDecimal(grams));
        stubCommon(batch, pt);

        BatchCompletedEvent event = new BatchCompletedEvent(this, batch);
        orchestrator.onBatchCompleted(event);

        ArgumentCaptor<FinishedGoodsBatch> receipt = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        verify(finishedGoodsBatchRepository).save(receipt.capture());
        assertThat(receipt.getValue().getUnit()).isEqualTo("kg");
        assertThat(receipt.getValue().getProducedQuantity()).isEqualByComparingTo("540");
        org.mockito.Mockito.verify(batchConsumptionService, org.mockito.Mockito.never())
                .autoConsumeForBatch(any(), any());
        org.mockito.Mockito.verify(batchConsumptionService, org.mockito.Mockito.never()).autoConsumeForBatch(any());
        ArgumentCaptor<String> alert = ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(batchConsumptionService).raiseAutoConsumeAlert(
                org.mockito.ArgumentMatchers.eq(batch), org.mockito.ArgumentMatchers.eq("CRITICAL"), alert.capture());
        assertThat(alert.getValue()).contains("未配置").doesNotContain("PT-001");
        verify(batchConsumptionService).raiseUnitConfigurationAlert(
                eq("F006"), eq(3L), eq("测试产品"), alert.capture());
        assertThat(alert.getValue()).contains("QA-PB-3", "540 kg", "已按报工原值", "克重未配置")
                .doesNotContain("PT-001");
        ArgumentCaptor<Throwable> failure = ArgumentCaptor.forClass(Throwable.class);
        org.mockito.Mockito.verify(asyncTaskFailureLedger).record(
                org.mockito.ArgumentMatchers.eq(SupplyChainOrchestrator.class.getName() + ".receiveFinishedGoods"),
                org.mockito.ArgumentMatchers.eq("F006"), org.mockito.ArgumentMatchers.eq("3"),
                failure.capture(), anyString());
        assertThat(failure.getValue()).hasMessageContaining("未配置").hasMessageNotContaining("PT-001");
    }

    @Test
    void missingGramsSkipsOnlyPlanOutputAndStillCompletesSecondaryPlan() {
        ProductionBatch batch = makeBatch(5L, "PT-001", new BigDecimal("540"), "kg");
        batch.setSupervisorId(7L);
        stubCommon(batch, makeProductType("盒", null));
        ProductionPlan plan = stubPlan(batch, "盒");
        plan.setPlanSourceType("SECONDARY");
        plan.setSecondarySourceWipId(15L);

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        assertThat(plan.getActualQuantity()).isEqualByComparingTo("22");
        assertThat(plan.getStatus()).isEqualTo(ProductionPlanStatus.COMPLETED);
        assertThat(plan.getEndTime()).isNotNull();
        verify(productionPlanRepository).save(plan);
        verify(secondaryPlanFeedService).closeHold("F006", plan, 7L);
        verify(applicationEventPublisher).publishEvent(any(ProductionCompletedEvent.class));
        verify(asyncTaskFailureLedger).record(
                eq(SupplyChainOrchestrator.class.getName() + ".accumulatePlanOutput"),
                eq("F006"), eq("5"), any(com.cretas.aims.exception.BusinessException.class), anyString());
        verify(batchConsumptionService).raiseUnitConfigurationAlert(eq("F006"), eq(5L), eq("测试产品"),
                argThat(description -> description != null && description.contains("QA-PP-1")
                        && description.contains("克重未配置")));
    }

    @Test
    void finishedGoodsWriteFailureDoesNotBlockSameUnitPlanProgress() {
        ProductionBatch batch = makeBatch(6L, "PT-001", new BigDecimal("540"), "kg");
        stubCommon(batch, makeProductType("盒", null));
        ProductionPlan plan = stubPlan(batch, "kg");
        when(finishedGoodsBatchRepository.save(any(FinishedGoodsBatch.class)))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("receipt failed"));

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        assertThat(plan.getActualQuantity()).isEqualByComparingTo("562");
        assertThat(plan.getStatus()).isEqualTo(ProductionPlanStatus.COMPLETED);
        verify(applicationEventPublisher).publishEvent(any(ProductionCompletedEvent.class));
        verify(batchConsumptionService, never()).raiseUnitConfigurationAlert(any(), any(), any(), any());
    }

    @Test
    void remainingBatchKeepsPlanOpenWhenConversionIsUnavailable() {
        ProductionBatch batch = makeBatch(7L, "PT-001", new BigDecimal("540"), "kg");
        stubCommon(batch, makeProductType("盒", null));
        ProductionPlan plan = stubPlan(batch, "盒");
        when(productionBatchRepository.countByProductionPlanIdAndStatusNot(
                plan.getId(), ProductionBatchStatus.COMPLETED)).thenReturn(1L);

        orchestrator.onBatchCompleted(new BatchCompletedEvent(this, batch));

        assertThat(plan.getActualQuantity()).isEqualByComparingTo("22");
        assertThat(plan.getStatus()).isEqualTo(ProductionPlanStatus.IN_PROGRESS);
        assertThat(plan.getEndTime()).isNull();
        verify(applicationEventPublisher, never()).publishEvent(any(ProductionCompletedEvent.class));
    }

    private ProductionPlan stubPlan(ProductionBatch batch, String unit) {
        ProductionPlan plan = new ProductionPlan();
        plan.setId("PLAN-INTERNAL");
        plan.setFactoryId("F006");
        plan.setPlanNumber("QA-PP-1");
        plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
        plan.setActualQuantity(new BigDecimal("22"));
        plan.setPlannedUnit(unit);
        batch.setProductionPlanId(plan.getId());
        when(productionPlanRepository.lockStatusForUpdate(plan.getId(), "F006"))
                .thenReturn(Optional.of(ProductionPlanStatus.IN_PROGRESS.name()));
        when(productionPlanRepository.findByIdAndFactoryId(plan.getId(), "F006"))
                .thenReturn(Optional.of(plan));
        return plan;
    }

    @Test
    @DisplayName("Case4: 540kg + 产品unit=kg (非盒产品) → 不换算, 保持 kg 入库")
    void case4_kgProductUnit_noConversion() {
        ProductionBatch batch = makeBatch(4L, "PT-001",
                new BigDecimal("540"), "kg");
        ProductType pt = makeProductType("kg", new BigDecimal("120"));  // 产品本身 unit=kg
        stubCommon(batch, pt);

        BatchCompletedEvent event = new BatchCompletedEvent(this, batch);
        orchestrator.onBatchCompleted(event);

        ArgumentCaptor<FinishedGoodsBatch> cap = ArgumentCaptor.forClass(FinishedGoodsBatch.class);
        org.mockito.Mockito.verify(finishedGoodsBatchRepository).save(cap.capture());
        FinishedGoodsBatch fg = cap.getValue();

        // 产品不是盒, 不换算
        assertThat(fg.getUnit()).isEqualTo("kg");
        assertThat(fg.getProducedQuantity()).isEqualByComparingTo(new BigDecimal("540"));
        assertThat(fg.getRemark()).isNull();
    }
}
