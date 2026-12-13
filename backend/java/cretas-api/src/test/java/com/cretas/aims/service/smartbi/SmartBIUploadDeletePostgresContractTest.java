package com.cretas.aims.service.smartbi;

import com.cretas.aims.config.datasource.SmartBIPostgresDataSourceConfig;
import com.cretas.aims.controller.SmartBIUploadManageController;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.orm.jpa.EntityManagerFactoryBuilder;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class SmartBIUploadDeletePostgresContractTest {
    private static final Path MIGRATIONS = Path.of("../../python/smartbi/database/migrations");
    private static final String DELETE = "/api/mobile/{factoryId}/smart-bi/uploads/{uploadId}";

    @Test
    void deletesOnlyOwnedUploadAndItsChildrenUnderForcedRls() throws Exception {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String role = "upload_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(url, System.getenv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv("CRETAS_WORKFLOW_PG_PASSWORD"))) {
            JdbcTemplate admin = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            admin.execute("CREATE ROLE " + role + " LOGIN NOSUPERUSER NOBYPASSRLS");
            try (var context = new AnnotationConfigApplicationContext()) {
                admin.execute("CREATE SCHEMA " + role + " AUTHORIZATION " + role);
                connection.setSchema(role);
                TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                        "smartbi.postgres.enabled=true", "smartbi.postgres.url=" + url + "?currentSchema=" + role,
                        "smartbi.postgres.username=" + role, "smartbi.postgres.hikari.maximum-pool-size=1",
                        "smartbi.postgres.hikari.minimum-idle=1");
                context.registerBean(EntityManagerFactoryBuilder.class,
                        () -> new EntityManagerFactoryBuilder(new HibernateJpaVendorAdapter(), Map.of(), null));
                context.register(SmartBIPostgresDataSourceConfig.class, SmartBIUploadManagementService.class);
                context.refresh();
                seed(admin);
                var app = new JdbcTemplate(context.getBean(DataSource.class));
                assertThat(app.queryForObject("SELECT row_security_active('smart_bi_pg_excel_uploads')", Boolean.class))
                        .isTrue();
                String count = "SELECT count(*) FROM smart_bi_pg_excel_uploads";
                assertThat(app.queryForObject(count, Integer.class)).isZero();
                new TransactionTemplate(new DataSourceTransactionManager(context.getBean(DataSource.class)))
                        .executeWithoutResult(tx -> {
                            app.execute("SET LOCAL app.factory_id = 'F006'");
                            assertThat(app.queryForObject(count, Integer.class)).isOne();
                        });
                assertThat(app.queryForObject(count, Integer.class)).isZero();
                assertThat(app.update("DELETE FROM smart_bi_pg_excel_uploads WHERE id=7")).isZero();

                MockMvc mvc = MockMvcBuilders.standaloneSetup(new SmartBIUploadManageController(
                                context.getBean(SmartBIUploadManagementService.class)))
                        .setControllerAdvice(new GlobalExceptionHandler()).build();
                assertCounts(admin, 1);
                mvc.perform(delete(DELETE, "OTHER", 7).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 4L, "OTHER", "factory_super_admin")))
                        .andExpect(status().isNotFound())
                        .andExpect(jsonPath("$.success").value(false));
                assertCounts(admin, 1);
                mvc.perform(delete(DELETE, "F006", 7).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 5L, "F006", "factory_super_admin")))
                        .andExpect(status().isOk())
                        .andExpect(jsonPath("$.success").value(true));
                assertCounts(admin, 0);
                // The only pooled connection must not retain the previous tenant.
                assertThat(app.queryForObject("SELECT current_setting('app.factory_id')", String.class))
                        .isEqualTo("__internal__");
                assertThat(app.queryForObject("SELECT current_setting('app.smartbi_platform_scope')", String.class))
                        .isEqualTo("off");
            } finally {
                admin.execute("DROP SCHEMA IF EXISTS " + role + " CASCADE");
                admin.execute("DROP ROLE " + role);
            }
        }
    }

    private static void seed(JdbcTemplate admin) throws Exception {
        admin.execute("INSERT INTO smart_bi_pg_excel_uploads (id, factory_id, file_name) VALUES (7,'F006','test.xlsx')");
        admin.execute("INSERT INTO smart_bi_dynamic_data (upload_id, factory_id, row_data) VALUES (7,'F006','{}')");
        admin.execute("INSERT INTO smart_bi_pg_field_definitions (upload_id, agg_strategy) VALUES (7,'SUM')");
        admin.execute("INSERT INTO smart_bi_pg_analysis_results (upload_id, factory_id, analysis_result) VALUES (7,'F006','{}')");
        String uploads = Files.readString(MIGRATIONS.resolve("V20260502_03__rls_uploads_analyses_fallback.sql"));
        String data = Files.readString(MIGRATIONS.resolve("V20260502_04__rls_sister_sweep_20_tables.sql"));
        admin.execute(uploads.substring(uploads.indexOf("ALTER TABLE smart_bi_pg_excel_uploads"),
                uploads.indexOf("ALTER TABLE smart_bi_llm_fallback_log")));
        admin.execute(data.substring(data.indexOf("ALTER TABLE smart_bi_dynamic_data"),
                data.indexOf("ALTER TABLE smart_bi_pg_upload_aggregate_cache")));
        admin.execute(Files.readString(MIGRATIONS.resolve("V20261213_03__require_smartbi_rls_scope.sql")));
    }

    private static void assertCounts(JdbcTemplate admin, int expected) {
        for (String table : new String[]{"smart_bi_pg_excel_uploads", "smart_bi_dynamic_data",
                "smart_bi_pg_field_definitions", "smart_bi_pg_analysis_results"}) {
            assertThat(admin.queryForObject("SELECT count(*) FROM " + table, Integer.class))
                    .as(table).isEqualTo(expected);
        }
    }
}
