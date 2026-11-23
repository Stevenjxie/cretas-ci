package com.cretas.aims.service.config.aiconfig;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/** Initial HTTP contract is opt-in on the isolated test profile. */
public final class FactoryTradeCaliberConfigActivation implements Condition {
    public static final String PROPERTY = "cretas.ai.config.trade-contract-enabled";

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return isEnabled(context.getEnvironment());
    }

    public static boolean isEnabled(Environment environment) {
        if (environment == null) {
            return false;
        }
        String[] profiles = environment.getActiveProfiles();
        return profiles.length == 1 && "test".equals(profiles[0])
                && "true".equalsIgnoreCase(environment.getProperty(PROPERTY));
    }
}
