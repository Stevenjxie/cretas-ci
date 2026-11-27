package com.cretas.aims.client;

import okhttp3.Request;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AiLevelRequestContractTest {
    @Test
    void decisionTicketSurvivesEmissionAndIsForwardedToUploadInTheSameWorker() {
        String ticket = "12345678-abcd-1234-aaaa-123456789abc." + "a".repeat(64);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(new MockHttpServletRequest()));
        Runnable worker;
        try {
            worker = AiLevelRequest.capture(true, () -> {
                var decision = new HttpHeaders();
                AiLevelRequest.forward(decision);
                assertNull(decision.getFirst("X-AI-Turn-Id"));
                AiLevelRequest.publishResponseTicket(ticket);
                assertEquals(ticket, AiLevelRequest.takeResponseTicket());
                assertNull(AiLevelRequest.takeResponseTicket());
                var upload = new Request.Builder().url("https://fixture.invalid");
                AiLevelRequest.forward(upload);
                assertEquals(ticket, upload.build().header("X-AI-Turn-Id"));
            });
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        worker.run();
        var later = new HttpHeaders();
        AiLevelRequest.forward(later);
        assertNull(later.getFirst("X-AI-Turn-Id"));
    }

    @Test
    void sameRequestKeepsTurnAcrossSyncTransportAndServletFreeStreamWorker() {
        var request = new MockHttpServletRequest();
        request.addHeader("X-AI-Level", "高级");
        String ticket = "12345678-abcd-1234-aaaa-123456789abc." + "a".repeat(64);
        request.addHeader("X-AI-Turn-Id", ticket);
        var post = new HttpHeaders();
        var sse = new Request.Builder().url("https://fixture.invalid");
        Runnable worker;
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            AiLevelRequest.forward(post);
            worker = AiLevelRequest.capture(true, () -> AiLevelRequest.forward(sse));
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        worker.run();

        assertEquals("!invalid", post.getFirst("X-AI-Level"));
        assertEquals("!invalid", sse.build().header("X-AI-Level"));
        assertEquals(ticket, post.getFirst("X-AI-Turn-Id"));
        assertEquals(ticket, sse.build().header("X-AI-Turn-Id"));
        var next = new HttpHeaders();
        AiLevelRequest.forward(next);
        assertNull(next.getFirst("X-AI-Turn-Id"));
    }
}
