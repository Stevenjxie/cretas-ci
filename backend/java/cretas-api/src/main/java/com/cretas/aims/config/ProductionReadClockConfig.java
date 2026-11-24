package com.cretas.aims.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration(proxyBeanMethods = false)
public class ProductionReadClockConfig {
    @Bean
    Clock productionReadClock() {
        return Clock.systemUTC();
    }
}
