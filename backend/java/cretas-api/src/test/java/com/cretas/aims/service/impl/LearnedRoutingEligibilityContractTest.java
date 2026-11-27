package com.cretas.aims.service.impl;

import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.intent.IntentMatchRecord;
import com.cretas.aims.entity.intent.KeywordEffectiveness;
import com.cretas.aims.entity.learning.LearnedExpression;
import com.cretas.aims.entity.smartbi.enums.SmartBIIntent;
import com.cretas.aims.repository.IntentMatchRecordRepository;
import com.cretas.aims.repository.SemanticCacheConfigRepository;
import com.cretas.aims.repository.config.AIIntentConfigRepository;
import com.cretas.aims.repository.learning.LearnedExpressionRepository;
import com.cretas.aims.service.EmbeddingClient;
import com.cretas.aims.service.KeywordEffectivenessService;
import com.cretas.aims.service.RequestScopedEmbeddingCache;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.impl.IntentRecognitionPipelineServiceImpl;
import com.cretas.aims.service.smartbi.DepartmentEntityRecognizer;
import com.cretas.aims.service.smartbi.DimensionEntityRecognizer;
import com.cretas.aims.service.smartbi.MetricEntityRecognizer;
import com.cretas.aims.service.smartbi.RegionEntityRecognizer;
import com.cretas.aims.service.smartbi.TimeEntityRecognizer;
import com.cretas.aims.service.smartbi.impl.SmartBIIntentServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LearnedRoutingEligibilityContractTest {
    private static final String FA = "F-A";
    private static final String FB = "F-B";
    private static final String INTENT = "INVENTORY_QUERY";
    private static final String INPUT = "查看库存";
    private final EmbeddingClient embedding = mock(EmbeddingClient.class);
    private final LearnedExpressionRepository expressions = mock(LearnedExpressionRepository.class);
    private final AIIntentConfigRepository intents = mock(AIIntentConfigRepository.class);
    private final RequestScopedEmbeddingCache requestCache = mock(RequestScopedEmbeddingCache.class);
    private final float[] vector = {1, 0};

    @Test
    void freshWarmupExcludesLegacyRowsAndRetainsReviewedAndManualRows() {
        when(embedding.isAvailable()).thenReturn(true);
        when(requestCache.getOrCompute(anyString())).thenReturn(vector);
        when(expressions.findByIsActiveTrue()).thenReturn(List.of(
                expression("old", FA, false, LearnedExpression.SourceType.SEMANTIC_HIGH),
                expression("own", FA, true, LearnedExpression.SourceType.USER_FEEDBACK),
                expression("other", FB, true, LearnedExpression.SourceType.USER_FEEDBACK),
                expression("system", null, true, LearnedExpression.SourceType.SEMANTIC_HIGH),
                expression("manual", "*", false, LearnedExpression.SourceType.MANUAL)));
        var cache = new IntentEmbeddingCacheServiceImpl(intents, mock(SemanticCacheConfigRepository.class),
                embedding, expressions, requestCache);
        cache.initializeCache();
        assertThat(cache.matchIntentsWithExpressions(FA, INPUT, 0.9))
                .extracting(m -> m.getIntentCode()).containsExactlyInAnyOrder("own", "manual");
        assertThat(cache.matchIntentsWithExpressions(FB, INPUT, 0.9))
                .extracting(m -> m.getIntentCode()).containsExactlyInAnyOrder("other", "manual");
        assertThat(cache.matchIntentsWithExpressions(null, INPUT, 0.9))
                .extracting(m -> m.getIntentCode()).containsExactly("manual");
    }

    @Test
    void javaRagRecallsOnlyConfirmedOwnMatchRecords() {
        var records = mock(IntentMatchRecordRepository.class);
        when(embedding.isAvailable()).thenReturn(true);
        when(requestCache.getOrCompute(anyString())).thenReturn(vector);
        when(records.findByFactoryIdAndCreatedAtBetween(eq(FA), any(), any())).thenReturn(List.of(
                match(FA, "未确认历史匹配", null), match(FA, "已拒绝历史匹配", false),
                match(FA, "本厂已确认匹配", true), match(FB, "别厂已确认匹配", true)));
        var rag = new RAGRetrievalServiceImpl(records, expressions, intents, embedding, null, requestCache);
        assertThat(rag.retrieveSimilarCases(FA, INPUT, 5, 0.9))
                .extracting(c -> c.getUserInput()).containsExactly("本厂已确认匹配");
        assertThat(rag.retrieveSimilarCases(FB, INPUT, 5, 0.9)).isEmpty();
        assertThat(rag.retrieveSimilarCases(null, INPUT, 5, 0.9)).isEmpty();
        verify(requestCache, never()).getOrCompute("未确认历史匹配");
        verify(requestCache, never()).getOrCompute("别厂已确认匹配");
    }

    @Test
    void keywordMatchingAllowsManualTermsButRejectsConfiguredAutomaticAndOtherFactoryTerms() {
        var pipeline = mock(IntentRecognitionPipelineServiceImpl.class, CALLS_REAL_METHODS);
        var effectiveness = mock(KeywordEffectivenessService.class);
        ReflectionTestUtils.setField(pipeline, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(pipeline, "keywordEffectivenessService", effectiveness);
        var intent = new AIIntentConfig();
        intent.setIntentCode(INTENT);
        intent.setKeywords("[\"预置词\"]");
        when(effectiveness.getEffectiveKeywords(eq(FA), eq(INTENT), any())).thenReturn(List.of(
                keyword(FA, "本厂自动词", KeywordEffectiveness.Source.FEEDBACK_LEARNED, true),
                keyword(FA, "历史自动词", KeywordEffectiveness.Source.AUTO_LEARNED, null),
                keyword(FA, "人工标记冲突词", KeywordEffectiveness.Source.MANUAL, true),
                keyword(FB, "他厂人工词", KeywordEffectiveness.Source.MANUAL, false),
                keyword(FA, "本厂人工词", KeywordEffectiveness.Source.MANUAL, false)));
        when(effectiveness.getEffectiveKeywords(eq("GLOBAL"), eq(INTENT), any())).thenReturn(List.of(
                keyword("GLOBAL", "全局自动词", KeywordEffectiveness.Source.AUTO_LEARNED, true),
                keyword("GLOBAL", "跨厂晋升词", KeywordEffectiveness.Source.PROMOTED, false),
                keyword("GLOBAL", "全局人工词", KeywordEffectiveness.Source.MANUAL, false)));
        List<String> matched = ReflectionTestUtils.invokeMethod(pipeline, "getMatchedKeywords", intent,
                "预置词 本厂自动词 历史自动词 人工标记冲突词 他厂人工词 本厂人工词 全局自动词 跨厂晋升词 全局人工词", FA);
        assertThat(matched).containsExactlyInAnyOrder("本厂人工词", "全局人工词");
    }

    @Test
    void unscopedLegacyRecognizersReadOnlyPlatformConfiguration() {
        var pipeline = mock(IntentRecognitionPipelineServiceImpl.class, CALLS_REAL_METHODS);
        var configService = mock(IntentConfigManagementService.class);
        ReflectionTestUtils.setField(pipeline, "configService", configService);
        ReflectionTestUtils.setField(pipeline, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(pipeline, "keywordEffectivenessService", mock(KeywordEffectivenessService.class));
        var platform = config(null, INTENT, "平台蓝页对照词");
        var tenant = config(FA, INTENT, "甲厂红页对照词");
        platform.setRegexPattern("^平台正则对照$");
        tenant.setRegexPattern("^甲厂正则对照$");
        when(configService.getAllIntents()).thenReturn(List.of(tenant, platform));
        when(configService.getAllIntents(FA)).thenReturn(List.of(tenant, platform));

        assertThat(pipeline.recognizeIntent("甲厂红页对照词")).isEmpty();
        assertThat(pipeline.recognizeAllIntents("甲厂红页对照词")).isEmpty();
        assertThat(pipeline.recognizeIntent("平台蓝页对照词")).isEmpty();
        assertThat(pipeline.recognizeAllIntents("平台蓝页对照词")).isEmpty();
        assertThat(pipeline.recognizeIntent(FA, "甲厂红页对照词")).isEmpty();
        assertThat(pipeline.recognizeIntent("甲厂正则对照")).isEmpty();
        assertThat(pipeline.recognizeIntent("平台正则对照")).contains(platform);
        assertThat(pipeline.recognizeAllIntents("平台正则对照")).containsExactly(platform);
        assertThat(pipeline.recognizeIntent(FA, "甲厂正则对照")).contains(tenant);
    }

    @Test
    void multiLabelUsesOwnConfigAndKeepsEmbeddingsSeparateForTheSameIntentCode() {
        var classifier = new MultiLabelIntentClassifierImpl(embedding, intents);
        ReflectionTestUtils.setField(classifier, "sigmoidScale", 6.0);
        var own = config(FA, INTENT, "甲厂红页对照词");
        var other = config(FB, INTENT, "乙厂绿页对照词");
        var platform = config(null, INTENT, "平台蓝页对照词");
        own.setDescription("甲厂现有库存");
        other.setDescription("乙厂现有库存");
        platform.setDescription("平台现有库存");
        when(embedding.encode(anyString())).thenAnswer(invocation -> {
            String text = invocation.getArgument(0);
            assertThat(text).doesNotContain("对照词");
            return text.contains("乙厂现有库存") || text.contains("平台现有库存")
                    ? new float[]{0, 1} : vector;
        });
        when(intents.findByIsActiveTrueAndDeletedAtIsNullOrderByPriorityDesc()).thenReturn(List.of(own, other, platform));
        when(intents.findByFactoryIdOrPlatformLevel(null)).thenReturn(List.of(platform));

        assertThat(classifier.computeIntentScore(INPUT, own)).isGreaterThan(0.9);
        assertThat(classifier.computeIntentScore(INPUT, other)).isLessThan(0.1);
        assertThat(classifier.getAllIntentScores(INPUT, null).stream().map(score -> score.getIntent()))
                .containsExactly(platform);
    }

    @Test
    void cachedDescriptionVectorDoesNotEncodeCatalogKeywords() {
        var intent = config(FA, INTENT, "独有的配置词");
        intent.setDescription("公开意图描述");
        when(intents.findAllEnabled()).thenReturn(List.of(intent));
        when(expressions.findByIsActiveTrue()).thenReturn(List.of());
        when(embedding.isAvailable()).thenReturn(true);
        when(embedding.encodeBatch(List.of("公开意图描述"))).thenReturn(List.of(vector));
        var cache = new IntentEmbeddingCacheServiceImpl(intents, mock(SemanticCacheConfigRepository.class),
                embedding, expressions, requestCache);
        cache.initializeCache();
        verify(embedding).encodeBatch(List.of("公开意图描述"));
        assertThat(cache.getIntentEmbedding(FA, INTENT)).isPresent();
    }

    @Test
    void smartBiLegacyRecognitionDoesNotUseCatalogKeywords() {
        var platform = config(null, "sales_overview", "数字台账蓝页");
        var tenant = config(FA, "sales_overview", "数字台账红页");
        when(intents.findSmartBIIntents()).thenReturn(List.of(platform, tenant));
        var smartBi = new SmartBIIntentServiceImpl(new ObjectMapper(), intents,
                mock(RegionEntityRecognizer.class), mock(DepartmentEntityRecognizer.class),
                mock(MetricEntityRecognizer.class), mock(TimeEntityRecognizer.class), mock(DimensionEntityRecognizer.class));
        ReflectionTestUtils.setField(smartBi, "patternsFile", "config/smartbi/intent_patterns.json");
        smartBi.init();

        assertThat(smartBi.recognizeIntent("数字台账蓝页").getIntent()).isEqualTo(SmartBIIntent.UNKNOWN);
        assertThat(smartBi.recognizeIntent("数字台账红页").getIntent()).isEqualTo(SmartBIIntent.UNKNOWN);
    }

    private static AIIntentConfig config(String factory, String intent, String keyword) {
        var config = new AIIntentConfig();
        config.setFactoryId(factory);
        config.setIntentCode(intent);
        config.setIntentName("合成路由配置");
        config.setPriority(20);
        config.setKeywords("[\"" + keyword + "\"]");
        return config;
    }

    private static IntentMatchRecord match(String factory, String input, Boolean confirmed) {
        return IntentMatchRecord.builder().factoryId(factory).userInput(input).matchedIntentCode(INTENT)
                .confidenceScore(new BigDecimal("0.98")).userConfirmed(confirmed).build();
    }

    private static KeywordEffectiveness keyword(String factory, String term, String source, Boolean automatic) {
        return KeywordEffectiveness.builder().factoryId(factory).keyword(term).source(source)
                .isAutoLearned(automatic).build();
    }

    private LearnedExpression expression(String name, String factory, boolean reviewed,
                                         LearnedExpression.SourceType source) {
        var row = LearnedExpression.builder().id(name).intentCode(name).factoryId(factory)
                .expression(name).sourceType(source).isVerified(reviewed).isActive(true).build();
        row.setEmbeddingFromFloatArray(vector);
        return row;
    }
}
