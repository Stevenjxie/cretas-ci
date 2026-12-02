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

    /**
     * 原料 / 在制批次现在的库存是不是全部来自「退样记回隔离」(QC-B290 N3-R2 F-2, Steve 12-01 定 B)。
     * 从最新流水往回找最近一笔「冲销前余额 ≤ 0」的冲销 (退样把已用完的批次记回来, 即隔离的起点), 它必须带
     * 「退样记回隔离」标记 (退样当时判定, B-1); 把它及之后各笔流水带来的余额变化加总, {@code availableBefore}
     * 不超过这个总数 = 这批现有的量全是退回隔离的样品。报损审批据此在退回量全部报损后把批次转为报废终态, 放行下游;
     * 别的原因的不良品 (没有带标记的冲销) 不受影响。
     */
    public static boolean stockIsReturnedSampleOnly(QcSampleStockMovementRepository repository, String factoryId,
                                                    String batchId, BigDecimal availableBefore) {
        if (repository == null || availableBefore == null) {
            return false;
        }
        BigDecimal gained = BigDecimal.ZERO;
        for (var m : repository.findByFactoryIdAndStockTypeAndStockIdOrderByOccurredAtDescIdDesc(
                factoryId, StockType.MATERIAL_BATCH, batchId)) {
            if (m.getBalanceBefore() == null || m.getBalanceAfter() == null) {
                return false; // 余额没记全, 认不出来就不当退样隔离
            }
            gained = gained.add(m.getBalanceAfter().subtract(m.getBalanceBefore()));
            if (com.cretas.aims.entity.quality.QcSampleStockMovement.REVERSAL.equals(m.getMovementType())
                    && m.getBalanceBefore().signum() <= 0) {
                // N3-R2 B-1: 只认退样当时判成隔离、打了标记的那一笔。没标记 = 那次退样恢复成了可用,
                // 之后变成不良品是别的原因 (AI 判拒收 / 改状态), 不当退样隔离。
                return Boolean.TRUE.equals(m.getReturnQuarantined()) && availableBefore.compareTo(gained) <= 0;
            }
        }
        return false;
    }

    /** 仅有抽样净额时保留 material_batches.used_quantity 的六位小数。 */
    public static BigDecimal materialUsedQuantity(BigDecimal used, BigDecimal sampled) {
        return used.setScale(sampled.signum() > 0 ? 6 : 2, RoundingMode.HALF_UP);
    }
}
