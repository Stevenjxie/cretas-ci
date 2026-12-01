package com.cretas.aims.controller;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.FactoryModuleConfig;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.ConversionRepository;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductWorkProcessRepository;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.bom.BomProcessInjectionConfigRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.bom.BomSeasoningItemRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.SkuAssemblyService;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.impl.ProductTypeServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretRecipeGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.ReflectionUtils;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * SEC-SKU-WEB-1201: the web SKU assembly ({@code POST /product-types/assemble-sku}) and the code preview
 * ({@code GET /product-types/preview-code}) may only resolve a customer the caller can see. The customer's
 * name goes into the SKU code / name / relatedCustomer (assembly) or its initials into the code (preview),
 * so an out-of-scope id is both a write outside the caller's scope and a read of that customer.
 *
 * <p>Real HTTP requests through MockMvc into the real {@link ProductTypeController} with the real
 * {@link PermissionInterceptor}, the real {@link SkuAssemblyService} / {@link ProductTypeServiceImpl} and
 * the real {@link BusinessRowScope} / {@link DataScopeResolver} decision; only data sources are mocked.</p>
 */
class ProductTypeSkuCustomerScopeContractTest {
    private static final String FACTORY = "F-SKU";
    private static final String ROOT = "/api/mobile/" + FACTORY + "/product-types";
    private static final long SELF_USER = 1L;
    private static final long ALL_USER = 2L;

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final ProductTypeRepository products = mock(ProductTypeRepository.class);
    private final ConversionRepository conversions = mock(ConversionRepository.class);
    private final ProductWorkProcessRepository processes = mock(ProductWorkProcessRepository.class);
    private final BomRecipeRepository recipes = mock(BomRecipeRepository.class);
    private final MobileService mobile = mock(MobileService.class);
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private MockMvc mvc;
    private AuthenticatedActor self;
    private AuthenticatedActor whole;

    @BeforeEach
    void setUp() {
        // production_manager: factory-configured SELF; dispatcher: factory-configured ALL. Both hold production rw.
        self = actor(SELF_USER, "production_manager", "SELF");
        whole = actor(ALL_USER, "dispatcher", "ALL");
        var permissions = new PermissionServiceImpl();
        var factoryConfig = new FactoryModuleConfig();
        factoryConfig.setFactoryId(FACTORY);
        factoryConfig.setRoleModuleOverride(Map.of(
                "production_manager", Map.of("production", "rw"),
                "dispatcher", Map.of("production", "rw")));
        var factoryPermissions = mock(FactoryModuleConfigRepository.class);
        when(factoryPermissions.findByFactoryIdAndConfigVersion(FACTORY, 1)).thenReturn(List.of(factoryConfig));
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", factoryPermissions);
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        ReflectionTestUtils.setField(permissions, "thresholdResolver", mock(ThresholdResolverService.class));

        when(customers.findByIdAndFactoryId("CA", FACTORY)).thenReturn(Optional.of(customer("CA", "汇庭食品", SELF_USER)));
        when(customers.findByIdAndFactoryId("CX", FACTORY)).thenReturn(Optional.of(customer("CX", "外厂客户", 99L)));
        when(customers.findByIdAndFactoryId("MISSING", FACTORY)).thenReturn(Optional.empty());

        var template = new ProductType();
        template.setId("T1");
        template.setFactoryId(FACTORY);
        template.setCode("TPL-1");
        template.setName("牛肉丸");
        when(products.findById("T1")).thenReturn(Optional.of(template));

        var sku = new SkuAssemblyService(products, customers, conversions, processes, recipes,
                mock(BomRecipeItemRepository.class), mock(BomSeasoningItemRepository.class),
                mock(BomProcessInjectionConfigRepository.class), mock(ProcessSecretRecipeGuard.class));
        var productTypes = new ProductTypeServiceImpl(products, json, customers, null, null);
        var user = new UserDTO();
        user.setId(SELF_USER);
        when(mobile.getUserFromToken("tok")).thenReturn(user);
        var controller = new ProductTypeController(productTypes, mobile, sku, null, null, null, null);
        // Set only when the field exists so the same file measures the pre-fix controller (red-before reading);
        // the scope behaviour itself is asserted by outcomes below, not by the field's presence.
        if (ReflectionUtils.findField(ProductTypeController.class, "businessRowScope") != null) {
            var scopes = new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc);
            ReflectionTestUtils.setField(controller, "businessRowScope", new BusinessRowScope(scopes, jdbc));
        }
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json))
                .addInterceptors(new PermissionInterceptor(permissions, users, json))
                .build();
    }

    @Test
    void inScopeCustomerIdAssemblesTheSku() throws Exception {
        JsonNode body = call(assemble(self, "CA"), 200);
        assertThat(body.path("success").asBoolean()).isTrue();
        assertThat(body.path("data").path("customerId").asText()).isEqualTo("CA");
        assertThat(body.path("data").path("relatedCustomer").asText()).isEqualTo("汇庭食品");
        assertThat(body.path("data").path("code").asText()).isEqualTo("CP-汇庭食品-牛肉丸");
        verify(products).save(any(ProductType.class));
    }

    @Test
    void outOfScopeCustomerIdIsRefusedLikeAMissingOneAndNothingIsCreated() throws Exception {
        JsonNode outside = call(assemble(self, "CX"), 404);
        assertThat(outside.path("success").asBoolean()).isFalse();
        assertThat(outside.path("message").asText()).isEqualTo("客户不存在: CX");
        assertThat(outside.toString()).doesNotContain("外厂客户");
        assertThat(outside.has("data") && !outside.get("data").isNull()).as(outside.toString()).isFalse();

        JsonNode missing = call(assemble(self, "MISSING"), 404);
        assertThat(missing.path("message").asText()).isEqualTo("客户不存在: MISSING");
        // Same shape as "does not exist": only the echoed id differs.
        assertThat(outside.toString().replace("CX", "MISSING")).isEqualTo(missing.toString());

        verify(products, never()).save(any(ProductType.class));
        verify(products, never()).existsByFactoryIdAndCode(anyString(), anyString());
        verifyNoInteractions(conversions, processes, recipes);
    }

    @Test
    void wholeFactoryAccountAssemblesWithAnySameFactoryCustomer() throws Exception {
        JsonNode body = call(assemble(whole, "CX"), 200);
        assertThat(body.path("data").path("customerId").asText()).isEqualTo("CX");
        assertThat(body.path("data").path("relatedCustomer").asText()).isEqualTo("外厂客户");
        verify(products).save(any(ProductType.class));
    }

    @Test
    void noCustomerIdPathIsUnchanged() throws Exception {
        JsonNode body = call(post(ROOT + "/assemble-sku").contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateId\":\"T1\"}"), self, 200);
        assertThat(body.path("data").path("code").asText()).isEqualTo("CP-通用-牛肉丸");
        assertThat(body.path("data").path("customerId").isNull()
                || body.path("data").path("customerId").isMissingNode()).isTrue();
    }

    @Test
    void previewCodeDoesNotDeriveFromAnOutOfScopeCustomer() throws Exception {
        String own = previewCode(self, "CA");
        String outside = previewCode(self, "CX");
        String missing = previewCode(self, "MISSING");
        String wholeOutside = previewCode(whole, "CX");
        // Positive controls: the id is resolved for an in-scope customer and for a whole-factory account.
        assertThat(own).isNotEqualTo(missing);
        assertThat(wholeOutside).isNotEqualTo(missing);
        // Out of scope = not found: no initials of the hidden customer's name.
        assertThat(outside).isEqualTo(missing);
    }

    private MockHttpServletRequestBuilder assemble(AuthenticatedActor actor, String customerId) {
        return post(ROOT + "/assemble-sku").contentType(MediaType.APPLICATION_JSON)
                .content("{\"templateId\":\"T1\",\"customerId\":\"" + customerId + "\"}")
                .requestAttr("userId", actor.id()).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                .header("Authorization", "Bearer tok");
    }

    private String previewCode(AuthenticatedActor actor, String customerId) throws Exception {
        JsonNode body = call(get(ROOT + "/preview-code").param("productCategory", "FINISHED_PRODUCT")
                .param("customerId", customerId), actor, 200);
        String code = body.path("data").path("code").asText();
        System.out.println("PREVIEW|" + actor.role() + "|" + customerId + "|" + code);
        return code;
    }

    private JsonNode call(MockHttpServletRequestBuilder request, AuthenticatedActor actor, int expected) throws Exception {
        return call(request.requestAttr("userId", actor.id()).requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)
                .header("Authorization", "Bearer tok"), expected);
    }

    private JsonNode call(RequestBuilder request, int expected) throws Exception {
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        String raw = response.getContentAsString(StandardCharsets.UTF_8);
        System.out.println("SKUWEB|" + response.getStatus() + "|" + raw);
        assertThat(response.getStatus()).as(raw).isEqualTo(expected);
        JsonNode body = raw.isBlank() ? json.createObjectNode() : json.readTree(raw);
        if (body instanceof com.fasterxml.jackson.databind.node.ObjectNode object) object.remove("timestamp");
        return body;
    }

    private AuthenticatedActor actor(long id, String role, String scope) {
        var user = new User();
        user.setId(id);
        user.setRoleCode(role);
        user.setFactoryId(FACTORY);
        user.setIsActive(true);
        when(users.findById(id)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(id, FACTORY)).thenReturn(Optional.of(user));
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq(role))).thenReturn(scope);
        return new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, id, FACTORY, role);
    }

    private static Customer customer(String id, String name, Long createdBy) {
        var c = new Customer();
        c.setId(id);
        c.setName(name);
        c.setFactoryId(FACTORY);
        c.setCreatedBy(createdBy);
        c.setIsActive(true);
        return c;
    }
}
