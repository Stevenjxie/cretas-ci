package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.security.AuthenticatedActorType;

/**
 * Namespace of a gateway principal id (B397).
 *
 * <p>Platform accounts ({@code platform_admins}) and factory users ({@code users}) are numbered
 * independently, so the same numeric id can name two different people. Every gateway identity,
 * audit row and idempotency key therefore carries this type, and the type is always taken from
 * the authenticated context - never inferred from the id or from which table happens to contain
 * it.</p>
 */
public enum PrincipalType {
    /** A factory user ({@code users}) acting interactively in its own factory. */
    FACTORY_USER,
    /** A platform account ({@code platform_admins}); read-only on factory tools until migrated. */
    PLATFORM_USER,
    /** A background run executed on behalf of a verified factory run-as user (autonomous grants). */
    SYSTEM_RUN_AS,
    SERVICE,
    SYSTEM,
    /**
     * Legacy persisted value written before B397. Migration V20261202_61 rewrites stored rows to
     * {@link #FACTORY_USER}; the constant only keeps rows written by a not-yet-upgraded slot
     * readable. {@link ExecutionPrincipal} refuses it, so no new identity can carry it.
     */
    @Deprecated
    USER;

    /** Factory-user backed identities: re-read from {@code users} and bound to that row's factory. */
    public boolean isFactoryUserBacked() {
        return this == FACTORY_USER || this == SYSTEM_RUN_AS;
    }

    /** Human identities that carry roles rather than service scopes. */
    public boolean isHuman() {
        return this == FACTORY_USER || this == PLATFORM_USER || this == SYSTEM_RUN_AS;
    }

    /** The gateway type of an actor authenticated by {@code JwtAuthInterceptor}. */
    public static PrincipalType fromActor(AuthenticatedActorType actorType) {
        if (actorType == null) {
            throw new SecurityException("Authenticated actor type is required");
        }
        return switch (actorType) {
            case FACTORY_USER -> FACTORY_USER;
            case PLATFORM_ADMIN -> PLATFORM_USER;
        };
    }
}
