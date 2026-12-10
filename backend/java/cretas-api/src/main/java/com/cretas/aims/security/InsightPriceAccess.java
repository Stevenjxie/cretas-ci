package com.cretas.aims.security;

import com.cretas.aims.client.PythonAnalysisIdentity;
import com.cretas.aims.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Optional;

/** Resolves configured price visibility for an authenticated, active factory actor. */
@Component
@RequiredArgsConstructor
public class InsightPriceAccess {
    private final UserRepository users;
    private final PriceVisibility prices;

    /** Platform identity already admitted by the dashboard endpoint's factory permission checks. */
    public static Optional<AuthenticatedActor> platformDashboardReader() {
        return AuthenticatedActor.fromCurrentRequest().filter(AuthenticatedActor::hasFactoryBypass);
    }

    public boolean current(String factoryId) {
        return current(factoryId, PriceSensitive.SALES_OR_FINANCE);
    }

    public boolean currentPurchase(String factoryId) {
        return current(factoryId, PriceSensitive.PURCHASE);
    }

    public boolean currentFinance(String factoryId) {
        if (AuthenticatedActor.fromCurrentExecution().filter(AuthenticatedActor::hasFactoryBypass).isPresent()) return true;
        try {
            var identity = PythonAnalysisIdentity.forFactory(factoryId);
            if (identity.userId() == null) return false;
            return users.findByIdAndFactoryId(Long.valueOf(identity.userId()), factoryId)
                    .filter(user -> Boolean.TRUE.equals(user.getIsActive()) && identity.role().equalsIgnoreCase(user.getRoleCode()))
                    .map(user -> prices.canReadFinanceReport(user)
                            && prices.canView(user, PriceSensitive.FINANCE)).orElse(false);
        } catch (IOException | RuntimeException denied) {
            return false;
        }
    }

    public boolean currentPrice(String factoryId) {
        return AuthenticatedActor.fromCurrentExecution().filter(AuthenticatedActor::hasFactoryBypass).isPresent()
                || current(factoryId, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION);
    }

    private boolean current(String factoryId, String spec) {
        try {
            var identity = PythonAnalysisIdentity.forFactory(factoryId);
            return identity.userId() != null && check(factoryId, Long.valueOf(identity.userId()), identity.role(), spec);
        } catch (IOException denied) {
            return false;
        }
    }

    public boolean check(String factoryId, Long userId, String role) {
        return check(factoryId, userId, role, PriceSensitive.SALES_OR_FINANCE);
    }

    public boolean check(String factoryId, Long userId, String role, String spec) {
        try {
            return users.findByIdAndFactoryId(userId, factoryId)
                    .filter(user -> Boolean.TRUE.equals(user.getIsActive()) && role.equalsIgnoreCase(user.getRoleCode()))
                    .map(user -> prices.canView(user, spec))
                    .orElse(false);
        } catch (RuntimeException denied) {
            return false;
        }
    }
}
