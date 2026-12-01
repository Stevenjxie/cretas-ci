package com.cretas.aims.ai.tool.impl.crm;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-CUSTSTATS-1201: {@code customer_stats(customerId=X)} must show the counterparty balance / ledger
 * fields to exactly the accounts that {@code GET /customers/{id}/statistics} shows them to.
 *
 * <p>Real tool path ({@code execute}), real {@link ArApAmountAccess} / {@link PriceVisibility} /
 * {@link PermissionServiceImpl} / {@link DataScopeResolver}; only data sources (repositories, JDBC,
 * thresholds, the customer service, the row-scope snapshot) are mocked. Fixture mirrors
 * {@code CounterpartyArApAmountAccessContractTest}, which pins the web side of the same rule.</p>
 */
class CustomerStatsToolLedgerVisibilityContractTest {
    private static final String FACTORY = "B381-LOCAL";
    private static final List<String> BALANCES = List.of("currentBalance", "creditLimit", "creditAvailable");
    private static final List<String> LEDGER = List.of("pendingCollection", "receivedAmount");

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final BusinessRowScope rowScope = mock(BusinessRowScope.class);
    private final ObjectMapper json = new ObjectMapper();
    private final CustomerRepository customerRows = mock(CustomerRepository.class);
    private CustomerService customers;
    private CustomerStatsTool tool;
    private AuthenticatedActor sales;

    @BeforeEach
    void setUp() {
        sales = actor(1L, "sales_manager");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("ALL");
        var permissions = new PermissionServiceImpl();
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of("sales_manager", Map.of("sales", "rw", "finance", "-")));
        var factoryPermissions = mock(FactoryModuleConfigRepository.class);
        when(factoryPermissions.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(factoryConfig));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryPermissions);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var scopes = new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc);
        var amounts = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);

        customers = mock(CustomerService.class);
        when(customers.getCustomerStatistics(FACTORY, "C1")).thenReturn(Map.of(
                "customerId", "C1", "totalOrders", 3L, "creditLimit", new BigDecimal("200"),
                "currentBalance", new BigDecimal("42"), "creditAvailable", new BigDecimal("158"),
                "pendingCollection", new BigDecimal("41"), "receivedAmount", new BigDecimal("91")));

        // Factory-wide overall statistics with ONE customer: the totals are exactly C1's balance / limit.
        when(customers.getOverallCustomerStatistics(FACTORY)).thenReturn(Map.of(
                "totalCustomers", 1L, "activeCustomers", 1L, "averageRating", 0.0,
                "totalOutstandingBalance", new BigDecimal("42"), "totalCreditLimit", new BigDecimal("200")));

        tool = new CustomerStatsTool();
        ReflectionTestUtils.setField(tool, "objectMapper", json);
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(tool, "counterpartyRowScope", rowScope);
        // Row-scope gate before the statistics call: the real BusinessRowScope decision over the same
        // DataScopeResolver; only the customer row is a data-source mock. C1 was created by the sales user.
        ReflectionTestUtils.setField(tool, "businessRowScope", new BusinessRowScope(scopes, jdbc));
        ReflectionTestUtils.setField(tool, "customerRepository", customerRows);
        when(customerRows.findByIdAndFactoryId("C1", FACTORY)).thenReturn(Optional.of(customer("C1", 1L)));
        when(customerRows.findByIdAndFactoryId("C9", FACTORY)).thenReturn(Optional.of(customer("C9", 99L)));
    }

    @Test
    void wholeFactoryLedgerAccountSeesBalancesAndLedger() throws Exception {
        JsonNode stats = stats(sales);
        assertThat(stats.path("totalOrders").asLong()).isEqualTo(3L);
        assertThat(stats.path("currentBalance").decimalValue()).isEqualByComparingTo("42");
        assertThat(stats.path("creditLimit").decimalValue()).isEqualByComparingTo("200");
        assertThat(stats.path("creditAvailable").decimalValue()).isEqualByComparingTo("158");
        assertThat(stats.path("pendingCollection").decimalValue()).isEqualByComparingTo("41");
        assertThat(stats.path("receivedAmount").decimalValue()).isEqualByComparingTo("91");
    }

    @Test
    void salesOnlyAccountWithoutFinanceOrLedgerGrantGetsNoAmounts() throws Exception {
        // Same revocation the web contract uses: no finance read, no AR/AP supplemental grant.
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        JsonNode stats = stats(sales);
        assertThat(stats.path("totalOrders").asLong()).isEqualTo(3L);
        for (String key : concat(BALANCES, LEDGER)) {
            assertThat(stats.has(key)).as("%s must be absent: %s", key, stats).isFalse();
        }
        assertThat(stats.path("arApAmountNotice").asText()).isEqualTo(ArApAmountAccess.deniedMessage());
    }

    @Test
    void ownersScopeSeesOwnLedgerButNeverTheWholeFactoryBalance() throws Exception {
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("sales_manager"))).thenReturn("SELF");
        when(rowScope.recordCreatorIds(FACTORY)).thenReturn(List.of(sales.id()));
        JsonNode own = stats(sales);
        for (String key : BALANCES) assertThat(own.has(key)).as(key).isFalse();
        assertThat(own.path("pendingCollection").decimalValue()).isEqualByComparingTo("41");

        when(rowScope.recordCreatorIds(FACTORY)).thenReturn(List.of(sales.id(), 3L));
        JsonNode wider = stats(sales);
        for (String key : concat(BALANCES, LEDGER)) assertThat(wider.has(key)).as(key).isFalse();
    }

    @Test
    void customerOutsideCallersRowScopeIsNotFoundAndCarriesNoAmounts() throws Exception {
        // SELF account; C9 was created by user 99. Same ledger grants as the positive case, so only the
        // row-scope gate can hide it.
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq("sales_manager"))).thenReturn("SELF");
        when(rowScope.recordCreatorIds(FACTORY)).thenReturn(List.of(sales.id()));
        String response = execute(sales, "C9");
        JsonNode root = json.readTree(response);
        assertThat(root.path("data").path("message").asText()).as(response).isEqualTo("未找到可访问的客户");
        assertThat(root.path("data").has("customerStatistics")).as(response).isFalse();
        for (String key : concat(BALANCES, LEDGER)) assertThat(response).as(key).doesNotContain(key);
        verify(customers, never()).getCustomerStatistics(any(), any());

        // Positive control on the same SELF account: its own customer still resolves.
        assertThat(stats(sales).path("totalOrders").asLong()).isEqualTo(3L);
    }

    @Test
    void overallWholeFactoryLedgerAccountSeesBalanceTotals() throws Exception {
        JsonNode overall = overall(sales);
        assertThat(overall.path("totalCustomers").asLong()).isEqualTo(1L);
        assertThat(overall.path("totalOutstandingBalance").decimalValue()).isEqualByComparingTo("42");
        assertThat(overall.path("totalCreditLimit").decimalValue()).isEqualByComparingTo("200");
        assertThat(overall.has("arApAmountNotice")).as(overall.toString()).isFalse();
    }

    @Test
    void overallSalesOnlyAccountWithoutLedgerGrantGetsNoBalanceTotals() throws Exception {
        // SEC-CUSTSTATS-TOTALS-1201 (review P2-1): the account that cannot see C1's currentBalance must not
        // read it back as the one-customer factory total. Same revocation as the single-customer negative.
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
        assertThat(stats(sales).has("currentBalance")).isFalse();
        String response = execute(sales, null);
        JsonNode overall = json.readTree(response).path("data").path("overallStatistics");
        assertThat(overall.path("totalCustomers").asLong()).as(response).isEqualTo(1L);
        for (String key : List.of("totalOutstandingBalance", "totalCreditLimit")) {
            assertThat(overall.has(key)).as("%s must be absent: %s", key, response).isFalse();
            assertThat(response).as(key).doesNotContain(key);
        }
        assertThat(overall.path("arApAmountNotice").asText()).isEqualTo(ArApAmountAccess.deniedMessage());
    }

    private JsonNode overall(AuthenticatedActor actor) throws Exception {
        String response = execute(actor, null);
        JsonNode root = json.readTree(response);
        assertThat(root.path("success").asBoolean()).as(response).isTrue();
        assertThat(root.path("data").path("type").asText()).as(response).isEqualTo("OVERALL");
        JsonNode overall = root.path("data").path("overallStatistics");
        assertThat(overall.isObject()).as(response).isTrue();
        return overall;
    }

    private String execute(AuthenticatedActor actor, String customerId) throws Exception {
        String arguments = customerId == null ? "{}" : "{\"customerId\":\"" + customerId + "\"}";
        var call = ToolCall.builder().id("custstats").function(ToolCall.FunctionCall.builder()
                .name(tool.getToolName()).arguments(arguments).build()).build();
        Map<String, Object> context = Map.of("factoryId", FACTORY, "userId", actor.id(), "userRole", actor.role());
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            return tool.execute(call, context);
        }
    }

    private static Customer customer(String id, Long createdBy) {
        var customer = new Customer();
        customer.setId(id);
        customer.setFactoryId(FACTORY);
        customer.setCreatedBy(createdBy);
        return customer;
    }

    private JsonNode stats(AuthenticatedActor actor) throws Exception {
        String response = execute(actor, "C1");
        JsonNode root = json.readTree(response);
        assertThat(root.path("success").asBoolean()).as(response).isTrue();
        JsonNode stats = root.path("data").path("customerStatistics");
        assertThat(stats.isObject()).as(response).isTrue();
        return stats;
    }

    private static List<String> concat(List<String> a, List<String> b) {
        var all = new java.util.ArrayList<>(a);
        all.addAll(b);
        return all;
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
