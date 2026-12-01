package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.dto.customer.UpdateCustomerRequest;
import com.cretas.aims.dto.supplier.SupplierDTO;
import com.cretas.aims.dto.supplier.UpdateSupplierRequest;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Supplier;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.CreditStatus;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.mapper.SupplierMapper;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveSerializerModifier;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.SupplierService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * SEC-COUNTERPARTY-FIELDS-1202: the customer / supplier roster reads return {@code CustomerDTO} / {@code SupplierDTO}
 * whose credit and amount fields ({@code creditLimit}, {@code currentBalance}, {@code totalSales},
 * {@code averageOrderValue}, {@code totalAmount}), the derived {@code creditStatus} and the supplier's
 * {@code bankName} / {@code bankAccount} / {@code taxNumber} had no AR/AP check. They now follow the same
 * {@code ArApAmountAccess.counterpartyOrDenied(..).wholeFactory()} as {@code /{id}/statistics}; hidden fields come
 * back null with {@code arApAmountNotice}. Supplier reads have no roster gate (every factory role), so names stay.
 *
 * <p>Real HTTP request through MockMvc into the real controllers with the real {@link PermissionInterceptor},
 * {@link PriceFieldResponseAdvice}, {@link ArApAmountAccess} and a real {@link BusinessRowScope}; only data sources
 * (repositories, JDBC, services) are mocked.</p>
 */
class CounterpartyRosterFieldAccessContractTest {
    private static final String FACTORY = "B381-LOCAL";
    private static final String BASE = "/api/mobile/" + FACTORY;
    private static final List<String> SUPPLIER_READS = List.of("/suppliers?page=1&size=10", "/suppliers/S1",
            "/suppliers/active", "/suppliers/search?keyword=x", "/suppliers/by-material?materialType=x");
    private static final List<String> CUSTOMER_READS = List.of("/customers?page=1&size=10", "/customers/C1",
            "/customers/active", "/customers/search?keyword=x", "/customers/by-type?type=DEALER",
            "/customers/by-industry?industry=x", "/customers/vip");
    private static final List<String> SUPPLIER_HIDDEN =
            List.of("creditLimit", "currentBalance", "totalAmount", "bankName", "bankAccount", "taxNumber");
    private static final List<String> CUSTOMER_HIDDEN =
            List.of("creditLimit", "currentBalance", "creditStatus", "totalSales", "averageOrderValue");
    /** Not {@code @PriceSensitive}: only the AR/AP decision can hide them, so platform accounts must see them. */
    private static final List<String> SUPPLIER_UNPRICED = List.of("creditLimit", "bankName", "bankAccount", "taxNumber");
    private static final List<String> CUSTOMER_UNPRICED =
            List.of("creditLimit", "creditStatus", "totalSales", "averageOrderValue");

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final ObjectMapper reader = new ObjectMapper();
    private final CustomerService customers = mock(CustomerService.class);
    private final SupplierService suppliers = mock(SupplierService.class);
    private ArApAmountAccess amounts;
    private MockMvc mvc;
    private AuthenticatedActor sales;
    private AuthenticatedActor production;
    private AuthenticatedActor procurement;
    private AuthenticatedActor finance;
    private AuthenticatedActor operations;
    private AuthenticatedActor platform;

    @BeforeEach
    void setUp() {
        sales = actor(1L, "sales_manager");
        procurement = actor(2L, "procurement_manager");
        production = actor(3L, "production_manager");
        finance = actor(4L, "finance_manager");
        operations = actor(5L, "operations_coordinator");
        platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 900L, null, "platform_admin");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("ALL");
        var permissions = new PermissionServiceImpl();
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of(
                "sales_manager", Map.of("sales", "rw", "finance", "-"),
                "procurement_manager", Map.of("procurement", "rw", "finance", "-"),
                "production_manager", Map.of("sales", "-", "finance", "-"),
                "finance_manager", Map.of("finance", "rw"),
                // Roster reader (sales:read) outside the AR/AP amount grant list.
                "operations_coordinator", Map.of("sales", "r", "finance", "-")));
        var factoryPermissions = mock(FactoryModuleConfigRepository.class);
        when(factoryPermissions.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(factoryConfig));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryPermissions);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var scopes = new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc);
        amounts = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);
        var rowScope = new BusinessRowScope(scopes, jdbc);
        var json = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(new SimpleModule("price-sensitive")
                .setSerializerModifier(new PriceSensitiveSerializerModifier()));
        var priceAdvice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);

        // Fresh DTOs per call, as the mapper produces them.
        when(suppliers.getSupplierList(eq(FACTORY), any())).thenAnswer(i -> PageResponse.of(
                new ArrayList<>(List.of(supplierDto("S1", "供应商乙"))), 1, 10, 1L));
        when(suppliers.getSupplierById(FACTORY, "S1")).thenAnswer(i -> supplierDto("S1", "供应商乙"));
        when(suppliers.getActiveSuppliers(FACTORY)).thenAnswer(i -> List.of(supplierDto("S1", "供应商乙")));
        when(suppliers.searchSuppliersByName(FACTORY, "x")).thenAnswer(i -> List.of(supplierDto("S1", "供应商乙")));
        when(suppliers.getSuppliersByMaterialType(FACTORY, "x")).thenAnswer(i -> List.of(supplierDto("S1", "供应商乙")));
        when(customers.getCustomerList(eq(FACTORY), any(), any(), any(), any(), any())).thenAnswer(i -> PageResponse.of(
                new ArrayList<>(List.of(customerDto("C1", "客户甲", 1L))), 1, 10, 1L));
        when(customers.getCustomerById(FACTORY, "C1")).thenAnswer(i -> customerDto("C1", "客户甲", 1L));
        when(customers.getActiveCustomers(FACTORY)).thenAnswer(i -> List.of(customerDto("C1", "客户甲", 1L)));
        when(customers.searchCustomersByName(FACTORY, "x")).thenAnswer(i -> List.of(customerDto("C1", "客户甲", 1L)));
        when(customers.getCustomersByType(FACTORY, "DEALER")).thenAnswer(i -> List.of(customerDto("C1", "客户甲", 1L)));
        when(customers.getCustomersByIndustry(FACTORY, "x")).thenAnswer(i -> List.of(customerDto("C1", "客户甲", 1L)));
        when(customers.getVIPCustomers(eq(FACTORY), anyInt())).thenAnswer(i -> List.of(customerDto("C1", "客户甲", 1L)));

        var customerController = new CustomerController(customers, null, null, null);
        ReflectionTestUtils.setField(customerController, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(customerController, "counterpartyRowScope", rowScope);
        var supplierController = new SupplierController(suppliers, null, null, null, json);
        ReflectionTestUtils.setField(supplierController, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(supplierController, "counterpartyRowScope", rowScope);
        mvc = MockMvcBuilders.standaloneSetup(customerController, supplierController)
                .setControllerAdvice(priceAdvice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .build();
    }

    // ------------------------------------------------------------------ negatives

    @Test
    void supplierReadsHideAmountsBankAndTaxFromRolesWithoutWholeFactoryAmountScope() throws Exception {
        for (String url : SUPPLIER_READS) {
            assertHidden(only(call(url, production), "供应商乙"), SUPPLIER_HIDDEN, url + " production_manager");
            assertHidden(only(call(url, operations), "供应商乙"), SUPPLIER_HIDDEN, url + " operations_coordinator");
        }
    }

    @Test
    void customerReadsHideAmountsAndCreditStatusFromRosterAccountWithoutAmountGrant() throws Exception {
        for (String url : CUSTOMER_READS) {
            assertHidden(only(call(url, operations), "客户甲"), CUSTOMER_HIDDEN, url + " operations_coordinator");
        }
    }

    @Test
    void revokedAmountGrantHidesFieldsOnEveryRosterRead() throws Exception {
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        for (String url : SUPPLIER_READS) {
            assertHidden(only(call(url, sales), "供应商乙"), SUPPLIER_HIDDEN, url + " revoked sales");
            assertHidden(only(call(url, procurement), "供应商乙"), SUPPLIER_HIDDEN, url + " revoked procurement");
        }
        for (String url : CUSTOMER_READS) {
            assertHidden(only(call(url, sales), "客户甲"), CUSTOMER_HIDDEN, url + " revoked sales");
        }
    }

    @Test
    void selfScopedLedgerAccountGetsNoFactoryWideFields() throws Exception {
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("sales_manager"))).thenReturn("SELF");
        for (String url : SUPPLIER_READS) {
            assertHidden(only(call(url, sales), "供应商乙"), SUPPLIER_HIDDEN, url + " SELF sales");
        }
        for (String url : CUSTOMER_READS) {
            assertHidden(only(call(url, sales), "客户甲"), CUSTOMER_HIDDEN, url + " SELF sales");
        }
    }

    // ------------------------------------------------------------------ positives (review P3-4)

    @Test
    void wholeFactorySalesFinanceProcurementAndPlatformSeeEveryField() throws Exception {
        for (String url : SUPPLIER_READS) {
            for (AuthenticatedActor actor : List.of(sales, finance, procurement)) {
                assertShown(only(call(url, actor), "供应商乙"), SUPPLIER_HIDDEN, url + " " + actor.role());
            }
            assertShown(only(call(url, platform), "供应商乙"), SUPPLIER_UNPRICED, url + " platform");
        }
        for (String url : CUSTOMER_READS) {
            for (AuthenticatedActor actor : List.of(sales, finance)) {
                assertShown(only(call(url, actor), "客户甲"), CUSTOMER_HIDDEN, url + " " + actor.role());
            }
            assertShown(only(call(url, platform), "客户甲"), CUSTOMER_UNPRICED, url + " platform");
        }
    }

    @Test
    void customerRosterGateIsUnchangedForProductionRole() throws Exception {
        for (String url : CUSTOMER_READS) {
            assertThat(raw(url, production).getStatus()).as(url).isEqualTo(403);
        }
    }

    // ------------------------------------------------------------------ copy before null (review P3-1)

    @Test
    void hidingCopiesTheServiceObjectsSoTheNextPrivilegedCallStillSeesThem() throws Exception {
        var sharedCustomers = List.of(customerDto("C1", "客户甲", 1L));
        var sharedSuppliers = List.of(supplierDto("S1", "供应商乙"));
        when(customers.getActiveCustomers(FACTORY)).thenReturn(sharedCustomers);
        when(customers.getCustomersWithOutstandingBalance(FACTORY)).thenReturn(sharedCustomers);
        when(suppliers.getActiveSuppliers(FACTORY)).thenReturn(sharedSuppliers);
        when(suppliers.getSuppliersWithOutstandingBalance(FACTORY)).thenReturn(sharedSuppliers);

        for (String url : List.of("/customers/active", "/customers/outstanding-balance")) {
            assertHidden(only(call(url, operations), "客户甲"), CUSTOMER_HIDDEN, url + " first, unprivileged");
            assertShown(only(call(url, sales), "客户甲"), CUSTOMER_HIDDEN, url + " second, privileged");
        }
        for (String url : List.of("/suppliers/active", "/suppliers/outstanding-balance")) {
            assertHidden(only(call(url, production), "供应商乙"), SUPPLIER_HIDDEN, url + " first, unprivileged");
            assertShown(only(call(url, sales), "供应商乙"), SUPPLIER_HIDDEN, url + " second, privileged");
        }
        assertThat(sharedCustomers.get(0).getCreditLimit()).isEqualByComparingTo("200");
        assertThat(sharedSuppliers.get(0).getBankAccount()).isEqualTo("6222000011112222");
    }

    // ------------------------------------------------------------------ outstanding list (review P3-2)

    @Test
    void outstandingListSortsByNameWhenAmountsAreHiddenAndKeepsBalanceOrderOtherwise() throws Exception {
        // Repository order is balance DESC: Zeta 900, Other 500, Alpha 10.
        when(customers.getCustomersWithOutstandingBalance(FACTORY)).thenAnswer(i -> List.of(
                customerDto("C9", "Zeta", 1L), customerDto("C5", "Other", 99L), customerDto("C1", "Alpha", 1L)));
        when(suppliers.getSuppliersWithOutstandingBalance(FACTORY)).thenAnswer(i -> List.of(
                supplierDto("S9", "Zeta"), supplierDto("S5", "Other"), supplierDto("S1", "Alpha")));

        assertThat(names(call("/customers/outstanding-balance", sales))).containsExactly("Zeta", "Other", "Alpha");
        assertThat(names(call("/suppliers/outstanding-balance", sales))).containsExactly("Zeta", "Other", "Alpha");
        assertThat(names(call("/customers/outstanding-balance", operations))).containsExactly("Alpha", "Other", "Zeta");
        assertThat(names(call("/suppliers/outstanding-balance", production))).containsExactly("Alpha", "Other", "Zeta");
    }

    @Test
    void selfScopedAccountSeesOnlyItsOwnDebtorsOnTheOutstandingList() throws Exception {
        when(customers.getCustomersWithOutstandingBalance(FACTORY)).thenAnswer(i -> List.of(
                customerDto("C9", "Zeta", 1L), customerDto("C5", "Other", 99L), customerDto("C1", "Alpha", 1L)));
        assertThat(names(call("/customers/outstanding-balance", sales))).contains("Other");

        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("sales_manager"))).thenReturn("SELF");
        JsonNode body = call("/customers/outstanding-balance", sales);
        assertThat(names(body)).containsExactly("Alpha", "Zeta");
        for (JsonNode row : body.path("data")) assertHidden(row, CUSTOMER_HIDDEN, "SELF outstanding");
    }

    // ------------------------------------------------------------------ edit save-back

    @Test
    void unprivilegedSupplierEditCannotOverwriteHiddenCreditAndBankFields() throws Exception {
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        when(suppliers.updateSupplier(eq(FACTORY), eq("S1"), any())).thenAnswer(i -> supplierDto("S1", "供应商乙"));
        // What the RN SupplierManagementScreen sends after opening a row whose creditLimit came back null.
        String body = "{\"name\":\"供应商乙\",\"creditLimit\":0,\"bankName\":\"\",\"bankAccount\":\"\",\"taxNumber\":\"\"}";

        MockHttpServletResponse response = raw(put(BASE + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content(body), procurement);
        assertThat(response.getStatus()).as(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        assertHidden(reader.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("data"),
                SUPPLIER_HIDDEN, "PUT response, unprivileged writer");
        var sent = ArgumentCaptor.forClass(UpdateSupplierRequest.class);
        verify(suppliers).updateSupplier(eq(FACTORY), eq("S1"), sent.capture());
        assertThat(sent.getValue().getName()).isEqualTo("供应商乙");
        assertThat(sent.getValue().getCreditLimit()).isNull();
        assertThat(sent.getValue().getBankAccount()).isNull();

        // The real mapper writes nothing for those fields, so the stored values survive.
        var stored = new Supplier();
        stored.setCreditLimit(new BigDecimal("500"));
        stored.setBankName("工行");
        stored.setBankAccount("6222000011112222");
        stored.setTaxNumber("TAX-1");
        new SupplierMapper().updateEntity(stored, sent.getValue());
        assertThat(stored.getCreditLimit()).isEqualByComparingTo("500");
        assertThat(stored.getBankName()).isEqualTo("工行");
        assertThat(stored.getBankAccount()).isEqualTo("6222000011112222");
        assertThat(stored.getTaxNumber()).isEqualTo("TAX-1");
        assertThat(stored.getName()).isEqualTo("供应商乙");
    }

    @Test
    void privilegedSupplierEditStillWritesCreditLimit() throws Exception {
        when(suppliers.updateSupplier(eq(FACTORY), eq("S1"), any())).thenAnswer(i -> supplierDto("S1", "供应商乙"));
        MockHttpServletResponse response = raw(put(BASE + "/suppliers/S1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"creditLimit\":0,\"bankAccount\":\"6222\"}"), procurement);
        assertThat(response.getStatus()).isEqualTo(200);
        var sent = ArgumentCaptor.forClass(UpdateSupplierRequest.class);
        verify(suppliers).updateSupplier(eq(FACTORY), eq("S1"), sent.capture());
        assertThat(sent.getValue().getCreditLimit()).isEqualByComparingTo("0");
        assertThat(sent.getValue().getBankAccount()).isEqualTo("6222");
    }

    @Test
    void customerEditWithHiddenNullsLeavesStoredCreditFieldsAlone() {
        // web customers/list.vue skips null fields; RN CustomerManagementScreen never sends them.
        var stored = new Customer();
        stored.setCreditLimit(new BigDecimal("200"));
        stored.setCreditStatus(CreditStatus.WARNING);
        var request = new UpdateCustomerRequest();
        request.setName("客户甲");
        new CustomerMapper().updateEntity(stored, request);
        assertThat(stored.getCreditLimit()).isEqualByComparingTo("200");
        assertThat(stored.getCreditStatus()).isEqualTo(CreditStatus.WARNING);
    }

    // ------------------------------------------------------------------ helpers

    private static CustomerDTO customerDto(String id, String name, Long createdBy) {
        return CustomerDTO.builder().id(id).factoryId(FACTORY).name(name).createdBy(createdBy)
                .creditLimit(new BigDecimal("200")).currentBalance(new BigDecimal("42"))
                .creditStatus(CreditStatus.WARNING).totalSales(new BigDecimal("9000"))
                .averageOrderValue(new BigDecimal("300")).build();
    }

    private static SupplierDTO supplierDto(String id, String name) {
        return SupplierDTO.builder().id(id).factoryId(FACTORY).name(name)
                .creditLimit(new BigDecimal("300")).currentBalance(new BigDecimal("55"))
                .totalAmount(new BigDecimal("7000")).bankName("工行").bankAccount("6222000011112222")
                .taxNumber("TAX-1").build();
    }

    private static void assertHidden(JsonNode row, List<String> keys, String label) {
        for (String key : keys) {
            assertThat(row.path(key).isNull() || row.path(key).isMissingNode())
                    .as("%s: %s must be hidden: %s", label, key, row).isTrue();
        }
        assertThat(row.path("arApAmountNotice").asText()).as("%s: notice: %s", label, row).isNotBlank();
    }

    private static void assertShown(JsonNode row, List<String> keys, String label) {
        for (String key : keys) {
            assertThat(row.path(key).isNull() || row.path(key).isMissingNode())
                    .as("%s: %s must be visible: %s", label, key, row).isFalse();
        }
        assertThat(row.path("arApAmountNotice").isMissingNode()).as("%s: no notice: %s", label, row).isTrue();
    }

    private static JsonNode only(JsonNode body, String name) {
        List<JsonNode> rows = rows(body);
        assertThat(rows).as(body.toString()).hasSize(1);
        assertThat(rows.get(0).path("name").asText()).isEqualTo(name);
        return rows.get(0);
    }

    private static List<String> names(JsonNode body) {
        return rows(body).stream().map(row -> row.path("name").asText()).toList();
    }

    private static List<JsonNode> rows(JsonNode body) {
        assertThat(body.path("success").asBoolean()).as(body.toString()).isTrue();
        JsonNode data = body.path("data");
        JsonNode list = data.has("content") ? data.path("content") : data;
        List<JsonNode> out = new ArrayList<>();
        if (list.isArray()) list.forEach(out::add);
        else out.add(list);
        return out;
    }

    private JsonNode call(String url, AuthenticatedActor actor) throws Exception {
        MockHttpServletResponse response = raw(url, actor);
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(url + " " + actor.role() + " " + body).isEqualTo(200);
        return reader.readTree(body);
    }

    private MockHttpServletResponse raw(String url, AuthenticatedActor actor) throws Exception {
        return raw(get(BASE + url), actor);
    }

    private MockHttpServletResponse raw(MockHttpServletRequestBuilder request, AuthenticatedActor actor)
            throws Exception {
        MockHttpServletResponse response = mvc.perform(request.requestAttr("userId", actor.id())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
        System.out.println("ROSTER|" + actor.role() + "|" + response.getStatus() + "|"
                + response.getContentAsString(StandardCharsets.UTF_8));
        return response;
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
}
