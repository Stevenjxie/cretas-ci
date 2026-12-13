package com.cretas.aims.controller;

import com.cretas.aims.dto.report.CostVarianceReportDTO;
import com.cretas.aims.dto.report.PlanCostVarianceDTO;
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
import java.util.List;
import java.util.Optional;

import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ReportCostVarianceVisibilityContractTest {
    private PermissionService defaultPermissions() {
        var permissions = new PermissionServiceImpl();
        // Successful empty config lookups exercise the real role matrix.
        ReflectionTestUtils.setField(permissions, "factoryConfigRepo", mock(FactoryModuleConfigRepository.class));
        ReflectionTestUtils.setField(permissions, "platformRepo", mock(PlatformRolePermissionRepository.class));
        return permissions;
    }

    private final CostVarianceReportDTO cached = CostVarianceReportDTO.builder()
            .totalActualCost(BigDecimal.TEN).totalBomCost(BigDecimal.TEN).comparedActualCost(BigDecimal.TEN)
            .totalVariance(BigDecimal.TEN).totalVarianceRate(BigDecimal.TEN).materialCostRatio(BigDecimal.TEN)
            .laborCostRatio(BigDecimal.TEN).overheadCostRatio(BigDecimal.TEN).priceVariance(BigDecimal.TEN)
            .usageVariance(BigDecimal.TEN).substituteVariance(BigDecimal.TEN).laborVariance(BigDecimal.TEN)
            .reworkVariance(BigDecimal.TEN).materialVariance(BigDecimal.TEN).overheadVariance(BigDecimal.TEN)
            .batchCount(3).varianceStatus("WARNING")
            .anomalyProducts(List.of(CostVarianceReportDTO.ProductCostVariance.builder()
                    .actualUnitCost(BigDecimal.TEN).build()))
            .productVariances(List.of(CostVarianceReportDTO.ProductCostVariance.builder()
                    .actualUnitCost(BigDecimal.TEN).bomUnitCost(BigDecimal.TEN).unitVariance(BigDecimal.TEN)
                    .varianceRate(BigDecimal.TEN).totalVariance(BigDecimal.TEN).materialVariance(BigDecimal.TEN)
                    .reworkVariance(BigDecimal.TEN).laborVariance(BigDecimal.TEN).overheadVariance(BigDecimal.TEN)
                    .quantity(BigDecimal.ONE).varianceReason("over").build()))
            .planVariances(List.of(PlanCostVarianceDTO.builder()
                    .standardCost(BigDecimal.TEN).actualCost(BigDecimal.TEN).semiTransferredCost(BigDecimal.TEN)
                    .totalVariance(BigDecimal.TEN).varianceRate(BigDecimal.TEN).priceVariance(BigDecimal.TEN)
                    .usageVariance(BigDecimal.TEN).substituteVariance(BigDecimal.TEN).laborVariance(BigDecimal.TEN)
                    .reworkVariance(BigDecimal.TEN)
                    .outputQuantity(BigDecimal.ONE).outputKg(BigDecimal.TEN)
                    .recoveredMaterialNote("credit 10")
                    .allocationMethods(List.of(PlanCostVarianceDTO.AllocationMethod.builder()
                            .outputs(List.of(PlanCostVarianceDTO.AllocationOutput.builder()
                                    .allocatedCost(BigDecimal.TEN).build())).build()))
                    .lines(List.of(PlanCostVarianceDTO.Line.builder().actualUnitPrice(BigDecimal.TEN).build()))
                    .build()))
            .dailyTrend(List.of(CostVarianceReportDTO.DailyCostTrend.builder()
                    .bomCost(BigDecimal.TEN).actualCost(BigDecimal.TEN).variance(BigDecimal.TEN)
                    .varianceRate(BigDecimal.TEN)
                    .batchCount(2).build()))
            .waterfallData(List.of(CostVarianceReportDTO.WaterfallItem.builder().value(BigDecimal.TEN).build()))
            .build();

    private ResultActions request(String role, PermissionService permissions) throws Exception {
        return request(role, permissions, true);
    }

    private ResultActions request(String role, PermissionService permissions, boolean authenticated) throws Exception {
        User user = new User();
        user.setId(7L);
        user.setFactoryId("F-A");
        user.setRoleCode(role);
        if ("viewer".equals(role)) {
            assertTrue(permissions.hasPermission(user, "finance:read"));
        }
        UserRepository users = mock(UserRepository.class);
        when(users.findByIdAndFactoryId(7L, "F-A")).thenReturn(Optional.of(user));
        MobileService mobile = mock(MobileService.class);
        UserDTO dto = mock(UserDTO.class);
        when(dto.getId()).thenReturn(7L);
        when(mobile.getUserFromToken("t")).thenReturn(dto);
        ReportService reports = mock(ReportService.class);
        when(reports.getCostVarianceReport("F-A", LocalDate.of(2026, 11, 13), LocalDate.of(2026, 12, 13))).thenReturn(cached);
        var controller = new ReportController(reports, new PriceMaskResolver(mobile, users, permissions),
                null, null, null);
        var request = get("/api/mobile/F-A/reports/cost-variance").param("endDate", "2026-12-13")
                .header("Authorization", "Bearer t");
        if (authenticated) {
            request.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE,
                    new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "F-A", role));
        }
        return MockMvcBuilders.standaloneSetup(controller).build().perform(request)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.batchCount").value(3));
    }

    private void checkAmounts(ResultActions response, boolean masked) throws Exception {
        String[] paths = {
                "totalActualCost", "totalBomCost", "comparedActualCost",
                "totalVariance", "totalVarianceRate", "materialCostRatio",
                "laborCostRatio", "overheadCostRatio", "priceVariance",
                "usageVariance", "substituteVariance", "laborVariance",
                "reworkVariance", "materialVariance", "overheadVariance",
                "productVariances[0].actualUnitCost", "productVariances[0].bomUnitCost", "productVariances[0].unitVariance",
                "productVariances[0].varianceRate", "productVariances[0].totalVariance", "productVariances[0].materialVariance",
                "productVariances[0].reworkVariance", "productVariances[0].laborVariance", "productVariances[0].overheadVariance",
                "planVariances[0].standardCost", "planVariances[0].actualCost", "planVariances[0].semiTransferredCost",
                "planVariances[0].totalVariance", "planVariances[0].varianceRate", "planVariances[0].priceVariance",
                "planVariances[0].usageVariance", "planVariances[0].substituteVariance", "planVariances[0].laborVariance",
                "planVariances[0].reworkVariance",
                "dailyTrend[0].bomCost", "dailyTrend[0].actualCost", "dailyTrend[0].variance",
                "dailyTrend[0].varianceRate",
        };
        for (String path : paths) {
            var amount = jsonPath("$.data." + path);
            response.andExpect(masked ? amount.value(nullValue()) : amount.value(10));
        }
        response.andExpect(jsonPath("$.data.productVariances[0].quantity").value(1))
                .andExpect(jsonPath("$.data.planVariances[0].outputQuantity").value(1))
                .andExpect(jsonPath("$.data.planVariances[0].outputKg").value(10))
                .andExpect(jsonPath("$.data.dailyTrend[0].batchCount").value(2))
                .andExpect(jsonPath("$.data.amountsHidden").value(masked));
    }

    private void hidden(ResultActions response) throws Exception {
        checkAmounts(response, true);
        response.andExpect(jsonPath("$.data.varianceStatus").value(nullValue()))
                .andExpect(jsonPath("$.data.productVariances[0].varianceReason").value(nullValue()))
                .andExpect(jsonPath("$.data.waterfallData").value(nullValue()))
                .andExpect(jsonPath("$.data.anomalyProducts").value(nullValue()))
                .andExpect(jsonPath("$.data.planVariances[0].recoveredMaterialNote").value(nullValue()))
                .andExpect(jsonPath("$.data.planVariances[0].allocationMethods").isEmpty())
                .andExpect(jsonPath("$.data.planVariances[0].lines").isEmpty())
                .andExpect(jsonPath("$.data.planVariances[0].priceMasked").value(true));
    }

    @Test
    void viewerHiddenWithoutMutatingCachedReportForFinance() throws Exception {
        var permissions = defaultPermissions();
        hidden(request("viewer", permissions));
        checkAmounts(request("finance_manager", permissions)
                .andExpect(jsonPath("$.data.anomalyProducts[0].actualUnitCost").value(10))
                .andExpect(jsonPath("$.data.planVariances[0].recoveredMaterialNote").value("credit 10"))
                .andExpect(jsonPath("$.data.planVariances[0].allocationMethods[0].outputs[0].allocatedCost").value(10))
                .andExpect(jsonPath("$.data.planVariances[0].lines[0].actualUnitPrice").value(10))
                .andExpect(jsonPath("$.data.waterfallData[0].value").value(10)), false);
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
