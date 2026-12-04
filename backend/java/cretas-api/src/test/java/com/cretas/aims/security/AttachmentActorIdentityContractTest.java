package com.cretas.aims.security;

import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AttachmentActorIdentityContractTest {
    @Test
    void resolvesOnlyTheTypedFactoryActor() {
        UserRepository users = mock(UserRepository.class);
        AttachmentPermissionResolver resolver = new AttachmentPermissionResolver(mock(PermissionService.class), users);
        User user = new User();
        user.setId(42L);
        user.setFactoryId("F006");
        when(users.findById(42L)).thenReturn(Optional.of(user));
        when(users.findByIdAndFactoryId(42L, "F006")).thenReturn(Optional.of(user));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("userId", 42L);
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 42L, "PLATFORM", "platform_admin"));
        assertNull(resolver.resolveCurrentUser(request));
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F999", null));
        assertNull(resolver.resolveCurrentUser(request));
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 42L, "F006", null));
        assertSame(user, resolver.resolveCurrentUser(request));
        verify(users, never()).findById(42L);
    }
}
