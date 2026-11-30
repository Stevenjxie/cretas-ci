package com.cretas.aims.ai.tool.impl.crm;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.CustomerService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CustomerActiveScopeRegressionContractTest {
    @Test
    void httpAndToolCallSameActiveCustomerDecision() throws Exception {
        DataScopeResolver scopes = mock(DataScopeResolver.class);
        when(scopes.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L).scope(DataScope.ALL).build());
        var jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var interceptor = new com.cretas.aims.security.DataScopeRouteInterceptor(scopes, jdbc);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales");
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/mobile/F006/customers/active");
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
        request.setAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, Map.of("factoryId", "F006"));
        request.setAttribute(org.springframework.web.servlet.HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/mobile/{factoryId}/customers/active");
        var handler = new org.springframework.web.method.HandlerMethod(new Probe(), Probe.class.getMethod("get"));
        CustomerActiveTool tool = new CustomerActiveTool();
        ReflectionTestUtils.setField(tool, "customerService", mock(CustomerService.class));
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "businessRowScope", new BusinessRowScope(scopes, jdbc));
        ToolCall call = ToolCall.builder().id("same-decision").function(ToolCall.FunctionCall.builder()
                .name("customer_active").arguments("{}").build()).build();
        try (var decision = mockStatic(com.cretas.aims.security.DataScopeRouteInterceptor.class, CALLS_REAL_METHODS);
             var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            interceptor.preHandle(request, new org.springframework.mock.web.MockHttpServletResponse(), handler);
            tool.execute(call, Map.of("factoryId", "F006", "userId", 42L, "userRole", "sales"));
            decision.verify(() -> com.cretas.aims.security.DataScopeRouteInterceptor.requireActiveCustomerScope(any()), times(2));
        }
    }

    public static class Probe { public void get() {} }
    @Test
    void wrongFactoryActorCannotReadActiveCustomers() throws Exception {
        CustomerActiveTool tool = new CustomerActiveTool();
        CustomerService customers = mock(CustomerService.class);
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "businessRowScope",
                new BusinessRowScope(mock(DataScopeResolver.class), mock(org.springframework.jdbc.core.JdbcTemplate.class)));
        ToolCall call = ToolCall.builder().id("wrong-factory").function(ToolCall.FunctionCall.builder()
                .name("customer_active").arguments("{}").build()).build();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F007", "sales"))) {
            String result = tool.execute(call, Map.of("factoryId", "F006", "userId", 42L, "userRole", "sales"));
            assertThat(result).doesNotContain("private-customer");
        }
        verify(customers, never()).getActiveCustomers(anyString());
    }
    @Test
    void allScopeStillReadsActiveCustomers() throws Exception {
        CustomerActiveTool tool = new CustomerActiveTool();
        CustomerService customers = mock(CustomerService.class);
        DataScopeResolver scopes = mock(DataScopeResolver.class);
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "businessRowScope",
                new BusinessRowScope(scopes, mock(org.springframework.jdbc.core.JdbcTemplate.class)));
        when(scopes.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L).scope(DataScope.ALL).build());
        CustomerDTO customer = new CustomerDTO(); customer.setName("allowed-customer");
        when(customers.getActiveCustomers("F006")).thenReturn(List.of(customer));
        ToolCall call = ToolCall.builder().id("all-test").function(ToolCall.FunctionCall.builder()
                .name("customer_active").arguments("{}").build()).build();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales"))) {
            assertThat(tool.execute(call, Map.of("factoryId", "F006", "userId", 42L, "userRole", "sales")))
                    .contains("allowed-customer");
        }
        verify(customers).getActiveCustomers("F006");
    }
    @Test
    void selfScopeCannotReadFactoryWideActiveCustomers() throws Exception {
        CustomerActiveTool tool = new CustomerActiveTool();
        CustomerService customers = mock(CustomerService.class);
        DataScopeResolver scopes = mock(DataScopeResolver.class);
        BusinessRowScope rowScope = new BusinessRowScope(scopes, mock(org.springframework.jdbc.core.JdbcTemplate.class));
        ReflectionTestUtils.setField(tool, "customerService", customers);
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        if (org.springframework.util.ReflectionUtils.findField(CustomerActiveTool.class, "dataScopeResolver") != null)
            ReflectionTestUtils.setField(tool, "dataScopeResolver", scopes);
        if (org.springframework.util.ReflectionUtils.findField(CustomerActiveTool.class, "businessRowScope") != null)
            ReflectionTestUtils.setField(tool, "businessRowScope", rowScope);
        when(scopes.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L).scope(DataScope.SELF).build());
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        CustomerDTO customer = new CustomerDTO();
        customer.setName("private-customer");
        lenient().when(customers.getActiveCustomers("F006")).thenReturn(List.of(customer));
        ToolCall call = ToolCall.builder().id("scope-test").function(ToolCall.FunctionCall.builder()
                .name("customer_active").arguments("{}").build()).build();
        String response;
        try (var ignored = AuthenticatedActor.trustedAsyncScope(
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "sales"))) {
            response = tool.execute(call, Map.of("factoryId", "F006", "userId", 42L, "userRole", "sales"));
        }
        assertThat(response).doesNotContain("private-customer");
        verify(customers, never()).getActiveCustomers("F006");
    }
}
