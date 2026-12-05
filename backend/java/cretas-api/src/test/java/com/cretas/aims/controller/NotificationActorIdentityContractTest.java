package com.cretas.aims.controller;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.Notification;
import org.springframework.data.domain.PageImpl;
import java.util.List;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.NotificationRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class NotificationActorIdentityContractTest {
    @Test
    void jwtIdentityCannotBorrowRoleForNotifications() throws Exception {
        var jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-notification-contract-secret-20261205");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var users = mock(UserRepository.class);
        var notifications = mock(NotificationRepository.class);
        var row = new User();
        row.setId(42L); row.setFactoryId("F006"); row.setIsActive(true); row.setRoleCode("warehouse_manager");
        when(users.findById(42L)).thenReturn(Optional.of(row));
        when(users.findByIdAndFactoryId(42L, "F006")).thenReturn(Optional.of(row));
        when(notifications.countUnreadForUser("F006", 42L, "warehouse_manager")).thenReturn(3L);
        when(notifications.countUnreadForUser("F006", 42L, "")).thenReturn(2L);
        var self = new Notification(); self.setId(1L); self.setUserId(42L);
        var broadcast = new Notification(); broadcast.setId(2L);
        var targeted = new Notification(); targeted.setId(3L); targeted.setTargetRole("warehouse_manager");
        when(notifications.findForUserUnreadFirst(eq("F006"), eq(42L), eq(""), any()))
                .thenReturn(new PageImpl<>(List.of(self, broadcast)));
        when(notifications.findForUserUnreadFirst(eq("F006"), eq(42L), eq("warehouse_manager"), any()))
                .thenReturn(new PageImpl<>(List.of(self, broadcast, targeted)));
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        var mvc = MockMvcBuilders.standaloneSetup(new NotificationController(notifications, users))
                .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(auth).build();
        String platform = jwt.generatePlatformToken(42L, "platform", "platform_admin");
        String factory = jwt.generateToken(42L, "F006", "factory", "warehouse_manager");
        String other = jwt.generateToken(42L, "F999", "other", "warehouse_manager");
        mvc.perform(get("/api/mobile/F006/notifications/unread-count").param("userId", "42")
                .header("Authorization", "Bearer " + platform)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(2));
        clearInvocations(notifications);
        mvc.perform(get("/api/mobile/F006/notifications/unread-count").param("userId", "42")
                .header("Authorization", "Bearer " + other)).andExpect(status().isUnauthorized());
        verifyNoInteractions(notifications);
        mvc.perform(get("/api/mobile/F006/notifications").param("userId", "42")
                .header("Authorization", "Bearer " + platform)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(2))
                .andExpect(jsonPath("$.data.content[0].id").value(1))
                .andExpect(jsonPath("$.data.content[1].id").value(2));
        mvc.perform(get("/api/mobile/F006/notifications").param("userId", "42")
                .header("Authorization", "Bearer " + factory)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(3))
                .andExpect(jsonPath("$.data.content[2].id").value(3));
        mvc.perform(get("/api/mobile/F006/notifications/unread-count").param("userId", "42")
                .header("Authorization", "Bearer " + factory)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(3));
        verify(notifications).countUnreadForUser("F006", 42L, "warehouse_manager");
    }
    @Test
    void platformActorWithMatchingFactoryCannotBorrowRole() throws Exception {
        var users = mock(UserRepository.class);
        var notifications = mock(NotificationRepository.class);
        var row = new User();
        row.setId(42L); row.setFactoryId("F006"); row.setRoleCode("warehouse_manager");
        when(users.findByIdAndFactoryId(42L, "F006")).thenReturn(Optional.of(row));
        var self = new Notification(); self.setId(1L); self.setUserId(42L);
        var broadcast = new Notification(); broadcast.setId(2L);
        var targeted = new Notification(); targeted.setId(3L); targeted.setTargetRole("warehouse_manager");
        when(notifications.findForUserUnreadFirst(eq("F006"), eq(42L), eq(""), any()))
                .thenReturn(new PageImpl<>(List.of(self, broadcast)));
        when(notifications.findForUserUnreadFirst(eq("F006"), eq(42L), eq("warehouse_manager"), any()))
                .thenReturn(new PageImpl<>(List.of(self, broadcast, targeted)));
        when(notifications.countUnreadForUser("F006", 42L, "")).thenReturn(2L);
        var mvc = MockMvcBuilders.standaloneSetup(new NotificationController(notifications, users)).build();
        var platform = new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.PLATFORM_ADMIN, 42L, "F006", "platform_admin");
        var factory = new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 42L, "F006", "warehouse_manager");

        mvc.perform(get("/api/mobile/F006/notifications").param("userId", "42")
                .requestAttr(com.cretas.aims.security.AuthenticatedActor.REQUEST_ATTRIBUTE, platform))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content.length()").value(2))
                .andExpect(jsonPath("$.data.content[0].id").value(1))
                .andExpect(jsonPath("$.data.content[1].id").value(2));
        mvc.perform(get("/api/mobile/F006/notifications/unread-count").param("userId", "42")
                .requestAttr(com.cretas.aims.security.AuthenticatedActor.REQUEST_ATTRIBUTE, platform))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.count").value(2));
        verify(notifications).countUnreadForUser("F006", 42L, "");
        verify(notifications, never()).countUnreadForUser("F006", 42L, "warehouse_manager");
        verify(users, never()).findByIdAndFactoryId(42L, "F006");

        mvc.perform(get("/api/mobile/F006/notifications").param("userId", "42")
                .requestAttr(com.cretas.aims.security.AuthenticatedActor.REQUEST_ATTRIBUTE, factory))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content.length()").value(3))
                .andExpect(jsonPath("$.data.content[2].id").value(3));
    }
}
