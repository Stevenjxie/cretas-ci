package com.cretas.aims.repository;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.config.UnitOfMeasurementRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsInboundLedgerRepository;
import com.cretas.aims.repository.material.MaterialPackagingSpecRepository;
import com.cretas.aims.repository.unit.ProductUnitConversionRepository;
import com.cretas.aims.service.inventory.InventoryInboundSummaryService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B291 PostgreSQL proof for the period inbound-flow totals: raw side ({@link MaterialBatchRepository#sumInboundFlowBySourceAndUnit})
 * and finished side read from the finished-goods inbound ledger ({@link FinishedGoodsInboundLedgerRepository}),
 * aggregated per normalized unit in {@link InventoryInboundSummaryService} (real {@link UnitContractServiceImpl}).
 *
 * <p>Finished-goods sample: first receipts and an append receipt across months, transfer-in and quarantine-in rows
 * (not production), a REVERSED batch, a soft-deleted batch, a superseded ledger row, kg / KG / 公斤 and an unknown
 * unit, and ledger rows that cross factories in both directions.
 */
@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=create", "spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class InventoryInboundSummaryPostgresRepositoryQueryValidationTest {

    private static final String FACTORY = "IT-B291-INBOUND";
    private static final String OTHER_FACTORY = "IT-B291-INBOUND-OTHER";
    private static final String SCHEMA = "b291_inbound_" + UUID.randomUUID().toString().replace("-", "");
    private static final LocalDate FROM = LocalDate.of(2026, 11, 1);
    private static final LocalDate TO = LocalDate.of(2026, 11, 30);

    @Autowired private MaterialBatchRepository materialBatches;
    @Autowired private FinishedGoodsBatchRepository finishedBatches;
    @Autowired private FinishedGoodsInboundLedgerRepository ledger;
    @Autowired private UnitOfMeasurementRepository unitRepository;
    @Autowired private ProductUnitConversionRepository conversionRepository;
    @Autowired private MaterialPackagingHierarchyRepository packagingRepository;
    @Autowired private MaterialPackagingSpecRepository packagingSpecRepository;
    @Autowired private JdbcTemplate jdbcTemplate;

    @BeforeAll
    static void createIsolatedSchema() throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        try (var connection = DriverManager.getConnection(url, requiredEnv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA \"" + SCHEMA + "\"");
        }
    }

    @AfterAll
    static void dropIsolatedSchema() throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        try (var connection = DriverManager.getConnection(url, requiredEnv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS \"" + SCHEMA + "\" CASCADE");
        }
    }

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> requiredEnv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO \"" + SCHEMA + "\"");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @BeforeEach
    void seed() {
        // Only the rows under test are seeded, not their FK targets: drop the FKs Hibernate generated in this
        // disposable schema. Owner-level DDL, no superuser needed.
        jdbcTemplate.execute("""
                DO $$ DECLARE r record; BEGIN
                  FOR r IN SELECT conrelid::regclass AS tbl, conname FROM pg_constraint
                           WHERE conrelid IN ('material_batches'::regclass, 'material_batch_adjustments'::regclass,
                                              'finished_goods_batches'::regclass,
                                              'finished_goods_adjustment_log'::regclass,
                                              'finished_goods_inbound_ledger'::regclass)
                             AND contype = 'f' LOOP
                    EXECUTE 'ALTER TABLE ' || r.tbl || ' DROP CONSTRAINT ' || quote_ident(r.conname);
                  END LOOP;
                END $$""");
        jdbcTemplate.execute("DROP TABLE IF EXISTS flyway_schema_history");
        jdbcTemplate.update("DELETE FROM material_batch_adjustments");
        jdbcTemplate.update("DELETE FROM material_batches");
        jdbcTemplate.update("DELETE FROM finished_goods_inbound_ledger");
        jdbcTemplate.update("DELETE FROM finished_goods_adjustment_log");
        jdbcTemplate.update("DELETE FROM finished_goods_batches");

        // ---- raw material, this factory (unchanged by B291 scheme A) ----
        raw("R1", FACTORY, "PURCHASE_RECEIVE", "kg", "100", LocalDate.of(2026, 11, 5));
        raw("R2", FACTORY, null, " kg ", "20.5", LocalDate.of(2026, 11, 30));           // manual create, last day
        raw("R3", FACTORY, "CUSTOMER_MATERIAL_ARRIVAL", "箱", "10", LocalDate.of(2026, 11, 1));
        raw("R4", FACTORY, "PURCHASE_RECEIVE", "kg", "999", LocalDate.of(2026, 10, 31)); // last month
        raw("R5", FACTORY, "PURCHASE_RECEIVE", "kg", "777", LocalDate.of(2026, 12, 1));  // next month
        raw("R6", FACTORY, "MATERIAL_REQUISITION", "kg", "50", LocalDate.of(2026, 11, 10)); // workshop move copy
        raw("R7", FACTORY, "TRANSFER_IN", "kg", "5", LocalDate.of(2026, 11, 11));
        raw("R8", FACTORY, "PURCHASE_RECEIVE", "kg", "30", LocalDate.of(2026, 11, 12)); // received 25, raised to 30 later
        raw("R9", FACTORY, "PURCHASE_RECEIVE", "kg", "40", LocalDate.of(2026, 11, 12)); // soft-deleted below
        raw("R10", FACTORY, null, "kg", "60", LocalDate.of(2026, 11, 13));             // WIP (product_type_id) below
        raw("X1", OTHER_FACTORY, "PURCHASE_RECEIVE", "kg", "5000", LocalDate.of(2026, 11, 5));
        jdbcTemplate.update("UPDATE material_batches SET deleted_at = ? WHERE id = 'R9'",
                Timestamp.valueOf(LocalDateTime.of(2026, 11, 20, 8, 0)));
        jdbcTemplate.update("UPDATE material_batches SET product_type_id = 'PT-WIP' WHERE id = 'R10'");
        rawAdjustment("A1", "R8", "INCREASE", "25", "30");
        rawAdjustment("A2", "R8", "PURCHASE_RETURN", "30", "28"); // return does not touch receipt_quantity

        // ---- finished goods batches (current quantities do not matter: the ledger is the inbound flow) ----
        finished("F1", FACTORY, "kg", "80", FinishedGoodsBatch.Status.AVAILABLE);
        finished("F2", FACTORY, "kg", "30", FinishedGoodsBatch.Status.AVAILABLE);   // 50 received, 20 disposed later
        finished("F3", FACTORY, "箱", "12", FinishedGoodsBatch.Status.AVAILABLE);
        finished("F4", FACTORY, "kg", "75", FinishedGoodsBatch.Status.AVAILABLE);   // 70 in Oct + 5 appended in Nov
        finished("F5", FACTORY, "kg", "66", FinishedGoodsBatch.Status.AVAILABLE);
        finished("F6", FACTORY, "kg", "15", FinishedGoodsBatch.Status.AVAILABLE);   // transfer target
        finished("F7", FACTORY, "kg", "90", FinishedGoodsBatch.Status.REVERSED);
        finished("F8", FACTORY, "kg", "9", FinishedGoodsBatch.Status.AVAILABLE);    // sales return
        finished("F9", FACTORY, "kg", "8", FinishedGoodsBatch.Status.DEFECTIVE);    // quarantine target
        finished("F10", FACTORY, "kg", "32", FinishedGoodsBatch.Status.AVAILABLE);  // produced Oct, 8 moved to quarantine Nov
        finished("F11", FACTORY, "kg", "33", FinishedGoodsBatch.Status.AVAILABLE);  // soft-deleted below
        finished("F12", FACTORY, "KG", "10", FinishedGoodsBatch.Status.AVAILABLE);
        finished("F13", FACTORY, "公斤", "20", FinishedGoodsBatch.Status.AVAILABLE);
        finished("F14", FACTORY, "坨", "3", FinishedGoodsBatch.Status.AVAILABLE);    // unknown unit
        finished("FX", OTHER_FACTORY, "kg", "4000", FinishedGoodsBatch.Status.AVAILABLE);
        finished("FY", OTHER_FACTORY, "kg", "777", FinishedGoodsBatch.Status.AVAILABLE);
        jdbcTemplate.update("UPDATE finished_goods_batches SET deleted_at = ? WHERE id = 'F11'",
                Timestamp.valueOf(LocalDateTime.of(2026, 11, 20, 8, 0)));

        // ---- ledger rows ----
        entry(FACTORY, "F10", "PRODUCTION_RECEIPT", "kg", "40", LocalDateTime.of(2026, 10, 1, 0, 0)); // recording start
        entry(FACTORY, "F4", "PRODUCTION_RECEIPT", "kg", "70", LocalDateTime.of(2026, 10, 31, 23, 59));
        entry(FACTORY, "F4", "PRODUCTION_RECEIPT_APPEND", "kg", "5", LocalDateTime.of(2026, 11, 2, 8, 0));
        entry(FACTORY, "F1", "PRODUCTION_RECEIPT", "kg", "80", LocalDateTime.of(2026, 11, 3, 10, 0));
        entry(FACTORY, "F2", "PRODUCTION_RECEIPT", "kg", "50", LocalDateTime.of(2026, 11, 4, 9, 0));
        entry(FACTORY, "F11", "PRODUCTION_RECEIPT", "kg", "33", LocalDateTime.of(2026, 11, 6, 9, 0));
        entry(FACTORY, "F12", "PRODUCTION_RECEIPT", "KG", "10", LocalDateTime.of(2026, 11, 7, 9, 0));
        entry(FACTORY, "F13", "PRODUCTION_RECEIPT", "公斤", "20", LocalDateTime.of(2026, 11, 8, 9, 0));
        entry(FACTORY, "F14", "PRODUCTION_RECEIPT", "坨", "3", LocalDateTime.of(2026, 11, 9, 9, 0));
        entry(FACTORY, "F6", "TRANSFER_IN", "kg", "15", LocalDateTime.of(2026, 11, 15, 12, 0));
        entry(FACTORY, "F7", "PRODUCTION_RECEIPT", "kg", "90", LocalDateTime.of(2026, 11, 16, 12, 0));
        entry(FACTORY, "F8", "SALES_RETURN_IN", "kg", "9", LocalDateTime.of(2026, 11, 17, 12, 0));
        entry(FACTORY, "F9", "QUARANTINE_IN", "kg", "8", LocalDateTime.of(2026, 11, 18, 12, 0));
        entry(FACTORY, "F3", "PRODUCTION_RECEIPT", "箱", "12", LocalDateTime.of(2026, 11, 30, 23, 30));
        entry(FACTORY, "F5", "PRODUCTION_RECEIPT", "kg", "66", LocalDateTime.of(2026, 12, 1, 0, 0));
        long superseded = entry(FACTORY, "F1", "PRODUCTION_RECEIPT", "kg", "1000", LocalDateTime.of(2026, 11, 3, 9, 0));
        jdbcTemplate.update("UPDATE finished_goods_inbound_ledger SET deleted_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.of(2026, 11, 3, 10, 0)), superseded);
        entry(OTHER_FACTORY, "FX", "PRODUCTION_RECEIPT", "kg", "4000", LocalDateTime.of(2026, 11, 5, 12, 0));
        // cross-factory rows in both directions: never counted on either side
        entry(OTHER_FACTORY, "F1", "PRODUCTION_RECEIPT", "kg", "555", LocalDateTime.of(2026, 10, 2, 12, 0));
        entry(FACTORY, "FY", "PRODUCTION_RECEIPT", "kg", "777", LocalDateTime.of(2026, 11, 5, 12, 0));
    }

    @Test
    void rawInboundSumsOnlyThisMonthOfThisFactoryPerUnit() {
        Map<String, Object> raw = section(service().summarize(FACTORY, FROM, TO, InventoryInboundSummaryService.Scope.RAW),
                "rawMaterial");

        // kg: R1 100 + R2 20.5 + R8 inbound 25 (receipt 30 minus the later +5); 箱: R3 10. Never added together.
        assertThat(raw.get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "145.5", "batchCount", 3L),
                Map.of("unit", "箱", "quantity", "10", "batchCount", 1L)));
        assertThat(raw.get("batchCount")).isEqualTo(4L);
        assertThat(raw.get("transferInByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "5", "batchCount", 1L)));
        assertThat(raw.get("internalMovementBatchCount")).isEqualTo(2L); // R6 requisition copy + R10 WIP
        assertThat(raw.get("quantityAdjustedAfterInboundBatchCount")).isEqualTo(1L);
        assertThat((String) raw.get("sentence"))
                .contains("145.5 kg；10 箱", "共 4 批", "调拨转入 5 kg")
                .doesNotContain("999", "777", "5000", "40 kg", "155.5");
    }

    @Test
    void finishedProductionInboundReadsTheLedgerPerNormalizedUnit() {
        Map<String, Object> result = service().summarize(FACTORY, FROM, TO, InventoryInboundSummaryService.Scope.FINISHED);
        Map<String, Object> finished = section(result, "finishedGoods");

        // kg: F1 80 + F2 50 + F4 append 5 + F12 KG 10 + F13 公斤 20 = 165 (5 entries, 5 batches);
        // 坨 is not a known unit: its own row, never added to kg; 箱: F3 12 (23:30 on the last day still counts).
        assertThat(finished.get("available")).isEqualTo(true);
        assertThat(finished.get("recordingStartedAt")).isEqualTo("2026-10-01");
        assertThat(finished.get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "165", "entryCount", 5L, "batchCount", 5L),
                Map.of("unit", "坨", "quantity", "3", "entryCount", 1L, "recognized", false, "batchCount", 1L),
                Map.of("unit", "箱", "quantity", "12", "entryCount", 1L, "batchCount", 1L)));
        assertThat(finished.get("batchCount")).isEqualTo(7L);
        assertThat(finished.get("entryCount")).isEqualTo(7L);
        assertThat(finished.get("nonProductionBySource")).isEqualTo(List.of(
                side("SALES_RETURN_IN", "销售退货回库", "9"),
                side("TRANSFER_IN", "调拨转入", "15"),
                side("QUARANTINE_IN", "移入隔离仓", "8")));
        assertThat(result).doesNotContainKey("rawMaterial");
        assertThat((String) result.get("message"))
                .contains("165 kg；3 坨（未识别单位，单列）；12 箱", "共 7 批（7 笔入库）",
                        "另有调拨转入 15 kg（1 笔）", "另有移入隔离仓 8 kg（1 笔）")
                .doesNotContain("4000", "555", "777", "1000", "66", "90", "33", "188", "批次号");
    }

    @Test
    void transferAndQuarantineMovesNeverChangeProductionTotalsEvenAcrossMonths() {
        Map<String, Object> octoberBefore = section(service().summarize(FACTORY, LocalDate.of(2026, 10, 1),
                LocalDate.of(2026, 10, 31), InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
        Map<String, Object> novemberBefore = section(service().summarize(FACTORY, FROM, TO,
                InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
        // October production: F10 40 + F4 70 (its November append stays in November).
        assertThat(octoberBefore.get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "110", "entryCount", 2L, "batchCount", 2L)));

        // F10 (produced in October) is moved again in November: one more transfer and one more quarantine move.
        finished("F15", FACTORY, "kg", "6", FinishedGoodsBatch.Status.AVAILABLE);
        finished("F16", FACTORY, "kg", "4", FinishedGoodsBatch.Status.DEFECTIVE);
        entry(FACTORY, "F15", "TRANSFER_IN", "kg", "6", LocalDateTime.of(2026, 11, 20, 9, 0));
        entry(FACTORY, "F16", "QUARANTINE_IN", "kg", "4", LocalDateTime.of(2026, 11, 21, 9, 0));

        Map<String, Object> octoberAfter = section(service().summarize(FACTORY, LocalDate.of(2026, 10, 1),
                LocalDate.of(2026, 10, 31), InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
        Map<String, Object> novemberAfter = section(service().summarize(FACTORY, FROM, TO,
                InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
        assertThat(octoberAfter.get("totalsByUnit")).isEqualTo(octoberBefore.get("totalsByUnit"));
        assertThat(novemberAfter.get("totalsByUnit")).isEqualTo(novemberBefore.get("totalsByUnit"));
        assertThat(novemberAfter.get("batchCount")).isEqualTo(novemberBefore.get("batchCount"));
        // the moves are visible, but only as their own sources
        assertThat(novemberAfter.get("nonProductionBySource")).isEqualTo(List.of(
                side("SALES_RETURN_IN", "销售退货回库", "9"),
                side("TRANSFER_IN", "调拨转入", "21", 2L),
                side("QUARANTINE_IN", "移入隔离仓", "12", 2L)));
    }

    @Test
    void anAppendReceiptCountsInTheMonthItHappened() {
        Map<String, Object> october = section(service().summarize(FACTORY, LocalDate.of(2026, 10, 31),
                LocalDate.of(2026, 10, 31), InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
        Map<String, Object> novemberSecond = section(service().summarize(FACTORY, LocalDate.of(2026, 11, 2),
                LocalDate.of(2026, 11, 2), InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
        assertThat(october.get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "70", "entryCount", 1L, "batchCount", 1L)));
        assertThat(novemberSecond.get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "5", "entryCount", 1L, "batchCount", 1L)));
    }

    @Test
    void otherFactoriesStayOutInBothDirections() {
        Map<String, Object> other = service().summarize(OTHER_FACTORY, FROM, TO, InventoryInboundSummaryService.Scope.ALL);
        assertThat(section(other, "rawMaterial").get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "5000", "batchCount", 1L)));
        // FX 4000 only: the OTHER-ledger row on this factory's F1 (555) and this factory's row on FY (777) never count
        assertThat(section(other, "finishedGoods").get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "4000", "entryCount", 1L, "batchCount", 1L)));
        Map<String, Object> octoberOther = section(service().summarize(OTHER_FACTORY, LocalDate.of(2026, 10, 3),
                LocalDate.of(2026, 10, 31), InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
        assertThat(octoberOther.get("totalsByUnit")).isEqualTo(List.of());
    }

    @Test
    void aPeriodBeforeTheLedgerStartIsUnavailableNeverZeroAndRawStaysAnswered() {
        Map<String, Object> september = service().summarize(FACTORY, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30),
                InventoryInboundSummaryService.Scope.ALL);
        Map<String, Object> finished = section(september, "finishedGoods");
        assertThat(finished.get("available")).isEqualTo(false);
        assertThat(finished.get("recordingStartedAt")).isEqualTo("2026-10-01");
        assertThat(finished).doesNotContainKeys("totalsByUnit", "batchCount", "entryCount");
        assertThat(section(september, "rawMaterial").get("totalsByUnit")).isEqualTo(List.of());
        assertThat((String) september.get("message"))
                .contains("2026-09-01 至 2026-09-30 没有原料入库记录",
                        "成品入库：该期间的成品入库流水不可用（自 2026-10-01 起记录）。")
                .doesNotContain(" 0 kg", "共 0 批", "没有成品生产入库记录");

        // a period that starts before the ledger start but ends after it is also unavailable (no partial number)
        Map<String, Object> straddling = section(service().summarize(FACTORY, LocalDate.of(2026, 9, 15), TO,
                InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
        assertThat(straddling.get("available")).isEqualTo(false);

        // a factory with no ledger row at all
        Map<String, Object> empty = section(service().summarize("IT-B291-NO-LEDGER", FROM, TO,
                InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
        assertThat(empty.get("available")).isEqualTo(false);
        assertThat((String) empty.get("sentence")).isEqualTo("成品入库：该期间的成品入库流水不可用（本厂还没有成品入库流水记录）。");
    }

    @Test
    void theMigrationTimeIsTheRecordingStartWhenFlywayHistoryExists() {
        jdbcTemplate.execute("CREATE TABLE flyway_schema_history (installed_rank INT PRIMARY KEY, version VARCHAR(50), "
                + "success BOOLEAN NOT NULL, installed_on TIMESTAMP NOT NULL DEFAULT now())");
        jdbcTemplate.update("INSERT INTO flyway_schema_history VALUES (1, '20261202.73', true, ?)",
                Timestamp.valueOf(LocalDateTime.of(2026, 1, 1, 0, 0)));
        jdbcTemplate.update("INSERT INTO flyway_schema_history VALUES (2, '20261202.74', true, ?)",
                Timestamp.valueOf(LocalDateTime.of(2026, 11, 10, 8, 30)));
        try {
            Map<String, Object> november = section(service().summarize(FACTORY, FROM, TO,
                    InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
            assertThat(november.get("available")).isEqualTo(false);
            assertThat((String) november.get("sentence")).contains("不可用（自 2026-11-10 08:30 起记录）");

            Map<String, Object> afterStart = section(service().summarize(FACTORY, LocalDate.of(2026, 11, 11), TO,
                    InventoryInboundSummaryService.Scope.FINISHED), "finishedGoods");
            assertThat(afterStart.get("available")).isEqualTo(true);
            assertThat(afterStart.get("totalsByUnit")).isEqualTo(List.of(
                    Map.of("unit", "箱", "quantity", "12", "entryCount", 1L, "batchCount", 1L)));
        } finally {
            jdbcTemplate.execute("DROP TABLE IF EXISTS flyway_schema_history");
        }
    }

    private InventoryInboundSummaryService service() {
        return new InventoryInboundSummaryService(materialBatches, ledger, new UnitContractServiceImpl(
                unitRepository, conversionRepository, packagingRepository, packagingSpecRepository));
    }

    private static Map<String, Object> side(String sourceType, String label, String kg) {
        return side(sourceType, label, kg, 1L);
    }

    private static Map<String, Object> side(String sourceType, String label, String kg, long entries) {
        return Map.of("sourceType", sourceType, "label", label,
                "totalsByUnit", List.of(Map.of("unit", "kg", "quantity", kg, "entryCount", entries)));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> result, String key) {
        assertThat(result).as(result.toString()).containsKey(key);
        return (Map<String, Object>) result.get(key);
    }

    private void raw(String id, String factoryId, String sourceDocType, String unit, String quantity, LocalDate inbound) {
        MaterialBatch b = new MaterialBatch();
        b.setId(id);
        b.setFactoryId(factoryId);
        b.setBatchNumber("BN-B291-" + id);
        b.setMaterialTypeId("MT-B291");
        b.setWarehouseId("WH-B291");
        b.setReceiptDate(inbound);
        b.setReceiptQuantity(new BigDecimal(quantity));
        b.setQuantityUnit(unit);
        b.setUsedQuantity(BigDecimal.ZERO);
        b.setReservedQuantity(BigDecimal.ZERO);
        b.setStatus(MaterialBatchStatus.AVAILABLE);
        b.setSourceDocType(sourceDocType);
        b.setCreatedBy(7L);
        materialBatches.saveAndFlush(b);
    }

    private void rawAdjustment(String id, String batchId, String type, String before, String after) {
        jdbcTemplate.update("""
                INSERT INTO material_batch_adjustments (id, material_batch_id, adjustment_type, quantity_before,
                    adjustment_quantity, quantity_after, reason, adjustment_time, adjusted_by, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 'B291 fixture', ?, 7, ?, ?)""",
                id, batchId, type, new BigDecimal(before), new BigDecimal(after).subtract(new BigDecimal(before)).abs(),
                new BigDecimal(after), Timestamp.valueOf(LocalDateTime.of(2026, 11, 20, 9, 0)),
                Timestamp.valueOf(LocalDateTime.of(2026, 11, 20, 9, 0)), Timestamp.valueOf(LocalDateTime.of(2026, 11, 20, 9, 0)));
    }

    private void finished(String id, String factoryId, String unit, String quantity, String status) {
        FinishedGoodsBatch row = new FinishedGoodsBatch();
        row.setId(id);
        row.setFactoryId(factoryId);
        row.setBatchNumber("FG-B291-" + id);
        row.setProductTypeId("PT-B291");
        row.setProducedQuantity(new BigDecimal(quantity));
        row.setShippedQuantity(BigDecimal.ZERO);
        row.setReservedQuantity(BigDecimal.ZERO);
        row.setUnit(unit);
        row.setWarehouseId("WH-B291");
        row.setStatus(status);
        finishedBatches.saveAndFlush(row);
    }

    private long entry(String factoryId, String batchId, String sourceType, String unit, String quantity,
                       LocalDateTime occurredAt) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO finished_goods_inbound_ledger (factory_id, finished_goods_batch_id, batch_number,
                    product_type_id, quantity, unit, source_type, source_ref_type, source_ref_id, occurred_at,
                    created_by, created_at)
                VALUES (?, ?, ?, 'PT-B291', ?, ?, ?, 'FIXTURE', 'B291', ?, 7, ?) RETURNING id""",
                Long.class, factoryId, batchId, "FG-B291-" + batchId, new BigDecimal(quantity), unit, sourceType,
                Timestamp.valueOf(occurredAt), Timestamp.valueOf(occurredAt));
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required for the PostgreSQL repository proof");
        }
        return value;
    }
}
