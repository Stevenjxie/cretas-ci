package com.cretas.aims.ai.tool.impl.workflow;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowEdge;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.workflow.ApprovalHistory;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierMaterialPurchaseSpecRepository;
import com.cretas.aims.repository.SupplierMaterialRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.inventory.PurchaseReceiveRecordRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.workflow.ApprovalHistoryRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.inventory.impl.PurchaseServiceImpl;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.workflow.impl.WorkflowEngineServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-XT-FOLLOW F6 (B273 锁内缺口): AI 审批工具把「用户看到的节点」带进锁内, 由引擎核对。
 *
 * <p>真工具入口 ({@code execute}) → 真 {@link PurchaseServiceImpl} / {@link SalesServiceImpl} →
 * 真 {@link WorkflowEngineServiceImpl}; 仓库是内存桩。「并发」的做法: 业务服务锁业务单那一刻,
 * 先让另一次审批 (同样走真工具入口) 跑完并提交, 再继续本次 —— 即本次在锁外看到的是旧节点。
 */
@DisplayName("SEC-XT-FOLLOW F6 AI 审批工具锁内核对节点")
class ApprovalActionExecuteToolNodePinContractTest {

    private static final String FACTORY = "F006";
    private static final long INITIATOR = 11L;
    /** 两级节点都是 procurement_manager: 同一个人对下一级也有权限 (F6 的触发条件)。 */
    private static final long MANAGER = 22L;
    private static final long OTHER_MANAGER = 23L;

    private final ApprovalWorkflowInstanceRepository instances = mock(ApprovalWorkflowInstanceRepository.class);
    private final ApprovalHistoryRepository history = mock(ApprovalHistoryRepository.class);
    private final UserRepository users = mock(UserRepository.class);

    private ApprovalWorkflowInstance instance;
    private PurchaseOrder purchaseOrder;
    private SalesOrder salesOrder;
    private ApprovalActionExecuteTool tool;
    /** 下一次锁业务单时先跑的「另一笔已提交的审批」, 只跑一次。 */
    private Runnable beforeNextLock;

    @AfterEach
    void neverLoadsAnInstanceWithoutItsFactory() {
        verify(instances, never()).findById(any());
    }

    private void setUp(int levels, String module) {
        ApprovalWorkflowService workflows = mock(ApprovalWorkflowService.class);
        ApprovalWorkflow workflow = new ApprovalWorkflow();
        workflow.setId("wf-1");
        workflow.setFactoryId(FACTORY);
        workflow.setNodesJson("nodes");
        workflow.setEdgesJson("edges");
        when(workflows.getById(FACTORY, "wf-1")).thenReturn(Optional.of(workflow));
        List<ApprovalWorkflowNode> nodes = new ArrayList<>();
        List<ApprovalWorkflowEdge> edges = new ArrayList<>();
        for (int i = 1; i <= levels; i++) {
            nodes.add(ApprovalWorkflowNode.builder().id("a" + i).type("approval").label("第" + i + "级采购经理")
                    .config(Map.of("approverRoles", List.of("procurement_manager"))).build());
            ApprovalWorkflowEdge edge = new ApprovalWorkflowEdge();
            edge.setId("e" + i);
            edge.setSource("a" + i);
            edge.setTarget(i == levels ? "end" : "a" + (i + 1));
            edges.add(edge);
        }
        nodes.add(ApprovalWorkflowNode.builder().id("end").type("end").build());
        when(workflows.deserializeNodes("nodes")).thenReturn(nodes);
        when(workflows.deserializeEdges("edges")).thenReturn(edges);

        instance = ApprovalWorkflowInstance.builder().id("inst-1").factoryId(FACTORY).workflowId("wf-1")
                .moduleCode(module).businessEntityId("order-1").status(InstanceStatus.RUNNING)
                .currentNodeIds(new ArrayList<>(List.of("a1"))).contextJson(new HashMap<>())
                .initiatedBy(INITIATOR).initiatedAt(LocalDateTime.now()).build();
        when(instances.findByFactoryIdAndIdIn(FACTORY, List.of("inst-1")))
                .thenAnswer(call -> FACTORY.equals(instance.getFactoryId()) ? List.of(instance) : List.of());
        when(instances.save(any())).thenAnswer(call -> call.getArgument(0));
        when(history.save(any())).thenAnswer(call -> call.getArgument(0));
        WorkflowEngineServiceImpl engine = new WorkflowEngineServiceImpl(instances, history, workflows, null, null);

        // 采购
        purchaseOrder = new PurchaseOrder();
        purchaseOrder.setId("order-1");
        purchaseOrder.setFactoryId(FACTORY);
        purchaseOrder.setCreatedBy(INITIATOR);
        purchaseOrder.setStatus(PurchaseOrderStatus.WORKFLOW_RUNNING);
        PurchaseOrderRepository purchaseOrders = mock(PurchaseOrderRepository.class);
        when(purchaseOrders.findByIdAndFactoryIdForUpdate("order-1", FACTORY))
                .thenAnswer(call -> lockThen(purchaseOrder));
        when(purchaseOrders.save(any())).thenAnswer(call -> call.getArgument(0));
        PurchaseOrderItemRepository items = mock(PurchaseOrderItemRepository.class);
        when(items.findByPurchaseOrderId("order-1")).thenReturn(List.of());
        PurchaseServiceImpl purchase = new PurchaseServiceImpl(purchaseOrders, items,
                mock(PurchaseReceiveRecordRepository.class), mock(SupplierRepository.class),
                mock(RawMaterialTypeRepository.class), mock(MaterialBatchRepository.class),
                mock(BomRecipeItemRepository.class), mock(ArApService.class), mock(ApplicationEventPublisher.class),
                mock(MaterialBatchService.class));
        ReflectionTestUtils.setField(purchase, "workflowEngine", engine);
        ReflectionTestUtils.setField(purchase, "supplierMaterialRepository", mock(SupplierMaterialRepository.class));
        ReflectionTestUtils.setField(purchase, "supplierMaterialPurchaseSpecRepository",
                mock(SupplierMaterialPurchaseSpecRepository.class));
        ReflectionTestUtils.setField(purchase, "approvalWorkflowService", workflows);

        // 销售
        salesOrder = new SalesOrder();
        salesOrder.setId("order-1");
        salesOrder.setFactoryId(FACTORY);
        salesOrder.setCreatedBy(INITIATOR);
        salesOrder.setStatus(SalesOrderStatus.PENDING_FINANCE_REVIEW);
        SalesOrderRepository salesOrders = mock(SalesOrderRepository.class);
        when(salesOrders.findByIdAndFactoryIdForUpdate("order-1", FACTORY)).thenAnswer(call -> lockThen(salesOrder));
        when(salesOrders.save(any())).thenAnswer(call -> call.getArgument(0));
        SalesServiceImpl sales = new SalesServiceImpl(salesOrders, mock(SalesOrderItemRepository.class),
                mock(SalesDeliveryRecordRepository.class), mock(FinishedGoodsBatchRepository.class),
                mock(CustomerRepository.class), mock(ProductTypeRepository.class), mock(ArApService.class),
                mock(ApplicationEventPublisher.class));
        ReflectionTestUtils.setField(sales, "workflowEngine", engine);

        user(INITIATOR, "factory_super_admin");
        user(MANAGER, "procurement_manager");
        user(OTHER_MANAGER, "procurement_manager");

        tool = new ApprovalActionExecuteTool();
        ReflectionTestUtils.setField(tool, "workflowEngine", engine);
        ReflectionTestUtils.setField(tool, "instanceRepository", instances);
        ReflectionTestUtils.setField(tool, "approvalWorkflowService", workflows);
        ReflectionTestUtils.setField(tool, "userRepository", users);
        ReflectionTestUtils.setField(tool, "purchaseService", purchase);
        ReflectionTestUtils.setField(tool, "salesService", sales);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().findAndRegisterModules());
    }

    private <T> Optional<T> lockThen(T order) {
        Runnable competing = beforeNextLock;
        beforeNextLock = null;
        if (competing != null) {
            competing.run();
        }
        return Optional.of(order);
    }

    private void user(long id, String role) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, FACTORY)).thenReturn(Optional.of(user));
    }

    private JsonNode run(long userId, String args) {
        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", FACTORY);
        context.put("userId", userId);
        // APPROVAL-INTENT-PERM-1203: 工具只认本厂员工主体 (生产里由 JwtAuthInterceptor / 执行上下文给)
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, userId, FACTORY, null));
        try {
            return new ObjectMapper().readTree(
                    tool.execute(ToolCall.of("t-" + userId, "approval_action_execute", args), context));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** 用户在待审列表里看到的是第一级 (R2 起节点必填)。 */
    private static final String AT_A1 = ",\"expectedNodeId\":\"a1\"";

    private static String act(String action, String extra) {
        return "{\"instanceId\":\"inst-1\",\"action\":\"" + action + "\",\"notes\":\"意见\"" + extra + "}";
    }

    private List<ApprovalHistory> decisions() {
        ArgumentCaptor<ApprovalHistory> captor = ArgumentCaptor.forClass(ApprovalHistory.class);
        verify(history, atLeast(0)).save(captor.capture());
        return captor.getAllValues().stream()
                .filter(row -> row.getAction() == ApprovalHistory.HistoryAction.APPROVE
                        || row.getAction() == ApprovalHistory.HistoryAction.REJECT)
                .toList();
    }

    private static void assertNotReportedAsDone(JsonNode result) {
        assertThat(result.path("success").asBoolean()).as(result.toString()).isFalse();
        assertThat(result.toString()).doesNotContain("已批准").doesNotContain("已拒绝").doesNotContain("流转到下一节点");
    }

    // ==================== 采购 ====================

    @Test
    @DisplayName("阳性: 两级审批逐级批 → 第一次停在第二级, 第二次 (带看到的第二级节点) 才批完, 采购单通过")
    void normalApprovalSucceedsLevelByLevel() {
        setUp(2, "PURCHASE_ORDER");

        JsonNode first = run(MANAGER, act("APPROVE", AT_A1));
        assertThat(first.path("success").asBoolean()).as(first.toString()).isTrue();
        assertThat(first.toString()).contains("已批准").contains("流转到下一节点");
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instance.getCurrentNodeIds()).containsExactly("a2");

        JsonNode second = run(MANAGER, act("APPROVE", ",\"expectedNodeId\":\"a2\""));
        assertThat(second.path("success").asBoolean()).as(second.toString()).isTrue();
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.APPROVED);
        assertThat(purchaseOrder.getStatus()).isEqualTo(PurchaseOrderStatus.FINANCE_APPROVED);
        assertThat(decisions()).extracting(ApprovalHistory::getNodeId).containsExactly("a1", "a2");
    }

    @Test
    @DisplayName("并发两次批准 (同一人对两级都有权限): 第二次在锁内发现节点已推进 → 409, 第二级没有被批")
    void concurrentSecondApprovalDoesNotApproveNextLevel() {
        setUp(2, "PURCHASE_ORDER");
        JsonNode[] competing = new JsonNode[1];
        beforeNextLock = () -> competing[0] = run(MANAGER, act("APPROVE", AT_A1));

        JsonNode second = run(MANAGER, act("APPROVE", AT_A1));

        System.out.println("F6-OBSERVE purchase concurrent: competing=" + competing[0] + " second=" + second
                + " status=" + instance.getStatus() + " nodes=" + instance.getCurrentNodeIds());
        assertThat(competing[0].path("success").asBoolean()).as(competing[0].toString()).isTrue();
        assertNotReportedAsDone(second);
        assertThat(second.toString()).contains("审批节点已变化");
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instance.getCurrentNodeIds()).containsExactly("a2");
        assertThat(purchaseOrder.getStatus()).isEqualTo(PurchaseOrderStatus.WORKFLOW_RUNNING);
        assertThat(decisions()).extracting(ApprovalHistory::getNodeId).containsExactly("a1");
    }

    @Test
    @DisplayName("AI 重试: 带着看到的第一级节点再发一次, 实例已在第二级 → 409, 不批第二级")
    void retryWithStaleSeenNodeIsConflict() {
        setUp(2, "PURCHASE_ORDER");
        assertThat(run(MANAGER, act("APPROVE", ",\"expectedNodeId\":\"a1\"")).path("success").asBoolean()).isTrue();

        JsonNode retry = run(MANAGER, act("APPROVE", ",\"expectedNodeId\":\"a1\""));

        assertNotReportedAsDone(retry);
        assertThat(retry.toString()).contains("审批节点已变化");
        assertThat(instance.getCurrentNodeIds()).containsExactly("a2");
        assertThat(decisions()).extracting(ApprovalHistory::getNodeId).containsExactly("a1");
    }

    @Test
    @DisplayName("锁内实例已结束: 另一人先批完, 本次驳回 → 409 且不说成功、不报成已批准/已拒绝")
    void endedInsideLockRejectIsConflictNotSuccess() {
        setUp(1, "PURCHASE_ORDER");
        beforeNextLock = () -> run(OTHER_MANAGER, act("APPROVE", AT_A1));

        JsonNode reject = run(MANAGER, act("REJECT", AT_A1));

        System.out.println("F6-OBSERVE purchase ended: reject=" + reject + " status=" + instance.getStatus());
        assertNotReportedAsDone(reject);
        assertThat(reject.toString()).contains("审批已结束").contains("本次操作没有执行");
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.APPROVED);
        assertThat(purchaseOrder.getStatus()).isEqualTo(PurchaseOrderStatus.FINANCE_APPROVED);
        assertThat(decisions()).extracting(ApprovalHistory::getAction)
                .containsExactly(ApprovalHistory.HistoryAction.APPROVE);
    }

    // ==================== SEC-APPROVAL-NODE-1201 R2: 节点必填, 写操作走确认 ====================

    @Test
    @DisplayName("R2 阴性: 模型重试漏带节点 → 不执行 (要求补参并提示重新读当前节点), 第二级没有被批")
    void retryWithoutExpectedNodeDoesNotApproveNextLevel() {
        setUp(2, "PURCHASE_ORDER");
        assertThat(run(MANAGER, act("APPROVE", AT_A1)).path("success").asBoolean()).isTrue();
        assertThat(instance.getCurrentNodeIds()).containsExactly("a2");

        JsonNode retry = run(MANAGER, act("APPROVE", ""));

        System.out.println("R2-OBSERVE omitted node: " + retry);
        assertNotReportedAsDone(retry);
        assertThat(retry.toString()).contains("expectedNodeId").contains("重新查询待审批列表");
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instance.getCurrentNodeIds()).containsExactly("a2");
        assertThat(purchaseOrder.getStatus()).isEqualTo(PurchaseOrderStatus.WORKFLOW_RUNNING);
        assertThat(decisions()).extracting(ApprovalHistory::getNodeId).containsExactly("a1");
    }

    @Test
    @DisplayName("R2 阴性: 节点给了空串 → 400 OA_EXPECTED_NODE_REQUIRED, 不按当前节点猜, 不批")
    void blankExpectedNodeIsRefusedWithReReadHint() {
        setUp(2, "PURCHASE_ORDER");

        JsonNode blank = run(MANAGER, act("APPROVE", ",\"expectedNodeId\":\" \""));

        System.out.println("R2-OBSERVE blank node: " + blank);
        assertNotReportedAsDone(blank);
        assertThat(blank.toString()).contains("重新查询待审批列表");
        assertThat(instance.getCurrentNodeIds()).containsExactly("a1");
        assertThat(decisions()).isEmpty();
    }

    @Test
    @DisplayName("R2: 元数据如实 —— 写 (UPDATE / HIGH / WRITE), 有只读预览; 预览不推进流程、不动业务单")
    void metadataIsAWriteWithAReadOnlyPreview() throws Exception {
        setUp(2, "PURCHASE_ORDER");
        assertThat(tool.getActionType()).isEqualTo(com.cretas.aims.ai.tool.ToolExecutor.ActionType.UPDATE);
        assertThat(tool.getRiskLevel()).isEqualTo(com.cretas.aims.ai.tool.ToolExecutor.RiskLevel.HIGH);
        assertThat(tool.getAccessMode()).isEqualTo(com.cretas.aims.ai.tool.ToolExecutor.AccessMode.WRITE);
        assertThat(tool.supportsPreview()).isTrue();
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) tool.getParametersSchema().get("required");
        assertThat(required).contains("expectedNodeId");

        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", FACTORY);
        context.put("userId", MANAGER);
        // APPROVAL-INTENT-PERM-1203: 工具只认本厂员工主体 (生产里由 JwtAuthInterceptor / 执行上下文给)
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, MANAGER, FACTORY, null));
        JsonNode preview = new ObjectMapper().readTree(
                tool.preview(ToolCall.of("p-1", "approval_action_execute", act("APPROVE", AT_A1)), context));
        System.out.println("R2-OBSERVE preview: " + preview);
        assertThat(preview.toString()).contains("PREVIEW").contains("第1级采购经理");
        assertThat(instance.getCurrentNodeIds()).containsExactly("a1");
        assertThat(purchaseOrder.getStatus()).isEqualTo(PurchaseOrderStatus.WORKFLOW_RUNNING);
        assertThat(decisions()).isEmpty();
    }

    // ==================== 销售 (SalesServiceImpl.applyWorkflowAction 锁内) ====================

    @Test
    @DisplayName("销售并发两次批准: 第二次 409 节点已变化, 第二级没有被批")
    void salesConcurrentSecondApprovalDoesNotApproveNextLevel() {
        setUp(2, "SALES_ORDER");
        JsonNode[] competing = new JsonNode[1];
        beforeNextLock = () -> competing[0] = run(MANAGER, act("APPROVE", AT_A1));

        JsonNode second = run(MANAGER, act("APPROVE", AT_A1));

        System.out.println("F6-OBSERVE sales concurrent: competing=" + competing[0] + " second=" + second
                + " status=" + instance.getStatus() + " nodes=" + instance.getCurrentNodeIds());
        assertThat(competing[0].path("success").asBoolean()).as(competing[0].toString()).isTrue();
        assertNotReportedAsDone(second);
        assertThat(second.toString()).contains("审批节点已变化");
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instance.getCurrentNodeIds()).containsExactly("a2");
        assertThat(salesOrder.getStatus()).isEqualTo(SalesOrderStatus.PENDING_FINANCE_REVIEW);
        assertThat(decisions()).extracting(ApprovalHistory::getNodeId).containsExactly("a1");
    }

    @Test
    @DisplayName("销售锁内实例已结束 (别的事务刚批完): 本次驳回 → 409, 不报成已批准, 销售单不动")
    void salesEndedInsideLockRejectIsConflictNotSuccess() {
        setUp(1, "SALES_ORDER");
        beforeNextLock = () -> {
            instance.setStatus(InstanceStatus.APPROVED);
            instance.setCurrentNodeIds(new ArrayList<>());
        };

        JsonNode reject = run(MANAGER, act("REJECT", AT_A1));

        System.out.println("F6-OBSERVE sales ended: reject=" + reject + " status=" + instance.getStatus());
        assertNotReportedAsDone(reject);
        assertThat(reject.toString()).contains("审批已结束").contains("本次操作没有执行");
        assertThat(salesOrder.getStatus()).isEqualTo(SalesOrderStatus.PENDING_FINANCE_REVIEW);
        assertThat(decisions()).isEmpty();
    }
}
