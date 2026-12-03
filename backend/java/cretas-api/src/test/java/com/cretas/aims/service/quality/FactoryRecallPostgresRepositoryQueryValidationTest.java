package com.cretas.aims.service.quality;

import com.cretas.aims.controller.FactoryRecallController;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.TransferItemType;
import com.cretas.aims.entity.enums.TransferStatus;
import com.cretas.aims.entity.enums.TransferType;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.InternalTransfer;
import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.service.LinkArrayService;
import com.cretas.aims.service.TraceabilityService;
import com.cretas.aims.service.foodsafety.RegulatoryReportAttachment;
import com.cretas.aims.service.inventory.ReturnOrderService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.BeforeAll;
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
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = FactoryRecallPostgresRepositoryQueryValidationTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
        "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.jpa.show-sql=false",
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified",
        "management.endpoint.health.validate-group-membership=false"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class FactoryRecallPostgresRepositoryQueryValidationTest {
    private static final String FACTORY = "QA-RECALL";
    private static final String OTHER = "QA-RECALL-OTHER";
    private static final String SCHEMA = "recall_" + UUID.randomUUID().toString().replace("-", "");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {SecurityAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories("com.cretas.aims.repository")
    @Import({FactoryRecallController.class, FactoryRecallService.class, FactoryRecallTraceReader.class,
            FactoryRecallTransferReader.class, FinishedGoodsRecallGuard.class})
    static class Runtime { }

    @MockBean private LinkArrayService links;
    @MockBean private TraceabilityService traceability;
    @MockBean private ReturnOrderService returns;
    @MockBean private UnitContractService units;
    @MockBean private FactoryRecallFollowUpService followUp;
    @MockBean private RegulatoryReportAttachment reportAttachment;
    @MockBean private PriceFieldResponseAdvice priceAccess;
    @Autowired private FactoryRecallController controller;
    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ProductionBatchRepository productionBatches;

    @BeforeAll
    static void createSchema() throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
    }

    @AfterAll
    static void dropSchema() throws Exception {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", FactoryRecallPostgresRepositoryQueryValidationTest::url);
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", FactoryRecallPostgresRepositoryQueryValidationTest::password);
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
    }

    @BeforeEach
    void prepareFixture() {
        assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
        assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).isEqualTo(SCHEMA);
        when(units.storageUnit(anyString(), anyString())).thenAnswer(
                invocation -> UnitContractServiceImpl.crossLanguageCode(invocation.getArgument(1)));
        // Keep the fixture focused on recall relations inside this test's disposable schema.
        jdbc.execute("DO $$ DECLARE r record; BEGIN "
                + "FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint "
                + "WHERE contype = 'f' AND connamespace = '" + SCHEMA + "'::regnamespace LOOP "
                + "EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP; END $$");
    }

    @Test
    @Transactional
    void previewUsesPostgresRelationsKeepsDistinctNativeUnitsAndExcludesForeignRows() throws Exception {
        ProductionBatch batch = production("PB-42");
        ProductionBatch unrelated = production("PB-43");
        ProductionBatch single = production("PB-SINGLE");
        single.setProductionPlanId("PLAN-SINGLE");
        ProductionBatch foreignProducer = production("PB-FOREIGN");
        foreignProducer.setFactoryId(OTHER);
        foreignProducer.setProductionPlanId("PLAN-SINGLE");
        finished("fg-single", "FG-SINGLE", FACTORY, "kg").setProductionPlanId("PLAN-SINGLE");
        ProductionBatch historical = production("PB-HISTORY");
        historical.setProductionPlanId("PLAN-HISTORY");
        ProductionBatch deletedProducer = production("PB-HISTORY-DELETED");
        deletedProducer.setProductionPlanId("PLAN-HISTORY");
        deletedProducer.setDeletedAt(LocalDateTime.now());
        ProductionBatch wip = production("PB-HISTORY-WIP");
        wip.setProductionPlanId("PLAN-HISTORY");
        wip.setBatchType("CLERK_WIP");
        finished("fg-history", "FG-HISTORY", FACTORY, "kg").setProductionPlanId("PLAN-HISTORY");
        finished("fg-a", "DEMO-OLD-42", FACTORY, "kg");
        finished("fg-b", "FG-PLAN-42", FACTORY, "盒");
        finished("fg-cross", "FOREIGN-42", OTHER, "盒");
        edge(FACTORY, batch, "fg-a");
        edge(FACTORY, batch, "fg-b");
        edge(OTHER, batch, "fg-cross");
        edge(OTHER, unrelated, "fg-cross");
        edge(FACTORY, unrelated, "fg-cross");
        SalesDeliveryItem split = delivery("SO-1", FACTORY, "fg-a", "箱", "6", SalesDeliveryStatus.SHIPPED);
        allocation(split, "fg-a", "2", "箱");
        allocation(split, "fg-b", "4", "箱");
        delivery("SO-2", FACTORY, "fg-b", "盒", "3", SalesDeliveryStatus.DELIVERED);
        delivery("SO-3", OTHER, "fg-b", "盒", "90", SalesDeliveryStatus.SHIPPED);
        delivery("SO-4", FACTORY, "fg-b", "盒", "90", SalesDeliveryStatus.DRAFT);
        em.flush();
        em.clear();

        var producers = productionBatches.findRecallProducerIdentities(FACTORY, "PLAN-HISTORY", List.of("FG-HISTORY"));
        assertThat(producers).extracting(ProductionBatchRepository.RecallProducer::getBatchNumber)
                .containsExactlyInAnyOrder("PB-HISTORY", "PB-HISTORY-DELETED", "PB-HISTORY-WIP");
        assertThat(producers).filteredOn(ProductionBatchRepository.RecallProducer::getEligible)
                .extracting(ProductionBatchRepository.RecallProducer::getBatchNumber).containsExactly("PB-HISTORY");

        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", batch.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("MATCHED"))
                .andExpect(jsonPath("$.data.trace.finishedBatches.length()").value(2))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].batchNumber").value("DEMO-OLD-42"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].shipments.length()").value(1))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].shipments[0].quantity").value(2))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].shipments[0].unit").value("箱"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].batchNumber").value("FG-PLAN-42"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments.length()").value(2))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments[0].quantity").value(4))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments[0].unit").value("箱"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments[1].shipmentNumber").value("SO-2"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments[1].quantity").value(3))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipmentCoverage").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.operationBlockedReason").isNotEmpty());
        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", unrelated.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("UNMATCHED"))
                .andExpect(jsonPath("$.data.trace.reason").value("有生产血缘，但没查到可用的本厂成品批"))
                .andExpect(jsonPath("$.data.trace.remainingInventory").doesNotExist())
                .andExpect(jsonPath("$.data.trace.finishedBatches").isEmpty());
        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", single.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].basis").value("UNIQUE_PLAN"));
        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", historical.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].basis").value("CANDIDATE"));
    }

    @Test
    @Transactional
    void previewSubtractsSampleConsumptionFromRemainingInventory() throws Exception {
        var batch = production("PB-SAMPLE");
        var sampled = finished("fg-sampled", "FG-SAMPLED", FACTORY, "kg");
        var unsampled = finished("fg-unsampled", "FG-UNSAMPLED", FACTORY, "kg");
        sampled.setSampleConsumedQuantity(new BigDecimal("2.5"));
        sampled.setReservedQuantity(BigDecimal.ONE);
        edge(FACTORY, batch, sampled.getId());
        edge(FACTORY, batch, unsampled.getId());
        delivery("SO-SAMPLED", FACTORY, sampled.getId(), "kg", "1", SalesDeliveryStatus.SHIPPED);
        delivery("SO-UNSAMPLED", FACTORY, unsampled.getId(), "kg", "1", SalesDeliveryStatus.SHIPPED);
        em.flush();
        em.clear();

        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", batch.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("MATCHED"))
                .andExpect(jsonPath("$.data.trace.finishedBatches.length()").value(2))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].id").value(sampled.getId()))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].remainingInventory").value(6.5))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].id").value(unsampled.getId()))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].remainingInventory").value(9))
                .andExpect(jsonPath("$.data.trace.remainingInventory").value(15.5));
    }

    @Test
    @Transactional
    void previewFollowsSameFactoryTransferChildrenWithoutAttributingWholeMultiSourceTransfer() throws Exception {
        var batch = production("PB-TRANSFER");
        var first = production("PB-MULTI-FIRST");
        first.setQuantity(new BigDecimal("4"));
        var multi = production("PB-MULTI");
        multi.setQuantity(new BigDecimal("6"));
        var full = production("PB-FULL");
        var inTransit = production("PB-IN-TRANSIT");
        var crossFactory = production("PB-CROSS-FACTORY");
        var source = stock("fg-source", batch.getBatchNumber(), FACTORY, "WH-SRC", "2", "2");
        var child = stock("fg-child", "TRF-FG-CHILD", FACTORY, "WH-MID", "3", "3");
        var last = stock("fg-last", "TRF-FG-LAST", FACTORY, "WH-END", "5", "1");
        var firstLot = stock("fg-first", first.getBatchNumber(), FACTORY, "WH-MULTI", "0", "0");
        stock("fg-multi", multi.getBatchNumber(), FACTORY, "WH-MULTI", "0", "0");
        var mixed = stock("fg-mixed", "TRF-FG-MIXED", FACTORY, "WH-MIXED", "10", "0");
        var fullSource = stock("fg-full", full.getBatchNumber(), FACTORY, "WH-FULL", "0", "0");
        var fullChild = stock("fg-full-child", "TRF-FG-FULL", FACTORY, "WH-DEST", "10", "0");
        var transitSource = stock("fg-transit", inTransit.getBatchNumber(), FACTORY, "WH-TRANSIT", "8", "0");
        var crossSource = stock("fg-cross-source", crossFactory.getBatchNumber(), FACTORY, "WH-CROSS", "10", "6");
        var foreign = stock("fg-foreign", "TRF-FG-FOREIGN", OTHER, "WH-FOREIGN", "6", "0");
        transfer("MOVE-8", "WH-SRC", source, child, FACTORY, "8", TransferStatus.CONFIRMED);
        transfer("MOVE-5", "WH-MID", child, last, FACTORY, "5", TransferStatus.CONFIRMED);
        // The two source lots contributed 4 and 6. Storage retains only the first reference.
        transfer("MOVE-MIXED", "WH-MULTI", firstLot, mixed, FACTORY, "10", TransferStatus.CONFIRMED);
        transfer("MOVE-ALL", "WH-FULL", fullSource, fullChild, FACTORY, "10", TransferStatus.CONFIRMED);
        transfer("X-FACTORY", "WH-CROSS", crossSource, foreign, OTHER, "6", TransferStatus.CONFIRMED);
        transfer("SHIPPED", "WH-TRANSIT", transitSource, null, FACTORY, "1", TransferStatus.SHIPPED);
        transfer("RECEIVED", "WH-TRANSIT", transitSource, null, FACTORY, "1", TransferStatus.RECEIVED);
        transfer("CANCELLED", "WH-TRANSIT", transitSource, null, FACTORY, "1", TransferStatus.CANCELLED);
        transfer("REJECTED", "WH-TRANSIT", transitSource, null, FACTORY, "1", TransferStatus.REJECTED);
        delivery("ROOT-SALE", FACTORY, source.getId(), "kg", "2", SalesDeliveryStatus.SHIPPED);
        var split = delivery("CHILD-SALE", FACTORY, child.getId(), "千克", "30", SalesDeliveryStatus.SHIPPED);
        allocation(split, child.getId(), "3", "kg");
        delivery("LAST-SALE", FACTORY, last.getId(), "千克", "1", SalesDeliveryStatus.RETURNED);
        var foreignSale = delivery("FOREIGN-SALE", OTHER, child.getId(), "kg", "88", SalesDeliveryStatus.SHIPPED);
        allocation(foreignSale, fullChild.getId(), "88", "kg").setFactoryId(OTHER);
        em.flush();
        em.clear();

        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", batch.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.trace.remainingInventory").doesNotExist())
                .andExpect(jsonPath("$.data.traceWarning").value("发现 2 单已记录的同厂成品调拨、0 单可能关联的调拨，召回追溯范围不全"))
                .andExpect(jsonPath("$.data.trace.finishedBatches.length()").value(3))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].remainingInventory").value(0))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].shipments[0].quantity").value(2))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].shipmentCoverage").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].basis").value("TRANSFER_CHILD"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].transferNumber").value("MOVE-8"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments.length()").value(1))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments[0].shipmentNumber").value("CHILD-SALE"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments[0].quantity").value(3))
                .andExpect(jsonPath("$.data.trace.finishedBatches[2].remainingInventory").value(4))
                .andExpect(jsonPath("$.data.trace.finishedBatches[2].shipments[0].shipmentNumber").value("LAST-SALE"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[2].shipmentCoverage").value("COMPLETE"));

        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", multi.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.trace.transfer.linkedDocuments").value(0))
                .andExpect(jsonPath("$.data.trace.transfer.possibleDocuments").value(1))
                .andExpect(jsonPath("$.data.trace.finishedBatches.length()").value(1))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].id").value("fg-multi"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].shipmentCoverage").value("INCOMPLETE"));

        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", full.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.trace.transfer.linkedDocuments").value(1))
                .andExpect(jsonPath("$.data.trace.transfer.possibleDocuments").value(0))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].remainingInventory").value(0))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].remainingInventory").value(10))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipmentCoverage").value("COMPLETE"));

        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", inTransit.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.trace.transfer.linkedDocuments").value(2))
                .andExpect(jsonPath("$.data.trace.transfer.shippedWithoutChild").value(1))
                .andExpect(jsonPath("$.data.trace.transfer.receivedWithoutChild").value(1))
                .andExpect(jsonPath("$.data.trace.transfer.cancelledDocuments").value(1))
                .andExpect(jsonPath("$.data.trace.transfer.rejectedDocuments").value(1))
                .andExpect(jsonPath("$.data.trace.finishedBatches.length()").value(1));

        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY)
                        .param("batchId", crossFactory.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("MATCHED"))
                .andExpect(jsonPath("$.data.trace.transfer").doesNotExist())
                .andExpect(jsonPath("$.data.trace.finishedBatches.length()").value(1))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].id").value("fg-cross-source"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].shipmentCoverage").value("INCOMPLETE"));
    }

    @Test
    @Transactional
    void previewExcludesTransfersBeforeTheLotExistedAndReportsBothKindsOfDocument() throws Exception {
        var batch = production("QA-B305");
        batch.setProductionPlanId("QA-B305-PLAN");
        var source = stock("qa-b305-source", batch.getBatchNumber(), FACTORY, "QA-B305-WH", "8", "0");
        source.setProductionPlanId("QA-B305-PLAN");
        edge(FACTORY, batch, source.getId());
        var emptyCandidate = stock("qa-b305-empty", "QA-B305-EMPTY", FACTORY, "QA-B305-OTHER-WH", "0", "0");
        emptyCandidate.setProductionPlanId("QA-B305-PLAN");
        var otherWarehouse = stock("qa-b305-other", "QA-B305-OTHER", FACTORY, "QA-B305-OTHER-WH", "9", "0");
        var unrelated = transfer("QA-B305-UNRELATED", "QA-B305-OTHER-WH", otherWarehouse,
                null, FACTORY, "1", TransferStatus.SHIPPED);
        var historical = stock("qa-b305-historical", "QA-B305-HISTORICAL", FACTORY, "QA-B305-WH", "9", "0");
        var old = transfer("QA-B305-OLD", "QA-B305-WH", historical, null, FACTORY, "1", TransferStatus.SHIPPED);
        var shippedAt = java.time.LocalDateTime.of(2026, 11, 23, 12, 0);
        old.setShippedAt(shippedAt);
        unrelated.setShippedAt(shippedAt);
        em.flush();
        jdbc.update("UPDATE finished_goods_batches SET created_at = ? WHERE factory_id = ? AND id = ?",
                shippedAt.plusDays(1), FACTORY, source.getId());
        jdbc.update("UPDATE finished_goods_batches SET created_at = ?, updated_at = ? WHERE factory_id = ? AND id = ?",
                shippedAt.minusDays(1), shippedAt.minusDays(1), FACTORY, emptyCandidate.getId());
        em.clear();

        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        String url = "/api/mobile/{factoryId}/quality-recalls/preview";
        mvc.perform(get(url, FACTORY).param("batchId", batch.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("MATCHED"))
                .andExpect(jsonPath("$.data.trace.transfer").doesNotExist());

        transfer("QA-B305-LINKED", "QA-B305-WH", source, null, FACTORY, "1", TransferStatus.SHIPPED);
        transfer("QA-B305-REVERSED", "QA-B305-WH", source, null, FACTORY, "1", TransferStatus.REVERSED);
        em.flush();
        em.clear();
        mvc.perform(get(url, FACTORY).param("batchId", batch.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.transfer.possibleDocuments").value(0))
                .andExpect(jsonPath("$.data.trace.transfer.linkedDocuments").value(1))
                .andExpect(jsonPath("$.data.trace.transfer.reversedDocuments").value(1))
                .andExpect(jsonPath("$.data.traceWarning").value(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("1 单同厂成品调拨已冲销"),
                        org.hamcrest.Matchers.containsString("1 单已记录的同厂成品调拨"))));

        jdbc.update("UPDATE finished_goods_batches SET updated_at = ? WHERE factory_id = ? AND id = ?",
                shippedAt, FACTORY, emptyCandidate.getId());
        em.clear();
        mvc.perform(get(url, FACTORY).param("batchId", batch.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.transfer.possibleDocuments").value(1))
                .andExpect(jsonPath("$.data.trace.finishedBatches[?(@.id == 'qa-b305-empty')].basis").value(
                        org.hamcrest.Matchers.contains("CANDIDATE")));
    }

    @Test
    @Transactional
    void reversedTransferDocumentKeepsLiveSiblingAndZeroedChildEvidence() throws Exception {
        var x = production("PB-X");
        var y = production("PB-Y");
        y.setProductTypeId("SKU-B");
        var xSource = stock("x-source", x.getBatchNumber(), FACTORY, "WH-SRC", "0", "0");
        var xChild = stock("x-child", "TRF-FG-X1", FACTORY, "WH-DST", "0", "0");
        xChild.setStatus(FinishedGoodsBatch.Status.REVERSED);
        var ySource = stock("y-source", y.getBatchNumber(), FACTORY, "WH-SRC", "2", "2");
        var yChild = stock("y-child", "TRF-FG-Y1", FACTORY, "WH-DST", "8", "3");
        ySource.setProductTypeId("SKU-B");
        yChild.setProductTypeId("SKU-B");
        var document = transfer("T-REVERSED", "WH-SRC", xSource, xChild, FACTORY, "5", TransferStatus.REVERSED);
        transferLine(document, ySource, yChild, "8");
        delivery("X1-HISTORICAL", FACTORY, xChild.getId(), "kg", "1", SalesDeliveryStatus.RETURNED);
        delivery("Y-DIRECT", FACTORY, ySource.getId(), "kg", "2", SalesDeliveryStatus.SHIPPED).setProductTypeId("SKU-B");
        delivery("Y1-SALE", FACTORY, yChild.getId(), "kg", "3", SalesDeliveryStatus.SHIPPED).setProductTypeId("SKU-B");
        em.flush();
        em.clear();

        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY).param("batchId", y.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.trace.remainingInventory").doesNotExist())
                .andExpect(jsonPath("$.data.trace.transfer.reversedDocuments").value(1))
                .andExpect(jsonPath("$.data.traceWarning").value("发现 1 单同厂成品调拨已冲销，实物去向需核实，召回追溯范围不全"))
                .andExpect(jsonPath("$.data.trace.finishedBatches.length()").value(2))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].id").value("y-source"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[0].shipmentCoverage").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].id").value("y-child"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].remainingInventory").value(5))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipmentCoverage").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments[0].shipmentNumber").value("Y1-SALE"));
        mvc.perform(get("/api/mobile/{factoryId}/quality-recalls/preview", FACTORY).param("batchId", x.getId().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.trace.status").value("PARTIAL"))
                .andExpect(jsonPath("$.data.trace.transfer.reversedDocuments").value(1))
                .andExpect(jsonPath("$.data.trace.finishedBatches.length()").value(2))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].basis").value("HISTORICAL_BATCH"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].transferNumber").value("T-REVERSED"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].remainingInventory").doesNotExist())
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipmentCoverage").value("INCOMPLETE"))
                .andExpect(jsonPath("$.data.trace.finishedBatches[1].shipments[0].shipmentNumber").value("X1-HISTORICAL"));
    }

    private FinishedGoodsBatch stock(String id, String number, String factory, String warehouse,
                                     String produced, String shipped) {
        var fg = finished(id, number, factory, "kg");
        fg.setWarehouseId(warehouse);
        fg.setProducedQuantity(new BigDecimal(produced));
        fg.setShippedQuantity(new BigDecimal(shipped));
        if (fg.getProducedQuantity().compareTo(fg.getShippedQuantity()) == 0) {
            fg.setStatus(FinishedGoodsBatch.Status.DEPLETED);
        }
        return fg;
    }

    private InternalTransfer transfer(String number, String warehouse, FinishedGoodsBatch source, FinishedGoodsBatch child,
                                      String targetFactory, String quantity, TransferStatus status) {
        var transfer = new InternalTransfer();
        transfer.setId(number);
        transfer.setTransferNumber(number);
        transfer.setSourceFactoryId(FACTORY);
        transfer.setTargetFactoryId(targetFactory);
        transfer.setSourceWarehouseId(warehouse);
        if (child != null) transfer.setTargetWarehouseId(child.getWarehouseId());
        transfer.setTransferDate(LocalDate.of(2026, 11, 23));
        transfer.setTransferType(FACTORY.equals(targetFactory) ? TransferType.WAREHOUSE_TO_WAREHOUSE : TransferType.BRANCH_TO_BRANCH);
        transfer.setStatus(status);
        em.persist(transfer);
        transferLine(transfer, source, child, quantity);
        return transfer;
    }

    private void transferLine(InternalTransfer transfer, FinishedGoodsBatch source, FinishedGoodsBatch child, String quantity) {
        var item = new InternalTransferItem();
        item.setTransferId(transfer.getId());
        item.setItemType(TransferItemType.FINISHED_GOODS);
        item.setSourceBatchId(source.getId());
        if (child != null) item.setTargetBatchId(child.getId());
        item.setProductTypeId(source.getProductTypeId());
        item.setQuantity(new BigDecimal(quantity));
        item.setUnit("kg");
        em.persist(item);
    }

    private ProductionBatch production(String number) {
        ProductionBatch batch = new ProductionBatch();
        batch.setFactoryId(FACTORY);
        batch.setBatchNumber(number);
        batch.setProductTypeId("SKU-A");
        batch.setProductName("召回测试品");
        batch.setQuantity(BigDecimal.TEN);
        batch.setUnit("kg");
        batch.setStatus(ProductionBatchStatus.COMPLETED);
        em.persist(batch);
        return batch;
    }

    private FinishedGoodsBatch finished(String id, String number, String factory, String unit) {
        FinishedGoodsBatch fg = new FinishedGoodsBatch();
        fg.setId(id);
        fg.setFactoryId(factory);
        fg.setBatchNumber(number);
        fg.setProductTypeId("SKU-A");
        fg.setProducedQuantity(BigDecimal.TEN);
        fg.setShippedQuantity(BigDecimal.ONE);
        fg.setWarehouseId("WH-WKS");
        fg.setStatus(FinishedGoodsBatch.Status.AVAILABLE);
        fg.setUnit(unit);
        em.persist(fg);
        return fg;
    }

    private void edge(String factory, ProductionBatch batch, String fgId) {
        BatchLineageEdge edge = new BatchLineageEdge();
        edge.setFactoryId(factory);
        edge.setEdgeType("PRODUCTION_TO_FINISHED");
        edge.setSourceType("PRODUCTION_BATCH");
        edge.setSourceId(batch.getId().toString());
        edge.setTargetType("FINISHED_BATCH");
        edge.setTargetId(fgId);
        em.persist(edge);
    }

    private SalesDeliveryItem delivery(String number, String factory, String fgId, String unit, String quantity,
                                       SalesDeliveryStatus status) {
        SalesDeliveryRecord delivery = new SalesDeliveryRecord();
        delivery.setId(number);
        delivery.setFactoryId(factory);
        delivery.setDeliveryNumber(number);
        delivery.setDeliveryDate(LocalDate.of(2026, 11, 23));
        delivery.setStatus(status);
        delivery.setShippedBy(1L);
        delivery.setCustomerId("QA-CUSTOMER");
        em.persist(delivery);
        SalesDeliveryItem line = new SalesDeliveryItem();
        line.setDeliveryRecordId(delivery.getId());
        line.setFinishedGoodsBatchId(fgId);
        line.setProductTypeId("SKU-A");
        line.setUnit(unit);
        line.setDeliveredQuantity(new BigDecimal(quantity));
        em.persist(line);
        return line;
    }

    private SalesDeliveryItemBatchAllocation allocation(SalesDeliveryItem line, String fgId, String quantity, String unit) {
        SalesDeliveryItemBatchAllocation allocation = new SalesDeliveryItemBatchAllocation();
        allocation.setFactoryId(FACTORY);
        allocation.setDeliveryItemId(line.getId().toString());
        allocation.setFinishedGoodsBatchId(fgId);
        allocation.setBatchNumber(fgId);
        allocation.setAllocatedQty(new BigDecimal(quantity));
        allocation.setUnit(unit);
        em.persist(allocation);
        return allocation;
    }

    private static String url() {
        return DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
    }

    private static String password() {
        return System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", "");
    }

    private static void schemaSql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection(url(), System.getenv("CRETAS_WORKFLOW_PG_USER"), password());
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
