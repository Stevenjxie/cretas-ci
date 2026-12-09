package com.cretas.aims.service.finance;

import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;

/** Whole-factory totals are safe only when the current caller may see the entire scope. */
public final class ShippedGrossProfitScope {
    private ShippedGrossProfitScope() {}

    public static boolean permits(String factoryId, BusinessRowScope rows, ProcessSecretLlmCostScope costs) {
        var actor = AuthenticatedActor.fromCurrentExecution().orElse(null);
        if (actor == null || rows == null || costs == null) return false;
        try {
            var creators = AuthenticatedActor.fromCurrentRequest().isPresent()
                    ? rows.recordCreatorIds(factoryId)
                    : rows.recordCreatorIdsForSubject(factoryId, actor);
            return creators == null && costs.forCurrentCaller(factoryId).isEmpty();
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
