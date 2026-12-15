package com.cretas.aims.ai.tool.impl.workflow;

import com.cretas.aims.entity.User;
import com.cretas.aims.entity.workflow.ApprovalHistory;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance.InstanceStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 1551-11: 强制插单要看排进哪条线、挤了谁再批, 且只推进流程会让计划永远待审批、时段永远被占 —— 只能在 OA 审批中心处理 (UrgentInsertServiceImpl#applyWorkflowAction)。
 */
class ApprovalActionExecuteToolForceInsertContractTest {

    private final ApprovalWorkflowInstanceRepository instances = mock(ApprovalWorkflowInstanceRepository.class);

    @AfterEach
    void neverLoadsAnInstanceWithoutItsFactory() {
        verify(instances, never()).findById(any());
    }

    private ApprovalActionExecuteTool tool(ApprovalWorkflowInstance instance, WorkflowEngineService engine) {
        ApprovalActionExecuteTool tool = new ApprovalActionExecuteTool();
        when(instances.findByFactoryIdAndIdIn("F006", java.util.List.of(instance.getId())))
                .thenReturn(java.util.List.of(instance));
        ReflectionTestUtils.setField(tool, "instanceRepository", instances);
        ReflectionTestUtils.setField(tool, "workflowEngine", engine);
        return tool;
    }

    private static ApprovalWorkflowInstance running(String module) {
        return ApprovalWorkflowInstance.builder().id("INST-" + module).factoryId("F006").workflowId("WF")
                .moduleCode(module).businessEntityId("BIZ").status(InstanceStatus.RUNNING)
                .currentNodeIds(new java.util.ArrayList<>(java.util.List.of("N1"))).build();
    }

    // APPROVAL-INTENT-PERM-1203: 工具只认本厂员工主体 (生产里由 JwtAuthInterceptor / 执行上下文给)
    private static final Map<String, Object> CONTEXT = Map.of("userId", 1552L, "userRole", "production_manager",
            com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(
                    com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 1552L, "F006", "production_manager"));

    private static User approver() {
        User approver = new User();
        approver.setId(1552L);
        approver.setFactoryId("F006");
        approver.setRoleCode("production_manager");
        approver.setIsActive(true);
        return approver;
    }

    private static UserRepository usersWith(User user) {
        UserRepository users = mock(UserRepository.class);
        when(users.findByIdAndFactoryId(1552L, "F006")).thenReturn(Optional.of(user));
        return users;
    }

    @Test
    void forceInsertCannotBeApprovedThroughTheAiTool() {
        // 当前节点处理人: 照旧看到「请到审批中心」409 (P2-2 只把身份 / 处理人判定挪到它前面)
        WorkflowEngineService engine = mock(WorkflowEngineService.class);
        ApprovalWorkflowInstance instance = running("FORCE_INSERT");
        User approver = approver();
        when(engine.canTransition(instance, approver)).thenReturn(true);
        ApprovalActionExecuteTool tool = tool(instance, engine);
        ReflectionTestUtils.setField(tool, "userRepository", usersWith(approver));

        assertThatThrownBy(() -> tool.doExecute("F006",
                Map.of("instanceId", "INST-FORCE_INSERT", "action", "APPROVE"), CONTEXT))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo("FORCE_INSERT_APPROVAL_VIA_OA"));
        verify(engine, never()).transitionNode(any(), any(), any(), any(), any());
        verify(engine, never()).transitionNode(any(), any(), any(), any(), any(), any());
        verify(engine, never()).transitionNodeForFactory(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void nonHandlerGetsOnly403BeforeTheModuleConflict() {
        // APPROVAL-INTENT-PERM-1203 P2-2: 同厂非处理人只拿到 403, 不知道这是强制插单
        WorkflowEngineService engine = mock(WorkflowEngineService.class);
        ApprovalWorkflowInstance instance = running("FORCE_INSERT");
        User approver = approver();
        when(engine.canTransition(instance, approver)).thenReturn(false);
        ApprovalActionExecuteTool tool = tool(instance, engine);
        ReflectionTestUtils.setField(tool, "userRepository", usersWith(approver));

        assertThatThrownBy(() -> tool.doExecute("F006",
                Map.of("instanceId", "INST-FORCE_INSERT", "action", "APPROVE"), CONTEXT))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("OA_TASK_FORBIDDEN");
                    assertThat(e.getMessage()).doesNotContain("强制插单");
                });
        verify(engine, never()).transitionNode(any(), any(), any(), any(), any());
        verify(engine, never()).transitionNode(any(), any(), any(), any(), any(), any());
        verify(engine, never()).transitionNodeForFactory(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void otherModulesStillReachTheirBusinessService() throws Exception {
        WorkflowEngineService engine = mock(WorkflowEngineService.class);
        ApprovalWorkflowInstance instance = running("PURCHASE_ORDER");
        User approver = approver();
        UserRepository users = usersWith(approver);
        when(engine.canTransition(instance, approver)).thenReturn(true);
        // APPROVAL-INTENT-PERM-1203: 工具另按 expectedNodeId 精确核对节点处理人
        when(engine.canActAtNode(instance, "N1", 1552L, "production_manager")).thenReturn(true);
        when(engine.getInstance("F006", "INST-PURCHASE_ORDER")).thenReturn(Optional.of(instance));
        PurchaseService purchase = mock(PurchaseService.class);
        ApprovalActionExecuteTool tool = tool(instance, engine);
        ReflectionTestUtils.setField(tool, "userRepository", users);
        ReflectionTestUtils.setField(tool, "purchaseService", purchase);

        tool.doExecute("F006", Map.of("instanceId", "INST-PURCHASE_ORDER", "action", "APPROVE",
                "expectedNodeId", "N1"), CONTEXT);

        // SEC-C: 由业务服务推进 (它自己再调引擎), 工具不再直接推进流程
        // SEC-XT-FOLLOW F6 / SEC-APPROVAL-NODE-1201 R2: 带上用户看到的节点 (必填) 进锁内核对
        verify(purchase).applyWorkflowActionAtNode("F006", "BIZ", "INST-PURCHASE_ORDER", 1552L, "production_manager",
                "N1", ApprovalHistory.HistoryAction.APPROVE, null);
        verify(engine, never()).transitionNode(any(), any(), any(), any(), any());
        verify(engine, never()).transitionNode(any(), any(), any(), any(), any(), any());
        verify(engine, never()).transitionNodeForFactory(any(), any(), any(), any(), any(), any(), any());
    }
}
