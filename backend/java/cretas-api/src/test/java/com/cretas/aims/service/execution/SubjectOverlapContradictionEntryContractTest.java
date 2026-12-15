package com.cretas.aims.service.execution;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.material.MaterialLowStockAlertTool;
import com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool;
import com.cretas.aims.ai.tool.impl.quality.QualityStatsQueryTool;
import com.cretas.aims.ai.tool.impl.report.ReportProductionTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.stubbing.Answer;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * RW-STATS-EXTRACT-1211 r3 (独立审查 F1–F5): 抽参模型把同一个词既写进 querySubject 又报成不支持的条件, 是自相矛盾的
 * 输出 —— 可能是主题 (「报工产量统计」里的「报工」), 也可能是把真条件连同主题一起抄进了 querySubject
 * (「A线的报工产量统计」里的「A线」)。只在出现这种重叠时再问同一个模型一次, 逐条要 filter / topic;
 * 只有对恰好这条条件明确回 topic 才不拦, 其余 (回 filter、失败、乱回) 一律照旧拒绝。
 *
 * <p>四个受保护的读工具 (GUARDED_OPTIONAL_TOOLS) 逐个走两个真实 HTTP 入口; 读工具新路径和预览路径走同一个比对。
 * 句子都是合成的, 模型回复由替身给出。
 */
class SubjectOverlapContradictionEntryContractTest {

    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();

    /** 一个受保护读工具的一组合成句子。 */
    record Case(String toolName, Map<String, Object> schema,
                String topicInput, String topicWord,
                String filterInput, String filterWord, String topicPart,
                String substringInput, String substringSubject) {
        @Override
        public String toString() {
            return toolName;
        }
    }

    static Stream<Case> guardedTools() {
        return Stream.of(
                new Case("report_production", new ReportProductionTool().getParametersSchema(),
                        "报工产量统计", "报工",
                        "A线的报工产量统计", "A线", "报工",
                        "A线报工产量统计", "A线报工产量"),
                new Case("quality_stats_query", new QualityStatsQueryTool().getParametersSchema(),
                        "抽检合格率统计", "抽检",
                        "东区车间的抽检合格率统计", "东区车间", "抽检",
                        "东区车间抽检合格率统计", "东区车间抽检合格率"),
                new Case("material_low_stock_alert", new MaterialLowStockAlertTool().getParametersSchema(),
                        "原料低库存预警", "原料",
                        "冷库的原料低库存预警", "冷库", "原料",
                        "冷库原料低库存预警", "冷库原料低库存"),
                new Case("production_progress_dashboard", new ProductionProgressDashboardTool().getParametersSchema(),
                        "工序进度看板", "工序",
                        "B线的工序进度看板", "B线", "工序",
                        "B线工序进度看板", "B线工序进度"));
    }

    /** 第二次调用 (矛盾核对) 的各种回法。 */
    enum Second { TOPIC_FOR_TOPIC_WORD, FILTER, THROWS, NULL_RESPONSE, NOT_JSON, BAD_ENUM, ALTERED_CONDITION,
        WRONG_FUNCTION, CONFLICTING, NO_DECISIONS, ERROR_RESPONSE, ALL_TOPIC }

    static Stream<Arguments> refusedSecondAnswers() {
        List<Arguments> out = new ArrayList<>();
        for (Case c : guardedTools().toList()) {
            for (Second s : Second.values()) {
                if (s != Second.TOPIC_FOR_TOPIC_WORD && s != Second.ALL_TOPIC) out.add(Arguments.of(c, s));
            }
        }
        return out.stream();
    }

    // ------------------------------------------------------------------ fixture

    private final class Fixture {
        final StreamTurnCollectorEntryParityContractTest.Harness h = new IntentRetest1124EntryContractTest().harness();
        final AuthenticatedActor actor = h.actor();
        final ToolExecutor tool = mock(ToolExecutor.class);
        final AIIntentConfig intent;
        final MockMvc mvc;
        final Logger logger = (Logger) LoggerFactory.getLogger(ToolDispatchService.class);
        final Level previousLevel = logger.getLevel();
        final ListAppender<ILoggingEvent> logs = new ListAppender<>();

        Fixture(Case c) throws Exception {
            ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
            when(tool.getToolName()).thenReturn(c.toolName());
            when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
            when(tool.getParametersSchema()).thenReturn(c.schema());
            when(tool.execute(any(), anyMap())).thenReturn("{\"success\":true,\"data\":{\"marker\":\"ok\"}}");
            when(tool.preview(any(), anyMap())).thenReturn("{\"success\":true,\"data\":{\"marker\":\"ok\"}}");
            intent = h.intent("TEST_" + c.toolName().toUpperCase(), c.toolName(), c.toolName(),
                    ToolExecutor.AccessMode.READ);
            // h.intent 会给同名工具登记一个替身, 这里的工具要在它之后登记
            when(h.toolRegistry.getExecutor(c.toolName())).thenReturn(Optional.of(tool));
            var jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
            when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
            mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                    h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
            logger.setLevel(Level.INFO);
            logs.start();
            logger.addAppender(logs);
        }

        /** 决策模型选中本工具; 抽参模型回 {@code extraction}; 矛盾核对按 {@code second} 回。 */
        void modelAnswers(String input, Map<String, Object> extraction, Second second, String topicWord)
                throws Exception {
            h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                    .confidence(0.85).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
            var completion = mock(ChatCompletionResponse.class);
            when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
            when(h.llm.hasToolCalls(completion)).thenReturn(true);
            when(h.llm.getFirstToolCall(completion)).thenReturn(
                    ToolCall.of("1", "extract_parameters", MAPPER.writeValueAsString(extraction)));
            @SuppressWarnings("unchecked")
            List<String> conditions = (List<String>) extraction.get("unsupportedConditions");
            var answer = forcedModel(MAPPER.writeValueAsString(extraction), second, conditions, topicWord);
            when(h.llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenAnswer(answer);
            // 矛盾核对带自己的 caller 标记, 走五参重载
            when(h.llm.chatWithTools(anyString(), anyString(), anyList(), any(), anyString())).thenAnswer(answer);
            clearInvocations(tool, h.llm);
            logs.list.clear();
        }

        JsonNode execute(String input) throws Exception {
            var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                            .header("Authorization", "Bearer test-only")
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(status().isOk()).andReturn().getResponse();
            return MAPPER.readTree(response.getContentAsByteArray()).path("data");
        }

        JsonNode stream(String input) throws Exception {
            var async = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute/stream", actor.factoryId())
                            .header("Authorization", "Bearer test-only")
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(MAPPER.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(request().asyncStarted()).andReturn();
            async.getAsyncResult(5000);
            String wire = mvc.perform(asyncDispatch(async)).andExpect(status().isOk()).andReturn()
                    .getResponse().getContentAsString(StandardCharsets.UTF_8);
            for (String event : wire.split("\\r?\\n\\r?\\n")) {
                if (!event.contains("event:result")) continue;
                for (String line : event.split("\\r?\\n")) {
                    if (line.startsWith("data:")) return MAPPER.readTree(line.substring(5));
                }
            }
            throw new AssertionError("Missing SSE result event: " + wire);
        }

        IntentExecuteResponse preview(String input) {
            return h.toolDispatch.executeToolPreview(tool, actor.factoryId(),
                    IntentExecuteRequest.builder().userInput(input).build(), intent, actor.id(), actor.role());
        }

        List<String> logLines(String prefix) {
            return logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                    .filter(line -> line.startsWith(prefix + " ")).toList();
        }

        void roleCalls(int expected) {
            verify(h.llm, times(expected)).chatWithTools(anyString(), anyString(),
                    argThat((List<Tool> tools) -> isRoleCall(tools)), any(),
                    eq(ToolDispatchService.CONDITION_ROLE_CALLER));
            // 核对不许再走不带 caller 的四参重载 (否则用量里和第一次抽参分不开)
            verify(h.llm, never()).chatWithTools(anyString(), anyString(),
                    argThat((List<Tool> tools) -> isRoleCall(tools)), any());
        }

        void close() {
            logger.detachAppender(logs);
            logs.stop();
            logger.setLevel(previousLevel);
            h.sse.destroy();
        }
    }

    /** 矛盾核对和抽参同名 (extract_parameters, Python 只放行这一种强制调用), 按回答字段 decisions 区分。 */
    static boolean isRoleCall(List<Tool> tools) {
        return tools != null && !tools.isEmpty() && tools.get(0) != null && tools.get(0).getFunction() != null
                && tools.get(0).getFunction().getParameters() != null
                && tools.get(0).getFunction().getParameters().get("properties") instanceof Map<?, ?> properties
                && properties.containsKey(ToolDispatchService.CONDITION_ROLE_FIELD);
    }

    /**
     * 带 tool_choice 的那个调用的替身: 矛盾核对 (schema 带 decisions) 按 {@code second} 回, 读工具新路径的抽参
     * 回 {@code extractionJson}。
     */
    static Answer<ChatCompletionResponse> forcedModel(String extractionJson, Second second,
                                                       List<String> conditions, String topicWord) {
        return invocation -> {
            List<Tool> tools = invocation.getArgument(2);
            if (!isRoleCall(tools)) return forced("extract_parameters", extractionJson);
            return switch (second) {
                case TOPIC_FOR_TOPIC_WORD -> forced(ToolDispatchService.CONDITION_ROLE_TOOL,
                        decisions(conditions, c -> c.equals(topicWord) ? "topic" : "filter"));
                case FILTER -> forced(ToolDispatchService.CONDITION_ROLE_TOOL, decisions(conditions, c -> "filter"));
                case THROWS -> throw new IllegalStateException("timeout");
                case NULL_RESPONSE -> null;
                case NOT_JSON -> forced(ToolDispatchService.CONDITION_ROLE_TOOL, "{not json");
                case BAD_ENUM -> forced(ToolDispatchService.CONDITION_ROLE_TOOL, decisions(conditions, c -> "maybe"));
                case ALTERED_CONDITION -> {
                    List<Map<String, Object>> rows = new ArrayList<>();
                    for (String c : conditions) rows.add(Map.of("condition", c + " ", "role", "topic"));
                    yield forced(ToolDispatchService.CONDITION_ROLE_TOOL, MAPPER.writeValueAsString(Map.of("decisions", rows)));
                }
                case WRONG_FUNCTION -> forced("some_other_function", decisions(conditions, c -> "topic"));
                case CONFLICTING -> {
                    List<Map<String, Object>> rows = new ArrayList<>();
                    for (String c : conditions) {
                        rows.add(Map.of("condition", c, "role", "topic"));
                        rows.add(Map.of("condition", c, "role", "filter"));
                    }
                    yield forced(ToolDispatchService.CONDITION_ROLE_TOOL, MAPPER.writeValueAsString(Map.of("decisions", rows)));
                }
                case NO_DECISIONS -> forced(ToolDispatchService.CONDITION_ROLE_TOOL, "{}");
                // 超时 / 链路耗尽: PythonLLMClient 落成带 error 的响应; 这里连 body 都带着「全是 topic」, 也不能放过
                case ERROR_RESPONSE -> {
                    ChatCompletionResponse response = forced(ToolDispatchService.CONDITION_ROLE_TOOL,
                            decisions(conditions, c -> "topic"));
                    ChatCompletionResponse.Error error = new ChatCompletionResponse.Error();
                    error.setMessage("Python LLM tool-call 失败: timeout");
                    error.setType("client_error");
                    response.setError(error);
                    yield response;
                }
                case ALL_TOPIC -> forced(ToolDispatchService.CONDITION_ROLE_TOOL, decisions(conditions, c -> "topic"));
            };
        };
    }

    static String decisions(List<String> conditions, java.util.function.Function<String, String> role) throws Exception {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (String c : conditions) rows.add(Map.of("condition", c, "role", role.apply(c)));
        return MAPPER.writeValueAsString(Map.of("decisions", rows));
    }

    static ChatCompletionResponse forced(String function, String argumentsJson) {
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setToolCalls(List.of(ToolCall.of("call-1", function, argumentsJson)));
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        choice.setFinishReason("tool_calls");
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setModel("qwen3:8b");
        response.setChoices(List.of(choice));
        return response;
    }

    static Map<String, Object> extraction(String subject, List<String> conditions) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (subject != null) out.put("querySubject", subject);
        out.put("unsupportedConditions", conditions);
        return out;
    }

    // ------------------------------------------------------------------ tests

    /** 只说了查什么: 模型把主题词报成条件, 核对明确回 topic → 两个入口都执行; 每个入口核对一次、放过记一行日志。 */
    @ParameterizedTest(name = "{0}")
    @MethodSource("guardedTools")
    void topicOnlyQuestionRunsOnBothEntriesAfterAnExplicitTopicAnswer(Case c) throws Exception {
        var f = new Fixture(c);
        try {
            f.modelAnswers(c.topicInput(), extraction(c.topicInput(), List.of(c.topicWord())),
                    Second.TOPIC_FOR_TOPIC_WORD, c.topicWord());

            JsonNode executed = f.execute(c.topicInput());
            assertThat(executed.path("status").asText()).as("/execute").isEqualTo("SUCCESS");
            assertThat(executed.toString()).doesNotContain("暂不支持按");
            assertThat(f.logLines(ToolDispatchService.SUBJECT_DROP_LOG)).as("/execute 放过一条, 记一行").hasSize(1);
            f.logs.list.clear();

            JsonNode streamed = f.stream(c.topicInput());
            assertThat(streamed.path("status").asText()).as("/execute/stream").isEqualTo("SUCCESS");
            assertThat(streamed.toString()).doesNotContain("暂不支持按");
            List<String> drops = f.logLines(ToolDispatchService.SUBJECT_DROP_LOG);
            assertThat(drops).as("/execute/stream 放过一条, 记一行").hasSize(1);
            assertThat(drops.get(0)).contains("tool=" + c.toolName(), "factoryId=" + f.actor.factoryId(),
                            "conditionLength=" + c.topicWord().length(), "subjectIsWholeInput=true",
                            "source=contradiction_check")
                    .doesNotContain(c.topicWord(), c.topicInput());
            List<String> checks = f.logLines(ToolDispatchService.SUBJECT_OVERLAP_LOG);
            assertThat(checks).hasSize(1);
            assertThat(checks.get(0)).contains("overlaps=1", "topic=1", "filter=0", "unanswered=0", "outcome=answered",
                            "model=qwen3:8b", "duration_ms=")
                    .doesNotContain(c.topicWord());

            f.roleCalls(2); // 每个入口各一次
            verify(f.h.llm, times(2)).chatWithTools(anyString(), anyString(), anyList());
            verify(f.tool, times(2)).execute(any(), anyMap());
        } finally {
            f.close();
        }
    }

    /**
     * F1 (L1): 模型把真条件连同主题整句抄进 querySubject。核对回 filter、失败或乱回 → 两个入口都在查数前拒绝,
     * 一条都不放过、不记放过日志。
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("refusedSecondAnswers")
    void filterCopiedIntoWholeSentenceSubjectIsRefusedUnlessExplicitlyTopic(Case c, Second second) throws Exception {
        var f = new Fixture(c);
        try {
            f.modelAnswers(c.filterInput(), extraction(c.filterInput(), List.of(c.filterWord())), second, c.topicPart());

            for (JsonNode result : List.of(f.execute(c.filterInput()), f.stream(c.filterInput()))) {
                assertThat(result.path("status").asText()).as(second.name()).isEqualTo("NEED_MORE_INFO");
                assertThat(result.path("message").asText()).as(second.name())
                        .contains("暂不支持按「" + c.filterWord() + "」筛选");
            }
            f.roleCalls(2); // 重叠 → 每个入口都核对了一次
            verify(f.tool, never()).execute(any(), anyMap());
            assertThat(f.logLines(ToolDispatchService.SUBJECT_DROP_LOG)).isEmpty();
            List<String> checks = f.logLines(ToolDispatchService.SUBJECT_OVERLAP_LOG);
            assertThat(checks).hasSize(2).allSatisfy(line -> assertThat(line).contains("topic=0")
                    .doesNotContain(c.filterWord()));
            if (second == Second.FILTER || second == Second.CONFLICTING) {
                assertThat(checks).allSatisfy(line -> assertThat(line).contains("filter=1", "outcome=answered"));
            } else if (second == Second.THROWS) {
                assertThat(checks).allSatisfy(line -> assertThat(line).contains("outcome=exception_"));
            } else if (second == Second.ERROR_RESPONSE) {
                // N2: 超时 / 链路耗尽是 provider_error, 不是 invalid_response
                assertThat(checks).allSatisfy(line -> assertThat(line).contains("outcome=provider_error")
                        .doesNotContain("invalid_response"));
            } else if (second == Second.NOT_JSON) {
                assertThat(checks).allSatisfy(line -> assertThat(line).contains("outcome=invalid_response"));
            }
        } finally {
            f.close();
        }
    }

    /**
     * F1 (L2): querySubject 是用户原话的一段、里面带着真条件, 主题词和条件词都被报成条件。核对说条件词是 filter、
     * 主题词是 topic → 只放过主题词 (记一行), 条件词照旧拒绝; 核对失败 → 两个都留着, 照旧拒绝。
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("guardedTools")
    void subjectSubstringContainingAFilterOnlyReleasesTheExplicitTopicWord(Case c) throws Exception {
        var f = new Fixture(c);
        try {
            var answer = extraction(c.substringSubject(), List.of(c.filterWord(), c.topicPart()));
            f.modelAnswers(c.substringInput(), answer, Second.TOPIC_FOR_TOPIC_WORD, c.topicPart());
            for (JsonNode result : List.of(f.execute(c.substringInput()), f.stream(c.substringInput()))) {
                assertThat(result.path("status").asText()).isEqualTo("NEED_MORE_INFO");
                assertThat(result.path("message").asText()).contains("暂不支持按「" + c.filterWord() + "」筛选");
            }
            List<String> drops = f.logLines(ToolDispatchService.SUBJECT_DROP_LOG);
            assertThat(drops).as("每个入口放过主题词一条").hasSize(2)
                    .allSatisfy(line -> assertThat(line).contains("subjectIsWholeInput=false",
                            "conditionLength=" + c.topicPart().length()));
            assertThat(f.logLines(ToolDispatchService.SUBJECT_OVERLAP_LOG)).hasSize(2)
                    .allSatisfy(line -> assertThat(line).contains("overlaps=2", "topic=1", "filter=1"));
            f.roleCalls(2);

            f.modelAnswers(c.substringInput(), answer, Second.THROWS, c.topicPart());
            for (JsonNode result : List.of(f.execute(c.substringInput()), f.stream(c.substringInput()))) {
                assertThat(result.path("status").asText()).isEqualTo("NEED_MORE_INFO");
                assertThat(result.path("message").asText()).contains(c.filterWord(), c.topicPart());
            }
            assertThat(f.logLines(ToolDispatchService.SUBJECT_DROP_LOG)).isEmpty();
            f.roleCalls(2);
            verify(f.tool, never()).execute(any(), anyMap());
        } finally {
            f.close();
        }
    }

    /** 没有重叠就不多调用: 条件不在主题里、没给主题、没报条件、规范化后只有一个字 (长度门) → 第二次调用 0 次。 */
    @ParameterizedTest(name = "{0}")
    @MethodSource("guardedTools")
    void secondCallIsMadeOnlyWhenSubjectAndConditionsOverlap(Case c) throws Exception {
        var f = new Fixture(c);
        try {
            String topicOnlySubject = c.filterInput().substring(c.filterInput().indexOf(c.topicPart()));
            for (Map<String, Object> answer : List.of(
                    extraction(topicOnlySubject, List.of(c.filterWord())),   // 条件不在主题里
                    extraction(null, List.of(c.filterWord())),               // 没给主题
                    extraction(c.filterInput(), List.of(c.filterWord().substring(0, 1))))) { // 一个字
                f.modelAnswers(c.filterInput(), answer, Second.TOPIC_FOR_TOPIC_WORD, c.filterWord());
                for (JsonNode result : List.of(f.execute(c.filterInput()), f.stream(c.filterInput()))) {
                    assertThat(result.path("status").asText()).as(answer.toString()).isEqualTo("NEED_MORE_INFO");
                }
                f.roleCalls(0);
                verify(f.tool, never()).execute(any(), anyMap());
                assertThat(f.logLines(ToolDispatchService.SUBJECT_DROP_LOG)).isEmpty();
                assertThat(f.logLines(ToolDispatchService.SUBJECT_OVERLAP_LOG)).isEmpty();
            }
            // 主题词没被报成条件: 直接执行, 也不多调用
            f.modelAnswers(c.topicInput(), extraction(c.topicInput(), List.of()), Second.TOPIC_FOR_TOPIC_WORD, c.topicWord());
            assertThat(f.execute(c.topicInput()).path("status").asText()).isEqualTo("SUCCESS");
            assertThat(f.stream(c.topicInput()).path("status").asText()).isEqualTo("SUCCESS");
            f.roleCalls(0);
            verify(f.tool, times(2)).execute(any(), anyMap());
        } finally {
            f.close();
        }
    }

    /** 读工具新路径 (参数由选工具的模型填好) 与预览路径用同一个比对和同一次核对。 */
    @ParameterizedTest(name = "{0}")
    @MethodSource("guardedTools")
    void modelFilledReadPathAndPreviewMakeTheSameDecision(Case c) throws Exception {
        var f = new Fixture(c);
        try {
            var topicOnly = extraction(c.topicInput(), List.of(c.topicWord()));
            f.modelAnswers(c.topicInput(), topicOnly, Second.TOPIC_FOR_TOPIC_WORD, c.topicWord());
            assertThat(f.h.toolDispatch.unsupportedConditionsForModelFilledRead(
                    f.actor.factoryId(), c.topicInput(), f.tool, Map.of())).isEmpty();
            f.roleCalls(1);
            assertThat(f.logLines(ToolDispatchService.SUBJECT_DROP_LOG)).hasSize(1);

            var leak = extraction(c.filterInput(), List.of(c.filterWord()));
            for (Second second : List.of(Second.FILTER, Second.THROWS, Second.NOT_JSON)) {
                f.modelAnswers(c.filterInput(), leak, second, c.topicPart());
                assertThat(f.h.toolDispatch.unsupportedConditionsForModelFilledRead(
                        f.actor.factoryId(), c.filterInput(), f.tool, Map.of()))
                        .as(second.name()).containsExactly(c.filterWord());
                f.roleCalls(1);
                assertThat(f.logLines(ToolDispatchService.SUBJECT_DROP_LOG)).isEmpty();
            }

            f.modelAnswers(c.filterInput(), leak, Second.FILTER, c.topicPart());
            IntentExecuteResponse refused = f.preview(c.filterInput());
            assertThat(refused.getStatus()).isEqualTo("NEED_MORE_INFO");
            assertThat(refused.getMessage()).contains("暂不支持按「" + c.filterWord() + "」筛选");
            f.roleCalls(1);

            f.modelAnswers(c.topicInput(), topicOnly, Second.TOPIC_FOR_TOPIC_WORD, c.topicWord());
            IntentExecuteResponse allowed = f.preview(c.topicInput());
            assertThat(String.valueOf(allowed.getMessage())).doesNotContain("暂不支持按");
            f.roleCalls(1);
            assertThat(f.logLines(ToolDispatchService.SUBJECT_DROP_LOG)).hasSize(1);
            verify(f.tool, never()).execute(any(), anyMap());
        } finally {
            f.close();
        }
    }

    /** 核对调用本身: 与抽参同一强制调用形状 (Python 放行且路由到抽参槽)、结构化 enum 回答、querySubject 不进执行参数。 */
    @ParameterizedTest(name = "{0}")
    @MethodSource("guardedTools")
    @SuppressWarnings("unchecked")
    void contradictionCheckIsAForcedStructuredCallAndTheSubjectIsNeverExecuted(Case c) throws Exception {
        var f = new Fixture(c);
        try {
            f.modelAnswers(c.topicInput(), extraction(c.topicInput(), List.of(c.topicWord())),
                    Second.TOPIC_FOR_TOPIC_WORD, c.topicWord());
            assertThat(f.execute(c.topicInput()).path("status").asText()).isEqualTo("SUCCESS");

            var tools = org.mockito.ArgumentCaptor.forClass(List.class);
            var choice = org.mockito.ArgumentCaptor.forClass(Object.class);
            var user = org.mockito.ArgumentCaptor.forClass(String.class);
            f.roleCalls(1);
            var caller = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(f.h.llm, org.mockito.Mockito.atLeastOnce())
                    .chatWithTools(anyString(), user.capture(), tools.capture(), choice.capture(), caller.capture());
            assertThat(caller.getAllValues()).containsOnly("llm.parameter_extraction.role_check");
            int at = -1;
            for (int i = 0; i < tools.getAllValues().size(); i++) {
                if (isRoleCall((List<Tool>) tools.getAllValues().get(i))) at = i;
            }
            assertThat(at).as("矛盾核对调用").isGreaterThanOrEqualTo(0);
            Tool roleTool = (Tool) ((List<Tool>) tools.getAllValues().get(at)).get(0);
            // Python /api/llm/tool-call 只放行「单个工具 + 恰好这个强制选择」, 且按函数名路由到抽参槽 (同一个模型)
            assertThat(((List<Tool>) tools.getAllValues().get(at))).hasSize(1);
            assertThat(roleTool.getFunction().getName()).isEqualTo("extract_parameters");
            assertThat(choice.getAllValues().get(at))
                    .isEqualTo(Map.of("type", "function", "function", Map.of("name", "extract_parameters")));
            Map<String, Object> decisions = (Map<String, Object>) ((Map<String, Object>) roleTool.getFunction()
                    .getParameters().get("properties")).get(ToolDispatchService.CONDITION_ROLE_FIELD);
            Map<String, Object> item = (Map<String, Object>) decisions.get("items");
            Map<String, Object> role = (Map<String, Object>) ((Map<String, Object>) item.get("properties")).get("role");
            assertThat((List<String>) role.get("enum")).containsExactlyInAnyOrder("filter", "topic");
            assertThat(user.getAllValues().get(at)).contains(c.topicInput(), c.topicWord());

            var call = org.mockito.ArgumentCaptor.forClass(ToolCall.class);
            verify(f.tool).execute(call.capture(), anyMap());
            assertThat(call.getValue().getFunction().getArguments())
                    .doesNotContain("querySubject", "unsupportedConditions");
        } finally {
            f.close();
        }
    }

    /**
     * N4(a) 出境脱敏拒发核对那一次: 核对没发出去 (调用 0 次), 就算发出去模型会回 topic 也不能放过 → 两个入口都拒绝,
     * 记 egress_refused, 不记放过日志。抽参那一次照常放行 (只拒核对)。
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("guardedTools")
    void egressRefusalOfTheRoleCheckKeepsTheConditionAndSendsNothing(Case c) throws Exception {
        var f = new Fixture(c);
        try {
            var real = com.cretas.aims.service.consent.LlmEgressGuard.standalone();
            var guard = mock(com.cretas.aims.service.consent.LlmEgressGuard.class);
            var refusal = mock(com.cretas.aims.service.consent.LlmEgressRedactor.Result.class);
            when(refusal.refused()).thenReturn(true);
            when(guard.texts(anyString(), anyString(), any(String[].class))).thenAnswer(invocation -> {
                Object[] args = invocation.getArguments();
                List<String> texts = new ArrayList<>();
                for (int i = 2; i < args.length; i++) {
                    if (args[i] instanceof String[] many) texts.addAll(List.of(many));
                    else texts.add((String) args[i]);
                }
                if (texts.stream().anyMatch(t -> t.contains("用户原话："))) return refusal;
                return real.texts((String) args[0], (String) args[1], texts.toArray(new String[0]));
            });
            ReflectionTestUtils.setField(f.h.toolDispatch, "llmEgressGuard", guard);
            f.modelAnswers(c.topicInput(), extraction(c.topicInput(), List.of(c.topicWord())),
                    Second.TOPIC_FOR_TOPIC_WORD, c.topicWord());

            for (JsonNode result : List.of(f.execute(c.topicInput()), f.stream(c.topicInput()))) {
                assertThat(result.path("status").asText()).isEqualTo("NEED_MORE_INFO");
                assertThat(result.path("message").asText()).contains("暂不支持按「" + c.topicWord() + "」筛选");
            }
            f.roleCalls(0);
            verify(f.tool, never()).execute(any(), anyMap());
            assertThat(f.logLines(ToolDispatchService.SUBJECT_DROP_LOG)).isEmpty();
            assertThat(f.logLines(ToolDispatchService.SUBJECT_OVERLAP_LOG)).hasSize(2)
                    .allSatisfy(line -> assertThat(line).contains("outcome=egress_refused", "topic=0"));
        } finally {
            f.close();
        }
    }

    /**
     * N4(c) 核对只被问了重叠的那一条; 模型对没被问的条件也回了 topic (这里「全部回 topic」) 不算数:
     * 没被问的条件照旧保留 → 照旧拒绝, 只放过被问且回 topic 的那一条。
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("guardedTools")
    void topicAnswerForAConditionThatWasNotAskedNeverReleasesIt(Case c) throws Exception {
        var f = new Fixture(c);
        try {
            // 主题只有「报工产量统计」这一段: 重叠的只有主题词; 条件词 (A线) 不在主题里, 没有被问
            String topicOnlySubject = c.filterInput().substring(c.filterInput().indexOf(c.topicPart()));
            f.modelAnswers(c.filterInput(), extraction(topicOnlySubject, List.of(c.filterWord(), c.topicPart())),
                    Second.ALL_TOPIC, c.topicPart());

            for (JsonNode result : List.of(f.execute(c.filterInput()), f.stream(c.filterInput()))) {
                assertThat(result.path("status").asText()).isEqualTo("NEED_MORE_INFO");
                assertThat(result.path("message").asText()).contains("暂不支持按「" + c.filterWord() + "」筛选");
            }
            f.roleCalls(2);
            verify(f.tool, never()).execute(any(), anyMap());
            assertThat(f.logLines(ToolDispatchService.SUBJECT_SHAPE_LOG)).hasSize(2)
                    .allSatisfy(line -> assertThat(line).contains("conditions=2", "kept=1", "dropRatio=0.5"));
            assertThat(f.logLines(ToolDispatchService.SUBJECT_DROP_LOG)).as("只放过被问的主题词").hasSize(2)
                    .allSatisfy(line -> assertThat(line).contains("conditionLength=" + c.topicPart().length()));
            assertThat(f.logLines(ToolDispatchService.SUBJECT_OVERLAP_LOG)).hasSize(2)
                    .allSatisfy(line -> assertThat(line).contains("overlaps=1", "topic=1"));
        } finally {
            f.close();
        }
    }

    /** R1 观测: 每次抽参结果一行计数日志, 能看出「主题=整句且条件为空」「有重叠」各出现几次; 日志不含原话。 */
    @ParameterizedTest(name = "{0}")
    @MethodSource("guardedTools")
    void subjectConditionShapeIsCountedWithoutRawText(Case c) throws Exception {
        var f = new Fixture(c);
        try {
            f.modelAnswers(c.filterInput(), extraction(c.filterInput(), List.of()), Second.FILTER, c.topicPart());
            f.execute(c.filterInput());
            f.modelAnswers(c.filterInput(), extraction(c.filterInput(), List.of(c.filterWord())), Second.FILTER, c.topicPart());
            f.execute(c.filterInput());
            List<String> shapes = f.logLines(ToolDispatchService.SUBJECT_SHAPE_LOG);
            assertThat(shapes).hasSize(1);
            assertThat(shapes.get(0)).contains("tool=" + c.toolName(), "subjectSet=true", "subjectIsWholeInput=true",
                    "conditions=1", "conditionsEmpty=false", "overlaps=1", "kept=1", "dropRatio=0.0").doesNotContain(c.filterWord(), c.filterInput());
            f.logs.list.clear();
            f.modelAnswers(c.filterInput(), extraction(c.filterInput(), List.of()), Second.FILTER, c.topicPart());
            f.execute(c.filterInput());
            assertThat(f.logLines(ToolDispatchService.SUBJECT_SHAPE_LOG)).hasSize(1).allSatisfy(line ->
                    assertThat(line).contains("subjectIsWholeInput=true", "conditions=0", "conditionsEmpty=true", "overlaps=0", "kept=0", "dropRatio=NA"));
        } finally {
            f.close();
        }
    }
}
