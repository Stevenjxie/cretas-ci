package com.cretas.aims.ai.audit;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.AIAuditLog;
import com.cretas.aims.entity.AIAuditLog.ReplyType;
import com.cretas.aims.repository.AIAuditLogRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * One {@code ai_audit_logs} row per AI question turn on the main path ({@code /execute} and
 * {@code /execute/stream}), AI-TURN-AUDIT-ROW-1202.
 *
 * <p>The row carries {@code question_type = AI_TURN}, the resolved {@code intent_code}, success, total time
 * and whatever this turn's {@link AiTurnLlmUsage} / {@link AiTurnToolTrace} collected (via
 * {@link AiTurnAuditFields#applyAndClear}). It never stores the question text or tool parameters, and it never
 * consumes quota ({@code consumed_quota = false, quota_cost = 0}); the usage statistics in
 * {@link AIAuditLogRepository} exclude {@code AI_TURN} so they keep their old meaning (AI analysis requests).
 *
 * <p>Only a thread with an open turn writes (HTTP filter / propagated to the SSE worker); scheduled jobs and other
 * threads without a turn write nothing and do not even take a connection. Failures are logged and swallowed: the
 * answer is never affected. The write runs in its own transaction (REQUIRES_NEW via a {@link TransactionTemplate},
 * not an annotation on {@link #record}) so a failure cannot mark a caller's transaction rollback-only, and so that
 * the commit-time {@code UnexpectedRollbackException} and the begin-time {@code CannotCreateTransactionException}
 * are thrown inside {@link #record}'s try/catch rather than from a proxy around it.
 */
@Slf4j
@Component
public class AiTurnAuditRowWriter {

    /** {@code question_type} of the per-turn row; statistics queries exclude it. */
    public static final String QUESTION_TYPE = AIAuditLog.QUESTION_TYPE_AI_TURN;

    static final int INTENT_CODE_MAX = 100;
    static final int SESSION_ID_MAX = 100;
    static final int ERROR_MESSAGE_MAX = 500;

    private final AIAuditLogRepository repository;
    /** REQUIRES_NEW: the row commits or rolls back on its own, never touching the caller's transaction. */
    private final TransactionTemplate ownTransaction;

    /** Production: the {@code @Primary} primaryTransactionManager; slice tests: the single transactionManager. */
    public AiTurnAuditRowWriter(AIAuditLogRepository repository, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.ownTransaction = new TransactionTemplate(transactionManager);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** True when this thread is inside an AI turn (HTTP request or SSE worker carrying the request's turn). */
    public static boolean turnOpen() {
        return AiTurnLlmUsage.active() || AiTurnToolTrace.active();
    }

    /**
     * Writes the turn row; never throws (also not when the save, the commit or opening the transaction fails).
     * Without an open turn it returns at once and takes no connection.
     *
     * @return true if a row was committed
     */
    public boolean record(String factoryId, Long userId, String intentCode, String sessionId,
                          boolean success, long responseTimeMs) {
        return record(factoryId, userId, intentCode, sessionId, success, success ? null : "FAILED", responseTimeMs, null, null);
    }

    /** The completion event can carry an SSE-only denial or failure. */
    public boolean recordOutcome(String factoryId, Long userId, String intentCode, String sessionId,
                                 IntentExecuteResponse response, String terminalStatus, long responseTimeMs) {
        String status = response == null ? null : response.getStatus();
        boolean responseDenied = isPermissionDenial(status);
        String denial = responseDenied ? status
                : isPermissionDenial(terminalStatus) ? terminalStatus : null;
        if (denial == null) {
            denial = AiTurnToolTrace.snapshot().stream().map(AiTurnToolTrace.Entry::status)
                    .filter(s -> AiTurnToolTrace.STATUS_REFUSED_PERMISSION.equals(s)
                            || AiTurnToolTrace.STATUS_REFUSED_WRITE.equals(s))
                    .findFirst().orElse(null);
        }
        String reason = denial;
        boolean success = response != null && denial == null && !failed(status) && !failed(terminalStatus);
        if (!success && denial == null) {
            // Do not persist response text, exception details, tool arguments or raw terminal values.
            reason = response == null ? "NO_RESPONSE" : response.getAuditFailureCode();
            if (reason == null || reason.isBlank()) {
                reason = failed(status) ? status : terminalStatus;
            }
        }
        String text = response == null ? null : response.getFormattedText();
        if (text == null || text.isBlank()) text = response == null ? null : response.getMessage();
        int length = text == null ? 0 : text.codePointCount(0, text.length());
        ReplyType type = replyType(response, intentCode, terminalStatus);
        if (type != ReplyType.EMPTY && Boolean.TRUE.equals(response == null ? null : response.getDegraded())) type = ReplyType.DEGRADED;
        return record(factoryId, userId, intentCode, sessionId, success, reason, responseTimeMs, type, length);
    }

    public static ReplyType replyType(IntentExecuteResponse response, String intentCode, String terminalStatus) {
        String status = response == null ? null : response.getStatus();
        String text = response == null ? null : response.getFormattedText();
        if (text == null || text.isBlank()) text = response == null ? null : response.getMessage();
        ReplyType type;
        if (response == null) type = ReplyType.ERROR;
        else if (text == null || text.isBlank()) type = ReplyType.EMPTY;
        else if (failed(status) || failed(terminalStatus) || isPermissionDenial(status) || isPermissionDenial(terminalStatus)
                || AiTurnToolTrace.snapshot().stream().anyMatch(entry -> AiTurnToolTrace.STATUS_REFUSED_PERMISSION.equals(entry.status())
                || AiTurnToolTrace.STATUS_REFUSED_WRITE.equals(entry.status()))) type = ReplyType.ERROR;
        else if ("NEED_CLARIFICATION".equals(status) || "NEED_MORE_INFO".equals(status)) type = ReplyType.CLARIFY;
        else if (Boolean.TRUE.equals(response.getIntentRecognized()) || intentCode != null) type = ReplyType.EXECUTED;
        else type = ReplyType.GENERIC;
        return type;
    }

    private static boolean failed(String status) {
        return "FAILED".equals(status) || "ERROR".equals(status);
    }

    private boolean record(String factoryId, Long userId, String intentCode, String sessionId,
                           boolean success, String errorMessage, long responseTimeMs,
                           ReplyType type, Integer length) {
        if (!turnOpen() || factoryId == null || factoryId.isBlank()) {
            return false;
        }
        try {
            String corrId = AiDecisionTrace.current().corrId();
            String diagnosticReason = AiDecisionTrace.current().reason();
            log.info("[ai-turn] corr={} replyType={} replyLength={} degradedReason={}", corrId, type, length, diagnosticReason);
            AIAuditLog row = AIAuditLog.builder()
                    .corrId(corrId)
                    .degradedReason(diagnosticReason)
                    .replyType(type)
                    .replyLength(length)
                    .factoryId(factoryId)
                    .userId(userId)
                    .questionType(QUESTION_TYPE)
                    .intentCode(cut(intentCode, INTENT_CODE_MAX))
                    .sessionId(cut(sessionId, SESSION_ID_MAX))
                    .consumedQuota(false)
                    .quotaCost(0)
                    .isSuccess(success)
                    .errorMessage(cut(errorMessage, ERROR_MESSAGE_MAX))
                    .responseTimeMs(Math.max(0L, responseTimeMs))
                    .cacheHit(false)
                    .build();
            AiTurnAuditFields.applyAndClear(row);
            ownTransaction.executeWithoutResult(status -> repository.saveAndFlush(row));
            return true;
        } catch (RuntimeException e) {
            log.warn("[ai-turn-audit] 每轮审计行写入失败 (不影响回答): factory={}, intent={}, reason={}",
                    factoryId, intentCode, e.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean isPermissionDenial(String status) {
        return status != null && switch (status) {
            case "PERMISSION_DENIED", "NO_PERMISSION", "SESSION_OWNERSHIP_DENIED", "FORBIDDEN", "DENIED" -> true;
            default -> false;
        };
    }

    private static String cut(String value, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
