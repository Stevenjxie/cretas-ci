package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.exception.GlobalExceptionHandler;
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
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * SEC-CUSTSTATS-TOTALS-1201 (review P2-1): {@code GET /customers/overall-statistics} returned the factory-wide
 * {@code totalOutstandingBalance} / {@code totalCreditLimit} to every factory account, while
 * {@code GET /customers/{id}/statistics} hides the same balances from accounts without whole-factory AR/AP
 * scope. With one customer the total IS that customer's balance.
 *
 * <p>Real HTTP request through MockMvc into the real {@link CustomerController} with the real
 * {@link PermissionInterceptor}, {@link PriceFieldResponseAdvice}, {@link PriceSensitiveContextFilter} and
 * {@link ArApAmountAccess} decision; only data sources are mocked (fixture as
 * {@code CounterpartyActorSourceEquivalenceContractTest}). The service map is the exact 8-key shape pinned by
 * {@code CustomerOverallStatisticsKeysContractTest}.</p>
 */
class CustomerOverallStatisticsAmountAccessContractTest {
    private static final String FACTORY = "B381-LOCAL";
    private static final String URL = "/api/mobile/" + FACTORY + "/customers/overall-statistics";
    private static final List<String> TOTALS = List.of("totalOutstandingBalance", "totalCreditLimit");

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final ObjectMapper reader = new ObjectMapper();
    private final Map<String, Object> cached = new HashMap<>();
    private MockMvc mvc;
    private AuthenticatedActor sales;
    private AuthenticatedActor production;

    @BeforeEach
    void setUp() {
        sales = actor(1L, "sales_manager");
        production = actor(3L, "production_manager");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("ALL");
        var permissions = new PermissionServiceImpl();
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of(
                "sales_manager", Map.of("sales", "rw", "finance", "-"),
                "production_manager", Map.of("finance", "-")));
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

        // One customer: the totals are exactly that customer's balance / limit.
        cached.put("totalCustomers", 1L);
        cached.put("activeCustomers", 1L);
        cached.put("averageRating", 0.0);
        cached.put("totalOutstandingBalance", new BigDecimal("42"));
        cached.put("totalCreditLimit", new BigDecimal("200"));
        cached.put("typeDistribution", Map.of("未分类", 1L));
        cached.put("industryDistribution", Map.of("未分类", 1L));
        cached.put("ratingDistribution", Map.of(0, 1L));
        var customers = mock(CustomerService.class);
        when(customers.getOverallCustomerStatistics(FACTORY)).thenReturn(cached);

        var controller = new CustomerController(customers, null, null, null);
        ReflectionTestUtils.setField(controller, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(controller, "counterpartyRowScope", mock(BusinessRowScope.class));
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(priceAdvice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .build();
    }

    @Test
    void wholeFactoryLedgerAccountSeesBalanceTotals() throws Exception {
        JsonNode data = call(sales).path("data");
        assertThat(data.path("totalCustomers").asLong()).isEqualTo(1L);
        assertThat(data.path("totalOutstandingBalance").decimalValue()).isEqualByComparingTo("42");
        assertThat(data.path("totalCreditLimit").decimalValue()).isEqualByComparingTo("200");
        assertThat(data.has("arApAmountNotice")).as(data.toString()).isFalse();
    }

    @Test
    void accountWithoutAmountGrantGetsCountsButNoBalanceTotals() throws Exception {
        assertNoTotals(call(production));

        // Negative on the positive account itself once the AR/AP amount grant is revoked.
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        assertNoTotals(call(sales));
    }

    @Test
    void hiddenTotalsDoNotMutateTheCachedServiceMap() throws Exception {
        assertNoTotals(call(production));
        assertThat(cached).containsKeys("totalOutstandingBalance", "totalCreditLimit");
        assertThat(cached).doesNotContainKey("arApAmountNotice");
        assertThat(call(sales).path("data").path("totalOutstandingBalance").decimalValue()).isEqualByComparingTo("42");
    }

    private static void assertNoTotals(JsonNode body) {
        JsonNode data = body.path("data");
        assertThat(body.path("success").asBoolean()).as(body.toString()).isTrue();
        assertThat(data.path("totalCustomers").asLong()).as(body.toString()).isEqualTo(1L);
        assertThat(data.path("typeDistribution").path("未分类").asLong()).isEqualTo(1L);
        for (String key : TOTALS) {
            assertThat(data.has(key)).as("%s must be absent: %s", key, body).isFalse();
        }
        assertThat(data.path("arApAmountNotice").asText()).isEqualTo(ArApAmountAccess.deniedMessage());
    }

    private JsonNode call(AuthenticatedActor actor) throws Exception {
        MockHttpServletResponse response = mvc.perform(get(URL).requestAttr("userId", actor.id())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
        String raw = response.getContentAsString(StandardCharsets.UTF_8);
        System.out.println("OVERALL|" + actor.role() + "|" + response.getStatus() + "|" + raw);
        assertThat(response.getStatus()).as(raw).isEqualTo(200);
        return reader.readTree(raw);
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
