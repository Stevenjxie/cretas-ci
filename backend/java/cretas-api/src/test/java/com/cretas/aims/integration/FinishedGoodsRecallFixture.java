package com.cretas.aims.integration;

import com.cretas.aims.dto.traceability.TraceabilityDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.common.BusinessLink;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.inventory.SalesDeliveryRecord;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.entity.inventory.SalesOrderItem;
import com.cretas.aims.entity.sales.SalesDeliveryItemBatchAllocation;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.TraceabilityService;
import com.cretas.aims.service.quality.FactoryRecallService;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.when;

final class FinishedGoodsRecallFixture {
    private FinishedGoodsRecallFixture() { }

    /** Store the same event and finished-goods link written by a lineage recall. */
    static void linkFrozenStock(EntityManager entityManager, String factoryId, String stockId) {
        RecallEvent event = RecallEvent.builder()
                .factoryId(factoryId).eventCode("RECALL-RESTORE-" + UUID.randomUUID())
                .triggerReason("验证召回成品恢复").affectedProductCategory("测试成品")
                .triggerTime(LocalDateTime.now()).triggeredByUserId(7000L).status("FROZEN")
                .build();
        entityManager.persist(event);

        BusinessLink link = new BusinessLink();
        link.setFactoryId(factoryId);
        link.setOwnerType("RECALL_EVENT");
        link.setOwnerId(event.getId().toString());
        link.setLinkType("produce");
        link.setTargetType("FINISHED_GOODS_BATCH");
        link.setTargetId(stockId);
        entityManager.persist(link);
    }

    /**
     * B325 F2: 真走 {@link FactoryRecallService#create} 的同号 (legacy) 冻结。夹具只补召回要求的证据:
     * 同号生产批、一张真实出货单 (分配到该成品批)、追溯里的同一出货行。返回召回事件 ID。
     */
    static long legacyRecallFreeze(TransactionTemplate transaction, EntityManager entityManager,
                                   TraceabilityService traceability, FactoryRecallService recall,
                                   FinishedGoodsBatch stock, BigDecimal shipped) {
        String factory = stock.getFactoryId();
        String tag = UUID.randomUUID().toString().substring(0, 8);
        String deliveryNumber = "B325-SALE-" + tag;
        Long productionId = transaction.execute(status -> {
            var production = new ProductionBatch();
            production.setFactoryId(factory);
            production.setBatchNumber(stock.getBatchNumber());
            production.setProductTypeId(stock.getProductTypeId());
            production.setProductName("召回冻结测试成品");
            production.setQuantity(BigDecimal.TEN);
            production.setUnit(stock.getUnit());
            production.setStatus(ProductionBatchStatus.COMPLETED);
            entityManager.persist(production);
            var user = new User();
            user.setFactoryId(factory);
            user.setUsername("b325-" + tag);
            user.setPasswordHash("unused-test-fixture");
            entityManager.persist(user);
            var customer = new Customer();
            customer.setFactoryId(factory);
            customer.setCode("B325-CUSTOMER-" + tag);
            customer.setCustomerCode(customer.getCode());
            customer.setName(customer.getCode());
            customer.setCreatedBy(user.getId());
            entityManager.persist(customer);
            var sale = new SalesOrder();
            sale.setFactoryId(factory);
            sale.setOrderNumber("B325-ORDER-" + tag);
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
            return production.getId();
        });
        when(traceability.getFullTrace(factory, stock.getBatchNumber())).thenReturn(
                TraceabilityDTO.FullTraceResponse.builder().shipments(List.of(TraceabilityDTO.ShipmentInfo.builder()
                        .shipmentNumber(deliveryNumber).quantity(shipped.doubleValue()).unit(stock.getUnit()).build()))
                        .build());
        return recall.create(factory, productionId, "B325 真实召回冻结", 7L).getId();
    }

    /** B325: 三个可售池的真实查询读数 (可用合计 / FEFO 出库候选 / 销售可预留候选)。 */
    record SellablePools(BigDecimal available, boolean fefo, boolean reservable) { }

    static SellablePools sellablePools(FinishedGoodsBatchRepository batches, FinishedGoodsBatch batch) {
        String factoryId = batch.getFactoryId();
        String productId = batch.getProductTypeId();
        if (batch.getWarehouseId() == null) {
            throw new AssertionError("可预留池按仓库过滤, 被测批次必须有仓库: " + batch.getId());
        }
        BigDecimal available = batches.sumAvailableQuantityByProductType(factoryId, productId);
        boolean fefo = batches.findAvailableBatches(factoryId, productId).stream()
                .anyMatch(row -> batch.getId().equals(row.getId()));
        boolean reservable = batches.findReservationCandidates(factoryId, List.of(productId),
                        List.of(batch.getWarehouseId()), false, "NO-GROUP", "COMPANY", "NO-CUSTOMER", "NO-ORDER")
                .stream().anyMatch(row -> batch.getId().equals(row.getId()));
        return new SellablePools(available, fefo, reservable);
    }
}
