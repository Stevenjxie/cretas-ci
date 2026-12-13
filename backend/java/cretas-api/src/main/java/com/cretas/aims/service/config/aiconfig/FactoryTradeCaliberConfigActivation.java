package com.cretas.aims.service.config.aiconfig;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

public final class FactoryTradeCaliberConfigActivation implements Condition {
    public static final String PROPERTY = "cretas.ai.config.trade-contract-enabled";

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        // Wire services before the database switch is available. Access is checked on each request.
        return FactoryConfigAssistantPilot.isDeployed(context.getEnvironment())
                || isEnabled(context.getEnvironment(), null);
    }

    public static boolean isEnabled(Environment environment, FactoryConfigAssistantPilot pilot) {
        return FactoryConfigAssistantPilot.toolEnabled(environment, PROPERTY, pilot);
    }
}
