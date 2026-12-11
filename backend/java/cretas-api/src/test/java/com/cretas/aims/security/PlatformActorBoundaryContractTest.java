package com.cretas.aims.security;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.controller.platform.PlatformRolePermissionController;
import com.cretas.aims.controller.WarehouseInventoryController;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.mapper.MaterialBatchMapper;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.entity.PlatformAdmin;
import com.cretas.aims.entity.enums.PlatformRole;
import com.cretas.aims.entity.enums.Status;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.entity.permission.PlatformRolePermissionAudit;
import com.cretas.aims.exception.AuthorizationException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.*;
import com.cretas.aims.repository.permission.*;
import com.cretas.aims.service.*;
import com.cretas.aims.service.permission.PlatformRolePermissionWriteService;
import com.cretas.aims.utils.FactoryAccessValidator;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PlatformActorBoundaryContractTest {
    private final UserRepository users = mock(UserRepository.class);
    private final PlatformAdminRepository admins = mock(PlatformAdminRepository.class);
    private final FactoryRepository factories = mock(FactoryRepository.class);
    private final PlatformRolePermissionRepository rows = mock(PlatformRolePermissionRepository.class);
    private final PlatformRolePermissionAuditRepository audits = mock(PlatformRolePermissionAuditRepository.class);
    private final JwtUtil jwt = mock(JwtUtil.class);
    private final FactoryWarehouseRepository warehouseRepo = mock(FactoryWarehouseRepository.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        JwtAuthInterceptor interceptor = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(interceptor, "jwtUtil", jwt);
        ReflectionTestUtils.setField(interceptor, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(interceptor, "userRepository", users);
        ReflectionTestUtils.setField(interceptor, "factoryRepository", factories);
        when(jwt.validateToken(anyString())).thenReturn(true);
        when(jwt.getUserIdFromToken(anyString())).thenReturn(42L);
        when(jwt.getFactoryIdFromToken(anyString())).thenReturn("PLATFORM");
        when(jwt.getRoleFromToken(anyString())).thenReturn("warehouse_manager");
        User user = new User(); user.setId(42L); user.setFactoryId("PLATFORM"); user.setIsActive(true); user.setFullName("Factory Person");
        user.setRoleCode("warehouse_manager");
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, "PLATFORM")).thenReturn(Optional.of(user));
        var permissionService = mock(PermissionService.class);
        when(permissionService.hasAnyPermission(any(User.class), eq("inventory:read"))).thenReturn(true);
        var write = new PlatformRolePermissionWriteService(rows, audits, permissionService);
        when(rows.save(any(PlatformRolePermission.class))).thenAnswer(i -> i.getArgument(0));
        when(audits.save(any(PlatformRolePermissionAudit.class))).thenAnswer(i -> i.getArgument(0));
        PlatformAdmin admin = new PlatformAdmin(); admin.setId(42L); admin.setRealName("Platform Person"); admin.setStatus(Status.active); admin.setPlatformRole(PlatformRole.super_admin);
        when(admins.findById(42L)).thenReturn(Optional.of(admin));
        var controller = new PlatformRolePermissionController(rows, write, admins);
        var warehouse = new FactoryWarehouse(); warehouse.setCode("WH"); warehouse.setName("Warehouse");
        when(warehouseRepo.findByIdAndFactoryIdAndDeletedAtIsNull(anyString(), anyString()))
                .thenReturn(Optional.of(warehouse));
        var factoryService = mock(FactoryService.class);
        when(factoryService.getAccessibleFactoryIds("PLATFORM"))
                .thenThrow(new ResourceNotFoundException("组织不存在，ID: PLATFORM"));
        var inventory = new WarehouseInventoryController(new FactoryAccessValidator(users), factoryService,
                mock(MaterialBatchRepository.class), mock(FinishedGoodsBatchRepository.class), warehouseRepo,
                mock(MaterialBatchMapper.class), mock(MaterialBatchService.class),
                mock(com.cretas.aims.service.inventory.WarehouseDocumentQuery.class));
        mvc = MockMvcBuilders.standaloneSetup(controller, inventory).setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(interceptor, new PermissionInterceptor(permissionService, users,
                        new com.fasterxml.jackson.databind.ObjectMapper())).build();
    }

    @Test
    void collidingPlatformIdWritesTypedAuditWithoutFactoryLookup() throws Exception {
        when(jwt.isExplicitPlatformToken("platform")).thenReturn(true);
        when(jwt.getRoleFromToken("platform")).thenReturn("platform_admin");
        mvc.perform(put("/api/platform/role-permissions/operator/warehouse?level=r")
                .header("Authorization", "Bearer platform")).andExpect(status().isOk());
        var capture = org.mockito.ArgumentCaptor.forClass(PlatformRolePermissionAudit.class);
        verify(audits).save(capture.capture());
        assertThat(capture.getValue().getChangedBy()).isEqualTo(42L);
        assertThat(capture.getValue().getReason()).isEqualTo("PLATFORM_ADMIN:42:Platform Person");
        assertThat(capture.getValue().getChangedByRole()).isEqualTo("super_admin");
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .writeValueAsString(capture.getValue())).doesNotContain("Factory Person");
        verify(users, never()).findById(anyLong());
    }

    @Test
    void blankRealNameUsesPlatformUsernameForAudit() throws Exception {
        when(jwt.isExplicitPlatformToken("platform")).thenReturn(true);
        when(jwt.getRoleFromToken("platform")).thenReturn("super_admin");
        PlatformAdmin admin = new PlatformAdmin(); admin.setId(42L); admin.setRealName("  ");
        admin.setUsername("platform-login"); admin.setStatus(Status.active); admin.setPlatformRole(PlatformRole.super_admin);
        when(admins.findById(42L)).thenReturn(Optional.of(admin));
        mvc.perform(put("/api/platform/role-permissions/operator/warehouse?level=r")
                .header("Authorization", "Bearer platform")).andExpect(status().isOk());
        var capture = org.mockito.ArgumentCaptor.forClass(PlatformRolePermissionAudit.class);
        verify(audits).save(capture.capture());
        assertThat(capture.getValue().getReason()).isEqualTo("PLATFORM_ADMIN:42:platform-login");
        verify(users, never()).findById(anyLong());
    }

    @Test
    void disabledOrDemotedPlatformAdminCannotWrite() throws Exception {
        when(jwt.isExplicitPlatformToken("platform")).thenReturn(true);
        when(jwt.getRoleFromToken("platform")).thenReturn("super_admin");
        PlatformAdmin admin = new PlatformAdmin(); admin.setId(42L); admin.setRealName("Platform Person");
        admin.setPlatformRole(PlatformRole.super_admin); admin.setStatus(Status.inactive);
        when(admins.findById(42L)).thenReturn(Optional.of(admin));
        mvc.perform(put("/api/platform/role-permissions/operator/warehouse?level=r")
                .header("Authorization", "Bearer platform")).andExpect(status().isForbidden());
        admin.setStatus(Status.active); admin.setPlatformRole(PlatformRole.auditor);
        mvc.perform(put("/api/platform/role-permissions/operator/warehouse?level=r")
                .header("Authorization", "Bearer platform")).andExpect(status().isForbidden());
        when(admins.findById(42L)).thenReturn(Optional.empty());
        mvc.perform(put("/api/platform/role-permissions/operator/warehouse?level=r")
                .header("Authorization", "Bearer platform")).andExpect(status().isForbidden());
        verify(rows, never()).save(any());
        verifyNoInteractions(audits);
    }

    @Test
    void factoryActorCannotWritePlatformPermissions() throws Exception {
        mvc.perform(put("/api/platform/role-permissions/operator/warehouse?level=r")
                .header("Authorization", "Bearer factory")).andExpect(status().isForbidden());
        verifyNoInteractions(audits);
    }

    @Test
    void jwtDeniesPlatformNamedFactoryAcrossTenants() throws Exception {
        mvc.perform(get("/api/mobile/F002/inventory/by-warehouse?warehouseId=wh").header("Authorization", "Bearer factory"))
                .andExpect(status().isForbidden());
    }

    @Test
    void validatorDeniesPlatformNamedFactoryAcrossTenants() throws Exception {
        mvc.perform(get("/api/mobile/PLATFORM/inventory/by-warehouse?warehouseId=wh&targetFactoryId=F002")
                .header("Authorization", "Bearer factory")).andExpect(status().isForbidden());
        mvc.perform(get("/api/mobile/PLATFORM/inventory/by-warehouse?warehouseId=wh")
                .header("Authorization", "Bearer factory")).andExpect(status().isOk());
    }

    @Test
    void typedPlatformAuditorPassesTenantCheckButCannotReadInventory() throws Exception {
        when(jwt.isExplicitPlatformToken("platform")).thenReturn(true);
        when(jwt.getRoleFromToken("platform")).thenReturn("auditor");
        // JWT 识别平台身份，库存模块权限闸拒绝审计员读取工厂业务数据。
        mvc.perform(get("/api/mobile/F002/inventory/by-warehouse?warehouseId=wh")
                .header("Authorization", "Bearer platform")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("该平台角色无权访问工厂业务权限"));
        mvc.perform(get("/api/mobile/PLATFORM/inventory/by-warehouse?warehouseId=wh&targetFactoryId=F002")
                .header("Authorization", "Bearer platform")).andExpect(status().isForbidden());
        verify(users, never()).findById(anyLong());
        verifyNoInteractions(warehouseRepo);
    }

    @Test
    void typedPlatformStillCrossesFactories() throws Exception {
        when(jwt.isExplicitPlatformToken("platform")).thenReturn(true);
        when(jwt.getRoleFromToken("platform")).thenReturn("platform_admin");
        mvc.perform(get("/api/mobile/F002/inventory/by-warehouse?warehouseId=wh").header("Authorization", "Bearer platform"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/mobile/PLATFORM/inventory/by-warehouse?warehouseId=wh&targetFactoryId=F002").header("Authorization", "Bearer platform"))
                .andExpect(status().isOk());
        verify(warehouseRepo, times(2)).findByIdAndFactoryIdAndDeletedAtIsNull("wh", "F002");
    }

    @Test
    void superAdminCrossesFactories() throws Exception {
        when(jwt.isExplicitPlatformToken("platform")).thenReturn(true);
        when(jwt.getRoleFromToken("platform")).thenReturn("super_admin");
        mvc.perform(get("/api/mobile/PLATFORM/inventory/by-warehouse?warehouseId=wh&targetFactoryId=F002")
                .header("Authorization", "Bearer platform")).andExpect(status().isOk());
        verify(warehouseRepo).findByIdAndFactoryIdAndDeletedAtIsNull("wh", "F002");
    }

    @Test
    void platformBypassDoesNotBypassWarehouseOwnership() throws Exception {
        when(jwt.isExplicitPlatformToken("platform")).thenReturn(true);
        when(jwt.getRoleFromToken("platform")).thenReturn("super_admin");
        when(warehouseRepo.findByIdAndFactoryIdAndDeletedAtIsNull("other-wh", "F002"))
                .thenReturn(Optional.empty());
        mvc.perform(get("/api/mobile/PLATFORM/inventory/by-warehouse?warehouseId=other-wh&targetFactoryId=F002")
                .header("Authorization", "Bearer platform")).andExpect(status().isForbidden());
        verify(warehouseRepo).findByIdAndFactoryIdAndDeletedAtIsNull("other-wh", "F002");
    }

    @Test
    void platformAdminsListTargetFactoryWarehouses() throws Exception {
        when(jwt.isExplicitPlatformToken("platform")).thenReturn(true);
        for (String role : java.util.List.of("super_admin", "platform_admin", "developer")) {
            when(jwt.getRoleFromToken("platform")).thenReturn(role);
            mvc.perform(get("/api/mobile/PLATFORM/inventory/warehouses?targetFactoryId=F002")
                    .header("Authorization", "Bearer platform")).andExpect(status().isOk());
        }
        verify(warehouseRepo, times(3)).findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc("F002");
        verify(users, never()).findById(anyLong());
    }

    @Test
    void auditorAndFactoryActorCannotListTargetFactoryWarehouses() throws Exception {
        when(jwt.isExplicitPlatformToken("platform")).thenReturn(true);
        when(jwt.getRoleFromToken("platform")).thenReturn("auditor");
        mvc.perform(get("/api/mobile/PLATFORM/inventory/warehouses?targetFactoryId=F002")
                .header("Authorization", "Bearer platform")).andExpect(status().isForbidden());
        verify(users, never()).findById(anyLong());
        mvc.perform(get("/api/mobile/PLATFORM/inventory/warehouses?targetFactoryId=F002")
                .header("Authorization", "Bearer factory")).andExpect(status().isForbidden());
        verify(warehouseRepo, never()).findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(anyString());
    }

    @Test
    void ordinaryFactoryUserRetainsOwnFactoryAccess() throws Exception {
        User user = new User(); user.setId(42L); user.setFactoryId("F001"); user.setIsActive(true);
        user.setRoleCode("warehouse_manager");
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, "F001")).thenReturn(Optional.of(user));
        when(jwt.getFactoryIdFromToken("factory")).thenReturn("F001");
        mvc.perform(get("/api/mobile/F001/inventory/by-warehouse?warehouseId=wh").header("Authorization", "Bearer factory"))
                .andExpect(status().isOk());
    }

    @Test
    void validatorSeparatesPlatformAndFactoryIdentityNamespaces() {
        var validator = new FactoryAccessValidator(users);
        User collision = new User(); collision.setId(42L); collision.setFactoryId("F001");
        when(users.findById(42L)).thenReturn(Optional.of(collision));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 42L, "PLATFORM", "super_admin"))) {
            assertThatCode(() -> validator.validateAccess("F001", 42L)).doesNotThrowAnyException();
        }
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 42L, "PLATFORM", "auditor"))) {
            assertThatThrownBy(() -> validator.validateAccess("F001", 42L))
                    .isInstanceOf(AuthorizationException.class).hasMessage("无权访问该工厂数据");
        }
        verify(users, never()).findById(anyLong());
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F001", "operator"))) {
            assertThatCode(() -> validator.validateAccess("F001", 42L)).doesNotThrowAnyException();
            assertThatThrownBy(() -> validator.validateAccess("F002", 42L))
                    .isInstanceOf(AuthorizationException.class).hasMessage("无权访问该工厂数据");
        }
    }
}
