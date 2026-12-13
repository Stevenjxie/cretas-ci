package com.cretas.aims.service.yield;

import com.cretas.aims.dto.processentry.ProcessSheetInventoryItem;
import com.cretas.aims.dto.yield.OrderCostBreakdownDTO;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.processentry.ProcessSheetService;
import com.cretas.aims.service.processsecret.ProcessSecretCostMask;
import com.cretas.aims.service.wip.SemiFeedSnapshots;
import com.cretas.aims.service.yield.costview.ProductCostViewService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class IncompleteHistoricalCostContractTest {
    private final LocalDate day = LocalDate.of(2026, 12, 13);
    private final SalesOrderRepository orders = mock(SalesOrderRepository.class);
    private final OrderCostBreakdownService costs = mock(OrderCostBreakdownService.class);
    private final BusinessException conflict = SemiFeedSnapshots.missingCostBatch("SFI-1");
    private final OrderCostBreakdownDTO good = OrderCostBreakdownDTO.builder()
            .hasData(true).orderId("good").productTypeId("sku").outputUnit("盒")
            .outputQuantity(BigDecimal.TEN).rawMaterialCost(BigDecimal.TEN).laborCost(BigDecimal.TEN)
            .costComplete(true).calculationStatus("COMPLETE").totalCost(new BigDecimal("20")).build();

    private SalesOrder order(String id) {
        SalesOrder order = new SalesOrder();
        order.setId(id);
        order.setOrderNumber("SO-" + id);
        order.setOrderDate(day);
        return order;
    }

    private void mixedOrders() {
        when(orders.findByFactoryIdAndDateRange("F", day, day)).thenReturn(List.of(order("bad"), order("good")));
        when(costs.compute("F", "bad", false)).thenThrow(conflict);
        when(costs.compute("F", "good", false)).thenReturn(good);
    }

    @Test void orderSummaryKeepsBothOrdersAndDoesNotInventASubtotal() {
        mixedOrders();
        var service = new OrderCostSummaryService(orders, costs, mock(YieldReportService.class), null);
        var rows = service.summarize("F", day, day, false);
        assertThat(rows).hasSize(2);
        var bad = rows.getFirst();
        assertThat(bad.getOrderId()).isEqualTo("bad");
        assertThat(bad.getOrderNumber()).isEqualTo("SO-bad");
        assertThat(bad.isCostComplete()).isFalse();
        assertThat(bad.getTotalCost()).isNull();
        assertThat(bad.getKnownCostSubtotal()).isNull();
        assertThat(bad.getCalculationStatus()).isEqualTo("PARTIAL");
        assertThat(bad.getMissingCostItems()).singleElement().asString().contains("SFI-1", conflict.getActionHint());
        assertThat(rows.getLast().getOrderId()).isEqualTo("good");
        assertThat(rows.getLast().isCostComplete()).isTrue();
        assertThat(rows.getLast().getTotalCost()).isEqualByComparingTo("20");
    }

    @Test void productViewExcludesUnassignedCostFromWeightsButRetainsOrderAndReason() {
        mixedOrders();
        var service = new ProductCostViewService(orders, costs, mock(ProcessSecretCostMask.class));
        var result = service.byProduct("F", day, day, false);
        assertThat(result.isCostComplete()).isFalse();
        assertThat(result.groups()).hasSize(2);
        var valid = result.groups().getFirst();
        assertThat(valid.isCostComplete()).isFalse();
        assertThat(valid.hasUnassignedOrders()).isTrue();
        assertThat(valid.orders().getFirst().isCostComplete()).isTrue();
        assertThat(valid.weightedUnitCost()).isEqualByComparingTo("2");
        assertThat(valid.orders().getFirst().orderId()).isEqualTo("good");
        var unknown = result.groups().getLast();
        assertThat(unknown.isCostComplete()).isFalse();
        assertThat(unknown.weightedUnitCost()).isNull();
        assertThat(unknown.sumMaterialCost()).isNull();
        assertThat(unknown.eligibleCount()).isZero();
        var bad = unknown.orders().getFirst();
        assertThat(bad.orderId()).isEqualTo("bad");
        assertThat(bad.isCostComplete()).isFalse();
        assertThat(bad.unitCost()).isNull();
        assertThat(bad.ineligibleReason()).isEqualTo(conflict.getActionHint());
    }

    @Test void multiSkuSummariesKeepOutputAndOnlyInvalidateAffectedPlan() {
        var sheets = mock(ProcessSheetService.class);
        var service = new ProductionSummaryService(sheets, mock(ProductionBatchRepository.class),
                costs, mock(ReusedSemiLineageService.class));
        when(sheets.getInventoryYieldCard(eq("F"), anyString())).thenReturn(List.of(
                ProcessSheetInventoryItem.builder().status("COMPLETED").productTypeId("A").productWeight(BigDecimal.ONE).build(),
                ProcessSheetInventoryItem.builder().status("COMPLETED").productTypeId("B").productWeight(BigDecimal.TEN).build()));
        when(costs.computeByPlan("F", "bad", false)).thenThrow(conflict);
        when(costs.computeByPlan("F", "good", false)).thenReturn(good);
        var plans = List.of("bad", "good").stream().map(id -> service.computeSummary("F", id, false)).toList();
        var bad = plans.getFirst();
        assertThat(bad.getPlanId()).isEqualTo("bad");
        assertThat(bad.isCostComplete()).isFalse();
        assertThat(bad.getTotalCost()).isNull();
        assertThat(bad.getCostNote()).contains("SFI-1", conflict.getActionHint());
        assertThat(bad.getTotalFinishedWeight()).isEqualByComparingTo("11");
        assertThat(plans.getLast().isCostComplete()).isTrue();
        assertThat(plans.getLast().getTotalCost()).isEqualByComparingTo("20");
        verify(costs, never()).computeByBatch(anyString(), anyString(), anyBoolean());
    }

    @Test void unrelatedConflictsStillFailAndSingleOrderReadsStillThrow() {
        mixedOrders();
        var view = new ProductCostViewService(orders, costs, mock(ProcessSecretCostMask.class));
        assertThatThrownBy(() -> view.laborAllocation("F", "bad", false)).isSameAs(conflict);
        var other = new BusinessException(409, "other").withCode("OTHER");
        doThrow(other).when(costs).compute("F", "bad", false);
        assertThatThrownBy(() -> view.byProduct("F", day, day, false)).isSameAs(other);
    }
}
