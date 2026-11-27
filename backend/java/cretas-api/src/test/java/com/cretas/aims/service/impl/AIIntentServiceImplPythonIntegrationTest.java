package com.cretas.aims.service.impl;

import com.cretas.aims.cache.IntentResultCache;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.intent.AiLevelIntentCachePolicy;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.IntentRecognitionPipelineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Phase 2B-α (T20) — verifies the Python matcher integration in
 * {@link AIIntentServiceImpl#recognizeIntentWithConfidence(String, String, int, Long, String, String)}.
 *
 * <h3>Three intended behaviors</h3>
 * <ol>
 *   <li><b>Cache hit</b>: when {@link IntentResultCache#get} returns a non-null result,
 *       neither {@link PythonAiMatcherClient#match} nor
 *       {@link IntentRecognitionPipelineService#recognizeIntentWithConfidence}
 *       is called, and the cached result is returned verbatim.</li>
 *   <li><b>Python failure → legacy fallback</b>: when {@code pythonClient.match}
 *       throws (simulating circuit-breaker open / network error), the legacy
 *       {@link IntentRecognitionPipelineService} is called and its result is returned.</li>
 *   <li><b>Feature flag off</b>: when {@code usePythonMatcher=false},
 *       neither cache nor Python is consulted; legacy is the only path.</li>
 * </ol>
 *
 * <p>Constructs the service directly with mocked dependencies (mirrors
 * {@link AIIntentServiceContextTest} pattern) — does NOT use {@code @SpringBootTest}.
 * The {@code pythonClient}, {@code intentResultCache}, and {@code usePythonMatcher}
 * fields are populated via reflection since they are declared with
 * {@code @Autowired(required=false)} / {@code @Value} rather than as final
 * constructor params.
 */
class AIIntentServiceImplPythonIntegrationTest {

    @Mock
    private IntentRecognitionPipelineService pipelineService;
    @Mock
    private IntentConfigManagementService configService;
    @Mock
    private PythonAiMatcherClient pythonClient;
    @Mock
    private IntentResultCache cache;

    private AIIntentServiceImpl service;

    @BeforeEach
    void setup() throws Exception {
        MockitoAnnotations.openMocks(this);
        // The 3 final fields injected by @RequiredArgsConstructor: pipelineService,
        // configService, feedbackService (last is unused in these tests, pass null).
        service = new AIIntentServiceImpl(pipelineService, configService, null);

        // Inject the optional Python-branch fields.
        setField(service, "pythonClient", pythonClient);
        setField(service, "intentResultCache", cache);
        setField(service, "usePythonMatcher", true);

        // Default businessType resolution — return a neutral string so tests
        // that don't care about it still pass.
        when(configService.resolveBusinessDomain(anyString())).thenReturn("FACTORY");
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        var field = AIIntentServiceImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    /** Build a minimal IntentMatchResult that {@link IntentMatchResult#hasMatch()} returns true for. */
    private static IntentMatchResult buildRealMatch(String code, String userInput) {
        AIIntentConfig cfg = new AIIntentConfig();
        cfg.setIntentCode(code);
        cfg.setIntentName(code);
        return IntentMatchResult.builder()
                .bestMatch(cfg)
                .confidence(0.95)
                .matchMethod(IntentMatchResult.MatchMethod.SEMANTIC)
                .userInput(userInput)
                .build();
    }

    @Test
    void retriesUnverifiedExactAndBindsCatalogAccessToTheNewDecision() {
        String query = "查询订单";
        var shortcut = buildRealMatch("UNVERIFIED_EXACT", query).toBuilder()
                .matchMethod(IntentMatchResult.MatchMethod.EXACT).build();
        var decision = buildRealMatch("ORDER_STATUS", query);
        stubFactoryAccess();
        when(pythonClient.match(any())).thenAnswer(invocation -> {
            PythonIntentMatchRequest request = invocation.getArgument(0);
            return Boolean.TRUE.equals(request.getRequireDecision()) ? decision : shortcut;
        });

        var result = service.recognizeIntentWithConfidence(query, "F001", 3, 7L, "admin", null);

        verify(pythonClient, times(2)).match(any());
        verify(pipelineService, never()).recognizeIntentWithConfidence(query, "F001", 3, 7L, "admin", null);
        assertCatalogAccess(result);
    }

    @Test
    void configUnavailableUsesTheLegacyCacheWithCurrentCatalogAccess() throws Exception {
        String query = "查询订单";
        var levelPolicy = mock(AiLevelIntentCachePolicy.class);
        when(levelPolicy.bypassLegacyCache("F001")).thenReturn(true);
        setField(service, "levelCachePolicy", levelPolicy);
        var level = Map.of("actualLevel", "legacy", "reason", "config_unavailable");
        when(pythonClient.match(any())).thenReturn(IntentMatchResult.empty(query).toBuilder()
                .decisionTrace(Map.of("aiLevel", level)).build());
        var cached = buildRealMatch("ORDER_STATUS", query);
        cached.getBestMatch().setRequiredPermission("sales:write");
        cached.getBestMatch().setRequiredRoles("[\"viewer\"]");
        when(cache.get(query, "F001", "admin", "FACTORY")).thenReturn(cached);
        stubFactoryAccess();

        var result = service.recognizeIntentWithConfidence(query, "F001", 3, 7L, "admin", null);

        var order = org.mockito.Mockito.inOrder(pythonClient, cache);
        order.verify(pythonClient).match(any());
        order.verify(cache).get(query, "F001", "admin", "FACTORY");
        verify(pipelineService, never()).recognizeIntentWithConfidence(query, "F001", 3, 7L, "admin", null);
        assertEquals(level, result.getDecisionTrace().get("aiLevel"));
        assertCatalogAccess(result);
    }

    private void stubFactoryAccess() {
        var config = new AIIntentConfig();
        config.setRequiredPermission("sales:read");
        config.setRequiredRoles("[\"sales_manager\"]");
        when(configService.getIntentByCode("F001", "ORDER_STATUS")).thenReturn(Optional.of(config));
    }

    private static void assertCatalogAccess(IntentMatchResult result) {
        assertTrue(result.hasMatch());
        assertEquals("ORDER_STATUS", result.getBestMatch().getIntentCode());
        assertEquals("sales:read", result.getBestMatch().getRequiredPermission());
        assertEquals("[\"sales_manager\"]", result.getBestMatch().getRequiredRoles());
    }

    /** Catalog filtering returns a safe copy, so compare the contract rather than object identity. */
    private static void assertSemanticMatch(IntentMatchResult expected, IntentMatchResult actual) {
        assertNotNull(actual);
        assertNotNull(actual.getBestMatch());
        assertEquals(expected.getBestMatch().getIntentCode(), actual.getBestMatch().getIntentCode());
        assertEquals(expected.getConfidence(), actual.getConfidence());
        assertEquals(expected.getMatchMethod(), actual.getMatchMethod());
        assertEquals(expected.getUserInput(), actual.getUserInput());
        assertNotNull(actual.getTopCandidates());
    }

    private static void assertCatalogNoMatch(IntentMatchResult actual, String userInput) {
        assertNotNull(actual);
        assertFalse(actual.hasMatch());
        assertNull(actual.getBestMatch());
        assertNotNull(actual.getTopCandidates());
        assertEquals(userInput, actual.getUserInput());
    }

    @Test
    void cacheHit_skipsBothPythonAndLegacy() {
        IntentMatchResult cached = buildRealMatch("CACHED_INTENT", "查询订单");
        when(cache.get(eq("查询订单"), eq("F001"), eq("admin"), eq("FACTORY")))
                .thenReturn(cached);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "查询订单", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(cached, result);
        verifyNoInteractions(pythonClient);
        verify(pipelineService, never())
                .recognizeIntentWithConfidence(anyString(), anyString(), anyInt(),
                        any(), anyString(), any());
    }

    @Test
    void pythonRealMatch_isCachedAndReturned_legacyNotCalled() {
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(null);
        IntentMatchResult py = buildRealMatch("PY_INTENT", "查询订单");
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(py);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "查询订单", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(py, result);
        verify(cache, times(1))
                .put(eq("查询订单"), eq("F001"), eq("admin"), eq("FACTORY"), eq(py));
        verify(pipelineService, never())
                .recognizeIntentWithConfidence(anyString(), anyString(), anyInt(),
                        any(), anyString(), any());
    }

    @Test
    void pythonRequestCarriesTheIntentDomainTableVersion() {
        // PR-4: Python 只在版本对上时按业务域缩小决策层候选; 不带版本 = 不收窄。真实发出去的请求必须带上表版本。
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(null);
        org.mockito.ArgumentCaptor<PythonIntentMatchRequest> sent =
                org.mockito.ArgumentCaptor.forClass(PythonIntentMatchRequest.class);
        when(pythonClient.match(sent.capture())).thenReturn(buildRealMatch("CLOCK_IN", "考勤看一下"));

        service.recognizeIntentWithConfidence("考勤看一下", "F001", 3, 22L, "admin", null);

        String expected = com.cretas.aims.ai.catalog.IntentDomainTable.catalogVersion().orElseThrow();
        org.junit.jupiter.api.Assertions.assertFalse(expected.isBlank());
        org.junit.jupiter.api.Assertions.assertEquals(expected, sent.getValue().getCatalogVersion());
    }

    @Test
    void recentTurns_bypassResultCacheAndReachPython() {
        // 第 3b 步: 带上下文的轮次不读也不写按原话缓存的结果 (对照见上面两条: 不带上下文时会读会写)
        IntentMatchResult py = buildRealMatch("WORK_PROCESS_TASK_COMPLETE", "好了");
        org.mockito.ArgumentCaptor<PythonIntentMatchRequest> sent =
                org.mockito.ArgumentCaptor.forClass(PythonIntentMatchRequest.class);
        when(pythonClient.match(sent.capture())).thenReturn(py);
        java.util.List<java.util.Map<String, String>> turns = java.util.List.of(
                java.util.Map.of("role", "user", "content", "今天包装线的任务"),
                java.util.Map.of("role", "assistant", "content", "第一个任务 120 箱"));

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "好了", "F001", 3, 22L, "admin", null, null, null, turns);

        assertSemanticMatch(py, result);
        // The egress boundary forwards only user turns; assistant answers may contain restored names.
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(turns.get(0)), sent.getValue().getHistory());
        verify(cache, never()).get(anyString(), anyString(), anyString(), anyString());
        verify(cache, never()).put(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void pythonEmpty_fallsBackToLegacy_doesNotCachePut() {
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(null);
        // hasMatch() == false because bestMatch == null
        when(pythonClient.match(any(PythonIntentMatchRequest.class)))
                .thenReturn(IntentMatchResult.empty("查询订单"));

        IntentMatchResult legacy = buildRealMatch("LEGACY_INTENT", "查询订单");
        when(pipelineService.recognizeIntentWithConfidence(
                eq("查询订单"), eq("F001"), eq(3), eq(22L), eq("admin"), isNull()))
                .thenReturn(legacy);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "查询订单", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(legacy, result);
        verify(cache, never()).put(anyString(), anyString(), anyString(), anyString(), any());
        verify(pipelineService, times(1))
                .recognizeIntentWithConfidence(anyString(), anyString(), anyInt(),
                        any(), anyString(), any());
    }

    @Test
    void pythonDecisionNone_isAConclusion_notAFallbackTrigger() {
        // 决策层判「以上都不是」: 原样返回, 不回落旧路径去猜一个意图, 也不进缓存。
        // 对照是上一条 pythonEmpty_fallsBackToLegacy_doesNotCachePut: 不带标记的空结果照旧回落。
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(null);
        IntentMatchResult none = IntentMatchResult.empty("先别入库");
        none.setConversationMessage("这句话我没对上系统里的功能，所以先不做任何操作。");
        none.setTimingMs(new java.util.HashMap<>(java.util.Map.of("decisionNone", 1L)));
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(none);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "先别入库", "F001", 3, 22L, "admin", null);

        assertCatalogNoMatch(result, "先别入库");
        verify(pipelineService, never())
                .recognizeIntentWithConfidence(anyString(), anyString(), anyInt(), any(), anyString(), any());
        verify(cache, never()).put(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void pythonException_fallsBackToLegacy() {
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(null);
        when(pythonClient.match(any(PythonIntentMatchRequest.class)))
                .thenThrow(new RuntimeException("python down"));

        IntentMatchResult legacy = buildRealMatch("LEGACY_INTENT", "q");
        when(pipelineService.recognizeIntentWithConfidence(
                anyString(), anyString(), anyInt(), any(), anyString(), any()))
                .thenReturn(legacy);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "q", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(legacy, result);
        verify(pipelineService, times(1))
                .recognizeIntentWithConfidence(anyString(), anyString(), anyInt(),
                        any(), anyString(), any());
    }

    @Test
    void featureFlagOff_skipsCacheAndPython_legacyOnly() throws Exception {
        setField(service, "usePythonMatcher", false);

        IntentMatchResult legacy = buildRealMatch("LEGACY_INTENT", "q");
        when(pipelineService.recognizeIntentWithConfidence(
                anyString(), anyString(), anyInt(), any(), anyString(), any()))
                .thenReturn(legacy);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "q", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(legacy, result);
        verifyNoInteractions(pythonClient);
        verifyNoInteractions(cache);
    }

    @Test
    void nullPythonClient_skipsBranch_evenWhenFlagOn() throws Exception {
        setField(service, "pythonClient", null);

        IntentMatchResult legacy = buildRealMatch("LEGACY_INTENT", "q");
        when(pipelineService.recognizeIntentWithConfidence(
                anyString(), anyString(), anyInt(), any(), anyString(), any()))
                .thenReturn(legacy);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "q", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(legacy, result);
        verifyNoInteractions(cache);
    }

    @Test
    void restaurantContextualReference_bypassesSessionBlindCacheAndPython() {
        when(configService.resolveBusinessDomain("RES_3101_009")).thenReturn("RESTAURANT");
        IntentMatchResult legacy = buildRealMatch(
                "RESTAURANT_OPS_STORE_MARGIN", "那它的毛利率也是第一吗？");
        when(pipelineService.recognizeIntentWithConfidence(
                eq("那它的毛利率也是第一吗？"), eq("RES_3101_009"), eq(3),
                eq(22L), eq("restaurant_owner"), eq("sid-store-followup")))
                .thenReturn(legacy);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "那它的毛利率也是第一吗？", "RES_3101_009", 3,
                22L, "restaurant_owner", "sid-store-followup");

        assertCatalogNoMatch(result, "那它的毛利率也是第一吗？");
        verifyNoInteractions(pythonClient);
        verifyNoInteractions(cache);
        verify(pipelineService).recognizeIntentWithConfidence(
                "那它的毛利率也是第一吗？", "RES_3101_009", 3,
                22L, "restaurant_owner", "sid-store-followup");
        assertTrue(AIIntentServiceImpl.requiresContextAwareRestaurantRecognition(
                "那它的毛利率也是第一吗？", "RESTAURANT", "sid"));
        assertTrue(!AIIntentServiceImpl.requiresContextAwareRestaurantRecognition(
                "那它的毛利率也是第一吗？", "FACTORY", "sid"));
        assertTrue(!AIIntentServiceImpl.requiresContextAwareRestaurantRecognition(
                "那它的毛利率也是第一吗？", "RESTAURANT", null));
        assertTrue(!AIIntentServiceImpl.requiresContextAwareRestaurantRecognition(
                "查询本周营收", "RESTAURANT", "sid"));
        assertTrue(AIIntentServiceImpl.requiresContextAwareRestaurantRecognition(
                "最近30天", "RESTAURANT", "sid"));
        assertTrue(AIIntentServiceImpl.requiresContextAwareRestaurantRecognition(
                "本月，全部门店", "RESTAURANT", "sid"));
        assertTrue(AIIntentServiceImpl.requiresContextAwareRestaurantRecognition(
                "全部门店", "RESTAURANT", "sid"));
        assertTrue(!AIIntentServiceImpl.requiresContextAwareRestaurantRecognition(
                "最近30天哪家店业绩最好", "RESTAURANT", "sid"));
    }

    @Test
    void restaurantBareTimeClarification_bypassesSessionBlindCacheAndPython() {
        when(configService.resolveBusinessDomain("RES_3101_009")).thenReturn("RESTAURANT");
        IntentMatchResult legacy = buildRealMatch(
                "RESTAURANT_STORE_REVENUE_RANK", "最近30天");
        when(pipelineService.recognizeIntentWithConfidence(
                eq("最近30天"), eq("RES_3101_009"), eq(3),
                eq(22L), eq("restaurant_owner"), eq("sid-store-time")))
                .thenReturn(legacy);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "最近30天", "RES_3101_009", 3,
                22L, "restaurant_owner", "sid-store-time");

        assertCatalogNoMatch(result, "最近30天");
        verifyNoInteractions(pythonClient);
        verifyNoInteractions(cache);
        verify(pipelineService).recognizeIntentWithConfidence(
                "最近30天", "RES_3101_009", 3,
                22L, "restaurant_owner", "sid-store-time");
    }

    @Test
    void nullCache_skipsBranch_evenWhenFlagOn() throws Exception {
        setField(service, "intentResultCache", null);

        IntentMatchResult legacy = buildRealMatch("LEGACY_INTENT", "q");
        when(pipelineService.recognizeIntentWithConfidence(
                anyString(), anyString(), anyInt(), any(), anyString(), any()))
                .thenReturn(legacy);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "q", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(legacy, result);
        verifyNoInteractions(pythonClient);
    }

    /**
     * Phase 2B canary whitelist (#73 §1.4): when {@code ai.python-matcher-factories}
     * lists specific factoryIds, only those factories dispatch to Python; other
     * factories must skip the Python branch entirely (no cache lookup, no
     * pythonClient.match) and fall through to the legacy pipeline.
     */
    @Test
    void canaryWhitelist_excludedFactory_skipsPythonBranch() throws Exception {
        setField(service, "pythonMatcherFactories", "F999");

        IntentMatchResult legacy = buildRealMatch("LEGACY_INTENT", "q");
        when(pipelineService.recognizeIntentWithConfidence(
                anyString(), anyString(), anyInt(), any(), anyString(), any()))
                .thenReturn(legacy);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "q", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(legacy, result);
        verifyNoInteractions(pythonClient);
        verifyNoInteractions(cache);
    }

    /**
     * Phase 2B canary whitelist (#73 §1.4): a factoryId that appears in the
     * whitelist (with surrounding whitespace, to verify the trim() defense)
     * must still flow through the normal cache → Python → legacy pipeline.
     */
    @Test
    void canaryWhitelist_includedFactory_dispatchesToPython() throws Exception {
        setField(service, "pythonMatcherFactories", " F001 , F999 ");
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(null);
        IntentMatchResult py = buildRealMatch("PY_INTENT", "q");
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(py);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "q", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(py, result);
        verify(pipelineService, never())
                .recognizeIntentWithConfidence(anyString(), anyString(), anyInt(),
                        any(), anyString(), any());
    }

    @Test
    void resolveBusinessDomainException_doesNotPreventPythonCall() {
        when(configService.resolveBusinessDomain(anyString()))
                .thenThrow(new RuntimeException("DB down"));
        when(cache.get(anyString(), anyString(), anyString(), eq("")))
                .thenReturn(null);
        IntentMatchResult py = buildRealMatch("PY_INTENT", "q");
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(py);

        IntentMatchResult result = service.recognizeIntentWithConfidence(
                "q", "F001", 3, 22L, "admin", null);

        assertSemanticMatch(py, result);
    }
}
