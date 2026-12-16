package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.processing.ProcessTaskAnalysisTool;
import com.cretas.aims.service.workprocess.WorkProcessTaskService;
import com.cretas.aims.ai.tool.impl.production.ProductionPlanOpenListTool;
import com.cretas.aims.ai.tool.impl.report.ReportKpiTool;
import com.cretas.aims.ai.tool.impl.report.ReportProductionTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class WeekFilterEntryContractTest {
    private RuntimeException extractionFailure;

    @Test void timeoutKeepsOriginalRead() throws Exception {
        extractionFailure = new IllegalStateException(new java.net.SocketTimeoutException());
        assertProbe("timeout", Map.of());
    }

    @Test void errorKeepsOriginalRead() throws Exception {
        extractionFailure = new IllegalStateException("gateway unavailable");
        assertProbe("error", Map.of());
    }

    @Test void countsEmptyAndFilledOnceEach() throws Exception {
        assertProbe("empty", Map.of());
        assertProbe("filled", Map.of("week", "W50"));
    }

    private void assertProbe(String outcome, Map<String, String> args) throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(ToolDispatchService.class);
        var sink = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        sink.start();
        logger.addAppender(sink);
        try {
            var data = execute(analysis, "W50 计划达成率多少", args, true);
            if (args.isEmpty()) {
                assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("SUCCESS");
                assertThat(data.toString()).contains("总体完成率 0%").doesNotContain("unsupportedReadFilter", "NEED_MORE_INFO");
                verify(tasks).list(anyString(), any(), any(), any(), any());
            }
            assertThat(sink.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(line -> line.startsWith("weekExtraction.triggered ")))
                    .containsExactly("weekExtraction.triggered tool=process_task_analysis outcome=" + outcome);
        } finally {
            logger.detachAppender(sink);
            sink.stop();
        }
    }
    private final WorkProcessTaskService tasks = mock(WorkProcessTaskService.class);
    private final ProcessTaskAnalysisTool analysis = new ProcessTaskAnalysisTool(tasks);

    @Test void numberedWeekCannotFallThroughToAllActiveTasks() throws Exception {
        refuse(analysis, "W50 计划达成率多少", "week", "W50");
        refuse(analysis, "9月20号和第十周的工序任务完成率", "week", "第十周");
        refuse(analysis, "task progress in week 41", "week", "week 41");
        verifyNoInteractions(tasks);
    }

    @org.junit.jupiter.api.BeforeEach void emptyActiveTasks() {
        var page = new com.cretas.aims.dto.common.PageResponse<com.cretas.aims.dto.WorkProcessTaskDTO>();
        page.setContent(List.of());
        when(tasks.list(anyString(), any(), any(), any(), any())).thenReturn(page);
    }

    @Test void ordinaryAndRelativeTaskQuestionsKeepZeroExtractions() throws Exception {
        var inputs = List.of("本周工序任务完成率", "上周工序任务完成率", "this week task progress",
                "工序任务完成率", "批次123的工序任务完成率", "9月20号的工序任务完成率");
        for (String input : inputs) {
            var data = execute(analysis, input, Map.of());
            assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("SUCCESS");
            assertThat(data.toString()).doesNotContain("unsupportedReadFilter");
        }
        verify(tasks, times(inputs.size())).list(anyString(), any(), any(), any(), any());
    }

    @Test void overlappingBatchNumberIsNotAWeek() throws Exception {
        // A week-only probe must never smuggle a business argument into the query.
        var data = execute(analysis, "有42个工序任务吗", Map.of("productionRunId", "42"));
        assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("SUCCESS");
        assertThat(data.toString()).doesNotContain("unsupportedReadFilter");
        verify(tasks).list(anyString(), any(), any(), any(), any());
    }

    @Test void relativeWeekKeepsDashboardSingleDayExplanation() throws Exception {
        var dashboard = new com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool();
        var data = execute(dashboard, "本周生产进度", Map.of());
        assertThat(data.toString()).contains("单日").doesNotContain("unsupportedReadFilter");
    }

    private final ReportService reports = mock(ReportService.class);
    private final ProductionPlanService plans = mock(ProductionPlanService.class);
    private final ProductionPlanOpenListTool open = new ProductionPlanOpenListTool(plans, mock(FactoryModuleAccess.class));
    private final ReportKpiTool kpi = new ReportKpiTool();
    private final ReportProductionTool production = new ReportProductionTool();

    @Test void openPlansCannotApplyWeek() throws Exception {
        refuse(open, "W41 计划完成了多少品项", "week", "W41");
    }

    @Test void kpiCannotApplyWeek() throws Exception {
        refuse(kpi, "W50 计划达成率多少", "week", "W50");
    }

    @Test void enumDoesNotAcceptNumberedPeriod() throws Exception {
        refuse(kpi, "W50 计划达成率多少", "period", "W50");
    }

    @Test void optionalReadOutsideConditionListAlsoChecksSchema() throws Exception {
        refuse(new com.cretas.aims.ai.tool.impl.report.ReportTrendsTool(), "W41 趋势", "period", "W41");
    }

    private void refuse(ToolExecutor tool, String input, String key, String value) throws Exception {
        var data = execute(tool, input, Map.of(key, value));
        assertThat(data.path("resultData").path("unsupportedReadFilter").asBoolean()).as(data.toString()).isTrue();
        assertThat(data.path("status").asText()).isEqualTo("NEED_MORE_INFO");
        assertThat(data.path("aiMode").asText()).isEqualTo("READ");
        verifyNoInteractions(plans, reports);
    }

    @Test void noPeriodPreservesBothReads() throws Exception {
        assertThat(execute(open, "未完成生产计划", Map.of()).path("status").asText()).isEqualTo("SUCCESS");
        assertThat(execute(kpi, "KPI报表", Map.of()).path("status").asText()).isEqualTo("SUCCESS");
        verify(plans).getProductionPlansByStatusForExecution(anyString(), any(), any(), any());
        verify(reports).getKPIMetrics(anyString(), any());
    }

    @Test void relativeDayWithoutWeekReachesSingleDayDashboard() throws Exception {
        var service = mock(com.cretas.aims.service.production.ProductionProgressDashboardService.class);
        var dashboard = new com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool();
        ReflectionTestUtils.setField(dashboard, "dashboardService", service);
        when(service.getDashboard(anyString(), any())).thenAnswer(inv ->
                Map.of("date", inv.getArgument(1).toString(), "summary", Map.of()));

        var data = execute(dashboard, "昨天的生产进度", Map.of());
        assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("SUCCESS");
        verify(service).getDashboard(anyString(), eq(LocalDate.of(2026, 12, 15)));
    }

    @Test void declaredPeriodReachesBusinessQuery() throws Exception {
        var data = execute(production, "查看生产报表", Map.of("period", "year"));
        assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("SUCCESS");
        verify(reports).getProductionReport(anyString(), eq(LocalDate.of(2025, 12, 16)), eq(LocalDate.of(2026, 12, 16)));
    }

    @Test void declaredRangeReachesBusinessQuery() throws Exception {
        var data = execute(production, "2026-10-05 到 2026-10-11 生产报表",
                Map.of("startDate", "2026-10-05", "endDate", "2026-10-11"));
        assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("SUCCESS");
        verify(reports).getProductionReport(anyString(), eq(LocalDate.of(2026, 10, 5)), eq(LocalDate.of(2026, 10, 11)));
    }

    private com.fasterxml.jackson.databind.JsonNode execute(ToolExecutor tool, String input, Map<String, String> args)
            throws Exception {
        return execute(tool, input, args, false);
    }

    private com.fasterxml.jackson.databind.JsonNode execute(ToolExecutor tool, String input, Map<String, String> args,
                                                            boolean expectProbe) throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        try {
            var mapper = new ObjectMapper().findAndRegisterModules();
            ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
            ReflectionTestUtils.setField(tool, "objectMapper", mapper);
            ReflectionTestUtils.setField(kpi, "reportService", reports);
            ReflectionTestUtils.setField(production, "reportService", reports);
            var clock = java.time.Clock.fixed(java.time.Instant.parse("2026-12-16T04:00:00Z"), java.time.ZoneOffset.UTC);
            ReflectionTestUtils.setField(production, "clock", clock);
            ReflectionTestUtils.setField(h.toolDispatch, "factoryDateClock", clock);
            String code = tool.getToolName().toUpperCase(java.util.Locale.ROOT);
            var intent = h.intent(code, code, tool.getToolName(), ToolExecutor.AccessMode.READ);
            when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                    .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
            var completion = mock(ChatCompletionResponse.class);
            when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenAnswer(call -> {
                if (extractionFailure != null) throw extractionFailure;
                return completion;
            });
            when(h.llm.hasToolCalls(completion)).thenReturn(true);
            when(h.llm.getFirstToolCall(completion)).thenReturn(ToolCall.of("1", "extract_parameters",
                    mapper.writeValueAsString(args)));
            var actor = h.actor();
            var jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
            when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
            var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                    h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
            var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                            .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(status().isOk()).andReturn().getResponse();
            if (tool == analysis && args.containsKey("productionRunId")) {
                verify(h.llm, times(1)).chatWithTools(anyString(), anyString(), anyList());
            }
            if (expectProbe) {
                verify(h.llm).chatWithTools(anyString(), anyString(), anyList());
            } else if (tool == analysis && args.isEmpty()) {
                verify(h.llm, never()).chatWithTools(anyString(), anyString(), anyList());
                verify(h.llm, never()).chatWithTools(anyString(), anyString(), anyList(), any());
            }
            if (args.containsKey("week")) {
                var data = mapper.readTree(response.getContentAsByteArray()).path("data");
                assertThat(data.path("resultData").path("unsupportedReadFilter").asBoolean()).as(data.toString()).isTrue();
                var calls = org.mockito.ArgumentCaptor.forClass(List.class);
                verify(h.llm).chatWithTools(anyString(), anyString(), calls.capture());
                Tool extraction = (Tool) calls.getValue().get(0);
                assertThat(((Map<?, ?>) extraction.getFunction().getParameters().get("properties"))
                        .containsKey("week")).isTrue();
                assertThat(((Map<?, ?>) tool.getParametersSchema().get("properties")).containsKey("week")).isFalse();
            }
            return mapper.readTree(response.getContentAsByteArray()).path("data");
        } finally {
            h.sse.destroy();
        }
    }
}
