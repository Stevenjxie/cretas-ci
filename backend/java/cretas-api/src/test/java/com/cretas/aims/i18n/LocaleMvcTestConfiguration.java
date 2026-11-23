package com.cretas.aims.i18n;

import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import static org.mockito.Mockito.mock;

/** Locale wiring for isolated MVC security fixtures that do not start a database. */
@TestConfiguration(proxyBeanMethods = false)
public class LocaleMvcTestConfiguration {
    @Bean
    public RequestLocaleInterceptor requestLocaleInterceptor(FactoryLocaleResolver resolver) {
        return new RequestLocaleInterceptor(resolver);
    }

    @Bean
    public FactoryLocaleResolver factoryLocaleResolver() {
        return new FactoryLocaleResolver(mock(UserRepository.class), mock(FactorySettingsRepository.class));
    }
}
