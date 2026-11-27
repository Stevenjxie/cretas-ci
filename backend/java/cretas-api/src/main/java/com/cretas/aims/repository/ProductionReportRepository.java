package com.cretas.aims.repository;

import com.cretas.aims.dto.yield.CostLaborReport;
import com.cretas.aims.entity.ProductionReport;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Repository
public interface ProductionReportRepository extends JpaRepository<ProductionReport, Long> {

    @Query("""
        select new com.cretas.aims.dto.yield.CostLaborReport(
            r.id, r.reportDate, r.reportType, r.reportKind,
            coalesce(t.workProcessId, nullif(r.processCategory, '')),
            coalesce(cast(function('jsonb_extract_path_text', r.customFields, 'processEntryProcessName') as string),
                wp.processName, nullif(r.processCategory, '')),
            coalesce(nullif(r.processCategory, ''),
                cast(function('jsonb_extract_path_text', r.customFields, 'processEntryProcessCategory') as string),
                wp.processCategory),
            coalesce(r.productTypeId, t.productTypeId, b.productTypeId, p.productTypeId),
            coalesce(product.name, r.productName), p.id, p.planNumber, r.workerId, r.reporterName,
            r.goodQuantity, r.outputUnit, r.totalWorkMinutes, r.totalWorkers, r.laborSegments)
        from ProductionReport r
        left join WorkProcessTask t on t.id = r.workProcessTaskId and t.factoryId = r.factoryId
        left join WorkProcess wp on wp.id = t.workProcessId and wp.factoryId = r.factoryId
        left join ProductionBatch b on b.id = coalesce(r.batchId, t.productionBatchId) and b.factoryId = r.factoryId
        left join ProductionPlan p on p.id = b.productionPlanId and p.factoryId = r.factoryId
        left join ProductType product on product.id = coalesce(r.productTypeId, t.productTypeId, b.productTypeId, p.productTypeId)
            and product.factoryId = r.factoryId
        where r.factoryId = :factoryId and r.deletedAt is null
          and r.reportDate between :startDate and :endDate
          and r.status in (SUBMITTED, APPROVED)
          and r.reportType in ('HOURS', 'PROGRESS', 'YIELD')
          and coalesce(r.reportKind, '') <> 'INPUT'
          and (r.reportType <> 'YIELD' or r.reportKind is not null or r.outputQuantity is not null
               or r.totalWorkMinutes is not null)
          and (:process = '' or t.workProcessId = :process or wp.processName = :process
               or r.processCategory = :process or wp.processCategory = :process
               or cast(function('jsonb_extract_path_text', r.customFields, 'processEntryProcessName') as string) = :process
               or cast(function('jsonb_extract_path_text', r.customFields, 'processEntryProcessCategory') as string) = :process)
          and (:productId = '' or coalesce(r.productTypeId, t.productTypeId, b.productTypeId, p.productTypeId) = :productId)
          and (:orderFilter = '' or p.id = :orderFilter or p.planNumber = :orderFilter)
          and coalesce(r.productTypeId, '') not in (:excludedProducts)
          and coalesce(t.productTypeId, '') not in (:excludedProducts)
          and coalesce(b.productTypeId, '') not in (:excludedProducts)
          and coalesce(p.productTypeId, '') not in (:excludedProducts)
          and coalesce(b.productionPlanId, '') not in (:excludedPlans)
        order by r.reportDate desc, r.id desc
        """)
    List<CostLaborReport> findForLaborReview(@Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate, @Param("endDate") LocalDate endDate,
            @Param("process") String process, @Param("productId") String productId,
            @Param("orderFilter") String order, @Param("excludedProducts") List<String> excludedProducts,
            @Param("excludedPlans") List<String> excludedPlans, Pageable limit);

    @Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ProductionReport r WHERE r.id = :id AND r.factoryId = :factoryId AND r.deletedAt IS NULL")
    Optional<ProductionReport> findByIdAndFactoryIdForUpdate(@Param("id") Long id,
                                                              @Param("factoryId") String factoryId);

    Page<ProductionReport> findByFactoryIdAndSettledFalseAndStatusInAndDeletedAtIsNull(
            String factoryId, java.util.Collection<ProductionReport.Status> statuses, Pageable pageable);

    /**
     * 幂等查重: 同一工厂 + 同一客户端请求号 的未删报工。
     *
     * <p>2026-08-17 生产实测双扣(领 0.5 扣了 1.0)后加的。
     * 命中就返回原来那条的结果, ⛔ 不新建、不报错。
     */
    java.util.Optional<ProductionReport> findFirstByFactoryIdAndWorkProcessTaskIdAndClientRequestIdAndDeletedAtIsNull(
            String factoryId, Long workProcessTaskId, String clientRequestId);


    // ==================== AUDIT-004 辅料按锅平摊 ====================

    /** 某共享锅的总产出量 (Σ output_quantity), 用于辅料按产出量分摊。 */
    @Query("SELECT COALESCE(SUM(r.outputQuantity), 0) FROM ProductionReport r " +
           "WHERE r.factoryId = :factoryId AND r.auxPotNo = :auxPotNo AND r.deletedAt IS NULL")
    BigDecimal sumOutputByAuxPotNo(@Param("factoryId") String factoryId, @Param("auxPotNo") String auxPotNo);

    // ==================== 列表查询 ====================

    Page<ProductionReport> findByFactoryIdAndDeletedAtIsNull(
            String factoryId, Pageable pageable);

    Page<ProductionReport> findByFactoryIdAndReportTypeAndDeletedAtIsNull(
            String factoryId, String reportType, Pageable pageable);

    Page<ProductionReport> findByFactoryIdAndReportDateBetweenAndDeletedAtIsNull(
            String factoryId, LocalDate startDate, LocalDate endDate, Pageable pageable);

    Page<ProductionReport> findByFactoryIdAndReportTypeAndReportDateBetweenAndDeletedAtIsNull(
            String factoryId, String reportType, LocalDate startDate, LocalDate endDate, Pageable pageable);

    // ==================== 按状态查询 ====================

    long countByFactoryIdAndStatusAndDeletedAtIsNull(String factoryId, ProductionReport.Status status);

    Page<ProductionReport> findByFactoryIdAndStatusAndDeletedAtIsNull(
            String factoryId, ProductionReport.Status status, Pageable pageable);

    // ==================== SmartBI同步 ====================

    List<ProductionReport> findByFactoryIdAndSyncedToSmartbiFalseAndDeletedAtIsNull(String factoryId);

    @Query("SELECT DISTINCT r.factoryId FROM ProductionReport r WHERE r.syncedToSmartbi = false AND r.deletedAt IS NULL")
    List<String> findDistinctFactoryIdsWithUnsyncedReports();

    // ==================== 汇总统计 ====================

    @Query(value = """
        SELECT
            COALESCE(SUM(CAST(output_quantity AS DECIMAL(12,2))), 0) as total_output,
            COALESCE(SUM(CAST(good_quantity AS DECIMAL(12,2))), 0) as total_good,
            COALESCE(SUM(CAST(defect_quantity AS DECIMAL(12,2))), 0) as total_defect,
            COUNT(*) as report_count
        FROM production_reports
        WHERE factory_id = :factoryId
          AND report_type = 'PROGRESS'
          AND report_date BETWEEN :startDate AND :endDate
          AND deleted_at IS NULL
        """, nativeQuery = true)
    Map<String, Object> getProgressSummary(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    @Query(value = """
        SELECT
            COALESCE(SUM(total_work_minutes), 0) as total_minutes,
            COALESCE(SUM(total_workers), 0) as total_workers,
            COALESCE(SUM(CAST(operation_volume AS DECIMAL(10,2))), 0) as total_volume,
            COUNT(*) as report_count
        FROM production_reports
        WHERE factory_id = :factoryId
          AND report_type = 'HOURS'
          AND report_date BETWEEN :startDate AND :endDate
          AND deleted_at IS NULL
        """, nativeQuery = true)
    Map<String, Object> getHoursSummary(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    @Query(value = """
        SELECT COUNT(*) FROM production_reports
        WHERE factory_id = :factoryId
          AND report_date = :date
          AND deleted_at IS NULL
        """, nativeQuery = true)
    long countByFactoryIdAndDate(
            @Param("factoryId") String factoryId,
            @Param("date") LocalDate date);

    // ==================== 生产分析 ====================

    @Query(value = """
        SELECT
            report_date as date,
            COALESCE(SUM(CAST(output_quantity AS DECIMAL(12,2))), 0) as output,
            COALESCE(SUM(CAST(good_quantity AS DECIMAL(12,2))), 0) as good,
            COALESCE(SUM(CAST(defect_quantity AS DECIMAL(12,2))), 0) as defect,
            COUNT(*) as report_count
        FROM production_reports
        WHERE factory_id = :factoryId
          AND report_type = 'PROGRESS'
          AND report_date BETWEEN :startDate AND :endDate
          AND deleted_at IS NULL
        GROUP BY report_date
        ORDER BY report_date
        """, nativeQuery = true)
    List<Map<String, Object>> getDailyProductionTrend(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    @Query(value = """
        SELECT
            COALESCE(product_name, '未分类') as product_name,
            COALESCE(SUM(CAST(output_quantity AS DECIMAL(12,2))), 0) as output,
            COALESCE(SUM(CAST(good_quantity AS DECIMAL(12,2))), 0) as good,
            COALESCE(SUM(CAST(defect_quantity AS DECIMAL(12,2))), 0) as defect,
            COUNT(*) as report_count
        FROM production_reports
        WHERE factory_id = :factoryId
          AND report_type = 'PROGRESS'
          AND report_date BETWEEN :startDate AND :endDate
          AND deleted_at IS NULL
        GROUP BY product_name
        ORDER BY output DESC
        """, nativeQuery = true)
    List<Map<String, Object>> getProductBreakdown(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    /**
     * 按工序 × 单位 × 来源 (report_type) 汇总产出与不良, 供 ProductionAnalyticsServiceImpl 合并成「工序 × 单位」行。
     * <ul>
     *   <li>来源: 旧进度报工 PROGRESS (工序 = process_category) + 称重逐道报工 YIELD
     *       (工序 = 任务对应的 work_processes.process_name; 只取有产出的 OUTPUT / 旧式整合 (report_kind 为空) 行,
     *       INPUT / SEGMENT 行没有产出)。复审 M5: 原先只读 PROGRESS, 称重数据整片「没数据」。</li>
     *   <li>不同单位分行, 不相加。</li>
     *   <li>defect 只汇总清点过不良的行 (defect_quantity 非空): 全没清点 ⇒ defect 为 NULL (不知道), 不是 0;
     *       counted_output = 这些清点过的行的产出, defect_counted_count = 清点过的笔数。</li>
     * </ul>
     */
    @Query(value = """
        SELECT
            x.src AS source,
            x.process_category AS process_category,
            x.unit AS unit,
            COALESCE(SUM(x.output_q), 0) AS output,
            SUM(x.good_q) AS good,
            SUM(x.defect_q) AS defect,
            SUM(CASE WHEN x.defect_q IS NOT NULL THEN x.output_q END) AS counted_output,
            COUNT(x.defect_q) AS defect_counted_count,
            COUNT(*) AS report_count
        FROM (
            SELECT r.report_type AS src,
                   CASE WHEN r.report_type = 'YIELD'
                        THEN COALESCE(wp.process_name, r.process_category, '未分类')
                        ELSE COALESCE(r.process_category, '未分类') END AS process_category,
                   r.output_unit AS unit,
                   CAST(r.output_quantity AS DECIMAL(12,2)) AS output_q,
                   CAST(r.good_quantity AS DECIMAL(12,2)) AS good_q,
                   CAST(r.defect_quantity AS DECIMAL(12,2)) AS defect_q
            FROM production_reports r
            LEFT JOIN work_process_tasks t ON t.id = r.work_process_task_id AND t.factory_id = r.factory_id
            LEFT JOIN work_processes wp ON wp.id = t.work_process_id AND wp.factory_id = r.factory_id
            WHERE r.factory_id = :factoryId
              AND r.report_date BETWEEN :startDate AND :endDate
              AND r.deleted_at IS NULL
              AND (r.report_type = 'PROGRESS'
                   OR (r.report_type = 'YIELD' AND (r.report_kind IS NULL OR r.report_kind = 'OUTPUT')))
        ) x
        GROUP BY x.src, x.process_category, x.unit
        ORDER BY x.process_category, x.unit, x.src
        """, nativeQuery = true)
    List<Map<String, Object>> getProcessBreakdown(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    // ==================== 人效分析 ====================

    @Query(value = """
        SELECT
            p.worker_id,
            p.reporter_name as worker_name,
            COALESCE(SUM(CAST(p.output_quantity AS DECIMAL(12,2))), 0) as total_output,
            COALESCE(SUM(CAST(p.good_quantity AS DECIMAL(12,2))), 0) as total_good,
            COALESCE(SUM(CAST(p.defect_quantity AS DECIMAL(12,2))), 0) as total_defect,
            COALESCE(SUM(h.total_work_minutes), 0) as total_minutes,
            COUNT(DISTINCT p.report_date) as work_days
        FROM production_reports p
        LEFT JOIN production_reports h ON h.worker_id = p.worker_id
            AND h.factory_id = p.factory_id
            AND h.report_type = 'HOURS'
            AND h.report_date BETWEEN :startDate AND :endDate
            AND h.deleted_at IS NULL
        WHERE p.factory_id = :factoryId
          AND p.report_type = 'PROGRESS'
          AND p.report_date BETWEEN :startDate AND :endDate
          AND p.deleted_at IS NULL
        GROUP BY p.worker_id, p.reporter_name
        ORDER BY total_output DESC
        """, nativeQuery = true)
    List<Map<String, Object>> getWorkerEfficiencyRanking(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    @Query(value = """
        SELECT
            p.report_date as date,
            COALESCE(SUM(CAST(p.output_quantity AS DECIMAL(12,2))), 0) as total_output,
            COALESCE(SUM(h.total_work_minutes), 0) as total_minutes,
            COUNT(DISTINCT p.worker_id) as worker_count
        FROM production_reports p
        LEFT JOIN production_reports h ON h.worker_id = p.worker_id
            AND h.factory_id = p.factory_id
            AND h.report_type = 'HOURS'
            AND h.report_date = p.report_date
            AND h.deleted_at IS NULL
        WHERE p.factory_id = :factoryId
          AND p.report_type = 'PROGRESS'
          AND p.report_date BETWEEN :startDate AND :endDate
          AND p.deleted_at IS NULL
        GROUP BY p.report_date
        ORDER BY p.report_date
        """, nativeQuery = true)
    List<Map<String, Object>> getDailyEfficiencyTrend(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    @Query(value = """
        SELECT
            COALESCE(p.product_name, '未分类') as product_name,
            COALESCE(SUM(h.total_work_minutes), 0) as total_minutes,
            COALESCE(SUM(CAST(p.output_quantity AS DECIMAL(12,2))), 0) as total_output,
            COUNT(DISTINCT p.worker_id) as worker_count
        FROM production_reports p
        LEFT JOIN production_reports h ON h.worker_id = p.worker_id
            AND h.factory_id = p.factory_id
            AND h.report_type = 'HOURS'
            AND h.report_date = p.report_date
            AND h.deleted_at IS NULL
        WHERE p.factory_id = :factoryId
          AND p.report_type = 'PROGRESS'
          AND p.report_date BETWEEN :startDate AND :endDate
          AND p.deleted_at IS NULL
        GROUP BY p.product_name
        ORDER BY total_minutes DESC
        """, nativeQuery = true)
    List<Map<String, Object>> getHoursBreakdownByProduct(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    @Query(value = """
        SELECT
            p.reporter_name as worker_name,
            COALESCE(p.process_category, '未分类') as process_category,
            COALESCE(SUM(CAST(p.output_quantity AS DECIMAL(12,2))), 0) as output
        FROM production_reports p
        WHERE p.factory_id = :factoryId
          AND p.report_type = 'PROGRESS'
          AND p.report_date BETWEEN :startDate AND :endDate
          AND p.deleted_at IS NULL
        GROUP BY p.reporter_name, p.process_category
        ORDER BY p.reporter_name, output DESC
        """, nativeQuery = true)
    List<Map<String, Object>> getWorkerProcessCross(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    // ==================== 工序任务审批/查询 ====================

    List<ProductionReport> findByFactoryIdAndWorkProcessTaskIdAndDeletedAtIsNull(
            String factoryId, Long workProcessTaskId);

    @Query("""
            SELECT r FROM ProductionReport r
            WHERE r.factoryId = :factoryId
              AND r.approvalStatus = :approvalStatus
              AND r.deletedAt IS NULL
              AND r.workProcessTaskId IS NOT NULL
            """)
    Page<ProductionReport> findPendingApprovalsForFactory(
            @Param("factoryId") String factoryId,
            @Param("approvalStatus") String approvalStatus,
            Pageable pageable);

    @Query(value = """
        SELECT COALESCE(SUM(CAST(COALESCE(custom_fields->>'sourceWipQuantity', input_quantity::text) AS DECIMAL(12,2))), 0)
        FROM production_reports
        WHERE factory_id = :factoryId
          AND source_wip_no = :sourceWipNo
          AND approval_status = 'PENDING'
          AND input_quantity IS NOT NULL
          AND (:excludeReportId IS NULL OR id <> :excludeReportId)
          AND deleted_at IS NULL
        """, nativeQuery = true)
    BigDecimal sumPendingInputBySourceWipNo(
            @Param("factoryId") String factoryId,
            @Param("sourceWipNo") String sourceWipNo,
            @Param("excludeReportId") Long excludeReportId);

    // ==================== 冲销防重 ====================

    boolean existsByReversalOfIdAndDeletedAtIsNull(Long reversalOfId);

    // ==================== 报工防重提交 ====================

    boolean existsByFactoryIdAndWorkerIdAndBatchIdAndReportDateAndDeletedAtIsNull(
            String factoryId, Long workerId, Long batchId, LocalDate reportDate);

    boolean existsByFactoryIdAndWorkerIdAndBatchIdAndReportTypeAndReportDateAndDeletedAtIsNull(
            String factoryId, Long workerId, Long batchId, String reportType, LocalDate reportDate);

    boolean existsByFactoryIdAndWorkerIdAndReportTypeAndReportDateAndBatchIdIsNullAndDeletedAtIsNull(
            String factoryId, Long workerId, String reportType, LocalDate reportDate);

    // 单元B (F006 REQ-17): 5 分钟窗口去重 (createdAt > cutoff), 替代全天去重以解封累加式分时段报工。
    // 仅拦 5 分钟内的 double-click, 不再封锁同日累加。createdAt 为实体字段 → CreatedAtAfter 派生 createdAt > cutoff。

    boolean existsByFactoryIdAndWorkerIdAndBatchIdAndReportTypeAndCreatedAtAfterAndDeletedAtIsNull(
            String factoryId, Long workerId, Long batchId, String reportType, LocalDateTime cutoff);

    boolean existsByFactoryIdAndWorkerIdAndReportTypeAndCreatedAtAfterAndBatchIdIsNullAndDeletedAtIsNull(
            String factoryId, Long workerId, String reportType, LocalDateTime cutoff);

    // ==================== 报工傻瓜化: 上次报工 + 历史均值 ====================

    ProductionReport findTopByFactoryIdAndWorkerIdAndReportTypeAndDeletedAtIsNullOrderByCreatedAtDesc(
            String factoryId, Long workerId, String reportType);

    @Query(value = """
        SELECT
            COALESCE(AVG(CAST(output_quantity AS DOUBLE PRECISION)), 0) as avg_output,
            COALESCE(STDDEV(CAST(output_quantity AS DOUBLE PRECISION)), 0) as stddev_output,
            COALESCE(AVG(CAST(defect_quantity AS DOUBLE PRECISION)), 0) as avg_defect,
            COUNT(*) as sample_count
        FROM production_reports
        WHERE factory_id = :factoryId
          AND process_category = :processCategory
          AND report_type = 'PROGRESS'
          AND report_date >= :sinceDate
          AND deleted_at IS NULL
          AND output_quantity IS NOT NULL
        """, nativeQuery = true)
    Map<String, Object> getHistoricalAverageByProcess(
            @Param("factoryId") String factoryId,
            @Param("processCategory") String processCategory,
            @Param("sinceDate") LocalDate sinceDate);

    // ==================== Phase A 出成率 (report_type='YIELD') ====================

    /** 某批次全部 YIELD 报工 (按工序序), 出成率派生用 */
    @Query("SELECT r FROM ProductionReport r WHERE r.factoryId = :factoryId "
            + "AND r.batchId = :batchId AND r.reportType = 'YIELD' AND r.deletedAt IS NULL "
            + "ORDER BY r.processOrder ASC, r.createdAt ASC")
    List<ProductionReport> findYieldReportsByBatch(@Param("factoryId") String factoryId,
                                                   @Param("batchId") Long batchId);

    /** 某工序任务的全部 YIELD 报工 (一道工序可 N 条分次报) */
    @Query("SELECT r FROM ProductionReport r WHERE r.factoryId = :factoryId "
            + "AND r.workProcessTaskId = :taskId AND r.reportType = 'YIELD' AND r.deletedAt IS NULL "
            + "ORDER BY r.createdAt ASC")
    List<ProductionReport> findYieldReportsByTask(@Param("factoryId") String factoryId,
                                                  @Param("taskId") Long taskId);

    /**
     * 权威规则: 该批次是否已有 YIELD 报工 (有则 YIELD 是产出权威源, 老报工端点应拒绝).
     * <p>暂未 wire — 留给 Phase D: RN 从 /process-work-reporting 切到 YIELD API 前,
     * 用它做老/新端点同批次互斥校验 (spec §9.6/§9.7). Phase A report_type 物理隔离已防派生污染,
     * RN 未接, 故互斥护栏 deferred 不阻塞。
     */
    boolean existsByFactoryIdAndBatchIdAndReportTypeAndDeletedAtIsNull(
            String factoryId, Long batchId, String reportType);

    /** 某批次某日未结清的 YIELD 报工 (每日结清打标用) */
    @Query("SELECT r FROM ProductionReport r WHERE r.factoryId = :factoryId "
            + "AND r.batchId = :batchId AND r.reportType = 'YIELD' "
            + "AND r.reportDate = :date AND r.settled = false AND r.deletedAt IS NULL")
    List<ProductionReport> findUnsettledYieldReports(@Param("factoryId") String factoryId,
                                                     @Param("batchId") Long batchId,
                                                     @Param("date") LocalDate date);

    // ==================== A2b: 自动结清 — @> jsonb 包含查询 ====================

    /**
     * A2b: 查找 material_batch_refs 包含特定 materialBatchId 的未结清 YIELD 报工。
     * 使用 GIN idx_pr_material_batch_refs (jsonb_path_ops) 支持 @> 包含查询。
     * 调用方传 refJson = "[{\"materialBatchId\":" + materialBatchId + "}]"
     */
    @Query(value = "SELECT * FROM production_reports r " +
                   "WHERE r.factory_id = :factoryId " +
                   "AND r.batch_id = :batchId " +
                   "AND r.report_type = 'YIELD' " +
                   "AND (r.settled IS NULL OR r.settled = false) " +
                   "AND r.deleted_at IS NULL " +
                   "AND r.material_batch_refs @> CAST(:refJson AS jsonb)",
           nativeQuery = true)
    List<ProductionReport> findUnsettledYieldContainingMaterialBatch(
            @Param("factoryId") String factoryId,
            @Param("batchId") Long batchId,
            @Param("refJson") String refJson);

    /**
     * 按正式半成品 SKU 聚合全部已小结的逐道录入。
     *
     * <p>ProductionReport.productTypeId 在文员逐道路径不是稳定的半成品 SKU 身份，
     * semiCode 也是历史业务编码，因此不做猜测。process_sheet_rows.row_payload
     * 同时保存了产出 ProductType ID、投入/产出量和单位，interim_settled_at
     * 是已小结事实；撤销小结会清除该标记，因而自动退出统计。
     */
    @Query(value = """
        WITH raw_rows AS (
            SELECT
                CAST(NULLIF(row_payload ->> 'inputQuantity', '') AS DECIMAL(20,6)) AS input_quantity,
                CAST(NULLIF(row_payload ->> 'outputQuantity', '') AS DECIMAL(20,6)) AS output_quantity,
                LOWER(COALESCE(NULLIF(row_payload ->> 'inputUnit', ''),
                               NULLIF(row_payload ->> 'unit', ''), 'kg')) AS input_unit,
                LOWER(COALESCE(NULLIF(row_payload ->> 'outputUnit', ''),
                               NULLIF(row_payload ->> 'unit', ''), 'kg')) AS output_unit,
                COALESCE(CAST(batch_id AS TEXT), NULLIF(batch_number, ''), CAST(id AS TEXT)) AS batch_key
            FROM process_sheet_rows
            WHERE factory_id = :factoryId
              AND interim_settled_at IS NOT NULL
              AND deleted_at IS NULL
              AND row_status <> 'DRAFT'
              AND row_payload ->> 'productTypeId' = :semiFinishedSkuId
              AND row_payload ->> 'finished' = 'false'
              AND plan_id NOT IN (:excludedPlanIds)
        ), valid_rows AS (
            SELECT
                CASE WHEN input_unit IN ('g', '克') THEN input_quantity / 1000
                     ELSE input_quantity END AS input_kg,
                CASE WHEN output_unit IN ('g', '克') THEN output_quantity / 1000
                     ELSE output_quantity END AS output_kg,
                batch_key
            FROM raw_rows
            WHERE input_quantity > 0
              AND output_quantity > 0
              AND input_unit IN ('kg', '千克', '公斤', 'g', '克')
              AND output_unit IN ('kg', '千克', '公斤', 'g', '克')
        )
        SELECT COALESCE(SUM(input_kg), 0) AS "totalInputKg",
               COALESCE(SUM(output_kg), 0) AS "totalOutputKg",
               COUNT(DISTINCT batch_key) AS "batchCount"
        FROM valid_rows
        """, nativeQuery = true)
    SemiFinishedYieldAggregate aggregateSettledSemiFinishedYield(
            @Param("factoryId") String factoryId,
            @Param("semiFinishedSkuId") String semiFinishedSkuId,
            @Param("excludedPlanIds") java.util.Collection<String> excludedPlanIds);

    interface SemiFinishedYieldAggregate {
        BigDecimal getTotalInputKg();
        BigDecimal getTotalOutputKg();
        Long getBatchCount();
    }

    // ==================== 单元2: 厂级工序聚合 ====================

    /**
     * 缺口 #07 物料平衡表: 逐条 YIELD 报工 (按计划 / 工序 / 任务归属; web 逐道录入的报工没有工序任务, 靠 custom_fields 的工序名 + process_order), 由 service 按任务汇合后交
     * MaterialBalanceCalculator。筛选与保密排除同 {@link #aggregateYieldByProcess}。
     */
    @Query(value = """
        SELECT
            pr.id AS report_id,
            pr.work_process_task_id AS task_id,
            COALESCE(wpt.process_order, pr.process_order) AS process_order,
            COALESCE(CAST(wp.id AS text), COALESCE(pr.custom_fields ->> 'processEntryProcessName', pr.process_category, '')) AS process_id,
            COALESCE(wp.process_name, pr.custom_fields ->> 'processEntryProcessName', pr.process_category) AS process_name,
            wp.unit AS wp_unit,
            wp.output_unit AS wp_output_unit,
            pb.id AS batch_id,
            pb.batch_number AS batch_number,
            pp.id AS plan_id,
            pp.plan_number AS plan_number,
            pp.product_type_id AS product_type_id,
            CASE WHEN ptp.name IS NULL OR LEFT(ptp.name, 22) = '__RAW_WORKFLOW_OWNER__' THEN COALESCE(rmtp.name, ptp.name) ELSE ptp.name END AS product_name,
            pr.report_date AS report_date,
            pr.input_quantity AS input_quantity,
            pr.input_unit AS input_unit,
            pr.output_quantity AS output_quantity,
            pr.output_unit AS output_unit,
            pr.waste_quantity AS waste_quantity,
            pr.sample_retain_quantity AS sample_retain_quantity,
            CAST(pr.byproducts AS text) AS byproducts_json
        FROM production_reports pr
        LEFT JOIN work_process_tasks wpt ON pr.work_process_task_id = wpt.id AND wpt.deleted_at IS NULL
        LEFT JOIN work_processes wp ON wpt.work_process_id = wp.id AND wp.deleted_at IS NULL
        LEFT JOIN production_batches pb ON pb.id = COALESCE(pr.batch_id, wpt.production_batch_id)
        LEFT JOIN production_plans pp ON pp.id = pb.production_plan_id
        LEFT JOIN product_types ptp ON ptp.id = pp.product_type_id
        LEFT JOIN raw_material_types rmtp ON rmtp.id = pp.product_type_id AND rmtp.factory_id = pp.factory_id AND rmtp.deleted_at IS NULL
        WHERE pr.factory_id = :factoryId
          AND pr.report_type = 'YIELD'
          AND pr.deleted_at IS NULL
          AND pr.report_date BETWEEN :startDate AND :endDate
          AND (:planId = '' OR pb.production_plan_id = :planId)
          AND (wpt.product_type_id IS NULL OR wpt.product_type_id NOT IN (:excludedProductTypeIds))
          AND (pp.product_type_id IS NULL OR pp.product_type_id NOT IN (:excludedProductTypeIds))
          AND NOT EXISTS (SELECT 1 FROM production_batches xb
                          WHERE xb.id = COALESCE(pr.batch_id, wpt.production_batch_id)
                            AND xb.production_plan_id IN (:excludedPlanIds))
        ORDER BY pp.plan_number, COALESCE(wpt.process_order, pr.process_order), pr.id
        """, nativeQuery = true)
    List<Map<String, Object>> findYieldReportsForBalance(
            @Param("factoryId") String factoryId,
            @Param("startDate") java.time.LocalDate startDate,
            @Param("endDate") java.time.LocalDate endDate,
            @Param("planId") String planId,
            @Param("excludedProductTypeIds") java.util.Collection<String> excludedProductTypeIds,
            @Param("excludedPlanIds") java.util.Collection<String> excludedPlanIds);

    /**
     * audit 单元2: 厂级按工序聚合 YIELD 报工投入/产出. native (沿用 analytics 投影惯例).
     * 单位: 每条报工先取报工自己记的单位 (pr.input_unit / pr.output_unit), 没记再退回工序标准
     * wp.unit / wp.output_unit; 产出两处都没记时按投入单位 (多数工序不声明产出单位)。
     * 空串与占位值 'unitless' 一律视为「没有单位」(NULL)。返回各侧单位的 MIN/MAX/种数及
     * 「记了单位的报工数」, 由 service 判断能不能合计、能不能相除 —— SQL 层不再只看工序标准单位
     * (2026-11-12 网页验收: 定量包装报工 kg/袋 → 袋/盒, 按工序标准判同单位, 转化率出 333%~500%)。
     * 可空参数由 service 转 sentinel (audit SQL-1: 永不传 null, 避 PG 类型推断失败).
     */
    @Query(value = """
        SELECT
            t.process_name AS process_name,
            SUM(CAST(t.input_quantity AS DECIMAL(14,2))) FILTER (WHERE t.rate_eligible) AS total_input,
            SUM(CAST(t.output_quantity AS DECIMAL(14,2))) FILTER (WHERE t.rate_eligible) AS total_output,
            MIN(t.in_unit) FILTER (WHERE t.rate_eligible) AS input_unit_min,
            MAX(t.in_unit) FILTER (WHERE t.rate_eligible) AS input_unit_max,
            COUNT(DISTINCT t.in_unit) FILTER (WHERE t.rate_eligible) AS input_unit_kinds,
            COUNT(t.in_unit) FILTER (WHERE t.rate_eligible) AS input_unit_known,
            MIN(t.out_unit) FILTER (WHERE t.rate_eligible) AS output_unit_min,
            MAX(t.out_unit) FILTER (WHERE t.rate_eligible) AS output_unit_max,
            COUNT(DISTINCT t.out_unit) FILTER (WHERE t.rate_eligible) AS output_unit_kinds,
            COUNT(t.out_unit) FILTER (WHERE t.rate_eligible) AS output_unit_known,
            COUNT(*) FILTER (WHERE t.rate_eligible) AS report_count,
            COUNT(DISTINCT t.batch_id) FILTER (WHERE t.rate_eligible) AS batch_count,
            COUNT(*) FILTER (WHERE t.src = 'STAGE' AND t.rate_eligible) AS stage_record_count,
            COUNT(*) AS record_count,
            COUNT(DISTINCT t.batch_id) AS record_batch_count,
            COUNT(t.input_quantity) AS input_record_count,
            COUNT(t.output_quantity) AS output_record_count,
            SUM(t.input_quantity) AS known_input,
            SUM(t.output_quantity) AS known_output,
            MIN(t.in_unit) FILTER (WHERE t.input_quantity IS NOT NULL) AS known_input_unit_min,
            MAX(t.in_unit) FILTER (WHERE t.input_quantity IS NOT NULL) AS known_input_unit_max,
            COUNT(DISTINCT t.in_unit) FILTER (WHERE t.input_quantity IS NOT NULL) AS known_input_unit_kinds,
            COUNT(t.in_unit) FILTER (WHERE t.input_quantity IS NOT NULL) AS known_input_unit_known,
            MIN(t.out_unit) FILTER (WHERE t.output_quantity IS NOT NULL) AS known_output_unit_min,
            MAX(t.out_unit) FILTER (WHERE t.output_quantity IS NOT NULL) AS known_output_unit_max,
            COUNT(DISTINCT t.out_unit) FILTER (WHERE t.output_quantity IS NOT NULL) AS known_output_unit_kinds,
            COUNT(t.out_unit) FILTER (WHERE t.output_quantity IS NOT NULL) AS known_output_unit_known
        FROM (
            SELECT
                'REPORT' AS src,
                TRUE AS rate_eligible,
                wp.id AS wp_id,
                wp.process_name AS process_name,
                wpt.process_order AS process_order,
                pr.batch_id AS batch_id,
                pr.input_quantity AS input_quantity,
                pr.output_quantity AS output_quantity,
                COALESCE(
                    CASE WHEN TRIM(pr.input_unit) = '' OR LOWER(TRIM(pr.input_unit)) = 'unitless' THEN NULL ELSE TRIM(pr.input_unit) END,
                    CASE WHEN TRIM(wp.unit) = '' OR LOWER(TRIM(wp.unit)) = 'unitless' THEN NULL ELSE TRIM(wp.unit) END
                ) AS in_unit,
                COALESCE(
                    CASE WHEN TRIM(pr.output_unit) = '' OR LOWER(TRIM(pr.output_unit)) = 'unitless' THEN NULL ELSE TRIM(pr.output_unit) END,
                    CASE WHEN TRIM(wp.output_unit) = '' OR LOWER(TRIM(wp.output_unit)) = 'unitless' THEN NULL ELSE TRIM(wp.output_unit) END,
                    CASE WHEN TRIM(pr.input_unit) = '' OR LOWER(TRIM(pr.input_unit)) = 'unitless' THEN NULL ELSE TRIM(pr.input_unit) END,
                    CASE WHEN TRIM(wp.unit) = '' OR LOWER(TRIM(wp.unit)) = 'unitless' THEN NULL ELSE TRIM(wp.unit) END
                ) AS out_unit
            FROM production_reports pr
            JOIN work_process_tasks wpt ON pr.work_process_task_id = wpt.id AND wpt.deleted_at IS NULL
            JOIN work_processes wp ON wpt.work_process_id = wp.id AND wp.deleted_at IS NULL
            WHERE pr.factory_id = :factoryId
              AND wpt.factory_id = :factoryId
              AND pr.report_type = 'YIELD'
              AND pr.deleted_at IS NULL
              AND pr.report_date BETWEEN :startDate AND :endDate
              AND (:productTypeId = '' OR wpt.product_type_id = :productTypeId)
              AND (wpt.product_type_id IS NULL OR wpt.product_type_id NOT IN (:excludedProductTypeIds))
              AND NOT EXISTS (SELECT 1 FROM production_batches pb
                              WHERE pb.id = COALESCE(pr.batch_id, wpt.production_batch_id)
                                AND pb.production_plan_id IN (:excludedPlanIds))
            UNION ALL
            -- PROTO-STAGE-IO: 加工环节记录 (processing_stage_records, 工位称重 / 手录环节) 兼读。
            -- 去重口径: 批次已有任何 YIELD 报工 (不限日期窗) 就整批只用报工, 该批的环节记录不进 (同一批的同一工序不记两遍);
            -- 只有没报工的批次才用环节记录。缺重量或投入非正的记录进入覆盖统计，但不进入原有比率口径。
            -- 环节记录重量一律 kg。同名工序并入报工那一行 (wp_id 取同厂同名工序), 否则按环节名单独成行。
            SELECT
                'STAGE' AS src,
                (sr.input_weight > 0 AND sr.output_weight IS NOT NULL) AS rate_eligible,
                (SELECT MIN(w2.id) FROM work_processes w2
                  WHERE w2.factory_id = :factoryId AND w2.deleted_at IS NULL
                    AND w2.process_name = COALESCE(NULLIF(TRIM(sr.stage_name), ''), sr.stage_type)) AS wp_id,
                COALESCE(NULLIF(TRIM(sr.stage_name), ''), sr.stage_type) AS process_name,
                1000 + COALESCE(sr.stage_order, 0) AS process_order,
                sr.production_batch_id AS batch_id,
                sr.input_weight AS input_quantity,
                sr.output_weight AS output_quantity,
                'kg' AS in_unit,
                'kg' AS out_unit
            FROM processing_stage_records sr
            JOIN production_batches pb2 ON pb2.id = sr.production_batch_id AND pb2.factory_id = :factoryId
            WHERE sr.factory_id = :factoryId
              AND sr.deleted_at IS NULL
              AND sr.stage_type NOT IN (:qualityCheckTypes)
              AND CAST(COALESCE(sr.start_time, sr.created_at) AS DATE) BETWEEN :startDate AND :endDate
              AND (:productTypeId = '' OR pb2.product_type_id = :productTypeId)
              AND pb2.product_type_id NOT IN (:excludedProductTypeIds)
              AND COALESCE(pb2.production_plan_id, '') NOT IN (:excludedPlanIds)
              AND NOT EXISTS (SELECT 1 FROM production_reports pr2
                              LEFT JOIN work_process_tasks wpt2 ON wpt2.id = pr2.work_process_task_id
                                   AND wpt2.deleted_at IS NULL
                              WHERE pr2.factory_id = :factoryId
                                AND pr2.report_type = 'YIELD'
                                AND pr2.deleted_at IS NULL
                                AND COALESCE(pr2.batch_id, wpt2.production_batch_id) = sr.production_batch_id)
        ) t
        GROUP BY t.wp_id, t.process_name
        ORDER BY MIN(t.process_order) FILTER (WHERE t.rate_eligible), MIN(t.process_order), t.process_name
        """, nativeQuery = true)
    List<Map<String, Object>> aggregateYieldByProcess(
            @Param("factoryId") String factoryId,
            @Param("startDate") java.time.LocalDate startDate,
            @Param("endDate") java.time.LocalDate endDate,
            @Param("productTypeId") String productTypeId,
            // 工艺保密: 调用者无完整查看权的保密产品不进厂级汇总; 永不传空列表 (调用方用哨兵)
            @Param("excludedProductTypeIds") java.util.Collection<String> excludedProductTypeIds,
            // 牵涉无权保密产品的计划整张不进 (兄弟产出也是这张计划的工艺; 独立审查第四轮 M1)
            @Param("excludedPlanIds") java.util.Collection<String> excludedPlanIds,
            @Param("qualityCheckTypes") java.util.Collection<String> qualityCheckTypes);

    /** 本厂启用工序目录，用于补齐按日期、产品及权限过滤后的空行。 */
    @Query(value = """
        SELECT DISTINCT process_name
        FROM work_processes
        WHERE factory_id = :factoryId AND is_active = TRUE
          AND deleted_at IS NULL AND merged_into_id IS NULL
        ORDER BY process_name
        """, nativeQuery = true)
    List<String> findEnabledProcessNamesForYield(@Param("factoryId") String factoryId);

    /**
     * D4: 每个工序按批次聚合的自动标准计算样本.
     * <p>每行代表同一 workProcessId 在一个批次/工序任务上的投入、产出、工时、人数、人工成本汇总.
     * service 端负责过滤 0/null 样本、做 P20/P80 分位和手填优先写回.
     */
    @Query(value = """
        SELECT
            wpt.work_process_id AS work_process_id,
            pr.batch_id AS batch_id,
            COALESCE(SUM(CAST(pr.input_quantity AS DECIMAL(14,4))), 0) AS input_quantity,
            COALESCE(SUM(CAST(pr.output_quantity AS DECIMAL(14,4))), 0) AS output_quantity,
            COALESCE(SUM(pr.total_work_minutes), 0) AS total_work_minutes,
            COALESCE(SUM(pr.total_workers), 0) AS total_workers,
            COALESCE(SUM(CAST(pr.labor_cost AS DECIMAL(14,2))), 0) AS labor_cost
        FROM production_reports pr
        JOIN work_process_tasks wpt ON pr.work_process_task_id = wpt.id AND wpt.deleted_at IS NULL
        WHERE pr.factory_id = :factoryId
          AND wpt.factory_id = :factoryId
          AND pr.report_type = 'YIELD'
          AND pr.deleted_at IS NULL
          AND pr.work_process_task_id IS NOT NULL
          AND pr.batch_id IS NOT NULL
        GROUP BY wpt.work_process_id, pr.batch_id, pr.work_process_task_id
        ORDER BY wpt.work_process_id, pr.batch_id
        """, nativeQuery = true)
    List<Map<String, Object>> findYieldStandardSamples(@Param("factoryId") String factoryId);

    /**
     * SP-F: 软删除某生产批次(batchId)的全部报工记录。
     * 用于 re-save/delete 时逆向清除已物化的报工行，factory-scoped 防跨租户。
     * ProductionReport.batchId 是 Long (production_batch.id)。
     */
    @Modifying
    @Query("UPDATE ProductionReport r SET r.deletedAt = CURRENT_TIMESTAMP " +
           "WHERE r.factoryId = :f AND r.batchId = :bId AND r.deletedAt IS NULL")
    int softDeleteByFactoryIdAndBatchId(@Param("f") String factoryId,
                                        @Param("bId") Long batchId);

    /**
     * 工艺参数偏离汇总: 取窗口内带「工艺参数判定快照」(custom_fields.paramChecks) 的 YIELD 报工。
     *
     * <p>⛔ 不在 SQL 里解 jsonb: custom_fields 以文本整段取回, 由服务层解析。理由: 解析要同时在 PG 与测试库 (H2) 上
     * 得到同一个结果, 而 {@code ->>} / {@code jsonb_array_elements} 只有 PG 有; 预筛只用 LIKE (两边都支持,
     * 只是缩小候选集, 精确判定在服务层)。所有条件参数化, 不拼字符串。
     *
     * <p>两条入口写同一形状, 但 web 工序表一道工序会写最多三条报工 (调料 / 人工 / 辅助) 且每条都带同一份快照,
     * 去重由服务层按 (batch_id, processEntryStepKey) 做, 所以这里按 id 升序返回。
     * 本厂过滤落在每一张被关联的表上 (报工 / 任务 / 批次 / 产品 / 用户), 不靠 id 不撞。
     */
    @Query(value = """
        SELECT
            pr.id AS report_id,
            pr.batch_id AS batch_id,
            pb.batch_number AS batch_number,
            pb.production_plan_id AS plan_id,
            pp.id AS resolved_plan_id,
            pb.product_type_id AS batch_product_id,
            ptb.id AS resolved_batch_product_id,
            pr.product_type_id AS report_product_id,
            ptr.id AS resolved_report_product_id,
            wpt.product_type_id AS task_product_id,
            ptt.id AS resolved_task_product_id,
            pr.batch_id AS report_batch_id,
            wpt.production_batch_id AS task_batch_id,
            pb.id AS resolved_batch_id,
            pr.work_process_task_id AS task_id,
            wpt.id AS resolved_task_id,
            COALESCE(pb.product_type_id, pr.product_type_id, wpt.product_type_id) AS product_type_id,
            ptp.id AS resolved_product_type_id,
            ptp.name AS product_name,
            pr.report_date AS report_date,
            pr.created_at AS created_at,
            pr.worker_id AS worker_id,
            pr.reporter_name AS reporter_name,
            u.full_name AS worker_full_name,
            u.username AS worker_username,
            pr.process_order AS process_order,
            wp.process_name AS work_process_name,
            pr.process_category AS process_category,
            CAST(pr.custom_fields AS text) AS custom_fields_json
        FROM production_reports pr
        LEFT JOIN work_process_tasks wpt ON pr.work_process_task_id = wpt.id
            AND wpt.factory_id = :factoryId AND wpt.deleted_at IS NULL
        LEFT JOIN work_processes wp ON wpt.work_process_id = wp.id
            AND wp.factory_id = :factoryId AND wp.deleted_at IS NULL
        LEFT JOIN production_batches pb ON pb.id = COALESCE(pr.batch_id, wpt.production_batch_id)
            AND pb.factory_id = :factoryId AND pb.deleted_at IS NULL
        LEFT JOIN production_plans pp ON pp.id = pb.production_plan_id
            AND pp.factory_id = :factoryId AND pp.deleted_at IS NULL
        LEFT JOIN product_types ptp ON ptp.id = COALESCE(pb.product_type_id, pr.product_type_id, wpt.product_type_id)
            AND ptp.factory_id = :factoryId AND ptp.deleted_at IS NULL
        LEFT JOIN product_types ptb ON ptb.id = pb.product_type_id
            AND ptb.factory_id = :factoryId AND ptb.deleted_at IS NULL
        LEFT JOIN product_types ptr ON ptr.id = pr.product_type_id
            AND ptr.factory_id = :factoryId AND ptr.deleted_at IS NULL
        LEFT JOIN product_types ptt ON ptt.id = wpt.product_type_id
            AND ptt.factory_id = :factoryId AND ptt.deleted_at IS NULL
        LEFT JOIN users u ON u.id = pr.worker_id
            AND u.factory_id = :factoryId AND u.deleted_at IS NULL
        WHERE pr.factory_id = :factoryId
          AND pr.report_type = 'YIELD'
          AND pr.deleted_at IS NULL
          AND pr.report_date BETWEEN :startDate AND :endDate
          AND pr.custom_fields IS NOT NULL
          AND CAST(pr.custom_fields AS text) LIKE '%"paramChecks"%'
        ORDER BY pr.id ASC
        """, nativeQuery = true)
    List<Map<String, Object>> findParamCheckReports(
            @Param("factoryId") String factoryId,
            @Param("startDate") java.time.LocalDate startDate,
            @Param("endDate") java.time.LocalDate endDate);
}
