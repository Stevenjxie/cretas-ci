package com.cretas.aims.ai.tool.impl.production;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class ProductionDemandQueryToolTest {
    @Mock private com.cretas.aims.repository.CustomerRepository customerRepository;

    private static final String FACTORY_ID = "F006";

    @InjectMocks
    private ProductionDemandQueryTool tool;

    @Mock
    private FactorySettingsRepository factorySettingsRepository;

    @Mock
    private SalesOrderRepository salesOrderRepository;

    @Mock
    private SalesOrderItemRepository salesOrderItemRepository;

    @Mock
    private ProductionBatchRepository productionBatchRepository;

    @Mock
    private com.cretas.aims.repository.ProductionLineRepository productionLineRepository;

    @Mock
    private com.cretas.aims.repository.ProductionLineCapacityConfigRepository capacityConfigRepository;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        com.cretas.aims.security.CostAndOrderScopeTestSupport.allowFactoryOrders(tool, "F006");
        injectObjectMapper(tool);
        ReflectionTestUtils.setField(tool, "clock", Clock.fixed(Instant.parse("2026-11-20T09:00:00Z"), ZoneOffset.UTC));
    }

    @Test
    void toolEntryReadsOnlyCreatorScopedOrdersBeforeLoadingTheirLines() throws Exception {
        var caller = com.cretas.aims.security.CostAndOrderScopeTestSupport.factoryActor(FACTORY_ID, 1L);
        var scope = (com.cretas.aims.security.BusinessRowScope) ReflectionTestUtils.getField(tool, "businessRowScope");
        when(scope.recordCreatorIdsForSubject(FACTORY_ID, caller)).thenReturn(List.of(1L));
        var allowed = new SalesOrder();
        allowed.setId("scope-order-fixture");
        allowed.setFactoryId(FACTORY_ID);
        allowed.setCreatedBy(1L);
        when(salesOrderRepository.findByFactoryIdAndCreatedByInAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY_ID), eq(List.of(1L)), any(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(allowed)));
        when(salesOrderItemRepository.findBySalesOrderId("scope-order-fixture")).thenReturn(List.of());

        String response = tool.execute(com.cretas.aims.ai.dto.ToolCall.of("scope-fixture", tool.getToolName(), "{}"),
                Map.of("factoryId", FACTORY_ID, "userId", 1L));
        assertTrue(new com.fasterxml.jackson.databind.ObjectMapper().readTree(response).path("success").asBoolean());
        verify(salesOrderItemRepository).findBySalesOrderId("scope-order-fixture");
        verify(salesOrderRepository, never()).findByFactoryIdAndStatusInOrderByCreatedAtDesc(anyString(), any(), any());
    }

    @Test
    @DisplayName("T1: getToolName = 'production_demand_query'")
    void toolName() {
        assertEquals("production_demand_query", tool.getToolName());
    }

    @Test
    @DisplayName("T2: ActionType = READ")
    void actionType() {
        assertEquals(com.cretas.aims.ai.tool.ToolExecutor.ActionType.READ, tool.getActionType());
    }

    @Test
    @DisplayName("T3: No active SOs → empty result with friendly message")
    @SuppressWarnings("unchecked")
    void noActiveSOs() throws Exception {
        when(salesOrderRepository.findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY_ID), any(Collection.class), any()))
                .thenReturn(List.of());

        Map<String, Object> result = invokeDoExecute(FACTORY_ID, new HashMap<>());
        String msg = result.get("message").toString();
        assertTrue(msg.contains("无未完成销售订单"),
                "should say no active SOs, was: " + msg);
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        assertEquals(0, data.get("totalCount"));
    }

    @Test
    void executionProjectsCustomerNamesInTextAndRefs() throws Exception {
        SalesOrder so = buildSO("SO1", SalesOrderStatus.FINANCE_APPROVED);
        so.setCustomerId("outside"); so.setCustomerName("private-customer"); so.setCreatedBy(1L);
        SalesOrderItem item = buildItem("PT-A", "product", BigDecimal.TEN, BigDecimal.ZERO);
        // Restricted caller: the order is visible through the creator-scoped read, its customer is not.
        when(salesOrderRepository.findByFactoryIdAndCreatedByInAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY_ID), eq(List.of(1L)), any(), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(so)));
        when(salesOrderRepository.findByFactoryIdAndStatusInOrderByCreatedAtDesc(eq(FACTORY_ID), any(Collection.class), any()))
                .thenReturn(List.of(so));
        var scope = (com.cretas.aims.security.BusinessRowScope) ReflectionTestUtils.getField(tool, "businessRowScope");
        var caller = com.cretas.aims.security.CostAndOrderScopeTestSupport.factoryActor(FACTORY_ID, 1L);
        when(salesOrderItemRepository.findBySalesOrderId("SO1")).thenReturn(List.of(item));
        when(productionBatchRepository.findByFactoryIdAndCreatedAtAfter(eq(FACTORY_ID), any())).thenReturn(List.of());
        var customer = new com.cretas.aims.entity.Customer();
        customer.setFactoryId(FACTORY_ID); customer.setCreatedBy(99L);
        when(customerRepository.findByIdAndFactoryId("outside", FACTORY_ID)).thenReturn(java.util.Optional.of(customer));
        var call = com.cretas.aims.ai.dto.ToolCall.builder().id("demand")
                .function(com.cretas.aims.ai.dto.ToolCall.FunctionCall.builder().name(tool.getToolName()).arguments("{}").build()).build();
        when(scope.recordCreatorIdsForSubject(FACTORY_ID, caller)).thenReturn(List.of(1L));
        String restricted = tool.execute(call, Map.of("factoryId", FACTORY_ID, "userId", 1L));
        assertTrue(restricted.contains("SO-N-SO1"), restricted);
        assertFalse(restricted.contains("private-customer"), restricted);
        customer.setCreatedBy(1L);
        assertTrue(tool.execute(call, Map.of("factoryId", FACTORY_ID, "userId", 1L)).contains("private-customer"));
        when(scope.recordCreatorIdsForSubject(FACTORY_ID, caller)).thenReturn(null);
        assertTrue(tool.execute(call, Map.of("factoryId", FACTORY_ID, "userId", 1L)).contains("private-customer"));
    }

    @Test
    @DisplayName("T4: SO with pending qty 10, no in-progress batch → 1 product, netShortage=10")
    @SuppressWarnings("unchecked")
    void simpleShortageNoInProgress() throws Exception {
        SalesOrder so = buildSO("SO1", SalesOrderStatus.FINANCE_APPROVED);
        SalesOrderItem item = buildItem("PT-A", "卤猪蹄 200g", new BigDecimal("100"), new BigDecimal("90"));
        when(salesOrderRepository.findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY_ID), any(Collection.class), any()))
                .thenReturn(List.of(so));
        when(salesOrderItemRepository.findBySalesOrderId("SO1"))
                .thenReturn(List.of(item));
        when(productionBatchRepository.findByFactoryIdAndCreatedAtAfter(eq(FACTORY_ID), any()))
                .thenReturn(List.of());

        Map<String, Object> result = invokeDoExecute(FACTORY_ID, new HashMap<>());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        assertEquals(1, data.get("totalCount"));
        List<Map<String, Object>> products = (List<Map<String, Object>>) data.get("products");
        assertEquals(1, products.size());
        Map<String, Object> p = products.get(0);
        assertEquals("PT-A", p.get("productTypeId"));
        assertEquals("卤猪蹄 200g", p.get("productName"));
        assertEquals(0, ((BigDecimal) p.get("totalDemand")).compareTo(new BigDecimal("10")));
        assertEquals(0, ((BigDecimal) p.get("netShortage")).compareTo(new BigDecimal("10")));
        assertEquals(0, ((BigDecimal) p.get("inProgressQuantity")).compareTo(BigDecimal.ZERO));
        assertEquals("未配置产线", p.get("recommendedLineName"));
        assertFalse(p.containsKey("recommendedLine"), "internal line code must not be exposed");
    }

    @Test
    void sameVerifiedQuantityAndStaffingRulesAreShownInItalianAndEnglish() throws Exception {
        SalesOrder order = buildSO("SO1", SalesOrderStatus.CONFIRMED);
        order.setRequiredDeliveryDate(LocalDate.of(2026, 11, 17));
        SalesOrderItem item = buildItem("PT-A", "卤猪蹄", new BigDecimal("100"), new BigDecimal("90"));
        item.setUnit("盒");
        when(salesOrderRepository.findByFactoryIdAndStatusInOrderByCreatedAtDesc(eq(FACTORY_ID), any(), any()))
                .thenReturn(List.of(order));
        when(salesOrderItemRepository.findBySalesOrderId("SO1")).thenReturn(List.of(item));
        when(productionBatchRepository.findByFactoryIdAndCreatedAtAfter(eq(FACTORY_ID), any())).thenReturn(List.of());
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            String text = invokeDoExecute(FACTORY_ID, new HashMap<>()).get("message").toString();
            assertTrue(text.startsWith("Ordini scaduti ancora da consegnare: 1."), text);
            assertTrue(text.contains("2026-11-17, in ritardo di 3 giorni"), text);
            assertTrue(text.contains("Quantità da produrre"), text);
            assertTrue(text.contains("卤猪蹄") && text.contains("10 scatole"), text);
            assertTrue(text.contains("Addetti da confermare"), text);
            assertFalse(text.contains("人数待定"), text);
        }
        try (var ignored = RequestLocaleContext.bind("en-US")) {
            String text = invokeDoExecute(FACTORY_ID, new HashMap<>()).get("message").toString();
            assertTrue(text.startsWith("Overdue orders awaiting delivery: 1."), text);
            assertTrue(text.contains("2026-11-17, overdue by 3 days"), text);
            assertTrue(text.contains("Quantity to produce") && text.contains("10 boxes"), text);
        }
    }

    @Test
    @DisplayName("T5: SO pending 100 + in-progress batch 30 (planned) - 10 (actual) = 20 remaining → netShortage=80")
    @SuppressWarnings("unchecked")
    void inProgressDeducted() throws Exception {
        SalesOrder so = buildSO("SO2", SalesOrderStatus.CONFIRMED);
        SalesOrderItem item = buildItem("PT-B", "卤鸡爪", new BigDecimal("100"), BigDecimal.ZERO);
        when(salesOrderRepository.findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY_ID), any(Collection.class), any()))
                .thenReturn(List.of(so));
        when(salesOrderItemRepository.findBySalesOrderId("SO2"))
                .thenReturn(List.of(item));

        ProductionBatch active = ProductionBatch.builder()
                .id(1L)
                .factoryId(FACTORY_ID)
                .batchNumber("B-001")
                .productTypeId("PT-B")
                .productName("卤鸡爪")
                .plannedQuantity(new BigDecimal("30"))
                .actualQuantity(new BigDecimal("10"))
                .quantity(new BigDecimal("30"))
                .unit("kg")
                .status(ProductionBatchStatus.IN_PROGRESS)
                .build();
        when(productionBatchRepository.findByFactoryIdAndCreatedAtAfter(eq(FACTORY_ID), any()))
                .thenReturn(List.of(active));

        Map<String, Object> result = invokeDoExecute(FACTORY_ID, new HashMap<>());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        List<Map<String, Object>> products = (List<Map<String, Object>>) data.get("products");
        Map<String, Object> p = products.get(0);
        assertEquals(0, ((BigDecimal) p.get("inProgressQuantity")).compareTo(new BigDecimal("20")));
        assertEquals(0, ((BigDecimal) p.get("netShortage")).compareTo(new BigDecimal("80")));
    }

    @Test
    @DisplayName("T6: in-progress totally covers demand → product filtered out")
    @SuppressWarnings("unchecked")
    void inProgressCoversAll() throws Exception {
        SalesOrder so = buildSO("SO3", SalesOrderStatus.CONFIRMED);
        SalesOrderItem item = buildItem("PT-C", "X", new BigDecimal("50"), BigDecimal.ZERO);
        when(salesOrderRepository.findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY_ID), any(Collection.class), any()))
                .thenReturn(List.of(so));
        when(salesOrderItemRepository.findBySalesOrderId("SO3"))
                .thenReturn(List.of(item));

        ProductionBatch active = ProductionBatch.builder()
                .id(1L).factoryId(FACTORY_ID).batchNumber("B-002")
                .productTypeId("PT-C").productName("X")
                .plannedQuantity(new BigDecimal("100"))
                .actualQuantity(BigDecimal.ZERO)
                .quantity(new BigDecimal("100"))
                .unit("kg")
                .status(ProductionBatchStatus.PLANNED)
                .build();
        when(productionBatchRepository.findByFactoryIdAndCreatedAtAfter(eq(FACTORY_ID), any()))
                .thenReturn(List.of(active));

        Map<String, Object> result = invokeDoExecute(FACTORY_ID, new HashMap<>());
        String msg = result.get("message").toString();
        assertTrue(msg.contains("无需新排产"), "msg=" + msg);
    }

    @Test
    @DisplayName("T7: Multiple SO lines for same product aggregate. R2: orderRefs carries up to 5.")
    @SuppressWarnings("unchecked")
    void multipleLinesAggregate() throws Exception {
        SalesOrder so1 = buildSO("SO-1", SalesOrderStatus.CONFIRMED);
        SalesOrder so2 = buildSO("SO-2", SalesOrderStatus.PARTIAL_DELIVERED);
        SalesOrderItem item1 = buildItem("PT-D", "甲鱼", new BigDecimal("20"), BigDecimal.ZERO);
        SalesOrderItem item2 = buildItem("PT-D", "甲鱼", new BigDecimal("30"), BigDecimal.ZERO);
        when(salesOrderRepository.findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY_ID), any(Collection.class), any()))
                .thenReturn(List.of(so1, so2));
        when(salesOrderItemRepository.findBySalesOrderId("SO-1")).thenReturn(List.of(item1));
        when(salesOrderItemRepository.findBySalesOrderId("SO-2")).thenReturn(List.of(item2));
        when(productionBatchRepository.findByFactoryIdAndCreatedAtAfter(eq(FACTORY_ID), any()))
                .thenReturn(List.of());

        Map<String, Object> result = invokeDoExecute(FACTORY_ID, new HashMap<>());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        List<Map<String, Object>> products = (List<Map<String, Object>>) data.get("products");
        Map<String, Object> p = products.get(0);
        assertEquals(0, ((BigDecimal) p.get("totalDemand")).compareTo(new BigDecimal("50")));
        assertEquals(2, p.get("orderCount"));
        List<Map<String, Object>> orderRefs = (List<Map<String, Object>>) p.get("orderRefs");
        assertEquals(2, orderRefs.size());
    }

    @Test
    void summaryUsesEarliestOrdersAndExplainsFractionalBoxes() throws Exception {
        SalesOrder undated = buildSO("UNDATED", SalesOrderStatus.CONFIRMED);
        SalesOrder later = buildSO("LATE", SalesOrderStatus.CONFIRMED);
        later.setRequiredDeliveryDate(LocalDate.of(2026, 11, 23));
        SalesOrder earliest = buildSO("EARLY", SalesOrderStatus.CONFIRMED);
        earliest.setRequiredDeliveryDate(LocalDate.of(2026, 11, 20));
        earliest.setCustomerName("上海连锁餐饮");
        when(salesOrderRepository.findByFactoryIdAndStatusInOrderByCreatedAtDesc(
                eq(FACTORY_ID), any(Collection.class), any())).thenReturn(List.of(undated, later, earliest));
        for (SalesOrder order : List.of(undated, later, earliest)) {
            SalesOrderItem item = buildItem("PT-A", "酱卤牛肉250g",
                    order == earliest ? new BigDecimal("1.05") : BigDecimal.ONE,
                    order == earliest ? BigDecimal.ONE : BigDecimal.ZERO);
            item.setUnit("盒");
            when(salesOrderItemRepository.findBySalesOrderId(order.getId())).thenReturn(List.of(item));
        }
        when(productionBatchRepository.findByFactoryIdAndCreatedAtAfter(eq(FACTORY_ID), any())).thenReturn(List.of());

        String reply = invokeDoExecute(FACTORY_ID, new HashMap<>()).get("message").toString();
        assertTrue(reply.startsWith("""
                建议安排 1 个产品生产。

                | 产品 | 排多少 | 几人几班 | 最早交期 |
                | --- | --- | --- | --- |
                | 酱卤牛肉250g | 2.05 盒 | 班次待估、人数待定 | 2026-11-20 |
                """), reply);
        assertTrue(reply.contains("上海连锁餐饮 SO-N-EARLY 待交 0.05 盒（2026-11-20）；"
                + "SO-N-LATE 待交 1 盒（2026-11-23）；另 1 单"), reply);
        assertTrue(reply.contains("小数来自订单待交量和在产量的原始记录"), reply);
        assertFalse(reply.contains("SO-N-UNDATED"), reply);
    }

    // ===== helpers =====

    private SalesOrder buildSO(String id, SalesOrderStatus status) {
        SalesOrder so = new SalesOrder();
        so.setId(id);
        so.setFactoryId(FACTORY_ID);
        so.setOrderNumber("SO-N-" + id);
        so.setStatus(status);
        return so;
    }

    private SalesOrderItem buildItem(String productTypeId, String productName,
                                       BigDecimal quantity, BigDecimal delivered) {
        SalesOrderItem item = new SalesOrderItem();
        item.setProductTypeId(productTypeId);
        item.setProductName(productName);
        item.setQuantity(quantity);
        item.setDeliveredQuantity(delivered);
        item.setUnit("kg");
        return item;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invokeDoExecute(String factoryId, Map<String, Object> params) throws Exception {
        Map<String, Object> context = Map.of("factoryId", factoryId, "userId", 1L);
        var method = findMethod(tool.getClass(), "doExecute");
        method.setAccessible(true);
        return (Map<String, Object>) method.invoke(tool, factoryId, params, context);
    }

    private java.lang.reflect.Method findMethod(Class<?> clazz, String name) {
        while (clazz != null) {
            for (var m : clazz.getDeclaredMethods()) {
                if (m.getName().equals(name)) return m;
            }
            clazz = clazz.getSuperclass();
        }
        throw new IllegalArgumentException("Method not found: " + name);
    }

    private void injectObjectMapper(Object tool) throws Exception {
        Field field = findField(tool.getClass(), "objectMapper");
        field.setAccessible(true);
        field.set(tool, objectMapper);
    }

    private Field findField(Class<?> clazz, String name) {
        while (clazz != null) {
            try {
                return clazz.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                clazz = clazz.getSuperclass();
            }
        }
        throw new IllegalArgumentException("Field not found: " + name);
    }
}
