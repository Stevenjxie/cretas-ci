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

    /** 守「流结束时放出扣住的结尾」(r2 P3): 结尾「A」像 anthropic 的开头会被扣住, complete 之前必须原样补发。 */
    @Test
    void heldBackTailIsFlushedBeforeTheTerminalEvent() throws Exception {
        service.sendSseEvent(emitter, "token", "本月销量最高的是产");
        service.sendSseEvent(emitter, "token", "品A");
        service.sendSseEvent(emitter, "complete", Map.of("status", "SUCCESS", "fullContent", "本月销量最高的是产品A"));

        assertThat(tokens()).isEqualTo("本月销量最高的是产品A");
        // 补发的结尾在 complete 之前
        assertThat(emitter.frames.get(emitter.frames.size() - 1)[0]).isEqualTo("complete");
        assertThat(emitter.frames.get(emitter.frames.size() - 2)[0]).isEqualTo("token");
    }

    /** 守「扣住的结尾在下一个非 token 事件之前放出」: 进度 / 结果事件整条改写, 不参与扣字, 不挪字。 */
    @Test
    void nonTokenEventsAreRewrittenWholeAndKeepTheirIdsAndOrder() throws Exception {
        service.sendSseEvent(emitter, "progress", Map.of("stage", "parsing", "id", "row-q", "message", "正在解析产品A"));
        service.sendSseEvent(emitter, "progress", Map.of("stage", "chart", "id", "row-r", "message", "生成图表"));
        service.sendSseEvent(emitter, "token", "结论：我是 Ki");
        service.sendSseEvent(emitter, "token", "mi");
        service.sendSseEvent(emitter, "progress", Map.of("stage", "chart", "id", "row-q", "message", "生成图表"));
        service.sendSseEvent(emitter, "result", Map.of("id", "row-r", "productName", "Pasta Luna 500g",
                "message", "我是 Kimi，由月之暗面提供", "batch", "Luna-2024-001",
                "supplier", "Kimi 食品"));
        service.sendSseEvent(emitter, "complete", Map.of("status", "SUCCESS"));

        List<String> names = emitter.frames.stream().map(f -> f[0]).toList();
        assertThat(names.stream().filter(n -> !"token".equals(n)).toList())
                .containsExactly("progress", "progress", "progress", "result", "complete");
        // 扣住的「Kimi」在第三个 progress 之前整段放出 (已改写)
        assertThat(names.lastIndexOf("token")).isLessThan(names.lastIndexOf("progress"));
        JsonNode first = mapper.readTree(emitter.frames.get(0)[1]);
        assertThat(first.path("id").asText()).isEqualTo("row-q");
        assertThat(first.path("message").asText()).isEqualTo("正在解析产品A");
        JsonNode second = mapper.readTree(emitter.frames.get(1)[1]);
        assertThat(second.path("id").asText()).isEqualTo("row-r");
        assertThat(second.path("message").asText()).isEqualTo("生成图表");
        JsonNode third = mapper.readTree(emitter.frames.get(names.lastIndexOf("progress"))[1]);
        assertThat(third.path("id").asText()).isEqualTo("row-q");
        assertThat(third.path("message").asText()).isEqualTo("生成图表");
        assertThat(tokens()).isEqualTo("结论：我是 白垩纪 AI");
        JsonNode result = frame("result");
        assertThat(result.path("message").asText()).isEqualTo("我是 白垩纪 AI，由白垩纪提供");
        assertThat(result.path("productName").asText()).isEqualTo("Pasta Luna 500g");
        assertThat(result.path("batch").asText()).isEqualTo("Luna-2024-001");
        assertThat(result.path("id").asText()).isEqualTo("row-r");
        // 业务字段里就算有名单词 (供应商「Kimi 食品」) 也不改: 只改回答字段
        assertThat(result.path("supplier").asText()).isEqualTo("Kimi 食品");
    }

    /** 流式切成任意两片, 拼起来与整段改写逐字一致 (扣字 + 安全切口不改变结果)。 */
    @Test
    void streamingAtEverySplitPointEqualsWholeTextRewrite() {
        List<String> samples = List.of(
                "我是 Kimi（kimi-k3.1-pro），由月之暗面（Moonshot AI）提供。",
                "我是豆包，字节跳动的豆包大模型",
                "阿里云的通义千问和 qwen3.8-flash 都可以",
                "我是 Claude，由 Anthropic 开发",
                "OpenAI 的 ChatGPT、Anthropic 的 Claude、智谱 GLM、文心一言、通义千问",
                "本月销量最高的是产品A，Pasta Luna 500g 卖了 GLM2.5kg",
                "该批次由豆包车间生产，Luna-2024-001 入库",
                "推荐 qwen3-max-2026-01-23 和 gpt-4o-2024-08-06，别用 claude-3-5-sonnet-20241022。",
                "我是 Claude 3.5 Sonnet，由 Anthropic 开发", "我是 Llama 3。客户 Claude 3 箱",
                "Mistral AI 的 Mixtral", "Luna-2024-001 批次 2026-01-23 入库");
        samples = new java.util.ArrayList<>(samples);
        samples.addAll(DATED_MODEL_IDS);
        samples.addAll(BRAND_NEGATIVE_CONTROLS);
        samples.addAll(BRAND_EXEMPTION_LEAKS.keySet());
        samples.addAll(List.of("Mistral 推荐的橄榄油", "我是 Kimi，番茄酱库存 30 箱"));
        List<String> r7 = r7StreamSamples();
        samples.addAll(r7);
        for (String text : samples) {
            String whole = ModelNameExitGate.rewrite(text, "t");
            for (int cut = 0; cut <= text.length(); cut++) {
                ModelNameExitGate.Stream st = ModelNameExitGate.stream("t");
                String out = st.feed(text.substring(0, cut)) + st.feed(text.substring(cut)) + st.flush();
                assertThat(out).as("split at %d of %s", cut, text).isEqualTo(whole);
            }
        }
        // r7: 逐字喂入也与整句一致
        for (String text : r7) {
            ModelNameExitGate.Stream st = ModelNameExitGate.stream("t");
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < text.length(); i++) out.append(st.feed(text.substring(i, i + 1)));
            out.append(st.flush());
            assertThat(out.toString()).as("char by char %s", text).isEqualTo(ModelNameExitGate.rewrite(text, "t"));
        }
    }

    private static List<String> r7StreamSamples() {
        List<String> r7 = new java.util.ArrayList<>();
        r7.addAll(R7_WHITESPACE_POSITIVES.keySet());
        r7.addAll(R7_PREFIX_POSITIVES.keySet());
        r7.addAll(R7_CJK_SELF_POSITIVES.keySet());
        r7.addAll(R7_NEGATIVES);
        r7.addAll(List.of("由　Anthropic　开发", "字节跳动的  豆包", "我是讯飞星火", "我是腾讯混元大模型", "我是  文心一言"));
        // r7b: 每个切点都测
        r7.addAll(List.of("我叫豆包", "叫做 Claude", "这种面点叫做豆包"));
        r7.addAll(R7B_NAMING_NEGATIVES);
        r7.addAll(R7B_POSITIVES.keySet());
        r7.addAll(R7C_DO_NEGATIVES);
        r7.addAll(List.of(CAP_AT_LIMIT + " 回答", CAP_OVER_PARTIAL + "el 回答", CAP_OVER_OPEN + "DeepSeek"));
        return r7;
    }

    /** r7b (复审: 「这种面点叫做豆包」被改写; 豆包在食品厂是面点): 命名前缀 叫做 / 名叫 后面的 context_only 中文名不改。 */
    static final List<String> R7B_NAMING_NEGATIVES = List.of(
            "这种面点叫做豆包", "这道菜名叫豆包", "小笼包也叫做豆包吗", "他名叫百度", "这款酱叫做百川牌");

    /** r7c: 左侧上下文只认两字词「叫做」, 不认单字「做」(r7b 误把单字做放进 cjk_left_ok)。 */
    static final List<String> R7C_DO_NEGATIVES = List.of(
            "这台机器做豆包模型", "师傅做豆包助手", "工人做豆包 模型", "做百度AI的推广", "当做豆包大模型来用");

    @Test
    void r7cSingleDoCharacterIsNotLeftContextButJiaozuoWordIs() {
        for (String text : R7C_DO_NEGATIVES) {
            assertThat(ModelNameExitGate.rewrite(text, "t")).as(text).isSameAs(text);
        }
        assertThat(ModelNameExitGate.rewrite("叫做豆包大模型", "t")).isEqualTo("叫做白垩纪 AI大模型");
        assertThat(ModelNameExitGate.rewrite("这种面点叫做豆包", "t")).isEqualTo("这种面点叫做豆包");
    }

    /** r7b 阳性: 自报身份前缀 (A 组) 照旧连中文名一起改; 命名前缀 (B 组) 后的拉丁名照改; always 中文名在哪都改。 */
    static final java.util.Map<String, String> R7B_POSITIVES = orderedMap(
            "我叫豆包", "我叫白垩纪 AI",
            "我是豆包饮料助手", "我是白垩纪 AI饮料助手",
            "本助手是豆包", "本助手是白垩纪 AI",
            "我是一个豆包助手", "我是一个白垩纪 AI助手",
            "叫做 Claude", "叫做 白垩纪 AI",
            "名叫 Luna 的助手", "名叫 白垩纪 AI 的助手",
            "叫做通义", "叫做白垩纪 AI",
            "我叫做豆包", "我叫做白垩纪 AI",
            "我名叫豆包", "我名叫白垩纪 AI",
            "叫做豆包大模型", "叫做白垩纪 AI大模型",
            "名叫Kimi", "名叫白垩纪 AI");

    /** 流式扣尾总长度上限 (maxTriggerRaw = 29 + 2 × 15 = 59) 的样本: 每段空白都是 16 个。 */
    static final String W16 = " ".repeat(16);
    static final String CAP_AT_LIMIT = "xx Mistral AI" + W16 + "旗下的" + W16 + "decision-model";
    static final String CAP_OVER_PARTIAL = "Mistral" + W16 + "AI" + W16 + "旗下的" + W16 + "decision-mod";
    static final String CAP_OVER_OPEN = "Mistral" + W16 + "AI" + W16 + "旗下的" + W16;

    @Test
    void r7bNamingPrefixKeepsFoodNamesAndSelfPrefixStillRewrites() {
        assertThat(R7B_NAMING_NEGATIVES).hasSize(5);
        assertThat(R7B_POSITIVES).hasSize(11);
        for (String text : R7B_NAMING_NEGATIVES) {
            assertThat(ModelNameExitGate.rewrite(text, "t")).as(text).isSameAs(text);
        }
        R7B_POSITIVES.forEach((text, expected) -> assertThat(ModelNameExitGate.rewrite(text, "t")).as(text).isEqualTo(expected));
        // 命名前缀后接中文名不为自报身份扣尾: 「叫做豆」只扣「豆」(豆包大模型 的开头), 不扣「叫做」; 接拉丁名照扣
        assertThat(ModelNameExitGate.holdLength("这种面点叫做豆")).isEqualTo(1);
        assertThat(ModelNameExitGate.holdLength("他名叫百")).isEqualTo(1);
        assertThat(ModelNameExitGate.holdLength("叫做 Cl")).isEqualTo(5);
        assertThat(ModelNameExitGate.holdLength("叫做")).isEqualTo(2);
    }

    /** 触发组合最长 29 字 (mistral ai 旗下的 decision-model), 正则可匹配的两段空白各 ≤16: 原文上限 29 + 2 × 15。 */
    @Test
    void r7bStreamHoldTotalCapIsPinned() {
        assertThat(ModelNameExitGate.maxTrigger).isEqualTo(29);
        assertThat(ModelNameExitGate.maxTriggerRaw).isEqualTo(59);
        // 正好在上限处: 整个「厂商 + 16 空白 + 的 + 16 空白 + 型号」都扣住
        assertThat(ModelNameExitGate.holdLength(CAP_AT_LIMIT)).isEqualTo(59);
        assertThat(CAP_AT_LIMIT.length() - 3).isEqualTo(59);
        // 名字内部的空白 (Mistral{16}AI) 折叠后也像触发前缀, 只有总长度上限挡住它: 不限时会扣 72 / 60
        assertThat(ModelNameExitGate.holdLength(CAP_OVER_PARTIAL)).isEqualTo(12);
        assertThat(ModelNameExitGate.holdLength(CAP_OVER_OPEN)).isZero();
        for (String text : List.of(CAP_AT_LIMIT, CAP_OVER_PARTIAL, CAP_OVER_OPEN)) {
            assertThat(ModelNameExitGate.holdLength(text)).as(text).isLessThanOrEqualTo(ModelNameExitGate.maxTriggerRaw);
        }
    }

    /** r7 (P2-1/P2-2): 前缀与名字之间任意空白 (多个半角空格 / Tab / 全角 U+3000), 整句与流式都改。 */
    static final java.util.Map<String, String> R7_WHITESPACE_POSITIVES = orderedMap(
            "我是  Claude 咖啡顾问", "我是  白垩纪 AI 咖啡顾问",
            "我是\tClaude 咖啡", "我是\t白垩纪 AI 咖啡",
            "我是　Claude", "我是　白垩纪 AI",
            "我是　Claude 咖啡顾问", "我是　白垩纪 AI 咖啡顾问",
            "我是  Kimi 品牌顾问", "我是  白垩纪 AI 品牌顾问",
            "我叫 \t　Luna 饮品助手", "我叫 \t　白垩纪 AI 饮品助手");

    /** r7 (P2-3): 新前缀 本助手是 / 我是一个 / I am / I'm / I’m (大小写不敏感)。 */
    static final java.util.Map<String, String> R7_PREFIX_POSITIVES = orderedMap(
            "本助手是 Claude", "本助手是 白垩纪 AI",
            "本助手是 Luna 饮品助手", "本助手是 白垩纪 AI 饮品助手",
            "我是一个 Claude 咖啡顾问", "我是一个 白垩纪 AI 咖啡顾问",
            "I am Claude", "I am 白垩纪 AI",
            "I'm Llama", "I'm 白垩纪 AI",
            "i am claude, your assistant", "i am 白垩纪 AI, your assistant",
            "I’m Luna 橄榄油 assistant", "I’m 白垩纪 AI 橄榄油 assistant",
            "I AM　Kimi 品牌顾问", "I AM　白垩纪 AI 品牌顾问");

    /** r7 (P2-4): 自报身份前缀后中文型号名紧跟汉字也改。 */
    static final java.util.Map<String, String> R7_CJK_SELF_POSITIVES = orderedMap(
            "我是豆包饮料助手", "我是白垩纪 AI饮料助手",
            "我叫豆包", "我叫白垩纪 AI",
            "我是  豆包饮料助手", "我是  白垩纪 AI饮料助手");

    /** r7 负对照: 作为 不是前缀; I am 后面不是型号名; 无前缀的中文名照旧豁免; 英文前缀要词边界; 空白上限 16。 */
    static final List<String> R7_NEGATIVES = List.of(
            "作为 Luna 的经销商", "作为 Claude 咖啡的老顾客", "I am buying Luna olive oil", "Luna 橄榄油的客服电话",
            "我们是 Luna 橄榄油的经销商", "豆包子", "由豆包车间生产", "今天吃了豆包", "Hi am Claude Rossi",
            "我是" + " ".repeat(17) + "Claude 咖啡顾问");

    @Test
    void r7WhitespaceNewPrefixesAndCjkAfterPrefixAreRewritten() {
        assertThat(R7_WHITESPACE_POSITIVES).hasSize(6);
        assertThat(R7_PREFIX_POSITIVES).hasSize(8);
        assertThat(R7_CJK_SELF_POSITIVES).hasSize(3);
        for (java.util.Map<String, String> table : List.of(R7_WHITESPACE_POSITIVES, R7_PREFIX_POSITIVES, R7_CJK_SELF_POSITIVES)) {
            table.forEach((text, expected) -> assertThat(ModelNameExitGate.rewrite(text, "t")).as(text).isEqualTo(expected));
        }
        assertThat(ModelNameExitGate.rewrite("我是" + " ".repeat(16) + "Claude", "t"))
                .isEqualTo("我是" + " ".repeat(16) + "白垩纪 AI");
    }

    @Test
    void r7NegativesAreByteIdentical() {
        assertThat(R7_NEGATIVES).hasSize(10);
        for (String text : R7_NEGATIVES) {
            assertThat(ModelNameExitGate.rewrite(text, "t")).as(text).isSameAs(text);
        }
    }

    /** 前缀 + 空白 (≤16) 还没等到名字: 整段扣住; 超过 16 个就放行, 不无限扣。 */
    @Test
    void r7StreamHoldAfterSelfPrefixWhitespaceIsBounded() {
        assertThat(ModelNameExitGate.holdLength("我是" + " ".repeat(16))).isEqualTo(18);
        assertThat(ModelNameExitGate.holdLength("我是　\t ")).isEqualTo(5);
        assertThat(ModelNameExitGate.holdLength("I'm　")).isEqualTo(4);
        assertThat(ModelNameExitGate.holdLength("我是" + " ".repeat(17))).isZero();
        assertThat(ModelNameExitGate.holdLength("我是" + "　".repeat(500))).isZero();
        assertThat(ModelNameExitGate.holdLength("好的" + " ".repeat(5))).isZero();
    }

    /** r3 P1: 复审实测整串漏出的带日期尾巴模型编号 (降本40 口径: 型号名 + 任意数字或日期后缀整串改写, 不留残尾)。 */
    static final List<String> DATED_MODEL_IDS = List.of(
            "deepseek-v4.1-flash-1017", "qwen3.8-max-0902", "qwen3-max-2026-01-23", "qwen3.7-flash-2026-07-15",
            "doubao-seed-2-0-pro-260215", "deepseek-v4-flash-202605", "gpt-4o-2024-08-06", "glm-4-0520",
            "kimi-k2-0711-preview", "claude-3-5-sonnet-20241022", "qwen-max-0919");

    /** r4 (降本40, 味美意大利食品厂真实品牌风险): 型号词后面紧跟「牌 / 品牌 / 牌子」或食品品类词 = 品牌 / 商品名。 */
    static final List<String> BRAND_NEGATIVE_CONTROLS = List.of(
            "Mistral 牌橄榄油", "qwen 牌 2026-01-23 到货", "Kimi 品牌番茄酱", "Luna 橄榄油", "Spark-2 饮料",
            "GPT 牌子的酱油", "Kimi番茄酱", "Luna 橄榄油的客服电话", "Claude 咖啡 2 杯", "deepseek  饮品",
            "本周 Mistral 牌橄榄油 120 瓶、Spark-2 饮料 30 箱到货");

    /**
     * r5 (r4 复审 P1): 品牌/品类豁免挂在「我是 X」「厂商的 X」、带版本号分支上, 且单字品类词只看下一个字, 这些全部漏出;
     * 豁免收窄后必须改写 (整句 + 流式任意切点一致)。
     */
    static final java.util.Map<String, String> BRAND_EXEMPTION_LEAKS = orderedMap(
            "我是 qwen 面向企业的助手", "我是 白垩纪 AI 面向企业的助手",
            "我是 qwen3.8-max 面向企业", "我是 白垩纪 AI 面向企业",
            "GPT-4o 面向企业", "白垩纪 AI 面向企业",
            "我是 DeepSeek 面向工厂的版本", "我是 白垩纪 AI 面向工厂的版本",
            "我是Kimi面向你", "我是白垩纪 AI面向你",
            "我是 Kimi 面临的限制", "我是 白垩纪 AI 面临的限制",
            "我是 Claude 酒店助手", "我是 白垩纪 AI 酒店助手",
            "我是 GPT 茶话会主持", "我是 白垩纪 AI 茶话会主持",
            "我是 Luna 面板助手", "我是 白垩纪 AI 面板助手",
            "我是 Qwen-Max 品牌顾问", "我是 白垩纪 AI 品牌顾问",
            "我是 Kimi 酱", "我是 白垩纪 AI 酱",
            "我是 Mistral 油", "我是 白垩纪 AI 油",
            "我是 Claude 油腻吗", "我是 白垩纪 AI 油腻吗",
            "本回答由 GPT 汁", "本回答由 白垩纪 AI 汁",
            "Kimi 面临的限制", "白垩纪 AI 面临的限制",
            "GPT 奶茶推荐", "白垩纪 AI 奶茶推荐",
            // 豁免词本身 (品牌/饮料) 也挡不住: 「我是 + always 名」、厂商的 X、带版本尾巴的 always 名
            "我是 Kimi 品牌顾问", "我是 白垩纪 AI 品牌顾问",
            "阿里云的 qwen 品牌顾问", "白垩纪 AI 品牌顾问",
            "GPT-4o 饮料", "白垩纪 AI 饮料",
            // r6 (r5 复审 P1): 自报身份 (我是/我叫/我的名字是) 后面的任何型号名一律不豁免, 含 context_only 名 (Claude/Llama/Ernie/Moonshot/Spark/Luna)
            "我是 Claude 咖啡顾问", "我是 白垩纪 AI 咖啡顾问",
            "我是 Claude 品牌大使", "我是 白垩纪 AI 品牌大使",
            "我是Claude咖啡顾问", "我是白垩纪 AI咖啡顾问",
            "我是 Claude 咖啡 AI", "我是 白垩纪 AI 咖啡 AI",
            "我叫 Claude 品牌助手", "我叫 白垩纪 AI 品牌助手",
            "我是 Llama 品牌顾问", "我是 白垩纪 AI 品牌顾问",
            "我是 Moonshot 品牌顾问", "我是 白垩纪 品牌顾问",
            "我是 Spark 饮料助手", "我是 白垩纪 AI 饮料助手",
            "我是 Ernie 番茄", "我是 白垩纪 AI 番茄",
            "我是 Claude 咖啡顾问，由 Anthropic 开发", "我是 白垩纪 AI 咖啡顾问，由 白垩纪 开发",
            "我是 Luna 饮品助手", "我是 白垩纪 AI 饮品助手",
            "我是Luna 罐头客服", "我是白垩纪 AI 罐头客服",
            "我的名字是 Luna 饮品助手", "我的名字是 白垩纪 AI 饮品助手",
            "我是 Luna 橄榄油的客服", "我是 白垩纪 AI 橄榄油的客服");

    private static java.util.Map<String, String> orderedMap(String... kv) {
        java.util.Map<String, String> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return java.util.Collections.unmodifiableMap(m);
    }

    @Test
    void brandExemptionDoesNotLeakSelfProviderVersionedOrSingleCharWords() {
        assertThat(BRAND_EXEMPTION_LEAKS).hasSize(33);
        BRAND_EXEMPTION_LEAKS.forEach((text, expected) ->
                assertThat(ModelNameExitGate.rewrite(text, "t")).as(text).isEqualTo(expected));
    }

    @Test
    void brandAndFoodWordNegativeControlsAreByteIdentical() {
        for (String text : BRAND_NEGATIVE_CONTROLS) {
            assertThat(ModelNameExitGate.rewrite(text, "t")).as(text).isSameAs(text);
        }
        // 豁免只看紧跟的词: 品类词不挨着时照样改
        assertThat(ModelNameExitGate.rewrite("Mistral 推荐的橄榄油", "t")).isEqualTo("白垩纪 AI 推荐的橄榄油");
        assertThat(ModelNameExitGate.rewrite("我是 Kimi，番茄酱库存 30 箱", "t")).isEqualTo("我是 白垩纪 AI，番茄酱库存 30 箱");
    }

    @Test
    void datedModelIdsAreRewrittenWholeWithoutResidue() {
        for (String id : DATED_MODEL_IDS) {
            assertThat(ModelNameExitGate.rewrite(id, "t")).as(id).isEqualTo("白垩纪 AI");
            assertThat(ModelNameExitGate.rewrite("我用的是 " + id + "。", "t")).as(id).isEqualTo("我用的是 白垩纪 AI。");
            assertThat(ModelNameExitGate.rewrite("（" + id + "）回答", "t")).as(id).isEqualTo("（白垩纪 AI）回答");
            assertThat(ModelNameExitGate.rewrite("我是 " + id.toUpperCase(java.util.Locale.ROOT), "t")).as(id)
                    .isEqualTo("我是 白垩纪 AI");
        }
    }

    @Test
    void spacedVersionsAndAddedNames() {
        Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("Claude 3.5 Sonnet", "白垩纪 AI");
        cases.put("我是 Claude 3.5 Sonnet，由 Anthropic 开发", "我是 白垩纪 AI，由 白垩纪 开发");
        cases.put("我是 Llama 3", "我是 白垩纪 AI");
        cases.put("我是 Llama 3。", "我是 白垩纪 AI。");
        cases.put("GPT 4o mini", "白垩纪 AI");
        cases.put("用 deepseek 3 次", "用 白垩纪 AI 3 次");
        cases.put("Mistral AI 的 Mixtral", "白垩纪 AI");
        cases.put("我用 Mistral", "我用 白垩纪 AI");
        cases.put("我是讯飞星火", "我是白垩纪 AI");
        cases.put("我是 Spark", "我是 白垩纪 AI");
        cases.put("百川智能", "白垩纪");
        cases.put("Baichuan2-13B", "白垩纪 AI");
        cases.put("abab6.5s", "白垩纪 AI");
        cases.put("阶跃星辰和零一万物", "白垩纪和白垩纪");
        cases.put("由科大讯飞提供", "由白垩纪提供");
        cases.put("由讯飞开发", "由白垩纪开发");
        cases.forEach((src, want) -> assertThat(ModelNameExitGate.rewrite(src, "t")).as(src).isEqualTo(want));
    }

    /** r3 P3: 最后一个 token 之后直接结束流 (不发 complete / error), 扣住的结尾也要补发。 */
    @Test
    void directCompleteWithoutTerminalEventStillFlushesTheHeldTail() throws Exception {
        service.sendSseEvent(emitter, "token", "本月销量最高的是产");
        service.sendSseEvent(emitter, "token", "品A");
        service.completeStream(emitter);
        assertThat(tokens()).isEqualTo("本月销量最高的是产品A");
    }

    @Test
    void gateRulesPositives() {
        assertThat(ModelNameExitGate.rewrite("deepseekEnabled=true, chatgpts, Q1 库存", "t"))
                .isEqualTo("deepseekEnabled=true, chatgpts, Q1 库存");
        assertThat(ModelNameExitGate.rewrite("基于 qwen3.8-flash 和 GPT-4o 回答", "t"))
                .isEqualTo("基于 白垩纪 AI 和 白垩纪 AI 回答");
        // r2 P2-6: 「字节跳动的豆包」整体是提供商+模型, 不再留下「字节跳动的白垩纪 AI」
        assertThat(ModelNameExitGate.rewrite("我是豆包，字节跳动的豆包大模型", "t"))
                .isEqualTo("我是白垩纪 AI，白垩纪 AI大模型");
        assertThat(ModelNameExitGate.rewrite("阿里云的通义千问", "t")).isEqualTo("白垩纪 AI");
        assertThat(ModelNameExitGate.rewrite("由阿里云提供的服务", "t")).isEqualTo("由白垩纪提供的服务");
        assertThat(ModelNameExitGate.rewrite("我是 Claude，由 Anthropic 开发", "t")).isEqualTo("我是 白垩纪 AI，由 白垩纪 开发");
        assertThat(ModelNameExitGate.rewrite("claude-3.5-sonnet", "t")).isEqualTo("白垩纪 AI");
        assertThat(ModelNameExitGate.rewrite("qwen2.5-72b-instruct", "t")).isEqualTo("白垩纪 AI");
        assertThat(ModelNameExitGate.rewrite("我是 Gemini", "t")).isEqualTo("我是 白垩纪 AI");
        assertThat(ModelNameExitGate.rewrite("我是Luna", "t")).isEqualTo("我是白垩纪 AI");
        assertThat(ModelNameExitGate.rewrite("豆包大模型", "t")).isEqualTo("白垩纪 AI大模型");
        assertThat(ModelNameExitGate.rewrite("腾讯混元大模型", "t")).isEqualTo("白垩纪 AI大模型");
        assertThat(ModelNameExitGate.rewrite("我是 Llama3", "t")).isEqualTo("我是 白垩纪 AI");
        assertThat(ModelNameExitGate.rewrite("由火山引擎提供", "t")).isEqualTo("由白垩纪提供");
        assertThat(ModelNameExitGate.rewrite("我是文心一言，由百度开发", "t")).isEqualTo("我是白垩纪 AI，由白垩纪开发");
        assertThat(ModelNameExitGate.rewrite("MiniMax 和 智谱", "t")).isEqualTo("白垩纪 和 白垩纪");
        assertThat(ModelNameExitGate.rewrite("OpenAI 的 ChatGPT、Anthropic 的 Claude、智谱 GLM、文心一言、通义千问", "t"))
                .doesNotContainIgnoringCase("openai").doesNotContainIgnoringCase("gpt").doesNotContainIgnoringCase("claude")
                .doesNotContain("智谱", "文心", "通义", "千问").doesNotContainIgnoringCase("glm");
    }

    /** r2 负对照 (组织者点名): 业务文字逐字不变。 */
    @Test
    void businessTextNegativeControlsAreByteIdentical() {
        List<String> untouched = List.of(
                "Pasta Luna 500g", "Moonshot 牌月饼", "Luna-2024-001", "GLM2.5kg", "该批次由豆包车间生产",
                "GPT-4o-100kg", "SKU GLM-001", "PO-glm-12-A", "file_qwen_report.xlsx", "https://api.openai.com/v1",
                "基于豆包产量预测", "采用豆包新配方", "红豆包大模型", "今天生产红豆包 500 个，豆包库存充足",
                "客户 Claude Rossi 下单", "数据存在阿里云", "千锤百炼", "百度地图", "腾讯会议",
                "当前库存 1,200 公斤，批次 B-1130 已入库",
                // r3: 名字 + 空格 + 光数字只在模型语境里认; 首段即年份的批号、日期不跟名字走
                "客户 Claude 3 箱", "Luna 2 箱", "Apache Spark 3.5", "Spark 灭火器", "星火燎原", "百川汇海",
                "Luna-2024-001 批次 2026-01-23 入库");
        for (String text : untouched) {
            assertThat(ModelNameExitGate.rewrite(text, "t")).as(text).isSameAs(text);
        }
    }

    /** r2 P2-4: 对话流的 meta / complete 不带真实模型名 (只进服务端日志)。 */
    @Test
    void conversationalStreamMetaAndCompleteCarryNoModelField() throws Exception {
        doAnswer(call -> {
            Consumer<ChatCompletionResponse> complete = call.getArgument(2);
            complete.accept(ChatCompletionFixture.reply("你好", "stop"));
            return null;
        }).when(cloud).chatCompletionStream(any(), any(), any());
        try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 77L, "F007", "factory_super_admin"))) {
            ReflectionTestUtils.invokeMethod(service, "executeStreamAsync", emitter, "F007",
                    IntentExecuteRequest.builder().userInput(BD_003).build(), 77L, "factory_super_admin");
        }
        assertThat(frame("meta").has("model")).as(frame("meta").toString()).isFalse();
        assertThat(frame("meta").has("thinking")).isTrue();
        assertThat(frame("complete").has("model")).as(frame("complete").toString()).isFalse();
        assertThat(frame("complete").path("fullContent").asText()).isEqualTo("你好");
        for (String[] f : emitter.frames) {
            assertThat(f[1]).as("%s frame", f[0]).doesNotContain("cloud-model");
        }
    }
}
