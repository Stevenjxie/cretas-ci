package com.cretas.aims.service.workprocess;

import jakarta.persistence.EntityManager;

public enum TaskSoftReferences {
    NONE, REPORT, INVENTORY, CHECKIN;

    /**
     * 检查没有外键的引用，包括历史行。打卡任务 ID 是字符串，其余两列为 bigint。
     * 重钉会物理删除任务，指定工艺实例下的历史引用也必须保留。
     */
    public static TaskSoftReferences firstInBatch(EntityManager entityManager, String factoryId,
                                                   Long batchId, Long instanceId) {
        String result = (String) entityManager.createNativeQuery("""
                WITH batch_tasks AS (
                    SELECT id FROM work_process_tasks
                    WHERE factory_id = :factory AND production_batch_id = :batch
                      AND (CAST(:instance AS bigint) IS NULL OR workflow_instance_id = :instance)
                )
                SELECT CASE
                    WHEN EXISTS (SELECT 1 FROM production_reports r
                                 JOIN batch_tasks t ON r.work_process_task_id = t.id) THEN 'REPORT'
                    WHEN EXISTS (SELECT 1 FROM semi_finished_inventory s
                                 JOIN batch_tasks t ON s.source_work_process_task_id = t.id) THEN 'INVENTORY'
                    WHEN EXISTS (SELECT 1 FROM process_checkin_records c
                                 JOIN batch_tasks t ON c.process_task_id = t.id::text) THEN 'CHECKIN'
                    ELSE 'NONE'
                END
                """)
                .setParameter("factory", factoryId)
                .setParameter("batch", batchId)
                .setParameter("instance", instanceId)
                .getSingleResult();
        return valueOf(result);
    }

    /** 归档保留任务行。只拦仍依赖活任务、且整单撤回不会处理的引用。 */
    public static TaskSoftReferences firstOutsideReversal(EntityManager entityManager, String factoryId, Long batchId) {
        String result = (String) entityManager.createNativeQuery("""
                WITH batch_tasks AS (
                    SELECT id FROM work_process_tasks
                    WHERE factory_id = :factory AND production_batch_id = :batch AND deleted_at IS NULL
                ), batch_reports AS (
                    SELECT id FROM production_reports
                    WHERE factory_id = :factory AND batch_id = :batch
                      AND report_type = 'YIELD' AND deleted_at IS NULL
                )
                SELECT CASE
                    WHEN EXISTS (SELECT 1 FROM production_reports r
                                 JOIN batch_tasks t ON r.work_process_task_id = t.id
                                 WHERE r.factory_id = :factory AND r.deleted_at IS NULL
                                   AND NOT EXISTS (SELECT 1 FROM batch_reports b WHERE b.id = r.id)) THEN 'REPORT'
                    WHEN EXISTS (SELECT 1 FROM semi_finished_inventory s
                                 JOIN batch_tasks t ON s.source_work_process_task_id = t.id
                                 WHERE s.factory_id = :factory AND s.deleted_at IS NULL
                                   AND NOT EXISTS (
                                       SELECT 1 FROM semi_finished_inventory_transactions x
                                       JOIN batch_reports b ON b.id = x.report_id
                                       WHERE x.factory_id = :factory AND x.semi_finished_id = s.id
                                         AND x.txn_type = 'IN')
                                   AND (COALESCE(s.available_quantity, 0) > 0
                                        OR COALESCE(s.produced_quantity, 0) > 0)) THEN 'INVENTORY'
                    WHEN EXISTS (SELECT 1 FROM process_checkin_records c
                                 JOIN batch_tasks t ON c.process_task_id = t.id::text
                                 WHERE c.factory_id = :factory AND c.deleted_at IS NULL
                                   AND c.batch_id IS DISTINCT FROM :batch
                                   AND c.status = 'CHECKED_IN') THEN 'CHECKIN'
                    ELSE 'NONE'
                END
                """)
                .setParameter("factory", factoryId)
                .setParameter("batch", batchId)
                .getSingleResult();
        // 本批报工的 IN/REVERSE 流水由整单撤回的台账校验和冲销逻辑处理。
        // first_article_inspections、production_report_corrections 故意不拦：
        // 它们用于历史追溯，归档保留任务行和引用 ID。
        return valueOf(result);
    }

    public record OutsourceBlocker(String orderNo) {}

    public static OutsourceBlocker blockingOutsourceOrder(EntityManager entityManager, String factoryId, Long batchId) {
        Object[] result = (Object[]) entityManager.createNativeQuery("""
                WITH batch_tasks AS (
                    SELECT id, is_outsourced, outsource_line_id FROM work_process_tasks
                    WHERE factory_id = :factory AND production_batch_id = :batch AND deleted_at IS NULL
                ), linked_orders AS (
                    SELECT t.id AS task_id, l.id AS line_id, o.order_no, o.status
                    FROM batch_tasks t
                    JOIN outsource_order_lines l
                      ON l.factory_id = :factory AND l.deleted_at IS NULL
                     AND (l.work_process_task_id = t.id OR l.id = t.outsource_line_id)
                    JOIN outsource_orders o
                      ON o.id = l.order_id AND o.factory_id = :factory AND o.deleted_at IS NULL
                )
                SELECT
                    (SELECT min(order_no) FROM linked_orders WHERE status NOT IN ('CLOSED', 'CANCELLED')),
                    EXISTS (SELECT 1 FROM batch_tasks t
                     WHERE t.is_outsourced = true AND NOT EXISTS (
                         SELECT 1 FROM linked_orders o WHERE o.task_id = t.id
                           AND o.line_id = t.outsource_line_id AND o.status IN ('CLOSED', 'CANCELLED')
                     ))
                """)
                .setParameter("factory", factoryId)
                .setParameter("batch", batchId)
                .getSingleResult();
        String orderNo = (String) result[0];
        return orderNo != null || Boolean.TRUE.equals(result[1]) ? new OutsourceBlocker(orderNo) : null;
    }

    public static String blockingDeviationCase(EntityManager entityManager, String factoryId, Long batchId) {
        return (String) entityManager.createNativeQuery("""
                SELECT min(c.id) FROM process_param_deviation_case_details d
                JOIN shortage_cases c ON c.id = d.case_id AND c.factory_id = d.factory_id
                WHERE d.factory_id = :factory AND d.deleted_at IS NULL AND c.deleted_at IS NULL
                  AND (d.production_batch_id = :batch OR d.work_process_task_id IN (
                      SELECT id FROM work_process_tasks
                      WHERE factory_id = :factory AND production_batch_id = :batch AND deleted_at IS NULL
                  ))
                  AND c.stage NOT IN ('CLOSED', 'CANCELLED', 'MANUAL')
                """)
                .setParameter("factory", factoryId)
                .setParameter("batch", batchId)
                .getSingleResult();
    }
}
