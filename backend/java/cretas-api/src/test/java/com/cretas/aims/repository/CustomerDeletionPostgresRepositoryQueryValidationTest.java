package com.cretas.aims.repository;

import com.cretas.aims.controller.CustomerController;
import com.cretas.aims.controller.SalesOpportunityController;
import com.cretas.aims.controller.ShipmentController;
import com.cretas.aims.controller.inventory.SalesController;
import com.cretas.aims.dto.customer.CustomerExportDTO;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.SalesOpportunity;
import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.ReturnType;
import com.cretas.aims.entity.enums.OpportunityStage;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.repository.inventory.ReturnOrderRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.DataScopeRouteInterceptor;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.SalesOpportunityService;
import com.cretas.aims.service.ShipmentRecordService;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import com.cretas.aims.service.inventory.impl.ReturnOrderServiceImpl;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.utils.ExcelUtil;
import jakarta.persistence.EntityManager;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DataJpaTest(showSql = false, properties = {
        "spring.jpa.hibernate.ddl-auto=create", "spring.flyway.enabled=false"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CustomerServiceImpl.class, CustomerMapper.class, ExcelUtil.class, com.cretas.aims.security.BusinessRowScope.class})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class CustomerDeletionPostgresRepositoryQueryValidationTest {

    private static final String SCHEMA = "customer_delete_" + UUID.randomUUID().toString().replace("-", "");
    private static final String FACTORY = "IT-CUSTOMER-DELETE";
    private static final String OTHER_FACTORY = "IT-CUSTOMER-DELETE-OTHER";
    private static final String CUSTOMER = "CUST-B027";
    private static final String NAME = "客户删除验证";
    private static final String CODE = "B027-RESERVED";
    private static final String CUSTOMERS_PATH = "/api/mobile/" + FACTORY + "/customers";
    private static final String CUSTOMER_PATH = CUSTOMERS_PATH + "/" + CUSTOMER;
    private static final String ORDERS_PATH = "/api/mobile/" + FACTORY + "/sales/orders/";

    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    @Autowired private SalesOrderRepository salesOrders;
    @Autowired private ShipmentRecordRepository shipments;
    @Autowired private ReturnOrderRepository returns;
    @Autowired private SalesOpportunityRepository opportunities;
    @Autowired private OpportunityStageHistoryRepository opportunityHistory;
    @Autowired private UserRepository users;
    @Autowired private CustomerService customerService;
    @Autowired private ExcelUtil excelUtil;
    @Autowired private PlatformTransactionManager transactionManager;
    @MockBean private DataScopeResolver dataScopeResolver;
    private MockMvc mvc;
    private Long actorId;

    @BeforeAll
    static void createSchema() throws Exception {
        try (var connection = postgres(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
        }
    }

    @AfterAll
    static void dropSchema() throws Exception {
        try (var connection = postgres(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", CustomerDeletionPostgresRepositoryQueryValidationTest::postgresUrl);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", CustomerDeletionPostgresRepositoryQueryValidationTest::postgresPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        registry.add("spring.datasource.hikari.data-source-properties.stringtype", () -> "unspecified");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @BeforeEach
    void setup() {
        for (String factoryId : List.of(FACTORY, OTHER_FACTORY)) {
            Factory factory = new Factory();
            factory.setId(factoryId);
            factory.setName(factoryId);
            em.persist(factory);
        }
        actorId = persistUser(FACTORY);
        Customer customer = new Customer();
        customer.setId(CUSTOMER);
        customer.setFactoryId(FACTORY);
        customer.setCode(CODE);
        customer.setCustomerCode(CODE);
        customer.setName(NAME);
        customer.setCreatedBy(actorId);
        em.persist(customer);
        em.flush();
        em.clear();

        var mobileService = mock(MobileService.class);
        var user = new UserDTO();
        user.setId(actorId);
        when(mobileService.getUserFromToken("fixture-token")).thenReturn(user);
        var customerController = new CustomerController(customerService, mobileService, null, null);
        var salesService = new SalesServiceImpl(salesOrders, null, null, null, customers, null, null, null);
        var salesController = new SalesController(salesService, null, null, null, salesOrders, null,
                null, null, null, null, null, null);
        var shipmentController = new ShipmentController(new ShipmentRecordService(shipments, customers));
        var opportunityController = new SalesOpportunityController(
                new SalesOpportunityService(opportunities, opportunityHistory), customers, users);
        mvc = MockMvcBuilders.standaloneSetup(customerController, salesController, shipmentController, opportunityController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void deletedDraftAllowsSoftDeletionAndRepeatReturns404() throws Exception {
        // The production FK is kept by the database, independent of the JPA display mapping.
        jdbc.execute("ALTER TABLE sales_orders ADD CONSTRAINT fk_so_customer "
                + "FOREIGN KEY (customer_id) REFERENCES customers(id)");
        salesOrder("deleted-draft", FACTORY, true);
        assertThat(customers.existsByFactoryIdAndName(FACTORY, NAME)).isTrue();
        assertThat(customers.existsByFactoryIdAndCustomerCode(FACTORY, CODE)).isTrue();
        assertThat(customerService.getActiveCustomers(FACTORY)).hasSize(1);
        assertThat(readExport()).extracting(CustomerExportDTO::getName).containsExactly(NAME);

        mvc.perform(delete(CUSTOMER_PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
        flushAndClear();

        assertThat(deletionTime()).isNotNull();
        assertThat(jdbc.queryForObject("SELECT customer_id FROM sales_orders WHERE id = 'deleted-draft'",
                String.class)).isEqualTo(CUSTOMER);
        assertThat(customers.findByFactoryId(FACTORY)).isEmpty();
        assertThat(customers.findByFactoryIdAndIsActiveTrue(FACTORY, PageRequest.of(0, 20))).isEmpty();
        assertThat(customers.existsByFactoryIdAndName(FACTORY, NAME)).isFalse();
        assertThat(customers.existsByFactoryIdAndCustomerCode(FACTORY, CODE)).isFalse();
        assertThat(customerService.getActiveCustomers(FACTORY)).isEmpty();
        assertThat(readExport()).isEmpty();
        mvc.perform(get(ORDERS_PATH + "deleted-draft")).andExpect(status().isNotFound());
        mvc.perform(delete(CUSTOMER_PATH)).andExpect(status().isNotFound());
    }

    @Test
    void liveSalesOrdersBlockAndLeaveCustomerUnchanged() throws Exception {
        salesOrder("live-1", FACTORY, false);
        salesOrder("live-2", FACTORY, false);
        salesOrder("deleted", FACTORY, true);
        salesOrder("other", OTHER_FACTORY, false);
        expectBlocker("销售订单 2 条");
    }

    @Test
    void existingDataScopeDenialLeavesTheCustomerUnchanged() throws Exception {
        doThrow(new BusinessException(403, "该记录不在当前账号的数据范围内"))
                .when(dataScopeResolver).assertCanAccess(FACTORY, actorId);
        mvc.perform(delete(CUSTOMER_PATH)
                        .requestAttr(DataScopeRouteInterceptor.RESOURCE_ATTRIBUTE, "customers"))
                .andExpect(status().isForbidden());
        flushAndClear();
        assertThat(deletionTime()).isNull();
    }

    @Test
    void anotherFactoryWithSameCustomerIdDoesNotBlockOrRevealName() throws Exception {
        salesOrder("other", OTHER_FACTORY, false);
        assertThat(salesOrders.findById("other").orElseThrow().getCustomerName()).isNull();
        mvc.perform(delete(CUSTOMER_PATH)).andExpect(status().isOk());
        flushAndClear();
        assertThat(deletionTime()).isNotNull();
    }

    @Test
    void historicalOrderDetailCanReadNameAfterCustomerDeletion() throws Exception {
        mvc.perform(delete(CUSTOMER_PATH)).andExpect(status().isOk());
        flushAndClear();
        assertThat(deletionTime()).isNotNull();

        // Reproduce the legacy/racing-writer shape: the FK still accepts a stored
        // customer ID even though the normal Customer query no longer returns it.
        salesOrder("historical", FACTORY, false);
        assertThat(customers.findByIdAndFactoryId(CUSTOMER, FACTORY)).isEmpty();
        assertThat(em.getMetamodel().entity(SalesOrder.class).getAttributes())
                .extracting(jakarta.persistence.metamodel.Attribute::getName).doesNotContain("customer");
        em.clear();
        mvc.perform(get(ORDERS_PATH + "historical"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.customerId").value(CUSTOMER))
                .andExpect(jsonPath("$.data.customerName").value(NAME))
                .andExpect(jsonPath("$.data.customer").doesNotExist());
    }

    @Test
    void shipmentAndReturnDetailsKeepHistoricalNameInsideTheirFactory() throws Exception {
        mvc.perform(delete(CUSTOMER_PATH)).andExpect(status().isOk());
        flushAndClear();
        for (String factoryId : List.of(FACTORY, OTHER_FACTORY)) {
            ShipmentRecord shipment = new ShipmentRecord();
            shipment.setId(factoryId);
            shipment.setFactoryId(factoryId);
            shipment.setShipmentNumber(factoryId);
            shipment.setCustomerId(CUSTOMER);
            shipment.setProductName("测试产品");
            shipment.setQuantity(BigDecimal.ONE);
            shipment.setUnit("箱");
            shipment.setShipmentDate(LocalDate.of(2026, 11, 24));
            shipment.setRecordedBy(actorId);
            em.persist(shipment);

            ReturnOrder returned = new ReturnOrder();
            returned.setId(factoryId);
            returned.setFactoryId(factoryId);
            returned.setReturnNumber(factoryId);
            returned.setCounterpartyId(CUSTOMER);
            returned.setReturnType(ReturnType.SALES_RETURN);
            returned.setReturnDate(LocalDate.of(2026, 11, 24));
            returned.setCreatedBy(actorId);
            em.persist(returned);
        }
        flushAndClear();

        mvc.perform(get("/api/mobile/{factory}/shipments/{id}", FACTORY, FACTORY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.customerName").value(NAME));
        mvc.perform(get("/api/mobile/{factory}/shipments/{id}", OTHER_FACTORY, OTHER_FACTORY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.customerName").doesNotExist());

        var returnService = new ReturnOrderServiceImpl(returns, null, null, null);
        ReflectionTestUtils.setField(returnService, "customerRepository", customers);
        assertThat(returnService.getReturnOrderDetail(FACTORY, FACTORY).getCounterpartyName()).isEqualTo(NAME);
        assertThat(returnService.getReturnOrderDetail(OTHER_FACTORY, OTHER_FACTORY).getCounterpartyName()).isNull();
    }

    @Test
    void archivedCustomerNameMatchesBetweenReturnListAndDetail() throws Exception {
        mvc.perform(delete(CUSTOMER_PATH)).andExpect(status().isOk());
        for (String factoryId : List.of(FACTORY, OTHER_FACTORY)) {
            var returned = new ReturnOrder();
            returned.setId(factoryId);
            returned.setFactoryId(factoryId);
            returned.setReturnNumber(factoryId);
            returned.setCounterpartyId(CUSTOMER);
            returned.setReturnType(ReturnType.SALES_RETURN);
            returned.setReturnDate(LocalDate.of(2026, 11, 24));
            returned.setCreatedBy(actorId);
            em.persist(returned);
        }
        flushAndClear();

        var returnService = new ReturnOrderServiceImpl(returns, null, null, null);
        ReflectionTestUtils.setField(returnService, "customerRepository", customers);
        for (String factoryId : List.of(FACTORY, OTHER_FACTORY)) {
            var detail = returnService.getReturnOrderDetail(factoryId, factoryId);
            assertThat(detail.getCounterpartyName()).isEqualTo(factoryId.equals(FACTORY) ? NAME : null);
            em.clear();
            assertThat(returnService.getReturnOrders(factoryId, ReturnType.SALES_RETURN, null, 1, 10).getContent())
                    .extracting(ReturnOrder::getCounterpartyName).containsExactly(detail.getCounterpartyName());
        }
    }

    @Test
    void archivedCustomerRemainsVisibleOnOpportunityListAndDetail() throws Exception {
        mvc.perform(delete(CUSTOMER_PATH)).andExpect(status().isOk());
        flushAndClear();
        var opportunity = SalesOpportunity.builder().factoryId(FACTORY).customerId(CUSTOMER)
                .title("Historical opportunity").stage(OpportunityStage.LEAD).ownerId(actorId).createdBy(actorId).build();
        em.persist(opportunity);
        flushAndClear();

        String path = "/api/mobile/" + FACTORY + "/sales-opportunity";
        mvc.perform(get(path + "/" + opportunity.getId())).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.customer.name").value(NAME));
        em.clear();
        mvc.perform(get(path)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[0].customer.name").value(NAME));
    }

    @Test
    void deletionConflictUsesRequestedLanguageForDocumentAndHint() throws Exception {
        salesOrder("localized-blocker", FACTORY, false);
        flushAndClear();
        for (String[] translation : List.of(
                new String[]{"zh-CN", "销售订单", "对应业务页面"},
                new String[]{"en-US", "Sales orders", "business pages"},
                new String[]{"it-IT", "Ordini di vendita", "pagine operative"})) {
            try (var ignored = RequestLocaleContext.bind(translation[0])) {
                mvc.perform(delete(CUSTOMER_PATH)).andExpect(status().isConflict())
                        .andExpect(jsonPath("$.message").value(containsString(translation[1])))
                        .andExpect(jsonPath("$.message").value(containsString("1")))
                        .andExpect(jsonPath("$.actionHint").value(containsString(translation[2])));
            }
        }
        assertThat(deletionTime()).isNull();
    }

    @Test
    void historicalNameCanBeCreatedAgain() throws Exception {
        mvc.perform(delete(CUSTOMER_PATH)).andExpect(status().isOk());
        flushAndClear();
        mvc.perform(post(CUSTOMERS_PATH).header("Authorization", "Bearer fixture-token")
                        .contentType("application/json").content("{\"name\": \"" + NAME + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.name").value(NAME));
        flushAndClear();
        assertThat(customers.findByFactoryId(FACTORY)).singleElement()
                .satisfies(customer -> {
                    assertThat(customer.getName()).isEqualTo(NAME);
                    assertThat(customer.getCustomerCode()).isNotBlank().isNotEqualTo(CODE);
                });
        assertThat(deletionTime()).isNotNull();
    }

    @Test
    void excelRowsUseAuthenticatedCreatorAndRejectMissingOrCrossFactoryActor() throws Exception {
        var actor = seedImportFactory("CREATOR");
        String path = "/api/mobile/" + actor.factoryId() + "/customers/import";
        var file = customerFile(importRow("B322-NEW"));
        mvc.perform(multipart(path).file(file)).andExpect(status().isUnauthorized());
        mvc.perform(multipart(path).file(file).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, actorId, FACTORY, "factory_super_admin")))
                .andExpect(status().isForbidden());
        mvc.perform(multipart(path).file(file).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.successCount").value(1))
                .andExpect(jsonPath("$.data.successData[0].createdBy").value(actor.id()));
        assertThat(customers.findByFactoryId(actor.factoryId())).extracting(Customer::getCreatedBy).containsExactly(actor.id());
    }

    @Test
    void excelConstraintFailureDoesNotRollBackOtherRowsOrCaller() throws Exception {
        var actor = seedImportFactory("TRANSACTION");
        String path = "/api/mobile/" + actor.factoryId() + "/customers/import";
        var caller = new TransactionTemplate(transactionManager);
        caller.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        caller.executeWithoutResult(transaction -> {
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() ->
                    mvc.perform(multipart(path).file(customerFile(importRow("x".repeat(51)), importRow("B322-AFTER"),
                                    importRow("B322-LAST"))).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.data.failureDetails[0].rowNumber").value(2))
                            .andExpect(jsonPath("$.data.successCount").value(2)));
            assertThat(transaction.isRollbackOnly()).isFalse();
        });
        assertThat(customers.findByFactoryId(actor.factoryId())).extracting(Customer::getCustomerCode)
                .containsExactlyInAnyOrder("B322-AFTER", "B322-LAST");
    }

    @Test
    void excelReportsArchivedCodeAndContinuesAfterTheConflict() throws Exception {
        var actor = seedImportFactory("ARCHIVE");
        var fixture = new TransactionTemplate(transactionManager);
        fixture.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        fixture.executeWithoutResult(status -> {
            var archived = new Customer();
            archived.setFactoryId(actor.factoryId());
            archived.setCustomerCode(CODE);
            archived.setCode(CODE);
            archived.setName("Archived customer");
            archived.setCreatedBy(actor.id());
            archived.setDeletedAt(LocalDateTime.now());
            em.persist(archived);
        });
        String path = "/api/mobile/" + actor.factoryId() + "/customers/import";
        var exported = customerFile(importRow(CODE), importRow("B322-VALID"));
        byte[] shiftedBytes;
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(exported.getBytes()));
             var output = new ByteArrayOutputStream()) {
            workbook.getSheetAt(0).shiftRows(1, 2, 1);
            workbook.write(output);
            shiftedBytes = output.toByteArray();
        }
        var file = new MockMultipartFile("file", "customers.xlsx", exported.getContentType(), shiftedBytes);
        mvc.perform(multipart(path).file(file)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.failureDetails[0].rowNumber").value(3))
                .andExpect(jsonPath("$.data.failureDetails[0].reason").value(containsString("第3行")))
                .andExpect(jsonPath("$.data.failureDetails[0].reason").value(containsString(CODE)))
                .andExpect(jsonPath("$.data.successCount").value(1));
        assertThat(customers.findByFactoryId(actor.factoryId())).extracting(Customer::getCustomerCode)
                .containsExactly("B322-VALID");
    }

    @ParameterizedTest(name = "{0} isolates factory and deletion state")
    @MethodSource("directReferences")
    void directDocumentCountsAreScoped(String table, String column, String label,
                                       String typeColumn, String typeValue) throws Exception {
        // For these side tables, seed only the columns used by the guard. Leave the
        // actual table, column types and relevant FKs in place in the rolled-back fixture.
        allowReferenceFixture(table, "id", "factory_id", column, typeColumn);
        insertReference(table, column, FACTORY, false, typeColumn, typeValue);
        insertReference(table, column, FACTORY, false, typeColumn, typeValue);
        insertReference(table, column, FACTORY, true, typeColumn, typeValue);
        insertReference(table, column, OTHER_FACTORY, false, typeColumn, typeValue);
        if (!typeColumn.isEmpty()) {
            String otherType = "return_type".equals(typeColumn) ? "PURCHASE_RETURN" : "SUPPLIER";
            insertReference(table, column, FACTORY, false, typeColumn, otherType);
        }

        expectBlocker(label + " 2 条");
    }

    @Test
    void notesAndDerivedPriceHistoryDoNotBlock() throws Exception {
        for (String table : List.of("call_records", "wechat_records", "customer_tracking_records",
                "customer_sales_user_history", "customer_price_history")) {
            allowReferenceFixture(table, "id", "factory_id", "customer_id");
            insertReference(table, "customer_id", FACTORY, false, "", "");
        }
        mvc.perform(delete(CUSTOMER_PATH)).andExpect(status().isOk());
        flushAndClear();
        assertThat(deletionTime()).isNotNull();
        for (String table : List.of("call_records", "wechat_records", "customer_tracking_records",
                "customer_sales_user_history", "customer_price_history")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE customer_id = ?",
                    Long.class, CUSTOMER)).isEqualTo(1L);
        }
    }

    @Test
    void legacyPrepaymentWithoutDeleteColumnBlocksEvenWhenParentOrderIsHidden() throws Exception {
        jdbc.execute("CREATE TABLE sales_order_prepayment_records_items (id uuid PRIMARY KEY, parent_id varchar(100))");
        salesOrder("legacy-prepayment", FACTORY, true);
        salesOrder("legacy-other", OTHER_FACTORY, true);
        jdbc.update("INSERT INTO sales_order_prepayment_records_items VALUES (?, ?), (?, ?)",
                UUID.randomUUID(), "legacy-prepayment", UUID.randomUUID(), "legacy-other");
        expectBlocker("历史预收款 1 条");
    }

    @Test
    void recallUsesLiveSameFactoryLinksAndCountsEventsOnce() throws Exception {
        allowReferenceFixture("sales_delivery_records", "id", "factory_id", "customer_id");
        allowReferenceFixture("recall_events", "id", "factory_id");
        allowReferenceFixture("business_links", "id", "factory_id");
        jdbc.update("INSERT INTO sales_delivery_records (id, factory_id, customer_id, deleted_at) "
                        + "VALUES ('delivery-1', ?, ?, now()), ('delivery-2', ?, ?, now()), ('delivery-other', ?, ?, now())",
                FACTORY, CUSTOMER, FACTORY, CUSTOMER, OTHER_FACTORY, CUSTOMER);
        jdbc.update("INSERT INTO recall_events (id, factory_id, deleted_at) "
                + "VALUES (150, ?, null), (151, ?, now()), (152, ?, null), (153, ?, null)",
                FACTORY, FACTORY, OTHER_FACTORY, FACTORY);
        insertRecallLink(FACTORY, 150, "delivery-1", false);
        insertRecallLink(FACTORY, 150, "delivery-2", false);
        insertRecallLink(FACTORY, 151, "delivery-1", false);
        insertRecallLink(OTHER_FACTORY, 152, "delivery-other", false);
        insertRecallLink(FACTORY, 153, "delivery-1", true);
        insertRecallLink(FACTORY, 153, "delivery-other", false);

        expectBlocker("召回事件 1 条");
    }

    @Test
    void recallExplicitNumericCustomerTargetUsesParentFactoryAndIgnoresBatchSentinel() throws Exception {
        allowReferenceFixture("recall_events", "id", "factory_id");
        allowReferenceFixture("recall_actions", "id", "recall_event_id");
        jdbc.update("UPDATE customers SET id = '773' WHERE id = ?", CUSTOMER);
        jdbc.update("INSERT INTO recall_events (id, factory_id, deleted_at) "
                        + "VALUES (160, ?, null), (161, ?, null), (162, ?, null), (163, ?, null)",
                FACTORY, OTHER_FACTORY, FACTORY, FACTORY);
        jdbc.update("INSERT INTO recall_actions (recall_event_id, target_entity_type, target_entity_id, deleted_at) "
                + "VALUES (160, 'CUSTOMER', 773, null), (161, 'CUSTOMER', 773, null), "
                + "(162, 'CUSTOMER', 773, now()), (163, 'BATCH', 773, null), (163, 'CUSTOMER', 0, null)");
        mvc.perform(delete(CUSTOMERS_PATH + "/773"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("召回事件 1 条")));
        assertThat(jdbc.queryForObject("SELECT deleted_at FROM customers WHERE id = '773'", LocalDateTime.class))
                .isNull();
    }

    @Test
    void deletionLockConflictsWithTheKeyShareLockUsedByForeignKeyInserts() throws Exception {
        String lockFactory = "IT-CUSTOMER-LOCK";
        String lockCustomer = "IT-CUSTOMER-LOCK-ROW";
        var seed = new TransactionTemplate(transactionManager);
        seed.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        seed.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL lock_timeout TO '1s'");
            Factory factory = new Factory();
            factory.setId(lockFactory);
            factory.setName(lockFactory);
            em.persist(factory);
            Customer customer = new Customer();
            customer.setId(lockCustomer);
            customer.setFactoryId(lockFactory);
            customer.setCode(CODE);
            customer.setCustomerCode(CODE);
            customer.setName(NAME);
            customer.setCreatedBy(persistUser(lockFactory));
            em.persist(customer);
        });

        assertThat(customers.findForDeletion(lockFactory, lockCustomer)).isPresent();
        try (var connection = postgres(); var statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + SCHEMA);
            statement.execute("SET lock_timeout TO '300ms'");
            try (var query = connection.prepareStatement("SELECT id FROM customers WHERE id = ? FOR KEY SHARE")) {
                query.setString(1, lockCustomer);
                SQLException blocked = catchThrowableOfType(query::executeQuery, SQLException.class);
                assertNotNull(blocked);
                assertThat(blocked.getSQLState()).isEqualTo("55P03");
            }
        }
    }

    private void expectBlocker(String message) throws Exception {
        mvc.perform(delete(CUSTOMER_PATH))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString(message)))
                .andExpect(jsonPath("$.actionHint").value(containsString("对应业务页面")));
        flushAndClear();
        assertThat(deletionTime()).isNull();
    }

    private void salesOrder(String id, String factory, boolean deleted) {
        var order = new SalesOrder();
        order.setId(id);
        order.setFactoryId(factory);
        order.setOrderNumber(id);
        order.setCustomerId(CUSTOMER);
        order.setOrderDate(LocalDate.of(2026, 11, 24));
        order.setStatus(SalesOrderStatus.DRAFT);
        order.setCreatedBy(actorId);
        if (deleted) {
            order.setDeletedAt(LocalDateTime.of(2026, 11, 23, 10, 0));
        }
        em.persist(order);
        flushAndClear();
    }

    private void insertRecallLink(String factory, long eventId, String deliveryId, boolean deleted) {
        jdbc.update("INSERT INTO business_links (id, factory_id, owner_type, owner_id, target_type, target_id, "
                        + "link_type, deleted_at) VALUES (?, ?, 'RECALL_EVENT', ?, 'SALES_DELIVERY', ?, 'sale', ?)",
                UUID.randomUUID().toString(), factory, String.valueOf(eventId), deliveryId,
                deleted ? LocalDateTime.now() : null);
    }

    private void allowReferenceFixture(String table, String... requiredColumns) {
        List<String> required = List.of(requiredColumns);
        jdbc.queryForList("SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND table_name = ? AND is_nullable = 'NO'",
                String.class, table).stream()
                .filter(column -> !required.contains(column))
                .forEach(column -> jdbc.execute("ALTER TABLE " + table + " ALTER COLUMN " + column + " DROP NOT NULL"));
    }

    private void insertReference(String table, String column, String factory, boolean deleted,
                                 String typeColumn, String typeValue) {
        String keyType = jdbc.queryForObject("SELECT data_type FROM information_schema.columns "
                        + "WHERE table_schema = current_schema() AND table_name = ? AND column_name = 'id'",
                String.class, table);
        String typeField = typeColumn.isEmpty() ? "" : ", " + typeColumn;
        String typeParameter = typeColumn.isEmpty() ? "" : ", ?";
        LocalDateTime deletedAt = deleted ? LocalDateTime.now() : null;
        if ("character varying".equals(keyType)) {
            var parameters = new java.util.ArrayList<Object>();
            parameters.add(UUID.randomUUID().toString());
            parameters.add(factory);
            parameters.add(CUSTOMER);
            parameters.add(deletedAt);
            if (!typeColumn.isEmpty()) {
                parameters.add(typeValue);
            }
            jdbc.update("INSERT INTO " + table + " (id, factory_id, " + column + ", deleted_at" + typeField
                    + ") VALUES (?, ?, ?, ?" + typeParameter + ")", parameters.toArray());
        } else {
            jdbc.update("INSERT INTO " + table + " (factory_id, " + column + ", deleted_at) VALUES (?, ?, ?)",
                    factory, CUSTOMER, deletedAt);
        }
    }

    static Stream<Arguments> directReferences() {
        return Stream.of(
                Arguments.of("sales_delivery_records", "customer_id", "发货单", "", ""),
                Arguments.of("shipment_records", "customer_id", "出货记录", "", ""),
                Arguments.of("return_orders", "counterparty_id", "销售退货单", "return_type", "SALES_RETURN"),
                Arguments.of("ar_ap_transactions", "counterparty_id", "应收及预收账务记录", "counterparty_type", "CUSTOMER"),
                Arguments.of("ar_posting_pending", "customer_id", "应收补账记录", "", ""),
                Arguments.of("payment_records", "customer_id", "客户收款记录", "", ""),
                Arguments.of("invoice_records", "customer_id", "客户开票记录", "", ""),
                Arguments.of("payment_requests", "customer_id", "客户退款申请", "", ""),
                Arguments.of("price_lists", "customer_id", "客户价目", "", ""),
                Arguments.of("operational_quotes", "customer_id", "客户报价单", "", ""),
                Arguments.of("sales_needs", "customer_id", "销售需求", "", ""),
                Arguments.of("sales_opportunities", "customer_id", "销售商机", "", ""),
                Arguments.of("customer_material_arrival_notices", "customer_id", "客户来料通知", "", ""),
                Arguments.of("sales_order_supplied_material_requirements", "customer_id", "销售订单客供料需求", "", ""),
                Arguments.of("production_plans", "customer_id", "客户生产计划", "", ""),
                Arguments.of("material_batches", "owner_customer_id", "客户原料批次（含委外）", "", ""),
                Arguments.of("finished_goods_batches", "owner_customer_id", "客户成品批次（含委外）", "", ""),
                Arguments.of("semi_finished_inventory", "owner_customer_id", "客户半成品库存", "", ""),
                Arguments.of("reusable_container_transactions", "customer_id", "客户周转器具记录", "", ""),
                Arguments.of("product_types", "customer_id", "客户专用产品", "", ""),
                Arguments.of("raw_material_types", "associated_customer_id", "客户专用包材", "", ""),
                Arguments.of("customer_quality_standards", "customer_id", "客户质量标准", "", "")
        );
    }

    private AuthenticatedActor seedImportFactory(String suffix) {
        var fixture = new TransactionTemplate(transactionManager);
        fixture.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return fixture.execute(status -> {
            String id = "IT-B322-" + suffix;
            var factory = new Factory();
            factory.setId(id);
            factory.setName(id);
            em.persist(factory);
            return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, persistUser(id), id, "factory_super_admin");
        });
    }

    private CustomerExportDTO importRow(String code) {
        return CustomerExportDTO.builder().name("Import " + code).customerCode(code).status("启用").build();
    }

    private MockMultipartFile customerFile(CustomerExportDTO... rows) {
        byte[] bytes = excelUtil.exportToExcel(List.of(rows), CustomerExportDTO.class, "客户");
        return new MockMultipartFile("file", "customers.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", bytes);
    }

    private List<CustomerExportDTO> readExport() {
        byte[] bytes = customerService.exportCustomerList(FACTORY, false);
        return excelUtil.importFromExcel(new java.io.ByteArrayInputStream(bytes), CustomerExportDTO.class);
    }

    private LocalDateTime deletionTime() {
        return jdbc.queryForObject("SELECT deleted_at FROM customers WHERE id = ? AND factory_id = ?",
                LocalDateTime.class, CUSTOMER, FACTORY);
    }

    private void flushAndClear() {
        em.flush();
        em.clear();
    }

    private Long persistUser(String factoryId) {
        var user = new User();
        user.setFactoryId(factoryId);
        user.setUsername("customer-delete-" + factoryId);
        user.setPasswordHash("unused-local-fixture");
        em.persist(user);
        return user.getId();
    }

    private static String postgresUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String postgresPassword() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
    }

    private static Connection postgres() throws Exception {
        return DriverManager.getConnection(postgresUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"), postgresPassword());
    }
}
