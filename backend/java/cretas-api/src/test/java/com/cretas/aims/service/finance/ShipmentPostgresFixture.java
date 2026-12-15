package com.cretas.aims.service.finance;

import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.integration.DisposablePostgresTargetGuard;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.inventory.ReturnedGoodsCostResolver;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan("com.cretas.aims.entity")
@EnableJpaRepositories("com.cretas.aims.repository")
@Import({ShipmentSkuMarginService.class, ShipmentNetRevenueService.class, SalesReturnCostService.class,
        com.cretas.aims.service.production.PendingProductionCost.class,
        ReturnedGoodsCostResolver.class, UnitContractServiceImpl.class})
abstract class ShipmentPostgresFixture {
    static final String F = "F-GP-BASIS";
    static final String OTHER = "F-GP-BASIS-OTHER";
    static final LocalDate START = LocalDate.of(2026, 11, 1);
    static final LocalDate END = START.plusDays(14);

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        String url = DisposablePostgresTargetGuard.requireSafeUrl(System.getenv("CRETAS_WORKFLOW_PG_URL"));
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_USER", "cretas_ci"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("CRETAS_WORKFLOW_PG_PASSWORD", ""));
        registry.add("spring.datasource.hikari.data-source-properties.stringtype", () -> "unspecified");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.dialect", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "create");
        registry.add("spring.flyway.enabled", () -> "false");
        registry.add("spring.sql.init.mode", () -> "never");
    }

    @Autowired EntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired FactorySettingsRepository settings;
    @Autowired UserRepository users;
    @Autowired ShipmentSkuMarginService service;
    @MockBean IncomeStatementService incomeStatements;

    @BeforeEach
    void requirePostgres() {
        assertThat(jdbc.queryForObject("SELECT version()", String.class)).startsWith("PostgreSQL");
    }

    Tenant tenant(String id) {
        Factory factory = new Factory();
        factory.setId(id);
        factory.setName(id);
        em.persist(factory);
        User user = new User();
        user.setFactoryId(id);
        user.setUsername(id);
        user.setPasswordHash("unused");
        user.setRoleCode("finance_manager");
        em.persist(user);
        Customer customer = new Customer();
        customer.setFactoryId(id);
        customer.setId(id + "-customer");
        customer.setCode("C1");
        customer.setCustomerCode("C1");
        customer.setName("测试客户");
        customer.setCreatedBy(user.getId());
        em.persist(customer);
        ProductType product = new ProductType();
        product.setFactoryId(id);
        product.setId(id + "-sku");
        product.setCode("SKU1");
        product.setName("测试成品");
        product.setUnit("盒");
        product.setCreatedBy(user.getId());
        em.persist(product);
        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setId(id + "-warehouse");
        warehouse.setFactoryId(id);
        warehouse.setCode("WH-FG");
        warehouse.setName("测试成品仓");
        warehouse.setType(FactoryWarehouse.WarehouseType.FINISHED);
        em.persist(warehouse);
        var tenant = new Tenant(id, user, customer.getId(), product.getId(), id + "-batch-B1");
        batch(tenant, "B1", "6");
        return tenant;
    }

    SalesOrder order(Tenant tenant, String suffix, String value, String discount) {
        var order = new SalesOrder();
        order.setId(tenant.id() + "-" + suffix);
        order.setFactoryId(tenant.id());
        order.setOrderNumber(suffix);
        order.setCustomerId(tenant.customer());
        order.setCreatedBy(tenant.user().getId());
        order.setOrderDate(START.minusDays(7));
        order.setTotalAmount(new BigDecimal(value));
        order.setDiscountAmount(new BigDecimal(discount));
        order.setStatus(SalesOrderStatus.PARTIAL_DELIVERED);
        em.persist(order);
        return order;
    }

    SalesOrderItem orderItem(Tenant tenant, SalesOrder order, String qty, String price) {
        var item = new SalesOrderItem();
        item.setSalesOrderId(order.getId());
        item.setProductTypeId(tenant.product());
        item.setQuantity(new BigDecimal(qty));
        item.setUnitPrice(new BigDecimal(price));
        item.setUnit("盒");
        em.persist(item);
        return item;
    }

    SalesDeliveryRecord shipment(Tenant tenant, SalesOrder order, String suffix, LocalDate date,
                                         SalesOrderItem sourceLine, String qty, String price) {
        return shipment(tenant, order, suffix, date, sourceLine, qty, price, tenant.batch());
    }

    SalesDeliveryRecord shipment(Tenant tenant, SalesOrder order, String suffix, LocalDate date,
                                         SalesOrderItem sourceLine, String qty, String price, String sourceBatchId) {
        var record = new SalesDeliveryRecord();
        record.setId(tenant.id() + "-delivery-" + suffix);
        record.setFactoryId(tenant.id());
        record.setSalesOrderId(order.getId());
        record.setCustomerId(tenant.customer());
        record.setDeliveryNumber(suffix);
        record.setDeliveryDate(date);
        record.setShippedBy(tenant.user().getId());
        record.setStatus(SalesDeliveryStatus.SHIPPED);
        em.persist(record);
        shipmentLine(tenant, record, sourceLine, qty, price, sourceBatchId);
        return record;
    }

    void shipmentLine(Tenant tenant, SalesDeliveryRecord record, SalesOrderItem sourceLine, String qty,
                              String price, String sourceBatchId) {
        var line = new SalesDeliveryItem();
        line.setDeliveryRecordId(record.getId());
        line.setSalesOrderItemId(sourceLine.getId());
        line.setProductTypeId(tenant.product());
        line.setUnit("盒");
        line.setDeliveredQuantity(new BigDecimal(qty));
        line.setUnitPrice(new BigDecimal(price));
        em.persist(line);
        var edge = new BatchLineageEdge();
        edge.setFactoryId(tenant.id());
        edge.setSourceType("FINISHED_BATCH");
        edge.setSourceId(sourceBatchId);
        edge.setTargetType("SHIPMENT_RECORD");
        edge.setTargetId(record.getId());
        edge.setEdgeType("FINISHED_TO_SHIPMENT");
        edge.setUnit("盒");
        edge.setEventTime(record.getDeliveryDate().atStartOfDay());
        edge.setQuantityUsed(line.getDeliveredQuantity());
        edge.setMeta(Map.of("shipmentCarrier", "SALES_DELIVERY_RECORD", "deliveryItemId", line.getId(),
                "origin", "SALES_DELIVERY_SHIPMENT"));
        em.persist(edge);
    }

    FinishedGoodsBatch batch(Tenant tenant, String suffix, String unitCost) {
        var batch = new FinishedGoodsBatch();
        batch.setId(tenant.id() + "-batch-" + suffix);
        batch.setFactoryId(tenant.id());
        batch.setProductTypeId(tenant.product());
        batch.setBatchNumber(suffix);
        batch.setWarehouseId(tenant.id() + "-warehouse");
        batch.setUnit("盒");
        batch.setProducedQuantity(new BigDecimal("100"));
        batch.setUnitCost(new BigDecimal(unitCost));
        batch.setStatus("AVAILABLE");
        em.persist(batch);
        return batch;
    }

    void flush() {
        em.flush();
        em.clear();
    }

    record Tenant(String id, User user, String customer, String product, String batch) {}
}
