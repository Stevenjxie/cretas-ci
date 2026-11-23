package com.cretas.aims.service.impl;

import com.cretas.aims.dto.WhitelistDTO;
import com.cretas.aims.entity.Whitelist;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.WhitelistRepository;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** An invitation nobody can accept must not be created as if it would work. */
class ClosedRegistrationInvitationContractTest {

    private final WhitelistRepository invitations = mock(WhitelistRepository.class);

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
        assertThat(service(true).batchAdd("F001", 77L, request()).getSuccessCount()).isEqualTo(1);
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
        WhitelistServiceImpl service = new WhitelistServiceImpl(invitations, mock(UserRepository.class));
        ReflectionTestUtils.setField(service, "phoneRegistrationEnabled", registrationOpen);
        return service;
    }
}
