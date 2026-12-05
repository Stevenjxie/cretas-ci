package com.cretas.aims.service.factorydata;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.lang.reflect.InvocationTargetException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FactoryDataNumericTokenMigrationContractTest {
    private static final Pattern TABLE = Pattern.compile(
            "(?i)\\b(?:create|alter)\\s+table\\s+(?:if\\s+(?:not\\s+)?exists\\s+)?(?:public\\.)?\"?([a-z_][a-z_0-9]*)\"?");
    private static final Pattern COLUMN = Pattern.compile(
            "(?im)(?:^|[,\\(])\\s*(?:add\\s+(?:column\\s+)?(?:if\\s+not\\s+exists\\s+)?)?\"?((?=[a-z_0-9]*token)[a-z_][a-z_0-9]*)\"?\\s+(smallint|integer|int|bigint|numeric|decimal|real|float|double\\s+precision|smallserial|serial|bigserial)\\b(?:\\s*\\(\\s*\\d+\\s*(?:,\\s*(\\d+)\\s*)?\\))?");

    @Test
    void numericTokenColumnsInMigrationsHaveAnExplicitDecision() throws Exception {
        Path migrations = Path.of("src/main/resources/db/flyway");
        List<String> missing = new ArrayList<>();
        List<String> found = new ArrayList<>();
        try (var files = Files.walk(migrations)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".sql")).toList()) {
                String sql = Files.readString(file).replaceAll("(?m)--[^\\r\\n]*", "")
                        .replaceAll("(?s)/\\*.*?\\*/", " ");
                for (String statement : sql.split(";")) {
                    Matcher table = TABLE.matcher(statement);
                    if (!table.find()) continue;
                    String tableName = table.group(1).toLowerCase(Locale.ROOT);
                    Matcher columns = COLUMN.matcher(statement.substring(table.end()));
                    while (columns.find()) {
                        String column = columns.group(1).toLowerCase(Locale.ROOT);
                        String pair = tableName + "." + column;
                        found.add(pair);
                        int jdbcType = jdbcType(columns.group(2));
                        Integer scale = columns.group(3) == null ? null : Integer.valueOf(columns.group(3));
                        if (FactoryDataCatalog.shouldRedactColumn(tableName, column, jdbcType, scale)) {
                            missing.add(file.getFileName() + ": " + pair);
                        }
                    }
                }
            }
        }
        assertThat(found).contains("ai_audit_logs.input_tokens", "ai_audit_logs.output_tokens",
                "smart_bi_llm_usage.input_tokens", "scheduler_run_results.prompt_tokens");
        assertThat(missing).as("numeric token columns require an explicit decision").isEmpty();
    }

    private static int jdbcType(String sqlType) {
        return switch (sqlType.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ")) {
            case "smallint", "smallserial" -> Types.SMALLINT;
            case "int", "integer", "serial" -> Types.INTEGER;
            case "bigint", "bigserial" -> Types.BIGINT;
            case "numeric" -> Types.NUMERIC;
            case "decimal" -> Types.DECIMAL;
            case "real" -> Types.REAL;
            case "float" -> Types.FLOAT;
            case "double precision" -> Types.DOUBLE;
            default -> throw new IllegalArgumentException(sqlType);
        };
    }

    @Test
    void schemaMetadataAcceptsAuditCountAndRejectsUnknownNumericCredential() throws Exception {
        var validate = FactoryDataSchemaMetadata.class.getDeclaredMethod("validateColumnTypes", List.class);
        validate.setAccessible(true);
        Map<String, Object> audit = Map.of("table", "ai_audit_logs", "column", "input_tokens",
                "dataType", "integer", "udtName", "int4", "numericScale", 0);
        Map<String, Object> unknown = Map.of("table", "foo", "column", "session_token",
                "dataType", "integer", "udtName", "int4", "numericScale", 0);
        assertThatCode(() -> validate.invoke(null, List.of(audit))).doesNotThrowAnyException();
        assertThatThrownBy(() -> validate.invoke(null, List.of(unknown)))
                .isInstanceOf(InvocationTargetException.class)
                .hasCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage("敏感列不是文本类型，拒绝生成可恢复包: foo.session_token (integer)");
    }

    @Test
    void scannerFindsTokenPrefixAndMultipleAddColumns() {
        Matcher columns = COLUMN.matcher(" ADD COLUMN token_count BIGINT, ADD COLUMN IF NOT EXISTS input_tokens INTEGER");
        List<String> found = new ArrayList<>();
        while (columns.find()) found.add(columns.group(1));
        assertThat(found).containsExactly("token_count", "input_tokens");
    }

    @Test
    void auditUsageCountsAreNumericOnlyAndCredentialsStaySensitive() {
        assertThat(FactoryDataCatalog.shouldRedactColumn("ai_audit_logs", "input_tokens", Types.INTEGER, 0)).isFalse();
        assertThat(FactoryDataCatalog.shouldRedactColumn("ai_audit_logs", "input_tokens", Types.VARCHAR, 0)).isTrue();
        assertThat(FactoryDataCatalog.shouldRedactColumn("ai_audit_logs", "access_token", Types.INTEGER, 0)).isTrue();
        assertThat(FactoryDataCatalog.shouldRedactColumn("ai_audit_logs", "some_token", Types.VARCHAR, null)).isTrue();
    }
}
