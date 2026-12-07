package com.cretas.aims.service.execution;

import com.cretas.aims.ai.audit.AiTurnAuditFields;
import com.cretas.aims.ai.audit.AiTurnContext;
import com.cretas.aims.ai.audit.AiTurnLlmUsage;
import com.cretas.aims.ai.audit.AiTurnToolTrace;
import com.cretas.aims.ai.audit.AiTurnTraceCleanupFilter;
import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.entity.AIAuditLog;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AI-LLM-TOOLS-P01-1130 INT: the tools a turn called reach the audit read point on the HTTP thread
 * (/execute) and on the SSE worker (/execute/stream), and a reused worker thread never carries one
 * request's tools into the next.
 *
 * <p>Real pieces: {@link AiTurnTraceCleanupFilter} opens the turn, {@link ToolDispatchService#executeWithTool}
 * runs the tool through ToolInvocationEntry (which records), the stream case uses the real
 * {@link SseStreamingService} worker pool, and the audit columns come from {@link AiTurnAuditFields}.
 * Only the tool body, RBAC data and LLM client are stubs.
 */
class AiTurnStreamWorkerTraceTest {

    private static final String FACTORY = "F001";
    private static final Long USER_ID = 22L;
    private static final String ROLE = "factory_super_admin";

    private final WriteGuardService writeGuard = new WriteGuardService();
    private final AiTurnTraceCleanupFilter filter = new AiTurnTraceCleanupFilter();
    private ToolDispatchService dispatch;
    private SseStreamingService sse;
    private ExecutorService singleWorker;

    @BeforeEach
    void setUp() {
        AiTurnToolTrace.clear();
        AiTurnLlmUsage.clear();
        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        DashScopeClient llm = mock(DashScopeClient.class);
        ChatCompletionResponse extraction = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList(), any())).thenReturn(extraction);
        when(llm.hasToolCalls(extraction)).thenReturn(true);
        when(llm.getFirstToolCall(extraction)).thenReturn(ToolCall.of("call", "extract_parameters", "{}"));
        dispatch = new ToolDispatchService(registry, new ObjectMapper(),
                llm,
                mock(com.cretas.aims.service.calibration.ToolCallRedundancyService.class),
                mock(com.cretas.aims.service.calibration.SelfCorrectionService.class),
                mock(com.cretas.aims.service.calibration.CorrectionAgentService.class),
                mock(com.cretas.aims.service.calibration.ExternalVerifierService.class),
                mock(com.cretas.aims.service.calibration.ToolResultValidatorService.class),
                mock(com.cretas.aims.service.ParameterExtractionLearningService.class));
        ReflectionTestUtils.setField(dispatch, "writeGuardService", writeGuard);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", permissiveEnforcer());
        sse = new SseStreamingService(null, null, null, null, new ObjectMapper(), null, null, null, null, null);
        singleWorker = Executors.newSingleThreadExecutor(r -> new Thread(r, "intent-sse-reuse-test"));
    }

    @AfterEach
    void tearDown() {
        sse.destroy();
        singleWorker.shutdownNow();
        AiTurnToolTrace.clear();
        AiTurnLlmUsage.clear();
    }

    private static ToolRbacEnforcer permissiveEnforcer() {
        PermissionService perm = mock(PermissionService.class);
        when(perm.hasAnyPermission(any(), any(String[].class))).thenReturn(true);
        UserRepository userRepo = mock(UserRepository.class);
        User u = new User();
        u.setId(USER_ID);
        u.setFactoryId(FACTORY);
        u.setRoleCode(ROLE);
        when(userRepo.findById(any())).thenReturn(Optional.of(u));
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", userRepo);
        ReflectionTestUtils.setField(guard, "permissionService", perm);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        return enforcer;
    }

    /** One /execute turn that calls a read tool through the real dispatch entry. */
    private void runReadTool(String toolName) {
        try {
            ToolExecutor tool = mock(ToolExecutor.class);
            when(tool.getToolName()).thenReturn(toolName);
            when(tool.getActionType()).thenReturn(ToolExecutor.ActionType.READ);
            when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
            if ("material_batch_query".equals(toolName)) {
                when(tool.getParametersSchema()).thenReturn(new MaterialBatchQueryTool().getParametersSchema());
            }
            when(tool.execute(any(), any())).thenReturn("{\"success\":true,\"message\":\"共 3 批\"}");
            AIIntentConfig intent = AIIntentConfig.builder().intentCode("MATERIAL_BATCH_QUERY")
                    .intentName("查物料批次").intentCategory("QUERY").sensitivityLevel("LOW")
                    .requiresApproval(false).toolName(toolName).build();
            IntentExecuteRequest request = IntentExecuteRequest.builder().intentCode(intent.getIntentCode())
                    .userInput("查一下物料批次").context(new HashMap<>()).build();
            dispatch.executeWithTool(tool, FACTORY, request, intent, USER_ID, ROLE,
                    (com.cretas.aims.dto.intent.IntentMatchResult) null);
            verify(tool).execute(any(), any());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void httpRequest(FilterChain chain) throws Exception {
        filter.doFilter(new MockHttpServletRequest("POST", "/api/mobile/F001/ai-intents/execute"),
                new MockHttpServletResponse(), chain);
    }

    private static void assertSingleOk(List<AiTurnToolTrace.Entry> tools, String toolName) {
        assertThat(tools).singleElement().satisfies(e -> {
            assertThat(e.toolName()).isEqualTo(toolName);
            assertThat(e.status()).isEqualTo(AiTurnToolTrace.STATUS_OK);
            assertThat(e.durationMs()).isGreaterThanOrEqualTo(0L);
        });
    }

    @Test
    void executeOnRequestThreadAuditRowListsTheTool() throws Exception {
        AtomicReference<List<AiTurnToolTrace.Entry>> seen = new AtomicReference<>();
        AtomicReference<AIAuditLog> row = new AtomicReference<>();
        httpRequest((req, res) -> {
            runReadTool("material_batch_query");
            seen.set(AiTurnToolTrace.snapshot());
            row.set(AiTurnAuditFields.applyAndClear(new AIAuditLog()));
        });

        assertSingleOk(seen.get(), "material_batch_query");
        assertThat(row.get().getToolCalls()).contains("\"tool\":\"material_batch_query\"").contains("\"status\":\"OK\"");
        assertThat(AiTurnToolTrace.active()).as("filter closed the request turn").isFalse();
    }

    @Test
    void executeStreamWorkerSeesTheToolEvenAfterTheRequestThreadFinished() throws Exception {
        CountDownLatch requestThreadDone = new CountDownLatch(1);
        CompletableFuture<List<AiTurnToolTrace.Entry>> seen = new CompletableFuture<>();
        CompletableFuture<AIAuditLog> row = new CompletableFuture<>();
        CompletableFuture<String> workerName = new CompletableFuture<>();
        httpRequest((req, res) -> sse.getSseExecutor().execute(() -> {
            try {
                // like SSE: the controller returns the emitter first, the filter clears the request thread
                requestThreadDone.await(5, TimeUnit.SECONDS);
                workerName.complete(Thread.currentThread().getName());
                runReadTool("inventory_stock_query");
                seen.complete(AiTurnToolTrace.snapshot());
                row.complete(AiTurnAuditFields.applyAndClear(new AIAuditLog()));
            } catch (Throwable t) {
                seen.completeExceptionally(t);
                row.completeExceptionally(t);
            }
        }));
        assertThat(AiTurnToolTrace.active()).as("request thread turn already cleared").isFalse();
        requestThreadDone.countDown();

        assertThat(workerName.get(5, TimeUnit.SECONDS)).isEqualTo("intent-sse");
        assertSingleOk(seen.get(5, TimeUnit.SECONDS), "inventory_stock_query");
        assertThat(row.get(5, TimeUnit.SECONDS).getToolCalls()).contains("\"tool\":\"inventory_stock_query\"");
    }

    @Test
    void reusedWorkerThreadNeverCarriesAnEarlierRequestsTools() throws Exception {
        AtomicReference<List<AiTurnToolTrace.Entry>> first = new AtomicReference<>();
        AtomicReference<List<AiTurnToolTrace.Entry>> second = new AtomicReference<>();
        AtomicReference<String> firstThread = new AtomicReference<>();
        AtomicReference<String> secondThread = new AtomicReference<>();

        httpRequest((req, res) -> runOn(AiTurnContext.propagate(() -> {
            firstThread.set(Thread.currentThread().getName() + "#" + Thread.currentThread().getId());
            runReadTool("tool_request_a");
            first.set(AiTurnToolTrace.snapshot());
        })));
        httpRequest((req, res) -> runOn(AiTurnContext.propagate(() -> {
            secondThread.set(Thread.currentThread().getName() + "#" + Thread.currentThread().getId());
            runReadTool("tool_request_b");
            second.set(AiTurnToolTrace.snapshot());
        })));
        // other pooled work on the same thread afterwards (no request turn of its own)
        AtomicReference<Boolean> leftoverActive = new AtomicReference<>();
        AtomicReference<List<AiTurnToolTrace.Entry>> leftover = new AtomicReference<>();
        runOn(() -> {
            AiTurnToolTrace.record("background_job_tool", 1L, AiTurnToolTrace.STATUS_OK);
            leftoverActive.set(AiTurnToolTrace.active());
            leftover.set(AiTurnToolTrace.snapshot());
        });

        assertThat(secondThread.get()).as("same worker thread reused").isEqualTo(firstThread.get());
        assertSingleOk(first.get(), "tool_request_a");
        assertSingleOk(second.get(), "tool_request_b");
        assertThat(leftoverActive.get()).as("worker restored to no turn after each task").isFalse();
        assertThat(leftover.get()).as("nothing left over / appended on the reused thread").isEmpty();
        assertThat(second.get()).extracting(AiTurnToolTrace.Entry::toolName).doesNotContain("tool_request_a");
    }

    private void runOn(Runnable task) {
        try {
            singleWorker.submit(task).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
