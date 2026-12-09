package com.cretas.aims.security;

import com.cretas.aims.entity.User;
import com.cretas.aims.service.PermissionService;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AI 读工具 / 财务报表出口用的 AR/AP 金额判定只走严格分支:
 * 只有往来单位金额授权、没有当前财务读的账号, 在这里看不到金额 (往来单位主数据页才放开)。
 */
class PriceVisibilityFinanceArApTest {

    private final PermissionService permissions = mock(PermissionService.class);
    private final PriceVisibility visibility = new PriceVisibility(permissions);
    private final User user = new User();

    @Test
    void counterpartyGrantAloneDoesNotOpenFinanceOutlets() {
        when(permissions.hasPermission(any(User.class), anyString())).thenReturn(true);
        when(permissions.hasFreshFinanceRead(user)).thenReturn(false);

        assertThat(visibility.canViewArApAmounts(user, true)).isTrue();
        assertThat(visibility.canViewFinanceArApAmounts(user)).isFalse();
    }

    @Test
    void freshFinanceReadStillSeesAmountsOnFinanceOutlets() {
        when(permissions.hasPermission(any(User.class), anyString())).thenReturn(true);
        when(permissions.hasFreshFinanceRead(user)).thenReturn(true);

        assertThat(visibility.canViewFinanceArApAmounts(user)).isTrue();
    }

    @Test
    void financeReadDoesNotRequirePurchasePriceButDoesNotGrantCounterpartyAmounts() {
        when(permissions.hasPermission(any(User.class), anyString())).thenReturn(false);
        when(permissions.hasFreshFinanceRead(user)).thenReturn(true);

        assertThat(visibility.canViewFinanceArApAmounts(user)).isTrue();
        assertThat(visibility.canViewArApAmounts(user, true)).isFalse();
    }
}
