package com.cretas.aims.ai.tool.impl.workdesk;

import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.MaterialBatchService.LowStockAssessment;
import com.cretas.aims.service.MaterialBatchService.UnconfiguredMaterial;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Unit tests for {@link StockAlertWorkdeskTool} (Sprint 8 P4b). */
@ExtendWith(MockitoExtension.class)
class StockAlertWorkdeskToolTest {

    private static final String FACTORY_ID = "F006";

    @InjectMocks
    private StockAlertWorkdeskTool tool;

    @Mock
    private MaterialBatchService materialBatchService;

    @Mock
    private com.cretas.aims.repository.SupplierMaterialRepository supplierMaterialRepository;

    @Mock
    private com.cretas.aims.repository.SupplierRepository supplierRepository;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws Exception {
        injectField(tool, "objectMapper", objectMapper);
    }

    @Test
    @DisplayName("UT-SAW-01: metadata")
    void metadata() {
        assertEquals("stock_alert", tool.getToolName());
        assertNotNull(tool.getDescription());
        assertTrue(tool.getDescription().contains("低库存"));
    }

    @Test
    @DisplayName("UT-SAW-02: doExecute — adds recommendedReplenishQty = gap × 1.5")
    @SuppressWarnings("unchecked")
    void replenishCalculation() throws Exception {
        Map<String, Object> w1 = new HashMap<>();
        w1.put("materialTypeId", "M001");
        w1.put("materialName", "猪肉");
        w1.put("category", "肉类");
        w1.put("currentStock", 20.0);
        w1.put("safetyStock", 100.0);
        w1.put("unit", "kg");
        when(materialBatchService.assessLowStock(FACTORY_ID, null))
                .thenReturn(new LowStockAssessment(1, List.of(w1), List.of()));

        Map<String, Object> result = invoke("doExecute", FACTORY_ID, Map.of(), ctx());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        List<Map<String, Object>> warnings = (List<Map<String, Object>>) data.get("warnings");
        assertEquals(1, warnings.size());
        Map<String, Object> w = warnings.get(0);
        // gap = 100 - 20 = 80; replenish = 80 * 1.5 = 120
        assertEquals(120.0, (Double) w.get("recommendedReplenishQty"), 0.01);
        assertEquals(80.0, ((Number) w.get("gap")).doubleValue(), 0.01);
        assertNotNull(w.get("displayHint"));
    }

    @Test
    @DisplayName("UT-SAW-03: doExecute — materialCategory filter")
    @SuppressWarnings("unchecked")
    void categoryFilter() throws Exception {
        Map<String, Object> w1 = new HashMap<>();
        w1.put("materialTypeId", "M001"); w1.put("materialName", "猪肉");
        w1.put("category", "肉类"); w1.put("currentStock", 20.0);
        w1.put("safetyStock", 100.0); w1.put("unit", "kg");
        when(materialBatchService.assessLowStock(FACTORY_ID, "肉类"))
                .thenReturn(new LowStockAssessment(2, List.of(w1),
                        List.of(new UnconfiguredMaterial("M003", "牛肉"))));

        Map<String, Object> result = invoke("doExecute", FACTORY_ID,
                Map.of("materialCategory", "肉类"), ctx());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        List<Map<String, Object>> warnings = (List<Map<String, Object>>) data.get("warnings");
        assertEquals(1, warnings.size());
        assertEquals("猪肉", warnings.get(0).get("materialName"));
        String message = (String) result.get("message");
        assertTrue(message.contains("品类 [肉类]") && message.contains("牛肉") && message.contains("无法判断"));
        verify(materialBatchService).assessLowStock(FACTORY_ID, "肉类");
    }

    @Test
    @DisplayName("UT-SAW-04: doExecute — empty service result returns ok message")
    @SuppressWarnings("unchecked")
    void emptyResult() throws Exception {
        when(materialBatchService.assessLowStock(FACTORY_ID, null))
                .thenReturn(new LowStockAssessment(0, List.of(), List.of()));

        Map<String, Object> result = invoke("doExecute", FACTORY_ID, Map.of(), ctx());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        assertEquals(0, data.get("total"));
        String msg = (String) result.get("message");
        assertTrue(msg.contains("没有原材料") && msg.contains("无法判断"));
        assertFalse(msg.contains("均达到安全库存"));
    }

    @Test
    void reportsSufficiencyOnlyWithConfiguredThresholdsInRequestedScope() throws Exception {
        when(materialBatchService.assessLowStock(FACTORY_ID, "调料")).thenReturn(
                new LowStockAssessment(1, List.of(), List.of(new UnconfiguredMaterial("M001", "盐"))),
                new LowStockAssessment(1, List.of(), List.of()));
        var params = Map.<String, Object>of("materialCategory", "调料");

        String missing = (String) invoke("doExecute", FACTORY_ID, params, ctx()).get("message");
        assertTrue(missing.contains("品类 [调料]") && missing.contains("盐") && missing.contains("无法判断"));
        assertFalse(missing.contains("均达到安全库存"));

        String sufficient = (String) invoke("doExecute", FACTORY_ID, params, ctx()).get("message");
        assertTrue(sufficient.contains("品类 [调料]") && sufficient.contains("均达到安全库存"));
        assertFalse(sufficient.contains("无法判断"));
    }

    @Test
    @DisplayName("UT-SAW-05: 推荐供应商 — 有供应关系给供应商名, 没维护的如实说明 (采购数字专员 I)")
    @SuppressWarnings("unchecked")
    void recommendsMaintainedSupplierAndAdmitsWhenNone() throws Exception {
        Map<String, Object> w1 = new HashMap<>();
        w1.put("materialTypeId", "M1"); w1.put("materialName", "牛腱");
        w1.put("currentStock", 20.0); w1.put("safetyStock", 100.0); w1.put("unit", "kg");
        Map<String, Object> w2 = new HashMap<>(w1);
        w2.put("materialTypeId", "M2"); w2.put("materialName", "花椒");
        when(materialBatchService.assessLowStock(FACTORY_ID, null))
                .thenReturn(new LowStockAssessment(2, List.of(w1, w2), List.of()));

        com.cretas.aims.entity.SupplierMaterial link = new com.cretas.aims.entity.SupplierMaterial();
        link.setSupplierId("S1");
        link.setActive(true);
        link.setPreferred(true);
        link.setLeadTimeDays(3);
        when(supplierMaterialRepository.findByFactoryIdAndMaterialTypeIdOrderByActiveDescPreferredDescCreatedAtDesc(FACTORY_ID, "M1"))
                .thenReturn(List.of(link));
        com.cretas.aims.entity.Supplier supplier = new com.cretas.aims.entity.Supplier();
        supplier.setId("S1");
        supplier.setName("甲供应商");
        when(supplierRepository.findByIdAndFactoryId("S1", FACTORY_ID)).thenReturn(java.util.Optional.of(supplier));

        Map<String, Object> result = invoke("doExecute", FACTORY_ID, Map.of(), ctx());
        Map<String, Object> data = (Map<String, Object>) result.get("data");
        List<Map<String, Object>> warnings = (List<Map<String, Object>>) data.get("warnings");

        Map<String, Object> beef = warnings.get(0);
        assertEquals("甲供应商", ((Map<String, Object>) beef.get("recommendedSupplier")).get("name"));
        assertTrue(beef.get("displayHint").toString().contains("推荐供应商 甲供应商"));
        // 阴性对照: 没维护供应关系的原料不编供应商
        Map<String, Object> pepper = warnings.get(1);
        assertNull(pepper.get("recommendedSupplier"));
        assertTrue(pepper.get("supplierNote").toString().contains("还没有维护供应商"));
    }

    // ── helpers ──
    private Map<String, Object> ctx() {
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("factoryId", FACTORY_ID);
        ctx.put("userId", 1L);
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
