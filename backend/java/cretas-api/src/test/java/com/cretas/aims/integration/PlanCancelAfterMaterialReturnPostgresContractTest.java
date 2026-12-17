package com.cretas.aims.integration;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.ProductionInterimSettlement;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.dto.production.ProductionPlanDTO;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.ProductionInterimSettlementRepository;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.impl.ProcessingServiceImpl;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.production.SecondaryPlanFeedService;
import com.cretas.aims.service.production.PendingProductionCost;
import com.cretas.aims.service.production.SettlementSemiStockingService;
import com.cretas.aims.service.finance.ShipmentSkuMarginService;
import com.cretas.aims.service.inventory.FinishedGoodsReservationLock;
import com.cretas.aims.service.reports.OperatingReportGrossMarginQuery;
import com.cretas.aims.service.yield.InterimSettleReversalService;
import com.cretas.aims.service.yield.OrderCostBreakdownService;
import com.cretas.aims.service.yield.impl.InterimSettleReversalServiceImpl;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.wip.WipLedgerEntries;
import com.cretas.aims.service.wip.impl.WipInventoryServiceImpl;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import jakarta.persistence.EntityManager;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import com.cretas.aims.service.finance.PendingSemiCostService;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 真 PostgreSQL + 真 Hibernate: 报工全部撤回后, 计划能不能取消 (2026-11-10 F006 计划 f86d2c6d)。
 *
 * <p>现场: 报工撤回把真实消耗软删了, 随后关领料单写了两条退料流水 (source_type=MATERIAL_RETURN, 数量为负,
 * production_plan_id 指向本计划)。取消仍 409 PLAN_HAS_PRODUCTION_DATA, 提示却说「撤回完成后即可取消」。
 *
 * <p>为什么要真库: 「撤回后还剩什么」取决于 {@code @Where(deleted_at IS NULL)} 软删过滤和按计划查流水的
 * 真实查询, Mockito 直接给列表就绕过了这两层。
 *
 * <p>开关同 {@link SecondaryHoldPostgresContractTest}, 跑在 java-gate-pr 的 PostgreSQL 车道。
 */
@SpringBootTest(classes = PlanCancelAfterMaterialReturnPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=4"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class PlanCancelAfterMaterialReturnPostgresContractTest {

    private static final String F = "PCMR-PG";
    /** 与 FactoryMaterialRequisitionServiceImpl 写入的退料流水来源同值 (字面量: 流水落库的就是这个串)。 */
    private static final String MATERIAL_RETURN = "MATERIAL_RETURN";

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class, ProductionPlanServiceImpl.class, WipInventoryServiceImpl.class,
            com.cretas.aims.service.impl.ReportServiceImpl.class,
            PendingProductionCost.class, ShipmentSkuMarginService.class, OperatingReportGrossMarginQuery.class,
            PendingSemiCostService.class, com.cretas.aims.service.yield.impl.InterimSettleServiceImpl.class,
            OrderCostBreakdownService.class, FinishedGoodsReservationLock.class, InterimSettleReversalServiceImpl.class,
            SecondaryPlanFeedService.class, SettlementSemiStockingService.class,
            com.cretas.aims.service.scheduling.impl.SchedulingPlanCrudServiceImpl.class,
            com.cretas.aims.service.scheduling.SchedulingResourceWriteLock.class,
            // 取消之后收掉名下排程的级联 (#1579), 经切面挂在取消入口上 —— 与生产同一条接线
            com.cretas.aims.service.scheduling.CancelledPlanScheduleCascade.class,
            com.cretas.aims.service.scheduling.CancelledPlanScheduleCascadeAspect.class,
            // 开工: 与取消级联同一加锁顺序 (日计划 → 排程行)
            com.cretas.aims.service.scheduling.impl.LineScheduleServiceImpl.class})
    @org.springframework.context.annotation.EnableAspectJAutoProxy
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @MockBean ProductionPlanMapper planMapper;
    @MockBean SchedulingService schedulingService;
    @MockBean ExcelUtil excelUtil;
    @MockBean InventoryLowStockEventPublisher lowStockEvents;
    @MockBean ProductFamilyResolver familyResolver;
    @MockBean UnitContractService unitContractService;
    @MockBean IntermediateOwnershipGuard ownershipGuard;
    @MockBean com.cretas.aims.service.workprocess.WorkProcessTaskService workProcessTaskService;
    @MockBean com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope processSecretLlmCostScope;
    @MockBean com.cretas.aims.service.finance.ProductionCostConsistency productionCostConsistency;
    @MockBean com.cretas.aims.service.finance.ReturnedCostSynchronizationService returnedCostSynchronizationService;
    @MockBean com.cretas.aims.service.finance.IncomeStatementService incomeStatementService;
    @MockBean com.cretas.aims.service.finance.SalesReturnCostService salesReturnCostService;
    @MockBean com.cretas.aims.service.finance.ShipmentNetRevenueService shipmentNetRevenueService;
    @MockBean com.cretas.aims.service.yield.YieldReportService yieldReportService;
    @MockBean com.cretas.aims.service.inventory.FinishedGoodsFeedService finishedGoodsFeedService;
    // 排程落库 (SchedulingPlanCrudServiceImpl) 的通知 / 懒加载依赖, 与 CancelledDayPlanReopenPostgresContractTest 同
    @MockBean com.cretas.aims.service.NotificationService notificationService;
    @MockBean com.cretas.aims.service.PushNotificationService pushNotificationService;
    @MockBean com.cretas.aims.service.scheduling.core.WorkerAssignmentService workerAssignmentService;
    @MockBean com.cretas.aims.service.scheduling.core.SchedulingAIService schedulingAIService;

    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ProductionPlanService planService;
    @Autowired ProductionPlanRepository plans;
    @Autowired ProductionBatchRepository batches;
    @Autowired ProductionReportRepository reports;
    @Autowired MaterialBatchRepository materialBatches;
    @Autowired MaterialConsumptionRepository consumptions;
    @Autowired ProcessSheetRowRepository processRows;
    @Autowired ProductionInterimSettlementRepository interimSettlements;
    @Autowired SemiFinishedInventoryRepository semiFinished;
    @Autowired SemiFinishedInventoryTransactionRepository semiLedger;
    @Autowired OrderCostBreakdownService orderCostBreakdown;
    @MockBean com.cretas.aims.service.report.DashboardStatisticsService dashboard;
    @MockBean com.cretas.aims.service.report.ReportExportService exports;
    @MockBean com.cretas.aims.service.report.ProductionReportService productionReports;
    @Autowired com.cretas.aims.service.ReportService profitReports;
    @Autowired ShipmentSkuMarginService shipmentMargin;
    @Autowired OperatingReportGrossMarginQuery operatingMargin;
    @Autowired PendingProductionCost pendingProductionCost;
    @Autowired PendingSemiCostService costEntry;
    @Autowired com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository costInstances;
    @Autowired com.cretas.aims.repository.workflow.ApprovalHistoryRepository costHistories;
    @Autowired com.cretas.aims.repository.workflow.OaActionIdempotencyLedgerRepository costLedgers;
    @Autowired com.cretas.aims.repository.VoucherRepository costVouchers;
    @Autowired com.cretas.aims.service.yield.impl.InterimSettleServiceImpl costSettlement;
    @MockBean com.cretas.aims.service.factory.WarehouseResolver warehouseResolver;
    @MockBean com.cretas.aims.service.processentry.ClerkProcessEntryService clerk;
    @MockBean com.cretas.aims.service.reversal.ReversalConsumptionCleanupService cleanup;
    @MockBean com.cretas.aims.service.PermissionService permissions;
    @MockBean com.cretas.aims.service.workflow.WorkflowEngineService workflows;
    @SpyBean com.cretas.aims.repository.UserRepository users;
    @Autowired InterimSettleReversalService reverseInterim;
    @SpyBean FinishedGoodsBatchRepository finishedGoods;

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        jdbc.execute("DO $$ DECLARE r record; BEGIN "
                + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = 'public'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
    }

    /** 已开工计划 + 一个报工批次 + 一笔报工消耗 (带计划 id) + 关领料单写的两条退料流水。 */
    private record Fixture(String planId, Integer reportConsumptionId) {
    }

    private Fixture startedPlanWithReportConsumptionAndReturns() {
        return startedPlanWithReportConsumptionAndReturns(null);
    }

    /** {@code planId} null = 随机 UUID (与生产同形); 给定 = 用这个 id (撞前缀用例)。 */
    private Fixture startedPlanWithReportConsumptionAndReturns(String planId) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return tx.execute(state -> {
            ProductionPlan plan = startedStockPlan(suffix, planId);
            ProductionBatch batch = startedBatch(plan);

            MaterialConsumption used = consumption(plan.getId(), batch.getId(), "1.000", "RAW_MATERIAL", "报工消耗");
            consumptions.save(consumption(plan.getId(), null, "-1.200",
                    MATERIAL_RETURN,
                    "production material return: requisition=R1, item=I1"));
            consumptions.save(consumption(plan.getId(), null, "-1.000",
                    MATERIAL_RETURN,
                    "production material return: requisition=R1, item=I2"));
            return new Fixture(plan.getId(), consumptions.save(used).getId());
        });
    }

    private ProductionPlan startedStockPlan(String suffix) {
        return startedStockPlan(suffix, null);
    }

    private ProductionPlan startedStockPlan(String suffix, String planId) {
        ProductionPlan plan = new ProductionPlan();
        // 与生产同形 (UUID)。⛔ 不要用 "PLAN-" + 8 位: 旧半成品锚点 (ClerkSemiAnchors.legacy) 只取计划 id 前 8 位 (新锚已用完整 id),
        // "PLAN-xxx" 只剩 3 位随机 (4096 种), 本类别的用例留下的「成本待补」半成品池会按同一锚点被别的计划认领,
        // 零成品 + 成本未证实的计划于是 canStop=true (INTEG-1300 pg 分片 1 的 [2] 红, 强制撞前缀可稳定复现)。
        plan.setId(planId != null ? planId : UUID.randomUUID().toString());
        plan.setFactoryId(F);
        plan.setPlanNumber("PCMR-" + suffix);
        plan.setProductTypeId("FG-1");
        plan.setPlannedQuantity(BigDecimal.ONE);
        plan.setPlannedUnit("盒");
        plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
        plan.setCreatedBy(7L);
        plan.setPlanSourceType("NORMAL");
        plan.setSourceType(PlanSourceType.SAFETY_STOCK);
        return plans.save(plan);
    }

    private ProductionBatch startedBatch(ProductionPlan plan) {
        ProductionBatch batch = new ProductionBatch();
        batch.setFactoryId(F);
        batch.setBatchNumber("PB-" + plan.getId());
        batch.setProductTypeId("FG-1");
        batch.setQuantity(BigDecimal.ONE);
        batch.setUnit("盒");
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
        batch.setProductionPlanId(plan.getId());
        return batches.save(batch);
    }

    private MaterialConsumption consumption(String planId, Long batchId, String qty, String sourceType, String notes) {
        BigDecimal quantity = new BigDecimal(qty);
        MaterialConsumption c = new MaterialConsumption();
        c.setFactoryId(F);
        c.setProductionPlanId(planId);
        c.setProductionBatchId(batchId);
        c.setBatchId("MB-1");
        c.setQuantity(quantity);
        c.setUnitPrice(new BigDecimal("10.00"));
        c.setTotalCost(quantity.multiply(new BigDecimal("10.00")));
        c.setConsumptionTime(LocalDateTime.now());
        c.setConsumedAt(LocalDateTime.now());
        c.setRecordedBy(7L);
        c.setMaterialTypeId("MT-1");
        c.setSourceType(sourceType);
        c.setNotes(notes);
        return c;
    }

    /** 报工撤回对消耗的真实动作: 软删 (deleted_at), 不是物理删除。 */
    private void reverseReportConsumption(Fixture f) {
        jdbc.update("update material_consumptions set deleted_at = now() where id = ?", f.reportConsumptionId());
    }

    private String status(Fixture f) {
        return jdbc.queryForObject("select status from production_plans where id = ?", String.class, f.planId());
    }

    private int liveReturnRows(Fixture f) {
        return jdbc.queryForObject("select count(*) from material_consumptions where production_plan_id = ? "
                + "and source_type = 'MATERIAL_RETURN' and deleted_at is null", Integer.class, f.planId());
    }

    @ParameterizedTest
    @CsvSource({
            "zh-CN, 成本是否已完整归集",
            "en-US, cost allocation",
            "it-IT, imputazione dei costi"
    })
    void zeroFinishedGoodsWithUnprovenCostsCannotBeStoppedFromEitherEntry(String language, String wording) {
        Fixture f = postedStockPlan(false, Map.of("finishedQuantity", 0, "finishedGoodsBatchNumbers", List.of()), F);
        try (var ignored = RequestLocaleContext.bind(language)) {
            assertStopBlocked(f, "BY_STOCK_INTERIM_FINISHED_GOODS_INVALID", wording);
        }
    }

    @Test
    void missingSummaryCannotBeStoppedFromEitherEntry() {
        assertStopBlocked(postedStockPlan(false, null, F),
                "BY_STOCK_INTERIM_FINISHED_GOODS_INVALID", "摘要缺失");
    }

    @Test
    void missingFinishedQuantityCannotBeTreatedAsAnExplicitZero() {
        assertStopBlocked(postedStockPlan(false, Map.of("finishedGoodsBatchNumbers", List.of()), F),
                "BY_STOCK_INTERIM_FINISHED_GOODS_INVALID", "成品数量缺失");
    }

    @Test
    void unknownCostOnUnrelatedReceiptDoesNotPermitStopping() {
        Fixture f = postedStockPlan(false, Map.of("finishedQuantity", 0), F);
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), "SFI-1");
        tx.executeWithoutResult(ignored -> {
            var stock = semiFinished.save(SemiFinishedInventory.builder().factoryId(F)
                    .productTypeId("SFI-1").intermediateBatchNo(anchor).unit("kg")
                    .status(SemiFinishedInventory.Status.AVAILABLE)
                    .producedQuantity(BigDecimal.ONE).availableQuantity(BigDecimal.ONE).build());
            var receipt = WipLedgerEntries.clerkProductionRow(F, stock, BigDecimal.ONE, null, 7L);
            receipt.setSourceRef("unrelated:" + anchor);
            semiLedger.save(receipt);
        });
        assertStopBlocked(f, "BY_STOCK_INTERIM_FINISHED_GOODS_INVALID", "成本是否已完整归集");
        assertThat(jdbc.queryForObject(
                "select count(*) from semi_finished_inventory_transactions where factory_id = ? and source_ref = ?",
                Long.class, F, "unrelated:" + anchor)).isEqualTo(1L);
    }

    @Test
    void semiCostSubmitWithoutReviewerRunsPostedShipmentCheck() {
        postedSemiFinishedOutputWithUnknownCostCanStopWithoutReplayingInventory();
    }

    @Test
    void postedSemiFinishedOutputWithUnknownCostCanStopWithoutReplayingInventory() {
        Fixture f = postedStockPlan(false, Map.of("finishedQuantity", 0), F);
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), "SFI-1");
        Long stockId = tx.execute(ignored -> {
            var stock = semiFinished.save(SemiFinishedInventory.builder().factoryId(F)
                    .productTypeId("SFI-1").intermediateBatchNo(anchor).unit("kg")
                    .status(SemiFinishedInventory.Status.AVAILABLE)
                    .producedQuantity(BigDecimal.ONE).availableQuantity(BigDecimal.ONE).build());
            semiLedger.save(WipLedgerEntries.clerkProductionRow(F, stock, BigDecimal.ONE, null, 7L));
            return stock.getId();
        });

        var plan = listedPlan(f);
        assertThat(plan.getCanStop()).withFailMessage("停产入口仍拦截: %s", plan.getStopBlockedReason()).isTrue();
        assertThat(plan.isCostPending()).isFalse();
        LocalDate day = LocalDate.now();
        int pendingBefore = shipmentMargin.generate(F, day.minusDays(1), day).getPendingProductionCostCount();
        assertThat(planService.stopProduction(F, f.planId())).isTrue();

        assertThat(status(f)).isEqualTo("COMPLETED");
        assertThat(listedPlan(f).isCostPending()).isTrue();
        assertThat(listedPlan(f).getCostPendingMessage()).isEqualTo("成本待补");
        assertThat(planService.stopProduction(F, f.planId())).isTrue();
        assertThatThrownBy(() -> reverseInterim.reverseInterimSettle(F, f.planId(), 1, 7L))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("INTERIM_REVERSE_STOP_COST_PENDING"));
        var batch = batches.findByFactoryIdAndBatchNumber(F, "PB-" + f.planId()).orElseThrow();
        var processing = mock(ProcessingServiceImpl.class, CALLS_REAL_METHODS);
        org.springframework.test.util.ReflectionTestUtils.setField(processing, "pendingProductionCost", pendingProductionCost);
        String batchId = batch.getId().toString();
        doReturn(batch).when(processing).getBatchById(F, batchId);
        for (var batchCost : List.of(processing.getBatchCostAnalysis(F, batchId),
                processing.getEnhancedBatchCostAnalysis(F, batchId))) {
            assertThat(batchCost).containsEntry("costPending", true).containsEntry("totalCost", null);
        }
        var m67 = orderCostBreakdown.computeByBatch(F, batch.getBatchNumber(), false);
        assertThat(m67.getCalculationStatus()).isEqualTo(ShippedGrossProfitDTO.COST_PENDING);
        assertThat(m67.getPendingProductionCostCount()).isEqualTo(1);
        assertThat(m67.getTotalCost()).isNull();
        var shipped = shipmentMargin.generate(F, day.minusDays(1), day);
        assertThat(shipped.getPendingProductionCostCount()).isEqualTo(pendingBefore + 1);
        assertThat(shipped.getPendingProductionCostMessage()).contains("成本待补");
        assertThat(shipped.getTotalCost()).as("待补不能计为零出货成本").isNull();
        assertThat(shipped.getGrossProfit()).isNull();
        assertThat(shipmentMargin.generate("OTHER", day.minusDays(1), day).getPendingProductionCostCount()).isZero();
        var operating = operatingMargin.fetch(F, day.minusDays(1), day);
        assertThat(operating.get("pendingProductionCostCount")).isEqualTo(pendingBefore + 1);
        assertThat(operating.get("pendingProductionCostMessage")).asString().contains("成本待补");
        assertThat(((Map<?, ?>) operating.get("summary")).get("cost")).isNull();
        assertThat(planService.updateActualCosts(F, f.planId(), null, null, new BigDecimal("15"), null)
                .isCostPending()).isTrue();
        assertThatThrownBy(() -> planService.recalculateSettledPlanCosts(F, f.planId()))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo("PLAN_COST_INCOMPLETE"));
        System.out.printf("B345 pending plan=%s, batch=costPending/null, M67=%s/%s, shipment=%s/%s, operating=%s/%s%n",
                listedPlan(f).isCostPending(), m67.getCalculationStatus(), m67.getTotalCost(),
                shipped.getPendingProductionCostCount(), shipped.getTotalCost(), operating.get("pendingProductionCostCount"),
                ((Map<?, ?>) operating.get("summary")).get("cost"));
        assertThat(finishedGoods.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(F, f.planId())).isEmpty();
        assertThat(semiFinished.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor))
                .hasValueSatisfying(stock -> {
                    assertThat(stock.getAvailableQuantity()).isEqualByComparingTo(BigDecimal.ONE);
                    assertThat(stock.getUnitCost()).isNull();
                });
        assertThat(semiLedger.findByFactoryIdAndSemiFinishedIdOrderByCreatedAtAsc(F, stockId)).singleElement()
                .satisfies(receipt -> assertThat(receipt.getUnitCostAtTxn()).isNull());
        assertPendingShipmentMargins(anchor, day, pendingBefore + 1);
    }

    private void assertPendingShipmentMargins(String anchor, LocalDate day, int stoppedPending) {
        String pendingBatchNumber = "B345-UNKNOWN-" + UUID.randomUUID();
        Fixture downstream = postedStockPlan(true,
                Map.of("finishedQuantity", 1, "finishedGoodsBatchNumbers", List.of(pendingBatchNumber)), F);
        tx.executeWithoutResult(ignored -> {
            var row = processRows.findByFactoryIdAndPlanId(F, downstream.planId()).getFirst();
            row.setRowPayload("""
                    {"productTypeId":"FG-1","finished":true,"outputQuantity":1,
                     "upstreamSources":[{"semiFinished":true,"sourceBatchNumber":"%s",
                        "feedQuantityKg":2,"semiFeedDeduction":{"quantity":0.5,"unitCost":null}}]}
                    """.formatted(anchor));
            var pb = batches.findByFactoryIdAndBatchNumber(F,"PB-" + downstream.planId()).orElseThrow();
            pb.setMaterialCost(new BigDecimal("2"));
            pb.setTotalCost(new BigDecimal("2"));
            batches.save(pb);
            row.setBatchId(pb.getId());
            processRows.save(row);
            saveMarginShipment(day, "B345-KNOWN-" + UUID.randomUUID(), downstream.planId(), "20", new BigDecimal("6"));
            saveMarginShipment(day, pendingBatchNumber, downstream.planId(), "99", null);
        });
        var shipped = shipmentMargin.generate(F, day, day);
        assertThat(shipped.getPendingProductionCostCount()).isEqualTo(stoppedPending + 1);
        assertThat(shipped.getPendingShipmentLineCount()).isEqualTo(1);
        assertThat(shipped.getTotalRevenue()).isEqualByComparingTo("119");
        assertThat(shipped.getTotalCost()).isNull();
        assertThat(shipped.getGrossProfit()).isNull();
        assertThat(shipped.getMarginRate()).isNull();
        var sku = shipped.getRows().get(0);
        assertThat(sku.getRevenue()).isEqualByComparingTo("119");
        assertThat(sku.getPendingProductionCostCount()).isEqualTo(1);
        assertThat(sku.getGrossProfit()).isNull();
        assertThat(sku.getMarginRate()).isNull();
        assertThat(sku.getSources().get(0).getCost()).isEqualByComparingTo("6");
        var summary = shipmentMargin.summarize(F, day, day);
        assertThat(summary.getStatus()).isEqualTo(ShippedGrossProfitDTO.COST_PENDING);
        assertThat(summary.getPendingProductionCostCount()).isEqualTo(1);
        assertThat(summary.getUnavailableReason()).contains("1");
        assertThat(summary.getRevenue()).isEqualByComparingTo("119");
        assertThat(summary.getGrossProfit()).isNull();
        assertThat(summary.getMarginRate()).isNull();
        String orderId = jdbc.queryForObject("SELECT id FROM sales_orders WHERE factory_id=? AND order_number=?",
                String.class, F, pendingBatchNumber);
        var detail = profitReports.getSalesOrderProductProfitDetail(F, orderId, 90).get(0);
        assertThat(detail.getPendingProductionCostCount()).isEqualTo(1);
        assertThat(detail.getCostUnitPrice()).isNull();
        assertThat(detail.getGrossProfit()).isNull();
        assertThat(detail.getGrossMarginPct()).isNull();
        assertThat(detail.getNetProfit()).isNull();
        var operating = operatingMargin.fetch(F, day, day);
        assertThat(operating.get("pendingProductionCostCount")).isEqualTo(stoppedPending + 1);
        var totals = (Map<?, ?>) operating.get("summary");
        assertThat((BigDecimal) totals.get("revenue")).isEqualByComparingTo("119");
        assertThat((BigDecimal) totals.get("costedRevenue")).isEqualByComparingTo("20");
        assertPendingMargin(totals);
        assertPendingMargin((Map<?, ?>) ((List<?>) operating.get("rank")).getFirst());
        var chat = new com.cretas.aims.service.finance.ShippedGrossProfitChatQuery(shipmentMargin, null, null, null);
        Map.of("zh-CN", "1 条发货明细成本待补", "en-US", "Production cost pending on 1",
                "it-IT", "Costo di produzione in attesa per 1").forEach((locale, expected) -> {
            try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind(locale)) {
                assertThat(chat.answer(summary)).contains(expected);
            }
        });
        tx.executeWithoutResult(status -> {
            var sales = mock(com.cretas.aims.service.inventory.impl.SalesServiceImpl.class, CALLS_REAL_METHODS);
            org.springframework.test.util.ReflectionTestUtils.setField(sales, "pendingProductionCost", pendingProductionCost);
            SalesOrder order = entityManager.find(SalesOrder.class, orderId);
            order.setEstimatedCost(new BigDecimal("3"));
            order.setEstimatedProfit(new BigDecimal("96"));
            doReturn(order).when(sales).getSalesOrderById(F, orderId);
            var breakdown = sales.getOrderCostBreakdown(F, orderId);
            assertThat(breakdown.getPendingProductionCostCount()).isEqualTo(1);
            assertThat(breakdown.getTotalAmount()).isEqualByComparingTo("99");
            assertThat(breakdown.getCurrentEstimatedCost()).isNull();
            assertThat(breakdown.getCurrentEstimatedProfit()).isNull();
            assertThat(breakdown.getProfitMarginEstimated()).isNull();
            assertThat(breakdown.getActualCost()).isNull();
            assertThat(breakdown.getActualProfit()).isNull();
            assertThat(breakdown.getProfitMarginActual()).isNull();
            assertThat(breakdown.getLines().getFirst().getActualCostPerUnit()).isNull();
            assertThat(breakdown.getDataSourceHint()).contains("成本待补");

            jdbc.execute("ALTER TABLE sales_orders ADD COLUMN IF NOT EXISTS cf_smartbi_sales_channel text");
            jdbc.execute("CREATE TEMP TABLE canvas_dynamic_field AS SELECT 'PCMR-PG' AS factory_id, "
                    + "'sales_order' AS module_code, 'smartbi_sales_channel' AS field_code, 'ACTIVE' AS status, "
                    + "'TEXT' AS field_type, 'cf_smartbi_sales_channel' AS column_name, "
                    + "jsonb_build_object('smartbiSemantic','sales_channel.v1') AS config");
            jdbc.update("UPDATE sales_orders SET cf_smartbi_sales_channel='both' WHERE factory_id=?", F);
            var both = operatingMargin.fetchForChannel(F, day, day, "both");
            assertThat(both.get("pendingProductionCostCount")).isEqualTo(1);
            assertPendingMargin((Map<?, ?>) both.get("summary"));
            jdbc.update("UPDATE sales_orders SET cf_smartbi_sales_channel='pending' WHERE id=?", orderId);
            var known = operatingMargin.fetchForChannel(F, day, day, "both");
            assertThat(known.get("pendingProductionCostCount")).isEqualTo(0);
            var knownTotals = (Map<?, ?>) known.get("summary");
            assertThat((BigDecimal) knownTotals.get("revenue")).isEqualByComparingTo("20");
            assertThat((BigDecimal) knownTotals.get("grossProfit")).isEqualByComparingTo("14");
            assertThat((BigDecimal) knownTotals.get("marginRate")).isEqualByComparingTo("0.7");
            status.setRollbackOnly();
        });
        System.out.printf("B345 mixed known+pending shipment cost=%s profit=%s; operating revenue=%s covered=%s cost=%s profit=%s%n",
                shipped.getTotalCost(), shipped.getGrossProfit(), totals.get("revenue"), totals.get("costedRevenue"),
                totals.get("cost"), totals.get("grossProfit"));
        verifyCostEntry(anchor,day,orderId);
    }

    private void costDocument(String scenario,String factory,java.time.LocalDate date) {
        if (scenario.equals("INCOME_STATEMENT") || scenario.equals("SEQUENTIAL_LEDGER")) {
            jdbc.update("""
                    INSERT INTO voucher_export_records(id,factory_id,export_type,period_start,period_end,row_count,exported_by,created_at,updated_at)
                    VALUES ('export858',?,?,?,?,1,7,now(),now())
                    """,factory,scenario,date,date);
            return;
        }
        String state = switch (scenario) {
            case "VOID","REVERSED","DRAFT" -> scenario;
            default -> "POSTED";
        };
        jdbc.update("""
                INSERT INTO vouchers(id,factory_id,voucher_number,voucher_type,voucher_date,source_business_type,
                      source_business_id,total_debit,total_credit,status,created_at,updated_at)
                VALUES ('voucher858',?,'V858',?,?,'COST_CARRYOVER','cost-858',10,10,?,now(),now())
                """,scenario.equals("OTHER") ? "OTHER858" : factory,
                scenario.equals("REVENUE") ? "SALES_RECEIPT" : "COST_CARRYOVER",date,state);
        if (scenario.equals("REVERSED")) {
            jdbc.update("""
                    INSERT INTO vouchers(id,factory_id,voucher_number,voucher_type,voucher_date,source_business_type,
                          source_business_id,total_debit,total_credit,status,original_voucher_id,created_at,updated_at)
                    VALUES ('mirror858',?,'R858','COST_CARRYOVER',?,'VOUCHER_REVERSAL','voucher858',10,10,'POSTED','voucher858',now(),now())
                    """,factory,date);
        }
    }

    private void verifyCostEntry(String anchor, LocalDate day, String orderId) {
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/flyway/V20261215_6791__pending_semi_cost_entry.sql"),
                new org.springframework.core.io.ClassPathResource("db/flyway/V20261216_6899__cost_period_policy.sql"))
                .execute(jdbc.getDataSource());
        var account = new com.cretas.aims.entity.User();
        account.setId(7L);
        account.setFactoryId(F);
        account.setIsActive(true);
        doReturn(java.util.Optional.of(account)).when(users).findByIdAndFactoryId(7L,F);
        var controller = new com.cretas.aims.controller.finance.PendingSemiCostController(costEntry);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,7L,F,"finance_manager");
        try (var scope = AuthenticatedActor.trustedAsyncScope(actor)) {
            var entry = new PendingSemiCostService.Entry(BigDecimal.TEN,"DOC-345",null,0L,"key-345","公斤");
            var contract = new com.cretas.aims.service.unit.impl.UnitContractServiceImpl(
                    mock(com.cretas.aims.repository.config.UnitOfMeasurementRepository.class),null,null,null);
            when(unitContractService.areEquivalent(anyString(),anyString(),anyString()))
                    .thenAnswer(c -> contract.areEquivalent(c.getArgument(0),c.getArgument(1),c.getArgument(2)));
            assertRejected(() -> controller.list(F),403);
            assertRejected(() -> controller.enter(F,1,entry),403);
            when(permissions.hasPermission(account,"finance:read_write")).thenReturn(true);
            var pool = controller.list(F).getData().stream().filter(p -> anchor.equals(p.batch())).findFirst().orElseThrow();
            assertThat(pool.unit()).isEqualTo("kg");
            assertThat(pool.outputs()).isOne();
            assertThat(pool.shipments()).isOne();
            long stock = pool.stockId();
            assertRejected(() -> controller.list("OTHER"),403);
            assertRejected(() -> controller.enter("OTHER",stock,entry),403);
            var other = new com.cretas.aims.entity.User();
            other.setId(8L);
            other.setFactoryId("OTHER");
            other.setIsActive(true);
            doReturn(java.util.Optional.of(other)).when(users).findByIdAndFactoryId(8L,"OTHER");
            when(permissions.hasPermission(other,"finance:read_write")).thenReturn(true);
            try (var ignored = AuthenticatedActor.trustedAsyncScope(
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,8L,"OTHER","finance_manager"))) {
                assertThat(controller.list("OTHER").getData()).isEmpty();
                assertRejected(() -> controller.enter("OTHER",stock,entry),409);
            }
            assertCostConflict(() -> controller.enter(F,stock,new PendingSemiCostService.Entry(
                    BigDecimal.ONE,"stale",null,pool.version()+1,"other","kg")), "SEMI_COST_STALE");
            assertRejected(() -> controller.enter(F,stock,new PendingSemiCostService.Entry(
                    BigDecimal.ZERO,"zero",null,pool.version(),"zero","kg")),400);
            var boxes = new PendingSemiCostService.Entry(BigDecimal.TEN,"box",null,pool.version(),"boxes","box");
            assertCostConflict(() -> controller.enter(F,stock,boxes), "SEMI_COST_UNIT");
            assertCostConflict(() -> tx.executeWithoutResult(status -> {
                jdbc.update("UPDATE semi_finished_inventory SET unit='盒' WHERE factory_id=? AND id=?",F,stock);
                setFeedUnit(anchor, "g");
                controller.enter(F,stock,boxes);
            }), "SEMI_COST_UNIT");
            tx.executeWithoutResult(status -> {
                jdbc.update("UPDATE semi_finished_inventory SET unit='盒' WHERE factory_id=? AND id=?",F,stock);
                setFeedUnit(anchor, "盒");
                assertThat(controller.enter(F,stock,boxes).getData().updatedBatches()).isOne();
                assertThat(shipmentMargin.generate(F,day,day).getGrossProfit()).isEqualByComparingTo("106");
                status.setRollbackOnly();
            });
            assertThat(pythonMargin(day).get("pending_count").toString()).isEqualTo("1");
            for (String mode : List.of("A","B","C","PENDING_CLOSE","POSTED")) {
                tx.executeWithoutResult(status -> {
                    verifySemiPolicy(mode,day,orderId,stock,entry);
                    status.setRollbackOnly();
                });
            }
            when(workflows.startWorkflowIfConfigured(anyString(),anyString(),anyString(),any(),any()))
                    .thenAnswer(call -> {
                        var instance = ApprovalWorkflowInstance.builder().id(UUID.randomUUID().toString())
                                .factoryId(call.getArgument(0)).workflowId("cost-approval").moduleCode(call.getArgument(1))
                                .businessEntityId(call.getArgument(2)).contextJson(call.getArgument(3))
                                .initiatedBy(call.getArgument(4)).initiatedAt(LocalDateTime.now()).build();
                        entityManager.persist(instance);
                        entityManager.flush();
                        return java.util.Optional.of(instance);
                    });
            for (String scenario : List.of("POSTED","VOID","REVERSED","DRAFT","OTHER","REVENUE","INCOME_STATEMENT","SEQUENTIAL_LEDGER")) {
                tx.executeWithoutResult(status -> {
                    costDocument(scenario,F,day);
                    var result = controller.enter(F,stock,entry).getData();
                    boolean frozen = List.of("POSTED","INCOME_STATEMENT","SEQUENTIAL_LEDGER").contains(scenario);
                    assertThat(result.updatedBatches()).as(scenario).isEqualTo(frozen ? 0 : 1);
                    assertThat(result.workflowId()!=null).as(scenario).isEqualTo(frozen);
                    if (frozen) {
                        assertThat(jdbc.queryForObject("SELECT unit_cost FROM semi_finished_inventory WHERE factory_id=? AND id=?",
                                BigDecimal.class,F,stock)).isNull();
                        assertThat(jdbc.queryForObject("SELECT cost_unit_price FROM sales_order_items WHERE sales_order_id=?",
                                BigDecimal.class,orderId)).isEqualByComparingTo("3");
                        assertThat(shipmentMargin.generate(F,day,day).getGrossProfit()).isNull();
                    } else assertThat(shipmentMargin.generate(F,day,day).getGrossProfit()).isEqualByComparingTo("106");
                    status.setRollbackOnly();
                });
            }
            tx.executeWithoutResult(status -> {
                jdbc.update("""
                        INSERT INTO accounting_periods(id,factory_id,year,month,status,created_at,updated_at)
                        VALUES ('closed-345',?,?,?,'CLOSED',now(),now())
                        """, F,day.getYear(),day.getMonthValue());
                var closed = controller.enter(F,stock,entry).getData();
                assertThat(closed.updatedBatches()).isZero();
                assertThat(jdbc.queryForObject("SELECT unit_cost FROM semi_finished_inventory WHERE factory_id=? AND id=?",
                        BigDecimal.class,F,stock)).isNull();
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM approval_workflow_instances WHERE factory_id=? AND id=?
                            AND business_entity_id=? AND module_code='INVENTORY_ADJUSTMENT' AND status='RUNNING'
                        """,Integer.class,F,closed.workflowId(),closed.entryId())).isOne();
                assertThat(shipmentMargin.generate(F,day,day).getGrossProfit()).isNull();
                assertThat(pythonMargin(day).get("pending_count").toString()).isEqualTo("1");
                assertThat(jdbc.queryForObject("SELECT cost_unit_price FROM sales_order_items WHERE sales_order_id=?",
                        BigDecimal.class,orderId)).isEqualByComparingTo("3");
                status.setRollbackOnly();
            });
            tx.executeWithoutResult(status -> {
                jdbc.update("""
                        UPDATE production_plans SET end_time='2020-03-01'
                        WHERE factory_id=? AND id IN (SELECT production_plan_id FROM pending_semi_outputs
                            WHERE factory_id=? AND anchor=?)
                        """,F,F,anchor);
                jdbc.update("""
                        INSERT INTO accounting_periods(id,factory_id,year,month,status,created_at,updated_at)
                        VALUES ('target-345',?,2020,3,'CLOSED',now(),now())
                        """, F);
                var frozen = controller.enter(F,stock,entry).getData();
                assertThat(frozen.updatedBatches()).isZero();
                assertThat(frozen.workflowId()).isNotBlank();
                assertThat(jdbc.queryForObject("SELECT unit_cost FROM semi_finished_inventory WHERE factory_id=? AND id=?",
                        BigDecimal.class,F,stock)).isEqualByComparingTo("10");
                status.setRollbackOnly();
            });
            tx.executeWithoutResult(status -> {
                // Close only the source. Both the shipment and its settlement remain open.
                jdbc.update("UPDATE production_plans SET end_time='2020-02-01' WHERE factory_id=? AND id=?",F,pool.planId());
                jdbc.update("""
                        INSERT INTO accounting_periods(id,factory_id,year,month,status,created_at,updated_at)
                        VALUES ('source-345',?,2020,2,'CLOSED',now(),now())
                        """, F);
                var pending = controller.enter(F,stock,entry).getData();
                assertThat(pending.workflowId()).isNotBlank();
                assertThat(pending.updatedBatches()).isZero();
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM pending_semi_outputs o JOIN finished_goods_batches f
                        ON f.factory_id=o.factory_id AND f.id=o.batch_id
                        WHERE o.factory_id=? AND o.anchor=? AND f.unit_cost IS NULL
                        """,Integer.class,F,anchor)).isOne();
                assertThat(shipmentMargin.generate(F,day,day).getGrossProfit()).isNull();
                assertThat(pythonMargin(day).get("pending_count").toString()).isEqualTo("1");
                status.setRollbackOnly();
            });
            tx.executeWithoutResult(status -> {
                verifyCoFeed(pool, day, orderId);
                status.setRollbackOnly();
            });
            var posted = controller.enter(F,stock,entry).getData();
            assertThat(posted.workflowId()).isNull();
            assertThat(posted.updatedBatches()).isOne();
            assertCostConflict(() -> controller.enter(F,stock,entry), "SEMI_COST_DUPLICATE");
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM pending_semi_cost_entries WHERE factory_id=? AND stock_id=?
                    AND old_unit_cost IS NULL AND unit_cost=10 AND document_ref='DOC-345'
                    AND entered_by=7 AND effective_version=1 AND entered_at IS NOT NULL
                    """,Integer.class,F,stock)).isOne();
            assertThat(controller.list(F).getData()).noneMatch(p -> p.stockId()==stock);
            var margin = shipmentMargin.generate(F,day,day);
            assertThat(margin.getTotalCost()).isEqualByComparingTo("13");
            assertThat(margin.getGrossProfit()).isEqualByComparingTo("106");
            assertThat(profitReports.getSalesOrderProductProfitDetail(F,orderId,90).getFirst().getGrossProfit())
                    .isEqualByComparingTo("92");
            var smart = pythonMargin(day);
            assertThat(smart.get("pending_count").toString()).isEqualTo("0");
            assertThat((BigDecimal) smart.get("cost")).isEqualByComparingTo(margin.getTotalCost());
            assertThat((BigDecimal) smart.get("revenue")).isEqualByComparingTo(margin.getTotalRevenue());
        }
    }

    private void verifySemiPolicy(String mode, LocalDate day, String orderId, long stock,
                                  PendingSemiCostService.Entry input) {
        var previous = day.minusMonths(1).withDayOfMonth(1);
        jdbc.update("UPDATE sales_delivery_records SET delivery_date=? WHERE factory_id=? AND sales_order_id=?",
                previous,F,orderId);
        boolean pending = mode.equals("PENDING_CLOSE") || mode.equals("POSTED");
        jdbc.update("""
                INSERT INTO accounting_periods(id,factory_id,year,month,status,created_at,updated_at)
                VALUES ('previous-345',?,?,?,?,now(),now())
                """,F,previous.getYear(),previous.getMonthValue(),pending ? "PENDING_CLOSE" : "CLOSED");
        if (mode.equals("POSTED")) costDocument("POSTED",F,previous);
        if (mode.equals("B")) {
            // Simulate a legacy row without weakening the migrated table's CHECK.
            jdbc.execute("CREATE TEMP TABLE cost_period_policy (LIKE cost_period_policy INCLUDING DEFAULTS) ON COMMIT DROP");
        }
        if (mode.equals("B") || mode.equals("C")) {
            jdbc.update("INSERT INTO cost_period_policy(factory_id,mode,updated_by) VALUES(?,?,7)",F,mode);
        }
        com.cretas.aims.service.finance.FinishedInboundCostPostgresContractTest.ApprovalFixture fixture;
        try {
            fixture = com.cretas.aims.service.finance.FinishedInboundCostPostgresContractTest.approvalFixture(
                    F,costInstances,costHistories,costLedgers,users,entityManager,costVouchers);
        } catch (java.io.IOException ex) {
            throw new AssertionError(ex);
        }
        var service = new PendingSemiCostService(unitContractService,jdbc,entityManager,users,permissions,
                fixture.workflow(),costSettlement,productionCostConsistency);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"vouchers",fixture.vouchers());
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.controller(),"semiCosts",service);
        if (mode.equals("C")) {
            assertCostConflict(() -> service.enter(F,stock,input),"COST_REOPEN");
            return;
        }
        var result = service.enter(F,stock,input);
        if (mode.equals("PENDING_CLOSE")) {
            assertThat(result.workflowId()).isNull();
            assertThat(result.updatedBatches()).isOne();
            return;
        }
        assertThat(result.workflowId()).isNotNull();
        assertThat(costInstances.findById(result.workflowId()).orElseThrow().getContextJson()).containsEntry("costMode","A");
        if ("A".equals(mode)) jdbc.update("insert into cost_period_policy(factory_id,mode,updated_by) values(?,'C',7)",F);
        var reviewer = new com.cretas.aims.entity.User();
        reviewer.setId(97L);
        reviewer.setUsername("reviewer");
        reviewer.setFactoryId(F);
        reviewer.setIsActive(true);
        reviewer.setRoleCode("finance_manager");
        doReturn(java.util.Optional.of(reviewer)).when(users).findByIdAndFactoryId(97L,F);
        fixture.controller().executeAction(F,result.workflowId(),"Bearer 97",
                new com.cretas.aims.controller.workflow.WorkflowInstanceController.WorkflowActionRequest(
                        "APPROVE","审核",UUID.randomUUID().toString(),"check"));
        entityManager.flush();
        assertThat(jdbc.queryForObject("SELECT unit_cost FROM semi_finished_inventory WHERE factory_id=? AND id=?",
                BigDecimal.class,F,stock)).isEqualByComparingTo("10");

        assertThat(jdbc.queryForObject("""
                SELECT v.total_debit FROM cost_period_adjustments a JOIN vouchers v ON v.factory_id=a.factory_id
                    AND v.id=a.voucher_id AND v.voucher_date=a.posting_date AND v.status='POSTED'
                WHERE a.factory_id=? AND a.entry_id=? AND a.original_month=?
                    AND date_trunc('month',v.voucher_date)=?
                """,BigDecimal.class,F,result.entryId(),previous,day.withDayOfMonth(1)))
                .isEqualByComparingTo("7"); // Only the previously unpriced shipment. The other 6 was already costed.
        var margin = shipmentMargin.generate(F,previous,previous);
        assertThat(margin.getGrossProfit()).isNull();
        assertThat(margin.getPendingProductionCostMessage()).contains(day.getYear()+"年"+day.getMonthValue()+"月");
        assertThat(profitReports.getSalesOrderProductProfitDetail(F,orderId,90).getFirst()
                .getPendingProductionCostMessage()).contains(day.getYear()+"年"+day.getMonthValue()+"月");
        assertThat(jdbc.queryForObject("SELECT cost_unit_price FROM sales_order_items WHERE sales_order_id=?",
                BigDecimal.class,orderId)).isEqualByComparingTo("3");
        assertThat(pythonMargin(day).get("pending_count").toString()).isEqualTo("1");
    }

    private void verifyCoFeed(PendingSemiCostService.Pool first, LocalDate day, String orderId) {
        String plan = jdbc.queryForObject("""
                SELECT production_plan_id FROM pending_semi_outputs WHERE factory_id=? AND anchor=?
                """, String.class, F, first.batch());
        String anchor = WipInventoryService.clerkSemiAnchor(plan, "SFI-1");
        pendingCostPool(F, anchor);
        var output = processRows.findByFactoryIdAndPlanId(F, plan).getFirst();
        var producer = new ProcessSheetRow();
        producer.setFactoryId(F);
        producer.setPlanId(plan);
        producer.setProcessCode("SEASON");
        producer.setClientRowId("season-345");
        producer.setBatchNumber("PB-season-" + plan);
        producer.setRowStatus(ProcessSheetRow.STATUS_SAVED_SFI);
        producer.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        producer.setInterimSettledAt(output.getInterimSettledAt().minusMinutes(1));
        jdbc.update("UPDATE production_interim_settlement SET session_seq=2 WHERE factory_id=? AND production_plan_id=?", F, plan);
        var earlier = interimSettlements.save(ProductionInterimSettlement.builder()
                .factoryId(F).productionPlanId(plan).sessionSeq(1).postedBy(7L)
                .postedAt(producer.getInterimSettledAt()).summary(Map.of("finishedQuantity", 0)).build());
        producer.setRowPayload("""
                {"productTypeId":"SFI-1","outputQuantity":1,"finished":false,"seasoningStep":true,
                 "upstreamSources":[{"semiFinished":true,"sourceBatchNumber":"priced","feedQuantityKg":1,
                 "semiFeedDeduction":{"quantity":1,"unitCost":2}}]}
                """);
        processRows.save(producer);
        output.setBatchNumber("PB-" + plan);
        output.setRowStatus("SAVED");
        output.setRowPayload("""
                {"productTypeId":"FG-1","finished":true,"outputQuantity":2,"upstreamSources":[
                 {"semiFinished":true,"sourceBatchNumber":"%s","feedQuantityKg":1,"semiFeedDeduction":{"quantity":1}},
                 {"semiFinished":true,"sourceBatchNumber":"%s","feedQuantityKg":1,"semiFeedDeduction":{"quantity":1}}]}
                """.formatted(first.batch(), anchor));
        entityManager.flush();
        jdbc.update("UPDATE production_plans SET status='COMPLETED' WHERE factory_id=? AND id=?", F, plan);
        jdbc.update("UPDATE finished_goods_batches SET produced_quantity=2 WHERE factory_id=? AND production_plan_id=? AND unit_cost IS NULL", F, plan);
        // A feed alone does not prove which accounting period owns the stock.
        assertThat(costEntry.list(F)).extracting(PendingSemiCostService.Pool::batch).doesNotContain(anchor);
        earlier.setSummary(Map.of("reversalDetail", Map.of("sfiIn", List.of(Map.of("anchor", anchor)))));
        entityManager.flush();
        assertThat(costEntry.list(F)).extracting(PendingSemiCostService.Pool::batch).contains(anchor);
        // Restore the live SAVED_SFI shape, with no settlement stock-in detail.
        earlier.setSummary(Map.of("finishedQuantity", 0));
        producer.setBatchNumber(anchor);
        entityManager.flush();
        var before = costEntry.list(F);
        assertThat(before).extracting(PendingSemiCostService.Pool::batch).contains(first.batch(), anchor);
        var partial = costEntry.enter(F, first.stockId(), new PendingSemiCostService.Entry(
                new BigDecimal("3"), "first", null, first.version(), "first", "kg"));
        assertThat(partial.updatedBatches()).isZero();
        assertThat(partial.pendingOutputs()).singleElement().satisfies(p -> {
            assertThat(p.missingAnchors()).containsExactly(anchor);
            assertThat(p.reason()).contains("其他半成品投料未定价");
            assertThat(p.batchId()).isEqualTo(jdbc.queryForObject("""
                    SELECT batch_id FROM pending_semi_outputs WHERE factory_id=? AND anchor=?
                    """, String.class, F, anchor));
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM effective_semi_costs WHERE factory_id=? AND id=?",
                Integer.class, F, partial.entryId())).isOne();
        var second = before.stream().filter(p -> anchor.equals(p.batch())).findFirst().orElseThrow();
        assertThat(second.planId()).isEqualTo(plan);
        assertThat(costEntry.list(F)).contains(second).doesNotContain(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM finished_goods_batches WHERE factory_id=? AND production_plan_id=? AND unit_cost IS NULL",
                Integer.class, F, plan)).isOne();
        assertThat(shipmentMargin.summarize(F,day,day).getGrossProfit()).isNull();
        assertThat(pythonMargin(day).get("pending_count").toString()).isEqualTo("1");
        var last = costEntry.enter(F, second.stockId(), new PendingSemiCostService.Entry(
                new BigDecimal("5"), "second", null, second.version(), "second", "kg"));
        assertThat(last.updatedBatches()).isOne();
        assertThat(last.pendingOutputs()).isEmpty();
        assertThat(costEntry.list(F)).doesNotContain(first, second);
        // Base 2 + 3 + 5 over two units. One shipped, plus a separate known cost of 6.
        assertThat(shipmentMargin.generate(F,day,day).getTotalCost()).isEqualByComparingTo("11");
        assertThat(shipmentMargin.summarize(F,day,day).getGrossProfit()).isEqualByComparingTo("108");
        var line = profitReports.getSalesOrderProductProfitDetail(F,orderId,90).getFirst();
        assertThat(line.getCostUnitPrice()).isEqualByComparingTo("5");
        assertThat(line.getGrossProfit()).isEqualByComparingTo("94");
        assertThat((BigDecimal) pythonMargin(day).get("cost")).isEqualByComparingTo("11");
    }

    private void setFeedUnit(String anchor, String unit) {
        assertThat(jdbc.update("""
                UPDATE process_sheet_rows SET row_payload=jsonb_set(row_payload,
                    '{upstreamSources,0,semiFeedDeduction,unit}',to_jsonb(CAST(? AS text)))
                WHERE factory_id=? AND row_payload#>>'{upstreamSources,0,sourceBatchNumber}'=?
                """,unit,F,anchor)).isOne();
    }

    private static void assertCostConflict(Runnable call, String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class, ex -> {
            assertThat(ex.getCode()).isEqualTo(409);
            assertThat(ex.getErrorCode()).isEqualTo(code);
            assertThat(ex.getActionHint()).isNotBlank().doesNotStartWith("semiCost.");
        });
    }

    private static void assertRejected(Runnable call,int code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.getCode()).isEqualTo(code));
    }

    // Execute the actual SmartBI query on this transaction, including its legacy order-line fallback.
    private Map<String,Object> pythonMargin(LocalDate day) {
        try {
            String source = java.nio.file.Files.readString(java.nio.file.Path.of("../../python/smartbi/api/sales_preset.py"));
            String quotes = String.valueOf('"').repeat(3);
            int start = source.indexOf("WITH pending_anchors AS");
            String pending = source.substring(start,source.indexOf(quotes,start));
            start = source.indexOf("WITH pending AS ({_PENDING_SHIPMENT_LINES})");
            String sql = source.substring(start,source.indexOf(quotes,start))
                    .replace("{_PENDING_SHIPMENT_LINES}",pending)
                    .replace("$1",":factory").replace("$2",":start").replace("$3",":end");
            return new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc)
                    .queryForMap(sql,Map.of("factory",F,"start",day,"end",day));
        } catch (java.io.IOException ex) {
            throw new AssertionError(ex);
        }
    }

    private static void assertPendingMargin(Map<?, ?> values) {
        assertThat(values.get("pendingProductionCostCount")).isEqualTo(1);
        assertThat((BigDecimal) values.get("revenue")).isEqualByComparingTo("119");
        assertThat(values.get("cost")).isNull();
        assertThat(values.get("grossProfit")).isNull();
        assertThat(values.get("marginRate")).isNull();
    }

    private void saveMarginShipment(LocalDate day, String number, String planId, String price, BigDecimal unitCost) {
        var stock = new FinishedGoodsBatch();
        stock.setFactoryId(F);
        stock.setBatchNumber(number);
        stock.setProductionPlanId(planId);
        stock.setProductTypeId("FG-1");
        stock.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        stock.setProducedQuantity(BigDecimal.ONE);
        stock.setUnit("盒");
        stock.setUnitCost(unitCost);
        stock.setWarehouseId("WH");
        stock = finishedGoods.save(stock);

        var order = new SalesOrder();
        order.setFactoryId(F);
        order.setOrderNumber(number);
        order.setCustomerId("B345-CUSTOMER");
        order.setCreatedBy(7L);
        order.setOrderDate(day);
        order.setTotalAmount(new BigDecimal(price));
        order.setStatus(com.cretas.aims.entity.enums.SalesOrderStatus.PARTIAL_DELIVERED);
        entityManager.persist(order);
        var orderItem = new SalesOrderItem();
        orderItem.setSalesOrderId(order.getId());
        orderItem.setProductTypeId("FG-1");
        orderItem.setQuantity(BigDecimal.ONE);
        orderItem.setUnit("盒");
        orderItem.setUnitPrice(new BigDecimal(price));
        orderItem.setCostUnitPrice(unitCost == null ? new BigDecimal("3") : unitCost);
        entityManager.persist(orderItem);
        var delivery = new SalesDeliveryRecord();
        delivery.setFactoryId(F);
        delivery.setSalesOrderId(order.getId());
        delivery.setCustomerId("B345-CUSTOMER");
        delivery.setDeliveryNumber(number);
        delivery.setDeliveryDate(day);
        delivery.setShippedBy(7L);
        delivery.setStatus(com.cretas.aims.entity.enums.SalesDeliveryStatus.SHIPPED);
        entityManager.persist(delivery);
        var line = new SalesDeliveryItem();
        line.setDeliveryRecordId(delivery.getId());
        line.setProductTypeId("FG-1");
        line.setSalesOrderItemId(unitCost == null ? null : orderItem.getId());
        line.setUnit("盒");
        line.setDeliveredQuantity(BigDecimal.ONE);
        line.setUnitPrice(new BigDecimal(price));
        entityManager.persist(line);
        var edge = new BatchLineageEdge();
        edge.setFactoryId(F);
        edge.setSourceType("FINISHED_BATCH");
        edge.setSourceId(stock.getId());
        edge.setTargetType("SHIPMENT_RECORD");
        edge.setTargetId(delivery.getId());
        edge.setEdgeType("FINISHED_TO_SHIPMENT");
        edge.setUnit("盒");
        edge.setEventTime(day.atStartOfDay());
        edge.setQuantityUsed(BigDecimal.ONE);
        edge.setMeta(Map.of("shipmentCarrier", "SALES_DELIVERY_RECORD", "deliveryItemId", line.getId(),
                "origin", "SALES_DELIVERY_SHIPMENT"));
        entityManager.persist(edge);
    }

    @Test
    void existingFinishedGoodsCanStopAndWriteTheWarehouseBridge() {
        String batch = "FG-" + UUID.randomUUID().toString().substring(0, 8);
        BigDecimal knownUnitCost = new BigDecimal("12.50");
        Fixture f = postedStockPlan(true, Map.of("finishedQuantity", 1, "finishedGoodsBatchNumbers", List.of(batch)), F);
        tx.executeWithoutResult(ignored -> {
            var output = new FinishedGoodsBatch();
            output.setFactoryId(F);
            output.setProductionPlanId(f.planId());
            output.setProductTypeId("FG-1");
            output.setBatchNumber(batch);
            output.setProducedQuantity(BigDecimal.ONE);
            output.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
            output.setUnit("盒");
            output.setUnitCost(knownUnitCost);
            output.setWarehouseId("WH");
            finishedGoods.save(output);
        });
        var view = planService.getProductionPlanById(F, f.planId());
        assertThat(view.getCanStop()).isTrue();
        assertThat(view.getNextActionCode()).isEqualTo("STOP_PLAN");
        assertThat(planService.stopProduction(F, f.planId())).isFalse();
        assertThat(planService.stopProduction(F, f.planId())).isFalse();
        assertThat(status(f)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForList("select posting_status from production_settlements where production_plan_id = ?",
                String.class, f.planId())).containsExactly("POSTED");
        assertThat(finishedGoods.findByFactoryIdAndBatchNumber(F, batch)).hasValueSatisfying(output -> {
            assertThat(output.getProducedQuantity()).isEqualByComparingTo("1");
            assertThat(output.getUnitCost()).isEqualByComparingTo(knownUnitCost);
        });
        System.out.println("B345 control plan=COMPLETED, settlement=POSTED, FG quantity=1, unitCost=" + knownUnitCost);
    }

    @Test
    void finishedBatchNumberFromAnotherFactoryCannotEnableStop() {
        String batch = "FG-FOREIGN-" + UUID.randomUUID().toString().substring(0, 8);
        Fixture f = postedStockPlan(true, Map.of("finishedQuantity", 1, "finishedGoodsBatchNumbers", List.of(batch)), F);
        tx.executeWithoutResult(ignored -> {
            var output = new FinishedGoodsBatch();
            output.setFactoryId("OTHER");
            output.setProductionPlanId(f.planId());
            output.setProductTypeId("FG-1");
            output.setBatchNumber(batch);
            output.setProducedQuantity(BigDecimal.ONE);
            output.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
            output.setUnit("盒");
            output.setWarehouseId("OTHER-WH");
            finishedGoods.save(output);
        });
        assertStopBlocked(f, "BY_STOCK_INTERIM_FINISHED_GOODS_INVALID", "成品批次不存在");
        assertThat(finishedGoods.findByFactoryIdAndBatchNumber("OTHER", batch).orElseThrow().getProducedQuantity())
                .isEqualByComparingTo("1");
    }

    @Test
    void ordinaryOrderPlanKeepsItsCloseoutGuidanceAndCannotUseStockStop() {
        Fixture f = postedStockPlan(false, Map.of("finishedQuantity", 0), F);
        tx.executeWithoutResult(ignored -> plans.findById(f.planId()).orElseThrow().setSourceType(PlanSourceType.CUSTOMER_ORDER));
        var view = planService.getProductionPlanById(F, f.planId());
        assertThat(view.getCanStop()).isFalse();
        assertThat(view.getNextActionCode()).isEqualTo("REVIEW_SETTLEMENT");
        assertThatThrownBy(() -> planService.stopProduction(F, f.planId()))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(400));
    }

    @Test
    void anUnpostedRowWithOutputCannotBeStoppedFromEitherEntry() {
        Fixture f = postedStockPlan(false, Map.of("finishedQuantity", 0), F);
        jdbc.update("update process_sheet_rows set interim_settled_at = null where plan_id = ?", f.planId());
        assertStopBlocked(f, "STOP_BLOCKED_UNSETTLED_CONSUMPTION", "小结");
    }

    @Test
    void aFinishedOutputWithoutABatchCannotBeStoppedFromEitherEntry() {
        assertStopBlocked(postedStockPlan(true, Map.of("finishedQuantity", 0), F),
                "BY_STOCK_INTERIM_FINISHED_GOODS_INVALID", "成品批次");
    }

    @Test
    void appYieldOnlyPlanCanStopWithoutWarehouseBridge() {
        ProductionPlan plan = startedStockPlan(UUID.randomUUID().toString());
        ProductionBatch batch = startedBatch(plan);
        // App 逐道产量报工只写 production_reports，不会物化 process_sheet_rows。
        reports.saveAndFlush(ProductionReport.builder().factoryId(F).batchId(batch.getId())
                .workerId(7L).reportType("YIELD").reportDate(LocalDate.now())
                .outputQuantity(BigDecimal.ONE).goodQuantity(BigDecimal.ONE).build());
        assertThat(reports.findYieldReportsByBatch(F, batch.getId())).hasSize(1);
        assertThat(processRows.findByFactoryIdAndPlanId(F, plan.getId())).isEmpty();
        assertStopsWithoutWarehouseBridge(new Fixture(plan.getId(), null));
    }

    @Test
    void directConsumptionOnlyPlanCanStopWithoutWarehouseBridge() {
        ProductionPlan plan = startedStockPlan(UUID.randomUUID().toString());
        var material = new MaterialBatch();
        material.setId(UUID.randomUUID().toString());
        material.setFactoryId(F);
        material.setBatchNumber("MB-" + material.getId());
        material.setMaterialTypeId("MT-1");
        material.setReceiptDate(LocalDate.now());
        material.setWarehouseId("WH");
        material.setReceiptQuantity(BigDecimal.TEN);
        material.setQuantityUnit("kg");
        material.setStatus(MaterialBatchStatus.AVAILABLE);
        material.setCreatedBy(7L);
        materialBatches.saveAndFlush(material);

        planService.recordMaterialConsumption(F, plan.getId(), material.getId(), BigDecimal.ONE, 7L);
        assertThat(consumptions.findByProductionPlanId(plan.getId()))
                .extracting(MaterialConsumption::getSourceType).containsExactly("PRODUCTION_ISSUE");
        assertThat(processRows.findByFactoryIdAndPlanId(F, plan.getId())).isEmpty();
        assertStopsWithoutWarehouseBridge(new Fixture(plan.getId(), null));
    }

    @Test
    void stampedSubmittedRowWithoutSessionCanStopWithoutWarehouseBridge() {
        Fixture f = postedStockPlan(false, null, null);
        assertThat(processRows.findByFactoryIdAndPlanId(F, f.planId())).singleElement().satisfies(row -> {
            assertThat(row.getSubmissionStatus()).isEqualTo(ProcessSheetRow.SUBMISSION_SUBMITTED);
            assertThat(row.getInterimSettledAt()).isNotNull();
        });
        assertStopsWithoutWarehouseBridge(f);
    }

    @Test
    void anotherFactorysMatchingPlanIdDoesNotSupplyTheSummary() {
        String number = "FG-FOREIGN-" + UUID.randomUUID();
        Fixture f = postedStockPlan(true, Map.of("finishedQuantity", 1, "finishedGoodsBatchNumbers", List.of(number)), "OTHER");
        persistFinishedGoods(f, "OTHER", number);
        assertThat(interimSettlements.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNullOrderBySessionSeqAsc(
                "OTHER", f.planId())).hasSize(1);
        assertStopsWithoutWarehouseBridge(f);
        assertThat(finishedGoods.findByFactoryIdAndBatchNumber("OTHER", number).orElseThrow().getProducedQuantity())
                .isEqualByComparingTo("1");
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 4})
    void multiSessionPlanUsesOneBatchLookupPerEntryRegardlessOfBatchCount(int batchCount) {
        List<String> numbers = IntStream.range(0, batchCount)
                .mapToObj(index -> "FG-" + UUID.randomUUID()).toList();
        Fixture f = postedStockPlan(true, Map.of("finishedQuantity", 1,
                "finishedGoodsBatchNumbers", List.copyOf(numbers.subList(0, 1))), F);
        interimSettlements.saveAndFlush(ProductionInterimSettlement.builder()
                .factoryId(F).productionPlanId(f.planId()).sessionSeq(2)
                .postedAt(LocalDateTime.of(2026, 11, 23, 10, 0)).postedBy(7L)
                .summary(Map.of("finishedQuantity", batchCount - 1,
                        "finishedGoodsBatchNumbers", List.copyOf(numbers.subList(1, batchCount)))).build());
        numbers.forEach(number -> persistFinishedGoods(f, F, number));

        assertThat(listedPlan(f).getCanStop()).isTrue();
        var requestedBatches = new LinkedHashSet<>(numbers);
        verify(finishedGoods).findByFactoryIdAndBatchNumberIn(F, requestedBatches);
        verify(finishedGoods, never()).findByFactoryIdAndBatchNumber(anyString(), anyString());
        clearInvocations(finishedGoods);

        planService.stopProduction(F, f.planId());
        assertThat(status(f)).isEqualTo("COMPLETED");
        verify(finishedGoods).findByFactoryIdAndBatchNumberIn(F, requestedBatches);
        verify(finishedGoods, never()).findByFactoryIdAndBatchNumber(anyString(), anyString());
    }

    private void persistFinishedGoods(Fixture f, String factoryId, String number) {
        var output = new FinishedGoodsBatch();
        output.setFactoryId(factoryId);
        output.setProductionPlanId(f.planId());
        output.setProductTypeId("FG-1");
        output.setBatchNumber(number);
        output.setProducedQuantity(BigDecimal.ONE);
        output.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        output.setUnit("盒");
        output.setWarehouseId("WH");
        finishedGoods.saveAndFlush(output);
    }

    private ProductionPlanDTO listedPlan(Fixture f) {
        when(planMapper.toDTO(any(ProductionPlan.class))).thenAnswer(call -> new ProductionPlanDTO());
        PageRequest request = new PageRequest();
        request.setKeyword(plans.findById(f.planId()).orElseThrow().getPlanNumber());
        var rows = planService.getProductionPlanList(F, request).getContent();
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private void assertStopsWithoutWarehouseBridge(Fixture f) {
        assertThat(interimSettlements.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNullOrderBySessionSeqAsc(
                F, f.planId())).isEmpty();
        var view = listedPlan(f);
        assertThat(view.getCanStop()).isTrue();
        assertThat(view.getNextActionCode()).isEqualTo("STOP_PLAN");
        assertThat(view.getStopBlockedReason()).isNull();
        planService.stopProduction(F, f.planId());
        assertThat(status(f)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("select count(*) from production_settlements where production_plan_id = ?",
                Long.class, f.planId())).isZero();
    }

    private Fixture postedStockPlan(boolean finished, Map<String, Object> summary, String sessionFactory) {
        return postedStockPlan(finished, summary, sessionFactory, null, WipInventoryService::clerkSemiAnchor);
    }

    /** {@code rowAnchor}: 逐道行上落的锚 (旧数据用旧锚格式)。 */
    private Fixture postedStockPlan(boolean finished, Map<String, Object> summary, String sessionFactory,
                                    String planId, java.util.function.BinaryOperator<String> rowAnchor) {
        Fixture f = startedPlanWithReportConsumptionAndReturns(planId);
        reverseReportConsumption(f);
        assertThat(semiFinished.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(
                F, WipInventoryService.clerkSemiAnchor(f.planId(), "SFI-1")))
                .as("前提: 本计划的半成品锚点上还没有别的计划留下的库存 (锚点只取计划 id 前 8 位, 撞了判据就不是在测本计划)")
                .isEmpty();
        tx.executeWithoutResult(ignored -> {
            LocalDateTime postedAt = LocalDateTime.of(2026, 11, 23, 9, 0);
            ProcessSheetRow row = new ProcessSheetRow();
            row.setFactoryId(F);
            row.setPlanId(f.planId());
            row.setProcessCode("SEASON");
            row.setClientRowId("report-1");
            row.setBatchNumber(rowAnchor.apply(f.planId(), "SFI-1"));
            row.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
            row.setRowStatus(ProcessSheetRow.STATUS_SAVED_SFI);
            row.setInterimSettledAt(postedAt);
            row.setRowPayload("""
                    {"processName":"Seasoning","productTypeId":"SFI-1","outputQuantity":1,"finished":%s}
                    """.formatted(finished));
            processRows.save(row);
            if (sessionFactory != null) {
                interimSettlements.save(ProductionInterimSettlement.builder()
                        .factoryId(sessionFactory).productionPlanId(f.planId()).sessionSeq(1)
                        .postedAt(postedAt).postedBy(7L).summary(summary).build());
            }
        });
        when(planMapper.toDTO(any(ProductionPlan.class))).thenAnswer(call -> new ProductionPlanDTO());
        return f;
    }

    /**
     * PLAN-ANCHOR-COLLISION-1202: 同厂两个计划 id 前 8 位相同。A 留下一个「成本待补」半成品池 (唯一一笔入库, 单位成本空),
     * B 的停产判据只能看 B 自己 —— 不能把 A 的池当成 B 的产出来下判据。
     * main 侧 (STEVE1130 停产成本待补) 起, 认到本计划自己的待补池 = 准停产并在小结上记下待补锚; 认不到仍拦。
     * 必然发生的读数: A 认到自己的池, 停产后小结上记的待补锚恰好是 A 的锚。
     */
    @Test
    void aPlanSharingTheFirstEightCharactersDoesNotJudgeStopByAnotherPlansPendingPool() {
        String prefix = "PA" + UUID.randomUUID().toString().substring(0, 6);
        String idA = prefix + "-aaaa-" + UUID.randomUUID().toString().substring(24);
        String idB = prefix + "-bbbb-" + UUID.randomUUID().toString().substring(24);
        assertThat(com.cretas.aims.service.wip.ClerkSemiAnchors.legacy(idA, "SFI-1"))
                .as("前提: 两个计划的旧锚 (前 8 位) 相同, 修复前会共用一个池")
                .isEqualTo(com.cretas.aims.service.wip.ClerkSemiAnchors.legacy(idB, "SFI-1"));
        Fixture a = postedStockPlan(false, Map.of("finishedQuantity", 0), F, idA, WipInventoryService::clerkSemiAnchor);
        String anchorA = WipInventoryService.clerkSemiAnchor(idA, "SFI-1");
        pendingCostPool(F, anchorA);
        Fixture b = postedStockPlan(false, Map.of("finishedQuantity", 0), F, idB, WipInventoryService::clerkSemiAnchor);
        String anchorB = WipInventoryService.clerkSemiAnchor(idB, "SFI-1");

        assertThat(anchorB).isNotEqualTo(anchorA);
        // B: 只看自己 —— 没有池, 落到「成本是否已完整归集」, 不提 A 的锚, 也不借 A 的池准停产
        assertStopBlocked(b, "BY_STOCK_INTERIM_FINISHED_GOODS_INVALID", "成本是否已完整归集");
        assertThat(listedPlan(b).getStopBlockedReason()).doesNotContain(anchorA)
                .doesNotContain(com.cretas.aims.service.wip.ClerkSemiAnchors.legacy(idA, "SFI-1"));
        // A: 自己的池被认到, 准停产, 待补锚记的是 A 的锚
        assertStopsWithPendingPool(a, anchorA);
        // A 停产后 B 仍拦 (A 的待补记账不外溢到 B)
        assertStopBlocked(b, "BY_STOCK_INTERIM_FINISHED_GOODS_INVALID", "成本是否已完整归集");
        // A 的池原样: 一笔入库, 没被 B 动过
        assertThat(semiFinished.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchorA))
                .get().extracting(SemiFinishedInventory::getAvailableQuantity)
                .satisfies(q -> assertThat(q).isEqualByComparingTo(BigDecimal.ONE));
        assertThat(semiFinished.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchorB)).isEmpty();
    }

    /** 阴性对照: 前 8 位不同的计划, 照旧认自己的池 (准停产, 待补锚记自己的锚)。 */
    @Test
    void aPlanWithADistinctPrefixStillJudgesStopByItsOwnPool() {
        String id = "PD" + UUID.randomUUID().toString().substring(0, 6) + "-" + UUID.randomUUID().toString().substring(24);
        Fixture f = postedStockPlan(false, Map.of("finishedQuantity", 0), F, id, WipInventoryService::clerkSemiAnchor);
        String anchor = WipInventoryService.clerkSemiAnchor(id, "SFI-1");
        pendingCostPool(F, anchor);
        assertStopsWithPendingPool(f, anchor);
    }

    /**
     * 存量兼容: 修复前按旧锚 (计划 id 前 8 位) 建的本计划池, 本厂前 8 位只对应本计划 ⇒ 仍按本计划的池下判据
     * (准停产, 待补锚记旧锚; 认不到旧锚则落到「成本是否已完整归集」被拦)。
     * 同前缀另有一个计划时旧锚认不出是谁的, 两个都不认 (见 ClerkSemiAnchorCollisionPostgresContractTest)。
     */
    @Test
    void aLegacyEightCharacterAnchorOwnedOnlyByThisPlanStillJudgesStop() {
        String id = "PL" + UUID.randomUUID().toString().substring(0, 6) + "-" + UUID.randomUUID().toString().substring(24);
        Fixture f = postedStockPlan(false, Map.of("finishedQuantity", 0), F, id,
                com.cretas.aims.service.wip.ClerkSemiAnchors::legacy);
        // 存量计划: 建档早于分界 (完整 id 锚第一次落库), 才可能写过旧锚 (终审 R-1)
        assertThat(jdbc.update("UPDATE production_plans SET created_at = ? WHERE id = ?",
                LocalDateTime.of(2020, 1, 1, 0, 0), id)).isEqualTo(1);
        String legacy = com.cretas.aims.service.wip.ClerkSemiAnchors.legacy(id, "SFI-1");
        assertThat(legacy).isNotEqualTo(WipInventoryService.clerkSemiAnchor(id, "SFI-1"));
        pendingCostPool(F, legacy);
        assertStopsWithPendingPool(f, legacy);
    }

    /**
     * 旧锚撞前缀 (停产入口级): 两个同前 8 位的存量计划, 行上都记着同一个旧锚, 旧锚上有一个「成本待补」池。
     * 旧锚归属不唯一 ⇒ 两边都不认这个池: 都落到「成本是否已完整归集」被拦 (409), 提示不指名旧锚, 也不指名对方的锚;
     * 池原样不动。去掉「旧锚仅在唯一归属本计划时才认」这道闸, 两边都会借这个池准停产 (变异 7 必红)。
     */
    @Test
    void aLegacyAnchorSharedByTwoSamePrefixPlansJudgesStopForNeither() {
        String prefix = "PS" + UUID.randomUUID().toString().substring(0, 6);
        String idA = prefix + "-aaaa-" + UUID.randomUUID().toString().substring(24);
        String idB = prefix + "-bbbb-" + UUID.randomUUID().toString().substring(24);
        String legacy = com.cretas.aims.service.wip.ClerkSemiAnchors.legacy(idA, "SFI-1");
        assertThat(com.cretas.aims.service.wip.ClerkSemiAnchors.legacy(idB, "SFI-1"))
                .as("前提: 两个计划的旧锚 (前 8 位) 相同").isEqualTo(legacy);
        Fixture a = postedStockPlan(false, Map.of("finishedQuantity", 0), F, idA,
                com.cretas.aims.service.wip.ClerkSemiAnchors::legacy);
        Fixture b = postedStockPlan(false, Map.of("finishedQuantity", 0), F, idB,
                com.cretas.aims.service.wip.ClerkSemiAnchors::legacy);
        // 两个都是存量计划: 建档早于分界, 都可能写过这个旧锚 (终审 R-1)
        for (String id : List.of(idA, idB)) {
            assertThat(jdbc.update("UPDATE production_plans SET created_at = ? WHERE id = ?",
                    LocalDateTime.of(2020, 1, 1, 0, 0), id)).isEqualTo(1);
        }
        assertThat(com.cretas.aims.service.wip.ClerkSemiAnchors.legacyOwnedSolelyBy(plans, F, idA))
                .as("前提: 旧锚归属不唯一").isFalse();
        pendingCostPool(F, legacy);

        for (Fixture self : List.of(a, b)) {
            Fixture other = self == a ? b : a;
            assertStopBlocked(self, "BY_STOCK_INTERIM_FINISHED_GOODS_INVALID", "成本是否已完整归集");
            assertThat(listedPlan(self).getStopBlockedReason()).doesNotContain(legacy)
                    .doesNotContain(WipInventoryService.clerkSemiAnchor(other.planId(), "SFI-1"))
                    .doesNotContain(other.planId());
        }
        // 池原样: 一笔入库, 单位成本空, 没有被任一方记成待补
        assertThat(semiFinished.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, legacy))
                .hasValueSatisfying(stock -> {
                    assertThat(stock.getAvailableQuantity()).isEqualByComparingTo(BigDecimal.ONE);
                    assertThat(stock.getUnitCost()).isNull();
                });
        assertThat(jdbc.queryForObject("select count(*) from production_interim_settlement"
                        + " where factory_id = ? and production_plan_id in (?, ?)"
                        + " and summary -> CAST(? AS text) is not null",
                Long.class, F, idA, idB, PendingProductionCost.ANCHORS_KEY)).isZero();
    }

    /** 认到本计划自己的「成本待补」池: 准停产, 停产后小结记下的待补锚恰好是这一个锚, 计划显示成本待补。 */
    private void assertStopsWithPendingPool(Fixture f, String anchor) {
        var view = listedPlan(f);
        assertThat(view.getCanStop()).withFailMessage("停产入口仍拦截: %s", view.getStopBlockedReason()).isTrue();
        assertThat(view.isCostPending()).isFalse();
        assertThat(planService.stopProduction(F, f.planId())).isTrue();
        assertThat(status(f)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForList("select jsonb_array_elements_text(summary -> CAST(? AS text))"
                        + " from production_interim_settlement"
                        + " where factory_id = ? and production_plan_id = ? and deleted_at is null",
                String.class, PendingProductionCost.ANCHORS_KEY, F, f.planId()))
                .as("停产记下的待补锚").containsExactly(anchor);
        assertThat(listedPlan(f).isCostPending()).isTrue();
    }

    /** 一个「成本待补」池: 唯一一笔逐道入库, 单位成本空。 */
    private void pendingCostPool(String factoryId, String anchor) {
        tx.executeWithoutResult(ignored -> {
            var stock = semiFinished.save(SemiFinishedInventory.builder().factoryId(factoryId)
                    .productTypeId("SFI-1").intermediateBatchNo(anchor).unit("kg")
                    .status(SemiFinishedInventory.Status.AVAILABLE)
                    .producedQuantity(BigDecimal.ONE).availableQuantity(BigDecimal.ONE).build());
            semiLedger.save(WipLedgerEntries.clerkProductionRow(factoryId, stock, BigDecimal.ONE, null, 7L));
        });
    }

    private void assertStopBlocked(Fixture f, String code, String expectedText) {
        var view = listedPlan(f);
        assertThat(view.getCanStop()).isFalse();
        assertThat(view.getStopBlockedReason()).contains(expectedText);
        assertThatThrownBy(() -> planService.stopProduction(F, f.planId()))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(409);
                    assertThat(error.getErrorCode()).isEqualTo(code);
                    assertThat(error.getActionHint()).isEqualTo(view.getStopBlockedReason());
                });
        assertThat(status(f)).isEqualTo("IN_PROGRESS");
        assertThat(jdbc.queryForObject("select count(*) from production_settlements where production_plan_id = ?",
                Long.class, f.planId())).isZero();
    }

    @Test
    void afterAllReportsReversedAndRequisitionClosedThePlanCanBeCancelled() {
        Fixture f = startedPlanWithReportConsumptionAndReturns();
        reverseReportConsumption(f);
        assertThat(liveReturnRows(f)).as("前提: 先关领料单, 两条退料流水仍在").isEqualTo(2);

        planService.cancelProductionPlan(F, f.planId(), "验收计划撤回后取消", 7L);

        assertThat(status(f)).isEqualTo("CANCELLED");
        assertThat(liveReturnRows(f)).as("取消不碰退料流水").isEqualTo(2);
    }

    @Test
    void unreversedReportConsumptionStillBlocksAndSaysWhatRemains() {
        Fixture f = startedPlanWithReportConsumptionAndReturns();

        assertThatThrownBy(() -> planService.cancelProductionPlan(F, f.planId(), "想直接取消", 7L))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getErrorCode()).isEqualTo("PLAN_HAS_PRODUCTION_DATA");
                    assertThat(ex.getMessage())
                            .as("说清还剩哪类: 只数那一笔真实消耗, 两条退料流水不计入")
                            .contains("1 笔未冲销的物料消耗");
                });
        assertThat(status(f)).isEqualTo("IN_PROGRESS");
    }

    @Test
    void returnRowsAloneAreNotProductionActivityForStopEither() {
        Fixture f = startedPlanWithReportConsumptionAndReturns();
        reverseReportConsumption(f);

        assertThatThrownBy(() -> planService.stopProduction(F, f.planId()))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).as("停产与取消同一判据: 只剩退料 = 空计划, 导向取消")
                                .isEqualTo("PLAN_HAS_NO_PRODUCTION_ACTIVITY"));
        assertThat(status(f)).isEqualTo("IN_PROGRESS");
    }

    // ---------------------------------------------------------------------------------------------
    // 取消生产计划时, 它的排程行 (2026-11-10 F006 PP-AUTO-20261110-0131 现场):
    // 计划已取消, 排程行仍是 pending 留在草稿日调度计划里, 生成排程报「被它排满」, 插单却说「已取消, 不排」。
    // ---------------------------------------------------------------------------------------------

    @Autowired com.cretas.aims.repository.SchedulingPlanRepository schedulingPlans;
    @Autowired com.cretas.aims.repository.LineScheduleRepository lineSchedules;
    @Autowired com.cretas.aims.repository.scheduling.ApsConstraintQueryRepository constraintQueries;

    private String plan(ProductionPlanStatus status) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return tx.execute(state -> {
            ProductionPlan plan = new ProductionPlan();
            plan.setId(UUID.randomUUID().toString());
            plan.setFactoryId(F);
            plan.setPlanNumber("PCSR-" + suffix);
            plan.setProductTypeId("FG-1");
            plan.setPlannedQuantity(new BigDecimal("200"));
            plan.setPlannedUnit("袋");
            plan.setStatus(status);
            plan.setCreatedBy(7L);
            plan.setPlanSourceType("NORMAL");
            plan.setSourceType(PlanSourceType.SAFETY_STOCK);
            plan.setIsLocked(false);
            return plans.save(plan).getId();
        });
    }

    private String dayPlan(String factory, java.time.LocalDate day) {
        return tx.execute(state -> {
            com.cretas.aims.entity.SchedulingPlan c = new com.cretas.aims.entity.SchedulingPlan();
            c.setFactoryId(factory);
            c.setPlanDate(day);
            c.setPlanName(day + " 调度计划");
            c.setCreatedBy(7L);
            c.setStatus(com.cretas.aims.entity.SchedulingPlan.PlanStatus.draft);
            return schedulingPlans.saveAndFlush(c).getId();
        });
    }

    private String row(String dayPlanId, String productionPlanId, com.cretas.aims.entity.LineSchedule.ScheduleStatus st) {
        return tx.execute(state -> {
            com.cretas.aims.entity.SchedulingPlan c = schedulingPlans.findById(dayPlanId).orElseThrow();
            com.cretas.aims.entity.LineSchedule ls = new com.cretas.aims.entity.LineSchedule();
            ls.setPlan(c);
            ls.setProductionLineId("LINE-1");
            ls.setProductionPlanId(productionPlanId);
            ls.setSequenceOrder(0);
            ls.setPlannedStartTime(c.getPlanDate().atStartOfDay());
            ls.setPlannedEndTime(c.getPlanDate().plusDays(24).atTime(23, 59));
            ls.setPlannedQuantity(100);
            ls.setStatus(st);
            if (st == com.cretas.aims.entity.LineSchedule.ScheduleStatus.in_progress) {
                ls.setActualStartTime(c.getPlanDate().atTime(7, 0));
            }
            return lineSchedules.saveAndFlush(ls).getId();
        });
    }

    private void assign(String rowId, long userId) {
        jdbc.update("insert into worker_assignments (id, schedule_id, user_id, status, is_temporary) "
                + "values (?, ?, ?, 'assigned', false)", UUID.randomUUID().toString(), rowId, userId);
    }

    private String rowStatus(String rowId) {
        return jdbc.queryForObject("select status from line_schedules where id = ?", String.class, rowId);
    }

    private java.util.Map<String, Object> totals(String dayPlanId) {
        return jdbc.queryForMap("select total_batches, total_workers from scheduling_plans where id = ?", dayPlanId);
    }

    @Test
    void cancellingAPlanVoidsItsNotStartedRowsAndRecountsTheDayPlan() {
        java.time.LocalDate day = java.time.LocalDate.of(2026, 11, 12);
        String cancelled = plan(ProductionPlanStatus.PENDING);
        String other = plan(ProductionPlanStatus.PENDING);
        String dayPlan = dayPlan(F, day);
        String mine = row(dayPlan, cancelled, com.cretas.aims.entity.LineSchedule.ScheduleStatus.pending);
        String theirs = row(dayPlan, other, com.cretas.aims.entity.LineSchedule.ScheduleStatus.pending);
        assign(mine, 101);
        // 另一天: 这个计划已开工的一条 (阴性对照: 已开工不动)
        String startedDay = dayPlan(F, day.plusDays(1));
        String started = row(startedDay, cancelled, com.cretas.aims.entity.LineSchedule.ScheduleStatus.in_progress);
        // 别的工厂指向同一计划 id 的一条 (阴性对照: 只动本厂)
        String elsewhere = row(dayPlan("PCSR-OTHER", day), cancelled, com.cretas.aims.entity.LineSchedule.ScheduleStatus.pending);
        jdbc.update("update scheduling_plans set total_batches = 2, total_workers = 1 where id = ?", dayPlan);
        // 第三天: 待开始超时被标成延误、但没实际开工的一条 (延误 ≠ 开工, 也要作废; 两个日调度计划都要重算)
        String delayedDay = dayPlan(F, day.plusDays(2));
        String delayed = row(delayedDay, cancelled, com.cretas.aims.entity.LineSchedule.ScheduleStatus.delayed);
        jdbc.update("update scheduling_plans set total_batches = 1, total_workers = 0 where id = ?", delayedDay);

        planService.cancelProductionPlan(F, cancelled, "QA 改量重测", 7L);

        assertThat(rowStatus(delayed)).as("延误但没开工的也作废").isEqualTo("cancelled");
        assertThat(((Number) totals(delayedDay).get("total_batches")).intValue()).as("第二个日调度计划也重算").isZero();

        assertThat(status(new Fixture(cancelled, null))).isEqualTo("CANCELLED");
        assertThat(rowStatus(mine)).as("没开工的排程随计划作废, 不再占产线").isEqualTo("cancelled");
        assertThat(jdbc.queryForObject("select adjustment_reason from line_schedules where id = ?", String.class, mine))
                .contains("生产计划已取消");
        assertThat(rowStatus(theirs)).as("同一天别的计划的排程不动").isEqualTo("pending");
        assertThat(rowStatus(started)).as("已开工的不动").isEqualTo("in_progress");
        assertThat(rowStatus(elsewhere)).as("别的工厂不动").isEqualTo("pending");
        java.util.Map<String, Object> t = totals(dayPlan);
        System.out.println("PLAN_CANCEL_DAY_TOTALS " + t);
        assertThat(((Number) t.get("total_batches")).intValue()).as("只剩别人那一条").isEqualTo(1);
        assertThat(((Number) t.get("total_workers")).intValue()).as("派在作废排程上的人不算").isEqualTo(0);
        // 生成排程读的占用 (与 ScheduleConstraintReader 同一查询) 里不再有它
        List<String> occupying = tx.execute(state -> constraintQueries.findLiveEndingFrom(F, day.atStartOfDay()).stream()
                .filter(ls -> cancelled.equals(ls.getProductionPlanId()))
                .map(com.cretas.aims.entity.LineSchedule::getId)
                .toList());
        assertThat(occupying).as("这个计划还占着产线的只剩已开工那条").containsExactly(started);
    }

    @Test
    void cancellingAnAlreadyCancelledPlanAgainVoidsRowsLeftBehindBeforeTheFix() {
        java.time.LocalDate day = java.time.LocalDate.of(2026, 11, 17);
        // 修复前取消的计划: 计划已取消, 排程行仍 pending (现场 0131 的样子)
        String cancelled = plan(ProductionPlanStatus.CANCELLED);
        String dayPlan = dayPlan(F, day);
        String leftover = row(dayPlan, cancelled, com.cretas.aims.entity.LineSchedule.ScheduleStatus.pending);
        jdbc.update("update scheduling_plans set total_batches = 1, total_workers = 0 where id = ?", dayPlan);
        String notesBefore = jdbc.queryForObject("select coalesce(notes, '') from production_plans where id = ?",
                String.class, cancelled);

        planService.cancelProductionPlan(F, cancelled, "再点一次取消", 7L);

        assertThat(rowStatus(leftover)).as("再取消一次, 把遗留的排程补作废").isEqualTo("cancelled");
        assertThat(((Number) totals(dayPlan).get("total_batches")).intValue()).isEqualTo(0);
        assertThat(jdbc.queryForObject("select coalesce(notes, '') from production_plans where id = ?",
                String.class, cancelled)).as("幂等: 不追加取消原因").isEqualTo(notesBefore);
    }

    // ------------------------------------------------ 并发: 取消生产计划 与 生成排程落库 同时进行

    @Autowired com.cretas.aims.service.scheduling.impl.SchedulingPlanCrudServiceImpl scheduleCrud;
    @Autowired jakarta.persistence.EntityManager em;

    private String activeLine() {
        return tx.execute(state -> {
            com.cretas.aims.entity.ProductionLine line = new com.cretas.aims.entity.ProductionLine();
            line.setFactoryId(F);
            line.setName("一号线-" + UUID.randomUUID().toString().substring(0, 6));
            line.setStatus(com.cretas.aims.entity.ProductionLine.LineStatus.active);
            line.setHourlyCapacity(new BigDecimal("999"));
            em.persist(line);
            em.flush();
            return line.getId();
        });
    }

    /** 生成排程最后一步 (引擎读完计划之后的落库), 给这个计划在这一天写一条排程。 */
    private String saveSchedule(String lineId, String productionPlanId, java.time.LocalDate day) {
        com.cretas.aims.dto.scheduling.AutoScheduleItem item = new com.cretas.aims.dto.scheduling.AutoScheduleItem(
                lineId, productionPlanId, null, 0, day.atStartOfDay(), day.plusDays(1).atTime(23, 59), 200,
                java.util.Map.of("days", List.of()));
        return scheduleCrud.createAutoSchedulePlan(F, day, null, null, List.of(item), 7L).getId();
    }

    @Test
    void scheduleSaveWaitingOnACancelInFlightIsRejectedAndLeavesNoRowBehind() throws Exception {
        java.time.LocalDate day = java.time.LocalDate.of(2026, 12, 1);
        String planId = plan(ProductionPlanStatus.PENDING);
        String lineId = activeLine();

        List<String> outcome = holdThenRace(() -> {
            planService.cancelProductionPlan(F, planId, "并发: 先取消", 7L);
            return "cancelled";
        }, () -> saveSchedule(lineId, planId, day));

        System.out.println("CANCEL_FIRST_RACE " + outcome);
        assertThat(outcome.get(0)).isEqualTo("cancelled");
        assertThat(outcome.get(1)).as("等到的是已取消: 不再给它写排程").isEqualTo("409");
        assertThat(jdbc.queryForObject("select count(*) from line_schedules where production_plan_id = ? "
                + "and status <> 'cancelled'", Integer.class, planId)).as("已取消的计划名下没有在用的排程").isZero();
    }

    @Test
    void cancelWaitingOnAScheduleSaveInFlightVoidsTheRowItJustWrote() throws Exception {
        java.time.LocalDate day = java.time.LocalDate.of(2026, 12, 3);
        String planId = plan(ProductionPlanStatus.PENDING);
        String lineId = activeLine();

        List<String> outcome = holdThenRace(() -> saveSchedule(lineId, planId, day), () -> {
            planService.cancelProductionPlan(F, planId, "并发: 后取消", 7L);
            return "cancelled";
        });

        System.out.println("SAVE_FIRST_RACE " + outcome);
        String dayPlan = outcome.get(0);
        assertThat(outcome.get(1)).isEqualTo("cancelled");
        assertThat(jdbc.queryForList("select status from line_schedules where production_plan_id = ?",
                String.class, planId)).as("取消等到排程提交后, 把它刚写的那条作废").containsExactly("cancelled");
        assertThat(((Number) totals(dayPlan).get("total_batches")).intValue()).isZero();
    }

    @Autowired com.cretas.aims.service.scheduling.core.LineScheduleService lineScheduleService;

    /**
     * 开工与取消级联的加锁顺序必须一致 (日计划 → 排程行), 否则两边各拿一把互相等 = 死锁。
     * 持锁方锁住日计划, 并在锁内重算汇总数 (模拟取消级联 / 插单); 此时开工必须卡在日计划上、还没锁排程行,
     * 放行后不能把汇总数写回它锁之前读到的旧值。
     */
    @Test
    void startingARowWaitsOnItsDayPlanBeforeTakingTheRowAndKeepsTotalsWrittenMeanwhile() throws Exception {
        java.time.LocalDate day = java.time.LocalDate.of(2026, 12, 5);
        String planId = plan(ProductionPlanStatus.PENDING);
        String dayPlan = dayPlan(F, day);
        String rowId = row(dayPlan, planId, com.cretas.aims.entity.LineSchedule.ScheduleStatus.pending);
        jdbc.update("update scheduling_plans set status = 'confirmed', total_batches = 1, total_workers = 0 where id = ?",
                dayPlan);

        java.util.concurrent.atomic.AtomicReference<String> rowWhileWaiting = new java.util.concurrent.atomic.AtomicReference<>();
        List<String> outcome = holdThenRace(() -> {
            jdbc.queryForObject("select id from scheduling_plans where id = ? for update", String.class, dayPlan);
            jdbc.update("update scheduling_plans set total_batches = 7, total_workers = 3 where id = ?", dayPlan);
            return "held";
        }, () -> lineScheduleService.startSchedule(F, rowId).getStatus(), () -> rowWhileWaiting.set(run(() -> tx.execute(s -> {
            jdbc.queryForObject("select id from line_schedules where id = ? for update nowait", String.class, rowId);
            return "row-free";
        }))));

        System.out.println("START_LOCK_ORDER rowWhileWaiting=" + rowWhileWaiting.get() + " outcome=" + outcome
                + " day=" + totals(dayPlan));
        assertThat(rowWhileWaiting.get()).as("开工卡在日计划上时还没锁排程行 (先锁行就会和取消级联死锁)")
                .isEqualTo("row-free");
        assertThat(outcome).containsExactly("held", "in_progress");
        assertThat(rowStatus(rowId)).isEqualTo("in_progress");
        assertThat(jdbc.queryForObject("select status from scheduling_plans where id = ?", String.class, dayPlan))
                .as("已确认的日计划开工后进行中").isEqualTo("in_progress");
        assertThat(totals(dayPlan)).as("等锁期间写下的汇总数没被开工的整行保存改回旧值")
                .containsEntry("total_batches", 7).containsEntry("total_workers", 3);
    }

    private List<String> holdThenRace(java.util.function.Supplier<String> holder,
                                      java.util.function.Supplier<String> waiter) throws Exception {
        return holdThenRace(holder, waiter, () -> { });
    }

    /**
     * 持锁方在事务里跑完 holder 但先不提交; 证明等待方卡在库锁上之后 (先跑 whileWaiting 探针) 再放行
     * (同 CancelledDayPlanReopenPostgresContractTest)。返回 [持锁方结果, 等待方结果]; BusinessException 记成它的状态码。
     */
    private List<String> holdThenRace(java.util.function.Supplier<String> holder,
                                      java.util.function.Supplier<String> waiter,
                                      Runnable whileWaiting) throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        try {
            int waitersBefore = lockWaiters();
            java.util.concurrent.Future<String> h = pool.submit(() -> run(() -> tx.execute(s -> {
                String id = holder.get();
                held.countDown();
                await(release);
                return id;
            })));
            assertThat(held.await(60, java.util.concurrent.TimeUnit.SECONDS)).as("持锁方跑完了").isTrue();
            java.util.concurrent.Future<String> w = pool.submit(() -> run(() -> tx.execute(s -> waiter.get())));
            long deadline = System.currentTimeMillis() + 30_000;
            while (lockWaiters() <= waitersBefore && !w.isDone() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertThat(lockWaiters()).as("等待方确实卡在库锁上 (否则测的不是并发)").isGreaterThan(waitersBefore);
            whileWaiting.run();
            release.countDown();
            return List.of(h.get(60, java.util.concurrent.TimeUnit.SECONDS),
                    w.get(60, java.util.concurrent.TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private static String run(java.util.function.Supplier<String> body) {
        try {
            return body.get();
        } catch (BusinessException e) {
            return String.valueOf(e.getCode());
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }

    private static void await(java.util.concurrent.CountDownLatch latch) {
        try {
            if (!latch.await(60, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("没有等到放行");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private int lockWaiters() {
        return jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database() "
                + "and wait_event_type = 'Lock'", Integer.class);
    }
}
