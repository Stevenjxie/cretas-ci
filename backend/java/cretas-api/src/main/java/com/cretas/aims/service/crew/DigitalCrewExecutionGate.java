package com.cretas.aims.service.crew;

import com.cretas.aims.ai.tool.PreviewParameterBinder;
import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.ToolRegistry;
import com.cretas.aims.controller.finance.PaymentWritePermission;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.service.config.FactoryConfigService;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.execution.ToolPermissionChain;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 数字班组「谁能确认这件事」= 意图上登记的权限码 <b>且</b> 执行时真生效的那几道门 (#1816 终审 M1)。
 *
 * <p>意图码登记的 required_permission 只是第一道; 执行确认时工具还要过 {@link ToolPermissionChain#denyReason}
 * (一线开放名单 / 旧角色串 / ToolRbacEnforcer 的工具权限表与 getRequiredRoles)。只看登记码会把事项推给
 * 执行时必被拒的人 (例如有 quality:read_write 但不在质检工具角色名单里的人)。这里按确认人身份把同一条链预跑一遍,
 * 不另抄判定 —— 与执行同一个 {@link ToolPermissionChain}。
 *
 * <p>意图没绑工具 (Skill / 问答) 时只靠登记码; 意图配置读不到、工具没注册 ⇒ 拒 (fail closed)。
 */
@Component
public class DigitalCrewExecutionGate {

    private final AIIntentService intentConfigs;
    private final ToolRegistry toolRegistry;
    private final ToolPermissionChain chain;
    @Autowired
    private FactoryConfigService factoryConfig;

    /** 交办人可以没有写权限，但全厂停用的模块无人能确认。 */
    Optional<String> disabledPaymentReason(String factoryId, AIIntentConfig intent) {
        return PaymentWritePermission.moduleFor(intent.getToolName())
                .map(rule -> rule.value())
                .filter(module -> !factoryConfig.isModuleEnabled(factoryId, module))
                .map(module -> ErrorMessages.text("guard.moduleDisabled", "module", module)
                        + "。" + ErrorMessages.text("guard.moduleDisabledHint", "module", module));
    }

    @Autowired
    public DigitalCrewExecutionGate(@Lazy AIIntentService intentConfigs, @Lazy ToolRegistry toolRegistry,
                                    @Lazy ToolPermissionChain chain) {
        this.intentConfigs = intentConfigs;
        this.toolRegistry = toolRegistry;
        this.chain = chain;
    }

    /** 与显式意图的预览出口使用同一个工具注册表。 */
    public boolean supportsWritePreview(AIIntentConfig intent) {
        String toolName = intent.getToolName();
        return toolName != null && !toolName.isBlank()
                && toolRegistry.getExecutor(toolName)
                        .filter(tool -> tool.getAccessMode() == ToolExecutor.AccessMode.WRITE)
                        .map(tool -> tool.supportsPreview() || tool instanceof PreviewParameterBinder)
                        .orElse(false);
    }

    /**
     * 确定是「已注册的写工具且没有安全预览」才返回 true (B668 N2): 意图没绑工具、工具未注册或不是写工具 = 不确定 → false,
     * 供旧事项收口用 (收口不可撤, 配置缺失时不能当成「不支持预览」)。
     */
    public boolean knownWriteWithoutPreview(AIIntentConfig intent) {
        String toolName = intent.getToolName();
        if (toolName == null || toolName.isBlank()) return false;
        return toolRegistry.getExecutor(toolName)
                .filter(tool -> tool.getAccessMode() == ToolExecutor.AccessMode.WRITE)
                .map(tool -> !(tool.supportsPreview() || tool instanceof PreviewParameterBinder))
                .orElse(false);
    }

    /** 空 = 这个人执行确认时过得了工具这几道门; 非空 = 会被拒, 值是原因。 */
    public Optional<String> denyReason(String factoryId, User user, String intentCode) {
        if (user == null || intentCode == null) return Optional.of("没有确认人或意图，不能确认");
        AIIntentConfig intent;
        try {
            intent = intentConfigs.getIntentByCode(factoryId, intentCode).orElse(null);
        } catch (RuntimeException e) {
            return Optional.of("意图配置暂时读不到，不能确认");
        }
        if (intent == null) return Optional.of("这件事对应的意图已不存在，不能确认");
        String toolName = intent.getToolName();
        if (toolName == null || toolName.isBlank()) return Optional.empty();
        ToolExecutor tool = toolRegistry.getExecutor(toolName).orElse(null);
        if (tool == null) return Optional.of("这件事对应的工具没有注册，不能确认");
        Map<String, Object> ctx = new HashMap<>();
        ctx.put("userId", user.getId());
        ctx.put("factoryId", factoryId);
        ctx.put("userRole", user.getRoleCode());
        // 判的是候选确认人, 不是当前登录的人
        ctx.put(com.cretas.aims.ai.tool.ToolRbacGuard.SUBJECT_KEY, new com.cretas.aims.security.AuthenticatedActor(
                com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, user.getId(), factoryId, user.getRoleCode()));
        return chain.denyReason(tool, factoryId, user.getRoleCode(), intent, ctx);
    }
}
