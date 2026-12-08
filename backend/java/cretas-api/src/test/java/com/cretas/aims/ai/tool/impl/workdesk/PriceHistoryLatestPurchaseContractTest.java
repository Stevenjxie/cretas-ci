package com.cretas.aims.ai.tool.impl.workdesk;

import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;

import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** Unit tests for {@link PriceHistoryQueryTool} (Sprint 8 P4b). */
@ExtendWith(MockitoExtension.class)
class PriceHistoryLatestPurchaseContractTest {

    private static final String FACTORY_ID = "F006";

    @InjectMocks
    private PriceHistoryQueryTool tool;

    @Mock
    private PurchaseOrderItemRepository purchaseOrderItemRepository;

    @Mock
    private PurchaseOrderRepository purchaseOrderRepository;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        injectField(tool, "objectMapper", objectMapper);
        // #1305 purchase-price rule, real decision: no config rows → only procurement_manager sees purchase prices.
        com.cretas.aims.service.impl.PermissionServiceImpl matrix = new com.cretas.aims.service.impl.PermissionServiceImpl();
        com.cretas.aims.testutil.PermissionRepositoryFixtures.installSuccessfulEmpty(matrix);
        injectField(tool, "priceVisibility", new com.cretas.aims.security.PriceVisibility(matrix));
        com.cretas.aims.repository.UserRepository users = org.mockito.Mockito.mock(com.cretas.aims.repository.UserRepository.class);
        com.cretas.aims.entity.User buyer = new com.cretas.aims.entity.User();
        buyer.setId(1L);
        buyer.setFactoryId(FACTORY_ID);
        buyer.setRoleCode("procurement_manager");
        buyer.setIsActive(true);
        org.mockito.Mockito.lenient().when(users.findById(1L)).thenReturn(Optional.of(buyer));
        org.mockito.Mockito.lenient().when(users.findByIdAndFactoryId(1L, FACTORY_ID)).thenReturn(Optional.of(buyer));
        injectField(tool, "userRepository", users);
    }

    @Test
    @DisplayName("UT-PHQ-01: metadata")
    void metadata() {
        assertEquals("price_history_query", tool.getToolName());
        assertTrue(tool.getDescription().contains("价格"));
    }

    @Test
    @DisplayName("UT-PHQ-02: no items returns empty")
    @SuppressWarnings("unchecked")
    void noHistory() throws Exception {
        when(purchaseOrderItemRepository.findByMaterialTypeId(anyString()))
                .thenReturn(List.of());

        Map<String, Object> result = invoke("doExecute", FACTORY_ID,
                Map.of("materialTypeId", "M001"), ctx());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        List<?> monthly = (List<?>) data.get("monthlyPrices");
        assertTrue(monthly.isEmpty());
    }

    @Test
    @DisplayName("UT-PHQ-03: weighted avg correctly computed for single month")
    @SuppressWarnings("unchecked")
    void weightedAvgSingleMonth() throws Exception {
        PurchaseOrderItem item1 = new PurchaseOrderItem();
        item1.setPurchaseOrderId("PO-1");
        item1.setMaterialName("猪肉");
        item1.setUnit("kg");
        item1.setQuantity(new BigDecimal("100"));
        item1.setUnitPrice(new BigDecimal("20"));

        PurchaseOrderItem item2 = new PurchaseOrderItem();
        item2.setPurchaseOrderId("PO-2");
        item2.setMaterialName("猪肉");
        item2.setUnit("kg");
        item2.setQuantity(new BigDecimal("50"));
        item2.setUnitPrice(new BigDecimal("30"));

        when(purchaseOrderItemRepository.findByMaterialTypeId("M001"))
                .thenReturn(List.of(item1, item2));

        // Both items in the CURRENT calendar month (day 1, always <= today AND inside
        // the monthsBack=1 window). Anchor to withDayOfMonth(1) for determinism on every
        // day incl. month boundary: now().minusDays(5/3) drifted into the PRIOR month on
        // the 1st (June 1 CI) → outside the monthsBack=1 window → 0 buckets, test failed.
        LocalDate inMonth = LocalDate.now().withDayOfMonth(1);
        PurchaseOrder po = new PurchaseOrder();
        po.setId("PO-1");
        po.setFactoryId(FACTORY_ID);
        po.setOrderDate(inMonth);
        when(purchaseOrderRepository.findById("PO-1")).thenReturn(Optional.of(po));

        PurchaseOrder po2 = new PurchaseOrder();
        po2.setId("PO-2");
        po2.setFactoryId(FACTORY_ID);
        po2.setOrderDate(inMonth);
        when(purchaseOrderRepository.findById("PO-2")).thenReturn(Optional.of(po2));

        Map<String, Object> result = invoke("doExecute", FACTORY_ID,
                Map.of("materialTypeId", "M001", "monthsBack", 1), ctx());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        List<Map<String, Object>> monthly = (List<Map<String, Object>>) data.get("monthlyPrices");
        assertEquals(1, monthly.size());
        // weighted avg = (100*20 + 50*30) / 150 = 3500 / 150 = 23.3333
        BigDecimal wAvg = (BigDecimal) monthly.get(0).get("weightedAvgPrice");
        assertEquals(0, wAvg.compareTo(new BigDecimal("23.3333")),
                "Expected 23.3333, got " + wAvg);
    }

    @Test
    @DisplayName("UT-PHQ-04: PriceSensitive (unitPrice null) → itemsWithoutPriceVisibility")
    @SuppressWarnings("unchecked")
    void priceSensitiveStripped() throws Exception {
        PurchaseOrderItem item = new PurchaseOrderItem();
        item.setPurchaseOrderId("PO-1");
        item.setMaterialName("猪肉");
        item.setUnit("kg");
        item.setQuantity(new BigDecimal("100"));
        item.setUnitPrice(null); // Stripped by @PriceSensitive

        when(purchaseOrderItemRepository.findByMaterialTypeId("M001"))
                .thenReturn(List.of(item));

        PurchaseOrder po = new PurchaseOrder();
        po.setId("PO-1");
        po.setFactoryId(FACTORY_ID);
        po.setOrderDate(LocalDate.now().minusDays(5));
        when(purchaseOrderRepository.findById("PO-1")).thenReturn(Optional.of(po));

        Map<String, Object> result = invoke("doExecute", FACTORY_ID,
                Map.of("materialTypeId", "M001"), ctx());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        assertEquals(1, data.get("totalItemsInWindow"));
        assertEquals(1, data.get("itemsWithoutPriceVisibility"));
        List<?> monthly = (List<?>) data.get("monthlyPrices");
        assertTrue(monthly.isEmpty(), "All stripped items should produce no monthly buckets");
    }

    @Test
    @SuppressWarnings("unchecked")
    void latestPurchaseUsesNewestOrderAndExcludesCancelled() throws Exception {
        PurchaseOrderItem older = item("old", "12.00");
        PurchaseOrderItem newer = item("new", "23.45");
        PurchaseOrderItem cancelled = item("cancel", "99.00");
        when(purchaseOrderItemRepository.findByMaterialTypeId("M001")).thenReturn(List.of(older, cancelled, newer));
        PurchaseOrder a = order("old", 1);
        PurchaseOrder b = order("new", 2);
        PurchaseOrder c = order("cancel", 3);
        c.setStatus(com.cretas.aims.entity.enums.PurchaseOrderStatus.CANCELLED);
        when(purchaseOrderRepository.findById("old")).thenReturn(Optional.of(a));
        when(purchaseOrderRepository.findById("new")).thenReturn(Optional.of(b));
        when(purchaseOrderRepository.findById("cancel")).thenReturn(Optional.of(c));
        Map<String, Object> result = invoke("doExecute", FACTORY_ID, Map.of("materialTypeId", "M001"), ctx());
        Map<String, Object> latest = (Map<String, Object>) ((Map<String, Object>) result.get("data")).get("latestPurchase");
        assertEquals(LocalDate.now().toString(), latest.get("date"));
        assertEquals(new BigDecimal("23.45"), latest.get("unitPrice"));
        assertEquals("kg", latest.get("unit"));
        assertEquals("供应商new", latest.get("supplierName"));
        assertEquals("单号new", latest.get("orderNumber"));
        assertTrue(result.get("message").toString().contains("最近一次采购"));
    }

    @Test
    void deniedCallerCannotReadLatestPrice() {
        var ex = assertThrows(com.cretas.aims.exception.BusinessException.class,
                () -> invoke("doExecute", FACTORY_ID, Map.of("materialTypeId", "M001"), Map.of()));
        assertFalse(ex.getMessage().contains("23.45"));
        org.mockito.Mockito.verifyNoInteractions(purchaseOrderItemRepository, purchaseOrderRepository);
    }

    @Test
    void dateOutranksCreationTime() throws Exception {
        PurchaseOrder old = order("old", 23); old.setOrderDate(LocalDate.now().minusDays(1));
        PurchaseOrder recent = order("recent", 1);
        Map<String, Object> result = query(List.of(item("old", "10"), item("recent", "20")), old, recent);
        assertEquals("单号recent", latest(result).get("orderNumber"));
    }

    @Test
    void skipsNullPrice() throws Exception {
        PurchaseOrderItem blank = item("blank", "1"); blank.setUnitPrice(null);
        Map<String, Object> result = query(List.of(item("priced", "20"), blank), order("priced", 1), order("blank", 2));
        assertEquals(new BigDecimal("20"), latest(result).get("unitPrice"));
        assertTrue(result.get("message").toString().contains("未税单价 20/kg"));
    }

    @Test
    void excludesOtherFactoryFromDataAndText() throws Exception {
        PurchaseOrder other = order("foreign", 2); other.setFactoryId("OTHER");
        PurchaseOrder local = order("local", 1); local.setOrderDate(LocalDate.now().minusDays(1));
        Map<String, Object> result = query(List.of(item("local", "20"), item("foreign", "9999")), local, other);
        assertEquals("单号local", latest(result).get("orderNumber"));
        String serialized = objectMapper.writeValueAsString(result);
        assertFalse(serialized.contains("foreign")); assertFalse(serialized.contains("9999"));
    }

    @Test
    void excludesDeletedOrderAndItem() throws Exception {
        PurchaseOrder deleted = order("deleted", 2); deleted.setDeletedAt(java.time.LocalDateTime.now());
        PurchaseOrderItem deletedItem = item("deletedItem", "80"); deletedItem.setDeletedAt(java.time.LocalDateTime.now());
        PurchaseOrder local = order("local", 1); local.setOrderDate(LocalDate.now().minusDays(1));
        Map<String, Object> result = query(List.of(item("local", "20"), item("deleted", "90"), deletedItem),
                local, deleted, order("deletedItem", 3));
        assertEquals("单号local", latest(result).get("orderNumber"));
    }

    @Test
    void onlyApprovedStatusesQualify() throws Exception {
        for (PurchaseOrderStatus status : PurchaseOrderStatus.values()) {
            PurchaseOrder candidate = order("candidate", 2); candidate.setStatus(status);
            PurchaseOrder local = order("local", 1); local.setOrderDate(LocalDate.now().minusDays(1));
            Map<String, Object> result = query(List.of(item("local", "20"), item("candidate", "90")), local, candidate);
            boolean approved = java.util.Set.of(PurchaseOrderStatus.APPROVED, PurchaseOrderStatus.PENDING_FINANCE_REVIEW,
                    PurchaseOrderStatus.FINANCE_APPROVED, PurchaseOrderStatus.PARTIAL_RECEIVED,
                    PurchaseOrderStatus.COMPLETED, PurchaseOrderStatus.CLOSED).contains(status);
            assertEquals(approved ? "单号candidate" : "单号local", latest(result).get("orderNumber"), status.toString());
        }
    }

    @Test
    void sameDateAndCreationUsesItemIdAndPriceUnit() throws Exception {
        PurchaseOrderItem low = item("same", "10"); low.setId(1L);
        PurchaseOrderItem high = item("same", "20"); high.setId(2L); high.setPriceUnit("箱");
        Map<String, Object> result = query(List.of(high, low), order("same", 1));
        assertEquals(new BigDecimal("20"), latest(result).get("unitPrice"));
        assertEquals("箱", latest(result).get("unit"));
        assertTrue(result.get("message").toString().contains("未税单价 20/箱"));
    }

    @Test
    void noApprovedRecordInWindowIsExplicit() throws Exception {
        PurchaseOrder draft = order("draft", 1); draft.setStatus(PurchaseOrderStatus.DRAFT);
        Map<String, Object> result = query(List.of(item("draft", "20")), draft);
        assertNull(latest(result));
        assertTrue(result.get("message").toString().contains("近 3 个月内没有已审批的采购记录"));
    }

    @Test
    void approvedRecordWithoutPriceIsNotDescribedAsAbsent() throws Exception {
        PurchaseOrderItem blank = item("blank", "1"); blank.setUnitPrice(null);
        Map<String, Object> result = query(List.of(blank), order("blank", 1));
        assertNull(latest(result));
        assertTrue(result.get("message").toString().contains("已审批的采购记录没有可用单价"));
        assertFalse(result.get("message").toString().contains("没有已审批的采购记录"));
    }

    @Test
    void authenticatedCashierIsDeniedBeforePurchaseQueries() throws Exception {
        var users = org.mockito.Mockito.mock(com.cretas.aims.repository.UserRepository.class);
        var cashier = new com.cretas.aims.entity.User(); cashier.setId(2L); cashier.setFactoryId(FACTORY_ID);
        cashier.setRoleCode("cashier"); cashier.setIsActive(true);
        when(users.findByIdAndFactoryId(2L, FACTORY_ID)).thenReturn(Optional.of(cashier));
        injectField(tool, "userRepository", users);
        Map<String, Object> context = new HashMap<>(); context.put("userId", 2L);
        context.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 2L, FACTORY_ID, "cashier"));
        assertThrows(com.cretas.aims.exception.BusinessException.class, () -> invoke("doExecute", FACTORY_ID, Map.of("materialTypeId", "M001"), context));
        org.mockito.Mockito.verifyNoInteractions(purchaseOrderItemRepository, purchaseOrderRepository);
    }

    private Map<String, Object> query(List<PurchaseOrderItem> items, PurchaseOrder... orders) throws Exception {
        when(purchaseOrderItemRepository.findByMaterialTypeId("M001")).thenReturn(items);
        for (PurchaseOrder po : orders) when(purchaseOrderRepository.findById(po.getId())).thenReturn(Optional.of(po));
        return invoke("doExecute", FACTORY_ID, Map.of("materialTypeId", "M001"), ctx());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> latest(Map<String, Object> result) {
        return (Map<String, Object>) ((Map<String, Object>) result.get("data")).get("latestPurchase");
    }

    private PurchaseOrderItem item(String id, String price) {
        PurchaseOrderItem item = new PurchaseOrderItem();
        item.setPurchaseOrderId(id); item.setUnit("kg"); item.setUnitPrice(new BigDecimal(price));
        item.setQuantity(BigDecimal.ONE); return item;
    }

    private PurchaseOrder order(String id, int hour) {
        PurchaseOrder po = new PurchaseOrder(); po.setId(id); po.setFactoryId(FACTORY_ID);
        po.setOrderDate(LocalDate.now()); po.setCreatedAt(LocalDate.now().atTime(hour, 0));
        po.setStatus(PurchaseOrderStatus.APPROVED);
        po.setSupplierName("供应商" + id); po.setOrderNumber("单号" + id); return po;
    }

    // ── helpers ──
    private Map<String, Object> ctx() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("factoryId", FACTORY_ID);
        ctx.put("userId", 1L);
        ctx.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 1L, FACTORY_ID, "procurement_manager"));
        return ctx;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> invoke(String name, String factoryId,
            Map<String, Object> params, Map<String, Object> context) throws Exception {
        var method = findMethod(tool.getClass(), name);
        method.setAccessible(true);
        try {
            return (Map<String, Object>) method.invoke(tool, factoryId, params, context);
        } catch (java.lang.reflect.InvocationTargetException ite) {
            if (ite.getCause() instanceof RuntimeException re) throw re;
            if (ite.getCause() instanceof Exception ee) throw ee;
            throw ite;
        }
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

    private void injectField(Object target, String name, Object value) throws Exception {
        Field f = findField(target.getClass(), name);
        f.setAccessible(true);
        f.set(target, value);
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
