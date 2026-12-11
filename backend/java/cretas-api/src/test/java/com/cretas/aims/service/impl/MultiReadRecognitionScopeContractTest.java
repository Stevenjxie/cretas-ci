package com.cretas.aims.service.impl;

import com.cretas.aims.cache.IntentResultCache;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.execution.MultiReadRecognitionScope;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.IntentRecognitionPipelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WEIMEI-ASK-1212 r2 (独立审查 F1): 只有流式管线的识别 (SseStreamingService 打开 {@link MultiReadRecognitionScope})
 * 向 Python 声明 multiReadCapable。其它识别调用方 (公开演示、配置诊断、企业服务、GRAPE、技能路由、测试工具) 只取 bestMatch,
 * 永远拿不到多项只读结果: 请求里不带声明, 多项结果也不进按原话缓存 (否则它们会从缓存命中它)。
 * 走真实 {@link AIIntentServiceImpl#recognizeIntentWithConfidence} 的请求构造, 只替换 Python 客户端与缓存。
 */
@DisplayName("WEIMEI-ASK-1212 r2: multiReadCapable 只在流式管线识别作用域里声明; 多项结果不进识别缓存")
class MultiReadRecognitionScopeContractTest {

    private static final String F = "F001";
    /** 味美意大利语原句 (与入口契约测试同一句)。 */
    private static final String TURN = "Quanti lotti sono stati prodotti in ottobre e quanti kg in totale?";
    /** 阳性对照用的另一句 (同样不在短语表里)。 */
    private static final String SEPT = "Quanti lotti sono stati prodotti a settembre e quanti kg in totale?";

    private final IntentRecognitionPipelineService pipeline = mock(IntentRecognitionPipelineService.class);
    private final IntentConfigManagementService configs = mock(IntentConfigManagementService.class);
    private final PythonAiMatcherClient python = mock(PythonAiMatcherClient.class);
    private final IntentResultCache cache = mock(IntentResultCache.class);
    private final List<PythonIntentMatchRequest> sent = new ArrayList<>();
    private AIIntentServiceImpl service;

    @BeforeEach
    void setUp() throws Exception {
        service = new AIIntentServiceImpl(pipeline, configs, null);
        set("pythonClient", python);
        set("intentResultCache", cache);
        set("usePythonMatcher", true);
        // 生产上有工具登记判读写的过滤器: 没有它, 带 purposeReadOnly 的识别结果会被改成澄清, 根本到不了缓存那一步
        var accessMode = mock(com.cretas.aims.service.intent.IntentAccessModeFilter.class);
        when(accessMode.isWriteIntent(anyString(), anyString())).thenReturn(false);
        set("accessModeFilter", accessMode);
        when(configs.resolveBusinessDomain(anyString())).thenReturn("FACTORY");
    }

    @Test
    @DisplayName("非流式调用方 (作用域外): 请求不带 multiReadCapable")
    void callersOutsideTheStreamPipelineNeverDeclareTheCapability() {
        answer(single());
        service.recognizeIntentWithConfidence(TURN, F, 3, 7L, "factory_super_admin", null);
        assertThat(sent).isNotEmpty();
        assertThat(sent).allSatisfy(r -> assertThat(r.getMultiReadCapable()).isNull());
    }

    @Test
    @DisplayName("流式管线 (作用域内) 才声明; 作用域关了之后同一线程又不声明")
    void onlyTheStreamPipelineScopeDeclaresIt() {
        answer(single());
        try (var scope = MultiReadRecognitionScope.open()) {
            service.recognizeIntentWithConfidence(TURN, F, 3, 7L, "factory_super_admin", null);
        }
        assertThat(sent.get(0).getMultiReadCapable()).isTrue();
        sent.clear();
        service.recognizeIntentWithConfidence(TURN + "?", F, 3, 7L, "factory_super_admin", null);
        assertThat(sent.get(0).getMultiReadCapable()).isNull();
    }

    @Test
    @DisplayName("多项只读结果不进按原话缓存; 阳性对照: 普通单项结果照旧缓存")
    void aMultiReadResultIsNeverCached() {
        // 阳性对照在前: 同一句、同一形状、只少多项标记的结果照旧缓存 (证明断言能看到缓存这一步)
        IntentMatchResult unmarked = multi().toBuilder()
                .timingMs(Map.of("purposeReadOnly", 1L, "decisionLayer", 1L)).build();
        answer(unmarked);
        service.recognizeIntentWithConfidence(SEPT, F, 3, 7L, "factory_super_admin", null);
        verify(cache).put(eq(SEPT), eq(F), any(), any(), any());

        answer(multi());
        try (var scope = MultiReadRecognitionScope.open()) {
            service.recognizeIntentWithConfidence(TURN, F, 3, 7L, "factory_super_admin", null);
        }
        verify(cache, never()).put(eq(TURN), eq(F), any(), any(), any());

        answer(single());
        service.recognizeIntentWithConfidence("另一句", F, 3, 7L, "factory_super_admin", null);
        verify(cache).put(eq("另一句"), eq(F), any(), any(), any());
    }

    private void answer(IntentMatchResult result) {
        // doAnswer: 第二次换桩时 when(python.match(..)) 会先调用上一个桩 (参数为 null)
        doAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return result.toBuilder().userInput(((PythonIntentMatchRequest) inv.getArgument(0)).getQuery()).build();
        }).when(python).match(any());
    }

    private static AIIntentConfig config(String code) {
        AIIntentConfig cfg = new AIIntentConfig();
        cfg.setIntentCode(code);
        cfg.setIntentName(code);
        return cfg;
    }

    private static IntentMatchResult single() {
        return IntentMatchResult.builder().bestMatch(config("REPORT_PRODUCTION")).confidence(0.95)
                .matchMethod(IntentMatchResult.MatchMethod.LLM).build();
    }

    private static IntentMatchResult multi() {
        return single().toBuilder().confidence(0.86).isMultiIntent(true)
                .additionalIntents(List.of(IntentMatchResult.IntentMatch.builder()
                        .intentCode("PRODUCTION_BATCH_COUNT_QUERY").confidence(0.86).executionOrder(2).build()))
                .timingMs(Map.of("multiReadExecute", 1L, "purposeReadOnly", 1L, "decisionLayer", 1L))
                .build();
    }

    private void set(String name, Object value) throws Exception {
        var field = AIIntentServiceImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(service, value);
    }
}
