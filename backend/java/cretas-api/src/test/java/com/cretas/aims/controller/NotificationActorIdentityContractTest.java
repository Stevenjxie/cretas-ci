package com.cretas.aims.controller;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.entity.User;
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
                .header("Authorization", "Bearer " + platform)).andExpect(status().isForbidden());
        mvc.perform(get("/api/mobile/F006/notifications/unread-count").param("userId", "42")
                .header("Authorization", "Bearer " + other)).andExpect(status().isForbidden());
        verifyNoInteractions(notifications);
        mvc.perform(get("/api/mobile/F006/notifications/unread-count").param("userId", "42")
                .header("Authorization", "Bearer " + factory)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(3));
        verify(notifications).countUnreadForUser("F006", 42L, "warehouse_manager");
    }
}
