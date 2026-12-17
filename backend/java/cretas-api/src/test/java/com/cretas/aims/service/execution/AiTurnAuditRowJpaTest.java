package com.cretas.aims.service.execution;

import com.cretas.aims.ai.audit.AiTurnAuditRowWriter;
import com.cretas.aims.ai.audit.AiTurnLlmUsage;
import com.cretas.aims.ai.audit.AiTurnToolTrace;
import com.cretas.aims.ai.audit.AiTurnTraceCleanupFilter;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.AIAuditLog;
import com.cretas.aims.repository.AIAuditLogRepository;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.agentops.FactoryAgentTraceRecorder;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * AI-TURN-AUDIT-ROW-1202: the AI main path writes exactly one ai_audit_logs row (question_type AI_TURN, with
 * intent_code, tools, no question text) per /execute turn and per streamed turn, through the real entry
 * methods ({@link IntentExecutorServiceImpl#execute}, {@link SseStreamingService#executeStream} on the real
 * worker pool) into real Hibernate. A thread without a turn (scheduled job) writes nothing, and the usage
 * statistics in {@link AIAuditLogRepository} read the same numbers before and after an AI_TURN row appears.
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@Import(AiTurnAuditRowWriter.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AiTurnAuditRowJpaTest {

    // No request_id column and no session on a thrown worker. Carry a unique per-test
    // correlation key in the fixture factory id, which survives both paths.
    private final String factoryId = "F-TURN-" + UUID.randomUUID();
    private static final Long USER_ID = 31L;
    private static final String ROLE = "factory_super_admin";

    @Autowired
    AIAuditLogRepository repository;
    @Autowired
    AiTurnAuditRowWriter writer;
    @Autowired
    EntityManager entityManager;

    private final AiTurnTraceCleanupFilter filter = new AiTurnTraceCleanupFilter();
    private SseStreamingService sse;

    @BeforeEach
    void setUp() {
        AiTurnToolTrace.clear();
        AiTurnLlmUsage.clear();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        if (sse != null) {
            awaitWorker();
        }
        repository.deleteAll(requestRows());
        AiTurnToolTrace.clear();
        AiTurnLlmUsage.clear();
    }

    private void httpRequest(String path, FilterChain chain) throws Exception {
        filter.doFilter(new MockHttpServletRequest("POST", path), new MockHttpServletResponse(), chain);
    }

    private List<AIAuditLog> requestRows() {
        return entityManager.createQuery("select a from AIAuditLog a where a.factoryId = :factory", AIAuditLog.class)
                .setParameter("factory", factoryId).getResultList();
    }

    private List<AIAuditLog> turnRows() {
        return requestRows().stream()
                .filter(r -> AIAuditLog.QUESTION_TYPE_AI_TURN.equals(r.getQuestionType()))
                .toList();
    }

    private IntentExecutorServiceImpl facade(IntentExecutionOrchestrator orchestrator) {
        IntentExecutorServiceImpl service = new IntentExecutorServiceImpl(orchestrator,
                mock(SseStreamingService.class), mock(MultiIntentExecutionService.class),
                mock(ConversationMemoryService.class));
        ReflectionTestUtils.setField(service, "turnAuditRowWriter", writer);
        return service;
    }

    private static IntentExecuteRequest request(String text) {
        return IntentExecuteRequest.builder().userInput(text).context(new HashMap<>()).build();
    }

    // ---------------------------------------------------------------- /execute

    @Test
    void paymentTurnAuditsLoggedInSalesUserInsteadOfCallerSuppliedId() throws Exception {
        IntentExecutionOrchestrator orchestrator = mock(IntentExecutionOrchestrator.class);
        IntentExecuteRequest payment = request("登记收款");
        payment.setIntentCode("FINANCE_PAYMENT_RECORD");
        payment.getContext().put("userId", 999L);
        when(orchestrator.execute(factoryId, payment, USER_ID, "sales_manager"))
                .thenReturn(IntentExecuteResponse.builder().intentCode("FINANCE_PAYMENT_RECORD")
                        .status("PREVIEW").build());
        IntentExecutorServiceImpl service = facade(orchestrator);
        httpRequest("/api/mobile/" + factoryId + "/ai-intents/execute",
                (req, res) -> service.execute(factoryId, payment, USER_ID, "sales_manager"));
        verify(orchestrator).execute(factoryId, payment, USER_ID, "sales_manager");
        assertThat(turnRows()).singleElement().satisfies(row -> {
            assertThat(row.getIntentCode()).isEqualTo("FINANCE_PAYMENT_RECORD");
            assertThat(row.getUserId()).isEqualTo(USER_ID);
        });
    }

    @Test
    void executeTurnWritesExactlyOneRowWithIntentCodeAndTools() throws Exception {
        IntentExecutionOrchestrator orchestrator = mock(IntentExecutionOrchestrator.class);
        when(orchestrator.execute(eq(factoryId), any(), eq(USER_ID), eq(ROLE))).thenAnswer(inv -> {
            com.cretas.aims.ai.audit.AiDecisionTrace.current().received("b879-pg", true, "FALLBACK_TIMEOUT");
            AiTurnToolTrace.record("material_batch_query", 7L, AiTurnToolTrace.STATUS_OK);
            AiTurnLlmUsage.recordCall("dashscope", "qwen-plus", 100, 20, 300L);
            return IntentExecuteResponse.builder().intentRecognized(true).intentCode("MATERIAL_BATCH_QUERY")
                    .status("COMPLETED").message("共 3 批").build();
        });
        IntentExecutorServiceImpl service = facade(orchestrator);

        httpRequest("/api/mobile/" + factoryId + "/ai-intents/execute",
                (req, res) -> service.execute(factoryId, request("查一下物料批次 秘密参数X"), USER_ID, ROLE));

        List<AIAuditLog> rows = turnRows();
        assertThat(rows).hasSize(1);
        AIAuditLog row = rows.get(0);
        assertThat(row.getCorrId()).isEqualTo("b879-pg");
        assertThat(row.getReplyType()).isEqualTo(AIAuditLog.ReplyType.EXECUTED);
        assertThat(row.getDegradedReason()).isEqualTo("FALLBACK_TIMEOUT");
        assertThat(row.getReplyLength()).isEqualTo(5);
        assertThat(row.getIntentCode()).isEqualTo("MATERIAL_BATCH_QUERY");
        assertThat(row.getFactoryId()).isEqualTo(factoryId);
        assertThat(row.getUserId()).isEqualTo(USER_ID);
        assertThat(row.getIsSuccess()).isTrue();
        assertThat(row.getConsumedQuota()).isFalse();
        assertThat(row.getQuotaCost()).isZero();
        assertThat(row.getToolCalls()).contains("\"tool\":\"material_batch_query\"");
        assertThat(row.getModelName()).isEqualTo("qwen-plus");
        assertThat(row.getInputTokens()).isEqualTo(100);
        // no question text, no parameters
        Object[] nativeRow = (Object[]) entityManager.createNativeQuery(
                "SELECT question, intent_code FROM ai_audit_logs WHERE id = :id")
                .setParameter("id", row.getId()).getSingleResult();
        assertThat(nativeRow[0]).isNull();
        assertThat(nativeRow[1]).isEqualTo("MATERIAL_BATCH_QUERY");
        assertThat(requestRows().size()).isEqualTo(1);
    }

    @Test
    void executeOnThreadWithoutTurnWritesNothing() {
        IntentExecutionOrchestrator orchestrator = mock(IntentExecutionOrchestrator.class);
        when(orchestrator.execute(eq(factoryId), any(), eq(USER_ID), eq(ROLE))).thenReturn(
                IntentExecuteResponse.builder().intentCode("MATERIAL_BATCH_QUERY").status("COMPLETED").build());
        IntentExecutorServiceImpl service = facade(orchestrator);
        assertThat(AiTurnToolTrace.active() || AiTurnLlmUsage.active()).as("scheduled-job thread: no turn").isFalse();

        IntentExecuteResponse answer = service.execute(factoryId, request("定时任务"), USER_ID, ROLE);

        // Y: the turn really ran to the end
        verify(orchestrator, times(1)).execute(eq(factoryId), any(), eq(USER_ID), eq(ROLE));
        assertThat(answer.getIntentCode()).isEqualTo("MATERIAL_BATCH_QUERY");
        // X: no row
        assertThat(requestRows().size()).isZero();
    }

    @Test
    void executeTurnThatThrowsStillWritesOneFailedRowAndRethrows() {
        IntentExecutionOrchestrator orchestrator = mock(IntentExecutionOrchestrator.class);
        RuntimeException boom = new IllegalStateException("orchestrator failed");
        when(orchestrator.execute(eq(factoryId), any(), eq(USER_ID), eq(ROLE))).thenAnswer(inv -> {
            AiTurnToolTrace.record("material_batch_query", 7L, AiTurnToolTrace.STATUS_FAILED);
            throw boom;
        });
        IntentExecutorServiceImpl service = facade(orchestrator);

        assertThatThrownBy(() -> httpRequest("/api/mobile/" + factoryId + "/ai-intents/execute",
                (req, res) -> service.execute(factoryId, request("查一下物料批次"), USER_ID, ROLE)))
                .isSameAs(boom);

        // Y: the turn really reached the orchestrator
        verify(orchestrator, times(1)).execute(eq(factoryId), any(), eq(USER_ID), eq(ROLE));
        List<AIAuditLog> rows = turnRows();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getIsSuccess()).isFalse();
        assertThat(rows.get(0).getFactoryId()).isEqualTo(factoryId);
        assertThat(rows.get(0).getToolCalls()).contains("\"tool\":\"material_batch_query\"");
        assertThat(requestRows().size()).isEqualTo(1);
    }

    /** factory_id is varchar(50): this value fails at flush, inside the writer's own transaction. */
    private static final String FACTORY_TOO_LONG = "F-" + "X".repeat(60);

    @Test
    void writerSaveFailureNeverThrowsAndLeavesNoRow() throws Exception {
        boolean[] results = new boolean[2];
        httpRequest("/api/mobile/" + factoryId + "/ai-intents/execute", (req, res) -> {
            // before AI-TURN-AUDIT-ROW-1202 r2 this threw UnexpectedRollbackException from the commit
            results[0] = writer.record(FACTORY_TOO_LONG, USER_ID, "MATERIAL_BATCH_QUERY", null, true, 10L);
            // Y: the same writer in the same turn still commits a valid row (the failed save really ran and
            // rolled back on its own, it did not poison anything)
            results[1] = writer.record(factoryId, USER_ID, "MATERIAL_BATCH_QUERY", null, true, 10L);
        });

        assertThat(results[0]).isFalse();
        assertThat(results[1]).isTrue();
        assertThat(turnRows()).extracting(AIAuditLog::getFactoryId).containsExactly(factoryId);
    }

    @Test
    void executeAnswerUnaffectedWhenTheAuditRowFailsToSave() throws Exception {
        IntentExecutionOrchestrator orchestrator = mock(IntentExecutionOrchestrator.class);
        IntentExecuteResponse expected = IntentExecuteResponse.builder().intentRecognized(true)
                .intentCode("MATERIAL_BATCH_QUERY").status("COMPLETED").message("共 3 批").build();
        when(orchestrator.execute(eq(FACTORY_TOO_LONG), any(), eq(USER_ID), eq(ROLE))).thenReturn(expected);
        IntentExecutorServiceImpl service = facade(orchestrator);
        IntentExecuteResponse[] answer = new IntentExecuteResponse[1];

        httpRequest("/api/mobile/" + FACTORY_TOO_LONG + "/ai-intents/execute",
                (req, res) -> answer[0] = service.execute(FACTORY_TOO_LONG, request("查一下物料批次"), USER_ID, ROLE));

        verify(orchestrator, times(1)).execute(eq(FACTORY_TOO_LONG), any(), eq(USER_ID), eq(ROLE));
        assertThat(answer[0]).isSameAs(expected);
        assertThat(answer[0].getMessage()).isEqualTo("共 3 批");
        assertThat(requestRows().size()).isZero();
    }

    @Test
    void writerNeverThrowsWhenNoTransactionCanBeOpenedAndTakesNoConnectionWithoutTurn() throws Exception {
        PlatformTransactionManager brokenPool = mock(PlatformTransactionManager.class);
        when(brokenPool.getTransaction(any())).thenThrow(new CannotCreateTransactionException("pool exhausted"));
        AiTurnAuditRowWriter brokenWriter = new AiTurnAuditRowWriter(repository, brokenPool);

        // no turn (scheduled job): returns at once, never asks for a transaction / connection
        assertThat(brokenWriter.record(factoryId, USER_ID, "X", null, true, 1L)).isFalse();
        verifyNoInteractions(brokenPool);

        boolean[] result = {true};
        httpRequest("/api/mobile/" + factoryId + "/ai-intents/execute",
                (req, res) -> result[0] = brokenWriter.record(factoryId, USER_ID, "X", null, true, 1L));
        // Y: inside a turn it really tried to open its transaction
        verify(brokenPool, times(1)).getTransaction(any());
        assertThat(result[0]).isFalse();
        assertThat(requestRows().size()).isZero();
    }

    // ---------------------------------------------------------------- /execute/stream

    /** Real executeStream + worker pool; only the routing body (executeStreamAsync) is replaced. */
    private FactoryAgentTraceRecorder streamService(String intentCode) {
        sse = spy(new SseStreamingService(null, null, null, null, new ObjectMapper(), null, null, null, null, null));
        FactoryAgentTraceRecorder traceRecorder = mock(FactoryAgentTraceRecorder.class);
        ReflectionTestUtils.setField(sse, "factoryTraceRecorder", traceRecorder);
        ReflectionTestUtils.setField(sse, "turnAuditRowWriter", writer);
        SseStreamingService self = sse;
        doAnswer(inv -> {
            SseEmitter emitter = inv.getArgument(0);
            AiTurnLlmUsage.recordCall("deepseek", "deepseek-v4.1-flash", 588, 42, 300L);
            AiTurnToolTrace.record("inventory_stock_query", 5L, AiTurnToolTrace.STATUS_OK);
            self.noteStreamedIntent(emitter, intentCode);
            @SuppressWarnings("unchecked")
            Map<SseEmitter, IntentExecuteResponse> results =
                    (Map<SseEmitter, IntentExecuteResponse>) ReflectionTestUtils.getField(self, "lastStreamedResult");
            results.put(emitter, IntentExecuteResponse.builder().intentRecognized(true).status("COMPLETED")
                    .message("库存 12 箱").build());
            return null;
        }).when(sse).executeStreamAsync(any(), anyString(), any(), any(), any(), any());
        return traceRecorder;
    }

    @Test
    void streamTurnWritesExactlyOneRowOnTheWorkerWithIntentCodeAndTools() throws Exception {
        FactoryAgentTraceRecorder traceRecorder = streamService("INVENTORY_STOCK_QUERY");

        httpRequest("/api/mobile/" + factoryId + "/ai-intents/execute/stream",
                (req, res) -> sse.executeStream(factoryId, request("库存还有多少"), USER_ID, ROLE));

        awaitWorker();
        verify(traceRecorder).record(eq(factoryId), eq(USER_ID), eq(ROLE), any(), anyLong(), any());
        List<AIAuditLog> rows = turnRows();
        assertThat(rows).hasSize(1);
        AIAuditLog row = rows.get(0);
        assertThat(row.getIntentCode()).isEqualTo("INVENTORY_STOCK_QUERY");
        assertThat(row.getIsSuccess()).isTrue();
        assertStreamAudit(row, "OK", 588, 42);
        assertThat(row.getQuestion()).isNull();
        assertThat(row.getToolCalls()).contains("\"tool\":\"inventory_stock_query\"");
        assertThat(requestRows().size()).isEqualTo(1);
    }

    @Test
    void streamSubmittedWithoutTurnWritesNothing() throws InterruptedException {
        FactoryAgentTraceRecorder traceRecorder = streamService("INVENTORY_STOCK_QUERY");

        sse.executeStream(factoryId, request("定时任务"), USER_ID, ROLE);

        awaitWorker();
        verify(traceRecorder).record(eq(factoryId), eq(USER_ID), eq(ROLE), any(), anyLong(), any());
        assertThat(requestRows().size()).isZero();
    }

    @Test
    void streamWorkerThatThrowsStillWritesOneFailedRow() throws Exception {
        sse = spy(new SseStreamingService(null, null, null, null, new ObjectMapper(), null, null, null, null, null));
        FactoryAgentTraceRecorder traceRecorder = mock(FactoryAgentTraceRecorder.class);
        ReflectionTestUtils.setField(sse, "factoryTraceRecorder", traceRecorder);
        ReflectionTestUtils.setField(sse, "turnAuditRowWriter", writer);
        doAnswer(inv -> {
            AiTurnLlmUsage.recordCall("deepseek", "deepseek-v4.1-flash", null, null, 300L);
            AiTurnToolTrace.record("inventory_stock_query", 5L, AiTurnToolTrace.STATUS_FAILED);
            throw new IllegalStateException("worker failed");
        }).when(sse).executeStreamAsync(any(), anyString(), any(), any(), any(), any());

        httpRequest("/api/mobile/" + factoryId + "/ai-intents/execute/stream",
                (req, res) -> sse.executeStream(factoryId, request("库存还有多少"), USER_ID, ROLE));

        awaitWorker();
        // Y: the worker really ran the (throwing) body
        verify(sse).executeStreamAsync(any(), eq(factoryId), any(), eq(USER_ID), eq(ROLE), any());
        List<AIAuditLog> rows = turnRows();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getIsSuccess()).isFalse();
        assertThat(rows.get(0).getToolCalls()).contains("\"tool\":\"inventory_stock_query\"");
        assertStreamAudit(rows.get(0), "FAILED", null, null);
        // no streamed answer: no factory trace, still exactly one audit row
        verify(traceRecorder, never()).record(any(), any(), any(), any(), anyLong(), any());
        assertThat(requestRows().size()).isEqualTo(1);
    }

    private void awaitWorker() throws InterruptedException {
        // The worker writes in finally, synchronously committing REQUIRES_NEW before exit.
        // Waiting for termination also catches a second insert after the first becomes visible.
        var pool = sse.getSseExecutor();
        if (!pool.isShutdown()) {
            sse.destroy();
        }
        assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).as("SSE worker finished").isTrue();
    }

    private void assertStreamAudit(AIAuditLog row, String status, Integer input, Integer output) throws Exception {
        assertThat(row.getModelProvider()).isEqualTo("deepseek");
        assertThat(row.getModelName()).isEqualTo("deepseek-v4.1-flash");
        assertThat(row.getInputTokens()).isEqualTo(input);
        assertThat(row.getOutputTokens()).isEqualTo(output);
        var tools = new ObjectMapper().readTree(row.getToolCalls());
        assertThat(tools.size()).isEqualTo(1);
        assertThat(tools.get(0).path("tool").asText()).isEqualTo("inventory_stock_query");
        assertThat(tools.get(0).path("status").asText()).isEqualTo(status);
    }

    // ---------------------------------------------------------------- readers

    private record Stats(long total, Double avgMs, Double successRate, Map<String, Long> byType,
                         List<Long> activeUsers, long quotaRequests, Long quotaCost) { }

    private Stats stats(LocalDateTime since) {
        Map<String, Long> byType = new HashMap<>();
        for (Object[] r : repository.countRequestsByType(factoryId, since)) {
            byType.put((String) r[0], ((Number) r[1]).longValue());
        }
        List<Long> users = repository.findMostActiveUsers(factoryId, since, PageRequest.of(0, 10)).stream()
                .map(r -> ((Number) r[0]).longValue()).toList();
        return new Stats(repository.countTotalRequests(factoryId, since),
                repository.calculateAverageResponseTime(factoryId, since),
                repository.calculateSuccessRate(factoryId, since), byType, users,
                repository.countQuotaConsumedRequests(factoryId, since),
                repository.sumTotalQuotaCost(factoryId, since));
    }

    @Test
    void usageStatisticsReadTheSameNumbersAfterAnAiTurnRow() throws Exception {
        // Simulate a late commit from a different turn in the same database.
        AIAuditLog other = repository.saveAndFlush(AIAuditLog.builder().factoryId("F-" + UUID.randomUUID())
                .userId(USER_ID).questionType(AIAuditLog.QUESTION_TYPE_AI_TURN).isSuccess(false).build());
        try {
            checkUsageStatistics();
        } finally {
            repository.delete(other);
        }
    }

    private void checkUsageStatistics() throws Exception {
        LocalDateTime since = LocalDateTime.now().minusDays(1);
        repository.saveAndFlush(AIAuditLog.builder().factoryId(factoryId).userId(9L).questionType("followup")
                .consumedQuota(true).quotaCost(2).isSuccess(true).responseTimeMs(1000L).build());
        Stats before = stats(since);
        assertThat(before.total()).isEqualTo(1);

        httpRequest("/api/mobile/" + factoryId + "/ai-intents/execute",
                (req, res) -> writer.record(factoryId, USER_ID, "MATERIAL_BATCH_QUERY", null, false, 50L));
        // Y: the AI_TURN row is really there (otherwise "unchanged" proves nothing)
        assertThat(turnRows()).hasSize(1);

        Stats after = stats(since);
        assertThat(after).isEqualTo(before);
        assertThat(after.byType()).containsOnlyKeys("followup");
        assertThat(after.activeUsers()).containsExactly(9L);
    }
}
