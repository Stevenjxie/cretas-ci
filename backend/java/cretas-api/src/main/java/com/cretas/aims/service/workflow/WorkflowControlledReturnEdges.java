package com.cretas.aims.service.workflow;

import com.cretas.aims.dto.ProductProcessWorkflowDTO;

import java.util.Map;
import java.util.List;

/** Narrow graph exception for an explicitly marked defective/rework return input. */
public final class WorkflowControlledReturnEdges {
    private WorkflowControlledReturnEdges() {}

    public static boolean isControlledReturnEdge(ProductProcessWorkflowDTO.Edge edge,
            Map<String, ProductProcessWorkflowDTO.Node> nodesById) {
        if (edge == null || nodesById == null
                || !"output".equals(edge.getSourceHandle())) return false;
        ProductProcessWorkflowDTO.Node source = nodesById.get(edge.getSource());
        ProductProcessWorkflowDTO.Node target = nodesById.get(edge.getTarget());
        if (source == null || target == null || "PROCESS".equals(source.getKind())
                || !"PROCESS".equals(target.getKind()) || !isControlledReturnMaterial(source)
                || target.getData() == null || !(target.getData().get("ports") instanceof List<?> ports)) {
            return false;
        }
        return ports.stream().anyMatch(raw -> raw instanceof Map<?, ?> port
                && edge.getTargetHandle().equals(String.valueOf(port.get("id")))
                && "INPUT".equals(String.valueOf(port.get("direction")))
                && source.getId().equals(String.valueOf(port.get("materialNodeId"))));
    }

    public static boolean isControlledReturnMaterial(ProductProcessWorkflowDTO.Node node) {
        if (node == null || "PROCESS".equals(node.getKind()) || node.getData() == null) return false;
        return Boolean.TRUE.equals(node.getData().get("isDefective"))
                || Boolean.TRUE.equals(node.getData().get("isRework"));
    }

    /** A forward use of a byproduct must remain a required dependency.
     * Only an input pointing back to a process that can reach its producer closes a loop. */
    public static boolean isClosedReturn(ProductProcessWorkflowDTO.Edge input,
            Map<String, ProductProcessWorkflowDTO.Node> nodes, List<ProductProcessWorkflowDTO.Edge> edges) {
        if (!isControlledReturnEdge(input, nodes)) return false;
        var pending = new java.util.ArrayDeque<String>();
        var visited = new java.util.HashSet<String>();
        pending.add(input.getTarget());
        while (!pending.isEmpty()) {
            String id = pending.removeFirst();
            if (!visited.add(id)) continue;
            for (var edge : edges) {
                if (!id.equals(edge.getSource())) continue;
                if (input.getSource().equals(edge.getTarget())) {
                    if ("input".equals(edge.getTargetHandle()) && "PROCESS".equals(nodes.get(id).getKind())) {
                        return true;
                    }
                } else if (nodes.containsKey(edge.getTarget())) {
                    pending.add(edge.getTarget());
                }
            }
        }
        return false;
    }
}
