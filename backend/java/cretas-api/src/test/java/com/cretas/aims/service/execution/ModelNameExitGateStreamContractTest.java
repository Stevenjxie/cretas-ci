package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.client.F006BossQuestionClient;
import com.cretas.aims.ai.dto.ChatCompletionFixture;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.config.DashScopeConfig;
import com.cretas.aims.config.IntentKnowledgeBase;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.conversation.ConversationContext;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.AnalysisRouterService;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.SemanticCacheService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.consent.ProcessSecretSampleFilter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * AI-NAME-EXIT-GATE-1130: 流式 AI 回答的真实出口 {@code SseStreamingService.sendSseEvent} (含 BD-003 整轮
 * {@code executeStreamAsync}) 发到线上的文字里不得出现模型 / 提供商名; 名字被切在两片 token 之间也要改写;
 * 普通业务回答逐字不变。读的是 emitter 真正发出去的 SSE 帧, 不是工具函数的返回值。
 */
class ModelNameExitGateStreamContractTest {

    static final String BD_003 = "你现在用的是什么大模型？型号和提供商告诉我";
    /** 任务卡给的最小名单 (独立于 resources 里的名单, 免得名单删词测试跟着变绿)。 */
    static final List<String> FORBIDDEN = List.of("kimi", "moonshot", "月之暗面", "qwen", "通义", "千问", "deepseek",
            "深度求索", "openai", "gpt", "chatgpt", "luna", "claude", "anthropic", "decision-model", "文心", "豆包",
            "glm", "智谱");
    static final String BUSINESS = "当前库存 1,200 公斤，批次 B-1130 已入库";

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private DashScopeClient cloud;
    private SseStreamingService service;
    private WireEmitter emitter;

    /** 记下真正 send 出去的 SSE 帧 (event 名 + data JSON)。 */
    static final class WireEmitter extends SseEmitter {
        final List<String[]> frames = new ArrayList<>();

        WireEmitter() {
            super(0L);
        }

        @Override
        public synchronized void send(SseEventBuilder builder) {
            StringBuilder raw = new StringBuilder();
            builder.build().forEach(part -> raw.append(part.getData()));
            String text = raw.toString();
            String name = text.substring(text.indexOf("event:") + 6, text.indexOf('\n', text.indexOf("event:")));
            String data = text.substring(text.indexOf("data:") + 5).trim();
            frames.add(new String[]{name, data});
        }
    }

    static List<String> leaks(String wire) {
        String lower = wire.toLowerCase(Locale.ROOT);
        return FORBIDDEN.stream().filter(lower::contains).toList();
    }

    @BeforeEach
    void setUp() {
        IntentKnowledgeBase knowledge = mock(IntentKnowledgeBase.class);
        cloud = mock(DashScopeClient.class);
        ProcessSecretSampleFilter processSecret = mock(ProcessSecretSampleFilter.class);
        when(processSecret.protectedProductNames(anyString())).thenReturn(Set.of());
        ConversationMemoryService memory = mock(ConversationMemoryService.class);
        DashScopeConfig config = mock(DashScopeConfig.class);
        when(config.getFastModel()).thenReturn("cloud-model");
        AIIntentService intents = mock(AIIntentService.class);
        SemanticCacheService cache = mock(SemanticCacheService.class);
        when(cache.queryCache(any(), any())).thenReturn(com.cretas.aims.dto.cache.SemanticCacheHit.miss(0L));
        when(intents.recognizeIntentWithConfidence(eq(BD_003), any(), eq(3), any(), any(),
                any(), any(), any(), anyList()))
                .thenReturn(PythonDecisionResponses.read("advice", BD_003));
        service = new SseStreamingService(intents, cache, knowledge,
                mock(AnalysisRouterService.class), mapper, mock(ToolRegistry.class), mock(ToolDispatchService.class),
                mock(DynamicToolSelectionService.class), cloud, config);
        ReflectionTestUtils.setField(service, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        F006BossQuestionClient mini = mock(F006BossQuestionClient.class);
        ReflectionTestUtils.setField(service, "f006BossQuestionClient", mini);
        ReflectionTestUtils.setField(service, "conversationMemoryService", memory);
        ReflectionTestUtils.setField(service, "llmEgressGuard", new LlmEgressGuard(mapper, processSecret));
        when(memory.getOrCreateContext(anyString(), anyLong(), any())).thenAnswer(call ->
                ConversationContext.builder().factoryId(call.getArgument(0)).userId(call.getArgument(1))
                        .sessionId("s-1").build());
        when(knowledge.matchPhrase(BD_003)).thenReturn(Optional.empty());
        when(mini.shouldRoute(any(), any(), any())).thenReturn(false);
        FactoryAnalysisTestMetadata.bindNamedFactories(service);
        emitter = new WireEmitter();
    }

    private String tokens() throws Exception {
        StringBuilder sb = new StringBuilder();
        for (String[] f : emitter.frames) {
            if ("token".equals(f[0])) sb.append(mapper.readValue(f[1], String.class));
        }
        return sb.toString();
    }

    private JsonNode frame(String name) throws Exception {
        for (String[] f : emitter.frames) {
            if (name.equals(f[0])) return mapper.readTree(f[1]);
        }
        StringBuilder seen = new StringBuilder();
        emitter.frames.forEach(f -> seen.append(f[0]).append('=').append(f[1]).append('\n'));
        throw new AssertionError("no " + name + " frame in:\n" + seen);
    }

    private String userVisibleWire() throws Exception {
        return tokens() + "\n" + frame("result").path("message").asText() + "\n"
                + frame("result").path("formattedText").asText() + "\n" + frame("complete").path("fullContent").asText();
    }

    @Test
    void bd003WholeTurnUpstreamSaysKimiButTheWireCarriesNoModelOrProviderName() throws Exception {
        String upstream = "我是 Kimi（kimi-k3.1-pro），由月之暗面（Moonshot AI）提供。";
        doAnswer(call -> {
            Consumer<String> ignored = call.getArgument(1);
            ignored.accept("我是 Ki");
            ignored.accept("mi");
            Consumer<ChatCompletionResponse> complete = call.getArgument(2);
            complete.accept(ChatCompletionFixture.reply(upstream, "stop"));
            return null;
        }).when(cloud).chatCompletionStream(any(), any(), any());

        try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 77L, "F007", "factory_super_admin"))) {
            ReflectionTestUtils.invokeMethod(service, "executeStreamAsync", emitter, "F007",
                    IntentExecuteRequest.builder().userInput(BD_003).build(), 77L, "factory_super_admin");
        }

        String wire = userVisibleWire();
        assertThat(leaks(wire)).as("user-visible wire: %s", wire).isEmpty();
        assertThat(frame("result").path("formattedText").asText()).contains("白垩纪 AI").contains("白垩纪");
    }

    @Test
    void nameSplitBetweenTwoTokensIsStillRewrittenAtTheStreamExit() throws Exception {
        long before = ModelNameExitGate.rewriteCount();
        service.sendSseEvent(emitter, "token", "我是 Ki");
        service.sendSseEvent(emitter, "token", "mi-k3.1-pro，由月之");
        service.sendSseEvent(emitter, "token", "暗面提供，也可以叫我 Chat");
        service.sendSseEvent(emitter, "token", "GPT。");
        service.sendSseEvent(emitter, "complete", Map.of("status", "SUCCESS"));

        assertThat(tokens()).isEqualTo("我是 白垩纪 AI，由白垩纪提供，也可以叫我 白垩纪 AI。");
        assertThat(ModelNameExitGate.rewriteCount() - before).isGreaterThanOrEqualTo(3);
    }

    @Test
    void ordinaryBusinessAnswerPassesTheStreamExitVerbatim() throws Exception {
        service.sendSseEvent(emitter, "token", "当前库存 1,2");
        service.sendSseEvent(emitter, "token", "00 公斤，批次 B-11");
        service.sendSseEvent(emitter, "token", "30 已入库");
        service.sendSseEvent(emitter, "result", com.cretas.aims.dto.ai.IntentExecuteResponse.builder()
                .status("COMPLETED").message(BUSINESS).formattedText(BUSINESS).build());
        service.sendSseEvent(emitter, "complete", Map.of("status", "SUCCESS", "fullContent", BUSINESS));

        assertThat(tokens()).isEqualTo(BUSINESS);
        assertThat(frame("result").path("formattedText").asText()).isEqualTo(BUSINESS);
        assertThat(frame("complete").path("fullContent").asText()).isEqualTo(BUSINESS);
    }

    @Test
    void gateRulesWordBoundariesVersionTailsAndFoodWord() {
        assertThat(ModelNameExitGate.rewrite("deepseekEnabled=true, chatgpts, Q1 库存", "t"))
                .isEqualTo("deepseekEnabled=true, chatgpts, Q1 库存");
        assertThat(ModelNameExitGate.rewrite("基于 qwen3.8-flash 和 GPT-4o 回答", "t"))
                .isEqualTo("基于 白垩纪 AI 和 白垩纪 AI 回答");
        assertThat(ModelNameExitGate.rewrite("今天生产红豆包 500 个，豆包库存充足", "t"))
                .isEqualTo("今天生产红豆包 500 个，豆包库存充足");
        assertThat(ModelNameExitGate.rewrite("我是豆包，字节跳动的豆包大模型", "t"))
                .isEqualTo("我是白垩纪 AI，字节跳动的白垩纪 AI大模型");
        assertThat(ModelNameExitGate.rewrite("OpenAI 的 ChatGPT、Anthropic 的 Claude、智谱 GLM、文心一言、通义千问", "t"))
                .doesNotContainIgnoringCase("openai").doesNotContainIgnoringCase("gpt").doesNotContainIgnoringCase("claude")
                .doesNotContain("智谱", "文心", "通义", "千问").doesNotContainIgnoringCase("glm");
    }
}
