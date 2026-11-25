package com.cretas.aims.integration;

import com.cretas.aims.dto.orchestration.MaterialCheckResult;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.service.BatchConsumptionService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.QualityInspectionService;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.inventory.SalesOrderSuppliedMaterialRequirementService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.impl.ApprovedSalesOrderCancellation;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.notification.NotificationService;
import com.cretas.aims.service.orchestration.BomExpansionService;
import com.cretas.aims.service.orchestration.InventoryMatchingService;
import com.cretas.aims.service.orchestration.ProcurementSuggestionService;
import com.cretas.aims.service.orchestration.SupplyChainOrchestrator;
import com.cretas.aims.service.product.ProductPackagingSpecService;
import com.cretas.aims.service.sales.OperationalQuoteOrderGuard;
import com.cretas.aims.service.sales.SellableLineDomainResolver;
import com.cretas.aims.service.scheduling.CancelledPlanScheduleCascade;
import com.cretas.aims.service.shortage.DeliveryRiskCaseStore;
import com.cretas.aims.service.shortage.SalesOrderShortageReportListener;
import com.cretas.aims.service.shortage.ShortageAnalysisService;
import com.cretas.aims.service.shortage.ShortageCaseActionService;
import com.cretas.aims.service.shortage.ShortageCaseListener;
import com.cretas.aims.service.shortage.ShortageCaseService;
import com.cretas.aims.service.shortage.dto.ShortageReport;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Runs real approval, event dispatch, order locks, reservation and PP-AUTO with independent PG transactions. */
@SpringBootTest(classes = SalesOrderFinanceLinkagePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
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
            ShortageCaseService.class, CancelledPlanScheduleCascade.class})
    static class Runtime implements AsyncConfigurer {
        final BlockingQueue<Runnable> submitted = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> failures = new LinkedBlockingQueue<>();

        @Override
        public Executor getAsyncExecutor() {
            return submitted::add;
        }

        @Override
        public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
            return (failure, method, parameters) -> failures.add(failure);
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
    @MockBean ProcurementSuggestionService procurement;
    @MockBean QualityInspectionService quality;
    @MockBean BatchConsumptionService consumption;
    @MockBean NotificationService notifications;
    @MockBean ShortageAnalysisService analysis;
    @MockBean ShortageCaseActionService caseActions;
    @MockBean DeliveryRiskCaseStore riskCases;
    @MockBean UnitContractService units;
    @SpyBean FgReservationLedgerService ledger;

    @Autowired Runtime runtime;
    @Autowired SalesService sales;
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
        });
        when(discipline.cancelApprovedSalesOrderAllowed(factory)).thenReturn(true);
        when(permissions.hasPermission(any(User.class), eq(PermissionService.SALES_ORDER_CANCEL_APPROVED_PERMISSION)))
                .thenReturn(true);
        MaterialCheckResult materials = new MaterialCheckResult();
        materials.setAllSatisfied(true);
        when(bom.expandBOM(eq(factory), anyString(), any())).thenReturn(List.of());
        when(bom.checkPickableAvailability(eq(factory), any())).thenReturn(materials);
        when(analysis.analyzeForSalesOrder(eq(factory), anyString())).thenAnswer(call -> {
            String orderId = call.getArgument(1);
            analyzedStatuses.add(orderStatus(orderId));
            return ShortageReport.builder().factoryId(factory).salesOrderId(orderId).fullySatisfied(true)
                    .finishedGoodsLineItems(new ArrayList<>()).totalRequired(new ArrayList<>())
                    .materialShortages(new ArrayList<>()).summary("test").build();
        });
    }

    @AfterEach
    void stopWorkers() throws InterruptedException {
        workers.shutdownNow();
        assertThat(workers.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS)).isTrue();
        runtime.submitted.clear();
        runtime.failures.clear();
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
        String id = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, missingProduct);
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
        Map<String, Object> plan = assertAutoPlan(id, false);
        verify(planService).cancelProductionPlan(eq(factory), eq((String) plan.get("id")), anyString(), eq(userId), eq(id));
    }

    @Test
    void twoConcurrentApprovalsCannotOverreserveTheSameBatch() throws Exception {
        String batch = batch(InventoryOwnership.COMPANY_OWNED, "10");
        String first = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        String second = order(SalesOrderStatus.PENDING_FINANCE_REVIEW, null, stockedProduct);
        CountDownLatch bothSawTheBatch = new CountDownLatch(2);
        doAnswer(call -> {
            bothSawTheBatch.countDown();
            await(bothSawTheBatch);
            return call.callRealMethod();
        }).when(ledger).reserve(eq(factory), anyString(), anyString(), any(), any());
        CountDownLatch start = new CountDownLatch(1);
        Future<?> approval1 = workers.submit(() -> { await(start); approve(first); });
        Future<?> approval2 = workers.submit(() -> { await(start); approve(second); });
        start.countDown();
        finish(approval1);
        finish(approval2);
        finish(launchPending());
        assertThat(orderStatus(first)).isEqualTo("FINANCE_APPROVED");
        assertThat(orderStatus(second)).isEqualTo("FINANCE_APPROVED");
        assertThat(bothSawTheBatch.getCount()).as("both transactions attempted the same batch").isZero();
        assertThat(reservedFor(first).add(reservedFor(second))).isEqualByComparingTo("6");
        assertThat(batchReserved(batch)).isEqualByComparingTo("6");
        assertThat(runtime.failures).hasSize(1).allSatisfy(failure ->
                assertThat(failure).isInstanceOf(org.springframework.orm.ObjectOptimisticLockingFailureException.class));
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
        return tx().execute(transaction -> {
            FinishedGoodsBatch batch = new FinishedGoodsBatch();
            batch.setFactoryId(factory);
            batch.setBatchNumber("FG-" + UUID.randomUUID());
            batch.setProductTypeId(stockedProduct);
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

    private void approve(String id) {
        assertThat(sales.financeApproveOrder(factory, id, "财审", userId).getStatus())
                .isEqualTo(SalesOrderStatus.FINANCE_APPROVED);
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
        return jdbc.queryForObject("SELECT reserved_quantity FROM finished_goods_batches WHERE id = ?", BigDecimal.class, id);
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
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS - 2);
        do {
            if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_stat_activity "
                    + "WHERE application_name = ? AND wait_event_type = 'Lock' AND ? = ANY (pg_blocking_pids(pid)))",
                    Boolean.class, SCHEMA, blockerPid))) {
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
