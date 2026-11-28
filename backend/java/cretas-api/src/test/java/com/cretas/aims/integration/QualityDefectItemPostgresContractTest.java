package com.cretas.aims.integration;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.QualityDefectItemController;
import com.cretas.aims.controller.YieldReportController;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.ProductionReportDefectItem;
import com.cretas.aims.entity.QualityDefectItem;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.WorkProcess;
import com.cretas.aims.entity.enums.WorkProcessOutputMaterialKind;
import com.cretas.aims.entity.workprocess.WorkProcessTask;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.*;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.repository.recipe.ProcessMaterialRecipeRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.service.quality.QualityDefectItemService;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.yield.CostReconcileService;
import com.cretas.aims.service.yield.impl.YieldCalculationServiceImpl;
import com.cretas.aims.service.yield.impl.YieldReportServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.support.PersistenceExceptionTranslationInterceptor;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class QualityDefectItemPostgresContractTest {
    private static final String DICTIONARY = "/api/mobile/F1/quality-defect-items";
    private static final String REPORTS = "/api/mobile/F1/production/batches/7/reports";
    private static final String DEFINITION = """
            {"code":"MD-1","name":"Metal detected","category":"Inspection","workProcessIds":["detect"]}
            """;

    private JdbcTemplate admin;
    private String schema;
    private LocalContainerEntityManagerFactoryBean jpa;
    private EntityManager em;
    private MockMvc mvc;
    private ObjectMapper json;

    @BeforeAll
    void createSchema() {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        String user = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci");
        String password = System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
        admin = new JdbcTemplate(new DriverManagerDataSource(url, user, password));
        schema = "defects_" + UUID.randomUUID().toString().replace("-", "");
        admin.execute("CREATE SCHEMA " + schema);
        var source = new DriverManagerDataSource(url, user, password);
        source.setSchema(schema);
        var db = new JdbcTemplate(source);
        db.execute("CREATE TABLE factories (id varchar(50) PRIMARY KEY)");
        db.update("INSERT INTO factories(id) VALUES ('F1'), ('F2')");
        db.execute("CREATE TABLE work_process_tasks (id bigint PRIMARY KEY, factory_id varchar(50), work_process_id varchar(50))");
        db.update("INSERT INTO work_process_tasks VALUES (10,'F1','detect'),(11,'F1','pack'),(20,'F2','other')");

        // The parent tables are existing entities. Create those first, then run the actual new migration.
        var parents = newJpa(source, "create", ProductionReport.class, WorkProcess.class);
        parents.destroy();
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/flyway/V20261127_51__quality_defect_items.sql")).execute(source);
        jpa = newJpa(source, "validate", ProductionReport.class, WorkProcess.class,
                QualityDefectItem.class, ProductionReportDefectItem.class);
        try (var seed = jpa.getObject().createEntityManager()) {
            seed.getTransaction().begin();
            seed.persist(process("detect", "F1", "Detection", "kg"));
            seed.persist(process("pack", "F1", "Packing", "box"));
            seed.persist(process("other", "F2", "Other", "g"));
            seed.getTransaction().commit();
        }
    }

    private WorkProcess process(String id, String factoryId, String name, String unit) {
        return WorkProcess.builder().id(id).factoryId(factoryId).processName(name).unit(unit)
                .defaultOutputMaterialKind(WorkProcessOutputMaterialKind.SEMI_FINISHED).build();
    }

    private LocalContainerEntityManagerFactoryBean newJpa(DriverManagerDataSource source, String schemaMode,
            Class<?>... entities) {
        var bean = new LocalContainerEntityManagerFactoryBean();
        bean.setDataSource(source);
        bean.setManagedTypes(PersistenceManagedTypes.of(java.util.Arrays.stream(entities)
                .map(Class::getName).toArray(String[]::new)));
        bean.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        bean.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", schemaMode));
        bean.afterPropertiesSet();
        return bean;
    }

    @BeforeEach
    void openTransaction() {
        em = jpa.getObject().createEntityManager();
        em.getTransaction().begin();
        var repositories = new JpaRepositoryFactory(em);
        repositories.addRepositoryProxyPostProcessor((proxy, information) ->
                proxy.addAdvice(new PersistenceExceptionTranslationInterceptor(jpa)));
        var processes = repositories.getRepository(WorkProcessRepository.class);
        var items = repositories.getRepository(QualityDefectItemRepository.class);
        var details = repositories.getRepository(ProductionReportDefectItemRepository.class);
        var catalog = new QualityDefectItemService(items, details, processes);
        var controller = new QualityDefectItemController(catalog);

        var yieldController = new YieldReportController(realYieldService(catalog, processes));
        ReflectionTestUtils.setField(yieldController, "defectItemService", catalog);

        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        User quality = user(1L, "F1", "quality_inspector");
        User operator = user(2L, "F1", "operator");
        User foreignQuality = user(3L, "F2", "quality_inspector");
        when(users.findById(1L)).thenReturn(Optional.of(quality));
        when(users.findById(2L)).thenReturn(Optional.of(operator));
        when(users.findById(3L)).thenReturn(Optional.of(foreignQuality));
        when(permissions.hasAnyPermission(eq(quality), any(String[].class))).thenReturn(true);
        when(permissions.hasAnyPermission(eq(foreignQuality), any(String[].class))).thenReturn(true);
        when(permissions.hasAnyPermission(operator, "production:read", "production:read_write",
                "quality:read", "quality:read_write")).thenReturn(true);
        when(permissions.hasAnyPermission(operator, "production:read_write")).thenReturn(true);
        when(permissions.hasAnyPermission(operator, "production:read")).thenReturn(true);
        json = new ObjectMapper();
        mvc = MockMvcBuilders.standaloneSetup(controller, yieldController)
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private User user(long id, String factoryId, String role) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(factoryId);
        user.setRoleCode(role);
        return user;
    }

    private YieldReportServiceImpl realYieldService(QualityDefectItemService catalog, WorkProcessRepository processes) {
        // Unrelated inventory and task flows are isolated. Report writes and replay lookups use this real PG transaction.
        var reports = mock(ProductionReportRepository.class);
        var tasks = mock(WorkProcessTaskRepository.class);
        when(reports.save(any(ProductionReport.class))).thenAnswer(invocation -> {
            ProductionReport row = invocation.getArgument(0);
            em.persist(row);
            return row;
        });
        when(reports.findFirstByFactoryIdAndWorkProcessTaskIdAndClientRequestIdAndDeletedAtIsNull(any(), any(), any()))
                .thenAnswer(invocation -> em.createQuery("""
                        SELECT r FROM ProductionReport r WHERE r.factoryId = :factory AND r.workProcessTaskId = :task
                          AND r.clientRequestId = :request AND r.deletedAt IS NULL
                        """, ProductionReport.class)
                        .setParameter("factory", invocation.getArgument(0))
                        .setParameter("task", invocation.getArgument(1))
                        .setParameter("request", invocation.getArgument(2)).getResultStream().findFirst());
        when(tasks.findByFactoryIdAndId("F1", 10L)).thenReturn(Optional.of(WorkProcessTask.builder()
                .id(10L).factoryId("F1").workProcessId("detect").productionBatchId(7L).assignedTo(2L)
                .processOrder(1).status(WorkProcessTask.Status.IN_PROGRESS).build()));
        when(tasks.findByFactoryIdAndId("F1", 11L)).thenReturn(Optional.of(WorkProcessTask.builder()
                .id(11L).factoryId("F1").workProcessId("pack").productionBatchId(7L).assignedTo(2L)
                .processOrder(2).status(WorkProcessTask.Status.IN_PROGRESS).build()));
        var service = new YieldReportServiceImpl(reports, tasks, processes, new YieldCalculationServiceImpl(),
                mock(ProcessingService.class), mock(FactorySettingsRepository.class), mock(MaterialBatchRepository.class),
                mock(ProductTypeRepository.class), mock(ProductionBatchRepository.class), mock(ProductionPlanRepository.class),
                mock(SemiFinishedInventoryRepository.class), mock(BatchLineageEdgeRepository.class), new ObjectMapper(),
                mock(ProcessMaterialRecipeRepository.class), mock(WipInventoryService.class),
                mock(ProductWorkProcessAssigneeRepository.class), mock(ProductWorkProcessRepository.class),
                new CostReconcileService(), mock(ProcessSheetRowRepository.class),
                mock(jakarta.persistence.EntityManager.class));
        ReflectionTestUtils.setField(service, "defectItemService", catalog);
        return service;
    }

    @AfterEach
    void rollBack() {
        if (em == null) return;
        if (em.getTransaction().isActive()) em.getTransaction().rollback();
        em.close();
    }

    @AfterAll
    void closeSchema() {
        if (jpa != null) jpa.destroy();
        if (admin != null && schema != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    void filteredDictionaryReportReplayAndHistoricalDistributionUseRecordedQuantityAndSnapshot() throws Exception {
        String item = createdId(DICTIONARY, DEFINITION);
        mvc.perform(get(DICTIONARY + "/enabled").param("workProcessId", "detect").requestAttr("userId", 2L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].id").value(item));
        mvc.perform(get(DICTIONARY + "/enabled").param("workProcessId", "pack").requestAttr("userId", 2L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());

        var first = mvc.perform(report(10, "first", "5", "kg", item, "2"))
                .andExpect(status().isOk()).andReturn();
        long reportId = json.readTree(first.getResponse().getContentAsString()).at("/data/reportId").asLong();
        assertThat(reportId).isPositive();
        mvc.perform(report(10, "legacy", "3", "kg", null, null)).andExpect(status().isOk());
        mvc.perform(report(11, "other-unit", "4", "box", null, null)).andExpect(status().isOk());
        mvc.perform(body(put(DICTIONARY + "/" + item), 1L, DEFINITION.replace("Metal detected", "Renamed")))
                .andExpect(status().isOk());
        mvc.perform(body(put(DICTIONARY + "/" + item + "/status"), 1L,
                """
                {"enabled":false,"reason":"OTHER","note":"Retired after process review"}
                """)).andExpect(status().isOk()).andExpect(jsonPath("$.data.statusChangedBy").value(1))
                .andExpect(jsonPath("$.data.statusNote").value("Retired after process review"));

        mvc.perform(report(10, "first", "5", "kg", item, "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.reportId").value(reportId))
                .andExpect(jsonPath("$.data.idempotentReplay").value(true));
        mvc.perform(get(REPORTS + "/" + reportId + "/defect-items").requestAttr("userId", 2L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].nameSnapshot").value("Metal detected"))
                .andExpect(jsonPath("$.data[0].quantity").value(2));
        mvc.perform(get(REPORTS.replace("/7/", "/999/") + "/" + reportId + "/defect-items").requestAttr("userId", 2L))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(statistics().param("workProcessId", "detect")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].name").value("Metal detected"))
                .andExpect(jsonPath("$.data[0].quantity").value(2))
                .andExpect(jsonPath("$.data[1].defectItemId").isEmpty())
                .andExpect(jsonPath("$.data[1].quantity").value(6));
        assertThat(em.createQuery("SELECT SUM(r.defectQuantity) FROM ProductionReport r WHERE r.outputUnit = 'kg'")
                .getSingleResult()).isEqualTo(new java.math.BigDecimal("8.00"));
        mvc.perform(statistics()).andExpect(status().isOk()).andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[2].unit").value("box")).andExpect(jsonPath("$.data[2].quantity").value(4));
        mvc.perform(statistics().param("workProcessId", "other")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        String yesterday = LocalDate.now().minusDays(1).toString();
        mvc.perform(get(DICTIONARY + "/distribution").param("from", yesterday).param("to", yesterday)
                .requestAttr("userId", 1L)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());

        var corrected = em.find(ProductionReport.class, reportId);
        corrected.setDefectQuantity(java.math.BigDecimal.ONE);
        em.flush();
        mvc.perform(statistics().param("workProcessId", "detect")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].defectItemId").isEmpty())
                .andExpect(jsonPath("$.data[0].quantity").value(4));
        assertThat(em.find(ProductionReportDefectItem.class,
                new ProductionReportDefectItem.Key(reportId, UUID.fromString(item))).getQuantity())
                .isEqualByComparingTo("2");
    }

    @Test
    void rejectsExcessDisabledWrongProcessForeignFactoryAndUnauthorizedWrites() throws Exception {
        String item = createdId(DICTIONARY, DEFINITION);
        String foreignItem = createdId(DICTIONARY.replace("F1", "F2"), 3L, """
                {"code":"MD-1","name":"Other factory","workProcessIds":["other"]}
                """);
        mvc.perform(report(10, "excess", "1", "kg", item, "2")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("DEFECT_ITEM_TOTAL_EXCEEDED"))
                .andExpect(jsonPath("$.actionHint").isNotEmpty());
        mvc.perform(report(11, "process", "2", "box", item, "1")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("DEFECT_ITEM_NOT_APPLICABLE"));
        mvc.perform(report(10, "foreign", "2", "kg", foreignItem, "1")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("DEFECT_ITEM_UNAVAILABLE"));
        mvc.perform(body(put(DICTIONARY + "/" + item + "/status"), 1L, "{\"enabled\":false}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.errorCode").value("DEFECT_ITEM_REASON_INVALID"));
        mvc.perform(body(put(DICTIONARY + "/" + item + "/status"), 1L,
                "{\"enabled\":false,\"reason\":\"DUPLICATE\"}")).andExpect(status().isOk());
        mvc.perform(report(10, "disabled", "2", "kg", item, "1")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errorCode").value("DEFECT_ITEM_DISABLED"));
        mvc.perform(body(post(DICTIONARY), 2L, DEFINITION)).andExpect(status().isForbidden());
        assertThat(em.createQuery("SELECT COUNT(r) FROM ProductionReport r", Long.class).getSingleResult()).isZero();

        mvc.perform(body(put(DICTIONARY + "/" + item + "/status"), 1L,
                "{\"enabled\":true,\"reason\":\"RESTORED\"}")).andExpect(status().isOk());
        mvc.perform(report(10, "enabled", "2", "kg", item, "1")).andExpect(status().isOk());
    }

    @Test
    void codeIsUniqueWithinTheFactory() throws Exception {
        createdId(DICTIONARY, DEFINITION);
        mvc.perform(body(post(DICTIONARY), 1L, DEFINITION)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("DEFECT_ITEM_CODE_EXISTS"))
                .andExpect(jsonPath("$.actionHint").isNotEmpty());
    }

    private MockHttpServletRequestBuilder statistics() {
        String today = LocalDate.now().toString();
        return get(DICTIONARY + "/distribution").param("from", today).param("to", today).requestAttr("userId", 1L);
    }

    private String createdId(String path, String payload) throws Exception {
        return createdId(path, 1L, payload);
    }

    private String createdId(String path, long actor, String payload) throws Exception {
        var result = mvc.perform(body(post(path), actor, payload)).andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString()).at("/data/id").asText();
    }

    private MockHttpServletRequestBuilder report(long task, String request, String total, String unit,
            String item, String quantity) {
        String allocations = item == null ? "" : """
                ,"defectItems":[{"defectItemId":"%s","quantity":%s}]
                """.formatted(item, quantity);
        return body(post(REPORTS), 2L, """
                {"workProcessTaskId":%d,"reportKind":"OUTPUT","markComplete":false,"clientRequestId":"%s",
                "outputQuantity":8,"outputUnit":"%s","defectQuantity":%s%s}
                """.formatted(task, request, unit, total, allocations));
    }

    private MockHttpServletRequestBuilder body(MockHttpServletRequestBuilder request, long user, String payload) {
        return request.requestAttr("userId", user).contentType(MediaType.APPLICATION_JSON).content(payload);
    }
}
