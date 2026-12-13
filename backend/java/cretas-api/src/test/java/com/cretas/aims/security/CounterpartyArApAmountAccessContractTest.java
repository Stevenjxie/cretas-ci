package com.cretas.aims.security;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.controller.CustomerController;
import com.cretas.aims.controller.CustomerCreditController;
import com.cretas.aims.controller.SupplierAdmissionController;
import com.cretas.aims.controller.SupplierController;
import com.cretas.aims.dto.customer.CreditStatusDTO;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.Supplier;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.SupplierAdmissionRuleService;
import com.cretas.aims.service.SupplierService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.crm.CustomerCreditCheckService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class CounterpartyArApAmountAccessContractTest {
    private static final String FACTORY = "B381-LOCAL";
    private static final String ROOT = "/api/mobile/" + FACTORY;
    private static final String CUSTOMERS = ROOT + "/customers/C1/statistics";
    private static final String SUPPLIERS = ROOT + "/suppliers/S1/statistics";
    private static final String ADMISSION = ROOT + "/supplier-admission/report/S1";
    private static final String CREDIT = ROOT + "/customers/C1/credit-status";
    private static final String NOTICE = "没有查看往来金额的权限";

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final BusinessRowScope rowScope = mock(BusinessRowScope.class);
    private MockMvc mvc;
    private AuthenticatedActor sales;
    private AuthenticatedActor procurement;
    private AuthenticatedActor denied;

    @BeforeEach
    void setUp() {
        sales = actor(1L, "sales_manager");
        procurement = actor(2L, "procurement_manager");
        // Keeps the existing procurement:price:view whitelist but has no finance or balance permission.
        denied = actor(3L, "production_manager");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("ALL");
        var permissions = new PermissionServiceImpl();
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of(
                "sales_manager", Map.of("sales", "rw", "finance", "-"),
                "procurement_manager", Map.of("procurement", "rw", "finance", "-"),
                "production_manager", Map.of("finance", "-"),
                "cashier", Map.of("sales", "r", "finance", "-"),
                "finance_manager", Map.of("finance", "r", "sales", "r", "procurement", "r")));
        var factoryPermissions = mock(FactoryModuleConfigRepository.class);
        when(factoryPermissions.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(factoryConfig));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryPermissions);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var scopes = new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc);
        var amounts = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);
        var json = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(new SimpleModule("price-sensitive")
                .setSerializerModifier(new PriceSensitiveSerializerModifier()));
        var priceAdvice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);

        var customers = mock(CustomerService.class);
        var suppliers = mock(SupplierService.class);
        var supplierRepository = mock(SupplierRepository.class);
        var admissionService = mock(SupplierAdmissionRuleService.class);
        var creditService = mock(CustomerCreditCheckService.class);
        var supplier = new Supplier();
        supplier.setId("S1");
        supplier.setName("Local supplier");
        supplier.setCreditLimit(amount("200"));
        supplier.setCurrentBalance(amount("78"));
        when(supplierRepository.findByIdAndFactoryId("S1", FACTORY)).thenReturn(Optional.of(supplier));
        when(admissionService.evaluateAdmission(FACTORY, supplier)).thenReturn(
                SupplierAdmissionRuleService.AdmissionEvaluationResult.builder().admitted(true).build());
        when(customers.getCustomerStatistics(FACTORY, "C1")).thenReturn(Map.of(
                "customerId", "C1", "totalOrders", 3L, "creditLimit", amount("200"),
                "currentBalance", amount("42"), "creditAvailable", amount("158"),
                "pendingCollection", amount("41"), "receivedAmount", amount("91")));
        when(suppliers.getSupplierStatistics(FACTORY, "S1")).thenReturn(Map.of(
                "supplierId", "S1", "totalOrders", 4L, "creditLimit", amount("200"),
                "currentBalance", amount("78"), "pendingPayable", amount("77"), "paidAmount", amount("92")));
        when(creditService.checkCreditAvailable(eq(FACTORY), eq("C1"), any())).thenReturn(
                CreditStatusDTO.builder().creditLimit(amount("200")).used(amount("42")).available(amount("158"))
                        .utilizationRate(amount("0.21")).suggestedAction("Available ¥158").exceeds(true).build());

        var customer = new CustomerController(customers, null, null, null);
        var supplierController = new SupplierController(suppliers, null, null, null, json);
        var admission = new SupplierAdmissionController(admissionService, supplierRepository);
        for (Object controller : new Object[]{customer, supplierController, admission}) {
            ReflectionTestUtils.setField(controller, "arApAmountAccess", amounts);
        }
        for (Object controller : new Object[]{customer, supplierController}) {
            ReflectionTestUtils.setField(controller, "counterpartyRowScope", rowScope);
        }
        mvc = MockMvcBuilders.standaloneSetup(customer, supplierController, admission,
                        new CustomerCreditController(creditService, amounts))
                .setControllerAdvice(priceAdvice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .build();
    }

    @Test
    void purchasePriceAloneDoesNotRevealBalancesOverHttp() throws Exception {
        var permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        org.assertj.core.api.Assertions.assertThat(permissions.hasPermission(users.findById(denied.id()).orElseThrow(), "procurement:price:view")).isTrue();
        assertHiddenBalances(call(denied, CUSTOMERS).andExpect(status().isOk()), "currentBalance");
        assertHiddenBalances(call(denied, SUPPLIERS).andExpect(status().isOk()), "currentBalance");
    }

    @Test
    void financeReadAloneCannotSeeCustomerOrSupplierBalances() throws Exception {
        var finance = actor(5L, "finance_manager");
        revokeSupplementalRoles();
        assertHiddenBalances(call(finance, CUSTOMERS).andExpect(status().isOk()), "currentBalance");
        assertHiddenBalances(call(finance, SUPPLIERS).andExpect(status().isOk()), "currentBalance");
    }

    @Test
    void cashierSeesBalancesWithoutPurchasePriceAndRevocationMasksThem() throws Exception {
        var cashier = actor(4L, "cashier");
        call(cashier, CUSTOMERS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentBalance").value(42));
        var permissions = new PermissionServiceImpl();
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        org.assertj.core.api.Assertions.assertThat(new PriceVisibility(permissions).canViewPurchasePrices(
                users.findById(4L).orElseThrow())).isFalse();
        revokeSupplementalRoles();
        assertHiddenBalances(call(cashier, CUSTOMERS).andExpect(status().isOk()), "currentBalance");
    }

    @Test
    void customerStatisticsKeepsSalesBalancesAndHidesAmountsAfterRevocation() throws Exception {
        call(sales, CUSTOMERS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentBalance").value(42))
                .andExpect(jsonPath("$.data.creditAvailable").value(158))
                .andExpect(jsonPath("$.data.pendingCollection").value(41));

        revokeSupplementalRoles();
        var hidden = call(sales, CUSTOMERS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalOrders").value(3));
        assertHiddenBalances(hidden, "currentBalance", "creditLimit", "creditAvailable",
                "pendingCollection", "receivedAmount");
    }

    @Test
    void supplierStatisticsKeepsProcurementBalancesAndHidesAmountsAfterRevocation() throws Exception {
        call(procurement, SUPPLIERS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentBalance").value(78))
                .andExpect(jsonPath("$.data.pendingPayable").value(77));

        revokeSupplementalRoles();
        var hidden = call(procurement, SUPPLIERS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.totalOrders").value(4));
        assertHiddenBalances(hidden, "currentBalance", "creditLimit", "pendingPayable", "paidAmount");
    }

    @Test
    void supplierAdmissionKeepsProcurementBalancesAndHidesAmountsFromOtherRoles() throws Exception {
        call(procurement, ADMISSION).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.supplier.currentBalance").value(78));
        call(denied, ADMISSION).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.supplier.id").value("S1"))
                .andExpect(jsonPath("$.data.admissionEvaluation.admitted").value(true))
                .andExpect(jsonPath("$.data.supplier.currentBalance").doesNotExist())
                .andExpect(jsonPath("$.data.supplier.creditLimit").doesNotExist())
                .andExpect(jsonPath("$.data.arApAmountNotice").value(NOTICE));
    }

    @Test
    void customerCreditKeepsSalesBalancesAndHidesAmountsFromOtherRoles() throws Exception {
        call(sales, CREDIT).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.used").value(42))
                .andExpect(jsonPath("$.data.available").value(158));
        call(denied, CREDIT).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(NOTICE))
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    @Test
    void creditPrecheckKeepsItsBooleanOnlyResponseAndRequiresEntry() throws Exception {
        var reader = actor(4L, "finance_manager");
        revokeSupplementalRoles();
        var masked = call(reader, CREDIT + "?requestedAmount=170").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.exceeds").value(true));
        assertHiddenBalances(masked, "creditLimit", "used", "available", "suggestedAction");
        call(reader, CREDIT).andExpect(jsonPath("$.data.exceeds").doesNotExist());
    }

    @Test
    void creditPrecheckPreservesAuthorizedAndDeniedResponses() throws Exception {
        call(sales, CREDIT + "?requestedAmount=170").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.exceeds").value(true))
                .andExpect(jsonPath("$.data.used").doesNotExist())
                .andExpect(jsonPath("$.data.suggestedAction").doesNotExist());
        call(denied, CREDIT + "?requestedAmount=170").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(NOTICE));
    }

    @Test
    void aRestrictedLedgerScopeCannotSeeTheWholeCounterpartyBalance() throws Exception {
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("sales_manager"))).thenReturn("SELF");
        when(rowScope.recordCreatorIds(FACTORY)).thenReturn(List.of(sales.id()));
        call(sales, CUSTOMERS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.arApAmountNotice").value("没有查看全厂往来余额的权限"))
                .andExpect(jsonPath("$.data.currentBalance").doesNotExist())
                .andExpect(jsonPath("$.data.pendingCollection").value(41));

        when(rowScope.recordCreatorIds(FACTORY)).thenReturn(List.of(sales.id(), denied.id()));
        call(sales, CUSTOMERS).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.arApAmountNotice").value("没有查看全厂往来余额的权限"))
                .andExpect(jsonPath("$.data.currentBalance").doesNotExist())
                .andExpect(jsonPath("$.data.pendingCollection").doesNotExist());
    }

    private void revokeSupplementalRoles() {
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
    }

    private void assertHiddenBalances(ResultActions result, String... keys) throws Exception {
        for (String key : keys) {
            result.andExpect(jsonPath("$.data." + key).doesNotExist());
        }
        result.andExpect(jsonPath("$.data.arApAmountNotice").value(NOTICE));
    }

    private ResultActions call(AuthenticatedActor actor, String url) throws Exception {
        return mvc.perform(get(url).requestAttr("userId", actor.id())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor));
    }

    private AuthenticatedActor actor(long id, String role) {
        var user = new User();
        user.setId(id);
        user.setRoleCode(role);
        user.setFactoryId(FACTORY);
        user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, FACTORY)).thenReturn(Optional.of(user));
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, FACTORY, role);
    }

    private static BigDecimal amount(String value) {
        return new BigDecimal(value);
    }
}
