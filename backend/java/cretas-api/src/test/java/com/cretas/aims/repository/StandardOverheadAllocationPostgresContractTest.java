package com.cretas.aims.repository;

import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.OverheadCostConfig;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.rd.QuotationTask;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.bom.OverheadCostConfigRepository;
import com.cretas.aims.repository.rd.QuotationTaskRepository;
import com.cretas.aims.service.bom.BomRecipeService;
import com.cretas.aims.service.bom.StandardCostService.OverheadStatus;
import com.cretas.aims.service.bom.StandardCostService.StandardUnitCost;
import com.cretas.aims.service.bom.impl.StandardCostServiceImpl;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * B520 标准制费分摊在真实 PostgreSQL 上的证明: 分母查询 (JPQL) 与分子查询 (派生方法) 的
 * 工厂 / 月份 / 单位 / 软删除 / 启用过滤, 以及用真实仓储接到 {@link StandardCostServiceImpl} 上算出 5.00。
 */
@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class StandardOverheadAllocationPostgresContractTest {

    private static final String FACTORY = "IT-B520-OVERHEAD";
    private static final String OTHER_FACTORY = "IT-B520-OTHER";
    private static final String PT = "IT-B520-PT";
    private static final String SCHEMA = "b520_overhead_" + UUID.randomUUID().toString().replace("-", "");
    private static final YearMonth NOV = YearMonth.of(2026, 11);
    private static final LocalDateTime NOV_FROM = LocalDateTime.of(2026, 11, 1, 0, 0);
    private static final LocalDateTime NOV_UNTIL = LocalDateTime.of(2026, 12, 1, 0, 0);

    @Autowired private ProductionBatchRepository batchRepository;
    @Autowired private OverheadCostConfigRepository configRepository;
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
    }

    @BeforeEach
    void createFixture() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS bom_overhead_cost_configs, production_batches CASCADE");
        jdbcTemplate.execute("""
                CREATE TABLE production_batches (
                  id BIGSERIAL PRIMARY KEY, factory_id VARCHAR(50) NOT NULL,
                  batch_number VARCHAR(50) NOT NULL UNIQUE, production_plan_id VARCHAR(191),
                  product_type_id VARCHAR(100) NOT NULL, workflow_selection_mode VARCHAR(16),
                  selected_workflow_id BIGINT, selected_workflow_version INTEGER,
                  selected_workflow_revision_id BIGINT, selected_workflow_revision_hash VARCHAR(64),
                  selected_bom_family_id VARCHAR(64), selected_bom_recipe_ids_by_product JSONB,
                  selected_bom_versions_by_product JSONB, workflow_output_units_by_product JSONB,
                  target_finished_good_ids JSONB, product_name VARCHAR(100), planned_quantity NUMERIC(12,2),
                  quantity NUMERIC(10,2) NOT NULL, unit VARCHAR(20) NOT NULL,
                  actual_quantity NUMERIC(12,2), good_quantity NUMERIC(12,2), defect_quantity NUMERIC(12,2),
                  status VARCHAR(20) NOT NULL, quality_status VARCHAR(30), start_time TIMESTAMP,
                  end_time TIMESTAMP, equipment_id BIGINT, equipment_name VARCHAR(100), supervisor_id BIGINT,
                  supervisor_name VARCHAR(50), worker_count INTEGER, work_duration_minutes INTEGER,
                  material_cost NUMERIC(12,2), labor_cost NUMERIC(12,2), equipment_cost NUMERIC(12,2),
                  other_cost NUMERIC(12,2), total_cost NUMERIC(12,2), unit_cost NUMERIC(12,4),
                  cost_incomplete BOOLEAN NOT NULL DEFAULT FALSE,
                  yield_rate NUMERIC(12,2), efficiency NUMERIC(5,2), notes TEXT, created_by BIGINT,
                  photo_required BOOLEAN DEFAULT FALSE, sop_config_id VARCHAR(50), photo_completed_stages TEXT,
                  custom_fields JSONB DEFAULT '{}'::jsonb, planned_unit VARCHAR(20), batch_type VARCHAR(20) NOT NULL DEFAULT 'REGULAR',
                  is_trial BOOLEAN DEFAULT FALSE, trial_sample_id VARCHAR(191), ai_invocation_metadata JSONB,
                  created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, deleted_at TIMESTAMP
                )
                """);
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/flyway/V20261128_75__settlement_batch_history.sql"))
                .execute(java.util.Objects.requireNonNull(jdbcTemplate.getDataSource()));
        jdbcTemplate.execute("""
                CREATE TABLE bom_overhead_cost_configs (
                  id BIGSERIAL PRIMARY KEY, factory_id VARCHAR(64) NOT NULL, name VARCHAR(100) NOT NULL,
                  category VARCHAR(50), unit_price NUMERIC(15,4) NOT NULL, price_unit VARCHAR(20),
                  allocation_method VARCHAR(20), allocation_rate NUMERIC(15,6), is_active BOOLEAN,
                  sort_order INTEGER, remark VARCHAR(500),
                  created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, deleted_at TIMESTAMP
                )
                """);

        // ── 分母: 本厂十一月完工成品 600 + 400 盒 = 1000 盒, 另有 70 kg ──
        batch("B520-NOV-A", FACTORY, "盒", "600", LocalDateTime.of(2026, 11, 1, 0, 0));
        batch("B520-NOV-B", FACTORY, "盒", "400", LocalDateTime.of(2026, 11, 30, 23, 59, 59));
        batch("B520-NOV-KG", FACTORY, "kg", "70", LocalDateTime.of(2026, 11, 15, 10, 0));
        // ── 以下都不该进分母 ──
        batch("B520-OTHER-FACTORY", OTHER_FACTORY, "盒", "5000", LocalDateTime.of(2026, 11, 15, 10, 0));
        batch("B520-OCT", FACTORY, "盒", "10000", LocalDateTime.of(2026, 10, 31, 23, 59, 59));
        batch("B520-DEC", FACTORY, "盒", "20000", LocalDateTime.of(2026, 12, 1, 0, 0));
        ProductionBatch wip = batch("B520-WIP", FACTORY, "盒", "30000", LocalDateTime.of(2026, 11, 10, 9, 0));
        wip.setBatchType("CLERK_WIP");
        batchRepository.saveAndFlush(wip);
        ProductionBatch trial = batch("B520-TRIAL", FACTORY, "盒", "40000", LocalDateTime.of(2026, 11, 10, 9, 0));
        trial.setIsTrial(true);
        batchRepository.saveAndFlush(trial);
        ProductionBatch running = batch("B520-RUNNING", FACTORY, "盒", "50000", LocalDateTime.of(2026, 11, 10, 9, 0));
        running.setStatus(ProductionBatchStatus.IN_PROGRESS);
        batchRepository.saveAndFlush(running);
        ProductionBatch deleted = batch("B520-DELETED", FACTORY, "盒", "60000", LocalDateTime.of(2026, 11, 10, 9, 0));
        jdbcTemplate.update("UPDATE production_batches SET deleted_at = now() WHERE id = ?", deleted.getId());
        batch("B520-NO-ACTUAL", FACTORY, "盒", null, LocalDateTime.of(2026, 11, 10, 9, 0));

        // ── 分子: 本厂启用的两条 FIXED 3000 + 2000; 停用 / 已删 / 别厂的不该被读到 ──
        config("折旧", FACTORY, "3000", true);
        config("房租", FACTORY, "2000", true);
        config("停用项", FACTORY, "700", false);
        OverheadCostConfig removed = config("已删项", FACTORY, "800", true);
        jdbcTemplate.update("UPDATE bom_overhead_cost_configs SET deleted_at = now() WHERE id = ?", removed.getId());
        config("别厂折旧", OTHER_FACTORY, "900", true);
    }

    @Test
    void denominatorCountsOnlyThisFactorysFinishedGoodsCompletedInTheMonthGroupedByUnit() {
        Map<String, BigDecimal> byUnit = new HashMap<>();
        for (Object[] row : batchRepository.sumCompletedFinishedGoodsOutputByUnit(FACTORY, NOV_FROM, NOV_UNTIL)) {
            byUnit.put((String) row[0], (BigDecimal) row[1]);
        }

        assertThat(byUnit).containsOnlyKeys("盒", "kg");
        assertThat(byUnit.get("盒")).isEqualByComparingTo("1000");
        assertThat(byUnit.get("kg")).isEqualByComparingTo("70");
    }

    @Test
    void otherFactoryAndOtherMonthsAreSeparateDenominators() {
        List<Object[]> other = batchRepository.sumCompletedFinishedGoodsOutputByUnit(OTHER_FACTORY, NOV_FROM, NOV_UNTIL);
        assertThat(other).hasSize(1);
        assertThat((BigDecimal) other.get(0)[1]).isEqualByComparingTo("5000");

        List<Object[]> december = batchRepository.sumCompletedFinishedGoodsOutputByUnit(
                FACTORY, NOV_UNTIL, LocalDateTime.of(2027, 1, 1, 0, 0));
        assertThat(december).hasSize(1);
        assertThat((BigDecimal) december.get(0)[1]).isEqualByComparingTo("20000");

        assertThat(batchRepository.sumCompletedFinishedGoodsOutputByUnit(
                "IT-B520-NOBODY", NOV_FROM, NOV_UNTIL)).isEmpty();
    }

    @Test
    void numeratorReadsOnlyThisFactorysActiveUndeletedConfigs() {
        List<OverheadCostConfig> active =
                configRepository.findByFactoryIdAndIsActiveTrueAndDeletedAtIsNullOrderBySortOrderAsc(FACTORY);

        assertThat(active).extracting(OverheadCostConfig::getName).containsExactlyInAnyOrder("折旧", "房租");
        assertThat(active).extracting(OverheadCostConfig::getFactoryId).containsOnly(FACTORY);
    }

    @Test
    void realRepositoriesWiredIntoTheServiceAllocateFivePerUnit() {
        StandardUnitCost std = service("盒").resolveStandardUnitCost(FACTORY, PT, NOV);

        assertThat(std.getOverheadStatus()).isEqualTo(OverheadStatus.ALLOCATED);
        // (3000 + 2000) ÷ 1000 盒 = 5.00, 单列; 对比用标准仍是料 8 + 人工 2 = 10, 含制费合计 15
        assertThat(std.getOverheadUnitCost()).isEqualByComparingTo("5.00");
        assertThat(std.getTotalUnitCost()).isEqualByComparingTo("10.00");
        assertThat(std.getTotalUnitCostWithOverhead()).isEqualByComparingTo("15.00");
    }

    @Test
    void monthWithoutCompletionsInTheProductUnitStaysNullOnRealData() {
        // 2026-09 没有任何完工
        StandardUnitCost empty = service("盒").resolveStandardUnitCost(FACTORY, PT, YearMonth.of(2026, 9));
        assertThat(empty.getOverheadStatus()).isEqualTo(OverheadStatus.NO_COMPLETIONS);
        assertThat(empty.getOverheadUnitCost()).isNull();
        assertThat(empty.getTotalUnitCost()).isEqualByComparingTo("10.00");

        // 十一月有完工, 但没有以「袋」计的 → 同样无法分摊
        StandardUnitCost otherUnit = service("袋").resolveStandardUnitCost(FACTORY, PT, NOV);
        assertThat(otherUnit.getOverheadStatus()).isEqualTo(OverheadStatus.NO_COMPLETIONS);
        assertThat(otherUnit.getOverheadUnitCost()).isNull();
    }

    private StandardCostServiceImpl service(String productUnit) {
        BomRecipeService bomRecipeService = Mockito.mock(BomRecipeService.class);
        QuotationTaskRepository quotationTaskRepository = Mockito.mock(QuotationTaskRepository.class);
        ProductTypeRepository productTypeRepository = Mockito.mock(ProductTypeRepository.class);
        BomRecipe recipe = new BomRecipe();
        recipe.setFactoryId(FACTORY);
        recipe.setProductTypeId(PT);
        recipe.setTotalMaterialCost(new BigDecimal("8.00"));
        recipe.setOutputQuantityPerUnit(new BigDecimal("200"));
        recipe.setOutputUnit("g");
        when(bomRecipeService.getCurrentRecipe(FACTORY, PT)).thenReturn(Optional.of(recipe));
        QuotationTask task = new QuotationTask();
        task.setLaborPerKg(new BigDecimal("10.00"));
        when(quotationTaskRepository.findFirstByFactoryIdAndProductTypeIdOrderByCreatedAtDesc(FACTORY, PT))
                .thenReturn(Optional.of(task));
        ProductType productType = new ProductType();
        productType.setId(PT);
        productType.setFactoryId(FACTORY);
        productType.setUnit(productUnit);
        when(productTypeRepository.findByIdAndFactoryId(PT, FACTORY)).thenReturn(Optional.of(productType));
        return new StandardCostServiceImpl(bomRecipeService, quotationTaskRepository,
                configRepository, batchRepository, productTypeRepository);
    }

    private ProductionBatch batch(String number, String factory, String unit, String actualQuantity,
                                  LocalDateTime endTime) {
        ProductionBatch batch = new ProductionBatch();
        batch.setFactoryId(factory);
        batch.setBatchNumber(number);
        batch.setProductTypeId(PT);
        batch.setQuantity(BigDecimal.ONE);
        batch.setUnit(unit);
        batch.setActualQuantity(actualQuantity == null ? null : new BigDecimal(actualQuantity));
        batch.setStatus(ProductionBatchStatus.COMPLETED);
        batch.setBatchType("REGULAR");
        batch.setIsTrial(false);
        batch.setEndTime(endTime);
        batch.setCreatedAt(LocalDateTime.of(2026, 10, 1, 8, 0));
        batch.setUpdatedAt(LocalDateTime.of(2026, 10, 1, 8, 0));
        return batchRepository.saveAndFlush(batch);
    }

    private OverheadCostConfig config(String name, String factory, String amount, boolean active) {
        OverheadCostConfig config = new OverheadCostConfig();
        config.setFactoryId(factory);
        config.setName(name);
        config.setUnitPrice(new BigDecimal(amount));
        config.setPriceUnit("元/月");
        config.setAllocationMethod("FIXED");
        config.setAllocationRate(BigDecimal.ONE);
        config.setIsActive(active);
        config.setSortOrder(0);
        config.setCreatedAt(LocalDateTime.of(2026, 10, 1, 8, 0));
        config.setUpdatedAt(LocalDateTime.of(2026, 10, 1, 8, 0));
        return configRepository.saveAndFlush(config);
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " must be set when PostgreSQL verification is enabled");
        }
        return value;
    }
}
