package com.cretas.aims.security;

import com.cretas.aims.security.ArApAmountAccess.Decision;
import com.cretas.aims.security.PriceFieldResponseAdvice.ToolPriceDecision;

import java.util.List;
import java.util.Objects;

/** One typed actor and target factory for both tool price grants and ledger ownership. */
public record ToolReadAccess(String factoryId, AuthenticatedActor actor, ToolPriceDecision price, Decision ledger) {
    public static ToolReadAccess resolve(PriceFieldResponseAdvice prices, ArApAmountAccess amounts,
                                         String factoryId, AuthenticatedActor actor, boolean refreshLedger) {
        if (factoryId == null || factoryId.isBlank()
                || actor != null && !actor.isPlatformAdmin() && !factoryId.equals(actor.factoryId())) {
            actor = null;
        }
        ToolPriceDecision price = prices == null ? null : prices.toolPriceDecision(actor);
        Decision ledger = amounts == null ? ArApAmountAccess.denied(factoryId, actor)
                : refreshLedger ? amounts.refreshForActor(factoryId, actor) : amounts.forActor(factoryId, actor);
        return new ToolReadAccess(factoryId, actor, price, ledger);
    }

    public boolean cacheable() {
        return price != null && !price.cacheFingerprint().isEmpty();
    }

    public List<Object> fingerprint() {
        var identity = actor == null ? List.of() : List.of(actor.type().name(), actor.id(),
                Objects.toString(actor.factoryId(), ""), Objects.toString(actor.role(), ""));
        return List.of("tool-read-v3", Objects.toString(factoryId, ""), identity,
                price == null ? List.of() : price.cacheFingerprint(),
                ledger.scope().name(), ledger.owners().stream().distinct().sorted().toList(), ledger.reportAmountGrant());
    }

    public ArApAmountAccess.Binding bind() {
        var prices = price == null ? null : price.bind();
        var ledgerScope = ArApAmountAccess.bind(ledger);
        return () -> {
            try {
                ledgerScope.close();
            } finally {
                if (prices != null) prices.close();
            }
        };
    }
}
