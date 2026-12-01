package com.cretas.aims.ai.audit;

import com.cretas.aims.entity.AIAuditLog;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Copies this thread's {@link AiTurnLlmUsage} / {@link AiTurnToolTrace} into an {@link AIAuditLog} row and
 * consumes them, so a second audit row in the same request does not repeat the same calls
 * (AI-LLM-TOOLS-P01-1130 L2). Nothing recorded = the columns stay null, never 0.
 */
public final class AiTurnAuditFields {

    private static final ObjectMapper JSON = new ObjectMapper();

    private AiTurnAuditFields() { }

    public static AIAuditLog applyAndClear(AIAuditLog row) {
        try {
            AiTurnLlmUsage.Summary usage = AiTurnLlmUsage.snapshot();
            List<AiTurnToolTrace.Entry> tools = AiTurnToolTrace.snapshot();

            Map<String, Long> stages = new LinkedHashMap<>();
            if (usage != null) {
                row.setModelProvider(usage.provider());
                row.setModelName(usage.model());
                row.setInputTokens(usage.inputTokens());
                row.setOutputTokens(usage.outputTokens());
                stages.putAll(usage.stages());
                if (usage.calls() > 0) {
                    stages.put("llmMs", usage.llmLatencyMs());
                }
            }
            if (!tools.isEmpty()) {
                List<Map<String, Object>> list = new ArrayList<>();
                long toolsMs = 0;
                for (AiTurnToolTrace.Entry e : tools) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("tool", e.toolName());
                    item.put("ms", e.durationMs());
                    item.put("status", e.status());
                    list.add(item);
                    toolsMs += e.durationMs();
                }
                row.setToolCalls(write(list));
                stages.put("toolsMs", toolsMs);
            }
            if (!stages.isEmpty()) {
                row.setStageTimings(write(stages));
            }
            return row;
        } finally {
            // consume: a still-open turn restarts empty (a second audit row in the same request gets only
            // what happens after this one); a thread without a turn stays without one
            if (AiTurnLlmUsage.active()) {
                AiTurnLlmUsage.beginTurn();
            }
            if (AiTurnToolTrace.active()) {
                AiTurnToolTrace.beginTurn();
            }
        }
    }

    private static String write(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
