package com.cretas.aims.service.execution;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.Tool;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRbacGuard;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionGate;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionRegistry;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.ai.tool.impl.material.MaterialBatchQueryTool;
import com.cretas.aims.ai.tool.impl.material.MaterialLowStockAlertTool;
import com.cretas.aims.ai.tool.impl.production.ProductionBatchCountTool;
import com.cretas.aims.ai.tool.impl.quality.QualityStatsQueryTool;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 读工具新路径 (ARCH-LLM-TOOLS-P2 首批) 的「选」: 开关、首批清单、按人可见、模型选择的校验、失败即关、执行前复核、审计。
 *
 * <p>真的: {@link ReadToolPath} / {@link ReadToolPathSwitch} / {@link ReadToolPathCatalog}、五个首批工具类、
 * 读权限闸 {@link ToolReadPermissionGate}、中央 RBAC、意图权限门、平台默认权限矩阵 {@link PermissionServiceImpl}
 * (无工厂覆盖)。桩: 模型 HTTP 客户端 (回什么由用例定)、用户表、意图配置查询。
 * 两个真实入口上的行为见 {@code ReadToolPathEntryContractTest}。
 */
@DisplayName("读工具新路径: 开关 / 首批清单 / 按人可见 / 模型选择校验 / 失败即关 / 执行前复核 / 审计")
class ReadToolPathContractTest {

    private static final String FACTORY = "F006";
    private static final long USER = 4201L;
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-09T02:00:00Z"), ZoneId.of("Asia/Shanghai"));

    private final User user = new User();
    private final UserRepository users = mock(UserRepository.class);
    private final AIIntentService intents = mock(AIIntentService.class);
    private final PythonLLMClient llm = mock(PythonLLMClient.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final Map<String, ToolExecutor> tools = new LinkedHashMap<>();
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<List<String>> offeredToModel = new ArrayList<>();
    private ToolReadPermissionGate gate;

    ReadToolPathContractTest() {
        user.setId(USER);
        user.setFactoryId(FACTORY);
        user.setIsActive(true);
        user.setRoleCode("production_manager");
        when(users.findById(anyLong())).thenAnswer(inv -> Long.valueOf(USER).equals(inv.getArgument(0))
                ? Optional.of(user) : Optional.empty());
        for (ToolExecutor tool : List.<ToolExecutor>of(
                new ProductionBatchCountTool(mock(ProductionBatchRepository.class), mock(FactoryModuleAccess.class), CLOCK),
                new MaterialBatchQueryTool(), new MaterialLowStockAlertTool(), new QualityStatsQueryTool(),
                new CustomerSearchTool())) {
            tools.put(tool.getToolName(), tool);
        }
        when(registry.getExecutor(anyString())).thenAnswer(inv -> Optional.ofNullable(tools.get((String) inv.getArgument(0))));
        ReadToolPathCatalog.FIRST_BATCH.forEach((toolName, intentCode) ->
                when(intents.getIntentByCode(FACTORY, intentCode)).thenReturn(Optional.of(intent(intentCode, toolName, null))));
    }

    private static AIIntentConfig intent(String code, String toolName, String requiredPermission) {
        AIIntentConfig config = AIIntentConfig.builder().intentCode(code).intentName(code).intentCategory("QUERY")
                .businessType("FACTORY").sensitivityLevel("LOW").requiredPermission(requiredPermission)
                .toolName(toolName).build();
        config.setIsActive(true);
        return config;
    }

    private ReadToolPath path(String property, String configFile) {
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        IntentPermissionGate intentGate = new IntentPermissionGate();
        ReflectionTestUtils.setField(intentGate, "rbacGuard", guard);
        gate = new ToolReadPermissionGate(null, null, users, permissions, null, null, null);
        ReadToolPath path = new ReadToolPath(new ReadToolPathSwitch(property, "chat", 8000L, configFile), registry, gate,
                enforcer, new WriteGuardService(), intentGate, intents, llm, LlmEgressGuard.standalone(), mapper);
        path.setClock(CLOCK);
        return path;
    }

    private void modelAnswers(ChatCompletionResponse response) {
        when(llm.chatCompletionWithTools(anyList(), anyList(), any(), any(), any())).thenAnswer(inv -> {
            List<Tool> offered = inv.getArgument(1);
            offeredToModel.add(offered.stream().map(t -> t.getFunction().getName()).toList());
            return response;
        });
    }

    private static ChatCompletionResponse call(String toolName, String argumentsJson) {
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setToolCalls(List.of(ToolCall.of("call-1", toolName, argumentsJson)));
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        choice.setFinishReason("tool_calls");
        ChatCompletionResponse response = new ChatCompletionResponse();
        response.setModel("model-under-test");
        response.setChoices(List.of(choice));
        return response;
    }

    private long modelCalls() {
        return org.mockito.Mockito.mockingDetails(llm).getInvocations().stream()
                .filter(i -> "chatCompletionWithTools".equals(i.getMethod().getName())).count();
    }

    private ReadToolPath.Decision decide(ReadToolPath path, String input) {
        return path.decide(FACTORY, USER, user.getRoleCode(), "stream", input, List.of());
    }

    @Test
    void inboundPeriodSelectionRequiresPermissionAndExcludesSingleBatchWeighing() {
        var tool = new com.cretas.aims.ai.tool.impl.material.InventoryInboundSummaryTool(
                mock(com.cretas.aims.service.inventory.InventoryInboundSummaryService.class), CLOCK);
        String name = tool.getToolName();
        String code = "INVENTORY_INBOUND_PERIOD_SUMMARY";
        tools.put(name, tool);
        when(intents.getIntentByCode(FACTORY, code)).thenReturn(Optional.of(intent(code, name, null)));
        String question = "12月5日至12月10日成品入库总重量";
        String args = """
                {"measure":"period_total","inboundType":"FINISHED","startDate":"2026-12-05","endDate":"2026-12-10"}
                """;
        modelAnswers(call(name, args));
        user.setRoleCode("sales_manager");
        assertThat(decide(path("on", ""), question).selected()).isFalse();
        assertThat(offeredToModel.get(0)).doesNotContain(name);
        user.setRoleCode("warehouse_worker");
        var selected = decide(path("on", ""), question);
        assertThat(selected.selected()).isTrue();
        assertThat(selected.intent().getIntentCode()).isEqualTo(code);
        assertThat(selected.arguments()).isEqualTo(Map.of("inboundType", "FINISHED",
                "startDate", "2026-12-05", "endDate", "2026-12-10"));
        modelAnswers(call(name, args.replace("FINISHED", "RAW")));
        assertThat(decide(path("on", ""), "同期原料入库").arguments()).containsEntry("inboundType", "RAW");
        modelAnswers(call(name, args.replace("period_total", "batch_weight")));
        assertThat(decide(path("on", ""), "单批称重").selected()).isFalse();
    }

    // ------------------------------------------------------------------ 首批清单

    @Test
    @DisplayName("首批清单: 每个工具都是只读、有读权限声明、没有金额/成本/单价/应收字段声明, 绑定的意图码在平台意图目录里指向同一个工具")
    void firstBatchIsDeclaredReadOnlyAndBoundToItsCatalogIntent() throws Exception {
        assertThat(ReadToolPathCatalog.FIRST_BATCH.keySet()).containsExactly("production_batch_count",
                "material_batch_query", "material_low_stock_alert", "quality_stats_query", "customer_search");
        JsonNode catalog;
        try (var in = getClass().getResourceAsStream("/ai/factory-intent-catalog.json")) {
            assertThat(in).as("平台意图目录在 classpath 上").isNotNull();
            catalog = mapper.readTree(in).path("canonical_intents");
        }
        assertThat(catalog.size()).as("阳性对照: 目录读到了").isGreaterThan(100);
        WriteGuardService writeGuard = new WriteGuardService();
        for (Map.Entry<String, String> entry : ReadToolPathCatalog.FIRST_BATCH.entrySet()) {
            ToolExecutor tool = tools.get(entry.getKey());
            assertThat(tool).as(entry.getKey()).isNotNull();
            assertThat(tool.getAccessMode()).as(entry.getKey()).isEqualTo(ToolExecutor.AccessMode.READ);
            assertThat(writeGuard.isWriteTool(tool)).as(entry.getKey()).isFalse();
            assertThat(ToolReadPermissionRegistry.resolve(tool)).as(entry.getKey() + " 有 B567 声明").isPresent()
                    .get().satisfies(d -> assertThat(d.toolPermissions()).as(entry.getKey()).isNotEmpty());
            assertThat(ToolReadPermissionGate.declaredFieldClasses(tool)).as(entry.getKey() + " 无敏感字段声明").isEmpty();
            String boundTool = null;
            boolean active = false;
            for (JsonNode row : catalog) {
                if (entry.getValue().equals(row.path("intent_code").asText())) {
                    boundTool = row.path("tool_name").asText();
                    active = row.path("is_active").asBoolean();
                }
            }
            assertThat(boundTool).as(entry.getValue()).isEqualTo(entry.getKey());
            assertThat(active).as(entry.getValue() + " 在用").isTrue();
        }
        // 没有声明的读工具进不了首批 (生产看板目前没有读权限声明)
        assertThat(ReadToolPathCatalog.contains("production_progress_dashboard")).isFalse();
        assertThat(ReadToolPathCatalog.contains("report_production")).isFalse();
    }

    // ------------------------------------------------------------------ 开关

    @Test
    @DisplayName("开关默认关: 不问模型; 文件里按工厂 × 入口打开即生效 (热更新), 认不出的值按关")
    void switchDefaultsOffAndIsPerFactoryAndEntry(@TempDir Path dir) throws Exception {
        modelAnswers(call("production_batch_count", "{\"period\":\"today\",\"measure\":\"batch_count\"}"));
        ReadToolPath off = path("off", "");
        assertThat(decide(off, "今天创建了多少生产批次").reason()).isEqualTo(ReadToolPath.Reason.SWITCH_OFF);
        assertThat(new ReadToolPathSwitch(null, null, 0L, null).enabled(FACTORY, "stream")).as("没配 = 关").isFalse();
        assertThat(modelCalls()).as("开关关时一次都不问模型").isZero();

        Path file = dir.resolve("llm-path.json");
        Files.writeString(file, "{\"kb\":{\"default\":\"on\"},\"read_tools\":{\"factories\":"
                + "{\"F006\":{\"default\":\"on\",\"execute\":\"off\"},\"F007\":{\"default\":\"enabled\"}}}}");
        ReadToolPath byFile = path("off", file.toString());
        assertThat(byFile.enabled(FACTORY, "stream")).isTrue();
        assertThat(byFile.enabled(FACTORY, "execute")).as("同厂另一个入口单独关").isFalse();
        assertThat(byFile.enabled("F007", "stream")).as("认不出的值按关").isFalse();
        assertThat(byFile.enabled("F008", "stream")).as("没点名的工厂沿用默认 (关)").isFalse();
        assertThat(decide(byFile, "今天创建了多少生产批次").selected()).as("阳性对照: 打开后真的走到模型并选中").isTrue();
        assertThat(modelCalls()).isEqualTo(1);

        // 回滚: 改文件即关, 不重启
        Files.writeString(file, "{\"read_tools\":{\"default\":\"off\"}}");
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5000));
        assertThat(byFile.enabled(FACTORY, "stream")).isFalse();
        assertThat(decide(byFile, "今天创建了多少生产批次").reason()).isEqualTo(ReadToolPath.Reason.SWITCH_OFF);
        assertThat(modelCalls()).as("关回去后不再问模型").isEqualTo(1);
    }

    @Test
    @DisplayName("模型槽位与超时可配置 (不写死模型): 文件覆盖属性, 调用时把槽位交给 llm_router")
    void slotAndTimeoutAreConfigurable(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("llm-path.json");
        Files.writeString(file, "{\"read_tools\":{\"default\":\"on\",\"slot\":\"decision\",\"timeout_ms\":1234}}");
        ReadToolPathSwitch configured = new ReadToolPathSwitch("off", "chat", 8000L, file.toString());
        assertThat(configured.slot()).isEqualTo("decision");
        assertThat(configured.timeoutMs()).isEqualTo(1234L);
        assertThat(new ReadToolPathSwitch("on", "extraction", 99999999L, "").slot()).isEqualTo("extraction");
        assertThat(new ReadToolPathSwitch("on", "extraction", 99999999L, "").timeoutMs())
                .isEqualTo(ReadToolPathSwitch.MAX_TIMEOUT_MS);

        List<Object> slots = new ArrayList<>();
        when(llm.chatCompletionWithTools(anyList(), anyList(), any(), any(), any())).thenAnswer(inv -> {
            slots.add(inv.getArgument(3));
            slots.add(inv.getArgument(4));
            return call(ReadToolPath.HAND_OFF, "{}");
        });
        decide(path("off", file.toString()), "今天创建了多少生产批次");
        assertThat(slots).containsExactly("decision", ReadToolPath.CALLER);
    }

    // ------------------------------------------------------------------ 按人可见 (五个角色, 平台默认矩阵)

    @ParameterizedTest(name = "{0} 只看得到 [{1}]")
    @CsvSource(delimiter = '|', value = {
            "production_manager|customer_search,material_batch_query,material_low_stock_alert,production_batch_count,quality_stats_query",
            "warehouse_worker|material_batch_query,material_low_stock_alert",
            "sales_manager|customer_search",
            "quality_inspector|production_batch_count,quality_stats_query",
            "hr_admin|"})
    @DisplayName("给模型看的工具 = 调用者有权限的首批读工具 (没有任何可见工具时不问模型)")
    void modelOnlySeesToolsTheCallerMayRead(String role, String expected) {
        user.setRoleCode(role);
        modelAnswers(call(ReadToolPath.HAND_OFF, "{}"));
        Set<String> expectedTools = expected == null || expected.isBlank()
                ? Set.of() : new TreeSet<>(List.of(expected.split(",")));

        ReadToolPath.Decision decision = decide(path("on", ""), "今天创建了多少生产批次");

        assertThat(decision.selected()).isFalse();
        if (expectedTools.isEmpty()) {
            assertThat(decision.reason()).isEqualTo(ReadToolPath.Reason.NO_VISIBLE_TOOL);
            assertThat(modelCalls()).as("没有可见工具 → 不问模型").isZero();
            return;
        }
        assertThat(offeredToModel).as("阳性对照: 模型被问了 1 次").hasSize(1);
        List<String> offered = new ArrayList<>(offeredToModel.get(0));
        assertThat(offered).as("转交函数总在").contains(ReadToolPath.HAND_OFF);
        offered.remove(ReadToolPath.HAND_OFF);
        assertThat(new TreeSet<>(offered)).isEqualTo(expectedTools);
    }

    @Test
    @DisplayName("模型选了没给它看的工具 (销售选原料批次) → 回落; 同一句换成有权限的仓管 → 选中")
    void toolNotOfferedToThisCallerFallsBack() {
        modelAnswers(call("material_batch_query", "{\"queryScope\":\"ALL\"}"));
        user.setRoleCode("sales_manager");
        ReadToolPath.Decision denied = decide(path("on", ""), "查全部原料批次");
        assertThat(denied.selected()).isFalse();
        assertThat(denied.reason()).isEqualTo(ReadToolPath.Reason.TOOL_NOT_OFFERED);

        user.setRoleCode("warehouse_worker");
        ReadToolPath.Decision allowed = decide(path("on", ""), "查全部原料批次");
        assertThat(allowed.selected()).as("阳性对照").isTrue();
        assertThat(allowed.tool().getToolName()).isEqualTo("material_batch_query");
        assertThat(allowed.intent().getIntentCode()).isEqualTo("MATERIAL_BATCH_QUERY");
    }

    @Test
    @DisplayName("绑定意图不在用 / 绑到别的工具 / 意图权限不满足 → 该工具不给模型看")
    void toolWithoutAUsableBoundIntentIsNotOffered() {
        modelAnswers(call(ReadToolPath.HAND_OFF, "{}"));
        when(intents.getIntentByCode(FACTORY, "QUALITY_STATS")).thenReturn(Optional.empty());
        when(intents.getIntentByCode(FACTORY, "CUSTOMER_SEARCH"))
                .thenReturn(Optional.of(intent("CUSTOMER_SEARCH", "customer_list", null)));
        when(intents.getIntentByCode(FACTORY, "MATERIAL_LOW_STOCK_ALERT")).thenReturn(Optional.of(
                intent("MATERIAL_LOW_STOCK_ALERT", "material_low_stock_alert", "finance:read_write")));

        decide(path("on", ""), "今天创建了多少生产批次");

        assertThat(offeredToModel).hasSize(1);
        assertThat(offeredToModel.get(0)).containsExactlyInAnyOrder("production_batch_count", "material_batch_query",
                ReadToolPath.HAND_OFF);
    }

    // ------------------------------------------------------------------ 失败即关

    @Test
    @DisplayName("失败即关三态: 模型抛异常 / 超时 / 返回错误 → 回落旧管线 (不回答、不报错)")
    void modelExceptionTimeoutAndErrorResponseAllFallBack(@TempDir Path dir) throws Exception {
        when(llm.chatCompletionWithTools(anyList(), anyList(), any(), any(), any()))
                .thenThrow(new IllegalStateException("connection refused"));
        ReadToolPath.Decision thrown = decide(path("on", ""), "今天创建了多少生产批次");
        assertThat(thrown.selected()).isFalse();
        assertThat(thrown.reason()).isEqualTo(ReadToolPath.Reason.MODEL_ERROR);

        Path file = dir.resolve("llm-path.json");
        Files.writeString(file, "{\"read_tools\":{\"default\":\"on\",\"timeout_ms\":200}}");
        org.mockito.Mockito.reset(llm);
        when(llm.chatCompletionWithTools(anyList(), anyList(), any(), any(), any())).thenAnswer(inv -> {
            Thread.sleep(3000);
            return call("production_batch_count", "{\"period\":\"today\",\"measure\":\"batch_count\"}");
        });
        long started = System.currentTimeMillis();
        ReadToolPath.Decision slow = decide(path("off", file.toString()), "今天创建了多少生产批次");
        assertThat(slow.selected()).isFalse();
        assertThat(slow.reason()).isEqualTo(ReadToolPath.Reason.MODEL_TIMEOUT);
        assertThat(System.currentTimeMillis() - started).as("按配置的 200ms 超时返回, 没等模型").isLessThan(2500L);

        org.mockito.Mockito.reset(llm);
        ChatCompletionResponse error = new ChatCompletionResponse();
        ChatCompletionResponse.Error detail = new ChatCompletionResponse.Error();
        detail.setMessage("503 all models exhausted");
        error.setError(detail);
        modelAnswers(error);
        ReadToolPath.Decision failed = decide(path("on", ""), "今天创建了多少生产批次");
        assertThat(failed.selected()).isFalse();
        assertThat(failed.reason()).isEqualTo(ReadToolPath.Reason.MODEL_ERROR);

        // 阳性对照: 同一句、同一个人, 模型正常回答时是选中的
        org.mockito.Mockito.reset(llm);
        modelAnswers(call("production_batch_count", "{\"period\":\"today\",\"measure\":\"batch_count\"}"));
        assertThat(decide(path("on", ""), "今天创建了多少生产批次").selected()).isTrue();
    }

    @ParameterizedTest(name = "{0} → {2}")
    @CsvSource(delimiter = '|', value = {
            "not_a_listed_query|{}|HANDED_OFF",
            "order_create|{\"customerName\":\"张三\"}|TOOL_NOT_OFFERED",
            "production_progress_dashboard|{}|TOOL_NOT_OFFERED",
            "production_batch_count|not-json|BAD_ARGUMENTS",
            "production_batch_count|[1,2]|BAD_ARGUMENTS",
            "production_batch_count|{\"period\":\"fortnight\"}|BAD_ENUM",
            "production_batch_count|{\"productName\":\"牛前腱\"}|UNKNOWN_ARGUMENT",
            "production_batch_count|{\"startDate\":\"上周一\",\"endDate\":\"2026-12-09\"}|BAD_DATE",
            "production_batch_count|{\"startDate\":{\"gte\":\"2026-12-01\"}}|BAD_ARGUMENTS",
            "material_batch_query|{\"materialName\":\"猪里脊\"}|UNGROUNDED_ARGUMENT",
            "customer_search|{\"keyword\":\"永辉超市\"}|UNGROUNDED_ARGUMENT"})
    @DisplayName("模型的选择不合规 (转交 / 清单外工具 / 参数不合 schema / 值不是用户说的) → 回落")
    void invalidSelectionsFallBack(String toolName, String arguments, String reason) {
        modelAnswers(call(toolName, arguments));
        ReadToolPath.Decision decision = decide(path("on", ""), "查一下牛前腱的原料批次");
        assertThat(decision.selected()).as(toolName + " " + arguments).isFalse();
        assertThat(decision.reason().name()).isEqualTo(reason);
        assertThat(decision.arguments()).isEmpty();
    }

    @Test
    @DisplayName("编号被模型截短 (用户说 A12, 模型填 A1) 不算用户说过 → 回落; 原样填 A12 → 选中")
    void truncatedIdentifierIsNotWhatTheUserSaid() {
        modelAnswers(call("material_batch_query", "{\"queryScope\":\"FILTERED\",\"batchNumber\":\"A1\"}"));
        ReadToolPath.Decision cut = decide(path("on", ""), "查一下批次A12的原料");
        assertThat(cut.selected()).isFalse();
        assertThat(cut.reason()).isEqualTo(ReadToolPath.Reason.UNGROUNDED_ARGUMENT);

        org.mockito.Mockito.reset(llm);
        modelAnswers(call("material_batch_query", "{\"queryScope\":\"FILTERED\",\"batchNumber\":\"A12\"}"));
        ReadToolPath.Decision whole = decide(path("on", ""), "查一下批次A12的原料");
        assertThat(whole.selected()).as("阳性对照").isTrue();
        assertThat(whole.arguments()).containsEntry("batchNumber", "A12");

        assertThat(ReadToolPath.saidAsWholeToken("批次 mb-2026-12 的库存", "2026-1")).isFalse();
        assertThat(ReadToolPath.saidAsWholeToken("批次 mb-2026-12 的库存", "mb-2026-12")).isTrue();
        assertThat(ReadToolPath.saidAsWholeToken("牛前腱的批次", "牛前")).as("中文名称没有词边界, 仍按原字包含").isTrue();
    }

    @Test
    @DisplayName("身份 / 租户类参数名不给模型看也不认模型填的值; 首批工具的 schema 里现在一个都没有")
    void identityKeysNeverComeFromTheModel() {
        for (String key : List.of("factoryId", "factory_id", "userId", "userRole", "role", "tenantId", "username")) {
            assertThat(ReadToolPath.isIdentityKey(key)).as(key).isTrue();
        }
        assertThat(ReadToolPath.isIdentityKey("materialName")).isFalse();
        Map<String, Object> withIdentity = Map.of("type", "object", "properties",
                Map.of("factoryId", Map.of("type", "string"), "keyword", Map.of("type", "string")));
        assertThat(String.valueOf(((Map<?, ?>) ReadToolPath.modelSchema(withIdentity).get("properties")).keySet()))
                .isEqualTo("[keyword]");
        for (String toolName : ReadToolPathCatalog.FIRST_BATCH.keySet()) {
            Map<?, ?> declared = ReadTurnParameters.properties(tools.get(toolName).getParametersSchema());
            // 逐工具的阳性对照: 低库存预警本来就没有参数 (钉成事实), 其余四个的参数名必须读到了
            assertThat(declared.isEmpty()).as(toolName + " 有没有参数")
                    .isEqualTo("material_low_stock_alert".equals(toolName));
            for (Object key : declared.keySet()) {
                assertThat(ReadToolPath.isIdentityKey(String.valueOf(key))).as(toolName + "." + key).isFalse();
            }
        }
    }

    @Test
    @DisplayName("模型没调用函数 (直接回了一段话) / 一次调了两个函数 → 回落, 模型自己写的答案不给用户")
    void freeTextOrMultipleCallsFallBack() {
        ChatCompletionResponse.Message message = new ChatCompletionResponse.Message();
        message.setContent("今天一共创建了 12 个生产批次。");
        ChatCompletionResponse.Choice choice = new ChatCompletionResponse.Choice();
        choice.setMessage(message);
        ChatCompletionResponse text = new ChatCompletionResponse();
        text.setChoices(List.of(choice));
        modelAnswers(text);
        assertThat(decide(path("on", ""), "今天创建了多少生产批次").reason()).isEqualTo(ReadToolPath.Reason.NO_TOOL_CALL);

        org.mockito.Mockito.reset(llm);
        ChatCompletionResponse two = call("production_batch_count", "{}");
        two.getChoices().get(0).getMessage().setToolCalls(List.of(
                ToolCall.of("a", "production_batch_count", "{}"), ToolCall.of("b", "material_low_stock_alert", "{}")));
        modelAnswers(two);
        assertThat(decide(path("on", ""), "今天创建了多少生产批次").reason())
                .isEqualTo(ReadToolPath.Reason.MULTIPLE_TOOL_CALLS);
    }

    // ------------------------------------------------------------------ 选中: 筛选条件由模型经工具参数填

    @Test
    @DisplayName("选中: 枚举周期 / 日期区间 / 用户原话里的原料名进参数; 分页参数不由模型定; 空值丢掉")
    void validSelectionsCarryModelFilledFilters() {
        modelAnswers(call("production_batch_count", "{\"period\":\"last_week\",\"startDate\":null,\"endDate\":\"\",\"measure\":\"batch_count\"}"));
        ReadToolPath.Decision period = decide(path("on", ""), "上周创建了多少生产批次");
        assertThat(period.selected()).isTrue();
        assertThat(period.intent().getIntentCode()).isEqualTo("PRODUCTION_BATCH_COUNT_QUERY");
        assertThat(period.arguments()).isEqualTo(Map.of("period", "last_week"));

        org.mockito.Mockito.reset(llm);
        modelAnswers(call("production_batch_count", "{\"startDate\":\"2026-12-01\",\"endDate\":\"2026-12-05\",\"measure\":\"batch_count\"}"));
        assertThat(decide(path("on", ""), "十二月一号到五号创建了多少生产批次").arguments())
                .isEqualTo(Map.of("startDate", "2026-12-01", "endDate", "2026-12-05"));

        org.mockito.Mockito.reset(llm);
        modelAnswers(call("material_batch_query",
                "{\"queryScope\":\"FILTERED\",\"materialName\":\"牛前腱\",\"page\":7,\"size\":100}"));
        ReadToolPath.Decision named = decide(path("on", ""), "查一下牛前腱的原料批次");
        assertThat(named.selected()).isTrue();
        assertThat(named.arguments()).isEqualTo(Map.of("queryScope", "FILTERED", "materialName", "牛前腱"));
    }

    @Test
    @DisplayName("给模型的 schema 没有分页参数和 x- 扩展键; 今天的日期在提示里; 用户原话原样作为 user 消息 (模型前没有改写)")
    void modelSeesToolSchemaWithoutPagingAndTheSentenceVerbatim() {
        Map<String, Object> schema = ReadToolPath.modelSchema(tools.get("material_batch_query").getParametersSchema());
        @SuppressWarnings("unchecked")
        Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
        assertThat(properties).containsKeys("queryScope", "materialName", "status", "startDate", "endDate")
                .doesNotContainKeys("page", "size");
        assertThat(schema).doesNotContainKey("x-llm-extract-optional");

        List<String> prompts = new ArrayList<>();
        when(llm.chatCompletionWithTools(anyList(), anyList(), any(), any(), any())).thenAnswer(inv -> {
            List<com.cretas.aims.ai.dto.ChatMessage> messages = inv.getArgument(0);
            messages.forEach(m -> prompts.add(m.getRole() + ":" + m.getContent()));
            return call(ReadToolPath.HAND_OFF, "{}");
        });
        decide(path("on", ""), "查一下牛前腱的原料批次");
        assertThat(prompts).hasSize(2);
        assertThat(prompts.get(0)).startsWith("system:").contains("2026-12-09");
        assertThat(prompts.get(1)).isEqualTo("user:查一下牛前腱的原料批次");
    }

    // ------------------------------------------------------------------ 执行前复核 + 审计

    @Test
    @DisplayName("执行前复核: 选中之后权限没了 / 账号停用 / 清单外工具 → 拒绝; 有权限 → 放行")
    void preExecutionRecheckDeniesWhenPermissionIsGone() {
        ReadToolPath path = path("on", "");
        ToolExecutor batchCount = tools.get("production_batch_count");
        assertThat(path.denyBeforeExecute(batchCount, FACTORY, USER, "production_manager", "stream"))
                .as("阳性对照: 生产经理可以").isEmpty();

        user.setRoleCode("sales_manager");
        assertThat(path.denyBeforeExecute(batchCount, FACTORY, USER, "sales_manager", "stream"))
                .contains("MISSING_PERMISSION");
        user.setRoleCode("production_manager");
        user.setIsActive(false);
        assertThat(path.denyBeforeExecute(batchCount, FACTORY, USER, "production_manager", "stream"))
                .contains("UNKNOWN_ACTOR");
        user.setIsActive(true);
        assertThat(path.denyBeforeExecute(batchCount, "OTHER", USER, "production_manager", "stream"))
                .as("别的工厂").isPresent();

        ToolExecutor outside = mock(ToolExecutor.class);
        when(outside.getToolName()).thenReturn("report_production");
        assertThat(path.denyBeforeExecute(outside, FACTORY, USER, "production_manager", "stream"))
                .contains("NOT_IN_FIRST_BATCH");
        assertThat(path.denyBeforeExecute(null, FACTORY, USER, "production_manager", "stream")).isPresent();
    }

    @Test
    @DisplayName("审计日志: 每次决定一行 AI_READ_TOOL_PATH, 有工厂/入口/角色/结果/原因/工具/参数名/模型/耗时, 没有原话和参数取值")
    void auditLineHasDecisionFieldsButNoUserTextOrValues() throws Exception {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        Logger logger = (Logger) LoggerFactory.getLogger(ReadToolPath.class);
        ch.qos.logback.classic.Level before = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.INFO);
        logger.addAppender(appender);
        try {
            modelAnswers(call("material_batch_query", "{\"queryScope\":\"FILTERED\",\"materialName\":\"牛前腱\"}"));
            decide(path("on", ""), "查一下牛前腱的原料批次");
            org.mockito.Mockito.reset(llm);
            modelAnswers(call(ReadToolPath.HAND_OFF, "{}"));
            decide(path("on", ""), "给牛前腱入库五十公斤");
        } finally {
            logger.setLevel(before);
            logger.detachAppender(appender);
        }
        List<String> lines = appender.list.stream().map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.startsWith(ReadToolPath.AUDIT_EVENT + " ")).toList();
        assertThat(lines).hasSize(2);
        JsonNode selected = mapper.readTree(lines.get(0).substring(ReadToolPath.AUDIT_EVENT.length() + 1));
        assertThat(selected.path("factoryId").asText()).isEqualTo(FACTORY);
        assertThat(selected.path("entry").asText()).isEqualTo("stream");
        assertThat(selected.path("role").asText()).isEqualTo("production_manager");
        assertThat(selected.path("outcome").asText()).isEqualTo("selected");
        assertThat(selected.path("tool").asText()).isEqualTo("material_batch_query");
        assertThat(selected.path("intent").asText()).isEqualTo("MATERIAL_BATCH_QUERY");
        assertThat(mapper.convertValue(selected.path("argKeys"), List.class))
                .containsExactlyInAnyOrder("queryScope", "materialName");
        assertThat(selected.path("widening").isArray()).isTrue();
        assertThat(selected.path("widening")).as("FILTERED 不是放宽").isEmpty();
        assertThat(ReadToolPath.wideningKeys(Map.of("listAll", true, "queryScope", "ALL", "keyword", "永辉",
                "includeDetails", false))).containsExactlyInAnyOrder("listAll", "queryScope");
        assertThat(selected.path("offeredTools").asInt()).isEqualTo(5);
        assertThat(selected.path("slot").asText()).isEqualTo("chat");
        assertThat(selected.path("model").asText()).isEqualTo("model-under-test");
        assertThat(selected.path("queryLen").asInt()).isEqualTo("查一下牛前腱的原料批次".length());
        assertThat(selected.has("elapsedMs")).isTrue();
        JsonNode fallback = mapper.readTree(lines.get(1).substring(ReadToolPath.AUDIT_EVENT.length() + 1));
        assertThat(fallback.path("outcome").asText()).isEqualTo("fallback");
        assertThat(fallback.path("reason").asText()).isEqualTo("HANDED_OFF");
        assertThat(String.join("\n", lines)).as("不记原话和参数取值").doesNotContain("牛前腱").doesNotContain("入库");
    }
}
