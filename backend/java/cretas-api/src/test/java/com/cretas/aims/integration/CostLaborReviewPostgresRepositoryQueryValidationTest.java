package com.cretas.aims.integration;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.CostLaborReviewController;
import com.cretas.aims.controller.CostLaborRateRuleController;
import com.cretas.aims.controller.CostLaborImportController;
import com.cretas.aims.controller.ProductionPlanController;
import com.cretas.aims.aspect.LoggableAspect;
import com.cretas.aims.audit.RequestAuditInterceptor;
import com.cretas.aims.audit.RequestAuditSupport;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.dto.yield.OrderCostBreakdownDTO;
import com.cretas.aims.entity.CostLaborRateRule;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.PieceRateRule;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.ProductionSettlement;
import com.cretas.aims.entity.ProductionSettlementOutputLine;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.WorkProcess;
import com.cretas.aims.entity.WorkType;
import com.cretas.aims.entity.config.FactoryCostSettings;
import com.cretas.aims.entity.config.UnitOfMeasurement;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.enums.WorkProcessOutputMaterialKind;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.finance.AccountingPeriod;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.CostLaborRateRuleRepository;
import com.cretas.aims.repository.WorkProcessRepository;
import com.cretas.aims.repository.MaterialPackagingHierarchyRepository;
import com.cretas.aims.repository.config.UnitOfMeasurementRepository;
import com.cretas.aims.repository.material.MaterialPackagingSpecRepository;
import com.cretas.aims.repository.unit.ProductUnitConversionRepository;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.PieceRateRuleRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionSettlementRepository;
import com.cretas.aims.repository.ProductionSettlementOutputLineRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.repository.finance.AccountingPeriodRepository;
import com.cretas.aims.repository.outsource.OutsourceOrderLineRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryCostSettingsRepository;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.datacenter.OperationLogService;
import com.cretas.aims.service.datacenter.impl.OperationLogServiceImpl;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.finance.ReturnedCostSynchronizationService;
import com.cretas.aims.service.finance.impl.AccountingPeriodServiceImpl;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.inventory.FinishedGoodsReservationLock;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.service.WageCalculationService;
import com.cretas.aims.service.yield.WeighingEntryRules;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.cretas.aims.service.yield.costview.CostLaborImportService;
import com.cretas.aims.service.yield.costview.CostLaborImportToken;
import com.cretas.aims.service.yield.costview.CostLaborImportWorkbook;
import com.cretas.aims.service.yield.costview.CostLaborReviewExport;
import com.cretas.aims.service.yield.costview.CostLaborReviewService;
import com.cretas.aims.service.yield.costview.CostLaborRateRuleService;
import com.cretas.aims.service.yield.OrderCostBreakdownService;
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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=create", "spring.flyway.enabled=false",
        "cretas.jwt.secret=disposable-labor-import-postgres-test-secret"})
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
    private static final String PLAN = "S6A-PLAN";
    private static final String SECOND = "S6B-SECOND";
    private static final String FOREIGN = "S6B-FOREIGN";
    private static final String IMPORT_PATH = "/api/mobile/{factoryId}/production/cost-labor-review/import";
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Configuration(proxyBeanMethods = false)
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackageClasses = ProductionReportRepository.class,
            includeFilters = @Filter(type = FilterType.ASSIGNABLE_TYPE, classes = {
                    ProductionReportRepository.class, PieceRateRuleRepository.class, FactoryCostSettingsRepository.class,
                    com.cretas.aims.repository.integration.ExternalSourceSnapshotRepository.class,
                    ProductionPlanRepository.class, ProductionBatchRepository.class, ProductTypeRepository.class,
                    ProductionSettlementRepository.class, ProductionSettlementOutputLineRepository.class,
                    FinishedGoodsBatchRepository.class, OperationLogRepository.class, AccountingPeriodRepository.class,
                    CostLaborRateRuleRepository.class, FactoryRepository.class, WorkProcessRepository.class,
                    UnitOfMeasurementRepository.class, OutsourceOrderLineRepository.class
            }))
    @Import({CostLaborReviewService.class, CostLaborRateRuleService.class, CostLaborReviewExport.class, CostLaborImportService.class,
            CostLaborImportWorkbook.class, CostLaborImportToken.class, ProductionCostConsistency.class,
            FinishedGoodsReservationLock.class, LoggableAspect.class, OperationLogServiceImpl.class})
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    @EnableAsync
    static class JpaConfig {
        @Bean
        ObjectMapper objectMapper() {
            return JSON;
        }

        @Bean
        UnitContractService unitContractService(UnitOfMeasurementRepository units) {
            return new UnitContractServiceImpl(units, mock(ProductUnitConversionRepository.class),
                    mock(MaterialPackagingHierarchyRepository.class), mock(MaterialPackagingSpecRepository.class));
        }

        @Bean
        org.springframework.core.task.SimpleAsyncTaskExecutor operationAuditExecutor() {
            return new org.springframework.core.task.SimpleAsyncTaskExecutor("labor-audit-test-");
        }

        // B325: ProductionPlanServiceImpl field-injects the recall guard; this labor-cost context never touches recall paths.
        @Bean
        com.cretas.aims.service.quality.FinishedGoodsRecallGuard finishedGoodsRecallGuard() {
            return mock(com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class);
        }

        @Bean
        ProductionPlanServiceImpl productionPlanService(ProductionPlanRepository plans,
                ProductionBatchRepository batches, ProductTypeRepository products) {
            return new ProductionPlanServiceImpl(plans, batches, null, null, null, products,
                    new ProductionPlanMapper(), mock(com.cretas.aims.repository.ConversionRepository.class),
                    null, null, null, null, null, null);
        }
    }

    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired CostLaborReviewService service;
    @Autowired CostLaborRateRuleService costRules;
    @Autowired CostLaborRateRuleRepository costRuleRepository;
    @Autowired PieceRateRuleRepository payrollRules;
    @Autowired CostLaborReviewExport export;
    @Autowired CostLaborImportService laborImport;
    @Autowired ProductionPlanService planService;
    @Autowired OperationLogService auditService;
    @Autowired AccountingPeriodRepository accountingPeriods;
    @MockBean com.cretas.aims.service.production.CompletionInspectionGuard completionInspectionGuard;
    @MockBean ProcessSecretAccessService secretAccess;
    @MockBean com.cretas.aims.service.integration.ExternalIntegrationService integrations;
    @Autowired com.cretas.aims.repository.integration.ExternalSourceSnapshotRepository snapshots;
    @MockBean ProcessSecretAggregateExclusions secretExclusions;
    @MockBean BusinessRowScope rowScope;
    @MockBean AccountingPeriodService periods;
    @MockBean InventoryLowStockEventPublisher lowStockEvents;
    @MockBean ReturnedCostSynchronizationService returnedCosts;
    @MockBean ProcessSecretLlmCostScope llmCostScope;
    @MockBean OrderCostBreakdownService breakdown;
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
            if (count("production_reports") == 0) {
                jdbc.execute("DROP TABLE cost_labor_rate_rules");
                jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
                    new ResourceDatabasePopulator(new ClassPathResource(
                            "db/flyway/V20261127_81__cost_labor_rate_rules.sql")).populate(connection);
                    return null;
                });
                seed();
            }
            else {
                jdbc.update("DELETE FROM cost_labor_rate_rules");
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
        for (long id : List.of(31L, 32L, 33L, 34L)) {
            User user = new User();
            user.setId(id);
            user.setFactoryId(FACTORY);
            user.setIsActive(true);
            user.setRoleCode("production_manager");
            when(users.findById(id)).thenReturn(Optional.of(user));
            when(users.findByIdAndFactoryId(id, FACTORY)).thenReturn(Optional.of(user));
            when(permissions.hasAnyPermission(eq(user), eq(new String[]{"production:read"}))).thenReturn(id != 33L);
            when(permissions.hasAnyPermission(eq(user), eq(new String[]{"production:read_write", "finance:read_write"})))
                    .thenReturn(id != 33L);
            when(permissions.hasPermission(user, "procurement:price:view")).thenReturn(id == 31L || id == 34L);
            when(permissions.hasPermission(user, "finance:read_write")).thenReturn(id == 31L);
        }
        when(mobile.getUserFromToken(anyString())).thenAnswer(invocation -> {
            var dto = new UserDTO();
            dto.setId(jwt.getUserIdFromToken(invocation.getArgument(0)));
            return dto;
        });
        when(secretAccess.protectedProductTypeIds(FACTORY)).thenReturn(Set.of());
        when(rowScope.creatorIds(FACTORY)).thenReturn(null);
        when(periods.getStatus(eq(FACTORY), anyInt(), anyInt())).thenReturn(AccountingPeriod.Status.OPEN);
        var prices = new PriceMaskResolver(mobile, users, permissions);
        mvc = MockMvcBuilders.standaloneSetup(new CostLaborReviewController(service, export, prices),
                        new CostLaborRateRuleController(costRules, prices),
                        new CostLaborImportController(laborImport, prices),
                        new ProductionPlanController(planService, mobile, null, null, null, null, null, prices,
                                null, null, null, null))
                .setMessageConverters(new org.springframework.http.converter.ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(JSON))
                .setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(auth, new RequestLocaleInterceptor(new FactoryLocaleResolver(users,
                        mock(FactorySettingsRepository.class))), new PermissionInterceptor(permissions, users, JSON),
                        new RequestAuditInterceptor(auditService))
                .build();
    }

    @Test
    void priceOnlyCannotSeeLaborAmountsButFinanceCan() throws Exception {
        var filters = Map.of("process", "Packing", "productId", "S6A-SKU");
        request(FACTORY, "", 34, filters).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.amountsMasked").value(true))
                .andExpect(jsonPath("$.data.rows[1].reportId").value(pieceId))
                .andExpect(jsonPath("$.data.rows[1].ruleAmount").isEmpty());
        request(FACTORY, "", 31, filters).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.amountsMasked").value(false))
                .andExpect(jsonPath("$.data.rows[1].ruleAmount").value(6));
    }

    @Test
    void emptyCostCatalogMarksPayrollFallbackInReviewAndExport() throws Exception {
        var filters = Map.of("process", "Packing", "productId", "S6A-SKU");
        request(FACTORY, "", 31, filters).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[1].reportId").value(pieceId))
                .andExpect(jsonPath("$.data.rows[1].ruleAmount").value(6))
                .andExpect(jsonPath("$.data.rows[1].ruleSource").value("PAYROLL_FALLBACK"));
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes(31, filters)))) {
            assertThat(workbook.getSheetAt(2).getRow(1).getCell(17).getStringCellValue())
                    .isEqualTo("计薪规则（未建成本规则）");
        }
    }

    @Test
    void copiedRulesPreservePayrollFieldsAndEditingCannotChangePayroll() throws Exception {
        var wage = new WageCalculationService(payrollRules, null, null, null);
        var before = tableCounts();
        var wageBefore = wage.calculatePieceRateWage(FACTORY, 31L, 3, "packing", "S6A-SKU", DATE);
        var originals = payrollRules.findByFactoryId(FACTORY);
        String path = "/api/mobile/{factoryId}/production/cost-labor-review/rules";
        mvc.perform(post(path + "/copy-from-payroll", FACTORY).header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.copied").value(originals.size()))
                .andExpect(jsonPath("$.data.keyFields[1]").value("sourcePayrollRuleId"));
        mvc.perform(post(path + "/copy-from-payroll", FACTORY).header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.copied").value(0))
                .andExpect(jsonPath("$.data.skipped").value(originals.size()));
        var copies = costRuleRepository.findByFactoryIdOrderByRuleIdAscRevisionDesc(FACTORY);
        assertThat(copies).hasSize(originals.size());
        for (var original : originals) {
            var copy = copies.stream().filter(r -> original.getId().equals(r.getSourcePayrollRuleId())).findFirst().orElseThrow();
            assertThat(java.util.Arrays.asList(copy.getFactoryId(), copy.getName(), copy.getDescription(),
                    copy.getProcessStageType(), copy.getPayrollWorkTypeId(), copy.getProductTypeId(), copy.getRate(),
                    copy.getTier1Threshold(), copy.getTier2Threshold(), copy.getTier2Rate(), copy.getTier3Rate(),
                    copy.getMaxTierCount(), copy.getPriority(), copy.getEffectiveFrom(), copy.getEffectiveTo(),
                    copy.getStatus().name(), copy.getBasis().name(), copy.getUnit()))
                    .containsExactlyElementsOf(java.util.Arrays.asList(original.getFactoryId(), original.getName(),
                            original.getDescription(), original.getProcessStageType(), original.getWorkTypeId(),
                            original.getProductTypeId(), original.getTier1Rate(), original.getTier1Threshold(),
                            original.getTier2Threshold(), original.getTier2Rate(), original.getTier3Rate(),
                            original.getMaxTierCount(), original.getPriority(), original.getEffectiveFrom(),
                            original.getEffectiveTo(), original.getIsActive() ? "ACTIVE" : "DISABLED", "PIECE", "件"));
        }
        var packing = copies.stream().filter(rule -> "generic packing".equals(rule.getName())).findFirst().orElseThrow();
        assertThat(packing.calculatePieceAmount(BigDecimal.valueOf(12)))
                .isEqualByComparingTo(wage.calculatePieceRateWage(FACTORY, 31L, 12, "packing", "S6A-SKU", DATE));
        assertThat(packing.getTier2Rate()).isEqualByComparingTo("3");
        assertThat(packing.getTier3Rate()).isEqualByComparingTo("5");
        LocalDate today = LocalDate.now(WeighingEntryRules.FACTORY_ZONE);
        var edit = new CostLaborRateRuleService.Edit(1, packing.getName(), null, "packing", null,
                CostLaborReviewService.Basis.PIECE, new BigDecimal("90"), "pcs", 10, today, null);
        mvc.perform(put(path + "/{ruleId}", FACTORY, packing.getRuleId())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31)).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(edit)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(2));
        assertThat(wage.calculatePieceRateWage(FACTORY, 31L, 3, "packing", "S6A-SKU", DATE))
                .isEqualByComparingTo(wageBefore);
        assertThat(wageBefore).isEqualByComparingTo("6");
        assertThat(tableCounts()).isEqualTo(before);
        var masked = mvc.perform(get(path, FACTORY).header(HttpHeaders.AUTHORIZATION, "Bearer " + token(32)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.amountsMasked").value(true))
                .andReturn().getResponse().getContentAsByteArray();
        var maskedCopy = StreamSupport.stream(JSON.readTree(masked).path("data").path("versions").spliterator(), false)
                .filter(version -> packing.getRuleId().toString().equals(version.path("ruleId").asText())
                        && version.path("version").asInt() == 1).findFirst().orElseThrow();
        for (String amountField : List.of("rate", "tier2Rate", "tier3Rate")) {
            assertThat(maskedCopy.path(amountField).isMissingNode() || maskedCopy.path(amountField).isNull()).isTrue();
        }
        mvc.perform(post(path, FACTORY).header(HttpHeaders.AUTHORIZATION, "Bearer " + token(33))
                        .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(edit)))
                .andExpect(status().isForbidden());
        mvc.perform(get(path, OTHER).header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31)))
                .andExpect(status().isForbidden());
        assertThat(count("cost_labor_rate_rules")).isEqualTo(originals.size() + 1L);
    }

    @Test
    void reviewUsesTheVersionEffectiveOnEachReportDate() throws Exception {
        LocalDate today = LocalDate.now(WeighingEntryRules.FACTORY_ZONE);
        LocalDate previous = today.minusDays(1);
        seedCostProbe(previous, today);
        try {
            var created = costRules.create(FACTORY, 31L, ruleEdit(null, "2", previous));
            var edited = costRules.edit(FACTORY, created.getRuleId(), 31L, ruleEdit(1, "4", today));
            assertThat(edited.getRevision()).isEqualTo(2);
            var filters = Map.of("process", "s6c-probe");
            request(FACTORY, "", 31, filters, previous).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].ruleAmount").value(6))
                    .andExpect(jsonPath("$.data.rows[0].costRuleVersion").value(1));
            request(FACTORY, "", 31, filters, today).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].ruleAmount").value(12))
                    .andExpect(jsonPath("$.data.rows[0].costRuleVersion").value(2));
        } finally {
            jdbc.update("DELETE FROM production_reports WHERE process_category = 's6c-probe'");
        }
    }

    @Test
    void reviewUsesPayrollPriorityAndSupportsHourlyAndLegacyUnits() throws Exception {
        costRules.create(FACTORY, 31L, ruleEdit(null, "90", DATE));
        var selected = costRules.create(FACTORY, 31L, new CostLaborRateRuleService.Edit(null, "Packing generic", "S6A-WP",
                null, null, CostLaborReviewService.Basis.PIECE, new BigDecimal("80"), "pcs", 80, DATE, null));
        costRules.create(FACTORY, 31L, new CostLaborRateRuleService.Edit(null, "Packing product lower priority", "S6A-WP",
                null, "S6A-SKU", CostLaborReviewService.Basis.PIECE, BigDecimal.ONE, "piece", 1, DATE, null));
        costRules.create(FACTORY, 31L, new CostLaborRateRuleService.Edit(null, "Packing product", "S6A-WP",
                null, "S6A-SKU", CostLaborReviewService.Basis.PIECE, new BigDecimal("4"), "pcs", 2, DATE, null));
        var hourly = costRules.create(FACTORY, 31L, new CostLaborRateRuleService.Edit(null, "Hourly", null,
                null, null, CostLaborReviewService.Basis.TIME, new BigDecimal("40"), "h", 0, DATE, null));
        request(FACTORY, "", 31, Map.of("productId", "S6A-SKU", "order", "S6A-ORDER-1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.rows[1].ruleAmount").value(240))
                .andExpect(jsonPath("$.data.rows[1].costRuleId").value(selected.getRuleId().toString()));
        request(FACTORY, "", 31, Map.of("process", "time")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].costRuleId").value(hourly.getRuleId().toString()))
                .andExpect(jsonPath("$.data.rows[0].ruleAmount").value(60));
        for (String process : List.of("grams", "individual", "animal-count", "box", "case")) {
            request(FACTORY, "", 31, Map.of("process", process)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].costRuleId").value(selected.getRuleId().toString()))
                    .andExpect(jsonPath("$.data.rows[0].ruleStatus").value("INCOMPARABLE_UNIT"))
                    .andExpect(jsonPath("$.data.rows[0].ruleAmount").isEmpty());
        }
    }

    @Test
    void hourlyCostRuleAppliesOnlyToCoveredReports() throws Exception {
        LocalDate date = DATE.plusDays(2);
        BigDecimal previousRate = jdbc.queryForObject(
                "SELECT labor_hourly_rate FROM factory_cost_settings WHERE factory_id = ?", BigDecimal.class, FACTORY);
        try {
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                jdbc.update("UPDATE factory_cost_settings SET labor_hourly_rate = ? WHERE factory_id = ?",
                        new BigDecimal("25"), FACTORY);
                var packing = report("s6c-hourly-packing", "HOURS", null, 31L);
                packing.setWorkProcessTaskId(em.find(ProductionReport.class, pieceId).getWorkProcessTaskId());
                var cutting = report("s6c-hourly-cutting", "HOURS", null, 31L);
                for (var entry : List.of(packing, cutting)) {
                    entry.setProductTypeId("S6A-SKU");
                    entry.setReportDate(date);
                    entry.setTotalWorkMinutes(60);
                    em.persist(entry);
                }
            });
            var packingRule = costRules.create(FACTORY, 31L, new CostLaborRateRuleService.Edit(null,
                    "Packing hourly", "S6A-WP", null, null, CostLaborReviewService.Basis.TIME,
                    new BigDecimal("40"), "h", 0, date, null));
            request(FACTORY, "", 31, Map.of("process", "s6c-hourly-packing"), date).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows.length()").value(1))
                    .andExpect(jsonPath("$.data.rows[0].ruleAmount").value(40))
                    .andExpect(jsonPath("$.data.rows[0].ruleSource").value("COST_RULE"))
                    .andExpect(jsonPath("$.data.rows[0].costRuleId").value(packingRule.getRuleId().toString()));
            request(FACTORY, "", 31, Map.of("process", "s6c-hourly-cutting"), date).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows.length()").value(1))
                    .andExpect(jsonPath("$.data.rows[0].ruleAmount").value(25))
                    .andExpect(jsonPath("$.data.rows[0].ruleSource").value("FACTORY_HOURLY_SETTINGS"))
                    .andExpect(jsonPath("$.data.rows[0].costRuleId").isEmpty());
        } finally {
            jdbc.update("DELETE FROM production_reports WHERE factory_id = ? AND process_category IN (?, ?)",
                    FACTORY, "s6c-hourly-packing", "s6c-hourly-cutting");
            jdbc.update("UPDATE factory_cost_settings SET labor_hourly_rate = ? WHERE factory_id = ?",
                    previousRate, FACTORY);
        }
    }

    @Test
    void copyingPayrollPreservesEveryReportAmount() throws Exception {
        LocalDate date = DATE.plusDays(2);
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            em.persist(PieceRateRule.builder().factoryId(FACTORY).name("s6c-parity-generic")
                    .effectiveFrom(date).effectiveTo(date).priority(10).tier1Rate(new BigDecimal("2")).build());
            em.persist(PieceRateRule.builder().factoryId(FACTORY).name("s6c-parity-product")
                    .processStageType("s6c-parity-packing").productTypeId("S6A-SKU")
                    .effectiveFrom(date).priority(5).tier1Rate(new BigDecimal("4")).build());
            em.persist(PieceRateRule.builder().factoryId(FACTORY).name("s6c-parity-null")
                    .processStageType("s6c-parity-null").effectiveFrom(date)
                    .priority(null).tier1Rate(new BigDecimal("7")).build());
            for (String process : List.of("packing", "null", "process-only", "factory-only", "time", "segment")) {
                String stage = switch (process) {
                    case "process-only" -> "s6c-parity-packing";
                    default -> "s6c-parity-" + process;
                };
                var report = report(stage, "time".equals(process) ? "HOURS" : "YIELD", "pcs", 31L);
                report.setReportDate("factory-only".equals(process) ? date.plusDays(1) : date);
                if (List.of("packing", "null", "factory-only").contains(process)) report.setProductTypeId("S6A-SKU");
                if ("time".equals(process)) report.setTotalWorkMinutes(90);
                if ("segment".equals(process)) {
                    report.setReportKind("SEGMENT");
                    report.setLaborSegments(List.of(Map.of("startTime", "23:42", "endTime", "00:00", "headcount", 3)));
                }
                em.persist(report);
            }
        });
        try {
            var filter = new CostLaborReviewService.Filter(date, date.plusDays(1), null, null, null);
            var before = service.review(FACTORY, filter, false);
            assertThat(before.rows()).hasSize(6);
            assertThat(before.rows()).extracting(row -> row.ruleAmount().intValueExact())
                    .containsExactlyInAnyOrder(6, 21, 12, 21, 75, 45);
            mvc.perform(post("/api/mobile/{factoryId}/production/cost-labor-review/rules/copy-from-payroll", FACTORY)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31)))
                    .andExpect(status().isOk());
            var after = service.review(FACTORY, filter, false);
            assertThat(after.rows()).hasSameSizeAs(before.rows());
            for (int index = 0; index < before.rows().size(); index++) {
                var original = before.rows().get(index);
                var copy = after.rows().get(index);
                assertThat(copy.reportId()).isEqualTo(original.reportId());
                assertThat(copy.ruleAmount()).as("复制金额 %s #%s", original.basis(), original.reportId())
                        .isEqualByComparingTo(original.ruleAmount());
                assertThat(copy.ruleStatus()).isEqualTo(original.ruleStatus());
                if (original.basis() == CostLaborReviewService.Basis.PIECE) {
                    assertThat(original.ruleSource()).isEqualTo(CostLaborReviewService.RuleSource.PAYROLL_FALLBACK);
                    assertThat(copy.ruleSource()).isEqualTo(CostLaborReviewService.RuleSource.COST_RULE);
                } else {
                    assertThat(original.ruleSource()).isEqualTo(CostLaborReviewService.RuleSource.FACTORY_HOURLY_SETTINGS);
                    assertThat(copy.ruleSource()).isEqualTo(original.ruleSource());
                }
            }
            assertThat(after.ruleTotal()).isEqualByComparingTo(before.ruleTotal());
            costRules.create(FACTORY, 31L, new CostLaborRateRuleService.Edit(null, "Future hourly", null, null,
                    null, CostLaborReviewService.Basis.TIME, new BigDecimal("40"), "h", 0, date.plusDays(1), null));
            assertThat(service.review(FACTORY, filter, false).rows()).isEqualTo(after.rows());
        } finally {
            jdbc.update("DELETE FROM production_reports WHERE process_category LIKE 's6c-parity-%'");
            jdbc.update("DELETE FROM piece_rate_rules WHERE name LIKE 's6c-parity-%'");
        }
    }

    @Test
    void reCopyReactivatesRevokedPayrollCopyWithoutDuplicatingItsRule() throws Exception {
        LocalDate today = LocalDate.now(WeighingEntryRules.FACTORY_ZONE);
        LocalDate previous = today.minusDays(1);
        new TransactionTemplate(transactions).executeWithoutResult(tx ->
                em.persist(PieceRateRule.builder().factoryId(FACTORY).name("s6c-recopy")
                        .processStageType("s6c-probe").effectiveFrom(previous).priority(10)
                        .tier1Rate(new BigDecimal("2")).build()));
        seedCostProbe(previous, today);
        try {
            String path = "/api/mobile/{factoryId}/production/cost-labor-review/rules";
            costRules.copyFromPayroll(FACTORY, 31L);
            var copies = costRuleRepository.findByFactoryIdOrderByRuleIdAscRevisionDesc(FACTORY);
            var copied = copies.stream()
                    .filter(rule -> "s6c-recopy".equals(rule.getName())).findFirst().orElseThrow();
            for (var copy : copies) {
                if (copy.getStatus() == CostLaborRateRule.Status.ACTIVE) {
                    mvc.perform(post(path + "/{ruleId}/revoke", FACTORY, copy.getRuleId())
                                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31))
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("""
                                            {"expectedVersion":1,"reason":"NO_LONGER_APPLIES"}
                                            """))
                            .andExpect(status().isOk());
                }
            }
            var filters = Map.of("process", "s6c-probe");
            request(FACTORY, "", 31, filters, today).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].ruleStatus").value("RULE_REVOKED"));
            var eligible = copies.stream().filter(copy -> copy.getStatus() == CostLaborRateRule.Status.ACTIVE
                    && (copy.getEffectiveTo() == null || !copy.getEffectiveTo().isBefore(today))).count();
            assertThat(costRules.copyFromPayroll(FACTORY, 31L).copied()).isEqualTo(Math.toIntExact(eligible));
            assertThat(costRules.copyFromPayroll(FACTORY, 31L).copied()).isZero();
            request(FACTORY, "", 31, filters, today).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].costRuleId").value(copied.getRuleId().toString()))
                    .andExpect(jsonPath("$.data.rows[0].costRuleVersion").value(3))
                    .andExpect(jsonPath("$.data.rows[0].ruleAmount").value(6));
            request(FACTORY, "", 31, filters, previous).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].costRuleVersion").value(1))
                    .andExpect(jsonPath("$.data.rows[0].ruleAmount").value(6));
        } finally {
            jdbc.update("DELETE FROM production_reports WHERE process_category = 's6c-probe'");
            jdbc.update("DELETE FROM piece_rate_rules WHERE name = 's6c-recopy'");
        }
    }

    @Test
    void revocationIsAuditableAndPreventsPreviousOrFutureVersionsFromMatching() throws Exception {
        LocalDate today = LocalDate.now(WeighingEntryRules.FACTORY_ZONE);
        LocalDate previous = today.minusDays(1);
        LocalDate future = today.plusDays(1);
        seedCostProbe(previous, today, future);
        try {
            var rule = costRules.create(FACTORY, 31L, ruleEdit(null, "2", previous));
            costRules.edit(FACTORY, rule.getRuleId(), 31L, ruleEdit(1, "4", future));
            String path = "/api/mobile/{factoryId}/production/cost-labor-review/rules";
            var revoke = post(path + "/{ruleId}/revoke", FACTORY, rule.getRuleId())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31)).contentType(MediaType.APPLICATION_JSON);
            mvc.perform(revoke.content("""
                    {"expectedVersion":2,"reason":"OTHER","detail":" "}
                    """)).andExpect(status().isBadRequest());
            mvc.perform(revoke.content("""
                    {"expectedVersion":2,"reason":"OTHER","detail":"Confirmed duplicate cost basis"}
                    """)).andExpect(status().isOk()).andExpect(jsonPath("$.data.version").value(3))
                    .andExpect(jsonPath("$.data.createdBy").value(31));
            mvc.perform(revoke.content("""
                    {"expectedVersion":2,"reason":"NO_LONGER_APPLIES"}
                    """)).andExpect(status().isConflict()).andExpect(jsonPath("$.actionHint").isNotEmpty());
            var filters = Map.of("process", "s6c-probe");
            request(FACTORY, "", 31, filters, previous).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].ruleAmount").value(6));
            for (var date : List.of(today, future)) {
                request(FACTORY, "", 31, filters, date).andExpect(status().isOk())
                        .andExpect(jsonPath("$.data.rows[0].ruleStatus").value("RULE_REVOKED"))
                        .andExpect(jsonPath("$.data.rows[0].revocationReason").value("OTHER"))
                        .andExpect(jsonPath("$.data.rows[0].revocationDetail").value("Confirmed duplicate cost basis"))
                        .andExpect(jsonPath("$.data.rows[0].ruleAmount").isEmpty())
                        .andExpect(jsonPath("$.data.rows[0].costRuleId").isEmpty());
            }
            mvc.perform(get(path, FACTORY).header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31)))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.versions.length()").value(3))
                    .andExpect(jsonPath("$.data.versions[0].status").value("REVOKED"))
                    .andExpect(jsonPath("$.data.versions[0].revocationReason").value("OTHER"))
                    .andExpect(jsonPath("$.data.versions[0].revocationDetail").value("Confirmed duplicate cost basis"))
                    .andExpect(jsonPath("$.data.versions[2].rate").value(2));
        } finally {
            jdbc.update("DELETE FROM production_reports WHERE process_category = 's6c-probe'");
        }
    }

    private void seedCostProbe(LocalDate... dates) {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            for (var date : dates) {
                var report = report("s6c-probe", "YIELD", "pcs", 31L);
                report.setReportDate(date);
                em.persist(report);
            }
        });
    }

    private static CostLaborRateRuleService.Edit ruleEdit(Integer version, String rate, LocalDate date) {
        return new CostLaborRateRuleService.Edit(version, "S6C test", null, null, null,
                CostLaborReviewService.Basis.PIECE, new BigDecimal(rate), "件", 0, date, null);
    }

    @Test
    void linksByProjectedPlanNumberProcessNameAndDateWithinTheVisibleScope() {
        when(integrations.hasActiveIntegration(FACTORY, com.cretas.aims.service.integration.ExternalSystem.BLACKLAKE))
                .thenReturn(true);
        var snapshot = com.cretas.aims.entity.integration.ExternalSourceSnapshot.builder()
                .factoryId(FACTORY).system("blacklake").dataset("project_cost_process").rowCount(1)
                .receivedAt(DATE.atTime(12, 0)).collectedAt(DATE.atTime(12, 0)).payloadSha256("a".repeat(64))
                .payload("""
                        [{"detailId":"1","costDate":"2026-11-27","workOrderCode":"S6A-ORDER-1",
                          "processName":"B506 mixing","laborAmount":"3.335","durationSeconds":"3600"}]
                        """).build();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            snapshots.saveAndFlush(snapshot);
            var entry = report("mix", "HOURS", null, 31L);
            entry.setWorkProcessTaskId(em.find(ProductionReport.class, pieceId).getWorkProcessTaskId());
            entry.setCustomFields(Map.of("processEntryProcessName", "B506 mixing"));
            entry.setTotalWorkMinutes(60);
            em.persist(entry);
            em.flush();
            var result = service.review(FACTORY, new CostLaborReviewService.Filter(
                    DATE, DATE, "B506 mixing", "", "S6A-ORDER-1"), false);
            assertThat(result.rows()).hasSize(1);
            assertThat(result.rows().getFirst().externalStatus().name()).isEqualTo("LINKED");
            assertThat(result.externalTotal()).isEqualByComparingTo("3.34");
            assertThat(result.differenceTotal()).isEqualByComparingTo("46.66");
        });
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
    @CsvSource({
            "zh-CN,导出说明,工序筛选,报工 ID,规则人工金额（CNY）,无外部数据",
            "en-US,Export guide,Process filter,Report ID,Rule labor amount (CNY),No external data",
            "it-IT,Guida all’esportazione,Filtro per fase,ID dichiarazione,Costo del lavoro da regola (CNY),Nessun dato esterno"
    })
    void localizesWorkbookGuideHeadersAndLabels(String language, String guide, String processFilter,
                                                String reportId, String amount, String externalStatus) throws Exception {
        byte[] exportBytes = mvc.perform(get("/api/mobile/{factoryId}/production/cost-labor-review/export", FACTORY)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, language)
                        .param("startDate", DATE.toString()).param("endDate", DATE.toString())
                        .param("process", "Packing"))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CONTENT_LANGUAGE, language))
                .andReturn().getResponse().getContentAsByteArray();
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(exportBytes))) {
            var metadata = workbook.getSheetAt(0);
            var details = workbook.getSheetAt(1);
            assertThat(metadata.getSheetName()).isEqualTo(guide);
            assertThat(metadata.getRow(4).getCell(0).getStringCellValue()).isEqualTo(processFilter);
            assertThat(metadata.getRow(4).getCell(1).getStringCellValue()).isEqualTo("Packing");
            assertThat(details.getRow(0).getCell(0).getStringCellValue()).isEqualTo(reportId);
            assertThat(details.getRow(0).getCell(14).getStringCellValue()).isEqualTo(amount);
            assertThat(details.getRow(1).getCell(13).getStringCellValue()).isEqualTo(externalStatus);
        }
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

    @Test
    void importUsesManualWriteAndAuditAndReplaysWithoutAnotherWrite() throws Exception {
        resetImportPlans();
        var before = tableCounts();
        long receipts = auditCount("CONFIRM_LABOR_IMPORT", true);
        long updates = auditCount("UPDATE_ACTUAL_COSTS", true);
        mvc.perform(put("/api/mobile/{factoryId}/production-plans/{planId}/costs", FACTORY, SECOND)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31)).param("laborCost", "35.25"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.actualLaborCost").value(35.25));
        awaitAuditCount(updates + 1);
        assertThat(labor(SECOND)).isEqualByComparingTo("35.25");

        var preview = preview(31, editedFile(List.of(PLAN, SECOND), List.of("35.25", "")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.changeCount").value(1))
                .andExpect(MockMvcResultMatchers.request().attribute(RequestAuditSupport.EXPLICIT_AUDIT_ATTRIBUTE, true))
                .andExpect(jsonPath("$.data.rows[0].before").value(10.00))
                .andExpect(jsonPath("$.data.rows[0].after").value(35.25));
        String importToken = confirmedToken(preview);
        assertThat(labor(PLAN)).isEqualByComparingTo("10.00");
        assertThat(auditCount("CONFIRM_LABOR_IMPORT", true)).isEqualTo(receipts);
        confirm(31, importToken).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replayed").value(false))
                .andExpect(jsonPath("$.data.rows[0].actualLaborCost").value(35.25));
        awaitAuditCount(updates + 2);
        assertThat(labor(PLAN)).isEqualByComparingTo(labor(SECOND));
        assertThat(jdbc.queryForList("""
                SELECT factory_id,user_id,module,action,entity_type,success
                  FROM operation_logs WHERE action='UPDATE_ACTUAL_COSTS' AND success=true
                 ORDER BY id DESC LIMIT 2
                """)).hasSize(2).allSatisfy(audit -> assertThat(audit)
                .containsEntry("factory_id", FACTORY).containsEntry("user_id", 31L)
                .containsEntry("module", "PRODUCTION_PLAN").containsEntry("entity_type", "ProductionPlan")
                .containsEntry("action", "UPDATE_ACTUAL_COSTS").containsEntry("success", true));
        var updatedAt = planUpdatedAt(PLAN);
        confirm(31, importToken).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replayed").value(true))
                .andExpect(MockMvcResultMatchers.request().attribute(RequestAuditSupport.EXPLICIT_AUDIT_ATTRIBUTE, true))
                .andExpect(jsonPath("$.data.rows[0].actualLaborCost").value(35.25));
        assertThat(planUpdatedAt(PLAN)).isEqualTo(updatedAt);
        assertThat(auditCount("UPDATE_ACTUAL_COSTS", true)).isEqualTo(updates + 2);
        assertThat(auditCount("CONFIRM_LABOR_IMPORT", true)).isEqualTo(receipts + 1);
        assertThat(tableCounts()).isEqualTo(before);
    }

    @Test
    void badRowsRejectConfirmationWithoutChangingAnyPlanOrPayroll() throws Exception {
        resetImportPlans();
        var before = tableCounts();
        long receipts = auditCount("CONFIRM_LABOR_IMPORT", true);
        var preview = preview(31, editedFile(List.of(PLAN, SECOND), List.of("22.00", "-2.123")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.rows[0].after").value(22))
                .andExpect(jsonPath("$.data.rows[1].line").value(3))
                .andExpect(jsonPath("$.data.rows[1].error").isNotEmpty())
                .andExpect(jsonPath("$.data.rows[1].hint").isNotEmpty())
                .andExpect(jsonPath("$.data.token").doesNotExist());
        assertThat(confirmedToken(preview)).isNull();
        confirm(31, null).andExpect(status().isBadRequest()).andExpect(jsonPath("$.actionHint").isNotEmpty());
        assertThat(labor(PLAN)).isEqualByComparingTo("10.00");
        assertThat(labor(SECOND)).isEqualByComparingTo("15.00");
        assertThat(tableCounts()).isEqualTo(before);
        assertThat(auditCount("CONFIRM_LABOR_IMPORT", true)).isEqualTo(receipts);
    }

    @Test
    void versionConflictLeavesTheEntireBatchUnchanged() throws Exception {
        resetImportPlans();
        long receipts = auditCount("CONFIRM_LABOR_IMPORT", true);
        var before = tableCounts();
        long audits = auditCount("UPDATE_ACTUAL_COSTS", true);
        String importToken = confirmedToken(preview(31, editedFile(List.of(PLAN, SECOND), List.of("22", "33"))));
        mvc.perform(put("/api/mobile/{factoryId}/production-plans/{planId}/costs", FACTORY, SECOND)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(34)).param("laborCost", "80.00"))
                .andExpect(status().isOk());
        awaitAuditCount(audits + 1);
        long writes = count("production_plans");
        confirm(31, importToken).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COST_LABOR_IMPORT_VERSION"))
                .andExpect(jsonPath("$.actionHint").isNotEmpty());
        assertThat(labor(PLAN)).isEqualByComparingTo("10.00");
        assertThat(labor(SECOND)).isEqualByComparingTo("80.00");
        assertThat(count("production_plans")).isEqualTo(writes);
        assertThat(tableCounts()).isEqualTo(before);
        assertThat(auditCount("CONFIRM_LABOR_IMPORT", true)).isEqualTo(receipts);
    }

    @Test
    void secondRowAccountingRejectionRollsBackFirstWriteAndSuccessAudit() throws Exception {
        resetImportPlans();
        var before = tableCounts();
        long receipts = auditCount("CONFIRM_LABOR_IMPORT", true);
        long writes = auditCount("UPDATE_ACTUAL_COSTS", true);
        jdbc.update("UPDATE production_batches SET end_time=? WHERE factory_id=? AND production_plan_id=?",
                DATE.atTime(12, 0), FACTORY, PLAN);
        try {
            String importToken = confirmedToken(preview(31, editedFile(List.of(SECOND, PLAN), List.of("40.00", "28.00"))));
            assertThat(importToken).isNotBlank();
            when(periods.getStatus(FACTORY, DATE.getYear(), DATE.getMonthValue())).thenReturn(AccountingPeriod.Status.CLOSED);
            confirm(31, importToken).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.errorCode").value("COST_LABOR_IMPORT_CLOSEDPERIOD"));
            when(periods.getStatus(FACTORY, DATE.getYear(), DATE.getMonthValue())).thenAnswer(invocation -> {
                assertThat(jdbc.queryForObject("""
                        SELECT count(*) FROM pg_locks
                        WHERE pid = pg_backend_pid() AND locktype = 'advisory' AND granted
                        """, Long.class)).isZero();
                return AccountingPeriod.Status.CLOSED;
            });
            preview(31, editedFile(List.of(PLAN), List.of("28.00")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].error").isNotEmpty())
                    .andExpect(jsonPath("$.data.token").doesNotExist());
            assertThat(labor(SECOND)).isEqualByComparingTo("15.00");
            assertThat(labor(PLAN)).isEqualByComparingTo("10.00");
            assertThat(tableCounts()).isEqualTo(before);
            assertThat(auditCount("CONFIRM_LABOR_IMPORT", true)).isEqualTo(receipts);
            assertThat(auditCount("UPDATE_ACTUAL_COSTS", true)).isEqualTo(writes);
        } finally {
            jdbc.update("UPDATE production_batches SET end_time=NULL WHERE factory_id=? AND production_plan_id=?",
                    FACTORY, PLAN);
        }
    }

    @Test
    void commitFailureRecordsExactlyOneRollbackAuditAndAllowsRetry() throws Exception {
        resetImportPlans();
        long receipts = auditCount("CONFIRM_LABOR_IMPORT", true);
        long successfulWrites = auditCount("UPDATE_ACTUAL_COSTS", true);
        long failures = auditCount("CONFIRM_LABOR_IMPORT_ROLLBACK", false);
        String importToken = confirmedToken(preview(31,
                editedFile(List.of(PLAN, SECOND), List.of("22.00", "33.00"))));
        assertThat(importToken).isNotBlank();
        String tokenHash = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(importToken.getBytes(StandardCharsets.UTF_8)));

        // A deferred constraint fires on COMMIT, after the service has flushed and staged the receipt.
        jdbc.execute("""
                CREATE FUNCTION reject_labor_import_receipt() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    RAISE EXCEPTION 'labor import rejected at commit' USING ERRCODE = '23514';
                END;
                $$
                """);
        try {
            jdbc.execute("""
                    CREATE CONSTRAINT TRIGGER reject_labor_import_receipt
                    AFTER INSERT ON operation_logs DEFERRABLE INITIALLY DEFERRED
                    FOR EACH ROW WHEN (NEW.action = 'CONFIRM_LABOR_IMPORT')
                    EXECUTE FUNCTION reject_labor_import_receipt()
                    """);
            var rejected = confirm(31, importToken).andReturn();
            assertThat(rejected.getResponse().getStatus()).isBetween(400, 599);
            assertThat(rejected.getResolvedException()).hasStackTraceContaining("labor import rejected at commit");
            assertThat(labor(PLAN)).isEqualByComparingTo("10.00");
            assertThat(labor(SECOND)).isEqualByComparingTo("15.00");
            assertThat(auditCount("CONFIRM_LABOR_IMPORT", true)).isEqualTo(receipts);
            assertThat(auditCount("UPDATE_ACTUAL_COSTS", true)).isEqualTo(successfulWrites);

            for (int i = 0; i < 100 && auditCount("CONFIRM_LABOR_IMPORT_ROLLBACK", false) == failures; i++) {
                Thread.sleep(25);
            }
            assertThat(auditCount("CONFIRM_LABOR_IMPORT_ROLLBACK", false))
                    .as("commit-time rollback audit count").isEqualTo(failures + 1);
            assertThat(jdbc.queryForList("""
                    SELECT factory_id, user_id, module, entity_type, error_message
                    FROM operation_logs WHERE action='CONFIRM_LABOR_IMPORT_ROLLBACK'
                        AND entity_id=? AND success=false
                    """, tokenHash)).singleElement().satisfies(audit -> assertThat(audit)
                    .containsEntry("factory_id", FACTORY).containsEntry("user_id", 31L)
                    .containsEntry("module", "PRODUCTION_PLAN").containsEntry("entity_type", "CostLaborImport")
                    .containsEntry("error_message", "COST_LABOR_IMPORT_TRANSACTION_ROLLED_BACK"));
        } finally {
            jdbc.execute("DROP TRIGGER IF EXISTS reject_labor_import_receipt ON operation_logs");
            jdbc.execute("DROP FUNCTION reject_labor_import_receipt()");
        }

        confirm(31, importToken).andExpect(status().isOk()).andExpect(jsonPath("$.data.replayed").value(false));
        confirm(31, importToken).andExpect(status().isOk()).andExpect(jsonPath("$.data.replayed").value(true));
        assertThat(labor(PLAN)).isEqualByComparingTo("22.00");
        assertThat(labor(SECOND)).isEqualByComparingTo("33.00");
        assertThat(auditCount("CONFIRM_LABOR_IMPORT", true)).isEqualTo(receipts + 1);
        awaitAuditCount(successfulWrites + 2);
    }

    @Test
    void concurrentConfirmationOfSameTokenWritesOnce() throws Exception {
        resetImportPlans();
        long receipts = auditCount("CONFIRM_LABOR_IMPORT", true);
        long writes = auditCount("UPDATE_ACTUAL_COSTS", true);
        String token = confirmedToken(preview(31, editedFile(List.of(PLAN), List.of("22.00"))));
        assertThat(token).isNotBlank();

        var results = confirmWhileFirstHoldsFactoryLock(token, token);
        status().isOk().match(results.getFirst());
        jsonPath("$.data.replayed").value(false).match(results.getFirst());
        var second = results.getLast();
        status().isOk().match(second);
        jsonPath("$.data.replayed").value(true).match(second);
        jsonPath("$.data.rows[0].actualLaborCost").value(22).match(second);
        assertThat(labor(PLAN)).isEqualByComparingTo("22.00");
        assertThat(auditCount("CONFIRM_LABOR_IMPORT", true)).isEqualTo(receipts + 1);
        awaitAuditCount(writes + 1);
    }

    @Test
    void concurrentDifferentTokensRejectStaleBatchWithoutWritingAnyRow() throws Exception {
        resetImportPlans();
        long receipts = auditCount("CONFIRM_LABOR_IMPORT", true);
        long writes = auditCount("UPDATE_ACTUAL_COSTS", true);
        LocalDateTime untouchedVersion = planUpdatedAt(SECOND);
        String first = confirmedToken(preview(31, editedFile(List.of(PLAN), List.of("22.00"))));
        String second = confirmedToken(preview(31,
                editedFile(List.of(SECOND, PLAN), List.of("44.00", "33.00"))));
        assertThat(first).isNotBlank().isNotEqualTo(second);
        assertThat(second).isNotBlank();

        var results = confirmWhileFirstHoldsFactoryLock(first, second);
        status().isOk().match(results.getFirst());
        jsonPath("$.data.replayed").value(false).match(results.getFirst());
        status().isConflict().match(results.getLast());
        jsonPath("$.errorCode").value("COST_LABOR_IMPORT_VERSION").match(results.getLast());
        assertThat(labor(PLAN)).isEqualByComparingTo("22.00");
        assertThat(labor(SECOND)).isEqualByComparingTo("15.00");
        assertThat(planUpdatedAt(SECOND)).isEqualTo(untouchedVersion);
        assertThat(auditCount("CONFIRM_LABOR_IMPORT", true)).isEqualTo(receipts + 1);
        awaitAuditCount(writes + 1);
    }

    private List<MvcResult> confirmWhileFirstHoldsFactoryLock(String first, String second) throws Exception {
        var firstHasLock = new CountDownLatch(1);
        var allowFirstToCommit = new CountDownLatch(1);
        var firstCall = new AtomicBoolean(true);
        var firstBackend = new AtomicInteger();
        when(rowScope.creatorIds(FACTORY)).thenAnswer(invocation -> {
            if (firstCall.getAndSet(false)) {
                firstBackend.set(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                firstHasLock.countDown();
                assertThat(allowFirstToCommit.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return null;
        });
        try (var workers = Executors.newFixedThreadPool(2)) {
            try {
                var winner = workers.submit(() -> confirm(31, first).andReturn());
                assertThat(firstHasLock.await(10, TimeUnit.SECONDS)).isTrue();
                var contender = workers.submit(() -> confirm(31, second).andReturn());
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                boolean blocked;
                do {
                    blocked = Boolean.TRUE.equals(jdbc.queryForObject("""
                            SELECT EXISTS (
                                SELECT FROM pg_stat_activity WHERE datname = current_database()
                                    AND wait_event_type = 'Lock' AND ? = ANY(pg_blocking_pids(pid))
                            )
                            """, Boolean.class, firstBackend.get()));
                    if (!blocked) Thread.sleep(25);
                } while (!blocked && System.nanoTime() < deadline);
                assertThat(blocked).as("second confirmation blocked by first PostgreSQL transaction").isTrue();
                allowFirstToCommit.countDown();
                return List.of(winner.get(10, TimeUnit.SECONDS), contender.get(10, TimeUnit.SECONDS));
            } finally {
                allowFirstToCommit.countDown();
            }
        }
    }

    @Test
    void postedSettlementUsesExistingRecalculationAndSameCostPoolForManualAndImportedAmounts() throws Exception {
        resetImportPlans();
        long audits = auditCount("UPDATE_ACTUAL_COSTS", true);
        var before = tableCounts();
        var transactionsTemplate = new TransactionTemplate(transactions);
        String outputId = transactionsTemplate.execute(tx -> addPostedSettlement(SECOND, "S6B-SETTLED", "S6B-POSTED-FG"));
        try {
            when(breakdown.computeByPlan(FACTORY, SECOND, false))
                    .thenReturn(OrderCostBreakdownDTO.builder().hasData(true)
                            .totalCost(new BigDecimal("64.20")).laborCost(new BigDecimal("12.00")).build());
            assertSettledAmounts(outputId);
            mvc.perform(put("/api/mobile/{factoryId}/production-plans/{planId}/costs", FACTORY, SECOND)
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31)).param("laborCost", "30.00"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.settledCostsRecalculated").value(true));
            awaitAuditCount(audits + 1);
            assertThat(labor(SECOND)).isEqualByComparingTo("30.00");
            verify(breakdown, times(1)).computeByPlan(FACTORY, SECOND, false);
            assertSettledAmounts(outputId);

            String importToken = confirmedToken(preview(31, editedFile(List.of(SECOND), List.of("85.00"))));
            confirm(31, importToken).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.rows[0].actualLaborCost").value(85));
            awaitAuditCount(audits + 2);
            confirm(31, importToken).andExpect(status().isOk()).andExpect(jsonPath("$.data.replayed").value(true));
            assertThat(labor(SECOND)).isEqualByComparingTo("85.00");
            verify(breakdown, times(2)).computeByPlan(FACTORY, SECOND, false);
            assertSettledAmounts(outputId);
            assertThat(tableCounts()).isEqualTo(before);
        } finally {
            transactionsTemplate.executeWithoutResult(tx -> {
                jdbc.update("DELETE FROM production_settlement_output_lines WHERE factory_id=? AND id=?", FACTORY, outputId);
                jdbc.update("DELETE FROM production_settlements WHERE factory_id=? AND id=?", FACTORY, "S6B-SETTLED");
                jdbc.update("DELETE FROM finished_goods_batches WHERE factory_id=? AND id=?", FACTORY, "S6B-POSTED-FG");
            });
        }
    }

    @Test
    void measuresConfirmationAtImportLimitIncludingPostedSettlements() throws Exception {
        final int rowCount = 50;
        final int settledCount = 10;
        var ids = IntStream.range(0, rowCount).mapToObj(i -> "S6B-TIMING-" + i).toList();
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            Long creator = em.find(ProductionPlan.class, PLAN).getCreatedBy();
            for (String id : ids) {
                var plan = new ProductionPlan();
                plan.setId(id);
                plan.setFactoryId(FACTORY);
                plan.setPlanNumber("ORDER-" + id);
                plan.setProductTypeId("S6A-SKU");
                plan.setPlannedQuantity(BigDecimal.TEN);
                plan.setPlannedUnit("pcs");
                plan.setCreatedBy(creator);
                plan.setStatus(ProductionPlanStatus.COMPLETED);
                plan.setActualLaborCost(new BigDecimal("10.00"));
                em.persist(plan);
            }
            for (String id : ids.subList(0, settledCount)) {
                addPostedSettlement(id, id + "-SETTLED", id + "-FG");
                when(breakdown.computeByPlan(FACTORY, id, false))
                        .thenReturn(OrderCostBreakdownDTO.builder().hasData(true)
                                .totalCost(new BigDecimal("64.20")).laborCost(new BigDecimal("12.00")).build());
            }
        });
        var periodLookup = new AccountingPeriodServiceImpl(accountingPeriods);
        when(periods.getStatus(eq(FACTORY), anyInt(), anyInt())).thenAnswer(invocation ->
                periodLookup.getStatus(FACTORY, invocation.getArgument(1), invocation.getArgument(2)));
        preview(31, editedFile(Collections.nCopies(rowCount + 1, ids.getFirst()),
                Collections.nCopies(rowCount + 1, "40.00")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("COST_LABOR_IMPORT_TOOMANYPLANS"));
        String token = confirmedToken(preview(31, editedFile(ids, Collections.nCopies(rowCount, "40.00")))
                .andExpect(jsonPath("$.data.changeCount").value(rowCount)));
        assertThat(token).isNotBlank();
        long audits = auditCount("UPDATE_ACTUAL_COSTS", true);

        long started = System.nanoTime();
        var confirmation = confirm(31, token);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        confirmation.andExpect(status().isOk())
                .andExpect(jsonPath("$.data.replayed").value(false))
                .andExpect(jsonPath("$.data.rows.length()").value(rowCount));
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM production_plans
                WHERE factory_id = ? AND id LIKE 'S6B-TIMING-%' AND actual_labor_cost = 40.00
                """, Long.class, FACTORY)).isEqualTo(rowCount);
        for (String id : ids.subList(0, settledCount)) {
            verify(breakdown).computeByPlan(FACTORY, id, false);
        }
        awaitAuditCount(audits + rowCount);
        System.out.printf("COST_LABOR_IMPORT_CONFIRM rows=%d postedSettlements=%d elapsedMs=%d%n",
                rowCount, settledCount, elapsedMs);
    }

    private String addPostedSettlement(String planId, String settlementId, String goodsId) {
        var settlement = new ProductionSettlement();
        settlement.setId(settlementId);
        settlement.setFactoryId(FACTORY);
        settlement.setProductionPlanId(planId);
        settlement.setPlanNumber("ORDER-" + planId);
        settlement.setIdempotencyKey(settlementId);
        settlement.setPlannedQuantity(BigDecimal.TEN);
        settlement.setActualFinishedQuantity(BigDecimal.TEN);
        settlement.setQuantityUnit("pcs");
        settlement.setPlanStatusAfter(ProductionPlanStatus.COMPLETED);
        settlement.setPostingStatus("POSTED");
        settlement.setSettledAt(DATE.atTime(10, 0));
        settlement.setWarehouseReceivedAt(DATE.atTime(11, 0));
        em.persist(settlement);
        var goods = new FinishedGoodsBatch();
        goods.setId(goodsId);
        goods.setFactoryId(FACTORY);
        goods.setBatchNumber(goodsId);
        goods.setProductionPlanId(planId);
        goods.setProductTypeId("S6A-SKU");
        goods.setWarehouseId("S6B-WAREHOUSE");
        goods.setUnit("pcs");
        goods.setProducedQuantity(BigDecimal.TEN);
        goods.setProductionDate(DATE);
        goods.setUnitCost(new BigDecimal("6.4200"));
        em.persist(goods);
        var output = ProductionSettlementOutputLine.create();
        output.setFactoryId(FACTORY);
        output.setSettlementId(settlement.getId());
        output.setProductionPlanId(planId);
        output.setProductTypeId("S6A-SKU");
        output.setReportedBatchNumber(goods.getBatchNumber());
        output.setReportedQuantity(BigDecimal.TEN);
        output.setReceivedQuantity(BigDecimal.TEN);
        output.setQuantityUnit("pcs");
        output.setBomFamilyId("s6b-family");
        output.setBomRecipeId("s6b-recipe");
        output.setBomRecipeVersion(1);
        output.setTargetTerminalNodeId("s6b-terminal");
        output.setOutputRole(BomRecipe.OutputRole.MAIN);
        output.setCostAllocationRatio(BigDecimal.ONE);
        output.setStatus("RECEIVED");
        output.setFinishedGoodsBatchId(goods.getId());
        output.setUnitCost(new BigDecimal("6.4200"));
        output.setAllocatedCost(new BigDecimal("64.200000"));
        em.persist(output);
        return output.getId();
    }

    private void assertSettledAmounts(String outputId) {
        assertThat(jdbc.queryForObject("SELECT unit_cost FROM finished_goods_batches WHERE factory_id=? AND id=?",
                BigDecimal.class, FACTORY, "S6B-POSTED-FG")).isEqualByComparingTo("6.42");
        assertThat(jdbc.queryForObject("SELECT allocated_cost FROM production_settlement_output_lines WHERE factory_id=? AND id=?",
                BigDecimal.class, FACTORY, outputId)).isEqualByComparingTo("64.20");
    }

    @Test
    void rejectsCrossFactoryRowsDuplicatesAndTokenFromAnotherActor() throws Exception {
        resetImportPlans();
        preview(31, editedFile(List.of(FOREIGN, PLAN, PLAN), List.of("25", "25", "30")))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.token").doesNotExist())
                .andExpect(jsonPath("$.data.rows[0].planId").doesNotExist())
                .andExpect(jsonPath("$.data.rows[0].before").doesNotExist())
                .andExpect(jsonPath("$.data.rows[0].error").isNotEmpty())
                .andExpect(jsonPath("$.data.rows[1].error").isNotEmpty())
                .andExpect(jsonPath("$.data.rows[2].error").isNotEmpty());
        String importToken = confirmedToken(preview(31, editedFile(List.of(PLAN), List.of("0"))));
        confirm(34, importToken).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("COST_LABOR_IMPORT_TOKENOWNER"));
        confirm(32, importToken).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("COST_LABOR_IMPORT_AMOUNTPERMISSION"));
        assertThat(labor(PLAN)).isEqualByComparingTo("10.00");
        assertThat(labor(FOREIGN)).isEqualByComparingTo("15.00");
        long audits = auditCount("UPDATE_ACTUAL_COSTS", true);
        confirm(31, importToken).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].actualLaborCost").value(0));
        awaitAuditCount(audits + 1);
    }

    @Test
    void rejectsTemplateAndPreviewWithoutWriteOrAmountAccess() throws Exception {
        resetImportPlans();
        byte[] file = editedFile(List.of(PLAN), List.of("99.00"));
        preview(33, file).andExpect(status().isForbidden());
        preview(32, file).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.errorCode").value("COST_LABOR_IMPORT_AMOUNTPERMISSION"))
                .andExpect(jsonPath("$.actionHint").isNotEmpty());
        request(FACTORY, "/import/template", 32, Map.of()).andExpect(status().isForbidden());
        request(FACTORY, "/import/template", 33, Map.of()).andExpect(status().isForbidden());
        assertThat(labor(PLAN)).isEqualByComparingTo("10.00");
    }

    @Test
    void revokedPlanScopePreventsConfirmationAndHidesCurrentAmount() throws Exception {
        resetImportPlans();
        byte[] file = editedFile(List.of(PLAN), List.of("99.00"));
        String importToken = confirmedToken(preview(31, file));
        assertThat(importToken).isNotBlank();
        when(rowScope.creatorIds(FACTORY)).thenReturn(List.of());
        preview(31, file).andExpect(status().isOk()).andExpect(jsonPath("$.data.rows[0].before").doesNotExist())
                .andExpect(jsonPath("$.data.rows[0].planId").doesNotExist())
                .andExpect(jsonPath("$.data.rows[0].error").isNotEmpty());
        confirm(31, importToken).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COST_LABOR_IMPORT_VERSION"));
        assertThat(labor(PLAN)).isEqualByComparingTo("10.00");
    }

    @ParameterizedTest
    @CsvSource({"zh-CN,补录人工金额 (CNY),不改已结算订单成本",
            "en-US,Replacement labor cost (CNY),Settled order costs are unchanged",
            "it-IT,Nuovo costo di manodopera (CNY),I costi degli ordini già consuntivati restano invariati"})
    void importTemplateUsesFilteredPlansAndLocalizedGuide(String language, String heading, String policy) throws Exception {
        resetImportPlans();
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(template(language)))) {
            var sheet = workbook.getSheetAt(1);
            assertThat(sheet.getLastRowNum()).isEqualTo(1);
            assertThat(sheet.getRow(0).getLastCellNum()).isEqualTo((short) 5);
            assertThat(sheet.getRow(0).getCell(4).getStringCellValue()).isEqualTo(heading);
            assertThat(sheet.getRow(1).getCell(0).getStringCellValue()).isEqualTo("S6A-ORDER-1 | " + PLAN);
            assertThat(sheet.getRow(1).getCell(3).getNumericCellValue()).isEqualTo(10);
            assertThat(sheet.getRow(1).getCell(3).getCellStyle().getLocked()).isTrue();
            assertThat(sheet.getRow(1).getCell(4).getCellStyle().getLocked()).isFalse();
            assertThat(workbook.getSheetAt(0).getRow(9).getCell(1).getStringCellValue()).contains(policy);
        }
    }

    private void resetImportPlans() {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            var plan = em.find(ProductionPlan.class, PLAN);
            plan.setStatus(ProductionPlanStatus.COMPLETED);
            plan.setActualLaborCost(new BigDecimal("10.00"));
            for (String id : List.of(SECOND, FOREIGN)) {
                var entry = em.find(ProductionPlan.class, id);
                if (entry == null) {
                    entry = new ProductionPlan();
                    entry.setId(id);
                    entry.setFactoryId(id.equals(FOREIGN) ? OTHER : FACTORY);
                    entry.setPlanNumber("ORDER-" + id);
                    entry.setProductTypeId(plan.getProductTypeId());
                    entry.setPlannedQuantity(BigDecimal.TEN);
                    entry.setPlannedUnit("pcs");
                    entry.setCreatedBy(plan.getCreatedBy());
                    entry.setStatus(ProductionPlanStatus.COMPLETED);
                    em.persist(entry);
                }
                entry.setActualLaborCost(new BigDecimal("15.00"));
            }
        });
    }

    private byte[] template(String language) throws Exception {
        return mvc.perform(get(IMPORT_PATH + "/template", FACTORY)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(31))
                        .header(HttpHeaders.ACCEPT_LANGUAGE, language)
                        .param("startDate", DATE.toString()).param("endDate", DATE.toString())
                        .param("process", "Packing").param("order", "S6A-ORDER-1"))
                .andExpect(status().isOk()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andReturn().getResponse().getContentAsByteArray();
    }

    private byte[] editedFile(List<String> plans, List<String> values) throws Exception {
        try (var book = WorkbookFactory.create(new ByteArrayInputStream(template("en-US")));
             var output = new ByteArrayOutputStream()) {
            var sheet = book.getSheetAt(1);
            for (int index = 0; index < plans.size(); index++) {
                var row = sheet.createRow(index + 1);
                row.createCell(0).setCellValue("Work order | " + plans.get(index));
                row.createCell(4).setCellValue(values.get(index));
            }
            book.write(output);
            return output.toByteArray();
        }
    }

    private ResultActions preview(long actor, byte[] content) throws Exception {
        return mvc.perform(multipart(IMPORT_PATH + "/preview", FACTORY)
                .file(new MockMultipartFile("file", "labor.xlsx", "application/octet-stream", content))
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(actor)));
    }

    private ResultActions confirm(long actor, String importToken) throws Exception {
        return mvc.perform(post(IMPORT_PATH + "/confirm", FACTORY)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token(actor)).contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(new CostLaborImportController.ConfirmRequest(importToken))));
    }

    private String confirmedToken(ResultActions preview) throws Exception {
        return JSON.readTree(preview.andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .path("data").path("token").asText(null);
    }

    private BigDecimal labor(String id) {
        return jdbc.queryForObject("SELECT actual_labor_cost FROM production_plans WHERE id=?", BigDecimal.class, id);
    }

    private LocalDateTime planUpdatedAt(String id) {
        return jdbc.queryForObject("SELECT updated_at FROM production_plans WHERE id=?", LocalDateTime.class, id);
    }

    private long auditCount(String action, boolean success) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM operation_logs WHERE factory_id=? AND action=? AND success=?",
                Long.class, FACTORY, action, success);
    }

    private void awaitAuditCount(long expected) throws InterruptedException {
        for (int i = 0; i < 100 && auditCount("UPDATE_ACTUAL_COSTS", true) < expected; i++) Thread.sleep(25);
        assertThat(auditCount("UPDATE_ACTUAL_COSTS", true)).isEqualTo(expected);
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
        em.persist(UnitOfMeasurement.builder().factoryId("*").unitCode("hour").unitName("小时").unitSymbol("h")
                .baseUnit("minute").conversionFactor(new BigDecimal("60")).category("TIME").isSystem(true).build());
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
                .description("Three payroll tiers across a work type")
                .tier1Threshold(4).tier1Rate(new BigDecimal("2"))
                .tier2Threshold(10).tier2Rate(new BigDecimal("3")).tier3Rate(new BigDecimal("5")).build());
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
