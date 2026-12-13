package com.cretas.aims.service.smartbi.impl;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.controller.SmartBIAnalysisController;
import com.cretas.aims.dto.smartbi.DateRange;
import com.cretas.aims.dto.smartbi.ExcelParseResponse;
import com.cretas.aims.dto.smartbi.IntentResult;
import com.cretas.aims.dto.smartbi.MetricResult;
import com.cretas.aims.dto.smartbi.NLQueryRequest;
import com.cretas.aims.entity.smartbi.SmartBiExcelUpload;
import com.cretas.aims.entity.smartbi.SmartBiFinanceData;
import com.cretas.aims.entity.smartbi.SmartBiSalesData;
import com.cretas.aims.entity.smartbi.enums.RecordType;
import com.cretas.aims.entity.smartbi.enums.SmartBIIntent;
import com.cretas.aims.i18n.ChatReadMessages;
import com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiExcelUploadRepository;
import com.cretas.aims.repository.smartbi.SmartBiFinanceDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiQueryHistoryRepository;
import com.cretas.aims.repository.smartbi.SmartBiSalesDataRepository;
import com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.service.smartbi.ExcelDataPersistenceService.DataType;
import com.cretas.aims.service.smartbi.SmartBIIntentService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FinanceProfitAvailabilityContractTest {
    @org.junit.jupiter.api.AfterEach
    void clearRequestContext() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }
    private static final String FACTORY = "F006";
    private static final LocalDate OCT = LocalDate.of(2026, 10, 1);
    private static final LocalDate NOV = OCT.plusMonths(1);
    private static final LocalDate END = NOV.withDayOfMonth(30);
    private final SmartBiSalesDataRepository sales = mock(SmartBiSalesDataRepository.class);
    private final SmartBiFinanceDataRepository finance = mock(SmartBiFinanceDataRepository.class);
    private final FinanceAnalysisServiceImpl analysis = new FinanceAnalysisServiceImpl(finance, sales, null, null, null);

    @Test
    void uploadedProfitMetricsAndTrendReportAnUnknownCost() {
        var october = sale(OCT, "200", new BigDecimal("-120"));
        var november = sale(NOV, "100", BigDecimal.ZERO);
        when(sales.findByFactoryIdAndOrderDateBetween(FACTORY, OCT, END)).thenReturn(List.of(october, november));
        when(sales.findByFactoryIdAndOrderDateBetween(FACTORY, OCT, NOV.minusDays(1))).thenReturn(List.of(october));

        var points = analysis.getProfitTrendChart(FACTORY, OCT, END, "MONTH").getData();
        assertThat(points).hasSize(2);
        assertThat(points.getFirst()).containsEntry("grossProfit", new BigDecimal("80.00"))
                .containsEntry("cost", new BigDecimal("120.00")).containsEntry("netProfit", null);
        assertThat(points.getLast()).containsEntry("revenue", new BigDecimal("100.00")).containsEntry("cost", null)
                .containsEntry("grossProfit", null).containsEntry("grossMargin", null).containsEntry("netProfit", null);
        assertThat(metric(analysis.getProfitMetrics(FACTORY, OCT, END), "GROSS_PROFIT")).isNull();
        assertThat(metric(analysis.getProfitMetrics(FACTORY, OCT, END), "ROI")).isNull();
        assertThat(metric(analysis.getProfitMetrics(FACTORY, OCT, NOV.minusDays(1)), "GROSS_PROFIT"))
                .isEqualByComparingTo("80");

    }

    @Test
    void costOnlyMonthMarksMatchedGrossProfitAndRoiYellow() {
        stubOctoberRevenueAndOctoberNovemberCosts();

        var metrics = analysis.getProfitMetrics(FACTORY, OCT, END);
        assertThat(metric(metrics, "GROSS_PROFIT")).isEqualByComparingTo("80");
        assertThat(metric(metrics, "ROI")).isEqualByComparingTo("66.67");
        assertThat(metrics.stream().filter(m -> List.of("GROSS_PROFIT", "GROSS_MARGIN", "ROI").contains(m.getMetricCode())))
                .hasSize(3).allSatisfy(m -> {
                    assertThat(m.getAlertLevel()).isEqualTo("YELLOW");
                    assertThat(m.getCostOnlyPeriods()).containsExactly("2026-11");
                });

        var october = analysis.getProfitMetrics(FACTORY, OCT, NOV.minusDays(1));
        assertThat(october.stream().filter(m -> "GROSS_PROFIT".equals(m.getMetricCode())).findFirst().orElseThrow()
                .getAlertLevel()).isEqualTo("GREEN");
    }

    @Test
    void unifiedEntryKeepsUploadedProfitCoverageAndRecordsUsage() throws Exception {
        stubOctoberRevenueAndOctoberNovemberCosts();
        var usage = mock(SmartBiUsageRecordRepository.class);
        var history = mock(SmartBiQueryHistoryRepository.class);
        when(usage.countTodayUsage(eq(FACTORY), any())).thenReturn(0L);
        var smartBi = new SmartBIServiceImpl(null, null, null, analysis, null, null, null, null, usage,
                mock(SmartBiBillingConfigRepository.class), history,
                sales, new ObjectMapper().findAndRegisterModules());
        var controller = new SmartBIAnalysisController(null, null, null, analysis, null, null, null, smartBi);
        var prices = mock(InsightPriceAccess.class);
        when(prices.current(FACTORY)).thenReturn(true);
        when(prices.currentUpload(FACTORY)).thenReturn(true);
        ReflectionTestUtils.setField(controller, "insightPrices", prices);
        var rows = mock(com.cretas.aims.security.BusinessRowScope.class);
        when(rows.recordCreatorIds(FACTORY)).thenReturn(null);
        var secrets = mock(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.class);
        when(secrets.forCurrentCaller(FACTORY)).thenReturn(com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.Excluded.NONE);
        var tool = new com.cretas.aims.ai.tool.impl.report.ReportUploadedGrossProfitTool();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(tool, "analysis", analysis);
        ReflectionTestUtils.setField(tool, "prices", prices);
        ReflectionTestUtils.setField(tool, "rows", rows);
        ReflectionTestUtils.setField(tool, "secrets", secrets);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        var collector = mock(com.cretas.aims.service.execution.StreamTurnCollector.class);
        when(collector.route(any())).thenReturn(com.cretas.aims.service.execution.StreamTurnCollector.Route.STREAM);
        when(collector.collect(eq(FACTORY), any(), eq(1L), eq("finance_manager"))).thenAnswer(call -> {
            var incoming = call.<com.cretas.aims.dto.ai.IntentExecuteRequest>getArgument(1);
            var params = Map.of("startDate", incoming.getContext().get("startDate"), "endDate", incoming.getContext().get("endDate"));
            var toolCall = com.cretas.aims.ai.dto.ToolCall.of("1", tool.getToolName(), mapper.writeValueAsString(params));
            String raw;
            try (var uploadScope = com.cretas.aims.service.execution.UploadedToolScope.open()) {
            raw = com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.invoke(
                    com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Invocation.of(
                            com.cretas.aims.ai.tool.gateway.ToolInvocationEntry.Site.GOVERNED_GATEWAY,
                            tool, toolCall, Map.of("factoryId",FACTORY,"userId",1L,"userRole","finance_manager"))
                            .confirmRequired(new com.cretas.aims.ai.tool.WriteGuardService(), Map.of())
                            .role(java.util.Optional::empty));
            }
            String answer = mapper.readTree(raw).findValue("message").asText();
            return com.cretas.aims.dto.ai.IntentExecuteResponse.builder().status("SUCCESS")
                    .metadata(java.util.Map.of("toolName", "report_sheet_gross_profit")).formattedText(answer).build();
        });
        var unified = new com.cretas.aims.service.impl.IntentExecutorServiceImpl(null, null, null,
                mock(com.cretas.aims.service.ConversationMemoryService.class));
        ReflectionTestUtils.setField(unified, "streamTurnCollector", collector);
        ReflectionTestUtils.setField(controller, "intentExecutorService", unified);
        var servletRequest = new org.springframework.mock.web.MockHttpServletRequest();
        servletRequest.setAttribute(com.cretas.aims.security.AuthenticatedActor.REQUEST_ATTRIBUTE,
                new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER,
                        1L, FACTORY, "finance_manager"));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(servletRequest));

        var query = NLQueryRequest.builder().query("按上传的表查看毛利").startDate(OCT).endDate(END).build();
        String warning = ChatReadMessages.text("finance.costOnlyPeriods", "2026-11");
        assertThat(controller.query(FACTORY, query).getBody().getData().getResponseText())
                .contains("按上传的财务/销售表计算", warning, "80.00");
        query.setEndDate(NOV.minusDays(1));
        assertThat(controller.query(FACTORY, query).getBody().getData().getResponseText())
                .contains("按上传的财务/销售表计算", "80.00");
        query.setStartDate(LocalDate.of(2027, 1, 1));
        query.setEndDate(LocalDate.of(2027, 1, 31));
        assertThat(controller.query(FACTORY, query).getBody().getData().getResponseText())
                .contains("暂无法计算毛利").doesNotContain("0.00");
        verify(usage, org.mockito.Mockito.times(3)).save(any());
        verify(history, org.mockito.Mockito.times(3)).save(any());
    }

    private void stubOctoberRevenueAndOctoberNovemberCosts() {
        var octoberRevenue = SmartBiFinanceData.builder().recordType(RecordType.REVENUE).recordDate(OCT)
                .category("营业收入").actualAmount(new BigDecimal("200")).uploadId(1L).build();
        var octoberCost = SmartBiFinanceData.builder().recordType(RecordType.COST).recordDate(OCT)
                .totalCost(new BigDecimal("120")).uploadId(2L).build();
        var novemberCost = SmartBiFinanceData.builder().recordType(RecordType.COST).recordDate(NOV)
                .totalCost(new BigDecimal("50")).uploadId(2L).build();
        when(finance.findByFactoryIdAndRecordTypeAndRecordDateBetween(FACTORY, RecordType.REVENUE, OCT, END))
                .thenReturn(List.of(octoberRevenue));
        when(finance.findByFactoryIdAndRecordTypeAndRecordDateBetween(FACTORY, RecordType.COST, OCT, END))
                .thenReturn(List.of(octoberCost, novemberCost));
        when(finance.findByFactoryIdAndRecordTypeAndRecordDateBetween(FACTORY, RecordType.REVENUE, OCT, NOV.minusDays(1)))
                .thenReturn(List.of(octoberRevenue));
        when(finance.findByFactoryIdAndRecordTypeAndRecordDateBetween(FACTORY, RecordType.COST, OCT, NOV.minusDays(1)))
                .thenReturn(List.of(octoberCost));
    }

    @Test
    void financeRevenueWithoutCostOrNetIncomeRemainsIncomplete() {
        var revenue = SmartBiFinanceData.builder().recordType(RecordType.REVENUE).recordDate(OCT)
                .category("营业收入").actualAmount(new BigDecimal("100")).uploadId(1L).build();
        when(finance.findByFactoryIdAndRecordTypeAndRecordDateBetween(FACTORY, RecordType.REVENUE, OCT, END))
                .thenReturn(List.of(revenue));

        assertThat(analysis.getProfitTrendChart(FACTORY, OCT, END, "MONTH").getData().getFirst())
                .containsEntry("revenue", new BigDecimal("100.00")).containsEntry("cost", null)
                .containsEntry("grossProfit", null).containsEntry("netProfit", null);
        assertThat(metric(analysis.getProfitMetrics(FACTORY, OCT, END), "NET_PROFIT")).isNull();
    }

    @Test
    void excelPersistenceDistinguishesAnEmptyCostCellFromExplicitZero() {
        var uploads = mock(SmartBiExcelUploadRepository.class);
        when(uploads.save(any())).thenAnswer(call -> {
            SmartBiExcelUpload upload = call.getArgument(0);
            upload.setId(31L);
            return upload;
        });
        var excel = new ExcelDataPersistenceServiceImpl(sales, finance, uploads);
        var response = ExcelParseResponse.builder().rowCount(3).columnCount(3).previewData(List.of(
                Map.of("order_date", "2026-11-01", "amount", 100),
                Map.of("order_date", "2026-11-01", "amount", 150, "cost", 0),
                Map.of("order_date", "2026-11-01", "amount", 200, "cost", 50))).build();

        excel.persistData(FACTORY, response, DataType.SALES);

        ArgumentCaptor<Iterable<SmartBiSalesData>> rows = ArgumentCaptor.captor();
        verify(sales).saveAll(rows.capture());
        assertThat(rows.getValue()).extracting(SmartBiSalesData::getCost)
                .containsExactly(null, BigDecimal.ZERO, new BigDecimal("50"));
    }

    private SmartBiSalesData sale(LocalDate day, String amount, BigDecimal cost) {
        return SmartBiSalesData.builder().factoryId(FACTORY).orderDate(day).uploadId(1L)
                .amount(new BigDecimal(amount)).cost(cost).build();
    }

    private BigDecimal metric(List<MetricResult> metrics, String code) {
        return metrics.stream().filter(metric -> code.equals(metric.getMetricCode())).findFirst().orElseThrow().getValue();
    }
}
