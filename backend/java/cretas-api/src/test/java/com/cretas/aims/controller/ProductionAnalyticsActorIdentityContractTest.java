package com.cretas.aims.controller;

import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.impl.ProductionAnalyticsServiceImpl;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ProductionAnalyticsActorIdentityContractTest {
    @Test
    void costVisibilityUsesTypedFactoryIdentity() {
        var plans = mock(ProductionPlanRepository.class);
        var mobile = mock(MobileService.class);
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var controller = new ProductionAnalyticsController(mock(ProductionAnalyticsServiceImpl.class), plans, mobile, users, permissions);
        var tokenUser = new UserDTO();
        tokenUser.setId(42L);
        when(mobile.getUserFromToken("token")).thenReturn(tokenUser);
        var user = new User();
        user.setId(42L);
        user.setFactoryId("F006");
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, "F006")).thenReturn(Optional.of(user));
        when(permissions.hasPermission(user, "finance:read")).thenReturn(true);
        var plan = new ProductionPlan();
        plan.setEstimatedLaborCost(BigDecimal.TEN);
        when(plans.findByFactoryId("F006")).thenReturn(List.of(plan));
        try (var scope = AuthenticatedActor.trustedAsyncScope(new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 42L, "PLATFORM", "platform_admin"))) {
            assertNull(controller.getBudgetVsActual("F006", null, null, "Bearer token").getData().get(0).get("estimatedLaborCost"));
        }
        try (var scope = AuthenticatedActor.trustedAsyncScope(new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F999", null))) {
            assertNull(controller.getBudgetVsActual("F006", null, null, "Bearer token").getData().get(0).get("estimatedLaborCost"));
        }
        try (var scope = AuthenticatedActor.trustedAsyncScope(new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", null))) {
            assertEquals(BigDecimal.TEN, controller.getBudgetVsActual("F006", null, null, "Bearer token").getData().get(0).get("estimatedLaborCost"));
        }
        verify(users, never()).findById(42L);
    }
}
