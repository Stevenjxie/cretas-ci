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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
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

    private static final String FACTORY = "F-TURN-AUDIT";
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
        repository.deleteAll();
        AiTurnToolTrace.clear();
        AiTurnLlmUsage.clear();
    }

    @AfterEach
    void tearDown() {
        if (sse != null) {
            sse.destroy();
        }
        repository.deleteAll();
        AiTurnToolTrace.clear();
        AiTurnLlmUsage.clear();
    }

    private void httpRequest(String path, FilterChain chain) throws Exception {
        filter.doFilter(new MockHttpServletRequest("POST", path), new MockHttpServletResponse(), chain);
    }

    private List<AIAuditLog> turnRows() {
        return repository.findAll().stream()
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
    void executeTurnWritesExactlyOneRowWithIntentCodeAndTools() throws Exception {
        IntentExecutionOrchestrator orchestrator = mock(IntentExecutionOrchestrator.class);
        when(orchestrator.execute(eq(FACTORY), any(), eq(USER_ID), eq(ROLE))).thenAnswer(inv -> {
            AiTurnToolTrace.record("material_batch_query", 7L, AiTurnToolTrace.STATUS_OK);
            AiTurnLlmUsage.recordCall("dashscope", "qwen-plus", 100, 20, 300L);
            return IntentExecuteResponse.builder().intentRecognized(true).intentCode("MATERIAL_BATCH_QUERY")
                    .status("COMPLETED").message("共 3 批").build();
        });
        IntentExecutorServiceImpl service = facade(orchestrator);

        httpRequest("/api/mobile/" + FACTORY + "/ai-intents/execute",
                (req, res) -> service.execute(FACTORY, request("查一下物料批次 秘密参数X"), USER_ID, ROLE));

        List<AIAuditLog> rows = turnRows();
        assertThat(rows).hasSize(1);
        AIAuditLog row = rows.get(0);
        assertThat(row.getIntentCode()).isEqualTo("MATERIAL_BATCH_QUERY");
        assertThat(row.getFactoryId()).isEqualTo(FACTORY);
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
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    void executeOnThreadWithoutTurnWritesNothing() {
        IntentExecutionOrchestrator orchestrator = mock(IntentExecutionOrchestrator.class);
        when(orchestrator.execute(eq(FACTORY), any(), eq(USER_ID), eq(ROLE))).thenReturn(
                IntentExecuteResponse.builder().intentCode("MATERIAL_BATCH_QUERY").status("COMPLETED").build());
        IntentExecutorServiceImpl service = facade(orchestrator);
        assertThat(AiTurnToolTrace.active() || AiTurnLlmUsage.active()).as("scheduled-job thread: no turn").isFalse();

        IntentExecuteResponse answer = service.execute(FACTORY, request("定时任务"), USER_ID, ROLE);

        // Y: the turn really ran to the end
        verify(orchestrator, times(1)).execute(eq(FACTORY), any(), eq(USER_ID), eq(ROLE));
        assertThat(answer.getIntentCode()).isEqualTo("MATERIAL_BATCH_QUERY");
        // X: no row
        assertThat(repository.count()).isZero();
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

        httpRequest("/api/mobile/" + FACTORY + "/ai-intents/execute/stream",
                (req, res) -> sse.executeStream(FACTORY, request("库存还有多少"), USER_ID, ROLE));

        // the worker's finally: audit row first, then the trace; the trace call proves the finally finished
        verify(traceRecorder, timeout(10_000)).record(eq(FACTORY), eq(USER_ID), eq(ROLE), any(), anyLong(), any());
        List<AIAuditLog> rows = turnRows();
        assertThat(rows).hasSize(1);
        AIAuditLog row = rows.get(0);
        assertThat(row.getIntentCode()).isEqualTo("INVENTORY_STOCK_QUERY");
        assertThat(row.getIsSuccess()).isTrue();
        assertThat(row.getQuestion()).isNull();
        assertThat(row.getToolCalls()).contains("\"tool\":\"inventory_stock_query\"");
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    void streamSubmittedWithoutTurnWritesNothing() {
        FactoryAgentTraceRecorder traceRecorder = streamService("INVENTORY_STOCK_QUERY");

        sse.executeStream(FACTORY, request("定时任务"), USER_ID, ROLE);

        verify(traceRecorder, timeout(10_000)).record(eq(FACTORY), eq(USER_ID), eq(ROLE), any(), anyLong(), any());
        assertThat(repository.count()).isZero();
    }

    // ---------------------------------------------------------------- readers

    private record Stats(long total, Double avgMs, Double successRate, Map<String, Long> byType,
                         List<Long> activeUsers, long quotaRequests, Long quotaCost) { }

    private Stats stats(LocalDateTime since) {
        Map<String, Long> byType = new HashMap<>();
        for (Object[] r : repository.countRequestsByType(FACTORY, since)) {
            byType.put((String) r[0], ((Number) r[1]).longValue());
        }
        List<Long> users = repository.findMostActiveUsers(FACTORY, since, PageRequest.of(0, 10)).stream()
                .map(r -> ((Number) r[0]).longValue()).toList();
        return new Stats(repository.countTotalRequests(FACTORY, since),
                repository.calculateAverageResponseTime(FACTORY, since),
                repository.calculateSuccessRate(FACTORY, since), byType, users,
                repository.countQuotaConsumedRequests(FACTORY, since),
                repository.sumTotalQuotaCost(FACTORY, since));
    }

    @Test
    void usageStatisticsReadTheSameNumbersAfterAnAiTurnRow() throws Exception {
        LocalDateTime since = LocalDateTime.now().minusDays(1);
        repository.saveAndFlush(AIAuditLog.builder().factoryId(FACTORY).userId(9L).questionType("followup")
                .consumedQuota(true).quotaCost(2).isSuccess(true).responseTimeMs(1000L).build());
        Stats before = stats(since);
        assertThat(before.total()).isEqualTo(1);

        httpRequest("/api/mobile/" + FACTORY + "/ai-intents/execute",
                (req, res) -> writer.record(FACTORY, USER_ID, "MATERIAL_BATCH_QUERY", null, false, 50L));
        // Y: the AI_TURN row is really there (otherwise "unchanged" proves nothing)
        assertThat(turnRows()).hasSize(1);

        Stats after = stats(since);
        assertThat(after).isEqualTo(before);
        assertThat(after.byType()).containsOnlyKeys("followup");
        assertThat(after.activeUsers()).containsExactly(9L);
    }
}
