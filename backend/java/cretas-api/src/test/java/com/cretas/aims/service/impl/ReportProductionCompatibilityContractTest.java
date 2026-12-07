package com.cretas.aims.service.impl;

import com.cretas.aims.ai.tool.impl.report.ReportProductionTool;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReportProductionCompatibilityContractTest {
    @ParameterizedTest
    @CsvSource({
            ",,,,week,2026-11-18,2026-11-25",
            "week,,,,week,2026-11-18,2026-11-25",
            "month,,,,month,2026-10-25,2026-11-25",
            "quarter,,,,quarter,2026-08-25,2026-11-25",
            "year,,,,year,2025-11-25,2026-11-25",
            "today,,,,today,2026-11-25,2026-11-25",
            "week,2026-11-16,2026-11-22,L1,week,2026-11-16,2026-11-22",
            "month,2026-11-16,,L2,month,2026-10-25,2026-11-25",
            "quarter,,2026-11-22,,quarter,2026-08-25,2026-11-25",
            "unexpected,,,,unexpected,2026-11-18,2026-11-25"
    })
    void preservesLegacyQueryAndResponse(String period, String from, String to, String line,
                                       String expectedPeriod, String start, String end) {
        var service = mock(ReportService.class);
        var report = new ReportProductionTool();
        ReflectionTestUtils.setField(report, "reportService", service);
        ReflectionTestUtils.setField(report, "externalIntegrationService", mock(ExternalIntegrationService.class));
        ReflectionTestUtils.setField(report, "clock",
                Clock.fixed(Instant.parse("2026-11-24T16:00:00Z"), ZoneOffset.UTC));
        LocalDate startDate = LocalDate.parse(start);
        LocalDate endDate = LocalDate.parse(end);
        when(service.getProductionReport("F006", startDate, endDate)).thenReturn(Map.of("totalOutput", 7));

        var params = new HashMap<String, Object>();
        if (period != null) params.put("period", period);
        if (from != null) params.put("startDate", from);
        if (to != null) params.put("endDate", to);
        if (line != null) params.put("productionLineId", line);
        Map<String, Object> result = ReflectionTestUtils.invokeMethod(report, "doExecute", "F006", params, Map.of());
        verify(service).getProductionReport("F006", startDate, endDate);
        assertThat(result).containsEntry("period", expectedPeriod).containsEntry("startDate", start)
                .containsEntry("endDate", end).containsEntry("generatedAt", "2026-11-25");
        var expectedConditions = new HashMap<>(Map.of("period", expectedPeriod, "startDate", start, "endDate", end));
        if (line != null) expectedConditions.put("productionLineId", line);
        assertThat(result.get("queryConditions")).isEqualTo(expectedConditions);
        assertThat(((Map<?, ?>) report.getParametersSchema().get("properties")).keySet())
                .noneMatch("productionLineId"::equals);
        assertThat(report.getRequiredPermissions()).containsExactlyInAnyOrder(
                "dashboard:read", "dashboard:read_write", "finance:read", "finance:read_write",
                "inventory:read", "inventory:read_write", "procurement:price:view", "production:read",
                "production:read_write", "quality:read", "quality:read_write", "warehouse:read", "warehouse:read_write");
    }
}
