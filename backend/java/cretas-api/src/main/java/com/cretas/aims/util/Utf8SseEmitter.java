package com.cretas.aims.util;

import org.springframework.http.MediaType;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;

/** Keeps SSE text in UTF-8 independently of the configured String converter. */
public final class Utf8SseEmitter extends SseEmitter {
    private static final MediaType CONTENT_TYPE = new MediaType(MediaType.TEXT_EVENT_STREAM, StandardCharsets.UTF_8);

    public Utf8SseEmitter(long timeout) {
        super(timeout);
    }

    @Override
    protected void extendResponse(ServerHttpResponse response) {
        super.extendResponse(response);
        response.getHeaders().setContentType(CONTENT_TYPE);
    }
}
