package com.cretas.aims.service.reports;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.entity.AIAnalysisResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.config.AIReportPromptConfigRepository;
import com.cretas.aims.service.PermissionService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** B770: the scheduled report must fit the local 27B (16k window, about 110 tokens read per second). */
class OperatingReportModelInputContractTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 10);
    private final ObjectMapper mapper = new ObjectMapper();
    private final OperatingReportCodec codec = new OperatingReportCodec(mapper);

    /** Material i is worth i yuan; material 0 has no confirmed cost. */
    private static OperatingReportAssembler.Input input(int materials, int sellers) {
        List<Map<String, Object>> stock = new ArrayList<>(), people = new ArrayList<>();
        Map<String, BigDecimal> coverage = new HashMap<>();
        for (int i = 0; i < materials; i++) {
            String id = "e70f0ac2-65cd-4b5f-a450-" + String.format("%012d", i);
            stock.add(Map.of("materialTypeId", id, "unit", "kg", "materialName", "物料" + i,
                    "totalQuantity", new BigDecimal("1999.000000"), "batchCount", 3, "totalValue", new BigDecimal(i + ".00000000")));
            coverage.put(id + ":kg", i == 0 ? new BigDecimal("0.5") : BigDecimal.ONE);
        }
        for (int i = 0; i < sellers; i++) people.add(Map.of("salespersonId", i, "salespersonName", "业务员" + i,
                "totalAmountWithTax", sellers - i, "orderCount", 1));
        Map<String, Object> sales = Map.of("rank", people,
                "summary", Map.of("orderCount", sellers, "totalAmountWithTax", 12345));
        return new OperatingReportAssembler.Input("daily", DAY, DAY, DAY + "T20:00:00", List.of(),
                sales, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), List.of(), Map.of(), stock, coverage);
    }

    private static List<String> ids(OperatingReportSnapshot snapshot) {
        return snapshot.sections().stream().flatMap(s -> s.metrics().stream()).map(OperatingReportSnapshot.Metric::id).toList();
    }

    @Test void largeFactoryStaysInsideTheLocalModelBudget() throws Exception {
        var full = new OperatingReportAssembler().assemble(input(300, 80));
        assertTrue(codec.encode(full).length() > 100_000, "the fixture must be the oversized case");
        var model = codec.modelInput(full);

        assertTrue(model.json().length() <= OperatingReportModelInput.MAX_CHARS, "length=" + model.json().length());
        assertTrue(model.partial());
        // Totals survive the cut; only per-item rows are dropped.
        for (String id : ids(full)) {
            if (id.indexOf('.') == id.lastIndexOf('.')) assertTrue(ids(model.snapshot()).contains(id), id);
        }
        JsonNode inventory = null;
        for (JsonNode section : mapper.readTree(model.json()).path("sections")) {
            if ("存货估值与成本覆盖".equals(section.path("title").asText())) inventory = section;
        }
        assertNotNull(inventory);
        assertEquals(300, inventory.path("rowsNotShown").asInt() + inventory.path("metrics").size());
        var shown = ids(model.snapshot()).stream().filter(id -> id.startsWith("inventory.") && id.endsWith(".value")).toList();
        assertTrue(shown.stream().anyMatch(id -> id.contains("-000000000299:")), "most valuable stock first: " + shown);
        assertTrue(shown.stream().anyMatch(id -> id.contains("-000000000000:")), "missing cost is kept visible: " + shown);
        assertTrue(ids(model.snapshot()).stream().anyMatch(id -> id.contains("-000000000299:kg.quantity")));
    }

    @Test void smallFactoryLosesNoFigureAndNoNotice() throws Exception {
        var full = new OperatingReportAssembler().assemble(input(3, 1));
        var model = codec.modelInput(full);
        assertEquals(ids(full), ids(model.snapshot()));
        assertFalse(model.partial());
        assertFalse(model.json().contains("rowsNotShown"));
        assertFalse(model.json().contains("sourcePath") || model.json().contains("\"detail\""));
        JsonNode missing = null;
        for (JsonNode section : mapper.readTree(model.json()).path("sections")) for (JsonNode metric : section.path("metrics")) {
            if (model.ids().get(metric.path("id").asText()).endsWith("-000000000000:kg.value")) missing = metric;
        }
        assertNotNull(missing);
        assertTrue(missing.has("value") && missing.path("value").isNull(), "a missing figure stays null, never absent or zero");
        assertEquals(0.5, missing.path("coverage").asDouble());
    }

    /** F006 12-17: stored ids like inventory.RMT_F006_LSM_03b29205e7391382:kg.quantity were miscopied and the report was refused. */
    @Test void modelSeesShortIdsAndTheReportKeepsTheStoredOnes() throws Exception {
        var model = codec.modelInput(new OperatingReportAssembler().assemble(input(300, 80)));
        assertEquals(new HashSet<>(ids(model.snapshot())), new HashSet<>(model.ids().values()));
        assertFalse(model.json().contains("e70f0ac2-65cd"), "no stored id reaches the model");
        String shortId = null;
        for (JsonNode section : mapper.readTree(model.json()).path("sections")) for (JsonNode metric : section.path("metrics")) {
            assertTrue(metric.path("id").asText().matches("m[0-9]{1,3}"), metric.path("id").asText());
            if (metric.path("label").asText().startsWith("物料299 ") && !metric.path("value").isNull()) shortId = metric.path("id").asText();
        }
        assertNotNull(shortId);
        String stored = model.ids().get(shortId);
        assertTrue(stored.contains("-000000000299:"), stored);

        var insight = codec.parseModelOutput("{\"conclusions\":[{\"text\":\"物料299 占用 {{" + shortId + "}}，先消化库存\",\"refs\":[\"" + shortId + "\"]}]}", model).insights().getFirst();
        assertEquals("物料299 占用 {{" + stored + "}}，先消化库存", insight.text());
        assertEquals(List.of(stored), insight.refs());
        for (String bad : List.of("看 {{m9999}}", "看 " + shortId)) {
            assertThrows(IllegalArgumentException.class, () -> codec.parseModelOutput(
                    "{\"conclusions\":[{\"text\":\"" + bad + "\",\"refs\":[]}]}", model), bad);
        }
    }

    @Test void scheduledReportSendsTheBoundedInputAndSavesEveryFigure() throws Exception {
        var factories = mock(FactoryRepository.class);
        var factory = new Factory();
        factory.setId("SYNTH-A");
        factory.setType(FactoryType.FACTORY);
        factory.setIsActive(true);
        when(factories.findById("SYNTH-A")).thenReturn(Optional.of(factory));
        var collector = mock(OperatingReportCollector.class);
        when(collector.collect(any(), eq("daily"), eq(DAY), eq(DAY))).thenReturn(input(300, 80));
        var model = mock(PythonLLMClient.class);
        when(model.chatForAutomaticReport(any(), anyString(), anyString())).thenReturn(OperatingReportTestResponse.completed());
        var store = mock(OperatingReportStore.class);
        when(store.save(anyString(), any(), eq(true))).thenAnswer(call -> {
            var row = new AIAnalysisResult();
            row.setAnalysisText(codec.encode(call.getArgument(1)));
            return row;
        });
        new OperatingReportGenerator(factories, mock(PermissionService.class), collector, new OperatingReportAssembler(),
                codec, store, model, mock(AIReportPromptConfigRepository.class)).scheduled("SYNTH-A", "daily", DAY, DAY);

        var prompt = ArgumentCaptor.forClass(String.class);
        verify(model).chatForAutomaticReport(any(), anyString(), prompt.capture());
        assertTrue(prompt.getValue().length() < OperatingReportModelInput.MAX_CHARS + 2_500, "length=" + prompt.getValue().length());
        assertTrue(prompt.getValue().contains("只列了一部分"), "the model is told the list is partial");
        var saved = ArgumentCaptor.forClass(OperatingReportSnapshot.class);
        verify(store).save(eq("SYNTH-A"), saved.capture(), eq(true));
        assertEquals(300, ids(saved.getValue()).stream().filter(id -> id.startsWith("inventory.") && id.endsWith(".value")).count());
    }
}
