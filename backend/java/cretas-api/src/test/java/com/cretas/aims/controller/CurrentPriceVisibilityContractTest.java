package com.cretas.aims.controller;

import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CurrentPriceVisibilityContractTest {
    @Test void returnsTheSameConfiguredPricePermissionUsedByJsonMasking() {
        var users = mock(UserRepository.class);
        var permissions = mock(PermissionService.class);
        var user = new User();
        user.setFactoryId("F1");
        user.setIsActive(true);
        user.setRoleCode("finance_manager");
        when(users.findById(1L)).thenReturn(Optional.of(user));
        var request = new MockHttpServletRequest();
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "F1", "finance_manager"));
        var controller = new CurrentPermissionsController(users, permissions);
        when(permissions.hasPermission(user, "procurement:price:view")).thenReturn(true, false);
        assertThat(controller.priceVisibility("F1", request, new MockHttpServletResponse()).getData()).isTrue();
        assertThat(controller.priceVisibility("F1", request, new MockHttpServletResponse()).getData()).isFalse();
        assertThatThrownBy(() -> controller.priceVisibility("F2", request, new MockHttpServletResponse()))
                .isInstanceOf(com.cretas.aims.exception.BusinessException.class);
    }
}
