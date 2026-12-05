package com.cretas.aims.controller;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.ModuleEnabledInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.UserModuleAccess;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.UserModuleAccessRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.service.OssService;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.UserModuleAccessServiceImpl;
import com.cretas.aims.utils.JwtUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SalesAttachmentUploadPermissionContractTest {
    private static final String FACTORY = "F006";
    private static final long USER_ID = 73L;
    private final JwtUtil jwt = mock(JwtUtil.class);
    private final UserRepository users = mock(UserRepository.class);
    private final OssService oss = mock(OssService.class);
    private final FactoryConfigService factoryConfig = mock(FactoryConfigService.class);
    private final UserModuleAccessRepository moduleAccess = mock(UserModuleAccessRepository.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        Factory factory = new Factory();
        factory.setId(FACTORY);
        factory.setIsActive(true);
        FactoryRepository factories = mock(FactoryRepository.class);
        when(factories.findById(FACTORY)).thenReturn(Optional.of(factory));
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "userRepository", users);
        ReflectionTestUtils.setField(auth, "factoryRepository", factories);
        var permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", mock(FactoryModuleConfigRepository.class));
        var mapper = new ObjectMapper();
        when(factoryConfig.isModuleEnabled(FACTORY, "finance_ar")).thenReturn(true);
        mvc = MockMvcBuilders.standaloneSetup(new FileUploadController(oss))
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, mapper),
                        new ModuleEnabledInterceptor(factoryConfig,
                                new UserModuleAccessServiceImpl(moduleAccess, permissions), users, mapper))
                .build();
    }

    @ParameterizedTest
    @CsvSource({"sales_manager,contract,contracts", "sales_manager,receipt,receipts",
            "finance_manager,receipt,receipts", "sales_manager,signature-photo,signatures"})
    void businessWriterCanUploadToTheirOwnDirectory(String role, String endpoint, String category) throws Exception {
        authenticate(role);
        if ("sales_manager".equals(role) && "receipt".equals(endpoint)) {
            var grant = new UserModuleAccess();
            grant.setAccessType(UserModuleAccess.AccessType.GRANT);
            when(moduleAccess.findActive(FACTORY, Long.toString(USER_ID), "finance_ar"))
                    .thenReturn(Optional.of(grant));
        }
        String directory = category + "/uploader/" + USER_ID;
        if ("signature-photo".equals(endpoint)) {
            when(oss.uploadImage(any(), eq(directory), eq(FACTORY))).thenReturn("stored-image");
        } else {
            when(oss.uploadFile(any(), eq(directory), eq(FACTORY))).thenReturn("stored-file");
        }
        mvc.perform(request(FACTORY, endpoint))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.url").value(
                        "signature-photo".equals(endpoint) ? "stored-image" : "stored-file"));
    }

    @Test
    void paymentEvidenceRequiresEnabledReceivablesAndAccountAccess() throws Exception {
        authenticate("sales_manager");
        mvc.perform(request(FACTORY, "receipt")).andExpect(status().isForbidden());
        authenticate("finance_manager");
        when(factoryConfig.isModuleEnabled(FACTORY, "finance_ar")).thenReturn(false);
        mvc.perform(request(FACTORY, "receipt")).andExpect(status().isBadRequest());
        verifyNoInteractions(oss);
    }

    @ParameterizedTest
    @CsvSource({"viewer,contract", "viewer,receipt", "viewer,signature-photo",
            "warehouse_manager,contract", "warehouse_worker,receipt", "warehouse_worker,signature-photo",
            "quality_inspector,contract", "quality_inspector,receipt", "quality_inspector,signature-photo",
            "production_manager,contract", "production_manager,receipt", "production_manager,signature-photo",
            "finance_manager,contract", "finance_manager,signature-photo"})
    void rolesWithoutTheCorrespondingWritePermissionCannotUpload(String role, String endpoint) throws Exception {
        authenticate(role);
        mvc.perform(request(FACTORY, endpoint)).andExpect(status().isForbidden());
        verifyNoInteractions(oss);
    }

    @ParameterizedTest
    @CsvSource({"sales_manager,contract", "finance_manager,receipt", "sales_manager,signature-photo"})
    void evenBusinessWritersCannotUploadAcrossFactories(String role, String endpoint) throws Exception {
        authenticate(role);
        mvc.perform(request("OTHER", endpoint)).andExpect(status().isForbidden());
        verifyNoInteractions(oss);
    }

    private void authenticate(String role) {
        User user = new User();
        user.setId(USER_ID);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findById(USER_ID)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(USER_ID, FACTORY)).thenReturn(Optional.of(user));
        when(jwt.validateToken("test-access")).thenReturn(true);
        when(jwt.getUserIdFromToken("test-access")).thenReturn(USER_ID);
        when(jwt.getUsernameFromToken("test-access")).thenReturn(role);
        when(jwt.getFactoryIdFromToken("test-access")).thenReturn(FACTORY);
        when(jwt.getRoleFromToken("test-access")).thenReturn(role);
    }

    private org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder request(
            String factory, String endpoint) {
        var request = multipart("/api/mobile/{factoryId}/upload/" + endpoint, factory)
                .file(new MockMultipartFile("file", "attachment.png", "image/png", new byte[] {1, 2}));
        request.header("Authorization", "Bearer test-access");
        return request;
    }
}
