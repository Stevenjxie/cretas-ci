package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.RoleDefinitionRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.service.SkuAssemblyService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ReflectionUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SEC-CUSTSTATS-SKU-1201: {@code sku_assemble} may only bind a customer the caller can see. The customer
 * name ends up in the SKU code / name and the reply, so binding an out-of-scope customer is both a write
 * outside the caller's data scope and a read of that customer's name.
 *
 * <p>Real tool entry ({@code execute}) and the real {@link BusinessRowScope} / {@link DataScopeResolver}
 * decision; only data sources (users, scope JDBC lookup, customer rows, the SKU service) are mocked.</p>
 */
class SkuAssembleToolCustomerScopeContractTest {
    private static final String FACTORY = "F-SKU";
    private static final String ROLE = "production_manager";
    private static final long CALLER = 1L;

    private final UserRepository users = mock(UserRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final SkuAssemblyService skus = mock(SkuAssemblyService.class);
    private final ObjectMapper json = new ObjectMapper();
    private SkuAssembleTool tool;

    @BeforeEach
    void setUp() {
        var user = new User();
        user.setId(CALLER);
        user.setRoleCode(ROLE);
        user.setFactoryId(FACTORY);
        user.setIsActive(true);
        when(users.findById(CALLER)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(CALLER, FACTORY)).thenReturn(Optional.of(user));
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), anyString())).thenReturn("SELF");

        Customer outside = customer("CX", "外厂客户", 99L);
        Customer longer = customer("CB", "汇庭食品连锁", 99L);
        Customer own = customer("CA", "汇庭食品", CALLER);
        // Out-of-scope rows first: the old "first contains-match" rule would have picked them.
        when(customers.findByFactoryIdAndIsActive(FACTORY, true)).thenReturn(List.of(outside, longer, own));
        when(customers.findByIdAndFactoryId("CX", FACTORY)).thenReturn(Optional.of(outside));
        when(customers.findByIdAndFactoryId("CA", FACTORY)).thenReturn(Optional.of(own));

        when(skus.assemblesku(eq(FACTORY), eq("T1"), any(), any(), isNull(), anyLong())).thenAnswer(inv -> {
            var sku = new ProductType();
            sku.setId("SKU-1");
            sku.setTemplateId("T1");
            sku.setCustomerId(inv.getArgument(2));
            sku.setCode("CP-" + inv.getArgument(2));
            sku.setName("sku-" + inv.getArgument(2));
            return sku;
        });

        tool = new SkuAssembleTool();
        ReflectionTestUtils.setField(tool, "objectMapper", json);
        ReflectionTestUtils.setField(tool, "skuAssemblyService", skus);
        ReflectionTestUtils.setField(tool, "productTypeRepository", mock(ProductTypeRepository.class));
        ReflectionTestUtils.setField(tool, "customerRepository", customers);
        // Set only when the field exists so the same file measures the pre-fix tool (red-before reading);
        // the scope behaviour itself is asserted by outcomes below, not by the field's presence.
        if (ReflectionUtils.findField(SkuAssembleTool.class, "businessRowScope") != null) {
            var scopes = new DataScopeResolver(users, mock(RoleDefinitionRepository.class), jdbc);
            ReflectionTestUtils.setField(tool, "businessRowScope", new BusinessRowScope(scopes, jdbc));
        }
    }

    @Test
    void exactNameOfOwnCustomerBindsThatCustomer() throws Exception {
        JsonNode data = run("{\"templateId\":\"T1\",\"customerName\":\"汇庭食品\"}");
        assertThat(data.path("message").asText()).isEqualTo("SKU创建成功: CP-CA");
        assertThat(data.path("data").path("customerId").asText()).isEqualTo("CA");
        verify(skus).assemblesku(eq(FACTORY), eq("T1"), eq("CA"), any(), isNull(), anyLong());
    }

    @Test
    void exactNameOfOutOfScopeCustomerIsRefused() throws Exception {
        assertRefused("{\"templateId\":\"T1\",\"customerName\":\"外厂客户\"}");
    }

    @Test
    void fragmentThatUsedToMatchIsRefusedWithoutListingNames() throws Exception {
        assertRefused("{\"templateId\":\"T1\",\"customerName\":\"汇庭\"}");
        assertRefused("{\"templateId\":\"T1\",\"customerName\":\"汇庭食品连锁集团\"}");
    }

    @Test
    void explicitOutOfScopeIdIsRefusedLikeAMissingOne() throws Exception {
        String outOfScope = assertRefused("{\"templateId\":\"T1\",\"customerId\":\"CX\"}");
        String missing = assertRefused("{\"templateId\":\"T1\",\"customerId\":\"NOPE\"}");
        assertThat(outOfScope).isEqualTo(missing);
    }

    @Test
    void wholeFactoryScopeStillResolvesAnyExactName() throws Exception {
        when(jdbc.queryForObject(anyString(), eq(String.class), eq(FACTORY), eq(ROLE))).thenReturn("ALL");
        JsonNode data = run("{\"templateId\":\"T1\",\"customerName\":\"外厂客户\"}");
        assertThat(data.path("data").path("customerId").asText()).isEqualTo("CX");
    }

    /** Returns the refusal payload so callers can compare wording. */
    private String assertRefused(String arguments) throws Exception {
        JsonNode data = run(arguments);
        String text = data.toString();
        assertThat(data.path("message").asText()).as(text).isEqualTo("未找到可访问的客户");
        for (String leak : List.of("CX", "CB", "外厂客户", "汇庭食品连锁", "activeCustomerCount", "skuCode")) {
            assertThat(text).as(leak).doesNotContain(leak);
        }
        verify(skus, never()).assemblesku(any(), any(), any(), any(), any(), any());
        return text;
    }

    private JsonNode run(String arguments) throws Exception {
        var call = ToolCall.builder().id("sku").function(ToolCall.FunctionCall.builder()
                .name(tool.getToolName()).arguments(arguments).build()).build();
        Map<String, Object> context = Map.of("factoryId", FACTORY, "userId", CALLER, "userRole", ROLE);
        String response;
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, CALLER, FACTORY, ROLE))) {
            response = tool.execute(call, context);
        }
        JsonNode root = json.readTree(response);
        assertThat(root.path("success").asBoolean()).as(response).isTrue();
        return root.path("data");
    }

    private static Customer customer(String id, String name, Long createdBy) {
        var customer = new Customer();
        customer.setId(id);
        customer.setName(name);
        customer.setFactoryId(FACTORY);
        customer.setCreatedBy(createdBy);
        customer.setIsActive(true);
        return customer;
    }
}
