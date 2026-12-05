package com.cretas.aims.controller;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.dto.listsummary.ListSummaryResponse;
import com.cretas.aims.entity.Attachment;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.AttachmentRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AttachmentPermissionResolver;
import com.cretas.aims.security.AttachmentRecordReadAccess;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.attachment.AttachmentService;
import com.cretas.aims.service.listsummary.ListSummaryService;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BareIdentityHttpEntryContractTest {
    @Test
    void jwtCollisionCannotBorrowSummaryOrDownloadPermissions() throws Exception {
        var jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-contract-secret-for-bare-identity-20261205");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var users = mock(UserRepository.class);
        var user = new User();
        user.setId(42L); user.setFactoryId("F006"); user.setIsActive(true); user.setRoleCode("warehouse_manager");
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, "F006")).thenReturn(Optional.of(user));
        var permissions = mock(PermissionService.class);
        when(permissions.hasAnyPermission(eq(user), any(String[].class))).thenReturn(true);
        var jwtGuard = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(jwtGuard, "jwtUtil", jwt);
        ReflectionTestUtils.setField(jwtGuard, "userRepository", users);
        ReflectionTestUtils.setField(jwtGuard, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(jwtGuard, "tokenBlacklistService", mock(TokenBlacklistService.class));
        var summaries = mock(ListSummaryService.class);
        when(summaries.computeSummary(eq("F006"), eq("inventory"), any())).thenReturn(
                ListSummaryResponse.builder().entityType("inventory").stats(List.of()).build());
        var attachments = mock(AttachmentService.class);
        var attachment = new Attachment();
        attachment.setId("A1"); attachment.setFactoryId("F006"); attachment.setEntityType(Attachment.EntityType.SHIPMENT);
        when(attachments.getById("F006", "A1")).thenReturn(attachment);
        when(attachments.generateDownloadUrl("F006", "A1")).thenReturn("https://example.invalid/download");
        var attachmentController = new AttachmentController(attachments, new AttachmentPermissionResolver(permissions, users), mock(AttachmentRepository.class));
        var recordAccess = mock(AttachmentRecordReadAccess.class);
        ReflectionTestUtils.setField(attachmentController, "attachmentRecordAccess", recordAccess);
        var mvc = MockMvcBuilders.standaloneSetup(new ListSummaryController(summaries, permissions, users), attachmentController)
                .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(jwtGuard).build();
        String platform = "Bearer " + jwt.generatePlatformToken(42L, "platform", "platform_admin");
        String factory = "Bearer " + jwt.generateToken(42L, "F006", "factory", "warehouse_manager");
        mvc.perform(post("/api/mobile/F006/list-summary/inventory").header("Authorization", platform).contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/mobile/F006/attachments/A1/download").header("Authorization", platform))
                .andExpect(status().isUnauthorized());
        verify(summaries, never()).computeSummary(any(), any(), any());
        verify(attachments, never()).generateDownloadUrl(any(), any());
        mvc.perform(post("/api/mobile/F006/list-summary/inventory").header("Authorization", factory).contentType("application/json").content("{}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/mobile/F006/attachments/A1/download").header("Authorization", factory))
                .andExpect(status().isFound());
        verify(recordAccess).require("F006", attachment);
        user.setFactoryId("F999");
        String otherFactory = "Bearer " + jwt.generateToken(42L, "F999", "other", "warehouse_manager");
        mvc.perform(post("/api/mobile/F999/list-summary/inventory").header("Authorization", otherFactory).contentType("application/json").content("{}"))
                .andExpect(status().isUnauthorized());
    }
}
