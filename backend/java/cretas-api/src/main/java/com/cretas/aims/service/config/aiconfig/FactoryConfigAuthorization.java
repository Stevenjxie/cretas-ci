package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.ai.tool.gateway.AuthenticatedToolPrincipalFactory;
import com.cretas.aims.ai.tool.gateway.ExecutionPrincipal;
import com.cretas.aims.ai.tool.gateway.PrincipalType;
import com.cretas.aims.ai.tool.gateway.ToolPrincipalPolicy;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;

import java.util.Locale;
import java.util.Set;

final class FactoryConfigAuthorization {
    static final Set<String> ROLES = Set.of("factory_super_admin", "permission_admin");
    private static final Set<String> RESERVED = Set.of("GLOBAL", "PLATFORM", "SHARED");

    private FactoryConfigAuthorization() {}

    static ExecutionPrincipal require(String factoryId, AuthenticatedToolPrincipalFactory principals,
                                      ToolPrincipalPolicy policy) {
        return require(factoryId, principals, policy, AuthenticatedActor.fromCurrentRequest().orElse(null));
    }

    static ExecutionPrincipal require(String factoryId, AuthenticatedToolPrincipalFactory principals,
                                      ToolPrincipalPolicy policy, AuthenticatedActor actor) {
        if (actor == null || actor.type() != AuthenticatedActorType.FACTORY_USER
                || factoryId == null || factoryId.isBlank() || !factoryId.equals(actor.factoryId())
                || RESERVED.contains(factoryId.toUpperCase(Locale.ROOT))
                || actor.role() == null || !ROLES.contains(actor.role())) {
            throw forbidden();
        }
        ExecutionPrincipal asserted;
        try {
            asserted = principals.create(
                    PrincipalType.fromActor(actor.type()), factoryId, actor.id(), actor.role());
        } catch (SecurityException error) {
            throw forbidden();
        }
        return policy.rehydrate(asserted)
                .map(ToolPrincipalPolicy.RehydratedPrincipal::principal)
                .filter(current -> current.roles().stream().anyMatch(ROLES::contains))
                .filter(current -> FactoryType.valueOf(current.businessType()).hasProductionCapability())
                .orElseThrow(FactoryConfigAuthorization::forbidden);
    }

    static BusinessException forbidden() {
        return new BusinessException(403, "仅限本厂获授权的管理员操作此设置");
    }
}
