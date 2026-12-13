package com.cretas.aims.controller;

import com.cretas.aims.entity.User;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.security.InsightPriceAccess;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InternalPriceSpecContractTest {
    private final UserRepository users = mock(UserRepository.class);
    private final FactoryThresholdRepository rows = mock(FactoryThresholdRepository.class);
    private final PermissionServiceImpl permissions = new PermissionServiceImpl();
    private final InternalPermissionCheckController controller = new InternalPermissionCheckController(permissions, users);

    InternalPriceSpecContractTest() {
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ReflectionTestUtils.setField(permissions, "userRepository", users);
        ReflectionTestUtils.setField(permissions, "thresholdResolver", new ThresholdResolverServiceImpl(rows));
        ReflectionTestUtils.setField(controller, "insightPrices", new InsightPriceAccess(users, new PriceVisibility(permissions)));
    }

    private void configure(String suffix, String value) {
        String key = ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW + suffix;
        FactoryThreshold row = new FactoryThreshold();
        row.setFactoryId("F_A");
        row.setThresholdKey(key);
        row.setThresholdValue(value);
        row.setEnabled(true);
        when(rows.findByFactoryIdAndThresholdKey("F_A", key)).thenReturn(Optional.of(row));
    }

    private boolean allowed(long id, String role) {
        User user = new User();
        user.setId(id);
        user.setRoleCode(role);
        user.setFactoryId("F_A");
        user.setIsActive(true);
        when(users.findByIdAndFactoryId(id, "F_A")).thenReturn(Optional.of(user));
        var response = controller.insightPriceView("F_A", id, role, "PRICE");
        assertEquals(200, response.getStatusCode().value());
        assertEquals("PRICE", response.getHeaders().getFirst("X-Insight-Price-Spec"));
        return response.getBody().getData().get("allowed");
    }

    @Test
    void defaultsAndIdentity() {
        assertTrue(allowed(1, "dispatcher"));
        assertFalse(allowed(2, "warehouse_manager"));
        assertFalse(controller.insightPriceView("F_A", 1L, "finance_manager", "PRICE").getBody().getData().get("allowed"));
        assertFalse(controller.insightPriceView("F_B", 1L, "dispatcher", "PRICE").getBody().getData().get("allowed"));
        assertEquals(400, controller.insightPriceView("F_A", 1L, "dispatcher", "UNKNOWN").getStatusCode().value());
    }

    @Test
    void configuredRoleReplacesDefaults() {
        configure("", "warehouse_manager");
        assertTrue(allowed(1, "warehouse_manager"));
        assertFalse(allowed(2, "dispatcher"));
    }

    @Test
    void personalGrantIsScopedToUser() {
        configure("_users", "42");
        assertTrue(allowed(42, "warehouse_manager"));
        assertFalse(allowed(43, "warehouse_manager"));
    }
}
