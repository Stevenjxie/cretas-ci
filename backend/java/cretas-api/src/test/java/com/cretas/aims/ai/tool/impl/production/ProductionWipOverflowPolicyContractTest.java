package com.cretas.aims.ai.tool.impl.production;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.RealToolRowScopeFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B285-N1: factory switch for "WIP beyond its source order offsets other orders", and the two rule-driven
 * questions. Same fixture as {@link ProductionOrderWorkInProgressContractTest} (FIRST 100 pending with 25 WIP,
 * SECOND 100 pending with 150 WIP, i.e. 50 excess), through the real demand-query and batch-create tool
 * entries with the real subject/row-scope policy. Switch off pins today's 125; switch on under ALL is 175.
 */
class ProductionWipOverflowPolicyContractTest {
    private static final String FACTORY = "WIP-OVERFLOW-FIXTURE";
    private static final String PRODUCT = "SAME-PRODUCT";
    private static final String P = ProductionWipOverflowPolicy.PARAM;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    private RealToolRowScopeFixture identities;
    private AuthenticatedActor first;
    private AuthenticatedActor second;
    private AuthenticatedActor admin;
    private AuthenticatedActor allViewer;
    private SalesOrder firstOrder;
    private ProductionBatch firstWip;
    private ProductionBatchRepository batches;
    private FactorySettingsRepository settings;
    private ProductionDemandQueryTool demand;
    private ProductionBatchCreateTool create;

    @BeforeEach
    void fixture() {
        identities = new RealToolRowScopeFixture();
        first = identities.factoryActor(FACTORY, 81L, "production_manager", "SELF");
        second = identities.factoryActor(FACTORY, 82L, "production_manager", "SELF");
        admin = identities.factoryActor(FACTORY, 83L, "factory_super_admin", "ALL");
        // Full data scope but not a factory-config role: may see question A, never question B. The fixture keys
        // the configured scope by (factory, role), so this must be a role other than production_manager, or it
        // would turn first/second into ALL as well.
        allViewer = identities.factoryActor(FACTORY, 84L, "dispatcher", "ALL");
        firstOrder = order("FIRST-ORDER", first.id());
        var secondOrder = order("SECOND-ORDER", second.id());
        var orders = mock(SalesOrderRepository.class);
        when(orders.findByFactoryIdAndCreatedByInAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY), eq(List.of(first.id())), any(), any())).thenReturn(new PageImpl<>(List.of(firstOrder)));
        when(orders.findByFactoryIdAndCreatedByInAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY), eq(List.of(second.id())), any(), any())).thenReturn(new PageImpl<>(List.of(secondOrder)));
        when(orders.findByFactoryIdAndStatusInOrderByCreatedAtDesc(eq(FACTORY), any(), any()))
                .thenReturn(List.of(firstOrder, secondOrder));
        when(orders.findByIdAndFactoryId(firstOrder.getId(), FACTORY)).thenReturn(Optional.of(firstOrder));
        when(orders.findByIdAndFactoryId(secondOrder.getId(), FACTORY)).thenReturn(Optional.of(secondOrder));
        var items = mock(SalesOrderItemRepository.class);
        when(items.findBySalesOrderId(anyString())).thenReturn(List.of(item()));
        var plans = mock(ProductionPlanRepository.class);
        var firstPlan = new ProductionPlan();
        firstPlan.setId("FIRST-PLAN");
        firstPlan.setFactoryId(FACTORY);
        firstPlan.setSourceOrderId(firstOrder.getId());
        when(plans.findByFactoryIdAndIdIn(eq(FACTORY), any())).thenReturn(List.of(firstPlan));
        batches = mock(ProductionBatchRepository.class);
        firstWip = ProductionBatch.builder().id(1L).factoryId(FACTORY).productTypeId(PRODUCT)
                .createdBy(second.id()).productionPlanId(firstPlan.getId())
                .plannedQuantity(new BigDecimal("25")).status(ProductionBatchStatus.IN_PROGRESS).build();
        var secondWip = recordedFor(2L, secondOrder.getId(), "150");
        when(batches.findByFactoryIdAndCreatedAtAfter(eq(FACTORY), any())).thenReturn(List.of(firstWip, secondWip));
        settings = mock(FactorySettingsRepository.class);

        demand = new ProductionDemandQueryTool();
        create = new ProductionBatchCreateTool();
        for (Object tool : List.of(demand, create)) {
            ReflectionTestUtils.setField(tool, "objectMapper", mapper);
            ReflectionTestUtils.setField(tool, "rbac", identities.guard);
            ReflectionTestUtils.setField(tool, "businessRowScope", identities.scope);
            ReflectionTestUtils.setField(tool, "productionBatchRepository", batches);
            ReflectionTestUtils.setField(tool, "productionPlanRepository", plans);
            ReflectionTestUtils.setField(tool, "salesOrderRepository", orders);
            ReflectionTestUtils.setField(tool, "salesOrderItemRepository", items);
            ReflectionTestUtils.setField(tool, "factorySettingsRepository", settings);
        }
        ReflectionTestUtils.setField(demand, "productionLineRepository",
                mock(com.cretas.aims.repository.ProductionLineRepository.class));
        ReflectionTestUtils.setField(demand, "capacityConfigRepository",
                mock(com.cretas.aims.repository.ProductionLineCapacityConfigRepository.class));
    }

    @AfterEach
    void close() {
        identities.close();
    }

    @Test
    void switchOffKeepsTodaysReadingAndAsksBothQuestionsOnlyForTheFullScopeAdmin() throws Exception {
        switchState(false);
        JsonNode all = demandData(admin, Map.of());
        JsonNode row = all.path("products").get(0);
        assertThat(row.path("totalDemand").decimalValue()).isEqualByComparingTo("200");
        assertThat(row.path("inProgressQuantity").decimalValue()).isEqualByComparingTo("125");
        assertPolicy(all, "ownOrderOnly", "default");
        assertThat(all.path("wipExcessQuantity").decimalValue()).isEqualByComparingTo("50");
        assertThat(questionIds(all)).containsExactly(ProductionWipOverflowPolicy.QUESTION_THIS_TIME,
                ProductionWipOverflowPolicy.QUESTION_ENABLE_DEFAULT);
        assertThat(lastMessage).contains("只抵本单（默认）", "本次是否把超出部分挪去抵其他订单", "以后是否自动开启");
        // Policy, question ids and sources reach the model, so they must not look like UPPER_SNAKE internal codes.
        assertThat(java.util.regex.Pattern.compile("\\b[A-Z]+(_[A-Z]+)+\\b").matcher(all.toString()).find())
                .as(all.toString()).isFalse();

        // Full scope without a config role: question A, and B only as the plain needs-admin notice.
        JsonNode viewer = demandData(allViewer, Map.of());
        assertThat(questionIds(viewer)).containsExactly(ProductionWipOverflowPolicy.QUESTION_THIS_TIME,
                ProductionWipOverflowPolicy.NOTICE_NEEDS_ADMIN);
        assertThat(lastMessage).contains("需管理员开启").doesNotContain("以后是否自动开启");

        // Negative control with the switch OFF: a narrowed user also carries attributed excess (the other user's
        // 150 is excess against its own orders), but borrowing can never apply to it, so it is asked nothing.
        JsonNode own = demandData(first, Map.of());
        assertPolicy(own, "ownOrderOnly", "default");
        assertThat(questionIds(own)).as(own.toString()).isEmpty();
        assertThat(lastMessage).doesNotContain("本次是否把超出部分挪去抵其他订单", "以后是否自动开启", "需管理员开启");
        assertThat(questionIds(preview(first, Map.of()))).isEmpty();

        // Batch-create preview under ALL: the same 125 and the same questions.
        JsonNode preview = preview(admin, Map.of());
        assertThat(preview.path("maxAllowed").decimalValue()).isEqualByComparingTo("75");
        assertThat(preview.path("inProgressQuantity").decimalValue()).isEqualByComparingTo("125");
        assertPolicy(preview, "ownOrderOnly", "default");
        assertThat(questionIds(preview)).containsExactly(ProductionWipOverflowPolicy.QUESTION_THIS_TIME,
                ProductionWipOverflowPolicy.QUESTION_ENABLE_DEFAULT);
        verify(settings, never()).save(any());
        verify(settings, never()).saveAndFlush(any());
    }

    @Test
    void switchOnOffsetsOtherOrdersOnlyUnderFullScopeAndAsksNothing() throws Exception {
        switchState(true);
        JsonNode all = demandData(admin, Map.of());
        assertThat(all.path("products").get(0).path("inProgressQuantity").decimalValue()).isEqualByComparingTo("175");
        assertThat(all.path("products").get(0).path("netShortage").decimalValue()).isEqualByComparingTo("25");
        assertPolicy(all, "overflowOffsetsOtherOrders", "factorySwitch");
        assertThat(questionIds(all)).isEmpty();
        assertThat(lastMessage).contains("工厂设置已开启");
        JsonNode preview = preview(admin, Map.of());
        assertThat(preview.path("inProgressQuantity").decimalValue()).isEqualByComparingTo("175");
        assertThat(preview.path("maxAllowed").decimalValue()).isEqualByComparingTo("25");
        assertThat(questionIds(preview)).isEmpty();

        // Negative control: a narrowed user with the switch on still only gets the 25 for its own order,
        // never the other user's 150, and sees no question and no excess figure.
        JsonNode own = demandData(first, Map.of());
        assertThat(own.path("products").get(0).path("inProgressQuantity").decimalValue()).isEqualByComparingTo("25");
        assertPolicy(own, "ownOrderOnly", "default");
        assertThat(own.has("wipExcessQuantity")).isFalse();
        assertThat(questionIds(own)).isEmpty();
        assertThat(preview(first, Map.of()).path("maxAllowed").decimalValue()).isEqualByComparingTo("75");
        // ...even when it claims a "this time" answer.
        JsonNode claimed = demandData(first, Map.of(P, true));
        assertThat(claimed.path("products").get(0).path("inProgressQuantity").decimalValue())
                .isEqualByComparingTo("25");
        assertThat(questionIds(claimed)).isEmpty();
    }

    @Test
    void thisTimeAnswerChangesOnlyThisResultAndNeverTheConfig() throws Exception {
        switchState(false);
        JsonNode yes = demandData(admin, Map.of(P, true));
        assertThat(yes.path("products").get(0).path("inProgressQuantity").decimalValue()).isEqualByComparingTo("175");
        assertPolicy(yes, "overflowOffsetsOtherOrders", "thisTime");
        assertThat(lastMessage).contains("仅本次，未改工厂设置");
        // A is answered, so only B is left.
        assertThat(questionIds(yes)).containsExactly(ProductionWipOverflowPolicy.QUESTION_ENABLE_DEFAULT);
        JsonNode previewYes = preview(admin, Map.of(P, true));
        assertThat(previewYes.path("maxAllowed").decimalValue()).isEqualByComparingTo("25");
        assertPolicy(previewYes, "overflowOffsetsOtherOrders", "thisTime");

        JsonNode no = demandData(admin, Map.of(P, false));
        assertThat(no.path("products").get(0).path("inProgressQuantity").decimalValue()).isEqualByComparingTo("125");
        assertPolicy(no, "ownOrderOnly", "default");
        assertThat(questionIds(no)).containsExactly(ProductionWipOverflowPolicy.QUESTION_ENABLE_DEFAULT);

        // The next plain query is back to the default: the answer was not remembered anywhere.
        assertThat(demandData(admin, Map.of()).path("products").get(0).path("inProgressQuantity").decimalValue())
                .isEqualByComparingTo("125");
        verify(settings, never()).save(any());
        verify(settings, never()).saveAndFlush(any());
    }

    @Test
    void noOverflowAsksNothing() throws Exception {
        switchState(false);
        var fits = recordedFor(2L, "SECOND-ORDER", "80");
        when(batches.findByFactoryIdAndCreatedAtAfter(eq(FACTORY), any())).thenReturn(List.of(firstWip, fits));
        JsonNode all = demandData(admin, Map.of());
        assertThat(all.path("products").get(0).path("inProgressQuantity").decimalValue()).isEqualByComparingTo("105");
        assertThat(all.path("wipExcessQuantity").decimalValue()).isEqualByComparingTo("0");
        assertThat(questionIds(all)).isEmpty();
        assertPolicy(all, "ownOrderOnly", "default");
        // Nothing to choose between: the reply text stays as before (the wipPolicy field still says default).
        assertThat(lastMessage).doesNotContain("在产抵扣口径");
        assertThat(questionIds(preview(admin, Map.of()))).isEmpty();
    }

    @Test
    void refusedOverMaxCreateExplainsTheRefusalAndAsksNothing() throws Exception {
        switchState(false);
        Map<String, Object> params = new HashMap<>(Map.of("productTypeId", PRODUCT, "quantity", 90));
        // Borrowing could only lower the 75 cap, so a refusal must not offer it (this time or by switch).
        for (AuthenticatedActor actor : List.of(admin, allViewer)) {
            JsonNode refused = previewRaw(actor, params);
            assertThat(refused.path("code").asText()).isEqualTo("QUANTITY_EXCEEDS_MAX");
            assertThat(refused.path("maxAllowed").decimalValue()).isEqualByComparingTo("75");
            assertPolicy(refused, "ownOrderOnly", "default");
            assertThat(questionIds(refused)).as(refused.toString()).isEmpty();
            assertThat(refused.path("message").asText())
                    .contains("超过当前净缺量上限 75", "只抵本单（默认）")
                    .doesNotContain("本次是否把超出部分挪去抵其他订单", "以后是否自动开启", "需管理员开启");
        }
        // Positive control: the same subject below the cap still gets both questions.
        assertThat(questionIds(preview(admin, Map.of()))).containsExactly(
                ProductionWipOverflowPolicy.QUESTION_THIS_TIME, ProductionWipOverflowPolicy.QUESTION_ENABLE_DEFAULT);
    }

    @Test
    void creditItselfNeverGivesOverflowToANarrowedSubject() {
        var pending = Map.of(PRODUCT, Map.of(firstOrder.getId(), new BigDecimal("100")));
        var secondWip = recordedFor(2L, "SECOND-ORDER", "150");
        var plans = mock(ProductionPlanRepository.class);
        var narrowed = ProductionOrderWorkInProgress.credit(FACTORY, List.of(secondWip), pending,
                List.of(first.id()), plans, true);
        assertThat(narrowed.credited().getOrDefault(PRODUCT, BigDecimal.ZERO)).isEqualByComparingTo("0");
        var full = ProductionOrderWorkInProgress.credit(FACTORY, List.of(secondWip), pending, null, plans, true);
        assertThat(full.credited().get(PRODUCT)).isEqualByComparingTo("150");
    }

    // ------------------------------------------------------------------

    private String lastMessage;

    private void switchState(boolean on) {
        when(settings.findWipOverflowOffsetsOtherOrdersByFactoryId(FACTORY)).thenReturn(on);
    }

    private JsonNode demandData(AuthenticatedActor actor, Map<String, Object> params) throws Exception {
        var call = ToolCall.of("wip-overflow-fixture", demand.getToolName(), mapper.writeValueAsString(params));
        JsonNode result = mapper.readTree(demand.execute(call, context(actor)));
        assertThat(result.path("success").asBoolean()).as(result.toString()).isTrue();
        lastMessage = result.path("data").path("message").asText();
        JsonNode data = result.path("data").path("data");
        assertThat(data.path("products").isArray() && !data.path("products").isEmpty()).as(result.toString()).isTrue();
        return data;
    }

    private JsonNode preview(AuthenticatedActor actor, Map<String, Object> extra) throws Exception {
        Map<String, Object> params = new HashMap<>(Map.of("productTypeId", PRODUCT, "quantity", 10));
        params.putAll(extra);
        JsonNode data = previewRaw(actor, params);
        assertThat(data.path("status").asText()).as(data.toString()).isEqualTo("PREVIEW");
        return data;
    }

    private JsonNode previewRaw(AuthenticatedActor actor, Map<String, Object> params) throws Exception {
        JsonNode result = mapper.readTree(create.preview(ToolCall.of("wip-overflow-create", create.getToolName(),
                mapper.writeValueAsString(params)), context(actor)));
        assertThat(result.path("success").asBoolean()).as(result.toString()).isTrue();
        return result.path("data");
    }

    private static void assertPolicy(JsonNode data, String code, String source) {
        assertThat(data.path("wipPolicy").path("code").asText()).as(data.toString()).isEqualTo(code);
        assertThat(data.path("wipPolicy").path("source").asText()).as(data.toString()).isEqualTo(source);
    }

    private static List<String> questionIds(JsonNode data) {
        assertThat(data.has("pendingQuestions")).as(data.toString()).isTrue();
        List<String> ids = new ArrayList<>();
        data.path("pendingQuestions").forEach(q -> ids.add(q.path("id").asText()));
        return ids;
    }

    private static ProductionBatch recordedFor(long id, String order, String quantity) {
        return ProductionBatch.builder().id(id).factoryId(FACTORY).productTypeId(PRODUCT)
                .createdBy(82L).plannedQuantity(new BigDecimal(quantity)).status(ProductionBatchStatus.PLANNED)
                .aiInvocationMetadata(Map.of("salesOrderId", order)).build();
    }

    private static Map<String, Object> context(AuthenticatedActor actor) {
        return Map.of("factoryId", FACTORY, "userId", actor.id(), "userRole", actor.role());
    }

    private static SalesOrder order(String id, Long creator) {
        var order = new SalesOrder();
        order.setId(id);
        order.setOrderNumber(id);
        order.setFactoryId(FACTORY);
        order.setCreatedBy(creator);
        order.setStatus(com.cretas.aims.entity.enums.SalesOrderStatus.CONFIRMED);
        return order;
    }

    private static SalesOrderItem item() {
        var line = new SalesOrderItem();
        line.setProductTypeId(PRODUCT);
        line.setProductName("同款产品");
        line.setQuantity(new BigDecimal("100"));
        line.setDeliveredQuantity(BigDecimal.ZERO);
        line.setUnit("kg");
        return line;
    }
}
