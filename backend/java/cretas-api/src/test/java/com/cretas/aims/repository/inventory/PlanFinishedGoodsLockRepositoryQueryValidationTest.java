package com.cretas.aims.repository.inventory;

import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.FgReservationLedger;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Q2/Q4 (2026-11-09) 质检处置放行成品用到的两条查询在真实映射上跑 (H2; 设了 CRETAS_WORKFLOW_PG_URL 时在 PG 上跑):
 * <ul>
 *   <li>{@code findByFactoryIdAndProductionPlanIdForUpdate}: 只锁本厂本计划未删除的成品, 按 id 排序 (并发方同序拿锁);</li>
 *   <li>{@code BatchLineageEdgeRepository.findByFactoryIdAndTargetIdIn}: 成品归属读血缘边, 别厂的边不算。</li>
 * </ul>
 */
@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
class PlanFinishedGoodsLockRepositoryQueryValidationTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = System.getenv("CRETAS_WORKFLOW_PG_URL");
        if (url != null && !url.isBlank()) {
            String bound = url.contains("stringtype=") ? url : url + (url.contains("?") ? "&" : "?") + "stringtype=unspecified";
            registry.add("spring.datasource.url", () -> bound);
            registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
            registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
            registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
            registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
            registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
            registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        }
    }

    @Autowired private FinishedGoodsBatchRepository goods;
    @Autowired private FgReservationLedgerRepository ledger;
    @Autowired private BatchLineageEdgeRepository edges;
    @Autowired private EntityManager entityManager;

    @Test
    void planLockReturnsOnlyThisFactoryAndPlanLiveRowsInIdOrder() {
        seedFactory("F-LOCK", "PT-LOCK");
        seedFactory("F-OTHER", null);
        goods.saveAndFlush(fg("Q-LOCK-B", "F-LOCK", "PLAN-LOCK"));
        goods.saveAndFlush(fg("Q-LOCK-A", "F-LOCK", "PLAN-LOCK"));
        goods.saveAndFlush(fg("Q-LOCK-OTHER-PLAN", "F-LOCK", "PLAN-OTHER"));
        goods.saveAndFlush(fg("Q-LOCK-OTHER-FACTORY", "F-OTHER", "PLAN-LOCK"));
        FinishedGoodsBatch deleted = fg("Q-LOCK-DELETED", "F-LOCK", "PLAN-LOCK");
        deleted.setDeletedAt(LocalDateTime.of(2026, 11, 9, 8, 0));
        goods.saveAndFlush(deleted);
        entityManager.clear();

        List<FinishedGoodsBatch> locked = goods.findByFactoryIdAndProductionPlanIdForUpdate("F-LOCK", "PLAN-LOCK");

        assertThat(locked).extracting(FinishedGoodsBatch::getId).containsExactly("Q-LOCK-A", "Q-LOCK-B");
    }

    @Test
    void reservationCandidateLockUsesTheSelectedPoolAndAvailableRowsOnly() {
        seedFactory("F-LOCK", "PT-LOCK");
        seedFactory("F-OTHER", null);
        String logistics = warehouse("F-LOCK", "WH-LOG");
        String foreignLogistics = warehouse("F-OTHER", "WH-LOG");
        String workshop = warehouse("F-LOCK", "WH-WKS");
        String research = warehouse("F-LOCK", "WH-RD");
        var local = available("LOCAL", "F-LOCK", logistics);
        var foreign = available("FOREIGN", "F-OTHER", foreignLogistics);
        var deleted = available("DELETED", "F-LOCK", logistics);
        deleted.setDeletedAt(LocalDateTime.now());
        var depleted = available("ZERO", "F-LOCK", logistics);
        depleted.setReservedQuantity(BigDecimal.ONE);
        var ordinaryWorkshop = available("COMPANY-WKS", "F-LOCK", workshop);
        var customer = available("CUSTOMER", "F-LOCK", workshop);
        customer.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        customer.setOwnerCustomerId("OWNER");
        var assigned = available("ASSIGNED", "F-LOCK", logistics);
        assigned.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        assigned.setOwnerCustomerId("OWNER");
        assigned.setSourceSalesOrderId("SO-ASSIGNED");
        var otherCustomer = available("OTHER-CUSTOMER", "F-LOCK", logistics);
        otherCustomer.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        otherCustomer.setOwnerCustomerId("OTHER");
        var customerResearch = available("CUSTOMER-RD", "F-LOCK", research);
        customerResearch.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        customerResearch.setOwnerCustomerId("OWNER");
        goods.saveAllAndFlush(List.of(local, foreign, deleted, depleted, ordinaryWorkshop,
                customer, assigned, otherCustomer, customerResearch));
        entityManager.clear();

        var shipping = java.util.Set.of(logistics, workshop);
        assertThat(goods.lockReservationCandidates("F-LOCK", List.of("PT-LOCK"), shipping,
                false, "WH-LOG", "COMPANY", null, "SO"))
                .extracting(FinishedGoodsBatch::getId).containsExactly("COMPANY-WKS", "LOCAL");
        assertThat(goods.findReservationCandidates("F-LOCK", List.of("PT-LOCK"), java.util.Set.of(logistics),
                false, "WH-LOG", "COMPANY", null, "SO"))
                .extracting(FinishedGoodsBatch::getId).containsExactly("LOCAL");
        assertThat(goods.lockReservationCandidates("F-LOCK", List.of("PT-LOCK"), java.util.Set.of(),
                true, "WH-LOG", "COMPANY", null, "SO"))
                .extracting(FinishedGoodsBatch::getId).containsExactly("FOREIGN", "LOCAL");
        assertThat(goods.lockReservationCandidates("F-LOCK", List.of("PT-LOCK"), shipping,
                false, "WH-LOG", "PRESTOCKED", "OWNER", "SO"))
                .extracting(FinishedGoodsBatch::getId).containsExactly("CUSTOMER");
        assertThat(goods.lockReservationCandidates("F-LOCK", List.of("PT-LOCK"), shipping,
                false, "WH-LOG", "CUSTOMER_ORDER", "OWNER", "SO-ASSIGNED"))
                .extracting(FinishedGoodsBatch::getId).containsExactly("ASSIGNED");

        var today = java.time.LocalDate.of(2026, 11, 25);
        var expired = available("EXPIRED", "F-LOCK", workshop);
        expired.setExpireDate(today.minusDays(1));
        var lastDay = available("LAST-DAY", "F-LOCK", workshop);
        lastDay.setExpireDate(today);
        goods.saveAllAndFlush(List.of(expired, lastDay, available("TRIAL", "F-LOCK", research)));
        // before: WH-LOG only = 1 (LOCAL); now: every shipping warehouse = 3 (LOCAL, COMPANY-WKS, LAST-DAY)
        assertThat(goods.sumShippableQuantityByProductTypeAndWarehousesAndUnit(
                "F-LOCK", "PT-LOCK", java.util.Set.of(logistics), local.getUnit(), today)).isEqualByComparingTo("1");
        assertThat(goods.sumShippableQuantityByProductTypeAndWarehousesAndUnit(
                "F-LOCK", "PT-LOCK", shipping, local.getUnit(), today)).isEqualByComparingTo("3");
        assertThat(goods.sumShippableQuantityByProductTypeAndWarehousesAndUnit(
                "F-LOCK", "PT-LOCK", java.util.Set.of(), local.getUnit(), today)).isZero();
    }

    @Test
    void releaseLocksOnlyBatchesBackedByThisFactoryOrdersActiveLedger() {
        seedFactory("F-LOCK", "PT-LOCK");
        var ownBatch = available("RESERVED", "F-LOCK", "WH-LOCK");
        var foreignBatch = available("UNRELATED", "F-LOCK", "WH-LOCK");
        goods.saveAllAndFlush(List.of(ownBatch, foreignBatch));
        entityManager.persist(reservation("F-LOCK", ownBatch.getId()));
        entityManager.persist(reservation("F-OTHER", foreignBatch.getId()));
        entityManager.flush();
        entityManager.clear();

        assertThat(goods.lockStockReservedForOrder("F-LOCK", "SO-LOCK"))
                .extracting(FinishedGoodsBatch::getId).containsExactly("RESERVED");
        assertThat(ledger.lockActiveBySalesOrderId("F-LOCK", "SO-LOCK"))
                .extracting(FgReservationLedger::getFinishedGoodsBatchId).containsExactly("RESERVED");
        FgReservationLedger released = reservation("F-LOCK", ownBatch.getId());
        released.setStatus(FgReservationLedger.Status.RELEASED);
        entityManager.persist(released);
        assertThat(ledger.sumActiveByBatchAndOrder(List.of(ownBatch.getId()))).singleElement().satisfies(row -> {
            assertThat(row[0]).isEqualTo("RESERVED");
            assertThat(row[1]).isEqualTo("SO-LOCK");
            assertThat((java.math.BigDecimal) row[2]).isEqualByComparingTo(
                    reservation("F-LOCK", ownBatch.getId()).getReservedQty());
        });
    }

    private String warehouse(String factoryId, String code) {
        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setFactoryId(factoryId);
        warehouse.setName(code);
        warehouse.setCode(code);
        warehouse.setType(FactoryWarehouse.WarehouseType.FINISHED);
        entityManager.persist(warehouse);
        return warehouse.getId();
    }

    @Test
    void allocationCreditSelectsOnlyTheActiveReservationForThatFactoryOrderLineAndBatch() {
        var own = reservation("F-LOCK", "BATCH");
        own.setSalesOrderItemId("LINE");
        var sibling = reservation("F-LOCK", "BATCH");
        sibling.setSalesOrderItemId("SIBLING");
        var otherOrder = reservation("F-LOCK", "BATCH");
        otherOrder.setSalesOrderId("OTHER");
        otherOrder.setSalesOrderItemId("LINE");
        var foreign = reservation("F-OTHER", "BATCH");
        foreign.setSalesOrderItemId("LINE");
        var otherBatch = reservation("F-LOCK", "OTHER-BATCH");
        otherBatch.setSalesOrderItemId("LINE");
        var released = reservation("F-LOCK", "BATCH");
        released.setSalesOrderItemId("LINE");
        released.setStatus(FgReservationLedger.Status.RELEASED);
        ledger.saveAllAndFlush(List.of(own, sibling, otherOrder, foreign, otherBatch, released));
        entityManager.clear();

        assertThat(ledger.sumActiveReservedBySalesOrderItemAndBatch("F-LOCK", "SO-LOCK", "LINE", "BATCH"))
                .isEqualByComparingTo(BigDecimal.ONE);
        assertThat(ledger.sumActiveReservedBySalesOrderItemAndBatch("F-LOCK", "SO-LOCK", "ABSENT", "BATCH")).isZero();
    }

    private static FinishedGoodsBatch available(String id, String factoryId, String warehouseId) {
        var batch = fg(id, factoryId, null);
        batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        batch.setWarehouseId(warehouseId);
        return batch;
    }

    private static FgReservationLedger reservation(String factoryId, String batchId) {
        FgReservationLedger row = new FgReservationLedger();
        row.setFactoryId(factoryId);
        row.setSalesOrderId("SO-LOCK");
        row.setFinishedGoodsBatchId(batchId);
        row.setProductTypeId("PT-LOCK");
        row.setReservedQty(BigDecimal.ONE);
        row.setStatus(FgReservationLedger.Status.ACTIVE);
        return row;
    }

    /** Owner 2026-11-09: 「成品仍在隔离的已放行批次」列表的数据源 —— 只要本厂、挂在计划上、DEFECTIVE、未删除的。 */
    @Test
    void quarantinedPlanGoodsAreThisFactoryDefectiveAndPlanBound() {
        seedFactory("F-LOCK", "PT-LOCK");
        seedFactory("F-OTHER", null);
        goods.saveAndFlush(fg("Q-HELD-1", "F-LOCK", "PLAN-HELD"));
        FinishedGoodsBatch available = fg("Q-HELD-AVAILABLE", "F-LOCK", "PLAN-HELD");
        available.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        goods.saveAndFlush(available);
        goods.saveAndFlush(fg("Q-HELD-NO-PLAN", "F-LOCK", null));
        goods.saveAndFlush(fg("Q-HELD-OTHER-FACTORY", "F-OTHER", "PLAN-HELD"));
        entityManager.clear();

        assertThat(goods.findQuarantinedPlanGoods("F-LOCK"))
                .extracting(FinishedGoodsBatch::getId).containsExactly("Q-HELD-1");
    }

    @Test
    void lineageLookupByFinishedGoodsIsFactoryScoped() {
        edges.saveAndFlush(edge("F-LOCK", "101", "Q-EDGE-1"));
        edges.saveAndFlush(edge("F-OTHER", "202", "Q-EDGE-1"));
        entityManager.clear();

        assertThat(edges.findByFactoryIdAndTargetIdIn("F-LOCK", List.of("Q-EDGE-1", "Q-EDGE-NONE")))
                .extracting(BatchLineageEdge::getSourceId).containsExactly("101");
    }

    private void seedFactory(String factoryId, String productId) {
        com.cretas.aims.entity.Factory factory = new com.cretas.aims.entity.Factory();
        factory.setId(factoryId);
        factory.setName("Lock fixture " + factoryId);
        entityManager.persist(factory);
        if (productId == null) {
            return;
        }
        com.cretas.aims.entity.User creator = new com.cretas.aims.entity.User();
        creator.setFactoryId(factoryId);
        creator.setUsername("lock-fixture-" + factoryId);
        creator.setPasswordHash("not-used");
        entityManager.persist(creator);
        com.cretas.aims.entity.ProductType product = new com.cretas.aims.entity.ProductType();
        product.setId(productId);
        product.setFactoryId(factoryId);
        product.setCode(productId);
        product.setName("Lock fixture product");
        product.setUnit("kg");
        product.setCreatedBy(creator.getId());
        entityManager.persist(product);
        entityManager.flush();
    }

    private static FinishedGoodsBatch fg(String id, String factoryId, String planId) {
        FinishedGoodsBatch row = new FinishedGoodsBatch();
        row.setId(id);
        row.setFactoryId(factoryId);
        row.setBatchNumber(id);
        row.setProductTypeId("PT-LOCK");
        row.setProducedQuantity(BigDecimal.ONE);
        row.setShippedQuantity(BigDecimal.ZERO);
        row.setReservedQuantity(BigDecimal.ZERO);
        row.setUnit("kg");
        row.setWarehouseId("WH-LOCK");
        row.setProductionPlanId(planId);
        row.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        return row;
    }

    private static BatchLineageEdge edge(String factoryId, String productionBatchId, String finishedGoodsId) {
        BatchLineageEdge row = new BatchLineageEdge();
        row.setFactoryId(factoryId);
        row.setEdgeType("PRODUCTION_TO_FINISHED");
        row.setSourceType("PRODUCTION_BATCH");
        row.setSourceId(productionBatchId);
        row.setTargetType("FINISHED_BATCH");
        row.setTargetId(finishedGoodsId);
        row.setEventTime(LocalDateTime.of(2026, 11, 9, 8, 0));
        row.setMeta(null);   // H2 读不回 jsonb 的 "{}" (PG 车道上同一用例照常带 meta 也能跑, 这里不测 meta)
        return row;
    }
}
