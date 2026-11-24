package com.cretas.aims.client;

import okhttp3.Request;
import org.springframework.http.HttpHeaders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/** Carries the two selection hints through Java's stream executor. Python resolves the level. */
public final class AiLevelRequest {
    private static final String LEVEL = "X-AI-Level";
    private static final String TURN = "X-AI-Turn-Id";
    private static final Pattern LEVEL_ID = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
    private static final Pattern TICKET = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.[0-9a-f]{64}");
    private static final ThreadLocal<AiLevelRequest> STREAM_HINTS = new ThreadLocal<>();

    private final String level;
    private final String turn;
    private String responseTicket;

    private AiLevelRequest(String level, String turn) {
        this.level = level;
        this.turn = turn;
    }

    private static AiLevelRequest current() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var request = attributes.getRequest();
            String level = request.getHeader(LEVEL);
            String turn = request.getHeader(TURN);
            return new AiLevelRequest(level != null && !LEVEL_ID.matcher(level).matches() ? "!invalid" : level,
                    turn != null && TICKET.matcher(turn).matches() ? turn : null);
        }
        return STREAM_HINTS.get();
    }

    static void forward(HttpHeaders headers) {
        forward(headers::set);
    }

    static void forward(Request.Builder request) {
        forward(request::header);
    }

    private static void forward(BiConsumer<String, String> header) {
        AiLevelRequest hints = current();
        if (hints != null && hints.level != null) {
            header.accept(LEVEL, hints.level);
        }
        if (hints != null && hints.turn != null) {
            header.accept(TURN, hints.turn);
        }
    }

    public static Runnable capture(boolean assigned, Runnable task) {
        if (!assigned) {
            return task;
        }
        AiLevelRequest captured = current();
        return () -> {
            AiLevelRequest previous = STREAM_HINTS.get();
            install(captured);
            try {
                task.run();
            } finally {
                install(previous);
            }
        };
    }

    static void publishResponseTicket(String value) {
        if (value == null || !TICKET.matcher(value).matches()) {
            return;
        }
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && attributes.getResponse() != null) {
            var response = attributes.getResponse();
            response.setHeader(TURN, value);
            response.addHeader("Access-Control-Expose-Headers", TURN);
        } else if (STREAM_HINTS.get() != null) {
            STREAM_HINTS.get().responseTicket = value;
        }
    }

    public static String takeResponseTicket() {
        AiLevelRequest hints = STREAM_HINTS.get();
        if (hints == null) {
            return null;
        }
        var ticket = hints.responseTicket;
        hints.responseTicket = null;
        return ticket;
    }

    private static void install(AiLevelRequest hints) {
        if (hints == null) {
            STREAM_HINTS.remove();
        } else {
            STREAM_HINTS.set(hints);
        }
    }
}
