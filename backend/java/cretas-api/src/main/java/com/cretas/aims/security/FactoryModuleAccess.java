package com.cretas.aims.security;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.UserModuleAccessService;
import com.cretas.aims.service.config.FactoryConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

@Component
@RequiredArgsConstructor
public class FactoryModuleAccess {
    private final FactoryConfigService configService;
    private final UserModuleAccessService userModuleAccessService;
    private final UserRepository users;

    public enum Outcome { ALLOWED, DISABLED, PLATFORM_DENIED, UNAUTHENTICATED, WRONG_FACTORY, MISSING_ACCESS }
    public record Decision(Outcome outcome, User user) {}

    public Decision check(String factoryId, String moduleCode, AuthenticatedActor actor,
                          Supplier<User> currentUser, String[] alternatives, String[] roles) {
        if (!configService.isModuleEnabled(factoryId, moduleCode)) {
            return new Decision(Outcome.DISABLED, null);
        }
        if (actor != null && actor.isPlatformAdmin()) {
            return new Decision(actor.hasFactoryBypass() ? Outcome.ALLOWED : Outcome.PLATFORM_DENIED, null);
        }
        User user = currentUser.get();
        if (user == null) return new Decision(Outcome.UNAUTHENTICATED, null);
        if (!factoryId.equals(user.getFactoryId())) return new Decision(Outcome.WRONG_FACTORY, user);
        if (canAccessAnyModule(user, factoryId, moduleCode, alternatives)
                || allowedByNamedRole(roles, user, moduleCode)) return new Decision(Outcome.ALLOWED, user);
        return new Decision(Outcome.MISSING_ACCESS, user);
    }

    public void requireForExecution(String factoryId, String moduleCode) {
        AuthenticatedActor actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        Decision decision = check(factoryId, moduleCode, actor,
                () -> actor == null || !factoryId.equals(actor.factoryId()) ? null
                        : users.findById(actor.id()).filter(user -> Boolean.TRUE.equals(user.getIsActive())).orElse(null),
                new String[0], new String[0]);
        if (decision.outcome() == Outcome.DISABLED) throw new BusinessException(403, "本厂未启用模块 " + moduleCode);
        if (decision.outcome() != Outcome.ALLOWED) throw new BusinessException(403, "当前账号无权访问模块 " + moduleCode);
    }

    /** {@link RequireModule#alsoAllowRoles()}: 点名的角色放行这条端点, 账号上显式 DENY 的除外。 */
    private boolean allowedByNamedRole(String[] roles, User user, String moduleCode) {
        if (roles.length == 0 || user.getRoleEnum() == null) {
            return false;
        }
        return java.util.Arrays.asList(roles).contains(user.getRoleEnum().name())
                && !userModuleAccessService.isExplicitlyDenied(user, moduleCode);
    }

    /** 主模块有权限就放行; 否则看 {@code alsoAllowModules} 里本厂已启用且账号有权限的模块。 */
    private boolean canAccessAnyModule(User user, String factoryId, String moduleCode, String[] alsoAllowModules) {
        if (userModuleAccessService.canAccessModule(user, moduleCode)) {
            return true;
        }
        // 管理员对主模块显式 DENY 是明确的决定, 不能被别的模块绕过去
        if (userModuleAccessService.isExplicitlyDenied(user, moduleCode)) {
            return false;
        }
        for (String alternative : alsoAllowModules) {
            if (configService.isModuleEnabled(factoryId, alternative)
                    && userModuleAccessService.canAccessModule(user, alternative)) {
                return true;
            }
        }
        return false;
    }
}
