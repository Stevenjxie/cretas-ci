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
        try {
            var identity = PythonAnalysisIdentity.forFactory(factoryId);
            return identity.userId() != null && check(factoryId, Long.valueOf(identity.userId()), identity.role());
        } catch (IOException denied) {
            return false;
        }
    }

    public boolean check(String factoryId, Long userId, String role) {
        try {
            return users.findByIdAndFactoryId(userId, factoryId)
                    .filter(user -> Boolean.TRUE.equals(user.getIsActive()) && role.equalsIgnoreCase(user.getRoleCode()))
                    .map(user -> prices.canView(user, PriceSensitive.SALES_OR_FINANCE))
                    .orElse(false);
        } catch (RuntimeException denied) {
            return false;
        }
    }
}
