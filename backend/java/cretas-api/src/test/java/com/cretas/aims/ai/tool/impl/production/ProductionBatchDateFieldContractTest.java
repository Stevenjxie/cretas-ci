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
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProductionBatchDateFieldContractTest {
    @Test
    void completionAndDefaultCreationUseDifferentAxesAtToolEntry() throws Exception {
        var repository = mock(ProductionBatchRepository.class);
        // Same shape as the PG fixture: 58 November creations, six completed in November,
        // plus an October-created November completion and a November-created open batch.
        when(repository.countVisibleCreatedBatches(anyString(), any(), any())).thenReturn(59L);
        when(repository.countVisibleCompletedBatches(anyString(), any(), any())).thenReturn(7L);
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

    private String invoke(ProductionBatchCountTool tool, WriteGuardService guard, Map<String, Object> context,
                          String arguments) throws Exception {
        return ToolInvocationEntry.invoke(ToolInvocationEntry.Invocation
                .of(ToolInvocationEntry.Site.TOOL_DISPATCH_B, tool,
                        ToolCall.of("b414", tool.getToolName(), arguments), context)
                .readOnly(guard).role(Optional::empty));
    }
}
