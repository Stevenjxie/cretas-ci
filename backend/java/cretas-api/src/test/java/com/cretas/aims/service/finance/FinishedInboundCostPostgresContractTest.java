package com.cretas.aims.service.finance;

import com.cretas.aims.entity.finance.AccountingPeriod;
import com.cretas.aims.controller.inventory.SalesController;
import com.cretas.aims.dto.user.UserDTO;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsInboundLedgerRepository;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.product.ProductPackagingSpecService;
import org.springframework.test.util.ReflectionTestUtils;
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
    @Autowired FinishedGoodsBatchRepository batches;
    @Autowired FinishedGoodsInboundLedgerRepository ledger;
    @Autowired ProductTypeRepository products;
    @Autowired PendingProductionCost pending;
    private final PermissionService permissions = mock(PermissionService.class);
    private final WorkflowEngineService workflow = mock(WorkflowEngineService.class);
    private PendingFinishedCostService costs;
    private Tenant own;
    private AuthenticatedActor actor;

    @BeforeEach
    void setup() throws java.io.IOException {
        // The plan-cancellation fixture may already have committed the semi-cost tables.
        // Hibernate recreates the entity tables between contexts, dropping dependent views.
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "select to_regclass('semi_cost_shipments') is not null",Boolean.class))) {
            String migration = new ClassPathResource("db/flyway/V20261215_6791__pending_semi_cost_entry.sql")
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            jdbc.execute(migration.substring(migration.indexOf("CREATE VIEW semi_cost_shipments AS")));
        }
        new ResourceDatabasePopulator(new ClassPathResource("db/flyway/V20261216_6858__pending_finished_cost.sql"))
                .execute(jdbc.getDataSource());
        costs = new PendingFinishedCostService(units,jdbc,em,users,permissions,workflow,
                new ProductionCostConsistency(em,null));
        own = tenant(F);
        own.user().setIsActive(true);
        actor = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER,own.user().getId(),F,"finance_manager");
        when(permissions.hasPermission(any(),eq("finance:read_write"))).thenReturn(true);
        flush();
    }

    private PendingSemiCostService.Entry entry(long version,String price,String unit) {
        return new PendingSemiCostService.Entry(new BigDecimal(price),"DOC",null,version,"key",unit);
    }

    private void opening(BigDecimal cost,String document) {
        var mobile = mock(MobileService.class);
        when(mobile.getUserFromToken("token")).thenReturn(UserDTO.builder().id(actor.id()).build());
        var packaging = mock(ProductPackagingSpecService.class);
        when(packaging.resolveOpeningSelection(F,own.product(),"盒",null))
                .thenReturn(ProductPackagingSpecService.PackagingSelection.none());
        var sales = new SalesServiceImpl(null,null,null,batches,null,products,null,event -> {});
        var resolver = mock(WarehouseResolver.class);
        when(resolver.resolveFinishedGoodsId(F)).thenReturn(F+"-warehouse");
        ReflectionTestUtils.setField(sales,"warehouseResolver",resolver);
        ReflectionTestUtils.setField(sales,"finishedGoodsInboundLedger",new FinishedGoodsInboundLedgerService(ledger));
        var controller = new SalesController(sales,mobile,permissions,users,null,null,products,batches,
                null,null,null,packaging);
        ReflectionTestUtils.setField(controller,"inboundCosts",costs);
        var batch = controller.createOpeningFinishedGoods(F,"Bearer token",
                new SalesController.OpeningFinishedGoodsRequest(own.product(),"OPEN",BigDecimal.TEN,"盒",
                        null,START.minusDays(1),null,null,null,null,cost,document)).getData();
        own = new Tenant(F,own.user(),own.customer(),own.product(),batch.getId());
        flush();
        assertThat(jdbc.queryForObject("select source_type from finished_goods_inbound_ledger where factory_id=? and finished_goods_batch_id=?",
                String.class,F,own.batch())).isEqualTo("OPENING");
    }

    private void ship() {
        var order = order(own,"opening","20","0");
        var item = orderItem(own,order,"2","10");
        item.setCostUnitPrice(new BigDecimal("99"));
        shipment(own,order,"opening",START,item,"2","10");
        flush();
    }

    // Execute SmartBI's actual statement in this same PG transaction, including the old order price.
    private java.util.Map<String,Object> smartBi() throws java.io.IOException {
        String source = java.nio.file.Files.readString(java.nio.file.Path.of("../../python/smartbi/api/sales_preset.py"));
        String quotes = String.valueOf('"').repeat(3);
        int start = source.indexOf("WITH pending_anchors AS");
        String pendingSql = source.substring(start,source.indexOf(quotes,start));
        start = source.indexOf("WITH pending AS ({_PENDING_SHIPMENT_LINES})");
        String sql = source.substring(start,source.indexOf(quotes,start))
                .replace("{_PENDING_SHIPMENT_LINES}",pendingSql)
                .replace("$1",":factory").replace("$2",":start").replace("$3",":end");
        return new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc)
                .queryForMap(sql,java.util.Map.of("factory",F,"start",START.minusDays(7),"end",END));
    }

    @Test void pendingThenRepriced() throws Exception {
        opening(null,null);
        ship();
        var report = new com.cretas.aims.service.reports.OperatingReportGrossMarginQuery(jdbc,pending);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertThat(smartBi().get("pending_count").toString()).isEqualTo("1");
            assertThat(((java.util.Map<?,?>)report.fetch(F,START.minusDays(7),END).get("summary")).get("cost")).isNull();
            assertThat(service.generate(F,START,END).getRows().getFirst().getCost()).isNull();
            assertThat(pending.findPendingShipmentLinesByOrderDate(F,START.minusDays(7),END)).hasSize(1);
            var row = costs.list(F).getFirst();
            assertThat(row.shipments()).isOne();
            var input = entry(row.version(),"6","box");
            assertThat(costs.enter(F,own.batch(),input).updatedBatches()).isOne();
            flush();
            assertThat(service.generate(F,START,END).getRows().getFirst().getCost()).isEqualByComparingTo("12");
            assertThat(service.summarize(F,START,END).getGrossProfit()).isEqualByComparingTo("8");
            assertThat((BigDecimal)smartBi().get("cost")).isEqualByComparingTo("12");
            assertThat((BigDecimal)((java.util.Map<?,?>)report.fetch(F,START.minusDays(7),END).get("summary"))
                    .get("cost")).isEqualByComparingTo("12");
            assertThat(pending.findPendingShipmentLinesByOrderDate(F,START.minusDays(7),END)).isEmpty();
            assertThat(jdbc.queryForObject("select cost_unit_price from sales_order_items where sales_order_id=?",
                    BigDecimal.class,F+"-opening")).isEqualByComparingTo("6");
            assertThat(costs.list(F)).isEmpty();
            reject(() -> costs.enter(F,own.batch(),input),"FG_COST_DUPLICATE");
        }
    }

    @Test void immediate() {
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            opening(new BigDecimal("6"),"IN-858");
            ship();
            assertThat(service.summarize(F,START,END).getCost()).isEqualByComparingTo("12");
            assertThat(jdbc.queryForObject("select entered_by from pending_finished_cost_entries where factory_id=? and document_ref='IN-858' and old_unit_cost is null and entered_at is not null",Long.class,F))
                    .isEqualTo(actor.id());
        }
    }

    @Test void closedShipmentOnlyRequestsApproval() {
        opening(null,null);
        ship();
        var period = new AccountingPeriod();
        period.setId("closed");
        period.setYear(2026);
        period.setMonth(11);
        period.setFactoryId(F);
        period.setStatus(AccountingPeriod.Status.CLOSED);
        em.persist(period);
        flush();
        when(workflow.startWorkflowIfConfigured(eq(F),eq("INVENTORY_ADJUSTMENT"),anyString(),any(),eq(actor.id())))
                .thenAnswer(call -> {
                    var instance = ApprovalWorkflowInstance.builder().id("approval").factoryId(F)
                            .workflowId("cost-approval").moduleCode(call.getArgument(1))
                            .businessEntityId(call.getArgument(2)).contextJson(call.getArgument(3))
                            .initiatedBy(actor.id()).initiatedAt(java.time.LocalDateTime.now()).build();
                    em.persist(instance);
                    flush();
                    return Optional.of(instance);
                });
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var result = costs.enter(F,own.batch(),entry(costs.list(F).getFirst().version(),"6","盒"));
            assertThat(result.workflowId()).isEqualTo("approval");
            assertThat(result.updatedBatches()).isZero();
            assertThat(em.find(FinishedGoodsBatch.class,own.batch()).getUnitCost()).isNull();
            assertThat(costs.list(F)).isEmpty();
        }
    }

    @Test void tenantPermissionAndValidation() throws Exception {
        opening(null,null);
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
