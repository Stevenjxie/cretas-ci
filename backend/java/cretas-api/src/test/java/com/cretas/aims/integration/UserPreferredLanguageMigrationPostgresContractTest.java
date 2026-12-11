package com.cretas.aims.integration;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B281: 加第四种语言不该再要改数据库约束。
 *
 * <p>真实 PostgreSQL: 先按 V20261122_01 的原文建出「三语 CHECK」的旧表和历史行, 再跑
 * V20261211_901。守三件事: (1) 迁移前第四语言确实存不进去 (阳性对照, 证明旧约束在场);
 * (2) 迁移后第四语言能存, 历史行原样; (3) 库里仍拦自由文本, 且迁移可重复执行。
 * 支持哪些语言由应用层 {@code SupportedLocale.requireSupported} 按语言清单判定, 不在这里。
 */
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class UserPreferredLanguageMigrationPostgresContractTest {
    private static final Path FLYWAY = Path.of("src/main/resources/db/flyway");
    private static final String FOURTH_LANGUAGE = "fr-FR";

    @Test
    void fourthLanguageIsStorableAfterMigrationAndHistoryIsKept() throws Exception {
        String original = Files.readString(
                FLYWAY.resolve("V20261122_01__factory_and_user_language_preferences.sql"), StandardCharsets.UTF_8);
        int alter = original.indexOf("ALTER TABLE users ADD COLUMN preferred_language");
        assertThat(alter).as("V20261122_01 的加列语句").isNotNegative();
        String originalColumnDdl = original.substring(alter, original.indexOf(';', alter));
        assertThat(originalColumnDdl).contains("CHECK (preferred_language IN ('zh-CN', 'en-US', 'it-IT'))");
        String migration = Files.readString(
                FLYWAY.resolve("V20261211_901__users_preferred_language_follows_locale_list.sql"),
                StandardCharsets.UTF_8);

        String scratch = "user_lang_mig_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(pgUrl(),
                System.getenv("CRETAS_WORKFLOW_PG_USER"), pgPassword());
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + scratch);
            try {
                connection.setSchema(scratch);
                statement.execute("CREATE TABLE users(id bigserial primary key, username varchar(50) not null)");
                statement.execute(originalColumnDdl);
                statement.execute("INSERT INTO users(username, preferred_language) VALUES "
                        + "('legacy-zh', 'zh-CN'), ('legacy-en', 'en-US'), ('legacy-it', 'it-IT'), ('legacy-unset', NULL)");
                // 阳性对照: 旧约束在场时第四语言存不进去 —— 这就是 B281 的缺陷。
                assertThatThrownBy(() -> insert(statement, "before-fr", FOURTH_LANGUAGE))
                        .isInstanceOf(SQLException.class).hasMessageContaining("check constraint");
                assertThat(languageChecks(statement)).hasSize(1);

                statement.execute(migration);
                statement.execute(migration);

                assertThat(languageChecks(statement)).containsExactly("chk_users_preferred_language_format");
                assertThat(rows(statement)).containsExactly(
                        "legacy-zh=zh-CN", "legacy-en=en-US", "legacy-it=it-IT", "legacy-unset=null");
                insert(statement, "after-fr", FOURTH_LANGUAGE);
                insert(statement, "after-unset", null);
                assertThat(rows(statement)).contains("after-fr=" + FOURTH_LANGUAGE, "after-unset=null");
                // 库里仍拦自由文本: 形状不对的值进不来。
                for (String junk : List.of("français", "FR", "fr_FR", "", "x")) {
                    assertThatThrownBy(() -> insert(statement, "junk", junk))
                            .as("形状不对的值 [%s]", junk)
                            .isInstanceOf(SQLException.class)
                            .hasMessageContaining("chk_users_preferred_language_format");
                }
            } finally {
                connection.setSchema("public");
                statement.execute("DROP SCHEMA " + scratch + " CASCADE");
            }
        }
    }

    private static void insert(Statement statement, String username, String language) throws SQLException {
        statement.execute("INSERT INTO users(username, preferred_language) VALUES ('" + username + "', "
                + (language == null ? "NULL" : "'" + language + "'") + ")");
    }

    private static List<String> rows(Statement statement) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (var result = statement.executeQuery("SELECT username, preferred_language FROM users ORDER BY id")) {
            while (result.next()) rows.add(result.getString(1) + "=" + result.getString(2));
        }
        return rows;
    }

    private static List<String> languageChecks(Statement statement) throws SQLException {
        List<String> names = new ArrayList<>();
        try (var result = statement.executeQuery("""
                SELECT con.conname FROM pg_constraint con
                JOIN pg_class rel ON rel.oid = con.conrelid
                JOIN pg_namespace ns ON ns.oid = rel.relnamespace
                WHERE ns.nspname = current_schema() AND rel.relname = 'users' AND con.contype = 'c'
                  AND pg_get_constraintdef(con.oid) LIKE '%preferred_language%'
                ORDER BY con.conname""")) {
            while (result.next()) names.add(result.getString(1));
        }
        return names;
    }

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String pgPassword() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
    }
}
