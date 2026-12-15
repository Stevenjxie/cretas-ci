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
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void requiredReadOutsideOptInNeverRefuses(boolean enabled) throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
        ReflectionTestUtils.setField(h.toolDispatch, "unsupportedConditionsEnabled", enabled);
        var tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn("outside_read");
        when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(tool.getParametersSchema()).thenReturn(Map.of("type", "object", "properties",
                Map.of("name", Map.of("type", "string")), "required", List.of("name")));
        when(tool.execute(any(), anyMap())).thenReturn("{\"success\":true,\"data\":{\"marker\":\"ok\"}}");
        var intent = h.intent("OUTSIDE_READ", "外部读取", tool.getToolName(), ToolExecutor.AccessMode.READ);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        String input = "查询青豆一号仓库";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
        var completion = mock(ChatCompletionResponse.class);
        when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
        when(h.llm.hasToolCalls(completion)).thenReturn(true);
        when(h.llm.getFirstToolCall(completion)).thenReturn(ToolCall.of("1", "extract_parameters",
                mapper.writeValueAsString(Map.of("name", "青豆", "unsupportedConditions", List.of("一号仓库")))));
        var actor = h.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        try {
            var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                    .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                    .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertThat(mapper.readTree(response.getContentAsByteArray()).path("data").path("status").asText()).isEqualTo("SUCCESS");
            var captor = org.mockito.ArgumentCaptor.forClass(List.class);
            verify(h.llm).chatWithTools(anyString(), anyString(), captor.capture());
            var schema = (com.cretas.aims.ai.dto.Tool) captor.getValue().get(0);
            assertThat(((Map<?, ?>) schema.getFunction().getParameters().get("properties")).containsKey("unsupportedConditions")).isFalse();
            verify(tool).execute(any(), anyMap());
        } finally { h.sse.destroy(); }
    }
    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> switchedOffCases() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of(new ReportProductionTool(), "产线", "查询3号产线的生产报表"),
                org.junit.jupiter.params.provider.Arguments.of(new com.cretas.aims.ai.tool.impl.report.ReportQualityTool(), "产品", "查询青豆产品的质量报表"),
                org.junit.jupiter.params.provider.Arguments.of(new MaterialLowStockAlertTool(), "仓库", "查询一号仓库的低库存"),
                org.junit.jupiter.params.provider.Arguments.of(new com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool(), "设备", "查询一号设备的生产进度"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("switchedOffCases")
    void switchedOffToolsDoNotExtractOrRefuse(ToolExecutor declared, String dimension, String input) throws Exception {
        assertThat(input).contains(dimension);
        assertThat(((Map<?, ?>) declared.getParametersSchema().get("properties")).containsKey("unsupportedConditions")).isFalse();
        var h = new IntentRetest1124EntryContractTest().harness();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
        ReflectionTestUtils.setField(h.toolDispatch, "unsupportedConditionsEnabled", false);
        var tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn(declared.getToolName());
        when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(tool.getParametersSchema()).thenReturn(declared.getParametersSchema());
        when(tool.execute(any(), anyMap())).thenReturn("{\"success\":true,\"data\":{\"marker\":\"ok\"}}");
        var intent = h.intent("TEST_" + declared.getToolName().toUpperCase(), dimension, tool.getToolName(), ToolExecutor.AccessMode.READ);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
        var actor = h.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        try {
            var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                    .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                    .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertThat(mapper.readTree(response.getContentAsByteArray()).path("data").path("status").asText()).isEqualTo("SUCCESS");
            verify(h.llm, never()).chatWithTools(anyString(), anyString(), anyList());
            verify(tool).execute(any(), anyMap());
            // Force the required-parameter extraction path while the switch is off.
            // The model may still emit an undeclared marker; it must not trigger the new refusal.
            var schema = new java.util.HashMap<String, Object>(declared.getParametersSchema());
            var properties = new java.util.HashMap<String, Object>();
            properties.putAll((Map<String, Object>) schema.get("properties"));
            properties.put("probe", Map.of("type", "string"));
            schema.put("properties", properties);
            schema.put("required", List.of("probe"));
            when(tool.getParametersSchema()).thenReturn(schema);
            var completion = mock(ChatCompletionResponse.class);
            when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
            when(h.llm.hasToolCalls(completion)).thenReturn(true);
            when(h.llm.getFirstToolCall(completion)).thenReturn(ToolCall.of("1", "extract_parameters",
                    mapper.writeValueAsString(Map.of("unsupportedConditions", List.of(dimension)) )));
            var second = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                    .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                    .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertThat(mapper.readTree(second.getContentAsByteArray()).path("data").path("status").asText()).isEqualTo("SUCCESS");
            verify(h.llm).chatWithTools(anyString(), anyString(), anyList());
        } finally { h.sse.destroy(); }
    }
    @Test void normalizedTimeSurvivesBothEntriesAndMissingModelOutput() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
        var service = mock(com.cretas.aims.service.production.ProductionProgressDashboardService.class);
        var tool = new com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "dashboardService", service);
        var yesterday = java.time.LocalDate.now().minusDays(1);
        when(service.getDashboard(anyString(), any())).thenAnswer(inv -> Map.of("date", inv.getArgument(1).toString(), "summary", Map.of()));
        var intent = h.intent("PRODUCTION_PROGRESS_DASHBOARD", "生产进度", tool.getToolName(), ToolExecutor.AccessMode.READ);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        String input = "昨天的生产进度";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
        var completion = mock(ChatCompletionResponse.class);
        when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
        when(h.llm.getFirstToolCall(completion)).thenReturn(ToolCall.of("1", "extract_parameters", "{}"));
        var actor = h.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        try {
            for (var day : List.of(yesterday, java.time.LocalDate.now())) {
              input = day.equals(yesterday) ? "昨天的生产进度" : "今天的生产进度";
              h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                      .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
              for (int scenario = 0; scenario < 3; scenario++) {
                ReflectionTestUtils.setField(h.toolDispatch, "unsupportedConditionsEnabled", scenario != 0);
                when(h.llm.hasToolCalls(completion)).thenReturn(scenario == 1);
                clearInvocations(service);
                byte[] body = mapper.writeValueAsBytes(Map.of("userInput", input));
                var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                        .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn().getResponse();
                var result = mapper.readTree(response.getContentAsByteArray()).path("data");
                assertThat(result.path("status").asText()).isEqualTo("SUCCESS");
                assertThat(result.toString()).doesNotContain("timeRangeNotApplied");
                assertThat(result.path("message").asText() + result.path("formattedText").asText())
                        .contains(day.toString()).doesNotContain("不能按时间筛选", "不限时间的结果");
                var async = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute/stream", actor.factoryId())
                        .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(request().asyncStarted()).andReturn();
                async.getAsyncResult(5000);
                String stream = mvc.perform(asyncDispatch(async)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                assertThat(stream).contains("SUCCESS", day.toString()).doesNotContain("timeRangeNotApplied", "不能按时间筛选", "不限时间的结果");
                var streamResult = streamResult(mapper, stream);
                assertThat(streamResult.path("message").asText() + streamResult.path("formattedText").asText())
                        .contains(day.toString()).doesNotContain("不能按时间筛选", "不限时间的结果");
                verify(service, times(2)).getDashboard(actor.factoryId(), day);
              }
            }
        } finally { h.sse.destroy(); }
    }

    @Test void unsupportedTimeOnStockIsDisclosedAndDashboardRangeIsRefused() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(h.toolDispatch, "unsupportedConditionsEnabled", false);
        var stockService = mock(MaterialBatchService.class);
        when(stockService.assessLowStock(anyString(), isNull())).thenReturn(new MaterialBatchService.LowStockAssessment(0, List.of(), List.of()));
        var stock = new MaterialLowStockAlertTool();
        ReflectionTestUtils.setField(stock, "objectMapper", mapper);
        ReflectionTestUtils.setField(stock, "materialBatchService", stockService);
        var dashboardService = mock(com.cretas.aims.service.production.ProductionProgressDashboardService.class);
        var dashboard = new com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool();
        ReflectionTestUtils.setField(dashboard, "objectMapper", mapper);
        ReflectionTestUtils.setField(dashboard, "dashboardService", dashboardService);
        var actor = h.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        try {
            for (var item : List.of(new Object[]{stock, "今天的原料低库存预警"}, new Object[]{dashboard, "这周的生产进度"})) {
                ToolExecutor tool = (ToolExecutor) item[0];
                String input = (String) item[1];
                var intent = h.intent("TEST_TIME", "查询", tool.getToolName(), ToolExecutor.AccessMode.READ);
                when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
                h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                        .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
                byte[] body = mapper.writeValueAsBytes(Map.of("userInput", input));
                var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                        .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk()).andReturn().getResponse();
                String wire = response.getContentAsString(StandardCharsets.UTF_8);
                if (tool == stock) {
                    assertThat(wire).contains("SUCCESS", "timeRangeNotApplied");
                    var stockResult = mapper.readTree(wire).path("data");
                    assertThat(stockResult.path("message").asText() + stockResult.path("formattedText").asText()).contains("不能按时间筛选");
                }
                else assertThat(wire).contains("这周", "单日");
                var async = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute/stream", actor.factoryId())
                        .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(request().asyncStarted()).andReturn();
                async.getAsyncResult(5000);
                String stream = mvc.perform(asyncDispatch(async)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
                if (tool == stock) {
                    assertThat(stream).contains("SUCCESS", "timeRangeNotApplied");
                    var stockResult = streamResult(mapper, stream);
                    assertThat(stockResult.path("message").asText() + stockResult.path("formattedText").asText()).contains("不能按时间筛选");
                }
                else assertThat(stream).contains("这周", "单日");
            }
            verify(stockService, times(2)).assessLowStock(actor.factoryId(), null);
            verifyNoInteractions(dashboardService);
        } finally { h.sse.destroy(); }
    }

    private static com.fasterxml.jackson.databind.JsonNode streamResult(ObjectMapper mapper, String stream) throws Exception {
        for (String event : stream.split("\\r?\\n\\r?\\n")) {
            if (event.contains("event:result")) {
                for (String line : event.split("\\r?\\n")) {
                    if (line.startsWith("data:")) return mapper.readTree(line.substring(5));
                }
            }
        }
        throw new AssertionError("Missing SSE result event: " + stream);
    }

    @Test void dashboardTodayIsCarriedThroughExecuteEntry() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
        var service = mock(com.cretas.aims.service.production.ProductionProgressDashboardService.class);
        var tool = new com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "dashboardService", service);
        var today = java.time.LocalDate.now();
        when(service.getDashboard(anyString(), any())).thenReturn(Map.of("date", today.toString(), "summary", Map.of()));
        var intent = h.intent("PRODUCTION_PROGRESS_DASHBOARD", "生产进度", tool.getToolName(), ToolExecutor.AccessMode.READ);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        String input = "今天的生产进度";
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
        var completion = mock(ChatCompletionResponse.class);
        when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
        when(h.llm.hasToolCalls(completion)).thenReturn(true);
        when(h.llm.getFirstToolCall(completion)).thenReturn(ToolCall.of("1", "extract_parameters",
                mapper.writeValueAsString(Map.of("date", today.toString(), "unsupportedConditions", List.of("今天")))));
        var actor = h.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        try {
            var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                    .header("Authorization", "Bearer test-only").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                    .contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertThat(mapper.readTree(response.getContentAsByteArray()).path("data").path("status").asText()).isEqualTo("SUCCESS");
            verify(service).getDashboard(actor.factoryId(), today);
        } finally { h.sse.destroy(); }
    }
    @Test void productionConditionsRefuseInBothHttpEntriesBeforeBusinessReads() throws Exception {
        var h = new IntentRetest1124EntryContractTest().harness();
        var mapper = new ObjectMapper().findAndRegisterModules();
        ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
        var reportService = mock(ReportService.class);
        var stockService = mock(MaterialBatchService.class);
        var report = new ReportProductionTool();
        var stock = new MaterialLowStockAlertTool();
        var dashboard = new com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool();
        ReflectionTestUtils.setField(dashboard, "objectMapper", mapper);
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
                    new Object[]{report, "REPORT_PRODUCTION", "W41 计划完成了多少品项", "W41 计划"},
                    new Object[]{dashboard, "PRODUCTION_PROGRESS_DASHBOARD", "W50 计划达成率多少", "W50"},
                    new Object[]{report, "REPORT_PRODUCTION", "查询3号产线这周的生产报表", "3号产线"},
                    new Object[]{report, "REPORT_PRODUCTION", "查询三号产线这周的生产报表", "3号产线"},
                    new Object[]{report, "REPORT_PRODUCTION", "查询3号产线这周的生产报表", "三号产线"},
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
                assertThat(data.path("aiMode").asText()).isEqualTo("READ");
                assertThat(data.path("resultData").path("unsupportedReadFilter").asBoolean()).isTrue();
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
                    new Object[]{"查询三号产线这周的生产报表", List.of("5号产线")},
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
