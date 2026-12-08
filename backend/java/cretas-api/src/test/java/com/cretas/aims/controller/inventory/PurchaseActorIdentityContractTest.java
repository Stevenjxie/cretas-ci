package com.cretas.aims.controller.inventory;

import com.cretas.aims.entity.User;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.*;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.*;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PurchaseActorIdentityContractTest {
    @Test void comparisonAndPdfUseOnlyTheTypedFactoryUser() {
        var users = mock(UserRepository.class); var permissions = mock(PermissionService.class);
        var service = mock(PurchaseService.class); var pdf = mock(PurchaseOrderPdfService.class);
        var mobile = mock(MobileService.class); var dto = new UserDTO(); dto.setId(42L);
        when(mobile.getUserFromToken(anyString())).thenReturn(dto);
        var order = mock(PurchaseOrder.class); when(service.getPurchaseOrderById(anyString(), anyString())).thenReturn(order);
        when(pdf.generatePurchaseOrderPdf(anyString(), anyString(), anyBoolean(), anyBoolean())).thenReturn(new byte[]{1});
        var controller = new PurchaseController(service, pdf, mobile, permissions, users,
                mock(WarehouseResolver.class), mock(FactoryWarehouseRepository.class));
        var granted = mock(User.class); var denied = mock(User.class);
        when(users.findById(42L)).thenReturn(Optional.of(granted));
        when(users.findByIdAndFactoryId(42L, "OWN")).thenReturn(Optional.of(granted));
        when(users.findByIdAndFactoryId(42L, "DENIED")).thenReturn(Optional.of(denied));
        when(permissions.hasConfiguredPermission(eq(granted), anyString(), anySet())).thenReturn(true);
        when(permissions.hasPermission(granted, "procurement:purchase_price:view")).thenReturn(true);
        var request = new MockHttpServletRequest(); request.setAttribute("userId", 42L);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            for (var actor : new AuthenticatedActor[]{
                    new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 42L, "OWN", "platform_admin"),
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "OTHER", "user"),
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "DENIED", "user")}) {
                request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
                assertThrows(RuntimeException.class, () -> controller.getOrderPriceComparison("OWN", "po", request));
                controller.downloadOrderPdf("OWN", "po", false, "Bearer token");
            }
            verify(pdf, times(3)).generatePurchaseOrderPdf("OWN", "po", true, false);
            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "OWN", "user"));
            assertNotNull(controller.getOrderPriceComparison("OWN", "po", request));
            controller.downloadOrderPdf("OWN", "po", false, "Bearer token");
            verify(pdf).generatePurchaseOrderPdf("OWN", "po", false, false);
        } finally { RequestContextHolder.resetRequestAttributes(); }
    }
}
