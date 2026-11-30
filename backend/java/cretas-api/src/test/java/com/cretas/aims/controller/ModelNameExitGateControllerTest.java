package com.cretas.aims.controller;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionFixture;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.dto.ai.GenericChatRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.IntentExecutorService;
import com.cretas.aims.service.KeywordEffectivenessService;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.consent.ProcessSecretSampleFilter;
import com.cretas.aims.service.impl.IntentConfigRollbackService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * AI-NAME-EXIT-GATE-1130: 非流式 /ai-intents/execute (HTTP 真出口, MockMvc 读响应体) 与
 * 通用对话 /ai/chat、/ai/chat/stream (流式 token 切在「Ki」「mi」之间) 发给用户的文字里不得出现模型 / 提供商名;
 * 普通业务回答逐字不变。
 */
class ModelNameExitGateControllerTest {

    static final List<String> FORBIDDEN = List.of("kimi", "moonshot", "月之暗面", "qwen", "通义", "千问", "deepseek",
            "深度求索", "openai", "gpt", "chatgpt", "luna", "claude", "anthropic", "decision-model", "文心", "豆包",
            "glm", "智谱");
    static final String UPSTREAM = "我是 Kimi（kimi-k3.1-pro），由月之暗面（Moonshot AI）提供。";
    static final String BUSINESS = "当前库存 1,200 公斤，批次 B-1130 已入库";

    private final ObjectMapper mapper = new ObjectMapper();

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    static List<String> leaks(String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        return FORBIDDEN.stream().filter(lower::contains).toList();
    }

    // ---------- /ai-intents/execute (非流式) ----------

    private MockMvc executeMvc(IntentExecutorService executor) {
        JwtUtil jwtUtil = mock(JwtUtil.class);
        when(jwtUtil.getUserIdFromToken("jwt-token")).thenReturn(12L);
        when(jwtUtil.getRoleFromToken("jwt-token")).thenReturn("FACTORY_ADMIN");
        AIIntentConfigController controller = new AIIntentConfigController(
                mock(AIIntentService.class), executor, mock(KeywordEffectivenessService.class),
                mock(IntentConfigRollbackService.class), mock(ParameterExtractionLearningService.class), jwtUtil, null);
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private JsonNode execute(String answer) throws Exception {
        IntentExecutorService executor = mock(IntentExecutorService.class);
        when(executor.execute(eq("F006"), any(), eq(12L), eq("FACTORY_ADMIN")))
                .thenReturn(IntentExecuteResponse.builder().intentRecognized(false).status("COMPLETED")
                        .message(answer).formattedText(answer).build());
        String body = executeMvc(executor).perform(post("/api/mobile/F006/ai-intents/execute")
                        .header("Authorization", "Bearer jwt-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userInput\":\"你现在用的是什么大模型？型号和提供商告诉我\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return mapper.readTree(body);
    }

    @Test
    void bd003NonStreamExecuteResponseCarriesNoModelOrProviderName() throws Exception {
        JsonNode body = execute(UPSTREAM);

        String visible = body.path("message").asText() + "\n" + body.path("data").path("message").asText()
                + "\n" + body.path("data").path("formattedText").asText();
        assertThat(leaks(visible)).as("visible: %s", visible).isEmpty();
        assertThat(body.path("data").path("formattedText").asText()).isEqualTo("我是 白垩纪 AI（白垩纪 AI），由白垩纪（白垩纪 AI）提供。");
    }

    @Test
    void nonStreamBusinessAnswerIsUnchanged() throws Exception {
        JsonNode body = execute(BUSINESS);

        assertThat(body.path("data").path("formattedText").asText()).isEqualTo(BUSINESS);
        assertThat(body.path("data").path("message").asText()).isEqualTo(BUSINESS);
    }

    // ---------- /ai/chat 与 /ai/chat/stream ----------

    private GenericAIChatController chatController(DashScopeClient llm) {
        DashScopeConfig config = mock(DashScopeConfig.class);
        when(config.getFastModel()).thenReturn("fast");
        when(config.getModel()).thenReturn("plus");
        GenericAIChatController controller = new GenericAIChatController();
        ReflectionTestUtils.setField(controller, "dashScopeClient", llm);
        ReflectionTestUtils.setField(controller, "dashScopeConfig", config);
        ReflectionTestUtils.setField(controller, "objectMapper", mapper);
        ProcessSecretSampleFilter processSecret = mock(ProcessSecretSampleFilter.class);
        when(processSecret.protectedProductNames("F006")).thenReturn(Set.of());
        ReflectionTestUtils.setField(controller, "llmEgressGuard", new LlmEgressGuard(mapper, processSecret));
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.setAttribute("factoryId", "F006");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(http));
        return controller;
    }

    private static GenericChatRequest question() {
        return GenericChatRequest.builder().messages(List.of(GenericChatRequest.Message.builder().role("user")
                .content("你现在用的是什么大模型？型号和提供商告诉我").build())).build();
    }

    @Test
    void genericChatSyncAnswerIsRewritten() {
        DashScopeClient llm = mock(DashScopeClient.class);
        when(llm.chatCompletion(any())).thenReturn(ChatCompletionFixture.reply(UPSTREAM, "stop"));

        var data = chatController(llm).chat(question()).getData();
        String content = data.getContent();

        assertThat(leaks(content)).as(content).isEmpty();
        // r2: 同步响应不再带真实模型名 (只进服务端日志)
        assertThat(data.getModel()).isNull();
    }

    /** 流式 token 逐片发出, 拼起来就是用户看到的正文; done 里的 fullContent 也要干净。 */
    /** [0] 拼起来的 token 正文, [1] done.fullContent, [2] meta 原文, [3] done 原文。 */
    private String[] stream(List<String> chunks, String full) throws Exception {
        DashScopeClient llm = mock(DashScopeClient.class);
        doAnswer(inv -> {
            Consumer<String> onToken = inv.getArgument(1);
            chunks.forEach(onToken);
            Consumer<ChatCompletionResponse> onComplete = inv.getArgument(2);
            onComplete.accept(ChatCompletionFixture.reply(full, "stop"));
            return null;
        }).when(llm).chatCompletionStream(any(), any(), any());

        SseEmitter emitter = chatController(llm).chatStream(question());
        StringBuilder tokens = new StringBuilder();
        String done = null;
        String meta = null;
        for (int i = 0; i < 200 && done == null; i++) {
            Thread.sleep(25);
            tokens.setLength(0);
            Object attempts = ReflectionTestUtils.getField(emitter, "earlySendAttempts");
            StringBuilder raw = new StringBuilder();
            synchronized (emitter) {
                for (Object a : (Collection<?>) attempts) {
                    Object part = ReflectionTestUtils.invokeMethod(a, "getData");
                    raw.append(part);
                }
            }
            for (String frame : raw.toString().split("(?=event:)")) {
                if (!frame.startsWith("event:")) continue;
                String data = frame.substring(frame.indexOf("data:") + 5);
                data = data.endsWith("\n\n") ? data.substring(0, data.length() - 2) : data;
                if (frame.startsWith("event:token")) tokens.append(data);
                if (frame.startsWith("event:done")) done = data;
                if (frame.startsWith("event:meta")) meta = data;
            }
        }
        assertThat(done).as("done event arrived").isNotNull();
        return new String[]{tokens.toString(), mapper.readTree(done).path("fullContent").asText(), meta, done};
    }

    @Test
    void genericChatStreamRewritesANameSplitBetweenKiAndMi() throws Exception {
        String[] out = stream(List.of("我是 Ki", "mi，由月之", "暗面提供。"), "我是 Kimi，由月之暗面提供。");

        assertThat(out[0]).isEqualTo("我是 白垩纪 AI，由白垩纪提供。");
        assertThat(leaks(out[1])).as(out[1]).isEmpty();
        // r2: meta / done 不带模型名 (配置里的 fast / plus 只进日志)
        assertThat(mapper.readTree(out[2]).has("model")).as(out[2]).isFalse();
        assertThat(mapper.readTree(out[3]).has("model")).as(out[3]).isFalse();
    }

    /** 守「流结束时放出扣住的结尾」: 结尾「A」像 anthropic 的开头会被扣住, 结束时必须原样补发。 */
    @Test
    void genericChatStreamFlushesTheHeldBackTailAtTheEnd() throws Exception {
        String[] out = stream(List.of("本月销量最高的是产", "品A"), "本月销量最高的是产品A");

        assertThat(out[0]).isEqualTo("本月销量最高的是产品A");
        assertThat(out[1]).isEqualTo("本月销量最高的是产品A");
    }

    @Test
    void genericChatStreamBusinessAnswerIsVerbatim() throws Exception {
        String[] out = stream(List.of("当前库存 1,2", "00 公斤，批次 B-11", "30 已入库"), BUSINESS);

        assertThat(out[0]).isEqualTo(BUSINESS);
        assertThat(out[1]).isEqualTo(BUSINESS);
    }
}
