package com.cretas.aims.service.finance;

import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.PermissionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Shared amount authorization for statutory report responses, workbooks and tools. */
@Slf4j
@Service
@RequiredArgsConstructor
public class StatementAmountAccess {
    public static String deniedMessage() {
        return ErrorMessages.text("finance.statementAmount.denied");
    }

    private final PermissionService permissions;
    private final UserRepository users;

    /**
     * HTTP callers use the current authenticated actor. A tool may also supply its
     * server-bound executor id when running outside the HTTP request.
     */
    public boolean canView(String factoryId, Long executorId) {
        AuthenticatedActor actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        if (actor != null) {
            if (executorId != null && !actor.id().equals(executorId)) {
                return false;
            }
            if (actor.isPlatformAdmin()) {
                // Factory-view tokens still go through JwtAuthInterceptor's read-path policy.
                return actor.hasFactoryBypass();
            }
            if (!factoryId.equals(actor.factoryId())) {
                return false;
            }
            executorId = actor.id();
        }
        if (executorId == null) {
            return false;
        }
        try {
            return (actor == null ? users.findById(executorId)
                    : users.findByIdAndFactoryId(executorId, actor.factoryId()))
                    .filter(user -> Boolean.TRUE.equals(user.getIsActive()) && factoryId.equals(user.getFactoryId()))
                    .filter(user -> permissions.hasPermission(user, "finance:read"))
                    .filter(user -> permissions.hasPermission(user, PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION))
                    .isPresent();
        } catch (RuntimeException error) {
            log.warn("Could not resolve statement amount permission for factory {}", factoryId, error);
            return false;
        }
    }
}
