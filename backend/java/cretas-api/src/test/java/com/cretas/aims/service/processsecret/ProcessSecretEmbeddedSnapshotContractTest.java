package com.cretas.aims.service.processsecret;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.aspect.ProcessSecretToolOutputAspect;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.processsecret.ProcessSecretPolicy;
import com.cretas.aims.entity.processsecret.ProcessSecretStorageMode;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.processsecret.ProcessSecretGrantRepository;
import com.cretas.aims.repository.processsecret.ProcessSecretPolicyRepository;
import com.cretas.aims.repository.workflow.ProductionWorkflowInstanceRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.ProcessSecretResponseAdvice;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B104 (2026-12-07 F006 线上验收): 工艺保密开着、调用者无授权时, AI 配方回答里配方明细的单位用量已隐藏,
 * 但同一响应 {@code resultData.data.workflowNodesSnapshotJson} (工艺图快照, 字符串里装着 JSON) 里成品节点的
 * {@code packagingBindings[].standardQuantity / naturalQuantity} 原样带出 —— 正是声明已隐藏、授权后才读得到的值;
 * 配方明细包材行的 {@code naturalQuantity} 也不在词表里。
 *
 * <p>守的性质: 无授权时<b>整个响应序列化后</b>找不到保密样本值 (不只盯一个字段); 负责人看得到 (按调用者授权给,
 * 不是对所有人剔除)。两个出口都走真实入口: AI 工具结果经真实 Spring AOP 代理上的
 * {@link ProcessSecretToolOutputAspect} (同步 execute 与 SSE execute/stream 共用这条工具出口),
 * HTTP 响应经 {@link ProcessSecretResponseAdvice#beforeBodyWrite} (POST /ai-intents/execute 的路由模板)。</p>
 */
@DisplayName("B104 工艺保密: 字符串里的工艺图快照同样按调用者授权裁剪")
class ProcessSecretEmbeddedSnapshotContractTest {

    static final String F = "F-A";
    static final String SECRET = "P-B104";
    static final long OWNER = 10L;
    static final long QUALITY_MANAGER = 5L;
    /** 不常见的样本值: 任何位置出现都只能是被保护的用量。 */
    static final String SAMPLE = "0.7311";

    /** 与 Boot 注入的一样带 JSR-310 (ApiResponse.timestamp), 整个响应体才能原样序列化。 */
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    ProcessSecretAccessService access;
    ProcessSecretPayloadScrubber scrubber;
    BomRecipeRepository recipes;

    @BeforeEach
    void setUp() {
        ProcessSecretPolicyRepository policies = mock(ProcessSecretPolicyRepository.class);
        ProcessSecretGrantRepository grants = mock(ProcessSecretGrantRepository.class);
        when(grants.findActive(anyString(), anyString(), any(), any(), any())).thenReturn(List.of());
        ProcessSecretPolicy policy = ProcessSecretPolicy.builder().id(1L).factoryId(F).productTypeId(SECRET)
                .storageMode(ProcessSecretStorageMode.CLOUD_RESTRICTED).ownerUserId(OWNER).createdBy(OWNER).build();
        when(policies.findByFactoryIdAndProductTypeId(F, SECRET)).thenReturn(Optional.of(policy));
        when(policies.findByFactoryIdOrderByProductTypeIdAsc(F)).thenReturn(List.of(policy));
        access = new ProcessSecretAccessService(policies, grants, mock(ProcessSecretAuditRecorder.class));
        recipes = mock(BomRecipeRepository.class);
        BomRecipe recipe = new BomRecipe();
        recipe.setId("r1");
        recipe.setFactoryId(F);
        recipe.setProductTypeId(SECRET);
        when(recipes.findById("r1")).thenReturn(Optional.of(recipe));
        scrubber = ProcessSecretTestHooks.scrubber(access, recipes,
                mock(ProductionWorkflowInstanceRepository.class), mock(ProductionPlanRepository.class));
    }

    @AfterEach
    void clean() {
        RequestContextHolder.resetRequestAttributes();
    }

    static AuthenticatedActor actor(long id) {
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, F, "quality_manager");
    }

    /** 与线上 B104-3rd-locked-ai-QM.json 同形: 配方 + 明细 + 字符串形式的工艺图快照。 */
    static String recipeJson() throws Exception {
        ObjectMapper m = new ObjectMapper();
        List<Map<String, Object>> nodes = List.of(
                Map.of("id", "m:raw", "kind", "RAW_MATERIAL",
                        "data", Map.of("name", "RAW", "skuId", "RMT_RAW", "baseUnit", "kg"),
                        "position", Map.of("x", 40, "y", 100)),
                Map.of("id", "m:fg", "kind", "FINISHED_GOOD",
                        "data", Map.of("name", "成品", "skuId", SECRET, "baseUnit", "kg",
                                "packagingBindings", List.of(new LinkedHashMap<>(Map.of(
                                        "unit", "个", "materialName", "PACK", "packagingRole", "PRIMARY_CONTAINER",
                                        "materialTypeId", "RMT_PACK",
                                        "naturalQuantity", new java.math.BigDecimal(SAMPLE),
                                        "standardQuantity", new java.math.BigDecimal(SAMPLE))))),
                        "position", Map.of("x", 950, "y", 100)));
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", 2590);
        item.put("recipeId", "r1");
        item.put("factoryId", F);
        item.put("materialName", "PACK");
        item.put("unit", "个");
        item.put("materialCategory", "PACKAGING");
        item.put("packagingRole", "PRIMARY_CONTAINER");
        item.put("standardQuantity", new java.math.BigDecimal(SAMPLE));
        item.put("naturalQuantity", new java.math.BigDecimal(SAMPLE));
        item.put("naturalUnit", "个");
        Map<String, Object> recipe = new LinkedHashMap<>();
        recipe.put("id", "r1");
        recipe.put("factoryId", F);
        recipe.put("productTypeId", SECRET);
        recipe.put("productName", "成品");
        recipe.put("workflowNodesSnapshotJson", m.writeValueAsString(nodes));
        recipe.put("workflowEdgesSnapshotJson", "[{\"id\": \"e1\", \"source\": \"m:raw\", \"target\": \"m:fg\"}]");
        recipe.put("items", List.of(item));
        return m.writeValueAsString(Map.of("success", true, "message", "查询成功", "data", recipe));
    }

    /** 线上无授权时工具层返回了完整配方 (见回执): 这里直接给出同形结果, 只考出口裁剪。 */
    static class RecipeLikeTool implements ToolExecutor {
        @Override public String getToolName() { return "bom_recipe_query"; }
        @Override public String getDescription() { return "test"; }
        @Override public Map<String, Object> getParametersSchema() { return Map.of(); }
        @Override public String execute(ToolCall toolCall, Map<String, Object> context) {
            try {
                return recipeJson();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    ToolExecutor proxiedTool() {
        AspectJProxyFactory factory = new AspectJProxyFactory(new RecipeLikeTool());
        factory.setProxyTargetClass(true);
        factory.addAspect(new ProcessSecretToolOutputAspect(scrubber, json));
        return factory.getProxy();
    }

    String viaToolExit(long userId) throws Exception {
        try (AuthenticatedActor.ActorScope ignored = AuthenticatedActor.trustedAsyncScope(actor(userId))) {
            return proxiedTool().execute(ToolCall.of("1", "bom_recipe_query", "{}"),
                    Map.of("factoryId", F, "userId", userId, "userRole", "quality_manager"));
        }
    }

    @Test
    @DisplayName("AI 工具出口: 无授权时整份结果 (含快照字符串) 找不到样本值; 负责人看得到")
    void toolExitScrubsTheEmbeddedSnapshotForTheUnauthorizedCallerOnly() throws Exception {
        assertThat(recipeJson()).contains(SAMPLE);   // 阳性: 夹具里确实有样本值, 且在快照字符串里

        String locked = viaToolExit(QUALITY_MANAGER);
        assertThat(locked).doesNotContain(SAMPLE);
        // 快照仍在、仍是可解析的 JSON (页面画图要用), 节点和物料名保留
        String snapshot = json.readTree(locked).at("/data/workflowNodesSnapshotJson").asText();
        assertThat(json.readTree(snapshot).isArray()).isTrue();
        assertThat(snapshot).contains("PACK", "PRIMARY_CONTAINER", "processSecret");

        String owner = viaToolExit(OWNER);
        String ownerSnapshot = json.readTree(owner).at("/data/workflowNodesSnapshotJson").asText();
        assertThat(ownerSnapshot).contains(SAMPLE);
        assertThat(json.readTree(owner).at("/data/items/0/naturalQuantity").decimalValue())
                .isEqualByComparingTo(SAMPLE);
    }

    Object viaHttpExit(long userId) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/mobile/" + F + "/ai-intents/execute");
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor(userId));
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("factoryId", F));
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE,
                "/api/mobile/{factoryId}/ai-intents/execute");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        // IntentExecuteResponse 里 resultData 是工具 JSON 解析出的 Map (不是实体, 摘要序列化器管不到)
        Map<String, Object> resultData = json.readValue(recipeJson(), new TypeReference<Map<String, Object>>() { });
        Map<String, Object> executeResponse = new LinkedHashMap<>();
        executeResponse.put("intentCode", "BOM_RECIPE_QUERY");
        executeResponse.put("status", "SUCCESS");
        executeResponse.put("resultData", resultData);
        ProcessSecretResponseAdvice advice = new ProcessSecretResponseAdvice(access, recipes,
                mock(ProductionPlanRepository.class), scrubber, json);
        Object out = advice.beforeBodyWrite(ApiResponse.success(executeResponse), null, MediaType.APPLICATION_JSON,
                MappingJackson2HttpMessageConverter.class, new ServletServerHttpRequest(request), null);
        return out;
    }

    @Test
    @DisplayName("HTTP 出口 POST /ai-intents/execute: 无授权时整个响应体找不到样本值; 负责人看得到")
    void httpExitScrubsTheEmbeddedSnapshotForTheUnauthorizedCallerOnly() throws Exception {
        String locked = json.writeValueAsString(viaHttpExit(QUALITY_MANAGER));
        assertThat(locked).doesNotContain(SAMPLE);
        assertThat(locked).contains("workflowNodesSnapshotJson", "PACK");

        String owner = json.writeValueAsString(viaHttpExit(OWNER));
        assertThat(owner).contains(SAMPLE);
    }
}
