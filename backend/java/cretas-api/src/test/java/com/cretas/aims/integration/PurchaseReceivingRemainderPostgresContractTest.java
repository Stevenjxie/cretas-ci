package com.cretas.aims.integration;

import com.cretas.aims.dto.inventory.CreateReceiveRecordRequest;
import com.cretas.aims.entity.Attachment;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.PurchaseOrderItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.AttachmentRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderItemRepository;
import com.cretas.aims.repository.inventory.PurchaseOrderRepository;
import com.cretas.aims.repository.inventory.PurchaseReceiveRecordRepository;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.inventory.OverReceiveLimit;
import com.cretas.aims.service.inventory.PurchaseOverReceivePolicy;
import com.cretas.aims.service.inventory.TradeJpaFixtures;
import com.cretas.aims.service.inventory.impl.PurchaseServiceImpl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan.Filter;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = PurchaseReceivingRemainderPostgresContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create",
                "spring.sql.init.mode=never", "spring.jpa.database-platform=org.hibernate.dialect.PostgreSQLDialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
                "management.endpoint.health.validate-group-membership=false"})
@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches = "true")
class PurchaseReceivingRemainderPostgresContractTest {
    private static final String SCHEMA = "po_remainder_" + UUID.randomUUID().toString().replace("-", "");

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan("com.cretas.aims.entity")
    @EnableJpaRepositories(basePackages = "com.cretas.aims.repository", includeFilters = @Filter(
            type = FilterType.REGEX, pattern = ".*\\.(FactorySettingsRepository|PurchaseOrderRepository"
            + "|PurchaseOrderItemRepository|PurchaseReceiveRecordRepository|SupplierRepository"
            + "|RawMaterialTypeRepository|MaterialBatchRepository)"))
    @Import(PurchaseOverReceivePolicy.class)
    static class Runtime {
        @Bean HibernatePropertiesCustomizer narrowSchema() {
            return FactoryShortageConfigPostgresContractTest.Runtime.createOnly(Set.of(
                    "factories", "users", "factory_settings", "suppliers", "raw_material_types",
                    "purchase_orders", "purchase_order_items", "purchase_receive_records",
                    "purchase_receive_items", "material_batches", "material_batch_adjustments",
                    "material_consumptions", "production_plan_batch_usages"));
        }
    }

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) throws Exception {
        schemaSql("CREATE SCHEMA " + SCHEMA);
        registry.add("spring.datasource.url", () -> url() + "?currentSchema=" + SCHEMA + "&stringtype=unspecified");
        registry.add("spring.datasource.username", () -> System.getenv("CRETAS_WORKFLOW_PG_USER"));
        registry.add("spring.datasource.password", PurchaseReceivingRemainderPostgresContractTest::password);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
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

    @AfterAll static void cleanup() throws Exception {
        schemaSql("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
    }

    @Autowired EntityManager em;
    @Autowired TransactionTemplate tx;
    @Autowired JdbcTemplate jdbc;
    private final AttachmentRepository attachments = mock(AttachmentRepository.class);
    private PurchaseServiceImpl purchase;
    private Long actor;
    private Long lineId;
    private final String factory = "F" + UUID.randomUUID().toString().substring(0, 8);
    private final String order = "PO-" + factory;
    private final String supplier = "S-" + factory;
    private final String material = "M-" + factory;

    @BeforeEach
    void setup(@Autowired PurchaseOrderRepository orders, @Autowired PurchaseOrderItemRepository items,
               @Autowired PurchaseReceiveRecordRepository receipts, @Autowired SupplierRepository suppliers,
               @Autowired RawMaterialTypeRepository materials, @Autowired MaterialBatchRepository batches,
               @Autowired PurchaseOverReceivePolicy policy, @Autowired ApplicationEventPublisher events) {
        purchase = new PurchaseServiceImpl(orders, items, receipts, suppliers, materials, batches,
                null, mock(ArApService.class), events, mock(MaterialBatchService.class));
        ReflectionTestUtils.setField(purchase, "overReceivePolicy", policy);
        ReflectionTestUtils.setField(purchase, "attachmentRepository", attachments);
    }

    @Test
    void zeroRateRejectsNineThenConfirmsEightOnlyOnce() {
        exercise("0", 8);
    }

    @Test
    void tenPercentAllowsExactlyTwentyTwoKgCumulative() {
        exercise("0.10", 10);
    }

    private void exercise(String rate, int remainderToLimit) {
        seedOrder(rate);
        String first = draft(12);
        confirm(first);
        int limit = 12 + remainderToLimit;
        assertState(12, limit, first);

        assertThatExceptionOfType(BusinessException.class).isThrownBy(() -> draft(remainderToLimit + 1))
                .withMessageContaining("超出可入库上限")
                .satisfies(e -> assertThat(e.getCode()).isEqualTo(409));
        assertState(12, limit, first);

        String last = draft(remainderToLimit);
        confirm(last);
        assertState(limit, limit, first, last);
        // Double submit the identical confirmation in a new transaction after commit.
        assertThatExceptionOfType(BusinessException.class).isThrownBy(() -> confirm(last))
                .withMessageContaining("只有草稿或待质检状态")
                .satisfies(e -> assertThat(e.getCode()).isEqualTo(409));
        assertState(limit, limit, first, last);
    }

    private void seedOrder(String rate) {
        tx.executeWithoutResult(status -> {
            actor = TradeJpaFixtures.createFactoryUser(em, factory);
            TradeJpaFixtures.createSupplier(em, factory, actor, supplier, "供应商");
            TradeJpaFixtures.createMaterial(em, factory, material);
            em.persist(FactorySettings.builder().factoryId(factory)
                    .inventorySettings("{\"purchaseOverReceiveRate\":" + rate + "}").build());
            var po = new PurchaseOrder();
            po.setId(order);
            po.setOrderNumber(order);
            po.setFactoryId(factory);
            po.setSupplierId(supplier);
            po.setCreatedBy(actor);
            po.setOrderDate(LocalDate.now());
            po.setStatus(PurchaseOrderStatus.FINANCE_APPROVED);
            em.persist(po);
            var line = new PurchaseOrderItem();
            line.setPurchaseOrderId(order);
            line.setMaterialTypeId(material);
            line.setMaterialName("盐");
            line.setUnit("kg");
            line.setPriceUnit("kg");
            line.setUnitPrice(BigDecimal.ONE);
            line.setQuantity(BigDecimal.valueOf(20));
            em.persist(line);
            em.flush();
            lineId = line.getId();
        });
    }

    private String draft(int kg) {
        var line = new CreateReceiveRecordRequest.ReceiveItemDTO();
        line.setPurchaseOrderItemId(lineId);
        line.setMaterialTypeId(material);
        line.setMaterialName("盐");
        line.setUnit("kg");
        line.setReceivedQuantity(BigDecimal.valueOf(kg));
        var request = new CreateReceiveRecordRequest();
        request.setPurchaseOrderId(order);
        request.setSupplierId(supplier);
        request.setReceiveDate(LocalDate.now());
        request.setWarehouseId("WH-" + factory);
        request.setItems(List.of(line));
        String id = tx.execute(status -> purchase.createReceiveRecord(factory, request, actor).getId());
        when(attachments.countByFactoryIdAndEntityTypeAndEntityId(
                factory, Attachment.EntityType.PURCHASE_RECEIPT, id)).thenReturn(1L);
        return id;
    }

    private void confirm(String id) {
        tx.executeWithoutResult(status -> purchase.confirmReceive(factory, id, actor));
    }

    private void assertState(int received, int limit, String... ids) {
        var detail = tx.execute(status -> purchase.getCumulativeReceived(factory, order));
        assertThat(detail.get("overReceiveLimitSource")).isEqualTo(OverReceiveLimit.SOURCE_FACTORY_SETTINGS);
        assertThat((BigDecimal) detail.get("plannedTotal")).isEqualByComparingTo("20");
        assertThat((BigDecimal) detail.get("maxReceivableTotal")).isEqualByComparingTo(BigDecimal.valueOf(limit));
        assertThat((BigDecimal) detail.get("cumulativeReceived")).isEqualByComparingTo(BigDecimal.valueOf(received));
        assertThat(jdbc.queryForList("select id from purchase_receive_records where factory_id=? and purchase_order_id=?",
                String.class, factory, order)).containsExactlyInAnyOrder(ids);
        assertThat(jdbc.queryForList("select source_doc_id from material_batches where factory_id=?",
                String.class, factory)).containsExactlyInAnyOrder(ids);
        assertThat(jdbc.queryForObject("""
                select sum(b.receipt_quantity) from material_batches b
                join purchase_receive_items i on i.material_batch_id=b.id
                join purchase_receive_records r on r.id=i.receive_record_id and r.id=b.source_doc_id
                where r.factory_id=? and r.purchase_order_id=? and r.status='CONFIRMED'
                  and i.purchase_order_item_id=? and b.quantity_unit='kg' and b.source_doc_type='PURCHASE_RECEIVE'
                """, BigDecimal.class, factory, order, lineId)).isEqualByComparingTo(BigDecimal.valueOf(received));
    }
}
