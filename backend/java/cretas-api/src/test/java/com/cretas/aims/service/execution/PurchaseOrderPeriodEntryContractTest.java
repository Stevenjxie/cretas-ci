package com.cretas.aims.service.execution;

import com.cretas.aims.ai.catalog.FactoryIntentCatalog;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderListTool;
import com.cretas.aims.ai.tool.impl.purchase.PurchaseOrderPeriodSummaryTool;
import com.cretas.aims.config.PriceSensitiveJacksonConfig;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.controller.AIIntentConfigController;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.conversation.ConversationContext;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceSensitiveContext;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.service.listsummary.ListSummaryService;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PurchaseOrderPeriodEntryContractTest {
    private static final LocalDate SHANGHAI_TODAY = LocalDate.of(2026, 11, 25);
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .registerModule(new PriceSensitiveJacksonConfig().priceSensitiveJacksonModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final PurchaseService purchases = mock(PurchaseService.class);
    private final ListSummaryService ledger = mock(ListSummaryService.class);
    private StreamTurnCollectorEntryParityContractTest.Harness harness;
    private AuthenticatedActor actor;
    private MockMvc mvc;
    private AIIntentConfig list;
    private AIIntentConfig summary;
    private PriceFieldResponseAdvice priceAdvice;
    private boolean canViewPurchasePrices;

    @BeforeEach
    void setUp() throws Exception {
        setUpForRole(null);
    }

    private void setUpForRole(String role) throws Exception {
        PriceSensitiveContext.clear();
        harness = new IntentRetest1124EntryContractTest().harness();
        if (role != null) harness.role = role;
        ReflectionTestUtils.setField(harness.toolDispatch, "purchaseQueryClock",
                Clock.fixed(Instant.parse("2026-11-25T04:00:00Z"), ZoneOffset.UTC));
        actor = harness.actor();
        var user = new User();
        user.setId(actor.id());
        user.setFactoryId(actor.factoryId());
        user.setRoleCode(actor.role());
        var users = mock(UserRepository.class);
        when(users.findByIdAndFactoryId(actor.id(), actor.factoryId())).thenReturn(Optional.of(user));
        var permissions = mock(PermissionService.class);
        when(permissions.hasConfiguredPermission(eq(user), eq(PriceSensitive.PURCHASE), any()))
                .thenAnswer(call -> canViewPurchasePrices);
        when(permissions.hasPermission(eq(user), eq("procurement:purchase_price:view")))
                .thenAnswer(call -> canViewPurchasePrices);
        priceAdvice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(harness.toolDispatch, "priceUserRepository", users);
        ReflectionTestUtils.setField(harness.toolDispatch, "toolPriceAdvice", priceAdvice);
        ReflectionTestUtils.setField(harness.toolDispatch, "pricePermissionService", permissions);
        when(harness.priceView.maskedViewFor(any(), any())).thenAnswer(call ->
                priceAdvice.maskedViewFor(call.getArgument(0), call.getArgument(1)));
        PurchaseOrderListTool listTool = new PurchaseOrderListTool();
        ReflectionTestUtils.setField(listTool, "purchaseService", purchases);
        list = register("PURCHASE_ORDER_LIST", listTool);
        BusinessRowScope rowScope = mock(BusinessRowScope.class);
        when(rowScope.recordAccessForExecution(actor.factoryId(), actor.id(), actor.role()))
                .thenReturn(new BusinessRowScope.RecordAccess(null, actor.role(), true));
        ReflectionTestUtils.setField(listTool, "rowScope", rowScope);
        summary = register("PURCHASE_ORDER_PERIOD_SUMMARY", new PurchaseOrderPeriodSummaryTool(ledger, rowScope));
        var jwt = mock(JwtUtil.class);
        when(jwt.getUserIdFromToken("test-only")).thenReturn(actor.id());
        when(jwt.getRoleFromToken("test-only")).thenReturn(actor.role());
        mvc = MockMvcBuilders.standaloneSetup(new AIIntentConfigController(
                harness.recognizer, harness.facade(), null, null, null, jwt, harness.configService))
                .setControllerAdvice(priceAdvice)
                .addFilters(new PriceSensitiveContextFilter())
                .build();
    }

    @AfterEach
    void clearPriceContext() {
        PriceSensitiveContext.clear();
    }

    @ParameterizedTest
    @ValueSource(strings = {"procurement_manager", "viewer"})
    void explicitPurchaseMonthsReachBothServicesAfterRecognition(String role) throws Exception {
        setUpForRole(role);
        // The shared harness only stubs viewer admission. Both roles had list access in the receipt.
        for (AIIntentConfig intent : List.of(list, summary)) {
            when(harness.permissionGate.check(eq(intent), eq(actor.id()), eq(role)))
                    .thenReturn(IntentPermissionGate.PermissionCheck.allowed());
        }
        canViewPurchasePrices = role.equals("procurement_manager");
        LocalDate november = LocalDate.of(2026, 11, 1);
        LocalDate december = november.plusMonths(1);
        LocalDate yearEnd = december.plusMonths(1).minusDays(1);
        when(purchases.searchPurchaseOrdersForChat(eq(actor.factoryId()), isNull(), eq(november),
                eq(december.minusDays(1)), isNull(), eq(role.equals("viewer")), eq(1), eq(20)))
                .thenReturn(PageResponse.of(List.of(), 1, 20, 22L));
        when(ledger.summarizePurchaseOrders(actor.factoryId(), december, yearEnd, null, false, canViewPurchasePrices))
                .thenReturn(new ListSummaryService.PurchaseOrderTotals(6,
                        canViewPurchasePrices ? new BigDecimal("151.50") : null));

        JsonNode count = execute(list, "2026年11月采购订单有多少单");
        assertPeriod(count, november, december.minusDays(1));
        assertThat(bodyText(count)).contains("22 单");
        JsonNode amount = execute(summary, "2026年12月采购金额是多少");
        assertPeriod(amount, december, yearEnd);
        verify(ledger).summarizePurchaseOrders(actor.factoryId(), december, yearEnd, null, false, canViewPurchasePrices);
        if (canViewPurchasePrices) {
            assertThat(bodyText(amount)).contains("151.50");
        } else {
            assertThat(bodyText(amount)).contains("当前权限无法查看下单金额");
            assertThat(amount.toString()).doesNotContain("151.50", "\"orderAmount\"", "\"totalAmount\"");
        }
    }

    @Test
    void countAndRecentListUseTheRecognizedOrderDate() throws Exception {
        LocalDate today = SHANGHAI_TODAY;
        LocalDate monthStart = today.withDayOfMonth(1);
        LocalDate monthEnd = monthStart.plusMonths(1).minusDays(1);
        when(purchases.searchPurchaseOrdersForChat(eq(actor.factoryId()), isNull(), any(), any(), isNull(), anyBoolean(), eq(1), eq(20)))
                .thenAnswer(call -> {
                    LocalDate end = call.getArgument(3);
                    PurchaseOrder row = new PurchaseOrder();
                    row.setOrderNumber("PO-B413-01");
                    row.setSupplierName("南星供应商");
                    row.setOrderDate(end);
                    row.setStatus(PurchaseOrderStatus.COMPLETED);
                    return PageResponse.of(List.of(row), 1, 20, 15L);
                });
        JsonNode count = execute(list, "本月采购订单有多少个");
        assertPeriod(count, monthStart, monthEnd);
        assertThat(bodyText(count)).contains("15 单").doesNotContain("103 单", "不限时间");
        verify(purchases).searchPurchaseOrdersForChat(eq(actor.factoryId()), isNull(), eq(monthStart), eq(monthEnd),
                isNull(), anyBoolean(), eq(1), eq(20));

        JsonNode recent = execute(list, "最近有哪些采购订单");
        assertPeriod(recent, today.minusDays(6), today);
        assertThat(bodyText(recent)).contains("PO-B413-01", "南星供应商", today.toString(), "已完成")
                .doesNotContain("不限时间");
        verify(purchases).searchPurchaseOrdersForChat(eq(actor.factoryId()), isNull(), eq(today.minusDays(6)), eq(today),
                isNull(), anyBoolean(), eq(1), eq(20));
    }

    @Test
    void amountUsesRequestedMonthsAndPriceVisibilityBeforeQuerying() throws Exception {
        LocalDate month = SHANGHAI_TODAY.withDayOfMonth(1);
        when(ledger.summarizePurchaseOrders(eq(actor.factoryId()), any(), any(), isNull(), anyBoolean(), anyBoolean()))
                .thenAnswer(call -> new ListSummaryService.PurchaseOrderTotals(15,
                        call.<Boolean>getArgument(5) ? new BigDecimal("151.50") : null));
        canViewPurchasePrices = true;
        JsonNode current = execute(summary, "这个月采购了多少钱");
        assertPeriod(current, month, month.plusMonths(1).minusDays(1));
        assertThat(bodyText(current)).contains("15 单", "下单金额（未税）", "151.50")
                .doesNotContain("实付", "不限时间");
        assertThat(current.at("/resultData/orderAmount/totalAmount").decimalValue()).isEqualByComparingTo("151.50");
        verify(ledger).summarizePurchaseOrders(eq(actor.factoryId()), eq(month), eq(month.plusMonths(1).minusDays(1)),
                isNull(), eq(false), eq(true));

        JsonNode previous = execute(summary, "上个月采购总金额");
        assertPeriod(previous, month.minusMonths(1), month.minusDays(1));
        assertThat(bodyText(previous)).contains("151.50");
        verify(ledger).summarizePurchaseOrders(eq(actor.factoryId()), eq(month.minusMonths(1)), eq(month.minusDays(1)),
                isNull(), eq(false), eq(true));

        canViewPurchasePrices = false;
        JsonNode hidden = execute(summary, "上个月采购总金额");
        assertPeriod(hidden, month.minusMonths(1), month.minusDays(1));
        assertThat(bodyText(hidden)).contains("当前权限无法查看下单金额");
        assertThat(hidden.toString()).doesNotContain("151.50", "\"orderAmount\"", "\"totalAmount\"");
        verify(ledger).summarizePurchaseOrders(eq(actor.factoryId()), eq(month.minusMonths(1)), eq(month.minusDays(1)),
                isNull(), eq(false), eq(false));
    }

    @Test
    void catalogDescribesPlatformListWithoutOverwritingFactoryDescriptions() {
        var platform = AIIntentConfig.builder().intentCode("PURCHASE_ORDER_LIST")
                .toolName("purchase_order_list").description("旧描述").build();
        assertThat(FactoryIntentCatalog.project(platform).getDescription()).contains("orderDate", "单数");
        assertThat(platform.getDescription()).isEqualTo("旧描述");
        platform.setFactoryId(actor.factoryId());
        assertThat(FactoryIntentCatalog.project(platform).getDescription()).isEqualTo("旧描述");
        assertThat(FactoryIntentCatalog.canonicalCodes()).contains("PURCHASE_ORDER_PERIOD_SUMMARY");
    }


    @Test
    void executeHidesFreeTextOnlyForAnActorWithoutPurchasePricePermission() throws Exception {
        stubOrderWithAmountInNotes();
        assertMaskedOrder(execute(list, "查询采购订单"));
        canViewPurchasePrices = true;
        assertVisibleOrder(execute(list, "查询采购订单"));
    }

    @Test
    void streamHidesFreeTextOnlyForAnActorWithoutPurchasePricePermission() throws Exception {
        stubOrderWithAmountInNotes();
        assertMaskedOrder(executeStream(list, "查询采购订单"));
        canViewPurchasePrices = true;
        assertVisibleOrder(executeStream(list, "查询采购订单"));
    }

    @Test
    void defaultAndExplicitUnboundedListKeepTheSameRequestShape() throws Exception {
        when(purchases.searchPurchaseOrdersForChat(eq(actor.factoryId()), isNull(), isNull(), isNull(),
                isNull(), eq(false), eq(1), eq(20))).thenReturn(PageResponse.of(List.of(), 1, 20, 103L));
        for (String question : List.of("查询采购订单", "不限时间查询采购订单")) {
            JsonNode result = execute(list, question);
            assertThat(result.at("/resultData/totalElements").asInt()).isEqualTo(103);
            assertThat(result.at("/resultData/appliedTimeRange").isMissingNode()).isTrue();
        }
        verify(purchases, times(2)).searchPurchaseOrdersForChat(actor.factoryId(), null, null, null, null, false, 1, 20);
    }

    @Test
    void purchaseRelativeDatesUseShanghaiMidnightWhenTheClockUsesUtc() throws Exception {
        ReflectionTestUtils.setField(harness.toolDispatch, "purchaseQueryClock",
                Clock.fixed(Instant.parse("2026-11-30T16:00:00Z"), ZoneOffset.UTC));
        LocalDate from = LocalDate.of(2026, 12, 1);
        LocalDate to = LocalDate.of(2026, 12, 31);
        when(purchases.searchPurchaseOrdersForChat(eq(actor.factoryId()), isNull(), eq(from), eq(to),
                isNull(), eq(true), eq(1), eq(20))).thenReturn(PageResponse.of(List.of(), 1, 20, 0L));
        when(ledger.summarizePurchaseOrders(actor.factoryId(), from, to, null, false, false))
                .thenReturn(new ListSummaryService.PurchaseOrderTotals(0, null));
        assertPeriod(execute(list, "本月采购订单有多少个"), from, to);
        assertPeriod(execute(summary, "这个月采购了多少钱"), from, to);
        verify(purchases).searchPurchaseOrdersForChat(actor.factoryId(), null, from, to, null, true, 1, 20);
        verify(ledger).summarizePurchaseOrders(actor.factoryId(), from, to, null, false, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void serverPageKeepsNovemberAcrossShanghaiMidnightAndRechecksPrice(boolean stream) throws Exception {
        String session = "purchase-list-midnight";
        var context = ConversationContext.builder().sessionId(session).factoryId(actor.factoryId())
                .userId(actor.id()).recentMessages(new LinkedList<>()).build();
        when(harness.memory.getContext(session)).thenReturn(context);
        when(harness.memory.getOrCreateContext(actor.factoryId(), actor.id(), session)).thenReturn(context);
        doAnswer(call -> { context.getRecentMessages().add(call.getArgument(1)); return null; })
                .when(harness.memory).addMessage(eq(session), any());
        ReflectionTestUtils.setField(harness.sse, "conversationMemoryService", harness.memory);

        String question = "本月采购订单有哪些";
        LocalDate from = LocalDate.of(2026, 11, 1);
        LocalDate to = LocalDate.of(2026, 11, 30);
        ReflectionTestUtils.setField(harness.toolDispatch, "purchaseQueryClock",
                Clock.fixed(Instant.parse("2026-11-30T15:59:58Z"), ZoneOffset.UTC));
        when(purchases.searchPurchaseOrdersForChat(eq(actor.factoryId()), isNull(), any(), any(),
                isNull(), anyBoolean(), anyInt(), eq(20))).thenAnswer(call -> {
            LocalDate orderDate = call.getArgument(2);
            int page = call.getArgument(6);
            var order = new PurchaseOrder();
            order.setId("RP-" + orderDate + "-" + page);
            order.setOrderNumber(order.getId());
            order.setOrderDate(orderDate);
            order.setStatus(PurchaseOrderStatus.COMPLETED);
            order.setFinanceReviewNotes("page-private-31763.58");
            order.setTotalAmount(new BigDecimal("31763.58"));
            return PageResponse.of(List.of(order), page, 20, 40L);
        });

        canViewPurchasePrices = true;
        recognize(list, question);
        JsonNode first = executeRequest(Map.of("userInput", question, "sessionId", session, "mode", "READ"));
        assertPeriod(first, from, to);
        assertThat(first.at("/resultData/content/0/totalAmount").decimalValue()).isEqualByComparingTo("31763.58");
        assertThat(first.at("/resultData/content/0/financeReviewNotes").asText()).isEqualTo("page-private-31763.58");
        String token = first.at("/pagination/token").asText();
        assertThat(token).as(first.toString()).isNotBlank();

        ReflectionTestUtils.setField(harness.toolDispatch, "purchaseQueryClock",
                Clock.fixed(Instant.parse("2026-11-30T16:00:00Z"), ZoneOffset.UTC));
        canViewPurchasePrices = false;
        Map<String, Object> next = Map.of("userInput", "下一页", "sessionId", session, "mode", "READ",
                "pageAction", "NEXT", "paginationToken", token);
        var extractionClient = mock(com.cretas.aims.ai.client.DashScopeClient.class);
        ReflectionTestUtils.setField(harness.toolDispatch, "dashScopeClient", extractionClient);
        JsonNode second = stream ? executeStreamRequest(next) : executeRequest(next);
        verify(extractionClient, never()).chatWithTools(anyString(), anyString(), anyList());
        assertPeriod(second, from, to);
        assertThat(second.at("/resultData/content/0/id").asText()).isEqualTo("RP-2026-11-01-2");
        assertThat(second.toString()).doesNotContain("page-private", "31763.58", "\"totalAmount\"");
        verify(purchases).searchPurchaseOrdersForChat(
                eq(actor.factoryId()), isNull(), eq(from), eq(to), isNull(), anyBoolean(), eq(2), eq(20));
    }

    private void stubOrderWithAmountInNotes() {
        var order = new PurchaseOrder();
        order.setOrderNumber("PO-REVIEW-NOTES");
        order.setSupplierName("合成供应商");
        order.setOrderDate(LocalDate.of(2026, 10, 15));
        order.setStatus(PurchaseOrderStatus.COMPLETED);
        order.setTotalAmount(new BigDecimal("82791.41"));
        order.setRemark("订单备注含 82791.41");
        order.setFinanceReviewNotes("财审备注含 82791.41");
        order.setReceivingCloseNotes("收货备注含 82791.41");
        var item = new PurchaseOrderItem();
        item.setQuantity(new BigDecimal("17"));
        item.setUnit("kg");
        item.setRemark("明细备注含 82791.41");
        order.getItems().add(item);
        when(purchases.searchPurchaseOrdersForChat(eq(actor.factoryId()), isNull(), isNull(), isNull(),
                isNull(), eq(false), eq(1), eq(20))).thenReturn(PageResponse.of(List.of(order), 1, 20, 1L));
    }

    private static void assertMaskedOrder(JsonNode response) {
        var row = response.at("/resultData/content/0");
        assertThat(row.path("orderNumber").asText()).isEqualTo("PO-REVIEW-NOTES");
        assertThat(row.path("supplierName").asText()).isEqualTo("合成供应商");
        assertThat(row.path("orderDate").asText()).isEqualTo("2026-10-15");
        assertThat(row.path("status").asText()).isEqualTo("COMPLETED");
        assertThat(row.at("/items/0/quantity").asInt()).isEqualTo(17);
        assertThat(response.toString()).doesNotContain("82791.41", "82,791.41", "\"totalAmount\"",
                "\"remark\"", "\"financeReviewNotes\"", "\"receivingCloseNotes\"");
    }

    private static void assertVisibleOrder(JsonNode response) {
        var row = response.at("/resultData/content/0");
        assertThat(row.path("totalAmount").decimalValue()).isEqualByComparingTo("82791.41");
        assertThat(row.path("remark").asText()).contains("82791.41");
        assertThat(row.path("financeReviewNotes").asText()).contains("82791.41");
        assertThat(row.path("receivingCloseNotes").asText()).contains("82791.41");
        assertThat(row.at("/items/0/remark").asText()).contains("82791.41");
    }

    private JsonNode executeStream(AIIntentConfig chosen, String question) throws Exception {
        recognize(chosen, question);
        return executeStreamRequest(Map.of("userInput", question, "mode", "READ"));
    }

    private JsonNode executeStreamRequest(Map<String, Object> body) throws Exception {
        var async = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute/stream", actor.factoryId())
                        .header("Authorization", "Bearer test-only")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .requestAttr("userId", actor.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(body)))
                .andExpect(request().asyncStarted()).andReturn();
        String wire = mvc.perform(asyncDispatch(async)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertThat(wire).contains("event:result", "event:complete").doesNotContain("event:error");
        String payload = java.util.regex.Pattern.compile("(?m)^event:result\\Rdata:(.*)$")
                .matcher(wire).results().findFirst().orElseThrow().group(1);
        JsonNode data = mapper.readTree(payload);
        assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("SUCCESS");
        return data;
    }

    private AIIntentConfig register(String code, AbstractBusinessTool tool) {
        AIIntentConfig config = harness.intent(code, code, tool.getToolName(), ToolExecutor.AccessMode.READ);
        config.setIntentCategory("PROCUREMENT");
        config.setSensitivityLevel("LOW");
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        ReflectionTestUtils.setField(tool, "priceView", priceAdvice);
        when(harness.toolRegistry.getExecutor(tool.getToolName())).thenReturn(Optional.of(tool));
        return config;
    }

    private void recognize(AIIntentConfig chosen, String question) {
        harness.recognizerAnswers(IntentMatchResult.builder().userInput(question)
                .confidence(0.99).matchMethod(IntentMatchResult.MatchMethod.LLM).bestMatch(chosen).build());
    }

    private JsonNode execute(AIIntentConfig chosen, String question) throws Exception {
        recognize(chosen, question);
        JsonNode data = executeRequest(Map.of("userInput", question, "mode", "READ"));
        assertThat(data.path("intentCode").asText()).isEqualTo(chosen.getIntentCode());
        return data;
    }

    private JsonNode executeRequest(Map<String, Object> body) throws Exception {
        var response = mvc.perform(post("/api/mobile/{factory}/ai-intents/execute", actor.factoryId())
                        .header("Authorization", "Bearer test-only")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                        .requestAttr("userId", actor.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(body)))
                .andExpect(status().isOk()).andReturn().getResponse();
        JsonNode data = mapper.readTree(response.getContentAsByteArray()).path("data");
        assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("SUCCESS");
        return data;
    }

    private static void assertPeriod(JsonNode response, LocalDate from, LocalDate to) {
        JsonNode range = response.at("/resultData/appliedTimeRange");
        assertThat(range.path("from").asText()).as(response.toString()).isEqualTo(from.toString());
        assertThat(range.path("to").asText()).isEqualTo(to.toString());
    }

    private static String bodyText(JsonNode response) {
        return response.path("formattedText").asText() + " " + response.path("message").asText();
    }
}
