package com.cretas.aims.integration;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductionInterimSettlement;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.TransferItemType;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.TransferType;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductionInterimSettlementRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.InternalTransferRepository;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.inventory.SalesOrderSuppliedMaterialRequirementService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.impl.FinishedGoodsFeedServiceImpl;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.product.ProductPackagingSpecService;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.sales.OperationalQuoteOrderGuard;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.yield.InterimSettleReversalService;
import com.cretas.aims.service.yield.impl.InterimSettleReversalServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(classes = FinishedGoodsVoidPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=5"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FinishedGoodsVoidPostgresContractTest {

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({SalesServiceImpl.class, com.cretas.aims.service.production.PendingProductionCost.class, FinishedGoodsFeedServiceImpl.class, InterimSettleReversalServiceImpl.class,
            FinishedGoodsRecallGuard.class,
            // B325 F2: 真走召回冻结 (两个读取器是包内可见, 按名字扫进来)
            com.cretas.aims.service.impl.LinkArrayServiceImpl.class,
            com.cretas.aims.service.unit.impl.UnitContractServiceImpl.class})
    @org.springframework.context.annotation.ComponentScan(basePackages = "com.cretas.aims.service.quality",
            useDefaultFilters = false, includeFilters = @org.springframework.context.annotation.ComponentScan.Filter(
                    type = org.springframework.context.annotation.FilterType.REGEX,
                    pattern = "com\\.cretas\\.aims\\.service\\.quality\\.FactoryRecall(Service|TraceReader|TransferReader)"))
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @MockBean ArApService arApService;
    @MockBean ProductPackagingSpecService packagingSpecService;
    @MockBean WarehouseLocationCatalog locationCatalog;
    @MockBean WarehouseResolver warehouseResolver;
    @MockBean SalesOrderSuppliedMaterialRequirementService suppliedMaterialRequirementService;
    @MockBean OperationalQuoteOrderGuard operationalQuoteOrderGuard;
    @MockBean ProductionCostConsistency productionCostConsistency;
    @MockBean ProductFamilyResolver familyResolver;
    @MockBean IntermediateOwnershipGuard ownershipGuard;
    @MockBean WipInventoryService wipInventoryService;
    @MockBean com.cretas.aims.service.TraceabilityService traceability;
    @MockBean com.cretas.aims.service.inventory.ReturnOrderService returnOrders;
    @Autowired com.cretas.aims.service.quality.FactoryRecallService recall;

    @Autowired SalesService sales;
    @Autowired InterimSettleReversalService reversals;
    @Autowired FactoryRepository factories;
    @Autowired ProductTypeRepository products;
    @Autowired UserRepository users;
    @Autowired ProductionPlanRepository plans;
    @Autowired FinishedGoodsBatchRepository finishedGoods;
    @Autowired InternalTransferRepository transfers;
    @Autowired InternalTransferItemRepository transferItems;
    @Autowired ProductionInterimSettlementRepository settlements;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired JdbcTemplate jdbc;
    @Autowired jakarta.persistence.EntityManager entityManager;

    @Test
    void activeExactReferenceRejectsVoidWithoutChangingStockCostOrSettlement() {
        Fixture fixture = fixture(newFactory(), "FG-S1");
        ProductionInterimSettlement referenced = settlement(fixture, 1, fixture.batchNumber());
        settlement(fixture, 2, fixture.batchNumber() + "-DIFFERENT");
        State before = state(fixture);
        assertThat(before.batch()).contains(fixture.batchNumber());
        assertThat(before.cost()).isEqualByComparingTo("3.25");
        assertThat(before.settlements()).hasSize(2).anyMatch(row -> row.contains(referenced.getId()));

        assertBlocked(fixture);

        assertThat(state(fixture)).isEqualTo(before);
        assertThat(finishedGoods.findById(fixture.batchId())).isPresent();
    }

    @Test
    void voidedTransferChildBlocksSourceReversalWithLocalizedReconciliationInstructions() {
        Fixture source = fixture(newFactory(), "FG-SOURCE");
        Fixture child = fixture(source.tenant(), "FG-CHILD", source.plan());
        settlement(source, 1, source.batchNumber());
        var sourceBatch = finishedGoods.findById(source.batchId()).orElseThrow();
        sourceBatch.setProducedQuantity(new BigDecimal("6"));
        finishedGoods.saveAndFlush(sourceBatch);
        var childBatch = finishedGoods.findById(child.batchId()).orElseThrow();
        childBatch.setProducedQuantity(new BigDecimal("4"));
        finishedGoods.saveAndFlush(childBatch);
        var transfer = new InternalTransfer();
        transfer.setSourceFactoryId(source.factory());
        transfer.setTargetFactoryId(source.factory());
        transfer.setTransferType(TransferType.WAREHOUSE_TO_WAREHOUSE);
        transfer.setTransferNumber("TRF-CHILD-VOID");
        transfer.setTransferDate(LocalDate.now());
        transfer.setStatus(TransferStatus.CONFIRMED);
        var item = new InternalTransferItem();
        item.setTransferId(transfers.saveAndFlush(transfer).getId());
        item.setItemType(TransferItemType.FINISHED_GOODS);
        item.setProductTypeId(source.tenant().product());
        item.setSourceBatchId(source.batchId());
        item.setTargetBatchId(child.batchId());
        item.setQuantity(new BigDecimal("4"));
        item.setUnit("盒");
        transferItems.saveAndFlush(item);

        sales.voidFinishedGoodsBatch(child.factory(), child.batchId(), child.operator());
        assertVoided(child);
        State sourceBefore = state(source);
        State childBefore = state(child);
        for (String locale : List.of("zh-CN", "en-US", "it-IT")) {
            try (var ignored = RequestLocaleContext.bind(locale)) {
                BusinessException error = assertThrows(BusinessException.class,
                        () -> reversals.reverseInterimSettle(source.factory(), source.plan(), 1, source.operator()));
                assertThat(error.getCode()).isEqualTo(409);
                assertThat(error.getErrorCode()).isEqualTo("FG_DOWNSTREAM_CONSUMED");
                assertThat(error.getMessage()).isEqualTo(ErrorMessages.text(
                        "finishedGoods.interimReversalChildUnavailable", "batch", source.batchNumber(),
                        "required", "10", "available", "6", "transfers", transfer.getTransferNumber()));
                assertThat(error.getActionHint()).isEqualTo(
                        ErrorMessages.text("finishedGoods.interimReversalChildUnavailableHint"));
            }
        }
        assertThat(state(source)).isEqualTo(sourceBefore);
        assertThat(state(child)).isEqualTo(childBefore);
        assertThat(transfers.findById(transfer.getId()).orElseThrow().getStatus()).isEqualTo(TransferStatus.CONFIRMED);
    }

    @Test
    void canVoidAfterRealReversal() {
        Fixture fixture = fixture(newFactory(), "FG-S1");
        settlement(fixture, 1, fixture.batchNumber());

        reversals.reverseInterimSettle(fixture.factory(), fixture.plan(), 1, fixture.operator());
        State afterReversal = state(fixture);
        assertThat(afterReversal.settlements()).isEmpty();
        assertThat(afterReversal.adjustments()).singleElement().asString().contains("INTERIM_SETTLE_REVERSAL");
        assertThat(finishedGoods.findById(fixture.batchId()).orElseThrow().getProducedQuantity()).isZero();

        sales.voidFinishedGoodsBatch(fixture.factory(), fixture.batchId(), fixture.operator());

        assertVoided(fixture);
        State afterVoid = state(fixture);
        assertThat(afterVoid.cost()).isEqualTo(afterReversal.cost());
        assertThat(afterVoid.adjustments()).isEqualTo(afterReversal.adjustments());
        assertThat(afterVoid.settlements()).isEmpty();
    }

    @Test
    void ignoresOtherFactoriesPlansAndBatchNumbers() {
        Fixture target = fixture(newFactory(), "FG-S1");
        Fixture foreign = fixture(newFactory(), target.batchNumber(), target.plan());
        Fixture otherPlan = fixture(target.tenant(), "FG-S2");
        settlement(foreign, 1, target.batchNumber());
        settlement(otherPlan, 1, target.batchNumber());
        settlement(target, 1, target.batchNumber() + "-EXTRA");
        State foreignBefore = state(foreign);
        State planBefore = state(otherPlan);
        State targetBefore = state(target);

        sales.voidFinishedGoodsBatch(target.factory(), target.batchId(), target.operator());

        assertVoided(target);
        assertThat(state(foreign)).isEqualTo(foreignBefore);
        assertThat(state(otherPlan)).isEqualTo(planBefore);
        assertThat(state(target).settlements()).isEqualTo(targetBefore.settlements());
    }

    @Test
    void rejectsWithoutWaitingForTheSettlementWriteLockHeldByReversal() throws Exception {
        Fixture fixture = fixture(newFactory(), "FG-S1");
        ProductionInterimSettlement active = settlement(fixture, 1, fixture.batchNumber());
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        try (var pool = Executors.newSingleThreadExecutor()) {
            tx.executeWithoutResult(status -> {
                settlements.findByIdAndFactoryIdForUpdate(active.getId(), fixture.factory()).orElseThrow();
                var voiding = pool.submit(() -> assertBlocked(fixture));
                try {
                    voiding.get(5, TimeUnit.SECONDS);
                } catch (Exception failure) {
                    throw new AssertionError("作废不能在持有成品锁时等待撤销持有的小结锁", failure);
                }
                reversals.reverseInterimSettle(fixture.factory(), fixture.plan(), 1, fixture.operator());
            });
        }
        assertThat(state(fixture).settlements()).isEmpty();
        assertThat(finishedGoods.findById(fixture.batchId()).orElseThrow().getStatus())
                .isEqualTo(FinishedGoodsBatch.Status.REVERSED);
    }

    @Test
    void concurrentVoidWaitsForReversalAndUsesFreshBatchState() throws Exception {
        Fixture fixture = fixture(newFactory(), "FG-S1");
        settlement(fixture, 1, fixture.batchNumber());
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CountDownLatch releaseReversal = new CountDownLatch(1);
        CompletableFuture<Integer> reversedPid = new CompletableFuture<>();
        CompletableFuture<Integer> voidPid = new CompletableFuture<>();

        try (var pool = Executors.newFixedThreadPool(2)) {
            var reversing = pool.submit(() -> tx.executeWithoutResult(status -> {
                reversals.reverseInterimSettle(fixture.factory(), fixture.plan(), 1, fixture.operator());
                reversedPid.complete(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                await(releaseReversal);
            }));
            try {
                int blocker = reversedPid.get(10, TimeUnit.SECONDS);
                var voiding = pool.submit(() -> tx.executeWithoutResult(status -> {
                    voidPid.complete(jdbc.queryForObject("select pg_backend_pid()", Integer.class));
                    sales.voidFinishedGoodsBatch(fixture.factory(), fixture.batchId(), fixture.operator());
                }));
                int waiter = voidPid.get(10, TimeUnit.SECONDS);
                Instant deadline = Instant.now().plus(Duration.ofSeconds(5));
                boolean blocked = false;
                while (!blocked && Instant.now().isBefore(deadline)) {
                    blocked = Boolean.TRUE.equals(jdbc.queryForObject(
                            "select ? = any(pg_blocking_pids(?))", Boolean.class, blocker, waiter));
                    if (!blocked) Thread.sleep(25);
                }
                assertThat(blocked).as("PostgreSQL 观察到作废等待撤销事务释放成品行").isTrue();
                releaseReversal.countDown();
                reversing.get(10, TimeUnit.SECONDS);
                voiding.get(10, TimeUnit.SECONDS);
            } finally {
                releaseReversal.countDown();
            }
        }

        assertVoided(fixture);
        assertThat(jdbc.queryForObject("select produced_quantity from finished_goods_batches where id = ?",
                BigDecimal.class, fixture.batchId())).isZero();
        assertThat(state(fixture).settlements()).isEmpty();
        assertThat(state(fixture).adjustments()).hasSize(1);
    }

    /**
     * B325 手工调整加量: 已关联召回的成品批 (可售或旧口径召回留下的已耗尽) 加量后进不合格,
     * 可用合计/FEFO/可预留都不含它; 对照 (未召回) ⇒ 可用量从 10 增加到恰好 15。
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"true,AVAILABLE", "true,DEPLETED", "false,AVAILABLE"})
    void positiveManualAdjustOfARecalledBatchStaysOutOfEverySellablePool(boolean recalled, String initialStatus) {
        Fixture fixture = fixture(newFactory(), "FG-ADJ-" + initialStatus);
        if (FinishedGoodsBatch.Status.DEPLETED.equals(initialStatus)) {
            jdbc.update("update finished_goods_batches set shipped_quantity = produced_quantity, status = 'DEPLETED' "
                    + "where id = ?", fixture.batchId());
        }
        FinishedGoodsBatch before = finishedGoods.findById(fixture.batchId()).orElseThrow();
        assertThat(before.getStatus()).isEqualTo(initialStatus);
        BigDecimal availableBefore = FinishedGoodsRecallFixture.sellablePools(finishedGoods, before).available();
        if (recalled) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                    FinishedGoodsRecallFixture.linkFrozenStock(entityManager, fixture.factory(), fixture.batchId()));
        }

        sales.adjustFinishedGoodsQuantity(fixture.factory(), fixture.batchId(),
                new com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest(new BigDecimal("5"), "盘点补录",
                        com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest.ReferenceType.OTHER),
                fixture.operator());

        FinishedGoodsBatch after = finishedGoods.findById(fixture.batchId()).orElseThrow();
        assertThat(after.getProducedQuantity()).isEqualByComparingTo("15");
        var pools = FinishedGoodsRecallFixture.sellablePools(finishedGoods, after);
        if (recalled) {
            assertThat(after.getStatus()).isEqualTo(FinishedGoodsBatch.Status.DEFECTIVE);
            assertThat(pools.available()).isEqualByComparingTo("0");
            assertThat(pools.fefo()).isFalse();
            assertThat(pools.reservable()).isFalse();
        } else {
            assertThat(availableBefore).isEqualByComparingTo("10");
            assertThat(after.getStatus()).isEqualTo(FinishedGoodsBatch.Status.AVAILABLE);
            assertThat(pools.available()).isEqualByComparingTo("15");
            assertThat(pools.fefo()).isTrue();
            assertThat(pools.reservable()).isTrue();
        }
    }

    /**
     * B325 F2: 真走召回冻结 (FactoryRecallService.create, 同号 legacy 范围) 后再手工加量。
     * AVAILABLE: 冻结把批改成 DEFECTIVE, 加量后仍 DEFECTIVE; DEPLETED: legacy 冻结不改耗尽批 (仍 DEPLETED),
     * 加量正是本卡的检查把它送进 DEFECTIVE。两种情况三个可售池都不含它。
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {FinishedGoodsBatch.Status.AVAILABLE, FinishedGoodsBatch.Status.DEPLETED})
    void positiveManualAdjustAfterARealRecallFreezeStaysOutOfEverySellablePool(String initialStatus) {
        Fixture fixture = fixture(newFactory(), "FG-FREEZE-" + initialStatus);
        boolean depleted = FinishedGoodsBatch.Status.DEPLETED.equals(initialStatus);
        BigDecimal shipped = depleted ? BigDecimal.TEN : new BigDecimal("2");
        jdbc.update("update finished_goods_batches set shipped_quantity = ?, status = ? where id = ?",
                shipped, initialStatus, fixture.batchId());
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        long eventId = FinishedGoodsRecallFixture.legacyRecallFreeze(transaction, entityManager, traceability, recall,
                finishedGoods.findById(fixture.batchId()).orElseThrow(), shipped);
        assertThat(eventId).isPositive();
        FinishedGoodsBatch frozen = finishedGoods.findById(fixture.batchId()).orElseThrow();
        assertThat(frozen.getStatus()).as("冻结后状态")
                .isEqualTo(depleted ? FinishedGoodsBatch.Status.DEPLETED : FinishedGoodsBatch.Status.DEFECTIVE);

        sales.adjustFinishedGoodsQuantity(fixture.factory(), fixture.batchId(),
                new com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest(new BigDecimal("5"), "盘点补录",
                        com.cretas.aims.dto.inventory.AdjustFinishedGoodsRequest.ReferenceType.OTHER),
                fixture.operator());

        FinishedGoodsBatch after = finishedGoods.findById(fixture.batchId()).orElseThrow();
        assertThat(after.getProducedQuantity()).isEqualByComparingTo("15");
        assertThat(after.getStatus()).isEqualTo(FinishedGoodsBatch.Status.DEFECTIVE);
        var pools = FinishedGoodsRecallFixture.sellablePools(finishedGoods, after);
        assertThat(pools.available()).isEqualByComparingTo("0");
        assertThat(pools.fefo()).isFalse();
        assertThat(pools.reservable()).isFalse();
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private void assertBlocked(Fixture fixture) {
        BusinessException error = assertThrows(BusinessException.class,
                () -> sales.voidFinishedGoodsBatch(fixture.factory(), fixture.batchId(), fixture.operator()));
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getErrorCode()).isEqualTo("FG_VOID_INTERIM_SETTLEMENT_ACTIVE");
        assertThat(error.getActionHint()).contains("请先申请撤销小结");
    }

    private void assertVoided(Fixture fixture) {
        assertThat(finishedGoods.findById(fixture.batchId())).isEmpty();
        assertThat(jdbc.queryForObject("select deleted_at is not null from finished_goods_batches where id = ?",
                Boolean.class, fixture.batchId())).isTrue();
    }

    private record Tenant(String id, String product, Long operator) { }
    private record Fixture(Tenant tenant, String plan, String batchId, String batchNumber) {
        String factory() { return tenant.id(); }
        Long operator() { return tenant.operator(); }
    }
    private record State(String batch, List<String> adjustments, BigDecimal cost, List<String> settlements) { }

    private State state(Fixture fixture) {
        return new State(jdbc.queryForObject("select to_jsonb(b)::text from finished_goods_batches b where id = ?",
                        String.class, fixture.batchId()),
                jdbc.queryForList("select to_jsonb(l)::text from finished_goods_adjustment_log l "
                        + "where factory_id = ? and batch_id = ? order by id",
                        String.class, fixture.factory(), fixture.batchId()),
                jdbc.queryForObject("select unit_cost from finished_goods_batches where id = ?",
                        BigDecimal.class, fixture.batchId()),
                jdbc.queryForList("select to_jsonb(s)::text from production_interim_settlement s "
                        + "where factory_id = ? and production_plan_id = ? order by session_seq",
                        String.class, fixture.factory(), fixture.plan()));
    }

    private Tenant newFactory() {
        Factory factory = new Factory();
        factory.setId("FGV-" + UUID.randomUUID().toString().substring(0, 8));
        factory.setName(factory.getId());
        String factoryId = factories.saveAndFlush(factory).getId();
        User user = new User();
        user.setFactoryId(factoryId);
        user.setUsername(factoryId);
        user.setPasswordHash("unused-test-fixture");
        Long operator = users.saveAndFlush(user).getId();
        ProductType sku = new ProductType();
        sku.setId("SKU-" + factoryId);
        sku.setFactoryId(factoryId);
        sku.setCode(sku.getId());
        sku.setName(sku.getId());
        sku.setUnit("盒");
        sku.setCreatedBy(operator);
        products.saveAndFlush(sku);
        return new Tenant(factoryId, sku.getId(), operator);
    }

    private Fixture fixture(Tenant tenant, String number) {
        ProductionPlan plan = new ProductionPlan();
        plan.setId(UUID.randomUUID().toString());
        plan.setFactoryId(tenant.id());
        plan.setPlanNumber("PLAN-" + UUID.randomUUID().toString().substring(0, 8));
        plan.setProductTypeId(tenant.product());
        plan.setPlannedQuantity(BigDecimal.TEN);
        plan.setPlannedUnit("盒");
        plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
        plan.setCreatedBy(tenant.operator());
        plan.setPlanSourceType("NORMAL");
        return fixture(tenant, number, plans.saveAndFlush(plan).getId());
    }

    private Fixture fixture(Tenant tenant, String number, String planId) {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setFactoryId(tenant.id());
        batch.setBatchNumber(number);
        batch.setProductTypeId(tenant.product());
        batch.setUnit("盒");
        batch.setWarehouseId("WH-LOG");
        batch.setProducedQuantity(BigDecimal.TEN);
        batch.setUnitCost(new BigDecimal("3.25"));
        batch.setProductionPlanId(planId);
        batch.setCreatedBy(tenant.operator());
        return new Fixture(tenant, planId, finishedGoods.saveAndFlush(batch).getId(), number);
    }

    private ProductionInterimSettlement settlement(Fixture fixture, int seq, String referencedBatch) {
        return settlements.saveAndFlush(ProductionInterimSettlement.builder()
                .factoryId(fixture.factory())
                .productionPlanId(fixture.plan())
                .sessionSeq(seq)
                .summary(Map.of("finishedGoodsBatchNumbers", List.of(referencedBatch),
                        "reversalDetail", Map.of("fgCreated", List.of(Map.of("batchNumber", referencedBatch, "qty", "10")))))
                .build());
    }
}
