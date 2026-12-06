package com.cretas.aims.service.execution;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IntentDecisionLogContractTest {
    @Test void correlationReachesSseWorker() throws Exception {
        var service = new SseStreamingService(null, null, null, null,
                new com.fasterxml.jackson.databind.ObjectMapper(), null, null, null, null, null);
        MDC.put("correlationId", "corr-123");
        try {
            assertThat(service.getSseExecutor().submit(() -> MDC.get("correlationId")).get())
                    .isEqualTo("corr-123");
        } finally {
            MDC.remove("correlationId");
            service.getSseExecutor().shutdownNow();
        }
    }

    @Test void logsOnlyCodesForActualClarification() {
        var config = mock(IntentConfigManagementService.class);
        var gate = mock(IntentPermissionGate.class);
        var filter = mock(IntentAccessModeFilter.class);
        var service = new ClarificationCandidateService(config, gate, filter, new WriteGuardService());
        when(config.resolveBusinessDomain("F006")).thenReturn("FACTORY");
        when(config.hasPermission(eq("F006"), anyString(), eq("manager"))).thenReturn(true);
        when(gate.check(any(), eq(7L), eq("manager"))).thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        for (String code : List.of("ORDER_LIST", "ORDER_STATUS")) {
            var row = AIIntentConfig.builder().intentCode(code).intentName(code).businessType("FACTORY").sensitivityLevel("LOW").build();
            row.setIsActive(true);
            when(config.getIntentByCode("F006", code)).thenReturn(Optional.of(row));
        }
        var result = IntentMatchResult.builder().userInput("SENTINEL_PRIVATE_SENTENCE")
                .timingMs(Map.of("purposeConfirmationOnly", 1L))
                .topCandidates(List.of(
                        IntentMatchResult.CandidateIntent.builder().intentCode("ORDER_LIST").confidence(.7).build(),
                        IntentMatchResult.CandidateIntent.builder().intentCode("ORDER_STATUS").confidence(.6).build()))
                .build();
        Logger logger = (Logger) LoggerFactory.getLogger(ClarificationCandidateService.class);
        var appender = new ListAppender<ILoggingEvent>(); appender.start(); logger.addAppender(appender);
        MDC.put("correlationId", "corr-123");
        try {
            var clarification = service.clarify(result, "F006", 7L, "manager", "READ");
            assertThat(clarification.actions()).filteredOn(a -> "SELECT_INTENT".equals(a.getActionCode())).hasSize(2);
        }
        finally { MDC.remove("correlationId"); logger.detachAppender(appender); appender.stop(); }
        var lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(s -> s.startsWith("intent_clarify_built ")).toList();
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0)).contains("corr=corr-123", "factory=F006", "source=python_candidates", "ORDER_LIST", "ORDER_STATUS", "reason=")
                .doesNotContain("SENTINEL_PRIVATE_SENTENCE");
    }
}
