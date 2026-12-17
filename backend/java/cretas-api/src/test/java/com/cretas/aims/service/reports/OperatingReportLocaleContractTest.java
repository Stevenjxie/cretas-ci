package com.cretas.aims.service.reports;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.entity.AIAnalysisResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.AIAnalysisResultRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.config.AIReportPromptConfigRepository;
import com.cretas.aims.service.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.cretas.aims.service.reports.OperatingReportSnapshot.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OperatingReportLocaleContractTest {
    private static final String FACTORY = "SYNTHETIC_REPORT";
    private static final String PRODUCT = "样品三成3号";
    private static final String MATERIAL = "专用物料";
    private static final String SELLER = "合成销售员";
    private static final String REGION = "合成地区";
    private static final LocalDate START = LocalDate.of(2026, 10, 1);
    private static final LocalDate END = START.withDayOfMonth(31);
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final OperatingReportCodec codec = new OperatingReportCodec(mapper);
    private final OperatingReportProjection projection = new OperatingReportProjection(codec);

    @org.junit.jupiter.api.BeforeEach
    void authorizeFixtureLedgerReader() {
        var access = mock(com.cretas.aims.security.ArApAmountAccess.class);
        when(access.current(FACTORY)).thenReturn(new com.cretas.aims.security.ArApAmountAccess.Decision(
                FACTORY, null, com.cretas.aims.security.ArApAmountAccess.Scope.FACTORY, List.of()));
        org.springframework.test.util.ReflectionTestUtils.setField(projection, "arApAmounts", access);
    }

    private record Fixture(String language, String title, String prefix, String amount, String badNumber) {}

    private static final List<Fixture> FIXTURES = List.of(
            new Fixture("zh-CN", "经营分析报告", PRODUCT + "的含税销售额为", "1234.56元", "1,234.57"),
            new Fixture("en-US", "Business operating report", "Check month-over-month sales for " + PRODUCT + " and the total of ", "1234.56 CNY", "1,234.57"),
            new Fixture("it-IT", "Report sulle attività aziendali", "Controlla le vendite di " + PRODUCT + " per ", "1234.56 CNY", "1.234,57"));

    @Test
    void generatedReportsKeepTheirLanguageAndNumbersAcrossDetailPreviewAndRealExports() throws Exception {
        List<BigDecimal> chineseValues = null;
        List<String> chineseRenderedNumbers = null;
        for (Fixture fixture : FIXTURES) {
            var report = generate(fixture, fixture.prefix() + "{{sales.taxed}}.", List.of("sales.taxed"));
            assertEquals(fixture.language(), report.getOutputLocale());
            var saved = codec.decode(report.getAnalysisText()).orElseThrow();
            assertEquals(Status.SUCCESS, saved.status(), fixture.language());
            assertEquals(13, saved.sections().size());

            List<BigDecimal> values = saved.sections().stream().flatMap(section -> section.metrics().stream())
                    .map(Metric::value).toList();
            if (chineseValues == null) chineseValues = values;
            assertEquals(chineseValues, values);

            String otherUiLanguage = fixture.language().equals("zh-CN") ? "it-IT" : "zh-CN";
            try (var ignored = RequestLocaleContext.bind(otherUiLanguage)) {
                var detail = projection.detail(report, true, true);
                String markdown = detail.getReportAnalysis();
                assertEquals(fixture.language(), detail.getOutputLocale());
                assertTrue(detail.getExportFilename().endsWith("-42"));
                assertTrue(markdown.startsWith("# " + fixture.title()));
                assertEquals(16, markdown.lines().filter(line -> line.startsWith("## ")).count());
                assertTrue(markdown.contains(fixture.prefix() + fixture.amount()), markdown);
                assertTrue(projection.summary(report, true, true).getFinancialSummaryText().contains(fixture.amount()));
                assertFalse(projection.detail(report, false, false).getAnalysis().contains(fixture.amount()));
                assertEquals(otherUiLanguage, RequestLocaleContext.currentLanguage());

                var exporter = new OperatingReportExporter();
                try (var pdf = PDDocument.load(exporter.pdf(markdown, fixture.title(), detail.getOutputLocale()));
                     var slides = new XMLSlideShow(new ByteArrayInputStream(
                             exporter.pptx(markdown, fixture.title(), detail.getOutputLocale())))) {
                    String pdfText = new PDFTextStripper().getText(pdf);
                    String slideText = slides.getSlides().stream().flatMap(slide -> slide.getShapes().stream())
                            .filter(XSLFTextShape.class::isInstance).map(XSLFTextShape.class::cast)
                            .map(XSLFTextShape::getText).collect(Collectors.joining("\n"));
                    for (String text : List.of(markdown, pdfText, slideText)) {
                        assertTrue(text.contains(fixture.title()), text);
                        assertTrue(text.contains(fixture.amount()), text);
                        assertTrue(text.contains(PRODUCT), text);
                        assertTrue(text.contains("41.25"), text);
                        if (!fixture.language().equals("zh-CN")) assertNoFixedChinese(text);
                    }
                    List<String> renderedNumbers = Pattern.compile("\\d+(?:\\.\\d+)?")
                            .matcher(markdown).results().map(match -> match.group()).sorted().toList();
                    if (chineseRenderedNumbers == null) chineseRenderedNumbers = renderedNumbers;
                    assertEquals(chineseRenderedNumbers, renderedNumbers);
                }
            }
        }
    }

    @Test
    void wrongNumbersAndReferencesFailInEveryLanguageAndFailureTextKeepsItsLanguage() throws Exception {
        for (Fixture fixture : FIXTURES) {
            var wrongNumber = generate(fixture, fixture.prefix() + fixture.badNumber(), List.of("sales.taxed"));
            // Positive control: the same sentence with the right reference succeeds, and a forgotten ref is filled in.
            var missingRef = generate(fixture, fixture.prefix() + "{{sales.taxed}}", List.of());
            var completed = codec.decode(missingRef.getAnalysisText()).orElseThrow();
            assertEquals(Status.SUCCESS, completed.status(), fixture.language());
            assertEquals(List.of("sales.taxed"), completed.insights().getFirst().refs());
            var unknownRef = generate(fixture, fixture.prefix() + "{{sales.taxed}}", List.of("sales.taxed", "m9999"));
            var brokenId = generate(fixture, fixture.prefix() + "{{sales.taxe}}", List.of("sales.taxed"));
            var numberFromName = generate(fixture, fixture.prefix() + "3", List.of("sales.taxed"));
            var word = switch (fixture.language()) {
                case "en-US" -> "two hundred";
                case "it-IT" -> "due milioni";
                default -> "三成";
            };
            var spelled = generate(fixture, fixture.prefix() + word, List.of("sales.taxed"));
            for (AIAnalysisResult invalid : List.of(wrongNumber, unknownRef, brokenId, numberFromName, spelled)) {
                assertEquals(fixture.language(), invalid.getOutputLocale());
                var detail = projection.detail(invalid, true, true);
                assertEquals("FAILED", detail.getGenerationStatus());
                assertEquals("MODEL_OUTPUT_INVALID", detail.getFailureCode());
                assertTrue(detail.getAnalysis().contains(detail.getErrorMessage()));
                if (!fixture.language().equals("zh-CN")) assertNoFixedChinese(detail.getAnalysis());
            }
        }
    }

    /** A report that lost conclusions to the checks must say so to the reader, not only in the log. */
    @Test
    void readersAreToldHowManyConclusionsWereLeftOut() throws Exception {
        var notices = Map.of("zh-CN", "有 2 条 AI 结论未通过数据核对，已省略。",
                "en-US", "AI conclusions left out because they failed the data check: 2.",
                "it-IT", "Conclusioni AI omesse perché non hanno superato la verifica dei dati: 2.");
        for (Fixture fixture : FIXTURES) {
            String good = fixture.prefix() + "{{sales.taxed}}", bad = fixture.prefix() + fixture.badNumber();
            List<String> refs = List.of("sales.taxed");
            var partial = reply(fixture, List.of(Map.of("text", good, "refs", refs), Map.of("text", bad, "refs", refs),
                    Map.of("text", good, "refs", refs), Map.of("text", bad, "refs", refs), Map.of("text", good, "refs", refs)));
            // A price reader without finance access still receives the sales notice.
            String shown = projection.detail(partial, true, false).getReportAnalysis();
            String notice = notices.get(fixture.language());
            assertEquals(1, shown.lines().filter(notice::equals).count(), shown);
            assertFalse(shown.contains(fixture.badNumber()), shown);
            assertTrue(new PDFTextStripper().getText(PDDocument.load(new OperatingReportExporter()
                    .pdf(shown, fixture.title(), fixture.language()))).replaceAll("\\s+", "").contains(notice.replace(" ", "")));
            assertFalse(projection.detail(partial, false, false).getAnalysis().contains(notice));

            var complete = generate(fixture, good, refs);
            String words = notice.substring(notice.startsWith("有") ? 4 : 0, notice.length() - 3);
            assertFalse(projection.detail(complete, true, false).getReportAnalysis().contains(words), "no notice when nothing was left out");
            assertFalse(complete.getAnalysisText().contains("omittedConclusions"));
        }
    }

    @Test
    void historicalBodyWithNoSavedLocaleRemainsChineseAndKeepsItsNarrative() throws Exception {
        var report = generate(FIXTURES.getFirst(), "继续跟进{{sales.taxed}}。", List.of("sales.taxed"));
        String historicalPayload = report.getAnalysisText();
        report.setOutputLocale(null);
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            var detail = projection.detail(report, true, true);
            assertEquals("zh-CN", detail.getOutputLocale());
            assertTrue(detail.getReportAnalysis().contains("继续跟进1234.56元。"));
            assertEquals("经营报告-42", detail.getExportFilename());
            assertEquals(historicalPayload, report.getAnalysisText());
        }
    }

    @Test
    void messageCatalogsHaveMatchingKeys() {
        var keys = OutputMessages.keys(OperatingReportOutputText.BUNDLE, "zh-CN");
        assertTrue(keys.size() > 100);
        for (Fixture fixture : FIXTURES)
            assertEquals(keys, OutputMessages.keys(OperatingReportOutputText.BUNDLE, fixture.language()));
    }

    private void assertNoFixedChinese(String text) {
        String prose = text.replace(PRODUCT, "").replace(MATERIAL, "").replace(SELLER, "").replace(REGION, "");
        assertFalse(HAN.matcher(prose).find(), prose);
    }

    private AIAnalysisResult generate(Fixture fixture, String text, List<String> refs) throws Exception {
        return reply(fixture, List.of(Map.of("text", text, "refs", refs)));
    }

    private AIAnalysisResult reply(Fixture fixture, List<Map<String, Object>> conclusions) throws Exception {
        var factories = mock(FactoryRepository.class);
        var factory = new Factory();
        factory.setId(FACTORY);
        factory.setType(FactoryType.FACTORY);
        when(factories.findById(FACTORY)).thenReturn(Optional.of(factory));
        var actor = new User();
        actor.setId(7L);
        actor.setFactoryId(FACTORY);
        actor.setRoleCode("factory_super_admin");
        var permissions = mock(PermissionService.class);
        when(permissions.hasPermission(actor, "procurement:price:view")).thenReturn(true);
        var collector = mock(OperatingReportCollector.class);
        when(collector.collect(any(), eq("monthly"), eq(START), eq(END))).thenReturn(input());
        var repository = mock(AIAnalysisResultRepository.class);
        when(repository.saveAndFlush(any(AIAnalysisResult.class))).thenAnswer(call -> {
            AIAnalysisResult result = call.getArgument(0);
            result.setId(42L);
            return result;
        });
        var model = mock(PythonLLMClient.class);
        String reply = mapper.writeValueAsString(Map.of("conclusions", conclusions));
        // Like the real model, the stub copies the id shown next to the figure in the prompt.
        when(model.chat(anyString(), anyString())).thenAnswer(call -> {
            var shown = Pattern.compile("\"id\":\"(m\\d+)\",\"label\":\"含税销售额\"").matcher(call.getArgument(1, String.class));
            assertTrue(shown.find(), "the prompt lists the sales total");
            return reply.replace("sales.taxed", shown.group(1));
        });
        var generator = new OperatingReportGenerator(factories, permissions, collector, new OperatingReportAssembler(),
                codec, new OperatingReportStore(repository, codec), model, mock(AIReportPromptConfigRepository.class));
        try (var ignored = RequestLocaleContext.bind(fixture.language())) {
            return generator.manual(FACTORY, actor, "monthly", START, END);
        }
    }

    private static OperatingReportAssembler.Input input() {
        var rank = Map.of("salespersonId", 7, "salespersonName", SELLER, "orderCount", 9,
                "totalAmountWithTax", new BigDecimal("1144.56"), "taxableAmount", 1000, "taxAmount", new BigDecimal("144.56"));
        var sales = Map.<String,Object>of("summary", Map.of("orderCount", 10, "assignedOrderCount", 9, "totalAmountWithTax", new BigDecimal("1234.56")),
                "unassigned", Map.of("orderCount", 1, "totalAmountWithTax", 90, "taxableAmount", 80, "taxAmount", 10), "rank", List.of(rank));
        var compare = Map.<String,Object>of("summary", Map.of("totalAmountWithTax", 1000), "rank", List.of(rank));
        var region = Map.<String,Object>of("summary", Map.of("recognizedShare", "0.8"), "regions",
                List.of(Map.of("region", "p", "label", REGION, "totalAmountWithTax", 800, "yoyRate", "0.12")),
                "noAddress", Map.of("totalAmountWithTax", 90), "unrecognized", Map.of("totalAmountWithTax", 100));
        var product = Map.<String,Object>of("productTypeId", "x", "productName", PRODUCT, "grossProfit", "-41.25",
                "marginRate", "-0.20", "revenue", "200.00", "cost", "241.25", "costCoverage", 1);
        var margin = Map.<String,Object>of("rank", List.of(product), "summary", Map.of("costCoverage", "0.5",
                "productCount", 2, "revenue", 400, "costedRevenue", 200, "cost", "241.25", "grossProfit", "-41.25", "marginRate", "-0.20"));
        var inventory = List.of(Map.<String,Object>of("materialTypeId", "m", "materialName", MATERIAL,
                "unit", "箱", "totalQuantity", "11.25", "batchCount", 8, "totalValue", 75));
        return new OperatingReportAssembler.Input("monthly", START, END, "2026-11-01T20:00:00Z",
                List.of(new SourceReceipt("sales-preset/salesperson-performance", "2026-11-01T20:00:00Z", START + ".." + END),
                        new SourceReceipt("sales-preset/regional-comparison", "2026-11-01T20:00:00Z", START + ".." + END + " province"),
                        new SourceReceipt("finance/report/income-statement", "2026-11-01T20:00:00Z", START + ".." + END + " POSTED-only"),
                        new SourceReceipt("ar-ap/aging", "2026-11-01T20:00:00Z", "as of 2026-11-01; outstanding balance by due date"),
                        new SourceReceipt("material-batches/stock-summary", "2026-11-01T20:00:00Z", "current company-owned available remainder after reservations; Java repeatable-read")),
                sales, compare, Map.of(), region, margin, margin,
                List.of(Map.of("current", 500, "days1_30", 110, "days31_60", 0, "days61_90", 0,
                        "days91_120", 20, "days120plus", 30, "total", 660)),
                Map.of("costDataAvailable", false, "totalRevenue", 1000, "pendingDraftVoucherCount", 1),
                inventory, Map.of("m:箱", new BigDecimal("0.75")));
    }
}
