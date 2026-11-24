package com.cretas.aims.integration;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.common.BusinessLink;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.foodsafety.RecallAction;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.inventory.impl.FinishedGoodsFeedServiceImpl;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false, properties = { "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
        "spring.sql.init.mode=never", "spring.datasource.hikari.maximum-pool-size=4" })
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({FinishedGoodsRecallGuard.class, FinishedGoodsFeedServiceImpl.class})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class FinishedGoodsRecallScopePostgresContractTest {
    private static final String FACTORY = "QA-RECALL-LOCKS";
    private static final String SCHEMA = "recall_locks_" + UUID.randomUUID().toString().replace("-", "");

    @Autowired private EntityManager entityManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private FinishedGoodsFeedServiceImpl feed;
    @Autowired private FinishedGoodsBatchRepository stock;
    @MockBean private ProductFamilyResolver productFamilies;
    @MockBean private IntermediateOwnershipGuard ownership;

    @DynamicPropertySource
    static void setup(DynamicPropertyRegistry registry) throws SQLException {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", FinishedGoodsRecallScopePostgresContractTest::url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", FinishedGoodsRecallScopePostgresContractTest::password);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.hikari.data-source-properties.stringtype", () -> "unspecified");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("logging.level.org.hibernate.tool.schema.internal.ExceptionHandlerLoggedImpl", () -> "ERROR");
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @AfterAll
    static void cleanup() throws SQLException {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @BeforeEach
    void prepareFixture() {
        assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(SCHEMA);
        jdbc.execute("DO $$ DECLARE r record; BEGIN FOR r IN SELECT conrelid::regclass AS t, conname "
                + "FROM pg_constraint WHERE contype = 'f' AND connamespace = '" + SCHEMA + "'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
    }

    @Test
    void restoresLocalSameNumberStockOutsideTheSavedLineageScope() {
        Fixture f = fixture("other-output", true);
        feed.restoreForFeed(FACTORY, f.number(), BigDecimal.ONE, 7L);
        var restored = stock.findById(f.stockId()).orElseThrow();
        assertThat(restored.getStatus()).isEqualTo("AVAILABLE");
        assertThat(restored.getProducedQuantity()).isEqualByComparingTo("1");
    }

    @Test
    void restoresWhileTheSameNumberProductionAndRecallEventRowsAreWriteLocked() {
        Fixture f = fixture("legacy-locked", false);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(locks -> {
            jdbc.queryForObject("SELECT id FROM production_batches WHERE id = ? FOR UPDATE", Long.class, f.productionId());
            jdbc.queryForObject("SELECT id FROM recall_events WHERE id = ? FOR UPDATE", Long.class, f.eventId());
            TransactionTemplate restore = new TransactionTemplate(transactionManager);
            restore.setPropagationBehavior(Propagation.REQUIRES_NEW.value());
            restore.executeWithoutResult(state -> {
                jdbc.execute("SET LOCAL lock_timeout = '3s'");
                feed.restoreForFeed(FACTORY, f.number(), BigDecimal.ONE, 7L);
            });
        });
        var restored = stock.findById(f.stockId()).orElseThrow();
        assertThat(restored.getStatus()).as("关联读取无需锁生产批或召回事件").isEqualTo("DEFECTIVE");
        assertThat(restored.getProducedQuantity()).isEqualByComparingTo("1");
    }

    private Fixture fixture(String number, boolean lineage) {
        return new TransactionTemplate(transactionManager).execute(state -> {
            var production = new ProductionBatch();
            production.setFactoryId(FACTORY);
            production.setBatchNumber(number);
            production.setProductTypeId("SKU-" + number);
            production.setQuantity(BigDecimal.ONE);
            production.setUnit("kg");
            production.setStatus(ProductionBatchStatus.COMPLETED);
            entityManager.persist(production);

            var batch = new FinishedGoodsBatch();
            batch.setFactoryId(FACTORY);
            batch.setBatchNumber(number);
            batch.setProductTypeId(production.getProductTypeId());
            batch.setWarehouseId("QA-WH-1");
            batch.setProducedQuantity(BigDecimal.ZERO);
            batch.setUnit("kg");
            batch.setStatus(FinishedGoodsBatch.Status.DEPLETED);
            entityManager.persist(batch);

            var event = RecallEvent.builder().factoryId(FACTORY).eventCode("RECALL-" + number)
                    .triggerReason("成品召回").affectedProductCategory("测试成品")
                    .triggerTime(LocalDateTime.now()).triggeredByUserId(7L).status("FROZEN").build();
            entityManager.persist(event);
            addLink(event, "PRODUCTION_BATCH", production.getId().toString());
            if (lineage) {
                addLink(event, "FINISHED_GOODS_BATCH", "different-stock");
                entityManager.persist(RecallAction.builder().recallEventId(event.getId())
                        .actionType("FREEZE_INVENTORY").targetEntityType("PRODUCTION_BATCH").targetEntityId(production.getId())
                        .executionNotes("{\"scope\":{\"legacy\":false,\"batches\":[{\"id\":\"different-stock\"}]}}").build());
            }
            return new Fixture(number, batch.getId(), production.getId(), event.getId());
        });
    }

    private void addLink(RecallEvent event, String targetType, String targetId) {
        var link = new BusinessLink();
        link.setFactoryId(FACTORY);
        link.setOwnerType("RECALL_EVENT");
        link.setOwnerId(event.getId().toString());
        link.setLinkType("produce");
        link.setTargetType(targetType);
        link.setTargetId(targetId);
        entityManager.persist(link);
    }

    private static String url() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String password() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
    }

    private static void schemaSql(String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(url(), System.getenv("CRETAS_WORKFLOW_PG_USER"), password());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private record Fixture(String number, String stockId, Long productionId, Long eventId) { }
}
