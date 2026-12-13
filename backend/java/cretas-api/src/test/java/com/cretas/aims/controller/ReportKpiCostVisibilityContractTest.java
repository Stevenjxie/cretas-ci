package com.cretas.aims.controller;

import com.cretas.aims.dto.report.KpiMetricsDTO;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.config.FactoryModuleConfigRepository;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ReportService;
import com.cretas.aims.service.impl.PermissionServiceImpl;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;

import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ReportKpiCostVisibilityContractTest {
    private PermissionService defaultPermissions() {
        var permissions = new PermissionServiceImpl();
        // Successful empty config lookups exercise the real role matrix.
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", mock(FactoryModuleConfigRepository.class));
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        return permissions;
    }

    private final KpiMetricsDTO cached = KpiMetricsDTO.builder()
            .unitCost(new BigDecimal("0.82")).materialCostRatio(BigDecimal.valueOf(60))
            .laborCostRatio(BigDecimal.valueOf(30)).overheadCostRatio(BigDecimal.TEN)
            .bomVarianceRate(new BigDecimal("12.36")).overallScore(BigDecimal.valueOf(80)).scoreGrade("B")
            .scrapLossRate(BigDecimal.ONE).avgCycleTime(BigDecimal.valueOf(2)).build();

    private ResultActions request(String role, PermissionService permissions) throws Exception {
        return request(role, permissions, true);
    }

    private ResultActions request(String role, PermissionService permissions, boolean authenticated) throws Exception {
        User user = new User();
        user.setId(7L);
        user.setFactoryId("F-A");
        user.setRoleCode(role);
        UserRepository users = mock(UserRepository.class);
        when(users.findByIdAndFactoryId(7L, "F-A")).thenReturn(Optional.of(user));
        MobileService mobile = mock(MobileService.class);
        UserDTO dto = mock(UserDTO.class);
        when(dto.getId()).thenReturn(7L);
        when(mobile.getUserFromToken("t")).thenReturn(dto);
        ReportService reports = mock(ReportService.class);
        when(reports.getKpiMetricsDTO("F-A", LocalDate.of(2026, 12, 13))).thenReturn(cached);
        var controller = new ReportController(reports, new PriceMaskResolver(mobile, users, permissions),
                null, null, null);
        var request = get("/api/mobile/F-A/reports/kpi-metrics").param("date", "2026-12-13")
                .header("Authorization", "Bearer t");
        if (authenticated) {
            request.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "F-A", role));
        }
        return MockMvcBuilders.standaloneSetup(controller).build().perform(request)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.avgCycleTime").value(2));
    }

    private void hidden(ResultActions response) throws Exception {
        for (String key : new String[]{"unitCost", "materialCostRatio", "laborCostRatio",
                "overheadCostRatio", "scrapLossRate", "bomVarianceRate", "overallScore", "scoreGrade"}) {
            response.andExpect(jsonPath("$.data." + key).value(nullValue()));
        }
        response.andExpect(jsonPath("$.data.amountsHidden").value(true));
    }

    @Test
    void viewerHiddenWithoutMutatingCachedMetricsForFinance() throws Exception {
        var permissions = defaultPermissions();
        hidden(request("viewer", permissions));
        request("finance_manager", permissions)
                .andExpect(jsonPath("$.data.unitCost").value(0.82))
                .andExpect(jsonPath("$.data.materialCostRatio").value(60))
                .andExpect(jsonPath("$.data.laborCostRatio").value(30))
                .andExpect(jsonPath("$.data.overheadCostRatio").value(10))
                .andExpect(jsonPath("$.data.scrapLossRate").value(1))
                .andExpect(jsonPath("$.data.bomVarianceRate").value(12.36))
                .andExpect(jsonPath("$.data.overallScore").value(80))
                .andExpect(jsonPath("$.data.scoreGrade").value("B"))
                .andExpect(jsonPath("$.data.amountsHidden").value(false));
    }

    @Test
    void financeCannotRestoreAnAlreadySuppressedCost() throws Exception {
        cached.setUnitCost(null);
        request("finance_manager", defaultPermissions())
                .andExpect(jsonPath("$.data.unitCost").value(nullValue()))
                .andExpect(jsonPath("$.data.amountsHidden").value(false));
    }

    @Test
    void pricePermissionAloneCannotReadCosts() throws Exception {
        hidden(request("procurement_manager", defaultPermissions()));
    }

    @Test
    void missingActorCannotUseFinanceTokenAlone() throws Exception {
        hidden(request("finance_manager", defaultPermissions(), false));
    }

    @Test
    void failedPermissionLookupHidesCosts() throws Exception {
        PermissionService permissions = mock(PermissionService.class);
        when(permissions.hasPermission(any(User.class), eq("finance:read_write")))
                .thenThrow(new IllegalStateException("permission unavailable"));
        hidden(request("finance_manager", permissions));
        verify(permissions).hasPermission(any(User.class), eq("finance:read_write"));
    }
}
