package com.cretas.aims.service.tenantbackup;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.factorydata.FactoryDataService;
import com.cretas.aims.service.factorydata.FactoryDataServiceFixture;
import com.cretas.aims.service.tenantbackup.TenantBackupRepository.Frequency;
import com.cretas.aims.service.tenantbackup.TenantBackupRepository.KeyHolder;
import com.cretas.aims.service.tenantbackup.TenantBackupRepository.Run;
import com.cretas.aims.service.tenantbackup.TenantBackupRepository.RunStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.BooleanNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真实 PostgreSQL: 按工厂备份 = 真实的整厂导出 + 迁移 V20261103_91 建的三张表。
 *
 * <p>加密器与对象存储用测试替身 (真实 age 的加解密见 {@link AgeBackupEncryptorTest});
 * 替身加密器写 age 文件头并把内容逐字节异或, 所以「上传的是明文」会被断言抓到。
 * 阴性对照: 另一个已开通 (但关闭) 的工厂、一个旧工厂、一个已删除工厂, 各自的数据与备份件不能被动到。
 */
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class TenantBackupPostgresContractTest {

    static final String FA = "TBK_A";
    static final String FB = "TBK_B";
    static final String FOLD = "TBK_OLD";
    static final String FGONE = "TBK_GONE";
    static final long SCHEDULER_ADMIN = 71L;
    static final long OTHER_ADMIN = 72L;
    static final String PLATFORM_KEY = "age1" + "q".repeat(58);

    String schema;
    String smartbiDb;
    String smartbiLogin;
    String sequenceReader;
    PGSimpleDataSource main;
    PGSimpleDataSource smartbi;
    FakeStore store;
    XorEncryptor encryptor;
    TenantBackupRepository repo;
    TenantBackupService service;
    @TempDir Path tmp;

    @BeforeEach
    void setUp() throws Exception {
        schema = "tbk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        PGSimpleDataSource admin = ds(url());
        exec(admin, "CREATE SCHEMA " + schema);
        // 回执台账在 public (与生产相同, 导出服务的 ledger 不带 schema)
        exec(admin, Files.readString(Path.of("src/main/resources/db/flyway/V20261103_87__factory_data_requests.sql")));
        exec(admin, FactoryDataServiceFixture.mainSchema(schema));
        exec(admin, "SET search_path = " + schema + ";"
                + Files.readString(Path.of("src/main/resources/db/flyway/V20261103_91__tenant_backup_plans.sql"))
                + "CREATE TABLE platform_admins (id bigint PRIMARY KEY, platform_role varchar(50), status varchar(20));");
        main = ds(url());
        main.setCurrentSchema(schema + ",public");
        smartbiDb = schema + "_sb";
        exec(admin, "CREATE DATABASE " + smartbiDb);
        smartbi = ds(url().replaceAll("/[^/?]+(\\?|$)", "/" + smartbiDb + "$1"));
        exec(smartbi, "CREATE SCHEMA " + schema);
        exec(smartbi, FactoryDataServiceFixture.smartbiSchema(schema));
        seed();

        store = new FakeStore();
        encryptor = new XorEncryptor();
        repo = new TenantBackupRepository(main, Clock.systemDefaultZone());
        service = backupService(smartbi);
    }

    private TenantBackupService backupService(DataSource smartbiSource) throws IOException {
        Path keyFile = tmp.resolve("age-recipient.txt");
        Files.writeString(keyFile, "# public key\n" + PLATFORM_KEY + "\n");
        FactoryDataService data = FactoryDataServiceFixture.create(main, smartbiSource, Set.of(SCHEDULER_ADMIN), schema);
        return new TenantBackupService(repo, data, store, encryptor, Clock.systemDefaultZone(),
                String.valueOf(SCHEDULER_ADMIN), keyFile, tmp.resolve("work"), LocalDateTime.now().minusDays(1));
    }

    @AfterEach
    void tearDown() throws Exception {
        if (main == null) return;
        PGSimpleDataSource admin = ds(url());
        exec(admin, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        exec(admin, "DELETE FROM factory_data_requests WHERE factory_id IN ('" + FA + "','" + FB + "','" + FOLD + "','"
                + FGONE + "','" + f006FixtureId() + "')");
        exec(admin, "DROP DATABASE IF EXISTS " + smartbiDb + " WITH (FORCE)");
        if (sequenceReader != null) exec(admin, "DROP ROLE IF EXISTS " + sequenceReader);
        if (smartbiLogin != null) exec(admin, "DROP ROLE IF EXISTS " + smartbiLogin);
    }

    private void seed() throws Exception {
        exec(main, "INSERT INTO factories (id, name, created_at) VALUES "
                + "('" + FA + "', '新厂A', now()), ('" + FB + "', '新厂B', now()), "
                + "('" + FOLD + "', '老厂', '2026-01-01');"
                + "INSERT INTO users (id, factory_id, username, password_hash) VALUES "
                + "(1, '" + FA + "', 'a', 'HASH-A'), (2, '" + FB + "', 'b', 'HASH-B'), (3, '" + FOLD + "', 'o', 'HASH-O');"
                + "INSERT INTO sales_orders (id, factory_id, created_by, note) VALUES "
                + "(10, '" + FA + "', 1, 'A-ORDER-NOTE'), (20, '" + FB + "', 2, 'B-ORDER-NOTE'), (30, '" + FOLD + "', 3, 'OLD-NOTE');"
                + "INSERT INTO platform_admins VALUES (" + SCHEDULER_ADMIN + ", 'super_admin', 'active'), "
                + "(" + OTHER_ADMIN + ", 'super_admin', 'active');");
    }

    // ------------------------------------------------------------------ cases

    @Test
    void smartbiSequenceReaderPreservesRestoreStateWithoutGrantingSequenceWrites() throws Exception {
        smartbiLogin = schema + "_login";
        sequenceReader = schema + "_seq_reader";
        exec(smartbi, """
                SET search_path = %1$s;
                CREATE ROLE %2$s LOGIN;
                CREATE SEQUENCE fact_production_batch_id_seq START 41;
                SELECT nextval('fact_production_batch_id_seq');
                CREATE SEQUENCE restaurant_etl_failures_id_seq START 70;
                INSERT INTO smart_bi_uploads VALUES (1, 'TBK_A', 'own-upload'), (2, 'TBK_B', 'other-upload');
                ALTER TABLE smart_bi_uploads ENABLE ROW LEVEL SECURITY;
                CREATE POLICY own_upload ON smart_bi_uploads USING (factory_id = current_setting('app.factory_id', true));
                CREATE TABLE external_benchmark_observation (id bigint PRIMARY KEY, factory_id varchar(64), api_key text);
                INSERT INTO external_benchmark_observation VALUES (1, 'TBK_A', 'fixture-sequence-test-secret');
                GRANT USAGE ON SCHEMA %1$s TO %2$s;
                GRANT SELECT ON ALL TABLES IN SCHEMA %1$s TO %2$s;
                """.formatted(schema, smartbiLogin));
        PGSimpleDataSource restricted = ds(smartbi.getUrl());
        restricted.setUser(smartbiLogin);
        restricted.setPassword("");
        service = backupService(restricted);
        enable(FA);
        assertSequencePrivileges(restricted, "fact_production_batch_id_seq", false, false);
        Run tableOnly = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(tableOnly.status()).as("backup error: %s", tableOnly.errorMessage()).isEqualTo(RunStatus.SUCCEEDED);
        // information_schema hides sequences completely when the role has no sequence privileges.
        assertThat(smartbiSequences(backupFiles(tableOnly))).isEmpty();
        store.objects.clear();

        exec(smartbi, "GRANT USAGE ON SEQUENCE " + schema + ".fact_production_batch_id_seq TO " + smartbiLogin);
        Run usageOnly = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(usageOnly.status()).isEqualTo(RunStatus.FAILED);
        assertThat(usageOnly.errorMessage()).contains("permission denied for sequence fact_production_batch_id_seq");
        assertThat(store.objects).isEmpty();

        runSequenceGrantScript(false);
        assertSequencePrivileges(restricted, "fact_production_batch_id_seq", true, true);
        assertSequencePrivileges(restricted, "restaurant_etl_failures_id_seq", true, false);
        Run restored = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(restored.status()).as("backup error: %s", restored.errorMessage()).isEqualTo(RunStatus.SUCCEEDED);
        Map<String, String> files = backupFiles(restored);
        JsonNode sequences = smartbiSequences(files);
        assertThat(sequences).hasSize(2);
        assertThat(sequences.get(0).path("name").asText()).isEqualTo("fact_production_batch_id_seq");
        assertThat(sequences.get(0).path("lastValue").longValue()).isEqualTo(41);
        assertThat(sequences.get(0).path("isCalled")).isEqualTo(BooleanNode.TRUE);
        assertThat(sequences.get(1).path("name").asText()).isEqualTo("restaurant_etl_failures_id_seq");
        assertThat(sequences.get(1).path("lastValue").isNull()).isTrue();
        assertThat(sequences.get(1).path("isCalled")).isEqualTo(BooleanNode.FALSE);
        assertThat(files.get("smartbi/json/smart_bi_uploads.json")).contains("own-upload").doesNotContain("other-upload");
        assertThat(files.get("cretas/json/sales_orders.json")).contains("A-ORDER-NOTE").doesNotContain("B-ORDER-NOTE");
        assertThat(new ObjectMapper().readTree(files.get("smartbi/json/external_benchmark_observation.json"))
                .get(0).path("api_key").asText()).matches("r[0-9a-f]{32}");
        assertThat(String.join("\n", files.values())).doesNotContain("fixture-sequence-test-secret", "HASH-A");

        exec(smartbi, "CREATE SEQUENCE " + schema + ".created_after_grant_seq");
        assertSequencePrivileges(restricted, "created_after_grant_seq", true, false);
        runSequenceGrantScript(true);
        assertSequencePrivileges(restricted, "fact_production_batch_id_seq", false, true);
        assertSequencePrivileges(restricted, "created_after_grant_seq", false, false);
        exec(smartbi, "CREATE SEQUENCE " + schema + ".created_after_rollback_seq");
        assertSequencePrivileges(restricted, "created_after_rollback_seq", false, false);
    }

    /**
     * B541 (2026-11-29 prod: every tenant backup FAILED on ck_fei_token_hex). The real migration table and
     * CHECK are used verbatim; the redacted push_token_sha256 must be a package-keyed 64-hex marker that the
     * CHECK accepts, and any other CHECK shape on that sensitive column must still refuse.
     */
    @Test
    void pushTokenHexCheckBacksUpWithCheckSafeMarkerAndOtherShapesStillRefuse() throws Exception {
        String migration = Files.readString(Path.of(
                "src/main/resources/db/flyway/V20261115_51__factory_external_integrations.sql"));
        int start = migration.indexOf("CREATE TABLE IF NOT EXISTS factory_external_integrations");
        int end = migration.indexOf(");", start) + 2;
        int indexStart = migration.indexOf("CREATE UNIQUE INDEX IF NOT EXISTS uq_fei_push_token");
        int indexEnd = migration.indexOf(";", indexStart) + 1;
        String ddl = migration.substring(start, end) + migration.substring(indexStart, indexEnd);
        assertThat(ddl).contains("CONSTRAINT ck_fei_token_hex CHECK (push_token_sha256 IS NULL OR push_token_sha256 ~ '^[0-9a-f]{64}$')");
        String ownHash = "3c".repeat(32);
        String otherHash = "a7".repeat(32);
        exec(main, "SET search_path = " + schema + ";" + ddl
                + "INSERT INTO factory_external_integrations (factory_id, external_system, status, authorized_at,"
                + " authorized_by, push_token_sha256, push_token_issued_at, updated_by) VALUES "
                + "('" + FA + "', 'blacklake', 'ACTIVE', now(), 71, '" + ownHash + "', now(), 71), "
                + "('" + FB + "', 'blacklake', 'ACTIVE', now(), 71, '" + otherHash + "', now(), 71);");
        assertThat(query("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = 'ck_fei_token_hex'"
                + " AND connamespace = '" + schema + "'::regnamespace"))
                .containsExactly("CHECK (((push_token_sha256 IS NULL) OR ((push_token_sha256)::text ~ '^[0-9a-f]{64}$'::text)))");
        enable(FA);

        Run ok = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(ok.status()).as("backup error: %s", ok.errorMessage()).isEqualTo(RunStatus.SUCCEEDED);
        Map<String, String> files = backupFiles(ok);
        JsonNode rows = new ObjectMapper().readTree(files.get("cretas/json/factory_external_integrations.json"));
        assertThat(rows).hasSize(1);
        String marker = rows.get(0).path("push_token_sha256").asText();
        assertThat(marker).matches("^[0-9a-f]{64}$").isNotEqualTo(ownHash);
        assertThat(rows.get(0).path("push_token_issued_at").isNull()).isFalse();
        List<String> tableFiles = files.keySet().stream()
                .filter(name -> name.contains("factory_external_integrations")).toList();
        assertThat(tableFiles).isNotEmpty();
        for (String name : tableFiles) {
            assertThat(files.get(name)).as(name).doesNotContain(ownHash).doesNotContain(otherHash);
            if (name.endsWith(".csv")) assertThat(files.get(name)).as(name).contains(marker);
        }
        assertThat(String.join("\n", files.values())).doesNotContain(ownHash, otherHash);
        // Real PG CHECK accepts the package marker (restored token will not authenticate; must be reissued) ...
        exec(main, "UPDATE " + schema + ".factory_external_integrations SET push_token_sha256 = '" + marker
                + "' WHERE factory_id = '" + FA + "'");
        assertThat(query("SELECT push_token_sha256 FROM " + schema + ".factory_external_integrations"
                + " WHERE factory_id = '" + FA + "'")).containsExactly(marker);
        // ... and refuses the old r+32 marker, which is why the gate refused before.
        String oldMarker = "r" + marker.substring(0, 32);
        assertThatThrownBy(() -> exec(main, "UPDATE " + schema + ".factory_external_integrations SET push_token_sha256 = '"
                + oldMarker + "' WHERE factory_id = '" + FA + "'")).hasMessageContaining("ck_fei_token_hex");

        String table = schema + ".factory_external_integrations";
        String refused = "敏感列参与 CHECK 约束，无法证明脱敏后仍满足: factory_external_integrations.push_token_sha256";
        // Regex shape mutated to {32} (NULL rows so the constraint can be added VALID).
        assertBackupRefused(refused, "UPDATE " + table + " SET push_token_sha256 = NULL;"
                + "ALTER TABLE " + table + " DROP CONSTRAINT ck_fei_token_hex;"
                + "ALTER TABLE " + table + " ADD CONSTRAINT ck_fei_token_hex CHECK"
                + " (push_token_sha256 IS NULL OR push_token_sha256 ~ '^[0-9a-f]{32}$')");
        // Extra condition on the accepted shape.
        assertBackupRefused(refused, "ALTER TABLE " + table + " DROP CONSTRAINT ck_fei_token_hex;"
                + "UPDATE " + table + " SET push_token_sha256 = '" + ownHash + "' WHERE factory_id = '" + FA + "';"
                + "ALTER TABLE " + table + " ADD CONSTRAINT ck_fei_token_hex CHECK"
                + " (push_token_sha256 IS NULL OR (push_token_sha256 ~ '^[0-9a-f]{64}$' AND length(push_token_sha256) = 64))");
        // Real shape restored but an unrelated CHECK also covers the sensitive column.
        assertBackupRefused(refused, "ALTER TABLE " + table + " DROP CONSTRAINT ck_fei_token_hex;"
                + "ALTER TABLE " + table + " ADD CONSTRAINT ck_fei_token_hex CHECK"
                + " (push_token_sha256 IS NULL OR push_token_sha256 ~ '^[0-9a-f]{64}$');"
                + "ALTER TABLE " + table + " ADD CONSTRAINT ck_fei_token_len CHECK (length(push_token_sha256) = 64)");
        // Positive control: dropping the unrelated CHECK makes the same table back up again.
        exec(main, "ALTER TABLE " + table + " DROP CONSTRAINT ck_fei_token_len");
        Run again = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(again.status()).as("backup error: %s", again.errorMessage()).isEqualTo(RunStatus.SUCCEEDED);
    }

    private void assertBackupRefused(String message, String sql) throws Exception {
        exec(main, sql);
        Run run = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(run.status()).as("refused after: %s", sql).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorMessage()).contains(message);
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void f006BackupPreservesTypedValuesAndReportsForeignKeyDependenciesWithoutLeakingSecrets(CapturedOutput logs)
            throws Exception {
        String factory = f006FixtureId();
        exec(main, """
                INSERT INTO factories(id, name) VALUES ('%1$s', 'F006 fixture');
                INSERT INTO users (id, factory_id, username, password_hash) VALUES (4, '%1$s', 'fixture', 'fixture-user-secret');
                INSERT INTO sales_orders (id, factory_id, created_by) VALUES (40, '%1$s', 4);
                CREATE TABLE factory_templates(id bigint PRIMARY KEY, base_config text);
                INSERT INTO factory_templates VALUES (101, 'shared-template-body');
                CREATE TABLE factory_configurations(id bigint PRIMARY KEY, factory_id varchar(64) NOT NULL,
                    template_id bigint REFERENCES factory_templates(id));
                INSERT INTO factory_configurations VALUES (201, '%1$s', 101), (202, 'TBK_B', 101);
                CREATE TABLE digital_crew_work_items(id bigint PRIMARY KEY, factory_id varchar(64) NOT NULL,
                    preview_token_id bigint, refresh_token text);
                INSERT INTO digital_crew_work_items VALUES (301, '%1$s', 9007199254740993, 'fixture-crew-secret');
                CREATE TABLE factory_external_integrations(id bigint PRIMARY KEY, factory_id varchar(64) NOT NULL,
                    push_token_issued_at timestamp, push_token_expires_at timestamptz, push_token text);
                INSERT INTO factory_external_integrations VALUES (501, '%1$s', '2026-11-28 01:20:00', '2026-11-29 01:20:00+00', 'fixture-push-secret');
                """.formatted(factory));
        exec(smartbi, "SET search_path = " + schema + ";" + """
                CREATE TABLE external_benchmark_source(source_code varchar(80) PRIMARY KEY, requires_api_key boolean NOT NULL,
                    CHECK (requires_api_key IN (true, false)));
                INSERT INTO external_benchmark_source VALUES ('fixture-source', true);
                CREATE TABLE external_benchmark_observation(id bigint PRIMARY KEY, factory_id varchar(64) NOT NULL,
                    source_code varchar(80) NOT NULL REFERENCES external_benchmark_source(source_code), api_key text);
                ALTER TABLE external_benchmark_observation ENABLE ROW LEVEL SECURITY;
                ALTER TABLE external_benchmark_observation FORCE ROW LEVEL SECURITY;
                CREATE POLICY own_observation ON external_benchmark_observation
                    USING (factory_id = current_setting('app.factory_id', true));
                INSERT INTO external_benchmark_observation
                    VALUES (401, '%1$s', 'fixture-source', 'fixture-source-secret');
                """.formatted(factory));
        enable(factory);
        Run run = service.backup(factory, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(run.status()).as("backup error: %s", run.errorMessage()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.errorMessage()).isNull();
        assertThat(plainLogs(logs)).containsPattern("(?m)^[^\r\n]*\\bINFO\\b[^\r\n]*TENANT_BACKUP_SHARED_PARENT_REQUIRED")
                .doesNotContainPattern("(?m)^[^\r\n]*\\bERROR\\b[^\r\n]*TENANT_BACKUP_SHARED_PARENT_REQUIRED")
                .doesNotContain(TenantBackupService.ALERT_MARKER);
        assertThat(query("SELECT summary::text FROM public.factory_data_requests WHERE id=" + run.exportRequestId()))
                .singleElement().satisfies(summary -> assertThat(summary).contains("MISSING_FOREIGN_KEY_DEPENDENCIES"));
        assertThat(store.objects).containsOnlyKeys(run.objectKey());
        Map<String, String> files = unzip(XorEncryptor.decrypt(store.objects.get(run.objectKey())));
        ObjectMapper json = new ObjectMapper();
        assertThat(files).containsKeys("cretas/json/factory_configurations.json", "cretas/json/users.json");
        JsonNode config = json.readTree(files.get("cretas/json/factory_configurations.json"));
        assertThat(config).hasSize(1);
        assertThat(config.get(0).path("id").longValue()).isEqualTo(201);
        JsonNode user = json.readTree(files.get("cretas/json/users.json")).get(0);
        assertThat(user.path("id").longValue()).isEqualTo(4);
        assertThat(json.readTree(files.get("cretas/json/sales_orders.json")).get(0).path("created_by").longValue())
                .isEqualTo(user.path("id").longValue());
        JsonNode crew = json.readTree(files.get("cretas/json/digital_crew_work_items.json")).get(0);
        assertThat(crew.path("preview_token_id").longValue()).isEqualTo(9007199254740993L);
        assertThat(crew.path("refresh_token").asText()).matches("r[0-9a-f]{32}");
        JsonNode integration = json.readTree(files.get("cretas/json/factory_external_integrations.json")).get(0);
        assertThat(integration.path("push_token_issued_at").asText()).contains("2026-11-28");
        assertThat(integration.path("push_token_expires_at").asText()).contains("2026-11-29");
        assertThat(integration.path("push_token").asText()).matches("r[0-9a-f]{32}");
        JsonNode observation = json.readTree(files.get("smartbi/json/external_benchmark_observation.json")).get(0);
        assertThat(observation.path("api_key").asText()).matches("r[0-9a-f]{32}");
        assertThat(files).doesNotContainKeys("cretas/json/factory_templates.json",
                "smartbi/json/external_benchmark_source.json");
        assertThat(String.join("\n", files.values())).doesNotContain(
                "shared-template-body", "fixture-crew-secret", "fixture-source-secret", "fixture-user-secret", "fixture-push-secret", "TBK_B");
        JsonNode manifest = json.readTree(files.get("manifest.json"));
        assertThat(manifest.path("factoryId").asText()).isEqualTo(factory);
        assertThat(manifest.path("databases")).hasSize(2).allSatisfy(database ->
                assertThat(database.path("restoreStatus").asText()).isEqualTo("MISSING_FOREIGN_KEY_DEPENDENCIES"));
        assertMissingDependency(json.readTree(files.get("cretas/metadata/schema.json")), factory, "factory_templates");
        assertMissingDependency(json.readTree(files.get("smartbi/metadata/schema.json")), factory, "external_benchmark_source");
    }

    @Test
    void otherFactoryRowsCreatedByOwnUserFailBeforeUpload() throws Exception {
        exec(main, "CREATE TABLE xt_customers(id bigint PRIMARY KEY, factory_id varchar(64) NOT NULL, "
                + "created_by bigint REFERENCES users(id)); "
                + "INSERT INTO xt_customers VALUES (1, '" + FB + "', 1)");
        enable(FA);
        Run run = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorMessage()).contains("OTHER_TENANT", "xt_customers", "users");
        assertThat(store.objects).isEmpty();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unregisteredExternalForeignKeyFailsBackupBeforeUpload(CapturedOutput logs) throws Exception {
        exec(main, """
                CREATE TABLE unregistered_backup_parent(id bigint PRIMARY KEY);
                INSERT INTO unregistered_backup_parent VALUES (17);
                ALTER TABLE sales_orders ADD COLUMN global_parent_id bigint REFERENCES unregistered_backup_parent(id);
                UPDATE sales_orders SET global_parent_id=17 WHERE id=10;
                """);
        enable(FA);

        Run run = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);

        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.errorMessage()).contains("unregistered_backup_parent", "REQUIRES_COMPATIBLE_DESTINATION_BASELINE");
        assertThat(run.objectKey()).isNull();
        assertThat(store.objects).isEmpty();
        assertThat(query("SELECT status FROM public.factory_data_requests WHERE id=" + run.exportRequestId()))
                .containsExactly("FAILED");
        assertThat(plainLogs(logs)).containsPattern("(?m)^[^\r\n]*\\bERROR\\b[^\r\n]*" + TenantBackupService.ALERT_MARKER)
                .doesNotContain("TENANT_BACKUP_SHARED_PARENT_REQUIRED");
    }

    private static String plainLogs(CapturedOutput logs) {
        return logs.getOut().replaceAll("\u001B\\[[0-9;]*m", "");
    }

    private String f006FixtureId() {
        return "F006_FIXTURE_" + schema;
    }

    private static void assertMissingDependency(JsonNode schema, String factory, String parent) {
        assertThat(schema.path("dependencyTables")).anySatisfy(table -> assertThat(table.asText()).isEqualTo(parent));
        assertThat(schema.path("externalReferences")).singleElement().satisfies(reference -> {
            assertThat(reference.path("referencedTable").asText()).isEqualTo(parent);
            assertThat(reference.path("action").asText()).isEqualTo("DEPENDENCY_ROWS_NOT_INCLUDED");
            assertThat(reference.path("factoryId").asText()).isEqualTo(factory);
            assertThat(reference.path("referencingRows").longValue()).isEqualTo(1);
        });
    }

    @Test
    void tickEnablesOnlyNewFactoriesAndBacksUpEachEnabledOneIntoItsOwnFolderEncrypted() throws Exception {
        // FB 由平台先关掉: 自动开通不能覆盖平台的决定
        service.updatePlan(platform(OTHER_ADMIN), FB, new TenantBackupService.PlanRequest(false, Frequency.DAILY, 7,
                false, KeyHolder.PLATFORM, null, "合同未签"));

        TenantBackupService.TickResult r = service.tick();

        assertThat(r.defaultPlansAdded()).isEqualTo(1);   // 只有 FA; FB 已有套餐, FOLD 是旧厂
        assertThat(repo.findPlan(FA)).get().satisfies(p -> {
            assertThat(p.enabled()).isTrue();
            assertThat(p.frequency()).isEqualTo(Frequency.DAILY);
            assertThat(p.retentionDays()).isEqualTo(7);
            assertThat(p.source()).isEqualTo(TenantBackupRepository.Source.AUTO_NEW_FACTORY);
        });
        assertThat(repo.findPlan(FB)).get().satisfies(p -> assertThat(p.enabled()).isFalse());
        assertThat(repo.findPlan(FOLD)).isEmpty();
        assertThat(r.ran()).isEqualTo(1);
        assertThat(r.succeeded()).isEqualTo(1);

        Run run = repo.listRuns(FA, 10).get(0);
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(run.triggerSource()).isEqualTo(TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(run.actorId()).isEqualTo(SCHEDULER_ADMIN);
        assertThat(run.attachmentsMode()).isEqualTo("INDEX_ONLY");
        assertThat(run.objectKey()).startsWith("tenants/" + FA + "/" + FA + "_").endsWith(".zip.age");
        assertThat(store.objects.keySet()).containsExactly(run.objectKey());
        byte[] stored = store.objects.get(run.objectKey());
        assertThat(run.encryptedBytes()).isEqualTo(stored.length);
        assertThat(run.encryptedSha256()).isEqualTo(sha256(stored));
        // 上传的必须是加密件: 文件头是 age 的, 正文里搜不到明文
        assertThat(new String(stored, 0, BackupEncryptor.AGE_HEADER.length(), StandardCharsets.US_ASCII))
                .isEqualTo(BackupEncryptor.AGE_HEADER);
        assertThat(new String(stored, StandardCharsets.ISO_8859_1)).doesNotContain("manifest.json");
        assertThat(encryptor.recipients).containsExactly(PLATFORM_KEY);

        Map<String, String> zip = unzip(XorEncryptor.decrypt(stored));
        assertThat(run.packageBytes()).isEqualTo(XorEncryptor.decrypt(stored).length);
        assertThat(zip).containsKey("manifest.json");
        assertThat(zip.get("manifest.json").replaceAll("\\s", "")).contains("\"factoryId\":\"" + FA + "\"");
        String all = String.join("\n", zip.values());
        assertThat(all).contains("A-ORDER-NOTE").doesNotContain("B-ORDER-NOTE").doesNotContain("OLD-NOTE")
                .doesNotContain("HASH-A");   // 凭证列由导出抹掉

        // 导出回执能区分是定时任务触发的 (口径 Q7 ③)
        assertThat(query("SELECT trigger_source || '|' || actor_id || '|' || status FROM public.factory_data_requests "
                + "WHERE id = " + run.exportRequestId()))
                .containsExactly(TenantBackupService.SCHEDULER_TRIGGER + "|" + SCHEDULER_ADMIN + "|SUCCEEDED");
        // 阴性对照: 关掉的 FB、没有套餐的 FOLD 没有被导出, 也没有执行记录
        assertThat(query("SELECT factory_id FROM public.factory_data_requests WHERE factory_id IN ('" + FB + "','" + FOLD + "')"))
                .isEmpty();
        assertThat(repo.listRuns(FB, 10)).isEmpty();
        assertThat(repo.listRuns(FOLD, 10)).isEmpty();

        // 当天再跑一轮: 不到期, 不再备份
        TenantBackupService.TickResult again = service.tick();
        assertThat(again.ran()).isZero();
        assertThat(store.objects).hasSize(1);
        assertThat(service.overview()).filteredOn(f -> f.factoryId().equals(FA)).singleElement()
                .satisfies(f -> assertThat(f.health()).isEqualTo(TenantBackupService.Health.OK));
    }

    @Test
    void factoryWithoutAnEnabledPlanIsSkippedAndNothingIsExported() {
        Run r = service.backup(FOLD, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);

        assertThat(r.status()).isEqualTo(RunStatus.SKIPPED);
        assertThat(r.errorMessage()).contains("未开通");
        assertThat(query("SELECT id FROM public.factory_data_requests WHERE factory_id = '" + FOLD + "'")).isEmpty();
        assertThat(store.objects).isEmpty();
    }

    @Test
    void factoryWhosePlanIsSwitchedOffIsSkippedAndNothingIsExported() {
        service.updatePlan(platform(OTHER_ADMIN), FB, new TenantBackupService.PlanRequest(false, Frequency.DAILY, 30,
                false, KeyHolder.PLATFORM, null, "合同到期"));

        Run r = service.backup(FB, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);

        assertThat(r.status()).isEqualTo(RunStatus.SKIPPED);
        assertThat(query("SELECT id FROM public.factory_data_requests WHERE factory_id = '" + FB + "'")).isEmpty();
        assertThat(store.objects).isEmpty();
    }

    @Test
    void uploadSizeMismatchIsRecordedAsFailureAndShownAsLastFailed() throws Exception {
        enable(FA);
        store.reportWrongSize = true;

        Run r = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);

        assertThat(r.status()).isEqualTo(RunStatus.FAILED);
        assertThat(r.errorMessage()).contains("大小不一致");
        assertThat(r.objectKey()).isNull();
        assertThat(service.overview()).filteredOn(f -> f.factoryId().equals(FA)).singleElement()
                .satisfies(f -> assertThat(f.health()).isEqualTo(TenantBackupService.Health.LAST_FAILED));
        assertThat(Files.list(tmp.resolve("work")).toList()).isEmpty();   // 临时加密件已删
    }

    @Test
    void missingPlatformKeyRefusesToUploadPlaintext() throws Exception {
        enable(FA);
        Files.writeString(tmp.resolve("age-recipient.txt"), "# no key here\n");

        Run r = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);

        assertThat(r.status()).isEqualTo(RunStatus.FAILED);
        assertThat(r.errorMessage()).contains("拒绝上传明文");
        assertThat(store.objects).isEmpty();
    }

    @Test
    void customerKeyIsUsedWhenTheFactoryHoldsItsOwnKey() throws Exception {
        String customerKey = "age1" + "p".repeat(58);
        service.updatePlan(platform(OTHER_ADMIN), FA, new TenantBackupService.PlanRequest(true, Frequency.WEEKLY, 30,
                false, KeyHolder.CUSTOMER, customerKey, "合同 C-001"));

        Run r = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);

        assertThat(r.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(r.keyHolder()).isEqualTo("CUSTOMER");
        assertThat(encryptor.recipients).containsExactly(customerKey);
        assertThat(service.downloadable(FA, r.id()).objectKey()).isEqualTo(r.objectKey());
        // 别的工厂拿这个编号下载: 404
        assertThatThrownBy(() -> service.downloadable(FB, r.id())).isInstanceOf(BusinessException.class);
    }

    @Test
    void platformKeyBackupsCannotBeDownloadedByTheFactory() throws Exception {
        enable(FA);
        Run r = service.backup(FA, service.schedulerActor(), TenantBackupService.SCHEDULER_TRIGGER);
        assertThat(r.status()).isEqualTo(RunStatus.SUCCEEDED);

        assertThatThrownBy(() -> service.downloadable(FA, r.id()))
                .isInstanceOf(BusinessException.class).hasMessageContaining("平台钥匙");
    }

    @Test
    void purgeDeletesOnlyExpiredCopiesInEachFactorysOwnFolderAndAlwaysKeepsTheNewest() throws Exception {
        enable(FA);   // 每天 × 7 天
        service.updatePlan(platform(OTHER_ADMIN), FB, new TenantBackupService.PlanRequest(false, Frequency.DAILY, 7,
                false, KeyHolder.PLATFORM, null, "暂停"));
        LocalDateTime now = LocalDateTime.now();
        String a10 = put(FA, now.minusDays(10)), a8 = put(FA, now.minusDays(8)), a1 = put(FA, now.minusDays(1));
        String b30 = put(FB, now.minusDays(30)), b20 = put(FB, now.minusDays(20));   // 全过期: 留最新一份
        String old = put(FOLD, now.minusDays(400));                                   // 没有套餐: 不动
        String gone1 = put(FGONE, now.minusDays(1)), gone2 = put(FGONE, now.minusDays(2)); // 工厂已删除: 全删
        String odd = "tenants/" + FA + "/notes.txt";                                  // 解析不出时间: 不动
        store.objects.put(odd, new byte[]{1});

        TenantBackupService.PurgeResult r = service.purgeExpired();

        assertThat(store.objects.keySet()).containsExactlyInAnyOrder(a1, b20, old, odd);
        assertThat(r.deleted()).isEqualTo(3);                       // a10, a8, b30
        assertThat(r.deletedOfRemovedFactories()).isEqualTo(2);     // gone1, gone2
        assertThat(r.errors()).isEmpty();
        assertThat(List.of(a10, a8, b30, gone1, gone2)).noneMatch(store.objects::containsKey);
    }

    @Test
    void planChangesAreValidatedAndEveryChangeIsRecordedWithBeforeAndAfter() {
        AuthenticatedActor admin = platform(OTHER_ADMIN);
        assertThatThrownBy(() -> service.updatePlan(admin, FA, new TenantBackupService.PlanRequest(true,
                Frequency.DAILY, 8, false, KeyHolder.PLATFORM, null, "x"))).hasMessageContaining("保留期");
        assertThatThrownBy(() -> service.updatePlan(admin, FA, new TenantBackupService.PlanRequest(true,
                Frequency.DAILY, 7, false, KeyHolder.CUSTOMER, "not-a-key", "x"))).hasMessageContaining("age 公钥");
        assertThatThrownBy(() -> service.updatePlan(admin, FA, new TenantBackupService.PlanRequest(true,
                Frequency.DAILY, 7, false, KeyHolder.PLATFORM, null, " "))).hasMessageContaining("原因");
        AuthenticatedActor factoryUser = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, FA,
                "factory_super_admin");
        assertThatThrownBy(() -> service.updatePlan(factoryUser, FA, new TenantBackupService.PlanRequest(true,
                Frequency.DAILY, 7, false, KeyHolder.PLATFORM, null, "x"))).hasMessageContaining("只有平台");
        assertThat(repo.listChanges(FA, 10)).isEmpty();

        service.updatePlan(admin, FA, new TenantBackupService.PlanRequest(true, Frequency.DAILY, 7, false,
                KeyHolder.PLATFORM, null, "合同 A-1"));
        service.updatePlan(admin, FA, new TenantBackupService.PlanRequest(true, Frequency.MONTHLY, 365, true,
                KeyHolder.PLATFORM, null, "合同 A-2 升级"));

        List<TenantBackupRepository.PlanChange> changes = repo.listChanges(FA, 10);
        assertThat(changes).hasSize(2);
        assertThat(changes.get(0).reason()).isEqualTo("合同 A-2 升级");
        assertThat(changes.get(0).actorId()).isEqualTo(OTHER_ADMIN);
        assertThat(changes.get(0).beforePlan()).contains("\"retentionDays\": 7");
        assertThat(changes.get(0).afterPlan()).contains("\"retentionDays\": 365").contains("\"includeAttachments\": true");
        assertThat(changes.get(1).beforePlan()).isNull();
    }

    @Test
    void schedulerIdentityMustBeAnActiveAdminOnTheExportAllowList() throws Exception {
        FactoryDataService data = FactoryDataServiceFixture.create(main, smartbi, Set.of(SCHEDULER_ADMIN), schema);
        TenantBackupService notListed = new TenantBackupService(repo, data, store, encryptor, Clock.systemDefaultZone(),
                String.valueOf(OTHER_ADMIN), tmp.resolve("age-recipient.txt"), tmp, LocalDateTime.now());
        assertThatThrownBy(notListed::tick).isInstanceOf(BusinessException.class);
        TenantBackupService unset = new TenantBackupService(repo, data, store, encryptor, Clock.systemDefaultZone(),
                "", tmp.resolve("age-recipient.txt"), tmp, LocalDateTime.now());
        assertThatThrownBy(unset::tick).hasMessageContaining("scheduler-admin-id");
        exec(main, "UPDATE platform_admins SET status = 'disabled' WHERE id = " + SCHEDULER_ADMIN);
        assertThatThrownBy(service::tick).hasMessageContaining("不存在或未启用");
        // 三种都在动手之前失败: 没有任何执行记录、没有补默认套餐
        assertThat(repo.listPlans()).isEmpty();
        assertThat(repo.listRuns(FA, 10)).isEmpty();
    }

    @Test
    void migrationRejectsRetentionOutsideTheOfferedTiersAndCustomerKeyWithoutAKey() {
        assertThatThrownBy(() -> exec(main, "INSERT INTO tenant_backup_plans (factory_id, enabled, frequency, "
                + "retention_days, key_holder, source, created_at, updated_at) VALUES ('X', true, 'DAILY', 8, 'PLATFORM', "
                + "'PLATFORM', now(), now())")).isInstanceOf(SQLException.class).hasMessageContaining("retention");
        assertThatThrownBy(() -> exec(main, "INSERT INTO tenant_backup_plans (factory_id, enabled, frequency, "
                + "retention_days, key_holder, source, created_at, updated_at) VALUES ('X', true, 'DAILY', 7, 'CUSTOMER', "
                + "'PLATFORM', now(), now())")).isInstanceOf(SQLException.class).hasMessageContaining("customer_key");
    }

    // ---------------------------------------------------------------- helpers

    private void runSequenceGrantScript(boolean rollback) throws Exception {
        Path script = Path.of("..", "..", "..", "scripts", "ops", "smartbi-backup-sequence-reader.sql");
        List<String> command = new ArrayList<>(List.of("psql", "-X", "-w",
                "-h", smartbi.getServerNames()[0], "-p", String.valueOf(smartbi.getPortNumbers()[0]),
                "-U", smartbi.getUser(), "-d", smartbiDb,
                "-v", "expected_db=" + smartbiDb, "-v", "schema=" + schema,
                "-v", "backup_login=" + smartbiLogin, "-v", "reader=" + sequenceReader,
                "-v", "owners=" + smartbi.getUser(), "-f", script.toString()));
        if (rollback) command.addAll(List.of("-v", "rollback=1"));
        Path log = tmp.resolve(rollback ? "revoke.log" : "grant.log");
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("PGPASSWORD", smartbi.getPassword());
        Process process = builder.start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("psql script finished").isTrue();
            assertThat(process.exitValue()).as("psql script output: %s", Files.readString(log)).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private void assertSequencePrivileges(DataSource login, String sequence, boolean select, boolean usage)
            throws SQLException {
        try (Connection c = login.getConnection(); PreparedStatement st = c.prepareStatement("""
                SELECT has_sequence_privilege(?, 'SELECT'), has_sequence_privilege(?, 'USAGE'),
                    has_sequence_privilege(?, 'UPDATE')
                """)) {
            for (int i = 1; i <= 3; i++) st.setString(i, schema + "." + sequence);
            try (ResultSet rs = st.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getBoolean(1)).as("%s SELECT", sequence).isEqualTo(select);
                assertThat(rs.getBoolean(2)).as("%s USAGE", sequence).isEqualTo(usage);
                assertThat(rs.getBoolean(3)).as("%s UPDATE", sequence).isFalse();
            }
        }
    }

    private Map<String, String> backupFiles(Run run) throws IOException {
        return unzip(XorEncryptor.decrypt(store.objects.get(run.objectKey())));
    }

    private static JsonNode smartbiSequences(Map<String, String> files) throws IOException {
        return new ObjectMapper().readTree(files.get("smartbi/metadata/schema.json")).path("sequences");
    }

    private void enable(String factoryId) {
        service.updatePlan(platform(OTHER_ADMIN), factoryId, new TenantBackupService.PlanRequest(true, Frequency.DAILY,
                7, false, KeyHolder.PLATFORM, null, "测试开通"));
    }

    private String put(String factoryId, LocalDateTime at) {
        String key = "tenants/" + factoryId + "/" + factoryId + "_" + TenantBackupService.STAMP.format(at) + ".zip.age";
        store.objects.put(key, new byte[]{1, 2, 3});
        return key;
    }

    private static AuthenticatedActor platform(long id) {
        return new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, id, null, "super_admin");
    }

    private List<String> query(String sql) {
        try (Connection c = main.getConnection(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            List<String> out = new ArrayList<>();
            while (rs.next()) out.add(rs.getString(1));
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> unzip(byte[] zip) throws IOException {
        Map<String, String> out = new TreeMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = in.getNextEntry()) != null) {
                out.put(e.getName(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static String sha256(byte[] b) throws Exception {
        return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(b));
    }

    private static String url() { return System.getenv("CRETAS_WORKFLOW_PG_URL"); }

    private static PGSimpleDataSource ds(String url) {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(url);
        ds.setUser(System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        ds.setPassword(System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        return ds;
    }

    private static void exec(DataSource ds, String sql) throws SQLException {
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            c.setAutoCommit(true);
            st.execute(sql);
        }
    }

    /** 内存对象存储; {@code reportWrongSize} 模拟「上传后回读大小对不上」。 */
    static final class FakeStore implements TenantBackupStore {
        final Map<String, byte[]> objects = new LinkedHashMap<>();
        boolean reportWrongSize;

        @Override public long put(Path file, String key) throws IOException {
            byte[] b = Files.readAllBytes(file);
            objects.put(key, b);
            return reportWrongSize ? b.length - 1 : b.length;
        }

        @Override public List<StoredBackup> list(String prefix) {
            return objects.entrySet().stream().filter(e -> e.getKey().startsWith(prefix))
                    .map(e -> new StoredBackup(e.getKey(), e.getValue().length)).toList();
        }

        @Override public List<String> listChildren(String prefix) {
            return objects.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length())).filter(k -> k.contains("/"))
                    .map(k -> k.substring(0, k.indexOf('/'))).distinct().toList();
        }

        @Override public void delete(List<String> keys) {
            for (String k : keys) if (objects.remove(k) == null) throw new IllegalStateException("no such object " + k);
        }

        @Override public void copyTo(String key, OutputStream out) throws IOException {
            out.write(objects.get(key));
        }
    }

    /** 写 age 文件头 + 逐字节异或的正文; 记下用过的公钥。 */
    static final class XorEncryptor implements BackupEncryptor {
        final List<String> recipients = new ArrayList<>();

        @Override public void encrypt(String recipient, Writer writer, Path target) throws IOException {
            if (!BackupEncryptor.validRecipient(recipient)) throw new IOException("bad recipient");
            recipients.add(recipient);
            ByteArrayOutputStream plain = new ByteArrayOutputStream();
            writer.writeTo(plain);
            byte[] p = plain.toByteArray();
            byte[] header = (AGE_HEADER + "\n").getBytes(StandardCharsets.US_ASCII);
            byte[] out = new byte[header.length + p.length];
            System.arraycopy(header, 0, out, 0, header.length);
            for (int i = 0; i < p.length; i++) out[header.length + i] = (byte) (p[i] ^ 0x5A);
            Files.write(target, out);
        }

        static byte[] decrypt(byte[] enc) {
            int skip = AGE_HEADER.length() + 1;
            byte[] p = new byte[enc.length - skip];
            for (int i = 0; i < p.length; i++) p[i] = (byte) (enc[skip + i] ^ 0x5A);
            return p;
        }
    }
}
