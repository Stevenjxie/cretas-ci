package com.cretas.aims.controller;

import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.dto.yield.OrderCostBreakdownDTO;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.service.ProcessingService;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.dto.yield.BatchYieldDTO;
import com.cretas.aims.dto.yield.StepYieldDTO;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.production.FormalFinishedOutputScope;
import com.cretas.aims.service.yield.OrderCostBreakdownService;
import com.cretas.aims.service.yield.YieldReportService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.List;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringJUnitWebConfig(BatchCostFinanceContextContractTest.Config.class)
class BatchCostFinanceContextContractTest {
    @Configuration @EnableWebMvc
    static class Config {
        @Bean MobileService mobile() { return mock(MobileService.class); }
        @Bean UserRepository users() { return mock(UserRepository.class); }
        @Bean PermissionService permissions() { return mock(PermissionService.class); }
        @Bean PriceMaskResolver resolver(MobileService m, UserRepository u, PermissionService p) { return new PriceMaskResolver(m, u, p); }
        @Bean OrderCostBreakdownService costs() { return mock(OrderCostBreakdownService.class); }
        @Bean YieldReportService yield() { return mock(YieldReportService.class); }
        @Bean YieldReportController yieldController(YieldReportService service) { return new YieldReportController(service); }
        @Bean PriceFieldResponseAdvice priceAdvice() { return new PriceFieldResponseAdvice(); }
        @Bean ProductionBatchRepository batches() { return mock(ProductionBatchRepository.class); }
        @Bean ProcessingService processing() { return mock(ProcessingService.class); }
        @Bean ProcessingController processingController(ProcessingService p, MobileService m) {
            return new ProcessingController(p, m, mock(com.cretas.aims.service.AIEnterpriseService.class),
                mock(com.cretas.aims.service.ProcessingStageRecordService.class), mock(com.cretas.aims.service.QualityDispositionRuleService.class),
                mock(com.cretas.aims.service.SpecialApprovalService.class), mock(com.cretas.aims.repository.QualityInspectionRepository.class),
                mock(com.cretas.aims.service.wip.WipInventoryService.class));
        }
        @Bean ProductionBatchCostController controller(YieldReportService y, OrderCostBreakdownService c,
                PriceMaskResolver r, ProductionBatchRepository b) { return new ProductionBatchCostController(y, c, r, b); }
    }
    @Autowired WebApplicationContext context;
    @MockBean FormalFinishedOutputScope scope;
    @MockBean com.cretas.aims.service.quality.QualityDefectItemService defectItems;
    @MockBean com.cretas.aims.service.OssEvidencePreview evidencePreview;
    @Autowired MobileService mobile;
    @Autowired UserRepository users;
    @Autowired PermissionService permissions;
    @Autowired OrderCostBreakdownService costs;
    @Autowired YieldReportService yieldService;
    @Autowired ProcessingService processing;

    private ProductionBatch pricedBatch() {
        var b = new ProductionBatch(); b.setBatchNumber("B1");
        b.setMaterialCost(BigDecimal.TEN); b.setLaborCost(BigDecimal.TEN); b.setEquipmentCost(BigDecimal.TEN);
        b.setOtherCost(BigDecimal.TEN); b.setTotalCost(BigDecimal.TEN); b.setUnitCost(BigDecimal.TEN);
        return b;
    }

    @Test void entityCostsAreMaskedOnListAndDetailUsingRealAdvice() throws Exception {
        var user = new User(); user.setId(9L); user.setFactoryId("F006");
        when(users.findByIdAndFactoryId(9L, "F006")).thenReturn(Optional.of(user));
        when(permissions.hasPermission(user, "procurement:price:view")).thenReturn(true);
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 9L, "F006", "production_manager");
        when(processing.getBatchDetail("F006", "15")).thenAnswer(i -> pricedBatch());
        when(processing.getBatches(eq("F006"), isNull(), isNull(), isNull(), any()))
                .thenAnswer(i -> PageResponse.of(List.of(pricedBatch()), 1, 20, 1L));
        var mvc = MockMvcBuilders.webAppContextSetup(context).build();
        for (boolean finance : List.of(false, true)) {
            when(permissions.hasPermission(user, "finance:read_write")).thenReturn(finance);
            for (String path : List.of("/batches", "/batches/15")) {
                var result = mvc.perform(get("/api/mobile/F006/processing" + path)
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor)).andExpect(status().isOk());
                String prefix = path.equals("/batches") ? "$.data.content[0]." : "$.data.";
                result.andExpect(jsonPath(prefix + "batchNumber").value("B1"));
                for (String field : List.of("materialCost", "laborCost", "equipmentCost", "otherCost", "totalCost", "unitCost")) {
                    if (finance) result.andExpect(jsonPath(prefix + field).value(10));
                    else result.andExpect(jsonPath(prefix + field).doesNotExist());
                }
            }
        }
    }

    @Test void controllerUsesFinancePermissionForBatchAmounts() throws Exception {
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
        User user = new User(); user.setId(7L); user.setFactoryId("F006");
        UserDTO dto = mock(UserDTO.class); when(dto.getId()).thenReturn(7L);
        when(mobile.getUserFromToken("token")).thenReturn(dto);
        when(users.findByIdAndFactoryId(7L, "F006")).thenReturn(Optional.of(user));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 7L, "F006", "production_manager");
        when(permissions.hasPermission(user, "procurement:price:view")).thenReturn(true);
        when(costs.computeByBatch(eq("F006"), eq("B1"), anyBoolean())).thenAnswer(inv -> {
            boolean masked = inv.getArgument(2);
            return OrderCostBreakdownDTO.builder().priceMasked(masked)
                    .totalCost(masked ? null : BigDecimal.TEN).build();
        });
        when(permissions.hasPermission(user, "finance:read_write")).thenReturn(false);
        mvc.perform(get("/api/mobile/F006/production/batches/B1/cost-breakdown").header("Authorization", "Bearer token").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.priceMasked").value(true))
                .andExpect(jsonPath("$.data.totalCost").doesNotExist());
        when(permissions.hasPermission(user, "finance:read_write")).thenReturn(true);
        mvc.perform(get("/api/mobile/F006/production/batches/B1/cost-breakdown").header("Authorization", "Bearer token").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.priceMasked").value(false))
                .andExpect(jsonPath("$.data.totalCost").value(10));
        when(permissions.hasPermission(user, "procurement:price:view")).thenReturn(false);
        when(permissions.hasPermission(user, "finance:read_write")).thenReturn(false);
        mvc.perform(get("/api/mobile/F006/production/batches/B1/cost-breakdown").header("Authorization", "Bearer token").requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.priceMasked").value(true));
    }

    @Test void actualBreakdownMaskClearsEveryCostBucket() {
        var service = mock(OrderCostBreakdownService.class, CALLS_REAL_METHODS);
        var dto = OrderCostBreakdownDTO.builder().rawMaterialCost(BigDecimal.ONE).laborCost(BigDecimal.ONE)
                .seasoningCost(BigDecimal.ONE).packagingCost(BigDecimal.ONE).equipmentCost(BigDecimal.ONE)
                .otherCost(BigDecimal.ONE).semiFeedCost(BigDecimal.ONE).semiTransferredCost(BigDecimal.ONE)
                .totalCost(BigDecimal.ONE).perBoxCost(BigDecimal.ONE).knownCostSubtotal(BigDecimal.ONE)
                .knownPerBoxCost(BigDecimal.ONE).byproductCredit(BigDecimal.ONE).netTotalCost(BigDecimal.ONE)
                .netPerBoxCost(BigDecimal.ONE).sellablePerBoxCost(BigDecimal.ONE).build();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "maskCosts", dto);
        assertNull(dto.getRawMaterialCost()); assertNull(dto.getLaborCost()); assertNull(dto.getSeasoningCost());
        assertNull(dto.getPackagingCost()); assertNull(dto.getEquipmentCost()); assertNull(dto.getOtherCost());
        assertNull(dto.getSemiFeedCost()); assertNull(dto.getSemiTransferredCost()); assertNull(dto.getTotalCost());
        assertNull(dto.getPerBoxCost()); assertNull(dto.getKnownCostSubtotal()); assertNull(dto.getKnownPerBoxCost());
        assertNull(dto.getByproductCredit()); assertNull(dto.getNetTotalCost()); assertNull(dto.getNetPerBoxCost());
        assertNull(dto.getSellablePerBoxCost());
    }

    @Test void yieldEndpointMasksStepAmountsForPriceOnlyAndViewer() throws Exception {
        var user = new User(); user.setId(8L); user.setFactoryId("F006");
        when(users.findByIdAndFactoryId(8L, "F006")).thenReturn(Optional.of(user));
        var actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 8L, "F006", "production_manager");
        when(yieldService.getYield("F006", 15L)).thenAnswer(inv -> BatchYieldDTO.builder()
                .totalLaborCost(new BigDecimal("52"))
                .steps(List.of(StepYieldDTO.builder().laborCost(new BigDecimal("52"))
                        .stepCost(new BigDecimal("52")).totalWorkers(2).build())).build());
        var mvc = MockMvcBuilders.webAppContextSetup(context).build();
        for (boolean price : List.of(true, false)) {
            when(permissions.hasPermission(user, "procurement:price:view")).thenReturn(price);
            when(permissions.hasPermission(user, "finance:read_write")).thenReturn(false);
            mvc.perform(get("/api/mobile/F006/production/batches/15/yield")
                            .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.steps[0].laborCost").doesNotExist())
                    .andExpect(jsonPath("$.data.steps[0].stepCost").doesNotExist())
                    .andExpect(jsonPath("$.data.steps[0].totalWorkers").value(2));
        }
        when(permissions.hasPermission(user, "finance:read_write")).thenReturn(true);
        mvc.perform(get("/api/mobile/F006/production/batches/15/yield")
                        .requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, actor))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.steps[0].laborCost").value(52));
    }
}
