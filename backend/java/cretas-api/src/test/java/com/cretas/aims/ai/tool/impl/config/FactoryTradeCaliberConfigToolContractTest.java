package com.cretas.aims.ai.tool.impl.config;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.ConfirmationPolicy;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.IdempotencyPolicy;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolDescriptorPolicyResolver;
import com.cretas.aims.ai.tool.gateway.ToolExecutionCommand;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigStore;
import com.cretas.aims.service.governance.ToolSimilarityService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigActivation.PROPERTY;
import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService.NAME;
import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService.VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class FactoryTradeCaliberConfigToolContractTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"test|true|true", "test|false|false", "test||false", "test|on|false",
            "test|yes|false", "test|1|false", "test|TRUE|false", "prod|true|false",
            "pg-prod|true|false", "pg-prod,test|true|false", "''|true|false"})
    void withoutPilotOnlyExplicitStandaloneOptInEnablesTheTool(String profiles, String optIn, boolean enabled) {
        var environment = new MockEnvironment();
        environment.setDefaultProfiles("test");
        environment.setActiveProfiles(profiles.isEmpty() ? new String[0] : profiles.split(","));
        if (optIn != null) environment.setProperty(PROPERTY, optIn);
        assertThat(new FactoryTradeCaliberConfigTool(null, environment).isEnabled()).isEqualTo(enabled);
        assertThat(new FactoryTradeCaliberConfigTool(null, null).isEnabled()).isFalse();
    }

    @Test
    void approvedGatewayDescriptorAllowsOnlyHttpControllerWithConfirmationAndIdempotency() {
        var resolver = ToolDescriptorPolicyResolver.loadDefault();
        var actor = new ExecutionPrincipal("TEST-A", "FACTORY", "1", PrincipalType.FACTORY_USER,
                Set.of("factory_super_admin"), Set.of(), Set.of());
        for (var source : ToolExecutionSource.values()) {
            var command = new ToolExecutionCommand("test", "test", "test", NAME, VERSION, mapper.createObjectNode(),
                    actor, source, ToolExecutionMode.EXECUTE, Optional.empty(), Optional.empty(), Optional.empty(),
                    Instant.now().plusSeconds(30));
            var resolved = resolver.resolve(command, actor);
            if (source == ToolExecutionSource.HTTP_CONTROLLER) {
                assertThat(resolved).hasValueSatisfying(policy -> {
                    assertThat(policy.confirmationPolicy()).isEqualTo(ConfirmationPolicy.REQUIRED_FOR_EXECUTION);
                    assertThat(policy.idempotencyPolicy()).isEqualTo(IdempotencyPolicy.REQUIRED_FOR_EXECUTION);
                });
            } else {
                assertThat(resolved).as("source %s", source).isEmpty();
            }
        }
    }

    @Test
    void genericToolCallsCannotCreateAnInvocationOrReachStorage() throws Exception {
        var settings = mock(FactorySettingsRepository.class);
        var logs = mock(OperationLogRepository.class);
        var store = new FactoryTradeCaliberConfigStore(settings, logs, mapper);
        var env = new MockEnvironment().withProperty(PROPERTY, "true");
        env.setActiveProfiles("test");
        var tool = new FactoryTradeCaliberConfigTool(store, env);
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        var asserted = Map.<String, Object>of("factoryId", "TEST-A", "userId", 1L,
                "userRole", "factory_super_admin", "confirmed", true);
        var call = ToolCall.of("direct", NAME, "{}");
        assertThat(mapper.readTree(tool.preview(call, asserted)).path("success").asBoolean()).isFalse();
        assertThat(mapper.readTree(tool.execute(call, asserted)).path("success").asBoolean()).isFalse();
        verifyNoInteractions(settings, logs);
    }

    @Test
    void enabledDedicatedToolCanResolveByNameWithoutEnteringGenericDiscovery() {
        var env = new MockEnvironment().withProperty(PROPERTY, "true");
        env.setActiveProfiles("test");
        var tool = new FactoryTradeCaliberConfigTool(null, env);
        var ordinary = mock(ToolExecutor.class);
        String ordinaryName = "ordinary_test_tool";
        when(ordinary.getToolName()).thenReturn(ordinaryName);
        when(ordinary.isEnabled()).thenReturn(true);
        when(ordinary.getActionType()).thenReturn(ToolExecutor.ActionType.UPDATE);
        when(ordinary.getRiskLevel()).thenReturn(ToolExecutor.RiskLevel.MEDIUM);
        when(ordinary.getDomainTags()).thenReturn(Set.of("factory-config", "trade", "caliber"));
        when(ordinary.getDescription()).thenReturn("普通工具阳性对照");
        when(ordinary.getParametersSchema()).thenReturn(Map.of("type", "object"));
        var registry = new ToolRegistry();
        ReflectionTestUtils.setField(registry, "toolExecutors", List.of(tool, ordinary));
        ReflectionTestUtils.setField(registry, "toolSimilarityService", mock(ToolSimilarityService.class));
        registry.init();

        assertThat(registry.getGatewayOnlyExecutor(NAME)).contains(tool);
        assertThat(registry.getExecutor(NAME)).isEmpty();
        assertThat(registry.getExecutor(ordinaryName)).contains(ordinary);
        org.junit.jupiter.api.Assertions.assertAll(
                () -> assertThat(registry.getAllToolNames()).containsExactly(ordinaryName),
                () -> assertThat(registry.getAllExecutors()).containsExactly(ordinary),
                () -> assertThat(registry.getAllToolDefinitions())
                        .extracting(definition -> definition.getFunction().getName()).containsExactly(ordinaryName),
                () -> assertThat(registry.getToolDefinitionsForRole("factory_super_admin"))
                        .extracting(definition -> definition.getFunction().getName()).containsExactly(ordinaryName),
                () -> assertThat(registry.getToolDefinitionsLimited(10))
                        .extracting(definition -> definition.getFunction().getName()).containsExactly(ordinaryName),
                () -> assertThat(registry.getToolDefinitionsFiltered("trade", ToolExecutor.ActionType.UPDATE))
                        .extracting(definition -> definition.getFunction().getName()).containsExactly(ordinaryName));
    }
}
