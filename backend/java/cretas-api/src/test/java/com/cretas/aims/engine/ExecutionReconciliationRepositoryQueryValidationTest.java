package com.cretas.aims.engine;

import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolCommandDigest;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.entity.ai.ToolExecutionAuditEvent;
import com.cretas.aims.entity.ai.ToolExecutionIdempotencyRecord;
import com.cretas.aims.entity.intent.IntentPreviewToken;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Real Hibernate parsing and execution of the read-only reconciliation queries (H2 by default;
 * PostgreSQL when CRETAS_WORKFLOW_PG_URL is set): only stale EXECUTING tokens, IN_DOUBT records,
 * stale IN_PROGRESS records and unfinished audits are reported, and nothing is changed.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackageClasses = {IntentPreviewToken.class, ToolExecutionAuditEvent.class})
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository.ai")
class ExecutionReconciliationRepositoryQueryValidationTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = System.getenv("CRETAS_WORKFLOW_PG_URL");
        boolean hasUrl = url != null && !url.isBlank();
        boolean verify = "true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY"));
        if (hasUrl != verify) {
            throw new IllegalStateException("CRETAS_WORKFLOW_PG_URL and CRETAS_WORKFLOW_PG_VERIFY=true must be set together");
        }
        if (hasUrl) {
            String safe = DisposablePostgresTargetGuard.requireSafeUrl(url);
            String bound = safe.contains("stringtype=") ? safe : safe + (safe.contains("?") ? "&" : "?") + "stringtype=unspecified";
            registry.add("spring.datasource.url", () -> bound);
            registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
            registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
            registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
            registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
            registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
            registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        }
    }

    @Autowired TestEntityManager testEntityManager;
    @Autowired EntityManager entityManager;

    @Test void reportsOnlyStaleUnresolvedExecutionsAndChangesNothing() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime old = now.minusHours(2);
        Long staleToken = token("stale", IntentPreviewToken.TokenStatus.EXECUTING, old);
        token("fresh", IntentPreviewToken.TokenStatus.EXECUTING, now);
        token("pending", IntentPreviewToken.TokenStatus.PENDING, old);
        record("doubt", "IN_DOUBT", now);
        record("stuck", "IN_PROGRESS", old);
        record("busy", "IN_PROGRESS", now);
        record("done", "SUCCEEDED", old);
        audit("open-old", "STARTED", old);
        audit("open-new", "STARTED", now);
        audit("closed", "COMPLETED", old);
        grantRun("lost", null, old);
        grantRun("in-flight", null, now);
        grantRun("resolved", "SUCCEEDED", old);
        testEntityManager.flush();
        testEntityManager.clear();

        var snapshot = new ExecutionReconciliationReporter(entityManager, 30).report(now);

        assertThat(snapshot.status()).isEqualTo("FOUND");
        assertThat(snapshot.executingTokens()).isEqualTo(1L);
        assertThat(snapshot.inDoubtRecords()).isEqualTo(1L);
        assertThat(snapshot.staleInProgressRecords()).isEqualTo(1L);
        assertThat(snapshot.unfinishedAudits()).isEqualTo(1L);
        // A consumed delegated run that never recorded an outcome, past the cutoff.
        assertThat(snapshot.unresolvedGrantRuns()).isEqualTo(1L);
        assertThat(snapshot.samples()).containsExactlyInAnyOrder("F-RC:token:" + staleToken,
                "F-RC:idempotency:doubt", "F-RC:idempotency:stuck", "F-RC:audit:open-old",
                "grant-lost:grant-run:slot:lost");
        assertThat(entityManager.createNativeQuery(
                "SELECT count(*) FROM autonomous_tool_grant_runs WHERE outcome IS NULL").getSingleResult())
                .extracting(value -> ((Number) value).longValue()).isEqualTo(2L);
        // Read-only: nothing it reported was resolved or rewritten.
        assertThat(entityManager.createNativeQuery("SELECT status FROM intent_preview_tokens WHERE id = :id")
                .setParameter("id", staleToken).getSingleResult()).isEqualTo("EXECUTING");
        assertThat(entityManager.createNativeQuery("SELECT state FROM tool_execution_idempotency WHERE id = 'doubt'")
                .getSingleResult()).isEqualTo("IN_DOUBT");
    }

    @Test void unresolvedGrantRunsAreCountedInTheDatabaseAndOnlyACappedSampleIsLoaded() {
        LocalDateTime now = LocalDateTime.now();
        for (int i = 0; i < 13; i++) {
            grantRun("many-" + i, null, now.minusHours(2).plusSeconds(i));
        }
        testEntityManager.flush();
        testEntityManager.clear();
        var statistics = entityManager.getEntityManagerFactory()
                .unwrap(org.hibernate.SessionFactory.class).getStatistics();
        statistics.setStatisticsEnabled(true);
        statistics.clear();

        var snapshot = new ExecutionReconciliationReporter(entityManager, 30).report(now);

        assertThat(snapshot.unresolvedGrantRuns()).isEqualTo(13L);
        assertThat(snapshot.samples()).hasSize(10).allMatch(sample -> sample.contains(":grant-run:"));
        // The sample query itself is capped: it never loads the whole unresolved backlog.
        String sampleQuery = java.util.Arrays.stream(statistics.getQueries())
                .filter(query -> query.contains("':grant-run:'")).findFirst().orElseThrow();
        assertThat(statistics.getQueryStatistics(sampleQuery).getExecutionRowCount()).isEqualTo(10L);
        statistics.setStatisticsEnabled(false);
    }

    /**
     * 写入确认三洞: 对账在几分钟内就把停住的 EXECUTING 改成 OUTCOME_UNKNOWN, 确认流程也会直接标 OUTCOME_UNKNOWN。
     * 只数 30 分钟以上 EXECUTING 的话这个报告恒为 0 —— 结果不明 (回看窗口内标记的) 必须被报出来。
     */
    @Test void recentOutcomeUnknownTokensAreReportedAndOldOnesAgeOut() {
        LocalDateTime now = LocalDateTime.now();
        Long recent = token("unknown-recent", IntentPreviewToken.TokenStatus.OUTCOME_UNKNOWN, now.minusMinutes(20));
        Long old = token("unknown-old", IntentPreviewToken.TokenStatus.OUTCOME_UNKNOWN, now.minusDays(3));
        token("confirmed", IntentPreviewToken.TokenStatus.CONFIRMED, now.minusMinutes(20));
        for (Object[] row : new Object[][]{{recent, now.minusMinutes(5)}, {old, now.minusDays(3)}}) {
            entityManager.createNativeQuery("UPDATE intent_preview_tokens SET resolved_at = :at WHERE id = :id")
                    .setParameter("at", row[1]).setParameter("id", row[0]).executeUpdate();
        }
        entityManager.createNativeQuery("UPDATE intent_preview_tokens SET resolved_at = :at WHERE token = 'opaque-confirmed'")
                .setParameter("at", now.minusMinutes(5)).executeUpdate();
        testEntityManager.clear();

        var snapshot = new ExecutionReconciliationReporter(entityManager, 30).report(now);

        assertThat(snapshot.status()).isEqualTo("FOUND");
        assertThat(snapshot.executingTokens()).isZero();
        assertThat(snapshot.outcomeUnknownTokens()).isEqualTo(1L);
        assertThat(snapshot.samples()).containsExactly("F-RC:unknown-token:" + recent);
    }

    @Test void nothingStaleIsClean() {
        token("fresh", IntentPreviewToken.TokenStatus.EXECUTING, LocalDateTime.now());
        testEntityManager.flush();
        var snapshot = new ExecutionReconciliationReporter(entityManager, 30).report(LocalDateTime.now());
        assertThat(snapshot.status()).isEqualTo("CLEAN");
        assertThat(snapshot.executingTokens()).isZero();
    }

    @Test void aFailedQueryIsUnmeasuredNeverClean() {
        EntityManager broken = mock(EntityManager.class);
        when(broken.createQuery(anyString(), any())).thenThrow(new IllegalStateException("db down"));
        var snapshot = new ExecutionReconciliationReporter(broken, 30).report(LocalDateTime.now());
        assertThat(snapshot.status()).isEqualTo("UNMEASURED");
        assertThat(snapshot.executingTokens()).isNull();
        assertThat(snapshot.error()).contains("db down");
    }

    private Long token(String name, IntentPreviewToken.TokenStatus status, LocalDateTime claimedAt) {
        var parameters = JsonNodeFactory.instance.objectNode();
        IntentPreviewToken token = IntentPreviewToken.builder()
                .token("opaque-" + name).factoryId("F-RC").tenantId("F-RC").userId(42L)
                .intentCode("MATERIAL_EXPIRED_QUERY").toolName("material_expired_query").descriptorVersion("1.0.0")
                .executionMode(ToolExecutionMode.EXECUTE).parametersHash(ToolCommandDigest.parametersHash(parameters))
                .commandDigest("digest-" + name).previewData("{}").status(status)
                .claimId(status == IntentPreviewToken.TokenStatus.EXECUTING ? "claim-" + name : null)
                .claimedAt(status == IntentPreviewToken.TokenStatus.EXECUTING ? claimedAt : null)
                .expiresAt(claimedAt.plusMinutes(5)).build();
        testEntityManager.persist(token);
        testEntityManager.flush();
        entityManager.createNativeQuery("UPDATE intent_preview_tokens SET created_at = :at WHERE id = :id")
                .setParameter("at", claimedAt).setParameter("id", token.getId()).executeUpdate();
        return token.getId();
    }

    private void record(String id, String state, LocalDateTime updatedAt) {
        testEntityManager.persist(ToolExecutionIdempotencyRecord.reserve(id, "F-RC", "FACTORY", PrincipalType.FACTORY_USER, "42",
                "material_expired_query", "1.0.0", hash("idem-" + id), hash("command-" + id), hash("token-" + id),
                "audit-" + id, updatedAt));
        testEntityManager.flush();
        entityManager.createNativeQuery("UPDATE tool_execution_idempotency SET state = :state, updated_at = :at WHERE id = :id")
                .setParameter("state", state).setParameter("at", updatedAt).setParameter("id", id).executeUpdate();
    }

    @Test void theScheduledReportIsNotRegisteredUnlessExplicitlyEnabled() {
        var runner = new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withBean(EntityManager.class, () -> mock(EntityManager.class))
                .withUserConfiguration(ExecutionReconciliationReporter.class);
        runner.run(context -> assertThat(context).doesNotHaveBean(ExecutionReconciliationReporter.class));
        runner.withPropertyValues("cretas.execution-reconciliation.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(ExecutionReconciliationReporter.class));
        runner.withPropertyValues("cretas.execution-reconciliation.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(ExecutionReconciliationReporter.class));
    }

    private void grantRun(String id, String outcome, LocalDateTime consumedAt) {
        testEntityManager.persist(com.cretas.aims.entity.ai.AutonomousToolGrantRun.record("run-" + id, "grant-" + id,
                "slot:" + id, "1.0.0", consumedAt));
        testEntityManager.flush();
        if (outcome != null) {
            entityManager.createNativeQuery("UPDATE autonomous_tool_grant_runs SET outcome = :outcome WHERE id = :id")
                    .setParameter("outcome", outcome).setParameter("id", "run-" + id).executeUpdate();
        }
    }

    private void audit(String id, String state, LocalDateTime startedAt) {
        testEntityManager.persist(ToolExecutionAuditEvent.start(id, hash("request-" + id), hash("correlation-" + id),
                hash("trace-" + id), "F-RC", "FACTORY", PrincipalType.FACTORY_USER, "42", "material_expired_query", "1.0.0",
                ToolExecutionSource.SCHEDULER, ToolExecutionMode.EXECUTE, startedAt));
        testEntityManager.flush();
        entityManager.createNativeQuery("UPDATE tool_execution_audit_events SET state = :state WHERE id = :id")
                .setParameter("state", state).setParameter("id", id).executeUpdate();
    }

    private static String hash(String value) {
        return ToolCommandDigest.persistentSecretFingerprint(value);
    }
}
