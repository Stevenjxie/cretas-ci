package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.cache.IntentResultCache;
import com.cretas.aims.client.PythonAiMatcherClient;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.dto.intent.PythonIntentMatchRequest;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.impl.AIIntentServiceImpl;
import com.cretas.aims.service.intent.FrontlineAiWriteGrantService;
import com.cretas.aims.service.intent.IntentAccessModeFilter;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.IntentRecognitionPipelineService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B355-S1A 终审 M2/M3: 上传表是识别返回里「服务端盖章」的正式只读候选, 不是事后补的按钮。
 *
 * <p>真的: AIIntentServiceImpl (真识别入口, 含盖章)、IntentAccessModeFilter、ClarificationCandidateService。
 * 桩 (只替最外层): Python 识别客户端、意图配置库 (上传表在库里没有配置行, 与生产一致)、权限闸。
 * 守的行为: 盖了章的结果 (UploadRecognitionScope 打开的那一轮), mode=READ / OPERATE 下 UPLOAD_ANALYSIS 都留在候选里,
 * 与系统项按名次一起成为澄清选项; 系统第一名无权限时给上传按钮而不是 PERMISSION_DENIED; 没盖章 = 照旧按未知=写剔除。
 */
class UploadAnalysisEntryRealChainContractTest {

    private static final String F = "F001";
    private static final String ROLE = "factory_super_admin";
    private static final long UPLOAD_ID = 77L;
    private static final String Q = "各产品的销售额占比";
    private static final String SYSTEM = "PROCESS_TASK_QUERY";
    private static final String UPLOAD = "UPLOAD_ANALYSIS";

    private final IntentConfigManagementService configService = mock(IntentConfigManagementService.class);
    private final PythonAiMatcherClient pythonClient = mock(PythonAiMatcherClient.class);
    private final IntentResultCache cache = mock(IntentResultCache.class);
    private final IntentRecognitionPipelineService pipeline = mock(IntentRecognitionPipelineService.class);
    private AIIntentServiceImpl service;
    private ClarificationCandidateService clarification;

    @BeforeEach
    void setup() {
        service = new AIIntentServiceImpl(pipeline, configService, null);
        ReflectionTestUtils.setField(service, "pythonClient", pythonClient);
        ReflectionTestUtils.setField(service, "intentResultCache", cache);
        ReflectionTestUtils.setField(service, "usePythonMatcher", true);
        IntentAccessModeFilter filter = new IntentAccessModeFilter(configService, new WriteGuardService(), mock(ToolRegistry.class));
        ReflectionTestUtils.setField(service, "accessModeFilter", filter);
        FrontlineAiWriteGrantService grants = mock(FrontlineAiWriteGrantService.class);
        when(grants.denyReason(any(), any(), any(), any())).thenReturn(Optional.empty());
        clarification = new ClarificationCandidateService(configService, mock(IntentPermissionGate.class), filter,
                new WriteGuardService(), grants, mock(ToolRegistry.class));
        when(configService.resolveBusinessDomain(anyString())).thenReturn("FACTORY");
        // 上传表: 没有任何配置行 (getIntentByCode(F, "UPLOAD_ANALYSIS") 保持 Mockito 默认的 Optional.empty)
        AIIntentConfig system = AIIntentConfig.builder().intentCode(SYSTEM).intentName("工序任务查询")
                .intentCategory("PRODUCTION").businessType("FACTORY").sensitivityLevel("LOW").isActive(true).build();
        when(configService.getIntentByCode(F, SYSTEM)).thenReturn(Optional.of(system));
        when(configService.hasPermission(F, SYSTEM, ROLE)).thenReturn(true);
    }

    // ---------------------------------------------------------------- 候选保留 + 名次顺序

    @Test
    @DisplayName("mode=READ 盖章: 系统项与上传项都在, 顺序按名次 (两种名次各一遍)")
    void readModeKeepsSystemAndUploadInRankOrder() {
        assertRankOrder("READ");
    }

    @Test
    @DisplayName("mode=OPERATE 盖章: 系统项与上传项都在, 顺序按名次 (两种名次各一遍)")
    void operateModeKeepsSystemAndUploadInRankOrder() {
        assertRankOrder("OPERATE");
    }

    @Test
    void materialClarificationRetainsOnlyTheVerifiedUploadAlternative() {
        String question = "本月用了多少公斤";
        String consumption = "BATCH_CONSUMPTION_QUERY";
        var intent = AIIntentConfig.builder().intentCode(consumption).intentName("查物料用量")
                .intentCategory("PRODUCTION").businessType("FACTORY").sensitivityLevel("LOW").isActive(true).build();
        when(configService.getIntentByCode(F, consumption)).thenReturn(Optional.of(intent));
        when(configService.hasPermission(F, consumption, ROLE)).thenReturn(true);
        for (boolean stamped : List.of(false, true)) {
            var picked = asked(consumption, UPLOAD).toBuilder().userInput(question)
                    .timingMs(Map.of("purposeConfirmationOnly", 1L)).build();
            var result = recognize(question, "READ", stamped, picked);
            var shown = clarification.clarify(result, F, 22L, ROLE, "READ");
            assertThat(shown.message()).contains("哪种物料", "公斤");
            assertThat(shown.actions()).extracting(IntentExecuteResponse.SuggestedAction::getActionCode)
                    .containsExactlyElementsOf(stamped ? List.of("SELECT_INTENT", "REPHRASE") : List.of("REPHRASE"));
            assertThat(codes(shown)).containsExactlyElementsOf(stamped ? List.of(UPLOAD + ":" + UPLOAD_ID) : List.of());
        }
    }

    private void assertRankOrder(String mode) {
        ClarificationCandidateService.Clarification systemFirst = clarify(mode, true, SYSTEM, UPLOAD);
        assertThat(systemFirst.status()).isEqualTo("NEED_CLARIFICATION");
        assertThat(codes(systemFirst)).containsExactly(SYSTEM, UPLOAD + ":" + UPLOAD_ID);
        assertThat(systemFirst.message()).contains("分析已选的表").contains("工序任务查询");
        ClarificationCandidateService.Clarification uploadFirst = clarify(mode, true, UPLOAD, SYSTEM);
        assertThat(codes(uploadFirst)).containsExactly(UPLOAD + ":" + UPLOAD_ID, SYSTEM);
    }

    // ---------------------------------------------------------------- 系统第一名无权限

    @Test
    @DisplayName("系统第一名无权限、上传可用: 给上传按钮不给 PERMISSION_DENIED, 无权限的系统项不展示 (READ / OPERATE)")
    void deniedTopSystemItemStillOffersTheUploadButton() {
        when(configService.hasPermission(F, SYSTEM, ROLE)).thenReturn(false);
        for (String mode : List.of("READ", "OPERATE")) {
            ClarificationCandidateService.Clarification systemFirst = clarify(mode, true, SYSTEM, UPLOAD);
            assertThat(systemFirst.status()).as(mode).isEqualTo("NEED_CLARIFICATION");
            assertThat(codes(systemFirst)).as(mode).containsExactly(UPLOAD + ":" + UPLOAD_ID);
            ClarificationCandidateService.Clarification uploadFirst = clarify(mode, true, UPLOAD, SYSTEM);
            assertThat(uploadFirst.status()).as(mode).isEqualTo("NEED_CLARIFICATION");
            assertThat(codes(uploadFirst)).as(mode).containsExactly(UPLOAD + ":" + UPLOAD_ID);
        }
        // 阴性对照: 没盖章 (这一轮不是上传源已验证) = 没有上传项, 系统第一名无权限仍照旧报权限拒绝
        ClarificationCandidateService.Clarification unstamped = clarify("READ", false, SYSTEM, UPLOAD);
        assertThat(unstamped.status()).isEqualTo("PERMISSION_DENIED");
        assertThat(codes(unstamped)).isEmpty();
    }

    // ---------------------------------------------------------------- 没盖章照旧剔除 (阴性)

    @Test
    @DisplayName("没盖章: UPLOAD_ANALYSIS 不成为候选 (READ 被过滤器剔除, 澄清层任何模式都不收); 盖章的同一输入保留 (阳性对照)")
    void unstampedUploadCandidateIsStillDropped() {
        for (String mode : List.of("READ", "OPERATE")) {
            IntentMatchResult unstamped = recognize(mode, false, asked(SYSTEM, UPLOAD));
            assertThat(unstamped.getVerifiedUploadSourceId()).as(mode).isNull();
            if ("READ".equals(mode)) {   // OPERATE 的过滤器对查不到配置的码本来就不剔除 (既有行为); 澄清层下面照样不收
                assertThat(candidateCodes(unstamped)).as(mode).containsExactly(SYSTEM);
            }
            // 既有规则: 决策层要用户选、却只剩 1 个系统项 ⇒ 只给「重新描述」; 上传项没有因为模型列了它就出现
            assertThat(codes(clarification.clarify(unstamped, F, 22L, ROLE, mode))).as(mode).isEmpty();

            IntentMatchResult stamped = recognize(mode, true, asked(SYSTEM, UPLOAD));
            assertThat(stamped.getVerifiedUploadSourceId()).as(mode).isEqualTo(UPLOAD_ID);
            assertThat(candidateCodes(stamped)).as(mode).containsExactly(SYSTEM, UPLOAD);
            assertThat(codes(clarification.clarify(stamped, F, 22L, ROLE, mode))).as(mode)
                    .containsExactly(SYSTEM, UPLOAD + ":" + UPLOAD_ID);
        }
    }

    @Test
    @DisplayName("章只由服务端在识别入口盖: Python 响应 / JSON 带不进来, 也不会被序列化出去")
    void stampIsServerOnlyAndNeverInJson() throws Exception {
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        IntentMatchResult stamped = recognize("READ", true, asked(SYSTEM, UPLOAD));
        assertThat(stamped.getVerifiedUploadSourceId()).isEqualTo(UPLOAD_ID);
        assertThat(json.writeValueAsString(stamped)).doesNotContain("verifiedUploadSourceId");
        IntentMatchResult forged = json.readValue(
                "{\"userInput\":\"x\",\"verifiedUploadSourceId\":99}", IntentMatchResult.class);
        assertThat(forged.getVerifiedUploadSourceId()).isNull();
    }

    // ---------------------------------------------------------------- 原话缓存 (从 AIIntentServiceImplPythonIntegrationTest 移来)

    @Test
    @DisplayName("缓存键不含上传源: 带已验证上传源的一轮不读也不写按原话缓存; 同一句不带上传源照常命中 (阳性对照)")
    void verifiedUploadSourceNeitherReadsNorWritesTheUtteranceCache() {
        IntentMatchResult cached = realMatch("CACHED_INTENT");
        when(cache.get(anyString(), anyString(), anyString(), anyString())).thenReturn(cached);
        IntentMatchResult py = realMatch("PY_INTENT");
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(py);

        IntentMatchResult withUpload;
        try (var scope = UploadRecognitionScope.open(UPLOAD_ID)) {
            withUpload = service.recognizeIntentWithConfidence(Q, "F001", 3, 22L, "admin", null);
        }
        assertThat(withUpload.getBestMatch().getIntentCode()).isEqualTo("PY_INTENT");
        verify(cache, never()).get(anyString(), anyString(), anyString(), anyString());
        verify(cache, never()).put(anyString(), anyString(), anyString(), anyString(), any());
        ArgumentCaptor<PythonIntentMatchRequest> sent = ArgumentCaptor.forClass(PythonIntentMatchRequest.class);
        verify(pythonClient, times(1)).match(sent.capture());
        assertThat(sent.getValue().getUploadSource().getUploadId()).isEqualTo(UPLOAD_ID);

        IntentMatchResult without = service.recognizeIntentWithConfidence(Q, "F001", 3, 22L, "admin", null);
        assertThat(without.getBestMatch().getIntentCode()).isEqualTo("CACHED_INTENT");
        verify(pythonClient, times(1)).match(any(PythonIntentMatchRequest.class));
    }

    // ---------------------------------------------------------------- 夹具

    private static IntentMatchResult realMatch(String code) {
        AIIntentConfig cfg = new AIIntentConfig();
        cfg.setIntentCode(code);
        cfg.setIntentName(code);
        return IntentMatchResult.builder().bestMatch(cfg).confidence(0.95)
                .matchMethod(IntentMatchResult.MatchMethod.SEMANTIC).userInput(Q).build();
    }

    /** 决策层「先问」且只给多选 (Python 真实形状): 按名次给候选, 没有最佳项。每次新建对象 (识别会在结果上盖章)。 */
    private static IntentMatchResult asked(String... rankedCodes) {
        List<IntentMatchResult.CandidateIntent> candidates = new ArrayList<>();
        double confidence = 0.5;
        for (String code : rankedCodes) {
            candidates.add(IntentMatchResult.CandidateIntent.builder().intentCode(code).confidence(confidence).build());
            confidence -= 0.1;
        }
        return IntentMatchResult.empty(Q).toBuilder()
                .matchMethod(IntentMatchResult.MatchMethod.LLM).requiresConfirmation(true)
                .timingMs(Map.of("purposeConfirmationOnly", 1L, "decisionMultiChoiceOnly", 1L))
                .topCandidates(candidates).build();
    }

    private IntentMatchResult recognize(String mode, boolean withVerifiedUpload, IntentMatchResult fromPython) {
        return recognize(Q, mode, withVerifiedUpload, fromPython);
    }

    private IntentMatchResult recognize(String question, String mode, boolean withVerifiedUpload,
                                        IntentMatchResult fromPython) {
        when(pythonClient.match(any(PythonIntentMatchRequest.class))).thenReturn(fromPython);
        if (!withVerifiedUpload) {
            return service.recognizeIntentWithConfidence(question, F, 3, 22L, ROLE, null, mode, null);
        }
        try (var scope = UploadRecognitionScope.open(UPLOAD_ID)) {
            return service.recognizeIntentWithConfidence(question, F, 3, 22L, ROLE, null, mode, null);
        }
    }

    private ClarificationCandidateService.Clarification clarify(String mode, boolean stamped, String... ranked) {
        IntentMatchResult result = recognize(mode, stamped, asked(ranked));
        return clarification.clarify(result, F, 22L, ROLE, mode);
    }

    private static List<String> codes(ClarificationCandidateService.Clarification c) {
        return codes(c.actions());
    }

    private static List<String> codes(List<IntentExecuteResponse.SuggestedAction> actions) {
        List<String> out = new ArrayList<>();
        for (IntentExecuteResponse.SuggestedAction a : actions) {
            if ("SELECT_INTENT".equals(a.getActionCode())) {
                out.add(String.valueOf(a.getParameters().get("intentCode")));
            }
        }
        return out;
    }

    private static List<String> candidateCodes(IntentMatchResult result) {
        return result.getTopCandidates().stream().map(IntentMatchResult.CandidateIntent::getIntentCode).toList();
    }
}
