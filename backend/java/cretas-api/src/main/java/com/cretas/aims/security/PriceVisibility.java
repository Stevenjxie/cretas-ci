package com.cretas.aims.security;

import com.cretas.aims.entity.User;
import com.cretas.aims.service.PermissionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 价格可见性的唯一判定点 (S5-12)。
 *
 * <p>规格 = {@link PriceSensitive#permission()} / {@link PriceScope#value()} 的取值:
 * 一个或多个权限码, {@code |} 分隔, 任一满足即可见。采购、销售和财务读走配置
 * (L2 工厂覆盖 → L1 平台默认; 采购和财务保留无配置时的原有口径),
 * 在权限配置界面里改得动; 其它权限码照常 {@link PermissionService#hasPermission}。
 *
 * <p>判定出错一律按不可见处理 (fail closed)。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PriceVisibility {

    private final PermissionService permissionService;

    /**
     * 工厂没有 L2 / L1 配置行时谁能看采购价 (S5-12 裁定 b): 只有采购岗; 财务经由
     * {@link PriceSensitive#PURCHASE_OR_FINANCE} 的 finance:read 看财务入口上的采购金额。
     * ⛔ 不要加 warehouse_manager / viewer / operations_coordinator / dispatcher / production_manager —
     * PR #415 有意不让他们看采购价, 兜底矩阵虽然给了他们采购读。
     */
    static final java.util.Set<String> PROCUREMENT_FALLBACK_ROLES = java.util.Set.of("procurement_manager");

    /** 同上, finance:read 未配置时只有财务岗。 */
    static final java.util.Set<String> FINANCE_FALLBACK_ROLES = java.util.Set.of("finance_manager");

    /** 采购 / 销售 / 财务读走配置判定, 其它权限码照常 hasPermission。 */
    private boolean check(User user, String code) {
        if (PriceSensitive.AR_AP.equals(code)) return canViewArApAmounts(user, true);
        if (PriceSensitive.AR_AP_FINANCE.equals(code)) return canViewArApAmounts(user, false);
        if (PriceSensitive.PURCHASE_PRICE.equals(code) || PriceSensitive.PURCHASE.equals(code)) {
            return permissionService.hasPermission(user, "procurement:purchase_price:view");
        }
        if (PriceSensitive.FINANCE.equals(code)) {
            return permissionService.hasConfiguredPermission(user, code, FINANCE_FALLBACK_ROLES);
        }
        if (PriceSensitive.SALES.equals(code)) {
            return permissionService.hasConfiguredPermission(user, code, java.util.Set.of());
        }
        return permissionService.hasPermission(user, code);
    }

    public boolean canView(User user, String spec) {
        if (user == null || spec == null || spec.isBlank()) {
            return false;
        }
        // Preserve the existing finance-approval exception, including its procurement branch.
        if (PriceSensitive.PURCHASE_OR_FINANCE.equals(spec)) {
            try {
                if (permissionService.hasConfiguredPermission(user, "procurement:read", PROCUREMENT_FALLBACK_ROLES)) return true;
            } catch (Exception e) {
                log.warn("PriceVisibility: approval permission check failed userId={}, masking", user.getId());
            }
            return canView(user, PriceSensitive.FINANCE);
        }
        for (String code : spec.split("\\|")) {
            String trimmed = code.trim();
            if (trimmed.isEmpty()) continue;
            try {
                if (check(user, trimmed)) {
                    return true;
                }
            } catch (Exception e) {
                log.warn("PriceVisibility: permission check failed userId={} code={}, masking: {}",
                        user.getId(), trimmed, e.getMessage());
            }
        }
        return false;
    }

    /**
     * Rule 2b of {@link PriceFieldResponseAdvice}: finance column amounts (cost / labour / revenue …) need
     * {@code finance:read_write}. One definition for the response mask and for callers that must flag the same
     * amounts as hidden (B692 cost structure). Check failures propagate; callers fail closed.
     */
    public boolean canViewFinanceColumns(User user) {
        return financeColumnsVisible(permissionService, user);
    }

    /** The rule itself, for the response mask which asks its own permission service. */
    static boolean financeColumnsVisible(PermissionService permissions, User user) {
        return user != null && permissions.hasPermission(user, PriceFieldResponseAdvice.FINANCE_READ_PERMISSION);
    }

    /** Same finance module gate used by @RequirePermission on finance reports. */
    public boolean canReadFinanceReport(User user) {
        if (user == null) return false;
        try {
            return permissionService.hasPermission(user, "finance:read")
                    || permissionService.hasPermission(user, "finance:read_write");
        } catch (RuntimeException denied) {
            return false;
        }
    }

    /** 采购价 / 采购金额使用独立可配置的采购价格权限。 */
    public boolean canViewPurchasePrices(User user) {
        return canView(user, PriceSensitive.PURCHASE);
    }

    /**
     * AR/AP amounts on finance ledger / report outlets (incl. AI read tools): the strict branch only.
     * The counterparty master-data grant stays reachable solely through {@link ArApAmountAccess}.
     */
    public boolean canViewFinanceArApAmounts(User user) {
        return canViewArApAmounts(user, false);
    }

    /** Additional amount grant for operating reports, after the ledger read and tenant checks. */
    boolean hasReportAmountGrant(User user) {
        try {
            return canViewFinanceColumns(user)
                    || permissionService.hasPermission(user, PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION);
        } catch (RuntimeException failure) {
            log.warn("AR/AP report amount permission unavailable, masking", failure);
            return false;
        }
    }

    /**
     * Shared AR/AP amount permission. The counterparty grant is limited to master-data
     * balance views. Finance ledgers and reports still require current finance read access.
     */
    boolean canViewArApAmounts(User user, boolean counterpartyView) {
        if (user == null) return false;
        try {
            return counterpartyView
                    ? permissionService.hasFreshFinanceRead(user) || permissionService.hasPermission(user, PermissionService.AR_AP_AMOUNT_VIEW_PERMISSION)
                    : permissionService.hasFreshFinanceRead(user);
        } catch (RuntimeException error) {
            log.warn("PriceVisibility: AR/AP finance access check failed for userId={}, masking", user.getId(), error);
            return false;
        }
    }
}
