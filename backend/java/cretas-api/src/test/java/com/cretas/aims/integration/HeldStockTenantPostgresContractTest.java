package com.cretas.aims.integration;

import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.CustomerStockFulfillmentMode;
import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialSupplyMode;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.enums.SalesProcessingMode;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryItemRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import com.cretas.aims.repository.inventory.SalesOrderItemRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.service.finance.ArApService;
import com.cretas.aims.service.finance.ProductionCostConsistency;
import com.cretas.aims.service.inventory.FgReservationLedgerService;
import com.cretas.aims.service.inventory.SalesOrderSuppliedMaterialRequirementService;
import com.cretas.aims.service.product.ProductPackagingSpecService;
import com.cretas.aims.service.sales.OperationalQuoteOrderGuard;
import com.cretas.aims.service.sales.SalesDeliveryBatchAllocationService;
import com.cretas.aims.service.warehouse.WarehouseLocationCatalog;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@SpringBootTest(classes = ShipmentPrefillPackagingMismatchTransactionContractTest.Runtime.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false", "spring.sql.init.mode=never", "spring.jpa.show-sql=false",
        "management.endpoint.health.validate-group-membership=false"
})
@ActiveProfiles("test")
class HeldStockTenantPostgresContractTest {

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        ShipmentPrefillPackagingMismatchTransactionContractTest.database(registry);
    }

    @MockBean WarehouseLocationCatalog locationCatalog;
    @MockBean SalesOrderSuppliedMaterialRequirementService suppliedMaterialRequirementService;
    @MockBean OperationalQuoteOrderGuard operationalQuoteOrderGuard;
    @MockBean ProductionCostConsistency productionCostConsistency;
    @MockBean ArApService arApService;
    @MockBean ProductPackagingSpecService productPackagingSpecService;
    @MockBean FgReservationLedgerService reservationLedgerService;

    @Autowired SalesDeliveryBatchAllocationService allocationService;
    @Autowired FactoryRepository factories;
    @Autowired UserRepository users;
    @Autowired CustomerRepository customers;
    @Autowired ProductTypeRepository productTypes;
    @Autowired FactoryWarehouseRepository warehouses;
    @Autowired SalesOrderRepository orders;
    @Autowired SalesOrderItemRepository orderItems;
    @Autowired SalesDeliveryRecordRepository deliveries;
    @Autowired SalesDeliveryItemRepository deliveryItems;
    @Autowired FinishedGoodsBatchRepository finishedGoods;

    @Test
    void foreignDeliveryLineCannotResolvePrestockedOrderOrExposeHeldBatch() {
        var b = seedLine(true, null);
        var a = seedLine(false, b.productId());
        var batch = pendingStock(b);
        when(reservationLedgerService.getActiveReservedForOrderAndBatch(b.orderId(), batch.getId()))
                .thenReturn(BigDecimal.ONE);

        // 同仓同产品，无订单时看不到客户货；只有 B 的预留订单能解释该批。
        assertThat(allocationService.heldStockReason(b.factoryId(), null, b.productId(), "WH-FG")).isEmpty();
        assertThat(allocationService.heldStockReason(b.factoryId(), b.itemId(), b.productId(), "WH-FG"))
                .singleElement().satisfies(notice -> {
                    assertThat(notice.batchId()).isEqualTo(batch.getId());
                    assertThat(notice.batchNumber()).isEqualTo(batch.getBatchNumber());
                    assertThat(notice.reason()).contains(batch.getBatchNumber());
                });

        assertThat(allocationService.heldStockReason(a.factoryId(), a.itemId(), a.productId(), "WH-FG")).isEmpty();
        // 外厂行与缺失行一样，不能进入外厂订单解析（会抛 403），也不能返回任何批次提示。
        assertThat(allocationService.heldStockReason(a.factoryId(), b.itemId(), a.productId(), "WH-FG")).isEmpty();
    }

    private record Line(String factoryId, String customerId, String warehouseId,
                        String productId, String orderId, String itemId) {}

    private Line seedLine(boolean prestocked, String productTypeId) {
        String factoryId = "HELD-" + UUID.randomUUID().toString().substring(0, 8);
        Factory factory = new Factory();
        factory.setId(factoryId);
        factory.setName("B864 shipment " + factoryId);
        factories.saveAndFlush(factory);

        User user = new User();
        user.setFactoryId(factoryId);
        user.setUsername("held-" + factoryId);
        user.setPasswordHash("$2a$10$dummyHashForTesting");
        user.setFullName("B864 销售");
        user.setIsActive(true);
        Long userId = users.saveAndFlush(user).getId();

        Customer customer = new Customer();
        customer.setFactoryId(factoryId);
        customer.setCode("CUST-" + factoryId);
        customer.setCustomerCode("CUST-" + factoryId);
        customer.setName("客户B864");
        customer.setIsActive(true);
        customer.setCreatedBy(userId);
        String customerId = customers.saveAndFlush(customer).getId();

        if (productTypeId == null) {
            ProductType product = new ProductType();
            product.setFactoryId(factoryId);
            product.setCode("PT-" + factoryId);
            product.setName("卤猪蹄");
            product.setUnit("box");
            product.setIsActive(true);
            product.setCreatedBy(userId);
            productTypeId = productTypes.saveAndFlush(product).getId();
        }

        FactoryWarehouse warehouse = new FactoryWarehouse();
        warehouse.setFactoryId(factoryId);
        warehouse.setCode("WH-FG");
        warehouse.setName("成品仓");
        warehouse.setType(FactoryWarehouse.WarehouseType.FINISHED);
        warehouse.setIsActive(true);
        String warehouseId = warehouses.saveAndFlush(warehouse).getId();

        SalesOrder order = new SalesOrder();
        order.setFactoryId(factoryId);
        order.setOrderNumber("SO-B864-" + UUID.randomUUID());
        order.setCustomerId(customerId);
        order.setOrderDate(LocalDate.now());
        order.setStatus(SalesOrderStatus.FINANCE_APPROVED);
        order.setProcessingMode(prestocked ? SalesProcessingMode.TOLL_PROCESSING : SalesProcessingMode.STANDARD_SALE);
        order.setMaterialSupplyMode(prestocked ? MaterialSupplyMode.CUSTOMER_SUPPLIED : MaterialSupplyMode.FACTORY_SUPPLIED);
        order.setCustomerStockFulfillmentMode(prestocked ? CustomerStockFulfillmentMode.PRESTOCKED
                : CustomerStockFulfillmentMode.ORDER_DRIVEN);
        order.setCreatedBy(userId);
        order = orders.saveAndFlush(order);

        SalesOrderItem orderItem = new SalesOrderItem();
        orderItem.setSalesOrderId(order.getId());
        orderItem.setProductTypeId(productTypeId);
        orderItem.setProductName("卤猪蹄");
        orderItem.setUnit("box");
        orderItem.setQuantity(BigDecimal.ONE);
        orderItem.setProcessingMode(order.getProcessingMode());
        orderItem.setMaterialSupplyMode(order.getMaterialSupplyMode());
        orderItem = orderItems.saveAndFlush(orderItem);

        SalesDeliveryRecord master = new SalesDeliveryRecord();
        master.setFactoryId(factoryId);
        master.setDeliveryNumber("DLV-B864-" + UUID.randomUUID().toString().substring(0, 8));
        master.setRecordRole("MASTER");
        master.setSalesOrderId(orderItem.getSalesOrderId());
        master.setCustomerId(customerId);
        master.setDeliveryDate(LocalDate.now());
        master.setDeliveryAddress("测试地址");
        master.setStatus(SalesDeliveryStatus.DRAFT);
        master.setShippedBy(userId);
        master.setTotalAmount(BigDecimal.ZERO);
        master = deliveries.saveAndFlush(master);

        SalesDeliveryItem masterItem = new SalesDeliveryItem();
        masterItem.setDeliveryRecordId(master.getId());
        masterItem.setSalesOrderItemId(orderItem.getId());
        masterItem.setProductTypeId(productTypeId);
        masterItem.setProductName("卤猪蹄");
        masterItem.setDeliveredQuantity(BigDecimal.ONE);
        masterItem.setUnit("box");
        Long itemId = deliveryItems.saveAndFlush(masterItem).getId();
        return new Line(factoryId, customerId, warehouseId, productTypeId, order.getId(), itemId.toString());
    }

    private FinishedGoodsBatch pendingStock(Line b) {
        FinishedGoodsBatch batch = new FinishedGoodsBatch();
        batch.setFactoryId(b.factoryId());
        batch.setBatchNumber("FG-PENDING-" + b.factoryId());
        batch.setProductTypeId(b.productId());
        batch.setWarehouseId(b.warehouseId());
        batch.setOwnership(InventoryOwnership.CUSTOMER_OWNED);
        batch.setOwnerCustomerId(b.customerId());
        batch.setStatus(FinishedGoodsBatch.Status.PENDING_INSPECTION);
        batch.setProducedQuantity(BigDecimal.ONE);
        batch.setShippedQuantity(BigDecimal.ZERO);
        batch.setReservedQuantity(BigDecimal.ONE);
        batch.setUnit("box");
        batch.setProductionDate(LocalDate.now());
        batch.setExpireDate(LocalDate.now().plusDays(30));
        return finishedGoods.saveAndFlush(batch);
    }
}
