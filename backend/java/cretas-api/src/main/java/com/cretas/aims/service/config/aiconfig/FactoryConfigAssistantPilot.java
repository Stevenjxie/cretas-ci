package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.entity.FactoryFeatureConfig;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class FactoryConfigAssistantPilot {
    public static final String FEATURE_ID = "ai_config_assistant";
    private static final Profiles DEPLOYED = Profiles.of("pg-prod & !test", "prod & !test");

    private final Environment environment;
    private final ObjectProvider<FactoryFeatureConfigRepository> featureConfigs;

    public static boolean isDeployed(Environment environment) {
        return environment != null && environment.acceptsProfiles(DEPLOYED);
    }

    static boolean isolatedContractEnabled(Environment environment, String property) {
        if (environment == null || property == null) {
            return false;
        }
        String[] profiles = environment.getActiveProfiles();
        return profiles.length == 1 && "test".equals(profiles[0])
                && Boolean.TRUE.equals(environment.getProperty(property, Boolean.class, false));
    }

    public boolean enabled(String factoryId) {
        return isDeployed(environment) && featureConfigs.getObject()
                .findByFactoryIdAndModuleIdAndDeletedAtIsNull(factoryId, FEATURE_ID)
                .map(FactoryFeatureConfig::getEnabled).orElse(false);
    }

    void requireAccess(ExecutionPrincipal principal, String isolatedProperty) {
        if (isolatedContractEnabled(environment, isolatedProperty)) {
            return;
        }
        if (!principal.permissions().contains(FactoryLanguageConfigService.PERMISSION)) {
            throw FactoryConfigAuthorization.forbidden();
        }
        if (!enabled(principal.tenantId())) {
            throw unavailable();
        }
    }

    void requireIsolatedRecognition(String isolatedProperty) {
        if (!isolatedContractEnabled(environment, isolatedProperty)) {
            throw unavailable();
        }
    }

    private static BusinessException unavailable() {
        return new BusinessException(404, "本厂尚未开放 AI 配置助手");
    }
}
