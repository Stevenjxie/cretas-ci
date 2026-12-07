package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.report.ReportProductionTool;
import com.cretas.aims.ai.tool.impl.material.MaterialLowStockAlertTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class UnsupportedConditionsEntryContractTest {
    @Test void productionConditionsRefuseInBothHttpEntriesBeforeBusinessReads() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
        var reportService = mock(ReportService.class);
        var stockService = mock(MaterialBatchService.class);
        var report = new ReportProductionTool();
        var stock = new MaterialLowStockAlertTool();
        ReflectionTestUtils.setField(report, "objectMapper", mapper);
        ReflectionTestUtils.setField(stock, "objectMapper", mapper);
        ReflectionTestUtils.setField(report, "reportService", reportService);
        ReflectionTestUtils.setField(stock, "materialBatchService", stockService);
        var actor = h.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        try {
            for (var item : List.of(
                    new Object[]{report, "REPORT_PRODUCTION", "查询3号产线这周的生产报表", "3号产线"},
                    new Object[]{stock, "MATERIAL_LOW_STOCK_ALERT", "查询一号仓库的原料低库存预警", "一号仓库"})) {
                ToolExecutor tool = (ToolExecutor) item[0];
                String code = (String) item[1], input = (String) item[2], condition = (String) item[3];
                var intent = h.intent(code, code, tool.getToolName(), ToolExecutor.AccessMode.READ);
                when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
                h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                        .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
                var completion = mock(ChatCompletionResponse.class);
                when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
                when(h.llm.hasToolCalls(completion)).thenReturn(true);
                when(h.llm.getFirstToolCall(completion)).thenReturn(ToolCall.of("1", "extract_parameters",
                        mapper.writeValueAsString(Map.of("unsupportedConditions", List.of(condition)))));
                byte[] body = mapper.writeValueAsBytes(Map.of("userInput", input));
                var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                                .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                                .contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isOk()).andReturn().getResponse();
                var data = mapper.readTree(response.getContentAsByteArray()).path("data");
                assertThat(data.path("status").asText()).isEqualTo("NEED_MORE_INFO");
                assertThat(data.path("message").asText()).contains(condition, "去掉");
                var async = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute/stream", actor.factoryId())
                                .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                                .contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(request().asyncStarted()).andReturn();
                async.getAsyncResult(5000);
                String wire = mvc.perform(asyncDispatch(async)).andExpect(status().isOk()).andReturn()
                        .getResponse().getContentAsString(StandardCharsets.UTF_8);
                assertThat(wire).contains("NEED_MORE_INFO", condition);
                verifyNoInteractions(reportService, stockService);
            }
        } finally { h.sse.destroy(); }
    }
    @Test void negativeCasesRunBothEntriesAndApplyExpressibleDates() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
        var reportService = mock(ReportService.class);
        when(reportService.getProductionReport(anyString(), any(), any())).thenReturn(Map.of("marker", "RESULT"));
        var report = new ReportProductionTool();
        ReflectionTestUtils.setField(report, "objectMapper", mapper);
        ReflectionTestUtils.setField(report, "reportService", reportService);
        ReflectionTestUtils.setField(report, "clock", java.time.Clock.systemDefaultZone());
        var intent = h.intent("REPORT_PRODUCTION", "生产报表", report.getToolName(), ToolExecutor.AccessMode.READ);
        when(h.toolRegistry.getExecutor(report.getToolName())).thenReturn(Optional.of(report));
        var actor = h.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        try {
            for (var item : List.of(
                    new Object[]{"查询生产报表", List.of()},
                    new Object[]{"查询生产报表", List.of("虚构仓库")},
                    new Object[]{"本周的生产报表", List.of("本周")},
                    new Object[]{"查询3号产线这周的生产报表", List.of("3号产线"), false})) {
                String input = (String) item[0];
                boolean enabled = item.length < 3 || (boolean) item[2];
                ReflectionTestUtils.setField(h.toolDispatch, "unsupportedConditionsEnabled", enabled);
                h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                        .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
                var completion = mock(ChatCompletionResponse.class);
                when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
                when(h.llm.hasToolCalls(completion)).thenReturn(true);
                when(h.llm.getFirstToolCall(completion)).thenReturn(ToolCall.of("1", "extract_parameters",
                        mapper.writeValueAsString(Map.of("unsupportedConditions", item[1]))));
                byte[] body = mapper.writeValueAsBytes(Map.of("userInput", input));
                clearInvocations(reportService, h.llm);
                var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                                .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn().getResponse();
                var data = mapper.readTree(response.getContentAsByteArray()).path("data");
                assertThat(data.path("status").asText()).as(input).isEqualTo("SUCCESS");
                var async = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute/stream", actor.factoryId())
                                .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                                .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(request().asyncStarted()).andReturn();
                async.getAsyncResult(5000);
                String wire = mvc.perform(asyncDispatch(async)).andExpect(status().isOk()).andReturn()
                        .getResponse().getContentAsString(StandardCharsets.UTF_8);
                assertThat(wire).contains("SUCCESS");
                if (input.startsWith("本周")) {
                    var range = new com.cretas.aims.config.TimeNormalizationRules().normalize("本周", java.time.LocalDateTime.now()).orElseThrow();
                    verify(reportService, times(2)).getProductionReport(eq(actor.factoryId()),
                            eq(range.getStart().toLocalDate()), eq(range.getEnd().toLocalDate()));
                } else verify(reportService, times(2)).getProductionReport(eq(actor.factoryId()), any(), any());
                verify(h.llm, times(enabled ? 2 : 0)).chatWithTools(anyString(), anyString(), anyList());
            }
        } finally { h.sse.destroy(); }
    }


    @Test void unmigratedOptionalToolDoesNotCallExtractionInEitherEntry() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
        var tool = new com.cretas.aims.ai.tool.impl.material.MaterialExpiringAlertTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "materialBatchService", mock(MaterialBatchService.class));
        assertThat(((Map<?, ?>) tool.getParametersSchema().get("properties")).containsKey("unsupportedConditions")).isFalse();
        var intent = h.intent("MATERIAL_EXPIRING_ALERT", "临期预警", tool.getToolName(), ToolExecutor.AccessMode.READ);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        String input = "查询原料临期预警";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
        var actor = h.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        try {
            byte[] body = mapper.writeValueAsBytes(Map.of("userInput", input));
            var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                            .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn().getResponse();
            assertThat(mapper.readTree(response.getContentAsByteArray()).path("data").path("status").asText()).isEqualTo("SUCCESS");
            var async = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute/stream", actor.factoryId())
                            .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(request().asyncStarted()).andReturn();
            async.getAsyncResult(5000);
            assertThat(mvc.perform(asyncDispatch(async)).andExpect(status().isOk()).andReturn().getResponse()
                    .getContentAsString(StandardCharsets.UTF_8)).contains("SUCCESS");
            verify(h.llm, never()).chatWithTools(anyString(), anyString(), anyList());
        } finally { h.sse.destroy(); }
    }
}
