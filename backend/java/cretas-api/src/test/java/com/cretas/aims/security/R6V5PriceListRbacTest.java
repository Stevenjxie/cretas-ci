package com.cretas.aims.security;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.controller.inventory.PriceListController;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Keeps the catalog, single-price sales lookup, and write guards separate at the HTTP entry. */
@DisplayName("R6 V5 — price-list endpoint permission boundaries")
class R6V5PriceListRbacTest {

    @Test
    @DisplayName("PriceListController class requires purchase or sales module read")
    void priceListController_isAnnotatedClassLevel() {
        RequirePermission anno = PriceListController.class.getAnnotation(RequirePermission.class);
        assertNotNull(anno,
                "@RequirePermission must be present at class level — see R31 audit "
                        + "(docs/qa-audits/2026-05-12-r31-6-vulnerable-prod-verify.md). "
                        + "Removing the gate re-opens warehouse_mgr1 full-price-book leak.");

        assertArrayEquals(new String[]{PriceSensitive.PURCHASE, PriceSensitive.SALES}, anno.value());
        assertTrue(anno.configuredPriceRead());

        assertFalse(anno.requireAll(),
                "requireAll should remain default (false) — only one permission is declared");
    }

    @Test
    @DisplayName("Read endpoints inherit class-level gate; write methods keep tighter sales/finance gate")
    void readsInheritClassWritesKeepTighterGate() throws Exception {
        // Reads: no method-level annotation → class-level applies
        List<Method> readMethods = List.of(
                PriceListController.class.getDeclaredMethod(
                        "listPriceLists", String.class, int.class, int.class),
                PriceListController.class.getDeclaredMethod(
                        "getEffective", String.class),
                PriceListController.class.getDeclaredMethod(
                        "getPriceList", String.class, String.class)
        );
        for (Method m : readMethods) {
            RequirePermission methodAnno = m.getAnnotation(RequirePermission.class);
            if (methodAnno != null) {
                assertArrayEquals(new String[]{PriceSensitive.PURCHASE, PriceSensitive.SALES}, methodAnno.value(), m.getName());
                assertTrue(methodAnno.configuredPriceRead(), m.getName());
            }
        }
        Method lookup = PriceListController.class.getDeclaredMethod(
                "lookupPrice", String.class, String.class, String.class);
        var lookupPermission = lookup.getAnnotation(RequirePermission.class);
        var lookupScope = lookup.getAnnotation(PriceScope.class);
        assertNotNull(lookupPermission);
        assertNotNull(lookupScope);
        assertArrayEquals(new String[]{PriceSensitive.SALES}, lookupPermission.value());
        assertTrue(lookupPermission.configuredPriceRead());
        assertEquals(PriceSensitive.SALES, lookupScope.value());

        // Writes: pre-existing method-level annotation (sales:read_write OR finance:read_write)
        // overrides class. Verify warehouse_manager would still fail (only has sales:read).
        Method create = PriceListController.class.getDeclaredMethod(
                "createPriceList", String.class, String.class,
                com.cretas.aims.dto.inventory.CreatePriceListRequest.class);
        RequirePermission createAnno = create.getAnnotation(RequirePermission.class);
        assertNotNull(createAnno, "createPriceList must keep its method-level write gate");
        var createPerms = Arrays.asList(createAnno.value());
        assertTrue(createPerms.contains("sales:read_write") || createPerms.contains("finance:read_write"),
                "createPriceList write gate must include sales:read_write OR finance:read_write");
    }
}
