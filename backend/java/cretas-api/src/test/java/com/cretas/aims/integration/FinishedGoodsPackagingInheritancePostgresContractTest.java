package com.cretas.aims.integration;

import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.ReturnOrderStatus;
import com.cretas.aims.entity.enums.ReturnType;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.TransferItemType;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.TransferType;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.entity.inventory.ReturnOrderItem;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.inventory.WarehouseTransferMovement;
import com.cretas.aims.entity.product.ProductPackagingSpec;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.InternalTransferRepository;
import com.cretas.aims.repository.inventory.WarehouseTransferMovementRepository;
import com.cretas.aims.repository.product.ProductPackagingSpecRepository;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.inventory.FinishedGoodsReservationLock;
import com.cretas.aims.service.inventory.ReturnOrderService;
import com.cretas.aims.service.inventory.TransferService;
import com.cretas.aims.service.inventory.impl.ReturnOrderServiceImpl;
import com.cretas.aims.service.inventory.impl.TransferServiceImpl;
import com.cretas.aims.support.FinishedGoodsPackagingFixture;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = FinishedGoodsPackagingInheritancePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=create", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=3"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FinishedGoodsPackagingInheritancePostgresContractTest {
    private static final String SCHEMA = "transfer_fg_pack_" + UUID.randomUUID().toString().replace("-", "");
    private static final String SOURCE_WAREHOUSE = "FG-SOURCE-WAREHOUSE";
    private static final String TARGET_WAREHOUSE = "FG-TARGET-WAREHOUSE";
    private static final long OPERATOR = 1L;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({com.cretas.aims.service.quality.FinishedGoodsRecallGuard.class, TransferServiceImpl.class, ReturnOrderServiceImpl.class, FinishedGoodsReservationLock.class,
            com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService.class})
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        adminJdbc().execute("CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
        registry.add("spring.datasource.url", () -> url + "?currentSchema=" + SCHEMA);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @BeforeAll
    static void useProductionMovementConstraints(@Autowired JdbcTemplate jdbc) {
        jdbc.execute("DROP TABLE warehouse_transfer_movements");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/flyway/V20261103_77__warehouse_transfer_movements.sql"))
                .execute(jdbc.getDataSource());
    }

    @AfterAll
    static void dropSchema() {
        adminJdbc().execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private static JdbcTemplate adminJdbc() {
        return new JdbcTemplate(new DriverManagerDataSource(
                DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL")),
                System.getenv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "")));
    }

    @MockBean MaterialBatchService materialBatchService;
    @MockBean InventoryLowStockEventPublisher lowStockPublisher;
    @MockBean WarehouseResolver warehouseResolver;
    @MockBean AccountingPeriodService accountingPeriodService;
    // Open period in this packaging slice. FinishedInboundCostPostgresContractTest exercises real period locks.
    @MockBean com.cretas.aims.service.finance.PendingFinishedCostService inboundCosts;
    @MockBean ArApService arApService;
    @Autowired TransferService transfers;
    @Autowired ReturnOrderService returns;
    @Autowired FactoryRepository factories;
    @Autowired ProductTypeRepository products;
    @Autowired FinishedGoodsBatchRepository batches;
    @Autowired ProductPackagingSpecRepository specifications;
    @Autowired InternalTransferRepository transferOrders;
    @Autowired InternalTransferItemRepository transferItems;
    @Autowired WarehouseTransferMovementRepository movements;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired EntityManager entityManager;
    @Autowired JdbcTemplate jdbc;

    enum Sources { SINGLE, WITHOUT_SNAPSHOT, MATCHING, DIFFERENT }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void dispatchOfTwoBatchesWithALegacyNullUnitUsesProductUnitOrRollsBack(boolean productUnitKnown) {
        String from = newFactory();
        String to = newFactory();
        String sku = newProduct(from);
        var first = batches.saveAndFlush(source(from, sku, "UNIT-A", "4"));
        var second = batches.saveAndFlush(source(from, sku, "UNIT-B", "6"));
        String transferId = approvedTransfer(from, to, sku, first.getId());

        jdbc.execute("ALTER TABLE finished_goods_batches ALTER COLUMN unit DROP NOT NULL");
        try {
            jdbc.update("UPDATE finished_goods_batches SET unit = NULL WHERE id = ?", second.getId());
            if (!productUnitKnown) {
                jdbc.update("UPDATE product_types SET unit = ' ' WHERE id = ?", sku);
                assertThatThrownBy(() -> transfers.shipTransfer(from, transferId, OPERATOR))
                        .isInstanceOfSatisfying(BusinessException.class, e ->
                                assertThat(e.getErrorCode()).isEqualTo("TRANSFER_FINISHED_GOODS_UNIT_MISSING"));
                assertThat(transferOrders.findById(transferId).orElseThrow().getStatus()).isEqualTo(TransferStatus.APPROVED);
                assertThat(movements.findByTransferIdAndKindOrderByIdAsc(transferId, WarehouseTransferMovement.Kind.DISPATCH))
                        .isEmpty();
                for (var batch : java.util.List.of(first, second)) {
                    assertThat(batches.findById(batch.getId()).orElseThrow().getShippedQuantity()).isZero();
                }
            } else {
                assertThat(transfers.shipTransfer(from, transferId, OPERATOR).getStatus()).isEqualTo(TransferStatus.SHIPPED);
                var shipped = batches.findById(second.getId()).orElseThrow();
                assertThat(shipped.getUnit()).isEqualTo("g");
                assertThat(shipped.getShippedQuantity()).isEqualByComparingTo("6");
                assertThat(movements.findByTransferIdAndKindOrderByIdAsc(transferId, WarehouseTransferMovement.Kind.DISPATCH))
                        .extracting(WarehouseTransferMovement::getSourceBatchId, WarehouseTransferMovement::getUnit)
                        .containsExactly(org.assertj.core.groups.Tuple.tuple(first.getId(), "g"),
                                org.assertj.core.groups.Tuple.tuple(second.getId(), "g"));
            }
        } finally {
            jdbc.update("UPDATE finished_goods_batches SET unit = 'g' WHERE id = ?", second.getId());
            jdbc.execute("ALTER TABLE finished_goods_batches ALTER COLUMN unit SET NOT NULL");
        }
    }

    @Test
    void oldMultiSourceShipmentWithOnlyTheFirstBatchIdInheritsItsPackaging() {
        String from = newFactory();
        String to = newFactory();
        String sku = newProduct(from);
        var historical = configureDifferentCurrentSpec(from, to, sku);
        var first = source(from, sku, "LEGACY-A", "4");
        setSnapshot(first, historical);
        batches.saveAndFlush(first);
        var second = source(from, sku, "LEGACY-B", "6");
        setSnapshot(second, historical);
        second.setPackagingFactor(new BigDecimal("24"));
        batches.saveAndFlush(second);

        String transferId = approvedTransfer(from, to, sku, first.getId());
        transfers.shipTransfer(from, transferId, OPERATOR);
        assertThat(batches.findById(second.getId()).orElseThrow().getShippedQuantity()).isEqualByComparingTo("6");
        assertThat(jdbc.update("DELETE FROM warehouse_transfer_movements WHERE transfer_id = ?", transferId)).isEqualTo(2);
        transfers.receiveTransfer(to, transferId, OPERATOR);
        var confirmed = transfers.confirmTransfer(to, transferId, OPERATOR);

        assertThat(confirmed.getStatus()).isEqualTo(TransferStatus.CONFIRMED);
        assertThat(confirmed.getItems().getFirst().getSourceBatchId()).isEqualTo(first.getId());
        var received = batches.findById(confirmed.getItems().getFirst().getTargetBatchId()).orElseThrow();
        assertThat(received.getProducedQuantity()).isEqualByComparingTo("10");
        FinishedGoodsPackagingFixture.assertSnapshot(received, historical);
    }

    @ParameterizedTest
    @EnumSource(Sources.class)
    void crossFactoryReceiptReadsHistoricalSnapshotsAfterSeparateCommittedTransactions(Sources sources) {
        String sourceFactory = newFactory();
        String targetFactory = newFactory();
        String sku = newProduct(sourceFactory);
        var historical = configureDifferentCurrentSpec(sourceFactory, targetFactory, sku);

        boolean multiple = sources == Sources.MATCHING || sources == Sources.DIFFERENT;
        FinishedGoodsBatch first = source(sourceFactory, sku, "SOURCE-A", multiple ? "4" : "10");
        if (sources != Sources.WITHOUT_SNAPSHOT) {
            setSnapshot(first, historical);
        }
        first = batches.saveAndFlush(first);
        if (multiple) {
            var second = source(sourceFactory, sku, "SOURCE-B", "6");
            setSnapshot(second, historical);
            if (sources == Sources.DIFFERENT) {
                second.setPackagingFactor(new BigDecimal("24"));
            }
            batches.saveAndFlush(second);
        }

        String transferId = approvedTransfer(sourceFactory, targetFactory, sku, first.getId());
        transfers.shipTransfer(sourceFactory, transferId, OPERATOR);
        var dispatchRows = movements.findByTransferIdAndKindOrderByIdAsc(transferId, WarehouseTransferMovement.Kind.DISPATCH);
        assertThat(dispatchRows).hasSize(multiple ? 2 : 0);
        if (multiple) {
            assertThat(dispatchRows).extracting(WarehouseTransferMovement::getQuantity)
                    .usingElementComparator(BigDecimal::compareTo).containsExactly(new BigDecimal("4"), new BigDecimal("6"));
        }
        assertThat(transfers.getWarehouseDelivery(targetFactory, transferId).isStaged()).isFalse();
        transfers.receiveTransfer(targetFactory, transferId, OPERATOR);
        InternalTransfer confirmed = transfers.confirmTransfer(targetFactory, transferId, OPERATOR);

        assertThat(confirmed.getStatus()).isEqualTo(TransferStatus.CONFIRMED);
        FinishedGoodsBatch received = batches.findById(confirmed.getItems().get(0).getTargetBatchId()).orElseThrow();
        assertThat(received.getFactoryId()).isEqualTo(targetFactory);
        assertThat(received.getUnit()).isEqualTo("g");
        assertThat(received.getProducedQuantity()).isEqualByComparingTo("10");
        assertThat(received.getUnitCost()).isEqualByComparingTo("2.50");
        if (sources == Sources.WITHOUT_SNAPSHOT || sources == Sources.DIFFERENT) {
            FinishedGoodsPackagingFixture.assertNoSnapshot(received);
        } else {
            FinishedGoodsPackagingFixture.assertSnapshot(received, historical);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void salesReturnReadsTheShippedBatchSnapshotWithASeparateActiveMasterSpec(boolean sourceHasSnapshot) {
        String factory = newFactory();
        String sku = newProduct(factory);
        var historical = configureDifferentCurrentSpec(factory, factory, sku);
        var source = source(factory, sku, "SHIPPED", "10");
        source.setShippedQuantity(BigDecimal.TEN);
        source.setStatus("DEPLETED");
        if (sourceHasSnapshot) {
            setSnapshot(source, historical);
        }
        batches.saveAndFlush(source);
        var returnLine = new TransactionTemplate(transactionManager).execute(
                status -> prepareReturnFromShippedAllocation(source));
        when(warehouseResolver.resolveFinishedGoodsId(factory)).thenReturn(TARGET_WAREHOUSE);

        var completed = returns.completeReturnOrder(factory, returnLine.getReturnOrderId());

        assertThat(completed.getStatus()).isEqualTo(ReturnOrderStatus.COMPLETED);
        var received = batches.findByFactoryIdAndReturnOrderItemId(factory, returnLine.getId());
        verify(inboundCosts).holdClosedReturn(argThat(batch ->
                factory.equals(batch.getFactoryId()) && received.getFirst().getId().equals(batch.getId())
                        && source.getUnitCost().compareTo(batch.getUnitCost()) == 0),
                eq(completed.getReturnNumber()));
        assertThat(received).singleElement().satisfies(batch -> {
            assertThat(batch.getProducedQuantity()).isEqualByComparingTo("1");
            assertThat(batch.getStatus()).isEqualTo("DEFECTIVE");
            assertThat(batch.getWarehouseId()).isEqualTo(TARGET_WAREHOUSE);
            assertThat(batch.getUnitCost()).isEqualByComparingTo("2.50");
            if (sourceHasSnapshot) {
                FinishedGoodsPackagingFixture.assertSnapshot(batch, historical);
            } else {
                FinishedGoodsPackagingFixture.assertNoSnapshot(batch);
            }
        });
        // B291: the return-in batch writes one SALES_RETURN_IN row; no production row in this factory
        assertThat(jdbc.queryForList("select source_type, quantity, source_ref_type from finished_goods_inbound_ledger"
                + " where factory_id = ? and finished_goods_batch_id = ? and deleted_at is null",
                factory, received.getFirst().getId())).singleElement().satisfies(row -> {
            assertThat(row.get("source_type")).isEqualTo("SALES_RETURN_IN");
            assertThat((BigDecimal) row.get("quantity")).isEqualByComparingTo("1");
            assertThat(row.get("source_ref_type")).isEqualTo("RETURN_ORDER");
        });
        assertThat(jdbc.queryForObject("select count(*) from finished_goods_inbound_ledger where factory_id = ?"
                + " and source_type like 'PRODUCTION_RECEIPT%'", Long.class, factory)).isZero();
    }

    /**
     * B325 调入确认: 来源成品在途期间关联召回 ⇒ 调入批进不合格, 可用合计/FEFO/可预留都不含它;
     * 对照 (未召回) ⇒ 调入批可售, 调入厂可用量从 0 增加到恰好 10。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void transferInFromASourceRecalledInTransitStaysOutOfEverySellablePool(boolean recalled) {
        String from = newFactory();
        String to = newFactory();
        String sku = newProduct(from);
        var shipped = batches.saveAndFlush(source(from, sku, "RECALL-TRANSIT", "10"));
        String transferId = approvedTransfer(from, to, sku, shipped.getId());
        transfers.shipTransfer(from, transferId, OPERATOR);
        if (recalled) {
            new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                    FinishedGoodsRecallFixture.linkFrozenStock(entityManager, from, shipped.getId()));
        }
        assertThat(batches.sumAvailableQuantityByProductType(to, sku)).isEqualByComparingTo("0");

        transfers.receiveTransfer(to, transferId, OPERATOR);
        InternalTransfer confirmed = transfers.confirmTransfer(to, transferId, OPERATOR);

        assertThat(confirmed.getStatus()).isEqualTo(TransferStatus.CONFIRMED);
        FinishedGoodsBatch received = batches.findById(confirmed.getItems().get(0).getTargetBatchId()).orElseThrow();
        assertThat(received.getFactoryId()).isEqualTo(to);
        assertThat(received.getProducedQuantity()).isEqualByComparingTo("10");
        var pools = FinishedGoodsRecallFixture.sellablePools(batches, received);
        if (recalled) {
            assertThat(received.getStatus()).isEqualTo(FinishedGoodsBatch.Status.DEFECTIVE);
            assertThat(pools.available()).isEqualByComparingTo("0");
            assertThat(pools.fefo()).isFalse();
            assertThat(pools.reservable()).isFalse();
        } else {
            assertThat(received.getStatus()).isEqualTo(FinishedGoodsBatch.Status.AVAILABLE);
            assertThat(pools.available()).isEqualByComparingTo("10");
            assertThat(pools.fefo()).isTrue();
            assertThat(pools.reservable()).isTrue();
        }
    }

    private ReturnOrderItem prepareReturnFromShippedAllocation(FinishedGoodsBatch source) {
        String factory = source.getFactoryId();
        String sku = source.getProductTypeId();
        LocalDate today = LocalDate.now();
        var user = new User();
        user.setFactoryId(factory);
        user.setUsername(factory);
        user.setPasswordHash("unused-test-fixture");
        entityManager.persist(user);
        var customer = new Customer();
        customer.setFactoryId(factory);
        customer.setCode("PACKAGING-CUSTOMER");
        customer.setCustomerCode(customer.getCode());
        customer.setName(customer.getCode());
        customer.setCreatedBy(user.getId());
        entityManager.persist(customer);
        var sale = new SalesOrder();
        sale.setFactoryId(factory);
        sale.setOrderNumber("PACKAGING-SALE");
        sale.setOrderDate(today);
        sale.setCustomerId(customer.getId());
        sale.setCreatedBy(user.getId());
        entityManager.persist(sale);
        var saleLine = new SalesOrderItem();
        saleLine.setSalesOrderId(sale.getId());
        saleLine.setProductTypeId(sku);
        saleLine.setQuantity(BigDecimal.TEN);
        saleLine.setUnit(source.getUnit());
        entityManager.persist(saleLine);
        var delivery = new SalesDeliveryRecord();
        delivery.setFactoryId(factory);
        delivery.setDeliveryNumber("PACKAGING-SHIPMENT");
        delivery.setSalesOrderId(sale.getId());
        delivery.setCustomerId(customer.getId());
        delivery.setDeliveryDate(today);
        delivery.setStatus(SalesDeliveryStatus.SHIPPED);
        delivery.setShippedBy(user.getId());
        entityManager.persist(delivery);
        var deliveryLine = new SalesDeliveryItem();
        deliveryLine.setDeliveryRecordId(delivery.getId());
        deliveryLine.setSalesOrderItemId(saleLine.getId());
        deliveryLine.setProductTypeId(sku);
        deliveryLine.setDeliveredQuantity(BigDecimal.TEN);
        deliveryLine.setUnit(source.getUnit());
        deliveryLine.setFinishedGoodsBatchId(source.getId());
        entityManager.persist(deliveryLine);
        var allocation = new SalesDeliveryItemBatchAllocation();
        allocation.setFactoryId(factory);
        allocation.setDeliveryItemId(deliveryLine.getId().toString());
        allocation.setFinishedGoodsBatchId(source.getId());
        allocation.setBatchNumber(source.getBatchNumber());
        allocation.setAllocatedQty(BigDecimal.TEN);
        allocation.setUnit(source.getUnit());
        entityManager.persist(allocation);
        var returnOrder = new ReturnOrder();
        returnOrder.setFactoryId(factory);
        returnOrder.setReturnNumber("PACKAGING-RETURN");
        returnOrder.setReturnDate(today);
        returnOrder.setReturnType(ReturnType.SALES_RETURN);
        returnOrder.setStatus(ReturnOrderStatus.FINANCE_APPROVED);
        returnOrder.setSourceOrderId(sale.getId());
        returnOrder.setCounterpartyId(customer.getId());
        returnOrder.setCreatedBy(user.getId());
        returnOrder.setApprovedBy(user.getId());
        entityManager.persist(returnOrder);
        var returnLine = new ReturnOrderItem();
        returnLine.setReturnOrderId(returnOrder.getId());
        returnLine.setProductTypeId(sku);
        returnLine.setItemName("箱规测试成品");
        returnLine.setBatchNumber(source.getBatchNumber());
        returnLine.setQuantity(BigDecimal.ONE);
        returnLine.setUnitPrice(BigDecimal.TEN);
        entityManager.persist(returnLine);
        return returnLine;
    }

    private String newFactory() {
        Factory factory = new Factory();
        factory.setId("FG-PG-" + UUID.randomUUID().toString().substring(0, 8));
        factory.setName(factory.getId());
        return factories.saveAndFlush(factory).getId();
    }

    private String newProduct(String factory) {
        ProductType product = new ProductType();
        product.setId("FG-SKU-" + factory);
        product.setFactoryId(factory);
        product.setCode(product.getId());
        product.setName("箱规测试成品");
        product.setUnit("g");
        return products.saveAndFlush(product).getId();
    }

    private ProductPackagingSpec configureDifferentCurrentSpec(String sourceFactory, String masterFactory, String sku) {
        var current = specifications.saveAndFlush(FinishedGoodsPackagingFixture.carton(masterFactory, sku, "kg"));
        var historical = FinishedGoodsPackagingFixture.carton(sourceFactory, sku, "kg");
        historical.setId("retired-case-spec");
        historical.setName("原批旧箱");
        historical.setConversionFactor(new BigDecimal("12"));
        assertThat(current.getId()).isNotEqualTo(historical.getId());
        assertThat(current.getConversionFactor()).isNotEqualByComparingTo(historical.getConversionFactor());
        return historical;
    }

    private void setSnapshot(FinishedGoodsBatch batch, ProductPackagingSpec spec) {
        batch.setPackagingSpecId(spec.getId());
        batch.setPackagingSpecName(spec.getName());
        batch.setPackagingUnit(spec.getPackageUnit());
        batch.setPackagingBaseUnit(spec.getBaseUnit());
        batch.setPackagingFactor(spec.getConversionFactor());
    }

    private FinishedGoodsBatch source(String factory, String sku, String number, String quantity) {
        var batch = new FinishedGoodsBatch();
        batch.setFactoryId(factory);
        batch.setProductTypeId(sku);
        batch.setBatchNumber(number);
        batch.setWarehouseId(SOURCE_WAREHOUSE);
        batch.setUnit("g");
        batch.setProducedQuantity(new BigDecimal(quantity));
        batch.setUnitCost(new BigDecimal("2.50"));
        return batch;
    }

    private String approvedTransfer(String sourceFactory, String targetFactory, String sku, String firstBatch) {
        var transfer = new InternalTransfer();
        transfer.setSourceFactoryId(sourceFactory);
        transfer.setTargetFactoryId(targetFactory);
        transfer.setSourceWarehouseId(SOURCE_WAREHOUSE);
        transfer.setTargetWarehouseId(TARGET_WAREHOUSE);
        transfer.setTransferNumber("PACKAGING-SNAPSHOT");
        transfer.setTransferDate(LocalDate.now());
        transfer.setTransferType(TransferType.HQ_TO_BRANCH);
        transfer.setStatus(TransferStatus.APPROVED);
        String id = transferOrders.saveAndFlush(transfer).getId();
        var item = new InternalTransferItem();
        item.setTransferId(id);
        item.setItemType(TransferItemType.FINISHED_GOODS);
        item.setProductTypeId(sku);
        item.setItemName("箱规测试成品");
        item.setUnit("g");
        item.setQuantity(BigDecimal.TEN);
        item.setSourceBatchId(firstBatch);
        transferItems.saveAndFlush(item);
        return id;
    }
}
