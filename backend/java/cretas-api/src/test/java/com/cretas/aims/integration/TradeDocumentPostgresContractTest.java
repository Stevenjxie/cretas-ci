package com.cretas.aims.integration;

import com.cretas.aims.controller.TradeDocumentController;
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
        db.execute("INSERT INTO factories VALUES ('A'),('B')");
        db.execute("""
                CREATE TABLE material_batches(id varchar(191) PRIMARY KEY, factory_id text, batch_number text,
                    receipt_quantity numeric, unit_price numeric, deleted_at timestamp)
                """);
        db.execute("CREATE TABLE purchase_receive_records(id text PRIMARY KEY, factory_id text, status text, deleted_at timestamp)");
        db.execute("CREATE TABLE purchase_receive_items(receive_record_id text, material_batch_id text, received_quantity numeric, unit text, deleted_at timestamp)");
        new ResourceDatabasePopulator(new ClassPathResource("db/flyway/V20261215_6763__collaboration_and_batch_fees.sql")).execute(source);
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
        var done = tx.execute(s -> tasks.change("A", doc.getId(), finance_manager, close));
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
        assertThat(fees.numbers("A")).contains("local").doesNotContain("unregistered");
        assertThat(fees.numbers("B")).isEmpty();
        assertThatThrownBy(() -> fees.detail("B", "local", false)).hasMessage("FEE_NOT_FOUND");
        assertThatThrownBy(() -> fees.detail("A", "unregistered", false)).hasMessage("FEE_NOT_FOUND");
        assertThatThrownBy(() -> register("mixed", "heavy", "foreign")).isInstanceOf(BusinessException.class);
        assertThat(fees.numbers("A")).doesNotContain("mixed");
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
