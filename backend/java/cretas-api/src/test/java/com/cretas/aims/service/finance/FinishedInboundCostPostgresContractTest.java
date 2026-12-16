package com.cretas.aims.service.finance;

import com.cretas.aims.entity.finance.AccountingPeriod;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.production.PendingProductionCost;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="CRETAS_WORKFLOW_PG_VERIFY", matches="true")
class FinishedInboundCostPostgresContractTest extends ShipmentPostgresFixture {
    @Autowired UnitContractService units;
    @Autowired PendingProductionCost pending;
    private final PermissionService permissions = mock(PermissionService.class);
    private final WorkflowEngineService workflow = mock(WorkflowEngineService.class);
    private PendingFinishedCostService costs;
    private Tenant own;
    private AuthenticatedActor actor;

    @BeforeEach
    void setup() {
        new ResourceDatabasePopulator(
                new ClassPathResource("db/flyway/V20261215_6791__pending_semi_cost_entry.sql"),
                new ClassPathResource("db/flyway/V20261216_6858__pending_finished_cost.sql"))
                .execute(jdbc.getDataSource());
        costs = new PendingFinishedCostService(units,jdbc,em,users,permissions,workflow,
                new ProductionCostConsistency(em,null));
        own = tenant(F);
        own.user().setIsActive(true);
        em.find(FinishedGoodsBatch.class,own.batch()).setUnitCost(null);
        actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,own.user().getId(),F,"finance_manager");
        when(permissions.hasPermission(any(),eq("finance:read_write"))).thenReturn(true);
        flush();
    }

    private PendingSemiCostService.Entry entry(long version,String price,String unit) {
        return new PendingSemiCostService.Entry(new BigDecimal(price),"DOC",null,version,"key",unit);
    }

    private void ship() {
        var order = order(own,"opening","20","0");
        var item = orderItem(own,order,"2","10");
        item.setCostUnitPrice(new BigDecimal("99"));
        shipment(own,order,"opening",START,item,"2","10");
        flush();
    }

    @Test void pendingThenRepriced() {
        ship();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertThat(service.generate(F,START,END).getRows().getFirst().getCost()).isNull();
            assertThat(pending.findPendingShipmentLinesByOrderDate(F,START.minusDays(7),END)).hasSize(1);
            var row = costs.list(F).getFirst();
            assertThat(row.shipments()).isOne();
            var input = entry(row.version(),"6","box");
            assertThat(costs.enter(F,own.batch(),input).updatedBatches()).isOne();
            flush();
            assertThat(service.generate(F,START,END).getRows().getFirst().getCost()).isEqualByComparingTo("12");
            assertThat(service.summarize(F,START,END).getGrossProfit()).isEqualByComparingTo("8");
            assertThat(pending.findPendingShipmentLinesByOrderDate(F,START.minusDays(7),END)).isEmpty();
            assertThat(jdbc.queryForObject("select cost_unit_price from sales_order_items where sales_order_id=?",
                    BigDecimal.class,F+"-opening")).isEqualByComparingTo("6");
            assertThat(costs.list(F)).isEmpty();
            reject(() -> costs.enter(F,own.batch(),input),"FG_COST_DUPLICATE");
        }
    }

    @Test void immediate() {
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var batch = em.find(FinishedGoodsBatch.class,own.batch());
            costs.atInbound(batch,new BigDecimal("6"),"IN-858");
            ship();
            assertThat(service.summarize(F,START,END).getTotalCost()).isEqualByComparingTo("12");
            assertThat(jdbc.queryForObject("select entered_by from pending_finished_cost_entries where factory_id=? and document_ref='IN-858' and old_unit_cost is null and entered_at is not null",Long.class,F))
                    .isEqualTo(actor.id());
        }
    }

    @Test void closedShipmentOnlyRequestsApproval() {
        ship();
        var period = new AccountingPeriod();
        period.setId("closed");
        period.setYear(2026);
        period.setMonth(11);
        period.setFactoryId(F);
        period.setStatus(AccountingPeriod.Status.CLOSED);
        em.persist(period);
        flush();
        var instance = mock(ApprovalWorkflowInstance.class);
        when(instance.getId()).thenReturn("approval");
        when(instance.getStatus()).thenReturn(ApprovalWorkflowInstance.InstanceStatus.RUNNING);
        when(workflow.startWorkflowIfConfigured(eq(F),eq("INVENTORY_ADJUSTMENT"),anyString(),any(),eq(actor.id())))
                .thenReturn(Optional.of(instance));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var result = costs.enter(F,own.batch(),entry(costs.list(F).getFirst().version(),"6","盒"));
            assertThat(result.workflowId()).isEqualTo("approval");
            assertThat(result.updatedBatches()).isZero();
            assertThat(em.find(FinishedGoodsBatch.class,own.batch()).getUnitCost()).isNull();
            assertThat(costs.list(F)).isEmpty();
        }
    }

    @Test void tenantPermissionAndValidation() throws Exception {
        var other = tenant(OTHER);
        em.find(FinishedGoodsBatch.class,other.batch()).setUnitCost(null);
        flush();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var rows = costs.list(F);
            assertThat(rows).extracting(PendingFinishedCostService.Pool::stockId).containsExactly(own.batch());
            assertThat(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(rows))
                    .doesNotContain("unitCost","amount","documentRef");
            long v = rows.getFirst().version();
            reject(() -> costs.enter(F,other.batch(),entry(v,"6","盒")),"FG_COST_STALE");
            reject(() -> costs.enter(F,own.batch(),entry(v+1,"6","盒")),"FG_COST_STALE");
            reject(() -> costs.enter(F,own.batch(),entry(v,"0","盒")),"FG_COST_INVALID");
            reject(() -> costs.enter(F,own.batch(),entry(v,"6","kg")),"FG_COST_UNIT");
            reject(() -> costs.atInbound(em.find(FinishedGoodsBatch.class,own.batch()),BigDecimal.ONE," "),"FG_COST_INVALID");
            reject(() -> costs.list(OTHER),"FG_COST_DENIED");
            when(permissions.hasPermission(any(),eq("finance:read_write"))).thenReturn(false);
            reject(() -> costs.enter(F,own.batch(),entry(v,"6","盒")),"FG_COST_DENIED");
        }
    }

    private void reject(Runnable call,String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class, ex -> {
            assertThat(ex.getErrorCode()).isEqualTo(code);
            assertThat(ex.getActionHint()).isNotBlank();
        });
    }
}
