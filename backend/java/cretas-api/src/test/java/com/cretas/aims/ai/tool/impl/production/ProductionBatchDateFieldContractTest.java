package com.cretas.aims.ai.tool.impl.production;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.service.execution.ToolDispatchService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Query;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProductionBatchDateFieldContractTest {
    @Test
    void completionAndDefaultCreationUseDifferentAxesAtToolEntry() throws Exception {
        var repository = mock(ProductionBatchRepository.class);
        var rows = new ArrayList<Batch>();
        for (int i = 0; i < 58; i++) rows.add(new Batch(LocalDateTime.parse("2026-11-10T12:00:00"),
                i < 6 ? LocalDateTime.parse("2026-11-20T12:00:00") : null, i < 6));
        rows.add(new Batch(LocalDateTime.parse("2026-10-20T12:00:00"), LocalDateTime.parse("2026-11-20T12:00:00"), true));
        rows.add(new Batch(LocalDateTime.parse("2026-11-20T12:00:00"), null, false));
        when(repository.countVisibleCreatedBatches(eq("F006"), any(), any())).thenAnswer(call -> rows.stream()
                .filter(row -> inWindow(row.created(), call.getArgument(1), call.getArgument(2))).count());
        when(repository.countVisibleCompletedBatches(eq("F006"), any(), any())).thenAnswer(call -> rows.stream()
                .filter(Batch::completed).filter(row -> inWindow(row.end(), call.getArgument(1), call.getArgument(2))).count());
        var sql = ProductionBatchRepository.class.getMethod("countVisibleCompletedBatches",
                String.class, LocalDateTime.class, LocalDateTime.class).getAnnotation(Query.class).value();
        assertThat(sql).contains("b.end_time >= :from", "b.end_time < :until")
                .doesNotContain("b.created_at");
        var tool = new ProductionBatchCountTool(repository, mock(FactoryModuleAccess.class),
                Clock.fixed(Instant.parse("2026-11-25T00:00:00Z"), ZoneOffset.UTC));
        org.springframework.test.util.ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        var guard = mock(WriteGuardService.class);
        assertThat(tool.getParametersSchema()).containsEntry(ToolDispatchService.EXTRACT_OPTIONAL_FLAG, true);
        var mapper = new ObjectMapper();
        var context = Map.<String, Object>of("factoryId", "F006", "userId", 7L);
        String base = "\"startDate\":\"2026-11-01\",\"endDate\":\"2026-11-30\"";
        var created = mapper.readTree(invoke(tool, guard, context, "{" + base + "}"));
        var completed = mapper.readTree(invoke(tool, guard, context, "{" + base + ",\"dateField\":\"completed\"}"));
        assertThat(created.findValue("batchCount").asLong()).isEqualTo(59);
        assertThat(created.findValue("dateAxis").asText()).isEqualTo("createdAt");
        assertThat(completed.findValue("batchCount").asLong()).isEqualTo(7);
        assertThat(completed.findValue("dateAxis").asText()).isEqualTo("endTime");
    }

    private record Batch(LocalDateTime created, LocalDateTime end, boolean completed) {}

    private boolean inWindow(LocalDateTime date, LocalDateTime from, LocalDateTime until) {
        return date != null && !date.isBefore(from) && date.isBefore(until);
    }

    private String invoke(ProductionBatchCountTool tool, WriteGuardService guard, Map<String, Object> context,
                          String arguments) throws Exception {
        return ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.TOOL_DISPATCH_B, tool,
                        ToolCall.of("b414", tool.getToolName(), arguments), context)
                .readOnly(guard).role(Optional::empty));
    }
}
