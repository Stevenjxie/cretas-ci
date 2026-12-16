package com.cretas.aims.integration;

import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;

import com.cretas.aims.config.datasource.PrimaryDataSourceConfig;
import com.cretas.aims.controller.QcSampleConsumptionController;
import com.cretas.aims.dto.processentry.MaterializeContext;
import com.cretas.aims.dto.processentry.ProcessChainEntryRequest.StepEntry;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.Candidate;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.Portion;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.RegisterRequest;
import com.cretas.aims.dto.quality.QcSampleConsumptionDTO.View;
import com.cretas.aims.entity.DisposalRecord;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.quality.QcReleaseRecord;
import com.cretas.aims.entity.quality.QcSampleConsumption.Disposition;
import com.cretas.aims.entity.quality.QcSampleConsumption.SampleType;
import com.cretas.aims.entity.quality.QcSampleConsumption.Status;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockPortion;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.UserModuleAccessRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.quality.QcSampleStockMovementRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.DisposalRecordService;
import com.cretas.aims.dto.inventory.WarehouseTransferReceiptRequest;
import com.cretas.aims.service.FuturePlanMatchingService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.impl.MaterialBatchServiceImpl;
import com.cretas.aims.service.impl.BatchConsumptionServiceImpl;
import com.cretas.aims.service.inventory.impl.TransferServiceImpl;
import com.cretas.aims.service.orchestration.BomExpansionService;
import com.cretas.aims.service.source.SourceIndividualService;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import com.cretas.aims.mapper.MaterialBatchMapper;
import com.cretas.aims.utils.ExcelUtil;
import org.flywaydb.core.Flyway;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.DisposalCostAccountingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.impl.QualityInspectionServiceImpl;
import com.cretas.aims.service.inventory.FinishedGoodsFeedService;
import com.cretas.aims.service.inventory.impl.ReturnOrderServiceImpl;
import com.cretas.aims.service.inventory.impl.WastageReportServiceImpl;
import com.cretas.aims.service.processentry.impl.ClerkProcessEntryServiceImpl;
import com.cretas.aims.service.processentry.impl.ProcessSheetServiceImpl;
import com.cretas.aims.service.voucher.VoucherService;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.quality.release.QcReleaseService;
import com.cretas.aims.service.quality.release.SemiQcHoldLots;
import com.cretas.aims.service.quality.sample.QcSampleConsumptionService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.service.wip.WipInventoryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.hibernate.Session;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.core.BaseConnection;
import org.postgresql.core.TransactionState;
import org.postgresql.util.PGobject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.orm.jpa.support.OpenEntityManagerInViewInterceptor;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 消耗性抽样扣库存: 真 PostgreSQL + 真 Hibernate + 真事务 + 生产的 {@link PrimaryDataSourceConfig}
 * (Hikari autoCommit=false)。表结构由 Hibernate 建, 本次新增的列和两张表删掉后用真迁移文件重建。
 *
 * <p>没有替身的部分: 三本库存账、登记 / 流水、配置、锁、约束、报损审批、质检放行判退、单位契约。
 * 替身只有与本题无关的边界: 工艺保密排除、岗位授权、凭证与会计期间 (另断言一张凭证都没落库)。
 */
@SpringBootTest(classes = QcSampleConsumptionPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=create", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.connection.provider_disables_autocommit=true",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=8"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class QcSampleConsumptionPostgresContractTest {

    private static final String FACTORY = "IT-QC-SAMPLE";
    private static final String OTHER = "IT-QC-SAMPLE-OTHER";
    private static final long OPERATOR = 9101L;
    private static final long BATCH = 501L;
    private static final long OTHER_BATCH = 502L;
    private static final long STAGE = 11L;
    private static final String SCHEMA = "qc_sample_" + UUID.randomUUID().toString().replace("-", "");
    private static final ObjectMapper JSON = new ObjectMapper().registerModule(new JavaTimeModule());
    /** 独立连接池 (autocommit), 只用于准备数据和读回核对。 */
    private static com.zaxxer.hikari.HikariDataSource outsidePool;
    private static JdbcTemplate outside;
    private static boolean schemaReady;

    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(HibernateJpaAutoConfiguration.class)
    @org.springframework.transaction.annotation.EnableTransactionManagement(proxyTargetClass = true)
    @ComponentScan("com.cretas.aims.service.quality.sample")
    @Import({com.cretas.aims.service.material.MaterialPreviewPrices.class,
            com.cretas.aims.security.PriceVisibility.class, FinishedGoodsRecallGuard.class,
            PrimaryDataSourceConfig.class, QcSampleConsumptionController.class, GlobalExceptionHandler.class,
            UnitContractServiceImpl.class, DisposalRecordService.class, DisposalCostAccountingService.class,
            QcReleaseService.class, SemiQcHoldLots.class,
            // N3-R2 F-3: 计划级放行 (真 bean; 召回记录查询桩成「无」, 只靠血缘召回扫描挡住)
            com.cretas.aims.service.quality.QualityDispositionInventoryService.class,
            com.cretas.aims.service.impl.MaterialBatchServiceImpl.class,
            com.cretas.aims.mapper.MaterialBatchMapper.class,
            com.cretas.aims.service.foodsafety.ccp.CcpOpenDeviationLookup.class,
            ProcessSheetServiceImpl.class, ClerkProcessEntryServiceImpl.class, QualityInspectionServiceImpl.class,
            WastageReportServiceImpl.class, ReturnOrderServiceImpl.class,
            BatchConsumptionServiceImpl.class, TransferServiceImpl.class,
            com.cretas.aims.service.inventory.impl.WarehouseLedgerTestConfiguration.class})
    static class Runtime {
        @Bean
        ObjectMapper objectMapper() {
            return JSON;
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"))
                + "?currentSchema=" + SCHEMA + "&stringtype=unspecified";
        String user = System.getenv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        var config = new com.zaxxer.hikari.HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(3);
        outsidePool = new com.zaxxer.hikari.HikariDataSource(config);
        outside = new JdbcTemplate(outsidePool);
        outside.execute("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> password);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @AfterAll
    static void dropSchema() {
        if (outsidePool != null) {
            try {
                outside.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
            } finally {
                outsidePool.close();
            }
        }
    }

    @Autowired private DataSource dataSource;
    @Autowired private EntityManagerFactory entityManagerFactory;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager entityManager;
    @Autowired private UserModuleAccessRepository moduleAccess;
    @Autowired private QcSampleConsumptionService service;
    @Autowired private QcSampleConsumptionController controller;
    @Autowired private GlobalExceptionHandler exceptionHandler;
    @Autowired private DisposalRecordService disposals;
    @Autowired private QcReleaseService releases;
    @Autowired private com.cretas.aims.service.MaterialBatchService materialService;
    @Autowired private com.cretas.aims.repository.UserRepository users;
    @Autowired private ProcessSheetServiceImpl sheet;
    @Autowired private ClerkProcessEntryServiceImpl clerk;
    @Autowired private QualityInspectionServiceImpl inspections;
    @Autowired private WastageReportServiceImpl wastage;
    @Autowired private MaterialBatchService batchService;
    @Autowired private BatchConsumptionServiceImpl productionConsumption;
    @Autowired private TransferServiceImpl transfers;
    @Autowired private ReturnOrderServiceImpl returns;
    @Autowired private FinishedGoodsBatchRepository finishedGoods;
    @Autowired private QcSampleStockMovementRepository movements;
    @Autowired private com.cretas.aims.service.inventory.InventoryLedgerService ledger;
    @Autowired private com.cretas.aims.repository.MaterialConsumptionRepository consumptions;
    @Autowired private com.cretas.aims.repository.MaterialBatchRepository materialBatches;
    @Autowired private com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository semiTransactions;
    @Autowired private com.cretas.aims.service.quality.QualityDispositionInventoryService dispositionInventory;
    @Autowired private com.cretas.aims.repository.quality.QcReleaseRecordRepository qcReleaseRecords;
    @Autowired private com.cretas.aims.repository.foodsafety.ProcessTimeLimitEventRepository timeLimitEvents;
    @MockBean private com.cretas.aims.service.quality.FactoryRecallService factoryRecallService;
    @MockBean private ProcessSecretAggregateExclusions aggregateExclusions;
    @MockBean private PermissionService permissionService;
    @MockBean private VoucherService voucherService;
    @MockBean private AccountingPeriodService accountingPeriodService;
    @MockBean private ArApService arApService;
    @MockBean private FinishedGoodsFeedService finishedGoodsFeed;
    @MockBean private WipInventoryService wipInventory;
    @MockBean private InventoryLowStockEventPublisher lowStockPublisher;
    @MockBean private com.cretas.aims.service.FuturePlanMatchingService futurePlanMatchingService;
    @MockBean private com.cretas.aims.service.warehouse.WarehouseLocationCatalog locationCatalog;
    @MockBean private com.cretas.aims.service.factory.WarehouseResolver warehouseResolver;
    @MockBean private com.cretas.aims.service.source.SourceIndividualService sourceIndividualService;
    @MockBean private com.cretas.aims.utils.ExcelUtil excelUtil;
    @MockBean private BomExpansionService bomExpansionService;

    @BeforeEach
    void setUp() throws Exception {
        if (!schemaReady) {
            outside.execute("DO $$ DECLARE r record; BEGIN "
                    + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                    + "WHERE contype = 'f' AND connamespace = '" + SCHEMA + "'::regnamespace LOOP "
                    + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
            outside.execute("DROP TABLE qc_sample_stock_movements, qc_sample_consumptions; "
                    + "ALTER TABLE finished_goods_batches DROP COLUMN sample_consumed_quantity");
            String migration = new ClassPathResource("db/flyway/V20261123_01__qc_sample_consumption.sql")
                    .getContentAsString(StandardCharsets.UTF_8);
            outside.execute(migration);
            outside.execute(migration);   // 可重放
            // N3-R2 B-1: 冲销流水的「退样记回隔离」标记列, 同样按真迁移建 (可重放)
            String marker = new ClassPathResource("db/flyway/V20261202_71__qc_sample_movement_return_quarantined.sql")
                    .getContentAsString(StandardCharsets.UTF_8);
            outside.execute(marker);
            outside.execute(marker);
            migrateLegacyAdjustmentQuantities();
            schemaReady = true;
        }
        outside.execute("TRUNCATE qc_sample_stock_movements, qc_sample_consumptions, finished_goods_batches, "
                + "material_batches, semi_finished_inventory, semi_finished_inventory_transactions, semi_qc_hold_lots, "
                + "qc_release_records, processing_stage_records, production_batches, material_consumptions, "
                + "factory_settings, disposal_records, material_batch_adjustments, finished_goods_adjustment_log, "
                + "batch_lineage_edges, production_reports, user_module_access, raw_material_types, "
                + "process_sheet_rows, process_sheet_row_change_log, production_plans, product_types, "
                + "quality_inspections, production_alerts, wastage_reports, return_orders, return_order_items, "
                + "recall_events, business_links, haccp_monitoring_records, internal_transfers, internal_transfer_items, "
                + "inventory_ledger_snapshots, accounting_periods, users, warehouse_transfer_movements, "
                + "factory_warehouses, factories RESTART IDENTITY");
        when(aggregateExclusions.forCurrentCaller(anyString(), anyString()))
                .thenReturn(ProcessSecretAggregateExclusions.Scope.EMPTY);
        when(permissionService.roleHasConfiguredPermission(any(), any(), any())).thenReturn(true);
        productionBatch(BATCH, FACTORY, "PLAN-1");
        productionBatch(OTHER_BATCH, OTHER, "PLAN-2");
        stage(STAGE, FACTORY, BATCH, "WEIGHT_CHECK");
        stage(12L, FACTORY, BATCH, "METAL_DETECTION");
        stage(21L, OTHER, OTHER_BATCH, "WEIGHT_CHECK");
        consuming(FACTORY, "WEIGHT_CHECK");
    }

    private void migrateLegacyAdjustmentQuantities() {
        outside.execute("""
                ALTER TABLE material_batch_adjustments ALTER adjustment_quantity TYPE numeric(10,2),
                    ALTER quantity_before TYPE numeric(10,2), ALTER quantity_after TYPE numeric(10,2);
                ALTER TABLE factory_stocktake_items ALTER system_qty TYPE numeric(12,4),
                    ALTER actual_qty TYPE numeric(12,4), ALTER difference_qty TYPE numeric(12,4);
                ALTER TABLE wastage_reports ALTER wastage_qty TYPE numeric(12,4);
                ALTER TABLE disposal_records ALTER disposal_quantity TYPE numeric(12,2);
                """);
        assertThat(quantityColumnTypes()).containsExactly(
                "12,2", "12,4", "12,4", "12,4", "10,2", "10,2", "10,2", "18,6", "12,4");
        insert("material_batch_adjustments", cols("id", "legacy-audit", "adjustment_quantity", new BigDecimal("0.81"),
                "quantity_before", new BigDecimal("1.23"), "quantity_after", new BigDecimal("2.04")));
        Flyway.configure().dataSource(dataSource).schemas(SCHEMA).defaultSchema(SCHEMA)
                .locations("classpath:db/flyway").baselineOnMigrate(true).baselineVersion("20261210.00")
                .target("20261210.01").load().migrate();
        assertThat(quantityColumnTypes()).hasSize(9).containsOnly("18,6");
        assertAuditQuantities("0.810000", "1.230000", "2.040000");
    }

    private List<String> quantityColumnTypes() {
        return outside.queryForList("""
                SELECT numeric_precision || ',' || numeric_scale FROM information_schema.columns
                WHERE table_schema = ? AND ((table_name = 'material_batch_adjustments'
                    AND column_name IN ('adjustment_quantity', 'quantity_before', 'quantity_after'))
                    OR (table_name = 'material_batches' AND column_name = 'receipt_quantity')
                    OR (table_name = 'factory_stocktake_items' AND column_name IN ('actual_qty', 'difference_qty', 'system_qty'))
                    OR (table_name = 'disposal_records' AND column_name = 'disposal_quantity')
                    OR (table_name = 'wastage_reports' AND column_name = 'wastage_qty'))
                ORDER BY table_name, column_name
                """, String.class, SCHEMA);
    }

    private void assertAuditQuantities(String delta, String before, String after) {
        BigDecimal deltaReadback = decimal("SELECT adjustment_quantity FROM material_batch_adjustments");
        BigDecimal beforeReadback = decimal("SELECT quantity_before FROM material_batch_adjustments");
        BigDecimal afterReadback = decimal("SELECT quantity_after FROM material_batch_adjustments");
        assertThat(deltaReadback).isEqualTo(new BigDecimal(delta));
        assertThat(beforeReadback).isEqualTo(new BigDecimal(before));
        assertThat(afterReadback).isEqualTo(new BigDecimal(after));
        assertThat(afterReadback.subtract(beforeReadback).abs()).isEqualByComparingTo(deltaReadback.abs());
    }

    @Test
    void rawAdjustmentPersistsExactStockAndAudit() {
        insert("raw_material_types", cols("id", "M1", "factory_id", FACTORY, "code", "M1", "name", "鸭", "unit", "kg",
                "tax_treatment", "TAXABLE"));
        insert("users", cols("id", OPERATOR, "factory_id", FACTORY, "username", "precision-operator"));
        ownedRaw("RAW-1", FACTORY, "1.628", "kg", "AVAILABLE");
        // Establish real opening stock before posting the loss. RAW is not a period receipt.
        outside.update("UPDATE material_batches SET created_by=?, inbound_date=? WHERE id='RAW-1'",
                OPERATOR, LocalDate.now().minusDays(1));
        batchService.adjustBatchQuantity(FACTORY, "RAW-1", new BigDecimal("0.814"), "test adjustment", OPERATOR);
        assertThat(decimal("SELECT receipt_quantity FROM material_batches WHERE id='RAW-1'"))
                .isEqualTo(new BigDecimal("0.814000"));
        assertAuditQuantities("0.814000", "1.628000", "0.814000");
        LocalDate today = LocalDate.now();
        var line = ledger.getLedger(FACTORY, today, today, "M1").get(0);
        assertThat(line.getOpeningQty()).isEqualByComparingTo("1.628");
        assertThat(line.getClosingQty()).isEqualByComparingTo("0.814");
        assertThat(line.getStocktakeLossQty()).isEqualByComparingTo("0.814");
        assertThat(line.getStocktakeProfitQty()).isEqualByComparingTo("0");
    }

    @Test
    void rawDisposalApprovalPreservesExactQuantityAndAudit() {
        material("RAW-1", FACTORY, "RAW", "1.628", "kg", "AVAILABLE");
        var record = new DisposalRecord();
        record.setFactoryId(FACTORY);
        record.setMaterialBatchId("RAW-1");
        record.setDisposalType("SCRAP");
        record.setDisposalQuantity(new BigDecimal("0.814"));
        Long id = disposals.createDisposalRecord(record).getId();
        assertThat(decimal("SELECT disposal_quantity FROM disposal_records WHERE id=" + id))
                .isEqualTo(new BigDecimal("0.814000"));
        disposals.approveDisposal(FACTORY, id, 7, "财务", "finance_manager");
        assertThat(materialBatches.findById("RAW-1").orElseThrow().getCurrentQuantity())
                .isEqualTo(new BigDecimal("0.814000"));
        assertAuditQuantities("-0.814000", "1.628000", "0.814000");
    }

    @Test
    void rawWastageApprovalPreservesExactQuantityAndAudit() {
        material("RAW-1", FACTORY, "RAW", "1.628", "kg", "AVAILABLE");
        wastageReport();
        outside.update("UPDATE wastage_reports SET wastage_qty=0.814 WHERE id='WASTE-1'");
        wastage.approve("WASTE-1", FACTORY, OPERATOR, "finance_manager");
        assertThat(materialBatches.findById("RAW-1").orElseThrow().getCurrentQuantity())
                .isEqualTo(new BigDecimal("0.814000"));
        assertAuditQuantities("-0.814000", "1.628000", "0.814000");
    }

    @Test
    void stagedDispatchAndPartialReceiptMatchBatchesBeforeConfirmation() {
        LocalDate today = LocalDate.now();
        Long item = prepareStagedTransfer(today);
        transfers.dispatchWarehouseTransfer(FACTORY, "INV-STAGED", OPERATOR);
        assertStagedLedger(today, "10", "0.814", "0", "9.186");
        // The current balance includes today's dispatch, but the previous period closing does not.
        assertStagedLedger(today.minusDays(1), "10", "0", "0", "10");

        transfers.receiveWarehouseTransfer(FACTORY, "INV-STAGED", OPERATOR,
                new WarehouseTransferReceiptRequest(UUID.randomUUID(), Map.of(item, new BigDecimal("0.314"))));
        assertThat(text("SELECT status FROM internal_transfers WHERE id='INV-STAGED'")).isEqualTo("SHIPPED");
        assertStagedLedger(today, "10", "0.814", "0.314", "9.500");
    }

    @Test
    void crossMonthConfirmationMovesStockOnActualDispatchAndReceiptDates() {
        LocalDate today = LocalDate.now();
        LocalDate shipDay = today.withDayOfMonth(1).minusDays(1);
        Long item = prepareStagedTransfer(shipDay);
        transfers.dispatchWarehouseTransfer(FACTORY, "INV-STAGED", OPERATOR);
        // Historical rows can have only the required consumption_time field populated.
        outside.update("UPDATE material_consumptions SET consumed_at=NULL, consumption_time=? WHERE source_type='TRANSFER_OUT'",
                shipDay.atTime(23, 59, 59, 500_000_000));
        outside.update("UPDATE internal_transfers SET shipped_at=? WHERE id='INV-STAGED'", shipDay.atTime(23, 59, 59));
        assertStagedLedger(shipDay, "10", "0.814", "0", "9.186");

        transfers.receiveWarehouseTransfer(FACTORY, "INV-STAGED", OPERATOR,
                new WarehouseTransferReceiptRequest(UUID.randomUUID(), Map.of(item, new BigDecimal("0.814"))));
        assertThat(text("SELECT status FROM internal_transfers WHERE id='INV-STAGED'")).isEqualTo("CONFIRMED");
        assertStagedLedger(shipDay, "10", "0.814", "0", "9.186");
        assertStagedLedger(today, "9.186", "0", "0.814", "10");
    }

    private Long prepareStagedTransfer(LocalDate shipDay) {
        insert("factories", cols("id", FACTORY, "name", "Inventory transfer fixture", "type", "FACTORY", "is_active", true));
        insert("raw_material_types", cols("id", "M1", "factory_id", FACTORY, "code", "M1", "name", "鸭", "unit", "kg",
                "tax_treatment", "TAXABLE"));
        insert("factory_warehouses", cols("id", "FROM-WH", "factory_id", FACTORY, "code", "FROM-WH", "type", "RAW", "is_active", true));
        insert("factory_warehouses", cols("id", "TO-WH", "factory_id", FACTORY, "code", "TO-WH", "type", "WIP", "is_active", true));
        material("RAW-1", FACTORY, "RAW", "10", "kg", "AVAILABLE");
        outside.update("UPDATE material_batches SET warehouse_id='FROM-WH', ownership='COMPANY_OWNED', inbound_date=? WHERE id='RAW-1'",
                shipDay.minusDays(2));
        insert("internal_transfers", cols("id", "INV-STAGED", "transfer_number", "INV-STAGED", "status", "APPROVED",
                "transfer_type", "WAREHOUSE_TO_WAREHOUSE", "source_factory_id", FACTORY, "target_factory_id", FACTORY,
                "source_warehouse_id", "FROM-WH", "target_warehouse_id", "TO-WH", "transfer_date", shipDay,
                "vflag", "UNCREATED"));
        insert("internal_transfer_items", cols("transfer_id", "INV-STAGED", "item_type", "RAW_MATERIAL",
                "source_batch_id", "RAW-1", "material_type_id", "M1", "quantity", new BigDecimal("0.814"), "unit", "kg"));
        return outside.queryForObject("SELECT id FROM internal_transfer_items WHERE transfer_id='INV-STAGED'", Long.class);
    }

    private void assertStagedLedger(LocalDate date, String opening, String out, String in, String closing) {
        var line = ledger.getLedger(FACTORY, date, date, "M1").get(0);
        assertThat(line.getClosingQty()).as("closing at %s", date).isEqualByComparingTo(closing);
        assertThat(line.getOpeningQty()).isEqualByComparingTo(opening);
        assertThat(line.getTransferOutQty()).isEqualByComparingTo(out);
        assertThat(line.getTransferInQty()).isEqualByComparingTo(in);
        assertThat(line.getOutboundProductionQty()).isEqualByComparingTo("0");
        BigDecimal batchStockAtDate = outside.queryForObject("""
                SELECT sum(b.receipt_quantity - b.used_quantity + COALESCE((
                    SELECT sum(c.quantity) FROM material_consumptions c WHERE c.factory_id=b.factory_id AND c.batch_id=b.id
                      AND c.source_type='TRANSFER_OUT' AND COALESCE(c.consumed_at,c.consumption_time)>=?
                ),0)) FROM material_batches b WHERE b.factory_id=? AND b.material_type_id='M1' AND b.inbound_date<=?
                """, BigDecimal.class, date.plusDays(1).atStartOfDay(), FACTORY, date);
        assertThat(line.getClosingQty()).isEqualByComparingTo(batchStockAtDate);
    }

    @Test
    void historicalConfirmedTransferWithoutConsumptionKeepsBothLedgerColumns() {
        LocalDate day = LocalDate.of(2026, 8, 11);
        insert("raw_material_types", cols("id", "M1", "factory_id", FACTORY, "code", "M1", "name", "鸭", "unit", "kg",
                "tax_treatment", "TAXABLE"));
        insert("accounting_periods", cols("id", "PERIOD-OLD", "factory_id", FACTORY, "year", 2026,
                "month", 7, "status", "CLOSED"));
        insert("inventory_ledger_snapshots", cols("id", "SNAP-OLD", "factory_id", FACTORY, "material_type_id", "M1",
                "accounting_period_id", "PERIOD-OLD", "snapshot_type", "PERIOD_CLOSE", "closing_qty", BigDecimal.TEN));
        ownedRaw("RAW-OLD", FACTORY, "10", "kg", "AVAILABLE");
        ownedRaw("RAW-TARGET", FACTORY, "2", "kg", "AVAILABLE");
        outside.update("UPDATE material_batches SET inbound_date=?, used_quantity=2 WHERE id='RAW-OLD'", day.minusDays(1));
        outside.update("UPDATE material_batches SET inbound_date=? WHERE id='RAW-TARGET'", day);
        insert("internal_transfers", cols("id", "INV-OLD", "transfer_number", "INV-OLD", "status", "CONFIRMED",
                "transfer_type", "WAREHOUSE_TO_WAREHOUSE", "source_factory_id", FACTORY, "target_factory_id", FACTORY,
                "source_warehouse_id", "FROM-WH", "target_warehouse_id", "TO-WH", "transfer_date", day,
                "vflag", "UNCREATED"));
        insert("internal_transfer_items", cols("transfer_id", "INV-OLD", "item_type", "RAW_MATERIAL",
                "material_type_id", "M1", "quantity", new BigDecimal("2"), "unit", "kg",
                "source_batch_id", "RAW-OLD", "target_batch_id", "RAW-TARGET"));
        var line = ledger.getLedger(FACTORY, day, day, "M1").get(0);
        assertThat(line.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(line.getTransferInQty()).isEqualByComparingTo("2");
        assertThat(line.getTransferOutQty()).isEqualByComparingTo("2");
        assertThat(line.getClosingQty()).isEqualByComparingTo("10");
        assertThat(line.getCustomerClosingQty()).isZero();
        outside.update("UPDATE internal_transfer_items SET source_batch_id=NULL WHERE transfer_id='INV-OLD'");
        var unallocated = ledger.getLedger(FACTORY, day, day, "M1").getFirst();
        assertThat(unallocated.isQuantityUnknown()).isTrue();
        assertThat(unallocated.isAmountUnknown()).isTrue();
        assertThat(unallocated.getUnknownReason()).isEqualTo("OWNERSHIP_UNRESOLVED");
        outside.update("UPDATE internal_transfer_items SET source_batch_id='RAW-OLD' WHERE transfer_id='INV-OLD'");
        Long legacyItem = outside.queryForObject("SELECT id FROM internal_transfer_items WHERE transfer_id='INV-OLD'", Long.class);
        insert("warehouse_transfer_movements", cols("factory_id", FACTORY, "transfer_id", "INV-OLD", "transfer_item_id", legacyItem,
                "kind", "DISPATCH", "operation_id", "old-op", "request_key", "old-partial", "source_batch_id", "RAW-OLD",
                "quantity", BigDecimal.ONE, "unit", "kg", "created_at", day.atTime(10, 0)));
        assertThatThrownBy(() -> ledger.getLedger(FACTORY, day, day, "M1"))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("INVENTORY_LEDGER_TRANSFER_INCOMPLETE"));
        outside.update("DELETE FROM warehouse_transfer_movements WHERE request_key='old-partial'");
        insert("material_consumptions", cols("factory_id", FACTORY, "batch_id", "RAW-OLD",
                "source_type", "TRANSFER_OUT", "quantity", BigDecimal.ONE, "consumed_at", day.atTime(12, 0),
                "notes", "调拨出库 INV-OLD"));
        assertThatThrownBy(() -> ledger.getLedger(FACTORY, day, day, "M1"))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("INVENTORY_LEDGER_TRANSFER_INCOMPLETE"));
        outside.update("UPDATE material_consumptions SET quantity=2 WHERE source_type='TRANSFER_OUT'");
        var nullTyped = ledger.getLedger(FACTORY, day, day, "M1").get(0);
        assertThat(nullTyped.getTransferOutQty()).isEqualByComparingTo("2");
        assertThat(nullTyped.getClosingQty()).isEqualByComparingTo("10");
        outside.update("UPDATE material_batches SET deleted_at=? WHERE id='RAW-OLD'", java.time.LocalDateTime.now());
        var nullTypedDeletedBatch = ledger.getLedger(FACTORY, day, day, "M1").get(0);
        assertThat(nullTypedDeletedBatch.getTransferOutQty()).isEqualByComparingTo("2");
        assertThat(nullTypedDeletedBatch.getClosingQty()).isEqualByComparingTo("10");
        outside.update("UPDATE material_batches SET deleted_at=NULL WHERE id='RAW-OLD'");
        outside.update("DELETE FROM material_consumptions WHERE source_type='TRANSFER_OUT'");
        insert("material_consumptions", cols("factory_id", FACTORY, "batch_id", "RAW-OLD", "material_type_id", "M1",
                "source_type", "TRANSFER_OUT", "quantity", new BigDecimal("2"), "consumed_at", day.atTime(12, 0),
                "notes", "调拨出库 INV-OLD"));
        var traced = ledger.getLedger(FACTORY, day, day, "M1").get(0);
        assertThat(traced.getTransferOutQty()).isEqualByComparingTo("2");
        assertThat(traced.getClosingQty()).isEqualByComparingTo("10");
        outside.update("DELETE FROM material_consumptions WHERE source_type='TRANSFER_OUT'");
        outside.update("UPDATE internal_transfer_items SET item_type='PACKAGING_MATERIAL' WHERE transfer_id='INV-OLD'");
        ownedRaw("DELETED-RAW", FACTORY, "1", "kg", "AVAILABLE");
        outside.update("UPDATE material_batches SET deleted_at=? WHERE id='DELETED-RAW'", java.time.LocalDateTime.now());
        insert("material_consumptions", cols("factory_id", FACTORY, "batch_id", "DELETED-RAW", "material_type_id", "M1",
                "source_type", "TRANSFER_OUT", "quantity", BigDecimal.ONE, "consumed_at", day.atTime(12, 0),
                "notes", "调拨出库 INV-OLD"));
        insert("material_consumptions", cols("factory_id", FACTORY, "batch_id", "RAW-OLD", "material_type_id", "M1",
                "source_type", "TRANSFER_OUT", "quantity", BigDecimal.ONE, "consumed_at", day.atTime(12, 0),
                "notes", "调拨出库 INV-OLD"));
        var packaging = ledger.getLedger(FACTORY, day, day, "M1").get(0);
        assertThat(packaging.getTransferOutQty()).isEqualByComparingTo("2");
        assertThat(packaging.getClosingQty()).isEqualByComparingTo("10");
        LocalDate later = LocalDate.of(2026, 8, 15);
        outside.update("DELETE FROM material_consumptions WHERE source_type='TRANSFER_OUT'");
        outside.update("UPDATE internal_transfers SET transfer_date=?, shipped_at=? WHERE id='INV-OLD'",
                day, later.atTime(12, 0));
        outside.update("UPDATE material_batches SET inbound_date=? WHERE id='RAW-TARGET'", later);
        var backdated = ledger.getLedger(FACTORY, later, later, "M1").get(0);
        assertThat(backdated.getTransferOutQty()).isEqualByComparingTo("2");
        assertThat(backdated.getTransferInQty()).isEqualByComparingTo("2");
        assertThat(backdated.getClosingQty()).isEqualByComparingTo("10");
    }

    @Test
    void giftReceiptUsesOriginalQuantityAfterStockAdjustment() {
        LocalDate day = LocalDate.now();
        insert("raw_material_types", cols("id", "M1", "factory_id", FACTORY, "code", "M1", "name", "鸭", "unit", "kg", "tax_treatment", "TAXABLE"));
        material("GIFT-1", FACTORY, "FREE_GIFT", "11", "kg", "AVAILABLE");
        outside.update("UPDATE material_batches SET inbound_date=?, original_receipt_quantity=10, unit_price=0 WHERE id='GIFT-1'", day);
        insert("material_batch_adjustments", cols("id", "GIFT-ADJ", "material_batch_id", "GIFT-1",
                "adjustment_type", "correction", "adjustment_quantity", BigDecimal.ONE,
                "quantity_before", BigDecimal.TEN, "quantity_after", new BigDecimal("11"),
                "adjustment_time", day.atTime(12, 0), "adjusted_by", OPERATOR, "reason", "fixture"));
        var line = ledger.getLedger(FACTORY, day, day, "M1").get(0);
        assertThat(line.getInboundQty()).isEqualByComparingTo("10");
        assertThat(line.getAdjustQty()).isEqualByComparingTo("1");
        assertThat(line.getClosingQty()).isEqualByComparingTo("11");
        outside.update("UPDATE material_batches SET original_receipt_quantity=NULL WHERE id='GIFT-1'");
        assertThatThrownBy(() -> ledger.getLedger(FACTORY, day, day, "M1"))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("INVENTORY_LEDGER_GIFT_INCOMPLETE"));
    }

    @Test
    void noSnapshotLegacyTransferNeedsAllocationEvidenceAndRebuildsMovementOnly() {
        LocalDate day = LocalDate.now();
        insert("raw_material_types", cols("id", "M1", "factory_id", FACTORY, "code", "M1", "name", "鸭", "unit", "kg", "tax_treatment", "TAXABLE"));
        ownedRaw("LEGACY-SOURCE", FACTORY, "10", "kg", "AVAILABLE");
        ownedRaw("LEGACY-TARGET", FACTORY, "2", "kg", "AVAILABLE");
        outside.update("UPDATE material_batches SET inbound_date=?, used_quantity=2 WHERE id='LEGACY-SOURCE'", day.minusDays(1));
        outside.update("UPDATE material_batches SET inbound_date=? WHERE id='LEGACY-TARGET'", day);
        insert("internal_transfers", cols("id", "LEGACY-T", "transfer_number", "LEGACY-T", "status", "CONFIRMED",
                "transfer_type", "WAREHOUSE_TO_WAREHOUSE", "source_factory_id", FACTORY, "target_factory_id", FACTORY,
                "source_warehouse_id", "FROM-WH", "target_warehouse_id", "TO-WH", "transfer_date", day, "vflag", "UNCREATED"));
        insert("internal_transfer_items", cols("transfer_id", "LEGACY-T", "item_type", "RAW_MATERIAL", "material_type_id", "M1",
                "quantity", new BigDecimal("2"), "unit", "kg", "source_batch_id", "LEGACY-SOURCE", "target_batch_id", "LEGACY-TARGET"));
        assertThatThrownBy(() -> ledger.getLedger(FACTORY, day, day, "M1"))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("INVENTORY_LEDGER_TRANSFER_INCOMPLETE"));
        Long itemId = outside.queryForObject("SELECT id FROM internal_transfer_items WHERE transfer_id='LEGACY-T'", Long.class);
        insert("warehouse_transfer_movements", cols("factory_id", FACTORY, "transfer_id", "LEGACY-T", "transfer_item_id", itemId,
                "kind", "DISPATCH", "operation_id", "legacy-op", "request_key", "legacy-key", "source_batch_id", "LEGACY-SOURCE",
                "quantity", BigDecimal.ONE, "unit", "kg", "created_at", day.atTime(10, 0)));
        assertThatThrownBy(() -> ledger.getLedger(FACTORY, day, day, "M1"))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("INVENTORY_LEDGER_TRANSFER_INCOMPLETE"));
        outside.update("UPDATE warehouse_transfer_movements SET quantity=2 WHERE request_key='legacy-key'");
        var line = ledger.getLedger(FACTORY, day, day, "M1").get(0);
        assertThat(line.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(line.getTransferOutQty()).isEqualByComparingTo("2");
        assertThat(line.getTransferInQty()).isEqualByComparingTo("2");
        assertThat(line.getClosingQty()).isEqualByComparingTo("10");
    }

    @Test
    void noSnapshotTransferWithTwoMaterialsDoesNotCrossMatchConsumption() {
        LocalDate day = LocalDate.now();
        insert("raw_material_types", cols("id", "M1", "factory_id", FACTORY, "code", "M1", "name", "鸭", "unit", "kg", "tax_treatment", "TAXABLE"));
        insert("raw_material_types", cols("id", "M2", "factory_id", FACTORY, "code", "M2", "name", "鸡", "unit", "kg", "tax_treatment", "TAXABLE"));
        ownedRaw("MULTI-1", FACTORY, "10", "kg", "AVAILABLE");
        ownedRaw("MULTI-2", FACTORY, "10", "kg", "AVAILABLE");
        outside.update("UPDATE material_batches SET inbound_date=?, used_quantity=2 WHERE id='MULTI-1'", day.minusDays(1));
        outside.update("UPDATE material_batches SET material_type_id='M2', inbound_date=?, used_quantity=3 WHERE id='MULTI-2'", day.minusDays(1));
        insert("internal_transfers", cols("id", "MULTI-T", "transfer_number", "MULTI-T", "status", "CONFIRMED",
                "transfer_type", "WAREHOUSE_TO_WAREHOUSE", "source_factory_id", FACTORY, "target_factory_id", FACTORY,
                "source_warehouse_id", "FROM-WH", "target_warehouse_id", "TO-WH", "transfer_date", day, "vflag", "UNCREATED"));
        insert("internal_transfer_items", cols("transfer_id", "MULTI-T", "item_type", "RAW_MATERIAL", "material_type_id", "M1",
                "quantity", new BigDecimal("2"), "unit", "kg", "source_batch_id", "MULTI-1"));
        insert("internal_transfer_items", cols("transfer_id", "MULTI-T", "item_type", "RAW_MATERIAL", "material_type_id", "M2",
                "quantity", new BigDecimal("3"), "unit", "kg", "source_batch_id", "MULTI-2"));
        insert("material_consumptions", cols("factory_id", FACTORY, "batch_id", "MULTI-1", "material_type_id", "M1",
                "source_type", "TRANSFER_OUT", "quantity", new BigDecimal("2"), "consumed_at", day.atTime(10, 0), "notes", "调拨出库 MULTI-T"));
        insert("material_consumptions", cols("factory_id", FACTORY, "batch_id", "MULTI-2", "material_type_id", "M2",
                "source_type", "TRANSFER_OUT", "quantity", new BigDecimal("3"), "consumed_at", day.atTime(10, 0), "notes", "调拨出库 MULTI-T"));
        var line = ledger.getLedger(FACTORY, day, day, "M1").get(0);
        assertThat(line.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(line.getTransferOutQty()).isEqualByComparingTo("2");
        assertThat(line.getClosingQty()).isEqualByComparingTo("8");
    }

    @Test
    void sameFactoryTransferNetZeroAndProductionConsumptionStillCounts() {
        LocalDate today = LocalDate.now();
        LocalDate previousMonth = today.minusMonths(1);
        insert("raw_material_types", cols("id", "M1", "factory_id", FACTORY, "code", "M1", "name", "鸭", "unit", "kg",
                "tax_treatment", "TAXABLE"));
        insert("accounting_periods", cols("id", "PERIOD-INV", "factory_id", FACTORY, "year", previousMonth.getYear(),
                "month", previousMonth.getMonthValue(), "status", "CLOSED"));
        insert("inventory_ledger_snapshots", cols("id", "SNAP-INV", "factory_id", FACTORY, "material_type_id", "M1",
                "accounting_period_id", "PERIOD-INV", "snapshot_type", "PERIOD_CLOSE", "closing_qty", BigDecimal.TEN,
                "closing_amount", new BigDecimal("100")));
        ownedRaw("RAW-1", FACTORY, "10", "kg", "AVAILABLE");
        outside.update("UPDATE material_batches SET warehouse_id='FROM-WH', inbound_date=? WHERE id='RAW-1'", today.minusDays(2));
        insert("internal_transfers", cols("id", "INV-TRANSFER", "transfer_number", "INV-TRANSFER", "status", "APPROVED",
                "transfer_type", "WAREHOUSE_TO_WAREHOUSE", "source_factory_id", FACTORY, "target_factory_id", FACTORY,
                "source_warehouse_id", "FROM-WH", "target_warehouse_id", "TO-WH", "transfer_date", today,
                "vflag", "UNCREATED"));
        insert("internal_transfer_items", cols("transfer_id", "INV-TRANSFER", "item_type", "RAW_MATERIAL",
                "material_type_id", "M1", "quantity", new BigDecimal("0.814"), "unit", "kg"));
        transfers.confirmTransfer(FACTORY, "INV-TRANSFER", OPERATOR);
        assertThat(decimal("SELECT quantity FROM material_consumptions WHERE source_type='TRANSFER_OUT'"))
                .isEqualByComparingTo("0.814");
        assertThat(decimal("SELECT receipt_quantity FROM material_batches WHERE source_doc_id='INV-TRANSFER'"))
                .isEqualByComparingTo("0.814");
        assertThat(decimal("SELECT sum(receipt_quantity-used_quantity) FROM material_batches"))
                .isEqualByComparingTo("10");

        var moved = ledger.getLedger(FACTORY, today, today, "M1").get(0);
        assertThat(moved.getTransferInQty()).isEqualByComparingTo("0.814");
        assertThat(moved.getTransferOutQty()).isEqualByComparingTo("0.814");
        assertThat(moved.getOutboundProductionQty()).isEqualByComparingTo("0");
        assertThat(moved.getClosingQty()).isEqualByComparingTo("10");
        assertThat(moved.getClosingAmount()).isEqualByComparingTo("100");
        var rolled = ledger.getLedger(FACTORY, today.plusDays(1), today.plusDays(1), "M1").get(0);
        assertThat(rolled.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(rolled.getOpeningAmount()).isEqualByComparingTo("100");

        insert("material_consumptions", cols("factory_id", FACTORY, "batch_id", "RAW-1", "material_type_id", "M1",
                "source_type", "TRANSFER_IN", "quantity", new BigDecimal("0.814"), "consumed_at", today.atTime(10, 0)));
        when(warehouseResolver.resolveWorkshopId(FACTORY)).thenReturn("TO-WH");
        productionConsumption.adjustConsumption(FACTORY, BATCH, "M1", new BigDecimal("0.10"), "actual production issue");
        assertThat(decimal("SELECT quantity FROM material_consumptions WHERE source_type='ADJUSTMENT'"))
                .isEqualByComparingTo("0.10");
        consumption(FACTORY, BATCH, "RAW-1", "0.025");
        outside.update("UPDATE material_consumptions SET source_type=NULL, consumed_at=? "
                + "WHERE production_batch_id=? AND quantity=0.025", today.atTime(23, 59, 59, 500_000_000), BATCH);
        // The legacy consumption record represents a posted issue, not just an audit row.
        outside.update("UPDATE material_batches SET used_quantity=used_quantity+0.025 WHERE id='RAW-1'");
        var consumed = ledger.getLedger(FACTORY, today, today, "M1").get(0);
        assertThat(consumed.getOutboundProductionQty()).isEqualByComparingTo("0.125");
        assertThat(consumed.getClosingQty()).isEqualByComparingTo("9.875");
        outside.update("DELETE FROM inventory_ledger_snapshots WHERE id='SNAP-INV'");
        var withoutSnapshot = ledger.getLedger(FACTORY, today, today, "M1").get(0);
        assertThat(withoutSnapshot.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(withoutSnapshot.getClosingQty()).isEqualByComparingTo("9.875");
        assertThat(withoutSnapshot.getTransferOutQty()).isEqualByComparingTo("0.814");
        assertThat(withoutSnapshot.getOutboundProductionQty()).isEqualByComparingTo("0.125");
        assertThat(withoutSnapshot.getClosingQty()).isEqualByComparingTo(
                decimal("SELECT sum(receipt_quantity-used_quantity) FROM material_batches"));
        // Both dispatch and production consumption occur after the requested opening date.
        var laterMovements = ledger.getLedger(FACTORY, today.minusDays(1), today, "M1").get(0);
        assertThat(laterMovements.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(laterMovements.getTransferOutQty()).isEqualByComparingTo("0.814");
        assertThat(laterMovements.getOutboundProductionQty()).isEqualByComparingTo("0.125");
        assertThat(laterMovements.getClosingQty()).isEqualByComparingTo("9.875");
        outside.update("UPDATE material_consumptions SET material_type_id=NULL WHERE source_type='TRANSFER_OUT'");
        var legacyNullMaterial = ledger.getLedger(FACTORY, today, today, "M1").get(0);
        assertThat(legacyNullMaterial.getTransferOutQty()).isEqualByComparingTo("0.814");
        assertThat(legacyNullMaterial.getClosingQty()).isEqualByComparingTo("9.875");
        outside.update("UPDATE material_consumptions SET material_type_id='M1' WHERE source_type='TRANSFER_OUT'");

        // No snapshot: the current balance includes later sample and adjustment movements too.
        View sample = register("ledger-sample", StockType.MATERIAL_BATCH, "RAW-1", "0.250001", "kg");
        service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR);
        BigDecimal beforeAdjustment = decimal("SELECT receipt_quantity FROM material_batches WHERE id='RAW-1'");
        outside.update("UPDATE material_batches SET receipt_quantity=receipt_quantity-0.5, reserved_quantity=0.1 WHERE id='RAW-1'");
        insert("material_batch_adjustments", cols("id", "INV-ADJ", "material_batch_id", "RAW-1",
                "adjustment_type", "loss", "adjustment_quantity", new BigDecimal("0.5"),
                "quantity_before", beforeAdjustment, "quantity_after", beforeAdjustment.subtract(new BigDecimal("0.5")),
                "adjustment_time", java.time.LocalDateTime.now(), "adjusted_by", OPERATOR, "reason", "fixture"));
        var withMovements = ledger.getLedger(FACTORY, today, today, "M1").get(0);
        assertThat(withMovements.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(withMovements.getClosingQty()).isEqualByComparingTo("9.124999");
        assertThat(withMovements.getClosingQty()).isEqualByComparingTo(
                decimal("SELECT sum(receipt_quantity-used_quantity) FROM material_batches"));
        outside.update("UPDATE qc_sample_stock_movements SET occurred_at=? WHERE stock_id='RAW-1'",
                today.plusDays(1).atTime(10, 0));
        outside.update("UPDATE material_batch_adjustments SET adjustment_time=? WHERE id='INV-ADJ'",
                today.plusDays(1).atTime(11, 0));
        var throughToday = ledger.getLedger(FACTORY, today, today, "M1").get(0);
        assertThat(throughToday.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(throughToday.getClosingQty()).isEqualByComparingTo("9.875");
        assertThat(ledger.getLedger(FACTORY, today, today.plusDays(1), "M1").get(0).getClosingQty())
                .isEqualByComparingTo("9.124999");
    }

    // ------------------------------------------------------------------ 默认不扣

    @Test
    void offByDefaultChangesNothingAndLeavesResponsesAsBefore() throws Exception {
        goods("FG-1", FACTORY, "10", "kg");
        outside.update("DELETE FROM factory_settings");
        String before = JSON.writeValueAsString(finishedGoods.findById("FG-1").orElseThrow());

        assertThat(service.consumingTypes(FACTORY)).isEmpty();
        assertRejected("QC_SAMPLE_NOT_CONSUMING", () -> register("r-off", StockType.FINISHED_GOODS, "FG-1", "2", "kg"));
        insert("factory_settings", cols("factory_id", FACTORY,
                "production_settings", "{\"qcSampleConsumptionByType\":{\"WEIGHT_CHECK\":false}}"));
        assertRejected("QC_SAMPLE_NOT_CONSUMING", () -> register("r-off2", StockType.FINISHED_GOODS, "FG-1", "2", "kg"));

        assertThat(count("qc_sample_consumptions")).isZero();
        assertThat(count("qc_sample_stock_movements")).isZero();
        assertThat(JSON.writeValueAsString(finishedGoods.findById("FG-1").orElseThrow())).isEqualTo(before)
                .doesNotContain("sampleConsumed");
        // 阳性对照: 同一条登记在打开配置后能成功, 上面的「没发生」才有意义
        consuming(FACTORY, "WEIGHT_CHECK");
        register("r-on", StockType.FINISHED_GOODS, "FG-1", "2", "kg");
        assertThat(count("qc_sample_consumptions")).isEqualTo(1);
    }

    @Test
    void anotherFactorysPolicyDoesNotLeak() {
        goods("FG-O", OTHER, "10", "kg");
        edge(OTHER, OTHER_BATCH, "FG-O");
        assertThat(service.consumingTypes(OTHER)).isEmpty();
        assertRejected("QC_SAMPLE_NOT_CONSUMING", () -> service.register(OTHER, request("o-1", SampleType.WEIGHT_CHECK, "21",
                StockType.FINISHED_GOODS, "FG-O", null, null, "1", "kg", null), OPERATOR));
        assertRejected("QC_SAMPLE_NOT_CONSUMING", () -> service.register(FACTORY, request("o-2", SampleType.METAL_DETECTION,
                "12", StockType.FINISHED_GOODS, "FG-O", null, null, "1", "kg", null), OPERATOR));
    }

    // ------------------------------------------------------------------ 三本账: 扣减 + 冲销

    @Test
    void materialStockIsDeductedOnceAndGivenBackWithoutLedgerLossOrVoucher() {
        material("RAW-1", FACTORY, "RAW", "10", "kg", "AVAILABLE");
        consumption(FACTORY, BATCH, "RAW-1", "3");
        outside.update("UPDATE material_batches SET used_quantity = 3 WHERE id = 'RAW-1'");

        View c = register("m-1", StockType.MATERIAL_BATCH, "RAW-1", "250", "g");
        assertThat(decimal("SELECT used_quantity FROM material_batches WHERE id='RAW-1'")).isEqualByComparingTo("3");
        View deducted = service.confirm(FACTORY, c.id(), Disposition.DESTROYED, OPERATOR);

        assertThat(deducted.status()).isEqualTo(Status.DEDUCTED);
        assertThat(decimal("SELECT used_quantity FROM material_batches WHERE id='RAW-1'")).isEqualByComparingTo("3.25");
        assertThat(service.confirm(FACTORY, c.id(), Disposition.DESTROYED, OPERATOR).status()).isEqualTo(Status.DEDUCTED);
        assertThat(movementRows()).containsExactly("QC_SAMPLE_CONSUMPTION|-0.25|7|6.75|null");
        assertThat(count("material_batch_adjustments")).isZero();

        assertThat(service.reverse(FACTORY, c.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        service.reverse(FACTORY, c.id(), "样品退回", OPERATOR);
        assertThat(decimal("SELECT used_quantity FROM material_batches WHERE id='RAW-1'")).isEqualByComparingTo("3");
        assertThat(movementRows()).containsExactly("QC_SAMPLE_CONSUMPTION|-0.25|7|6.75|null",
                "QC_SAMPLE_CONSUMPTION_REVERSAL|0.25|6.75|7|" + id("QC_SAMPLE_CONSUMPTION"));
        assertThat(movements.netConsumed(FACTORY, StockType.MATERIAL_BATCH, "RAW-1")).isEqualByComparingTo("0");
        assertThat(count("vouchers")).isZero();
        // 冲销之后可以重新登记 (填错数量的更正路径)
        assertThat(register("m-2", StockType.MATERIAL_BATCH, "RAW-1", "1", "kg").status()).isEqualTo(Status.REGISTERED);
    }

    @Test
    void sampleFromPendingLotLeavesReleasedStockAloneWhenTheRestIsRejected() {
        long row = semi("SEMI-1", "10", "5");
        long lot = holdLot(row, "5");

        View c = service.register(FACTORY, request("s-1", SampleType.WEIGHT_CHECK, String.valueOf(STAGE),
                StockType.SEMI_FINISHED, String.valueOf(row), StockPortion.PENDING_LOT, lot, "2", "kg",
                Disposition.SENT_OUT), OPERATOR);

        assertThat(c.status()).isEqualTo(Status.DEDUCTED);
        assertThat(semiState(row)).isEqualTo("10.00|0.00|-2.00|8.00|PENDING|3.00");
        assertThat(decimal("SELECT quantity_open FROM semi_qc_hold_lots WHERE id=" + lot)).isEqualByComparingTo("3");

        QcReleaseRecord rejected = releases.decide(FACTORY, new QcReleaseService.DecisionCommand(
                QcReleaseRecord.TargetType.SEMI_FINISHED, String.valueOf(row), "REJECTED", "超标"), OPERATOR, "质检");
        // 待检 5 取走 2, 判退只能转出剩下的 3; 已放行的 5 一点不少
        assertThat(rejected.getQuantity()).isEqualByComparingTo("3");
        assertThat(semiState(row)).isEqualTo("10.00|3.00|-2.00|5.00|null|null");
        assertThat(outside.queryForList("SELECT source_type || '|' || trim_scale(quantity) FROM "
                + "semi_finished_inventory_transactions ORDER BY id", String.class))
                .containsExactly("QC_SAMPLE_CONSUMPTION|-2", "QC_REJECT|-3");

        // 退样: 回到待检, 不因为退样变成可领
        service.reverse(FACTORY, c.id(), "样品退回", OPERATOR);
        assertThat(semiState(row)).isEqualTo("10.00|3.00|0.00|7.00|PENDING|2.00");
        assertThat(decimal("SELECT quantity_open FROM semi_qc_hold_lots WHERE id=" + lot)).isEqualByComparingTo("2");
        assertThat(count("vouchers")).isZero();
    }

    @Test
    void releasedSemiStockIsDeductedAndGivenBack() {
        long row = semi("SEMI-2", "10", null);
        View c = service.register(FACTORY, request("s-2", SampleType.WEIGHT_CHECK, String.valueOf(STAGE),
                StockType.SEMI_FINISHED, String.valueOf(row), StockPortion.RELEASED, null, "10", "kg",
                Disposition.DESTROYED), OPERATOR);
        assertThat(semiState(row)).isEqualTo("10.00|0.00|-10.00|0.00|null|null");
        assertThat(text("SELECT status FROM semi_finished_inventory WHERE id=" + row)).isEqualTo("DEPLETED");
        service.reverse(FACTORY, c.id(), "样品退回", OPERATOR);
        assertThat(semiState(row)).isEqualTo("10.00|0.00|0.00|10.00|null|null");
        assertThat(text("SELECT status FROM semi_finished_inventory WHERE id=" + row)).isEqualTo("AVAILABLE");
    }

    @Test
    void finishedGoodsKeepProducedQuantityAndEveryAvailabilityQuerySeesTheNet() {
        goods("FG-1", FACTORY, "10", "kg");
        View c = deductGoods("f-1", "FG-1", "2");

        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|2.0000|AVAILABLE");
        assertThat(finishedGoods.findById("FG-1").orElseThrow().getAvailableQuantity()).isEqualByComparingTo("8");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1")).hasSize(1);
        outside.update("UPDATE finished_goods_batches SET shipped_quantity = 8 WHERE id='FG-1'");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1")).isEmpty();
        assertThat(finishedGoods.findDisposalEligibleByFactoryId(FACTORY, List.of("AVAILABLE"))).isEmpty();
        outside.update("UPDATE finished_goods_batches SET shipped_quantity = 0 WHERE id='FG-1'");

        service.reverse(FACTORY, c.id(), "样品退回", OPERATOR);
        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|0.0000|AVAILABLE");
        assertThat(count("finished_goods_adjustment_log")).isZero();
        assertThat(count("vouchers")).isZero();
    }

    @Test
    void materialBalanceListsTheNetPerProductionBatch() {
        goods("FG-1", FACTORY, "10", "kg");
        View c = deductGoods("f-1", "FG-1", "2");
        assertThat(movements.netByProductionBatch(FACTORY, List.of(BATCH))).singleElement().satisfies(net -> {
            assertThat(net.getQuantity()).isEqualByComparingTo("2");
            assertThat(net.getUnit()).isEqualTo("kg");
            assertThat(net.getStockType()).isEqualTo(StockType.FINISHED_GOODS);
        });
        assertThat(movements.netByProductionBatch(OTHER, List.of(BATCH))).isEmpty();
        service.reverse(FACTORY, c.id(), "样品退回", OPERATOR);
        assertThat(movements.netByProductionBatch(FACTORY, List.of(BATCH))).isEmpty();
    }

    // ------------------------------------------------------------------ 并发与约束

    @Test
    void concurrentSubmitsOfTheSameSampleDeductOnce() throws Exception {
        goods("FG-1", FACTORY, "10", "kg");
        List<Object> results = together(
                () -> deductGoods("same", "FG-1", "2"), () -> deductGoods("same", "FG-1", "2"));
        assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOfSatisfying(View.class,
                v -> assertThat(v.status()).isEqualTo(Status.DEDUCTED)));
        assertThat(count("qc_sample_consumptions")).isEqualTo(1);
        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|2.0000|AVAILABLE");

        View registered = register("again", StockType.FINISHED_GOODS, "FG-1", "3", "kg", 12L, SampleType.METAL_DETECTION);
        results = together(() -> service.confirm(FACTORY, registered.id(), Disposition.DESTROYED, OPERATOR),
                () -> service.confirm(FACTORY, registered.id(), Disposition.DESTROYED, OPERATOR));
        assertThat(results).allSatisfy(r -> assertThat(r).isInstanceOf(View.class));
        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|5.0000|AVAILABLE");
        assertThat(count("qc_sample_stock_movements")).isEqualTo(2);
    }

    @Test
    void concurrentSamplesOfOneBatchNeverTakeMoreThanItHolds() throws Exception {
        material("RAW-1", FACTORY, "RAW", "10", "kg", "AVAILABLE");
        consumption(FACTORY, BATCH, "RAW-1", "1");
        consuming(FACTORY, "WEIGHT_CHECK", "METAL_DETECTION");
        View a = register("c-1", StockType.MATERIAL_BATCH, "RAW-1", "6", "kg");
        View b = register("c-2", StockType.MATERIAL_BATCH, "RAW-1", "6", "kg", 12L, SampleType.METAL_DETECTION);
        List<Object> results = together(() -> service.confirm(FACTORY, a.id(), Disposition.DESTROYED, OPERATOR),
                () -> service.confirm(FACTORY, b.id(), Disposition.DESTROYED, OPERATOR));
        assertThat(results.stream().filter(View.class::isInstance)).hasSize(1);
        assertThat(results.stream().filter(BusinessException.class::isInstance)).singleElement()
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo("QC_SAMPLE_STOCK_INSUFFICIENT"));
        assertThat(decimal("SELECT used_quantity FROM material_batches WHERE id='RAW-1'")).isEqualByComparingTo("6");
    }

    @Test
    void databaseRefusesASecondDeductionASecondReversalAndASecondActiveRegistration() {
        goods("FG-1", FACTORY, "10", "kg");
        View c = deductGoods("u-1", "FG-1", "2");
        String columns = "factory_id, consumption_id, movement_type, stock_type, stock_id, quantity, unit, "
                + "balance_before, balance_after, reversal_of_id, operator_id, occurred_at";
        String copy = "INSERT INTO qc_sample_stock_movements (" + columns + ") SELECT " + columns
                + " FROM qc_sample_stock_movements WHERE consumption_id = " + c.id() + " AND movement_type = ";
        assertThatThrownBy(() -> outside.update(copy + "'QC_SAMPLE_CONSUMPTION'"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ux_qc_sample_movement");
        String record = "factory_id, sample_type, source_record_id, stock_type, stock_id, stock_batch_number, quantity, "
                + "unit, stock_quantity, stock_unit, consumes_stock, status, disposition, registered_by, registered_at";
        String again = "INSERT INTO qc_sample_consumptions (request_id, " + record + ") SELECT 'other', " + record
                + " FROM qc_sample_consumptions WHERE id = " + c.id();
        assertThatThrownBy(() -> outside.update(again))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ux_qc_sample_active");
        // 软删不放出扣减键
        outside.update("UPDATE qc_sample_consumptions SET deleted_at = now()");
        assertThatThrownBy(() -> outside.update(again))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ux_qc_sample_active");
        outside.update("UPDATE qc_sample_consumptions SET deleted_at = NULL");
        service.reverse(FACTORY, c.id(), "样品退回", OPERATOR);
        assertThatThrownBy(() -> outside.update(copy + "'QC_SAMPLE_CONSUMPTION_REVERSAL'"))
                .isInstanceOf(DataIntegrityViolationException.class);
        // 余额对不上的流水库里就进不去
        assertThatThrownBy(() -> outside.update("UPDATE qc_sample_stock_movements SET balance_after = balance_after + 1"))
                .isInstanceOf(DataIntegrityViolationException.class).hasMessageContaining("ck_qc_sample_move_balance");
    }

    // ------------------------------------------------------------------ 拒绝

    @Test
    void refusesWhatItCannotProve() {
        goods("FG-1", FACTORY, "10", "kg");
        goods("FG-OTHER", OTHER, "10", "kg");
        edge(FACTORY, BATCH, "FG-OTHER");   // 血缘脏数据指到别厂的批次
        goods("FG-FAR", FACTORY, "10", "kg", "PLAN-9");
        goods("FG-BOX", FACTORY, "10", "盒");

        assertRejected("QC_SAMPLE_STOCK_INSUFFICIENT", () -> register("x1", StockType.FINISHED_GOODS, "FG-1", "10.0001", "kg"));
        assertRejected("QC_SAMPLE_UNIT_UNCONVERTIBLE", () -> register("x2", StockType.FINISHED_GOODS, "FG-BOX", "1", "kg"));
        assertRejected("QC_SAMPLE_UNIT_UNCONVERTIBLE", () -> register("x3", StockType.FINISHED_GOODS, "FG-1", "0.05", "g"));
        assertRejected("QC_SAMPLE_STOCK_NOT_FOUND", () -> register("x4", StockType.FINISHED_GOODS, "NOPE", "1", "kg"));
        assertRejected("QC_SAMPLE_STOCK_NOT_FOUND", () -> register("x5", StockType.FINISHED_GOODS, "FG-OTHER", "1", "kg"));
        assertRejected("QC_SAMPLE_SOURCE_UNRELATED", () -> register("x6", StockType.FINISHED_GOODS, "FG-FAR", "1", "kg"));
        assertRejected("QC_SAMPLE_SOURCE_NOT_FOUND", () -> register("x7", StockType.FINISHED_GOODS, "FG-1", "1", "kg",
                21L, SampleType.WEIGHT_CHECK));   // 别厂的检验记录
        long row = semi("SEMI-1", "10", "5");
        assertRejected("QC_SAMPLE_PORTION_REQUIRED",
                () -> register("x8", StockType.SEMI_FINISHED, String.valueOf(row), "1", "kg"));
        outside.update("UPDATE finished_goods_batches SET status='DEFECTIVE' WHERE id='FG-1'");
        assertRejected("QC_SAMPLE_STOCK_STATUS", () -> register("x9", StockType.FINISHED_GOODS, "FG-1", "1", "kg"));

        assertThat(count("qc_sample_consumptions")).isZero();
        assertThat(decimal("SELECT sum(sample_consumed_quantity) FROM finished_goods_batches")).isEqualByComparingTo("0");
        assertRejected("QC_SAMPLE_NOT_FOUND", () -> service.confirm(OTHER, 1L, Disposition.DESTROYED, OPERATOR));
    }

    @Test
    void anotherFactoryCannotConfirmOrReverse() {
        goods("FG-1", FACTORY, "10", "kg");
        View c = deductGoods("f-1", "FG-1", "2");
        assertRejected("QC_SAMPLE_NOT_FOUND", () -> service.reverse(OTHER, c.id(), "x", OPERATOR));
        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|2.0000|AVAILABLE");
        assertThat(movements.netConsumed(OTHER, StockType.FINISHED_GOODS, "FG-1")).isEqualByComparingTo("0");
    }

    @Test
    void unsettledWipDrawsAreNotSampledTwice() {
        // 在制批次: 下道领了 8 (只有消耗记录, 没进已用量), 账面还是 10
        material("WIP-1", FACTORY, "PRODUCTION_BATCH", "10", "kg", "AVAILABLE");
        consumption(FACTORY, 777L, "WIP-1", "8");
        assertRejected("QC_SAMPLE_STOCK_INSUFFICIENT", () -> register("w-1", StockType.MATERIAL_BATCH, "WIP-1", "3", "kg"));
        View c = register("w-2", StockType.MATERIAL_BATCH, "WIP-1", "2", "kg");
        service.confirm(FACTORY, c.id(), Disposition.DESTROYED, OPERATOR);
        consuming(FACTORY, "WEIGHT_CHECK", "METAL_DETECTION");
        assertRejected("QC_SAMPLE_STOCK_INSUFFICIENT", () -> register("w-3", StockType.MATERIAL_BATCH, "WIP-1", "1", "kg",
                12L, SampleType.METAL_DETECTION));
    }

    @Test
    void retainedSamplesAlreadyExcludedByTheReportAreNotDeductedAgain() {
        goods("FG-1", FACTORY, "10", "kg");
        insert("production_reports", cols("factory_id", FACTORY, "batch_id", BATCH, "report_type", "YIELD",
                "report_mode", "MODE_1", "sample_retain_quantity", 2));
        View c = register("k-1", StockType.FINISHED_GOODS, "FG-1", "1", "kg");
        assertRejected("QC_SAMPLE_ALREADY_RETAINED_IN_REPORT",
                () -> service.confirm(FACTORY, c.id(), Disposition.RETAINED_OUT, OPERATOR));
        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|0.0000|AVAILABLE");
        assertThat(service.confirm(FACTORY, c.id(), Disposition.DESTROYED, OPERATOR).status()).isEqualTo(Status.DEDUCTED);
    }

    // ------------------------------------------------------------------ 配置快照

    @Test
    void changingThePolicyDoesNotTouchWhatIsAlreadyRegistered() {
        goods("FG-1", FACTORY, "10", "kg");
        View c = register("p-1", StockType.FINISHED_GOODS, "FG-1", "2", "kg");
        consuming(FACTORY);   // 改成不消耗
        assertRejected("QC_SAMPLE_NOT_CONSUMING", () -> register("p-2", StockType.FINISHED_GOODS, "FG-1", "1", "kg"));
        assertThat(service.confirm(FACTORY, c.id(), Disposition.DESTROYED, OPERATOR).status()).isEqualTo(Status.DEDUCTED);
        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|2.0000|AVAILABLE");
        // 登记时快照是「不消耗」的, 之后打开配置也不扣
        goods("FG-2", FACTORY, "10", "kg");
        consuming(FACTORY, "WEIGHT_CHECK");
        View frozen = register("p-3", StockType.FINISHED_GOODS, "FG-2", "2", "kg");
        outside.update("UPDATE qc_sample_consumptions SET consumes_stock = false WHERE id = ?", frozen.id());
        assertRejected("QC_SAMPLE_STATE", () -> service.confirm(FACTORY, frozen.id(), Disposition.DESTROYED, OPERATOR));
        assertThat(goodsState("FG-2")).isEqualTo("10.0000|0.0000|0.0000|AVAILABLE");
    }

    // ------------------------------------------------------------------ 不双扣: 报损

    @Test
    void wholeBatchScrapAfterSamplingIsReturnedForChangeAndNeverExceedsThePhysicalStock() {
        goods("FG-1", FACTORY, "10", "kg");
        Long disposal = disposal("FG-1", null, "10");
        deductGoods("d-1", "FG-1", "2");

        BusinessException returned = catchThrowableOfType(
                () -> disposals.approveDisposal(FACTORY, disposal, 7, "财务", "finance_manager"), BusinessException.class);
        assertThat(returned.getErrorCode()).isEqualTo("DISPOSAL_RETURNED_FOR_CHANGE");
        assertThat(returned.getMessage()).contains("剩余实物 8kg").contains("已抽样消耗 2kg");
        assertThat(text("SELECT approval_status FROM disposal_records WHERE id=" + disposal)).isEqualTo("RETURNED");
        assertThat(text("SELECT reject_reason FROM disposal_records WHERE id=" + disposal)).contains("剩余实物 8kg");
        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|2.0000|AVAILABLE");   // ⛔ 没有自动按剩余扣
        assertThat(count("finished_goods_adjustment_log")).isZero();
        assertThatThrownBy(() -> disposals.approveDisposal(FACTORY, disposal, 7, "财务", "finance_manager"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("RETURNED");

        DisposalRecord change = new DisposalRecord();
        change.setDisposalQuantity(new BigDecimal("9"));
        assertThatThrownBy(() -> disposals.updateDisposalRecord(FACTORY, disposal, change)).isInstanceOf(BusinessException.class);
        assertThat(text("SELECT approval_status FROM disposal_records WHERE id=" + disposal)).isEqualTo("RETURNED");
        change.setDisposalQuantity(new BigDecimal("8"));
        assertThat(disposals.updateDisposalRecord(FACTORY, disposal, change).getStatus()).isEqualTo("PENDING");
        disposals.approveDisposal(FACTORY, disposal, 7, "财务", "finance_manager");

        // 抽样 2 + 报损 8 = 产出 10, 一点不多
        assertThat(goodsState("FG-1")).isEqualTo("2.0000|0.0000|2.0000|DEPLETED");
        assertThat(finishedGoods.findById("FG-1").orElseThrow().physicalBalance()).isEqualByComparingTo("0");
    }

    @Test
    void scrapOfAnUnsampledBatchKeepsItsOldRefusal() {
        goods("FG-1", FACTORY, "10", "kg");
        Long disposal = disposal("FG-1", null, "10");
        outside.update("UPDATE finished_goods_batches SET shipped_quantity = 2 WHERE id='FG-1'");
        BusinessException refused = catchThrowableOfType(
                () -> disposals.approveDisposal(FACTORY, disposal, 7, "财务", "finance_manager"), BusinessException.class);
        assertThat(refused.getErrorCode()).isNull();
        assertThat(refused.getMessage()).isEqualTo("报损数量 10.00 超过成品批次可用库存 8.0000, 无法报损");
        assertThat(text("SELECT approval_status FROM disposal_records WHERE id=" + disposal)).isEqualTo("PENDING");
    }

    @Test
    void materialScrapAfterSamplingIsReturnedToo() {
        material("RAW-1", FACTORY, "RAW", "10", "kg", "AVAILABLE");
        consumption(FACTORY, BATCH, "RAW-1", "1");
        Long disposal = disposal(null, "RAW-1", "10");
        View c = register("m-1", StockType.MATERIAL_BATCH, "RAW-1", "2", "kg");
        service.confirm(FACTORY, c.id(), Disposition.DESTROYED, OPERATOR);
        assertThatThrownBy(() -> disposals.approveDisposal(FACTORY, disposal, 7, "财务", "finance_manager"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("DISPOSAL_RETURNED_FOR_CHANGE"));
        assertThat(decimal("SELECT used_quantity FROM material_batches WHERE id='RAW-1'")).isEqualByComparingTo("2");
        assertThat(text("SELECT approval_status FROM disposal_records WHERE id=" + disposal)).isEqualTo("RETURNED");
    }

    @Test
    void returnedSampleIsNotWashedBackIntoAnIsolatedOrScrappedBatch() {
        goods("FG-1", FACTORY, "10", "kg");
        View c = deductGoods("b-1", "FG-1", "2");
        outside.update("UPDATE finished_goods_batches SET status='DEFECTIVE' WHERE id='FG-1'");
        assertRejected("QC_SAMPLE_RETURN_BLOCKED", () -> service.reverse(FACTORY, c.id(), "样品退回", OPERATOR));
        Long disposal = disposal("FG-1", null, "8");
        disposals.approveDisposal(FACTORY, disposal, 7, "财务", "finance_manager");
        assertRejected("QC_SAMPLE_RETURN_BLOCKED", () -> service.reverse(FACTORY, c.id(), "样品退回", OPERATOR));
        assertThat(goodsState("FG-1")).isEqualTo("2.0000|0.0000|2.0000|DEPLETED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void depletedGoodsRestorePhysicalStockWithoutBypassingAPlanQuarantine(boolean failed) {
        goods("FG-SAMPLED", FACTORY, "2", "kg");
        goods("FG-CONTROL", FACTORY, "2", "kg");
        View sample = deductGoods("deplete-goods", "FG-SAMPLED", "2");
        assertThat(goodsState("FG-SAMPLED")).endsWith("|DEPLETED");
        inspectPlan(failed);
        String expected = failed ? "DEFECTIVE" : "AVAILABLE";
        assertThat(goodsState("FG-CONTROL")).endsWith("|" + expected);
        assertThat(goodsState("FG-SAMPLED")).endsWith("|DEPLETED");

        if (failed) {
            // QC-B290 N3 (Steve 12-01 定 B): 计划质检不合格 → 退回量记回不合格隔离 (旧: 409 QC_FAILED、数量不动),
            // 不进可售, 走「成品报损」核销并读回。
            var returned = service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR);
            assertThat(returned.status()).isEqualTo(Status.REVERSED);
            assertThat(JSON.valueToTree(returned).path("stockActionHint").asText()).contains("成品报损");
            assertThat(goodsState("FG-SAMPLED")).isEqualTo("2.0000|0.0000|0.0000|DEFECTIVE");
            assertThat(disposals.getEligibleFinishedGoods(FACTORY))
                    .extracting(DisposalRecordService.EligibleFinishedGoodsBatch::id).contains("FG-SAMPLED");
            long logs = count("finished_goods_adjustment_log");
            disposals.approveDisposal(FACTORY, disposal("FG-SAMPLED", null, "2"), 7, "财务", "finance_manager");
            assertThat(goodsState("FG-SAMPLED")).isEqualTo("0.0000|0.0000|0.0000|DEPLETED");
            assertThat(count("finished_goods_adjustment_log")).isEqualTo(logs + 1);
            assertThat(text("SELECT reference_type FROM finished_goods_adjustment_log WHERE batch_id='FG-SAMPLED'"))
                    .isEqualTo("SCRAP");
        } else {
            assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
            assertThat(goodsState("FG-SAMPLED")).isEqualTo("2.0000|0.0000|0.0000|AVAILABLE");
        }
        assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1")).hasSize(failed ? 0 : 2);
    }

    @ParameterizedTest
    @ValueSource(strings = {"FG-CCP-SAMPLE", "LOT-503"})
    void openDeviationOnStockOrLineageAncestorBlocksSampleReturnUntilHandled(String affectedBatch) {
        String id = "FG-CCP-SAMPLE";
        goods(id, FACTORY, "2", "kg");
        View sample = deductGoods("ccp-sample", id, "2");
        productionBatch(503L, FACTORY, "UPSTREAM");
        edge(FACTORY, 503L, id);
        insert("haccp_monitoring_records", cols("factory_id", FACTORY, "checkpoint_id", 1L,
                "batch_number", affectedBatch, "monitoring_time", java.time.LocalDateTime.now(),
                "operator_user_id", OPERATOR, "measured_value", 1, "is_deviation", true));

        assertConflict(QcReleaseService.CODE_BLOCKED_BY_CCP,
                () -> service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR));
        assertThat(goodsState(id)).isEqualTo("2.0000|0.0000|2.0000|DEPLETED");
        assertThat(count("qc_sample_stock_movements")).isEqualTo(1);

        outside.update("UPDATE haccp_monitoring_records SET deviation_handled_at = now() WHERE factory_id = ?", FACTORY);
        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(goodsState(id)).isEqualTo("2.0000|0.0000|0.0000|AVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void productionRecallFollowsOnlySameFactoryLineage(boolean sameFactory) {
        String id = "FG-ANCESTOR-RECALL";
        goods(id, FACTORY, "2", "kg");
        View sample = deductGoods("ancestor-recall", id, "2");
        productionBatch(503L, FACTORY, "UPSTREAM");
        edge(sameFactory ? FACTORY : OTHER, 503L, id);
        new TransactionTemplate(transactionManager).executeWithoutResult(state ->
                FinishedGoodsRecallFixture.linkFrozenStock(entityManager, FACTORY, id));
        assertThat(outside.update("UPDATE business_links SET target_type = 'PRODUCTION_BATCH', target_id = '503'"
                + " WHERE factory_id = ? AND target_id = ?", FACTORY, id)).isEqualTo(1);
        if (sameFactory) {
            // QC-B290 N3 (Steve 12-01 定 B): 本厂血缘上游召回中 → 退回量记回不合格隔离 (旧: 409 RECALL_HOLD), 不可售
            assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
            assertThat(goodsState(id)).isEqualTo("2.0000|0.0000|0.0000|DEFECTIVE");
            assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1")).isEmpty();
        } else {
            assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
            assertThat(goodsState(id)).endsWith("|AVAILABLE");
        }
    }

    /** QC-B290 B1: 上游原料报废是已处理的终态, 不扣下游成品退样; 冻结待检 / 不良品待处置才扣。 */
    @ParameterizedTest
    @ValueSource(strings = {"SCRAPPED", "INSPECTING", "DEFECTIVE"})
    void upstreamRawMaterialOnlyBlocksSampleReturnWhileUnhandled(String materialStatus) {
        String id = "FG-RAW-UP";
        goods(id, FACTORY, "2", "kg");
        View sample = deductGoods("raw-upstream", id, "2");
        productionBatch(503L, FACTORY, "UPSTREAM");
        edge(FACTORY, 503L, id);
        material("RAW-UP", FACTORY, "MANUAL_ADJUST", "10", "kg", materialStatus);
        insert("batch_lineage_edges", cols("factory_id", FACTORY, "edge_type", "RAW_TO_PRODUCTION",
                "source_type", "MATERIAL_BATCH", "source_id", "RAW-UP", "target_type", "PRODUCTION_BATCH",
                "target_id", "503"));

        if ("SCRAPPED".equals(materialStatus)) {
            assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
            assertThat(goodsState(id)).isEqualTo("2.0000|0.0000|0.0000|AVAILABLE");
        } else {
            assertConflict("QC_RELEASE_BLOCKED_BY_QC_FAILED",
                    () -> service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR));
            assertThat(goodsState(id)).isEqualTo("2.0000|0.0000|2.0000|DEPLETED");
            assertThat(count("qc_sample_stock_movements")).isEqualTo(1);
        }
    }

    @Test
    void openDeviationBlocksRestoringDepletedWipUntilHandled() {
        material("WIP-HOLD", FACTORY, "PRODUCTION_BATCH", "2", "kg", "AVAILABLE");
        View sample = register("wip-hold", StockType.MATERIAL_BATCH, "WIP-HOLD", "2", "kg");
        service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR);
        insert("haccp_monitoring_records", cols("factory_id", FACTORY, "checkpoint_id", 1L,
                "batch_number", "LOT-501", "monitoring_time", java.time.LocalDateTime.now(),
                "operator_user_id", OPERATOR, "measured_value", 1, "is_deviation", true));

        assertConflict(QcReleaseService.CODE_BLOCKED_BY_CCP,
                () -> service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR));
        assertThat(materialBatches.findByIdAndFactoryId("WIP-HOLD", FACTORY).orElseThrow().getUsedQuantity())
                .isEqualByComparingTo("2");
        outside.update("UPDATE haccp_monitoring_records SET deviation_handled_at = now() WHERE factory_id = ?", FACTORY);
        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(materialBatches.findByIdAndFactoryId("WIP-HOLD", FACTORY).orElseThrow().getStatus().name())
                .isEqualTo("AVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(strings = {"NONE", "DEPLETED", "DEFECTIVE"})
    void finishedGoodsSampleReturnPostsMovementAndPreservesRecallIsolation(String recallState) {
        String id = "FG-RECALL-SAMPLE";
        goods(id, FACTORY, "2", "kg");
        View sample = deductGoods("recall-sample", id, "2");
        assertThat(goodsState(id)).endsWith("|DEPLETED");
        boolean recalled = !"NONE".equals(recallState);
        if (recalled) {
            new TransactionTemplate(transactionManager).executeWithoutResult(state ->
                    FinishedGoodsRecallFixture.linkFrozenStock(entityManager, FACTORY, id));
            assertThat(outside.update("UPDATE finished_goods_batches SET status = ? WHERE id = ?", recallState, id))
                    .isEqualTo(1);
        }

        // QC-B290 N3 (Steve 12-01 定 B): 召回中且已耗尽 (DEPLETED) 的批次退样不再 409 RECALL_HOLD,
        // 退回量记回不合格隔离 (DEFECTIVE), 与召回中未耗尽 (DEFECTIVE) 的结果一致。
        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);

        assertThat(goodsState(id)).as("退样过账后的实物与状态")
                .isEqualTo("2.0000|0.0000|0.0000|" + (recalled ? "DEFECTIVE" : "AVAILABLE"));
        assertThat(outside.queryForList("SELECT movement_type FROM qc_sample_stock_movements ORDER BY id", String.class))
                .containsExactly("QC_SAMPLE_CONSUMPTION", "QC_SAMPLE_CONSUMPTION_REVERSAL");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1")).hasSize(recalled ? 0 : 1);
    }

    /** QC-B290 N3: 召回中的已耗尽成品退样 → 不合格隔离 → 走成品报损核销, 读回扣空与 SCRAP 留痕。 */
    @Test
    void recalledDepletedGoodsSampleReturnBecomesQuarantineThatCanBeWrittenOff() {
        String id = "FG-N3-RECALL";
        goods(id, FACTORY, "2", "kg");
        View sample = deductGoods("n3-recall", id, "2");
        new TransactionTemplate(transactionManager).executeWithoutResult(state ->
                FinishedGoodsRecallFixture.linkFrozenStock(entityManager, FACTORY, id));
        assertThat(outside.update("UPDATE finished_goods_batches SET status = 'DEPLETED' WHERE id = ?", id)).isEqualTo(1);

        var returned = service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR);
        assertThat(returned.status()).isEqualTo(Status.REVERSED);
        assertThat(JSON.valueToTree(returned).path("stockActionHint").asText()).contains("成品报损");
        assertThat(goodsState(id)).isEqualTo("2.0000|0.0000|0.0000|DEFECTIVE");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1")).isEmpty();
        assertThat(disposals.getEligibleFinishedGoods(FACTORY))
                .extracting(DisposalRecordService.EligibleFinishedGoodsBatch::id).contains(id);

        Long disposal = disposal(id, null, "2");
        disposals.approveDisposal(FACTORY, disposal, 7, "财务", "finance_manager");
        assertThat(text("SELECT approval_status FROM disposal_records WHERE id=" + disposal)).isEqualTo("APPROVED");
        assertThat(goodsState(id)).isEqualTo("0.0000|0.0000|0.0000|DEPLETED");
        assertThat(outside.queryForList("SELECT reference_type || '|' || trim_scale(before_produced) || '|' "
                + "|| trim_scale(after_produced) FROM finished_goods_adjustment_log WHERE batch_id = ?", String.class, id))
                .containsExactly("SCRAP|2|0");
    }

    /** QC-B290 N3: 召回中同时有未处理 CCP 偏离 → 409 优先 (CCP 原提示), 数量不动; 偏离处理后才记回隔离。 */
    @Test
    void openDeviationWinsOverRecallQuarantineOnSampleReturn() {
        String id = "FG-N3-BOTH";
        goods(id, FACTORY, "2", "kg");
        View sample = deductGoods("n3-both", id, "2");
        new TransactionTemplate(transactionManager).executeWithoutResult(state ->
                FinishedGoodsRecallFixture.linkFrozenStock(entityManager, FACTORY, id));
        outside.update("UPDATE finished_goods_batches SET status = 'DEPLETED' WHERE id = ?", id);
        insert("haccp_monitoring_records", cols("factory_id", FACTORY, "checkpoint_id", 1L,
                "batch_number", id, "monitoring_time", java.time.LocalDateTime.now(),
                "operator_user_id", OPERATOR, "measured_value", 1, "is_deviation", true));

        assertConflict(QcReleaseService.CODE_BLOCKED_BY_CCP,
                () -> service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR));
        assertThat(goodsState(id)).isEqualTo("2.0000|0.0000|2.0000|DEPLETED");
        assertThat(count("qc_sample_stock_movements")).isEqualTo(1);

        outside.update("UPDATE haccp_monitoring_records SET deviation_handled_at = now() WHERE factory_id = ?", FACTORY);
        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(goodsState(id)).isEqualTo("2.0000|0.0000|0.0000|DEFECTIVE");
    }

    /** QC-B290 N3: 计划质检不合格但上游原料仍冻结待检 → 上游扣留 409 优先, 数量不动。 */
    @Test
    void upstreamHoldWinsOverPlanQcFailureOnSampleReturn() {
        String id = "FG-N3-UPHOLD";
        goods(id, FACTORY, "2", "kg");
        View sample = deductGoods("n3-uphold", id, "2");
        productionBatch(503L, FACTORY, "UPSTREAM");
        edge(FACTORY, 503L, id);
        material("RAW-UP", FACTORY, "MANUAL_ADJUST", "10", "kg", "INSPECTING");
        insert("batch_lineage_edges", cols("factory_id", FACTORY, "edge_type", "RAW_TO_PRODUCTION",
                "source_type", "MATERIAL_BATCH", "source_id", "RAW-UP", "target_type", "PRODUCTION_BATCH",
                "target_id", "503"));
        inspectPlan(true);

        assertConflict("QC_RELEASE_BLOCKED_BY_QC_FAILED",
                () -> service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR));
        assertThat(goodsState(id)).isEqualTo("2.0000|0.0000|2.0000|DEPLETED");
        assertThat(count("qc_sample_stock_movements")).isEqualTo(1);
    }

    // ------------------------------------------------------------------ QC-B290 N3-R2 (审查跟进)

    /**
     * N3-R2 F-1: 已用完的在制批次退样, 与成品同一份计划级判据。血缘上的生产批次召回 (别的计划 / 本计划),
     * 或本计划有批次判 FAILED (在不在这批在制的血缘上都算) ⇒ 退回量记回不合格隔离; 都没有 ⇒ 照常可用 (对照)。
     */
    @ParameterizedTest
    @ValueSource(strings = {"NONE", "RECALL-UPSTREAM", "RECALL-OWN", "FAILED-ON-LINEAGE", "FAILED-OFF-LINEAGE"})
    void depletedWipSampleReturnIsQuarantinedOnLineageRecallOrPlanQcFailure(String cause) {
        material("WIP-F1", FACTORY, "PRODUCTION_BATCH", "2", "kg", "AVAILABLE");
        View sample = register("wip-f1", StockType.MATERIAL_BATCH, "WIP-F1", "2", "kg");
        service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR);
        assertThat(wipState("WIP-F1")).isEqualTo("2|USED_UP");
        switch (cause) {
            case "RECALL-UPSTREAM" -> {
                productionBatch(503L, FACTORY, "UPSTREAM");
                wipEdge(503L, "WIP-F1");
                recallProduction(503L);
            }
            case "RECALL-OWN" -> {
                wipEdge(BATCH, "WIP-F1");
                recallProduction(BATCH);
            }
            case "FAILED-ON-LINEAGE" -> {
                productionBatch(504L, FACTORY, "PLAN-1");
                quality(504L, "FAILED");
                wipEdge(504L, "WIP-F1");
            }
            case "FAILED-OFF-LINEAGE" -> {
                productionBatch(504L, FACTORY, "PLAN-1");   // 兄弟批次, 不在 WIP-F1 的血缘上
                quality(504L, "FAILED");
            }
            default -> { }
        }

        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(wipState("WIP-F1")).isEqualTo("0|" + ("NONE".equals(cause) ? "AVAILABLE" : "DEFECTIVE"));
    }

    /**
     * N3-R2 F-4: 本计划有批次在返工 (需返工 / 返工中 / 返工完成待复检) = 还没最终结论 = 未处理 ⇒ 409 带提示, 数量不动。
     * 成品走血缘 (返工批次就是它的来源), 在制走计划级 (不在血缘上); 复检判 FAILED 之后两者都记回隔离 (对照)。
     */
    @ParameterizedTest
    @ValueSource(strings = {"REWORK_REQUIRED", "REWORKING", "REWORK_COMPLETED"})
    void reworkInTheOwnPlanIsUnhandledAndBlocksSampleReturn(String rework) {
        goods("FG-RW", FACTORY, "2", "kg");
        edge(FACTORY, BATCH, "FG-RW");
        View goodsSample = deductGoods("rw-goods", "FG-RW", "2");
        material("WIP-RW", FACTORY, "PRODUCTION_BATCH", "2", "kg", "AVAILABLE");
        View wipSample = register("rw-wip", StockType.MATERIAL_BATCH, "WIP-RW", "2", "kg");
        service.confirm(FACTORY, wipSample.id(), Disposition.DESTROYED, OPERATOR);
        quality(BATCH, rework);

        assertConflict(QcReleaseService.CODE_SAMPLE_RETURN_PLAN_REWORK,
                () -> service.reverse(FACTORY, goodsSample.id(), "样品退回", OPERATOR));
        assertConflict(QcReleaseService.CODE_SAMPLE_RETURN_PLAN_REWORK,
                () -> service.reverse(FACTORY, wipSample.id(), "样品退回", OPERATOR));
        assertThat(goodsState("FG-RW")).isEqualTo("2.0000|0.0000|2.0000|DEPLETED");
        assertThat(wipState("WIP-RW")).isEqualTo("2|USED_UP");
        assertThat(count("qc_sample_stock_movements")).isEqualTo(2);

        quality(BATCH, "FAILED");
        assertThat(service.reverse(FACTORY, goodsSample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(service.reverse(FACTORY, wipSample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(goodsState("FG-RW")).isEqualTo("2.0000|0.0000|0.0000|DEFECTIVE");
        assertThat(wipState("WIP-RW")).isEqualTo("0|DEFECTIVE");
    }

    /**
     * N3-R2 F-5: 计划质检不合格 (无召回) 的成品, 第一笔退样后已是隔离; 第二笔退样同样记回隔离 (不再拒绝),
     * 隔离量 = 两笔之和, 每笔一条流水。
     */
    @Test
    void secondSampleReturnIntoAPlanQuarantineAddsToTheQuarantine() {
        goods("FG-F5", FACTORY, "2", "kg");
        View first = deductGoods("f5-a", "FG-F5", "1");
        consuming(FACTORY, "WEIGHT_CHECK", "METAL_DETECTION");   // 同一成品第二笔要挂另一条质检记录
        View second = service.register(FACTORY, request("f5-b", SampleType.METAL_DETECTION, "12",
                StockType.FINISHED_GOODS, "FG-F5", null, null, "1", "kg", Disposition.DESTROYED), OPERATOR);
        assertThat(goodsState("FG-F5")).isEqualTo("2.0000|0.0000|2.0000|DEPLETED");
        inspectPlan(true);

        assertThat(service.reverse(FACTORY, first.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(goodsState("FG-F5")).isEqualTo("2.0000|0.0000|1.0000|DEFECTIVE");
        var returned = service.reverse(FACTORY, second.id(), "样品退回", OPERATOR);
        assertThat(returned.status()).isEqualTo(Status.REVERSED);
        assertThat(JSON.valueToTree(returned).path("stockActionHint").asText()).contains("成品报损");
        assertThat(goodsState("FG-F5")).isEqualTo("2.0000|0.0000|0.0000|DEFECTIVE");
        assertThat(outside.queryForList("SELECT movement_type || '|' || trim_scale(quantity) FROM qc_sample_stock_movements "
                + "ORDER BY id", String.class)).containsExactly("QC_SAMPLE_CONSUMPTION|-1", "QC_SAMPLE_CONSUMPTION|-1",
                "QC_SAMPLE_CONSUMPTION_REVERSAL|1", "QC_SAMPLE_CONSUMPTION_REVERSAL|1");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1")).isEmpty();
        disposals.approveDisposal(FACTORY, disposal("FG-F5", null, "2"), 7, "财务", "finance_manager");
        assertThat(goodsState("FG-F5")).isEqualTo("0.0000|0.0000|0.0000|DEPLETED");
    }

    /**
     * N3-R2 F-6: 上游扣留 (别的计划的生产批次待检 / 判不合格, 上游原料冻结待检) 一律 409, 错误码和提示固定,
     * 不会因为与计划不合格共用错误码而被洗成隔离。成品和在制同一口径。
     */
    @ParameterizedTest
    @ValueSource(strings = {"PENDING_INSPECTION", "FAILED", "RAW-INSPECTING"})
    void upstreamHoldIsAlwaysAConflictWithItsOwnCodeAndHint(String hold) {
        goods("FG-F6", FACTORY, "2", "kg");
        View goodsSample = deductGoods("f6-goods", "FG-F6", "2");
        material("WIP-F6", FACTORY, "PRODUCTION_BATCH", "2", "kg", "AVAILABLE");
        View wipSample = register("f6-wip", StockType.MATERIAL_BATCH, "WIP-F6", "2", "kg");
        service.confirm(FACTORY, wipSample.id(), Disposition.DESTROYED, OPERATOR);
        productionBatch(503L, FACTORY, "UPSTREAM");
        edge(FACTORY, 503L, "FG-F6");
        wipEdge(503L, "WIP-F6");
        if ("RAW-INSPECTING".equals(hold)) {
            material("RAW-F6", FACTORY, "MANUAL_ADJUST", "10", "kg", "INSPECTING");
            insert("batch_lineage_edges", cols("factory_id", FACTORY, "edge_type", "RAW_TO_PRODUCTION",
                    "source_type", "MATERIAL_BATCH", "source_id", "RAW-F6", "target_type", "PRODUCTION_BATCH",
                    "target_id", "503"));
        } else {
            quality(503L, hold);
        }

        for (Long id : List.of(goodsSample.id(), wipSample.id())) {
            assertThatThrownBy(() -> service.reverse(FACTORY, id, "样品退回", OPERATOR))
                    .isInstanceOfSatisfying(BusinessException.class, e -> {
                        assertThat(e.getCode()).isEqualTo(409);
                        assertThat(e.getErrorCode()).isEqualTo(QcReleaseService.CODE_BLOCKED_BY_QC_FAILED);
                        assertThat(e.getMessage()).contains("处于质检扣留");
                        assertThat(e.getActionHint()).isEqualTo("请到「质量管理」核对该批次的质检放行或不合格处置记录");
                    });
        }
        assertThat(goodsState("FG-F6")).isEqualTo("2.0000|0.0000|2.0000|DEPLETED");
        assertThat(wipState("WIP-F6")).isEqualTo("2|USED_UP");
        assertThat(count("qc_sample_stock_movements")).isEqualTo(2);
    }

    /**
     * N3-R2 F-3: 别的计划上游召回 → 退样记回隔离的成品, 本计划级放行不能把它放回可售 (仍隔离, 可用 / 可预留 / FEFO 都看不到);
     * 同计划普通隔离的成品照常放行 (对照)。
     */
    @Test
    void planReleaseKeepsGoodsQuarantinedByAnUpstreamRecallInAnotherPlan() {
        goods("FG-F3", FACTORY, "2", "kg");
        edge(FACTORY, BATCH, "FG-F3");
        View sample = deductGoods("f3", "FG-F3", "2");
        productionBatch(503L, FACTORY, "UPSTREAM");
        material("WIP-UP", FACTORY, "PRODUCTION_BATCH", "1", "kg", "USED_UP");
        outside.update("UPDATE material_batches SET source_doc_id = '503' WHERE id = 'WIP-UP'");
        wipEdge(503L, "WIP-UP");
        insert("batch_lineage_edges", cols("factory_id", FACTORY, "edge_type", "WIP_CONSUME",
                "source_type", "MATERIAL_BATCH", "source_id", "WIP-UP", "target_type", "PRODUCTION_BATCH",
                "target_id", String.valueOf(BATCH)));
        recallProduction(503L);
        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(goodsState("FG-F3")).isEqualTo("2.0000|0.0000|0.0000|DEFECTIVE");

        // 对照: 同计划另一个已放行批次 505 的普通隔离成品 (不在召回的血缘下)
        productionBatch(505L, FACTORY, "PLAN-1");
        quality(505L, "PASSED");
        goods("FG-F3-CONTROL", FACTORY, "2", "kg");
        edge(FACTORY, 505L, "FG-F3-CONTROL");
        outside.update("UPDATE finished_goods_batches SET status = 'DEFECTIVE' WHERE id = 'FG-F3-CONTROL'");
        quality(BATCH, "PASSED");
        outside.update("DELETE FROM factory_warehouses WHERE factory_id = ?", FACTORY);
        insert("factory_warehouses", cols("id", "WH-1", "factory_id", FACTORY, "code", "WH-1", "name", "成品库",
                "type", "FINISHED", "is_active", true));

        var result = dispositionInventory.releaseHeldGoodsOfPassedBatch(FACTORY, BATCH);
        assertThat(result.getFinishedGoodsReleased()).isEqualTo(1);
        assertThat(result.getFinishedGoodsHeld()).isEqualTo(1);
        assertThat(goodsState("FG-F3")).endsWith("|DEFECTIVE");
        assertThat(goodsState("FG-F3-CONTROL")).endsWith("|AVAILABLE");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1"))
                .extracting(com.cretas.aims.entity.inventory.FinishedGoodsBatch::getId).containsExactly("FG-F3-CONTROL");
        assertThat(finishedGoods.findAvailableBatchesFifo(FACTORY, "P1"))
                .extracting(com.cretas.aims.entity.inventory.FinishedGoodsBatch::getId).containsExactly("FG-F3-CONTROL");
        assertThat(finishedGoods.findReservationCandidates(FACTORY, List.of("P1"), List.of("WH-1"), false, null,
                "COMPANY", null, null))
                .extracting(com.cretas.aims.entity.inventory.FinishedGoodsBatch::getId).containsExactly("FG-F3-CONTROL");
        assertThat(finishedGoods.findAvailableBatchesFefoAllWarehousesExcluding(FACTORY, "P1", "WH-RD"))
                .extracting(com.cretas.aims.entity.inventory.FinishedGoodsBatch::getId).containsExactly("FG-F3-CONTROL");
    }

    /**
     * N3-R2 F-2 (Steve 12-01 定 B) 报损前: 退样隔离 (本计划兄弟批次判不合格) 的在制批次, 下游成品发货和调拨、
     * 下游在制调拨一律 409 带提示; 只报损一部分仍 409、批次仍是不良品; 全部报损后才放行。
     */
    @Test
    void sampleReturnQuarantineBlocksDownstreamUntilTheWholeReturnIsWrittenOff() {
        quarantinedWipWithDownstream();
        assertDownstreamBlocked();

        disposals.approveDisposal(FACTORY, disposal(null, "WIP-F2", "1"), 7, "财务", "finance_manager");
        assertThat(wipState("WIP-F2")).isEqualTo("1|DEFECTIVE");
        assertDownstreamBlocked();

        disposals.approveDisposal(FACTORY, disposal(null, "WIP-F2", "1"), 7, "财务", "finance_manager");
        assertThat(wipState("WIP-F2")).isEqualTo("2|SCRAPPED");
        assertDownstreamClear();
    }

    /**
     * N3-R2 F-2 (Steve 12-01 定 B) 报损后: 退回量一次全部报损 ⇒ 批次转为报废 (真终态), 下游放行。只这一条期望随裁定变。
     * 报废后 AI 放行工具也不能把它放回可用 (终态拒绝, 状态不动)。
     */
    @Test
    void downstreamIsReleasedOnceTheReturnedSampleIsWrittenOff() throws Exception {
        quarantinedWipWithDownstream();
        disposals.approveDisposal(FACTORY, disposal(null, "WIP-F2", "2"), 7, "财务", "finance_manager");
        assertThat(wipState("WIP-F2")).isEqualTo("2|SCRAPPED");
        assertDownstreamClear();

        assertThatThrownBy(() -> releaseDecision("WIP-F2", "RELEASED"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("终态");
        assertThat(wipState("WIP-F2")).isEqualTo("2|SCRAPPED");
    }

    /**
     * N3-R2 审查 B-1: 退样当时恢复成可用 (冲销流水没有隔离标记), 之后被 AI 放行工具判拒收或经共用翻转改成不良品
     * (都不留质检放行记录) ⇒ 库存虽然全是退回的样品, 全部报损后仍是不良品, 下游照旧 409。
     */
    @ParameterizedTest
    @ValueSource(strings = {"AI_RELEASE_DECISION_TOOL", "SHARED_MATERIAL_FLIP"})
    void batchTurnedDefectiveAfterAPlainSampleReturnStaysDefectiveAfterWriteOff(String path) throws Exception {
        material("WIP-F2", FACTORY, "PRODUCTION_BATCH", "2", "kg", "AVAILABLE");
        View sample = register("f2-plain", StockType.MATERIAL_BATCH, "WIP-F2", "2", "kg");
        service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR);
        assertThat(wipState("WIP-F2")).isEqualTo("2|USED_UP");
        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(wipState("WIP-F2")).isEqualTo("0|AVAILABLE");
        assertThat(returnQuarantinedMarks("WIP-F2")).containsExactly("null");

        if ("AI_RELEASE_DECISION_TOOL".equals(path)) {
            releaseDecision("WIP-F2", "REJECTED");
        } else {
            inTx(() -> com.cretas.aims.service.quality.QualityDispositionInventoryService.applyMaterialFlip(
                    materialBatches, null, this, materialBatches.findByIdAndFactoryId("WIP-F2", FACTORY).orElseThrow(),
                    com.cretas.aims.entity.enums.MaterialBatchStatus.DEFECTIVE));
        }
        assertThat(wipState("WIP-F2")).isEqualTo("0|DEFECTIVE");
        assertThat(text("SELECT count(*)::text FROM qc_release_records WHERE target_id = 'WIP-F2'")).isEqualTo("0");
        downstreamOf("WIP-F2");
        assertDownstreamBlocked();

        disposals.approveDisposal(FACTORY, disposal(null, "WIP-F2", "2"), 7, "财务", "finance_manager");
        assertThat(wipState("WIP-F2")).isEqualTo("2|DEFECTIVE");
        assertDownstreamBlocked();
    }

    /** N3-R2 F-2 对照: 批次自己判了不合格 (不是退样隔离) 的不良品, 退回量全部报损后仍是不良品, 下游照旧拦 (原行为)。 */
    @Test
    void batchRejectedOnItsOwnStaysDefectiveAfterWriteOff() {
        material("WIP-F2", FACTORY, "PRODUCTION_BATCH", "2", "kg", "AVAILABLE");
        View sample = register("f2-rejected", StockType.MATERIAL_BATCH, "WIP-F2", "2", "kg");
        service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR);
        insert("qc_release_records", cols("factory_id", FACTORY, "target_type", "WIP_MATERIAL_BATCH",
                "target_id", "WIP-F2", "decision", "REJECTED", "conclusion", "感官不合格",
                "released_by", OPERATOR, "released_at", java.sql.Timestamp.valueOf(java.time.LocalDateTime.now())));
        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(wipState("WIP-F2")).isEqualTo("0|DEFECTIVE");
        downstreamOf("WIP-F2");

        disposals.approveDisposal(FACTORY, disposal(null, "WIP-F2", "2"), 7, "财务", "finance_manager");
        assertThat(wipState("WIP-F2")).isEqualTo("2|DEFECTIVE");
        assertDownstreamBlocked();
    }

    /** 在制 WIP-F2 (PLAN-1) 已用完 → 本计划兄弟批次 504 判不合格 (不在血缘上) → 退样记回隔离; 下游接到 DOWN 计划。 */
    private void quarantinedWipWithDownstream() {
        material("WIP-F2", FACTORY, "PRODUCTION_BATCH", "2", "kg", "AVAILABLE");
        View sample = register("f2", StockType.MATERIAL_BATCH, "WIP-F2", "2", "kg");
        service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR);
        productionBatch(504L, FACTORY, "PLAN-1");
        quality(504L, "FAILED");
        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(wipState("WIP-F2")).isEqualTo("0|DEFECTIVE");
        assertThat(returnQuarantinedMarks("WIP-F2")).containsExactly("true");
        downstreamOf("WIP-F2");
    }

    /** 这批的冲销流水上「退样记回隔离」标记 (按流水先后; NULL 记为 "null")。 */
    private static java.util.List<String> returnQuarantinedMarks(String stockId) {
        return outside.queryForList("SELECT coalesce(return_quarantined::text, 'null') FROM qc_sample_stock_movements"
                + " WHERE factory_id = ? AND stock_id = ? AND movement_type = 'QC_SAMPLE_CONSUMPTION_REVERSAL' ORDER BY id",
                String.class, FACTORY, stockId);
    }

    /** 真走 AI 放行工具 (release_decision) 的执行路径; 权限闸给通过, 放行台账用桩。 */
    private void releaseDecision(String batchNumber, String decision) throws Exception {
        var tool = new com.cretas.aims.ai.tool.impl.workdesk.ReleaseDecisionTool();
        var rbac = org.mockito.Mockito.mock(com.cretas.aims.ai.tool.ToolRbacGuard.class);
        org.mockito.Mockito.when(rbac.hasAnyPermission(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(String[].class))).thenReturn(true);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "materialBatchRepository", materialBatches);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "rbacGuard", rbac);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "releaseGuard",
                org.mockito.Mockito.mock(com.cretas.aims.service.discipline.MaterialBatchReleaseGuard.class));
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "qcReleaseRecordRepository", qcReleaseRecords);
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "processTimeLimitEventRepository", timeLimitEvents);
        java.lang.reflect.Method execute = tool.getClass().getDeclaredMethod("doExecute", String.class,
                java.util.Map.class, java.util.Map.class);
        execute.setAccessible(true);
        java.util.Map<String, Object> context = new java.util.HashMap<>();
        context.put("factoryId", FACTORY);
        context.put("userId", OPERATOR);
        RuntimeException[] thrown = new RuntimeException[1];
        new TransactionTemplate(transactionManager).executeWithoutResult(state -> {
            try {
                execute.invoke(tool, FACTORY, java.util.Map.of("batchNumber", batchNumber, "decision", decision,
                        "notes", "感官不合格, 拒收"), context);
            } catch (java.lang.reflect.InvocationTargetException e) {
                thrown[0] = e.getCause() instanceof RuntimeException re ? re : new IllegalStateException(e.getCause());
                state.setRollbackOnly();
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        });
        if (thrown[0] != null) {
            throw thrown[0];
        }
    }

    /** WIP →WIP_CONSUME→ 506 (DOWN) →成品 FG-DOWN / →在制 WIP-DOWN。 */
    private static void downstreamOf(String wip) {
        productionBatch(506L, FACTORY, "DOWN");
        insert("batch_lineage_edges", cols("factory_id", FACTORY, "edge_type", "WIP_CONSUME",
                "source_type", "MATERIAL_BATCH", "source_id", wip, "target_type", "PRODUCTION_BATCH", "target_id", "506"));
        goods("FG-DOWN", FACTORY, "5", "kg", "DOWN");
        edge(FACTORY, 506L, "FG-DOWN");
        material("WIP-DOWN", FACTORY, "PRODUCTION_BATCH", "3", "kg", "AVAILABLE");
        outside.update("UPDATE material_batches SET source_doc_id = '506' WHERE id = 'WIP-DOWN'");
        wipEdge(506L, "WIP-DOWN");
    }

    private void assertDownstreamBlocked() {
        // 成品发货 / 调拨调出共用 assertFinishedGoodsHoldsClear; 在制调拨调出用 assertMaterialBatchHoldsClear
        assertConflict(QcReleaseService.CODE_BLOCKED_BY_QC_FAILED, () -> inTx(() ->
                releases.assertFinishedGoodsHoldsClear(FACTORY, finishedGoods.findById("FG-DOWN").orElseThrow())));
        assertConflict(QcReleaseService.CODE_BLOCKED_BY_QC_FAILED, () -> inTx(() ->
                releases.assertMaterialBatchHoldsClear(FACTORY,
                        materialBatches.findByIdAndFactoryId("WIP-DOWN", FACTORY).orElseThrow())));
    }

    private void assertDownstreamClear() {
        inTx(() -> releases.assertFinishedGoodsHoldsClear(FACTORY, finishedGoods.findById("FG-DOWN").orElseThrow()));
        inTx(() -> releases.assertMaterialBatchHoldsClear(FACTORY,
                materialBatches.findByIdAndFactoryId("WIP-DOWN", FACTORY).orElseThrow()));
    }

    private void inTx(Runnable action) {
        new TransactionTemplate(transactionManager).executeWithoutResult(state -> action.run());
    }

    /** 召回事件挂到生产批次上 (与血缘召回写入的关联同形)。 */
    private void recallProduction(long productionBatch) {
        String anchor = "RECALL-ANCHOR-" + productionBatch;
        new TransactionTemplate(transactionManager).executeWithoutResult(state ->
                FinishedGoodsRecallFixture.linkFrozenStock(entityManager, FACTORY, anchor));
        assertThat(outside.update("UPDATE business_links SET target_type = 'PRODUCTION_BATCH', target_id = ?"
                + " WHERE factory_id = ? AND target_id = ?", String.valueOf(productionBatch), FACTORY, anchor)).isEqualTo(1);
    }

    private static void wipEdge(long productionBatch, String wip) {
        insert("batch_lineage_edges", cols("factory_id", FACTORY, "edge_type", "PRODUCTION_TO_WIP",
                "source_type", "PRODUCTION_BATCH", "source_id", String.valueOf(productionBatch),
                "target_type", "MATERIAL_BATCH", "target_id", wip));
    }

    private static void quality(long productionBatch, String status) {
        assertThat(outside.update("UPDATE production_batches SET quality_status = ? WHERE id = ?", status, productionBatch))
                .isEqualTo(1);
    }

    private static String wipState(String id) {
        return text("SELECT trim_scale(used_quantity) || '|' || status FROM material_batches WHERE id='" + id + "'");
    }

    /** QC-B290 N3: 原料判过不合格后退样 → 用完的批次记回不合格 (DEFECTIVE) → 原料报损核销读回。正常原料仍回可用。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void depletedMaterialSampleReturnFollowsItsQcConclusionAndCanBeWrittenOff(boolean rejected) {
        material("RAW-N3", FACTORY, "MANUAL_ADJUST", "2", "kg", "AVAILABLE");
        consumption(FACTORY, BATCH, "RAW-N3", "0.5");
        View sample = register("n3-raw", StockType.MATERIAL_BATCH, "RAW-N3", "2", "kg");
        service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR);
        assertThat(text("SELECT status FROM material_batches WHERE id='RAW-N3'")).isEqualTo("USED_UP");
        if (rejected) {
            insert("qc_release_records", cols("factory_id", FACTORY, "target_type", "RAW_MATERIAL_BATCH",
                    "target_id", "RAW-N3", "decision", "REJECTED", "conclusion", "微生物超标",
                    "released_by", OPERATOR, "released_at", java.sql.Timestamp.valueOf(java.time.LocalDateTime.now())));
        }

        assertThat(service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR).status()).isEqualTo(Status.REVERSED);
        assertThat(decimal("SELECT used_quantity FROM material_batches WHERE id='RAW-N3'")).isEqualByComparingTo("0");
        assertThat(text("SELECT status FROM material_batches WHERE id='RAW-N3'"))
                .isEqualTo(rejected ? "DEFECTIVE" : "AVAILABLE");
        if (rejected) {
            disposals.approveDisposal(FACTORY, disposal(null, "RAW-N3", "2"), 7, "财务", "finance_manager");
            assertThat(decimal("SELECT used_quantity FROM material_batches WHERE id='RAW-N3'")).isEqualByComparingTo("2");
            assertThat(text("SELECT status FROM material_batches WHERE id='RAW-N3'")).isEqualTo("DEFECTIVE");
            assertThat(outside.queryForList("SELECT adjustment_type FROM material_batch_adjustments "
                    + "WHERE material_batch_id = 'RAW-N3'", String.class)).containsExactly("DISPOSAL");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pendingFinishedGoodsReleaseCannotReopenRecalledInventory(boolean recalled) {
        String id = "FG-RECALL-PENDING";
        goods(id, FACTORY, "2", "kg");
        assertThat(outside.update("UPDATE finished_goods_batches SET status = 'PENDING_INSPECTION' WHERE id = ?", id))
                .isEqualTo(1);
        if (recalled) {
            new TransactionTemplate(transactionManager).executeWithoutResult(state ->
                    FinishedGoodsRecallFixture.linkFrozenStock(entityManager, FACTORY, id));
        }
        var command = new QcReleaseService.DecisionCommand(QcReleaseRecord.TargetType.FINISHED_GOODS, id,
                "RELEASED", "出厂检验合格");
        if (recalled) {
            assertRejected("QC_RELEASE_BLOCKED_BY_RECALL", () -> releases.decide(FACTORY, command, OPERATOR, "质检"));
        } else {
            assertThat(releases.decide(FACTORY, command, OPERATOR, "质检").getDecision()).isEqualTo("RELEASED");
        }
        assertThat(goodsState(id)).endsWith(recalled ? "|PENDING_INSPECTION" : "|AVAILABLE");
        assertThat(count("qc_release_records")).isEqualTo(recalled ? 0 : 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MISSING", "OTHER-PLAN", "BOTH_MISSING"})
    void depletedGoodsWithMissingOrMismatchedPlanStayIsolated(String stockPlan) {
        // 完工自动入库可直接从无计划生产批次写成品血缘。没有这条边时，同产品也不能登记。
        if ("BOTH_MISSING".equals(stockPlan)) {
            assertThat(outside.update("UPDATE production_batches SET production_plan_id = NULL WHERE id = ?", BATCH))
                    .isEqualTo(1);
        }
        goods("FG-LEGACY", FACTORY, "2", "kg", "OTHER-PLAN".equals(stockPlan) ? stockPlan : null);
        assertRejected("QC_SAMPLE_SOURCE_UNRELATED", () -> deductGoods("legacy-goods", "FG-LEGACY", "2"));
        assertThat(count("qc_sample_consumptions")).isZero();
        assertThat(goodsState("FG-LEGACY")).isEqualTo("2.0000|0.0000|0.0000|AVAILABLE");
        edge(FACTORY, BATCH, "FG-LEGACY");
        View sample = deductGoods("legacy-goods", "FG-LEGACY", "2");
        assertThat(goodsState("FG-LEGACY")).endsWith("|DEPLETED");
        var returned = service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR);
        assertThat(returned.status()).isEqualTo(Status.REVERSED);
        assertThat(JSON.valueToTree(returned).path("stockActionHint").asText())
                .contains("缺少可核对的生产计划", "退样已隔离", "成品报损", "FG-LEGACY", "提交处置审批");
        assertThat(goodsState("FG-LEGACY")).isEqualTo("2.0000|0.0000|0.0000|DEFECTIVE");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1")).isEmpty();
        assertThat(disposals.getEligibleFinishedGoods(FACTORY)).extracting(DisposalRecordService.EligibleFinishedGoodsBatch::id)
                .contains("FG-LEGACY");
        disposals.approveDisposal(FACTORY, disposal("FG-LEGACY", null, "2"), 7, "财务", "finance_manager");
        assertThat(goodsState("FG-LEGACY")).endsWith("|DEPLETED");
    }

    @Test
    void editReceiptBelowUseReturnsConflictAndAnUnchangedReceiptRemainsEditable() {
        insert("raw_material_types", cols("id", "M1", "factory_id", FACTORY, "code", "M1", "name", "鸭", "unit", "kg",
                "tax_treatment", "TAXABLE"));
        var creator = new com.cretas.aims.entity.User();
        creator.setFactoryId(FACTORY);
        creator.setUsername("qc-receipt-editor");
        creator.setFullName("收货测试员");
        creator.setPasswordHash("unused-test-value");
        creator.setIsActive(true);
        Long creatorId = users.saveAndFlush(creator).getId();
        material("RAW-EDIT", FACTORY, "MANUAL_ADJUST", "10", "kg", "AVAILABLE");
        outside.update("UPDATE material_batches SET created_by = ? WHERE factory_id = ? AND id = ?",
                creatorId, FACTORY, "RAW-EDIT");
        materialService.useBatchQuantity(FACTORY, "RAW-EDIT", new BigDecimal("4"));
        assertConflict("MATERIAL_RECEIPT_BELOW_USED", () -> editReceipt("3"));
        assertThat(materialBatches.findByIdAndFactoryId("RAW-EDIT", FACTORY).orElseThrow().getReceiptQuantity())
                .isEqualByComparingTo("10");
        assertThat(editReceipt("10").getNotes()).isEqualTo("数量回显，更新备注");
        materialService.adjustBatchQuantity(FACTORY, "RAW-EDIT", new BigDecimal("1"), "盘点差异", creatorId);
        assertThat(materialBatches.findByIdAndFactoryId("RAW-EDIT", FACTORY).orElseThrow().getReceiptQuantity())
                .isEqualByComparingTo("5");
    }

    @Test
    void receiptEditWaitsForConcurrentUseAndChecksCommittedUsedQuantity() throws Exception {
        material("RAW-EDIT", FACTORY, "MANUAL_ADJUST", "10", "kg", "AVAILABLE");
        Throwable result = afterWaitingForTransaction(
                () -> {
                    materialService.useBatchQuantity(FACTORY, "RAW-EDIT", new BigDecimal("4"));
                    entityManager.flush();
                },
                () -> editReceipt("3"));
        assertThat(result).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("MATERIAL_RECEIPT_BELOW_USED"));
        var stored = materialBatches.findByIdAndFactoryId("RAW-EDIT", FACTORY).orElseThrow();
        assertThat(stored.getUsedQuantity()).isEqualByComparingTo("4");
        assertThat(stored.getReceiptQuantity()).isEqualByComparingTo("10");
    }

    private com.cretas.aims.dto.material.MaterialBatchDTO editReceipt(String receipt) {
        var request = new com.cretas.aims.dto.material.UpdateMaterialBatchRequest();
        request.setReceiptQuantity(new BigDecimal(receipt));
        request.setNotes("数量回显，更新备注");
        return materialService.updateMaterialBatch(FACTORY, "RAW-EDIT", request);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void finishedGoodsSampleReturnAndFailedInspectionSerializeInEitherOrder(boolean refundFirst) throws Exception {
        goods("FG-1", FACTORY, "2", "kg");
        View sample = deductGoods("racing-goods", "FG-1", "2");
        Runnable refund = () -> service.reverse(FACTORY, sample.id(), "样品退回", OPERATOR);
        Runnable failInspection = () -> inspectPlan(true);
        Throwable result = afterWaitingForTransaction(refundFirst ? refund : failInspection, refundFirst ? failInspection : refund);
        // QC-B290 N3 (Steve 12-01 定 B): 判不合格在先时退样不再 409 QC_FAILED, 两种顺序结果一致 = 不合格隔离
        assertThat(result).isNull();
        assertThat(goodsState("FG-1")).isEqualTo("2.0000|0.0000|0.0000|DEFECTIVE");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, "P1")).isEmpty();
    }

    private void inspectPlan(boolean failed) {
        QualityInspection inspection = new QualityInspection();
        inspection.setProductionBatchId(BATCH);
        inspection.setInspectorId(OPERATOR);
        inspection.setInspectionDate(LocalDate.now());
        inspection.setSampleSize(BigDecimal.ONE);
        inspection.setPassCount(failed ? BigDecimal.ZERO : BigDecimal.ONE);
        inspection.setFailCount(failed ? BigDecimal.ONE : BigDecimal.ZERO);
        inspection.setResult(failed ? "FAIL" : "PASS");
        inspections.createInspection(FACTORY, inspection);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void returnedDisposalUsesAnAmountThatCanBeSubmittedAndApprovedAtStockPrecision(boolean finished) {
        Long id;
        if (finished) {
            goods("FG-1", FACTORY, "10", "kg");
            id = disposal("FG-1", null, "10");
            deductGoods("rounding-goods", "FG-1", "0.003");
        } else {
            material("RAW-1", FACTORY, "RAW", "10", "kg", "AVAILABLE");
            id = disposal(null, "RAW-1", "10");
            deductMaterial("rounding-raw", "RAW-1", "3", "g");
        }
        BusinessException returned = catchThrowableOfType(
                () -> disposals.approveDisposal(FACTORY, id, 7, "财务", "finance_manager"), BusinessException.class);
        assertThat(returned.getErrorCode()).isEqualTo("DISPOSAL_RETURNED_FOR_CHANGE");
        String resubmittable = finished ? "9.99" : "9.997";
        assertThat(returned.getMessage()).contains("剩余实物 " + resubmittable + "kg").contains("已抽样消耗 0.003kg");
        assertThat(returned.getActionHint()).contains(resubmittable + "kg");
        assertThat(text("SELECT approval_status FROM disposal_records WHERE id=" + id)).isEqualTo("RETURNED");

        DisposalRecord change = new DisposalRecord();
        change.setDisposalQuantity(new BigDecimal("9.998"));
        assertThatThrownBy(() -> disposals.updateDisposalRecord(FACTORY, id, change))
                .isInstanceOf(BusinessException.class).hasMessageContaining(resubmittable + "kg");
        assertThat(text("SELECT approval_status FROM disposal_records WHERE id=" + id)).isEqualTo("RETURNED");
        change.setDisposalQuantity(new BigDecimal(resubmittable));
        assertThat(disposals.updateDisposalRecord(FACTORY, id, change).getStatus()).isEqualTo("PENDING");
        disposals.approveDisposal(FACTORY, id, 7, "财务", "finance_manager");
        assertThat(text("SELECT approval_status FROM disposal_records WHERE id=" + id)).isEqualTo("APPROVED");
        BigDecimal remaining = finished
                ? finishedGoods.findById("FG-1").orElseThrow().physicalBalance()
                : materialBatches.findById("RAW-1").orElseThrow().getCurrentQuantity();
        assertThat(remaining).isEqualByComparingTo(finished ? "0.007" : "0");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void disposalApprovalPreservesStockPrecisionWithOrWithoutSample(boolean sampled) {
        prepareMaterialWithGramsUsed(sampled);
        Long id = disposal(null, "RAW-1", "1");
        disposals.approveDisposal(FACTORY, id, 7, "财务", "finance_manager");
        assertThat(text("SELECT approval_status FROM disposal_records WHERE id=" + id)).isEqualTo("APPROVED");
        assertMaterialUseAfterPosting(sampled, "DISPOSAL", "1.003");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void wastageApprovalPreservesStockPrecisionWithOrWithoutSample(boolean sampled) {
        prepareMaterialWithGramsUsed(sampled);
        wastageReport();
        wastage.approve("WASTE-1", FACTORY, OPERATOR, "finance_manager");
        assertThat(text("SELECT status FROM wastage_reports WHERE id='WASTE-1'")).isEqualTo("APPLIED");
        assertMaterialUseAfterPosting(sampled, "WASTAGE", "1.003");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void purchaseReturnPreservesStockPrecisionWithOrWithoutSample(boolean sampled) {
        prepareMaterialWithGramsUsed(sampled);
        materialReturnOrder();
        returns.completeReturnOrder(FACTORY, "RETURN-1");
        assertThat(text("SELECT status FROM return_orders WHERE id='RETURN-1'")).isEqualTo("COMPLETED");
        assertMaterialUseAfterPosting(sampled, "PURCHASE_RETURN", "1.003");
    }

    @Test
    void fractionalPurchaseReturnReconcilesStockAndAudit() {
        prepareMaterialWithGramsUsed(false);
        materialReturnOrder();
        outside.update("UPDATE return_order_items SET quantity=0.814 WHERE return_order_id='RETURN-1'");
        returns.completeReturnOrder(FACTORY, "RETURN-1");
        assertMaterialUseAfterPosting(false, "PURCHASE_RETURN", "0.817");
        assertAuditQuantities("-0.814000", "9.997000", "9.183000");
    }

    private static void wastageReport() {
        insert("wastage_reports", cols("id", "WASTE-1", "factory_id", FACTORY, "report_no", "WASTE-1",
                "track_type", "FACTORY", "material_batch_id", "RAW-1", "wastage_qty", BigDecimal.ONE,
                "wastage_reason", "OTHER", "photo_urls", "[]", "status", "PENDING_APPROVAL"));
    }

    private static void materialReturnOrder() {
        insert("return_orders", cols("id", "RETURN-1", "factory_id", FACTORY, "return_number", "RETURN-1",
                "return_type", "PURCHASE_RETURN", "status", "FINANCE_APPROVED", "with_goods", true, "version", 0,
                "return_date", LocalDate.now(), "total_amount", BigDecimal.ONE, "approved_by", OPERATOR,
                "vflag", "UNCREATED"));
        insert("return_order_items", cols("return_order_id", "RETURN-1", "material_type_id", "M1",
                "quantity", BigDecimal.ONE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DISPOSAL", "WASTAGE", "PURCHASE_RETURN"})
    void rawStockPostingRefreshesTheBalanceAfterConcurrentSampleConfirmation(String adjustment) throws Exception {
        material("RAW-1", FACTORY, "RAW", "10", "kg", "AVAILABLE");
        consumption(FACTORY, BATCH, "RAW-1", "1");
        View sample = register("raw-race", StockType.MATERIAL_BATCH, "RAW-1", "3", "g");
        Runnable stockPosting = switch (adjustment) {
            case "DISPOSAL" -> {
                Long id = disposal(null, "RAW-1", "1");
                yield () -> disposals.approveDisposal(FACTORY, id, 7, "财务", "finance_manager");
            }
            case "WASTAGE" -> {
                wastageReport();
                yield () -> wastage.approve("WASTE-1", FACTORY, OPERATOR, "finance_manager");
            }
            case "PURCHASE_RETURN" -> {
                materialReturnOrder();
                yield () -> returns.completeReturnOrder(FACTORY, "RETURN-1");
            }
            default -> throw new IllegalArgumentException(adjustment);
        };
        assertThat(afterWaitingForTransaction(
                () -> service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR), stockPosting)).isNull();
        assertMaterialUseAfterPosting(true, adjustment, "1.003");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sheetResaveToDraftCannotEraseSampledWip(boolean sampled) throws Exception {
        prepareSavedWip(sampled);
        ProcessSheetRowRequest request = sheetRow(BigDecimal.ZERO);
        if (sampled) {
            assertSampledWipRejected(() -> sheet.saveRow(FACTORY, "PLAN-1", request, OPERATOR));
            assertThat(text("SELECT row_status FROM process_sheet_rows WHERE client_row_id='ROW-1'")).isEqualTo("SAVED");
        } else {
            sheet.saveRow(FACTORY, "PLAN-1", request, OPERATOR);
            assertThat(text("SELECT row_status FROM process_sheet_rows WHERE client_row_id='ROW-1'")).isEqualTo("DRAFT");
            assertThat(materialBatches.findById("WIP-1")).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void sheetDeleteCannotEraseSampledWip(boolean sampled) throws Exception {
        prepareSavedWip(sampled);
        if (sampled) {
            assertSampledWipRejected(() -> sheet.deleteRow(FACTORY, "PLAN-1", "ROW-1", OPERATOR));
            assertThat(text("SELECT count(*) FROM process_sheet_rows WHERE deleted_at IS NULL")).isEqualTo("1");
        } else {
            sheet.deleteRow(FACTORY, "PLAN-1", "ROW-1", OPERATOR);
            assertThat(text("SELECT count(*) FROM process_sheet_rows WHERE deleted_at IS NULL")).isEqualTo("0");
            assertThat(materialBatches.findById("WIP-1")).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clerkCannotReduceWipOutputBelowItsSampleUse(boolean sampled) throws Exception {
        prepareSavedWip(sampled);
        if (sampled) {
            assertSampledWipRejected(this::reduceClerkWip);
        } else {
            reduceClerkWip();
            assertThat(materialBatches.findById("WIP-1").orElseThrow().getReceiptQuantity()).isEqualByComparingTo("1");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"RESAVE", "DELETE", "CLERK"})
    void wipEditWaitsForConcurrentSampleConfirmationAndRejectsTheChange(String operation) throws Exception {
        prepareSavedWip(false);
        View sample = register("wip-race", StockType.MATERIAL_BATCH, "WIP-1", "2", "kg");
        Runnable edit = switch (operation) {
            case "RESAVE" -> () -> sheet.saveRow(FACTORY, "PLAN-1", sheetRow(BigDecimal.ZERO), OPERATOR);
            case "DELETE" -> () -> sheet.deleteRow(FACTORY, "PLAN-1", "ROW-1", OPERATOR);
            case "CLERK" -> this::reduceClerkWip;
            default -> throw new IllegalArgumentException(operation);
        };
        Throwable rejected = afterWaitingForTransaction(
                () -> service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR), edit);
        assertSampledWipRejected(() -> { throw rejected; });
    }

    private void reduceClerkWip() {
        MaterializeContext context = new MaterializeContext(
                FACTORY, "PLAN-1", "P1", "P1", "LOT-" + BATCH, false, BigDecimal.ZERO, "WH-1", "P1", OPERATOR);
        StepEntry step = new StepEntry();
        step.setOutputQuantity(BigDecimal.ONE);
        step.setOutputUnit("kg");
        clerk.rematerializeInPlace(context, BATCH, "WIP-1", List.of(step), List.of(), new ArrayList<>());
    }

    /** 验证第二个业务事务真的在等第一个 PG 事务的锁，然后才允许第一个提交。 */
    private Throwable afterWaitingForTransaction(Runnable first, Runnable second) throws Exception {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CountDownLatch firstHolding = new CountDownLatch(1);
        CountDownLatch secondReady = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger holderPid = new AtomicInteger();
        AtomicInteger waiterPid = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = pool.submit(() -> tx.executeWithoutResult(status -> {
                holderPid.set(backendPid());
                first.run();
                firstHolding.countDown();
                try {
                    assertThat(release.await(30, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
            }));
            assertThat(firstHolding.await(15, TimeUnit.SECONDS)).isTrue();
            Future<Throwable> waiter = pool.submit(() -> catchThrowable(() -> tx.executeWithoutResult(status -> {
                waiterPid.set(backendPid());
                secondReady.countDown();
                second.run();
            })));
            assertThat(secondReady.await(15, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            boolean blocked = false;
            while (!waiter.isDone() && System.nanoTime() < deadline) {
                blocked = Boolean.TRUE.equals(outside.queryForObject(
                        "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, holderPid.get(), waiterPid.get()));
                if (blocked) break;
                Thread.sleep(25);
            }
            release.countDown();
            holder.get(15, TimeUnit.SECONDS);
            Throwable failure = waiter.get(15, TimeUnit.SECONDS);
            assertThat(blocked).as("PG blocking relation %s -> %s", holderPid.get(), waiterPid.get()).isTrue();
            return failure;
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    private int backendPid() {
        return ((Number) entityManager.createNativeQuery("SELECT pg_backend_pid()").getSingleResult()).intValue();
    }

    private void deductMaterial(String requestId, String stockId, String quantity, String unit) {
        if ("RAW-1".equals(stockId)) {
            consumption(FACTORY, BATCH, stockId, "1");
        }
        View sample = register(requestId, StockType.MATERIAL_BATCH, stockId, quantity, unit);
        service.confirm(FACTORY, sample.id(), Disposition.DESTROYED, OPERATOR);
    }

    private void prepareMaterialWithGramsUsed(boolean sampled) {
        material("RAW-1", FACTORY, "RAW", "10", "kg", "AVAILABLE");
        if (sampled) {
            deductMaterial("small-sample", "RAW-1", "3", "g");
        } else {
            outside.update("UPDATE material_batches SET used_quantity=0.003 WHERE id='RAW-1'");
        }
        assertThat(decimal("SELECT used_quantity FROM material_batches WHERE id='RAW-1'")).isEqualByComparingTo("0.003");
    }

    private void assertMaterialUseAfterPosting(boolean sampled, String adjustment, String expectedUsed) {
        assertThat(materialBatches.findById("RAW-1").orElseThrow().getUsedQuantity())
                .isEqualByComparingTo(expectedUsed);
        assertThat(text("SELECT adjustment_type FROM material_batch_adjustments")).isEqualTo(adjustment);
        assertThat(count("qc_sample_stock_movements")).isEqualTo(sampled ? 1 : 0);
    }

    @Test
    void singleMemberResaveKeepsServerGroupIdentity() throws Exception {
        prepareSavedWip(false);
        String table = "process_sheet_rows";
        // A legacy row can be edited independently of its original output group.
        outside.update("update " + table + " set client_row_id='ROW#1', "
                + "row_payload=row_payload || '{\"clientRowId\":\"ROW#1\",\"multiOutputMember\":true,"
                + "\"multiOutputBaseRowId\":\"ROW\",\"allocatedCost\":4,\"costAllocationBasis\":\"MASS\"}'::jsonb "
                + "where client_row_id='ROW-1'");
        var request = sheetRow(BigDecimal.ZERO);
        request.setClientRowId("ROW#1");
        request.setMultiOutputBaseRowId("untrusted");
        request.setAllocatedCost(new BigDecimal("999"));
        sheet.saveRow(FACTORY, "PLAN-1", request, OPERATOR);
        assertThat(outside.queryForObject("select row_payload->>'multiOutputBaseRowId' from " + table
                + " where client_row_id='ROW#1'", String.class)).isEqualTo("ROW");
        assertThat(outside.queryForObject("select row_payload->>'multiOutputMember' from " + table
                + " where client_row_id='ROW#1'", String.class)).isEqualTo("true");
        assertThat(outside.queryForObject("select row_payload->>'allocatedCost' from " + table
                + " where client_row_id='ROW#1'", BigDecimal.class)).isEqualByComparingTo("4");
    }

    @Test
    void deferredPoolFeedWaitsForWithdrawalAndCannotSaveWithTheOldBalance() throws Exception {
        prepareSavedWip(false);
        String anchor = "CLK-SEMI-PLAN-1-P1";
        long stock = semi(anchor, "1", null);
        when(wipInventory.resolveSemiFeedQtyInSourceUnit(FACTORY, anchor, BigDecimal.ONE))
                .thenReturn(BigDecimal.ONE);
        var request = sheetRow(BigDecimal.ONE);
        request.setClientRowId("after-pool-withdrawal");
        var input = new ProcessSheetRowRequest.UpstreamRef();
        input.setSourceBatchNumber(anchor);
        input.setSemiFinished(true);
        input.setFeedQuantityKg(BigDecimal.ONE);
        input.setStockConsumedAtSubmit(true); // The legacy endpoint must ignore a client-supplied debit marker.
        request.setUpstreamSources(List.of(input));
        Throwable failure = afterWaitingForTransaction(() -> entityManager.createNativeQuery(
                        "update semi_finished_inventory set produced_quantity=0, available_quantity=0, status='DEPLETED' where id=:id")
                .setParameter("id", stock).executeUpdate(),
                () -> sheet.saveRow(FACTORY, "PLAN-1", request, OPERATOR));
        assertThat(failure).isInstanceOfSatisfying(BusinessException.class,
                exception -> assertThat(exception.getErrorCode()).isEqualTo("SFI_INSUFFICIENT"));
        assertThat(text("select count(*) from process_sheet_rows where client_row_id='after-pool-withdrawal'")).isEqualTo("0");
    }

    private void prepareSavedWip(boolean sampled) throws Exception {
        insert("product_types", cols("id", "P1", "factory_id", FACTORY, "code", "P1", "name", "酱鸭", "unit", "kg"));
        insert("production_plans", cols("id", "PLAN-1", "factory_id", FACTORY, "plan_number", "PLAN-1",
                "product_type_id", "P1", "status", "IN_PROGRESS", "vflag", "UNCREATED",
                "planned_quantity", BigDecimal.TEN, "planned_unit", "kg", "created_by", OPERATOR));
        material("WIP-1", FACTORY, "PRODUCTION_BATCH", "10", "kg", "AVAILABLE");
        PGobject payload = new PGobject();
        payload.setType("jsonb");
        payload.setValue(JSON.writeValueAsString(sheetRow(BigDecimal.TEN)));
        insert("process_sheet_rows", cols("factory_id", FACTORY, "plan_id", "PLAN-1", "process_code", "COOK",
                "process_order", 1, "client_row_id", "ROW-1", "batch_id", BATCH, "batch_number", "LOT-" + BATCH,
                "row_payload", payload, "row_status", "SAVED",
                "submission_status", "DRAFT"));
        if (sampled) {
            deductMaterial("wip-sample", "WIP-1", "2", "kg");
        }
    }

    private static ProcessSheetRowRequest sheetRow(BigDecimal output) {
        ProcessSheetRowRequest row = new ProcessSheetRowRequest();
        row.setClientRowId("ROW-1");
        row.setProcessCode("COOK");
        row.setProcessOrder(1);
        row.setProductTypeId("P1");
        row.setOutputQuantity(output);
        row.setUnit("kg");
        return row;
    }

    private void assertSampledWipRejected(org.assertj.core.api.ThrowableAssert.ThrowingCallable action) {
        assertThatThrownBy(action).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getCode()).isEqualTo(409);
            assertThat(e.getErrorCode()).isEqualTo("QC_SAMPLE_OUTSTANDING");
            assertThat(e.getMessage()).contains("WIP-1", "2kg");
            assertThat(e.getActionHint()).contains("先冲销");
        });
        var wip = materialBatches.findById("WIP-1").orElseThrow();
        assertThat(wip.getReceiptQuantity()).isEqualByComparingTo("10");
        assertThat(wip.getUsedQuantity()).isEqualByComparingTo("2");
    }

    // ------------------------------------------------------------------ 其它读数

    /** 进销存: 抽样单列、只减期末数量; 不算盘亏, 金额列没有变化。 */
    @Test
    void inventoryLedgerListsSamplesSeparatelyAndLeavesAmountsAlone() {
        insert("raw_material_types", cols("id", "M1", "factory_id", FACTORY, "code", "M1", "name", "鸭", "unit", "kg",
                "tax_treatment", "TAXABLE"));
        ownedRaw("RAW-1", FACTORY, "10", "kg", "AVAILABLE");
        consumption(FACTORY, BATCH, "RAW-1", "1");
        java.time.LocalDate today = java.time.LocalDate.now();
        outside.update("UPDATE material_batches SET inbound_date=? WHERE id='RAW-1'", today.minusDays(2));
        var before = ledger.getLedger(FACTORY, today.minusDays(1), today, "M1").get(0);
        assertThat(before.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(before.getSampleConsumptionQty()).isNull();

        View c = register("l-1", StockType.MATERIAL_BATCH, "RAW-1", "2", "kg");
        service.confirm(FACTORY, c.id(), Disposition.DESTROYED, OPERATOR);
        var after = ledger.getLedger(FACTORY, today.minusDays(1), today, "M1").get(0);
        assertThat(after.getSampleConsumptionQty()).isEqualByComparingTo("2");
        assertThat(after.getClosingQty()).isEqualByComparingTo(before.getClosingQty().subtract(new BigDecimal("2")));
        assertThat(after.getStocktakeLossQty()).isEqualByComparingTo("0");
        assertThat(after.getClosingAmount()).isEqualTo(before.getClosingAmount());
        assertThat(after.getOutboundAmount()).isEqualTo(before.getOutboundAmount());
        service.reverse(FACTORY, c.id(), "样品退回", OPERATOR);
        assertThat(ledger.getLedger(FACTORY, today.minusDays(1), today, "M1").get(0).getSampleConsumptionQty()).isNull();
    }

    /** 结单转半成品: 抽样 2 在已用量里、下道领 8 只有消耗记录 ⇒ 剩 0, 不会再把抽走的 2 转进半成品库。 */
    @Test
    void settlementStockingDoesNotTurnSampledWipIntoSemiStock() {
        material("WIP-1", FACTORY, "PRODUCTION_BATCH", "10", "kg", "AVAILABLE");
        View c = register("w-1", StockType.MATERIAL_BATCH, "WIP-1", "2", "kg");
        service.confirm(FACTORY, c.id(), Disposition.DESTROYED, OPERATOR);
        consumption(FACTORY, 777L, "WIP-1", "8");
        var stocking = new com.cretas.aims.service.production.SettlementSemiStockingService(
                null, materialBatches, consumptions, null, null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(stocking, "sampleMovementRepository", movements);
        assertThat((BigDecimal) org.springframework.test.util.ReflectionTestUtils.invokeMethod(stocking,
                "leftoverInStorageUnit", FACTORY, materialBatches.findById("WIP-1").orElseThrow())).isEqualByComparingTo("0");
    }

    /** 撤回产出前要看得到没冲销的抽样; 盘点把净调整凑成 0 也看得到。 */
    @Test
    void outstandingSamplesBlockWithdrawingTheOutput() {
        long row = semi("SEMI-1", "10", null);
        View c = service.register(FACTORY, request("r-1", SampleType.WEIGHT_CHECK, String.valueOf(STAGE),
                StockType.SEMI_FINISHED, String.valueOf(row), StockPortion.RELEASED, null, "2", "kg",
                Disposition.DESTROYED), OPERATOR);
        outside.update("UPDATE semi_finished_inventory SET adjustment_quantity = 0 WHERE id = ?", row);
        assertThat(semiTransactions.sumBySourceType(FACTORY, row, "QC_SAMPLE_CONSUMPTION")).isEqualByComparingTo("-2");
        assertThat(semiTransactions.sumBySourceType(OTHER, row, "QC_SAMPLE_CONSUMPTION")).isEqualByComparingTo("0");
        outside.update("UPDATE semi_finished_inventory SET adjustment_quantity = -2 WHERE id = ?", row);
        service.reverse(FACTORY, c.id(), "样品退回", OPERATOR);
        assertThat(semiTransactions.sumBySourceType(FACTORY, row, "QC_SAMPLE_CONSUMPTION")).isEqualByComparingTo("0");

        goods("FG-1", FACTORY, "10", "kg");
        deductGoods("r-2", "FG-1", "2");
        assertRejected("QC_SAMPLE_OUTSTANDING", () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.cretas.aims.service.reversal.impl.ReportReversalServiceImpl.class, "refuseIfShipped", BATCH,
                List.of(finishedGoods.findById("FG-1").orElseThrow())));
    }

    // ------------------------------------------------------------------ 线上形态的真实入口

    /** OSIV 会话 + autoCommit=false + 拦截器已在同一连接上查过库 (连接处于 PG 事务中), 走真实 controller。 */
    @Test
    void worksThroughTheControllerUnderTheProductionRequestShape() throws Exception {
        goods("FG-1", FACTORY, "10", "kg");
        assertThat(((HikariDataSource) dataSource).isAutoCommit()).isFalse();
        AtomicReference<TransactionState> connection = new AtomicReference<>();
        AtomicReference<Boolean> springTransaction = new AtomicReference<>();
        OpenEntityManagerInViewInterceptor osiv = new OpenEntityManagerInViewInterceptor();
        osiv.setEntityManagerFactory(entityManagerFactory);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(exceptionHandler)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(JSON))
                .addInterceptors(new org.springframework.web.servlet.handler.WebRequestHandlerInterceptorAdapter(osiv),
                        new HandlerInterceptor() {
                            @Override
                            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                                request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, new AuthenticatedActor(
                                        AuthenticatedActorType.FACTORY_USER, OPERATOR, FACTORY, "quality_inspector"));
                                finishedGoods.findById("FG-1");   // 会话里已有旧对象, 锁内必须读到新值
                                moduleAccess.findActive(FACTORY, "1", "quality_inspection");   // 同 ModuleEnabledInterceptor
                                springTransaction.set(TransactionSynchronizationManager.isActualTransactionActive());
                                connection.set(((EntityManagerHolder) TransactionSynchronizationManager
                                        .getResource(entityManagerFactory)).getEntityManager().unwrap(Session.class)
                                        .doReturningWork(c -> c.unwrap(BaseConnection.class).getTransactionState()));
                                return true;
                            }
                        })
                .build();
        String base = "/api/mobile/" + FACTORY + "/quality/sample-consumptions";

        JsonNode candidates = call(mvc, MockMvcRequestBuilders.get(base + "/candidates")
                .param("sampleType", "WEIGHT_CHECK").param("sourceRecordId", String.valueOf(STAGE)), 200);
        assertThat(connection.get()).isEqualTo(TransactionState.OPEN);
        assertThat(springTransaction.get()).isFalse();
        assertThat(candidates.at("/data/consuming").asBoolean()).isTrue();
        assertThat(candidates.at("/data/candidates/0/stockId").asText()).isEqualTo("FG-1");

        Map<String, Object> body = Map.of("requestId", "web-1", "sampleType", "WEIGHT_CHECK",
                "sourceRecordId", String.valueOf(STAGE), "stockType", "FINISHED_GOODS", "stockId", "FG-1",
                "quantity", 2, "unit", "kg", "disposition", "SENT_OUT");
        JsonNode created = call(mvc, post(base, body), 200);
        assertThat(created.at("/data/status").asText()).isEqualTo("DEDUCTED");
        long id = created.at("/data/id").asLong();
        assertThat(call(mvc, post(base, body), 200).at("/data/id").asLong()).isEqualTo(id);   // 网络重试
        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|2.0000|AVAILABLE");

        assertThat(call(mvc, post(base, with(body, "requestId", "web-2")), 409).at("/errorCode").asText())
                .isEqualTo("QC_SAMPLE_DUPLICATE");
        JsonNode list = call(mvc, MockMvcRequestBuilders.get(base).param("batchNumber", "fg-1"), 200);
        assertThat(list.at("/data/totalElements").asLong()).isEqualTo(1);
        assertThat(call(mvc, MockMvcRequestBuilders.get(base + "/policy"), 200).at("/data/consumingTypes/0").asText())
                .isEqualTo("WEIGHT_CHECK");
        assertThat(call(mvc, post(base + "/" + id + "/reverse", Map.of("reason", "样品退回")), 200)
                .at("/data/status").asText()).isEqualTo("REVERSED");
        assertThat(goodsState("FG-1")).isEqualTo("10.0000|0.0000|0.0000|AVAILABLE");
        // 路径是别厂: 拦下
        call(mvc, post("/api/mobile/" + OTHER + "/quality/sample-consumptions", body), 403);
    }

    @Test
    void candidatesListOnlyProvableSourcesWithTheirFreeQuantity() {
        goods("FG-1", FACTORY, "10", "kg");
        goods("FG-FAR", FACTORY, "10", "kg", "PLAN-9");
        material("RAW-1", FACTORY, "RAW", "10", "kg", "AVAILABLE");
        consumption(FACTORY, BATCH, "RAW-1", "4");
        outside.update("UPDATE material_batches SET used_quantity = 4, reserved_quantity = 1 WHERE id='RAW-1'");
        long row = semi("SEMI-1", "10", "5");
        long lot = holdLot(row, "3");

        List<Candidate> found = service.candidates(FACTORY, SampleType.WEIGHT_CHECK, String.valueOf(STAGE)).candidates();
        assertThat(found).extracting(Candidate::stockId).containsExactly("RAW-1", String.valueOf(row), "FG-1");
        assertThat(found).extracting(c -> c.available().stripTrailingZeros().toPlainString()).containsExactly("5", "10", "10");
        assertThat(found.get(1).portions()).extracting(Portion::stockPortion, Portion::holdLotId,
                        p -> p.available().stripTrailingZeros().toPlainString())
                .containsExactly(org.assertj.core.groups.Tuple.tuple(StockPortion.RELEASED, null, "5"),
                        org.assertj.core.groups.Tuple.tuple(StockPortion.PENDING_LOT, lot, "3"),
                        org.assertj.core.groups.Tuple.tuple(StockPortion.PENDING_UNLOTTED, null, "2"));
    }

    // ------------------------------------------------------------------ 夹具

    private View register(String requestId, StockType type, String stockId, String quantity, String unit) {
        return register(requestId, type, stockId, quantity, unit, STAGE, SampleType.WEIGHT_CHECK);
    }

    private View register(String requestId, StockType type, String stockId, String quantity, String unit,
                          long stage, SampleType sampleType) {
        if (sampleType == SampleType.METAL_DETECTION) {
            consuming(FACTORY, "WEIGHT_CHECK", "METAL_DETECTION");
        }
        return service.register(FACTORY, request(requestId, sampleType, String.valueOf(stage), type, stockId, null, null,
                quantity, unit, null), OPERATOR);
    }

    private View deductGoods(String requestId, String stockId, String quantity) {
        return service.register(FACTORY, request(requestId, SampleType.WEIGHT_CHECK, String.valueOf(STAGE),
                StockType.FINISHED_GOODS, stockId, null, null, quantity, "kg", Disposition.DESTROYED), OPERATOR);
    }

    private static RegisterRequest request(String requestId, SampleType sampleType, String record, StockType type,
                                           String stockId, StockPortion portion, Long lot, String quantity, String unit,
                                           Disposition disposition) {
        return new RegisterRequest(requestId, sampleType, record, type, stockId, portion, lot, new BigDecimal(quantity),
                unit, disposition);
    }

    private static void assertRejected(String code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getErrorCode()).isEqualTo(code);
            assertThat(e.getActionHint()).isNotBlank();
        });
    }

    private static void assertConflict(String code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(BusinessException.class, e -> {
            assertThat(e.getCode()).isEqualTo(409);
            assertThat(e.getErrorCode()).isEqualTo(code);
            assertThat(e.getActionHint()).isNotBlank();
        });
    }

    private static List<Object> together(java.util.concurrent.Callable<?> first, java.util.concurrent.Callable<?> second)
            throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Object>> futures = new ArrayList<>();
            for (java.util.concurrent.Callable<?> call : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return call.call();
                    } catch (RuntimeException e) {
                        return e;
                    }
                }));
            }
            start.countDown();
            List<Object> results = new ArrayList<>();
            for (Future<Object> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static void consuming(String factory, String... types) {
        StringBuilder json = new StringBuilder("{\"qcSampleConsumptionByType\":{");
        for (int i = 0; i < types.length; i++) {
            json.append(i > 0 ? "," : "").append('"').append(types[i]).append("\":true");
        }
        outside.update("DELETE FROM factory_settings WHERE factory_id = ?", factory);
        insert("factory_settings", cols("factory_id", factory, "production_settings", json.append("}}").toString()));
    }

    private static void productionBatch(long id, String factory, String plan) {
        insert("production_batches", cols("id", id, "factory_id", factory, "batch_number", "LOT-" + id,
                "product_type_id", "P1", "product_name", "酱鸭", "production_plan_id", plan, "status", "COMPLETED",
                "quantity", 10, "unit", "kg"));
    }

    private static void stage(long id, String factory, long batch, String type) {
        insert("processing_stage_records", cols("id", id, "factory_id", factory, "production_batch_id", batch,
                "stage_type", type));
    }

    private static void goods(String id, String factory, String produced, String unit) {
        goods(id, factory, produced, unit, "PLAN-1");
    }

    private static void goods(String id, String factory, String produced, String unit, String plan) {
        insert("finished_goods_batches", cols("id", id, "factory_id", factory, "batch_number", id,
                "product_type_id", "P1", "product_name", "酱鸭", "produced_quantity", new BigDecimal(produced),
                "unit", unit, "production_plan_id", plan, "status", "AVAILABLE", "warehouse_id", "WH-1", "version", 0,
                "unit_cost", BigDecimal.ZERO));
    }

    private static void edge(String factory, long batch, String goods) {
        insert("batch_lineage_edges", cols("factory_id", factory, "edge_type", "PRODUCTION_TO_FINISHED",
                "source_type", "PRODUCTION_BATCH", "source_id", String.valueOf(batch), "target_type", "FINISHED_BATCH",
                "target_id", goods));
    }

    private static void ownedRaw(String id, String factory, String quantity, String unit, String status) {
        material(id, factory, "RAW", quantity, unit, status);
        outside.update("UPDATE material_batches SET ownership='COMPANY_OWNED' WHERE factory_id=? AND id=?", factory, id);
    }

    private static void material(String id, String factory, String sourceDocType, String quantity, String unit, String status) {
        boolean wip = "PRODUCTION_BATCH".equals(sourceDocType);
        insert("material_batches", cols("id", id, "factory_id", factory, "batch_number", id,
                wip ? "product_type_id" : "material_type_id", wip ? "P1" : "M1",
                "receipt_quantity", new BigDecimal(quantity), "quantity_unit", unit, "status", status,
                "source_doc_type", sourceDocType, "source_doc_id", String.valueOf(BATCH), "unit_price", 1));
    }

    private static void consumption(String factory, long batch, String material, String quantity) {
        insert("material_consumptions", cols("factory_id", factory, "production_batch_id", batch, "batch_id", material,
                "quantity", new BigDecimal(quantity), "material_type_id", "M1", "consumption_time",
                java.sql.Timestamp.valueOf(java.time.LocalDateTime.now())));
    }

    private static long semi(String number, String produced, String pending) {
        insert("semi_finished_inventory", cols("factory_id", FACTORY, "batch_id", BATCH, "intermediate_batch_no", number,
                "product_type_id", "P1", "produced_quantity", new BigDecimal(produced), "consumed_quantity", BigDecimal.ZERO,
                "available_quantity", new BigDecimal(produced), "adjustment_quantity", BigDecimal.ZERO, "unit", "kg",
                "status", "AVAILABLE", "version", 0));
        long id = outside.queryForObject("SELECT id FROM semi_finished_inventory WHERE intermediate_batch_no = ?", Long.class, number);
        if (pending != null) {
            outside.update("UPDATE semi_finished_inventory SET inspection_status='PENDING', inspection_pending_quantity=? WHERE id=?",
                    new BigDecimal(pending), id);
        }
        return id;
    }

    private static long holdLot(long semi, String open) {
        insert("semi_qc_hold_lots", cols("factory_id", FACTORY, "semi_finished_id", semi, "production_batch_id", BATCH,
                "quantity_held", new BigDecimal(open), "quantity_open", new BigDecimal(open)));
        return outside.queryForObject("SELECT max(id) FROM semi_qc_hold_lots", Long.class);
    }

    private static Long disposal(String goods, String material, String quantity) {
        insert("disposal_records", goods != null
                ? cols("factory_id", FACTORY, "finished_goods_batch_id", goods, "disposal_quantity", new BigDecimal(quantity),
                        "disposal_type", "SCRAP", "is_approved", false, "approval_status", "PENDING")
                : cols("factory_id", FACTORY, "material_batch_id", material, "disposal_quantity", new BigDecimal(quantity),
                        "disposal_type", "SCRAP", "is_approved", false, "approval_status", "PENDING"));
        return outside.queryForObject("SELECT max(id) FROM disposal_records", Long.class);
    }

    private static Map<String, Object> cols(Object... pairs) {
        Map<String, Object> row = new java.util.LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            row.put((String) pairs[i], pairs[i + 1]);
        }
        return row;
    }

    /** 其余 NOT NULL 且没有默认值的列按类型补中性值: 夹具只写与断言有关的列。 */
    private static void insert(String table, Map<String, Object> values) {
        Map<String, Object> row = new java.util.LinkedHashMap<>(values);
        for (Map<String, Object> column : outside.queryForList("SELECT column_name, data_type FROM information_schema.columns "
                + "WHERE table_schema = ? AND table_name = ? AND is_nullable = 'NO' AND column_default IS NULL "
                + "AND is_identity = 'NO'", SCHEMA, table)) {
            row.computeIfAbsent((String) column.get("column_name"), name -> switch ((String) column.get("data_type")) {
                case "numeric", "bigint", "integer", "double precision", "real", "smallint" -> 0;
                case "boolean" -> false;
                case "date" -> java.sql.Date.valueOf(java.time.LocalDate.now());
                case "timestamp without time zone", "timestamp with time zone" ->
                        java.sql.Timestamp.valueOf(java.time.LocalDateTime.now());
                default -> name.equals("id") ? UUID.randomUUID().toString() : "X";
            });
        }
        outside.update("INSERT INTO " + table + " (" + String.join(", ", row.keySet()) + ") VALUES ("
                + String.join(", ", java.util.Collections.nCopies(row.size(), "?")) + ")", row.values().toArray());
    }

    private static List<String> movementRows() {
        return outside.queryForList("SELECT movement_type || '|' || trim_scale(quantity) || '|' || trim_scale(balance_before) "
                + "|| '|' || trim_scale(balance_after) || '|' || COALESCE(reversal_of_id::text, 'null') "
                + "FROM qc_sample_stock_movements ORDER BY id", String.class);
    }

    private static Long id(String movementType) {
        return outside.queryForObject("SELECT id FROM qc_sample_stock_movements WHERE movement_type = ?", Long.class, movementType);
    }

    private static String semiState(long id) {
        return text("SELECT produced_quantity || '|' || consumed_quantity || '|' || adjustment_quantity || '|' || "
                + "available_quantity || '|' || COALESCE(inspection_status, 'null') || '|' || "
                + "COALESCE(inspection_pending_quantity::text, 'null') FROM semi_finished_inventory WHERE id=" + id);
    }

    private static String goodsState(String id) {
        return text("SELECT produced_quantity || '|' || shipped_quantity || '|' || sample_consumed_quantity || '|' || status "
                + "FROM finished_goods_batches WHERE id='" + id + "'");
    }

    private static String text(String sql) {
        return outside.queryForObject(sql, String.class);
    }

    private static BigDecimal decimal(String sql) {
        return outside.queryForObject(sql, BigDecimal.class);
    }

    private static long count(String table) {
        return outside.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder post(
            String url, Map<String, Object> body) throws Exception {
        return MockMvcRequestBuilders.post(url).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body));
    }

    private static Map<String, Object> with(Map<String, Object> body, String key, Object value) {
        Map<String, Object> copy = new java.util.HashMap<>(body);
        copy.put(key, value);
        return copy;
    }

    private static JsonNode call(MockMvc mvc, org.springframework.test.web.servlet.RequestBuilder request, int status)
            throws Exception {
        var response = mvc.perform(request).andReturn().getResponse();
        String content = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(content).isEqualTo(status);
        return JSON.readTree(content);
    }
}
