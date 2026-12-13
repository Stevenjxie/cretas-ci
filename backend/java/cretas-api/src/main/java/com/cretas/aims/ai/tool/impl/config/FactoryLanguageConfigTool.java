package com.cretas.aims.ai.tool.impl.config;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.service.config.aiconfig.FactoryConfigAssistantPilot;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigActivation;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigService;
import com.cretas.aims.service.config.aiconfig.FactoryLanguageConfigStore;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@RequiredArgsConstructor
public class FactoryLanguageConfigTool extends AbstractBusinessTool implements ToolRegistry.DynamicGatewayTool {
    @Autowired(required = false)
    private FactoryConfigAssistantPilot pilot;

    @Override
    public boolean usesLiveSwitch() {
        return FactoryConfigAssistantPilot.isDeployed(environment);
    }

    private final FactoryLanguageConfigStore store;
    private final Environment environment;

    @Override
    public boolean isEnabled() {
        return FactoryLanguageConfigActivation.isEnabled(environment, pilot);
    }

    @Override
    public String getToolName() { return "factory_language_config_update"; }

    @Override
    public String getDescription() { return "预览、确认或撤销本厂默认语言设置"; }

    @Override
    public boolean isGatewayOnly() { return true; }

    @Override
    public ActionType getActionType() { return ActionType.UPDATE; }

    @Override
    public AccessMode getAccessMode() { return AccessMode.WRITE; }

    @Override
    public RiskLevel getRiskLevel() { return RiskLevel.MEDIUM; }

    @Override
    public boolean supportsPreview() { return true; }

    @Override
    public boolean requiresPermission() { return true; }

    @Override
    public boolean hasPermission(String role) {
        return role != null && FactoryLanguageConfigService.ROLES.contains(role);
    }

    @Override
    public Set<String> getRequiredRoles() { return FactoryLanguageConfigService.ROLES; }

    @Override
    public Set<String> getRequiredPermissions() { return Set.of("system:read_write"); }

    @Override
    public String getVersion() { return "1.0.0"; }

    @Override
    public Set<String> getDomainTags() { return Set.of("factory-config", "i18n"); }

    @Override
    public Map<String, Object> getParametersSchema() {
        return Map.of("type", "object", "additionalProperties", false, "properties", Map.of(
                "targetLanguage", Map.of("type", "string", "enum", List.of("zh-CN", "en-US", "it-IT")),
                "undoOf", Map.of("type", "string", "format", "uuid")));
    }

    @Override
    protected List<String> getRequiredParameters() { return List.of(); }

    @Override
    protected Map<String, Object> doPreview(String factoryId, Map<String, Object> params,
                                            Map<String, Object> context) {
        return store.previewFromGateway(context, objectMapper.valueToTree(params));
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params,
                                            Map<String, Object> context) {
        return store.executeFromGateway(context, objectMapper.valueToTree(params));
    }
}
