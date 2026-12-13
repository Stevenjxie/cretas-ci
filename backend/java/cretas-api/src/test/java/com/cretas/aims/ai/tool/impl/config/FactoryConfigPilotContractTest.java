package com.cretas.aims.ai.tool.impl.config;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ToolExecutionGateway;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.controller.FactoryConfigAssistantController;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PreviewTokenService;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPilot;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPreview;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigStore;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageRecognizer;
import com.cretas.aims.service.config.aiconfig.FactoryShortageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryShortageConfigStore;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigActivation;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigStore;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberRecognizer;
import com.cretas.aims.service.governance.ToolSimilarityService;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FactoryConfigPilotContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"prod", "pg-prod"})
    void onlyAnActivePilotExposesTheThreeToolsThroughTheDedicatedGateway(String profile) {
        try (var context = context(profile, true)) {
            var features = context.getBean(FactoryFeatureConfigRepository.class);
            var registry = context.getBean(ToolRegistry.class);
            var tools = List.of(context.getBean(FactoryLanguageConfigTool.class),
                    context.getBean(FactoryShortageConfigTool.class), context.getBean(FactoryTradeCaliberConfigTool.class));
            for (boolean enabled : List.of(false, true, false)) {
                when(features.existsByModuleIdAndEnabledTrueAndDeletedAtIsNull(FactoryConfigAssistantPilot.FEATURE_ID))
                        .thenReturn(enabled);
                for (ToolExecutor tool : tools) {
                    assertThat(tool.isEnabled()).as(tool.getToolName()).isEqualTo(enabled);
                    assertThat(registry.getExecutor(tool.getToolName())).isEmpty();
                    assertThat(registry.getGatewayOnlyExecutor(tool.getToolName()).orElse(null))
                            .isSameAs(enabled ? tool : null);
                }
                assertThat(registry.getAllToolNames()).isEmpty();
                assertThat(registry.getExecutorsForGovernance()).hasSize(enabled ? 3 : 0);
            }
        }
    }

    @Test
    void missingPilotRefusesAssistantAndAllServices() throws Exception {
        try (var context = context("pg-prod", false)) {
            assertThat(context.getBeansOfType(FactoryConfigAssistantPilot.class)).isEmpty();
            var controller = context.getBean(FactoryConfigAssistantController.class);
            var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "factory", "factory_super_admin");
            MockMvcBuilders.standaloneSetup(controller).build()
                    .perform(get("/api/mobile/factory/ai-config/assistant/capability")
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.enabled").value(false));
            for (String contract : List.of("language", "shortage", "trade-calibers")) {
                denied(() -> controller.confirm("factory", contract, "token"));
            }
            denied(() -> context.getBean(FactoryLanguageConfigService.class).confirm("factory", "token"));
            denied(() -> context.getBean(FactoryShortageConfigService.class).confirm("factory", "token"));
            denied(() -> context.getBean(FactoryTradeCaliberConfigService.class).confirm("factory", "token"));
        }
    }

    private static void denied(Runnable call) {
        assertThatThrownBy(call::run)
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(404));
    }

    private static AnnotationConfigApplicationContext context(String profile, boolean withPilot) {
        var context = new AnnotationConfigApplicationContext();
        var env = new MockEnvironment().withProperty(FactoryLanguageConfigService.ENABLED_PROPERTY, "true")
                .withProperty(FactoryShortageConfigService.ENABLED_PROPERTY, "true")
                .withProperty(FactoryTradeCaliberConfigActivation.PROPERTY, "true");
        env.setActiveProfiles(profile);
        context.setEnvironment(env);
        if (withPilot) context.register(FactoryConfigAssistantPilot.class);
        context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        for (Class<?> type : List.of(FactoryFeatureConfigRepository.class, FactoryLanguageConfigStore.class,
                FactoryTradeCaliberConfigStore.class, FactoryShortageConfigStore.class, FactoryLanguageRecognizer.class,
                FactoryTradeCaliberRecognizer.class, ToolSimilarityService.class, ToolExecutionGateway.class,
                AuthenticatedToolPrincipalFactory.class, ToolPrincipalPolicy.class, PreviewTokenService.class)) {
            context.getBeanFactory().registerSingleton(type.getSimpleName(), mock(type));
        }
        context.register(ToolRegistry.class, FactoryLanguageConfigTool.class, FactoryShortageConfigTool.class,
                FactoryTradeCaliberConfigTool.class, FactoryLanguageConfigService.class, FactoryShortageConfigService.class,
                FactoryTradeCaliberConfigService.class, FactoryConfigAssistantController.class, FactoryConfigAssistantPreview.class);
        context.refresh();
        return context;
    }
}
