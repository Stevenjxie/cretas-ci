package com.cretas.aims.service;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.RequestLocaleContext;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class LocalModelUnavailableContractTest {
    @Test
    void pythonAnalysisFailureKeepsCodeAndUsesItalian() throws java.io.IOException {
        var service = new AIAnalysisService();
        var python = mock(PythonSmartBIClient.class);
        ReflectionTestUtils.setField(service, "pythonSmartBIClient", python);
        when(python.analyzeGeneral(eq("F006"), eq("42"), any()))
                .thenThrow(new java.io.IOException("private upstream detail"));
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            var result = service.analyzeCost("F006", 42L, "batch-7", Map.of("totalCost", 12),
                    null, "Cost", false, 50);
            verify(python).analyzeGeneral(eq("F006"), eq("42"), any());
            assertEquals(false, result.get("success"));
            assertEquals("AI_UNAVAILABLE", result.get("errorCode"));
            assertEquals("Il servizio AI è temporaneamente non disponibile. Riprova più tardi.", result.get("error"));
        }
    }

    @Test
    void unavailableDoesNotRetryViaGeneralAnalysis() {
        var service = new AIAnalysisService();
        var pythonClient = mock(PythonSmartBIClient.class);
        ReflectionTestUtils.setField(service, "pythonSmartBIClient", pythonClient);
        var model = mock(PythonLLMClient.class);
        ReflectionTestUtils.setField(service, "pythonLLMClient", model);
        var config = mock(DashScopeConfig.class);
        ReflectionTestUtils.setField(service, "dashScopeConfig", config);
        when(config.isAvailable()).thenReturn(true);
        var migration = new DashScopeConfig.MigrationConfig();
        migration.setCostAnalysis(true);
        when(config.getMigration()).thenReturn(migration);
        var unavailable = new BusinessException(503, "unavailable")
                .withCode("LOCAL_MODEL_UNAVAILABLE");
        when(model.chat(anyString(), anyString())).thenThrow(unavailable);
        assertSame(unavailable, assertThrows(BusinessException.class,
                () -> service.analyzeCost("F006", 42L, "batch-7", Map.of("totalCost", 12),
                        null, "Cost", false, 50)));
        verify(model).chat(anyString(), anyString());
        verifyNoInteractions(pythonClient);
    }
}
