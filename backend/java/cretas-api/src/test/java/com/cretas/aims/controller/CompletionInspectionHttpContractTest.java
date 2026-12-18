package com.cretas.aims.controller;

import com.cretas.aims.dto.production.ProductionPlanDTO;
import com.cretas.aims.dto.production.ProductionSettlementRequest;
import com.cretas.aims.dto.production.ProductionSettlementResponse;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.production.CompletionInspectionGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Exercises the real controller and exception advice, with the real guard behind a service seam. */
@ExtendWith(MockitoExtension.class)
class CompletionInspectionHttpContractTest {
    @Mock ProductionPlanService service;
    @Mock MobileService mobile;
    @Mock ProductTypeRepository products;
    @Mock ProductionBatchRepository batches;
    @Mock ThresholdResolverService thresholds;
    @InjectMocks ProductionPlanController controller;
    MockMvc mvc;
    AtomicReference<String> mode;

    @BeforeEach void setup() {
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        UserDTO user = new UserDTO(); user.setId(7L);
        when(mobile.getUserFromToken(anyString())).thenReturn(user);
        ProductType product = new ProductType(); product.setInspectionRequired(true); product.setName("测试产品");
        when(products.findByIdAndFactoryId("p", "F")).thenReturn(Optional.of(product));
        var batch = new com.cretas.aims.entity.ProductionBatch(); batch.setId(42L);
        when(batches.findByFactoryIdAndProductionPlanId("F", "plan")).thenReturn(List.of(batch));
        mode = new AtomicReference<>("REMIND");
        when(thresholds.getString(anyString(), anyString(), anyString())).thenAnswer(i -> mode.get());
        CompletionInspectionGuard guard = new CompletionInspectionGuard(products, batches, thresholds);
        ProductionPlan plan = new ProductionPlan(); plan.setId("plan"); plan.setProductTypeId("p");
        lenient().when(service.completeProduction(eq("F"), eq("plan"), any(), eq(7L), isNull(), anyBoolean()))
                .thenAnswer(i -> { guard.check("F", plan, i.getArgument(5)); return new ProductionPlanDTO(); });
        lenient().when(service.settleProduction(eq("F"), eq("plan"), any(), eq(7L)))
                .thenAnswer(i -> { ProductionSettlementRequest r = i.getArgument(2); guard.check("F", plan, r.isConfirmUninspected()); return ProductionSettlementResponse.builder().settled(true).build(); });
    }

    @Test void directCompletionContract() throws Exception { exercise("complete", "\"actualQuantity\":3"); }
    @Test void settlementContract() throws Exception { exercise("settle", "\"idempotencyKey\":\"k\",\"confirm\":true"); }

    private void exercise(String route, String fields) throws Exception {
        request(route, "{" + fields + "}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COMPLETION_UNINSPECTED_CONFIRM_REQUIRED"))
                .andExpect(jsonPath("$.data.requiresConfirmation").value(true))
                .andExpect(jsonPath("$.data.productionBatchIds[0]").value(42))
                .andExpect(jsonPath("$.data.uninspectedProducts[0].productTypeId").value("p"))
                .andExpect(jsonPath("$.data.uninspectedProducts[0].name").value("测试产品"))
                .andExpect(jsonPath("$.message").value("这一单还没质检（待检：测试产品），结单后成品是待检，质检放行后才能发货"));
        request(route, "{" + fields + ",\"confirmUninspected\":true}").andExpect(status().isOk());
        mode.set("BLOCK");
        request(route, "{" + fields + ",\"confirmUninspected\":true}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.errorCode").value("COMPLETION_UNINSPECTED_BLOCKED"))
                .andExpect(jsonPath("$.data.uninspectedProducts[0].name").value("测试产品"))
                .andExpect(jsonPath("$.message").value("这一单还没质检（待检：测试产品），暂不能结单"))
                .andExpect(jsonPath("$.actionHint").value("请先到质量管理对本计划的生产批次完成质检，再返回结单"));
    }
    private org.springframework.test.web.servlet.ResultActions request(String route, String json) throws Exception {
        return mvc.perform(post("/api/mobile/F/production-plans/plan/" + route)
                .header("Authorization", "Bearer test").contentType("application/json").content(json));
    }
}
