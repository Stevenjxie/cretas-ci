package com.cretas.aims.service.execution;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.aspect.ProcessSecretToolOutputAspect;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.calibration.ToolCallCache;
import com.cretas.aims.entity.calibration.ToolCallRecord;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.processsecret.ProcessSecretGrant;
import com.cretas.aims.entity.processsecret.ProcessSecretGranteeType;
import com.cretas.aims.entity.processsecret.ProcessSecretPolicy;
import com.cretas.aims.entity.processsecret.ProcessSecretStorageMode;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.calibration.ToolCallCacheRepository;
import com.cretas.aims.repository.calibration.ToolCallRecordRepository;
import com.cretas.aims.repository.processsecret.ProcessSecretGrantRepository;
import com.cretas.aims.repository.processsecret.ProcessSecretPolicyRepository;
import com.cretas.aims.repository.workflow.ProductionWorkflowInstanceRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.calibration.impl.ToolCallRedundancyServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.processsecret.ProcessSecretAuditRecorder;
import com.cretas.aims.service.processsecret.ProcessSecretPayloadScrubber;
import com.cretas.aims.service.processsecret.ProcessSecretTestHooks;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B104 终审 H1: 工具结果缓存命中时工具不执行, 工具出口 ({@link ProcessSecretToolOutputAspect}) 也就不跑;
 * 线上那几次请求全是 {@code cached:true}, SSE 把缓存里的完整配方原样推给了 App。
 *
 * <p>守的性质 (走真实 {@code ToolDispatchService.executeWithTool} + 真实 {@link ToolCallRedundancyServiceImpl} 内存缓存
 * + 真实 AOP 工具出口): 调用者当下无权时, 不管结果来自执行还是缓存命中, 同步响应与 SSE result 事件<b>整个序列化后</b>
 * 都找不到保密样本值; 授权回来后看得到 (按调用者授权给, 不是一律剔除)。</p>
 */
@DisplayName("B104 工艺保密: 工具结果缓存命中也按当前调用者与保密状态裁剪 (同步 + SSE)")
class ProcessSecretToolCacheReplayContractTest {

    static final String F = "F-A";
    static final String SECRET = "P-B104";
    static final long OWNER = 10L;
    static final long QM = 5L;
    static final String SAMPLE = "0.7311";
    static final String TOOL = "bom_recipe_query";
    static final String SESSION = "b104-session";

    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    final AtomicBoolean secrecyOn = new AtomicBoolean(false);
    final AtomicBoolean granted = new AtomicBoolean(false);
    final AtomicInteger executions = new AtomicInteger();

    ProcessSecretAccessService access;
    ProcessSecretPayloadScrubber scrubber;
    ToolCallRedundancyServiceImpl redundancy;
    ToolDispatchService dispatch;

    void setUp() {
        ProcessSecretPolicyRepository policies = mock(ProcessSecretPolicyRepository.class);
        ProcessSecretGrantRepository grants = mock(ProcessSecretGrantRepository.class);
        ProcessSecretPolicy policy = ProcessSecretPolicy.builder().id(1L).factoryId(F).productTypeId(SECRET)
                .storageMode(ProcessSecretStorageMode.CLOUD_RESTRICTED).ownerUserId(OWNER).createdBy(OWNER).build();
        when(policies.findByFactoryIdAndProductTypeId(F, SECRET))
                .thenAnswer(i -> secrecyOn.get() ? Optional.of(policy) : Optional.empty());
        when(policies.findByFactoryIdOrderByProductTypeIdAsc(F))
                .thenAnswer(i -> secrecyOn.get() ? List.of(policy) : List.of());
        ProcessSecretGrant grant = ProcessSecretGrant.builder().id(7L).factoryId(F).productTypeId(SECRET)
                .granteeType(ProcessSecretGranteeType.FACTORY_USER).granteeId(QM).canViewFull(true).build();
        when(grants.findActive(anyString(), anyString(), any(), any(), any()))
                .thenAnswer(i -> granted.get() ? List.of(grant) : List.of());
        access = new ProcessSecretAccessService(policies, grants, mock(ProcessSecretAuditRecorder.class));
        BomRecipeRepository recipes = mock(BomRecipeRepository.class);
        BomRecipe recipe = new BomRecipe();
        recipe.setId("r1");
        recipe.setFactoryId(F);
        recipe.setProductTypeId(SECRET);
        when(recipes.findById("r1")).thenReturn(Optional.of(recipe));
        scrubber = ProcessSecretTestHooks.scrubber(access, recipes,
                mock(ProductionWorkflowInstanceRepository.class), mock(ProductionPlanRepository.class));

        ToolCallRecordRepository records = mock(ToolCallRecordRepository.class);
        ToolCallCacheRepository cache = mock(ToolCallCacheRepository.class);
        when(records.save(any())).thenAnswer(i -> { ToolCallRecord r = i.getArgument(0); r.setId(1L); return r; });
        when(records.findFirstBySessionIdAndToolNameAndParametersHashAndCreatedAtAfterOrderByCreatedAtDesc(
                anyString(), anyString(), anyString(), any())).thenReturn(Optional.empty());
        when(cache.findValidCache(anyString(), any())).thenReturn(Optional.empty());
        when(cache.findByCacheKey(anyString())).thenReturn(Optional.empty());
        redundancy = spy(new ToolCallRedundancyServiceImpl(records, cache, json));
        ReflectionTestUtils.setField(redundancy, "memoryCacheEnabled", true);
        ReflectionTestUtils.setField(redundancy, "defaultCacheTtlMinutes", 5);

        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(F, TOOL)).thenReturn(true);
        dispatch = new ToolDispatchService(registry, json, null, redundancy,
                mock(SelfCorrectionService.class), mock(CorrectionAgentService.class),
                mock(ExternalVerifierService.class), mock(ToolResultValidatorService.class),
                mock(ParameterExtractionLearningService.class));
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        when(rbac.isAllowed(any(), anyMap())).thenReturn(true);
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        PriceFieldResponseAdvice prices = mock(PriceFieldResponseAdvice.class);
        when(prices.toolPriceDecision(any()))
                .thenReturn(new PriceFieldResponseAdvice.ToolPriceDecision(actor(QM), Set.of()));
        ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", prices);
        ReflectionTestUtils.setField(dispatch, "processSecretScrubber", scrubber);
    }

    static AuthenticatedActor actor(long id) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, F, "quality_manager");
    }

    /** 与线上 B104-3rd-locked-ai-QM.json 同形: 配方 + 明细 + 字符串形式的工艺图快照。 */
    static String recipeJson() {
        try {
            ObjectMapper m = new ObjectMapper();
            List<Map<String, Object>> nodes = List.of(Map.of("id", "m:fg", "kind", "FINISHED_GOOD",
                    "data", Map.of("name", "成品", "skuId", SECRET,
                            "packagingBindings", List.of(new LinkedHashMap<>(Map.of(
                                    "materialName", "PACK", "packagingRole", "PRIMARY_CONTAINER",
                                    "naturalQuantity", new java.math.BigDecimal(SAMPLE),
                                    "standardQuantity", new java.math.BigDecimal(SAMPLE)))))));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", 2590);
            item.put("recipeId", "r1");
            item.put("factoryId", F);
            item.put("materialName", "PACK");
            item.put("standardQuantity", new java.math.BigDecimal(SAMPLE));
            item.put("naturalQuantity", new java.math.BigDecimal(SAMPLE));
            Map<String, Object> recipe = new LinkedHashMap<>();
            recipe.put("id", "r1");
            recipe.put("factoryId", F);
            recipe.put("productTypeId", SECRET);
            recipe.put("productName", "成品");
            recipe.put("workflowNodesSnapshotJson", m.writeValueAsString(nodes));
            recipe.put("items", List.of(item));
            return m.writeValueAsString(Map.of("success", true, "message", "查询成功", "data", recipe));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    class RecipeTool implements ToolExecutor {
        @Override public AccessMode getAccessMode() { return AccessMode.READ; }
        @Override public String getToolName() { return TOOL; }
        @Override public String getDescription() { return "recipe read"; }
        @Override public Map<String, Object> getParametersSchema() {
            return Map.of("type", "object", "properties", Map.of(), "required", List.of());
        }
        @Override public String execute(ToolCall toolCall, Map<String, Object> context) {
            executions.incrementAndGet();
            return recipeJson();
        }
    }

    /** 生产上工具 Bean 是 AOP 代理: 执行路径经过真实的工具出口。 */
    ToolExecutor proxiedTool() {
        AspectJProxyFactory factory = new AspectJProxyFactory(new RecipeTool());
        factory.setProxyTargetClass(true);
        factory.addAspect(new ProcessSecretToolOutputAspect(scrubber, json));
        return factory.getProxy();
    }

    IntentExecuteResponse ask(ToolExecutor tool) {
        AIIntentConfig intent = AIIntentConfig.builder().intentCode("BOM_RECIPE_QUERY").intentName("配方")
                .intentCategory("QUERY").toolName(TOOL).build();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor(QM))) {
            return dispatch.executeWithTool(tool, F, IntentExecuteRequest.builder().sessionId(SESSION)
                    .userInput("配方用量").context(new HashMap<>()).build(), intent, QM, "quality_manager", null);
        }
    }

    /** 同步出口: executeWithTool 的响应整个序列化 (不靠 HTTP 层兜底)。 */
    String syncWire(IntentExecuteResponse response) throws Exception {
        return json.writeValueAsString(response);
    }

    /** SSE 出口: SseStreamingService.sendSseEvent 推出去的 result 事件 (不经过 HTTP 响应层)。 */
    String sseWire(IntentExecuteResponse response) throws Exception {
        SseStreamingService sse = new SseStreamingService(null, null, null, null, json, null, null, null, null, null);
        ReflectionTestUtils.setField(sse, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        List<Object> sent = new ArrayList<>();
        SseEmitter emitter = new SseEmitter() {
            @Override
            public void send(SseEventBuilder builder) {
                for (var item : builder.build()) sent.add(item.getData());
            }
        };
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor(QM))) {
            sse.sendSseEvent(emitter, "result", response);
        } finally {
            sse.destroy();
        }
        return sent.stream().filter(o -> o instanceof String s && s.startsWith("{"))
                .map(String::valueOf).findFirst().orElseThrow();
    }

    static boolean cached(IntentExecuteResponse response) {
        return response.getMetadata() != null && Boolean.TRUE.equals(response.getMetadata().get("cached"));
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> lastKeyParams() {
        ArgumentCaptor<Map> captured = ArgumentCaptor.forClass(Map.class);
        verify(redundancy, atLeastOnce()).isRedundant(eq(SESSION), eq(TOOL), captured.capture());
        return captured.getValue();
    }

    String cacheKey(Map<String, Object> keyParams) {
        return ToolCallCache.generateCacheKey(SESSION, TOOL, redundancy.computeParametersHash(keyParams));
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> memory() {
        return (Map<String, Object>) ReflectionTestUtils.getField(redundancy, "memoryCache");
    }

    @Test
    @DisplayName("保密关时写入缓存 → 开保密后: 指纹变了不命中; 旧条目被命中也按当前调用者重裁; 授权回来看得到")
    void cachedRecipeIsRescrubbedForTheCurrentCallerOnBothExits() throws Exception {
        setUp();
        ToolExecutor tool = proxiedTool();

        // 1. 工艺保密关: 真实执行, 完整结果写进缓存 (阳性: 样本值确实在, 且确实进了缓存)
        IntentExecuteResponse open = ask(tool);
        assertThat(executions.get()).isEqualTo(1);
        assertThat(cached(open)).isFalse();
        assertThat(syncWire(open)).contains(SAMPLE);
        Map<String, Object> openKey = lastKeyParams();
        assertThat(memory()).containsKey(cacheKey(openKey));
        IntentExecuteResponse openAgain = ask(tool);
        assertThat(cached(openAgain)).isTrue();
        assertThat(executions.get()).isEqualTo(1);

        // 2. 开保密 (QM 无授权): 保密状态进了缓存键 → 不命中旧结果, 真实执行并经工具出口裁剪
        secrecyOn.set(true);
        access.invalidate(F);
        IntentExecuteResponse locked = ask(tool);
        Map<String, Object> lockedKey = lastKeyParams();
        assertThat(lockedKey.get("__serverToolProcessSecretState"))
                .isNotEqualTo(openKey.get("__serverToolProcessSecretState"));
        assertThat(cached(locked)).isFalse();
        assertThat(executions.get()).isEqualTo(2);
        assertThat(syncWire(locked)).doesNotContain(SAMPLE);
        assertThat(sseWire(locked)).doesNotContain(SAMPLE);

        // 3. 旧版本写下的 / 指纹恰好没变的完整条目被命中: 命中后按当前调用者重新裁剪, 两个出口都找不到样本值
        Object fullEntry = memory().get(cacheKey(openKey));
        assertThat(fullEntry).isNotNull();
        memory().put(cacheKey(lockedKey), fullEntry);
        IntentExecuteResponse replayed = ask(tool);
        assertThat(cached(replayed)).isTrue();
        assertThat(executions.get()).isEqualTo(2);
        verify(redundancy, atLeastOnce()).getCachedResult(eq(SESSION), eq(TOOL), anyMap());
        String replayedSync = syncWire(replayed);
        assertThat(replayedSync).doesNotContain(SAMPLE);
        assertThat(replayedSync).contains("workflowNodesSnapshotJson", "PACK", "processSecret");
        assertThat(sseWire(replayed)).doesNotContain(SAMPLE);

        // 4. 授权回来 (L4): 指纹变 → 不吃授权前已裁剪的缓存, 看得到; 再问一次命中缓存仍看得到 (重裁不误伤有权的人)
        granted.set(true);
        IntentExecuteResponse grantedNow = ask(tool);
        assertThat(cached(grantedNow)).isFalse();
        assertThat(executions.get()).isEqualTo(3);
        assertThat(syncWire(grantedNow)).contains(SAMPLE);
        IntentExecuteResponse grantedCached = ask(tool);
        assertThat(cached(grantedCached)).isTrue();
        assertThat(executions.get()).isEqualTo(3);
        assertThat(syncWire(grantedCached)).contains(SAMPLE);
        assertThat(sseWire(grantedCached)).contains(SAMPLE);

        // 5. 再撤销: 指纹回到无授权档, 命中第 3 步放进去的完整条目 —— 重裁后仍找不到样本值
        granted.set(false);
        IntentExecuteResponse revoked = ask(tool);
        assertThat(syncWire(revoked)).doesNotContain(SAMPLE);
        assertThat(sseWire(revoked)).doesNotContain(SAMPLE);
    }

    @Test
    @DisplayName("旧格式缓存条目 (没记工艺读数) 不重放, 改为真实执行")
    void legacyEntryWithoutSecretReadsIsNotReplayed() throws Exception {
        setUp();
        secrecyOn.set(true);
        ToolExecutor tool = proxiedTool();
        IntentExecuteResponse first = ask(tool);
        assertThat(executions.get()).isEqualTo(1);
        String key = cacheKey(lastKeyParams());
        Object entry = memory().get(key);
        assertThat(entry).isNotNull();
        String legacy = json.writeValueAsString(new PriceScopedToolResult(recipeJson(), Set.of()));
        Class<?> type = Class.forName(ToolCallRedundancyServiceImpl.class.getName() + "$MemoryCacheEntry");
        var constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        memory().put(key, constructor.newInstance(legacy, 1L, java.time.LocalDateTime.now().plusMinutes(5)));
        IntentExecuteResponse second = ask(tool);
        assertThat(cached(second)).isFalse();
        assertThat(executions.get()).isEqualTo(2);
        assertThat(syncWire(first)).doesNotContain(SAMPLE);
        assertThat(syncWire(second)).doesNotContain(SAMPLE);
    }
}
