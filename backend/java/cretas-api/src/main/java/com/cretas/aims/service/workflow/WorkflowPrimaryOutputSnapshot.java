package com.cretas.aims.service.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Comparator;
import java.util.List;
import java.util.stream.StreamSupport;

/** Identifies the primary port declared in the frozen Workflow node. */
public final class WorkflowPrimaryOutputSnapshot {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private WorkflowPrimaryOutputSnapshot() {}

    public static String declaredPort(String nodesJson, String processNodeId) {
        return declaredOutputs(nodesJson, processNodeId).primaryPortId();
    }

    public record DeclaredOutputs(String primaryPortId, boolean byproductsOnly) {}

    public static DeclaredOutputs declaredOutputs(String nodesJson, String processNodeId) {
        var unknown = new DeclaredOutputs(null, false);
        if (nodesJson == null || nodesJson.isBlank() || processNodeId == null) {
            return unknown;
        }
        try {
            JsonNode nodes = MAPPER.readTree(nodesJson);
            if (nodes == null || !nodes.isArray()) {
                return unknown;
            }
            var byproducts = WorkflowByproductNodes.byproductMaterialNodeIds(nodesJson);
            for (JsonNode node : nodes) {
                if (processNodeId.equals(node.path("id").asText()) && node.path("data").path("ports").isArray()) {
                    List<JsonNode> outputs = StreamSupport.stream(node.path("data").path("ports").spliterator(), false)
                            .filter(port -> "OUTPUT".equals(port.path("direction").asText())
                                    && !port.path("id").asText().isBlank()
                                    && port.path("ordinal").isIntegralNumber())
                            .toList();
                    String primary = outputs.stream()
                            .filter(port -> !byproducts.contains(port.path("materialNodeId").asText()))
                            .min(Comparator.comparingInt((JsonNode port) -> port.path("ordinal").asInt())
                                    .thenComparing(port -> port.path("id").asText()))
                            .map(port -> port.path("id").asText())
                            .orElse(null);
                    return new DeclaredOutputs(primary, primary == null && !outputs.isEmpty());
                }
            }
        } catch (JsonProcessingException ignored) {
            // Older snapshots may lack declared ports. The caller can still use materialized ports.
        }
        return unknown;
    }
}
