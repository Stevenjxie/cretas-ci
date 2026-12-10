package com.cretas.aims.repository.inventory;

import com.cretas.aims.entity.inventory.InternalTransferItem;
import com.cretas.aims.entity.enums.TransferStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

@Repository
public interface InternalTransferItemRepository extends JpaRepository<InternalTransferItem, Long> {
    String FACTORY_FINISHED_GOODS = " AND i.itemType = com.cretas.aims.entity.enums.TransferItemType.FINISHED_GOODS "
            + "AND t.sourceFactoryId = :factoryId AND t.sourceFactoryId = t.targetFactoryId ";

    List<InternalTransferItem> findByTransferId(String transferId);

    /**
     * 撤销小结连带退库 — 查某成品源批次被<b>同厂调拨</b>搬出 (仍在公司内, 可回收) 的调拨行。
     *
     * <p>MES↔ERP #1204 Fix#4: 同厂调拨 (sourceFactoryId == targetFactoryId) 是内部搬仓, 减源批次
     * {@code producedQuantity} 并在目标仓建 TRF-child 子批, 货没离厂。撤销小结时须把这些搬出量算作
     * 可回收并一并退回子批, 否则整批撤不动 (dead-end) 且残留孤儿库存。
     *
     * <p>仅取库存已动 (SHIPPED/RECEIVED 在途, CONFIRMED 已建子批) 的行; DRAFT/REQUESTED/APPROVED
     * 尚未扣源库存, CANCELLED/REJECTED 已回滚, 均无关。JOIN FETCH transfer 供调用方读状态/单号 (报错定位)。
     */
    @Query("SELECT i FROM InternalTransferItem i JOIN FETCH i.transfer t "
            + "WHERE i.sourceBatchId = :sourceBatchId "
            + FACTORY_FINISHED_GOODS
            + "AND t.status IN (com.cretas.aims.entity.enums.TransferStatus.SHIPPED, "
            + "com.cretas.aims.entity.enums.TransferStatus.RECEIVED, "
            + "com.cretas.aims.entity.enums.TransferStatus.CONFIRMED)")
    List<InternalTransferItem> findIntraFactoryFinishedGoodsConsumers(
            @Param("sourceBatchId") String sourceBatchId,
            @Param("factoryId") String factoryId);

    /** The recall walk includes reversed documents because their other lines may still hold stock. */
    @Query("SELECT i FROM InternalTransferItem i JOIN FETCH i.transfer t "
            + "WHERE i.sourceBatchId IN :sourceBatchIds" + FACTORY_FINISHED_GOODS + "AND t.status IN :statuses")
    List<InternalTransferItem> findIntraFactoryFinishedGoodsConsumers(
            @Param("sourceBatchIds") Collection<String> sourceBatchIds, @Param("factoryId") String factoryId,
            @Param("statuses") Collection<TransferStatus> statuses);

    @Query("SELECT COUNT(i) FROM InternalTransferItem i JOIN i.transfer t "
            + "WHERE i.targetBatchId = :targetId AND t.targetFactoryId = :factoryId "
            + "AND i.itemType = com.cretas.aims.entity.enums.TransferItemType.FINISHED_GOODS "
            + "AND t.status IN :statuses")
    long countRecallTransferSources(@Param("factoryId") String factoryId, @Param("targetId") String targetId,
                                     @Param("statuses") Collection<TransferStatus> statuses);

    /**
     * F4-RECALL-LINK-1202 F-3: 该成品批是否由隔离仓专门通道 (QUARANTINE_CHANNEL) 同厂移入建出。
     * 判据 = 同厂、已确认、系统生成的 QTN- 单号 (用户不能指定单号) 且备注为专门通道标记的调拨单, 明细行
     * targetBatchId 指向它。只看备注会把用户逐字照抄这串备注的普通调拨误判成隔离新批。
     */
    @Query("SELECT COUNT(i) FROM InternalTransferItem i JOIN i.transfer t "
            + "WHERE i.targetBatchId = :targetId AND t.targetFactoryId = :factoryId "
            + "AND t.sourceFactoryId = :factoryId "
            + "AND i.itemType = com.cretas.aims.entity.enums.TransferItemType.FINISHED_GOODS "
            + "AND t.status = com.cretas.aims.entity.enums.TransferStatus.CONFIRMED "
            + "AND t.transferNumber LIKE 'QTN-%' AND t.remark = :remark")
    long countQuarantineChannelTransferIns(@Param("factoryId") String factoryId, @Param("targetId") String targetId,
                                           @Param("remark") String remark);

    /**
     * B325: 调入建出的成品批 → 它的调拨明细行。来源指针沿用明细行上的 targetBatchId
     * (调入确认时写入, 召回调拨子批追踪 {@link #countRecallTransferSources} 用的同一字段)。
     */
    @Query("SELECT i FROM InternalTransferItem i JOIN FETCH i.transfer t "
            + "WHERE i.targetBatchId = :targetId AND t.targetFactoryId = :factoryId "
            + "AND i.itemType = com.cretas.aims.entity.enums.TransferItemType.FINISHED_GOODS "
            + "AND t.status IN :statuses")
    List<InternalTransferItem> findFinishedGoodsTransferInLines(@Param("factoryId") String factoryId,
                                                               @Param("targetId") String targetId,
                                                               @Param("statuses") Collection<TransferStatus> statuses);

    /**
     * B325: 本厂这些成品批被调出的明细行 (明细行记下的首批, 或发运明细里的任一实际来源批)。
     * 召回跟进/关闭据此列出调出后的去向。
     */
    @Query("SELECT DISTINCT i FROM InternalTransferItem i JOIN FETCH i.transfer t "
            + "WHERE t.sourceFactoryId = :factoryId "
            + "AND i.itemType = com.cretas.aims.entity.enums.TransferItemType.FINISHED_GOODS "
            + "AND t.status IN :statuses "
            + "AND (i.sourceBatchId IN :sourceIds OR i.id IN (SELECT m.transferItemId FROM WarehouseTransferMovement m "
            + "WHERE m.factoryId = :factoryId AND m.kind = :dispatch AND m.sourceBatchId IN :sourceIds))")
    List<InternalTransferItem> findFinishedGoodsTransferOutLines(
            @Param("factoryId") String factoryId, @Param("sourceIds") Collection<String> sourceIds,
            @Param("statuses") Collection<TransferStatus> statuses,
            @Param("dispatch") com.cretas.aims.entity.inventory.WarehouseTransferMovement.Kind dispatch);

    /** A different recorded first batch does not rule out consumption from this SKU/warehouse. */
    @Query("SELECT DISTINCT i.sourceBatchId AS sourceBatchId, i.targetBatchId AS targetBatchId, "
            + "t.id AS transferId, t.status AS status, i.productTypeId AS productTypeId, "
            + "t.sourceWarehouseId AS warehouseId, t.shippedAt AS shippedAt, "
            + "t.receivedAt AS receivedAt, t.confirmedAt AS confirmedAt "
            + "FROM InternalTransferItem i JOIN i.transfer t WHERE i.productTypeId IN :productIds"
            + FACTORY_FINISHED_GOODS + "AND t.status IN :statuses")
    List<PossibleFinishedGoodsConsumer> findPossibleIntraFactoryFinishedGoodsConsumers(
            @Param("factoryId") String factoryId, @Param("productIds") Collection<String> productIds,
            @Param("statuses") Collection<TransferStatus> statuses);

    interface PossibleFinishedGoodsConsumer {
        String getSourceBatchId();
        String getTargetBatchId();
        String getTransferId();
        TransferStatus getStatus();
        String getProductTypeId();
        String getWarehouseId();
        java.time.LocalDateTime getShippedAt();
        java.time.LocalDateTime getReceivedAt();
        java.time.LocalDateTime getConfirmedAt();
    }
}
