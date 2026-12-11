package com.cretas.aims.service.importrecon;

import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.config.datasource.SmartBIPostgresDataSourceConfig;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.controller.ImportReconController;
import com.cretas.aims.controller.SmartBIUploadController;
import com.cretas.aims.dto.smartbi.ExcelParseResponse;
import com.cretas.aims.dto.smartbi.SheetConfig;
import com.cretas.aims.dto.smartbi.SheetInfo;
import com.cretas.aims.dto.smartbi.SheetUploadResult;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.config.aiconfig.ImportReconToleranceConfig;
import com.cretas.aims.service.smartbi.SmartBIUploadFlowService;
import com.cretas.aims.service.smartbi.ChartTemplateService;
import com.cretas.aims.service.smartbi.DynamicDataPersistenceService;
import com.cretas.aims.service.smartbi.ExcelDataPersistenceService;
import com.cretas.aims.service.smartbi.impl.ExcelDynamicParserServiceImpl;
import com.cretas.aims.service.smartbi.impl.SmartBIFileStorageService;
import com.cretas.aims.service.smartbi.impl.SmartBIUploadFlowServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.cretas.aims.service.importrecon.ImportReconEngine.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ImportReconPostgresContractTest {
    private static final String FACTORY = "F_RECON";
    private static final String DATE = "2026-10-13";
    private JdbcTemplate root;
    private JdbcTemplate primary;
    private JdbcTemplate smart;
    private String coreSchema;
    private String smartSchema;
    private String smartRole;
    private ImportReconStore store;
    private ImportReconCapture capture;

    @BeforeEach
    void createSchemas() {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String suffix = UUID.randomUUID().toString().replace("-", "");
        coreSchema = "recon_core_" + suffix;
        smartSchema = "recon_smart_" + suffix;
        root = new JdbcTemplate(source(url));
        root.execute("CREATE SCHEMA " + coreSchema);
        root.execute("CREATE SCHEMA " + smartSchema);
        var coreSource = source(url + "?currentSchema=" + coreSchema);
        var smartSource = source(url + "?currentSchema=" + smartSchema);
        primary = new JdbcTemplate(coreSource);
        smart = new JdbcTemplate(smartSource);
        new ResourceDatabasePopulator(new ClassPathResource("db/flyway/V20261127_61__import_reconciliation.sql"),
                new ClassPathResource("db/flyway/V20261130_50__import_recon_recorded_sources.sql"))
                .execute(coreSource);
        primary.execute("""
                CREATE TABLE product_types (factory_id text, code text, unit text,
                  level1_unit text, box_conversion_coefficient numeric, deleted_at timestamp)
                """);
        primary.execute("""
                CREATE TABLE factory_settings (factory_id text PRIMARY KEY, production_settings text, deleted_at timestamp)
                """);
        smart.execute("""
                CREATE TABLE smart_bi_pg_excel_uploads (id bigint PRIMARY KEY, factory_id text, sheet_name text,
                  upload_status text, row_count integer, context_info jsonb, detected_table_type text)
                """);
        smart.execute("""
                CREATE TABLE smart_bi_dynamic_data (upload_id bigint, factory_id text, row_index integer, row_data jsonb)
                """);
        store = new ImportReconStore(coreSource, new ObjectMapper().findAndRegisterModules());
        ImportReconRows reader = new ImportReconRows(smartSource);
        ReflectionTestUtils.setField(store, "liveRows", reader);
        capture = new ImportReconCapture(store, reader);
    }

    private DriverManagerDataSource source(String url) {
        return new DriverManagerDataSource(url, System.getenv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv("CRETAS_WORKFLOW_PG_PASSWORD"));
    }

    @AfterEach
    void removeSchemas() {
        if (root == null) return;
        root.execute("DROP SCHEMA IF EXISTS " + smartSchema + " CASCADE");
        root.execute("DROP SCHEMA IF EXISTS " + coreSchema + " CASCADE");
        if (smartRole != null) root.execute("DROP ROLE IF EXISTS " + smartRole);
    }

    private HikariDataSource scopedSmartBi() {
        smartRole = "b655_" + smartSchema;
        root.execute("CREATE ROLE " + smartRole + " LOGIN NOSUPERUSER NOBYPASSRLS");
        root.execute("GRANT USAGE ON SCHEMA " + smartSchema + " TO " + smartRole);
        for (String table : List.of("smart_bi_pg_excel_uploads", "smart_bi_dynamic_data")) {
            smart.execute("ALTER TABLE " + table + " ENABLE ROW LEVEL SECURITY");
            smart.execute("ALTER TABLE " + table + " FORCE ROW LEVEL SECURITY");
            smart.execute("CREATE POLICY factory_scope ON " + table
                    + " USING (factory_id = current_setting('app.factory_id', true))"
                    + " WITH CHECK (factory_id = current_setting('app.factory_id', true))");
            smart.execute("GRANT SELECT, INSERT ON " + table + " TO " + smartRole);
        }
        var config = new SmartBIPostgresDataSourceConfig();
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        ReflectionTestUtils.setField(config, "jdbcUrl", url + "?currentSchema=" + smartSchema);
        ReflectionTestUtils.setField(config, "username", smartRole);
        ReflectionTestUtils.setField(config, "password", "");
        ReflectionTestUtils.setField(config, "driverClassName", "org.postgresql.Driver");
        ReflectionTestUtils.setField(config, "maxPoolSize", 2);
        ReflectionTestUtils.setField(config, "connectionTimeout", 5000L);
        return (HikariDataSource) config.smartbiPostgresDataSource();
    }

    @Test
    void schedulerReadsUploadAndRowsAsQueuedFactory() {
        profiles();
        rows(1, DATE, false, Map.of("24010", 2));
        rows(2, DATE, true, Map.of("24010", 5));
        upload("day.xlsx", "day bytes", sheet(DATE, "day", 1, 1L));
        upload("lot.xlsx", "lot bytes", sheet(DATE, "lot", 1, 2L));
        smart.update("INSERT INTO smart_bi_pg_excel_uploads VALUES (9, 'F_OTHER', ?,"
                + " 'COMPLETED', 1, '{\"reconHeaderSignature\":\"day\"}', 'PRODUCTION')", DATE);

        try (var source = scopedSmartBi()) {
            assertThat(new JdbcTemplate(source).queryForObject(
                    "SELECT count(*) FROM smart_bi_pg_excel_uploads", Integer.class)).isZero();
            new ImportReconCapture(store, new ImportReconRows(source)).poll();
            assertThat(summary().status()).isEqualTo("MEASURED");
            assertThat(summary().run().checkedDays()).isEqualTo(1);
            assertThat(summary().differences()).singleElement()
                    .satisfies(diff -> assertThat(diff.difference()).isEqualByComparingTo("-3"));
            assertThat(new JdbcTemplate(source).queryForObject(
                    "SELECT count(*) FROM smart_bi_pg_excel_uploads", Integer.class)).isZero();
        }
    }

    @Test
    void streamingUploadWritesBothSmartBiTablesUnderRequestFactory() throws Exception {
        try (var source = scopedSmartBi(); var workers = Executors.newSingleThreadExecutor()) {
            var parser = new ExcelDynamicParserServiceImpl(null);
            var python = mock(PythonSmartBIClient.class);
            when(python.isAvailable()).thenReturn(true);
            var config = new PythonSmartBIConfig();
            config.setEnabled(true);
            var mapper = new ObjectMapper();
            when(python.parseExcel(any(), eq(FACTORY), isNull(), eq(0), eq(0))).thenReturn(
                    mapper.readValue("""
                            {"success":true,"direction":"row","structure":{"headerRows":1,"dataStartRow":1}}
                            """, ExcelParseResponse.class));
            var dynamic = mock(DynamicDataPersistenceService.class);
            var jdbc = new JdbcTemplate(source);
            var tx = new TransactionTemplate(new JdbcTransactionManager(source));
            // The flow and its executor are real. Replace the mapping/storage collaborators
            // with a deterministic write of both upload entities through the production pool.
            when(dynamic.persistDynamic(eq(FACTORY), any(), eq("stream.xlsx"))).thenAnswer(call ->
                    tx.execute(status -> {
                        jdbc.update("INSERT INTO smart_bi_pg_excel_uploads VALUES"
                                + " (81, ?, ?, 'COMPLETED', 1, NULL, 'PRODUCTION')", FACTORY, DATE);
                        jdbc.update("INSERT INTO smart_bi_dynamic_data VALUES"
                                + " (81, ?, 0, '{\"qty\":2}')", FACTORY);
                        return DynamicDataPersistenceService.DynamicPersistenceResult.success(
                                81L, "PRODUCTION", 1, List.of());
                    }));
            var legacy = mock(ExcelDataPersistenceService.class);
            when(legacy.detectDataType(any())).thenReturn(ExcelDataPersistenceService.DataType.GENERAL);
            var flow = new SmartBIUploadFlowServiceImpl(parser, legacy, mock(ChartTemplateService.class),
                    null, null, null, null);
            ReflectionTestUtils.setField(flow, "pythonClient", python);
            ReflectionTestUtils.setField(flow, "pythonConfig", config);
            ReflectionTestUtils.setField(flow, "postgresEnabled", true);
            ReflectionTestUtils.setField(flow, "dynamicPersistenceService", dynamic);
            ReflectionTestUtils.setField(flow, "fileStorageService", mock(SmartBIFileStorageService.class));
            ReflectionTestUtils.setField(flow, "smartbiExecutor", workers);
            var controller = new SmartBIUploadController(parser, flow, python, config, mapper, null, null);
            var mvc = MockMvcBuilders.standaloneSetup(controller).build();
            var pending = mvc.perform(multipart("/api/mobile/{factory}/smart-bi/upload-batch-stream", FACTORY)
                    .file(workbook("stream.xlsx", new String[][]{{"code", "qty"}, {"24010", "2"}}))
                    .param("sheetConfigs", """
                            [{"sheetIndex":0,"headerRow":-1,"autoConfirm":true}]
                            """)
                    .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 4L, FACTORY,
                                    "factory_super_admin"))).andReturn();
            pending.getAsyncResult(TimeUnit.SECONDS.toMillis(15));
            var response = mvc.perform(asyncDispatch(pending)).andReturn().getResponse();
            assertThat(response.getContentAsString()).contains("\"successCount\":1");
            assertThat(smart.queryForObject(
                    "SELECT factory_id FROM smart_bi_pg_excel_uploads WHERE id = 81", String.class)).isEqualTo(FACTORY);
            assertThat(smart.queryForObject(
                    "SELECT row_data->>'qty' FROM smart_bi_dynamic_data WHERE upload_id = 81 AND factory_id = ?",
                    String.class, FACTORY)).isEqualTo("2");
        }
    }

    @Test
    void noProfileDoesNotReadWorkbookOrCreateWork() {
        capture.completed(FACTORY, "input.xlsx", () -> {
            throw new AssertionError("Unconfigured factory must not read uploads");
        }, () -> {
            throw new AssertionError("Unconfigured factory must not inspect sheets");
        }, List.of(), List.of());
        capture.poll();
        assertThat(summary().status()).isEqualTo("NOT_CONFIGURED");
        assertThat(primary.queryForObject("SELECT count(*) FROM import_recon_runs", Integer.class)).isZero();
        assertThat(primary.queryForObject("SELECT count(*) FROM import_recon_workbooks", Integer.class)).isZero();
    }

    @Test
    void completeDayRaisesDifferenceAndSameBytesDoNotDoubleIt() {
        profiles();
        rows(1, DATE, false, Map.of("24010", 0, "24001", 4));
        rows(2, DATE, true, Map.of("24010", 5, "24001", 4));
        upload("day.xlsx", "day bytes", sheet(DATE, "day", 2, 1L));
        upload("lot.xlsx", "lot bytes", sheet(DATE, "lot", 2, 2L));
        capture.poll();
        assertThat(summary().status()).isEqualTo("MEASURED");
        assertThat(summary().run().checkedDays()).isEqualTo(1);
        assertThat(summary().differences()).singleElement().satisfies(diff -> {
            assertThat(diff.code()).isEqualTo("24010");
            assertThat(diff.difference()).isEqualByComparingTo("-5");
            assertThat(diff.lot().lots()).containsExactly("261013");
        });

        rows(3, DATE, true, Map.of("24010", 5, "24001", 4));
        upload("lot-copy.xlsx", "lot bytes", sheet(DATE, "lot", 2, 3L));
        capture.poll();
        assertThat(summary().differences()).singleElement()
                .satisfies(diff -> assertThat(diff.difference()).isEqualByComparingTo("-5"));
        assertThat(primary.queryForObject("SELECT count(*) FROM import_recon_workbooks", Integer.class)).isEqualTo(2);
        assertThat(primary.queryForObject("SELECT count(*) FROM import_recon_diffs", Integer.class)).isEqualTo(1);
        assertThat(store.summary("F_OTHER", null, null, null).differences()).isEmpty();
    }

    @Test
    void configuredKilogramToleranceAppliesOnTheNextImportAndDoesNotRewriteClosedEvidence() {
        profiles();
        primary.update("UPDATE import_recon_source_profiles SET unit = 'KG' WHERE factory_id = ?", FACTORY);
        rows(1, DATE, false, Map.of("large", 30000, "small", 30, "edge", 30, "above", 30,
                "pct-above", 30000, "pct-edge", 30000));
        var lot = Map.of("large", "29973.40", "small", "29.995", "edge", "29.99", "above", "29.989999",
                "pct-above", "29969.99", "pct-edge", "29970");
        rows(2, DATE, true, lot);
        upload("day.xlsx", "day weights", sheet(DATE, "day", 6, 1L));
        upload("lot.xlsx", "lot weights", sheet(DATE, "lot", 6, 2L));
        capture.poll();
        assertThat(summary().tolerance()).isEqualTo(ImportReconTolerance.DEFAULT);
        assertThat(summary().run().checkedDays()).isEqualTo(1);
        assertThat(summary().differences()).extracting(Difference::code)
                .containsExactly("above", "large", "pct-above", "pct-edge");

        var percentage = new ImportReconTolerance(ImportReconTolerance.Mode.PERCENT, "0.1");
        primary.update("INSERT INTO factory_settings VALUES (?, ?, NULL)", FACTORY,
                ImportReconTolerance.write(null, percentage));
        assertThat(summary().differences()).hasSize(4);
        assertThat(store.summary("F_OTHER", null, null, null).tolerance()).isEqualTo(ImportReconTolerance.DEFAULT);

        rows(3, DATE, true, lot);
        upload("lot-copy.xlsx", "lot weights", sheet(DATE, "lot", 6, 3L));
        capture.poll();
        assertThat(summary().tolerance()).isEqualTo(percentage);
        assertThat(summary().differences()).extracting(Difference::code).containsExactly("pct-above");
        var closed = primary.queryForMap("""
                SELECT open, last_run_id, evidence::text FROM import_recon_diffs
                 WHERE factory_id = ? AND product_code = 'large'
                """, FACTORY);
        assertThat(closed).containsEntry("open", false);
        primary.update("UPDATE factory_settings SET production_settings = ? WHERE factory_id = ?",
                ImportReconTolerance.write(null, ImportReconTolerance.DEFAULT), FACTORY);
        capture.poll();
        assertThat(primary.queryForMap("""
                SELECT open, last_run_id, evidence::text FROM import_recon_diffs
                 WHERE factory_id = ? AND product_code = 'large'
                """, FACTORY)).isEqualTo(closed);
    }

    @Test
    void percentageDoesNotRelaxBoxCounts() {
        profiles();
        primary.update("INSERT INTO factory_settings VALUES (?, ?, NULL)", FACTORY, ImportReconTolerance.write(null,
                new ImportReconTolerance(ImportReconTolerance.Mode.PERCENT, "100")));
        rows(1, DATE, false, Map.of("box", 30));
        rows(2, DATE, true, Map.of("box", 29));
        upload("day.xlsx", "day boxes", sheet(DATE, "day", 1, 1L));
        upload("lot.xlsx", "lot boxes", sheet(DATE, "lot", 1, 2L));
        capture.poll();
        assertThat(summary().differences()).singleElement().satisfies(diff -> {
            assertThat(diff.unit()).isEqualTo(Unit.BOX);
            assertThat(diff.difference()).isEqualByComparingTo("1");
        });
    }

    @Test
    void missingSiblingBlocksOnlyItsKnownDate() {
        profiles();
        rows(1, DATE, false, Map.of("24010", 2));
        rows(2, DATE, true, Map.of("24010", 5));
        rows(3, "2026-10-14", false, Map.of("24010", 2));
        rows(4, "2026-10-14", true, Map.of("24010", 5));
        upload("day.xlsx", "day", sheet(DATE, "day", 1, 1L), sheet("2026-10-14", "day", 1, 3L),
                sheet("2026年10月13日", "day", 1, null));
        upload("lot.xlsx", "lot", sheet(DATE, "lot", 1, 2L), sheet("2026-10-14", "lot", 1, 4L));
        capture.poll();
        assertThat(summary().status()).isEqualTo("PARTIAL");
        assertThat(summary().run().checkedDays()).isEqualTo(1);
        assertThat(summary().run().unchecked()).contains(new Unchecked(LocalDate.parse(DATE),
                Role.OUTPUT_BY_DAY, Reason.INCOMPLETE_SOURCE));
        assertThat(summary().differences()).extracting(Difference::date).containsExactly(LocalDate.parse("2026-10-14"));
    }

    @Test
    void sameWorkbookCanBeReadAcrossSeparateSubmissions() {
        profiles();
        rows(1, DATE, false, Map.of("24010", 3));
        rows(2, "2026年10月13日", false, Map.of("24010", 2));
        rows(3, DATE, true, Map.of("24010", 5));
        upload("day.xlsx", "same workbook", sheet(DATE, "day", 1, 1L), sheet("2026年10月13日", "day", 1, null));
        upload("lot.xlsx", "lot", sheet(DATE, "lot", 1, 3L));
        capture.poll();
        assertThat(summary().status()).isEqualTo("NOT_MEASURED");
        upload("day.xlsx", "same workbook", sheet(DATE, "day", 1, null), sheet("2026年10月13日", "day", 1, 2L));
        capture.poll();
        assertThat(summary().status()).isEqualTo("MEASURED");
        assertThat(summary().run().checkedDays()).isEqualTo(1);
        assertThat(summary().openCount()).isZero();
    }

    @Test
    void differentFileForSameSourceAndDateBlocksEveryProduct() {
        profiles();
        rows(1, DATE, false, Map.of("24001", 2));
        rows(2, DATE, true, Map.of("24001", 5, "24010", 5));
        rows(3, DATE, false, Map.of("24010", 2));
        upload("day.xlsx", "day", sheet(DATE, "day", 1, 1L));
        upload("lot.xlsx", "lot", sheet(DATE, "lot", 2, 2L));
        upload("day.xlsx", "different workbook same name", sheet(DATE, "day", 1, 3L));
        capture.poll();
        assertThat(summary().status()).isEqualTo("NOT_MEASURED");
        assertThat(summary().run().unchecked()).containsExactly(new Unchecked(LocalDate.parse(DATE),
                Role.OUTPUT_BY_DAY, Reason.DUPLICATE_SOURCE));
        assertThat(summary().differences()).isEmpty();
    }

    @Test
    void lessEvidenceCannotAutoCloseButEqualCompleteDayCan() {
        profiles();
        rows(1, DATE, false, Map.of("24010", 8));
        rows(2, DATE, true, Map.of("24010", 5));
        upload("day.xlsx", "day", sheet(DATE, "day", 1, 1L));
        upload("lot.xlsx", "lot", sheet(DATE, "lot", 1, 2L));
        capture.poll();
        assertThat(summary().openCount()).isEqualTo(1);

        // Incomplete workbook includes an apparently matching product in the sheet we did read.
        removeUpload(1);
        rows(3, DATE, false, Map.of("24010", 5));
        upload("corrected.xlsx", "corrected", sheet(DATE, "day", 1, 3L),
                sheet("2026年10月13日", "day", 1, null));
        capture.poll();
        assertThat(summary().status()).isEqualTo("NOT_MEASURED");
        assertThat(summary().openCount()).isEqualTo(1);
        assertThat(summary().differences().getFirst().difference()).isEqualByComparingTo("3");

        rows(4, "2026年10月13日", false, Map.of("24001", 2));
        rows(5, DATE, true, Map.of("24010", 5, "24001", 2));
        removeUpload(2);
        upload("corrected.xlsx", "corrected", sheet(DATE, "day", 1, 3L), sheet("2026年10月13日", "day", 1, 4L));
        upload("corrected-lot.xlsx", "corrected lot", sheet(DATE, "lot", 2, 5L));
        capture.poll();
        assertThat(summary().status()).isEqualTo("MEASURED");
        assertThat(summary().run().checkedDays()).isEqualTo(1);
        assertThat(summary().openCount()).isZero();
        assertThat(primary.queryForObject("SELECT open FROM import_recon_diffs WHERE factory_id = ?", Boolean.class, FACTORY))
                .isFalse();
    }

    @Test
    void lostPersistedRowIsUnknownEvenWhenUploadHeadClaimsExpectedCount() {
        profiles();
        rows(1, DATE, false, Map.of("24001", 1, "24010", 7));
        rows(2, DATE, true, Map.of("24001", 4, "24010", 5));
        smart.update("DELETE FROM smart_bi_dynamic_data WHERE upload_id = 1 AND row_index = 1");
        upload("day.xlsx", "day", sheet(DATE, "day", 2, 1L));
        upload("lot.xlsx", "lot", sheet(DATE, "lot", 2, 2L));
        capture.poll();
        assertThat(summary().status()).isEqualTo("NOT_MEASURED");
        assertThat(summary().run().unchecked()).anyMatch(item -> item.reason() == Reason.INCOMPLETE_SOURCE);
        assertThat(summary().openCount()).isZero();
    }

    @Test
    void completeDayDoesNotCloseSameProductOnAnotherIncompleteDay() {
        profiles();
        String followingDay = "2026-10-14";
        rows(1, DATE, false, Map.of("24010", 8));
        rows(2, DATE, true, Map.of("24010", 5));
        upload("day.xlsx", "old day", sheet(DATE, "day", 1, 1L));
        upload("lot.xlsx", "lot", sheet(DATE, "lot", 1, 2L));
        capture.poll();
        assertThat(summary().openCount()).isEqualTo(1);
        removeUpload(1);
        rows(3, DATE, false, Map.of("24010", 5));
        rows(4, followingDay, false, Map.of("24010", 5));
        rows(5, followingDay, true, Map.of("24010", 5));
        upload("day-read.xlsx", "new day", sheet(DATE, "day", 1, 3L), sheet("2026年10月13日", "day", 1, null),
                sheet(followingDay, "day", 1, 4L));
        upload("lot-14.xlsx", "new lot", sheet(followingDay, "lot", 1, 5L));
        capture.poll();
        assertThat(summary().run().checkedDays()).isEqualTo(1);
        assertThat(summary().status()).isEqualTo("PARTIAL");
        assertThat(summary().differences()).extracting(Difference::date).containsExactly(LocalDate.parse(DATE));
    }

    @Test
    void uploadWithoutWorkbookProofPreventsAutoClose() {
        profiles();
        String rawSignature = ImportReconHeader.signature(List.of("code", "", "qty"));
        assertThat(rawSignature).isNotEqualTo(ImportReconHeader.signature(List.of("code", "qty")));
        primary.update("UPDATE import_recon_source_profiles SET header_signature = ? WHERE role = 'OUTPUT_BY_DAY'",
                rawSignature);
        rows(1, DATE, false, Map.of("24010", 8));
        rows(2, DATE, true, Map.of("24010", 5));
        upload("day.xlsx", "day", sheet(DATE, rawSignature, 1, 1L));
        upload("lot.xlsx", "lot", sheet(DATE, "lot", 1, 2L));
        capture.poll();
        assertThat(summary().openCount()).isEqualTo(1);

        smart.update("""
                INSERT INTO smart_bi_pg_excel_uploads
                VALUES (9, ?, ?, 'COMPLETED', 0, '{"reconHeaderSignature":"unrelated"}', 'PRODUCTION')
                """, FACTORY, DATE);
        assertThat(summary().status()).isEqualTo("MEASURED");
        rows(3, DATE, false, Map.of("24010", 5));
        smart.update("""
                INSERT INTO smart_bi_pg_excel_uploads
                VALUES (4, ?, ?, 'COMPLETED', 0,
                        jsonb_build_object('reconWorkbookSignatures', jsonb_build_array(?::text), 'headers', '["code","qty"]'::jsonb),
                        'PRODUCTION')
                """, FACTORY, DATE, rawSignature);
        assertThat(summary().status()).isEqualTo("NOT_MEASURED");
        removeUpload(1);
        upload("day-corrected.xlsx", "day corrected", sheet(DATE, rawSignature, 1, 3L));
        capture.poll();
        assertThat(summary().status()).isEqualTo("NOT_MEASURED");
        assertThat(summary().run().unchecked()).containsExactly(new Unchecked(null, null, Reason.UNVERIFIED_UPLOAD));
        assertThat(summary().run().checkedDays()).isZero();
        assertThat(summary().openCount()).isEqualTo(1);

        smart.update("UPDATE smart_bi_pg_excel_uploads SET context_info = '{\"reconWorkbookUnproven\":true}' WHERE id = 4");
        capture.wake(FACTORY);
        capture.poll();
        assertThat(summary().status()).isEqualTo("NOT_MEASURED");
        assertThat(summary().openCount()).isEqualTo(1);
    }

    @Test
    void xlsxUploadRouteFindsMissingLotProductInConfiguredUnit() throws Exception {
        var parser = new ExcelDynamicParserServiceImpl(null);
        var client = mock(PythonSmartBIClient.class);
        when(client.isAvailable()).thenReturn(true);
        var config = new PythonSmartBIConfig();
        config.setEnabled(true);
        var flow = mock(SmartBIUploadFlowService.class);
        when(flow.executeUploadFlow(eq(FACTORY), any(), isNull(), eq(0), eq(0), eq(true), isNull(), isNull()))
                .thenAnswer(call -> {
                    org.springframework.web.multipart.MultipartFile actual = call.getArgument(1);
                    boolean lot = "weekly.xlsx".equals(actual.getOriginalFilename());
                    long id = lot ? 2L : 1L;
                    rows(id, DATE, lot, lot ? Map.of("24001", 1, "24010", 5) : Map.of("24001", 2));
                    return SmartBIUploadFlowService.UploadFlowResult.builder().success(true).uploadId(id)
                            .reconFullSheet(true).build();
                });
        var controller = new SmartBIUploadController(parser, flow, client, config, new ObjectMapper(), null, null);
        ReflectionTestUtils.setField(controller, "importReconCapture", capture);
        MockMultipartFile day = workbook("capacity.xlsx", new String[][]{{"code", "qty"}, {"24001", "2"}});
        MockMultipartFile lot = workbook("weekly.xlsx",
                new String[][]{{"code", "lot", "qty"}, {"24001", "261013", "1"}, {"24010", "261013", "5"}});
        String dayHeader = parser.listSheetsForReconciliation(day.getInputStream()).getFirst().getReconHeaderSignature();
        String lotHeader = parser.listSheetsForReconciliation(lot.getInputStream()).getFirst().getReconHeaderSignature();
        assertThat(dayHeader).matches("[0-9a-f]{64}").isNotEqualTo(lotHeader);
        profiles();
        primary.update("UPDATE import_recon_source_profiles SET header_signature = ?, unit = 'KG' WHERE role = 'OUTPUT_BY_DAY'",
                dayHeader);
        primary.update("UPDATE import_recon_source_profiles SET header_signature = ? WHERE role = 'OUTPUT_BY_LOT'", lotHeader);
        primary.update("INSERT INTO product_types VALUES (?, '24001', 'kg', '箱', 2, NULL), (?, '24010', 'kg', 'box', 5.32, NULL)",
                FACTORY, FACTORY);
        for (MockMultipartFile file : List.of(day, lot)) {
            var response = controller.uploadAndAnalyze(FACTORY, file, null, 0, 0, true, false, 0, 1, null, null);
            assertThat(response.getBody()).isNotNull();
            assertThat(response.getBody().getSuccess()).isTrue();
        }
        capture.poll();
        assertThat(summary().status()).isEqualTo("MEASURED");
        assertThat(summary().differences()).singleElement().satisfies(diff -> {
            assertThat(diff.code()).isEqualTo("24010");
            assertThat(diff.day().quantity()).isNull();
            assertThat(diff.lot().lots()).containsExactly("261013");
            assertThat(diff.unit()).isEqualTo(Unit.KG);
            assertThat(diff.difference()).isEqualByComparingTo("-26.6");
        });
    }

    @Test
    void realBatchAcceptsAutoDetectedFirstRowAndKeepsItsEmptyDatedSheet() throws Exception {
        var parser = new ExcelDynamicParserServiceImpl(null);
        var python = mock(PythonSmartBIClient.class);
        when(python.isAvailable()).thenReturn(true);
        var config = new PythonSmartBIConfig();
        config.setEnabled(true);
        var dynamic = mock(DynamicDataPersistenceService.class);
        var legacy = mock(ExcelDataPersistenceService.class);
        when(legacy.detectDataType(any())).thenReturn(ExcelDataPersistenceService.DataType.GENERAL);
        var flow = new SmartBIUploadFlowServiceImpl(parser, legacy, mock(ChartTemplateService.class), null, null, null, null);
        ReflectionTestUtils.setField(flow, "pythonClient", python);
        ReflectionTestUtils.setField(flow, "pythonConfig", config);
        ReflectionTestUtils.setField(flow, "postgresEnabled", true);
        ReflectionTestUtils.setField(flow, "dynamicPersistenceService", dynamic);
        ReflectionTestUtils.setField(flow, "fileStorageService", mock(SmartBIFileStorageService.class));
        ReflectionTestUtils.setField(flow, "smartbiExecutor", (java.util.concurrent.Executor) Runnable::run);
        ReflectionTestUtils.setField(flow, "importReconCapture", capture);
        var lot = workbook("lot.xlsx", new String[][]{{"code", "lot", "qty"}, {"24010", "261013", "5"}});
        var day = workbook("day.xlsx", new String[][]{{"date", "code", "qty"}, {"2026-10-13T00:00:00", "24010", "2"}});
        var incomplete = workbook("incomplete.xlsx",
                new String[][]{{"date", "code", "qty"}, {"2026-10-13T00:00:00", "24010", "5"}}, "2026年10月13日");
        var mapper = new ObjectMapper();
        when(python.parseExcel(any(), eq(FACTORY), isNull(), eq(0), eq(0))).thenAnswer(call ->
                mapper.readValue("""
                        {"success":true,"direction":"row","structure":{"headerRows":1,"dataStartRow":1}}
                        """, ExcelParseResponse.class));
        when(dynamic.persistDynamic(eq(FACTORY), any(), anyString())).thenAnswer(call -> {
            String name = call.getArgument(2);
            long id = switch (name) {
                case "lot.xlsx" -> 1L;
                case "day.xlsx" -> 2L;
                default -> 3L;
            };
            rows(id, DATE, id == 1L, Map.of("24010", id == 2L ? 2 : 5));
            if (id != 1L) {
                smart.update("""
                        UPDATE smart_bi_dynamic_data SET row_data = row_data || '{"date":"2026-10-13T00:00:00"}'
                         WHERE upload_id = ?
                        """, id);
            }
            return DynamicDataPersistenceService.DynamicPersistenceResult.success(id, "PRODUCTION", 1, List.of());
        });
        profiles();
        String dayHeader = parser.listSheetsForReconciliation(day.getInputStream()).getFirst().getReconHeaderSignature();
        String lotHeader = parser.listSheetsForReconciliation(lot.getInputStream()).getFirst().getReconHeaderSignature();
        primary.update("UPDATE import_recon_source_profiles SET header_signature = ?, date_column = 'date' WHERE role = 'OUTPUT_BY_DAY'",
                dayHeader);
        primary.update("UPDATE import_recon_source_profiles SET header_signature = ? WHERE role = 'OUTPUT_BY_LOT'", lotHeader);
        var sheetConfig = SheetConfig.builder().sheetIndex(0).headerRow(-1).autoConfirm(true).build();
        for (MockMultipartFile file : List.of(day, lot)) {
            var result = flow.executeBatchUploadWithProgress(FACTORY, file.getInputStream(), file.getOriginalFilename(),
                    List.of(sheetConfig), null);
            assertThat(result.getSuccessCount()).isEqualTo(1);
        }
        capture.poll();
        assertThat(summary().status()).isEqualTo("MEASURED");
        assertThat(summary().openCount()).isEqualTo(1);
        removeUpload(2L);
        var result = flow.executeBatchUploadWithProgress(FACTORY, incomplete.getInputStream(), incomplete.getOriginalFilename(),
                List.of(sheetConfig), null);
        assertThat(result.getSuccessCount()).isEqualTo(1);
        capture.poll();
        assertThat(summary().status()).isEqualTo("NOT_MEASURED");
        assertThat(summary().run().unchecked()).contains(new Unchecked(LocalDate.parse(DATE),
                Role.OUTPUT_BY_DAY, Reason.INCOMPLETE_SOURCE));
        assertThat(summary().openCount()).isEqualTo(1);
    }

    private MockMultipartFile workbook(String name, String[][] values, String... emptySheets) throws Exception {
        try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
            var sheet = book.createSheet(DATE);
            for (String empty : emptySheets) book.createSheet(empty);
            for (int i = 0; i < values.length; i++) {
                var row = sheet.createRow(i);
                for (int column = 0; column < values[i].length; column++) {
                    row.createCell(column).setCellValue(values[i][column]);
                }
            }
            book.write(out);
            return new MockMultipartFile("file", name, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    out.toByteArray());
        }
    }

    @Test
    void capsStoredDifferencesButCountsAllOfThem() {
        profiles();
        Map<String, Integer> day = new TreeMap<>();
        Map<String, Integer> lot = new TreeMap<>();
        for (int i = 0; i < MAX_DIFFERENCES + 3; i++) {
            day.put("P" + i, 1);
            lot.put("P" + i, 2);
        }
        rows(1, DATE, false, day);
        rows(2, DATE, true, lot);
        upload("day.xlsx", "day", sheet(DATE, "day", day.size(), 1L));
        upload("lot.xlsx", "lot", sheet(DATE, "lot", lot.size(), 2L));
        capture.poll();
        assertThat(summary().status()).isEqualTo("MEASURED");
        assertThat(summary().run().differences()).isEqualTo(MAX_DIFFERENCES + 3);
        assertThat(summary().run().omitted()).isEqualTo(3);
        assertThat(summary().openCount()).isEqualTo(MAX_DIFFERENCES);
        assertThat(primary.queryForObject("SELECT count(*) FROM import_recon_diffs", Integer.class)).isEqualTo(MAX_DIFFERENCES);
    }

    @Test
    void recordedDayAndBatchMatchIndependentWorkbooks() {
        recordedScope();
        recordedBaseline();
        profiles();
        originalDay(5);
        originalBatch("261013", 8);
        capture.poll();

        var result = recordedSummary();
        assertThat(result.status()).isEqualTo("MEASURED");
        assertThat(result.run().checkedDays()).isEqualTo(1);
        assertThat(result.run().checkedBatches()).isEqualTo(1);
        assertThat(result.run().unchecked()).isEmpty();
        assertThat(result.openCount()).isZero();
        assertThat(result.differences()).isEmpty();
    }

    @Test
    void recordedDayAndBatchDifferencesRaiseSeparateAlerts() {
        recordedScope();
        recordedBaseline();
        profiles();
        originalDay(4);
        originalBatch("261013", 6);
        capture.poll();

        var result = recordedSummary();
        assertThat(result.openCount()).isEqualTo(2);
        assertThat(result.run().differences()).isEqualTo(2);
        assertThat(result.differences()).satisfiesExactly(day -> {
            assertThat(day.batch()).isNull();
            assertThat(day.unit()).isEqualTo(Unit.KG);
            assertThat(day.day().file()).isEqualTo("RECORDED_UPLOAD");
            assertThat(day.difference()).isEqualByComparingTo("1");
        }, batch -> {
            assertThat(batch.batch()).isEqualTo("261013");
            assertThat(batch.day().file()).isEqualTo("RECORDED_PRODUCTION");
            assertThat(batch.difference()).isEqualByComparingTo("2");
        });
    }

    @Test
    void productOnlyInCompleteDayWorkbookRaisesDifferenceAgainstZero() {
        recordedScope();
        recordedBaseline();
        primary.update("""
                INSERT INTO product_types(factory_id,code,unit,id) VALUES (?, '24011', 'kg', 'pt-source-only')
                """, FACTORY);
        profiles();
        originalDay(Map.of("24010", 5, "24011", 10));
        originalBatch("261013", 8);
        capture.poll();

        var result = recordedSummary();
        assertThat(result.openCount()).as("source-only product alert count").isEqualTo(1);
        assertThat(result.status()).isEqualTo("MEASURED");
        assertThat(result.run().checkedDays()).isEqualTo(1);
        assertThat(result.run().differences()).isEqualTo(1);
        assertThat(result.run().unchecked()).isEmpty();
        assertThat(result.differences()).singleElement().satisfies(diff -> {
            assertThat(diff.code()).isEqualTo("24011");
            assertThat(diff.batch()).isNull();
            assertThat(diff.unit()).isEqualTo(Unit.KG);
            assertThat(diff.day().quantity()).isNull();
            assertThat(diff.lot().quantity()).isEqualByComparingTo("10");
            assertThat(diff.difference()).isEqualByComparingTo("-10");
        });
    }

    @Test
    void productOnlyInFormalOutputRaisesDifferenceEvenWithStockUploadForDay() {
        recordedScope();
        recordedBaseline();
        primary.update("""
                INSERT INTO product_types(factory_id,code,unit,id) VALUES (?, '24012', 'kg', 'pt-erp-only')
                """, FACTORY);
        primary.update("""
                INSERT INTO production_batches
                VALUES (4, ?, 'pt-erp-only', NULL, '261014', TIMESTAMP '2026-10-13 10:00',
                        8, 'kg', 'COMPLETED', false, 'REGULAR', NULL, NULL)
                """, FACTORY);
        profiles();
        originalDay(5);
        originalBatch("261013", 8);
        capture.poll();

        var result = recordedSummary();
        assertThat(result.openCount()).as("formal-output-only product alert count").isEqualTo(1);
        assertThat(result.status()).isEqualTo("PARTIAL");
        assertThat(result.run().checkedDays()).isEqualTo(1);
        assertThat(result.run().differences()).isEqualTo(1);
        assertThat(result.run().unchecked()).containsExactly(new Unchecked(LocalDate.parse(DATE),
                Role.OUTPUT_BY_LOT, Reason.MISSING_SOURCE, "Weekly production", "24012", "261014"));
        assertThat(result.differences()).singleElement().satisfies(diff -> {
            assertThat(diff.code()).isEqualTo("24012");
            assertThat(diff.batch()).isNull();
            assertThat(diff.unit()).isEqualTo(Unit.KG);
            assertThat(diff.day().file()).isEqualTo("RECORDED_PRODUCTION");
            assertThat(diff.day().quantity()).isEqualByComparingTo("8");
            assertThat(diff.lot().file()).isEqualTo("capacity.xlsx");
            assertThat(diff.lot().quantity()).isNull();
            assertThat(diff.difference()).isEqualByComparingTo("8");
        });
    }

    @Test
    void namedMissingSourcesHaveNoCheckedTotalsOrDifferences() {
        recordedScope();
        recordedBaseline();
        capture.poll();

        var result = recordedSummary();
        assertThat(result.status()).isEqualTo("MISSING_SOURCE");
        assertThat(result.run().unchecked()).containsExactly(
                new Unchecked(LocalDate.parse(DATE), Role.OUTPUT_BY_DAY, Reason.MISSING_SOURCE, "Capacity", null, null),
                new Unchecked(LocalDate.parse(DATE), Role.OUTPUT_BY_LOT, Reason.MISSING_SOURCE, "Weekly production",
                        "24010", "261013"));
        assertThat(result.run().checkedDays()).isZero();
        assertThat(result.run().checkedBatches()).isZero();
        assertThat(result.run().differences()).isZero();
        assertThat(result.openCount()).isZero();
        assertThat(result.differences()).isEmpty();
        assertThat(store.summary("F_OTHER", null, null, null).status()).isEqualTo("NOT_CONFIGURED");
    }

    @Test
    void supplementalImportClearsMissingAndReconcilesNextRun() {
        recordedScope();
        recordedBaseline();
        capture.poll();
        assertThat(recordedSummary().status()).isEqualTo("MISSING_SOURCE");
        profiles();
        originalDay(5);
        originalBatch("261013", 8);
        capture.poll();

        var result = recordedSummary();
        assertThat(result.status()).isEqualTo("MEASURED");
        assertThat(result.run().unchecked()).isEmpty();
        assertThat(result.run().checkedDays()).isEqualTo(1);
        assertThat(result.run().checkedBatches()).isEqualTo(1);
        assertThat(result.openCount()).isZero();
        assertThat(primary.queryForObject("SELECT count(*) FROM import_recon_runs", Integer.class)).isEqualTo(2);
    }

    @Test
    void workbookWithOtherBatchDoesNotMakeAnUncoveredBatchADifference() {
        recordedScope();
        recordedBaseline();
        primary.update("""
                INSERT INTO production_batches
                VALUES (4, ?, 'pt-recon', NULL, '261014', TIMESTAMP '2026-10-13 10:00',
                        19, 'kg', 'COMPLETED', false, 'REGULAR', NULL, NULL)
                """, FACTORY);
        profiles();
        originalDay(5);
        originalBatch("261013", 6);
        capture.poll();

        var result = recordedSummary();
        assertThat(result.status()).isEqualTo("PARTIAL");
        assertThat(result.run().checkedDays()).isEqualTo(1);
        assertThat(result.run().checkedBatches()).isEqualTo(1);
        assertThat(result.run().unchecked()).containsExactly(new Unchecked(LocalDate.parse(DATE),
                Role.OUTPUT_BY_LOT, Reason.MISSING_SOURCE, "Weekly production", "24010", "261014"));
        assertThat(result.openCount()).isEqualTo(1);
        assertThat(result.differences()).extracting(Difference::batch).containsExactly("261013");
    }

    private void recordedScope() {
        primary.update("""
                INSERT INTO import_recon_recorded_scope
                VALUES (?, true, DATE '2026-10-13', DATE '2026-10-13', 'Capacity', 'Weekly production',
                        100, 'businessDate', 'sku', 'actualGoodKg')
                """, FACTORY);
    }

    private void recordedBaseline() {
        primary.execute("ALTER TABLE product_types ADD COLUMN id text");
        primary.update("""
                INSERT INTO product_types(factory_id,code,unit,id) VALUES (?, '24010', 'kg', 'pt-recon')
                """, FACTORY);
        primary.execute("""
                CREATE TABLE production_batches (
                    id bigint, factory_id text, product_type_id text, production_plan_id text, batch_number text,
                    end_time timestamp, good_quantity numeric, unit text, status text, is_trial boolean,
                    batch_type text, settlement_reversal_log_id bigint, deleted_at timestamp
                );
                CREATE TABLE production_plans (id text, factory_id text, status text, deleted_at timestamp);
                CREATE TABLE production_settlements (id bigint, factory_id text, production_plan_id text, deleted_at timestamp);
                CREATE TABLE production_settlement_output_lines (settlement_id bigint, factory_id text,
                    production_plan_id text, reported_batch_number text, product_type_id text, deleted_at timestamp);
                """);
        primary.update("""
                INSERT INTO production_batches VALUES
                    (1, ?, 'pt-recon', NULL, '261013', TIMESTAMP '2026-10-13 09:00', 8, 'kg', 'COMPLETED', false, 'REGULAR', NULL, NULL),
                    (2, ?, 'pt-recon', NULL, 'trial', TIMESTAMP '2026-10-13 09:00', 50, 'kg', 'COMPLETED', true, 'REGULAR', NULL, NULL),
                    (3, 'F_OTHER', 'pt-recon', NULL, 'foreign', TIMESTAMP '2026-10-13 09:00',
                        20, 'kg', 'COMPLETED', false, 'REGULAR', NULL, NULL)
                """, FACTORY, FACTORY);
        smart.update("INSERT INTO smart_bi_pg_excel_uploads VALUES (100, ?, 'saved', 'COMPLETED', 1, NULL, 'GENERAL')",
                FACTORY);
        smart.update("""
                INSERT INTO smart_bi_dynamic_data VALUES
                    (100, ?, 0, '{"businessDate":"2026-10-13","sku":"24010","actualGoodKg":5}')
                """, FACTORY);
    }

    private void originalDay(int kilograms) {
        originalDay(Map.of("24010", kilograms));
    }

    private void originalDay(Map<String, Integer> quantities) {
        primary.update("UPDATE import_recon_source_profiles SET unit = 'KG' WHERE role = 'OUTPUT_BY_DAY'");
        rows(1, DATE, false, quantities);
        upload("capacity.xlsx", "capacity original", sheet(DATE, "day", quantities.size(), 1L));
    }

    private void originalBatch(String batch, int kilograms) {
        primary.update("UPDATE import_recon_source_profiles SET unit = 'KG' WHERE role = 'OUTPUT_BY_LOT'");
        rows(2, DATE, true, Map.of("24010", kilograms));
        smart.update("""
                UPDATE smart_bi_dynamic_data SET row_data = row_data || jsonb_build_object('lot', ?::text)
                 WHERE factory_id = ? AND upload_id = 2
                """, batch, FACTORY);
        upload("weekly.xlsx", "weekly original", sheet(DATE, "lot", 1, 2L));
    }

    private ImportReconStore.Summary recordedSummary() {
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 17L, FACTORY, "production_manager"));
        var resolver = mock(DataScopeResolver.class);
        when(resolver.resolve(17L)).thenReturn(DataScopeContext.builder().scope(DataScope.ALL)
                .factoryId(FACTORY).userId(17L).roleCode("production_manager").build());
        var controller = new ImportReconController(store, new BusinessRowScope(resolver, null),
                mock(ImportReconToleranceConfig.class));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            return controller.summary(FACTORY, null, null, null, request).getData().summary();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private void profiles() {
        primary.update("""
                INSERT INTO import_recon_source_profiles
                (factory_id, header_signature, role, code_column, lot_column, quantity_column, unit, independent, enabled)
                VALUES (?, 'day', 'OUTPUT_BY_DAY', 'code', NULL, 'qty', 'BOX', true, true),
                       (?, 'lot', 'OUTPUT_BY_LOT', 'code', 'lot', 'qty', 'BOX', true, true)
                """, FACTORY, FACTORY);
    }

    private record UploadSheet(String label, String signature, int count, Long id) {}

    private UploadSheet sheet(String label, String signature, int count, Long id) {
        return new UploadSheet(label, signature, count, id);
    }

    private void upload(String name, String bytes, UploadSheet... sheets) {
        List<SheetInfo> inventory = new ArrayList<>();
        List<SheetConfig> configs = new ArrayList<>();
        List<SheetUploadResult> results = new ArrayList<>();
        for (int index = 0; index < sheets.length; index++) {
            UploadSheet sheet = sheets[index];
            inventory.add(SheetInfo.builder().index(index).name(sheet.label()).rowCount(sheet.count() + 1)
                    .reconHeaderSignature(sheet.signature()).build());
            if (sheet.id() != null) {
                configs.add(SheetConfig.builder().sheetIndex(index).build());
                results.add(SheetUploadResult.success(index, sheet.label(), SmartBIUploadFlowService.UploadFlowResult.builder()
                        .uploadId(sheet.id()).success(true).reconFullSheet(true).build()));
            }
        }
        capture.completed(FACTORY, name, () -> new ByteArrayInputStream(bytes.getBytes(StandardCharsets.UTF_8)),
                () -> inventory, configs, results);
    }

    private void rows(long id, String sheet, boolean lot, Map<String, ?> quantities) {
        smart.update("""
                INSERT INTO smart_bi_pg_excel_uploads VALUES
                (?, ?, ?, 'COMPLETED', ?, jsonb_build_object('reconHeaderSignature', ?::text), 'PRODUCTION')
                """, id, FACTORY, sheet, quantities.size(), lot ? "lot" : "day");
        int index = 0;
        for (var row : new TreeMap<>(quantities).entrySet()) {
            smart.update("""
                    INSERT INTO smart_bi_dynamic_data VALUES (?, ?, ?,
                    jsonb_build_object('code', ?::text, 'lot', ?::text, 'qty', ?::numeric))
                    """, id, FACTORY, index++, row.getKey(), lot ? "261013" : null, row.getValue().toString());
        }
    }

    private void removeUpload(long id) {
        smart.update("DELETE FROM smart_bi_pg_excel_uploads WHERE id = ?", id);
        capture.changed(FACTORY, id);
    }

    private ImportReconStore.Summary summary() {
        return store.summary(FACTORY, null, null, null);
    }
}
