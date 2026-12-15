package com.cretas.aims.service.execution;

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
import com.cretas.aims.ai.tool.impl.production.ProductionBatchCountTool;
import com.cretas.aims.ai.tool.impl.workdesk.IncomeStatementQueryTool;
import com.cretas.aims.ai.tool.impl.workdesk.PriceHistoryQueryTool;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.repository.FactoryEntityDirectoryRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.intent.FlywheelMasterDataRepository;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.entity.FactoryEntityResolver;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 读工具新路径第二批 (P2-BATCH2-1211) 的「选」: 第二批清单、按人可见、判别参数 (批次个数 / 产量, 单一原料 / 涨幅排名)、
 * 身份参数不认模型填的、原料落到本厂主数据。
 *
 * <p>真的: {@link ReadToolPath} / {@link ReadToolPathCatalog} / {@link ReadToolPathPriceHistory}、三个工具类、读权限闸、
 * 中央 RBAC、意图权限门、平台默认权限矩阵 (无工厂覆盖)、本厂主数据解析器。桩: 模型客户端、用户表、意图配置、主数据目录。
 * 两个真实入口上的行为见 {@code ReadToolPathBatch2EntryContractTest}。
 */
@DisplayName("读工具新路径第二批: 清单 / 按人可见 / 判别参数 / 身份参数 / 原料落到本厂主数据")
class ReadToolPathBatch2ContractTest {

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
    private final List<List<Tool>> offeredToModel = new ArrayList<>();

    ReadToolPathBatch2ContractTest() {
        user.setId(USER);
        user.setFactoryId(FACTORY);
        user.setIsActive(true);
        user.setRoleCode("procurement_manager");
        when(users.findById(anyLong())).thenAnswer(inv -> Long.valueOf(USER).equals(inv.getArgument(0))
                ? Optional.of(user) : Optional.empty());
        for (ToolExecutor tool : List.<ToolExecutor>of(
                new ProductionBatchCountTool(mock(ProductionBatchRepository.class), mock(FactoryModuleAccess.class), CLOCK),
                new PriceHistoryQueryTool(), new IncomeStatementQueryTool())) {
            tools.put(tool.getToolName(), tool);
        }
        when(registry.getExecutor(anyString())).thenAnswer(inv -> Optional.ofNullable(tools.get((String) inv.getArgument(0))));
        ReadToolPathCatalog.OFFERED.forEach((toolName, intentCode) ->
                when(intents.getIntentByCode(FACTORY, intentCode)).thenReturn(Optional.of(intent(intentCode, toolName))));
    }

    private static AIIntentConfig intent(String code, String toolName) {
        AIIntentConfig config = AIIntentConfig.builder().intentCode(code).intentName(code).intentCategory("QUERY")
                .businessType("FACTORY").sensitivityLevel("LOW").toolName(toolName).build();
        config.setIsActive(true);
        return config;
    }

    private ReadToolPath path() {
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ToolRbacGuard guard = new ToolRbacGuard();
        ReflectionTestUtils.setField(guard, "userRepository", users);
        ReflectionTestUtils.setField(guard, "permissionService", permissions);
        ToolRbacEnforcer enforcer = new ToolRbacEnforcer();
        ReflectionTestUtils.setField(enforcer, "rbacGuard", guard);
        IntentPermissionGate intentGate = new IntentPermissionGate();
        ReflectionTestUtils.setField(intentGate, "rbacGuard", guard);
        ToolReadPermissionGate gate = new ToolReadPermissionGate(null, null, users, permissions, null, null, null);
        ReadToolPath path = new ReadToolPath(new ReadToolPathSwitch("on", "chat", 8000L, ""), registry, gate,
                enforcer, new WriteGuardService(), intentGate, intents, llm, LlmEgressGuard.standalone(), mapper);
        path.setClock(CLOCK);
        return path;
    }

    private void modelAnswers(ChatCompletionResponse response) {
        org.mockito.Mockito.reset(llm);
        when(llm.chatCompletionWithTools(anyList(), anyList(), any(), any(), any())).thenAnswer(inv -> {
            offeredToModel.add(new ArrayList<>(inv.<List<Tool>>getArgument(1)));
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

    private ReadToolPath.Decision decide(String input) {
        return path().decide(FACTORY, USER, user.getRoleCode(), "stream", input, List.of());
    }

    // ------------------------------------------------------------------ 清单

    @Test
    @DisplayName("第二批清单: 只读、有工具级读权限声明、带敏感字段声明 (钉成事实)、执行前核对条件、绑定意图在平台目录里指向同一个工具; 首批不变")
    void secondBatchIsDeclaredReadOnlyConditionCheckedAndBoundToItsCatalogIntent() throws Exception {
        assertThat(ReadToolPathCatalog.SECOND_BATCH.keySet())
                .containsExactly("price_history_query", "income_statement_query");
        assertThat(ReadToolPathCatalog.FIRST_BATCH.keySet()).as("首批不变").containsExactly("production_batch_count",
                "material_batch_query", "material_low_stock_alert", "quality_stats_query", "customer_search");
        List<String> offered = new ArrayList<>(ReadToolPathCatalog.FIRST_BATCH.keySet());
        offered.addAll(ReadToolPathCatalog.SECOND_BATCH.keySet());
        offered.add("inventory_inbound_summary");
        assertThat(ReadToolPathCatalog.OFFERED.keySet()).containsExactlyElementsOf(offered);
        assertThat(ReadToolPathCatalog.CONDITION_CHECKED)
                .containsExactlyInAnyOrder("price_history_query", "income_statement_query", "inventory_inbound_summary");

        JsonNode catalog;
        try (var in = getClass().getResourceAsStream("/ai/factory-intent-catalog.json")) {
            assertThat(in).as("平台意图目录在 classpath 上").isNotNull();
            catalog = mapper.readTree(in).path("canonical_intents");
        }
        assertThat(catalog.size()).as("阳性对照: 目录读到了").isGreaterThan(100);
        WriteGuardService writeGuard = new WriteGuardService();
        Map<String, Set<String>> expectedFields = Map.of(
                "price_history_query", Set.of("UNIT_PRICE"), "income_statement_query", Set.of("AMOUNT", "COST"));
        for (Map.Entry<String, String> entry : ReadToolPathCatalog.SECOND_BATCH.entrySet()) {
            ToolExecutor tool = tools.get(entry.getKey());
            assertThat(tool).as(entry.getKey()).isNotNull();
            assertThat(tool.getAccessMode()).as(entry.getKey()).isEqualTo(ToolExecutor.AccessMode.READ);
            assertThat(writeGuard.isWriteTool(tool)).as(entry.getKey()).isFalse();
            assertThat(ToolReadPermissionRegistry.resolve(tool)).as(entry.getKey() + " 有读权限声明").isPresent()
                    .get().satisfies(d -> assertThat(d.toolPermissions()).as(entry.getKey()).isNotEmpty());
            assertThat(ToolReadPermissionGate.declaredFieldClasses(tool)).as(entry.getKey() + " 的敏感字段声明")
                    .isEqualTo(expectedFields.get(entry.getKey()));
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
        // 没进清单的金额类读工具照旧不走新路径
        assertThat(ReadToolPathCatalog.contains("balance_sheet_query")).isFalse();
        assertThat(ReadToolPathCatalog.contains("purchase_order_list")).isFalse();
        assertThat(ReadToolPathCatalog.contains("report_finance")).isFalse();
    }

    @Test
    @DisplayName("判别参数只在选工具时给模型看: 不在工具自己的 schema 里 (旧管线的抽参不变), 不与工具参数重名, 不是身份参数")
    void discriminatorsAreOfferedToTheModelOnlyAndNeverCollideWithToolParameters() {
        tools.put("inventory_inbound_summary", new com.cretas.aims.ai.tool.impl.material.InventoryInboundSummaryTool(
                mock(com.cretas.aims.service.inventory.InventoryInboundSummaryService.class), CLOCK));
        assertThat(ReadToolPathCatalog.DISCRIMINATORS.keySet())
                .containsExactlyInAnyOrder("production_batch_count", "price_history_query", "inventory_inbound_summary");
        ReadToolPathCatalog.DISCRIMINATORS.forEach((toolName, discriminator) -> {
            assertThat(ReadToolPathCatalog.contains(toolName)).as(toolName).isTrue();
            Map<String, Object> own = tools.get(toolName).getParametersSchema();
            assertThat(ReadTurnParameters.properties(own).containsKey(discriminator.name()))
                    .as(toolName + " 自己的 schema 没有 " + discriminator.name()).isFalse();
            assertThat(ReadToolPath.isIdentityKey(discriminator.name())).isFalse();
            assertThat(discriminator.values()).containsAll(discriminator.executable());
            Map<String, Object> offered = ReadToolPath.offeredSchema(toolName, own);
            assertThat(((Map<?, ?>) offered.get("properties")).get(discriminator.name()))
                    .as("给模型的 schema 里有").isEqualTo(discriminator.definition());
            assertThat(offered.get("required") instanceof List<?> required && required.contains(discriminator.name()))
                    .as(toolName + " 判别参数是否必填").isEqualTo(discriminator.required());
        });
        assertThat(ReadToolPathCatalog.DISCRIMINATORS.get("price_history_query").required()).isTrue();
        assertThat(ReadToolPathCatalog.DISCRIMINATORS.get("production_batch_count").required())
                .as("M2: measure 必填, 没填 = 没判出 = 回落").isTrue();
        assertThat(ReadToolPathCatalog.DISCRIMINATORS.get("production_batch_count").executable())
                .containsExactly(ReadToolPathCatalog.MEASURE_BATCH_COUNT);
        assertThat(ReadToolPath.offeredSchema("income_statement_query", tools.get("income_statement_query")
                .getParametersSchema())).as("没有判别参数的工具 schema 不变")
                .isEqualTo(ReadToolPath.modelSchema(tools.get("income_statement_query").getParametersSchema()));
    }

    // ------------------------------------------------------------------ 按人可见 (平台默认矩阵)

    @ParameterizedTest(name = "{0} 看得到第二批里的 [{1}]")
    @CsvSource(delimiter = '|', value = {
            "procurement_manager|income_statement_query,price_history_query",
            "finance_manager|income_statement_query,price_history_query",
            "sales_manager|"})
    @DisplayName("第二批工具只给有对应模块读权限的人看 (采购读 / 财务读); 金额能不能看在执行时由工具自己的现有判定决定")
    void secondBatchToolsAreOfferedByModuleReadPermission(String role, String expected) {
        user.setRoleCode(role);
        modelAnswers(call(ReadToolPath.HAND_OFF, "{}"));
        Set<String> expectedTools = expected == null || expected.isBlank()
                ? Set.of() : new TreeSet<>(List.of(expected.split(",")));

        ReadToolPath.Decision decision = decide("牛前腱最近3个月的采购价是多少");

        assertThat(decision.selected()).isFalse();
        Set<String> offeredSecondBatch = new TreeSet<>();
        offeredToModel.forEach(offer -> offer.forEach(tool -> {
            if (ReadToolPathCatalog.SECOND_BATCH.containsKey(tool.getFunction().getName())) {
                offeredSecondBatch.add(tool.getFunction().getName());
            }
        }));
        assertThat(offeredSecondBatch).isEqualTo(expectedTools);
        if (!expectedTools.isEmpty()) {
            assertThat(offeredToModel).as("阳性对照: 模型被问了 1 次").hasSize(1);
        }
    }

    @Test
    @DisplayName("执行前复核: 采购价历史对没有采购读的人 / 别的工厂拒绝; 采购经理放行")
    void preExecutionRecheckCoversSecondBatch() {
        ReadToolPath path = path();
        ToolExecutor priceHistory = tools.get("price_history_query");
        assertThat(path.denyBeforeExecute(priceHistory, FACTORY, USER, "procurement_manager", "stream"))
                .as("阳性对照").isEmpty();
        assertThat(path.denyBeforeExecute(priceHistory, "F999", USER, "procurement_manager", "stream"))
                .as("别的工厂").isPresent();
        user.setRoleCode("sales_manager");
        assertThat(path().denyBeforeExecute(priceHistory, FACTORY, USER, "sales_manager", "stream"))
                .contains("MISSING_PERMISSION");
        assertThat(path().denyBeforeExecute(tools.get("income_statement_query"), FACTORY, USER, "sales_manager",
                "stream")).contains("MISSING_PERMISSION");
    }

    // ------------------------------------------------------------------ 判别参数 / 参数校验

    @ParameterizedTest(name = "{0} {1} → {2}")
    @CsvSource(delimiter = '|', value = {
            "production_batch_count|{\"period\":\"today\",\"measure\":\"output_quantity\"}|OUTSIDE_TOOL_SCOPE",
            "production_batch_count|{\"period\":\"today\",\"measure\":\"tonnes\"}|BAD_ENUM",
            "production_batch_count|{\"period\":\"today\",\"measure\":7}|BAD_ENUM",
            "production_batch_count|{\"period\":\"today\",\"dateField\":\"shipped\"}|BAD_ENUM",
            "price_history_query|{\"materialTypeId\":\"牛前腱\"}|MISSING_REQUIRED",
            "price_history_query|{\"queryMode\":\"\",\"materialTypeId\":\"牛前腱\"}|MISSING_REQUIRED",
            "price_history_query|{\"queryMode\":\"supplier_compare\",\"materialTypeId\":\"牛前腱\"}|BAD_ENUM",
            "price_history_query|{\"queryMode\":\"material_history\",\"materialTypeId\":\"猪里脊\"}|UNGROUNDED_ARGUMENT",
            "price_history_query|{\"queryMode\":\"material_history\",\"materialTypeId\":\"牛前腱\",\"factoryId\":\"F999\"}|UNKNOWN_ARGUMENT",
            "price_history_query|{\"queryMode\":\"material_history\",\"materialTypeId\":\"牛前腱\",\"supplierName\":\"永辉\"}|UNKNOWN_ARGUMENT",
            "income_statement_query|{\"startYear\":2026,\"startMonth\":11,\"factoryId\":\"F999\"}|UNKNOWN_ARGUMENT",
            "income_statement_query|{\"startYear\":2026,\"startMonth\":11,\"workshop\":\"冻品车间\"}|UNKNOWN_ARGUMENT"})
    @DisplayName("回落: 问的是产量不是批次个数 / 判别值不认识 / 没填判别值 / 原料不是用户说的 / 模型填了工厂或工具没有的条件")
    void invalidSecondBatchSelectionsFallBack(String toolName, String arguments, String reason) {
        user.setRoleCode(toolName.startsWith("production") ? "production_manager" : "procurement_manager");
        modelAnswers(call(toolName, arguments));
        ReadToolPath.Decision decision = decide("永辉的牛前腱今天产了多少公斤, 冻品车间 2026 年 11 月");
        assertThat(decision.selected()).as(toolName + " " + arguments).isFalse();
        assertThat(decision.reason().name()).isEqualTo(reason);
        assertThat(decision.arguments()).isEmpty();
    }

    @Test
    @DisplayName("选中: 批次个数的判别值不进执行参数 (口径参数照带); 采购价的判别值随参数带到执行入口; 利润表年月是数字")
    void validSecondBatchSelectionsCarryStructuredArguments() {
        user.setRoleCode("production_manager");
        modelAnswers(call("production_batch_count",
                "{\"period\":\"today\",\"dateField\":\"completed\",\"measure\":\"batch_count\"}"));
        ReadToolPath.Decision batches = decide("今天完工了多少个批次");
        assertThat(batches.selected()).isTrue();
        assertThat(batches.arguments()).isEqualTo(Map.of("period", "today", "dateField", "completed"));

        modelAnswers(call("production_batch_count", "{\"period\":\"month\"}"));
        ReadToolPath.Decision noMeasure = decide("本月生产了多少批");
        assertThat(noMeasure.selected()).as("没填判别值 = 没判出统计量, 不当批次个数, 回落旧管线").isFalse();
        assertThat(noMeasure.reason()).isEqualTo(ReadToolPath.Reason.MISSING_REQUIRED);
        assertThat(noMeasure.arguments()).isEmpty();
        user.setRoleCode("procurement_manager");

        modelAnswers(call("price_history_query",
                "{\"queryMode\":\"material_history\",\"materialTypeId\":\"牛前腱\",\"monthsBack\":3}"));
        ReadToolPath.Decision price = decide("牛前腱最近3个月的采购价是多少");
        assertThat(price.selected()).isTrue();
        assertThat(price.intent().getIntentCode()).isEqualTo("PRICE_HISTORY_QUERY");
        assertThat(price.arguments()).isEqualTo(Map.of(ReadToolPathCatalog.QUERY_MODE,
                ReadToolPathCatalog.MODE_MATERIAL_HISTORY, "materialTypeId", "牛前腱", "monthsBack", 3L));

        modelAnswers(call("price_history_query", "{\"queryMode\":\"rise_ranking\"}"));
        assertThat(decide("哪些原料涨价最多").arguments())
                .isEqualTo(Map.of(ReadToolPathCatalog.QUERY_MODE, ReadToolPathCatalog.MODE_RISE_RANKING));

        modelAnswers(call("income_statement_query", "{\"startYear\":2026,\"startMonth\":11}"));
        ReadToolPath.Decision income = decide("查2026年11月利润表");
        assertThat(income.selected()).isTrue();
        assertThat(income.intent().getIntentCode()).isEqualTo("INCOME_STATEMENT_QUERY");
        assertThat(income.arguments()).isEqualTo(Map.of("startYear", 2026L, "startMonth", 11L));
    }

    // ------------------------------------------------------------------ 原料落到本厂主数据

    @Test
    @DisplayName("采购价历史的原料: 名称 / 编码唯一 → 换成本厂原料 ID; 没说 → 追问 (排名模式除外); 别厂才有 / 只是相近 / 重名 → 不查, 如实说")
    void materialIsResolvedAgainstTheCallersFactoryOnly() {
        FactoryEntityDirectoryRepository directory = mock(FactoryEntityDirectoryRepository.class);
        when(directory.findMaterialRows(FACTORY)).thenReturn(List.<Object[]>of(
                new Object[]{"RMT-1", "牛前腱", "M001", "肉类", "kg", true},
                new Object[]{"RMT-2", "牛腩", "M002", "肉类", "kg", true},
                new Object[]{"RMT-3", "鸡胸肉", "M003", "禽类", "kg", true},
                new Object[]{"RMT-4", "鸡胸肉", "M004", "禽类", "kg", true}));
        when(directory.findMaterialRows("F999")).thenReturn(List.<Object[]>of(
                new Object[]{"RMT-9", "龙虾", "M009", "水产", "kg", true}));
        FactoryEntityResolver resolver = new FactoryEntityResolver(directory, mock(FlywheelMasterDataRepository.class));
        String history = ReadToolPathCatalog.MODE_MATERIAL_HISTORY;

        Map<String, Object> byName = new HashMap<>(Map.of("materialTypeId", "牛前腱", "monthsBack", 3L));
        assertThat(ReadToolPathPriceHistory.prepare(byName, history, resolver, FACTORY)).isEmpty();
        assertThat(byName).containsEntry("materialTypeId", "RMT-1").containsEntry("monthsBack", 3L);

        Map<String, Object> byCode = new HashMap<>(Map.of("materialTypeId", "M002"));
        assertThat(ReadToolPathPriceHistory.prepare(byCode, history, resolver, FACTORY)).isEmpty();
        assertThat(byCode).containsEntry("materialTypeId", "RMT-2");

        assertThat(ReadToolPathPriceHistory.prepare(new HashMap<>(), history, resolver, FACTORY))
                .contains(ReadToolPathPriceHistory.ASK_MATERIAL);
        assertThat(ReadToolPathPriceHistory.prepare(new HashMap<>(), null, resolver, FACTORY))
                .as("没有判别值也按要原料处理").contains(ReadToolPathPriceHistory.ASK_MATERIAL);
        assertThat(ReadToolPathPriceHistory.prepare(new HashMap<>(), ReadToolPathCatalog.MODE_RISE_RANKING, resolver,
                FACTORY)).as("涨幅排名不需要原料").isEmpty();

        Map<String, Object> rankingWithMaterial = new HashMap<>(Map.of("materialTypeId", "牛前腱"));
        assertThat(ReadToolPathPriceHistory.prepare(rankingWithMaterial, ReadToolPathCatalog.MODE_RISE_RANKING, resolver,
                FACTORY)).as("L6: 排名 + 原料 = 追问, 不悄悄忽略任何一边")
                .contains(ReadToolPathPriceHistory.ASK_MODE_CONFLICT);

        Map<String, Object> elsewhere = new HashMap<>(Map.of("materialTypeId", "龙虾"));
        assertThat(ReadToolPathPriceHistory.prepare(elsewhere, history, resolver, FACTORY)).get().asString()
                .contains("本厂原料里没有找到「龙虾」");
        assertThat(elsewhere).as("没解析出来的值不换").containsEntry("materialTypeId", "龙虾");
        verify(directory, never()).findMaterialRows("F999");

        Map<String, Object> partial = new HashMap<>(Map.of("materialTypeId", "前腱"));
        assertThat(ReadToolPathPriceHistory.prepare(partial, history, resolver, FACTORY)).get().asString()
                .contains("本厂原料里没有「前腱」").contains("牛前腱").contains("未执行查询");
        assertThat(partial).as("相近候选不自动采用").containsEntry("materialTypeId", "前腱");

        Map<String, Object> duplicate = new HashMap<>(Map.of("materialTypeId", "鸡胸肉"));
        assertThat(ReadToolPathPriceHistory.prepare(duplicate, history, resolver, FACTORY)).get().asString()
                .contains("2 种原料都叫「鸡胸肉」");
        assertThat(duplicate).as("重名不取第一个").containsEntry("materialTypeId", "鸡胸肉");

        assertThat(ReadToolPathPriceHistory.prepare(new HashMap<>(Map.of("materialTypeId", "牛前腱")), history, null,
                FACTORY)).as("没有解析器 = 不查").contains(ReadToolPathPriceHistory.RESOLVER_UNAVAILABLE);
        assertThat(ReadToolPathPriceHistory.prepare(new HashMap<>(Map.of("materialTypeId", "牛前腱")), history,
                resolver, null)).as("没有工厂 = 不查").contains(ReadToolPathPriceHistory.RESOLVER_UNAVAILABLE);
    }
}
