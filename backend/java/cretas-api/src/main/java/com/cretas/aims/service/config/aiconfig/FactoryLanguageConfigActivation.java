package com.cretas.aims.service.config.aiconfig;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

public final class FactoryLanguageConfigActivation implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return isEnabled(context.getEnvironment());
    }

    public static boolean isEnabled(Environment environment) {
        return FactoryConfigAssistantPilot.isDeployed(environment)
                || FactoryConfigAssistantPilot.isolatedContractEnabled(environment, FactoryLanguageConfigService.ENABLED_PROPERTY);
    }
}
