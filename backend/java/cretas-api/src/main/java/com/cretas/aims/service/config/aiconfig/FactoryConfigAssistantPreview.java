package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.fasterxml.jackson.databind.node.BooleanNode;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class FactoryConfigAssistantPreview {
    public static final String SOURCE = "factory_config_assistant";

    private final ObjectProvider<FactoryConfigAssistantPilot> pilots;
    private final AuthenticatedToolPrincipalFactory principals;
    private final ToolPrincipalPolicy principalPolicy;
    private final ObjectProvider<FactoryShortageConfigService> shortage;
    private final ObjectProvider<FactoryTradeCaliberConfigService> trade;
    private final ObjectProvider<FactoryLanguageConfigService> language;

    public void requireAccess(String factoryId) {
        var pilot = FactoryConfigAssistantPilot.require(pilots);
        var principal = FactoryConfigAuthorization.require(factoryId, principals, principalPolicy);
        pilot.requireAccess(principal, null);
    }

    public Map<String, Object> parametersSchema() {
        var policies = Arrays.stream(TradeCaliberChoice.Policy.values())
                .map(TradeCaliberChoice.Policy::definition).toList();
        return Map.of("type", "object", "additionalProperties", false, "required", List.of("action"),
                "properties", Map.of(
                        "action", Map.of("type", "string", "enum", List.of("shortage", "trade-calibers", "language", "clarify"),
                                "description", "仅当用户明确要修改本厂的一项设置时选对应操作：shortage 缺料开工，trade-calibers 交易口径，language 工厂默认语言。问询、否定、跨厂、多个设置或目标不明确时选 clarify。"),
                        "shortageEnabled", Map.of("type", "boolean",
                                "description", "仅 shortage，缺料时应拦截开工为 true，允许开工为 false，只取用户明确指定的目标。"),
                        "tradeKey", Map.of("type", "string", "enum", policies.stream()
                                .map(TradeCaliberChoice.Definition::key).toList(), "description", "仅 trade-calibers。从以下目录取用户明确指定的设置：" + policies),
                        "tradeValue", Map.of("type", "string", "enum", policies.stream()
                                .flatMap(policy -> policy.allowedValues().stream()).toList(),
                                "description", "仅 trade-calibers，取所选设置目录中的目标枚举。"),
                        "targetLanguage", Map.of("type", "string", "enum", List.of("zh-CN", "en-US", "it-IT"),
                                "description", "仅 language，目标工厂默认语言。中文 zh-CN，英语 en-US，意大利语 it-IT。")));
    }

    public IntentExecuteResponse preview(String factoryId, String utterance, Map<String, Object> arguments) {
        String action = text(arguments, "action");
        if (action != null) {
            switch (action) {
                case "shortage" -> {
                    if (arguments.get("shortageEnabled") instanceof Boolean value) {
                        return shortage(shortage.getObject().preview(factoryId, BooleanNode.valueOf(value), utterance));
                    }
                }
                case "trade-calibers" -> {
                    String key = text(arguments, "tradeKey");
                    String value = text(arguments, "tradeValue");
                    if (key != null && value != null) {
                        return trade(trade.getObject().preview(factoryId, key, value, utterance));
                    }
                }
                case "language" -> {
                    String value = text(arguments, "targetLanguage");
                    if (value != null) {
                        return language(language.getObject().preview(factoryId, value, utterance));
                    }
                }
                default -> { }
            }
        }
        return IntentExecuteResponse.builder().status("NEED_MORE_INFO")
                .message("请明确要修改的本厂设置与目标值，每次修改一项。").build();
    }

    public static IntentExecuteResponse shortage(FactoryShortageConfigService.Preview preview) {
        var plan = preview.plan();
        return result("shortage", "缺料开工拦截", plan.current().enabled(), plan.newValue(),
                plan.message(), preview.operationId(), preview.confirmationToken(), preview.expiresAt());
    }

    public static IntentExecuteResponse trade(FactoryTradeCaliberConfigService.Preview preview) {
        var plan = preview.plan();
        return result("trade-calibers", preview.setting().label(), plan.current().value().value(),
                plan.target().value(), plan.message(), preview.operationId(),
                preview.confirmationToken(), preview.expiresAt());
    }

    public static IntentExecuteResponse language(FactoryLanguageConfigService.Preview preview) {
        var plan = preview.plan();
        return result("language", "工厂默认语言", plan.current().language(), plan.targetLanguage(),
                plan.display().message(), preview.operationId(), preview.confirmationToken(), preview.expiresAt());
    }

    private static IntentExecuteResponse result(String contract, String label, Object current, Object target,
            String message, UUID operationId, String token, Instant expiresAt) {
        var response = IntentExecuteResponse.builder().status(token == null ? "PREVIEW_BLOCKED" : "PREVIEW")
                .message(message).aiMode("WRITE").build();
        if (token != null) {
            response.setResultData(Map.of("configurationContract", contract, "operationId", operationId));
            response.setConfirmableAction(IntentExecuteResponse.ConfirmableAction.builder()
                    .confirmToken(token).expiresAt(expiresAt).description(label)
                    .currentValues(Map.of(label, current)).newValues(Map.of(label, target))
                    .actionType("UPDATE").riskLevel("MEDIUM").build());
        }
        return response;
    }

    private static String text(Map<String, Object> arguments, String key) {
        return arguments.get(key) instanceof String value ? value : null;
    }
}
