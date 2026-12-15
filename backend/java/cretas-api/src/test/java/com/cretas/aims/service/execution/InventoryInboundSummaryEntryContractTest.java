package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.material.InventoryInboundSummaryTool;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.config.UnitOfMeasurementRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsInboundLedgerRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.inventory.InventoryInboundSummaryService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B291: the 11-24 F006 retest sentences, run through the real AI execute entry after the decision model picked the
 * period inbound summary. 「本月成品入库总重量」 must answer with per-unit totals and must not ask for a batch number;
 * the sentence's 「本月」 must reach the repository as this month's range.
 */
class InventoryInboundSummaryEntryContractTest {

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .registerModule(new PriceSensitiveJacksonConfig().priceSensitiveJacksonModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final MaterialBatchRepository materialBatches = mock(MaterialBatchRepository.class);
    private final FinishedGoodsInboundLedgerRepository ledger = mock(FinishedGoodsInboundLedgerRepository.class);
    private StreamTurnCollectorEntryParityContractTest.Harness harness;
    private AuthenticatedActor actor;
    private MockMvc mvc;
    private AIIntentConfig summary;
    private InventoryInboundSummaryTool tool;

    @BeforeEach
    void setUp() throws Exception {
        PriceSensitiveContext.clear();
        harness = new IntentRetest1124EntryContractTest().harness();
        actor = harness.actor();
        PriceFieldResponseAdvice priceAdvice = new PriceFieldResponseAdvice();
        tool = new InventoryInboundSummaryTool(new InventoryInboundSummaryService(materialBatches, ledger,
                new UnitContractServiceImpl(mock(UnitOfMeasurementRepository.class), null, null, null)),
                Clock.systemUTC());
        summary = register("INVENTORY_INBOUND_PERIOD_SUMMARY", tool, priceAdvice);
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                        harness.recognizer, harness.facade(), null, null, null, jwt, harness.configService))
                .setControllerAdvice(priceAdvice)
                .addFilters(new PriceSensitiveContextFilter())
                .build();
        when(materialBatches.sumInboundFlowBySourceAndUnit(eq(actor.factoryId()), any(), any())).thenReturn(List.of(
                new Object[]{"PURCHASE_RECEIVE", "kg", false, 3L, new BigDecimal("145.500000"), 1L},
                new Object[]{"CUSTOMER_MATERIAL_ARRIVAL", "箱", false, 1L, new BigDecimal("10.000000"), 0L}));
        // 成品入库流水: 首次实收 + 追加实收 (同一批 B1) 合计 130 kg / 12 箱; 调拨转入 50 kg 单列不计入。KG 与 kg 归成一行。
        when(ledger.firstOccurredAt(actor.factoryId())).thenReturn(java.sql.Timestamp.valueOf("2026-01-01 00:00:00"));
        when(ledger.sumBySourceAndUnit(eq(actor.factoryId()), any(), any())).thenReturn(List.of(
                new Object[]{"PRODUCTION_RECEIPT", "kg", 2L, new BigDecimal("100.0000")},
                new Object[]{"PRODUCTION_RECEIPT_APPEND", "KG", 1L, new BigDecimal("30.0000")},
                new Object[]{"PRODUCTION_RECEIPT", "箱", 1L, new BigDecimal("12.0000")},
                new Object[]{"TRANSFER_IN", "kg", 1L, new BigDecimal("50.0000")}));
        when(ledger.batchesByUnit(eq(actor.factoryId()), any(), any(), any())).thenReturn(List.of(
                new Object[]{"kg", "B1"}, new Object[]{"KG", "B1"}, new Object[]{"kg", "B2"}, new Object[]{"箱", "B3"}));
    }

    @AfterEach
    void clearPriceContext() {
        PriceSensitiveContext.clear();
    }

    @Test
    void finishedGoodsInboundWeightThisMonthAnswersWithoutABatchNumber() throws Exception {
        JsonNode response = execute("本月成品入库总重量是多少公斤？", Map.of());

        String text = bodyText(response);
        assertThat(text).contains("130 kg", "12 箱", "共 3 批", "另有调拨转入 50 kg")
                .doesNotContain("批次号", "库存金额", "¥", "180", "不可用");
        assertThat(response.path("status").asText()).isEqualTo("SUCCESS");
        LocalDate[] range = finishedRange();
        assertThat(range[0]).isEqualTo(range[1].withDayOfMonth(1));
        assertThat(range[0].getMonth()).isEqualTo(range[1].getMonth());
        assertThat(response.at("/resultData/appliedTimeRange/from").asText()).isEqualTo(range[0].toString());
        assertThat(response.at("/resultData/appliedTimeRange/to").asText()).isEqualTo(range[1].toString());
    }

    @Test
    void rawInboundWeightThisMonthIsSummedPerUnitNotListed() throws Exception {
        JsonNode response = execute("本月原料入库重量是多少？", Map.of());

        String text = bodyText(response);
        assertThat(text).contains("145.5 kg", "10 箱", "共 4 批").doesNotContain("155.5", "批次号");
        assertThat(response.at("/resultData/appliedTimeRange/from").asText())
                .isEqualTo(response.at("/resultData/appliedTimeRange/to").asText().substring(0, 8) + "01");
    }

    @Test
    void recentInboundAtEntryUsesAndStatesDefaultWeek() throws Exception {
        LocalDate today = LocalDate.now();
        JsonNode response = execute("最近的入库记录", Map.of());
        LocalDate[] range = finishedRange();
        assertThat(range).containsExactly(today.minusDays(6), today);
        assertThat(bodyText(response)).contains(range[0].toString(), range[1].toString(), "130 kg")
                .doesNotContain("NEED_MORE_INFO");
    }

    @Test
    void inboundWithoutTimeAtEntryUsesDispatcherDefault() throws Exception {
        LocalDate today = LocalDate.now();
        JsonNode response = execute("入库汇总", Map.of());
        LocalDate[] range = finishedRange();
        assertThat(range).containsExactly(today.minusDays(6), today);
        assertThat(bodyText(response)).contains("没说时间，按最近 7 天", range[0].toString(), range[1].toString(), "130 kg")
                .doesNotContain("NEED_MORE_INFO", "请问要统计哪段时间", "默认按最近 7 天");
    }
    @Test
    void toolExecuteUsesExplicitDatesWithoutDefaultNotice() throws Exception {
        JsonNode response = runTool(Map.of("startDate", "2026-02-01", "endDate", "2026-02-03"));
        assertThat(response.path("success").asBoolean()).isTrue();
        assertThat(finishedRange()).containsExactly(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 3));
        assertThat(response.at("/data/message").asText()).contains("130 kg").doesNotContain("默认");
    }

    @Test
    void toolMessageStatesAppliedRangeEvenWhenSummaryOnlyHasTotals() throws Exception {
        InventoryInboundSummaryService summaryService = mock(InventoryInboundSummaryService.class);
        when(summaryService.summarize(eq(actor.factoryId()), any(), any(), any()))
                .thenReturn(Map.of("message", "成品入库 130 kg"));
        tool = new InventoryInboundSummaryTool(summaryService, Clock.systemUTC());
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", new PriceFieldResponseAdvice());
        JsonNode response = runTool(Map.of("startDate", "2026-02-01", "endDate", "2026-02-03"));
        assertThat(response.path("success").asBoolean()).isTrue();
        assertThat(response.at("/data/message").asText()).contains("2026-02-01", "2026-02-03", "130 kg");
    }
    @Test
    void toolExecuteDefaultsUsingShanghaiDateAndStatesRange() throws Exception {
        tool = new InventoryInboundSummaryTool(new InventoryInboundSummaryService(materialBatches, ledger,
                new UnitContractServiceImpl(mock(UnitOfMeasurementRepository.class), null, null, null)),
                Clock.fixed(Instant.parse("2026-12-05T17:30:00Z"), ZoneOffset.UTC));
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", new PriceFieldResponseAdvice());
        JsonNode response = runTool(Map.of());
        assertThat(response.path("success").asBoolean()).as(response.toString()).isTrue();
        assertThat(finishedRange()).containsExactly(LocalDate.of(2026, 11, 30), LocalDate.of(2026, 12, 6));
        assertThat(response.at("/data/message").asText()).contains("默认", "最近 7 天", "2026-11-30", "2026-12-06", "130 kg");
    }

    @Test
    void finishedPeriodRespectsLedgerStart() throws Exception {
        when(ledger.firstOccurredAt(actor.factoryId())).thenReturn(java.sql.Timestamp.valueOf("2026-12-04 01:56:00"));
        var covered = runTool(Map.of("startDate", "2026-12-05", "endDate", "2026-12-10", "inboundType", "FINISHED"));
        assertThat(covered.at("/data/message").asText()).contains("130 kg", "2026-12-05", "2026-12-10");
        var before = runTool(Map.of("startDate", "2026-12-01", "endDate", "2026-12-03", "inboundType", "FINISHED"));
        assertThat(before.at("/data/message").asText()).contains("不可用").doesNotContain("130 kg", "0 kg");
    }

    @Test
    void toolExecuteRejectsInvalidExplicitDate() throws Exception {
        JsonNode response = runTool(Map.of("startDate", "not-a-date"));
        assertThat(response.path("success").asBoolean()).isFalse();
        assertThat(response.path("error").asText()).contains("无法识别的日期 startDate");
        verify(ledger, never()).sumBySourceAndUnit(any(), any(), any());
    }

    @Test
    void toolExecuteRejectsEitherIncompleteRange() throws Exception {
        for (Map<String, Object> args : List.<Map<String, Object>>of(
                Map.of("startDate", "2026-02-01"), Map.of("endDate", "2026-02-03"))) {
            JsonNode response = runTool(args);
            assertThat(response.path("success").asBoolean()).isFalse();
            assertThat(response.path("error").asText()).contains("请输入有效的入库日期范围");
        }
        verify(ledger, never()).sumBySourceAndUnit(any(), any(), any());
    }

    private JsonNode runTool(Map<String, Object> args) throws Exception {
        return mapper.readTree(tool.execute(ToolCall.of("t1", tool.getToolName(), mapper.writeValueAsString(args)),
                Map.of("factoryId", actor.factoryId(), "userId", actor.id())));
    }

    private LocalDate[] finishedRange() {
        ArgumentCaptor<LocalDateTime> from = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> to = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(ledger).sumBySourceAndUnit(eq(actor.factoryId()), from.capture(), to.capture());
        verify(materialBatches, never()).findByFactoryIdAndBatchNumber(any(), any());
        return new LocalDate[]{from.getValue().toLocalDate(), to.getValue().toLocalDate().minusDays(1)};
    }

    private AIIntentConfig register(String code, AbstractBusinessTool tool, PriceFieldResponseAdvice priceAdvice) {
        AIIntentConfig config = harness.intent(code, code, tool.getToolName(), ToolExecutor.AccessMode.READ);
        config.setIntentCategory("QUERY");
        config.setSensitivityLevel("LOW");
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", priceAdvice);
        when(harness.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        return config;
    }

    private JsonNode execute(String question, Map<String, Object> extra) throws Exception {
        harness.recognizerAnswers(IntentMatchResult.builder().userInput(question)
                .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(summary).build());
        var body = new java.util.HashMap<String, Object>(Map.of("userInput", question, "mode", "READ"));
        body.putAll(extra);
        var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                        .header("Authorization", "Bearer test-only")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .requestAttr("userId", actor.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andReturn().getResponse();
        JsonNode data = mapper.readTree(response.getContentAsByteArray()).path("data");
        assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("SUCCESS");
        assertThat(data.path("intentCode").asText()).isEqualTo("INVENTORY_INBOUND_PERIOD_SUMMARY");
        return data;
    }

    private static String bodyText(JsonNode response) {
        return response.path("formattedText").asText() + " " + response.path("message").asText();
    }
}
