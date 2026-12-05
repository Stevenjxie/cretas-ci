package com.cretas.aims.controller.inventory;

import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.inventory.InventoryLedgerService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;
import org.springframework.web.context.request.*;
import java.time.LocalDate;
import java.util.Optional;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InventoryLedgerActorPriceContractTest {
    @Test void exportAmountsUseOnlyAuthenticatedFactoryUser() throws Exception {
        var service = mock(InventoryLedgerService.class); var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class); var granted = mock(User.class); var denied = mock(User.class);
        when(users.findById(42L)).thenReturn(Optional.of(granted));
        when(users.findByIdAndFactoryId(42L, "OWN")).thenReturn(Optional.of(granted));
        when(users.findByIdAndFactoryId(42L, "DENIED")).thenReturn(Optional.of(denied));
        when(permissions.hasPermission(eq(granted), anyString())).thenReturn(true);
        when(service.exportInventoryLedger(anyString(), any(), any(), any(), anyBoolean(), any())).thenReturn("ledger.xlsx");
        var controller = new InventoryLedgerController(service, permissions, users);
        var request = new MockHttpServletRequest(); request.setAttribute("userId", 42L);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        var date = LocalDate.of(2026, 1, 1);
        try {
            for (var actor : new AuthenticatedActor[]{
                    new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 42L, "OWN", "platform_admin"),
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "OTHER", "user"),
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "DENIED", "user")}) {
                request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
                controller.exportLedger("OWN", date, date, null, request, new MockHttpServletResponse());
            }
            verify(service, times(3)).exportInventoryLedger(eq("OWN"), eq(date), eq(date), isNull(), eq(false), any());
            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "OWN", "user"));
            controller.exportLedger("OWN", date, date, null, request, new MockHttpServletResponse());
            verify(service).exportInventoryLedger(eq("OWN"), eq(date), eq(date), isNull(), eq(true), any());
        } finally { RequestContextHolder.resetRequestAttributes(); }
    }
}
