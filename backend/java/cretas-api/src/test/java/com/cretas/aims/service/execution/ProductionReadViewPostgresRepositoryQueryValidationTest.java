package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.impl.production.ProductionBatchCountTool;
import com.cretas.aims.ai.tool.impl.production.ProductionReadWindow;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.controller.ProcessingController;
import com.cretas.aims.entity.UserModuleAccess;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.repository.UserModuleAccessRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.impl.UserModuleAccessServiceImpl;
import com.cretas.aims.ai.tool.impl.production.ProductionLineOutputRankTool;
import com.cretas.aims.ai.tool.impl.production.ProductionPlanOpenListTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.config.TimeNormalizationRules.TimeRange;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.ai.PreprocessedQuery;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.production.ProductionLineOutputReadService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=none", "spring.flyway.enabled=false"})
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@ContextConfiguration(classes = ProductionReadViewPostgresRepositoryQueryValidationTest.JpaConfig.class)
class ProductionReadViewPostgresRepositoryQueryValidationTest {
    private static final String FACTORY = "F006";
    private static final String SCHEMA = "b414_" + UUID.randomUUID().toString().replace("-", "");
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    private static final Clock NOVEMBER_CLOCK = Clock.fixed(Instant.parse("2026-11-25T02:00:00Z"), ZoneOffset.UTC);
    private static final AuthenticatedActor SAME = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,
            1707L, FACTORY, "viewer");
    private static final AuthenticatedActor FOREIGN = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,
            1708L, "FOREIGN", "viewer");
    private static final AuthenticatedActor PLATFORM = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN,
            1709L, null, "platform_admin");
    private AccessFixture access;

    @Autowired JdbcTemplate jdbc;
    @Autowired ProductionBatchRepository batches;
    @Autowired ProductionPlanRepository plans;
    @Autowired EntityManager entityManager;

    @Configuration(proxyBeanMethods = false)
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackageClasses = ProductionBatchRepository.class,
            includeFilters = @Filter(type = FilterType.ASSIGNABLE_TYPE,
                    classes = {ProductionBatchRepository.class, ProductionPlanRepository.class}))
    static class JpaConfig {}

    @BeforeEach
    void fixture() {
        jdbc.execute("TRUNCATE processing_stage_records, line_schedules, production_batches, production_lines, "
                + "scheduling_plans, production_plans, ai_intent_configs, factory_role_data_scopes");
        access = new AccessFixture(SAME, true, Set.of("production:read", "scheduling:read"), null);
    }

    @BeforeAll
    static void createSchema() throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA + "; SET search_path TO " + SCHEMA + "; " + """
                CREATE TABLE production_batches (
                    id bigint PRIMARY KEY, factory_id varchar NOT NULL, batch_number varchar, product_type_id varchar,
                    production_plan_id varchar, status varchar NOT NULL, batch_type varchar NOT NULL,
                    created_at timestamp, updated_at timestamp, start_time timestamp, end_time timestamp,
                    unit varchar, good_quantity numeric, quantity numeric, cost_incomplete boolean, deleted_at timestamp);
                CREATE TABLE processing_stage_records (
                    id bigint PRIMARY KEY, factory_id varchar, production_batch_id bigint REFERENCES production_batches(id),
                    stage_type varchar, created_at timestamp, updated_at timestamp);
                CREATE TABLE production_lines (
                    id varchar PRIMARY KEY, factory_id varchar, name varchar, created_at timestamp,
                    updated_at timestamp, deleted_at timestamp);
                CREATE TABLE scheduling_plans (
                    id varchar PRIMARY KEY, factory_id varchar, plan_date date, status varchar, created_at timestamp,
                    updated_at timestamp, deleted_at timestamp);
                CREATE TABLE line_schedules (
                    id varchar PRIMARY KEY, plan_id varchar REFERENCES scheduling_plans(id), production_plan_id varchar,
                    production_line_id varchar REFERENCES production_lines(id), batch_id bigint REFERENCES production_batches(id),
                    status varchar, version bigint, actual_start_time timestamp, actual_end_time timestamp);
                CREATE TABLE production_plans (
                    id varchar PRIMARY KEY, plan_number varchar, factory_id varchar, status varchar, created_by bigint,
                    planned_date date, product_type_id varchar, planned_quantity numeric, planned_unit varchar, vflag varchar,
                    is_locked boolean, skip_process_reporting boolean, self_approved boolean, created_at timestamp,
                    updated_at timestamp, deleted_at timestamp);
                CREATE TABLE ai_intent_configs (
                    id varchar(36) PRIMARY KEY, intent_code varchar UNIQUE, intent_name varchar, intent_category varchar,
                    tool_name varchar, sensitivity_level varchar, keywords jsonb, description text, priority int,
                    is_active boolean, business_type varchar, created_at timestamp, updated_at timestamp);
                CREATE TABLE factory_role_data_scopes (factory_id varchar, role_code varchar);
                """);
    }

    @AfterAll
    static void dropSchema() throws Exception {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private static void schemaSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(pgUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", ProductionReadViewPostgresRepositoryQueryValidationTest::pgUrl);
        r.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        r.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        r.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        r.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void completionDateAndCreationDateCountDifferentBatchSets(Entry entry) throws Exception {
        for (int i = 1; i <= 58; i++) {
            batch(i, FACTORY, i <= 6 ? "COMPLETED" : "PLANNED", "REGULAR",
                    "2026-11-10 12:00:00", i <= 6 ? "2026-11-20 12:00:00" : null,
                    "kg", 1, false, null);
        }
        batch(59, FACTORY, "COMPLETED", "REGULAR", "2026-10-01 00:00:00", "2026-12-01 00:00:00", "kg", 1, false, null);
        batch(60, "FOREIGN", "COMPLETED", "REGULAR", "2026-11-10 12:00:00", "2026-11-20 12:00:00", "kg", 1, false, null);
        batch(61, FACTORY, "COMPLETED", "REGULAR", "2026-11-10 12:00:00", "2026-11-20 12:00:00", "kg", 1, true, null);
        batch(62, FACTORY, "COMPLETED", "CLERK_WIP", "2026-11-10 12:00:00", "2026-11-20 12:00:00", "kg", 1, false, null);
        batch(63, FACTORY, "PLANNED", "REGULAR", "2026-10-01 00:00:00", "2026-11-20 12:00:00", "kg", 1, false, null);
        batch(64, FACTORY, "COMPLETED", "REGULAR", "2026-10-20 12:00:00", "2026-11-20 12:00:00", "kg", 1, false, null);
        batch(65, FACTORY, "PLANNED", "REGULAR", "2026-11-20 12:00:00", null, "kg", 1, false, null);
        var decemberClock = Clock.fixed(Instant.parse("2026-12-10T02:00:00Z"), ZoneOffset.UTC);
        var tool = new ProductionBatchCountTool(batches, access.modules, decemberClock);
        JsonNode created = execute(tool, "PRODUCTION_BATCH_COUNT_QUERY", "2026年11月创建了多少生产批次",
                Map.of(), entry, true, "2026-11-01", "2026-11-30");
        JsonNode completed = execute(tool, "PRODUCTION_BATCH_COUNT_QUERY", "2026年11月完工了多少生产批次",
                Map.of("dateField", "completed"), entry, true, "2026-11-01", "2026-11-30");
        assertThat(created.findValue("batchCount").asLong()).isEqualTo(59);
        assertThat(created.findValue("dateAxis").asText()).isEqualTo("createdAt");
        assertThat(completed.findValue("batchCount").asLong()).isEqualTo(7);
        assertThat(completed.findValue("dateAxis").asText()).isEqualTo("endTime");
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void monthlyCountUsesCreatedTimestampAndCountsEachBatchOnce(Entry entry) throws Exception {
        batch(1, FACTORY, "COMPLETED", "REGULAR", "2026-11-01 00:00:00", "2026-12-02 12:00:00", "kg", 10, false, null);
        batch(2, FACTORY, "PLANNED", "REGULAR", "2026-11-30 23:59:59.999999", null, "kg", 0, false, null);
        batch(3, FACTORY, "COMPLETED", "REGULAR", "2026-12-01 00:00:00", "2026-11-30 10:00:00", "kg", 10, false, null);
        batch(4, FACTORY, "COMPLETED", "REGULAR", "2026-10-31 23:59:59.999999", "2026-11-10 10:00:00", "kg", 8, false, null);
        batch(5, FACTORY, "COMPLETED", "REGULAR", "2026-11-02 10:00:00", "2026-11-05 10:00:00", "kg", 90, true, null);
        batch(6, FACTORY, "CANCELLED", "REGULAR", "2026-11-02 10:00:00", "2026-11-05 10:00:00", "kg", 90, false, null);
        batch(7, "FOREIGN", "PLANNED", "REGULAR", "2026-11-29 10:00:00", null, "kg", 0, false, null);
        batch(8, FACTORY, "COMPLETED", "CLERK_WIP", "2026-11-02 10:00:00", "2026-11-05 10:00:00", "kg", 90, false, null);
        jdbc.update("""
                INSERT INTO processing_stage_records
                  (id, factory_id, production_batch_id, stage_type, created_at, updated_at)
                VALUES (101, ?, 1, 'SLICING', now(), now()), (102, ?, 1, 'PACKAGING', now(), now())
                """, FACTORY, FACTORY);

        var tool = new ProductionBatchCountTool(batches, access.modules, NOVEMBER_CLOCK);
        JsonNode result = execute(tool, "PRODUCTION_BATCH_COUNT_QUERY", "本月一共做了多少批",
                Map.of(), entry, true, "2026-11-01", "2026-11-30");
        assertThat(result.findValue("batchCount").asLong()).isEqualTo(2);
        var pageComparison = jdbc.queryForMap("""
                WITH page_rows AS (
                    SELECT id, status, batch_type
                    FROM production_batches
                    WHERE factory_id = ? AND deleted_at IS NULL
                      AND created_at >= TIMESTAMP '2026-11-01' AND created_at < TIMESTAMP '2026-12-01'
                )
                SELECT count(DISTINCT id) AS all_rows,
                       count(DISTINCT id) FILTER (WHERE status <> 'CANCELLED' AND batch_type <> 'CLERK_WIP') AS filtered
                FROM page_rows
                """, FACTORY);
        assertThat(pageComparison).containsEntry("all_rows", 4L)
                .containsEntry("filtered", result.findValue("batchCount").asLong());
        assertThat(result.findValue("dateAxis").asText()).isEqualTo("createdAt");
        assertThat(result.findValue("startDate").asText()).isEqualTo("2026-11-01");
        assertThat(result.findValue("endDate").asText()).isEqualTo("2026-11-30");
        assertThat(result.path("formattedText").asText())
                .contains("2026-11-01", "2026-11-30", "按批次创建时间", "2 个", "内部在制", "批次页全部列表").doesNotContain("本周", "kg");
    }

    @ParameterizedTest
    @EnumSource(value = Entry.class, names = {"EXECUTE", "STREAM"})
    void dailyBatchCountMatchesTheCreatedDateQuery(Entry entry) throws Exception {
        batch(11, FACTORY, "COMPLETED", "REGULAR", "2026-11-25 00:00:00", null, "kg", 18, false, null);
        batch(12, FACTORY, "PLANNED", "REGULAR", "2026-11-25 23:59:59.999999", null, "kg", 12, false, null);
        batch(13, FACTORY, "CANCELLED", "REGULAR", "2026-11-25 04:00:00", null, "kg", 9, false, null);
        batch(14, FACTORY, "PLANNED", "CLERK_WIP", "2026-11-25 05:00:00", null, "kg", 23, false, null);
        batch(15, FACTORY, "PLANNED", "REGULAR", "2026-11-26 00:00:00", null, "kg", 10, false, null);
        batch(16, "FOREIGN", "PLANNED", "REGULAR", "2026-11-25 08:00:00", null, "kg", 10, false, null);

        Long expected = jdbc.queryForObject("""
                SELECT count(*) FROM production_batches
                WHERE factory_id = 'F006' AND deleted_at IS NULL
                  AND status <> 'CANCELLED' AND batch_type <> 'CLERK_WIP'
                  AND created_at >= TIMESTAMP '2026-11-25' AND created_at < TIMESTAMP '2026-11-26'
                """, Long.class);
        assertThat(expected).isEqualTo(2);
        var tool = new ProductionBatchCountTool(batches, access.modules, NOVEMBER_CLOCK);
        for (String question : List.of("今天生产了几批", "今天开了几个批次")) {
            JsonNode result = execute(tool, "PRODUCTION_BATCH_COUNT_QUERY", question, Map.of(), entry, true,
                    "2026-11-25", "2026-11-25");
            assertThat(result.findValue("batchCount").asLong()).isEqualTo(expected);
            assertThat(result.findValue("dateAxis").asText()).isEqualTo("createdAt");
        }
    }

    @Test
    void lineRankingUsesActualAttributionAndDoesNotCompareUnits() throws Exception {
        line("A", "一线");
        line("B", "二线");
        batch(11, FACTORY, "COMPLETED", "REGULAR", "2026-10-01 00:00:00", "2026-11-16 12:00:00", "kg", 12, false, null);
        batch(12, FACTORY, "COMPLETED", "REGULAR", "2026-11-16 00:00:00", "2026-11-22 23:59:59.999999", "kg", 8, false, null);
        batch(13, FACTORY, "COMPLETED", "REGULAR", "2026-11-19 00:00:00", "2026-11-22 12:00:00", "箱", 200, false, null);
        batch(14, FACTORY, "COMPLETED", "REGULAR", "2026-11-16 00:00:00", "2026-11-22 12:00:00", "kg", 600, false, null);
        batch(15, FACTORY, "COMPLETED", "REGULAR", "2026-11-16 00:00:00", "2026-11-23 00:00:00", "kg", 900, false, null);
        batch(16, FACTORY, "COMPLETED", "REGULAR", "2026-11-16 00:00:00", "2026-11-22 17:00:00", "kg", 1000, false, null);
        batch(17, FACTORY, "COMPLETED", "REGULAR", "2026-11-16 00:00:00", "2026-11-22 17:00:00", "kg", 1, false, "APS-17");
        schedule("S11", "A", 11, true);
        schedule("S11b", "A", 11, true);
        schedule("S12", "B", 12, true);
        schedule("S13", "B", 13, true);
        schedule("S14", "B", 14, false);
        schedule("S15", "B", 15, true);
        schedule("S16A", "A", 16, true);
        schedule("S16B", "B", 16, true);
        planSchedule("APS-S17", "APS-17", "A", "2026-11-16 08:00:00", "2026-11-16 10:00:00");

        var exclusions = mock(ProcessSecretAggregateExclusions.class);
        when(exclusions.forCurrentCaller(FACTORY, "production_line_output_rank"))
                .thenReturn(ProcessSecretAggregateExclusions.Scope.EMPTY);
        var tool = new ProductionLineOutputRankTool(new ProductionLineOutputReadService(batches, exclusions), access.modules, NOVEMBER_CLOCK);
        JsonNode result = execute(tool, "PRODUCTION_LINE_OUTPUT_RANK", "上周哪条线出得最多",
                Map.of(), "2026-11-16", "2026-11-22");
        var ranks = result.findValue("rankingsByUnit");
        assertThat(ranks.path("kg").size()).isEqualTo(1);
        assertThat(ranks.path("kg").get(0).path("lineId").asText()).isEqualTo("A");
        assertThat(ranks.path("kg").get(0).path("quantity").decimalValue()).isEqualByComparingTo("13");
        assertThat(ranks.path("箱").get(0).path("lineId").asText()).isEqualTo("B");
        assertThat(result.findValue("topN").asInt()).isEqualTo(1);
        assertThat(result.path("formattedText").asText()).contains("无法确定跨单位的第一名");

        JsonNode full = execute(tool, "PRODUCTION_LINE_OUTPUT_RANK", "上周两条实际产线按合格产出排序",
                Map.of("topN", 2), "2026-11-16", "2026-11-22");
        assertThat(full.findValue("rankingsByUnit").path("kg").get(1).path("quantity").decimalValue())
                .isEqualByComparingTo("8");
        JsonNode empty = execute(tool, "PRODUCTION_LINE_OUTPUT_RANK", "上一周产线排行",
                Map.of(), "2026-11-09", "2026-11-15");
        assertThat(empty.findValue("rankingsByUnit").isEmpty()).isTrue();
        assertThat(empty.path("formattedText").asText()).contains("没有可排名的产出").doesNotContain("一线", "二线");
    }

    @Test
    void openPlansUseExistingFactoryAndCreatorScopeBeforeListingStatuses() throws Exception {
        plan("OPEN-PLANNED", FACTORY, "PLANNED", 11, false);
        plan("OPEN-PENDING", FACTORY, "PENDING", 11, false);
        plan("OPEN-WORK", FACTORY, "IN_PROGRESS", 11, false);
        plan("OPEN-PAUSED", FACTORY, "PAUSED", 11, false);
        plan("EXCLUDE-DRAFT", FACTORY, "PREPARED", 11, false);
        plan("EXCLUDE-COMPLETE", FACTORY, "COMPLETED", 11, false);
        plan("EXCLUDE-CANCELLED", FACTORY, "CANCELLED", 11, false);
        plan("EXCLUDE-REVERSAL", FACTORY, "PENDING_APPROVAL", 11, false);
        plan("EXCLUDE-DELETED", FACTORY, "PLANNED", 11, true);
        plan("EXCLUDE-OWNER", FACTORY, "PLANNED", 22, false);
        plan("EXCLUDE-FACTORY", "FOREIGN", "PLANNED", 11, false);
        var resolver = mock(DataScopeResolver.class);
        var service = planService(access, resolver);
        jdbc.update("INSERT INTO factory_role_data_scopes (factory_id, role_code) VALUES (?, ?)", FACTORY, SAME.role());
        var actorScope = DataScopeContext.builder().factoryId(FACTORY).userId(SAME.id()).roleCode(SAME.role())
                .scope(DataScope.CUSTOM).build();
        when(resolver.resolve(SAME.id())).thenReturn(actorScope);
        when(resolver.resolveCreatedByChain(actorScope)).thenReturn(List.of(11L));

        JsonNode result = execute(new ProductionPlanOpenListTool(service, access.modules), "PRODUCTION_PLAN_OPEN_LIST",
                "哪些生产计划还没完成", Map.of());
        verify(resolver).resolveCreatedByChain(actorScope);
        assertThat(result.findValue("totalCount").asInt()).isEqualTo(4);
        assertThat(result.findValuesAsText("planNumber")).containsExactly(
                "OPEN-PAUSED", "OPEN-PENDING", "OPEN-PLANNED", "OPEN-WORK");
        assertThat(result.toString()).doesNotContain("EXCLUDE-", "actualMaterialCost", "unitCost");

    }

    @Test
    void additiveRegistrationIsIdempotentAndDoesNotChangeExistingConfig() {
        var script = new ClassPathResource("db/flyway/V20261125_414__production_read_view_intents.sql");
        jdbc.execute((java.sql.Connection connection) -> {
            ScriptUtils.executeSqlScript(connection, script);
            return null;
        });
        jdbc.update("UPDATE ai_intent_configs SET is_active = false WHERE intent_code = 'PRODUCTION_PLAN_OPEN_LIST'");
        jdbc.execute((java.sql.Connection connection) -> {
            ScriptUtils.executeSqlScript(connection, script);
            return null;
        });
        assertThat(jdbc.queryForList("SELECT tool_name FROM ai_intent_configs ORDER BY tool_name", String.class))
                .containsExactly("production_batch_count", "production_line_output_rank", "production_plan_open_list");
        assertThat(jdbc.queryForObject("SELECT is_active FROM ai_intent_configs WHERE intent_code = "
                + "'PRODUCTION_PLAN_OPEN_LIST'", Boolean.class)).isFalse();
    }

    private JsonNode execute(ToolExecutor tool, String code, String question, Map<String, Object> params,
                             String... dateRange) throws Exception {
        return execute(tool, code, question, params, Entry.WORKBENCH, true, dateRange);
    }

    private JsonNode execute(ToolExecutor tool, String code, String question, Map<String, Object> params,
                             Entry entry, boolean allowed, String... dateRange) throws Exception {
        return execute(tool, code, question, params, entry, allowed, true, dateRange);
    }

    private JsonNode execute(ToolExecutor tool, String code, String question, Map<String, Object> params,
                             Entry entry, boolean allowed, boolean bindActor, String... dateRange) throws Exception {
        var h = new StreamTurnCollectorEntryParityContractTest.Harness(StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
        try {
            h.useRealDispatch();
            h.actorOverride = access.actor;
            ReflectionTestUtils.setField(h.toolDispatch, "toolRbacEnforcer", access.rbac);
            when(h.priceView.maskedViewFor(any(), any())).thenAnswer(invocation -> invocation.getArgument(0));
            var formatter = new ResultFormatterServiceImpl();
            ReflectionTestUtils.setField(formatter, "priceView", h.priceView);
            when(h.formatter.formatAndSet(any(), any())).thenAnswer(
                    invocation -> formatter.formatAndSet(invocation.getArgument(0), invocation.getArgument(1)));
            ReflectionTestUtils.setField(tool, "objectMapper", MAPPER);
            var config = h.intent(code, code, tool.getToolName(), ToolExecutor.AccessMode.READ);
            config.setRequiredPermission(null);
            when(h.recognizer.hasPermission(code, access.actor.role())).thenReturn(config.getRequiredRoles() == null);
            when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            var decision = IntentMatchResult.builder().userInput(question).bestMatch(config)
                    .matchMethod(IntentMatchResult.MatchMethod.LLM).confidence(0.99)
                    .questionType(QuestionType.OPERATIONAL_COMMAND);
            if (dateRange.length != 0) {
                decision.preprocessedQuery(PreprocessedQuery.builder().originalInput(question).finalQuery(question)
                        .primaryTimeRange(TimeRange.of(LocalDate.parse(dateRange[0]).atStartOfDay(),
                                LocalDate.parse(dateRange[1]).atTime(23, 59, 59))).build());
            }
            h.recognizerAnswers(decision.build());
            var actor = h.actor();
            var jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
            when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
            var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                    h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
            Map<String, Object> body = new HashMap<>(Map.of("userInput", question, "context", params));
            if (entry != Entry.EXECUTE) body.put("mode", "READ");
            var requestBuilder = post("/api/mobile/{factory}/ai-intents/execute"
                            + (entry == Entry.STREAM ? "/stream" : ""), FACTORY)
                            .header("Authorization", "Bearer test-only")
                            .contentType("application/json").content(MAPPER.writeValueAsBytes(body));
            if (bindActor) requestBuilder.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
            var action = mvc.perform(requestBuilder).andExpect(status().isOk());
            String result;
            JsonNode response;
            if (entry == Entry.STREAM) {
                var exchange = action.andExpect(request().asyncStarted()).andReturn();
                exchange.getAsyncResult(10000);
                result = mvc.perform(asyncDispatch(exchange)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                var frame = Arrays.stream(result.split("\\R\\R"))
                        .filter(event -> event.startsWith("event:result") || event.startsWith("event:error"))
                        .findFirst().orElseThrow(() -> new AssertionError(result));
                var data = frame.lines().filter(line -> line.startsWith("data:")).findFirst().orElseThrow();
                response = MAPPER.readTree(data.substring("data:".length()));
            } else {
                result = action.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                response = MAPPER.readTree(result).path("data");
            }
            assertThat(h.recognitionCalls()).isEqualTo(1);
            if (!allowed) {
                assertThat(response.path("status").asText()).as(result).isIn("PERMISSION_DENIED", "NO_PERMISSION");
                return response;
            }
            assertThat(response.path("intentCode").asText()).as(result).isEqualTo(code);
            assertThat(response.path("status").asText()).as(result).isEqualTo("SUCCESS");
            if (dateRange.length != 0) {
                JsonNode read = response.path("metadata").path("readQuery");
                assertThat(read.path("toolName").asText()).isEqualTo(tool.getToolName());
                assertThat(read.path("params").path("startDate").asText()).isEqualTo(dateRange[0]);
                assertThat(read.path("params").path("endDate").asText()).isEqualTo(dateRange[1]);
            }
            return response;
        } finally {
            if (h.sse != null) h.sse.destroy();
        }
    }

    private enum Entry { EXECUTE, STREAM, WORKBENCH }

    private static final class AccessFixture {
        final AuthenticatedActor actor;
        final UserRepository users = mock(UserRepository.class);
        final FactoryConfigService factories = mock(FactoryConfigService.class);
        final UserModuleAccessServiceImpl userModules;
        final FactoryModuleAccess modules;
        final ToolRbacEnforcer rbac = new ToolRbacEnforcer();

        AccessFixture(AuthenticatedActor actor, boolean enabled, Set<String> granted,
                      UserModuleAccess.AccessType override) {
            this.actor = actor;
            when(factories.isModuleEnabled(eq(FACTORY), anyString())).thenReturn(enabled);
            var permissions = mock(PermissionService.class);
            when(permissions.hasAnyPermission(any(User.class), any(String[].class))).thenAnswer(call ->
                    Arrays.stream((String[]) call.getRawArguments()[1]).anyMatch(granted::contains));
            var overrides = mock(UserModuleAccessRepository.class);
            userModules = new UserModuleAccessServiceImpl(overrides, permissions);
            modules = new FactoryModuleAccess(factories, userModules, users);
            if (!actor.isPlatformAdmin()) {
                var user = new User();
                user.setId(actor.id());
                user.setRoleCode(actor.role());
                user.setFactoryId(actor.factoryId());
                user.setIsActive(true);
                when(users.findById(actor.id())).thenReturn(Optional.of(user));
                if (override != null) {
                    var row = new UserModuleAccess();
                    row.setAccessType(override);
                    when(overrides.findActive(eq(actor.factoryId()), eq(actor.id().toString()), anyString()))
                            .thenReturn(Optional.of(row));
                }
            }
            var guard = new ToolRbacGuard();
            ReflectionTestUtils.setField(guard, "userRepository", users);
            ReflectionTestUtils.setField(guard, "permissionService", permissions);
            ReflectionTestUtils.setField(rbac, "rbacGuard", guard);
        }
    }

    private ProductionPlanServiceImpl planService(AccessFixture fixture, DataScopeResolver resolver) {
        var service = new ProductionPlanServiceImpl(plans, batches, null, null, null, null, null,
                null, null, null, fixture.users, null, null, null);
        ReflectionTestUtils.setField(service, "businessRowScope", new BusinessRowScope(resolver, jdbc));
        ReflectionTestUtils.setField(service, "entityManager", entityManager);
        return service;
    }

    @ParameterizedTest
    @CsvSource({"missing,false", "disabled,false", "finance,false", "foreign,false", "platform,true", "ordinary,true"})
    void batchCountRespectsSameModuleAsBatchPage(String scenario, boolean allowed) throws Exception {
        batch(92, FACTORY, "COMPLETED", "REGULAR", "2026-11-20 07:00:00", "2026-11-20 12:00:00",
                "kg", 100, false, null);
        var actor = switch (scenario) {
            case "foreign" -> FOREIGN;
            case "platform" -> PLATFORM;
            default -> SAME;
        };
        Set<String> codes = switch (scenario) {
            case "missing" -> Set.of();
            case "finance" -> Set.of("finance:read");
            default -> Set.of("production:read");
        };
        access = new AccessFixture(actor, !scenario.equals("disabled"), codes, null);
        var page = new ModuleEnabledInterceptor(access.factories, access.userModules, access.users, MAPPER);
        var route = new HandlerMethod(mock(ProcessingController.class), ProcessingController.class
                .getMethod("getBatchesWithClerkWip", String.class, String.class, Long.class, Boolean.class,
                        String.class, Integer.class, Integer.class));
        var req = new MockHttpServletRequest("GET", "/api/mobile/" + FACTORY + "/processing/batches-with-clerk-wip");
        req.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        var pageResponse = new MockHttpServletResponse();
        assertThat(page.preHandle(req, pageResponse, route)).isEqualTo(allowed);
        assertThat(pageResponse.getStatus()).isEqualTo(allowed ? 200 : scenario.equals("disabled") ? 400 : 403);
        var tool = new ProductionBatchCountTool(batches, access.modules, NOVEMBER_CLOCK);
        var reply = execute(tool, "PRODUCTION_BATCH_COUNT_QUERY", "本月生产批次有几个",
                Map.of(), Entry.WORKBENCH, allowed, "2026-11-01", "2026-11-30");
        if (allowed) assertThat(reply.findValue("batchCount").asLong()).isEqualTo(1);
        else assertThat(reply.findValue("batchCount")).isNull();
    }

    @ParameterizedTest
    @EnumSource(Entry.class)
    void rankingAndOpenPlansCheckRbacAndModulesOnEveryEntry(Entry entry) throws Exception {
        line("A", "一线");
        batch(71, FACTORY, "COMPLETED", "REGULAR", "2026-11-20 08:00:00", "2026-11-20 12:00:00",
                "kg", 7, false, null);
        schedule("S71", "A", 71, true);
        plan("OPEN-ENTRY", FACTORY, "PLANNED", 11, false);
        for (String scenario : List.of("ordinary", "module-deny", "disabled", "finance", "foreign", "platform", "unbound")) {
            var actor = switch (scenario) {
                case "foreign" -> FOREIGN;
                case "platform" -> PLATFORM;
                default -> SAME;
            };
            Set<String> codes = scenario.equals("finance") ? Set.of("finance:read")
                    : Set.of("production:read", "scheduling:read");
            access = new AccessFixture(actor, !scenario.equals("disabled"), codes,
                    scenario.equals("module-deny") ? UserModuleAccess.AccessType.DENY : null);
            // The central production permission-code gate requires a factory user for ranking.
            boolean rankAllowed = scenario.equals("ordinary");
            boolean planAllowed = rankAllowed || scenario.equals("platform");
            var exclusions = mock(ProcessSecretAggregateExclusions.class);
            when(exclusions.forCurrentCaller(FACTORY, "production_line_output_rank"))
                    .thenReturn(ProcessSecretAggregateExclusions.Scope.EMPTY);
            var rank = new ProductionLineOutputRankTool(new ProductionLineOutputReadService(batches, exclusions),
                    access.modules, NOVEMBER_CLOCK);
            boolean bindActor = !scenario.equals("unbound");
            var rankReply = execute(rank, "PRODUCTION_LINE_OUTPUT_RANK", "上周哪条线出得最多",
                    Map.of(), entry, rankAllowed, bindActor, "2026-11-16", "2026-11-22");
            var resolver = mock(DataScopeResolver.class);
            when(resolver.resolve(actor.id())).thenReturn(DataScopeContext.builder().factoryId(actor.factoryId())
                    .userId(actor.id()).roleCode(actor.role()).scope(DataScope.ALL).build());
            var planTool = new ProductionPlanOpenListTool(planService(access, resolver), access.modules);
            var planReply = execute(planTool, "PRODUCTION_PLAN_OPEN_LIST", "哪些生产计划还没完成",
                    Map.of(), entry, planAllowed, bindActor);
            if (rankAllowed) {
                assertThat(rankReply.findValue("rankingsByUnit").path("kg").get(0).path("quantity").asInt()).isEqualTo(7);
            } else {
                assertThat(rankReply.findValue("rankingsByUnit")).isNull();
            }
            if (planAllowed) {
                assertThat(planReply.findValuesAsText("planNumber")).containsExactly("OPEN-ENTRY");
            } else {
                assertThat(planReply.findValue("items")).isNull();
                if (!bindActor) verifyNoInteractions(resolver);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"historical,false", "missing-start,false", "missing-end,false", "missing-schedule-end,false",
            "overlap,true", "ambiguous,false"})
    void planLevelScheduleRequiresProvableOverlap(String scenario, boolean ranked) {
        line("A", "一线");
        line("B", "二线");
        batch(91, FACTORY, "COMPLETED", "REGULAR", "2026-11-20 07:00:00", "2026-11-20 12:00:00",
                "kg", 100, false, "PLAN-REUSED");
        if (scenario.equals("missing-start")) jdbc.update("UPDATE production_batches SET start_time=NULL WHERE id=91");
        if (scenario.equals("missing-end")) jdbc.update("UPDATE production_batches SET end_time=NULL WHERE id=91");
        if (scenario.equals("historical")) {
            planSchedule("OLD", "PLAN-REUSED", "A", "2026-10-19 08:00:00", "2026-10-19 12:00:00");
        } else {
            planSchedule("S91", "PLAN-REUSED", "A", "2026-11-20 08:00:00",
                    scenario.equals("missing-schedule-end") ? null : "2026-11-20 10:00:00");
        }
        if (scenario.equals("ambiguous")) {
            planSchedule("S92", "PLAN-REUSED", "B", "2026-11-20 09:00:00", "2026-11-20 11:00:00");
        }
        var results = batches.rankCompletedLineOutput(FACTORY, LocalDate.of(2026, 11, 16).atStartOfDay(),
                LocalDate.of(2026, 11, 23).atStartOfDay(), List.of("__none__"), List.of("__none__"));
        if (ranked) {
            assertThat(results).singleElement().satisfies(row -> {
                assertThat(row.getLineId()).isEqualTo("A");
                assertThat(row.getQuantity()).isEqualByComparingTo("100");
            });
        } else {
            assertThat(results).as(scenario).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void historicalDirectScheduleWithOverwrittenStartUsesOnlySurvivingEvidence(boolean completesAgain) throws Exception {
        line("A", "一线");
        batch(203, FACTORY, "COMPLETED", "REGULAR", "2026-11-20 08:00:00", "2026-11-20 12:00:00",
                "kg", 43, false, null);
        directSchedule("S203", 203, "A", "2026-11-20 09:00:00", "2026-11-20 11:00:00");
        var before = rankWeek(ProcessSecretAggregateExclusions.Scope.EMPTY);
        assertThat(before.findValue("rankingsByUnit").path("kg").get(0).path("quantity").asInt()).isEqualTo(43);
        assertThat(before.findValue("unassignedBatchCount").asInt()).isZero();

        // Simulate persisted rows written before the duplicate-start guard was introduced.
        assertThat(jdbc.update("UPDATE line_schedules SET status=?, actual_start_time=?, actual_end_time=? WHERE id=?",
                completesAgain ? "completed" : "in_progress", LocalDateTime.parse("2026-11-20T13:00:00"),
                LocalDateTime.parse(completesAgain ? "2026-11-20T14:00:00" : "2026-11-20T11:00:00"), "S203"))
                .isEqualTo(1);

        var after = rankWeek(ProcessSecretAggregateExclusions.Scope.EMPTY);
        assertThat(after.findValue("unassignedBatchCount").asInt()).isEqualTo(completesAgain ? 1 : 0);
        if (completesAgain) {
            assertThat(after.findValue("rankingsByUnit").isEmpty()).isTrue();
            assertThat(after.path("formattedText").asText()).contains("另有 1 批没有可用的产线记录，未计入");
        } else {
            var line = after.findValue("rankingsByUnit").path("kg").get(0);
            assertThat(line.path("lineId").asText()).isEqualTo("A");
            assertThat(line.path("quantity").asInt()).isEqualTo(43);
            assertThat(after.path("formattedText").asText()).doesNotContain("没有可用的产线记录");
        }
    }

    @Test
    void oldDirectLineThatEndedByBatchStartDoesNotCreateAmbiguity() throws Exception {
        line("A", "旧线");
        line("B", "新线");
        batch(205, FACTORY, "COMPLETED", "REGULAR", "2026-11-20 08:00:00", "2026-11-20 12:00:00",
                "kg", 45, false, null);
        directSchedule("OLD", 205, "A", "2026-11-18 09:00:00", "2026-11-20 08:00:00");
        directSchedule("CURRENT", 205, "B", "2026-11-20 09:00:00", "2026-11-20 11:00:00");
        var result = rankWeek(ProcessSecretAggregateExclusions.Scope.EMPTY);
        assertThat(result.findValue("rankingsByUnit").path("kg").get(0).path("lineId").asText()).isEqualTo("B");
        assertThat(result.findValue("unassignedBatchCount").asInt()).isZero();
        assertThat(result.path("formattedText").asText()).doesNotContain("没有可用的产线记录");
    }

    @Test
    void hiddenProductsAndPlansAreExcludedFromUnassignedCount() throws Exception {
        batch(211, FACTORY, "COMPLETED", "REGULAR", "2026-11-20 08:00:00", "2026-11-20 12:00:00",
                "kg", 12, false, null);
        batch(212, FACTORY, "COMPLETED", "REGULAR", "2026-11-20 08:00:00", "2026-11-20 12:00:00",
                "kg", 23, false, null);
        jdbc.update("UPDATE production_batches SET product_type_id='HIDDEN-PT' WHERE id=212");
        batch(213, FACTORY, "COMPLETED", "REGULAR", "2026-11-20 08:00:00", "2026-11-20 12:00:00",
                "箱", 34, false, "HIDDEN-PLAN");
        assertThat(rankWeek(ProcessSecretAggregateExclusions.Scope.EMPTY).findValue("unassignedBatchCount").asInt())
                .isEqualTo(3);
        var restricted = rankWeek(new ProcessSecretAggregateExclusions.Scope(List.of("HIDDEN-PT"), List.of("HIDDEN-PLAN")));
        assertThat(restricted.findValue("unassignedBatchCount").asInt()).isEqualTo(1);
        assertThat(restricted.path("formattedText").asText()).contains("另有 1 批没有可用的产线记录，未计入");
    }

    private JsonNode rankWeek(ProcessSecretAggregateExclusions.Scope scope) throws Exception {
        var exclusions = mock(ProcessSecretAggregateExclusions.class);
        when(exclusions.forCurrentCaller(FACTORY, "production_line_output_rank")).thenReturn(scope);
        var tool = new ProductionLineOutputRankTool(new ProductionLineOutputReadService(batches, exclusions),
                access.modules, NOVEMBER_CLOCK);
        return execute(tool, "PRODUCTION_LINE_OUTPUT_RANK", "上周哪条线出得最多",
                Map.of(), "2026-11-16", "2026-11-22");
    }

    private void directSchedule(String id, long batchId, String lineId, String start, String end) {
        scheduleHeader();
        jdbc.update("""
                INSERT INTO line_schedules (id, plan_id, production_line_id, batch_id, status, version,
                                            actual_start_time, actual_end_time)
                VALUES (?, 'SP', ?, ?, 'completed', 0, CAST(? AS timestamp), CAST(? AS timestamp))
                """, id, lineId, batchId, start, end);
    }

    @Test
    void factoryClockChoosesDecemberAtShanghaiMidnight() throws Exception {
        batch(93, FACTORY, "PLANNED", "REGULAR", "2026-12-01 00:00:00", null, "kg", 0, false, null);
        var boundary = Clock.fixed(Instant.parse("2026-11-30T16:00:00Z"), ZoneOffset.UTC);
        var tool = new ProductionBatchCountTool(batches, access.modules, boundary);
        var result = execute(tool, "PRODUCTION_BATCH_COUNT_QUERY", "查询生产批次数量", Map.of());
        assertThat(result.findValue("startDate").asText()).isEqualTo("2026-12-01");
        assertThat(result.findValue("batchCount").asLong()).isEqualTo(1);
    }

    @Test
    void shanghaiClockChoosesCrossYearNaturalWeek() {
        var boundary = Clock.fixed(Instant.parse("2026-12-31T16:00:00Z"), ZoneOffset.UTC);
        assertThat(ProductionReadWindow.today(boundary)).isEqualTo(LocalDate.of(2027, 1, 1));
        var week = ProductionReadWindow.resolve("week", null, null, ProductionReadWindow.today(boundary));
        assertThat(week.start()).isEqualTo(LocalDate.of(2026, 12, 28));
        assertThat(week.end()).isEqualTo(LocalDate.of(2027, 1, 3));
    }

    private void batch(long id, String factory, String status, String batchType, String created, String ended,
                       String unit, int good, boolean deleted, String plan) {
        jdbc.update("""
                INSERT INTO production_batches
                    (id, factory_id, batch_number, product_type_id, production_plan_id, status, batch_type,
                     created_at, updated_at, start_time, end_time, unit, good_quantity, quantity, cost_incomplete, deleted_at)
                VALUES (?, ?, ?, 'PT', ?, ?, ?, CAST(? AS timestamp), now(), CAST(? AS timestamp), CAST(? AS timestamp), ?, ?, 1, false,
                        CASE WHEN ? THEN now() END)
                """, id, factory, "B" + id, plan, status, batchType, created, created, ended, unit, good, deleted);
    }

    private void line(String id, String name) {
        jdbc.update("INSERT INTO production_lines (id, factory_id, name, created_at, updated_at) VALUES (?, ?, ?, now(), now())",
                id, FACTORY, name);
    }

    private void schedule(String id, String line, long batchId, boolean actual) {
        scheduleHeader();
        jdbc.update("""
                INSERT INTO line_schedules (id, plan_id, production_line_id, batch_id, status, version, actual_start_time)
                VALUES (?, 'SP', ?, ?, ?, 0, CASE WHEN ? THEN TIMESTAMP '2026-11-15 12:00:00' END)
                """, id, line, batchId, actual ? "completed" : "pending", actual);
    }

    private void scheduleHeader() {
        jdbc.update("""
                INSERT INTO scheduling_plans (id, factory_id, plan_date, status, created_at, updated_at)
                VALUES ('SP', ?, '2026-11-16', 'completed', now(), now()) ON CONFLICT (id) DO NOTHING
                """, FACTORY);
    }

    private void planSchedule(String id, String planId, String line, String from, String to) {
        scheduleHeader();
        jdbc.update("""
                INSERT INTO line_schedules
                    (id, plan_id, production_plan_id, production_line_id, status, version, actual_start_time, actual_end_time)
                VALUES (?, 'SP', ?, ?, 'completed', 0, CAST(? AS timestamp), CAST(? AS timestamp))
                """, id, planId, line, from, to);
    }

    private void plan(String number, String factory, String status, long creator, boolean deleted) {
        jdbc.update("""
                INSERT INTO production_plans (id, plan_number, factory_id, status, created_by, planned_date,
                    product_type_id, planned_quantity, planned_unit, vflag, is_locked, skip_process_reporting,
                    self_approved, created_at, updated_at, deleted_at)
                VALUES (?, ?, ?, ?, ?, ?, 'PT', 1, 'kg', 'UNCREATED', false, false, false,
                        now(), now(), CASE WHEN ? THEN now() END)
                """, number, number, factory, status, creator, LocalDate.of(2026, 11, 18), deleted);
    }
}
