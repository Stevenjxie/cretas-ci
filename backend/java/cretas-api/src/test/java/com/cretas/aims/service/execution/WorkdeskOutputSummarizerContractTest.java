package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.grounding.FactoryNumberProvenance;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Sprint 9 P0.2 fix verification — WorkdeskOutputSummarizer 抓 4 类 dirty 输出
 * (underscore-prefixed key leak / raw JSON dump / bare 项数据指标 template / 太短)
 * + LLM-summarize replace formattedText + message.
 */
class WorkdeskOutputSummarizerContractTest {

    private WorkdeskOutputSummarizer summarizer;
    private DashScopeClient mockLlm;
    private ObjectMapper mapper;

    @BeforeEach
    void setUp() {
        mockLlm = mock(DashScopeClient.class);
        mapper = new ObjectMapper();
        summarizer = new WorkdeskOutputSummarizer(mockLlm, mapper);
        ReflectionTestUtils.setField(summarizer, "enabled", true);
        ReflectionTestUtils.setField(summarizer, "maxChars", 800);
    }

    // ==================== isDirty detection ====================

    @Test
    void isDirty_underscoreKey_returnsTrue() {
        String text = "{\"_toolCount\": 5, \"_executionOrder\": \"sequential\"}";
        assertThat(summarizer.isDirty(text)).isTrue();
    }

    @Test
    void isDirty_bareTemplate_returnsTrue() {
        String text = "查询完成\n包含 5 项数据指标 — 详情请查看下方数据卡片或对应报表模块。";
        assertThat(summarizer.isDirty(text)).isTrue();
    }

    @Test
    void isDirty_executionCompleteBareTemplate_returnsTrue() {
        String text = "执行完成\n包含 3 项数据指标";
        assertThat(summarizer.isDirty(text)).isTrue();
    }

    @Test
    void isDirty_rawJsonDump_returnsTrue() {
        String text = "{\"customer\":{\"data\":[{\"id\":1,\"name\":\"a\"},{\"id\":2,\"name\":\"b\"}]}}";
        assertThat(summarizer.isDirty(text)).isTrue();
    }

    @Test
    void isDirty_cleanChineseSummary_returnsFalse() {
        String text = "根据最新的运营分析报告, 2026年5月期间, 贵公司的销售额达到 ¥611,355 元, " +
                "比上月增长 43568.21%. 重点客户包括叮咚-上海松江冷藏仓等 VIP 客户. " +
                "近 7 天暂无微信记录, 也暂无漏接通话需要跟进.";
        assertThat(summarizer.isDirty(text)).isFalse();
    }

    @Test
    void isDirty_nullOrEmpty_returnsFalse() {
        assertThat(summarizer.isDirty(null)).isFalse();
        assertThat(summarizer.isDirty("")).isFalse();
    }

    @Test
    void isDirty_shortButCleanText_returnsFalse() {
        String text = "今天 (~1 天内) 1 个采购单共 1 行待入库, 请按清单核对实物";
        assertThat(summarizer.isDirty(text)).isFalse();
    }

    // ==================== stripUnderscoreKeys ====================

    @Test
    void stripUnderscoreKeys_dropsTopLevelMetadata() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("customer_priority_query", Map.of("count", 16));
        input.put("_toolCount", 5);
        input.put("_executionOrder", "sequential");

        @SuppressWarnings("unchecked")
        Map<String, Object> cleaned = (Map<String, Object>) summarizer.stripUnderscoreKeys(input);

        assertThat(cleaned).containsKey("customer_priority_query");
        assertThat(cleaned).doesNotContainKey("_toolCount");
        assertThat(cleaned).doesNotContainKey("_executionOrder");
    }

    @Test
    void stripUnderscoreKeys_dropsNestedMetadata() {
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("count", 5);
        nested.put("_reasoning", "internal");

        Map<String, Object> input = new LinkedHashMap<>();
        input.put("haccp_status", nested);

        @SuppressWarnings("unchecked")
        Map<String, Object> cleaned = (Map<String, Object>) summarizer.stripUnderscoreKeys(input);

        @SuppressWarnings("unchecked")
        Map<String, Object> nestedCleaned = (Map<String, Object>) cleaned.get("haccp_status");
        assertThat(nestedCleaned).containsKey("count");
        assertThat(nestedCleaned).doesNotContainKey("_reasoning");
    }

    @Test
    void stripUnderscoreKeys_preservesLists() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("items", List.of(Map.of("id", 1, "_meta", "x"),
                Map.of("id", 2, "_meta", "y")));

        @SuppressWarnings("unchecked")
        Map<String, Object> cleaned = (Map<String, Object>) summarizer.stripUnderscoreKeys(input);

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) cleaned.get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0)).containsKey("id").doesNotContainKey("_meta");
        assertThat(items.get(1)).containsKey("id").doesNotContainKey("_meta");
    }

    // ==================== apply — full integration ====================

    @Test
    void apply_dirtyFormattedText_replacesWithLlmSummary() {
        IntentExecuteResponse response = new IntentExecuteResponse();
        response.setFormattedText("查询完成\n包含 5 项数据指标 — 详情请查看下方数据卡片或对应报表模块。");
        response.setMessage("查询完成\n包含 5 项数据指标 — 详情请查看下方数据卡片或对应报表模块。");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("customer_priority_query", Map.of("count", 16, "message", "共 16 个客户已按优先级排序"));
        data.put("_toolCount", 5);
        data.put("_executionOrder", "sequential");
        response.setResultData(data);
        response.setIntentName("今日客户跟进");

        String llmSummary = "今日有 16 个客户需要跟进, 其中 VIP 客户优先. 近 7 天暂无微信记录.";
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn(llmSummary);

        summarizer.apply(response);

        assertThat(response.getFormattedText()).isEqualTo(llmSummary);
        verify(mockLlm, times(1)).chatFast(anyString(), anyString());
    }

    @Test
    void apply_underscoreKeyInMessage_replacesMessage() {
        IntentExecuteResponse response = new IntentExecuteResponse();
        response.setFormattedText("已生成报告");  // 不脏
        response.setMessage("{\"customer\":{\"data\":[{\"_internal\":\"x\"}]}, \"_toolCount\":1}");
        Map<String, Object> data = new HashMap<>();
        data.put("customer", Map.of("count", 1));
        response.setResultData(data);
        response.setIntentName("test");

        when(mockLlm.chatFast(anyString(), anyString())).thenReturn("已为您找到 1 个客户记录.");

        summarizer.apply(response);

        // formattedText 干净 不动
        assertThat(response.getFormattedText()).isEqualTo("已生成报告");
        // message 脏 已替换
        assertThat(response.getMessage()).isEqualTo("已为您找到 1 个客户记录.");
    }

    @Test
    void apply_cleanResponse_noLlmCall() {
        IntentExecuteResponse response = new IntentExecuteResponse();
        response.setFormattedText("根据最新的运营分析报告, 2026年5月期间, 贵公司的销售额达到 ¥611,355 元, 比上月增长 43568.21%.");
        response.setMessage("根据最新的运营分析报告, 2026年5月期间, 贵公司的销售额达到 ¥611,355 元, 比上月增长 43568.21%.");

        summarizer.apply(response);

        verify(mockLlm, never()).chatFast(anyString(), anyString());
    }

    @Test
    void apply_llmFailure_appliesDeterministicFallback() {
        // 2026-05-23: PR #218 changes contract — when LLM unavailable but resultData
        // is non-empty Map, apply deterministic strip-and-template fallback (not keep dirty).
        IntentExecuteResponse response = new IntentExecuteResponse();
        String original = "查询完成\n包含 5 项数据指标 — 详情请查看下方数据卡片或对应报表模块。";
        response.setFormattedText(original);
        response.setMessage(original);
        response.setResultData(Map.of("foo", "bar"));
        response.setIntentName("test");

        when(mockLlm.chatFast(anyString(), anyString())).thenThrow(new RuntimeException("LLM 429"));

        summarizer.apply(response);

        // LLM failed → deterministic fallback applied (text now clean, contains intent name + structured key)
        assertThat(response.getFormattedText()).isNotEqualTo(original);
        assertThat(response.getFormattedText()).contains("test 数据摘要");
        assertThat(response.getFormattedText()).contains("foo");
        assertThat(summarizer.isDirty(response.getFormattedText())).isFalse();
        // message likewise replaced (was dirty same as formattedText)
        assertThat(response.getMessage()).isNotEqualTo(original);
        assertThat(summarizer.isDirty(response.getMessage())).isFalse();
    }

    @Test
    void apply_llmFailureWithNullResultData_dirtyBareTemplateReplacedWithSafeMessage() {
        // Edge: LLM not called (resultData null) AND buildDeterministicFallback returns
        // null (no data to template). Contract changed by #299 ("summarizer never keeps
        // dirty text — final hard-strip guarantee"): the dirty bare template is NOT kept.
        // It carries no JSON/underscore fragments to strip, so hardStripDirty cannot
        // salvage it and substitutes a clean, actionable last-resort message. Pre-#299
        // this asserted the bare template was kept verbatim ("no-regression"); that
        // behavior was intentionally superseded — keeping a known-dirty bare template
        // re-introduces the very leak WorkdeskOutputSummarizer exists to eliminate.
        IntentExecuteResponse response = new IntentExecuteResponse();
        String original = "查询完成\n包含 5 项数据指标 — 详情请查看下方数据卡片或对应报表模块。";
        response.setFormattedText(original);
        response.setMessage(original);
        response.setResultData(null);  // no data to template
        response.setIntentName("test");

        // LLM not even called because tryLlmSummarize returns null on null resultData
        summarizer.apply(response);

        // Dirty bare template replaced (never kept) with a clean last-resort message.
        assertThat(response.getFormattedText()).isNotEqualTo(original);
        assertThat(response.getMessage()).isNotEqualTo(original);
        assertThat(summarizer.isDirty(response.getFormattedText())).isFalse();
        assertThat(summarizer.isDirty(response.getMessage())).isFalse();
        assertThat(response.getFormattedText()).contains("本次查询已完成");
        assertThat(response.getMessage()).contains("本次查询已完成");
    }

    @Test
    void apply_disabled_noOp() {
        ReflectionTestUtils.setField(summarizer, "enabled", false);
        IntentExecuteResponse response = new IntentExecuteResponse();
        String dirty = "查询完成\n包含 5 项数据指标";
        response.setFormattedText(dirty);
        response.setResultData(Map.of("foo", "bar"));

        summarizer.apply(response);

        verify(mockLlm, never()).chatFast(anyString(), anyString());
        assertThat(response.getFormattedText()).isEqualTo(dirty);
    }

    @Test
    void apply_nullResponse_noOp() {
        // 不应抛异常
        summarizer.apply(null);
        verify(mockLlm, never()).chatFast(anyString(), anyString());
    }

    @Test
    void apply_nullResultData_noLlmCall() {
        IntentExecuteResponse response = new IntentExecuteResponse();
        response.setFormattedText("查询完成\n包含 5 项数据指标");
        response.setResultData(null);

        summarizer.apply(response);

        // formattedText 脏但 resultData null → 无法 summarize
        verify(mockLlm, never()).chatFast(anyString(), anyString());
    }

    @Test
    void apply_llmReturnsTooLong_caps800Chars() {
        IntentExecuteResponse response = new IntentExecuteResponse();
        response.setFormattedText("查询完成\n包含 5 项数据指标");
        response.setResultData(Map.of("foo", "bar"));
        response.setIntentName("test");

        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 100; i++) huge.append("非常长的中文内容. ");
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn(huge.toString());

        summarizer.apply(response);

        assertThat(response.getFormattedText().length()).isLessThanOrEqualTo(803); // 800 + "..."
    }

    @Test
    void apply_rawJsonDumpInMessage_replacesMessage() {
        IntentExecuteResponse response = new IntentExecuteResponse();
        response.setFormattedText("查询完成");  // 短 also dirty
        // 5989-char like the sales-owner pathB
        StringBuilder dump = new StringBuilder("{\"customer_priority_query\":{\"data\":{\"limit\":50,\"count\":16,\"customers\":[");
        for (int i = 0; i < 50; i++) {
            dump.append("{\"id\":").append(i).append(",\"name\":\"客户").append(i).append("\"},");
        }
        dump.append("]}},\"_toolCount\":5}");
        response.setMessage(dump.toString());
        response.setResultData(Map.of("customer_priority_query", Map.of("count", 16)));
        response.setIntentName("今日客户跟进");

        // 摘要里的 16 出自 resultData。原来这里是「50 个客户」—— 50 只在脏的 message 原文里
        // (limit / 50 条明细), 不在喂给模型的 resultData 里; 数字出处闸会 (也应该) 把它换掉,
        // 那个场景见 apply_llmInventsNumber_replacedByDeterministicFallback。这条测守的是
        // 「raw JSON 的 message 被替换」, 不是「模型写什么数都照登」。
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn("今日有 16 个客户需要跟进.");

        summarizer.apply(response);

        // message dirty (raw JSON) → replaced
        assertThat(response.getMessage()).isEqualTo("今日有 16 个客户需要跟进.");
    }

    // ==================== 数字出处闸 (入口 = apply) ====================

    private FactoryNumberProvenance installGate() {
        FactoryNumberProvenance gate = new FactoryNumberProvenance();
        ReflectionTestUtils.setField(summarizer, "numberProvenance", gate);
        return gate;
    }

    private IntentExecuteResponse dirtyWorkdeskResponse() {
        IntentExecuteResponse response = new IntentExecuteResponse();
        String bare = "查询完成\n包含 5 项数据指标 — 详情请查看下方数据卡片或对应报表模块。";
        response.setFormattedText(bare);
        response.setMessage(bare);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("customer_priority_query", Map.of("count", 16, "message", "共 16 个客户已按优先级排序"));
        data.put("customer_revenue_trend", Map.of("total", new java.math.BigDecimal("611355.40")));
        data.put("_toolCount", 5);
        response.setResultData(data);
        response.setIntentName("今日客户跟进");
        return response;
    }

    @Test
    void apply_llmOnlyToolNumbers_passesUnchanged() {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        String llmSummary = "今日有 16 个客户需要跟进, 近 30 天客户收入合计约 61.14 万元.";
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn(llmSummary);

        summarizer.apply(response);

        assertThat(response.getFormattedText()).isEqualTo(llmSummary);
        assertThat(response.getMessage()).isEqualTo(llmSummary);
        // 「必发生」: 闸对这次摘要判了恰好一次 —— 上面的「原样」不是因为闸没跑
        assertThat(gate.total(WorkdeskOutputSummarizer.PROVENANCE_SITE)).isEqualTo(1);
        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE,
                FactoryNumberProvenance.Decision.PASS)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"38 元", "¥38", "38 yuan", "RMB 38", "38 euro"})
    void apply_sameValueWithCurrencyDoesNotPassForMaterialQuantity(String amount) {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        response.setResultData(Map.of("material_batch_query", page(
                Map.of("materialName", "牛肉", "currentQuantity", 38, "quantityUnit", "kg"))));
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn("实际出库金额为 " + amount + "。");

        summarizer.apply(response);

        assertThat(gate.total(WorkdeskOutputSummarizer.PROVENANCE_SITE)).isEqualTo(1);
        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE,
                FactoryNumberProvenance.Decision.PASS)).isZero();
        assertThat(response.getFormattedText()).doesNotContain("实际出库金额为");
        assertThat(response.getFormattedText()).contains(WorkdeskOutputSummarizer.PROVENANCE_FALLBACK_HEADER.trim());
        assertThat(response.getMessage()).isEqualTo(response.getFormattedText());
    }

    @ParameterizedTest
    @ValueSource(strings = {"38 kg", "38千克", "38公斤"})
    void apply_sameValueWithWeightDoesNotPassForAmount(String weight) {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        response.setResultData(Map.of("income_statement_query", Map.of(
                "message", "已生成期间利润表", "data", Map.of("totalCost", 38, "costDataAvailable", true))));
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn("实际出库重量为 " + weight + "。");

        summarizer.apply(response);

        assertThat(gate.total(WorkdeskOutputSummarizer.PROVENANCE_SITE)).isEqualTo(1);
        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE,
                FactoryNumberProvenance.Decision.PASS)).isZero();
        assertThat(response.getFormattedText()).doesNotContain("实际出库重量为");
    }

    @Test
    void apply_englishCurrencyConflictKeepsVerifiedSentence() {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        response.setResultData(Map.of("shipment_query", Map.of(
                "content", List.of(Map.of("productName", "牛肉", "quantity", 38, "unit", "kg")),
                "totalElements", 7, "totalPages", 7, "currentPage", 0, "hasMore", true)));
        String verified = "There are 7 shipment records in the result.";
        when(mockLlm.chatFast(anyString(), anyString()))
                .thenReturn("The amount for the shipment is 38 yuan. " + verified);

        try (var ignored = RequestLocaleContext.bind("en-US")) {
            summarizer.apply(response);
        }

        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE,
                FactoryNumberProvenance.Decision.REDACTED)).isEqualTo(1);
        assertThat(response.getFormattedText()).contains(verified).doesNotContain("38 yuan");
        assertThat(response.getMessage()).isEqualTo(response.getFormattedText());
    }

    @Test
    void apply_italianCurrencyConflictKeepsVerifiedSentenceAndDecimal() {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        response.setResultData(Map.of("shipment_query", page(
                Map.of("productName", "牛肉", "quantity", new BigDecimal("1234.5"), "unit", "kg"))));
        String verified = "Il peso della spedizione è di 1.234,5 kg.";
        when(mockLlm.chatFast(anyString(), anyString()))
                .thenReturn("Il costo della spedizione è di 1.234,5 euro. " + verified);

        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            summarizer.apply(response);
        }

        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE,
                FactoryNumberProvenance.Decision.REDACTED)).isEqualTo(1);
        assertThat(response.getFormattedText()).contains(verified).doesNotContain("1.234,5 euro");
    }

    @Test
    void apply_sameValueCanDescribeBothWeightAndAmountWhenBothAreInToolData() {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        response.setResultData(Map.of("shipment_query", page(
                Map.of("productName", "牛肉", "quantity", 38, "unit", "kg", "totalAmount", 38))));
        String verified = "截至 2026-10-03，实际出库重量 38 千克，实际金额 ¥38。";
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn(verified);

        summarizer.apply(response);

        assertThat(response.getFormattedText()).isEqualTo(verified);
        assertThat(response.getMessage()).isEqualTo(verified);
        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE, FactoryNumberProvenance.Decision.PASS))
                .isEqualTo(1);
    }

    @Test
    void apply_shipmentUnitPriceCanEqualQuantity() {
        assertToolSummaryPass(Map.of("shipment_query", page(
                        Map.of("productName", "牛肉", "quantity", 20, "unit", "kg",
                                "unitPrice", 20, "totalAmount", 400))),
                "发货 20 kg，单价 20 元。");
    }

    @Test
    void apply_receiptQuantityCanEqualAnUnrelatedShipmentAmount() {
        assertToolSummaryPass(Map.of(
                        "receive_quality_check_today", receivingQuality(50),
                        "shipment_query", page(Map.of("quantity", 10, "unit", "kg", "totalAmount", 50))),
                "待质检的收货数量为 50 kg。");
    }

    @Test
    void apply_receiptQuantityUnitRejectsCurrency() {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        response.setResultData(Map.of("receive_quality_check_today", receivingQuality(50)));
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn("待质检的收货金额为 50 元。");

        summarizer.apply(response);

        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE,
                FactoryNumberProvenance.Decision.FALLBACK_TEMPLATE)).isEqualTo(1);
        assertThat(response.getFormattedText()).doesNotContain("待质检的收货金额为");
        assertThat(response.getMessage()).isEqualTo(response.getFormattedText());
    }

    @Test
    void apply_standardHourlyRateCanEqualMaterialWeight() {
        assertToolSummaryPass(Map.of(
                        "canvas_work_process_catalog", Map.of("message", "工序信息",
                                "data", Map.of("processName", "分切", "standardHourlyRate", 25)),
                        "material_batch_query", page(
                                Map.of("materialName", "牛肉", "currentQuantity", 25, "quantityUnit", "kg"))),
                "分切工序的标准时薪为 25 元。");
    }

    @Test
    void apply_additiveUsageAmountUsesTheRowUnit() {
        assertToolSummaryPass(Map.of("additive_compliance_check_quality", Map.of(
                        "message", "请复核添加剂使用量", "data", Map.of("compliant", false,
                                "violations", List.of(Map.of("usageAmount", 38, "unit", "kg"))))),
                "添加剂使用量 38 kg。");
    }

    private void assertToolSummaryPass(Map<String, Object> tools, String summary) {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        response.setResultData(tools);
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn(summary);

        summarizer.apply(response);

        assertThat(response.getFormattedText()).isEqualTo(summary);
        assertThat(response.getMessage()).isEqualTo(summary);
        assertThat(gate.total(WorkdeskOutputSummarizer.PROVENANCE_SITE)).isEqualTo(1);
        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE, FactoryNumberProvenance.Decision.PASS))
                .isEqualTo(1);
    }

    private static Map<String, Object> page(Map<String, Object> row) {
        return Map.of("content", List.of(row), "totalElements", 1, "totalPages", 1,
                "currentPage", 0, "hasMore", true);
    }

    private static Map<String, Object> receivingQuality(int quantity) {
        return Map.of("message", "1 批「质检中」等待质检 (其中今日入库 1 批).",
                "data", Map.of("todayInboundCount", 1, "inspectingCount", 1,
                        "inspectingBatches", List.of(Map.of("materialName", "牛肉",
                                "receiptQuantity", quantity, "quantityUnit", "kg", "status", "INSPECTING"))));
    }

    @Test
    void italianReadAdoptsEquivalentGroupedDecimal() {
        String translation = "La produzione totale è di 317.273,44 kg.";
        assertItalianOutput(translation, translation);
    }

    @Test
    void italianReadRevertsChangedDecimal() {
        assertItalianOutput("La produzione totale è di 317.273,45 kg.", "总产量 317,273.44 kg。");
    }

    private void assertItalianOutput(String translation, String expected) {
        String report = "总产量 317,273.44 kg。";
        var response = IntentExecuteResponse.builder().status("COMPLETED").formattedText(report)
                .message(report).resultData(Map.of("totalOutput", new BigDecimal("317273.44"))).build();
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn(translation);
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            IntentTurnSharedSteps.applyTextFallback(response, summarizer, "F006", true);
        }
        verify(mockLlm).chatFast(anyString(), anyString());
        assertThat(response.getFormattedText()).isEqualTo(expected);
        assertThat(response.getMessage()).isEqualTo(expected);
    }

    @Test
    void localizedReadKeepsTheToolFactsWhenTranslationDropsOrInventsNumbers() {
        String report = "总产量 847 kg，已完成 29 批。";
        for (String translation : List.of("The output is 847 kg.", "The output is 999 kg in 29 batches.")) {
            var response = IntentExecuteResponse.builder().status("COMPLETED").formattedText(report)
                    .message(report).resultData(Map.of("totalOutput", 847, "completedBatches", 29)).build();
            when(mockLlm.chatFast(anyString(), anyString())).thenReturn(translation);
            try (var ignored = RequestLocaleContext.bind("en-US")) {
                IntentTurnSharedSteps.applyTextFallback(response, summarizer, "F006", true);
            }
            assertThat(response.getFormattedText()).isEqualTo(report);
            assertThat(response.getMessage()).isEqualTo(report);
        }
        verify(mockLlm, times(2)).chatFast(anyString(), anyString());
    }

    @Test
    void failedReadDoesNotPresentPartialDataAsAnAnswer() {
        var response = IntentExecuteResponse.builder().status("FAILED").message("查询失败")
                .resultData(Map.of("totalOutput", 847)).build();
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            IntentTurnSharedSteps.applyTextFallback(response, summarizer, "F006", true);
        }
        assertThat(response.getFormattedText()).contains("Non è disponibile").doesNotContain("847");
        assertThat(response.getStatus()).isEqualTo("FAILED");
    }

    @Test
    void apply_existingEnglishUnsourcedNumberKeepsLocalizedUnavailableResponse() {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        response.setResultData(Map.of("netWeight", 38, "unit", "kg"));
        when(mockLlm.chatFast(anyString(), anyString()))
                .thenReturn("The cost for the shipment is 999 yuan. The weight is 38 kg.");

        try (var ignored = RequestLocaleContext.bind("en-US")) {
            summarizer.apply(response);
        }

        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE,
                FactoryNumberProvenance.Decision.FALLBACK_TEMPLATE)).isEqualTo(1);
        assertThat(response.getFormattedText()).isEqualTo("A verified answer in English is unavailable. Please try again.");
    }

    @Test
    void apply_llmInventsNumber_replacedByDeterministicFallback() {
        FactoryNumberProvenance gate = installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        // 生产上真出现过的那个数 (见上面 isDirty_cleanChineseSummary 的样本)
        when(mockLlm.chatFast(anyString(), anyString()))
                .thenReturn("今日有 16 个客户需要跟进, 销售额比上月增长 43568.21%.");

        summarizer.apply(response);

        assertThat(response.getFormattedText())
                .doesNotContain("43568")
                .contains(WorkdeskOutputSummarizer.PROVENANCE_FALLBACK_HEADER.trim())
                // 工具算出的客户数在 (措辞随工具消息, 只钉数字本身)
                .containsPattern("(?<!\\d)16(?!\\d)");
        assertThat(response.getMessage()).isEqualTo(response.getFormattedText());
        assertThat(summarizer.isDirty(response.getFormattedText())).isFalse();
        assertThat(gate.count(WorkdeskOutputSummarizer.PROVENANCE_SITE,
                FactoryNumberProvenance.Decision.FALLBACK_TEMPLATE)).isEqualTo(1);
    }

    @Test
    void apply_llmCountsByStatusItself_replaced() {
        // 校准实测里最常见的一类: 模型自己按状态去数「有几个」, 而且多数数错了
        installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        when(mockLlm.chatFast(anyString(), anyString()))
                .thenReturn("今日有 16 个客户需要跟进, 其中 VIP 客户 5 个.");

        summarizer.apply(response);

        assertThat(response.getFormattedText()).doesNotContain("VIP 客户 5 个");
    }

    @Test
    void apply_datesAndWindowsInSummary_areNotTreatedAsNumbers() {
        installGate();
        IntentExecuteResponse response = dirtyWorkdeskResponse();
        String llmSummary = "截至 2026-10-03, 近 7 天共 16 个客户需要跟进, 排序依据:\n1. 优先级\n2. 金额";
        when(mockLlm.chatFast(anyString(), anyString())).thenReturn(llmSummary);

        summarizer.apply(response);

        assertThat(response.getFormattedText()).isEqualTo(llmSummary);
    }
}
