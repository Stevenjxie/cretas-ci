package com.cretas.aims.controller;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.dto.finance.report.ShippedRevenueBasis;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.service.finance.ShippedGrossProfitChatQuery;
import com.cretas.aims.service.smartbi.DepartmentEntityRecognizer;
import com.cretas.aims.service.smartbi.DashboardPriceProjection;
import com.cretas.aims.service.smartbi.DimensionEntityRecognizer;
import com.cretas.aims.service.smartbi.FinanceAnalysisService;
import com.cretas.aims.service.smartbi.GoldDashboardBuilder;
import com.cretas.aims.service.smartbi.MetricEntityRecognizer;
import com.cretas.aims.service.smartbi.RegionEntityRecognizer;
import com.cretas.aims.service.smartbi.SalesAnalysisService;
import com.cretas.aims.service.smartbi.TimeEntityRecognizer;
import com.cretas.aims.service.smartbi.impl.SmartBIIntentServiceImpl;
import com.cretas.aims.service.smartbi.impl.SmartBIServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class SmartBIGoldQueryRangeContractTest {
    private static final String FACTORY = "LSMDEMO";
    private static final LocalDate START = LocalDate.parse("2026-12-01");
    private static final LocalDate END = LocalDate.parse("2026-12-10");
    private static final String QUESTION = "2026年12月1日至12月10日，按发货收入计算的毛利是多少？";

    private final GoldFinanceClient gold = mock(GoldFinanceClient.class);
    private final FinanceAnalysisService finance = mock(FinanceAnalysisService.class);
    private final ShippedGrossProfitChatQuery shipments = mock(ShippedGrossProfitChatQuery.class);
    private final InsightPriceAccess prices = mock(InsightPriceAccess.class);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final SmartBIIntentServiceImpl intents;
    private final SmartBIServiceImpl service;
    private final MockMvc mvc;

    SmartBIGoldQueryRangeContractTest() throws Exception {
        var time = new TimeEntityRecognizer(json);
        ReflectionTestUtils.setField(time, "dictionaryFile", "config/smartbi/time_dictionary.json");
        time.init();
        intents = new SmartBIIntentServiceImpl(json, mock(AIIntentConfigRepository.class),
                mock(RegionEntityRecognizer.class), mock(DepartmentEntityRecognizer.class),
                mock(MetricEntityRecognizer.class), time, mock(DimensionEntityRecognizer.class));
        intents.init();

        var sales = mock(SalesAnalysisService.class);
        var coverage = new GoldDashboardBuilder(gold);
        when(sales.servesGoldPrimary(FACTORY)).thenAnswer(call -> coverage.hasGoldData(FACTORY));
        when(gold.fetchDataRange(FACTORY)).thenReturn(
                Map.of("day_count", 90, "min_date", "2026-08-08", "max_date", "2026-11-05"));
        var usage = mock(SmartBiUsageRecordRepository.class);
        service = new SmartBIServiceImpl(sales, null, null, finance, intents, null, null, null,
                usage, mock(SmartBiBillingConfigRepository.class), null, null, json);
        ReflectionTestUtils.setField(service, "goldDashboardBuilder", coverage);
        ReflectionTestUtils.setField(service, "shippedGrossProfitChatQuery", shipments);
        var controller = new SmartBIAnalysisController(sales, null, null, finance, intents, null, null, service);
        ReflectionTestUtils.setField(controller, "insightPrices", prices);
        mvc = standaloneSetup(controller).setMessageConverters(new MappingJackson2HttpMessageConverter(json)).build();
        when(prices.current(FACTORY)).thenReturn(true);
    }

    @AfterEach
    void close() {
        service.shutdownExecutor();
    }

    @Test
    void fullQuestionRangeReachesGoldAndIsReturnedInParameters() throws Exception {
        when(gold.fetchDailyTrend(eq(FACTORY), any(), any())).thenReturn(Map.of("points", List.of()));
        ask(QUESTION)
                .andExpect(jsonPath("$.data.parameters.timeRange.startDate").value(START.toString()))
                .andExpect(jsonPath("$.data.parameters.timeRange.endDate").value(END.toString()));
        verify(gold).fetchDailyTrend(FACTORY, START, END);
    }

    @Test
    void emptyPeriodUsesActualFactoryMinMaxAndShowsNoAmount() throws Exception {
        when(gold.fetchDailyTrend(eq(FACTORY), any(), any())).thenReturn(Map.of("points", List.of()));
        ask(QUESTION).andExpect(jsonPath("$.data.responseText").value(
                "Gold 数据覆盖 2026-08-08 至 2026-11-05，所问 2026-12-01 至 2026-12-10 无 Gold 数据，无法计算所问指标。"));
        verifyNoInteractions(finance, shipments);
    }

    @Test
    void missingDaysInsideCoverageAreAlsoEmpty() throws Exception {
        LocalDate start = LocalDate.parse("2026-09-12");
        LocalDate end = LocalDate.parse("2026-09-13");
        when(gold.fetchDailyTrend(FACTORY, start, end)).thenReturn(Map.of("points", List.of()));
        ask("2026年9月12日至13日财务概览")
                .andExpect(jsonPath("$.data.responseText").value(
                        "Gold 数据覆盖 2026-08-08 至 2026-11-05，所问 2026-09-12 至 2026-09-13 无 Gold 数据，无法计算所问指标。"));
    }

    @Test
    void emptyGoldPeriodStillReturnsShipmentProfit() throws Exception {
        when(gold.fetchDailyTrend(eq(FACTORY), any(), any())).thenReturn(Map.of("points", List.of()));
        var profit = ShippedGrossProfitDTO.builder()
                .periodStart(START).periodEnd(END).basis(ShippedRevenueBasis.GROSS)
                .revenue(new BigDecimal("18982.60")).cost(new BigDecimal("12000.00"))
                .grossProfit(new BigDecimal("6982.60")).status(ShippedGrossProfitDTO.OK)
                .build();
        when(shipments.load(FACTORY, START, END)).thenReturn(profit);
        when(shipments.answer(profit)).thenCallRealMethod();
        String question = "2026年12月1日至12月10日毛利是多少？";
        ask(question).andExpect(jsonPath("$.data.responseText").value(
                "2026-12-01 至 2026-12-10，发货收入按折扣前、未扣退货口径。发货收入 18982.60，出库成本 12000.00，毛利 6982.60，毛利率 未知。"));
        verify(shipments).load(FACTORY, START, END);
        verify(shipments).answer(profit);
        verify(gold, never()).fetchDailyTrend(eq(FACTORY), any(), any());
        verifyNoInteractions(finance);

        when(prices.current(FACTORY)).thenReturn(false);
        ask(question)
                .andExpect(jsonPath("$.data.responseText").value(DashboardPriceProjection.hiddenNotice()));
    }

    @Test
    void emptyGoldPeriodStillLoadsProfitMetricsFromFinance() throws Exception {
        when(gold.fetchDailyTrend(eq(FACTORY), any(), any())).thenReturn(Map.of("points", List.of()));
        when(finance.getProfitMetrics(FACTORY, START, END)).thenReturn(List.of());

        ask("2026年12月1日至12月10日利润分析");

        verify(finance).getProfitMetrics(FACTORY, START, END);
        verify(gold, never()).fetchDailyTrend(eq(FACTORY), any(), any());
        verifyNoInteractions(shipments);
    }

    @Test
    void explicitEndYearAndIsoDatesArePreserved() {
        var chinese = intents.parseTimeRange("2026年12月28日至2027年1月5日");
        var iso = intents.parseTimeRange("2026-12-28 ~ 2027-01-05");
        for (var range : List.of(chinese, iso)) {
            assertThat(range.getStartDate()).isEqualTo(LocalDate.parse("2026-12-28"));
            assertThat(range.getEndDate()).isEqualTo(LocalDate.parse("2027-01-05"));
        }
    }

    private ResultActions ask(String question) throws Exception {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, FACTORY, "finance_manager");
        return mvc.perform(post("/api/mobile/{factoryId}/smart-bi/query", FACTORY)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("query", question))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true));
    }
}
