package com.cretas.aims.service.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Comparator;
import java.util.stream.StreamSupport;

/** Identifies the primary port declared in the frozen Workflow node. */
public final class WorkflowPrimaryOutputSnapshot {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WorkflowPrimaryOutputSnapshot() {}

    public static String declaredPort(String nodesJson, String processNodeId) {
        if (nodesJson == null || nodesJson.isBlank() || processNodeId == null) {
            return null;
        }
        try {
            JsonNode nodes = MAPPER.readTree(nodesJson);
            if (nodes == null || !nodes.isArray()) {
                return null;
            }
            var byproducts = WorkflowByproductNodes.byproductMaterialNodeIds(nodesJson);
            for (JsonNode node : nodes) {
                if (processNodeId.equals(node.path("id").asText()) && node.path("data").path("ports").isArray()) {
                    return StreamSupport.stream(node.path("data").path("ports").spliterator(), false)
                            .filter(port -> "OUTPUT".equals(port.path("direction").asText())
                                    && !port.path("id").asText().isBlank()
                                    && port.path("ordinal").isIntegralNumber()
                                    && !byproducts.contains(port.path("materialNodeId").asText()))
                            .min(Comparator.comparingInt((JsonNode port) -> port.path("ordinal").asInt())
                                    .thenComparing(port -> port.path("id").asText()))
                            .map(port -> port.path("id").asText())
                            .orElse(null);
                }
            }
        } catch (JsonProcessingException ignored) {
            // Older snapshots may lack declared ports. The caller can still use materialized ports.
        }
        return null;
    }
}
