package com.cretas.aims.service.smartbi;

import com.cretas.aims.client.GoldFinanceClient;
import com.cretas.aims.dto.smartbi.AIInsight;
import com.cretas.aims.dto.smartbi.ChartConfig;
import com.cretas.aims.dto.smartbi.RankingItem;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class GoldDashboardInsightLocaleContractTest {
    @ParameterizedTest
    @CsvSource({
            "zh-CN, 销售波动, 月度对比, 区域集中度, '1,000.00'",
            "en-US, Sales variation, Monthly comparison, Regional concentration, '1,000.00'",
            "it-IT, Variazione delle vendite, Confronto mensile, Concentrazione regionale, '1.000,00'"
    })
    void buildsLocalizedInsightsWithOriginalFacts(
            String language, String variation, String monthly, String region, String formattedPeak) {
        GoldDashboardBuilder builder = new GoldDashboardBuilder(mock(GoldFinanceClient.class));
        LocalDate start = LocalDate.of(2026, 11, 30);
        LocalDate end = start.plusDays(1);
        ChartConfig trend = ChartConfig.builder().data(List.of(
                Map.of("date", start.toString(), "amount", new BigDecimal("1000")),
                Map.of("date", end.toString(), "amount", new BigDecimal("500"))
        )).build();
        String regionName = "DEMO工厂华北";
        List<RankingItem> ranking = List.of(
                RankingItem.builder().name(regionName).value(new BigDecimal("1000")).build(),
                RankingItem.builder().name("South").value(new BigDecimal("500")).build());

        List<AIInsight> insights;
        try (RequestLocaleContext.Scope ignored = RequestLocaleContext.bind(language)) {
            insights = builder.insights("FACTORY-FIXTURE", start, end,
                    Map.of("total_revenue", 1500), trend, null, ranking);
        }

        assertThat(OutputMessages.keys("gold-dashboard", language))
                .containsExactlyInAnyOrderElementsOf(OutputMessages.keys("gold-dashboard", "zh-CN"));
        assertThat(OutputMessages.render("gold-dashboard", language, "coverage.body", 3, 2, start, end))
                .contains(start.toString(), end.toString()).doesNotContain("Gold", "agg_daily");
        for (String key : List.of("gold.emptyPeriod", "gold.noCoverage")) {
            assertThat(OutputMessages.template("chat-read", language, key))
                    .isNotBlank().doesNotContain("Gold", "agg_daily");
        }
        assertThat(insights).extracting(AIInsight::getCategory).containsExactly(variation, monthly, region);
        assertThat(insights.get(0).getMessage()).contains(start.toString(), end.toString(), formattedPeak);
        assertThat(insights.get(1).getMessage()).contains("2026-11", "2026-12", formattedPeak);
        assertThat(insights.get(2).getMessage()).contains(regionName, formattedPeak);
        if (!"zh-CN".equals(language)) {
            assertThat(insights).allSatisfy(insight -> {
                assertThat(insight.getCategory()).doesNotMatch(".*[一-鿿].*");
                assertThat(insight.getMessage().replace(regionName, "")).doesNotMatch(".*[一-鿿].*");
            });
        }
    }
}
