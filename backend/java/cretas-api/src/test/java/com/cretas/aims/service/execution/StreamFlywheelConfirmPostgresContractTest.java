package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.entity.intent.IntentFlywheelTurn;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.intent.flywheel.FlywheelTextProtector;
import com.cretas.aims.service.intent.flywheel.IntentFlywheelRecorder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The emitted card reference must identify the row written by the actual streaming entry.
 * Real PostgreSQL only: listed in scripts/ci/java-gate-pg-tests.txt; without CRETAS_WORKFLOW_PG_URL
 * (e.g. the fast-contracts shard) the class is skipped instead of failing.
 */
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_URL", matches = ".+")
class StreamFlywheelConfirmPostgresContractTest extends WriteOutcomeUnknownRealToolPostgresContractTest {
    @Test
    void streamedCardReferenceSurvivesPreviewAndConfirm() throws Exception {
        assertThat(System.getenv("CRETAS_WORKFLOW_PG_URL")).as("real PostgreSQL is required").isNotBlank();
        var fixture = new FallbackWriteToJavaEntryContractTest();
        fixture.setUp();
        try {
            var pipeline = (SseStreamingService) ReflectionTestUtils.getField(fixture, "httpPipeline");
            var intent = (com.cretas.aims.entity.config.AIIntentConfig) ReflectionTestUtils.getField(fixture, "complete");
            intent.setIntentCode("STOCK_OUT");
            intent.setToolName(tool.getToolName());
            var registry = (ToolRegistry) ReflectionTestUtils.getField(pipeline, "toolRegistry");
            when(registry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
            when(registry.isToolEnabledForFactory(FACTORY, tool.getToolName())).thenReturn(true);
            var streamDispatch = (ToolDispatchService) ReflectionTestUtils.getField(fixture, "dispatch");
            doReturn(Map.of()).when(streamDispatch).extractParametersWithLLM(anyString(), any(), eq(tool), anyMap());
            var intents = (AIIntentService) ReflectionTestUtils.getField(fixture, "aiIntentService");
            when(intents.getIntentByCode(FACTORY, "STOCK_OUT")).thenReturn(Optional.of(intent));
            var protector = mock(FlywheelTextProtector.class);
            when(protector.protect(anyString(), any(), any())).thenReturn(new FlywheelTextProtector.Protected(
                    IntentFlywheelTurn.SecrecyMode.TEXT_DROPPED, null, null, null, Map.of(), null));
            var recorder = new IntentFlywheelRecorder(flywheelTurns, protector, mapper);
            ReflectionTestUtils.invokeMethod(recorder, "setSynchronous", true);
            ReflectionTestUtils.setField(pipeline, "flywheelRecorder", recorder);
            var mvc = (MockMvc) ReflectionTestUtils.getField(fixture, "mvc");
            var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER, FACTORY, "operator");
            var request = mvc.perform(post("/api/mobile/{factoryId}/ai-intents/execute/stream", FACTORY)
                    .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor).header("Authorization", "Bearer operator")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(mapper.writeValueAsString(Map.of("userInput", "那道切块做完了，产量100",
                            "context", Map.of("batchId", "MB-1")))))
                    .andExpect(status().isOk()).andReturn();
            request.getAsyncResult(10000);
            var wire = mvc.perform(asyncDispatch(request)).andExpect(status().isOk()).andReturn()
                    .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            var lines = wire.lines().toList();
            int result = lines.indexOf("event:result");
            assertThat(result).as(wire).isGreaterThanOrEqualTo(0);
            var event = mapper.readTree(lines.get(result + 1).stripLeading().substring("data:".length()));
            assertThat(event.path("status").asText()).as(wire).isEqualTo("WRITE_CONFIRM_REQUIRED");
            var source = UUID.fromString(event.path("sourceTurnId").asText());
            for (int i = 0; i < 300 && recorder.recordedCount() == 0; i++) Thread.sleep(100);
            assertThat(recorder.recordedCount()).isEqualTo(1);
            var row = flywheelTurns.findAll().stream().filter(t -> source.toString().equals(t.getTurnId()))
                    .findFirst().orElseThrow();
            var proof = preview(source);
            assertThat(confirmEntry.confirm(FACTORY, proof, USER, "FACTORY_ADMIN").getStatus()).isEqualTo("SUCCESS");
            assertThat(flywheelTurns.findById(row.getId()).orElseThrow().getReaction())
                    .isEqualTo(IntentFlywheelTurn.Reaction.CONFIRMED);
        } finally {
            fixture.closeHttpPipeline();
        }
    }
}
