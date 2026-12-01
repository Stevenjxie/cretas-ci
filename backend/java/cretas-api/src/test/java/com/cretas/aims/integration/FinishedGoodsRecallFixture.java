package com.cretas.aims.integration;

import com.cretas.aims.entity.common.BusinessLink;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import jakarta.persistence.EntityManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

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
