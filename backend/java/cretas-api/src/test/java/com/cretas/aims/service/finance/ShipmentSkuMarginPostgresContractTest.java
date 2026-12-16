package com.cretas.aims.service.finance;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import com.cretas.aims.controller.finance.FinanceReportController;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.ResultActions;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import java.math.BigDecimal;

import com.cretas.aims.dto.finance.report.ShippedGrossProfitDTO;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class ShipmentSkuMarginPostgresContractTest extends ShipmentPostgresFixture {
    @Test
    void mixedPeriodKeepsKnownSkuAndWithholdsUnknownCostWithoutIncludingForeignShipments() throws Exception {
        Tenant own = tenant(F);
        ship(own, "known", "10");
        ship(tenant(OTHER), "foreign", "999");

        var product = new ProductType();
        product.setId("pending-sku");
        product.setFactoryId(F);
        product.setCode("SKU2");
        product.setName("待补成品");
        product.setUnit("盒");
        product.setCreatedBy(own.user().getId());
        em.persist(product);
        var pending = new Tenant(F, own.user(), own.customer(), product.getId(), F + "-batch-B2");
        batch(pending, "B2", "3").setUnitCost(null);
        ship(pending, "pending", "15");
        flush();

        report().andExpect(jsonPath("$.data.rows.length()").value(2))
                .andExpect(jsonPath("$.data.totalRevenue").value(50))
                .andExpect(jsonPath("$.data.reconciliationStatus").value(ShippedGrossProfitDTO.COST_INCOMPLETE))
                .andExpect(jsonPath("$.data.pendingShipmentLineCount").value(1))
                .andExpect(jsonPath("$.data.totalCost").value(nullValue()))
                .andExpect(jsonPath("$.data.grossProfit").value(nullValue()))
                .andExpect(jsonPath("$.data.marginRate").value(nullValue()))
                .andExpect(jsonPath("$.data.roundingAdjustment").value(nullValue()))
                .andExpect(jsonPath("$.data.rows[0].productTypeId").value(own.product()))
                .andExpect(jsonPath("$.data.rows[0].cost").value(12))
                .andExpect(jsonPath("$.data.rows[0].grossProfit").value(8))
                .andExpect(jsonPath("$.data.rows[0].marginRate").value(40))
                .andExpect(jsonPath("$.data.rows[1].productTypeId").value(product.getId()))
                .andExpect(jsonPath("$.data.rows[1].pendingProductionCostCount").value(1))
                .andExpect(jsonPath("$.data.rows[1].unavailableReason").isNotEmpty())
                .andExpect(jsonPath("$.data.rows[1].cost").value(nullValue()))
                .andExpect(jsonPath("$.data.rows[1].rawCost").value(nullValue()))
                .andExpect(jsonPath("$.data.rows[1].grossProfit").value(nullValue()))
                .andExpect(jsonPath("$.data.rows[1].marginRate").value(nullValue()))
                .andExpect(jsonPath("$.data.rows[1].sources[0].cost").value(nullValue()))
                .andExpect(jsonPath("$.data.rows[1].sources[0].unavailableReason").isNotEmpty());
    }

    @Test
    void fullyCostedPeriodKeepsActualAmounts() throws Exception {
        ship(tenant(F), "known", "10");
        flush();
        report().andExpect(jsonPath("$.data.rows.length()").value(1))
                .andExpect(jsonPath("$.data.reconciliationStatus").value("PARTIAL_PERIOD"))
                .andExpect(jsonPath("$.data.pendingShipmentLineCount").value(0))
                .andExpect(jsonPath("$.data.totalRevenue").value(20))
                .andExpect(jsonPath("$.data.totalCost").value(12))
                .andExpect(jsonPath("$.data.grossProfit").value(8))
                .andExpect(jsonPath("$.data.marginRate").value(40));
    }

    private void ship(Tenant tenant, String number, String price) {
        var order = order(tenant, number, new BigDecimal(price).multiply(BigDecimal.valueOf(2)).toPlainString(), "0");
        shipment(tenant, order, number, START, orderItem(tenant, order, "2", price), "2", price);
    }

    private ResultActions report() throws Exception {
        var controller = new FinanceReportController(null, incomeStatements, null, service);
        ReflectionTestUtils.setField(controller, "statementAmountAccess", mock(StatementAmountAccess.class));
        return standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build()
                .perform(get("/api/mobile/{factoryId}/finance/report/shipment-sku-margin", F)
                        .param("periodStart", START.toString()).param("periodEnd", END.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
    }
}
