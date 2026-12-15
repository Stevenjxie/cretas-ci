package com.cretas.aims.ai.tool.impl.workflow;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowEdge;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.workflow.ApprovalHistory;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierMaterialPurchaseSpecRepository;
import com.cretas.aims.repository.SupplierMaterialRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserAuthorizationState;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.inventory.PurchaseReceiveRecordRepository;
import com.cretas.aims.repository.workflow.ApprovalHistoryRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.impl.PurchaseServiceImpl;
import com.cretas.aims.service.workflow.impl.WorkflowEngineServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B273c: AI 审批工具 → 采购服务 (锁单) → 审批引擎, 操作人的在职状态与角色必须在锁单之后重读。
 *
 * <p>真的: 工具入口 {@code execute}、{@link PurchaseServiceImpl}、{@link WorkflowEngineServiceImpl}; 仓库是内存桩。
 * 并发的造法: 采购单 {@code findByIdAndFactoryIdForUpdate} (锁单那一刻) 触发回调改「库里」的账号状态 ——
 * 等价于锁前读完身份、拿到锁之前, 另一个事务停用了账号或改了角色。工具锁前读到的 User 实体保持旧值
 * (同一事务一级缓存里的旧实体)。锁内重读走标量投影 {@code findAuthorizationState}, 读到的是「库里」的新值。
 */
@DisplayName("B273c AI 审批工具: 审批人身份在锁内重读")
class ApprovalActionExecuteToolActorRelockContractTest {

    private static final String FACTORY = "F006";
    private static final long INITIATOR = 11L;
    private static final long BUYER_MANAGER = 22L;

    private final ApprovalWorkflowInstanceRepository instances = mock(ApprovalWorkflowInstanceRepository.class);
    private final ApprovalHistoryRepository history = mock(ApprovalHistoryRepository.class);
    private final PurchaseOrderRepository orders = mock(PurchaseOrderRepository.class);
    private final UserRepository users = mock(UserRepository.class);

    /** 「库里」此刻的账号状态 (id → 角色/在职); 锁前读到的 User 实体不随它变。 */
    private final Map<Long, UserAuthorizationState> liveRows = new ConcurrentHashMap<>();
    /** 锁单那一刻执行的并发改动 (null = 无并发)。 */
    private Runnable atLock;

    private ApprovalWorkflowInstance instance;
    private PurchaseOrder order;
    private ApprovalActionExecuteTool tool;

    @AfterEach
    void neverLoadsAnInstanceWithoutItsFactory() {
        verify(instances, never()).findById(any());
    }

    @BeforeEach
    void setUp() {
        ApprovalWorkflowService workflows = mock(ApprovalWorkflowService.class);
        ApprovalWorkflow workflow = new ApprovalWorkflow();
        workflow.setId("wf-1");
        workflow.setFactoryId(FACTORY);
        workflow.setNodesJson("nodes");
        workflow.setEdgesJson("edges");
        when(workflows.getById(FACTORY, "wf-1")).thenReturn(Optional.of(workflow));
        when(workflows.deserializeNodes("nodes")).thenReturn(List.of(
                ApprovalWorkflowNode.builder().id("a1").type("approval").label("采购经理")
                        .config(Map.of("approverRoles", List.of("procurement_manager"))).build(),
                ApprovalWorkflowNode.builder().id("end").type("end").build()));
        ApprovalWorkflowEdge edge = new ApprovalWorkflowEdge();
        edge.setId("e1");
        edge.setSource("a1");
        edge.setTarget("end");
        when(workflows.deserializeEdges("edges")).thenReturn(List.of(edge));

        instance = ApprovalWorkflowInstance.builder().id("inst-1").factoryId(FACTORY).workflowId("wf-1")
                .moduleCode("PURCHASE_ORDER").businessEntityId("po-1").status(InstanceStatus.RUNNING)
                .currentNodeIds(new ArrayList<>(List.of("a1"))).contextJson(new HashMap<>())
                .initiatedBy(INITIATOR).initiatedAt(LocalDateTime.now()).build();
        when(instances.findByFactoryIdAndIdIn(FACTORY, List.of("inst-1")))
                .thenAnswer(call -> FACTORY.equals(instance.getFactoryId()) ? List.of(instance) : List.of());
        when(instances.save(any())).thenAnswer(call -> call.getArgument(0));
        when(history.save(any())).thenAnswer(call -> call.getArgument(0));

        WorkflowEngineServiceImpl engine = new WorkflowEngineServiceImpl(instances, history, workflows, null, null);
        // 生产上 Spring 注入 (必需); 手工构造在这里接上
        ReflectionTestUtils.setField(engine, "userRepository", users);
        when(users.findAuthorizationState(anyLong(), anyString()))
                .thenAnswer(call -> FACTORY.equals(call.getArgument(1))
                        ? Optional.ofNullable(liveRows.get(call.<Long>getArgument(0)))
                        : Optional.empty());

        order = new PurchaseOrder();
        order.setId("po-1");
        order.setFactoryId(FACTORY);
        order.setCreatedBy(INITIATOR);
        order.setStatus(PurchaseOrderStatus.WORKFLOW_RUNNING);
        when(orders.findByIdAndFactoryIdForUpdate("po-1", FACTORY)).thenAnswer(call -> {
            if (atLock != null) {
                atLock.run();
            }
            return Optional.of(order);
        });
        when(orders.save(any())).thenAnswer(call -> call.getArgument(0));
        PurchaseOrderItemRepository items = mock(PurchaseOrderItemRepository.class);
        when(items.findByPurchaseOrderId("po-1")).thenReturn(List.of());
        PurchaseServiceImpl purchase = new PurchaseServiceImpl(orders, items,
                mock(PurchaseReceiveRecordRepository.class), mock(SupplierRepository.class),
                mock(RawMaterialTypeRepository.class), mock(MaterialBatchRepository.class),
                mock(BomRecipeItemRepository.class), mock(ArApService.class), mock(ApplicationEventPublisher.class),
                mock(MaterialBatchService.class));
        ReflectionTestUtils.setField(purchase, "workflowEngine", engine);
        ReflectionTestUtils.setField(purchase, "supplierMaterialRepository", mock(SupplierMaterialRepository.class));
        ReflectionTestUtils.setField(purchase, "supplierMaterialPurchaseSpecRepository",
                mock(SupplierMaterialPurchaseSpecRepository.class));
        ReflectionTestUtils.setField(purchase, "approvalWorkflowService", workflows);

        user(INITIATOR, "factory_super_admin");
        user(BUYER_MANAGER, "procurement_manager");

        tool = new ApprovalActionExecuteTool();
        ReflectionTestUtils.setField(tool, "workflowEngine", engine);
        ReflectionTestUtils.setField(tool, "instanceRepository", instances);
        ReflectionTestUtils.setField(tool, "approvalWorkflowService", workflows);
        ReflectionTestUtils.setField(tool, "userRepository", users);
        ReflectionTestUtils.setField(tool, "purchaseService", purchase);
        ReflectionTestUtils.setField(tool, "salesService", mock(SalesService.class));
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().findAndRegisterModules());
    }

    /** 锁前 (工具 check) 读到的实体: 在职 + 给定角色; 「库里」初值相同。 */
    private void user(long id, String role) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, FACTORY)).thenReturn(Optional.of(user));
        liveRows.put(id, new UserAuthorizationState(role, true));
    }

    private JsonNode approveA1() throws Exception {
        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", FACTORY);
        context.put("userId", BUYER_MANAGER);
        // APPROVAL-INTENT-PERM-1203: 工具只认本厂员工主体 (生产里由 JwtAuthInterceptor / 执行上下文给)
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, BUYER_MANAGER, FACTORY, null));
        context.put("userRole", "procurement_manager");
        return new ObjectMapper().readTree(tool.execute(ToolCall.of("t1", "approval_action_execute",
                "{\"instanceId\":\"inst-1\",\"action\":\"APPROVE\",\"expectedNodeId\":\"a1\",\"notes\":\"同意\"}"),
                context));
    }

    private void assertNothingWritten(JsonNode result, String message) {
        assertThat(result.path("success").asBoolean()).as(result.toString()).isFalse();
        assertThat(result.toString()).contains(message);
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instance.getCurrentNodeIds()).containsExactly("a1");
        assertThat(order.getStatus()).isEqualTo(PurchaseOrderStatus.WORKFLOW_RUNNING);
        assertThat(order.getApprovedBy()).isNull();
        verify(instances, never()).save(any());
        verify(history, never()).save(any());
        verify(orders, never()).save(any());
    }

    @Test
    @DisplayName("阳性: 在职且是节点处理人 → 批准成功; 重读发生在锁单之后, 审批记录记的是重读到的角色")
    void activeApproverApprovesAndIdentityIsReloadedAfterTheLock() throws Exception {
        JsonNode result = approveA1();

        assertThat(result.path("success").asBoolean()).as(result.toString()).isTrue();
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.APPROVED);
        assertThat(order.getStatus()).isEqualTo(PurchaseOrderStatus.FINANCE_APPROVED);
        assertThat(order.getApprovedBy()).isEqualTo(BUYER_MANAGER);
        ArgumentCaptor<ApprovalHistory> rows = ArgumentCaptor.forClass(ApprovalHistory.class);
        verify(history, org.mockito.Mockito.atLeastOnce()).save(rows.capture());
        assertThat(rows.getAllValues()).filteredOn(r -> r.getAction() == ApprovalHistory.HistoryAction.APPROVE)
                .singleElement().satisfies(r -> {
                    assertThat(r.getActorId()).isEqualTo(BUYER_MANAGER);
                    assertThat(r.getActorRole()).isEqualTo("procurement_manager");
                });
        // 仪器自检: 重读真的发生, 且在锁单之后
        InOrder sequence = inOrder(orders, users);
        sequence.verify(orders).findByIdAndFactoryIdForUpdate("po-1", FACTORY);
        sequence.verify(users).findAuthorizationState(BUYER_MANAGER, FACTORY);
    }

    @Test
    @DisplayName("阴性 1: 锁前在职、锁单那一刻被停用 → 403, 实例 / 节点 / 采购单 / 审批记录都不动")
    void deactivatedBetweenPreCheckAndLockIsRefused() throws Exception {
        atLock = () -> liveRows.put(BUYER_MANAGER, new UserAuthorizationState("procurement_manager", false));

        assertNothingWritten(approveA1(), "当前账号已停用或不是本工厂的在职账号");
        verify(users).findAuthorizationState(BUYER_MANAGER, FACTORY);
    }

    @Test
    @DisplayName("阴性 1b: 锁单那一刻账号被删除 (查不到) → 403, 什么都没写")
    void removedBetweenPreCheckAndLockIsRefused() throws Exception {
        atLock = () -> liveRows.remove(BUYER_MANAGER);

        assertNothingWritten(approveA1(), "当前账号已停用或不是本工厂的在职账号");
    }

    @Test
    @DisplayName("阴性 2: 锁单那一刻角色被改成非处理人 → 引擎按重读角色拒绝 (403), 什么都没写")
    void roleChangedBetweenPreCheckAndLockIsRefused() throws Exception {
        atLock = () -> liveRows.put(BUYER_MANAGER, new UserAuthorizationState("warehouse_worker", true));

        assertNothingWritten(approveA1(), "您不属于该审批节点的处理角色");
        verify(users).findAuthorizationState(BUYER_MANAGER, FACTORY);
    }

    @Test
    @DisplayName("接线: 引擎的 userRepository 是必需注入 (Spring 缺了启动失败, 不会静默跳过重读)")
    void engineRequiresUserRepositoryInjection() throws Exception {
        Field field = WorkflowEngineServiceImpl.class.getDeclaredField("userRepository");
        Autowired autowired = field.getAnnotation(Autowired.class);
        assertThat(autowired).as("userRepository 必须 @Autowired").isNotNull();
        assertThat(autowired.required()).isTrue();
        assertThat(field.getType()).isEqualTo(UserRepository.class);
    }
}
