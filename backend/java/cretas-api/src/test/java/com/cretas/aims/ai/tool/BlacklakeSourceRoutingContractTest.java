package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.tool.impl.quality.QualityDefectQueryTool;
import com.cretas.aims.ai.tool.impl.report.ReportBatchYieldRankTool;
import com.cretas.aims.ai.tool.impl.report.ReportProductionTool;
import com.cretas.aims.client.BlacklakeMetricClient;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.service.QualityDefectService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import com.cretas.aims.service.integration.ExternalSystem;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * B476/B478: 有 ACTIVE 黑湖授权的工厂, 生产类 Tool 用结构化参数问 Python 作答 (Tool 执行 + 真实格式化器);
 * Python 失败 ⇒ 明确错误、不回 0; 无授权工厂与 main 一致 (阴性对照)。
 */
class BlacklakeSourceRoutingContractTest {

    private static final String LSM = "LIUSHANMEN";
    private static final String F006 = "F006";
    private static final LocalDate FROM = LocalDate.of(2026, 11, 16);
    private static final LocalDate TO = LocalDate.of(2026, 11, 22);
    /** Python 结构化接口在真实形状数据上的回答 (见 test_blacklake_metric_contract.py)。 */
    private static final String PY_GOOD = "2026-11-16 至 2026-11-22：成品入库良品量：9473.73 KG。 来源：黑湖 · 采集于 2026-11-26 08:01 北京时间。";
    private static final String PY_DEFECTS = "2026-11-16 至 2026-11-22，各工序不良数量：共 3 个分项，1 项有不良；按 KG 计，最高的是砍排修油（523.00 KG）。\n"
            + "KG：砍排修油 523.00 KG。\n其余 2 项为 0。 来源：黑湖 · 采集于 2026-11-26 08:01 北京时间。";
    private static final String PY_YIELD = "2026-10-01 至 2026-10-31，全厂出成率为 98.7%，按 22 张可比工单计算（共 58 张工单）。";

    private final ExternalIntegrationService integrations = mock(ExternalIntegrationService.class);
    private final BlacklakeMetricClient client = mock(BlacklakeMetricClient.class);

    BlacklakeSourceRoutingContractTest() {
        when(integrations.hasActiveIntegration(LSM, ExternalSystem.BLACKLAKE)).thenReturn(true);
        when(integrations.hasActiveIntegration(F006, ExternalSystem.BLACKLAKE)).thenReturn(false);
    }

    private static String reply(String intentCode, String category, Map<String, Object> toolResult) {
        return new ResultFormatterServiceImpl().format(IntentExecuteResponse.builder()
                .intentCode(intentCode).intentCategory(category).status("SUCCESS").resultData(toolResult).build());
    }

    // ── 产量: report_production ───────────────────────────────────────────

    private final ReportService reportService = mock(ReportService.class);

    private ReportProductionTool production() {
        ReportProductionTool tool = new ReportProductionTool();
        ReflectionTestUtils.setField(tool, "reportService", reportService);
        ReflectionTestUtils.setField(tool, "externalIntegrationService", integrations);
        ReflectionTestUtils.setField(tool, "blacklakeMetricClient", client);
        ReflectionTestUtils.setField(tool, "clock", Clock.fixed(Instant.parse("2026-11-24T16:00:00Z"), ZoneOffset.UTC));
        return tool;
    }

    private String askProduction(String factoryId) {
        Map<String, Object> params = new HashMap<>(Map.of("period", "week", "startDate", FROM.toString(), "endDate", TO.toString()));
        Map<String, Object> result = ReflectionTestUtils.invokeMethod(production(), "doExecute", factoryId, params, Map.of());
        return reply("REPORT_PRODUCTION", "REPORT", result);
    }

    @Test
    void blacklakeFactoryProductionIsAnsweredFromBlacklakeWithTheModelsDates() throws Exception {
        when(client.answer(LSM, "good", FROM, TO, null)).thenReturn(PY_GOOD);

        String text = askProduction(LSM);

        assertThat(text).isEqualTo(PY_GOOD);
        assertThat(text).doesNotContain("SmartBI").doesNotContain("0 kg").doesNotContain("总产量");
        verifyNoInteractions(reportService); // 本系统表不是这家的数据来源
    }

    @Test
    void blacklakeFactoryProductionReadFailureIsAnErrorNotZero() throws Exception {
        when(client.answer(eq(LSM), eq("good"), any(), any(), isNull())).thenThrow(new IOException("HTTP 503"));

        String text = askProduction(LSM);

        assertThat(text).contains("没能读到黑湖数据").contains("不报产量").contains("不是 0");
        assertThat(text).doesNotContain("总产量").doesNotContain("0 kg");
        verifyNoInteractions(reportService);
    }

    @Test
    void factoryWithoutBlacklakeKeepsLocalProductionReport() throws Exception {
        Map<String, Object> zero = new HashMap<>(Map.of("totalOutput", BigDecimal.ZERO, "dailyOutput", List.of()));
        when(reportService.getProductionReport(F006, FROM, TO)).thenReturn(zero);

        assertThat(askProduction(F006)).contains("总产量: 0 kg").doesNotContain("黑湖");
        verify(client, never()).answer(anyString(), anyString(), any(), any(), any());
    }

    // ── 不良: quality_defect_query ────────────────────────────────────────

    private final QualityDefectService defectService = mock(QualityDefectService.class);

    private QualityDefectQueryTool defects() {
        QualityDefectQueryTool tool = new QualityDefectQueryTool() {
            @Override
            protected LocalDate today() {
                return LocalDate.of(2026, 11, 26);
            }
        };
        ReflectionTestUtils.setField(tool, "qualityDefectService", defectService);
        ReflectionTestUtils.setField(tool, "externalIntegrationService", integrations);
        ReflectionTestUtils.setField(tool, "blacklakeMetricClient", client);
        return tool;
    }

    /** 与 ToolDispatchService 相同: 句子时间放进 SAID, 执行前 prepare, 执行后 annotate, 再交格式化器。 */
    private String askDefects(String factoryId, Map<String, Object> extra) {
        QualityDefectQueryTool tool = defects();
        Map<String, Object> params = new HashMap<>(extra);
        params.put(TimeRangeFilter.SAID, FROM + "~" + TO);
        params.put("startDate", FROM.toString());
        params.put("endDate", TO.toString());
        TimeRangeFilter.prepare(tool.getParametersSchema(), params);
        Map<String, Object> result = ReflectionTestUtils.invokeMethod(tool, "doExecute", factoryId, params, Map.of());
        return reply("QUALITY_DEFECT_QUERY", "QUALITY", TimeRangeFilter.annotate(tool.getParametersSchema(), params, result));
    }

    @Test
    void blacklakeFactoryDefectsListTheNonZeroStagesForTheSaidWeek() throws Exception {
        when(client.answer(LSM, "defects", FROM, TO, null)).thenReturn(PY_DEFECTS);

        String text = askDefects(LSM, Map.of());

        assertThat(text).isEqualTo(PY_DEFECTS).contains("砍排修油 523.00 KG");
        // 线上症状: 「共 0 条不良记录」+「不能按时间筛选」; 两者都不得出现
        assertThat(text).doesNotContain("共 0 条").doesNotContain("不能按时间").doesNotContain("SmartBI");
        verifyNoInteractions(defectService);
    }

    @Test
    void blacklakeFactoryDefectsWithoutSaidTimeUseAStatedSevenDayWindow() throws Exception {
        LocalDate from = LocalDate.of(2026, 11, 20);
        LocalDate to = LocalDate.of(2026, 11, 26);
        when(client.answer(LSM, "defects", from, to, null)).thenReturn("2026-11-20 至 2026-11-26，各工序不良数量全部为 0（共 3 项）。");
        Map<String, Object> result = ReflectionTestUtils.invokeMethod(defects(), "doExecute", LSM, new HashMap<String, Object>(), Map.of());

        assertThat(reply("QUALITY_DEFECT_QUERY", "QUALITY", result)).startsWith("2026-11-20 至 2026-11-26");
    }

    @Test
    void blacklakeFactoryDefectsSayWhenALocalOnlyFilterCannotApply() throws Exception {
        when(client.answer(LSM, "defects", FROM, TO, null)).thenReturn(PY_DEFECTS);

        assertThat(askDefects(LSM, Map.of("status", "OPEN"))).startsWith("（黑湖报工不区分处理状态").endsWith(PY_DEFECTS);
    }

    @Test
    void blacklakeFactoryDefectReadFailureIsAnErrorNotZeroRecords() throws Exception {
        when(client.answer(eq(LSM), eq("defects"), any(), any(), isNull())).thenThrow(new IOException("timeout"));

        String text = askDefects(LSM, Map.of());

        assertThat(text).contains("没能读到黑湖数据").contains("不报不良").doesNotContain("共 0 条");
        verifyNoInteractions(defectService);
    }

    @Test
    void factoryWithoutBlacklakeKeepsLocalDefectList() throws Exception {
        when(defectService.listDefects(eq(F006), any(), any(), any(), any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(PageResponse.<com.cretas.aims.entity.QualityDefect>of(List.of(), 1, 20, 0L));

        String text = askDefects(F006, Map.of());

        assertThat(text).contains("共 0 条不良记录").doesNotContain("黑湖");
        verify(client, never()).answer(anyString(), anyString(), any(), any(), any());
    }

    // ── 出成率: report_batch_yield_rank (批次视图) ─────────────────────────

    private final ProductionBatchRepository batches = mock(ProductionBatchRepository.class);

    private Map<String, Object> askYield(String factoryId) {
        ReportBatchYieldRankTool tool = new ReportBatchYieldRankTool() {
            @Override
            protected LocalDate today() {
                return LocalDate.of(2026, 11, 26);
            }
        };
        ReflectionTestUtils.setField(tool, "batchRepository", batches);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "llmCostScope", ProcessSecretLlmCostScope.standalone());
        ReflectionTestUtils.setField(tool, "externalIntegrationService", integrations);
        ReflectionTestUtils.setField(tool, "blacklakeMetricClient", client);
        Map<String, Object> params = new HashMap<>(Map.of("view", "batch", "startDate", "2026-10-01", "endDate", "2026-10-31"));
        return ReflectionTestUtils.invokeMethod(tool, "doExecute", factoryId, params, Map.of());
    }

    @Test
    void blacklakeFactoryYieldIsTheCostPageReading() throws Exception {
        when(client.answer(LSM, "yield", LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31), null)).thenReturn(PY_YIELD);

        assertThat(reply("REPORT_BATCH_YIELD_RANK", "REPORT", askYield(LSM))).isEqualTo(PY_YIELD);
        verifyNoInteractions(batches);
    }

    @Test
    void blacklakeFactoryYieldReadFailureIsAnError() throws Exception {
        when(client.answer(eq(LSM), eq("yield"), any(), any(), isNull())).thenThrow(new IOException("HTTP 500"));

        assertThat(reply("REPORT_BATCH_YIELD_RANK", "REPORT", askYield(LSM)))
                .contains("没能读到黑湖数据").contains("不报出成率").doesNotContain("%");
    }

    @Test
    void factoryWithoutBlacklakeKeepsLocalBatchRanking() throws Exception {
        when(batches.findBatchesInDateRange(eq(F006), any(), any())).thenReturn(List.of());

        Map<String, Object> result = askYield(F006);

        assertThat(result).doesNotContainKey(BlacklakeSourceAnswer.KEY);
        verify(batches, atLeastOnce()).findBatchesInDateRange(eq(F006), any(), any());
        verify(client, never()).answer(anyString(), anyString(), any(), any(), any());
    }
}
