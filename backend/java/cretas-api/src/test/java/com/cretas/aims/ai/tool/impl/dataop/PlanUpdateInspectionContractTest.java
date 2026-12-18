package com.cretas.aims.ai.tool.impl.dataop;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.dto.production.ProductionPlanDTO;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.production.CompletionInspectionGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class PlanUpdateInspectionContractTest {
    @Test
    void reminderConfirmationAndBlockReachTheToolCaller() throws Exception {
        var service = mock(ProductionPlanService.class);
        var products = mock(ProductTypeRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var thresholds = mock(ThresholdResolverService.class);
        var guard = new CompletionInspectionGuard(products, batches, thresholds);
        var plan = new ProductionPlan();
        plan.setId("P1");
        plan.setProductTypeId("product");
        var product = new ProductType();
        product.setName("测试产品");
        product.setInspectionRequired(true);
        when(products.findByIdAndFactoryId("product", "F006")).thenReturn(Optional.of(product));
        when(batches.findByFactoryIdAndProductionPlanId("F006", "P1")).thenReturn(java.util.List.of(new com.cretas.aims.entity.ProductionBatch()));
        var dto = new ProductionPlanDTO();
        dto.setPlanNumber("P1");
        when(service.getProductionPlanById("F006", "P1")).thenReturn(dto);
        var completed = new AtomicBoolean();
        when(service.completeProduction(eq("F006"), eq("P1"), any(), eq(7L), isNull(), anyBoolean()))
                .thenAnswer(invocation -> {
                    guard.check("F006", plan, invocation.getArgument(5));
                    completed.set(true);
                    return dto;
                });
        var tool = new PlanUpdateTool();
        ReflectionTestUtils.setField(tool, "productionPlanService", service);
        var mapper = new ObjectMapper();
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        var context = Map.<String, Object>of("factoryId", "F006", "userId", 7L);
        var args = new java.util.HashMap<String, Object>(Map.of("planId", "P1", "status", "COMPLETED", "actualQuantity", 10));
        when(thresholds.getString(anyString(), anyString(), anyString())).thenReturn("REMIND");
        String warning = tool.execute(ToolCall.of("1", "plan_update", mapper.writeValueAsString(args)), context);
        assertThat(warning).contains("这一单还没质检", "测试产品", "质检放行后才能发货");
        assertThat(completed).isFalse();
        args.put("confirmUninspected", true);
        String success = tool.execute(ToolCall.of("2", "plan_update", mapper.writeValueAsString(args)), context);
        assertThat(success).contains("生产计划更新成功");
        assertThat(completed).isTrue();
        completed.set(false);
        when(thresholds.getString(anyString(), anyString(), anyString())).thenReturn("BLOCK");
        String blocked = tool.execute(ToolCall.of("3", "plan_update", mapper.writeValueAsString(args)), context);
        assertThat(blocked).contains("测试产品", "暂不能结单", "质量管理", "生产批次");
        assertThat(completed).isFalse();
        assertThat(((Map<?, ?>) tool.getParametersSchema().get("properties")).containsKey("confirmUninspected")).isTrue();
    }
}
