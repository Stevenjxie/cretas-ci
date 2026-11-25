package com.cretas.aims.service.impl;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.InsertSlot;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionLine;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalChainConfig.DecisionType;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowEdge;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.ProductionPlanType;
import com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.InsertSlotRepository;
import com.cretas.aims.repository.DecisionAuditLogRepository;
import com.cretas.aims.service.scheduling.PendingForceInsertSlotRelease;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.workflow.ApprovalHistoryRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.scheduling.SchedulingResourceWriteLock;
import com.cretas.aims.service.scheduling.UrgentInsertScheduleService;
import com.cretas.aims.service.scheduling.WorkerShiftAvailabilityCheck;
import com.cretas.aims.service.workflow.FactorySelfApprovalGate;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.cretas.aims.service.workflow.impl.WorkflowEngineServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 1551-11: 强制插单画布审批在真实 PostgreSQL 上并发处理。
 *
 * <p>真实的: 画布引擎 ({@link WorkflowEngineServiceImpl}, 实例 + 审批记录两张表, 带乐观锁版本),
 * 计划 / 时段 / 工厂 / 用户仓库, 工厂行锁 ({@link SchedulingResourceWriteLock})、事务提交。
 * 桩: 画布定义读取 (固定一张单节点画布)、排程引擎 (只计数「排入了几次」, 并在事务里停 300ms 让对手真的撞上)。
 *
 * <p>守的性质: 两个审批人同时点 (批准 + 批准、批准 + 驳回), 结局只有一个且计划、时段、实例三者一致 ——
 * 不会插入两次, 不会「实例驳回了但计划插进去了」或反过来。
 * 没有 {@code CRETAS_WORKFLOW_PG_URL} 时整类跳过, 由 CI 的 postgres-reversal-concurrency 作业执行。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories("com.cretas.aims.repository")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_URL", matches = ".+")
class UrgentInsertForceInsertCanvasPostgresContractTest {

    private static final String APPROVAL_NODE = "pm_approval";

    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ProductionPlanRepository plans;
    @Autowired InsertSlotRepository slots;
    @Autowired UserRepository users;
    @Autowired FactoryRepository factories;
    @Autowired ApprovalWorkflowInstanceRepository instances;
    @Autowired ApprovalHistoryRepository histories;
    @Autowired JdbcTemplate jdbc;
    @Autowired DecisionAuditLogRepository audits;

    private String factory;
    private String product;
    private String line;
    private Long submitter;
    private Long approverA;
    private Long approverB;
    private LocalDate day;
    private ApprovalWorkflow canvas;
    private WorkflowEngineService engine;
    private UrgentInsertServiceImpl service;
    private ProductionPlanServiceImpl productionPlans;
    private SchedulingResourceWriteLock factoryLock;
    private final AtomicInteger scheduleApplies = new AtomicInteger();

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        String url = System.getenv("CRETAS_WORKFLOW_PG_URL");
        if (url == null || !url.matches("jdbc:postgresql://(127\\.0\\.0\\.1|localhost):[0-9]+/[a-zA-Z0-9_]*test(?:\\?.*)?")) {
            throw new IllegalArgumentException("Only owned loopback *_test PostgreSQL is allowed");
        }
        registry.add("spring.datasource.url", () -> url + (url.contains("?") ? "&" : "?") + "stringtype=unspecified");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
    }

    private <T> T tx(java.util.function.Supplier<T> action) {
        return new TransactionTemplate(transactions).execute(status -> action.get());
    }

    private Long persistUser(String role) {
        User u = new User();
        u.setFactoryId(factory);
        u.setUsername("fi-" + UUID.randomUUID());
        u.setFullName(role);
        u.setPasswordHash("unused-test-fixture");
        u.setRoleCode(role);
        em.persist(u);
        em.flush();
        return u.getId();
    }

    @BeforeEach
    void committedFixture() throws Exception {
        factory = "FI-" + UUID.randomUUID().toString().substring(0, 8);
        product = UUID.randomUUID().toString();
        line = UUID.randomUUID().toString();
        day = LocalDate.now().plusDays(3);
        tx(() -> {
            Factory f = new Factory();
            f.setId(factory);
            f.setName(factory);
            em.persist(f);
            submitter = persistUser("production_manager");
            approverA = persistUser("production_manager");
            approverB = persistUser("production_manager");
            ProductType p = new ProductType();
            p.setId(product);
            p.setFactoryId(factory);
            p.setCode(product);
            p.setName("force insert output");
            p.setUnit("kg");
            em.persist(p);
            ProductionLine l = new ProductionLine();
            l.setId(line);
            l.setFactoryId(factory);
            l.setName("force insert line");
            em.persist(l);
            return null;
        });

        ObjectMapper om = new ObjectMapper();
        Map<String, Object> nodeConfig = new HashMap<>();
        nodeConfig.put("approverRoles", List.of("production_manager"));
        List<ApprovalWorkflowNode> nodes = List.of(
                ApprovalWorkflowNode.builder().id("start").type("start").build(),
                ApprovalWorkflowNode.builder().id(APPROVAL_NODE).type("approval").config(nodeConfig).build(),
                ApprovalWorkflowNode.builder().id("approved").type("end").config(Map.of("outcome", "APPROVED")).build(),
                ApprovalWorkflowNode.builder().id("rejected").type("end").config(Map.of("outcome", "REJECTED")).build());
        List<ApprovalWorkflowEdge> edges = List.of(
                ApprovalWorkflowEdge.builder().id("e1").source("start").target(APPROVAL_NODE).build(),
                ApprovalWorkflowEdge.builder().id("e2").source(APPROVAL_NODE).target("approved")
                        .condition("#decision == 'APPROVE'").build(),
                ApprovalWorkflowEdge.builder().id("e3").source(APPROVAL_NODE).target("rejected")
                        .condition("#decision == 'REJECT'").priority(1).build());
        canvas = ApprovalWorkflow.builder()
                .id(UUID.randomUUID().toString()).factoryId(factory).decisionType(DecisionType.FORCE_INSERT)
                .name("强制插单 PG 并发").nodesJson(om.writeValueAsString(nodes)).edgesJson(om.writeValueAsString(edges))
                .startNodeId("start").version(1).publishStatus("published").enabled(true).build();
        ApprovalWorkflowService definitions = new ApprovalWorkflowServiceImpl(null, om) {
            @Override
            public Optional<ApprovalWorkflow> getByIdForUpdate(String factoryId, String id) {
                return Optional.of(canvas);
            }

            @Override
            public Optional<ApprovalWorkflow> getActiveByDecisionType(String factoryId, DecisionType type) {
                return Optional.of(canvas);
            }

            @Override
            public Optional<ApprovalWorkflow> getById(String factoryId, String id) {
                return Optional.of(canvas);
            }
        };
        engine = new WorkflowEngineServiceImpl(instances, histories, definitions,
                new com.cretas.aims.service.workflow.SandboxedSpelEvaluator(), null);
        // 生产上由 Spring 注入的同一份登记表 (FORCE_INSERT → moduleCode 的映射只在这里)
        com.cretas.aims.service.workflow.DecisionTypeMetadataRegistry registry =
                new com.cretas.aims.service.workflow.DecisionTypeMetadataRegistry();
        registry.init();
        org.springframework.test.util.ReflectionTestUtils.setField(engine, "decisionTypeMetadataRegistry", registry);

        UrgentInsertScheduleService scheduler = mock(UrgentInsertScheduleService.class);
        when(scheduler.apply(any(), any(), any(), any(), any())).thenAnswer(inv -> {
            scheduleApplies.incrementAndGet();
            Thread.sleep(300);   // 持锁停一会儿, 让并发的另一次审批真的排在锁后面
            return UrgentInsertTestSupport.okProposal();
        });
        WorkerShiftAvailabilityCheck workers = mock(WorkerShiftAvailabilityCheck.class);
        when(workers.check(anyString(), any(), any(), anyInt()))
                .thenReturn(new WorkerShiftAvailabilityCheck.Result(true, 0, 0, Set.of(), "ok"));
        factoryLock = new SchedulingResourceWriteLock(factories);
        var slotRelease = new PendingForceInsertSlotRelease(
                factoryLock, plans, slots, audits, om);
        service = UrgentInsertTestSupport.construct(UrgentInsertServiceImpl.class, Map.ofEntries(
                Map.entry(InsertSlotRepository.class, slots),
                Map.entry(ProductionPlanRepository.class, plans),
                Map.entry(UserRepository.class, users),
                Map.entry(SchedulingResourceWriteLock.class, factoryLock),
                Map.entry(PendingForceInsertSlotRelease.class, slotRelease),
                Map.entry(com.cretas.aims.service.DecisionAuditService.class, new DecisionAuditServiceImpl(audits, om)),
                Map.entry(WorkflowEngineService.class, engine),
                Map.entry(FactorySelfApprovalGate.class, new FactorySelfApprovalGate(null)),
                Map.entry(UrgentInsertScheduleService.class, scheduler),
                Map.entry(WorkerShiftAvailabilityCheck.class, workers),
                Map.entry(ObjectMapper.class, om)));
        productionPlans = UrgentInsertTestSupport.construct(ProductionPlanServiceImpl.class,
                Map.of(ProductionPlanRepository.class, plans));
        org.springframework.test.util.ReflectionTestUtils.setField(productionPlans, "workflowEngine", engine);
        org.springframework.test.util.ReflectionTestUtils.setField(productionPlans, "pendingForceInsertSlotRelease", slotRelease);
    }

    /** 已提交的: 待审批强制插单 + 它占着的时段 + RUNNING 画布实例 (经真实引擎创建)。 */
    private String[] pendingForceInsert() {
        return pendingForceInsert(day.atTime(9, 0), true, true);
    }

    private String[] pendingForceInsert(LocalDateTime start, boolean useCanvas, boolean recordClaim) {
        String planId = UUID.randomUUID().toString();
        String slotId = UUID.randomUUID().toString();
        String instanceId = tx(() -> {
            slots.saveAndFlush(InsertSlot.builder().id(slotId).factoryId(factory).productionLineId(line)
                    .startTime(start).endTime(start.plusHours(2)).status("selected").build());
            ProductionPlan p = new ProductionPlan();
            p.setId(planId);
            p.setFactoryId(factory);
            p.setPlanNumber("URGENT-" + planId.substring(0, 8));
            p.setProductTypeId(product);
            p.setPlannedQuantity(new BigDecimal("50"));
            p.setPlannedUnit("kg");
            p.setPlannedDate(start.toLocalDate());
            p.setStartTime(start);
            p.setEndTime(start.plusHours(2));
            p.setSuggestedProductionLineId(line);
            p.setPlanType(ProductionPlanType.FROM_INVENTORY);
            p.setCreatedBy(submitter);
            p.markAsForceInsert(submitter, "客户急单", true);
            p.setStatus(ProductionPlanStatus.PENDING);
            plans.saveAndFlush(p);
            if (recordClaim) {
                recordSlotClaim(planId, slotId);
            }
            if (!useCanvas) {
                return null;
            }
            Map<String, Object> ctx = new HashMap<>();
            ctx.put("planId", planId);
            ctx.put("impactLevel", "high");
            ApprovalWorkflowInstance inst = engine.startWorkflowIfConfigured(
                    factory, UrgentInsertServiceImpl.FORCE_INSERT_MODULE, planId, ctx, submitter).orElseThrow();
            return inst.getId();
        });
        return new String[] {planId, slotId, instanceId};
    }

    private List<String> race(String planId, String instanceId, Object[][] actors) throws Exception {
        CyclicBarrier go = new CyclicBarrier(actors.length);
        List<String> outcomes = new CopyOnWriteArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(actors.length);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (Object[] a : actors) {
                futures.add(pool.submit(() -> {
                    try {
                        go.await(5, TimeUnit.SECONDS);
                        tx(() -> service.applyWorkflowAction(factory, planId, instanceId, (Long) a[0],
                                "production_manager", APPROVAL_NODE, (HistoryAction) a[1], (String) a[2]));
                        outcomes.add("OK_" + a[1]);
                    } catch (BusinessException e) {
                        outcomes.add("BUSINESS_" + e.getErrorCode());
                    } catch (Exception e) {
                        outcomes.add("ERR_" + e.getClass().getSimpleName());
                    }
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        return outcomes;
    }

    private String planApproval(String planId) {
        return jdbc.queryForObject("SELECT approval_status FROM production_plans WHERE id = ?", String.class, planId);
    }

    private String planStatus(String planId) {
        return jdbc.queryForObject("SELECT status FROM production_plans WHERE id = ?", String.class, planId);
    }

    private String slotStatus(String slotId) {
        return jdbc.queryForObject("SELECT status FROM insert_slots WHERE id = ?", String.class, slotId);
    }

    private String instanceStatus(String instanceId) {
        return jdbc.queryForObject("SELECT status FROM approval_workflow_instances WHERE id = ?", String.class, instanceId);
    }

    private int decisionRows(String instanceId) {
        return jdbc.queryForObject("SELECT count(*) FROM approval_history WHERE instance_id = ? AND action IN ('APPROVE','REJECT')",
                Integer.class, instanceId);
    }

    @Test
    void deletingAnAlreadyCancelledPendingInsertDoesNotAskForCancellationAgain() {
        String[] f = pendingForceInsert();
        tx(() -> {
            jdbc.update("update production_plans set status = 'CANCELLED' where id = ?", f[0]);
            return null;
        });
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> {
            productionPlans.deleteProductionPlan(factory, f[0]);
            return null;
        })).isInstanceOfSatisfying(BusinessException.class, error -> {
            assertThat(error.getCode()).isEqualTo(409);
            assertThat(error.getErrorCode()).isNotEqualTo("FORCE_INSERT_CANCEL_REQUIRED");
            assertThat(error.getMessage()).contains("已取消");
        });
        assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
    }

    @Test
    void deletingPendingInsertRequiresCancellationAndKeepsAllThreeRecords() {
        String[] f = pendingForceInsert();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> {
            productionPlans.deleteProductionPlan(factory, f[0]);
            return null;
        })).isInstanceOfSatisfying(BusinessException.class, error -> {
            assertThat(error.getCode()).isEqualTo(409);
            assertThat(error.getErrorCode()).isEqualTo("FORCE_INSERT_CANCEL_REQUIRED");
            assertThat(error.getMessage()).contains("请用取消");
        });
        assertThat(jdbc.queryForObject("""
                select count(*) from production_plans where id = ? and deleted_at is null
                """, Integer.class, f[0])).isEqualTo(1);
        assertThat(planStatus(f[0])).isEqualTo("PENDING");
        assertThat(planApproval(f[0])).isEqualTo("PENDING");
        assertThat(instanceStatus(f[2])).isEqualTo("RUNNING");
        assertThat(slotStatus(f[1])).isEqualTo("selected");

        cancelProductionPlan(factory, f[0]);
        assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
        assertThat(instanceStatus(f[2])).isEqualTo("CANCELLED");
        assertThat(slotStatus(f[1])).isEqualTo("available");
    }

    @Test
    void deletingPendingInsertWaitsForTheFactoryLockBeforeReadingItsStatus() throws Exception {
        String[] f = pendingForceInsert();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch factoryLocked = new CountDownLatch(1);
        var releaseFactory = new java.util.concurrent.CompletableFuture<Void>();
        try {
            Future<?> lockHolder = pool.submit(() -> tx(() -> {
                factoryLock.lockFactory(factory);
                factoryLocked.countDown();
                releaseFactory.orTimeout(45, TimeUnit.SECONDS).join();
                return null;
            }));
            assertThat(factoryLocked.await(40, TimeUnit.SECONDS)).isTrue();
            Future<?> deletion = pool.submit(() -> tx(() -> {
                productionPlans.deleteProductionPlan(factory, f[0]);
                return null;
            }));
            // Read pg_stat_activity outside the holding transaction so each poll observes a fresh snapshot.
            assertThat(awaitFactoryLockWaiter(deletion)).as("删除先等待工厂锁").isPositive();
            releaseFactory.complete(null);
            lockHolder.get(40, TimeUnit.SECONDS);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> deletion.get(40, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class)
                    .hasStackTraceContaining("请用取消");
        } finally {
            releaseFactory.complete(null);
            pool.shutdownNow();
        }
    }

    @Test
    void cancellingPendingInsertEndsApprovalAndReleasesItsSlot() {
        String[] f = pendingForceInsert();
        String otherSlotId = saveSelectedSlot(factory, line, day.atTime(9, 0));
        cancelProductionPlan(factory, f[0]);

        assertThat(instanceStatus(f[2])).isEqualTo("CANCELLED");
        assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
        assertThat(slotStatus(f[1])).isEqualTo("available");
        assertThat(slotStatus(otherSlotId)).as("同产线同窗口只释放原申请登记的时段").isEqualTo("selected");
    }

    @Test
    void cancellingDirectApprovalReleasesAnUnambiguousLegacySlot() {
        String[] f = pendingForceInsert(day.atTime(9, 0), false, false);
        cancelProductionPlan(factory, f[0]);

        assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
        assertThat(slotStatus(f[1])).isEqualTo("available");
    }

    @Test
    void repeatedCancellationDoesNotReleaseTheSlotAfterItIsSelectedAgain() {
        String[] f = pendingForceInsert();
        cancelProductionPlan(factory, f[0]);
        assertThat(slotStatus(f[1])).isEqualTo("available");
        assertThat(tx(() -> slots.claimAvailableSlot(f[1], factory, LocalDateTime.now()))).isEqualTo(1);

        cancelProductionPlan(factory, f[0]);

        assertThat(slotStatus(f[1])).isEqualTo("selected");
        assertThat(jdbc.queryForObject(
                "select count(*) from approval_history where instance_id = ? and action = 'CANCEL'",
                Integer.class, f[2])).isEqualTo(1);
    }

    @Test
    void cancellingAnAlreadyApprovedInsertKeepsItsSlot() {
        String[] f = pendingForceInsert();
        tx(() -> service.applyWorkflowAction(factory, f[0], f[2], approverA, "production_manager",
                APPROVAL_NODE, HistoryAction.APPROVE, "同意"));
        assertThat(planApproval(f[0])).isEqualTo("APPROVED");
        assertThat(scheduleApplies.get()).isEqualTo(1);

        cancelProductionPlan(factory, f[0]);

        assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
        assertThat(instanceStatus(f[2])).isEqualTo("APPROVED");
        assertThat(slotStatus(f[1])).isEqualTo("selected");
    }

    @Test
    void cancellingAnAlreadyApprovedDirectInsertKeepsItsSlot() {
        String[] f = pendingForceInsert(day.atTime(9, 0), false, true);
        tx(() -> service.approveForceInsert(factory, f[0], approverA, true, "同意"));
        assertThat(planApproval(f[0])).isEqualTo("APPROVED");
        cancelProductionPlan(factory, f[0]);

        assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
        assertThat(slotStatus(f[1])).isEqualTo("selected");
    }

    @Test
    void anotherActivePlanOnThatLineKeepsTheSlotSelected() {
        String[] f = pendingForceInsert();
        String[] another = pendingForceInsert(day.atTime(9, 0), false, false);
        tx(() -> recordSlotClaim(another[0], f[1]));
        assertThat(planStatus(another[0])).isEqualTo("PENDING");

        cancelProductionPlan(factory, f[0]);

        assertThat(instanceStatus(f[2])).isEqualTo("CANCELLED");
        assertThat(slotStatus(f[1])).isEqualTo("selected");
        assertThat(slotStatus(another[1])).isEqualTo("selected");
        assertThat(planStatus(another[0])).isEqualTo("PENDING");
    }

    @Test
    void aForeignFactorySlotIsNotReleasedEvenIfALegacyAuditNamesIt() {
        String[] f = pendingForceInsert(day.atTime(9, 0), true, false);
        String otherFactory = factory + "-other";
        String foreignSlotId = saveSelectedSlot(otherFactory, line, day.atTime(9, 0));
        tx(() -> recordSlotClaim(f[0], foreignSlotId));

        cancelProductionPlan(factory, f[0]);

        assertThat(instanceStatus(f[2])).isEqualTo("CANCELLED");
        assertThat(slotStatus(foreignSlotId)).isEqualTo("selected");
        assertThat(slotStatus(f[1])).as("有明确的审计时段 ID 时不按相似窗口猜").isEqualTo("selected");
    }

    @Test
    void cancellationDoesNotOfferAnExpiredWindowAgain() {
        String[] f = pendingForceInsert(LocalDateTime.now().minusHours(3), true, true);
        cancelProductionPlan(factory, f[0]);

        assertThat(instanceStatus(f[2])).isEqualTo("CANCELLED");
        assertThat(slotStatus(f[1])).isEqualTo("expired");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(value = InstanceStatus.class,
            names = {"REJECTED", "TIMEOUT", "CANCELLED"})
    void canvasTerminalWithoutApprovalClosesThePlanAndReleasesTheSlot(InstanceStatus result) {
        canvas.setNodesJson(canvas.getNodesJson().replace(
                "\"outcome\":\"REJECTED\"", "\"outcome\":\"" + result.name() + "\""));
        String[] f = pendingForceInsert();
        String notes = "仍有缺料".repeat(125);
        org.assertj.core.api.Assertions.assertThatCode(() -> tx(() -> service.applyWorkflowAction(
                        factory, f[0], f[2], approverA, "production_manager", APPROVAL_NODE,
                        HistoryAction.REJECT, notes)))
                .doesNotThrowAnyException();

        assertThat(instanceStatus(f[2])).isEqualTo(result.name());
        assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
        assertThat(planApproval(f[0])).isEqualTo("REJECTED");
        assertThat(jdbc.queryForObject("select approval_comment from production_plans where id = ?",
                String.class, f[0])).isEqualTo(notes);
        if (result != InstanceStatus.REJECTED) {
            assertThat(jdbc.queryForObject("select cancel_reason from production_plans where id = ?",
                    String.class, f[0])).contains(result.name());
        }
        assertThat(audits.findByFactoryIdAndEntityTypeAndEntityId(factory, "ProductionPlan", f[0]))
                .filteredOn(entry -> entry.getDecisionType() == com.cretas.aims.entity.DecisionAuditLog.DecisionType.APPROVAL)
                .singleElement()
                .satisfies(entry -> {
                    assertThat(entry.getApprovalStatus().name()).isEqualTo("REJECTED");
                    assertThat(entry.getApproverId()).isEqualTo(approverA);
                    assertThat(entry.getApprovalComment()).isEqualTo(notes);
                });
        assertThat(slotStatus(f[1])).isEqualTo("available");
        assertThat(scheduleApplies.get()).isZero();
    }

    @Test
    void directRejectionCannotReopenAnInsertAfterWithdrawal() {
        String[] f = pendingForceInsert(day.atTime(9, 0), false, true);
        cancelProductionPlan(factory, f[0]);
        assertThat(slotStatus(f[1])).isEqualTo("available");
        assertThat(tx(() -> slots.claimAvailableSlot(f[1], factory, LocalDateTime.now()))).isEqualTo(1);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() ->
                        service.approveForceInsert(factory, f[0], approverA, false, "驳回")))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo("FORCE_INSERT_NOT_PENDING"));
        assertThat(slotStatus(f[1])).isEqualTo("selected");
    }

    @Test
    void outerRollbackRestoresTheSlotAndTheApprovalTogether() {
        String[] f = pendingForceInsert();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            productionPlans.cancelProductionPlan(factory, f[0], "撤回后回滚", submitter);
            em.flush();
            assertThat(slotStatus(f[1])).isEqualTo("available");
            assertThat(instanceStatus(f[2])).isEqualTo("CANCELLED");
            status.setRollbackOnly();
        });
        assertThat(planStatus(f[0])).isEqualTo("PENDING");
        assertThat(instanceStatus(f[2])).isEqualTo("RUNNING");
        assertThat(slotStatus(f[1])).isEqualTo("selected");
    }

    @Test
    void approvalInstanceAlreadyApprovedProtectsSlotEvenIfLegacyPlanStillSaysPending() {
        String[] f = pendingForceInsert();
        tx(() -> service.applyWorkflowAction(factory, f[0], f[2], approverA, "production_manager",
                APPROVAL_NODE, HistoryAction.APPROVE, "同意"));
        jdbc.update("update production_plans set approval_status = 'PENDING' where id = ?", f[0]);
        assertThat(instanceStatus(f[2])).isEqualTo("APPROVED");

        cancelProductionPlan(factory, f[0]);

        assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
        assertThat(slotStatus(f[1])).isEqualTo("selected");
    }

    @Test
    void cancellationWaitsForApprovalAtTheFactoryLockAndKeepsTheApprovedSlot() throws Exception {
        String[] f = pendingForceInsert();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch approvedInTransaction = new CountDownLatch(1);
        CountDownLatch finishApproval = new CountDownLatch(1);
        try {
            Future<?> approval = pool.submit(() -> tx(() -> {
                service.applyWorkflowAction(factory, f[0], f[2], approverA, "production_manager",
                        APPROVAL_NODE, HistoryAction.APPROVE, "同意");
                em.flush();
                approvedInTransaction.countDown();
                try {
                    if (!finishApproval.await(45, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("审批事务未收到放行信号");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return null;
            }));
            assertThat(approvedInTransaction.await(40, TimeUnit.SECONDS)).isTrue();
            Future<?> cancellation = pool.submit(() -> cancelProductionPlan(factory, f[0]));
            assertThat(awaitFactoryLockWaiter(cancellation))
                    .as("取消确实在等待同厂审批持有的工厂锁").isPositive();
            finishApproval.countDown();
            approval.get(40, TimeUnit.SECONDS);
            cancellation.get(40, TimeUnit.SECONDS);
            assertThat(instanceStatus(f[2])).isEqualTo("APPROVED");
            assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
            assertThat(slotStatus(f[1])).isEqualTo("selected");
        } finally {
            finishApproval.countDown();
            pool.shutdownNow();
        }
    }

    private int awaitFactoryLockWaiter(Future<?> operation) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!operation.isDone() && System.nanoTime() < deadline) {
            int waiters = jdbc.queryForObject("""
                    select count(*) from pg_stat_activity where datname = current_database()
                        and wait_event_type = 'Lock' and lower(query) like '%from factories%'
                    """, Integer.class);
            if (waiters > 0) {
                return waiters;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(50));
        }
        return 0;
    }

    private com.cretas.aims.entity.DecisionAuditLog recordSlotClaim(String planId, String slotId) {
        return audits.save(com.cretas.aims.entity.DecisionAuditLog.builder()
                .factoryId(factory).entityType("ProductionPlan").entityId(planId)
                .decisionType(com.cretas.aims.entity.DecisionAuditLog.DecisionType.FORCE_INSERT)
                .inputContext("{\"slotId\":\"" + slotId + "\"}").build());
    }

    private String saveSelectedSlot(String factoryId, String lineId, LocalDateTime start) {
        String id = UUID.randomUUID().toString();
        tx(() -> slots.saveAndFlush(InsertSlot.builder().id(id).factoryId(factoryId).productionLineId(lineId)
                .startTime(start).endTime(start.plusHours(2)).status("selected").build()));
        return id;
    }

    private void cancelProductionPlan(String factoryId, String planId) {
        tx(() -> {
            productionPlans.cancelProductionPlan(factoryId, planId, "提交人取消插单", submitter);
            return null;
        });
    }

    @Test
    void twoApproversApprovingAtOnceInsertTheOrderExactlyOnce() throws Exception {
        String[] f = pendingForceInsert();
        assertThat(instanceStatus(f[2])).as("一定会发生: 实例已真实创建并在等审批").isEqualTo("RUNNING");

        List<String> outcomes = race(f[0], f[2], new Object[][] {
                {approverA, HistoryAction.APPROVE, "同意"},
                {approverB, HistoryAction.APPROVE, "同意"}});

        System.out.println("FORCE_INSERT_PG_APPROVE_APPROVE outcomes=" + outcomes + " applies=" + scheduleApplies.get()
                + " instance=" + instanceStatus(f[2]) + " plan=" + planApproval(f[0]) + " decisions=" + decisionRows(f[2]));
        assertThat(outcomes).as("一个成功, 后来者被告知已处理").containsExactlyInAnyOrder(
                "OK_APPROVE", "BUSINESS_FORCE_INSERT_ALREADY_DECIDED");
        assertThat(scheduleApplies.get()).as("只排入一次").isEqualTo(1);
        assertThat(instanceStatus(f[2])).isEqualTo("APPROVED");
        assertThat(planApproval(f[0])).isEqualTo("APPROVED");
        assertThat(decisionRows(f[2])).as("审批记录只有一条决定").isEqualTo(1);
        assertThat(slotStatus(f[1])).isEqualTo("selected");
    }

    @Test
    void approveAndRejectAtOnceEndInOneConsistentOutcome() throws Exception {
        String[] f = pendingForceInsert();

        List<String> outcomes = race(f[0], f[2], new Object[][] {
                {approverA, HistoryAction.APPROVE, "同意"},
                {approverB, HistoryAction.REJECT, "产能不够"}});

        String inst = instanceStatus(f[2]);
        System.out.println("FORCE_INSERT_PG_APPROVE_REJECT outcomes=" + outcomes + " applies=" + scheduleApplies.get()
                + " instance=" + inst + " plan=" + planApproval(f[0]) + "/" + planStatus(f[0])
                + " slot=" + slotStatus(f[1]) + " decisions=" + decisionRows(f[2]));
        assertThat(outcomes).hasSize(2).noneMatch(o -> o.startsWith("ERR_"))
                .as("恰好一个生效, 另一个被告知已处理").contains("BUSINESS_FORCE_INSERT_ALREADY_DECIDED")
                .filteredOn(o -> o.startsWith("OK_")).hasSize(1);
        assertThat(decisionRows(f[2])).isEqualTo(1);
        if ("APPROVED".equals(inst)) {
            assertThat(scheduleApplies.get()).isEqualTo(1);
            assertThat(planApproval(f[0])).isEqualTo("APPROVED");
            assertThat(slotStatus(f[1])).isEqualTo("selected");
        } else {
            assertThat(inst).isEqualTo("REJECTED");
            assertThat(scheduleApplies.get()).as("驳回赢了就绝不能插入").isZero();
            assertThat(planApproval(f[0])).isEqualTo("REJECTED");
            assertThat(planStatus(f[0])).isEqualTo("CANCELLED");
            assertThat(slotStatus(f[1])).as("驳回释放时段").isEqualTo("available");
        }
    }

    @Test
    void theSubmitterCannotApproveTheirOwnInsertAndNothingIsWritten() {
        String[] f = pendingForceInsert();

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx(() -> service.applyWorkflowAction(
                        factory, f[0], f[2], submitter, "production_manager", APPROVAL_NODE,
                        HistoryAction.APPROVE, "我自己批")))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo("FORCE_INSERT_SELF_APPROVAL_FORBIDDEN"));

        assertThat(instanceStatus(f[2])).isEqualTo("RUNNING");
        assertThat(decisionRows(f[2])).isZero();
        assertThat(planApproval(f[0])).isEqualTo("PENDING");
        assertThat(scheduleApplies.get()).isZero();
    }
}
