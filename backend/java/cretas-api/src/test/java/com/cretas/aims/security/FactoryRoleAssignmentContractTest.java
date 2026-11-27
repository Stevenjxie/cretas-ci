package com.cretas.aims.security;

import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FactoryRoleAssignmentContractTest {
    @Test
    void ordinaryRolesAreBoundedByTheCallersLevel() {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "TEST", "workshop_supervisor");
        FactoryRoleAssignment.require(actor, "TEST", FactoryUserRole.team_leader);
        FactoryRoleAssignment.require(actor, "TEST", FactoryUserRole.workshop_supervisor);
        assertThatThrownBy(() -> FactoryRoleAssignment.require(actor, "TEST", FactoryUserRole.hr_admin))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
    }

    @Test
    void requiresAnAuthenticatedIdentityInTheTargetFactory() {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "OTHER", "hr_admin");
        var mismatchedPlatformRole = new AuthenticatedActor(
                AuthenticatedActorType.FACTORY_USER, 1L, "TEST", "platform_admin");
        assertThatThrownBy(() -> FactoryRoleAssignment.require(actor, "TEST", FactoryUserRole.operator))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> FactoryRoleAssignment.require(null, "TEST", FactoryUserRole.operator))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> FactoryRoleAssignment.require(mismatchedPlatformRole, "TEST", FactoryUserRole.operator))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void usesThePersistedRoleAfterDemotion() {
        var users = mock(UserRepository.class);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "TEST", "factory_super_admin");
        var account = new User();
        account.setFactoryId("TEST");
        account.setRoleCode("hr_admin");
        account.setIsActive(true);
        when(users.findByIdAndFactoryId(1L, "TEST")).thenReturn(Optional.of(account));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            FactoryRoleAssignment.requireCurrent(users, "TEST", FactoryUserRole.operator);
            assertThatThrownBy(() -> FactoryRoleAssignment.requireCurrent(users, "TEST", FactoryUserRole.factory_super_admin))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
        }
    }
}
