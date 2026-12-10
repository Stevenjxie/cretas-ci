package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.controller.inventory.InventoryLedgerController;
import com.cretas.aims.dto.inventory.InventoryLedgerLineDTO;
import com.cretas.aims.entity.*;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.canvas.ThresholdCategory;
import com.cretas.aims.entity.canvas.ThresholdValueType;
import com.cretas.aims.entity.enums.*;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.inventory.WarehouseTransferMovement;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.canvas.impl.ThresholdResolverServiceImpl;
import com.cretas.aims.testutil.FactoryCatalogJpaFixtures;
import jakarta.persistence.EntityManager;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories("com.cretas.aims.repository")
@Import({InventoryLedgerServiceImpl.class, WarehouseLedgerStockPolicy.class, ThresholdResolverServiceImpl.class})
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
    @Autowired InventoryLedgerServiceImpl ledger;
    @Autowired ThresholdResolverService thresholds;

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
            assertThat(workbook.getSheetAt(0).getRow(0).getLastCellNum()).isEqualTo((short) 12);
        }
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
        em.persist(batch);
        return batch;
    }
}
