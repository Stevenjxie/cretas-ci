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
        assertThatThrownBy(() -> FactoryRoleAssignment.require(actor, "TEST", FactoryUserRole.workshop_supervisor))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
        assertThatThrownBy(() -> FactoryRoleAssignment.require(actor, "TEST", FactoryUserRole.hr_admin))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
    }

    @Test
    void managementRequiresTargetRankCheck() {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "TEST", "workshop_supervisor");
        var target = new User();
        target.setId(2L);
        target.setFactoryId("TEST");
        target.setRoleCode("team_leader");
        FactoryRoleAssignment.requireManage(actor, target);

        target.setRoleCode("hr_admin");
        assertThatThrownBy(() -> FactoryRoleAssignment.requireManage(actor, target))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo("FACTORY_USER_MANAGEMENT_FORBIDDEN"));
    }

    @Test
    void managementRejectsSameRankInEitherRoleField() {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "TEST", "hr_admin");
        var target = new User();
        target.setId(2L);
        target.setFactoryId("TEST");
        assertThat(FactoryUserRole.permission_admin.getLevel()).isEqualTo(FactoryUserRole.hr_admin.getLevel());

        target.setRoleCode("permission_admin");
        assertThatThrownBy(() -> FactoryRoleAssignment.requireManage(actor, target))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo("FACTORY_USER_MANAGEMENT_FORBIDDEN"));

        target.setRoleCode("operator");
        target.setPosition("permission_admin");
        assertThatThrownBy(() -> FactoryRoleAssignment.requireManage(actor, target))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo("FACTORY_USER_MANAGEMENT_FORBIDDEN"));
    }

    @Test
    void legacyFactoryManagerCanManageOrdinaryUsersWithoutGainingRoleAssignmentAuthority() {
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "TEST", "factory_admin");
        var target = new User();
        target.setFactoryId("TEST");
        target.setRoleCode("operator");
        FactoryRoleAssignment.requireManage(actor, target);
        assertThatThrownBy(() -> FactoryRoleAssignment.require(actor, "TEST", FactoryUserRole.operator))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(403));
        target.setRoleCode("factory_super_admin");
        assertThatThrownBy(() -> FactoryRoleAssignment.requireManage(actor, target))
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
