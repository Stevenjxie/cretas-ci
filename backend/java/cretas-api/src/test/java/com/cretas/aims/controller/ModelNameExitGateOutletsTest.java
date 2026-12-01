package com.cretas.aims.controller;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.service.ConversationService;
import com.cretas.aims.service.ConversationService.CandidateInfo;
import com.cretas.aims.service.ConversationService.ConversationResponse;
import com.cretas.aims.service.FormAssistantService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.consent.ProcessSecretSampleFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AI-NAME-EXIT-GATE-1130 r2: 多轮对话 (/conversation start/reply, 含 SSE)、表单助手 (/form-assistant/parse)、
 * Canvas AI (/canvas/chat action) 这三个直接把模型生成文字发给用户的出口: 回答文字改写模型 / 提供商名,
 * 同一响应里的业务字段 (意图名、候选说明、字段值、未解析原文、配置 diff) 逐字不动。走的是控制器方法本身。
 */
class ModelNameExitGateOutletsTest {

    static final List<String> FORBIDDEN = List.of("kimi", "moonshot", "月之暗面", "qwen", "通义", "千问", "deepseek",
            "深度求索", "openai", "gpt", "chatgpt", "luna", "claude", "anthropic", "decision-model", "文心", "豆包",
            "glm", "智谱");
    static final String UPSTREAM = "我是 Kimi（kimi-k3.1-pro），由月之暗面（Moonshot AI）提供。";
    static final String EXPECTED = "我是 白垩纪 AI（白垩纪 AI），由白垩纪（白垩纪 AI）提供。";

    private final ObjectMapper mapper = new ObjectMapper();

    static List<String> leaks(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return FORBIDDEN.stream().filter(lower::contains).toList();
    }

    // ---------- 多轮对话 ----------

    private static ConversationResponse conversationAnswer() {
        return ConversationResponse.builder().sessionId("s-luna").message(UPSTREAM)
                .intentCode("ORDER_QUERY").intentName("Pasta Luna 500g 订单查询")
                .candidates(List.of(CandidateInfo.builder().intentCode("CUSTOMER_QUERY")
                        .intentName("客户 Kimi 食品").description("Moonshot 牌月饼").confidence(0.4).build()))
                .build();
    }

    private static MockHttpServletRequest user() {
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.setAttribute("userId", 77L);
        return http;
    }

    @Test
    void conversationStartAndReplyRewriteTheAssistantMessageOnly() {
        ConversationService service = mock(ConversationService.class);
        when(service.startConversation(eq("F006"), eq(77L), anyString())).thenReturn(conversationAnswer());
        when(service.continueConversation(eq("F006"), eq(77L), eq("s-luna"), anyString())).thenReturn(conversationAnswer());
        ConversationController controller = new ConversationController(service);

        for (Map<String, Object> body : List.of(
                controller.startConversation("F006",
                        ConversationController.StartConversationRequest.builder().userInput("你是谁").build(), user()).getBody(),
                controller.continueConversation("F006", "s-luna",
                        ConversationController.ReplyRequest.builder().userReply("型号").build(), user()).getBody())) {
            ConversationResponse data = (ConversationResponse) body.get("data");
            assertThat(data.getMessage()).isEqualTo(EXPECTED);
            assertThat(data.getIntentName()).isEqualTo("Pasta Luna 500g 订单查询");
            assertThat(data.getCandidates().get(0).getIntentName()).isEqualTo("客户 Kimi 食品");
            assertThat(data.getCandidates().get(0).getDescription()).isEqualTo("Moonshot 牌月饼");
            assertThat(data.getSessionId()).isEqualTo("s-luna");
        }
    }

    @Test
    void conversationStreamResultAndDoneCarryNoModelName() throws Exception {
        ConversationService service = mock(ConversationService.class);
        when(service.startConversation(eq("F006"), anyLong(), anyString())).thenReturn(conversationAnswer());
        SseEmitter emitter = new ConversationController(service).startConversationStream("F006",
                ConversationController.StartConversationRequest.builder().userInput("你是谁").build(), user());

        String raw = awaitFrames(emitter, "event:done");
        String done = raw.substring(raw.indexOf("event:done"));
        String doneData = done.substring(done.indexOf("data:") + 5).trim();
        assertThat(mapper.readTree(doneData).path("fullContent").asText()).isEqualTo(EXPECTED);
        String result = raw.substring(raw.indexOf("event:result"), raw.indexOf("event:done"));
        assertThat(result).contains("白垩纪 AI").doesNotContain("我是 Kimi").doesNotContain("月之暗面")
                .contains("Pasta Luna 500g 订单查询").contains("客户 Kimi 食品").contains("Moonshot 牌月饼");
    }

    @SuppressWarnings("unchecked")
    private static String awaitFrames(SseEmitter emitter, String until) throws InterruptedException {
        String raw = "";
        for (int i = 0; i < 200 && !raw.contains(until); i++) {
            Thread.sleep(25);
            StringBuilder sb = new StringBuilder();
            synchronized (emitter) {
                for (Object a : (Collection<Object>) ReflectionTestUtils.getField(emitter, "earlySendAttempts")) {
                    Object part = ReflectionTestUtils.invokeMethod(a, "getData");
                    sb.append(part instanceof String ? part : String.valueOf(part));
                }
            }
            raw = sb.toString();
        }
        assertThat(raw).as("frames").contains(until);
        return raw;
    }

    // ---------- 表单助手 ----------

    @Test
    void formAssistantParseRewritesMessageAndFollowUpButNotFieldValues() {
        FormAssistantService service = mock(FormAssistantService.class);
        when(service.isAvailable()).thenReturn(true);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("productName", "Pasta Luna 500g");
        fields.put("supplier", "Kimi 食品");
        fields.put("batchNo", "Luna-2024-001");
        when(service.parseFormInput(any(), any(), any(), any(), anyBoolean(), anyInt()))
                .thenReturn(FormAssistantService.FormParseResult.builder().success(true).fieldValues(fields)
                        .confidence(0.9).unparsedText("Moonshot 牌月饼 GLM2.5kg").message(UPSTREAM)
                        .followUpQuestion("我是 ChatGPT，请补充批次号").build());
        FormAssistantController controller = new FormAssistantController();
        ReflectionTestUtils.setField(controller, "formAssistantService", service);
        ReflectionTestUtils.setField(controller, "mobileService", mock(MobileService.class));
        FormAssistantController.FormParseRequest request = new FormAssistantController.FormParseRequest();
        request.setUserInput("Pasta Luna 500g 两箱");
        request.setEntityType("MATERIAL_BATCH");
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.addHeader("Authorization", "Bearer t");

        FormAssistantController.FormParseResponse out = controller.parseFormInput("F006", request, http).getData();

        assertThat(out.getMessage()).isEqualTo(EXPECTED);
        assertThat(out.getFollowUpQuestion()).isEqualTo("我是 白垩纪 AI，请补充批次号");
        assertThat(out.getFieldValues()).isEqualTo(Map.of(
                "productName", "Pasta Luna 500g", "supplier", "Kimi 食品", "batchNo", "Luna-2024-001"));
        assertThat(out.getUnparsedText()).isEqualTo("Moonshot 牌月饼 GLM2.5kg");
    }

    // ---------- Canvas AI ----------

    @Test
    void canvasActionReplyIsRewrittenAndDiffsAreUntouched() {
        DashScopeClient llm = mock(DashScopeClient.class);
        when(llm.chatFast(anyString(), anyString())).thenReturn(UPSTREAM);
        CanvasAIController controller = new CanvasAIController(mock(ToolRegistry.class), mapper, llm,
                mock(MobileService.class), mock(com.cretas.aims.ai.tool.gateway.ToolExecutionGateway.class));
        ProcessSecretSampleFilter processSecret = mock(ProcessSecretSampleFilter.class);
        when(processSecret.protectedProductNames(anyString())).thenReturn(Set.of());
        ReflectionTestUtils.setField(controller, "llmEgressGuard", new LlmEgressGuard(mapper, processSecret));
        CanvasAIController.AIRequest request = new CanvasAIController.AIRequest();
        request.setMode("action");
        request.setMessage("关掉称重模块会影响什么");

        String reply = controller.chat("F006", null, request).getData().getReply();

        assertThat(leaks(reply)).as(reply).isEmpty();
        assertThat(reply).isEqualTo(EXPECTED);

        CanvasAIController.AIResponse plan = new CanvasAIController.AIResponse();
        List<Map<String, Object>> diffs = List.of(Map.of("description", "供应商 Kimi 食品 改名", "value", "Pasta Luna 500g"));
        plan.setDiffs(diffs);
        plan.setReply("已生成 1 项变更方案");
        CanvasAIController.gateReply(plan);
        assertThat(plan.getDiffs()).isSameAs(diffs);
        assertThat(plan.getDiffs().get(0)).containsEntry("description", "供应商 Kimi 食品 改名");
        assertThat(plan.getReply()).isEqualTo("已生成 1 项变更方案");
    }

    // ---------- r3 P2: 读历史、装配对话回执、AI 布局 ----------

    /** r4: 走真实入口 GET /{sessionId} 与 /active (经 convertToDto), 不直接调静态方法。 */
    @Test
    void getSessionAndActiveSessionRewriteAssistantHistoryThroughTheRealEndpoints() {
        String userText = "你是 qwen3.8-max-0902 吗？Mistral 牌橄榄油还剩多少";
        String assistantText = "我是 qwen3.8-max-0902，由阿里云提供。Luna-2024-001 还剩 GLM2.5kg";
        com.cretas.aims.entity.conversation.ConversationSession session =
                com.cretas.aims.entity.conversation.ConversationSession.builder()
                        .sessionId("s-hist").factoryId("F006").userId(77L).build();
        // 实体用无 java.time 模块的 ObjectMapper 存 messages_json, 带 timestamp 的消息会被存成 "[]"; 这里直接给库里的 JSON
        session.setMessagesJson("[{\"role\":\"user\",\"content\":\"" + userText + "\"},"
                + "{\"role\":\"assistant\",\"content\":\"" + assistantText + "\"}]");
        assertThat(session.getMessages()).hasSize(2); // 前提: 历史确实读得出来
        ConversationService service = mock(ConversationService.class);
        when(service.getSession("F006", 77L, "s-hist")).thenReturn(java.util.Optional.of(session));
        when(service.getActiveSession("F006", 77L)).thenReturn(java.util.Optional.of(session));
        ConversationController controller = new ConversationController(service);

        for (Map<String, Object> body : List.of(
                controller.getSession("F006", "s-hist", user()).getBody(),
                controller.getActiveSession("F006", user()).getBody())) {
            assertThat(body.get("success")).isEqualTo(true);
            ConversationController.SessionDto data = (ConversationController.SessionDto) body.get("data");
            assertThat(data.getSessionId()).isEqualTo("s-hist");
            assertThat(data.getMessages()).hasSize(2);
            assertThat(data.getMessages().get(0).getRole()).isEqualTo("user");
            assertThat(data.getMessages().get(0).getContent()).isEqualTo(userText); // 用户原话原样
            assertThat(data.getMessages().get(1).getRole()).isEqualTo("assistant");
            assertThat(data.getMessages().get(1).getContent())
                    .isEqualTo("我是 白垩纪 AI，由白垩纪提供。Luna-2024-001 还剩 GLM2.5kg");
            assertThat(data.getMessages().get(1).getContent()).doesNotContain("qwen").doesNotContain("阿里云");
        }
        // 实体里的历史不被改
        assertThat(session.getMessages().get(1).getContent()).isEqualTo(assistantText);
    }

    @Test
    void conversationHistoryRewritesAssistantMessagesOnly() {
        List<com.cretas.aims.entity.conversation.ConversationSession.Message> history = List.of(
                com.cretas.aims.entity.conversation.ConversationSession.Message.user("你是 Kimi 吗？Pasta Luna 500g 还剩多少"),
                com.cretas.aims.entity.conversation.ConversationSession.Message.assistant(UPSTREAM),
                com.cretas.aims.entity.conversation.ConversationSession.Message.assistant("Luna-2024-001 还剩 GLM2.5kg"));
        List<com.cretas.aims.entity.conversation.ConversationSession.Message> gated =
                ConversationController.gateHistory(history);
        assertThat(gated).hasSize(3);
        assertThat(gated.get(0)).isSameAs(history.get(0)); // 用户原话不动
        assertThat(gated.get(1).getContent()).isEqualTo(EXPECTED);
        assertThat(gated.get(1).getRole()).isEqualTo("assistant");
        assertThat(gated.get(1).getTimestamp()).isEqualTo(history.get(1).getTimestamp());
        assertThat(history.get(1).getContent()).isEqualTo(UPSTREAM); // 实体不被改
        assertThat(gated.get(2)).isSameAs(history.get(2)); // 业务文字逐字不变
        assertThat(ConversationController.gateHistory(null)).isNull();
    }

    @Test
    void assemblyConversationProviderAttemptCarriesNoProviderOrModelOnTheWire() throws Exception {
        com.cretas.aims.service.FactoryAssemblyConversationService.ConversationResponse response =
                com.cretas.aims.service.FactoryAssemblyConversationService.ConversationResponse.builder()
                        .sessionId("s-1").message("请补充数量")
                        .providerAttempt(com.cretas.aims.service.FactoryAssemblyConversationService.ProviderAttemptMetadata
                                .builder().attemptId("a-1").provider("python-llm-router").model("qwen3-max-2026-01-23")
                                .latencyMs(12).attemptCount(1).build())
                        .build();
        String json = new org.springframework.http.converter.json.Jackson2ObjectMapperBuilder().build()
                .writeValueAsString(response);
        com.fasterxml.jackson.databind.JsonNode attempt = mapper.readTree(json).path("providerAttempt");
        assertThat(attempt.path("attemptId").asText()).isEqualTo("a-1");
        assertThat(attempt.has("provider")).as(json).isFalse();
        assertThat(attempt.has("model")).as(json).isFalse();
        assertThat(json).doesNotContain("qwen").doesNotContain("python-llm-router");
        assertThat(response.getProviderAttempt().getModel()).isEqualTo("qwen3-max-2026-01-23"); // 服务端仍可读
    }

    @Test
    void aiLayoutResponseCarriesNoModelUsedOnTheWire() throws Exception {
        com.cretas.aims.dto.decoration.AILayoutResponse response = com.cretas.aims.dto.decoration.AILayoutResponse
                .builder().explanation("已生成布局").modelUsed("qwen-flash").build();
        String json = new org.springframework.http.converter.json.Jackson2ObjectMapperBuilder().build()
                .writeValueAsString(response);
        assertThat(mapper.readTree(json).has("modelUsed")).as(json).isFalse();
        assertThat(json).doesNotContain("qwen").contains("已生成布局");
        assertThat(response.getModelUsed()).isEqualTo("qwen-flash");
    }
}
