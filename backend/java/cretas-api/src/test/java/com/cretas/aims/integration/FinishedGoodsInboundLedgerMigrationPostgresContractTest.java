package com.cretas.aims.integration;

import com.cretas.aims.entity.inventory.FinishedGoodsInboundLedger;
import com.cretas.aims.entity.inventory.FinishedGoodsInboundLedger.SourceType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B291 scheme A: V20261202_74 on real PostgreSQL. The ledger table it creates is exactly what the
 * {@link FinishedGoodsInboundLedger} entity maps (Hibernate {@code validate}), the script is re-runnable, the CHECK
 * constraints accept every {@link SourceType} and refuse zero quantities and unknown sources, the (factory_id,
 * occurred_at) index exists, and the intent row is registered once.
 */
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FinishedGoodsInboundLedgerMigrationPostgresContractTest {

    private static final String MIGRATION = "db/flyway/V20261202_74__inventory_inbound_period_summary_intent.sql";

    @Test
    void migrationCreatesTheTableTheEntityMapsAndIsRerunnable() throws Exception {
        String schema = "b291_ledger_" + UUID.randomUUID().toString().replace("-", "");
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        String user = requiredEnv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                statement.execute("SET search_path TO " + schema);
                // the columns the intent INSERT names, with the unique key its ON CONFLICT relies on
                statement.execute("CREATE TABLE ai_intent_configs (id VARCHAR(191) PRIMARY KEY,"
                        + " intent_code VARCHAR(100) NOT NULL UNIQUE, intent_name VARCHAR(100), intent_category VARCHAR(50),"
                        + " tool_name VARCHAR(100), description TEXT, sensitivity_level VARCHAR(20), priority INT,"
                        + " is_active BOOLEAN, business_type VARCHAR(50), created_at TIMESTAMP, updated_at TIMESTAMP)");

                ScriptUtils.executeSqlScript(connection, new ClassPathResource(MIGRATION));
                ScriptUtils.executeSqlScript(connection, new ClassPathResource(MIGRATION)); // re-runnable

                assertThat(single(statement, "SELECT count(*) FROM ai_intent_configs"
                        + " WHERE intent_code = 'INVENTORY_INBOUND_PERIOD_SUMMARY'")).isEqualTo("1");
                assertThat(single(statement, "SELECT string_agg(indexname, ',' ORDER BY indexname) FROM pg_indexes"
                        + " WHERE schemaname = '" + schema + "' AND tablename = 'finished_goods_inbound_ledger'"
                        + " AND indexname LIKE 'idx_fgil_%'")).isEqualTo("idx_fgil_factory_batch,idx_fgil_factory_occurred");
                assertThat(single(statement, "SELECT indexdef FROM pg_indexes WHERE schemaname = '" + schema
                        + "' AND indexname = 'idx_fgil_factory_occurred'")).contains("(factory_id, occurred_at)");

                // every SourceType the code can write is accepted
                for (SourceType type : SourceType.values()) {
                    statement.execute(insert(type.name(), "1"));
                }
                assertThat(single(statement, "SELECT count(DISTINCT source_type) FROM finished_goods_inbound_ledger"))
                        .isEqualTo(String.valueOf(SourceType.values().length));
                assertThatThrownBy(() -> statement.execute(insert("PRODUCTION_RECEIPT", "0")))
                        .isInstanceOf(SQLException.class).hasMessageContaining("ck_fgil_quantity_nonzero");
                assertThatThrownBy(() -> statement.execute(insert("MANUAL_ADJUSTMENT", "1")))
                        .isInstanceOf(SQLException.class).hasMessageContaining("ck_fgil_source_type");
                assertThatThrownBy(() -> statement.execute("INSERT INTO finished_goods_inbound_ledger (factory_id,"
                        + " finished_goods_batch_id, quantity, unit, source_type) VALUES ('F', 'B', 1, 'kg', 'OPENING')"))
                        .as("occurred_at is required").isInstanceOf(SQLException.class);
            } catch (Throwable failure) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                throw failure;
            }
        }

        // the entity and the migrated table agree (Hibernate validate), and a row round-trips through JPA
        String scoped = url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        DriverManagerDataSource source = new DriverManagerDataSource(scoped, user, password);
        source.setDriverClassName("org.postgresql.Driver");
        LocalContainerEntityManagerFactoryBean jpa = new LocalContainerEntityManagerFactoryBean();
        try {
            jpa.setDataSource(source);
            jpa.setManagedTypes(PersistenceManagedTypes.of(FinishedGoodsInboundLedger.class.getName()));
            jpa.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            jpa.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "validate",
                    "hibernate.dialect", "org.hibernate.dialect.PostgreSQLDialect",
                    "hibernate.default_schema", schema));
            jpa.afterPropertiesSet();
            var em = jpa.getObject().createEntityManager();
            em.getTransaction().begin();
            FinishedGoodsInboundLedger row = FinishedGoodsInboundLedger.builder()
                    .factoryId("F-B291").finishedGoodsBatchId("FG-1").batchNumber("BN-1").productTypeId("PT-1")
                    .quantity(new BigDecimal("12.3456")).unit("公斤")
                    .sourceType(SourceType.PRODUCTION_RECEIPT_APPEND).sourceRefType("PRODUCTION_PLAN")
                    .sourceRefId("PLAN-1").occurredAt(LocalDateTime.of(2026, 12, 3, 9, 30)).createdBy(7L).build();
            em.persist(row);
            em.flush();
            em.clear();
            FinishedGoodsInboundLedger read = em.find(FinishedGoodsInboundLedger.class, row.getId());
            assertThat(read.getQuantity()).isEqualByComparingTo("12.3456");
            assertThat(read.getUnit()).isEqualTo("公斤");
            assertThat(read.getSourceType()).isEqualTo(SourceType.PRODUCTION_RECEIPT_APPEND);
            assertThat(read.getOccurredAt()).isEqualTo(LocalDateTime.of(2026, 12, 3, 9, 30));
            assertThat(read.getCreatedAt()).isNotNull();
            assertThat(read.getDeletedAt()).isNull();
            em.getTransaction().commit();
            em.close();
        } finally {
            jpa.destroy();
            try (Connection connection = DriverManager.getConnection(url, user, password);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    private static String insert(String sourceType, String quantity) {
        return "INSERT INTO finished_goods_inbound_ledger (factory_id, finished_goods_batch_id, quantity, unit,"
                + " source_type, occurred_at) VALUES ('F-B291', 'FG-" + sourceType + "', " + quantity + ", 'kg', '"
                + sourceType + "', now())";
    }

    private static String single(Statement statement, String sql) throws SQLException {
        try (ResultSet rs = statement.executeQuery(sql)) {
            List<String> values = new ArrayList<>();
            while (rs.next()) {
                values.add(rs.getString(1));
            }
            assertThat(values).as(sql).hasSize(1);
            return values.get(0);
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is required when CRETAS_WORKFLOW_PG_VERIFY=true");
        }
        return value;
    }
}
