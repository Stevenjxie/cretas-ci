package com.cretas.aims.integration;

import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;

import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.repository.ReportReversalLogRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.workprocess.WorkflowStepUnlockGuard;
import com.cretas.aims.dto.yield.YieldReportRequest;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.ReportReversalLog;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.factory.FactoryMaterialRequisition;
import com.cretas.aims.entity.factory.FactoryMaterialRequisitionItem;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.entity.workflow.ProductionWorkflowInstance;
import com.cretas.aims.entity.workflow.WorkflowTaskPort;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.event.WorkflowTaskProgressRequestedEvent;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionRepository;
import com.cretas.aims.repository.workflow.ProductionWorkflowInstanceRepository;
import com.cretas.aims.repository.workflow.WorkflowTaskPortRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.NotificationService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.factory.FactoryMaterialRequisitionService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.factory.impl.FactoryMaterialRequisitionServiceImpl;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.inventory.impl.FinishedGoodsFeedServiceImpl;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.processentry.WorkflowTaskProgressWriter;
import com.cretas.aims.service.production.SecondaryPlanFeedService;
import com.cretas.aims.service.production.SettlementSemiStockingService;
import com.cretas.aims.service.production.WorkshopReportReservationService;
import com.cretas.aims.service.quality.release.QcInspectionPolicy;
import com.cretas.aims.service.quality.release.SemiQcHoldLots;
import com.cretas.aims.service.reversal.ReportReversalService;
import com.cretas.aims.service.reversal.ReversalConsumptionCleanupService;
import com.cretas.aims.service.reversal.impl.ReportReversalServiceImpl;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.wip.impl.WipInventoryServiceImpl;
import com.cretas.aims.service.workflow.impl.WorkflowClerkSheetServiceImpl;
import com.cretas.aims.service.yield.InterimSettleReversalService;
import com.cretas.aims.service.yield.InterimSettleService;
import com.cretas.aims.service.yield.YieldReportService;
import com.cretas.aims.service.yield.impl.YieldReportServiceImpl;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManagerFactory;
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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * C1 (工厂纪律排查 2026-11-10, Steve 裁定 B) 真 PostgreSQL + 真 Hibernate + 真入口:
 * 先关领料单、后撤回报工, 撤回放回生产仓的料要直接退回原料仓, 并留退料流水。
 *
 * <p>以领料 100、App 报工在生产仓批次上占 30 为例:
 * <pre>
 *   关单: 按可用 70 退回原料仓; 生产仓批次「用掉 70、占着 30、已用完」
 *   撤回: 放掉占用 30 —— 修前: 生产仓「可用 30 但已用完」, 原料仓少 30, 没有任何出路
 *                      修后: 30 直接退回原料仓, 生产仓归零
 * </pre>
 *
 * <p>领料那一步 (确认领料把料从原料仓搬到生产仓) 用夹具直接写成搬完后的形状, 字段与
 * {@code FactoryMaterialRequisitionServiceImpl.relocatePickedMaterialToWorkshop} 写的一致
 * (源批次已用 +100、生产仓新批次 sourceDocType=MATERIAL_REQUISITION / sourceDocId=领料单、
 * 领料行 batchNumbers[*].workshopBatchId)。报工占用、关单、撤回都走真实服务。
 *
 * <p>为什么要真库: 撤回与关单并发时「重复退料」只能靠真实行锁排除, Mockito 证明不了。
 * 开关同 {@link SecondaryHoldPostgresContractTest}, 跑在 postgres-reversal-concurrency 车道。
 */
@SpringBootTest(classes = ClosedRequisitionReversalReturnPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=10"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ClosedRequisitionReversalReturnPostgresContractTest {

    private static final String F = "C1-PG";
    private static final Long OPERATOR = 7L;
    private static final String RAW_WH = "RAW-WH";
    private static final String WORKSHOP_WH = "WKS-WH";

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({FinishedGoodsRecallGuard.class,
            ProductionPlanServiceImpl.class, WipInventoryServiceImpl.class, SecondaryPlanFeedService.class,
            SettlementSemiStockingService.class, FinishedGoodsFeedServiceImpl.class,
            ReportReversalServiceImpl.class, ReversalConsumptionCleanupService.class,
            WorkflowTaskProgressWriter.class, WorkflowClerkSheetServiceImpl.class, WorkflowStepUnlockGuard.class,
            YieldReportServiceImpl.class, SemiQcHoldLots.class,
            FactoryMaterialRequisitionServiceImpl.class,
            com.cretas.aims.service.yield.impl.InterimSettleServiceImpl.class,
            com.cretas.aims.service.yield.impl.InterimSettleReversalServiceImpl.class})
    static class Runtime {
        /** 生产上它按 @Qualifier("primaryEntityManagerFactory") 取 EntityManager; 测试上下文只有一个 EMF。 */
        @Bean
        WorkshopReportReservationService workshopReportReservationService(
                MaterialBatchRepository materialBatches, ProductionBatchRepository productionBatches,
                ProductionReportRepository productionReports, WarehouseResolver warehouseResolver,
                EntityManagerFactory emf) {
            return new WorkshopReportReservationService(materialBatches, productionBatches, productionReports,
                    warehouseResolver, SharedEntityManagerCreator.createSharedEntityManager(emf));
        }
    }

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

    @MockBean com.cretas.aims.service.production.CompletionInspectionGuard completionInspectionGuard;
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
    @MockBean NotificationService notificationService;
    @MockBean PermissionService permissionService;
    @MockBean UserRepository userRepository;
    @MockBean WarehouseResolver warehouseResolver;
    @MockBean com.cretas.aims.service.processentry.ClerkProcessEntryService clerkProcessEntryService;
    @MockBean com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService ccpMonitoringService;
    @MockBean com.cretas.aims.service.bom.BomItemSubstituteService bomItemSubstituteService;
    @MockBean com.cretas.aims.service.workflow.WorkflowReportingUnitResolver reportingUnitResolver;
    @MockBean com.cretas.aims.service.yield.YieldCalculationService yieldCalculationService;
    @MockBean com.cretas.aims.service.yield.CostReconcileService costReconcileService;
    @MockBean com.cretas.aims.service.ProcessingService processingService;
    @MockBean com.cretas.aims.service.production.TaskMaterialBatchPickerService taskMaterialBatchPickerService;
    @MockBean QcInspectionPolicy qcInspectionPolicy;
    @MockBean com.cretas.aims.service.quality.QualityDefectItemService defectItemService;

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ReportReversalService reversalService;
    @Autowired FactoryMaterialRequisitionService requisitionService;
    @Autowired WorkshopReportReservationService reservations;
    @Autowired ProductionPlanRepository plans;
    @Autowired ProductionBatchRepository batches;
    @Autowired ProductionReportRepository reports;
    @Autowired MaterialBatchRepository materialBatches;
    @Autowired FactoryMaterialRequisitionRepository requisitions;
    @Autowired MaterialConsumptionRepository consumptions;
    @Autowired ProcessSheetRowRepository rows;
    @Autowired InterimSettleService interimSettle;
    @Autowired InterimSettleReversalService undoInterim;
    @Autowired WorkflowTaskProgressWriter progress;
    @Autowired WorkProcessTaskRepository tasks;
    @Autowired WorkflowTaskPortRepository ports;
    @Autowired ProductionWorkflowInstanceRepository instances;
    @Autowired WipInventoryService wip;
    @Autowired SemiFinishedInventoryRepository semi;
    @Autowired SemiFinishedInventoryTransactionRepository semiLedger;
    @Autowired YieldReportService appReporting;
    @Autowired SemiQcHoldLots holdLots;
    @Autowired ReportReversalLogRepository reversalLogRepository;
    @Autowired WorkflowStepUnlockGuard unlockGuard;
    @Autowired FinishedGoodsBatchRepository finishedGoods;

    private static final ObjectMapper JSON = new ObjectMapper();

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        jdbc.execute("DO $$ DECLARE r record; BEGIN "
                + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = 'public'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
        when(permissionService.hasPermission(any(), anyString())).thenReturn(true);
        when(userRepository.findById(any())).thenReturn(Optional.of(new User()));
        when(warehouseResolver.resolveWorkshopId(any())).thenReturn(WORKSHOP_WH);
        when(warehouseResolver.resolveFinishedGoodsId(any())).thenReturn("FG-WH");
        when(ownershipGuard.ofProductionBatch(any(), any())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(ownershipGuard.ofClerkAnchor(any(), any())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(clerkProcessEntryService.resolveLaborRate(any(), any())).thenReturn(BigDecimal.ZERO);
        when(clerkProcessEntryService.computeLaborCost(any(), any())).thenReturn(BigDecimal.ZERO);
        when(reportingUnitResolver.resolve(anyString(), anyString(), anyString(), anyString())).thenReturn("kg");
        when(qcInspectionPolicy.finishedGoodsStatusForOutput(any(), any(), any(), any(), any(String[].class)))
                .thenAnswer(invocation -> invocation.getArgument(3));
    }

    /** 领料 100 已搬到生产仓、报工占了 30 的现场。 */
    private record Fixture(String planId, Long batchId, String requisitionId, String itemId,
                           String sourceBatchId, String workshopBatchId) {
    }

    @Test
    void fastClerkReversalReaggregatesRemainingPrimaryRowsAndReplayIsIdempotent() {
        var f = clerkWorkflow();
        Long first = clerkRow(f, "one", true);
        Long kept = clerkRow(f, "two", true);
        Long removed = clerkRow(f, "three", true);
        saveClerkRow(f, "draft", null, "20", "main", ProcessSheetRow.SUBMISSION_DRAFT);
        saveClerkRow(f, "byproduct", null, "10", "byproduct", ProcessSheetRow.SUBMISSION_SUBMITTED);
        progress.stamp(f.event());
        assertActual(f, "2.4", WorkProcessTask.Status.COMPLETED);

        ReportReversalLog result = reversalService.submitReversal(F, removed, OPERATOR, "quick");
        assertThat(result.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        assertThat(result.getFastPath()).isTrue();
        assertThat(rows.findByFactoryIdAndBatchId(F, removed)).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(F, first)).hasSize(1);
        assertThat(rows.findByFactoryIdAndBatchId(F, kept)).hasSize(1);
        assertActual(f, "1.6", WorkProcessTask.Status.COMPLETED);

        reversalService.executeReversal(result.getId(), F);
        assertThat(reversalService.submitReversal(F, removed, OPERATOR, "retry").getId()).isEqualTo(result.getId());
        assertActual(f, "1.6", WorkProcessTask.Status.COMPLETED);
    }

    @Test
    void reversedClerkMaterializationLeavesPlanCostBatchSetAndCanBeReplayed() {
        var f = clerkWorkflow();
        Long changed = clerkRow(f, "finished", true);
        Long kept = clerkRow(f, "other", true);
        var materialized = batches.findByIdAndFactoryId(changed, F).orElseThrow();
        materialized.setBatchNumber("CLK-B-" + UUID.randomUUID());
        materialized.setEquipmentCost(new BigDecimal("17"));
        batches.saveAndFlush(materialized);
        assertThat(batches.findByFactoryIdAndProductionPlanId(F, f.planId()))
                .extracting(ProductionBatch::getId).containsExactlyInAnyOrder(changed, kept, f.workflowBatchId());

        var done = reversalService.submitReversal(F, changed, OPERATOR, "retire withdrawn materialization");
        assertThat(done.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        assertThat(batches.findByFactoryIdAndProductionPlanId(F, f.planId()))
                .extracting(ProductionBatch::getId).containsExactlyInAnyOrder(kept, f.workflowBatchId());
        assertThat(reversalService.submitReversal(F, changed, OPERATOR, "replay").getId()).isEqualTo(done.getId());
        assertThatThrownBy(() -> reversalService.submitReversal("WIP1124-OTHER", changed, OPERATOR, "foreign"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
    }

    @Test
    void approvalOfLastClerkRowReopensTaskAndLateCompletionEventCannotCloseItAgain() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "last", false);
        appOutput(f, "4", "REJECTED");
        progress.stamp(f.event());
        var completed = tasks.findByFactoryIdAndId(F, f.taskId()).orElseThrow();
        completed.setCompletedBy(OPERATOR);
        completed.setCompletedAt(LocalDateTime.now());
        tasks.saveAndFlush(completed);
        assertActual(f, "0.8", WorkProcessTask.Status.COMPLETED);

        ReportReversalLog pending = reversalService.submitReversal(F, removed, OPERATOR, "out of window");
        assertThat(pending.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        assertActual(f, "0.8", WorkProcessTask.Status.COMPLETED);
        reversalService.approveReversal(F, pending.getId(), OPERATOR + 1);
        assertThat(reversalService.listReversals(F, "DONE")).extracting(ReportReversalLog::getId)
                .contains(pending.getId());
        assertThat(rows.findByFactoryIdAndBatchId(F, removed)).isEmpty();
        assertActual(f, null, WorkProcessTask.Status.PENDING);
        var reopened = tasks.findByFactoryIdAndId(F, f.taskId()).orElseThrow();
        assertThat(reopened.getCompletedBy()).isNull();
        assertThat(reopened.getCompletedAt()).isNull();

        progress.stamp(f.event());
        assertActual(f, null, WorkProcessTask.Status.PENDING);
    }

    @Test
    void removingLastClerkRowPreservesLiveAppOutputForTheSameTask() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "clerk", true);
        var app = appOutput(f, "0.6", "APPROVED");
        var rejected = appOutput(f, "4", "REJECTED");
        progress.stamp(f.event());
        assertActual(f, "0.8", WorkProcessTask.Status.COMPLETED);

        reversalService.submitReversal(F, removed, OPERATOR, "clerk only");
        assertThat(reports.findYieldReportsByTask(F, f.taskId())).extracting(ProductionReport::getId)
                .containsExactlyInAnyOrder(app.getId(), rejected.getId());
        assertActual(f, "0.6", WorkProcessTask.Status.COMPLETED);
        progress.stamp(new WorkflowTaskProgressRequestedEvent(F, f.planId(), f.event().workflowInstanceId(),
                "cut", 1, null, "main", false));
        assertActual(f, "0.6", WorkProcessTask.Status.COMPLETED);
    }

    private ProductionReport appOutput(ClerkWorkflow f, String quantity, String approval) {
        var app = new ProductionReport();
        app.setFactoryId(F);
        app.setWorkerId(OPERATOR);
        app.setReportType("YIELD");
        app.setReportDate(LocalDate.now());
        app.setBatchId(f.workflowBatchId());
        app.setWorkProcessTaskId(f.taskId());
        app.setProcessOrder(1);
        app.setProductTypeId("FG-1");
        app.setOutputQuantity(new BigDecimal(quantity));
        app.setApprovalStatus(approval);
        return reports.saveAndFlush(app);
    }

    @Test
    void reversingMultiOutputClerkRowUnwindsOnlyItsPoolQuantityAndCost() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove#0", true, "remove");
        clerkRow(f, "keep#0", true, "keep");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "remove#1", "0.4", "4");
        clerkPoolOutput(f, anchor, sku, "keep#1", "1.0", "15");
        assertThat(semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow()
                .getAccumulatedCost()).isEqualByComparingTo("19");

        var log = reversalService.submitReversal(F, removed, OPERATOR, "withdraw non-posted multi-output row");
        assertThat(log.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        assertThat(rows.findByFactoryIdAndBatchNumberAndRowStatus(F, anchor, ProcessSheetRow.STATUS_SAVED_SFI))
                .extracting(ProcessSheetRow::getClientRowId).containsExactly("keep#1");
        var remaining = semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow();
        assertThat(remaining.getProducedQuantity()).isEqualByComparingTo("1.0");
        assertThat(remaining.getAvailableQuantity()).isEqualByComparingTo("1.0");
        assertThat(remaining.getAccumulatedCost()).isEqualByComparingTo("15");
        assertThat(remaining.getUnitCost()).isEqualByComparingTo("15");
        assertThat(log.getRevertedTxnIds()).singleElement().satisfies(id -> {
            var txn = semiLedger.findById(id).orElseThrow();
            assertThat(txn.getSemiFinishedId()).isEqualTo(remaining.getId());
            assertThat(txn.getSourceRef()).isEqualTo("reversal-log:" + log.getId());
            assertThat(txn.getQuantity()).isEqualByComparingTo("-0.4");
        });
        reversalService.executeReversal(log.getId(), F);
        assertThat(semiLedger.findBySemiFinishedIdOrderByCreatedAtAsc(remaining.getId()))
                .filteredOn(txn -> SemiFinishedInventoryTransaction.TxnType.REVERSE.equals(txn.getTxnType()))
                .extracting(SemiFinishedInventoryTransaction::getId).containsExactlyElementsOf(log.getRevertedTxnIds());
    }

    @Test
    void returnsExactPostedCurrencyWhenAnExpandedUnitPriceRoundsUp() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove#0", true, "remove");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "remove#1", "150", "0.01");
        assertThat(semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow()
                .getAccumulatedCost()).isEqualByComparingTo("0.02");
        reversalService.submitReversal(F, removed, OPERATOR, "rounded cost");
        var remaining = semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow();
        assertThat(remaining.getProducedQuantity()).isZero();
        assertThat(remaining.getAccumulatedCost()).isZero();
        assertThat(remaining.getUnitCost()).isNull();
    }

    @Test
    void subCentStockQuantityReversesPersistedBalanceAndOriginalLedgerAmount() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove#0", true, "remove");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        when(qcInspectionPolicy.shouldHoldSemi(anyString(), any())).thenReturn(true);
        clerkPoolOutput(f, anchor, sku, "remove#1", "0.005", "0.01");
        var before = semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow();
        assertThat(before.getAvailableQuantity()).isEqualByComparingTo("0.01");
        assertThat(before.getInspectionPendingQuantity()).isEqualByComparingTo("0.01");
        assertThat(holdLots.openLots(F, before.getId())).singleElement()
                .satisfies(lot -> assertThat(lot.getQuantityOpen()).isEqualByComparingTo("0.01"));
        var log = reversalService.submitReversal(F, removed, OPERATOR, "sub-cent stock quantity");
        var remaining = semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow();
        assertThat(remaining.getProducedQuantity()).isZero();
        assertThat(remaining.getAvailableQuantity()).isZero();
        assertThat(remaining.getAccumulatedCost()).isZero();
        assertThat(remaining.getInspectionPendingQuantity()).isZero();
        assertThat(holdLots.openLots(F, remaining.getId())).isEmpty();
        assertThat(log.getRevertedTxnIds()).singleElement().satisfies(id -> {
            var txn = semiLedger.findById(id).orElseThrow();
            assertThat(txn.getQuantity()).isEqualByComparingTo("-0.005");
            assertThat(txn.getBalanceAfter()).isZero();
        });
    }

    @Test
    void independentSamePrefixWithdrawalLeavesJointOutputStockAndReportsIntact() {
        var f = clerkWorkflow();
        Long primary = clerkRow(f, "group#0", true, "group");
        Long unrelated = clerkRow(f, "group#2", true);
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "group#1", "0.4", "4");
        var log = reversalService.submitReversal(F, unrelated, OPERATOR, "independent row");
        assertThat(log.getRevertedTxnIds()).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(F, primary)).hasSize(1);
        assertThat(rows.findByFactoryIdAndBatchNumberAndRowStatus(F, anchor, ProcessSheetRow.STATUS_SAVED_SFI))
                .extracting(ProcessSheetRow::getClientRowId).containsExactly("group#1");
        assertThat(semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow()
                .getAvailableQuantity()).isEqualByComparingTo("0.4");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void multiplePhysicalBatchesReverseIndependentlyAndOnlyCarrierReversesPool(boolean carrierFirst) {
        var f = clerkWorkflow();
        Long first = clerkRow(f, "group#0", true, "group");
        Long second = clerkRow(f, "group#1", false, "group");
        jdbc.update("update production_batches set batch_number=?, equipment_cost=3 where id=?", "CLK-W-R1-" + first, first);
        jdbc.update("update production_batches set batch_number=?, equipment_cost=7 where id=?", "CLK-B-R1-" + second, second);
        var wipStock = materialBatch("WIP-CLK-R1-" + first, WORKSHOP_WH, "0.8", "0", MaterialBatchStatus.AVAILABLE);
        wipStock.setSourceDocType("PRODUCTION_BATCH");
        wipStock.setSourceDocId(first.toString());
        String wipId = materialBatches.saveAndFlush(wipStock).getId();
        var fgStock = new FinishedGoodsBatch();
        fgStock.setFactoryId(F);
        fgStock.setProductionPlanId(f.planId());
        fgStock.setBatchNumber("CLK-B-R1-" + second);
        fgStock.setProductTypeId("FG-SECONDARY");
        fgStock.setProducedQuantity(new BigDecimal("0.8"));
        fgStock.setUnit("kg");
        fgStock.setUnitCost(new BigDecimal("8.75"));
        fgStock.setWarehouseId("FG-WH");
        String fgId = finishedGoods.saveAndFlush(fgStock).getId();
        jdbc.update("update process_sheet_rows set row_payload=jsonb_set(row_payload,'{workflowPortId}',"
                + "'\"secondary\"') where batch_id=?", second);
        progress.stamp(f.event());
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "group#2", "0.4", "4");
        var pending = ReportReversalLog.builder().factoryId(F).batchId(second)
                .planId(f.planId()).submittedBy(OPERATOR)
                .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                .status(ReportReversalLog.ReversalStatus.PENDING).build();
        pending = reversalLogRepository.saveAndFlush(pending);
        if (carrierFirst) {
            assertThat(reversalService.submitReversal(F, first, OPERATOR, "carrier").getRevertedTxnIds()).hasSize(1);
            assertThat(rows.findByFactoryIdAndBatchId(F, second)).hasSize(1);
            assertThat(batches.findByIdAndFactoryId(second, F).orElseThrow().getEquipmentCost()).isEqualByComparingTo("7");
            assertThat(finishedGoods.findById(fgId).orElseThrow()).satisfies(stock -> {
                assertThat(stock.getProducedQuantity()).isEqualByComparingTo("0.8");
                assertThat(stock.getUnitCost()).isEqualByComparingTo("8.75");
                assertThat(stock.getStatus()).isNotEqualTo(FinishedGoodsBatch.Status.REVERSED);
            });
            reversalService.approveReversal(F, pending.getId(), OPERATOR + 1);
        } else {
            reversalService.approveReversal(F, pending.getId(), OPERATOR + 1);
            assertThat(rows.findByFactoryIdAndBatchId(F, first)).hasSize(1);
            assertThat(batches.findByIdAndFactoryId(first, F).orElseThrow().getEquipmentCost()).isEqualByComparingTo("3");
            assertThat(materialBatches.findById(wipId).orElseThrow().getReceiptQuantity()).isEqualByComparingTo("0.8");
            assertThat(pool(anchor).getAvailableQuantity()).isEqualByComparingTo("0.4");
            assertThat(pool(anchor).getAccumulatedCost()).isEqualByComparingTo("4");
            assertActual(f, "0.8", WorkProcessTask.Status.COMPLETED);
            assertThat(reversalService.submitReversal(F, first, OPERATOR, "carrier").getRevertedTxnIds()).hasSize(1);
        }
        assertThat(reversalLogRepository.findById(pending.getId()).orElseThrow().getRevertedTxnIds()).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(F, first)).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(F, second)).isEmpty();
        assertThat(reports.findYieldReportsByBatch(F, second)).isEmpty();
        assertThat(batches.findByIdAndFactoryId(first, F)).isEmpty();
        assertThat(batches.findByIdAndFactoryId(second, F)).isEmpty();
        assertThat(materialBatches.findById(wipId)).isEmpty();
        assertThat(finishedGoods.findById(fgId).orElseThrow().getStatus()).isEqualTo(FinishedGoodsBatch.Status.REVERSED);
        assertThat(pool(anchor).getAvailableQuantity()).isZero();
        assertThat(pool(anchor).getAccumulatedCost()).isZero();
        assertActual(f, null, WorkProcessTask.Status.PENDING);
    }

    private SemiFinishedInventory pool(String anchor) {
        return semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow();
    }

    @Test
    void withdrawingFinishedRowOnRuntimeBatchKeepsBothLiveStepTotalsAndStates() {
        var f = clerkWorkflow();
        Long upstreamBatch = clerkRow(f, "upstream", true);
        jdbc.update("update production_batches set batch_number=? where id=?", "CLK-W-R1-" + upstreamBatch, upstreamBatch);
        jdbc.update("update process_sheet_rows set row_payload=jsonb_set(row_payload,'{outputQuantity}','2.4') "
                + "where batch_id=?", upstreamBatch);
        progress.stamp(f.event());
        var upstream = tasks.findByFactoryIdAndId(F, f.taskId()).orElseThrow();
        var downstream = tasks.saveAndFlush(WorkProcessTask.builder().factoryId(F)
                .productionBatchId(f.workflowBatchId()).workflowInstanceId(upstream.getWorkflowInstanceId())
                .workflowNodeId("pack").workProcessId("PG-PACK").processOrder(2).productTypeId("FG-1")
                .plannedUnit("kg").plannedQuantity(new BigDecimal("10")).actualQuantity(new BigDecimal("2"))
                .status(WorkProcessTask.Status.COMPLETED).assignedTo(OPERATOR).build());
        outputPort(downstream);
        WorkflowTaskPort upstreamInput = workflowPort(downstream);
        upstreamInput.setWorkflowPortId("in");
        upstreamInput.setDirection(WorkflowTaskPort.Direction.INPUT);
        upstreamInput.setRequired(true);
        ports.saveAndFlush(upstreamInput);
        saveClerkRow(f, "finish-on-runtime", f.workflowBatchId(), "1.2", "main", ProcessSheetRow.SUBMISSION_SUBMITTED);
        Long keep = clerkRow(f, "finish-keep", true);
        jdbc.update("update process_sheet_rows set process_order=2, process_code='step2' where batch_id in (?,?)",
                f.workflowBatchId(), keep);
        var pending = reversalService.submitReversal(F, f.workflowBatchId(), OPERATOR, "runtime finished row");
        reversalService.approveReversal(F, pending.getId(), OPERATOR + 1);
        assertActual(f, "2.4", WorkProcessTask.Status.COMPLETED);
        var remaining = tasks.findByFactoryIdAndId(F, downstream.getId()).orElseThrow();
        assertThat(remaining.getActualQuantity()).isEqualByComparingTo("0.8");
        assertThat(remaining.getStatus()).isEqualTo(WorkProcessTask.Status.COMPLETED);
        assertThat(unlockGuard.evaluate(F, remaining).unlocked()).isTrue();
    }

    @Test
    void appAndWithdrawalUseTaskSnapshotEvenWithAnUnrelatedWorkflowPin() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove", true);
        Long keep = clerkRow(f, "keep", true);
        progress.stamp(f.event());
        Long unrelated = newClerkBatch(f.planId(), "10");
        jdbc.update("update production_batches set workflow_selection_mode='WORKFLOW', "
                + "selected_workflow_id=20, selected_workflow_version=1 where id=?", unrelated);
        var otherInstance = instances.saveAndFlush(ProductionWorkflowInstance.create(F, unrelated, "FG-1", 20L, 1,
                "[]", "[]", LocalDateTime.now()));
        var otherTask = tasks.saveAndFlush(WorkProcessTask.builder().factoryId(F).productionBatchId(unrelated)
                .workflowInstanceId(otherInstance.getId()).workflowNodeId("cut").workProcessId("PG-CUT")
                .processOrder(1).productTypeId("FG-1").plannedUnit("kg")
                .plannedQuantity(new BigDecimal("10")).assignedTo(OPERATOR).build());
        outputPort(otherTask);
        var other = new ClerkWorkflow(f.planId(), unrelated, otherTask.getId(), null);
        appOutput(other, "4", "APPROVED");
        appReporting.submitReport(F, unrelated, OPERATOR, appSegment(other));
        assertActual(other, "4", WorkProcessTask.Status.IN_PROGRESS);
        appReporting.submitReport(F, f.workflowBatchId(), OPERATOR, appSegment(f));
        assertActual(f, "1.6", WorkProcessTask.Status.COMPLETED);
        assertThat(reversalService.submitReversal(F, removed, OPERATOR, "withdraw despite unrelated snapshot").getStatus())
                .isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        assertThat(rows.findByFactoryIdAndBatchId(F, keep)).hasSize(1);
        assertActual(f, "0.8", WorkProcessTask.Status.COMPLETED);
    }

    @Test
    void roundedPoolUsesRemainingLedgerAndReversalKeepsSixDecimalEvidence() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove#0", true, "remove");
        Long keep = clerkRow(f, "keep#0", true, "keep");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "remove#1", "0.335", "4");
        clerkPoolOutput(f, anchor, sku, "keep#1", "0.335", "5");
        assertThat(pool(anchor).getProducedQuantity()).isEqualByComparingTo("0.68");
        Long extra = clerkRow(f, "extra#0", true, "extra");
        clerkPoolOutput(f, anchor, sku, "extra#1", "0.334", "2");
        reversalService.submitReversal(F, extra, OPERATOR, "round the remaining sum");
        assertThat(pool(anchor).getProducedQuantity()).isEqualByComparingTo("0.67");
        var log = reversalService.submitReversal(F, removed, OPERATOR, "fractional pool");
        assertThat(pool(anchor).getProducedQuantity()).isEqualByComparingTo("0.34");
        assertThat(pool(anchor).getAvailableQuantity()).isEqualByComparingTo("0.34");
        assertThat(pool(anchor).getAccumulatedCost()).isEqualByComparingTo("5");
        assertThat(semiLedger.findById(log.getRevertedTxnIds().getFirst()).orElseThrow().getQuantity())
                .isEqualByComparingTo("-0.335");
        reversalService.submitReversal(F, keep, OPERATOR, "last fractional credit");
        assertThat(pool(anchor).getProducedQuantity()).isZero();
        assertThat(pool(anchor).getAccumulatedCost()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"领用", "待扣", "盘点"})
    void pendingWithdrawalRejectsTouchedPoolBeforeCreatingApproval(String cause) {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove#0", false, "remove");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "remove#1", "0.4", "4");
        if ("领用".equals(cause)) {
            wip.consumeClerkSemiStrict(F, IntermediateOwnershipGuard.Owner.COMPANY, anchor, new BigDecimal("0.1"));
        } else if ("待扣".equals(cause)) {
            var pendingReport = appOutput(f, "0.1", "PENDING");
            pendingReport.setSourceWipNo(anchor);
            pendingReport.setInputQuantity(new BigDecimal("0.1"));
            reports.saveAndFlush(pendingReport);
        } else {
            jdbc.update("update semi_finished_inventory set adjustment_quantity=0.1 where id=?", pool(anchor).getId());
        }
        assertThatThrownBy(() -> reversalService.submitReversal(F, removed, OPERATOR, "needs approval"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("盘点".equals(cause) ? "WIP_ADJUSTMENT_PRESENT" : "DOWNSTREAM_CONSUMED");
                    assertThat(e.getMessage()).contains(anchor, cause);
                });
        assertThat(reversalLogRepository.findFirstByFactoryIdAndBatchIdAndReversalScopeAndStatusInAndDeletedAtIsNullOrderByIdDesc(
                F, removed, ReportReversalLog.ReversalScope.WHOLE_ORDER,
                List.of(ReportReversalLog.ReversalStatus.values()))).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"0,false", "0,true", "1,false", "1,true", "2,false"})
    void replayOfOldDoneReconcilesOnlyTheOriginalMaterialization(int archiveLevel, boolean newerRow) {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove#0", true, "remove");
        jdbc.update("update production_batches set batch_number=? where id=?", "CLK-W-R1-" + removed, removed);
        clerkRow(f, "keep", true);
        progress.stamp(f.event());
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "remove#1", "0.4", "4");
        jdbc.update("update production_reports set deleted_at=now() where batch_id=?", removed);
        if (archiveLevel > 0) {
            jdbc.update("update process_sheet_rows set deleted_at=now() where batch_id=?", removed);
        }
        if (archiveLevel == 2) {
            jdbc.update("update production_batches set deleted_at=now() where id=?", removed);
        }
        var oldDone = reversalLogRepository.saveAndFlush(ReportReversalLog.builder().factoryId(F).batchId(removed)
                .planId(f.planId()).submittedBy(OPERATOR).fastPath(true)
                .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                .status(ReportReversalLog.ReversalStatus.DONE).build());
        if (newerRow) {
            saveClerkRow(f, "newer-row", removed, "0.2", "main", ProcessSheetRow.SUBMISSION_SUBMITTED);
            // A coarse wall clock can stamp consecutive inserts at the same time.
            var newerAt = oldDone.getCreatedAt().plusSeconds(1);
            assertThat(jdbc.update("""
                    UPDATE process_sheet_rows SET created_at=?, updated_at=?
                    WHERE factory_id=? AND plan_id=? AND batch_id=? AND client_row_id=?
                    """, newerAt, newerAt, F, f.planId(), removed, "newer-row")).isOne();
            List<Long> beforeRows = rows.findByFactoryIdAndPlanId(F, f.planId()).stream()
                    .map(ProcessSheetRow::getId).toList();
            assertThatThrownBy(() -> reversalService.submitReversal(F, removed, OPERATOR, "new materialization"))
                    .isInstanceOfSatisfying(BusinessException.class, error -> {
                        assertThat(error.getCode()).isEqualTo(409);
                        assertThat(error.getErrorCode()).isEqualTo("REVERSAL_SUPERSEDED");
                    });
            assertThat(rows.findByFactoryIdAndPlanId(F, f.planId())).extracting(ProcessSheetRow::getId)
                    .containsExactlyInAnyOrderElementsOf(beforeRows);
            assertThat(pool(anchor).getAvailableQuantity()).isEqualByComparingTo("0.4");
            assertThat(pool(anchor).getAccumulatedCost()).isEqualByComparingTo("4");
            assertActual(f, "1.6", WorkProcessTask.Status.COMPLETED);
            assertThat(reversalLogRepository.findById(oldDone.getId()).orElseThrow().getRevertedTxnIds())
                    .isEqualTo(oldDone.getRevertedTxnIds());
            assertThat(batches.findByIdAndFactoryId(removed, F)).isPresent();
            return;
        }
        var repaired = reversalService.submitReversal(F, removed, OPERATOR, "replay historical DONE");
        assertThat(repaired.getId()).isEqualTo(oldDone.getId());
        assertThat(repaired.getRevertedTxnIds()).hasSize(1);
        assertThat(pool(anchor).getAvailableQuantity()).isZero();
        assertThat(pool(anchor).getAccumulatedCost()).isZero();
        assertActual(f, "0.8", WorkProcessTask.Status.COMPLETED);
        assertThat(reversalService.submitReversal(F, removed, OPERATOR, "repeat").getRevertedTxnIds())
                .containsExactlyElementsOf(repaired.getRevertedTxnIds());
        assertThat(rows.findByFactoryIdAndBatchId(F, removed)).isEmpty();
    }

    @Test
    void archivedFalseDoneCannotUnwindAGroupWithoutApproval() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "old#0", true, "old");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "old#1", "0.4", "4");
        jdbc.update("update production_batches set deleted_at=now() where id=?", removed);
        jdbc.update("update production_reports set deleted_at=now() where batch_id=?", removed);
        jdbc.update("update process_sheet_rows set deleted_at=now() where batch_id=?", removed);
        var falseDone = reversalLogRepository.saveAndFlush(ReportReversalLog.builder().factoryId(F).batchId(removed)
                .planId(f.planId()).submittedBy(OPERATOR).fastPath(false)
                .reversalScope(ReportReversalLog.ReversalScope.WHOLE_ORDER)
                .status(ReportReversalLog.ReversalStatus.DONE).build());
        assertThatThrownBy(() -> reversalService.submitReversal(F, removed, OPERATOR, "archived false DONE"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("PROCESS_SHEET_OUTPUT_UNPROVEN"));
        assertThat(pool(anchor).getAvailableQuantity()).isEqualByComparingTo("0.4");
        assertThat(reversalLogRepository.findById(falseDone.getId()).orElseThrow().getRevertedTxnIds()).isNullOrEmpty();
    }

    @Test
    void uncreditedPoolRowCannotReverseAnotherGroupsStockOrCost() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "orphan#0", true, "orphan");
        clerkRow(f, "real#0", true, "real");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "real#1", "0.4", "4");
        var real = rows.findByFactoryIdAndBatchNumberAndRowStatus(F, anchor, ProcessSheetRow.STATUS_SAVED_SFI).getFirst();
        var orphan = new ProcessSheetRow();
        orphan.setFactoryId(F);
        orphan.setPlanId(f.planId());
        orphan.setProcessCode(real.getProcessCode());
        orphan.setProcessOrder(real.getProcessOrder());
        orphan.setClientRowId("orphan#1");
        orphan.setBatchNumber(anchor);
        orphan.setRowStatus(ProcessSheetRow.STATUS_SAVED_SFI);
        orphan.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        orphan.setRowPayload(real.getRowPayload().replace("\"real\"", "\"orphan\""));
        rows.saveAndFlush(orphan);
        assertThatThrownBy(() -> reversalService.submitReversal(F, removed, OPERATOR, "uncredited output"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("PROCESS_SHEET_OUTPUT_UNPROVEN"));
        assertThat(pool(anchor).getAvailableQuantity()).isEqualByComparingTo("0.4");
        assertThat(pool(anchor).getAccumulatedCost()).isEqualByComparingTo("4");
        assertThat(rows.findByFactoryIdAndBatchId(F, removed)).hasSize(1);
    }

    @Test
    void poolWithdrawalKeepsOtherInterimStockAndCost() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove#0", true, "remove");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "remove#1", "0.4", "4");
        wip.postClerkOutput(F, anchor, sku, new BigDecimal("0.6"), "kg", new BigDecimal("10"), null, 2);
        jdbc.update("""
                insert into production_interim_settlement
                    (id, factory_id, production_plan_id, session_seq, summary, created_at, updated_at, posted_at, posted_by)
                values (cast(? as uuid), ?, ?, 1, cast(? as jsonb), now(), now(), now(), ?)
                """, UUID.randomUUID().toString(), F, f.planId(),
                "{\"reversalDetail\":{\"sfiIn\":[{\"anchor\":\"" + anchor + "\",\"qty\":\"0.6\"}]}}", OPERATOR);
        assertThat(reversalService.submitReversal(F, removed, OPERATOR, "keep interim stock").getRevertedTxnIds())
                .hasSize(1);
        assertThat(pool(anchor).getAvailableQuantity()).isEqualByComparingTo("0.6");
        assertThat(pool(anchor).getAccumulatedCost()).isEqualByComparingTo("6");
    }

    @Test
    void normalizingRemainingRoundingDoesNotReleaseUninspectedStock() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove#0", true, "remove");
        clerkRow(f, "keep-one#0", true, "keep-one");
        clerkRow(f, "keep-two#0", true, "keep-two");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        when(qcInspectionPolicy.shouldHoldSemi(anyString(), any())).thenReturn(true);
        clerkPoolOutput(f, anchor, sku, "keep-one#1", "0.334", "1");
        clerkPoolOutput(f, anchor, sku, "keep-two#1", "0.334", "1");
        clerkPoolOutput(f, anchor, sku, "remove#1", "0.001", "0");
        assertThat(pool(anchor).drawableBalance()).isZero();
        reversalService.submitReversal(F, removed, OPERATOR, "keep surviving output on hold");
        assertThat(pool(anchor).getProducedQuantity()).isEqualByComparingTo("0.67");
        assertThat(pool(anchor).pendingInspectionQuantity()).isEqualByComparingTo("0.67");
        assertThat(pool(anchor).drawableBalance()).isZero();
    }

    @Test
    void partiallyConsumedPoolRejectsReversalEvenWhenPooledBalanceCouldCoverIt() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "remove#0", true, "remove");
        clerkRow(f, "keep#0", true, "keep");
        String sku = "PG-REWORK";
        String anchor = WipInventoryService.clerkSemiAnchor(f.planId(), sku);
        clerkPoolOutput(f, anchor, sku, "remove#1", "0.4", "4");
        clerkPoolOutput(f, anchor, sku, "keep#1", "1.0", "15");
        assertThat(wip.consumeClerkSemiStrict(F, IntermediateOwnershipGuard.Owner.COMPANY, anchor,
                new BigDecimal("0.1"))).isEqualByComparingTo("0.1");

        assertThatThrownBy(() -> reversalService.submitReversal(F, removed, OPERATOR, "pool partly consumed"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("DOWNSTREAM_CONSUMED"));
        assertThat(rows.findByFactoryIdAndBatchId(F, removed)).hasSize(1);
        assertThat(reports.findYieldReportsByBatch(F, removed)).hasSize(1);
        assertThat(semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow()
                .getAvailableQuantity()).isEqualByComparingTo("1.3");
    }

    @Test
    void concurrentClerkApprovalsRecomputeAgainstBothCommittedReversalsOnlyInTheirFactory() throws Exception {
        var f = clerkWorkflow();
        Long left = clerkRow(f, "left", false);
        Long right = clerkRow(f, "right", false);
        Long kept = clerkRow(f, "kept", true);
        var other = tasks.saveAndFlush(WorkProcessTask.builder().factoryId("WIP1124-OTHER")
                .productionBatchId(f.workflowBatchId()).workflowInstanceId(f.event().workflowInstanceId())
                .workflowNodeId(f.event().workflowNodeId()).workProcessId("PG-CUT").processOrder(1)
                .productTypeId("FG-1").actualQuantity(new BigDecimal("7"))
                .status(WorkProcessTask.Status.COMPLETED).build());
        progress.stamp(f.event());
        assertActual(f, "2.4", WorkProcessTask.Status.COMPLETED);
        Long leftLog = reversalService.submitReversal(F, left, OPERATOR, "left").getId();
        Long rightLog = reversalService.submitReversal(F, right, OPERATOR, "right").getId();

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            var ready = new CountDownLatch(2);
            var go = new CountDownLatch(1);
            Future<Void> first = pool.submit(approval(leftLog, ready, go));
            Future<Void> second = pool.submit(approval(rightLog, ready, go));
            try (Connection lock = dataSource.getConnection();
                 PreparedStatement statement = lock.prepareStatement(
                         "select id from production_plans where factory_id=? and id=? for update")) {
                lock.setAutoCommit(false);
                statement.setString(1, F);
                statement.setString(2, f.planId());
                assertThat(statement.executeQuery().next()).isTrue();
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                awaitLockWaiters(2);
                lock.commit();
            }
            first.get(30, TimeUnit.SECONDS);
            second.get(30, TimeUnit.SECONDS);
        }
        assertThat(rows.findByFactoryIdAndBatchId(F, left)).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(F, right)).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(F, kept)).hasSize(1);
        assertActual(f, "0.8", WorkProcessTask.Status.COMPLETED);
        assertThat(tasks.findById(other.getId()).orElseThrow().getActualQuantity()).isEqualByComparingTo("7");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentAppReportSeesTaskStateAndQuantityAfterClerkWithdrawal(boolean keepClerkOutput) throws Exception {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "clerk", false);
        if (keepClerkOutput) {
            clerkRow(f, "kept-a", true);
            clerkRow(f, "kept-b", true);
        }
        progress.stamp(f.event());
        assertActual(f, keepClerkOutput ? "2.4" : "0.8", WorkProcessTask.Status.COMPLETED);
        Long logId = reversalService.submitReversal(F, removed, OPERATOR, "withdraw before app").getId();
        var app = appSegment(f);

        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> reversed;
            Future<Map<String, Object>> posted;
            try (Connection lock = dataSource.getConnection();
                 PreparedStatement statement = lock.prepareStatement(
                         "select id from production_plans where factory_id=? and id=? for update")) {
                lock.setAutoCommit(false);
                statement.setString(1, F);
                statement.setString(2, f.planId());
                assertThat(statement.executeQuery().next()).isTrue();
                reversed = pool.submit(() -> reversalService.approveReversal(F, logId, OPERATOR + 1));
                awaitLockWaiters(1);
                posted = pool.submit(() -> appReporting.submitReport(F, f.workflowBatchId(), OPERATOR, app));
                awaitLockWaiters(2);
                lock.commit();
            }
            reversed.get(30, TimeUnit.SECONDS);
            assertThat(posted.get(30, TimeUnit.SECONDS).get("reportId")).isNotNull();
        }
        assertThat(rows.findByFactoryIdAndBatchId(F, removed)).isEmpty();
        assertThat(reports.findYieldReportsByTask(F, f.taskId())).singleElement()
                .satisfies(report -> assertThat(report.getReportKind()).isEqualTo("SEGMENT"));
        assertActual(f, keepClerkOutput ? "1.6" : null,
                keepClerkOutput ? WorkProcessTask.Status.COMPLETED : WorkProcessTask.Status.IN_PROGRESS);
    }

    @Test
    void appSegmentCommittedBeforeWithdrawalKeepsTaskInProgress() {
        var f = clerkWorkflow();
        Long removed = clerkRow(f, "clerk", false);
        progress.stamp(f.event());
        var log = reversalService.submitReversal(F, removed, OPERATOR, "withdraw after app");
        assertThat(appReporting.submitReport(F, f.workflowBatchId(), OPERATOR, appSegment(f)).get("reportId"))
                .isNotNull();
        assertActual(f, "0.8", WorkProcessTask.Status.COMPLETED);
        reversalService.approveReversal(F, log.getId(), OPERATOR + 1);
        assertActual(f, null, WorkProcessTask.Status.IN_PROGRESS);
    }

    private static YieldReportRequest appSegment(ClerkWorkflow f) {
        var app = new YieldReportRequest();
        app.setWorkProcessTaskId(f.taskId());
        app.setReportKind("SEGMENT");
        app.setBusinessDate(LocalDate.now());
        app.setWorkerCount(1);
        app.setWorkMinutes(10);
        return app;
    }

    private Callable<Void> approval(Long logId, CountDownLatch ready, CountDownLatch go) {
        return () -> {
            ready.countDown();
            if (!go.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Concurrent approvals did not start");
            }
            reversalService.approveReversal(F, logId, OPERATOR + 1);
            return null;
        };
    }

    private record ClerkWorkflow(String planId, Long workflowBatchId, Long taskId,
                                 WorkflowTaskProgressRequestedEvent event) {}

    private ClerkWorkflow clerkWorkflow() {
        var plan = new ProductionPlan();
        plan.setId(UUID.randomUUID().toString());
        plan.setFactoryId(F);
        plan.setPlanNumber("CLERK-" + plan.getId().substring(0, 8));
        plan.setProductTypeId("FG-1");
        plan.setPlannedQuantity(new BigDecimal("10"));
        plan.setPlannedUnit("kg");
        plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
        plan.setCreatedBy(OPERATOR);
        plans.saveAndFlush(plan);
        Long batchId = newClerkBatch(plan.getId(), "10");
        jdbc.update("update production_batches set workflow_selection_mode='WORKFLOW', "
                + "selected_workflow_id=19, selected_workflow_version=1 where id=?", batchId);
        var instance = instances.save(ProductionWorkflowInstance.create(F, batchId, "FG-1", 19L, 1,
                "[]", "[]", LocalDateTime.now()));
        var task = tasks.saveAndFlush(WorkProcessTask.builder().factoryId(F).productionBatchId(batchId)
                .workflowInstanceId(instance.getId()).workflowNodeId("cut").workProcessId("PG-CUT")
                .processOrder(1).productTypeId("FG-1").plannedUnit("kg")
                .plannedQuantity(new BigDecimal("10")).assignedTo(OPERATOR).build());
        outputPort(task);
        return new ClerkWorkflow(plan.getId(), batchId, task.getId(), new WorkflowTaskProgressRequestedEvent(
                F, plan.getId(), instance.getId(), "cut", 1, new BigDecimal("0.8"), "main", true));
    }

    private void outputPort(WorkProcessTask task) {
        ports.saveAndFlush(workflowPort(task));
    }

    private WorkflowTaskPort workflowPort(WorkProcessTask task) {
        var port = new WorkflowTaskPort();
        port.setFactoryId(F);
        port.setWorkflowInstanceId(task.getWorkflowInstanceId());
        port.setTaskId(task.getId());
        port.setWorkflowPortId("main");
        port.setDirection(WorkflowTaskPort.Direction.OUTPUT);
        port.setOrdinal(0);
        port.setMaterialNodeId("m:output");
        port.setMaterialKind("SEMI_FINISHED");
        port.setSkuId("FG-1");
        port.setUnit("kg");
        port.setUnitCode("kg");
        return port;
    }

    private Long clerkRow(ClerkWorkflow f, String key, boolean quick) {
        return clerkRow(f, key, quick, null);
    }

    private Long newClerkBatch(String planId, String quantity) {
        var batch = new ProductionBatch();
        batch.setFactoryId(F);
        batch.setProductionPlanId(planId);
        batch.setBatchNumber(UUID.randomUUID().toString());
        batch.setProductTypeId("FG-1");
        batch.setQuantity(new BigDecimal(quantity));
        batch.setUnit("kg");
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
        return batches.saveAndFlush(batch).getId();
    }

    private Long clerkRow(ClerkWorkflow f, String key, boolean quick, String group) {
        Long batchId = newClerkBatch(f.planId(), "0.8");
        var report = new ProductionReport();
        report.setFactoryId(F);
        report.setWorkerId(OPERATOR);
        report.setReportType("YIELD");
        report.setReportDate(LocalDate.now());
        report.setBatchId(batchId);
        report.setProcessOrder(1);
        report.setProductTypeId("FG-1");
        report.setOutputQuantity(new BigDecimal("0.8"));
        report.setApprovalStatus("APPROVED");
        if (!quick) {
            report.setCreatedAt(LocalDateTime.now().minusHours(2));
        }
        reports.saveAndFlush(report);
        saveClerkRow(f, key, batchId, "0.8", "main", ProcessSheetRow.SUBMISSION_SUBMITTED, group);
        return batchId;
    }

    private void saveClerkRow(ClerkWorkflow f, String key, Long batchId, String qty, String port, String submission) {
        saveClerkRow(f, key, batchId, qty, port, submission, null);
    }

    private void saveClerkRow(ClerkWorkflow f, String key, Long batchId, String qty, String port,
                              String submission, String group) {
        var row = new ProcessSheetRow();
        row.setFactoryId(F);
        row.setPlanId(f.planId());
        row.setProcessCode("step1");
        row.setProcessOrder(1);
        row.setClientRowId(key);
        row.setBatchId(batchId);
        row.setSubmissionStatus(submission);
        String membership = group == null ? "" : ",\"multiOutputMember\":true,\"multiOutputBaseRowId\":\"" + group + "\"";
        row.setRowPayload("{\"outputQuantity\":" + qty + ",\"unit\":\"kg\",\"workflowPortId\":\"" + port + "\""
                + membership + "}");
        rows.saveAndFlush(row);
    }

    private void clerkPoolOutput(ClerkWorkflow f, String anchor, String sku, String key, String qty, String cost) {
        var row = new ProcessSheetRow();
        row.setFactoryId(F);
        row.setPlanId(f.planId());
        row.setProcessCode("step1");
        row.setProcessOrder(1);
        row.setClientRowId(key);
        row.setBatchNumber(anchor);
        row.setRowStatus(ProcessSheetRow.STATUS_SAVED_SFI);
        row.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        row.setRowPayload("{\"outputQuantity\":" + qty + ",\"unit\":\"kg\",\"productTypeId\":\"" + sku
                + "\",\"multiOutputMember\":true,\"multiOutputBaseRowId\":\"" + key.substring(0, key.lastIndexOf('#'))
                + "\",\"workflowPortId\":\"rework\",\"costAllocationBasis\":\"MASS\","
                + "\"allocatedCost\":" + cost + "}");
        BigDecimal quantity = new BigDecimal(qty);
        wip.postClerkOutput(F, anchor, sku, quantity, "kg",
                new BigDecimal(cost).divide(quantity, 4, RoundingMode.HALF_UP), null, 1, true,
                WipInventoryService.clerkHoldRef(f.planId(), row.getProcessCode(), key));
        rows.saveAndFlush(row);
    }

    private void assertActual(ClerkWorkflow f, String expected, WorkProcessTask.Status status) {
        var task = tasks.findByFactoryIdAndId(F, f.taskId()).orElseThrow();
        if (expected == null) {
            assertThat(task.getActualQuantity()).isNull();
        } else {
            assertThat(task.getActualQuantity()).isEqualByComparingTo(expected);
        }
        assertThat(task.getStatus()).isEqualTo(status);
    }

    private Fixture issuedAndReported(String reportedKg) {
        Fixture f = issued(false);
        appReport(f, reportedKg);
        return f;
    }

    /** 领料 100 已搬到生产仓 (ISSUED); byStock = 存货生产计划 (走小结)。 */
    private Fixture issued(boolean byStock) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return tx.execute(state -> {
            ProductionPlan plan = new ProductionPlan();
            plan.setId("PLAN-C1-" + suffix);
            plan.setFactoryId(F);
            plan.setPlanNumber("C1-" + suffix);
            plan.setProductTypeId("FG-1");
            plan.setPlannedQuantity(new BigDecimal("100"));
            plan.setPlannedUnit("kg");
            plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
            plan.setCreatedBy(OPERATOR);
            if (byStock) {
                plan.setSourceType(PlanSourceType.SAFETY_STOCK);
            }
            plans.save(plan);

            ProductionBatch batch = new ProductionBatch();
            batch.setFactoryId(F);
            batch.setBatchNumber("PB-C1-" + suffix);
            batch.setProductTypeId("FG-1");
            batch.setQuantity(new BigDecimal("100"));
            batch.setUnit("kg");
            batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
            batch.setProductionPlanId(plan.getId());
            batch.setBatchType("REGULAR");
            batch = batches.save(batch);

            // 原料仓源批次: 收货 100, 确认领料时整批搬去生产仓 (已用 100)
            MaterialBatch source = materialBatch("SRC-" + suffix, RAW_WH, "100", "100", MaterialBatchStatus.DEPLETED);
            materialBatches.save(source);

            FactoryMaterialRequisition mr = new FactoryMaterialRequisition();
            mr.setFactoryId(F);
            mr.setRequisitionNo("MR-C1-" + suffix);
            mr.setProductionPlanId(plan.getId());
            mr.setSourceWarehouseId(RAW_WH);
            mr.setTargetWarehouseId(WORKSHOP_WH);
            mr.setStatus(FactoryMaterialRequisition.Status.ISSUED);
            mr.setRequestedBy(OPERATOR);
            mr = requisitions.save(mr);

            // 生产仓新批次 (与 relocatePickedMaterialToWorkshop 写的字段一致)
            MaterialBatch workshop = materialBatch("SRC-" + suffix + "-WKS", WORKSHOP_WH, "100", "0",
                    MaterialBatchStatus.AVAILABLE);
            workshop.setSourceDocType("MATERIAL_REQUISITION");
            workshop.setSourceDocId(mr.getId());
            materialBatches.save(workshop);

            FactoryMaterialRequisitionItem item = new FactoryMaterialRequisitionItem();
            item.setRequisition(mr);
            item.setMaterialTypeId("MT-1");
            item.setMaterialName("牛肉");
            item.setRequiredQty(new BigDecimal("100"));
            item.setPickedQty(new BigDecimal("100"));
            item.setIssuedQty(new BigDecimal("100"));
            item.setUnit("kg");
            Map<String, Object> row = new HashMap<>();
            row.put("batchId", source.getId());
            row.put("batchNo", source.getBatchNumber());
            row.put("qty", new BigDecimal("100"));
            row.put("workshopBatchId", workshop.getId());
            item.setBatchNumbers(new ArrayList<>(List.of(row)));
            mr.getItems().add(item);
            mr = requisitions.save(mr);

            return new Fixture(plan.getId(), batch.getId(), mr.getId(), mr.getItems().get(0).getId(),
                    source.getId(), workshop.getId());
        });
    }

    /** App 报工: 报工行与生产仓占用同一事务 (真实占用服务)。 */
    private void appReport(Fixture f, String reportedKg) {
        tx.executeWithoutResult(state -> {
            ProductionReport report = new ProductionReport();
            report.setFactoryId(F);
            report.setWorkerId(OPERATOR);
            report.setReportType("YIELD");
            report.setReportDate(LocalDate.now());
            report.setBatchId(f.batchId());
            report.setProcessOrder(1);
            report.setProductTypeId("FG-1");
            report.setOutputQuantity(new BigDecimal(reportedKg));
            report.setApprovalStatus("APPROVED");
            Map<String, Object> ref = new HashMap<>();
            ref.put("materialBatchId", f.workshopBatchId());
            ref.put("quantity", new BigDecimal(reportedKg));
            ref.put("unit", "kg");
            report.setMaterialBatchRefs(new ArrayList<>(List.of(ref)));
            ProductionReport saved = reports.save(report);
            reservations.reserveForReport(F, saved);
        });
    }

    private MaterialBatch materialBatch(String batchNumber, String warehouseId, String receipt, String used,
                                        MaterialBatchStatus status) {
        MaterialBatch b = new MaterialBatch();
        b.setId(UUID.randomUUID().toString());
        b.setFactoryId(F);
        b.setBatchNumber(batchNumber);
        b.setMaterialTypeId("MT-1");
        b.setReceiptQuantity(new BigDecimal(receipt));
        b.setUsedQuantity(new BigDecimal(used));
        b.setReservedQuantity(BigDecimal.ZERO);
        b.setQuantityUnit("kg");
        b.setUnitPrice(new BigDecimal("10.00"));
        b.setReceiptDate(LocalDate.now());
        b.setExpireDate(LocalDate.now().plusDays(30));
        b.setOwnership(InventoryOwnership.COMPANY_OWNED);
        b.setWarehouseId(warehouseId);
        b.setStatus(status);
        b.setCreatedBy(OPERATOR);
        return b;
    }

    private void close(Fixture f) {
        requisitionService.close(F, f.requisitionId(), OPERATOR);
    }

    private void reverse(Fixture f) {
        ReportReversalLog log = reversalService.submitReversal(F, f.batchId(), OPERATOR, "改报工");
        if (log.getStatus() != ReportReversalLog.ReversalStatus.DONE) {
            reversalService.executeReversal(log.getId(), F);
        }
    }

    // ---------- 读数 (全部按真库现值) ----------

    private Map<String, Object> batchRow(String id) {
        return jdbc.queryForMap("select receipt_quantity, used_quantity, reserved_quantity, status "
                + "from material_batches where id = ?", id);
    }

    private BigDecimal available(String id) {
        Map<String, Object> r = batchRow(id);
        return ((BigDecimal) r.get("receipt_quantity")).subtract((BigDecimal) r.get("used_quantity"))
                .subtract((BigDecimal) r.get("reserved_quantity"));
    }

    private BigDecimal returnLedger(Fixture f) {
        return jdbc.queryForObject("select coalesce(sum(-quantity), 0) from material_consumptions "
                + "where batch_id = ? and source_type = 'MATERIAL_RETURN' and deleted_at is null",
                BigDecimal.class, f.sourceBatchId());
    }

    private BigDecimal productionReturnOrders(Fixture f) {
        return jdbc.queryForObject("select coalesce(sum(return_quantity), 0) from production_material_returns "
                + "where requisition_id = ? and material_batch_id = ?",
                BigDecimal.class, f.requisitionId(), f.sourceBatchId());
    }

    private int reversalReturnRows(Fixture f) {
        return jdbc.queryForObject("select count(*) from material_consumptions where batch_id = ? "
                + "and source_type = 'MATERIAL_RETURN' and notes like '%reason=report-reversal:%'",
                Integer.class, f.sourceBatchId());
    }

    private Map<String, Object> itemRow(Fixture f) {
        return jdbc.queryForMap("select consumed_qty, returned_qty from factory_material_requisition_items "
                + "where id = ?", f.itemId());
    }

    /**
     * 账能对平: 原料仓源批次现存 = 退料流水合计 = 生产退料单合计; 源批次 + 生产仓 (可用 + 占用) = 100。
     * 不论关单、撤回谁先谁后、有没有并发, 都必须成立 —— 重复退料会让第一条等式右边多出来 / 源批次已用量下溢。
     */
    private void assertLedgerBalanced(Fixture f, String step) {
        BigDecimal sourceAvailable = available(f.sourceBatchId());
        Map<String, Object> wks = batchRow(f.workshopBatchId());
        BigDecimal wksAvailable = available(f.workshopBatchId());
        assertThat(sourceAvailable).as(step + ": 原料仓现存 = 退料流水").isEqualByComparingTo(returnLedger(f));
        assertThat(sourceAvailable).as(step + ": 原料仓现存 = 生产退料单").isEqualByComparingTo(productionReturnOrders(f));
        assertThat(sourceAvailable.add(wksAvailable).add((BigDecimal) wks.get("reserved_quantity")))
                .as(step + ": 原料仓 + 生产仓 (可用 + 占用) = 领料 100").isEqualByComparingTo("100");
    }

    // ---------- 1. 复现 C1: 领料 → 报工 → 关单 → 撤回 ----------

    @Test
    void closeThenReverse_returnsReleasedQuantityToRawWarehouseWithReturnLedger() {
        Fixture f = issuedAndReported("30");
        assertThat(batchRow(f.workshopBatchId()).get("reserved_quantity")).as("报工占了 30")
                .satisfies(v -> assertThat((BigDecimal) v).isEqualByComparingTo("30"));

        close(f);
        assertThat(available(f.sourceBatchId())).as("关单按可用 70 退回").isEqualByComparingTo("70");
        assertLedgerBalanced(f, "关单后");

        reverse(f);

        Map<String, Object> wks = batchRow(f.workshopBatchId());
        assertThat(available(f.workshopBatchId())).as("生产仓批次不留余量").isEqualByComparingTo("0");
        assertThat((BigDecimal) wks.get("reserved_quantity")).as("占用已放").isEqualByComparingTo("0");
        assertThat(wks.get("status")).as("生产仓批次已用完").isEqualTo(MaterialBatchStatus.DEPLETED.name());
        assertThat(available(f.sourceBatchId())).as("原料仓收回全部 100").isEqualByComparingTo("100");
        assertThat(batchRow(f.sourceBatchId()).get("status")).as("原料仓批次重新可用")
                .isEqualTo(MaterialBatchStatus.AVAILABLE.name());
        assertThat(reversalReturnRows(f)).as("撤回补了一笔退料流水").isEqualTo(1);
        assertLedgerBalanced(f, "撤回后");
        Map<String, Object> item = itemRow(f);
        assertThat((BigDecimal) item.get("consumed_qty")).as("领料行实用归 0").isEqualByComparingTo("0");
        assertThat((BigDecimal) item.get("returned_qty")).as("领料行退回 100").isEqualByComparingTo("100");
    }

    // ---------- 2. 阴性对照: 领料单没关, 撤回仍把料放回生产仓 ----------

    @Test
    void reverseBeforeClose_keepsMaterialInWorkshopAndCloseReturnsItLater() {
        Fixture f = issuedAndReported("30");

        reverse(f);

        Map<String, Object> wks = batchRow(f.workshopBatchId());
        assertThat(available(f.workshopBatchId())).as("料回到生产仓").isEqualByComparingTo("100");
        assertThat((BigDecimal) wks.get("reserved_quantity")).isEqualByComparingTo("0");
        assertThat(wks.get("status")).isEqualTo(MaterialBatchStatus.AVAILABLE.name());
        assertThat(available(f.sourceBatchId())).as("原料仓没动").isEqualByComparingTo("0");
        assertThat(returnLedger(f)).as("未关单不写退料流水").isEqualByComparingTo("0");
        assertThat(reversalReturnRows(f)).isZero();

        close(f);
        assertThat(available(f.sourceBatchId())).as("之后关单按生产仓现存退回 100").isEqualByComparingTo("100");
        assertThat(reversalReturnRows(f)).as("退料来自关单, 不是撤回").isZero();
        assertLedgerBalanced(f, "撤回后关单");
    }

    // ---------- 3. 并发: 撤回与关单同时发生, 不重复退料 ----------

    @Test
    void concurrentCloseAndReverse_neverReturnTwice() throws Exception {
        int rounds = 6;
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < rounds; round++) {
                Fixture f = issuedAndReported("30");
                ReportReversalLog pending = reversalService.submitReversal(F, f.batchId(), 99L, "并发撤回");
                // 撤回可能当场完成 (快速通道), 那样就没有并发可测 —— 本测试用别人提交 (99) 走审批, 由我们执行。
                assertThat(pending.getStatus()).as("要的是待执行的撤回").isNotEqualTo(ReportReversalLog.ReversalStatus.DONE);

                // 第三个连接先锁住生产仓批次, 让撤回与关单都堵在同一把锁上, 放开后两者真正抢跑。
                CountDownLatch gateHeld = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                Future<?> gate = pool.submit(() -> {
                    try (Connection c = dataSource.getConnection()) {
                        c.setAutoCommit(false);
                        try (PreparedStatement ps = c.prepareStatement(
                                "select id from material_batches where id = ? for update")) {
                            ps.setString(1, f.workshopBatchId());
                            ps.executeQuery();
                        }
                        gateHeld.countDown();
                        release.await(30, TimeUnit.SECONDS);
                        c.rollback();
                    }
                    return null;
                });
                assertThat(gateHeld.await(30, TimeUnit.SECONDS)).isTrue();

                Callable<Throwable> closeCall = () -> attempt(() -> close(f));
                Callable<Throwable> reverseCall = () -> attempt(() -> reversalService.executeReversal(pending.getId(), F));
                // 先发的那个确实排进锁队列之后再发第二个 ⇒ 放闸后谁先拿到锁是确定的, 两种先后各跑一半
                Future<Throwable> first = pool.submit(round % 2 == 0 ? closeCall : reverseCall);
                awaitLockWaiters(1);
                Future<Throwable> second = pool.submit(round % 2 == 0 ? reverseCall : closeCall);
                awaitLockWaiters(2);
                release.countDown();
                gate.get(30, TimeUnit.SECONDS);
                Throwable e1 = first.get(60, TimeUnit.SECONDS);
                Throwable e2 = second.get(60, TimeUnit.SECONDS);

                String step = "第 " + round + " 轮";
                assertThat(e1).as(step + " 先发的不应失败").isNull();
                assertThat(e2).as(step + " 后发的不应失败").isNull();
                assertThat(available(f.sourceBatchId())).as(step + " 原料仓恰好收回 100").isEqualByComparingTo("100");
                assertThat(available(f.workshopBatchId())).as(step + " 生产仓归零").isEqualByComparingTo("0");
                assertThat((BigDecimal) batchRow(f.workshopBatchId()).get("reserved_quantity")).isEqualByComparingTo("0");
                assertLedgerBalanced(f, step);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // =====================================================================================
    // C2 (Steve 2026-11-10 裁定 B): 存货生产 领料 → 报工 → 小结 → 关单 → 撤销小结 → 撤回报工
    //   以前撤销小结在关单后 409 INTERIM_REVERSE_REQUISITION_CLOSED, 撤回报工又要求先撤销小结 ⇒ 死路。
    //   现在撤销小结照常还回生产仓, 落在已关单领料单上的那部分直接退回原料仓并留退料流水。
    // =====================================================================================

    /** 存货生产: 成品道录入行 + 报工写的未结原料消耗 (生产仓批次, 小结时才扣)。 */
    private Fixture byStockIssuedAndReported(String reportedKg) {
        Fixture f = issued(true);
        tx.executeWithoutResult(state -> {
            ProductionBatch fin = batches.findById(f.batchId()).orElseThrow();
            rows.save(finishedRow(f.planId(), fin));
            MaterialConsumption mc = new MaterialConsumption();
            mc.setFactoryId(F);
            mc.setProductionPlanId(f.planId());
            mc.setProductionBatchId(f.batchId());
            mc.setBatchId(f.workshopBatchId());
            mc.setQuantity(new BigDecimal(reportedKg));
            mc.setUnitPrice(new BigDecimal("10.00"));
            mc.setTotalCost(new BigDecimal(reportedKg).multiply(new BigDecimal("10.00")));
            mc.setConsumptionTime(LocalDateTime.now());
            mc.setConsumedAt(LocalDateTime.now());
            mc.setRecordedBy(OPERATOR);
            mc.setMaterialTypeId("MT-1");
            mc.setSourceType("RAW_MATERIAL");
            consumptions.save(mc);
        });
        return f;
    }

    private static ProcessSheetRow finishedRow(String planId, ProductionBatch batch) {
        ProcessSheetRowRequest req = new ProcessSheetRowRequest();
        req.setClientRowId("c2-" + batch.getId());
        req.setProcessCode("step1");
        req.setProcessOrder(1);
        req.setProductTypeId("FG-1");
        req.setFinished(true);
        req.setOutputQuantity(new BigDecimal("30"));
        req.setUnit("kg");
        req.setUpstreamSources(new ArrayList<>());
        ProcessSheetRow row = new ProcessSheetRow();
        row.setFactoryId(F);
        row.setPlanId(planId);
        row.setProcessCode("step1");
        row.setProcessOrder(1);
        row.setClientRowId(req.getClientRowId());
        row.setBatchId(batch.getId());
        row.setBatchNumber(batch.getBatchNumber());
        row.setRowStatus("SAVED");
        row.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        try {
            row.setRowPayload(JSON.writeValueAsString(req));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return row;
    }

    private int liveUnsettledConsumptions(Fixture f) {
        return jdbc.queryForObject("select count(*) from material_consumptions where batch_id = ? "
                + "and interim_settled_at is null and quantity > 0 and deleted_at is null",
                Integer.class, f.workshopBatchId());
    }

    private int liveFinishedGoods(Fixture f) {
        return jdbc.queryForObject("select count(*) from finished_goods_batches where production_plan_id = ? "
                + "and status = 'AVAILABLE' and deleted_at is null", Integer.class, f.planId());
    }

    private int interimReturnRows(Fixture f) {
        return jdbc.queryForObject("select count(*) from material_consumptions where batch_id = ? "
                + "and source_type = 'MATERIAL_RETURN' and notes like '%reason=interim-reverse:%'",
                Integer.class, f.sourceBatchId());
    }

    private String requisitionStatus(Fixture f) {
        return jdbc.queryForObject("select status from factory_material_requisitions where id = ?",
                String.class, f.requisitionId());
    }

    @Test
    void byStock_settleCloseUndoReverse_returnsToRawWarehouseWithoutPhantomStock() {
        Fixture f = byStockIssuedAndReported("30");
        interimSettle.interimSettle(F, f.planId(), OPERATOR);
        assertThat(available(f.workshopBatchId())).as("小结扣了生产仓 30").isEqualByComparingTo("70");
        assertThat(liveFinishedGoods(f)).as("小结建了成品批").isEqualTo(1);

        close(f);
        assertThat(available(f.sourceBatchId())).as("关单退回 70").isEqualByComparingTo("70");
        assertThat(available(f.workshopBatchId())).as("关单把生产仓划平").isEqualByComparingTo("0");

        Map<String, Object> undo = undoInterim.reverseInterimSettle(F, f.planId(), null, OPERATOR);

        assertThat((BigDecimal) undo.get("returnedToRawWarehouse")).as("撤销小结: 30 退回原料仓")
                .isEqualByComparingTo("30");
        assertThat(available(f.workshopBatchId())).as("生产仓批次不出现幻库存").isEqualByComparingTo("0");
        assertThat(batchRow(f.workshopBatchId()).get("status")).isEqualTo(MaterialBatchStatus.DEPLETED.name());
        assertThat(available(f.sourceBatchId())).as("原料仓收回全部 100").isEqualByComparingTo("100");
        assertThat(interimReturnRows(f)).as("撤销小结补了一笔退料流水").isEqualTo(1);
        assertThat(liveFinishedGoods(f)).as("小结建的成品撤掉").isZero();
        assertLedgerBalanced(f, "撤销小结后");
        Map<String, Object> item = itemRow(f);
        assertThat((BigDecimal) item.get("consumed_qty")).as("领料行实用归 0").isEqualByComparingTo("0");
        assertThat((BigDecimal) item.get("returned_qty")).isEqualByComparingTo("100");

        ReportReversalLog log = reversalService.submitReversal(F, f.batchId(), OPERATOR, "报工错了");
        if (log.getStatus() != ReportReversalLog.ReversalStatus.DONE) {
            reversalService.executeReversal(log.getId(), F);
        }
        assertThat(liveUnsettledConsumptions(f)).as("撤回报工清掉这次报工的原料用量").isZero();
        assertThat(jdbc.queryForObject("select count(*) from process_sheet_rows where plan_id = ? "
                + "and deleted_at is null", Integer.class, f.planId())).as("录入行撤掉").isZero();
        assertThat(available(f.workshopBatchId())).as("撤回后生产仓仍是 0").isEqualByComparingTo("0");
        assertThat(available(f.sourceBatchId())).as("撤回后原料仓仍是 100, 不重复退").isEqualByComparingTo("100");
        assertLedgerBalanced(f, "撤回报工后");
    }

    /**
     * 审查 #1: 关单后撤销小结, 消耗行变回未结、仍指着已划平的生产仓批次。再小结不能撞「批次可用不足」卡死,
     * 要被认出来并指向「撤回对应报工」; 撤回之后账平, 再小结无事可做。
     */
    @Test
    void byStock_resettleAfterUndoOnClosedRequisition_isRefusedUntilReportReversed() {
        Fixture f = byStockIssuedAndReported("30");
        interimSettle.interimSettle(F, f.planId(), OPERATOR);
        close(f);
        undoInterim.reverseInterimSettle(F, f.planId(), null, OPERATOR);
        String before = jdbc.queryForObject("select concat_ws('|', used_quantity, reserved_quantity, status) "
                + "from material_batches where id = ?", String.class, f.workshopBatchId());

        Throwable refused = attempt(() -> interimSettle.interimSettle(F, f.planId(), OPERATOR));

        assertThat(refused).as("再小结被拦").isInstanceOf(BusinessException.class);
        BusinessException e = (BusinessException) refused;
        assertThat(e.getErrorCode()).as("不是「批次可用不足」, 是认出了已关单")
                .isEqualTo("INTERIM_SETTLE_REQUISITION_CLOSED");
        assertThat(e.getActionHint()).as("提示写清下一步").contains("撤回对应报工")
                .contains(String.valueOf(f.batchId()));
        assertThat(jdbc.queryForObject("select concat_ws('|', used_quantity, reserved_quantity, status) "
                + "from material_batches where id = ?", String.class, f.workshopBatchId()))
                .as("被拦时生产仓批次一行没动").isEqualTo(before);
        assertThat(liveUnsettledConsumptions(f)).as("被拦时消耗仍是未结").isEqualTo(1);

        ReportReversalLog log = reversalService.submitReversal(F, f.batchId(), OPERATOR, "报工错了");
        if (log.getStatus() != ReportReversalLog.ReversalStatus.DONE) {
            reversalService.executeReversal(log.getId(), F);
        }
        assertThat(jdbc.queryForObject("select status from report_reversal_logs where id = ?", String.class,
                log.getId())).as("撤回报工成功").isEqualTo("DONE");
        assertThat(liveUnsettledConsumptions(f)).isZero();
        assertThat(available(f.sourceBatchId())).as("原料仓仍是 100").isEqualByComparingTo("100");
        assertThat(available(f.workshopBatchId())).isEqualByComparingTo("0");
        assertLedgerBalanced(f, "撤回报工后");
    }

    @Test
    void byStock_undoBeforeClose_keepsMaterialInWorkshop() {
        Fixture f = byStockIssuedAndReported("30");
        interimSettle.interimSettle(F, f.planId(), OPERATOR);

        Map<String, Object> undo = undoInterim.reverseInterimSettle(F, f.planId(), null, OPERATOR);

        assertThat((BigDecimal) undo.get("returnedToRawWarehouse")).as("未关单: 不退原料仓").isEqualByComparingTo("0");
        assertThat(available(f.workshopBatchId())).as("料回到生产仓").isEqualByComparingTo("100");
        assertThat(available(f.sourceBatchId())).isEqualByComparingTo("0");
        assertThat(returnLedger(f)).isEqualByComparingTo("0");
        assertThat(liveUnsettledConsumptions(f)).as("消耗恢复成未结").isEqualTo(1);

        // 审查 #1 阴性对照: 领料单没关, 再小结照常扣 (新闸只认已关单)
        interimSettle.interimSettle(F, f.planId(), OPERATOR);
        assertThat(available(f.workshopBatchId())).as("再小结照常扣 30").isEqualByComparingTo("70");
        assertThat(liveUnsettledConsumptions(f)).isZero();
    }

    @Test
    void byStock_concurrentUndoAndClose_neverReturnTwiceNorCloseOverUnsettled() throws Exception {
        int rounds = 6;
        int closedFirst = 0;
        int undoneFirst = 0;
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < rounds; round++) {
                Fixture f = byStockIssuedAndReported("30");
                interimSettle.interimSettle(F, f.planId(), OPERATOR);

                CountDownLatch gateHeld = new CountDownLatch(1);
                CountDownLatch release = new CountDownLatch(1);
                Future<?> gate = pool.submit(() -> {
                    try (Connection c = dataSource.getConnection()) {
                        c.setAutoCommit(false);
                        try (PreparedStatement ps = c.prepareStatement(
                                "select id from material_batches where id = ? for update")) {
                            ps.setString(1, f.workshopBatchId());
                            ps.executeQuery();
                        }
                        gateHeld.countDown();
                        release.await(30, TimeUnit.SECONDS);
                        c.rollback();
                    }
                    return null;
                });
                assertThat(gateHeld.await(30, TimeUnit.SECONDS)).isTrue();

                Callable<Throwable> closeCall = () -> attempt(() -> close(f));
                Callable<Throwable> undoCall = () -> attempt(
                        () -> undoInterim.reverseInterimSettle(F, f.planId(), null, OPERATOR));
                Future<Throwable> closeResult;
                Future<Throwable> undoResult;
                // 先发的那个确实排进锁队列之后再发第二个 ⇒ 放闸后谁先拿到锁是确定的, 两种先后各跑一半
                if (round % 2 == 0) {
                    closeResult = pool.submit(closeCall);
                    awaitLockWaiters(1);
                    undoResult = pool.submit(undoCall);
                } else {
                    undoResult = pool.submit(undoCall);
                    awaitLockWaiters(1);
                    closeResult = pool.submit(closeCall);
                }
                awaitLockWaiters(2);
                release.countDown();
                gate.get(30, TimeUnit.SECONDS);
                Throwable closeError = closeResult.get(60, TimeUnit.SECONDS);
                Throwable undoError = undoResult.get(60, TimeUnit.SECONDS);

                String step = "第 " + round + " 轮";
                assertThat(undoError).as(step + " 撤销小结总能成功").isNull();
                assertThat(liveFinishedGoods(f)).as(step + " 小结已撤").isZero();
                if (closeError == null) {
                    closedFirst++;
                    // 关单先拿到锁: 退 70; 之后撤销小结把 30 退回原料仓
                    assertThat(requisitionStatus(f)).isEqualTo("CLOSED");
                    assertThat(available(f.sourceBatchId())).as(step + " 原料仓恰好收回 100").isEqualByComparingTo("100");
                    assertThat(available(f.workshopBatchId())).as(step + " 生产仓归零").isEqualByComparingTo("0");
                    // 关单必须是在「已小结」的状态上做的: 退 70, 剩下 30 由撤销小结退回。
                    // ⛔ 若撤销小结先提交、关单却没被防呆拦住, 关单会按生产仓现存把 100 全退掉 (退料流水只有关单那条),
                    //    而那 30 的消耗又变回未结 —— 这正是关单-前-小结 防呆被绕过。
                    assertThat(interimReturnRows(f))
                            .as(step + " 30 必须由撤销小结退回 (不是关单在未结消耗之上一把退 100)")
                            .isEqualTo(1);
                    assertThat(jdbc.queryForObject("select coalesce(sum(-quantity), 0) from material_consumptions "
                            + "where batch_id = ? and source_type = 'MATERIAL_RETURN' and notes not like '%reason=%'",
                            BigDecimal.class, f.sourceBatchId()))
                            .as(step + " 关单只退了 70").isEqualByComparingTo("70");
                } else {
                    undoneFirst++;
                    // 撤销小结先拿到锁: 消耗变回未结, 关单被「先小结」防呆拦下, 什么都没退
                    assertThat(closeError).isInstanceOf(BusinessException.class);
                    assertThat(((BusinessException) closeError).getErrorCode())
                            .isEqualTo("PRODUCTION_REQUISITION_CLOSE_BEFORE_SETTLE");
                    assertThat(requisitionStatus(f)).isEqualTo("ISSUED");
                    assertThat(available(f.sourceBatchId())).isEqualByComparingTo("0");
                    assertThat(available(f.workshopBatchId())).isEqualByComparingTo("100");
                }
                assertLedgerBalanced(f, step);
            }
        } finally {
            pool.shutdownNow();
        }
        System.out.printf("C2 并发读数: 关单先 %d 轮 / 撤销小结先 %d 轮%n", closedFirst, undoneFirst);
        // 两种先后都必须真的发生过, 否则这条测试只量到了一半 (首版就是 6/0)
        assertThat(closedFirst).as("关单先拿到锁的轮数").isPositive();
        assertThat(undoneFirst).as("撤销小结先拿到锁的轮数").isPositive();
    }

    /** 等到至少 n 个会话在行锁上排队 (wait_event_type = 'Lock'), 最多 30 秒。 */
    private void awaitLockWaiters(int n) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            Integer waiting = jdbc.queryForObject("select count(*) from pg_stat_activity "
                    + "where datname = current_database() and wait_event_type = 'Lock'", Integer.class);
            if (waiting != null && waiting >= n) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("30 秒内没有 " + n + " 个会话排到生产仓批次的行锁上");
    }

    private static Throwable attempt(Runnable work) {
        try {
            work.run();
            return null;
        } catch (Throwable t) {
            return t;
        }
    }
}
