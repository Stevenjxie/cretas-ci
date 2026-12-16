package com.cretas.aims.service.workflow;

import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.service.ApprovalWorkflowService;
import lombok.extern.slf4j.Slf4j;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 审批动作和待办读共用节点判据。代办超管、系统动作的写入特例不授予采购价。 */
@Slf4j
public final class ApprovalNodeAccess {
    private ApprovalNodeAccess() {}

    public static List<String> openNodeIds(ApprovalWorkflowInstance instance) {
        if (instance.getStatus() != ApprovalWorkflowInstance.InstanceStatus.RUNNING) return List.of();
        return instance.getCurrentNodeIds() == null ? List.of() : instance.getCurrentNodeIds();
    }

    public static boolean assigned(ApprovalWorkflowNode node, Long actorId, String actorRole) {
        if (node == null) return false;
        if (!"approval".equals(node.getType()) || node.getConfig() == null) {
            return false;
        }
        Object roles = node.getConfig().get("approverRoles");
        if (actorRole != null && roles instanceof List<?> roleList
                && roleList.stream().anyMatch(r -> r != null && actorRole.equals(String.valueOf(r)))) {
            return true;
        }
        Object users = node.getConfig().get("approverUserIds");
        return actorId != null && users instanceof List<?> userList
                && userList.stream().anyMatch(u -> u != null && String.valueOf(actorId).equals(String.valueOf(u)));
    }

    public static boolean showPurchaseAmounts(ApprovalWorkflowInstance instance, Long actorId, String role,
                                              boolean canViewPrices,
                                              Map<String, Map<String, ApprovalWorkflowNode>> cache,
                                              ApprovalWorkflowService definitions) {
        return canViewPrices || isCurrentApprover(instance, actorId, role, cache, definitions);
    }

    /** 只认当前开放的审批节点。actorId 为空时只按岗位匹配，保留 canTransition 的原有口径。 */
    public static boolean isCurrentApprover(ApprovalWorkflowInstance instance, Long actorId, String role,
                                            Map<String, Map<String, ApprovalWorkflowNode>> cache,
                                            ApprovalWorkflowService definitions) {
        List<String> current = openNodeIds(instance);
        if (current.isEmpty()
                || instance.getWorkflowId() == null || role == null || role.isBlank()) return false;
        var nodes = cache.computeIfAbsent(instance.getWorkflowId(),
                id -> loadNodes(definitions, instance.getFactoryId(), id));
        return current.stream()
                .anyMatch(id -> id != null && !id.isBlank() && assigned(nodes.get(id), actorId, role));
    }

    public static Map<String, ApprovalWorkflowNode> loadNodes(ApprovalWorkflowService approvalWorkflowService,
                                                               String factoryId, String workflowId) {
        try {
            var wf = approvalWorkflowService.getById(factoryId, workflowId);
            if (wf.isEmpty()) return Map.of();
            List<ApprovalWorkflowNode> nodes = approvalWorkflowService.deserializeNodes(
                    wf.get().getNodesJson());
            Map<String, ApprovalWorkflowNode> byId = new HashMap<>();
            for (ApprovalWorkflowNode n : nodes) byId.put(n.getId(), n);
            return byId;
        } catch (Exception e) {
            log.warn("loadNodes 失败 (currentNodeLabel 退化为 nodeId) — workflowId={}, error={}",
                    workflowId, e.getMessage());
            return Map.of();
        }
    }
}
