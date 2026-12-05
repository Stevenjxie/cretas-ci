package com.cretas.aims.service.impl;

import com.cretas.aims.cache.IntentResultCache;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.dto.intent.PythonIntentMatchResponse;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.AiLevelIntentCachePolicy;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentRecognitionPipelineService;
import com.cretas.aims.service.intent.flywheel.FlywheelDecisionAnalysis;
import com.cretas.aims.service.intent.flywheel.IntentFlywheelTurnContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 意图飞轮在识别层的三个挂点 (真实 {@link AIIntentServiceImpl#recognizeIntentWithConfidence}):
 * 阶段计数点 {@code recordStageHit} → noteStage; Python 判「以上都不是」的提前返回 → noteRecognition;
 * {@code applyAccessModeFilter} 出口 (Python 命中 / 旧管线) → noteRecognition。删掉任何一处, 这里有一条会红。
 * 另: Python 带回的 decisionTrace 经 Java 反序列化保留下来, 来源判成 LUNA。
 */
class AIIntentServiceImplFlywheelTraceContractTest {

    @Mock IntentRecognitionPipelineService pipelineService;
    @Mock IntentConfigManagementService configService;
    @Mock PythonAiMatcherClient pythonClient;
    @Mock IntentResultCache cache;
    @Mock IntentAccessModeFilter accessModeFilter;

    AIIntentServiceImpl service;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        service = new AIIntentServiceImpl(pipelineService, configService, null);
        set("pythonClient", pythonClient);
        set("intentResultCache", cache);
        set("usePythonMatcher", true);
        when(configService.resolveBusinessDomain(anyString())).thenReturn("FACTORY");
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(null);
    }

    private void set(String name, Object value) throws Exception {
        var f = AIIntentServiceImpl.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(service, value);
    }

    private static IntentMatchResult match(String code) {
        AIIntentConfig cfg = new AIIntentConfig();
        cfg.setIntentCode(code);
        cfg.setIntentName(code);
        return IntentMatchResult.builder().bestMatch(cfg).confidence(0.95)
                .matchMethod(IntentMatchResult.MatchMethod.SEMANTIC).userInput("x").build();
    }

    @Test
    void pythonMatchLeavesStageAndFinalRecognitionWithTheDecisionTrace() {
        IntentMatchResult py = match("PY_INTENT");
        py.setDecisionTrace(new HashMap<>(Map.of("luna", "ok", "optionSetHash", "os-sha256:abc")));
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(py);

        try (IntentFlywheelTurnContext.Scope scope = IntentFlywheelTurnContext.open()) {
            service.recognizeIntentWithConfidence("查询订单", "F001", 3, 22L, "admin", null);

            assertThat(scope.turn().stages()).contains("PYTHON_MATCH");
            assertThat(scope.turn().lastRecognition()).isNotNull();
            assertThat(scope.turn().lastRecognition().getBestMatch().getIntentCode()).isEqualTo("PY_INTENT");
            FlywheelDecisionAnalysis.Decision d = FlywheelDecisionAnalysis.analyse(scope.turn(), null);
            assertThat(d.source()).isEqualTo("LUNA");
            assertThat(d.optionSetHash()).isEqualTo("os-sha256:abc");
        }
    }

    @Test
    void purposeRestrictedReadReachesTheCaller() throws Exception {
        IntentMatchResult py = match("COST_QUERY");
        py.setTimingMs(Map.of("purposeReadOnly", 1L));
        set("accessModeFilter", accessModeFilter);
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(py);
        when(accessModeFilter.isWriteIntent(anyString(), anyString())).thenReturn(false);
        assertThat(service.recognizeIntentWithConfidence("柚香鸡片成本怎么构成", "F006", 3, 22L, "admin", null)
                .getBestMatch().getIntentCode()).isEqualTo("COST_QUERY");
    }

    @Test
    void unavailableActionReadMarkerRejectsActualWriteToolDeclaration() throws Exception {
        IntentMatchResult py = match("PRINT_TEMPLATE_CREATE_FROM_AI");
        py.getBestMatch().setToolName("print_template_create_from_ai");
        py.getBestMatch().setSensitivityLevel("LOW");
        py.setTimingMs(Map.of("purposeReadOnly", 1L));
        var registry = mock(com.cretas.aims.ai.tool.ToolRegistry.class);
        var tool = mock(com.cretas.aims.ai.tool.impl.print.PrintTemplateCreateFromAITool.class,
                org.mockito.Mockito.CALLS_REAL_METHODS);
        when(registry.getExecutor("print_template_create_from_ai")).thenReturn(java.util.Optional.of(tool));
        set("accessModeFilter", new IntentAccessModeFilter(configService,
                new com.cretas.aims.ai.tool.WriteGuardService(), registry));
        when(configService.getIntentByCode("F006", "PRINT_TEMPLATE_CREATE_FROM_AI")).thenReturn(java.util.Optional.of(py.getBestMatch()));
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(py);
        IntentMatchResult result = service.recognizeIntentWithConfidence("生成打印模板", "F006", 3, 22L, "admin", null);
        assertThat(result.getBestMatch()).isNull();
        assertThat(result.getRequiresConfirmation()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void purposeReadOnlyUsesFactoryToolDeclaration(boolean write) throws Exception {
        IntentMatchResult py = match("SAMPLE_OPERATION");
        py.setTimingMs(Map.of("purposeReadOnly", 1L));
        AIIntentConfig catalog = new AIIntentConfig();
        catalog.setIntentCode("SAMPLE_OPERATION");
        catalog.setSensitivityLevel("LOW");
        catalog.setToolName("sample_tool");
        var tool = mock(com.cretas.aims.ai.tool.ToolExecutor.class);
        when(tool.getAccessMode()).thenReturn(write ? com.cretas.aims.ai.tool.ToolExecutor.AccessMode.WRITE
                : com.cretas.aims.ai.tool.ToolExecutor.AccessMode.READ);
        when(tool.getActionType()).thenReturn(com.cretas.aims.ai.tool.ToolExecutor.ActionType.READ);
        when(tool.getRiskLevel()).thenReturn(com.cretas.aims.ai.tool.ToolExecutor.RiskLevel.LOW);
        when(tool.getDomainTags()).thenReturn(java.util.Set.of());
        var registry = new com.cretas.aims.ai.tool.ToolRegistry();
        assertThat(registry.registerExternal("sample_tool", tool)).isTrue();
        when(configService.getIntentByCode("F006", "SAMPLE_OPERATION")).thenReturn(java.util.Optional.of(catalog));
        set("accessModeFilter", new IntentAccessModeFilter(configService,
                new com.cretas.aims.ai.tool.WriteGuardService(), registry));
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(py);
        IntentMatchResult result = service.recognizeIntentWithConfidence("测试操作", "F006", 3, 22L, "admin", null);
        if (write) {
            assertThat(result.getBestMatch()).isNull();
            assertThat(result.getRequiresConfirmation()).isTrue();
        } else {
            assertThat(result.getBestMatch().getIntentCode()).isEqualTo("SAMPLE_OPERATION");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void purposeRestrictedWriteNeverBecomesTheBestMatch(boolean cacheHit) throws Exception {
        IntentMatchResult py = match("TOOL_DECLARED_WRITE");
        py.setTimingMs(Map.of("purposeReadOnly", 1L));
        py.setDecisionTrace(Map.of("decisionAttempts", java.util.List.of(Map.of("choice", "TOOL_DECLARED_WRITE"))));
        set("accessModeFilter", accessModeFilter);
        when(accessModeFilter.isWriteIntent(anyString(), anyString())).thenReturn(true);
        if (cacheHit) {
            when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(py);
        } else {
            when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(py);
        }
        try (var scope = IntentFlywheelTurnContext.open()) {
            IntentMatchResult result = service.recognizeIntentWithConfidence(
                    "采购审批怎么操作", "F006", 3, 22L, "admin", null);
            assertThat(result.getBestMatch()).isNull();
            assertThat(result.getRequiresConfirmation()).isTrue();
            assertThat(result.getTimingMs()).containsEntry("decisionNone", 1L);
            assertThat(scope.turn().lastRecognition().getDecisionTrace()).isEqualTo(py.getDecisionTrace());
        }
    }

    @Test
    void pythonDecisionNoneEarlyReturnIsRecorded() {
        IntentMatchResult none = IntentMatchResult.empty("先别入库");
        none.setTimingMs(new HashMap<>(Map.of("decisionNone", 1L)));
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(none);

        try (IntentFlywheelTurnContext.Scope scope = IntentFlywheelTurnContext.open()) {
            service.recognizeIntentWithConfidence("先别入库", "F001", 3, 22L, "admin", null);

            assertThat(scope.turn().stages()).containsExactly("PYTHON_DECISION_NONE");
            assertThat(scope.turn().recognitionCount()).isEqualTo(1);
            assertThat(FlywheelDecisionAnalysis.analyse(scope.turn(), null).action())
                    .isEqualTo(com.cretas.aims.entity.intent.IntentFlywheelTurn.Action.NONE);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void assignedFactoryDistinguishesDecodedLegacyTraceFromBreakerFallback(boolean decodedLegacy) throws Exception {
        var levels = mock(AiLevelIntentCachePolicy.class);
        when(levels.bypassLegacyCache("F001")).thenReturn(true);
        set("levelCachePolicy", levels);
        var empty = IntentMatchResult.empty("查询订单");
        if (decodedLegacy) {
            empty.setDecisionTrace(Map.of("optionSetHash", "os-sha256:fixture"));
        }
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(empty);
        var cached = match("LEGACY_READ");
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(cached);
        var actual = service.recognizeIntentWithConfidence("查询订单", "F001", 3, 22L, "admin", null);
        assertThat(actual.hasMatch()).isEqualTo(decodedLegacy);
        if (!decodedLegacy) {
            verifyNoInteractions(cache);
            verify(pipelineService, never()).recognizeIntentWithConfidence(
                    "查询订单", "F001", 3, 22L, "admin", null);
        }
    }

    @Test
    void assignedConfigFailureKeepsPurposeRestrictionAndRecordsOneTrace() throws Exception {
        var levels = mock(AiLevelIntentCachePolicy.class);
        when(levels.bypassLegacyCache("F001")).thenReturn(true);
        set("levelCachePolicy", levels);
        set("accessModeFilter", accessModeFilter);
        var cached = match("TOOL_DECLARED_WRITE");
        cached.setTimingMs(Map.of("purposeReadOnly", 1L));
        when(accessModeFilter.isWriteIntent(anyString(), anyString())).thenReturn(true);
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(cached);
        var fallback = IntentMatchResult.empty("查询采购");
        var evidence = Map.of("actualLevel", "legacy", "reason", "config_unavailable", "turnId", "fixture");
        fallback.setDecisionTrace(Map.of("aiLevel", evidence));
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(fallback);

        try (var scope = IntentFlywheelTurnContext.open()) {
            var actual = service.recognizeIntentWithConfidence("查询采购", "F001", 3, 22L, "admin", null);
            assertThat(actual.hasMatch()).isFalse();
            assertThat(actual.getRequiresConfirmation()).isTrue();
            assertThat(scope.turn().recognitionCount()).isEqualTo(1);
            assertThat(scope.turn().lastRecognition().getDecisionTrace()).containsEntry("aiLevel", evidence);
        }
    }

    @Test
    void legacyPipelineExitIsRecordedThroughTheAccessModeFilter() {
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(IntentMatchResult.empty("查询订单"));
        when(pipelineService.recognizeIntentWithConfidence(eq("查询订单"), eq("F001"), eq(3), eq(22L), eq("admin"), isNull()))
                .thenReturn(match("LEGACY_INTENT"));

        try (IntentFlywheelTurnContext.Scope scope = IntentFlywheelTurnContext.open()) {
            service.recognizeIntentWithConfidence("查询订单", "F001", 3, 22L, "admin", null);

            assertThat(scope.turn().stages()).endsWith("SEMANTIC");
            assertThat(scope.turn().lastRecognition().getBestMatch().getIntentCode()).isEqualTo("LEGACY_INTENT");
            assertThat(FlywheelDecisionAnalysis.analyse(scope.turn(), null).source()).isEqualTo("RULE");
        }
    }

    @Test
    void noOpenScopeMeansNothingIsKept() {
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(match("PY_INTENT"));
        service.recognizeIntentWithConfidence("查询订单", "F001", 3, 22L, "admin", null);
        assertThat(IntentFlywheelTurnContext.current()).isNull();
    }

    @Test
    void pythonResponseJsonKeepsDecisionTraceOnTheJavaSide() throws Exception {
        String json = "{\"success\":true,\"data\":{\"bestMatch\":null,\"confidence\":0.2,"
                + "\"decisionTrace\":{\"luna\":\"fallback\",\"fallback\":{\"hop\":\"combo\",\"outcome\":\"answered\"},"
                + "\"optionSetHash\":\"os-sha256:1234\"}}}";
        ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        PythonIntentMatchResponse body = mapper.readValue(json, PythonIntentMatchResponse.class);

        Map<String, Object> trace = body.getData().getDecisionTrace();
        assertThat(trace).containsEntry("luna", "fallback").containsEntry("optionSetHash", "os-sha256:1234");
        assertThat(trace.get("fallback")).isInstanceOf(Map.class);
    }
}
