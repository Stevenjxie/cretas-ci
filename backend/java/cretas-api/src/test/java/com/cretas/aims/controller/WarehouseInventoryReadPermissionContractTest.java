package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.mapper.MaterialBatchMapper;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.FactoryService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.inventory.WarehouseDocumentQuery;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.cretas.aims.utils.FactoryAccessValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WarehouseInventoryReadPermissionContractTest {
    private static final String FACTORY = "F1";
    private static final long USER_ID = 47L;
    private static final String WAREHOUSE = "warehouse-1";
    private static final String INVENTORY = "/api/mobile/" + FACTORY + "/inventory";

    private final UserRepository users = mock(UserRepository.class);
    private final FactoryWarehouseRepository warehouses = mock(FactoryWarehouseRepository.class);
    private final MaterialBatchRepository materials = mock(MaterialBatchRepository.class);
    private final FinishedGoodsBatchRepository finishedGoods = mock(FinishedGoodsBatchRepository.class);
    private final WarehouseDocumentQuery documents = mock(WarehouseDocumentQuery.class);
    private final FactoryModuleConfigRepository factoryConfig = mock(FactoryModuleConfigRepository.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        var permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryConfig);
        when(factoryConfig.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of());
        var controller = new WarehouseInventoryController(new FactoryAccessValidator(users),
                mock(FactoryService.class), materials, finishedGoods, warehouses,
                mock(MaterialBatchMapper.class), mock(MaterialBatchService.class), documents);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new PermissionInterceptor(permissions, users, new ObjectMapper()))
                .build();

        var warehouse = new FactoryWarehouse();
        warehouse.setId(WAREHOUSE);
        warehouse.setFactoryId(FACTORY);
        when(warehouses.findByIdAndFactoryIdAndDeletedAtIsNull(WAREHOUSE, FACTORY))
                .thenReturn(Optional.of(warehouse));
        when(warehouses.findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(FACTORY)).thenReturn(List.of(warehouse));
    }

    @ParameterizedTest
    @CsvSource({"/by-warehouse, 读取", "/warehouses, 读取 / 写入"})
    void deniesHrAdminBeforeReadingWarehouseData(String path, String actions) throws Exception {
        mvc.perform(asFactoryUser(path, "hr_admin"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("您的角色 [HR管理员] 在 [库存管理] 模块无 [" + actions + "] 权限"))
                .andExpect(jsonPath("$.actionHint", containsString("请联系工厂管理员")))
                .andExpect(jsonPath("$.meta.module").value("inventory"))
                .andExpect(jsonPath("$.meta.action").value("read"));
        verifyNoInteractions(warehouses, materials, finishedGoods, documents);
    }

    @Test
    void permitsInventoryWriterToListWarehouses() throws Exception {
        configureInventoryWriteOnly();
        mvc.perform(asFactoryUser("/warehouses", "hr_admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].id").value(WAREHOUSE));
        verify(warehouses).findByFactoryIdAndDeletedAtIsNullOrderByCodeAsc(FACTORY);
        verifyNoInteractions(materials, finishedGoods, documents);
    }

    @Test
    void deniesInventoryWriterBeforeQueryingStock() throws Exception {
        configureInventoryWriteOnly();
        mvc.perform(asFactoryUser("/by-warehouse", "hr_admin"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andExpect(jsonPath("$.message").value("您的角色 [HR管理员] 在 [库存管理] 模块无 [读取] 权限"))
                .andExpect(jsonPath("$.actionHint", containsString("请联系工厂管理员")))
                .andExpect(jsonPath("$.meta.module").value("inventory"))
                .andExpect(jsonPath("$.meta.action").value("read"));
        verifyNoInteractions(warehouses, materials, finishedGoods, documents);
    }

    @ParameterizedTest
    @ValueSource(strings = {"warehouse_manager", "factory_super_admin"})
    void permitsWarehouseManagerAndFactoryDirector(String role) throws Exception {
        mvc.perform(asFactoryUser("/by-warehouse", role))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.warehouseId").value(WAREHOUSE));
        mvc.perform(asFactoryUser("/warehouses", role))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data[0].id").value(WAREHOUSE));
        verify(materials).findByFactoryIdAndWarehouseId(FACTORY, WAREHOUSE);
        verify(finishedGoods).findByFactoryIdAndWarehouseId(FACTORY, WAREHOUSE);
    }

    private void configureInventoryWriteOnly() {
        var config = FactoryModuleConfig.builder()
                .roleModuleOverride(Map.of("hr_admin", Map.of("inventory", "w")))
                .build();
        when(factoryConfig.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(config));
    }

    private MockHttpServletRequestBuilder asFactoryUser(String path, String role) {
        var user = new User();
        user.setId(USER_ID);
        user.setFactoryId(FACTORY);
        user.setRoleCode(role);
        user.setIsActive(true);
        when(users.findByIdAndFactoryId(USER_ID, FACTORY)).thenReturn(Optional.of(user));
        return get(INVENTORY + path).param("warehouseId", WAREHOUSE)
                .requestAttr("userId", USER_ID)
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                        new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, USER_ID, FACTORY, role));
    }
}
