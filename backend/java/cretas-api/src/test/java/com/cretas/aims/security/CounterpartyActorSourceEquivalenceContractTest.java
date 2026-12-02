package com.cretas.aims.security;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.config.PriceSensitiveContextFilter;
import com.cretas.aims.controller.CustomerCreditController;
import com.cretas.aims.controller.SupplierAdmissionController;
import com.cretas.aims.controller.SupplierController;
import com.cretas.aims.dto.customer.CreditStatusDTO;
import com.cretas.aims.entity.Supplier;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.service.SupplierAdmissionRuleService;
import com.cretas.aims.service.SupplierService;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.crm.CustomerCreditCheckService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * SEC-CUSTSTATS-SKU-1201 job 3: equivalence evidence for 650b330b77, where the private
 * {@code ArApAmountAccess.currentCounterparty} switched its identity source from
 * {@code AuthenticatedActor.fromCurrentRequest()} to {@code fromCurrentExecution()}.
 *
 * <p>Real HTTP requests through MockMvc into the real CustomerCredit / Supplier / SupplierAdmission
 * controllers with the real {@link PermissionInterceptor}, {@link PriceFieldResponseAdvice},
 * {@link PriceSensitiveContextFilter} and {@link ArApAmountAccess} decision; only data sources are mocked
 * (same fixture as {@code CounterpartyArApAmountAccessContractTest}). Each case asserts the response
 * field by field and prints one {@code EQUIV|case|status|body} line (keys sorted, wall-clock {@code timestamp} / {@code generatedAt} removed)
 * so the run before and after the change can be diffed line by line.</p>
 *
 * <p>The {@code *WithLeakedTrustedActor} cases open a privileged {@code trustedAsyncScope} on the request
 * thread: inside a request the new source must still use the request's own actor, exactly like the old one.</p>
 */
class CounterpartyActorSourceEquivalenceContractTest {
    private static final String FACTORY = "B381-LOCAL";
    private static final String ROOT = "/api/mobile/" + FACTORY;
    private static final String SUPPLIERS = ROOT + "/suppliers/S1/statistics";
    private static final String ADMISSION = ROOT + "/supplier-admission/report/S1";
    private static final String CREDIT = ROOT + "/customers/C1/credit-status";
    private static final String NOTICE = "没有查看往来金额的权限";

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    private final BusinessRowScope rowScope = mock(BusinessRowScope.class);
    private final ObjectMapper canonical = new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
    private MockMvc mvc;
    private AuthenticatedActor sales;
    private AuthenticatedActor procurement;
    private AuthenticatedActor denied;

    @BeforeEach
    void setUp() {
        sales = actor(1L, "sales_manager");
        procurement = actor(2L, "procurement_manager");
        denied = actor(3L, "production_manager");
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("ALL");
        var permissions = new PermissionServiceImpl();
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of(
                "sales_manager", Map.of("sales", "rw", "finance", "-"),
                "procurement_manager", Map.of("procurement", "rw", "finance", "-"),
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
        when(suppliers.getSupplierStatistics(FACTORY, "S1")).thenReturn(Map.of(
                "supplierId", "S1", "totalOrders", 4L, "creditLimit", amount("200"),
                "currentBalance", amount("78"), "pendingPayable", amount("77"), "paidAmount", amount("92")));
        when(creditService.checkCreditAvailable(eq(FACTORY), eq("C1"), any())).thenReturn(
                CreditStatusDTO.builder().creditLimit(amount("200")).used(amount("42")).available(amount("158"))
                        .utilizationRate(amount("0.21")).suggestedAction("Available ¥158").exceeds(true).build());

        var supplierController = new SupplierController(suppliers, null, null, null, json);
        var admission = new SupplierAdmissionController(admissionService, supplierRepository);
        for (Object controller : new Object[]{supplierController, admission}) {
            ReflectionTestUtils.setField(controller, "arApAmountAccess", amounts);
        }
        ReflectionTestUtils.setField(supplierController, "counterpartyRowScope", rowScope);
        mvc = MockMvcBuilders.standaloneSetup(supplierController, admission,
                        new CustomerCreditController(creditService, amounts))
                .setControllerAdvice(priceAdvice, new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .addFilters(new PriceSensitiveContextFilter())
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .build();
    }

    @Test
    void customerCreditPositiveAndNegativeAccounts() throws Exception {
        JsonNode ok = call("credit.sales", sales, CREDIT, 200);
        assertThat(ok.path("success").asBoolean()).isTrue();
        assertThat(ok.path("data").path("creditLimit").decimalValue()).isEqualByComparingTo("200");
        assertThat(ok.path("data").path("used").decimalValue()).isEqualByComparingTo("42");
        assertThat(ok.path("data").path("available").decimalValue()).isEqualByComparingTo("158");
        assertThat(ok.path("data").path("utilizationRate").decimalValue()).isEqualByComparingTo("0.21");
        assertThat(ok.path("data").path("exceeds").asBoolean()).isTrue();

        JsonNode no = call("credit.denied", denied, CREDIT, 403);
        assertThat(no.path("success").asBoolean()).isFalse();
        assertThat(no.path("message").asText()).isEqualTo(NOTICE);
        assertThat(no.has("data") && !no.get("data").isNull()).as(no.toString()).isFalse();

        JsonNode leaked;
        try (var ignored = AuthenticatedActor.trustedAsyncScope(sales)) {
            leaked = call("credit.deniedWithLeakedTrustedActor", denied, CREDIT, 403);
        }
        assertThat(leaked).isEqualTo(no);
    }

    @Test
    void supplierStatisticsPositiveAndNegativeAccounts() throws Exception {
        JsonNode ok = call("supplier.procurement", procurement, SUPPLIERS, 200);
        assertThat(ok.path("data").path("totalOrders").asLong()).isEqualTo(4L);
        assertThat(ok.path("data").path("currentBalance").decimalValue()).isEqualByComparingTo("78");
        assertThat(ok.path("data").path("creditLimit").decimalValue()).isEqualByComparingTo("200");
        assertThat(ok.path("data").path("pendingPayable").decimalValue()).isEqualByComparingTo("77");
        assertThat(ok.path("data").path("paidAmount").decimalValue()).isEqualByComparingTo("92");
        assertThat(ok.path("data").has("arApAmountNotice")).isFalse();

        JsonNode leaked;
        try (var ignored = AuthenticatedActor.trustedAsyncScope(procurement)) {
            leaked = call("supplier.deniedWithLeakedTrustedActor", denied, SUPPLIERS, -1);
        }
        JsonNode no = call("supplier.denied", denied, SUPPLIERS, -1);
        assertThat(leaked).isEqualTo(no);
        assertNoSupplierAmounts(no);

        // Negative on the positive account itself: same account once the AR/AP amount grant is revoked.
        revokeSupplementalRoles();
        JsonNode revoked = call("supplier.procurementRevoked", procurement, SUPPLIERS, 200);
        assertThat(revoked.path("data").path("totalOrders").asLong()).isEqualTo(4L);
        assertNoSupplierAmounts(revoked);
        assertThat(revoked.path("data").path("arApAmountNotice").asText()).isEqualTo(NOTICE);
    }

    @Test
    void supplierAdmissionPositiveAndNegativeAccounts() throws Exception {
        JsonNode ok = call("admission.procurement", procurement, ADMISSION, 200);
        assertThat(ok.path("data").path("supplier").path("id").asText()).isEqualTo("S1");
        assertThat(ok.path("data").path("supplier").path("currentBalance").decimalValue()).isEqualByComparingTo("78");
        assertThat(ok.path("data").path("supplier").path("creditLimit").decimalValue()).isEqualByComparingTo("200");
        assertThat(ok.path("data").path("admissionEvaluation").path("admitted").asBoolean()).isTrue();
        assertThat(ok.path("data").has("arApAmountNotice")).isFalse();

        JsonNode no = call("admission.denied", denied, ADMISSION, 200);
        assertThat(no.path("data").path("supplier").path("id").asText()).isEqualTo("S1");
        assertThat(no.path("data").path("admissionEvaluation").path("admitted").asBoolean()).isTrue();
        assertThat(no.path("data").path("supplier").path("currentBalance").isNull()
                || no.path("data").path("supplier").path("currentBalance").isMissingNode()).as(no.toString()).isTrue();
        assertThat(no.path("data").path("supplier").path("creditLimit").isNull()
                || no.path("data").path("supplier").path("creditLimit").isMissingNode()).as(no.toString()).isTrue();
        assertThat(no.path("data").path("arApAmountNotice").asText()).isEqualTo(NOTICE);

        JsonNode leaked;
        try (var ignored = AuthenticatedActor.trustedAsyncScope(procurement)) {
            leaked = call("admission.deniedWithLeakedTrustedActor", denied, ADMISSION, 200);
        }
        assertThat(leaked).isEqualTo(no);
    }

    private static void assertNoSupplierAmounts(JsonNode body) {
        for (String key : List.of("currentBalance", "creditLimit", "pendingPayable", "paidAmount")) {
            assertThat(body.path("data").has(key) && !body.path("data").get(key).isNull())
                    .as("%s must be hidden: %s", key, body).isFalse();
        }
    }

    private void revokeSupplementalRoles() {
        when(thresholds.getString(FACTORY, ThresholdKeys.FINANCE_PERMISSION_AR_AP_AMOUNT_VIEW, null)).thenReturn("");
    }

    /** expectedStatus -1 = record whatever comes back (still printed and diffed before/after). */
    private JsonNode call(String name, AuthenticatedActor actor, String url, int expectedStatus) throws Exception {
        MockHttpServletResponse response = mvc.perform(get(url).requestAttr("userId", actor.id())
                .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andReturn().getResponse();
        String raw = response.getContentAsString(StandardCharsets.UTF_8);
        JsonNode body = raw.isBlank() ? canonical.createObjectNode() : canonical.readTree(raw);
        // Wall-clock fields only (ApiResponse.timestamp, admission report generatedAt); every other field stays.
        if (body instanceof ObjectNode object) object.remove("timestamp");
        if (body.path("data") instanceof ObjectNode data) data.remove("generatedAt");
        Object sorted = canonical.convertValue(body, Object.class);
        if (sorted instanceof Map<?, ?> map) sorted = new TreeMap<>(map);
        System.out.println("EQUIV|" + name + "|" + response.getStatus() + "|" + canonical.writeValueAsString(sorted));
        if (expectedStatus > 0) assertThat(response.getStatus()).as(name + " " + raw).isEqualTo(expectedStatus);
        return body;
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
