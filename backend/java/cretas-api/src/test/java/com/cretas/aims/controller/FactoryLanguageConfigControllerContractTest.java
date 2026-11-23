package com.cretas.aims.controller;

import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService.ENABLED_PROPERTY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FactoryLanguageConfigControllerContractTest {
    private static final String PATH = "/api/mobile/TEST-A/ai-config/language";

    @Test
    void controllerBeanIsAbsentByDefaultAndInMixedProfiles() {
        try (var defaults = context(new MockEnvironment());
             var mixed = context(environment("test", "pg-prod"));
             var enabled = context(environment("test"))) {
            assertThat(defaults.getBeansOfType(FactoryLanguageConfigController.class)).isEmpty();
            assertThat(mixed.getBeansOfType(FactoryLanguageConfigController.class)).isEmpty();
            assertThat(enabled.getBeansOfType(FactoryLanguageConfigController.class)).hasSize(1);
        }
    }

    @Test
    void confirmDoesNotAcceptReplacementPlanAndTypedPreviewRejectsArraysAndCoercion() throws Exception {
        var service = mock(FactoryLanguageConfigService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new FactoryLanguageConfigController(service, new ObjectMapper()))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post(PATH + "/confirm").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"confirmationToken":"server-token","targetLanguage":"en-US"}
                                """))
                .andExpect(status().isBadRequest());
        mvc.perform(post(PATH + "/preview").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetLanguage":["en-US","it-IT"],"utterance":"改语言"}
                                """))
                .andExpect(status().isBadRequest());
        mvc.perform(post(PATH + "/recognize").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"utterance":"改语言","factoryId":"TEST-B","userId":"44","responseLanguage":"en-US"}
                                """))
                .andExpect(status().isBadRequest());
        mvc.perform(post(PATH + "/preview").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"targetLanguage":"en-US","targetLanguage":"it-IT","utterance":"改语言"}
                                """))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    private static MockEnvironment environment(String... profiles) {
        var environment = new MockEnvironment().withProperty(ENABLED_PROPERTY, "true");
        environment.setActiveProfiles(profiles);
        return environment;
    }

    private static AnnotationConfigApplicationContext context(MockEnvironment environment) {
        var context = new AnnotationConfigApplicationContext();
        context.setEnvironment(environment);
        context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
        context.registerBean(FactoryLanguageConfigService.class, () -> mock(FactoryLanguageConfigService.class));
        context.register(FactoryLanguageConfigController.class);
        context.refresh();
        return context;
    }
}
