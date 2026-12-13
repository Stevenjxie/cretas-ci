package com.cretas.aims.ai.tool;

import com.cretas.aims.ai.catalog.FactoryIntentCatalog;
import com.cretas.aims.entity.User;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.i18n.SupportedLocale;
import com.cretas.aims.permission.PermissionModuleCatalog;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * W5 红线 (AI-RBAC): AI Tool 执行链的 RBAC 守卫。
 *
 * <p>背景 (Fable 系统性审计): HTTP 面 RBAC 由 controller {@code @RequirePermission} 收口
 * (经 {@code PermissionInterceptor} → {@code PermissionService.hasAnyPermission})。但
 * <b>AI tool 直调 service 绕过了 controller 拦截器</b> —— 敏感写工具 (删批次/改入库量/财审退货)
 * 在 AI 对话路径上没有任何鉴权, W0 WriteGuard 只是"确认门"不做鉴权。结果: 仓管经 AI 删批次,
 * 非财务经 AI 财审退货, 均能绕过 HTTP 面的 403。
 *
 * <p>本守卫把 controller 用的同一套权限判定 ({@link PermissionService#hasAnyPermission}) 搬进
 * tool 执行链: 先认出类型化主体 ({@link #subjectOf}: 平台 / 工厂 + 厂号)。工厂用户加载本厂的 {@link User},
 * 用实际工厂角色和工厂级 (L2/L1/矩阵) 权限矩阵判定。平台主体不查询 users 表，
 * 保持 AI 工具对工厂权限码及工厂角色的准入口径。
 *
 * <p><b>fail-closed</b>: 缺主体 / 主体与上下文对不上 / user 不存在或不在本厂 / 加载失败 → 拒绝。
 */
@Slf4j
@Component
public class ToolRbacGuard {

    /** 服务端显式主体的上下文键, 值须为 {@link AuthenticatedActor} 实例。见 {@link #subjectOf}。 */
    public static final String SUBJECT_KEY = "__toolSubject";

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PermissionService permissionService;

    /**
     * 判断 AI 调用者是否拥有指定权限之一 (镜像 controller {@code @RequirePermission} 的
     * {@code requireAll=false} 任一语义)。
     *
     * @param context tool 执行上下文 (须含 userId)
     * @param permissionCodes 需要的权限码 (任一即可), 如 {@code "warehouse:read_write"}
     * @return true=放行; false=拒绝 (含解析失败的 fail-closed)
     */
    public boolean hasAnyPermission(Map<String, Object> context, String... permissionCodes) {
        try {
            Subject subject = resolveSubject(context);
            if (subject == null) {
                return false;
            }
            if (subject.actor().isPlatformAdmin()) {
                return false;
            }
            User user = loadUser(subject);
            if (user == null) {
                return false;
            }
            return permissionService.hasAnyPermission(user, permissionCodes);
        } catch (Exception e) {
            log.warn("AI tool RBAC 解析失败, fail-closed 拒绝: {}", e.getMessage());
            return false;
        }
    }

    public boolean hasFreshPermission(Map<String, Object> context, String permissionCode) {
        try {
            Subject subject = resolveSubject(context);
            User user = subject == null ? null : loadUser(subject);
            return user != null && permissionService.hasFreshPermission(user, permissionCode);
        } catch (Exception e) {
            Throwable cause = org.springframework.core.NestedExceptionUtils.getMostSpecificCause(e);
            StackTraceElement[] frames = cause.getStackTrace();
            log.warn("AI tool fresh permission check failed: cause={}, firstFrame={}",
                    cause.getClass().getName(), frames.length == 0 ? "unknown" : frames[0]);
            return false;
        }
    }

    /**
     * 在给定的权限码里, 挑出调用者真正拥有的那些 (spec §8.2 识别层候选过滤用)。
     *
     * <p>每个码都走 {@link #hasAnyPermission} 同一个判定 ({@link PermissionService#hasAnyPermission}:
     * L2 工厂覆盖 / L1 平台默认 / 硬编码矩阵三层 + 特例码), 所以结果与执行期鉴权<b>逐码一致</b>。
     *
     * <p>⛔ 不要换回 {@link PermissionService#getUserPermissions}「取全集」: 它只读硬编码矩阵、
     * 只产出 {@code module:read} / {@code module:write}, 永远产不出 {@code module:read_write}
     * 这类码 —— 2026-10-05 实测它让 OPERATE 模式把所有 {@code *:read_write} 写意图对所有角色剔掉。
     * 权限码的动作词是开放集 ({@code procurement:price:view} …), 任何「枚举全集」都会漏;
     * 只有拿意图上真实写着的码去问, 两边才是同一套词汇。
     *
     * <p><b>失败返回 null 而不是空集</b>: 空集会让候选过滤把所有写意图都剔掉, 等于用一次
     * User 查询失败静默改变用户看到的候选; null 表示"未知, 不按权限过滤", 把判定留给下游真正的
     * 鉴权门 ({@link com.cretas.aims.service.execution.IntentPermissionGate} / ToolRbacEnforcer)。
     * 候选过滤是收窄优化, <b>不是</b>授权点 —— 这里放行绝不等于有权限。
     *
     * @param codes 要问的权限码 (单码, 不含逗号)
     * @return 其中调用者拥有的码; null = 无法解析
     */
    public java.util.Set<String> grantedAmong(Map<String, Object> context, java.util.Collection<String> codes) {
        try {
            Subject subject = resolveSubject(context);
            if (subject == null) {
                return null;
            }
            if (subject.actor().isPlatformAdmin()) {
                return java.util.Set.of();
            }
            User user = loadUser(subject);
            if (user == null) {
                return null;
            }
            java.util.Set<String> granted = new java.util.LinkedHashSet<>();
            for (String code : codes) {
                if (code != null && !code.isBlank() && permissionService.hasAnyPermission(user, code)) {
                    granted.add(code);
                }
            }
            return granted;
        } catch (Exception e) {
            log.warn("AI 候选过滤权限集解析失败 (跳过权限过滤): {}", e.getMessage());
            return null;
        }
    }

    /**
     * 调用者的工厂角色码取自工厂用户记录。已认证的平台主体没有工厂角色。
     *
     * @return 角色码; null = 无法解析 (调用方按拒绝处理)
     */
    public String roleOf(Map<String, Object> context) {
        try {
            Subject subject = resolveSubject(context);
            if (subject == null) {
                return null;
            }
            if (subject.actor().isPlatformAdmin()) {
                return null;
            }
            User user = loadUser(subject);
            return user == null ? null : user.getRoleCode();
        } catch (Exception e) {
            log.warn("AI tool 角色解析失败, fail-closed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 拒绝时构造一致的提示文案 (4 位一体: 谁的角色 / 缺什么权限 / 怎么办)。
     */
    public String denyMessage(Map<String, Object> context, String action, String... permissionCodes) {
        return standardDenyMessage(context != null ? String.valueOf(context.getOrDefault("userRole", "")) : "",
                action, permissionCodes);
    }

    /** 同上, 不需要实例 (澄清候选全被权限滤掉时按同一格式说明, 见 ClarificationCandidateService)。 */
    public static String standardDenyMessage(String userRole, String action, String... permissionCodes) {
        String hint = ErrorMessages.text("guard.contactFactoryAdmin");
        if (!SupportedLocale.DEFAULT.equals(RequestLocaleContext.currentLanguage())) {
            return ErrorMessages.text("guard.toolPermissionDenied") + " " + hint;
        }

        String role = RoleDisplay.of(userRole == null ? "" : userRole);
        var permissions = permissionCodes == null ? java.util.List.<String>of()
                : java.util.Arrays.stream(permissionCodes).map(ToolRbacGuard::permissionLabel).distinct().toList();
        // The guard already decided access. Keep long alternative lists out of the chat reply.
        String need = permissions.isEmpty() || permissions.size() > 2 ? ""
                : ErrorMessages.text("guard.toolPermissionRequired", "permissions", String.join("或", permissions));
        return ErrorMessages.text("guard.toolPermissionDeniedNamed", "role", role, "action", actionLabel(action))
                + need + hint;
    }

    /**
     * 工具名 / 意图码 → 功能名。来源是平台意图目录 {@link FactoryIntentCatalog} 里的中文意图名
     * (运行时 ai_intent_configs 就是它的投影), 这里不再手写第二份映射 (2026-11-16: 手写表只登记了
     * 1 个工具, 其余全部显示成「该功能」)。目录里没有 (或一个工具对应多个不同意图名) 才兜底「该功能」,
     * 不原样显示 ASCII 标识。
     */
    static String actionLabel(String action) {
        if (action == null) return "该功能";
        java.util.Optional<String> resolved = FactoryIntentCatalog.displayNameForAction(action);
        if (resolved.isPresent()) return resolved.get();
        return action.matches("[A-Za-z0-9_:.\\-]+") ? "该功能" : action;
    }

    /**
     * 权限码 → 中文名: 模块名取 {@link PermissionModuleCatalog} (权限配置页 / HTTP 403 同一份),
     * 动作词按码的后缀 (与 PermissionInterceptor 的 读/写/审批 同口径, 写类不说成「查看」)。
     * 模块名查不到才兜底「对应模块的…权限」。
     */
    static String permissionLabel(String code) {
        boolean write = code != null && (code.endsWith(":read_write") || code.endsWith(":write") || code.contains("write"));
        String[] parts = code == null ? new String[0] : code.split(":");
        if (parts.length >= 2 && PermissionModuleCatalog.hasLabel(parts[0])) {
            String module = PermissionModuleCatalog.label(parts[0]);
            String last = parts[parts.length - 1];
            String action = write ? "操作" : "approve".equals(last) ? "审批" : "create".equals(last) ? "创建" : "查看";
            // 三段码 (如 procurement:price:view) 是模块内的专项权限, 没有可引用的中文名, 不编造子项名
            return module + (parts.length > 2 ? "（专项" + action + "）" : "（" + action + "）");
        }
        // 未登记的码: 写权限不能说成「查看权限」
        return write ? "对应模块的操作权限" : "对应模块的查看权限";
    }

    /**
     * 本次判定的主体: 类型 (平台 / 工厂) + 厂号 + id, 三样对得上才算。空 = 缺主体或对不上, 调用方一律拒绝。
     *
     * <ol>
     *   <li>服务端显式给的主体 ({@link #SUBJECT_KEY}, 只认类型化实例, 请求 / 模型的 JSON 造不出来):
     *       「替另一个人判」的入口 (数字班组候选确认人 / MCP 配置主体 / SOP 执行人) 用;</li>
     *   <li>当前执行线程上已认证的主体 ({@link AuthenticatedActor#fromCurrentExecution()})。上下文里的
     *       userId 不是这个人 ⇒ 拒;</li>
     *   <li>线程上没有主体 (无请求的服务端执行): 上下文须同时绑定厂号、userId、角色, 只当作<b>工厂用户</b>的声明,
     *       还要与库里那一行的厂号、角色都一致 ({@link #loadUser})。平台主体永远不从这里来。</li>
     * </ol>
     *
     * <p>平台账号与工厂用户的数字 id 各自编号, 会撞号 (B340): 不许只拿数字 id 去 users 表找人。
     */
    public Optional<AuthenticatedActor> subjectOf(Map<String, Object> context) {
        Subject subject = resolveSubject(context);
        if (subject == null) {
            return Optional.empty();
        }
        if (subject.actor().isPlatformAdmin()) {
            return Optional.of(subject.actor());
        }
        return loadUser(subject) == null ? Optional.empty() : Optional.of(subject.actor());
    }

    /** claimedRole 仅第 3 种来源非空: 还须与库里的角色一致。 */
    private record Subject(AuthenticatedActor actor, String claimedRole) {
    }

    private Subject resolveSubject(Map<String, Object> context) {
        Long userId = userIdOf(context);
        if (userId == null) {
            return null;
        }
        String factoryId = text(context.get("factoryId"));
        if (context.get(SUBJECT_KEY) instanceof AuthenticatedActor explicit) {
            return matches(explicit, userId, factoryId) ? new Subject(explicit, null) : null;
        }
        Optional<AuthenticatedActor> current = AuthenticatedActor.fromCurrentExecution();
        if (current.isPresent()) {
            return matches(current.get(), userId, factoryId) ? new Subject(current.get(), null) : null;
        }
        if (RequestContextHolder.getRequestAttributes() != null) {
            return null;
        }
        String role = text(context.get("userRole"));
        if (factoryId == null || role == null || userId <= 0) {
            return null;
        }
        return new Subject(new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, userId, factoryId, role), role);
    }

    /** 上下文没带厂号 (意图权限门) 时以主体自己的厂号为准; 带了就必须一致。平台主体没有固定厂号。 */
    private static boolean matches(AuthenticatedActor actor, Long userId, String factoryId) {
        if (!Objects.equals(actor.id(), userId)) {
            return false;
        }
        return actor.isPlatformAdmin()
                || (actor.factoryId() != null && (factoryId == null || factoryId.equals(actor.factoryId())));
    }

    private User loadUser(Subject subject) {
        AuthenticatedActor actor = subject.actor();
        if (actor.isPlatformAdmin()) {
            return null;
        }
        return userRepository.findById(actor.id())
                .filter(user -> Objects.equals(actor.factoryId(), user.getFactoryId()))
                .filter(user -> subject.claimedRole() == null
                        || subject.claimedRole().equalsIgnoreCase(user.getRoleCode()))
                .orElse(null);
    }

    private static String text(Object value) {
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    private static Long userIdOf(Map<String, Object> context) {
        Object userIdObj = context == null ? null : context.get("userId");
        if (userIdObj instanceof Long id) {
            return id;
        }
        if (userIdObj instanceof Integer id) {
            return id.longValue();
        }
        if (userIdObj instanceof String id) {
            try {
                return Long.parseLong(id);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }
}
