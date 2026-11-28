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
    private static final String FACTORY = "F006";
    private static final LocalDate OCT = LocalDate.of(2026, 10, 1);
    private static final LocalDate NOV = OCT.plusMonths(1);
    private static final LocalDate END = NOV.withDayOfMonth(30);
    private final SmartBiSalesDataRepository sales = mock(SmartBiSalesDataRepository.class);
    private final SmartBiFinanceDataRepository finance = mock(SmartBiFinanceDataRepository.class);
    private final FinanceAnalysisServiceImpl analysis = new FinanceAnalysisServiceImpl(finance, sales, null, null, null);

    @Test
    void legacyProfitQueryAndTrendReportAnUnknownCost() {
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

        var intent = mock(SmartBIIntentService.class);
        var usage = mock(SmartBiUsageRecordRepository.class);
        when(usage.countTodayUsage(eq(FACTORY), any())).thenReturn(0L);
        String question = "Show the profit analysis for this period.";
        when(intent.recognizeIntent(question)).thenReturn(IntentResult.builder()
                .intent(SmartBIIntent.QUERY_PROFIT_ANALYSIS).parameters(new HashMap<>(Map.of("metric", "利润")))
                .timeRange(DateRange.builder().startDate(OCT).endDate(END).build()).build());
        var smartBi = new SmartBIServiceImpl(null, null, null, analysis, intent, null, null, null, usage,
                mock(SmartBiBillingConfigRepository.class), mock(SmartBiQueryHistoryRepository.class),
                sales, new ObjectMapper().findAndRegisterModules());
        assertThat(smartBi.processQuery(FACTORY, 1L, NLQueryRequest.builder().query(question).build()).getResponseText())
                .isEqualTo(ChatReadMessages.text("finance.profitUnavailable"));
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
    void bothLegacyProfitQueryPathsNameTheExcludedCostOnlyMonth() {
        stubOctoberRevenueAndOctoberNovemberCosts();
        var intent = mock(SmartBIIntentService.class);
        var usage = mock(SmartBiUsageRecordRepository.class);
        when(usage.countTodayUsage(eq(FACTORY), any())).thenReturn(0L);
        String question = "Show the profit analysis for this period.";
        var range = DateRange.builder().startDate(OCT).endDate(END).build();
        var recognized = IntentResult.builder().intent(SmartBIIntent.QUERY_PROFIT_ANALYSIS)
                .parameters(new HashMap<>(Map.of("metric", "利润"))).timeRange(range).build();
        when(intent.recognizeIntent(question)).thenReturn(recognized);
        when(intent.recognizeIntent(question, null)).thenReturn(recognized);
        when(intent.parseTimeRange(question)).thenReturn(range);
        var smartBi = new SmartBIServiceImpl(null, null, null, analysis, intent, null, null, null, usage,
                mock(SmartBiBillingConfigRepository.class), mock(SmartBiQueryHistoryRepository.class),
                sales, new ObjectMapper().findAndRegisterModules());
        var controller = new SmartBIAnalysisController(null, null, null, analysis, intent, null, null, null);
        var prices = mock(InsightPriceAccess.class);
        when(prices.current(FACTORY)).thenReturn(true);
        ReflectionTestUtils.setField(controller, "insightPrices", prices);

        var query = NLQueryRequest.builder().query(question).build();
        String warning = ChatReadMessages.text("finance.costOnlyPeriods", "2026-11");
        assertThat(smartBi.processQuery(FACTORY, 1L, query).getResponseText())
                .contains("按上传的财务/销售表计算", warning, "80.00");
        assertThat(controller.query(FACTORY, query).getBody().getData().getResponseText())
                .contains("按上传的财务/销售表计算", warning, "80.00");

        range.setEndDate(NOV.minusDays(1));
        range.setOriginalExpression("10月");
        assertThat(smartBi.processQuery(FACTORY, 1L, query).getResponseText())
                .contains("按上传的财务/销售表计算", "10月");
        assertThat(controller.query(FACTORY, query).getBody().getData().getResponseText())
                .contains("按上传的财务/销售表计算", "80.00");

        var llm = mock(PythonLLMClient.class);
        String summary = "10月毛利为80.00元，毛利率为40%，可以进一步检查销售成本的构成。";
        var message = new ChatCompletionResponse.Message();
        message.setContent(summary);
        var choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        var completion = new ChatCompletionResponse();
        completion.setChoices(List.of(choice));
        when(llm.chatCompletion(any())).thenReturn(completion);
        ReflectionTestUtils.setField(smartBi, "pythonLLMClient", llm);
        ReflectionTestUtils.setField(smartBi, "llmInsightEnabled", true);
        assertThat(smartBi.processQuery(FACTORY, 1L, query).getResponseText())
                .contains("按上传的财务/销售表计算", summary);
        verify(llm).chatCompletion(any());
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
