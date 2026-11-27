package com.cretas.aims.integration;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.CostLaborReviewController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.PieceRateRule;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.WorkProcess;
import com.cretas.aims.entity.WorkType;
import com.cretas.aims.entity.config.FactoryCostSettings;
import com.cretas.aims.entity.enums.WorkProcessOutputMaterialKind;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.PieceRateRuleRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryCostSettingsRepository;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.yield.costview.CostLaborReviewExport;
import com.cretas.aims.service.yield.costview.CostLaborReviewService;
import com.cretas.aims.utils.ExcelUtil;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.Row.MissingCellPolicy;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=create", "spring.flyway.enabled=false"})
@ActiveProfiles("test")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@ContextConfiguration(classes = CostLaborReviewPostgresRepositoryQueryValidationTest.JpaConfig.class)
class CostLaborReviewPostgresRepositoryQueryValidationTest {
    private static final String SCHEMA = "cost_s6a_" + UUID.randomUUID().toString().replace("-", "");
    private static final String FACTORY = "F-S6A";
    private static final String OTHER = "F-S6A-OTHER";
    private static final LocalDate DATE = LocalDate.of(2026, 11, 27);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Configuration(proxyBeanMethods = false)
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackageClasses = ProductionReportRepository.class,
            includeFilters = @Filter(type = FilterType.ASSIGNABLE_TYPE, classes = {
                    ProductionReportRepository.class, PieceRateRuleRepository.class, FactoryCostSettingsRepository.class
            }))
    @Import({CostLaborReviewService.class, CostLaborReviewExport.class, ExcelUtil.class})
    static class JpaConfig {}

    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired CostLaborReviewService service;
    @Autowired CostLaborReviewExport export;
    @MockBean ProcessSecretAccessService secretAccess;
    @MockBean ProcessSecretAggregateExclusions secretExclusions;
    private final JwtUtil jwt = new JwtUtil();
    private MockMvc mvc;
    private long pieceId;
    private long hourlyId;
    private long segmentId;

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String pgUser() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci");
    }

    private static String pgPassword() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
    }

    @BeforeAll
    static void createSchema() throws Exception {
        try (var pg = DriverManager.getConnection(pgUrl(), pgUser(), pgPassword()); var sql = pg.createStatement()) {
            sql.execute("CREATE SCHEMA " + SCHEMA);
        }
    }

    @AfterAll
    static void dropSchema() throws Exception {
        try (var pg = DriverManager.getConnection(pgUrl(), pgUser(), pgPassword()); var sql = pg.createStatement()) {
            sql.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url", CostLaborReviewPostgresRepositoryQueryValidationTest::pgUrl);
        p.add("spring.datasource.username", CostLaborReviewPostgresRepositoryQueryValidationTest::pgUser);
        p.add("spring.datasource.password", CostLaborReviewPostgresRepositoryQueryValidationTest::pgPassword);
        p.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        p.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        p.add("spring.datasource.hikari.data-source-properties.stringtype", () -> "unspecified");
        p.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
        p.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        p.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @BeforeEach
    void setup() {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            if (count("production_reports") == 0) seed();
            else {
                pieceId = jdbc.queryForObject("SELECT id FROM production_reports WHERE labor_cost = 99999", Long.class);
                hourlyId = idFor("time");
                segmentId = idFor("segment");
            }
        });
        ReflectionTestUtils.setField(jwt, "secret", "disposable-labor-review-postgres-contract-20261127");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var auth = new JwtAuthInterceptor();
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var mobile = mock(MobileService.class);
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        for (long id : List.of(31L, 32L, 33L)) {
            User user = new User();
            user.setId(id);
            user.setFactoryId(FACTORY);
            user.setIsActive(true);
            user.setRoleCode("production_manager");
            when(users.findById(id)).thenReturn(Optional.of(user));
            when(permissions.hasAnyPermission(eq(user), eq(new String[]{"production:read"}))).thenReturn(id != 33L);
            when(permissions.hasPermission(user, "procurement:price:view")).thenReturn(id == 31L);
        }
        when(mobile.getUserFromToken(anyString())).thenAnswer(invocation -> {
            var dto = new UserDTO();
            dto.setId(jwt.getUserIdFromToken(invocation.getArgument(0)));
            return dto;
        });
        when(secretAccess.protectedProductTypeIds(FACTORY)).thenReturn(Set.of());
        mvc = MockMvcBuilders.standaloneSetup(new CostLaborReviewController(service, export,
                        new PriceMaskResolver(mobile, users, permissions)))
                .setMessageConverters(new org.springframework.http.converter.ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(JSON))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, JSON)).build();
    }

    @Test
    void classifiesReportsAndNeverInventsExternalMoney() throws Exception {
        var before = tableCounts();
        String json = request(FACTORY, "", 31, Map.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.amountsMasked").value(false))
                .andExpect(jsonPath("$.data.currency").value("CNY"))
                .andExpect(jsonPath("$.data.ruleTotal").value(138.0))
                .andExpect(jsonPath("$.data.externalTotal").isEmpty())
                .andExpect(jsonPath("$.data.differenceTotal").isEmpty())
                .andExpect(jsonPath("$.data.statusCounts.MATCHED").value(5))
                .andExpect(jsonPath("$.data.statusCounts.MISSING_HOURS").value(1))
                .andExpect(jsonPath("$.data.statusCounts.MISSING_UNIT").value(1))
                .andExpect(jsonPath("$.data.statusCounts.RULE_DISABLED").value(0))
                .andExpect(jsonPath("$.data.statusCounts.UNMATCHED_RULE").value(0))
                .andExpect(jsonPath("$.data.statusCounts.INCOMPARABLE_UNIT").value(5))
                .andExpect(jsonPath("$.data.statusCounts.NO_EXTERNAL_DATA").doesNotExist())
                .andExpect(jsonPath("$.data.externalStatusCounts.NO_EXTERNAL_DATA").value(12))
                .andReturn().getResponse().getContentAsString();
        var data = JSON.readTree(json).path("data");
        var rows = data.path("rows");
        assertThat(rows).hasSize(12);
        long ruleStatusTotal = 0;
        for (var count : data.path("statusCounts")) ruleStatusTotal += count.asLong();
        assertThat(ruleStatusTotal).isEqualTo(rows.size());
        for (var row : rows) {
            assertThat(row.path("externalStatus").asText()).isEqualTo("NO_EXTERNAL_DATA");
            assertThat(row.path("externalAmount").isNull()).isTrue();
            assertThat(row.path("difference").isNull()).isTrue();
            long id = row.path("reportId").asLong();
            if (id == pieceId) assertThat(row.path("ruleAmount").decimalValue()).isEqualByComparingTo("6");
            if (id == hourlyId) assertThat(row.path("ruleAmount").decimalValue()).isEqualByComparingTo("75");
            if (id == segmentId) {
                assertThat(row.path("personHours").decimalValue()).isEqualByComparingTo("0.9");
                assertThat(row.path("ruleAmount").decimalValue()).isEqualByComparingTo("45");
            }
        }
        assertThat(tableCounts()).isEqualTo(before);
    }

    @Test
    void higherPriorityGenericRuleWinsOverProductSpecificRule() throws Exception {
        request(FACTORY, "", 31, Map.of("productId", "S6A-SKU", "process", "Packing"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[1].reportId").value(pieceId))
                .andExpect(jsonPath("$.data.rows[1].ruleStatus").value("MATCHED"))
                .andExpect(jsonPath("$.data.rows[1].ruleAmount").value(6.0));
    }

    @Test
    void fallsBackToFactoryRulesWhenNeitherProductNorProcessMatches() throws Exception {
        request(FACTORY, "", 31, Map.of("productId", "S6A-SKU", "process", "expired"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows.length()").value(1))
                .andExpect(jsonPath("$.data.rows[0].ruleStatus").value("MATCHED"))
                .andExpect(jsonPath("$.data.rows[0].ruleAmount").value(6.0));
    }

    @Test
    void classifiesMissingAndInvalidPieceQuantitiesAndUnavailableRules() throws Exception {
        LocalDate laterDate = DATE.plusDays(1);
        request(FACTORY, "", 31, Map.of(), laterDate)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows.length()").value(5))
                .andExpect(jsonPath("$.data.statusCounts.MISSING_QUANTITY").value(1))
                .andExpect(jsonPath("$.data.statusCounts.INVALID_QUANTITY").value(2))
                .andExpect(jsonPath("$.data.statusCounts.RULE_DISABLED").value(1))
                .andExpect(jsonPath("$.data.statusCounts.UNMATCHED_RULE").value(1))
                .andExpect(jsonPath("$.data.externalStatusCounts.NO_EXTERNAL_DATA").value(5));
        var expectedStatuses = Map.of("missing-quantity", "MISSING_QUANTITY", "fractional", "INVALID_QUANTITY",
                "negative", "INVALID_QUANTITY", "disabled-later", "RULE_DISABLED", "expired-later", "UNMATCHED_RULE");
        for (var expected : expectedStatuses.entrySet()) {
            request(FACTORY, "", 31, Map.of("process", expected.getKey()), laterDate)
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].ruleStatus").value(expected.getValue()))
                    .andExpect(jsonPath("$.data.rows[0].ruleAmount").isEmpty());
        }
    }

    @Test
    void joinsTenantScopedTaskAndOrderAndSharesCombinedFiltersWithExport() throws Exception {
        request(FACTORY, "", 31, Map.of("process", "Legacy mixing")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows.length()").value(1))
                .andExpect(jsonPath("$.data.rows[0].processName").value("Legacy mixing"))
                .andExpect(jsonPath("$.data.rows[0].ruleStatus").value("INCOMPARABLE_UNIT"));
        request(FACTORY, "", 31, Map.of("productId", "missing-product")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows.length()").value(0));
        request(FACTORY, "", 31, Map.of("order", "missing-order")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows.length()").value(0));
        var filters = Map.of("process", "Packing", "productId", "S6A-SKU", "order", "S6A-ORDER-1");
        request(FACTORY, "", 31, filters).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows.length()").value(2))
                .andExpect(jsonPath("$.data.rows[1].reportId").value(pieceId))
                .andExpect(jsonPath("$.data.rows[1].orderNumber").value("S6A-ORDER-1"));
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes(31, filters)))) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(3);
            Map<String, String> metadata = new HashMap<>();
            workbook.getSheetAt(0).forEach(row -> metadata.put(
                    row.getCell(0).getStringCellValue(), row.getCell(1).getStringCellValue()));
            assertThat(metadata).containsEntry("工序筛选", "Packing")
                    .containsEntry("产品筛选", "S6A-SKU").containsEntry("工单筛选", "S6A-ORDER-1")
                    .containsEntry("截止报工日（含）", DATE.toString());
            assertThat(Instant.parse(metadata.get("数据时点（UTC）")))
                    .isBeforeOrEqualTo(Instant.parse(metadata.get("导出时间（UTC）")));
            var first = workbook.getSheetAt(1);
            var second = workbook.getSheetAt(2);
            assertThat(first.getSheetName()).isNotEqualTo(second.getSheetName());
            assertThat(List.of(first.getLastRowNum(), second.getLastRowNum())).containsExactly(1, 1);
            assertThat(first.getRow(1).getCell(0).getStringCellValue()).isEqualTo(Long.toString(idFor("packing")));
            assertThat(second.getRow(1).getCell(0).getStringCellValue()).isEqualTo(Long.toString(pieceId));
            assertThat(second.getRow(1).getCell(14).getNumericCellValue()).isEqualTo(6);
        }
    }

    @Test
    void masksJsonAndEveryWorkbookAmountCellButKeepsStatusAndHours() throws Exception {
        var before = tableCounts();
        request(FACTORY, "", 32, Map.of("process", "time")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows.length()").value(1))
                .andExpect(jsonPath("$.data.rows[0].ruleStatus").value("MATCHED"))
                .andExpect(jsonPath("$.data.rows[0].personHours").value(1.5))
                .andExpect(jsonPath("$.data.amountsMasked").value(true))
                .andExpect(jsonPath("$.data.ruleTotal").isEmpty())
                .andExpect(jsonPath("$.data.rows[0].ruleAmount").isEmpty());
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes(32, Map.of())))) {
            var ids = new ArrayList<String>();
            for (int i = 1; i < workbook.getNumberOfSheets(); i++) {
                var sheet = workbook.getSheetAt(i);
                for (int j = 1; j <= sheet.getLastRowNum(); j++) {
                    var row = sheet.getRow(j);
                    ids.add(row.getCell(0).getStringCellValue());
                    for (int col = 14; col <= 16; col++) {
                        var cell = row.getCell(col, MissingCellPolicy.RETURN_BLANK_AS_NULL);
                        if (cell != null) assertThat(cell.getCellType()).isEqualTo(CellType.BLANK);
                    }
                }
            }
            assertThat(ids).hasSize(12).doesNotHaveDuplicates().contains(Long.toString(hourlyId));
        }
        assertThat(tableCounts()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/export"})
    void rejectsDifferentFactoryAndMissingProductionGrant(String endpoint) throws Exception {
        request(OTHER, endpoint, 31, Map.of()).andExpect(status().isForbidden());
        request(FACTORY, endpoint, 33, Map.of()).andExpect(status().isForbidden());
        verifyNoInteractions(secretAccess);
    }

    @Test
    void protectedWorkOrderAndProductAreExcludedBeforeTotalsOrExport() throws Exception {
        var excluded = new ProcessSecretAggregateExclusions.Scope(List.of("S6A-SKU"), List.of("S6A-PLAN"));
        when(secretAccess.protectedProductTypeIds(FACTORY)).thenReturn(Set.of("S6A-SKU"));
        when(secretExclusions.forHidden(FACTORY, Set.of("S6A-SKU"))).thenReturn(
                new ProcessSecretAggregateExclusions.ProtectedScope(excluded, Set.of("S6A-SKU"), Map.of(), Set.of()));
        request(FACTORY, "", 31, Map.of("order", "S6A-ORDER-1")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.protectedReportsExcluded").value(true))
                .andExpect(jsonPath("$.data.rows.length()").value(0))
                .andExpect(jsonPath("$.data.ruleTotal").isEmpty());
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes(31, Map.of("order", "S6A-ORDER-1"))))) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(1);
        }
    }

    private ResultActions request(String factory, String suffix, long user, Map<String, String> filters) throws Exception {
        return request(factory, suffix, user, filters, DATE);
    }

    private ResultActions request(String factory, String suffix, long user, Map<String, String> filters, LocalDate date)
            throws Exception {
        var request = get("/api/mobile/{factoryId}/production/cost-labor-review" + suffix, factory)
                .header("Authorization", "Bearer " + token(user))
                .param("startDate", date.toString()).param("endDate", date.toString());
        filters.forEach(request::param);
        return mvc.perform(request);
    }

    private byte[] bytes(long user, Map<String, String> filters) throws Exception {
        return request(FACTORY, "/export", user, filters).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsByteArray();
    }

    private String token(long id) {
        return jwt.generateToken(id, FACTORY, "report-viewer", "production_manager");
    }

    private long idFor(String process) {
        return jdbc.queryForObject("SELECT id FROM production_reports WHERE process_category = ?", Long.class, process);
    }

    private long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }

    private List<Long> tableCounts() {
        return List.of("production_reports", "wage_calculation", "payroll_records", "piece_rate_rules",
                "factory_cost_settings", "production_batches", "production_plans").stream().map(this::count).toList();
    }

    private void seed() {
        for (String id : List.of(FACTORY, OTHER)) {
            var factory = new Factory();
            factory.setId(id);
            factory.setName(id);
            em.persist(factory);
        }
        em.persist(FactoryCostSettings.builder().factoryId(FACTORY).laborHourlyRate(new BigDecimal("50")).build());
        var product = new ProductType();
        product.setId("S6A-SKU");
        product.setFactoryId(FACTORY);
        product.setName("Demo SKU");
        product.setCode("SKU-1");
        product.setUnit("pcs");
        em.persist(product);
        var creator = new User();
        creator.setFactoryId(FACTORY);
        creator.setUsername("s6a-plan-creator");
        creator.setPasswordHash("fixture");
        creator.setRoleCode("production_manager");
        em.persist(creator);
        var plan = new ProductionPlan();
        plan.setId("S6A-PLAN");
        plan.setFactoryId(FACTORY);
        plan.setPlanNumber("S6A-ORDER-1");
        plan.setProductTypeId(product.getId());
        plan.setPlannedQuantity(BigDecimal.TEN);
        plan.setPlannedUnit("pcs");
        plan.setCreatedBy(creator.getId());
        em.persist(plan);
        var batch = new ProductionBatch();
        batch.setFactoryId(FACTORY);
        batch.setProductionPlanId(plan.getId());
        batch.setBatchNumber("S6A-BATCH");
        batch.setProductTypeId(product.getId());
        batch.setQuantity(BigDecimal.TEN);
        batch.setUnit("pcs");
        em.persist(batch);
        var process = new WorkProcess();
        process.setId("S6A-WP");
        process.setFactoryId(FACTORY);
        process.setProcessName("Packing");
        process.setProcessCategory("packing");
        process.setDefaultOutputMaterialKind(WorkProcessOutputMaterialKind.FINISHED_GOOD);
        em.persist(process);
        var task = new WorkProcessTask();
        task.setFactoryId(FACTORY);
        task.setProductionBatchId(batch.getId());
        task.setProductTypeId(product.getId());
        task.setWorkProcessId(process.getId());
        task.setProcessOrder(1);
        em.persist(task);

        var workType = WorkType.builder().id("S6A-WORK-TYPE").factoryId(FACTORY)
                .name("Packing work").typeCode("PACKING").typeName("Packing work").build();
        em.persist(workType);
        em.flush();
        addRule("packing", product.getId(), true, DATE, new BigDecimal("17"));
        em.persist(PieceRateRule.builder().factoryId(FACTORY).name("generic packing")
                .processStageType("packing").workTypeId(workType.getId()).priority(10)
                .effectiveFrom(DATE.minusDays(10)).effectiveTo(DATE).isActive(true)
                .tier1Rate(new BigDecimal("2")).build());
        addRule("disabled", null, false, DATE, BigDecimal.ONE);
        addRule("expired", null, true, DATE.minusDays(1), BigDecimal.ONE);
        var piece = report("piece", "YIELD", "件", 31L);
        piece.setWorkProcessTaskId(task.getId());
        piece.setProcessCategory(null);
        piece.setLaborCost(new BigDecimal("99999"));
        em.persist(piece);
        pieceId = piece.getId();
        var missingUnit = report("packing", "YIELD", null, 32L);
        missingUnit.setWorkProcessTaskId(task.getId());
        em.persist(missingUnit);
        var hours = report("time", "HOURS", null, 31L);
        hours.setTotalWorkMinutes(90);
        em.persist(hours);
        hourlyId = hours.getId();
        var segment = report("segment", "YIELD", null, 32L);
        segment.setReportKind("SEGMENT");
        segment.setLaborSegments(List.of(Map.of("startTime", "23:42", "endTime", "00:00", "headcount", 3)));
        em.persist(segment);
        segmentId = segment.getId();
        em.persist(report("no-hours", "HOURS", null, 32L));
        em.persist(report("disabled", "YIELD", "pcs", 32L));
        var expired = report("expired", "YIELD", "pcs", 31L);
        expired.setProductTypeId(product.getId());
        em.persist(expired);
        var historical = report("grams", "YIELD", "g", 31L);
        historical.setCustomFields(Map.of("processEntryProcessName", "Legacy mixing"));
        em.persist(historical);
        em.persist(report("individual", "YIELD", "个", 31L));
        em.persist(report("animal-count", "YIELD", "只", 31L));
        em.persist(report("box", "YIELD", "box", 31L));
        em.persist(report("case", "YIELD", "case", 31L));
        var nonLocal = report("foreign", "YIELD", "pcs", 32L);
        nonLocal.setFactoryId(OTHER);
        nonLocal.setWorkProcessTaskId(task.getId());
        em.persist(nonLocal);
        var outOfPeriod = report("previous-date", "YIELD", "pcs", 31L);
        outOfPeriod.setReportDate(DATE.minusDays(1));
        em.persist(outOfPeriod);
        var inputOnly = report("input-only", "YIELD", "pcs", 31L);
        inputOnly.setReportKind("INPUT");
        em.persist(inputOnly);
        var rejected = report("rejected", "YIELD", "pcs", 31L);
        rejected.setStatus(ProductionReport.Status.REJECTED);
        em.persist(rejected);

        addRule("disabled-later", null, false, DATE.plusDays(1), BigDecimal.ONE);
        addRule("expired-later", null, true, DATE, BigDecimal.ONE);
        for (String stage : List.of("missing-quantity", "fractional", "negative", "disabled-later", "expired-later")) {
            var later = report(stage, "YIELD", "pcs", 31L);
            later.setReportDate(DATE.plusDays(1));
            switch (stage) {
                case "missing-quantity" -> later.setGoodQuantity(null);
                case "fractional" -> later.setGoodQuantity(new BigDecimal("0.50"));
                case "negative" -> later.setGoodQuantity(BigDecimal.ONE.negate());
                default -> { }
            }
            em.persist(later);
        }
    }

    private void addRule(String stage, String product, boolean active, LocalDate until, BigDecimal rate) {
        em.persist(PieceRateRule.builder().factoryId(FACTORY).name(stage).processStageType(stage)
                .productTypeId(product).effectiveFrom(DATE.minusDays(10)).effectiveTo(until)
                .isActive(active).tier1Rate(rate).build());
    }

    private static ProductionReport report(String process, String type, String unit, long reporter) {
        return ProductionReport.builder().factoryId(FACTORY).workerId(reporter).reporterName("Reporter/Team")
                .reportDate(DATE).reportType(type).processCategory(process).outputUnit(unit)
                .goodQuantity("HOURS".equals(type) ? null : BigDecimal.valueOf(3))
                .outputQuantity("HOURS".equals(type) ? null : BigDecimal.valueOf(4)).build();
    }
}
