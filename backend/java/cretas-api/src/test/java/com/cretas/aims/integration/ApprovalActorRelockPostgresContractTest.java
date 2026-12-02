package com.cretas.aims.integration;

import com.cretas.aims.controller.workflow.WorkflowInstanceController;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalChainConfig.DecisionType;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowEdge;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.workflow.ApprovalHistory;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.workflow.ApprovalHistoryRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.repository.workflow.OaActionIdempotencyLedgerRepository;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.impl.ApprovalWorkflowServiceImpl;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.impl.PurchaseServiceImpl;
import com.cretas.aims.service.workflow.OaActionIdempotencyService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.cretas.aims.service.workflow.impl.WorkflowEngineServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.lang.reflect.Constructor;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B273c: 审批中心 (OA 动作入口) 审批时, 操作人的在职状态与角色必须在业务单锁内重读。
 *
 * <p>真的: 审批中心控制器 {@link WorkflowInstanceController#executeAction} (产品入口)、幂等账本、
 * {@link PurchaseServiceImpl} (采购单行锁 {@code SELECT ... FOR UPDATE})、审批引擎 {@link WorkflowEngineServiceImpl}
 * (含锁内重读, {@code userRepository} 接真仓库)、PostgreSQL 事务与行锁。桩: 画布定义读取、令牌解析。
 *
 * <p>并发的造法 (不靠运气): 测试先在另一个事务里锁住采购单行; 审批人调审批中心接口 —— 锁外的身份 / 节点预检
 * 都按旧身份通过, 然后卡在采购单行锁上 (pg_stat_activity 看到 1 个会话在等); 此时另一个事务停用账号或改角色并提交,
 * 再放锁。锁内必须读到提交后的新身份。
 *
 * <p>没有 {@code CRETAS_WORKFLOW_PG_URL} 时整类跳过, CI 由 run-with-test-postgres.sh 提供一次性库。
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories("com.cretas.aims.repository")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_URL", matches = ".+")
class ApprovalActorRelockPostgresContractTest {

    private static final String ROLE = "procurement_manager";

    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired PurchaseOrderRepository purchaseOrders;
    @Autowired PurchaseOrderItemRepository purchaseOrderItems;
    @Autowired ApprovalWorkflowInstanceRepository instances;
    @Autowired ApprovalHistoryRepository histories;
    @Autowired OaActionIdempotencyLedgerRepository ledgers;

    private String factory;
    private Long initiator;
    private Long approver;
    private ApprovalWorkflow canvas;
    private WorkflowEngineService engine;
    private WorkflowInstanceController controller;

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url + "?stringtype=unspecified");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
    }

    private <T> T tx(Supplier<T> action) {
        return new TransactionTemplate(transactions).execute(status -> action.get());
    }

    private Long persistUser(String role) {
        User u = new User();
        u.setFactoryId(factory);
        u.setUsername("rl-" + UUID.randomUUID());
        u.setFullName(role);
        u.setPasswordHash("unused-test-fixture");
        u.setRoleCode(role);
        u.setIsActive(true);
        em.persist(u);
        em.flush();
        return u.getId();
    }

    @BeforeEach
    void committedFixture() throws Exception {
        factory = "RL-" + UUID.randomUUID().toString().substring(0, 8);
        tx(() -> {
            Factory f = new Factory();
            f.setId(factory);
            f.setName(factory);
            em.persist(f);
            initiator = persistUser("factory_super_admin");
            approver = persistUser(ROLE);
            return null;
        });

        ObjectMapper om = new ObjectMapper();
        Map<String, Object> approvers = new HashMap<>();
        approvers.put("approverRoles", List.of(ROLE));
        List<ApprovalWorkflowNode> nodes = List.of(
                ApprovalWorkflowNode.builder().id("start").type("start").build(),
                ApprovalWorkflowNode.builder().id("a1").type("approval").label("一级采购审批").config(approvers).build(),
                ApprovalWorkflowNode.builder().id("a2").type("approval").label("二级采购审批").config(approvers).build(),
                ApprovalWorkflowNode.builder().id("approved").type("end").config(Map.of("outcome", "APPROVED")).build(),
                ApprovalWorkflowNode.builder().id("rejected").type("end").config(Map.of("outcome", "REJECTED")).build());
        List<ApprovalWorkflowEdge> edges = List.of(
                ApprovalWorkflowEdge.builder().id("e0").source("start").target("a1").build(),
                ApprovalWorkflowEdge.builder().id("e1").source("a1").target("a2")
                        .condition("#decision == 'APPROVE'").build(),
                ApprovalWorkflowEdge.builder().id("e2").source("a1").target("rejected")
                        .condition("#decision == 'REJECT'").priority(1).build(),
                ApprovalWorkflowEdge.builder().id("e3").source("a2").target("approved")
                        .condition("#decision == 'APPROVE'").build(),
                ApprovalWorkflowEdge.builder().id("e4").source("a2").target("rejected")
                        .condition("#decision == 'REJECT'").priority(1).build());
        canvas = ApprovalWorkflow.builder()
                .id(UUID.randomUUID().toString()).factoryId(factory)
                .decisionType(DecisionType.PURCHASE_ORDER_APPROVAL)
                .name("采购两级审批 锁内重读").nodesJson(om.writeValueAsString(nodes))
                .edgesJson(om.writeValueAsString(edges))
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
        com.cretas.aims.service.workflow.DecisionTypeMetadataRegistry registry =
                new com.cretas.aims.service.workflow.DecisionTypeMetadataRegistry();
        registry.init();
        ReflectionTestUtils.setField(engine, "decisionTypeMetadataRegistry", registry);
        // 生产上 Spring 必需注入; 手工构造的引擎在这里接真仓库 (锁内重读读真库)
        ReflectionTestUtils.setField(engine, "userRepository", users);

        PurchaseServiceImpl purchase = construct(PurchaseServiceImpl.class, Map.of(
                PurchaseOrderRepository.class, purchaseOrders,
                PurchaseOrderItemRepository.class, purchaseOrderItems,
                ApplicationEventPublisher.class, mock(ApplicationEventPublisher.class)));
        ReflectionTestUtils.setField(purchase, "workflowEngine", engine);
        ReflectionTestUtils.setField(purchase, "approvalWorkflowService", definitions);

        MobileService mobile = mock(MobileService.class);
        when(mobile.getUserFromToken(anyString())).thenAnswer(call -> {
            String token = call.getArgument(0);
            return UserDTO.builder().id(Long.valueOf(token.substring(token.indexOf('u') + 2))).build();
        });
        controller = construct(WorkflowInstanceController.class, Map.of(
                WorkflowEngineService.class, engine,
                ApprovalWorkflowService.class, definitions,
                UserRepository.class, users,
                MobileService.class, mobile,
                PurchaseService.class, purchase));
        OaActionIdempotencyService idempotency = new OaActionIdempotencyService(ledgers, em, om) {
            @Override
            public Map<String, Object> execute(ActionContext context, Supplier<Map<String, Object>> action) {
                return tx(() -> super.execute(context, action));
            }
        };
        ReflectionTestUtils.setField(controller, "oaActionIdempotencyService", idempotency);
    }

    private static <T> T construct(Class<T> type, Map<Class<?>, Object> provided) {
        try {
            Constructor<?> ctor = Arrays.stream(type.getDeclaredConstructors())
                    .max(Comparator.comparingInt(Constructor::getParameterCount))
                    .orElseThrow();
            Class<?>[] params = ctor.getParameterTypes();
            Object[] args = new Object[params.length];
            for (int i = 0; i < params.length; i++) {
                args[i] = provided.containsKey(params[i]) ? provided.get(params[i]) : Mockito.mock(params[i]);
            }
            ctor.setAccessible(true);
            return type.cast(ctor.newInstance(args));
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot construct " + type.getSimpleName(), e);
        }
    }

    /** 已提交的: 采购单 (审批中) + 经真引擎启动的两级审批实例 (停在 a1)。 */
    private String[] runningPurchaseApproval() {
        String orderId = "PO-" + UUID.randomUUID().toString().substring(0, 8);
        String instanceId = tx(() -> {
            PurchaseOrder po = new PurchaseOrder();
            po.setId(orderId);
            po.setFactoryId(factory);
            po.setOrderNumber("RL-" + orderId);
            po.setOrderDate(LocalDate.now());
            po.setStatus(PurchaseOrderStatus.WORKFLOW_RUNNING);
            po.setCreatedBy(initiator);
            purchaseOrders.saveAndFlush(po);
            return engine.startWorkflowIfConfigured(factory, "PURCHASE_ORDER", orderId, new HashMap<>(), initiator)
                    .orElseThrow().getId();
        });
        assertThat(instances.findById(instanceId).orElseThrow().getCurrentNodeIds()).containsExactly("a1");
        return new String[] {orderId, instanceId};
    }

    private String outcome(Long user, String instanceId, String seenNode) {
        try {
            ApiResponse<Map<String, Object>> response = controller.executeAction(factory, instanceId,
                    "Bearer u-" + user, new WorkflowInstanceController.WorkflowActionRequest(
                            "APPROVE", "同意", "idem-" + UUID.randomUUID(), seenNode));
            return "OK_" + response.getData().get("workflowStatus");
        } catch (BusinessException e) {
            return "HTTP" + e.getCode() + "_" + e.getErrorCode();
        } catch (Exception e) {
            return "ERR_" + e.getClass().getSimpleName() + ":" + e.getMessage();
        }
    }

    private int sessionsWaitingOnPurchaseOrderLock() {
        Integer n = jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database()"
                + " and wait_event_type = 'Lock' and query ilike ?", Integer.class, "%purchase_orders%");
        return n == null ? 0 : n;
    }

    private List<ApprovalHistory> decisions(String instanceId) {
        return histories.findAll().stream()
                .filter(h -> instanceId.equals(h.getInstanceId()))
                .filter(h -> h.getAction() == ApprovalHistory.HistoryAction.APPROVE
                        || h.getAction() == ApprovalHistory.HistoryAction.REJECT)
                .toList();
    }

    private long historyRows(String instanceId) {
        return histories.findAll().stream().filter(h -> instanceId.equals(h.getInstanceId())).count();
    }

    /**
     * 采购单行被别的事务锁着时发起审批; 审批人卡在行锁上后执行 {@code concurrentChange} (独立事务, 已提交), 再放锁。
     *
     * @return 审批结果 + 观测到的最大等锁会话数
     */
    private Object[] approveWhileIdentityChangesUnderLock(String orderId, String instanceId, String concurrentChangeSql)
            throws Exception {
        CountDownLatch rowLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int maxWaiting = 0;
        int changed;
        String result;
        try {
            Future<?> holder = pool.submit(() -> tx(() -> {
                jdbc.queryForObject("select id from purchase_orders where id = ? for update", String.class, orderId);
                rowLocked.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertThat(rowLocked.await(30, TimeUnit.SECONDS)).isTrue();

            Future<String> racer = pool.submit(() -> outcome(approver, instanceId, "a1"));
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline && !racer.isDone()) {
                maxWaiting = Math.max(maxWaiting, sessionsWaitingOnPurchaseOrderLock());
                if (maxWaiting >= 1) {
                    break;
                }
                Thread.sleep(50);
            }
            // 审批人已过锁外预检、正卡在行锁上: 此刻另一个事务改身份并提交
            changed = tx(() -> jdbc.update(concurrentChangeSql, approver));
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            result = racer.get(60, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(changed).as("并发改动应命中审批人这一行").isEqualTo(1);
        return new Object[] {result, maxWaiting};
    }

    private void assertUntouched(String orderId, String instanceId, long historyBefore) {
        ApprovalWorkflowInstance after = instances.findById(instanceId).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(after.getCurrentNodeIds()).containsExactly("a1");
        assertThat(decisions(instanceId)).isEmpty();
        assertThat(historyRows(instanceId)).isEqualTo(historyBefore);
        assertThat(jdbc.queryForObject("select status from purchase_orders where id = ?", String.class, orderId))
                .isEqualTo(PurchaseOrderStatus.WORKFLOW_RUNNING.name());
        assertThat(jdbc.queryForObject("select approved_by from purchase_orders where id = ?", Long.class, orderId))
                .isNull();
    }

    @Test
    void activeApproverWithTheNodeRoleApproves() {
        String[] ids = runningPurchaseApproval();

        assertThat(outcome(approver, ids[1], "a1")).isEqualTo("OK_RUNNING");

        ApprovalWorkflowInstance after = instances.findById(ids[1]).orElseThrow();
        assertThat(after.getCurrentNodeIds()).containsExactly("a2");
        assertThat(decisions(ids[1])).singleElement().satisfies(h -> {
            assertThat(h.getNodeId()).isEqualTo("a1");
            assertThat(h.getActorId()).isEqualTo(approver);
            assertThat(h.getActorRole()).isEqualTo(ROLE);
        });
    }

    @Test
    void deactivatedWhileWaitingForTheOrderLockIsRefusedWithNoWrites() throws Exception {
        String[] ids = runningPurchaseApproval();
        long historyBefore = historyRows(ids[1]);

        Object[] r = approveWhileIdentityChangesUnderLock(ids[0], ids[1],
                "update users set is_active = false where id = ?");
        System.out.println("B273C-OBSERVE deactivated: waiting=" + r[1] + " outcome=" + r[0]);

        assertThat((Integer) r[1]).as("审批请求应卡在采购单行锁上 (否则没量到锁内)").isEqualTo(1);
        assertThat(r[0]).isEqualTo("HTTP403_OA_TASK_FORBIDDEN");
        assertUntouched(ids[0], ids[1], historyBefore);
    }

    @Test
    void roleChangedWhileWaitingForTheOrderLockIsRefusedWithNoWrites() throws Exception {
        String[] ids = runningPurchaseApproval();
        long historyBefore = historyRows(ids[1]);

        Object[] r = approveWhileIdentityChangesUnderLock(ids[0], ids[1],
                "update users set role_code = 'warehouse_worker' where id = ?");
        System.out.println("B273C-OBSERVE role-changed: waiting=" + r[1] + " outcome=" + r[0]);

        assertThat((Integer) r[1]).as("审批请求应卡在采购单行锁上 (否则没量到锁内)").isEqualTo(1);
        assertThat(r[0]).isEqualTo("HTTP403_OA_TASK_FORBIDDEN");
        assertUntouched(ids[0], ids[1], historyBefore);
    }
}
