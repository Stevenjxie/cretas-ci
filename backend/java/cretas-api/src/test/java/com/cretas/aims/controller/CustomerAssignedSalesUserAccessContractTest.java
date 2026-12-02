package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.CustomerSalesUserHistory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.entity.enums.CreditStatus;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.CustomerSalesUserHistoryRepository;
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
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.CustomerServiceImpl;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * SEC-CUST-ASSIGN-SALES-1202 (review P2-1 of SEC-COUNTERPARTY-FIELDS-1202): {@code POST /customers/{id}/assigned-sales-user}
 * had no {@code @RequirePermission} (any factory role could reassign a customer), returned the whole
 * {@code CustomerDTO} without the AR/AP projection, ignored the caller's SELF/department scope and accepted any
 * {@code newSalesUserId}. {@code GET /customer-sales-user-history} had no permission or scope either.
 *
 * <p>Real HTTP request through MockMvc into the real controller with the real {@link PermissionInterceptor},
 * {@link PriceFieldResponseAdvice}, {@link ArApAmountAccess}, {@link BusinessRowScope} and the real
 * {@link CustomerServiceImpl}; only data sources (repositories, JDBC, mapper) are mocked.</p>
 */
class CustomerAssignedSalesUserAccessContractTest {
    private static final String FACTORY = "B381-LOCAL";
    private static final String BASE = "/api/mobile/" + FACTORY;
    private static final List<String> CUSTOMER_HIDDEN =
            List.of("creditLimit", "currentBalance", "creditStatus", "totalSales", "averageOrderValue");
    /** Not {@code @PriceSensitive}: only the AR/AP decision can hide them, so platform accounts must see them. */
    private static final List<String> CUSTOMER_UNPRICED =
            List.of("creditLimit", "creditStatus", "totalSales", "averageOrderValue");
    private static final long NEW_SALES = 7L;
    private static final long OTHER_FACTORY_USER = 8L;
    private static final long INACTIVE_USER = 9L;

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final CustomerRepository customerRepo = mock(CustomerRepository.class);
    private final CustomerSalesUserHistoryRepository historyRepo = mock(CustomerSalesUserHistoryRepository.class);
    private final CustomerMapper mapper = mock(CustomerMapper.class);
    private final ObjectMapper reader = new ObjectMapper();
    private CustomerService service;
    private MockMvc mvc;
    private AuthenticatedActor sales;
    private AuthenticatedActor production;
    private AuthenticatedActor finance;
    private AuthenticatedActor platform;

    @BeforeEach
    void setUp() {
        sales = actor(1L, "sales_manager", FACTORY, true);
        production = actor(3L, "production_manager", FACTORY, true);
        finance = actor(4L, "finance_manager", FACTORY, true);
        platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 900L, null, "platform_admin");
        actor(NEW_SALES, "sales_manager", FACTORY, true);
        actor(INACTIVE_USER, "sales_manager", FACTORY, false);
        // A user of another factory: same id never resolves inside this factory.
        var foreign = new User();
        foreign.setId(OTHER_FACTORY_USER);
        foreign.setFactoryId("OTHER-FACTORY");
        foreign.setIsActive(true);
        when(users.findById(OTHER_FACTORY_USER)).thenReturn(Optional.of(foreign));
        when(users.findByIdAndFactoryId(OTHER_FACTORY_USER, "OTHER-FACTORY")).thenReturn(Optional.of(foreign));
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("ALL");

        var permissions = new PermissionServiceImpl();
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of(
                "sales_manager", Map.of("sales", "rw", "finance", "-"),
                "production_manager", Map.of("sales", "-", "finance", "-"),
                "finance_manager", Map.of("finance", "rw")));
        var factoryPermissions = mock(FactoryModuleConfigRepository.class);
        when(factoryPermissions.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(factoryConfig));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryPermissions);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var scopes = new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc);
        var amounts = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);
        var rowScope = new BusinessRowScope(scopes, jdbc);
        var json = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(new SimpleModule("price-sensitive")
                .setSerializerModifier(new PriceSensitiveSerializerModifier()));
        var priceAdvice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);

        // C1 belongs to sales (id 1); C2 to someone outside a SELF sales account's scope.
        when(customerRepo.findById("C1")).thenAnswer(i -> Optional.of(customer("C1", 1L)));
        when(customerRepo.findById("C2")).thenAnswer(i -> Optional.of(customer("C2", 99L)));
        when(customerRepo.findByIdAndFactoryId("C1", FACTORY)).thenAnswer(i -> Optional.of(customer("C1", 1L)));
        when(customerRepo.findByIdAndFactoryId("C2", FACTORY)).thenAnswer(i -> Optional.of(customer("C2", 99L)));
        when(mapper.toDTO(any(Customer.class))).thenAnswer(i -> dto(i.getArgument(0)));
        when(historyRepo.findByFactoryIdAndCustomerIdOrderByChangedAtDesc(eq(FACTORY), anyString(), any()))
                .thenAnswer(i -> new PageImpl<>(List.of(history(i.getArgument(1)))));

        var real = new CustomerServiceImpl(customerRepo, mapper, null);
        ReflectionTestUtils.setField(real, "salesUserHistoryRepository", historyRepo);
        ReflectionTestUtils.setField(real, "dataScopeResolver", scopes);
        ReflectionTestUtils.setField(real, "businessRowScope", rowScope);
        ReflectionTestUtils.setField(real, "userRepository", users);
        service = spy(real);

        var controller = new CustomerSalesUserHistoryController(historyRepo, service);
        ReflectionTestUtils.setField(controller, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(controller, "counterpartyRowScope", rowScope);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(priceAdvice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .build();
    }

    // ------------------------------------------------------------------ POST: negatives

    @Test
    void productionRoleCannotReassignAndServiceIsNeverCalled() throws Exception {
        MockHttpServletResponse response = change("C1", NEW_SALES, production);
        assertThat(response.getStatus()).as(body(response)).isEqualTo(403);
        verify(service, never()).updateAssignedSalesUser(anyString(), anyString(), anyLong(), anyString(), any());
        verify(customerRepo, never()).save(any());
        verify(historyRepo, never()).save(any());
    }

    @Test
    void selfScopedSalesCannotReassignCustomerOutsideItsScope() throws Exception {
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("sales_manager"))).thenReturn("SELF");
        MockHttpServletResponse outside = change("C2", NEW_SALES, sales);
        assertThat(outside.getStatus()).as(body(outside)).isEqualTo(403);
        assertThat(body(outside)).contains("该记录不在当前账号的数据范围内");
        verify(customerRepo, never()).save(any());
        verify(historyRepo, never()).save(any());
        // own customer still works for the same SELF account
        assertThat(change("C1", NEW_SALES, sales).getStatus()).isEqualTo(200);
    }

    @Test
    void newSalesUserFromAnotherFactoryOrInactiveIsRejectedNamingTheId() throws Exception {
        for (long id : List.of(OTHER_FACTORY_USER, INACTIVE_USER, 12345L)) {
            MockHttpServletResponse response = change("C1", id, sales);
            assertThat(response.getStatus()).as(id + " " + body(response)).isEqualTo(400);
            assertThat(body(response)).as(String.valueOf(id)).contains("id=" + id);
        }
        verify(customerRepo, never()).save(any());
        verify(historyRepo, never()).save(any());
    }

    @Test
    void wholeFactorySalesWithoutAmountGrantReassignsButGetsNoAmounts() throws Exception {
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        JsonNode row = okData(change("C1", NEW_SALES, sales));
        assertThat(row.path("assignedSalesUserId").asLong()).isEqualTo(NEW_SALES);
        assertHidden(row, CUSTOMER_HIDDEN, "revoked sales");
        verify(customerRepo).save(any());
    }

    // ------------------------------------------------------------------ POST: positives

    @Test
    void wholeFactorySalesFinanceAndPlatformReassignAndSeeEveryField() throws Exception {
        for (AuthenticatedActor actor : List.of(sales, finance)) {
            JsonNode row = okData(change("C1", NEW_SALES, actor));
            assertThat(row.path("assignedSalesUserId").asLong()).as(actor.role()).isEqualTo(NEW_SALES);
            assertShown(row, CUSTOMER_HIDDEN, actor.role());
        }
        assertShown(okData(change("C1", NEW_SALES, platform)), CUSTOMER_UNPRICED, "platform");
    }

    // ------------------------------------------------------------------ GET history

    @Test
    void historyIsClosedToProductionRole() throws Exception {
        MockHttpServletResponse response = history("C1", production);
        assertThat(response.getStatus()).as(body(response)).isEqualTo(403);
        verify(historyRepo, never()).findByFactoryIdAndCustomerIdOrderByChangedAtDesc(any(), any(), any());
    }

    @Test
    void selfScopedSalesSeesHistoryOnlyForCustomersInItsScope() throws Exception {
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("sales_manager"))).thenReturn("SELF");
        MockHttpServletResponse outside = history("C2", sales);
        assertThat(outside.getStatus()).as(body(outside)).isEqualTo(403);
        verify(historyRepo, never()).findByFactoryIdAndCustomerIdOrderByChangedAtDesc(any(), eq("C2"), any());
        assertThat(okData(history("C1", sales)).path("content").get(0).path("customerId").asText()).isEqualTo("C1");
    }

    @Test
    void historyIsOpenToWholeFactorySalesFinanceAndPlatform() throws Exception {
        for (AuthenticatedActor actor : List.of(sales, finance, platform)) {
            assertThat(okData(history("C2", actor)).path("content").get(0).path("customerId").asText())
                    .as(actor.role()).isEqualTo("C2");
        }
    }

    // ------------------------------------------------------------------ helpers

    private MockHttpServletResponse change(String customerId, long newSalesUserId, AuthenticatedActor actor)
            throws Exception {
        return raw(post(BASE + "/customers/" + customerId + "/assigned-sales-user")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"newSalesUserId\":" + newSalesUserId + ",\"reason\":\"区域调整\"}"), actor);
    }

    private MockHttpServletResponse history(String customerId, AuthenticatedActor actor) throws Exception {
        return raw(get(BASE + "/customer-sales-user-history").param("customerId", customerId), actor);
    }

    private MockHttpServletResponse raw(MockHttpServletRequestBuilder request, AuthenticatedActor actor)
            throws Exception {
        MockHttpServletResponse response = mvc.perform(request.requestAttr("userId", actor.id())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
        System.out.println("ASSIGN|" + actor.role() + "|" + response.getStatus() + "|" + body(response));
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

    private static Customer customer(String id, Long createdBy) {
        var c = new Customer();
        c.setId(id);
        c.setFactoryId(FACTORY);
        c.setName("客户" + id);
        c.setCreatedBy(createdBy);
        return c;
    }

    private static CustomerDTO dto(Customer c) {
        return CustomerDTO.builder().id(c.getId()).factoryId(c.getFactoryId()).name(c.getName())
                .createdBy(c.getCreatedBy()).assignedSalesUserId(c.getAssignedSalesUserId())
                .taxNumber("TAX-C").creditLimit(new BigDecimal("200")).currentBalance(new BigDecimal("42"))
                .creditStatus(CreditStatus.WARNING).totalSales(new BigDecimal("9000"))
                .averageOrderValue(new BigDecimal("300")).build();
    }

    private static CustomerSalesUserHistory history(String customerId) {
        var h = new CustomerSalesUserHistory();
        h.setId("H-" + customerId);
        h.setFactoryId(FACTORY);
        h.setCustomerId(customerId);
        h.setNewSalesUserId(NEW_SALES);
        h.setChangedAt(LocalDateTime.of(2026, 12, 1, 9, 0));
        h.setReason("区域调整");
        return h;
    }

    private AuthenticatedActor actor(long id, String role, String factory, boolean active) {
        var user = new User();
        user.setId(id);
        user.setRoleCode(role);
        user.setFactoryId(factory);
        user.setIsActive(active);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, factory)).thenReturn(Optional.of(user));
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, factory, role);
    }
}
