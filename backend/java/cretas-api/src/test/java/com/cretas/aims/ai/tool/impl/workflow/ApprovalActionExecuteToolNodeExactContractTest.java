package com.cretas.aims.ai.tool.impl.workflow;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.workflow.ApprovalHistoryRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.workflow.impl.WorkflowEngineServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * APPROVAL-INTENT-PERM-1203: AI 审批工具的授权 = 「expectedNodeId 这一个当前节点」的处理人, 预览与执行同一判定。
 *
 * <p>并行审批时实例同时停在 a1 (财务) 与 a2 (采购) 两个节点。只看「任一当前节点」的 canTransition 会让采购经理
 * 拿着 a1 预览出一张确认卡, 直到引擎写入才被拦; 这里要求预览当场 403、业务服务一次都不调。
 *
 * <p>真: 工具、审批引擎 {@link WorkflowEngineServiceImpl}; 桩: 仓库、画布读取、业务服务。
 */
@DisplayName("APPROVAL-INTENT-PERM-1203 AI 审批按节点精确授权")
class ApprovalActionExecuteToolNodeExactContractTest {

    private static final String FACTORY = "F006";
    private static final long FINANCE = 31L;
    private static final long PROCUREMENT = 32L;
    private static final long NAMED = 77L;

    private final ApprovalWorkflowInstanceRepository instances = mock(ApprovalWorkflowInstanceRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final PurchaseService purchase = mock(PurchaseService.class);
    private final SalesService sales = mock(SalesService.class);
    private ApprovalWorkflowInstance instance;
    private WorkflowEngineServiceImpl engine;
    private ApprovalActionExecuteTool tool;

    @AfterEach
    void neverLoadsAnInstanceWithoutItsFactory() {
        verify(instances, never()).findById(any());
    }

    @BeforeEach
    void setUp() {
        ApprovalWorkflowService workflows = mock(ApprovalWorkflowService.class);
        ApprovalWorkflow workflow = new ApprovalWorkflow();
        workflow.setId("wf-p");
        workflow.setFactoryId(FACTORY);
        workflow.setNodesJson("nodes");
        when(workflows.getById(FACTORY, "wf-p")).thenReturn(Optional.of(workflow));
        when(workflows.deserializeNodes("nodes")).thenReturn(List.of(
                ApprovalWorkflowNode.builder().id("a1").type("approval").label("财务审批")
                        .config(Map.of("approverRoles", List.of("finance_manager"))).build(),
                ApprovalWorkflowNode.builder().id("a2").type("approval").label("采购审批")
                        .config(Map.of("approverRoles", List.of("procurement_manager"))).build(),
                ApprovalWorkflowNode.builder().id("a3").type("approval").label("指定人审批")
                        .config(Map.of("approverUserIds", List.of(NAMED))).build(),
                ApprovalWorkflowNode.builder().id("end").type("end").build()));

        instance = ApprovalWorkflowInstance.builder().id("inst-p").factoryId(FACTORY).workflowId("wf-p")
                .moduleCode("PURCHASE_ORDER").businessEntityId("po-p").status(InstanceStatus.RUNNING)
                .currentNodeIds(new ArrayList<>(List.of("a1", "a2"))).contextJson(new HashMap<>())
                .initiatedBy(1L).initiatedAt(LocalDateTime.now()).build();
        when(instances.findByFactoryIdAndIdIn(FACTORY, List.of("inst-p")))
                .thenAnswer(call -> FACTORY.equals(instance.getFactoryId()) ? List.of(instance) : List.of());
        engine = new WorkflowEngineServiceImpl(instances, mock(ApprovalHistoryRepository.class), workflows, null, null);

        user(FINANCE, "finance_manager");
        user(PROCUREMENT, "procurement_manager");

        tool = new ApprovalActionExecuteTool();
        ReflectionTestUtils.setField(tool, "workflowEngine", engine);
        ReflectionTestUtils.setField(tool, "instanceRepository", instances);
        ReflectionTestUtils.setField(tool, "approvalWorkflowService", workflows);
        ReflectionTestUtils.setField(tool, "userRepository", users);
        ReflectionTestUtils.setField(tool, "purchaseService", purchase);
        ReflectionTestUtils.setField(tool, "salesService", sales);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().findAndRegisterModules());
    }

    private void user(long id, String role) {
        User u = new User();
        u.setId(id);
        u.setFactoryId(FACTORY);
        u.setRoleCode(role);
        u.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(u));
        when(users.findByIdAndFactoryId(id, FACTORY)).thenReturn(Optional.of(u));
    }

    private JsonNode call(boolean preview, long userId, String node) throws Exception {
        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", FACTORY);
        context.put("userId", userId);
        // APPROVAL-INTENT-PERM-1203: 工具只认本厂员工主体 (生产里由 JwtAuthInterceptor / 执行上下文给)
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, userId, FACTORY, null));
        String args = "{\"instanceId\":\"inst-p\",\"action\":\"APPROVE\",\"expectedNodeId\":\"" + node + "\"}";
        ToolCall toolCall = ToolCall.of("t-" + userId + node, "approval_action_execute", args);
        return new ObjectMapper().readTree(preview ? tool.preview(toolCall, context) : tool.execute(toolCall, context));
    }

    private static void assertNotHandler(JsonNode result) {
        assertThat(result.path("success").asBoolean()).as(result.toString()).isFalse();
        assertThat(result.path("errorCode").asInt()).as(result.toString()).isEqualTo(403);
        assertThat(result.toString()).contains("您不属于当前审批节点的处理角色");
    }

    @Test
    @DisplayName("阴性: 并行时 a2 的处理人拿 a1 预览 → 当场 403, 不出预览; 执行同样 403; 业务服务零调用")
    void handlerOfAnotherParallelNodeIsRefusedAtPreviewAndExecute() throws Exception {
        assertNotHandler(call(true, PROCUREMENT, "a1"));
        assertNotHandler(call(false, PROCUREMENT, "a1"));
        assertNotHandler(call(true, FINANCE, "a2"));
        verifyNoInteractions(purchase, sales);
        assertThat(instance.getCurrentNodeIds()).containsExactly("a1", "a2");
    }

    @Test
    @DisplayName("阳性: 各自节点的处理人预览自己的节点 → 拿到预览 (只读, 不调业务服务)")
    void handlerOfTheExpectedNodeGetsThePreview() throws Exception {
        JsonNode finance = call(true, FINANCE, "a1");
        assertThat(finance.path("success").asBoolean()).as(finance.toString()).isTrue();
        assertThat(finance.toString()).contains("PREVIEW").contains("财务审批");
        assertThat(finance.path("data").path("currentStatus").asText()).as("确认核对用的改前值").isEqualTo("RUNNING");
        assertThat(finance.path("data").path("currentNodeIds").toString()).isEqualTo("[\"a1\",\"a2\"]");
        JsonNode procurement = call(true, PROCUREMENT, "a2");
        assertThat(procurement.path("success").asBoolean()).as(procurement.toString()).isTrue();
        verifyNoInteractions(purchase, sales);
    }

    @Test
    @DisplayName("canActAtNode: 只看指定的那一个当前节点, 与引擎写入时同一判据, 读不出 / 不在当前 / 无操作人一律 false")
    void canActAtNodeIsNodeExactAndFailClosed() {
        assertThat(engine.canActAtNode(instance, "a1", FINANCE, "finance_manager")).isTrue();
        assertThat(engine.canActAtNode(instance, "a1", PROCUREMENT, "procurement_manager")).isFalse();
        assertThat(engine.canActAtNode(instance, "a3", NAMED, "viewer")).as("a3 不是当前节点").isFalse();
        assertThat(engine.canActAtNode(instance, "ghost", FINANCE, "finance_manager")).isFalse();
        assertThat(engine.canActAtNode(instance, "a1", null, "finance_manager")).as("无操作人不当系统动作放行").isFalse();
        assertThat(engine.canActAtNode(instance, "a1", FINANCE, " ")).isFalse();
        assertThat(engine.canActAtNode(instance, "a1", 1L, "factory_super_admin")).isTrue();

        instance.setCurrentNodeIds(new ArrayList<>(List.of("a3")));
        assertThat(engine.canActAtNode(instance, "a3", NAMED, "viewer")).as("画布按人点名").isTrue();
        assertThat(engine.canActAtNode(instance, "a3", FINANCE, "finance_manager")).isFalse();

        instance.setStatus(InstanceStatus.APPROVED);
        assertThat(engine.canActAtNode(instance, "a3", NAMED, "viewer")).as("已结束的实例").isFalse();
    }
}
