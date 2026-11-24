package com.cretas.aims.repository.quality;

import com.cretas.aims.entity.quality.QcSampleConsumption.StockType;
import com.cretas.aims.entity.quality.QcSampleStockMovement;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface QcSampleStockMovementRepository extends JpaRepository<QcSampleStockMovement, Long> {

    Optional<QcSampleStockMovement> findByFactoryIdAndConsumptionIdAndMovementType(
            String factoryId, Long consumptionId, String movementType);

    List<QcSampleStockMovement> findByFactoryIdAndStockTypeAndStockIdOrderByOccurredAtDescIdDesc(
            String factoryId, StockType stockType, String stockId);

    /** 一个库存批次的抽样消耗净额 (已扣 − 已冲, ≥ 0); 没有流水返回 0。 */
    @Query("SELECT COALESCE(SUM(-m.quantity), 0) FROM QcSampleStockMovement m WHERE m.factoryId = :factoryId "
            + "AND m.stockType = :stockType AND m.stockId = :stockId")
    BigDecimal netConsumed(@Param("factoryId") String factoryId, @Param("stockType") StockType stockType,
                           @Param("stockId") String stockId);

    /** 一种原料在 [from, until) 内的抽样消耗净额 (只有原料流水带 materialTypeId)。 */
    @Query("SELECT COALESCE(SUM(-m.quantity), 0) FROM QcSampleStockMovement m WHERE m.factoryId = :factoryId "
            + "AND m.materialTypeId = :materialTypeId AND m.occurredAt >= :from AND m.occurredAt < :until")
    BigDecimal netConsumedByMaterial(@Param("factoryId") String factoryId,
                                     @Param("materialTypeId") String materialTypeId,
                                     @Param("from") LocalDateTime from, @Param("until") LocalDateTime until);

    /** 物料平衡单列: 按生产批次 + 库存形态 + 单位汇总净额。 */
    @Query("SELECT m.productionBatchId AS productionBatchId, m.stockType AS stockType, m.unit AS unit, "
            + "SUM(-m.quantity) AS quantity FROM QcSampleStockMovement m WHERE m.factoryId = :factoryId "
            + "AND m.productionBatchId IN :productionBatchIds "
            + "GROUP BY m.productionBatchId, m.stockType, m.unit HAVING SUM(-m.quantity) <> 0 "
            + "ORDER BY m.productionBatchId, m.stockType, m.unit")
    List<BatchNet> netByProductionBatch(@Param("factoryId") String factoryId,
                                        @Param("productionBatchIds") Collection<Long> productionBatchIds);

    interface BatchNet {
        Long getProductionBatchId();
        StockType getStockType();
        String getUnit();
        BigDecimal getQuantity();
    }
}
