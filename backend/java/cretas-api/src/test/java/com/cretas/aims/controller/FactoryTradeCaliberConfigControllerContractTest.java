package com.cretas.aims.controller;

import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigService;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static com.cretas.aims.service.config.aiconfig.FactoryTradeCaliberConfigActivation.PROPERTY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FactoryTradeCaliberConfigControllerContractTest {
    private static final String PATH = "/api/mobile/TEST-A/ai-config/trade-calibers";

    @Test
    void controllerBeanIsAbsentByDefaultAndInMixedProfiles() {
        try (var defaults = context(new MockEnvironment());
             var mixed = context(environment("test", "pg-prod"));
             var enabled = context(environment("test"))) {
            assertThat(defaults.getBeansOfType(FactoryTradeCaliberConfigController.class)).isEmpty();
            assertThat(mixed.getBeansOfType(FactoryTradeCaliberConfigController.class)).isEmpty();
            assertThat(enabled.getBeansOfType(FactoryTradeCaliberConfigController.class)).hasSize(1);
        }
    }

    @Test
    void confirmDoesNotAcceptReplacementPlanAndTypedPreviewRejectsArraysAndCoercion() throws Exception {
        var service = mock(FactoryTradeCaliberConfigService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new FactoryTradeCaliberConfigController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post(PATH + "/confirm").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"confirmationToken":"server-token","value":"HIDDEN"}
                                """))
                .andExpect(status().isBadRequest());
        mvc.perform(post(PATH + "/preview").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"key":"counterpartyLedgerScopeMode","value":["HIDDEN","SCOPED"],"utterance":"改口径"}
                                """))
                .andExpect(status().isBadRequest());
        mvc.perform(post(PATH + "/recognize").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"utterance":"改口径","factoryId":"TEST-B"}
                                """))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    private static MockEnvironment environment(String... profiles) {
        var environment = new MockEnvironment().withProperty(PROPERTY, "true");
        environment.setActiveProfiles(profiles);
        return environment;
    }

    private static AnnotationConfigApplicationContext context(MockEnvironment environment) {
        var context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        context.registerBean(FactoryTradeCaliberConfigService.class, () -> mock(FactoryTradeCaliberConfigService.class));
        context.register(FactoryTradeCaliberConfigController.class);
        context.refresh();
        return context;
    }
}
