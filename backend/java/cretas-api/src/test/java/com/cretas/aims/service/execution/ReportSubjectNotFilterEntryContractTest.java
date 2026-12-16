package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.report.ReportProductionTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * RW-STATS-EXTRACT-1211: 「报工产量统计」被抽参模型把查询主题「报工」报成不支持的筛选条件, 报表没跑就回了
 * NEED_MORE_INFO (2026-12-11 12:35 生产 /execute; 同一句的 /execute/stream 模型换了个回法就成功)。
 *
 * <p>抽参合同现在让模型把「查什么」(querySubject) 和「限定哪一部分」(unsupportedConditions) 分开报, 调度按这两个
 * 结构化字段比对: 整段落在用户原话主题里的条件再经一次矛盾核对 (r3), 明确回 topic 才不拦; 其余照旧拒绝。
 * 全部用例走两个真实 HTTP 入口。
 */
class ReportSubjectNotFilterEntryContractTest {

    private static final String SENTENCE = "报工产量统计";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private final class Fixture {
        final StreamTurnCollectorEntryParityContractTest.Harness h = new IntentRetest1124EntryContractTest().harness();
        final ReportService reportService = mock(ReportService.class);
        final ReportProductionTool report = new ReportProductionTool();
        final AuthenticatedActor actor = h.actor();
        final MockMvc mvc;

        Fixture() throws Exception {
            ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
            when(reportService.getProductionReport(anyString(), any(), any())).thenReturn(Map.of("marker", "RESULT"));
            ReflectionTestUtils.setField(report, "objectMapper", mapper);
            ReflectionTestUtils.setField(report, "reportService", reportService);
            ReflectionTestUtils.setField(report, "clock", java.time.Clock.systemDefaultZone());
            var jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
            when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
            mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                    h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        }

        /** 决策模型选中只读的 REPORT_PRODUCTION; 抽参模型按 {@code extraction} 回。 */
        void modelAnswers(String input, Map<String, Object> extraction) throws Exception {
            var intent = h.intent("REPORT_PRODUCTION", "生产报表", report.getToolName(), ToolExecutor.AccessMode.READ);
            // h.intent 会给同名工具登记一个替身, 真工具要在它之后登记
            when(h.toolRegistry.getExecutor(report.getToolName())).thenReturn(Optional.of(report));
            h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                    .confidence(0.85).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
            var completion = mock(ChatCompletionResponse.class);
            when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
            when(h.llm.hasToolCalls(completion)).thenReturn(true);
            when(h.llm.getFirstToolCall(completion)).thenReturn(
                    ToolCall.of("1", "extract_parameters", mapper.writeValueAsString(extraction)));
            // r3: 主题和条件重叠时的矛盾核对 —— 替身对「报工」明确回 topic, 其余回 filter
            // (重叠、核对次数与失败即关见 SubjectOverlapContradictionEntryContractTest)
            stubContradictionCheck(h, extraction);
            clearInvocations(reportService, h.llm);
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
            h.sse.destroy();
        }
    }

    @SuppressWarnings("unchecked")
    private void stubContradictionCheck(StreamTurnCollectorEntryParityContractTest.Harness h,
                                        Map<String, Object> extraction) throws Exception {
        Object conditions = extraction.get("unsupportedConditions");
        var answer = SubjectOverlapContradictionEntryContractTest.forcedModel(mapper.writeValueAsString(extraction),
                SubjectOverlapContradictionEntryContractTest.Second.TOPIC_FOR_TOPIC_WORD,
                conditions instanceof List<?> list ? (List<String>) list : List.of(), "报工");
        when(h.llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenAnswer(answer);
        when(h.llm.chatWithTools(anyString(), anyString(), anyList(), any(), anyString())).thenAnswer(answer);
    }

    private static Map<String, Object> extraction(String subject, List<String> conditions) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (subject != null) out.put("querySubject", subject);
        out.put("unsupportedConditions", conditions);
        return out;
    }

    /** 红→绿: 模型把主题「报工」同时报成筛选条件; 修复前两个入口都回 NEED_MORE_INFO, 修复后报表都执行。 */
    @Test
    void subjectReportedAsFilterStillRunsTheReportOnBothEntries() throws Exception {
        var f = new Fixture();
        try {
            f.modelAnswers(SENTENCE, extraction(SENTENCE, List.of("报工")));

            JsonNode executed = f.execute(SENTENCE);
            assertThat(executed.path("status").asText()).as("/execute").isEqualTo("SUCCESS");
            assertThat(executed.path("intentCode").asText()).isEqualTo("REPORT_PRODUCTION");
            assertThat(executed.toString()).doesNotContain("暂不支持按");

            JsonNode streamed = f.stream(SENTENCE);
            assertThat(streamed.path("status").asText()).as("/execute/stream").isEqualTo("SUCCESS");
            assertThat(streamed.path("intentCode").asText()).isEqualTo("REPORT_PRODUCTION");
            assertThat(streamed.toString()).doesNotContain("暂不支持按");

            // 必然产出: 每个入口各抽参一次、各查一次报表
            verify(f.h.llm, times(2)).chatWithTools(anyString(), anyString(), anyList());
            verify(f.reportService, times(2)).getProductionReport(eq(f.actor.factoryId()), any(), any());
        } finally {
            f.close();
        }
    }

    /** 抽参合同本身: 模型看得到 querySubject 字段和「主题不是筛选条件」的说明; 该字段不进执行参数、不进规则学习。 */
    @Test
    @SuppressWarnings("unchecked")
    void extractionContractSeparatesSubjectFromConditionsAndNeverExecutesOrLearnsTheSubject() throws Exception {
        var f = new Fixture();
        try {
            var learning = ReflectionTestUtils.getField(f.h.toolDispatch, "parameterExtractionLearningService");
            assertThat(Mockito.mockingDetails(learning).isMock()).as("前提: 学习服务是可核对的替身").isTrue();
            Map<String, Object> answer = extraction(SENTENCE, List.of("报工"));
            answer.put("period", "week"); // 模型顺带给的参数; 「报工产量统计」里没有任何 querySubject 之外的可学内容
            f.modelAnswers(SENTENCE, answer);

            assertThat(f.execute(SENTENCE).path("status").asText()).isEqualTo("SUCCESS");

            var prompt = ArgumentCaptor.forClass(String.class);
            var tools = ArgumentCaptor.forClass(List.class);
            verify(f.h.llm).chatWithTools(prompt.capture(), eq(SENTENCE), tools.capture());
            Map<String, Object> properties = (Map<String, Object>) ((Tool) tools.getValue().get(0))
                    .getFunction().getParameters().get("properties");
            assertThat(properties).containsKeys("querySubject", "unsupportedConditions", "period", "startDate", "endDate");
            assertThat(String.valueOf(((Map<String, Object>) properties.get("unsupportedConditions")).get("description")))
                    .contains("querySubject", "不是筛选条件");
            assertThat(prompt.getValue()).contains("querySubject", "unsupportedConditions", "不是筛选条件");
            assertThat(f.report.getParametersSchema().get("properties").toString())
                    .as("工具自己的参数定义不带合同字段").doesNotContain("querySubject", "unsupportedConditions");

            var learned = ArgumentCaptor.forClass(Map.class);
            verify((ParameterExtractionLearningService) learning, Mockito.atMost(1))
                    .learnFromLLMExtraction(anyString(), anyString(), anyString(), learned.capture());
            verify((ParameterExtractionLearningService) learning, Mockito.atMost(1))
                    .learnFromLLMExtraction(anyString(), anyString(), anyString(), learned.capture(), any());
            for (Map<?, ?> params : learned.getAllValues()) {
                assertThat(params.containsKey("querySubject") || params.containsKey("unsupportedConditions")).isFalse();
            }
        } finally {
            f.close();
        }
    }

    /** 阴性对照 (P0-3 不放松): 真的限定结果范围、工具又表达不了的条件, 两个入口照旧在查库前拒绝。 */
    @Test
    void genuinelyUnsupportedFilterIsStillRefusedOnBothEntries() throws Exception {
        var f = new Fixture();
        try {
            String input = "3号产线的报工产量统计";
            f.modelAnswers(input, extraction(SENTENCE, List.of("报工", "3号产线")));

            for (JsonNode result : List.of(f.execute(input), f.stream(input))) {
                assertThat(result.path("status").asText()).isEqualTo("NEED_MORE_INFO");
                assertThat(result.path("message").asText()).contains("暂不支持按「3号产线」筛选", "去掉");
            }
            verify(f.h.llm, times(2)).chatWithTools(anyString(), anyString(), anyList());
            verifyNoInteractions(f.reportService);
        } finally {
            f.close();
        }
    }

    /** 阴性对照: 模型没声明主题、声明的主题不是用户原话、或条件不在主题里 —— 一条都不放过。 */
    @Test
    void conditionIsOnlyTreatedAsSubjectWhenTheModelDeclaredItInTheUsersOwnWords() throws Exception {
        var f = new Fixture();
        try {
            String input = "3号产线的报工产量统计";
            for (Map<String, Object> answer : List.of(
                    extraction(null, List.of("3号产线")),                 // 没有 querySubject
                    extraction("生产线产量报表", List.of("3号产线")),      // 主题不是用户原话
                    extraction("", List.of("3号产线")),                   // 空主题
                    extraction("产量统计", List.of("3号产线")))) {         // 条件不在主题里
                f.modelAnswers(input, answer);
                for (JsonNode result : List.of(f.execute(input), f.stream(input))) {
                    assertThat(result.path("status").asText()).as(answer.toString()).isEqualTo("NEED_MORE_INFO");
                    assertThat(result.path("message").asText()).as(answer.toString()).contains("3号产线", "去掉");
                }
                verifyNoInteractions(f.reportService);
            }
            // 模型没按新合同回 (旧形状): 行为和修复前一样, 仍然拒绝
            f.modelAnswers(SENTENCE, extraction(null, List.of("报工")));
            assertThat(f.execute(SENTENCE).path("status").asText()).isEqualTo("NEED_MORE_INFO");
            assertThat(f.stream(SENTENCE).path("status").asText()).isEqualTo("NEED_MORE_INFO");
            verify(f.reportService, never()).getProductionReport(anyString(), any(), any());
        } finally {
            f.close();
        }
    }

    /** 读工具新路径 (参数由选工具的模型填好) 用的那次条件核对走同一份合同和同一个比对。 */
    @Test
    void modelFilledReadPathUsesTheSameSubjectComparison() throws Exception {
        var f = new Fixture();
        try {
            stubContradictionCheck(f.h, extraction(SENTENCE, List.of("报工")));
            assertThat(f.h.toolDispatch.unsupportedConditionsForModelFilledRead(
                    f.actor.factoryId(), SENTENCE, f.report, Map.of())).isEmpty();

            String input = "3号产线的报工产量统计";
            stubContradictionCheck(f.h, extraction(SENTENCE, List.of("报工", "3号产线")));
            assertThat(f.h.toolDispatch.unsupportedConditionsForModelFilledRead(
                    f.actor.factoryId(), input, f.report, Map.of())).containsExactly("3号产线");

            // 没回 unsupportedConditions = 没判出来, 有没有 querySubject 都一样 (调用方拒绝执行)
            when(f.h.llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenAnswer(invocation -> forced(
                    mapper.writeValueAsString(Map.of("querySubject", SENTENCE))));
            assertThat(f.h.toolDispatch.unsupportedConditionsForModelFilledRead(
                    f.actor.factoryId(), SENTENCE, f.report, Map.of())).isNull();
            verify(f.reportService, never()).getProductionReport(anyString(), any(), any());
            verify(f.h.llm, never()).chatWithTools(anyString(), anyString(), anyList());
        } finally {
            f.close();
        }
    }

    private static ChatCompletionResponse forced(String argumentsJson) {
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setToolCalls(List.of(ToolCall.of("call-1", "extract_parameters", argumentsJson)));
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        choice.setFinishReason("tool_calls");
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setModel("model-under-test");
        response.setChoices(List.of(choice));
        return response;
    }
}
