package com.cretas.aims.controller.finance;

import com.cretas.aims.config.PermissionInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.InventorySnapshotSkipQuery;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import com.cretas.aims.service.inventory.InventoryLedgerSnapshotService;
import com.cretas.aims.testutil.PermissionRepositoryFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AccountingPeriodSkipsContractTest {
    @ParameterizedTest
    @CsvSource({"procurement_manager,F1,200", "cashier,F1,200", "finance_manager,F1,200",
            "operator,F1,403", "finance_manager,F2,403"})
    void periodReadAccess(String role, String pathFactory, int expected) throws Exception {
        var users = mock(UserRepository.class);
        var actor = new User();
        actor.setId(42L);
        actor.setFactoryId("F1");
        actor.setRoleCode(role);
        actor.setIsActive(true);
        when(users.findById(42L)).thenReturn(Optional.of(actor));
        var policy = new PermissionServiceImpl();
        var platform = mock(PlatformRolePermissionRepository.class);
        var factory = mock(FactoryModuleConfigRepository.class);
        PermissionRepositoryFixtures.successfulEmpty(platform, factory);
        ReflectionTestUtils.setField(policy, "platformRepo", platform);
        ReflectionTestUtils.setField(policy, "factoryConfigRepo", factory);
        // V20261011_01 seeds cashier at L1. Other roles exercise the fallback matrix.
        var grant = new PlatformRolePermission();
        grant.setRoleCode("cashier");
        grant.setModuleCode("finance");
        grant.setPermissionLevel("rw");
        when(platform.findByRoleCodeAndModuleCodeAndDeletedAtIsNull("cashier", "finance"))
                .thenReturn(Optional.of(grant));

        var controller = new AccountingPeriodController(mock(AccountingPeriodService.class),
                mock(InventoryLedgerSnapshotService.class));
        var query = mock(InventorySnapshotSkipQuery.class);
        ReflectionTestUtils.setField(controller, "skipQuery", query);
        when(query.list("F1")).thenReturn(List.of(new InventorySnapshotSkipQuery.Skip("P", "M", "UNKNOWN")));
        var mvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new PermissionInterceptor(policy, users, new ObjectMapper())).build();
        var result = mvc.perform(get("/api/mobile/{factoryId}/finance/accounting-periods/inventory-snapshot-skips",
                        pathFactory).requestAttr("userId", 42L).requestAttr("factoryId", "F1"))
                .andExpect(status().is(expected));
        if (expected == 403) {
            verifyNoInteractions(query);
        } else {
            verify(query).list("F1");
            result.andExpect(jsonPath("$.success").value(true))
                    .andExpect(jsonPath("$.data[0]", org.hamcrest.Matchers.aMapWithSize(3)))
                    .andExpect(jsonPath("$.data[0].periodId").value("P"))
                    .andExpect(jsonPath("$.data[0].materialId").value("M"))
                    .andExpect(jsonPath("$.data[0].reason").value("UNKNOWN"));
        }
    }
}
