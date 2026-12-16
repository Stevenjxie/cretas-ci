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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.cretas.aims.controller.workflow.WorkflowInstanceController;
import com.cretas.aims.entity.config.ApprovalChainConfig.DecisionType;
import com.cretas.aims.entity.config.ApprovalWorkflow;
import com.cretas.aims.entity.config.ApprovalWorkflowEdge;
import com.cretas.aims.entity.config.ApprovalWorkflowNode;
import com.cretas.aims.repository.workflow.*;
import com.cretas.aims.service.ApprovalWorkflowService;
import com.cretas.aims.service.impl.ApprovalWorkflowServiceImpl;
import com.cretas.aims.service.workflow.OaActionIdempotencyService;
import com.cretas.aims.service.workflow.impl.WorkflowEngineServiceImpl;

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
    @Autowired ApprovalWorkflowInstanceRepository instances;
    @Autowired ApprovalHistoryRepository histories;
    @Autowired OaActionIdempotencyLedgerRepository ledgers;
    private WorkflowInstanceController controller;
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
        var om = new com.fasterxml.jackson.databind.ObjectMapper();
        var nodes = List.of(
                ApprovalWorkflowNode.builder().id("start").type("start").build(),
                ApprovalWorkflowNode.builder().id("check").type("approval")
                        .config(Map.of("approverRoles",List.of("finance_manager"))).build(),
                ApprovalWorkflowNode.builder().id("yes").type("end").config(Map.of("outcome","APPROVED")).build(),
                ApprovalWorkflowNode.builder().id("no").type("end").config(Map.of("outcome","REJECTED")).build());
        var edges = List.of(
                ApprovalWorkflowEdge.builder().id("e0").source("start").target("check").build(),
                ApprovalWorkflowEdge.builder().id("e1").source("check").target("yes").condition("#decision == 'APPROVE'").build(),
                ApprovalWorkflowEdge.builder().id("e2").source("check").target("no").condition("#decision == 'REJECT'").priority(1).build());
        var canvas = ApprovalWorkflow.builder().id(UUID.randomUUID().toString()).factoryId(F)
                .decisionType(DecisionType.INVENTORY_ADJUSTMENT_APPROVAL).name("成品成本")
                .nodesJson(om.writeValueAsString(nodes)).edgesJson(om.writeValueAsString(edges))
                .startNodeId("start").version(1).publishStatus("published").enabled(true).build();
        ApprovalWorkflowService definitions = new ApprovalWorkflowServiceImpl(null,om) {
            @Override public Optional<ApprovalWorkflow> getByIdForUpdate(String factory,String id) {
                return getById(factory,id);
            }
            @Override public Optional<ApprovalWorkflow> getById(String factory,String id) {
                return Optional.of(canvas).filter(c -> F.equals(factory) && c.getId().equals(id));
            }
            @Override public Optional<ApprovalWorkflow> getActiveByDecisionType(String factory,DecisionType type) {
                return Optional.of(canvas).filter(c -> F.equals(factory) && type==c.getDecisionType());
            }
        };
        var workflow = new WorkflowEngineServiceImpl(instances,histories,definitions,
                new com.cretas.aims.service.workflow.SandboxedSpelEvaluator(),null);
        var registry = new com.cretas.aims.service.workflow.DecisionTypeMetadataRegistry();
        registry.init();
        ReflectionTestUtils.setField(workflow,"decisionTypeMetadataRegistry",registry);
        var mobile = mock(MobileService.class);
        when(mobile.getUserFromToken(anyString())).thenAnswer(c ->
                UserDTO.builder().id(Long.valueOf((String)c.getArgument(0))).build());
        controller = new WorkflowInstanceController(workflow,definitions,users,mobile,null,null,null,null);
        ReflectionTestUtils.setField(controller,"oaActionIdempotencyService",new OaActionIdempotencyService(ledgers,em,om));
        costs = new PendingFinishedCostService(units,jdbc,em,users,permissions,workflow,
                new ProductionCostConsistency(em,null));
        ReflectionTestUtils.setField(controller,"finishedCosts",costs);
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
            var result = costs.enter(F,own.batch(),input);
            assertThat(result.updatedBatches()).isOne();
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
            assertThat(costs.enter(F,own.batch(),input)).isEqualTo(result);
            reject(() -> costs.enter(F,own.batch(),entry(row.version(),"7","box")),"FG_COST_DUPLICATE");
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

    private void close(java.time.LocalDate date) {
        var period = new AccountingPeriod();
        period.setId("closed");
        period.setYear(date.getYear());
        period.setMonth(date.getMonthValue());
        period.setFactoryId(F);
        period.setStatus(AccountingPeriod.Status.CLOSED);
        em.persist(period);
        flush();
    }

    private void decide(String workflowId,long user,String action) {
        controller.executeAction(F,workflowId,"Bearer "+user,new WorkflowInstanceController.WorkflowActionRequest(
                action,"审核",UUID.randomUUID().toString(),"check"));
        flush();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"APPROVE","REJECT","SELF"})
    void closedShipmentOnlyRequestsApproval(String action) {
        opening(null,null);
        ship();
        var reviewer = new com.cretas.aims.entity.User();
        reviewer.setUsername("reviewer");
        reviewer.setFactoryId(F);
        reviewer.setRoleCode("finance_manager");
        reviewer.setIsActive(true);
        reviewer.setPasswordHash("unused");
        em.persist(reviewer);
        close(START);
        // Only delivery_date is in November.
        jdbc.update("update batch_lineage_edges set event_time='2026-10-20' where factory_id=?",F);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var input = entry(costs.list(F).getFirst().version(),"6","盒");
            var result = costs.enter(F,own.batch(),input);
            assertThat(result.workflowId()).isNotBlank();
            assertThat(result.updatedBatches()).isZero();
            assertThat(costs.enter(F,own.batch(),input)).isEqualTo(result);
            assertThat(em.find(FinishedGoodsBatch.class,own.batch()).getUnitCost()).isNull();
            assertThat(costs.list(F)).isEmpty();
            if ("SELF".equals(action)) {
                reject(() -> decide(result.workflowId(),actor.id(),"APPROVE"),"FG_COST_SELF_APPROVAL");
                assertThat(instances.findById(result.workflowId()).orElseThrow().getStatus().name()).isEqualTo("RUNNING");
                return;
            }
            decide(result.workflowId(),reviewer.getId(),action);
            var price = em.find(FinishedGoodsBatch.class,own.batch()).getUnitCost();
            if ("APPROVE".equals(action)) {
                assertThat(price).isEqualByComparingTo("6");
                assertThat(service.summarize(F,START,END).getCost()).isEqualByComparingTo("12");
                assertThat(jdbc.queryForObject("select cost_unit_price from sales_order_items where sales_order_id=?",
                        BigDecimal.class,F+"-opening")).isEqualByComparingTo("6");
            } else {
                assertThat(price).isNull();
                assertThat(costs.list(F)).hasSize(1);
                var retry = new PendingSemiCostService.Entry(BigDecimal.TEN,"retry",null,input.version(),"retry","盒");
                assertThat(costs.enter(F,own.batch(),retry).workflowId()).isNotEqualTo(result.workflowId());
            }
        }
    }

    @Test void closedLedgerOnly() {
        opening(null,null);
        jdbc.update("update finished_goods_inbound_ledger set occurred_at='2024-01-03' where factory_id=?",F);
        close(java.time.LocalDate.of(2024,1,1));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertThat(costs.enter(F,own.batch(),entry(costs.list(F).getFirst().version(),"6","盒")).workflowId()).isNotBlank();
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
            reject(() -> costs.atInbound(em.find(FinishedGoodsBatch.class,own.batch()),BigDecimal.ONE,"DOC"),"FG_COST_DENIED");
        }
    }

    private void reject(Runnable call,String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class, ex -> {
            assertThat(ex.getErrorCode()).isEqualTo(code);
            assertThat(ex.getActionHint()).isNotBlank();
        });
    }
}
