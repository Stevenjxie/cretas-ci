package com.cretas.aims.config;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.actuate.autoconfigure.mail.MailHealthContributorAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.mail.MailSenderAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mail.javamail.JavaMailSender;

import static org.assertj.core.api.Assertions.assertThat;

class MailHealthContractTest {
    @ParameterizedTest
    @ValueSource(strings = {"prod", "pg-prod"})
    void productionProfilesKeepMailSenderWithoutRegisteringMailHealth(String profile) {
        new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("spring.profiles.active=" + profile, "spring.mail.host=localhost")
                .withConfiguration(AutoConfigurations.of(
                        MailSenderAutoConfiguration.class, MailHealthContributorAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasSingleBean(JavaMailSender.class);
                    assertThat(context).doesNotHaveBean("mailHealthContributor");
                    assertThat(context.getEnvironment().getProperty("management.health.mail.enabled", Boolean.class))
                            .isFalse();
                });
    }
}
