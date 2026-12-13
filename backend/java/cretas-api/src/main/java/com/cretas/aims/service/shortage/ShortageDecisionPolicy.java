package com.cretas.aims.service.shortage;

import com.cretas.aims.entity.config.ApprovalChainConfig.DecisionType;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowEdge;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.ApprovalWorkflowRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The canvas names the sole signer. The shortage action itself remains the audit record. */
@Component
@RequiredArgsConstructor
@Slf4j
public class ShortageDecisionPolicy {
    private final ApprovalWorkflowRepository workflows;
    private final UserRepository users;
    private final ObjectMapper mapper;

    public enum Access { LEGACY, ALLOW, DENY }

    public Access access(String factoryId, AuthenticatedActor actor) {
        if (factoryId == null || factoryId.isBlank() || actor == null) return Access.DENY;
        try {
            var active = workflows.findActiveByDecisionType(factoryId, DecisionType.SHORTAGE_DECISION);
            if (active.isEmpty()) return Access.LEGACY;
            if (active.size() != 1 || actor.type() != AuthenticatedActorType.FACTORY_USER
                    || !factoryId.equals(actor.factoryId())) return Access.DENY;
            var flow = active.get(0);
            if (!factoryId.equals(flow.getFactoryId()) || flow.getDecisionType() != DecisionType.SHORTAGE_DECISION
                    || !"published".equals(flow.getPublishStatus()) || !Boolean.TRUE.equals(flow.getEnabled())) {
                return Access.DENY;
            }
            long signer = requireSigner(flow);
            return actor.id() == signer ? Access.ALLOW : Access.DENY;
        } catch (RuntimeException failure) {
            log.warn("Cannot resolve shortage signer for factory {} ({})", factoryId, failure.getClass().getSimpleName());
            return Access.DENY;
        }
    }

    public long requireSigner(ApprovalWorkflow flow) {
        try {
            var nodes = mapper.readerFor(ApprovalWorkflowNode[].class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .<ApprovalWorkflowNode[]>readValue(flow.getNodesJson());
            var edges = mapper.readerFor(ApprovalWorkflowEdge[].class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .<ApprovalWorkflowEdge[]>readValue(flow.getEdgesJson());
            var approvals = Arrays.stream(nodes).filter(n -> "approval".equals(n.getType())).toList();
            if (approvals.size() != 1) throw invalidSigner();
            var approval = approvals.get(0);
            validateRoute(flow.getStartNodeId(), nodes, edges, approval.getId());
            long id = signerId(approval.getConfig());
            users.findByIdAndFactoryId(id, flow.getFactoryId())
                    .filter(u -> Boolean.TRUE.equals(u.getIsActive())).orElseThrow(ShortageDecisionPolicy::invalidSigner);
            return id;
        } catch (JsonProcessingException | IllegalArgumentException | NullPointerException malformed) {
            throw invalidSigner();
        }
    }

    private long signerId(Map<String, Object> config) {
        if (!(config.get("approverUserIds") instanceof List<?> ids) || ids.size() != 1
                || (config.get("approverRoles") != null && !List.of().equals(config.get("approverRoles")))
                || !"block".equals(config.getOrDefault("emptyAction", "block"))
                || !Integer.valueOf(1).equals(config.getOrDefault("requiredApprovers", 1))
                || !"ANY".equals(config.getOrDefault("mode", "ANY"))
                || !"or".equals(config.getOrDefault("approvalMode", "or"))
                || !Set.of("approverUserIds", "approverUserLabels", "approverRoles", "approverRoleLabels",
                        "requiredApprovers", "mode", "approvalMode", "timeoutMinutes", "emptyAction").containsAll(config.keySet())) {
            throw invalidSigner();
        }
        String value = String.valueOf(ids.get(0));
        long id = Long.parseLong(value);
        if (id <= 0 || !Long.toString(id).equals(value)) throw invalidSigner();
        return id;
    }

    // The editor emits either one unconditional end or the approve/reject pair.
    private void validateRoute(String start, ApprovalWorkflowNode[] nodes, ApprovalWorkflowEdge[] edges, String signer) {
        Set<String> ids = new HashSet<>();
        Set<String> ends = new HashSet<>();
        boolean hasStart = false;
        for (var node : nodes) {
            String id = node.getId();
            if (id == null || id.isBlank() || !ids.add(id)) throw invalidSigner();
            switch (node.getType()) {
                case "start" -> {
                    if (!id.equals(start)) throw invalidSigner();
                    hasStart = true;
                }
                case "end" -> ends.add(id);
                case "approval" -> { /* cardinality checked by requireSigner */ }
                default -> throw invalidSigner();
            }
        }
        if (!hasStart || ends.isEmpty() || ends.size() > 2 || edges.length != ends.size() + 1) throw invalidSigner();
        Set<String> conditions = new HashSet<>();
        boolean entered = false;
        for (var edge : edges) {
            String condition = edge.getCondition() == null ? "" : edge.getCondition().trim();
            if (start.equals(edge.getSource()) && signer.equals(edge.getTarget()) && condition.isEmpty()) {
                entered = true;
            } else if (!signer.equals(edge.getSource()) || !ends.remove(edge.getTarget()) || !conditions.add(condition)) {
                throw invalidSigner();
            }
        }
        if (!entered || !ends.isEmpty() || !(conditions.equals(Set.of(""))
                || conditions.equals(Set.of("#decision == 'APPROVE'", "#decision == 'REJECT'")))) throw invalidSigner();
    }

    public static BusinessException invalidSigner() {
        return new BusinessException(400, ErrorMessages.text("shortage.decision.single_signer"))
                .withCode("SHORTAGE_SINGLE_APPROVER_REQUIRED").withHintTarget("nodes");
    }
}
