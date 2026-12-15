package com.cretas.aims.service.inventory;

import com.cretas.aims.dto.inventory.ClosePurchaseReceivingTaskRequest;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.enums.PurchaseReceiveStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.entity.inventory.PurchaseReceiveItem;
import com.cretas.aims.entity.inventory.PurchaseReceiveRecord;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.inventory.PurchaseReceiveRecordRepository;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.inventory.impl.PurchaseServiceImpl;
import com.cretas.aims.testutil.FactoryCatalogJpaFixtures;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

@DataJpaTest(showSql = false, properties = {"spring.jpa.hibernate.ddl-auto=create",
        "spring.flyway.enabled=false", "spring.sql.init.mode=never"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class PurchaseReceiptCancellationPostgresContractTest extends TradeJpaQueryTestSupport {
    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired PurchaseOrderRepository orders;
    @Autowired PurchaseOrderItemRepository lines;
    @Autowired PurchaseReceiveRecordRepository receipts;
    private final ArApService finance = mock(ArApService.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private PurchaseServiceImpl service;
    private Long owner;

    @BeforeEach
    void migrateExistingDraft() throws IOException {
        jdbc.execute("""
                ALTER TABLE purchase_receive_records ADD CONSTRAINT ck_prr_status
                CHECK (status IN ('DRAFT','PENDING_QC','CONFIRMED','REJECTED'))
                """);
        owner = FactoryCatalogJpaFixtures.seed(em).first();
        var material = new RawMaterialType();
        material.setId("MAT-B099");
        material.setFactoryId("F006");
        material.setCreatedBy(owner);
        material.setCode("MAT-B099");
        material.setName("Flour");
        material.setUnit("kg");
        em.persist(material);
        var order = new PurchaseOrder();
        order.setId("PO-B099");
        order.setFactoryId("F006");
        order.setOrderNumber("PO-B099");
        order.setSupplierId("SUP-F006");
        order.setOrderDate(LocalDate.now());
        order.setCreatedBy(owner);
        order.setStatus(PurchaseOrderStatus.PARTIAL_RECEIVED);
        em.persist(order);
        var line = new PurchaseOrderItem();
        line.setPurchaseOrderId(order.getId());
        line.setMaterialTypeId(material.getId());
        line.setQuantity(BigDecimal.TEN);
        line.setReceivedQuantity(new BigDecimal("2"));
        line.setUnit("kg");
        line.setPriceUnit("kg");
        em.persist(line);
        receipt(line, "RCV-DRAFT", PurchaseReceiveStatus.DRAFT, "5");
        receipt(line, "RCV-CONFIRMED", PurchaseReceiveStatus.CONFIRMED, "2");
        flushAndClear();

        var migration = new ClassPathResource("db/flyway/V20261215_6760__purchase_receive_cancelled.sql");
        jdbc.execute(migration.getContentAsString(StandardCharsets.UTF_8));
        assertThat(jdbc.queryForObject("""
                SELECT convalidated FROM pg_constraint WHERE conname='ck_prr_status'
                AND conrelid='purchase_receive_records'::regclass
                """, Boolean.class)).isTrue();
        service = new PurchaseServiceImpl(orders, lines, receipts, null, null, null, null, finance, events, null);
        ReflectionTestUtils.setField(service, "overReceiveRate", new BigDecimal("0.30"));
    }

    private void receipt(PurchaseOrderItem line, String id, PurchaseReceiveStatus status, String qty) {
        var receipt = new PurchaseReceiveRecord();
        receipt.setId(id);
        receipt.setReceiveNumber(id);
        receipt.setFactoryId("F006");
        receipt.setSupplierId("SUP-F006");
        receipt.setPurchaseOrderId(line.getPurchaseOrderId());
        receipt.setReceiveDate(LocalDate.now());
        receipt.setReceivedBy(owner);
        receipt.setStatus(status);
        em.persist(receipt);
        var item = new PurchaseReceiveItem();
        item.setReceiveRecordId(id);
        item.setPurchaseOrderItemId(line.getId());
        item.setMaterialTypeId(line.getMaterialTypeId());
        item.setReceivedQuantity(new BigDecimal(qty));
        item.setUnit("kg");
        item.setPriceUnit("kg");
        em.persist(item);
    }

    @Test
    void voidReleasesOnlyTheDraftAndUnblocksShortClose() {
        var request = new ClosePurchaseReceivingTaskRequest();
        request.setReasonCode(ClosePurchaseReceivingTaskRequest.ReasonCode.SUPPLIER_SHORT_SHIPMENT);
        assertTask("5", "3");
        var blocked = assertThrows(BusinessException.class,
                () -> service.closeReceivingTask("F006", "PO-B099", request, owner));
        assertThat(blocked.getErrorCode()).isEqualTo("PURCHASE_RECEIVING_ACTIVE_RECEIPT");
        service.cancelReceive("F006", "RCV-DRAFT", owner);
        flushAndClear();
        assertThat(receipts.findById("RCV-DRAFT").orElseThrow().getStatus()).isEqualTo(PurchaseReceiveStatus.CANCELLED);
        assertTask("0", "8");
        assertThat(service.getOrderReceiveSequence("F006", "PO-B099")).singleElement().satisfies(row -> {
            assertThat(row.get("seq")).isEqualTo(1);
            assertThat(row.get("receiveId")).isEqualTo("RCV-CONFIRMED");
            assertThat((BigDecimal) row.get("totalQuantity")).isEqualByComparingTo("2");
        });
        assertThat(service.closeReceivingTask("F006", "PO-B099", request, owner)).isEqualTo(PurchaseOrderStatus.CLOSED);
        flushAndClear();
        assertThat(orders.findById("PO-B099").orElseThrow().getStatus()).isEqualTo(PurchaseOrderStatus.CLOSED);
    }

    @Test
    void confirmedReceiptCannotBeVoided() {
        var error = assertThrows(BusinessException.class, () -> service.cancelReceive("F006", "RCV-CONFIRMED", owner));
        assertThat(error.getCode()).isEqualTo(409);
        assertThat(error.getErrorCode()).isEqualTo("PURCHASE_RECEIPT_NOT_CANCELLABLE");
        flushAndClear();
        assertThat(receipts.findById("RCV-CONFIRMED").orElseThrow().getStatus()).isEqualTo(PurchaseReceiveStatus.CONFIRMED);
    }

    @Test
    void voidDoesNotPostStockOrPayables() {
        assertNoPostings();
        service.cancelReceive("F006", "RCV-DRAFT", owner);
        flushAndClear();
        assertThat(jdbc.queryForObject("SELECT status FROM purchase_receive_records WHERE id='RCV-DRAFT'",
                String.class)).isEqualTo("CANCELLED");
        assertNoPostings();
        verifyNoInteractions(finance, events);
    }

    private void assertNoPostings() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM material_batches", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_transactions", Long.class)).isZero();
    }

    private void assertTask(String allocated, String remaining) {
        var tasks = service.getPendingReceivingTasks("F006", "PO-B099", null);
        assertThat(tasks).singleElement().satisfies(task -> assertThat(task.getItems()).singleElement().satisfies(line -> {
            assertThat(line.getReceivedQuantity()).isEqualByComparingTo("2");
            assertThat(line.getActiveDraftAllocatedQuantity()).isEqualByComparingTo(allocated);
            assertThat(line.getRemainingReceivableQuantity()).isEqualByComparingTo(remaining);
        }));
    }

    private void flushAndClear() {
        em.flush();
        em.clear();
    }
}
