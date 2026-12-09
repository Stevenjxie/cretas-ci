package com.cretas.aims.integration;

import com.cretas.aims.service.canvas.ThresholdKeys;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class StatementAmountPermissionMigrationPostgresContractTest {
    @TempDir Path migrations;

    @Test
    void cashierDefaultMigrationPreservesCustomValuesAndIsIdempotent() throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        String schema = "b644_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(url, user, password); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                statement.execute("SET search_path TO " + schema);
                statement.execute(sql("V20260823_01__thresholds_hub.sql"));
                statement.execute(sql("V20261130_10__ar_ap_amount_permission.sql"));
                statement.execute("INSERT INTO factory_thresholds (factory_id, threshold_key, category, value_type, threshold_value, default_value) VALUES ('F1', 'finance.permission.ar_ap_amount_view', 'FINANCE', 'STRING', 'viewer', 'viewer')");
                String key = ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW;
                var before = rows(statement, key);
                String migration = "V20261209_01__ar_ap_cashier_default.sql";
                String migrationSql = sql(migration);
                Files.writeString(migrations.resolve(migration), migrationSql);
                var flyway = Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema)
                        .locations("filesystem:" + migrations.toAbsolutePath()).load();
                flyway.baseline();
                assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
                var after = rows(statement, key);
                assertThat(after.getFirst()).contains("sales_manager,procurement_manager,cashier|sales_manager,procurement_manager,cashier");
                assertThat(after.get(1)).isEqualTo(before.get(1));
                assertThat(flyway.migrate().migrationsExecuted).isZero();
                statement.executeUpdate(migrationSql);
                assertThat(rows(statement, key)).isEqualTo(after);
                statement.executeUpdate("UPDATE factory_thresholds SET threshold_value='custom_role' WHERE factory_id='*'");
                statement.executeUpdate(migrationSql);
                assertThat(rows(statement, key).getFirst()).contains("custom_role|sales_manager,procurement_manager,cashier");
                assertThat(rows(statement, key).get(1)).isEqualTo(before.get(1));
            } finally {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test
    void seedsOneGlobalDefaultAndRepeatExecutionPreservesFactoryOverrides() throws Exception {
        assertSeed("V20261123_02__finance_statement_amount_permission.sql", "20261123.02",
                ThresholdKeys.FINANCE_PERMISSION_STATEMENT_AMOUNT_VIEW, "finance_manager,dispatcher,department_admin");
    }

    @Test
    void seedsArApAmountGrantForSalesAndProcurementAndPreservesFactoryOverrides() throws Exception {
        assertSeed("V20261130_10__ar_ap_amount_permission.sql", "20261130.10",
                ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, "sales_manager,procurement_manager");
    }

    private void assertSeed(String migration, String version, String key, String roles) throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        String schema = "b161_threshold_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                statement.execute("SET search_path TO " + schema);
                statement.execute(sql("V20260823_01__thresholds_hub.sql"));
                try (var insert = connection.prepareStatement("""
                        INSERT INTO factory_thresholds
                            (factory_id, threshold_key, category, value_type, threshold_value, default_value)
                        VALUES ('LOCAL-OVERRIDE', ?, 'FINANCE', 'STRING', 'cashier', 'cashier')
                        """)) {
                    insert.setString(1, key);
                    assertThat(insert.executeUpdate()).isEqualTo(1);
                }
                var original = rows(statement, key);
                assertThat(original).hasSize(1);
                String migrationSql = sql(migration);
                Files.writeString(migrations.resolve(migration), migrationSql);
                var flyway = Flyway.configure().dataSource(url, user, password)
                        .schemas(schema).defaultSchema(schema).outOfOrder(false)
                        .locations("filesystem:" + migrations.toAbsolutePath()).load();
                flyway.baseline();
                assertThat(flyway.migrate().migrationsExecuted).isEqualTo(1);
                assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo(version);

                var installed = rows(statement, key);
                assertThat(installed).hasSize(2);
                assertThat(installed.get(1)).isEqualTo(original.getFirst());
                assertThat(installed.getFirst()).contains("FINANCE|STRING|" + roles + "|" + roles + "|true|0");
                assertThat(flyway.migrate().migrationsExecuted).isZero();
                assertThat(statement.executeUpdate(migrationSql)).isZero();
                assertThat(rows(statement, key)).isEqualTo(installed);
            } finally {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static List<String> rows(Statement statement, String key) throws Exception {
        List<String> rows = new ArrayList<>();
        try (var query = statement.getConnection().prepareStatement("""
                SELECT concat_ws('|', factory_id, id, category, value_type, threshold_value,
                    default_value, enabled::text, version, created_at, updated_at)
                FROM factory_thresholds
                WHERE threshold_key = ? AND deleted_at IS NULL
                ORDER BY (factory_id <> '*'), factory_id
                """)) {
            query.setString(1, key);
            try (var result = query.executeQuery()) {
                while (result.next()) {
                    rows.add(result.getString(1));
                }
            }
        }
        return rows;
    }

    private static String sql(String name) throws Exception {
        try (var resource = new ClassPathResource("db/flyway/" + name).getInputStream()) {
            return new String(resource.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }
}
