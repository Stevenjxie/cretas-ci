package com.cretas.aims.service.finance;

import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import org.junit.jupiter.api.Test;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class StatementPricePermissionContractTest {
    @Test void financialReportAmountIsIndependentOfPurchasePricePermission() {
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var user = new User();
        user.setId(1L);
        user.setFactoryId("F1");
        user.setIsActive(true);
        // SEC-R49-RETURN-1205: with an authenticated actor the lookup is tenant-scoped.
        when(users.findByIdAndFactoryId(1L, "F1")).thenReturn(Optional.of(user));
        when(permissions.hasPermission(user, "finance:read")).thenReturn(true);
        when(permissions.hasPermission(user, PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION)).thenReturn(true);
        when(permissions.hasPermission(user, "procurement:price:view")).thenReturn(true, false);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "F1", "finance_manager");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var access = new StatementAmountAccess(permissions, users);
            assertThat(access.canView("F1", 1L)).isTrue();
            assertThat(access.canView("F1", 1L)).isTrue();
            when(permissions.hasPermission(user, PermissionService.STATEMENT_AMOUNT_VIEW_PERMISSION)).thenReturn(false);
            assertThat(access.canView("F1", 1L)).isFalse();
        }
    }
}
