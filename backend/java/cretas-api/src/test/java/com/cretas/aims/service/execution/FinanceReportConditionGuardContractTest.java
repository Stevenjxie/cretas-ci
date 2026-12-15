package com.cretas.aims.service.execution;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.report.SkuGrossMarginTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 2026-12-15 21:17 生产 (corr bfc8afa6): 「2026年11月1日至30日线上渠道毛利」选中 SKU 毛利工具, 工具没有渠道参数,
 * 「线上渠道」被悄悄丢掉, 回了「按全厂统计」的 34 个产品。「工具参数装不下的限定条件要明说不支持」这道闸当时只认 4 个工具名。
 *
 * <p>现在按工具自己的声明判 ({@link ToolDispatchService#guardsUnsupportedConditions}): 报表 / 财务域的只读工具,
 * 只要本来就走模型抽参就受管。本类钉三件事, 都走真实 HTTP 入口或真实工具类:
 * <ol>
 *   <li>「线上渠道毛利」两个入口都不执行, 回答点名「线上渠道」;</li>
 *   <li>「11月毛利」照常执行 (没有把正常查询也拦掉);</li>
 *   <li>报表 / 财务域每一个只读工具要么受管, 要么自己声明并拒绝, 要么登记在 {@link #NOT_ASKED} 里并写明原因 —— 新工具漏了就红。</li>
 * </ol>
 */
class FinanceReportConditionGuardContractTest {

    private static final String CHANNEL_SENTENCE = "2026年11月1日至30日线上渠道毛利";
    private static final String PLAIN_SENTENCE = "2026年11月毛利";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private final class Fixture {
        final StreamTurnCollectorEntryParityContractTest.Harness h = new IntentRetest1124EntryContractTest().harness();
        final SkuGrossMarginTool margin = spy(new SkuGrossMarginTool());
        final AuthenticatedActor actor = h.actor();
        final MockMvc mvc;
        final Logger logger = (Logger) LoggerFactory.getLogger(ToolDispatchService.class);
        final Level previous = logger.getLevel();
        final ListAppender<ILoggingEvent> logs = new ListAppender<>();

        Fixture() throws Exception {
            ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
            // 工具本体不在这里测 (见 SkuGrossMarginToolContractTest); 只看它有没有被调用
            doReturn("{\"success\":true,\"data\":{\"message\":\"MARGIN_RESULT\"}}").when(margin).execute(any(), any());
            var jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
            when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
            mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                    h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
            logger.setLevel(Level.INFO);
            logs.start();
            logger.addAppender(logs);
        }

        /** 决策模型选中只读的 SKU_GROSS_MARGIN; 抽参模型按 {@code extraction} 回。 */
        void modelAnswers(String input, Map<String, Object> extraction) throws Exception {
            modelAnswers(input, extraction, margin, "SKU_GROSS_MARGIN", "SKU 毛利率");
        }

        void modelAnswers(String input, Map<String, Object> extraction, ToolExecutor tool,
                          String code, String name) throws Exception {
            var intent = h.intent(code, name, tool.getToolName(), ToolExecutor.AccessMode.READ);
            // h.intent 会给同名工具登记一个替身, 真工具要在它之后登记
            when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                    .confidence(0.85).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
            var completion = mock(ChatCompletionResponse.class);
            when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
            when(h.llm.hasToolCalls(completion)).thenReturn(true);
            when(h.llm.getFirstToolCall(completion)).thenReturn(
                    ToolCall.of("1", "extract_parameters", mapper.writeValueAsString(extraction)));
            Object conditions = extraction.get("unsupportedConditions");
            @SuppressWarnings("unchecked")
            List<String> listed = conditions instanceof List<?> list ? (List<String>) list : List.of();
            var second = SubjectOverlapContradictionEntryContractTest.forcedModel(mapper.writeValueAsString(extraction),
                    SubjectOverlapContradictionEntryContractTest.Second.TOPIC_FOR_TOPIC_WORD, listed, "毛利");
            when(h.llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenAnswer(second);
            when(h.llm.chatWithTools(anyString(), anyString(), anyList(), any(), anyString())).thenAnswer(second);
            when(completion.getModel()).thenReturn("qwen3:8b");
            doReturn(completion).when(h.llm).chatWithTools(anyString(), anyString(), anyList(),
                    Mockito.eq("auto"), Mockito.eq(REPORT_CALLER));
            clearInvocations(tool, h.llm);
        }

        JsonNode execute(String input) throws Exception {
            var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                            .header("Authorization", "Bearer test-only")
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(status().isOk()).andReturn().getResponse();
            return mapper.readTree(response.getContentAsByteArray()).path("data");
        }

        JsonNode stream(String input) throws Exception {
            var async = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute/stream", actor.factoryId())
                            .header("Authorization", "Bearer test-only")
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(request().asyncStarted()).andReturn();
            async.getAsyncResult(5000);
            String wire = mvc.perform(asyncDispatch(async)).andExpect(status().isOk()).andReturn()
                    .getResponse().getContentAsString(StandardCharsets.UTF_8);
            for (String event : wire.split("\\r?\\n\\r?\\n")) {
                if (!event.contains("event:result")) continue;
                for (String line : event.split("\\r?\\n")) {
                    if (line.startsWith("data:")) return mapper.readTree(line.substring(5));
                }
            }
            throw new AssertionError("Missing SSE result event: " + wire);
        }

        void close() {
            logger.detachAppender(logs);
            logs.stop();
            logger.setLevel(previous);
            h.sse.destroy();
        }
    }

    private static final String REPORT_CALLER = "llm.parameter_extraction.statement";

    private static Map<String, Object> extraction(List<String> conditions) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("querySubject", "毛利");
        out.put("unsupportedConditions", conditions);
        out.put("startDate", "2026-11-01");
        out.put("endDate", "2026-11-30");
        return out;
    }

    /** 红→绿: 修复前两个入口都执行工具并回全厂数字; 修复后都不执行, 回答点名渠道。 */
    @Test
    void channelConditionOnSkuMarginIsRefusedAndNamedOnBothEntries() throws Exception {
        var f = new Fixture();
        try {
            assertThat(ToolDispatchService.guardsUnsupportedConditions(f.margin)).as("前提: 替身仍被认作报表域只读工具").isTrue();
            f.modelAnswers(CHANNEL_SENTENCE, extraction(List.of("线上渠道")));

            JsonNode executed = f.execute(CHANNEL_SENTENCE);
            assertThat(executed.path("status").asText()).as("/execute").isEqualTo("NEED_MORE_INFO");
            assertThat(executed.path("message").asText()).contains("暂不支持按「线上渠道」筛选");
            assertThat(executed.toString()).doesNotContain("MARGIN_RESULT");

            JsonNode streamed = f.stream(CHANNEL_SENTENCE);
            assertThat(streamed.path("status").asText()).as("/execute/stream").isEqualTo("NEED_MORE_INFO");
            assertThat(streamed.path("message").asText()).contains("暂不支持按「线上渠道」筛选");
            assertThat(streamed.toString()).doesNotContain("MARGIN_RESULT");

            // 必然产出: 两个入口各问了一次抽参模型; 工具一次都没跑
            verify(f.h.llm, times(2)).chatWithTools(anyString(), anyString(), anyList());
            verify(f.margin, never()).execute(any(), any());
        } finally {
            f.close();
        }
    }

    /** 阴性对照: 没有限定条件的同一个查询照常执行。 */
    @Test
    void plainMonthMarginStillRunsOnBothEntries() throws Exception {
        var f = new Fixture();
        try {
            f.modelAnswers(PLAIN_SENTENCE, extraction(List.of()));

            JsonNode executed = f.execute(PLAIN_SENTENCE);
            assertThat(executed.path("status").asText()).as("/execute").isEqualTo("SUCCESS");
            assertThat(executed.toString()).doesNotContain("暂不支持按");
            JsonNode streamed = f.stream(PLAIN_SENTENCE);
            assertThat(streamed.path("status").asText()).as("/execute/stream").isEqualTo("SUCCESS");
            assertThat(streamed.toString()).doesNotContain("暂不支持按");

            verify(f.margin, times(2)).execute(any(), any());
        } finally {
            f.close();
        }
    }

    /**
     * 报表 / 财务域里故意不问的只读工具: 它们现在不走模型抽参 (没有声明可选抽参、也没有必填参数),
     * 把它们纳入等于每次查询多一次模型调用, 等有带标注的回放和调用上限后再放开 (42, 12-15)。
     * 新加的报表 / 财务读工具不在这里、又不受管 ⇒ 红。
     */
    private static final String NO_EXTRACTION = "不走模型抽参 (无可选抽参声明、无必填参数); 纳入 = 每次查询多一次模型调用";
    static final Map<String, String> NOT_ASKED = new TreeMap<>(Map.ofEntries(
            Map.entry("EfficiencyComparisonTool", NO_EXTRACTION),
            Map.entry("ReportAiQualityTool", NO_EXTRACTION),
            Map.entry("ReportAnalyzeEquipmentTool", NO_EXTRACTION),
            Map.entry("ReportAnomalyTool", NO_EXTRACTION),
            Map.entry("ReportApprovalRecordTool", NO_EXTRACTION),
            Map.entry("ReportAttendanceStatsByDeptTool", NO_EXTRACTION),
            Map.entry("ReportBenefitOverviewTool", NO_EXTRACTION),
            Map.entry("ReportBomCostTool", NO_EXTRACTION),
            Map.entry("ReportCostTrendAnalysisTool", NO_EXTRACTION),
            Map.entry("ReportDashboardOverviewTool", NO_EXTRACTION),
            Map.entry("ReportEfficiencyTool", NO_EXTRACTION),
            Map.entry("ReportKpiTool", NO_EXTRACTION),
            Map.entry("ReportMrpCalculationTool", NO_EXTRACTION),
            Map.entry("ReportOeeTool", NO_EXTRACTION),
            Map.entry("ReportOnlineStaffCountTool", NO_EXTRACTION),
            Map.entry("ReportPaymentStatusTool", NO_EXTRACTION),
            Map.entry("ReportProductionWeeklyComparisonTool", NO_EXTRACTION),
            Map.entry("ReportQualityTool", NO_EXTRACTION),
            Map.entry("ReportSchedulingListTool", NO_EXTRACTION),
            Map.entry("ReportWorkshopDailyTool", NO_EXTRACTION),
            Map.entry("FinanceDupontTool", NO_EXTRACTION),
            Map.entry("FinanceLiquidityTool", NO_EXTRACTION),
            Map.entry("FinanceRoaTool", NO_EXTRACTION),
            Map.entry("FinanceRoeTool", NO_EXTRACTION),
            Map.entry("FinanceSolvencyTool", NO_EXTRACTION),
            Map.entry("FinanceStatsTool", NO_EXTRACTION),
            Map.entry("InvoiceStatusTool", NO_EXTRACTION),
            Map.entry("RBACAuditTool", NO_EXTRACTION)));

    @Test
    void everyReportAndFinanceReadToolIsGuardedOrRefusesItselfOrIsRegistered() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(ToolExecutor.class));
        Map<String, String> state = new TreeMap<>();
        List<String> unaccounted = new ArrayList<>();
        List<String> staleRegistrations = new ArrayList<>();
        for (String pkg : List.of(ToolDispatchService.REPORT_TOOL_PACKAGE, ToolDispatchService.FINANCE_TOOL_PACKAGE)) {
            for (var definition : scanner.findCandidateComponents(pkg)) {
                Class<?> type = Class.forName(definition.getBeanClassName());
                if (Modifier.isAbstract(type.getModifiers()) || !type.getPackageName().equals(pkg)) continue;
                var constructor = type.getDeclaredConstructor();
                constructor.setAccessible(true);
                ToolExecutor tool = (ToolExecutor) constructor.newInstance();
                if (tool.getAccessMode() != ToolExecutor.AccessMode.READ) continue;
                String name = type.getSimpleName();
                boolean guarded = ToolDispatchService.guardsUnsupportedConditions(tool);
                boolean own = tool.getParametersSchema() != null
                        && tool.getParametersSchema().get("properties") instanceof Map<?, ?> properties
                        && properties.containsKey(ToolDispatchService.OWN_REFUSAL_PARAMETER);
                state.put(name, guarded ? "GUARDED" : own ? "OWN_REFUSAL" : NOT_ASKED.containsKey(name) ? "REGISTERED" : "?");
                if (!guarded && !own && !NOT_ASKED.containsKey(name)) unaccounted.add(name);
                if (guarded && NOT_ASKED.containsKey(name)) staleRegistrations.add(name);
            }
        }
        System.out.println("[finance-report-guard] " + state);
        assertThat(state.size()).as("阳性对照: 真的扫到了报表 / 财务域的只读工具").isGreaterThanOrEqualTo(40);
        assertThat(state).containsEntry("SkuGrossMarginTool", "GUARDED").containsEntry("ReportCostQueryTool", "GUARDED").containsEntry("ReportFinanceRatioTool", "GUARDED")
                .containsEntry("ReportSalesMarginSummaryTool", "OWN_REFUSAL");
        assertThat(state.values().stream().filter("GUARDED"::equals).count()).isGreaterThanOrEqualTo(10);
        // 登记表不许留着已经受管的工具 (否则它会一直「看起来被豁免」)
        assertThat(staleRegistrations).as("已受管, 从 NOT_ASKED 里删掉").isEmpty();
        assertThat(unaccounted).as("报表 / 财务域只读工具既不受管、也没自己拒绝、也没登记原因").isEmpty();
        assertThat(NOT_ASKED).hasSize(28);
        assertThat(NOT_ASKED.keySet()).allSatisfy(name -> assertThat(state).containsEntry(name, "REGISTERED"));
        assertThat(NOT_ASKED.values()).allMatch(reason -> !reason.isBlank());
    }

    private record Statement(ToolExecutor tool, String name, String subject, String input) {
        String code() {
            return tool.getToolName().toUpperCase(java.util.Locale.ROOT);
        }
    }

    static List<Statement> statements() {
        return List.of(
                new Statement(new com.cretas.aims.ai.tool.impl.workdesk.IncomeStatementQueryTool(),
                        "利润表", "毛利", "2026年11月1日至30日线上渠道某客户毛利"),
                new Statement(new com.cretas.aims.ai.tool.impl.workdesk.BalanceSheetQueryTool(),
                        "资产负债表", "资产负债表", "2026年11月线上渠道某客户资产负债表"),
                new Statement(new com.cretas.aims.ai.tool.impl.workdesk.CashflowStatementQueryTool(),
                        "现金流量表", "现金流量表", "2026年11月线上渠道某客户现金流量表"));
    }

    static List<Statement> reports() {
        return List.of(
                new Statement(new com.cretas.aims.ai.tool.impl.report.ReportSalesTool(),
                        "销售报表", "销售额", "线上渠道某客户11月销售额"),
                new Statement(new com.cretas.aims.ai.tool.impl.report.ReportFinanceTool(),
                        "财务报表", "财务报表", "线上渠道某客户11月财务报表"),
                new Statement(new com.cretas.aims.ai.tool.impl.report.ReportInventoryTool(),
                        "库存报表", "库存报表", "线上渠道某客户今日库存报表"));
    }

    @ParameterizedTest
    @MethodSource({"statements", "reports"})
    void statementFiltersAreNamedAndRefused(Statement statement) throws Exception {
        var f = new Fixture();
        try {
            var tool = spy(statement.tool());
            doReturn("{\"success\":true}").when(tool).execute(any(), any());
            f.modelAnswers(statement.input(), Map.of("querySubject", statement.subject(),
                            "unsupportedConditions", List.of("渠道", "客户")),
                    tool, statement.code(), statement.name());
            for (var result : List.of(f.execute(statement.input()), f.stream(statement.input()))) {
                assertThat(result.path("status").asText()).as(statement.code()).isEqualTo("NEED_MORE_INFO");
                assertThat(result.path("message").asText()).contains("暂不支持按「渠道、客户」筛选");
            }
            verify(tool, never()).execute(any(), any());
            assertThat(f.logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(line -> line.startsWith("statement_extraction ")).toList())
                    .hasSize(2).allSatisfy(line -> assertThat(line)
                            .contains("tool=" + tool.getToolName(), "caller=" + REPORT_CALLER, "model=qwen3:8b")
                            .matches(".* duration_ms=[0-9]+ answered=true"));
            verify(f.h.llm, times(2)).chatWithTools(anyString(), anyString(),
                    Mockito.argThat((List<Tool> tools) -> tools.size() == 1
                            && tools.get(0).getFunction().getParameters().get("properties") instanceof Map<?, ?> props
                            && props.containsKey("querySubject")
                            && props.get("unsupportedConditions") instanceof Map<?, ?> conditions
                            && conditions.get("description") instanceof String description
                            && description.contains("限定范围的条件即使也出现在 querySubject 中，仍要列在这里")),
                    Mockito.eq("auto"), Mockito.eq(REPORT_CALLER));
        } finally {
            f.close();
        }
    }

    @ParameterizedTest
    @MethodSource("reports")
    void plainReportPeriodsReachBothEntries(Statement report) throws Exception {
        var f = new Fixture();
        try {
            var tool = spy(report.tool());
            doReturn("{\"success\":true}").when(tool).execute(any(), any());
            var period = switch (report.code()) {
                case "REPORT_SALES" -> Map.entry("本周销售报表", "weekly");
                case "REPORT_FINANCE" -> Map.entry("2026年11月财务报表", "month");
                case "REPORT_INVENTORY" -> Map.entry("今日库存报表", "today");
                default -> throw new AssertionError(report.code());
            };
            String input = period.getKey();
            f.modelAnswers(input, Map.of("querySubject", report.subject(), "unsupportedConditions", List.of(),
                    "period", period.getValue()), tool, report.code(), report.name());
            for (var result : List.of(f.execute(input), f.stream(input))) {
                assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("SUCCESS");
            }
            var calls = ArgumentCaptor.forClass(ToolCall.class);
            verify(tool, times(2)).execute(calls.capture(), any());
            for (var call : calls.getAllValues()) {
                var args = mapper.readTree(call.getFunction().getArguments());
                assertThat(args.path("period").asText()).as(args.toString()).isEqualTo(period.getValue());
                if ("REPORT_FINANCE".equals(report.code())) {
                    assertThat(args.path("startDate").asText()).as(args.toString()).isEqualTo("2026-11-01");
                    assertThat(args.path("endDate").asText()).isEqualTo("2026-11-30");
                }
            }
            verify(f.h.llm, times(2)).chatWithTools(anyString(), anyString(), anyList(),
                    Mockito.eq("auto"), Mockito.eq(REPORT_CALLER));
        } finally {
            f.close();
        }
    }

    @Test
    void modelFilledStatementKeepsForcedChoiceAndCaller() throws Exception {
        var f = new Fixture();
        try {
            var tool = spy(new com.cretas.aims.ai.tool.impl.workdesk.IncomeStatementQueryTool());
            f.modelAnswers(CHANNEL_SENTENCE, Map.of("unsupportedConditions", List.of("线上渠道")),
                    tool, "INCOME_STATEMENT_QUERY", "利润表");
            assertThat(f.h.toolDispatch.unsupportedConditionsForModelFilledRead(
                    f.actor.factoryId(), CHANNEL_SENTENCE, tool, Map.of())).containsExactly("线上渠道");
            verify(f.h.llm).chatWithTools(anyString(), anyString(), anyList(),
                    Mockito.eq(Map.of("type", "function", "function", Map.of("name", "extract_parameters"))),
                    Mockito.eq(REPORT_CALLER));
        } finally {
            f.close();
        }
    }

    @Test
    void plainIncomePeriodSurvivesExtractionWithoutRoleCheck() throws Exception {
        var f = new Fixture();
        try {
            var tool = spy(new com.cretas.aims.ai.tool.impl.workdesk.IncomeStatementQueryTool());
            doReturn("{\"success\":true,\"data\":{\"message\":\"INCOME_RESULT\"}}").when(tool).execute(any(), any());
            String input = "2026年11月利润表";
            f.modelAnswers(input, Map.of("querySubject", "利润表", "unsupportedConditions", List.of()),
                    tool, "INCOME_STATEMENT_QUERY", "利润表");
            for (var result : List.of(f.execute(input), f.stream(input))) {
                assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("SUCCESS");
                assertThat(result.toString()).doesNotContain("暂不支持按");
            }
            var calls = ArgumentCaptor.forClass(ToolCall.class);
            verify(tool, times(2)).execute(calls.capture(), any());
            for (var call : calls.getAllValues()) {
                var args = mapper.readTree(call.getFunction().getArguments());
                assertThat(args.path("startYear").asInt()).as(args.toString()).isEqualTo(2026);
                assertThat(args.path("startMonth").asInt()).isEqualTo(11);
                assertThat(args.path("endYear").asInt()).isEqualTo(2026);
                assertThat(args.path("endMonth").asInt()).isEqualTo(11);
            }
            verify(f.h.llm, times(2)).chatWithTools(anyString(), anyString(), anyList(),
                    Mockito.eq("auto"), Mockito.eq(REPORT_CALLER));
            verify(f.h.llm, never()).chatWithTools(anyString(), anyString(), anyList(), any());
            verify(f.h.llm, never()).chatWithTools(anyString(), anyString(), anyList(), any(), Mockito.eq("llm.parameter_extraction.role_check"));
        } finally {
            f.close();
        }
    }

    @Test
    void financialStatementToolsExtractAndAreGuardedAndOtherDomainsAreUntouched() {
        for (var statement : statements()) {
            var tool = statement.tool();
            assertThat(tool.getParametersSchema().get(ToolDispatchService.EXTRACT_OPTIONAL_FLAG))
                    .as(tool.getToolName()).isEqualTo(true);
            assertThat(ToolDispatchService.guardsUnsupportedConditions(tool)).as(tool.getToolName()).isTrue();
        }
        // 阴性对照: 域外的只读工具、域内的写工具都不受这条规则管
        var outside = Mockito.mock(ToolExecutor.class);
        when(outside.getToolName()).thenReturn("attendance_today");
        when(outside.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        assertThat(ToolDispatchService.guardsUnsupportedConditions(outside)).isFalse();
        assertThat(ToolDispatchService.guardsUnsupportedConditions(
                new com.cretas.aims.ai.tool.impl.finance.PaymentRecordTool())).isFalse();
    }
}
