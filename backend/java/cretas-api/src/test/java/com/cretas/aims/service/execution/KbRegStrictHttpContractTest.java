package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.ai.client.F006BossQuestionClient;
import com.cretas.aims.ai.kbanswer.*;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

class KbRegStrictHttpContractTest {
    private static final String QUESTION = "四级食品召回按122号令应在多久内启动和完成";
    private static final String LEGACY = "122号令可能是笔误，原总局令第12号，72小时";
    private static final String NONE = "这句话我没对上系统里的功能，所以先不做任何操作。可以换个说法，或者说「帮助」看看我能做什么。";
    private static final String KB_NOTICE = "知识库中没有找到这个问题的确切依据";

    @ParameterizedTest
    @ValueSource(strings = {"notice_insufficient", "notice_nohit", "notice_hit", "notice_off"})
    void executeSurfacesOnlyCannotConfirmInClarification(String scenario) throws Exception {
        run("F006", "factory_super_admin", false, scenario);
    }

    @Test
    void modelAbstentionUsesStrictKbOnBothHttpEntries() throws Exception {
        for (boolean stream : new boolean[]{false, true}) {
            for (String scenario : new String[]{"abstain_hit", "abstain_nohit", "abstain_insufficient", "abstain_failure", "abstain_refused", "abstain_route_off",
                    "abstain_cancel", "abstain_unavailable", "abstain_rejected", "abstain_confirmation",
                    "abstain_off", "abstain_shadow", "abstain_read", "abstain_write"}) {
                run("F007", "viewer", stream, scenario);
            }
        }
    }

    @Test
    void conflictingNoneAndClarifyTriesGroundedKbOnBothEntries() throws Exception {
        for (boolean stream : new boolean[]{false, true}) {
            for (String scenario : new String[]{"conflict_hit", "conflict_nohit", "conflict_insufficient", "conflict_insufficient_off", "conflict_failure"}) {
                run("F006", "factory_super_admin", stream, scenario);
            }
        }
    }

    @Test
    void executeAndStreamUseTheRealHttpClientAndNeverFallbackOnFailure() throws Exception {
        for (String role : new String[]{"viewer", "factory_super_admin"}) {
            for (boolean stream : new boolean[]{false, true}) {
                for (String scenario : new String[]{"hit", "failure", "insufficient", "nohit", "off"}) {
                    run("F006", role, stream, scenario);
                }
            }
        }
        run("F007", "viewer", false, "hit");
        run("F007", "viewer", true, "hit");
    }

    @Test
    void bossBusinessQuestionWithoutRegulationHitUsesMini() throws Exception {
        run("F006", "factory_super_admin", false, "boss_nohit");
        run("F006", "factory_super_admin", true, "boss_nohit");
    }

    @Test
    void realRoutersCannotInterceptStrictAnswersOrEmitSearchPlaceholders() throws Exception {
        for (boolean stream : new boolean[]{false, true}) {
            run("F007", "viewer", stream, "gb_hit");
            run("F007", "viewer", stream, "law_hit");
            run("F007", "viewer", stream, "analysis_hit");
            run("F007", "viewer", stream, "standard_nohit");
            run("F007", "viewer", stream, "refused");
        }
    }

    @Test
    void confirmationNeverCallsKbOnEitherEntry() throws Exception {
        for (boolean stream : new boolean[]{false, true}) {
            run("F007", "viewer", stream, "confirmation");
        }
    }

    @Test
    void rejectionNeverCallsKbOnEitherEntry() throws Exception {
        for (boolean stream : new boolean[]{false, true}) {
            run("F007", "viewer", stream, "rejected");
        }
    }

    @Test
    void vetoWriteAndSwitchChangeRespectStrictKbOnBothEntries() throws Exception {
        for (boolean stream : new boolean[]{false, true}) {
            for (String scenario : new String[]{"veto_hit", "veto_nohit", "veto_switch_hit", "switch_hit"}) {
                run("F007", "viewer", stream, scenario);
            }
        }
    }

    @Test
    void realClientTimeoutDoesNotFallBack() throws Exception {
        run("F006", "viewer", false, "timeout");
    }

    private void run(String factory, String role, boolean stream, String scenario) throws Exception {
        AtomicInteger kbCalls = new AtomicInteger();
        var kbCalled = new java.util.concurrent.CountDownLatch(1);
        AtomicInteger legacyCalls = new AtomicInteger();
        AtomicInteger miniCalls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/llm/kb-answer", exchange -> {
            kbCalls.incrementAndGet();
            if (scenario.equals("timeout")) {
                try { Thread.sleep(66_000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            String body = switch (scenario) {
                case "hit", "gb_hit", "law_hit", "analysis_hit", "veto_hit", "veto_switch_hit", "switch_hit", "confirmation", "rejected", "abstain_hit", "conflict_hit", "notice_hit" -> "{\"answer\":\"法规答案[42108]\\n依据：[42108]《办法》\",\"hit\":true,\"grounded\":true,\"citations\":[{\"id\":42108}],\"reason\":\"ok\"}";
                case "insufficient", "abstain_insufficient", "conflict_insufficient", "conflict_insufficient_off", "notice_insufficient", "notice_off" -> "{\"answer\":\"无依据\",\"hit\":true,\"grounded\":false,\"citations\":[],\"reason\":\"model_no_basis\"}";
                default -> "{\"answer\":\"无依据\",\"hit\":false,\"grounded\":false,\"citations\":[],\"reason\":\"no_hits\"}";
            };
            byte[] data = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(scenario.equals("failure") || scenario.equals("abstain_failure") || scenario.equals("conflict_failure") ? 502 : 200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
            kbCalled.countDown();
        });
        server.createContext("/api/llm/chat-stream", exchange -> {
            legacyCalls.incrementAndGet();
            String payload = "data: {\"type\":\"delta\",\"text\":\"" + LEGACY + "\"}\n\n"
                    + "data: {\"type\":\"done\",\"finish_reason\":\"stop\"}\n\ndata: [DONE]\n\n";
            byte[] data = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, data.length);
            exchange.getResponseBody().write(data);
            exchange.close();
        });
        server.createContext("/api/llm/f006-boss-question-stream", exchange -> {
            miniCalls.incrementAndGet();
            String id = "0123456789abcdef0123456789abcdef";
            String payload = "data: {\"type\":\"meta\",\"provider\":\"mac-mini\",\"model\":\"qwen3.8:27b\",\"thinking\":false,\"correlationId\":\"" + id + "\"}\n\n"
                    + "data: {\"type\":\"delta\",\"content\":\"洗手并擦干。\"}\n\n"
                    + "data: {\"type\":\"done\",\"content\":\"洗手并擦干。\",\"provider\":\"mac-mini\",\"model\":\"qwen3.8:27b\",\"correlationId\":\"" + id + "\",\"usageAvailable\":false,\"usage\":null,\"finishReason\":\"stop\"}\n\n";
            byte[] data = payload.getBytes(StandardCharsets.UTF_8);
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
            boolean notice = scenario.startsWith("notice_");
            if (scenario.startsWith("conflict_") || notice) {
                when(h.priceView.maskedViewFor(any(), any())).thenAnswer(inv -> inv.getArgument(0));
            }
            h.role = role;
            when(h.configService.resolveBusinessDomain(factory)).thenReturn("FACTORY");
            h.useRealSessionServices();
            h.streamMemory = h.memory;
            String input = scenario.equals("conflict_nohit") || scenario.equals("notice_nohit") ? "列出所有工人"
                    : scenario.startsWith("conflict_") ? "一级召回多久内启动、多久完成"
                    : scenario.startsWith("veto_") ? "不用登记，食品安全法规定召回要多久"
                    : scenario.equals("gb_hit") ? "GB 2760 对山梨酸钾的限量规定是多少"
                    : scenario.equals("law_hit") ? "食品安全法规定召回要多久"
                    : scenario.equals("analysis_hit") ? "生产情况的法规规定是什么"
                    : scenario.equals("standard_nohit") ? "这个标准是什么"
                    : scenario.equals("refused") ? "GB 2760 规定是什么"
                    : scenario.equals("boss_nohit") ? "这个月我们厂毛利多少"
                    : scenario.equals("nohit") ? "车间员工上岗前洗手要注意哪几步" : QUESTION;
            if (scenario.startsWith("veto_")) {
                when(h.preprocessor.detectNegationVeto(eq(input), any()))
                        .thenReturn(com.cretas.aims.service.QueryPreprocessorService.NegationKind.VETO_WRITE);
            }
            boolean abstainCase = scenario.startsWith("abstain_") || notice;
            boolean conflict = scenario.startsWith("conflict_");
            boolean confirmation = scenario.equals("confirmation") || scenario.equals("abstain_confirmation") || conflict;
            boolean rejected = scenario.equals("rejected") || scenario.equals("abstain_rejected");
            var recognition = IntentMatchResult.builder().userInput(input)
                    .matchMethod(rejected ? IntentMatchResult.MatchMethod.REJECTED : IntentMatchResult.MatchMethod.NONE)
                    .confidence(scenario.equals("abstain_read") || scenario.equals("abstain_write") ? 0.9 : 0.0)
                    .bestMatch(scenario.equals("abstain_read") ? h.readIntent : scenario.equals("abstain_write") ? h.writeIntent : null)
                    .requiresConfirmation(confirmation || scenario.equals("abstain_write"))
                    .clarificationQuestion(confirmation ? "请确认您的问题" : rejected ? "请确认是否取消" : null)
                    .conversationMessage(abstainCase ? (scenario.equals("abstain_cancel") ? "好的，这件事先不办了。需要时再告诉我。" : NONE) : null)
                    .questionType(abstainCase || conflict ? QuestionType.OPERATIONAL_COMMAND : QuestionType.GENERAL_QUESTION)
                    .timingMs(conflict ? Map.of("purposeConfirmationOnly", 1L, "kbClarificationNoneWinner", 1L)
                            : !abstainCase ? Map.of("requestPurposeConsultation", 1L)
                            : !scenario.equals("abstain_cancel") && !scenario.equals("abstain_unavailable")
                            ? Map.of("decisionNone", 1L, "decisionModelAbstained", 1L) : Map.of("decisionNone", 1L));
            if (notice) {
                recognition.topCandidates(List.of(IntentMatchResult.CandidateIntent.builder()
                        .intentCode(h.readIntent.getIntentCode()).confidence(0.6).build()));
                when(h.permissionGate.check(any(), eq(1707L), eq(role)))
                        .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
            }
            h.recognizerAnswers(recognition.build());
            var facade = h.facade();
            if (notice) {
                var writeGuard = new com.cretas.aims.ai.tool.WriteGuardService();
                var modeFilter = new com.cretas.aims.service.intent.IntentAccessModeFilter(
                        h.configService, writeGuard, h.toolRegistry);
                ReflectionTestUtils.setField(h.sse, "clarificationCandidateService",
                        new ClarificationCandidateService(h.configService, h.permissionGate, modeFilter, writeGuard));
            }
            ReflectionTestUtils.setField(h.sse, "askChartClient", generalAnalysisClient);
            if (scenario.matches("gb_hit|law_hit|analysis_hit|standard_nohit|refused")) {
                var rag = new com.cretas.aims.service.impl.AgenticRAGRouterServiceImpl();
                var analysis = new com.cretas.aims.service.impl.AnalysisRouterServiceImpl(
                        mock(com.cretas.aims.service.ToolRouterService.class), mock(PythonLLMClient.class),
                        mock(com.cretas.aims.config.IndustryKnowledgeConfig.class), h.knowledgeBase);
                ReflectionTestUtils.setField(h.orchestrator, "agenticRAGRouterService", rag);
                ReflectionTestUtils.setField(h.orchestrator, "analysisRouterService", analysis);
                if (scenario.equals("analysis_hit")) {
                    assertThat(analysis.isAnalysisRequest(input, QuestionType.GENERAL_QUESTION)).isTrue();
                }
                if (scenario.equals("standard_nohit")) {
                    assertThat(rag.route(input).getConsultationType())
                            .isEqualTo(com.cretas.aims.dto.ai.ConsultationType.KNOWLEDGE_SEARCH);
                }
            }
            if (scenario.equals("refused") || scenario.equals("abstain_refused")) {
                    var guard = mock(com.cretas.aims.service.consent.LlmEgressGuard.class);
                    var refusal = mock(com.cretas.aims.service.consent.LlmEgressRedactor.Result.class);
                    when(refusal.refused()).thenReturn(true);
                    when(guard.texts(anyString(), anyString(), any(String[].class))).thenReturn(refusal);
                    ReflectionTestUtils.setField(h.sse, "llmEgressGuard", guard);
            }
            if (scenario.equals("abstain_route_off")) ReflectionTestUtils.setField(h.sse, "kbAbstain", "off");
            if (scenario.equals("conflict_insufficient_off") || scenario.equals("notice_off")) {
                ReflectionTestUtils.setField(h.sse, "kbClarificationNoticeEnabled", false);
            }
            var mapper = new ObjectMapper().findAndRegisterModules();
            var http = new OkHttpClient();
            var kb = new KbAnswerPath(new KbAnswerSwitch(scenario.equals("off") || scenario.equals("abstain_off") ? "off" : scenario.equals("abstain_shadow") ? "shadow" : "on", ""),
                    new KbAnswerClient(url, "test", http, mapper), mapper);
            if (scenario.equals("abstain_shadow")) {
                kb = spy(kb);
            }
            if (scenario.equals("switch_hit")) {
                kb = spy(kb);
                doReturn(KbAnswerMode.OFF, KbAnswerMode.ON).when(kb).mode(anyString(), anyString());
            } else if (scenario.equals("veto_switch_hit")) {
                kb = spy(kb);
                doAnswer(invocation -> java.util.Arrays.stream(Thread.currentThread().getStackTrace())
                        .anyMatch(frame -> frame.getMethodName().equals("strictKbAnswered"))
                        ? KbAnswerMode.ON : KbAnswerMode.OFF).when(kb).mode(anyString(), anyString());
            }
            ReflectionTestUtils.setField(h.sse, "kbAnswerPath", kb);
            ReflectionTestUtils.setField(h.sse, "f006BossQuestionClient",
                    new F006BossQuestionClient(url, "test", true, http, mapper));
            var llm = new DashScopeClient(new PythonLLMClient(url, http, mapper));
            ReflectionTestUtils.setField(h.sse, "dashScopeClient", llm);
            JwtUtil jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test")).thenReturn(1707L);
            when(jwt.getRoleFromToken("test")).thenReturn(role);
            var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                    h.recognizer, facade, null, null, null, jwt, h.configService)).build();
            var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1707L, factory, role);
            var body = new java.util.LinkedHashMap<>(Map.of("userInput", input, "mode", "READ"));
            if (notice) body.put("sessionId", java.util.UUID.randomUUID().toString());
            var result = mvc.perform(post("/api/mobile/" + factory + "/ai-intents/execute" + (stream ? "/stream" : ""))
                    .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                    .header("Authorization", "Bearer test").contentType("application/json")
                    .content(mapper.writeValueAsString(body)))
                    .andReturn();
            if (stream) result = mvc.perform(asyncDispatch(result)).andReturn();
            assertThat(result.getResponse().getStatus()).isEqualTo(200);
            String output = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
            if (notice) {
                assertThat(kbCalls.get()).isEqualTo(1);
                assertThat(legacyCalls.get()).isZero();
                assertThat(miniCalls.get()).isZero();
                assertThat(h.toolLayerCalls()).isZero();
                verifyNoInteractions(generalAnalysisClient);
                var response = mapper.readTree(output).path("data");
                if (scenario.equals("notice_hit")) {
                    assertThat(response.path("status").asText()).isEqualTo("COMPLETED");
                    assertThat(response.path("message").asText()).contains("法规答案[42108]");
                    assertThat(response.path("resultData").path("grounded").asBoolean()).isTrue();
                } else {
                    assertThat(response.path("status").asText()).isEqualTo("NEED_CLARIFICATION");
                    assertThat(response.path("intentRecognized").asBoolean(true)).isFalse();
                }
                if (scenario.equals("notice_insufficient")) {
                    assertThat(response.path("kbOutcome").asText()).isEqualTo("cannot_confirm");
                    assertThat(response.path("message").asText()).startsWith(KB_NOTICE);
                    assertThat(response.path("formattedText").asText()).isEqualTo(response.path("message").asText());
                    // B643: 无依据是终态说明, 不再附排在「以上都不是」后面的业务候选 (原断言钉的是「附候选」这个字面)。
                    // 候选本身可用 (同一份候选在 KbNoBasisClarificationHttpContractTest 的未命中对照里照常出按钮)。
                    assertThat(response.path("message").asText()).isEqualTo(SseStreamingService.KB_NO_BASIS_MESSAGE)
                            .doesNotContain(h.readIntent.getIntentName());
                    assertThat(output).doesNotContain("SELECT_INTENT");
                } else {
                    assertThat(response.has("kbOutcome")).isFalse();
                    if (!scenario.equals("notice_hit")) {
                        assertThat(response.path("message").asText()).isEqualTo(NONE);
                    }
                }
                return;
            }
            if (conflict) {
                if (scenario.equals("conflict_hit")) assertThat(output).contains("法规答案", "42108", "kb-answer");
                else if (scenario.equals("conflict_insufficient")) assertThat(output)
                        .contains("NEED_CLARIFICATION", KB_NOTICE, "\"kbOutcome\":\"cannot_confirm\"");
                else assertThat(output).contains("NEED_CLARIFICATION")
                        .doesNotContain("法规答案", "知识库中没有找到这个问题的确切依据", "\"kbOutcome\"");
                assertThat(kbCalls.get()).isEqualTo(1);
                assertThat(legacyCalls.get()).isZero();
                assertThat(miniCalls.get()).isZero();
                assertThat(h.toolLayerCalls()).isZero();
                verifyNoInteractions(generalAnalysisClient);
                return;
            }
            if (abstainCase) {
                boolean executeNotice = !stream && scenario.equals("abstain_insufficient");
                if (scenario.equals("abstain_hit")) assertThat(output).contains("法规答案", "42108");
                else if (scenario.equals("abstain_cancel")) assertThat(output).contains("好的，这件事先不办了");
                else if (executeNotice) assertThat(output).contains(KB_NOTICE, "\"kbOutcome\":\"cannot_confirm\"");
                else if (!scenario.equals("abstain_read") && !scenario.equals("abstain_write")) assertThat(output).contains(NONE);
                if (scenario.matches("abstain_nohit|abstain_insufficient|abstain_failure|abstain_refused|abstain_route_off|abstain_unavailable|abstain_off|abstain_shadow|abstain_confirmation|abstain_rejected")) {
                    com.fasterxml.jackson.databind.JsonNode response;
                    if (stream) {
                        String resultLine = output.lines().filter(line -> line.startsWith("data:") && line.contains("intentRecognized"))
                                .findFirst().orElseThrow();
                        response = mapper.readTree(resultLine.substring(5).trim());
                    } else {
                        response = mapper.readTree(output).path("data");
                    }
                    if (executeNotice) {
                        assertThat(response.path("message").asText()).startsWith(KB_NOTICE);
                    } else {
                        assertThat(response.path("message").asText()).isEqualTo(NONE);
                        assertThat(response.has("kbOutcome")).isFalse();
                    }
                }
                if (scenario.equals("abstain_shadow")) {
                    verify(kb, timeout(3000).times(1)).shadow(anyString(), anyString(), anyLong(), anyString(), anyString(), anyString());
                    assertThat(kbCalled.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                }
                assertThat(legacyCalls.get()).isZero();
                assertThat(kbCalls.get()).isEqualTo(scenario.matches("abstain_hit|abstain_nohit|abstain_insufficient|abstain_failure|abstain_shadow") ? 1 : 0);
                if (!scenario.equals("abstain_read")) {
                    assertThat(h.toolLayerCalls()).isZero();
                    assertThat(h.toolPreviewCalls()).isZero();
                    assertThat(h.toolBodyCalls()).isZero();
                }
                return;
            }
            assertThat(output).doesNotContain("GB 14881", "示例数据");
            if (scenario.equals("hit") || scenario.endsWith("_hit")) {
                assertThat(output).contains("法规答案", "42108");
                assertThat(legacyCalls.get()).isZero();
                assertThat(miniCalls.get()).isZero();
            } else if (scenario.equals("failure") || scenario.equals("insufficient") || scenario.equals("timeout") || scenario.equals("refused")) {
                assertThat(output).contains("无法确认").doesNotContain("72小时", "第12号", "笔误");
                assertThat(legacyCalls.get()).isZero();
                assertThat(miniCalls.get()).isZero();
            } else if (scenario.equals("confirmation") || scenario.equals("rejected")) {
                assertThat(output).contains("NEED_CLARIFICATION", scenario.equals("confirmation") ? "请确认您的问题" : "请确认是否取消")
                        .doesNotContain("无法确认", "法规答案");
                assertThat(legacyCalls.get()).isZero();
                assertThat(miniCalls.get()).isZero();
            } else if (role.equals("viewer")) {
                assertThat(legacyCalls.get()).isEqualTo(1);
                if (scenario.equals("veto_nohit")) assertThat(output).contains(LEGACY);
            } else {
                assertThat(miniCalls.get()).isEqualTo(1);
                assertThat(legacyCalls.get()).isZero();
                assertThat(output).contains("洗手并擦干");
            }
            assertThat(kbCalls.get()).isEqualTo(scenario.equals("off") || scenario.equals("refused") || scenario.equals("confirmation") || scenario.equals("rejected") ? 0 : 1);
        } finally {
            server.stop(0);
        }
    }
}
