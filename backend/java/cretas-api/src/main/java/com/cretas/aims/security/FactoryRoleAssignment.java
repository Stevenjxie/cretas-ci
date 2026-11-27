package com.cretas.aims.security;

import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;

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
            // Use the persisted role so a token issued before a demotion cannot keep granting roles.
            return users.findByIdAndFactoryId(actor.id(), actor.factoryId())
                    .filter(user -> Boolean.TRUE.equals(user.getIsActive()))
                    .map(user -> new AuthenticatedActor(actor.type(), actor.id(), user.getFactoryId(), user.getRoleCode()))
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
        if (actor != null && actor.hasFactoryBypass()) return;
        FactoryUserRole caller = actor == null ? null : FactoryUserRole.fromRoleCode(actor.role());
        if (actor == null || actor.type() != AuthenticatedActorType.FACTORY_USER
                || !factoryId.equals(actor.factoryId()) || caller == null || !caller.isActive()
                || PlatformRoleBoundary.isPlatformTier(actor.role())
                || target.getLevel() < caller.getLevel()
                || (target == FactoryUserRole.factory_super_admin && caller != target)) {
            throw new BusinessException(403, "当前账号无权分配所选工厂角色")
                    .withCode("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN")
                    .withHint("请选择权限级别不高于当前账号的角色，或联系工厂超级管理员")
                    .withHintTarget("roleCode");
        }
    }

    public static void requireRoleValue(UserRepository users, String factoryId, String value, String currentValue) {
        PlatformRoleBoundary.refuseOnFactoryUser(value, currentValue);
        if (!PlatformRoleBoundary.isPlatformTier(value)) {
            requireCurrent(users, factoryId, roleValue(value));
        }
    }

    /** Position is also used to store role codes on legacy paths. Free-text job titles are allowed. */
    public static FactoryUserRole roleValue(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        for (FactoryUserRole role : FactoryUserRole.values()) {
            if (role.name().equalsIgnoreCase(trimmed)) return role;
        }
        return switch (trimmed.toLowerCase(Locale.ROOT)) {
            case "factory_admin" -> FactoryUserRole.factory_super_admin;
            case "production_supervisor" -> FactoryUserRole.workshop_supervisor;
            case "factory_operator" -> FactoryUserRole.operator;
            default -> null;
        };
    }
}
