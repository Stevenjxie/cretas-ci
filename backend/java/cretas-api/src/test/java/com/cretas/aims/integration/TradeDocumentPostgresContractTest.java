package com.cretas.aims.integration;

import com.cretas.aims.controller.TradeDocumentController;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.cretas.aims.entity.CollaborationDocument;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.CollaborationDocumentRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.BatchFeeService;
import com.cretas.aims.service.CollaborationService;
import com.cretas.aims.service.PermissionService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.*;

import static com.cretas.aims.entity.CollaborationDocument.Status.*;
import static com.cretas.aims.entity.enums.FactoryUserRole.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TradeDocumentPostgresContractTest {
    private final String schema = "trade_" + UUID.randomUUID().toString().replace("-", "");
    private JdbcTemplate admin, db;
    private LocalContainerEntityManagerFactoryBean jpa;
    private TransactionTemplate tx;
    private CollaborationService tasks;
    private BatchFeeService fees;

    @BeforeAll
    void setup() {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        var source = new DriverManagerDataSource(url, System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        admin = new JdbcTemplate(source);
        admin.execute("CREATE SCHEMA " + schema);
        source.setSchema(schema);
        db = new JdbcTemplate(source);
        db.execute("CREATE TABLE factories(id varchar(50) PRIMARY KEY)");
        db.execute("INSERT INTO factories VALUES ('A'),('B'),('C')");
        db.execute("""
                CREATE TABLE material_batches(id varchar(191) PRIMARY KEY, factory_id text, batch_number text,
                    receipt_quantity numeric, unit_price numeric, deleted_at timestamp)
                """);
        db.execute("CREATE TABLE purchase_receive_records(id text PRIMARY KEY, factory_id text, status text, deleted_at timestamp)");
        db.execute("CREATE TABLE purchase_receive_items(receive_record_id text, material_batch_id text, received_quantity numeric, unit text, deleted_at timestamp)");
        var migration = new ResourceDatabasePopulator(new ClassPathResource("db/flyway/V20261215_6790__collaboration_and_batch_fees.sql"));
        migration.execute(source);
        migration.execute(source);
        jpa = new LocalContainerEntityManagerFactoryBean();
        jpa.setDataSource(source);
        jpa.setManagedTypes(PersistenceManagedTypes.of(CollaborationDocument.class.getName()));
        jpa.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        jpa.setJpaPropertyMap(Map.of("hibernate.hbm2ddl.auto", "validate"));
        jpa.afterPropertiesSet();
        var factory = Objects.requireNonNull(jpa.getObject());
        tx = new TransactionTemplate(new JpaTransactionManager(factory));
        tasks = new CollaborationService(new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(factory))
                .getRepository(CollaborationDocumentRepository.class));
        fees = new BatchFeeService(db);
        db.execute("""
                INSERT INTO material_batches VALUES ('1','A','heavy',1,32,null),('2','A','small',1,25,null),
                ('3','A','medium',1,8,null),('4','A','unknown',8,99,null),('5','A','zero',1,7,null),
                ('6','B','foreign',2,12,null),('7','A','unnamed',90,10,null)
                """);
        db.execute("INSERT INTO purchase_receive_records VALUES ('r','A','CONFIRMED',null),('s','B','CONFIRMED',null)");
        db.execute("""
                INSERT INTO purchase_receive_items VALUES ('r','1',3,'kg',null),('r','2',1000,'g',null),
                ('r','3',2,'公斤',null),('r','4',8,'box',null),('r','5',0,'kg',null),
                ('s','6',90,'kg',null),('r','7',90,'kg',null),('s','4',42,'kg',null)
                """);
    }

    @AfterAll
    void cleanup() {
        if (jpa != null && jpa.getObject() != null) jpa.destroy();
        if (admin != null) admin.execute("DROP SCHEMA " + schema + " CASCADE");
    }

    @Test
    void uniqueWhileLiveAndScoped() {
        var input = new CollaborationService.Create("repeat", "check", warehouse_manager);
        tx.executeWithoutResult(s -> tasks.create("A", input));
        tx.executeWithoutResult(s -> tasks.create("B", input));
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> tasks.create("A", input)))
                .isInstanceOf(BusinessException.class).hasMessage("TASK_CONFLICT");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> tasks.create("missing", input)))
                .isNotInstanceOf(BusinessException.class).hasRootCauseInstanceOf(java.sql.SQLException.class);
        assertThatThrownBy(() -> db.update("""
                INSERT INTO collaboration_documents(id,factory_id,task_id,title,owner_role,status)
                VALUES ('duplicate','A','repeat','check','warehouse_manager','OPEN')
                """)).isInstanceOf(DataIntegrityViolationException.class);
        db.update("UPDATE collaboration_documents SET deleted_at=now() WHERE factory_id='A' AND task_id='repeat'");
        tx.executeWithoutResult(s -> tasks.create("A", input));
        assertThat(tasks.list("A", warehouse_manager, false)).extracting(CollaborationDocument::getFactoryId)
                .containsExactly("A");
    }

    @Test
    void onlyOwnerCanCloseAndReopenOriginal() {
        var doc = tx.execute(s -> tasks.create("A", new CollaborationService.Create("cycle", "review", finance_manager)));
        var close = new CollaborationService.Change(DONE, doc.getVersion());
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> tasks.change("B", doc.getId(), finance_manager, close)))
                .hasMessage("TASK_NOT_FOUND");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> tasks.change("A", doc.getId(), warehouse_manager, close)))
                .hasMessage("TASK_OWNER_ONLY");
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> tasks.change("A", doc.getId(), finance_manager,
                new CollaborationService.Change(OPEN, doc.getVersion())))).hasMessage("TASK_CONFLICT");
        var done = tx.execute(s -> tasks.change("A", doc.getId(), finance_manager, close));
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> tasks.change("A", doc.getId(), finance_manager,
                new CollaborationService.Change(CANCELLED, done.getVersion())))).hasMessage("TASK_CONFLICT");
        assertThat(done.getClosedAt()).isNotNull();
        assertThat(done.getStatus()).isEqualTo(DONE);
        var open = tx.execute(s -> tasks.change("A", doc.getId(), finance_manager,
                new CollaborationService.Change(OPEN, done.getVersion())));
        assertThat(open.getClosedAt()).isNull();
        assertThat(open.getId()).isEqualTo(doc.getId());
        assertThatThrownBy(() -> tx.executeWithoutResult(s -> tasks.change("A", doc.getId(), finance_manager, close)))
                .hasMessage("TASK_CONFLICT");
        tx.executeWithoutResult(s -> tasks.change("A", doc.getId(), finance_manager,
                new CollaborationService.Change(CANCELLED, open.getVersion())));
        assertThat(tasks.list("A", finance_manager, false)).extracting(CollaborationDocument::getStatus)
                .containsExactly(CANCELLED);
    }

    private void register(String number, String... batches) {
        tx.executeWithoutResult(s -> fees.register("A", new BatchFeeService.Registration(number,
                new BigDecimal("10.01"), List.of(batches))));
    }

    @Test
    void detailAndExportSourceAreWeightedMaskedAndDoNotRevalueStock() {
        var before = db.queryForList("SELECT * FROM material_batches ORDER BY id");
        register("weights", "small", "medium", "heavy");
        var users = mock(UserRepository.class);
        var user = new User();
        user.setRoleCode("finance_manager");
        when(users.findByIdAndFactoryId(1L, "A")).thenReturn(Optional.of(user));
        var prices = mock(PriceMaskResolver.class);
        when(prices.shouldMaskPrice("hidden")).thenReturn(true);
        var api = new TradeDocumentController(tasks, fees, users, mock(PermissionService.class), prices);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "A", "finance_manager"))) {
            var result = api.detail("A", "weights", "visible").getData();
            assertThat(result.status()).isEqualTo("ALLOCATED");
            assertThat(result.lines()).extracting(BatchFeeService.Line::batchNumber).containsExactly("heavy","medium","small");
            assertThat(result.lines()).extracting(BatchFeeService.Line::allocated).containsExactly("5.00","3.34","1.67");
            assertThat(result.lines().stream().map(l -> new BigDecimal(l.allocated())).reduce(BigDecimal.ZERO, BigDecimal::add))
                    .isEqualByComparingTo(result.amount());
            assertThat(api.detail("A", "weights", "visible").getData()).isEqualTo(result);
            var hidden = api.detail("A", "weights", "hidden").getData();
            assertThat(hidden.amount()).isNull();
            assertThat(hidden.lines()).allMatch(l -> l.allocated() == null);
            assertThatThrownBy(() -> api.detail("B", "weights", "visible")).hasMessage("FACTORY_ONLY");
        }
        assertThat(db.queryForList("SELECT * FROM material_batches ORDER BY id")).isEqualTo(before);
    }

    @Test
    void largestBatchAbsorbsTheCentEvenWhenAnotherFractionIsLarger() {
        tx.executeWithoutResult(s -> fees.register("A", new BatchFeeService.Registration("residual",
                new BigDecimal("1.07"), List.of("heavy", "small", "unnamed", "medium"))));
        var detail = fees.detail("A", "residual", false);
        // 90:3:2:1 kg. The 3 kg line has the largest fractional cent, but not the largest mass.
        assertThat(detail.lines()).extracting(BatchFeeService.Line::batchNumber)
                .containsExactly("unnamed", "heavy", "medium", "small");
        assertThat(detail.lines()).extracting(BatchFeeService.Line::allocated)
                .containsExactly("1.01", "0.03", "0.02", "0.01");
        assertThat(detail.lines().stream().map(line -> new BigDecimal(line.allocated()))
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(detail.amount());
    }

    @Test
    void largestBatchAlsoAbsorbsExcessFromRoundingUp() {
        tx.executeWithoutResult(s -> fees.register("A", new BatchFeeService.Registration("excess",
                new BigDecimal("0.85"), List.of("heavy", "medium", "small", "unnamed"))));
        var detail = fees.detail("A", "excess", false);
        assertThat(detail.lines()).extracting(BatchFeeService.Line::allocated)
                .containsExactly("0.79", "0.03", "0.02", "0.01");
        assertThat(detail.lines().stream().map(line -> new BigDecimal(line.allocated()))
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(detail.amount());
    }

    @Test
    void negativeResidualCanReduceLargestBatchBelowItsWholeCentShare() {
        for (int kg : List.of(30, 13, 8, 4)) {
            String id = "mass" + kg;
            db.update("INSERT INTO material_batches VALUES (?,'A',?,1,25,null)", id, id);
            db.update("INSERT INTO purchase_receive_items VALUES ('r',?,?,'kg',null)", id, kg);
        }
        tx.executeWithoutResult(s -> fees.register("A", new BatchFeeService.Registration("eleven-cents",
                new BigDecimal("0.11"), List.of("mass4", "mass8", "mass13", "mass30"))));
        var detail = fees.detail("A", "eleven-cents", false);
        assertThat(detail.lines()).extracting(BatchFeeService.Line::batchNumber)
                .containsExactly("mass30", "mass13", "mass8", "mass4");
        assertThat(detail.lines()).extracting(BatchFeeService.Line::allocated)
                .containsExactly("0.05", "0.03", "0.02", "0.01");
        assertThat(detail.lines().stream().map(line -> new BigDecimal(line.allocated()))
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(detail.amount());
    }

    @Test
    void smallBatchesCannotExhaustTheFeeBeforeTheLargestBatch() {
        for (int i = 1; i <= 5; i++) {
            String id = "extra" + i;
            db.update("INSERT INTO material_batches VALUES (?,'A',?,1,25,null)", id, id);
            db.update("INSERT INTO purchase_receive_items VALUES ('r',?,1,'kg',null)", id);
        }
        tx.executeWithoutResult(s -> fees.register("A", new BatchFeeService.Registration("five-cents",
                new BigDecimal("0.05"), List.of("small", "extra1", "extra2", "extra3", "extra4", "extra5", "medium"))));
        var detail = fees.detail("A", "five-cents", false);
        assertThat(detail.lines().getFirst().batchNumber()).isEqualTo("medium");
        assertThat(detail.lines()).extracting(BatchFeeService.Line::allocated)
                .containsExactly("0.01", "0.01", "0.01", "0.01", "0.01", "0.00", "0.00");
        assertThat(detail.lines().stream().map(line -> new BigDecimal(line.allocated()))
                .reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo(detail.amount());
    }

    @Test
    void smallFeesBreakEqualRemaindersByActualMass() {
        tx.executeWithoutResult(s -> fees.register("A", new BatchFeeService.Registration("tiny",
                new BigDecimal("0.03"), List.of("small", "medium", "heavy"))));
        // Exact shares in cents are 1.5, 1 and 0.5. The tied cent goes to heavy.
        assertThat(fees.detail("A", "tiny", false).lines()).extracting(BatchFeeService.Line::allocated)
                .containsExactly("0.02", "0.01", "0.00");
    }

    @Test
    void onlyRegisteredLocalDocumentsAndBatches() {
        register("local", "small");
        db.update("INSERT INTO batch_fee_documents(factory_id,fee_number,amount) VALUES ('B','unregistered',1)");
        assertThat(fees.numbers("A")).contains("local").doesNotContain("unregistered");
        assertThat(fees.numbers("B")).containsExactly("unregistered");
        assertThatThrownBy(() -> fees.detail("B", "local", false)).hasMessage("FEE_NOT_FOUND");
        assertThatThrownBy(() -> fees.detail("A", "unregistered", false)).hasMessage("FEE_NOT_FOUND");
        assertThatThrownBy(() -> register("mixed", "heavy", "foreign")).isInstanceOf(BusinessException.class);
        assertThat(fees.numbers("A")).doesNotContain("mixed");
    }

    @Test
    void foreignBatchLineCannotExposeEvenTheBatchNumber() {
        register("legacy", "heavy");
        db.update("INSERT INTO batch_fee_lines VALUES ('A','legacy','6')");
        var detail = fees.detail("A", "legacy", false);
        assertThat(detail.status()).isEqualTo("CANNOT_ALLOCATE");
        assertThat(detail.lines()).extracting(BatchFeeService.Line::batchNumber).containsExactly("heavy", null);
        assertThat(detail.lines()).allMatch(line -> line.allocated() == null);
    }

    private static final String ROOT = "/api/mobile/C/trade-documents/";
    private final ObjectMapper json = new ObjectMapper();

    private class Entry {
        final User user = new User();
        final PermissionService permissions = mock(PermissionService.class);
        final FactoryConfigService modules = mock(FactoryConfigService.class);
        final PriceMaskResolver prices = mock(PriceMaskResolver.class);
        final MockMvc mvc;

        Entry(String factory) {
            user.setId(1L);
            user.setRoleCode("warehouse_manager");
            user.setFactoryId(factory);
            var users = mock(UserRepository.class);
            when(users.findById(1L)).thenReturn(Optional.of(user));
            when(users.findByIdAndFactoryId(1L, factory)).thenReturn(Optional.of(user));
            var access = mock(UserModuleAccessService.class);
            when(access.canAccessModule(eq(user), anyString())).thenReturn(true);
            mvc = MockMvcBuilders.standaloneSetup(new TradeDocumentController(tasks, fees, users, permissions, prices))
                    .setControllerAdvice(new GlobalExceptionHandler())
                    .defaultRequest(get("/").requestAttr("userId", 1L).contentType("application/json"))
                    .addInterceptors(new PermissionInterceptor(permissions, users, json),
                            new ModuleEnabledInterceptor(modules, access, users, json)).build();
        }

        MockHttpServletRequestBuilder signed(MockHttpServletRequestBuilder request) {
            return request.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, user.getFactoryId(), user.getRoleCode()));
        }

        String write(MockHttpServletRequestBuilder request) {
            return tx.execute(s -> {
                try {
                    return mvc.perform(signed(request)).andExpect(status().isOk())
                            .andExpect(jsonPath("$.success").value(true)).andReturn().getResponse().getContentAsString();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
        }
    }

    @Test
    void registrationRequiresPriceEvenWithFinanceWrite() throws Exception {
        var entry = new Entry("A");
        when(entry.permissions.hasAnyPermission(entry.user, "finance:read_write")).thenReturn(true);
        when(entry.modules.isModuleEnabled("A", "finance")).thenReturn(true);
        when(entry.prices.shouldMaskPrice("hidden")).thenReturn(true);
        String url = "/api/mobile/A/trade-documents/fees";
        String body = json.writeValueAsString(new BatchFeeService.Registration("price", BigDecimal.ONE, List.of("heavy")));
        entry.mvc.perform(entry.signed(post(url).header("Authorization", "hidden").content(body)))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("PRICE_REQUIRED"));
        for (String table : List.of("batch_fee_documents", "batch_fee_lines")) {
            assertThat(db.queryForObject("SELECT count(*) FROM " + table + " WHERE fee_number='price'", Integer.class)).isZero();
        }
        entry.write(post(url).header("Authorization", "visible").content(body));
        assertThat(fees.detail("A", "price", false).lines()).hasSize(1);
    }

    @Test
    void factoryACannotCreateATaskInFactoryB() throws Exception {
        var entry = new Entry("A");
        when(entry.permissions.hasAnyPermission(entry.user, "operations:read_write")).thenReturn(true);
        when(entry.modules.isModuleEnabled("B", "operations")).thenReturn(true);
        String body = json.writeValueAsString(new CollaborationService.Create("cross-factory", "verify", warehouse_manager));
        entry.mvc.perform(entry.signed(post("/api/mobile/B/trade-documents/tasks").content(body)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.meta.factoryId").value("A"))
                .andExpect(jsonPath("$.meta.module").value("operations"));
        assertThat(db.queryForObject("SELECT count(*) FROM collaboration_documents WHERE task_id='cross-factory'",
                Integer.class)).isZero();
    }

    @Test
    void taskPermissionsModulesAndOwnerScope() throws Exception {
        var entry = new Entry("C");
        String url = ROOT + "tasks";
        String create = json.writeValueAsString(new CollaborationService.Create("mine", "verify", warehouse_manager));
        var other = tx.execute(s -> tasks.create("C", new CollaborationService.Create("other", "verify", finance_manager)));
        String close = json.writeValueAsString(new CollaborationService.Change(DONE, other.getVersion()));
        String change = url + "/" + other.getId() + "/status";
        for (var request : List.of(get(url), post(url).content(create), post(change).content(close))) {
            entry.mvc.perform(entry.signed(request)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        }
        when(entry.permissions.hasAnyPermission(entry.user, "operations:read_write")).thenReturn(true);
        when(entry.permissions.hasAnyPermission(entry.user, "dashboard:read", "operations:read")).thenReturn(true);
        for (var request : List.of(get(url), post(url).content(create), post(change).content(close))) {
            entry.mvc.perform(entry.signed(request)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.actionHint").isNotEmpty());
        }
        when(entry.modules.isModuleEnabled("C", "operations")).thenReturn(true);
        // Legacy userId alone passes the interceptors but cannot authorize a factory write.
        for (var request : List.of(post(url).content(create), post(change).content(close))) {
            entry.mvc.perform(request).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("FACTORY_ONLY"));
        }
        entry.mvc.perform(entry.signed(post(url).content(create.replace("warehouse_manager", "factory_admin"))))
                .andExpect(status().isBadRequest());
        entry.mvc.perform(entry.signed(post(change).content(close))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("TASK_OWNER_ONLY"));
        var mine = json.readTree(entry.write(post(url).content(create))).get("data");
        when(entry.permissions.hasAnyPermission(entry.user, "operations:read_write")).thenReturn(false);
        entry.mvc.perform(entry.signed(get(url))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1)).andExpect(jsonPath("$.data[0].taskId").value("mine"));
        when(entry.permissions.hasPermission(entry.user, "operations:read_write")).thenReturn(true);
        entry.mvc.perform(entry.signed(get(url))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].taskId", org.hamcrest.Matchers.containsInAnyOrder("other", "mine")));
        var result = entry.write(post(url + "/" + mine.get("id").asText() + "/status").content(close));
        assertThat(json.readTree(result).at("/data/status").asText()).isEqualTo("DONE");
        assertThat(db.queryForObject("SELECT status FROM collaboration_documents WHERE factory_id='C' AND task_id='mine'",
                String.class)).isEqualTo("DONE");
    }

    @Test
    void anyUnknownOrZeroWeightBlocksTheWholeFee() {
        for (String batch : List.of("unknown", "zero")) {
            register(batch, "heavy", batch);
            var result = fees.detail("A", batch, false);
            assertThat(result.status()).isEqualTo("CANNOT_ALLOCATE");
            assertThat(result.lines()).hasSize(2).allMatch(l -> l.allocated() == null);
        }
    }
}
