package com.cretas.aims.service.workflow;

import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SEC-APPROVAL-NODE-1201 R3: 审批权只认单据所在工厂的账号。
 * 别厂有个同编号、有审批权的账号, 不能让本厂这次审批「借」到它的权限。
 */
class ApprovalAuthorityTenantScopeTest {

    private static final Long SAME_ID = 900L;

    private static User financeManagerOf(String factoryId) {
        User user = new User();
        user.setId(SAME_ID);
        user.setFactoryId(factoryId);
        user.setRoleCode("finance_manager");
        user.setIsActive(true);
        return user;
    }

    private final UserRepository users = mock(UserRepository.class);
    private final PermissionService permissions = mock(PermissionService.class);
    private final ApprovalAuthority authority = new ApprovalAuthority(permissions, users);

    {
        // 编号 900 只在 F002 是有盘点审批权的财务经理; 按编号全表查一定查得到他
        User otherFactoryUser = financeManagerOf("F002");
        when(users.findById(SAME_ID)).thenReturn(Optional.of(otherFactoryUser));
        when(users.findByIdAndFactoryId(SAME_ID, "F002")).thenReturn(Optional.of(otherFactoryUser));
        when(users.findByIdAndFactoryId(SAME_ID, "F001")).thenReturn(Optional.empty());
        when(permissions.hasPermission(any(User.class), anyString())).thenReturn(true);
    }

    @Test
    void sameIdUserOfAnotherFactoryDoesNotGrantApproval() {
        boolean granted = authority.canApprove("F001", SAME_ID, PermissionServiceImpl.APPROVAL_STOCKTAKE);
        System.out.println("R3-OBSERVE F001 canApprove(900)=" + granted);
        assertThat(granted).as("F001 的单据不能借 F002 账号 900 的审批权").isFalse();
    }

    @Test
    void sameFactoryUserStillApproves() {
        assertThat(authority.canApprove("F002", SAME_ID, PermissionServiceImpl.APPROVAL_STOCKTAKE)).isTrue();
    }

    @Test
    void missingFactoryFailsClosed() {
        assertThat(authority.canApprove(null, SAME_ID, PermissionServiceImpl.APPROVAL_STOCKTAKE)).isFalse();
        assertThat(authority.canApprove(" ", SAME_ID, PermissionServiceImpl.APPROVAL_STOCKTAKE)).isFalse();
    }
}
