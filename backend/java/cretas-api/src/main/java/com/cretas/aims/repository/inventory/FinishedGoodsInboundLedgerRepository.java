package com.cretas.aims.repository.inventory;

import com.cretas.aims.entity.inventory.FinishedGoodsInboundLedger;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * B291 成品入库流水。所有查询都带 factory_id; 只读未作废的行 (deleted_at IS NULL),
 * 并且只算仍然有效的成品批次 (批次未软删除、未撤回 REVERSED)。
 */
@Repository
public interface FinishedGoodsInboundLedgerRepository extends JpaRepository<FinishedGoodsInboundLedger, Long> {

    /**
     * 期间 [fromTime, toTime) 内按来源与单位分组的流水合计。
     * 返回 [sourceType, unit, entryCount, quantity]。单位原样返回 (去空白), 归一化由调用方做。
     */
    @Query(value = "SELECT l.source_type, TRIM(l.unit), COUNT(*), SUM(l.quantity) "
            + "FROM finished_goods_inbound_ledger l "
            + "JOIN finished_goods_batches f ON f.id = l.finished_goods_batch_id AND f.factory_id = :factoryId "
            + "WHERE l.factory_id = :factoryId AND l.deleted_at IS NULL "
            + "AND f.deleted_at IS NULL AND f.status <> 'REVERSED' "
            + "AND l.occurred_at >= :fromTime AND l.occurred_at < :toTime "
            + "GROUP BY l.source_type, TRIM(l.unit)",
            nativeQuery = true)
    List<Object[]> sumBySourceAndUnit(@Param("factoryId") String factoryId,
                                      @Param("fromTime") LocalDateTime fromTime,
                                      @Param("toTime") LocalDateTime toTime);

    /**
     * 期间内给定来源的流水涉及的成品批次 (按单位): 同一批次首次实收 + 追加实收只算 1 批。
     * 返回 [unit, batchId]。
     */
    @Query(value = "SELECT DISTINCT TRIM(l.unit), l.finished_goods_batch_id "
            + "FROM finished_goods_inbound_ledger l "
            + "JOIN finished_goods_batches f ON f.id = l.finished_goods_batch_id AND f.factory_id = :factoryId "
            + "WHERE l.factory_id = :factoryId AND l.deleted_at IS NULL "
            + "AND f.deleted_at IS NULL AND f.status <> 'REVERSED' "
            + "AND l.occurred_at >= :fromTime AND l.occurred_at < :toTime "
            + "AND l.source_type IN (:sourceTypes)",
            nativeQuery = true)
    List<Object[]> batchesByUnit(@Param("factoryId") String factoryId,
                                 @Param("fromTime") LocalDateTime fromTime,
                                 @Param("toTime") LocalDateTime toTime,
                                 @Param("sourceTypes") Collection<String> sourceTypes);

    /** 本厂第一条流水的发生时间 (Timestamp 或 LocalDateTime, 由驱动决定); 没有任何流水返回 null。 */
    @Query(value = "SELECT MIN(l.occurred_at) FROM finished_goods_inbound_ledger l "
            + "WHERE l.factory_id = :factoryId AND l.deleted_at IS NULL", nativeQuery = true)
    Object firstOccurredAt(@Param("factoryId") String factoryId);

    /** 当前库是否有 flyway 历史表 (测试库没有)。先问这个, 再调 {@link #ledgerMigrationInstalledOn()}。 */
    @Query(value = "SELECT to_regclass('flyway_schema_history') IS NOT NULL", nativeQuery = true)
    boolean hasFlywayHistory();

    /** 流水开始记录的时刻 = 建表迁移 V20261202_74 成功执行的时间; 没有这一行返回 null。 */
    @Query(value = "SELECT MIN(installed_on) FROM flyway_schema_history "
            + "WHERE version = '20261202.74' AND success = true", nativeQuery = true)
    Object ledgerMigrationInstalledOn();

    List<FinishedGoodsInboundLedger> findByFactoryIdAndFinishedGoodsBatchIdOrderByIdAsc(String factoryId,
                                                                                      String finishedGoodsBatchId);

    /** 小结撤销后复活同一批次: 作废该批次此前的有效流水 (本厂内)。返回作废行数。 */
    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query(value = "UPDATE finished_goods_inbound_ledger SET deleted_at = :now "
            + "WHERE factory_id = :factoryId AND finished_goods_batch_id = :batchId AND deleted_at IS NULL",
            nativeQuery = true)
    int supersedeActiveRows(@Param("factoryId") String factoryId,
                            @Param("batchId") String batchId,
                            @Param("now") LocalDateTime now);
}
