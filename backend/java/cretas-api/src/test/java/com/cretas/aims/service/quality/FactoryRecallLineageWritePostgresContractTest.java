package com.cretas.aims.service.quality;

import com.cretas.aims.dto.quality.FactoryRecallDTO;
import com.cretas.aims.dto.inventory.CreateReturnOrderRequest;
import com.cretas.aims.dto.traceability.TraceabilityDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.DisposalRecord;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.service.QualityDispositionRuleService.DispositionAction;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.QualityStatus;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.ReturnOrderStatus;
import com.cretas.aims.entity.enums.TransferItemType;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.TransferType;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.service.TraceabilityService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.inventory.TransferService;
import com.cretas.aims.service.DisposalRecordService;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.FinancePaymentReferenceLock;
import com.cretas.aims.service.finance.impl.ArApServiceImpl;
import com.cretas.aims.service.finance.DisposalCostAccountingService;
import com.cretas.aims.service.voucher.VoucherService;
import com.cretas.aims.service.impl.LinkArrayServiceImpl;
import com.cretas.aims.service.inventory.impl.ReturnOrderServiceImpl;
import com.cretas.aims.service.inventory.impl.TransferServiceImpl;
import com.cretas.aims.service.inventory.ReturnOrderService;
import com.cretas.aims.service.inventory.impl.FinishedGoodsFeedServiceImpl;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.sales.FinishedGoodsBatchSaleabilityGuard;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = FactoryRecallPostgresRepositoryQueryValidationTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create", "spring.sql.init.mode=never",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "logging.level.org.hibernate.tool.schema.internal.ExceptionHandlerLoggedImpl=ERROR",
        "management.endpoint.health.validate-group-membership=false"
})
@Import({LinkArrayServiceImpl.class, ReturnOrderServiceImpl.class, FactoryRecallFollowUpService.class,
        QualityDispositionInventoryService.class, FinishedGoodsRecallGuard.class,
        com.cretas.aims.service.quality.release.QcReleaseService.class,
        FinishedGoodsFeedServiceImpl.class, IntermediateOwnershipGuard.class,
        DisposalRecordService.class, DisposalCostAccountingService.class, QualityDispositionDecisionGuard.class,
        ArApServiceImpl.class, FinancePaymentReferenceLock.class, TransferServiceImpl.class})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FactoryRecallLineageWritePostgresContractTest {
    private static final String FACTORY = "QA-RECALL-WRITE";
    private static final String OTHER = "QA-RECALL-OTHER";
    private static final String SCHEMA = "recall_write_" + UUID.randomUUID().toString().replace("-", "");
    private static final LocalDateTime SHIPPED_AT = LocalDateTime.of(2026, 10, 2, 12, 0);

    @MockBean private TraceabilityService traceability;
    @MockBean private UnitContractService units;
    @MockBean private AccountingPeriodService periods;
    @Autowired private ArApService arAp;
    @MockBean private com.cretas.aims.service.foodsafety.RegulatoryReportAttachment reportAttachment;
    @MockBean private com.cretas.aims.security.PriceFieldResponseAdvice priceAccess;
    @MockBean private VoucherService vouchers;
    @MockBean private ProductFamilyResolver productFamilies;
    @MockBean private PermissionService permissions;
    @MockBean private MaterialBatchService materialBatches;
    @MockBean private InventoryLowStockEventPublisher lowStockEvents;
    @MockBean private WarehouseResolver warehouseResolver;
    @Autowired private TransferService transfers;
    @Autowired private FactoryRecallService recall;
    @Autowired private ReturnOrderService returns;
    @Autowired private FactoryRecallFollowUpService followUp;
    @Autowired private QualityDispositionInventoryService disposition;
    @Autowired private QualityDispositionDecisionGuard decisionGuard;
    @Autowired private ProductionBatchRepository productionBatches;
    @Autowired private FinishedGoodsFeedServiceImpl feed;
    @Autowired private DisposalRecordService disposals;
    @Autowired private FinishedGoodsBatchRepository finishedGoods;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeAll
    static void createSchema() throws SQLException {
        try (var connection = connect(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
        }
    }

    @AfterAll
    static void dropSchema() throws SQLException {
        try (var connection = connect(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
        }
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", FactoryRecallLineageWritePostgresContractTest::url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", FactoryRecallLineageWritePostgresContractTest::password);
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @BeforeEach
    void prepareFixture() {
        assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(SCHEMA);
        when(units.storageUnit(anyString(), anyString())).thenAnswer(call ->
                UnitContractServiceImpl.crossLanguageCode(call.getArgument(1)));
        jdbc.execute("DO $$ DECLARE r record; BEGIN FOR r IN SELECT conrelid::regclass AS t, conname "
                + "FROM pg_constraint WHERE contype = 'f' AND connamespace = '" + SCHEMA + "'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
    }

    @Test
    void sameNumberKeepsLegacyRowsAndReadsOldOpenEvent() {
        var batchId = tx(() -> {
            var batch = production("LEGACY", "SKU-LEGACY", "box");
            stock("legacy-stock", "LEGACY", FACTORY, "SKU-LEGACY", "box", "2");
            var order = orderLine("legacy", "SKU-LEGACY", "盒");
            shipmentLine(delivery("legacy-sale", order, "LEGACY"), order, "legacy-stock", "LEGACY", "盒", "2");
            return batch.getId();
        });
        when(traceability.getFullTrace(FACTORY, "LEGACY")).thenReturn(TraceabilityDTO.FullTraceResponse.builder()
                .shipments(List.of(TraceabilityDTO.ShipmentInfo.builder().shipmentNumber("legacy-sale")
                        .quantity(2d).unit("盒").build())).build());

        var result = recall.create(FACTORY, batchId, "核对同号成品", 7L);
        assertThat(result.getScopeIncomplete()).isFalse();
        assertThat(result.getShipments()).singleElement().extracting(FactoryRecallDTO.ShipmentView::getShipmentId)
                .isEqualTo("legacy-sale");
        assertThat(linkTargets(result.getId(), "PRODUCTION_BATCH")).containsExactly(batchId.toString());
        assertThat(linkTargets(result.getId(), "SALES_DELIVERY")).containsExactly("legacy-sale");
        assertThat(linkTargets(result.getId(), "FINISHED_GOODS_BATCH")).isEmpty();
        assertThat(facts(result.getId())).hasSize(1);
        assertThat(stockStatus("legacy-stock")).isEqualTo("DEFECTIVE");

        jdbc.update("UPDATE recall_actions SET execution_notes = (execution_notes::jsonb - 'scope')::text WHERE recall_event_id = ?", result.getId());
        tx(() -> {
            stock("newly-traced", "LATE-OUTPUT", FACTORY, "SKU-LEGACY", "box", "0");
            edge(em.find(ProductionBatch.class, batchId), "newly-traced");
            return null;
        });
        assertThat(recall.create(FACTORY, batchId, "重试", 7L).getId()).isEqualTo(result.getId());
        assertThat(recall.get(FACTORY, result.getId()).getShipments()).hasSize(1);
        assertThat(stockStatus("newly-traced")).isEqualTo("AVAILABLE");
    }

    @Test
    void sameNumberRecallReadsShipmentAfterDepletedStockIsRestored() {
        String batchNumber = "LEGACY-LIVE";
        String stockId = "legacy-live-stock";
        String sku = "SKU-LEGACY-LIVE";
        String originalSale = "legacy-live-S1";
        String lateSale = "legacy-live-S3";
        Long batchId = tx(() -> {
            var batch = production(batchNumber, sku, "g");
            var depleted = stock(stockId, batchNumber, FACTORY, sku, "g", "2");
            depleted.setProducedQuantity(new BigDecimal("2"));
            depleted.setStatus(FinishedGoodsBatch.Status.DEPLETED);
            var order = orderLine(originalSale, sku, "g");
            shipmentLine(delivery(originalSale, order, "SHIPMENT"), order, stockId, batchNumber, "g", "2");
            return batch.getId();
        });
        var first = TraceabilityDTO.ShipmentInfo.builder().shipmentNumber(originalSale).quantity(2d).unit("g").build();
        when(traceability.getFullTrace(FACTORY, batchNumber)).thenReturn(TraceabilityDTO.FullTraceResponse.builder()
                .shipments(List.of(first)).build());

        long eventId = recall.create(FACTORY, batchId, "同号耗尽批召回", 7L).getId();
        assertThat(stockStatus(stockId)).isEqualTo("DEPLETED");
        recall.customerAck(FACTORY, eventId, originalSale, "首单客户确认", 7L);
        var firstReturn = recall.createReturn(FACTORY, eventId, originalSale, new BigDecimal("2"), "首单退货", 7L);
        recordCompletedReceipt(firstReturn.getId(), stockId, "g", sku);
        assertThat(recall.get(FACTORY, eventId).getCanClose()).isTrue();

        // Model the committed feed restoration: add the returned quantity to produced and revive depleted stock.
        jdbc.update("UPDATE finished_goods_batches SET produced_quantity = produced_quantity + 1, status = 'AVAILABLE' WHERE id = ?",
                stockId);
        assertThat(stockStatus(stockId)).isEqualTo("AVAILABLE");
        tx(() -> {
            var order = orderLine(lateSale, sku, "g");
            shipmentLine(delivery(lateSale, order, "SHIPMENT"), order, stockId, batchNumber, "g", "1");
            var shipped = em.find(FinishedGoodsBatch.class, stockId);
            shipped.setShippedQuantity(new BigDecimal("3"));
            shipped.setStatus(FinishedGoodsBatch.Status.DEPLETED);
            return null;
        });
        var late = TraceabilityDTO.ShipmentInfo.builder().shipmentNumber(lateSale).quantity(1d).unit("g").build();
        when(traceability.getFullTrace(FACTORY, batchNumber)).thenReturn(TraceabilityDTO.FullTraceResponse.builder()
                .shipments(List.of(first, late)).build());

        var refreshed = recall.get(FACTORY, eventId);
        assertThat(refreshed.getShipments()).extracting(FactoryRecallDTO.ShipmentView::getShipmentId)
                .containsExactlyInAnyOrder(originalSale, lateSale);
        assertThat(refreshed.getBlockers()).extracting(FactoryRecallDTO.Blocker::getShipmentId).containsOnly(lateSale);
        assertThat(conflict(() -> recall.close(FACTORY, eventId, "新出货尚未处理", 7L))).isEqualTo("RECALL_CLOSE_BLOCKED");
        assertThat(recall.customerAck(FACTORY, eventId, lateSale, "新单客户确认", 7L).getShipments())
                .filteredOn(row -> lateSale.equals(row.getShipmentId())).singleElement()
                .extracting(FactoryRecallDTO.ShipmentView::getAcknowledged).isEqualTo(true);
        var lateReturn = recall.createReturn(FACTORY, eventId, lateSale, BigDecimal.ONE, "新单退货", 7L);
        var returns = followUp.get(FACTORY, eventId).getReturns();
        assertThat(returns).extracting(FactoryRecallDTO.FollowUpReturn::getReturnOrderId)
                .contains(firstReturn.getId(), lateReturn.getId());
        assertThat(returns).filteredOn(order -> lateReturn.getId().equals(order.getReturnOrderId())).singleElement()
                .satisfies(order -> assertThat(order.getQuantity()).isEqualByComparingTo(BigDecimal.ONE));
        assertThat(linkTargets(eventId, "SALES_DELIVERY")).containsExactly(originalSale);
    }

    @ParameterizedTest
    @CsvSource({"false,NONE", "true,NONE", "false,FROZEN", "true,FROZEN",
            "false,HISTORICAL", "true,COMPLETED", "true,DELETED_LINK", "true,DELETED_EVENT"})
    void bothFeedReversalsRestoreQuantityAndRespectSameNumberRecall(boolean settlement, String recallState) {
        String number = "RESTORE-" + settlement + "-" + recallState;
        String id = number + "-stock";
        String sale = number + "-sale";
        String sku = number + "-sku";
        var batchId = tx(() -> {
            var batch = production(number, sku, "kg");
            stock(id, number, FACTORY, sku, "kg", "2");
            var order = orderLine(sale, sku, "kg");
            shipmentLine(delivery(sale, order, "SHIPMENT"), order, id, number, "kg", "2");
            return batch.getId();
        });
        var shipment = TraceabilityDTO.ShipmentInfo.builder().shipmentNumber(sale).quantity(2d).unit("kg").build();
        when(traceability.getFullTrace(FACTORY, number)).thenReturn(
                TraceabilityDTO.FullTraceResponse.builder().shipments(List.of(shipment)).build());
        BigDecimal used = feed.consumeForFeedStrict(FACTORY, IntermediateOwnershipGuard.Owner.COMPANY,
                number, new BigDecimal("8"), "kg");
        assertThat(used).isEqualByComparingTo("8");
        assertThat(stockStatus(id)).isEqualTo("DEPLETED");
        if (!"NONE".equals(recallState)) {
            long eventId = recall.create(FACTORY, batchId, "耗尽后发起同号召回", 7L).getId();
            assertThat(stockStatus(id)).isEqualTo("DEPLETED");
            if ("HISTORICAL".equals(recallState)) {
                assertThat(jdbc.update("UPDATE recall_actions SET execution_notes = (execution_notes::jsonb - 'scope')::text "
                        + "WHERE recall_event_id = ?", eventId)).isEqualTo(1);
            } else if ("COMPLETED".equals(recallState)) {
                recall.customerAck(FACTORY, eventId, sale, "客户确认", 7L);
                var returned = recall.createReturn(FACTORY, eventId, sale, new BigDecimal("2"), "客户退货", 7L);
                recordCompletedReceipt(returned.getId(), id, "kg", sku);
                assertThat(recall.close(FACTORY, eventId, "召回结案", 7L).getStatus()).isEqualTo("COMPLETED");
            } else if ("DELETED_LINK".equals(recallState)) {
                assertThat(jdbc.update("UPDATE business_links SET deleted_at = now() "
                                + "WHERE factory_id = ? AND owner_id = ? AND target_type = 'PRODUCTION_BATCH'",
                        FACTORY, String.valueOf(eventId))).isEqualTo(1);
            } else if ("DELETED_EVENT".equals(recallState)) {
                assertThat(jdbc.update("UPDATE recall_events SET deleted_at = now() WHERE id = ?", eventId)).isEqualTo(1);
            }
        }
        if (settlement) {
            feed.restoreForSettlementReversal(FACTORY, number, used, 7L);
        } else {
            feed.restoreForFeed(FACTORY, number, used, 7L);
        }
        boolean isolated = List.of("FROZEN", "COMPLETED", "HISTORICAL").contains(recallState);
        assertThat(stockStatus(id)).as("同号召回还量后的库存状态")
                .isEqualTo(isolated ? "DEFECTIVE" : "AVAILABLE");
        assertRestored(id, settlement ? "SETTLEMENT_REVERSAL" : "INTERIM_SETTLE_REVERSAL", "8", "10");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, sku)).hasSize(isolated ? 0 : 1);
    }

    @Test
    void unshippedLineageStockAtZeroWhenFrozenIsStillIsolatedAfterFeedReturn() {
        Fixture f = twoLots("ZERO-AT-FREEZE");
        tx(() -> {
            // The first output is still sold. The second was never sold and can be fully consumed as feed.
            jdbc.update("DELETE FROM sales_delivery_item_batch_allocations WHERE finished_goods_batch_id = ?", f.second());
            jdbc.update("DELETE FROM sales_delivery_items WHERE finished_goods_batch_id = ?", f.second());
            em.find(FinishedGoodsBatch.class, f.second()).setShippedQuantity(BigDecimal.ZERO);
            return null;
        });
        BigDecimal used = feed.consumeForFeedStrict(FACTORY, IntermediateOwnershipGuard.Owner.COMPANY,
                f.secondNumber(), BigDecimal.TEN, "g");
        assertThat(finishedGoods.findById(f.second()).orElseThrow().getProducedQuantity()).isZero();
        long eventId = recall.create(FACTORY, f.batchId(), "另一产出已销售", 7L).getId();
        assertThat(linkTargets(eventId, "FINISHED_GOODS_BATCH")).contains(f.second());
        assertThat(stockStatus(f.second())).isEqualTo("DEFECTIVE");

        feed.restoreForSettlementReversal(FACTORY, f.secondNumber(), used, 7L);

        assertThat(stockStatus(f.second())).isEqualTo("DEFECTIVE");
        assertRestored(f.second(), "SETTLEMENT_REVERSAL", "10", "10");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, f.sku())).isEmpty();
    }

    @Test
    void scrappedTransferChildStaysIsolatedWhenFeedReturnsAndCannotShip() {
        Fixture f = transferFixture("TRANSFER-SCRAP", false);
        BigDecimal used = feed.consumeForFeedStrict(FACTORY, IntermediateOwnershipGuard.Owner.COMPANY,
                f.secondNumber(), new BigDecimal("3"), "kg");
        long eventId = recall.create(FACTORY, f.batchId(), "调拨子批已销售", 7L).getId();
        assertThat(linkTargets(eventId, "FINISHED_GOODS_BATCH")).containsExactlyInAnyOrder(f.first(), f.second());
        assertThat(stockStatus(f.second())).isEqualTo("DEFECTIVE");
        tx(() -> {
            em.find(FinishedGoodsBatch.class, f.second()).setUnitCost(BigDecimal.ONE);
            return null;
        });
        var record = new DisposalRecord();
        record.setFactoryId(FACTORY);
        record.setFinishedGoodsBatchId(f.second());
        record.setDisposalType("SCRAP");
        record.setDisposalQuantity(new BigDecimal("5"));
        when(permissions.roleHasConfiguredPermission(FACTORY, "finance_manager", PermissionService.DISPOSAL_APPROVE_PERMISSION))
                .thenReturn(true);
        long disposalId = disposals.createDisposalRecord(record).getId();
        assertThat(disposals.approveDisposal(FACTORY, disposalId, 7, "财务", "finance_manager").getStatus())
                .isEqualTo("APPROVED");
        assertThat(stockStatus(f.second())).isEqualTo("DEPLETED");
        assertRestored(f.second(), "SCRAP", "-5", "2");

        feed.restoreForFeed(FACTORY, f.secondNumber(), used, 7L);

        assertThat(stockStatus(f.second())).as("报损耗尽的召回子批还量后仍隔离").isEqualTo("DEFECTIVE");
        assertRestored(f.second(), "INTERIM_SETTLE_REVERSAL", "3", "5");
        assertThat(finishedGoods.findAvailableBatches(FACTORY, f.sku())).isEmpty();
        assertThat(conflict(() -> FinishedGoodsBatchSaleabilityGuard.assertSaleable(
                finishedGoods.findById(f.second()).orElseThrow(), f.second())))
                .isEqualTo("FINISHED_GOODS_BATCH_NOT_SALEABLE");
        assertThat(linkTargets(eventId, "SALES_DELIVERY")).containsExactly(f.delivery());
    }

    private void assertRestored(String id, String referenceType, String quantity, String produced) {
        assertThat(finishedGoods.findById(id).orElseThrow().getProducedQuantity()).isEqualByComparingTo(produced);
        assertThat(jdbc.queryForObject("SELECT adjustment_quantity FROM finished_goods_adjustment_log "
                + "WHERE factory_id = ? AND batch_id = ? AND reference_type = ?", BigDecimal.class, FACTORY, id, referenceType))
                .isEqualByComparingTo(quantity);
    }

    @Test
    void foreignRecallCannotPreventRestorationOfLocalBatchWithTheSameNumber() {
        String id = "tenant-local-stock";
        String number = "TENANT-SAME";
        String sku = "SKU-TENANT-SAME";
        tx(() -> {
            stock(id, number, FACTORY, sku, "kg", "0");
            stock("tenant-foreign-stock", number, OTHER, sku, "kg", "0");
            production(number, sku, "kg");
            return null;
        });
        BigDecimal used = feed.consumeForFeedStrict(FACTORY, IntermediateOwnershipGuard.Owner.COMPANY,
                number, BigDecimal.TEN, "kg");
        assertThat(stockStatus(id)).isEqualTo("DEPLETED");
        tx(() -> {
            var foreign = RecallEvent.builder().factoryId(OTHER).eventCode("FOREIGN-SAME-NUMBER")
                    .triggerReason("其他工厂召回").affectedProductCategory(sku)
                    .triggerTime(SHIPPED_AT).triggeredByUserId(7L).status("FROZEN").build();
            em.persist(foreign);
            // A malformed tenant-local link to a foreign owner must also be ignored.
            em.persist(recallLink(FACTORY, foreign.getId(), id));
            em.persist(recallLink(OTHER, foreign.getId(), "tenant-foreign-stock"));
            return null;
        });

        feed.restoreForFeed(FACTORY, number, used, 7L);

        assertThat(stockStatus(id)).isEqualTo("AVAILABLE");
        assertRestored(id, "INTERIM_SETTLE_REVERSAL", "10", "10");
    }

    private static com.cretas.aims.entity.common.BusinessLink recallLink(String factory, Long event, String batch) {
        var link = new com.cretas.aims.entity.common.BusinessLink();
        link.setFactoryId(factory);
        link.setOwnerType("RECALL_EVENT");
        link.setOwnerId(event.toString());
        link.setLinkType("produce");
        link.setTargetType("FINISHED_GOODS_BATCH");
        link.setTargetId(batch);
        return link;
    }

    @Test
    void stockAndMasterShipmentAloneStillReturnOriginal409() {
        Long batchId = tx(() -> {
            var batch = production("MASTER-ONLY", "SKU-MASTER", "case");
            stock("master-stock", "MASTER-ONLY", FACTORY, "SKU-MASTER", "case", "0");
            var order = orderLine("master-only", "SKU-MASTER", "case");
            shipmentLine(delivery("master-only", order, "MASTER"), order, "master-stock", "MASTER-ONLY", "case", "2");
            return batch.getId();
        });
        when(traceability.getFullTrace(FACTORY, "MASTER-ONLY")).thenReturn(TraceabilityDTO.FullTraceResponse.builder()
                .shipments(List.of(TraceabilityDTO.ShipmentInfo.builder().shipmentNumber("master-only")
                        .quantity(2d).unit("case").build())).build());
        var error = assertThrows(BusinessException.class, () -> recall.create(FACTORY, batchId, "核查母单", 7L));
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getErrorCode()).isEqualTo("RECALL_SHIPMENT_EVIDENCE_REQUIRED");
        assertThat(error.getMessage()).isEqualTo("该批次没有可量化的已发货记录，不能发起召回");
        assertThat(stockStatus("master-stock")).isEqualTo("AVAILABLE");
    }

    @Test
    void caseShipmentCanOpenRecallAndReturnUsingStockQuantityAndPrice() {
        var f = packagedShipment("QA-B344", new BigDecimal("5"));
        var preview = recall.preview(FACTORY, f.batchId());
        assertThat(preview.getOperationBlockedReason()).isNull();
        assertThat(preview.getScopeIncomplete()).isFalse();
        assertThat(preview.getTrace().finishedBatches()).singleElement().satisfies(lot -> {
            assertThat(lot.shipmentCoverage()).isEqualTo(FactoryRecallDTO.ShipmentCoverage.COMPLETE);
            assertThat(lot.shipments()).singleElement().satisfies(shipment ->
                    assertThat(shipment.quantity()).isEqualByComparingTo("5"));
        });

        var created = recall.create(FACTORY, f.batchId(), "QA-B344", 7L);
        assertThat(stockStatus(f.first())).isEqualTo("DEFECTIVE");
        var shipment = recall.get(FACTORY, created.getId()).getShipments().getFirst();
        assertThat(shipment.getQuantity()).isEqualByComparingTo("5");
        assertThat(shipment.getUnit()).isEqualTo("盒");
        assertThat(conflict(() -> recall.createReturn(FACTORY, created.getId(), shipment.getReturnShipmentId(),
                new BigDecimal("5.0001"), "QA-B344-EXCESS", 7L))).isEqualTo("RECALL_RETURN_QUANTITY_EXCEEDED");
        var generic = new CreateReturnOrderRequest();
        generic.setReturnType("SALES_RETURN");
        generic.setSourceOrderId("ORDER-QA-B344");
        generic.setCounterpartyId("QA-CUSTOMER");
        generic.setWithGoods(true);
        generic.setRemark("RECALL_EVENT_ID=" + created.getId() + ";SHIPMENT_ID=" + f.delivery() + ";");
        var genericLine = new CreateReturnOrderRequest.ReturnOrderItemDTO();
        genericLine.setProductTypeId(f.sku());
        genericLine.setBatchNumber("QA-B344");
        genericLine.setQuantity(new BigDecimal("5"));
        generic.setItems(List.of(genericLine));
        assertThat(conflict(() -> returns.createReturnOrder(FACTORY, generic, 7L)))
                .isEqualTo("SALES_RETURN_SHIPMENT_EVIDENCE_REQUIRED");

        var returned = recall.createReturn(FACTORY, created.getId(), shipment.getReturnShipmentId(),
                new BigDecimal("5"), "QA-B344-RETURN", 7L);
        tx(() -> {
            var order = em.find(ReturnOrder.class, returned.getId());
            assertThat(order.getTotalAmount()).isEqualByComparingTo("25");
            assertThat(order.getTaxAmount()).isEqualByComparingTo("5");
            assertThat(order.getItems()).singleElement().satisfies(item -> {
                assertThat(item.getQuantity()).isEqualByComparingTo("5");
                assertThat(item.getUnitPrice()).isEqualByComparingTo("5");
            });
            return null;
        });
        completePackagedReturnAndAssertCredit(f, returned.getId(), new BigDecimal("5"));
    }

    private void completePackagedReturnAndAssertCredit(Fixture fixture, String returnId, BigDecimal stockQuantity) {
        String sourceOrderId = jdbc.queryForObject("SELECT sales_order_id FROM sales_delivery_records WHERE id = ?",
                String.class, fixture.delivery());
        var original = arAp.recordReceivableIfAbsent(FACTORY, "QA-CUSTOMER", sourceOrderId,
                "SALES_DELIVERY", fixture.delivery(), new BigDecimal("30.00"), LocalDate.now(), 7L, "出货挂账");
        assertThat(original).isNotNull();
        tx(() -> {
            var order = em.find(ReturnOrder.class, returnId);
            order.setStatus(ReturnOrderStatus.FINANCE_APPROVED);
            order.setApprovedBy(7L);
            return null;
        });
        when(warehouseResolver.resolveFinishedGoodsId(FACTORY)).thenReturn("QA-WH-1");
        assertThat(returns.completeReturnOrder(FACTORY, returnId).getStatus())
                .isEqualTo(ReturnOrderStatus.COMPLETED);
        var adjustmentId = jdbc.queryForObject("""
                SELECT id FROM ar_ap_transactions WHERE factory_id = ? AND source_type = 'RETURN_ORDER'
                    AND source_id = ? AND transaction_type = 'AR_ADJUSTMENT'
                """, String.class, FACTORY, returnId);
        var adjustment = arAp.approveAdjustment(FACTORY, adjustmentId, 8L, null);
        assertThat(adjustment.getAmount()).isEqualByComparingTo(original.getAmount().negate());
        assertThat(adjustment.getBalanceAfter()).isEqualByComparingTo(original.getBalanceAfter().subtract(original.getAmount()));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM finished_goods_batches f JOIN return_order_items i ON i.id = f.return_order_item_id
                WHERE i.return_order_id = ? AND f.factory_id = ? AND f.unit = '盒'
                    AND f.produced_quantity = ? AND f.status = 'DEFECTIVE'
                """, Integer.class, returnId, FACTORY, stockQuantity)).isEqualTo(1);
    }

    @Test
    void recallUsesTheActualNativeDeductionWhenItDiffersFromPackagingIntent() {
        var f = packagedShipment("QA-B344-ACTUAL", new BigDecimal("5"));
        var actualStockQuantity = new BigDecimal("4.975");
        tx(() -> {
            em.find(FinishedGoodsBatch.class, f.first()).setShippedQuantity(actualStockQuantity);
            var line = em.createQuery("SELECT i FROM SalesDeliveryItem i WHERE i.deliveryRecordId = :id",
                    SalesDeliveryItem.class).setParameter("id", f.delivery()).getSingleResult();
            var delta = new BatchLineageEdge();
            delta.setFactoryId(FACTORY);
            delta.setEdgeType("FINISHED_TO_SHIPMENT");
            delta.setSourceType("FINISHED_BATCH");
            delta.setSourceId(f.first());
            delta.setTargetType("SHIPMENT_RECORD");
            delta.setTargetId(f.delivery());
            delta.setQuantityUsed(actualStockQuantity);
            delta.setUnit("盒");
            delta.setMeta(Map.of("shipmentCarrier", "SALES_DELIVERY_RECORD",
                    "origin", "SALES_DELIVERY_SHIPMENT", "deliveryItemId", line.getId()));
            em.persist(delta);
            return null;
        });
        var recallView = recall.create(FACTORY, f.batchId(), "QA-B344-ACTUAL", 7L);
        assertThat(recallView.getScopeIncomplete()).isFalse();
        assertThat(recallView.getShipments()).hasSize(1);
        var shipment = recallView.getShipments().getFirst();
        assertThat(shipment.getQuantity()).isEqualByComparingTo(actualStockQuantity);
        var returned = recall.createReturn(FACTORY, recallView.getId(), shipment.getReturnShipmentId(),
                actualStockQuantity, "QA-B344-ACTUAL-RETURN", 7L);
        completePackagedReturnAndAssertCredit(f, returned.getId(), actualStockQuantity);
    }

    @Test
    void casesWithoutShipmentSnapshotCannotOpenRecall() {
        var f = packagedShipment("QA-B344-NO-FACTOR", null);
        assertThat(recall.preview(FACTORY, f.batchId()).getOperationBlockedReason()).isNotBlank();
        assertThat(conflict(() -> recall.create(FACTORY, f.batchId(), "QA-B344", 7L)))
                .isEqualTo("RECALL_SHIPMENT_EVIDENCE_REQUIRED");
        assertThat(stockStatus(f.first())).isEqualTo("AVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void discountedPackagedShipmentCannotOpenRecall(boolean orderLevel) {
        String prefix = "QA-B344-DISCOUNT-" + orderLevel;
        var f = packagedShipment(prefix, new BigDecimal("5"));
        tx(() -> {
            var order = em.find(SalesOrder.class, "ORDER-" + prefix);
            if (orderLevel) order.setDiscountAmount(BigDecimal.ONE);
            else order.getItems().getFirst().setDiscountRate(BigDecimal.TEN);
            return null;
        });
        assertPackagingBlocked(f, "带折扣", "请核对销售单和来源订单行上的折扣");
    }

    @Test
    void secondShippedLotOnSameOrderBlocksPackagedRecall() {
        String prefix = "QA-B344-TWO-LOTS";
        var f = packagedShipment(prefix, new BigDecimal("5"));
        tx(() -> {
            var orderLine = em.find(SalesOrder.class, "ORDER-" + prefix).getItems().getFirst();
            orderLine.setQuantity(new BigDecimal("2"));
            var second = stock(f.second(), f.secondNumber(), FACTORY, f.sku(), "盒", "5");
            shipmentLine(delivery("second-" + f.delivery(), orderLine, "SHIPMENT"), orderLine,
                    second.getId(), second.getBatchNumber(), "箱", "1");
            return null;
        });
        assertPackagingBlocked(f, "实际发货批次", "请核对该销售单的所有实发批次和出货单");
    }

    @Test
    void secondLineOnTheSameShipmentBlocksPackagedRecall() {
        var f = packagedShipment("QA-B344-TWO-LINES", new BigDecimal("5"));
        tx(() -> {
            var shipment = em.find(SalesDeliveryRecord.class, f.delivery());
            var orderLine = em.find(SalesOrder.class, shipment.getSalesOrderId()).getItems().getFirst();
            shipmentLine(shipment, orderLine, f.first(), "QA-B344-TWO-LINES", "箱", "1");
            return null;
        });
        assertPackagingBlocked(f, "单出货行", "请核对该出货单，确认只有一条出货行");
    }

    @Test
    void partialPackagedReturnIsBlockedBeforeAnyReturnIsSaved() {
        var f = packagedShipment("QA-B344-PARTIAL", new BigDecimal("5"));
        var view = recall.create(FACTORY, f.batchId(), "QA-B344-PARTIAL", 7L);
        var shipment = view.getShipments().getFirst();
        assertPartialReturnBlocked(view.getId(), shipment.getReturnShipmentId(), "zh-CN", "整笔退货",
                "请按该出货单的全部实发库存数量登记一次退货");
        assertPartialReturnBlocked(view.getId(), shipment.getReturnShipmentId(), "en-US", "returned in full",
                "Create one return for the entire quantity shipped in the stock unit");
        assertPartialReturnBlocked(view.getId(), shipment.getReturnShipmentId(), "it-IT", "reso integrale",
                "Registra un solo reso per l’intera quantità spedita nell’unità di magazzino");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM return_orders WHERE factory_id = ? AND source_order_id = ?",
                Integer.class, FACTORY, "ORDER-QA-B344-PARTIAL")).isZero();
    }

    private void assertPartialReturnBlocked(Long eventId, String shipmentId, String locale, String message, String hint) {
        try (var ignored = RequestLocaleContext.bind(locale)) {
            var error = assertThrows(BusinessException.class, () -> recall.createReturn(FACTORY, eventId,
                    shipmentId, BigDecimal.ONE, "attempt to split", 7L));
            assertThat(error.getCode()).isEqualTo(409);
            assertThat(error.getMessage()).contains(message);
            assertThat(error.getActionHint()).isEqualTo(hint);
        }
    }

    @Test
    void legacyPackagedDeliveryWithoutAllocationCannotOpenRecall() {
        var f = packagedShipment("QA-B344-LEGACY", new BigDecimal("5"));
        tx(() -> {
            var line = em.find(SalesDeliveryRecord.class, f.delivery()).getItems().getFirst();
            line.setFinishedGoodsBatchId(f.first());
            em.createQuery("DELETE FROM SalesDeliveryItemBatchAllocation a WHERE a.deliveryItemId = :line")
                    .setParameter("line", line.getId().toString()).executeUpdate();
            return null;
        });
        assertPackagingBlocked(f, "缺少可核验的实际发货批次分配", "请补齐出货行与成品批次的分配记录后重试");
    }

    /**
     * 同一批既有同单位出货 (客户 X, 10 盒) 又有不满足简单情形的按箱出货 (客户 Y, 1 箱, 订单带折扣):
     * 召回照旧能开, X 的出货单在范围内, Y 的不进范围 (范围标记不全), 剩余库存被隔离。
     * secondLot=false 走同号旧口径, true 走血缘多批口径。
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nonSimplePackagedShipmentStaysOutOfScopeAndTheRestOfTheLotIsStillRecalled(boolean secondLot) {
        String prefix = "QA-B344-MIXED-" + secondLot;
        String sameUnitShipment = prefix + "-same-unit";
        var f = packagedShipment(prefix, new BigDecimal("5"));
        tx(() -> {
            em.find(SalesOrder.class, "ORDER-" + prefix).setDiscountAmount(BigDecimal.ONE);
            var lot = em.find(FinishedGoodsBatch.class, f.first());
            lot.setProducedQuantity(new BigDecimal("20"));
            lot.setShippedQuantity(new BigDecimal("15"));
            if (em.find(Customer.class, "QA-CUSTOMER-X") == null) {
                var customer = new Customer();
                customer.setId("QA-CUSTOMER-X");
                customer.setFactoryId(FACTORY);
                customer.setName("同单位客户X");
                customer.setCreatedBy(7L);
                customer.setCode("QA-CUSTOMER-X");
                customer.setCustomerCode("QA-CUSTOMER-X");
                customer.setIsActive(true);
                em.persist(customer);
            }
            var sale = orderLine(sameUnitShipment, f.sku(), "盒");
            em.find(SalesOrder.class, sale.getSalesOrderId()).setCustomerId("QA-CUSTOMER-X");
            var shipment = delivery(sameUnitShipment, sale, "SHIPMENT");
            shipment.setCustomerId("QA-CUSTOMER-X");
            shipmentLine(shipment, sale, f.first(), prefix, "盒", "10");
            if (secondLot) {
                stock(f.second(), f.secondNumber(), FACTORY, f.sku(), "盒", "0");
                edge(em.find(ProductionBatch.class, f.batchId()), f.second());
            }
            return null;
        });
        when(traceability.getFullTrace(FACTORY, prefix)).thenReturn(TraceabilityDTO.FullTraceResponse.builder()
                .shipments(List.of(
                        TraceabilityDTO.ShipmentInfo.builder().shipmentNumber(sameUnitShipment).quantity(10d).unit("盒").build(),
                        TraceabilityDTO.ShipmentInfo.builder().shipmentNumber(f.delivery()).quantity(1d).unit("箱").build()))
                .build());

        var preview = recall.preview(FACTORY, f.batchId());
        assertThat(preview.getOperationBlockedReason()).isNull();
        assertThat(preview.getScopeIncomplete()).isTrue();

        var created = recall.create(FACTORY, f.batchId(), prefix, 7L);
        assertThat(created.getScopeIncomplete()).isTrue();
        assertThat(created.getShipments()).singleElement().satisfies(shipment -> {
            assertThat(shipment.getShipmentId()).isEqualTo(sameUnitShipment);
            assertThat(shipment.getQuantity()).isEqualByComparingTo("10");
            assertThat(shipment.getUnit()).isEqualTo("盒");
        });
        assertThat(linkTargets(created.getId(), "SALES_DELIVERY")).containsExactly(sameUnitShipment);
        assertThat(stockStatus(f.first())).isEqualTo("DEFECTIVE");
        if (secondLot) {
            assertThat(stockStatus(f.second())).isEqualTo("DEFECTIVE");
            assertThat(linkTargets(created.getId(), "FINISHED_GOODS_BATCH")).containsExactlyInAnyOrder(f.first(), f.second());
        } else {
            assertThat(linkTargets(created.getId(), "FINISHED_GOODS_BATCH")).isEmpty();
        }
        assertThat(recall.get(FACTORY, created.getId()).getShipments()).singleElement()
                .extracting(FactoryRecallDTO.ShipmentView::getShipmentId).isEqualTo(sameUnitShipment);
    }

    /** 唯一的出货单是不满足简单情形的按箱出货: 和放开前一样 409 拦住, 不建召回事件, 不动库存。 */
    @Test
    void onlyNonSimplePackagedShipmentStillCannotOpenRecallOrFreezeStock() {
        String prefix = "QA-B344-ONLY-NONSIMPLE";
        var f = packagedShipment(prefix, new BigDecimal("5"));
        tx(() -> {
            em.find(SalesOrder.class, "ORDER-" + prefix).setDiscountAmount(BigDecimal.ONE);
            return null;
        });
        var error = assertThrows(BusinessException.class, () -> recall.create(FACTORY, f.batchId(), prefix, 7L));
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getErrorCode()).isEqualTo("RECALL_PACKAGED_SHIPMENT_UNSUPPORTED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recall_events WHERE trigger_reason = ?",
                Long.class, prefix)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM business_links WHERE owner_type = 'RECALL_EVENT' AND target_id IN (?, ?, ?)",
                Long.class, f.batchId().toString(), f.first(), f.delivery())).isZero();
        assertThat(stockStatus(f.first())).isEqualTo("AVAILABLE");
        var preview = recall.preview(FACTORY, f.batchId());
        assertThat(preview.getOperationBlockedReason()).isNotBlank();
        assertThat(preview.getShipments()).isNullOrEmpty();
    }

    private void assertPackagingBlocked(Fixture f, String message, String hint) {
        try (var ignored = RequestLocaleContext.bind("zh-CN")) {
            var error = assertThrows(BusinessException.class, () -> recall.create(FACTORY, f.batchId(), "B344", 7L));
            assertThat(error.getCode()).isEqualTo(409);
            assertThat(error.getErrorCode()).isEqualTo("RECALL_PACKAGED_SHIPMENT_UNSUPPORTED");
            assertThat(error.getMessage()).contains(message);
            assertThat(error.getActionHint()).isEqualTo(hint);
            assertThat(recall.preview(FACTORY, f.batchId()).getOperationBlockedReason()).isEqualTo(error.getMessage());
            assertThat(stockStatus(f.first())).isEqualTo("AVAILABLE");
        }
    }

    private Fixture packagedShipment(String prefix, BigDecimal factor) {
        return tx(() -> {
            var f = fixture(prefix);
            var batch = production(prefix, f.sku(), "盒");
            stock(f.first(), prefix, FACTORY, f.sku(), "盒", "5");
            edge(batch, f.first());
            var sale = orderLine(prefix, f.sku(), "箱");
            sale.setQuantity(BigDecimal.ONE);
            var sourceOrder = em.find(SalesOrder.class, sale.getSalesOrderId());
            sourceOrder.setStatus(SalesOrderStatus.COMPLETED);
            if (em.find(Customer.class, "QA-CUSTOMER") == null) {
                var customer = new Customer();
                customer.setId("QA-CUSTOMER");
                customer.setFactoryId(FACTORY);
                customer.setName("QA-CUSTOMER");
                customer.setCreatedBy(7L);
                customer.setCode("QA-CUSTOMER");
                customer.setCustomerCode("QA-CUSTOMER");
                em.persist(customer);
            }
            sale.setUnitPrice(new BigDecimal("25"));
            sale.setQuotedGrossUnitPrice(new BigDecimal("30"));
            var line = em.find(SalesDeliveryItem.class, shipmentLine(delivery(f.delivery(), sale, "SHIPMENT"),
                    sale, f.first(), prefix, "箱", "1"));
            line.setUnitPrice(new BigDecimal("90")); // Quoted gross on the order remains the AR basis.
            line.setPackagingUnit("箱");
            line.setPackagingBaseUnit("盒");
            line.setPackagingFactor(factor);
            return f.withBatch(batch.getId());
        });
    }

    @Test
    void frozenScopeExcludesOtherTenantsSkusReturnsAndSharedGoodsAndDrivesReturnsAndClose() {
        Fixture f = twoLots("BOUND");
        tx(() -> {
            var batch = em.find(ProductionBatch.class, f.batchId());
            var sharedProducer = production("SHARED-PRODUCER", f.sku(), "g");
            stock("bound-foreign", "FOREIGN", OTHER, f.sku(), "g", "1");
            stock("bound-wrong-sku", "WRONG-SKU", FACTORY, "OTHER-SKU", "g", "1");
            stock("bound-return", "RTN-BOUND-0", FACTORY, f.sku(), "g", "1").setReturnOrderItemId(800L);
            stock("bound-shared", "SHARED", FACTORY, f.sku(), "g", "1");
            stock("bound-candidate", "BOUND", FACTORY, f.sku(), "g", "1");
            for (String id : List.of("bound-foreign", "bound-wrong-sku", "bound-return", "bound-shared")) edge(batch, id);
            edge(sharedProducer, "bound-shared");
            edge(sharedProducer, "bound-candidate");
            var order = orderLine("bound-master", f.sku(), "g");
            shipmentLine(delivery("bound-master", order, "MASTER"), order, f.first(), f.firstNumber(), "g", "9");
            return null;
        });
        var created = recall.create(FACTORY, f.batchId(), "确认已知批次", 7L);
        long eventId = created.getId();
        assertThat(created.getScopeIncomplete()).isTrue();
        assertThat(created.getTraceWarning()).contains("范围不全");
        assertThat(linkTargets(eventId, "FINISHED_GOODS_BATCH")).containsExactlyInAnyOrder(f.first(), f.second());
        assertThat(linkTargets(eventId, "SALES_DELIVERY")).containsExactly(f.delivery());
        assertThat(facts(eventId)).singleElement().asString().contains("\"incomplete\":true", f.first(), f.second());
        for (String id : List.of("bound-foreign", "bound-wrong-sku", "bound-return", "bound-shared", "bound-candidate")) {
            assertThat(stockStatus(id)).as(id).isEqualTo("AVAILABLE");
        }
        for (String id : List.of(f.first(), f.second())) {
            assertThat(stockStatus(id)).isEqualTo("DEFECTIVE");
            assertThat(conflict(() -> tx(() -> {
                recall.assertReleaseAllowed(FACTORY, em.find(FinishedGoodsBatch.class, id, LockModeType.PESSIMISTIC_WRITE));
                return null;
            }))).isEqualTo("RECALL_ACTIVE_RELEASE_BLOCKED");
        }
        Long sameNumberProduction = tx(() -> production(f.secondNumber(), f.sku(), "g").getId());
        assertThat(conflict(() -> recall.assertReleaseAllowed(FACTORY, sameNumberProduction)))
                .isEqualTo("RECALL_ACTIVE_RELEASE_BLOCKED");
        assertThat(assertThrows(BusinessException.class, () -> recall.get(OTHER, eventId)).getCode()).isEqualTo(403);
        assertThat(assertThrows(BusinessException.class,
                () -> recall.customerAck(FACTORY, eventId, "bound-master", "母单不能处理", 7L)).getCode()).isEqualTo(409);

        recall.customerAck(FACTORY, eventId, f.delivery(), "客户已回复", 7L);
        var reread = recall.get(FACTORY, eventId);
        assertThat(reread.getShipments()).allMatch(row -> Boolean.TRUE.equals(row.getAcknowledged()));
        Map<String, FactoryRecallDTO.ShipmentView> lines = reread.getShipments().stream()
                .collect(Collectors.toMap(FactoryRecallDTO.ShipmentView::getFinishedBatchNumber, row -> row));
        assertThat(lines).containsOnlyKeys(f.firstNumber(), f.secondNumber());
        String firstKey = lines.get(f.firstNumber()).getReturnShipmentId();
        String secondKey = lines.get(f.secondNumber()).getReturnShipmentId();
        assertThat(conflict(() -> recall.createReturn(FACTORY, eventId, f.delivery(), BigDecimal.ONE, "退货", 7L)))
                .isEqualTo("RECALL_RETURN_BATCH_REQUIRED");
        assertThat(conflict(() -> recall.createReturn(FACTORY, eventId, firstKey, new BigDecimal("2.0001"), "超量", 7L)))
                .isEqualTo("RECALL_RETURN_QUANTITY_EXCEEDED");

        var firstReturn = recall.createReturn(FACTORY, eventId, firstKey, new BigDecimal("2"), "退第一批", 7L);
        var duplicate = recall.createReturn(FACTORY, eventId, firstKey, new BigDecimal("2"), "重试", 7L);
        var secondReturn = recall.createReturn(FACTORY, eventId, secondKey, new BigDecimal("3"), "退第二批", 7L);
        assertThat(duplicate.getId()).isEqualTo(firstReturn.getId());
        assertThat(secondReturn.getId()).isNotEqualTo(firstReturn.getId());
        assertThat(conflict(() -> recall.close(FACTORY, eventId, "待处理", 7L))).isEqualTo("RECALL_CLOSE_BLOCKED");

        // Downstream approvals are separate from the recall workflow. Store completed orders and their exact isolated stock readback.
        recordCompletedReceipt(firstReturn.getId(), f.first(), "g", f.sku());
        recordCompletedReceipt(secondReturn.getId(), f.second(), "g", f.sku());
        jdbc.update("UPDATE finished_goods_batches SET status = 'AVAILABLE' WHERE id = ?", f.second());
        var openStock = assertThrows(BusinessException.class, () -> recall.close(FACTORY, eventId, "已退货", 7L));
        assertThat(openStock.getErrorCode()).isEqualTo("RECALL_CLOSE_BLOCKED");
        assertThat(openStock.getMessage()).contains(f.secondNumber());
        jdbc.update("UPDATE finished_goods_batches SET status = 'DEFECTIVE' WHERE id = ?", f.second());
        tx(() -> {
            stock("bound-late", "BOUND-LATE", FACTORY, f.sku(), "g", "0");
            edge(em.find(ProductionBatch.class, f.batchId()), "bound-late");
            return null;
        });

        assertThat(recall.get(FACTORY, eventId).getCanClose()).isTrue();
        assertThat(conflict(() -> recall.close(FACTORY, eventId, "  ", 7L))).isEqualTo("RECALL_INCOMPLETE_SCOPE_REASON_REQUIRED");
        var closed = recall.close(FACTORY, eventId, "其余血缘与货物去向请独立核实", 7L);
        assertThat(closed.getStatus()).isEqualTo("COMPLETED");
        assertThat(facts(eventId)).anyMatch(note -> note.contains("其余血缘与货物去向请独立核实"));
        assertThat(stockStatus("bound-late")).isEqualTo("AVAILABLE");
        assertThat(recall.hasRecallRecord(FACTORY, sameNumberProduction)).isTrue();
        assertThat(followUp.get(FACTORY, eventId).getStock()).extracting(FactoryRecallDTO.FollowUpStock::getFinishedGoodsBatchId)
                .contains(f.first(), f.second());
    }

    @Test
    void keepsReturnsAndCustomerRepliesSeparateForTwoShipmentsOfTheSameBatch() {
        Fixture f = twoLots("SHIPMENTS");
        String secondDelivery = "SHIPMENTS-extra-sale";
        tx(() -> {
            var order = em.createQuery("SELECT i FROM SalesOrderItem i WHERE i.salesOrderId = :id", SalesOrderItem.class)
                    .setParameter("id", "ORDER-SHIPMENTS").getSingleResult();
            var original = em.find(FinishedGoodsBatch.class, f.first());
            original.setShippedQuantity(new BigDecimal("3"));
            shipmentLine(delivery(secondDelivery, order, "SHIPMENT"), order, f.first(), f.firstNumber(), "g", "1");
            return null;
        });
        var created = recall.create(FACTORY, f.batchId(), "多张出货单", 7L);
        long eventId = created.getId();
        var rows = created.getShipments();
        assertThat(rows).hasSize(3);
        String afterFreeze = "SHIPMENTS-after-freeze";
        tx(() -> {
            var order = orderLine(afterFreeze, f.sku(), "g");
            shipmentLine(delivery(afterFreeze, order, "SHIPMENT"), order, f.first(), f.firstNumber(), "g", "1");
            em.find(FinishedGoodsBatch.class, f.first()).setShippedQuantity(new BigDecimal("4"));
            return null;
        });
        assertThat(recall.get(FACTORY, eventId).getShipments()).extracting(FactoryRecallDTO.ShipmentView::getShipmentId)
                .containsExactlyInAnyOrder(f.delivery(), f.delivery(), secondDelivery);
        String firstKey = rows.stream().filter(row -> row.getShipmentId().equals(f.delivery())
                && row.getFinishedBatchNumber().equals(f.firstNumber())).findFirst().orElseThrow().getReturnShipmentId();
        recall.customerAck(FACTORY, eventId, f.delivery(), "客户确认第一单", 7L);
        var draft = recall.createReturn(FACTORY, eventId, firstKey, BigDecimal.ONE, "首单退货", 7L);
        var other = recall.get(FACTORY, eventId).getShipments().stream()
                .filter(row -> row.getShipmentId().equals(secondDelivery)).findFirst().orElseThrow();
        assertThat(other.getAcknowledged()).isFalse();
        assertThat(other.getPendingReturnQuantity()).isZero();
        assertThat(other.getRemainingReturnQuantity()).isEqualByComparingTo(BigDecimal.ONE);
        assertThat(recall.createReturn(FACTORY, eventId, other.getReturnShipmentId(), BigDecimal.ONE, "次单退货", 7L).getId())
                .isNotEqualTo(draft.getId());
        assertThat(conflict(() -> recall.close(FACTORY, eventId, "尚未处理第二单", 7L))).isEqualTo("RECALL_CLOSE_BLOCKED");
    }

    @Test
    void transferChildCanUseHistoricalWarehouseAndAvailabilityEvidenceForOlderPeers() {
        var f = transferFixture("QA-B331", false);
        tx(() -> {
            historicalStock("qa-b331-other-warehouse", "QA-B331-OTHER-WH", FACTORY, f.sku(), "0",
                    SHIPPED_AT.minusDays(2)).setWarehouseId("QA-WH-OTHER");
            historicalStock("qa-b331-empty", "QA-B331-EMPTY", FACTORY, f.sku(), "10",
                    SHIPPED_AT.minusDays(2));
            em.flush();
            assertThat(jdbc.update("""
                    UPDATE finished_goods_batches SET updated_at = ?
                    WHERE factory_id = ? AND id IN ('qa-b331-other-warehouse', 'qa-b331-empty')
                    """, SHIPPED_AT.minusDays(1), FACTORY)).isEqualTo(2);
            return null;
        });
        var result = recall.create(FACTORY, f.batchId(), "QA-B331", 7L);
        assertThat(result.getShipments()).singleElement().satisfies(shipment ->
                assertThat(shipment.getFinishedBatchNumber()).isEqualTo(f.secondNumber()));
        assertThat(stockStatus(f.second())).isEqualTo("DEFECTIVE");
    }

    @Test
    void transferChildDoesNotExcludePeerUpdatedAfterDispatch() {
        var f = transferFixture("QA-B331-LATE", false);
        tx(() -> {
            historicalStock("qa-b331-late-peer", "QA-B331-LATE-PEER", FACTORY, f.sku(), "10",
                    SHIPPED_AT.minusDays(2)).setWarehouseId("QA-WH-OTHER");
            em.flush();
            assertThat(jdbc.update("""
                    UPDATE finished_goods_batches SET updated_at = ?
                    WHERE factory_id = ? AND id = 'qa-b331-late-peer'
                    """, SHIPPED_AT.plusDays(1), FACTORY)).isEqualTo(1);
            boolean possiblePeer = finishedGoods.recallTransferHasPossiblePeer(FACTORY, f.sku(), f.first(), f.second(),
                    SHIPPED_AT, true);
            System.out.println("B331_TIME_GATE_OBS updatedAfterDispatch=true possiblePeer=" + possiblePeer);
            assertThat(possiblePeer).isTrue();
            return null;
        });
        assertThrows(BusinessException.class, () -> recall.create(FACTORY, f.batchId(), "QA-B331-LATE", 7L));
        assertThat(stockStatus(f.second())).isEqualTo("AVAILABLE");
    }

    @ParameterizedTest
    @CsvSource({"staged,-1,1,true", "atomic-boundary,0,0,true", "atomic-earlier,-1,0,false"})
    void transferPeerTimingControlsBothRecallDirections(String scenario, long peerOffsetSeconds,
                                                        long confirmOffsetSeconds, boolean possible) {
        String prefix = "B331-TIME-" + scenario;
        var f = transferFixture(prefix, false);
        String peerId = prefix + "-peer";
        long peerProductionId = tx(() -> {
            var peerProduction = production(prefix + "-PEER", f.sku(), "kg");
            historicalStock(peerId, prefix + "-PEER", FACTORY, f.sku(), "0", SHIPPED_AT.minusDays(1));
            edge(peerProduction, peerId);
            var confirmedAt = SHIPPED_AT.plusSeconds(confirmOffsetSeconds);
            assertThat(jdbc.update("""
                    UPDATE internal_transfers SET confirmed_at = ?, received_at = ?
                    WHERE source_factory_id = ? AND id = ?
                    """, confirmedAt, confirmedAt, FACTORY, prefix)).isEqualTo(1);
            assertThat(jdbc.update("""
                    UPDATE finished_goods_batches SET updated_at = ? WHERE factory_id = ? AND id = ?
                    """, SHIPPED_AT.plusSeconds(peerOffsetSeconds), FACTORY, peerId)).isEqualTo(1);
            return peerProduction.getId();
        });

        var source = recall.preview(FACTORY, f.batchId());
        assertThat(source.getTrace().transfer().linkedDocuments()).isEqualTo(1);
        assertThat(source.getTrace().transfer().unresolvedDocuments()).isEqualTo(possible ? 1 : 0);
        assertThat(source.getScopeIncomplete()).isEqualTo(possible);
        assertThat(source.getScopedBatches()).extracting(FactoryRecallDTO.ScopedBatch::id)
                .containsExactlyElementsOf(possible ? List.of(f.first()) : List.of(f.first(), f.second()));

        var peer = recall.preview(FACTORY, peerProductionId);
        assertThat(peer.getScopeIncomplete()).isEqualTo(possible);
        if (possible) {
            assertThat(peer.getTrace().transfer().possibleDocuments()).isEqualTo(1);
        } else {
            assertThat(peer.getTrace().transfer()).isNull();
        }
    }

    @ParameterizedTest
    @CsvSource({"partial,1", "full,2", "mixed,3"})
    void previewDistinguishesExactPartialMoveFromMixedSameNumberMove(String scenario, int quantity) {
        boolean mixed = quantity == 3;
        String prefix = "B331-" + scenario;
        String sku = "SKU-" + prefix;
        long productionId = tx(() -> {
            var production = production(prefix, sku, "盒");
            var source = stock(prefix + "-source", prefix, FACTORY, sku, "盒", "0");
            source.setProducedQuantity(new BigDecimal("2"));
            var peer = stock(prefix + "-peer", prefix + "-OTHER", FACTORY, sku, "盒", "0");
            peer.setProducedQuantity(new BigDecimal("2"));
            var doc = new InternalTransfer();
            doc.setId(prefix);
            doc.setTransferNumber(prefix);
            doc.setSourceFactoryId(FACTORY);
            doc.setTargetFactoryId(FACTORY);
            doc.setSourceWarehouseId("QA-WH-1");
            doc.setTargetWarehouseId("QA-WH-2");
            doc.setTransferDate(LocalDate.now());
            doc.setTransferType(TransferType.WAREHOUSE_TO_WAREHOUSE);
            doc.setStatus(TransferStatus.APPROVED);
            em.persist(doc);
            var line = new InternalTransferItem();
            line.setTransferId(prefix);
            line.setItemType(TransferItemType.FINISHED_GOODS);
            line.setProductTypeId(sku);
            line.setSourceBatchId(source.getId());
            line.setQuantity(BigDecimal.valueOf(quantity));
            line.setUnit("盒");
            em.persist(line);
            return production.getId();
        });
        assertThat(recall.preview(FACTORY, productionId).getScopeIncomplete()).isFalse();
        assertThat(transfers.confirmTransfer(FACTORY, prefix, 7L).getStatus()).isEqualTo(TransferStatus.CONFIRMED);
        String childId = jdbc.queryForObject("SELECT target_batch_id FROM internal_transfer_items WHERE transfer_id = ?",
                String.class, prefix);
        assertThat(childId).isNotBlank();
        if (mixed) {
            tx(() -> {
                var child = em.find(FinishedGoodsBatch.class, childId);
                child.setShippedQuantity(BigDecimal.ONE);
                var order = orderLine(prefix, sku, "盒");
                shipmentLine(delivery(prefix + "-sale", order, "SHIPMENT"), order,
                        childId, child.getBatchNumber(), "盒", "1");
                return null;
            });
        }

        var preview = recall.preview(FACTORY, productionId);
        assertThat(preview.getTrace().transfer().linkedDocuments()).isEqualTo(1);
        if (mixed) {
            assertThat(preview.getTrace().status()).isEqualTo(FactoryRecallDTO.MatchStatus.PARTIAL);
            assertThat(preview.getScopeIncomplete()).isTrue();
            assertThat(preview.getTrace().transfer().unresolvedDocuments()).isEqualTo(1);
            assertThat(preview.getScopedBatches()).extracting(FactoryRecallDTO.ScopedBatch::id)
                    .containsExactly(prefix + "-source");
            assertThat(conflict(() -> recall.create(FACTORY, productionId, "混批待核对", 7L)))
                    .isEqualTo("RECALL_SHIPMENT_EVIDENCE_REQUIRED");
        } else {
            assertThat(preview.getTrace().status()).isEqualTo(FactoryRecallDTO.MatchStatus.MATCHED);
            assertThat(preview.getScopeIncomplete()).isFalse();
            assertThat(preview.getTraceWarning()).isNull();
            assertThat(preview.getTrace().transfer().unresolvedDocuments()).isZero();
            assertThat(preview.getScopedBatches()).extracting(FactoryRecallDTO.ScopedBatch::id)
                    .containsExactlyInAnyOrder(prefix + "-source", childId);
            assertThat(preview.getTrace().finishedBatches()).allSatisfy(row -> {
                int expected = row.id().equals(childId) ? quantity : 2 - quantity;
                assertThat(row.remainingInventory()).isEqualByComparingTo(BigDecimal.valueOf(expected));
                assertThat(row.shipmentCoverage()).isEqualTo(FactoryRecallDTO.ShipmentCoverage.COMPLETE);
            }).anySatisfy(row -> {
                assertThat(row.id()).isEqualTo(childId);
                assertThat(row.basis()).isEqualTo(FactoryRecallDTO.MatchBasis.TRANSFER_CHILD);
            });

            // Historical confirmed documents can have a source but no surviving destination detail.
            assertThat(jdbc.update("UPDATE internal_transfer_items SET target_batch_id = NULL WHERE transfer_id = ?",
                    prefix)).isEqualTo(1);
            var missingTarget = recall.preview(FACTORY, productionId);
            assertThat(missingTarget.getTrace().status()).isEqualTo(FactoryRecallDTO.MatchStatus.PARTIAL);
            assertThat(missingTarget.getScopeIncomplete()).isTrue();
            assertThat(missingTarget.getTrace().transfer().unresolvedDocuments()).isEqualTo(1);
            assertThat(missingTarget.getScopedBatches()).extracting(FactoryRecallDTO.ScopedBatch::id)
                    .containsExactly(prefix + "-source");
        }
    }

    @Test
    void transferChildRequiresUniqueProvenSource() {
        var proven = transferFixture("TRANSFER-PROVEN", false);
        tx(() -> historicalStock("foreign-transfer-peer", "FOREIGN-PEER", OTHER, proven.sku(), "0",
                SHIPPED_AT.minusHours(1)));
        var result = recall.create(FACTORY, proven.batchId(), "追查转仓出货", 7L);
        assertThat(result.getScopeIncomplete()).isFalse();
        assertThat(linkTargets(result.getId(), "FINISHED_GOODS_BATCH"))
                .containsExactlyInAnyOrder(proven.first(), proven.second());
        assertThat(result.getShipments()).singleElement().extracting(FactoryRecallDTO.ShipmentView::getFinishedBatchNumber)
                .isEqualTo(proven.secondNumber());
        assertThat(stockStatus(proven.second())).isEqualTo("DEFECTIVE");

        var mixed = transferFixture("TRANSFER-MIXED", true);
        var partial = recall.create(FACTORY, mixed.batchId(), "调拨待核对", 7L);
        assertThat(partial.getScopeIncomplete()).isTrue();
        assertThat(linkTargets(partial.getId(), "FINISHED_GOODS_BATCH")).containsExactly(mixed.first());
        assertThat(linkTargets(partial.getId(), "SALES_DELIVERY")).containsExactly(mixed.delivery());
        assertThat(stockStatus(mixed.second())).isEqualTo("AVAILABLE");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void freezesShipmentCommittedWhileWaitingForStockLock(boolean legacy) throws Exception {
        String prefix = legacy ? "RACE-SAME" : "RACE-MULTI";
        String lateDelivery = prefix + "-late";
        Fixture f = legacy ? tx(() -> {
            var fixture = fixture(prefix);
            var batch = production(prefix, fixture.sku(), "g");
            stock(fixture.first(), prefix, FACTORY, fixture.sku(), "g", "2");
            var order = orderLine(prefix, fixture.sku(), "g");
            shipmentLine(delivery(fixture.delivery(), order, "LEGACY"), order, fixture.first(), prefix, "g", "2");
            return new Fixture(batch.getId(), fixture.sku(), fixture.first(), null, prefix, null, fixture.delivery());
        }) : twoLots(prefix);
        long lateLine = tx(() -> {
            var order = orderLine(lateDelivery, f.sku(), "g");
            var pending = delivery(lateDelivery, order, "SHIPMENT");
            pending.setStatus(SalesDeliveryStatus.PENDING_WAREHOUSE_CONFIRM);
            return shipmentLine(pending, order, f.first(), f.firstNumber(), "g", "2");
        });
        if (legacy) {
            when(traceability.getFullTrace(FACTORY, prefix)).thenReturn(TraceabilityDTO.FullTraceResponse.builder()
                    .shipments(List.of(
                            TraceabilityDTO.ShipmentInfo.builder().shipmentNumber(f.delivery()).quantity(2d).unit("g").build(),
                            TraceabilityDTO.ShipmentInfo.builder().shipmentNumber(lateDelivery).quantity(1d).unit("g").build()))
                    .build());
        }

        var created = recallWhileStockLocked(f, connection -> {
            updateOne(connection, "UPDATE sales_delivery_records SET status = 'SHIPPED' WHERE id = ?", lateDelivery);
            updateOne(connection, "UPDATE sales_delivery_items SET delivered_quantity = 1, unit_price = 7 WHERE id = ?", lateLine);
            updateOne(connection, "UPDATE sales_delivery_item_batch_allocations SET allocated_qty = 1 WHERE delivery_item_id = ?",
                    Long.toString(lateLine));
            updateOne(connection, "UPDATE finished_goods_batches SET shipped_quantity = 3 WHERE id = ?", f.first());
        }, true);

        assertThat(linkTargets(created.getId(), "SALES_DELIVERY")).containsExactlyInAnyOrder(f.delivery(), lateDelivery);
        assertThat(created.getScopeIncomplete()).isFalse();
        assertThat(jdbc.queryForList("""
                SELECT (shipment->>'quantity')::numeric
                FROM recall_actions r, jsonb_array_elements(r.execution_notes::jsonb->'scope'->'shipments') shipment
                WHERE r.recall_event_id = ? AND shipment->>'shipmentId' = ? AND (shipment->>'unitPrice')::numeric = 7
                """, BigDecimal.class, created.getId(), lateDelivery)).singleElement()
                .satisfies(quantity -> assertThat(quantity).isEqualByComparingTo(BigDecimal.ONE));
        assertThat(jdbc.queryForObject("SELECT shipped_quantity FROM finished_goods_batches WHERE id = ?",
                BigDecimal.class, f.first())).isEqualByComparingTo("3");
        assertThat(stockStatus(f.first())).isEqualTo("DEFECTIVE");
    }

    @Test
    void rejectsTransferConfirmedWhileWaitingForStockLock() throws Exception {
        String prefix = "RACE-TRANSFER";
        var f = transferFixture(prefix, false);
        String sourceDelivery = prefix + "-source-sale";
        tx(() -> {
            em.find(InternalTransfer.class, prefix).setStatus(TransferStatus.RECEIVED);
            jdbc.update("UPDATE internal_transfer_items SET received_quantity = 4 WHERE transfer_id = ?", prefix);
            em.find(FinishedGoodsBatch.class, f.first()).setShippedQuantity(new BigDecimal("2"));
            var order = orderLine(sourceDelivery, f.sku(), "kg");
            shipmentLine(delivery(sourceDelivery, order, "SHIPMENT"), order, f.first(), f.firstNumber(), "kg", "2");
            return null;
        });

        assertThatThrownBy(() -> recallWhileStockLocked(f, connection -> {
            updateOne(connection, "UPDATE internal_transfers SET status = 'CONFIRMED' WHERE id = ?", prefix);
            updateOne(connection, "UPDATE internal_transfer_items SET received_quantity = 5 WHERE transfer_id = ?", prefix);
        }, false)).cause().isInstanceOfSatisfying(BusinessException.class, error ->
                assertThat(error.getErrorCode()).isEqualTo("RECALL_FINISHED_SCOPE_CHANGED"));
        assertUnchangedAfterScopeConflict(f);

        var retry = recall.create(FACTORY, f.batchId(), "调拨确认后重试", 7L);
        assertThat(retry.getScopeIncomplete()).isFalse();
        assertThat(linkTargets(retry.getId(), "FINISHED_GOODS_BATCH")).containsExactlyInAnyOrder(f.first(), f.second());
        assertThat(linkTargets(retry.getId(), "SALES_DELIVERY")).containsExactlyInAnyOrder(sourceDelivery, f.delivery());
    }

    @Test
    void rejectsNewLineageWhileWaitingForStockLock() throws Exception {
        var f = twoLots("RACE-LINEAGE");
        String extra = "RACE-LINEAGE-3";
        tx(() -> stock(extra, "RACE-LINEAGE-C", FACTORY, f.sku(), "g", "0"));

        assertThatThrownBy(() -> recallWhileStockLocked(f, connection -> updateOne(connection, """
                INSERT INTO batch_lineage_edges (id, factory_id, edge_type, source_type, source_id, target_type,
                                                 target_id, created_at, updated_at)
                VALUES (?, ?, 'PRODUCTION_TO_FINISHED', 'PRODUCTION_BATCH', ?, 'FINISHED_BATCH', ?, now(), now())
                """, "race-new-edge", FACTORY, f.batchId().toString(), extra), false))
                .cause().isInstanceOfSatisfying(BusinessException.class, error ->
                        assertThat(error.getErrorCode()).isEqualTo("RECALL_FINISHED_SCOPE_CHANGED"));
        assertUnchangedAfterScopeConflict(f);
        assertThat(stockStatus(extra)).isEqualTo("AVAILABLE");
        var retry = recall.create(FACTORY, f.batchId(), "血缘补全后重试", 7L);
        assertThat(linkTargets(retry.getId(), "FINISHED_GOODS_BATCH")).containsExactlyInAnyOrder(f.first(), f.second(), extra);
    }

    private FactoryRecallDTO.RecallView recallWhileStockLocked(Fixture f, LockedChange change,
                                                               boolean probeProductionLock) throws Exception {
        try (var gate = connect(); var eventGate = connect(); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            gate.setAutoCommit(false);
            eventGate.setAutoCommit(false);
            try (var statement = gate.createStatement()) {
                statement.execute("SET LOCAL search_path TO " + SCHEMA);
            }
            lock(gate, f.first(), false);
            int gatePid = backendPid(gate);
            int eventGatePid = backendPid(eventGate);
            if (probeProductionLock) {
                try (var statement = eventGate.createStatement()) {
                    // Pause persistence after the reload. The recall's earlier event lookup can still read.
                    statement.execute("LOCK TABLE " + SCHEMA + ".recall_events IN SHARE MODE");
                }
            }
            var result = pool.submit(() -> recall.create(FACTORY, f.batchId(), "并发复核 " + f.first(), 7L));
            try {
                int recallPid = await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject("""
                        SELECT MAX(pid) FROM pg_stat_activity
                        WHERE ? = ANY(pg_blocking_pids(pid)) AND lower(query) LIKE 'select%for %update%'
                        """, Integer.class, gatePid), java.util.Objects::nonNull);
                change.apply(gate);
                gate.commit();
                if (probeProductionLock) {
                    await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject(
                            "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, eventGatePid, recallPid));
                    try (var probe = connect(); var statement = probe.prepareStatement(
                            "SELECT id FROM " + SCHEMA + ".production_batches WHERE id = ? FOR UPDATE NOWAIT")) {
                        statement.setLong(1, f.batchId());
                        assertThatThrownBy(statement::executeQuery)
                                .isInstanceOfSatisfying(SQLException.class, error -> assertThat(error.getSQLState()).isEqualTo("55P03"));
                    }
                    eventGate.commit();
                }
                return result.get(15, TimeUnit.SECONDS);
            } finally {
                gate.rollback();
                eventGate.rollback();
            }
        }
    }

    private void assertUnchangedAfterScopeConflict(Fixture f) {
        assertThat(stockStatus(f.first())).isEqualTo("AVAILABLE");
        assertThat(stockStatus(f.second())).isEqualTo("AVAILABLE");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recall_events WHERE trigger_reason = ?",
                Long.class, "并发复核 " + f.first())).isZero();
    }

    private static int backendPid(Connection connection) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery("SELECT pg_backend_pid()")) {
            assertThat(result.next()).isTrue();
            return result.getInt(1);
        }
    }

    private static void updateOne(Connection connection, String sql, Object... values) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    @FunctionalInterface
    private interface LockedChange {
        void apply(Connection connection) throws SQLException;
    }

    @Test
    void concurrentRequestsLockEachLotInIdOrderAndDeduplicate() throws Exception {
        Fixture f = twoLots("LOCK");
        try (var gate = connect(); var probe = connect(); var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            gate.setAutoCommit(false);
            probe.setAutoCommit(false);
            lock(gate, f.second(), false);
            var first = pool.submit(() -> recall.create(FACTORY, f.batchId(), "并发一", 7L));
            try {
                int firstPid = await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject("""
                        SELECT MAX(pid) FROM pg_stat_activity WHERE datname = current_database()
                        AND wait_event_type = 'Lock' AND query LIKE ? AND lower(query) LIKE 'select%for %update%'
                        """, Integer.class, "%" + SCHEMA + ".finished_goods_batches%"), java.util.Objects::nonNull);
                assertThatThrownBy(() -> lock(probe, f.first(), true)).isInstanceOfSatisfying(SQLException.class,
                        error -> assertThat(error.getSQLState()).isEqualTo("55P03"));
                probe.rollback();
                var second = pool.submit(() -> recall.create(FACTORY, f.batchId(), "并发二", 7L));
                await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject("""
                        SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database()
                        AND wait_event_type = 'Lock' AND ? = ANY(pg_blocking_pids(pid))
                        """, Integer.class, firstPid) > 0);
                gate.commit();
                var one = first.get(15, TimeUnit.SECONDS);
                var two = second.get(15, TimeUnit.SECONDS);
                assertThat(one.getId()).isEqualTo(two.getId());
                assertThat(facts(one.getId())).hasSize(1);
                assertThat(linkTargets(one.getId(), "FINISHED_GOODS_BATCH")).containsExactlyInAnyOrder(f.first(), f.second());
            } finally {
                gate.rollback();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recallRaceWithPassedBatchReleaseKeepsLinkedGoodsIsolated(boolean recallFirst) throws Exception {
        String prefix = recallFirst ? "PLAN-FREEZE-FIRST" : "PLAN-RELEASE-FIRST";
        String plan = "P-" + prefix;
        String unrelated = prefix + "-free";
        Long siblingId = tx(() -> {
            var sibling = production(prefix + "-OTHER", "SKU-" + prefix, "g");
            sibling.setProductionPlanId(plan);
            sibling.setQualityStatus(QualityStatus.PASSED);
            return sibling.getId();
        });
        Fixture f = twoLots(prefix);
        tx(() -> {
            var anchor = em.find(ProductionBatch.class, f.batchId());
            anchor.setProductionPlanId(plan);
            anchor.setQualityStatus(QualityStatus.PASSED);
            for (String id : List.of(f.first(), f.second())) {
                var batch = em.find(FinishedGoodsBatch.class, id);
                batch.setProductionPlanId(plan);
                batch.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
            }
            var batch = stock(unrelated, prefix + "-UNRELATED", FACTORY, f.sku(), "g", "0");
            batch.setProductionPlanId(plan);
            batch.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
            edge(em.find(ProductionBatch.class, siblingId), unrelated);
            return null;
        });
        assertThat(siblingId).isLessThan(f.batchId());
        assertThat(disposition.listPassedBatchesWithHeldGoods(FACTORY)).filteredOn(item -> plan.equals(item.productionPlanId()))
                .singleElement().extracting(QualityDispositionInventoryService.HeldGoodsBatch::releasableNow).isEqualTo(3);

        var firstPid = new CompletableFuture<Integer>();
        var letFirstCommit = new CountDownLatch(1);
        Callable<FactoryRecallDTO.RecallView> freeze = () -> tx(() -> {
            var result = recall.create(FACTORY, f.batchId(), "计划级放行并发核对", 7L);
            if (recallFirst) {
                // Corrected live lineage points at the other batch. The freeze link still names the exact goods.
                assertThat(jdbc.update("UPDATE batch_lineage_edges SET source_id = ? WHERE factory_id = ? AND target_id = ?",
                        siblingId.toString(), FACTORY, f.first())).isEqualTo(1);
                waitBeforeCommit(firstPid, letFirstCommit);
            }
            return result;
        });
        Callable<QualityDispositionInventoryService.InventoryDispositionResult> release = () -> tx(() -> {
            var result = disposition.releaseHeldGoodsOfPassedBatch(FACTORY, siblingId);
            if (!recallFirst) waitBeforeCommit(firstPid, letFirstCommit);
            return result;
        });
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var freezeResult = recallFirst ? threads.submit(freeze) : null;
            var releaseResult = recallFirst ? null : threads.submit(release);
            try {
                int blocker = firstPid.get(20, TimeUnit.SECONDS);
                if (recallFirst) releaseResult = threads.submit(release);
                else freezeResult = threads.submit(freeze);
                await().atMost(Duration.ofSeconds(15)).until(() -> jdbc.queryForObject("""
                        SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database()
                        AND wait_event_type = 'Lock' AND ? = ANY(pg_blocking_pids(pid))
                        """, Integer.class, blocker) > 0);
                letFirstCommit.countDown();
                var event = freezeResult.get(20, TimeUnit.SECONDS);
                var result = releaseResult.get(20, TimeUnit.SECONDS);
                assertThat(stockStatus(unrelated)).isEqualTo("AVAILABLE");
                assertThat(stockStatus(f.first())).isEqualTo("DEFECTIVE");
                assertThat(stockStatus(f.second())).isEqualTo("DEFECTIVE");
                if (recallFirst) {
                    assertThat(result.getFinishedGoodsReleased()).isEqualTo(1);
                    assertThat(result.getFinishedGoodsHeld()).isEqualTo(2);
                    assertThat(result.getFinishedGoodsNotice()).contains("召回批次的成品 2 个");
                    jdbc.update("UPDATE recall_events SET status = 'COMPLETED' WHERE id = ?", event.getId());
                    var repeat = disposition.releaseHeldGoodsOfPassedBatch(FACTORY, siblingId);
                    assertThat(repeat.getFinishedGoodsReleased()).isZero();
                    assertThat(repeat.getFinishedGoodsHeld()).isEqualTo(2);
                    assertThat(repeat.getFinishedGoodsNotice()).contains("召回批次的成品 2 个");
                    assertThat(disposition.listPassedBatchesWithHeldGoods(FACTORY)).noneMatch(item -> plan.equals(item.productionPlanId()));
                } else {
                    assertThat(result.getFinishedGoodsReleased()).isEqualTo(3);
                    assertThat(result.getFinishedGoodsHeld()).isZero();
                }
            } finally {
                letFirstCommit.countDown();
            }
        }
    }

    @Test
    void reviewedDispositionAndPassedBatchReleaseUseTheSamePlanLockOrder() throws Exception {
        String plan = "QA-B326-PLAN";
        String inspectionId = "QA-B326-INSPECTION";
        Long low = tx(() -> {
            var earlier = production("QA-B326-LOW", "QA-B326-SKU", "kg");
            earlier.setProductionPlanId(plan);
            earlier.setQualityStatus(QualityStatus.PASSED);
            var later = production("QA-B326-HIGH", "QA-B326-SKU", "kg");
            later.setProductionPlanId(plan);
            later.setQualityStatus(QualityStatus.FAILED);
            var inspection = new QualityInspection();
            inspection.setId(inspectionId);
            inspection.setFactoryId(FACTORY);
            inspection.setProductionBatchId(later.getId());
            inspection.setInspectorId(7L);
            inspection.setInspectionDate(LocalDate.now());
            inspection.setSampleSize(BigDecimal.ONE);
            inspection.setPassCount(BigDecimal.ZERO);
            inspection.setFailCount(BigDecimal.ONE);
            inspection.setPassRate(BigDecimal.ZERO);
            inspection.setResult("FAIL");
            em.persist(inspection);
            return earlier.getId();
        });
        var releasePid = new CompletableFuture<Integer>();
        var proceed = new CountDownLatch(1);
        var reviewedPid = new CompletableFuture<Integer>();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var release = threads.submit(() -> tx(() -> {
                productionBatches.findByIdAndFactoryIdForUpdate(low, FACTORY).orElseThrow();
                waitBeforeCommit(releasePid, proceed);
                return disposition.releaseHeldGoodsOfPassedBatch(FACTORY, low);
            }));
            try {
                int blocker = releasePid.get(20, TimeUnit.SECONDS);
                var reviewed = threads.submit(() -> tx(() -> {
                    reviewedPid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                    var inspection = decisionGuard.lockInspection(FACTORY, em.find(QualityInspection.class, inspectionId));
                    return disposition.applyDisposition(inspection, DispositionAction.SCRAP, true);
                }));
                int waiter = reviewedPid.get(20, TimeUnit.SECONDS);
                await().atMost(Duration.ofSeconds(15)).until(() -> Boolean.TRUE.equals(jdbc.queryForObject(
                        "SELECT ? = ANY(pg_blocking_pids(?))", Boolean.class, blocker, waiter)));
                proceed.countDown();
                assertThat(release.get(20, TimeUnit.SECONDS).getBatchQualityStatus()).isEqualTo("PASSED");
                assertThat(reviewed.get(20, TimeUnit.SECONDS).getBatchQualityStatus()).isEqualTo("SCRAPPED");
            } finally {
                proceed.countDown();
            }
        }
    }

    private void waitBeforeCommit(CompletableFuture<Integer> firstPid, CountDownLatch letFirstCommit) {
        firstPid.complete(jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
        try {
            assertThat(letFirstCommit.await(25, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted before committing the first transaction", e);
        }
    }

    @Test
    void failureAfterFreezeAndLinksRollsEverythingBack() {
        Fixture f = twoLots("ROLLBACK");
        jdbc.execute("ALTER TABLE recall_actions ADD CONSTRAINT recall_test_reject_audit "
                + "CHECK (execution_notes NOT LIKE '%ROLLBACK-A%')");
        try {
            assertThatThrownBy(() -> recall.create(FACTORY, f.batchId(), "回滚验证", 7L))
                    .hasStackTraceContaining("recall_test_reject_audit");
            assertThat(stockStatus(f.first())).isEqualTo("AVAILABLE");
            assertThat(stockStatus(f.second())).isEqualTo("AVAILABLE");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recall_events WHERE trigger_reason = '回滚验证'", Long.class)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM business_links WHERE owner_type = 'RECALL_EVENT' AND target_id IN (?, ?, ?, ?)",
                    Long.class, f.batchId().toString(), f.first(), f.second(), f.delivery())).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM recall_actions WHERE execution_notes LIKE '%ROLLBACK-A%'", Long.class)).isZero();
        } finally {
            jdbc.execute("ALTER TABLE recall_actions DROP CONSTRAINT recall_test_reject_audit");
        }
        var retry = recall.create(FACTORY, f.batchId(), "回滚后重试", 7L);
        assertThat(stockStatus(f.first())).isEqualTo("DEFECTIVE");
        assertThat(stockStatus(f.second())).isEqualTo("DEFECTIVE");
        assertThat(facts(retry.getId())).hasSize(1);
    }

    private Fixture twoLots(String prefix) {
        return tx(() -> {
            var f = fixture(prefix);
            var batch = production(prefix, f.sku(), "g");
            stock(f.first(), f.firstNumber(), FACTORY, f.sku(), "g", "2");
            stock(f.second(), f.secondNumber(), FACTORY, f.sku(), "g", "3");
            edge(batch, f.second()); // Discover in reverse order. Stock locks still follow IDs.
            edge(batch, f.first());
            var order = orderLine(prefix, f.sku(), "g");
            var delivery = delivery(f.delivery(), order, "SHIPMENT");
            shipmentLine(delivery, order, f.first(), f.firstNumber(), "g", "2");
            shipmentLine(delivery, order, f.second(), f.secondNumber(), "g", "3");
            return f.withBatch(batch.getId());
        });
    }

    private Fixture transferFixture(String prefix, boolean mixed) {
        return tx(() -> {
            var f = fixture(prefix);
            var batch = production(prefix, f.sku(), "kg");
            var source = historicalStock(f.first(), f.firstNumber(), FACTORY, f.sku(), mixed ? "2" : "0", SHIPPED_AT.minusDays(1));
            var child = historicalStock(f.second(), f.secondNumber(), FACTORY, f.sku(), mixed ? "0" : "2", SHIPPED_AT.plusSeconds(1));
            if (mixed) {
                var peer = historicalStock(prefix + "-peer", prefix + "-PEER", FACTORY, f.sku(), "0", SHIPPED_AT.minusHours(1));
                peer.setDeletedAt(SHIPPED_AT.plusDays(2));
            }
            edge(batch, source.getId());
            InternalTransfer transfer = new InternalTransfer();
            transfer.setId(prefix);
            transfer.setTransferNumber(prefix);
            transfer.setSourceFactoryId(FACTORY);
            transfer.setTargetFactoryId(FACTORY);
            transfer.setSourceWarehouseId("QA-WH-1");
            transfer.setTargetWarehouseId("QA-WH-2");
            transfer.setTransferDate(SHIPPED_AT.toLocalDate());
            transfer.setTransferType(TransferType.WAREHOUSE_TO_WAREHOUSE);
            transfer.setStatus(TransferStatus.CONFIRMED);
            transfer.setShippedAt(SHIPPED_AT);
            transfer.setReceivedAt(SHIPPED_AT);
            transfer.setConfirmedAt(SHIPPED_AT);
            em.persist(transfer);
            InternalTransferItem item = new InternalTransferItem();
            item.setTransferId(transfer.getId());
            item.setItemType(TransferItemType.FINISHED_GOODS);
            item.setProductTypeId(f.sku());
            item.setSourceBatchId(source.getId());
            item.setTargetBatchId(child.getId());
            item.setQuantity(new BigDecimal("5"));
            item.setReceivedQuantity(new BigDecimal("5"));
            item.setUnit("kg");
            em.persist(item);
            var order = orderLine(prefix, f.sku(), "kg");
            var sold = mixed ? source : child;
            shipmentLine(delivery(f.delivery(), order, "SHIPMENT"), order, sold.getId(), sold.getBatchNumber(), "kg", "2");
            return f.withBatch(batch.getId());
        });
    }

    private static Fixture fixture(String prefix) {
        return new Fixture(null, "SKU-" + prefix, prefix + "-1", prefix + "-2", prefix + "-A", prefix + "-B", prefix + "-sale");
    }

    private ProductionBatch production(String number, String sku, String unit) {
        var batch = new ProductionBatch();
        batch.setFactoryId(FACTORY);
        batch.setBatchNumber(number);
        batch.setProductTypeId(sku);
        batch.setProductName("测试品 " + sku);
        batch.setQuantity(BigDecimal.TEN);
        batch.setUnit(unit);
        batch.setStatus(ProductionBatchStatus.COMPLETED);
        em.persist(batch);
        return batch;
    }

    private FinishedGoodsBatch stock(String id, String number, String factory, String sku, String unit, String shipped) {
        var stock = new FinishedGoodsBatch();
        stock.setId(id);
        stock.setFactoryId(factory);
        stock.setBatchNumber(number);
        stock.setProductTypeId(sku);
        stock.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        stock.setProducedQuantity(BigDecimal.TEN);
        stock.setShippedQuantity(new BigDecimal(shipped));
        stock.setReservedQuantity(BigDecimal.ZERO);
        stock.setUnit(unit);
        stock.setWarehouseId("QA-WH-1");
        em.persist(stock);
        return stock;
    }

    private FinishedGoodsBatch historicalStock(String id, String number, String factory, String sku, String shipped,
                                               LocalDateTime createdAt) {
        var stock = stock(id, number, factory, sku, "kg", shipped);
        // Auditing can set @CreatedDate on persist in a shared test JVM. Seed the historical time after insert.
        em.flush();
        assertThat(jdbc.update("UPDATE finished_goods_batches SET created_at = ? WHERE factory_id = ? AND id = ?",
                createdAt, factory, id)).isEqualTo(1);
        return stock;
    }

    private void edge(ProductionBatch production, String stockId) {
        var edge = new BatchLineageEdge();
        edge.setFactoryId(FACTORY);
        edge.setEdgeType("PRODUCTION_TO_FINISHED");
        edge.setSourceType("PRODUCTION_BATCH");
        edge.setSourceId(production.getId().toString());
        edge.setTargetType("FINISHED_BATCH");
        edge.setTargetId(stockId);
        em.persist(edge);
    }

    private SalesOrderItem orderLine(String id, String sku, String unit) {
        ownCustomer();
        var order = new SalesOrder();
        order.setId("ORDER-" + id);
        order.setFactoryId(FACTORY);
        order.setOrderNumber(id);
        order.setCustomerId("QA-CUSTOMER");
        order.setOrderDate(LocalDate.of(2026, 10, 1));
        order.setCreatedBy(7L);
        em.persist(order);
        var line = new SalesOrderItem();
        line.setSalesOrderId(order.getId());
        line.setProductTypeId(sku);
        line.setQuantity(BigDecimal.TEN);
        line.setUnit(unit);
        line.setUnitPrice(BigDecimal.ONE);
        em.persist(line);
        return line;
    }

    /**
     * 销售订单 / 出货单上的客户在真实数据里是本厂客户档案; B088 起退货按「本厂客户」校验对方,
     * 夹具缺这行时召回退货会被当成别厂 / 不存在的客户 404。
     */
    private void ownCustomer() {
        if (em.find(com.cretas.aims.entity.Customer.class, "QA-CUSTOMER") != null) {
            return;
        }
        var customer = new com.cretas.aims.entity.Customer();
        customer.setId("QA-CUSTOMER");
        customer.setFactoryId(FACTORY);
        customer.setCode("QA-CUSTOMER");
        customer.setCustomerCode("QA-CUSTOMER");
        customer.setName("召回夹具客户");
        customer.setIsActive(true);
        customer.setCreatedBy(7L);
        em.persist(customer);
    }

    private SalesDeliveryRecord delivery(String id, SalesOrderItem orderLine, String role) {
        var delivery = new SalesDeliveryRecord();
        delivery.setId(id);
        delivery.setFactoryId(FACTORY);
        delivery.setDeliveryNumber(id);
        delivery.setDeliveryDate(SHIPPED_AT.toLocalDate());
        delivery.setCustomerId("QA-CUSTOMER");
        delivery.setSalesOrderId(orderLine.getSalesOrderId());
        delivery.setStatus(SalesDeliveryStatus.SHIPPED);
        delivery.setRecordRole(role);
        delivery.setShippedBy(7L);
        em.persist(delivery);
        return delivery;
    }

    private long shipmentLine(SalesDeliveryRecord delivery, SalesOrderItem orderLine, String stockId,
                              String stockNumber, String unit, String quantity) {
        var line = new SalesDeliveryItem();
        line.setDeliveryRecordId(delivery.getId());
        line.setSalesOrderItemId(orderLine.getId());
        line.setProductTypeId(orderLine.getProductTypeId());
        line.setDeliveredQuantity(new BigDecimal(quantity));
        line.setUnit(unit);
        line.setUnitPrice(BigDecimal.ONE);
        em.persist(line);
        var allocation = new SalesDeliveryItemBatchAllocation();
        allocation.setFactoryId(FACTORY);
        allocation.setDeliveryItemId(line.getId().toString());
        allocation.setFinishedGoodsBatchId(stockId);
        allocation.setBatchNumber(stockNumber);
        allocation.setAllocatedQty(new BigDecimal(quantity));
        allocation.setUnit(unit);
        em.persist(allocation);
        return line.getId();
    }

    private void recordCompletedReceipt(String returnId, String originalBatch, String unit, String sku) {
        tx(() -> {
            var order = em.find(ReturnOrder.class, returnId);
            var item = order.getItems().getFirst();
            assertThat(item.getSourceFinishedGoodsBatchId()).isEqualTo(originalBatch);
            var stock = stock("return-" + returnId, "RTN-" + order.getReturnNumber() + "-1", FACTORY, sku, unit, "0");
            stock.setProducedQuantity(item.getQuantity());
            stock.setReturnOrderItemId(item.getId());
            stock.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
            order.setStatus(com.cretas.aims.entity.enums.ReturnOrderStatus.COMPLETED);
            return null;
        });
    }

    private <T> T tx(Supplier<T> action) {
        return new TransactionTemplate(transactionManager).execute(ignored -> action.get());
    }

    private String stockStatus(String id) {
        return jdbc.queryForObject("SELECT status FROM finished_goods_batches WHERE id = ?", String.class, id);
    }

    private List<String> linkTargets(long eventId, String type) {
        return jdbc.queryForList("SELECT target_id FROM business_links WHERE owner_type = 'RECALL_EVENT' AND owner_id = ? AND target_type = ?",
                String.class, String.valueOf(eventId), type);
    }

    private List<String> facts(long eventId) {
        return jdbc.queryForList("SELECT execution_notes FROM recall_actions WHERE recall_event_id = ?", String.class, eventId);
    }

    private static String conflict(org.junit.jupiter.api.function.Executable action) {
        var ex = assertThrows(BusinessException.class, action);
        assertThat(ex.getCode()).isEqualTo(409);
        return ex.getErrorCode();
    }

    private static void lock(Connection connection, String id, boolean immediate) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT id FROM " + SCHEMA
                + ".finished_goods_batches WHERE id = ? FOR UPDATE" + (immediate ? " NOWAIT" : ""))) {
            statement.setString(1, id);
            try (var rows = statement.executeQuery()) { assertThat(rows.next()).isTrue(); }
        }
    }

    private static String url() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String password() { return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""); }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(url(), System.getenv("CRETAS_WORKFLOW_PG_USER"), password());
    }

    private record Fixture(Long batchId, String sku, String first, String second,
                           String firstNumber, String secondNumber, String delivery) {
        Fixture withBatch(Long id) { return new Fixture(id, sku, first, second, firstNumber, secondNumber, delivery); }
    }
}
