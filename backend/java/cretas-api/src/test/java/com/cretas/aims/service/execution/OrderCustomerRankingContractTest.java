package com.cretas.aims.service.execution;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ChatCompletionResponse;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRbacEnforcer;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.impl.crm.OrderListTool;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.security.PriceSensitiveSerializerModifier;
import com.cretas.aims.service.ParameterExtractionLearningService;
import com.cretas.aims.service.calibration.CorrectionAgentService;
import com.cretas.aims.service.calibration.ExternalVerifierService;
import com.cretas.aims.service.calibration.SelfCorrectionService;
import com.cretas.aims.service.calibration.ToolCallRedundancyService;
import com.cretas.aims.service.calibration.ToolResultValidatorService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.ResultFormatterServiceImpl;
import com.cretas.aims.service.inventory.SalesService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 12-15 线上「哪个客户买得最多」: order_list 只有可选参数, 对话入口不让模型填, groupBy 只能靠工具里的整句子串猜,
 * 这句话猜不中 ⇒ 回了一张普通订单列表。另外汇总只看前 100 单、一律按订单数排、没有金额权限的人看到「¥0」。
 *
 * <p>走对话真实使用的 {@link ToolDispatchService#executeWithTool} + 真工具 + 真回复渲染; 权限用真
 * {@link PermissionServiceImpl} 和真 {@link PriceFieldResponseAdvice} (与页面同一个销售金额判定), 模型是桩。
 */
@DisplayName("哪个客户买得最多: 模型填 groupBy, 排名口径跟销售金额权限走, 汇总看整个窗口")
class OrderCustomerRankingContractTest {

    private static final String F = "F006";
    private static final String ASK = "这个月哪个客户买得最多";
    /** sales_manager: 销售读写、财务无 (看得到销售金额, 看不到财务列); warehouse_manager: 销售无。 */
    private static final Map<String, Map<String, String>> L1 = Map.of(
            "sales_manager", Map.of("sales", "rw", "finance", "-"),
            "warehouse_manager", Map.of("sales", "-", "finance", "-"));

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule())
            .registerModule(new SimpleModule("PriceSensitiveModule")
                    .setSerializerModifier(new PriceSensitiveSerializerModifier()));
    private final UserRepository users = mock(UserRepository.class);
    private final Map<String, Long> idOf = new HashMap<>();
    private final SalesService sales = mock(SalesService.class);
    private final DashScopeClient llm = mock(DashScopeClient.class);
    private PriceFieldResponseAdvice advice;
    private ToolDispatchService dispatch;
    private OrderListTool tool;
    private ResultFormatterServiceImpl formatter;

    @BeforeEach
    void setUp() {
        PlatformRolePermissionRepository l1 = mock(PlatformRolePermissionRepository.class);
        FactoryModuleConfigRepository l2 = mock(FactoryModuleConfigRepository.class);
        PermissionServiceImpl permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "platformRepo", l1);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", l2);
        when(l2.findByFactoryIdAndConfigVersion(anyString(), anyInt())).thenReturn(List.of());
        when(l1.findByRoleCodeAndModuleCodeAndDeletedAtIsNull(anyString(), anyString())).thenAnswer(inv -> {
            String level = L1.getOrDefault(inv.getArgument(0), Map.of()).get(inv.getArgument(1));
            if (level == null) return Optional.empty();
            PlatformRolePermission row = new PlatformRolePermission();
            row.setRoleCode(inv.getArgument(0));
            row.setModuleCode(inv.getArgument(1));
            row.setPermissionLevel(level);
            return Optional.of(row);
        });
        long id = 200;
        for (String role : L1.keySet()) {
            User u = new User();
            u.setId(++id);
            u.setFactoryId(F);
            u.setUsername("rank-" + role);
            u.setRoleCode(role);
            u.setIsActive(true);
            when(users.findById(id)).thenReturn(Optional.of(u));
            org.mockito.Mockito.lenient().when(users.findByIdAndFactoryId(id, F)).thenReturn(Optional.of(u));
            idOf.put(role, id);
        }
        advice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(advice, "permissionService", permissions);
        ReflectionTestUtils.setField(advice, "userRepository", users);

        tool = new OrderListTool(sales);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", advice);
        ReflectionTestUtils.setField(tool, "businessRowScope", com.cretas.aims.security.CustomerScopeTestFixture.unrestricted());

        ToolRegistry registry = mock(ToolRegistry.class);
        when(registry.isToolEnabledForFactory(anyString(), anyString())).thenReturn(true);
        dispatch = new ToolDispatchService(registry, mapper, llm,
                mock(ToolCallRedundancyService.class), mock(SelfCorrectionService.class),
                mock(CorrectionAgentService.class), mock(ExternalVerifierService.class),
                mock(ToolResultValidatorService.class), mock(ParameterExtractionLearningService.class));
        ReflectionTestUtils.setField(dispatch, "writeConversationAdmission", mock(WriteConversationAdmission.class));
        ToolRbacEnforcer rbac = mock(ToolRbacEnforcer.class);
        when(rbac.check(any(), anyMap())).thenReturn(ToolRbacEnforcer.Decision.allow());
        ReflectionTestUtils.setField(dispatch, "toolRbacEnforcer", rbac);
        ReflectionTestUtils.setField(dispatch, "writeGuardService", new WriteGuardService());
        ReflectionTestUtils.setField(dispatch, "priceUserRepository", users);
        ReflectionTestUtils.setField(dispatch, "toolPriceAdvice", advice);
        ReflectionTestUtils.setField(dispatch, "pricePermissionService", permissions);

        formatter = new ResultFormatterServiceImpl();
        ReflectionTestUtils.setField(formatter, "priceView", advice);
    }

    @AfterEach
    void clear() {
        PriceSensitiveContext.clear();
    }

    // ------------------------------------------------------------------ 模型填 groupBy

    @Test
    void theModelFillsGroupByAndOnlyGroupBy() throws Exception {
        modelAnswers("{\"groupBy\":\"customer\",\"status\":\"CONFIRMED\",\"size\":5}");
        orders(order("甲", "100"), order("乙", "900"));

        IntentExecuteResponse response = ask("sales_manager", ASK);

        assertThat(asMap(response.getResultData())).containsEntry("groupBy", "customer");
        // 发给模型的 schema 只有 groupBy; 模型顺手回的状态 / 页大小不收 (状态仍只认用户原话)
        ArgumentCaptor<List<com.cretas.aims.ai.dto.Tool>> sent = ArgumentCaptor.forClass(List.class);
        verify(llm).chatWithTools(anyString(), anyString(), sent.capture());
        String schema = mapper.writeValueAsString(sent.getValue());
        assertThat(schema).contains("groupBy").doesNotContain("startDate", "endDate", "\"status\"", "\"page\"", "\"size\"");
        verify(sales, atLeastOnce()).getSalesOrdersFiltered(eq(F), isNull(), any(), any(), eq(1), eq(100));
    }

    @Test
    void whenTheModelFillsNothingItStaysAPlainList() throws Exception {
        modelAnswers("{}");
        orders(order("甲", "100"), order("乙", "900"));

        IntentExecuteResponse response = ask("sales_manager", ASK);

        assertThat(asMap(response.getResultData())).doesNotContainKeys("customerSummary", "groupBy", "rankBy");
    }

    // ------------------------------------------------------------------ 排名口径跟销售金额权限走

    @Test
    void withSalesAmountPermissionItRanksByAmountAndShowsAmounts() throws Exception {
        modelAnswers("{\"groupBy\":\"customer\"}");
        // 乙只有 1 单但金额最大; 甲 3 单
        orders(order("甲", "100"), order("甲", "100"), order("甲", "100"), order("乙", "5000"), order("丙", "50"));

        String reply = reply("sales_manager", ASK);

        assertThat(reply).contains("按销售金额从高到低").contains("| 乙 | 1 | ¥5,000")
                .contains("| 甲 | 3 | ¥300").contains("买得最多的是 乙（¥5,000").contains("合计 ¥5,350")
                .doesNotContain("无销售金额权限");
        assertThat(reply.indexOf("| 乙 |")).isLessThan(reply.indexOf("| 甲 |"));
        assertThat(reply.indexOf("| 甲 |")).isLessThan(reply.indexOf("| 丙 |"));
    }

    @Test
    void withoutSalesAmountPermissionItRanksByOrderCountAndNoAmountLeaks() throws Exception {
        modelAnswers("{\"groupBy\":\"customer\"}");
        // 甲、丙同为 2 单, 甲金额远大于丙: 同单数只能按客户名排 (丙 在 甲 前), 不能让金额决定先后
        orders(order("甲", "4000"), order("甲", "4000"), order("丙", "1"), order("丙", "1"), order("乙", "9999"));

        IntentExecuteResponse response = ask("warehouse_manager", ASK);
        String reply = render(response, "warehouse_manager");

        assertThat(reply).contains("按订单数排名（无销售金额权限）").contains("| 丙 | 2 |").contains("| 甲 | 2 |")
                .contains("下单最多的是 丙（2 单）").doesNotContain("¥", "4000", "4,000", "8,000", "9999", "9,999", "合计");
        assertThat(reply.indexOf("| 丙 |")).isLessThan(reply.indexOf("| 甲 |"));
        assertThat(reply.indexOf("| 甲 |")).isLessThan(reply.indexOf("| 乙 |"));
        // 结果数据里也没有客户金额 (不只是文字不写)
        assertThat(mapper.writeValueAsString(asMap(response.getResultData()).get("customerSummary")))
                .doesNotContain(OrderListTool.CUSTOMER_AMOUNT, "totalAmount", "8000", "9999");
        assertThat(asMap(response.getResultData())).containsEntry("rankBy", OrderListTool.RANK_BY_COUNT);
    }

    @Test
    void withoutSalesAmountPermissionTheOrderRowsInTheSameResultCarryNoAmountsEither() throws Exception {
        modelAnswers("{\"groupBy\":\"customer\"}");
        orders(order("甲", "4000"), order("乙", "9999"));

        IntentExecuteResponse response = ask("warehouse_manager", ASK);

        // 这个人看得到的那一份 (回复文字和下发数据都从它来): 订单行上也没有金额, 不只是客户汇总没有
        Object view;
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get("warehouse_manager"), F, "warehouse_manager");
        try (var identity = AuthenticatedActor.trustedAsyncScope(actor);
             var userId = com.cretas.aims.utils.SecurityUtils.trustedUserIdScope(actor.id())) {
            view = advice.maskedViewFor(response.getResultData(), actor.id());
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) asMap(view).get("orders");
        assertThat(rows).hasSize(2).allSatisfy(row -> {
            assertThat(row.get("totalAmount")).isNull();
            assertThat(row.get("discountAmount")).isNull();
            assertThat(row.get("taxAmount")).isNull();
        });
        assertThat(mapper.writeValueAsString(view)).doesNotContain("4000", "9999", OrderListTool.CUSTOMER_AMOUNT);
    }

    // ------------------------------------------------------------------ 数据范围

    @Test
    void aCallerLimitedToTheirOwnRecordsRanksOnlyOrdersInTheirScope() throws Exception {
        modelAnswers("{\"groupBy\":\"customer\"}");
        long me = idOf.get("sales_manager");
        var scope = mock(com.cretas.aims.security.BusinessRowScope.class);
        when(scope.recordAccessForExecution(anyString(), any(), any()))
                .thenReturn(new com.cretas.aims.security.BusinessRowScope.RecordAccess(List.of(me), "sales_manager", true));
        ReflectionTestUtils.setField(tool, "businessRowScope", scope);
        // 不按人收窄的查询里有别人的客户 (乙, 金额最大); 按人收窄的查询只有自己的 150 单 (甲)
        orders(order("乙", "99999"));
        List<SalesOrder> mine = new ArrayList<>();
        for (int i = 0; i < 150; i++) mine.add(order("甲", "10"));
        when(sales.getSalesOrdersInExecutionScope(eq(F), any(), any(), any(), anyInt(), anyInt(), eq(me), eq("sales_manager")))
                .thenAnswer(call -> {
                    int page = call.getArgument(4);
                    int size = call.getArgument(5);
                    int from = Math.min(mine.size(), (page - 1) * size);
                    return PageResponse.of(mine.subList(from, Math.min(mine.size(), from + size)), page, size, (long) mine.size());
                });

        IntentExecuteResponse response = ask("sales_manager", ASK);
        String reply = render(response, "sales_manager");

        assertThat(reply).contains("| 甲 | 150 | ¥1,500").contains("共 1 位客户、150 单").doesNotContain("乙", "99,999", "99999");
        // 每一页 (含第 2 页) 都走按人收窄的查询; 客户数据范围的门也过了一遍
        verify(sales).getSalesOrdersInExecutionScope(eq(F), isNull(), any(), any(), eq(2), eq(100), eq(me), eq("sales_manager"));
        verify(sales, org.mockito.Mockito.never()).getSalesOrdersFiltered(anyString(), any(), any(), any(), anyInt(), anyInt());
        verify(sales, org.mockito.Mockito.never()).getSalesOrders(anyString(), anyInt(), anyInt());
        verify(scope).requireActiveCustomerScopeForExecution(F, me, "sales_manager");
    }

    // ------------------------------------------------------------------ 汇总看整个窗口

    @Test
    void moreThanAHundredOrdersAreAllCounted() throws Exception {
        modelAnswers("{\"groupBy\":\"customer\"}");
        List<SalesOrder> all = new ArrayList<>();
        for (int i = 0; i < 120; i++) all.add(order("甲", "10"));
        // 丁的订单全在第 2、3 页 (按创建时间更早), 金额最大
        for (int i = 0; i < 110; i++) all.add(order("丁", "100"));
        orders(all.toArray(new SalesOrder[0]));

        IntentExecuteResponse response = ask("sales_manager", ASK);
        String reply = render(response, "sales_manager");

        assertThat(reply).contains("| 丁 | 110 | ¥11,000").contains("| 甲 | 120 | ¥1,200")
                .contains("共 2 位客户、230 单").contains("买得最多的是 丁").doesNotContain("只汇总了");
        assertThat(asMap(response.getResultData())).doesNotContainKey("summaryTruncated");
        verify(sales).getSalesOrdersFiltered(eq(F), isNull(), any(), any(), eq(3), eq(100));
    }

    @Test
    void beyondTheReadLimitTheReplySaysHowManyOrdersItCovers() throws Exception {
        modelAnswers("{\"groupBy\":\"customer\"}");
        int limit = OrderListTool.SUMMARY_PAGE_SIZE * OrderListTool.SUMMARY_MAX_PAGES;
        List<SalesOrder> all = new ArrayList<>();
        for (int i = 0; i < limit + 300; i++) all.add(order("甲", "1"));
        orders(all.toArray(new SalesOrder[0]));

        String reply = reply("sales_manager", ASK);

        assertThat(reply).contains("只汇总了最近的 " + limit + " 单（这段时间共 " + (limit + 300) + " 单）").contains("排名可能不完整");
    }

    // ------------------------------------------------------------------ helpers

    private void modelAnswers(String arguments) {
        ChatCompletionResponse response = mock(ChatCompletionResponse.class);
        when(llm.chatWithTools(anyString(), anyString(), anyList())).thenReturn(response);
        when(llm.hasToolCalls(response)).thenReturn(true);
        when(llm.getFirstToolCall(response)).thenReturn(ToolCall.of("test", "extract_parameters", arguments));
    }

    private void orders(SalesOrder... rows) {
        List<SalesOrder> all = List.of(rows);
        when(sales.getSalesOrdersFiltered(eq(F), any(), any(), any(), anyInt(), anyInt())).thenAnswer(call -> {
            int page = call.getArgument(4);
            int size = call.getArgument(5);
            int from = Math.min(all.size(), (page - 1) * size);
            return PageResponse.of(all.subList(from, Math.min(all.size(), from + size)), page, size, (long) all.size());
        });
    }

    private int sequence;

    private SalesOrder order(String customer, String amount) {
        SalesOrder o = new SalesOrder();
        o.setId("id-" + (++sequence));
        o.setOrderNumber("SO-" + sequence);
        o.setCustomerName(customer);
        o.setOrderDate(LocalDate.now());
        o.setTotalAmount(new BigDecimal(amount));
        return o;
    }

    private String reply(String role, String sentence) throws Exception {
        return render(ask(role, sentence), role);
    }

    private IntentExecuteResponse ask(String role, String sentence) throws Exception {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role);
        try (var identity = AuthenticatedActor.trustedAsyncScope(actor);
             var userId = com.cretas.aims.utils.SecurityUtils.trustedUserIdScope(actor.id())) {
            AIIntentConfig intent = AIIntentConfig.builder().intentCode("ORDER_LIST").intentCategory("CRM")
                    .intentName("销售订单").toolName("order_list").build();
            IntentExecuteResponse response = dispatch.executeWithTool(tool, F,
                    IntentExecuteRequest.builder().userInput(sentence).build(), intent, actor.id(), role, null);
            assertThat(response.getStatus()).as(String.valueOf(response.getMessage())).isEqualTo("SUCCESS");
            return response;
        }
    }

    /** 回复文字从「这个人看得到的那一份」渲染 (与线上 formatAndSet 同一条路)。 */
    private String render(IntentExecuteResponse response, String role) {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, idOf.get(role), F, role);
        try (var identity = AuthenticatedActor.trustedAsyncScope(actor);
             var userId = com.cretas.aims.utils.SecurityUtils.trustedUserIdScope(actor.id())) {
            return formatter.formatAndSet(response, actor.id()).getFormattedText();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object data) {
        return (Map<String, Object>) com.cretas.aims.ai.tool.TimeRangeFilter.toolResultOf(data);
    }
}
