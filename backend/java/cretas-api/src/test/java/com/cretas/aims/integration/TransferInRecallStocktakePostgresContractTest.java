package com.cretas.aims.integration;

import com.cretas.aims.dto.quality.FactoryRecallDTO;
import com.cretas.aims.entity.DisposalRecord;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.enums.TransferItemType;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.TransferType;
import com.cretas.aims.entity.factory.FactoryStocktake;
import com.cretas.aims.entity.factory.FactoryStocktakeItem;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.repository.DisposalRecordRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.factory.FactoryStocktakeRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.InternalTransferRepository;
import com.cretas.aims.service.DisposalRecordService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.TraceabilityService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.factory.FactoryStocktakeService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.factory.impl.FactoryStocktakeServiceImpl;
import com.cretas.aims.service.finance.AccountingPeriodService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.DisposalCostAccountingService;
import com.cretas.aims.service.impl.LinkArrayServiceImpl;
import com.cretas.aims.service.inventory.FinishedGoodsReservationLock;
import com.cretas.aims.service.inventory.TransferService;
import com.cretas.aims.service.inventory.impl.ReturnOrderServiceImpl;
import com.cretas.aims.service.inventory.impl.TransferServiceImpl;
import com.cretas.aims.service.quality.FactoryRecallService;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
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
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B325 F1 真 PG: 召回在途的来源批调入后建出的不合格批, 经「报损扣空 → 盘盈」仍不回可售;
 * 召回跟进能看到调出去向。召回是在来源厂真走 FactoryRecallService.create (同号 legacy 范围) 冻结的,
 * 调拨、报损审批、盘点生效都是真实 service 入口。替身只有与本题无关的边界: 追溯出货行 (喂给召回的出货证据)、
 * 报损成本凭证、会计期间、应收应付、仓库解析、原料均价、低库存事件。
 */
@SpringBootTest(classes = TransferInRecallStocktakePostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=create", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=3"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class TransferInRecallStocktakePostgresContractTest {
    private static final String SCHEMA = "transfer_recall_st_" + UUID.randomUUID().toString().replace("-", "");
    private static final String SOURCE_WAREHOUSE = "FG-SOURCE-WAREHOUSE";
    private static final String TARGET_WAREHOUSE = "FG-TARGET-WAREHOUSE";
    private static final long OPERATOR = 1L;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({FinishedGoodsRecallGuard.class, TransferServiceImpl.class, ReturnOrderServiceImpl.class,
            FinishedGoodsReservationLock.class, DisposalRecordService.class, FactoryStocktakeServiceImpl.class,
            LinkArrayServiceImpl.class, UnitContractServiceImpl.class})
    // 两个召回读取器是包内可见, 按名字扫进来
    @ComponentScan(basePackages = "com.cretas.aims.service.quality", useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(type = FilterType.REGEX,
                    pattern = "com\\.cretas\\.aims\\.service\\.quality\\.FactoryRecall(Service|TraceReader|TransferReader)"))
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
    @MockBean ArApService arApService;
    @MockBean DisposalCostAccountingService disposalCostAccounting;
    @MockBean TraceabilityService traceability;
    @Autowired TransferService transfers;
    @Autowired FactoryRecallService recall;
    @Autowired DisposalRecordService disposals;
    @Autowired DisposalRecordRepository disposalRecords;
    @Autowired FactoryStocktakeService stocktakes;
    @Autowired FactoryStocktakeRepository stocktakeRecords;
    @Autowired FactoryRepository factories;
    @Autowired ProductTypeRepository products;
    @Autowired FinishedGoodsBatchRepository batches;
    @Autowired InternalTransferRepository transferOrders;
    @Autowired InternalTransferItemRepository transferItems;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired EntityManager entityManager;

    /**
     * 召回: 来源批在途时来源厂发起真实召回 → 调入批 DEFECTIVE, 召回跟进列出这条调出去向 (在途→已调入);
     * 报损扣空 → DEPLETED; 盘盈 3 → 仍 DEFECTIVE, 三个可售池都不含它。
     * 对照 (未召回): 同一条链 → 调入批 AVAILABLE, 扣空 DEPLETED, 盘盈后回到 AVAILABLE, 可用量恰好 3。
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void recalledTransferInStaysOutOfSaleAfterDisposalToEmptyAndStocktakeGain(boolean recalled) {
        String from = newFactory();
        String to = newFactory();
        String sku = newProduct(from);
        var shipped = batches.saveAndFlush(source(from, sku, "F1-SOURCE-" + UUID.randomUUID().toString().substring(0, 6)));
        String transferId = approvedTransfer(from, to, sku, shipped.getId());
        transfers.shipTransfer(from, transferId, OPERATOR);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        Long eventId = null;
        if (recalled) {
            eventId = FinishedGoodsRecallFixture.legacyRecallFreeze(transaction, entityManager, traceability, recall,
                    batches.findById(shipped.getId()).orElseThrow(), new BigDecimal("2"));
            assertThat(recall.get(from, eventId).getTransferredBatches()).as("在途时召回跟进看到的调出去向")
                    .singleElement().satisfies(row -> {
                        assertThat(row.transferStatus()).isEqualTo(TransferStatus.SHIPPED.name());
                        assertThat(row.targetFactoryId()).isEqualTo(to);
                        assertThat(row.targetBatchId()).isNull();
                        assertThat(row.sourceBatchId()).isEqualTo(shipped.getId());
                    });
        }

        transfers.receiveTransfer(to, transferId, OPERATOR);
        InternalTransfer confirmed = transfers.confirmTransfer(to, transferId, OPERATOR);
        String targetId = confirmed.getItems().get(0).getTargetBatchId();
        FinishedGoodsBatch received = batches.findById(targetId).orElseThrow();
        assertThat(received.getFactoryId()).isEqualTo(to);
        assertThat(received.getProducedQuantity()).isEqualByComparingTo("10");
        assertThat(received.getUnitCost()).isEqualByComparingTo("2.50");
        assertThat(received.getStatus()).as("调入后状态").isEqualTo(recalled
                ? FinishedGoodsBatch.Status.DEFECTIVE : FinishedGoodsBatch.Status.AVAILABLE);
        if (recalled) {
            assertThat(received.getRemark()).as("不合格原因留痕").contains("召回").contains("调拨单");
            FactoryRecallDTO.RecallView followUp = recall.get(from, eventId);
            assertThat(followUp.getTransferredBatches()).as("调入后召回跟进看到的调出去向")
                    .singleElement().satisfies(row -> {
                        assertThat(row.transferStatus()).isEqualTo(TransferStatus.CONFIRMED.name());
                        assertThat(row.targetBatchId()).isEqualTo(targetId);
                        assertThat(row.quantity()).isEqualByComparingTo("10");
                    });
        }

        // 报损扣空: 真实报损审批入口
        var disposal = new DisposalRecord();
        disposal.setFactoryId(to);
        disposal.setFinishedGoodsBatchId(targetId);
        disposal.setDisposalQuantity(BigDecimal.TEN);
        disposal.setDisposalType("SCRAP");
        disposal.setDisposalDate(LocalDateTime.now());
        disposal.setQuantityUnit("g");
        Long disposalId = disposalRecords.saveAndFlush(disposal).getId();
        disposals.approveDisposal(to, disposalId, 1, "测试审批", "platform_super_admin");
        FinishedGoodsBatch emptied = batches.findById(targetId).orElseThrow();
        assertThat(emptied.getProducedQuantity()).isEqualByComparingTo("0");
        assertThat(emptied.getStatus()).as("报损扣空后状态").isEqualTo(FinishedGoodsBatch.Status.DEPLETED);

        // 盘盈: 真实盘点生效入口
        String stocktakeId = transaction.execute(status -> {
            var stocktake = new FactoryStocktake();
            stocktake.setFactoryId(to);
            stocktake.setStocktakeNo("F1-ST-" + UUID.randomUUID().toString().substring(0, 6));
            stocktake.setWarehouseId(TARGET_WAREHOUSE);
            stocktake.setPeriodMonth("2026-12");
            stocktake.setInventoryScope(FactoryStocktake.InventoryScope.FINISHED_GOODS);
            stocktake.setStatus(FactoryStocktake.Status.APPROVED);
            stocktake.setInitiatedBy(OPERATOR);
            stocktake.setInitiatedAt(LocalDateTime.now());
            var item = new FactoryStocktakeItem();
            item.setStocktake(stocktake);
            item.setFinishedGoodsBatchId(targetId);
            item.setProductTypeId(sku);
            item.setQuantityUnit("g");
            item.setSystemQty(BigDecimal.ZERO);
            item.setActualQty(new BigDecimal("3"));
            stocktake.setItems(List.of(item));
            return stocktakeRecords.saveAndFlush(stocktake).getId();
        });
        stocktakes.apply(stocktakeId, to, OPERATOR);

        FinishedGoodsBatch after = batches.findById(targetId).orElseThrow();
        assertThat(after.getProducedQuantity()).isEqualByComparingTo("3");
        var pools = FinishedGoodsRecallFixture.sellablePools(batches, after);
        if (recalled) {
            assertThat(after.getStatus()).as("盘盈后状态").isEqualTo(FinishedGoodsBatch.Status.DEFECTIVE);
            assertThat(pools.available()).isEqualByComparingTo("0");
            assertThat(pools.fefo()).isFalse();
            assertThat(pools.reservable()).isFalse();
        } else {
            assertThat(after.getStatus()).as("盘盈后状态").isEqualTo(FinishedGoodsBatch.Status.AVAILABLE);
            assertThat(pools.available()).isEqualByComparingTo("3");
            assertThat(pools.fefo()).isTrue();
            assertThat(pools.reservable()).isTrue();
        }
    }

    private String newFactory() {
        Factory factory = new Factory();
        factory.setId("F1-PG-" + UUID.randomUUID().toString().substring(0, 8));
        factory.setName(factory.getId());
        return factories.saveAndFlush(factory).getId();
    }

    private String newProduct(String factory) {
        ProductType product = new ProductType();
        product.setId("F1-SKU-" + factory);
        product.setFactoryId(factory);
        product.setCode(product.getId());
        product.setName("调入召回测试成品");
        product.setUnit("g");
        return products.saveAndFlush(product).getId();
    }

    private FinishedGoodsBatch source(String factory, String sku, String number) {
        var batch = new FinishedGoodsBatch();
        batch.setFactoryId(factory);
        batch.setProductTypeId(sku);
        batch.setBatchNumber(number);
        batch.setWarehouseId(SOURCE_WAREHOUSE);
        batch.setUnit("g");
        batch.setProducedQuantity(new BigDecimal("12"));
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
        item.setItemName("调入召回测试成品");
        item.setUnit("g");
        item.setQuantity(BigDecimal.TEN);
        item.setSourceBatchId(firstBatch);
        transferItems.saveAndFlush(item);
        return id;
    }
}
