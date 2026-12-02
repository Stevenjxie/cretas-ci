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
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * SEC-SURFACE R4: demand is narrowed to the subject's visible orders, so work in progress must be
 * narrowed the same way. Two creators, the same product, different source orders, through the real
 * demand-query and batch-create tool entries with the real subject/row-scope policy.
 */
class ProductionOrderWorkInProgressContractTest {
    private static final String FACTORY = "ORDER-WIP-FIXTURE";
    private static final String PRODUCT = "SAME-PRODUCT";
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void bothProductToolsCreditOnlyWorkInProgressAttributableToTheVisibleDemand() throws Exception {
        try (var identities = new RealToolRowScopeFixture()) {
            var first = identities.factoryActor(FACTORY, 71L, "production_manager", "SELF");
            var second = identities.factoryActor(FACTORY, 72L, "production_manager", "SELF");
            var full = identities.factoryActor(FACTORY, 73L, "factory_super_admin", "ALL");
            var firstOrder = order("FIRST-ORDER", first.id());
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
            firstPlan.setSourceOrderIds(List.of(firstOrder.getId()));
            when(plans.findByFactoryIdAndIdIn(eq(FACTORY), any())).thenReturn(List.of(firstPlan));
            var batches = mock(ProductionBatchRepository.class);
            // 25 for FIRST-ORDER (via its plan), created by the other user: still supplies FIRST's demand.
            var firstWip = ProductionBatch.builder().id(1L).factoryId(FACTORY).productTypeId(PRODUCT)
                    .createdBy(second.id()).productionPlanId(firstPlan.getId())
                    .plannedQuantity(new BigDecimal("25")).status(ProductionBatchStatus.IN_PROGRESS).build();
            // 150 recorded for SECOND-ORDER: supplies only SECOND, and only up to its pending 100.
            var secondWip = ProductionBatch.builder().id(2L).factoryId(FACTORY).productTypeId(PRODUCT)
                    .createdBy(second.id()).plannedQuantity(new BigDecimal("150")).status(ProductionBatchStatus.PLANNED)
                    .aiInvocationMetadata(Map.of("salesOrderId", secondOrder.getId())).build();
            when(batches.findByFactoryIdAndCreatedAtAfter(eq(FACTORY), any())).thenReturn(List.of(firstWip, secondWip));

            var demand = new ProductionDemandQueryTool();
            var create = new ProductionBatchCreateTool();
            for (Object tool : List.of(demand, create)) {
                ReflectionTestUtils.setField(tool, "objectMapper", mapper);
                ReflectionTestUtils.setField(tool, "rbac", identities.guard);
                ReflectionTestUtils.setField(tool, "businessRowScope", identities.scope);
                ReflectionTestUtils.setField(tool, "productionBatchRepository", batches);
                ReflectionTestUtils.setField(tool, "productionPlanRepository", plans);
                ReflectionTestUtils.setField(tool, "salesOrderRepository", orders);
                ReflectionTestUtils.setField(tool, "salesOrderItemRepository", items);
            }
            // B285-N1: both tools read the factory switch; no settings row = off = policy A (125 below).
            var settings = mock(FactorySettingsRepository.class);
            ReflectionTestUtils.setField(demand, "factorySettingsRepository", settings);
            ReflectionTestUtils.setField(create, "factorySettingsRepository", settings);
            ReflectionTestUtils.setField(demand, "productionLineRepository",
                    mock(com.cretas.aims.repository.ProductionLineRepository.class));
            ReflectionTestUtils.setField(demand, "capacityConfigRepository",
                    mock(com.cretas.aims.repository.ProductionLineCapacityConfigRepository.class));

            // Visible demand 100, only the 25 attributable to FIRST-ORDER is subtracted (factory-wide would be 175).
            JsonNode row = demandRows(demand, first).get(0);
            assertThat(row.path("totalDemand").decimalValue()).isEqualByComparingTo("100");
            assertThat(row.path("inProgressQuantity").decimalValue()).isEqualByComparingTo("25");
            assertThat(row.path("netShortage").decimalValue()).isEqualByComparingTo("75");
            // Legitimate creation for FIRST-ORDER is allowed; returned in-scope WIP is the scoped 25.
            JsonNode preview = preview(create, first, firstOrder.getId());
            assertThat(preview.path("status").asText()).as(preview.toString()).isEqualTo("PREVIEW");
            assertThat(preview.path("maxAllowed").decimalValue()).isEqualByComparingTo("75");
            assertThat(preview.path("inProgressQuantity").decimalValue()).isEqualByComparingTo("25");
            // SECOND's own order is covered by its own WIP, so its extra batch is still refused.
            assertThat(preview(create, second, secondOrder.getId()).path("code").asText())
                    .isEqualTo("QUANTITY_EXCEEDS_MAX");
            // Full scope: 25 + min(150, 100) = 125; over-production for one order does not cover another.
            JsonNode all = demandRows(demand, full).get(0);
            assertThat(all.path("totalDemand").decimalValue()).isEqualByComparingTo("200");
            assertThat(all.path("inProgressQuantity").decimalValue()).isEqualByComparingTo("125");
            assertThat(all.path("netShortage").decimalValue()).isEqualByComparingTo("75");

            // Unattributed batches count only inside the subject's creator scope.
            var ownUnassigned = unassigned(3L, first.id(), "10");
            var otherUnassigned = unassigned(4L, second.id(), "50");
            when(batches.findByFactoryIdAndCreatedAtAfter(eq(FACTORY), any()))
                    .thenReturn(List.of(firstWip, secondWip, ownUnassigned, otherUnassigned));
            assertThat(demandRows(demand, first).get(0).path("inProgressQuantity").decimalValue())
                    .isEqualByComparingTo("35");
            assertThat(preview(create, first, null).path("maxAllowed").decimalValue()).isEqualByComparingTo("65");
            assertThat(demandRows(demand, full).get(0).path("inProgressQuantity").decimalValue())
                    .isEqualByComparingTo("185");
            verify(batches, never()).save(any());
        }
    }

    private JsonNode demandRows(ProductionDemandQueryTool tool, AuthenticatedActor actor) throws Exception {
        var call = ToolCall.of("order-wip-fixture", tool.getToolName(), "{}");
        JsonNode result = mapper.readTree(tool.execute(call, context(actor)));
        assertThat(result.path("success").asBoolean()).as(result.toString()).isTrue();
        JsonNode rows = result.path("data").path("data").path("products");
        assertThat(rows.isArray() && !rows.isEmpty()).as(result.toString()).isTrue();
        return rows;
    }

    private JsonNode preview(ProductionBatchCreateTool tool, AuthenticatedActor actor, String order) throws Exception {
        Map<String, Object> params = new HashMap<>(Map.of("productTypeId", PRODUCT, "quantity", 50));
        if (order != null) params.put("salesOrderId", order);
        var args = mapper.writeValueAsString(params);
        JsonNode result = mapper.readTree(tool.preview(ToolCall.of("create-wip-fixture", tool.getToolName(), args),
                context(actor)));
        assertThat(result.path("success").asBoolean()).as(result.toString()).isTrue();
        return result.path("data");
    }

    private static ProductionBatch unassigned(long id, Long creator, String quantity) {
        return ProductionBatch.builder().id(id).factoryId(FACTORY).createdBy(creator).productTypeId(PRODUCT)
                .plannedQuantity(new BigDecimal(quantity)).status(ProductionBatchStatus.IN_PROGRESS).build();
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
