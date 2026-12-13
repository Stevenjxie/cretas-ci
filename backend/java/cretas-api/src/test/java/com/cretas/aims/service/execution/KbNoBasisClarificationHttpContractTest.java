package com.cretas.aims.service.execution;

import com.cretas.aims.ai.kbanswer.KbAnswerClient;
import com.cretas.aims.ai.kbanswer.KbAnswerPath;
import com.cretas.aims.ai.kbanswer.KbAnswerSwitch;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * B643: 「没人被选中、模型自己判以上都不是」的澄清 (线上 GB 99999-2030 那一问的形状,
 * purposeConfirmationOnly + kbClarificationNoneWinner + 带业务候选) 在 execute 与 SSE 两个真实 HTTP 入口上的出口。
 *
 * <p>性质: 知识库「检索到但给不出依据」是终态 —— 带结构化 kbOutcome、说明没有依据、不附业务候选;
 * 其余情形 (知识库未命中 / 模型没判以上都不是 / 开关关) 是合法澄清, 候选原样保留; 有依据则原样作答并带引用。
 * 识别结果是桩 (句意判定不在本闸范围), 知识库走真实 HTTP 客户端打本地夹具。
 */
class KbNoBasisClarificationHttpContractTest {
    private static final String FACTORY = "F006";
    private static final String ROLE = "factory_super_admin";
    private static final String INPUT = "GB 99999-2030 对冷冻虾仁菌落总数的限量是多少";

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retrievedButUngroundedIsATerminalNoBasisAnswerWithoutCandidates(boolean stream) throws Exception {
        Turn turn = run(stream, true, "insufficient", true);
        assertThat(turn.kbCalls).isEqualTo(1);
        assertThat(turn.response.path("status").asText()).isEqualTo("NEED_CLARIFICATION");
        assertThat(turn.response.path("intentRecognized").asBoolean(true)).isFalse();
        assertThat(turn.response.path("kbOutcome").asText()).isEqualTo("cannot_confirm");
        assertThat(turn.response.path("message").asText()).isEqualTo(SseStreamingService.kbNoBasisMessage())
                .doesNotContain(turn.candidateName);
        assertThat(turn.response.path("formattedText").asText()).isEqualTo(SseStreamingService.kbNoBasisMessage());
        assertThat(turn.selectIntentNames).isEmpty();
        assertThat(turn.output).doesNotContain("SELECT_INTENT", "kb-answer");
    }

    /** 中文原文钉死 (改成按语言取词条后不得漂), 英/意不出中文: 回答跟请求语言, 终态结构不变。 */
    @org.junit.jupiter.api.Test
    void noBasisTextIsPinnedInChineseAndFreeOfChineseInEnglishAndItalian() {
        try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind("zh-CN")) {
            assertThat(SseStreamingService.kbNoBasisMessage())
                    .isEqualTo("知识库中没有找到这个问题的确切依据，无法确认。请核对名称或编号后重新提问，或查阅官方原文。");
        }
        for (String language : List.of("en-US", "it-IT")) {
            try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind(language)) {
                assertThat(SseStreamingService.kbNoBasisMessage()).as(language)
                        .isNotBlank().doesNotContainPattern("\\p{IsHan}");
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void italianRequestGetsTheNoBasisAnswerInItalianOnBothEntries(boolean stream) throws Exception {
        turnLanguage = "it-IT";
        Turn turn = run(stream, true, "insufficient", true);
        assertThat(turn.response.path("kbOutcome").asText()).isEqualTo("cannot_confirm");
        String expected;
        try (var ignored = com.cretas.aims.i18n.RequestLocaleContext.bind("it-IT")) {
            expected = SseStreamingService.kbNoBasisMessage();
        }
        assertThat(turn.response.path("message").asText()).isEqualTo(expected).doesNotContainPattern("\\p{IsHan}");
        assertThat(turn.response.path("formattedText").asText()).isEqualTo(expected);
        assertThat(turn.selectIntentNames).isEmpty();
    }

    private String turnLanguage;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void knowledgeBaseMissKeepsTheLegalClarificationAndItsCandidates(boolean stream) throws Exception {
        Turn turn = run(stream, true, "nohit", true);
        assertThat(turn.kbCalls).isEqualTo(1);
        assertLegalClarification(turn);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clarificationWithoutTheModelNoneVerdictNeverAsksTheKnowledgeBase(boolean stream) throws Exception {
        // 知识库夹具若被问到会回「给不出依据」; 没有 NONE 居首的结论就不该去问, 候选照常出
        Turn turn = run(stream, false, "insufficient", true);
        assertThat(turn.kbCalls).isZero();
        assertLegalClarification(turn);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void noticeSwitchOffRestoresTheOriginalClarification(boolean stream) throws Exception {
        Turn turn = run(stream, true, "insufficient", false);
        assertThat(turn.kbCalls).isEqualTo(1);
        assertLegalClarification(turn);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void groundedAnswerIsReturnedWithItsCitations(boolean stream) throws Exception {
        Turn turn = run(stream, true, "hit", true);
        assertThat(turn.kbCalls).isEqualTo(1);
        assertThat(turn.response.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(turn.response.path("message").asText()).contains("法规答案[42108]");
        assertThat(turn.response.path("resultData").path("path").asText()).isEqualTo("kb-answer");
        assertThat(turn.response.path("resultData").path("grounded").asBoolean()).isTrue();
        assertThat(turn.response.path("resultData").path("citations").get(0).path("id").asInt()).isEqualTo(42108);
        assertThat(turn.response.has("kbOutcome")).isFalse();
        assertThat(turn.selectIntentNames).isEmpty();
    }

    private static void assertLegalClarification(Turn turn) {
        assertThat(turn.response.path("status").asText()).isEqualTo("NEED_CLARIFICATION");
        assertThat(turn.response.has("kbOutcome")).isFalse();
        assertThat(turn.selectIntentNames).containsExactly(turn.candidateName);
        assertThat(turn.response.path("message").asText())
                .doesNotContain("知识库中没有找到这个问题的确切依据");
        assertThat(turn.output).doesNotContain("法规答案", "kb-answer");
    }

    record Turn(JsonNode response, String output, int kbCalls, List<String> selectIntentNames,
                        String candidateName) {}

    private Turn run(boolean stream, boolean modelNoneWinner, String kbScenario, boolean noticeEnabled)
            throws Exception {
        return run(stream, modelNoneWinner, kbScenario, noticeEnabled, false);
    }

    Turn run(boolean stream, boolean modelNoneWinner, String kbScenario, boolean noticeEnabled,
             boolean emptyCandidates) throws Exception {
        AtomicInteger kbCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/llm/kb-answer", exchange -> {
            kbCalls.incrementAndGet();
            String body = switch (kbScenario) {
                case "hit" -> "{\"answer\":\"法规答案[42108]\\n依据：[42108]《办法》\",\"hit\":true,\"grounded\":true,"
                        + "\"citations\":[{\"id\":42108}],\"reason\":\"ok\"}";
                case "insufficient" -> "{\"answer\":\"无依据\",\"hit\":true,\"grounded\":false,\"citations\":[],"
                        + "\"reason\":\"model_no_basis\"}";
                default -> "{\"answer\":\"无依据\",\"hit\":false,\"grounded\":false,\"citations\":[],"
                        + "\"reason\":\"no_hits\"}";
            };
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var h = new StreamTurnCollectorEntryParityContractTest.Harness(
                    StreamTurnCollectorEntryParityContractTest.Entry.EXECUTE);
            var generalAnalysisClient = mock(com.cretas.aims.client.PythonSmartBIClient.class);
            when(h.priceView.maskedViewFor(any(), any())).thenAnswer(inv -> inv.getArgument(0));
            h.role = ROLE;
            when(h.configService.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
            h.useRealSessionServices();
            h.streamMemory = h.memory;
            Map<String, Long> timing = new LinkedHashMap<>();
            timing.put("purposeConfirmationOnly", 1L);
            if (emptyCandidates) {
                timing.put("decisionNone", 1L);
                timing.put("decisionNoSelection", 1L);
                timing.put("decisionClarify", 1L);
            }
            if (modelNoneWinner) timing.put("kbClarificationNoneWinner", 1L);
            when(h.permissionGate.check(any(), eq(1707L), eq(ROLE)))
                    .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
            h.recognizerAnswers(IntentMatchResult.builder().userInput(INPUT)
                    .matchMethod(emptyCandidates ? IntentMatchResult.MatchMethod.LLM : IntentMatchResult.MatchMethod.NONE).confidence(0.0).bestMatch(null)
                    .requiresConfirmation(true)
                    .clarificationQuestion(emptyCandidates ? "请说明您的需求。" : "系统可以查询的数据包括：" + h.readIntent.getIntentName()
                            + "。尚未查询，不能给出数值；请说明您要查询哪项。")
                    .questionType(QuestionType.OPERATIONAL_COMMAND)
                    .topCandidates(emptyCandidates ? List.of() : List.of(IntentMatchResult.CandidateIntent.builder()
                            .intentCode(h.readIntent.getIntentCode()).confidence(0.08).build()))
                    .timingMs(timing).build());
            var facade = h.facade();
            var writeGuard = new com.cretas.aims.ai.tool.WriteGuardService();
            var modeFilter = new com.cretas.aims.service.intent.IntentAccessModeFilter(
                    h.configService, writeGuard, h.toolRegistry);
            ReflectionTestUtils.setField(h.sse, "clarificationCandidateService",
                    new ClarificationCandidateService(h.configService, h.permissionGate, modeFilter, writeGuard));
            ReflectionTestUtils.setField(h.sse, "askChartClient", generalAnalysisClient);
            ReflectionTestUtils.setField(h.sse, "kbClarificationNoticeEnabled", noticeEnabled);
            var mapper = new ObjectMapper().findAndRegisterModules();
            var http = new OkHttpClient();
            ReflectionTestUtils.setField(h.sse, "kbAnswerPath", new KbAnswerPath(new KbAnswerSwitch("on", ""),
                    new KbAnswerClient(url, "test", http, mapper), mapper));
            JwtUtil jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test")).thenReturn(1707L);
            when(jwt.getRoleFromToken("test")).thenReturn(ROLE);
            var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                    h.recognizer, facade, null, null, null, jwt, h.configService)).build();
            var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1707L, FACTORY, ROLE);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("userInput", INPUT);
            body.put("mode", "READ");
            body.put("sessionId", java.util.UUID.randomUUID().toString());
            var localeScope = turnLanguage == null ? null : com.cretas.aims.i18n.RequestLocaleContext.bind(turnLanguage);
            org.springframework.test.web.servlet.MvcResult result;
            try {
            result = mvc.perform(post("/api/mobile/" + FACTORY + "/ai-intents/execute" + (stream ? "/stream" : ""))
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .header("Authorization", "Bearer test").contentType("application/json")
                            .content(mapper.writeValueAsString(body)))
                    .andReturn();
            if (stream) result = mvc.perform(asyncDispatch(result)).andReturn();
            } finally {
                if (localeScope != null) localeScope.close();
            }
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            String output = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            JsonNode response;
            if (stream) {
                String line = output.lines().filter(l -> l.startsWith("data:") && l.contains("intentRecognized"))
                        .findFirst().orElseThrow(() -> new AssertionError("SSE 没有 result 事件: " + output));
                response = mapper.readTree(line.substring(5).trim());
            } else {
                response = mapper.readTree(output).path("data");
            }
            List<String> picks = new ArrayList<>();
            for (JsonNode action : response.path("suggestedActions")) {
                if ("SELECT_INTENT".equals(action.path("actionCode").asText())) {
                    picks.add(action.path("actionName").asText());
                }
            }
            assertThat(h.toolLayerCalls()).isZero();
            verifyNoInteractions(generalAnalysisClient);
            return new Turn(response, output, kbCalls.get(), picks, h.readIntent.getIntentName());
        } finally {
            server.stop(0);
        }
    }
}
