package com.cretas.aims.controller;

import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.*;
import com.cretas.aims.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.*;
import java.util.Optional;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MaterialPackagingActorIdentityContractTest {
    @Test void supplierPriceUsesOnlyAuthenticatedFactoryUser() {
        var service = mock(MaterialPackagingHierarchyService.class); var users = mock(UserRepository.class);
        var visibility = mock(PriceVisibility.class); var granted = mock(User.class); var denied = mock(User.class);
        var controller = new MaterialPackagingHierarchyController(service, mock(MobileService.class));
        ReflectionTestUtils.setField(controller, "userRepository", users);
        ReflectionTestUtils.setField(controller, "priceVisibility", visibility);
        when(users.findById(42L)).thenReturn(Optional.of(granted));
        when(users.findByIdAndFactoryId(42L, "OWN")).thenReturn(Optional.of(granted));
        when(users.findByIdAndFactoryId(42L, "DENIED")).thenReturn(Optional.of(denied));
        when(visibility.canView(eq(granted), anyString())).thenReturn(true);
        var request = new MockHttpServletRequest(); request.setAttribute("userId", 42L);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            for (var actor : new AuthenticatedActor[]{
                    new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 42L, "OWN", "platform_admin"),
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "OTHER", "user"),
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "DENIED", "user")}) {
                request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE, actor);
                controller.getByMaterial("OWN", "mat", "supplier", request);
            }
            verify(service, times(3)).getByMaterialTypeId("OWN", "mat", null);
            request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "OWN", "user"));
            controller.getByMaterial("OWN", "mat", "supplier", request);
            verify(service).getByMaterialTypeId("OWN", "mat", "supplier");
        } finally { RequestContextHolder.resetRequestAttributes(); }
    }
}
