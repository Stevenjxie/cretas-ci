package com.cretas.aims.integration;

import com.cretas.aims.controller.asyncops.AsyncTaskFailureController;
import com.cretas.aims.dto.orchestration.MaterialCheckResult;
import com.cretas.aims.dto.orchestration.MaterialRequirement;
import com.cretas.aims.dto.orchestration.MaterialShortfall;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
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
import com.cretas.aims.entity.rd.ProductSample;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.event.BatchCompletedEvent;
import com.cretas.aims.event.MaterialReceivedEvent;
import com.cretas.aims.event.ProductionCostUpdatedEvent;
import com.cretas.aims.event.SalesOrderFinanceApprovedEvent;
import com.cretas.aims.event.listener.OrderCostBackfillListener;
import com.cretas.aims.event.listener.SampleApprovedEventListener;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.listener.inventory.SalesOrderReservationReleaseListener;
import com.cretas.aims.scheduler.SalesOrderReservationSweepScheduler;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.QualityInspectionService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.asyncops.AsyncTaskFailureLedger;
import com.cretas.aims.service.asyncops.LedgerRecordingAsyncExceptionHandler;
import com.cretas.aims.service.bom.BomRecipeService;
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
import com.cretas.aims.service.inventory.SalesOrderReservationRelease;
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
import com.cretas.aims.service.rd.ProductSampleService;
import com.cretas.aims.service.rd.impl.ProductSampleServiceImpl;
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
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.task.TaskRejectedException;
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
import org.springframework.web.server.ResponseStatusException;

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
import java.util.concurrent.atomic.AtomicReference;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
    @Import({SalesServiceImpl.class, com.cretas.aims.service.production.PendingProductionCost.class, ApprovedSalesOrderCancellation.class, SupplyChainOrchestrator.class,
            com.cretas.aims.service.production.SalesOrderPlanQuantityNormalizer.class,
            InventoryMatchingService.class, FgReservationLedgerService.class, SellableLineDomainResolver.class,
            WarehouseResolver.class, SalesOrderShortageReportListener.class, ShortageCaseListener.class,
            ShortageCaseService.class, ShortageAnalysisServiceImpl.class, CancelledPlanScheduleCascade.class,
            FactoryStocktakeServiceImpl.class, FinishedGoodsRecallGuard.class,
            SalesOrderReservationReleaseListener.class, AsyncTaskFailureLedger.class,
            SalesOrderReservationRelease.class, SalesOrderReservationSweepScheduler.class,
            LedgerRecordingAsyncExceptionHandler.class, FinishedGoodsReservationLock.class,
            SalesDeliveryBatchAllocationServiceImpl.class, ProcurementSuggestionService.class,
            ShortageCaseActionService.class, AsyncTaskFailureController.class,
            ProductSampleServiceImpl.class, SampleApprovedEventListener.class, OrderCostBackfillListener.class})
    static class Runtime implements AsyncConfigurer {
        final BlockingQueue<Runnable> submitted = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> failures = new LinkedBlockingQueue<>();
        volatile boolean rejectSubmission;
        @Autowired ObjectProvider<LedgerRecordingAsyncExceptionHandler> failureHandler;

        @Bean
        static BeanFactoryPostProcessor primaryTransactionManagerAlias() {
            return beanFactory -> beanFactory.registerAlias("transactionManager", "primaryTransactionManager");
        }

        @Override
        @Bean(name = "taskExecutor")
        public Executor getAsyncExecutor() {
            return task -> {
                if (rejectSubmission) {
                    throw new TaskRejectedException("reservation test executor rejected submission");
                }
                submitted.add(task);
            };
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
    @MockBean BomRecipeService bomRecipes;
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
    @Autowired ProductSampleService samples;
    @Autowired AsyncTaskFailureController asyncFailures;
    @Autowired AsyncTaskFailureLedger failureLedger;
    @Autowired SalesOrderReservationSweepScheduler reservationSweep;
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
        when(bom.reportPickableAvailability(eq(factory), any())).thenReturn(materials);
        // Shortage analysis goes through the strict wrapper. Auto-planning reads the report directly.
        org.mockito.Mockito.doCallRealMethod().when(bom).checkPickableAvailability(eq(factory), any());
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
        ReflectionTestUtils.setField(sales, "batchAllocationService", allocations);
        runtime.submitted.clear();
        runtime.failures.clear();
        runtime.rejectSubmission = false;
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
        drain();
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
        assertThat(reservedFor(second)).isEqualByComparingTo("4");
        assertThat(batchReserved(batch)).isEqualByComparingTo("10");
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
        // All stock is reserved, and whoever gets the remaining 4 + 4, reserved plus planned equals each demand.
        assertThat(batchReserved(left)).isEqualByComparingTo("10");
        assertThat(batchReserved(right)).isEqualByComparingTo("10");
        assertThat(reservedFor(first)).isEqualByComparingTo("12");
        assertThat(plans(first)).isEmpty();
        assertThat(reservedFor(second).add(reservedFor(third))).isEqualByComparingTo("8");
        for (String id : List.of(second, third)) {
            assertThat(orderStatus(id)).isEqualTo("FINANCE_APPROVED");
            assertThat(reservedFor(id).add(planned(id))).isEqualByComparingTo("12");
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
        assertThat(batchReserved(batch)).isEqualByComparingTo(linkageFirst ? "6" : "5");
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
        // Exclude the batch-order access path just for this reverse-order fixture.
        jdbc.execute("DROP INDEX idx_sdiba_batch");
        try {
            assertThat(allocations.listByDeliveryItem(factory, itemOf(shipment)))
                    .as("the real allocation query must hand the high batch to shipment first")
                    .extracting(SalesDeliveryItemBatchAllocation::getFinishedGoodsBatchId).containsExactly(high, low);
            crossLockOrderWithLinkage(id, low, () -> sales.shipDelivery(factory, shipment, userId));
        } finally {
            jdbc.execute("CREATE INDEX idx_sdiba_batch ON sales_delivery_item_batch_allocations"
                    + " (factory_id, finished_goods_batch_id)");
        }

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
            assertThat(jdbc.queryForObject("SELECT wait_event FROM pg_stat_activity WHERE pid = ?",
                    String.class, writer.get())).as("writer must wait at admission before any batch row").isEqualTo("advisory");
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
        // Rejected by PostgreSQL while flushing the first order; the second remains writable.
        jdbc.execute("ALTER TABLE shortage_cases ADD CONSTRAINT fixture_reject_one_refresh CHECK "
                + "(source_id <> '" + UUID.fromString(ids.getFirst()) + "' "
                + "OR last_refresh_reason IS DISTINCT FROM 'MATERIAL_RECEIVED') NOT VALID");
        try {
            tx().executeWithoutResult(status -> events.publishEvent(
                    new MaterialReceivedEvent(this, factory, "PO-FIXTURE", rawMaterial, BigDecimal.ONE)));
        } finally {
            jdbc.execute("ALTER TABLE shortage_cases DROP CONSTRAINT fixture_reject_one_refresh");
        }
        assertThat(lastRefreshReason(ids.get(0))).isEqualTo("BEFORE");
        assertThat(lastRefreshReason(ids.get(1))).isEqualTo("MATERIAL_RECEIVED");
        assertThat(jdbc.queryForList("SELECT business_key, status, exception_message FROM async_task_failures "
                + "WHERE factory_id = ?", factory)).singleElement().satisfies(row -> {
                    assertThat(row.get("business_key")).isEqualTo(ids.getFirst());
                    assertThat(row.get("status")).isEqualTo("OPEN");
                    assertThat(row.get("exception_message")).asString().contains("fixture_reject_one_refresh");
                });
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
        reservationWait("writeTimeout", Duration.ofMillis(300));

        whileHolding(() -> reservationLock.beforeMultiBatchWrite(factory), () -> {
            cancel(id);
            assertThat(orderStatus(id)).isEqualTo("CANCELLED");
            assertThat(batchReserved(batch)).isEqualByComparingTo("6");
            assertThat(asyncFailureCount()).isZero();
            assertThat(runtime.submitted).hasSize(1);
            drain();
            return null;
        });

        assertThat(orderStatus(id)).isEqualTo("CANCELLED");
        verify(ledger, times(3)).releaseAfterCancellation(factory, id);
        assertThat(batchReserved(batch)).isEqualByComparingTo("6");
        assertThat(reservedFor(id)).isEqualByComparingTo("6");
        assertThat(runtime.failures).isEmpty();
        assertThat(failedMethods()).containsExactly(SalesOrderReservationReleaseListener.class.getName() + ".onSalesOrderCancelled");

        var request = new MockHttpServletRequest();
        request.setAttribute("factoryId", "another-factory");
        assertThatThrownBy(() -> asyncFailures.retrySalesOrderReservationRelease(factory, id, request))
                .isInstanceOfSatisfying(ResponseStatusException.class, failure ->
                        assertThat(failure.getStatusCode().value()).isEqualTo(403));
        request.setAttribute("factoryId", factory);
        String active = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        assertThatThrownBy(() -> asyncFailures.retrySalesOrderReservationRelease(factory, active, request))
                .isInstanceOfSatisfying(ResponseStatusException.class, failure ->
                        assertThat(failure.getStatusCode().value()).isEqualTo(409));
        assertThat(runtime.submitted).isEmpty();
        whileHolding(() -> reservationLock.beforeMultiBatchWrite(factory), () -> {
            asyncFailures.retrySalesOrderReservationRelease(factory, id, request);
            drain();
            assertThat(failureLedger.list(factory, "OPEN", 10)).singleElement()
                    .satisfies(row -> assertThat(row.get("occurrence_count")).isEqualTo(2));
            return null;
        });
        String method = SalesOrderReservationReleaseListener.class.getName() + ".onSalesOrderCancelled";
        failureLedger.record(method, "OTHER-" + factory, id, new IllegalStateException("other factory"), null);
        failureLedger.record("otherTask", factory, id, new IllegalStateException("other task"), null);
        asyncFailures.retrySalesOrderReservationRelease(factory, id, request);
        asyncFailures.retrySalesOrderReservationRelease(factory, id, request);
        finish(launchPending());
        assertThat(batchReserved(batch)).isZero();
        assertThat(reservedFor(id)).isZero();
        assertThat(failureLedger.list(factory, "RESOLVED", 10)).singleElement()
                .satisfies(row -> assertThat(row.get("method_signature")).isEqualTo(method));
        assertThat(failureLedger.list(factory, "OPEN", 10)).singleElement()
                .satisfies(row -> assertThat(row.get("method_signature")).isEqualTo("otherTask"));
        assertThat(failureLedger.list("OTHER-" + factory, "OPEN", 10)).hasSize(1);
    }

    @Test
    void reservationSweepRecoversLostCancellationAndThenSkipsReleasedRows() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = cancelWithLostRelease(batch);
        assertThat(reservationStates(id)).containsExactly("ACTIVE");
        assertThat(available(batch)).isEqualByComparingTo("4");
        ageCancellation(id, 11);

        reservationSweep.scheduledSweep();

        assertThat(reservationStates(id)).containsExactly("RELEASED");
        assertThat(batchReserved(batch)).isZero();
        assertThat(available(batch)).isEqualByComparingTo("10");

        reservationSweep.scheduledSweep();

        verify(ledger, times(1)).releaseAllForOrder(factory, id);
        assertThat(reservationStates(id)).containsExactly("RELEASED");
        assertThat(available(batch)).isEqualByComparingTo("10");
    }

    @Test
    void reservationSweepWaitsForGracePeriodAndSkipsActiveOrders() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "20");
        String recent = cancelWithLostRelease(batch);
        String active = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(active, batch, "4");
        ageCancellation(recent, 9);
        ageCancellation(active, 11);

        reservationSweep.scheduledSweep();

        assertThat(reservationStates(recent)).containsExactly("ACTIVE");
        assertThat(reservationStates(active)).containsExactly("ACTIVE");
        assertThat(available(batch)).isEqualByComparingTo("10");
        ageCancellation(recent, 11);
        reservationSweep.scheduledSweep();
        assertThat(reservationStates(recent)).containsExactly("RELEASED");
        assertThat(reservationStates(active)).containsExactly("ACTIVE");
        assertThat(available(batch)).isEqualByComparingTo("16");
    }

    @Test
    void reservationSweepUsesOnlyOrdersFromTheFactoryBeingScanned() {
        String ownBatch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String otherBatch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String own = cancelWithLostRelease(ownBatch);
        String other = cancelWithLostRelease(otherBatch);
        ageCancellation(own, 11);
        ageCancellation(other, 11);
        String otherFactory = "OTHER-" + factory;
        tx().executeWithoutResult(status -> {
            Factory f = new Factory();
            f.setId(otherFactory);
            f.setName(otherFactory);
            em.persist(f);
            em.flush();
            jdbc.update("UPDATE sales_orders SET factory_id = ? WHERE id = ?", otherFactory, other);
            jdbc.update("UPDATE fg_reservation_ledger SET factory_id = ? WHERE sales_order_id = ?", otherFactory, other);
            jdbc.update("UPDATE finished_goods_batches SET factory_id = ? WHERE id = ?", otherFactory, otherBatch);
        });

        reservationSweep.scheduledSweep();

        verify(ledger).releaseAllForOrder(factory, own);
        verify(ledger).releaseAllForOrder(otherFactory, other);
        verify(ledger, never()).releaseAllForOrder(factory, other);
        verify(ledger, never()).releaseAllForOrder(otherFactory, own);
        assertThat(reservationStates(own)).containsExactly("RELEASED");
        assertThat(reservationStates(other)).containsExactly("RELEASED");
        assertThat(available(ownBatch)).isEqualByComparingTo("10");
        assertThat(available(otherBatch)).isEqualByComparingTo("10");
    }

    @Test
    void reservationSweepRetryAndShipmentWaitForTheSameLockAndReleaseOnce() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "20");
        String id = cancelWithLostRelease(batch);
        ageCancellation(id, 11);
        String active = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(active, batch, "4");
        String shipment = shipment(batch, "2");
        var request = new MockHttpServletRequest();
        request.setAttribute("factoryId", factory);

        var releaseLock = new CountDownLatch(1);
        var locked = new CountDownLatch(1);
        var holder = new AtomicInteger();
        Future<?> held = workers.submit(() -> tx().executeWithoutResult(status -> {
            reservationLock.beforeMultiBatchWrite(factory);
            holdTransaction(holder, locked, releaseLock);
        }));
        Future<?> sweep;
        Future<?> shipped;
        List<Future<?>> retries;
        try {
            await(locked);
            sweep = workers.submit(reservationSweep::scheduledSweep);
            assertThat(waitForBlockedTransaction(holder.get())).isTrue();
            asyncFailures.retrySalesOrderReservationRelease(factory, id, request);
            retries = launchPending();
            assertThat(retries).hasSize(1);
            shipped = workers.submit(() -> sales.shipDelivery(factory, shipment, userId));
            assertThat(waitForAdvisoryWaiters(3)).isTrue();
            assertThat(batchReserved(batch)).isEqualByComparingTo("10");
        } finally {
            releaseLock.countDown();
            finish(held);
        }
        finish(sweep);
        finish(retries);
        finish(shipped);

        verify(ledger).releaseAllForOrder(factory, id);
        verify(ledger).releaseAfterCancellation(factory, id);
        assertThat(reservationStates(id)).containsExactly("RELEASED");
        assertThat(reservationStates(active)).containsExactly("ACTIVE");
        assertThat(batchReserved(batch)).isEqualByComparingTo("4");
        assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("2");
        assertThat(available(batch)).isEqualByComparingTo("14");
        assertThat(failureLedger.list(factory, "OPEN", 10)).isEmpty();
    }

    @Test
    void reservationSweepDeduplicatesFailuresAndResolvesThemAfterRecovery() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = cancelWithLostRelease(batch);
        ageCancellation(id, 11);
        reservationWait("backgroundTimeout", Duration.ofMillis(300));
        whileHolding(() -> reservationLock.beforeMultiBatchWrite(factory), () -> {
            reservationSweep.scheduledSweep();
            reservationSweep.scheduledSweep();
            return null;
        });
        assertThat(reservationStates(id)).containsExactly("ACTIVE");
        assertThat(batchReserved(batch)).isEqualByComparingTo("6");
        assertThat(failureLedger.list(factory, "OPEN", 10)).singleElement()
                .satisfies(row -> assertThat(row.get("occurrence_count")).isEqualTo(2));

        reservationSweep.scheduledSweep();
        assertThat(reservationStates(id)).containsExactly("RELEASED");
        assertThat(failureLedger.list(factory, "OPEN", 10)).isEmpty();
        assertThat(failureLedger.list(factory, "RESOLVED", 10)).hasSize(1);
    }

    @Test
    void rejectedReservationSubmissionIsRecordedBeforeReturningFromCancellation() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(id, batch, "6");
        runtime.rejectSubmission = true;

        cancel(id);

        assertThat(runtime.submitted).isEmpty();
        assertThat(reservationStates(id)).containsExactly("ACTIVE");
        assertThat(failureLedger.list(factory, "OPEN", 10)).singleElement().satisfies(row -> {
            assertThat(row.get("business_key")).isEqualTo(id);
            assertThat(row.get("exception_class")).isEqualTo(TaskRejectedException.class.getName());
            assertThat(row.get("occurrence_count")).isEqualTo(1);
        });
        var request = new MockHttpServletRequest();
        request.setAttribute("factoryId", factory);
        assertThatThrownBy(() -> asyncFailures.retrySalesOrderReservationRelease(factory, id, request))
                .isInstanceOfSatisfying(ResponseStatusException.class, failure ->
                        assertThat(failure.getStatusCode().value()).isEqualTo(503));
        assertThat(failureLedger.list(factory, "OPEN", 10)).singleElement()
                .satisfies(row -> assertThat(row.get("occurrence_count")).isEqualTo(2));
        ageCancellation(id, 11);
        reservationSweep.scheduledSweep();
        assertThat(reservationStates(id)).containsExactly("RELEASED");
        assertThat(failureLedger.list(factory, "RESOLVED", 10)).hasSize(1);
    }

    @ParameterizedTest
    @CsvSource({
            "zh-CN, 预留量不足, 核对批次分配",
            "en-US, enough stock reserved, check the batch allocation",
            "it-IT, è insufficiente, verifica l’allocazione"
    })
    void allocatedReservationShortfallReturnsLocalizedConflictAndRollsBack(
            String locale, String message, String hint) {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(id, batch, "2");

        try (var ignored = RequestLocaleContext.bind(locale)) {
            assertThatThrownBy(() -> tx().executeWithoutResult(status -> {
                var order = em.find(SalesOrder.class, id);
                ledger.releaseAllocatedLine(id, order.getItems().getFirst().getId().toString(),
                        em.find(FinishedGoodsBatch.class, batch), new BigDecimal("3"));
            })).isInstanceOfSatisfying(BusinessException.class, failure -> {
                assertThat(failure.getCode()).isEqualTo(409);
                assertThat(failure.getErrorCode()).isEqualTo("FG_ALLOCATED_RESERVATION_INSUFFICIENT");
                assertThat(failure.getMessage()).contains(message);
                assertThat(failure.getActionHint()).contains(hint);
            });
        }
        assertThat(reservationStates(id)).containsExactly("ACTIVE");
        assertThat(reservedFor(id)).isEqualByComparingTo("2");
        assertThat(batchReserved(batch)).isEqualByComparingTo("2");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void automaticShipmentConsumesOnlyItsExactOrderLine() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "8");
        String order = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct, stockedProduct);
        var lines = automaticOrderLines(order);
        reserveAutomaticLine(order, lines.getFirst(), batch, "4");
        reserveAutomaticLine(order, lines.getLast(), batch, "4");
        String shipment = automaticShipment(order, lines.getLast(), "3");
        var before = automaticLedger(batch);

        assertThat(sales.shipDelivery(factory, shipment, userId).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);

        var after = automaticLedger(batch);
        assertThat(after).contains(before.stream()
                .filter(row -> lines.getFirst().equals(row.get("sales_order_item_id"))).findFirst().orElseThrow());
        var shippedLine = after.stream()
                .filter(row -> lines.getLast().equals(row.get("sales_order_item_id"))).findFirst().orElseThrow();
        assertThat(shippedLine)
                .containsEntry("status", "ACTIVE");
        assertThat((BigDecimal) shippedLine.get("reserved_qty")).isEqualByComparingTo("1");
        assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("3");
        assertThat(batchReserved(batch)).isEqualByComparingTo("5");
    }

    @Test
    void fifoShipmentShortfallShowsCurrentOrderCartonsAndAtMostThreeBatches() {
        String order = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String other = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String shipment = unallocated(order, "11.5");
        setShipmentCarton(shipment, "2.5");
        for (int index = 1; index <= 5; index++) {
            String batch = batch(InventoryOwnership.COMPANY_OWNED, "1");
            jdbc.update("UPDATE finished_goods_batches SET batch_number = ?, production_date = CURRENT_DATE + ? WHERE id = ?",
                    "FG-FIFO-" + index, index, batch);
            if (index == 1) {
                reserveFixture(other, batch, "1");
            }
        }

        try (var ignored = RequestLocaleContext.bind("zh-CN")) {
            assertThatThrownBy(() -> sales.shipDelivery(factory, shipment, userId))
                    .isInstanceOfSatisfying(BusinessException.class, failure -> {
                        assertThat(failure.getCode()).isEqualTo(409);
                        assertThat(failure.getErrorCode()).isNull();
                        assertThat(failure.getMessage())
                                .contains("销售单 " + shipmentOrderNumber(order), PRODUCT_NAME,
                                        "FG-FIFO-1、FG-FIFO-2、FG-FIFO-3 等 5 个批次", "还差 3 箱 / 7.5kg")
                                .doesNotContain(shipmentOrderNumber(other), "FG-FIFO-4", "FG-FIFO-5");
                        assertThat(failure.getActionHint()).contains("入库补货", "调拨");
                    });
        }
        assertThat(allocations.listByDeliveryItem(factory, itemOf(shipment))).isEmpty();
        assertThat(reservedFor(other)).isEqualByComparingTo("1");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void automaticShipmentReservationShortfallRollsBackAllChanges() {
        String fullyAttributedBatch = batch(InventoryOwnership.COMPANY_OWNED, "1");
        jdbc.update("UPDATE finished_goods_batches SET production_date = CURRENT_DATE - 1 WHERE id = ?",
                fullyAttributedBatch);
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String order = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct, stockedProduct);
        String other = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        var lines = automaticOrderLines(order);
        reserveAutomaticLine(order, lines.getFirst(), fullyAttributedBatch, "1");
        reserveAutomaticLine(order, lines.getFirst(), batch, "2");
        reserveAutomaticLine(order, lines.getLast(), batch, "3");
        reserveFixture(other, batch, "4");
        String shipment = automaticShipment(order, lines.getFirst(), "5");
        setShipmentCarton(shipment, "2");
        var before = automaticLedger(batch);
        var fullyAttributedBefore = automaticLedger(fullyAttributedBatch);
        var availableBefore = available(batch);
        var ownBefore = reservedFor(order);
        var otherBefore = reservedFor(other);
        assertThat(before).hasSize(3);
        assertThat(availableBefore).isEqualByComparingTo("1");
        String orderNumber = shipmentOrderNumber(order);
        String otherOrderNumber = shipmentOrderNumber(other);
        String number = jdbc.queryForObject("SELECT batch_number FROM finished_goods_batches WHERE id = ?", String.class, batch);

        try (var ignored = RequestLocaleContext.bind("zh-CN")) {
            assertThatThrownBy(() -> sales.shipDelivery(factory, shipment, userId))
                    .isInstanceOfSatisfying(BusinessException.class, failure -> {
                        assertThat(failure.getCode()).isEqualTo(409);
                        assertThat(failure.getErrorCode()).isEqualTo("FG_SHIPMENT_RESERVATION_NOT_ATTRIBUTED");
                        assertThat(failure.getMessage()).contains(orderNumber, PRODUCT_NAME, number, "还差 0.5 箱 / 1kg")
                                .doesNotContain(otherOrderNumber);
                        assertThat(failure.getActionHint()).contains("请先到发货单分配批次");
                    });
        }
        assertThat(available(batch)).isEqualByComparingTo(availableBefore);
        assertThat(batchQuantity(batch, "shipped_quantity")).isZero();
        assertThat(batchReserved(batch)).isEqualByComparingTo("9");
        assertThat(batchQuantity(fullyAttributedBatch, "shipped_quantity")).isZero();
        assertThat(batchReserved(fullyAttributedBatch)).isEqualByComparingTo("1");
        assertThat(automaticLedger(fullyAttributedBatch)).isEqualTo(fullyAttributedBefore);
        assertThat(reservedFor(order)).isEqualByComparingTo(ownBefore);
        assertThat(reservedFor(other)).isEqualByComparingTo(otherBefore);
        assertThat(automaticLedger(batch)).isEqualTo(before);
        assertThat(sales.getDeliveryRecordById(factory, shipment).getStatus())
                .isEqualTo(SalesDeliveryStatus.DRAFT);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void automaticShipmentReportsShortfallWhenOwnLedgerIsExhausted() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "2");
        String order = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(order, batch, "2");
        String shipment = automaticShipment(order, automaticOrderLines(order).getFirst(), "3");
        var before = automaticLedger(batch);

        assertThatThrownBy(() -> sales.shipDelivery(factory, shipment, userId))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(400);
                    assertThat(failure.getErrorCode()).isNull();
                    assertThat(failure.getMessage()).contains("成品库存不足", "缺少数量=1");
                    assertThat(failure.getActionHint()).contains("成品库存", "生产入库");
                });
        assertThat(automaticLedger(batch)).isEqualTo(before);
        assertThat(batchReserved(batch)).isEqualByComparingTo("2");
        assertThat(batchQuantity(batch, "shipped_quantity")).isZero();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void automaticShipmentLeavesOtherOrderActiveLedgerUntouched() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "8");
        String own = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String other = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(own, batch, "2");
        reserveFixture(other, batch, "4");
        // Two additional units have no corresponding ledger row.
        jdbc.update("UPDATE finished_goods_batches SET reserved_quantity = 8 WHERE id = ?", batch);
        var before = automaticLedger(batch);
        String shipment = automaticShipment(own, automaticOrderLines(own).getFirst(), "4");

        assertThat(sales.shipDelivery(factory, shipment, userId).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);

        var after = automaticLedger(batch);
        var untouchedRow = before.stream().filter(row -> other.equals(row.get("sales_order_id")))
                .findFirst().orElseThrow();
        assertThat(after).as("other order's persisted ledger row").contains(untouchedRow);
        assertThat(reservationStates(own)).containsExactly("RELEASED");
        assertThat(reservedFor(other)).isEqualByComparingTo("4");
        assertThat(batchReserved(batch)).isEqualByComparingTo("4");
        assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("4");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void automaticShipmentPreservesLegacyReservationWithoutLedger() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "8");
        String order = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        jdbc.update("UPDATE finished_goods_batches SET reserved_quantity = 8 WHERE id = ?", batch);
        assertThat(automaticLedger(batch)).isEmpty();
        assertThat(available(batch)).isZero();
        String shipment = automaticShipment(order, automaticOrderLines(order).getFirst(), "4");

        assertThat(sales.shipDelivery(factory, shipment, userId).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);

        assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("4");
        assertThat(batchReserved(batch)).isEqualByComparingTo("4");
        assertThat(available(batch)).isZero();
        assertThat(automaticLedger(batch)).isEmpty();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
    void concurrentAutomaticShipmentsConsumeTheirOwnLedgerRows() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "8");
        String first = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String second = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(first, batch, "3");
        reserveFixture(second, batch, "5");
        String firstShipment = automaticShipment(first, automaticOrderLines(first).getFirst(), "2");
        String secondShipment = automaticShipment(second, automaticOrderLines(second).getFirst(), "3");
        List<Future<SalesDeliveryRecord>> inFlight = new ArrayList<>();

        tx().executeWithoutResult(status -> {
            reservationLock.beforeMultiBatchWrite(factory);
            inFlight.add(workers.submit(() -> sales.shipDelivery(factory, firstShipment, userId)));
            inFlight.add(workers.submit(() -> sales.shipDelivery(factory, secondShipment, userId)));
            try {
                assertThat(waitForAdvisoryWaiters(2)).as("both shipments waiting in PostgreSQL").isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        });
        for (var shipment : inFlight) {
            assertThat(shipment.get(WAIT_SECONDS, TimeUnit.SECONDS).getStatus())
                    .isEqualTo(SalesDeliveryStatus.SHIPPED);
        }
        assertThat(reservedFor(first)).isEqualByComparingTo("1");
        assertThat(reservedFor(second)).isEqualByComparingTo("2");
        assertThat(reservationStates(first)).containsExactly("ACTIVE");
        assertThat(reservationStates(second)).containsExactly("ACTIVE");
        assertThat(batchReserved(batch)).isEqualByComparingTo("3");
        assertThat(batchQuantity(batch, "shipped_quantity")).isEqualByComparingTo("5");
        assertThat(available(batch)).isZero();
    }

    private List<String> automaticOrderLines(String order) {
        return jdbc.queryForList("SELECT id::text FROM sales_order_items WHERE sales_order_id = ? ORDER BY id",
                String.class, order);
    }

    private void reserveAutomaticLine(String order, String line, String batch, String quantity) {
        tx().executeWithoutResult(status -> ledger.reserve(factory, order, line,
                em.find(FinishedGoodsBatch.class, batch), new BigDecimal(quantity)));
    }

    private List<Map<String, Object>> automaticLedger(String batch) {
        return jdbc.queryForList("SELECT id, sales_order_id, sales_order_item_id, reserved_qty, status "
                + "FROM fg_reservation_ledger WHERE factory_id = ? AND finished_goods_batch_id = ? "
                + "ORDER BY created_at, id", factory, batch);
    }

    private String automaticShipment(String order, String line, String quantity) {
        String shipment = unallocated(order, quantity);
        String item = itemOf(shipment);
        assertThat(jdbc.update("UPDATE sales_delivery_items SET sales_order_item_id = ? WHERE id = ?",
                Long.valueOf(line), Long.valueOf(item))).isEqualTo(1);
        assertThat(allocations.listByDeliveryItem(factory, item)).isEmpty();
        // Exercise the supported no-allocation path with the optional allocation bean absent.
        ReflectionTestUtils.setField(sales, "batchAllocationService", null);
        return shipment;
    }

    private String shipmentOrderNumber(String order) {
        return jdbc.queryForObject("SELECT order_number FROM sales_orders WHERE id = ?", String.class, order);
    }

    private void setShipmentCarton(String shipment, String kilogramsPerCarton) {
        assertThat(jdbc.update("UPDATE sales_delivery_items SET packaging_unit = 'case', packaging_base_unit = 'kg', "
                + "packaging_factor = ? WHERE delivery_record_id = ?", new BigDecimal(kilogramsPerCarton), shipment))
                .isEqualTo(1);
    }

    private String cancelWithLostRelease(String batch) {
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(id, batch, "6");
        cancel(id);
        assertThat(runtime.submitted).hasSize(1);
        runtime.submitted.clear();
        return id;
    }

    private void ageCancellation(String id, long minutes) {
        assertThat(jdbc.update("UPDATE sales_orders SET updated_at = ? WHERE factory_id = ? AND id = ?",
                LocalDateTime.now().minusMinutes(minutes), factory, id)).isEqualTo(1);
    }

    private List<String> reservationStates(String orderId) {
        return jdbc.queryForList("SELECT status FROM fg_reservation_ledger WHERE sales_order_id = ?",
                String.class, orderId);
    }

    private BigDecimal available(String batch) {
        return tx().execute(status -> em.find(FinishedGoodsBatch.class, batch).getAvailableQuantity());
    }

    private boolean waitForAdvisoryWaiters(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS - 2);
        do {
            if (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity "
                    + "WHERE application_name = ? AND wait_event_type = 'Lock' AND wait_event = 'advisory'",
                    Integer.class, SCHEMA) == count) {
                return true;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        return false;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sampleApprovalQueuesQuotationOnlyAfterCommit(boolean commit) throws Exception {
        var sample = new ProductSample();
        sample.setId(UUID.randomUUID().toString());
        sample.setFactoryId(factory);
        sample.setSampleCode("S-" + factory);
        sample.setName("样品");
        sample.setStatus("SUBMITTED");
        sample.setProductTypeId(stockedProduct);
        tx().executeWithoutResult(status -> {
            em.persist(sample);
            samples.approveSample(factory, sample.getId(), userId, "测试");
            assertThat(runtime.submitted).isEmpty();
            if (!commit) status.setRollbackOnly();
        });

        assertThat(runtime.submitted).hasSize(commit ? 1 : 0);
        drain();
        assertThat(runtime.failures).isEmpty();
        assertThat(jdbc.queryForList("SELECT product_type_id FROM quotation_tasks WHERE sample_id = ?",
                String.class, sample.getId())).containsExactlyElementsOf(commit ? List.of(stockedProduct) : List.of());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void productionCostBackfillSeesTheBatchOnlyAfterCommit(boolean commit) throws Exception {
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(id);
        String plan = (String) plans(id).getFirst().get("id");
        BigDecimal cost = new BigDecimal("7.50");
        tx().executeWithoutResult(status -> {
            ProductionBatch batch = new ProductionBatch();
            batch.setFactoryId(factory);
            batch.setBatchNumber("COST-" + factory);
            batch.setProductionPlanId(plan);
            batch.setProductTypeId(stockedProduct);
            batch.setQuantity(BigDecimal.ONE);
            batch.setUnit("kg");
            batch.setStatus(ProductionBatchStatus.COMPLETED);
            batch.setUnitCost(cost);
            em.persist(batch);
            events.publishEvent(new ProductionCostUpdatedEvent(this, factory, batch.getId(), stockedProduct, cost, cost));
            assertThat(runtime.submitted).isEmpty();
            if (!commit) status.setRollbackOnly();
        });

        assertThat(runtime.submitted).hasSize(commit ? 1 : 0);
        drain();
        assertThat(runtime.failures).isEmpty();
        BigDecimal actual = jdbc.queryForObject("SELECT cost_unit_price FROM sales_order_items WHERE sales_order_id = ?",
                BigDecimal.class, id);
        if (commit) {
            assertThat(actual).isEqualByComparingTo(cost);
        } else {
            assertThat(actual).isNull();
        }
    }

    @Test
    void cancellationRetriesAfterTheFirstAttemptRollsBack() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(id, batch, "6");
        reservationWait("writeTimeout", Duration.ofMillis(300));
        var retryEntered = new CountDownLatch(1);
        var retryMayProceed = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        var pending = new AtomicReference<List<Future<?>>>();
        doAnswer(call -> {
            if (attempts.incrementAndGet() == 2) {
                retryEntered.countDown();
                await(retryMayProceed);
            }
            return call.callRealMethod();
        }).when(ledger).releaseAfterCancellation(factory, id);

        try {
            whileHolding(() -> reservationLock.beforeMultiBatchWrite(factory), () -> {
                cancel(id);
                assertThat(runtime.submitted).isNotEmpty();
                pending.set(launchPending());
                await(retryEntered);
                assertThat(batchReserved(batch)).isEqualByComparingTo("6");
                return null;
            });
        } finally {
            retryMayProceed.countDown();
        }

        finish(pending.get());
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(batchReserved(batch)).isZero();
        assertThat(reservedFor(id)).isZero();
        assertThat(asyncFailureCount()).isZero();
        assertThat(runtime.failures).isEmpty();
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

    // ---- reservation warehouses follow shipment warehouses ----

    @Test
    void stockInTheFinishedGoodsWarehouseIsReservedAndNotPlanned() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        assertThat(analysis.analyzeForSalesOrder(factory, id).isFullySatisfied()).isTrue();

        approveAndLink(id);

        assertThat(batchReserved(stock)).isEqualByComparingTo("6");
        assertThat(plans(id)).isEmpty();
    }

    /** Reserved plus planned always equals the demand, whatever part of it is in stock. */
    @ParameterizedTest
    @CsvSource({"0,0,10", "6,6,4", "9.5,9.5,0.5", "10,10,0", "14,10,0"})
    void everyLineReservesWhatIsInStockAndPlansTheRest(String inStock, String reserved, String planned) throws Exception {
        String stock = batchIn("WH-FG", inStock);
        String id = orderOf("10", stockedProduct);

        approveAndLink(id);

        assertThat(batchReserved(stock)).isEqualByComparingTo(reserved);
        assertThat(reservedFor(id)).isEqualByComparingTo(reserved);
        assertThat(planned(id)).isEqualByComparingTo(planned);
        assertThat(plans(id)).hasSize(new BigDecimal(planned).signum());
    }

    @Test
    void theNextOrderCannotTakeThePartAPartlyCoveredOrderReserved() throws Exception {
        String stock = batchIn("WH-FG", "6");
        String first = orderOf("10", stockedProduct);
        approveAndLink(first);
        String second = orderOf("6", stockedProduct);
        approveAndLink(second);

        assertThat(reservedFor(first)).isEqualByComparingTo("6");
        assertThat(planned(first)).isEqualByComparingTo("4");
        assertThat(reservedFor(second)).isZero();
        assertThat(planned(second)).isEqualByComparingTo("6");
        assertThat(batchReserved(stock)).isEqualByComparingTo("6");
    }

    /** Each line alone looks covered; the second one only learns what is left when it reserves. */
    @Test
    void twoLinesOfOneProductReserveAllStockAndPlanTheRest() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String id = orderOf("6", stockedProduct, stockedProduct);

        approveAndLink(id);

        assertThat(batchReserved(stock)).isEqualByComparingTo("10");
        assertThat(reservedFor(id)).isEqualByComparingTo("10");
        assertThat(plans(id)).hasSize(1);
        assertThat(planned(id)).isEqualByComparingTo("2");
        assertThat(analysis.analyzeForSalesOrder(factory, id).getFinishedGoodsLineItems())
                .extracting(line -> line.getShortfallQuantity().intValueExact()).containsExactlyInAnyOrder(0, 2);
    }

    @Test
    void concurrentPartialReservationsNeverExceedStockAndPlanExactlyTheDifference() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String first = orderOf("8", stockedProduct);
        String second = orderOf("8", stockedProduct);
        CountDownLatch reserving = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger holder = new AtomicInteger();
        doAnswer(call -> {
            if (first.equals(call.getArgument(1))) {
                holder.set(backendPid());
                reserving.countDown();
                await(go);
            }
            return call.callRealMethod();
        }).when(ledger).reserve(eq(factory), anyString(), anyString(), any(), any());
        approve(first);
        List<Future<?>> one = launchPending();
        List<Future<?>> two;
        boolean waited;
        try {
            await(reserving);
            approve(second);
            two = launchPending();
            waited = waitForBlockedTransaction(holder.get());
        } finally {
            go.countDown();
        }
        finish(one);
        finish(two);
        drain();

        assertThat(waited).isTrue();
        assertThat(reservedFor(first).add(reservedFor(second))).isEqualByComparingTo("10");
        assertThat(batchReserved(stock)).isEqualByComparingTo("10");
        assertThat(planned(first).add(planned(second))).isEqualByComparingTo("6");
        assertThat(runtime.failures).isEmpty();
    }

    @Test
    void shortageOfAPartlyReservedOrderIsTheRealDifference() throws Exception {
        batchIn("WH-FG", "6");
        String id = orderOf("10", stockedProduct);
        materialShortageForStockedProduct();
        approveAndLink(id);

        assertThat(analysis.analyzeForSalesOrder(factory, id).getFinishedGoodsLineItems())
                .singleElement().satisfies(line -> {
                    assertThat(line.getAvailableQuantity()).isEqualByComparingTo("6");
                    assertThat(line.getShortfallQuantity()).isEqualByComparingTo("4");
                });
        assertThat(jdbc.queryForObject("SELECT reserved_qty FROM sales_order_items WHERE sales_order_id = ?",
                BigDecimal.class, id)).isEqualByComparingTo("6");
    }

    @Test
    void releasingAPartlyReservedOrderGivesAllOfItBack() throws Exception {
        String stock = batchIn("WH-FG", "6");
        String id = orderOf("10", stockedProduct);
        approveAndLink(id);
        String plan = (String) plans(id).getFirst().get("id");

        cancel(id);
        drain();

        verify(planService).cancelProductionPlan(eq(factory), eq(plan), anyString(), eq(userId), eq(id));

        assertThat(batchReserved(stock)).isZero();
        assertThat(reservedFor(id)).isZero();
        assertThat(planned(id)).isEqualByComparingTo("4");
    }

    @Test
    void shippingTheReservedPartLeavesOnlyThePlannedDifferenceOwed() throws Exception {
        String stock = batchIn("WH-FG", "6");
        String id = orderOf("10", stockedProduct);
        approveAndLink(id);

        shipBy("AUTO", unallocated(id, "6"), id, stock, "6");

        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("6");
        assertThat(batchReserved(stock)).isZero();
        assertThat(reservedFor(id)).isZero();
        assertThat(jdbc.queryForObject("SELECT quantity - delivered_quantity FROM sales_order_items "
                + "WHERE sales_order_id = ?", BigDecimal.class, id)).isEqualByComparingTo("4");
        assertThat(planned(id)).isEqualByComparingTo("4");
        assertThat(analysis.analyzeForSalesOrder(factory, id).getFinishedGoodsLineItems()).singleElement()
                .satisfies(line -> assertThat(line.getShortfallQuantity()).isEqualByComparingTo("4"));
    }

    @ParameterizedTest
    @CsvSource({"6,6", "10,10", "20,10"})
    void replayingTheEventDoesNotReserveTwice(String inStock, String reserved) throws Exception {
        String stock = batchIn("WH-FG", inStock);
        String id = orderOf("10", stockedProduct);
        approveAndLink(id);
        int plansBefore = plans(id).size();

        tx().executeWithoutResult(status ->
                events.publishEvent(new SalesOrderFinanceApprovedEvent(this, factory, id, userId)));
        drain();

        assertThat(batchReserved(stock)).isEqualByComparingTo(reserved);
        assertThat(reservedFor(id)).isEqualByComparingTo(reserved);
        assertThat(plans(id)).hasSize(plansBefore);
    }

    @Test
    void stockWhoseUnitCannotBeConvertedIsNotCountedAsReserved() throws Exception {
        String odd = batchIn("WH-FG", "50");
        jdbc.update("UPDATE finished_goods_batches SET unit = '箱' WHERE id = ?", odd);
        String usable = batchIn("WH-FG", "4");
        String id = orderOf("10", stockedProduct);

        approveAndLink(id);

        assertThat(batchReserved(odd)).isZero();
        assertThat(batchReserved(usable)).isEqualByComparingTo("4");
        assertThat(planned(id)).isEqualByComparingTo("6");
    }

    @Test
    void researchWarehouseStockIsNeverReserved() throws Exception {
        String stock = batchIn("WH-RD", "10");
        assertNothingReservable(stock);
    }

    @Test
    void customerOwnedStockInAnyWarehouseIsNotReservedForAnOrdinaryOrder() throws Exception {
        String unassigned = batchIn("WH-FG", "10");
        String assigned = batchIn("WH-FG", "10");
        jdbc.update("UPDATE finished_goods_batches SET ownership = 'CUSTOMER_OWNED', owner_customer_id = ? WHERE id IN (?, ?)",
                customerId, unassigned, assigned);
        jdbc.update("UPDATE finished_goods_batches SET source_sales_order_id = 'ANOTHER-ORDER' WHERE id = ?", assigned);
        assertNothingReservable(unassigned, assigned);
    }

    @ParameterizedTest
    @ValueSource(strings = {"EXPIRED-DATE", "FROZEN", "PENDING_INSPECTION", "DEFECTIVE", "EXPIRED"})
    void unsaleableStockIsNotReserved(String state) throws Exception {
        String stock = batchIn("WH-FG", "10");
        if (state.equals("EXPIRED-DATE")) {
            jdbc.update("UPDATE finished_goods_batches SET expire_date = ? WHERE id = ?",
                    com.cretas.aims.util.InventoryExpiry.today().minusDays(1), stock);
        } else {
            jdbc.update("UPDATE finished_goods_batches SET status = ? WHERE id = ?", state, stock);
        }
        assertNothingReservable(stock);
    }

    @Test
    void stockExpiringTodayIsStillReserved() throws Exception {
        String stock = batchIn("WH-FG", "10");
        jdbc.update("UPDATE finished_goods_batches SET expire_date = ? WHERE id = ?",
                com.cretas.aims.util.InventoryExpiry.today(), stock);
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(id);
        assertThat(batchReserved(stock)).isEqualByComparingTo("6");
    }

    @Test
    void declaredSourceWarehouseDoesNotTakeStockFromAnotherWarehouse() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        jdbc.update("UPDATE sales_order_items SET source_warehouse_code = 'WH-LOG' WHERE sales_order_id = ?", id);

        approveAndLink(id);

        assertThat(batchReserved(stock)).isZero();
        assertThat(plans(id)).hasSize(1);
    }

    @Test
    void eachLineReservesOnlyFromItsOwnDeclaredSource() throws Exception {
        String finished = batchIn("WH-FG", "10");
        String logistics = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct, stockedProduct);
        List<Long> lines = jdbc.queryForList("SELECT id FROM sales_order_items WHERE sales_order_id = ? ORDER BY id",
                Long.class, id);
        jdbc.update("UPDATE sales_order_items SET source_warehouse_code = 'WH-LOG' WHERE id = ?", lines.get(0));
        jdbc.update("UPDATE sales_order_items SET source_warehouse_code = 'WH-FG' WHERE id = ?", lines.get(1));

        approveAndLink(id);

        assertThat(jdbc.queryForList("SELECT finished_goods_batch_id FROM fg_reservation_ledger "
                + "WHERE sales_order_item_id = ?", String.class, lines.get(0).toString())).containsExactly(logistics);
        assertThat(jdbc.queryForList("SELECT finished_goods_batch_id FROM fg_reservation_ledger "
                + "WHERE sales_order_item_id = ?", String.class, lines.get(1).toString())).containsExactly(finished);
        assertThat(plans(id)).isEmpty();
    }

    @Test
    void concurrentOrdersShareBatchesOfTwoWarehousesWithoutOverreserving() throws Exception {
        String finished = batchIn("WH-FG", "7");
        String logistics = batch(InventoryOwnership.COMPANY_OWNED, "5");
        String first = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        String second = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        CountDownLatch reserving = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger holder = new AtomicInteger();
        doAnswer(call -> {
            if (first.equals(call.getArgument(1))) {
                holder.set(backendPid());
                reserving.countDown();
                await(go);
            }
            return call.callRealMethod();
        }).when(ledger).reserve(eq(factory), anyString(), anyString(), any(), any());
        approve(first);
        List<Future<?>> one = launchPending();
        List<Future<?>> two;
        boolean waited;
        try {
            await(reserving);
            approve(second);
            two = launchPending();
            waited = waitForBlockedTransaction(holder.get());
        } finally {
            go.countDown();
        }
        finish(one);
        finish(two);
        drain();

        assertThat(waited).isTrue();
        assertThat(reservedFor(first)).isEqualByComparingTo("6");
        assertThat(reservedFor(second)).isEqualByComparingTo("6");
        assertThat(batchReserved(finished)).isEqualByComparingTo("7");
        assertThat(batchReserved(logistics)).isEqualByComparingTo("5");
        assertThat(plans(first)).isEmpty();
        assertThat(plans(second)).isEmpty();
        assertThat(runtime.failures).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALLOCATED", "RECOMMENDED", "AUTO", "DIRECT"})
    void fullyReservedBatchShipsForItsOwnOrderAndTheReservationEndsAtZero(String path) throws Exception {
        String stock = batchIn("WH-FG", "6");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(id);
        assertThat(batchReserved(stock)).isEqualByComparingTo("6");
        String shipment = unallocated(id, "6");

        shipBy(path, shipment, id, stock, "6");

        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("6");
        assertThat(batchReserved(stock)).isZero();
        assertThat(reservedFor(id)).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"ALLOCATED", "AUTO", "DIRECT"})
    void anotherOrderCannotTakeReservedStock(String path) throws Exception {
        String stock = batchIn("WH-FG", "6");
        String owner = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(owner);
        String other = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String shipment = unallocated(other, "1");

        assertThat(catchThrowable(() -> shipBy(path, shipment, other, stock, "1"))).isNotNull();
        assertThat(allocations.recommendFifo(factory, itemOf(shipment), stockedProduct, BigDecimal.ONE, "kg", null))
                .isEmpty();

        assertThat(batchQuantity(stock, "shipped_quantity")).isZero();
        assertThat(batchReserved(stock)).isEqualByComparingTo("6");
        assertThat(reservedFor(owner)).isEqualByComparingTo("6");
    }

    @Test
    void allocatedShipmentReportsOnlyShortBatchesAndTheirCombinedGap() {
        String order = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String first = batch(InventoryOwnership.COMPANY_OWNED, "1");
        String full = batch(InventoryOwnership.COMPANY_OWNED, "3");
        String last = batch(InventoryOwnership.COMPANY_OWNED, "2");
        jdbc.update("UPDATE finished_goods_batches SET batch_number = 'FG-SHORT-FIRST' WHERE id = ?", first);
        jdbc.update("UPDATE finished_goods_batches SET batch_number = 'FG-FULL' WHERE id = ?", full);
        jdbc.update("UPDATE finished_goods_batches SET batch_number = 'FG-SHORT-LAST' WHERE id = ?", last);
        String shipment = shipment(order, "3", full, first, last);

        assertThatThrownBy(() -> sales.shipDelivery(factory, shipment, userId))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isNull();
                    assertThat(failure.getMessage())
                            .contains(shipmentOrderNumber(order), PRODUCT_NAME, "FG-SHORT-FIRST", "FG-SHORT-LAST", "还差 3 kg")
                            .doesNotContain("FG-FULL");
                });
        for (String batch : List.of(first, full, last)) {
            assertThat(batchQuantity(batch, "shipped_quantity")).isZero();
        }
    }

    @Test
    void allocatedShipmentCanOnlyCreditAndConsumeTheMatchingOrderLine() {
        String stock = batch(InventoryOwnership.COMPANY_OWNED, "8");
        String id = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct, stockedProduct);
        List<Long> lines = jdbc.queryForList("SELECT id FROM sales_order_items WHERE sales_order_id = ? ORDER BY id",
                Long.class, id);
        tx().executeWithoutResult(status -> {
            var batch = em.find(FinishedGoodsBatch.class, stock);
            ledger.reserve(factory, id, lines.get(0).toString(), batch, new BigDecimal("6"));
            ledger.reserve(factory, id, lines.get(1).toString(), batch, new BigDecimal("2"));
        });
        String shipment = shipment(id, "4", stock);
        jdbc.update("UPDATE sales_delivery_items SET sales_order_item_id = ? WHERE delivery_record_id = ?",
                lines.get(1), shipment);
        assertThatThrownBy(() -> sales.shipDelivery(factory, shipment, userId))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isNull();
                    assertThat(failure.getMessage()).contains("可用库存不足", shipmentOrderNumber(id), PRODUCT_NAME,
                            jdbc.queryForObject("SELECT batch_number FROM finished_goods_batches WHERE id = ?",
                                    String.class, stock), "还差 2 kg");
                });
        assertThat(batchQuantity(stock, "shipped_quantity")).isZero();
        assertThat(batchReserved(stock)).isEqualByComparingTo("8");

        jdbc.update("UPDATE sales_delivery_items SET delivered_quantity = 2 WHERE delivery_record_id = ?", shipment);
        jdbc.update("UPDATE sales_delivery_item_batch_allocations SET allocated_qty = 2 WHERE delivery_item_id = ?",
                itemOf(shipment));
        sales.shipDelivery(factory, shipment, userId);
        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("2");
        assertThat(batchReserved(stock)).isEqualByComparingTo("6");
        assertThat(jdbc.queryForList("SELECT sales_order_item_id FROM fg_reservation_ledger "
                + "WHERE sales_order_id = ? AND status = 'ACTIVE'", String.class, id))
                .containsExactly(lines.getFirst().toString());
    }

    @Test
    void explicitWarehouseRecommendationCanShipStockReservedByThisOrder() throws Exception {
        String stock = batch(InventoryOwnership.COMPANY_OWNED, "6");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(id);
        assertThat(batchReserved(stock)).isEqualByComparingTo("6");
        String shipment = unallocated(id, "6");
        jdbc.update("UPDATE sales_delivery_items SET source_warehouse_code = 'WH-LOG' WHERE delivery_record_id = ?",
                shipment);
        String item = itemOf(shipment);

        assertThat(allocations.recommendFifo(factory, item, stockedProduct, new BigDecimal("6"), "kg", "WH-LOG"))
                .singleElement().satisfies(pick -> {
                    assertThat(pick.get("batchId")).isEqualTo(stock);
                    assertThat((BigDecimal) pick.get("recommendedQuantity")).isEqualByComparingTo("6");
                });
        allocate(item, stock, "6");
        sales.shipDelivery(factory, shipment, userId);
        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("6");
        assertThat(batchReserved(stock)).isZero();
        assertThat(reservedFor(id)).isZero();
    }

    @Test
    void savedAllocationReviewCarriesTheBatchProductionDate() {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        LocalDate productionDate = LocalDate.of(2026, 10, 20);
        jdbc.update("UPDATE finished_goods_batches SET production_date = ? WHERE id = ?", productionDate, batch);
        String item = itemOf(shipment(batch, "4"));

        assertThat(allocations.listForReview(factory, item)).singleElement().satisfies(review -> {
            assertThat(review.getFinishedGoodsBatchId()).isEqualTo(batch);
            assertThat(review.getProductionDate()).isEqualTo(productionDate);
        });
    }

    @Test
    void partialShipmentOfAReservedBatchKeepsTheRestShippable() throws Exception {
        String stock = batchIn("WH-FG", "6");
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(id);

        shipBy("ALLOCATED", unallocated(id, "4"), id, stock, "4");
        assertThat(batchReserved(stock)).isEqualByComparingTo("2");
        assertThat(reservedFor(id)).isEqualByComparingTo("2");
        assertThat(jdbc.queryForObject("SELECT status FROM finished_goods_batches WHERE id = ?", String.class, stock))
                .isEqualTo("AVAILABLE");
        shipBy("AUTO", unallocated(id, "2"), id, stock, "2");

        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("6");
        assertThat(batchReserved(stock)).isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM finished_goods_batches WHERE id = ?", String.class, stock))
                .isEqualTo("DEPLETED");
    }

    /** The owner's allocation is already held by its reservation, so it must not be subtracted from free stock twice. */
    @Test
    void anotherOrdersAllocationOfItsOwnReservationDoesNotShrinkFreeStockAgain() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String owner = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(owner);
        allocate(itemOf(unallocated(owner, "6")), stock, "6");
        String other = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String tooMuch = itemOf(unallocated(other, "5"));

        assertThatThrownBy(() -> allocate(tooMuch, stock, "5")).hasMessageContaining("可用库存不足");
        allocate(itemOf(unallocated(other, "4")), stock, "4");
    }

    /** 先发 6、短交结案：没发的 4 当场放回，下一单能整单预留、不排产、发得走。 */
    @Test
    void shortClosingGivesBackWhatWasNotShipped() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String first = orderOf("10", stockedProduct);
        approveAndLink(first);
        shipBy("AUTO", unallocated(first, "6"), first, stock, "6");
        assertThat(reservedFor(first)).isEqualByComparingTo("4");

        shortClose(first);

        assertThat(orderStatus(first)).isEqualTo("SHORT_CLOSED");
        assertThat(batchReserved(stock)).isZero();
        assertThat(reservedFor(first)).isZero();
        String next = orderOf("4", stockedProduct);
        approveAndLink(next);
        assertThat(reservedFor(next)).isEqualByComparingTo("4");
        assertThat(plans(next)).isEmpty();
        shipBy("AUTO", unallocated(next, "4"), next, stock, "4");
        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("10");
    }

    @Test
    void shortClosingRollsBackWhenTheReservationCannotBeReleased() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String id = orderOf("10", stockedProduct);
        approveAndLink(id);
        shipBy("AUTO", unallocated(id, "6"), id, stock, "6");
        doThrow(new IllegalStateException("ledger down")).when(ledger).releaseAllForOrder(factory, id);

        assertThatThrownBy(() -> shortClose(id)).isInstanceOfSatisfying(BusinessException.class,
                failure -> assertThat(failure.getErrorCode()).isEqualTo("RESERVATION_RELEASE_FAILED"));

        assertThat(orderStatus(id)).isEqualTo("PARTIAL_DELIVERED");
        assertThat(reservedFor(id)).isEqualByComparingTo("4");
    }

    @Test
    void anEventReplayedAfterShortClosingReservesAndPlansNothing() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String id = orderOf("10", stockedProduct);
        approveAndLink(id);
        shipBy("AUTO", unallocated(id, "6"), id, stock, "6");
        shortClose(id);

        tx().executeWithoutResult(status ->
                events.publishEvent(new SalesOrderFinanceApprovedEvent(this, factory, id, userId)));
        drain();

        assertThat(batchReserved(stock)).isZero();
        assertThat(reservedFor(id)).isZero();
        assertThat(plans(id)).isEmpty();
    }

    /** A 的差额计划报工产出在车间仓、只带计划号：B 不能预留走，A 整单发得完。 */
    @Test
    void outputOfAnotherOpenOrdersPlanIsNotReservedByALaterOrder() throws Exception {
        String stock = batchIn("WH-FG", "6");
        String first = orderOf("10", stockedProduct);
        approveAndLink(first);
        assertThat(planned(first)).isEqualByComparingTo("4");
        String output = report((String) plans(first).getFirst().get("id"), "4");
        assertThat(jdbc.queryForObject("SELECT w.code || '/' || COALESCE(b.source_sales_order_id, '-') "
                + "FROM finished_goods_batches b JOIN factory_warehouses w ON w.id = b.warehouse_id WHERE b.id = ?",
                String.class, output)).isEqualTo("WH-WKS/-");
        String second = orderOf("4", stockedProduct);
        approveAndLink(second);

        assertThat(reservedFor(second)).isZero();
        assertThat(planned(second)).isEqualByComparingTo("4");
        assertThat(batchReserved(output)).isZero();
        assertThat(analysis.analyzeForSalesOrder(factory, second).getFinishedGoodsLineItems()).singleElement()
                .satisfies(line -> assertThat(line.getShortfallQuantity()).isEqualByComparingTo("4"));
        assertThat(analysis.analyzeForSalesOrder(factory, first).isFullySatisfied()).isTrue();

        shipBy("AUTO", unallocated(first, "10"), first, stock, "10");
        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("6");
        assertThat(batchQuantity(output, "shipped_quantity")).isEqualByComparingTo("4");
        assertThat(orderStatus(first)).isEqualTo("COMPLETED");
    }

    @ParameterizedTest
    @CsvSource({"CANCEL,10", "SHORT_CLOSE,4"})
    void outputOfAnOrderThatEndedIsReservable(String ending, String free) throws Exception {
        String stock = batchIn("WH-FG", "6");
        String first = orderOf("10", stockedProduct);
        approveAndLink(first);
        String output = report((String) plans(first).getFirst().get("id"), "4");
        if (ending.equals("CANCEL")) {
            // 计划还没全做完才能随订单取消（全做完的取消本来就被拦）。
            jdbc.update("UPDATE production_plans SET status = 'IN_PROGRESS' WHERE source_order_id = ?", first);
            cancel(first);
        } else {
            shipBy("ALLOCATED", unallocated(first, "6"), first, stock, "6");
            shortClose(first);
        }
        drain();
        String next = orderOf(free, stockedProduct);
        approveAndLink(next);

        assertThat(reservedFor(next)).isEqualByComparingTo(free);
        assertThat(batchReserved(output)).isEqualByComparingTo("4");
        assertThat(plans(next)).isEmpty();
    }

    /** 上线前的在途订单没有预留，结单入库的批次直接带来源订单。 */
    @Test
    void stockMadeForAnInFlightOrderWithoutReservationsIsNotTaken() throws Exception {
        String old = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String made = batchIn("WH-FG", "6");
        sourceOrder(made, old);
        String later = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(later);

        assertThat(reservedFor(later)).isZero();
        assertThat(planned(later)).isEqualByComparingTo("6");
        assertThat(analysis.analyzeForSalesOrder(factory, old).isFullySatisfied()).isTrue();
        shipBy("AUTO", unallocated(old, "6"), old, made, "6");
        assertThat(batchQuantity(made, "shipped_quantity")).isEqualByComparingTo("6");
    }

    @ParameterizedTest
    @EnumSource(value = SalesOrderStatus.class, names = {"COMPLETED", "CANCELLED", "SHORT_CLOSED"})
    void stockOfAFinishedOrUnknownSourceOrderIsReservable(SalesOrderStatus ended) throws Exception {
        String made = batchIn("WH-FG", "6");
        sourceOrder(made, order(ended, null, stockedProduct));
        String unknown = batchIn("WH-FG", "2");
        sourceOrder(unknown, UUID.randomUUID().toString());
        String own = batchIn("WH-FG", "2");
        String foreign = batchIn("WH-FG", "1");
        String foreignOrder = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String elsewhere = factory + "-B";
        tx().executeWithoutResult(status -> {
            Factory other = new Factory();
            other.setId(elsewhere);
            other.setName(elsewhere);
            em.persist(other);
        });
        jdbc.update("UPDATE sales_orders SET factory_id = ? WHERE id = ?", elsewhere, foreignOrder);
        sourceOrder(foreign, foreignOrder);
        String id = orderOf("11", stockedProduct);
        sourceOrder(own, id);
        approveAndLink(id);

        assertThat(batchReserved(made)).isEqualByComparingTo("6");
        assertThat(batchReserved(unknown)).isEqualByComparingTo("2");
        assertThat(batchReserved(own)).isEqualByComparingTo("2");
        assertThat(batchReserved(foreign)).isEqualByComparingTo("1");
        assertThat(plans(id)).isEmpty();
    }

    /** 合并计划：产出批次只带计划号，计划上列了多张订单，列到的订单都能用，没列到的不能。 */
    @Test
    void outputOfAMergedPlanBelongsToEveryOrderOnThePlan() throws Exception {
        String first = orderOf("6", stockedProduct);
        approveAndLink(first);
        String plan = (String) plans(first).getFirst().get("id");
        String merged = orderOf("2", stockedProduct);
        String outsider = orderOf("2", stockedProduct);
        jdbc.update("UPDATE production_plans SET source_order_ids = jsonb_build_array(?::text, ?::text) WHERE id = ?",
                first, merged, plan);
        String output = report(plan, "8");

        approveAndLink(outsider);
        assertThat(reservedFor(outsider)).isZero();
        approveAndLink(merged);
        assertThat(reservedFor(merged)).isEqualByComparingTo("2");
        assertThat(batchReserved(output)).isEqualByComparingTo("2");
        // 结单入库把主订单写在批次上，计划上的其它订单照样能用。
        sourceOrder(output, first);
        String third = orderOf("2", stockedProduct);
        jdbc.update("UPDATE production_plans SET source_order_ids = source_order_ids || jsonb_build_array(?::text) "
                + "WHERE id = ?", third, plan);
        approveAndLink(third);
        assertThat(reservedFor(third)).isEqualByComparingTo("2");
    }

    /** 调拨拆出的子批不带来源字段，沿调拨行追到来源批次。 */
    @Test
    void transferredOutputKeepsBelongingToItsOrder() throws Exception {
        String first = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(first);
        String output = report((String) plans(first).getFirst().get("id"), "6");
        jdbc.update("UPDATE finished_goods_batches SET shipped_quantity = 6, status = 'DEPLETED' WHERE id = ?", output);
        String child = batchIn("WH-FG", "6");
        transferred(output, child);
        String grandchild = batchIn("WH-LOG", "6");
        transferred(child, grandchild);
        String later = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(later);

        assertThat(reservedFor(later)).isZero();
        assertThat(planned(later)).isEqualByComparingTo("6");
        assertThat(analysis.analyzeForSalesOrder(factory, first).isFullySatisfied()).isTrue();
    }

    /** 别单已分配、已拣货的货，不再预留给后来的订单；发货取消了就不算。 */
    @ParameterizedTest
    @CsvSource({"DRAFT,4,6", "PENDING_WAREHOUSE_CONFIRM,4,6", "PICKED,4,6", "CANCELLED,10,0"})
    void stockAllocatedToAnotherShipmentIsNotReserved(String state, String reserved, String planned) throws Exception {
        String stock = batchIn("WH-FG", "10");
        String picked = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String shipment = unallocated(picked, "6");
        allocate(itemOf(shipment), stock, "6");
        jdbc.update("UPDATE sales_delivery_records SET status = ? WHERE id = ?", state, shipment);
        String later = orderOf("10", stockedProduct);
        approveAndLink(later);

        assertThat(reservedFor(later)).isEqualByComparingTo(reserved);
        assertThat(planned(later)).isEqualByComparingTo(planned);
        assertThat(analysis.analyzeForSalesOrder(factory, later).getFinishedGoodsLineItems()).singleElement()
                .satisfies(line -> assertThat(line.getShortfallQuantity()).isEqualByComparingTo(planned));
        if (state.equals("PICKED")) {
            sales.shipDelivery(factory, shipment, userId);
            assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("6");
        }
    }

    /** 别单的分配被它自己的预留盖住：这部分已经不在可用量里，不再扣第二次。 */
    @Test
    void anAllocationCoveredByItsOwnReservationIsNotSubtractedTwiceWhenReserving() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String owner = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(owner);
        allocate(itemOf(unallocated(owner, "6")), stock, "6");
        String later = orderOf("10", stockedProduct);
        approveAndLink(later);

        assertThat(reservedFor(later)).isEqualByComparingTo("4");
        assertThat(planned(later)).isEqualByComparingTo("6");
    }

    /** 盘亏到 8、预留仍是 10：本单推荐和可发都是 8，不是 6，别的订单仍是 0。 */
    @ParameterizedTest
    @ValueSource(strings = {"ALLOCATED", "RECOMMENDED", "AUTO"})
    void countedDownStockStillShipsToTheOrderThatReservedIt(String path) throws Exception {
        String stock = batchIn("WH-FG", "10");
        String owner = orderOf("10", stockedProduct);
        approveAndLink(owner);
        jdbc.update("UPDATE finished_goods_batches SET produced_quantity = 8 WHERE id = ?", stock);
        String other = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String otherItem = itemOf(unallocated(other, "1"));

        assertThat(allocations.recommendFifo(factory, otherItem, stockedProduct, BigDecimal.ONE, "kg", null)).isEmpty();
        assertThatThrownBy(() -> allocate(otherItem, stock, "1"))
                .isInstanceOfSatisfying(BusinessException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(409);
                    assertThat(failure.getErrorCode()).isNull();
                    assertThat(failure.getMessage()).contains("可用库存不足", shipmentOrderNumber(other), PRODUCT_NAME,
                                    jdbc.queryForObject("SELECT batch_number FROM finished_goods_batches WHERE id = ?",
                                            String.class, stock), "还差 1 kg")
                            .doesNotContain(shipmentOrderNumber(owner));
                });
        shipBy(path, unallocated(owner, "8"), owner, stock, "8");

        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("8");
    }

    /** 历史未入账预留 4 + A 的台账 6：另一张单发走那 4，A 的台账一斤不少。 */
    @Test
    void shippingUnledgeredReservationLeavesAnotherOrdersLedgerAlone() {
        String stock = batchIn("WH-FG", "10");
        String owner = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        reserveFixture(owner, stock, "6");
        jdbc.update("UPDATE finished_goods_batches SET reserved_quantity = 10 WHERE id = ?", stock);
        String other = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);

        shipBy("DIRECT", unallocated(other, "4"), other, stock, "4");

        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("4");
        assertThat(reservedFor(owner)).isEqualByComparingTo("6");
        assertThat(batchReserved(stock)).isEqualByComparingTo("6");
    }

    @ParameterizedTest
    @CsvSource({"10.004,0", "10.005,0.01"})
    void aDifferenceThatWouldBeStoredAsZeroGetsNoPlan(String ordered, String planned) throws Exception {
        batchIn("WH-FG", "10");
        String id = orderOf(ordered, stockedProduct);
        approveAndLink(id);

        assertThat(reservedFor(id)).isEqualByComparingTo("10");
        assertThat(plans(id)).hasSize(new BigDecimal(planned).signum());
        assertThat(planned(id)).isEqualByComparingTo(planned);
    }

    @Test
    void sharedBatchShipsOnlyOwnStockAndReleasesCancelledRemainderAfterCommit() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String first = orderOf("6", stockedProduct);
        String second = orderOf("4", stockedProduct);
        approveAndLink(first);
        approveAndLink(second);
        assertThat(reservedFor(first)).isEqualByComparingTo("6");
        assertThat(reservedFor(second)).isEqualByComparingTo("4");
        shipBy("RECOMMENDED", unallocated(first, "6"), first, stock, "6");
        assertThat(batchReserved(stock)).isEqualByComparingTo("4");
        assertThat(reservedFor(second)).isEqualByComparingTo("4");
        cancel(second);
        assertThat(orderStatus(second)).isEqualTo("CANCELLED");
        assertThat(batchReserved(stock)).isEqualByComparingTo("4");
        drain();
        assertThat(batchReserved(stock)).isZero();
        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("6");
        assertThat(asyncFailureCount()).isZero();
    }

    @Test
    void directShipmentLeavesUnneededCandidatesUnlocked() throws Exception {
        String last = batchIn("WH-FG", "6");
        String owner = orderOf("6", stockedProduct);
        approveAndLink(owner);
        String first = batchIn("WH-FG", "6");
        jdbc.update("UPDATE finished_goods_batches SET expire_date = ? WHERE id = ?",
                com.cretas.aims.util.InventoryExpiry.today().plusDays(1), first);
        String freeOrder = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        // No ledger: stop after the first free batch. With a ledger: skip the earlier free batch.
        assertOnlyBatchLocked(freeOrder, first, last);
        assertOnlyBatchLocked(owner, last, first);
        assertThat(reservedFor(owner)).isEqualByComparingTo("5");
    }

    private void assertOnlyBatchLocked(String orderId, String used, String untouched) {
        String shipment = unallocated(orderId, "1");
        tx().executeWithoutResult(status -> {
            shipBy("DIRECT", shipment, orderId, used, "1");
            var probe = tx();
            probe.setPropagationBehavior(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            probe.executeWithoutResult(other -> assertThat(jdbc.queryForList(
                    "SELECT id FROM finished_goods_batches WHERE id IN (?, ?) FOR UPDATE SKIP LOCKED",
                    String.class, used, untouched)).containsExactly(untouched));
        });
        assertThat(batchQuantity(used, "shipped_quantity")).isEqualByComparingTo("1");
    }

    @Test
    void legacyRepeatedProductCanShipFreeStockWithoutChoosingAnOrderLine() {
        String stock = batchIn("WH-FG", "6");
        String owner = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct, stockedProduct);
        shipBy("DIRECT", unallocated(owner, "3"), owner, stock, "3");
        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("3");
    }

    @SpyBean WarehouseResolver warehouseResolver;

    @Test
    void repairWithoutLedgerDoesNotResolveAReservationWarehouse() {
        String owner = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        Long line = jdbc.queryForObject("SELECT id FROM sales_order_items WHERE sales_order_id = ?", Long.class, owner);
        doThrow(new BusinessException(409, "WAREHOUSE_NOT_CONFIGURED")).when(warehouseResolver).resolveId(factory, "WH-LOG");
        sales.repairMissingSourceWarehouse(factory, owner, line, "WH-LOG");
        assertThat(jdbc.queryForObject("SELECT source_warehouse_code FROM sales_order_items WHERE id = ?",
                String.class, line)).isEqualTo("WH-LOG");
        verify(warehouseResolver, never()).resolveId(factory, "WH-LOG");
    }

    @Test
    void packagingAutoPlanLeavesRemainingQuantityInOrderUnits() throws Exception {
        batchIn("WH-FG", "6");
        String owner = orderOf("4", stockedProduct);
        jdbc.update("UPDATE sales_order_items SET unit = 'case', packaging_unit = 'case', "
                + "packaging_base_unit = 'kg', packaging_factor = 6 WHERE sales_order_id = ?", owner);
        approveAndLink(owner);
        assertThat(reservedFor(owner)).isEqualByComparingTo("6");
        assertThat(planned(owner)).isEqualByComparingTo("18");
        var row = jdbc.queryForMap("SELECT p.source_display_unit, "
                + "i.quantity - coalesce(i.delivered_quantity, 0) - coalesce(p.source_display_quantity, p.planned_quantity) AS remaining "
                + "FROM production_plans p JOIN sales_order_items i ON i.id::text = p.source_order_item_id "
                + "WHERE p.source_order_id = ?", owner);
        assertThat((BigDecimal) row.get("remaining")).isEqualByComparingTo("1");
        assertThat(row.get("source_display_unit")).isEqualTo("case");
    }

    /**
     * B461: the order line is written with the English alias ('case') while its packaging snapshot
     * carries the Chinese code ('箱'). They are one unit per the unit contract, so the plan must still
     * be shown in order units (18 kg = 3 cases). A raw string comparison showed 18 and left -14 to plan.
     */
    @Test
    void packagingAutoPlanTreatsAliasedPackagingUnitAsOrderUnit() throws Exception {
        when(units.areEquivalent(any(), eq("case"), eq("箱"))).thenReturn(true);
        batchIn("WH-FG", "6");
        String owner = orderOf("4", stockedProduct);
        jdbc.update("UPDATE sales_order_items SET unit = 'case', packaging_unit = '箱', "
                + "packaging_base_unit = 'kg', packaging_factor = 6 WHERE sales_order_id = ?", owner);
        approveAndLink(owner);
        var row = jdbc.queryForMap("SELECT p.source_display_unit, p.source_display_quantity, "
                + "i.quantity - coalesce(i.delivered_quantity, 0) - coalesce(p.source_display_quantity, p.planned_quantity) AS remaining "
                + "FROM production_plans p JOIN sales_order_items i ON i.id::text = p.source_order_item_id "
                + "WHERE p.source_order_id = ?", owner);
        assertThat((BigDecimal) row.get("source_display_quantity")).isEqualByComparingTo("3");
        assertThat((BigDecimal) row.get("remaining")).isEqualByComparingTo("1");
        assertThat(row.get("source_display_unit")).isEqualTo("case");
    }

    @Test
    void directShipmentConsumesOwnReservationBeforeFreeStock() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String owner = orderOf("6", stockedProduct);
        approveAndLink(owner);
        shipBy("DIRECT", unallocated(owner, "3"), owner, stock, "3");
        assertThat(batchQuantity(stock, "shipped_quantity")).isEqualByComparingTo("3");
        assertThat(reservedFor(owner)).isEqualByComparingTo("3");
        assertThat(batchReserved(stock)).isEqualByComparingTo("3");
    }

    @Test
    void fifoExcludesOtherDraftButCanRecomputeTheCurrentLine() {
        String stock = batchIn("WH-FG", "10");
        String early = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String current = itemOf(unallocated(early, "6"));
        allocate(current, stock, "6");
        String late = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String other = itemOf(unallocated(late, "6"));
        assertThat(allocations.recommendFifo(factory, current, stockedProduct, BigDecimal.TEN, "kg", null))
                .singleElement().satisfies(pick -> assertThat((BigDecimal) pick.get("availableQuantity"))
                        .isEqualByComparingTo("10"));
        assertThat(allocations.recommendFifo(factory, other, stockedProduct, BigDecimal.TEN, "kg", null))
                .singleElement().satisfies(pick -> assertThat((BigDecimal) pick.get("recommendedQuantity"))
                        .isEqualByComparingTo("4"));
    }

    @Test
    void repairCannotStrandAnActiveReservationInAnotherWarehouse() throws Exception {
        String stock = batchIn("WH-FG", "6");
        String owner = orderOf("6", stockedProduct);
        approveAndLink(owner);
        Long line = jdbc.queryForObject("SELECT id FROM sales_order_items WHERE sales_order_id = ?", Long.class, owner);
        assertThatThrownBy(() -> sales.repairMissingSourceWarehouse(factory, owner, line, "WH-LOG"))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getCode()).isEqualTo(409);
                    assertThat(ex.getErrorCode()).isEqualTo("SOURCE_WAREHOUSE_RESERVATION_CONFLICT");
                });
        assertThat(batchReserved(stock)).isEqualByComparingTo("6");
        sales.repairMissingSourceWarehouse(factory, owner, line, "WH-FG");
    }

    @Test
    void sharedCountLossDoesNotSpendAnotherOrdersReservation() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String first = orderOf("6", stockedProduct);
        String second = orderOf("4", stockedProduct);
        approveAndLink(first);
        approveAndLink(second);
        jdbc.update("UPDATE finished_goods_batches SET produced_quantity = 8 WHERE id = ?", stock);
        String shipment = unallocated(first, "6");
        assertThat(allocations.recommendFifo(factory, itemOf(shipment), stockedProduct, new BigDecimal("6"), "kg", null))
                .singleElement().satisfies(p -> assertThat((BigDecimal) p.get("recommendedQuantity")).isEqualByComparingTo("4"));
        assertThatThrownBy(() -> shipBy("DIRECT", shipment, first, stock, "6"))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo("FG_SHIPMENT_RESERVATION_NOT_ATTRIBUTED"));
        assertThat(batchQuantity(stock, "shipped_quantity")).isZero();
        assertThat(reservedFor(second)).isEqualByComparingTo("4");
    }

    @Autowired com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository reservationBatches;

    @Test
    void transferAcrossFactoriesPreservesOpenSourceOrder() throws Exception {
        String owner = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String parent = batchIn("WH-FG", "6");
        String child = batchIn("WH-FG", "6");
        transferred(parent, child);
        String source = "QA-461-" + UUID.randomUUID().toString().substring(0, 6);
        tx().executeWithoutResult(status -> {
            Factory other = new Factory();
            other.setId(source);
            other.setName(source);
            em.persist(other);
        });
        jdbc.update("UPDATE sales_orders SET factory_id = ? WHERE id = ?", source, owner);
        jdbc.update("UPDATE finished_goods_batches SET factory_id = ?, source_sales_order_id = ? WHERE id = ?",
                source, owner, parent);
        String later = orderOf("6", stockedProduct);
        // A foreign batch id without a matching source factory on the transfer is not lineage.
        assertThat(reservationBatches.findBatchIdsProducedForOtherOpenOrders(List.of(child), later)).isEmpty();
        assertThat(jdbc.update("UPDATE internal_transfers SET source_factory_id = ?, status = 'DRAFT' WHERE id IN "
                + "(SELECT transfer_id FROM internal_transfer_items WHERE target_batch_id = ?)", source, child)).isOne();
        assertThat(reservationBatches.findBatchIdsProducedForOtherOpenOrders(List.of(child), later)).isEmpty();
        jdbc.update("UPDATE internal_transfers SET status = 'CONFIRMED' WHERE id IN "
                + "(SELECT transfer_id FROM internal_transfer_items WHERE target_batch_id = ?)", child);
        assertThat(reservationBatches.findBatchIdsProducedForOtherOpenOrders(List.of(child), later))
                .containsExactly(child);
        approveAndLink(later);
        assertThat(batchReserved(child)).isZero();
        assertThat(planned(later)).isEqualByComparingTo("6");
    }

    @Test
    void fifoReportsUnknownHoldAndOnlyRecommendsKnownStock() {
        String stock = batchIn("WH-FG", "10");
        String first = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String item = itemOf(unallocated(first, "6"));
        allocate(item, stock, "6");
        jdbc.update("UPDATE sales_delivery_item_batch_allocations SET unit = 'unknown' WHERE delivery_item_id = ?", item);
        String later = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String other = itemOf(unallocated(later, "4"));
        var warning = allocations.recommendFifo(factory, other, stockedProduct, BigDecimal.TEN, "kg", null);
        assertThat(warning).singleElement().satisfies(row -> {
            assertThat(row).containsOnlyKeys("skippedHolds");
            assertThat((List<?>) row.get("skippedHolds")).singleElement().satisfies(detail -> {
                assertThat(((Map<?, ?>) detail).get("batchId")).isEqualTo(stock);
                assertThat(((Map<?, ?>) detail).get("code")).isEqualTo("FG_ALLOCATION_UNKNOWN");
            });
        });
        String safe = batchIn("WH-FG", "2");
        assertThat(allocations.recommendFifo(factory, other, stockedProduct, BigDecimal.TEN, "kg", null))
                .singleElement().satisfies(row -> {
                    assertThat(row).containsEntry("batchId", safe).containsKey("skippedHolds");
                    assertThat((BigDecimal) row.get("recommendedQuantity")).isEqualByComparingTo("2");
                });
        assertThatThrownBy(() -> allocate(other, stock, "4")).isInstanceOfSatisfying(BusinessException.class,
                ex -> assertThat(ex.getErrorCode()).isEqualTo("ACTIVE_BATCH_ALLOCATION_UNIT_UNRESOLVED"));
        assertThatThrownBy(() -> allocations.heldByOtherOrders(List.of(reservationBatches.findById(stock).orElseThrow()), later))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo("FG_ALLOCATION_UNKNOWN"));
    }

    @Test
    void unresolvedDraftDoesNotTurnIntoAnInventedShortfall() throws Exception {
        String stock = batchIn("WH-FG", "10");
        String first = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String item = itemOf(unallocated(first, "6"));
        allocate(item, stock, "6");
        assertThat(jdbc.update("UPDATE sales_delivery_item_batch_allocations SET unit = 'unknown' "
                + "WHERE delivery_item_id = ?", item)).isOne();
        String later = orderOf("4", stockedProduct);
        approve(later);
        drain();
        assertThat(batchReserved(stock)).isZero();
        assertThat(plans(later)).isEmpty();
        assertThat(failedMethods()).anyMatch(method -> method.contains("SupplyChainOrchestrator"));
        String number = jdbc.queryForObject("SELECT batch_number FROM finished_goods_batches WHERE id = ?",
                String.class, stock);
        assertThat(jdbc.queryForList("SELECT exception_message FROM async_task_failures WHERE factory_id = ? "
                + "AND method_signature LIKE '%SupplyChainOrchestrator%'", String.class, factory))
                .anyMatch(message -> message.contains(number));
    }

    @Test
    void groupWarehouseAccountsForDraftFromAnotherFactory() {
        String stock = batchIn("WH-LOG", "10");
        String first = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String item = itemOf(unallocated(first, "6"));
        allocate(item, stock, "6");
        String later = order(SalesOrderStatus.FINANCE_APPROVED, null, stockedProduct);
        String other = "OTHER-" + factory;
        tx().executeWithoutResult(status -> {
            Factory target = new Factory();
            target.setId(other);
            target.setName(other);
            em.persist(target);
            em.flush();
            jdbc.update("UPDATE sales_orders SET factory_id = ? WHERE id = ?", other, later);
            assertThat(allocations.heldByOtherOrders(List.of(em.find(FinishedGoodsBatch.class, stock)), later)
                    .get(stock)).isEqualByComparingTo("6");
        });
    }

    @Test
    void transferLookupHasLeadingTargetBatchIndex() throws Exception {
        var migration = new org.springframework.core.io.ClassPathResource(
                "db/flyway/V20261215_6761__internal_transfer_target_batch_index.sql");
        String sql = migration.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        tx().executeWithoutResult(status -> {
            jdbc.execute("DROP INDEX IF EXISTS idx_iti_target_batch");
            jdbc.execute(sql);
            jdbc.execute(sql);
            assertThat(jdbc.queryForObject("SHOW lock_timeout", String.class)).isEqualTo("3s");
        });
        assertThat(jdbc.queryForList("SELECT indexdef FROM pg_indexes WHERE schemaname = current_schema() "
                + "AND tablename = 'internal_transfer_items'", String.class))
                .anyMatch(def -> def.contains("(target_batch_id)"));
    }

    private void shortClose(String id) {
        var request = new com.cretas.aims.dto.inventory.CloseShortShipmentRequest();
        request.setReasonCode(
                com.cretas.aims.dto.inventory.CloseShortShipmentRequest.ReasonCode.CUSTOMER_WAIVED_REMAINDER);
        sales.closeShortShipment(factory, id, request, userId);
    }

    /** The real work-report completion: output lands in the workshop warehouse and carries only the plan id. */
    private String report(String planId, String quantity) {
        batchIn("WH-WKS", "0");
        tx().executeWithoutResult(status -> {
            ProductionBatch batch = new ProductionBatch();
            batch.setFactoryId(factory);
            batch.setBatchNumber("PB-" + UUID.randomUUID());
            batch.setProductTypeId(stockedProduct);
            batch.setProductName(PRODUCT_NAME);
            batch.setProductionPlanId(planId);
            batch.setQuantity(new BigDecimal(quantity));
            batch.setActualQuantity(new BigDecimal(quantity));
            batch.setGoodQuantity(new BigDecimal(quantity));
            batch.setUnit("kg");
            batch.setStatus(ProductionBatchStatus.COMPLETED);
            em.persist(batch);
            events.publishEvent(new BatchCompletedEvent(this, batch));
        });
        return jdbc.queryForObject("SELECT id FROM finished_goods_batches WHERE production_plan_id = ?", String.class, planId);
    }

    private void sourceOrder(String batchId, String orderId) {
        jdbc.update("UPDATE finished_goods_batches SET source_sales_order_id = ? WHERE id = ?", orderId, batchId);
    }

    private void transferred(String from, String to) {
        tx().executeWithoutResult(status -> {
            var transfer = new com.cretas.aims.entity.inventory.InternalTransfer();
            transfer.setTransferNumber("TRF-" + UUID.randomUUID().toString().substring(0, 12));
            transfer.setTransferType(com.cretas.aims.entity.enums.TransferType.WAREHOUSE_TO_WAREHOUSE);
            transfer.setSourceFactoryId(factory);
            transfer.setTargetFactoryId(factory);
            transfer.setTransferDate(LocalDate.now());
            transfer.setRequestedBy(userId);
            em.persist(transfer);
            var item = new com.cretas.aims.entity.inventory.InternalTransferItem();
            item.setTransferId(transfer.getId());
            item.setItemType(com.cretas.aims.entity.enums.TransferItemType.FINISHED_GOODS);
            item.setProductTypeId(stockedProduct);
            item.setQuantity(new BigDecimal("6"));
            item.setUnit("kg");
            item.setSourceBatchId(from);
            item.setTargetBatchId(to);
            em.persist(item);
        });
    }

    @Autowired com.cretas.aims.service.sales.SalesDeliveryBatchAllocationService allocations;

    private void assertNothingReservable(String... stock) throws Exception {
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        approveAndLink(id);
        for (String batch : stock) {
            assertThat(batchReserved(batch)).isZero();
        }
        assertThat(plans(id)).singleElement().satisfies(plan ->
                assertThat((BigDecimal) plan.get("planned_quantity")).isEqualByComparingTo("6"));
    }

    private String orderOf(String quantityEach, String... products) {
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, products);
        jdbc.update("UPDATE sales_order_items SET quantity = ? WHERE sales_order_id = ?",
                new BigDecimal(quantityEach), id);
        return id;
    }

    private BigDecimal planned(String orderId) {
        return plans(orderId).stream().map(plan -> (BigDecimal) plan.get("planned_quantity"))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private void approveAndLink(String id) throws Exception {
        approve(id);
        drain();
        assertThat(runtime.failures).isEmpty();
    }

    private String batchIn(String warehouseCode, String quantity) {
        String id = batch(InventoryOwnership.COMPANY_OWNED, quantity);
        List<String> existing = jdbc.queryForList(
                "SELECT id FROM factory_warehouses WHERE factory_id = ? AND code = ?", String.class, factory, warehouseCode);
        String warehouse = !existing.isEmpty() ? existing.getFirst() : tx().execute(status -> {
            FactoryWarehouse created = new FactoryWarehouse();
            created.setFactoryId(factory);
            created.setCode(warehouseCode);
            created.setName(warehouseCode);
            created.setType(FactoryWarehouse.WarehouseType.FINISHED);
            created.setIsActive(true);
            em.persist(created);
            return created.getId();
        });
        jdbc.update("UPDATE finished_goods_batches SET warehouse_id = ? WHERE id = ?", warehouse, id);
        return id;
    }

    /** A shipment of the order without batch allocations. */
    private String unallocated(String orderId, String quantity) {
        String record = shipment(orderId, "0", new String[0]);
        jdbc.update("UPDATE sales_delivery_records SET delivery_number = ? WHERE id = ?",
                "SHIP-" + UUID.randomUUID().toString().substring(0, 12), record);
        jdbc.update("UPDATE sales_delivery_items SET delivered_quantity = ? WHERE delivery_record_id = ?",
                new BigDecimal(quantity), record);
        return record;
    }

    private String itemOf(String shipment) {
        return jdbc.queryForObject("SELECT id::text FROM sales_delivery_items WHERE delivery_record_id = ?",
                String.class, shipment);
    }

    private void allocate(String item, String batchId, String quantity) {
        var allocation = new com.cretas.aims.dto.sales.BatchAllocationDTO();
        allocation.setFinishedGoodsBatchId(batchId);
        allocation.setAllocatedQty(new BigDecimal(quantity));
        allocations.allocateBatches(factory, item, List.of(allocation));
    }

    private void shipBy(String path, String shipment, String orderId, String batchId, String quantity) {
        if (path.equals("DIRECT")) {
            // The FEFO fallback runs only for lines without allocation rows; shipDelivery now allocates first.
            tx().executeWithoutResult(status -> {
                Object target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(sales);
                var line = em.find(SalesDeliveryItem.class, Long.valueOf(itemOf(shipment)));
                ReflectionTestUtils.invokeMethod(target, "deductFinishedGoodsInventory", factory, orderId, line, userId);
            });
            return;
        }
        if (path.equals("ALLOCATED")) {
            allocate(itemOf(shipment), batchId, quantity);
        } else if (path.equals("RECOMMENDED")) {
            var picks = allocations.recommendFifo(factory, itemOf(shipment), stockedProduct,
                    new BigDecimal(quantity), "kg", null);
            assertThat(picks).singleElement().satisfies(pick -> {
                assertThat(pick.get("batchId")).isEqualTo(batchId);
                assertThat((BigDecimal) pick.get("recommendedQuantity")).isEqualByComparingTo(quantity);
            });
            allocate(itemOf(shipment), batchId, quantity);
        }
        sales.shipDelivery(factory, shipment, userId);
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
        when(bom.reportPickableAvailability(eq(factory), eq(List.of(requirement)))).thenReturn(materials);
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
