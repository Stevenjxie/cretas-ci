package com.cretas.aims.service.impl;

import com.cretas.aims.dto.WhitelistDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.Whitelist;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.WhitelistRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** An invitation nobody can accept must not be created as if it would work. */
class ClosedRegistrationInvitationContractTest {

    private final WhitelistRepository invitations = mock(WhitelistRepository.class);
    private final UserRepository users = mock(UserRepository.class);

    @Test
    void closedRegistrationCreatesNoInvitationAndSaysWhatToDo() {
        assertThatThrownBy(() -> service(false).batchAdd("F001", 77L, request()))
                .isInstanceOf(BusinessException.class)
                .hasMessageContaining("员工档案直接创建账号")
                .satisfies(error -> assertThat(((BusinessException) error).getCode()).isEqualTo(409));
        verify(invitations, never()).save(any(Whitelist.class));
    }

    @Test
    void openRegistrationStillCreatesTheInvitation() {
        var user = new User();
        user.setFactoryId("F001");
        user.setRoleCode("hr_admin");
        user.setIsActive(true);
        when(users.findByIdAndFactoryId(77L, "F001")).thenReturn(Optional.of(user));
        // The role ceiling reads the persisted role through the scalar authorization projection.
        when(users.findAuthorizationState(77L, "F001"))
                .thenReturn(Optional.of(new com.cretas.aims.repository.UserAuthorizationState("hr_admin", true)));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 77L, "F001", "hr_admin");
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertThat(service(true).batchAdd("F001", 77L, request()).getSuccessCount()).isEqualTo(1);
        }
        verify(invitations).save(any(Whitelist.class));
    }

    @Test
    void statsTellThePageWhetherRegistrationIsOpen() {
        assertThat(service(false).getStats("F001").getRegistrationOpen()).isFalse();
        assertThat(service(true).getStats("F001").getRegistrationOpen()).isTrue();
    }

    private WhitelistDTO.BatchAddRequest request() {
        return WhitelistDTO.BatchAddRequest.builder()
                .entries(List.of(WhitelistDTO.WhitelistEntry.builder().phoneNumber("13800138039").name("员工").build()))
                .role("operator").build();
    }

    private WhitelistServiceImpl service(boolean registrationOpen) {
        WhitelistServiceImpl service = new WhitelistServiceImpl(invitations, users);
        ReflectionTestUtils.setField(service, "phoneRegistrationEnabled", registrationOpen);
        return service;
    }
}
