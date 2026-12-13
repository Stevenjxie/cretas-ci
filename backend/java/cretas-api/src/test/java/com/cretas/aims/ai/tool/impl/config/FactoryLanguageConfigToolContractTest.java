package com.cretas.aims.ai.tool.impl.config;

import com.cretas.aims.ai.client.DashScopeClient;
import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ConfirmationPolicy;
import com.cretas.aims.ai.tool.gateway.EgressMode;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.IdempotencyPolicy;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolDescriptorPolicyResolver;
import com.cretas.aims.ai.tool.gateway.ToolExecutionCommand;
import com.cretas.aims.ai.tool.gateway.ToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.ToolExecutionMode;
import com.cretas.aims.ai.tool.gateway.ToolExecutionSource;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigStore;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageRecognizer;
import com.cretas.aims.service.consent.LlmEgressGuard;
import com.cretas.aims.service.governance.ToolSimilarityService;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.ENABLED_PROPERTY;
import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.NAME;
import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.VERSION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class FactoryLanguageConfigToolContractTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @ParameterizedTest(name = "active profiles [{0}], opt-in [{1}]")
    @CsvSource(delimiter = '|', value = {
            "test|false", "test|", "test|on", "test|yes", "test|1", "test|TRUE",
            "prod|true", "pg-prod|true", "prod,test|true", "pg-prod,test|true",
            "test,pg-prod|true", "test,dev|true", "''|true"
    })
    void environmentsOutsideExplicitStandaloneTestOptInKeepBothEntrypointsClosed(String profiles, String optIn) {
        String[] activeProfiles = profiles.isEmpty() ? new String[0] : profiles.split(",");
        try (var context = context(optIn, activeProfiles)) {
            var registry = context.getBean(ToolRegistry.class);
            assertThat(registry.getGatewayOnlyExecutor(NAME)).isEmpty();
            assertThat(registry.getExecutorsForGovernance()).isEmpty();
            assertThat(registry.getAllToolNames()).doesNotContain(NAME);
            assertThat(registry.getAllToolDefinitions()).isEmpty();
            assertThat(registry.getToolDefinitionsForRole("factory_super_admin")).isEmpty();
            if ("prod".equals(profiles) || "pg-prod".equals(profiles)) {
                var service = context.getBean(FactoryLanguageConfigService.class);
                assertThatThrownBy(() -> service.confirm("factory", "token"))
                        .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(404));
                return;
            }
            assertThat(context.getBeansOfType(FactoryLanguageRecognizer.class)).isEmpty();
            assertThat(context.getBeansOfType(FactoryLanguageConfigService.class)).isEmpty();
        }
    }

    @Test
    void explicitStandaloneTestOptInRegistersTheToolAndServiceBean() {
        try (var context = context("true", "test")) {
            var registry = context.getBean(ToolRegistry.class);
            assertThat(registry.getAllToolNames()).isEmpty();
            assertThat(registry.getAllToolDefinitions()).isEmpty();
            assertThat(registry.getToolDefinitionsForRole("factory_super_admin")).isEmpty();
            assertThat(registry.getExecutor(NAME)).isEmpty();
            assertThat(registry.getExecutorsForGovernance()).hasSize(1);
            assertThat(registry.getGatewayOnlyExecutor(NAME).orElseThrow())
                    .isSameAs(context.getBean(FactoryLanguageConfigTool.class));
            assertThat(context.getBeansOfType(FactoryLanguageConfigService.class)).hasSize(1);
        }
    }

    @Test
    void onlyProtectedServiceSourceResolvesAnExplicitRoleAndConfirmationPolicy() {
        var resolver = ToolDescriptorPolicyResolver.loadDefault();
        var actor = new ExecutionPrincipal("LOCAL-A", "FACTORY", "1", PrincipalType.FACTORY_USER,
                Set.of("factory_super_admin"), Set.of("system:read_write"), Set.of());
        for (ToolExecutionSource source : ToolExecutionSource.values()) {
            var command = new ToolExecutionCommand("id", "id", "id", NAME, VERSION,
                    mapper.createObjectNode(), actor, source, ToolExecutionMode.EXECUTE,
                    Optional.empty(), Optional.empty(), Optional.empty(), Instant.now().plusSeconds(30));
            if (source == ToolExecutionSource.HTTP_CONTROLLER) {
                assertThat(resolver.resolve(command, actor)).hasValueSatisfying(descriptor -> {
                    assertThat(descriptor.allowedRoles()).containsExactlyInAnyOrder(
                            "permission_admin", "factory_super_admin");
                    assertThat(descriptor.requiredPermissions()).containsExactly("system:read_write");
                    assertThat(descriptor.confirmationPolicy()).isEqualTo(ConfirmationPolicy.REQUIRED_FOR_EXECUTION);
                    assertThat(descriptor.idempotencyPolicy()).isEqualTo(IdempotencyPolicy.REQUIRED_FOR_EXECUTION);
                    assertThat(descriptor.egressPolicy().mode()).isEqualTo(EgressMode.DENY_ALL);
                });
            } else {
                assertThat(resolver.resolve(command, actor)).as("source %s", source).isEmpty();
            }
        }
    }

    @Test
    void directToolCallsCannotManufactureTheProtectedInvocation() throws Exception {
        try (var context = context("true", "test")) {
            var registry = context.getBean(ToolRegistry.class);
            var tool = registry.getGatewayOnlyExecutor(NAME).orElseThrow();
            var forged = Map.<String, Object>of("factoryId", "LOCAL-A", "userId", 1L,
                    "userRole", "factory_super_admin", "confirmed", true);
            var call = ToolCall.of("forged", NAME, "{\"targetLanguage\":\"it-IT\"}");
            assertThat(mapper.readTree(tool.preview(call, forged)).path("success").asBoolean()).isFalse();
            assertThat(mapper.readTree(tool.execute(call, forged)).path("success").asBoolean()).isFalse();
            verifyNoInteractions(context.getBean(FactorySettingsRepository.class),
                    context.getBean(OperationLogRepository.class));
        }
    }

    private AnnotationConfigApplicationContext context(String optIn, String... activeProfiles) {
        var context = new AnnotationConfigApplicationContext();
        var environment = new MockEnvironment();
        environment.setDefaultProfiles("test");
        environment.setActiveProfiles(activeProfiles);
        if (optIn != null) {
            environment.setProperty(ENABLED_PROPERTY, optIn);
        }
        context.setEnvironment(environment);
        context.registerBean(ObjectMapper.class, () -> mapper);
        context.registerBean(FactorySettingsRepository.class, () -> mock(FactorySettingsRepository.class));
        context.registerBean(OperationLogRepository.class, () -> mock(OperationLogRepository.class));
        context.registerBean(ToolSimilarityService.class, () -> mock(ToolSimilarityService.class));
        context.registerBean(ToolExecutionGateway.class, () -> mock(ToolExecutionGateway.class));
        context.registerBean(AuthenticatedToolPrincipalFactory.class, () -> mock(AuthenticatedToolPrincipalFactory.class));
        context.registerBean(ToolPrincipalPolicy.class, () -> mock(ToolPrincipalPolicy.class));
        context.registerBean(PreviewTokenService.class, () -> mock(PreviewTokenService.class));
        context.registerBean(DashScopeClient.class, () -> mock(DashScopeClient.class));
        context.registerBean(LlmEgressGuard.class, LlmEgressGuard::standalone);
        context.register(ToolRegistry.class, FactoryLanguageConfigStore.class, FactoryLanguageRecognizer.class,
                FactoryLanguageConfigTool.class, FactoryLanguageConfigService.class);
        context.refresh();
        return context;
    }
}
