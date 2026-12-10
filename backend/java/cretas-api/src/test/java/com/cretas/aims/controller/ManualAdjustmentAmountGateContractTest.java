package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.controller.finance.ArApController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Supplier;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.ArApApprovalStatus;
import com.cretas.aims.entity.enums.ArApTransactionType;
import com.cretas.aims.entity.enums.CounterpartyType;
import com.cretas.aims.entity.finance.ArApTransaction;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.finance.ArApTransactionRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.CounterpartyAmountWriteGate;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitiveSerializerModifier;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.FinanceRowScopeQuery;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.impl.OpeningInventoryServiceImpl;
import com.cretas.aims.service.voucher.VoucherService;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * SEC-ADJUST-AMOUNT-1202: submitting and approving a manual AR/AP balance adjustment need the same whole-factory
 * counterparty amount view as reading the balance ({@link CounterpartyAmountWriteGate#requireBalanceChange}, which
 * decides through {@code ArApAmountAccess.counterpartyOrDenied(..).wholeFactory()} like the read side and
 * SEC-CREDIT-WRITE). Rejecting does not change the balance and keeps its existing permission only.
 *
 * <p>Real {@link ArApController}, real {@link PermissionInterceptor} + {@link PermissionServiceImpl} (factory role
 * overrides and the configurable price-view list), real {@link ArApAmountAccess}, real {@link ArApServiceImpl}; only
 * repositories, the entity manager locks and the period service are mocked. The repositories hand back the same
 * entity instances, so "nothing written" is checked on the instances and on {@code save} never being called.</p>
 *
 * <p>Actors: {@code finance_manager} (id 4 submits, id 6 approves) has finance rw and the amount view; the
 * {@code dispatcher} (id 5) has finance rw and amount view without purchase-price access; production_manager
 * has neither finance access nor amount view. A synthetic write-only permission exercises the gate directly.</p>
 */
class ManualAdjustmentAmountGateContractTest {
    private static final String FACTORY = "ADJ-1202-LOCAL";
    private static final String BASE = "/api/mobile/" + FACTORY + "/finance";

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final ArApTransactionRepository transactions = mock(ArApTransactionRepository.class);
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final SupplierRepository suppliers = mock(SupplierRepository.class);
    private final VoucherService vouchers = mock(VoucherService.class);
    private final ObjectMapper reader = new ObjectMapper();
    private final List<ArApTransaction> saved = new ArrayList<>();
    private MockMvc mvc;
    private ArApController controller;
    private Customer customer;
    private Supplier supplier;
    private AuthenticatedActor submitter;
    private AuthenticatedActor dispatcher;
    private AuthenticatedActor noFinance;
    private PermissionServiceImpl fixturePermissions;
    private AuthenticatedActor approver;
    private AuthenticatedActor platform;

    @BeforeEach
    void setUp() {
        submitter = actor(4L, "finance_manager");
        dispatcher = actor(5L, "dispatcher");
        noFinance = actor(7L, "production_manager");
        approver = actor(6L, "finance_manager");
        platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 900L, null, "platform_admin");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("ALL");

        var permissions = new PermissionServiceImpl();
        fixturePermissions = permissions;
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of(
                "finance_manager", Map.of("finance", "rw"),
                "dispatcher", Map.of("finance", "rw"),
                "production_manager", Map.of("finance", "-")));
        var factoryPermissions = mock(FactoryModuleConfigRepository.class);
        when(factoryPermissions.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(factoryConfig));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryPermissions);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        // The dispatcher retains finance read through rw, but does not have purchase-price access.
        when(thresholds.getString(FACTORY, ThresholdKeys.PROCUREMENT_PERMISSION_PRICE_VIEW, null))
                .thenReturn("finance_manager");
        var scopes = new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc);
        var amounts = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);
        var json = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(new SimpleModule("price-sensitive")
                .setSerializerModifier(new PriceSensitiveSerializerModifier()));
        var priceAdvice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);

        customer = customer();
        when(customers.findByIdAndFactoryId("C1", FACTORY)).thenAnswer(i -> Optional.of(customer));
        when(customers.save(any(Customer.class))).thenAnswer(i -> i.getArgument(0));
        supplier = supplier();
        when(suppliers.findByIdAndFactoryId("S1", FACTORY)).thenAnswer(i -> Optional.of(supplier));
        when(suppliers.save(any(Supplier.class))).thenAnswer(i -> i.getArgument(0));
        when(transactions.save(any(ArApTransaction.class))).thenAnswer(i -> {
            saved.add(i.getArgument(0));
            return i.getArgument(0);
        });

        var service = new ArApServiceImpl(transactions, customers, suppliers);
        EntityManager entityManager = mock(EntityManager.class);
        Query query = mock(Query.class);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        when(query.setParameter(anyString(), any())).thenReturn(query);
        when(query.getResultList()).thenReturn(List.of("locked"));
        ReflectionTestUtils.setField(service, "entityManager", entityManager);
        ReflectionTestUtils.setField(service, "accountingPeriodService", mock(AccountingPeriodService.class));
        ReflectionTestUtils.setField(service, "transactionManager", mock(PlatformTransactionManager.class));

        var mobile = mock(MobileService.class);
        for (long id : new long[]{4L, 5L, 6L, 7L, 900L}) {
            when(mobile.getUserFromToken("u" + id)).thenReturn(UserDTO.builder().id(id).build());
        }
        var modules = mock(FactoryConfigService.class);
        when(modules.isModuleEnabled(eq(FACTORY), anyString())).thenReturn(true);
        // real opening-AP correction path (orchestrator -> real ledger reverseOpeningPayable); only the voucher
        // service and the inventory-side collaborators it never touches on this path are mocked
        var opening = new OpeningInventoryServiceImpl(mock(MaterialBatchRepository.class),
                mock(RawMaterialTypeRepository.class), mock(WarehouseResolver.class), vouchers, service,
                mock(MaterialBatchService.class));
        ReflectionTestUtils.setField(opening, "self", opening);
        controller = new ArApController(service, json, mobile, modules, opening);
        var rowScope = mock(FinanceRowScopeQuery.class);
        when(rowScope.responseTransaction(eq(FACTORY), any())).thenAnswer(i -> i.getArgument(1));
        ReflectionTestUtils.setField(controller, "financeRowScopeQuery", rowScope);
        ReflectionTestUtils.setField(controller, "amountAccess", amounts);

        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(priceAdvice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .build();
    }

    // ================================================================== submit POST /finance/adjustment

    @Test
    void submitWithoutFinanceIsRejectedByInterceptorAndWritesNoRow() throws Exception {
        assertDenied(send(submit("30"), noFinance));
        verify(transactions, never()).save(any());
        assertThat(saved).isEmpty();
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("42");
    }

    @Test
    void submitWithAmountViewCreatesOnePendingRowAndLeavesTheBalance() throws Exception {
        okData(send(submit("30"), submitter));
        assertThat(saved).hasSize(1);
        ArApTransaction row = saved.get(0);
        assertThat(row.getApprovalStatus()).isEqualTo(ArApApprovalStatus.PENDING);
        assertThat(row.getTransactionType()).isEqualTo(ArApTransactionType.AR_ADJUSTMENT);
        assertThat(row.getAmount()).isEqualByComparingTo("30");
        assertThat(row.getOperatedBy()).isEqualTo(4L);
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("42");
    }

    @Test
    void platformAccountWithFactoryBypassMaySubmitLikeTheReadSide() throws Exception {
        okData(send(submit("30"), platform));
        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).getApprovalStatus()).isEqualTo(ArApApprovalStatus.PENDING);
        assertThat(saved.get(0).getOperatedBy()).isEqualTo(platform.id());
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("42");
    }

    @Test
    void platformApprovalAppliesPendingAdjustmentAsPlatformActor() throws Exception {
        ArApTransaction row = pending("TX-PLATFORM");
        okData(send(post(BASE + "/adjustment/TX-PLATFORM/approve"), platform));
        assertThat(row.getApprovalStatus()).isEqualTo(ArApApprovalStatus.APPROVED);
        assertThat(row.getApprovedBy()).isEqualTo(platform.id());
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("72");
    }

    @Test
    void zeroAmountIsAValidationErrorNotAnUnchangedPassForEitherAccount() throws Exception {
        // the adjustment amount itself is the change: 0 is rejected by the entry's own rule (@Positive -> 400),
        // never let through as "nothing written" (coordinator 12-02 item 2)
        for (AuthenticatedActor who : List.of(dispatcher, submitter)) {
            MockHttpServletResponse response = send(submit("0"), who);
            assertThat(response.getStatus()).as(who.role() + " " + body(response)).isEqualTo(400);
        }
        assertThat(saved).isEmpty();
    }

    // ================================================================== approve (single and batch)

    @Test
    void approveWithoutFinanceIsRejectedByInterceptorAndNothingMoves() throws Exception {
        ArApTransaction pending = pending("TX-1");
        assertDenied(send(post(BASE + "/adjustment/TX-1/approve"), noFinance));
        assertUntouched(pending);
    }

    @Test
    void batchApproveWithoutAmountViewIsRefusedWholeAndNothingMoves() throws Exception {
        ArApTransaction pending = pending("TX-B1");
        assertDenied(send(post(BASE + "/adjustments/batch-approve").contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[\"TX-B1\"]}"), noFinance));
        assertUntouched(pending);
    }

    @Test
    void approveWithBothPermissionsAppliesTheDelta() throws Exception {
        ArApTransaction pending = pending("TX-2");
        okData(send(post(BASE + "/adjustment/TX-2/approve"), approver));
        assertThat(pending.getApprovalStatus()).isEqualTo(ArApApprovalStatus.APPROVED);
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("72");
        assertThat(pending.getApprovedBy()).isEqualTo(6L);
    }

    @Test
    void batchApproveWithBothPermissionsAppliesTheDelta() throws Exception {
        ArApTransaction pending = pending("TX-B2");
        JsonNode data = okData(send(post(BASE + "/adjustments/batch-approve").contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[\"TX-B2\"]}"), approver));
        assertThat(data.path("approvedCount").asInt()).as(data.toString()).isEqualTo(1);
        assertThat(pending.getApprovalStatus()).isEqualTo(ArApApprovalStatus.APPROVED);
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("72");
    }

    // ================================================================== reject (negative control: no amount gate)

    @Test
    void rejectStaysAvailableWithoutAmountViewAndLeavesTheBalance() throws Exception {
        ArApTransaction pending = pending("TX-3");
        okData(send(post(BASE + "/adjustment/TX-3/reject").param("reason", "录错了"), dispatcher));
        assertThat(pending.getApprovalStatus()).isEqualTo(ArApApprovalStatus.REJECTED);
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("42");

        ArApTransaction batch = pending("TX-B3");
        JsonNode data = okData(send(post(BASE + "/adjustments/batch-reject").contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[\"TX-B3\"],\"reason\":\"录错了\"}"), dispatcher));
        assertThat(data.path("rejectedCount").asInt()).as(data.toString()).isEqualTo(1);
        assertThat(batch.getApprovalStatus()).isEqualTo(ArApApprovalStatus.REJECTED);
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("42");
        verify(customers, never()).save(any());
    }

    // ================================================================== correct-misrouted-ap (review P1)

    @Test
    void correctMisroutedApWithoutFinanceIsRejectedByInterceptorAndNothingMoves() throws Exception {
        ArApTransaction invoice = apInvoice("AP-1", "200");
        assertDenied(send(correctAp("AP-1"), noFinance));
        assertThat(supplier.getCurrentBalance()).isEqualByComparingTo("500");
        assertThat(invoice.getAmount()).isEqualByComparingTo("200");
        assertThat(saved).isEmpty();
        verify(suppliers, never()).save(any());
        verify(transactions, never()).save(any());
        verify(transactions, never()).findById(anyString());
        verify(vouchers, never()).createManual(anyString(), any(), any(), anyList(), anyString(), anyString(),
                anyString(), any());
    }

    @Test
    void correctMisroutedApTwoIdsWithoutAmountViewIsRefusedWholeAndNoInvoiceIsTouched() throws Exception {
        apInvoice("AP-1", "200");
        apInvoice("AP-2", "100");
        assertDenied(send(correctAp("AP-1", "AP-2"), noFinance));
        assertThat(supplier.getCurrentBalance()).isEqualByComparingTo("500");
        assertThat(saved).isEmpty();
        verify(transactions, never()).findById(anyString());
        verify(suppliers, never()).save(any());
        verify(vouchers, never()).createManual(anyString(), any(), any(), anyList(), anyString(), anyString(),
                anyString(), any());
    }

    @Test
    void correctMisroutedApWithBothPermissionsCreditNotesTheInvoiceAndPostsTheVoucher() throws Exception {
        apInvoice("AP-1", "200");
        when(vouchers.createManual(anyString(), any(), any(), anyList(), anyString(), anyString(), anyString(), any()))
                .thenReturn(com.cretas.aims.entity.finance.Voucher.builder().id("VC-1").voucherNumber("PZ-1").build());
        JsonNode data = okData(send(correctAp("AP-1"), approver));
        assertThat(data.path("correctedCount").asInt()).as(data.toString()).isEqualTo(1);
        assertThat(data.path("skippedCount").asInt()).as(data.toString()).isZero();
        assertThat(supplier.getCurrentBalance()).isEqualByComparingTo("300");
        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).getTransactionType()).isEqualTo(ArApTransactionType.AP_CREDIT_NOTE);
        assertThat(saved.get(0).getAmount()).isEqualByComparingTo("-200");
        verify(vouchers, times(1)).createManual(eq(FACTORY), any(), any(), anyList(),
                eq("OPENING_INVENTORY_AP_CORRECTION"), eq("AP-1"), anyString(), eq(6L));
    }

    // ------------------------------------------------------------------ helpers

    private MockHttpServletRequestBuilder submit(String amount) {
        return post(BASE + "/adjustment").param("counterpartyType", "CUSTOMER")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"counterpartyId\":\"C1\",\"amount\":" + amount + ",\"remark\":\"SEC-ADJUST 调整\"}");
    }

    private ArApTransaction pending(String id) {
        var txn = new ArApTransaction();
        txn.setId(id);
        txn.setFactoryId(FACTORY);
        txn.setCounterpartyType(CounterpartyType.CUSTOMER);
        txn.setCounterpartyId("C1");
        txn.setTransactionType(ArApTransactionType.AR_ADJUSTMENT);
        txn.setApprovalStatus(ArApApprovalStatus.PENDING);
        txn.setAmount(new BigDecimal("30.00"));
        txn.setOperatedBy(4L);
        txn.setTransactionDate(LocalDate.now());
        txn.setRemark("SEC-ADJUST 待审");
        when(transactions.findById(id)).thenReturn(Optional.of(txn));
        return txn;
    }

    private MockHttpServletRequestBuilder correctAp(String... ids) {
        return post(BASE + "/opening/correct-misrouted-ap").contentType(MediaType.APPLICATION_JSON)
                .content("{\"apTransactionIds\":[\"" + String.join("\",\"", ids) + "\"],\"reason\":\"期初误挂\"}");
    }

    private ArApTransaction apInvoice(String id, String amount) {
        var txn = new ArApTransaction();
        txn.setId(id);
        txn.setFactoryId(FACTORY);
        txn.setCounterpartyType(CounterpartyType.SUPPLIER);
        txn.setCounterpartyId("S1");
        txn.setTransactionType(ArApTransactionType.AP_INVOICE);
        txn.setTransactionNumber("AP-NO-" + id);
        txn.setAmount(new BigDecimal(amount));
        txn.setOperatedBy(4L);
        txn.setTransactionDate(LocalDate.now());
        when(transactions.findById(id)).thenReturn(Optional.of(txn));
        return txn;
    }

    private static Supplier supplier() {
        var s = new Supplier();
        s.setId("S1");
        s.setFactoryId(FACTORY);
        s.setName("供应商甲");
        s.setCurrentBalance(new BigDecimal("500"));
        return s;
    }

    private void assertUntouched(ArApTransaction pending) {
        assertThat(pending.getApprovalStatus()).isEqualTo(ArApApprovalStatus.PENDING);
        assertThat(pending.getApprovedBy()).isNull();
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("42");
        verify(customers, never()).save(any());
        verify(transactions, never()).save(any());
    }

    private void assertDenied(MockHttpServletResponse response) throws Exception {
        String body = body(response);
        assertThat(response.getStatus()).as(body).isEqualTo(403);
        JsonNode node = reader.readTree(body);
        assertThat(node.path("success").asBoolean(true)).as(body).isFalse();
        assertThat(node.path("message").asText()).as(body).contains("您的角色", "财务管理", "权限");
        assertThat(node.path("meta").path("module").asText()).isEqualTo("finance");
        assertThat(node.path("meta").path("role").asText()).isEqualTo("production_manager");
    }

    @Test
    void financeWriteWithoutEitherReadGrantStillHitsTheAmountGate() {
        var permissions = mock(PermissionService.class);
        var user = users.findById(dispatcher.id()).orElseThrow();
        when(permissions.hasPermission(user, "finance:read_write")).thenReturn(true);
        var amounts = new ArApAmountAccess(new PriceVisibility(permissions), users,
                new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc));
        try (var scope = AuthenticatedActor.trustedAsyncScope(dispatcher)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> CounterpartyAmountWriteGate.requireBalanceChange(amounts, FACTORY))
                    .hasMessageContaining("当前余额").hasMessageContaining(PermissionService.FINANCE_READ_PERMISSION)
                    .hasMessageContaining(PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION)
                    .hasMessageContaining(PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)
                    .isInstanceOfSatisfying(com.cretas.aims.exception.BusinessException.class, error -> {
                        assertThat(error.getCode()).isEqualTo(403);
                        assertThat(error.getErrorCode()).isEqualTo(CounterpartyAmountWriteGate.ERROR_CODE);
                    });
        }
    }

    // The interceptor uses the real rw fixture; the amount decision independently sees a write-only grant.
    private void useWriteOnlyAmountPermissions() {
        var permissions = mock(PermissionService.class);
        ReflectionTestUtils.setField(controller, "amountAccess", new ArApAmountAccess(new PriceVisibility(permissions), users,
                new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc)));
    }

    private void assertAmountDenied(MockHttpServletResponse response) throws Exception {
        String body = body(response);
        assertThat(response.getStatus()).as(body).isEqualTo(403);
        JsonNode node = reader.readTree(body);
        assertThat(node.path("errorCode").asText()).as(body).isEqualTo(CounterpartyAmountWriteGate.ERROR_CODE);
        assertThat(node.path("message").asText()).as(body).contains("当前余额", PermissionService.FINANCE_READ_PERMISSION,
                PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION);
    }

    @Test
    void submitWriteOnlyHitsAmountGate() throws Exception {
        useWriteOnlyAmountPermissions();
        assertAmountDenied(send(submit("30"), dispatcher));
        verify(transactions, never()).save(any());
        verify(customers, never()).save(any());
        assertThat(customer.getCurrentBalance()).isEqualByComparingTo("42");
    }

    @Test
    void approveWriteOnlyHitsAmountGate() throws Exception {
        useWriteOnlyAmountPermissions();
        ArApTransaction row = pending("TX-W1");
        assertAmountDenied(send(post(BASE + "/adjustment/TX-W1/approve"), dispatcher));
        assertUntouched(row);
    }

    @Test
    void batchApproveWriteOnlyHitsAmountGate() throws Exception {
        useWriteOnlyAmountPermissions();
        ArApTransaction row = pending("TX-W2");
        assertAmountDenied(send(post(BASE + "/adjustments/batch-approve").contentType(MediaType.APPLICATION_JSON)
                .content("{\"ids\":[\"TX-W2\"]}"), dispatcher));
        assertUntouched(row);
    }

    @Test
    void correctApWriteOnlyHitsAmountGate() throws Exception {
        useWriteOnlyAmountPermissions();
        apInvoice("AP-W1", "200");
        assertAmountDenied(send(correctAp("AP-W1"), dispatcher));
        assertThat(supplier.getCurrentBalance()).isEqualByComparingTo("500");
        verify(transactions, never()).save(any());
        verify(suppliers, never()).save(any());
        verify(vouchers, never()).createManual(anyString(), any(), any(), anyList(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void financeWriteWithoutPurchasePriceCanSubmit() throws Exception {
        assertThat(fixturePermissions.hasPermission(users.findById(dispatcher.id()).orElseThrow(),
                PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION)).isFalse();
        okData(send(submit("30"), dispatcher));
        assertThat(saved).hasSize(1);
        assertThat(saved.get(0).getAmount()).isEqualByComparingTo("30");
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, AuthenticatedActor actor)
            throws Exception {
        MockHttpServletResponse response = mvc.perform(request.header("Authorization", "Bearer u" + actor.id())
                .requestAttr("userId", actor.id())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
        System.out.println("ADJUST-AMOUNT|" + actor.role() + "#" + actor.id() + "|" + response.getStatus() + "|"
                + body(response));
        return response;
    }

    private JsonNode okData(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(body(response)).isEqualTo(200);
        JsonNode node = reader.readTree(body(response));
        assertThat(node.path("success").asBoolean()).as(node.toString()).isTrue();
        return node.path("data");
    }

    private static String body(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private static Customer customer() {
        var c = new Customer();
        c.setId("C1");
        c.setFactoryId(FACTORY);
        c.setName("客户甲");
        c.setCreatedBy(4L);
        c.setCurrentBalance(new BigDecimal("42"));
        return c;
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
