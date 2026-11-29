package com.cretas.aims.integration;

import com.cretas.aims.dto.processentry.LaborSegment;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.dto.production.ProductionSettlementRequest;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ReportReversalLog;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.workflow.ProductionWorkflowInstance;
import com.cretas.aims.entity.workflow.WorkflowTaskPort;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.event.listener.WorkflowTaskProgressEventListener;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.workflow.ProductionWorkflowInstanceRepository;
import com.cretas.aims.repository.workflow.WorkflowTaskPortRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.NotificationService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.bom.BomItemSubstituteService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.finance.ReturnedCostSynchronizationService;
import com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.processentry.ProcessSheetService;
import com.cretas.aims.service.processentry.WorkflowTaskProgressWriter;
import com.cretas.aims.service.processentry.impl.ClerkProcessEntryServiceImpl;
import com.cretas.aims.service.processentry.impl.ProcessSheetServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.cretas.aims.service.production.TaskMaterialBatchPickerService;
import com.cretas.aims.service.quality.release.QcInspectionPolicy;
import com.cretas.aims.service.reversal.ReportReversalService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.workflow.WorkflowClerkSheetService;
import com.cretas.aims.service.workflow.WorkflowReportingUnitResolver;
import com.cretas.aims.service.workprocess.WorkProcessTaskService;
import com.cretas.aims.service.yield.CostReconcileService;
import com.cretas.aims.service.yield.YieldCalculationService;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** Exercise the same report materialization, stock and reversal transactions as the Java API. */
@SpringBootTest(classes = ReportReversalMaterializationPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified"
})
// 独占 schema 的大上下文跑完即关, 不留在共用测试 JVM 里占堆。
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ReportReversalMaterializationPostgresContractTest {
    private static final String FACTORY = "B330-PG";
    private static final String OTHER = "B330-OTHER";
    private static final String PRODUCT = "FG-B330";
    private static final String REWORK = "REWORK-B330";
    private static final Long OPERATOR = 7L;
    private static final Long APPROVER = 8L;
    private static final String SCHEMA = "reversal_materialization_" + UUID.randomUUID().toString().replace("-", "");

    @Configuration(proxyBeanMethods = false)
    @Import({ClosedRequisitionReversalReturnPostgresContractTest.Runtime.class,
            ProcessSheetServiceImpl.class, ClerkProcessEntryServiceImpl.class, UnitContractServiceImpl.class,
            WorkflowTaskProgressEventListener.class,
            com.cretas.aims.service.scheduling.CancelledPlanScheduleCascade.class,
            com.cretas.aims.service.yield.impl.PendingInterimFeedServiceImpl.class,
            com.cretas.aims.service.inventory.FinishedGoodsReservationLock.class})
    static class Runtime {}

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String endpoint = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        new JdbcTemplate(new DriverManagerDataSource(endpoint, user, password)).execute("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> endpoint + "?currentSchema=" + SCHEMA);
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> password);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @MockBean ProductionPlanMapper planMapper;
    @MockBean SchedulingService schedulingService;
    @MockBean ExcelUtil excelUtil;
    @MockBean InventoryLowStockEventPublisher lowStockEvents;
    @MockBean ProductFamilyResolver familyResolver;
    @MockBean IntermediateOwnershipGuard ownershipGuard;
    @MockBean WorkProcessTaskService workProcessTaskService;
    @MockBean ProcessSecretLlmCostScope processSecretLlmCostScope;
    @MockBean ProductionCostConsistency productionCostConsistency;
    @MockBean ReturnedCostSynchronizationService returnedCostSynchronizationService;
    @MockBean NotificationService notificationService;
    @MockBean PermissionService permissionService;
    @MockBean UserRepository userRepository;
    @MockBean WarehouseResolver warehouseResolver;
    @MockBean CcpMonitoringService ccpMonitoringService;
    @MockBean BomItemSubstituteService bomItemSubstituteService;
    @MockBean WorkflowReportingUnitResolver reportingUnitResolver;
    @MockBean YieldCalculationService yieldCalculationService;
    @MockBean CostReconcileService costReconcileService;
    @MockBean ProcessingService processingService;
    @MockBean TaskMaterialBatchPickerService taskMaterialBatchPickerService;
    @MockBean QcInspectionPolicy qcInspectionPolicy;
    @MockBean com.cretas.aims.service.quality.QualityDefectItemService defectItemService;

    static final String APPLICATION_HISTORY_MIGRATION =
            "db/flyway/V20261126_01__report_reversal_application_history.sql";
    static final String REPORT_QUANTITY_MIGRATION =
            "db/flyway/V20261130_01__production_report_process_quantity_precision.sql";
    private static final long LEGACY_QUANTITY_BATCH = -774L;

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ProductionPlanRepository plans;
    @Autowired ProductionBatchRepository batches;
    @Autowired ProductionReportRepository reports;
    @Autowired ProcessSheetRowRepository rows;
    @Autowired SemiFinishedInventoryRepository semi;
    @Autowired ProductionWorkflowInstanceRepository instances;
    @Autowired WorkProcessTaskRepository tasks;
    @Autowired WorkflowTaskPortRepository ports;
    @Autowired ProcessSheetService sheet;
    @Autowired ProductionPlanService planService;
    @Autowired ReportReversalService reversals;
    @Autowired WorkflowTaskProgressWriter progress;
    @Autowired WorkflowClerkSheetService clerkSheetConfig;
    @Autowired WipInventoryService wip;

    @BeforeAll
    static void initializeFixtures(@Autowired JdbcTemplate jdbc, @Autowired ProductTypeRepository products) {
        assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
        // Allow independent factory/product fixtures, retaining the production uniqueness checks.
        jdbc.execute("DO $$ DECLARE f record; BEGIN "
                + "FOR f IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = current_schema()::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', f.t, f.conname); END LOOP; END $$");
        // Hibernate cannot generate the partial index. Apply the exact migration over the
        // legacy uniqueness shape, including one legacy DONE and one legacy PENDING row.
        jdbc.execute("ALTER TABLE report_reversal_logs DROP COLUMN cancelled_at, DROP COLUMN cancelled_by, "
                + "ADD CONSTRAINT uq_reversal_batch UNIQUE (batch_id, reversal_scope)");
        jdbc.update("""
                INSERT INTO report_reversal_logs(factory_id, batch_id, reversal_scope, submitted_by, status,
                                                 self_approved, created_at, updated_at)
                VALUES (?, -1, 'WHOLE_ORDER', ?, 'DONE', false, now(), now()),
                       (?, -2, 'WHOLE_ORDER', ?, 'PENDING', false, now(), now())
                """, FACTORY, OPERATOR, FACTORY, OPERATOR);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM (
                    SELECT batch_id, reversal_scope FROM report_reversal_logs
                    WHERE deleted_at IS NULL AND status IN ('PENDING', 'APPROVED')
                    GROUP BY batch_id, reversal_scope HAVING count(*) > 1
                ) duplicate_active_keys
                """, Integer.class)).isZero();
        new ResourceDatabasePopulator(new ClassPathResource(APPLICATION_HISTORY_MIGRATION))
                .execute(java.util.Objects.requireNonNull(jdbc.getDataSource()));
        assertThat(jdbc.queryForList("SELECT status FROM report_reversal_logs WHERE batch_id < 0 ORDER BY batch_id",
                String.class)).containsExactly("PENDING", "DONE");
        jdbc.execute("""
                ALTER TABLE production_reports
                    DROP COLUMN clerk_quantity_precision,
                    ALTER COLUMN input_quantity TYPE NUMERIC(12,2),
                    ALTER COLUMN output_quantity TYPE NUMERIC(12,2)
                """);
        jdbc.update("""
                INSERT INTO production_reports (factory_id, batch_id, worker_id, report_type, report_mode,
                                                report_date, input_quantity, output_quantity, data_corrected)
                VALUES (?, ?, ?, 'YIELD', 'MODE_1', current_date, 9999999999.99, 1234567890.12, FALSE)
                """, OTHER, LEGACY_QUANTITY_BATCH, OPERATOR);
        var quantityMigration = new ResourceDatabasePopulator(new ClassPathResource(REPORT_QUANTITY_MIGRATION));
        quantityMigration.setSeparator(org.springframework.jdbc.datasource.init.ScriptUtils.EOF_STATEMENT_SEPARATOR);
        quantityMigration.execute(java.util.Objects.requireNonNull(jdbc.getDataSource()));
        for (String id : List.of(PRODUCT, REWORK)) {
            var product = new ProductType();
            product.setId(id);
            product.setFactoryId(FACTORY);
            product.setCode(id);
            product.setName(id);
            product.setUnit("kg");
            products.save(product);
        }
    }

    @BeforeEach
    void dependencies() {
        when(permissionService.hasPermission(any(), anyString())).thenReturn(true);
        when(userRepository.findById(any())).thenReturn(Optional.of(new User()));
        when(warehouseResolver.resolveWorkshopId(any())).thenReturn("B330-WKS");
        when(warehouseResolver.resolveFinishedGoodsId(any())).thenReturn("B330-FG");
        when(ownershipGuard.ofPlanId(any(), any())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(ownershipGuard.ofProductionBatch(any(), any())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(ownershipGuard.ofClerkAnchor(any(), any())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(reportingUnitResolver.resolve(anyString(), anyString(), anyString(), anyString())).thenReturn("kg");
        when(qcInspectionPolicy.finishedGoodsStatusForOutput(any(), any(), any(), any(), any(String[].class)))
                .thenAnswer(invocation -> invocation.getArgument(3));
    }

    @ParameterizedTest
    @CsvSource({"zh-CN,同一张报工同时产出和领用", "en-US,the same report produced and consumed",
            "it-IT,lo stesso rapporto ha prodotto e consumato"})
    void selfFedReworkShowsActionableConflictWithoutReturningStock(String locale, String expectedHint) {
        String plan = plan();
        String anchor = produceRework(plan);
        Long batch = sheet.submitRow(FACTORY, plan, multiOutput("self-feed", anchor, "2"), OPERATOR).getBatchId();
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).hasSize(1);
        Long poolId = semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(FACTORY, anchor).orElseThrow().getId();
        assertThat(semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(FACTORY, anchor).orElseThrow()
                .getConsumedQuantity()).isEqualByComparingTo("2");
        String countLedger = "SELECT count(*) FROM semi_finished_inventory_transactions WHERE semi_finished_id = ?";
        int ledgerEntries = jdbc.queryForObject(countLedger, Integer.class, poolId);

        try (var ignored = RequestLocaleContext.bind(locale)) {
            assertThatThrownBy(() -> reversals.submitReversal(FACTORY, batch, OPERATOR, "self-feed"))
                    .isInstanceOfSatisfying(BusinessException.class, error -> {
                        assertThat(error.getCode()).isEqualTo(409);
                        assertThat(error.getErrorCode()).isEqualTo("DOWNSTREAM_CONSUMED");
                        assertThat(error.getActionHint()).contains(expectedHint);
                    });
        }
        assertThat(semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(FACTORY, anchor).orElseThrow()
                .getConsumedQuantity()).isEqualByComparingTo("2");
        assertThat(jdbc.queryForObject(countLedger, Integer.class, poolId)).isEqualTo(ledgerEntries);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM report_reversal_logs WHERE batch_id = ?",
                Integer.class, batch)).isZero();
    }

    @Test
    void withdrawingAnIndependentConsumerFirstAllowsProducerWithdrawal() {
        String producingPlan = plan();
        String anchor = produceRework(producingPlan);
        Long producer = rows.findByFactoryIdAndPlanId(FACTORY, producingPlan).stream()
                .filter(row -> row.getBatchId() != null).findFirst().orElseThrow().getBatchId();
        var consuming = finished("consumer");
        consuming.setUpstreamSources(List.of(reworkFeed(anchor, "2")));
        Long consumer = sheet.submitRow(FACTORY, plan(), consuming, OPERATOR).getBatchId();
        assertThatThrownBy(() -> reversals.submitReversal(FACTORY, producer, OPERATOR, "try producer first"))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("DOWNSTREAM_CONSUMED");
                    assertThat(error.getActionHint()).contains("下游报工");
                });
        assertThat(withdraw(consumer).getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        assertThat(withdraw(producer).getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        assertThat(semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(FACTORY, anchor).orElseThrow()
                .getAvailableQuantity()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"7", "0.004321"})
    void quantityOnlyProcessRowHasTheSameOutputOnTheYieldLedger(String quantity) {
        String plan = plan();
        var first = finished("quantity-only");
        first.setInputQuantity(new BigDecimal("10.000001"));
        first.setOutputQuantity(new BigDecimal(quantity));
        Long batch = sheet.submitRow(FACTORY, plan, first, OPERATOR).getBatchId();

        BigDecimal rowOutput = jdbc.queryForObject("""
                SELECT (row_payload ->> 'outputQuantity')::numeric FROM process_sheet_rows
                WHERE factory_id = ? AND batch_id = ? AND submission_status = 'SUBMITTED'
                """, BigDecimal.class, FACTORY, batch);
        BigDecimal ledgerOutput = jdbc.queryForObject("""
                SELECT sum(output_quantity) FROM production_reports
                WHERE factory_id = ? AND batch_id = ? AND report_type = 'YIELD' AND deleted_at IS NULL
                """, BigDecimal.class, FACTORY, batch);

        assertThat(rowOutput).isEqualByComparingTo(quantity);
        assertThat(ledgerOutput).as("有效 YIELD 台账产出，应与已提交工序行一致").isEqualByComparingTo(rowOutput);
        assertThat(jdbc.queryForObject("""
                SELECT sum(input_quantity) FROM production_reports
                WHERE factory_id = ? AND batch_id = ? AND report_type = 'YIELD' AND deleted_at IS NULL
                """, BigDecimal.class, FACTORY, batch)).isEqualByComparingTo("10.000001");
    }

    @Test
    void reportPrecisionMigrationKeepsLegacyQuantitiesAndIntegerRange() {
        var legacy = jdbc.queryForMap("""
                SELECT input_quantity, output_quantity FROM production_reports WHERE factory_id = ? AND batch_id = ?
                """, OTHER, LEGACY_QUANTITY_BATCH);
        assertThat((BigDecimal) legacy.get("input_quantity")).isEqualByComparingTo("9999999999.99");
        assertThat((BigDecimal) legacy.get("output_quantity")).isEqualByComparingTo("1234567890.12");
        long ordinaryBatch = LEGACY_QUANTITY_BATCH - 1;
        jdbc.update("""
                INSERT INTO production_reports (factory_id, batch_id, worker_id, report_type, report_mode,
                                                report_date, input_quantity, output_quantity, good_quantity, data_corrected)
                VALUES (?, ?, ?, 'YIELD', 'MODE_1', current_date, 0.004321, 1.2349999, 1.2349999, FALSE)
                """, OTHER, ordinaryBatch, OPERATOR);
        var ordinary = jdbc.queryForMap("""
                SELECT input_quantity, output_quantity, good_quantity, clerk_quantity_precision
                FROM production_reports WHERE factory_id = ? AND batch_id = ?
                """, OTHER, ordinaryBatch);
        assertThat(ordinary.get("clerk_quantity_precision")).isEqualTo(false);
        assertThat((BigDecimal) ordinary.get("input_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) ordinary.get("output_quantity")).isEqualByComparingTo("1.23");
        assertThat((BigDecimal) ordinary.get("good_quantity")).isEqualByComparingTo("1.23");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update("""
                UPDATE production_reports SET output_quantity = 10000000000 WHERE factory_id = ? AND batch_id = ?
                """, OTHER, ordinaryBatch)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    @Test
    void quantityLedgerKeepsApprovalAndIsRemovedAfterApprovedReversal() {
        String plan = plan();
        Long batch = sheet.submitRow(FACTORY, plan, finished("ledger-reversal"), OPERATOR).getBatchId();
        assertThat(reports.findYieldReportsByBatch(FACTORY, batch)).hasSize(1);

        var application = reversals.submitReversal(FACTORY, batch, OPERATOR, "withdraw");
        assertThat(application.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        assertThat(reports.findYieldReportsByBatch(FACTORY, batch)).hasSize(1);
        reversals.approveReversal(FACTORY, application.getId(), APPROVER);
        assertThat(reports.findYieldReportsByBatch(FACTORY, batch)).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).isEmpty();
    }

    @Test
    void settlingPlanVoidsOnlyItsUnstartedSchedules() {
        String plan = plan();
        Long batch = sheet.submitRow(FACTORY, plan, finished("schedule-cleanup"), OPERATOR).getBatchId();
        String day = UUID.randomUUID().toString();
        String direct = UUID.randomUUID().toString();
        String viaBatch = UUID.randomUUID().toString();
        String started = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO scheduling_plans(id, factory_id, plan_date, status, total_batches, total_workers,
                                             created_at, updated_at)
                VALUES (?, ?, ?, 'confirmed', 4, 0, now(), now())
                """, day, FACTORY, LocalDate.now());
        insertSchedule(day, direct, plan, null, "pending", null);
        insertSchedule(day, viaBatch, null, batch, "delayed", null);
        insertSchedule(day, started, plan, null, "in_progress", LocalDateTime.now());
        insertSchedule(day, other, plan(), null, "pending", null);

        settle(plan, "schedule-cleanup");

        assertThat(plans.findById(plan).orElseThrow().getStatus()).isEqualTo(ProductionPlanStatus.COMPLETED);
        assertThat(jdbc.queryForList("SELECT status FROM line_schedules WHERE id IN (?, ?) ORDER BY id",
                String.class, direct, viaBatch)).containsExactly("cancelled", "cancelled");
        assertThat(jdbc.queryForObject("SELECT status FROM line_schedules WHERE id = ?", String.class, started))
                .isEqualTo("in_progress");
        assertThat(jdbc.queryForObject("SELECT status FROM line_schedules WHERE id = ?", String.class, other))
                .isEqualTo("pending");
        assertThat(jdbc.queryForObject("SELECT total_batches FROM scheduling_plans WHERE id = ?", Integer.class, day))
                .isEqualTo(2);
    }

    private void insertSchedule(String day, String id, String plan, Long batch, String status, LocalDateTime start) {
        jdbc.update("""
                INSERT INTO line_schedules(id, plan_id, production_line_id, production_plan_id, batch_id,
                                           status, actual_start_time, assigned_workers, version)
                VALUES (?, ?, 'test-line', ?, ?, ?, ?, 0, 0)
                """, id, day, plan, batch, status, start);
    }

    @Test
    void newMaterializationOnSameBatchReversesOnlyItsOwnStockExactlyOnce() {
        String plan = plan();
        WorkProcessTask runtime = runtime(plan);
        String anchor = produceRework(plan());
        var initialStock = semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(FACTORY, anchor).orElseThrow();
        int initialReversalCount = countReversals(initialStock.getId());
        Long batch = runtime.getProductionBatchId();

        var firstReport = finished("first");
        firstReport.setUpstreamSources(List.of(reworkFeed(anchor, "1")));
        assertThat(sheet.submitRow(FACTORY, plan, firstReport, OPERATOR).getBatchId()).isEqualTo(batch);
        assertThat(tasks.findById(runtime.getId()).orElseThrow().getActualQuantity()).isEqualByComparingTo("7");
        assertStock(anchor, initialStock.getAvailableQuantity().subtract(BigDecimal.ONE), initialReversalCount);
        ReportReversalLog first = withdraw(batch);
        assertThat(tasks.findById(runtime.getId()).orElseThrow().getActualQuantity()).isNull();
        assertThat(first.getRevertedTxnIds()).hasSize(1);
        assertStock(anchor, initialStock.getAvailableQuantity(), initialReversalCount + 1);
        assertThat(reversals.submitReversal(FACTORY, batch, OPERATOR, "retry").getId()).isEqualTo(first.getId());

        var secondReport = finished("second");
        secondReport.setUpstreamSources(List.of(reworkFeed(anchor, "2")));
        assertThat(sheet.submitRow(FACTORY, plan, secondReport, OPERATOR).getBatchId()).isEqualTo(batch);
        assertThat(tasks.findById(runtime.getId()).orElseThrow().getActualQuantity()).isEqualByComparingTo("7");
        assertStock(anchor, initialStock.getAvailableQuantity().subtract(new BigDecimal("2")), initialReversalCount + 1);

        var second = reversals.submitReversal(FACTORY, batch, OPERATOR, "second reversal");
        assertThat(second.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        assertThat(second.getId()).isNotEqualTo(first.getId());
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).hasSize(1);
        reversals.approveReversal(FACTORY, second.getId(), APPROVER);
        assertThat(tasks.findById(runtime.getId()).orElseThrow().getActualQuantity()).isNull();
        assertStock(anchor, initialStock.getAvailableQuantity(), initialReversalCount + 2);
        var replay = reversals.submitReversal(FACTORY, batch, OPERATOR, "second retry");
        assertThat(replay.getId()).isEqualTo(second.getId());
        assertThat(replay.getRevertedTxnIds()).hasSize(1).doesNotContainAnyElementsOf(first.getRevertedTxnIds());
        assertStock(anchor, initialStock.getAvailableQuantity(), initialReversalCount + 2);
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).isEmpty();
        assertThat(jdbc.queryForList("SELECT id FROM report_reversal_logs WHERE batch_id = ? AND status = 'DONE' ORDER BY id",
                Long.class, batch)).containsExactly(first.getId(), second.getId());
    }

    private void assertStock(String anchor, BigDecimal available, int reversalCount) {
        var stock = semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(FACTORY, anchor).orElseThrow();
        assertThat(stock.getAvailableQuantity()).isEqualByComparingTo(available);
        assertThat(countReversals(stock.getId())).isEqualTo(reversalCount);
    }

    private int countReversals(Long stockId) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM semi_finished_inventory_transactions
                WHERE semi_finished_id = ? AND txn_type = 'REVERSE'
                """, Integer.class, stockId);
    }

    @Test
    void onlySubmitterCanCancelPendingAndCancelledHistoryCanBeQueried() {
        Long batch = sheet.submitRow(FACTORY, plan(), finished("cancel"), OPERATOR).getBatchId();
        var first = reversals.submitReversal(FACTORY, batch, OPERATOR, "first");
        assertThat(first.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        assertThatThrownBy(() -> reversals.cancelReversal(OTHER, first.getId(), OPERATOR))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
        assertThatThrownBy(() -> reversals.cancelReversal(FACTORY, first.getId(), APPROVER))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(403);
                    assertThat(error.getErrorCode()).isEqualTo("REVERSAL_CANCEL_NOT_SUBMITTER");
                });
        assertThatThrownBy(() -> reversals.approveReversal(FACTORY, first.getId(), OPERATOR, "legacy override"))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("SELF_APPROVAL_FORBIDDEN"));
        reversals.cancelReversal(FACTORY, first.getId(), OPERATOR);
        assertThat(reversals.listReversals(FACTORY, "CANCELLED"))
                .filteredOn(log -> log.getId().equals(first.getId())).singleElement()
                .satisfies(log -> {
                    assertThat(log.getCancelledBy()).isEqualTo(OPERATOR);
                    assertThat(log.getCancelledAt()).isNotNull();
                    assertThat(log.getApprovedBy()).isNull();
                });
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).hasSize(1);
        assertThatThrownBy(() -> reversals.approveReversal(FACTORY, first.getId(), APPROVER))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("INVALID_STATUS"));
        assertThatThrownBy(() -> reversals.executeReversal(first.getId(), FACTORY))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("INVALID_STATUS"));

        var second = reversals.submitReversal(FACTORY, batch, OPERATOR, "second");
        assertThat(second.getId()).isNotEqualTo(first.getId());
        reversals.approveReversal(FACTORY, second.getId(), APPROVER);
        assertThatThrownBy(() -> reversals.cancelReversal(FACTORY, second.getId(), OPERATOR))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(409);
                    assertThat(error.getErrorCode()).isEqualTo("REVERSAL_CANCEL_INVALID_STATUS");
                });
        assertThat(reversals.submitReversal(FACTORY, batch, OPERATOR, "retry").getId()).isEqualTo(second.getId());
    }

    @Test
    void concurrentSubmissionsAllowExactlyOneActiveApplication() throws Exception {
        Long batch = sheet.submitRow(FACTORY, plan(), finished("race"), OPERATOR).getBatchId();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> trySubmit(batch, ready, start));
            var second = executor.submit(() -> trySubmit(batch, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("PENDING", "ALREADY_PENDING");
        }
        assertThat(jdbc.queryForList("SELECT status FROM report_reversal_logs WHERE batch_id = ?",
                String.class, batch)).containsExactly("PENDING");
    }

    private String trySubmit(Long batch, CountDownLatch ready, CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Worker did not receive start signal");
        }
        try {
            return reversals.submitReversal(FACTORY, batch, OPERATOR, "concurrent submission").getStatus().name();
        } catch (BusinessException error) {
            return error.getErrorCode();
        }
    }

    @Test
    void migrationKeepsLegacyRowsAndEnforcesBothActiveStatuses() {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO report_reversal_logs(factory_id, batch_id, reversal_scope, submitted_by, status,
                                                 self_approved, created_at, updated_at)
                VALUES (?, -2, 'WHOLE_ORDER', ?, 'APPROVED', false, now(), now())
                """, FACTORY, OPERATOR))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_reversal_batch_active");
    }

    @Test
    void completedReplayWaitsForConcurrentFormalReportBeforeCheckingSameBatch() throws Exception {
        String plan = plan();
        var stockPlan = plans.findByIdAndFactoryId(plan, FACTORY).orElseThrow();
        stockPlan.setSourceType(PlanSourceType.SAFETY_STOCK);
        plans.saveAndFlush(stockPlan);
        Long batch = runtime(plan).getProductionBatchId();
        assertThat(sheet.submitRow(FACTORY, plan, finished("before-reversal"), OPERATOR).getBatchId())
                .isEqualTo(batch);
        assertThat(withdraw(batch).getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        String draftKey = "concurrent-replacement";
        sheet.saveDraft(FACTORY, plan, finished(draftKey), OPERATOR);
        var draft = rows.findByFactoryIdAndPlanIdAndClientRowId(FACTORY, plan, draftKey).getFirst();
        assertThat(draft.getBatchId()).isNull();

        var materialized = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        var writerSession = new CompletableFuture<Integer>();
        var replaySession = new CompletableFuture<Integer>();
        try (var executor = Executors.newFixedThreadPool(2)) {
            var reportAgain = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                writerSession.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                Long result = sheet.submitRow(FACTORY, plan, finished(draftKey), OPERATOR).getBatchId();
                materialized.countDown();
                try {
                    if (!allowCommit.await(25, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Concurrent restart did not release the plan transaction");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
                return result;
            }));
            Future<ReportReversalLog> replay;
            try {
                assertThat(materialized.await(10, TimeUnit.SECONDS)).isTrue();
                replay = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                    replaySession.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    return reversals.submitReversal(FACTORY, batch, OPERATOR, "concurrent retry");
                }));
                int replayPid = replaySession.get(10, TimeUnit.SECONDS);
                assertThat(waitsForWriter(replay, replayPid, writerSession.get(10, TimeUnit.SECONDS)))
                        .as("completed replay must wait on the pinned plan row").isTrue();
            } finally {
                allowCommit.countDown();
            }
            assertThat(reportAgain.get(10, TimeUnit.SECONDS)).isEqualTo(batch);
            assertThat(replay.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        }
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch))
                .singleElement().satisfies(row -> assertThat(row.getId()).isEqualTo(draft.getId()));
    }

    private boolean waitsForWriter(Future<?> replay, int replayPid, int writerPid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!replay.isDone() && System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT ? = ANY(pg_blocking_pids(?))",
                    Boolean.class, writerPid, replayPid))) {
                return true;
            }
            Thread.sleep(25);
        }
        return false;
    }

    @Test
    void archivedCarrierReplayReportsPlanDeletedWhileWaitingForItsLock() throws Exception {
        String plan = plan();
        Long batch = sheet.submitRow(FACTORY, plan, finished("archived-plan-race"), OPERATOR).getBatchId();
        var done = withdraw(batch);
        assertThat(batches.findByIdAndFactoryId(batch, FACTORY)).isEmpty();
        // Reproduce a pre-existing residual row left by an older reversal implementation.
        assertThat(jdbc.update("""
                UPDATE process_sheet_rows SET deleted_at=NULL, updated_at=created_at
                WHERE factory_id=? AND batch_id=? AND deleted_at IS NOT NULL
                """, FACTORY, batch)).isEqualTo(1);

        var deletingSession = new CompletableFuture<Integer>();
        var replaySession = new CompletableFuture<Integer>();
        var allowCommit = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var deleting = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                assertThat(jdbc.update("""
                        UPDATE production_plans SET deleted_at=now() WHERE factory_id=? AND id=?
                        """, FACTORY, plan)).isEqualTo(1);
                deletingSession.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                try {
                    assertThat(allowCommit.await(25, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
                return null;
            }));
            Future<ReportReversalLog> replay;
            try {
                int deletingPid = deletingSession.get(10, TimeUnit.SECONDS);
                replay = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                    replaySession.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    return reversals.submitReversal(FACTORY, batch, OPERATOR, "replay after deletion");
                }));
                assertThat(waitsForWriter(replay, replaySession.get(10, TimeUnit.SECONDS), deletingPid)).isTrue();
            } finally {
                allowCommit.countDown();
            }
            deleting.get(10, TimeUnit.SECONDS);
            assertThatThrownBy(() -> replay.get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(BusinessException.class)
                    .satisfies(error -> assertUnavailableReplayPlan((BusinessException) error.getCause(), done));
        }
        for (String locale : List.of("zh-CN", "en-US", "it-IT")) {
            try (var ignored = RequestLocaleContext.bind(locale)) {
                assertThatThrownBy(() -> reversals.submitReversal(FACTORY, batch, OPERATOR, "replay"))
                        .isInstanceOfSatisfying(BusinessException.class, error -> assertUnavailableReplayPlan(error, done));
            }
        }
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT status FROM report_reversal_logs WHERE id=?",
                String.class, done.getId())).isEqualTo("DONE");
    }

    private static void assertUnavailableReplayPlan(BusinessException error, ReportReversalLog done) {
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getErrorCode()).isEqualTo("REVERSAL_REPLAY_PLAN_UNAVAILABLE");
        assertThat(error.getMessage()).isEqualTo(ErrorMessages.text(
                "reportReversal.archivedPlanUnverified", "batch", String.valueOf(done.getBatchId())));
        assertThat(error.getActionHint()).isEqualTo(ErrorMessages.text(
                "reportReversal.archivedPlanUnverifiedHint", "request", String.valueOf(done.getId())));
    }

    @Test
    void replayRefusesACompletedLogLinkingToADifferentPlan() {
        String plan = plan();
        Long batch = runtime(plan).getProductionBatchId();
        assertThat(sheet.submitRow(FACTORY, plan, finished("wrong-log-plan"), OPERATOR).getBatchId())
                .isEqualTo(batch);
        var done = withdraw(batch);
        String otherPlan = plan();
        assertThat(jdbc.update("UPDATE report_reversal_logs SET plan_id=? WHERE id=? AND factory_id=?",
                otherPlan, done.getId(), FACTORY)).isEqualTo(1);

        assertThatThrownBy(() -> reversals.submitReversal(FACTORY, batch, OPERATOR, "replay"))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("REVERSAL_SCOPE_INVALID");
                    assertThat(error.getActionHint()).isNotBlank();
                });
    }

    @Test
    void distinctMaterializationGetsItsOwnApprovalAndOnlyOneConcurrentApproverExecutes() throws Exception {
        String plan = plan();
        Long original = sheet.submitRow(FACTORY, plan, finished("original"), OPERATOR).getBatchId();
        ReportReversalLog first = withdraw(original);
        Long resubmitted = sheet.submitRow(FACTORY, plan, finished("replacement"), OPERATOR).getBatchId();
        assertThat(resubmitted).isNotEqualTo(original);
        assertThat(reversals.submitReversal(FACTORY, original, OPERATOR, "retry").getId()).isEqualTo(first.getId());
        var second = reversals.submitReversal(FACTORY, resubmitted, OPERATOR, "new reversal");
        assertThat(second.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        assertThat(second.getId()).isNotEqualTo(first.getId());
        assertThatThrownBy(() -> reversals.approveReversal(OTHER, second.getId(), APPROVER))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, resubmitted)).hasSize(1);
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var approve = executor.submit(() -> tryApproval(second.getId(), APPROVER, ready, start));
            var retry = executor.submit(() -> tryApproval(second.getId(), APPROVER + 1, ready, start));
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(List.of(approve.get(20, TimeUnit.SECONDS), retry.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("approved", "INVALID_STATUS");
        }
        assertThat(reversals.submitReversal(FACTORY, resubmitted, OPERATOR, "retry").getId()).isEqualTo(second.getId());
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, resubmitted)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixedRowsWithMissingPortSnapshotCannotPublishPartialQuantity(boolean keepReworkPort) {
        String plan = plan();
        // These are genuine rows created before a Workflow runtime was present.
        String anchor = produceRework(plan());
        sheet.saveRow(FACTORY, plan, finished("single"), OPERATOR);
        sheet.saveRow(FACTORY, plan, multiOutput("group", anchor, "1"), OPERATOR);
        Long withdrawn = sheet.saveRow(FACTORY, plan, finished("withdrawn"), OPERATOR).getBatchId();
        WorkProcessTask task = runtime(plan);
        assertThat(progress.quantityAfterAppReport(FACTORY, plan, task)).isEqualByComparingTo("15");
        if (keepReworkPort) {
            runtimePort(task, WorkflowTaskPort.Direction.OUTPUT, "rework", "SEMI_FINISHED", REWORK);
            jdbc.update("UPDATE production_workflow_instances SET nodes_json=CAST(? AS jsonb) WHERE id=?", """
                    [{"id":"cut","data":{"ports":[
                        {"id":"main","direction":"OUTPUT","ordinal":0,"materialNodeId":"main-material"},
                        {"id":"rework","direction":"OUTPUT","ordinal":1,"materialNodeId":"rework-material"}
                    ]}}, {"id":"rework-material","data":{"isRework":true}}]
                    """, task.getWorkflowInstanceId());
            jdbc.update("UPDATE workflow_task_ports SET ordinal=2 WHERE task_id=? AND workflow_port_id='main'",
                    task.getId());
            assertThat(clerkSheetConfig.getWorkflowSheetConfig(FACTORY, plan).getProcesses().getFirst()
                    .getOutput().getWorkflowPortId()).isEqualTo("main");
        }
        jdbc.update("DELETE FROM workflow_task_ports WHERE task_id=? AND workflow_port_id='main'", task.getId());

        assertThatThrownBy(() -> progress.quantityAfterAppReport(FACTORY, plan, task))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(409);
                    assertThat(error.getErrorCode()).isEqualTo("WORKFLOW_PRIMARY_OUTPUT_SNAPSHOT_MISSING");
                    assertThat(error.getActionHint()).isNotBlank();
                });
        assertThatThrownBy(() -> sheet.submitRow(FACTORY, plan, finished("missing-port"), OPERATOR))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("WORKFLOW_RUNTIME_OUTPUT_PORT_MISSING"));

        var pending = reversals.submitReversal(FACTORY, withdrawn, OPERATOR, "withdraw one row");
        assertThat(pending.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        assertThatThrownBy(() -> reversals.approveReversal(FACTORY, pending.getId(), APPROVER))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("WORKFLOW_PRIMARY_OUTPUT_SNAPSHOT_MISSING"));
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, withdrawn)).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT status FROM report_reversal_logs WHERE id = ?",
                String.class, pending.getId())).isEqualTo("PENDING");
        assertThatThrownBy(() -> sheet.deleteRow(FACTORY, plan, "withdrawn", OPERATOR))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("WORKFLOW_RUNTIME_OUTPUT_PORT_MISSING"));
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, withdrawn)).hasSize(1);
    }

    @Test
    void distinguishesByproductOnlyDefinitionFromLostPrimarySnapshotInAllLocales() {
        String plan = plan();
        WorkProcessTask task = runtime(plan);
        runtimePort(task, WorkflowTaskPort.Direction.OUTPUT, "rework", "SEMI_FINISHED", REWORK);
        jdbc.update("DELETE FROM workflow_task_ports WHERE task_id=? AND workflow_port_id='main'", task.getId());
        String byproduct = """
                {"id":"rework","direction":"OUTPUT","ordinal":1,"materialNodeId":"rework-material"}
                """;
        String primary = """
                {"id":"main","direction":"OUTPUT","ordinal":0,"materialNodeId":"main-material"},
                """;
        for (boolean primaryDeclared : List.of(false, true)) {
            jdbc.update("UPDATE production_workflow_instances SET nodes_json=CAST(? AS jsonb) WHERE id=?", """
                    [{"id":"cut","data":{"ports":[%s%s]}}, {"id":"rework-material","data":{"isByproduct":true}}]
                    """.formatted(primaryDeclared ? primary : "", byproduct), task.getWorkflowInstanceId());
            String key = primaryDeclared ? "workflowSheet.runtimeOutputPortMissing" : "workflowSheet.byproductsOnly";
            for (String locale : List.of("zh-CN", "en-US", "it-IT")) {
                try (var ignored = RequestLocaleContext.bind(locale)) {
                    assertThatThrownBy(() -> clerkSheetConfig.getWorkflowSheetConfig(FACTORY, plan))
                            .isInstanceOfSatisfying(BusinessException.class, error -> {
                                assertThat(error.getCode()).isEqualTo(409);
                                assertThat(error.getErrorCode()).isEqualTo("WORKFLOW_RUNTIME_OUTPUT_PORT_MISSING");
                                assertThat(error.getMessage()).isEqualTo(ErrorMessages.text(key));
                                assertThat(error.getActionHint()).isEqualTo(ErrorMessages.text(key + "Hint"));
                            });
                }
            }
        }
    }

    @Test
    void deletionWithOnlyByproductPortClearsUnknownProjection() {
        String plan = plan();
        String anchor = produceRework(plan());
        sheet.saveRow(FACTORY, plan, finished("single"), OPERATOR);
        sheet.saveRow(FACTORY, plan, multiOutput("group", anchor, "1"), OPERATOR);
        sheet.saveRow(FACTORY, plan, finished("remove-after-snapshot-loss"), OPERATOR);
        WorkProcessTask task = runtime(plan);
        task.setStatus(WorkProcessTask.Status.COMPLETED);
        task.setActualQuantity(new BigDecimal("15"));
        tasks.saveAndFlush(task);
        assertThat(progress.quantityAfterAppReport(FACTORY, plan, task)).isEqualByComparingTo("15");

        runtimePort(task, WorkflowTaskPort.Direction.OUTPUT, "rework", "SEMI_FINISHED", REWORK);
        jdbc.update("""
                UPDATE production_workflow_instances SET nodes_json=CAST(? AS jsonb) WHERE id=?
                """, """
                [{"id":"rework-material","data":{"isByproduct":true}}]
                """, task.getWorkflowInstanceId());
        jdbc.update("DELETE FROM workflow_task_ports WHERE task_id=? AND workflow_port_id='main'", task.getId());
        assertThatThrownBy(() -> progress.quantityAfterAppReport(FACTORY, plan, task))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("WORKFLOW_PRIMARY_OUTPUT_SNAPSHOT_MISSING"));

        sheet.deleteRow(FACTORY, plan, "remove-after-snapshot-loss", OPERATOR);

        WorkProcessTask recomputed = tasks.findByFactoryIdAndId(FACTORY, task.getId()).orElseThrow();
        assertThat(recomputed.getActualQuantity()).isNull();
        assertThat(recomputed.getStatus()).isEqualTo(WorkProcessTask.Status.COMPLETED);
        assertThat(rows.findByFactoryIdAndPlanId(FACTORY, plan)).hasSize(3);
    }

    @Test
    void legacySettlementKeepsOldCostCarrierAndSecondSettlementCannotBeWithdrawn() {
        String plan = plan();
        var first = finished("legacy-one");
        var labor = new LaborSegment();
        labor.setStartTime("08:00");
        labor.setEndTime("09:00");
        labor.setWorkerCount(1);
        first.setLaborSegments(List.of(labor));
        Long original = sheet.submitRow(FACTORY, plan, first, OPERATOR).getBatchId();
        BigDecimal originalCost = batches.findByIdAndFactoryId(original, FACTORY).orElseThrow().getLaborCost();
        assertThat(originalCost).isPositive();
        settle(plan, "first");
        withdraw(original);
        assertThat(batches.findByIdAndFactoryId(original, FACTORY).orElseThrow().getLaborCost())
                .isEqualByComparingTo(originalCost);

        Long replacement = sheet.submitRow(FACTORY, plan, finished("legacy-two"), OPERATOR).getBatchId();
        assertThat(replacement).isNotEqualTo(original);
        assertThat(batches.findByFactoryIdAndProductionPlanId(FACTORY, plan)).extracting(ProductionBatch::getId)
                .containsExactlyInAnyOrder(original, replacement);
        settle(plan, "second");
        assertThatThrownBy(() -> withdraw(replacement))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("REVERSAL_SETTLEMENT_BATCH_SCOPE_INVALID"));
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, replacement)).hasSize(1);
    }

    private String plan() {
        var plan = new ProductionPlan();
        plan.setId(UUID.randomUUID().toString());
        plan.setFactoryId(FACTORY);
        plan.setPlanNumber("PLAN-" + plan.getId().substring(0, 8));
        plan.setProductTypeId(PRODUCT);
        plan.setPlannedQuantity(new BigDecimal("10"));
        plan.setPlannedUnit("kg");
        plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
        plan.setCreatedBy(OPERATOR);
        return plans.saveAndFlush(plan).getId();
    }

    private WorkProcessTask runtime(String plan) {
        return new TransactionTemplate(transactions).execute(status -> {
            var pinnedPlan = plans.findByIdAndFactoryId(plan, FACTORY).orElseThrow();
            pinnedPlan.setSelectedWorkflowId(19L);
            pinnedPlan.setSelectedWorkflowVersion(1);
            var batch = new ProductionBatch();
            batch.setFactoryId(FACTORY);
            batch.setProductionPlanId(plan);
            batch.setBatchNumber("RUN-" + plan.substring(0, 8));
            batch.setProductTypeId(PRODUCT);
            batch.setQuantity(new BigDecimal("10"));
            batch.setUnit("kg");
            batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
            Long batchId = batches.save(batch).getId();
            // Match the insert-trigger snapshot for the fixture's pre-existing runtime batch.
            jdbc.update("UPDATE production_batches SET workflow_selection_mode='WORKFLOW', "
                    + "selected_workflow_id=19, selected_workflow_version=1 WHERE id=?", batchId);
            var instance = instances.save(ProductionWorkflowInstance.create(FACTORY, batchId, PRODUCT, 19L, 1,
                    "[]", "[]", LocalDateTime.now()));
            var task = tasks.saveAndFlush(WorkProcessTask.builder().factoryId(FACTORY).productionBatchId(batchId)
                    .workflowInstanceId(instance.getId()).workflowNodeId("cut").workProcessId("B330-CUT")
                    .processOrder(1).productTypeId(PRODUCT).plannedUnit("kg").plannedQuantity(new BigDecimal("10"))
                    .assignedTo(OPERATOR).build());
            runtimePort(task, WorkflowTaskPort.Direction.INPUT, "input", "SEMI_FINISHED", REWORK);
            runtimePort(task, WorkflowTaskPort.Direction.OUTPUT, "main", "FINISHED_GOOD", PRODUCT);
            return task;
        });
    }

    private void runtimePort(WorkProcessTask task, WorkflowTaskPort.Direction direction,
                             String portId, String materialKind, String product) {
        var port = new WorkflowTaskPort();
        port.setFactoryId(FACTORY);
        port.setWorkflowInstanceId(task.getWorkflowInstanceId());
        port.setTaskId(task.getId());
        port.setDirection(direction);
        port.setWorkflowPortId(portId);
        port.setMaterialNodeId(portId + "-material");
        port.setMaterialKind(materialKind);
        port.setSkuId(product);
        port.setUnit("kg");
        port.setUnitCode("KG");
        port.setOrdinal(0);
        port.setRequired(direction == WorkflowTaskPort.Direction.OUTPUT);
        ports.save(port);
    }

    private String produceRework(String plan) {
        String source = "START-" + plan.substring(0, 8);
        wip.postClerkOutput(FACTORY, source, REWORK, new BigDecimal("20"), "kg", BigDecimal.ONE, null, 1, true);
        var request = multiOutput("starting-stock", source, "10");
        request.getOutputs().get(1).setQuantity(new BigDecimal("4"));
        var result = sheet.saveRow(FACTORY, plan, request, OPERATOR);
        assertThat(result.getOutputs()).hasSize(2);
        return result.getOutputs().get(1).getBatchNumber();
    }

    private static ProcessSheetRowRequest finished(String key) {
        var request = new ProcessSheetRowRequest();
        request.setClientRowId(key);
        request.setProcessCode("B330-CUT");
        request.setProcessOrder(1);
        request.setProcessDate(LocalDate.now());
        request.setProductTypeId(PRODUCT);
        request.setFinished(true);
        request.setUnit("kg");
        request.setInputQuantity(new BigDecimal("10"));
        request.setOutputQuantity(new BigDecimal("7"));
        return request;
    }

    private static ProcessSheetRowRequest multiOutput(String key, String source, String feed) {
        var request = finished(key);
        request.setUpstreamSources(List.of(reworkFeed(source, feed)));
        request.setOutputs(List.of(output(PRODUCT, "main", "1", true), output(REWORK, "rework", "1", false)));
        return request;
    }

    private static ProcessSheetRowRequest.UpstreamRef reworkFeed(String source, String feed) {
        var upstream = new ProcessSheetRowRequest.UpstreamRef();
        upstream.setSourceBatchNumber(source);
        upstream.setSemiFinished(true);
        upstream.setFeedQuantityKg(new BigDecimal(feed));
        return upstream;
    }

    private static ProcessSheetRowRequest.OutputLine output(String sku, String port, String qty, boolean finished) {
        var output = new ProcessSheetRowRequest.OutputLine();
        output.setProductTypeId(sku);
        output.setWorkflowPortId(port);
        output.setQuantity(new BigDecimal(qty));
        output.setUnit("kg");
        output.setFinished(finished);
        output.setRework(!finished);
        return output;
    }

    private void settle(String plan, String key) {
        planService.settleProduction(FACTORY, plan, ProductionSettlementRequest.builder()
                .confirm(true).manualOverride(true).manualOverrideReason("legacy settlement reproduction")
                .idempotencyKey(key + "-" + plan).actualFinishedQuantity(new BigDecimal("7"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO).rawMaterialConsumptions(List.of())
                .semiFinishedConsumptions(List.of()).materialVarianceReason("无原料领用")
                .laborDeferredReason("工时稍后补录").laborSegments(List.of()).build(), OPERATOR);
    }

    private ReportReversalLog withdraw(Long batch) {
        var log = reversals.submitReversal(FACTORY, batch, OPERATOR, "withdraw");
        if (log.getStatus() == ReportReversalLog.ReversalStatus.PENDING) {
            reversals.approveReversal(FACTORY, log.getId(), APPROVER);
        }
        return reversals.submitReversal(FACTORY, batch, OPERATOR, "replay");
    }

    private String tryApproval(Long log, Long approver, CountDownLatch ready, CountDownLatch start)
            throws InterruptedException {
        ready.countDown();
        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Worker did not receive start signal");
        }
        try {
            reversals.approveReversal(FACTORY, log, approver);
            return "approved";
        } catch (BusinessException error) {
            return error.getErrorCode();
        }
    }
}
