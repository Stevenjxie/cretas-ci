package com.cretas.aims.integration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * QC-F4-QUARANTINE-WH-1202 (F1 审查第 12 项): 真的在 PostgreSQL 上跑迁移 SQL V20261202_31 与 _70。
 *
 * <p>其它 PG 测试用 Hibernate create-drop 建表 + 手插全局行, 迁移文本本身没被执行过; 而两条迁移都依赖
 * {@code ON CONFLICT (factory_id, threshold_key) WHERE deleted_at IS NULL} 命中 factory_thresholds 的<b>部分唯一索引</b>
 * —— 那个索引只在 V20260823_01 里, 实体上没有。这里在一次性 schema 里先跑 V20260823_01 原文 (建表 + 索引 + 种子),
 * 再跑 _31 / _70, 并各跑第二遍证明幂等; 另一 schema 预先放一行别的全局值, 证明迁移不覆盖已有配置。
 */
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@DisplayName("QC-F4-QUARANTINE-WH-1202: 迁移 V20261202_31 / _70 在真 PG 上执行 (全局默认行 / 幂等 / 不覆盖已有值)")
class QualityHoldSwitchMigrationPostgresContractTest {

    private static final String HUB = "db/flyway/V20260823_01__thresholds_hub.sql";
    private static final String HOLD_SCOPE = "db/flyway/V20261202_31__switch_ccp_deviation_hold_scope.sql";
    private static final String QUARANTINE = "db/flyway/V20261202_70__switch_quarantine_move_mode.sql";

    private static final String KEY_HOLD_SCOPE = "quality.ccp_deviation.hold_scope";
    private static final String KEY_QUARANTINE = "quality.hold.quarantine_move_mode";

    private record Row(String factoryId, String category, String valueType, String value, String defaultValue,
                       boolean enabled) {
    }

    @Test
    @DisplayName("全新库: 两条迁移各插一行全局默认 (= 原行为: WHOLE_PLAN / BLOCK); 再跑一遍不重复不报错")
    void migrationsInsertTheGlobalDefaultsAndAreIdempotent() throws Exception {
        withHubSchema(s -> {
            assertThat(rows(s, KEY_HOLD_SCOPE)).as("迁移前没有这两行").isEmpty();
            assertThat(rows(s, KEY_QUARANTINE)).isEmpty();
            long before = count(s);

            run(s, HOLD_SCOPE);
            run(s, QUARANTINE);

            assertThat(rows(s, KEY_HOLD_SCOPE)).containsExactly(
                    new Row("*", "QUALITY", "STRING", "WHOLE_PLAN", "WHOLE_PLAN", true));
            assertThat(rows(s, KEY_QUARANTINE)).containsExactly(
                    new Row("*", "QUALITY", "STRING", "BLOCK", "BLOCK", true));
            assertThat(count(s)).as("必然读数: 正好多两行").isEqualTo(before + 2);

            run(s, HOLD_SCOPE);
            run(s, QUARANTINE);
            assertThat(count(s)).as("第二遍不新增").isEqualTo(before + 2);
            assertThat(rows(s, KEY_QUARANTINE)).hasSize(1);
        });
    }

    @Test
    @DisplayName("已有配置: 全局行已是别的值、工厂已有自己的行 —— 迁移都不覆盖; 软删的旧全局行不挡新行")
    void migrationsDoNotOverwriteExistingConfiguration() throws Exception {
        withHubSchema(s -> {
            insert(s, "*", KEY_QUARANTINE, "QUARANTINE_CHANNEL", false);
            insert(s, "F-KEEP", KEY_QUARANTINE, "INHERIT_AND_ALLOW", false);
            insert(s, "*", KEY_HOLD_SCOPE, "AFFECTED_BATCH_ONLY", true); // 软删的旧行
            long before = count(s);

            run(s, HOLD_SCOPE);
            run(s, QUARANTINE);

            assertThat(rows(s, KEY_QUARANTINE)).containsExactlyInAnyOrder(
                    new Row("*", "QUALITY", "STRING", "QUARANTINE_CHANNEL", "QUARANTINE_CHANNEL", true),
                    new Row("F-KEEP", "QUALITY", "STRING", "INHERIT_AND_ALLOW", "INHERIT_AND_ALLOW", true));
            assertThat(rows(s, KEY_HOLD_SCOPE)).as("软删的不算, 新插一行默认")
                    .containsExactly(new Row("*", "QUALITY", "STRING", "WHOLE_PLAN", "WHOLE_PLAN", true));
            assertThat(count(s)).isEqualTo(before + 1);
        });
    }

    // ------------------------------------------------------------------ 夹具

    private interface Body {
        void accept(Statement s) throws Exception;
    }

    private static void withHubSchema(Body body) throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        String schema = "qhold_mig_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection c = DriverManager.getConnection(url, user, password); Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
            try {
                s.execute("SET search_path TO " + schema);
                run(s, HUB);
                try (ResultSet rs = s.executeQuery("SELECT count(*) FROM pg_indexes WHERE schemaname = '" + schema
                        + "' AND indexname = 'idx_factory_thresholds_unique' AND indexdef LIKE '%WHERE (deleted_at IS NULL)%'")) {
                    rs.next();
                    assertThat(rs.getLong(1)).as("前提: 部分唯一索引来自 V20260823_01 原文").isEqualTo(1);
                }
                body.accept(s);
            } finally {
                try (Statement d = c.createStatement()) {
                    d.execute("SET search_path TO public");
                    d.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                }
            }
        }
    }

    private static void run(Statement s, String resource) throws Exception {
        String sql;
        try (var in = new ClassPathResource(resource).getInputStream()) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertThat(sql).as(resource).contains("factory_thresholds");
        s.execute(sql);
    }

    private static void insert(Statement s, String factoryId, String key, String value, boolean deleted) throws Exception {
        try (PreparedStatement p = s.getConnection().prepareStatement("INSERT INTO factory_thresholds (factory_id,"
                + " threshold_key, category, value_type, threshold_value, default_value, deleted_at)"
                + " VALUES (?, ?, 'QUALITY', 'STRING', ?, ?, " + (deleted ? "now()" : "NULL") + ")")) {
            p.setString(1, factoryId);
            p.setString(2, key);
            p.setString(3, value);
            p.setString(4, value);
            p.executeUpdate();
        }
    }

    private static List<Row> rows(Statement s, String key) throws Exception {
        List<Row> out = new ArrayList<>();
        try (PreparedStatement p = s.getConnection().prepareStatement("SELECT factory_id, category, value_type,"
                + " threshold_value, default_value, enabled FROM factory_thresholds WHERE threshold_key = ?"
                + " AND deleted_at IS NULL ORDER BY factory_id")) {
            p.setString(1, key);
            try (ResultSet rs = p.executeQuery()) {
                while (rs.next()) {
                    out.add(new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getString(5), rs.getBoolean(6)));
                }
            }
        }
        return out;
    }

    private static long count(Statement s) throws Exception {
        try (ResultSet rs = s.executeQuery("SELECT count(*) FROM factory_thresholds")) {
            rs.next();
            return rs.getLong(1);
        }
    }
}
