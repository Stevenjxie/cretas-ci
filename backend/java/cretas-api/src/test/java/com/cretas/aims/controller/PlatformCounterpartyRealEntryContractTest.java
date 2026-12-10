package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.utils.JwtUtil;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.dto.supplier.SupplierDTO;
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
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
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
 * SEC-AMOUNT-TOTALS2-1201: {@code GET /customers/outstanding-balance} and {@code GET /suppliers/outstanding-balance}
 * return the same {@code creditLimit} / {@code currentBalance} that {@code /{id}/statistics} hides from accounts
 * without whole-factory AR/AP scope ({@code CounterpartyStatisticsResponse.Customer/Supplier.from}). Before the fix
 * {@code creditLimit} had no masking at all and {@code currentBalance} only the price-view roster, so a sales
 * account whose AR/AP amount grant was revoked (or whose ledger scope is SELF) still read both.
 *
 * <p>Real HTTP request through MockMvc into the real controllers with the real {@link PermissionInterceptor},
 * {@link PriceFieldResponseAdvice}, {@link PriceSensitiveContextFilter} and {@link ArApAmountAccess}; only data
 * sources are mocked (fixture as {@code CustomerOverallStatisticsAmountAccessContractTest}).</p>
 */
class PlatformCounterpartyRealEntryContractTest {
    private static final String FACTORY = "B381-LOCAL";
    private static final String CUSTOMERS = "/api/mobile/" + FACTORY + "/customers/outstanding-balance";
    private static final String SUPPLIERS = "/api/mobile/" + FACTORY + "/suppliers/outstanding-balance";

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final ObjectMapper reader = new ObjectMapper();
    private ArApAmountAccess amounts;
    private MockMvc mvc;
    private final JwtUtil jwt = new JwtUtil();
    private AuthenticatedActor sales;
    private AuthenticatedActor production;

    @BeforeEach
    void setUp() {
        sales = actor(1L, "finance_manager");
        ReflectionTestUtils.setField(jwt, "secret", "test-only-counterparty-signing-key-123456789");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        production = actor(3L, "production_manager");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("ALL");
        var permissions = new PermissionServiceImpl();
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of(
                "finance_manager", Map.of("sales", "rw", "finance", "rw"),
                "production_manager", Map.of("finance", "-")));
        var factoryPermissions = mock(FactoryModuleConfigRepository.class);
        when(factoryPermissions.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(factoryConfig));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryPermissions);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", thresholds);
        var scopes = new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc);
        amounts = new ArApAmountAccess(new PriceVisibility(permissions), users, scopes);
        var json = new ObjectMapper().registerModule(new JavaTimeModule()).registerModule(new SimpleModule("price-sensitive")
                .setSerializerModifier(new PriceSensitiveSerializerModifier()));
        var priceAdvice = new PriceFieldResponseAdvice();
        ReflectionTestUtils.setField(priceAdvice, "permissionService", permissions);
        ReflectionTestUtils.setField(priceAdvice, "userRepository", users);

        // Fresh DTOs per call, as the mapper produces them.
        var customers = mock(CustomerService.class);
        when(customers.getCustomersWithOutstandingBalance(FACTORY)).thenAnswer(i -> List.of(CustomerDTO.builder()
                .id("C1").factoryId(FACTORY).name("客户甲").creditLimit(new BigDecimal("200")).currentBalance(new BigDecimal("42")).build()));
        var suppliers = mock(SupplierService.class);
        when(suppliers.getSuppliersWithOutstandingBalance(FACTORY)).thenAnswer(i -> List.of(SupplierDTO.builder()
                .id("S1").name("供应商乙").creditLimit(new BigDecimal("300")).currentBalance(new BigDecimal("55")).build()));

        var customerController = new CustomerController(customers, null, null, null);
        ReflectionTestUtils.setField(customerController, "arApAmountAccess", amounts);
        // Unrestricted record scope (ALL): recordCreatorIds == null. SEC-COUNTERPARTY-FIELDS-1202 filters by it.
        var rowScope = mock(BusinessRowScope.class);
        when(rowScope.recordCreatorIds(FACTORY)).thenReturn(null);
        ReflectionTestUtils.setField(customerController, "counterpartyRowScope", rowScope);
        var supplierController = new SupplierController(suppliers, null, null, null, json);
        ReflectionTestUtils.setField(supplierController, "arApAmountAccess", amounts);
        ReflectionTestUtils.setField(supplierController, "counterpartyRowScope", mock(BusinessRowScope.class));
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "userRepository", users);
        mvc = MockMvcBuilders.standaloneSetup(customerController, supplierController)
                .setControllerAdvice(priceAdvice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(auth, new PermissionInterceptor(permissions, users, json))
                .build();
    }

    @Test
    void platformTokenMasksBothRostersWhileFactoryFinanceSeesAmounts() throws Exception {
        JsonNode customer = row(call(CUSTOMERS, sales), "客户甲");
        JsonNode supplier = row(call(SUPPLIERS, sales), "供应商乙");
        assertThat(customer.path("currentBalance").decimalValue()).isEqualByComparingTo("42");
        assertThat(supplier.path("currentBalance").decimalValue()).isEqualByComparingTo("55");
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 9L, null, "platform_admin");
        JsonNode maskedCustomer = row(call(CUSTOMERS, platform), "客户甲");
        JsonNode maskedSupplier = row(call(SUPPLIERS, platform), "供应商乙");
        assertNoAmounts(maskedCustomer);
        assertNoAmounts(maskedSupplier);
        assertThat(maskedCustomer.path("arApAmountNotice").asText()).isNotBlank();
        assertThat(maskedSupplier.path("arApAmountNotice").asText()).isNotBlank();
    }

    @Test
    void platformDashboardExceptionKeepsAmountsVisible() throws Exception {
        var service = mock(com.cretas.aims.service.smartbi.SmartBIService.class);
        when(service.getExecutiveDashboard(FACTORY, "month")).thenReturn(
                com.cretas.aims.dto.smartbi.DashboardResponse.builder().kpiCards(List.of(
                        com.cretas.aims.dto.smartbi.KPICard.builder().key("total_revenue")
                                .title("总营收").value("7833.47").rawValue(new BigDecimal("7833.47"))
                                .unit("元").build())).build());
        var controller = new SmartBIDashboardController(
                mock(com.cretas.aims.service.smartbi.SalesAnalysisService.class),
                mock(com.cretas.aims.service.smartbi.DepartmentAnalysisService.class),
                mock(com.cretas.aims.service.smartbi.RegionAnalysisService.class),
                mock(com.cretas.aims.service.smartbi.FinanceAnalysisService.class),
                mock(com.cretas.aims.service.smartbi.InventoryHealthAnalysisService.class),
                mock(com.cretas.aims.service.smartbi.ProcurementAnalysisService.class),
                mock(com.cretas.aims.service.smartbi.RecommendationService.class), service, null, null);
        var platform = new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 9L, null, "platform_admin");
        var response = MockMvcBuilders.standaloneSetup(controller).build()
                .perform(get("/api/mobile/" + FACTORY + "/smart-bi/dashboard/executive")
                        .param("period", "month").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, platform))
                .andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(reader.readTree(response.getContentAsString(StandardCharsets.UTF_8))
                .at("/data/kpiCards/0/rawValue").decimalValue()).isEqualByComparingTo("7833.47");
    }

    /** The decision the endpoints use: {@code counterpartyOrDenied} for the request actor. */
    private ArApAmountAccess.Decision counterpartyDecision(AuthenticatedActor actor) {
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            return ArApAmountAccess.counterpartyOrDenied(amounts, FACTORY);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private static void assertNoAmounts(JsonNode row) {
        for (String key : List.of("creditLimit", "currentBalance")) {
            assertThat(row.path(key).isNull() || row.path(key).isMissingNode()).as("%s must be hidden: %s", key, row)
                    .isTrue();
        }
    }

    private static JsonNode row(JsonNode body, String name) {
        assertThat(body.path("success").asBoolean()).as(body.toString()).isTrue();
        JsonNode data = body.path("data");
        assertThat(data.size()).as(body.toString()).isEqualTo(1);
        assertThat(data.get(0).path("name").asText()).isEqualTo(name);
        return data.get(0);
    }

    private JsonNode call(String url, AuthenticatedActor actor) throws Exception {
        MockHttpServletResponse response = mvc.perform(get(url).header("Authorization", "Bearer " + (actor.isPlatformAdmin()
                ? jwt.generatePlatformToken(actor.id(), "platform", actor.role())
                : jwt.generateToken(actor.id(), FACTORY, "finance", actor.role())))).andReturn().getResponse();
        String raw = response.getContentAsString(StandardCharsets.UTF_8);
        System.out.println("OUTSTANDING|" + url.substring(url.lastIndexOf('/', url.lastIndexOf('/') - 1)) + "|"
                + actor.role() + "|" + response.getStatus() + "|" + raw);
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
