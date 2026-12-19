package com.cretas.aims.service.execution;

import com.cretas.aims.ai.capability.FactoryCapabilityPackRegistry;
import com.cretas.aims.ai.capability.FactoryCapabilityPackRoutingPolicy;
import com.cretas.aims.ai.capability.FactoryCapabilityPackSelector;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.report.ReportSalesMarginSummaryTool;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.client.PythonServiceCircuitBreaker;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.config.IntentSlotConfiguration;
import com.cretas.aims.config.smartbi.PythonSmartBIConfig;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.cache.SemanticCacheHit;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.python.PythonGeneralAnalysisResponse;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.intent.IntentPreviewToken;
import com.cretas.aims.entity.conversation.ConversationSession;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.entity.smartbi.enums.UploadStatus;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.conversation.ConversationSessionRepository;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.AnalysisRouterService;
import com.cretas.aims.service.ConversationService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.SemanticCacheService;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.ConversationServiceImpl;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.cretas.aims.service.impl.SlotFillingServiceImpl;
import com.cretas.aims.service.intent.AiLevelIntentCachePolicy;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.production.PendingProductionCost;
import com.cretas.aims.service.reports.OperatingReportGrossMarginQuery;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.SocketPolicy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockAsyncContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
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
 * B355-S1A: 上传表单一入口, 跑在 App / Web 实际走的流式入口 {@code executeStreamAsync} 上 (不是只测入口服务)。
 *
 * <p>真的: SseStreamingService、UploadAnalysisEntryService、UploadRecognitionScope、ConversationServiceImpl (选项会话 / 续轮)、
 * SlotFillingServiceImpl、ConversationTaskStateService。桩 (只替最外层): 识别 (aiIntentService)、工具分发、上传库、
 * Python 上传流 (PythonSmartBIClient)、会话表 (内存 map)。构造法抄自 {@link ReportWorkChoiceReplyStreamEntryContractTest}。
 *
 * <p>守的行为: ① 挂起报工的回复 (「1」/「继续报工」/「下一页」) 不进上传入口, 上传验证 / 上传流 / 识别都是 0 次;
 * ② 选系统能力 = 识别恰好 1 次、原流程用这一次结果; 选上传 = chunk/charts 先于终态、终态恰好 1 个;
 * ③ 归属失败 = 识别与上传流零调用; ④ 伪造 intentCode / 开关关 / 旧客户端不进新入口;
 * ⑤ 先问时有「分析已选的表」按钮, 点选 (按钮 / 「1」) 按选项会话里存的 uploadId 重验后进上传流, 不信客户端 id。
 */
public class UploadAnalysisEntryStreamContractTest {

    private static final String F = "F006";
    private static final long USER = 1686L;
    private static final String ROLE = "operator";
    private static final long UPLOAD_ID = 77L;
    private static final String QUESTION = "各产品的销售额占比";
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private static IntentExecuteRequest.IntentExecuteRequestBuilder newContract(String input) {
        return IntentExecuteRequest.builder().userInput(input)
                .contractVersion(1).uploadId(UPLOAD_ID).sourceScope("current_upload");
    }

    @Test
    void timeoutDuringResultWriteCompletesDeliveredResultBeforeClosing() throws Exception {
        var service = new Harness(false).service;
        var emitter = mock(SseEmitter.class);
        var cancellation = new com.cretas.aims.ai.client.F006BossQuestionClient.Cancellation();
        Object lifecycle = ReflectionTestUtils.invokeMethod(service, "registerStreamLifecycle", emitter, cancellation);
        var cancelled = new CountDownLatch(1);
        var call = mock(okhttp3.Call.class);
        doAnswer(inv -> { cancelled.countDown(); return null; }).when(call).cancel();
        cancellation.attach(call);
        var frames = new StringBuilder();
        var timeout = new FutureTask<Void>(() -> {
            ReflectionTestUtils.invokeMethod(service, "streamTimeout", emitter, "session", System.currentTimeMillis());
            return null;
        });
        doAnswer(inv -> {
            SseEmitter.SseEventBuilder frame = inv.getArgument(0);
            String wire = frame.build().stream().map(part -> String.valueOf(part.getData()))
                    .collect(java.util.stream.Collectors.joining());
            if (wire.contains("event:result")) {
                Thread.ofVirtual().start(timeout);
                assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
            }
            frames.append(wire);
            return null;
        }).when(emitter).send(any(SseEmitter.SseEventBuilder.class));
        doAnswer(inv -> { frames.append("[closed]"); return null; }).when(emitter).complete();
        // Force the worker to win every lock reacquisition, including trace cleanup.
        synchronized (lifecycle) {
            ReflectionTestUtils.invokeMethod(service, "streamTerminalResponse", emitter,
                    IntentExecuteResponse.builder().status("COMPLETED").formattedText("delivered").build(),
                    System.currentTimeMillis());
            ((Map<?, ?>) ReflectionTestUtils.getField(service, "lastStreamedResult")).remove(emitter);
        }
        timeout.get(2, TimeUnit.SECONDS);
        assertThat(frames.toString()).containsOnlyOnce("event:result").containsOnlyOnce("event:complete")
                .containsOnlyOnce("[closed]").containsSubsequence("event:result", "event:complete",
                        "fullContent", "delivered", "[closed]").doesNotContain("FAILED", "event:error");
    }

    @Test
    void uploadTransportCancelsAQuietUpstreamOnTimeoutAndDisconnect() throws Exception {
        for (String signal : List.of("blockedEvent", "blockedTimeout", "timeout", "error", "heartbeat", "blockedHeartbeat")) {
            try (var upstream = new MockWebServer()) {
                var h = new Harness(false);
                var breaker = h.useHttpUpstream(upstream);
                upstream.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE));
                h.recognizes(h.pickUpload(false));
                var executor = mock(ExecutorService.class);
                ReflectionTestUtils.setField(h.service, "sseExecutor", executor);
                try {
                    var brokenPipe = new AtomicBoolean();
                    var writeFailed = new AtomicBoolean();
                    var writeEntered = new CountDownLatch(1);
                    var releaseWrite = new CountDownLatch(1);
                    var blockWrite = new AtomicBoolean();
                    MvcResult initial = submit(h.mvc(breakableSocket(brokenPipe, writeFailed, () -> {
                        if (blockWrite.compareAndSet(true, false)) {
                            writeEntered.countDown();
                            try {
                                releaseWrite.await();
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(interrupted);
                            }
                        }
                    })),
                            newContract(QUESTION).build());
                    var captured = ArgumentCaptor.forClass(Runnable.class);
                    verify(executor).execute(captured.capture());
                    var worker = new FutureTask<Void>(captured.getValue(), null);
                    Thread.ofVirtual().start(worker);
                    try {
                        assertThat(upstream.takeRequest(5, TimeUnit.SECONDS)).isNotNull();
                        // Control: a quiet but connected downstream leaves the HTTP read active.
                        assertThat(worker.isDone()).isFalse();
                        boolean blockedEvent = "blockedEvent".equals(signal);
                        if (blockedEvent || "blockedHeartbeat".equals(signal) || "blockedTimeout".equals(signal)) {
                            blockWrite.set(true);
                            FutureTask<Void> event = null;
                            if (blockedEvent) {
                                var streams = (Map<?, ?>) ReflectionTestUtils.getField(h.service, "streamLifecycles");
                                assertThat(streams).hasSize(1);
                                var emitter = (SseEmitter) streams.keySet().iterator().next();
                                event = new FutureTask<>(() -> {
                                    h.service.sendSseEvent(emitter, "progress", Map.of("step", "reading"));
                                    return null;
                                });
                                Thread.ofVirtual().start(event);
                                assertThat(writeEntered.await(2, TimeUnit.SECONDS)).isTrue();
                            } else if ("blockedHeartbeat".equals(signal)) {
                                assertThat(writeEntered.await(8, TimeUnit.SECONDS)).isTrue();
                            }
                            assertThat(worker.isDone()).isFalse();
                            var context = (MockAsyncContext) initial.getRequest().getAsyncContext();
                            var timeout = new FutureTask<Void>(() -> {
                                for (var listener : context.getListeners()) listener.onTimeout(new AsyncEvent(context));
                                return null;
                            });
                            Thread.ofVirtual().start(timeout);
                            try {
                                assertThat(writeEntered.await(2, TimeUnit.SECONDS)).isTrue();
                                // The servlet may still be draining the write, but the Python read must be gone.
                                worker.get(2, TimeUnit.SECONDS);
                            } finally {
                                releaseWrite.countDown();
                                if (event != null) event.get(2, TimeUnit.SECONDS);
                                timeout.get(2, TimeUnit.SECONDS);
                            }
                        } else if ("heartbeat".equals(signal)) {
                            brokenPipe.set(true);
                        } else {
                            var context = (MockAsyncContext) initial.getRequest().getAsyncContext();
                            for (var listener : context.getListeners()) {
                                if ("timeout".equals(signal)) listener.onTimeout(new AsyncEvent(context));
                                else listener.onError(new AsyncEvent(context, new IOException("client disconnected")));
                            }
                        }
                        worker.get("heartbeat".equals(signal) ? 8 : 2, TimeUnit.SECONDS);
                        assertThat(writeFailed.get()).isEqualTo("heartbeat".equals(signal));
                        assertThat(breaker.getMetrics()).containsEntry("totalFailures", 0L);
                        String wire = initial.getResponse().getContentAsString(StandardCharsets.UTF_8);
                        if (blockedEvent || "timeout".equals(signal) || "blockedTimeout".equals(signal) || "blockedHeartbeat".equals(signal)) {
                            assertThat(wire).containsOnlyOnce("event:result").containsOnlyOnce("event:complete")
                                    .containsSubsequence("event:result", "超时", "event:complete");
                            if (blockedEvent) {
                                assertThat(wire).containsSubsequence("event:progress", "reading", "event:result");
                            } else if ("blockedHeartbeat".equals(signal)) {
                                assertThat(wire).containsSubsequence(":keepalive", "event:result");
                            }
                        } else {
                            assertThat(wire).doesNotContain("event:result", "event:complete");
                        }
                    } finally {
                        releaseWrite.countDown();
                        worker.cancel(true);
                    }
                } finally {
                    h.service.destroy();
                }
            }
        }
    }

    private static Filter breakableSocket(AtomicBoolean disconnected, AtomicBoolean observedWriteFailure,
                                          Runnable beforeWrite) {
        return (request, response, chain) -> chain.doFilter(request,
                new HttpServletResponseWrapper((HttpServletResponse) response) {
                    @Override
                    public ServletOutputStream getOutputStream() throws IOException {
                        var out = super.getOutputStream();
                        return new ServletOutputStream() {
                            @Override public boolean isReady() { return out.isReady(); }
                            @Override public void setWriteListener(WriteListener listener) { out.setWriteListener(listener); }
                            @Override public void write(int value) throws IOException {
                                beforeWrite.run();
                                if (disconnected.get()) {
                                    observedWriteFailure.set(true);
                                    throw new IOException("broken pipe");
                                }
                                out.write(value);
                            }
                        };
                    }
                });
    }

    @Test
    void uploadWithoutRetryTicketDoesNotEmitTheRecognitionTicket() throws Exception {
        verifyUploadRetryTicket(false);
    }

    @Test
    void forwardsOnlyTheUpstreamRetryTicketWhenItIsPresent() throws Exception {
        verifyUploadRetryTicket(true);
    }

    private void verifyUploadRetryTicket(boolean issued) throws Exception {
        String ticket = "01234567-89ab-cdef-0123-456789abcdef." + "a".repeat(64);
        try (var upstream = new MockWebServer()) {
            var h = new Harness(false);
            h.useHttpUpstream(upstream);
            var policy = mock(AiLevelIntentCachePolicy.class);
            when(policy.bypassLegacyCache(F)).thenReturn(true);
            ReflectionTestUtils.setField(h.service, "levelPolicy", policy);
            var matcher = new PythonAiMatcherClient(new RestTemplate(), upstream.url("/").toString().replaceFirst("/$", ""),
                    "test-only");
            when(h.aiIntentService.recognizeIntentWithConfidence(
                    anyString(), eq(F), eq(3), any(), eq(ROLE), any(), any(), any(), any()))
                    .thenAnswer(inv -> matcher.match(PythonIntentMatchRequest.builder()
                            .query(inv.getArgument(0)).factoryId(F).build()));
            try {
                String dataSource = "event: data_source\ndata: {\"uploadId\":77}\n\n";
                String done = "event: done\ndata: {\"success\":true,\"answer\":\"来自已选表\"}\n\n";
                var mvc = h.mvc();
                upstream.enqueue(new MockResponse().setHeader("Content-Type", "application/json")
                        .setHeader("X-AI-Turn-Id", ticket)
                        .setBody(JSON.writeValueAsString(Map.of("success", true, "data", h.pickUpload(false)))));
                String aiTurn = "event: ai_turn\ndata: {\"turnId\":\"" + ticket + "\"}\n\n";
                upstream.enqueue(new MockResponse().setHeader("Content-Type", "text/event-stream")
                        .setBody((issued ? aiTurn : "") + dataSource + done));
                String wire = completedWire(mvc, newContract(QUESTION).build());
                assertThat(wire).containsOnlyOnce("event:result").containsOnlyOnce("event:complete")
                        .contains("event:data_source", "来自已选表");
                if (issued) {
                    assertThat(wire).containsOnlyOnce("event:ai_turn").containsOnlyOnce(ticket);
                    assertThat(wire.indexOf("event:ai_turn")).isLessThan(wire.indexOf("event:result"));
                } else {
                    assertThat(wire).doesNotContain("event:ai_turn", ticket);
                }
                assertThat(upstream.getRequestCount()).isEqualTo(2);
            } finally {
                h.service.destroy();
            }
        }
    }

    @Test
    void serverForceFlagStillHonorsClarificationForWriteAndFactoryReadDecision() throws Exception {
        var h = new Harness(false);
        // JSON cannot set this internal flag. Exercise the same flag set by internal callers.
        doAnswer(inv -> {
            inv.<IntentExecuteRequest>getArgument(1).setForceExecute(true);
            return inv.callRealMethod();
        }).when(h.service).executeStream(eq(F), any(), eq(USER), eq(ROLE));
        try {
            var mvc = h.mvc();
            var input = IntentExecuteRequest.builder().userInput(QUESTION).build();
            h.recognizes(h.pickSystem().toBuilder().bestMatch(h.complete).requiresConfirmation(true).build());
            assertThat(completedWire(mvc, input)).contains("\"status\":\"NEED_CLARIFICATION\"");
            verify(h.toolDispatchService, never()).executeWithTool(eq(h.completeTool), anyString(), any(),
                    eq(h.complete), eq(USER), eq(ROLE), any());

            h.recognizes(h.pickSystem().toBuilder().requiresConfirmation(true).build());
            assertThat(completedWire(mvc, input)).contains("\"status\":\"NEED_CLARIFICATION\"");
            verify(h.toolDispatchService, never()).executeWithTool(eq(h.queryTool), anyString(), any(),
                    eq(h.query), eq(USER), eq(ROLE), any());

            h.recognizes(h.pickSystem());
            assertThat(completedWire(mvc, input)).contains("\"status\":\"COMPLETED\"");
            verify(h.toolDispatchService).executeWithTool(eq(h.queryTool), eq(F), any(),
                    eq(h.query), eq(USER), eq(ROLE), any());
        } finally {
            h.service.destroy();
        }
    }

    @Test
    void completeWriteWithServerForceStillNeedsAClaimedConfirmation() throws Exception {
        var h = new Harness(false);
        var guard = new WriteGuardService();
        var dispatch = new ToolDispatchService(h.toolRegistry, JSON, mock(DashScopeClient.class),
                mock(ToolCallRedundancyService.class), null, null, null, null,
                mock(ParameterExtractionLearningService.class));
        var rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", guard);
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission",
                ReflectionTestUtils.getField(h.service, "writeConversationAdmission"));
        ReflectionTestUtils.setField(h.service, "toolDispatchService", dispatch);
        ReflectionTestUtils.setField(h.service, "frontlineWriteGrants", h.allowedWriteGrants());
        when(h.toolRegistry.isToolEnabledForFactory(F, h.completeTool.getToolName())).thenReturn(true);
        when(h.completeTool.supportsPreview()).thenReturn(true);
        when(h.completeTool.getVersion()).thenReturn("1.0.0");
        when(h.completeTool.preview(any(), anyMap()))
                .thenReturn("{\"success\":true,\"currentValues\":{\"status\":\"OPEN\"}}");
        when(h.completeTool.execute(any(), anyMap())).thenReturn("{\"success\":true,\"message\":\"工序已完成\"}");
        h.recognizes(h.pickSystem().toBuilder().bestMatch(h.complete).build());
        doAnswer(inv -> {
            inv.<IntentExecuteRequest>getArgument(1).setForceExecute(true);
            return inv.callRealMethod();
        }).when(h.service).executeStream(eq(F), any(), eq(USER), eq(ROLE));

        var tokens = mock(PreviewTokenService.class);
        var orchestrator = new IntentExecutionOrchestrator(h.aiIntentService, null, null, null, h.conversations,
                null, JSON, null, null, null, null, h.toolRegistry, null, null, null, null, null,
                dispatch, null, null);
        ReflectionTestUtils.setField(orchestrator, "previewTokenService", tokens);
        ReflectionTestUtils.setField(orchestrator, "writeGuardService", guard);
        ReflectionTestUtils.setField(orchestrator, "writeConversationAdmission",
                ReflectionTestUtils.getField(h.service, "writeConversationAdmission"));
        ReflectionTestUtils.setField(orchestrator, "businessTypeGate", mock(BusinessTypeGate.class));
        FactoryAnalysisTestMetadata.bindNamedFactories(orchestrator);

        String digest = "a".repeat(64);
        String proof = "local-confirmation-token";
        String claim = "local-claim";
        var params = Map.<String, Object>of("taskId", 101, "actualQuantity", 100);
        var token = IntentPreviewToken.builder().token(proof).factoryId(F).tenantId(F).userId(USER)
                .intentCode(h.complete.getIntentCode()).toolName(h.completeTool.getToolName())
                .descriptorVersion("1.0.0").executionMode(ToolExecutionMode.EXECUTE)
                .status(IntentPreviewToken.TokenStatus.EXECUTING).claimId(claim)
                .expiresAt(LocalDateTime.now().plusMinutes(2)).currentValues("{\"status\":\"OPEN\"}").build();
        when(tokens.claimToken(proof, F, USER, digest))
                .thenReturn(PreviewTokenService.ClaimResult.success(token, claim, params));
        when(tokens.resolveClaim(eq(proof), eq(claim), eq(true), anyString())).thenReturn(true);

        try {
            var mvc = h.mvcWithConfirmation(orchestrator);
            var input = IntentExecuteRequest.builder().userInput("完成101号工序，实际产量100")
                    .mode("OPERATE").context(params).build();
            var wire = completedWire(mvc, input);
            var resultFrame = java.util.regex.Pattern.compile("(?m)^event:result\\Rdata:(.+)$").matcher(wire);
            assertThat(resultFrame.find()).as(wire).isTrue();
            var pending = JSON.readTree(resultFrame.group(1));
            assertThat(pending.path("status").asText()).isEqualTo("WRITE_CONFIRM_REQUIRED");
            assertThat(pending.path("metadata").path("previewParams")).isEqualTo(JSON.valueToTree(params));
            verify(h.completeTool, never()).execute(any(), anyMap());

            String body = mvc.perform(post("/api/mobile/" + F + "/ai-intents/confirm")
                            .header("Authorization", "Bearer test-token")
                            .header("X-Cretas-Confirmation-Token", proof)
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, ROLE))
                            .contentType("application/json").content(JSON.writeValueAsString(Map.of(
                                    "commandDigest", digest, "expiresAt", Instant.now().plusSeconds(120).toString(),
                                    "requestId", "local-request", "idempotencyKey", "local-idempotency"))))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(JSON.readTree(body).path("data").path("status").asText()).isEqualTo("SUCCESS");
            verify(tokens).claimToken(proof, F, USER, digest);
            var toolCall = ArgumentCaptor.forClass(com.cretas.aims.ai.dto.ToolCall.class);
            verify(h.completeTool).execute(toolCall.capture(), anyMap());
            var executed = JSON.readTree(toolCall.getValue().getFunction().getArguments());
            assertThat(executed.path("taskId").asInt()).isEqualTo(101);
            assertThat(executed.path("actualQuantity").asInt()).isEqualTo(100);
        } finally {
            h.service.destroy();
        }
    }

    private static MvcResult submit(MockMvc mvc, IntentExecuteRequest input) throws Exception {
        return mvc.perform(post("/api/mobile/" + F + "/ai-intents/execute/stream")
                        .header("Authorization", "Bearer test-token")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, ROLE))
                        .contentType("application/json").content(JSON.writeValueAsString(input)))
                .andExpect(request().asyncStarted()).andReturn();
    }

    private static String completedWire(MockMvc mvc, IntentExecuteRequest input) throws Exception {
        var initial = submit(mvc, input);
        initial.getAsyncResult(5_000);
        return mvc.perform(asyncDispatch(initial)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- ② 选上传 / 选系统

    @Test
    @DisplayName("识别选了上传表: 识别恰好 1 次且带着已验证的 id; chunk/charts 先于终态, result/complete 各恰好 1 个")
    void uploadPickForwardsChunksAndChartsBeforeExactlyOneTerminal() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.pickUpload(false));

        h.execute(newContract(QUESTION).build());

        assertThat(h.scopeSeenByRecognition.get()).isEqualTo(UPLOAD_ID);
        h.verifyRecognitionCalls(1);
        verify(h.smartBi, times(1)).streamGeneralAnalysis(eq(F), eq(String.valueOf(USER)), eq(ROLE), any(), any());
        assertThat(h.count("result")).isEqualTo(1);
        assertThat(h.count("complete")).isEqualTo(1);
        int firstChunk = h.events.indexOf("chunk");
        int charts = h.events.indexOf("charts");
        int result = h.events.indexOf("result");
        assertThat(firstChunk).isGreaterThanOrEqualTo(0);
        assertThat(charts).isGreaterThan(firstChunk);
        assertThat(result).isGreaterThan(charts);
        IntentExecuteResponse terminal = (IntentExecuteResponse) h.payloads.get(result);
        assertThat(terminal.getIntentCode()).isEqualTo("UPLOAD_ANALYSIS");
        assertThat(terminal.getStatus()).isEqualTo("COMPLETED");
        assertThat(String.valueOf(terminal.getResultData())).contains("pie");
        assertThat(UploadRecognitionScope.current()).isNull();
    }

    @Test
    @DisplayName("识别选了系统能力: 识别恰好 1 次, 上传流 0 次, 原流程用这一次的结果出终态")
    void systemPickKeepsTheOriginalFlowWithTheSameSingleRecognition() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.pickSystem());

        IntentExecuteResponse result = h.execute(newContract("红烧肉还剩多少").build());

        h.verifyRecognitionCalls(1);
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        assertThat(h.scopeSeenByRecognition.get()).isEqualTo(UPLOAD_ID);   // 候选里有上传表, 但决策没选它
        assertThat(result.getIntentCode()).isEqualTo("PROCESS_TASK_QUERY");
        assertThat(h.count("result")).isEqualTo(1);
    }

    @Test
    void q38UsesChartContextInTheSystemReadEntry() throws Exception {
        for (boolean visible : List.of(false, true)) {
            Harness h = new Harness();
            ReflectionTestUtils.setField(h.service, "askChartClient", h.smartBi);
            String sessionId = UUID.randomUUID().toString();
            String question = "上张图里渠道指的是什么？";
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("session_id", sessionId);
            if (visible) {
                context.put("chart", Map.of("dimension", "渠道", "categories", List.of("门店", "网店")));
            }
            when(h.smartBi.analyzeGeneral(eq(F), eq(String.valueOf(USER)), eq(ROLE),
                    any(PythonSmartBIClient.GeneralAnalysisCall.class))).thenAnswer(call -> {
                PythonSmartBIClient.GeneralAnalysisCall request = call.getArgument(3);
                assertThat(request.query()).isEqualTo(question);
                assertThat(request.sessionId()).isEqualTo(sessionId);
                assertThat(request.context()).containsEntry("ask_chart_probe", context);
                return PythonGeneralAnalysisResponse.builder().chartContextHandled(true).success(visible)
                        .answer(visible ? "渠道是门店、网店。" : "上一轮没有生成可见图表。").build();
            });
            IntentExecuteResponse result = h.execute(IntentExecuteRequest.builder()
                    .userInput(question).mode("READ").sessionId(sessionId)
                    .context(Map.of("askChartContext", context)).build());
            System.out.println("Q38 visible=" + visible + " " + result.getStatus() + " " + result.getMessage());
            assertThat(result.getStatus()).isEqualTo(visible ? "COMPLETED" : "NEED_CLARIFICATION");
            assertThat(result.getMessage()).contains(visible ? "门店、网店" : "没有生成可见图表");
            h.verifyRecognitionCalls(0);
        }
    }

    /**
     * 钉住 Java 实际发给 Python 的请求形状: 走真实 PythonSmartBIClient 序列化 (MockWebServer 收包),
     * 与 Python 测试 test_java_sse_ask_chart_probe_body_is_handled 读的是同一份夹具。
     */
    @Test
    void q38ChartProbeWireBodyMatchesTheSharedPythonFixture() throws Exception {
        java.nio.file.Path fixture = java.nio.file.Path.of(
                "..", "..", "python", "tests", "fixtures", "java_ask_chart_probe_request.json");
        JsonNode expected = JSON.readTree(java.nio.file.Files.readString(fixture, java.nio.charset.StandardCharsets.UTF_8));
        okhttp3.mockwebserver.MockWebServer server = new okhttp3.mockwebserver.MockWebServer();
        server.start();
        try {
            com.cretas.aims.config.smartbi.PythonSmartBIConfig config = new com.cretas.aims.config.smartbi.PythonSmartBIConfig();
            config.setEnabled(true);
            config.setUrl(server.url("").toString().replaceAll("/$", ""));
            config.setMaxRetries(1);
            config.setTimeout(5000);
            config.setConnectTimeout(5000);
            PythonSmartBIClient client = new PythonSmartBIClient(config, new okhttp3.OkHttpClient(), new ObjectMapper(),
                    new com.cretas.aims.client.PythonServiceCircuitBreaker(), "test-internal-secret");
            server.enqueue(new okhttp3.mockwebserver.MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("{\"success\":true,\"answer\":\"上张图中「渠道」这一维度的类别是：门店、网店。\","
                            + "\"chartContextHandled\":true}"));

            Harness h = new Harness();
            ReflectionTestUtils.setField(h.service, "askChartClient", client);
            JsonNode probe = expected.path("context").path("ask_chart_probe");
            @SuppressWarnings("unchecked")
            Map<String, Object> askChartContext = JSON.convertValue(probe, LinkedHashMap.class);
            IntentExecuteResponse result = h.execute(IntentExecuteRequest.builder()
                    .userInput(expected.path("query").asText()).mode("READ")
                    .sessionId(expected.path("session_id").asText())
                    .context(Map.of("askChartContext", askChartContext)).build());

            okhttp3.mockwebserver.RecordedRequest sent = server.takeRequest(1, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(sent).isNotNull();
            assertThat(sent.getPath()).isEqualTo("/api/chat/general-analysis");
            JsonNode body = JSON.readTree(sent.getBody().readUtf8());
            System.out.println("Q38 wire body " + body);
            assertThat(body).isEqualTo(expected);
            assertThat(result.getStatus()).isEqualTo("COMPLETED");
            assertThat(result.getMessage()).contains("门店、网店");
            h.verifyRecognitionCalls(0);
        } finally {
            server.shutdown();
        }
    }

    @Test
    void q28BindsSalesChannelAndPeriodThroughTheSystemReadEntry() throws Exception {
        var jdbc = channelSalesFixture();
        var pendingCost = mock(PendingProductionCost.class);
        var source = new OperatingReportGrossMarginQuery(jdbc, pendingCost);
        var period = Map.of("startDate", "2026-10-01", "endDate", "2026-10-31");
        var arguments = new LinkedHashMap<String, Object>(period);
        arguments.put("channel", "门店");
        String question = "只查业务系统：十月门店的销售成本合计多少元？";
        BigDecimal sourceCost = jdbc.queryForObject("""
                SELECT SUM(soi.quantity * soi.cost_unit_price)
                FROM sales_order_items soi
                JOIN sales_orders so ON so.id = soi.sales_order_id
                WHERE so.id = 'B355-SYS-05'
                """, BigDecimal.class);
        assertThat(sourceCost).isEqualByComparingTo("680");
        var wholeFactory = JSON.valueToTree(source.fetch(F, LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)));
        assertThat(wholeFactory.path("summary").path("cost").decimalValue()).isEqualByComparingTo("1340");

        for (boolean uploadEntryEnabled : List.of(false, true)) {
            IntentExecuteResponse result = executeSales(question, arguments, source, true, uploadEntryEnabled);
            JsonNode data = JSON.valueToTree(result.getResultData());
            System.out.println("Q28 uploadEntry=" + uploadEntryEnabled + " -> " + result.getMessage());
            assertThat(data.path("cost").decimalValue()).as(result.getMessage()).isEqualByComparingTo(sourceCost);
            assertThat(data.path("revenue").decimalValue()).isEqualByComparingTo("1200");
            assertThat(data.path("grossProfit").decimalValue()).isEqualByComparingTo("520");
            assertThat(data.path("channel").asText()).isEqualTo("门店");
            assertThat(data.path("period")).isEqualTo(JSON.valueToTree(period));
            assertThat(result.getMessage()).contains("门店", "680.00").doesNotContain("1340");
        }

        IntentExecuteResponse masked = executeSales(question, arguments, source, false, false);
        String maskedData = JSON.valueToTree(masked.getResultData()).toString();
        assertThat(maskedData).doesNotContain("\"cost\"", "\"revenue\"", "\"costedRevenue\"", "\"grossProfit\"", "\"marginRate\"", "\"charts\"");
        assertThat(masked.getMessage()).contains("权限").doesNotContain("680", "1200", "520", "1340");

        var unknownChannel = new LinkedHashMap<>(arguments);
        unknownChannel.put("channel", "未知渠道");
        IntentExecuteResponse noMatch = executeSales(question, unknownChannel, source, true, false);
        assertThat(noMatch.getMessage()).contains("无法核验", "无法计算").doesNotContain("680", "1340");
        assertThat(JSON.valueToTree(noMatch.getResultData()).has("cost")).isFalse();

        jdbc.update("UPDATE canvas_dynamic_field SET status = 'DISABLED' WHERE factory_id = ?", F);
        IntentExecuteResponse missing = executeSales(question, arguments, source, true, false);
        assertThat(missing.getMessage()).contains("无法核验", "无法计算").doesNotContain("680", "1340");
        assertThat(JSON.valueToTree(missing.getResultData()).has("cost")).isFalse();
    }

    @Test
    void q31UsesTheWholeFactorySalesLineContractThroughTheSystemReadEntry() throws Exception {
        String question = "取业务系统的销售额和成本，算出九月全厂毛利金额。";
        LocalDate start = LocalDate.of(2026, 9, 1);
        LocalDate end = LocalDate.of(2026, 9, 30);
        OperatingReportGrossMarginQuery source = mock(OperatingReportGrossMarginQuery.class);
        when(source.fetch(F, start, end)).thenReturn(OperatingReportGrossMarginQuery.payload(List.of(
                Map.of("product_type_id", "sales-sentinel", "product_name", "系统哨兵",
                        "revenue", new BigDecimal("2410"), "costed_revenue", new BigDecimal("2410"),
                        "costed_line_count", 3, "cost", new BigDecimal("1425"))), false));
        IntentExecuteResponse result = executeSales(question,
                Map.of("startDate", start.toString(), "endDate", end.toString()), source, true, false);
        System.out.println(question + " -> " + result.getMessage());
        assertThat(JSON.valueToTree(result.getResultData()).path("grossProfit").decimalValue()).isEqualByComparingTo("985");
        verify(source).fetch(F, start, end);
    }

    private static IntentExecuteResponse executeSales(String question, Map<String, Object> arguments,
            OperatingReportGrossMarginQuery source, boolean canViewPrices, boolean uploadEntryEnabled) throws Exception {
        Harness h = new Harness();
        try {
            when(h.thresholds.getString(eq(F), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), anyString()))
                    .thenReturn(Boolean.toString(uploadEntryEnabled));
            ReportSalesMarginSummaryTool tool = new ReportSalesMarginSummaryTool();
            PriceFieldResponseAdvice prices = mock(PriceFieldResponseAdvice.class);
            when(prices.showsKey(any(), any())).thenReturn(canViewPrices);
            when(prices.showsSpec(any(), any())).thenReturn(canViewPrices);
            // A permissive revenue key alone cannot authorize amounts on the channel path.
            when(prices.showsKey(any(), eq("revenue"))).thenReturn(true);
            ReflectionTestUtils.setField(tool, "marginQuery", source);
            ReflectionTestUtils.setField(tool, "objectMapper", JSON);
            ReflectionTestUtils.setField(tool, "priceView", prices);
            AIIntentConfig selected = Harness.intent("REPORT_SALES_MARGIN_SUMMARY", "销售明细汇总", tool);
            when(h.aiIntentService.getIntentByCode(F, selected.getIntentCode())).thenReturn(Optional.of(selected));
            when(h.aiIntentService.hasPermission(selected.getIntentCode(), ROLE)).thenReturn(true);
            h.recognizes(question, h.pickSystem().toBuilder().userInput(question).bestMatch(selected).build());
            when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            when(h.toolDispatchService.executeWithTool(eq(tool), eq(F), any(), eq(selected), eq(USER), eq(ROLE), any()))
                    .thenAnswer(call -> {
                        JsonNode raw = JSON.readTree(tool.execute(ToolCall.of("sales-test", tool.getToolName(),
                                JSON.writeValueAsString(arguments)), Map.of("factoryId", F, "userId", USER)));
                        return IntentExecuteResponse.builder().intentRecognized(true).intentCode(selected.getIntentCode())
                                .status("COMPLETED").message(raw.path("data").path("message").asText())
                                .resultData(raw.path("data").path("data")).build();
                    });
            IntentExecuteResponse result = h.execute(IntentExecuteRequest.builder().mode("READ")
                    .userInput(question).build());
            JsonNode data = JSON.valueToTree(result.getResultData());
            assertThat(data.path("source").asText()).isEqualTo("sales_order_items");
            assertThat(data.path("grain").asText()).isEqualTo("sales_order_line");
            return result;
        } finally {
            h.service.destroy();
        }
    }

    private static JdbcTemplate channelSalesFixture() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:q28_sales_" + System.nanoTime()
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE", "sa", ""));
        jdbc.execute("CREATE ALIAS jsonb_extract_path_text FOR '"
                + UploadAnalysisEntryStreamContractTest.class.getName() + ".jsonText'");
        jdbc.execute("""
                CREATE TABLE sales_orders (id VARCHAR PRIMARY KEY, factory_id VARCHAR, order_date DATE,
                    status VARCHAR, deleted_at TIMESTAMP, cf_smartbi_sales_channel VARCHAR)
                """);
        jdbc.execute("""
                CREATE TABLE sales_order_items (id BIGINT GENERATED BY DEFAULT AS IDENTITY, sales_order_id VARCHAR,
                    product_type_id VARCHAR, product_name VARCHAR, unit VARCHAR, quantity DECIMAL(15,4),
                    unit_price DECIMAL(15,4), discount_rate DECIMAL(5,2), cost_unit_price DECIMAL(15,4),
                    deleted_at TIMESTAMP)
                """);
        jdbc.execute("""
                CREATE TABLE canvas_dynamic_field (factory_id VARCHAR, module_code VARCHAR, field_code VARCHAR,
                    status VARCHAR, field_type VARCHAR, column_name VARCHAR, config VARCHAR)
                """);
        jdbc.update("""
                INSERT INTO canvas_dynamic_field VALUES (?, 'sales_order', 'smartbi_sales_channel', 'ACTIVE',
                    'TEXT', 'cf_smartbi_sales_channel', '{"smartbiSemantic":"sales_channel.v1"}')
                """, F);
        // Original October facts from the B355 fixture. Use the same SKU across channels
        // so filtering the grouped product rows cannot accidentally satisfy the assertion.
        salesLine(jdbc, "B355-SYS-04", F, "2026-10-05", "网店", 16, 60, new BigDecimal("32.50"));
        salesLine(jdbc, "B355-SYS-05", F, "2026-10-12", "门店", 20, 60, new BigDecimal("34.00"));
        salesLine(jdbc, "B355-SYS-06", F, "2026-10-19", "网店", 4, 60, new BigDecimal("35.00"));
        salesLine(jdbc, "prior", F, "2026-09-30", "门店", 1, 800, new BigDecimal("500"));
        salesLine(jdbc, "later", F, "2026-11-01", "门店", 1, 900, new BigDecimal("600"));
        salesLine(jdbc, "other-factory", "F999", "2026-10-10", "门店", 1, 900, new BigDecimal("800"));
        return jdbc;
    }

    private static void salesLine(JdbcTemplate jdbc, String id, String factory, String date, String channel,
            int quantity, int price, BigDecimal unitCost) {
        jdbc.update("INSERT INTO sales_orders VALUES (?, ?, ?, 'CONFIRMED', NULL, ?)",
                id, factory, LocalDate.parse(date), channel);
        jdbc.update("""
                INSERT INTO sales_order_items (sales_order_id, product_type_id, product_name, unit, quantity,
                    unit_price, discount_rate, cost_unit_price)
                VALUES (?, 'same-sku', '同一商品', '件', ?, ?, 0, ?)
                """, id, quantity, price, unitCost);
    }

    public static String jsonText(String config, String key) throws IOException {
        return config == null ? null : JSON.readTree(config).path(key).asText(null);
    }

    // ---------------------------------------------------------------- ③ 归属失败

    @Test
    @DisplayName("uploadId 是他厂的表: 同一句拒绝, 识别 0 次、上传流 0 次")
    void foreignUploadIsDeniedBeforeAnyModelCall() throws Exception {
        Harness h = new Harness();
        h.uploadOwnedBy("F999", UploadStatus.COMPLETED);
        h.recognizes(h.pickUpload(false));

        IntentExecuteResponse result = h.execute(newContract(QUESTION).build());

        h.verifyRecognitionCalls(0);
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        assertThat(result.getMetadata()).containsEntry("reasonCode", "UPLOAD_SOURCE_DENIED");
        assertThat(h.count("result")).isEqualTo(1);
        assertThat(h.count("chunk")).isZero();
    }

    // ---------------------------------------------------------------- ④ 不进新入口

    @Test
    @DisplayName("伪造 intentCode=UPLOAD_ANALYSIS / 本厂开关关 / 旧客户端: 不验归属、不开识别范围、上传流 0 次")
    void forgedIntentCodeSwitchOffAndOldClientNeverEnter() throws Exception {
        List<IntentExecuteRequest> requests = new ArrayList<>();
        requests.add(newContract(QUESTION).intentCode("UPLOAD_ANALYSIS").build());                       // 伪造
        requests.add(IntentExecuteRequest.builder().userInput(QUESTION).uploadId(UPLOAD_ID).build());    // 旧客户端: 无契约版本
        for (IntentExecuteRequest request : requests) {
            Harness h = new Harness();
            h.upstreamOk();
            h.recognizes(h.pickSystem());
            h.executeQuietly(request);
            verify(h.uploads, never()).findById(anyLong());
            verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
            assertThat(h.scopeSeenByRecognition.get()).isNull();
        }
        // 旧客户端的阴性对照: 无契约版本 + 开关关, 这句话照常被识别 (没带上传源), 与改前逐字相同
        Harness off = new Harness();
        off.upstreamOk();
        off.recognizes(off.pickSystem());
        when(off.thresholds.getString(eq(F), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), anyString())).thenReturn("false");
        off.execute(IntentExecuteRequest.builder().userInput(QUESTION).uploadId(UPLOAD_ID).build());
        verify(off.uploads, never()).findById(anyLong());
        verify(off.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        assertThat(off.scopeSeenByRecognition.get()).isNull();
        off.verifyRecognitionCalls(1);   // 阳性对照: 这句话照常被识别了, 只是没带上传源
    }

    // ---------------------------------------------------------------- B355-S1B M4: 新契约遇入口不可用 = 明确终态

    @Test
    @DisplayName("新契约(版本+uploadId+current_upload)而本厂开关关: 回 UPLOAD_ENTRY_OFF 终态, 不识别、不验归属、不开上传流")
    void contractRequestWhileSwitchOffGetsExplicitTerminal() throws Exception {
        Harness off = new Harness();
        off.upstreamOk();
        off.recognizes(off.pickSystem());
        when(off.thresholds.getString(eq(F), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), anyString())).thenReturn("false");
        IntentExecuteResponse answer = off.execute(newContract(QUESTION).build());
        assertThat(answer.getIntentCode()).isEqualTo("UPLOAD_ENTRY_OFF");
        assertThat(answer.getMetadata()).containsEntry("reasonCode", "UPLOAD_ENTRY_OFF");
        verify(off.uploads, never()).findById(anyLong());
        verify(off.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        off.verifyRecognitionCalls(0);
        assertThat(off.count("result")).isEqualTo(1);
    }

    @Test
    @DisplayName("新契约而阈值读失败: 同样回 UPLOAD_ENTRY_OFF, 不识别")
    void contractRequestWhileThresholdReadFailsGetsExplicitTerminal() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.pickSystem());
        when(h.thresholds.getString(eq(F), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), anyString()))
                .thenThrow(new IllegalStateException("threshold down"));
        IntentExecuteResponse answer = h.execute(newContract(QUESTION).build());
        assertThat(answer.getIntentCode()).isEqualTo("UPLOAD_ENTRY_OFF");
        h.verifyRecognitionCalls(0);
    }

    // ---------------------------------------------------------------- ① 挂起任务的回复不进上传入口

    @Test
    @DisplayName("报工在等「选哪一道工序」时回「2」(带着上传契约字段): 按选项续报工, 不验上传、不开上传流、不识别")
    void pendingWorkChoiceReplyNeverEntersUpload() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        String sid = h.openWorkChoice();

        IntentExecuteResponse answer = h.execute(newContract("2").sessionId(sid).build());

        assertThat(answer.getStatus()).isEqualTo("WRITE_CONFIRM_REQUIRED");
        assertThat(answer.getIntentCode()).isEqualTo("WORK_PROCESS_TASK_COMPLETE");
        verify(h.uploads, never()).findById(anyLong());
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        h.verifyRecognitionCalls(0);
    }

    @Test
    @DisplayName("报工被挂起后按精确任务名称继续(带上传契约字段): 恢复报工, 不验上传、不开上传流、不识别")
    void resumeWorkPhraseNeverEntersUpload() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.enableTaskState();
        h.recognizes("不报了", h.pickSystem());
        String sid = h.openWorkChoice();
        h.execute(IntentExecuteRequest.builder().userInput("不报了").sessionId(sid).build());
        assertThat(h.sessions.get(sid).getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);   // 前提成立
        h.reset();

        h.executeQuietly(newContract("继续完成工序").sessionId(sid).build());

        verify(h.uploads, never()).findById(anyLong());
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        assertThat(h.scopeSeenByRecognition.get()).isNull();
        assertThat(h.sessions.get(sid).getStatus()).isNotEqualTo(ConversationSession.SessionStatus.SUSPENDED);   // 阳性: 真的被恢复了
    }

    @Test
    @DisplayName("翻页请求(下一页)带上传契约字段: 走分页, 不验上传、不开上传流、不识别")
    void paginationNeverEntersUpload() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.pickUpload(false));

        h.executeQuietly(newContract("下一页").sessionId("s-page")
                .pageAction(IntentExecuteRequest.PageAction.NEXT).paginationToken("no-stored-page").build());

        verify(h.uploads, never()).findById(anyLong());
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        h.verifyRecognitionCalls(0);
        assertThat(h.count("result")).isEqualTo(1);   // 阳性: 分页自己给了一个终态
    }

    // ---------------------------------------------------------------- ⑤ 先问 + 「分析已选的表」按钮

    @Test
    @DisplayName("先问时补回「分析已选的表」按钮, 选项会话里存的是服务端验证过的 uploadId")
    void clarificationOffersTheUploadButtonBackedByTheSessionOption() throws Exception {
        Harness h = new Harness();
        h.recognizes(h.askBetween());

        IntentExecuteResponse asked = h.execute(newContract(QUESTION).build());

        assertThat(asked.getStatus()).isEqualTo("NEED_CLARIFICATION");
        IntentExecuteResponse.SuggestedAction button = asked.getSuggestedActions().stream()
                .filter(a -> "SELECT_INTENT".equals(a.getActionCode())).findFirst().orElseThrow();
        assertThat(asked.getSuggestedActions().stream().filter(a -> "SELECT_INTENT".equals(a.getActionCode()))
                .map(a -> String.valueOf(a.getParameters().get("intentCode"))).toList())
                .containsExactly("UPLOAD_ANALYSIS:" + UPLOAD_ID, "PROCESS_TASK_QUERY");   // 按名次, 系统项没有被丢
        assertThat(button.getActionName()).isEqualTo("分析已选的表");
        assertThat(asked.getMessage()).contains("分析已选的表").contains("工序任务查询");
        assertThat(asked.getSessionId()).isNotBlank();
        assertThat(h.conversations.peekClarificationChoice(F, USER, asked.getSessionId(), "1"))
                .contains("UPLOAD_ANALYSIS:" + UPLOAD_ID);
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("决策层没把上传表列进候选: 先问里不凭空多出这个按钮 (阴性对照)")
    void noUploadCandidateMeansNoUploadButton() throws Exception {
        Harness h = new Harness();
        h.recognizes(h.askWithoutUpload());

        IntentExecuteResponse asked = h.execute(newContract(QUESTION).build());

        assertThat(String.valueOf(asked.getSuggestedActions())).doesNotContain("分析已选的表");
    }

    @Test
    @DisplayName("回「1」点上传按钮: 服务端按会话里的 uploadId 重验后进上传流, 识别没有第二次, 会话落成完成")
    void replyOneOnTheUploadOptionRunsTheUploadStream() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.askBetween());
        String sid = h.execute(newContract(QUESTION).build()).getSessionId();
        h.reset();

        IntentExecuteResponse result = h.execute(newContract("1").sessionId(sid).build());

        h.verifyRecognitionCalls(0);
        assertThat(result.getIntentCode()).isEqualTo("UPLOAD_ANALYSIS");
        ArgumentCaptor<PythonSmartBIClient.GeneralAnalysisCall> call =
                ArgumentCaptor.forClass(PythonSmartBIClient.GeneralAnalysisCall.class);
        verify(h.smartBi, times(1)).streamGeneralAnalysis(eq(F), eq(String.valueOf(USER)), eq(ROLE), call.capture(), any());
        assertThat(call.getValue().sheetId()).isEqualTo(String.valueOf(UPLOAD_ID));
        assertThat(call.getValue().query()).isEqualTo(QUESTION);   // 用的是选项会话记着的原话, 不是「1」
        assertThat(h.sessions.get(sid).getStatus()).isEqualTo(ConversationSession.SessionStatus.COMPLETED);
        assertThat(h.count("result")).isEqualTo(1);
    }

    @Test
    @DisplayName("按钮点选带伪造的 intentCode 后缀: 按选项会话里存的 id 走, 不信按钮上的 id")
    void buttonPickIgnoresTheClientSuppliedChoiceSuffix() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.askBetween());
        String sid = h.execute(newContract(QUESTION).build()).getSessionId();
        h.reset();

        h.execute(IntentExecuteRequest.builder().userInput(QUESTION).sessionId(sid)
                .intentCode("UPLOAD_ANALYSIS:5").uploadId(UPLOAD_ID).contractVersion(1).build());

        ArgumentCaptor<PythonSmartBIClient.GeneralAnalysisCall> call =
                ArgumentCaptor.forClass(PythonSmartBIClient.GeneralAnalysisCall.class);
        verify(h.smartBi, times(1)).streamGeneralAnalysis(anyString(), anyString(), anyString(), call.capture(), any());
        assertThat(call.getValue().sheetId()).isEqualTo(String.valueOf(UPLOAD_ID));
        verify(h.uploads, never()).findById(5L);
    }

    @Test
    void validUploadButtonClosesPriorSlotsButStaleChoiceLeavesThemOpen() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.enableTaskState();
        String slot = h.openWorkChoice();
        h.recognizes(QUESTION, h.askBetween());
        String choice = h.execute(newContract(QUESTION).sessionId(slot).build()).getSessionId();
        assertThat(choice).isNotEqualTo(slot);
        assertThat(h.sessions.get(slot).getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
        String unrelated = h.openWorkChoice();

        var expired = h.execute(newContract(QUESTION).sessionId(choice).intentCode("UPLOAD_ANALYSIS:77")
                .uploadId(78L).build());
        assertThat(expired.getMetadata()).containsEntry("reasonCode", "UPLOAD_CHOICE_EXPIRED");
        assertThat(h.sessions.get(slot).getStatus()).isEqualTo(ConversationSession.SessionStatus.SUSPENDED);
        assertThat(h.sessions.get(unrelated).getStatus()).isEqualTo(ConversationSession.SessionStatus.ACTIVE);
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());

        var picked = h.execute(newContract(QUESTION).sessionId(choice).intentCode("UPLOAD_ANALYSIS:77").build());
        assertThat(picked.getStatus()).isEqualTo("COMPLETED");
        assertThat(h.sessions.get(slot).getStatus()).isEqualTo(ConversationSession.SessionStatus.CANCELLED);
        assertThat(h.sessions.get(unrelated).getStatus()).isEqualTo(ConversationSession.SessionStatus.ACTIVE);
        assertThat(h.sessions.get(choice).getStatus()).isEqualTo(ConversationSession.SessionStatus.COMPLETED);
    }

    // ---------------------------------------------------------------- B473 等待选择期间切了表

    @Test
    @DisplayName("B473 切表后按钮点选 (请求 uploadId≠选项会话存的): 失效终态, 旧表上传流 0 次、识别 0 次、不验任何表; 同会话带原表 id 仍可点 (阳性对照)")
    void buttonPickAfterSwitchingTablesIsAnExpiredTerminal() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.askBetween());
        String sid = h.execute(newContract(QUESTION).build()).getSessionId();
        h.reset();
        h.recognizes(h.pickSystem());   // 若静默落到识别, 会被系统能力接走

        IntentExecuteResponse stale = h.execute(IntentExecuteRequest.builder().userInput(QUESTION).sessionId(sid)
                .intentCode("UPLOAD_ANALYSIS:" + UPLOAD_ID).uploadId(88L).contractVersion(1)
                .sourceScope("current_upload").build());

        assertThat(stale.getMetadata()).containsEntry("reasonCode", "UPLOAD_CHOICE_EXPIRED");
        assertThat(stale.getMessage()).isEqualTo("上一轮的选择已失效，请重新提问。");
        h.verifyRecognitionCalls(0);
        verify(h.uploads, never()).findById(anyLong());
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        assertThat(h.count("result")).isEqualTo(1);
        assertThat(h.count("complete")).isEqualTo(1);

        h.reset();
        IntentExecuteResponse ok = h.execute(IntentExecuteRequest.builder().userInput(QUESTION).sessionId(sid)
                .intentCode("UPLOAD_ANALYSIS:" + UPLOAD_ID).uploadId(UPLOAD_ID).contractVersion(1)
                .sourceScope("current_upload").build());
        assertThat(ok.getIntentCode()).isEqualTo("UPLOAD_ANALYSIS");
        verify(h.smartBi, times(1)).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("B473 切表后打字「1」(请求 uploadId≠选项会话存的): 失效终态, 不流出旧表分析、不按新表当新问题; 选项会话原样保留")
    void textReplyAfterSwitchingTablesIsAnExpiredTerminal() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.askBetween());
        String sid = h.execute(newContract(QUESTION).build()).getSessionId();
        h.reset();
        h.recognizes(h.pickUpload(false));   // 若静默落到识别, 会按新表 88 当成新问题分析

        IntentExecuteResponse stale = h.execute(newContract("1").uploadId(88L).sessionId(sid).build());

        assertThat(stale.getMetadata()).containsEntry("reasonCode", "UPLOAD_CHOICE_EXPIRED");
        h.verifyRecognitionCalls(0);
        verify(h.uploads, never()).findById(anyLong());
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        assertThat(h.count("result")).isEqualTo(1);
        assertThat(h.sessions.get(sid).getStatus()).isEqualTo(ConversationSession.SessionStatus.ACTIVE);
    }

    @Test
    @DisplayName("点选前这张表变成他厂的: 同一句拒绝、上传流 0 次、选项会话原样保留; 表恢复后同一会话仍可点 (阳性对照)")
    void pickAfterTheTableLeftTheFactoryIsDeniedAndKeepsTheOptionSession() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.askBetween());
        String sid = h.execute(newContract(QUESTION).build()).getSessionId();
        h.reset();
        h.uploadOwnedBy("F999", UploadStatus.COMPLETED);

        IntentExecuteResponse denied = h.execute(newContract("1").sessionId(sid).build());

        assertThat(denied.getMetadata()).containsEntry("reasonCode", "UPLOAD_SOURCE_DENIED");
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        assertThat(h.sessions.get(sid).getStatus()).isEqualTo(ConversationSession.SessionStatus.ACTIVE);

        h.reset();
        h.uploadOwnedBy(F, UploadStatus.COMPLETED);
        IntentExecuteResponse ok = h.execute(newContract("1").sessionId(sid).build());
        assertThat(ok.getIntentCode()).isEqualTo("UPLOAD_ANALYSIS");
        verify(h.smartBi, times(1)).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("同一个选项会话里点的是系统按钮: 照旧按系统能力执行, 上传验证 / 上传流 0 次")
    void systemButtonInTheSameSessionIsUnchanged() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        String sid = h.conversations.startClarificationChoice(F, USER, "红烧肉还剩多少", List.of(
                ConversationService.CandidateInfo.builder().intentCode("PROCESS_TASK_QUERY").intentName("工序任务查询").build(),
                ConversationService.CandidateInfo.builder().intentCode("UPLOAD_ANALYSIS:" + UPLOAD_ID)
                        .intentName("分析已选的表").build()), "请选择");

        IntentExecuteResponse result = h.execute(newContract("1").sessionId(sid).build());

        assertThat(result.getIntentCode()).isEqualTo("PROCESS_TASK_QUERY");
        verify(h.uploads, never()).findById(anyLong());
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
    }

    // ---------------------------------------------------------------- M4 / M5

    @Test
    @DisplayName("能力包受限路由: 不验归属、不开识别上传源、不开上传流 (fail-close 白名单不被绕过)")
    void constrainedPackRouteNeverEntersTheUploadFlow() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.pickSystem());
        FactoryCapabilityPackRoutingPolicy policy = mock(FactoryCapabilityPackRoutingPolicy.class);
        when(policy.evaluate(anyString(), anyString(), anyString())).thenReturn(new FactoryCapabilityPackRoutingPolicy.Route(
                FactoryCapabilityPackRoutingPolicy.RouteStatus.CONSTRAINED, null, FactoryType.FACTORY, null, "matched-pack-domain"));
        when(policy.authorize(any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(
                new FactoryCapabilityPackRoutingPolicy.ExecutionDecision(
                        FactoryCapabilityPackRoutingPolicy.ExecutionStatus.NOT_APPLICABLE, null, "test"));
        ReflectionTestUtils.setField(h.service, "factoryCapabilityPackRoutingPolicy", policy);

        h.executeQuietly(newContract(QUESTION).build());

        verify(policy, org.mockito.Mockito.atLeastOnce()).evaluate(anyString(), anyString(), anyString());   // 阳性: 受限路由真的被评估过
        assertThat(h.scopeSeenByRecognition.get()).isNull();
        verify(h.uploads, never()).findById(anyLong());
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
    }

    @Test
    @DisplayName("点第二次同一个按钮 (选项会话已用掉): 一个失效终态, 识别 0 次、上传流 0 次, 不改由系统能力回答")
    void secondClickOnTheUploadButtonIsAnExpiredTerminal() throws Exception {
        Harness h = new Harness();
        h.upstreamOk();
        h.recognizes(h.askBetween());
        String sid = h.execute(newContract(QUESTION).build()).getSessionId();
        h.reset();
        IntentExecuteResponse first = h.execute(IntentExecuteRequest.builder().userInput(QUESTION).sessionId(sid)
                .intentCode("UPLOAD_ANALYSIS:" + UPLOAD_ID).contractVersion(1).build());
        assertThat(first.getIntentCode()).isEqualTo("UPLOAD_ANALYSIS");   // 阳性对照: 第一次点真的进了上传流
        verify(h.smartBi, times(1)).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        h.reset();
        h.recognizes(h.pickSystem());   // 若静默落到识别, 会被系统能力接走

        IntentExecuteResponse second = h.execute(IntentExecuteRequest.builder().userInput(QUESTION).sessionId(sid)
                .intentCode("UPLOAD_ANALYSIS:" + UPLOAD_ID).contractVersion(1).build());

        assertThat(second.getMetadata()).containsEntry("reasonCode", "UPLOAD_CHOICE_EXPIRED");
        assertThat(second.getMessage()).contains("选择已失效");
        h.verifyRecognitionCalls(0);
        verify(h.smartBi, never()).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        assertThat(h.count("result")).isEqualTo(1);
        assertThat(h.count("complete")).isEqualTo(1);
    }

    // ================================================================ 夹具

    private static final class Harness {
        final AIIntentService aiIntentService = mock(AIIntentService.class);
        final ToolRegistry toolRegistry = mock(ToolRegistry.class);
        final ToolDispatchService toolDispatchService = mock(ToolDispatchService.class);
        final DashScopeClient conversationLlm = mock(DashScopeClient.class);
        final Map<String, ConversationSession> sessions = new LinkedHashMap<>();
        final SseStreamingService service;
        final SseEmitter emitter = mock(SseEmitter.class);
        final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
        final SmartBiPgExcelUploadRepository uploads = mock(SmartBiPgExcelUploadRepository.class);
        final PythonSmartBIClient smartBi = mock(PythonSmartBIClient.class);
        final ConversationServiceImpl conversations;
        ConversationSessionRepository repo;
        ConversationTaskStateService taskState;

        final List<String> events = new ArrayList<>();
        final List<Object> payloads = new ArrayList<>();
        final AtomicReference<Long> scopeSeenByRecognition = new AtomicReference<>();

        final ToolExecutor completeTool = tool("work_process_task_complete", ToolExecutor.AccessMode.WRITE,
                Map.of("taskId", Map.of("type", "integer", "description", "工序任务ID (Long)"),
                        "actualQuantity", Map.of("type", "number", "description", "实际产量"),
                        "notes", Map.of("type", "string")),
                List.of("taskId", "actualQuantity"));
        final ToolExecutor queryTool = tool("process_task_query", ToolExecutor.AccessMode.READ,
                Map.of("date", Map.of("type", "string")), List.of());
        final AIIntentConfig complete = intent("WORK_PROCESS_TASK_COMPLETE", "完成工序", completeTool);
        final AIIntentConfig query = intent("PROCESS_TASK_QUERY", "工序任务查询", queryTool);

        Harness() throws Exception {
            this(true);
        }

        Harness(boolean captureEvents) throws Exception {
            FactoryRepository factoryRepository = mock(FactoryRepository.class);
            Factory factory = new Factory();
            factory.setId(F);
            factory.setType(FactoryType.FACTORY);
            factory.setIsActive(true);
            when(factoryRepository.findById(anyString())).thenReturn(Optional.of(factory));
            SemanticCacheService semanticCache = mock(SemanticCacheService.class);
            when(semanticCache.queryCache(anyString(), anyString())).thenReturn(SemanticCacheHit.miss(0L));

            repo = inMemorySessions();
            conversations = new ConversationServiceImpl(repo, mock(AIIntentConfigRepository.class), null, conversationLlm);
            org.springframework.test.util.ReflectionTestUtils.setField(conversations, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
            ReflectionTestUtils.setField(conversations, "maxRounds", 5);
            ReflectionTestUtils.setField(conversations, "timeoutMinutes", 10);
            ReflectionTestUtils.setField(conversations, "confidenceThreshold", 0.7);
            when(conversationLlm.isAvailable()).thenReturn(true);

            IntentSlotConfiguration slotConfiguration = new IntentSlotConfiguration();
            slotConfiguration.init();
            SlotFillingServiceImpl slotFilling = new SlotFillingServiceImpl(slotConfiguration, toolRegistry,
                    conversations, mock(ParameterExtractionLearningService.class));

            service = spy(new SseStreamingService(
                    aiIntentService, semanticCache, mock(IntentKnowledgeBase.class),
                    mock(AnalysisRouterService.class), JSON, toolRegistry, toolDispatchService,
                    mock(DynamicToolSelectionService.class), mock(DashScopeClient.class),
                    mock(DashScopeConfig.class)));
            org.springframework.test.util.ReflectionTestUtils.setField(service, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
            WriteConversationAdmission choiceAdmission = (WriteConversationAdmission) ReflectionTestUtils.getField(service, "writeConversationAdmission");
            when(choiceAdmission.resolveForChoice(F, "PROCESS_TASK_QUERY")).thenReturn(Optional.of(query));
            ReflectionTestUtils.setField(service, "factoryCapabilityPackRoutingPolicy",
                    new FactoryCapabilityPackRoutingPolicy(factoryRepository,
                            new FactoryCapabilityPackSelector(new FactoryCapabilityPackRegistry()), false));
            ReflectionTestUtils.setField(service, "writeGuardService", new WriteGuardService());
            ReflectionTestUtils.setField(service, "businessTypeGate", mock(BusinessTypeGate.class));
            ReflectionTestUtils.setField(service, "slotFillingService", slotFilling);
            ReflectionTestUtils.setField(service, "conversationService", conversations);
            com.cretas.aims.repository.config.AiFrontlineIntentGrantRepository grantRepo =
                    mock(com.cretas.aims.repository.config.AiFrontlineIntentGrantRepository.class);
            when(grantRepo.findByFactoryIdAndRevokedAtIsNull(anyString())).thenReturn(List.of());
            ReflectionTestUtils.setField(service, "frontlineWriteGrants",
                    new com.cretas.aims.service.intent.FrontlineAiWriteGrantService(grantRepo, new WriteGuardService(),
                            mock(com.cretas.aims.service.intent.IntentConfigManagementService.class), toolRegistry));

            // 澄清选项: 真实 ClarificationCandidateService (上传项是盖章候选, 与系统项一起收集)
            IntentConfigManagementService clarificationConfig = mock(IntentConfigManagementService.class);
            AIIntentConfig systemOption = AIIntentConfig.builder().intentCode("PROCESS_TASK_QUERY").intentName("工序任务查询")
                    .intentCategory("PRODUCTION").businessType("FACTORY").sensitivityLevel("LOW").isActive(true).build();
            when(clarificationConfig.getIntentByCode(F, "PROCESS_TASK_QUERY")).thenReturn(Optional.of(systemOption));
            when(clarificationConfig.getIntentByCode(F, complete.getIntentCode())).thenReturn(Optional.of(complete));
            when(clarificationConfig.hasPermission(F, "PROCESS_TASK_QUERY", ROLE)).thenReturn(true);
            when(clarificationConfig.resolveBusinessDomain(F)).thenReturn("FACTORY");
            IntentAccessModeFilter optionFilter = mock(IntentAccessModeFilter.class);
            when(optionFilter.isWriteIntent(any(AIIntentConfig.class))).thenReturn(false);
            com.cretas.aims.service.intent.FrontlineAiWriteGrantService optionGrants =
                    mock(com.cretas.aims.service.intent.FrontlineAiWriteGrantService.class);
            when(optionGrants.denyReason(any(), any(), any(), any())).thenReturn(Optional.empty());
            ReflectionTestUtils.setField(service, "clarificationCandidateService",
                    new ClarificationCandidateService(clarificationConfig, mock(IntentPermissionGate.class), optionFilter,
                            new WriteGuardService(), optionGrants, mock(ToolRegistry.class)));

            // 上传入口: 真实服务, 只替换开关 / 上传库 / Python 上传流
            when(thresholds.getString(eq(F), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), anyString())).thenReturn("true");
            @SuppressWarnings("unchecked")
            ObjectProvider<SmartBiPgExcelUploadRepository> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(uploads);
            ReflectionTestUtils.setField(service, "uploadAnalysisEntry",
                    new UploadAnalysisEntryService(thresholds, provider, smartBi));
            uploadOwnedBy(F, UploadStatus.COMPLETED);

            if (captureEvents) {
                doAnswer(inv -> {
                    events.add(inv.getArgument(1));
                    payloads.add(inv.getArgument(2));
                    return null;
                }).when(service).sendSseEvent(any(), anyString(), any());
            }

            for (AIIntentConfig intent : List.of(complete, query)) {
                when(aiIntentService.getIntentByCode(F, intent.getIntentCode())).thenReturn(Optional.of(intent));
                when(aiIntentService.hasPermission(intent.getIntentCode(), ROLE)).thenReturn(true);
            }
            stubDispatch(completeTool, complete, "WRITE_CONFIRM_REQUIRED");
            stubDispatch(queryTool, query, "COMPLETED");
            FactoryAnalysisTestMetadata.bindNamedFactories(service);
        }

        MockMvc mvc(Filter... filters) {
            return mvcWithConfirmation(null, filters);
        }

        com.cretas.aims.service.intent.FrontlineAiWriteGrantService allowedWriteGrants() {
            var grants = mock(com.cretas.aims.service.intent.FrontlineAiWriteGrantService.class);
            when(grants.denyReason(any(), any(), any(), any())).thenReturn(Optional.empty());
            return grants;
        }

        MockMvc mvcWithConfirmation(IntentExecutionOrchestrator orchestrator, Filter... filters) {
            var jwt = mock(JwtUtil.class);
            when(jwt.getUserIdFromToken("test-token")).thenReturn(USER);
            when(jwt.getRoleFromToken("test-token")).thenReturn(ROLE);
            var facade = new IntentExecutorServiceImpl(orchestrator, service, null, null);
            return MockMvcBuilders.standaloneSetup(
                    new AIIntentConfigController(aiIntentService, facade, null, null, null, jwt, null))
                    .addFilters(filters).build();
        }

        PythonServiceCircuitBreaker useHttpUpstream(MockWebServer upstream) {
            var config = new PythonSmartBIConfig();
            config.setUrl(upstream.url("/").toString());
            config.setTimeout(30_000);
            var breaker = new PythonServiceCircuitBreaker();
            var client = new PythonSmartBIClient(config, new OkHttpClient(), JSON, breaker, "test-only");
            @SuppressWarnings("unchecked")
            ObjectProvider<SmartBiPgExcelUploadRepository> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(uploads);
            ReflectionTestUtils.setField(service, "uploadAnalysisEntry",
                    new UploadAnalysisEntryService(thresholds, provider, client));
            return breaker;
        }

        /** 清掉事件记录、识别 / 上传流的调用记录 (保留会话与桩), 用于「第 2 轮」的计数。 */
        void reset() {
            events.clear();
            payloads.clear();
            scopeSeenByRecognition.set(null);
            org.mockito.Mockito.clearInvocations(aiIntentService, smartBi, uploads);
        }

        void uploadOwnedBy(String factory, UploadStatus status) {
            SmartBiPgExcelUpload u = new SmartBiPgExcelUpload();
            u.setId(UPLOAD_ID);
            u.setFactoryId(factory);
            u.setUploadStatus(status);
            u.setCreatedAt(LocalDateTime.now());
            when(uploads.findById(UPLOAD_ID)).thenReturn(Optional.of(u));
        }

        void upstreamOk() throws IOException {
            doAnswer(call -> {
                PythonSmartBIClient.GeneralAnalysisEventConsumer consumer = call.getArgument(4);
                consumer.onEvent(new PythonSmartBIClient.GeneralAnalysisStreamEvent("status", TextNode.valueOf("分析中")));
                consumer.onEvent(new PythonSmartBIClient.GeneralAnalysisStreamEvent("chunk", TextNode.valueOf("A 占 60%")));
                JsonNode charts = JSON.readTree("[{\"type\":\"pie\"}]");
                consumer.onEvent(new PythonSmartBIClient.GeneralAnalysisStreamEvent("charts", charts));
                consumer.onEvent(new PythonSmartBIClient.GeneralAnalysisStreamEvent("done", JSON.readTree(
                        "{\"success\":true,\"answer\":\"A 占 60%\",\"charts\":[{\"type\":\"pie\"}]}")));
                return null;
            }).when(smartBi).streamGeneralAnalysis(anyString(), anyString(), anyString(), any(), any());
        }

        IntentMatchResult pickUpload(boolean confirm) {
            return IntentMatchResult.builder().userInput(QUESTION).confidence(0.95)
                    .bestMatch(AIIntentConfig.builder().intentCode("UPLOAD_ANALYSIS").build())
                    .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(confirm)
                    .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND).build();
        }

        IntentMatchResult pickSystem() {
            return IntentMatchResult.builder().userInput("q").bestMatch(query).confidence(0.95)
                    .matchMethod(IntentMatchResult.MatchMethod.LLM).isStrongSignal(true).requiresConfirmation(false)
                    .questionType(IntentKnowledgeBase.QuestionType.OPERATIONAL_COMMAND).build();
        }

        /** 决策层「在上传表和系统能力之间拿不准」: 没有最佳项, 候选里有上传表 (Python 返回, 本厂没有它的意图配置行)。 */
        IntentMatchResult askBetween() {
            return IntentMatchResult.empty(QUESTION).toBuilder()
                    .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(true)
                    .timingMs(Map.of("purposeConfirmationOnly", 1L, "decisionMultiChoiceOnly", 1L))
                    .verifiedUploadSourceId(UPLOAD_ID)   // 真识别入口在 UploadRecognitionScope 打开的那一轮盖章 (见 RealChain 测试)
                    .topCandidates(List.of(
                            IntentMatchResult.CandidateIntent.builder().intentCode("UPLOAD_ANALYSIS").confidence(0.5).build(),
                            IntentMatchResult.CandidateIntent.builder().intentCode("PROCESS_TASK_QUERY").confidence(0.4).build()))
                    .build();
        }

        IntentMatchResult askWithoutUpload() {
            return IntentMatchResult.empty(QUESTION).toBuilder()
                    .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(true)
                    .timingMs(Map.of("purposeConfirmationOnly", 1L))
                    .topCandidates(List.of(
                            IntentMatchResult.CandidateIntent.builder().intentCode("PROCESS_TASK_QUERY").confidence(0.4).build()))
                    .build();
        }

        void recognizes(IntentMatchResult result) {
            when(aiIntentService.recognizeIntentWithConfidence(
                    anyString(), eq(F), eq(3), any(), eq(ROLE), any(), any(), any(), any()))
                    .thenAnswer(inv -> {
                        scopeSeenByRecognition.set(UploadRecognitionScope.current());
                        return result;
                    });
        }

        void recognizes(String input, IntentMatchResult result) {
            when(aiIntentService.recognizeIntentWithConfidence(
                    eq(input), eq(F), eq(3), any(), eq(ROLE), any(), any(), any(), any()))
                    .thenAnswer(inv -> {
                        scopeSeenByRecognition.set(UploadRecognitionScope.current());
                        return result;
                    });
            when(aiIntentService.recognizeIntentWithConfidence(
                    eq(input), eq(F), eq(3), any(), eq(ROLE), any(), any(), any(), any(), anyMap()))
                    .thenAnswer(inv -> {
                        scopeSeenByRecognition.set(UploadRecognitionScope.current());
                        return result;
                    });
        }

        void verifyRecognitionCalls(int times) {
            verify(aiIntentService, times(times)).recognizeIntentWithConfidence(
                    anyString(), anyString(), anyInt(), any(), any(), any(), any(), any(), any());
        }

        long count(String event) {
            return events.stream().filter(event::equals).count();
        }

        /** 第 1 轮「我要报工，产量100」留下的状态: 待选哪一道工序 + 两个选项。 */
        String openWorkChoice() {
            String sid = conversations.startParameterCollection(F, USER, "WORK_PROCESS_TASK_COMPLETE", "完成工序",
                    List.of(ConversationService.RequiredParameter.builder()
                            .name("taskId").label("工序任务编号").type("INTEGER").build()),
                    List.of(), Map.of("actualQuantity", 100)).getSessionId();
            assertThat(conversations.attachParameterChoices(F, USER, sid, "taskId", "哪一道工序", List.of(
                    ConversationService.CandidateInfo.builder().intentCode("101")
                            .intentName("红烧肉 · 批次 B-001 · 切块").description("红烧肉|B-001|切块").build(),
                    ConversationService.CandidateInfo.builder().intentCode("202")
                            .intentName("卤鸭腿 · 批次 B-002 · 腌制").description("卤鸭腿|B-002|腌制").build()))).isTrue();
            return sid;
        }

        void enableTaskState() {
            // 与 prod 配置一致: 「报工」是这个意图配置的关键词 (V20261101_48), 「继续报工」靠它点名恢复
            complete.setKeywords("[\"报工\",\"报产量\",\"完成工序\"]");
            taskState = new ConversationTaskStateService(repo);
            org.springframework.test.util.ReflectionTestUtils.setField(taskState, "writeConversationAdmission", org.mockito.Mockito.mock(com.cretas.aims.service.execution.WriteConversationAdmission.class));
            taskState.setEnabled(true);
            ReflectionTestUtils.setField(service, "taskStateService", taskState);
        }

        private ConversationSessionRepository inMemorySessions() {
            ConversationSessionRepository repo = mock(ConversationSessionRepository.class);
            when(repo.save(any(ConversationSession.class))).thenAnswer(inv -> {
                ConversationSession s = inv.getArgument(0);
                if (s.getSessionId() == null) {
                    s.setSessionId(UUID.randomUUID().toString());
                }
                if (s.getLastActiveAt() == null) {
                    s.setLastActiveAt(LocalDateTime.now());
                }
                sessions.put(s.getSessionId(), s);
                return s;
            });
            when(repo.findSuspendedByFactoryAndUser(anyString(), anyLong()))
                    .thenAnswer(inv -> sessions.values().stream()
                            .filter(s -> s.getStatus() == ConversationSession.SessionStatus.SUSPENDED
                                    && s.getFactoryId().equals(inv.getArgument(0))
                                    && s.getUserId().equals(inv.getArgument(1)))
                            .toList());
            when(repo.findBySessionIdAndFactoryIdAndUserId(anyString(), anyString(), anyLong()))
                    .thenAnswer(inv -> Optional.ofNullable(sessions.get((String) inv.getArgument(0)))
                            .filter(s -> s.getFactoryId().equals(inv.getArgument(1))
                                    && s.getUserId().equals(inv.getArgument(2))));
            return repo;
        }

        private void stubDispatch(ToolExecutor tool, AIIntentConfig intent, String status) {
            when(toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            when(toolDispatchService.executeWithTool(eq(tool), eq(F), any(), eq(intent), eq(USER), eq(ROLE), any()))
                    .thenAnswer(inv -> IntentExecuteResponse.builder().intentRecognized(true)
                            .intentCode(intent.getIntentCode()).status(status).message("ok").build());
        }

        IntentExecuteResponse execute(IntentExecuteRequest request) throws Exception {
            run(request);
            ArgumentCaptor<Object> result = ArgumentCaptor.forClass(Object.class);
            verify(service, org.mockito.Mockito.atLeastOnce()).sendSseEvent(eq(emitter), eq("result"), result.capture());
            List<Object> all = result.getAllValues();
            return (IntentExecuteResponse) all.get(all.size() - 1);
        }

        /** 不要求一定有 result 事件 (伪造 / 旧客户端那几条只看「没进上传入口」)。 */
        void executeQuietly(IntentExecuteRequest request) throws Exception {
            run(request);
        }

        private void run(IntentExecuteRequest request) {
            AuthenticatedActor actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, F, ROLE);
            try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
                ReflectionTestUtils.invokeMethod(service, "executeStreamAsync", emitter, F, request, USER, ROLE);
            }
        }

        private static ToolExecutor tool(String name, ToolExecutor.AccessMode mode,
                                         Map<String, Object> properties, List<String> required) {
            ToolExecutor tool = mock(ToolExecutor.class);
            when(tool.getToolName()).thenReturn(name);
            when(tool.getAccessMode()).thenReturn(mode);
            when(tool.getParametersSchema()).thenReturn(
                    Map.of("type", "object", "properties", properties, "required", required));
            return tool;
        }

        private static AIIntentConfig intent(String code, String name, ToolExecutor tool) {
            return AIIntentConfig.builder().intentCode(code).intentName(name).intentCategory("PRODUCTION")
                    .businessType("FACTORY").sensitivityLevel("LOW").toolName(tool.getToolName()).build();
        }
    }
}
