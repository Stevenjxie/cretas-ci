package com.cretas.aims.ai.catalog;

import com.cretas.aims.ai.dto.ToolCall;
import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.impl.factorycatalog.ProductSalesRankingTool;
import com.cretas.aims.ai.tool.impl.material.FinishedGoodsReceiptStatusTool;
import com.cretas.aims.ai.tool.impl.material.MaterialCatalogSearchTool;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.material.RawMaterialTypeDTO;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductionSettlement;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductionSettlementRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository.SalesRankingRow;
import com.cretas.aims.security.FactoryModuleAccess;
import com.cretas.aims.service.RawMaterialTypeService;
import com.cretas.aims.service.intent.catalog.ProductSalesRankingService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CustomerReadIntentToolsContractTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    @Test
    void quantityRankingUsesComparableUnitsAndIgnoresAmountOrder() throws Exception {
        var service = mock(ProductSalesRankingService.class);
        var rows = List.of(row("A", Map.of("kg", new BigDecimal("2"), "CASE", new BigDecimal("100"))),
                row("B", Map.of("kg", new BigDecimal("9"), "UNKNOWN", new BigDecimal("200"))));
        when(service.rankQuantity("F006", LocalDate.parse("2026-11-01"), LocalDate.parse("2026-11-24")))
                .thenReturn(rows);
        var tool = new ProductSalesRankingTool(service);
        JsonNode response = execute(tool, """
                {"startDate":"2026-11-01","endDate":"2026-11-24","metric":"quantity"}
                """);
        assertThat(response.path("success").asBoolean()).isTrue();
        JsonNode data = response.path("data");
        assertThat(data.path("rankingsByUnit").path("kg").get(0).path("productTypeId").asText()).isEqualTo("B");
        assertThat(data.path("rankingsByUnit").path("CASE").get(0).path("productTypeId").asText()).isEqualTo("A");
        assertThat(data.path("rankingsByUnit").has("UNKNOWN")).isFalse();
        assertThat(data.path("message").asText()).contains("B 9 kg").doesNotContain("金额");
    }

    @Test
    void materialSearchReportsMatchesAndZeroWithoutReturningPrices() throws Exception {
        var service = mock(RawMaterialTypeService.class);
        var tool = new MaterialCatalogSearchTool(service);
        var row = RawMaterialTypeDTO.builder().name("测试物料").code("M01").unit("kg")
                .materialReferencePrice(new BigDecimal("95.25")).build();
        when(service.searchMaterialTypes(eq("F006"), eq("测试物料"), any())).thenReturn(PageResponse.of(List.of(row), 1, 20, 1L));
        when(service.searchMaterialTypes(eq("F006"), eq("未建档物料"), any())).thenReturn(PageResponse.of(List.of(), 1, 20, 0L));

        assertThat(execute(tool, "{\"keyword\":\"测试物料\",\"originalUserInput\":\"查未建档物料\"}")
                .toString()).contains("请提供物料名称或料号");
        verifyNoInteractions(service);

        JsonNode hit = execute(tool, "{\"keyword\":\"测试物料\"}").path("data");
        assertThat(hit.toString()).contains("M01").doesNotContain("95.25", "materialReferencePrice");
        JsonNode miss = execute(tool, "{\"keyword\":\"未建档物料\"}").path("data");
        assertThat(miss.toString()).contains("没有找到", "未建档物料").doesNotContain("M01");
    }

    @Test
    void receiptStatusAsksForPlanNumberAndThenReadsTheScopedSettlement() throws Exception {
        var plans = mock(ProductionPlanRepository.class);
        var settlements = mock(ProductionSettlementRepository.class);
        var modules = mock(FactoryModuleAccess.class);
        var tool = new FinishedGoodsReceiptStatusTool(plans, settlements, modules);
        assertThat(execute(tool, "{}").toString()).contains("生产计划单号");
        assertThat(execute(tool, "{\"planNumber\":\"P-01\",\"originalUserInput\":\"成品入库状态\"}")
                .toString()).contains("生产计划单号");
        assertThat(execute(tool, "{\"planNumber\":\"P-01\",\"originalUserInput\":\"查P-012的入库状态\"}")
                .toString()).contains("生产计划单号");
        verifyNoInteractions(plans, settlements);

        var plan = new ProductionPlan();
        plan.setId("local-plan");
        plan.setPlanNumber("P-01");
        var settlement = new ProductionSettlement();
        settlement.setPostingStatus("PENDING_CLEARING");
        when(plans.findByFactoryIdAndPlanNumber("F006", "P-01")).thenReturn(Optional.of(plan));
        when(settlements.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull("F006", "local-plan"))
                .thenReturn(Optional.of(settlement));
        assertThat(execute(tool, "{\"planNumber\":\"P-01\"}").toString()).contains("入库差异待清");
        verify(modules).requireForExecution("F006", "warehouse");
    }

    private JsonNode execute(AbstractBusinessTool tool, String args) throws Exception {
        ReflectionTestUtils.setField(tool, "objectMapper", mapper);
        return mapper.readTree(tool.execute(ToolCall.of("test", tool.getToolName(), args),
                Map.of("factoryId", "F006", "userId", 1L)));
    }

    private static SalesRankingRow row(String name, Map<String, BigDecimal> quantities) {
        var row = mock(SalesRankingRow.class);
        when(row.getProductTypeId()).thenReturn(name);
        when(row.getProductName()).thenReturn(name);
        when(row.getQuantitiesByUnit()).thenReturn(quantities);
        return row;
    }
}
