package com.cretas.aims.repository.inventory;

import com.cretas.aims.entity.inventory.SalesDeliveryItem;
import com.cretas.aims.entity.enums.SalesDeliveryStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import jakarta.persistence.LockModeType;

@Repository
public interface SalesDeliveryItemRepository extends JpaRepository<SalesDeliveryItem, Long> {

    /** Factory-scoped delivery-line lookup used before any AI recommendation or allocation. */
    @Query("SELECT i FROM SalesDeliveryItem i JOIN i.deliveryRecord d "
            + "WHERE i.id = :id AND d.factoryId = :factoryId")
    Optional<SalesDeliveryItem> findByIdAndDeliveryRecordFactoryId(
            @Param("id") Long id, @Param("factoryId") String factoryId);

    @Query("SELECT i FROM SalesDeliveryItem i JOIN FETCH i.deliveryRecord d "
            + "WHERE i.id IN :ids AND d.factoryId = :factoryId")
    List<SalesDeliveryItem> findRecallAllocationLines(@Param("factoryId") String factoryId,
            @Param("ids") Collection<Long> ids);

    /**
     * A legacy delivery line can describe the entire batch deduction only when there are
     * no allocations for that line. With allocations, this column may hold just the first batch.
     */
    @Query("""
            SELECT i FROM SalesDeliveryItem i JOIN FETCH i.deliveryRecord d
            WHERE d.factoryId = :factoryId AND i.finishedGoodsBatchId IN :batchIds
              AND d.status IN :statuses AND (d.recordRole IS NULL OR d.recordRole <> 'MASTER')
              AND NOT EXISTS (
                SELECT 1 FROM SalesDeliveryItemBatchAllocation a
                WHERE a.factoryId = :factoryId AND a.deliveryItemId = CAST(i.id AS string))
            ORDER BY d.deliveryNumber, i.id
            """)
    List<SalesDeliveryItem> findLegacyShippedLinesForRecall(@Param("factoryId") String factoryId,
            @Param("batchIds") Collection<String> batchIds, @Param("statuses") List<SalesDeliveryStatus> statuses);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM SalesDeliveryItem i WHERE i.id = :id")
    Optional<SalesDeliveryItem> findByIdForUpdate(@Param("id") Long id);

    /** Locks every line of one delivery in deterministic id order before ship/cancel mutations. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM SalesDeliveryItem i WHERE i.deliveryRecordId = :deliveryRecordId ORDER BY i.id")
    List<SalesDeliveryItem> findByDeliveryRecordIdForUpdate(
            @Param("deliveryRecordId") String deliveryRecordId);

    /** Actual deduction quantities are in each batch's native unit; allocation intent is not cost truth. */
    @Query(value = """
        SELECT r.delivery_date, e.quantity_used,
               CASE WHEN jsonb_extract_path_text(e.meta,'costAdjustedMonth') IS NULL THEN b.unit_cost END,
               COALESCE(b.product_type_id,i.product_type_id), b.batch_number,
               COALESCE(i.product_name,b.product_name), r.delivery_number,
               i.id, i.delivered_quantity, i.unit, b.unit, p.grams_per_unit,
               i.packaging_unit,i.packaging_base_unit,i.packaging_factor,
               b.packaging_unit,b.packaging_base_unit,b.packaging_factor,e.id,
               (SELECT COUNT(*) FROM sales_delivery_item_batch_allocations a
                WHERE a.factory_id=r.factory_id AND a.delivery_item_id=CAST(i.id AS varchar) AND a.deleted_at IS NULL),e.unit,
               CASE WHEN b.unit_cost IS NOT NULL THEN jsonb_extract_path_text(e.meta,'costAdjustedMonth') END
        FROM sales_delivery_items i JOIN sales_delivery_records r ON r.id=i.delivery_record_id
        LEFT JOIN batch_lineage_edges e ON e.factory_id=r.factory_id AND e.target_id=r.id
            AND e.target_type='SHIPMENT_RECORD' AND e.source_type='FINISHED_BATCH'
            AND e.edge_type='FINISHED_TO_SHIPMENT' AND e.deleted_at IS NULL
            AND jsonb_extract_path_text(e.meta,'shipmentCarrier')='SALES_DELIVERY_RECORD'
            AND jsonb_extract_path_text(e.meta,'origin')='SALES_DELIVERY_SHIPMENT'
            AND jsonb_extract_path_text(e.meta,'deliveryItemId')=CAST(i.id AS varchar)
        LEFT JOIN finished_goods_batches b ON b.id=e.source_id
            AND b.factory_id=r.factory_id AND b.product_type_id=i.product_type_id AND b.deleted_at IS NULL
        LEFT JOIN product_types p ON p.id=i.product_type_id AND p.factory_id=r.factory_id AND p.deleted_at IS NULL
        WHERE r.factory_id=:factoryId AND r.delivery_date BETWEEN :startDate AND :endDate
          AND COALESCE(r.record_role,'LEGACY')<>'MASTER'
          AND r.status IN ('SHIPPED','DELIVERED') AND i.deleted_at IS NULL AND r.deleted_at IS NULL
        ORDER BY r.delivery_date,r.id,i.id,e.id
        """, nativeQuery = true)
    List<Object[]> findShippedCostSources(@Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate, @Param("endDate") LocalDate endDate);

    /** Columns: [date, nativeQty, nativeUnitCost, product, batch, name, delivery, nativeUnit]. */
    default List<Object[]> findShippedMovementsForLedger(String factoryId, LocalDate startDate, LocalDate endDate) {
        return ShipmentCostRows.movements(findShippedCostSources(factoryId, startDate, endDate));
    }

    @Query(value = """
        SELECT r.delivery_date, e.quantity_used,
               CASE WHEN jsonb_extract_path_text(e.meta,'costAdjustedMonth') IS NULL THEN b.unit_cost END,
               COALESCE(b.product_type_id,i.product_type_id), b.batch_number,
               COALESCE(i.product_name,b.product_name), r.delivery_number,
               i.id, i.delivered_quantity, i.unit, b.unit, p.grams_per_unit,
               i.packaging_unit,i.packaging_base_unit,i.packaging_factor,
               b.packaging_unit,b.packaging_base_unit,b.packaging_factor,e.id,
               (SELECT COUNT(*) FROM sales_delivery_item_batch_allocations a
                WHERE a.factory_id=r.factory_id AND a.delivery_item_id=CAST(i.id AS varchar) AND a.deleted_at IS NULL),e.unit
        FROM sales_delivery_items i JOIN sales_delivery_records r ON r.id=i.delivery_record_id
        JOIN sales_orders so ON so.id=r.sales_order_id AND so.factory_id=r.factory_id AND so.deleted_at IS NULL
        LEFT JOIN batch_lineage_edges e ON e.factory_id=r.factory_id AND e.target_id=r.id
            AND e.target_type='SHIPMENT_RECORD' AND e.source_type='FINISHED_BATCH'
            AND e.edge_type='FINISHED_TO_SHIPMENT' AND e.deleted_at IS NULL
            AND jsonb_extract_path_text(e.meta,'shipmentCarrier')='SALES_DELIVERY_RECORD'
            AND jsonb_extract_path_text(e.meta,'origin')='SALES_DELIVERY_SHIPMENT'
            AND jsonb_extract_path_text(e.meta,'deliveryItemId')=CAST(i.id AS varchar)
        LEFT JOIN finished_goods_batches b ON b.id=e.source_id
            AND b.factory_id=r.factory_id AND b.product_type_id=i.product_type_id AND b.deleted_at IS NULL
        LEFT JOIN product_types p ON p.id=i.product_type_id AND p.factory_id=r.factory_id AND p.deleted_at IS NULL
        WHERE so.created_by IN (:owners) AND r.factory_id=:factoryId AND r.delivery_date BETWEEN :startDate AND :endDate
          AND COALESCE(r.record_role,'LEGACY')<>'MASTER'
          AND r.status IN ('SHIPPED','DELIVERED') AND i.deleted_at IS NULL AND r.deleted_at IS NULL
        ORDER BY r.delivery_date,r.id,i.id,e.id
        """, nativeQuery = true)
    List<Object[]> findShippedCostSourcesInSourceOwnerScope(@Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate, @Param("endDate") LocalDate endDate,
            @Param("owners") java.util.Collection<Long> owners);

    /** Identical lineage/unit cost semantics for source-owner restricted ledgers. */
    default List<Object[]> findShippedMovementsForLedgerInSourceOwnerScope(
            String factoryId, LocalDate startDate, LocalDate endDate, java.util.Collection<Long> owners) {
        if (owners.isEmpty()) return List.of();
        return ShipmentCostRows.movements(findShippedCostSourcesInSourceOwnerScope(factoryId, startDate, endDate, owners));
    }

    default Object[] aggregateShippedCogs(String factoryId, LocalDate startDate, LocalDate endDate) {
        return ShipmentCostRows.aggregate(ShipmentCostRows.forCarryover(findShippedCostSources(factoryId, startDate, endDate)), false);
    }

    default Object[] aggregateMissingCost(String factoryId, LocalDate startDate, LocalDate endDate) {
        return ShipmentCostRows.aggregate(ShipmentCostRows.forCarryover(findShippedCostSources(factoryId, startDate, endDate)), true);
    }
}
