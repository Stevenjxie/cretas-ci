package com.cretas.aims.repository.inventory;

import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.repository.projection.SupplyImpactBoxExposureRow;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface FinishedGoodsBatchRepository extends JpaRepository<FinishedGoodsBatch, String> {

    Page<FinishedGoodsBatch> findByFactoryIdOrderByCreatedAtDesc(String factoryId, Pageable pageable);

    /** Quantity-amount ledger scope: finished goods ownership is the batch creator. */
    Page<FinishedGoodsBatch> findByFactoryIdAndCreatedByInOrderByCreatedAtDesc(
            String factoryId, java.util.Collection<Long> owners, Pageable pageable);

    Page<FinishedGoodsBatch> findByFactoryIdAndCreatedByInAndProductionDateBetweenOrderByCreatedAtDesc(
            String factoryId, java.util.Collection<Long> owners,
            java.time.LocalDate startDate, java.time.LocalDate endDate, Pageable pageable);

    /**
     * Disposal may consume only stock still physically present and not reserved for an order.
     * Customer-owned stock is eligible only once it is no longer sellable (returned/defective/expired/frozen):
     * sellable toll output must leave through the toll delivery so the processing fee is billed.
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.status IN :statuses " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED " +
            "     OR (b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED " +
            "         AND b.status <> 'AVAILABLE')) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.createdAt DESC, b.id DESC")
    List<FinishedGoodsBatch> findDisposalEligibleByFactoryId(@Param("factoryId") String factoryId,
            @Param("statuses") Collection<String> statuses);

    List<FinishedGoodsBatch> findByFactoryIdAndProductTypeIdAndStatus(String factoryId, String productTypeId, String status);

    /**
     * 成品过期定时任务用 (跨全部工厂): 状态仍是 AVAILABLE 但到期日<b>早于</b> {@code today} 的批次。
     *
     * <p>口径与原料 {@code MaterialBatchRepository#findAllExpiredAvailableBatches} 逐字相同
     * ({@code expireDate < :today}): 到期日当天仍可用, 次日起过期; 到期日为空的批次永不被选中。
     * {@code today} 由调用方按东八区业务日传入 ({@link com.cretas.aims.util.InventoryExpiry#today()}),
     * ⛔ 不用 JPQL {@code CURRENT_DATE} —— 那是数据库会话时区的日子, 不是业务日。
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.status = 'AVAILABLE' " +
            "AND b.expireDate IS NOT NULL AND b.expireDate < :today")
    List<FinishedGoodsBatch> findAllExpiredAvailableBatches(@Param("today") java.time.LocalDate today);

    Optional<FinishedGoodsBatch> findByFactoryIdAndBatchNumber(String factoryId, String batchNumber);

    Optional<FinishedGoodsBatch> findByIdAndFactoryId(String id, String factoryId);

    /** 按编号 + 工厂判存在; 别厂编号与不存在同样返回 false, 调用方不得据此区分「别厂」和「没有」。 */
    boolean existsByIdAndFactoryId(String id, String factoryId);

    List<FinishedGoodsBatch> findByFactoryIdAndBatchNumberIn(String factoryId, Collection<String> batchNumbers);

    List<FinishedGoodsBatch> findByFactoryIdAndIdIn(String factoryId, Collection<String> ids);

    // A physically possible historical peer (including a deleted lot) prevents assigning
    // the entire legacy transfer to the first batch recorded on its item.
    @Query(value = """
            SELECT EXISTS (SELECT 1 FROM finished_goods_batches
              WHERE factory_id = :factoryId AND product_type_id = :productId
                AND id <> :sourceId AND id <> :targetId
                AND (created_at IS NULL OR created_at <= :shippedAt)
                AND (deleted_at IS NULL OR deleted_at > :shippedAt))
            """, nativeQuery = true)
    boolean recallTransferHasPossiblePeer(@Param("factoryId") String factoryId,
                                          @Param("productId") String productId,
                                          @Param("sourceId") String sourceId,
                                          @Param("targetId") String targetId,
                                          @Param("shippedAt") java.time.LocalDateTime shippedAt);

    List<FinishedGoodsBatch> findByFactoryIdAndReturnOrderItemId(
            String factoryId, Long returnOrderItemId);

    /**
     * ①c 成品作投料来源 — 悲观写锁按 (factory, batchNumber) 取单个成品批次, 供小结时严格扣减 (loud-fail)。
     *
     * <p>与 {@link #findByFactoryIdAndBatchNumber} 不同: PESSIMISTIC_WRITE 行锁串行化并发扣减,
     * 防超扣 (禁止降级)。必须在调用方 {@code @Transactional} 内使用。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId AND b.batchNumber = :batchNumber")
    Optional<FinishedGoodsBatch> findByFactoryIdAndBatchNumberForUpdate(
            @Param("factoryId") String factoryId,
            @Param("batchNumber") String batchNumber);

    /**
     * 撤销小结连带退库 — 悲观写锁按 (id, factory) 取单个成品批次 (TRF-child 同厂调拨子批)。
     *
     * <p>撤销小结时若源批次的一部分已被同厂调拨搬到别的仓 (生成 TRF-FG-* 子批, 见
     * {@code TransferServiceImpl#createTargetInventory}), 须锁定并一并退库 (拉回搬出量),
     * 否则撤销后物流仓残留孤儿库存。必须在调用方 {@code @Transactional} 内使用。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.id = :id AND b.factoryId = :factoryId")
    Optional<FinishedGoodsBatch> findByIdAndFactoryIdForUpdate(
            @Param("id") String id,
            @Param("factoryId") String factoryId);

    /**
     * ①c 成品作投料来源 — 该工厂全部 <b>可投料</b> 成品批次 (AVAILABLE 且可用量 &gt; 0), 供逐道录入 FG 投料下拉。
     *
     * <p>返回全 productType (调用方按产品族过滤); 按到期日 FEFO 排序 (先到期先用, 与销售出库一致)。
     * 可用量 = producedQuantity − shippedQuantity − sampleConsumedQuantity − reservedQuantity。
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findAvailableForFeedByFactory(@Param("factoryId") String factoryId);

    /** 查询有可用库存的成品批次（FEFO 出库 — 先到期先出） */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findAvailableBatches(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId);

    /**
     * FEFO 出库（带 warehouse 过滤）。D1 双仓流转 (PR #309 A1=A, 2026-05-10 spec)。
     * 用途：销售批次预占/发货 (WH-LOG 固定)、调拨发货 (source warehouse)。
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.warehouseId = :warehouseId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findAvailableBatchesByWarehouse(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("warehouseId") String warehouseId);

    /**
     * 销售订单可预留的成品 —— 加锁读与普通读共用这一段条件。仓库集合由调用方按
     * {@code WarehouseResolver.salesShipmentWarehouseIds} 给出；归属分三种，与发货扣减一致：
     * COMPANY 公司自有，CUSTOMER_ORDER 本客户本订单的代加工成品，PRESTOCKED 本客户未挂订单的预存成品。
     * 集团联销 (crossFactory，默认关) 仍只看各厂 WH-LOG：发货不会发别厂的货，没有可对齐的发货仓。
     */
    String SALES_RESERVATION_POOL = """
            SELECT b FROM FinishedGoodsBatch b
            WHERE b.productTypeId IN :productIds AND b.deletedAt IS NULL AND b.status = 'AVAILABLE'
              AND b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity > 0
              AND ((:crossFactory = false AND b.factoryId = :factoryId AND b.warehouseId IN :warehouseIds)
                OR (:crossFactory = true AND EXISTS (SELECT 1 FROM FactoryWarehouse w
                  WHERE w.id = b.warehouseId AND w.code = :groupWarehouseCode)))
              AND ((:pool = 'COMPANY' AND (b.ownership IS NULL
                  OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED))
                OR (b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED
                  AND b.ownerCustomerId = :customerId
                  AND ((:pool = 'PRESTOCKED' AND b.sourceSalesOrderId IS NULL)
                    OR (:pool = 'CUSTOMER_ORDER' AND b.sourceSalesOrderId = :salesOrderId))))
            ORDER BY b.id
            """;

    /** First read of all reservation candidates for one order: locked in ID order. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(SALES_RESERVATION_POOL)
    List<FinishedGoodsBatch> lockReservationCandidates(
            @Param("factoryId") String factoryId, @Param("productIds") Collection<String> productIds,
            @Param("warehouseIds") Collection<String> warehouseIds, @Param("crossFactory") boolean crossFactory,
            @Param("groupWarehouseCode") String groupWarehouseCode, @Param("pool") String pool,
            @Param("customerId") String customerId, @Param("salesOrderId") String salesOrderId);

    /** Same candidates without locks, for availability reads. */
    @Query(SALES_RESERVATION_POOL)
    List<FinishedGoodsBatch> findReservationCandidates(
            @Param("factoryId") String factoryId, @Param("productIds") Collection<String> productIds,
            @Param("warehouseIds") Collection<String> warehouseIds, @Param("crossFactory") boolean crossFactory,
            @Param("groupWarehouseCode") String groupWarehouseCode, @Param("pool") String pool,
            @Param("customerId") String customerId, @Param("salesOrderId") String salesOrderId);

    /**
     * 这些批次里，哪些是为<b>别的未完结订单</b>生产的：那些订单靠它补自己的差额，别单不能预留。
     *
     * <p>来源订单 = 批次自己的 {@code source_sales_order_id}，没有则取生产计划的来源订单；一张计划供多张订单时
     * 其中每一张都算。同厂调拨拆出的子批不带这些字段，沿调拨行的来源批次逐级往上追。来源订单为空、已完结、
     * 已删除或就是当前订单的批次不在结果里。只返回 id，不把批次读进持久化上下文。
     */
    @Query(nativeQuery = true, value = """
            WITH RECURSIVE origin(batch_id, source_id, factory_id) AS (
              SELECT b.id, b.id, b.factory_id FROM finished_goods_batches b WHERE b.id IN (:batchIds)
              UNION
              SELECT o.batch_id, parent.id, o.factory_id
              FROM origin o
              JOIN internal_transfer_items t ON t.target_batch_id = o.source_id AND t.deleted_at IS NULL
              JOIN finished_goods_batches parent ON parent.id = t.source_batch_id AND parent.factory_id = o.factory_id
            ), source_order(batch_id, order_id, factory_id) AS (
              SELECT o.batch_id, src.source_sales_order_id, o.factory_id
              FROM origin o
              JOIN finished_goods_batches src ON src.id = o.source_id AND src.factory_id = o.factory_id
              WHERE src.source_sales_order_id IS NOT NULL
              UNION
              SELECT o.batch_id, linked.order_id, o.factory_id
              FROM origin o
              JOIN finished_goods_batches src ON src.id = o.source_id AND src.factory_id = o.factory_id
              JOIN production_plans p ON p.id = src.production_plan_id AND p.factory_id = o.factory_id
              CROSS JOIN LATERAL (
                SELECT p.source_order_id AS order_id
                UNION
                SELECT jsonb_array_elements_text(CASE WHEN jsonb_typeof(p.source_order_ids) = 'array'
                  THEN p.source_order_ids ELSE CAST('[]' AS jsonb) END)) linked
              WHERE linked.order_id IS NOT NULL
                AND (src.source_sales_order_id IS NULL OR src.source_sales_order_id = p.source_order_id
                  OR jsonb_exists(p.source_order_ids, src.source_sales_order_id))
            )
            SELECT DISTINCT s.batch_id
            FROM source_order s
            JOIN sales_orders so ON so.id = s.order_id AND so.factory_id = s.factory_id
            WHERE so.deleted_at IS NULL AND so.status NOT IN ('COMPLETED', 'CANCELLED', 'SHORT_CLOSED')
              AND NOT EXISTS (SELECT 1 FROM source_order own
                WHERE own.batch_id = s.batch_id AND own.order_id = :salesOrderId)
            """)
    List<String> findBatchIdsProducedForOtherOpenOrders(
            @Param("batchIds") Collection<String> batchIds, @Param("salesOrderId") String salesOrderId);

    /** An order can reserve across factories only via its own ledger rows. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT b FROM FinishedGoodsBatch b
            WHERE b.deletedAt IS NULL AND EXISTS (
                SELECT 1 FROM FgReservationLedger l WHERE l.finishedGoodsBatchId = b.id
                    AND l.salesOrderId = :orderId AND l.factoryId = :factoryId AND l.status = 'ACTIVE')
            ORDER BY b.id
            """)
    List<FinishedGoodsBatch> lockStockReservedForOrder(
            @Param("factoryId") String factoryId, @Param("orderId") String orderId);

    /**
     * Customer-owned output is never part of the ordinary saleable pool. It is
     * queryable only through the exact customer + sales-order scope frozen on
     * the production plan.
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.warehouseId = :warehouseId " +
            "AND b.status = 'AVAILABLE' " +
            "AND b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED " +
            "AND b.ownerCustomerId = :customerId " +
            "AND b.sourceSalesOrderId = :salesOrderId " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findAvailableCustomerOwnedBatchesByWarehouse(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("warehouseId") String warehouseId,
            @Param("customerId") String customerId,
            @Param("salesOrderId") String salesOrderId);

    @Query("SELECT f FROM FinishedGoodsBatch f JOIN FactoryWarehouse w ON f.warehouseId = w.id " +
           "WHERE f.factoryId = :factoryId AND f.productTypeId = :productTypeId " +
           "AND f.status = 'AVAILABLE' AND f.ownership = com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED " +
           "AND f.ownerCustomerId = :customerId AND f.sourceSalesOrderId = :salesOrderId " +
           "AND (f.producedQuantity - f.shippedQuantity - f.sampleConsumedQuantity - f.reservedQuantity) > 0 " +
           "AND (w.code IS NULL OR w.code <> :excludedWarehouseCode) " +
           "ORDER BY f.expireDate ASC NULLS LAST, f.productionDate ASC, f.id ASC")
    List<FinishedGoodsBatch> findAvailableCustomerOwnedBatchesFefoAllWarehousesExcluding(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("excludedWarehouseCode") String excludedWarehouseCode,
            @Param("customerId") String customerId,
            @Param("salesOrderId") String salesOrderId);

    /**
     * Customer-specific finished stock produced before a formal sales order existed.
     * The batch keeps {@code sourceSalesOrderId = null}; formal-order ownership is represented
     * by {@code FgReservationLedger}, never by rewriting batch lineage.
     */
    @Query("SELECT f FROM FinishedGoodsBatch f JOIN FactoryWarehouse w ON f.warehouseId = w.id " +
           "WHERE f.factoryId = :factoryId AND f.productTypeId = :productTypeId " +
           "AND f.status = 'AVAILABLE' AND f.ownership = com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED " +
           "AND f.ownerCustomerId = :customerId AND f.sourceSalesOrderId IS NULL " +
           "AND (f.producedQuantity - f.shippedQuantity - f.sampleConsumedQuantity - f.reservedQuantity) > 0 " +
           "AND (w.code IS NULL OR w.code <> :excludedWarehouseCode) " +
           "ORDER BY f.expireDate ASC NULLS LAST, f.productionDate ASC, f.id ASC")
    List<FinishedGoodsBatch> findAvailableUnassignedCustomerOwnedBatchesAllWarehousesExcluding(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("excludedWarehouseCode") String excludedWarehouseCode,
            @Param("customerId") String customerId);

    /**
     * R6 #6 (2026-06-22): 发货可出库批次 (FEFO) —— 过滤条件用<b>物理未发量</b>
     * {@code (producedQuantity - shippedQuantity - sampleConsumedQuantity) > 0}, <b>不</b>减 reservedQuantity。
     *
     * <p>区别于 {@link #findAvailableBatchesByWarehouse} (后者减 reserved, 用于"还能预占/可卖给新订单"语义):
     * 发货时本 SO 自己预留的批次即使 {@code available=0} (被预留耗尽) 也应能发出 —— 发货会把 reserved 转 shipped。
     * 用于销售发货扣减, 让 {@code deductFinishedGoodsInventory} 先扣未预留 available、再动用本批预留物理库存。
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.warehouseId = :warehouseId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findShippableBatchesByWarehouse(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("warehouseId") String warehouseId);

    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.warehouseId = :warehouseId " +
            "AND b.status = 'AVAILABLE' " +
            "AND b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED " +
            "AND b.ownerCustomerId = :customerId " +
            "AND b.sourceSalesOrderId = :salesOrderId " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findShippableCustomerOwnedBatchesByWarehouse(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("warehouseId") String warehouseId,
            @Param("customerId") String customerId,
            @Param("salesOrderId") String salesOrderId);

    @Query("SELECT f FROM FinishedGoodsBatch f JOIN FactoryWarehouse w ON f.warehouseId = w.id " +
           "WHERE f.factoryId = :factoryId AND f.productTypeId = :productTypeId " +
           "AND f.status = 'AVAILABLE' AND f.ownership = com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED " +
           "AND f.ownerCustomerId = :customerId AND f.sourceSalesOrderId = :salesOrderId " +
           "AND (f.producedQuantity - f.shippedQuantity - f.sampleConsumedQuantity) > 0 " +
           "AND (w.code IS NULL OR w.code <> :excludedWarehouseCode) " +
           "ORDER BY f.expireDate ASC NULLS LAST, f.productionDate ASC, f.id ASC")
    List<FinishedGoodsBatch> findShippableCustomerOwnedBatchesAllWarehousesExcluding(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("excludedWarehouseCode") String excludedWarehouseCode,
            @Param("customerId") String customerId,
            @Param("salesOrderId") String salesOrderId);

    /** Shippable PRESTOCKED batches are visible only when this order has an ACTIVE reservation ledger row. */
    @Query("SELECT DISTINCT f FROM FinishedGoodsBatch f, FgReservationLedger l " +
           "WHERE l.finishedGoodsBatchId = f.id AND l.salesOrderId = :salesOrderId AND l.status = 'ACTIVE' " +
           "AND f.factoryId = :factoryId AND f.productTypeId = :productTypeId " +
           "AND f.warehouseId = :warehouseId AND f.status = 'AVAILABLE' " +
           "AND f.ownership = com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED " +
           "AND f.ownerCustomerId = :customerId AND f.sourceSalesOrderId IS NULL " +
           "AND (f.producedQuantity - f.shippedQuantity - f.sampleConsumedQuantity) > 0 " +
           "ORDER BY f.expireDate ASC NULLS LAST, f.productionDate ASC, f.id ASC")
    List<FinishedGoodsBatch> findShippablePrestockedBatchesByWarehouse(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("warehouseId") String warehouseId,
            @Param("customerId") String customerId,
            @Param("salesOrderId") String salesOrderId);

    @Query("SELECT DISTINCT f FROM FinishedGoodsBatch f, FgReservationLedger l, FactoryWarehouse w " +
           "WHERE l.finishedGoodsBatchId = f.id AND l.salesOrderId = :salesOrderId AND l.status = 'ACTIVE' " +
           "AND f.warehouseId = w.id AND f.factoryId = :factoryId AND f.productTypeId = :productTypeId " +
           "AND f.status = 'AVAILABLE' " +
           "AND f.ownership = com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED " +
           "AND f.ownerCustomerId = :customerId AND f.sourceSalesOrderId IS NULL " +
           "AND (f.producedQuantity - f.shippedQuantity - f.sampleConsumedQuantity) > 0 " +
           "AND (w.code IS NULL OR w.code <> :excludedWarehouseCode) " +
           "ORDER BY f.expireDate ASC NULLS LAST, f.productionDate ASC, f.id ASC")
    List<FinishedGoodsBatch> findShippablePrestockedBatchesAllWarehousesExcluding(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("excludedWarehouseCode") String excludedWarehouseCode,
            @Param("customerId") String customerId,
            @Param("salesOrderId") String salesOrderId);

    /** FIFO 推荐：按生产日期升序返回可用成品批次（先进先出） */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.productionDate ASC NULLS LAST")
    List<FinishedGoodsBatch> findAvailableBatchesFifo(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId);

    /**
     * FIFO 推荐（带 warehouse 过滤）。D1 双仓流转 (PR #309 A1=A, 2026-05-10 spec)。
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.warehouseId = :warehouseId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.productionDate ASC NULLS LAST")
    List<FinishedGoodsBatch> findAvailableBatchesFifoByWarehouse(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("warehouseId") String warehouseId);

    /**
     * 🔴 G1 (2026-07-03): 发货批次推荐 <b>跨全部可售仓库</b> (FEFO), 仅排除研发/中试库 (WH-RD)。
     *
     * <p><b>为什么</b>: 发货行 {@code sourceWarehouseCode} 为空 (最常见) 时, 旧逻辑硬默认单一 WH-LOG 仓,
     * 但成品实际可能在车间仓 (WH-WKS, 生产落点)、成品仓 (FINISHED)、物流仓 (WH-LOG, 调拨落点) 等任一仓 —
     * 单仓严格过滤 → 明明有货却返回空 → 用户无法出货 (Steve #1 named bug)。
     * 未声明来源仓 = 无显式约束 → 应在所有<b>可售</b>仓库中发现库存。
     *
     * <p>排除 WH-RD: 试制批次 (is_trial) 不混入可售库存 (SP10 §RD-1, 与
     * {@link #sumSaleableQuantityByProductTypeAndUnitExcludeRd} 口径一致)。
     *
     * <p>可用量 = producedQuantity − shippedQuantity − sampleConsumedQuantity − reservedQuantity (与单仓推荐口径一致)。
     * FEFO 排序 (先到期先出), 跨仓统一排序。
     */
    @Query("SELECT b FROM FinishedGoodsBatch b, com.cretas.aims.entity.factory.FactoryWarehouse w " +
            "WHERE b.warehouseId = w.id AND w.factoryId = :factoryId AND w.code <> :excludeWarehouseCode " +
            "AND b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findAvailableBatchesFefoAllWarehousesExcluding(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("excludeWarehouseCode") String excludeWarehouseCode);

    /**
     * 🔴 G1 (2026-07-03): 发货扣减候选批次 <b>跨全部可售仓库</b> (FEFO), 仅排除 WH-RD。
     *
     * <p>{@code deductFinishedGoodsInventory} 在发货行来源仓为空时的候选集 —— 与
     * {@link #findAvailableBatchesFefoAllWarehousesExcluding} (推荐) 同仓范围, 保证
     * 「推荐能选 → 分配能过 → 发货能扣」三段一致, 不再出现推荐列出却扣减失败。
     *
     * <p>过滤用<b>物理未发量</b> {@code (producedQuantity - shippedQuantity - sampleConsumedQuantity) > 0} (不减 reserved),
     * 与 {@link #findShippableBatchesByWarehouse} 一致 (R6 #6: 让被本 SO 预留耗尽的批次也能发出)。
     */
    @Query("SELECT b FROM FinishedGoodsBatch b, com.cretas.aims.entity.factory.FactoryWarehouse w " +
            "WHERE b.warehouseId = w.id AND w.factoryId = :factoryId AND w.code <> :excludeWarehouseCode " +
            "AND b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findShippableBatchesAllWarehousesExcluding(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("excludeWarehouseCode") String excludeWarehouseCode);

    /**
     * 🔴 G1 (2026-07-03): 该产品有可用成品库存的<b>仓库 code 清单</b> (去重, 排除 WH-RD)。
     *
     * <p>诚实空态用: 当发货行<b>显式</b>声明的来源仓无货、但成品在其他仓库时, 前端据此提示
     * 「成品在 X 仓, 当前来源仓 Y — 请改选来源仓或调拨」而不是误导的「请先生产入库」(fool-proof Rule 5)。
     */
    @Query("SELECT DISTINCT w.code FROM FinishedGoodsBatch b, com.cretas.aims.entity.factory.FactoryWarehouse w " +
            "WHERE b.warehouseId = w.id AND w.factoryId = :factoryId AND w.code <> :excludeWarehouseCode " +
            "AND b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0")
    List<String> findWarehouseCodesWithAvailableStock(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("excludeWarehouseCode") String excludeWarehouseCode);

    /** 汇总指定产品类型的可用成品库存总量（用于销售订单库存检查） */
    @Query("SELECT COALESCE(SUM(b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity), 0) " +
            "FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0")
    BigDecimal sumAvailableQuantityByProductType(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId);

    /**
     * P4 防御: 仅汇总指定单位的可用成品库存 (备货看板用; 防止 kg/盒 混单位加和).
     * 在 P4 换算完成后, 只有 unit='盒' 的行参与备货看板成品列计算.
     */
    @Query("SELECT COALESCE(SUM(b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity), 0) " +
            "FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId AND b.status = 'AVAILABLE' " +
            "AND b.unit = :unit " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0")
    BigDecimal sumAvailableQuantityByProductTypeAndUnit(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("unit") String unit);

    /**
     * 按 warehouse 过滤的可用成品库存汇总。D1 双仓流转 (PR #309 A1=A, 2026-05-10 spec)。
     * 用途：销售订单库存检查 (WH-LOG)、调拨单库存检查 (source warehouse)。
     */
    @Query("SELECT COALESCE(SUM(b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity), 0) " +
            "FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.warehouseId = :warehouseId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0")
    BigDecimal sumAvailableQuantityByProductTypeAndWarehouse(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("warehouseId") String warehouseId);

    /**
     * 查找 plan + warehouse 范围内的所有可用成品批次。D1 反向调拨触发 (PR #309 A3=A, 2026-05-10 spec)。
     *
     * <p>用途：报工触发计划完成后, 反向调拨编排查询该 plan 在 WH-WKS 生成的成品批次,
     * 聚合后作为 BRANCH_TO_HQ 调拨单 items.
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productionPlanId = :planId " +
            "AND b.warehouseId = :warehouseId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.productTypeId ASC, b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findAvailableByPlanAndWarehouse(
            @Param("factoryId") String factoryId,
            @Param("planId") String planId,
            @Param("warehouseId") String warehouseId);

    /**
     * A5 集团联销 (cross-factory sales) — 跨工厂可用成品库存汇总。
     *
     * <p>当 feature flag {@code cretas.sales.cross-factory.enabled=true} 时启用。
     * 当前实现：去掉 factoryId 过滤，允许所有工厂的批次参与库存匹配
     * （等价于"集团池"语义）。
     *
     * <p>未来当 {@code factory_network} 表落地后，此方法可以替换为
     * {@code WHERE b.factoryId IN (SELECT f.factoryId FROM FactoryNetwork f WHERE f.parent = :soFactoryId)}
     * 实现按销售组织受控的跨工厂汇总。
     *
     * @see com.cretas.aims.service.orchestration.InventoryMatchingService
     * @since 2026-05-10 PR #309 A5=C feature flag introduction
     */
    @Query("SELECT COALESCE(SUM(b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity), 0) " +
            "FROM FinishedGoodsBatch b WHERE b.productTypeId = :productTypeId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0")
    BigDecimal sumAvailableQuantityByProductTypeAllFactories(
            @Param("productTypeId") String productTypeId);

    /**
     * A5 集团联销 (cross-factory sales) — 跨工厂可用成品批次（FEFO）。
     *
     * <p>当 feature flag {@code cretas.sales.cross-factory.enabled=true} 时启用，
     * 跳过 factoryId 过滤。订单 FEFO 预留时跨工厂池中按到期日最早依次取。
     *
     * @see com.cretas.aims.service.orchestration.InventoryMatchingService
     * @since 2026-05-10 PR #309 A5=C feature flag introduction
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.productTypeId = :productTypeId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findAvailableBatchesAllFactories(
            @Param("productTypeId") String productTypeId);

    /**
     * D5 (cross-factory sales + WH-LOG filter) — 跨工厂的 WH-LOG 可用成品库存汇总。
     *
     * <p>当 A5 feature flag {@code cretas.sales.cross-factory.enabled=true} 时使用：
     * 销售订单跨工厂匹配,但**仅**从各工厂总仓 (WH-LOG) 出货 (per D5 spec, 2026-05-11)。
     * 排除 WH-WKS 鲜棉仓（当天清仓,不参与销售）。
     *
     * <p>实现：JOIN {@code factory_warehouses} 表用 code='WH-LOG' 过滤,每个 factory
     * 都有 WH-LOG seed (V20260411_03 保证)。
     *
     * @see com.cretas.aims.service.orchestration.InventoryMatchingService
     * @since 2026-05-11 PR #316 D5 (sales from WH-LOG)
     */
    @Query("SELECT COALESCE(SUM(b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity), 0) " +
            "FROM FinishedGoodsBatch b, com.cretas.aims.entity.factory.FactoryWarehouse w " +
            "WHERE b.warehouseId = w.id AND w.code = :warehouseCode " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0")
    BigDecimal sumAvailableQuantityByProductTypeAllFactoriesAndWarehouseCode(
            @Param("productTypeId") String productTypeId,
            @Param("warehouseCode") String warehouseCode);

    /**
     * SP2 整单撤回 Guard #2: 检查某 plan 是否已有成品被出货 (shippedQuantity > 0).
     * FGB 通过 productionPlanId (String) 关联生产计划.
     * 注意: 使用列侧 IS NULL check, 不用 CAST (列类型 PG 已知, 非参数侧).
     */
    @Query("SELECT CASE WHEN COUNT(b) > 0 THEN true ELSE false END " +
            "FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productionPlanId = :planId AND b.shippedQuantity > 0 " +
            "AND b.deletedAt IS NULL")
    boolean existsShippedByFactoryIdAndProductionPlanId(
            @Param("factoryId") String factoryId,
            @Param("planId") String planId);

    /**
     * D5 (cross-factory sales + WH-LOG filter) — 跨工厂的 WH-LOG 可用成品批次（FEFO）。
     *
     * <p>当 A5 feature flag {@code cretas.sales.cross-factory.enabled=true} 时使用：
     * 销售订单 FEFO 预留时跨工厂池但**仅**取各工厂总仓 (WH-LOG) 批次。
     *
     * @see com.cretas.aims.service.orchestration.InventoryMatchingService
     * @since 2026-05-11 PR #316 D5 (sales from WH-LOG)
     */
    @Query("SELECT b FROM FinishedGoodsBatch b, com.cretas.aims.entity.factory.FactoryWarehouse w " +
            "WHERE b.warehouseId = w.id AND w.code = :warehouseCode " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0 " +
            "ORDER BY b.expireDate ASC NULLS LAST, b.productionDate ASC")
    List<FinishedGoodsBatch> findAvailableBatchesAllFactoriesByWarehouseCode(
            @Param("productTypeId") String productTypeId,
            @Param("warehouseCode") String warehouseCode);

    /**
     * SP2 撤回: 查找某计划下的所有成品批次（用于标记 REVERSED 状态）.
     * FinishedGoodsBatch 继承 BaseEntity, @Where(deleted_at IS NULL) 已生效,
     * 但 SP2 需要精确控制所以用 @Query 显式加 deletedAt IS NULL 守护.
     *
     * @since SP2 (2026-06-10, feat/liushanmen-sp2-reversal)
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productionPlanId = :planId AND b.deletedAt IS NULL")
    List<FinishedGoodsBatch> findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
            @Param("factoryId") String factoryId,
            @Param("planId") String planId);

    /**
     * 同上, 加行锁 (按 id 排序, 并发方按同一顺序拿锁)。质检处置放行成品用: 先锁再读, 判断用的是锁后的状态,
     * 与召回冻结 / 工序时限判废 (它们都先锁成品行再写) 串行 (Q4, 2026-11-09)。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.productionPlanId = :planId AND b.deletedAt IS NULL ORDER BY b.id")
    List<FinishedGoodsBatch> findByFactoryIdAndProductionPlanIdForUpdate(
            @Param("factoryId") String factoryId,
            @Param("planId") String planId);

    /**
     * 本厂挂在生产计划上、还在隔离 (DEFECTIVE) 的成品 (Owner 2026-11-09: 已放行批次申请放行隔离成品的入口只给这些计划)。
     * 退货子批在调用方按 isReturnChild 排除 (它不随生产批次放行)。
     */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId "
            + "AND b.status = 'DEFECTIVE' AND b.productionPlanId IS NOT NULL AND b.deletedAt IS NULL "
            + "ORDER BY b.productionPlanId, b.id")
    List<FinishedGoodsBatch> findQuarantinedPlanGoods(@Param("factoryId") String factoryId);

    /**
     * 分仓库存查询 (PR #309 B2=B, 2026-05-11 spec).
     * factory_id × warehouse_id composite index (idx_finished_batch_warehouse).
     * 默认 @Where(deleted_at IS NULL) 已在 entity 起作用。
     */
    List<FinishedGoodsBatch> findByFactoryIdAndWarehouseId(String factoryId, String warehouseId);

    /** 质检放行待办 (缺口 11): 本厂处于某状态 (PENDING_INSPECTION) 的成品批次, 新的在前。 */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.status = :status ORDER BY b.createdAt DESC")
    List<FinishedGoodsBatch> findByFactoryIdAndStatusForRelease(
            @Param("factoryId") String factoryId,
            @Param("status") String status);

    /** CCP 偏离扣留 (缺口 13): 按批次号找成品 (逐道录入/结单入库的成品批号 = 报工生产批号)。 */
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId " +
            "AND b.batchNumber IN :batchNumbers")
    List<FinishedGoodsBatch> findByFactoryIdAndBatchNumberInForHold(
            @Param("factoryId") String factoryId,
            @Param("batchNumbers") java.util.Collection<String> batchNumbers);

    /** CCP 偏离扣留 (审查中 8): 行锁读取批号命中或同一计划的成品批次, 锁内再改 (不覆盖并发发货/预留)。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.factoryId = :factoryId AND b.deletedAt IS NULL " +
            "AND (b.batchNumber IN :batchNumbers OR b.productionPlanId IN :planIds) ORDER BY b.id")   // 固定加锁顺序 (审查 L2)
    List<FinishedGoodsBatch> lockForDeviationHold(@Param("factoryId") String factoryId,
                                                  @Param("batchNumbers") java.util.Collection<String> batchNumbers,
                                                  @Param("planIds") java.util.Collection<String> planIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM FinishedGoodsBatch b WHERE b.id = :id AND b.factoryId = :factoryId")
    Optional<FinishedGoodsBatch> findStocktakeBatchForUpdate(
            @Param("id") String id, @Param("factoryId") String factoryId);

    /**
     * 备货看板「可发」：发货认的仓 ({@code WarehouseResolver.salesShipmentWarehouseIds}) 里、
     * 未过期（到期日当天仍可发）、公司自有、指定单位的可用量。
     *
     * <p>与 {@link #sumSaleableQuantityByProductTypeAndUnitExcludeRd}（覆盖率用，不看到期日）并存。
     */
    @Query("SELECT COALESCE(SUM(b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity), 0) " +
            "FROM FinishedGoodsBatch b " +
            "WHERE b.factoryId = :factoryId AND b.warehouseId IN :warehouseIds " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.unit = :unit " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.expireDate IS NULL OR b.expireDate >= :today) " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0")
    BigDecimal sumShippableQuantityByProductTypeAndWarehousesAndUnit(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("warehouseIds") Collection<String> warehouseIds,
            @Param("unit") String unit,
            @Param("today") java.time.LocalDate today);

    /**
     * SP10 §RD-1: 汇总可售成品库存，排除研发/中试库 (warehouse code = WH-RD).
     *
     * <p>备货看板覆盖率计算用。仅统计非研发仓库的指定单位可用量，确保试制产出
     * (进研发库) 不干扰生产计划决策。
     *
     * <p>注意: {@link #sumAvailableQuantityByProductTypeAndUnit} 不过滤研发库，
     * 保留给研发查阅；此方法是备货看板入口的正确调用。
     *
     * @param factoryId      工厂 ID
     * @param productTypeId  产品类型 ID
     * @param unit           库存单位，传 {@code "盒"}
     * @param rdWarehouseCode 研发库 code（传 {@link com.cretas.aims.entity.factory.WarehouseCodes#WH_RD}），用于 JOIN 排除
     * @since SP10 §RD-1 (V20261023_01)
     */
    @Query("SELECT COALESCE(SUM(b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity), 0) " +
            "FROM FinishedGoodsBatch b, com.cretas.aims.entity.factory.FactoryWarehouse w " +
            "WHERE b.warehouseId = w.id AND w.factoryId = :factoryId AND w.code <> :rdWarehouseCode " +
            "AND b.factoryId = :factoryId " +
            "AND b.productTypeId = :productTypeId " +
            "AND b.unit = :unit " +
            "AND b.status = 'AVAILABLE' " +
            "AND (b.ownership IS NULL OR b.ownership = com.cretas.aims.entity.enums.InventoryOwnership.COMPANY_OWNED) " +
            "AND (b.producedQuantity - b.shippedQuantity - b.sampleConsumedQuantity - b.reservedQuantity) > 0")
    BigDecimal sumSaleableQuantityByProductTypeAndUnitExcludeRd(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("unit") String unit,
            @Param("rdWarehouseCode") String rdWarehouseCode);

    /**
     * APS v2 经验日产能的取数: 某产品在 [from, to] 里每天、每个单位的<b>生产</b>成品入库量。
     * 生产 = 挂了生产计划 (production_plan_id 非空); 排除退货入库 (return_order_item_id) 与已撤回 (REVERSED)。
     * 调拨入库 / 手工入库不挂计划, 自然不计。返回 [productionDate, unit, SUM(producedQuantity)]。
     */
    @Query("SELECT b.productionDate, b.unit, SUM(b.producedQuantity) FROM FinishedGoodsBatch b " +
            "WHERE b.factoryId = :factoryId AND b.productTypeId = :productTypeId " +
            "AND b.productionPlanId IS NOT NULL AND b.returnOrderItemId IS NULL " +
            "AND b.status <> 'REVERSED' AND b.productionDate >= :fromDate AND b.productionDate <= :toDate " +
            "GROUP BY b.productionDate, b.unit")
    List<Object[]> sumProductionOutputByDayAndUnit(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("fromDate") java.time.LocalDate fromDate,
            @Param("toDate") java.time.LocalDate toDate);

    /**
     * APS v2 已报产出: 某生产计划已经入库的成品, 按产品与单位汇总 (口径同上)。
     * 返回 [productTypeId, unit, SUM(producedQuantity)]。
     */
    @Query("SELECT b.productTypeId, b.unit, SUM(b.producedQuantity) FROM FinishedGoodsBatch b " +
            "WHERE b.factoryId = :factoryId AND b.productionPlanId = :planId " +
            "AND b.returnOrderItemId IS NULL AND b.status <> 'REVERSED' " +
            "GROUP BY b.productTypeId, b.unit")
    List<Object[]> sumProductionOutputByPlan(
            @Param("factoryId") String factoryId,
            @Param("planId") String planId);

    /**
     * One factory-scoped left join for the quality box-equivalent read.  The
     * edge predicates deliberately live in the join so a missing shipment edge
     * leaves the physical stock row present and is reported as an uncertainty,
     * rather than being silently turned into zero.
     */
    @Query(value = """
            SELECT fg.factory_id AS "factoryId",
                   fg.id AS "finishedGoodsBatchId",
                   fg.batch_number AS "batchNumber",
                   fg.produced_quantity AS "producedQuantity",
                   fg.shipped_quantity AS "shippedQuantity",
                   fg.sample_consumed_quantity AS "sampleConsumedQuantity",
                   fg.reserved_quantity AS "reservedQuantity",
                   fg.unit AS "finishedUnit",
                   fg.packaging_unit AS "finishedPackagingUnit",
                   fg.packaging_base_unit AS "finishedPackagingBaseUnit",
                   fg.packaging_factor AS "finishedPackagingFactor",
                   fg.status AS "finishedStatus",
                   e.id AS "edgeId",
                   e.target_id AS "shipmentId",
                   e.quantity_used AS "edgeQuantity",
                   e.unit AS "edgeUnit",
                   dr.id AS "deliveryRecordId",
                   CAST(di.id AS varchar) AS "deliveryItemId",
                   di.delivered_quantity AS "deliveredQuantity",
                   di.unit AS "deliveryUnit",
                   di.packaging_unit AS "deliveryPackagingUnit",
                   di.packaging_base_unit AS "deliveryPackagingBaseUnit",
                   di.packaging_factor AS "deliveryPackagingFactor",
                   c.id AS "customerId",
                   c.name AS "customerName"
            FROM finished_goods_batches fg
            LEFT JOIN batch_lineage_edges e
              ON e.factory_id = fg.factory_id
             AND e.source_id = fg.id
             AND e.target_id IN (:shipmentIds)
             AND e.source_type = 'FINISHED_BATCH'
             AND e.target_type = 'SHIPMENT_RECORD'
             AND e.edge_type = 'FINISHED_TO_SHIPMENT'
             AND e.deleted_at IS NULL
             AND jsonb_extract_path_text(e.meta, 'shipmentCarrier') = 'SALES_DELIVERY_RECORD'
             AND jsonb_extract_path_text(e.meta, 'origin') = 'SALES_DELIVERY_SHIPMENT'
             AND jsonb_extract_path_text(e.meta, 'deliveryItemId') IS NOT NULL
             AND EXISTS (SELECT 1 FROM sales_delivery_records dr0
                           WHERE dr0.id = e.target_id
                             AND dr0.factory_id = fg.factory_id
                             AND COALESCE(dr0.record_role, 'LEGACY') <> 'MASTER'
                             AND dr0.status IN ('SHIPPED', 'DELIVERED')
                             AND dr0.deleted_at IS NULL)
            LEFT JOIN sales_delivery_records dr
              ON dr.id = e.target_id
             AND dr.factory_id = fg.factory_id
             AND COALESCE(dr.record_role, 'LEGACY') <> 'MASTER'
             AND dr.status IN ('SHIPPED', 'DELIVERED')
             AND dr.deleted_at IS NULL
            LEFT JOIN sales_delivery_items di
              ON di.delivery_record_id = dr.id
             AND CAST(di.id AS varchar) = jsonb_extract_path_text(e.meta, 'deliveryItemId')
             AND di.product_type_id = fg.product_type_id
             AND di.deleted_at IS NULL
            LEFT JOIN customers c
              ON c.id = dr.customer_id
             AND c.factory_id = fg.factory_id
             AND c.deleted_at IS NULL
            WHERE fg.factory_id = :factoryId
              AND fg.deleted_at IS NULL
              AND fg.id IN (:finishedGoodsBatchIds)
            ORDER BY fg.id, e.id
            """, nativeQuery = true)
    List<SupplyImpactBoxExposureRow> findSupplyImpactBoxExposureRows(
            @Param("factoryId") String factoryId,
            @Param("finishedGoodsBatchIds") Collection<String> finishedGoodsBatchIds,
            @Param("shipmentIds") Collection<String> shipmentIds);

    /**
     * B291 入库流水汇总 (只读): 入库时间 created_at 在 [fromTime, toTime) 内的成品批次, 按单位与是否生产入库分组。
     * 生产入库口径同 {@link #sumProductionOutputByDayAndUnit}: 挂生产计划、非退货入库; 已撤回 (REVERSED) 不计。
     * 入库数量 = produced_quantity 扣掉入库后记在 finished_goods_adjustment_log 的改动 (after - before), 不是当前余量。
     * 返回 [unit, productionInbound(boolean), batchCount, inboundQuantity, reconstructedBatchCount]。
     */
    @Query(value = "SELECT TRIM(f.unit), (f.production_plan_id IS NOT NULL AND f.return_order_item_id IS NULL), "
            + "COUNT(*), SUM(f.produced_quantity - COALESCE(l.delta, 0)), COUNT(l.delta) "
            + "FROM finished_goods_batches f "
            + "LEFT JOIN (SELECT batch_id, SUM(after_produced - before_produced) AS delta "
            + "           FROM finished_goods_adjustment_log WHERE factory_id = :factoryId "
            + "           GROUP BY batch_id) l ON l.batch_id = f.id "
            + "WHERE f.factory_id = :factoryId AND f.deleted_at IS NULL AND f.status <> 'REVERSED' "
            + "AND f.created_at >= :fromTime AND f.created_at < :toTime "
            + "GROUP BY TRIM(f.unit), (f.production_plan_id IS NOT NULL AND f.return_order_item_id IS NULL)",
            nativeQuery = true)
    List<Object[]> sumInboundFlowByUnit(@Param("factoryId") String factoryId,
                                        @Param("fromTime") java.time.LocalDateTime fromTime,
                                        @Param("toTime") java.time.LocalDateTime toTime);
}
