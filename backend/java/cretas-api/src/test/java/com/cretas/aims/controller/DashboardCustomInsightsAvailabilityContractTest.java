package com.cretas.aims.controller;

import com.cretas.aims.client.AgentInsightsClient;
import com.cretas.aims.service.smartbi.impl.SmartBIServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.time.LocalDate;
import java.util.Map;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class DashboardCustomInsightsAvailabilityContractTest {
    @Test
    void failedUpstreamReturns503AndSuccessfulUpstreamReturnsInsight() throws Exception {
        var service = mock(SmartBIServiceImpl.class, CALLS_REAL_METHODS);
        var client = mock(AgentInsightsClient.class);
        ReflectionTestUtils.setField(service, "agentInsightsClient", client);
        var controller = new SmartBIDashboardController(null, null, null, null, null, null, null, service, null, null);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var start = LocalDate.of(2026, 11, 1);
        var end = LocalDate.of(2026, 11, 3);
        when(client.fetchInsightsCustom("F006", start, end, null))
                .thenThrow(new IOException("Agent insights HTTP 503"))
                .thenReturn(Map.of("source", "llm", "answer", "QA insight"));
        var request = get("/api/mobile/F006/smart-bi/dashboard/executive/insights/custom")
                .param("startDate", start.toString()).param("endDate", end.toString());

        mvc.perform(request).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false));
        mvc.perform(request).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].message").value("QA insight"));
        verify(client, times(2)).fetchInsightsCustom("F006", start, end, null);
    }
}
