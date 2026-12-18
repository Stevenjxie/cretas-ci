package com.cretas.aims.integration;

import com.cretas.aims.controller.ProductionPlanController;
import com.cretas.aims.dto.production.CreateProductionPlanRequest;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.inventory.impl.ApprovedSalesOrderCancellation;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.production.SecondaryPlanFeedService;
import com.cretas.aims.service.production.SettlementSemiStockingService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.service.wip.impl.WipInventoryServiceImpl;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B188 真 PostgreSQL + 真 Hibernate + 真事务: 复制计划 / 改计划要等销售单行锁, 锁后看库里的真值。
 *
 * <ul>
 *   <li>别人拿着销售单行锁 (取消订单就是这样) ⇒ 改计划、复制计划都要等到对方提交;</li>
 *   <li>改计划连<b>原来挂着的</b>那张单也要锁 (改挂到别的单时, 旧单的取消不能和它交错);</li>
 *   <li>等锁期间订单被取消 ⇒ 复制被拦、新挂上去被拦, 一行都不写;</li>
 *   <li>等锁期间取消订单把本计划连带取消 ⇒ 改计划锁后重读计划, 409, 不把「已取消」盖回「待处理」;</li>
 *   <li>改计划先拿到锁 ⇒ 取消订单等它提交, 之后连带取消看得见改过的计划;</li>
 *   <li>别厂的销售单挂不上来。</li>
 * </ul>
 * Mockito 照不出等锁和持久化上下文里的旧对象, 所以要真库。开关同 {@link ApprovedSalesOrderCancelPostgresContractTest}。
 */
@SpringBootTest(classes = PlanCopyUpdateSalesOrderLockPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-init-sql=SET statement_timeout TO 25000"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PlanCopyUpdateSalesOrderLockPostgresContractTest {

    private static final String F = "B188-PG";
    private static final String OTHER_F = "B188-PG-OTHER";
    private static final Long BOSS = 188L;
    private static final String PRODUCT_ID = "B188-PG-FG-1";
    private static final String SCHEMA = "b188_lock_" + UUID.randomUUID().toString().replace("-", "");
    /** 「对方还没提交, 这边必须还在等」的观察窗。 */
    private static final long BLOCKED_WINDOW_MS = 700;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class, ProductionPlanServiceImpl.class,
            ProductionPlanMapper.class, WipInventoryServiceImpl.class,
            SecondaryPlanFeedService.class, SettlementSemiStockingService.class,
            com.cretas.aims.service.scheduling.impl.SchedulingPlanCrudServiceImpl.class,
            com.cretas.aims.service.scheduling.SchedulingResourceWriteLock.class,
            com.cretas.aims.service.scheduling.CancelledPlanScheduleCascade.class,
            com.cretas.aims.service.scheduling.CancelledPlanScheduleCascadeAspect.class,
            com.cretas.aims.service.scheduling.impl.LineScheduleServiceImpl.class,
            ApprovedSalesOrderCancellation.class})
    @org.springframework.context.annotation.EnableAspectJAutoProxy
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws SQLException {
        try (var connection = schemaConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
        }
        registry.add("spring.datasource.hikari.schema", () -> SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
        registry.add("spring.datasource.url", PlanCopyUpdateSalesOrderLockPostgresContractTest::safeUrl);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    private static String safeUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static Connection schemaConnection() throws SQLException {
        return DriverManager.getConnection(safeUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
    }

    @AfterAll
    static void dropOwnedSchema() throws SQLException {
        try (var connection = schemaConnection();
             var listTables = connection.prepareStatement(
                     "SELECT quote_ident(tablename) FROM pg_tables WHERE schemaname = ?");
             var drop = connection.createStatement()) {
            listTables.setString(1, SCHEMA);
            try (var tables = listTables.executeQuery()) {
                // Autocommit releases each table's locks before the next drop.
                while (tables.next()) {
                    drop.execute("DROP TABLE IF EXISTS " + SCHEMA + "." + tables.getString(1) + " CASCADE");
                }
            }
            drop.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }

    // 真 mapper (上面 @Import): updateEntity 的整行写回正是「旧对象盖掉已取消」要验的路径
    @MockBean com.cretas.aims.service.production.CompletionInspectionGuard completionInspectionGuard;
    @MockBean SchedulingService schedulingService;
    @MockBean ExcelUtil excelUtil;
    @MockBean InventoryLowStockEventPublisher lowStockEvents;
    @MockBean ProductFamilyResolver familyResolver;
    @MockBean UnitContractService unitContractService;
    @MockBean IntermediateOwnershipGuard ownershipGuard;
    @MockBean com.cretas.aims.service.workprocess.WorkProcessTaskService workProcessTaskService;
    @MockBean com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope processSecretLlmCostScope;
    @MockBean com.cretas.aims.service.finance.ProductionCostConsistency productionCostConsistency;
    @MockBean com.cretas.aims.service.finance.ReturnedCostSynchronizationService returnedCostSynchronizationService;
    @MockBean com.cretas.aims.service.NotificationService notificationService;
    @MockBean com.cretas.aims.service.PushNotificationService pushNotificationService;
    @MockBean com.cretas.aims.service.scheduling.core.WorkerAssignmentService workerAssignmentService;
    @MockBean com.cretas.aims.service.scheduling.core.SchedulingAIService schedulingAIService;
    @MockBean FactoryDisciplinePolicy disciplinePolicy;
    @MockBean PermissionService permissionService;
    @MockBean BusinessRowScope businessRowScope;
    @MockBean com.cretas.aims.service.shortage.ShortageCaseActionService shortageCaseActionService;
    @Autowired UserRepository userRepository;

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ProductionPlanService planService;
    @Autowired ApprovedSalesOrderCancellation cancellation;
    @Autowired SalesOrderRepository salesOrders;
    @Autowired ProductionPlanRepository plans;
    @Autowired ProductTypeRepository productTypes;

    private TransactionTemplate tx;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(SCHEMA);
        jdbc.execute("DO $$ DECLARE r record; BEGIN "
                + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = '" + SCHEMA + "'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
        ProductType product = new ProductType();
        product.setId(PRODUCT_ID);
        product.setFactoryId(F);
        product.setCode("FG-1");
        product.setName("B188 成品");
        product.setUnit("袋");
        productTypes.saveAndFlush(product);
        when(disciplinePolicy.cancelApprovedSalesOrderAllowed(F)).thenReturn(true);
        when(businessRowScope.creatorIds(F)).thenReturn(List.of(BOSS));
        jdbc.update("INSERT INTO users (id, factory_id, username, password_hash, is_active, created_at, updated_at) "
                + "VALUES (?, ?, 'b188_pg_boss', 'unused', true, now(), now()) ON CONFLICT (id) DO NOTHING", BOSS, F);
        assertThat(userRepository.findByIdAndFactoryId(BOSS, F)).as("boss row visible to the real repository").isPresent();
        when(permissionService.hasPermission(any(User.class), eq(PermissionService.SALES_ORDER_CANCEL_APPROVED_PERMISSION)))
                .thenReturn(true);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        // A test that fails before signaling release must interrupt the holder so its transaction rolls back.
        pool.shutdownNow();
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS))
                .as("all worker transactions ended before the next test").isTrue();
        productTypes.deleteById(PRODUCT_ID);
    }

    // ---------- 夹具 ----------

    private String order(String factoryId, SalesOrderStatus status) {
        String id = "SO-" + UUID.randomUUID().toString().substring(0, 8);
        tx.executeWithoutResult(s -> {
            SalesOrder o = new SalesOrder();
            o.setId(id);
            o.setFactoryId(factoryId);
            o.setOrderNumber("B188-" + id);
            o.setCustomerId("C-1");
            o.setOrderDate(LocalDate.now());
            o.setStatus(status);
            o.setCreatedBy(BOSS);
            salesOrders.save(o);
        });
        return id;
    }

    private String plan(PlanSourceType sourceType, String soId) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return tx.execute(s -> {
            ProductionPlan p = new ProductionPlan();
            p.setId("PLAN-" + suffix);
            p.setFactoryId(F);
            p.setPlanNumber("B188-PP-" + suffix);
            p.setProductTypeId(PRODUCT_ID);
            p.setPlannedQuantity(new BigDecimal("100"));
            p.setPlannedUnit("袋");
            p.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
            p.setStatus(ProductionPlanStatus.PENDING);
            p.setCreatedBy(BOSS);
            p.setPlanSourceType("NORMAL");
            p.setSourceType(sourceType);
            p.setSourceOrderId(soId);
            p.setSourceOrderIds(soId == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(List.of(soId)));
            p.setCustomerId(soId == null ? null : "C-1");
            if (soId == null) {
                p.setOutputOwnership(InventoryOwnership.COMPANY_OWNED);
            }
            p.setIsLocked(false);
            return plans.save(p).getId();
        });
    }

    /** 新数据形状的已过财审销售单: 给定客户, 普通销售 + 工厂供料 (产出归公司)。 */
    private String contractOrder(String customerId) {
        String id = order(F, SalesOrderStatus.FINANCE_APPROVED);
        tx.executeWithoutResult(s -> {
            SalesOrder o = salesOrders.findById(id).orElseThrow();
            o.setCustomerId(customerId);
            o.setProcessingMode(SalesProcessingMode.STANDARD_SALE);
            o.setMaterialSupplyMode(MaterialSupplyMode.FACTORY_SUPPLIED);
            salesOrders.save(o);
        });
        return id;
    }

    /** 由 {@link #contractOrder} ("C-1") 那样的订单新建出来的客户订单计划: 快照 = C-1 / 普通销售 / 工厂供料 / 产出归公司。 */
    private String contractPlan(String soId) {
        String id = plan(PlanSourceType.CUSTOMER_ORDER, soId);
        tx.executeWithoutResult(s -> {
            ProductionPlan p = plans.findById(id).orElseThrow();
            p.setProcessingMode(SalesProcessingMode.STANDARD_SALE);
            p.setMaterialSupplyMode(MaterialSupplyMode.FACTORY_SUPPLIED);
            p.setOutputOwnership(InventoryOwnership.COMPANY_OWNED);
            plans.save(p);
        });
        return id;
    }

    private CreateProductionPlanRequest mergeUpdate(String primarySo, String extraSo) {
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setSourceType(PlanSourceType.CUSTOMER_ORDER);
        request.setSourceOrderId(primarySo);
        request.setSourceOrderIds(List.of(primarySo, extraSo));
        request.setPlannedQuantity(new BigDecimal("150"));
        return request;
    }

    private String planOrderIds(String id) {
        return jdbc.queryForObject("select source_order_ids::text from production_plans where id = ?",
                String.class, id);
    }

    private CreateProductionPlanRequest manualUpdate(String quantity) {
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setSourceType(PlanSourceType.MANUAL);
        request.setPlannedQuantity(new BigDecimal(quantity));
        return request;
    }

    private String planStatus(String id) {
        return jdbc.queryForObject("select status from production_plans where id = ?", String.class, id);
    }

    private BigDecimal planQuantity(String id) {
        return jdbc.queryForObject("select planned_quantity from production_plans where id = ?", BigDecimal.class, id);
    }

    private String planPrimaryOrder(String id) {
        return jdbc.queryForObject("select source_order_id from production_plans where id = ?", String.class, id);
    }

    private String orderStatus(String id) {
        return jdbc.queryForObject("select status from sales_orders where id = ?", String.class, id);
    }

    private long plansInFactory() {
        return jdbc.queryForObject("select count(*) from production_plans where factory_id = ?", Long.class, F);
    }

    /** 另一个事务: 拿销售单行锁 (取消 / 建发货单 / 收款用的同一把), 可选改状态, 握住直到 release。 */
    private Future<?> holdOrderLock(String soId, String newStatus) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        Future<?> holder = pool.submit(() -> tx.executeWithoutResult(s -> {
            jdbc.queryForObject("select id from sales_orders where id = ? for update", String.class, soId);
            if (newStatus != null) {
                jdbc.update("update sales_orders set status = ? where id = ?", newStatus, soId);
            }
            locked.countDown();
            awaitRelease();
        }));
        assertThat(locked.await(10, TimeUnit.SECONDS)).as("对方拿到了销售单行锁").isTrue();
        return holder;
    }

    private void awaitRelease() {
        try {
            if (!release.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("release latch timeout");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** 跑在另一条线程上; 业务异常当作结果返回, 让断言能看到它。 */
    private Future<Object> async(Callable<Object> work) {
        return pool.submit(() -> {
            try {
                return work.call();
            } catch (RuntimeException e) {
                return e;
            }
        });
    }

    private void assertStillBlocked(Future<?> waiter, String why) throws Exception {
        Thread.sleep(BLOCKED_WINDOW_MS);
        assertThat(waiter.isDone()).as(why).isFalse();
    }

    // ---------- 复制 ----------

    @Test
    void copyWaitsForTheOrderLockAndIsRefusedOnceTheCancellationCommits() throws Exception {
        String so = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String source = plan(PlanSourceType.CUSTOMER_ORDER, so);
        long before = plansInFactory();

        Future<?> canceller = holdOrderLock(so, "CANCELLED");
        Future<Object> copier = async(() -> planService.copyProductionPlan(F, source, BOSS));
        assertStillBlocked(copier, "取消还没提交: 复制必须在等销售单行锁, 不能照着旧状态先复制出来");

        release.countDown();
        canceller.get(10, TimeUnit.SECONDS);
        Object result = copier.get(20, TimeUnit.SECONDS);

        assertThat(result).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_SOURCE_ORDER_NOT_LIVE"));
        assertThat(orderStatus(so)).isEqualTo("CANCELLED");
        assertThat(plansInFactory()).as("没有多出一张挂在已取消订单上的计划").isEqualTo(before);
    }

    // ---------- 修改 ----------

    @Test
    void updateWaitsForTheLockOfTheOrderThePlanAlreadyHangsOn() throws Exception {
        // 请求换单时，仍要等旧单的锁，锁后按当前计划的快照拒绝。
        String oldSo = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String newSo = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String plan = plan(PlanSourceType.MANUAL, oldSo);
        CreateProductionPlanRequest request = manualUpdate("150");
        request.setSourceOrderId(newSo);
        request.setSourceOrderIds(List.of(newSo));

        Future<?> holder = holdOrderLock(oldSo, null);
        Future<Object> updater = async(() -> planService.updateProductionPlan(F, plan, request));
        assertStillBlocked(updater, "旧单的行锁还被别人拿着: 改挂必须等");
        assertThat(planPrimaryOrder(plan)).as("等锁期间没有先落库").isEqualTo(oldSo);

        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        Object result = updater.get(20, TimeUnit.SECONDS);

        assertThat(result).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_OWNERSHIP_SNAPSHOT_LOCKED"));
        assertThat(planPrimaryOrder(plan)).isEqualTo(oldSo);
        assertThat(planQuantity(plan)).isEqualByComparingTo("100");
    }

    @Test
    void updateIsRefusedWhenTheOrderItWantsToAttachIsCancelledWhileItWaits() throws Exception {
        String keptSo = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String addedSo = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String plan = plan(PlanSourceType.MANUAL, keptSo);
        CreateProductionPlanRequest request = manualUpdate("150");
        request.setSourceOrderIds(List.of(keptSo, addedSo));

        Future<?> canceller = holdOrderLock(addedSo, "CANCELLED");
        Future<Object> updater = async(() -> planService.updateProductionPlan(F, plan, request));
        assertStillBlocked(updater, "要挂上去的单正被别人锁着取消: 改计划必须等");

        release.countDown();
        canceller.get(10, TimeUnit.SECONDS);
        Object result = updater.get(20, TimeUnit.SECONDS);

        assertThat(result).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_SOURCE_ORDER_NOT_LIVE"));
        assertThat(planQuantity(plan)).as("被拦之后计划一个字段都没动").isEqualByComparingTo("100");
        assertThat(jdbc.queryForObject("select source_order_ids::text from production_plans where id = ?",
                String.class, plan)).doesNotContain(addedSo);
    }

    @Test
    void updateRereadsThePlanAfterTheLocksAndNeverResurrectsAPlanTheOrderCancellationJustCancelled() throws Exception {
        String so = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String plan = plan(PlanSourceType.CUSTOMER_ORDER, so);

        // 真的「财务批准后取消」: 锁销售单 → 连带取消本计划 → 订单置已取消, 握住不提交
        CountDownLatch cancelled = new CountDownLatch(1);
        Future<?> canceller = pool.submit(() -> tx.executeWithoutResult(s -> {
            salesOrders.findById(so).orElseThrow();
            ApprovedSalesOrderCancellation.Outcome o = cancellation.cancelDownstream(F, so, "客户撤单", BOSS);
            o.lockedOrder().setStatus(SalesOrderStatus.CANCELLED);
            salesOrders.saveAndFlush(o.lockedOrder());
            cancelled.countDown();
            awaitRelease();
        }));
        assertThat(cancelled.await(15, TimeUnit.SECONDS)).as("取消已做完, 只差提交").isTrue();

        // 改计划此刻读到的还是「待处理」(取消未提交), 然后去等锁
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setPlannedQuantity(new BigDecimal("150"));
        Future<Object> updater = async(() -> planService.updateProductionPlan(F, plan, request));
        assertStillBlocked(updater, "取消还没提交: 改计划必须在等");

        release.countDown();
        canceller.get(10, TimeUnit.SECONDS);
        Object result = updater.get(20, TimeUnit.SECONDS);

        assertThat(result).as("锁后重读: 计划已被取消, 不能再改")
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getMessage()).contains("待处理"));
        assertThat(orderStatus(so)).isEqualTo("CANCELLED");
        assertThat(planStatus(plan)).as("旧对象整行写回不能把已取消盖回待处理").isEqualTo("CANCELLED");
        assertThat(planQuantity(plan)).isEqualByComparingTo("100");
    }

    @Test
    void anUpdateThatHoldsTheLocksMakesTheOrderCancellationWaitAndThenSeeTheUpdatedPlan() throws Exception {
        String so = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String plan = plan(PlanSourceType.CUSTOMER_ORDER, so);

        // 改计划在外层事务里做完, 握住不提交 (锁随事务)
        CountDownLatch updated = new CountDownLatch(1);
        Future<?> updater = pool.submit(() -> tx.executeWithoutResult(s -> {
            CreateProductionPlanRequest request = new CreateProductionPlanRequest();
            request.setNotes("B188 改过备注");
            planService.updateProductionPlan(F, plan, request);
            updated.countDown();
            awaitRelease();
        }));
        assertThat(updated.await(15, TimeUnit.SECONDS)).as("改计划已做完, 只差提交").isTrue();

        Future<Object> canceller = async(() -> tx.execute(s -> {
            salesOrders.findById(so).orElseThrow();
            ApprovedSalesOrderCancellation.Outcome o = cancellation.cancelDownstream(F, so, "客户撤单", BOSS);
            o.lockedOrder().setStatus(SalesOrderStatus.CANCELLED);
            salesOrders.save(o.lockedOrder());
            return o;
        }));
        assertStillBlocked(canceller, "改计划还没提交: 取消订单必须在等销售单行锁");
        assertThat(orderStatus(so)).isEqualTo("FINANCE_APPROVED");

        release.countDown();
        updater.get(10, TimeUnit.SECONDS);
        Object result = canceller.get(20, TimeUnit.SECONDS);

        assertThat(result).isInstanceOf(ApprovedSalesOrderCancellation.Outcome.class);
        assertThat(orderStatus(so)).isEqualTo("CANCELLED");
        assertThat(planStatus(plan)).as("取消随后看得见这张计划并连带取消").isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("select notes from production_plans where id = ?", String.class, plan))
                .as("改计划的提交没有被取消的整行写回盖掉").contains("B188 改过备注");
    }

    /** 与 AI 工具 PlanUpdateTool.buildUpdateRequest 同形: 只带数量, 从不设置 sourceType。 */
    @Test
    void anUpdateThatNeverSendsSourceTypeKeepsTheCustomerOrderSourceSoTheOrderCancellationStillCancelsThePlan() {
        String so = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String plan = plan(PlanSourceType.CUSTOMER_ORDER, so);
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setProductTypeId(PRODUCT_ID);
        request.setPlannedQuantity(new BigDecimal("150"));

        planService.updateProductionPlan(F, plan, request);

        assertThat(planQuantity(plan)).isEqualByComparingTo("150");
        PlanSourceType storedSource = tx.execute(s -> plans.findById(plan).orElseThrow().getSourceType());
        assertThat(storedSource)
                .as("没给 sourceType 的修改不能把客户订单计划写成手工计划").isEqualTo(PlanSourceType.CUSTOMER_ORDER);
        assertThat(planPrimaryOrder(plan)).isEqualTo(so);

        ApprovedSalesOrderCancellation.Outcome outcome = tx.execute(s -> {
            salesOrders.findById(so).orElseThrow();
            ApprovedSalesOrderCancellation.Outcome o = cancellation.cancelDownstream(F, so, "客户撤单", BOSS);
            o.lockedOrder().setStatus(SalesOrderStatus.CANCELLED);
            salesOrders.save(o.lockedOrder());
            return o;
        });

        assertThat(outcome.manualPlansLeft()).as("不能被当成手工计划留下").isEmpty();
        assertThat(orderStatus(so)).isEqualTo("CANCELLED");
        assertThat(planStatus(plan)).isEqualTo("CANCELLED");
    }

    @Test
    void anOrderThatHasNotPassedFinanceApprovalCannotBeMergedInByAnUpdate() {
        String ownSo = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String pendingSo = order(F, SalesOrderStatus.PENDING_FINANCE_REVIEW);
        String plan = plan(PlanSourceType.MANUAL, ownSo);
        CreateProductionPlanRequest request = manualUpdate("150");
        request.setSourceOrderIds(List.of(ownSo, pendingSo));

        Object result;
        try {
            result = planService.updateProductionPlan(F, plan, request);
        } catch (BusinessException e) {
            result = e;
        }

        assertThat(result).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getMessage()).contains("未通过财务审核"));
        assertThat(planQuantity(plan)).isEqualByComparingTo("100");
        assertThat(jdbc.queryForObject("select source_order_ids::text from production_plans where id = ?",
                String.class, plan)).doesNotContain(pendingSo);
    }

    @Test
    void anApprovedOrderOfTheSameCustomerAndContractIsMergedInByAnUpdate() {
        // 阳性对照 (真库里读回来的计划快照 + 真 mapper): 同客户同合同的已审订单并得进来
        String ownSo = contractOrder("C-1");
        String addedSo = contractOrder("C-1");
        String plan = contractPlan(ownSo);

        planService.updateProductionPlan(F, plan, mergeUpdate(ownSo, addedSo));

        assertThat(planQuantity(plan)).isEqualByComparingTo("150");
        assertThat(planOrderIds(plan)).contains(ownSo).contains(addedSo);
    }

    @Test
    void anOrderOfAnotherCustomerCannotBeMergedInByAnUpdate() {
        // 与上一条只差客户
        String ownSo = contractOrder("C-1");
        String otherCustomerSo = contractOrder("C-OTHER");
        String plan = contractPlan(ownSo);
        CreateProductionPlanRequest request = mergeUpdate(ownSo, otherCustomerSo);

        Object result;
        try {
            result = planService.updateProductionPlan(F, plan, request);
        } catch (BusinessException e) {
            result = e;
        }

        assertThat(result).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("MERGED_SALES_OWNERSHIP_CONTRACT_MISMATCH"));
        assertThat(planQuantity(plan)).isEqualByComparingTo("100");
        assertThat(planOrderIds(plan)).doesNotContain(otherCustomerSo);
    }

    @ParameterizedTest
    @CsvSource({"C-OTHER, STANDARD_SALE", "C-1, TOLL_PROCESSING"})
    void replacingOnlyThePrimaryOrderCannotChangeOwnershipAfterOutput(String customerId, SalesProcessingMode mode) {
        String originalOrder = contractOrder("C-1");
        String replacementOrder = contractOrder(customerId);
        tx.executeWithoutResult(status ->
                salesOrders.findById(replacementOrder).orElseThrow().setProcessingMode(mode));
        String plan = contractPlan(originalOrder);
        jdbc.update("update production_plans set actual_quantity = 1 where id = ?", plan);
        CreateProductionPlanRequest request = replacePrimaryOrder(replacementOrder);

        assertThatThrownBy(() -> planService.updateProductionPlan(F, plan, request))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_OWNERSHIP_SNAPSHOT_LOCKED"));

        assertThat(planPrimaryOrder(plan)).isEqualTo(originalOrder);
        assertThat(planQuantity(plan)).isEqualByComparingTo("100");
    }

    @Test
    void replacingThePrimaryOrderIsLockedEvenForTheSameCustomerAndContract() {
        String originalOrder = contractOrder("C-1");
        String replacementOrder = contractOrder("C-1");
        String plan = contractPlan(originalOrder);
        assertThatThrownBy(() -> planService.updateProductionPlan(F, plan, replacePrimaryOrder(replacementOrder)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_OWNERSHIP_SNAPSHOT_LOCKED"));
        assertThat(planPrimaryOrder(plan)).isEqualTo(originalOrder);
        assertThat(planQuantity(plan)).isEqualByComparingTo("100");
    }

    @Test
    void unusedLinkedPlanPreservesAllFourOwnershipFieldsWhenAnotherCustomerIsRequested() {
        String originalOrder = contractOrder("C-1");
        String replacementOrder = contractOrder("C-OTHER");
        tx.executeWithoutResult(status -> {
            SalesOrder order = salesOrders.findById(replacementOrder).orElseThrow();
            order.setProcessingMode(SalesProcessingMode.TOLL_PROCESSING);
            order.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        });
        String plan = contractPlan(originalOrder);

        assertThatThrownBy(() -> planService.updateProductionPlan(F, plan, replacePrimaryOrder(replacementOrder)))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_OWNERSHIP_SNAPSHOT_LOCKED"));

        assertThat(jdbc.queryForMap("""
                select source_order_id, customer_id, processing_mode, material_supply_mode, output_ownership
                from production_plans where id = ?
                """, plan))
                .containsEntry("source_order_id", originalOrder)
                .containsEntry("customer_id", "C-1")
                .containsEntry("processing_mode", "STANDARD_SALE")
                .containsEntry("material_supply_mode", "FACTORY_SUPPLIED")
                .containsEntry("output_ownership", "COMPANY_OWNED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"unused", "started", "bound"})
    void linkedTollPlanCannotBecomeManualThroughPut(String state) throws Exception {
        String plan = tollPlan();
        if ("started".equals(state)) {
            assertThat(jdbc.update("update production_plans set status = 'IN_PROGRESS', start_time = now() where id = ?",
                    plan)).isEqualTo(1);
        }
        if ("bound".equals(state)) {
            String batch = "B659-" + plan;
            assertThat(jdbc.update("""
                    insert into material_batches (id, factory_id, batch_number, inbound_date, warehouse_id, version,
                        receipt_quantity, quantity_unit, used_quantity, reserved_quantity, status, ownership, created_by,
                        created_at, updated_at)
                    values (?, ?, ?, current_date, 'W-B659', 0, 1, 'kg', 0, 1, 'AVAILABLE', 'CUSTOMER_OWNED', ?, now(), now())
                    """, batch, F, batch, BOSS)).isEqualTo(1);
            assertThat(jdbc.update("""
                    insert into production_plan_batch_usages (id, production_plan_id, material_batch_id, planned_quantity,
                        created_at, updated_at)
                    values (?, ?, ?, 1, now(), now())
                    """, batch, plan, batch)).isEqualTo(1);
        }
        assertPutLocked(plan, ", \"sourceType\": \"MANUAL\"");
    }

    @ParameterizedTest
    @EnumSource(value = PlanSourceType.class, names = {"MANUAL", "SAFETY_STOCK"})
    void anExistingStockPlanCannotTakeAnotherCustomersTollOrderThroughPut(PlanSourceType source) throws Exception {
        String plan = plan(source, null);
        String order = tollOrder("C-OTHER");
        assertPutLocked(plan, ", \"sourceType\": \"CUSTOMER_ORDER\", \"sourceOrderId\": \"" + order + "\"");
        assertPutLocked(plan, ", \"sourceOrderId\": \"" + order + "\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"customerId\": null",
            "\"processingMode\": \"STANDARD_SALE\"",
            "\"materialSupplyMode\": \"FACTORY_SUPPLIED\"",
            "\"outputOwnership\": \"COMPANY_OWNED\""
    })
    void eachMismatchedSnapshotFieldIsRejectedThroughPut(String field) throws Exception {
        assertPutLocked(tollPlan(), ", " + field);
    }

    @Test
    void ordinaryPutUpdatesDateQuantityAndNotesWhileKeepingTheLinkedSnapshot() throws Exception {
        String plan = tollPlan();
        String order = planPrimaryOrder(plan);

        putPlan(plan, ", \"notes\": \"排产日期调整\"")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceOrderId").value(order));

        ProductionPlan persisted = plans.findById(plan).orElseThrow();
        assertThat(persisted.getPlannedDate()).isEqualTo(LocalDate.of(2026, 12, 16));
        assertThat(persisted.getPlannedQuantity()).isEqualByComparingTo("150");
        assertThat(persisted.getNotes()).isEqualTo("排产日期调整");
        assertThat(persisted.getSourceType()).isEqualTo(PlanSourceType.CUSTOMER_ORDER);
        assertThat(persisted.getSourceOrderId()).isEqualTo(order);
        assertThat(persisted.getSourceOrderIds()).containsExactly(order);
        assertThat(persisted.getCustomerId()).isEqualTo("C-1");
        assertThat(persisted.getProcessingMode()).isEqualTo(SalesProcessingMode.TOLL_PROCESSING);
        assertThat(persisted.getMaterialSupplyMode()).isEqualTo(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        assertThat(persisted.getOutputOwnership()).isEqualTo(InventoryOwnership.CUSTOMER_OWNED);
    }

    @Test
    void webEditWithEmptyLegacyOrderListPreservesPrimaryOrderAndOwnership() throws Exception {
        String plan = tollPlan();
        String order = planPrimaryOrder(plan);
        assertThat(jdbc.update("update production_plans set source_order_ids = null where id = ?", plan))
                .isEqualTo(1);

        putPlan(plan, """
                , "notes": "网页排产调整", "sourceType": "CUSTOMER_ORDER", "sourceOrderId": "%s",
                  "sourceOrderIds": [], "sourceOrderItemId": null
                """.formatted(order))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceOrderId").value(order))
                .andExpect(jsonPath("$.data.sourceOrderIds").isEmpty());

        ProductionPlan persisted = plans.findById(plan).orElseThrow();
        assertThat(persisted.getPlannedDate()).isEqualTo(LocalDate.of(2026, 12, 16));
        assertThat(persisted.getPlannedQuantity()).isEqualByComparingTo("150");
        assertThat(persisted.getNotes()).isEqualTo("网页排产调整");
        assertThat(persisted.getSourceType()).isEqualTo(PlanSourceType.CUSTOMER_ORDER);
        assertThat(persisted.getSourceOrderId()).isEqualTo(order);
        assertThat(persisted.getSourceOrderIds()).isNull();
        assertThat(persisted.getSourceOrderItemId()).isNull();
        assertThat(persisted.getCustomerId()).isEqualTo("C-1");
        assertThat(persisted.getProcessingMode()).isEqualTo(SalesProcessingMode.TOLL_PROCESSING);
        assertThat(persisted.getMaterialSupplyMode()).isEqualTo(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        assertThat(persisted.getOutputOwnership()).isEqualTo(InventoryOwnership.CUSTOMER_OWNED);
    }

    @ParameterizedTest
    @EnumSource(value = PlanSourceType.class, names = {"CUSTOMER_ORDER", "SAFETY_STOCK"})
    void webAdminPutEchoesSourceWithoutChangingLinksOrOwnership(PlanSourceType source) throws Exception {
        boolean linked = source == PlanSourceType.CUSTOMER_ORDER;
        String id = linked ? tollPlan() : plan(source, null);
        String itemId = linked ? UUID.randomUUID().toString() : null;
        tx.executeWithoutResult(s -> {
            ProductionPlan p = plans.findById(id).orElseThrow();
            p.setSourceOrderIds(new java.util.ArrayList<>());
            p.setSourceOrderItemId(itemId);
            p.setPriority(5);
        });
        ProductionPlan before = plans.findById(id).orElseThrow();
        if (linked) {
            assertThat(before.getSourceOrderId()).isNotBlank();
        } else {
            assertThat(before.getSourceOrderId()).isNull();
        }
        assertThat(before.getSourceOrderIds()).isEmpty();
        assertThat(before.getSourceOrderItemId()).isEqualTo(itemId);

        // plans/list.vue 普通编辑保留空数组，两个单值 ID 为空时序列化会省略该键。
        String links = linked ? """
                , "sourceOrderId": "%s", "sourceOrderItemId": "%s"
                """.formatted(before.getSourceOrderId(), itemId) : "";
        putPlan(id, """
                , "expectedCompletionDate": "2026-12-18", "priority": 5,
                  "estimatedMaterialCost": null, "estimatedLaborCost": null,
                  "estimatedEquipmentCost": null, "estimatedOtherCost": null,
                  "notes": "网页修改排产", "planType": "FROM_INVENTORY", "estimatedWorkers": 3,
                  "sourceType": "%s", "sourceOrderIds": []%s,
                  "aiConfidence": null, "isMixedBatch": false, "relatedOrders": [], "skipProcessReporting": false
                """.formatted(source.name(), links))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceType").value(source.name()))
                .andExpect(jsonPath("$.data.sourceOrderIds").isEmpty());

        ProductionPlan after = plans.findById(id).orElseThrow();
        assertThat(after.getPlannedDate()).isEqualTo(LocalDate.of(2026, 12, 16));
        assertThat(after.getPlannedQuantity()).isEqualByComparingTo("150");
        assertThat(after.getNotes()).isEqualTo("网页修改排产");
        assertThat(after.getSourceType()).isEqualTo(source);
        assertThat(after.getSourceOrderId()).isEqualTo(before.getSourceOrderId());
        assertThat(after.getSourceOrderIds()).isEmpty();
        assertThat(after.getSourceOrderItemId()).isEqualTo(itemId);
        assertThat(after.getCustomerId()).isEqualTo(before.getCustomerId());
        assertThat(after.getProcessingMode()).isEqualTo(before.getProcessingMode());
        assertThat(after.getMaterialSupplyMode()).isEqualTo(before.getMaterialSupplyMode());
        assertThat(after.getOutputOwnership()).isEqualTo(before.getOutputOwnership());
    }

    private String tollOrder(String customer) {
        String order = contractOrder(customer);
        tx.executeWithoutResult(status -> {
            SalesOrder persisted = salesOrders.findById(order).orElseThrow();
            persisted.setProcessingMode(SalesProcessingMode.TOLL_PROCESSING);
            persisted.setMaterialSupplyMode(MaterialSupplyMode.CUSTOMER_SUPPLIED);
        });
        return order;
    }

    private String tollPlan() {
        String plan = contractPlan(tollOrder("C-1"));
        assertThat(jdbc.update("""
                update production_plans set processing_mode = 'TOLL_PROCESSING',
                    material_supply_mode = 'CUSTOMER_SUPPLIED', output_ownership = 'CUSTOMER_OWNED'
                where id = ?
                """, plan)).isEqualTo(1);
        return plan;
    }

    private ResultActions putPlan(String plan, String additionalFields) throws Exception {
        var controller = new ProductionPlanController(planService, null, plans, null, null, null,
                salesOrders, null, null, null, null, null);
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build()
                .perform(put("/api/mobile/{factoryId}/production-plans/{planId}", F, plan)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"productTypeId":"%s","plannedQuantity":150,"plannedDate":"2026-12-16"%s}
                                """.formatted(PRODUCT_ID, additionalFields)));
    }

    private void assertPutLocked(String plan, String additionalFields) throws Exception {
        String snapshotSql = "select to_jsonb(p)::text from production_plans p where id = ?";
        String before = jdbc.queryForObject(snapshotSql, String.class, plan);
        assertThat(before).isNotBlank();
        putPlan(plan, additionalFields)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("PLAN_OWNERSHIP_SNAPSHOT_LOCKED"))
                .andExpect(jsonPath("$.message").value("不能变更该计划的销售订单来源或归属。"))
                .andExpect(jsonPath("$.actionHint").value("请取消本计划后按新来源重新创建生产计划。"));
        assertThat(jdbc.queryForObject(snapshotSql, String.class, plan)).isEqualTo(before);
    }

    private CreateProductionPlanRequest replacePrimaryOrder(String orderId) {
        CreateProductionPlanRequest request = manualUpdate("150");
        request.setSourceType(PlanSourceType.CUSTOMER_ORDER);
        request.setSourceOrderId(orderId);
        request.setSourceOrderIds(List.of(orderId));
        return request;
    }

    @Test
    void anotherFactorysOrderCannotBeAttachedAndItsRowIsNeverLocked() throws Exception {
        String ownSo = order(F, SalesOrderStatus.FINANCE_APPROVED);
        String foreignSo = order(OTHER_F, SalesOrderStatus.FINANCE_APPROVED);
        String plan = plan(PlanSourceType.MANUAL, ownSo);
        CreateProductionPlanRequest request = manualUpdate("150");
        request.setSourceOrderIds(List.of(ownSo, foreignSo));

        // 别厂那张单的行锁被别人拿着: 本厂的改计划既不该等它, 也不该挂上它
        Future<?> holder = holdOrderLock(foreignSo, null);
        Object result = async(() -> planService.updateProductionPlan(F, plan, request)).get(10, TimeUnit.SECONDS);
        release.countDown();
        holder.get(10, TimeUnit.SECONDS);

        assertThat(result).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.getErrorCode()).isEqualTo("PLAN_SOURCE_ORDER_NOT_LIVE"));
        assertThat(planQuantity(plan)).isEqualByComparingTo("100");
        assertThat(jdbc.queryForObject("select source_order_ids::text from production_plans where id = ?",
                String.class, plan)).doesNotContain(foreignSo);
    }
}
