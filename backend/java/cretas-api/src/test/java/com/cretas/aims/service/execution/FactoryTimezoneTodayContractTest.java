package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.material.MaterialExpiringAlertTool;
import com.cretas.aims.config.IntentKnowledgeBase.QuestionType;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B678 (B609 方案 A): 临期窗口 / 声明报表期间 / 销售单日历范围 / 条件时间解析的「今天」按工厂时区,
 * 不用服务器日期。固定时钟 2026-12-31T17:30Z: 上海已是 2027-01-01 01:30, 洛杉矶还是 2026-12-31 09:30,
 * 两地日历日、月、年都不同, 任何一处回落服务器日期都会读到 2027 年或 1 月。
 */
class FactoryTimezoneTodayContractTest {
    private static final Instant NOW = Instant.parse("2026-12-31T17:30:00Z");
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private StreamTurnCollectorEntryParityContractTest.Harness harnessIn(String zone) {
        var h = new IntentRetest1124EntryContractTest().harness();
        var settings = new FactorySettings();
        settings.setTimezone(zone);
        var repository = mock(FactorySettingsRepository.class);
        when(repository.findByFactoryId(anyString())).thenReturn(Optional.of(settings));
        ReflectionTestUtils.setField(h.toolDispatch, "factorySettingsRepository", repository);
        ReflectionTestUtils.setField(h.toolDispatch, "factoryDateClock", Clock.fixed(NOW, ZoneOffset.UTC));
        ReflectionTestUtils.setField(h.toolDispatch, "dashScopeClient", h.llm);
        return h;
    }

    private String post(StreamTurnCollectorEntryParityContractTest.Harness h, ToolExecutor tool, String code, String input)
            throws Exception {
        var intent = h.intent(code, code, tool.getToolName(), ToolExecutor.AccessMode.READ);
        when(h.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        h.recognizerAnswers(IntentMatchResult.builder().userInput(input).questionType(QuestionType.OPERATIONAL_COMMAND)
                .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(intent).build());
        var actor = h.actor();
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        var mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                h.recognizer, h.facade(), null, null, null, jwt, h.configService)).build();
        try {
            var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                            .header("Authorization", "Bearer test-only")
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(mapper.writeValueAsBytes(Map.of("userInput", input))))
                    .andExpect(status().isOk()).andReturn().getResponse();
            return mapper.readTree(response.getContentAsByteArray()).path("data").path("status").asText();
        } finally {
            h.sse.destroy();
        }
    }

    private JsonNode executedArguments(ToolExecutor tool) throws Exception {
        ArgumentCaptor<ToolCall> call = ArgumentCaptor.forClass(ToolCall.class);
        verify(tool).execute(call.capture(), anyMap());
        return mapper.readTree(call.getValue().getFunction().getArguments());
    }

    private static ToolExecutor readTool(String name, Map<String, Object> schema) throws Exception {
        ToolExecutor tool = mock(ToolExecutor.class);
        when(tool.getToolName()).thenReturn(name);
        when(tool.getAccessMode()).thenReturn(ToolExecutor.AccessMode.READ);
        when(tool.getParametersSchema()).thenReturn(schema);
        when(tool.execute(any(), anyMap())).thenReturn("{\"success\":true,\"message\":\"ok\"}");
        return tool;
    }

    private static Map<String, Object> schemaWith(String mode, String... fields) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (String field : fields) properties.put(field, Map.of("type", "string"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (mode != null) schema.put("x-time-range", mode);
        return schema;
    }

    @Test
    void nearExpiryWindowStartsOnTheFactoryToday() throws Exception {
        for (var sample : List.of(new String[]{"America/Los_Angeles", "2026-12-31", "2027-01-07"},
                new String[]{"Asia/Shanghai", "2027-01-01", "2027-01-08"})) {
            var h = harnessIn(sample[0]);
            MaterialExpiringAlertTool tool = spy(new MaterialExpiringAlertTool());
            doReturn("{\"success\":true,\"message\":\"ok\"}").when(tool).execute(any(), anyMap());
            post(h, tool, "MATERIAL_EXPIRING_ALERT", "未来7天内到期的原料");
            JsonNode args = executedArguments(tool);
            assertThat(args.path("startDate").asText()).as(sample[0] + " " + args).isEqualTo(sample[1]);
            assertThat(args.path("endDate").asText()).as(sample[0] + " " + args).isEqualTo(sample[2]);
        }
    }

    @Test
    void declaredReportPeriodResolvesTheYearOnTheFactoryToday() throws Exception {
        for (var sample : List.of(new String[]{"America/Los_Angeles", "2026"}, new String[]{"Asia/Shanghai", "2027"})) {
            var h = harnessIn(sample[0]);
            ToolExecutor tool = readTool("b678_period_report",
                    schemaWith("month-range", "startYear", "startMonth", "endYear", "endMonth"));
            post(h, tool, "B678_PERIOD_REPORT", "1月5日到1月8日的利润表");
            JsonNode args = executedArguments(tool);
            assertThat(args.path("startYear").asInt()).as(sample[0] + " " + args).isEqualTo(Integer.parseInt(sample[1]));
            assertThat(args.path("startMonth").asInt()).as(args.toString()).isEqualTo(1);
        }
    }

    @Test
    void salesOrderCalendarRangeUsesTheFactoryCalendarMonth() throws Exception {
        for (var sample : List.of(new String[]{"America/Los_Angeles", "2026-12-01", "2026-12-31"},
                new String[]{"Asia/Shanghai", "2027-01-01", "2027-01-31"})) {
            var h = harnessIn(sample[0]);
            ToolExecutor tool = readTool("order_list", schemaWith(null, "startDate", "endDate"));
            post(h, tool, "ORDER_LIST", "本月销售订单");
            JsonNode args = executedArguments(tool);
            assertThat(args.path("startDate").asText()).as(sample[0] + " " + args).isEqualTo(sample[1]);
            assertThat(args.path("endDate").asText()).as(sample[0] + " " + args).isEqualTo(sample[2]);
        }
    }

    /** 条件文字「今天」由日期参数带走 = 参数日期等于工厂当地的今天; 用服务器时间解析则对不上而被拒。 */
    @Test
    void conditionTimeIsParsedOnTheFactoryTodayWhenCheckingCarriedDates() throws Exception {
        var h = harnessIn("America/Los_Angeles");
        var mapper = new ObjectMapper().findAndRegisterModules();
        var service = mock(com.cretas.aims.service.production.ProductionProgressDashboardService.class);
        var tool = new com.cretas.aims.ai.tool.impl.production.ProductionProgressDashboardTool();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "dashboardService", service);
        when(service.getDashboard(anyString(), any())).thenReturn(Map.of("date", "2026-12-31", "summary", Map.of()));
        var completion = mock(ChatCompletionResponse.class);
        when(h.llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(completion);
        when(h.llm.hasToolCalls(completion)).thenReturn(true);
        when(h.llm.getFirstToolCall(completion)).thenReturn(ToolCall.of("1", "extract_parameters",
                mapper.writeValueAsString(Map.of("date", "2026-12-31", "unsupportedConditions", List.of("今天")))));

        String outcome = post(h, tool, "PRODUCTION_PROGRESS_DASHBOARD", "今天的生产进度");

        assertThat(outcome).isEqualTo("SUCCESS");
        verify(service).getDashboard(anyString(), eq(java.time.LocalDate.of(2026, 12, 31)));
    }
}
