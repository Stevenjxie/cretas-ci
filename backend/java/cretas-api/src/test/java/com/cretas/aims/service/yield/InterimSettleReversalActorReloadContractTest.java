package com.cretas.aims.service.yield;

import com.cretas.aims.dto.production.InterimSettleReversalRequestDTO;
import com.cretas.aims.entity.InterimSettleReversalRequest;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.InterimSettleReversalRequestRepository;
import com.cretas.aims.repository.ProductionInterimSettlementRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.UserAuthorizationState;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.cretas.aims.service.yield.impl.InterimSettleReversalRequestServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B273c review (P1-3): 撤销小结的 approve / reject 在任何写入之前按 (审批人, 工厂) 重读账号。
 *
 * <p>逆转 ({@code reverseInterimSettle}) 和申请保存都发生在推进审批流之前, 工厂也可能没有生效的审批流,
 * 所以不能指望审批引擎里的那一处重读; 这里直接走服务入口 approve / reject 验证。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("InterimSettleReversalActorReloadContractTest - 撤销小结审批人写入前重读")
class InterimSettleReversalActorReloadContractTest {

    private static final String FACTORY = "F006";
    private static final String PLAN_ID = "PLAN1";
    private static final String REQ_ID = "req-1";
    private static final Long APPROVER = 99L;
    private static final String FORBIDDEN_MESSAGE = "当前账号已停用或不是本工厂的在职账号";

    @Mock private ProductionPlanRepository planRepository;
    @Mock private ProductionInterimSettlementRepository settlementRepository;
    @Mock private InterimSettleReversalRequestRepository requestRepository;
    @Mock private InterimSettleReversalService reversalService;
    @Mock private WorkflowEngineService workflowEngine;
    @Mock private UserRepository users;

    private InterimSettleReversalRequestServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new InterimSettleReversalRequestServiceImpl(
                planRepository, settlementRepository, requestRepository, reversalService);
        ReflectionTestUtils.setField(service, "workflowEngine", workflowEngine);
        ReflectionTestUtils.setField(service, "userRepository", users);

        ProductionPlan plan = new ProductionPlan();
        plan.setId(PLAN_ID);
        plan.setFactoryId(FACTORY);
        when(planRepository.findByIdAndFactoryId(PLAN_ID, FACTORY)).thenReturn(Optional.of(plan));

        InterimSettleReversalRequest req = InterimSettleReversalRequest.builder()
                .id(REQ_ID)
                .factoryId(FACTORY)
                .productionPlanId(PLAN_ID)
                .sessionSeq(1)
                .settlementPostedAt(LocalDateTime.now().minusHours(2))
                .reason("录错了")
                .status(InterimSettleReversalRequest.Status.PENDING_APPROVAL)
                .requestedBy(7L)
                .requestedAt(LocalDateTime.now().minusMinutes(5))
                .workflowInstanceId("wf-inst-1")
                .build();
        when(requestRepository.findByIdAndFactoryId(REQ_ID, FACTORY)).thenReturn(Optional.of(req));
        when(requestRepository.save(any(InterimSettleReversalRequest.class))).thenAnswer(inv -> inv.getArgument(0));
        when(reversalService.reverseInterimSettle(FACTORY, PLAN_ID, 1, APPROVER)).thenReturn(Map.of());

        ApprovalWorkflowInstance inst = mock(ApprovalWorkflowInstance.class);
        when(inst.getStatus()).thenReturn(ApprovalWorkflowInstance.InstanceStatus.RUNNING);
        when(workflowEngine.getCurrentInstance(FACTORY, "INVENTORY_ADJUSTMENT", REQ_ID)).thenReturn(Optional.of(inst));
    }

    private void liveAccount(String role, boolean active) {
        when(users.findAuthorizationState(APPROVER, FACTORY))
                .thenReturn(Optional.of(new UserAuthorizationState(role, active)));
    }

    private void assertRefusedWithNothingWritten(BusinessException ex, String message) {
        assertThat(ex).as("应被 403 拒绝").isNotNull();
        assertThat(ex.getCode()).isEqualTo(403);
        assertThat(ex.getMessage()).contains(message);
        verify(reversalService, never()).reverseInterimSettle(any(), any(), any(), any());
        verify(requestRepository, never()).save(any());
        verify(workflowEngine, never()).transitionNode(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("正向: 在职财务经理 → 照常执行逆转, 推进审批流用重读出的角色")
    void activeFinanceManagerApproves() {
        // 调用方带进来的是旧角色 factory_super_admin, 账号此刻是 finance_manager: 以重读为准
        liveAccount("finance_manager", true);

        InterimSettleReversalRequestDTO dto = service.approve(REQ_ID, FACTORY, APPROVER, "factory_super_admin");

        assertThat(dto.getStatus()).isEqualTo("EXECUTED");
        verify(users).findAuthorizationState(APPROVER, FACTORY);
        verify(reversalService, times(1)).reverseInterimSettle(FACTORY, PLAN_ID, 1, APPROVER);
        verify(workflowEngine, times(1)).transitionNode(
                "wf-inst-1", APPROVER, "finance_manager", HistoryAction.APPROVE, "撤销小结审批通过");
    }

    @Test
    @DisplayName("阴性 1: 账号已停用 → approve 403 OA_TASK_FORBIDDEN, 不逆转、不保存、不推进")
    void deactivatedApproverIsRefusedOnApprove() {
        liveAccount("finance_manager", false);

        BusinessException ex = catchThrowableOfType(
                () -> service.approve(REQ_ID, FACTORY, APPROVER, "finance_manager"), BusinessException.class);

        assertRefusedWithNothingWritten(ex, FORBIDDEN_MESSAGE);
        assertThat(ex.getErrorCode()).isEqualTo("OA_TASK_FORBIDDEN");
    }

    @Test
    @DisplayName("阴性 1b: 账号不存在 / 不在本厂 (查不到) → approve 403 OA_TASK_FORBIDDEN, 什么都没写")
    void missingApproverIsRefusedOnApprove() {
        when(users.findAuthorizationState(APPROVER, FACTORY)).thenReturn(Optional.empty());

        BusinessException ex = catchThrowableOfType(
                () -> service.approve(REQ_ID, FACTORY, APPROVER, "finance_manager"), BusinessException.class);

        assertRefusedWithNothingWritten(ex, FORBIDDEN_MESSAGE);
        assertThat(ex.getErrorCode()).isEqualTo("OA_TASK_FORBIDDEN");
    }

    @Test
    @DisplayName("阴性 2: 调用方仍带财务经理角色, 账号此刻已改成操作员 → 按重读角色 403, 什么都没写")
    void roleChangedApproverIsRefusedOnApprove() {
        liveAccount("operator", true);

        BusinessException ex = catchThrowableOfType(
                () -> service.approve(REQ_ID, FACTORY, APPROVER, "finance_manager"), BusinessException.class);

        assertRefusedWithNothingWritten(ex, "撤销小结审批需要财务经理或工厂管理员角色");
    }

    @Test
    @DisplayName("阴性 3: 账号已停用 → reject 同样 403 OA_TASK_FORBIDDEN, 不保存、不推进")
    void deactivatedApproverIsRefusedOnReject() {
        liveAccount("finance_manager", false);

        BusinessException ex = catchThrowableOfType(
                () -> service.reject(REQ_ID, FACTORY, "不同意", APPROVER, "finance_manager"), BusinessException.class);

        assertRefusedWithNothingWritten(ex, FORBIDDEN_MESSAGE);
        assertThat(ex.getErrorCode()).isEqualTo("OA_TASK_FORBIDDEN");
    }

    @Test
    @DisplayName("接线: userRepository 是必需注入 (Spring 缺了启动失败, 不会静默跳过重读)")
    void serviceRequiresUserRepositoryInjection() throws Exception {
        Field field = InterimSettleReversalRequestServiceImpl.class.getDeclaredField("userRepository");
        Autowired autowired = field.getAnnotation(Autowired.class);
        assertThat(autowired).as("userRepository 必须 @Autowired").isNotNull();
        assertThat(autowired.required()).isTrue();
        assertThat(field.getType()).isEqualTo(UserRepository.class);
        verifyNoInteractions(users);
    }
}
