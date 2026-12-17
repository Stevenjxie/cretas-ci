package com.cretas.aims.service.execution;

import com.cretas.aims.ai.audit.AiTurnAuditRowWriter;
import com.cretas.aims.ai.audit.AiTurnTraceCleanupFilter;
import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.ai.dto.ChatMessage;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.AIAuditLog;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.AIAuditLogRepository;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** HTTP routes, real turn collection and writer, with model transport and repository at the test boundaries. */
class AiTurnAuditWiringContractTest {
    private static final String EXECUTE = "/api/mobile/F-AUDIT/ai-intents/execute";
    private static final String TOOL = "production_batch_count";
    private static final String MARKER = "918273";
    private static final String READ_RESULT = "{\"success\":true,\"data\":{\"count\":" + MARKER + "}}";
    private static final String INTENT = "PRODUCTION_BATCH_COUNT_QUERY";
    private static final String DENIAL = "当前账号没有生产计划查看权限。";
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private final LinkedBlockingQueue<AIAuditLog> rows = new LinkedBlockingQueue<>();
    private MockWebServer python;
    private MockMvc mvc;
    private SseStreamingService stream;

    @BeforeEach
    void setUp() throws Exception {
        python = new MockWebServer();
        python.start();
        String pythonUrl = python.url("/").toString().replaceFirst("/$", "");
        PythonLLMClient llm = new PythonLLMClient(pythonUrl, new OkHttpClient(), JSON);
        ToolDispatchService dispatch = new ToolDispatchService(null, JSON, null, null, null,
                null, null, null, null);
        ToolExecutor tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn(TOOL);
        when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(tool.execute(any(), any())).thenAnswer(call -> {
            Map<?, ?> context = call.getArgument(1);
            if (context.containsKey("toolResult")) return JSON.writeValueAsString(context.get("toolResult"));
            if (context.containsKey("failure")) {
                return JSON.writeValueAsString(Map.of("success", false, "errorCode", context.get("failure"),
                        "error", "invalid period, private@example.test"));
            }
            return Boolean.TRUE.equals(context.get("deny"))
                    ? JSON.writeValueAsString(Map.of("success", false, "errorCode", 403, "error", DENIAL))
                    : READ_RESULT;
        });
        AIIntentConfig intent = AIIntentConfig.builder().intentCode(INTENT).toolName(TOOL).build();

        AIAuditLogRepository repository = mock(AIAuditLogRepository.class);
        when(repository.saveAndFlush(any(AIAuditLog.class))).thenAnswer(call -> {
            AIAuditLog row = call.getArgument(0);
            rows.add(row);
            return row;
        });
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(transactions.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        AiTurnAuditRowWriter writer = new AiTurnAuditRowWriter(repository, transactions);

        stream = spy(new SseStreamingService(null, null, null, null, JSON, null, null, null, null, null));
        ReflectionTestUtils.setField(stream, "turnAuditRowWriter", writer);
        // Stub routing at the recognized intent. The HTTP/SSE emitter, LLM transport, tool invocation,
        // tool JSON to terminal status mapping and audit collection are real.
        doAnswer(call -> {
            SseEmitter emitter = call.getArgument(0);
            IntentExecuteRequest input = call.getArgument(2);
            boolean earlyDenial = Boolean.TRUE.equals(input.getContext().get("earlyDenial"));
            IntentExecuteResponse answer;
            if (input.getContext().containsKey("fixtureReply")) {
                var matcher = new com.cretas.aims.client.PythonAiMatcherClient(
                        new org.springframework.web.client.RestTemplate(), pythonUrl, "fixture");
                matcher.match(com.cretas.aims.dto.intent.PythonIntentMatchRequest.builder()
                        .factoryId("F-AUDIT").query(input.getUserInput()).build());
                if (Boolean.TRUE.equals(input.getContext().get("fixtureTool"))) {
                    var invocation = ToolInvocationEntry.Invocation.of(
                                    ToolInvocationEntry.Site.TOOL_DISPATCH_B, tool, new ToolCall(), input.getContext())
                            .readOnly(new WriteGuardService()).role(Optional::empty);
                    ToolInvocationEntry.invoke(invocation);
                }
                boolean resolvedOnly = Boolean.TRUE.equals(input.getContext().get("fixtureResolvedOnly"));
                if (resolvedOnly) stream.noteStreamedIntent(emitter, INTENT);
                answer = IntentExecuteResponse.builder().intentCode(resolvedOnly ? null : INTENT).status((String) input.getContext().getOrDefault("fixtureStatus", "COMPLETED"))
                        .message((String) input.getContext().get("fixtureReply")).build();
            } else if (earlyDenial) {
                answer = IntentExecuteResponse.builder().status("NO_PERMISSION").intentCode(INTENT).message(DENIAL).build();
            } else {
                var completion = llm.chatCompletionWithTools(List.of(ChatMessage.user(input.getUserInput())),
                        List.of(), "auto");
                assertThat(completion.hasError()).isFalse();
                var invocation = ToolInvocationEntry.Invocation.of(
                                ToolInvocationEntry.Site.TOOL_DISPATCH_B, tool, new ToolCall(), input.getContext())
                        .readOnly(new WriteGuardService()).role(Optional::empty);
                boolean cacheHit = Boolean.TRUE.equals(input.getContext().get("cacheHit"));
                try {
                    String result = cacheHit ? ToolInvocationEntry.replayRead(invocation, READ_RESULT)
                            : ToolInvocationEntry.invoke(invocation);
                    answer = dispatch.parseToolResultToResponse(result, intent);
                } catch (ToolInvocationEntry.Refused refused) {
                    answer = ReflectionTestUtils.invokeMethod(dispatch, "invocationRefusal", tool, intent, refused);
                }
                if (cacheHit) {
                    org.mockito.Mockito.verify(tool, org.mockito.Mockito.never()).execute(any(), any());
                }
                if (Boolean.TRUE.equals(input.getContext().get("wrapped"))) {
                    answer.setStatus("SUCCESS");
                }
            }
            stream.sendSseEvent(emitter, "result", answer);
            stream.sendSseEvent(emitter, "complete", Map.of("status", answer.getStatus()));
            stream.completeStream(emitter);
            return null;
        }).when(stream).executeStreamAsync(any(), anyString(), any(), any(), any(), any());

        IntentExecutionOrchestrator orchestrator = mock(IntentExecutionOrchestrator.class);
        IntentExecutorServiceImpl executor = new IntentExecutorServiceImpl(orchestrator, stream,
                mock(MultiIntentExecutionService.class), mock(ConversationMemoryService.class));
        ReflectionTestUtils.setField(executor, "turnAuditRowWriter", writer);
        ReflectionTestUtils.setField(executor, "streamTurnCollector", new StreamTurnCollector(stream, orchestrator));

        JwtUtil jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test")).thenReturn(31L);
        when(jwt.getRoleFromToken("test")).thenReturn("warehouse_mgr");
        var controller = new AIIntentConfigController(null, executor, null, null, null, jwt, null);
        mvc = MockMvcBuilders.standaloneSetup(controller).addFilters(new AiTurnTraceCleanupFilter()).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        stream.destroy();
        python.shutdown();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reportsExactToolCallUsage(boolean sse) throws Exception {
        enqueueCompletion("""
                {"model":"deepseek-v4.1-flash","usage":{"prompt_tokens":588,"completion_tokens":42,"total_tokens":630}}
                """);
        AIAuditLog row = execute(sse, Map.of(), "SUCCESS");
        assertThat(row.getErrorMessage()).isNull();
        assertThat(row.getIsSuccess()).isTrue();
        assertThat(row.getToolCalls()).contains("\"status\":\"OK\"");
        assertThat(row.getInputTokens()).isEqualTo(588);
        assertThat(row.getOutputTokens()).isEqualTo(42);
        assertThat(row.getModelProvider()).isEqualTo("deepseek");
        assertThat(row.getModelName()).isEqualTo("deepseek-v4.1-flash");
        assertThat(python.takeRequest(2, TimeUnit.SECONDS).getPath()).isEqualTo("/api/llm/tool-call");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unreportedTokensStayNull(boolean sse) throws Exception {
        enqueueCompletion("""
                {"model":"deepseek-v4.1-flash"}
                """);
        AIAuditLog row = execute(sse, Map.of(), "SUCCESS");
        assertThat(row.getErrorMessage()).isNull();
        assertThat(row.getIsSuccess()).isTrue();
        assertThat(row.getInputTokens()).isNull();
        assertThat(row.getOutputTokens()).isNull();
        assertThat(python.takeRequest(2, TimeUnit.SECONDS).getPath()).isEqualTo("/api/llm/tool-call");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void permissionDeniedBeforeAnyToolIsAnUnsuccessfulTurn(boolean sse) throws Exception {
        AIAuditLog row = execute(sse, Map.of("earlyDenial", true), "NO_PERMISSION");
        assertThat(row.getIsSuccess()).isFalse();
        assertThat(row.getErrorMessage()).isEqualTo("NO_PERMISSION").doesNotContain(DENIAL);
        assertThat(row.getToolCalls()).isNull();
        assertThat(row.getInputTokens()).isNull();
        assertThat(row.getOutputTokens()).isNull();
        assertThat(row.getModelProvider()).isNull();
        assertThat(row.getModelName()).isNull();
        assertThat(python.getRequestCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void businessPermissionDenialAgreesWithTerminalStatusAndToolAudit(boolean sse) throws Exception {
        enqueueCompletion("""
                {"model":"deepseek-v4.1-flash","usage":{"prompt_tokens":588,"completion_tokens":42}}
                """);
        AIAuditLog row = execute(sse, Map.of("deny", true), "PERMISSION_DENIED");
        assertThat(row.getToolCalls()).contains("\"tool\":\"" + TOOL + "\"", "\"status\":\"REFUSED_PERMISSION\"");
        assertThat(row.getIsSuccess()).isFalse();
        assertThat(row.getErrorMessage()).isEqualTo("PERMISSION_DENIED").doesNotContain(DENIAL);
        assertThat(row.getInputTokens()).isEqualTo(588);
        assertThat(row.getOutputTokens()).isEqualTo(42);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aWrapperCannotTurnARecordedRefusalIntoAuditSuccess(boolean sse) throws Exception {
        enqueueCompletion("""
                {"model":"test","usage":{"completion_tokens":42}}
                """);
        AIAuditLog row = execute(sse, Map.of("deny", true, "wrapped", true), "SUCCESS");
        assertThat(row.getIsSuccess()).isFalse();
        assertThat(row.getErrorMessage()).contains("REFUSED_PERMISSION");
        assertThat(row.getInputTokens()).isNull();
        assertThat(row.getOutputTokens()).isEqualTo(42);
    }

    static java.util.stream.Stream<Arguments> toolOutcomes() {
        return java.util.stream.Stream.of(false, true).flatMap(sse -> java.util.stream.Stream.of(
                Arguments.of(sse, Map.of("success", false, "errorCode", "403"), "FAILED", "REFUSED_PERMISSION"),
                Arguments.of(sse, Map.of("success", false, "status", "FORBIDDEN"), "FAILED", "REFUSED_PERMISSION"),
                Arguments.of(sse, Map.of("success", false, "code", "FORBIDDEN",
                        "data", Map.of("status", "FORBIDDEN", "code", "FORBIDDEN")), "FAILED", "REFUSED_PERMISSION"),
                Arguments.of(sse, Map.of("success", true, "data", Map.of("denied", true)), "SUCCESS", "REFUSED_PERMISSION"),
                Arguments.of(sse, Map.of("success", true, "data", Map.of("data", Map.of("denied", true))),
                        "SUCCESS", "REFUSED_PERMISSION"),
                Arguments.of(sse, Map.of("success", true, "data", Map.of("data",
                        Map.of("status", "DENIED", "reason", "SELF_ONLY"))), "SUCCESS", "REFUSED_PERMISSION"),
                Arguments.of(sse, Map.of("success", false, "errorCode", 410), "FAILED", "FAILED"),
                Arguments.of(sse, Map.of("success", false, "error", "validation"), "FAILED", "FAILED"),
                Arguments.of(sse, Map.of("success", false, "status", "NEED_MORE_INFO"), "NEED_MORE_INFO", "OK"),
                Arguments.of(sse, Map.of("success", true, "data", Map.of("status", "DENIED")), "SUCCESS", "OK")));
    }

    @ParameterizedTest
    @MethodSource("toolOutcomes")
    void auditsToolOutcome(boolean sse, Map<String, Object> body, String terminal, String expected) throws Exception {
        enqueueCompletion("{\"model\":\"test\"}");
        assertToolOutcome(execute(sse, Map.of("toolResult", body), terminal), expected);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void allowedReadExposesMarker(boolean sse, boolean cacheHit) throws Exception {
        enqueueCompletion("{\"model\":\"test\"}");
        assertThat(execute(sse, Map.of("cacheHit", cacheHit), "SUCCESS").getIsSuccess()).isTrue();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "false,true", "true,true"})
    void auditsFinalReadGateRefusal(boolean sse, boolean cacheHit) throws Exception {
        assertReadRefusal(sse, cacheHit, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refusesCachedReadBeforeReplay(boolean sse) throws Exception {
        assertReadRefusal(sse, true, true);
    }

    private void assertReadRefusal(boolean sse, boolean cacheHit, boolean before) throws Exception {
        var previous = ToolInvocationEntry.readPermissionHook();
        var hook = mock(ToolInvocationEntry.ReadPermissionHook.class);
        if (before) {
            when(hook.beforeRead(any(), any(), any())).thenThrow(new IllegalStateException());
        } else {
            when(hook.beforeRead(any(), any(), any())).thenReturn(Optional.empty());
            when(hook.afterRead(any(), any(), any(), any())).thenThrow(new IllegalStateException());
        }
        when(hook.failClosed(any())).thenReturn(true);
        ToolInvocationEntry.installReadPermissionHook(hook);
        try {
            enqueueCompletion("{\"model\":\"test\"}");
            AIAuditLog row = execute(sse, Map.of("cacheHit", cacheHit), "PERMISSION_DENIED");
            org.mockito.Mockito.verify(hook).failClosed(any());
            if (before) {
                org.mockito.Mockito.verify(hook, org.mockito.Mockito.never()).afterRead(any(), any(), any(), any());
            } else {
                org.mockito.Mockito.verify(hook).afterRead(any(), any(), any(), org.mockito.ArgumentMatchers.eq(READ_RESULT));
            }
            assertThat(row.getToolCalls()).doesNotContain(MARKER);
            assertThat(row.getErrorMessage()).doesNotContain(MARKER);
            assertThat(JSON.writeValueAsString(row)).as("all AI_TURN fields").doesNotContain(MARKER);
            assertThat(row.getToolCalls()).contains("\"tool\":\"" + TOOL + "\"");
            assertToolOutcome(row, "REFUSED_PERMISSION");
            assertThat(row.getErrorMessage()).contains("PERMISSION_DENIED");
        } finally {
            ToolInvocationEntry.installReadPermissionHook(previous);
        }
    }

    private void assertToolOutcome(AIAuditLog row, String expected) throws Exception {
        var calls = JSON.readTree(row.getToolCalls());
        assertThat(calls.size()).isEqualTo(1);
        assertThat(calls.get(0).path("status").asText()).isEqualTo(expected);
        assertThat(row.getIsSuccess()).isEqualTo("OK".equals(expected));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedToolRecordsOnlyBusinessCode(boolean sse) throws Exception {
        enqueueCompletion("{\"model\":\"test\"}");
        AIAuditLog row = execute(sse, Map.of("failure", 400), "FAILED");
        assertThat(row.getIsSuccess()).isFalse();
        assertThat(row.getErrorMessage()).isEqualTo("TOOL_ERROR_400");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void untrustedErrorCodeCannotLeakIntoAudit(boolean sse) throws Exception {
        enqueueCompletion("{\"model\":\"test\"}");
        AIAuditLog row = execute(sse, Map.of("failure", "private@example.test"), "FAILED");
        assertThat(row.getIsSuccess()).isFalse();
        assertThat(row.getErrorMessage()).isEqualTo("TOOL_FAILED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void decisionTraceReachesWireLogAndAuditWithoutReplyText(boolean sse) throws Exception {
        enqueueCompletion("""
                {"success":true,"data":{},"corrId":"b879-123","degraded":true,"degradedReason":"ROUTES_EXHAUSTED"}
                """);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiTurnAuditRowWriter.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        var original = logger.getLevel();
        appender.start();
        logger.addAppender(appender);
        try {
            logger.setLevel(ch.qos.logback.classic.Level.INFO);
            String reply = "privateB879📦";
            AIAuditLog row = execute(sse, Map.of("fixtureReply", reply, "fixtureStatus", "NEED_CLARIFICATION", "expectDegraded", true), "NEED_CLARIFICATION");
            assertThat(row.getCorrId()).isEqualTo("b879-123");
            assertThat(row.getDegradedReason()).isEqualTo("ROUTES_EXHAUSTED");
            assertThat(row.getReplyType()).isEqualTo(AIAuditLog.ReplyType.DEGRADED);
            assertThat(row.getReplyLength()).isEqualTo(reply.codePointCount(0, reply.length()));
            assertThat(JSON.writeValueAsString(row)).doesNotContain("privateB879");
            assertThat(appender.list).extracting(e -> e.getFormattedMessage())
                    .anySatisfy(line -> assertThat(line).contains("corr=b879-123", "replyType=DEGRADED", "degradedReason=ROUTES_EXHAUSTED"))
                    .allSatisfy(line -> assertThat(line).doesNotContain("privateB879"));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(original);
            appender.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveredExecutionSuppressesNoticeButKeepsDiagnostic(boolean sse) throws Exception {
        enqueueCompletion("""
                {"success":true,"data":{},"corrId":"b879-recovered","degraded":true,"degradedReason":"ROUTES_EXHAUSTED"}
                """);
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(AiTurnAuditRowWriter.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            AIAuditLog row = execute(sse, Map.of("fixtureReply", "recovered", "fixtureTool", true), "COMPLETED");
            assertThat(row.getReplyType()).isEqualTo(AIAuditLog.ReplyType.EXECUTED);
            assertThat(row.getDegradedReason()).isEqualTo("ROUTES_EXHAUSTED");
            assertThat(row.getToolCalls()).contains("\"status\":\"OK\"");
            assertThat(appender.list).extracting(e -> e.getFormattedMessage())
                    .anySatisfy(line -> assertThat(line).contains("replyType=EXECUTED", "degradedReason=ROUTES_EXHAUSTED"));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void normalExecutionHasNoNoticeOrDiagnostic(boolean sse) throws Exception {
        enqueueCompletion("{\"success\":true,\"data\":{},\"corrId\":\"b879-normal\"}");
        AIAuditLog row = execute(sse, Map.of("fixtureReply", "normal"), "COMPLETED");
        assertThat(row.getReplyType()).isEqualTo(AIAuditLog.ReplyType.EXECUTED);
        assertThat(row.getDegradedReason()).isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveredResolvedIntentWithoutReplyCodeIsExecuted(boolean sse) throws Exception {
        enqueueCompletion("""
                {"success":true,"data":{},"corrId":"b879-resolved","degraded":true,"degradedReason":"ROUTES_EXHAUSTED"}
                """);
        AIAuditLog row = execute(sse, Map.of("fixtureReply", "recovered", "fixtureTool", true,
                "fixtureResolvedOnly", true), "COMPLETED");
        assertThat(row.getReplyType()).isEqualTo(AIAuditLog.ReplyType.EXECUTED);
        assertThat(row.getDegradedReason()).isEqualTo("ROUTES_EXHAUSTED");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void blankReplyEvenOnSuccessIsEmpty(boolean sse) throws Exception {
        enqueueCompletion("""
                {"success":true,"data":{},"corrId":"b879-456"}
                """);
        AIAuditLog row = execute(sse, Map.of("fixtureReply", ""), "COMPLETED");
        assertThat(row.getCorrId()).isEqualTo("b879-456");
        assertThat(row.getReplyType()).isEqualTo(AIAuditLog.ReplyType.EMPTY);
        assertThat(row.getReplyLength()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"zh-CN", "en-US", "it-IT"})
    void timeoutUsesLocalizedNoticeOnlyForTypedTimeout(String lang) {
        var trace = new com.cretas.aims.ai.audit.AiDecisionTrace();
        var reply = new IntentExecuteResponse();
        trace.checkTimeout(new IllegalStateException("timeout"));
        trace.label(reply);
        assertThat(reply.getDegraded()).isNull();
        trace.checkTimeout(new RuntimeException(new java.net.SocketTimeoutException()));
        trace.label(reply);
        assertThat(reply.getDegraded()).isTrue();
        assertThat(reply.getDegradedReason()).isEqualTo("FALLBACK_TIMEOUT");
        assertThat(com.cretas.aims.i18n.AiOutputLanguage.degradedNotice(lang)).contains(switch (lang) {
            case "en-US" -> "Retry";
            case "it-IT" -> "Riprova";
            default -> "重试";
        });
    }

    @org.junit.jupiter.api.Test
    void breakerOpenIsRecordedAsDecisionFailure() {
        var trace = new com.cretas.aims.ai.audit.AiDecisionTrace();
        var breaker = io.github.resilience4j.circuitbreaker.CircuitBreaker.ofDefaults("test");
        trace.checkTimeout(io.github.resilience4j.circuitbreaker.CallNotPermittedException.createCallNotPermittedException(breaker));
        var reply = IntentExecuteResponse.builder().status("NEED_CLARIFICATION").message("clarify").build();
        trace.label(reply);
        assertThat(reply.getDegradedReason()).isEqualTo("BREAKER_OPEN");
    }

    private void enqueueCompletion(String body) {
        python.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                .setHeader("X-LLM-Provider", "deepseek").setBody(body));
    }

    private AIAuditLog execute(boolean sse, Map<String, Object> context, String expectedStatus) throws Exception {
        var result = mvc.perform(post(sse ? EXECUTE + "/stream" : EXECUTE)
                .header("Authorization", "Bearer test")
                .contentType(MediaType.APPLICATION_JSON)
                .content(JSON.writeValueAsString(Map.of("userInput", "生产批次有多少", "context", context))));
        if (sse) {
            MvcResult pending = result.andExpect(request().asyncStarted()).andReturn();
            pending.getAsyncResult(10_000);
            result = mvc.perform(asyncDispatch(pending)).andExpect(content().string(containsString("event:complete")));
        }
        result.andExpect(status().isOk());
        if (context.get("fixtureReply") instanceof String reply) {
            String wire = result.andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            if (!Boolean.TRUE.equals(context.get("expectDegraded"))) assertThat(wire).doesNotContain("\"degraded\":true", "degradedNotice");
            else assertThat(wire).contains("\"degraded\":true", "ROUTES_EXHAUSTED", "degradedNotice", "AI 服务降级");
        }
        if (context.containsKey("cacheHit")) {
            var body = assertThat(result.andReturn().getResponse().getContentAsString()).as(sse ? "SSE stream" : "/execute body");
            if ("SUCCESS".equals(expectedStatus)) {
                body.contains(MARKER);
            } else {
                body.doesNotContain(MARKER);
            }
        }
        if (sse) {
            result.andExpect(content().string(containsString("\"status\":\"" + expectedStatus + "\"")));
        } else {
            result.andExpect(jsonPath("$.data.status").value(expectedStatus));
        }
        AIAuditLog row = rows.poll(10, TimeUnit.SECONDS);
        assertThat(row).isNotNull();
        assertThat(row.getQuestionType()).isEqualTo("AI_TURN");
        assertThat(row.getFactoryId()).isEqualTo("F-AUDIT");
        assertThat(row.getIntentCode()).isEqualTo(INTENT);
        if (sse) {
            stream.destroy();
            assertThat(stream.getSseExecutor().awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(rows).isEmpty();
        return row;
    }
}
