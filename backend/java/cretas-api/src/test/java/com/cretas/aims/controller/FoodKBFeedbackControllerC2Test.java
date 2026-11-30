package com.cretas.aims.controller;

import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.api.Test;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FoodKBFeedbackControllerC2Test {
    @Test
    void failedFeedbackAndLogAreNotWrappedAsSuccess() {
        PythonSmartBIClient client = mock(PythonSmartBIClient.class);
        JwtUtil jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken(anyString())).thenReturn(1L);
        Map<String, Object> denied = Map.of("success", false, "reason", "FOOD_KB_WRITES_PAUSED", "status", 503);
        when(client.submitFoodKBFeedback(anyString(), anyMap())).thenReturn(denied);
        when(client.logFoodKBQuery(anyString(), anyMap())).thenReturn(denied);
        FoodKBFeedbackController controller = new FoodKBFeedbackController(client, jwt);
        var feedback = controller.submitFeedback("F_A", new FoodKBFeedbackController.FeedbackSubmitRequest(), "Bearer token").getBody();
        var log = controller.logQuery("F_A", new FoodKBFeedbackController.QueryLogRequest(), "Bearer token").getBody();
        assertThat(feedback.getSuccess()).isFalse();
        assertThat(log.getSuccess()).isFalse();
        assertThat(feedback.getErrorCode()).isEqualTo("FOOD_KB_WRITES_PAUSED");
        assertThat(log.getData()).containsEntry("reason", "FOOD_KB_WRITES_PAUSED");
    }
}
