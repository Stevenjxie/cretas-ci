package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.AIIntentService;
import org.springframework.context.annotation.Lazy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** One permission decision before a write conversation can expose or change state. */
@Component
public class WriteConversationAdmission {
    private final ToolPermissionChain chain;
    private final ToolRegistry registry;
    private final AIIntentService intents;

    @Autowired
    @Lazy
    private IntentExecutionOrchestrator orchestrator;

    public WriteConversationAdmission(ToolPermissionChain chain, ToolRegistry registry, @Lazy AIIntentService intents) {
        this.chain = chain;
        this.registry = registry;
        this.intents = intents;
    }

    public Optional<String> byIntent(String factoryId, Long userId, String intentCode) {
        if (factoryId == null || factoryId.isBlank() || intentCode == null || intentCode.isBlank())
            return Optional.of("没有权限继续：无法确认操作权限。");
        AIIntentConfig intent = (orchestrator == null ? intents.getIntentByCode(factoryId, intentCode)
                : orchestrator.getIntentForConversationAdmission(factoryId, intentCode))
                .filter(config -> config.getFactoryId() == null || factoryId.equals(config.getFactoryId())).orElse(null);
        if (intent == null || intent.getToolName() == null || intent.getToolName().isBlank())
            return Optional.of("没有权限继续：无法确认操作权限。");
        ToolExecutor tool = registry.getExecutor(intent.getToolName()).orElse(null);
        if (tool == null) return Optional.of("没有权限继续：无法确认操作权限。");
        return check(tool, factoryId, userId, intent);
    }

    Optional<AIIntentConfig> resolveForChoice(String factoryId, String intentCode) {
        if (factoryId == null || factoryId.isBlank() || intentCode == null || intentCode.isBlank()) return Optional.empty();
        return (orchestrator == null ? intents.getIntentByCode(factoryId, intentCode)
                : orchestrator.getIntentForConversationAdmission(factoryId, intentCode))
                .filter(config -> config.getFactoryId() == null || factoryId.equals(config.getFactoryId()));
    }

    public Optional<String> check(ToolExecutor tool, String factoryId, Long userId, AIIntentConfig intent) {
        if (tool == null || tool.getAccessMode() != ToolExecutor.AccessMode.WRITE) return Optional.empty();
        AuthenticatedActor actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        if (actor == null || !Objects.equals(actor.id(), userId)
                || (!Objects.equals(actor.factoryId(), factoryId) && !actor.hasFactoryBypass()))
            return Optional.of("没有权限执行此操作。");
        if (intent != null && intent.getFactoryId() != null && !Objects.equals(actor.factoryId(), intent.getFactoryId()))
            return Optional.of("没有权限执行此操作。");
        Map<String, Object> context = new HashMap<>();
        context.put("factoryId", factoryId);
        context.put("userId", userId);
        context.put("userRole", actor.role());
        return chain.denyReason(tool, factoryId, actor.role(), intent, context)
                .map(reason -> "没有权限执行此操作。" + reason);
    }
}
