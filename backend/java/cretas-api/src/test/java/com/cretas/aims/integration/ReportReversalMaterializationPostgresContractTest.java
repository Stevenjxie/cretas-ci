package com.cretas.aims.integration;

import com.cretas.aims.dto.WorkReportSubmitRequest;
import com.cretas.aims.dto.processentry.LaborSegment;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.dto.production.ProductionSettlementRequest;
import com.cretas.aims.dto.production.ProductionWarehouseReceiptRequest;
import com.cretas.aims.dto.yield.MaterialInputRequest;
import com.cretas.aims.dto.yield.YieldReportRequest;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.ReportReversalLog;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.WorkProcess;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.WorkProcessOutputMaterialKind;
import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.outsource.OutsourceOrder;
import com.cretas.aims.entity.outsource.OutsourceOrderLine;
import com.cretas.aims.entity.shortage.ProcessParamDeviationCaseDetail;
import com.cretas.aims.entity.shortage.ShortageCase;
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
import com.cretas.aims.repository.WorkProcessRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsAdjustmentLogRepository;
import com.cretas.aims.repository.outsource.OutsourceOrderLineRepository;
import com.cretas.aims.repository.outsource.OutsourceOrderRepository;
import com.cretas.aims.repository.shortage.ProcessParamDeviationCaseDetailRepository;
import com.cretas.aims.repository.shortage.ShortageCaseRepository;
import com.cretas.aims.repository.workflow.ProductionWorkflowInstanceRepository;
import com.cretas.aims.repository.workflow.WorkflowTaskPortRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.NotificationService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.bom.BomWorkflowRevisionService;
import com.cretas.aims.service.bom.BomItemSubstituteService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.finance.ReturnedCostSynchronizationService;
import com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService;
import com.cretas.aims.service.inventory.FinishedGoodsFeedService;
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
import com.cretas.aims.service.workflow.ProductProcessWorkflowRuntimeService;
import com.cretas.aims.service.workflow.WorkflowReportingUnitResolver;
import com.cretas.aims.service.workprocess.WorkProcessTaskService;
import com.cretas.aims.service.workprocess.impl.WorkProcessTaskServiceImpl;
import com.cretas.aims.service.yield.CostReconcileService;
import com.cretas.aims.service.yield.OrderCostBreakdownService;
import com.cretas.aims.service.yield.YieldReportService;
import com.cretas.aims.service.outsource.OutsourceService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.lineage.LineageEdgeRecorder;
import com.cretas.aims.service.yield.impl.YieldCalculationServiceImpl;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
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

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
@Execution(ExecutionMode.SAME_THREAD)
class ReportReversalMaterializationPostgresContractTest {
    private static final String FACTORY = "B330-PG";
    private static final String OTHER = "B330-OTHER";
    private static final String PRODUCT = "FG-B330";
    private static final String REWORK = "REWORK-B330";
    private static final Long OPERATOR = 7L;
    private static final Long APPROVER = 8L;
    private static final Long WORKFLOW_ID = 19L;
    private static final Long REVISION_ID = 44L;
    private static final String REVISION_HASH = "a".repeat(64);
    private static final String TERMINAL = "main-material";
    private static final String PIN_FUNCTION = "pin_production_batch_workflow_selection";
    private static final String SCHEMA = "reversal_materialization_" + UUID.randomUUID().toString().replace("-", "");

    @Configuration(proxyBeanMethods = false)
    @Import({ClosedRequisitionReversalReturnPostgresContractTest.Runtime.class,
            ProcessSheetServiceImpl.class, ClerkProcessEntryServiceImpl.class, UnitContractServiceImpl.class,
            com.cretas.aims.service.impl.WorkReportingServiceImpl.class, com.cretas.aims.util.BackdateWindowValidator.class,
            WorkProcessTaskServiceImpl.class, OutsourceService.class,
            WorkflowTaskProgressEventListener.class, OrderCostBreakdownService.class, com.cretas.aims.service.production.PendingProductionCost.class, YieldCalculationServiceImpl.class,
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

    @MockBean com.cretas.aims.service.production.CompletionInspectionGuard completionInspectionGuard;
    @MockBean ProductionPlanMapper planMapper;
    @MockBean SchedulingService schedulingService;
    @MockBean ExcelUtil excelUtil;
    @MockBean InventoryLowStockEventPublisher lowStockEvents;
    @MockBean ProductFamilyResolver familyResolver;
    @MockBean IntermediateOwnershipGuard ownershipGuard;
    @MockBean ProductProcessWorkflowRuntimeService workflowRuntimeService;
    @MockBean ProcessSecretLlmCostScope processSecretLlmCostScope;
    @MockBean ProductionCostConsistency productionCostConsistency;
    @MockBean ReturnedCostSynchronizationService returnedCostSynchronizationService;
    @MockBean NotificationService notificationService;
    @MockBean PermissionService permissionService;
    @MockBean UserRepository userRepository;
    @MockBean WarehouseResolver warehouseResolver;
    @MockBean CcpMonitoringService ccpMonitoringService;
    @MockBean BomItemSubstituteService bomItemSubstituteService;
    @MockBean BomWorkflowRevisionService bomWorkflowRevisionService;
    @MockBean WorkflowReportingUnitResolver reportingUnitResolver;
    @MockBean CostReconcileService costReconcileService;
    @MockBean ProcessingService processingService;
    @MockBean TaskMaterialBatchPickerService taskMaterialBatchPickerService;
    @MockBean QcInspectionPolicy qcInspectionPolicy;
    @MockBean ArApService arApService;
    @MockBean LineageEdgeRecorder lineageEdgeRecorder;
    @MockBean com.cretas.aims.service.quality.QualityDefectItemService defectItemService;

    static final String APPLICATION_HISTORY_MIGRATION =
            "db/flyway/V20261126_01__report_reversal_application_history.sql";
    static final String REPORT_QUANTITY_MIGRATION =
            "db/flyway/V20261130_01__production_report_process_quantity_precision.sql";
    private static final long LEGACY_QUANTITY_BATCH = -774L;

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ProductionPlanRepository plans;
    @Autowired BomRecipeRepository recipes;
    @Autowired ProductionBatchRepository batches;
    @Autowired ProductionReportRepository reports;
    @Autowired com.cretas.aims.service.impl.WorkReportingServiceImpl workReporting;
    @Autowired ProcessSheetRowRepository rows;
    @Autowired SemiFinishedInventoryRepository semi;
    @Autowired ProductionWorkflowInstanceRepository instances;
    @Autowired WorkProcessTaskRepository tasks;
    @Autowired WorkflowTaskPortRepository ports;
    @Autowired ProcessSheetService sheet;
    @Autowired ProductionPlanService planService;
    @MockBean com.cretas.aims.service.discipline.FactoryDisciplinePolicy disciplinePolicy;
    @Autowired ReportReversalService reversals;
    @Autowired WorkflowTaskProgressWriter progress;
    @Autowired WorkflowClerkSheetService clerkSheetConfig;
    @Autowired WorkProcessTaskService workProcessTaskService;
    @Autowired WipInventoryService wip;
    @Autowired FinishedGoodsBatchRepository finishedGoods;
    @Autowired FinishedGoodsAdjustmentLogRepository adjustments;
    @Autowired FinishedGoodsFeedService finishedGoodsFeed;
    @Autowired OrderCostBreakdownService planCosts;
    @Autowired YieldReportService appReporting;
    @Autowired WorkProcessRepository workProcesses;
    @Autowired OutsourceService outsource;
    @Autowired OutsourceOrderRepository outsourceOrders;
    @Autowired OutsourceOrderLineRepository outsourceLines;
    @Autowired ShortageCaseRepository shortageCases;
    @Autowired ProcessParamDeviationCaseDetailRepository deviations;

    @BeforeAll
    static void initializeFixtures(@Autowired JdbcTemplate jdbc, @Autowired ProductTypeRepository products)
            throws IOException {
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
        jdbc.execute("""
                ALTER TABLE production_batches DROP COLUMN settlement_reversal_log_id,
                    DROP COLUMN replacement_batch_id, DROP COLUMN replacement_settlement_number
                """);
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/flyway/V20261128_75__settlement_batch_history.sql"))
                .execute(java.util.Objects.requireNonNull(jdbc.getDataSource()));
        // Use the V83 body verbatim, with the function installed in this test's isolated schema.
        String v83 = new ClassPathResource("db/flyway/V20261029_83__revert_clerk_wip_allowance.sql")
                .getContentAsString(StandardCharsets.UTF_8);
        String function = "CREATE OR REPLACE FUNCTION public." + PIN_FUNCTION;
        jdbc.execute(v83.substring(v83.indexOf(function)).replace(function,
                "CREATE OR REPLACE FUNCTION " + SCHEMA + "." + PIN_FUNCTION));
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
        User operator0 = new User();
        operator0.setId(OPERATOR);
        operator0.setFactoryId(FACTORY);
        when(userRepository.findById(any())).thenReturn(Optional.of(operator0));
        when(userRepository.findByIdAndFactoryId(OPERATOR, FACTORY)).thenReturn(Optional.of(operator0));
        User operator1 = new User();
        operator1.setId(OPERATOR);
        operator1.setFactoryId(OTHER);
        when(userRepository.findByIdAndFactoryId(OPERATOR, OTHER)).thenReturn(Optional.of(operator1));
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
        var ledgerReports = reports.findYieldReportsByBatch(FACTORY, batch);
        assertThat(ledgerReports).hasSize(1);
        var ledger = ledgerReports.getFirst();
        assertThat(ledger.hasClerkQuantityLedgerMarker()).isTrue();
        var edit = new WorkReportSubmitRequest();
        edit.setReportType(ledger.getReportType());
        edit.setReportDate(ledger.getReportDate());
        edit.setCustomFields(Map.of());
        workReporting.updateReport(FACTORY, ledger.getId(), edit);
        assertThat(reports.findById(ledger.getId()).orElseThrow().hasClerkQuantityLedgerMarker()).isTrue();
        edit.setCustomFields(Map.of(ProductionReport.CLERK_QUANTITY_LEDGER_KEY, false));
        workReporting.updateReport(FACTORY, ledger.getId(), edit);
        assertThat(reports.findById(ledger.getId()).orElseThrow().hasClerkQuantityLedgerMarker()).isTrue();

        var application = reversals.submitReversal(FACTORY, batch, OPERATOR, "withdraw");
        assertThat(application.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        assertThat(reports.findYieldReportsByBatch(FACTORY, batch)).hasSize(1);
        reversals.approveReversal(FACTORY, application.getId(), APPROVER);
        assertThat(reports.findYieldReportsByBatch(FACTORY, batch)).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixedWorkerReversalRequiresApprovalDespiteUntrustedLedgerMetadata(boolean legacyMetadata) {
        Long batch = runtime(plan()).getProductionBatchId();
        Long otherWorker = 9L;
        ProductionReport first = ordinaryYieldReport(batch, OPERATOR);
        ProductionReport second = ordinaryYieldReport(batch, otherWorker);
        var edit = new WorkReportSubmitRequest();
        edit.setReportType(first.getReportType());
        edit.setReportDate(first.getReportDate());
        edit.setCustomFields(Map.of(ProductionReport.CLERK_QUANTITY_LEDGER_KEY, true, "temperature", 25));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, otherWorker, FACTORY, "operator"))) {
            workReporting.updateReport(FACTORY, first.getId(), edit);
        }

        var updated = reports.findById(first.getId()).orElseThrow();
        assertThat(updated.getCustomFields()).containsExactlyEntriesOf(Map.of("temperature", 25));
        assertThat(updated.isClerkQuantityPrecision()).isFalse();
        if (legacyMetadata) {
            // Existing rows can predate the write guard, so the reader must validate provenance independently.
            updated.setCustomFields(Map.of(ProductionReport.CLERK_QUANTITY_LEDGER_KEY, true));
            reports.saveAndFlush(updated);
        }

        var application = reversals.submitReversal(FACTORY, batch, otherWorker, "withdraw");
        assertThat(application.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
        assertThat(application.getFastPath()).isFalse();
        assertThat(application.getApprovedBy()).isNull();
        assertThat(application.getReason()).contains("批次含有其他操作员的报工记录");
        assertThat(reports.findYieldReportsByBatch(FACTORY, batch))
                .extracting(ProductionReport::getId).containsExactlyInAnyOrder(first.getId(), second.getId());
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM production_reports WHERE factory_id = ? AND id = ?",
                Boolean.class, FACTORY, first.getId())).isTrue();
    }

    @Test
    void appYieldSubmissionRejectsReservedQuantityLedgerParameter() {
        var task = runtime(plan());
        Long batch = task.getProductionBatchId();
        var request = appOutputRequest(task.getId(), batch, 1);
        request.setMarkComplete(false);
        request.setCustomFields(Map.of(ProductionReport.CLERK_QUANTITY_LEDGER_KEY, true));

        assertThatThrownBy(() -> appReporting.submitReport(FACTORY, batch, OPERATOR, request))
                .isInstanceOfSatisfying(BusinessException.class, denied -> {
                    assertThat(denied.getCode()).isEqualTo(400);
                    assertThat(denied).hasMessageContaining("工艺参数包含系统保留字段");
                });
        assertThat(reports.findYieldReportsByBatch(FACTORY, batch)).isEmpty();
    }

    private ProductionReport ordinaryYieldReport(Long batch, Long worker) {
        return reports.saveAndFlush(ProductionReport.builder().factoryId(FACTORY).batchId(batch)
                .workerId(worker).reportType("YIELD").reportDate(LocalDate.now())
                .status(ProductionReport.Status.SUBMITTED).build());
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
                """, day, FACTORY, LocalDate.of(2026, 1, 1));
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

    @Test
    void directlyCompletingPlanVoidsItsUnstartedSchedule() {
        Object service = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(planService);
        assertThat(org.springframework.test.util.ReflectionTestUtils.getField(service, "planScheduleCascade"))
                .isInstanceOf(com.cretas.aims.service.scheduling.CancelledPlanScheduleCascade.class);
        when(disciplinePolicy.requireSettlementBeforeComplete(FACTORY)).thenReturn(false);
        when(planMapper.toDTO(any(ProductionPlan.class)))
                .thenReturn(new com.cretas.aims.dto.production.ProductionPlanDTO());
        String plan = plan();
        String day = UUID.randomUUID().toString();
        String pending = UUID.randomUUID().toString();
        String started = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO scheduling_plans(id, factory_id, plan_date, status, total_batches, total_workers,
                                             created_at, updated_at)
                VALUES (?, ?, ?, 'confirmed', 2, 0, now(), now())
                """, day, FACTORY, LocalDate.of(2026, 1, 2));
        insertSchedule(day, pending, plan, null, "pending", null);
        insertSchedule(day, started, plan, null, "in_progress", LocalDateTime.now());

        planService.completeProduction(FACTORY, plan, new BigDecimal("7"), OPERATOR, null);

        assertThat(plans.findByIdAndFactoryId(plan, FACTORY).orElseThrow())
                .satisfies(saved -> {
                    assertThat(saved.getStatus()).isEqualTo(ProductionPlanStatus.COMPLETED);
                    assertThat(saved.getActualQuantity()).isEqualByComparingTo("7");
                });
        assertThat(jdbc.queryForObject("SELECT status FROM line_schedules WHERE id = ?", String.class, pending))
                .isEqualTo("cancelled");
        assertThat(jdbc.queryForObject("SELECT status FROM line_schedules WHERE id = ?", String.class, started))
                .isEqualTo("in_progress");
        assertThat(jdbc.queryForObject("SELECT total_batches FROM scheduling_plans WHERE id = ?", Integer.class, day))
                .isEqualTo(1);
    }

    @Test
    void directlyCompletingPlanRejectsCancellationCommittedAfterAnEarlierRead() {
        when(disciplinePolicy.requireSettlementBeforeComplete(FACTORY)).thenReturn(false);
        when(planMapper.toDTO(any(ProductionPlan.class)))
                .thenReturn(new com.cretas.aims.dto.production.ProductionPlanDTO());
        String plan = plan();
        var caller = new TransactionTemplate(transactions);
        var concurrentCancellation = new TransactionTemplate(transactions);
        concurrentCancellation.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        assertThatThrownBy(() -> caller.executeWithoutResult(tx -> {
            assertThat(plans.findByIdAndFactoryId(plan, FACTORY).orElseThrow().getStatus())
                    .isEqualTo(ProductionPlanStatus.IN_PROGRESS);
            concurrentCancellation.executeWithoutResult(other -> assertThat(jdbc.update(
                    "UPDATE production_plans SET status = 'CANCELLED' WHERE id = ? AND factory_id = ?",
                    plan, FACTORY)).isEqualTo(1));

            planService.completeProduction(FACTORY, plan, new BigDecimal("7"), OPERATOR, null);
        })).isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(409));
        assertThat(plans.findByIdAndFactoryId(plan, FACTORY).orElseThrow().getStatus())
                .isEqualTo(ProductionPlanStatus.CANCELLED);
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

    @Autowired com.cretas.aims.repository.inventory.FgReservationLedgerRepository reservationRows;

    @Test
    void ordinaryReportCannotReverseReservedOutput() {
        String plan = plan();
        Long batch = sheet.submitRow(FACTORY, plan, finished("QA-461"), OPERATOR).getBatchId();
        FinishedGoodsBatch stock = new FinishedGoodsBatch();
        stock.setFactoryId(FACTORY);
        stock.setProductionPlanId(plan);
        stock.setBatchNumber(batches.findByIdAndFactoryId(batch, FACTORY).orElseThrow().getBatchNumber());
        stock.setProductTypeId(PRODUCT);
        stock.setProducedQuantity(BigDecimal.TEN);
        stock.setReservedQuantity(BigDecimal.ONE);
        stock.setUnit("kg");
        stock.setWarehouseId("B330-FG");
        stock.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        finishedGoods.saveAndFlush(stock);
        var hold = new com.cretas.aims.entity.inventory.FgReservationLedger();
        hold.setFactoryId(FACTORY);
        hold.setSalesOrderId("QA-461-" + batch);
        hold.setFinishedGoodsBatchId(stock.getId());
        hold.setProductTypeId(PRODUCT);
        hold.setReservedQty(BigDecimal.ONE);
        reservationRows.saveAndFlush(hold);
        assertThatThrownBy(() -> withdraw(batch)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.getErrorCode()).isEqualTo("FG_DOWNSTREAM_CONSUMED"));
        assertThat(finishedGoods.findById(stock.getId()).orElseThrow().getStatus())
                .isEqualTo(FinishedGoodsBatch.Status.AVAILABLE);
        assertThat(reservationRows.sumActiveReservedByBatch(stock.getId())).isEqualByComparingTo("1");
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void workflowResettlementExcludesOriginalCost(boolean concurrentSpawn) throws Exception {
        withWorkflowPinTrigger(() -> verifyWorkflowResettlement(concurrentSpawn));
    }

    private void verifyWorkflowResettlement(boolean concurrentSpawn) throws Exception {
        String plan = workflowPlan();
        Long original = planService.createBatchFromPlan(FACTORY, plan).getId();
        assertThat(reportWithLabor(plan, "workflow-one", 1)).isEqualTo(original);
        var originalCost = new BigDecimal("26.00");
        assertThat(batches.findByIdAndFactoryId(original, FACTORY).orElseThrow().getLaborCost())
                .isEqualByComparingTo(originalCost);
        settle(plan, "first");
        String originalStock = receiveWorkflowSettlement(plan, "first");
        LocalDateTime cycleStart = LocalDateTime.of(2000, 1, 1, 8, 0);
        setCycleTimes(original, cycleStart, 90);
        assertWorkflowPinned(original);
        Long originalInstance = instances.findByFactoryIdAndProductionBatchId(FACTORY, original).orElseThrow().getId();
        var originalTasks = tasks.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY, original);
        assertThat(originalTasks).hasSize(1);
        var firstReversal = concurrentSpawn ? withdrawWhileTaskSpawnWaits(original) : withdraw(original);
        assertThat(firstReversal.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        assertRuntimeArchived(original, originalInstance, originalTasks);

        Long replacement = planService.createBatchFromPlan(FACTORY, plan).getId();
        assertThat(replacement).as("WORKFLOW 计划重报必须插入新批，原批 %s", original).isNotEqualTo(original);
        assertWorkflowPinned(replacement);
        assertThat(instances.findByFactoryIdAndProductionBatchId(FACTORY, replacement)).get()
                .extracting(ProductionWorkflowInstance::getId).isNotEqualTo(originalInstance);
        assertFreshTasks(replacement, originalTasks);
        assertThat(planService.createBatchFromPlan(FACTORY, plan).getId()).isEqualTo(replacement);
        assertThat(reportWithLabor(plan, "workflow-two", 2)).isEqualTo(replacement);
        var replacementCost = new BigDecimal("52.00");
        assertThat(batches.findByIdAndFactoryId(replacement, FACTORY).orElseThrow().getLaborCost())
                .isEqualByComparingTo(replacementCost);
        settle(plan, "second");
        assertThat(batches.findByFactoryIdAndProductionPlanId(FACTORY, plan).stream()
                .map(ProductionBatch::getTotalCost).reduce(BigDecimal.ZERO, BigDecimal::add))
                .as("计划实时批次成本合计不翻倍").isEqualByComparingTo(replacementCost);
        assertThat(planCosts.computeByPlan(FACTORY, plan, false).getLaborCost())
                .as("计划成本汇总只计重报人工").isEqualByComparingTo(replacementCost);
        assertThat(batches.findByIdAndFactoryId(original, FACTORY)).isEmpty();
        ProductionBatch history = batches.findSettlementHistoryById(FACTORY, original).orElseThrow();
        assertThat(history.getLaborCost()).isEqualByComparingTo(originalCost);
        assertThat(history.getTotalCost()).isEqualByComparingTo(originalCost);
        assertThat(history.getSettlementReversalLogId()).isEqualTo(firstReversal.getId());
        assertThat(history.getReplacementBatchId()).isEqualTo(replacement);
        assertThat(history.getReplacementSettlementNumber()).isEqualTo(2);
        assertThat(batches.findSettlementHistoryById(OTHER, original)).isEmpty();
        assertThat(finishedGoods.findById(originalStock).orElseThrow().getStatus())
                .isEqualTo(FinishedGoodsBatch.Status.REVERSED);
        assertThat(finishedGoods.findById(originalStock).orElseThrow().getAvailableQuantity()).isZero();
        assertThat(finishedGoods.findAvailableForFeedByFactory(FACTORY)).extracting(FinishedGoodsBatch::getId)
                .doesNotContain(originalStock);
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, original)).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, replacement)).hasSize(1);
        String replacementStock = receiveWorkflowSettlement(plan, "second");
        assertThat(replacementStock).isNotEqualTo(originalStock);
        var replacementGoods = finishedGoods.findById(replacementStock).orElseThrow();
        assertThat(replacementGoods.getAvailableQuantity()).isEqualByComparingTo("7");
        assertThat(replacementGoods.getUnit()).isEqualTo("kg");
        setCycleTimes(replacement, cycleStart, 30);
        assertThat(batches.calculateAvgCycleTimeMinutes(FACTORY, cycleStart, cycleStart.plusDays(1)))
                .as("历史批的 90 分钟不得进入实时周期").isEqualTo(30.0);

        assertThat(batches.findSettlementHistoryAwaitingReplacement(FACTORY, plan)).isEmpty();
        assertThat(plans.findByIdAndFactoryId(plan, FACTORY)).get()
                .extracting(ProductionPlan::getStatus).isEqualTo(ProductionPlanStatus.COMPLETED);

        assertThat(withdraw(replacement).getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        assertThat(batches.findByFactoryIdAndProductionPlanId(FACTORY, plan)).isEmpty();
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, replacement)).isEmpty();
        assertThat(batches.findSettlementHistoryAwaitingReplacement(FACTORY, plan))
                .map(ProductionBatch::getId).contains(replacement);
        assertThat(plans.findByIdAndFactoryId(plan, FACTORY)).get()
                .extracting(ProductionPlan::getStatus).isEqualTo(ProductionPlanStatus.IN_PROGRESS);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void appTaskReportingCanWithdrawAndResettle(boolean sentinel) throws Exception {
        withWorkflowPinTrigger(() -> verifyAppTaskResettlement(sentinel));
    }

    private void verifyAppTaskResettlement(boolean sentinel) {
        String planId = sentinel ? skipProcessPlan() : workflowPlan();
        Long original = planService.createBatchFromPlan(FACTORY, planId).getId();
        var originalTasks = tasks.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY, original);
        if (sentinel) {
            assertThat(originalTasks).extracting(WorkProcessTask::getWorkProcessId).containsExactly(
                    WorkProcessTaskService.SENTINEL_MATERIAL_INPUT, WorkProcessTaskService.SENTINEL_FINAL_OUTPUT);
        }
        Long originalInstance = instances.findByFactoryIdAndProductionBatchId(FACTORY, original)
                .map(ProductionWorkflowInstance::getId).orElse(null);
        assertWorkflowPinned(original);
        if (!sentinel) {
            assertThat(originalInstance).isNotNull();
        } else {
            assertThat(originalInstance).isNull();
        }
        long originalReport = reportFromApp(original, 1, sentinel);
        assertThat(reportMovements(originalReport, "IN")).isEqualTo(1);
        jdbc.update("""
                INSERT INTO process_checkin_records(factory_id, employee_id, batch_id, check_in_time,
                    check_out_time, process_task_id, status, created_at, updated_at)
                VALUES (?, ?, ?, now(), now(), ?, 'CHECKED_OUT', now(), now())
                """, FACTORY, OPERATOR, original, originalTasks.getLast().getId().toString());
        settle(planId, "app-first");
        String originalStock = receiveWorkflowSettlement(planId, "app-first");
        assertThat(finishedGoods.findById(originalStock).orElseThrow().getAvailableQuantity()).isEqualByComparingTo("7");
        assertThat(withdraw(original).getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);
        assertRuntimeArchived(original, originalInstance, originalTasks);
        assertThat(reports.findYieldReportsByBatch(FACTORY, original)).isEmpty();
        assertThat(reportMovements(originalReport, "REVERSE")).isEqualTo(1);
        assertThat(finishedGoods.findById(originalStock).orElseThrow().getAvailableQuantity()).isZero();

        Long replacement = planService.createBatchFromPlan(FACTORY, planId).getId();
        assertThat(replacement).isNotEqualTo(original);
        assertFreshTasks(replacement, originalTasks);
        reportFromApp(replacement, 2, sentinel);
        settle(planId, "app-second");
        String replacementStock = receiveWorkflowSettlement(planId, "app-second");
        var goods = finishedGoods.findById(replacementStock).orElseThrow();
        var history = batches.findSettlementHistoryById(FACTORY, original).orElseThrow();
        var active = batches.findByIdAndFactoryId(replacement, FACTORY).orElseThrow();
        assertThat(history.getTotalCost()).isEqualByComparingTo("26.00");
        assertThat(active.getTotalCost()).isEqualByComparingTo("52.00");
        assertThat(goods.getAvailableQuantity()).isEqualByComparingTo("7");
        assertThat(goods.getUnit()).isEqualTo("kg");
        System.out.printf("APP_RESSETTLE sentinel=%s oldCost=%s newCost=%s oldStock=0 newStock=%s %s%n",
                sentinel, history.getTotalCost(), active.getTotalCost(), goods.getAvailableQuantity(), goods.getUnit());
    }

    private int reportMovements(long reportId, String type) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM semi_finished_inventory_transactions
                WHERE factory_id = ? AND report_id = ? AND txn_type = ?
                """, Integer.class, FACTORY, reportId, type);
    }

    private String skipProcessPlan() {
        String planId = workflowPlan();
        var plan = plans.findByIdAndFactoryId(planId, FACTORY).orElseThrow();
        plan.setStatus(ProductionPlanStatus.PENDING);
        plan.setSkipProcessReporting(true);
        return plans.saveAndFlush(plan).getId();
    }

    private long reportFromApp(Long batchId, int workers, boolean sentinel) {
        var batch = batches.findByIdAndFactoryId(batchId, FACTORY).orElseThrow();
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
        batches.saveAndFlush(batch);
        var batchTasks = tasks.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY, batchId);
        var output = batchTasks.getLast();
        if (sentinel) {
            var material = batchTasks.getFirst();
            material.setAssignedTo(OPERATOR);
            tasks.saveAndFlush(material);
            var input = new YieldReportRequest();
            input.setWorkProcessTaskId(material.getId());
            input.setReportKind("INPUT");
            input.setInputQuantity(BigDecimal.TEN);
            input.setInputUnit("kg");
            input.setClientRequestId("app-input-" + batchId);
            assertThat(appReporting.submitReport(FACTORY, batchId, OPERATOR, input)).containsKey("reportId");
        }
        output.setAssignedTo(OPERATOR);
        tasks.saveAndFlush(output);
        if (!workProcesses.existsById(output.getWorkProcessId())) {
            workProcesses.saveAndFlush(WorkProcess.builder().id(output.getWorkProcessId()).factoryId(FACTORY)
                    .processName("APP 报工").standardHourlyRate(new BigDecimal("26"))
                    .defaultOutputMaterialKind(WorkProcessOutputMaterialKind.FINISHED_GOOD).build());
        }
        var request = appOutputRequest(output.getId(), batchId, workers);
        if (sentinel) {
            var labor = new YieldReportRequest();
            labor.setWorkProcessTaskId(output.getId());
            labor.setReportKind("SEGMENT");
            labor.setWorkerCount(workers);
            labor.setWorkMinutes(60);
            labor.setClientRequestId("app-labor-" + batchId);
            assertThat(appReporting.submitReport(FACTORY, batchId, OPERATOR, labor)).containsKey("reportId");
            request.setReportKind("OUTPUT");
        }
        long reportId = ((Number) appReporting.submitReport(FACTORY, batchId, OPERATOR, request).get("reportId"))
                .longValue();
        var posted = reports.findYieldReportsByBatch(FACTORY, batchId);
        assertThat(posted).hasSize(sentinel ? 3 : 1).anySatisfy(report -> {
                    assertThat(report.getId()).isEqualTo(reportId);
                    assertThat(report.getWorkProcessTaskId()).isEqualTo(output.getId());
                });
        assertThat(posted.stream().map(ProductionReport::getLaborCost).filter(java.util.Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(BigDecimal.valueOf(26L * workers));
        return reportId;
    }

    private MaterialInputRequest appInputRequest(Long taskId) {
        var input = new MaterialInputRequest();
        input.setWorkProcessTaskId(taskId);
        input.setFeedInQuantity(BigDecimal.TEN);
        input.setInputUnit("kg");
        return input;
    }

    private YieldReportRequest appOutputRequest(Long taskId, Long batchId, int workers) {
        var request = new YieldReportRequest();
        request.setWorkProcessTaskId(taskId);
        request.setClientRequestId("app-output-" + batchId);
        request.setOutputQuantity(new BigDecimal("7"));
        request.setOutputUnit("kg");
        request.setWorkerCount(workers);
        request.setWorkMinutes(60);
        return request;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sentinelAppReportWaitsForArchiveAndCannotWriteLate(boolean materialInput) throws Exception {
        withWorkflowPinTrigger(() -> {
            String plan = skipProcessPlan();
            Long batch = planService.createBatchFromPlan(FACTORY, plan).getId();
            reportFromApp(batch, 1, true);
            settle(plan, "app-race");
            var batchTasks = tasks.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY, batch);
            var archived = new CompletableFuture<Integer>();
            var waiting = new CompletableFuture<Integer>();
            var allowCommit = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var reversal = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                    var result = withdraw(batch);
                    archived.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    awaitCommit(allowCommit);
                    return result;
                }));
                Future<Map<String, Object>> lateReport;
                try {
                    int writerPid = archived.get(15, TimeUnit.SECONDS);
                    lateReport = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                        waiting.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                        if (materialInput) {
                            return appReporting.recordMaterialInput(FACTORY, batch, OPERATOR,
                                    appInputRequest(batchTasks.getFirst().getId()));
                        }
                        var request = appOutputRequest(batchTasks.getLast().getId(), batch, 1);
                        request.setClientRequestId("late-app-" + batch);
                        return appReporting.submitReport(FACTORY, batch, OPERATOR, request);
                    }));
                    assertThat(waitsForWriter(lateReport, waiting.get(5, TimeUnit.SECONDS), writerPid))
                            .as("APP 报工必须等待归档事务持有的作用域锁").isTrue();
                } finally {
                    allowCommit.countDown();
                }
                assertThatThrownBy(() -> lateReport.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(BusinessException.class).cause()
                        .isInstanceOfSatisfying(BusinessException.class, error -> {
                            assertThat(error.getCode()).isEqualTo(409);
                            assertThat(error.getErrorCode()).isEqualTo("PRODUCTION_REPORT_BATCH_ARCHIVED");
                        });
                assertThat(reversal.get(10, TimeUnit.SECONDS).getStatus())
                        .isEqualTo(ReportReversalLog.ReversalStatus.DONE);
                assertThat(reports.findYieldReportsByBatch(FACTORY, batch)).isEmpty();
            }
        });
    }

    private static void awaitCommit(CountDownLatch allowCommit) {
        try {
            if (!allowCommit.await(25, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting to commit the batch change");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void appReportWaitsForSettlementAndRejectsCompletedBatch() throws Exception {
        withWorkflowPinTrigger(() -> {
            String plan = workflowPlan();
            Long batch = planService.createBatchFromPlan(FACTORY, plan).getId();
            reportFromApp(batch, 1, false);
            var task = tasks.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY, batch).getLast();
            var settled = new CompletableFuture<Integer>();
            var reporting = new CompletableFuture<Integer>();
            var allowCommit = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(2)) {
                var settlement = executor.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                    settle(plan, "app-settlement-race");
                    receiveWorkflowSettlement(plan, "app-settlement-race");
                    assertThat(batches.findByIdAndFactoryId(batch, FACTORY).orElseThrow().getStatus())
                            .isEqualTo(ProductionBatchStatus.COMPLETED);
                    settled.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    awaitCommit(allowCommit);
                }));
                Future<Map<String, Object>> lateReport;
                try {
                    int writerPid = settled.get(15, TimeUnit.SECONDS);
                    lateReport = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                        reporting.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                        var request = appOutputRequest(task.getId(), batch, 1);
                        request.setClientRequestId("late-settlement-app-" + batch);
                        return appReporting.submitReport(FACTORY, batch, OPERATOR, request);
                    }));
                    assertThat(waitsForWriter(lateReport, reporting.get(5, TimeUnit.SECONDS), writerPid))
                            .as("APP 报工必须等结单事务提交").isTrue();
                } finally {
                    allowCommit.countDown();
                }
                settlement.get(10, TimeUnit.SECONDS);
                assertThatThrownBy(() -> lateReport.get(10, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(BusinessException.class).cause()
                        .isInstanceOfSatisfying(BusinessException.class, error -> {
                            assertThat(error.getCode()).isEqualTo(409);
                            assertThat(error.getMessage()).contains("不可再报工");
                        });
                assertThat(reports.findYieldReportsByBatch(FACTORY, batch)).hasSize(1);
            }
        });
    }

    @ParameterizedTest
    @CsvSource({
            "progress,REVERSAL_SETTLEMENT_TASK_IN_PROGRESS,工序任务",
            "report,REVERSAL_SETTLEMENT_TASK_REFERENCED,报工记录",
            "inventory,REVERSAL_SETTLEMENT_TASK_REFERENCED,半成品库存",
            "outsource,REVERSAL_SETTLEMENT_OUTSOURCE_ACTIVE,先收回并结单",
            "outsource-flag,REVERSAL_SETTLEMENT_OUTSOURCE_ACTIVE,核对该批次的委外关联",
            "deviation,REVERSAL_SETTLEMENT_DEVIATION_OPEN,处理并关闭",
            "deviation-batch,REVERSAL_SETTLEMENT_DEVIATION_OPEN,处理并关闭",
            "deviation-batch-no-tasks,REVERSAL_SETTLEMENT_DEVIATION_OPEN,处理并关闭"
    })
    void workflowSettlementWithInProgressTaskOrSoftReferenceRefusesReplacement(
            String blocker, String code, String hint) throws Exception {
        withWorkflowPinTrigger(() -> {
            String plan = workflowPlan();
            Long batch = planService.createBatchFromPlan(FACTORY, plan).getId();
            assertThat(reportWithLabor(plan, "runtime-block", 1)).isEqualTo(batch);
            settle(plan, "runtime");
            String stock = receiveWorkflowSettlement(plan, "runtime");
            assertThat(instances.findByFactoryIdAndProductionBatchId(FACTORY, batch)).isPresent();
            var batchTasks = tasks.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY, batch);
            assertThat(batchTasks).hasSize(1);
            var task = batchTasks.getFirst();
            var pending = reversals.submitReversal(FACTORY, batch, APPROVER, "withdraw before blocker");
            assertThat(pending.getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.PENDING);
            task.setStatus(blocker.equals("progress") ? WorkProcessTask.Status.IN_PROGRESS : WorkProcessTask.Status.COMPLETED);
            tasks.saveAndFlush(task);
            if (blocker.equals("report")) {
                // A live report outside the withdrawn batch still depends on the task.
                var report = ProductionReport.builder().factoryId(FACTORY).batchId(batch + 100000)
                        .workerId(OPERATOR).reportType("YIELD").reportDate(LocalDate.now())
                        .workProcessTaskId(task.getId()).build();
                reports.saveAndFlush(report);
            }
            if (blocker.equals("inventory")) {
                semi.saveAndFlush(SemiFinishedInventory.builder().factoryId(FACTORY)
                        .intermediateBatchNo("B372-REF-" + batch).sourceWorkProcessTaskId(task.getId())
                        .producedQuantity(BigDecimal.ONE).availableQuantity(BigDecimal.ONE).build());
            }
            String blockingRef = switch (blocker) {
                case "outsource" -> saveOutsource(task, plan, false);
                case "outsource-flag" -> {
                    task.setIsOutsourced(true);
                    task.setOutsourceLineId("OS-UNVERIFIED-" + batch);
                    tasks.saveAndFlush(task);
                    yield null;
                }
                case "deviation" -> saveOpenDeviation(plan, null, task.getId());
                case "deviation-batch" -> saveOpenDeviation(plan, batch, null);
                case "deviation-batch-no-tasks" -> {
                    assertThat(jdbc.update("""
                            UPDATE work_process_tasks SET deleted_at = CURRENT_TIMESTAMP
                            WHERE factory_id = ? AND production_batch_id = ? AND id = ?
                            """, FACTORY, batch, task.getId())).isEqualTo(1);
                    assertThat(tasks.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY, batch)).isEmpty();
                    yield saveOpenDeviation(plan, batch, null);
                }
                default -> null;
            };
            try (var ignored = RequestLocaleContext.bind("zh-CN")) {
                assertThatThrownBy(() -> reversals.approveReversal(FACTORY, pending.getId(), OPERATOR))
                        .isInstanceOfSatisfying(BusinessException.class,
                                error -> assertBlockingReference(error, code, hint, blockingRef));
                assertThat(reversals.listReversals(FACTORY, "PENDING"))
                        .extracting(ReportReversalLog::getId).contains(pending.getId());
                reversals.cancelReversal(FACTORY, pending.getId(), APPROVER);
                assertThatThrownBy(() -> reversals.submitReversal(FACTORY, batch, OPERATOR, "withdraw after blocker"))
                        .isInstanceOfSatisfying(BusinessException.class,
                                error -> assertBlockingReference(error, code, hint, blockingRef));
            }
            assertThat(batches.findByIdAndFactoryId(batch, FACTORY)).isPresent();
            assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).hasSize(1);
            assertThat(finishedGoods.findById(stock).orElseThrow().getAvailableQuantity()).isEqualByComparingTo("7");
        });
    }

    private static void assertBlockingReference(BusinessException error, String code, String hint, String ref) {
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getErrorCode()).isEqualTo(code);
        assertThat(error.getActionHint()).contains(hint);
        if (ref != null) {
            assertThat(error.getActionHint()).contains(ref);
        }
        if ("REVERSAL_SETTLEMENT_OUTSOURCE_ACTIVE".equals(code) && ref == null) {
            assertThat(error.getMessage()).contains("暂未查到对应委外单").doesNotContain("OS-UNVERIFIED-");
            assertThat(error.getActionHint()).doesNotContain("OS-UNVERIFIED-");
        }
    }

    private String saveOutsource(WorkProcessTask task, String planId, boolean received) {
        var order = new OutsourceOrder();
        order.setId(UUID.randomUUID().toString());
        order.setFactoryId(FACTORY);
        order.setOrderNo("OS-R4-" + task.getId());
        order.setSupplierId("B372-OUTSOURCE");
        order.setOutsourceWarehouseId("B372-OUTSOURCE-WH");
        order.setStatus(OutsourceOrder.Status.RELEASED);
        order.setCreatedBy(OPERATOR);
        outsourceOrders.saveAndFlush(order);

        var line = new OutsourceOrderLine();
        line.setId(UUID.randomUUID().toString());
        line.setFactoryId(FACTORY);
        line.setOrderId(order.getId());
        line.setLineNo(1);
        line.setOutsourceType(OutsourceOrderLine.OutsourceType.PROCESS);
        line.setProductionPlanId(planId);
        line.setProductionBatchId(task.getProductionBatchId());
        line.setWorkProcessTaskId(task.getId());
        line.setOutputKind(OutsourceOrderLine.OutputKind.FINISHED);
        line.setProductTypeId(PRODUCT);
        line.setUnit("kg");
        line.setPlannedQuantity(new BigDecimal("7"));
        line.setUnitFee(new BigDecimal("2.50"));
        if (received) {
            line.setReceivedGoodQuantity(new BigDecimal("7"));
            line.setFeeAmount(new BigDecimal("17.50"));
        }
        outsourceLines.saveAndFlush(line);

        if (received) {
            task.setStatus(WorkProcessTask.Status.IN_PROGRESS);
            task.setIsOutsourced(true);
            task.setOutsourceLineId(line.getId());
            task.setOutsourceUnitFee(line.getUnitFee());
            tasks.saveAndFlush(task);
            var closed = outsource.close(FACTORY, order.getId(), APPROVER);
            assertThat(closed.status()).isEqualTo("CLOSED");
            assertThat(closed.lines().getFirst().feeAmount()).isEqualByComparingTo("17.50");
        }
        return order.getOrderNo();
    }

    private String saveOpenDeviation(String planId, Long batchId, Long taskId) {
        var deviation = new ShortageCase();
        deviation.setId(UUID.randomUUID().toString());
        deviation.setFactoryId(FACTORY);
        deviation.setSourceId("B372-" + (taskId == null ? "batch-" + batchId : "task-" + taskId));
        deviation.setSourceType(ShortageCase.SourceType.PROCESS_PARAM_DEVIATION);
        deviation.setStage(ShortageCase.Stage.GAP_RESOLVED);
        deviation.setOwnerRole("quality_inspector");
        deviation.setInputFingerprint("b372");
        deviation.setLastRefreshedAt(LocalDateTime.now());
        deviation.setLastRefreshReason("app-report");
        shortageCases.saveAndFlush(deviation);

        var detail = new ProcessParamDeviationCaseDetail();
        detail.setCaseId(deviation.getId());
        detail.setFactoryId(FACTORY);
        detail.setSourceKey(deviation.getSourceId());
        detail.setSourceKind(taskId == null ? ProcessParamDeviationCaseDetail.SourceKind.PROCESS_SHEET_ROW
                : ProcessParamDeviationCaseDetail.SourceKind.YIELD_REPORT);
        detail.setProductionBatchId(batchId);
        detail.setProductionPlanId(planId);
        detail.setWorkProcessTaskId(taskId);
        detail.setParamKey("temperature");
        detail.setStatus("HIGH");
        detail.setFactFingerprint("b372");
        detail.setObservedAt(LocalDateTime.now());
        deviations.saveAndFlush(detail);
        return deviation.getId();
    }

    @Test
    void completedOutsourceKeepsEffectivePlanFeeAfterResettlingReplacement() throws Exception {
        withWorkflowPinTrigger(() -> {
            String plan = workflowPlan();
            Long original = planService.createBatchFromPlan(FACTORY, plan).getId();
            assertThat(reportWithLabor(plan, "outsource-original", 1)).isEqualTo(original);
            var task = tasks.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY, original).getFirst();
            saveOutsource(task, plan, true);
            assertThat(outsource.processingFeeForPlans(FACTORY, List.of(plan))).isEqualByComparingTo("17.50");
            settle(plan, "outsource-original");
            assertThat(withdraw(original).getStatus()).isEqualTo(ReportReversalLog.ReversalStatus.DONE);

            Long replacement = planService.createBatchFromPlan(FACTORY, plan).getId();
            assertThat(replacement).isNotEqualTo(original);
            assertThat(reportWithLabor(plan, "outsource-replacement", 2)).isEqualTo(replacement);
            settle(plan, "outsource-replacement");
            BigDecimal processingFee = outsource.processingFeeForPlans(FACTORY, List.of(plan));
            assertThat(processingFee).isEqualByComparingTo("17.50");
            assertThat(jdbc.queryForObject("SELECT outsource_fee_amount FROM work_process_tasks WHERE id = ?",
                    BigDecimal.class, task.getId())).isEqualByComparingTo("17.50");
            BigDecimal replacementCost = batches.findByIdAndFactoryId(replacement, FACTORY).orElseThrow().getTotalCost();
            assertThat(replacementCost).isEqualByComparingTo("52.00");
            System.out.printf("OUTSOURCE_RESSETTLE batchCost=%s planProcessingFee=%s%n", replacementCost, processingFee);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void workflowSettlementWithUnlinkedStockDecreaseRefusesReplacement(boolean replenished) throws Exception {
        withWorkflowPinTrigger(() -> {
            String plan = workflowPlan();
            Long batch = planService.createBatchFromPlan(FACTORY, plan).getId();
            assertThat(reportWithLabor(plan, "unlinked-stock", 1)).isEqualTo(batch);
            settle(plan, "unlinked-stock");
            String stock = receiveWorkflowSettlement(plan, "unlinked-stock");

            // The second FEFO source loses stock but has no sourceBatchId on the transfer item.
            var goods = finishedGoods.findById(stock).orElseThrow();
            BigDecimal balance = new BigDecimal(replenished ? "7" : "6");
            goods.setProducedQuantity(balance);
            finishedGoods.saveAndFlush(goods);
            if (replenished) {
                adjustments.saveAndFlush(FinishedGoodsAdjustmentLog.builder().factoryId(FACTORY).batchId(stock)
                        .operatorId(OPERATOR).adjustmentQuantity(BigDecimal.ONE).beforeProduced(new BigDecimal("6"))
                        .afterProduced(balance).reason("盘盈补回").build());
            }
            assertThatThrownBy(() -> withdraw(batch)).isInstanceOfSatisfying(BusinessException.class, error -> {
                assertThat(error.getCode()).isEqualTo(409);
                assertThat(error.getErrorCode()).isEqualTo("REVERSAL_SETTLEMENT_RECEIPT_STOCK_CHANGED");
                assertThat(error.getActionHint()).isNotBlank();
            });
            assertThat(finishedGoods.findById(stock).orElseThrow().getAvailableQuantity()).isEqualByComparingTo(balance);
            assertThat(batches.findByIdAndFactoryId(batch, FACTORY)).isPresent();
            assertThat(batches.findSettlementHistoryById(FACTORY, batch)).isEmpty();
            assertThat(plans.findByIdAndFactoryId(plan, FACTORY)).get()
                    .extracting(ProductionPlan::getStatus).isEqualTo(ProductionPlanStatus.COMPLETED);
        });
    }

    @Test
    void workflowPlanWithoutArchivedSettlementCannotSupplementBatch() {
        String planId = workflowPlan();
        var plan = plans.findByIdAndFactoryId(planId, FACTORY).orElseThrow();
        plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
        plans.saveAndFlush(plan);
        assertThatThrownBy(() -> planService.createBatchFromPlan(FACTORY, planId))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(409);
                    assertThat(error.getActionHint()).isNotBlank();
                });
        assertThat(batches.findByFactoryIdAndProductionPlanId(FACTORY, planId)).isEmpty();
    }

    private void assertRuntimeArchived(Long batchId, Long instanceId, List<WorkProcessTask> originalTasks) {
        assertThat(instances.findByFactoryIdAndProductionBatchId(FACTORY, batchId)).isEmpty();
        assertThat(tasks.existsByFactoryIdAndProductionBatchId(FACTORY, batchId)).isFalse();
        assertThat(jdbc.queryForList("""
                SELECT id FROM work_process_tasks WHERE factory_id=? AND production_batch_id=?
                    AND deleted_at IS NOT NULL
                """, Long.class, FACTORY, batchId))
                .containsExactlyInAnyOrderElementsOf(originalTasks.stream().map(WorkProcessTask::getId).toList());
        if (instanceId != null) {
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM production_workflow_instances WHERE id=? AND factory_id=?
                        AND production_batch_id=? AND deleted_at IS NOT NULL
                    """, Integer.class, instanceId, FACTORY, batchId)).isOne();
            assertThat(jdbc.queryForObject("""
                    SELECT count(*) FROM workflow_task_ports WHERE factory_id=? AND workflow_instance_id=?
                    """, Integer.class, FACTORY, instanceId)).isEqualTo(2);
        }
    }

    private void assertFreshTasks(Long replacement, List<WorkProcessTask> originalTasks) {
        var replacementTasks = tasks.findByFactoryIdAndProductionBatchIdOrderByProcessOrderAsc(FACTORY, replacement);
        assertThat(replacementTasks).hasSameSizeAs(originalTasks).allSatisfy(task -> {
            assertThat(task.getId()).isNotIn(originalTasks.stream().map(WorkProcessTask::getId).toList());
            assertThat(task.getStatus()).isEqualTo(WorkProcessTask.Status.PENDING);
            assertThat(task.getCompletedBy()).isNull();
            assertThat(task.getCompletedAt()).isNull();
            assertThat(task.getActualQuantity()).isNull();
        });
    }

    @FunctionalInterface
    private interface PgScenario {
        void run() throws Exception;
    }

    private void withWorkflowPinTrigger(PgScenario scenario) throws Exception {
        // V53 registered the trigger whose function V83 replaces. The older, pre-trigger
        // contracts in this class intentionally exercise report shapes from before that migration.
        jdbc.execute("""
                CREATE TRIGGER trg_pin_production_batch_workflow_selection
                BEFORE INSERT ON production_batches FOR EACH ROW
                EXECUTE FUNCTION pin_production_batch_workflow_selection()
                """);
        try {
            scenario.run();
        } finally {
            jdbc.execute("DROP TRIGGER trg_pin_production_batch_workflow_selection ON production_batches");
        }
    }

    private ReportReversalLog withdrawWhileTaskSpawnWaits(Long batch) throws Exception {
        var archived = new CompletableFuture<Integer>();
        var waiting = new CompletableFuture<Integer>();
        var allowCommit = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var reversal = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                var result = withdraw(batch);
                archived.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                awaitCommit(allowCommit);
                return result;
            }));
            Future<List<com.cretas.aims.dto.WorkProcessTaskDTO>> spawn;
            try {
                int writerPid = archived.get(15, TimeUnit.SECONDS);
                spawn = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                    waiting.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    return workProcessTaskService.spawnTasksForBatch(FACTORY, batch, PRODUCT);
                }));
                assertThat(waitsForWriter(spawn, waiting.get(5, TimeUnit.SECONDS), writerPid))
                        .as("补工序必须等待归档持有的批次锁").isTrue();
            } finally {
                allowCommit.countDown();
            }
            assertThatThrownBy(() -> spawn.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class)
                    .cause().isInstanceOfSatisfying(BusinessException.class, error -> {
                        assertThat(error.getCode()).isEqualTo(404);
                        assertThat(error.getErrorCode()).isEqualTo("WORKFLOW_RUNTIME_BATCH_NOT_FOUND");
                    });
            assertThat(tasks.existsByFactoryIdAndProductionBatchId(FACTORY, batch)).isFalse();
            assertThat(instances.findByFactoryIdAndProductionBatchId(FACTORY, batch)).isEmpty();
            return reversal.get(10, TimeUnit.SECONDS);
        }
    }

    private void assertWorkflowPinned(Long batchId) {
        ProductionBatch batch = batches.findByIdAndFactoryId(batchId, FACTORY).orElseThrow();
        assertThat(batch.getWorkflowSelectionMode()).isEqualTo(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        assertThat(batch.getSelectedWorkflowId()).isEqualTo(WORKFLOW_ID);
        assertThat(batch.getSelectedWorkflowRevisionId()).isEqualTo(REVISION_ID);
    }

    private void setCycleTimes(Long batchId, LocalDateTime start, int minutes) {
        assertThat(jdbc.update("UPDATE production_batches SET start_time=?, end_time=? WHERE id=?",
                start, start.plusMinutes(minutes), batchId)).isOne();
    }

    @ParameterizedTest
    @CsvSource({"zh-CN,false", "en-US,false", "it-IT,false", "zh-CN,true", "en-US,true", "it-IT,true"})
    void consumedOrShippedStockBlocksWithdrawal(String locale, boolean shipped) {
        String plan = plan();
        Long batch = reportWithLabor(plan, "stock-on-hand", 1);
        settle(plan, "stock");
        String stockId = receiveSettlement(plan, "stock");
        FinishedGoodsBatch stock = finishedGoods.findById(stockId).orElseThrow();
        if (shipped) {
            stock.setShippedQuantity(BigDecimal.ONE);
            finishedGoods.saveAndFlush(stock);
        } else {
            new TransactionTemplate(transactions).executeWithoutResult(status -> {
                finishedGoods.findById(stockId).orElseThrow().setStatus(FinishedGoodsBatch.Status.AVAILABLE);
            });
            finishedGoodsFeed.consumeForFeedStrict(FACTORY, IntermediateOwnershipGuard.Owner.COMPANY,
                    stock.getBatchNumber(), BigDecimal.ONE, "kg");
        }
        String code = shipped ? "FG_SHIPPED" : "FG_DOWNSTREAM_CONSUMED";
        String hint = shipped ? "reportReversal.shippedHint" : "reportReversal.finishedGoodsInUseHint";
        try (var ignored = RequestLocaleContext.bind(locale)) {
            assertThatThrownBy(() -> withdraw(batch)).isInstanceOfSatisfying(BusinessException.class, error -> {
                assertThat(error.getCode()).isEqualTo(409);
                assertThat(error.getErrorCode()).isEqualTo(code);
                assertThat(error.getActionHint()).isNotBlank().isEqualTo(ErrorMessages.textIn(locale, hint));
            });
        }
        assertThat(batches.findByIdAndFactoryId(batch, FACTORY)).isPresent();
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).hasSize(1);
        assertThat(finishedGoods.findById(stockId).orElseThrow().getStatus()).isNotEqualTo(FinishedGoodsBatch.Status.REVERSED);
    }

    @Test
    void anotherFactoryCannotSettleOrWithdrawThePlan() {
        String plan = plan();
        Long batch = reportWithLabor(plan, "tenant-scope", 1);
        try (var ignored = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(
                new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, OPERATOR, OTHER, "production_manager"))) {
            assertThatThrownBy(() -> planService.settleProduction(OTHER, plan, settlementRequest(plan, "foreign"), OPERATOR))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
        }
        settle(plan, "own-factory");
        assertThatThrownBy(() -> reversals.submitReversal(OTHER, batch, OPERATOR, "foreign"))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
        assertThat(rows.findByFactoryIdAndBatchId(FACTORY, batch)).hasSize(1);
    }

    /**
     * PLAN-ANCHOR-COLLISION-1202 终审 R-5: 同厂两个计划 id 前 8 位相同, 经真实写入口 (逐道保存 saveRow → postSfiOutput)
     * 各自产出回料 —— 落在各自的完整 id 锚上、两行, 互不叠加; 旧锚 (前 8 位) 上不产生行。
     */
    @Test
    void twoPlansSharingTheFirstEightCharactersPostStepOutputToSeparateAnchors() {
        String head = UUID.randomUUID().toString().substring(0, 8);
        String planA = plan(head + UUID.randomUUID().toString().substring(8));
        String planB = plan(head + UUID.randomUUID().toString().substring(8));
        String legacy = com.cretas.aims.service.wip.ClerkSemiAnchors.legacy(planA, REWORK);
        assertThat(legacy).as("前提: 旧锚相同")
                .isEqualTo(com.cretas.aims.service.wip.ClerkSemiAnchors.legacy(planB, REWORK));

        String anchorA = produceRework(planA);
        String anchorB = produceRework(planB);

        assertThat(anchorA).isEqualTo(com.cretas.aims.service.wip.ClerkSemiAnchors.current(planA, REWORK));
        assertThat(anchorB).isEqualTo(com.cretas.aims.service.wip.ClerkSemiAnchors.current(planB, REWORK))
                .isNotEqualTo(anchorA);
        assertThat(balance(anchorA)).isEqualByComparingTo("4");
        assertThat(balance(anchorB)).isEqualByComparingTo("4");
        assertThat(semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(FACTORY, legacy)).isEmpty();
    }

    /**
     * 终审 R-3: 同一计划既有修复前的旧锚行、又有修复后的新锚行。删掉旧锚那条逐道录入 → 冲销落在行上记下的旧锚,
     * 新锚那一行不动 (按当下重新推算只会指向新锚, 会冲错行)。阴性对照: 行上记的是别的计划的锚 ⇒ 409, 什么都不动。
     */
    @Test
    void deletingAStepRowReversesTheAnchorRecordedOnThatRow() {
        String plan = plan();
        String legacy = com.cretas.aims.service.wip.ClerkSemiAnchors.legacy(plan, REWORK);
        String current = com.cretas.aims.service.wip.ClerkSemiAnchors.current(plan, REWORK);
        wip.postClerkOutput(FACTORY, legacy, REWORK, new BigDecimal("3"), "kg", null, null, 1, true);
        savedSfiRow(plan, "old-step", legacy, "3");
        wip.postClerkOutput(FACTORY, current, REWORK, new BigDecimal("5"), "kg", null, null, 1, true);
        savedSfiRow(plan, "new-step", current, "5");
        assertThat(com.cretas.aims.service.wip.ClerkSemiAnchors.resolve(semi, plans, FACTORY, plan, REWORK))
                .as("前提: 按当下推算指向新锚").isEqualTo(current);

        sheet.deleteRow(FACTORY, plan, "old-step", OPERATOR);

        assertThat(balance(legacy)).as("旧锚那一笔被冲掉").isEqualByComparingTo("0");
        assertThat(balance(current)).as("新锚那一行不动").isEqualByComparingTo("5");

        String foreign = com.cretas.aims.service.wip.ClerkSemiAnchors.current(plan(), REWORK);
        wip.postClerkOutput(FACTORY, foreign, REWORK, new BigDecimal("2"), "kg", null, null, 1, true);
        savedSfiRow(plan, "foreign-step", foreign, "2");
        assertThatThrownBy(() -> sheet.deleteRow(FACTORY, plan, "foreign-step", OPERATOR))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(409);
                    assertThat(error.getErrorCode()).isEqualTo("SFI_ROW_ANCHOR_MISMATCH");
                    assertThat(error.getActionHint()).contains(foreign);
                });
        assertThat(balance(foreign)).isEqualByComparingTo("2");
        assertThat(balance(current)).isEqualByComparingTo("5");
    }

    /** 逐道保存后的纯库存行 (SAVED_SFI): 行上记下入库锚; 腌制道 ⇒ 产出成本诚实 null, 冲销只冲量。 */
    private void savedSfiRow(String plan, String key, String anchor, String qty) {
        var row = new com.cretas.aims.entity.processentry.ProcessSheetRow();
        row.setFactoryId(FACTORY);
        row.setPlanId(plan);
        row.setProcessCode("B330-CUT");
        row.setClientRowId(key);
        row.setBatchNumber(anchor);
        row.setRowStatus(com.cretas.aims.entity.processentry.ProcessSheetRow.STATUS_SAVED_SFI);
        row.setRowPayload("""
                {"clientRowId":"%s","processCode":"B330-CUT","processName":"腌制","productTypeId":"%s","unit":"kg","outputQuantity":%s,"finished":false}
                """.formatted(key, REWORK, qty));
        rows.saveAndFlush(row);
    }

    private BigDecimal balance(String anchor) {
        return semi.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(FACTORY, anchor).orElseThrow().computeBalance();
    }

    private Long reportWithLabor(String plan, String key, int workers) {
        var row = finished(key);
        var labor = new LaborSegment();
        labor.setStartTime("08:00");
        labor.setEndTime("09:00");
        labor.setWorkerCount(workers);
        row.setLaborSegments(List.of(labor));
        return sheet.submitRow(FACTORY, plan, row, OPERATOR).getBatchId();
    }

    private String receiveSettlement(String plan, String key) {
        var request = new ProductionWarehouseReceiptRequest();
        request.setIdempotencyKey(key + "-receipt-" + plan);
        request.setReceivedQuantity(new BigDecimal("7"));
        request.setQuantityUnit("kg");
        return planService.confirmWarehouseReceipt(FACTORY, plan, request, APPROVER).getFinishedGoodsBatchId();
    }

    private String plan() {
        return plan(UUID.randomUUID().toString());
    }

    private String plan(String id) {
        var plan = new ProductionPlan();
        plan.setId(id);
        plan.setFactoryId(FACTORY);
        plan.setPlanNumber("PLAN-" + UUID.randomUUID().toString().substring(0, 8)); // 同前缀两计划不能撞计划号唯一键
        plan.setProductTypeId(PRODUCT);
        plan.setPlannedQuantity(new BigDecimal("10"));
        plan.setPlannedUnit("kg");
        plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
        plan.setCreatedBy(OPERATOR);
        return plans.saveAndFlush(plan).getId();
    }

    private String workflowPlan() {
        String id = plan();
        String family = "B372-" + id;
        var recipe = new BomRecipe();
        recipe.setFactoryId(FACTORY);
        recipe.setRecipeCode(family);
        recipe.setProductTypeId(PRODUCT);
        recipe.setProductName(PRODUCT);
        recipe.setBomFamilyId(family);
        recipe.setWorkflowRevisionId(REVISION_ID);
        recipe.setWorkflowRevisionHash(REVISION_HASH);
        recipe.setTargetTerminalNodeId(TERMINAL);
        recipe.setOutputRole(BomRecipe.OutputRole.MAIN);
        recipe.setOutputUnit("kg");
        recipe.setOutputQuantityPerUnit(BigDecimal.ONE);
        recipe.setCostAllocationRatio(BigDecimal.ONE);
        recipe.setStatus(BomRecipe.Status.ACTIVE);
        String recipeId = recipes.saveAndFlush(recipe).getId();
        when(bomWorkflowRevisionService.resolveOutputCostPolicy(anyString(), any()))
                .thenReturn(BomWorkflowRevisionService.OutputCostPolicy.ALLOCATION_RATIO);

        ProductionPlan plan = plans.findByIdAndFactoryId(id, FACTORY).orElseThrow();
        plan.setStatus(ProductionPlanStatus.PENDING);
        plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
        plan.setSelectedWorkflowId(WORKFLOW_ID);
        plan.setSelectedWorkflowVersion(1);
        plan.setSelectedWorkflowRevisionId(REVISION_ID);
        plan.setSelectedWorkflowRevisionHash(REVISION_HASH);
        plan.setSelectedBomFamilyId(family);
        plan.setSelectedBomRecipeId(recipeId);
        plan.setSelectedBomVersion(1);
        plan.setSelectedBomRecipeIdsByProduct(Map.of(PRODUCT, recipeId));
        plan.setSelectedBomVersionsByProduct(Map.of(PRODUCT, 1));
        plan.setWorkflowOutputUnitsByProduct(Map.of(PRODUCT, "kg"));
        plan.setTargetFinishedGoodIds(List.of(PRODUCT));
        when(workflowRuntimeService.materializeIfActive(eq(FACTORY), anyLong(), eq(PRODUCT)))
                .thenAnswer(invocation -> {
                    Long batchId = invocation.getArgument(1);
                    var instance = instances.save(ProductionWorkflowInstance.create(FACTORY, batchId, PRODUCT,
                            WORKFLOW_ID, 1, "[]", "[]", LocalDateTime.now()));
                    var task = tasks.saveAndFlush(WorkProcessTask.builder().factoryId(FACTORY).productionBatchId(batchId)
                            .workflowInstanceId(instance.getId()).workflowNodeId("cut").workProcessId("B330-CUT")
                            .processOrder(1).productTypeId(PRODUCT).plannedUnit("kg").plannedQuantity(new BigDecimal("10"))
                            .assignedTo(OPERATOR).build());
                    runtimePort(task, WorkflowTaskPort.Direction.INPUT, "input", "SEMI_FINISHED", REWORK);
                    runtimePort(task, WorkflowTaskPort.Direction.OUTPUT, "main", "FINISHED_GOOD", PRODUCT);
                    return Optional.of(List.of());
                });
        return plans.saveAndFlush(plan).getId();
    }

    private String receiveWorkflowSettlement(String plan, String key) {
        var request = new ProductionWarehouseReceiptRequest();
        request.setIdempotencyKey(key + "-receipt-" + plan);
        var settlementOutput = planService.getSettlementPrefill(FACTORY, plan).getPrefill().getTerminalOutputs().getFirst();
        request.setOutputLines(List.of(ProductionWarehouseReceiptRequest.ReceiptLine.builder()
                .productTypeId(PRODUCT).batchNumber(settlementOutput.getBatchNumber())
                .receivedQuantity(new BigDecimal("7")).quantityUnit("kg").build()));
        return planService.confirmWarehouseReceipt(FACTORY, plan, request, APPROVER).getFinishedGoodsBatchId();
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
        try (var ignored = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(
                new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, OPERATOR, FACTORY, "production_manager"))) {
            planService.settleProduction(FACTORY, plan, settlementRequest(plan, key), OPERATOR);
        }
    }

    private ProductionSettlementRequest settlementRequest(String plan, String key) {
        return ProductionSettlementRequest.builder()
                .confirm(true).manualOverride(true).manualOverrideReason("legacy settlement reproduction")
                .idempotencyKey(key + "-" + plan).actualFinishedQuantity(new BigDecimal("7"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO).rawMaterialConsumptions(List.of())
                .semiFinishedConsumptions(List.of()).materialVarianceReason("无原料领用")
                .laborDeferredReason("工时稍后补录").laborSegments(List.of()).build();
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
