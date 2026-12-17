package com.cretas.aims.integration;

import com.cretas.aims.dto.inventory.CreateDeliveryRequest;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.canvas.ThresholdCategory;
import com.cretas.aims.entity.canvas.ThresholdValueType;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.quality.QcReleaseRecord;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.inventory.impl.SalesServiceImpl;
import com.cretas.aims.service.quality.release.MaterialBatchHoldService;
import com.cretas.aims.service.quality.release.QcReleaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.cretas.aims.service.canvas.ThresholdKeys.SALES_DELIVERY_OVER_SHIP_RATE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

@SpringBootTest(classes = MaterialBatchHoldPostgresRepositoryQueryValidationTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "management.endpoint.health.validate-group-membership=false",
        "spring.datasource.hikari.data-source-properties.stringtype=unspecified"
})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class DisciplineBatchPostgresContractTest {
    private static final String FACTORY = "QA-DISC";
    private static final Long USER = 7105L;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        MaterialBatchHoldPostgresRepositoryQueryValidationTest.database(registry);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired MaterialBatchRepository batches;
    @Autowired MaterialBatchHoldService holds;
    @Autowired QcReleaseService releases;
    @Autowired CustomerRepository customers;
    @Autowired SalesOrderRepository orders;
    @Autowired SalesOrderItemRepository lines;
    @Autowired SalesDeliveryRecordRepository deliveries;
    @Autowired FactoryThresholdRepository thresholds;
    @Autowired ThresholdResolverService resolver;

    @BeforeEach
    void isolateFixtures() {
        // Omit unrelated factory, user and product masters in this disposable schema.
        jdbc.execute("""
                DO $$ DECLARE r record; BEGIN
                  FOR r IN SELECT conrelid::regclass AS t, conname FROM pg_constraint
                    WHERE contype = 'f' AND connamespace = current_schema()::regnamespace
                    AND conrelid::regclass::text IN ('material_batches','customers','sales_orders',
                        'sales_order_items','sales_delivery_items','sales_delivery_records','factory_thresholds')
                  LOOP EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', r.t, r.conname); END LOOP;
                END $$
                """);
    }

    @Test
    void releaseRestoresFrozenStockAndRejectsReplay() {
        String number = "DISC-" + UUID.randomUUID().toString().substring(0, 8);
        MaterialBatch batch = new MaterialBatch();
        batch.setId("MB-" + number);
        batch.setFactoryId(FACTORY);
        batch.setBatchNumber(number);
        batch.setMaterialTypeId("RAW-DISC");
        batch.setReceiptDate(LocalDate.now());
        batch.setWarehouseId("WH-LOG");
        batch.setReceiptQuantity(new BigDecimal("50"));
        batch.setUsedQuantity(new BigDecimal("7"));
        batch.setReservedQuantity(new BigDecimal("3"));
        batch.setQuantityUnit("kg");
        batch.setStatus(MaterialBatchStatus.FROZEN);
        batch.setSourceDocType("PURCHASE_RECEIVE");
        batch.setCreatedBy(USER);
        batch.setNotes("original");
        String id = batches.saveAndFlush(batch).getId();
        var before = stock(id);
        assertThat(before).containsEntry("status", "FROZEN").containsEntry("hold_prior_status", null);

        assertThat(holds.freeze(FACTORY, number, "review", USER).held()).isTrue();
        var held = stock(id);
        assertThat(held).containsEntry("status", "INSPECTING").containsEntry("hold_prior_status", "FROZEN");
        String audit = (String) held.get("notes");
        assertThat(audit).startsWith("original\n").contains("[FREEZE by user=7105] review (prev=FROZEN)");
        // Audit history survives release. Only status and the prior-status marker are temporary.
        before.put("notes", audit);
        var expectedHold = new java.util.LinkedHashMap<>(before);
        expectedHold.put("status", "INSPECTING");
        expectedHold.put("hold_prior_status", "FROZEN");
        assertThat(held).isEqualTo(expectedHold);

        var command = new QcReleaseService.DecisionCommand(
                QcReleaseRecord.TargetType.RAW_MATERIAL_BATCH, id, "RELEASED", "checked");
        releases.decide(FACTORY, command, USER, "QA");
        assertThat(stock(id)).isEqualTo(before);
        var released = jdbc.queryForMap("select * from material_batches where id=?", id);
        assertSingleRelease(id);

        BusinessException replay = assertThrows(BusinessException.class,
                () -> releases.decide(FACTORY, command, USER, "QA"));
        assertThat(replay.getErrorCode()).isEqualTo("QC_RELEASE_NOT_PENDING");
        assertThat(jdbc.queryForMap("select * from material_batches where id=?", id)).isEqualTo(released);
        assertSingleRelease(id);
    }

    private Map<String, Object> stock(String id) {
        return jdbc.queryForMap("select status, hold_prior_status, receipt_quantity, original_receipt_quantity, "
                + "used_quantity, reserved_quantity, quantity_unit, notes from material_batches where id=?", id);
    }

    private void assertSingleRelease(String id) {
        assertThat(jdbc.queryForList("select to_status from material_batch_releases where material_batch_id=?",
                String.class, id)).containsExactly("FROZEN");
        assertThat(jdbc.queryForObject("select count(*) from qc_release_records where target_id=?", Long.class, id))
                .isEqualTo(1L);
    }

    @Test
    void disablingFactoryCapAllowsSameOverLimitDeliveryInFull() {
        Customer customer = new Customer();
        customer.setId("C-DISC");
        customer.setCode("C-DISC");
        customer.setCustomerCode("C-DISC");
        customer.setName("QA");
        customer.setFactoryId(FACTORY);
        customer.setCreatedBy(USER);
        customers.saveAndFlush(customer);

        SalesOrder order = new SalesOrder();
        order.setId("SO-DISC");
        order.setFactoryId(FACTORY);
        order.setOrderNumber("SO-DISC");
        order.setCustomerId(customer.getId());
        order.setOrderDate(LocalDate.now());
        order.setStatus(SalesOrderStatus.CONFIRMED);
        order.setCreatedBy(USER);
        orders.saveAndFlush(order);
        SalesOrderItem line = new SalesOrderItem();
        line.setSalesOrderId(order.getId());
        line.setProductTypeId("FG-DISC");
        line.setQuantity(BigDecimal.TEN);
        line.setUnit("kg");
        Long lineId = lines.saveAndFlush(line).getId();

        var item = new CreateDeliveryRequest.DeliveryItemDTO();
        item.setSalesOrderItemId(lineId);
        item.setProductTypeId(line.getProductTypeId());
        item.setProductName("QA");
        item.setUnit(line.getUnit());
        item.setDeliveredQuantity(new BigDecimal("15"));
        item.setUnitPrice(BigDecimal.ONE);
        var request = new CreateDeliveryRequest();
        request.setSalesOrderId(order.getId());
        request.setCustomerId(customer.getId());
        request.setDeliveryAddress("QA");
        request.setDeliveryDate(LocalDate.now());
        request.setItems(List.of(item));

        // No global threshold or ops property fallback. Each call commits or rolls back independently.
        var sales = new SalesServiceImpl(orders, lines, deliveries, null, customers, null, null, null);
        ReflectionTestUtils.setField(sales, "thresholdResolverService", resolver);
        FactoryThreshold cap = thresholds.saveAndFlush(FactoryThreshold.builder()
                .factoryId(FACTORY).thresholdKey(SALES_DELIVERY_OVER_SHIP_RATE)
                .category(ThresholdCategory.SALES).valueType(ThresholdValueType.DECIMAL)
                .thresholdValue("0.10").defaultValue("0.10").enabled(true).build());
        resolver.invalidate(FACTORY, SALES_DELIVERY_OVER_SHIP_RATE);
        assertDeliveryCounts(0);
        BusinessException blocked = assertThrows(BusinessException.class,
                () -> tx.execute(status -> sales.createDeliveryRecord(FACTORY, request, USER)));
        assertThat(blocked.getCode()).isEqualTo(409);
        assertThat(blocked.getErrorCode()).isEqualTo("DELIVERY_QUANTITY_EXCEEDS_REMAINING");
        assertThat(blocked.getMessage()).contains("10%", "超发最多还能安排 11");
        assertDeliveryCounts(0);

        cap.setEnabled(false);
        thresholds.saveAndFlush(cap);
        resolver.invalidate(FACTORY, SALES_DELIVERY_OVER_SHIP_RATE);
        var saved = assertDoesNotThrow(() -> tx.execute(status -> sales.createDeliveryRecord(FACTORY, request, USER)),
                "Disabled factory cap must allow the same delivery");
        assertDeliveryCounts(1);
        assertThat(jdbc.queryForObject("select delivered_quantity from sales_delivery_items "
                + "where delivery_record_id=? and sales_order_item_id=?", BigDecimal.class, saved.getId(), lineId))
                .isEqualByComparingTo("15");
    }

    private void assertDeliveryCounts(int expected) {
        assertThat(jdbc.queryForObject("select count(*) from sales_delivery_records", Integer.class)).isEqualTo(expected);
        assertThat(jdbc.queryForObject("select count(*) from sales_delivery_items", Integer.class)).isEqualTo(expected);
    }
}
