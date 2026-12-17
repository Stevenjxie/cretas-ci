package com.cretas.aims.repository;

import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises the actual migration and native claim in a disposable PostgreSQL JPA context. */
@DataJpaTest(showSql = false, properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=none"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class MaterialIssueLedgerPostgresContractTest {
    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws SQLException {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv("CRETAS_WORKFLOW_PG_USER");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        String schema = "material_issue_" + UUID.randomUUID().toString().replace("-", "");
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        String isolatedUrl = url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema;
        registry.add("spring.datasource.url", () -> isolatedUrl);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> user);
        registry.add("spring.datasource.password", () -> password);
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired MaterialIssueRequestRepository requests;

    @BeforeEach
    void schema() throws Exception {
        try (var connection = jdbc.getDataSource().getConnection()) {
            String url = connection.getMetaData().getURL();
            assertThat(url).startsWith("jdbc:postgresql://127.0.0.1:").contains("cretas_workflow_verify_test");
        }
        new ResourceDatabasePopulator(new ClassPathResource("db/flyway/V20261217_6900__material_issue_requests.sql"))
                .execute(jdbc.getDataSource());
    }

    @Test
    void claimUsesTheUniqueFactoryAndKeyAndReadsTheStoredDigest() {
        assertThat(requests.claim("TEST-A", "same", "42", "digest-a")).isEqualTo(1);
        assertThat(requests.claim("TEST-A", "same", "42", "digest-a")).isZero();
        assertThat(requests.claim("TEST-B", "same", "42", "digest-b")).isEqualTo(1);
        assertThat(requests.findByFactoryIdAndIdempotencyKey("TEST-A", "same").orElseThrow().getRequestDigest())
                .isEqualTo("digest-a");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM material_issue_requests", Integer.class)).isEqualTo(2);
    }
}
