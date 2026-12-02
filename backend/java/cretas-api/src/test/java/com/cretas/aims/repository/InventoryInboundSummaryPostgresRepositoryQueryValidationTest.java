package com.cretas.aims.repository;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.inventory.InventoryInboundSummaryService;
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
 * B291 PostgreSQL proof for the period inbound-flow totals ({@link MaterialBatchRepository#sumInboundFlowBySourceAndUnit},
 * {@link FinishedGoodsBatchRepository#sumInboundFlowByUnit}) and the per-unit aggregation in
 * {@link InventoryInboundSummaryService}.
 *
 * <p>Mixed sample: kg and 箱, last month / this month / next month, raw and finished, internal movements,
 * post-inbound quantity adjustments, a soft-deleted batch, a REVERSED finished batch and another factory.
 * Only this month's inbound flow of this factory is summed, and each unit is summed on its own.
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
                                              'finished_goods_adjustment_log'::regclass)
                             AND contype = 'f' LOOP
                    EXECUTE 'ALTER TABLE ' || r.tbl || ' DROP CONSTRAINT ' || quote_ident(r.conname);
                  END LOOP;
                END $$""");
        jdbcTemplate.update("DELETE FROM material_batch_adjustments");
        jdbcTemplate.update("DELETE FROM material_batches");
        jdbcTemplate.update("DELETE FROM finished_goods_adjustment_log");
        jdbcTemplate.update("DELETE FROM finished_goods_batches");

        // ---- raw material, this factory ----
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

        // ---- finished goods, this factory (inbound time = created_at, end exclusive at next month 00:00) ----
        finished("F1", FACTORY, "PLAN-1", null, "kg", "80", LocalDateTime.of(2026, 11, 3, 10, 0), FinishedGoodsBatch.Status.AVAILABLE);
        finished("F2", FACTORY, "PLAN-2", null, "kg", "30", LocalDateTime.of(2026, 11, 4, 9, 0), FinishedGoodsBatch.Status.AVAILABLE);
        finished("F3", FACTORY, "PLAN-3", null, "箱", "12", LocalDateTime.of(2026, 11, 30, 23, 30), FinishedGoodsBatch.Status.AVAILABLE);
        finished("F4", FACTORY, "PLAN-4", null, "kg", "70", LocalDateTime.of(2026, 10, 31, 23, 59), FinishedGoodsBatch.Status.AVAILABLE);
        finished("F5", FACTORY, "PLAN-5", null, "kg", "66", LocalDateTime.of(2026, 12, 1, 0, 0), FinishedGoodsBatch.Status.AVAILABLE);
        finished("F6", FACTORY, null, null, "kg", "15", LocalDateTime.of(2026, 11, 15, 12, 0), FinishedGoodsBatch.Status.AVAILABLE);
        finished("F7", FACTORY, "PLAN-7", null, "kg", "90", LocalDateTime.of(2026, 11, 16, 12, 0), FinishedGoodsBatch.Status.REVERSED);
        finished("F8", FACTORY, "PLAN-8", 88L, "kg", "9", LocalDateTime.of(2026, 11, 17, 12, 0), FinishedGoodsBatch.Status.AVAILABLE);
        finished("FX", OTHER_FACTORY, "PLAN-X", null, "kg", "4000", LocalDateTime.of(2026, 11, 5, 12, 0), FinishedGoodsBatch.Status.AVAILABLE);
        finishedAdjustment(FACTORY, "F2", "50", "30");          // disposal after inbound: inbound was 50
        finishedAdjustment(OTHER_FACTORY, "F1", "0", "1000");   // another factory's log row never applies here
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
    void finishedInboundSumsProductionInboundOfThisMonthPerUnitWithoutBatchNumber() {
        Map<String, Object> result = service().summarize(FACTORY, FROM, TO, InventoryInboundSummaryService.Scope.FINISHED);
        Map<String, Object> finished = section(result, "finishedGoods");

        // kg: F1 80 + F2 inbound 50 (now 30 after disposal); 箱: F3 12 (23:30 on the last day still counts).
        assertThat(finished.get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "130", "batchCount", 2L),
                Map.of("unit", "箱", "quantity", "12", "batchCount", 1L)));
        assertThat(finished.get("nonProductionByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "24", "batchCount", 2L))); // F6 transfer 15 + F8 return 9
        assertThat(finished.get("quantityAdjustedAfterInboundBatchCount")).isEqualTo(1L);
        assertThat(result).doesNotContainKey("rawMaterial");
        assertThat((String) result.get("message")).contains("130 kg；12 箱", "共 3 批")
                .doesNotContain("4000", "70 kg", "66", "90", "批次号");
    }

    @Test
    void lastMonthIsItsOwnPeriodAndOtherFactoriesStayOut() {
        Map<String, Object> october = service().summarize(FACTORY, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31),
                InventoryInboundSummaryService.Scope.ALL);
        assertThat(section(october, "rawMaterial").get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "999", "batchCount", 1L)));
        assertThat(section(october, "finishedGoods").get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "70", "batchCount", 1L)));

        Map<String, Object> other = service().summarize(OTHER_FACTORY, FROM, TO, InventoryInboundSummaryService.Scope.ALL);
        assertThat(section(other, "rawMaterial").get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "5000", "batchCount", 1L)));
        assertThat(section(other, "finishedGoods").get("totalsByUnit")).isEqualTo(List.of(
                Map.of("unit", "kg", "quantity", "4000", "batchCount", 1L)));
    }

    @Test
    void anEmptyPeriodSaysThereIsNoInboundInsteadOfZeroes() {
        Map<String, Object> empty = service().summarize(FACTORY, LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30),
                InventoryInboundSummaryService.Scope.ALL);
        assertThat(section(empty, "rawMaterial").get("totalsByUnit")).isEqualTo(List.of());
        assertThat((String) empty.get("message"))
                .contains("2026-09-01 至 2026-09-30 没有原料入库记录", "2026-09-01 至 2026-09-30 没有成品生产入库记录")
                .doesNotContain(" 0 kg", "共 0 批");
    }

    private InventoryInboundSummaryService service() {
        return new InventoryInboundSummaryService(materialBatches, finishedBatches);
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

    private void finished(String id, String factoryId, String planId, Long returnItemId, String unit, String quantity,
                          LocalDateTime inboundAt, String status) {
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
        row.setProductionPlanId(planId);
        row.setReturnOrderItemId(returnItemId);
        row.setStatus(status);
        finishedBatches.saveAndFlush(row);
        jdbcTemplate.update("UPDATE finished_goods_batches SET created_at = ? WHERE id = ?", Timestamp.valueOf(inboundAt), id);
    }

    private void finishedAdjustment(String factoryId, String batchId, String before, String after) {
        jdbcTemplate.update("""
                INSERT INTO finished_goods_adjustment_log (factory_id, batch_id, adjustment_quantity, before_produced,
                    after_produced, created_at)
                VALUES (?, ?, ?, ?, ?, ?)""",
                factoryId, batchId, new BigDecimal(after).subtract(new BigDecimal(before)), new BigDecimal(before),
                new BigDecimal(after), Timestamp.valueOf(LocalDateTime.of(2026, 11, 21, 9, 0)));
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required for the PostgreSQL repository proof");
        }
        return value;
    }
}
