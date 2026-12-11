package com.cretas.aims.ai.tool.gateway.readperm;

import com.cretas.aims.ai.tool.ToolExecutor;
import com.cretas.aims.ai.tool.WriteGuardService;
import com.cretas.aims.ai.tool.gateway.ToolInvocationEntry;
import com.cretas.aims.ai.tool.gateway.readperm.ToolReadPermissionRegistry.ToolReadPermission;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.finance.StatementAmountAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 读工具权限闸 (AI-LLM-TOOLS-P01 ②), 挂在统一工具入口上 ({@link ToolInvocationEntry.ReadPermissionHook})。
 *
 * <ul>
 *   <li>工具级: 未声明 → would-deny (UNDECLARED); 声明了权限码而账号一个都没有 → would-deny (MISSING_PERMISSION)。</li>
 *   <li>字段级: 返回 JSON 中的敏感字段 ({@link SensitiveField}), 账号按页面同一判定看不到 → would-strip。</li>
 *   <li>模式 {@link ReadPermModeResolver}: OFF 不判; SHADOW 只记日志 {@code AI_READ_PERM_SHADOW} 与
 *       {@link ReadPermShadowLedger}, 返回原样; ENFORCE 拒绝 / 剔除。</li>
 * </ul>
 * 执行人认不出 (缺 userId / 用户不存在 / 跨厂) → 记 UNKNOWN_ACTOR (shadow) 或拒绝 (enforce), 不当成「可见」。
 */
@Slf4j
@Component
public class ToolReadPermissionGate implements ToolInvocationEntry.ReadPermissionHook {

    public enum Decision { WOULD_DENY, WOULD_STRIP }

    public enum DenyReason { UNDECLARED, MISSING_PERMISSION, UNKNOWN_ACTOR }

    private final ReadPermModeResolver modes;
    private final WriteGuardService writeGuard;
    private final UserRepository users;
    private final PermissionService permissions;
    private final PriceVisibility priceVisibility;
    private final StatementAmountAccess statementAmounts;
    private final ObjectMapper objectMapper;

    public ToolReadPermissionGate(ReadPermModeResolver modes, WriteGuardService writeGuard, UserRepository users,
                                  PermissionService permissions, PriceVisibility priceVisibility,
                                  StatementAmountAccess statementAmounts, ObjectMapper objectMapper) {
        this.modes = modes;
        this.writeGuard = writeGuard;
        this.users = users;
        this.permissions = permissions;
        this.priceVisibility = priceVisibility;
        this.statementAmounts = statementAmounts;
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    void install() {
        ToolInvocationEntry.installReadPermissionHook(this);
    }

    private record Actor(String factoryId, Long userId, String role, User user) {
    }

    @Override
    public Optional<String> beforeRead(ToolInvocationEntry.Site site, ToolExecutor tool, Map<String, Object> context) {
        if (isWrite(tool)) {
            return Optional.empty();
        }
        Actor actor = actor(context);
        ReadPermModeResolver.Mode mode = modes.mode(actor.factoryId());
        if (mode == ReadPermModeResolver.Mode.OFF) {
            return Optional.empty();
        }
        ReadPermShadowLedger.evaluated();
        Optional<DenyReason> deny = denyReason(tool, actor);
        if (deny.isEmpty()) {
            return Optional.empty();
        }
        ReadPermShadowLedger.record(new ReadPermShadowLedger.Event(site, tool.getToolName(), actor.factoryId(),
                actor.role(), mode, Decision.WOULD_DENY, deny.get().name(), List.of()));
        log.warn("AI_READ_PERM_SHADOW mode={} site={} tool={} factory={} role={} decision=WOULD_DENY reason={}",
                mode, site, tool.getToolName(), actor.factoryId(), actor.role(), deny.get());
        return mode == ReadPermModeResolver.Mode.ENFORCE
                ? Optional.of("没有读取「" + tool.getToolName() + "」数据的权限，未执行任何操作。") : Optional.empty();
    }

    @Override
    public String afterRead(ToolInvocationEntry.Site site, ToolExecutor tool, Map<String, Object> context, String result) {
        if (result == null || isWrite(tool)) {
            return result;
        }
        Actor actor = actor(context);
        ReadPermModeResolver.Mode mode = modes.mode(actor.factoryId());
        if (mode == ReadPermModeResolver.Mode.OFF) {
            return result;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(result);
        } catch (Exception notJson) {
            return result;
        }
        if (root == null || !root.isContainerNode()) {
            return result;
        }
        Set<SensitiveField> declared = ToolReadPermissionRegistry.resolve(tool)
                .map(ToolReadPermission::fields).orElse(Set.of());
        Map<SensitiveField, Boolean> visible = new EnumMap<>(SensitiveField.class);
        List<String> stripped = new ArrayList<>();
        String materialBatchRows = switch (tool.getToolName()) {
            case "material_batch_query" -> "$.data.content[";
            case "material_batch_wip_query" -> "$.data.batches[";
            default -> "";
        };
        collect(root, "$", declared, actor, visible, stripped, mode == ReadPermModeResolver.Mode.ENFORCE,
                "report_shipped_gross_profit".equals(tool.getToolName()),
                Set.of("income_statement_query", "balance_sheet_query", "cashflow_statement_query")
                        .contains(tool.getToolName()), materialBatchRows);
        if (stripped.isEmpty()) {
            return result;
        }
        ReadPermShadowLedger.record(new ReadPermShadowLedger.Event(site, tool.getToolName(), actor.factoryId(),
                actor.role(), mode, Decision.WOULD_STRIP, null, stripped));
        log.warn("AI_READ_PERM_SHADOW mode={} site={} tool={} factory={} role={} decision=WOULD_STRIP fields={}",
                mode, site, tool.getToolName(), actor.factoryId(), actor.role(), stripped);
        if (mode != ReadPermModeResolver.Mode.ENFORCE) {
            return result;
        }
        try {
            return objectMapper.writeValueAsString(root);
        } catch (Exception serialization) {
            throw new IllegalStateException("读权限剔除后无法生成结果", serialization);
        }
    }

    /** 工具级判定 (不看模式)。探测与 beforeRead 共用。 */
    Optional<DenyReason> denyReason(ToolExecutor tool, Actor actor) {
        Optional<ToolReadPermission> declaration = ToolReadPermissionRegistry.resolve(tool);
        if (declaration.isEmpty()) {
            return Optional.of(DenyReason.UNDECLARED);
        }
        if (actor.user() == null) {
            return Optional.of(DenyReason.UNKNOWN_ACTOR);
        }
        Set<String> required = declaration.get().toolPermissions();
        if (!required.isEmpty() && !hasAny(actor.user(), required)) {
            return Optional.of(DenyReason.MISSING_PERMISSION);
        }
        return Optional.empty();
    }

    public Optional<DenyReason> denyReason(ToolExecutor tool, Map<String, Object> context) {
        return denyReason(tool, actor(context));
    }

    /** 字段类对这个账号是否可见 —— 与页面同一判定。认不出执行人 → 不可见。 */
    boolean canView(SensitiveField field, Actor actor) {
        User user = actor.user();
        if (user == null) {
            return false;
        }
        return switch (field) {
            // AI 读工具是财务报表类出口, 不是往来单位主数据余额页: 不走 counterparty 授权 (sec-xt 收窄后的签名)
            case RECEIVABLE -> priceVisibility.canViewFinanceArApAmounts(user);
            case UNIT_PRICE -> priceVisibility.canViewPurchasePrices(user);
            case COST -> priceVisibility.canView(user, PriceSensitive.PURCHASE_OR_FINANCE);
            case AMOUNT -> statementAmounts.canView(actor.factoryId(), user.getId());
        };
    }

    public boolean canView(SensitiveField field, Map<String, Object> context) {
        return canView(field, actor(context));
    }

    private void collect(JsonNode node, String path, Set<SensitiveField> declared, Actor actor,
                         Map<SensitiveField, Boolean> visible, List<String> stripped, boolean remove,
                         boolean shippedProfit, boolean statement, String materialBatchRows) {
        if (node instanceof ObjectNode object) {
            boolean materialBatchRow = !materialBatchRows.isEmpty() && path.startsWith(materialBatchRows)
                    && path.indexOf(']', materialBatchRows.length()) == path.length() - 1;
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            List<String> toRemove = new ArrayList<>();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                JsonNode value = entry.getValue();
                if (materialBatchRow && Set.of("unitPrice", "totalPrice", "totalValue").contains(entry.getKey())) {
                    if (!value.isNull() && !visible.computeIfAbsent(SensitiveField.COST, f -> canView(f, actor))) {
                        stripped.add(path + "." + entry.getKey() + "[COST]");
                        if (remove) entry.setValue(com.fasterxml.jackson.databind.node.NullNode.getInstance());
                    }
                    continue;
                }
                Optional<SensitiveField> field = SensitiveField.classify(entry.getKey());
                if (field.isPresent() && (field.get().global() || declared.contains(field.get()))
                        && value != null && !value.isNull() && value.isValueNode()
                        && !visible.computeIfAbsent(field.get(), f -> statement
                                ? actor.user() != null && statementAmounts.canView(actor.factoryId(), actor.user().getId())
                                : shippedProfit && (f == SensitiveField.AMOUNT || f == SensitiveField.COST)
                                    ? priceVisibility.canView(actor.user(), PriceSensitive.FINANCE)
                                    : canView(f, actor))) {
                    stripped.add(path + "." + entry.getKey() + "[" + field.get() + "]");
                    toRemove.add(entry.getKey());
                } else {
                    collect(value, path + "." + entry.getKey(), declared, actor, visible, stripped, remove,
                            shippedProfit, statement, materialBatchRows);
                }
            }
            if (remove) {
                object.remove(toRemove);
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                collect(array.get(i), path + "[" + i + "]", declared, actor, visible, stripped, remove,
                        shippedProfit, statement, materialBatchRows);
            }
        }
    }

    private boolean hasAny(User user, Set<String> codes) {
        try {
            return permissions.hasAnyPermission(user, codes.toArray(new String[0]));
        } catch (RuntimeException failure) {
            return false;
        }
    }

    private boolean isWrite(ToolExecutor tool) {
        return writeGuard != null && writeGuard.isWriteTool(tool);
    }

    private Actor actor(Map<String, Object> context) {
        String factoryId = context == null || context.get("factoryId") == null ? null : context.get("factoryId").toString();
        String role = context == null || context.get("userRole") == null ? null : context.get("userRole").toString();
        Long userId = null;
        Object raw = context == null ? null : context.get("userId");
        if (raw instanceof Number number) {
            userId = number.longValue();
        } else if (raw != null) {
            try {
                userId = Long.parseLong(raw.toString().trim());
            } catch (NumberFormatException ignored) {
                userId = null;
            }
        }
        User user = null;
        if (userId != null && factoryId != null && users != null) {
            try {
                user = users.findById(userId)
                        .filter(u -> Boolean.TRUE.equals(u.getIsActive()))
                        .filter(u -> factoryId.equals(u.getFactoryId()))
                        .orElse(null);
            } catch (RuntimeException failure) {
                user = null;
            }
        }
        return new Actor(factoryId, userId, role, user);
    }

    /** 探测/测试用: 只读查看工具级声明。 */
    public static Set<String> declaredFieldClasses(ToolExecutor tool) {
        Set<String> out = new LinkedHashSet<>();
        ToolReadPermissionRegistry.resolve(tool).ifPresent(d -> d.fields().forEach(f -> out.add(f.name())));
        return Collections.unmodifiableSet(out);
    }
}
