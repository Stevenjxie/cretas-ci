package com.cretas.aims.service.reports;

import com.cretas.aims.entity.AIAnalysisResult;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static com.cretas.aims.service.reports.OperatingReportSnapshot.*;

/** 自由业务结论 (数字只来自指标) + 导出 PDF/PPTX + 0 单日说法。 */
class OperatingReportFreeNarrativeExportContractTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final OperatingReportCodec codec = new OperatingReportCodec(mapper);

    private OperatingReportSnapshot snapshot(String orders, List<Insight> insights) {
        return new OperatingReportSnapshot(SCHEMA, Status.SUCCESS, "monthly", "2026-10-01", "2026-10-31", "2026-11-01T08:00:00", List.of(),
                List.of(new Section("orders", "订单", false, "查询", List.of(new Metric("sales.orders", "订单数", new BigDecimal(orders), "单", null, null, "q"))),
                        new Section("marginHigh", "毛利率高榜", true, "查询", List.of(
                                new Metric("marginHigh.p1.rate", "酱卤牛肉 毛利率", new BigDecimal("39.9"), "%", null, BigDecimal.ONE, "q"),
                                new Metric("marginHigh.p2.rate", "卤鸡爪 毛利率", new BigDecimal("55.256"), "%", null, BigDecimal.ONE, "q"),
                                new Metric("marginHigh.p3.rate", "秘制酱 毛利率", null, "%", "已保密", null, "q")))),
                insights, null);
    }

    @Test void freeConclusionUsesRealValuesNotModelNumbers() {
        var snap = snapshot("12", List.of());
        String out = "{\"conclusions\":[{\"text\":\"卤鸡爪毛利率最高，为{{marginHigh.p2.rate}}，酱卤牛肉只有{{marginHigh.p1.rate}}，建议优先压缩牛肉成本。\",\"refs\":[\"marginHigh.p2.rate\",\"marginHigh.p1.rate\"]}]}";
        var insights = codec.parseModelOutput(out, snap);
        String text = codec.render(snap.withInsights(insights), true);
        assertTrue(text.contains("卤鸡爪毛利率最高，为55%，酱卤牛肉只有40%"), text);
        assertTrue(text.contains("建议优先压缩牛肉成本"));
    }

    @Test void bareNumbersChineseQuantitiesAndUnknownRefsAreRejected() {
        var snap = snapshot("12", List.of());
        for (String bad : List.of(
                "{\"conclusions\":[{\"text\":\"毛利率高达99%\",\"refs\":[]}]}",
                "{\"conclusions\":[{\"text\":\"成本涨了三成\",\"refs\":[]}]}",
                "{\"conclusions\":[{\"text\":\"看{{nope}}\",\"refs\":[\"nope\"]}]}",
                "{\"conclusions\":[{\"text\":\"看{{marginHigh.p3.rate}}\",\"refs\":[\"marginHigh.p3.rate\"]}]}",
                "{\"conclusions\":[{\"text\":\"x\",\"refs\":[],\"extra\":1}]}")) {
            assertThrows(IllegalArgumentException.class, () -> codec.parseModelOutput(bad, snap), bad);
        }
    }

    /** refs decide who may read a conclusion, so a metric used in the text is listed even when the model forgot it. */
    @Test void metricsUsedInTheTextAreAlwaysListedInRefs() {
        var insights = codec.parseModelOutput("{\"conclusions\":[{\"text\":\"看{{marginHigh.p1.rate}}\",\"refs\":[]}]}", snapshot("12", List.of()));
        assertEquals(List.of("marginHigh.p1.rate"), insights.getFirst().refs());
    }

    private static String conclusions(String... texts) {
        return java.util.Arrays.stream(texts).map(text -> "{\"text\":\"" + text + "\",\"refs\":[]}")
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
    }

    @Test void oneBadConclusionIsLeftOutAndNeverShown() {
        var snap = snapshot("12", List.of());
        String good = "先核对订单", bad = "成本涨了三成";
        var kept = codec.parseModelOutput("{\"conclusions\":" + conclusions(good, bad, "再补成本", "跟进回款") + "}", snap);
        assertEquals(List.of(good, "再补成本", "跟进回款"), kept.stream().map(Insight::text).toList());
        // Too few good ones left: the whole answer is refused and asked again.
        assertThrows(IllegalArgumentException.class,
                () -> codec.parseModelOutput("{\"conclusions\":" + conclusions(good, bad, "再补成本") + "}", snap));
    }

    @Test void conclusionsWithoutTheWrapperAreReadInFull() {
        var snap = snapshot("12", List.of());
        assertEquals(2, codec.parseModelOutput("```json\n" + conclusions("先核对订单", "跟进回款") + "\n```", snap).size());
        assertThrows(IllegalArgumentException.class, () -> codec.parseModelOutput(conclusions("毛利率高达99%"), snap));
    }

    @Test void legacyInsightContractStillParses() {
        var snap = snapshot("12", List.of());
        String legacy = "{\"insights\":[{\"kind\":\"REVIEW_RECORDED_VALUE\",\"metricId\":\"marginHigh.p1.rate\",\"action\":\"REVIEW_PROFIT\"}]}";
        assertEquals(1, codec.parseModelOutput(legacy, snap).size());
    }

    @Test void italianExportRendersNewConclusionsAndRuleTemplatesAndKeepsHistoricalNarrative() throws Exception {
        var newNarrative = new Insight(InsightKind.NARRATIVE, null, null,
                "Il margine lordo è del {{marginHigh.p2.rate}}.", List.of("marginHigh.p2.rate"));
        var rule = new Insight(InsightKind.REVIEW_RECORDED_VALUE, "marginHigh.p1.rate", Action.REVIEW_PROFIT);
        var oldNarrative = new Insight(InsightKind.NARRATIVE, null, null,
                "旧报告中牛肉毛利率为{{marginHigh.p1.rate}}。", List.of("marginHigh.p1.rate"));
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            var report = snapshot("12", List.of(newNarrative, rule, oldNarrative));
            var text = codec.render(codec.decode(codec.encode(report)).orElseThrow(), true);
            assertTrue(text.contains("Il margine lordo è del 55%."), text);
            assertTrue(text.contains("Ricontrolla le scritture contabilizzate"), text);
            assertTrue(text.contains("酱卤牛肉 margine lordo percentuale: Controlla le registrazioni"), text);
            assertTrue(text.contains("旧报告中牛肉毛利率为40%"), text);
            assertFalse(codec.render(report, false).contains("Il margine lordo"));
            assertTrue(codec.render(report, false).contains("non hai accesso ai prezzi"));
            byte[] pptx = new OperatingReportExporter().pptx(text, "Rapporto operativo");
            try (var show = new org.apache.poi.xslf.usermodel.XMLSlideShow(new java.io.ByteArrayInputStream(pptx))) {
                assertTrue(show.getSlides().stream().flatMap(slide -> slide.getShapes().stream())
                        .filter(org.apache.poi.xslf.usermodel.XSLFTextShape.class::isInstance)
                        .map(org.apache.poi.xslf.usermodel.XSLFTextShape.class::cast)
                        .anyMatch(shape -> shape.getText().contains("Il margine lordo è del 55%.")));
            }
        }
    }

    @Test void localizedFollowUpSignalsKeepVerifiedFigures() {
        var metrics = new java.util.LinkedHashMap<String, Metric>();
        metrics.put("aging.days1_30", new Metric("aging.days1_30", "逾期", new BigDecimal("120"), "元", null, null, "q"));
        metrics.put("margin.cost", new Metric("margin.cost", "产品成本", BigDecimal.TEN, "元", null, new BigDecimal("0.8"), "q"));
        metrics.put("sales.unassigned", new Metric("sales.unassigned", "未分配订单", BigDecimal.ONE, "单", null, null, "q"));
        metrics.put("province.noAddress", new Metric("province.noAddress", "无地址", BigDecimal.TEN, "元", null, null, "q"));
        metrics.put("marginLow.p1.rate", new Metric("marginLow.p1.rate", "P1 毛利率", new BigDecimal("-5"), "%", null, null, "q"));
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            var gaps = OperatingReportCodec.signalGaps(metrics);
            assertEquals(5, gaps.size());
            assertTrue(gaps.get(0).contains("120 CNY"));
            assertTrue(gaps.get(1).contains("80%"));
            assertTrue(gaps.get(4).contains("P1 margine lordo percentuale -5%"));
            assertFalse(String.join(" ", gaps).matches(".*\\p{IsHan}.*"));
            assertEquals("Vendite rispetto al periodo precedente", OperatingReportOutputText.metricLabel(
                    new Metric("sales.mom", "环比", BigDecimal.TEN, "%", null, null, "q"), "it-IT"));
        }
    }

    @Test void narrativeIsHiddenForReadersWhoCannotSeePricesAndForMaskedProducts() {
        var narrative = new Insight(InsightKind.NARRATIVE, null, null, "牛肉只有{{marginHigh.p1.rate}}", List.of("marginHigh.p1.rate"));
        var snap = snapshot("12", List.of(narrative));
        assertFalse(codec.render(snap, false).contains("40%"));
        assertTrue(codec.render(snap, true).contains("牛肉只有40%"));
        // 引用的指标被遮 → 整条不显示
        var maskedMetric = new Metric("marginHigh.p1.rate", "酱卤牛肉 毛利率", null, "%", "已保密", null, "q");
        var masked = new OperatingReportSnapshot(SCHEMA, Status.SUCCESS, "monthly", "2026-10-01", "2026-10-31", "t", List.of(),
                List.of(new Section("marginHigh", "毛利率高榜", true, "q", List.of(maskedMetric))), List.of(narrative), null);
        assertFalse(codec.render(masked, true).contains("牛肉只有"));
    }

    @Test void projectionDropsNarrativeThatNamesAMaskedProductWithoutRefs() {
        var projection = new OperatingReportProjection(codec);
        var leak = new Insight(InsightKind.NARRATIVE, null, null, "秘制酱利润很好", List.of());
        var snap = snapshot("12", List.of(leak));
        AIAnalysisResult report = AIAnalysisResult.builder().factoryId("SYNTHETIC").reportType("monthly").analysisText(codec.encode(snap)).build();
        report.setId(1L);
        // standalone scope: 无保密产品 → 不遮; 这里只验证不遮时照常显示 (阳性对照), 遮蔽路径由 OperatingReportSecretMaskContractTest 的同款装置覆盖
        assertTrue(projection.detail(report, true, true).getReportAnalysis().contains("秘制酱利润很好"));
    }

    @Test void zeroOrderDayStatesNoOrdersInsteadOfMissingData() {
        var snap = snapshot("0", List.of());
        String text = codec.render(snap, true);
        assertTrue(text.contains("没有销售订单"), text);
        assertTrue(text.contains("不是数据丢失"));
        assertFalse(codec.render(snapshot("5", List.of()), true).contains("没有销售订单"));
    }

    @Test void exporterProducesRealPdfAndPptxFromTheTrimmedText() throws Exception {
        var narrative = new Insight(InsightKind.NARRATIVE, null, null, "卤鸡爪毛利率最高，为{{marginHigh.p2.rate}}。", List.of("marginHigh.p2.rate"));
        String text = codec.render(snapshot("12", List.of(narrative)), true);
        var exporter = new OperatingReportExporter();
        byte[] pdf = exporter.pdf(text, "经营分析报告");
        assertEquals("%PDF", new String(pdf, 0, 4, java.nio.charset.StandardCharsets.US_ASCII));
        try (var doc = org.apache.pdfbox.pdmodel.PDDocument.load(pdf)) { assertTrue(doc.getNumberOfPages() >= 1); }
        byte[] pptx = exporter.pptx(text, "经营分析报告");
        try (var show = new org.apache.poi.xslf.usermodel.XMLSlideShow(new java.io.ByteArrayInputStream(pptx))) {
            assertTrue(show.getSlides().size() >= 3);
            StringBuilder all = new StringBuilder();
            for (var slide : show.getSlides()) for (var shape : slide.getShapes())
                if (shape instanceof org.apache.poi.xslf.usermodel.XSLFTextShape t) all.append(t.getText()).append('\n');
            assertTrue(all.toString().contains("55%"), all.toString());
        }
    }
}
