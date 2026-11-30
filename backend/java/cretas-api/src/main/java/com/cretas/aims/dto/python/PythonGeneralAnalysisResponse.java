package com.cretas.aims.dto.python;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/** Typed response from Python {@code /api/chat/general-analysis}. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class PythonGeneralAnalysisResponse {

    private boolean success;
    private String error;
    private String answer;
    private String aiAnalysis;
    private String reasoningContent;
    private Boolean thinkingEnabled;
    private String sessionId;
    private Integer messageCount;
    private Integer tokensUsed;
    private String cacheToken;
    private List<Map<String, Object>> insights;
    private List<Map<String, Object>> charts;
    private boolean chartContextHandled;

    @JsonProperty("processing_time_ms")
    private Integer processingTimeMs;

    /** Model calls Python made for this request; null = none (AI-LLM-TOOLS-P01-1130 L2, for ai_audit_logs). */
    private LlmMeta llmMeta;

    /** Per-request aggregate from Python {@code common.llm_turn_usage}; unknown token counts are null, never 0. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LlmMeta {
        private String provider;
        private String model;
        private Integer inputTokens;
        private Integer outputTokens;
        private Long latencyMs;
        private Integer calls;
    }

    public boolean hasAnalysis() {
        return !isBlank(answer) || !isBlank(aiAnalysis);
    }

    public String getEffectiveAnalysis() {
        return !isBlank(aiAnalysis) ? aiAnalysis : answer;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
