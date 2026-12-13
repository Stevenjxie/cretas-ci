package com.cretas.aims.security;

import com.cretas.aims.entity.enums.DataScope;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/** A permission and ledger scope bound to one typed actor, tenant and read turn. */
@Slf4j
@Component
@RequiredArgsConstructor
public class ArApAmountAccess {
    private final PriceVisibility prices;
    private final UserRepository users;
    private final DataScopeResolver scopes;
    private static final ThreadLocal<Decision> WORKER = new ThreadLocal<>();

    /**
     * ROWS_ONLY (B646/B647): the reader may list ledger rows and counts, every amount is withheld.
     * It is neither {@link Decision#visible()} nor {@link Decision#wholeFactory()}, so every reader
     * that does not ask {@link Decision#rowsOnly()} keeps treating it as denied.
     */
    public enum Scope { DENIED, OWNERS, FACTORY, ROWS_ONLY, OWNER_ROWS_ONLY }
    private enum Purpose { LEDGER, COUNTERPARTY_READ, COUNTERPARTY_ENTRY, AGING_ROWS }

    public record Decision(String factoryId, AuthenticatedActor actor, Scope scope, List<Long> owners) {
        public Decision {
            owners = List.copyOf(owners);
        }

        public boolean visible() { return scope == Scope.OWNERS || scope == Scope.FACTORY; }
        public boolean rowsOnly() { return scope == Scope.ROWS_ONLY || scope == Scope.OWNER_ROWS_ONLY; }
        public boolean wholeFactory() { return scope == Scope.FACTORY; }

        public List<Long> requireOwners(String targetFactory) {
            if (!visible() || targetFactory == null || !targetFactory.equals(factoryId)) {
                throw new BusinessException(403, deniedMessage());
            }
            return owners;
        }
    }

    public static String deniedMessage() { return ErrorMessages.text("finance.arApAmount.denied"); }

    public static Decision currentOrDenied(ArApAmountAccess access, String factoryId) {
        Decision decision = access == null ? null : access.current(factoryId);
        return decision == null ? denied(factoryId, null) : decision;
    }

    /** Legacy mutation and bank-account gates only. Balance reads use counterpartyReadOrDenied. */
    public static Decision counterpartyOrDenied(ArApAmountAccess access, String factoryId) {
        return access == null ? denied(factoryId, null) : access.currentCounterparty(factoryId);
    }

    /** Read projection only. Counterparty write gates retain their existing authority. */
    public static Decision counterpartyReadOrDenied(ArApAmountAccess access, String factoryId) {
        Decision decision = access == null ? null : access.refreshForActor(factoryId,
                AuthenticatedActor.fromCurrentExecution().orElse(null), Purpose.COUNTERPARTY_READ);
        if (decision == null || decision.actor() == null || decision.actor().isPlatformAdmin()) {
            return denied(factoryId, decision == null ? null : decision.actor());
        }
        return decision;
    }

    public static Decision rowsOnlyOrDenied(ArApAmountAccess access, String factoryId) {
        Decision decision = access == null ? null : access.currentRowsOnly(factoryId);
        return decision == null ? denied(factoryId, null) : decision;
    }

    /**
     * B646/B647 (Steve 12-09): a platform actor inside a factory gets the ledger overview and aging
     * rows with amounts withheld. Resolved from the HTTP request only, never from a worker scope.
     */
    public Decision currentRowsOnly(String factoryId) {
        var actor = WORKER.get() != null ? null : AuthenticatedActor.fromCurrentRequest().orElse(null);
        if (actor == null || factoryId == null || factoryId.isBlank() || !actor.hasFactoryBypass()) {
            return denied(factoryId, actor);
        }
        return new Decision(factoryId, actor, Scope.ROWS_ONLY, List.of());
    }

    /**
     * Customer dashboard only (Steve 11-24, #2072): a platform actor keeps the receivable figures the
     * dashboard showed before B647. Reports, exports and AI tools resolve {@link #current} and stay masked.
     */
    public Decision currentForCustomerDashboard(String factoryId) {
        var decision = currentOrDenied(this, factoryId);
        var actor = decision.actor();
        if (decision.visible() || WORKER.get() != null || actor == null || !actor.hasFactoryBypass()
                || factoryId == null || factoryId.isBlank()) {
            return decision;
        }
        return new Decision(factoryId, actor, Scope.FACTORY, List.of());
    }

    /** Entry only. Amounts still require counterpartyReadOrDenied, including on credit status. */
    public boolean canEnterCreditStatus(String factoryId) {
        return currentCounterparty(factoryId).wholeFactory();
    }

    private Decision currentCounterparty(String factoryId) {
        // Inside an HTTP request this is exactly the request actor; on an AI tool worker it is the
        // gateway's trusted actor (SEC-CUSTSTATS-1201), so customer_stats gets the web's decision.
        var actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        return refreshForActor(factoryId, actor, Purpose.COUNTERPARTY_ENTRY);
    }

    public static boolean canViewCounterpartyLedger(Decision decision, BusinessRowScope rowScope) {
        if (decision.wholeFactory()) return true;
        if (!decision.visible() || rowScope == null) return false;
        // The ledger summary and this check share the request's record-creator snapshot.
        List<Long> queriedOwners = rowScope.recordCreatorIds(decision.factoryId());
        return queriedOwners != null && new java.util.HashSet<>(decision.owners()).containsAll(queriedOwners);
    }

    public Decision current(String factoryId) {
        var carried = WORKER.get();
        var actor = carried == null ? AuthenticatedActor.fromCurrentRequest().orElse(null)
                : AuthenticatedActor.fromCurrentExecution().orElse(null);
        return forActor(factoryId, actor == null && carried != null ? carried.actor() : actor);
    }

    public Decision forActor(String factoryId, AuthenticatedActor actor) {
        Decision carried = WORKER.get();
        if (carried != null) {
            return Objects.equals(actor, carried.actor()) && Objects.equals(factoryId, carried.factoryId())
                    ? carried : denied(factoryId, actor);
        }
        return refreshForActor(factoryId, actor);
    }

    static Decision denied(String factoryId, AuthenticatedActor actor) {
        return new Decision(factoryId, actor, Scope.DENIED, List.of());
    }

    /** Read current permissions even inside an SSE worker's captured scope. */
    public Decision refreshForActor(String factoryId, AuthenticatedActor actor) {
        return refreshForActor(factoryId, actor, Purpose.LEDGER);
    }

    /** Only the aging page may request scoped non-monetary rows after amount denial. */
    public Decision currentAgingRows(String factoryId) {
        if (WORKER.get() != null) return denied(factoryId, null);
        var actor = AuthenticatedActor.fromCurrentRequest().orElse(null);
        if (actor != null && actor.isPlatformAdmin()) return currentRowsOnly(factoryId);
        return refreshForActor(factoryId, actor, Purpose.AGING_ROWS);
    }

    private Decision refreshForActor(String factoryId, AuthenticatedActor actor, Purpose purpose) {
        var denied = denied(factoryId, actor);
        if (actor == null || factoryId == null || factoryId.isBlank()) return denied;
        if (actor.isPlatformAdmin()) {
            // Counterparty authority is also the established balance-write gate. Report/ledger
            // reads must not inherit that authority for a cross-factory platform actor.
            return purpose == Purpose.COUNTERPARTY_ENTRY && actor.hasFactoryBypass()
                    ? new Decision(factoryId, actor, Scope.FACTORY, List.of()) : denied;
        }
        if (!factoryId.equals(actor.factoryId())) return denied;
        try {
            var user = users.findByIdAndFactoryId(actor.id(), factoryId)
                    .filter(u -> Boolean.TRUE.equals(u.getIsActive()))
                    .filter(u -> actor.role() != null && actor.role().equalsIgnoreCase(u.getRoleCode()))
                    .orElse(null);
            if (user == null) return denied;
            boolean allowed = switch (purpose) {
                case COUNTERPARTY_ENTRY -> prices.canAccessCounterparty(user);
                case AGING_ROWS -> prices.canReadLedgerRows(user);
                case LEDGER, COUNTERPARTY_READ -> prices.canViewArApAmounts(user, purpose == Purpose.COUNTERPARTY_READ);
            };
            if (!allowed) return denied;
            var scope = scopes.resolveForLedger(user);
            boolean rows = purpose == Purpose.AGING_ROWS;
            if (scope.getScope() == DataScope.ALL) {
                return new Decision(factoryId, actor, rows ? Scope.ROWS_ONLY : Scope.FACTORY, List.of());
            }
            return new Decision(factoryId, actor, rows ? Scope.OWNER_ROWS_ONLY : Scope.OWNERS,
                    scopes.resolveLedgerOwners(scope));
        } catch (RuntimeException failure) {
            log.warn("AR/AP access could not be resolved for factory {}", factoryId, failure);
            return denied;
        }
    }

    public static Runnable carry(Decision decision, Runnable work) {
        return () -> withDecision(decision, () -> { work.run(); return null; });
    }

    /** Capture request-scoped read authority for workers with no servlet request. */
    public Runnable capture(Runnable work) {
        var decision = WORKER.get();
        if (decision != null) return carry(current(decision.factoryId()), work);
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) return work;
        var request = attributes.getRequest();
        var actor = AuthenticatedActor.current(request).orElse(null);
        if (actor == null) return work;
        Object target = request.getAttribute("factoryId");
        if (request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> path
                && path.get("factoryId") instanceof String factory) {
            target = factory;
        }
        String factoryId = target instanceof String factory ? factory : actor.factoryId();
        return carry(forActor(factoryId, actor), work);
    }

    public static <T> T withDecision(Decision decision, Supplier<T> work) {
        try (var ignored = bind(decision)) {
            return work.get();
        }
    }

    public static Binding bind(Decision decision) {
        var previous = WORKER.get();
        if (decision == null) WORKER.remove();
        else WORKER.set(decision);
        return () -> {
            if (previous == null) WORKER.remove();
            else WORKER.set(previous);
        };
    }

    public interface Binding extends AutoCloseable {
        @Override void close();
    }
}
