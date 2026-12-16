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
import com.cretas.aims.entity.inventory.*;
import com.cretas.aims.entity.outsource.*;
import com.cretas.aims.dto.outsource.OutsourceDtos.*;
import com.cretas.aims.repository.inventory.*;
import com.cretas.aims.service.inventory.impl.ReturnOrderServiceImpl;
import com.cretas.aims.service.outsource.OutsourceService;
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
public class FinishedInboundCostPostgresContractTest extends ShipmentPostgresFixture {
    @Autowired UnitContractService units;
    @Autowired com.cretas.aims.repository.VoucherRepository voucherRepo;
    @Autowired SalesDeliveryItemRepository deliveryItems;
    @Autowired SalesReturnCostService returnCosts;
    private com.cretas.aims.service.voucher.VoucherService voucherService;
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

    public record ApprovalFixture(WorkflowInstanceController controller,WorkflowEngineServiceImpl workflow,
                                  com.cretas.aims.service.voucher.VoucherService vouchers) {}

    public static ApprovalFixture approvalFixture(String factoryId,ApprovalWorkflowInstanceRepository instances,
            ApprovalHistoryRepository histories,OaActionIdempotencyLedgerRepository ledgers,
            com.cretas.aims.repository.UserRepository users, jakarta.persistence.EntityManager em,
            com.cretas.aims.repository.VoucherRepository voucherRepo) throws java.io.IOException {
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
        var canvas = ApprovalWorkflow.builder().id(UUID.randomUUID().toString()).factoryId(factoryId)
                .decisionType(DecisionType.INVENTORY_ADJUSTMENT_APPROVAL).name("成品成本")
                .nodesJson(om.writeValueAsString(nodes)).edgesJson(om.writeValueAsString(edges))
                .startNodeId("start").version(1).publishStatus("published").enabled(true).build();
        ApprovalWorkflowService definitions = new ApprovalWorkflowServiceImpl(null,om) {
            @Override public Optional<ApprovalWorkflow> getByIdForUpdate(String factory,String id) {
                return getById(factory,id);
            }
            @Override public Optional<ApprovalWorkflow> getById(String factory,String id) {
                return Optional.of(canvas).filter(c -> factoryId.equals(factory) && c.getId().equals(id));
            }
            @Override public Optional<ApprovalWorkflow> getActiveByDecisionType(String factory,DecisionType type) {
                return Optional.of(canvas).filter(c -> factoryId.equals(factory) && type==c.getDecisionType());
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
        var controller = new WorkflowInstanceController(workflow,definitions,users,mobile,null,null,null,null);
        ReflectionTestUtils.setField(controller,"oaActionIdempotencyService",new OaActionIdempotencyService(ledgers,em,om));
        var vouchers = new com.cretas.aims.service.voucher.impl.VoucherServiceImpl(
                voucherRepo,null,null,null,null,null,null,null,null,null,null);
        ReflectionTestUtils.setField(vouchers,"entityManager",em);
        return new ApprovalFixture(controller,workflow,vouchers);
    }

    @BeforeEach
    void setup() throws java.io.IOException {
        // The plan-cancellation fixture may already have committed the semi-cost tables.
        // Hibernate recreates the entity tables between contexts, dropping dependent views.
        if (!Boolean.TRUE.equals(jdbc.queryForObject(
                "select to_regclass('semi_cost_shipments') is not null",Boolean.class))) {
            String migration = new ClassPathResource("db/flyway/V20261215_6791__pending_semi_cost_entry.sql")
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            boolean tables = Boolean.TRUE.equals(jdbc.queryForObject(
                    "select to_regclass('pending_semi_cost_entries') is not null",Boolean.class));
            jdbc.execute(tables ? migration.substring(migration.indexOf("CREATE VIEW semi_cost_shipments AS")) : migration);
        }
        new ResourceDatabasePopulator(new ClassPathResource("db/flyway/V20261216_6858__pending_finished_cost.sql"))
                .execute(jdbc.getDataSource());
        new ResourceDatabasePopulator(new ClassPathResource("db/flyway/V20261216_6859__cost_period_policy.sql"))
                .execute(jdbc.getDataSource());
        var approval = approvalFixture(F,instances,histories,ledgers,users,em,voucherRepo);
        controller = approval.controller();
        var workflow = approval.workflow();
        var vouchers = approval.vouchers();
        voucherService = vouchers;
        costs = new PendingFinishedCostService(units,jdbc,em,users,permissions,workflow,
                new ProductionCostConsistency(em,null));
        ReflectionTestUtils.setField(costs,"vouchers",vouchers);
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

    private void configure(String mode, boolean freeze) {
        var user = users.findByIdAndFactoryId(actor.id(),F).orElseThrow();
        user.setRoleCode("factory_super_admin");
        em.flush();
        try {
            costs.configure(F,new CostPeriodPolicy(CostPeriodPolicy.Mode.valueOf(mode),freeze));
        } finally {
            user.setRoleCode("finance_manager");
            em.flush();
        }
    }

    @Test void policyTableRejectsRestatement() {
        assertThatThrownBy(() -> jdbc.update(
                "insert into cost_period_policy(factory_id,mode,updated_by) values(?,'B',7)",F))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class)
                .hasMessageContaining("cost_period_policy_mode_check");
    }

    @Test void policyAdminAndHistory() {
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            reject(() -> costs.configure(F,new CostPeriodPolicy(CostPeriodPolicy.Mode.C,false)),"FG_COST_POLICY_ADMIN");
            reject(() -> configure("B",false),"FG_COST_RESTATE_DISABLED");
            assertThat(jdbc.queryForObject("select count(*) from cost_period_policy_history where factory_id=?",Long.class,F)).isZero();
            configure("C",true);
            configure("C",true);
            configure("A",false);
            assertThat(jdbc.queryForList("""
                    select old_mode||new_mode from cost_period_policy_history where factory_id=? and changed_by=?
                    and changed_at is not null and old_freeze_pending<>new_freeze_pending order by id
                    """,String.class,F,actor.id())).containsExactly("AC","CA");
        }
    }

    private void reverseAndReclose(long reviewer) {
        var closing = new com.cretas.aims.service.finance.impl.CostCarryoverServiceImpl(
                deliveryItems,voucherService,voucherRepo,returnCosts);
        ReflectionTestUtils.setField(closing,"entityManager",em);
        jdbc.update("update accounting_periods set status='OPEN' where factory_id=?",F);
        var adjustmentId = jdbc.queryForObject(
                "select id from vouchers where factory_id=? and source_business_type='COST_ADJUSTMENT'",String.class,F);
        var adjustment = voucherRepo.findByIdAndFactoryIdAndDeletedAtIsNull(adjustmentId,F).orElseThrow();
        reject(() -> voucherService.voidVoucher(F,adjustmentId,"作废",reviewer),"COST_ADJUSTMENT_VOID_FORBIDDEN");
        reject(() -> ReflectionTestUtils.invokeMethod(voucherService,"reversePostedVoucher",adjustment,"冲销",reviewer),
                "COST_ADJUSTMENT_VOID_FORBIDDEN");
        flush();
        assertThat(jdbc.queryForObject("select status from vouchers where factory_id=? and id=?",String.class,F,adjustmentId))
                .isEqualTo("POSTED");
        assertThat(jdbc.queryForObject("select count(*) from vouchers where factory_id=? and original_voucher_id=?",
                Long.class,F,adjustmentId)).isZero();
        closing.reverseCostCarryover(F,2026,11,reviewer);
        flush();
        assertThat(jdbc.queryForObject("select status from vouchers where id='voucher858' and factory_id=?",String.class,F))
                .isEqualTo("REVERSED");
        var result = closing.carryCost(F,2026,11,reviewer);
        assertThat(result.totalCogs()).isZero();
        assertThat(result.missingItemCount()).isZero();
        assertThat(result.costedItemCount()).isOne();
        assertThat(jdbc.queryForObject("select sum(total_debit) from vouchers where factory_id=? and source_business_type='COST_ADJUSTMENT' and status='POSTED'",
                BigDecimal.class,F)).isEqualByComparingTo("12");
    }

    private void decide(String workflowId,long user,String action) {
        controller.executeAction(F,workflowId,"Bearer "+user,new WorkflowInstanceController.WorkflowActionRequest(
                action,"审核",UUID.randomUUID().toString(),"check"));
        flush();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"APPROVE","REJECT","SELF","B","C","ZERO","ORDER_ONLY","POSTED","PENDING_CLOSE","FREEZE_PENDING"})
    void closedShipmentOnlyRequestsApproval(String action) throws Exception {
        opening(null,null);
        ship();
        var reviewer = new com.cretas.aims.entity.User();
        reviewer.setUsername("reviewer");
        reviewer.setFactoryId(F);
        reviewer.setRoleCode("finance_manager");
        reviewer.setIsActive(true);
        reviewer.setPasswordHash("unused");
        em.persist(reviewer);
        close("ORDER_ONLY".equals(action) ? START.minusMonths(1) : START);
        if ("APPROVE".equals(action)) {
            costDocument("POSTED",F,START);
            jdbc.update("update vouchers set source_business_id=? where id='voucher858' and factory_id=?",
                    "cost-"+F+"-2026-11-cogs-r0",F);
        }
        if ("APPROVE".equals(action)) {
            var open = order(own,"open","30","0");
            open.setOrderDate(START.plusMonths(1));
            shipment(own,open,"open",START.plusMonths(1),orderItem(own,open,"3","10"),"3","10");
            flush();
        }
        // Only delivery_date is in November.
        jdbc.update("update batch_lineage_edges set event_time='2026-10-20' where factory_id=?",F);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var input = entry(costs.list(F).getFirst().version(),"ZERO".equals(action) ? "0.0001" : "6","盒");
            if ("B".equals(action)) {
                // Simulate a legacy row without weakening the migrated table's CHECK.
                jdbc.execute("CREATE TEMP TABLE cost_period_policy (LIKE cost_period_policy INCLUDING DEFAULTS) ON COMMIT DROP");
                jdbc.update("insert into cost_period_policy(factory_id,mode,updated_by) values(?,'B',7)",F);
                assertThat(costs.policy(F).mode()).isEqualTo(CostPeriodPolicy.Mode.A);
            }
            if ("C".equals(action)) {
                configure("C",false);
                reject(() -> costs.enter(F,own.batch(),input),"COST_REOPEN");
                return;
            }
            if (List.of("PENDING_CLOSE","POSTED","FREEZE_PENDING").contains(action)) {
                jdbc.update("update accounting_periods set status='PENDING_CLOSE' where factory_id=?",F);
                if ("POSTED".equals(action)) costDocument("POSTED",F,START);
                if ("FREEZE_PENDING".equals(action)) configure("A",true);
            }
            var result = costs.enter(F,own.batch(),input);
            if ("PENDING_CLOSE".equals(action)) {
                assertThat(result.workflowId()).isNull();
                assertThat(result.updatedBatches()).isOne();
                assertThat(service.summarize(F,START,END).getCost()).isEqualByComparingTo("12");
                return;
            }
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
            assertThat(instances.findById(result.workflowId()).orElseThrow().getContextJson())
                    .containsEntry("costMode","A").containsEntry("freezePending","FREEZE_PENDING".equals(action));
            if (List.of("APPROVE","FREEZE_PENDING").contains(action)) configure("C",false);
            String summary = ReflectionTestUtils.invokeMethod(controller,"buildBusinessSummary",
                    instances.findById(result.workflowId()).orElseThrow(),Map.of(),Map.of(),Map.of(),Map.of(),false,Map.of());
            assertThat(summary).contains(result.entryId(),"策略 A","当月补差");
            decide(result.workflowId(),reviewer.getId(),"REJECT".equals(action) ? "REJECT" : "APPROVE");
            var price = em.find(FinishedGoodsBatch.class,own.batch()).getUnitCost();
            if (!"REJECT".equals(action)) {
                var month = java.time.YearMonth.now(java.time.ZoneId.of("Asia/Shanghai"));
                if ("ZERO".equals(action)) {
                    assertThat(price).isEqualByComparingTo("0.0001");
                    assertThat(jdbc.queryForObject("select amount from cost_period_adjustments where factory_id=? and entry_id=? and voucher_id is null",
                            BigDecimal.class,F,result.entryId())).isZero();
                    assertThat(jdbc.queryForObject("select count(*) from vouchers where factory_id=?",Long.class,F)).isZero();
                    return;
                }
                if ("ORDER_ONLY".equals(action)) {
                    assertThat(pending.findPendingShipmentLinesByOrderDate(F,START.minusDays(7),END).getFirst().adjustedMonth())
                            .isEqualTo(month.toString());
                    assertThat(service.summarize(F,START,END).getCost()).isEqualByComparingTo("12");
                    return;
                }
                assertThat(jdbc.queryForObject("""
                        SELECT v.total_debit FROM cost_period_adjustments a JOIN vouchers v ON v.factory_id=a.factory_id
                          AND v.id=a.voucher_id AND v.voucher_date=a.posting_date
                        WHERE a.factory_id=? AND a.entry_id=? AND a.original_month=? AND v.status='POSTED'
                          AND v.total_credit=v.total_debit AND to_char(v.voucher_date,'YYYY-MM')=?
                        """,BigDecimal.class,F,result.entryId(),START,month.toString())).isEqualByComparingTo("12");
                assertThat(price).isEqualByComparingTo("6");
                assertThat(service.summarize(F,START,END).getCost()).isNull();
                if ("APPROVE".equals(action)) {
                    assertThat(service.summarize(F,START.plusMonths(1),END.plusMonths(1)).getCost())
                            .isEqualByComparingTo("18");
                    assertThat(jdbc.queryForObject("select cost_unit_price from sales_order_items where sales_order_id=?",
                            BigDecimal.class,F+"-open")).isEqualByComparingTo("6");
                }
                assertThat(service.generate(F,START,END).getRows().getFirst().getSources().getFirst()
                        .getUnavailableReason()).contains(month.getYear()+"年"+month.getMonthValue()+"月");
                assertThat(smartBi().get("pending_count").toString()).isEqualTo("1");
                assertThat(jdbc.queryForObject("select cost_unit_price from sales_order_items where sales_order_id=?",
                        BigDecimal.class,F+"-opening")).isEqualByComparingTo("99");
                if ("APPROVE".equals(action)) {
                    var reports = new com.cretas.aims.controller.finance.FinanceReportController(null, incomeStatements, null, service);
                    var access = mock(StatementAmountAccess.class);
                    ReflectionTestUtils.setField(reports, "statementAmountAccess", access);
                    when(access.canView(F, null)).thenReturn(true);
                    when(incomeStatements.generate(F,2026,11,2026,11,null))
                            .thenReturn(new com.cretas.aims.dto.finance.report.IncomeStatementDTO());
                    assertThat(reports.incomeStatement(F,2026,11,2026,11).getBody().getData().getCostAdjustmentMessage())
                            .isEqualTo(service.generate(F,START,END).getRows().getFirst().getSources().getFirst().getUnavailableReason());
                    assertThat(service.costAdjustmentMessage("OTHER",START,END)).isNull();
                    assertThat(service.costAdjustmentMessage(F,START.minusMonths(1),START.minusDays(1))).isNull();
                    reverseAndReclose(reviewer.getId());
                }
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

    @Autowired ReturnOrderRepository returns;
    @Autowired ReturnOrderItemRepository returnItems;
    @Autowired SalesOrderItemRepository salesItems;
    @Autowired SalesDeliveryRecordRepository deliveries;
    @Autowired com.cretas.aims.repository.sales.SalesDeliveryItemBatchAllocationRepository allocations;

    private WarehouseResolver warehouse() {
        var resolver = mock(WarehouseResolver.class);
        when(resolver.resolveFinishedGoodsId(F)).thenReturn(F+"-warehouse");
        when(resolver.resolveWorkshopId(F)).thenReturn(F+"-warehouse");
        return resolver;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"open","closed","planned","pending","override"})
    void salesReturn(String scenario) {
        var source = em.find(FinishedGoodsBatch.class,own.batch());
        if (scenario.equals("planned") || scenario.equals("pending")) source.setUnitCost(null);
        if (scenario.equals("planned")) source.setProductionPlanId("plan");
        var original = order(own,"sale","20","0");
        var item = orderItem(own,original,"2","10");
        var delivery = shipment(own,original,"sale",START.minusDays(1),item,"2","10");
        flush();
        var allocation = new com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation();
        allocation.setId("allocation");
        allocation.setFactoryId(F);
        allocation.setDeliveryItemId(jdbc.queryForObject("select cast(id as text) from sales_delivery_items where delivery_record_id=?",String.class,delivery.getId()));
        allocation.setFinishedGoodsBatchId(source.getId());
        allocation.setBatchNumber(source.getBatchNumber());
        allocation.setUnit("盒");
        allocation.setAllocatedQty(BigDecimal.valueOf(2));
        em.persist(allocation);
        var ret = new ReturnOrder();
        ret.setFactoryId(F);
        ret.setReturnNumber("RT");
        ret.setReturnType(com.cretas.aims.entity.enums.ReturnType.SALES_RETURN);
        ret.setStatus(com.cretas.aims.entity.enums.ReturnOrderStatus.FINANCE_APPROVED);
        ret.setSourceOrderId(original.getId());
        ret.setCounterpartyId(own.customer());
        ret.setReturnDate(START);
        ret.setCreatedBy(actor.id());
        ret.setApprovedBy(actor.id());
        ret.setTotalAmount(BigDecimal.valueOf(20));
        em.persist(ret);
        var line = new ReturnOrderItem();
        line.setReturnOrderId(ret.getId());
        line.setProductTypeId(own.product());
        line.setSourceFinishedGoodsBatchId(source.getId());
        line.setBatchNumber(source.getBatchNumber());
        line.setQuantity(BigDecimal.valueOf(2));
        line.setUnitPrice(BigDecimal.TEN);
        em.persist(line);
        flush();
        var svc = new ReturnOrderServiceImpl(returns,returnItems,mock(ArApService.class),event -> {});
        ReflectionTestUtils.setField(svc,"entityManager",em);
        ReflectionTestUtils.setField(svc,"warehouseResolver",warehouse());
        ReflectionTestUtils.setField(svc,"finishedGoodsBatchRepository",batches);
        ReflectionTestUtils.setField(svc,"finishedGoodsInboundLedger",new FinishedGoodsInboundLedgerService(ledger));
        ReflectionTestUtils.setField(svc,"inboundCosts",costs);
        ReflectionTestUtils.setField(svc,"unitContractService",units);
        ReflectionTestUtils.setField(svc,"salesOrderItemRepository",salesItems);
        ReflectionTestUtils.setField(svc,"salesDeliveryRecordRepository",deliveries);
        ReflectionTestUtils.setField(svc,"salesDeliveryItemBatchAllocationRepository",allocations);
        ReflectionTestUtils.setField(svc,"accountingPeriodService",mock(AccountingPeriodService.class));
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            if ("override".equals(scenario)) {
                reject(() -> svc.completeReturnOrder(F,ret.getId(),Map.of(line.getId(),
                        new com.cretas.aims.service.inventory.ReturnOrderService.InboundCost(BigDecimal.ONE,"D"))),"FG_COST_KNOWN");
                return;
            }
            if ("closed".equals(scenario)) close(java.time.LocalDate.now());
            svc.completeReturnOrder(F,ret.getId());
            flush();
            var returned = batches.findByFactoryIdAndBatchNumber(F,"RTN-RT-1").orElseThrow();
            if (source.getUnitCost()==null) {
                assertWaiting(returned.getId(),source.getId());
                return;
            }
            assertShipment(returned,"closed".equals(scenario),"6");
        }
    }

    private void assertWaiting(String id,String source) {
        assertThat(costs.waiting(F)).anyMatch(w -> id.equals(w.stockId()) && source.equals(w.sourceId()));
        assertThat(costs.list(F)).noneMatch(p -> id.equals(p.stockId()));
        reject(() -> costs.enter(F,id,entry(0,"7","盒")),"FG_COST_STALE");
    }

    private void assertShipment(FinishedGoodsBatch batch,boolean closed,String expected) {
        own = new Tenant(F,own.user(),own.customer(),own.product(),batch.getId());
        ship();
        if (closed) {
            assertThat(batch.getUnitCost()).isNull();
            assertThat(service.generate(F,START,END).getRows().getFirst().getCost()).isNull();
            assertThat(jdbc.queryForObject("select unit_cost from pending_finished_cost_entries where factory_id=? and batch_id=? and workflow_id is not null",
                    BigDecimal.class,F,batch.getId())).isEqualByComparingTo(expected);
            assertThat(jdbc.queryForObject("select count(*) from pending_finished_cost_effects",Integer.class)).isZero();
        } else {
            assertThat(batch.getUnitCost()).isEqualByComparingTo(expected);
            assertThat(service.generate(F,START,END).getRows().getFirst().getCost())
                    .isEqualByComparingTo(new BigDecimal(expected).multiply(BigDecimal.valueOf(2)));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void transferWaiting(boolean planned) {
        tenant(OTHER);
        var source = em.find(FinishedGoodsBatch.class,own.batch());
        source.setUnitCost(null);
        if (planned) source.setProductionPlanId("plan");
        var target = batch(own,"target","1");
        target.setUnitCost(null);
        var transfer = new InternalTransfer();
        transfer.setId("T");
        transfer.setTransferNumber("T");
        transfer.setTransferType(com.cretas.aims.entity.enums.TransferType.HQ_TO_BRANCH);
        transfer.setSourceFactoryId(F);
        transfer.setTargetFactoryId(F);
        transfer.setTransferDate(START);
        em.persist(transfer);
        var item = new InternalTransferItem();
        item.setTransferId(transfer.getId());
        item.setItemType(com.cretas.aims.entity.enums.TransferItemType.FINISHED_GOODS);
        item.setSourceBatchId(source.getId());
        item.setTargetBatchId(target.getId());
        item.setQuantity(BigDecimal.TEN);
        item.setUnit("盒");
        em.persist(item);
        flush();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            assertWaiting(target.getId(),source.getId());
            assertThat(costs.list(F)).hasSize(planned ? 0 : 1);
            reject(() -> costs.inherit(F,target.getId()),"FG_COST_STALE");
            jdbc.update("update finished_goods_batches set unit_cost=8 where factory_id=? and id=?",F,source.getId());
            // A transfer from another factory must never resolve to a local batch, even with a matching ID.
            jdbc.update("update internal_transfers set source_factory_id=? where id='T' and target_factory_id=?",OTHER,F);
            assertThat(costs.waiting(F).getFirst().ready()).isFalse();
            reject(() -> costs.inherit(F,target.getId()),"FG_COST_STALE");
            jdbc.update("update internal_transfers set source_factory_id=? where id='T' and target_factory_id=?",F,F);
            assertThat(costs.waiting(F).getFirst().ready()).isTrue();
            assertThat(costs.inherit(F,target.getId()).updatedBatches()).isOne();
            assertThat(costs.waiting(F)).isEmpty();
            assertThat(jdbc.queryForObject("select unit_cost from finished_goods_batches where factory_id=? and id=?",
                    BigDecimal.class,F,target.getId())).isEqualByComparingTo("8");
        }
    }

    @Test void otherFactoryOrderNotRepriced() {
        opening(null,null);
        var other = tenant(OTHER);
        var foreign = order(other,"sale","20","0");
        var item = orderItem(other,foreign,"2","10");
        item.setCostUnitPrice(BigDecimal.TEN);
        shipment(own,foreign,"bad",START,item,"2","10");
        flush();
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            costs.enter(F,own.batch(),entry(costs.list(F).getFirst().version(),"6","盒"));
            assertThat(em.find(SalesOrderItem.class,item.getId()).getCostUnitPrice()).isEqualByComparingTo("10");
        }
    }

    @Test void orchestratorConvertsActualQuantity() {
        var product = products.findById(own.product()).orElseThrow();
        product.setUnit("盒");
        product.setGramsPerUnit(BigDecimal.valueOf(250));
        var production = new com.cretas.aims.entity.ProductionBatch();
        production.setFactoryId(F);
        production.setProductTypeId(own.product());
        production.setId(858L);
        production.setBatchNumber("P858");
        production.setUnit("kg");
        production.setActualQuantity(BigDecimal.valueOf(2));
        production.setGoodQuantity(null);
        production.setUnitCost(BigDecimal.TEN);
        var svc = mock(com.cretas.aims.service.orchestration.SupplyChainOrchestrator.class,CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(svc,"finishedGoodsBatchRepository",batches);
        ReflectionTestUtils.setField(svc,"productTypeRepository",products);
        ReflectionTestUtils.setField(svc,"warehouseResolver",warehouse());
        ReflectionTestUtils.setField(svc,"finishedGoodsInboundLedger",new FinishedGoodsInboundLedgerService(ledger));
        ReflectionTestUtils.setField(svc,"disciplinePolicy",com.cretas.aims.service.discipline.DisciplineFixtures.policy(
                Map.of(com.cretas.aims.service.canvas.ThresholdKeys.PRODUCTION_COMPLETION_REQUIRE_SETTLEMENT,"0")));
        ReflectionTestUtils.setField(svc,"batchConsumptionService",mock(com.cretas.aims.service.BatchConsumptionService.class));
        // Keep the real PG writes inside this fixture's rollback boundary.
        ReflectionTestUtils.setField(svc,"transactionManager",mock(org.springframework.transaction.PlatformTransactionManager.class));
        svc.onBatchCompleted(new com.cretas.aims.event.BatchCompletedEvent(this,production));
        flush();
        var output = em.find(FinishedGoodsBatch.class,jdbc.queryForObject(
                "select id from finished_goods_batches where factory_id=? and batch_number like 'FG-AUTO-%'",String.class,F));
        assertThat(output.getProducedQuantity()).isEqualByComparingTo("8");
        assertThat(output.getUnitCost()).isEqualByComparingTo("2.5");
    }

    @Autowired com.cretas.aims.repository.outsource.OutsourceOrderRepository outsourceOrders;
    @Autowired com.cretas.aims.repository.outsource.OutsourceOrderLineRepository outsourceLines;
    @Autowired com.cretas.aims.repository.outsource.OutsourceMovementRepository movements;
    @Autowired com.cretas.aims.repository.MaterialBatchRepository materials;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void outsourceReceipt(boolean closed) {
        var order = new OutsourceOrder();
        order.setId("O");
        order.setFactoryId(F);
        order.setOrderNo("OS858");
        order.setSupplierId("supplier");
        order.setStatus(OutsourceOrder.Status.RELEASED);
        order.setCreatedBy(actor.id());
        em.persist(order);
        var line = new OutsourceOrderLine();
        line.setId("L");
        line.setOrderId("O");
        line.setLineNo(1);
        line.setFactoryId(F);
        line.setOutsourceType(OutsourceOrderLine.OutsourceType.WHOLE);
        line.setOutputKind(OutsourceOrderLine.OutputKind.FINISHED);
        line.setProductTypeId(own.product());
        line.setUnit("盒");
        line.setPlannedQuantity(BigDecimal.TEN);
        line.setUnitFee(BigDecimal.ZERO);
        line.setReworkPendingQuantity(BigDecimal.valueOf(2));
        em.persist(line);
        var material = new com.cretas.aims.entity.RawMaterialType();
        material.setId("material");
        material.setFactoryId(F);
        material.setCode("M858");
        material.setName("原料");
        material.setUnit("kg");
        em.persist(material);
        var raw = new com.cretas.aims.entity.MaterialBatch();
        raw.setId("raw");
        raw.setBatchNumber("RAW858");
        raw.setFactoryId(F);
        raw.setWarehouseId(F+"-warehouse");
        raw.setMaterialTypeId("material");
        raw.setSourceDocType("OUTSOURCE_ISSUE");
        raw.setSourceDocId("L");
        raw.setQuantityUnit("kg");
        raw.setReceiptQuantity(BigDecimal.TEN);
        raw.setReceiptDate(START);
        raw.setCreatedBy(actor.id());
        raw.setUnitPrice(null);
        em.persist(raw);
        var original = em.find(FinishedGoodsBatch.class,own.batch());
        original.setUnitCost(null);
        for (var kind : List.of(OutsourceMovement.Type.RECEIVE,OutsourceMovement.Type.CONSUME,OutsourceMovement.Type.GOODS_RETURN)) {
            var mv = new OutsourceMovement();
            mv.setId(kind.name());
            mv.setFactoryId(F);
            mv.setOrderId("O");
            mv.setLineId("L");
            mv.setMovementType(kind);
            mv.setBizDate(START.minusDays(1));
            mv.setQuantity(BigDecimal.valueOf(2));
            mv.setUnit("盒");
            mv.setCreatedBy(actor.id());
            if (kind==OutsourceMovement.Type.RECEIVE) mv.setTargetBatchId(original.getId());
            if (kind==OutsourceMovement.Type.GOODS_RETURN) mv.setSourceBatchId(original.getId());
            if (kind==OutsourceMovement.Type.CONSUME) {
                mv.setSourceBatchId(raw.getId());
                mv.setParentMovementId("RECEIVE");
            }
            em.persist(mv);
        }
        flush();
        var qc = mock(com.cretas.aims.service.quality.release.QcInspectionPolicy.class);
        when(qc.finishedGoodsStatusForOutput(eq(F),anyString(),isNull(),anyString(),any(String[].class)))
                .thenReturn("AVAILABLE");
        var svc = spy(new OutsourceService(outsourceOrders,outsourceLines,movements,materials,batches,
                mock(com.cretas.aims.repository.MaterialConsumptionRepository.class),null,null,products,null,null,null,
                warehouse(),qc,null,null,mock(com.cretas.aims.service.lineage.LineageEdgeRecorder.class)));
        doReturn(null).when(svc).detail(F,"O");
        ReflectionTestUtils.setField(svc,"inboundCosts",costs);
        ReflectionTestUtils.setField(svc,"finishedGoodsInboundLedger",new FinishedGoodsInboundLedgerService(ledger));
        if (closed) close(START);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            svc.receive(F,"O","L",new ReceiveRequest("receipt",START,BigDecimal.valueOf(6),BigDecimal.valueOf(3),
                    List.of(new BatchQuantity("raw",BigDecimal.ONE)),BigDecimal.valueOf(5),BigDecimal.valueOf(7),
                    BigDecimal.valueOf(9),"OS-DOC"),actor.id());
            flush();
            var rows = jdbc.queryForList("""
                    select b.id,b.produced_quantity,b.unit_cost,b.status,a.unit_cost requested,a.workflow_id
                    from finished_goods_batches b join pending_finished_cost_entries a on a.batch_id=b.id and a.factory_id=b.factory_id
                    where b.factory_id=? and a.document_ref='OS-DOC' order by b.produced_quantity desc
                    """,F);
            assertThat(rows).hasSize(3);
            for (int i=0;i<3;i++) {
                var row = rows.get(i);
                String expected = List.of("5","7","9").get(i);
                assertThat(((BigDecimal)row.get("produced_quantity")).intValueExact()).isEqualTo(4-i);
                assertThat(row.get("status")).isEqualTo(i==1 ? "DEFECTIVE" : "AVAILABLE");
                assertThat((BigDecimal)row.get("requested")).isEqualByComparingTo(expected);
                if (closed) {
                    assertThat(row.get("unit_cost")).isNull();
                    assertThat(row.get("workflow_id")).isNotNull();
                } else assertThat((BigDecimal)row.get("unit_cost")).isEqualByComparingTo(expected);
            }
            assertShipment(em.find(FinishedGoodsBatch.class,rows.getFirst().get("id")),closed,"5");
        }
    }

    private void costDocument(String scenario,String factory,java.time.LocalDate date) {
        if (scenario.equals("INCOME_STATEMENT") || scenario.equals("SEQUENTIAL_LEDGER")) {
            jdbc.update("""
                    INSERT INTO voucher_export_records(id,factory_id,export_type,period_start,period_end,row_count,exported_by,created_at,updated_at)
                    VALUES ('export858',?,?,?,?,1,7,now(),now())
                    """,factory,scenario,date,date);
            return;
        }
        String state = switch (scenario) {
            case "VOID","REVERSED","DRAFT" -> scenario;
            default -> "POSTED";
        };
        jdbc.update("""
                INSERT INTO vouchers(id,factory_id,voucher_number,voucher_type,voucher_date,source_business_type,
                      source_business_id,total_debit,total_credit,status,created_at,updated_at)
                VALUES ('voucher858',?,'V858',?,?,'COST_CARRYOVER','cost-858',10,10,?,now(),now())
                """,scenario.equals("OTHER") ? "OTHER858" : factory,
                scenario.equals("REVENUE") ? "SALES_RECEIPT" : "COST_CARRYOVER",date,state);
        if (scenario.equals("REVERSED")) {
            jdbc.update("""
                    INSERT INTO vouchers(id,factory_id,voucher_number,voucher_type,voucher_date,source_business_type,
                          source_business_id,total_debit,total_credit,status,original_voucher_id,created_at,updated_at)
                    VALUES ('mirror858',?,'R858','COST_CARRYOVER',?,'VOUCHER_REVERSAL','voucher858',10,10,'POSTED','voucher858',now(),now())
                    """,factory,date);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"POSTED","VOID","REVERSED","DRAFT","OTHER","REVENUE","INCOME_STATEMENT","SEQUENTIAL_LEDGER"})
    void postedFinished(String scenario) {
        opening(null,null);
        ship();
        costDocument(scenario,F,START);
        try (var ignored = AuthenticatedActor.trustedAsyncScope(actor)) {
            var result = costs.enter(F,own.batch(),entry(costs.list(F).getFirst().version(),"6","盒"));
            boolean frozen = List.of("POSTED","INCOME_STATEMENT","SEQUENTIAL_LEDGER").contains(scenario);
            assertThat(result.updatedBatches()).isEqualTo(frozen ? 0 : 1);
            assertThat(result.workflowId()!=null).isEqualTo(frozen);
            assertThat(jdbc.queryForObject("select cost_unit_price from sales_order_items where sales_order_id=?",
                    BigDecimal.class,F+"-opening")).isEqualByComparingTo(frozen ? "99" : "6");
            if (frozen) assertThat(em.find(FinishedGoodsBatch.class,own.batch()).getUnitCost()).isNull();
        }
    }

    private void reject(Runnable call,String code) {
        assertThatThrownBy(call::run).isInstanceOfSatisfying(BusinessException.class, ex -> {
            assertThat(ex.getErrorCode()).isEqualTo(code);
            assertThat(ex.getActionHint()).isNotBlank();
        });
    }
}
