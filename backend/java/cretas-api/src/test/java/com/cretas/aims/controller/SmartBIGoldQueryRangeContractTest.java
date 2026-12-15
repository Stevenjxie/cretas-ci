package com.cretas.aims.controller;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.dto.finance.report.ShippedRevenueBasis;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.smartbi.RankingItem;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.smartbi.SmartBiDictionary;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiBillingConfigRepository;
import com.cretas.aims.repository.smartbi.SmartBiDictionaryRepository;
import com.cretas.aims.repository.smartbi.SmartBiUsageRecordRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.service.LlmIntentFallbackClient;
import com.cretas.aims.service.finance.ShippedGrossProfitChatQuery;
import com.cretas.aims.service.smartbi.DepartmentAnalysisService;
import com.cretas.aims.service.smartbi.DepartmentEntityRecognizer;
import com.cretas.aims.service.smartbi.DashboardPriceProjection;
import com.cretas.aims.service.smartbi.DimensionEntityRecognizer;
import com.cretas.aims.service.smartbi.FinanceAnalysisService;
import com.cretas.aims.service.smartbi.GoldDashboardBuilder;
import com.cretas.aims.service.smartbi.MetricEntityRecognizer;
import com.cretas.aims.service.smartbi.RegionEntityRecognizer;
import com.cretas.aims.service.smartbi.TimeEntityRecognizer;
import com.cretas.aims.service.smartbi.impl.SalesAnalysisServiceImpl;
import com.cretas.aims.service.smartbi.impl.SmartBIIntentServiceImpl;
import com.cretas.aims.service.smartbi.impl.SmartBIServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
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
    private static final String SALES_QUESTION = "2026年10月1日至10月31日销售概况";

    private final GoldFinanceClient gold = mock(GoldFinanceClient.class);
    private final FinanceAnalysisService finance = mock(FinanceAnalysisService.class);
    private final DepartmentAnalysisService departments = mock(DepartmentAnalysisService.class);
    private final LlmIntentFallbackClient classifier = mock(LlmIntentFallbackClient.class);
    private final ShippedGrossProfitChatQuery shipments = mock(ShippedGrossProfitChatQuery.class);
    private final InsightPriceAccess prices = mock(InsightPriceAccess.class);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final SmartBIIntentServiceImpl intents;
    private final SalesAnalysisServiceImpl sales;
    private final SmartBIServiceImpl service;
    private final MockMvc mvc;

    SmartBIGoldQueryRangeContractTest() throws Exception {
        var time = new TimeEntityRecognizer(json);
        ReflectionTestUtils.setField(time, "dictionaryFile", "config/smartbi/time_dictionary.json");
        var departmentEntities = new DepartmentEntityRecognizer(json);
        ReflectionTestUtils.setField(departmentEntities, "dictionaryFile", "config/smartbi/department_dictionary.json");
        boolean loadDatabaseDictionary = Boolean.getBoolean("smartbi.test.loadDatabaseDictionary");
        if (loadDatabaseDictionary) {
            var dictionary = mock(SmartBiDictionaryRepository.class);
            when(dictionary.findByDictTypeAndIsActiveTrueOrderByPriorityAsc("time")).thenReturn(List.of(
                    SmartBiDictionary.builder().name("库字典测试日").build()));
            when(dictionary.findByDictTypeAndIsActiveTrueOrderByPriorityAsc("department")).thenReturn(List.of(
                    SmartBiDictionary.builder().name("库字典测试部门").build()));
            ReflectionTestUtils.setField(time, "dictionaryRepository", dictionary);
            ReflectionTestUtils.setField(departmentEntities, "dictionaryRepository", dictionary);
        }
        time.init();
        departmentEntities.init();
        assertThat(time.recognize("库字典测试日")).hasSize(loadDatabaseDictionary ? 1 : 0);
        assertThat(departmentEntities.recognize("库字典测试部门").stream()
                .anyMatch(entity -> "库字典测试部门".equals(entity.getNormalizedName())))
                .isEqualTo(loadDatabaseDictionary);
        intents = new SmartBIIntentServiceImpl(json, mock(AIIntentConfigRepository.class),
                mock(RegionEntityRecognizer.class), departmentEntities,
                mock(MetricEntityRecognizer.class), time, mock(DimensionEntityRecognizer.class));
        ReflectionTestUtils.setField(intents, "patternsFile", "config/smartbi/intent_patterns.json");
        intents.setLLMFallbackThreshold(0.7);
        intents.init();

        var coverage = new GoldDashboardBuilder(gold);
        sales = spy(new SalesAnalysisServiceImpl(null, null, coverage));
        ReflectionTestUtils.setField(sales, "goldReadPrimaryEnabled", true);
        when(gold.fetchDataRange(FACTORY)).thenReturn(
                Map.of("day_count", 90, "min_date", "2026-08-08", "max_date", "2026-11-05"));
        var usage = mock(SmartBiUsageRecordRepository.class);
        service = new SmartBIServiceImpl(sales, departments, null, finance, intents, null, null, null,
                usage, mock(SmartBiBillingConfigRepository.class), null, null, json);
        ReflectionTestUtils.setField(service, "llmEnabled", true);
        ReflectionTestUtils.setField(service, "llmFallbackClient", classifier);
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
                "已有数据覆盖 2026-08-08 至 2026-11-05，所问 2026-12-01 至 2026-12-10 没有数据，无法计算所问指标。"));
        verifyNoInteractions(finance, shipments);
    }

    @Test
    void missingDaysInsideCoverageAreAlsoEmpty() throws Exception {
        LocalDate start = LocalDate.parse("2026-09-12");
        LocalDate end = LocalDate.parse("2026-09-13");
        when(gold.fetchDailyTrend(FACTORY, start, end)).thenReturn(Map.of("points", List.of()));
        ask("2026年9月12日至13日财务概览")
                .andExpect(jsonPath("$.data.responseText").value(
                        "已有数据覆盖 2026-08-08 至 2026-11-05，所问 2026-09-12 至 2026-09-13 没有数据，无法计算所问指标。"));
    }

    @Test
    void salesOverviewUsesTheDecidedIntentAndReturnsGoldFiguresForTheFullPeriod() throws Exception {
        LocalDate start = LocalDate.parse("2026-10-01");
        LocalDate end = LocalDate.parse("2026-10-31");
        decideSalesOverview(SALES_QUESTION);
        when(gold.fetchDailyTrend(FACTORY, start, end)).thenReturn(Map.of("points",
                List.of(Map.of("date", start.toString(), "revenue", new BigDecimal("18982.60")))));
        when(gold.fetchFinanceSummary(eq(FACTORY), eq(start), eq(end), anyInt()))
                .thenReturn(Map.of("total_revenue", new BigDecimal("18982.60"), "bill_count", 128));
        when(gold.fetchTopProducts(FACTORY, start, end, 8)).thenReturn(Map.of("top_products", List.of()));

        ask(SALES_QUESTION)
                .andExpect(jsonPath("$.data.intent").value("sales_overview"))
                .andExpect(jsonPath("$.data.parameters.timeRange.startDate").value(start.toString()))
                .andExpect(jsonPath("$.data.parameters.timeRange.endDate").value(end.toString()))
                .andExpect(jsonPath("$.data.responseText").value(containsString("128单")))
                .andExpect(jsonPath("$.data.charts[0].data[0].amount").value(18982.60));
        verifyNoInteractions(departments);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "截至目前，2035年1月1日至1月10日销售概况，有真实数据吗？",
            "截至目前2035年1月1日至1月10日销售概况",
            "2035年1月1日至1月10日销售概况，第一季度也想核对。"
    })
    void futureSalesOverviewReportsTheGoldCoverageWithoutFiguresOrCharts(String question) throws Exception {
        LocalDate start = LocalDate.parse("2035-01-01");
        LocalDate end = LocalDate.parse("2035-01-10");
        decideSalesOverview(question);
        when(gold.fetchDailyTrend(FACTORY, start, end)).thenReturn(Map.of("points", List.of()));

        ask(question)
                .andExpect(jsonPath("$.data.intent").value("sales_overview"))
                .andExpect(jsonPath("$.data.parameters.topN").doesNotExist())
                .andExpect(jsonPath("$.data.responseText").value(
                        "已有数据覆盖 2026-08-08 至 2026-11-05，所问 2035-01-01 至 2035-01-10 没有数据，无法计算所问指标。"))
                .andExpect(jsonPath("$.data.charts").isEmpty());
        verify(gold, never()).fetchFinanceSummary(eq(FACTORY), any(), any(), anyInt());
        verifyNoInteractions(departments);
    }

    @Test
    void explicitSalesRankingKeepsTheRequestedLimitInsteadOfUsingAYear() throws Exception {
        LocalDate start = LocalDate.parse("2026-10-01");
        LocalDate end = LocalDate.parse("2026-10-31");
        doReturn(List.of()).when(sales).getSalespersonRanking(FACTORY, start, end);

        ask("截至目前2026年10月1日至10月31日，销售排名前3名")
                .andExpect(jsonPath("$.data.intent").value("sales_ranking"))
                .andExpect(jsonPath("$.data.parameters.topN").value(3))
                .andExpect(jsonPath("$.data.responseText").value("所问期间无数据。"))
                .andExpect(jsonPath("$.data.charts").isEmpty());
        verify(sales).getSalespersonRanking(FACTORY, start, end);
    }

    @Test
    void departmentQueryWithNullOrEmptyRankingReportsNoDataWithoutAnEmptyChart() throws Exception {
        LocalDate start = LocalDate.parse("2026-10-01");
        LocalDate end = LocalDate.parse("2026-10-31");
        when(departments.getDepartmentRanking(FACTORY, start, end)).thenReturn(null, List.of());

        for (boolean amountsVisible : List.of(true, false)) {
            when(prices.current(FACTORY)).thenReturn(amountsVisible);
            ask("2026年10月1日至10月31日各部门业绩")
                    .andExpect(jsonPath("$.data.intent").value("dept_performance"))
                    .andExpect(jsonPath("$.data.responseText").value("所问期间无数据。"))
                    .andExpect(jsonPath("$.data.charts").isEmpty());
        }
        verify(departments, times(2)).getDepartmentRanking(FACTORY, start, end);
    }

    /** B664 r4: one salesperson for top 3 must be listed, in simplified Chinese, with no empty chart. */
    @Test
    void rankingWithFewerRowsThanTopNListsTheRealRowsWithoutAnEmptyChart() throws Exception {
        LocalDate start = LocalDate.parse("2026-10-01");
        LocalDate end = LocalDate.parse("2026-10-31");
        doReturn(List.of(RankingItem.builder().rank(1).name("张三").value(new BigDecimal("12800")).build()))
                .when(sales).getSalespersonRanking(FACTORY, start, end);

        String body = ask("2026年10月销售员排名前3")
                .andExpect(jsonPath("$.data.intent").value("sales_ranking"))
                .andExpect(jsonPath("$.data.parameters.topN").value(3))
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var data = json.readTree(body).get("data");
        String text = data.get("responseText").asText();
        assertThat(text).contains("1 位", "张三", "12,800.00");
        var gb2312 = java.nio.charset.Charset.forName("GB2312").newEncoder();
        assertThat(text.codePoints().filter(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)
                .filter(cp -> !gb2312.canEncode(new String(Character.toChars(cp)))).count())
                .as("traditional-only characters in: " + text).isZero();
        assertThat(data.get("charts")).isNotNull();
        for (var chart : data.get("charts")) {
            assertThat(chart.get("data")).as("chart data").isNotNull();
            assertThat(chart.get("data").isNull()).isFalse();
            assertThat(chart.get("data")).hasSize(1);
        }
    }

    private void decideSalesOverview(String question) {
        var decision = IntentMatchResult.builder()
                .bestMatch(AIIntentConfig.builder().intentCode("sales_overview").build())
                .confidence(0.98)
                .build();
        when(classifier.classifyIntent(eq(question), argThat(options -> options.stream().anyMatch(option ->
                "sales_overview".equals(option.getIntentCode()) && option.getDescription() != null
                        && option.getDescription().contains("全厂"))), eq(FACTORY), isNull(), isNull()))
                .thenReturn(decision);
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

    @Test
    void modelOutageIsDistinctFromAnEmptyDecision() throws Exception {
        for (String code : List.of("LOCAL_MODEL_BUSY", "MODEL_TIMEOUT", "LOCAL_MODEL_UNAVAILABLE", "NONE")) {
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            var http = new okhttp3.OkHttpClient.Builder().addInterceptor(chain -> {
                calls.incrementAndGet();
                assertThat(chain.request().url().encodedPath()).isEqualTo("/api/ai/intent/classify");
                if ("MODEL_TIMEOUT".equals(code)) throw new java.net.SocketTimeoutException();
                String body = switch (code) {
                    case "LOCAL_MODEL_BUSY" -> "{\"data\":{\"reason\":\"local_busy\"}}";
                    case "NONE" -> "{\"success\":true,\"data\":{\"intent\":\"UNKNOWN\",\"confidence\":0}}";
                    default -> "{\"success\":false,\"message\":\"private\"}";
                };
                return new okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                        .code("LOCAL_MODEL_BUSY".equals(code) ? 503 : 200).message("fixture")
                        .body(okhttp3.ResponseBody.create(body, okhttp3.MediaType.get("application/json"))).build();
            }).build();
            var client = new com.cretas.aims.service.impl.LlmIntentFallbackClientImpl(
                    http, null, null, null, null, null, null, null, null, null, null, null, null);
            ReflectionTestUtils.setField(client, "aiServiceUrl", "http://localhost");
            ReflectionTestUtils.setField(service, "llmFallbackClient", client);
            if ("NONE".equals(code)) {
                var result = client.classifyIntent(SALES_QUESTION, List.of(), FACTORY, null, null);
                assertThat(result.hasMatch()).isFalse();
                assertThat(result.getDecisionTrace()).isNullOrEmpty();
            } else {
                ask(SALES_QUESTION).andExpect(jsonPath("$.data.parameters.failureCode").value(code))
                        .andExpect(jsonPath("$.data.responseText").isNotEmpty())
                        .andExpect(jsonPath("$.data.data").doesNotExist());
            }
            assertThat(calls.get()).isOne();
        }
        verifyNoInteractions(finance, shipments);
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
