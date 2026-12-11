package com.cretas.aims.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.cretas.aims.dto.sop.SopAnalysisResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** B683: outer analysisResult.stepCount must follow the nested tool-chain outputs (production shape). */
class SopAnalysisResultConversionContractTest {

    private static Map<String, Object> chain(Map<String, Object> parseData, Map<String, Object> complexityData) {
        return Map.of("success", true, "outputs", Map.of(
                "parseResult", Map.of("success", true, "data", parseData),
                "complexityResult", Map.of("success", true, "data", complexityData)));
    }

    @Test
    void outerStepCountFollowsParsedSteps() {
        Map<String, Object> result = chain(
                Map.of("steps", List.of(Map.of("n", 1), Map.of("n", 2), Map.of("n", 3)), "stepCount", 3),
                Map.of("level", 1, "reason", "r", "stepCount", 3, "qualityCheckCount", 1,
                        "skillRequired", 2, "specialEquipment", false, "estimatedMinutes", 18));
        SopAnalysisResult out = SopController.convertToAnalysisResult(result, "u", "SKU");
        assertEquals(3, out.getStepCount());
        assertEquals(3, out.getProcessingSteps().size());
        assertEquals(1, out.getComplexityLevel());
        assertEquals(1, out.getQualityCheckCount());
        assertEquals(18, out.getEstimatedMinutes());
    }

    @Test
    void fallsBackToComplexityStepCountWhenNoSteps() {
        SopAnalysisResult out = SopController.convertToAnalysisResult(
                chain(Map.of(), Map.of("stepCount", 4)), "u", "SKU");
        assertEquals(4, out.getStepCount());
    }

    @Test
    void parseFailureKeepsStepCountNull() {
        SopAnalysisResult out = SopController.convertToAnalysisResult(
                Map.of("success", false, "error", "x", "failedStep", "sop_parse_document"), "u", "SKU");
        assertNull(out.getStepCount());
    }

    @Test
    void emptyStepsAreNullNotZero() {
        SopAnalysisResult out = SopController.convertToAnalysisResult(
                chain(Map.of("steps", List.of()), Map.of("stepCount", 0)), "u", "SKU");
        assertNull(out.getStepCount());
    }
}
