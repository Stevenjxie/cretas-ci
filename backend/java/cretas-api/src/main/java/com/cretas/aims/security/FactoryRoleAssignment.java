package com.cretas.aims.security;

import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.util.Locale;

/** Role ceiling for writes to factory accounts and invitations. */
public final class FactoryRoleAssignment {
    private FactoryRoleAssignment() {}

    public static void requireCurrent(UserRepository users, String factoryId, FactoryUserRole target) {
        if (target == null || target == FactoryUserRole.unactivated) return;
        require(currentActor(users), factoryId, target);
    }

    public static AuthenticatedActor currentActor(UserRepository users) {
        AuthenticatedActor actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        if (actor != null && actor.type() == AuthenticatedActorType.FACTORY_USER) {
            // The role code determines the level. A scalar read bypasses the User cached by JWT/OSIV.
            return users.findAuthorizationState(actor.id(), actor.factoryId())
                    .filter(state -> Boolean.TRUE.equals(state.active()))
                    .map(state -> new AuthenticatedActor(actor.type(), actor.id(), actor.factoryId(), state.roleCode()))
                    .orElse(null);
        }
        return actor;
    }

    public static void require(AuthenticatedActor actor, String factoryId, FactoryUserRole target) {
        if (target == null || target == FactoryUserRole.unactivated) return;
        if (target.isRetiredRestaurantRole()) {
            throw new BusinessException(400, "餐饮专属角色已退役，不能新分配")
                    .withCode("RETIRED_RESTAURANT_ROLE")
                    .withHint("请选择食品工厂业务角色").withHintTarget("roleCode");
        }
        if (hasAdministrativeBypass(actor, factoryId)) return;
        FactoryUserRole caller = callerRole(actor, factoryId, false);
        if (caller == null || target.getLevel() <= caller.getLevel()) {
            throw roleAssignmentForbidden();
        }
    }

    public static void requireInvitationAdministrator(AuthenticatedActor actor, String factoryId) {
        if (hasAdministrativeBypass(actor, factoryId)) return;
        // The controller allowlist sees the token role. Apply it again to the persisted role.
        FactoryUserRole caller = callerRole(actor, factoryId, false);
        if (caller != FactoryUserRole.hr_admin && caller != FactoryUserRole.permission_admin) {
            throw roleAssignmentForbidden();
        }
    }

    public static void requireInvitationRenewal(AuthenticatedActor actor, String factoryId,
                                                FactoryUserRole invitedRole, String position) {
        if (invitedRole != null) requireRoleValue(actor, factoryId, invitedRole.name(), null);
        requireRoleValue(actor, factoryId, position, null);
    }

    private static BusinessException roleAssignmentForbidden() {
        return new BusinessException(403, "当前账号无权分配所选工厂角色")
                .withCode("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN")
                .withHint("请选择权限级别低于当前账号的角色，或联系工厂超级管理员")
                .withHintTarget("roleCode");
    }

    public static void requireManage(AuthenticatedActor actor, User target) {
        String factoryId = target.getFactoryId();
        if (hasAdministrativeBypass(actor, factoryId)) return;
        FactoryUserRole caller = callerRole(actor, factoryId, true);
        if (caller == null
                || isSameOrHigher(target.getRoleCode(), caller)
                || isSameOrHigher(target.getPosition(), caller)) {
            throw new BusinessException(403, "当前账号无权管理该用户")
                    .withCode("FACTORY_USER_MANAGEMENT_FORBIDDEN")
                    .withHint("请联系工厂超级管理员处理同级或更高权限的用户");
        }
    }

    public static void requireHrWrite(PermissionService permissions, AuthenticatedActor actor, String factoryId) {
        if (actor == null || actor.isPlatformAdmin() || !factoryId.equals(actor.factoryId())) {
            // The subsequent management or invitation guard checks actor scope and typed platform bypass.
            return;
        }
        // The scalar projection supplies the current role even when JWT/OSIV cached an older User.
        User caller = new User();
        caller.setId(actor.id());
        caller.setFactoryId(actor.factoryId());
        caller.setRoleCode(actor.role());
        caller.setIsActive(true);
        if (!permissions.hasFreshPermission(caller, "hr:read_write")) {
            throw new BusinessException(403, "当前账号没有人事管理写权限")
                    .withCode("FACTORY_USER_MANAGEMENT_FORBIDDEN")
                    .withHint("请联系管理员核对人事管理权限");
        }
    }

    public static void requireOtherUserForRoleChange(AuthenticatedActor actor, User target) {
        if (actor != null && actor.type() == AuthenticatedActorType.FACTORY_USER
                && actor.id().equals(target.getId())) {
            throw new BusinessException(403, "不能修改自己的角色")
                    .withCode("SELF_ROLE_CHANGE_FORBIDDEN")
                    .withHint("请联系有权限的其他管理员分配角色").withHintTarget("roleCode");
        }
    }

    public static void lockUserAdministration(JdbcTemplate jdbc, String factoryId) {
        // Reuse the reporting lock for writes that authorize against current account state.
        if (jdbc != null) jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended('user-reporting:' || ?, 0))",
                (RowCallbackHandler) rs -> { }, factoryId);
    }

    private static boolean hasAdministrativeBypass(AuthenticatedActor actor, String factoryId) {
        return actor != null && (actor.hasFactoryBypass() ||
                (actor.type() == AuthenticatedActorType.FACTORY_USER && factoryId.equals(actor.factoryId())
                        && FactoryUserRole.factory_super_admin.name().equals(actor.role())));
    }

    private static FactoryUserRole callerRole(AuthenticatedActor actor, String factoryId, boolean managingExistingUser) {
        if (actor == null || actor.type() != AuthenticatedActorType.FACTORY_USER
                || !factoryId.equals(actor.factoryId()) || PlatformRoleBoundary.isPlatformTier(actor.role())) {
            return null;
        }
        if (managingExistingUser && "factory_admin".equals(actor.role())) {
            // Historical factory managers can still manage lower-ranked accounts.
            return FactoryUserRole.factory_super_admin;
        }
        FactoryUserRole caller = FactoryUserRole.fromRoleCode(actor.role());
        return caller.isActive() ? caller : null;
    }

    private static boolean isSameOrHigher(String value, FactoryUserRole caller) {
        FactoryUserRole role = roleValue(value);
        return PlatformRoleBoundary.isPlatformTier(value) || role == FactoryUserRole.factory_super_admin
                || (role != null && role.getLevel() <= caller.getLevel());
    }

    public static void requireRoleValue(UserRepository users, String factoryId, String value, String currentValue) {
        PlatformRoleBoundary.refuseOnFactoryUser(value, currentValue);
        if (!PlatformRoleBoundary.isPlatformTier(value)) {
            requireCurrent(users, factoryId, roleValue(value));
        }
    }

    public static void requireRoleValue(AuthenticatedActor actor, String factoryId, String value, String currentValue) {
        PlatformRoleBoundary.refuseOnFactoryUser(value, currentValue);
        if (!PlatformRoleBoundary.isPlatformTier(value)) require(actor, factoryId, roleValue(value));
    }

    /** Position is also used to store role codes on legacy paths. Free-text job titles are allowed. */
    public static FactoryUserRole roleValue(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        for (FactoryUserRole role : FactoryUserRole.values()) {
            if (role.name().equalsIgnoreCase(trimmed)) return role;
        }
        return switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "factory_admin", "超级管理员", "工厂超级管理员" -> FactoryUserRole.factory_super_admin;
            case "平台管理员", "平台超级管理员" -> FactoryUserRole.platform_admin;
            case "production_supervisor" -> FactoryUserRole.workshop_supervisor;
            case "factory_operator" -> FactoryUserRole.operator;
            default -> null;
        };
    }
}
