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
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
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
import java.math.BigDecimal;
import java.time.LocalDate;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.workflow.ApprovalNodeAccess;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SEC-APPROVAL-NODE-1201 R1: 审批中心 (OA 动作入口) 两人并发批同一节点, 节点核对必须在业务单锁内。
 *
 * <p>真实的: 审批中心控制器 {@link WorkflowInstanceController#executeAction} (产品入口), 幂等账本
 * {@link OaActionIdempotencyService} (含 advisory 锁), {@link PurchaseServiceImpl} (采购单行锁
 * {@code SELECT ... FOR UPDATE}), 审批引擎 {@link WorkflowEngineServiceImpl} (实例 + 审批记录两张表),
 * 用户 / 采购单仓库, PostgreSQL 事务与行锁。桩: 画布定义读取 (固定两级画布)、令牌解析 (直接给出用户编号)。
 *
 * <p>并发的造法 (不靠运气): 测试先在另一个事务里锁住采购单行, 两个审批人同时调审批中心接口;
 * 等 PostgreSQL 里确实有两个会话卡在这把行锁上 (两人都已通过锁外的节点预检, 都看到 a1) 再放锁。
 * 两级节点都是 {@code procurement_manager}: 后到的人对第二级也有权限 —— 锁外核对时他会把 a2 也批掉。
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
class ApprovalCenterNodeLockPostgresContractTest {

    private static final String ROLE = "procurement_manager";

    @Autowired com.cretas.aims.repository.config.ApprovalWorkflowRepository definitions;
    @Autowired EntityManager em;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository users;
    @Autowired PurchaseOrderRepository purchaseOrders;
    @Autowired PurchaseOrderItemRepository purchaseOrderItems;
    @Autowired ApprovalWorkflowInstanceRepository instances;
    @Autowired ApprovalHistoryRepository histories;
    @Autowired OaActionIdempotencyLedgerRepository ledgers;
    @Autowired com.cretas.aims.repository.inventory.InternalTransferRepository transfers;

    private String factory;
    private Long initiator;
    private Long approverA;
    private Long approverB;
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
        u.setUsername("an-" + UUID.randomUUID());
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
        factory = "AN-" + UUID.randomUUID().toString().substring(0, 8);
        tx(() -> {
            Factory f = new Factory();
            f.setId(factory);
            f.setName(factory);
            em.persist(f);
            initiator = persistUser("factory_super_admin");
            approverA = persistUser(ROLE);
            approverB = persistUser(ROLE);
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
                .name("采购两级审批 PG 并发").nodesJson(om.writeValueAsString(nodes))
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

        PurchaseServiceImpl purchase = construct(PurchaseServiceImpl.class, Map.of(
                PurchaseOrderRepository.class, purchaseOrders,
                PurchaseOrderItemRepository.class, purchaseOrderItems,
                ApplicationEventPublisher.class, mock(ApplicationEventPublisher.class)));
        ReflectionTestUtils.setField(purchase, "workflowEngine", engine);
        ReflectionTestUtils.setField(purchase, "approvalWorkflowService", definitions);

        // 调拨 (R1 补): 真 TransferServiceImpl, 调拨单行锁走 EntityManager 的 SELECT ... FOR UPDATE
        com.cretas.aims.service.inventory.impl.TransferServiceImpl transfer = construct(
                com.cretas.aims.service.inventory.impl.TransferServiceImpl.class, Map.of(
                        com.cretas.aims.repository.inventory.InternalTransferRepository.class, transfers,
                        ApplicationEventPublisher.class, mock(ApplicationEventPublisher.class)));
        ReflectionTestUtils.setField(transfer, "workflowEngine", engine);
        ReflectionTestUtils.setField(transfer, "entityManager", em);

        // 令牌 "Bearer u-<id>" → 用户编号 <id>; 用户本身由控制器按本厂账号读真库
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
                PurchaseService.class, purchase,
                com.cretas.aims.service.inventory.TransferService.class, transfer));
        // 生产上 @Transactional 由 Spring 代理开事务; 这里手工构造, 用同一个事务管理器包一层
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
            po.setOrderNumber("AN-" + orderId);
            po.setOrderDate(LocalDate.now());
            po.setStatus(PurchaseOrderStatus.WORKFLOW_RUNNING);
            po.setCreatedBy(initiator);
            po.setTotalAmount(new BigDecimal("1234.00"));
            po.setTaxAmount(new BigDecimal("123.40"));
            purchaseOrders.saveAndFlush(po);
            return engine.startWorkflowIfConfigured(factory, "PURCHASE_ORDER", orderId, new HashMap<>(), initiator)
                    .orElseThrow().getId();
        });
        assertThat(instances.findById(instanceId).orElseThrow().getCurrentNodeIds()).containsExactly("a1");
        return new String[] {orderId, instanceId};
    }

    private Map<String, Object> approve(Long user, String instanceId, String seenNode) {
        ApiResponse<Map<String, Object>> response = controller.executeAction(factory, instanceId, "Bearer u-" + user,
                new WorkflowInstanceController.WorkflowActionRequest(
                        "APPROVE", "同意", "idem-" + UUID.randomUUID(), seenNode));
        return response.getData();
    }

    private String outcome(Long user, String instanceId, String seenNode) {
        try {
            approve(user, instanceId, seenNode);
            return "OK";
        } catch (BusinessException e) {
            return "HTTP" + e.getCode() + "_" + e.getErrorCode();
        } catch (Exception e) {
            return "ERR_" + e.getClass().getSimpleName() + ":" + e.getMessage();
        }
    }

    private int sessionsWaitingOnPurchaseOrderLock() {
        return sessionsWaitingOnLock("purchase_orders");
    }

    private int sessionsWaitingOnLock(String table) {
        Integer n = jdbc.queryForObject("select count(*) from pg_stat_activity where datname = current_database()"
                + " and wait_event_type = 'Lock' and query ilike ?", Integer.class, "%" + table + "%");
        return n == null ? 0 : n;
    }

    private List<String> decidedNodes(String instanceId) {
        return histories.findAll().stream()
                .filter(h -> instanceId.equals(h.getInstanceId()))
                .filter(h -> h.getAction() == ApprovalHistory.HistoryAction.APPROVE
                        || h.getAction() == ApprovalHistory.HistoryAction.REJECT)
                .map(ApprovalHistory::getNodeId)
                .sorted()
                .toList();
    }

    private JsonNode rows(MockMvc mvc, Long actor, String view) throws Exception {
        var response = mvc.perform(get("/api/mobile/" + factory + "/workflow/instances/" + view)
                        .header("Authorization", "Bearer u-" + actor))
                .andExpect(status().isOk()).andReturn().getResponse();
        return new ObjectMapper().readTree(response.getContentAsByteArray()).required("data").required("content");
    }

    private void checkAmount(JsonNode rows, String[] ids, boolean visible) {
        JsonNode row = rows.findParents("instanceId").stream()
                .filter(n -> ids[1].equals(n.path("instanceId").asText())).findFirst().orElseThrow();
        String summary = row.required("businessSummary").asText();
        assertThat(summary).contains("AN-" + ids[0]);
        if (visible) {
            assertThat(summary).contains("含税¥1357.40", "未税¥1234.00");
            assertThat(row.required("businessAmount").decimalValue()).isEqualByComparingTo("1234");
            assertThat(row.required("businessTaxAmount").decimalValue()).isEqualByComparingTo("123.40");
        } else {
            assertThat(summary.substring(summary.indexOf(ids[0]) + ids[0].length()))
                    .doesNotContain("¥", "1234", "1357", "123.40");
            assertThat(row.hasNonNull("businessAmount")).isFalse();
            assertThat(row.hasNonNull("businessTaxAmount")).isFalse();
        }
    }

    @Test
    void pendingAmountsFollowOnlyTheOpenAssignment() throws Exception {
        // 超管可列出全厂，单独关闭价格权限，区分列出权和画布点名。普通账号验证真实列表过滤。
        Long named = tx(() -> persistUser("factory_super_admin"));
        Long pastAdmin = tx(() -> persistUser("factory_super_admin"));
        Long priced = tx(() -> persistUser("factory_super_admin"));
        initiator = tx(() -> persistUser("viewer"));
        var json = new ObjectMapper();
        var reader = new ApprovalWorkflowServiceImpl(definitions, json);
        var nodes = reader.deserializeNodes(canvas.getNodesJson());
        nodes.stream().filter(n -> "a1".equals(n.getId())).findFirst().orElseThrow()
                .setConfig(Map.of("approverRoles", List.of(ROLE), "approverUserIds", List.of(pastAdmin)));
        nodes.stream().filter(n -> "a2".equals(n.getId())).findFirst().orElseThrow()
                .setConfig(Map.of("approverRoles", List.of("finance_manager"), "approverUserIds", List.of(named)));
        canvas.setNodesJson(json.writeValueAsString(nodes));
        canvas.setId(null);
        canvas = definitions.saveAndFlush(canvas);
        var permissions = mock(com.cretas.aims.service.PermissionService.class);
        var visibility = new PriceVisibility(permissions);
        when(permissions.hasPermission(Mockito.any(User.class), Mockito.eq("procurement:purchase_price:view")))
                .thenAnswer(call -> priced.equals(call.getArgument(0, User.class).getId()));
        var readEngine = new WorkflowEngineServiceImpl(instances, histories, reader,
                new com.cretas.aims.service.workflow.SandboxedSpelEvaluator(), null);
        var readController = new WorkflowInstanceController(readEngine, reader, users,
                (MobileService) ReflectionTestUtils.getField(controller, "mobileService"), null, null, null, null);
        ReflectionTestUtils.setField(readController, "priceVisibility", visibility);
        ReflectionTestUtils.setField(readController, "purchaseOrderRepository", purchaseOrders);
        when(permissions.hasPermission(Mockito.any(User.class), Mockito.eq("finance:read_write"))).thenReturn(true);
        var todos = construct(com.cretas.aims.service.oa.MyTodoAggregatorServiceImpl.class,
                Map.of(BigDecimal.class, new BigDecimal("5000")));
        ReflectionTestUtils.setField(todos, "workflowEngineService", readEngine);
        ReflectionTestUtils.setField(todos, "approvalWorkflowService", reader);
        ReflectionTestUtils.setField(todos, "purchaseOrderRepository", purchaseOrders);
        ReflectionTestUtils.setField(todos, "permissionService", permissions);
        ReflectionTestUtils.setField(todos, "priceVisibility", visibility);
        var mobileTodos = new com.cretas.aims.controller.oa.MyTodoController(todos, users);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(readController, mobileTodos).build();

        String[] first = runningPurchaseApproval();
        String[] second = runningPurchaseApproval();
        approve(pastAdmin, first[1], "a1");
        assertThat(decidedNodes(first[1])).containsExactly("a1");
        JsonNode mixed = rows(mvc, named, "pending");
        assertThat(mixed.size()).isEqualTo(2);
        checkAmount(rows(mvc, pastAdmin, "pending"), first, false);
        checkAmount(mixed, first, true);
        checkAmount(mixed, second, false);
        assertThat(mixed.toString()).contains("按权限不显示");
        var cards = json.readTree(mvc.perform(get("/api/mobile/" + factory + "/my-todos")
                        .requestAttr("userId", named)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsByteArray()).required("data");
        assertThat(cards.size()).isEqualTo(2);
        for (var card : cards) {
            if (first[1].equals(card.required("instanceId").asText())) {
                assertThat(card.required("amount").decimalValue()).isEqualByComparingTo("1234");
            } else {
                assertThat(card.required("instanceId").asText()).isEqualTo(second[1]);
                assertThat(card.hasNonNull("amount")).isFalse();
                assertThat(card.required("needDetail").asBoolean()).isTrue();
            }
        }
        JsonNode past = rows(mvc, approverA, "pending");
        assertThat(past.size()).isEqualTo(1);
        checkAmount(past, second, true);
        checkAmount(rows(mvc, pastAdmin, "acted"), first, false);
        assertThat(rows(mvc, initiator, "pending").size()).isZero();
        checkAmount(rows(mvc, initiator, "my-created"), first, false);
        checkAmount(rows(mvc, priced, "pending"), first, true);

        approve(named, first[1], "a2");
        assertThat(decidedNodes(first[1])).containsExactly("a1", "a2");
        assertThat(rows(mvc, named, "pending").toString()).doesNotContain(first[1]);
        checkAmount(rows(mvc, named, "acted"), first, false);
        // 即使终态行残留 a2 也不能放行。正常 pending SQL 已排除终态，另测同一行判据。
        var closed = instances.findById(first[1]).orElseThrow();
        assertThat(closed.getStatus()).isEqualTo(InstanceStatus.APPROVED);
        closed.setCurrentNodeIds(List.of("a2"));
        assertThat(ApprovalNodeAccess.showPurchaseAmounts(closed, named, "factory_super_admin",
                false, new HashMap<>(), reader)).isFalse();
    }

    @Test
    void twoConcurrentApprovalsOfTheSameNodeApproveOnlyThatNode() throws Exception {
        String[] ids = runningPurchaseApproval();
        String orderId = ids[0];
        String instanceId = ids[1];

        CountDownLatch rowLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        List<String> outcomes = new CopyOnWriteArrayList<>();
        int maxWaiting = 0;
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

            List<Future<?>> racers = new ArrayList<>();
            for (Long user : List.of(approverA, approverB)) {
                racers.add(pool.submit(() -> outcomes.add(outcome(user, instanceId, "a1"))));
            }
            // 两人都已过锁外预检、都卡在采购单行锁上, 才放锁 —— 否则「并发」可能退化成先后两次
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                maxWaiting = Math.max(maxWaiting, sessionsWaitingOnPurchaseOrderLock());
                if (maxWaiting >= 2 || !outcomes.isEmpty()) {
                    break;
                }
                Thread.sleep(50);
            }
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            for (Future<?> f : racers) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        ApprovalWorkflowInstance after = instances.findById(instanceId).orElseThrow();
        String poStatus = jdbc.queryForObject("select status from purchase_orders where id = ?", String.class, orderId);
        System.out.println("R1-OBSERVE approval-center concurrent: waiting=" + maxWaiting + " outcomes=" + outcomes
                + " status=" + after.getStatus() + " nodes=" + after.getCurrentNodeIds()
                + " decided=" + decidedNodes(instanceId) + " po=" + poStatus);
        // 仪器自检: 两个会话真的同时卡在行锁上 (否则这次没有量到并发)
        assertThat(maxWaiting).as("两个审批请求都应卡在采购单行锁上").isEqualTo(2);
        assertThat(outcomes).hasSize(2);
        assertThat(outcomes).containsExactlyInAnyOrder("OK", "HTTP409_OA_TASK_NODE_CHANGED");
        assertThat(after.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(after.getCurrentNodeIds()).containsExactly("a2");
        assertThat(decidedNodes(instanceId)).containsExactly("a1");
        assertThat(poStatus).isEqualTo(PurchaseOrderStatus.WORKFLOW_RUNNING.name());
    }

    @Test
    void aCorrectExpectedNodeAloneSucceedsLevelByLevel() {
        String[] ids = runningPurchaseApproval();
        String orderId = ids[0];
        String instanceId = ids[1];

        assertThat(approve(approverA, instanceId, "a1")).containsEntry("workflowStatus", "RUNNING");
        assertThat(instances.findById(instanceId).orElseThrow().getCurrentNodeIds()).containsExactly("a2");

        // 拿旧节点重试 → 409, 不批第二级
        assertThatThrownBy(() -> approve(approverB, instanceId, "a1"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo("OA_TASK_NODE_CHANGED");
                });
        assertThat(decidedNodes(instanceId)).containsExactly("a1");

        assertThat(approve(approverB, instanceId, "a2")).containsEntry("workflowStatus", "APPROVED");
        assertThat(instances.findById(instanceId).orElseThrow().getStatus()).isEqualTo(InstanceStatus.APPROVED);
        assertThat(decidedNodes(instanceId)).containsExactly("a1", "a2");
        assertThat(jdbc.queryForObject("select status from purchase_orders where id = ?", String.class, orderId))
                .isEqualTo(PurchaseOrderStatus.FINANCE_APPROVED.name());
    }
    // ===== R1 补: 调拨单走同一条审批中心入口, 节点在调拨单行锁内核对 =====

    /** 已提交的: 调拨单 (已申请) + 经真引擎启动的两级审批实例 (停在 a1)。 */
    private String[] runningTransferApproval() {
        String transferId = "TR-" + UUID.randomUUID().toString().substring(0, 8);
        String instanceId = tx(() -> {
            com.cretas.aims.entity.inventory.InternalTransfer t = new com.cretas.aims.entity.inventory.InternalTransfer();
            t.setId(transferId);
            t.setTransferNumber("AN-" + transferId);
            t.setTransferType(com.cretas.aims.entity.enums.TransferType.values()[0]);
            t.setSourceFactoryId(factory);
            t.setTargetFactoryId(factory);
            t.setTransferDate(LocalDate.now());
            t.setStatus(com.cretas.aims.entity.enums.TransferStatus.REQUESTED);
            transfers.saveAndFlush(t);
            return engine.startWorkflowIfConfigured(factory, "INVENTORY_TRANSFER", transferId, new HashMap<>(), initiator)
                    .orElseThrow().getId();
        });
        assertThat(instances.findById(instanceId).orElseThrow().getCurrentNodeIds()).containsExactly("a1");
        return new String[] {transferId, instanceId};
    }

    @Test
    void twoConcurrentTransferApprovalsOfTheSameNodeApproveOnlyThatNode() throws Exception {
        String[] ids = runningTransferApproval();
        String transferId = ids[0];
        String instanceId = ids[1];

        CountDownLatch rowLocked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        List<String> outcomes = new CopyOnWriteArrayList<>();
        int maxWaiting = 0;
        try {
            Future<?> holder = pool.submit(() -> tx(() -> {
                jdbc.queryForObject("select id from internal_transfers where id = ? for update", String.class, transferId);
                rowLocked.countDown();
                try {
                    release.await(60, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return null;
            }));
            assertThat(rowLocked.await(30, TimeUnit.SECONDS)).isTrue();

            List<Future<?>> racers = new ArrayList<>();
            for (Long user : List.of(approverA, approverB)) {
                racers.add(pool.submit(() -> outcomes.add(outcome(user, instanceId, "a1"))));
            }
            long deadline = System.currentTimeMillis() + 30_000;
            while (System.currentTimeMillis() < deadline) {
                maxWaiting = Math.max(maxWaiting, sessionsWaitingOnLock("internal_transfers"));
                if (maxWaiting >= 2 || !outcomes.isEmpty()) {
                    break;
                }
                Thread.sleep(50);
            }
            release.countDown();
            holder.get(60, TimeUnit.SECONDS);
            for (Future<?> f : racers) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        ApprovalWorkflowInstance after = instances.findById(instanceId).orElseThrow();
        String status = jdbc.queryForObject("select status from internal_transfers where id = ?", String.class, transferId);
        System.out.println("R1-OBSERVE approval-center transfer concurrent: waiting=" + maxWaiting + " outcomes=" + outcomes
                + " status=" + after.getStatus() + " nodes=" + after.getCurrentNodeIds()
                + " decided=" + decidedNodes(instanceId) + " transfer=" + status);
        assertThat(maxWaiting).as("两个审批请求都应卡在调拨单行锁上").isEqualTo(2);
        assertThat(outcomes).containsExactlyInAnyOrder("OK", "HTTP409_OA_TASK_NODE_CHANGED");
        assertThat(after.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(after.getCurrentNodeIds()).containsExactly("a2");
        assertThat(decidedNodes(instanceId)).containsExactly("a1");
        assertThat(status).isEqualTo(com.cretas.aims.entity.enums.TransferStatus.REQUESTED.name());
    }
}
