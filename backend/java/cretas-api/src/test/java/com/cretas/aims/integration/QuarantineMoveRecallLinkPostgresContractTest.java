package com.cretas.aims.integration;

import com.cretas.aims.dto.quality.FactoryRecallDTO;
import com.cretas.aims.dto.traceability.TraceabilityDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.DisposalRecord;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.common.BusinessLink;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.ReturnOrderStatus;
import com.cretas.aims.entity.enums.ReturnType;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.TransferItemType;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.TransferType;
import com.cretas.aims.entity.factory.FactoryStocktake;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.entity.factory.FactoryStocktakeItem;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.inventory.ReturnOrder;
import com.cretas.aims.entity.inventory.ReturnOrderItem;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.DisposalRecordRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.factory.FactoryStocktakeRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.InternalTransferItemRepository;
import com.cretas.aims.repository.inventory.InternalTransferRepository;
import com.cretas.aims.service.DisposalRecordService;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.TraceabilityService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.canvas.FactoryThresholdValueWriter;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy.QuarantineMoveMode;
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
import com.cretas.aims.service.quality.quarantine.QuarantineMoveService;
import com.cretas.aims.service.quality.quarantine.QuarantineMoveService.MoveResult;
import com.cretas.aims.service.quality.quarantine.QuarantineSettingsService;
import com.cretas.aims.service.quality.release.QcReleaseService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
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
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * F4-RECALL-LINK-1202 (QC-F4 审查 F-2, 保守方案「拒绝」): 在办召回关联、处置未结的退货回库批不移入隔离仓。
 *
 * <p>真 Spring 上下文 + 真 PostgreSQL (独立 schema): 召回走真实 {@link FactoryRecallService#create} 同号冻结、
 * 客户回复、登记退货、结案; 移库走两个真实入口 (专门通道 moveHeldFinishedGoods / 普通同厂调拨 confirmTransfer);
 * 退回批报废走真实报损审批。替身只有与本题无关的边界: 追溯出货行 (喂给召回的出货证据)、会计期间、应收应付、
 * 报损成本凭证、原料服务、低库存事件。
 *
 * <p>每次被拒都读回: 各仓数量前后不变、本厂零移库流水、调拨单只有测试自己建的。阴性对照 (召回结案后 / 非退货批)
 * 照常移库且数量守恒、流水成对。
 *
 * <p>F-3 (在 B325 恢复入口上): QUARANTINE_CHANNEL 移入建出的不合格新批, 报损扣空后盘盈仍是不合格;
 * 对照: 普通非召回批同一条链回到可售。
 */
@SpringBootTest(classes = QuarantineMoveRecallLinkPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never",
        "spring.jpa.hibernate.ddl-auto=create", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=4"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@DisplayName("F4-RECALL-LINK-1202: 召回/退货处置中的扣留成品不移入隔离仓 (两种做法 × 两个入口)")
class QuarantineMoveRecallLinkPostgresContractTest {
    private static final String SCHEMA = "quarantine_recall_" + UUID.randomUUID().toString().replace("-", "");
    private static final String KEY = ThresholdKeys.QUALITY_HOLD_QUARANTINE_MOVE_MODE;
    private static final long OPERATOR = 1L;

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({TransferServiceImpl.class, WarehouseResolver.class, QcReleaseService.class,
            FinishedGoodsReservationLock.class, FinishedGoodsRecallGuard.class,
            com.cretas.aims.service.foodsafety.ccp.CcpOpenDeviationLookup.class,
            com.cretas.aims.service.foodsafety.ccp.CcpDeviationScope.class,
            FactoryDisciplinePolicy.class,
            com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl.class,
            FactoryThresholdValueWriter.class,
            QuarantineMoveService.class, QuarantineSettingsService.class,
            com.cretas.aims.service.lineage.LineageEdgeRecorder.class,
            com.cretas.aims.service.lineage.LineageEdgeWriter.class,
            com.cretas.aims.service.lineage.FinishedBatchProductionAligner.class,
            com.cretas.aims.service.lineage.LineageEdgeOutbox.class,
            ReturnOrderServiceImpl.class, DisposalRecordService.class,
            LinkArrayServiceImpl.class, UnitContractServiceImpl.class, FactoryStocktakeServiceImpl.class})
    // 两个召回读取器是包内可见, 按名字扫进来 (与 TransferInRecallStocktakePostgresContractTest 同一做法)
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
    static void productionConstraints(@Autowired JdbcTemplate jdbc) {
        // 移库流水用生产迁移的表结构 (唯一键 / 检查约束), 不用 Hibernate 生成的宽松版本
        jdbc.execute("DROP TABLE warehouse_transfer_movements");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/flyway/V20261103_77__warehouse_transfer_movements.sql"))
                .execute(jdbc.getDataSource());
        jdbc.execute("DO $$ DECLARE r record; BEGIN FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = '" + SCHEMA + "'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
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
    @MockBean AccountingPeriodService accountingPeriodService;
    @MockBean ArApService arApService;
    @MockBean DisposalCostAccountingService disposalCostAccounting;
    @MockBean TraceabilityService traceability;

    @Autowired TransferService transferService;
    @Autowired QuarantineMoveService moveService;
    @Autowired QuarantineSettingsService settings;
    @Autowired FactoryThresholdValueWriter thresholdWriter;
    @Autowired ThresholdResolverService thresholdResolver;
    @Autowired FactoryRecallService recall;
    @Autowired QcReleaseService releaseService;
    @Autowired DisposalRecordService disposals;
    @Autowired DisposalRecordRepository disposalRecords;
    @Autowired FactoryStocktakeService stocktakes;
    @Autowired FactoryStocktakeRepository stocktakeRecords;
    @Autowired FactoryRepository factories;
    @Autowired ProductTypeRepository productTypes;
    @Autowired FactoryWarehouseRepository warehouses;
    @Autowired FinishedGoodsBatchRepository finishedGoods;
    @Autowired InternalTransferRepository transfers;
    @Autowired InternalTransferItemRepository transferItems;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired PlatformTransactionManager transactionManager;

    private final String factory = "QRL-" + UUID.randomUUID().toString().substring(0, 8);
    private String sku;
    private String fgWarehouse;
    private String quarantineWarehouse;

    @BeforeEach
    void seed() {
        if (jdbc.queryForObject("SELECT count(*) FROM factory_thresholds WHERE factory_id = '*' AND threshold_key = ?"
                + " AND deleted_at IS NULL", Long.class, KEY) == 0) {
            insertRow("factory_thresholds", Map.of("factory_id", "*", "threshold_key", KEY, "category", "QUALITY",
                    "value_type", "STRING", "threshold_value", "BLOCK", "default_value", "BLOCK", "enabled", true));
        }
        thresholdResolver.invalidate("*", KEY);
        Factory f = new Factory();
        f.setId(factory);
        f.setName("召回隔离仓 " + factory);
        factories.saveAndFlush(f);
        ProductType product = new ProductType();
        product.setId("QRL-SKU-" + factory);
        product.setFactoryId(factory);
        product.setCode(product.getId());
        product.setName("召回移库测试成品");
        product.setUnit("g");
        sku = productTypes.saveAndFlush(product).getId();
        fgWarehouse = warehouse("WH-FG", "成品库");
        quarantineWarehouse = warehouse("WH-Q", "隔离库");
        settings.designateQuarantineWarehouse(factory, quarantineWarehouse);
    }

    // ------------------------------------------------------------------ 召回

    @Test
    @DisplayName("召回建立 → 两种做法 × 两个入口移库全被拒 (409 带 hint, 各仓不动、零流水) → 客户回复、退货、结案, "
            + "处置数量对得上 → 结案后同一批照常可移 (两种做法、两个入口), 数量守恒")
    void openRecallRefusesEveryMoveAndClosedRecallMovesAgain() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        FinishedGoodsBatch stock = finishedGoods.saveAndFlush(stock("QRL-LOT-" + UUID.randomUUID().toString().substring(0, 6),
                "12", null));
        Recall recalled = legacyRecallFreeze(tx, stock, new BigDecimal("2"));
        assertThat(column(stock.getId(), "status")).as("召回冻结成不合格").isEqualTo("DEFECTIVE");
        assertThat(lockedRead(stock.getId(), s -> recall.hasActiveRecall(factory, s))).as("夹具前提: 在办召回").isTrue();

        refuseEveryMove(stock.getId(), "12", true);

        // 召回处置并结案: 客户回复 + 登记退货 2 + 退货回库 (DEFECTIVE 退回批) → 结案
        recall.customerAck(factory, recalled.eventId(), recalled.deliveryId(), "客户已回复", OPERATOR);
        var returned = recall.createReturn(factory, recalled.eventId(), recalled.deliveryId(), new BigDecimal("2"),
                "召回退货", OPERATOR);
        String returnedBatch = completeReturnReceipt(tx, returned.getId(), "2");
        FactoryRecallDTO.RecallView closed = recall.close(factory, recalled.eventId(), "召回结案", OPERATOR);
        assertThat(closed.getStatus()).isEqualTo("COMPLETED");
        assertThat(closed.getRemainingInventory()).as("结案时原批余量 = 冻结时的 12 (被拒的移库没挪走一件)")
                .isEqualByComparingTo("12");
        assertThat(closed.getShipments()).singleElement().satisfies(row -> {
            assertThat(row.getQuantity()).isEqualByComparingTo("2");
            assertThat(row.getReturnedQuantity()).as("退回量 = 出货量").isEqualByComparingTo("2");
            assertThat(row.getRemainingReturnQuantity()).isEqualByComparingTo("0");
        });
        assertThat(produced(returnedBatch)).as("退回批读回").isEqualByComparingTo("2");
        assertThat(lockedRead(stock.getId(), s -> recall.hasActiveRecall(factory, s))).as("结案后不再在办").isFalse();

        // 阴性对照: 结案后同一批照常移 —— INHERIT 专门通道 3、INHERIT 普通调拨 4、CHANNEL 专门通道 2
        thresholdWriter.upsert(factory, KEY, "INHERIT_AND_ALLOW");
        BigDecimal total = totalStock();
        MoveResult inheritChannel = moveService.moveHeldFinishedGoods(factory, stock.getId(), new BigDecimal("3"), null, OPERATOR);
        assertMoved(total, inheritChannel.transferId(), stock.getId(), inheritChannel.targetBatchId(), "3", "9");
        String ordinary = transfer(stock.getId(), quarantineWarehouse, "4");
        transferService.confirmTransfer(factory, ordinary, OPERATOR);
        assertMoved(total, ordinary, stock.getId(), targetBatch(ordinary), "4", "5");
        thresholdWriter.upsert(factory, KEY, "QUARANTINE_CHANNEL");
        MoveResult channel = moveService.moveHeldFinishedGoods(factory, stock.getId(), new BigDecimal("2"), null, OPERATOR);
        assertMoved(total, channel.transferId(), stock.getId(), channel.targetBatchId(), "2", "3");
        assertThat(channel.targetStatus()).isEqualTo("DEFECTIVE");
    }

    // ------------------------------------------------------------------ 退货

    @Test
    @DisplayName("退货回库批处置未结: 两种做法 × 两个入口移库全被拒 (409 带 hint, 各仓不动、零流水); "
            + "报损审批把退回批处置完后读成已结; 对照: 同样扣着的非退货批照常可移")
    void returnDispositionPendingRefusesEveryMoveAndANonReturnBatchMoves() {
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        String returnedBatch = tx.execute(status -> {
            ReturnOrder order = new ReturnOrder();
            order.setFactoryId(factory);
            order.setReturnNumber("QRL-RT-" + UUID.randomUUID().toString().substring(0, 6));
            order.setReturnType(ReturnType.SALES_RETURN);
            order.setStatus(ReturnOrderStatus.COMPLETED);
            order.setCounterpartyId("QRL-CUSTOMER");
            order.setReturnDate(LocalDate.now());
            order.setCreatedBy(OPERATOR);
            entityManager.persist(order);
            ReturnOrderItem item = new ReturnOrderItem();
            item.setReturnOrderId(order.getId());
            item.setProductTypeId(sku);
            item.setItemName("召回移库测试成品");
            item.setQuantity(new BigDecimal("6"));
            item.setUnitPrice(BigDecimal.ONE);
            entityManager.persist(item);
            FinishedGoodsBatch rtn = stock("RTN-" + order.getReturnNumber() + "-1", "6", item.getId());
            rtn.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
            entityManager.persist(rtn);
            return rtn.getId();
        });
        assertThat(lockedRead(returnedBatch, s -> recall.returnDispositionPending(s))).as("夹具前提: 退货处置未结").isTrue();
        assertThat(lockedRead(returnedBatch, s -> recall.hasActiveRecall(factory, s))).as("夹具前提: 与召回无关").isFalse();

        refuseEveryMove(returnedBatch, "6", false);

        // 对照: 同样 DEFECTIVE 扣着、只是没有退货关联的批 —— 两种做法照常移
        String plain = finishedGoods.saveAndFlush(defective(stock("QRL-PLAIN-" + UUID.randomUUID().toString().substring(0, 6),
                "6", null))).getId();
        BigDecimal total = totalStock();
        thresholdWriter.upsert(factory, KEY, "INHERIT_AND_ALLOW");
        MoveResult inherit = moveService.moveHeldFinishedGoods(factory, plain, new BigDecimal("2"), null, OPERATOR);
        assertMoved(total, inherit.transferId(), plain, inherit.targetBatchId(), "2", "4");
        thresholdWriter.upsert(factory, KEY, "QUARANTINE_CHANNEL");
        MoveResult channel = moveService.moveHeldFinishedGoods(factory, plain, new BigDecimal("1"), null, OPERATOR);
        assertMoved(total, channel.transferId(), plain, channel.targetBatchId(), "1", "3");

        // 退回批经真实报损审批处置完 (报废 6) ⇒ 处置读成已结
        DisposalRecord disposal = new DisposalRecord();
        disposal.setFactoryId(factory);
        disposal.setFinishedGoodsBatchId(returnedBatch);
        disposal.setDisposalQuantity(new BigDecimal("6"));
        disposal.setDisposalType("SCRAP");
        disposal.setDisposalDate(LocalDateTime.now());
        disposal.setQuantityUnit("g");
        Long disposalId = disposalRecords.saveAndFlush(disposal).getId();
        disposals.approveDisposal(factory, disposalId, 1, "退回批报废", "platform_super_admin");
        assertThat(produced(returnedBatch)).as("报废扣空").isEqualByComparingTo("0");
        assertThat(lockedRead(returnedBatch, s -> recall.returnDispositionPending(s))).as("处置完后读成已结").isFalse();
    }

    // ------------------------------------------------------------------ F-3

    @Test
    @DisplayName("F-3: 专门通道 (QUARANTINE_CHANNEL) 移入的不合格新批, 报损扣空 → 盘盈仍是不合格; "
            + "对照: 普通非召回批同一条链回到可售")
    void channelQuarantineBatchStaysDefectiveAfterDisposalToEmptyAndStocktakeGain() {
        String held = finishedGoods.saveAndFlush(defective(stock("QRL-CH-" + UUID.randomUUID().toString().substring(0, 6),
                "6", null))).getId();
        thresholdWriter.upsert(factory, KEY, "QUARANTINE_CHANNEL");
        MoveResult moved = moveService.moveHeldFinishedGoods(factory, held, new BigDecimal("6"), null, OPERATOR);
        String channelBatch = moved.targetBatchId();
        assertThat(column(channelBatch, "status")).as("专门通道新批").isEqualTo("DEFECTIVE");
        assertThat(lockedRead(channelBatch, s -> recall.hasActiveRecall(factory, s))).as("前提: 与召回无关").isFalse();
        String plain = finishedGoods.saveAndFlush(stock("QRL-OK-" + UUID.randomUUID().toString().substring(0, 6),
                "6", null)).getId();
        assertThat(column(plain, "status")).as("对照批可售").isEqualTo("AVAILABLE");

        // 真实报损审批扣空
        scrapAll(channelBatch, "6");
        scrapAll(plain, "6");
        assertThat(column(channelBatch, "status")).as("报损扣空").isEqualTo("DEPLETED");
        assertThat(column(plain, "status")).as("报损扣空").isEqualTo("DEPLETED");

        // 真实盘点生效: 各盘盈 3
        stocktakeGain(quarantineWarehouse, channelBatch, "3");
        stocktakeGain(fgWarehouse, plain, "3");
        assertThat(produced(channelBatch)).isEqualByComparingTo("3");
        assertThat(produced(plain)).isEqualByComparingTo("3");
        assertThat(column(channelBatch, "status")).as("专门通道新批盘盈后仍不合格").isEqualTo("DEFECTIVE");
        assertThat(column(plain, "status")).as("对照: 普通非召回批盘盈回到可售").isEqualTo("AVAILABLE");
    }

    private void scrapAll(String batchId, String qty) {
        DisposalRecord disposal = new DisposalRecord();
        disposal.setFactoryId(factory);
        disposal.setFinishedGoodsBatchId(batchId);
        disposal.setDisposalQuantity(new BigDecimal(qty));
        disposal.setDisposalType("SCRAP");
        disposal.setDisposalDate(LocalDateTime.now());
        disposal.setQuantityUnit("g");
        Long disposalId = disposalRecords.saveAndFlush(disposal).getId();
        disposals.approveDisposal(factory, disposalId, 1, "报废扣空", "platform_super_admin");
        assertThat(produced(batchId)).as("扣空").isEqualByComparingTo("0");
    }

    private void stocktakeGain(String warehouseId, String batchId, String actual) {
        String stocktakeId = new TransactionTemplate(transactionManager).execute(status -> {
            var stocktake = new FactoryStocktake();
            stocktake.setFactoryId(factory);
            stocktake.setStocktakeNo("QRL-ST-" + UUID.randomUUID().toString().substring(0, 6));
            stocktake.setWarehouseId(warehouseId);
            stocktake.setPeriodMonth("2026-12");
            stocktake.setInventoryScope(FactoryStocktake.InventoryScope.FINISHED_GOODS);
            stocktake.setStatus(FactoryStocktake.Status.APPROVED);
            stocktake.setInitiatedBy(OPERATOR);
            stocktake.setInitiatedAt(LocalDateTime.now());
            var item = new FactoryStocktakeItem();
            item.setStocktake(stocktake);
            item.setFinishedGoodsBatchId(batchId);
            item.setProductTypeId(sku);
            item.setQuantityUnit("g");
            item.setSystemQty(BigDecimal.ZERO);
            item.setActualQty(new BigDecimal(actual));
            stocktake.setItems(List.of(item));
            return stocktakeRecords.saveAndFlush(stocktake).getId();
        });
        stocktakes.apply(stocktakeId, factory, OPERATOR);
    }

    // ------------------------------------------------------------------ 审查返修 (R-1 / F-2a / F-3a)

    @Test
    @DisplayName("R-1: 存量退回批 (RTN- 批号、return_order_item_id 为空, V20261103_66 之前建出) 同样 409, 零写入")
    void legacyReturnBatchWithoutLineItemIsRefusedToo() {
        String legacy = finishedGoods.saveAndFlush(defective(stock("RTN-QRL-OLD-" + UUID.randomUUID().toString()
                .substring(0, 6) + "-1", "6", null))).getId();
        assertThat(jdbc.queryForObject("SELECT return_order_item_id FROM finished_goods_batches WHERE id = ?",
                Long.class, legacy)).as("夹具前提: 存量退回批没有退货明细关联").isNull();
        assertThat(lockedRead(legacy, s -> recall.hasActiveRecall(factory, s))).as("夹具前提: 与召回无关").isFalse();
        refuseEveryMove(legacy, "6", false);
    }

    @Test
    @DisplayName("F-2a: 非 legacy 召回 (FINISHED_GOODS_BATCH 直接关联, 无同号生产批) 在办时两种做法 × 两个入口都 409, "
            + "零写入; 召回结案 (COMPLETED) 后照常可移")
    void directFinishedBatchRecallLinkRefusesUntilTheEventCompletes() {
        String linked = finishedGoods.saveAndFlush(defective(stock("QRL-NL-" + UUID.randomUUID().toString().substring(0, 6),
                "8", null))).getId();
        Long eventId = new TransactionTemplate(transactionManager).execute(status -> {
            RecallEvent event = RecallEvent.builder().factoryId(factory).eventCode("QRL-RC-" + UUID.randomUUID()
                            .toString().substring(0, 6)).triggerReason("成品召回 (血缘范围)")
                    .affectedProductCategory("召回移库测试成品").triggerTime(LocalDateTime.now())
                    .triggeredByUserId(OPERATOR).status("FROZEN").build();
            entityManager.persist(event);
            // 与 FactoryRecallService.create 非 legacy 分支写下的关联同形: 事件 → 已确认成品批
            BusinessLink link = new BusinessLink();
            link.setFactoryId(factory);
            link.setOwnerType("RECALL_EVENT");
            link.setOwnerId(event.getId().toString());
            link.setLinkType("produce");
            link.setTargetType("FINISHED_GOODS_BATCH");
            link.setTargetId(linked);
            entityManager.persist(link);
            return event.getId();
        });
        assertThat(jdbc.queryForObject("SELECT count(*) FROM production_batches WHERE factory_id = ?", Long.class, factory))
                .as("夹具前提: 没有同号生产批, 只能经直接关联认出").isZero();
        assertThat(lockedRead(linked, s -> recall.hasActiveRecall(factory, s))).as("夹具前提: 在办召回").isTrue();

        refuseEveryMove(linked, "8", true);

        jdbc.update("UPDATE recall_events SET status = 'COMPLETED' WHERE id = ?", eventId);
        assertThat(lockedRead(linked, s -> recall.hasActiveRecall(factory, s))).as("结案后不再在办").isFalse();
        BigDecimal total = totalStock();
        thresholdWriter.upsert(factory, KEY, "QUARANTINE_CHANNEL");
        MoveResult moved = moveService.moveHeldFinishedGoods(factory, linked, new BigDecimal("3"), null, OPERATOR);
        assertMoved(total, moved.transferId(), linked, moved.targetBatchId(), "3", "5");
    }

    @Test
    @DisplayName("F-3a: 普通同厂调拨的备注逐字照抄专门通道标记, 调入批报损扣空 → 盘盈仍回到可售 (只认系统 QTN- 单号)")
    void ordinaryTransferCopyingTheChannelRemarkIsNotTreatedAsQuarantine() {
        String otherWarehouse = warehouse("WH-B", "成品二库");
        String source = finishedGoods.saveAndFlush(stock("QRL-CP-" + UUID.randomUUID().toString().substring(0, 6),
                "6", null)).getId();
        String ordinary = transfer(source, otherWarehouse, "6");
        String copied = QuarantineMoveService.transferRemark(QuarantineMoveMode.QUARANTINE_CHANNEL);
        jdbc.update("UPDATE internal_transfers SET remark = ? WHERE id = ?", copied, ordinary);
        transferService.confirmTransfer(factory, ordinary, OPERATOR);
        String target = targetBatch(ordinary);
        assertThat(jdbc.queryForObject("SELECT remark FROM internal_transfers WHERE id = ?", String.class, ordinary))
                .as("夹具前提: 备注逐字等于专门通道标记").isEqualTo(copied);
        assertThat(jdbc.queryForObject("SELECT transfer_number FROM internal_transfers WHERE id = ?", String.class,
                ordinary)).as("普通调拨单号不是系统 QTN-").doesNotStartWith("QTN-");
        assertThat(column(target, "status")).isEqualTo("AVAILABLE");

        scrapAll(target, "6");
        assertThat(column(target, "status")).as("报损扣空").isEqualTo("DEPLETED");
        stocktakeGain(otherWarehouse, target, "3");
        assertThat(produced(target)).isEqualByComparingTo("3");
        assertThat(column(target, "status")).as("照抄备注的普通调入批盘盈回到可售").isEqualTo("AVAILABLE");
    }

    // ------------------------------------------------------------------ 共用断言

    /**
     * INHERIT 专门通道、INHERIT 普通调拨确认、CHANNEL 专门通道都 409 {@code QUARANTINE_IN_RECALL_OR_RETURN} 带 hint;
     * CHANNEL 下普通调拨本来就不移 (扣着的批 409)。每一步读回: 各仓数量不变、零移库流水、没有隔离仓新批。
     */
    private void refuseEveryMove(String batchId, String qty, boolean recallCase) {
        Map<String, BigDecimal> before = stockByWarehouse();
        long movementsBefore = movementCount();
        assertThat(movementsBefore).as("被测批此前没有移库流水").isZero();

        thresholdWriter.upsert(factory, KEY, "INHERIT_AND_ALLOW");
        assertInRecallOrReturn(catchBusiness(() ->
                moveService.moveHeldFinishedGoods(factory, batchId, new BigDecimal("1"), null, OPERATOR)), recallCase);
        String inheritOrdinary = transfer(batchId, quarantineWarehouse, qty);
        assertInRecallOrReturn(catchBusiness(() -> transferService.confirmTransfer(factory, inheritOrdinary, OPERATOR)),
                recallCase);
        assertUntouched(before, inheritOrdinary);

        thresholdWriter.upsert(factory, KEY, "QUARANTINE_CHANNEL");
        assertInRecallOrReturn(catchBusiness(() ->
                moveService.moveHeldFinishedGoods(factory, batchId, new BigDecimal("1"), null, OPERATOR)), recallCase);
        String channelOrdinary = transfer(batchId, quarantineWarehouse, qty);
        BusinessException ordinary = catchBusiness(() -> transferService.confirmTransfer(factory, channelOrdinary, OPERATOR));
        assertThat(ordinary.getCode()).as("CHANNEL 下普通调拨不接手, 扣着的批照旧 409").isEqualTo(409);
        assertUntouched(before, channelOrdinary);
    }

    private void assertInRecallOrReturn(BusinessException e, boolean recallCase) {
        assertThat(e.getCode()).isEqualTo(409);
        assertThat(e.getErrorCode()).as(recallCase ? "在办召回" : "退货处置未结")
                .isEqualTo(QuarantineMoveService.CODE_IN_RECALL_OR_RETURN);
        assertThat(e.getActionHint()).isEqualTo("该批在召回/退货处置中，请在召回或退货流程里处置，未移库");
    }

    private void assertUntouched(Map<String, BigDecimal> before, String ordinaryTransferId) {
        assertThat(stockByWarehouse()).as("各仓数量不变").isEqualTo(before);
        assertThat(movementCount()).as("零移库流水").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM finished_goods_batches WHERE factory_id = ? AND warehouse_id = ?",
                Long.class, factory, quarantineWarehouse)).as("隔离仓没有新批").isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM internal_transfers WHERE id = ?", String.class,
                ordinaryTransferId)).as("普通调拨单仍待确认").isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_transfers WHERE source_factory_id = ?"
                + " AND transfer_number LIKE 'QTN-%'", Long.class, factory)).as("专门通道没有建单").isZero();
    }

    private void assertMoved(BigDecimal totalBefore, String transferId, String source, String target, String qty,
                             String sourceLeft) {
        assertThat(totalStock()).as("本厂成品总量守恒").isEqualByComparingTo(totalBefore);
        assertThat(produced(source)).as("源批剩余").isEqualByComparingTo(sourceLeft);
        assertThat(produced(target)).isEqualByComparingTo(qty);
        assertThat(column(target, "warehouse_id")).isEqualTo(quarantineWarehouse);
        BigDecimal dispatch = jdbc.queryForObject("SELECT COALESCE(sum(quantity), 0) FROM warehouse_transfer_movements"
                + " WHERE factory_id = ? AND transfer_id = ? AND kind = 'DISPATCH'", BigDecimal.class, factory, transferId);
        BigDecimal receipt = jdbc.queryForObject("SELECT COALESCE(sum(quantity), 0) FROM warehouse_transfer_movements"
                + " WHERE factory_id = ? AND transfer_id = ? AND kind = 'RECEIPT'", BigDecimal.class, factory, transferId);
        assertThat(dispatch).as("调出流水").isEqualByComparingTo(qty);
        assertThat(receipt).as("调入流水与调出成对等量").isEqualByComparingTo(dispatch);
        FinishedGoodsBatch moved = finishedGoods.findById(target).orElseThrow();
        assertThat(catchBusiness(() -> releaseService.assertFinishedGoodsHoldsClear(factory, moved)).getCode())
                .as("隔离仓新批读回仍扣着").isEqualTo(409);
    }

    // ------------------------------------------------------------------ 夹具

    private record Recall(long eventId, String deliveryId) { }

    /**
     * 真走 {@link FactoryRecallService#create} 的同号 (legacy) 冻结: 夹具只补召回要求的证据 —— 同号生产批、
     * 一张真实出货单 (分配到该成品批)、追溯里的同一出货行。
     */
    private Recall legacyRecallFreeze(TransactionTemplate tx, FinishedGoodsBatch stock, BigDecimal shipped) {
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String deliveryNumber = "QRL-SALE-" + tag;
        Object[] ids = tx.execute(status -> {
            var production = new ProductionBatch();
            production.setFactoryId(factory);
            production.setBatchNumber(stock.getBatchNumber());
            production.setProductTypeId(stock.getProductTypeId());
            production.setProductName("召回移库测试成品");
            production.setQuantity(BigDecimal.TEN);
            production.setUnit(stock.getUnit());
            production.setStatus(ProductionBatchStatus.COMPLETED);
            entityManager.persist(production);
            var user = new User();
            user.setFactoryId(factory);
            user.setUsername("qrl-" + tag);
            user.setPasswordHash("unused-test-fixture");
            entityManager.persist(user);
            var customer = new Customer();
            customer.setFactoryId(factory);
            customer.setCode("QRL-CUSTOMER-" + tag);
            customer.setCustomerCode(customer.getCode());
            customer.setName(customer.getCode());
            customer.setCreatedBy(user.getId());
            entityManager.persist(customer);
            var sale = new SalesOrder();
            sale.setFactoryId(factory);
            sale.setOrderNumber("QRL-ORDER-" + tag);
            sale.setOrderDate(LocalDate.now());
            sale.setCustomerId(customer.getId());
            sale.setCreatedBy(user.getId());
            entityManager.persist(sale);
            var saleLine = new SalesOrderItem();
            saleLine.setSalesOrderId(sale.getId());
            saleLine.setProductTypeId(stock.getProductTypeId());
            saleLine.setQuantity(shipped);
            saleLine.setUnit(stock.getUnit());
            saleLine.setUnitPrice(BigDecimal.ONE);
            entityManager.persist(saleLine);
            var delivery = new SalesDeliveryRecord();
            delivery.setFactoryId(factory);
            delivery.setDeliveryNumber(deliveryNumber);
            delivery.setSalesOrderId(sale.getId());
            delivery.setCustomerId(customer.getId());
            delivery.setDeliveryDate(LocalDate.now());
            delivery.setStatus(SalesDeliveryStatus.SHIPPED);
            delivery.setShippedBy(user.getId());
            entityManager.persist(delivery);
            var deliveryLine = new SalesDeliveryItem();
            deliveryLine.setDeliveryRecordId(delivery.getId());
            deliveryLine.setSalesOrderItemId(saleLine.getId());
            deliveryLine.setProductTypeId(stock.getProductTypeId());
            deliveryLine.setDeliveredQuantity(shipped);
            deliveryLine.setUnit(stock.getUnit());
            deliveryLine.setUnitPrice(BigDecimal.ONE);
            entityManager.persist(deliveryLine);
            var allocation = new SalesDeliveryItemBatchAllocation();
            allocation.setFactoryId(factory);
            allocation.setDeliveryItemId(deliveryLine.getId().toString());
            allocation.setFinishedGoodsBatchId(stock.getId());
            allocation.setBatchNumber(stock.getBatchNumber());
            allocation.setAllocatedQty(shipped);
            allocation.setUnit(stock.getUnit());
            entityManager.persist(allocation);
            return new Object[]{production.getId(), delivery.getId()};
        });
        when(traceability.getFullTrace(factory, stock.getBatchNumber())).thenReturn(
                TraceabilityDTO.FullTraceResponse.builder().shipments(List.of(TraceabilityDTO.ShipmentInfo.builder()
                        .shipmentNumber(deliveryNumber).quantity(shipped.doubleValue()).unit(stock.getUnit()).build()))
                        .build());
        FactoryRecallDTO.RecallView view = recall.create(factory, (Long) ids[0], "F4-RECALL-LINK 真实召回冻结", 7L);
        String shipmentId = view.getShipments().get(0).getShipmentId();
        return new Recall(view.getId(), shipmentId);
    }

    /** 退货单完成后的回库 (与 FactoryRecallLineageWritePostgresContractTest.recordCompletedReceipt 同一形状)。 */
    private String completeReturnReceipt(TransactionTemplate tx, String returnId, String qty) {
        return tx.execute(status -> {
            var order = entityManager.find(ReturnOrder.class, returnId);
            var item = order.getItems().getFirst();
            FinishedGoodsBatch rtn = stock("RTN-" + order.getReturnNumber() + "-1", qty, item.getId());
            rtn.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
            entityManager.persist(rtn);
            order.setStatus(ReturnOrderStatus.COMPLETED);
            return rtn.getId();
        });
    }

    private FinishedGoodsBatch stock(String number, String qty, Long returnOrderItemId) {
        var batch = new FinishedGoodsBatch();
        batch.setFactoryId(factory);
        batch.setProductTypeId(sku);
        batch.setProductName("召回移库测试成品");
        batch.setBatchNumber(number);
        batch.setWarehouseId(fgWarehouse);
        batch.setUnit("g");
        batch.setProducedQuantity(new BigDecimal(qty));
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ZERO);
        batch.setUnitCost(new BigDecimal("2.50"));
        batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        batch.setProductionDate(LocalDate.now().minusDays(2));
        batch.setExpireDate(LocalDate.now().plusDays(180));
        batch.setOwnership(InventoryOwnership.COMPANY_OWNED);
        batch.setReturnOrderItemId(returnOrderItemId);
        return batch;
    }

    private static FinishedGoodsBatch defective(FinishedGoodsBatch batch) {
        batch.setStatus(FinishedGoodsBatch.Status.DEFECTIVE);
        return batch;
    }

    private String warehouse(String code, String name) {
        FactoryWarehouse w = new FactoryWarehouse();
        w.setFactoryId(factory);
        w.setCode(code);
        w.setName(name);
        w.setType(FactoryWarehouse.WarehouseType.FINISHED);
        w.setIsActive(true);
        return warehouses.saveAndFlush(w).getId();
    }

    private String transfer(String sourceBatchId, String targetWarehouseId, String qty) {
        InternalTransfer t = new InternalTransfer();
        t.setTransferNumber("TRF-QRL-" + UUID.randomUUID().toString().substring(0, 8));
        t.setTransferType(TransferType.WAREHOUSE_TO_WAREHOUSE);
        t.setSourceFactoryId(factory);
        t.setTargetFactoryId(factory);
        t.setSourceWarehouseId(fgWarehouse);
        t.setTargetWarehouseId(targetWarehouseId);
        t.setTransferDate(LocalDate.now());
        t.setStatus(TransferStatus.APPROVED);
        String id = transfers.saveAndFlush(t).getId();
        InternalTransferItem item = new InternalTransferItem();
        item.setTransferId(id);
        item.setItemType(TransferItemType.FINISHED_GOODS);
        item.setProductTypeId(sku);
        item.setItemName("召回移库测试成品");
        item.setUnit("g");
        item.setQuantity(new BigDecimal(qty));
        item.setSourceBatchId(sourceBatchId);
        transferItems.saveAndFlush(item);
        return id;
    }

    /** 与生产调用方一致: 在事务里锁住成品行再判定。 */
    private boolean lockedRead(String batchId, java.util.function.Predicate<FinishedGoodsBatch> read) {
        return Boolean.TRUE.equals(new TransactionTemplate(transactionManager).execute(status ->
                read.test(finishedGoods.findByIdAndFactoryIdForUpdate(batchId, factory).orElseThrow())));
    }

    private static BusinessException catchBusiness(Runnable action) {
        try {
            action.run();
        } catch (BusinessException e) {
            return e;
        }
        throw new AssertionError("应当抛 BusinessException");
    }

    /** 与 QuarantineMovePostgresContractTest 同一写法: 生成表的非空列按类型补默认值。 */
    private void insertRow(String table, Map<String, Object> values) {
        Map<String, Object> row = new java.util.LinkedHashMap<>(values);
        for (Map<String, Object> column : jdbc.queryForList("SELECT column_name, data_type FROM information_schema.columns "
                + "WHERE table_schema = current_schema() AND table_name = ? AND is_nullable = 'NO' "
                + "AND column_default IS NULL AND is_identity = 'NO'", table)) {
            row.computeIfAbsent((String) column.get("column_name"), name -> switch ((String) column.get("data_type")) {
                case "numeric", "bigint", "integer", "double precision", "real", "smallint" -> 0;
                case "boolean" -> false;
                case "date" -> java.sql.Date.valueOf(LocalDate.now());
                case "timestamp without time zone", "timestamp with time zone" ->
                        java.sql.Timestamp.valueOf(java.time.LocalDateTime.now());
                case "jsonb", "json" -> "{}";
                case "uuid" -> UUID.randomUUID();
                default -> "X";
            });
        }
        jdbc.update("INSERT INTO " + table + " (" + String.join(", ", row.keySet()) + ") VALUES ("
                + String.join(", ", java.util.Collections.nCopies(row.size(), "?")) + ")", row.values().toArray());
    }

    private BigDecimal produced(String stockId) {
        return jdbc.queryForObject("SELECT produced_quantity FROM finished_goods_batches WHERE factory_id = ? AND id = ?",
                BigDecimal.class, factory, stockId);
    }

    private String column(String stockId, String column) {
        return jdbc.queryForObject("SELECT " + column + " FROM finished_goods_batches WHERE factory_id = ? AND id = ?",
                String.class, factory, stockId);
    }

    private String targetBatch(String transferId) {
        String target = jdbc.queryForObject("SELECT target_batch_id FROM internal_transfer_items WHERE transfer_id = ?",
                String.class, transferId);
        assertThat(target).as("隔离仓新建了批次").isNotNull();
        return target;
    }

    private Map<String, BigDecimal> stockByWarehouse() {
        Map<String, BigDecimal> out = new TreeMap<>();
        jdbc.query("SELECT warehouse_id, sum(produced_quantity - shipped_quantity) AS q FROM finished_goods_batches"
                + " WHERE factory_id = ? GROUP BY warehouse_id", rs -> {
            out.put(rs.getString("warehouse_id"), rs.getBigDecimal("q").stripTrailingZeros());
        }, factory);
        return out;
    }

    private BigDecimal totalStock() {
        return jdbc.queryForObject("SELECT COALESCE(sum(produced_quantity - shipped_quantity), 0)"
                + " FROM finished_goods_batches WHERE factory_id = ?", BigDecimal.class, factory);
    }

    private long movementCount() {
        return jdbc.queryForObject("SELECT count(*) FROM warehouse_transfer_movements WHERE factory_id = ?",
                Long.class, factory);
    }
}
