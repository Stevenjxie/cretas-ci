package com.cretas.aims.controller.inventory;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SalesFinanceActorIdentityContractTest extends SalesControllerFinanceReviewListPermissionTest {
    @Test
    void mismatchedActorFactoryCannotUseReviewPermissionWhenControllerIsCalledDirectly() {
        User row = new User();
        row.setId(41L);
        row.setFactoryId("F006");
        lenient().when(userRepository.findByIdAndFactoryId(41L, "F006")).thenReturn(Optional.of(row));
        lenient().when(permissionService.hasPermission(row, PermissionServiceImpl.FINANCE_REVIEW_VIEW_PERMISSION)).thenReturn(true);
        when(mobileService.getUserFromToken("token")).thenReturn(UserDTO.builder().id(41L).build());
        try (var scope = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(
                new com.cretas.aims.security.AuthenticatedActor(
                        com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 41L, "F999", null))) {
            org.junit.jupiter.api.Assertions.assertEquals(403,
                    org.junit.jupiter.api.Assertions.assertThrows(com.cretas.aims.exception.BusinessException.class,
                            () -> buildController().listOrdersByStatus("F006",
                                    com.cretas.aims.entity.enums.SalesOrderStatus.PENDING_FINANCE_REVIEW,
                                    null, null, null, 1, 20, "Bearer token")).getCode());
        }
        verifyNoInteractions(salesService);
    }

    @Test
    void otherFactoryUserWithSameIdIsNotUsedForReview() {
        User row = new User();
        row.setId(41L);
        row.setFactoryId("F-OTHER");
        lenient().when(userRepository.findById(41L)).thenReturn(Optional.of(row));
        when(mobileService.getUserFromToken("token")).thenReturn(UserDTO.builder().id(41L).build());
        try (var scope = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(
                new com.cretas.aims.security.AuthenticatedActor(
                        com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, 41L, "F006", null))) {
            org.junit.jupiter.api.Assertions.assertEquals(403,
                    org.junit.jupiter.api.Assertions.assertThrows(com.cretas.aims.exception.BusinessException.class,
                            () -> buildController().listOrdersByStatus("F006",
                                    com.cretas.aims.entity.enums.SalesOrderStatus.PENDING_FINANCE_REVIEW,
                                    null, null, null, 1, 20, "Bearer token")).getCode());
        }
        verifyNoInteractions(salesService);
    }

    @Test
    void realJwtPlatformCollisionIsDeniedAndFactoryUserIsAllowed() throws Exception {
        var jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-contract-secret-for-sales-actor-identity-20261205");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "userRepository", userRepository);
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        var mvc = MockMvcBuilders.standaloneSetup(buildController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(auth, new PermissionInterceptor(permissionService, userRepository, new ObjectMapper()))
                .build();
        User row = new User();
        row.setId(41L);
        row.setFactoryId("F006");
        row.setIsActive(true);
        row.setRoleCode("finance_manager");
        when(userRepository.findById(41L)).thenReturn(Optional.of(row));
        when(userRepository.findByIdAndFactoryId(41L, "F006")).thenReturn(Optional.of(row));
        when(permissionService.hasPermission(row, PermissionServiceImpl.FINANCE_REVIEW_VIEW_PERMISSION)).thenReturn(true);
        when(permissionService.hasAnyPermission(eq(row), any(String[].class))).thenReturn(true);
        String platform = jwt.generatePlatformToken(41L, "platform", "super_admin");
        String factory = jwt.generateToken(41L, "F006", "finance", "finance_manager");
        when(mobileService.getUserFromToken(platform)).thenReturn(UserDTO.builder().id(41L).factoryId("F006").build());
        when(mobileService.getUserFromToken(factory)).thenReturn(UserDTO.builder().id(41L).factoryId("F006").build());
        mvc.perform(get("/api/mobile/F006/sales/orders/by-status").param("status", "PENDING_FINANCE_REVIEW")
                .header("Authorization", "Bearer " + platform)).andExpect(status().isForbidden());
        String other = jwt.generateToken(41L, "F999", "other", "finance_manager");
        mvc.perform(get("/api/mobile/F006/sales/orders/by-status").param("status", "PENDING_FINANCE_REVIEW")
                .header("Authorization", "Bearer " + other)).andExpect(status().isUnauthorized());
        verify(mobileService, never()).getUserFromToken(other);
        verifyNoInteractions(salesService);
        mvc.perform(get("/api/mobile/F006/sales/orders/by-status").param("status", "PENDING_FINANCE_REVIEW")
                .header("Authorization", "Bearer " + factory)).andExpect(status().isOk());
        verify(salesService, atLeastOnce()).searchSalesOrders(any(), any(), any(), any(), any(), anyInt(), anyInt());
    }
}
