package com.cretas.aims.controller.finance;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.inventory.InventoryLedgerSnapshotService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.method.HandlerMethod;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Gate of POST .../accounting-periods/{periodId}/regenerate-inventory-snapshots:
 * the same three conditions as repair (finance:read_write, path factory = authenticated
 * factory, role = factory_super_admin), each with its own negative case.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AccountingPeriodControllerInventorySnapshotRegenerateContractTest {

    @Mock AccountingPeriodService periodService;
    @Mock InventoryLedgerSnapshotService snapshotService;
    @Mock HttpServletRequest request;

    private AccountingPeriodController controller;

    @BeforeEach
    void setUp() {
        controller = new AccountingPeriodController(periodService, snapshotService);
        when(request.getAttribute("factoryId")).thenReturn("F006");
        when(request.getAttribute("userId")).thenReturn("1309");
        when(request.getAttribute("role")).thenReturn("factory_super_admin");
    }

    @Test
    void superAdminOfThePathFactoryRegeneratesAndIsRecordedAsTheOperator() {
        var receipt = new InventoryLedgerSnapshotService.RegenerateResult(
                "period-1", "2026-06", 234, 234, 51,
                InventoryLedgerSnapshotService.OPENING_LEDGER_NO_SNAPSHOT);
        when(snapshotService.regenerateInventorySnapshots("F006", "period-1", 1309L)).thenReturn(receipt);

        var response = controller.regenerateInventorySnapshots("F006", "period-1", request);

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().getSuccess()).isTrue();
        assertThat(response.getBody().getData()).isEqualTo(receipt);
        verify(snapshotService).regenerateInventorySnapshots("F006", "period-1", 1309L);
    }

    @Test
    void aCallerAuthenticatedForAnotherFactoryIsRefusedBeforeTheService() {
        when(request.getAttribute("factoryId")).thenReturn("F007");

        assertForbidden();
        verifyNoInteractions(snapshotService);
    }

    @Test
    void anyRoleOtherThanFactorySuperAdminIsRefusedBeforeTheService() {
        for (String role : new String[]{"finance_manager", "factory_admin", "platform_admin", "cashier"}) {
            when(request.getAttribute("role")).thenReturn(role);
            assertForbidden();
        }
        verifyNoInteractions(snapshotService);
    }

    @Test
    void aMissingOrNonPositiveIdentityIsRefusedBeforeTheService() {
        when(request.getAttribute("userId")).thenReturn("0");
        assertForbidden();
        when(request.getAttribute("userId")).thenReturn("not-a-number");
        assertForbidden();
        when(request.getAttribute("userId")).thenReturn(null);
        assertThatThrownBy(() -> controller.regenerateInventorySnapshots("F006", "period-1", request))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getCode()).isEqualTo(401);
        verifyNoInteractions(snapshotService);
    }

    @Test
    void theRouteIsThePostUnderThePeriodAndCarriesTheFinanceWritePermission() throws Exception {
        var method = AccountingPeriodController.class.getMethod(
                "regenerateInventorySnapshots", String.class, String.class, HttpServletRequest.class);
        assertThat(method.getAnnotation(PostMapping.class).value())
                .containsExactly("/{periodId}/regenerate-inventory-snapshots");
        assertThat(method.getAnnotation(com.cretas.aims.annotation.RequirePermission.class).value())
                .containsExactly("finance:read_write");
    }

    /** The real PermissionInterceptor decides on the real handler method, with and without the permission. */
    @Test
    void withoutFinanceReadWriteTheRealPermissionInterceptorStopsTheRequest() throws Exception {
        PermissionService permissions = org.mockito.Mockito.mock(PermissionService.class);
        UserRepository users = org.mockito.Mockito.mock(UserRepository.class);
        User user = new User();
        user.setId(1309L);
        user.setFactoryId("F006");
        when(users.findById(1309L)).thenReturn(Optional.of(user));
        var interceptor = new PermissionInterceptor(permissions, users, new ObjectMapper());
        var handler = new HandlerMethod(controller, AccountingPeriodController.class.getMethod(
                "regenerateInventorySnapshots", String.class, String.class, HttpServletRequest.class));

        when(permissions.hasAnyPermission(any(User.class), any(String[].class))).thenReturn(false);
        MockHttpServletResponse denied = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(authenticatedRequest(), denied, handler)).isFalse();
        assertThat(denied.getStatus()).isEqualTo(403);
        ArgumentCaptor<String[]> asked = ArgumentCaptor.forClass(String[].class);
        verify(permissions).hasAnyPermission(any(User.class), asked.capture());
        assertThat(asked.getValue()).containsExactly("finance:read_write");

        // Positive control: the same request passes once the permission is held,
        // so the refusal above came from the permission and not from the setup.
        when(permissions.hasAnyPermission(any(User.class), any(String[].class))).thenReturn(true);
        MockHttpServletResponse allowed = new MockHttpServletResponse();
        assertThat(interceptor.preHandle(authenticatedRequest(), allowed, handler)).isTrue();
        assertThat(allowed.getStatus()).isEqualTo(200);
        verifyNoInteractions(snapshotService);
    }

    private static MockHttpServletRequest authenticatedRequest() {
        MockHttpServletRequest http = new MockHttpServletRequest("POST",
                "/api/mobile/F006/finance/accounting-periods/period-1/regenerate-inventory-snapshots");
        http.setAttribute("userId", 1309L);
        http.setAttribute("factoryId", "F006");
        http.setAttribute("role", "factory_super_admin");
        return http;
    }

    private void assertForbidden() {
        assertThatThrownBy(() -> controller.regenerateInventorySnapshots("F006", "period-1", request))
                .isInstanceOf(BusinessException.class)
                .extracting(error -> ((BusinessException) error).getCode()).isEqualTo(403);
    }
}
