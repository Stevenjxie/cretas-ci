package com.cretas.aims.security;

import com.cretas.aims.client.PythonAnalysisIdentity;
import com.cretas.aims.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/** Resolves configured price visibility for an authenticated, active factory actor. */
@Component
@RequiredArgsConstructor
public class InsightPriceAccess {
    public static final String UPLOAD_PERMISSION = PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION;
    private final UserRepository users;
    private final PriceVisibility prices;

    /** Platform identity already admitted by the dashboard endpoint's factory permission checks. */
    public static Optional<AuthenticatedActor> platformDashboardReader() {
        return AuthenticatedActor.fromCurrentRequest().filter(AuthenticatedActor::hasFactoryBypass);
    }

    /** The admitted customer dashboard routes that can request full Gold sales aggregates. */
    public static boolean platformCustomerDashboardRead(String factoryId) {
        if (platformDashboardReader().isEmpty()
                || !(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) {
            return false;
        }
        var request = attrs.getRequest();
        Object mapping = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        return "GET".equals(request.getMethod())
                && variables instanceof Map<?, ?> pathVariables
                && factoryId.equals(pathVariables.get("factoryId"))
                && ("/api/mobile/{factoryId}/smart-bi/dashboard".equals(mapping)
                    || "/api/mobile/{factoryId}/smart-bi/dashboard/executive".equals(mapping)
                    || "/api/mobile/{factoryId}/smart-bi/dashboard/executive/custom".equals(mapping));
    }

    public boolean current(String factoryId) {
        return current(factoryId, PriceSensitive.SALES_OR_FINANCE);
    }

    /** Both cost views use the customer-dashboard price and finance-column decision. */
    public static boolean costStructureAmountsVisible(String factoryId, InsightPriceAccess access) {
        return platformDashboardReader().isPresent()
                ? platformCustomerDashboardRead(factoryId)
                : access != null && access.currentPriceAndFinanceColumns(factoryId);
    }

    public boolean currentSales(String factoryId) {
        return current(factoryId, PriceSensitive.SALES);
    }

    public boolean currentPurchase(String factoryId) {
        return current(factoryId, PriceSensitive.PURCHASE);
    }

    public boolean currentFinance(String factoryId) {
        return currentFinance(factoryId, true);
    }

    /** Original shipment-report admission, independent of the stronger cost-column grant. */
    public boolean currentShippedRevenue(String factoryId) {
        return currentFinance(factoryId, false);
    }

    private boolean currentFinance(String factoryId, boolean requireCosts) {
        if (AuthenticatedActor.fromCurrentExecution().filter(AuthenticatedActor::hasFactoryBypass).isPresent()) return true;
        try {
            var identity = PythonAnalysisIdentity.forFactory(factoryId);
            if (identity.userId() == null) return false;
            return users.findByIdAndFactoryId(Long.valueOf(identity.userId()), factoryId)
                    .filter(user -> Boolean.TRUE.equals(user.getIsActive()) && identity.role().equalsIgnoreCase(user.getRoleCode()))
                    .map(user -> (!requireCosts || prices.canViewFinanceColumns(user))
                            && prices.canReadFinanceReport(user)
                            && prices.canView(user, PriceSensitive.FINANCE)).orElse(false);
        } catch (IOException | RuntimeException denied) {
            return false;
        }
    }

    /**
     * The current factory reader passes the price decision ({@link #current(String)}) and the response mask's
     * finance-column rule ({@link PriceVisibility#canViewFinanceColumns}): exactly the readers whose finance
     * amounts the response mask leaves in place. Any failure ⇒ false.
     */
    public boolean currentPriceAndFinanceColumns(String factoryId) {
        try {
            var identity = PythonAnalysisIdentity.forFactory(factoryId);
            return identity.userId() != null && checkPriceAndFinanceColumns(
                    factoryId, Long.valueOf(identity.userId()), identity.role());
        } catch (IOException | RuntimeException denied) {
            return false;
        }
    }

    public boolean checkPriceAndFinanceColumns(String factoryId, Long userId, String role) {
        try {
            return users.findByIdAndFactoryId(userId, factoryId)
                    .filter(user -> Boolean.TRUE.equals(user.getIsActive()) && role.equalsIgnoreCase(user.getRoleCode()))
                    .map(user -> prices.canView(user, PriceSensitive.SALES_OR_FINANCE)
                            && prices.canViewFinanceColumns(user)).orElse(false);
        } catch (RuntimeException denied) {
            return false;
        }
    }

    /** Uploads require a factory user identity, including when invoked from a tool. */
    public boolean currentUpload(String factoryId) {
        return current(factoryId, UPLOAD_PERMISSION);
    }

    public boolean currentPrice(String factoryId) {
        return AuthenticatedActor.fromCurrentExecution().filter(AuthenticatedActor::hasFactoryBypass).isPresent()
                || current(factoryId, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION);
    }

    private boolean current(String factoryId, String spec) {
        if (PriceSensitive.SALES.equals(spec) && PlatformFactoryViewReadPolicy.isCurrentView()) return false;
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
