package com.cretas.aims.integration;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * B518 / INV-PRECISION-1204: V20261210_01 on real PostgreSQL.
 * (a) widening the legacy numeric(10,2)/(12,4)/(12,2) quantity columns to numeric(18,6) keeps every
 *     existing value (read before == read after, compareTo), including the numeric(10,2) maximum;
 * (b) after the migration a six-decimal quantity is written and read back without rounding,
 *     while the same write on the legacy column rounds to two decimals (negative control: the
 *     assertion can tell the two column types apart).
 */
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class InventoryAdjustmentQuantityPrecisionMigrationPostgresContractTest {

    private static final String MIGRATION = "db/flyway/V20261210_01__inventory_adjustment_quantity_precision.sql";
    private static final String[] ADJ_COLUMNS = {"adjustment_quantity", "quantity_before", "quantity_after"};

    @Test
    void widensWithoutChangingHistoryAndStoresSixDecimals() throws Exception {
        String schema = "inv_precision_" + UUID.randomUUID().toString().replace("-", "");
        String url = DisposablePostgresTargetGuard.requireSafeUrl(requiredEnv("CRETAS_WORKFLOW_PG_URL"));
        String user = requiredEnv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        try (Connection connection = DriverManager.getConnection(url, user, password);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            statement.execute("SET search_path TO " + schema);
            // Legacy column types as they exist before V20261210_01.
            statement.execute("CREATE TABLE material_batches (id VARCHAR(191) PRIMARY KEY)");
            statement.execute("INSERT INTO material_batches (id) VALUES ('historical-gift')");
            statement.execute("CREATE TABLE material_batch_adjustments (id VARCHAR(191) PRIMARY KEY,"
                    + " adjustment_quantity NUMERIC(10,2) NOT NULL, quantity_before NUMERIC(10,2) NOT NULL,"
                    + " quantity_after NUMERIC(10,2) NOT NULL)");
            statement.execute("CREATE TABLE factory_stocktake_items (id BIGINT PRIMARY KEY,"
                    + " system_qty NUMERIC(12,4) NOT NULL, actual_qty NUMERIC(12,4), difference_qty NUMERIC(12,4))");
            statement.execute("CREATE TABLE wastage_reports (id VARCHAR(191) PRIMARY KEY, wastage_qty NUMERIC(12,4) NOT NULL)");
            statement.execute("CREATE TABLE disposal_records (id BIGINT PRIMARY KEY, disposal_quantity NUMERIC(12,2) NOT NULL)");

            statement.execute("INSERT INTO material_batch_adjustments VALUES"
                    + " ('legacy-1', 0.81, 1.23, 2.04), ('legacy-neg', -0.81, 1.63, 0.82),"
                    + " ('legacy-max', 99999999.99, 0.00, 99999999.99)");
            statement.execute("INSERT INTO factory_stocktake_items VALUES (1, 12.3456, 12.0001, -0.3455), (2, 5, NULL, NULL)");
            statement.execute("INSERT INTO wastage_reports VALUES ('W-1', 0.8141), ('W-2', 0.0001)");
            statement.execute("INSERT INTO disposal_records VALUES (1, 1234567890.12), (2, 0.01)");

            // Negative control: the legacy column rounds a six-decimal write to two decimals.
            insertAdjustment(connection, "pre-six", new BigDecimal("0.814123"));
            assertEquals(new BigDecimal("0.81"), readAdjustment(statement, "pre-six", "adjustment_quantity"),
                    "legacy numeric(10,2) rounds (control)");
            statement.execute("DELETE FROM material_batch_adjustments WHERE id = 'pre-six'");

            Map<String, BigDecimal> before = snapshot(statement);
            assertEquals(19, before.size());

            ScriptUtils.executeSqlScript(connection, new ClassPathResource(MIGRATION));
            ScriptUtils.executeSqlScript(connection, new ClassPathResource(MIGRATION)); // re-run is harmless

            // Column types are now numeric(18,6) everywhere the migration touches.
            List<String> types = new ArrayList<>();
            try (ResultSet rs = statement.executeQuery("SELECT table_name || '.' || column_name || '=' ||"
                    + " numeric_precision || ',' || numeric_scale FROM information_schema.columns"
                    + " WHERE table_schema = '" + schema + "' AND data_type = 'numeric' ORDER BY 1")) {
                while (rs.next()) {
                    types.add(rs.getString(1));
                }
            }
            assertEquals(List.of(
                    "disposal_records.disposal_quantity=18,6",
                    "factory_stocktake_items.actual_qty=18,6",
                    "factory_stocktake_items.difference_qty=18,6",
                    "factory_stocktake_items.system_qty=18,6",
                    "material_batch_adjustments.adjustment_quantity=18,6",
                    "material_batch_adjustments.quantity_after=18,6",
                    "material_batch_adjustments.quantity_before=18,6",
                    "material_batches.original_receipt_quantity=18,6",
                    "wastage_reports.wastage_qty=18,6"), types);

            try (ResultSet rs = statement.executeQuery("SELECT original_receipt_quantity FROM material_batches WHERE id='historical-gift'")) {
                assertTrue(rs.next());
                assertEquals(null, rs.getBigDecimal(1), "historical original quantity remains unknown");
            }

            // (a) existing values unchanged: read before == read after, row by row, column by column.
            Map<String, BigDecimal> after = snapshot(statement);
            assertEquals(before.keySet(), after.keySet(), "no rows lost or added");
            for (Map.Entry<String, BigDecimal> e : before.entrySet()) {
                BigDecimal was = e.getValue();
                BigDecimal now = after.get(e.getKey());
                if (was == null) {
                    assertEquals(null, now, e.getKey());
                } else {
                    assertEquals(0, was.compareTo(now), e.getKey() + " before=" + was + " after=" + now);
                    assertEquals(6, now.scale(), e.getKey() + " now carries six decimals");
                }
            }
            assertEquals(new BigDecimal("99999999.990000"), after.get("material_batch_adjustments.legacy-max.adjustment_quantity"));

            // (b) a six-decimal value round-trips exactly in all three audit columns.
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO material_batch_adjustments VALUES ('six', ?, ?, ?)")) {
                ps.setBigDecimal(1, new BigDecimal("-0.814123"));
                ps.setBigDecimal(2, new BigDecimal("1.628246"));
                ps.setBigDecimal(3, new BigDecimal("0.814123"));
                ps.executeUpdate();
            }
            assertEquals(new BigDecimal("-0.814123"), readAdjustment(statement, "six", "adjustment_quantity"));
            assertEquals(new BigDecimal("1.628246"), readAdjustment(statement, "six", "quantity_before"));
            assertEquals(new BigDecimal("0.814123"), readAdjustment(statement, "six", "quantity_after"));
            statement.execute("INSERT INTO wastage_reports VALUES ('W-six', 0.814123)");
            try (ResultSet rs = statement.executeQuery("SELECT wastage_qty FROM wastage_reports WHERE id = 'W-six'")) {
                assertTrue(rs.next());
                assertEquals(new BigDecimal("0.814123"), rs.getBigDecimal(1));
            }

            statement.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static Map<String, BigDecimal> snapshot(Statement statement) throws Exception {
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        try (ResultSet rs = statement.executeQuery("SELECT id, adjustment_quantity, quantity_before, quantity_after"
                + " FROM material_batch_adjustments ORDER BY id")) {
            while (rs.next()) {
                for (int i = 0; i < ADJ_COLUMNS.length; i++) {
                    out.put("material_batch_adjustments." + rs.getString(1) + "." + ADJ_COLUMNS[i], rs.getBigDecimal(i + 2));
                }
            }
        }
        try (ResultSet rs = statement.executeQuery("SELECT id, system_qty, actual_qty, difference_qty"
                + " FROM factory_stocktake_items ORDER BY id")) {
            while (rs.next()) {
                out.put("factory_stocktake_items." + rs.getLong(1) + ".system_qty", rs.getBigDecimal(2));
                out.put("factory_stocktake_items." + rs.getLong(1) + ".actual_qty", rs.getBigDecimal(3));
                out.put("factory_stocktake_items." + rs.getLong(1) + ".difference_qty", rs.getBigDecimal(4));
            }
        }
        try (ResultSet rs = statement.executeQuery("SELECT id, wastage_qty FROM wastage_reports ORDER BY id")) {
            while (rs.next()) {
                out.put("wastage_reports." + rs.getString(1) + ".wastage_qty", rs.getBigDecimal(2));
            }
        }
        try (ResultSet rs = statement.executeQuery("SELECT id, disposal_quantity FROM disposal_records ORDER BY id")) {
            while (rs.next()) {
                out.put("disposal_records." + rs.getLong(1) + ".disposal_quantity", rs.getBigDecimal(2));
            }
        }
        return out;
    }

    private static void insertAdjustment(Connection connection, String id, BigDecimal quantity) throws Exception {
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT INTO material_batch_adjustments VALUES (?, ?, ?, ?)")) {
            ps.setString(1, id);
            ps.setBigDecimal(2, quantity);
            ps.setBigDecimal(3, quantity);
            ps.setBigDecimal(4, quantity);
            ps.executeUpdate();
        }
    }

    private static BigDecimal readAdjustment(Statement statement, String id, String column) throws Exception {
        try (ResultSet rs = statement.executeQuery(
                "SELECT " + column + " FROM material_batch_adjustments WHERE id = '" + id + "'")) {
            assertTrue(rs.next());
            return rs.getBigDecimal(1);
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
