package com.cretas.aims.controller;

import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.UserModuleAccessService;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserModuleAccessActorIdentityContractTest {
    @Test
    void platformCollisionCannotUseSelfOrBorrowSystemGrant() {
        var service = mock(UserModuleAccessService.class);
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var controller = new UserModuleAccessController(service, users, permissions);
        User borrowed = new User();
        when(users.findById(42L)).thenReturn(Optional.of(borrowed));
        try (var scope = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 42L, "PLATFORM", "platform_admin"))) {
            assertThrows(BusinessException.class, () -> controller.get("F006", "42", 42L));
            assertThrows(BusinessException.class, () -> controller.get("F006", "99", 42L));
        }
        verifyNoInteractions(service);
        verify(users, never()).findById(42L);
    }

    @Test
    void factoryActorKeepsSelfAccessAndUsesOwnFactoryForOtherUsers() {
        var service = mock(UserModuleAccessService.class);
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var controller = new UserModuleAccessController(service, users, permissions);
        User user = new User();
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, "F006")).thenReturn(Optional.of(user));
        when(permissions.hasAnyPermission(user, "system:read", "system:read_write")).thenReturn(true);
        try (var scope = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F999", null))) {
            assertThrows(BusinessException.class, () -> controller.get("F999", "99", 42L));
        }
        try (var scope = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", null))) {
            assertNotNull(controller.get("F006", "42", 42L));
            assertNotNull(controller.get("F006", "99", 42L));
        }
        verify(service).listEffectiveAccess("F006", "42");
        verify(service).listEffectiveAccess("F006", "99");
        verify(users, never()).findById(42L);
    }
}
