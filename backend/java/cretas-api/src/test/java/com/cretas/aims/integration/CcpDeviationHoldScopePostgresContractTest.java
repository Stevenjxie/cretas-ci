package com.cretas.aims.integration;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.canvas.FactoryThresholdValueWriter;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.foodsafety.ccp.CcpDeviationScope;
import com.cretas.aims.service.quality.release.QcDeviationHold;
import com.cretas.aims.service.quality.release.QcReleaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * QC-HOLD-SCOPE-CONFIG-1201 F1: 「CCP 偏离分不出工序时扣到哪儿」工厂开关在真 Spring 容器 + 真 PostgreSQL 上。
 *
 * <p>夹具: 一个没有工艺单行的计划, 两个生产批次 (1 出事 / 2 别的批) 各出一个成品批 (血缘边 生产批 → 成品),
 * 另有一个同计划、没有血缘的成品批 (来历不明)。偏离记在生产批 1 上, 不写第几道。
 *
 * <ul>
 *   <li>不配置 (只有迁移的全局默认行) = 原行为: 偏离当场扣留同计划 3 个成品; 挡发货 3 个都挡;</li>
 *   <li>本厂经配置页写入口改成 AFFECTED_BATCH_ONLY: 只扣出事批的成品 + 来历不明的; 别的批次的成品照常可发;</li>
 *   <li>改回 WHOLE_PLAN: 又恢复全扣 (阴性对照: 开关真的在被读)。</li>
 * </ul>
 * 开关值经 {@link FactoryThresholdValueWriter#upsert} 写 (配置页与建厂 AI 共用的写入口), 判据读同一份。
 */
@SpringBootTest(classes = CcpDeviationHoldScopePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "management.endpoint.health.validate-group-membership=false"
})
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@DisplayName("QC-HOLD-SCOPE-CONFIG-1201: CCP 偏离分不出工序时的扣留范围 (工厂开关)")
class CcpDeviationHoldScopePostgresContractTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({QcReleaseService.class, QcDeviationHold.class,
            com.cretas.aims.service.inventory.FinishedGoodsReservationLock.class,
            com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class,
            com.cretas.aims.service.foodsafety.ccp.CcpOpenDeviationLookup.class,
            CcpDeviationScope.class, FactoryDisciplinePolicy.class,
            com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl.class,
            FactoryThresholdValueWriter.class})
    static class Runtime {
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String safe = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String bound = safe + "?stringtype=unspecified";
        registry.add("spring.datasource.url", () -> bound);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create-drop");
    }

    private static final String KEY = ThresholdKeys.QUALITY_CCP_DEVIATION_HOLD_SCOPE;

    @Autowired QcDeviationHold deviationHold;
    @Autowired QcReleaseService releaseService;
    @Autowired FactoryThresholdValueWriter thresholdWriter;
    @Autowired FactoryDisciplinePolicy policy;
    @Autowired CcpDeviationScope deviationScope;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired FactoryRepository factories;
    @Autowired UserRepository users;
    @Autowired ProductTypeRepository productTypes;
    @Autowired FactoryWarehouseRepository warehouses;
    @Autowired FinishedGoodsBatchRepository finishedGoods;

    private final String factory = "HOLDSC-" + UUID.randomUUID().toString().substring(0, 8);
    private final String plan = "PLAN-" + factory;
    private Long user;
    private String productTypeId;
    private String warehouseId;
    private long pbAffected;
    private long pbOther;
    private String fgAffected;
    private String fgOther;
    private String fgUnknown;

    @BeforeEach
    void seed() {
        jdbc.execute("DO $$ DECLARE r record; BEGIN FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND conrelid::regclass::text IN ('production_batches', 'batch_lineage_edges', "
                + "'haccp_monitoring_records', 'production_reports', 'semi_finished_inventory', "
                + "'semi_finished_inventory_transactions') LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
        // 与迁移 V20261202_31 同一行: 全局默认 WHOLE_PLAN (STRING)
        if (jdbc.queryForObject("SELECT count(*) FROM factory_thresholds WHERE factory_id = '*' AND threshold_key = ?",
                Long.class, KEY) == 0) {
            insertRow("factory_thresholds", Map.of("factory_id", "*", "threshold_key", KEY, "category", "QUALITY",
                    "value_type", "STRING", "threshold_value", "WHOLE_PLAN", "default_value", "WHOLE_PLAN",
                    "enabled", true));
        }
        Factory f = new Factory();
        f.setId(factory);
        f.setName("扣留范围 " + factory);
        factories.saveAndFlush(f);
        User u = new User();
        u.setFactoryId(factory);
        u.setUsername("holdsc-" + factory);
        u.setPasswordHash("$2a$10$dummyHashForTesting");
        u.setFullName("质检");
        u.setIsActive(true);
        user = users.saveAndFlush(u).getId();
        ProductType product = new ProductType();
        product.setFactoryId(factory);
        product.setCode("PT-" + factory);
        product.setName("卤牛肉");
        product.setUnit("box");
        product.setIsActive(true);
        product.setCreatedBy(user);
        productTypeId = productTypes.saveAndFlush(product).getId();
        FactoryWarehouse w = new FactoryWarehouse();
        w.setFactoryId(factory);
        w.setCode("WH-FG");
        w.setName("成品库");
        w.setType(FactoryWarehouse.WarehouseType.FINISHED);
        w.setIsActive(true);
        warehouseId = warehouses.saveAndFlush(w).getId();

        pbAffected = productionBatch();
        pbOther = productionBatch();
        fgAffected = fgBatch("FG-A");
        fgOther = fgBatch("FG-B");
        fgUnknown = fgBatch("FG-U");
        edge(String.valueOf(pbAffected), fgAffected);
        edge(String.valueOf(pbOther), fgOther);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM process_sheet_rows WHERE factory_id = ?", Long.class, factory))
                .as("夹具前提: 计划没有工艺单行").isZero();
    }

    // ------------------------------------------------------------------ 默认 = 原行为

    @Test
    @DisplayName("不配置 (只有全局默认行): 偏离扣留同计划 3 个成品, 挡发货 3 个都挡 —— 与原行为一致")
    void unconfiguredFactoryKeepsTheWholePlanBehaviour() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM factory_thresholds WHERE factory_id = ?", Long.class, factory))
                .as("本厂没有配置行").isZero();
        assertThat(policy.ccpDeviationHoldScope(factory)).isEqualTo(FactoryDisciplinePolicy.CcpDeviationHoldScope.WHOLE_PLAN);
        assertThat(deviationScope.of(factory, plan, null, pbAffected, lot(pbAffected)))
                .isSameAs(CcpDeviationScope.Scope.WHOLE_PLAN);

        openDeviation();
        for (String fg : new String[]{fgAffected, fgOther, fgUnknown}) {
            assertThatThrownBy(() -> releaseGate(fg)).as(fg).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getCode()).isEqualTo(409));
        }
        QcDeviationHold.HoldResult r = hold(lot(pbAffected), pbAffected, plan, null);
        assertThat(r.finishedGoodsBatches()).isEqualTo(3);
        assertThat(fgStatus(fgAffected)).isEqualTo("PENDING_INSPECTION");
        assertThat(fgStatus(fgOther)).isEqualTo("PENDING_INSPECTION");
        assertThat(fgStatus(fgUnknown)).isEqualTo("PENDING_INSPECTION");
    }

    // ------------------------------------------------------------------ 只扣出事这一批

    @Test
    @DisplayName("配成只扣出事这一批: 扣出事批的成品 + 来历不明的, 别的批次的成品不扣且可发; 改回整计划又全扣")
    void affectedBatchOnlyHoldsOnlyTheAffectedLineageAndUnknownOrigin() {
        thresholdWriter.upsert(factory, KEY, "AFFECTED_BATCH_ONLY");
        assertThat(jdbc.queryForObject("SELECT threshold_value FROM factory_thresholds WHERE factory_id = ? AND threshold_key = ?",
                String.class, factory, KEY)).isEqualTo("AFFECTED_BATCH_ONLY");
        assertThat(jdbc.queryForObject("SELECT threshold_value FROM factory_thresholds WHERE factory_id = '*' AND threshold_key = ?",
                String.class, KEY)).as("全局默认行不动").isEqualTo("WHOLE_PLAN");

        openDeviation();
        assertThatThrownBy(() -> releaseGate(fgAffected)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(409));
        assertThatThrownBy(() -> releaseGate(fgUnknown)).as("来历不明照挡").isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(409));
        assertThatCode(() -> releaseGate(fgOther)).as("能证明是别的批次的成品不挡").doesNotThrowAnyException();

        QcDeviationHold.HoldResult r = hold(lot(pbAffected), pbAffected, plan, null);
        assertThat(r.finishedGoodsBatches()).isEqualTo(2);
        assertThat(fgStatus(fgAffected)).isEqualTo("PENDING_INSPECTION");
        assertThat(fgStatus(fgUnknown)).isEqualTo("PENDING_INSPECTION");
        assertThat(fgStatus(fgOther)).isEqualTo("AVAILABLE");

        // 阴性对照: 改回整计划 (同一个写入口), 别的批次的成品又被挡
        thresholdWriter.upsert(factory, KEY, "WHOLE_PLAN");
        assertThatThrownBy(() -> releaseGate(fgOther)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getCode()).isEqualTo(409));
    }

    @Test
    @DisplayName("配成只扣出事这一批但认不出出事的是哪一批: 仍整计划扣 (多扣不漏扣)")
    void affectedBatchOnlyWithAnUnidentifiableBatchStillHoldsTheWholePlan() {
        thresholdWriter.upsert(factory, KEY, "AFFECTED_BATCH_ONLY");
        QcDeviationHold.HoldResult r = hold("NOT-IN-PLAN", null, plan, null);
        assertThat(r.finishedGoodsBatches()).isEqualTo(3);
        assertThat(fgStatus(fgOther)).isEqualTo("PENDING_INSPECTION");
    }

    @Test
    @DisplayName("F-1: 只扣出事这一批 + 偏离只有批号没有生产批次 id: 别的批次建行、出事批也入过账的半成品行要扣; 只被别的批次入账的不扣")
    void affectedBatchOnlyWithOnlyABatchNumberHoldsSemiRowsTheIncidentBatchPostedInto() {
        thresholdWriter.upsert(factory, KEY, "AFFECTED_BATCH_ONLY");
        long shared = semiRow("SEMI-SHARED-" + factory, pbOther);
        long otherOnly = semiRow("SEMI-OTHER-" + factory, pbOther);
        post(shared, pbOther);
        post(shared, pbAffected);
        post(otherOnly, pbOther);

        QcDeviationHold.HoldResult r = hold(lot(pbAffected), null, plan, null);

        assertThat(semiInspection(shared)).as("出事批入过账的行 (建行批次是别的批) 要扣").isEqualTo("PENDING");
        assertThat(semiInspection(otherOnly)).as("阴性对照: 只被别的批次入账的行不扣").isNull();
        assertThat(r.semiRows()).isEqualTo(1);
        assertThat(fgStatus(fgOther)).as("同一次扣留: 别的批次的成品仍不扣 (档位确实生效)").isEqualTo("AVAILABLE");
    }

    @Test
    @DisplayName("写错的开关值写不进去 (400), 本厂不留行")
    void anUnknownCodeIsRefusedAndNothingIsWritten() {
        assertThatThrownBy(() -> thresholdWriter.upsert(factory, KEY, "AFFECTED"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(400));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM factory_thresholds WHERE factory_id = ?", Long.class, factory))
                .isZero();
    }

    // ------------------------------------------------------------------ 夹具

    /** 生产上由 CcpMonitoringService 在其事务里调用 (成品锁行查询要求事务), 这里照样包一层事务。 */
    private QcDeviationHold.HoldResult hold(String batchNumber, Long productionBatchId, String planId,
                                            Integer processOrder) {
        return new TransactionTemplate(txManager).execute(s ->
                deviationHold.holdForDeviation(factory, batchNumber, productionBatchId, planId, processOrder));
    }

    private void releaseGate(String fgId) {
        new TransactionTemplate(txManager).executeWithoutResult(s -> {
            FinishedGoodsBatch b = finishedGoods.findById(fgId).orElseThrow();
            releaseService.assertFinishedGoodsHoldsClear(factory, b);
        });
    }

    private void openDeviation() {
        jdbc.update("INSERT INTO haccp_monitoring_records (factory_id, checkpoint_id, batch_number, monitoring_time,"
                + " measured_value, operator_user_id, is_deviation, production_plan_id, production_batch_id,"
                + " created_at, updated_at) VALUES (?, 1, ?, now(), 1, ?, true, ?, ?, now(), now())",
                factory, lot(pbAffected), user, plan, pbAffected);
    }

    private static String lot(long pb) {
        return "LOT-" + pb;
    }

    private long productionBatch() {
        long id = jdbc.queryForObject("SELECT COALESCE(max(id), 900000) + 1 FROM production_batches", Long.class);
        insertRow("production_batches", Map.of("id", id, "factory_id", factory, "batch_number", lot(id),
                "product_type_id", productTypeId, "product_name", "卤牛肉", "production_plan_id", plan,
                "status", "COMPLETED", "quantity", 10, "unit", "kg"));
        return id;
    }

    private String fgBatch(String number) {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setFactoryId(factory);
        batch.setBatchNumber(number + "-" + factory);
        batch.setProductTypeId(productTypeId);
        batch.setProducedQuantity(new BigDecimal("20"));
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setUnit("box");
        batch.setWarehouseId(warehouseId);
        batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        batch.setProductionDate(LocalDate.now().minusDays(1));
        batch.setExpireDate(LocalDate.now().plusDays(90));
        batch.setOwnership(InventoryOwnership.COMPANY_OWNED);
        batch.setProductionPlanId(plan);
        return finishedGoods.saveAndFlush(batch).getId();
    }

    private void edge(String pbId, String fgId) {
        insertRow("batch_lineage_edges", Map.of("id", UUID.randomUUID().toString(), "factory_id", factory,
                "edge_type", "TEST_LINEAGE", "source_type", "PRODUCTION_BATCH", "source_id", pbId,
                "target_type", "FINISHED_BATCH", "target_id", fgId));
    }

    private long semiRow(String no, long createdBy) {
        insertRow("semi_finished_inventory", Map.of("factory_id", factory, "batch_id", createdBy,
                "intermediate_batch_no", no, "product_type_id", productTypeId, "is_rework", false,
                "produced_quantity", 10, "consumed_quantity", 0, "available_quantity", 10, "unit", "kg",
                "status", "AVAILABLE"));
        // @Version 列可空: 不给就是 null, 扣留更新这一行时 Hibernate 递增版本会 NPE
        jdbc.update("UPDATE semi_finished_inventory SET version = 0 WHERE factory_id = ? AND intermediate_batch_no = ?",
                factory, no);
        return jdbc.queryForObject("SELECT id FROM semi_finished_inventory WHERE factory_id = ? AND intermediate_batch_no = ?",
                Long.class, factory, no);
    }

    /** 生产批次 pb 的一条报工入了 semiId 这一行 (IN 流水挂报工 id): 跨批次累加的 App 半成品行就是这样被别的批次入账的。 */
    private void post(long semiId, long pb) {
        String marker = "RPT-" + UUID.randomUUID();
        insertRow("production_reports", Map.of("factory_id", factory, "batch_id", pb, "report_type", "YIELD",
                "report_mode", "MODE_1", "notes", marker));
        Long reportId = jdbc.queryForObject("SELECT id FROM production_reports WHERE factory_id = ? AND notes = ?",
                Long.class, factory, marker);
        insertRow("semi_finished_inventory_transactions", Map.of("factory_id", factory, "semi_finished_id", semiId,
                "txn_type", "IN", "source_type", "PRODUCTION_REPORT", "quantity", 5, "report_id", reportId,
                "created_at", java.sql.Timestamp.valueOf(java.time.LocalDateTime.now())));
    }

    private String semiInspection(long id) {
        return jdbc.queryForObject("SELECT inspection_status FROM semi_finished_inventory WHERE id = ?", String.class, id);
    }

    private String fgStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM finished_goods_batches WHERE factory_id = ? AND id = ?",
                String.class, factory, id);
    }

    /** 其余 NOT NULL 且没有默认值的列按类型补中性值: 夹具只写与断言有关的列。 */
    private void insertRow(String table, Map<String, Object> values) {
        Map<String, Object> row = new java.util.LinkedHashMap<>(values);
        for (Map<String, Object> column : jdbc.queryForList("SELECT column_name, data_type FROM information_schema.columns "
                + "WHERE table_schema = current_schema() AND table_name = ? AND is_nullable = 'NO' "
                + "AND column_default IS NULL AND is_identity = 'NO'", table)) {
            row.computeIfAbsent((String) column.get("column_name"), name -> switch ((String) column.get("data_type")) {
                case "numeric", "bigint", "integer", "double precision", "real", "smallint" -> 0;
                case "uuid" -> UUID.randomUUID();
                case "boolean" -> false;
                case "date" -> java.sql.Date.valueOf(LocalDate.now());
                case "timestamp without time zone", "timestamp with time zone" ->
                        java.sql.Timestamp.valueOf(java.time.LocalDateTime.now());
                case "jsonb", "json" -> "{}";
                default -> "X";
            });
        }
        jdbc.update("INSERT INTO " + table + " (" + String.join(", ", row.keySet()) + ") VALUES ("
                + String.join(", ", java.util.Collections.nCopies(row.size(), "?")) + ")", row.values().toArray());
    }
}
