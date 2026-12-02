package com.cretas.aims.controller;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.impl.crm.CustomerActiveTool;
import com.cretas.aims.ai.tool.impl.crm.CustomerByTypeTool;
import com.cretas.aims.ai.tool.impl.crm.CustomerListTool;
import com.cretas.aims.ai.tool.impl.crm.CustomerSearchTool;
import com.cretas.aims.ai.tool.impl.crm.SupplierActiveTool;
import com.cretas.aims.ai.tool.impl.crm.SupplierByCategoryTool;
import com.cretas.aims.ai.tool.impl.crm.SupplierListTool;
import com.cretas.aims.ai.tool.impl.crm.SupplierRankingTool;
import com.cretas.aims.ai.tool.impl.crm.SupplierSearchTool;
import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.dto.customer.UpdateCustomerRequest;
import com.cretas.aims.dto.common.ImportResult;
import com.cretas.aims.dto.supplier.SupplierBankAccountDTO;
import com.cretas.aims.dto.supplier.SupplierDTO;
import com.cretas.aims.dto.supplier.SupplierImportConfirmResultDTO;
import com.cretas.aims.dto.user.UserDTO;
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
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.SupplierService;
import com.cretas.aims.service.supplier.SupplierImportService;
import com.cretas.aims.service.supplier.SupplierProfileService;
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
import org.springframework.mock.web.MockMultipartFile;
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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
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
            "/suppliers/active", "/suppliers/search?keyword=x", "/suppliers/by-material?materialType=x",
            // review P2-1: material -> suppliers reverse lookup returned the full SupplierDTO with no check
            "/raw-material-types/M1/suppliers");
    /** Sub-ledger bank account: everything that identifies or describes the account. */
    private static final List<String> BANK_HIDDEN =
            List.of("accountName", "bankName", "branchName", "accountNumber", "notes");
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
    private final MobileService mobile = mock(MobileService.class);
    private final PriceMaskResolver priceMask = mock(PriceMaskResolver.class);
    private final SupplierImportService supplierImports = mock(SupplierImportService.class);
    private final SupplierProfileService profiles = mock(SupplierProfileService.class);
    private BusinessRowScope rowScope;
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
        rowScope = new BusinessRowScope(scopes, jdbc);
        var json = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(new SimpleModule("price-sensitive")
                .setSerializerModifier(new PriceSensitiveSerializerModifier()));
        var priceAdvice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);

        // Fresh DTOs per call, as the mapper produces them.
        when(suppliers.getSupplierList(eq(FACTORY), any())).thenAnswer(i -> PageResponse.of(
                new ArrayList<>(List.of(supplierDto("S1", "供应商乙"))), 1, 10, 1L));
        when(suppliers.getSupplierById(FACTORY, "S1")).thenAnswer(i -> supplierDto("S1", "供应商乙"));
        // mutable like the real service (Collectors.toList): SupplierRankingTool sorts it in place
        when(suppliers.getActiveSuppliers(FACTORY)).thenAnswer(i -> new ArrayList<>(List.of(supplierDto("S1", "供应商乙"))));
        when(suppliers.getSuppliersByMaterialTypeId(FACTORY, "M1")).thenAnswer(i -> List.of(supplierDto("S1", "供应商乙")));
        when(customers.getCustomerListInActorScope(eq(FACTORY), any())).thenAnswer(i -> PageResponse.of(
                new ArrayList<>(List.of(customerDto("C1", "客户甲", 1L))), 1, 10, 1L));
        when(customers.searchCustomersInActorScope(FACTORY, "x")).thenAnswer(i -> List.of(customerDto("C1", "客户甲", 1L)));
        when(profiles.listBankAccounts(FACTORY, "S1")).thenAnswer(i -> List.of(bankDto()));
        when(profiles.saveBankAccount(eq(FACTORY), eq("S1"), any())).thenAnswer(i -> List.of(bankDto()));
        when(profiles.deleteBankAccount(FACTORY, "S1", "B1")).thenAnswer(i -> List.of(bankDto()));
        when(mobile.getUserFromToken(anyString())).thenReturn(UserDTO.builder().id(1L).build());
        when(suppliers.exportSupplierList(eq(FACTORY), any(Boolean.class))).thenReturn(new byte[] {1});
        when(customers.exportCustomerList(eq(FACTORY), any(Boolean.class))).thenReturn(new byte[] {1});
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

        var customerController = new CustomerController(customers, mobile, priceMask, null);
        ReflectionTestUtils.setField(customerController, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(customerController, "counterpartyRowScope", rowScope);
        var supplierController = new SupplierController(suppliers, mobile, priceMask, supplierImports, json);
        ReflectionTestUtils.setField(supplierController, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(supplierController, "counterpartyRowScope", rowScope);
        var profileController = new SupplierProfileController(profiles);
        ReflectionTestUtils.setField(profileController, "arApAmountAccess", amounts);
        var materialController = new RawMaterialTypeController(null, null, suppliers, null);
        ReflectionTestUtils.setField(materialController, "arApAmountAccess", amounts);
        mvc = MockMvcBuilders.standaloneSetup(customerController, supplierController, profileController,
                        materialController)
                .setControllerAdvice(priceAdvice, new GlobalExceptionHandler())
                .setMessageConverters(new org.springframework.http.converter.ByteArrayHttpMessageConverter(),
                        new MappingJackson2HttpMessageConverter(json))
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
    void unprivilegedSupplierEditCannotOverwriteHiddenBankFields() throws Exception {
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
        // SEC-CREDIT-WRITE-AMOUNT-1202: the credit limit is no longer dropped silently here; it reaches the service,
        // whose CounterpartyAmountWriteGate refuses a changed value with 403 and lets an unchanged one through
        // (property proven on the real service in CounterpartyAmountWriteGateContractTest).
        assertThat(sent.getValue().getCreditLimit()).isEqualByComparingTo("0");
        assertThat(sent.getValue().getBankAccount()).isNull();

        // The real mapper writes nothing for the bank / tax fields, so the stored values survive.
        var stored = new Supplier();
        stored.setBankName("工行");
        stored.setBankAccount("6222000011112222");
        stored.setTaxNumber("TAX-1");
        new SupplierMapper().updateEntity(stored, sent.getValue());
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

    // ------------------------------------------------------------------ follow-up: bank accounts (review P2-2)

    @Test
    void bankAccountListHidesAccountFieldsWithoutWholeFactoryAmountScope() throws Exception {
        for (AuthenticatedActor actor : List.of(production, operations)) {
            assertHidden(onlyBank(call("/suppliers/S1/bank-accounts", actor)), BANK_HIDDEN, "bank list " + actor.role());
        }
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("finance_manager"))).thenReturn("SELF");
        assertHidden(onlyBank(call("/suppliers/S1/bank-accounts", finance)), BANK_HIDDEN, "bank list SELF finance");
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        assertHidden(onlyBank(call("/suppliers/S1/bank-accounts", procurement)), BANK_HIDDEN, "bank list revoked");
    }

    @Test
    void bankAccountListShowsAccountFieldsToWholeFactoryRolesAndPlatform() throws Exception {
        for (AuthenticatedActor actor : List.of(sales, finance, procurement, platform)) {
            JsonNode row = onlyBank(call("/suppliers/S1/bank-accounts", actor));
            assertShown(row, BANK_HIDDEN, "bank list " + actor.role());
            assertThat(row.path("accountNumber").asText()).isEqualTo("6222000011112222");
        }
    }

    @Test
    void bankAccountWritesAreRefusedWithoutWholeFactoryAmountScope() throws Exception {
        String body = "{\"accountName\":\"乙公司\",\"bankName\":\"工行\",\"accountNumber\":\"6222999000111\",\"isPrimary\":true}";
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        assertThat(raw(post(BASE + "/suppliers/S1/bank-accounts").contentType(MediaType.APPLICATION_JSON)
                .content(body), procurement).getStatus()).as("POST revoked procurement").isEqualTo(403);
        assertThat(raw(delete(BASE + "/suppliers/S1/bank-accounts/B1"), procurement).getStatus())
                .as("DELETE revoked procurement").isEqualTo(403);
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn(null);
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("finance_manager"))).thenReturn("SELF");
        assertThat(raw(post(BASE + "/suppliers/S1/bank-accounts").contentType(MediaType.APPLICATION_JSON)
                .content(body), finance).getStatus()).as("POST SELF finance").isEqualTo(403);
        assertThat(raw(delete(BASE + "/suppliers/S1/bank-accounts/B1"), finance).getStatus())
                .as("DELETE SELF finance").isEqualTo(403);
        // The refused writes never reach the service, so the main-record payment account mirror is untouched.
        verify(profiles, never()).saveBankAccount(anyString(), anyString(), any());
        verify(profiles, never()).deleteBankAccount(anyString(), anyString(), anyString());
    }

    @Test
    void bankAccountWritesStillWorkForWholeFactoryProcurementAndFinance() throws Exception {
        String body = "{\"accountName\":\"乙公司\",\"bankName\":\"工行\",\"accountNumber\":\"6222999000111\",\"isPrimary\":true}";
        JsonNode saved = reader.readTree(okBody(raw(post(BASE + "/suppliers/S1/bank-accounts")
                .contentType(MediaType.APPLICATION_JSON).content(body), procurement)));
        assertShown(onlyBank(saved), BANK_HIDDEN, "POST procurement");
        JsonNode deleted = reader.readTree(okBody(raw(delete(BASE + "/suppliers/S1/bank-accounts/B1"), finance)));
        assertShown(onlyBank(deleted), BANK_HIDDEN, "DELETE finance");
        verify(profiles).saveBankAccount(eq(FACTORY), eq("S1"), any());
        verify(profiles).deleteBankAccount(FACTORY, "S1", "B1");
    }

    // ------------------------------------------------------------------ follow-up: Excel export

    @Test
    void exportMasksAmountColumnsForCallersWhoCannotSeeThemInJson() throws Exception {
        when(priceMask.shouldMaskPrice(anyString())).thenReturn(false);
        okBody(raw(get(BASE + "/customers/export").header("Authorization", "Bearer t"), operations));
        verify(customers).exportCustomerList(FACTORY, true);
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        okBody(raw(get(BASE + "/suppliers/export").header("Authorization", "Bearer t"), procurement));
        verify(suppliers).exportSupplierList(FACTORY, true);
        verify(customers, never()).exportCustomerList(FACTORY, false);
        verify(suppliers, never()).exportSupplierList(FACTORY, false);
    }

    @Test
    void exportKeepsAmountColumnsForWholeFactoryRoles() throws Exception {
        when(priceMask.shouldMaskPrice(anyString())).thenReturn(false);
        okBody(raw(get(BASE + "/customers/export").header("Authorization", "Bearer t"), sales));
        okBody(raw(get(BASE + "/suppliers/export").header("Authorization", "Bearer t"), procurement));
        verify(customers).exportCustomerList(FACTORY, false);
        verify(suppliers).exportSupplierList(FACTORY, false);
    }

    // ------------------------------------------------------------------ follow-up: import + write responses (review P3)

    @Test
    void importAndWriteResponsesHideFieldsFromWritersWithoutWholeFactoryScope() throws Exception {
        stubWrites();
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        for (var entry : writeCalls().entrySet()) {
            boolean supplier = entry.getKey().contains("supplier");
            JsonNode body = reader.readTree(okBody(raw(entry.getValue(), supplier ? procurement : sales)));
            assertHidden(only(importRows(body), supplier ? "供应商乙" : "客户甲"),
                    supplier ? SUPPLIER_HIDDEN : CUSTOMER_HIDDEN, entry.getKey() + " revoked");
        }
    }

    @Test
    void importAndWriteResponsesKeepFieldsForWholeFactoryWriters() throws Exception {
        stubWrites();
        for (var entry : writeCalls().entrySet()) {
            boolean supplier = entry.getKey().contains("supplier");
            JsonNode body = reader.readTree(okBody(raw(entry.getValue(), supplier ? procurement : sales)));
            assertShown(only(importRows(body), supplier ? "供应商乙" : "客户甲"),
                    supplier ? SUPPLIER_HIDDEN : CUSTOMER_HIDDEN, entry.getKey() + " privileged");
        }
    }

    // ------------------------------------------------------------------ follow-up: AI tools (review P2-3)

    @Test
    void aiRosterToolsHideFieldsFromActorsWithoutWholeFactoryScope() throws Exception {
        for (var tool : supplierTools().entrySet()) {
            assertHidden(onlyToolRow(runTool(tool.getKey(), tool.getValue(), production), "供应商乙"),
                    SUPPLIER_HIDDEN, tool.getKey().getToolName() + " production");
        }
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        for (var tool : supplierTools().entrySet()) {
            assertHidden(onlyToolRow(runTool(tool.getKey(), tool.getValue(), procurement), "供应商乙"),
                    SUPPLIER_HIDDEN, tool.getKey().getToolName() + " revoked procurement");
        }
        for (var tool : customerTools().entrySet()) {
            assertHidden(onlyToolRow(runTool(tool.getKey(), tool.getValue(), sales), "客户甲"),
                    CUSTOMER_HIDDEN, tool.getKey().getToolName() + " revoked sales");
        }
    }

    /** Tool results also pass the price-field masker (buildSuccessResultForActor), which owns the
     *  {@code @PriceSensitive} balance/total columns; the AR/AP decision is judged on the unpriced ones. */
    @Test
    void aiRosterToolsKeepFieldsForWholeFactoryActors() throws Exception {
        for (var tool : supplierTools().entrySet()) {
            for (AuthenticatedActor actor : List.of(procurement, finance)) {
                assertShown(onlyToolRow(runTool(tool.getKey(), tool.getValue(), actor), "供应商乙"),
                        SUPPLIER_UNPRICED, tool.getKey().getToolName() + " " + actor.role());
            }
        }
        for (var tool : customerTools().entrySet()) {
            for (AuthenticatedActor actor : List.of(sales, finance)) {
                assertShown(onlyToolRow(runTool(tool.getKey(), tool.getValue(), actor), "客户甲"),
                        CUSTOMER_UNPRICED, tool.getKey().getToolName() + " " + actor.role());
            }
        }
    }

    private void stubWrites() {
        when(customers.createCustomer(eq(FACTORY), any(), anyLong())).thenAnswer(i -> customerDto("C1", "客户甲", 1L));
        when(customers.updateCustomer(eq(FACTORY), eq("C1"), any())).thenAnswer(i -> customerDto("C1", "客户甲", 1L));
        when(suppliers.createSupplier(eq(FACTORY), any(), anyLong())).thenAnswer(i -> supplierDto("S1", "供应商乙"));
        when(customers.importCustomers(eq(FACTORY), any(), anyLong()))
                .thenAnswer(i -> new ArrayList<>(List.of(customerDto("C1", "客户甲", 1L))));
        when(customers.importCustomersFromExcel(eq(FACTORY), any(), anyLong())).thenAnswer(i -> {
            ImportResult<CustomerDTO> result = ImportResult.create(1);
            result.setSuccessData(new ArrayList<>(List.of(customerDto("C1", "客户甲", 1L))));
            result.setSuccessCount(1);
            result.setFailureCount(0);
            result.setIsFullSuccess(true);
            return result;
        });
        // replay branch: rows come back from the database, bank account and tax number included (review item 5)
        when(supplierImports.confirm(eq(FACTORY), any(), anyLong())).thenAnswer(i -> SupplierImportConfirmResultDTO
                .builder().receiptId("R1").replayed(true).createdCount(0)
                .suppliers(new ArrayList<>(List.of(supplierDto("S1", "供应商乙")))).build());
    }

    private Map<String, MockHttpServletRequestBuilder> writeCalls() {
        String digest = "a".repeat(64);
        var calls = new java.util.LinkedHashMap<String, MockHttpServletRequestBuilder>();
        calls.put("customer POST", post(BASE + "/customers").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"客户甲\"}"));
        calls.put("customer PUT", put(BASE + "/customers/C1").contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"客户甲\"}"));
        calls.put("supplier POST", post(BASE + "/suppliers").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"供应商乙\",\"contactPerson\":\"张三\","
                        + "\"phone\":\"13800138000\",\"address\":\"上海市浦东新区张江路1号\"}"));
        calls.put("customer import/json", post(BASE + "/customers/import/json").header("Authorization", "Bearer t")
                .contentType(MediaType.APPLICATION_JSON).content("[{\"name\":\"客户甲\"}]"));
        calls.put("customer import xlsx", multipart(BASE + "/customers/import")
                .file(new MockMultipartFile("file", "c.xlsx", "application/octet-stream", new byte[] {1})));
        calls.put("supplier import/confirm replay", post(BASE + "/suppliers/import/confirm")
                .header("Authorization", "Bearer t").contentType(MediaType.APPLICATION_JSON)
                .content("{\"fileDigest\":\"" + digest + "\",\"idempotencyKey\":\"k1\","
                        + "\"rows\":[{\"supplierCode\":\"S1\",\"name\":\"供应商乙\"}]}"));
        return calls;
    }

    private Map<AbstractBusinessTool, String> supplierTools() {
        var tools = new java.util.LinkedHashMap<AbstractBusinessTool, String>();
        tools.put(wire(new SupplierActiveTool(), "supplierService", suppliers), "{}");
        tools.put(wire(new SupplierListTool(), "supplierService", suppliers), "{}");
        tools.put(wire(new SupplierSearchTool(), "supplierService", suppliers), "{\"keyword\":\"x\"}");
        tools.put(wire(new SupplierByCategoryTool(), "supplierService", suppliers), "{\"category\":\"x\"}");
        tools.put(wire(new SupplierRankingTool(), "supplierService", suppliers), "{}");
        return tools;
    }

    private Map<AbstractBusinessTool, String> customerTools() {
        var tools = new java.util.LinkedHashMap<AbstractBusinessTool, String>();
        tools.put(wire(new CustomerActiveTool(), "customerService", customers), "{}");
        tools.put(wire(new CustomerByTypeTool(), "customerService", customers), "{\"type\":\"DEALER\"}");
        tools.put(wire(new CustomerListTool(), "customerService", customers), "{}");
        tools.put(wire(new CustomerSearchTool(), "customerService", customers), "{\"keyword\":\"x\"}");
        return tools;
    }

    private AbstractBusinessTool wire(AbstractBusinessTool tool, String serviceField, Object service) {
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper().registerModule(new JavaTimeModule()));
        ReflectionTestUtils.setField(tool, serviceField, service);
        ReflectionTestUtils.setField(tool, "arApAmountAccess", amounts);
        if (org.springframework.util.ReflectionUtils.findField(tool.getClass(), "businessRowScope") != null) {
            ReflectionTestUtils.setField(tool, "businessRowScope", rowScope);
        }
        return tool;
    }

    private JsonNode runTool(AbstractBusinessTool tool, String arguments, AuthenticatedActor actor) throws Exception {
        var call = ToolCall.builder().id("roster").function(ToolCall.FunctionCall.builder()
                .name(tool.getToolName()).arguments(arguments).build()).build();
        Map<String, Object> context = Map.of("factoryId", FACTORY, "userId", actor.id(), "userRole", actor.role());
        String response;
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            response = tool.execute(call, context);
        }
        System.out.println("TOOL|" + tool.getToolName() + "|" + actor.role() + "|" + response);
        JsonNode root = reader.readTree(response);
        assertThat(root.path("success").asBoolean()).as(response).isTrue();
        return root.path("data");
    }

    /** The one roster row a tool handed to the model, wherever the tool put it. */
    private static JsonNode onlyToolRow(JsonNode data, String name) {
        List<JsonNode> rows = new ArrayList<>();
        for (String key : List.of("suppliers", "customers", "content")) data.path(key).forEach(rows::add);
        data.path("ranking").forEach(item -> rows.add(item.path("supplier")));
        assertThat(rows).as(data.toString()).hasSize(1);
        assertThat(rows.get(0).path("name").asText()).as(data.toString()).isEqualTo(name);
        return rows.get(0);
    }

    private static JsonNode importRows(JsonNode body) {
        JsonNode data = body.path("data");
        if (data.has("successData")) return wrap(data.path("successData"));
        if (data.has("suppliers")) return wrap(data.path("suppliers"));
        return body;
    }

    private static JsonNode wrap(JsonNode data) {
        var node = new ObjectMapper().createObjectNode();
        node.put("success", true);
        node.set("data", data);
        return node;
    }

    private static JsonNode onlyBank(JsonNode body) {
        assertThat(body.path("success").asBoolean()).as(body.toString()).isTrue();
        assertThat(body.path("data").size()).as(body.toString()).isEqualTo(1);
        JsonNode row = body.path("data").get(0);
        assertThat(row.path("id").asText()).isEqualTo("B1");
        assertThat(row.path("isPrimary").asBoolean()).as("drawer still renders the row").isTrue();
        return row;
    }

    private static String okBody(MockHttpServletResponse response) throws Exception {
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        return body;
    }

    private static SupplierBankAccountDTO bankDto() {
        return SupplierBankAccountDTO.builder().id("B1").supplierId("S1").accountName("乙公司").bankName("工行")
                .branchName("张江支行").accountNumber("6222000011112222").notes("对公户").isPrimary(true).build();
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
