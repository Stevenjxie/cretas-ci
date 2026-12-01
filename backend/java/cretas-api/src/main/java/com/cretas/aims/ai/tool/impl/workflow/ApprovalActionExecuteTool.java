package com.cretas.aims.ai.tool.impl.workflow;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.workflow.ApprovalHistory;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.workflow.ApprovalWorkflowInstanceRepository;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Sprint 10 Loop 4 — 审批闭环 Tool 2: 执行审批 (APPROVE / REJECT).
 *
 * <p>推进或驳回采购 / 销售订单的审批: 走业务服务的 {@code applyWorkflowAction} (与审批中心接口同一个方法), 不直接推进流程 ——
 * 否则流程显示「已批准」而业务单没动, 也绕过了各业务服务里的本人审批 (四眼) 判断 (SEC-C)。
 * 触发条件: 用户在 Workdesk path A/B 看到待审清单后, 选择具体 instance 做 APPROVE/REJECT.
 *
 * <p><b>幂等性</b> (fool-proof Rule 4): 实例不在 RUNNING 再调返 409; 业务服务锁业务单后再判一次 (已结束 / 节点已变都 409, SEC-XT-FOLLOW F6)。
 *
 * <p><b>用户身份</b>: 只认 context.userId, 角色读本厂账号。
 *
 * <p><b>下一审批人提示</b> (fool-proof Rule 2): 转换完毕后, 找 currentNodeIds 第一个 approval node
 * 的 approverRoles 作为下一审批人 hint, 加进 message.
 *
 * <p>factoryId 隔离豁免说明: doExecute() 使用 fetch-then-verify pattern —
 * (1) {@code instanceRepository.findById(instanceId)} 后紧跟 {@code factoryId equals 校验}
 * (instance.getFactoryId() != factoryId → 403); UUID 全局唯一不会跨工厂误命中.
 * (2) 操作人按 {@code findByIdAndFactoryId} 取, 非本厂账号 403.
 * (3) 业务服务按 factoryId 取业务单.
 * Audit 脚本 (tool-factory-isolation-audit.mjs) 见 findById() pattern 默认 HIGH, 此 Tool 实际
 * 安全 (fetch-then-verify), 故此处显式标注豁免.
 *
 * @since 2026-05-21 (Sprint 10 Loop 4)
 */
@Slf4j
@Component
public class ApprovalActionExecuteTool extends AbstractBusinessTool {

    @Autowired
    private WorkflowEngineService workflowEngine;

    @Autowired
    private ApprovalWorkflowInstanceRepository instanceRepository;

    @Autowired
    private ApprovalWorkflowService approvalWorkflowService;

    @Autowired
    private UserRepository userRepository;

    /** AI 只批这两类: 它们的业务服务有 {@code applyWorkflowAction}, 流程与业务单一起推进。 */
    private static final java.util.Set<String> AI_APPROVABLE_MODULES =
            java.util.Set.of("PURCHASE_ORDER", "SALES_ORDER");

    @Autowired
    @Lazy
    private PurchaseService purchaseService;

    @Autowired
    @Lazy
    private SalesService salesService;

    @Override
    public String getToolName() {
        return "approval_action_execute";
    }

    @Override
    public String getDescription() {
        return "执行审批操作 (批准 / 拒绝). 适用场景: 用户对待审工作流实例做决定 — 批准 / 通过 / 同意 / 驳回 / 拒绝. "
                + "支持采购订单 / 销售订单, 其余单据请在审批中心处理. 幂等: 重复调返 409. 转换完返下一审批人或终态.";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> properties = new HashMap<>();

        Map<String, Object> instanceId = new HashMap<>();
        instanceId.put("type", "string");
        instanceId.put("description",
                "待审批流程单的编号. 可从待审批列表里取得.");
        properties.put("instanceId", instanceId);

        Map<String, Object> action = new HashMap<>();
        action.put("type", "string");
        action.put("description", "审批动作: 'APPROVE' (批准/通过/同意) 或 'REJECT' (拒绝/驳回)");
        action.put("enum", List.of("APPROVE", "REJECT"));
        properties.put("action", action);

        Map<String, Object> notes = new HashMap<>();
        notes.put("type", "string");
        notes.put("description", "审批意见 / 拒绝原因 (R3 dropdown enum or free text)");
        properties.put("notes", notes);

        Map<String, Object> expectedNodeId = new HashMap<>();
        expectedNodeId.put("type", "string");
        expectedNodeId.put("description",
                "用户看到的待审节点编号 (待审批列表里的 currentNodeId). 节点已变化时不会审批下一节点, 会提示刷新.");
        properties.put("expectedNodeId", expectedNodeId);

        schema.put("properties", properties);
        schema.put("required", List.of("instanceId", "action"));
        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return List.of("instanceId", "action");
    }

    @Override
    protected String getParameterQuestion(String paramName) {
        return switch (paramName) {
            case "instanceId" -> "请提供工作流实例 ID (可在 '我待审' 列表中查到).";
            case "action" -> "请选择审批动作: APPROVE (批准) 或 REJECT (拒绝).";
            case "notes" -> "请填写审批意见 (拒绝时建议说明原因).";
            default -> super.getParameterQuestion(paramName);
        };
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId,
                                            Map<String, Object> params,
                                            Map<String, Object> context) throws Exception {
        // 1. 解析参数
        String instanceId = getString(params, "instanceId");
        String actionStr = getString(params, "action");
        String notes = getString(params, "notes");

        if (instanceId == null || instanceId.isBlank()) {
            throw new BusinessException(400, "instanceId 不能为空");
        }
        if (actionStr == null || actionStr.isBlank()) {
            throw new BusinessException(400, "action 不能为空 (APPROVE 或 REJECT)");
        }

        ApprovalHistory.HistoryAction action;
        try {
            action = ApprovalHistory.HistoryAction.valueOf(actionStr.toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "action 必须是 APPROVE 或 REJECT, 实际收到: " + actionStr);
        }
        if (action != ApprovalHistory.HistoryAction.APPROVE
                && action != ApprovalHistory.HistoryAction.REJECT) {
            throw new BusinessException(400, "action 只支持 APPROVE / REJECT, 当前: " + action);
        }

        // 2. 操作人 = 执行上下文里的已认证用户, 不是模型给的参数
        Long actorId = getUserId(context);
        if (actorId == null) {
            throw new BusinessException(401, "无 userId 上下文, 无法记录审批人");
        }
        // 3. 载入实例并校验
        ApprovalWorkflowInstance instance = instanceRepository.findById(instanceId)
                .orElseThrow(() -> new BusinessException(404, "工作流实例不存在: " + instanceId));

        if (!factoryId.equals(instance.getFactoryId())) {
            throw new BusinessException(403, "工作流实例不属于当前工厂");
        }

        if ("FORCE_INSERT".equals(instance.getModuleCode())) {
            // 1551-11: 强制插单只在 OA 审批中心处理 (要看排进哪条线、挤了谁再批), AI 不直接批。
            throw new BusinessException(409, "强制插单请在审批中心处理，AI 助手不能直接审批")
                    .withCode("FORCE_INSERT_APPROVAL_VIA_OA")
                    .withHint("请到「审批中心 / 我的待办」里找到这张强制插单批准或驳回");
        }

        if (!AI_APPROVABLE_MODULES.contains(instance.getModuleCode())) {
            // 直接推进流程只会让实例「已批准」而业务单 (库存 / 付款 / 会计期间…) 没动, 还绕过业务服务的本人审批判断
            throw new BusinessException(409, "这类单据请在审批中心或对应业务页面审批，AI 助手不能直接审批")
                    .withCode("APPROVAL_VIA_OA")
                    .withHint("请到「审批中心 / 我的待办」或这张单据的业务页面批准或驳回");
        }

        if (instance.getStatus() != ApprovalWorkflowInstance.InstanceStatus.RUNNING) {
            // 幂等: 已 ended → 409 actionHint
            String hint = String.format(
                    "工作流实例已结束 (状态: %s), 不可再审批. instanceId=%s",
                    instance.getStatus(), instanceId);
            throw new BusinessException(409, hint);
        }

        // 4. 必须是本厂在职账号 (角色读账号, 不用上下文里的角色字符串), 且是当前节点的处理人 ——
        //    与审批中心接口同一个判定 (WorkflowInstanceController#executeAction)
        User actor = userRepository.findByIdAndFactoryId(actorId, factoryId)
                .filter(user -> Boolean.TRUE.equals(user.getIsActive()))
                .orElseThrow(() -> new BusinessException(403, "当前账号不是本工厂的在职账号，不能审批")
                        .withCode("OA_TASK_FORBIDDEN"));
        String actorRole = actor.getRoleCode();

        log.info("approval_action_execute - factoryId={}, instanceId={}, actorId={}, actorRole={}, action={}",
                factoryId, instanceId, actorId, actorRole, action);
        if (!workflowEngine.canTransition(instance, actor)) {
            throw new BusinessException(403, "您不属于当前审批节点的处理角色")
                    .withCode("OA_TASK_FORBIDDEN")
                    .withHint("请由当前审批节点的处理人审批，或请工厂管理员在审批流模板里把你的岗位加入当前审批节点");
        }

        // 5. 定下这次批的是哪个节点 (SEC-XT-FOLLOW F6): 用户在待审列表看到的节点优先, 没给就取此刻
        //    本人负责的节点。业务服务锁住业务单后由引擎再核对一次: 并发 / 重试时节点已推进到下一级,
        //    同一个人对下一级也有权限也只会 409, 不会把多级审批压成一步。
        String expectedNodeId = resolveExpectedNode(instance, actorRole, getString(params, "expectedNodeId"));

        // 6. 走业务服务 (与审批中心接口同一个方法): 业务单状态、四眼 / 本人审批策略、驳回必填原因都在那里
        if ("PURCHASE_ORDER".equals(instance.getModuleCode())) {
            purchaseService.applyWorkflowActionAtNode(factoryId, instance.getBusinessEntityId(), instanceId,
                    actorId, actorRole, expectedNodeId, action, notes);
        } else {
            salesService.applyWorkflowActionAtNode(factoryId, instance.getBusinessEntityId(), instanceId,
                    actorId, actorRole, expectedNodeId, action, notes);
        }
        ApprovalWorkflowInstance updated = workflowEngine.getInstance(factoryId, instanceId).orElse(instance);

        // 7. 找下一审批人 / 终态状态 (fool-proof Rule 2 — context 必带)
        Map<String, Object> result = new HashMap<>();
        result.put("instanceId", updated.getId());
        result.put("moduleCode", updated.getModuleCode());
        result.put("businessEntityId", updated.getBusinessEntityId());
        result.put("priorStatus", "RUNNING");
        result.put("currentStatus", updated.getStatus().name());
        result.put("action", action.name());
        result.put("actorId", actorId);
        result.put("actorRole", actorRole);
        result.put("workflowUrl", "/workflow/" + updated.getId());

        String message;
        if (updated.getStatus() == ApprovalWorkflowInstance.InstanceStatus.RUNNING) {
            // 还有下一节点
            String nextNodeLabel = "下一节点";
            List<String> nextApproverRoles = new ArrayList<>();
            if (updated.getCurrentNodeIds() != null && !updated.getCurrentNodeIds().isEmpty()) {
                String nextNodeId = updated.getCurrentNodeIds().get(0);
                result.put("nextNodeId", nextNodeId);
                ApprovalWorkflowNode node = loadNode(factoryId, updated.getWorkflowId(), nextNodeId);
                if (node != null) {
                    if (node.getLabel() != null) {
                        nextNodeLabel = node.getLabel();
                        result.put("nextNodeLabel", nextNodeLabel);
                    }
                    if (node.getConfig() != null) {
                        Object roles = node.getConfig().get("approverRoles");
                        if (roles instanceof List<?> roleList) {
                            for (Object r : roleList) {
                                if (r != null) nextApproverRoles.add(String.valueOf(r));
                            }
                        }
                    }
                }
            }
            result.put("nextApproverRoles", nextApproverRoles);
            message = String.format(
                    "已%s — instance %s (%s/%s). 流转到下一节点: %s%s. 工作流详情: /workflow/%s",
                    action == ApprovalHistory.HistoryAction.APPROVE ? "批准" : "拒绝",
                    updated.getId().substring(0, Math.min(8, updated.getId().length())),
                    updated.getModuleCode(),
                    updated.getBusinessEntityId() != null ? updated.getBusinessEntityId() : "—",
                    nextNodeLabel,
                    nextApproverRoles.isEmpty() ? "" : (" (待 " + String.join("/", nextApproverRoles) + ")"),
                    updated.getId());
        } else {
            message = String.format(
                    "已%s — instance %s (%s/%s) 终态: %s. 工作流详情: /workflow/%s",
                    action == ApprovalHistory.HistoryAction.APPROVE ? "批准" : "拒绝",
                    updated.getId().substring(0, Math.min(8, updated.getId().length())),
                    updated.getModuleCode(),
                    updated.getBusinessEntityId() != null ? updated.getBusinessEntityId() : "—",
                    updated.getStatus().name(),
                    updated.getId());
        }
        result.put("message", message);

        return buildSimpleResult(message, result);
    }

    // ==================== helpers ====================

    private String resolveExpectedNode(ApprovalWorkflowInstance instance, String actorRole, String seenNodeId) {
        List<String> current = instance.getCurrentNodeIds();
        if (seenNodeId != null && !seenNodeId.isBlank()) {
            if (current == null || !current.contains(seenNodeId)) {
                throw WorkflowEngineService.taskNodeChanged();
            }
            return seenNodeId;
        }
        String resolved = workflowEngine.resolveActiveNodeForRole(instance, actorRole);
        if (resolved == null || resolved.isBlank()) {
            throw WorkflowEngineService.taskNodeChanged();
        }
        return resolved;
    }

    private ApprovalWorkflowNode loadNode(String factoryId, String workflowId, String nodeId) {
        try {
            Optional<ApprovalWorkflow> wf = approvalWorkflowService.getById(factoryId, workflowId);
            if (wf.isEmpty()) return null;
            List<ApprovalWorkflowNode> nodes = approvalWorkflowService.deserializeNodes(
                    wf.get().getNodesJson());
            for (ApprovalWorkflowNode n : nodes) {
                if (nodeId.equals(n.getId())) return n;
            }
            return null;
        } catch (Exception e) {
            log.warn("loadNode 失败 - workflowId={}, nodeId={}, err={}", workflowId, nodeId, e.getMessage());
            return null;
        }
    }

    /** spec §8.2 有副作用, 须走 W0 写确认闸 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.WRITE;
    }
}
