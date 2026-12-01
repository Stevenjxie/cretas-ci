package com.cretas.aims.ai.audit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Opens a fresh AI turn for every HTTP request and clears the per-request AI audit collectors ({@link AiTurnToolTrace}, {@link AiTurnLlmUsage}) before and
 * after every HTTP request: servlet threads are pooled, so whatever one request recorded must never end up
 * in the next request's audit row (AI-LLM-TOOLS-P01-1130 L2).
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class AiTurnTraceCleanupFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        clearAll();
        AiTurnLlmUsage.beginTurn();
        AiTurnToolTrace.beginTurn();
        try {
            chain.doFilter(request, response);
        } finally {
            clearAll();
        }
    }

    static void clearAll() {
        AiTurnToolTrace.clear();
        AiTurnLlmUsage.clear();
    }
}
