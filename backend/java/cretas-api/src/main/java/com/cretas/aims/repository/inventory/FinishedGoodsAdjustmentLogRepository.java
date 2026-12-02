package com.cretas.aims.repository.inventory;

import com.cretas.aims.entity.inventory.FinishedGoodsAdjustmentLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;

/**
 * T126 Phase 1 — 成品库存调整日志 Repository
 */
@Repository
public interface FinishedGoodsAdjustmentLogRepository extends JpaRepository<FinishedGoodsAdjustmentLog, Long> {

    List<FinishedGoodsAdjustmentLog> findByBatchIdOrderByCreatedAtDesc(String batchId);

    /** 调整记录查询: 工厂与批次都在 SQL 里过滤, 不靠调用方在内存里筛。 */
    List<FinishedGoodsAdjustmentLog> findByFactoryIdAndBatchIdOrderByCreatedAtDescIdDesc(String factoryId, String batchId);

    boolean existsByFactoryIdAndBatchIdAndAdjustmentQuantityGreaterThan(
            String factoryId, String batchId, BigDecimal adjustmentQuantity);

    @Query("""
            SELECT COALESCE(SUM(a.adjustmentQuantity), 0) < 0
            FROM FinishedGoodsAdjustmentLog a
            WHERE a.factoryId = :factoryId AND a.batchId = :batchId
              AND (a.referenceType = 'PRODUCTION_FEED'
                   OR (a.referenceType IN ('INTERIM_SETTLE_REVERSAL', 'SETTLEMENT_REVERSAL')
                       AND a.adjustmentQuantity > 0))
            """)
    boolean hasOutstandingProductionFeed(@Param("factoryId") String factoryId, @Param("batchId") String batchId);
}
