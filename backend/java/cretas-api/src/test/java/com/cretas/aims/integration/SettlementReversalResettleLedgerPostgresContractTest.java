package com.cretas.aims.integration;

import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;

import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.dto.production.ProductionSettlementRequest;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ReportReversalLog;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.NotificationService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.inventory.impl.FinishedGoodsFeedServiceImpl;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.quality.release.QcInspectionPolicy;
import com.cretas.aims.service.production.SecondaryPlanFeedService;
import com.cretas.aims.service.production.SettlementSemiStockingService;
import com.cretas.aims.service.reversal.ReportReversalService;
import com.cretas.aims.service.reversal.ReversalConsumptionCleanupService;
import com.cretas.aims.service.reversal.impl.ReportReversalServiceImpl;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.service.wip.impl.WipInventoryServiceImpl;
import com.cretas.aims.utils.ExcelUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * N1 (2026-11-09) 真 PostgreSQL + 真 Hibernate + 真入口: 结单 → 撤回 → (改) → 再结单, 来源库存守恒。
 *
 * <p>结单按逐道录入行扣常驻半成品/成品投料; 撤回以前只还结单消耗行、被撤那一道提交时扣的料和入库明细,
 * 没撤的那几道的投料在重结时再扣一次, 被撤那一道结单时扣的量随行软删找不回。这里走真实的
 * {@code settleProduction} 与 {@code submitReversal/executeReversal}, 每一步之后核账:
 * <pre>
 *   半成品: 已消耗 + 余额 = 期初产出; 已消耗 = Σ出库流水 − Σ还回流水 = 当前有效投料之和
 *   成品:   在库产出 + 当前有效投料之和 = 期初产出
 * </pre>
 * 开关同 {@link SecondaryHoldPostgresContractTest}, 跑在 postgres-reversal-concurrency 车道。
 */
@SpringBootTest(classes = SettlementReversalResettleLedgerPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=8"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class SettlementReversalResettleLedgerPostgresContractTest {

    private static final String F = "N1-PG";
    private static final Long OPERATOR = 7L;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({FinishedGoodsRecallGuard.class, QcInspectionPolicy.class,
            com.cretas.aims.service.inventory.FinishedGoodsReservationLock.class,
            ProductionPlanServiceImpl.class, WipInventoryServiceImpl.class, SecondaryPlanFeedService.class,
            SettlementSemiStockingService.class, FinishedGoodsFeedServiceImpl.class,
            ReportReversalServiceImpl.class, ReversalConsumptionCleanupService.class,
            com.cretas.aims.service.yield.impl.InterimSettleServiceImpl.class,
            com.cretas.aims.service.yield.impl.InterimSettleReversalServiceImpl.class,
            com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService.class})
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password",
                () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @MockBean ProductionPlanMapper planMapper;
    @MockBean SchedulingService schedulingService;
    @MockBean ExcelUtil excelUtil;
    @MockBean InventoryLowStockEventPublisher lowStockEvents;
    @MockBean ProductFamilyResolver familyResolver;
    @MockBean UnitContractService unitContractService;
    @MockBean IntermediateOwnershipGuard ownershipGuard;
    @MockBean com.cretas.aims.service.workprocess.WorkProcessTaskService workProcessTaskService;
    @MockBean com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope processSecretLlmCostScope;
    @MockBean com.cretas.aims.service.finance.ProductionCostConsistency productionCostConsistency;
    @MockBean com.cretas.aims.service.finance.ReturnedCostSynchronizationService returnedCostSynchronizationService;
    @MockBean NotificationService notificationService;
    @MockBean PermissionService permissionService;
    @MockBean UserRepository userRepository;
    @MockBean com.cretas.aims.service.factory.WarehouseResolver warehouseResolver;
    @MockBean com.cretas.aims.service.processentry.ClerkProcessEntryService clerkProcessEntryService;

    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired ProductionPlanService planService;
    @Autowired ReportReversalService reversalService;
    @Autowired ProductionPlanRepository plans;
    @Autowired ProductionBatchRepository batches;
    @Autowired SemiFinishedInventoryRepository wips;
    @Autowired FinishedGoodsBatchRepository finishedGoods;
    @Autowired ProcessSheetRowRepository rows;
    @Autowired com.cretas.aims.repository.ProductionInterimSettlementRepository interimSessions;
    @Autowired com.cretas.aims.service.yield.InterimSettleService interimSettle;
    @Autowired com.cretas.aims.service.yield.InterimSettleReversalService undoInterim;

    private TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        actorScope = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER, OPERATOR, F, "operator"));
        tx = new TransactionTemplate(transactionManager);
        jdbc.execute("DO $$ DECLARE r record; BEGIN "
                + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = 'public'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
        when(ownershipGuard.ofClerkAnchor(any(), any())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(ownershipGuard.ofProductionBatch(any(), any())).thenReturn(IntermediateOwnershipGuard.Owner.COMPANY);
        when(permissionService.hasPermission(any(), anyString())).thenReturn(true);
        when(userRepository.findByIdAndFactoryId(any(), anyString())).thenReturn(Optional.of(new User()));
        when(warehouseResolver.resolveFinishedGoodsId(any())).thenReturn("WH");
        when(warehouseResolver.resolveWorkshopId(any())).thenReturn("WH");
        when(clerkProcessEntryService.resolveLaborRate(any(), any())).thenReturn(BigDecimal.ZERO);
        when(clerkProcessEntryService.computeLaborCost(any(), any())).thenReturn(BigDecimal.ZERO);
    }

    private com.cretas.aims.security.AuthenticatedActor.ActorScope actorScope;

    @org.junit.jupiter.api.AfterEach
    void clearActor() { actorScope.close(); }

    @Test
    void manualOverrideRejectsUnprivilegedAndCollidingPlatformActors() {
        long before = jdbc.queryForObject("select count(*) from production_settlements", Long.class);
        when(permissionService.hasPermission(any(), anyString())).thenReturn(false);
        assertThatThrownBy(() -> planService.settleProduction(F, "denied", settleRequest("denied"), OPERATOR))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("SETTLEMENT_MANUAL_OVERRIDE_FORBIDDEN"));
        when(permissionService.hasPermission(any(), anyString())).thenReturn(true);
        var platform = new com.cretas.aims.security.AuthenticatedActor(com.cretas.aims.security.AuthenticatedActorType.PLATFORM_ADMIN, OPERATOR, F, "platform_admin");
        try (var ignored = com.cretas.aims.security.AuthenticatedActor.trustedAsyncScope(platform)) {
            assertThatThrownBy(() -> planService.settleProduction(F, "denied", settleRequest("collision"), OPERATOR))
                    .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo("SETTLEMENT_MANUAL_OVERRIDE_FORBIDDEN"));
        }
        assertThat(jdbc.queryForObject("select count(*) from production_settlements", Long.class)).isEqualTo(before);
    }

    /** 一张计划: 第 1 道 (在制批次 W1) 投常驻半成品 10; 第 2 道 (正式批次 B, 出成品) 投半成品 30 + 成品 20。 */
    private record Fixture(String planId, Long stepOneBatchId, Long finalBatchId, Long semiId, String semiNo,
                           String finishedNo, Long stepOneRowId, Long finalRowId) {
    }

    private Fixture fixture(boolean withStepOne) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        return tx.execute(state -> {
            SemiFinishedInventory semi = wips.save(SemiFinishedInventory.builder()
                    .factoryId(F).intermediateBatchNo("SRC-" + suffix).productTypeId("SEMI-1").unit("kg")
                    .producedQuantity(new BigDecimal("100")).consumedQuantity(BigDecimal.ZERO)
                    .availableQuantity(new BigDecimal("100")).processOrder(1)
                    .status(SemiFinishedInventory.Status.AVAILABLE).build());

            FinishedGoodsBatch fg = new FinishedGoodsBatch();
            fg.setFactoryId(F);
            fg.setBatchNumber("FGSRC-" + suffix);
            fg.setProductTypeId("FG-OLD");
            fg.setProducedQuantity(new BigDecimal("50"));
            fg.setUnit("kg");
            fg.setWarehouseId("WH");
            fg.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
            finishedGoods.save(fg);

            ProductionPlan plan = new ProductionPlan();
            plan.setId("PLAN-N1-" + suffix);
            plan.setFactoryId(F);
            plan.setPlanNumber("N1-" + suffix);
            plan.setProductTypeId("FG-1");
            plan.setPlannedQuantity(new BigDecimal("100"));
            plan.setPlannedUnit("kg");
            plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
            plan.setCreatedBy(OPERATOR);
            plans.save(plan);

            Long stepOneBatchId = null;
            Long stepOneRowId = null;
            if (withStepOne) {
                ProductionBatch w1 = batch(plan.getId(), "CLK-W-" + suffix, "CLERK_WIP");
                stepOneBatchId = w1.getId();
                stepOneRowId = rows.save(row(plan.getId(), w1, 1, "step1-" + suffix, false,
                        List.of(semiFeed(semi.getIntermediateBatchNo(), "10")))).getId();
            }
            ProductionBatch fin = batch(plan.getId(), "CLK-B-" + suffix, "REGULAR");
            Long finalRowId = rows.save(row(plan.getId(), fin, 2, "step2-" + suffix, true,
                    List.of(semiFeed(semi.getIntermediateBatchNo(), "30"),
                            finishedFeed(fg.getBatchNumber(), "20")))).getId();
            return new Fixture(plan.getId(), stepOneBatchId, fin.getId(), semi.getId(),
                    semi.getIntermediateBatchNo(), fg.getBatchNumber(), stepOneRowId, finalRowId);
        });
    }

    private ProductionBatch batch(String planId, String number, String type) {
        ProductionBatch batch = new ProductionBatch();
        batch.setFactoryId(F);
        batch.setBatchNumber(number);
        batch.setProductTypeId("FG-1");
        batch.setQuantity(new BigDecimal("90"));
        batch.setUnit("kg");
        batch.setStatus(ProductionBatchStatus.IN_PROGRESS);
        batch.setProductionPlanId(planId);
        batch.setBatchType(type);
        return batches.save(batch);
    }

    private static ProcessSheetRowRequest.UpstreamRef semiFeed(String batchNo, String kg) {
        ProcessSheetRowRequest.UpstreamRef ref = new ProcessSheetRowRequest.UpstreamRef();
        ref.setSourceBatchNumber(batchNo);
        ref.setFeedQuantityKg(new BigDecimal(kg));
        ref.setSemiFinished(true);
        return ref;
    }

    private static ProcessSheetRowRequest.UpstreamRef finishedFeed(String batchNo, String kg) {
        ProcessSheetRowRequest.UpstreamRef ref = new ProcessSheetRowRequest.UpstreamRef();
        ref.setSourceBatchNumber(batchNo);
        ref.setFeedQuantityKg(new BigDecimal(kg));
        ref.setFinishedGoods(true);
        return ref;
    }

    private static ProcessSheetRow row(String planId, ProductionBatch batch, int order, String clientRowId,
                                       boolean finished, List<ProcessSheetRowRequest.UpstreamRef> feeds) {
        ProcessSheetRowRequest req = new ProcessSheetRowRequest();
        req.setClientRowId(clientRowId);
        req.setProcessCode("step" + order);
        req.setProcessOrder(order);
        req.setProductTypeId(batch.getProductTypeId());
        req.setFinished(finished);
        req.setOutputQuantity(new BigDecimal("90"));
        req.setUnit("kg");
        req.setUpstreamSources(new ArrayList<>(feeds));
        ProcessSheetRow row = new ProcessSheetRow();
        row.setFactoryId(F);
        row.setPlanId(planId);
        row.setProcessCode("step" + order);
        row.setProcessOrder(order);
        row.setClientRowId(clientRowId);
        row.setBatchId(batch.getId());
        row.setBatchNumber(batch.getBatchNumber());
        row.setRowStatus("SAVED");
        row.setSubmissionStatus(ProcessSheetRow.SUBMISSION_SUBMITTED);
        try {
            row.setRowPayload(JSON.writeValueAsString(req));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return row;
    }

    private static ProductionSettlementRequest settleRequest(String key) {
        return ProductionSettlementRequest.builder()
                .confirm(true)
                .manualOverride(true)
                .manualOverrideReason("N1 守恒测试")
                .idempotencyKey(key)
                .actualFinishedQuantity(new BigDecimal("90"))
                .actualSemiFinishedQuantity(BigDecimal.ZERO)
                .rawMaterialConsumptions(new ArrayList<>())
                .semiFinishedConsumptions(new ArrayList<>())
                .materialVarianceReason("无原料领用")
                .laborDeferredReason("工时稍后补录")
                .laborSegments(new ArrayList<>())
                .build();
    }

    private void settle(Fixture f, String key) {
        planService.settleProduction(F, f.planId(), settleRequest(key), OPERATOR);
    }

    private Long reverseFinalStep(Fixture f) {
        ReportReversalLog log = reversalService.submitReversal(F, f.finalBatchId(), OPERATOR, "改报工");
        if (log.getStatus() != ReportReversalLog.ReversalStatus.DONE) {
            reversalService.executeReversal(log.getId(), F);
        }
        return log.getId();
    }

    private BigDecimal semiConsumed(Fixture f) {
        return jdbc.queryForObject("select consumed_quantity from semi_finished_inventory where id = ?",
                BigDecimal.class, f.semiId());
    }

    private BigDecimal finishedProduced(Fixture f) {
        return jdbc.queryForObject("select produced_quantity from finished_goods_batches where batch_number = ? "
                + "and factory_id = ?", BigDecimal.class, f.finishedNo(), F);
    }

    /** 每一步之后的守恒: 期初 100 半成品 / 50 成品, 当前有效投料 semiOut / fgOut。 */
    private void assertConserved(Fixture f, String step, String semiOut, String fgOut) {
        BigDecimal produced = jdbc.queryForObject("select produced_quantity from semi_finished_inventory where id = ?",
                BigDecimal.class, f.semiId());
        BigDecimal consumed = semiConsumed(f);
        BigDecimal available = jdbc.queryForObject("select available_quantity from semi_finished_inventory where id = ?",
                BigDecimal.class, f.semiId());
        BigDecimal ledgerOut = jdbc.queryForObject("select coalesce(sum(-quantity), 0) from semi_finished_inventory_transactions "
                + "where semi_finished_id = ? and txn_type = 'OUT'", BigDecimal.class, f.semiId());
        BigDecimal ledgerBack = jdbc.queryForObject("select coalesce(sum(quantity), 0) from semi_finished_inventory_transactions "
                + "where semi_finished_id = ? and txn_type = 'REVERSE' and quantity > 0", BigDecimal.class, f.semiId());
        assertThat(produced).as(step + " 半成品产出不动").isEqualByComparingTo("100");
        assertThat(consumed.add(available)).as(step + " 半成品 已消耗 + 余额 = 期初").isEqualByComparingTo(produced);
        assertThat(ledgerOut.subtract(ledgerBack)).as(step + " 半成品 流水净出 = 已消耗").isEqualByComparingTo(consumed);
        assertThat(consumed).as(step + " 半成品 只扣当前有效投料").isEqualByComparingTo(semiOut);
        assertThat(finishedProduced(f).add(new BigDecimal(fgOut))).as(step + " 成品 在库 + 有效投料 = 期初")
                .isEqualByComparingTo("50");
    }

    private LocalDateTime stamp(Long rowId) {
        return jdbc.queryForObject("select interim_settled_at from process_sheet_rows where id = ?",
                LocalDateTime.class, rowId);
    }

    @Test
    void reverseOneStepEditAndResettleDeductsEachLiveFeedExactlyOnce() {
        Fixture f = fixture(true);
        assertConserved(f, "开始", "0", "0");

        settle(f, "k1-" + f.planId());
        assertConserved(f, "第一次结单", "40", "20");
        assertThat(jdbc.queryForObject("select stock_feed_detail from production_settlements where production_plan_id = ? "
                + "and deleted_at is null", String.class, f.planId()))
                .as("结单逐笔记下扣了什么").contains(f.semiNo()).contains(f.finishedNo());
        assertThat(stamp(f.stepOneRowId())).as("结单给没撤的那道盖戳").isNotNull();

        reverseFinalStep(f);
        assertConserved(f, "撤回第 2 道", "0", "0");
        assertThat(stamp(f.stepOneRowId())).as("没撤的那道重新待扣").isNull();
        assertThat(jdbc.queryForObject("select status from production_plans where id = ?", String.class, f.planId()))
                .isEqualTo("IN_PROGRESS");

        // 改: 第 2 道重新录入, 半成品投料从 30 改成 25, 成品照旧 20
        tx.executeWithoutResult(state -> {
            ProductionBatch fin = batch(f.planId(), "CLK-B-REDO-" + f.planId(), "REGULAR");
            rows.save(row(f.planId(), fin, 2, "step2-redo-" + f.planId(), true,
                    List.of(semiFeed(f.semiNo(), "25"), finishedFeed(f.finishedNo(), "20"))));
        });

        settle(f, "k2-" + f.planId());
        assertConserved(f, "改后再结单", "35", "20");
        assertThat(stamp(f.stepOneRowId())).as("再结单重新盖戳").isNotNull();
    }

    @Test
    void wholeOrderReversalAndResettleWithoutChangesLeavesStockWhereTheFirstSettlementPutIt() {
        Fixture f = fixture(false);

        settle(f, "k1-" + f.planId());
        assertConserved(f, "结单", "30", "20");

        reverseFinalStep(f);
        assertConserved(f, "整单撤回", "0", "0");

        tx.executeWithoutResult(state -> {
            ProductionBatch fin = batch(f.planId(), "CLK-B-AGAIN-" + f.planId(), "REGULAR");
            rows.save(row(f.planId(), fin, 2, "step2-again-" + f.planId(), true,
                    List.of(semiFeed(f.semiNo(), "30"), finishedFeed(f.finishedNo(), "20"))));
        });
        settle(f, "k2-" + f.planId());
        assertConserved(f, "原样再结单", "30", "20");
    }

    @Test
    void legacySettlementWithoutFeedDetailRefusesReversalAndChangesNothing() {
        Fixture f = fixture(true);
        settle(f, "k1-" + f.planId());
        // 模拟本列上线前的结单: 扣过投料, 却没有逐笔明细
        assertThat(jdbc.update("update production_settlements set stock_feed_detail = null where production_plan_id = ?",
                f.planId())).isEqualTo(1);

        assertThatThrownBy(() -> reverseFinalStep(f))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                        .isEqualTo("SETTLEMENT_STOCK_FEED_DETAIL_MISSING"));

        assertConserved(f, "拒绝撤回后", "40", "20");
        assertThat(jdbc.queryForObject("select count(*) from production_settlements where production_plan_id = ? "
                + "and deleted_at is null", Integer.class, f.planId())).as("结单还在").isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from process_sheet_rows where plan_id = ? and deleted_at is null",
                Integer.class, f.planId())).as("逐道行一行没删").isEqualTo(2);
        assertThat(stamp(f.stepOneRowId())).as("戳没被清").isNotNull();
    }

    /**
     * 独立审查 #1550 发现 1: 本 PR 之前的撤回既不还投料也不清戳。「结单 → 旧撤回 → 再结单」之后,
     * 没撤的那道还挂着第一次结单的戳, 却已被第二次结单 (也是旧结单, 没有明细) 再扣了一次。
     * 只按「这张结单的戳」找行会漏掉它, 撤回被放行, 再结单时第三次扣。必须拒绝, 且什么都不动。
     */
    @Test
    void legacySettlementAfterAnOldStyleReversalStillRefusesBecauseEveryUsableRowCounts() {
        Fixture f = fixture(true);
        settle(f, "k1-" + f.planId());
        assertConserved(f, "第一次结单", "40", "20");
        LocalDateTime firstStamp = stamp(f.stepOneRowId());
        assertThat(firstStamp).isNotNull();

        // 旧撤回 (本 PR 之前): 软删结单与被撤那一道, 计划/批次回到生产中; 投料一笔不还, 戳一个不清
        assertThat(jdbc.update("update production_settlements set deleted_at = now() where production_plan_id = ? "
                + "and deleted_at is null", f.planId())).isEqualTo(1);
        assertThat(jdbc.update("update process_sheet_rows set deleted_at = now() where id = ?", f.finalRowId()))
                .isEqualTo(1);
        jdbc.update("update production_plans set status = 'IN_PROGRESS', actual_quantity = null, end_time = null "
                + "where id = ?", f.planId());
        jdbc.update("update production_batches set status = 'IN_PROGRESS' where id = ?", f.finalBatchId());
        assertConserved(f, "旧撤回 (没还)", "40", "20");

        // 第 2 道重新录入, 这回没有投料; 再结单 (也是旧结单): 第 1 道的 10 被再扣一次, 它的戳还是第一次的
        Long redoRowId = tx.execute(state -> rows.save(row(f.planId(),
                batches.findById(f.finalBatchId()).orElseThrow(), 2, "step2-redo-" + f.planId(), true,
                List.of())).getId());
        settle(f, "k2-" + f.planId());
        assertConserved(f, "旧撤回后再结单", "50", "20");
        assertThat(stamp(f.stepOneRowId())).as("第 1 道仍是第一次结单的戳").isEqualTo(firstStamp);
        LocalDateTime secondStamp = stamp(redoRowId);
        assertThat(secondStamp).as("第二次结单只给没戳的行盖戳").isNotNull().isNotEqualTo(firstStamp);
        assertThat(jdbc.update("update production_settlements set stock_feed_detail = null where production_plan_id = ? "
                + "and deleted_at is null", f.planId())).isEqualTo(1);

        assertThatThrownBy(() -> reverseFinalStep(f))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> {
                    assertThat(((BusinessException) e).getErrorCode()).isEqualTo("SETTLEMENT_STOCK_FEED_DETAIL_MISSING");
                    assertThat(e.getMessage()).contains(f.semiNo() + "×10kg");
                });

        assertConserved(f, "拒绝撤回后", "50", "20");
        assertThat(jdbc.queryForObject("select count(*) from production_settlements where production_plan_id = ? "
                + "and deleted_at is null", Integer.class, f.planId())).as("第二张结单还在").isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from process_sheet_rows where plan_id = ? and deleted_at is null",
                Integer.class, f.planId())).as("逐道行一行没删").isEqualTo(2);
        assertThat(stamp(f.stepOneRowId())).as("第 1 道的戳没动").isEqualTo(firstStamp);
        assertThat(stamp(redoRowId)).as("第 2 道的戳没动").isEqualTo(secondStamp);
        assertThat(jdbc.queryForObject("select status from production_plans where id = ?", String.class, f.planId()))
                .isEqualTo("COMPLETED");
    }

    /**
     * 独立审查 #1550 发现 2 + 复审: 存货生产 (SAFETY_STOCK) 的结单是仓库确认时从小结桥接出来的
     * ({@code by-stock-interim:}), 投料是小结扣的、戳也是小结盖的, 只归「撤销小结」管。
     *
     * <p>被撤那一道已被小结盖过 ⇒ 报工撤回 ⛔ 直接拒绝 (要先撤销小结): 放行的话行和报工被软删、本计划成品批全作废,
     * 小结的扣减却原样留着, 重报再小结会把同一份投料再扣一次。拒绝时 ⛔ 一样不能动: 库存、戳、成品批、结单都原样。</p>
     *
     * <p>桥接要求每条已提交的行都已小结 (否则 409「尚未全部正式提交并小结」), 所以有桥接结单的计划里每一道都带戳,
     * 撤回一律走到这道拒绝; 原先「桥接结单撤回不动小结戳」的放行形状在真实入口上已不可达, 不再单独测。</p>
     */
    @Test
    void byStockBridgeSettlementRefusesReversalOfAnInterimSettledStepAndChangesNothing() {
        LocalDateTime postedAt = LocalDateTime.now().withNano(0).minusHours(1);
        Fixture f = byStockBridgeFixture(postedAt, true);
        planService.bridgeByStockSettlement(F, f.planId());
        assertThat(jdbc.queryForObject("select stock_feed_detail from production_settlements where production_plan_id = ? "
                + "and deleted_at is null", String.class, f.planId())).as("桥接结单本身一笔投料没扣").isEqualTo("[]");
        String before = byStockState(f);

        assertThatThrownBy(() -> reversalService.submitReversal(F, f.finalBatchId(), OPERATOR, "改报工"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("REVERSAL_BLOCKED_BY_INTERIM_SETTLE");
                    assertThat(e.getActionHint()).as("告诉用户下一步: 先撤销小结").contains("撤销小结");
                });

        assertThat(byStockState(f)).as("拒绝时库存/戳/成品批/结单/撤回单一样没动").isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from production_settlements where production_plan_id = ? "
                + "and deleted_at is null", Integer.class, f.planId())).as("桥接结单还在").isEqualTo(1);
    }

    /**
     * 复审给的完整形状, 不经桥接结单 (此前「没结单的存货生产计划」同样漏): 真小结 → 撤回被拒、一样没动 →
     * 真撤销小结 → 撤回放行 → 第 2 道照原样重报 → 再小结, 半成品只扣真实用量 30 (10 + 20), ⛔ 不是 50。
     * 撤回单在小结之前就提交了 (待审批), 执行时才被拦 —— 执行那道闸单独有信号; 第 1 道在小结后提交, 提交那道闸拦。
     */
    @Test
    void byStockReversalIsRefusedWhileAnInterimSessionCoversTheStepAndAllowedAfterUndoingIt() {
        Fixture f = tx.execute(state -> {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            SemiFinishedInventory semi = wips.save(SemiFinishedInventory.builder()
                    .factoryId(F).intermediateBatchNo("BS-SRC-" + suffix).productTypeId("SEMI-1").unit("kg")
                    .producedQuantity(new BigDecimal("100")).consumedQuantity(BigDecimal.ZERO)
                    .availableQuantity(new BigDecimal("100")).processOrder(1)
                    .status(SemiFinishedInventory.Status.AVAILABLE).build());
            ProductionPlan plan = byStockPlan("PLAN-BSL-" + suffix, ProductionPlanStatus.IN_PROGRESS);
            ProductionBatch w1 = batch(plan.getId(), "BSL-W-" + suffix, "CLERK_WIP");
            ProductionBatch fin = batch(plan.getId(), "BSL-B-" + suffix, "REGULAR");
            Long stepOneRowId = rows.save(row(plan.getId(), w1, 1, "bsl-step1-" + suffix, false,
                    List.of(semiFeed(semi.getIntermediateBatchNo(), "10")))).getId();
            Long lastRowId = rows.save(row(plan.getId(), fin, 2, "bsl-step2-" + suffix, true,
                    List.of(semiFeed(semi.getIntermediateBatchNo(), "20")))).getId();
            return new Fixture(plan.getId(), w1.getId(), fin.getId(), semi.getId(),
                    semi.getIntermediateBatchNo(), null, stepOneRowId, lastRowId);
        });

        ReportReversalLog pending = reversalService.submitReversal(F, f.finalBatchId(), OPERATOR, "改报工");
        assertThat(pending.getStatus()).as("只有录入行没有报工 ⇒ 待审批, 提交时零改动")
                .isEqualTo(ReportReversalLog.ReversalStatus.PENDING);

        interimSettle.interimSettle(F, f.planId(), OPERATOR);
        assertThat(semiConsumed(f)).as("小结扣了 10 + 20").isEqualByComparingTo("30");
        assertThat(stamp(f.finalRowId())).as("小结盖了第 2 道").isNotNull();
        assertThat(jdbc.queryForObject("select count(*) from finished_goods_batches where production_plan_id = ? "
                + "and status = 'AVAILABLE'", Integer.class, f.planId())).as("小结建了成品批").isEqualTo(1);
        String settled = byStockState(f);

        assertThatThrownBy(() -> reversalService.executeReversal(pending.getId(), F))
                .as("执行那道闸: 提交在小结之前, 执行时这一道已被小结盖过")
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("REVERSAL_BLOCKED_BY_INTERIM_SETTLE"));
        assertThat(byStockState(f)).as("执行被拒: 库存/戳/成品批状态/撤回单都没动").isEqualTo(settled);

        assertThatThrownBy(() -> reversalService.submitReversal(F, f.stepOneBatchId(), OPERATOR, "改第 1 道"))
                .as("提交那道闸: 第 1 道也被小结盖过")
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo("REVERSAL_BLOCKED_BY_INTERIM_SETTLE"));
        assertThat(byStockState(f)).as("提交被拒: 没开撤回单, 一样没动").isEqualTo(settled);

        undoInterim.reverseInterimSettle(F, f.planId(), null, OPERATOR);
        assertThat(semiConsumed(f)).as("撤销小结还回 30").isEqualByComparingTo("0");
        assertThat(stamp(f.finalRowId())).as("撤销小结清戳").isNull();

        reversalService.executeReversal(pending.getId(), F);
        assertThat(jdbc.queryForObject("select status from report_reversal_logs where id = ?", String.class,
                pending.getId())).as("撤销小结之后放行").isEqualTo("DONE");
        assertThat(jdbc.queryForObject("select count(*) from process_sheet_rows where id = ? and deleted_at is null",
                Integer.class, f.finalRowId())).as("第 2 道的行被撤掉").isZero();

        tx.executeWithoutResult(state -> {
            ProductionBatch fin = batches.findById(f.finalBatchId()).orElseThrow();
            rows.save(row(f.planId(), fin, 2, "bsl-step2-redo-" + f.planId(), true,
                    List.of(semiFeed(f.semiNo(), "20"))));
        });
        interimSettle.interimSettle(F, f.planId(), OPERATOR);

        assertThat(semiConsumed(f)).as("重报再小结: 只扣真实用量 10 + 20, 不是 50").isEqualByComparingTo("30");
        assertThat(jdbc.queryForObject("select available_quantity from semi_finished_inventory where id = ?",
                BigDecimal.class, f.semiId())).isEqualByComparingTo("70");
        assertThat(jdbc.queryForObject("select count(*) from production_interim_settlement where production_plan_id = ? "
                + "and deleted_at is null", Integer.class, f.planId())).as("只剩重报后的这一次小结").isEqualTo(1);
    }

    @Test
    void zeroFinishedGoodsStopCannotRaceAnInFlightInterimReversalIntoCompletion() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String planId = "PLAN-ZERO-" + suffix;
        tx.executeWithoutResult(state -> {
            ProductionPlan plan = byStockPlan(planId, ProductionPlanStatus.IN_PROGRESS);
            ProductionBatch output = batch(plan.getId(), "SFI-" + suffix, "CLERK_WIP");
            rows.save(row(planId, output, 1, "zero-" + suffix, false, List.of()));
        });
        Map<String, Object> summary = interimSettle.interimSettle(F, planId, OPERATOR);
        assertThat(new BigDecimal(summary.get("finishedQuantity").toString())).isZero();
        String anchor = com.cretas.aims.service.wip.WipInventoryService.clerkSemiAnchor(planId, "FG-1");
        var stock = wips.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(F, anchor).orElseThrow();
        assertThat(stock.getAvailableQuantity()).isEqualByComparingTo("90");
        String ledgerSql = "select txn_type || ':' || quantity || ':' || coalesce(unit_cost_at_txn::text, '-') "
                + "from semi_finished_inventory_transactions where semi_finished_id = ? order by id";
        List<String> before = jdbc.queryForList(ledgerSql, String.class, stock.getId());
        assertThat(before).hasSize(1);

        var reversed = new java.util.concurrent.CountDownLatch(1);
        var proceed = new java.util.concurrent.CountDownLatch(1);
        try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var reversal = workers.submit(() -> tx.execute(state -> {
                Map<String, Object> result = undoInterim.reverseInterimSettle(F, planId, null, OPERATOR);
                entityManager.flush();
                reversed.countDown();
                try {
                    if (!proceed.await(20, java.util.concurrent.TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Stop did not reach the inventory lock");
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(error);
                }
                return result;
            }));
            java.util.concurrent.Future<?> stop;
            try {
                assertThat(reversed.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                stop = workers.submit(() -> assertThatThrownBy(() -> planService.stopProduction(F, planId))
                        .isInstanceOfSatisfying(BusinessException.class, error -> {
                            assertThat(error.getCode()).isEqualTo(409);
                            assertThat(error.getErrorCode()).isNotEqualTo("INVENTORY_OPERATION_BUSY");
                        }));
                long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(8);
                boolean waitingForInventoryLock = false;
                while (!stop.isDone() && System.nanoTime() < deadline) {
                    if (Boolean.TRUE.equals(jdbc.queryForObject(
                            """
                            select exists (
                                select 1 from pg_stat_activity
                                where datname = current_database() and wait_event_type = 'Lock'
                                  and pid <> pg_backend_pid()
                                  and query like 'SELECT pg_advisory_xact_lock%'
                            )
                            """,
                            Boolean.class))) {
                        waitingForInventoryLock = true;
                        break;
                    }
                    Thread.sleep(25);
                }
                assertThat(waitingForInventoryLock).isTrue();
                assertThat(jdbc.queryForList(ledgerSql, String.class, stock.getId())).isEqualTo(before);
            } finally {
                proceed.countDown();
            }
            assertThat(reversal.get(15, java.util.concurrent.TimeUnit.SECONDS)).isNotEmpty();
            stop.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertThat(plans.findById(planId).orElseThrow().getStatus()).isEqualTo(ProductionPlanStatus.IN_PROGRESS);
        assertThat(interimSessions.findTopByFactoryIdAndProductionPlanIdAndDeletedAtIsNullOrderBySessionSeqDesc(F, planId))
                .isEmpty();
        assertThat(jdbc.queryForList(ledgerSql, String.class, stock.getId())).hasSize(2);
        assertThat(jdbc.queryForObject("select count(*) from production_settlements where production_plan_id = ?",
                Long.class, planId)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from finished_goods_batches where production_plan_id = ?",
                Long.class, planId)).isZero();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void repeatedInterimSettlementRestoresTheSameBatchAndKeepsRecalledStockIsolated(
            boolean recalled, boolean inspectionRequired) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String planId = "PLAN-RESTOCK-" + suffix;
        tx.executeWithoutResult(state -> {
            var product = new ProductType();
            product.setFactoryId(F);
            product.setName("重做小结成品");
            product.setCode("RESTOCK-" + suffix);
            product.setUnit("kg");
            product.setInspectionRequired(inspectionRequired);
            entityManager.persist(product);
            ProductionPlan plan = byStockPlan(planId, ProductionPlanStatus.IN_PROGRESS);
            plan.setProductTypeId(product.getId());
            ProductionBatch output = batch(planId, "RESTOCK-" + suffix, "REGULAR");
            output.setProductTypeId(product.getId());
            rows.save(row(planId, output, 1, "restock-" + suffix, true, List.of()));
        });
        interimSettle.interimSettle(F, planId, OPERATOR);
        String id = jdbc.queryForObject("SELECT id FROM finished_goods_batches WHERE production_plan_id = ?",
                String.class, planId);
        String normalStatus = inspectionRequired ? "PENDING_INSPECTION" : "AVAILABLE";
        assertThat(finishedGoods.findById(id).orElseThrow().getStatus()).isEqualTo(normalStatus);
        // B291: interim settlement that creates the finished batch writes one production row
        assertThat(inboundLedger(id, true)).containsExactly("PRODUCTION_RECEIPT:90");
        // B325: 首次小结后的可售读数 (只有免检的可售批进池, 恰好 90)。
        String sellableBefore = !inspectionRequired ? "90" : "0";
        assertThat(FinishedGoodsRecallFixture.sellablePools(finishedGoods, finishedGoods.findById(id).orElseThrow())
                .available()).isEqualByComparingTo(sellableBefore);
        if (recalled) {
            tx.executeWithoutResult(state -> {
                finishedGoods.findById(id).orElseThrow().setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
                FinishedGoodsRecallFixture.linkFrozenStock(entityManager, F, id);
            });
        }

        undoInterim.reverseInterimSettle(F, planId, null, OPERATOR);
        FinishedGoodsBatch reversed = finishedGoods.findById(id).orElseThrow();
        assertThat(reversed.getStatus()).isEqualTo("REVERSED");
        assertThat(reversed.getProducedQuantity()).isZero();
        interimSettle.interimSettle(F, planId, OPERATOR);

        FinishedGoodsBatch restored = finishedGoods.findById(id).orElseThrow();
        assertThat(restored.getStatus()).as("重做小结后同一成品 ID 的状态")
                .isEqualTo(recalled ? "DEFECTIVE" : normalStatus);
        assertThat(restored.getProducedQuantity()).isEqualByComparingTo("90");
        // B291: reviving the reversed batch supersedes its earlier row and records this receipt once (never 180)
        assertThat(inboundLedger(id, true)).containsExactly("PRODUCTION_RECEIPT:90");
        assertThat(inboundLedger(id, false)).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM production_interim_settlement "
                + "WHERE production_plan_id = ? AND deleted_at IS NULL", Integer.class, planId)).isEqualTo(1);
        // B325: 撤销小结后重建 —— 召回批不进可用合计/FEFO/可预留; 对照 (未召回且免检) 可用量回到恰好 90。
        var pools = FinishedGoodsRecallFixture.sellablePools(finishedGoods, restored);
        boolean sellable = !recalled && !inspectionRequired;
        assertThat(pools.available()).as("重做小结后的可用合计").isEqualByComparingTo(sellable ? "90" : "0");
        assertThat(pools.fefo()).as("重做小结后是否进 FEFO 出库候选").isEqualTo(sellable);
        assertThat(pools.reservable()).as("重做小结后是否进销售可预留候选").isEqualTo(sellable);
    }

    private List<String> inboundLedger(String batchId, boolean activeOnly) {
        return jdbc.queryForList("SELECT source_type || ':' || trim(trailing '.' from trim(trailing '0' from quantity::text)) "
                + "FROM finished_goods_inbound_ledger WHERE factory_id = ? AND finished_goods_batch_id = ?"
                + (activeOnly ? " AND deleted_at IS NULL" : "") + " ORDER BY id", String.class, F, batchId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reversingProductionSettlementRestoresDepletedFeedAndPreservesRecallIsolation(boolean recalled) {
        Fixture f = fixture(false);
        assertThat(jdbc.update("UPDATE finished_goods_batches SET produced_quantity = 20 "
                + "WHERE factory_id = ? AND batch_number = ?", F, f.finishedNo())).isEqualTo(1);
        settle(f, "recall-" + f.planId());
        FinishedGoodsBatch consumed = finishedGoods.findByFactoryIdAndBatchNumber(F, f.finishedNo()).orElseThrow();
        assertThat(consumed.getStatus()).isEqualTo("DEPLETED");
        assertThat(consumed.getProducedQuantity()).isZero();
        if (recalled) {
            tx.executeWithoutResult(state -> FinishedGoodsRecallFixture.linkFrozenStock(entityManager, F, consumed.getId()));
        }

        reverseFinalStep(f);

        FinishedGoodsBatch restored = finishedGoods.findById(consumed.getId()).orElseThrow();
        assertThat(restored.getStatus()).as("结单撤回还量后的成品状态").isEqualTo(recalled ? "DEFECTIVE" : "AVAILABLE");
        assertThat(restored.getProducedQuantity()).isEqualByComparingTo("20");
        assertThat(jdbc.queryForObject("SELECT adjustment_quantity FROM finished_goods_adjustment_log "
                        + "WHERE batch_id = ? AND reference_type = 'SETTLEMENT_REVERSAL'", BigDecimal.class, consumed.getId()))
                .isEqualByComparingTo("20");
    }

    private ProductionPlan byStockPlan(String id, ProductionPlanStatus status) {
        ProductionPlan plan = new ProductionPlan();
        plan.setId(id);
        plan.setFactoryId(F);
        plan.setPlanNumber(id.substring(5));
        plan.setProductTypeId("FG-1");
        plan.setPlannedQuantity(new BigDecimal("100"));
        plan.setPlannedUnit("kg");
        plan.setSourceType(com.cretas.aims.entity.enums.PlanSourceType.SAFETY_STOCK);
        plan.setStatus(status);
        plan.setCreatedBy(OPERATOR);
        return plans.save(plan);
    }

    /** 小结 (seq 1, postedAt) 已扣第 1 道 10 (+ 第 2 道 20, 若 finalStepSettled), 已建成品批; 计划已完工待桥接。 */
    private Fixture byStockBridgeFixture(LocalDateTime postedAt, boolean finalStepSettled) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String consumed = finalStepSettled ? "30" : "10";
        return tx.execute(state -> {
            SemiFinishedInventory semi = wips.save(SemiFinishedInventory.builder()
                    .factoryId(F).intermediateBatchNo("BS-SRC-" + suffix).productTypeId("SEMI-1").unit("kg")
                    .producedQuantity(new BigDecimal("100")).consumedQuantity(new BigDecimal(consumed))
                    .availableQuantity(new BigDecimal("100").subtract(new BigDecimal(consumed))).processOrder(1)
                    .status(SemiFinishedInventory.Status.AVAILABLE).build());
            ProductionPlan plan = byStockPlan("PLAN-BS-" + suffix, ProductionPlanStatus.COMPLETED);

            ProductionBatch w1 = batch(plan.getId(), "BS-W-" + suffix, "CLERK_WIP");
            ProductionBatch fin = batch(plan.getId(), "BS-B-" + suffix, "REGULAR");
            ProcessSheetRow stepOne = row(plan.getId(), w1, 1, "bs-step1-" + suffix, false,
                    List.of(semiFeed(semi.getIntermediateBatchNo(), "10")));
            stepOne.setInterimSettledAt(postedAt);
            ProcessSheetRow last = row(plan.getId(), fin, 2, "bs-step2-" + suffix, true,
                    List.of(semiFeed(semi.getIntermediateBatchNo(), "20")));
            if (finalStepSettled) {
                last.setInterimSettledAt(postedAt);
            }
            Long stepOneRowId = rows.save(stepOne).getId();
            Long lastRowId = rows.save(last).getId();

            FinishedGoodsBatch out = new FinishedGoodsBatch();
            out.setFactoryId(F);
            out.setBatchNumber("BS-FG-" + suffix);
            out.setProductTypeId("FG-1");
            out.setProductionPlanId(plan.getId());
            out.setProducedQuantity(new BigDecimal("90"));
            out.setUnit("kg");
            out.setWarehouseId("WH");
            out.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
            finishedGoods.save(out);

            interimSessions.save(com.cretas.aims.entity.ProductionInterimSettlement.builder()
                    .id(UUID.randomUUID().toString()).factoryId(F).productionPlanId(plan.getId())
                    .sessionSeq(1).postedAt(postedAt).postedBy(OPERATOR)
                    .summary(new java.util.HashMap<>(java.util.Map.of(
                            "finishedGoodsBatchNumbers", List.of(out.getBatchNumber()),
                            "finishedQuantity", 90)))
                    .build());
            return new Fixture(plan.getId(), w1.getId(), fin.getId(), semi.getId(),
                    semi.getIntermediateBatchNo(), out.getBatchNumber(), stepOneRowId, lastRowId);
        });
    }

    /** 拒绝时必须原样的一切: 半成品余额、各行戳与软删、成品批状态/数量、撤回单、活小结。 */
    private String byStockState(Fixture f) {
        return String.join(" | ",
                jdbc.queryForObject("select consumed_quantity || '/' || available_quantity from semi_finished_inventory "
                        + "where id = ?", String.class, f.semiId()),
                String.join(",", jdbc.queryForList("select id || ':' || coalesce(interim_settled_at::text, '-') || ':' "
                        + "|| coalesce(deleted_at::text, '-') from process_sheet_rows where plan_id = ? order by id",
                        String.class, f.planId())),
                String.join(",", jdbc.queryForList("select batch_number || ':' || status || ':' || produced_quantity "
                        + "from finished_goods_batches where production_plan_id = ? order by batch_number",
                        String.class, f.planId())),
                String.join(",", jdbc.queryForList("select id || ':' || status from report_reversal_logs "
                        + "where plan_id = ? order by id", String.class, f.planId())),
                String.valueOf(jdbc.queryForObject("select count(*) from production_interim_settlement "
                        + "where production_plan_id = ? and deleted_at is null", Integer.class, f.planId())));
    }

    /**
     * 独立审查 #1550 发现 3: 计划 A 产出成品批 X, 计划 B 结单时投了 X 20。先撤 A —— 只拦已出货
     * (G2 看 shippedQuantity), 投料扣的是 producedQuantity, 所以不拦, X 被标成 REVERSED。再撤 B:
     * 照明细把 20 还给 X 是对的, 但 ⛔ 不能顺手把 X 改回可用 —— 那是把一批已经作废的产出复活成可售。
     */
    @Test
    void reversingTheFeedingPlanReturnsTheQuantityToAVoidedFinishedBatchButKeepsItVoid() {
        Fixture b = fixture(false);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        Long batchA = tx.execute(state -> {
            ProductionPlan planA = new ProductionPlan();
            planA.setId("PLAN-A-" + suffix);
            planA.setFactoryId(F);
            planA.setPlanNumber("A-" + suffix);
            planA.setProductTypeId("FG-OLD");
            planA.setPlannedQuantity(new BigDecimal("50"));
            planA.setPlannedUnit("kg");
            planA.setStatus(ProductionPlanStatus.IN_PROGRESS);
            planA.setCreatedBy(OPERATOR);
            plans.save(planA);
            ProductionBatch a = batch(planA.getId(), "A-B-" + suffix, "REGULAR");
            rows.save(row(planA.getId(), a, 1, "a-step1-" + suffix, true, List.of()));
            return a.getId();
        });
        String planA = "PLAN-A-" + suffix;
        // X (fixture 的成品来源) 是计划 A 的产出
        assertThat(jdbc.update("update finished_goods_batches set production_plan_id = ? where batch_number = ? "
                + "and factory_id = ?", planA, b.finishedNo(), F)).isEqualTo(1);

        settle(b, "k1-" + b.planId());
        assertThat(finishedProduced(b)).as("B 结单投了 X 20").isEqualByComparingTo("30");

        ReportReversalLog logA = reversalService.submitReversal(F, batchA, OPERATOR, "撤 A");
        if (logA.getStatus() != ReportReversalLog.ReversalStatus.DONE) {
            reversalService.executeReversal(logA.getId(), F);
        }
        assertThat(jdbc.queryForObject("select status from finished_goods_batches where batch_number = ? and factory_id = ?",
                String.class, b.finishedNo(), F)).as("A 被撤 (X 已被 B 投过料也没拦), X 作废").isEqualTo("REVERSED");

        reverseFinalStep(b);

        assertThat(finishedProduced(b)).as("B 投的 20 照明细还回 X").isEqualByComparingTo("50");
        assertThat(jdbc.queryForObject("select status from finished_goods_batches where batch_number = ? and factory_id = ?",
                String.class, b.finishedNo(), F)).as("X 仍是作废, 没被投料侧的撤回复活").isEqualTo("REVERSED");
        assertThat(jdbc.queryForObject("select count(*) from finished_goods_adjustment_log l join finished_goods_batches g "
                + "on g.id = l.batch_id where g.batch_number = ? and l.reference_type = 'SETTLEMENT_REVERSAL' "
                + "and l.adjustment_quantity = 20", Integer.class, b.finishedNo())).as("还回留痕").isEqualTo(1);
        assertThat(semiConsumed(b)).as("半成品照常还回").isEqualByComparingTo("0");
    }
}
