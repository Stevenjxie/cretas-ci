package com.cretas.aims.controller;

import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.impl.ProcessingServiceImpl;
import com.cretas.aims.service.impl.ReportServiceImpl;
import com.cretas.aims.service.report.impl.ProductionReportServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

import static org.hamcrest.Matchers.contains;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class ReportDashboardTrendValuesContractTest {
    private static final String FACTORY = "F-TREND";

    @Mock ProductionBatchRepository batches;
    @Mock PriceMaskResolver priceMaskResolver;
    @InjectMocks ProcessingServiceImpl processing;

    @Test
    void trendEndpointOmitsMissingDaysAndPreservesMeasuredZeros() throws Exception {
        LocalDate normalDay = LocalDate.now().minusDays(4);
        LocalDate zeroDay = normalDay.plusDays(2);
        var output = Map.of(normalDay.atStartOfDay(), new BigDecimal("120.5"), zeroDay.atStartOfDay(), BigDecimal.ZERO);
        var quality = Map.of(normalDay.atStartOfDay(), new BigDecimal("97.42"), zeroDay.atStartOfDay(), BigDecimal.ZERO);
        var cost = Map.of(normalDay.atStartOfDay(), new BigDecimal("35.2"), zeroDay.atStartOfDay(), BigDecimal.ZERO);
        when(batches.calculateDailyOutput(eq(FACTORY), any(), any())).thenAnswer(call -> output.get(call.getArgument(1)));
        when(batches.calculateDailyYieldRate(eq(FACTORY), any(), any())).thenAnswer(call -> quality.get(call.getArgument(1)));
        when(batches.calculateDailyCost(eq(FACTORY), any(), any())).thenAnswer(call -> cost.get(call.getArgument(1)));

        var production = new ProductionReportServiceImpl(null, null, null, null, null, null,
                null, processing, batches, null, null, null, null, null, null, null);
        var reports = new ReportServiceImpl(null, null, production, null, null);
        var controller = new ReportController(reports, priceMaskResolver, null, null, null);

        var priorRequest = RequestContextHolder.getRequestAttributes();
        try {
            MockMvcBuilders.standaloneSetup(controller).build()
                    .perform(get("/api/mobile/{factoryId}/reports/dashboard/trends", FACTORY).param("period", "week"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.productionTrend[*].date", contains(normalDay.toString(), zeroDay.toString())))
                    .andExpect(jsonPath("$.data.productionTrend[0].output").value(120.5))
                    .andExpect(jsonPath("$.data.productionTrend[1].output").value(0))
                    .andExpect(jsonPath("$.data.qualityTrend[*].date", contains(normalDay.toString(), zeroDay.toString())))
                    .andExpect(jsonPath("$.data.qualityTrend[0].passRate").value(97.42))
                    .andExpect(jsonPath("$.data.qualityTrend[1].passRate").value(0))
                    .andExpect(jsonPath("$.data.costTrend[*].date", contains(normalDay.toString(), zeroDay.toString())))
                    .andExpect(jsonPath("$.data.costTrend[0].totalCost").value(35.2))
                    .andExpect(jsonPath("$.data.costTrend[1].totalCost").value(0))
                    .andExpect(jsonPath("$.data.materialTrend").isEmpty())
                    .andExpect(jsonPath("$.data.equipmentTrend").isEmpty());
        } finally {
            RequestContextHolder.setRequestAttributes(priorRequest);
        }
    }
}
