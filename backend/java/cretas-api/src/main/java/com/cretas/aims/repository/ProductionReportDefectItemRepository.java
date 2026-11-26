package com.cretas.aims.repository;

import com.cretas.aims.entity.ProductionReportDefectItem;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public interface ProductionReportDefectItemRepository
        extends JpaRepository<ProductionReportDefectItem, ProductionReportDefectItem.Key> {

    @Query("""
            SELECT d FROM ProductionReportDefectItem d, ProductionReport r
             WHERE r.id = d.reportId AND r.factoryId = d.factoryId AND r.deletedAt IS NULL
               AND r.factoryId = :factoryId AND r.batchId = :batchId AND d.reportId = :reportId
             ORDER BY d.codeSnapshot
            """)
    List<ProductionReportDefectItem> findForReport(@Param("factoryId") String factoryId,
            @Param("batchId") Long batchId, @Param("reportId") Long reportId);

    // Compare each report with its own allocation before aggregating by process and unit.
    // If a later correction reduces the total below the captured allocation, no item-level
    // split can be inferred. Its original detail stays available and the current total is unassigned.
    @Query(value = """
            WITH reports AS (
                SELECT r.id, r.defect_quantity, r.output_unit AS unit, t.work_process_id AS process_id
                  FROM production_reports r
                  LEFT JOIN work_process_tasks t ON t.id = r.work_process_task_id AND t.factory_id = r.factory_id
                 WHERE r.factory_id = :factoryId AND r.deleted_at IS NULL
                   AND r.status IN ('SUBMITTED', 'APPROVED') AND r.defect_quantity > 0
                   AND r.report_date BETWEEN :fromDate AND :toDate
                   AND (CAST(:processId AS varchar) IS NULL OR t.work_process_id = :processId)
            ), allocated AS (
                SELECT d.report_id, SUM(d.quantity) AS quantity
                  FROM production_report_defect_items d JOIN reports r ON r.id = d.report_id
                 WHERE d.factory_id = :factoryId
                 GROUP BY d.report_id
            ), quantities AS (
                SELECT r.process_id, r.unit, d.defect_item_id, d.code_snapshot, d.name_snapshot, d.quantity
                  FROM reports r
                  JOIN allocated a ON a.report_id = r.id AND a.quantity <= r.defect_quantity
                  JOIN production_report_defect_items d ON d.report_id = r.id AND d.factory_id = :factoryId
                UNION ALL
                SELECT r.process_id, r.unit, NULL, NULL, NULL,
                       r.defect_quantity - CASE WHEN a.quantity <= r.defect_quantity THEN a.quantity ELSE 0 END
                  FROM reports r LEFT JOIN allocated a ON a.report_id = r.id
            )
            SELECT process_id AS "workProcessId", unit, defect_item_id AS "defectItemId",
                   code_snapshot AS code, name_snapshot AS name, SUM(quantity) AS quantity
              FROM quantities
             WHERE quantity > 0
             GROUP BY process_id, unit, defect_item_id, code_snapshot, name_snapshot
             ORDER BY process_id, unit, defect_item_id NULLS LAST, code_snapshot, name_snapshot
            """, nativeQuery = true)
    List<DistributionRow> distribution(@Param("factoryId") String factoryId,
            @Param("processId") String processId, @Param("fromDate") LocalDate fromDate,
            @Param("toDate") LocalDate toDate);

    interface DistributionRow {
        String getWorkProcessId();
        String getUnit();
        UUID getDefectItemId();
        String getCode();
        String getName();
        BigDecimal getQuantity();
    }
}
