package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.sales.OperationalQuoteRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * B009: /reference-data/customers 列表与详情走与客户档案 GET /customers 相同的权限码。
 * 真实 {@link PermissionInterceptor} + 真实 {@link PermissionServiceImpl} (空配置 → 兜底矩阵)。
 */
@DisplayName("B009 reference-data customers require the customer roster permission")
class ReferenceDataCustomerPermissionContractTest {

    private static final String FACTORY = "F_A";

    private final UserRepository users = mock(UserRepository.class);
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final SupplierRepository suppliers = mock(SupplierRepository.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        Customer c = new Customer();
        c.setId("C-1");
        c.setFactoryId(FACTORY);
        c.setName("客户甲");
        c.setCustomerCode("C001");
        c.setContactPerson("联系人甲");
        when(customers.findByFactoryIdAndIsActiveTrue(eq(FACTORY), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(c)));
        when(customers.findById("C-1")).thenReturn(Optional.of(c));
        when(suppliers.findByFactoryIdAndIsActiveTrue(eq(FACTORY), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of()));

        ReferenceDataController controller = new ReferenceDataController(users, customers, suppliers,
                mock(ProductTypeRepository.class), mock(RawMaterialTypeRepository.class),
                mock(OperationalQuoteRepository.class), mock(SalesOrderRepository.class),
                mock(PurchaseOrderRepository.class), mock(MaterialBatchRepository.class),
                mock(PriceMaskResolver.class));

        PermissionServiceImpl permissions = new PermissionServiceImpl();
        PermissionRepositoryFixtures.installSuccessfulEmpty(permissions);
        PermissionInterceptor interceptor = new PermissionInterceptor(permissions, users, new ObjectMapper());
        mvc = MockMvcBuilders.standaloneSetup(controller).addInterceptors(interceptor).build();
    }

    private MvcResult call(String path, String role) throws Exception {
        User u = new User();
        u.setId(5L);
        u.setFactoryId(FACTORY);
        u.setRoleCode(role);
        u.setIsActive(true);
        when(users.findById(5L)).thenReturn(Optional.of(u));
        return mvc.perform(get("/api/mobile/" + FACTORY + "/reference-data" + path).requestAttr("userId", 5L))
                .andReturn();
    }

    @ParameterizedTest
    @ValueSource(strings = {"warehouse_worker", "operator", "quality_inspector"})
    @DisplayName("roles without sales/finance read get an explicit 403 on list and detail; repository untouched")
    void rolesWithoutRosterPermissionAreForbidden(String role) throws Exception {
        MvcResult list = call("/customers", role);
        MvcResult detail = call("/customers/C-1", role);
        assertThat(list.getResponse().getStatus()).as(list.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(detail.getResponse().getStatus()).isEqualTo(403);
        assertThat(list.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("客户甲").doesNotContain("联系人甲");
        assertThat(detail.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).doesNotContain("客户甲");
        verify(customers, never()).findByFactoryIdAndIsActiveTrue(eq(FACTORY), any(Pageable.class));
        verify(customers, never()).findById("C-1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"sales_manager", "finance_manager"})
    @DisplayName("negative control: roster roles still read the dropdown and the detail")
    void rosterRolesStillRead(String role) throws Exception {
        MvcResult list = call("/customers", role);
        MvcResult detail = call("/customers/C-1", role);
        assertThat(list.getResponse().getStatus()).as(list.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).isEqualTo(200);
        assertThat(list.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("客户甲");
        assertThat(detail.getResponse().getStatus()).isEqualTo(200);
        assertThat(detail.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("客户甲");
    }

    @ParameterizedTest
    @ValueSource(strings = {"warehouse_worker", "warehouse_manager"})
    @DisplayName("warehouse roles keep the supplier dropdown (supplier archive reads are open too)")
    void warehouseKeepsSupplierDropdown(String role) throws Exception {
        assertThat(call("/suppliers", role).getResponse().getStatus()).isEqualTo(200);
    }
}
