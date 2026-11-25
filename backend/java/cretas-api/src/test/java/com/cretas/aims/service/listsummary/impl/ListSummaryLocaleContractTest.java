package com.cretas.aims.service.listsummary.impl;

import com.cretas.aims.dto.listsummary.ListSummaryRequest;
import com.cretas.aims.dto.listsummary.ListSummaryResponse.SummaryStat;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.MaterialBatchService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ListSummaryLocaleContractTest {
    private final MaterialBatchService materials = mock(MaterialBatchService.class);
    private final ListSummaryServiceImpl service =
            new ListSummaryServiceImpl(materials, mock(DataScopeResolver.class));
    private final Query query = mock(Query.class);

    @BeforeEach
    void wireQuery() {
        EntityManager em = mock(EntityManager.class);
        when(em.createNativeQuery(anyString())).thenReturn(query);
        ReflectionTestUtils.setField(service, "em", em);
    }

    @ParameterizedTest
    @CsvSource({
            "zh-CN, 共, '条', 总金额, 平均金额, 退货金额",
            "en-US, Total, ' records', Total amount, Average amount, Return amount",
            "it-IT, Totale, ' record', Importo totale, Importo medio, Importo del reso"
    })
    void orderStatisticsLocalizeWithoutChangingLegacyFields(
            String locale, String total, String unit, String amount, String average, String returnAmount) {
        when(query.getSingleResult()).thenReturn(new Object[]{0L, BigDecimal.ZERO, BigDecimal.ZERO});
        try (var ignored = RequestLocaleContext.bind(locale)) {
            for (String entity : List.of("purchaseOrder", "salesOrder", "returnOrder")) {
                boolean isReturn = entity.equals("returnOrder");
                List<SummaryStat> stats = service.computeSummary("TEST", entity, new ListSummaryRequest()).getStats();
                assertThat(stats).extracting(SummaryStat::getLabel)
                        .containsExactlyElementsOf(isReturn ? List.of("共", "退货金额") : List.of("共", "总金额", "平均金额"));
                assertThat(stats).extracting(SummaryStat::getLocalizedLabel)
                        .containsExactlyElementsOf(isReturn ? List.of(total, returnAmount) : List.of(total, amount, average));
                assertThat(stats.getFirst().getUnit()).isEqualTo("条");
                assertThat(stats.getFirst().getLocalizedUnit()).isEqualTo(unit);
                assertThat(stats.getFirst().getValue()).isEqualTo(0L);
                assertThat(stats.get(1).getLocalizedUnit()).isEqualTo("¥");
                assertThat(stats.get(1).getCanViewPrice()).isTrue();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
            "zh-CN, 计划数量（盒）, '盒', 完成率（箱）",
            "en-US, Planned quantity (boxes), ' boxes', Completion rate (cases)",
            "it-IT, Quantità pianificata (confezioni), ' confezioni', Tasso di completamento (cartoni)"
    })
    void productionPlanLocalizesGroupedLabelsAndUnits(String locale, String planned, String unit, String rate) {
        when(query.getResultList()).thenReturn(List.of(
                new Object[]{"box", 1L, BigDecimal.TEN, BigDecimal.ONE},
                new Object[]{"case", 1L, BigDecimal.TEN, BigDecimal.ONE}));
        try (var ignored = RequestLocaleContext.bind(locale)) {
            List<SummaryStat> stats = service.computeSummary("TEST", "productionPlan", new ListSummaryRequest()).getStats();
            assertThat(stats).hasSize(7);
            assertThat(stats.get(1).getLabel()).isEqualTo("计划数量（盒）");
            assertThat(stats.get(1).getLocalizedLabel()).isEqualTo(planned);
            assertThat(stats.get(1).getLocalizedUnit()).isEqualTo(unit);
            assertThat(stats.getLast().getLabel()).isEqualTo("完成率（箱）");
            assertThat(stats.getLast().getLocalizedLabel()).isEqualTo(rate);
            assertThat(stats.getLast().getLocalizedUnit()).isEqualTo("%");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "zh-CN, 全厂低库存",
            "en-US, Factory-wide low stock",
            "it-IT, Scorte basse in tutto lo stabilimento"
    })
    void inventoryFooterExplicitlyLabelsTheFactoryWideCount(String locale, String label) {
        when(query.getSingleResult()).thenReturn(new Object[]{0L, BigDecimal.ZERO, BigDecimal.ZERO});
        when(materials.getLowStockWarnings("TEST")).thenReturn(List.of(java.util.Map.of()));
        try (var ignored = RequestLocaleContext.bind(locale)) {
            List<SummaryStat> stats = service.computeSummary("TEST", "inventory", new ListSummaryRequest()).getStats();
            assertThat(stats).anySatisfy(stat -> {
                assertThat(stat.getLabel()).isEqualTo("全厂低库存");
                assertThat(stat.getLocalizedLabel()).isEqualTo(label);
                assertThat(stat.getValue()).isEqualTo(1L);
            });
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"en-US", "it-IT"})
    void legacyShipmentsUseTheSharedCountAndStatusText(String locale) {
        when(query.getSingleResult()).thenReturn(new Object[]{2L, BigDecimal.TEN, 1L, 1L});
        try (var ignored = RequestLocaleContext.bind(locale)) {
            List<SummaryStat> stats = service.computeSummary("TEST", "shipment", new ListSummaryRequest()).getStats();
            assertThat(stats).extracting(SummaryStat::getLabel).containsExactly("共", "待发货", "已完成", "总金额");
            var names = locale.equals("en-US")
                    ? List.of("Total", "Awaiting shipment", "Completed", "Total amount")
                    : List.of("Totale", "Da spedire", "Completati", "Importo totale");
            assertThat(stats).extracting(SummaryStat::getLocalizedLabel).containsExactlyElementsOf(names);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"en-US", "it-IT"})
    void secondaryListCatalogsCoverEveryChineseKey(String locale) {
        String bundle = "list-summary";
        var keys = OutputMessages.keys(bundle, "zh-CN");
        assertThat(keys).hasSize(30).isEqualTo(OutputMessages.keys(bundle, locale));
        for (String key : keys) {
            assertThat(OutputMessages.template(bundle, locale, key)).isNotBlank().doesNotMatch("(?s).*\\p{IsHan}.*");
        }
    }
}
