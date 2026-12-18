package com.cretas.aims.integration;

import com.cretas.aims.dto.ProductProcessWorkflowDTO;
import com.cretas.aims.dto.inventory.CreateDeliveryRequest;
import com.cretas.aims.dto.inventory.CreateDeliveryShipmentRequest;
import com.cretas.aims.dto.processentry.ProcessSheetRowRequest;
import com.cretas.aims.dto.production.ProductionSettlementRequest;
import com.cretas.aims.dto.production.ProductionWarehouseReceiptRequest;
import com.cretas.aims.dto.sales.BatchAllocationDTO;
import com.cretas.aims.dto.supplyimpact.SupplyImpactBoxExposure;
import com.cretas.aims.dto.supplyimpact.SupplyImpactDTO;
import com.cretas.aims.dto.traceability.TraceabilityDTO;
import com.cretas.aims.dto.workflow.WorkflowClerkSheetConfigDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.bom.BomRecipe;
import com.cretas.aims.entity.bom.BomRecipeItem;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.product.ProductPackagingSpec;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.mapper.ProductionPlanMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.bom.BomRecipeRepository;
import com.cretas.aims.repository.bom.BomRecipeItemRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryItemRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.repository.product.ProductPackagingSpecRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.ProductionPlanService;
import com.cretas.aims.service.SchedulingService;
import com.cretas.aims.service.TraceabilityService;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import com.cretas.aims.service.bom.BomWorkflowRevisionService;
import com.cretas.aims.service.factory.WarehouseResolver;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.finance.ReturnedCostSynchronizationService;
import com.cretas.aims.service.impl.ProductionPlanServiceImpl;
import com.cretas.aims.service.impl.TraceabilityServiceImpl;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.inventory.SalesOrderSuppliedMaterialRequirementService;
import com.cretas.aims.service.inventory.SalesService;
import com.cretas.aims.service.inventory.impl.FinishedGoodsFeedServiceImpl;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.lineage.FinishedBatchProductionAligner;
import com.cretas.aims.service.lineage.LineageEdgeOutbox;
import com.cretas.aims.service.lineage.LineageEdgeRecorder;
import com.cretas.aims.service.lineage.LineageEdgeWriter;
import com.cretas.aims.service.lineage.LineageGraphAssembler;
import com.cretas.aims.service.orchestration.InventoryMatchingService;
import com.cretas.aims.service.processentry.IntermediateOwnershipGuard;
import com.cretas.aims.service.processentry.ProcessSheetService;
import com.cretas.aims.service.processentry.impl.ClerkProcessEntryServiceImpl;
import com.cretas.aims.service.processentry.impl.ProcessSheetServiceImpl;
import com.cretas.aims.service.processentry.impl.ProductionStockAllocationServiceImpl;
import com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope;
import com.cretas.aims.service.product.impl.ProductPackagingSpecServiceImpl;
import com.cretas.aims.service.production.CustomerSuppliedSettlementCoverageGuard;
import com.cretas.aims.service.production.SecondaryPlanFeedService;
import com.cretas.aims.service.production.SettlementSemiStockingService;
import com.cretas.aims.service.quality.FinishedGoodsRecallGuard;
import com.cretas.aims.service.sales.OperationalQuoteOrderGuard;
import com.cretas.aims.service.sales.SalesDeliveryBatchAllocationService;
import com.cretas.aims.service.sales.impl.SalesDeliveryBatchAllocationServiceImpl;
import com.cretas.aims.service.supplyimpact.SupplyImpactBoxExposureService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import com.cretas.aims.service.wip.ProductFamilyResolver;
import com.cretas.aims.service.wip.impl.WipInventoryServiceImpl;
import com.cretas.aims.service.workflow.PinnedWorkflowGraph;
import com.cretas.aims.service.workflow.WorkflowClerkSheetService;
import com.cretas.aims.utils.ExcelUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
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
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 正式报工、结单、仓库实收、发货确认和召回影响面使用真实服务入口。
 * PostgreSQL 保存快照、实际扣减边，并用生产迁移中的触发器维护血缘闭包。
 */
@SpringBootTest(classes = SupplyImpactWorkflowBoxPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "logging.level.org.hibernate.tool.schema.internal.ExceptionHandlerLoggedImpl=ERROR",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "spring.datasource.hikari.maximum-pool-size=6"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SupplyImpactWorkflowBoxPostgresContractTest {

    private static final String SCHEMA = "box_impact_" + UUID.randomUUID().toString().replace("-", "");
    private static final String TERMINAL_NODE = "output-fg";
    private static final String RAW_NODE = "raw-input";
    private static final String INPUT_PORT = "input-port";
    private static final String INPUT_EDGE = "raw-to-pack";
    private static final String PACK_NODE = "pack-node";
    private static final String OUTPUT_PORT = "output-port";
    private static final String REVISION_HASH = "test-workflow";
    private static final BigDecimal TEN = BigDecimal.TEN;
    private static final BigDecimal FIVE = new BigDecimal("5");
    private static final BigDecimal GRAMS_PER_BOX = new BigDecimal("100");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({ProductionPlanServiceImpl.class, ProcessSheetServiceImpl.class, ClerkProcessEntryServiceImpl.class,
            WipInventoryServiceImpl.class, FinishedGoodsFeedServiceImpl.class, FinishedGoodsRecallGuard.class, WarehouseResolver.class,
            UnitContractServiceImpl.class, ProductPackagingSpecServiceImpl.class, SalesServiceImpl.class, com.cretas.aims.service.production.PendingProductionCost.class,
            FgReservationLedgerService.class, SalesDeliveryBatchAllocationServiceImpl.class,
            ProductionStockAllocationServiceImpl.class,
            CustomerSuppliedSettlementCoverageGuard.class, SecondaryPlanFeedService.class,
            SettlementSemiStockingService.class,
            LineageEdgeRecorder.class, LineageEdgeWriter.class, LineageEdgeOutbox.class,
            FinishedBatchProductionAligner.class, LineageGraphAssembler.class, TraceabilityServiceImpl.class,
            SupplyImpactBoxExposureService.class, InventoryMatchingService.class,
            com.cretas.aims.service.inventory.FinishedGoodsInboundLedgerService.class})
    static class Runtime { }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws SQLException {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> testDatabaseUrl() + "?currentSchema=" + SCHEMA);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @AfterAll
    static void dropSchema() throws SQLException {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    private static void schemaSql(String sql) throws SQLException {
        try (var connection = DriverManager.getConnection(testDatabaseUrl(), System.getenv("CRETAS_WORKFLOW_PG_USER"),
                System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String testDatabaseUrl() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    @MockBean com.cretas.aims.service.production.CompletionInspectionGuard completionInspectionGuard;
    @MockBean ProductionPlanMapper planMapper;
    @MockBean SchedulingService schedulingService;
    @MockBean ExcelUtil excelUtil;
    @MockBean InventoryLowStockEventPublisher lowStockEvents;
    @MockBean ProductFamilyResolver familyResolver;
    @MockBean IntermediateOwnershipGuard ownershipGuard;
    @MockBean ProcessSecretLlmCostScope processSecretLlmCostScope;
    @MockBean PermissionService permissionService;
    @MockBean BomWorkflowRevisionService bomWorkflowRevisionService;
    @MockBean WorkflowClerkSheetService workflowClerkSheetService;
    @MockBean ArApService arApService;
    @MockBean ProductionCostConsistency productionCostConsistency;
    @MockBean ReturnedCostSynchronizationService returnedCostSynchronizationService;
    @MockBean WarehouseLocationCatalog locationCatalog;
    @MockBean SalesOrderSuppliedMaterialRequirementService suppliedMaterialRequirementService;
    @MockBean OperationalQuoteOrderGuard operationalQuoteOrderGuard;

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired FactoryRepository factories;
    @Autowired UserRepository users;
    @Autowired FactoryWarehouseRepository warehouses;
    @Autowired ProductTypeRepository products;
    @Autowired RawMaterialTypeRepository materials;
    @Autowired MaterialBatchRepository materialBatches;
    @Autowired ProductPackagingSpecRepository packaging;
    @Autowired ProductionPlanRepository plans;
    @Autowired BomRecipeRepository recipes;
    @Autowired BomRecipeItemRepository recipeItems;
    @Autowired CustomerRepository customers;
    @Autowired FinishedGoodsBatchRepository goods;
    @Autowired SalesDeliveryRecordRepository deliveries;
    @Autowired SalesDeliveryItemRepository deliveryItems;
    @Autowired SalesOrderRepository orders;
    @Autowired SalesOrderItemRepository orderItems;
    @Autowired ProcessSheetService reports;
    @Autowired ProductionPlanService production;
    @Autowired SalesService sales;
    @Autowired SalesDeliveryBatchAllocationService allocations;
    @Autowired InventoryMatchingService inventoryMatching;
    @Autowired TraceabilityService traceability;

    @BeforeAll
    void installLineageSchema() throws Exception {
        assertThat(jdbc.queryForObject("select version()", String.class)).startsWith("PostgreSQL ");
        jdbc.execute("DROP TABLE IF EXISTS batch_lineage_closure CASCADE");
        jdbc.execute("DROP TABLE IF EXISTS batch_lineage_edges CASCADE");
        for (String name : List.of("V20260821_02__batch_lineage_schema.sql",
                "V20261101_43__batch_lineage_edges_refkey_unique.sql")) {
            var migration = new ClassPathResource("db/flyway/" + name);
            try (var stream = migration.getInputStream()) {
                jdbc.execute(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void reportedTenRetailBoxesLeaveOneCaseInStockAndOneShipped() {
        Shipment f = receiveAndShip();
        FinishedGoodsBatch received = goods.findById(f.finishedId()).orElseThrow();
        var productionImpact = impact(f, "PRODUCTION_BATCH", f.productionId().toString());
        var materialImpact = impact(f, "MATERIAL_BATCH", f.materialBatchId());
        var finishedImpact = impact(f, "FINISHED_BATCH", f.finishedId());

        assertSoftly(soft -> {
            soft.assertThat(received.getPackagingFactor()).as("receipt froze the case factor").isEqualByComparingTo("5");
            soft.assertThat(received.getPackagingUnit()).isEqualTo("箱");
            soft.assertThat(received.getPackagingBaseUnit()).isEqualTo("盒");
            soft.assertThat(productionImpact.getStock().getTotalBoxQuantity()).as("stock total").isEqualTo("1");
            soft.assertThat(productionImpact.getStock().isComplete()).isTrue();
            soft.assertThat(productionImpact.getShipped().getTotalBoxQuantity()).as("shipment total").isEqualTo("1");
            soft.assertThat(productionImpact.getShipped().isComplete()).isTrue();
            soft.assertThat(productionImpact.getGaps()).isEmpty();
            soft.assertThat(materialImpact.getStock().getTotalBoxQuantity()).as("material root stock total").isEqualTo("1");
            soft.assertThat(materialImpact.getShipped().getTotalBoxQuantity()).as("material root shipment total").isEqualTo("1");
            soft.assertThat(finishedImpact.getStock().getTotalBoxQuantity()).as("finished root stock total").isEqualTo("1");
            soft.assertThat(finishedImpact.getShipped().getTotalBoxQuantity()).as("finished root shipment total").isEqualTo("1");
            soft.assertThat(finishedImpact.getGaps()).isEmpty();
        });
    }

    @Test
    void legacyStockWithoutSnapshotStaysUnknownButBaseUnitShipmentUsesItsOwnSnapshot() {
        Shipment f = receiveAndShip();
        assertThat(jdbc.update("update finished_goods_batches set packaging_spec_id = null, packaging_spec_name = null,"
                + " packaging_unit = null, packaging_base_unit = null, packaging_factor = null where id = ?",
                f.finishedId())).isEqualTo(1);

        var exposure = impact(f, "PRODUCTION_BATCH", f.productionId().toString());
        assertThat(exposure.getStock().isComplete()).as("legacy stock completeness").isFalse();
        assertThat(exposure.getStock().getTotalBoxQuantity()).isNull();
        assertThat(exposure.getStockSources()).singleElement()
                .satisfies(source -> assertThat(source.getGaps()).containsExactly("BOX_PACKAGING_SNAPSHOT_UNKNOWN"));
        assertThat(exposure.getShipped().isComplete()).as("base-unit shipment completeness").isTrue();
        assertThat(exposure.getShipped().getTotalBoxQuantity()).as("base-unit shipment total").isEqualTo("1");

        assertThat(jdbc.update("update sales_delivery_items set packaging_factor = null where id = ?",
                f.lineId())).isEqualTo(1);
        exposure = impact(f, "PRODUCTION_BATCH", f.productionId().toString());
        assertThat(exposure.getShipped().isComplete()).as("shipment without its own snapshot").isFalse();
        assertThat(exposure.getShipped().getTotalBoxQuantity()).isNull();
        assertThat(exposure.getShipmentSources()).singleElement()
                .satisfies(source -> assertThat(source.getGaps()).containsExactly("BOX_PACKAGING_SNAPSHOT_UNKNOWN"));
    }

    @Test
    void incompatibleDeductionUnitKeepsShipmentUnknown() {
        Shipment f = receiveAndShip();
        assertThat(jdbc.update("update batch_lineage_edges set unit = '袋' where factory_id = ?"
                + " and source_id = ? and target_id = ? and edge_type = 'FINISHED_TO_SHIPMENT'",
                f.factoryId(), f.finishedId(), f.deliveryId())).isEqualTo(1);

        var exposure = impact(f, "FINISHED_BATCH", f.finishedId());
        assertThat(exposure.getStock().getTotalBoxQuantity()).isEqualTo("1");
        assertThat(exposure.getShipped().isComplete()).isFalse();
        assertThat(exposure.getShipped().getTotalBoxQuantity()).isNull();
        assertThat(exposure.getShipmentSources()).singleElement().satisfies(source -> {
            assertThat(source.getBoxQuantity()).as("incompatible deduction source box quantity").isNull();
            assertThat(source.getGaps()).containsExactly("BOX_UNIT_CONVERSION_UNKNOWN");
        });
        assertThat(exposure.getGaps()).extracting(SupplyImpactDTO.Gap::getCode)
                .contains("SHIPMENT_DEDUCTION_INCOMPLETE");
    }

    @Test
    void sameNumberInAnotherFactoryDoesNotAuthorizeOrContaminateTheFinishedRoot() {
        Shipment f = receiveAndShip();
        Setup foreign = setup();
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setFactoryId(foreign.factoryId());
        batch.setBatchNumber(f.batchNumber());
        batch.setProductTypeId(foreign.productId());
        batch.setProducedQuantity(new BigDecimal("60"));
        batch.setUnit("盒");
        batch.setWarehouseId(foreign.warehouseId());
        batch.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        batch.setPackagingUnit("箱");
        batch.setPackagingBaseUnit("盒");
        batch.setPackagingFactor(new BigDecimal("3"));
        String foreignId = goods.saveAndFlush(batch).getId();
        assertThat(foreignId).isNotEqualTo(f.finishedId());

        assertThat(impact(f, "FINISHED_BATCH", f.finishedId()).getStockSources())
                .singleElement().satisfies(source -> {
                    assertThat(source.getFinishedGoodsBatchId()).isEqualTo(f.finishedId());
                    assertThat(source.getBoxQuantity()).isEqualTo("1");
                });
        assertThat(traceability.getImpact(foreign.factoryId(), "FINISHED_BATCH", foreignId, 0)
                .getBoxExposure().getStock().getTotalBoxQuantity()).isEqualTo("20");
        assertThatThrownBy(() -> traceability.getImpact(f.factoryId(), "FINISHED_BATCH", foreignId, 0))
                .as("foreign root must be rejected")
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
        assertThatThrownBy(() -> traceability.getImpact(foreign.factoryId(), "FINISHED_BATCH", f.finishedId(), 0))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getCode()).isEqualTo(404));
    }

    private SupplyImpactBoxExposure impact(Shipment f, String type, String id) {
        TraceabilityDTO.ImpactResponse impact = traceability.getImpact(f.factoryId(), type, id, 0);
        assertThat(impact.getShipments()).extracting(TraceabilityDTO.LineageNode::getNodeId)
                .containsExactly(f.deliveryId());
        assertThat(impact.getFinishedBatchCount()).isEqualTo("FINISHED_BATCH".equals(type) ? 0 : 1);
        return impact.getBoxExposure();
    }

    @Test
    void incompatibleDefaultIsNotFrozenAndLaterReceiptDoesNotRetrofitTheBatch() {
        Setup setup = singleCaseSetup();
        assertThat(jdbc.update("update product_packaging_specs set base_unit = '袋' where id = ?",
                setup.packagingId())).isEqualTo(1);
        String batchNumber = reportAndSettle(setup);
        FinishedGoodsBatch first = receive(setup, batchNumber, FIVE, "first");
        assertThat(first.getProducedQuantity()).isEqualByComparingTo("5");
        assertThat(first.getPackagingFactor()).as("incompatible receipt snapshot").isNull();

        assertThat(jdbc.update("update product_packaging_specs set base_unit = '盒', conversion_factor = 9 where id = ?",
                setup.packagingId())).isEqualTo(1);
        FinishedGoodsBatch second = receive(setup, batchNumber, FIVE, "second");
        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(second.getProducedQuantity()).isEqualByComparingTo(TEN);
        assertThat(second.getPackagingFactor()).as("historical receipt snapshot").isNull();
    }

    @Test
    void alternateCaseSpecAutoAllocatesAndShipsWithoutConfirmation() {
        Setup setup = setup();
        String factoryId = setup.factoryId();
        String batchNumber = reportAndSettle(setup);
        FinishedGoodsBatch batch = receive(setup, batchNumber, TEN, "alternate");
        ProductPackagingSpec alternate = packaging.findById(setup.alternatePackagingId()).orElseThrow();
        Delivery draft = delivery(setup, alternate);
        assertThat(allocations.listByDeliveryItem(factoryId, draft.lineId().toString())).isEmpty();
        assertThat(sales.shipDelivery(factoryId, draft.id(), setup.operatorId()).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);
        assertThat(allocations.listByDeliveryItem(factoryId, draft.lineId().toString())).hasSize(1);
        assertThat(batch.getPackagingFactor()).as("multiple enabled case specs").isNull();
        assertThat(goods.findById(batch.getId()).orElseThrow().getShippedQuantity()).isEqualByComparingTo("8");
        assertThat(jdbc.queryForObject("select count(*) from sales_packaging_conversion_confirmations"
                + " where factory_id = ? and delivery_item_id = ?", Long.class,
                factoryId, draft.lineId().toString())).isZero();

        var exposure = traceability.getImpact(factoryId, "FINISHED_BATCH", batch.getId(), 0).getBoxExposure();
        assertThat(exposure.getStock().isComplete()).isFalse();
        assertThat(exposure.getStock().getTotalBoxQuantity()).isNull();
        assertThat(exposure.getShipped().getTotalBoxQuantity()).isEqualTo("1");
    }

    @Test
    void productionReceiptAfterCaseFactorChangeShipsUsingOrderSnapshot() {
        Setup setup = singleCaseSetup();
        String batchNumber = reportAndSettle(setup);
        Customer customer = customer(setup);
        SalesOrderItem ordered = confirmedOrderLine(setup, customer, packaging.findById(setup.packagingId()).orElseThrow());
        changeCaseFactorToSix(setup);
        FinishedGoodsBatch batch = receive(setup, batchNumber, TEN, "changed-factor");
        assertThat(batch.getProductionPlanId()).isEqualTo(setup.planId());
        assertThat(batch.getPackagingFactor()).isEqualByComparingTo("6");

        var request = new CreateDeliveryRequest();
        request.setCustomerId(customer.getId());
        request.setSalesOrderId(ordered.getSalesOrderId());
        request.setDeliveryDate(LocalDate.now());
        request.setDeliveryAddress("本地测试收货地址");
        var row = new CreateDeliveryRequest.DeliveryItemDTO();
        row.setSalesOrderItemId(ordered.getId());
        row.setProductTypeId(setup.productId());
        row.setDeliveredQuantity(BigDecimal.ONE);
        row.setUnit("箱");
        row.setUnitPrice(BigDecimal.ONE);
        request.setItems(List.of(row));
        SalesDeliveryRecord master = sales.createDeliveryRecord(setup.factoryId(), request, setup.operatorId());
        var shipment = new CreateDeliveryShipmentRequest();
        shipment.setPlannedShipmentDate(LocalDate.now());
        shipment.setActualShipmentDate(LocalDate.now());
        shipment.setDeliveryMethod("SELF_PICKUP");
        shipment.setDeliveryMode("FULL");
        var shipmentRow = new CreateDeliveryShipmentRequest.Item();
        shipmentRow.setParentDeliveryItemId(master.getItems().getFirst().getId());
        shipmentRow.setQuantity(BigDecimal.ONE);
        shipment.setItems(List.of(shipmentRow));
        SalesDeliveryRecord draft = sales.createDeliveryShipment(
                setup.factoryId(), master.getId(), shipment, setup.operatorId());
        Long lineId = draft.getItems().getFirst().getId();
        assertThat(deliveryItems.findById(lineId).orElseThrow().getPackagingFactor()).isEqualByComparingTo(FIVE);
        boolean prefilled = allocations.isFullyAllocated(setup.factoryId(), lineId.toString());
        allocations.clearAllocations(setup.factoryId(), lineId.toString());
        allocations.allocateBatchesAsUser(setup.factoryId(), lineId.toString(),
                List.of(allocationFor(batch)), setup.operatorId());
        assertThat(prefilled).isTrue();
        assertThat(draft.getAllocationNotices()).isEmpty();
        assertThat(sales.shipDelivery(setup.factoryId(), draft.getId(), setup.operatorId()).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);
        assertThat(goods.findById(batch.getId()).orElseThrow().getShippedQuantity()).isEqualByComparingTo(FIVE);
    }

    @Test
    void openingBatchStillRequiresConfirmationWhenCaseFactorsDiffer() {
        Setup setup = singleCaseSetup();
        ProductPackagingSpec original = packaging.findById(setup.packagingId()).orElseThrow();
        Delivery draft = delivery(setup, original);
        changeCaseFactorToSix(setup);
        FinishedGoodsBatch opening = new FinishedGoodsBatch();
        opening.setProductTypeId(setup.productId());
        opening.setBatchNumber("OPENING-" + setup.suffix());
        opening.setProductionDate(LocalDate.now());
        opening.setProducedQuantity(TEN);
        opening.setUnit("盒");
        opening.setPackagingSpecId(original.getId());
        opening.setPackagingSpecName(original.getName());
        opening.setPackagingUnit("箱");
        opening.setPackagingBaseUnit("盒");
        opening.setPackagingFactor(new BigDecimal("6"));
        FinishedGoodsBatch batch = sales.createOpeningFinishedGoodsBatch(setup.factoryId(), opening, setup.operatorId());
        assertThat(batch.getProductionPlanId()).isNull();
        // B291: opening entry writes one OPENING row (not production); a manual create writes one MANUAL_CREATE row
        assertThat(inboundLedger(setup.factoryId(), batch.getId())).containsExactly("OPENING:10");
        FinishedGoodsBatch manual = new FinishedGoodsBatch();
        manual.setProductTypeId(setup.productId());
        manual.setBatchNumber("MANUAL-" + setup.suffix());
        manual.setProducedQuantity(new BigDecimal("3"));
        manual.setUnit("盒");
        FinishedGoodsBatch manualBatch = sales.createFinishedGoodsBatch(setup.factoryId(), manual, setup.operatorId());
        assertThat(inboundLedger(setup.factoryId(), manualBatch.getId())).containsExactly("MANUAL_CREATE:3");
        assertThat(jdbc.queryForObject("select count(*) from finished_goods_inbound_ledger where factory_id = ?"
                + " and source_type like 'PRODUCTION_RECEIPT%'", Long.class, setup.factoryId())).isZero();
        jdbc.update("update finished_goods_batches set deleted_at = now() where id = ?", manualBatch.getId());
        BatchAllocationDTO allocation = allocationFor(batch);
        String lineId = draft.lineId().toString();
        assertRequiresPackagingConfirmation(setup, lineId, allocation);

        allocation.setPackagingConversionConfirmed(true);
        allocations.allocateBatchesAsUser(setup.factoryId(), lineId, List.of(allocation), setup.operatorId());
        assertThat(jdbc.queryForObject("select confirmed_by from sales_packaging_conversion_confirmations"
                + " where factory_id = ? and delivery_item_id = ? and finished_goods_batch_id = ?",
                Long.class, setup.factoryId(), lineId, batch.getId())).isEqualTo(setup.operatorId());
        assertThat(sales.shipDelivery(setup.factoryId(), draft.id(), setup.operatorId()).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);
        assertThat(goods.findById(batch.getId()).orElseThrow().getShippedQuantity()).isEqualByComparingTo(FIVE);
    }

    private List<String> inboundLedger(String factoryId, String batchId) {
        return jdbc.queryForList("select source_type || ':' || trim(trailing '.' from trim(trailing '0' from quantity::text))"
                + " from finished_goods_inbound_ledger where factory_id = ? and finished_goods_batch_id = ?"
                + " and deleted_at is null order by id", String.class, factoryId, batchId);
    }

    @Test
    void historicalProductionCaseBatchWithSnapshotStillRequiresConfirmation() {
        BigDecimal cases = new BigDecimal("2");
        Setup setup = setup("箱", cases, new BigDecimal("500"));
        disableAlternate(setup);
        ProductPackagingSpec original = packaging.findById(setup.packagingId()).orElseThrow();
        Delivery draft = delivery(setup, original);
        changeCaseFactorToSix(setup);
        FinishedGoodsBatch batch = receive(setup, reportAndSettle(setup), cases, "historical-case");
        assertThat(batch.getProductionPlanId()).isEqualTo(setup.planId());
        // Simulate an existing carton batch with an explicit snapshot and a legacy unit alias.
        batch.setUnit("case");
        batch.setPackagingSpecId(original.getId());
        batch.setPackagingSpecName(original.getName());
        batch.setPackagingUnit("箱");
        batch.setPackagingBaseUnit("盒");
        batch.setPackagingFactor(new BigDecimal("6"));
        goods.save(batch);

        assertRequiresPackagingConfirmation(setup, draft.lineId().toString(), allocationFor(batch));
    }

    private void assertRequiresPackagingConfirmation(Setup setup, String lineId, BatchAllocationDTO allocation) {
        assertThatThrownBy(() -> allocations.allocateBatchesAsUser(
                setup.factoryId(), lineId, List.of(allocation), setup.operatorId()))
                .as("different case spec requires confirmation")
                .isInstanceOfSatisfying(BusinessException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(409);
                    assertThat(error.getErrorCode()).isEqualTo("BATCH_PACKAGING_SPEC_MISMATCH");
                    assertThat(error.getActionHint()).isNotBlank();
                });
        assertThat(allocations.listByDeliveryItem(setup.factoryId(), lineId)).isEmpty();
    }

    @Test
    void historicallyPinnedCaseUnitShipsWithoutSnapshotAndCountsAsAvailable() {
        BigDecimal cases = new BigDecimal("2");
        // A historical plan can still be pinned to cartons after the SKU moved to retail boxes.
        Setup setup = setup("箱", cases, new BigDecimal("500"));
        disableAlternate(setup);
        FinishedGoodsBatch batch = receive(setup, reportAndSettle(setup), cases, "native-case");
        assertThat(batch.getUnit()).isEqualTo("箱");
        assertThat(batch.getProducedQuantity()).isEqualByComparingTo(cases);
        // Stock matching reads the logistics warehouse. Move the fixture there before checking availability.
        assertThat(jdbc.update("update finished_goods_batches set warehouse_id = "
                + "(select id from factory_warehouses where factory_id = ? and code = 'WH-LOG') where id = ?",
                setup.factoryId(), batch.getId())).isEqualTo(1);
        SalesOrderItem orderLine = confirmedOrderLine(setup, customer(setup), null);
        var stock = inventoryMatching.checkAvailability(setup.factoryId(), orderLine.getSalesOrderId());
        assertThat(stock.getLineItems()).singleElement().satisfies(line -> {
            assertThat(line.getAvailableQuantity()).as("available native cases").isEqualByComparingTo(cases);
            assertThat(line.getShortfallQuantity()).isZero();
        });
        assertThat(stock.isAllSatisfied()).isTrue();

        Delivery draft = delivery(setup, null);
        assertThat(deliveryItems.findById(draft.lineId()).orElseThrow().getPackagingFactor()).isNull();
        allocations.allocateBatchesAsUser(setup.factoryId(), draft.lineId().toString(),
                List.of(allocationFor(batch)), setup.operatorId());
        assertThat(sales.shipDelivery(setup.factoryId(), draft.id(), setup.operatorId()).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);
        assertThat(batch.getPackagingFactor()).as("native case receipt snapshot").isNull();
        assertThat(goods.findById(batch.getId()).orElseThrow().getShippedQuantity()).isEqualByComparingTo("1");
    }

    @Test
    void nonCartonDefaultCannotOverrideThePhysicalMassOfAReceipt() {
        Setup setup = setup("kg", BigDecimal.ONE, GRAMS_PER_BOX);
        assertThat(jdbc.update("update product_types set unit = 'g', level1_unit = 'kg',"
                + " box_conversion_coefficient = 500 where id = ?", setup.productId())).isEqualTo(1);
        assertThat(jdbc.update("update product_packaging_specs set package_unit = 'kg', base_unit = 'g',"
                + " conversion_factor = 500 where id = ?", setup.packagingId())).isEqualTo(1);
        assertThat(jdbc.update("update product_packaging_specs set is_active = false where id = ?",
                setup.alternatePackagingId())).isEqualTo(1);
        String batchNumber = reportAndSettle(setup);
        FinishedGoodsBatch received = receive(setup, batchNumber, BigDecimal.ONE, "mass");
        assertThat(received.getUnit()).isEqualTo("kg");
        assertThat(received.getProducedQuantity()).isEqualByComparingTo("1");
        assertThat(received.getPackagingFactor()).as("non-carton default snapshot").isNull();
    }

    private String reportAndSettle(Setup setup) {
        when(bomWorkflowRevisionService.resolveOutputCostPolicy(anyString(), any()))
                .thenReturn(BomWorkflowRevisionService.OutputCostPolicy.ALLOCATION_RATIO);
        String factory = setup.factoryId();
        mockWorkflowProjection(setup);
        ProcessSheetRowRequest report = new ProcessSheetRowRequest();
        report.setClientRowId("terminal-report");
        report.setProcessCode("pack");
        report.setProcessName("包装");
        report.setProcessOrder(1);
        report.setProcessDate(LocalDate.now());
        report.setProductTypeId(setup.productId());
        report.setInputQuantity(BigDecimal.ONE);
        report.setOutputQuantity(setup.outputQuantity());
        report.setUnit(setup.outputUnit());
        report.setInputUnit("kg");
        report.setOutputUnit(setup.outputUnit());
        report.setFinished(true);
        report.setMaterialNodeId(TERMINAL_NODE);
        ProcessSheetRowRequest.RawInput input = new ProcessSheetRowRequest.RawInput();
        input.setMaterialBatchId(setup.materialBatchId());
        input.setQuantity(BigDecimal.ONE);
        input.setUnit("kg");
        report.setRawMaterialInputs(List.of(input));
        var submitted = reports.submitRow(factory, setup.planId(), report, setup.operatorId());
        assertThat(submitted.getSubmissionStatus()).isEqualTo("SUBMITTED");
        assertThat(submitted.getBatchNumber()).isNotBlank();
        production.settleProduction(factory, setup.planId(), ProductionSettlementRequest.builder()
                .confirm(true).idempotencyKey("settle-" + setup.planId()).actualSemiFinishedQuantity(BigDecimal.ZERO)
                .materialVarianceReason("按正式报工实际用量结单").build(), setup.operatorId());
        return submitted.getBatchNumber();
    }

    private FinishedGoodsBatch receive(Setup setup, String batchNumber, BigDecimal delta, String attempt) {
        ProductionWarehouseReceiptRequest.ReceiptLine output = new ProductionWarehouseReceiptRequest.ReceiptLine();
        output.setProductTypeId(setup.productId());
        output.setBatchNumber(batchNumber);
        output.setQuantityUnit(setup.outputUnit());
        output.setReceivedQuantity(delta);
        ProductionWarehouseReceiptRequest receipt = new ProductionWarehouseReceiptRequest();
        receipt.setIdempotencyKey("receive-" + attempt + "-" + setup.planId());
        receipt.setQuantityUnit(setup.outputUnit());
        receipt.setOutputLines(List.of(output));
        production.confirmWarehouseReceipt(setup.factoryId(), setup.planId(), receipt, setup.operatorId());
        return goods.findByFactoryIdAndBatchNumber(setup.factoryId(), batchNumber).orElseThrow();
    }

    private Shipment receiveAndShip() {
        Setup setup = singleCaseSetup();
        String factory = setup.factoryId();
        String batchNumber = reportAndSettle(setup);
        Long productionId = jdbc.queryForObject(
                "select id from production_batches where factory_id = ? and batch_number = ?",
                Long.class, factory, batchNumber);
        FinishedGoodsBatch received = receive(setup, batchNumber, TEN, "all");
        assertThat(received.getProducedQuantity()).isEqualByComparingTo(TEN);

        Delivery draft = delivery(setup, packaging.findById(setup.packagingId()).orElseThrow());
        assertThat(sales.shipDelivery(factory, draft.id(), setup.operatorId()).getStatus())
                .isEqualTo(SalesDeliveryStatus.SHIPPED);
        assertThat(goods.findById(received.getId()).orElseThrow().getShippedQuantity()).isEqualByComparingTo(FIVE);
        assertThat(jdbc.queryForObject("select quantity_used from batch_lineage_edges where factory_id = ?"
                + " and source_id = ? and target_id = ? and edge_type = 'FINISHED_TO_SHIPMENT'",
                BigDecimal.class, factory, received.getId(), draft.id())).isEqualByComparingTo(FIVE);

        // 修改 SKU 上的当前规格。影响面只能按两份已经持久化的交易快照读数。
        assertThat(jdbc.update("update product_packaging_specs set conversion_factor = 9 where id = ?",
                setup.packagingId())).isEqualTo(1);
        assertThat(jdbc.update("update product_types set box_conversion_coefficient = 9 where id = ?",
                setup.productId())).isEqualTo(1);
        return new Shipment(factory, received.getId(), received.getBatchNumber(), productionId,
                setup.materialBatchId(), draft.id(), draft.lineId());
    }

    private void mockWorkflowProjection(Setup setup) {
        var input = WorkflowClerkSheetConfigDTO.PortDescriptor.builder()
                .workflowPortId(INPUT_PORT).materialNodeId(RAW_NODE).materialKind("RAW_MATERIAL")
                .skuId(setup.materialTypeId()).unit("kg").required(true).build();
        var output = WorkflowClerkSheetConfigDTO.PortDescriptor.builder()
                .workflowPortId(OUTPUT_PORT).materialNodeId(TERMINAL_NODE).materialKind("FINISHED_GOOD")
                .skuId(setup.productId()).unit(setup.outputUnit()).gramsPerUnit(setup.gramsPerOutputUnit())
                .required(true).finished(true).build();
        var process = WorkflowClerkSheetConfigDTO.ProcessDescriptor.builder()
                .workflowNodeId(PACK_NODE).workProcessId("pack").processName("包装")
                .processOrder(1).inputs(List.of(input)).output(output).outputs(List.of(output)).build();
        when(workflowClerkSheetService.getWorkflowSheetConfig(setup.factoryId(), setup.planId()))
                .thenReturn(WorkflowClerkSheetConfigDTO.builder()
                        .productTypeId(setup.productId()).processes(List.of(process)).build());
        var rawNode = new ProductProcessWorkflowDTO.Node(RAW_NODE, "RAW_MATERIAL", null,
                Map.of("skuId", setup.materialTypeId()));
        var processNode = new ProductProcessWorkflowDTO.Node(PACK_NODE, "PROCESS", null, Map.of("ports", List.of(
                Map.of("id", INPUT_PORT, "direction", "INPUT", "unit", "kg"),
                Map.of("id", OUTPUT_PORT, "direction", "OUTPUT", "unit", setup.outputUnit()))));
        var terminalNode = new ProductProcessWorkflowDTO.Node(TERMINAL_NODE, "FINISHED_GOOD", null,
                Map.of("skuId", setup.productId()));
        when(bomWorkflowRevisionService.resolvePinnedGraph(anyString(), any(BomRecipe.class)))
                .thenReturn(new PinnedWorkflowGraph(44L, 4L, 1, REVISION_HASH, setup.productId(), TERMINAL_NODE,
                        List.of(setup.materialTypeId()), List.of(new PinnedWorkflowGraph.ProcessStep(PACK_NODE, "pack", 1)),
                        List.of(rawNode, processNode, terminalNode), List.of(
                                new ProductProcessWorkflowDTO.Edge(INPUT_EDGE, RAW_NODE, null, PACK_NODE, INPUT_PORT),
                                new ProductProcessWorkflowDTO.Edge("pack-to-fg", PACK_NODE, OUTPUT_PORT, TERMINAL_NODE, null))));
    }

    private Setup setup() {
        return setup("盒", TEN, GRAMS_PER_BOX);
    }

    private Setup singleCaseSetup() {
        Setup setup = setup();
        disableAlternate(setup);
        return setup;
    }

    private void disableAlternate(Setup setup) {
        assertThat(jdbc.update("update product_packaging_specs set is_active = false where id = ?",
                setup.alternatePackagingId())).isEqualTo(1);
    }

    private void changeCaseFactorToSix(Setup setup) {
        assertThat(jdbc.update("update product_packaging_specs set conversion_factor = 6 where id = ?",
                setup.packagingId())).isEqualTo(1);
        assertThat(jdbc.update("update product_types set box_conversion_coefficient = 6 where id = ?",
                setup.productId())).isEqualTo(1);
    }

    private Setup setup(String outputUnit, BigDecimal outputQuantity, BigDecimal gramsPerOutputUnit) {
        return new TransactionTemplate(transactions).execute(status -> {
            String suffix = UUID.randomUUID().toString().substring(0, 8);
            String factoryId = "BOX-PG-" + suffix;
            Factory factory = new Factory();
            factory.setId(factoryId);
            factory.setName(factoryId);
            factories.save(factory);

            User user = new User();
            user.setFactoryId(factoryId);
            user.setUsername("tester-" + suffix);
            user.setPasswordHash("unused-test-hash");
            user.setFullName("本地回归测试员");
            user.setIsActive(true);
            Long operatorId = users.save(user).getId();

            String warehouseId = warehouse(factoryId, "WH-FG", "成品仓", FactoryWarehouse.WarehouseType.FINISHED);
            warehouse(factoryId, "WH-LOG", "原料仓", FactoryWarehouse.WarehouseType.RAW);
            String workshopId = warehouse(factoryId, "WH-WKS", "车间仓", FactoryWarehouse.WarehouseType.WORKSHOP);

            RawMaterialType material = new RawMaterialType();
            material.setId("RAW-" + suffix);
            material.setFactoryId(factoryId);
            material.setCode("RAW-" + suffix);
            material.setName("测试原料");
            material.setCategory("原料");
            material.setUnit("kg");
            String materialId = materials.save(material).getId();
            MaterialBatch materialBatch = new MaterialBatch();
            materialBatch.setId("RAW-BATCH-" + suffix);
            materialBatch.setBatchNumber(materialBatch.getId());
            materialBatch.setFactoryId(factoryId);
            materialBatch.setMaterialTypeId(materialId);
            materialBatch.setWarehouseId(workshopId);
            materialBatch.setReceiptQuantity(TEN);
            materialBatch.setQuantityUnit("kg");
            materialBatch.setUnitPrice(BigDecimal.ONE);
            materialBatch.setReceiptDate(LocalDate.now());
            materialBatch.setCreatedBy(operatorId);
            materialBatches.save(materialBatch);

            ProductType product = new ProductType();
            product.setFactoryId(factoryId);
            product.setCode("SKU-" + suffix);
            product.setName("盒装成品");
            product.setUnit("盒");
            product.setGramsPerUnit(GRAMS_PER_BOX);
            product.setLevel1Unit("箱");
            product.setBoxConversionCoefficient(FIVE);
            product.setCreatedBy(operatorId);
            String productId = products.save(product).getId();
            String packagingId = packaging.save(spec(factoryId, productId, true, FIVE)).getId();
            ProductPackagingSpec alternate = spec(factoryId, productId, false, new BigDecimal("8"));
            alternate.setPackageUnit("carton");
            String alternatePackagingId = packaging.save(alternate).getId();

            BomRecipe recipe = new BomRecipe();
            recipe.setFactoryId(factoryId);
            recipe.setRecipeCode("BOM-" + suffix);
            recipe.setProductTypeId(productId);
            recipe.setProductName(product.getName());
            recipe.setBomFamilyId("FAMILY-" + suffix);
            recipe.setWorkflowId(4L);
            recipe.setWorkflowRevisionId(44L);
            recipe.setWorkflowRevisionHash(REVISION_HASH);
            recipe.setTargetTerminalNodeId(TERMINAL_NODE);
            recipe.setOutputRole(BomRecipe.OutputRole.MAIN);
            recipe.setOutputUnit(outputUnit);
            recipe.setOutputQuantityPerUnit(BigDecimal.ONE);
            recipe.setCostAllocationRatio(BigDecimal.ONE);
            recipe.setStatus(BomRecipe.Status.ACTIVE);
            recipe.setIsCurrent(true);
            String recipeId = recipes.save(recipe).getId();
            recipeItems.save(BomRecipeItem.builder().factoryId(factoryId).recipeId(recipeId)
                    .materialTypeId(materialId).materialName(material.getName())
                    .workflowMaterialNodeId(RAW_NODE).workflowInputPortId(INPUT_PORT).workflowEdgeId(INPUT_EDGE)
                    .unit("kg").standardQuantity(BigDecimal.ONE.divide(outputQuantity)).build());

            ProductionPlan plan = new ProductionPlan();
            plan.setId("PLAN-" + suffix);
            plan.setFactoryId(factoryId);
            plan.setPlanNumber("PLAN-" + suffix);
            plan.setProductTypeId(productId);
            plan.setPlannedQuantity(outputQuantity);
            plan.setPlannedUnit(outputUnit);
            plan.setPlannedNetWeightGrams(gramsPerOutputUnit);
            plan.setStatus(ProductionPlanStatus.IN_PROGRESS);
            plan.setCreatedBy(operatorId);
            plan.setWorkflowSelectionMode(ProductionBatch.WorkflowSelectionMode.WORKFLOW);
            plan.setSelectedWorkflowId(4L);
            plan.setSelectedWorkflowRevisionId(44L);
            plan.setSelectedWorkflowRevisionHash(REVISION_HASH);
            plan.setSelectedBomFamilyId(recipe.getBomFamilyId());
            plan.setSelectedBomRecipeId(recipeId);
            plan.setSelectedBomVersion(recipe.getVersion());
            plan.setSelectedBomRecipeIdsByProduct(Map.of(productId, recipeId));
            plan.setSelectedBomVersionsByProduct(Map.of(productId, recipe.getVersion()));
            plan.setWorkflowOutputUnitsByProduct(Map.of(productId, outputUnit));
            plan.setTargetFinishedGoodIds(List.of(productId));
            return new Setup(factoryId, warehouseId, productId, packagingId, plans.save(plan).getId(),
                    materialBatch.getId(), materialId, suffix, operatorId, alternatePackagingId,
                    outputUnit, outputQuantity, gramsPerOutputUnit);
        });
    }

    private String warehouse(String factoryId, String code, String name, FactoryWarehouse.WarehouseType type) {
        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setFactoryId(factoryId);
        warehouse.setCode(code);
        warehouse.setName(name);
        warehouse.setType(type);
        return warehouses.save(warehouse).getId();
    }

    private static ProductPackagingSpec spec(String factoryId, String productId, boolean isDefault, BigDecimal factor) {
        ProductPackagingSpec spec = new ProductPackagingSpec();
        spec.setFactoryId(factoryId);
        spec.setProductTypeId(productId);
        spec.setName(factor.toPlainString() + "盒装");
        spec.setPackageUnit("箱");
        spec.setBaseUnit("盒");
        spec.setDefaultSpec(isDefault);
        spec.setSortOrder(isDefault ? 1 : 0);
        spec.setConversionFactor(factor);
        return spec;
    }

    private Customer customer(Setup setup) {
        Customer customer = new Customer();
        customer.setFactoryId(setup.factoryId());
        customer.setCode("C-" + UUID.randomUUID().toString().substring(0, 8));
        customer.setCustomerCode(customer.getCode());
        customer.setName("本厂客户");
        customer.setCreatedBy(setup.operatorId());
        return customers.save(customer);
    }

    private SalesOrderItem confirmedOrderLine(Setup setup, Customer customer, ProductPackagingSpec spec) {
        SalesOrder order = new SalesOrder();
        order.setFactoryId(setup.factoryId());
        order.setOrderNumber("SO-" + setup.suffix());
        order.setCustomerId(customer.getId());
        order.setOrderDate(LocalDate.now());
        order.setStatus(SalesOrderStatus.FINANCE_APPROVED);
        order.setCreatedBy(setup.operatorId());
        SalesOrderItem item = new SalesOrderItem();
        item.setSalesOrderId(orders.save(order).getId());
        item.setProductTypeId(setup.productId());
        item.setProductName("盒装成品");
        item.setQuantity(BigDecimal.ONE);
        item.setUnit("箱");
        item.setUnitPrice(BigDecimal.ONE);
        if (spec != null) {
            item.setPackagingSpecId(spec.getId());
            item.setPackagingSpecName(spec.getName());
            item.setPackagingUnit(spec.getPackageUnit());
            item.setPackagingBaseUnit(spec.getBaseUnit());
            item.setPackagingFactor(spec.getConversionFactor());
        }
        return orderItems.save(item);
    }

    private BatchAllocationDTO allocationFor(FinishedGoodsBatch batch) {
        BatchAllocationDTO allocation = new BatchAllocationDTO();
        allocation.setFinishedGoodsBatchId(batch.getId());
        allocation.setAllocatedQty(BigDecimal.ONE);
        return allocation;
    }

    private Delivery delivery(Setup setup, ProductPackagingSpec packagingSpec) {
        Customer customer = customer(setup);
        return new TransactionTemplate(transactions).execute(status -> {
            SalesDeliveryRecord draft = new SalesDeliveryRecord();
            draft.setFactoryId(setup.factoryId());
            draft.setDeliveryNumber("DLV-" + setup.suffix());
            draft.setCustomerId(customer.getId());
            draft.setDeliveryDate(LocalDate.now());
            draft.setDeliveryMethod("SELF_PICKUP");
            draft.setShippedBy(setup.operatorId());
            String deliveryId = deliveries.save(draft).getId();

            SalesDeliveryItem item = new SalesDeliveryItem();
            item.setDeliveryRecordId(deliveryId);
            item.setProductTypeId(setup.productId());
            item.setDeliveredQuantity(BigDecimal.ONE);
            item.setUnit("箱");
            if (packagingSpec != null) {
                item.setUnit(packagingSpec.getPackageUnit());
                item.setPackagingSpecId(packagingSpec.getId());
                item.setPackagingUnit(packagingSpec.getPackageUnit());
                item.setPackagingBaseUnit(packagingSpec.getBaseUnit());
                item.setPackagingFactor(packagingSpec.getConversionFactor());
            }
            return new Delivery(deliveryId, deliveryItems.save(item).getId());
        });
    }

    private record Setup(String factoryId, String warehouseId, String productId, String packagingId,
                         String planId, String materialBatchId, String materialTypeId, String suffix,
                         Long operatorId, String alternatePackagingId, String outputUnit,
                         BigDecimal outputQuantity, BigDecimal gramsPerOutputUnit) { }
    private record Delivery(String id, Long lineId) { }
    private record Shipment(String factoryId, String finishedId, String batchNumber, Long productionId,
                            String materialBatchId, String deliveryId, Long lineId) { }
}
