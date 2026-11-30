package com.cretas.aims.ai.tool.impl.workdesk;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.CustomerQualityStandard;
import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.repository.CustomerQualityStandardRepository;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.security.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import java.math.BigDecimal;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * B563: customer_quality_standard stays open to quality inspectors (ToolRbacEnforcer registers it as not
 * gated), but a restricted caller only gets the standards for a customer outside its row scope, and a
 * missing customer must be indistinguishable from a hidden one. Runs through the real tool.execute entry
 * with the real BusinessRowScope and a trusted actor.
 */
class CustomerQualityStandardScopeContractTest {
    private static final String HINT = "可能另有未登记的客户特殊要求，请向有权限的同事确认后再放行。";
    private static final String[] IDENTITY = {"private-customer", "PRIVATE_TYPE", "private-industry", "secret-notes"};
    private final DataScopeResolver scopes = mock(DataScopeResolver.class);
    private final BusinessRowScope rowScope = new BusinessRowScope(scopes, mock(JdbcTemplate.class));
    private final CustomerRepository customers = mock(CustomerRepository.class);
    private final CustomerQualityStandardRepository standards = mock(CustomerQualityStandardRepository.class);
    private final AuthenticatedActor actor =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", "quality_inspector");
    private final Map<String, Object> context = Map.of("factoryId", "F006", "userId", 42L, "userRole", "quality_inspector");
    private final CustomerQualityStandardTool tool = new CustomerQualityStandardTool();

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(tool, "objectMapper", new ObjectMapper());
        ReflectionTestUtils.setField(tool, "businessRowScope", rowScope);
        ReflectionTestUtils.setField(tool, "customerRepository", customers);
        ReflectionTestUtils.setField(tool, "customerQualityStandardRepository", standards);
        when(scopes.resolveCreatedByChain(any())).thenReturn(List.of(42L));
        when(standards.findByFactoryIdAndCustomerIdAndActiveTrue(anyString(), anyString())).thenReturn(List.of());
        customer("own", "F006", 42L, "visible-customer", "VISIBLE_TYPE", "visible-industry");
        customer("other", "F006", 99L, "private-customer", "PRIVATE_TYPE", "private-industry");
        customer("foreign", "F-OTHER", 42L, "private-customer", "PRIVATE_TYPE", "private-industry");
        customer("reg-other", "F006", 99L, "private-customer", "PRIVATE_TYPE", "private-industry");
        CustomerQualityStandard registered = CustomerQualityStandard.builder().factoryId("F006").customerId("reg-other")
                .standardCode("REG-01").standardName("registered-colony-limit").category("MICRO")
                .limitValue(new BigDecimal("100")).unit("CFU/g").build();
        when(standards.findByFactoryIdAndCustomerIdAndActiveTrue("F006", "reg-other")).thenReturn(List.of(registered));
    }

    private void customer(String id, String factoryId, Long createdBy, String name, String type, String industry) {
        Customer c = new Customer();
        c.setId(id); c.setFactoryId(factoryId); c.setCreatedBy(createdBy); c.setName(name);
        c.setCustomerType(type); c.setIndustry(industry); c.setNotes("质量要求 secret-notes");
        when(customers.findByIdAndFactoryId(id, "F006")).thenReturn(Optional.of(c));
    }

    private void scope(DataScope scope) {
        when(scopes.resolve(42L)).thenReturn(DataScopeContext.builder().factoryId("F006").userId(42L)
                .roleCode("quality_inspector").scope(scope).build());
    }

    private String call(String customerId) throws Exception {
        var call = ToolCall.builder().id("qualstd").function(ToolCall.FunctionCall.builder()
                .name(tool.getToolName()).arguments("{\"customerId\":\"" + customerId + "\"}").build()).build();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) { return tool.execute(call, context); }
    }

    @Test
    void selfInspectorGetsStandardsButNoIdentityForOutOfScopeCustomer() throws Exception {
        scope(DataScope.SELF);
        String hidden = call("other");
        assertThat(hidden).contains("\"success\":true", "微生物总数", "FACTORY_DEFAULT").doesNotContain(IDENTITY);
        assertThat(hidden).doesNotContain("customerFound", "customerName", "customerType", "industry");
        assertThat(hidden).contains(HINT);
    }

    @Test
    void missingAndOutOfScopeCustomersGetTheSameReply() throws Exception {
        scope(DataScope.SELF);
        String hidden = call("other");
        String missing = call("missing-x");
        assertThat(hidden).contains(HINT);
        assertThat(missing).contains(HINT);
        assertThat(missing.replace("missing-x", "other")).isEqualTo(hidden);
        assertThat(call("foreign").replace("foreign", "other")).isEqualTo(hidden);
        scope(DataScope.DEPT_AND_BELOW);
        assertThat(call("other")).contains(HINT);
        assertThat(call("missing-x")).contains(HINT);
        assertThat(call("missing-x").replace("missing-x", "other")).isEqualTo(call("other"));
    }

    @Test
    void registeredStandardsStillReturnedForOutOfScopeCustomerWithoutIdentity() throws Exception {
        scope(DataScope.SELF);
        String reply = call("reg-other");
        assertThat(reply).contains("registered-colony-limit", "CUSTOMER_REGISTERED", "≤ 100 CFU/g")
                .doesNotContain(IDENTITY);
    }

    @Test
    void inScopeAndAllCallersKeepCustomerIdentity() throws Exception {
        scope(DataScope.SELF);
        assertThat(call("own")).contains("visible-customer", "VISIBLE_TYPE", "visible-industry", "\"customerFound\":true")
                .doesNotContain(HINT);
        scope(DataScope.ALL);
        assertThat(call("other")).contains("private-customer", "PRIVATE_TYPE", "private-industry", "secret-notes")
                .doesNotContain(HINT);
        assertThat(call("reg-other")).contains("private-customer", "registered-colony-limit").doesNotContain(HINT);
        assertThat(call("missing-x")).contains("\"customerFound\":false", "未找到").doesNotContain(HINT);
    }
}
