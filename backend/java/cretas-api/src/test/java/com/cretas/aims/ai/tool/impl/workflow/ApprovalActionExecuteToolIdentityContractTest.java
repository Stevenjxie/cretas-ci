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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-C: AI 审批工具以执行上下文里的登录人为准, 且与审批中心接口走同一套判定与业务分派。
 * 真工具入口 ({@code execute}) → 真 {@link WorkflowEngineServiceImpl} → 真 {@link PurchaseServiceImpl}, 只有仓库是内存桩。
 */
@DisplayName("SEC-C AI 审批工具身份与分派")
class ApprovalActionExecuteToolIdentityContractTest {

    private static final String FACTORY = "F006";
    private static final long INITIATOR = 11L;
    private static final long BUYER_MANAGER = 22L;
    private static final long CLERK = 33L;
    private static final long FOREIGN_ADMIN = 44L;
    private static final long DISABLED_MANAGER = 55L;

    private final ApprovalWorkflowInstanceRepository instances = mock(ApprovalWorkflowInstanceRepository.class);
    private final ApprovalHistoryRepository history = mock(ApprovalHistoryRepository.class);
    private final PurchaseOrderRepository orders = mock(PurchaseOrderRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final SalesService sales = mock(SalesService.class);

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

        instance = running("PURCHASE_ORDER");
        when(instances.findByFactoryIdAndIdIn(FACTORY, List.of("inst-1")))
                .thenAnswer(call -> FACTORY.equals(instance.getFactoryId()) ? List.of(instance) : List.of());
        when(instances.save(any())).thenAnswer(call -> call.getArgument(0));
        when(history.save(any())).thenAnswer(call -> call.getArgument(0));

        WorkflowEngineServiceImpl engine = new WorkflowEngineServiceImpl(instances, history, workflows, null, null);

        order = new PurchaseOrder();
        order.setId("po-1");
        order.setFactoryId(FACTORY);
        order.setCreatedBy(INITIATOR);
        order.setStatus(PurchaseOrderStatus.WORKFLOW_RUNNING);
        when(orders.findByIdAndFactoryIdForUpdate("po-1", FACTORY)).thenReturn(Optional.of(order));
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

        user(INITIATOR, FACTORY, "factory_super_admin", true);
        user(BUYER_MANAGER, FACTORY, "procurement_manager", true);
        user(CLERK, FACTORY, "operator", true);
        user(FOREIGN_ADMIN, "F001", "factory_super_admin", true);
        user(DISABLED_MANAGER, FACTORY, "procurement_manager", false);

        tool = new ApprovalActionExecuteTool();
        ReflectionTestUtils.setField(tool, "workflowEngine", engine);
        ReflectionTestUtils.setField(tool, "instanceRepository", instances);
        ReflectionTestUtils.setField(tool, "approvalWorkflowService", workflows);
        ReflectionTestUtils.setField(tool, "userRepository", users);
        ReflectionTestUtils.setField(tool, "purchaseService", purchase);
        ReflectionTestUtils.setField(tool, "salesService", sales);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().findAndRegisterModules());
    }

    private ApprovalWorkflowInstance running(String module) {
        return ApprovalWorkflowInstance.builder().id("inst-1").factoryId(FACTORY).workflowId("wf-1")
                .moduleCode(module).businessEntityId("po-1").status(InstanceStatus.RUNNING)
                .currentNodeIds(new ArrayList<>(List.of("a1"))).contextJson(new HashMap<>())
                .initiatedBy(INITIATOR).initiatedAt(LocalDateTime.now()).build();
    }

    private void user(long id, String factoryId, String role, boolean active) {
        User user = new User();
        user.setId(id);
        user.setFactoryId(factoryId);
        user.setRoleCode(role);
        user.setIsActive(active);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, factoryId)).thenReturn(Optional.of(user));
    }

    private JsonNode run(Object userId, String contextRole, String args) throws Exception {
        return invoke(false, userId, contextRole, args);
    }

    private JsonNode invoke(boolean preview, Object userId, String contextRole, String args) throws Exception {
        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", FACTORY);
        context.put("userId", userId);
        context.put("userRole", contextRole);
        // APPROVAL-INTENT-PERM-1203: 工具只认本厂员工主体 (生产里由 JwtAuthInterceptor / 执行上下文给)
        if (userId instanceof Long id) {
            context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, id, FACTORY, null));
        }
        ToolCall call = ToolCall.of("t1", "approval_action_execute", args);
        return new ObjectMapper().readTree(preview ? tool.preview(call, context) : tool.execute(call, context));
    }

    private static String approve(String extra) {
        // SEC-APPROVAL-NODE-1201 R2: 节点必填, 带上待审列表里看到的第一级
        return "{\"instanceId\":\"inst-1\",\"action\":\"APPROVE\",\"expectedNodeId\":\"a1\"" + extra + "}";
    }

    private void assertRefused(JsonNode result, String message) {
        assertThat(result.path("success").asBoolean()).isFalse();
        assertThat(result.toString()).contains(message);
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.RUNNING);
        assertThat(instance.getContextJson()).isEmpty();
        assertThat(order.getStatus()).isEqualTo(PurchaseOrderStatus.WORKFLOW_RUNNING);
        verify(instances, never()).save(any());
        verify(history, never()).save(any());
        verify(orders, never()).save(any());
    }

    @Test
    @DisplayName("阳性: 当前节点的处理人批准 → 流程与采购单一起推进, 历史与采购单记的是登录人")
    void nodeApproverApproves() throws Exception {
        JsonNode result = run(BUYER_MANAGER, "procurement_manager", approve(",\"notes\":\"同意\""));

        assertThat(result.path("success").asBoolean()).as(result.toString()).isTrue();
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.APPROVED);
        // 以前工具直接推进流程, 采购单一直停在 WORKFLOW_RUNNING
        assertThat(order.getStatus()).isEqualTo(PurchaseOrderStatus.FINANCE_APPROVED);
        assertThat(order.getApprovedBy()).isEqualTo(BUYER_MANAGER);
        assertThat(approvalHistory()).allSatisfy(row -> {
            assertThat(row.getActorId()).isEqualTo(BUYER_MANAGER);
            assertThat(row.getActorRole()).isEqualTo("procurement_manager");
        });
        assertThat(instance.getContextJson()).doesNotContainKey("testRun");
    }

    @Test
    @DisplayName("模型参数 / 上下文角色里写别人都不作数: 记的仍是登录人与他账号上的角色")
    void modelSuppliedIdentityIsIgnored() throws Exception {
        run(BUYER_MANAGER, "factory_super_admin",
                approve(",\"approverId\":11,\"userId\":11,\"actorId\":11"));

        assertThat(order.getApprovedBy()).isEqualTo(BUYER_MANAGER);
        assertThat(approvalHistory()).isNotEmpty().allSatisfy(row -> {
            assertThat(row.getActorId()).isEqualTo(BUYER_MANAGER);
            assertThat(row.getActorRole()).isEqualTo("procurement_manager");
        });
    }

    @Test
    @DisplayName("不是当前节点的处理人 → 403 同审批中心的文案, 什么都没写 (上下文角色写超管、参数写处理人都没用)")
    void nonApproverIsRefused() throws Exception {
        assertRefused(run(CLERK, "operator", approve("")), "您不属于当前审批节点的处理角色");
        assertRefused(run(CLERK, "factory_super_admin", approve(",\"approverId\":22")),
                "您不属于当前审批节点的处理角色");
    }

    @Test
    @DisplayName("发起人本人 (超管) 在对话里批自己的采购单 → 按业务服务的四眼策略拒绝, 什么都没写")
    void initiatorCannotApproveOwnOrderThroughAi() throws Exception {
        assertRefused(run(INITIATOR, "factory_super_admin", approve("")), "发起人不能审批自己的采购单");
    }

    @Test
    @DisplayName("别厂账号 / 停用账号 / 没有登录人 → 拒绝, 什么都没写")
    void foreignDisabledOrMissingActorIsRefused() throws Exception {
        assertRefused(run(FOREIGN_ADMIN, "factory_super_admin", approve("")), "当前账号不是本工厂的在职账号");
        assertRefused(run(DISABLED_MANAGER, "procurement_manager", approve("")), "当前账号不是本工厂的在职账号");
        assertRefused(run(null, "factory_super_admin", approve(",\"approverId\":22")), "无法记录审批人");
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAYMENT_REQUEST", "BUDGET", "INVENTORY_ADJUSTMENT", "INVENTORY_TRANSFER"})
    @DisplayName("采购 / 销售以外的单据 → 409 引导去审批中心, 不会只把流程推成已批准")
    void otherModulesAreRefused(String module) throws Exception {
        instance = running(module);
        assertRefused(run(BUYER_MANAGER, "procurement_manager", approve("")), "请在审批中心或对应业务页面审批");
    }

    @Test
    @DisplayName("销售订单走销售业务服务, 审批人是登录人")
    void salesOrderGoesThroughSalesService() throws Exception {
        instance = running("SALES_ORDER");

        JsonNode result = run(BUYER_MANAGER, "procurement_manager", approve(",\"notes\":\"同意\",\"userId\":11"));

        assertThat(result.path("success").asBoolean()).as(result.toString()).isTrue();
        // SEC-XT-FOLLOW F6: 带上看到的节点进锁内核对
        verify(sales).applyWorkflowActionAtNode(FACTORY, "po-1", "inst-1", BUYER_MANAGER, "procurement_manager",
                "a1", ApprovalHistory.HistoryAction.APPROVE, "同意");
        verify(orders, never()).save(any());
    }

    @Test
    @DisplayName("驳回走业务服务: 没写原因 422 不落库, 写了原因流程与采购单一起驳回")
    void rejectGoesThroughBusinessService() throws Exception {
        assertRefused(run(BUYER_MANAGER, "procurement_manager",
                "{\"instanceId\":\"inst-1\",\"action\":\"REJECT\",\"expectedNodeId\":\"a1\"}"), "驳回采购单必须填写原因");

        JsonNode result = run(BUYER_MANAGER, "procurement_manager",
                "{\"instanceId\":\"inst-1\",\"action\":\"REJECT\",\"notes\":\"价格不对\",\"expectedNodeId\":\"a1\"}");
        assertThat(result.path("success").asBoolean()).as(result.toString()).isTrue();
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.REJECTED);
        assertThat(order.getStatus()).isEqualTo(PurchaseOrderStatus.FINANCE_REJECTED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("B787: 预览和执行均按本厂查询，外厂实例与不存在的实例返回完全相同的 404")
    void foreignAndMissingInstancesAreIndistinguishable(boolean preview) throws Exception {
        instance.setFactoryId("F001");
        String missingId = java.util.UUID.randomUUID().toString();
        JsonNode foreign = invoke(preview, BUYER_MANAGER, "procurement_manager", approve(""));
        JsonNode missing = invoke(preview, BUYER_MANAGER, "procurement_manager",
                approve("").replace("inst-1", missingId));

        assertThat(foreign).isEqualTo(missing);
        assertThat(foreign.path("errorCode").asInt()).isEqualTo(404);
        assertRefused(foreign, "工作流实例不存在");
        verify(instances).findByFactoryIdAndIdIn(FACTORY, List.of("inst-1"));
        verify(instances).findByFactoryIdAndIdIn(FACTORY, List.of(missingId));
        verify(instances, never()).findById(any());
        verify(orders, never()).findByIdAndFactoryIdForUpdate(any(), any());
    }

    @Test
    void unexpectedForeignRowIsAlsoHidden() throws Exception {
        instance.setFactoryId("F001");
        when(instances.findByFactoryIdAndIdIn(FACTORY, List.of("inst-1"))).thenReturn(List.of(instance));
        JsonNode result = invoke(true, BUYER_MANAGER, "procurement_manager", approve(""));
        assertThat(result.path("errorCode").asInt()).isEqualTo(404);
        assertRefused(result, "工作流实例不存在");
    }

    @Test
    @DisplayName("B273: 已结束的审批实例 → 409 已结束, 不再推进流程也不动采购单")
    void endedInstanceIsConflict() throws Exception {
        instance = running("PURCHASE_ORDER");
        instance.setStatus(InstanceStatus.APPROVED);
        JsonNode result = run(BUYER_MANAGER, "procurement_manager", approve(",\"notes\":\"同意\""));
        assertThat(result.path("success").asBoolean()).as(result.toString()).isFalse();
        assertThat(result.toString()).contains("工作流实例已结束");
        assertThat(result.toString()).contains("已通过").doesNotContain("APPROVED");
        assertThat(instance.getStatus()).isEqualTo(InstanceStatus.APPROVED);
        assertThat(order.getStatus()).isEqualTo(PurchaseOrderStatus.WORKFLOW_RUNNING);
        verify(instances, never()).save(any());
        verify(history, never()).save(any());
        verify(orders, never()).save(any());
    }

    @Test
    @DisplayName("APPROVAL-INTENT-PERM-1203 P2-2: 已结束的实例, 非参与方只拿 403, 不知道它已结束")
    void endedInstanceIsOnlyForbiddenForNonParticipant() throws Exception {
        instance = running("PURCHASE_ORDER");
        instance.setStatus(InstanceStatus.APPROVED);
        JsonNode result = run(CLERK, "operator", approve(",\"notes\":\"同意\""));
        assertThat(result.path("success").asBoolean()).as(result.toString()).isFalse();
        assertThat(result.toString()).contains("您不属于当前审批节点的处理角色").doesNotContain("已结束");
        verify(instances, never()).save(any());
        verify(history, never()).save(any());
        verify(orders, never()).save(any());
    }

    @Test
    @DisplayName("APPROVAL-INTENT-PERM-1203 P2-2: 运行中的非采购/销售单, 非处理人只拿 403, 不知道是哪类单")
    void otherModuleIsOnlyForbiddenForNonHandler() throws Exception {
        instance = running("QUALITY_DISPOSITION");
        JsonNode result = run(CLERK, "operator", approve(""));
        assertThat(result.toString()).contains("您不属于当前审批节点的处理角色").doesNotContain("审批中心或对应业务页面");
        verify(instances, never()).save(any());
        verify(history, never()).save(any());
    }

    @Test
    @DisplayName("APPROVAL-INTENT-PERM-1203 P1: 平台账号编号恰好等于本厂处理人, 不借用该员工身份")
    void platformAdminWhoseIdCollidesWithTheHandlerIsRefused() throws Exception {
        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", FACTORY);
        context.put("userId", BUYER_MANAGER);
        context.put("userRole", "platform_admin");
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.PLATFORM_ADMIN, BUYER_MANAGER, null, "platform_admin"));
        JsonNode result = new ObjectMapper().readTree(
                tool.execute(ToolCall.of("t-pa", "approval_action_execute", approve(",\"notes\":\"同意\"")), context));
        assertRefused(result, "平台账号不能通过 AI 助手审批");
        verify(users, never()).findByIdAndFactoryId(BUYER_MANAGER, FACTORY);
    }

    private List<ApprovalHistory> approvalHistory() {
        ArgumentCaptor<ApprovalHistory> captor = ArgumentCaptor.forClass(ApprovalHistory.class);
        verify(history, org.mockito.Mockito.atLeastOnce()).save(captor.capture());
        return captor.getAllValues().stream()
                .filter(row -> row.getAction() == ApprovalHistory.HistoryAction.APPROVE).toList();
    }
}
