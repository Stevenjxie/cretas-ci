package com.cretas.aims.client;

import okhttp3.Request;
import org.springframework.http.HttpHeaders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/** Carries the level selection and turn identity through Java's stream executor. */
public final class AiLevelRequest {
    private static final String LEVEL = "X-AI-Level";
    private static final String TURN = "X-AI-Turn-Id";
    private static final String CLIENT_TURN = "X-AI-Client-Turn-Id";
    private static final Pattern LEVEL_ID = Pattern.compile("[a-z][a-z0-9_-]{0,31}");
    private static final Pattern CLIENT_TURN_ID = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    private static final Pattern TICKET = Pattern.compile("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.[0-9a-f]{64}");
    private static final ThreadLocal<AiLevelRequest> STREAM_HINTS = new ThreadLocal<>();
    private static final String REQUEST_HINTS = AiLevelRequest.class.getName();

    private final String level;
    private final String clientTurn;
    private String turn;
    private String responseTicket;

    private AiLevelRequest(String level, String turn, String clientTurn) {
        this.level = level;
        this.turn = turn;
        this.clientTurn = clientTurn;
    }

    private static AiLevelRequest current() {
        AiLevelRequest worker = STREAM_HINTS.get();
        if (worker != null) {
            return worker;
        }
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            var request = attributes.getRequest();
            if (request.getAttribute(REQUEST_HINTS) instanceof AiLevelRequest hints) {
                return hints;
            }
            String level = request.getHeader(LEVEL);
            String turn = request.getHeader(TURN);
            String clientTurn = request.getHeader(CLIENT_TURN);
            var hints = new AiLevelRequest(level != null && !LEVEL_ID.matcher(level).matches() ? "!invalid" : level,
                    turn != null && TICKET.matcher(turn).matches() ? turn : null,
                    clientTurn != null && CLIENT_TURN_ID.matcher(clientTurn).matches() ? clientTurn : null);
            request.setAttribute(REQUEST_HINTS, hints);
            return hints;
        }
        return null;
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
        if (hints != null && hints.clientTurn != null) {
            header.accept(CLIENT_TURN, hints.clientTurn);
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
        AiLevelRequest hints = current();
        if (hints != null) {
            hints.turn = value;
        }
        if (STREAM_HINTS.get() != null) {
            hints.responseTicket = value;
        } else if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && attributes.getResponse() != null) {
            var response = attributes.getResponse();
            response.setHeader(TURN, value);
            response.addHeader("Access-Control-Expose-Headers", TURN);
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
