package com.cretas.aims.integration;

import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;

import com.cretas.aims.dto.factory.StocktakeDTO;
import com.cretas.aims.dto.factory.CreateStocktakeRequest;
import com.cretas.aims.dto.factory.StocktakeImportRowDTO;
import com.cretas.aims.dto.factory.StocktakeBulkImportPreviewDTO;
import com.cretas.aims.dto.factory.StocktakeCancelRequest;
import com.cretas.aims.dto.factory.StocktakeRecountRequest;
import com.cretas.aims.dto.factory.StocktakeItemUpdateDTO;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.factory.FactoryStocktake;
import com.cretas.aims.entity.factory.FactoryStocktakeItem;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.factory.FactoryStocktakeRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.service.ProductionReportCorrectionService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.factory.FactoryStocktakeService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.voucher.VoucherService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.cretas.aims.service.factory.impl.FactoryStocktakeServiceImpl;
import com.cretas.aims.service.factory.impl.StocktakeBulkImportServiceImpl;
import com.cretas.aims.service.factory.StocktakeBulkImportService;
import com.cretas.aims.service.inventory.OpeningInventoryService;
import com.cretas.aims.utils.ExcelUtil;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.io.ByteArrayInputStream;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Opt-in real JPA/PostgreSQL proof for the drift recovery boundary.  The test owns
 * a random schema and calls the real service entry; only unrelated external services
 * are mocked.  No inventory adjustment or workflow callback is faked as the recovery.
 */
@DataJpaTest(properties = {
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        // Multiple real contexts share the disposable server; keep capacity for
        // independent readback/cleanup and both concurrent stocktake transactions.
        "spring.datasource.hikari.maximum-pool-size=4",
        "spring.datasource.hikari.minimum-idle=1"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@Import({FinishedGoodsRecallGuard.class,
        FactoryStocktakeServiceImpl.class, StocktakeBulkImportServiceImpl.class, ExcelUtil.class})
class StocktakeDriftRecoveryPostgresContractTest {

    private static final String FACTORY = "S307-PG";
    private static final String WAREHOUSE = "S307-WH";
    private static final String SCHEMA = "s307_recount_"
            + UUID.randomUUID().toString().replace("-", "");

    @Autowired private EntityManager entityManager;
    @Autowired private FactoryStocktakeRepository stocktakeRepository;
    @Autowired private MaterialBatchRepository materialBatchRepository;
    @Autowired private FactoryStocktakeService stocktakeService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private DataSource dataSource;
    @Autowired private StocktakeBulkImportService bulkImportService;
    @Autowired private ExcelUtil excelUtil;

    @MockBean private UnitContractService unitContractService;
    @MockBean private InventoryLowStockEventPublisher inventoryLowStockEventPublisher;
    @MockBean private ProductionReportCorrectionService productionReportCorrectionService;
    @MockBean private VoucherService voucherService;
    @MockBean private WorkflowEngineService workflowEngineService;
    @MockBean private OpeningInventoryService openingInventoryService;

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        String safeUrl = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        String user = requiredEnv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        createSchema(safeUrl, user, password);
        registry.add("spring.datasource.url", () -> safeUrl);
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> password);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
        registry.add("spring.datasource.hikari.schema", () -> SCHEMA);
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        registry.add("spring.datasource.hikari.data-source-properties.stringtype", () -> "unspecified");
    }

    @BeforeEach
    void clearOwnedFixture() {
        new TransactionTemplate(transactionManager).execute(status -> {
            entityManager.createNativeQuery(
                            "DELETE FROM factory_stocktake_items WHERE stocktake_id IN "
                                    + "(SELECT id FROM factory_stocktakes WHERE factory_id = :factoryId)")
                    .setParameter("factoryId", FACTORY)
                    .executeUpdate();
            entityManager.createNativeQuery("DELETE FROM factory_stocktakes WHERE factory_id = :factoryId")
                    .setParameter("factoryId", FACTORY)
                    .executeUpdate();
            entityManager.createNativeQuery("DELETE FROM material_batches WHERE factory_id = :factoryId")
                    .setParameter("factoryId", FACTORY)
                    .executeUpdate();
            entityManager.createNativeQuery("DELETE FROM raw_material_types WHERE factory_id = :factoryId")
                    .setParameter("factoryId", FACTORY)
                    .executeUpdate();
            entityManager.createNativeQuery("DELETE FROM factory_warehouses WHERE factory_id = :factoryId")
                    .setParameter("factoryId", FACTORY)
                    .executeUpdate();
            entityManager.createNativeQuery("DELETE FROM users WHERE factory_id = :factoryId")
                    .setParameter("factoryId", FACTORY)
                    .executeUpdate();
            entityManager.createNativeQuery("DELETE FROM factories WHERE id = :factoryId")
                    .setParameter("factoryId", FACTORY)
                    .executeUpdate();
            entityManager.clear();
            return null;
        });
    }

    @AfterAll
    static void dropOwnedSchema() {
        String rawUrl = System.getenv("CRETAS_WORKFLOW_PG_URL");
        if (rawUrl == null || rawUrl.isBlank()) return;
        String url = DisposablePostgresTargetGuard.requireSafeUrl(rawUrl);
        String user = requiredEnv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement tableQuery = connection.createStatement();
             Statement tableDrop = connection.createStatement();
             Statement sequenceQuery = connection.createStatement();
             Statement sequenceDrop = connection.createStatement();
             Statement schemaDrop = connection.createStatement()) {
            // Drop one owned object per autocommit transaction.  A single DROP SCHEMA
            // CASCADE makes PostgreSQL lock every Hibernate-created object at once and
            // can exceed shared memory on this full-entity test schema.
            try (var tables = tableQuery.executeQuery(
                    "SELECT table_name, table_type FROM information_schema.tables "
                            + "WHERE table_schema = '" + SCHEMA + "' ORDER BY table_type, table_name")) {
                while (tables.next()) {
                    String table = tables.getString(1).replace("\"", "\"\"");
                    String type = tables.getString(2);
                    String qualified = SCHEMA + ".\"" + table + "\"";
                    if ("VIEW".equals(type)) {
                        tableDrop.execute("DROP VIEW IF EXISTS " + qualified + " CASCADE");
                    } else {
                        tableDrop.execute("DROP TABLE IF EXISTS " + qualified + " CASCADE");
                    }
                }
            }
            try (var sequences = sequenceQuery.executeQuery(
                    "SELECT sequence_name FROM information_schema.sequences WHERE sequence_schema = '"
                            + SCHEMA + "' ORDER BY sequence_name")) {
                while (sequences.next()) {
                    String sequence = sequences.getString(1).replace("\"", "\"\"");
                    sequenceDrop.execute("DROP SEQUENCE IF EXISTS " + SCHEMA + ".\""
                            + sequence + "\" CASCADE");
                }
            }
            schemaDrop.execute("DROP SCHEMA IF EXISTS " + SCHEMA);
        } catch (SQLException error) {
            throw new IllegalStateException("Failed to drop owned PostgreSQL schema " + SCHEMA, error);
        }
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void realCancellationRunsExactMigrationAndReturnsPersistedVersion() throws Exception {
        Fixture legacy = persistFixture("ST-CANCEL-LEGACY", new BigDecimal("10"),
                new BigDecimal("10"), new BigDecimal("10"));
        String legacySnapshot = readStocktakeJson(legacy.sourceId);
        dropCancellationColumns();
        try (Connection connection = dataSource.getConnection()) {
            assertThat(scalarLong(connection, "SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_schema = '" + SCHEMA + "' AND table_name = 'factory_stocktakes' "
                    + "AND column_name IN ('cancelled_by', 'cancelled_at', 'cancel_reason')")).isZero();
        }

        ClassPathResource migration = new ClassPathResource(
                "db/flyway/V20261103_82__stocktake_cancellation_audit.sql");
        String migrationSql = new String(migration.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(migrationSql);
            assertThat(scalarLong(connection, "SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_schema = '" + SCHEMA + "' AND table_name = 'factory_stocktakes' "
                    + "AND column_name IN ('cancelled_by', 'cancelled_at', 'cancel_reason')")).isEqualTo(3L);
            assertColumn(connection, "cancelled_by", "bigint", "YES");
            assertColumn(connection, "cancelled_at", "timestamp without time zone", "YES");
            assertColumn(connection, "cancel_reason", "text", "YES");
        }
        // Production migration precedes application startup. This test deliberately
        // changes Hibernate's initial varchar column to the exact migration's TEXT;
        // retire only this test pool's pre-DDL prepared statements before readback.
        dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class)
                .getHikariPoolMXBean().softEvictConnections();
        assertThat(readStocktakeJson(legacy.sourceId)).isEqualTo(legacySnapshot);

        Fixture fixture = persistCancelableFixture("ST-CANCEL-VERSION");
        CancellationBaseline baseline = new TransactionTemplate(transactionManager).execute(status -> {
            entityManager.clear();
            FactoryStocktake source = stocktakeRepository.findById(fixture.sourceId).orElseThrow();
            return new CancellationBaseline(source.getVersion(),
                    materialBatchRepository.findById(fixture.batchId).orElseThrow().getReceiptQuantity(),
                    source.getItems().get(0).getId());
        });
        Long beforeVersion = baseline.version();
        BigDecimal batchQuantityBefore = baseline.batchQuantity();
        String itemId = baseline.itemId();
        StocktakeCancelRequest request = cancelRequest(beforeVersion, "操作员主动取消本次盘点");

        StocktakeDTO response = stocktakeService.cancel(
                fixture.sourceId, FACTORY, request, 6000L);
        assertThat(response.getStatus()).isEqualTo(FactoryStocktake.Status.CANCELLED.name());
        assertThat(response.getVersion()).isEqualTo(beforeVersion + 1);
        assertThat(response.getCancelledBy()).isEqualTo(6000L);
        assertThat(response.getCancelReason()).isEqualTo(request.getReason());

        new TransactionTemplate(transactionManager).execute(status -> {
            entityManager.clear();
            FactoryStocktake persisted = stocktakeRepository.findById(fixture.sourceId).orElseThrow();
            assertThat(persisted.getStatus()).isEqualTo(FactoryStocktake.Status.CANCELLED);
            assertThat(persisted.getVersion()).isEqualTo(beforeVersion + 1);
            assertThat(persisted.getCancelledBy()).isEqualTo(6000L);
            assertThat(persisted.getCancelReason()).isEqualTo(request.getReason());
            assertThat(persisted.getItems()).hasSize(1);
            assertThat(persisted.getItems().get(0).getId()).isEqualTo(itemId);
            assertThat(materialBatchRepository.findById(fixture.batchId).orElseThrow().getReceiptQuantity())
                    .isEqualByComparingTo(batchQuantityBefore);
            assertThat(stocktakeRepository.findActiveStocktakesForWarehouseAndMonth(
                    FACTORY, WAREHOUSE, "2026-10"))
                    .noneMatch(stocktake -> stocktake.getId().equals(fixture.sourceId));
            return null;
        });
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void realExcelOpeningKeepsTwoRowsAmong85BatchesAfterAuditedCancellation() {
        new TransactionTemplate(transactionManager).execute(status -> {
            seedParentFixture();
            for (int i = 0; i < 85; i++) {
                MaterialBatch batch = new MaterialBatch();
                batch.setId("S302-PG-BATCH-" + i);
                batch.setFactoryId(FACTORY);
                batch.setBatchNumber("S302-PG-" + i);
                batch.setMaterialTypeId("S307-MATERIAL");
                batch.setReceiptDate(LocalDate.now());
                batch.setWarehouseId(WAREHOUSE);
                batch.setReceiptQuantity(i < 2 ? BigDecimal.ZERO : BigDecimal.TEN);
                batch.setQuantityUnit("kg");
                batch.setUsedQuantity(BigDecimal.ZERO);
                batch.setReservedQuantity(BigDecimal.ZERO);
                batch.setStatus(MaterialBatchStatus.AVAILABLE);
                batch.setCreatedBy(6000L);
                materialBatchRepository.save(batch);
            }
            return null;
        });
        String batchesBefore = ownedRowsJson("material_batches");
        CreateStocktakeRequest manual = new CreateStocktakeRequest();
        manual.setWarehouseId(WAREHOUSE);
        manual.setAdHoc(true);
        manual.setAdHocReason("Isolated PostgreSQL whole-warehouse control");
        StocktakeDTO wide = stocktakeService.initiate(FACTORY, manual, 6000L);
        assertThat(wide.getItems()).hasSize(85);
        String oldItems = stocktakeItemsJson(wide.getId());
        StocktakeDTO cancelled = stocktakeService.cancel(wide.getId(), FACTORY,
                cancelRequest(wide.getVersion(), "Retain wide snapshot and retry only selected opening rows"), 6000L);
        assertThat(cancelled.getStatus()).isEqualTo("CANCELLED");
        assertThat(stocktakeItemsJson(wide.getId())).isEqualTo(oldItems);
        assertThat(ownedRowsJson("material_batches")).isEqualTo(batchesBefore);

        StocktakeImportRowDTO first = new StocktakeImportRowDTO();
        first.setMaterialName("S307 drift material");
        first.setBatchNumber("S302-PG-0");
        first.setUnit("kg");
        first.setActualQty(new BigDecimal("0.01"));
        StocktakeImportRowDTO second = new StocktakeImportRowDTO();
        second.setMaterialName("S307 drift material");
        second.setBatchNumber("S302-PG-1");
        second.setUnit("kg");
        second.setActualQty(BigDecimal.ONE);
        byte[] workbook = excelUtil.exportToExcel(List.of(first, second), StocktakeImportRowDTO.class, "库存盘点");
        String tasksBeforePreview = ownedRowsJson("factory_stocktakes");
        StocktakeBulkImportPreviewDTO preview = bulkImportService.preview(FACTORY, WAREHOUSE,
                FactoryStocktake.ImportMode.OPENING, new ByteArrayInputStream(workbook));
        assertThat(preview.getTotalRows()).isEqualTo(2);
        assertThat(preview.getMatchedCount()).isEqualTo(2);
        assertThat(preview.getErrors()).isEmpty();
        assertThat(preview.getStocktakeId()).isNull();
        assertThat(ownedRowsJson("factory_stocktakes")).isEqualTo(tasksBeforePreview);
        StocktakeBulkImportPreviewDTO confirmed = bulkImportService.confirm(FACTORY, WAREHOUSE,
                LocalDate.now().toString().substring(0, 7), "Isolated two-row opening retry",
                FactoryStocktake.ImportMode.OPENING, new ByteArrayInputStream(workbook), 6000L);
        assertThat(confirmed.getErrors()).isEmpty();
        assertThat(confirmed.getStocktakeId()).isNotEqualTo(wide.getId());
        new TransactionTemplate(transactionManager).execute(status -> {
            entityManager.clear();
            FactoryStocktake persisted = stocktakeRepository.findById(confirmed.getStocktakeId()).orElseThrow();
            assertThat(persisted.getStatus()).isEqualTo(FactoryStocktake.Status.COUNTING);
            assertThat(persisted.getImportMode()).isEqualTo(FactoryStocktake.ImportMode.OPENING);
            assertThat(persisted.getItems()).hasSize(2)
                    .extracting(FactoryStocktakeItem::getMaterialBatchId)
                    .containsExactlyInAnyOrder("S302-PG-BATCH-0", "S302-PG-BATCH-1");
            for (FactoryStocktakeItem item : persisted.getItems()) {
                assertThat(item.getSystemQty()).isZero();
                assertThat(item.getActualQty()).isEqualByComparingTo(
                        item.getMaterialBatchId().endsWith("-0") ? "0.01" : "1");
            }
            assertThat(persisted.getSubmittedAt()).isNull();
            assertThat(persisted.getApprovedAt()).isNull();
            assertThat(persisted.getAppliedAt()).isNull();
            assertThat(persisted.getWorkflowInstanceId()).isNull();
            return null;
        });
        assertThat(stocktakeItemsJson(wide.getId())).isEqualTo(oldItems);
        assertThat(ownedRowsJson("material_batches")).isEqualTo(batchesBefore);
        verifyNoInteractions(openingInventoryService, voucherService, workflowEngineService);
    }

    private String ownedRowsJson(String table) {
        if (!List.of("material_batches", "factory_stocktakes").contains(table)) {
            throw new IllegalArgumentException("Unexpected owned fixture table");
        }
        return new TransactionTemplate(transactionManager).execute(status ->
                entityManager.createNativeQuery("SELECT COALESCE(jsonb_agg(to_jsonb(t) ORDER BY t.id), '[]'::jsonb)::text FROM "
                        + table + " t WHERE t.factory_id = :factoryId")
                        .setParameter("factoryId", FACTORY).getSingleResult().toString());
    }

    private String stocktakeItemsJson(String stocktakeId) {
        return new TransactionTemplate(transactionManager).execute(status ->
                entityManager.createNativeQuery("SELECT COALESCE(jsonb_agg(to_jsonb(i) ORDER BY i.id), '[]'::jsonb)::text "
                        + "FROM factory_stocktake_items i JOIN factory_stocktakes s ON s.id=i.stocktake_id "
                        + "WHERE s.factory_id=:factoryId AND s.id=:stocktakeId")
                        .setParameter("factoryId", FACTORY).setParameter("stocktakeId", stocktakeId)
                        .getSingleResult().toString());
    }

    @Test
    void realServiceRecoversDriftAndPersistsOnlyAuditPlusFreshSnapshot() {
        Fixture fixture = persistFixture("ST-DRIFT-1", new BigDecimal("10"), new BigDecimal("11"),
                new BigDecimal("12"));
        FactoryStocktake approvedBefore = fixture.source();
        Long submittedByBefore = approvedBefore.getSubmittedBy();
        LocalDateTime submittedAtBefore = approvedBefore.getSubmittedAt();
        Long approvedByBefore = approvedBefore.getApprovedBy();
        LocalDateTime approvedAtBefore = approvedBefore.getApprovedAt();
        String workflowBefore = approvedBefore.getWorkflowInstanceId();
        StocktakeRecountRequest request = request(approvedBefore.getVersion(), "同仓调拨后重新盘点");

        assertThatThrownBy(() -> stocktakeService.recountAfterDrift(
                fixture.source().getId(), FACTORY, request, 7001L, "operator"))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(403);
                    assertThat(error.getErrorCode()).isEqualTo("STOCKTAKE_RECOUNT_ROLE_FORBIDDEN");
                });
        entityManager.clear();
        assertThat(stocktakeRepository.findById(fixture.source().getId()).orElseThrow().getStatus())
                .isEqualTo(FactoryStocktake.Status.APPROVED);

        StocktakeDTO child = stocktakeService.recountAfterDrift(
                fixture.source().getId(), FACTORY, request, 7001L, "warehouse_manager");
        entityManager.flush();
        entityManager.clear();

        FactoryStocktake source = stocktakeRepository.findById(fixture.source().getId()).orElseThrow();
        FactoryStocktake fresh = stocktakeRepository.findById(child.getId()).orElseThrow();
        assertThat(source.getStatus()).isEqualTo(FactoryStocktake.Status.RECOUNT_REQUIRED);
        assertThat(source.getSubmittedBy()).isEqualTo(submittedByBefore);
        assertThat(source.getSubmittedAt()).isEqualTo(submittedAtBefore);
        assertThat(source.getApprovedBy()).isEqualTo(approvedByBefore);
        assertThat(source.getApprovedAt()).isEqualTo(approvedAtBefore);
        assertThat(source.getWorkflowInstanceId()).isEqualTo(workflowBefore);
        assertThat(source.getItems().get(0).getSystemQty()).isEqualByComparingTo("10");
        assertThat(source.getItems().get(0).getActualQty()).isEqualByComparingTo("11");
        assertThat(source.getRecountStocktakeId()).isEqualTo(fresh.getId());
        assertThat(fresh.getStatus()).isEqualTo(FactoryStocktake.Status.INITIATED);
        assertThat(fresh.getRecountSourceStocktakeId()).isEqualTo(source.getId());
        assertThat(fresh.getItems().get(0).getSystemQty()).isEqualByComparingTo("12");
        assertThat(fresh.getItems().get(0).getActualQty()).isNull();
        assertThat(materialBatchRepository.findById(fixture.batch().getId()).orElseThrow()
                .getReceiptQuantity()).isEqualByComparingTo("12");

        StocktakeDTO idempotent = stocktakeService.recountAfterDrift(
                source.getId(), FACTORY, request, 7001L, "warehouse_manager");
        assertThat(idempotent.getId()).isEqualTo(fresh.getId());
        assertThat(stocktakeRepository.findByFactoryIdAndPeriodMonth(FACTORY, source.getPeriodMonth()))
                .extracting(FactoryStocktake::getStatus)
                .containsExactlyInAnyOrder(FactoryStocktake.Status.RECOUNT_REQUIRED,
                        FactoryStocktake.Status.INITIATED);
    }

    @Test
    void realServiceRejectsStaleVersionAndNoDriftWithoutMutation() {
        Fixture stale = persistFixture("ST-STALE", new BigDecimal("10"), new BigDecimal("11"),
                new BigDecimal("12"));
        StocktakeRecountRequest staleRequest = request(stale.source().getVersion() - 1, "stale");
        assertThatThrownBy(() -> stocktakeService.recountAfterDrift(
                stale.source().getId(), FACTORY, staleRequest, 7001L, "warehouse_manager"))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("STALE_STOCKTAKE_VERSION"));
        entityManager.clear();
        assertThat(stocktakeRepository.findById(stale.source().getId()).orElseThrow().getStatus())
                .isEqualTo(FactoryStocktake.Status.APPROVED);

        Fixture noDrift = persistFixture("ST-NO-DRIFT", new BigDecimal("10"), new BigDecimal("11"),
                new BigDecimal("10"));
        StocktakeRecountRequest noDriftRequest = request(noDrift.source().getVersion(), "误操作");
        assertThatThrownBy(() -> stocktakeService.recountAfterDrift(
                noDrift.source().getId(), FACTORY, noDriftRequest, 7001L, "warehouse_manager"))
                .isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("STOCKTAKE_RECOUNT_NOT_REQUIRED"));
        entityManager.clear();
        assertThat(stocktakeRepository.findById(noDrift.source().getId()).orElseThrow().getStatus())
                .isEqualTo(FactoryStocktake.Status.APPROVED);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentRecoveryRequestsShareOneLockedChild() throws Exception {
        Fixture fixture = persistFixture("ST-CONCURRENT", new BigDecimal("10"),
                new BigDecimal("11"), new BigDecimal("12"));
        Long version = fixture.source().getVersion();
        StocktakeRecountRequest request = request(version, "并发恢复");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try (Connection lockConnection = dataSource.getConnection();
             PreparedStatement lock = lockConnection.prepareStatement(
                     "SELECT id FROM factory_stocktakes WHERE id = ? FOR UPDATE")) {
            lockConnection.setAutoCommit(false);
            lock.setString(1, fixture.sourceId);
            lock.executeQuery().close();

            Future<StocktakeDTO> first = executor.submit(() -> stocktakeService.recountAfterDrift(
                    fixture.sourceId, FACTORY, request, 7001L, "warehouse_manager"));
            assertThatThrownBy(() -> first.get(300, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);

            Future<StocktakeDTO> second = executor.submit(() -> stocktakeService.recountAfterDrift(
                    fixture.sourceId, FACTORY, request, 7002L, "warehouse_manager"));
            assertThatThrownBy(() -> second.get(300, TimeUnit.MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);

            lockConnection.commit();
            StocktakeDTO firstResult = first.get(10, TimeUnit.SECONDS);
            StocktakeDTO secondResult = second.get(10, TimeUnit.SECONDS);
            assertThat(firstResult.getId()).isEqualTo(secondResult.getId());
            entityManager.clear();
            assertThat(stocktakeRepository.findByFactoryIdAndPeriodMonth(FACTORY, "2026-10"))
                    .filteredOn(stocktake -> stocktake.getRecountSourceStocktakeId() != null)
                    .hasSize(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void finishedGoodsGainPostsQuantityAndPreservesRecallIsolation(boolean recalled) {
        seedParentFixture();
        var product = new ProductType();
        product.setFactoryId(FACTORY);
        product.setCode("STOCKTAKE-FG");
        product.setName("盘盈成品");
        product.setUnit("盒");
        entityManager.persist(product);
        var batch = new FinishedGoodsBatch();
        batch.setFactoryId(FACTORY);
        batch.setBatchNumber("STOCKTAKE-FG");
        batch.setWarehouseId(WAREHOUSE);
        batch.setProductTypeId(product.getId());
        batch.setProducedQuantity(BigDecimal.ZERO);
        batch.setUnit("盒");
        batch.setStatus(FinishedGoodsBatch.Status.DEPLETED);
        entityManager.persist(batch);
        if (recalled) {
            FinishedGoodsRecallFixture.linkFrozenStock(entityManager, FACTORY, batch.getId());
        }
        var stocktake = new FactoryStocktake();
        stocktake.setFactoryId(FACTORY);
        stocktake.setStocktakeNo("STOCKTAKE-FG");
        stocktake.setWarehouseId(WAREHOUSE);
        stocktake.setPeriodMonth("2026-11");
        stocktake.setInventoryScope(FactoryStocktake.InventoryScope.FINISHED_GOODS);
        stocktake.setStatus(FactoryStocktake.Status.APPROVED);
        stocktake.setInitiatedBy(6000L);
        stocktake.setInitiatedAt(LocalDateTime.now());
        var item = new FactoryStocktakeItem();
        item.setStocktake(stocktake);
        item.setFinishedGoodsBatchId(batch.getId());
        item.setProductTypeId(product.getId());
        item.setQuantityUnit("盒");
        item.setSystemQty(BigDecimal.ZERO);
        item.setActualQty(new BigDecimal("3"));
        stocktake.setItems(List.of(item));
        entityManager.persist(stocktake);
        entityManager.flush();
        entityManager.clear();

        stocktakeService.apply(stocktake.getId(), FACTORY, 7000L);

        entityManager.flush();
        entityManager.clear();
        FinishedGoodsBatch posted = entityManager.find(FinishedGoodsBatch.class, batch.getId());
        assertThat(posted.getStatus()).as("盘盈后成品状态").isEqualTo(recalled ? "DEFECTIVE" : "AVAILABLE");
        assertThat(posted.getProducedQuantity()).isEqualByComparingTo("3");
        assertThat(entityManager.find(FactoryStocktake.class, stocktake.getId()).getStatus())
                .isEqualTo(FactoryStocktake.Status.APPLIED);
        assertThat(entityManager.createNativeQuery("SELECT adjustment_quantity FROM finished_goods_adjustment_log "
                        + "WHERE batch_id = :id AND reference_type = 'STOCKTAKE'", BigDecimal.class)
                .setParameter("id", batch.getId()).getSingleResult()).isEqualTo(new BigDecimal("3.0000"));
    }

    @Test
    void sixDecimalSnapshotRejectsOneMicroUnitOfDrift() {
        Fixture fixture = persistFixture("STOCKTAKE-MICRO-DRIFT", new BigDecimal("0.814123"),
                new BigDecimal("0.500000"), new BigDecimal("0.814124"));
        assertThatThrownBy(() -> stocktakeService.apply(fixture.sourceId, FACTORY, 7000L))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.getErrorCode()).isEqualTo("STOCKTAKE_DRIFT"));
    }

    @Test
    void trailingZeroSnapshotRejectsOneMicroUnitAndAdvisesRecount() {
        Fixture fixture = persistFixture("STOCKTAKE-ZERO-DRIFT", new BigDecimal("10.000000"),
                new BigDecimal("9.000000"), new BigDecimal("10.000001"));
        assertThatThrownBy(() -> stocktakeService.apply(fixture.sourceId, FACTORY, 7000L))
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getErrorCode()).isEqualTo("STOCKTAKE_DRIFT");
                    assertThat(error.getMessage()).contains("重新盘点");
                    assertThat(error.getActionHint()).contains("历史四位快照", "重盘");
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.814", "0.814123"})
    void rawStocktakeShortagePersistsExactReceiptAndAudit(String shortage) {
        BigDecimal before = new BigDecimal("1.628");
        BigDecimal delta = new BigDecimal(shortage).negate();
        BigDecimal after = before.add(delta);
        Fixture fixture = persistFixture("STOCKTAKE-PRECISION", before, before, before);
        FactoryStocktake stocktake = stocktakeRepository.findById(fixture.sourceId).orElseThrow();
        stocktake.setStatus(FactoryStocktake.Status.COUNTING);
        var count = new StocktakeItemUpdateDTO();
        count.setItemId(stocktake.getItems().get(0).getId());
        count.setActualQty(after);
        stocktakeService.updateItems(fixture.sourceId, FACTORY, List.of(count), 6001L);
        stocktake.setStatus(FactoryStocktake.Status.APPROVED);
        entityManager.flush();
        entityManager.clear();
        stocktakeService.apply(fixture.sourceId, FACTORY, 7000L);
        entityManager.flush();
        entityManager.clear();
        assertThat(materialBatchRepository.findById(fixture.batchId).orElseThrow().getReceiptQuantity())
                .isEqualTo(after.setScale(6));
        var adjustment = (Object[]) entityManager.createNativeQuery("""
                SELECT adjustment_quantity, quantity_before, quantity_after FROM material_batch_adjustments
                WHERE material_batch_id = :id AND adjustment_type = 'STOCKTAKE'
                """).setParameter("id", fixture.batchId).getSingleResult();
        assertThat(adjustment).containsExactly(delta.setScale(6), before.setScale(6), after.setScale(6));
        assertThat(((BigDecimal) adjustment[2]).subtract((BigDecimal) adjustment[1])).isEqualTo(adjustment[0]);
    }

    private Fixture persistFixture(String stocktakeNo, BigDecimal systemQty,
            BigDecimal actualQty, BigDecimal liveQty) {
        return new TransactionTemplate(transactionManager).execute(status -> {
        seedParentFixture();
        MaterialBatch batch = new MaterialBatch();
        batch.setId(UUID.randomUUID().toString());
        batch.setFactoryId(FACTORY);
        batch.setBatchNumber("S307-BATCH-" + UUID.randomUUID().toString().substring(0, 8));
        batch.setMaterialTypeId("S307-MATERIAL");
        batch.setReceiptDate(LocalDate.now());
        batch.setWarehouseId(WAREHOUSE);
        batch.setReceiptQuantity(liveQty);
        batch.setQuantityUnit("kg");
        batch.setUsedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setStatus(MaterialBatchStatus.AVAILABLE);
        batch.setCreatedBy(7000L);
        materialBatchRepository.save(batch);

        FactoryStocktake source = new FactoryStocktake();
        source.setId(UUID.randomUUID().toString());
        source.setFactoryId(FACTORY);
        source.setStocktakeNo(stocktakeNo);
        source.setWarehouseId(WAREHOUSE);
        source.setInventoryScope(FactoryStocktake.InventoryScope.RAW_MATERIAL);
        source.setPeriodMonth("2026-10");
        source.setInventoryCutoffAt(LocalDateTime.now().minusMinutes(10));
        source.setReconciliationStartAt(LocalDateTime.now().minusDays(1));
        source.setReconciliationEndAt(source.getInventoryCutoffAt());
        source.setReconciliationPreset("LAST_7_DAYS");
        source.setStatus(FactoryStocktake.Status.APPROVED);
        source.setInitiatedBy(6000L);
        source.setInitiatedAt(LocalDateTime.now().minusMinutes(9));
        source.setSubmittedBy(6001L);
        source.setSubmittedAt(LocalDateTime.now().minusMinutes(8));
        source.setApprovedBy(7000L);
        source.setApprovedAt(LocalDateTime.now().minusMinutes(7));
        source.setWorkflowInstanceId("oa-s307-1");
        FactoryStocktakeItem item = new FactoryStocktakeItem();
        item.setId(UUID.randomUUID().toString());
        item.setStocktake(source);
        item.setMaterialBatchId(batch.getId());
        item.setRawMaterialTypeId(batch.getMaterialTypeId());
        item.setQuantityUnit("kg");
        item.setSystemQty(systemQty);
        item.setActualQty(actualQty);
        item.setDifferenceQty(actualQty.subtract(systemQty));
        item.setDifferenceType(FactoryStocktakeItem.DifferenceType.SURPLUS);
        source.setItems(List.of(item));
        stocktakeRepository.save(source);
        entityManager.flush();
        entityManager.clear();
        return new Fixture(source.getId(), batch.getId());
        });
    }

    private Fixture persistCancelableFixture(String stocktakeNo) {
        Fixture fixture = persistFixture(stocktakeNo, new BigDecimal("10"),
                new BigDecimal("10"), new BigDecimal("10"));
        new TransactionTemplate(transactionManager).execute(status -> {
            FactoryStocktake source = stocktakeRepository.findById(fixture.sourceId).orElseThrow();
            source.setStatus(FactoryStocktake.Status.COUNTING);
            source.setSubmittedBy(null);
            source.setSubmittedAt(null);
            source.setApprovedBy(null);
            source.setApprovedAt(null);
            source.setWorkflowInstanceId(null);
            stocktakeRepository.saveAndFlush(source);
            entityManager.clear();
            return null;
        });
        return fixture;
    }

    private void seedParentFixture() {
        entityManager.createNativeQuery(
                        "INSERT INTO factories "
                                + "(id, name, type, level, is_active, manually_verified, ai_weekly_quota, created_at, updated_at) "
                                + "VALUES (:id, :name, 'FACTORY', 0, TRUE, FALSE, 20, NOW(), NOW()) "
                                + "ON CONFLICT (id) DO NOTHING")
                .setParameter("id", FACTORY)
                .setParameter("name", "S307 PG drift recovery")
                .executeUpdate();
        for (Long actorId : List.of(6000L, 6001L, 7000L, 7001L, 7002L)) {
            entityManager.createNativeQuery(
                            "INSERT INTO users "
                                    + "(id, factory_id, username, password_hash, is_active, created_at, updated_at) "
                                    + "VALUES (:id, :factoryId, :username, 'test', TRUE, NOW(), NOW()) "
                                    + "ON CONFLICT (id) DO NOTHING")
                    .setParameter("id", actorId)
                    .setParameter("factoryId", FACTORY)
                    .setParameter("username", "s307-pg-actor-" + actorId)
                    .executeUpdate();
        }
        entityManager.createNativeQuery(
                        "INSERT INTO factory_warehouses "
                                + "(id, factory_id, code, name, type, is_active, created_at, updated_at) "
                                + "VALUES (:id, :factoryId, 'WH-LOG', 'S307 logistics warehouse', 'LOGISTICS', TRUE, NOW(), NOW()) "
                                + "ON CONFLICT (id) DO NOTHING")
                .setParameter("id", WAREHOUSE)
                .setParameter("factoryId", FACTORY)
                .executeUpdate();
        entityManager.createNativeQuery(
                        "INSERT INTO raw_material_types "
                                + "(id, factory_id, code, name, category, main_category, is_byproduct, self_supplied, "
                                + "unit, is_active, is_abaca_packaging, tax_treatment, created_by, created_at, updated_at) "
                                + "VALUES (:id, :factoryId, 'S307-MAT', 'S307 drift material', '肉类', '原料', "
                                + "FALSE, FALSE, 'kg', TRUE, FALSE, 'TAXABLE', 7000, NOW(), NOW()) "
                                + "ON CONFLICT (id) DO NOTHING")
                .setParameter("id", "S307-MATERIAL")
                .setParameter("factoryId", FACTORY)
                .executeUpdate();
    }

    private StocktakeRecountRequest request(Long version, String reason) {
        StocktakeRecountRequest request = new StocktakeRecountRequest();
        request.setExpectedVersion(version);
        request.setReason(reason);
        return request;
    }

    private StocktakeCancelRequest cancelRequest(Long version, String reason) {
        StocktakeCancelRequest request = new StocktakeCancelRequest();
        request.setExpectedVersion(version);
        request.setReason(reason);
        return request;
    }

    private final class Fixture {
        private final String sourceId;
        private final String batchId;

        private Fixture(String sourceId, String batchId) {
            this.sourceId = sourceId;
            this.batchId = batchId;
        }

        FactoryStocktake source() {
            return stocktakeRepository.findById(sourceId).orElseThrow();
        }

        MaterialBatch batch() {
            return materialBatchRepository.findById(batchId).orElseThrow();
        }
    }

    private record CancellationBaseline(Long version, BigDecimal batchQuantity, String itemId) {
    }

    private static void createSchema(String url, String user, String password) {
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
        } catch (SQLException error) {
            throw new IllegalStateException("Failed to create owned PostgreSQL schema " + SCHEMA, error);
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalStateException(name + " must be set");
        return value;
    }

    private static long scalarLong(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             var result = statement.executeQuery(sql)) {
            if (!result.next()) throw new AssertionError("No scalar result for: " + sql);
            return result.getLong(1);
        }
    }

    private void dropCancellationColumns() throws SQLException {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE " + SCHEMA + ".factory_stocktakes "
                    + "DROP COLUMN IF EXISTS cancelled_by, DROP COLUMN IF EXISTS cancelled_at, "
                    + "DROP COLUMN IF EXISTS cancel_reason");
        }
    }

    private String readStocktakeJson(String stocktakeId) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT to_jsonb(t)::text FROM " + SCHEMA + ".factory_stocktakes t WHERE id = ?")) {
            statement.setString(1, stocktakeId);
            try (var result = statement.executeQuery()) {
                if (!result.next()) throw new AssertionError("Missing stocktake " + stocktakeId);
                return result.getString(1);
            }
        }
    }

    private void assertColumn(Connection connection, String column, String dataType, String nullable)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT data_type, is_nullable FROM information_schema.columns "
                        + "WHERE table_schema = ? AND table_name = 'factory_stocktakes' AND column_name = ?")) {
            statement.setString(1, SCHEMA);
            statement.setString(2, column);
            try (var result = statement.executeQuery()) {
                assertThat(result.next()).as("column %s exists", column).isTrue();
                assertThat(result.getString("data_type")).isEqualTo(dataType);
                assertThat(result.getString("is_nullable")).isEqualTo(nullable);
            }
        }
    }
}
