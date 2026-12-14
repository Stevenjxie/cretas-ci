package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.controller.inventory.InventoryLedgerController;
import com.cretas.aims.dto.inventory.InventoryLedgerLineDTO;
import com.cretas.aims.dto.inventory.CustomerMaterialArrivalReceiptRequest;
import com.cretas.aims.entity.inventory.CustomerMaterialArrivalNotice;
import com.cretas.aims.mapper.MaterialBatchMapper;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.CustomerMaterialArrivalNoticeRepository;
import com.cretas.aims.service.factory.WarehouseInventoryGuardService;
import com.cretas.aims.service.inventory.CustomerMaterialArrivalNoticeService;
import com.cretas.aims.service.unit.*;
import com.cretas.aims.entity.*;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.canvas.ThresholdCategory;
import com.cretas.aims.entity.canvas.ThresholdValueType;
import com.cretas.aims.entity.enums.*;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.inventory.InventoryLedgerSnapshot;
import com.cretas.aims.entity.inventory.PurchaseReceiveItem;
import com.cretas.aims.entity.inventory.PurchaseReceiveRecord;
import com.cretas.aims.entity.inventory.MaterialSettlementReversal;
import com.cretas.aims.entity.inventory.WarehouseTransferMovement;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.entity.factory.FactoryMaterialRequisition;
import com.cretas.aims.entity.factory.FactoryMaterialRequisitionItem;
import com.cretas.aims.entity.finance.AccountingPeriod;
import com.cretas.aims.entity.quality.QcSampleConsumption;
import com.cretas.aims.entity.quality.QcSampleStockMovement;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.inventory.FinishedGoodsFeedService;
import com.cretas.aims.service.wip.WipInventoryService;
import com.cretas.aims.service.yield.InterimSettleReversalService;
import com.cretas.aims.service.yield.impl.InterimSettleReversalServiceImpl;
import com.cretas.aims.testutil.FactoryCatalogJpaFixtures;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Tuple;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories("com.cretas.aims.repository")
@Import({WarehouseLedgerTestConfiguration.class, InterimSettleReversalServiceImpl.class,
        com.cretas.aims.service.reversal.impl.ReportReversalServiceImpl.class,
        com.cretas.aims.service.reversal.ReversalConsumptionCleanupService.class})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class WarehouseInventoryLedgerPostgresContractTest {
    private static final String FACTORY = "F006";
    private static final String MATERIAL = "LEDGER-MAT";
    private static final String SOURCE = "LEDGER-WH-A";
    private static final String TARGET = "LEDGER-WH-B";
    private static final String FOREIGN = "LEDGER-WH-FOREIGN";
    private final LocalDate today = LocalDate.now();
    private final LocalDate transferDay = today.minusDays(40);

    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired MaterialBatchRepository batches;
    @Autowired CustomerMaterialArrivalNoticeRepository notices;
    @Autowired RawMaterialTypeRepository materials;
    @Autowired FactoryWarehouseRepository warehouses;
    @Autowired InventoryLedgerServiceImpl ledger;
    @Autowired ThresholdResolverService thresholds;
    @Autowired InterimSettleReversalService reversalService;
    @MockBean WipInventoryService wipInventoryService;
    @MockBean FinishedGoodsFeedService finishedGoodsFeedService;
    @MockBean com.cretas.aims.service.NotificationService notificationService;
    @Autowired com.cretas.aims.service.reversal.ReportReversalService reportReversal;

    private InventoryLedgerController controller;
    private RawMaterialType material;

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv("CRETAS_WORKFLOW_PG_PASSWORD"));
        registry.add("spring.datasource.hikari.data-source-properties.stringtype", () -> "unspecified");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        registry.add("spring.flyway.enabled", () -> "false");
        registry.add("spring.sql.init.mode", () -> "never");
    }

    @BeforeEach
    void setup() {
        assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
        thresholds.invalidateAll();
        var owners = FactoryCatalogJpaFixtures.seed(em);
        material = new RawMaterialType();
        material.setId(MATERIAL);
        material.setFactoryId(FACTORY);
        material.setCreatedBy(owners.first());
        material.setCode(MATERIAL);
        material.setName("原料");
        material.setUnit("kg");
        material.setMinStock(null);
        em.persist(material);
        warehouse(SOURCE, FACTORY);
        warehouse(TARGET, FACTORY);
        warehouse(FOREIGN, "F007");
        batch("LEDGER-A", SOURCE, transferDay.minusDays(10), "10", "3", owners.first());
        var received = batch("LEDGER-B", TARGET, transferDay, "3", "0", owners.first());

        var transfer = new InternalTransfer();
        transfer.setId("LEDGER-TRANSFER");
        transfer.setTransferNumber("LEDGER-T-1");
        transfer.setTransferType(TransferType.WAREHOUSE_TO_WAREHOUSE);
        transfer.setSourceFactoryId(FACTORY);
        transfer.setTargetFactoryId(FACTORY);
        transfer.setSourceWarehouseId(SOURCE);
        transfer.setTargetWarehouseId(TARGET);
        transfer.setTransferDate(transferDay);
        transfer.setShippedAt(transferDay.atTime(9, 0));
        transfer.setConfirmedAt(transferDay.atTime(10, 0));
        transfer.setStatus(TransferStatus.CONFIRMED);
        em.persist(transfer);
        var item = new InternalTransferItem();
        item.setTransferId(transfer.getId());
        item.setItemType(TransferItemType.RAW_MATERIAL);
        item.setMaterialTypeId(MATERIAL);
        item.setSourceBatchId("LEDGER-A");
        item.setTargetBatchId(received.getId());
        item.setQuantity(new BigDecimal("3"));
        item.setReceivedQuantity(new BigDecimal("3"));
        item.setUnit("kg");
        em.persist(item);
        received.setSourceDocType("TRANSFER_IN");
        received.setSourceDocId(transfer.getId());

        var movement = new WarehouseTransferMovement();
        movement.setFactoryId(FACTORY);
        movement.setTransferId(transfer.getId());
        movement.setTransferItemId(item.getId());
        movement.setKind(WarehouseTransferMovement.Kind.DISPATCH);
        movement.setSourceBatchId("LEDGER-A");
        movement.setQuantity(new BigDecimal("3"));
        movement.setUnit("kg");
        movement.setOperationId("LEDGER-DISPATCH");
        movement.setRequestKey("LEDGER-DISPATCH");
        em.persist(movement);
        em.flush();
        // Audit timestamps are written by BaseEntity; freeze this fixture's posted date.
        jdbc.update("UPDATE warehouse_transfer_movements SET created_at = ? WHERE id = ?",
                transferDay.atTime(9, 0), movement.getId());
        em.clear();
        controller = new InventoryLedgerController(ledger, mock(PermissionService.class), mock(UserRepository.class));
    }

    @Test
    void transfersAreBookedAtBothWarehousesAndReconcileWithLegacyUnfilteredLines() {
        var source = line(SOURCE);
        var target = line(TARGET);
        var unfiltered = line(null);
        assertThat(source.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(source.getTransferOutQty()).isEqualByComparingTo("3");
        assertThat(source.getTransferInQty()).isZero();
        assertThat(source.getClosingQty()).isEqualByComparingTo("7");
        assertThat(target.getOpeningQty()).isZero();
        assertThat(target.getTransferOutQty()).isZero();
        assertThat(target.getTransferInQty()).isEqualByComparingTo("3");
        assertThat(target.getClosingQty()).isEqualByComparingTo("3");
        assertThat(source.getOpeningQty().add(target.getOpeningQty())).isEqualByComparingTo(unfiltered.getOpeningQty());
        assertThat(source.getTransferOutQty().add(target.getTransferOutQty())).isEqualByComparingTo(unfiltered.getTransferOutQty());
        assertThat(source.getTransferInQty().add(target.getTransferInQty())).isEqualByComparingTo(unfiltered.getTransferInQty());
        assertThat(source.getClosingQty().add(target.getClosingQty())).isEqualByComparingTo(unfiltered.getClosingQty());
        List<InventoryLedgerLineDTO> legacy = controller.getLedger(FACTORY, transferDay, today, null).getBody().getData().getLines();
        var optionalWarehouseOmitted = controller.getLedger(FACTORY, transferDay, today, null, null).getBody().getData().getLines();
        assertThat(optionalWarehouseOmitted).usingRecursiveComparison().isEqualTo(legacy);
        assertThat(unfiltered.getWarehouseStock()).isNull();
    }

    @Test
    void stockPolicyUsesConfiguredFactoryThresholdAndKeepsMissingSafetyStockUnknown() {
        var original = line(SOURCE).getWarehouseStock();
        assertThat(original.staleDays()).isEqualTo(90);
        assertThat(original.stale()).isFalse();
        assertThat(original.lastOutboundDate()).isEqualTo(transferDay);
        assertThat(original.safetyStock()).isNull();
        assertThat(original.suggestedRestockQty()).isNull();
        assertThat(line(TARGET).getWarehouseStock().stale()).isNull();

        var config = new FactoryThreshold();
        config.setFactoryId(FACTORY);
        config.setThresholdKey(WarehouseLedgerStockPolicy.STALE_DAYS_KEY);
        config.setCategory(ThresholdCategory.INVENTORY);
        config.setValueType(ThresholdValueType.INTEGER);
        config.setDefaultValue("90");
        config.setThresholdValue("40");
        em.persist(config);
        em.find(RawMaterialType.class, MATERIAL).setMinStock(new BigDecimal("12"));
        em.flush();
        thresholds.invalidate(FACTORY, WarehouseLedgerStockPolicy.STALE_DAYS_KEY);
        assertThat(line(SOURCE).getWarehouseStock().staleDays()).isEqualTo(40);
        assertThat(line(SOURCE).getWarehouseStock().stale()).isTrue();
        assertThat(line(SOURCE).getWarehouseStock().availableQty()).isEqualByComparingTo("7");
        assertThat(line(SOURCE).getWarehouseStock().suggestedRestockQty()).isEqualByComparingTo("5");
    }

    @Test
    void warehouseSelectionIsTenantScopedInReadAndExport() {
        var request = new MockHttpServletRequest();
        assertThatThrownBy(() -> line(FOREIGN)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("当前工厂下未找到该仓库");
        assertThatThrownBy(() -> controller.exportLedger(FACTORY, transferDay, today, MATERIAL, FOREIGN,
                request, new MockHttpServletResponse())).isInstanceOf(BusinessException.class);
    }

    @Test
    void xlsxUsesTheSameWarehouseAsTheQuery() throws Exception {
        var response = new MockHttpServletResponse();
        controller.exportLedger(FACTORY, transferDay, today, MATERIAL, TARGET, new MockHttpServletRequest(), response);
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            var row = workbook.getSheetAt(0).getRow(1);
            assertThat(row.getCell(7).getNumericCellValue()).isEqualTo(3);
            assertThat(row.getCell(8).getNumericCellValue()).isZero();
            assertThat(row.getCell(11).getNumericCellValue()).isEqualTo(3);
            assertThat(workbook.getSheetAt(0).getRow(0).getLastCellNum()).isEqualTo((short) 22);
        }
    }

    @Test
    void openingAndCustomerBatchesUseOriginalReceiptAndReconcilePostingDates() {
        LocalDate day = transferDay.plusDays(2);
        Long owner = material.getCreatedBy();
        var opening = batch("POST-OPEN", SOURCE, day, "30.004321", "1.01", owner);
        opening.setSourceDocType("OPENING");
        var customer = batch("POST-CUSTOMER", SOURCE, day, "10", "2", owner);
        customer.setSourceDocType("SALES_ORDER_CUSTOMER_SUPPLIED");
        batch("POST-CUSTOMER-ARRIVAL", SOURCE, day, "1", "0", owner)
                .setSourceDocType("CUSTOMER_MATERIAL_ARRIVAL");

        adjustment(opening, day, owner, "30", "0.004321", "30.004321", "STOCKTAKE");
        consumption(opening, "1", "RAW_MATERIAL", day.atTime(9, 0), day.atTime(10, 0), owner);
        consumption(opening, "4.15", "PACKAGING", day.atTime(9, 0), null, owner);
        consumption(customer, "2", "RAW_MATERIAL", day.atTime(9, 0), day.plusDays(1).atTime(10, 0), owner);
        var legacy = consumption(opening, "0.01", "PRODUCTION_ISSUE", day.atTime(11, 0), null, owner);
        legacy.setConsumedAt(null);
        var manualBatch = batch("POST-MANUAL", TARGET, day, "1", "1", owner);
        manualBatch.setSourceDocType("OPENING");
        consumption(manualBatch, "1", "MANUAL_ISSUE", day.atTime(11, 0), null, owner).setConsumedAt(null);
        sample(opening, day.atTime(12, 0), "-2", null, owner);
        var sampleOutId = em.createQuery("SELECT m.id FROM QcSampleStockMovement m WHERE m.stockId = :bid", Long.class)
                .setParameter("bid", opening.getId()).getSingleResult();
        sample(opening, day.atTime(13, 0), "2", sampleOutId, owner);
        em.flush();

        var posted = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(posted.getInboundQty()).isEqualByComparingTo("42");
        assertThat(posted.getOutboundProductionQty()).isEqualByComparingTo("2.01");
        assertThat(posted.getStocktakeProfitQty()).isEqualByComparingTo("0.004321");
        assertThat(posted.getSampleConsumptionQty()).isNull();
        assertThat(posted.getClosingQty()).isEqualByComparingTo("49.994321");
        var afterSettlement = ledger.getLedger(FACTORY, day.plusDays(1), day.plusDays(1), MATERIAL).get(0);
        assertThat(afterSettlement.getOpeningQty()).isEqualByComparingTo(posted.getClosingQty());
        assertThat(afterSettlement.getOutboundProductionQty()).isEqualByComparingTo("2");
        assertThat(afterSettlement.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
    }

    /** B669-AMT: 入库金额与入库数量同口径 — 本厂 OPENING 按批次单价计价, 客户来料只报数量不计本厂成本. */
    @Test
    void inboundAmountValuesCompanyOpeningAndReportsCustomerSuppliedSeparately() throws Exception {
        LocalDate day = transferDay.minusDays(15); // before the unvalued LEDGER-A fixture
        Long owner = material.getCreatedBy();
        var opening = batch("AMT-OPEN", SOURCE, day, "30", "0", owner);
        opening.setSourceDocType("OPENING");
        opening.setUnitPrice(new BigDecimal("2.5"));
        var salesCustomer = batch("AMT-SO-CUST", SOURCE, day, "10", "0", owner);
        salesCustomer.setSourceDocType("SALES_ORDER_CUSTOMER_SUPPLIED");
        salesCustomer.setUnitPrice(new BigDecimal("9")); // 有价也不计本厂成本
        batch("AMT-ARRIVAL", SOURCE, day, "4", "0", owner).setSourceDocType("CUSTOMER_MATERIAL_ARRIVAL");
        var ownedOpening = batch("AMT-OPEN-CUST", SOURCE, day, "6", "0", owner);
        ownedOpening.setSourceDocType("OPENING");
        ownedOpening.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        ownedOpening.setUnitPrice(new BigDecimal("3"));
        em.flush();

        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(line.getInboundQty()).isEqualByComparingTo("50");
        assertThat(line.getInboundAmount()).isEqualByComparingTo("75.00");
        assertThat(line.getCustomerSuppliedInboundQty()).isEqualByComparingTo("20");
        assertThat(line.getClosingQty()).isEqualByComparingTo("50");
        assertThat(line.getCustomerClosingQty()).isEqualByComparingTo("20");
        assertThat(line.getOwnClosingQty()).isEqualByComparingTo("30");
        assertThat(line.getClosingAmount()).isEqualByComparingTo("75.00");
        assertThat(line.isAmountUnknown()).isFalse();

        // 有金额权限时导出本厂入库金额、当期客户来料和客户期末结存。
        var out = new java.io.ByteArrayOutputStream();
        ledger.exportInventoryLedger(FACTORY, day, day, MATERIAL, true, out);
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(out.toByteArray()))) {
            var header = workbook.getSheetAt(0).getRow(0);
            var row = workbook.getSheetAt(0).getRow(1);
            assertThat(header.getLastCellNum()).isEqualTo((short) 30);
            assertThat(row.getCell(13).getNumericCellValue()).isEqualTo(75.0);
            assertThat(row.getCell(20).getNumericCellValue()).isEqualTo(20.0);
            assertThat(row.getCell(29).getNumericCellValue()).isEqualTo(20.0);
        }
        // 无金额权限时仅导出数量列。
        var response = new MockHttpServletResponse();
        controller.exportLedger(FACTORY, day, day, MATERIAL, null, new MockHttpServletRequest(), response);
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(response.getContentAsByteArray()))) {
            var row = workbook.getSheetAt(0).getRow(1);
            assertThat(workbook.getSheetAt(0).getRow(0).getLastCellNum()).isEqualTo((short) 22);
            assertThat(row.getCell(4).getNumericCellValue()).isEqualTo(50.0);
            assertThat(row.getCell(12).getNumericCellValue()).isEqualTo(20.0);
            assertThat(row.getCell(21).getNumericCellValue()).isEqualTo(20.0);
        }
        // JSON 遮蔽仍走 PriceFieldResponseAdvice: 入库金额标 @PriceSensitive, 客户来料数量不是金额
        assertThat(InventoryLedgerLineDTO.class.getDeclaredField("inboundAmount")
                .isAnnotationPresent(com.cretas.aims.security.PriceSensitive.class)).isTrue();
        assertThat(InventoryLedgerLineDTO.class.getDeclaredField("customerSuppliedInboundQty")
                .isAnnotationPresent(com.cretas.aims.security.PriceSensitive.class)).isFalse();
    }

    /** B669-AMT: 本厂 OPENING 批缺单价 → 入库金额未知 (null, 界面「—」), 不当 0; 期末/出库/均价一并 null. */
    @Test
    void openingWithoutUnitPriceMakesInboundAmountUnknownNotZero() {
        LocalDate day = transferDay.plusDays(6);
        Long owner = material.getCreatedBy();
        var priced = batch("AMT-OPEN-PRICED", SOURCE, day, "10", "0", owner);
        priced.setSourceDocType("OPENING");
        priced.setUnitPrice(new BigDecimal("4"));
        batch("AMT-OPEN-NOPRICE", SOURCE, day, "5", "0", owner).setSourceDocType("OPENING");
        em.flush();

        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(line.getInboundQty()).isEqualByComparingTo("15");
        assertThat(line.getInboundAmount()).isNull();
        assertThat(line.getClosingAmount()).isNull();
        assertThat(line.getOutboundAmount()).isNull();
        assertThat(line.getMovingAvgUnitPrice()).isNull();
        assertThat(line.isQuantityUnknown()).isFalse();
        assertThat(line.getCustomerSuppliedInboundQty()).isEqualByComparingTo("0");
    }

    /** B669-AMT r2 (B1): 归属为空的历史 OPENING 批按本厂处理 — 有价计入库金额, 不被三值逻辑吃成 0. */
    @Test
    void nullOwnershipOpeningWithPriceIsValuedAsCompanyStock() {
        LocalDate day = transferDay.minusDays(15);
        Long owner = material.getCreatedBy();
        var legacy = batch("AMT-NULL-PRICED", SOURCE, day, "10", "0", owner);
        legacy.setSourceDocType("OPENING");
        legacy.setOwnership(null);
        legacy.setUnitPrice(new BigDecimal("4"));
        em.flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM material_batches WHERE id = ? AND ownership IS NULL",
                Integer.class, "AMT-NULL-PRICED")).isEqualTo(1);

        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(line.getInboundQty()).isEqualByComparingTo("10");
        assertThat(line.getInboundAmount()).isEqualByComparingTo("40.00");
        assertThat(line.isQuantityUnknown()).isFalse();
        assertThat(line.getCustomerSuppliedInboundQty()).isEqualByComparingTo("0");
        assertThat(line.getClosingAmount()).isEqualByComparingTo("40.00");
    }

    /** B669-AMT r2 (B1): 归属为空的历史 OPENING 批缺单价 → 入库金额未知 (null), 不当 0. */
    @Test
    void nullOwnershipOpeningWithoutPriceMakesInboundAmountUnknown() {
        LocalDate day = transferDay.plusDays(8);
        Long owner = material.getCreatedBy();
        var priced = batch("AMT-NULL-P2", SOURCE, day, "10", "0", owner);
        priced.setSourceDocType("OPENING");
        priced.setUnitPrice(new BigDecimal("4"));
        var legacy = batch("AMT-NULL-NOPRICE", SOURCE, day, "5", "0", owner);
        legacy.setSourceDocType("OPENING");
        legacy.setOwnership(null);
        em.flush();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM material_batches WHERE id = ? AND ownership IS NULL",
                Integer.class, "AMT-NULL-NOPRICE")).isEqualTo(1);

        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(line.getInboundQty()).isEqualByComparingTo("15");
        assertThat(line.getInboundAmount()).isNull();
        assertThat(line.getClosingAmount()).isNull();
        assertThat(line.getOutboundAmount()).isNull();
        assertThat(line.getMovingAvgUnitPrice()).isNull();
    }

    @ParameterizedTest
    @CsvSource({
            "0, 0, 30, 20, 0, 75",
            "20, 0, 10, 20, 50, 25",
            "0, 20, 30, 0, 0, 75",
            "20, 20, 10, 0, 50, 25"
    })
    void customerReceiptsAndIssuesPreservePhysicalTotalsAndOwnValuation(
            int ownIssue, int customerIssue, int ownClosing, int customerClosing,
            int outboundAmount, int closingAmount) {
        LocalDate day = transferDay.minusDays(15);
        Long owner = material.getCreatedBy();
        var company = batch("AMT-CONS-OPEN", SOURCE, day, "30", Integer.toString(ownIssue), owner);
        company.setSourceDocType("OPENING");
        company.setUnitPrice(new BigDecimal("2.5"));
        var customer = batch("AMT-CONS-CUST", SOURCE, day, "20", Integer.toString(customerIssue), owner);
        customer.setSourceDocType("CUSTOMER_MATERIAL_ARRIVAL");
        LocalDateTime postedAt = day.atTime(9, 0);
        if (ownIssue > 0) {
            consumption(company, Integer.toString(ownIssue), "RAW_MATERIAL", postedAt, postedAt, owner);
        }
        if (customerIssue > 0) {
            consumption(customer, Integer.toString(customerIssue), "RAW_MATERIAL", postedAt, postedAt, owner);
        }
        em.flush();

        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(line.isQuantityUnknown()).isFalse();
        assertThat(line.isAmountUnknown()).isFalse();
        assertThat(line.getOpeningQty()).isZero();
        assertThat(line.getCustomerOpeningQty()).isZero();
        assertThat(line.getInboundQty()).isEqualByComparingTo("50");
        assertThat(line.getCustomerSuppliedInboundQty()).isEqualByComparingTo("20");
        assertThat(line.getOutboundProductionQty()).isEqualByComparingTo(BigDecimal.valueOf(ownIssue + customerIssue));
        assertThat(line.getCustomerOutboundProductionQty()).isEqualByComparingTo(BigDecimal.valueOf(customerIssue));
        assertThat(line.getClosingQty()).isEqualByComparingTo(BigDecimal.valueOf(ownClosing + customerClosing));
        assertThat(line.getOwnClosingQty()).isEqualByComparingTo(BigDecimal.valueOf(ownClosing));
        assertThat(line.getCustomerClosingQty()).isEqualByComparingTo(BigDecimal.valueOf(customerClosing));

        BigDecimal openingAmount = line.getOpeningAmount() == null ? BigDecimal.ZERO : line.getOpeningAmount();
        assertThat(line.getInboundAmount()).isEqualByComparingTo("75.00");
        assertThat(line.getMovingAvgUnitPrice()).isEqualByComparingTo("2.5");
        assertThat(line.getClosingAmount()).isEqualByComparingTo(BigDecimal.valueOf(closingAmount));
        assertThat(line.getOutboundAmount()).isEqualByComparingTo(BigDecimal.valueOf(outboundAmount));
        assertThat(openingAmount.add(line.getInboundAmount()).subtract(line.getOutboundAmount()))
                .isEqualByComparingTo(line.getClosingAmount());
        assertThat(line.getMovingAvgUnitPrice().multiply(line.getOwnClosingQty()))
                .isEqualByComparingTo(line.getClosingAmount());
    }

    @Test
    void customerOnlyStockCarriesThroughSnapshotAndPostsIssueWithoutOwnValuation() {
        LocalDate first = transferDay.minusMonths(1).withDayOfMonth(1);
        LocalDate previous = first.minusDays(1);
        Long owner = material.getCreatedBy();
        var customer = batch("CUSTOMER-CARRY", SOURCE, previous, "20", "5", owner);
        customer.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        customer.setSourceDocType("OPENING");
        LocalDateTime postedAt = first.atTime(9, 0);
        consumption(customer, "5", "RAW_MATERIAL", postedAt, postedAt, owner);
        em.flush();

        var beforeClose = ledger.getLedger(FACTORY, previous, previous, MATERIAL).get(0);
        assertThat(beforeClose.isQuantityUnknown()).isFalse();
        assertThat(beforeClose.getClosingQty()).isEqualByComparingTo("20");
        assertThat(beforeClose.getCustomerClosingQty()).isEqualByComparingTo("20");
        assertThat(beforeClose.getOwnClosingQty()).isZero();
        assertThat(beforeClose.getClosingAmount()).isNull();
        persistClosingSnapshot(previous, beforeClose.getClosingQty(), beforeClose.getCustomerClosingQty(),
                beforeClose.getClosingAmount());

        var next = ledger.getLedger(FACTORY, first, first, MATERIAL).get(0);
        assertThat(next.isQuantityUnknown()).isFalse();
        assertThat(next.getOpeningQty()).isEqualByComparingTo("20");
        assertThat(next.getCustomerOpeningQty()).isEqualByComparingTo("20");
        assertThat(next.getOutboundProductionQty()).isEqualByComparingTo("5");
        assertThat(next.getCustomerOutboundProductionQty()).isEqualByComparingTo("5");
        assertThat(next.getClosingQty()).isEqualByComparingTo("15");
        assertThat(next.getCustomerClosingQty()).isEqualByComparingTo("15");
        assertThat(next.getOwnClosingQty()).isZero();
        assertThat(next.getOpeningAmount()).isNull();
        assertThat(next.getOutboundAmount()).isNull();
        assertThat(next.getClosingAmount()).isNull();
        assertThat(next.getMovingAvgUnitPrice()).isNull();
    }

    @Test
    void legacySnapshotWithCustomerHistoryHasUnknownOwnershipEvenAfterCustomerStockIsDepleted() {
        LocalDate first = transferDay.minusMonths(1).withDayOfMonth(1);
        LocalDate previous = first.minusDays(1);
        Long owner = material.getCreatedBy();
        var customer = batch("LEGACY-CUSTOMER-DEPLETED", SOURCE, previous, "20", "20", owner);
        customer.setSourceDocType("CUSTOMER_MATERIAL_ARRIVAL");
        LocalDateTime postedAt = previous.atTime(9, 0);
        consumption(customer, "20", "RAW_MATERIAL", postedAt, postedAt, owner);
        persistClosingSnapshot(previous, BigDecimal.TEN, null, new BigDecimal("25"));

        var line = ledger.getLedger(FACTORY, first, first, MATERIAL).get(0);
        assertThat(line.isQuantityUnknown()).isTrue();
        assertThat(line.getUnknownReason()).isEqualTo("LEGACY_OWNERSHIP_UNKNOWN");
        assertThat(line.getCustomerOpeningQty()).isNull();
        assertThat(line.getCustomerSuppliedInboundQty()).isNull();
        assertThat(line.getOwnClosingQty()).isNull();
        assertThat(line.getClosingAmount()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    void archivedUnclassifiedBatchCannotProveLegacyOpeningOrTypedDispatch(boolean legacy) {
        LocalDate first = transferDay.minusMonths(1).withDayOfMonth(1);
        var batch = batch("ARCHIVE-UNKNOWN", SOURCE, first.minusDays(1), "10", "1", material.getCreatedBy());
        batch.setOwnership(null);
        batch.setSourceDocType(null);
        if (!legacy) {
            consumption(batch, "1", "TRANSFER_OUT", first.atTime(9, 0), null, material.getCreatedBy());
        }
        batch.setDeletedAt(first.atTime(10, 0));
        persistClosingSnapshot(first.minusDays(1), BigDecimal.TEN, legacy ? null : BigDecimal.ZERO, new BigDecimal("25"));

        var line = ledger.getLedger(FACTORY, first, first, MATERIAL).getFirst();
        assertThat(line.getUnknownReason()).isEqualTo("OWNERSHIP_UNRESOLVED");
        assertThat(line.isQuantityUnknown()).isTrue();
        assertThat(line.isAmountUnknown()).isTrue();
        assertThat(line.getClosingAmount()).isNull();
    }

    @Test
    void companyOnlyRoundingMatchesPreOwnershipLedger() {
        LocalDate day = transferDay.minusDays(15);
        Long owner = material.getCreatedBy();
        for (String price : List.of("1.37", "1.41", "2.03")) {
            var stock = batch("OWN-" + price, SOURCE, day, "300", "250", owner);
            stock.setSourceDocType("OPENING");
            stock.setUnitPrice(new BigDecimal(price));
            consumption(stock, "250", "RAW_MATERIAL", day.atTime(8, 0), day.atTime(9, 0), owner);
        }
        em.flush();
        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).getFirst();
        // Measured on aae965355f with this fixture on PostgreSQL. Displayed outbound uses closing price.
        assertThat(line.getInboundQty()).isEqualByComparingTo("900");
        assertThat(line.getInboundAmount()).isEqualByComparingTo("1443.00");
        assertThat(line.getOutboundProductionQty()).isEqualByComparingTo("750");
        assertThat(line.getOutboundAmount()).isEqualByComparingTo("1202.63");
        assertThat(line.getClosingQty()).isEqualByComparingTo("150");
        assertThat(line.getClosingAmount()).isEqualByComparingTo("240.52");
        assertThat(line.getMovingAvgUnitPrice()).isEqualByComparingTo("1.6035");
    }

    @Test
    void cancelledSalesReceiptAndWorkshopCopyRequireDeletedSourceDocuments() {
        LocalDate day = transferDay.minusDays(15);
        Long owner = material.getCreatedBy();
        var order = new com.cretas.aims.entity.inventory.SalesOrder();
        order.setId("CANCELLED-ORDER");
        order.setFactoryId(FACTORY);
        order.setOrderNumber("CANCELLED-ORDER");
        order.setCustomerId("CUSTOMER-" + FACTORY);
        order.setOrderDate(day);
        order.setCreatedBy(owner);
        em.persist(order);
        var task = new com.cretas.aims.entity.inventory.SalesOrderSuppliedMaterialRequirement();
        task.setFactoryId(FACTORY);
        task.setCustomerId(order.getCustomerId());
        task.setSalesOrderId(order.getId());
        task.setMaterialTypeId(MATERIAL);
        task.setMaterialName(material.getName());
        task.setExpectedQuantity(BigDecimal.TEN);
        task.setUnit("kg");
        task.setExpectedArrivalAt(day.atStartOfDay());
        task.setTargetWarehouseId(SOURCE);
        em.persist(task);
        var source = batch("CANCELLED-SALES", SOURCE, day, "10", "1", owner);
        source.setSourceDocType("SALES_ORDER_CUSTOMER_SUPPLIED");
        source.setSourceDocId(task.getId());
        source.setDeletedAt(day.atTime(12, 0));
        em.flush();
        assertThat(ledger.hasCustomerOwnedHistory(FACTORY, MATERIAL, day)).isTrue();
        task.setDeletedAt(source.getDeletedAt());
        order.setDeletedAt(source.getDeletedAt());
        em.flush();
        assertThat(ledger.hasCustomerOwnedHistory(FACTORY, MATERIAL, day)).isFalse();

        var req = new FactoryMaterialRequisition();
        req.setId("CANCELLED-MR");
        req.setFactoryId(FACTORY);
        req.setRequisitionNo("CANCELLED-MR");
        req.setProductionPlanId("LEDGER-PLAN");
        req.setSourceWarehouseId(SOURCE);
        req.setTargetWarehouseId(TARGET);
        req.setTransferredAt(day.atTime(8, 0));
        req.setStatus(FactoryMaterialRequisition.Status.CLOSED);
        em.persist(req);
        var workshop = batch("CANCELLED-WORKSHOP", TARGET, day, "1", "0", owner);
        workshop.setSourceDocType("MATERIAL_REQUISITION");
        workshop.setSourceDocId(req.getId());
        workshop.setOwnership(com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED);
        workshop.setDeletedAt(source.getDeletedAt());
        em.flush();
        assertThat(ledger.hasCustomerOwnedHistory(FACTORY, MATERIAL, day)).isTrue();
        req.setDeletedAt(source.getDeletedAt());
        em.flush();
        assertThat(ledger.hasCustomerOwnedHistory(FACTORY, MATERIAL, day)).isFalse();
    }

    @Test
    void deletedReceiptAndNoticeAreIgnoredOnlyWhileUnreferenced() {
        LocalDate first = transferDay.minusMonths(1).withDayOfMonth(1);
        Long owner = material.getCreatedBy();
        var notice = new CustomerMaterialArrivalNotice();
        notice.setFactoryId(FACTORY);
        notice.setNoticeNumber("DELETED-CUSTOMER");
        notice.setReason(UnorderedInboundReason.CUSTOMER_MATERIAL);
        notice.setCustomerId("CUSTOMER");
        notice.setCreatedBy(owner);
        notice.setStatus(CustomerMaterialArrivalStatus.OPEN);
        notice.setDeletedAt(first.atStartOfDay());
        notices.saveAndFlush(notice);
        var stock = batch("DELETED-RECEIPT", SOURCE, first.minusDays(1), "5", "0", owner);
        stock.setSourceDocType("CUSTOMER_MATERIAL_ARRIVAL");
        stock.setSourceDocId(notice.getId());
        stock.setOwnership(com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED);
        stock.setDeletedAt(first.atStartOfDay());
        persistClosingSnapshot(first.minusDays(1), BigDecimal.TEN, null, new BigDecimal("25"));

        assertThat(ledger.hasCustomerOwnedHistory(FACTORY, MATERIAL, first)).isFalse();
        var line = ledger.getLedger(FACTORY, first, first, MATERIAL).getFirst();
        assertThat(line.isQuantityUnknown()).isFalse();
        assertThat(line.getOwnClosingQty()).isEqualByComparingTo("10");
        assertThat(line.getClosingAmount()).isEqualByComparingTo("25");
        consumption(stock, "1", "PRODUCTION_ISSUE", first.atTime(9, 0), null, owner);
        em.flush();
        assertThat(ledger.hasCustomerOwnedHistory(FACTORY, MATERIAL, first)).isTrue();
        assertThat(ledger.getLedger(FACTORY, first, first, MATERIAL).getFirst().getUnknownReason())
                .isEqualTo("OWNERSHIP_UNRESOLVED");
    }

    @Test
    void legacySnapshotWithoutCustomerHistoryCarriesEntireStockAsOwn() {
        LocalDate first = transferDay.minusMonths(1).withDayOfMonth(1);
        persistClosingSnapshot(first.minusDays(1), BigDecimal.TEN, null, new BigDecimal("25"));

        var line = ledger.getLedger(FACTORY, first, first, MATERIAL).get(0);
        assertThat(line.isQuantityUnknown()).isFalse();
        assertThat(line.isAmountUnknown()).isFalse();
        assertThat(line.getOpeningQty()).isEqualByComparingTo("10");
        assertThat(line.getCustomerOpeningQty()).isZero();
        assertThat(line.getClosingQty()).isEqualByComparingTo("10");
        assertThat(line.getCustomerClosingQty()).isZero();
        assertThat(line.getOwnClosingQty()).isEqualByComparingTo("10");
        assertThat(line.getOpeningAmount()).isEqualByComparingTo("25");
        assertThat(line.getClosingAmount()).isEqualByComparingTo("25");
        assertThat(line.getMovingAvgUnitPrice()).isEqualByComparingTo("2.5");
    }

    @Test
    void unorderedGiftAndCustomerReceiptShareADocumentTypeButOnlyTheGiftIsValued() {
        LocalDate day = transferDay.minusDays(15);
        material.setIsActive(true);
        em.merge(material);
        em.find(FactoryWarehouse.class, SOURCE).setIsActive(true);
        var units = mock(UnitContractService.class);
        var kg = new CanonicalUnit("kg", UnitDimension.MASS, "kg", BigDecimal.ONE, "kg", 4,
                java.util.Set.of(UnitUsageScope.INVENTORY_QUANTITY), "kg", true);
        when(units.normalize(FACTORY, "kg")).thenReturn(new UnitNormalizationResult("kg", "kg", kg));
        when(units.supportsUsage(FACTORY, "kg", UnitUsageScope.INVENTORY_QUANTITY)).thenReturn(true);
        var receipts = new CustomerMaterialArrivalNoticeService(notices, null, materials, warehouses,
                mock(WarehouseInventoryGuardService.class), units, batches, mock(MaterialBatchMapper.class));
        org.springframework.test.util.ReflectionTestUtils.setField(receipts, "clock", java.time.Clock.fixed(
                day.atStartOfDay(java.time.ZoneOffset.UTC).toInstant(), java.time.ZoneOffset.UTC));
        for (var reason : List.of(UnorderedInboundReason.GIFT, UnorderedInboundReason.CUSTOMER_MATERIAL)) {
            var notice = new CustomerMaterialArrivalNotice();
            notice.setFactoryId(FACTORY);
            notice.setNoticeNumber("NOTICE-" + reason);
            notice.setReason(reason);
            notice.setCreatedBy(material.getCreatedBy());
            notice.setStatus(CustomerMaterialArrivalStatus.OPEN);
            if (reason == UnorderedInboundReason.CUSTOMER_MATERIAL) notice.setCustomerId("CUSTOMER");
            notices.saveAndFlush(notice);
            var request = new CustomerMaterialArrivalReceiptRequest();
            request.setIdempotencyKey("event-" + reason);
            request.setWarehouseId(SOURCE);
            request.setMaterialTypeId(MATERIAL);
            request.setReceivedQuantity(BigDecimal.TEN);
            receipts.receive(FACTORY, notice.getId(), request, material.getCreatedBy());
            var received = batches.findByFactoryIdAndSourceDocTypeAndSourceEventKey(
                    FACTORY, CustomerMaterialArrivalNoticeService.SOURCE_TYPE, request.getIdempotencyKey()).orElseThrow();
            received.setUnitPrice(new BigDecimal("3"));
            String qty = reason == UnorderedInboundReason.GIFT ? "2" : "5";
            received.setUsedQuantity(new BigDecimal(qty));
            consumption(received, qty, "PRODUCTION_ISSUE", day.atTime(9, 0), null, material.getCreatedBy());
        }
        em.flush();
        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).getFirst();
        assertThat(line.getCustomerSuppliedInboundQty()).isEqualByComparingTo("10");
        assertThat(line.getInboundAmount()).isEqualByComparingTo("30");
        assertThat(line.getCustomerClosingQty()).isEqualByComparingTo("5");
        assertThat(line.getOwnClosingQty()).isEqualByComparingTo("8");
        assertThat(line.getOutboundAmount()).isEqualByComparingTo("6");
        assertThat(line.getClosingAmount()).isEqualByComparingTo("24");
    }

    @Test
    void legacyUnclassifiedBatchMustNotBeAssumedCompanyOwned() {
        LocalDate day = transferDay.minusDays(15);
        var unknown = batch("UNKNOWN-LEGACY", SOURCE, day.minusDays(1), "5", "1", material.getCreatedBy());
        unknown.setOwnership(null);
        consumption(unknown, "1", "PRODUCTION_ISSUE", day.atTime(9, 0), null, material.getCreatedBy());
        em.flush();
        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).getFirst();
        assertThat(line.getUnknownReason()).isEqualTo("OWNERSHIP_UNRESOLVED");
        assertThat(line.isAmountUnknown()).isTrue();
        assertThat(line.getOwnClosingQty()).isNull();
    }

    @Test
    void customerLossAndSamplingDoNotChangeOwnAmountOrIssuePrice() {
        LocalDate day = transferDay.minusDays(15);
        Long owner = material.getCreatedBy();
        var own = batch("OWN-PRICED", SOURCE, day, "30", "0", owner);
        own.setSourceDocType("OPENING");
        own.setUnitPrice(new BigDecimal("2.5"));
        var customer = batch("CUST-ADJ", SOURCE, day, "18", "1", owner);
        customer.setSourceDocType("CUSTOMER_MATERIAL_ARRIVAL");
        customer.setOriginalReceiptQuantity(new BigDecimal("20"));
        customer.setUnitPrice(new BigDecimal("100"));
        adjustment(customer, day, owner, "20", "-2", "18", "decrease");
        sample(customer, day.atTime(11, 0), "-1", null, owner);
        em.flush();

        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).getFirst();
        assertThat(line.isAmountUnknown()).isFalse();
        assertThat(line.getStocktakeLossQty()).isEqualByComparingTo("2");
        assertThat(line.getCustomerStocktakeLossQty()).isEqualByComparingTo("2");
        assertThat(line.getStocktakeLossAmount()).isNull();
        assertThat(line.getCustomerSampleConsumptionQty()).isEqualByComparingTo("1");
        assertThat(line.getCustomerClosingQty()).isEqualByComparingTo("17");
        assertThat(line.getOwnClosingQty()).isEqualByComparingTo("30");
        assertThat(line.getClosingAmount()).isEqualByComparingTo("75");
        assertThat(line.getMovingAvgUnitPrice()).isEqualByComparingTo("2.5");
        var next = ledger.getLedger(FACTORY, day.plusDays(1), day.plusDays(1), MATERIAL).getFirst();
        assertThat(next.getCustomerOpeningQty()).isEqualByComparingTo("17");
        assertThat(next.getOwnOpeningQty()).isEqualByComparingTo("30");
    }

    @Test
    void gapRollsForwardEachOwnerAndRejectsOverdrawEvenWhenPhysicalTotalIsPositive() {
        LocalDate first = transferDay.minusMonths(1).withDayOfMonth(1);
        Long owner = material.getCreatedBy();
        var own = batch("OWN-GAP", SOURCE, first.minusDays(1), "30", "20", owner);
        own.setSourceDocType("OPENING");
        own.setUnitPrice(new BigDecimal("2.50"));
        persistClosingSnapshot(first.minusDays(1), new BigDecimal("30"), BigDecimal.ZERO, new BigDecimal("75"));
        var customer = batch("CUSTOMER-GAP", SOURCE, first, "20", "5", owner);
        customer.setSourceDocType("CUSTOMER_MATERIAL_ARRIVAL");
        var time = first.atTime(9, 0);
        consumption(customer, "5", "RAW_MATERIAL", time, time, owner);
        consumption(own, "20", "RAW_MATERIAL", time, time, owner);
        em.flush();

        LocalDate next = first.plusDays(1);
        var line = ledger.getLedger(FACTORY, next, next, MATERIAL).getFirst();
        assertThat(line.getOpeningQty()).isEqualByComparingTo("25");
        assertThat(line.getCustomerOpeningQty()).isEqualByComparingTo("15");
        assertThat(line.getOwnOpeningQty()).isEqualByComparingTo("10");
        assertThat(line.getOpeningAmount()).isEqualByComparingTo("25");
        assertThat(line.getMovingAvgUnitPrice()).isEqualByComparingTo("2.5");

        consumption(own, "11", "RAW_MATERIAL", time.plusDays(1), time.plusDays(1), owner);
        em.flush();
        for (var date : List.of(next, next.plusDays(1))) {
            var invalid = ledger.getLedger(FACTORY, date, date, MATERIAL).getFirst();
            assertThat(invalid.isQuantityUnknown()).isTrue();
            assertThat(invalid.isAmountUnknown()).isTrue();
            assertThat(invalid.getUnknownReason()).isEqualTo("NEGATIVE_OWN_STOCK");
            assertThat(invalid.getClosingAmount()).isNull();
        }
    }

    @Test
    void postedSettlementWithMissingBatchMakesOwnershipUnknown() {
        LocalDate day = transferDay.minusDays(15);
        var stock = batch("UNRESOLVED-OPEN", SOURCE, day, "10", "0", material.getCreatedBy());
        stock.setSourceDocType("OPENING");
        stock.setUnitPrice(new BigDecimal("2.5"));
        var settlement = formalSettlement(day.atTime(9, 0));
        var detail = new ProductionSettlementConsumption();
        detail.setSettlementId(settlement.getId());
        detail.setFactoryId(FACTORY);
        detail.setProductionPlanId(settlement.getProductionPlanId());
        detail.setSourceType("RAW_MATERIAL");
        detail.setMaterialTypeId(MATERIAL);
        detail.setMaterialBatchId("MISSING-PRODUCTION-BATCH");
        detail.setQuantity(BigDecimal.ONE);
        em.persist(detail);
        em.flush();

        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(line.isQuantityUnknown()).isTrue();
        assertThat(line.getUnknownReason()).isEqualTo("OWNERSHIP_UNRESOLVED");
        assertThat(line.getCustomerOutboundProductionQty()).isNull();
        assertThat(line.getOwnClosingQty()).isNull();
        assertThat(line.getOutboundAmount()).isNull();
    }

    private void persistClosingSnapshot(LocalDate month, BigDecimal closingQty,
                                        BigDecimal customerClosingQty, BigDecimal closingAmount) {
        var period = AccountingPeriod.builder().factoryId(FACTORY).year(month.getYear())
                .month(month.getMonthValue()).status(AccountingPeriod.Status.CLOSED).build();
        em.persist(period);
        em.persist(InventoryLedgerSnapshot.builder().factoryId(FACTORY).accountingPeriodId(period.getId())
                .materialTypeId(MATERIAL).unit("kg").closingQty(closingQty)
                .customerClosingQty(customerClosingQty).closingAmount(closingAmount).build());
        em.flush();
        em.clear();
    }

    @ParameterizedTest
    @CsvSource({"23, 0", "20, 3"})
    void requisitionTransfersAndReturnsCancelForFactoryButReconcileBothWarehouses(String settled, String wastage) {
        LocalDate day = transferDay.plusDays(2);
        Long owner = material.getCreatedBy();
        var source = batch("BC066-RAW", SOURCE, day.minusDays(1), "83", "23", owner);
        source.setSourceDocType("OPENING");
        var workshop = batch("BC066-WORKSHOP", TARGET, day, "33", "33", owner);
        var requisition = new FactoryMaterialRequisition();
        requisition.setId("LEDGER-MR");
        requisition.setFactoryId(FACTORY);
        requisition.setRequisitionNo("LEDGER-MR");
        requisition.setProductionPlanId("LEDGER-PLAN");
        requisition.setSourceWarehouseId(SOURCE);
        requisition.setTargetWarehouseId(TARGET);
        requisition.setTransferredAt(day.atTime(8, 0));
        requisition.setStatus(FactoryMaterialRequisition.Status.CLOSED);
        requisition.setClosedAt(day.atTime(11, 0));
        em.persist(requisition);
        var item = new FactoryMaterialRequisitionItem();
        item.setId("LEDGER-MR-ITEM");
        item.setRequisition(requisition);
        item.setMaterialTypeId(MATERIAL);
        item.setWastageQty(new BigDecimal(wastage));
        item.setBatchNumbers(List.of(Map.of("batchId", source.getId(),
                "workshopBatchId", workshop.getId(), "qty", new BigDecimal("33"))));
        em.persist(item);
        workshop.setSourceDocType("MATERIAL_REQUISITION");
        workshop.setSourceDocId(requisition.getId());
        consumption(workshop, settled, "PACKAGING", day.atTime(9, 0), day.atTime(10, 0), owner);
        consumption(workshop, "1", "PACKAGING", day.atTime(9, 0), null, owner);
        consumption(source, "-10", "MATERIAL_RETURN", day.atTime(11, 0), null, owner)
                .setNotes("production material return: requisition=LEDGER-MR, item=LEDGER-MR-ITEM");
        em.flush();

        var factory = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(factory.getOpeningQty()).isEqualByComparingTo("93");
        assertThat(factory.getOutboundProductionQty()).isEqualByComparingTo("23");
        assertThat(factory.getTransferInQty()).isZero();
        assertThat(factory.getTransferOutQty()).isZero();
        assertThat(factory.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
        var sourceLedger = ledger.getWarehouseLedger(FACTORY, day, day, MATERIAL, SOURCE).get(0);
        assertThat(sourceLedger.getTransferOutQty()).isEqualByComparingTo("33");
        assertThat(sourceLedger.getTransferInQty()).isEqualByComparingTo("10");
        assertThat(sourceLedger.getClosingQty()).isEqualByComparingTo(physicalBalance(SOURCE));
        var workshopLedger = ledger.getWarehouseLedger(FACTORY, day, day, MATERIAL, TARGET).get(0);
        assertThat(workshopLedger.getTransferInQty()).isEqualByComparingTo("33");
        assertThat(workshopLedger.getTransferOutQty()).isEqualByComparingTo("10");
        assertThat(workshopLedger.getOutboundProductionQty()).isEqualByComparingTo("23");
        assertThat(workshopLedger.getClosingQty()).isEqualByComparingTo(physicalBalance(TARGET));

        item.setBatchNumbers(List.of(Map.of("batchId", "MISSING-SOURCE",
                "workshopBatchId", workshop.getId(), "qty", new BigDecimal("33"))));
        em.flush();
        assertThat(ledger.getLedger(FACTORY, day, day, MATERIAL).getFirst().getUnknownReason())
                .isEqualTo("OWNERSHIP_UNRESOLVED");
    }

    @Test
    void reversalKeepsThePostedDayBeforeRestoringStockOnTheReversalDay() {
        LocalDate day = transferDay.plusDays(2);
        Long owner = material.getCreatedBy();
        var carton = batch("L1-CARTON", SOURCE, day.minusDays(1), "174.5", "0", owner);
        carton.setSourceDocType("OPENING");
        consumption(carton, "2", "PACKAGING", day.atTime(8, 0), null, owner);
        em.persist(new MaterialSettlementReversal(FACTORY, MATERIAL, carton.getId(),
                day.atTime(9, 0), day.plusDays(1).atTime(10, 0), new BigDecimal("2"), new BigDecimal("2")));
        em.flush();

        var posted = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(posted.getOutboundProductionQty()).isEqualByComparingTo("2");
        assertThat(posted.getClosingQty()).isEqualByComparingTo("182.5");
        var reversed = ledger.getLedger(FACTORY, day.plusDays(1), day.plusDays(1), MATERIAL).get(0);
        assertThat(reversed.getOpeningQty()).isEqualByComparingTo(posted.getClosingQty());
        assertThat(reversed.getOutboundProductionQty()).isEqualByComparingTo("-2");
        assertThat(reversed.getClosingQty()).isEqualByComparingTo("184.5");
        assertThat(reversed.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
    }

    @Test
    void reversingAnInterimSettlementArchivesOnlyReportSourcesAndReconcilesStock() {
        LocalDate postedDay = today.minusDays(1);
        LocalDateTime postedAt = postedDay.atTime(10, 0);
        Long owner = material.getCreatedBy();
        var stock = batch("REVERSED-RAW", SOURCE, postedDay.minusDays(1), "10", "5", owner);
        stock.setSourceDocType("OPENING");
        var plan = new ProductionPlan();
        plan.setId("INTERIM-PLAN");
        plan.setFactoryId(FACTORY);
        plan.setPlanNumber("INTERIM-PLAN");
        plan.setProductTypeId("SKU-A");
        plan.setSourceType(PlanSourceType.SAFETY_STOCK);
        plan.setPlannedQuantity(BigDecimal.TEN);
        plan.setPlannedUnit("kg");
        plan.setCreatedBy(owner);
        em.persist(plan);

        var productionBatch = ProductionBatch.builder().factoryId(FACTORY).batchNumber("REVERSED-PRODUCTION")
                .productTypeId("SKU-A").productionPlanId(plan.getId()).quantity(BigDecimal.TEN)
                .unit("kg").status(ProductionBatchStatus.IN_PROGRESS).build();
        em.persist(productionBatch);
        var row = new ProcessSheetRow();
        row.setFactoryId(FACTORY);
        row.setPlanId(plan.getId());
        row.setProcessCode("raw");
        row.setClientRowId("reversal-row");
        row.setBatchId(productionBatch.getId());
        row.setRowPayload("{}");
        row.setInterimSettledAt(postedAt);
        em.persist(row);
        em.persist(ProductionInterimSettlement.builder().factoryId(FACTORY).productionPlanId(plan.getId())
                .sessionSeq(1).postedAt(postedAt).postedBy(owner)
                .summary(Map.of("reversalDetail", Map.of())).build());

        var report = consumption(stock, "2", "RAW_MATERIAL", postedDay.atTime(8, 0), postedAt, owner);
        report.setProductionBatchId(productionBatch.getId());
        var unclassified = consumption(stock, "3", null, postedDay.atTime(8, 0), postedAt, owner);
        unclassified.setConsumedAt(null);
        unclassified.setProductionBatchId(productionBatch.getId());
        em.flush();
        em.clear();

        var before = ledger.getLedger(FACTORY, postedDay, postedDay, MATERIAL).get(0);
        assertThat(before.getOutboundProductionQty()).isEqualByComparingTo("5");
        assertThat(before.getClosingQty()).isEqualByComparingTo(physicalBalance(null));

        assertThat(reversalService.reverseInterimSettle(FACTORY, plan.getId(), 1, owner))
                .containsEntry("rawRestored", 2);
        em.flush();
        em.clear();

        var history = em.createQuery("""
                        SELECT r.batchId AS batch, r.materialTypeId AS material, r.postedAt AS posted,
                               r.reversedAt AS reversed, r.postedQty AS postedQty, r.restoredQty AS restoredQty
                        FROM MaterialSettlementReversal r WHERE r.factoryId = :fid
                        """, Tuple.class)
                .setParameter("fid", FACTORY).getResultList();
        assertThat(history).singleElement().satisfies(event -> {
            assertThat(event.get("batch", String.class)).isEqualTo(stock.getId());
            assertThat(event.get("material", String.class)).isEqualTo(MATERIAL);
            assertThat(event.get("posted", LocalDateTime.class)).isEqualTo(postedAt);
            assertThat(event.get("reversed", LocalDateTime.class).toLocalDate()).isEqualTo(today);
            assertThat(event.get("postedQty", BigDecimal.class)).isEqualByComparingTo("2");
            assertThat(event.get("restoredQty", BigDecimal.class)).isEqualByComparingTo("2");
        });
        assertThat(em.find(MaterialConsumption.class, report.getId()).getInterimSettledAt()).isNull();
        assertThat(em.find(MaterialConsumption.class, unclassified.getId()).getInterimSettledAt()).isNull();
        assertThat(em.find(MaterialBatch.class, stock.getId()).getUsedQuantity()).isZero();

        var posted = ledger.getLedger(FACTORY, postedDay, postedDay, MATERIAL).get(0);
        assertThat(posted.getOutboundProductionQty()).isEqualByComparingTo("2");
        var reversed = ledger.getLedger(FACTORY, today, today, MATERIAL).get(0);
        assertThat(reversed.getOpeningQty()).isEqualByComparingTo(posted.getClosingQty());
        assertThat(reversed.getOutboundProductionQty()).isEqualByComparingTo("-2");
        assertThat(reversed.getClosingQty()).isEqualByComparingTo("20");
        assertThat(reversed.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
    }

    @Test
    void purchaseReturnIsCountedOnceAsPostedStockLoss() {
        LocalDate day = transferDay.plusDays(2);
        Long owner = material.getCreatedBy();
        var batch = batch("RETURN-RAW", SOURCE, day.minusDays(1), "10", "2.123456", owner);
        batch.setSourceDocType("OPENING");
        adjustment(batch, day, owner, "10", "-2.123456", "7.876544", "PURCHASE_RETURN");
        em.flush();

        var ledgerLine = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(ledgerLine.getOpeningQty()).isEqualByComparingTo("20");
        assertThat(ledgerLine.getStocktakeLossQty()).isEqualByComparingTo("2.123456");
        assertThat(ledgerLine.getOutboundProductionQty()).isZero();
        assertThat(ledgerLine.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
    }

    @ParameterizedTest
    @CsvSource({"0", "3"})
    void unknownSnapshotSurvivesPricedReceiptsInGapAndCurrentPeriod(int gapDays) {
        LocalDate first = transferDay.withDayOfMonth(1).plusMonths(2);
        LocalDate day = first.plusDays(gapDays);
        LocalDate closed = first.minusMonths(1);
        var period = AccountingPeriod.builder().factoryId(FACTORY).year(closed.getYear())
                .month(closed.getMonthValue()).status(AccountingPeriod.Status.CLOSED).build();
        em.persist(period);
        em.persist(InventoryLedgerSnapshot.builder().factoryId(FACTORY).accountingPeriodId(period.getId())
                .materialTypeId(MATERIAL).unit("kg").closingQty(BigDecimal.TEN).closingAmount(null).build());
        for (LocalDate date : first.datesUntil(day.plusDays(1)).toList()) {
            var priced = batch("PRICED-" + date, SOURCE, date, "1", "0", material.getCreatedBy());
            priced.setSourceDocType("OPENING");
            priced.setUnitPrice(BigDecimal.TEN);
        }
        em.flush();
        var result = controller.getLedger(FACTORY, day, day, MATERIAL).getBody().getData();
        var row = result.getLines().get(0);
        assertThat(row.getOpeningQty()).isEqualByComparingTo(BigDecimal.valueOf(10 + gapDays));
        assertThat(row.getOpeningAmount()).isNull();
        assertThat(row.getInboundAmount()).isEqualByComparingTo("10");
        assertThat(row.isOpeningAmountUnknown()).isTrue();
        assertThat(row.isInboundAmountUnknown()).isFalse();
        assertThat(row.getClosingAmount()).isNull();
        assertThat(row.getOutboundAmount()).isNull();
        assertThat(row.getMovingAvgUnitPrice()).isNull();
        assertThat(row.isAmountUnknown()).isTrue();
        assertThat(result.isAmountUnknown()).isTrue();
    }

    @ParameterizedTest
    @CsvSource({"purchase,true", "gift,true", "purchase,false", "gift,false"})
    void missingPriceInvalidatesEvenMixedReceiptsButExplicitZeroIsKnown(String source, boolean missing) {
        LocalDate day = transferDay.minusDays(15);
        Long owner = material.getCreatedBy();
        var record = new PurchaseReceiveRecord();
        record.setId("RECEIVE-675");
        record.setReceiveNumber("RECEIVE-675");
        record.setFactoryId(FACTORY);
        record.setSupplierId("SUP-F006");
        record.setReceiveDate(day);
        record.setReceivedBy(owner);
        record.setStatus(PurchaseReceiveStatus.CONFIRMED);
        em.persist(record);
        for (int i = 0; i < 2; i++) {
            BigDecimal price = i == 0 ? BigDecimal.TEN : (missing ? null : BigDecimal.ZERO);
            if ("gift".equals(source)) {
                var gift = newBatch("GIFT-" + i, SOURCE, day, "1", "0", owner);
                gift.setSourceDocType("FREE_GIFT");
                gift.setOriginalReceiptQuantity(BigDecimal.ONE);
                gift.setUnitPrice(price);
                em.persist(gift); // originalReceiptQuantity is insert-only
            } else {
                var item = new PurchaseReceiveItem();
                item.setReceiveRecordId(record.getId());
                item.setMaterialTypeId(MATERIAL);
                item.setReceivedQuantity(BigDecimal.ONE);
                item.setUnit("kg");
                item.setPriceUnit("kg");
                item.setUnitPrice(price);
                em.persist(item);
            }
        }
        em.flush();
        var result = controller.getLedger(FACTORY, day, day, MATERIAL).getBody().getData();
        var row = result.getLines().get(0);
        assertThat(row.getOpeningQty()).isZero();
        assertThat(row.getInboundQty()).isEqualByComparingTo("2");
        assertThat(row.isInboundAmountUnknown()).isEqualTo(missing);
        assertThat(row.isAmountUnknown()).isEqualTo(missing);
        assertThat(result.isAmountUnknown()).isEqualTo(missing);
        if (missing) {
            assertThat(row.getInboundAmount()).isNull();
            assertThat(row.getClosingAmount()).isNull();
            assertThat(row.getOutboundAmount()).isNull();
            assertThat(row.getMovingAvgUnitPrice()).isNull();
        } else {
            assertThat(row.getInboundAmount()).isEqualByComparingTo("10");
            assertThat(row.getClosingAmount()).isEqualByComparingTo("10");
        }
    }

    @Test
    void depletedStockUsesIssuePriceAndNeverInventsZeroForMissingPrice() {
        LocalDate day = transferDay.minusDays(15);
        Long owner = material.getCreatedBy();
        var stock = batch("DEPLETED", SOURCE, day, "5", "5", owner);
        stock.setSourceDocType("OPENING");
        stock.setUnitPrice(new BigDecimal("4"));
        consumption(stock, "5", "RAW_MATERIAL", day.atTime(8, 0), day.atTime(9, 0), owner);
        em.flush();
        var priced = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(priced.getClosingQty()).isZero();
        assertThat(priced.getMovingAvgUnitPrice()).isNull();
        assertThat(priced.getOutboundAmount()).isEqualByComparingTo("20.00");
        stock.setUnitPrice(null);
        em.flush();
        var unknown = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(unknown.getOutboundAmount()).isNull();
        assertThat(unknown.isAmountUnknown()).isTrue();
    }

    @Test
    void zeroPricedGiftStaysKnownOnReceiptAndThroughSnapshotGap() {
        LocalDate first = transferDay.withDayOfMonth(1).plusMonths(2);
        LocalDate closed = first.minusMonths(1);
        var period = AccountingPeriod.builder().factoryId(FACTORY).year(closed.getYear())
                .month(closed.getMonthValue()).status(AccountingPeriod.Status.CLOSED).build();
        em.persist(period);
        em.persist(InventoryLedgerSnapshot.builder().factoryId(FACTORY).accountingPeriodId(period.getId())
                .materialTypeId(MATERIAL).unit("kg").closingQty(BigDecimal.ZERO).closingAmount(BigDecimal.ZERO).build());
        var gift = newBatch("FREE-ZERO", SOURCE, first, "1", "0", material.getCreatedBy());
        gift.setSourceDocType("FREE_GIFT");
        gift.setOriginalReceiptQuantity(BigDecimal.ONE);
        gift.setUnitPrice(BigDecimal.ZERO);
        em.persist(gift);
        em.flush();
        var receipt = ledger.getLedger(FACTORY, first, first, MATERIAL).get(0);
        assertThat(receipt.getInboundAmount()).isZero();
        assertThat(receipt.getClosingAmount()).isEqualByComparingTo("0.00");
        assertThat(receipt.getMovingAvgUnitPrice()).isZero();
        assertThat(receipt.isAmountUnknown()).isFalse();
        var next = ledger.getLedger(FACTORY, first.plusDays(1), first.plusDays(1), MATERIAL).get(0);
        assertThat(next.getOpeningQty()).isEqualByComparingTo("1");
        assertThat(next.getOpeningAmount()).isEqualByComparingTo("0.00");
        assertThat(next.getClosingAmount()).isEqualByComparingTo("0.00");
        assertThat(next.isAmountUnknown()).isFalse();
    }

    @Test
    void rollsClosedSnapshotThroughPostedEventsBeforeTheRequestedDay() {
        LocalDate day = transferDay.withDayOfMonth(1).plusMonths(2).plusDays(8);
        LocalDate closedMonth = day.minusMonths(1);
        var period = AccountingPeriod.builder().factoryId(FACTORY).year(closedMonth.getYear())
                .month(closedMonth.getMonthValue()).status(AccountingPeriod.Status.CLOSED).build();
        em.persist(period);
        em.persist(InventoryLedgerSnapshot.builder().factoryId(FACTORY).accountingPeriodId(period.getId())
                .materialTypeId(MATERIAL).unit("kg").closingQty(BigDecimal.TEN).build());
        Long owner = material.getCreatedBy();
        var added = batch("POST-GAP", SOURCE, day.minusDays(2), "5", "2", owner);
        added.setSourceDocType("OPENING");
        consumption(added, "2", "RAW_MATERIAL", day.minusDays(1).atTime(8, 0), day.atTime(10, 0), owner);
        em.flush();

        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(line.getOpeningQty()).isEqualByComparingTo("15");
        assertThat(line.getOutboundProductionQty()).isEqualByComparingTo("2");
        assertThat(line.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
    }

    @Test
    void formalSettlementDoesNotCoverAnotherBatchEvenAtTheSameStamp() {
        LocalDate day = transferDay.plusDays(2);
        Long owner = material.getCreatedBy();
        var nominalBatch = batch("NOMINAL-RAW", SOURCE, day.minusDays(1), "10", "5", owner);
        var actualBatch = batch("ACTUAL-RAW", TARGET, day.minusDays(1), "10", "2", owner);
        LocalDateTime postedAt = day.atTime(10, 0);
        var settlement = formalSettlement(postedAt);
        consumption(nominalBatch, "5", "RAW_MATERIAL", day.minusDays(1).atTime(8, 0), postedAt, owner)
                .setProductionPlanId(settlement.getProductionPlanId());
        formalLine(settlement, actualBatch, "2");
        em.flush();

        var factoryLine = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(factoryLine.getOpeningQty()).isEqualByComparingTo("30");
        assertThat(factoryLine.getOutboundProductionQty()).isEqualByComparingTo("7");
        assertThat(factoryLine.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
        var sourceLedger = ledger.getWarehouseLedger(FACTORY, day, day, MATERIAL, SOURCE).get(0);
        assertThat(sourceLedger.getOutboundProductionQty()).isEqualByComparingTo("5");
        assertThat(sourceLedger.getClosingQty()).isEqualByComparingTo(physicalBalance(SOURCE));
        var targetLedger = ledger.getWarehouseLedger(FACTORY, day, day, MATERIAL, TARGET).get(0);
        assertThat(targetLedger.getOutboundProductionQty()).isEqualByComparingTo("2");
        assertThat(targetLedger.getClosingQty()).isEqualByComparingTo(physicalBalance(TARGET));
    }

    @Test
    void stampedReportWithoutAnyFormalDetailStillPostsOnce() {
        LocalDate day = transferDay.plusDays(2);
        Long owner = material.getCreatedBy();
        var stock = batch("NO-LINE", SOURCE, day.minusDays(1), "10", "5", owner);
        var stamp = day.atTime(10, 0);
        var settlement = formalSettlement(stamp);
        consumption(stock, "5", "RAW_MATERIAL", stamp, stamp, owner)
                .setProductionPlanId(settlement.getProductionPlanId());
        consumption(stock, "3", "RAW_MATERIAL", stamp, null, owner)
                .setProductionPlanId(settlement.getProductionPlanId());
        em.flush();
        var result = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(result.getOutboundProductionQty()).isEqualByComparingTo("5");
        assertThat(result.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
    }

    private void migrateLegacyConsumptionColumns() {
        em.flush();
        jdbc.execute("""
                ALTER TABLE production_settlement_consumptions
                    ALTER COLUMN quantity TYPE numeric(12,2),
                    ALTER COLUMN available_before TYPE numeric(12,2)
                """);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource(
                        "db/flyway/V20261213_6756__settlement_consumption_quantity_precision.sql"))
                .execute(jdbc.getDataSource());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"0.126", "0.126001"})
    void coveredFractionAddsNoFormalOutbound(String quantity) {
        migrateLegacyConsumptionColumns();
        var day = today.minusDays(1);
        var stock = batch("FRACTION", SOURCE, day.minusDays(2), "10", quantity, material.getCreatedBy());
        var settlement = formalSettlement(day.atTime(10, 0));
        var stamp = day.minusDays(1).atTime(9, 0);
        consumption(stock, quantity, "RAW_MATERIAL", stamp, stamp, material.getCreatedBy())
                .setProductionPlanId(settlement.getProductionPlanId());
        formalLine(settlement, stock, quantity);
        em.flush();
        em.clear();
        var report = ledger.getLedger(FACTORY, day.minusDays(1), day.minusDays(1), MATERIAL).get(0);
        assertThat(report.getOutboundProductionQty()).isEqualByComparingTo(quantity);
        var formal = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(formal.getOutboundProductionQty()).isEqualByComparingTo("0");
        assertThat(formal.getClosingQty()).isEqualByComparingTo(report.getClosingQty());
    }

    @Test
    void fractionalReversalRestoresExactlyTheCoveredQuantity() {
        migrateLegacyConsumptionColumns();
        var stock = batch("FRACTION", SOURCE, today.minusDays(3), "10", "0.126", material.getCreatedBy());
        var settlement = formalSettlement(today.minusDays(1).atTime(10, 0));
        formalLine(settlement, stock, "0.126");
        var production = ProductionBatch.builder().factoryId(FACTORY).batchNumber("FRACTION-PRODUCTION")
                .productTypeId("SKU-A").productionPlanId(settlement.getProductionPlanId()).quantity(BigDecimal.TEN)
                .unit("kg").status(ProductionBatchStatus.IN_PROGRESS).build();
        em.persist(production);
        processRow(production.getId(), settlement.getProductionPlanId());
        var stamp = today.minusDays(2).atTime(9, 0);
        var report = consumption(stock, "0.126", "RAW_MATERIAL", stamp, stamp, material.getCreatedBy());
        report.setProductionPlanId(settlement.getProductionPlanId());
        report.setProductionBatchId(production.getId());
        var log = com.cretas.aims.entity.ReportReversalLog.builder().factoryId(FACTORY)
                .planId(settlement.getProductionPlanId()).batchId(production.getId())
                .submittedBy(material.getCreatedBy()).reason("fractional reversal")
                .status(com.cretas.aims.entity.ReportReversalLog.ReversalStatus.PENDING).build();
        em.persist(log);
        em.flush();
        em.clear();
        var before = physicalBalance(null);
        reportReversal.executeReversal(log.getId(), FACTORY);
        em.flush();
        em.clear();
        assertThat(physicalBalance(null).subtract(before)).isEqualByComparingTo("0.126");
        // The stock clamp alone can mask a rounded detail. Check its archived posting too.
        var archived = jdbc.queryForMap("""
                SELECT d.quantity, r.posted_qty, r.net_posted_qty, r.restored_qty
                FROM material_settlement_reversals r
                JOIN production_settlement_consumptions d
                  ON d.id = r.detail_id AND d.factory_id = r.factory_id AND d.settlement_id = r.settlement_id
                WHERE r.factory_id = ? AND r.settlement_id = ?
                """, FACTORY, settlement.getId());
        assertThat(archived.get("quantity")).isEqualTo(new BigDecimal("0.126000"));
        assertThat(archived.get("posted_qty")).isEqualTo(new BigDecimal("0.126000"));
        assertThat(archived.get("net_posted_qty")).isEqualTo(new BigDecimal("0.000000"));
        assertThat(archived.get("restored_qty")).isEqualTo(new BigDecimal("0.126000"));
        assertThat(ledger.getLedger(FACTORY, today, today, MATERIAL).get(0).getOutboundProductionQty())
                .isEqualByComparingTo("-0.126");
        assertThat(ledger.getLedger(FACTORY, stamp.toLocalDate(), today, MATERIAL).get(0).getOutboundProductionQty())
                .isEqualByComparingTo("0");
    }

    @Test
    void laterSettlementDoesNotRewritePriorMonthOrRepeatItsSnapshotDeduction() {
        LocalDate first = transferDay.withDayOfMonth(1).plusMonths(2);
        LocalDate previous = first.minusDays(1);
        Long owner = material.getCreatedBy();
        var stock = batch("EARLY-REPORT", SOURCE, previous.minusDays(1), "10", "6", owner);
        var settlement = formalSettlement(first.atTime(10, 0));
        var stamp = previous.atTime(9, 0);
        consumption(stock, "5", "RAW_MATERIAL", stamp, stamp, owner)
                .setProductionPlanId(settlement.getProductionPlanId());
        formalLine(settlement, stock, "2");
        formalLine(settlement, stock, "4");
        em.flush();
        var history = ledger.getLedger(FACTORY, previous, previous, MATERIAL).get(0);
        assertThat(history.getOutboundProductionQty()).isEqualByComparingTo("5");
        assertThat(history.getClosingQty()).isEqualByComparingTo(physicalBalance(null).add(BigDecimal.ONE));
        var period = AccountingPeriod.builder().factoryId(FACTORY).year(previous.getYear())
                .month(previous.getMonthValue()).status(AccountingPeriod.Status.CLOSED).build();
        em.persist(period);
        em.persist(InventoryLedgerSnapshot.builder().factoryId(FACTORY).accountingPeriodId(period.getId())
                .materialTypeId(MATERIAL).unit("kg").closingQty(history.getClosingQty()).build());
        em.flush();
        var next = ledger.getLedger(FACTORY, first, first, MATERIAL).get(0);
        assertThat(next.getOpeningQty()).isEqualByComparingTo(history.getClosingQty());
        assertThat(next.getOutboundProductionQty()).isEqualByComparingTo("1");
        assertThat(next.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
    }

    @Test
    void laterDirectReportKeepsTheFractionNotCoveredByItsPlan() {
        LocalDate day = transferDay.plusDays(2);
        Long owner = material.getCreatedBy();
        var stock = batch("PARTIAL", SOURCE, day.minusDays(1), "10", "5.81", owner);
        var stamp = day.atTime(10, 0);
        var settlement = formalSettlement(stamp);
        formalLine(settlement, stock, "5");
        consumption(stock, "5.81", "PACKAGING", stamp, stamp.plusDays(1), owner)
                .setProductionPlanId(settlement.getProductionPlanId());
        em.flush();
        var late = ledger.getWarehouseLedger(FACTORY, day.plusDays(1), day.plusDays(1), MATERIAL, SOURCE).get(0);
        assertThat(late.getOutboundProductionQty()).isEqualByComparingTo("0.81");
        assertThat(late.getClosingQty()).isEqualByComparingTo(physicalBalance(SOURCE));
    }

    @Test
    void lateProcessReportUsesOnlyRemainingCoverageAcrossPostingDays() {
        LocalDate day = transferDay.plusDays(2);
        Long owner = material.getCreatedBy();
        var stock = batch("SHARED", SOURCE, day.minusDays(1), "10", "6", owner);
        var stamp = day.atTime(10, 0);
        var settlement = formalSettlement(stamp);
        formalLine(settlement, stock, "2");
        formalLine(settlement, stock, "3");
        consumption(stock, "2", "PACKAGING", stamp, stamp, owner)
                .setProductionPlanId(settlement.getProductionPlanId());
        var production = ProductionBatch.builder().factoryId(FACTORY).batchNumber("LATE-PRODUCTION")
                .productTypeId("SKU-A").productionPlanId(settlement.getProductionPlanId()).quantity(BigDecimal.TEN)
                .unit("kg").status(ProductionBatchStatus.IN_PROGRESS).build();
        em.persist(production);
        var row = new ProcessSheetRow();
        row.setFactoryId(FACTORY);
        row.setPlanId(settlement.getProductionPlanId());
        row.setProcessCode("raw");
        row.setClientRowId("late-row");
        row.setBatchId(production.getId());
        row.setRowPayload("{}");
        em.persist(row);
        consumption(stock, "3", "PACKAGING", stamp, stamp.plusDays(1), owner)
                .setProductionBatchId(production.getId());
        consumption(stock, "1", "PACKAGING", stamp, stamp.plusDays(2), owner)
                .setProductionPlanId(settlement.getProductionPlanId());
        em.flush();
        var first = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(first.getOutboundProductionQty()).isEqualByComparingTo("5");
        var late = ledger.getLedger(FACTORY, day.plusDays(1), day.plusDays(1), MATERIAL).get(0);
        assertThat(late.getOpeningQty()).isEqualByComparingTo(first.getClosingQty());
        assertThat(late.getOutboundProductionQty()).isZero();
        var last = ledger.getLedger(FACTORY, day.plusDays(2), day.plusDays(2), MATERIAL).get(0);
        assertThat(last.getOutboundProductionQty()).isEqualByComparingTo("1");
        assertThat(last.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
    }

    @ParameterizedTest
    @CsvSource({"REPORT,5,1", "FORMAL,6,0", "TIE,0,8", "SWAP,0,11", "AMBIGUOUS,6,5"})
    void reversalPreservesBothPostingPeriodsAndRestoresOnlyInThird(String order, String firstQty, String secondQty) {
        boolean reportFirst = order.equals("REPORT");
        boolean swap = order.equals("SWAP");
        boolean tie = order.equals("TIE") || swap;
        var third = today.withDayOfMonth(1);
        var first = third.minusMonths(2);
        var second = third.minusMonths(1);
        var stock = batch("REV-RAW", SOURCE, first.minusDays(1), "20",
                order.equals("TIE") ? "8" : order.equals("AMBIGUOUS") ? "11" : "6", material.getCreatedBy());
        var reported = swap ? batch("ORIGINAL", SOURCE, first.minusDays(1), "10", "5", material.getCreatedBy()) : stock;
        var settlement = formalSettlement((reportFirst || tie ? second : first).atTime(10, 0));
        formalLine(settlement, stock, "2");
        formalLine(settlement, stock, "4");
        var stamp = tie ? settlement.getSettledAt() : (reportFirst ? first : second).atTime(9, 0);
        var production = ProductionBatch.builder().factoryId(FACTORY).batchNumber("REV-PRODUCTION")
                .productTypeId("SKU-A").productionPlanId(settlement.getProductionPlanId()).quantity(BigDecimal.TEN)
                .unit("kg").status(ProductionBatchStatus.IN_PROGRESS).build();
        em.persist(production);
        processRow(production.getId(), settlement.getProductionPlanId());
        if (order.equals("AMBIGUOUS")) processRow(production.getId(), "OTHER-PLAN");
        for (String qty : List.of("2", order.equals("TIE") ? "6" : "3")) {
            var report = consumption(reported, qty, "PACKAGING", stamp, stamp, material.getCreatedBy());
            report.setProductionBatchId(production.getId());
            if (reportFirst) report.setProductionPlanId(settlement.getProductionPlanId());
        }
        em.flush();
        var before1 = ledger.getLedger(FACTORY, first, second.minusDays(1), MATERIAL).get(0);
        var before2 = ledger.getLedger(FACTORY, second, third.minusDays(1), MATERIAL).get(0);
        assertThat(before1.getOutboundProductionQty()).isEqualByComparingTo(firstQty);
        assertThat(before2.getOutboundProductionQty()).isEqualByComparingTo(secondQty);
        var log = com.cretas.aims.entity.ReportReversalLog.builder().factoryId(FACTORY)
                .planId(settlement.getProductionPlanId()).batchId(production.getId())
                .submittedBy(material.getCreatedBy()).reason("ledger contract")
                .status(com.cretas.aims.entity.ReportReversalLog.ReversalStatus.PENDING).build();
        em.persist(log);
        em.flush();
        reportReversal.executeReversal(log.getId(), FACTORY);
        assertThat(log.getStatus()).isEqualTo(com.cretas.aims.entity.ReportReversalLog.ReversalStatus.DONE);
        em.flush();
        em.clear();
        assertThat(jdbc.queryForList("""
                SELECT net_posted_qty FROM material_settlement_reversals
                WHERE factory_id = ? AND production_plan_id = ? AND settlement_id = ? AND detail_id IS NOT NULL ORDER BY detail_id
                """, BigDecimal.class, FACTORY, settlement.getProductionPlanId(), settlement.getId()))
                .usingElementComparator(BigDecimal::compareTo)
                .containsExactly(new BigDecimal(reportFirst ? "0" : "2"), new BigDecimal(reportFirst ? "1" : "4"));
        var after1 = ledger.getLedger(FACTORY, first, second.minusDays(1), MATERIAL).get(0);
        var after2 = ledger.getLedger(FACTORY, second, third.minusDays(1), MATERIAL).get(0);
        assertThat(after1.getOutboundProductionQty()).isEqualByComparingTo(firstQty);
        assertThat(after2.getOutboundProductionQty()).isEqualByComparingTo(secondQty);
        assertThat(after1.getOpeningQty()).isEqualByComparingTo(before1.getOpeningQty());
        assertThat(after1.getClosingQty()).isEqualByComparingTo(before1.getClosingQty());
        assertThat(after2.getOpeningQty()).isEqualByComparingTo(before2.getOpeningQty());
        assertThat(after2.getClosingQty()).isEqualByComparingTo(before2.getClosingQty());
        var reversal = ledger.getLedger(FACTORY, third, today, MATERIAL).get(0);
        assertThat(reversal.getOpeningQty()).isEqualByComparingTo(before2.getClosingQty());
        assertThat(reversal.getOutboundProductionQty()).isEqualByComparingTo("-6");
        assertThat(reversal.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
        var next = new ProductionSettlement();
        next.setId("RESETTLED");
        next.setFactoryId(FACTORY);
        next.setProductionPlanId(settlement.getProductionPlanId());
        next.setPlanNumber("FORMAL-PLAN");
        next.setIdempotencyKey("RESETTLED");
        next.setPlannedQuantity(BigDecimal.TEN);
        next.setPlanStatusAfter(ProductionPlanStatus.COMPLETED);
        next.setSettledAt(LocalDateTime.now());
        em.persist(next);
        var current = em.find(MaterialBatch.class, stock.getId());
        current.setUsedQuantity(current.getUsedQuantity().add(new BigDecimal("6")));
        formalLine(next, current, "6");
        em.flush();
        var resettled = ledger.getLedger(FACTORY, third, today, MATERIAL).get(0);
        assertThat(resettled.getOutboundProductionQty()).isZero();
        assertThat(resettled.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
        jdbc.update("UPDATE material_settlement_reversals SET detail_id = -detail_id WHERE factory_id = ?", FACTORY);
        var mismatched = ledger.getLedger(FACTORY, first, today, MATERIAL).get(0);
        assertThat(mismatched.getUnknownReason()).isEqualTo("INVALID_SETTLEMENT_REVERSAL");
        assertThat(mismatched.getClosingQty()).isNull();
    }

    @Test
    void migrationLeavesLegacyRowsUnlinkedAndLedgerMarksMaterialUnknown() {
        em.flush();
        jdbc.execute("ALTER TABLE material_settlement_reversals DROP COLUMN production_plan_id, DROP COLUMN settlement_id,"
                + " DROP COLUMN detail_id, DROP COLUMN net_posted_qty, DROP COLUMN consumption_id, DROP COLUMN covered_qty, DROP COLUMN interim");
        jdbc.update("""
                INSERT INTO material_settlement_reversals
                    (id,factory_id,material_type_id,batch_id,posted_at,reversed_at,posted_qty,restored_qty)
                VALUES ('legacy',?,?, 'LEDGER-A',now(),now(),1,1)
                """, FACTORY, MATERIAL);
        new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource("db/flyway/V20261213_675__settlement_reversal_ledger_links.sql"))
                .execute(jdbc.getDataSource());
        assertThat(jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_process_sheet_rows_factory_batch'",
                String.class)).contains("(factory_id, batch_id)");
        var legacy = ledger.getLedger(FACTORY, today, today, MATERIAL).get(0);
        assertThat(legacy.isQuantityUnknown()).isTrue();
        assertThat(legacy.getUnknownReason()).isEqualTo("INVALID_SETTLEMENT_REVERSAL");
        assertThat(legacy.getClosingQty()).isNull();
    }

    @Test
    void ambiguousProcessPlanDoesNotDeductCoverageAndSameStampReportsUseIdOrder() {
        var day = transferDay.plusDays(2);
        var stamp = day.atTime(10, 0);
        var stock = batch("TIE", SOURCE, day.minusDays(1), "10", "7", material.getCreatedBy());
        var settlement = formalSettlement(stamp);
        formalLine(settlement, stock, "3");
        var production = ProductionBatch.builder().factoryId(FACTORY).batchNumber("TIE-PRODUCTION")
                .productTypeId("SKU-A").productionPlanId(settlement.getProductionPlanId()).quantity(BigDecimal.TEN)
                .unit("kg").status(ProductionBatchStatus.IN_PROGRESS).build();
        em.persist(production);
        processRow(production.getId(), settlement.getProductionPlanId());
        processRow(production.getId(), "OTHER-PLAN");
        consumption(stock, "2", "PACKAGING", stamp, stamp, material.getCreatedBy())
                .setProductionBatchId(production.getId());
        var ids = new java.util.ArrayList<Integer>();
        for (String qty : List.of("2", "3")) {
            var report = consumption(stock, qty, "PACKAGING", stamp, stamp, material.getCreatedBy());
            report.setProductionPlanId(settlement.getProductionPlanId());
            ids.add(report.getId());
        }
        em.flush();
        var coverage = InventoryLedgerServiceImpl.capturePostings(em, FACTORY, settlement.getId(),
                production.getId(), LocalDateTime.now()).reports();
        assertThat(coverage).hasSize(3);
        assertThat(coverage.get(ids.get(0)).getCoveredQty()).isEqualByComparingTo("2");
        assertThat(coverage.get(ids.get(1)).getCoveredQty()).isEqualByComparingTo("1");
        var line = ledger.getLedger(FACTORY, day, day, MATERIAL).get(0);
        assertThat(line.getOutboundProductionQty()).isEqualByComparingTo("7");
        assertThat(line.getClosingQty()).isEqualByComparingTo(physicalBalance(null));
    }

    private ProcessSheetRow processRow(Long batchId, String planId) {
        var row = new ProcessSheetRow();
        row.setFactoryId(FACTORY);
        row.setPlanId(planId);
        row.setProcessCode("raw");
        row.setClientRowId("row-" + planId);
        row.setBatchId(batchId);
        row.setRowPayload("{}");
        em.persist(row);
        return row;
    }

    private ProductionSettlement formalSettlement(LocalDateTime postedAt) {
        Long owner = material.getCreatedBy();
        var plan = new ProductionPlan();
        plan.setId("FORMAL-PLAN");
        plan.setFactoryId(FACTORY);
        plan.setPlanNumber("FORMAL-PLAN");
        plan.setProductTypeId("SKU-A");
        plan.setPlannedQuantity(BigDecimal.TEN);
        plan.setPlannedUnit("kg");
        plan.setCreatedBy(owner);
        em.persist(plan);
        var settlement = new ProductionSettlement();
        settlement.setId("FORMAL-SETTLEMENT");
        settlement.setFactoryId(FACTORY);
        settlement.setProductionPlanId(plan.getId());
        settlement.setPlanNumber("FORMAL-PLAN");
        settlement.setIdempotencyKey("FORMAL-SETTLEMENT");
        settlement.setPlannedQuantity(BigDecimal.TEN);
        settlement.setPlanStatusAfter(ProductionPlanStatus.COMPLETED);
        settlement.setSettledAt(postedAt);
        em.persist(settlement);
        return settlement;
    }

    private void formalLine(ProductionSettlement settlement, MaterialBatch actualBatch, String quantity) {
        var line = new ProductionSettlementConsumption();
        line.setSettlementId(settlement.getId());
        line.setFactoryId(FACTORY);
        line.setProductionPlanId(settlement.getProductionPlanId());
        line.setSourceType("RAW_MATERIAL");
        line.setMaterialBatchId(actualBatch.getId());
        line.setQuantity(new BigDecimal(quantity));
        em.persist(line);
    }

    private BigDecimal physicalBalance(String warehouseId) {
        return jdbc.queryForObject("""
                SELECT SUM(receipt_quantity - used_quantity) FROM material_batches
                WHERE factory_id = ? AND material_type_id = ? AND deleted_at IS NULL
                  AND (CAST(? AS varchar) IS NULL OR warehouse_id = ?)
                """, BigDecimal.class, FACTORY, MATERIAL, warehouseId, warehouseId);
    }

    private MaterialConsumption consumption(MaterialBatch batch, String quantity, String source,
                                             LocalDateTime reportedAt, LocalDateTime postedAt, Long owner) {
        var row = new MaterialConsumption();
        row.setFactoryId(FACTORY);
        row.setBatchId(batch.getId());
        row.setMaterialTypeId(MATERIAL);
        row.setSourceType(source);
        row.setQuantity(new BigDecimal(quantity));
        row.setUnitPrice(BigDecimal.ZERO);
        row.setTotalCost(BigDecimal.ZERO);
        row.setRecordedBy(owner);
        row.setConsumptionTime(reportedAt);
        row.setConsumedAt(reportedAt);
        row.setInterimSettledAt(postedAt);
        em.persist(row);
        return row;
    }

    private void adjustment(MaterialBatch batch, LocalDate day, Long owner, String before, String delta,
                            String after, String type) {
        var row = new MaterialBatchAdjustment();
        row.setId(batch.getId() + "-" + type);
        row.setMaterialBatchId(batch.getId());
        row.setAdjustmentType(type);
        row.setQuantityBefore(new BigDecimal(before));
        row.setAdjustmentQuantity(new BigDecimal(delta));
        row.setQuantityAfter(new BigDecimal(after));
        row.setReason("台账精度回归");
        row.setAdjustmentTime(day.atTime(10, 0));
        row.setAdjustedBy(owner);
        em.persist(row);
    }

    private void sample(MaterialBatch batch, LocalDateTime time, String quantity, Long reversalOf, Long owner) {
        BigDecimal change = new BigDecimal(quantity);
        BigDecimal current = batch.getReceiptQuantity().subtract(batch.getUsedQuantity());
        BigDecimal before = reversalOf == null ? current : current.subtract(change);
        em.persist(QcSampleStockMovement.builder()
                .factoryId(FACTORY).materialTypeId(MATERIAL).stockId(batch.getId())
                .stockType(QcSampleConsumption.StockType.MATERIAL_BATCH)
                .consumptionId(650669L).movementType(reversalOf == null
                        ? QcSampleStockMovement.CONSUMPTION : QcSampleStockMovement.REVERSAL)
                .quantity(change).unit("kg").balanceBefore(before).balanceAfter(before.add(change))
                .reversalOfId(reversalOf).operatorId(owner).occurredAt(time).build());
    }

    private InventoryLedgerLineDTO line(String warehouseId) {
        return controller.getLedger(FACTORY, transferDay, today, MATERIAL, warehouseId)
                .getBody().getData().getLines().get(0);
    }

    private void warehouse(String id, String factory) {
        var warehouse = new FactoryWarehouse();
        warehouse.setId(id);
        warehouse.setFactoryId(factory);
        warehouse.setName(id);
        warehouse.setCode(id);
        warehouse.setType(FactoryWarehouse.WarehouseType.RAW);
        em.persist(warehouse);
    }

    private MaterialBatch batch(String id, String warehouse, LocalDate date, String receipt, String used, Long owner) {
        var batch = newBatch(id, warehouse, date, receipt, used, owner);
        em.persist(batch);
        return batch;
    }

    private MaterialBatch newBatch(String id, String warehouse, LocalDate date, String receipt, String used, Long owner) {
        var batch = new MaterialBatch();
        batch.setId(id);
        batch.setBatchNumber(id);
        batch.setFactoryId(FACTORY);
        batch.setMaterialTypeId(MATERIAL);
        batch.setSupplierId("SUP-F006");
        batch.setCreatedBy(owner);
        batch.setWarehouseId(warehouse);
        batch.setReceiptDate(date);
        batch.setReceiptQuantity(new BigDecimal(receipt));
        batch.setUsedQuantity(new BigDecimal(used));
        batch.setQuantityUnit("kg");
        batch.setStatus(MaterialBatchStatus.AVAILABLE);
        return batch;
    }
}
