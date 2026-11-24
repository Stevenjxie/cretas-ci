package com.cretas.aims.service.quality.sample;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.quality.QcSampleStockMovementRepository;
import com.cretas.aims.service.unit.UnitDisplayNames;
import jakarta.persistence.EntityManager;
import org.hibernate.query.NativeQuery;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 抽样消耗净额，以及原料和在制批次写入时的锁、精度规则。 */
public final class QcSampleNet {

    private QcSampleNet() {}

    /** 原料 / 在制批次的抽样净额; 仓储没装配 (手工构造的单测) 或没有流水 = 0。 */
    public static BigDecimal ofMaterial(QcSampleStockMovementRepository repository, String factoryId, String batchId) {
        BigDecimal net = repository == null ? null : repository.netConsumed(factoryId, StockType.MATERIAL_BATCH, batchId);
        return net == null ? BigDecimal.ZERO : net;
    }

    /** 与抽样扣减拿同一把批次锁，并重读，防止使用会话里已经加载的旧余额。 */
    public static void lockMaterial(EntityManager entityManager, String factoryId, MaterialBatch batch) {
        if (entityManager == null) {
            return; // 仅手工构造的单测没有 JPA 会话
        }
        // Hibernate 可能先读实体再补锁 (follow-on locking)，所以只用原生 SQL 锁 id，成功后再刷新实体。
        if (entityManager.createNativeQuery("""
                SELECT id FROM material_batches
                WHERE id = :id AND factory_id = :factoryId AND deleted_at IS NULL
                FOR UPDATE
                """).unwrap(NativeQuery.class).addSynchronizedEntityClass(MaterialBatch.class)
                .setParameter("id", batch.getId()).setParameter("factoryId", factoryId)
                .getResultList().isEmpty()) {
            throw new BusinessException(409, "批次 " + batch.getBatchNumber() + " 已不存在")
                    .withHint("请刷新库存列表后重新选择批次");
        }
        entityManager.refresh(batch);
    }

    /** 调用方已锁住在制批次。用流水净额判断，避免盘点后的已用量掩盖抽样。 */
    public static void assertNoOutstandingMaterial(QcSampleStockMovementRepository repository,
                                                   String factoryId, MaterialBatch batch) {
        BigDecimal sampled = ofMaterial(repository, factoryId, batch.getId());
        if (sampled.signum() > 0) {
            throw new BusinessException(409, "在制批次 " + batch.getBatchNumber() + " 已有抽样消耗 "
                    + sampled.stripTrailingZeros().toPlainString() + UnitDisplayNames.display(batch.getQuantityUnit())
                    + "，样品没有冲销前不能修改或删除产出")
                    .withCode("QC_SAMPLE_OUTSTANDING")
                    .withHint("样品退回后请先冲销抽样记录。样品不能退回时请保留原产出")
                    .withSeverity("BLOCKING");
        }
    }

    /** 仅有抽样净额时保留 material_batches.used_quantity 的六位小数。 */
    public static BigDecimal materialUsedQuantity(BigDecimal used, BigDecimal sampled) {
        return used.setScale(sampled.signum() > 0 ? 6 : 2, RoundingMode.HALF_UP);
    }
}
