package com.cretas.aims.integration;

import com.cretas.aims.dto.orchestration.MaterialCheckResult;
import com.cretas.aims.dto.orchestration.MaterialRequirement;
import com.cretas.aims.dto.orchestration.MaterialShortfall;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.factory.FactoryStocktake;
import com.cretas.aims.entity.factory.FactoryStocktakeItem;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.event.SalesOrderFinanceApprovedEvent;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.listener.inventory.SalesOrderReservationReleaseListener;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.QualityInspectionService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.asyncops.AsyncTaskFailureLedger;
import com.cretas.aims.service.asyncops.LedgerRecordingAsyncExceptionHandler;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.factory.FactoryStocktakeService;
import com.cretas.aims.service.factory.impl.FactoryStocktakeServiceImpl;
import com.cretas.aims.service.inventory.FinishedGoodsReservationLock;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.SalesOrderSuppliedMaterialRequirementService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.impl.ApprovedSalesOrderCancellation;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.notification.NotificationService;
import com.cretas.aims.service.orchestration.BomExpansionService;
import com.cretas.aims.service.orchestration.InventoryMatchingService;
import com.cretas.aims.service.orchestration.ProcurementSuggestionService;
import com.cretas.aims.service.orchestration.SupplyChainOrchestrator;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.product.ProductPackagingSpecService;
import com.cretas.aims.service.sales.OperationalQuoteOrderGuard;
import com.cretas.aims.service.sales.SellableLineDomainResolver;
import com.cretas.aims.service.sales.impl.SalesDeliveryBatchAllocationServiceImpl;
import com.cretas.aims.service.scheduling.CancelledPlanScheduleCascade;
import com.cretas.aims.service.shortage.DeliveryRiskCaseStore;
import com.cretas.aims.service.shortage.SalesOrderShortageReportListener;
import com.cretas.aims.service.shortage.ShortageAnalysisService;
import com.cretas.aims.service.shortage.ShortageCaseActionService;
import com.cretas.aims.service.shortage.ShortageCaseListener;
import com.cretas.aims.service.shortage.ShortageCaseService;
import com.cretas.aims.service.shortage.impl.ShortageAnalysisServiceImpl;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Runs real approval, event dispatch, order locks, reservation and PP-AUTO with independent PG transactions. */
@SpringBootTest(classes = SalesOrderFinanceLinkagePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.datasource.hikari.maximum-pool-size=20",
        "management.endpoint.health.validate-group-membership=false"
})
@ActiveProfiles("test")
@DirtiesContext
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_URL", matches = ".+")
class SalesOrderFinanceLinkagePostgresContractTest {

    private static final int WAIT_SECONDS = 10;
    private static final String PRODUCT_NAME = "成品";
    private static final String SCHEMA = "so_linkage_" + UUID.randomUUID().toString().replace("-", "");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @EnableAsync
    @Import({SalesServiceImpl.class, ApprovedSalesOrderCancellation.class, SupplyChainOrchestrator.class,
            InventoryMatchingService.class, FgReservationLedgerService.class, SellableLineDomainResolver.class,
            WarehouseResolver.class, SalesOrderShortageReportListener.class, ShortageCaseListener.class,
            ShortageCaseService.class, ShortageAnalysisServiceImpl.class, CancelledPlanScheduleCascade.class,
            FactoryStocktakeServiceImpl.class, FinishedGoodsRecallGuard.class,
            SalesOrderReservationReleaseListener.class, AsyncTaskFailureLedger.class,
            LedgerRecordingAsyncExceptionHandler.class, FinishedGoodsReservationLock.class,
            SalesDeliveryBatchAllocationServiceImpl.class, ProcurementSuggestionService.class,
            ShortageCaseActionService.class})
    static class Runtime implements AsyncConfigurer {
        final BlockingQueue<Runnable> submitted = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> failures = new LinkedBlockingQueue<>();
        @Autowired ObjectProvider<LedgerRecordingAsyncExceptionHandler> failureHandler;

        @Override
        public Executor getAsyncExecutor() {
            return submitted::add;
        }

        @Override
        public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
            return (failure, method, parameters) -> {
                failures.add(failure);
                failureHandler.getObject().handleUncaughtException(failure, method, parameters);
            };
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> pgUrl() + "?currentSchema=" + SCHEMA
                + "&ApplicationName=" + SCHEMA + "&stringtype=unspecified");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", SalesOrderFinanceLinkagePostgresContractTest::pgUser);
        registry.add("spring.datasource.password", SalesOrderFinanceLinkagePostgresContractTest::pgPassword);
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
    }

    @AfterAll
    static void dropSchema() {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @BeforeAll
    static void installAsyncFailureLedger(@Autowired DataSource dataSource) throws Exception {
        var migration = new ClassPathResource("db/flyway/V20261030_05__async_task_failure_ledger.sql");
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute(migration.getContentAsString(StandardCharsets.UTF_8));
        }
    }

    private static void schemaSql(String sql) {
        try (var connection = DriverManager.getConnection(pgUrl(), pgUser(), pgPassword());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException failure) {
            throw new IllegalStateException("Unable to manage the disposable linkage test schema", failure);
        }
    }

    private static String pgUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String pgUser() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci");
    }

    private static String pgPassword() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
    }

    @MockBean WarehouseLocationCatalog locationCatalog;
    @MockBean SalesOrderSuppliedMaterialRequirementService suppliedMaterials;
    @MockBean OperationalQuoteOrderGuard quoteGuard;
    @MockBean ProductionCostConsistency productionCostConsistency;
    @MockBean ArApService arApService;
    @MockBean ProductPackagingSpecService packaging;
    @MockBean WorkflowEngineService workflowEngine;
    @MockBean FactoryDisciplinePolicy discipline;
    @MockBean PermissionService permissions;
    @MockBean ProductionPlanService planService;
    @MockBean BomExpansionService bom;
    @MockBean QualityInspectionService quality;
    @MockBean BatchConsumptionService consumption;
    @MockBean NotificationService notifications;
    @MockBean InventoryLowStockEventPublisher inventoryAlerts;
    @SpyBean ShortageAnalysisService analysis;
    @MockBean PurchaseService purchaseService;
    @MockBean DeliveryRiskCaseStore riskCases;
    @MockBean UnitContractService units;
    @SpyBean FgReservationLedgerService ledger;

    @Autowired Runtime runtime;
    @Autowired SalesService sales;
    @Autowired FactoryStocktakeService stocktakes;
    @Autowired FinishedGoodsReservationLock reservationLock;
    @Autowired ShortageCaseService shortageCases;
    @Autowired ApplicationEventPublisher events;
    @Autowired PlatformTransactionManager transactions;
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;

    private final ExecutorService workers = Executors.newFixedThreadPool(7);
    private final BlockingQueue<String> analyzedStatuses = new LinkedBlockingQueue<>();
    private final String factory = "SOLINK-" + UUID.randomUUID().toString().substring(0, 8);
    private Long userId;
    private String customerId;
    private String warehouseId;
    private String stockedProduct;
    private String missingProduct;
    private String rawMaterial;

    @BeforeEach
    void seed() {
        tx().executeWithoutResult(status -> {
            Factory f = new Factory();
            f.setId(factory);
            f.setName(factory);
            em.persist(f);
            User user = new User();
            user.setFactoryId(factory);
            user.setUsername(factory);
            user.setPasswordHash("unused-test-fixture");
            user.setRoleCode("factory_super_admin");
            em.persist(user);
            userId = user.getId();
            Customer customer = new Customer();
            customer.setId(UUID.randomUUID().toString());
            customer.setFactoryId(factory);
            customer.setCode(factory);
            customer.setCustomerCode(factory);
            customer.setName(factory);
            customer.setCreatedBy(userId);
            em.persist(customer);
            customerId = customer.getId();
            FactoryWarehouse warehouse = new FactoryWarehouse();
            warehouse.setFactoryId(factory);
            warehouse.setCode("WH-LOG");
            warehouse.setName("总仓");
            warehouse.setType(FactoryWarehouse.WarehouseType.FINISHED);
            warehouse.setIsActive(true);
            em.persist(warehouse);
            warehouseId = warehouse.getId();
            stockedProduct = product("STOCK");
            missingProduct = product("MISSING");
            RawMaterialType raw = new RawMaterialType();
            raw.setId("RAW-" + factory);
            raw.setFactoryId(factory);
            raw.setCode("UNSTOCKED");
            raw.setName("缺货原料");
            raw.setUnit("kg");
            em.persist(raw);
            rawMaterial = raw.getId();
        });
        when(discipline.cancelApprovedSalesOrderAllowed(factory)).thenReturn(true);
        when(permissions.hasPermission(any(User.class), eq(PermissionService.SALES_ORDER_CANCEL_APPROVED_PERMISSION)))
                .thenReturn(true);
        MaterialCheckResult materials = new MaterialCheckResult();
        materials.setAllSatisfied(true);
        when(bom.expandBOM(eq(factory), anyString(), any())).thenReturn(List.of());
        when(bom.checkPickableAvailability(eq(factory), any())).thenReturn(materials);
        doAnswer(call -> {
            String orderId = call.getArgument(1);
            analyzedStatuses.add(orderStatus(orderId));
            return call.callRealMethod();
        }).when(analysis).analyzeForSalesOrder(eq(factory), anyString());
    }

    @AfterEach
    void stopWorkers() throws InterruptedException {
        workers.shutdownNow();
        assertThat(workers.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        runtime.submitted.clear();
        runtime.failures.clear();
        reservationWait("writeTimeout", Duration.ofSeconds(15));
        reservationWait("backgroundTimeout", Duration.ofSeconds(120));
        // Generated DDL has a global plan-number key, while PP-AUTO's sequence starts per factory.
        jdbc.update("DELETE FROM production_plans WHERE factory_id = ?", factory);
    }

    @Test
    void delayedAutoApprovalCommitsBeforeLinkageReadsTheOrder() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.DRAFT, null, stockedProduct, missingProduct);
        CountDownLatch published = new CountDownLatch(1);
        CountDownLatch mayCommit = new CountDownLatch(1);
        AtomicInteger approvingBackend = new AtomicInteger();
        Future<?> approval = workers.submit(() -> tx().executeWithoutResult(status -> {
            assertThat(sales.confirmOrder(factory, id, userId).getStatus()).isEqualTo(SalesOrderStatus.FINANCE_APPROVED);
            em.flush();
            approvingBackend.set(backendPid());
            published.countDown();
            await(mayCommit);
        }));

        List<Future<?>> earlyWork;
        try {
            await(published);
            assertThat(orderStatus(id)).isEqualTo("DRAFT");
            earlyWork = launchPending();
            if (!earlyWork.isEmpty()) {
                // On the original listener the unlocked read has cached the old version by the time PG waits here.
                assertThat(waitForBlockedTransaction(approvingBackend.get())).isTrue();
            }
        } finally {
            mayCommit.countDown();
        }
        finish(approval);
        finish(earlyWork);
        drain();

        assertThat(orderStatus(id)).isEqualTo("FINANCE_APPROVED");
        assertThat(reservedFor(id)).isEqualByComparingTo("6");
        assertThat(batchReserved(batch)).isEqualByComparingTo("6");
        assertAutoPlan(id, true);
        assertThat(earlyWork).as("no event handler may start before the approval commits").isEmpty();
        assertThat(runtime.failures).isEmpty();
        assertThat(analyzedStatuses).containsExactly("FINANCE_APPROVED", "FINANCE_APPROVED");
    }

    @Test
    void rollbackDispatchesNeitherLinkageNorShortageWork() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct, missingProduct);
        tx().executeWithoutResult(status -> {
            approve(id);
            em.flush();
            status.setRollbackOnly();
        });
        int submitted = runtime.submitted.size();
        drain();
        assertThat(orderStatus(id)).isEqualTo("PENDING_FINANCE_REVIEW");
        assertThat(reservedFor(id)).isZero();
        assertThat(batchReserved(batch)).isZero();
        assertThat(plans(id)).isEmpty();
        assertThat(analyzedStatuses).isEmpty();
        assertThat(submitted).isZero();
        assertThat(runtime.failures).isEmpty();
    }

    @Test
    void normalAutoApprovalKeepsQuantitiesActorAndNotes() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.DRAFT, null, stockedProduct, missingProduct);
        sales.confirmOrder(factory, id, userId);
        drain();
        assertThat(runtime.failures).isEmpty();
        assertThat(reservedFor(id)).isEqualByComparingTo("6");
        assertThat(batchReserved(batch)).isEqualByComparingTo("6");
        assertAutoPlan(id, true);
        assertThat(analyzedStatuses).containsExactly("FINANCE_APPROVED", "FINANCE_APPROVED");
        assertThat(jdbc.queryForObject("SELECT analysis_status FROM sales_order_shortage_report WHERE sales_order_id = ?",
                String.class, id)).isEqualTo("COMPLETED");
    }

    @Test
    void shortageListenersReadAnOrderCreatedInTheApprovalTransaction() throws Exception {
        String id = tx().execute(status -> {
            String newOrder = order(SalesOrderStatus.DRAFT, null, missingProduct);
            sales.confirmOrder(factory, newOrder, userId);
            // Let any prematurely submitted handlers finish while the new row is still invisible.
            try {
                drain();
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
            return newOrder;
        });
        drain();
        assertThat(orderStatus(id)).isEqualTo("FINANCE_APPROVED");
        assertThat(analyzedStatuses).containsExactly("FINANCE_APPROVED", "FINANCE_APPROVED");
        assertThat(jdbc.queryForObject("SELECT analysis_status FROM sales_order_shortage_report WHERE sales_order_id = ?",
                String.class, id)).isEqualTo("COMPLETED");
        assertThat(runtime.failures).isEmpty();
    }

    @Test
    void cancellationCommitsFirstAndLinkageSkipsTheOrder() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct, missingProduct);
        approve(id);
        CountDownLatch cancelled = new CountDownLatch(1);
        CountDownLatch mayCommit = new CountDownLatch(1);
        AtomicInteger cancellingBackend = new AtomicInteger();
        Future<?> cancel = workers.submit(() -> tx().executeWithoutResult(status -> {
            cancel(id);
            em.flush();
            cancellingBackend.set(backendPid());
            cancelled.countDown();
            await(mayCommit);
        }));
        List<Future<?>> linkage;
        try {
            await(cancelled);
            linkage = launchPending();
            assertThat(waitForBlockedTransaction(cancellingBackend.get())).as("linkage must wait for the order writer").isTrue();
        } finally {
            mayCommit.countDown();
        }
        finish(cancel);
        finish(linkage);
        assertThat(runtime.failures).isEmpty();
        assertThat(orderStatus(id)).isEqualTo("CANCELLED");
        assertThat(reservedFor(id)).isZero();
        assertThat(batchReserved(batch)).isZero();
        assertThat(plans(id)).isEmpty();
    }

    @Test
    void linkageLocksFirstAndCancellationSeesItsPlan() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct, missingProduct);
        CountDownLatch beforePlanInsert = new CountDownLatch(1);
        CountDownLatch mayInsert = new CountDownLatch(1);
        AtomicInteger linkageBackend = new AtomicInteger();
        when(planService.pinNewPlanToCurrentAuthorityIfAvailable(eq(factory), any())).thenAnswer(call -> {
            linkageBackend.set(backendPid());
            beforePlanInsert.countDown();
            await(mayInsert);
            return false;
        });
        approve(id);
        List<Future<?>> linkage = launchPending();
        Future<?> cancellation;
        try {
            await(beforePlanInsert);
            cancellation = workers.submit(() -> cancel(id));
            assertThat(waitForBlockedTransaction(linkageBackend.get())).as("cancellation must wait behind linkage").isTrue();
        } finally {
            mayInsert.countDown();
        }
        finish(linkage);
        finish(cancellation);
        assertThat(runtime.failures).isEmpty();
        assertThat(orderStatus(id)).isEqualTo("CANCELLED");
        assertThat(batchReserved(batch)).isZero();
        assertThat(jdbc.queryForList("SELECT status FROM fg_reservation_ledger WHERE sales_order_id = ?",
                String.class, id)).containsExactly("RELEASED");
        Map<String, Object> plan = assertAutoPlan(id, false);
        verify(planService).cancelProductionPlan(eq(factory), eq((String) plan.get("id")), anyString(), eq(userId), eq(id));
    }

    @Test
    void twoConcurrentApprovalsCannotOverreserveTheSameBatch() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String first = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        String second = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        CountDownLatch firstRead = new CountDownLatch(1);
        CountDownLatch mayReserve = new CountDownLatch(1);
        CountDownLatch secondRead = new CountDownLatch(1);
        CountDownLatch firstCommitted = new CountDownLatch(1);
        AtomicInteger firstBackend = new AtomicInteger();
        doAnswer(call -> {
            if (first.equals(call.getArgument(1))) {
                firstBackend.set(backendPid());
                firstRead.countDown();
                await(mayReserve);
            } else {
                secondRead.countDown();
                await(firstCommitted);
            }
            return call.callRealMethod();
        }).when(ledger).reserve(eq(factory), anyString(), anyString(), any(), any());
        approve(first);
        List<Future<?>> firstHandlers = launchPending();
        List<Future<?>> secondHandlers;
        boolean waitedForBatch;
        try {
            await(firstRead);
            approve(second);
            secondHandlers = launchPending();
            waitedForBatch = waitForBlockedTransaction(firstBackend.get(), secondRead);
        } finally {
            mayReserve.countDown();
            try {
                finish(firstHandlers);
            } finally {
                firstCommitted.countDown();
            }
        }
        finish(secondHandlers);
        assertThat(orderStatus(first)).isEqualTo("FINANCE_APPROVED");
        assertThat(orderStatus(second)).isEqualTo("FINANCE_APPROVED");
        assertThat(asyncFailureCount()).isZero();
        assertThat(runtime.failures).as("neither linkage may roll back on a stale batch").isEmpty();
        assertThat(waitedForBatch).as("second linkage waits before reading the batch").isTrue();
        assertThat(reservedFor(first)).isEqualByComparingTo("6");
        // Existing partial-stock policy plans the difference and only reserves fully satisfied lines.
        assertThat(reservedFor(second)).isZero();
        assertThat(batchReserved(batch)).isEqualByComparingTo("6");
        assertThat(plans(first)).isEmpty();
        assertThat(plans(second)).singleElement().satisfies(plan ->
                assertThat((BigDecimal) plan.get("planned_quantity")).isEqualByComparingTo("2"));
    }

    @Test
    void threeOrdersWithOppositeProductOrderShareTwoBatchesWithoutDeadlock() throws Exception {
        String left = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String right = batch(InventoryOwnership.COMPANY_OWNED, "10", missingProduct);
        String first = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct, missingProduct);
        String second = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, missingProduct, stockedProduct);
        String third = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct, missingProduct);
        CountDownLatch firstRead = new CountDownLatch(1);
        CountDownLatch mayReserve = new CountDownLatch(1);
        CountDownLatch competingRead = new CountDownLatch(1);
        CountDownLatch firstCommitted = new CountDownLatch(1);
        AtomicInteger backend = new AtomicInteger();
        doAnswer(call -> {
            if (first.equals(call.getArgument(1))) {
                if (backend.compareAndSet(0, backendPid())) {
                    firstRead.countDown();
                    await(mayReserve);
                }
            } else {
                competingRead.countDown();
                await(firstCommitted);
            }
            return call.callRealMethod();
        }).when(ledger).reserve(eq(factory), anyString(), anyString(), any(), any());
        approve(first);
        List<Future<?>> firstHandlers = launchPending();
        List<Future<?>> competitors;
        boolean waited;
        try {
            await(firstRead);
            approve(second);
            approve(third);
            competitors = launchPending();
            waited = waitForBlockedTransaction(backend.get(), competingRead);
        } finally {
            mayReserve.countDown();
            try {
                finish(firstHandlers);
            } finally {
                firstCommitted.countDown();
            }
        }
        finish(competitors);
        assertThat(runtime.failures).isEmpty();
        assertThat(asyncFailureCount()).isZero();
        assertThat(waited).isTrue();
        assertThat(batchReserved(left)).isEqualByComparingTo("6");
        assertThat(batchReserved(right)).isEqualByComparingTo("6");
        assertThat(reservedFor(first)).isEqualByComparingTo("12");
        assertThat(plans(first)).isEmpty();
        for (String id : List.of(second, third)) {
            assertThat(orderStatus(id)).isEqualTo("FINANCE_APPROVED");
            assertThat(reservedFor(id)).isZero();
            assertThat(plans(id)).hasSize(2).allSatisfy(plan ->
                    assertThat((BigDecimal) plan.get("planned_quantity")).isEqualByComparingTo("2"));
        }
    }

    @Test
    void linkageLocksTheLowerBatchIdBeforeWaitingOnTheHigherIdAcrossProducts() throws Exception {
        String high = batch(InventoryOwnership.COMPANY_OWNED, "10", stockedProduct, "z-" + factory);
        String low = batch(InventoryOwnership.COMPANY_OWNED, "10", missingProduct, "a-" + factory);
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct, missingProduct);
        CountDownLatch highLocked = new CountDownLatch(1);
        CountDownLatch releaseHigh = new CountDownLatch(1);
        AtomicInteger blocker = new AtomicInteger();
        Future<?> held = workers.submit(() -> tx().executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT id FROM finished_goods_batches WHERE id = ? FOR UPDATE", String.class, high);
            holdTransaction(blocker, highLocked, releaseHigh);
        }));
        List<Future<?>> advancing;
        try {
            await(highLocked);
            approve(id);
            advancing = launchPending();
            assertThat(waitForBlockedTransaction(blocker.get(), new CountDownLatch(1))).isTrue();
            assertThatThrownBy(() -> tx().executeWithoutResult(status -> jdbc.queryForObject(
                    "SELECT id FROM finished_goods_batches WHERE id = ? FOR UPDATE NOWAIT", String.class, low)))
                    .isInstanceOfSatisfying(org.springframework.dao.DataAccessException.class, failure ->
                            assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                                    pgFailure -> assertThat(pgFailure.getSQLState()).isEqualTo("55P03")));
        } finally {
            releaseHigh.countDown();
            finish(held);
        }
        finish(advancing);
        assertThat(runtime.failures).isEmpty();
        assertThat(batchReserved(low)).isEqualByComparingTo("6");
        assertThat(batchReserved(high)).isEqualByComparingTo("6");
    }

    @Test
    void groupReservationWaitsForAnotherFactoryButSingleFactoryDoesNot() throws Exception {
        var groupReservationLock = new FinishedGoodsReservationLock(jdbc);
        ReflectionTestUtils.setField(groupReservationLock, "crossFactoryEnabled", true);
        CountDownLatch anotherFactoryLocked = new CountDownLatch(1);
        CountDownLatch releaseOtherFactory = new CountDownLatch(1);
        AtomicInteger writer = new AtomicInteger();
        Future<?> held = workers.submit(() -> tx().executeWithoutResult(status -> {
            reservationLock.beforeMultiBatchWrite("OTHER-" + factory);
            holdTransaction(writer, anotherFactoryLocked, releaseOtherFactory);
        }));

        Future<?> group;
        try {
            await(anotherFactoryLocked);
            finish(workers.submit(() -> tx().executeWithoutResult(status ->
                    reservationLock.beforeReservation(factory))));
            group = workers.submit(() -> tx().executeWithoutResult(status ->
                    groupReservationLock.beforeReservation(factory)));
            assertThat(waitForBlockedTransaction(writer.get(), new CountDownLatch(1),
                    " AND wait_event = 'advisory'")).isTrue();
        } finally {
            releaseOtherFactory.countDown();
            finish(held);
        }
        finish(group);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shipmentAndLinkageSerializeOnTheSameBatch(boolean linkageFirst) throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        String shipment = shipment(batch, "4");
        contendWithLinkage(id, linkageFirst, () -> sales.shipDelivery(factory, shipment, userId));
        assertThat(jdbc.queryForObject("SELECT status FROM sales_delivery_records WHERE id = ?", String.class, shipment))
                .isEqualTo("SHIPPED");
        assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("4");
        assertThat(reservedFor(id)).isEqualByComparingTo("6");
        assertThat(batchReserved(batch)).isEqualByComparingTo("6");
        assertThat(plans(id)).isEmpty();
        assertThat(analysis.analyzeForSalesOrder(factory, id).isFullySatisfied()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stocktakeAndLinkageSerializeOnTheSameBatch(boolean linkageFirst) throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        String count = stocktake(batch, linkageFirst ? "8" : "5");
        contendWithLinkage(id, linkageFirst, () -> stocktakes.apply(count, factory, userId));
        assertThat(jdbc.queryForObject("SELECT status FROM factory_stocktakes WHERE id = ?", String.class, count))
                .isEqualTo("APPLIED");
        assertThat(batchQuantity(batch, "produced_quantity")).isEqualByComparingTo(linkageFirst ? "8" : "5");
        assertThat(batchReserved(batch)).isEqualByComparingTo(linkageFirst ? "6" : "0");
        if (linkageFirst) {
            assertThat(plans(id)).isEmpty();
        } else {
            assertThat(plans(id)).singleElement().satisfies(plan ->
                    assertThat((BigDecimal) plan.get("planned_quantity")).isEqualByComparingTo("1"));
        }
    }

    private void contendWithLinkage(String orderId, boolean linkageFirst, Runnable writeStock) throws Exception {
        CountDownLatch firstReady = new CountDownLatch(1);
        CountDownLatch firstMayCommit = new CountDownLatch(1);
        CountDownLatch contenderRead = new CountDownLatch(1);
        CountDownLatch firstCommitted = new CountDownLatch(1);
        AtomicInteger backend = new AtomicInteger();
        doAnswer(call -> {
            if (linkageFirst) {
                holdTransaction(backend, firstReady, firstMayCommit);
            } else {
                contenderRead.countDown();
                await(firstCommitted);
            }
            return call.callRealMethod();
        }).when(ledger).reserve(eq(factory), eq(orderId), anyString(), any(), any());
        approve(orderId);
        List<Future<?>> first = linkageFirst ? launchPending() : List.of(workers.submit(() ->
                tx().executeWithoutResult(status -> {
                    writeStock.run();
                    em.flush();
                    holdTransaction(backend, firstReady, firstMayCommit);
                })));
        List<Future<?>> contender;
        boolean waited;
        try {
            await(firstReady);
            contender = linkageFirst ? List.of(workers.submit(() -> {
                try {
                    writeStock.run();
                } finally {
                    contenderRead.countDown();
                }
            })) : launchPending();
            // Which lock makes the contender wait is not the contract; the outcome below is.
            waited = waitForBlockedTransaction(backend.get(), contenderRead, "");
        } finally {
            firstMayCommit.countDown();
            try {
                finish(first);
            } finally {
                firstCommitted.countDown();
            }
        }
        finish(contender);
        assertThat(runtime.failures).isEmpty();
        assertThat(asyncFailureCount()).isZero();
        assertThat(waited).as("contender must wait on the first inventory writer").isTrue();
    }

    @Test
    void shipmentOfTwoBatchesInReverseIdOrderDoesNotDeadlockWithLinkage() throws Exception {
        String low = batch(InventoryOwnership.COMPANY_OWNED, "10", stockedProduct, "a-" + factory);
        String high = batch(InventoryOwnership.COMPANY_OWNED, "10", stockedProduct, "z-" + factory);
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        String shipment = shipment(null, "2", high, low);
        // The allocation query has no ORDER BY; without this index the planner cannot hand rows back in batch order.
        jdbc.execute("DROP INDEX IF EXISTS idx_sdiba_batch");
        assertThat(jdbc.queryForList("SELECT a.finished_goods_batch_id FROM sales_delivery_item_batch_allocations a "
                + "WHERE a.factory_id = ? AND a.delivery_item_id = (SELECT i.id::text FROM sales_delivery_items i "
                + "WHERE i.delivery_record_id = ?)", String.class, factory, shipment))
                .as("fixture: the shipment must visit the high batch first").containsExactly(high, low);

        crossLockOrderWithLinkage(id, low, () -> sales.shipDelivery(factory, shipment, userId));

        assertThat(jdbc.queryForObject("SELECT status FROM sales_delivery_records WHERE id = ?", String.class, shipment))
                .isEqualTo("SHIPPED");
        assertThat(batchQuantity(low, "shipped_quantity")).isEqualByComparingTo("2");
        assertThat(batchQuantity(high, "shipped_quantity")).isEqualByComparingTo("2");
        assertThat(reservedFor(id)).isEqualByComparingTo("6");
        assertThat(batchReserved(low).add(batchReserved(high))).isEqualByComparingTo("6");
        assertThat(plans(id)).isEmpty();
    }

    @Test
    void stocktakeOfTwoBatchesInReverseIdOrderDoesNotDeadlockWithLinkage() throws Exception {
        String low = batch(InventoryOwnership.COMPANY_OWNED, "10", stockedProduct, "a-" + factory);
        String high = batch(InventoryOwnership.COMPANY_OWNED, "10", stockedProduct, "z-" + factory);
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        String count = stocktakeOf("8", high, low);

        crossLockOrderWithLinkage(id, low, () -> stocktakes.apply(count, factory, userId));

        assertThat(jdbc.queryForObject("SELECT status FROM factory_stocktakes WHERE id = ?", String.class, count))
                .isEqualTo("APPLIED");
        assertThat(batchQuantity(low, "produced_quantity")).isEqualByComparingTo("8");
        assertThat(batchQuantity(high, "produced_quantity")).isEqualByComparingTo("8");
        assertThat(reservedFor(id)).isEqualByComparingTo("6");
        assertThat(batchReserved(low).add(batchReserved(high))).isEqualByComparingTo("6");
        assertThat(plans(id)).isEmpty();
    }

    /**
     * Linkage locks low then high. A third transaction holds low, so linkage queues on it first; then the
     * writer, which visits high before low, runs until it blocks. Without the admission lock the writer
     * already owns high and queues behind linkage on low: releasing the third transaction closes the cycle.
     */
    private void crossLockOrderWithLinkage(String orderId, String lowBatch, Runnable writeStock) throws Exception {
        CountDownLatch lowHeld = new CountDownLatch(1);
        CountDownLatch releaseLow = new CountDownLatch(1);
        AtomicInteger holder = new AtomicInteger();
        AtomicInteger writer = new AtomicInteger();
        Future<?> held = workers.submit(() -> tx().executeWithoutResult(status -> {
            jdbc.queryForObject("SELECT id FROM finished_goods_batches WHERE id = ? FOR UPDATE", String.class, lowBatch);
            holdTransaction(holder, lowHeld, releaseLow);
        }));
        List<Future<?>> linkage;
        Future<?> write;
        try {
            await(lowHeld);
            approve(orderId);
            linkage = launchPending();
            assertThat(waitForBlockedTransaction(holder.get())).as("linkage queues on the low batch first").isTrue();
            write = workers.submit(() -> tx().executeWithoutResult(status -> {
                writer.set(backendPid());
                writeStock.run();
            }));
            assertThat(waitUntilBlocked(writer)).as("the stock writer has run as far as it can").isTrue();
        } finally {
            releaseLow.countDown();
            finish(held);
        }
        finish(linkage);
        finish(write);
        assertThat(runtime.failures).isEmpty();
        assertThat(asyncFailureCount()).isZero();
    }

    @Test
    void materialRefreshReleasesEachOrderBeforeLockingTheNext() throws Exception {
        List<String> ids = openCasesInRefreshOrder();
        List<Boolean> freeWhileSecondIsAnalyzed = new ArrayList<>();
        doAnswer(call -> {
            if (ids.get(1).equals(call.getArgument(1))) {
                freeWhileSecondIsAnalyzed.add(orderRowIsFree(ids.get(0)));
                freeWhileSecondIsAnalyzed.add(orderRowIsFree(ids.get(1)));
            }
            return call.callRealMethod();
        }).when(analysis).analyzeForSalesOrder(eq(factory), anyString());

        var result = shortageCases.refreshForMaterial(factory, rawMaterial, "MATERIAL_RECEIVED");

        assertThat(result.refreshed()).isEqualTo(2);
        assertThat(result.failedOrderIds()).isEmpty();
        // The second entry proves the probe can see a held row lock.
        assertThat(freeWhileSecondIsAnalyzed).containsExactly(true, false);
    }

    @Test
    void oneFailedOrderIsReportedAndDoesNotStopOrUndoTheOthers() throws Exception {
        List<String> ids = openCasesInRefreshOrder();
        materialShortageForStockedProduct(new BigDecimal("2"));
        doAnswer(call -> {
            if (ids.get(0).equals(call.getArgument(1))) {
                throw new IllegalStateException("fixture: first order cannot be analyzed");
            }
            return call.callRealMethod();
        }).when(analysis).analyzeForSalesOrder(eq(factory), anyString());

        var result = shortageCases.refreshForMaterial(factory, rawMaterial, "MATERIAL_RECEIVED");

        assertThat(result.refreshed()).isEqualTo(1);
        assertThat(result.failedOrderIds()).containsExactly(ids.get(0));
        assertThat(lastRefreshReason(ids.get(0))).isEqualTo("BEFORE");
        assertThat(lastRefreshReason(ids.get(1))).isEqualTo("MATERIAL_RECEIVED");
    }

    private List<String> openCasesInRefreshOrder() {
        materialShortageForStockedProduct();
        List<String> ids = List.of(order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct),
                order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct)).stream().sorted().toList();
        ids.forEach(id -> assertThat(shortageCases.refreshForSalesOrder(factory, id, "BEFORE")).isPresent());
        return ids;
    }

    private String lastRefreshReason(String orderId) {
        return jdbc.queryForObject("SELECT last_refresh_reason FROM shortage_cases WHERE factory_id = ? AND source_id = ?",
                String.class, factory, orderId);
    }

    /** Probes from another connection. */
    private boolean orderRowIsFree(String orderId) throws Exception {
        return workers.submit(() -> {
            try {
                tx().executeWithoutResult(status -> jdbc.queryForObject(
                        "SELECT id FROM sales_orders WHERE id = ? FOR UPDATE NOWAIT", String.class, orderId));
                return true;
            } catch (org.springframework.dao.DataAccessException failure) {
                assertThat(failure.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                        pgFailure -> assertThat(pgFailure.getSQLState()).isEqualTo("55P03"));
                return false;
            }
        }).get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    @Test
    void shipmentThatCannotGetTheInventoryLockFailsReadablyAndWritesNothing() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String shipment = shipment(batch, "4");
        reservationWait("writeTimeout", Duration.ofMillis(300));

        whileHolding(() -> reservationLock.beforeMultiBatchWrite(factory), () -> {
            assertThatThrownBy(() -> sales.shipDelivery(factory, shipment, userId)).satisfies(this::isBusyConflict);
            // A caller that swallows the conflict still cannot commit what it wrote before it.
            assertThatThrownBy(() -> tx().executeWithoutResult(status -> {
                jdbc.update("UPDATE factories SET name = 'partial' WHERE id = ?", factory);
                assertThatThrownBy(() -> sales.shipDelivery(factory, shipment, userId)).satisfies(this::isBusyConflict);
            })).isInstanceOf(UnexpectedRollbackException.class);
            assertThat(jdbc.queryForObject("SELECT name FROM factories WHERE id = ?", String.class, factory))
                    .isEqualTo(factory);
            assertThat(jdbc.queryForObject("SELECT status FROM sales_delivery_records WHERE id = ?",
                    String.class, shipment)).isEqualTo("DRAFT");
            assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("0");
            return null;
        });

        sales.shipDelivery(factory, shipment, userId);
        assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("4");
    }

    private void isBusyConflict(Throwable failure) {
        assertThat(failure).isInstanceOfSatisfying(BusinessException.class, conflict -> {
            assertThat(conflict.getCode()).isEqualTo(409);
            assertThat(conflict.getErrorCode()).isEqualTo(FinishedGoodsReservationLock.CODE_BUSY);
            assertThat(conflict.getMessage()).contains("本厂正在处理其他库存操作，请稍后再试");
            assertThat(conflict.getActionHint()).isNotBlank();
        });
    }

    @ParameterizedTest
    @CsvSource({"0", "7s"})
    void admissionPutsTheCallersLockTimeoutBack(String before) {
        List<java.util.function.Consumer<String>> admissions = List.of(reservationLock::beforeReservation,
                reservationLock::beforeMultiBatchWrite, reservationLock::beforeBackgroundMultiBatchWrite);
        for (var admission : admissions) {
            tx().executeWithoutResult(status -> {
                jdbc.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, before);
                admission.accept(factory);
                assertThat(jdbc.queryForObject("SHOW lock_timeout", String.class)).isEqualTo(before);
            });
        }
    }

    @Test
    void linkageThatCannotGetTheInventoryLockIsRecordedOnceAndWritesNothing() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct, missingProduct);
        reservationWait("backgroundTimeout", Duration.ofMillis(300));

        whileHolding(() -> reservationLock.beforeMultiBatchWrite(factory), () -> {
            approve(id);
            finish(launchPending());
            return null;
        });

        assertThat(asyncFailureCount()).isEqualTo(1);
        assertThat(failedMethods()).singleElement().asString().contains("SupplyChainOrchestrator.onSalesOrderFinanceApproved");
        assertThat(orderStatus(id)).isEqualTo("FINANCE_APPROVED");
        assertThat(reservedFor(id)).isZero();
        assertThat(batchReserved(batch)).isZero();
        assertThat(plans(id)).isEmpty();
    }

    @Test
    void cancellationWhoseReleaseCannotGetTheInventoryLockIsRecorded() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(id, batch, "6");
        reservationWait("backgroundTimeout", Duration.ofMillis(300));

        whileHolding(() -> reservationLock.beforeMultiBatchWrite(factory), () -> {
            // The cancellation itself has committed before the release is attempted.
            assertThat(catchThrowable(() -> sales.cancelOrder(factory, id, "测试取消", userId)))
                    .satisfiesAnyOf(none -> assertThat(none).isNull(),
                            afterCommit -> assertThat(afterCommit).isInstanceOf(UnexpectedRollbackException.class));
            return null;
        });

        assertThat(orderStatus(id)).isEqualTo("CANCELLED");
        assertThat(batchReserved(batch)).isEqualByComparingTo("6");
        assertThat(failedMethods()).singleElement().asString().contains("SalesOrderReservationReleaseListener.onSalesOrderCancelled");
    }

    @Test
    void purchaseSuggestionThatCannotGetTheInventoryLockIsRecordedAndKeepsThePlan() throws Exception {
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        materialShortageForStockedProduct();
        reservationWait("backgroundTimeout", Duration.ofMillis(300));

        whileHolding(() -> reservationLock.beforeReservation(factory), () -> {
            approve(id);
            finish(launchPending());
            return null;
        });

        assertAutoPlan(id, false);
        assertThat(purchaseSuggestions()).isEmpty();
        assertThat(failedMethods()).singleElement().asString().contains("SupplyChainOrchestrator.generateSuggestionsAfterCommit");
    }

    @Test
    void shipmentCompletingAnOrderFailsReadablyWhenItsReservationCannotBeReleased() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "20");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(id, batch, "6");
        String shipment = shipment(id, "6", batch);
        doThrow(new IllegalStateException("fixture: release failed")).when(ledger).releaseAllForOrder(factory, id);

        assertThatThrownBy(() -> sales.shipDelivery(factory, shipment, userId))
                .isInstanceOfSatisfying(BusinessException.class, conflict -> {
                    assertThat(conflict.getCode()).isEqualTo(409);
                    assertThat(conflict.getMessage()).contains("本次发货没有生效");
                    assertThat(conflict.getErrorCode()).isEqualTo("RESERVATION_RELEASE_FAILED");
                });
        assertThat(jdbc.queryForObject("SELECT status FROM sales_delivery_records WHERE id = ?", String.class, shipment))
                .isEqualTo("DRAFT");
        assertThat(orderStatus(id)).isEqualTo("FINANCE_APPROVED");
        assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("0");
        assertThat(batchReserved(batch)).isEqualByComparingTo("6");

        doCallRealMethod().when(ledger).releaseAllForOrder(factory, id);
        sales.shipDelivery(factory, shipment, userId);
        assertThat(orderStatus(id)).isEqualTo("COMPLETED");
        assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("6");
        assertThat(batchReserved(batch)).isZero();
    }

    private void whileHolding(Runnable lock, java.util.concurrent.Callable<?> work) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger holder = new AtomicInteger();
        Future<?> held = workers.submit(() -> tx().executeWithoutResult(status -> {
            lock.run();
            holdTransaction(holder, locked, release);
        }));
        try {
            await(locked);
            work.call();
        } finally {
            release.countDown();
            finish(held);
        }
    }

    private void reservationWait(String field, Duration wait) {
        ReflectionTestUtils.setField(reservationLock, field, wait);
    }

    private List<String> failedMethods() {
        return jdbc.queryForList("SELECT method_signature FROM async_task_failures WHERE factory_id = ?",
                String.class, factory);
    }

    private void holdTransaction(AtomicInteger pid, CountDownLatch ready, CountDownLatch release) {
        pid.set(backendPid());
        ready.countDown();
        await(release);
    }

    @Test
    void shortageAfterReservationDoesNotReportFullyReservedStockAsMissing() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "6");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        materialShortageForStockedProduct();
        approve(id);
        drain();

        assertThat(batchReserved(batch)).isEqualByComparingTo("6");
        var report = analysis.analyzeForSalesOrder(factory, id);
        assertThat(report.isFullySatisfied()).isTrue();
        assertThat(report.getFinishedGoodsLineItems()).singleElement().satisfies(line -> {
            assertThat(line.getAvailableQuantity()).isEqualByComparingTo("6");
            assertThat(line.getShortfallQuantity()).isZero();
        });
        assertThat(shortageCases.refreshForSalesOrder(factory, id, "TEST_REFRESH")).isEmpty();
        assertThat(caseCount(id)).isZero();
        assertThat(jdbc.queryForObject("SELECT reserved_qty FROM sales_order_items WHERE sales_order_id = ?",
                BigDecimal.class, id)).isEqualByComparingTo("6");
        assertThat(runtime.failures).isEmpty();
    }

    @Test
    void shortageCountsOnlyThisOrderReservationAndUsesTheRealRemainder() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "5");
        String own = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String other = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(own, batch, "2");
        reserveFixture(other, batch, "3");
        materialShortageForStockedProduct();

        var report = analysis.analyzeForSalesOrder(factory, own);
        assertThat(report.getFinishedGoodsLineItems()).singleElement().satisfies(line -> {
            assertThat(line.getAvailableQuantity()).isEqualByComparingTo("2");
            assertThat(line.getShortfallQuantity()).isEqualByComparingTo("4");
        });
        assertThat(shortageCases.refreshForSalesOrder(factory, own, "TEST_REFRESH")).isPresent();
        assertThat(caseCount(own)).isEqualTo(1);
    }

    @Test
    void shortageDoesNotReuseFreeStockAcrossRepeatedProductLines() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "8");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct, stockedProduct);
        tx().executeWithoutResult(status -> {
            FinishedGoodsBatch stock = em.find(FinishedGoodsBatch.class, batch);
            em.find(SalesOrder.class, id).getItems().forEach(line ->
                    ledger.reserve(factory, id, line.getId().toString(), stock, new BigDecimal("2")));
        });
        var report = analysis.analyzeForSalesOrder(factory, id);
        assertThat(report.getFinishedGoodsLineItems()).extracting(line -> line.getShortfallQuantity().intValueExact())
                .containsExactlyInAnyOrder(0, 4);
        assertThat(report.isFullySatisfied()).isFalse();
    }

    @Test
    void shortageConvertsTheReservedBatchPackagingAndCapsItAtCountedStock() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "1");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        tx().executeWithoutResult(status -> {
            FinishedGoodsBatch stock = em.find(FinishedGoodsBatch.class, batch);
            stock.setUnit("箱");
            stock.setPackagingUnit("箱");
            stock.setPackagingBaseUnit("kg");
            stock.setPackagingFactor(new BigDecimal("6"));
        });
        reserveFixture(id, batch, "1");
        assertThat(analysis.analyzeForSalesOrder(factory, id).isFullySatisfied()).isTrue();

        // Historical recounts may have left more reserved than the physical stock.
        tx().executeWithoutResult(status ->
                em.find(FinishedGoodsBatch.class, batch).setProducedQuantity(new BigDecimal("0.5")));
        assertThat(analysis.analyzeForSalesOrder(factory, id).getFinishedGoodsLineItems())
                .singleElement().satisfies(line -> {
                    assertThat(line.getAvailableQuantity()).isEqualByComparingTo("3");
                    assertThat(line.getShortfallQuantity()).isEqualByComparingTo("3");
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shortageDoesNotCreditExpiredOrRecalledReservedStock(boolean recalled) {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "6");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(id, batch, "6");
        tx().executeWithoutResult(status -> {
            FinishedGoodsBatch stock = em.find(FinishedGoodsBatch.class, batch);
            stock.setStatus(FinishedGoodsBatch.Status.DEPLETED);
            if (recalled) {
                FinishedGoodsRecallFixture.linkFrozenStock(em, factory, batch);
            } else {
                stock.setExpireDate(LocalDate.now().minusDays(2));
            }
        });
        assertThat(analysis.analyzeForSalesOrder(factory, id).getFinishedGoodsLineItems())
                .singleElement().satisfies(line -> assertThat(line.getShortfallQuantity()).isEqualByComparingTo("6"));
    }

    @Test
    void lateRefreshDoesNotOpenACaseForACancelledOrder() {
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        materialShortageForStockedProduct();
        cancel(id);
        assertThat(shortageCases.refreshForSalesOrder(factory, id, "LATE_EVENT")).isEmpty();
        assertThat(caseCount(id)).isZero();
    }

    @ParameterizedTest
    @EnumSource(value = SalesOrderStatus.class, names = {"COMPLETED", "SHORT_CLOSED", "FINANCE_REJECTED"})
    void otherTerminalOrdersDoNotOpenNewCases(SalesOrderStatus terminal) {
        String id = order(terminal, null, stockedProduct);
        materialShortageForStockedProduct();
        assertThat(shortageCases.refreshForSalesOrder(factory, id, "LATE_EVENT")).isEmpty();
        assertThat(caseCount(id)).isZero();
    }

    @Test
    void cancellationClosesAnExistingShortageCaseAndLateRefreshDoesNotReopenIt() {
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        materialShortageForStockedProduct();
        assertThat(shortageCases.refreshForSalesOrder(factory, id, "BEFORE_CANCEL")).isPresent();
        cancel(id);

        assertThat(shortageCases.refreshForSalesOrder(factory, id, "LATE_EVENT")).isEmpty();
        assertThat(jdbc.queryForList("SELECT stage FROM shortage_cases WHERE factory_id = ? AND source_id = ?",
                String.class, factory, id)).containsExactly("CANCELLED");
    }

    @Test
    void mismatchedEventFactoryDoesNotReserveOrCreatePlans() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct, missingProduct);
        tx().executeWithoutResult(status -> {
            Factory other = new Factory();
            other.setId("OTHER-" + factory);
            other.setName(other.getId());
            em.persist(other);
            events.publishEvent(new SalesOrderFinanceApprovedEvent(this, other.getId(), id, userId));
        });
        drain();
        assertThat(reservedFor(id)).isZero();
        assertThat(batchReserved(batch)).isZero();
        assertThat(plans(id)).isEmpty();
        assertThat(runtime.failures).isEmpty();
    }

    @Test
    void purchaseSuggestionIsWrittenForACommittedPlan() throws Exception {
        String order = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        materialShortageForStockedProduct();
        approve(order);
        drain();

        var plan = assertAutoPlan(order, false);
        assertThat(purchaseSuggestions()).singleElement().asString().contains("[" + plan.get("id") + "]");
        assertThat(runtime.failures).isEmpty();
    }

    @Test
    void rollingBackTheLinkageDoesNotLeaveAnOrphanPurchaseSuggestion() throws Exception {
        String order = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct, missingProduct);
        materialShortageForStockedProduct();
        when(planService.pinNewPlanToCurrentAuthorityIfAvailable(eq(factory), any())).thenAnswer(call -> {
            com.cretas.aims.entity.ProductionPlan plan = call.getArgument(1);
            if (missingProduct.equals(plan.getProductTypeId())) {
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            }
            return false;
        });
        approve(order);
        drain();

        assertThat(plans(order)).isEmpty();
        assertThat(purchaseSuggestions()).isEmpty();
    }

    @Test
    void orderDrivenCustomerSupplyDoesNotReserveOrPlan() throws Exception {
        String companyBatch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String customerBatch = batch(InventoryOwnership.CUSTOMER_OWNED, "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, CustomerStockFulfillmentMode.ORDER_DRIVEN,
                stockedProduct, missingProduct);
        approve(id);
        drain();
        assertThat(runtime.failures).isEmpty();
        assertThat(orderStatus(id)).isEqualTo("FINANCE_APPROVED");
        assertThat(reservedFor(id)).isZero();
        assertThat(batchReserved(companyBatch)).isZero();
        assertThat(batchReserved(customerBatch)).isZero();
        assertThat(plans(id)).isEmpty();
        assertThat(analyzedStatuses).isEmpty();
    }

    @Test
    void prestockedCustomerSupplyOnlyReservesCustomerStock() throws Exception {
        String companyBatch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String customerBatch = batch(InventoryOwnership.CUSTOMER_OWNED, "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, CustomerStockFulfillmentMode.PRESTOCKED,
                stockedProduct, missingProduct);
        approve(id);
        drain();
        assertThat(runtime.failures).isEmpty();
        assertThat(orderStatus(id)).isEqualTo("FINANCE_APPROVED");
        assertThat(reservedFor(id)).isEqualByComparingTo("6");
        assertThat(batchReserved(customerBatch)).isEqualByComparingTo("6");
        assertThat(batchReserved(companyBatch)).isZero();
        assertThat(plans(id)).isEmpty();
        assertThat(analyzedStatuses).isEmpty();
    }

    private String product(String code) {
        ProductType product = new ProductType();
        product.setFactoryId(factory);
        product.setCode(code);
        product.setName(PRODUCT_NAME);
        product.setUnit("kg");
        product.setIsActive(true);
        product.setCreatedBy(userId);
        em.persist(product);
        return product.getId();
    }

    private String order(SalesOrderStatus state, CustomerStockFulfillmentMode customerMode, String... products) {
        return tx().execute(transaction -> {
            SalesOrder order = new SalesOrder();
            order.setId(UUID.randomUUID().toString());
            order.setFactoryId(factory);
            order.setOrderNumber("SO-" + order.getId());
            order.setCustomerId(customerId);
            order.setOrderDate(LocalDate.now());
            order.setStatus(state);
            order.setCreatedBy(userId);
            order.setTotalAmount(new BigDecimal("60"));
            order.setProcessingMode(customerMode == null ? SalesProcessingMode.STANDARD_SALE : SalesProcessingMode.TOLL_PROCESSING);
            order.setMaterialSupplyMode(customerMode == null ? MaterialSupplyMode.FACTORY_SUPPLIED : MaterialSupplyMode.CUSTOMER_SUPPLIED);
            order.setCustomerStockFulfillmentMode(customerMode == null ? CustomerStockFulfillmentMode.ORDER_DRIVEN : customerMode);
            em.persist(order);
            for (String product : products) {
                SalesOrderItem item = new SalesOrderItem();
                item.setSalesOrderId(order.getId());
                item.setProductTypeId(product);
                item.setProductName(PRODUCT_NAME);
                item.setUnit("kg");
                item.setQuantity(new BigDecimal("6"));
                item.setUnitPrice(BigDecimal.TEN);
                item.setProcessingMode(order.getProcessingMode());
                item.setMaterialSupplyMode(order.getMaterialSupplyMode());
                em.persist(item);
            }
            return order.getId();
        });
    }

    private String batch(InventoryOwnership ownership, String quantity) {
        return batch(ownership, quantity, stockedProduct);
    }

    private String batch(InventoryOwnership ownership, String quantity, String productId) {
        return batch(ownership, quantity, productId, null);
    }

    private String batch(InventoryOwnership ownership, String quantity, String productId, String id) {
        return tx().execute(transaction -> {
            FinishedGoodsBatch batch = new FinishedGoodsBatch();
            batch.setId(id);
            batch.setFactoryId(factory);
            batch.setBatchNumber("FG-" + UUID.randomUUID());
            batch.setProductTypeId(productId);
            batch.setProducedQuantity(new BigDecimal(quantity));
            batch.setUnit("kg");
            batch.setWarehouseId(warehouseId);
            batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
            batch.setProductionDate(LocalDate.now());
            batch.setOwnership(ownership);
            if (ownership == InventoryOwnership.CUSTOMER_OWNED) {
                batch.setOwnerCustomerId(customerId);
            }
            em.persist(batch);
            return batch.getId();
        });
    }

    private String shipment(String batchId, String quantity) {
        return shipment(null, quantity, batchId);
    }

    /** Allocations are stored in the given batch order. */
    private String shipment(String salesOrderId, String quantityEach, String... batchIds) {
        BigDecimal each = new BigDecimal(quantityEach);
        return tx().execute(status -> {
            SalesDeliveryRecord record = new SalesDeliveryRecord();
            record.setFactoryId(factory);
            record.setDeliveryNumber("SHIP-" + factory);
            record.setSalesOrderId(salesOrderId);
            record.setCustomerId(customerId);
            record.setShippedBy(userId);
            record.setDeliveryDate(LocalDate.now());
            record.setDeliveryMethod("SELF_PICKUP");
            em.persist(record);
            SalesDeliveryItem item = new SalesDeliveryItem();
            item.setDeliveryRecordId(record.getId());
            item.setProductTypeId(stockedProduct);
            item.setProductName(PRODUCT_NAME);
            item.setDeliveredQuantity(each.multiply(BigDecimal.valueOf(batchIds.length)));
            item.setUnit("kg");
            item.setUnitPrice(BigDecimal.TEN);
            em.persist(item);
            for (String batchId : batchIds) {
                var allocation = new SalesDeliveryItemBatchAllocation();
                allocation.setFactoryId(factory);
                allocation.setDeliveryItemId(item.getId().toString());
                allocation.setFinishedGoodsBatchId(batchId);
                allocation.setBatchNumber(em.find(FinishedGoodsBatch.class, batchId).getBatchNumber());
                allocation.setAllocatedQty(each);
                allocation.setUnit("kg");
                em.persist(allocation);
                em.flush();
            }
            return record.getId();
        });
    }

    private String stocktake(String batchId, String actualQuantity) {
        return stocktakeOf(actualQuantity, batchId);
    }

    /** Lines are stored in the given batch order. */
    private String stocktakeOf(String actualEach, String... batchIds) {
        return tx().execute(status -> {
            FactoryStocktake stocktake = new FactoryStocktake();
            stocktake.setFactoryId(factory);
            stocktake.setWarehouseId(warehouseId);
            stocktake.setStocktakeNo("ST-" + factory);
            stocktake.setPeriodMonth("2026-11");
            stocktake.setInventoryScope(FactoryStocktake.InventoryScope.FINISHED_GOODS);
            stocktake.setStatus(FactoryStocktake.Status.APPROVED);
            stocktake.setInitiatedBy(userId);
            stocktake.setInitiatedAt(LocalDateTime.now());
            List<FactoryStocktakeItem> items = new ArrayList<>();
            for (String batchId : batchIds) {
                FactoryStocktakeItem item = new FactoryStocktakeItem();
                item.setStocktake(stocktake);
                item.setFinishedGoodsBatchId(batchId);
                item.setProductTypeId(stockedProduct);
                item.setQuantityUnit("kg");
                item.setSystemQty(BigDecimal.TEN);
                item.setActualQty(new BigDecimal(actualEach));
                items.add(item);
            }
            stocktake.setItems(items);
            em.persist(stocktake);
            return stocktake.getId();
        });
    }

    private void approve(String id) {
        assertThat(sales.financeApproveOrder(factory, id, "财审", userId).getStatus())
                .isEqualTo(SalesOrderStatus.FINANCE_APPROVED);
    }

    private void reserveFixture(String orderId, String batchId, String quantity) {
        tx().executeWithoutResult(status -> {
            SalesOrderItem item = em.find(SalesOrder.class, orderId).getItems().getFirst();
            ledger.reserve(factory, orderId, item.getId().toString(),
                    em.find(FinishedGoodsBatch.class, batchId), new BigDecimal(quantity));
        });
    }

    private void materialShortageForStockedProduct() {
        materialShortageForStockedProduct(BigDecimal.ONE);
    }

    private void materialShortageForStockedProduct(BigDecimal missing) {
        var requirement = new MaterialRequirement(rawMaterial, "缺货原料", missing, null, "kg");
        when(bom.expandBOM(eq(factory), eq(stockedProduct), any())).thenReturn(List.of(requirement));
        var materials = new MaterialCheckResult();
        materials.setAllSatisfied(false);
        var shortfall = new MaterialShortfall(rawMaterial, "缺货原料",
                missing, BigDecimal.ZERO, missing, "kg");
        materials.setShortfalls(List.of(shortfall));
        when(bom.checkPickableAvailability(eq(factory), eq(List.of(requirement)))).thenReturn(materials);
    }

    private long caseCount(String orderId) {
        return jdbc.queryForObject("SELECT count(*) FROM shortage_cases WHERE factory_id = ? AND source_id = ?",
                Long.class, factory, orderId);
    }

    private List<String> purchaseSuggestions() {
        return jdbc.queryForList("SELECT remark FROM purchase_orders WHERE factory_id = ? AND order_number LIKE 'PO-AUTO-%'",
                String.class, factory);
    }

    private void cancel(String id) {
        assertThat(sales.cancelOrder(factory, id, "测试取消", userId).getStatus()).isEqualTo(SalesOrderStatus.CANCELLED);
    }

    private TransactionTemplate tx() {
        return new TransactionTemplate(transactions);
    }

    private String orderStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM sales_orders WHERE id = ?", String.class, id);
    }

    private BigDecimal reservedFor(String id) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(reserved_qty), 0) FROM fg_reservation_ledger WHERE sales_order_id = ?",
                BigDecimal.class, id);
    }

    private BigDecimal batchReserved(String id) {
        return batchQuantity(id, "reserved_quantity");
    }

    private BigDecimal batchQuantity(String id, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM finished_goods_batches WHERE id = ?", BigDecimal.class, id);
    }

    private int asyncFailureCount() {
        return jdbc.queryForObject("SELECT count(*) FROM async_task_failures WHERE factory_id = ?", Integer.class, factory);
    }

    private List<Map<String, Object>> plans(String id) {
        return jdbc.queryForList("SELECT id, plan_number, planned_quantity, created_by, notes "
                + "FROM production_plans WHERE source_order_id = ?", id);
    }

    private Map<String, Object> assertAutoPlan(String orderId, boolean autoApproval) {
        List<Map<String, Object>> rows = plans(orderId);
        assertThat(rows).hasSize(1);
        Map<String, Object> plan = rows.getFirst();
        assertThat((String) plan.get("plan_number")).startsWith("PP-AUTO-");
        assertThat((BigDecimal) plan.get("planned_quantity")).isEqualByComparingTo("6");
        assertThat(plan.get("created_by")).isEqualTo(userId);
        String notes = "自动创建：来自销售订单 " + orderId + "，产品 " + PRODUCT_NAME;
        if (autoApproval) {
            notes += "；订单为系统自动审批通过（当前业务无需审批，系统直接通过），无人工审批人；计划创建人记为提交审批的用户 "
                    + userId;
        }
        assertThat(plan.get("notes")).isEqualTo(notes);
        return plan;
    }

    private int backendPid() {
        return jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
    }

    private boolean waitForBlockedTransaction(int blockerPid) throws InterruptedException {
        return waitForBlockedTransaction(blockerPid, null);
    }

    private boolean waitForBlockedTransaction(int blockerPid, CountDownLatch reachedWithoutBlocking)
            throws InterruptedException {
        return waitForBlockedTransaction(blockerPid, reachedWithoutBlocking, reachedWithoutBlocking == null
                ? "" : " AND query ILIKE '%finished_goods_batches%'");
    }

    private boolean waitForBlockedTransaction(int blockerPid, CountDownLatch reachedWithoutBlocking,
                                              String waitFilter) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS - 2);
        do {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_stat_activity "
                    + "WHERE application_name = ? AND wait_event_type = 'Lock' AND ? = ANY (pg_blocking_pids(pid))"
                    + waitFilter + ")",
                    Boolean.class, SCHEMA, blockerPid))) {
                return true;
            }
            if (reachedWithoutBlocking != null && reachedWithoutBlocking.getCount() == 0) {
                return false;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        return false;
    }

    private boolean waitUntilBlocked(AtomicInteger pid) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS - 2);
        do {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_stat_activity "
                    + "WHERE pid = ? AND wait_event_type = 'Lock')", Boolean.class, pid.get()))) {
                return true;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        return false;
    }

    private List<Future<?>> launchPending() {
        List<Runnable> tasks = new ArrayList<>();
        runtime.submitted.drainTo(tasks);
        List<Future<?>> futures = new ArrayList<>();
        tasks.forEach(task -> futures.add(workers.submit(task)));
        return futures;
    }

    private void drain() throws Exception {
        Runnable task;
        while ((task = runtime.submitted.poll()) != null) {
            finish(workers.submit(task));
        }
    }

    private static void finish(List<Future<?>> futures) throws Exception {
        for (Future<?> future : futures) {
            finish(future);
        }
    }

    private static void finish(Future<?> future) throws Exception {
        future.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(WAIT_SECONDS, TimeUnit.SECONDS)).as("transaction coordination latch").isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
