package com.cretas.aims.ai.audit;

import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.i18n.AiOutputLanguage;
import com.cretas.aims.i18n.RequestLocaleContext;

import java.util.LinkedHashMap;
import java.util.Map;

/** Bound to the existing HTTP turn, shared with the SSE worker and timeout callback. */
public final class AiDecisionTrace {
    private volatile String corrId;
    private volatile String reason;

    public static AiDecisionTrace current() {
        AiTurnLlmUsage.State state = AiTurnLlmUsage.currentTurn();
        return state == null ? new AiDecisionTrace() : state.decision;
    }

    public String corrId() { return corrId; }

    public void received(String id, Boolean degraded, String code) {
        // Keep the failing hop even if a subsequent decision succeeds.
        if (id != null && id.matches("[A-Za-z0-9_.:-]{1,100}") && (reason == null || Boolean.TRUE.equals(degraded))) {
            corrId = id;
        }
        if (Boolean.TRUE.equals(degraded) && ("ROUTES_EXHAUSTED".equals(code) || "FALLBACK_TIMEOUT".equals(code))) {
            reason = code;
        }
    }

    public void timeout() { reason = "FALLBACK_TIMEOUT"; }

    public void checkTimeout(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof java.net.SocketTimeoutException || cause instanceof java.util.concurrent.TimeoutException
                    || cause instanceof java.net.http.HttpTimeoutException) {
                timeout();
                return;
            }
        }
    }

    public void label(IntentExecuteResponse reply) {
        if (reason == null || reply == null) return;
        reply.setDegraded(true);
        reply.setDegradedReason(reason);
        reply.setDegradedNotice(AiOutputLanguage.degradedNotice(RequestLocaleContext.currentLanguage()));
    }

    public Object event(String name, Object data) {
        if (reason == null) return data;
        if ("result".equals(name) && data instanceof IntentExecuteResponse reply) label(reply);
        if (("complete".equals(name) || "error".equals(name)) && data instanceof Map<?, ?> fields) {
            var copy = new LinkedHashMap<Object, Object>(fields);
            copy.put("degraded", true);
            copy.put("degradedReason", reason);
            copy.put("degradedNotice", AiOutputLanguage.degradedNotice(RequestLocaleContext.currentLanguage()));
            return copy;
        }
        return data;
    }
}
