package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.security.AuthenticatedActor;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Builds the asserted, explicitly typed identity for trusted in-process Gateway callers (B397).
 *
 * <p>The principal type is a mandatory argument. Callers take it from the authenticated context
 * ({@link #interactiveType}, {@link PrincipalType#fromActor}) or, for autonomous runs, state
 * {@link PrincipalType#SYSTEM_RUN_AS}. It is never derived from the numeric id.</p>
 */
@Component
@RequiredArgsConstructor
public class AuthenticatedToolPrincipalFactory {

    private static final Set<PrincipalType> ASSERTABLE = Set.of(
            PrincipalType.FACTORY_USER, PrincipalType.PLATFORM_USER, PrincipalType.SYSTEM_RUN_AS);

    private final FactoryRepository factoryRepository;

    public ExecutionPrincipal create(PrincipalType principalType, String factoryId, Long userId, String userRole) {
        if (principalType == null
                || !ASSERTABLE.contains(principalType)
                || factoryId == null
                || factoryId.isBlank()
                || userId == null
                || userId <= 0
                || userRole == null
                || userRole.isBlank()) {
            throw new SecurityException("Authenticated tool identity is incomplete");
        }
        Factory factory = factoryRepository.findById(factoryId)
                .filter(candidate -> Boolean.TRUE.equals(candidate.getIsActive()))
                .filter(candidate -> candidate.getType() != null)
                .orElseThrow(() -> new SecurityException(
                        "Authenticated tool tenant is unavailable"));
        return new ExecutionPrincipal(
                factory.getId(),
                factory.getType().name(),
                userId.toString(),
                principalType,
                Set.of(userRole),
                Set.of(),
                Set.of());
    }

    /**
     * Type of the actor behind an interactive call, read from the authenticated execution context
     * (same three sources as {@code ToolRbacGuard.subjectOf}):
     * <ol>
     *   <li>the JWT actor of the current request, or the captured actor of a trusted async worker:
     *       its id must be {@code userId}, and its type is used as is;</li>
     *   <li>inside an HTTP request without a matching typed actor: rejected;</li>
     *   <li>server-side execution with no request and no captured actor: only a factory-user claim,
     *       which {@link ToolPrincipalPolicy#rehydrate} still binds to {@code users} and the factory.
     *       A platform identity can never come from here.</li>
     * </ol>
     */
    public static PrincipalType interactiveType(Long userId) {
        Optional<AuthenticatedActor> actor = AuthenticatedActor.fromCurrentExecution();
        if (actor.isPresent()) {
            return typeOf(actor.get(), userId);
        }
        if (RequestContextHolder.getRequestAttributes() != null) {
            throw new SecurityException("Authenticated actor type is unavailable");
        }
        return PrincipalType.FACTORY_USER;
    }

    /** Type of the JWT actor attached to {@code request}; the request must carry one for {@code userId}. */
    public static PrincipalType interactiveType(HttpServletRequest request, Long userId) {
        return AuthenticatedActor.current(request)
                .map(actor -> typeOf(actor, userId))
                .orElseThrow(() -> new SecurityException("Authenticated actor type is unavailable"));
    }

    private static PrincipalType typeOf(AuthenticatedActor actor, Long userId) {
        if (userId == null || !Objects.equals(actor.id(), userId)) {
            throw new SecurityException("Authenticated actor does not match the tool identity");
        }
        return PrincipalType.fromActor(actor.type());
    }
}
