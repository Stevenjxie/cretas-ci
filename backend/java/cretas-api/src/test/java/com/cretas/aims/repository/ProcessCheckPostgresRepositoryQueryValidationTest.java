package com.cretas.aims.repository;

import com.cretas.aims.dto.quality.ProcessCheckResponse;
import com.cretas.aims.entity.enums.ProcessingStageType;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.quality.ProcessCheckService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.cretas.aims.entity.enums.ProcessingStageType.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(ProcessCheckService.class)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ProcessCheckPostgresRepositoryQueryValidationTest {
    private static final String FACTORY = "IT-PROCESS-QC";
    private static final String OTHER = "IT-OTHER-QC";
    private static final LocalDate DATE = LocalDate.of(2026, 11, 22);

    @Autowired private JdbcTemplate jdbc;
    @Autowired private ProcessCheckService service;
    @MockBean private ProcessSecretAggregateExclusions aggregateExclusions;

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @BeforeEach
    void createFixtures() {
        // The JDBC fixtures and repository read share the test transaction and its PostgreSQL temp tables.
        jdbc.execute("""
                CREATE TEMP TABLE processing_stage_records (
                    id bigint PRIMARY KEY, factory_id text NOT NULL, production_batch_id bigint NOT NULL,
                    stage_type text NOT NULL, stage_name text, start_time timestamp,
                    created_at timestamp NOT NULL DEFAULT '2026-11-22 14:00:00', deleted_at timestamp,
                    operator_name text, input_weight numeric(12,3), output_weight numeric(12,3),
                    pass_count int, fail_count int, product_temperature numeric(5,2), notes text
                )
                """);
        jdbc.execute("""
                CREATE TEMP TABLE production_batches (
                    id bigint PRIMARY KEY, factory_id text NOT NULL, batch_number text NOT NULL,
                    product_type_id text NOT NULL, product_name text, production_plan_id text, deleted_at timestamp
                )
                """);
        jdbc.execute("""
                CREATE TEMP TABLE product_types (id text PRIMARY KEY, factory_id text NOT NULL,
                    name text NOT NULL, deleted_at timestamp)
                """);
        when(aggregateExclusions.forCurrentCaller(FACTORY, "quality process checks"))
                .thenReturn(ProcessSecretAggregateExclusions.Scope.EMPTY);
        when(aggregateExclusions.forCurrentCaller(OTHER, "quality process checks"))
                .thenReturn(ProcessSecretAggregateExclusions.Scope.EMPTY);
    }

    @Test
    void listsOnlyFourQualityTypesAndKeepsWeightsAndPagination() {
        batch(1, FACTORY, "P-01", "P1", "plan-open", false);
        stage(11, FACTORY, 1, INSPECTION, DATE.atStartOfDay(), false);
        stage(12, FACTORY, 1, QUALITY_CHECK, DATE.atTime(14, 0), false);
        stage(13, FACTORY, 1, METAL_DETECTION, DATE.atTime(13, 0), false);
        stage(14, FACTORY, 1, WEIGHT_CHECK, null, false);
        stage(15, FACTORY, 1, PACKAGING, DATE.atTime(14, 0), false);
        jdbc.update("""
                UPDATE processing_stage_records SET stage_name = '抽样称重', operator_name = '质检员甲',
                       input_weight = 0, output_weight = 0.135, pass_count = 1,
                       product_temperature = 15.5, notes = '称重备注'
                WHERE id = 14
                """);
        jdbc.update("INSERT INTO product_types (id, factory_id, name) VALUES ('P1', ?, '产品一')", FACTORY);

        var first = service.list(FACTORY, null, null, null, null, null, 1, 2);
        assertThat(first.records().getTotalElements()).isEqualTo(4);
        assertThat(first.records().getTotalPages()).isEqualTo(2);
        assertThat(first.records().getContent()).extracting(ProcessCheckResponse.Row::id).containsExactly(14L, 12L);
        var second = service.list(FACTORY, DATE, DATE, null, null, null, 2, 2);
        assertThat(second.records().getContent()).extracting(ProcessCheckResponse.Row::type)
                .containsExactly(METAL_DETECTION, INSPECTION);
        assertThat(counts(first)).containsExactlyInAnyOrderEntriesOf(Map.of(
                INSPECTION, 1L, QUALITY_CHECK, 1L, METAL_DETECTION, 1L, WEIGHT_CHECK, 1L));
        assertThat(counts(second)).isEqualTo(counts(first));

        var weighed = first.records().getContent().getFirst();
        assertThat(weighed.typeName()).isEqualTo("称重检测");
        assertThat(weighed.checkedAt()).isEqualTo(DATE.atTime(14, 0));
        assertThat(weighed.batchNumber()).isEqualTo("P-01");
        assertThat(weighed.productName()).isEqualTo("产品一");
        assertThat(weighed.stageName()).isEqualTo("抽样称重");
        assertThat(weighed.operatorName()).isEqualTo("质检员甲");
        assertThat(weighed.inputWeight()).isEqualByComparingTo("0");
        assertThat(weighed.outputWeight()).isEqualByComparingTo("0.135");
        assertThat(weighed.passCount()).isEqualTo(1);
        assertThat(weighed.failCount()).isNull();
        assertThat(weighed.productTemperature()).isEqualByComparingTo("15.5");
        assertThat(weighed.notes()).isEqualTo("称重备注");
        var missing = first.records().getContent().get(1);
        assertThat(missing.inputWeight()).isNull();
        assertThat(missing.outputWeight()).isNull();
        assertThat(missing.stageName()).isNull();
    }

    @Test
    void excludesOtherFactoriesMismatchedBatchesAndSoftDeletesFromRowsAndCounts() {
        batch(1, FACTORY, "LOCAL", "P1", null, false);
        batch(2, OTHER, "FOREIGN", "P2", null, false);
        batch(3, FACTORY, "DELETED", "P1", null, true);
        stage(11, FACTORY, 1, WEIGHT_CHECK, DATE.atStartOfDay(), false);
        stage(12, OTHER, 2, WEIGHT_CHECK, DATE.atStartOfDay(), false);
        stage(13, FACTORY, 2, QUALITY_CHECK, DATE.atStartOfDay(), false);
        stage(14, OTHER, 1, QUALITY_CHECK, DATE.atStartOfDay(), false);
        stage(15, FACTORY, 1, INSPECTION, DATE.atStartOfDay(), true);
        stage(16, FACTORY, 3, METAL_DETECTION, DATE.atStartOfDay(), false);
        jdbc.update("INSERT INTO product_types (id, factory_id, name) VALUES ('P1', ?, '他厂产品名')", OTHER);

        var local = service.list(FACTORY, null, null, null, null, null, 1, 20);
        assertThat(local.records().getContent()).extracting(ProcessCheckResponse.Row::id).containsExactly(11L);
        assertThat(local.records().getContent().getFirst().productName()).isNull();
        assertThat(local.records().getTotalElements()).isEqualTo(1);
        assertThat(counts(local)).containsExactlyInAnyOrderEntriesOf(Map.of(
                WEIGHT_CHECK, 1L, INSPECTION, 0L, METAL_DETECTION, 0L, QUALITY_CHECK, 0L));
        var foreign = service.list(OTHER, null, null, null, null, null, 1, 20);
        assertThat(foreign.records().getContent()).extracting(ProcessCheckResponse.Row::id).containsExactly(12L);
        assertThat(foreign.records().getTotalElements()).isEqualTo(1);
    }

    @Test
    void appliesEveryFilterAndSecretExclusionsToRowsAndCounts() {
        batch(1, FACTORY, "LOT_01", "P1", "plan-open", false);
        batch(2, FACTORY, "LOTX02", "P1", null, false);
        batch(3, FACTORY, "LOT_03", "P2", null, false);
        batch(4, FACTORY, "LOT_04", "P1", "plan-hidden", false);
        batch(5, FACTORY, "LOT_05", "P-SECRET", null, false);
        stage(11, FACTORY, 1, WEIGHT_CHECK, DATE.plusDays(1).atStartOfDay().minusNanos(1000), false);
        stage(12, FACTORY, 1, WEIGHT_CHECK, DATE.minusDays(1).atTime(23, 59), false);
        stage(13, FACTORY, 1, WEIGHT_CHECK, DATE.plusDays(1).atStartOfDay(), false);
        stage(14, FACTORY, 1, INSPECTION, DATE.atStartOfDay(), false);
        stage(15, FACTORY, 2, WEIGHT_CHECK, DATE.atStartOfDay(), false);
        stage(16, FACTORY, 3, WEIGHT_CHECK, DATE.atStartOfDay(), false);
        stage(17, FACTORY, 4, WEIGHT_CHECK, DATE.atStartOfDay(), false);
        stage(18, FACTORY, 5, WEIGHT_CHECK, DATE.atStartOfDay(), false);
        when(aggregateExclusions.forCurrentCaller(FACTORY, "quality process checks"))
                .thenReturn(new ProcessSecretAggregateExclusions.Scope(List.of("P-SECRET"), List.of("plan-hidden")));

        var result = service.list(FACTORY, DATE, DATE, WEIGHT_CHECK, "P1", " lot_ ", 1, 20);
        assertThat(result.records().getContent()).extracting(ProcessCheckResponse.Row::id).containsExactly(11L);
        assertThat(result.records().getTotalElements()).isEqualTo(1);
        assertThat(counts(result)).containsExactlyInAnyOrderEntriesOf(Map.of(
                WEIGHT_CHECK, 1L, INSPECTION, 0L, METAL_DETECTION, 0L, QUALITY_CHECK, 0L));
        var all = service.list(FACTORY, null, null, null, null, null, 1, 20);
        assertThat(all.records().getContent()).extracting(ProcessCheckResponse.Row::id)
                .containsExactlyInAnyOrder(11L, 12L, 13L, 14L, 15L, 16L);
        assertThat(all.records().getTotalElements()).isEqualTo(6);
        assertThat(counts(all).get(WEIGHT_CHECK)).isEqualTo(5);
    }

    private static Map<ProcessingStageType, Long> counts(ProcessCheckResponse response) {
        return response.typeCounts().stream().collect(Collectors.toMap(
                ProcessCheckResponse.TypeCount::type, ProcessCheckResponse.TypeCount::count));
    }

    private void batch(long id, String factory, String number, String product, String plan, boolean deleted) {
        jdbc.update("""
                INSERT INTO production_batches (id, factory_id, batch_number, product_type_id, production_plan_id, deleted_at)
                VALUES (?, ?, ?, ?, ?, CASE WHEN ? THEN now() END)
                """, id, factory, number, product, plan, deleted);
    }

    private void stage(long id, String factory, long batch, ProcessingStageType type, LocalDateTime start, boolean deleted) {
        jdbc.update("""
                INSERT INTO processing_stage_records (id, factory_id, production_batch_id, stage_type, start_time, deleted_at)
                VALUES (?, ?, ?, ?, ?, CASE WHEN ? THEN now() END)
                """, id, factory, batch, type.name(), start, deleted);
    }
}
