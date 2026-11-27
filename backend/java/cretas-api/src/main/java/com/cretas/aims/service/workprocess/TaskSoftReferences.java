package com.cretas.aims.service.workprocess;

import jakarta.persistence.EntityManager;

public enum TaskSoftReferences {
    NONE, REPORT, INVENTORY, CHECKIN;

    /**
     * 检查没有外键的引用，包括历史行。打卡任务 ID 是字符串，其余两列为 bigint。
     * 重钉只检查指定工艺实例，整单撤回检查整批（包括没有工艺实例的哨兵任务）。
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
}
