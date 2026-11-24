package com.cretas.aims.integration;

import com.cretas.aims.entity.common.BusinessLink;
import com.cretas.aims.entity.foodsafety.RecallEvent;
import jakarta.persistence.EntityManager;

import java.time.LocalDateTime;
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
}
