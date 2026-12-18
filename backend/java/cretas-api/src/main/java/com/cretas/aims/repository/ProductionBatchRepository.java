package com.cretas.aims.repository;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 生产批次数据访问接口
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Repository
public interface ProductionBatchRepository extends JpaRepository<ProductionBatch, Long> {

    @Query(value = """
            SELECT count(DISTINCT b.id)
            FROM production_batches b
            WHERE b.factory_id = :factoryId AND b.deleted_at IS NULL
              AND b.status <> 'CANCELLED' AND b.batch_type <> 'CLERK_WIP'
              AND b.created_at >= :from AND b.created_at < :until
            """, nativeQuery = true)
    long countVisibleCreatedBatches(@Param("factoryId") String factoryId, @Param("from") LocalDateTime from,
                                    @Param("until") LocalDateTime until);

    @Query(value = """
            SELECT count(DISTINCT b.id) FROM production_batches b
            WHERE b.factory_id = :factoryId AND b.deleted_at IS NULL
              AND b.status = 'COMPLETED' AND b.batch_type <> 'CLERK_WIP'
              AND b.end_time >= :from AND b.end_time < :until
            """, nativeQuery = true)
    long countVisibleCompletedBatches(@Param("factoryId") String factoryId, @Param("from") LocalDateTime from,
                                      @Param("until") LocalDateTime until);

    @Query(value = """
            WITH output AS (
                SELECT b.id, b.production_plan_id, trim(b.unit) AS unit, b.good_quantity, b.start_time, b.end_time
                FROM production_batches b
                WHERE b.factory_id = :factoryId AND b.deleted_at IS NULL AND b.status = 'COMPLETED'
                  AND b.batch_type <> 'CLERK_WIP' AND b.good_quantity > 0 AND trim(b.unit) <> ''
                  AND b.end_time >= :from AND b.end_time < :until
                  AND b.product_type_id NOT IN (:hiddenProducts)
                  AND (b.production_plan_id IS NULL OR b.production_plan_id NOT IN (:hiddenPlans))
            ), attribution AS (
                SELECT o.id, min(s.production_line_id) AS line_id
                FROM output o
                JOIN line_schedules s ON o.start_time < o.end_time AND (
                    (s.batch_id = o.id
                        AND (s.actual_end_time IS NULL OR s.actual_end_time > o.start_time)
                        AND (s.actual_start_time <= o.end_time OR
                            (s.actual_end_time > o.start_time AND s.actual_end_time <= o.end_time)))
                    OR (s.batch_id IS NULL AND s.production_plan_id = o.production_plan_id
                        AND s.actual_start_time < s.actual_end_time
                        AND s.actual_start_time < o.end_time AND s.actual_end_time > o.start_time))
                JOIN scheduling_plans p ON p.id = s.plan_id AND p.factory_id = :factoryId
                    AND p.deleted_at IS NULL AND p.status NOT IN ('draft', 'cancelled')
                WHERE s.status <> 'cancelled'
                GROUP BY o.id
                HAVING count(DISTINCT s.production_line_id) = 1
            )
            SELECT l.id AS "lineId", l.name AS "lineName",
                   CASE WHEN l.id IS NOT NULL THEN o.unit END AS unit,
                   CASE WHEN l.id IS NOT NULL THEN sum(o.good_quantity) END AS quantity,
                   CASE WHEN l.id IS NULL THEN count(*) ELSE 0 END AS "unassignedBatchCount"
            FROM output o
            LEFT JOIN attribution a ON a.id = o.id
            LEFT JOIN production_lines l ON l.id = a.line_id AND l.factory_id = :factoryId AND l.deleted_at IS NULL
            GROUP BY l.id, l.name, CASE WHEN l.id IS NOT NULL THEN o.unit END
            ORDER BY unit NULLS LAST, quantity DESC, l.id
            """, nativeQuery = true)
    List<LineOutput> rankCompletedLineOutputWithCoverage(@Param("factoryId") String factoryId, @Param("from") LocalDateTime from,
            @Param("until") LocalDateTime until, @Param("hiddenProducts") List<String> hiddenProducts,
            @Param("hiddenPlans") List<String> hiddenPlans);

    interface LineOutput {
        String getLineId();
        String getLineName();
        String getUnit();
        BigDecimal getQuantity();
        long getUnassignedBatchCount();
    }

    default List<LineOutput> rankCompletedLineOutput(String factoryId, LocalDateTime from, LocalDateTime until,
            List<String> hiddenProducts, List<String> hiddenPlans) {
        return rankCompletedLineOutputWithCoverage(factoryId, from, until, hiddenProducts, hiddenPlans).stream()
                .filter(row -> row.getLineId() != null).toList();
    }

    /**
     * 根据工厂ID和批次号查找
     */
    Optional<ProductionBatch> findByFactoryIdAndBatchNumber(String factoryId, String batchNumber);

    org.springframework.data.domain.Page<ProductionBatch> findByFactoryIdAndBatchNumberContainingIgnoreCase(
            String factoryId, String batchNumber, Pageable pageable);

    /**
     * Recall attribution needs historical producers and WIP as counterevidence. Native SQL
     * deliberately bypasses the entity's soft-delete filter while returning identity only.
     */
    @Query(value = """
            SELECT id, batch_number AS "batchNumber", production_plan_id AS "planId",
                   (deleted_at IS NULL AND (batch_type IS NULL OR batch_type <> 'CLERK_WIP')) AS eligible
            FROM production_batches
            WHERE factory_id = :factoryId AND (production_plan_id = :planId OR batch_number IN (:batchNumbers))
            """, nativeQuery = true)
    List<RecallProducer> findRecallProducerIdentities(@Param("factoryId") String factoryId,
            @Param("planId") String planId, @Param("batchNumbers") Collection<String> batchNumbers);

    interface RecallProducer {
        Long getId();
        String getBatchNumber();
        String getPlanId();
        boolean getEligible();
    }

    /**
     * 根据ID和工厂ID查找
     */
    Optional<ProductionBatch> findByIdAndFactoryId(Long id, String factoryId);

    // A native entity read also has to supply ProductionBatch's @Formula column.
    String SETTLEMENT_HISTORY_SELECT = """
            SELECT b.*, (SELECT p.planned_unit FROM production_plans p
                         WHERE p.id = b.production_plan_id AND p.factory_id = b.factory_id) AS "sourcePlanUnit"
            FROM production_batches b
            WHERE b.factory_id = :factoryId AND b.deleted_at IS NOT NULL
              AND b.settlement_reversal_log_id IS NOT NULL
            """;

    @Query(value = SETTLEMENT_HISTORY_SELECT + """
              AND b.id = :id
            """, nativeQuery = true)
    Optional<ProductionBatch> findSettlementHistoryById(@Param("factoryId") String factoryId, @Param("id") Long id);

    @Query(value = SETTLEMENT_HISTORY_SELECT + """
              AND b.production_plan_id = :planId AND b.replacement_settlement_number IS NULL
            """, nativeQuery = true)
    Optional<ProductionBatch> findSettlementHistoryAwaitingReplacement(
            @Param("factoryId") String factoryId, @Param("planId") String planId);

    /** The opening time remains historical evidence after a sibling output batch is withdrawn. */
    @Query(value = """
            SELECT b.start_time FROM production_batches b
            WHERE b.id = :id AND b.factory_id = :factoryId AND b.production_plan_id = :planId
            """, nativeQuery = true)
    Optional<java.time.LocalDateTime> findHistoricalStartTime(
            @Param("id") Long id, @Param("factoryId") String factoryId, @Param("planId") String planId);

    /**
     * B323 (Steve 2026-12-01): 原批没有开工时间时, 回料时限的第二级起点 = 该批最早一次报工的录入时刻。
     * 报工单 (production_reports) 与逐道录入行 (process_sheet_rows) 都算; 草稿 / 驳回 / 冲销行 / 已删行不算。
     * 批次必须属于本厂且挂在同一计划下 (planId 为空 = 批次本身也没有计划), 别厂的报工借不过来。
     */
    @Query(value = """
            SELECT MIN(t.at) FROM (
                SELECT r.created_at AS at FROM production_reports r
                WHERE r.batch_id = :id AND r.factory_id = :factoryId AND r.deleted_at IS NULL
                  AND r.reversal_of_id IS NULL
                  AND COALESCE(r.status, 'SUBMITTED') NOT IN ('DRAFT', 'REJECTED')
                UNION ALL
                SELECT s.created_at AS at FROM process_sheet_rows s
                WHERE s.batch_id = :id AND s.factory_id = :factoryId AND s.deleted_at IS NULL
                  AND s.submission_status <> 'DRAFT' AND s.row_status <> 'DRAFT'
            ) t
            WHERE EXISTS (SELECT 1 FROM production_batches b
                          WHERE b.id = :id AND b.factory_id = :factoryId
                            AND b.production_plan_id IS NOT DISTINCT FROM CAST(:planId AS VARCHAR))
            """, nativeQuery = true)
    Optional<java.time.LocalDateTime> findFirstReportTime(
            @Param("id") Long id, @Param("factoryId") String factoryId, @Param("planId") String planId);

    /**
     * B323 第三级起点: 该批所属生产计划的开工时间 (production_plans.start_time, 计划开工时写入)。
     * 计划与批次同厂; 不取 planned_date (只有日期, 等于按当日 00:00 起算, Steve 已否)。
     */
    @Query(value = """
            SELECT p.start_time FROM production_batches b
            JOIN production_plans p ON p.id = b.production_plan_id AND p.factory_id = b.factory_id
            WHERE b.id = :id AND b.factory_id = :factoryId
              AND b.production_plan_id IS NOT DISTINCT FROM CAST(:planId AS VARCHAR)
            """, nativeQuery = true)
    Optional<java.time.LocalDateTime> findPlanStartTime(
            @Param("id") Long id, @Param("factoryId") String factoryId, @Param("planId") String planId);

    /**
     * Factory-scoped row lock for terminal-state transitions.
     * Completion and reversal paths must use this method before changing a batch.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM ProductionBatch p WHERE p.id = :id AND p.factoryId = :factoryId")
    Optional<ProductionBatch> findByIdAndFactoryIdForUpdate(@Param("id") Long id,
                                                              @Param("factoryId") String factoryId);

    /**
     * 检查批次号是否存在
     */
    boolean existsByFactoryIdAndBatchNumber(String factoryId, String batchNumber);

    /**
     * 分页查找工厂的生产批次 (排除 CLERK_WIP 内部工件批次).
     * SP-D Fix 1a: 批次列表不展示文员录入产生的中间 WIP 批次, 防止用户混淆.
     */
    @Query("SELECT p FROM ProductionBatch p WHERE p.factoryId = :factoryId AND p.batchType <> 'CLERK_WIP' " +
           "ORDER BY p.createdAt DESC")
    Page<ProductionBatch> findByFactoryId(@Param("factoryId") String factoryId, Pageable pageable);

    @Query("SELECT p FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "ORDER BY p.createdAt DESC")
    Page<ProductionBatch> findByFactoryIdIncludingClerkWip(@Param("factoryId") String factoryId, Pageable pageable);

    /**
     * 根据状态分页查找 (排除 CLERK_WIP 内部工件批次, 与 {@link #findByFactoryId} 口径统一).
     * SP-D Fix 1b: 有状态过滤时同样不展示文员录入产生的中间 WIP 批次, 避免切换状态筛选时行为不一致.
     */
    @Query("SELECT p FROM ProductionBatch p WHERE p.factoryId = :factoryId AND p.status = :status " +
           "AND p.batchType <> 'CLERK_WIP'")
    Page<ProductionBatch> findByFactoryIdAndStatus(@Param("factoryId") String factoryId,
            @Param("status") ProductionBatchStatus status, Pageable pageable);

    @Query("SELECT p FROM ProductionBatch p WHERE p.factoryId = :factoryId AND p.status = :status")
    Page<ProductionBatch> findByFactoryIdAndStatusIncludingClerkWip(@Param("factoryId") String factoryId,
            @Param("status") ProductionBatchStatus status, Pageable pageable);

    /**
     * 缺陷 50 第二步 (2026-09-02, LIUSHANMEN prod owner-hit): 按批次号搜索, 模糊 + 不区分大小写,
     * 分页在过滤之后 (Page 的 totalElements 是过滤后的真实命中数)。
     *
     * <p>{@code status}/{@code supervisorId} 传 null 表示不按该维度过滤 (与既有 6 个
     * find...By... 分支组合的语义完全对齐); {@code includeClerkWip=false} 时排除
     * CLERK_WIP 内部工件批次, 与 {@link #findByFactoryId} 口径一致。
     *
     * <p>🔴 CLERK_WIP 合成行的 sourcePlanNumber 是 {@link ProductionBatch#getSourcePlanNumber()}
     * 上的 {@code @Transient} 字段 (只在 service 层 enrichClerkWipSourceFields 里按
     * ProcessSheetRow.planId 关联出来, 这张表上不存在这一列), 不能直接
     * {@code WHERE p.sourcePlanNumber LIKE ...}。按计划号搜要经
     * {@code ProcessSheetRow(batchId) ⋈ ProductionPlan(planId=id).planNumber} 这条链路单独匹配,
     * 用 {@code p.id IN (子查询)} 补一条命中路径。
     *
     * <p>⚠️ 只在 batchNumber 非空/非空白时调用 (见
     * {@code ProcessingServiceImpl#getBatchPage}) —— 空搜索词继续走既有 6 个分支, 零改动。
     */
    @Query("SELECT p FROM ProductionBatch p WHERE p.factoryId = :factoryId "
         + "AND (:#{#status == null} = true OR p.status = :status) "
         + "AND (:#{#supervisorId == null} = true OR p.supervisorId = :supervisorId) "
         + "AND (:includeClerkWip = true OR p.batchType <> 'CLERK_WIP') "
         + "AND (LOWER(p.batchNumber) LIKE LOWER(CONCAT('%', :batchNumber, '%')) "
         + "     OR p.id IN (SELECT r.batchId FROM ProcessSheetRow r, ProductionPlan pl "
         + "                 WHERE r.planId = pl.id AND pl.factoryId = :factoryId "
         + "                 AND r.batchId IS NOT NULL "
         + "                 AND LOWER(pl.planNumber) LIKE LOWER(CONCAT('%', :batchNumber, '%'))))")
    Page<ProductionBatch> searchByFactoryIdAndBatchNumber(
            @Param("factoryId") String factoryId,
            @Param("status") ProductionBatchStatus status,
            @Param("supervisorId") Long supervisorId,
            @Param("includeClerkWip") boolean includeClerkWip,
            @Param("batchNumber") String batchNumber,
            Pageable pageable);

    /**
     * Counts running/paused batches pinned to a Workflow before deactivation.
     * Completed and cancelled historical batches do not block deactivation.
     */
    long countByFactoryIdAndSelectedWorkflowIdAndStatusIn(
            String factoryId,
            Long selectedWorkflowId,
            java.util.Collection<ProductionBatchStatus> statuses);

    /** Counts every physical immutable batch snapshot, including soft-deleted history. */
    @Query(value = "SELECT COUNT(*) FROM production_batches " +
            "WHERE factory_id = :factoryId AND selected_workflow_id = :selectedWorkflowId",
            nativeQuery = true)
    long countAllPhysicalByFactoryIdAndSelectedWorkflowId(
            @Param("factoryId") String factoryId,
            @Param("selectedWorkflowId") Long selectedWorkflowId);

    /**
     * SP10: 按试制标记分页查找 (中报价试制批次下拉)
     */
    Page<ProductionBatch> findByFactoryIdAndIsTrial(String factoryId, Boolean isTrial, Pageable pageable);

    /**
     * SP10: 按状态 + 试制标记分页查找
     */
    Page<ProductionBatch> findByFactoryIdAndStatusAndIsTrial(String factoryId, ProductionBatchStatus status, Boolean isTrial, Pageable pageable);

    /**
     * 根据工厂ID和主管ID分页查找
     */
    Page<ProductionBatch> findByFactoryIdAndSupervisorId(String factoryId, Long supervisorId, Pageable pageable);

    @Query("SELECT p FROM ProductionBatch p WHERE p.factoryId = :factoryId AND p.supervisorId = :supervisorId")
    Page<ProductionBatch> findByFactoryIdAndSupervisorIdIncludingClerkWip(
            @Param("factoryId") String factoryId,
            @Param("supervisorId") Long supervisorId,
            Pageable pageable);

    /**
     * 根据工厂ID、主管ID和状态分页查找
     */
    Page<ProductionBatch> findByFactoryIdAndSupervisorIdAndStatus(String factoryId, Long supervisorId, ProductionBatchStatus status, Pageable pageable);

    @Query("SELECT p FROM ProductionBatch p WHERE p.factoryId = :factoryId AND p.supervisorId = :supervisorId AND p.status = :status")
    Page<ProductionBatch> findByFactoryIdAndSupervisorIdAndStatusIncludingClerkWip(
            @Param("factoryId") String factoryId,
            @Param("supervisorId") Long supervisorId,
            @Param("status") ProductionBatchStatus status,
            Pageable pageable);

    /**
     * 查询时间范围内的批次
     */
    java.util.List<ProductionBatch> findByFactoryIdAndCreatedAtBetween(
            String factoryId,
            LocalDateTime startDate,
            LocalDateTime endDate);

    /**
     * 某产品在时间范围内的批次。只看一个产品时用它, ⛔ 不要先取全厂再在内存里筛 (理由见
     * {@link #findByFactoryIdAndProductTypeIdAndCreatedAtAfter}: 别的保密产品的批次被读到, 整份输出会被遮)。
     */
    java.util.List<ProductionBatch> findByFactoryIdAndProductTypeIdAndCreatedAtBetween(
            String factoryId, String productTypeId, LocalDateTime startDate, LocalDateTime endDate);

    /**
     * 统计某时间后的批次数 (排除 CLERK_WIP 内部工件批次).
     * SP-D Fix 1a: CLERK_WIP 批次不应计入今日批次数等仪表盘指标.
     */
    @Query("SELECT COUNT(p) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt > :createdAt AND p.batchType <> 'CLERK_WIP'")
    long countByFactoryIdAndCreatedAtAfter(@Param("factoryId") String factoryId,
                                           @Param("createdAt") LocalDateTime createdAt);

    /**
     * 查询某时间后的所有批次
     */
    java.util.List<ProductionBatch> findByFactoryIdAndCreatedAtAfter(String factoryId, LocalDateTime createdAt);

    /**
     * 某产品某时间后的批次。只看一个产品时用它, ⛔ 不要先取全厂再在内存里筛:
     * 加载到的每个批次都会记进工艺保密的读数 (ProcessSecretReadTracker), 别的保密产品的批次被读到、
     * 却没出现在输出里, 出口会把整份输出按受限处理 —— 非保密产品的成本也被遮住 (2026-11-03 线上实测)。
     */
    java.util.List<ProductionBatch> findByFactoryIdAndProductTypeIdAndCreatedAtAfter(
            String factoryId, String productTypeId, LocalDateTime createdAt);

    /** 某产品某状态的批次 (理由同上: 只看一个产品时别取全厂)。 */
    java.util.List<ProductionBatch> findByFactoryIdAndProductTypeIdAndStatus(
            String factoryId, String productTypeId, ProductionBatchStatus status);

    /**
     * 统计某状态的批次数 (排除 CLERK_WIP 内部工件批次, 避免虚增仪表盘指标).
     * SP-D Fix 1a: CLERK_WIP 批次是文员录入的中间半成品, 不应计入面向用户的统计.
     */
    @Query("SELECT COUNT(p) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.status = :status AND p.batchType <> 'CLERK_WIP'")
    long countByFactoryIdAndStatus(@Param("factoryId") String factoryId,
                                   @Param("status") ProductionBatchStatus status);

    /**
     * 统计指定时间范围内的批次数
     */
    long countByFactoryIdAndCreatedAtBetween(String factoryId, LocalDateTime startTime, LocalDateTime endTime);

    /**
     * 统计指定工厂、指定状态、指定时间范围内的批次数量
     */
    long countByFactoryIdAndStatusAndCreatedAtBetween(String factoryId, ProductionBatchStatus status,
                                                       LocalDateTime startTime, LocalDateTime endTime);

    /**
     * 计算指定时间范围内的总产量
     */
    @Query("SELECT SUM(p.actualQuantity) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt >= :startTime AND p.createdAt < :endTime AND p.status = 'COMPLETED'")
    BigDecimal calculateTotalOutputBetween(@Param("factoryId") String factoryId,
                                           @Param("startTime") LocalDateTime startTime,
                                           @Param("endTime") LocalDateTime endTime);

    /**
     * 计算指定时间范围内已完成批次的平均生产周期(分钟).
     * 仅统计 start_time/end_time 都非空的 COMPLETED 批次. 无符合批次返 null.
     * native query: PostgreSQL EXTRACT(EPOCH FROM interval) 在 JPQL 里不稳定, 用 native.
     */
    @Query(value = "SELECT AVG(EXTRACT(EPOCH FROM (end_time - start_time)) / 60.0) " +
           "FROM production_batches WHERE factory_id = :factoryId AND status = 'COMPLETED' " +
           "AND start_time IS NOT NULL AND end_time IS NOT NULL " +
           "AND end_time >= start_time AND deleted_at IS NULL " +
           "AND start_time >= :startTime AND start_time < :endTime", nativeQuery = true)
    Double calculateAvgCycleTimeMinutes(@Param("factoryId") String factoryId,
                                        @Param("startTime") LocalDateTime startTime,
                                        @Param("endTime") LocalDateTime endTime);

    /**
     * 统计指定工厂、指定状态、指定时间后创建的批次数量
     * @param factoryId 工厂ID
     * @param status 批次状态（枚举）
     * @param createdAt 创建时间起点
     * @return 批次数量
     */
    long countByFactoryIdAndStatusAndCreatedAtAfter(String factoryId, ProductionBatchStatus status, LocalDateTime createdAt);

    /**
     * 统计指定工厂、指定状态、指定时间后<b>完成</b>的批次数量。
     *
     * <p>🔴 2026-08-19：首页「完成批次」卡原来用的是上面那个<b>按创建时间</b>的方法。
     * F006 prod 实测：批次 10766 <b>08-18 创建、08-19 完成</b>（良品 75kg）——
     * 卡片语义「今天完成了几批」算它，而按创建时间筛的查询不算它。
     * 形态 A：想知道的 X（今天完成了几批）≠ 实际在量的 Y（今天建的里完成了几个）。
     *
     * <p>⛔ 不要拿它替换上面那个 —— 「今天新建的批次里已完成多少」在别处是个
     * 合理的问题（如当日投产转化率），两个问题都成立，只是首页那张卡问的是这个。
     *
     * @param endTime 完成时间起点
     */
    long countByFactoryIdAndStatusAndEndTimeAfter(String factoryId, ProductionBatchStatus status, LocalDateTime endTime);

    /**
     * 计算某月产量
     */
    @Query("SELECT SUM(p.actualQuantity) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt >= :startDate AND p.status = 'COMPLETED'")
    BigDecimal calculateMonthlyOutput(@Param("factoryId") String factoryId,
                                      @Param("startDate") LocalDateTime startDate);

    /**
     * 计算平均良品率
     */
    @Query("SELECT AVG(p.yieldRate) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt >= :startDate AND p.status = 'COMPLETED'")
    BigDecimal calculateAverageYieldRate(@Param("factoryId") String factoryId,
                                         @Param("startDate") LocalDateTime startDate);

    /**
     * 计算某时间后的总产量 (排除 CLERK_WIP 内部工件批次).
     * SP-D Fix 1a: CLERK_WIP 中间批次的 actualQuantity 是 WIP 产出, 不是最终产品产量, 不应纳入汇总.
     */
    @Query("SELECT SUM(p.actualQuantity) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt >= :startDate AND p.batchType <> 'CLERK_WIP'")
    BigDecimal calculateTotalOutputAfter(@Param("factoryId") String factoryId,
                                         @Param("startDate") LocalDateTime startDate);

    /**
     * 计算某时间后<b>完成</b>的批次总产量（排除 CLERK_WIP 内部工件批次）。
     *
     * <p>🔴 2026-08-19：首页「今日产量」卡原来用
     * {@link #calculateTotalOutputAfter}，它按 {@code createdAt} 筛<b>且不过滤状态</b> ——
     * 于是「今天建但还没做完」的批次算进产量，而「昨天建、今天做完」的不算。
     * F006 实测当天真实完成 115.00，那个口径只给出 40.00。
     *
     * <p>按 {@code endTime} 筛天然只包含已结束的批次（未完成的 {@code endTime} 为 null），
     * 所以不需要再加状态条件 —— 加了反而会漏掉「已结束但非 COMPLETED」的口径讨论。
     */
    @Query("SELECT SUM(p.actualQuantity) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.endTime >= :startDate AND p.batchType <> 'CLERK_WIP'")
    BigDecimal calculateTotalOutputCompletedAfter(@Param("factoryId") String factoryId,
                                                  @Param("startDate") LocalDateTime startDate);

    /**
     * B520 标准制费分母: 某工厂在 [from, until) 内完工的成品批次实际产量, 按批次单位分组。
     *
     * <p>口径参照成品出厂核算 {@link #findFinishedBatchSummaries}: 状态 COMPLETED、按 {@code endTime}
     * 落月、排除 CLERK_WIP 中间工件和试制批次、数量取 {@code actualQuantity} (成本分析同分母, 不用良品数)。
     * 与它有一处不同: {@code batchType} / {@code isTrial} 为 NULL 的历史行这里<b>算正式批次</b>
     * (同 {@link #findRecentCompletedByFactoryAndProductType} / {@link #findRecentPricedBatches} 的写法);
     * 那条原生查询会把 NULL 行排除。{@code batch_type} 是 NOT NULL 列, {@code is_trial} 可空。
     * 软删除行由实体 {@code @Where(deleted_at IS NULL)} 排除。实际产量为空或不为正的批次不计入。
     *
     * <p>不在 SQL 里折算单位: 每个单位一行, 由调用方只取与产品同单位的那些行 (不同单位不可相加)。
     *
     * @return 每行 [unit(String), SUM(actualQuantity)(BigDecimal)]; 无完工 → 空列表
     */
    @Query("SELECT b.unit, SUM(b.actualQuantity) FROM ProductionBatch b WHERE b.factoryId = :factoryId "
            + "AND b.status = 'COMPLETED' "
            + "AND b.endTime >= :from AND b.endTime < :until "
            + "AND b.actualQuantity > 0 "
            + "AND (b.batchType IS NULL OR b.batchType <> 'CLERK_WIP') "
            + "AND (b.isTrial IS NULL OR b.isTrial = false) "
            + "GROUP BY b.unit")
    List<Object[]> sumCompletedFinishedGoodsOutputByUnit(@Param("factoryId") String factoryId,
                                                         @Param("from") LocalDateTime from,
                                                         @Param("until") LocalDateTime until);

    /**
     * 计算某时间后的总成本
     */
    @Query("SELECT SUM(p.totalCost) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt >= :startDate")
    BigDecimal calculateTotalCostAfter(@Param("factoryId") String factoryId,
                                       @Param("startDate") LocalDateTime startDate);

    /**
     * 计算平均效率
     */
    @Query("SELECT AVG(p.efficiency) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt >= :startDate AND p.status = 'COMPLETED'")
    BigDecimal calculateAverageEfficiency(@Param("factoryId") String factoryId,
                                          @Param("startDate") LocalDateTime startDate);

    // 趋势和完工登记只计明确标为非试产的批次。原生查询需显式排除软删除。
    String NON_TRIAL_BATCH_SQL = " AND b.is_trial = false AND b.deleted_at IS NULL ";

    /** 每日产量沿用创建时间，完工登记按完工时间。 */
    @Query(value = "SELECT SUM(b.actual_quantity) FROM production_batches b WHERE b.factory_id = :factoryId " +
           NON_TRIAL_BATCH_SQL +
           "AND b.created_at >= :startDate AND b.created_at <= :endDate", nativeQuery = true)
    BigDecimal calculateDailyOutput(@Param("factoryId") String factoryId,
                                   @Param("startDate") LocalDateTime startDate,
                                   @Param("endDate") LocalDateTime endDate);

    /**
     * 计算每日良品率
     */
    @Query("SELECT AVG(p.yieldRate) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt >= :startDate AND p.createdAt <= :endDate AND p.status = 'COMPLETED'")
    BigDecimal calculateDailyYieldRate(@Param("factoryId") String factoryId,
                                       @Param("startDate") LocalDateTime startDate,
                                       @Param("endDate") LocalDateTime endDate);

    /**
     * 计算每日成本
     */
    @Query("SELECT SUM(p.totalCost) FROM ProductionBatch p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt >= :startDate AND p.createdAt <= :endDate")
    BigDecimal calculateDailyCost(@Param("factoryId") String factoryId,
                                  @Param("startDate") LocalDateTime startDate,
                                  @Param("endDate") LocalDateTime endDate);

    // ========== 扩展查询方法 ==========

    /**
     * 按工厂ID查询（不分页）
     */
    java.util.List<ProductionBatch> findByFactoryId(String factoryId);

    /**
     * 统计指定工厂的批次数量
     */
    long countByFactoryId(String factoryId);

    /**
     * 按创建时间范围查询（跨所有工厂，用于平台统计）
     */
    java.util.List<ProductionBatch> findByCreatedAtBetween(LocalDateTime startTime, LocalDateTime endTime);

    /**
     * 统计指定状态的批次数量（跨所有工厂）
     */
    long countByStatus(ProductionBatchStatus status);

    /**
     * 平台统计里要排除的保密产品 (与 ProcessSecretAccessService.hiddenFromPlatform 同一口径, 按该批次所属工厂的开关):
     * B 档且「客户侧保管」(e) 开着, 或「工艺保密」(a) 与「平台看不到配方」(b) 都开着。没有配置行 = 关。
     */
    String HIDDEN_FROM_PLATFORM_POLICY = "SELECT 1 FROM ProcessSecretPolicy p "
            + "WHERE p.factoryId = b.factoryId AND p.productTypeId = b.productTypeId AND ("
            + "(p.storageMode = com.cretas.aims.entity.processsecret.ProcessSecretStorageMode.CUSTOMER_HELD "
            + "AND EXISTS (SELECT 1 FROM FactorySecrecySetting se WHERE se.factoryId = p.factoryId "
            + "AND se.itemCode = 'CUSTOMER_HELD' AND se.enabled = true)) "
            + "OR (EXISTS (SELECT 1 FROM FactorySecrecySetting sa WHERE sa.factoryId = p.factoryId "
            + "AND sa.itemCode = 'PROCESS_SECRET' AND sa.enabled = true) "
            + "AND EXISTS (SELECT 1 FROM FactorySecrecySetting sb WHERE sb.factoryId = p.factoryId "
            + "AND sb.itemCode = 'PLATFORM_RECIPE_BLOCK' AND sb.enabled = true)))";

    /**
     * 跨工厂批次总数, 不含平台看不到的保密产品的批次 (隐私条款第六条: 保密产品不纳入跨客户统计)。
     */
    @Query("SELECT COUNT(b) FROM ProductionBatch b WHERE NOT EXISTS (" + HIDDEN_FROM_PLATFORM_POLICY + ")")
    long countExcludingProcessSecretProducts();

    /**
     * 跨工厂某状态批次数, 不含平台看不到的保密产品的批次 (隐私条款第六条)。
     */
    @Query("SELECT COUNT(b) FROM ProductionBatch b WHERE b.status = :status AND NOT EXISTS ("
            + HIDDEN_FROM_PLATFORM_POLICY + ")")
    long countByStatusExcludingProcessSecretProducts(@Param("status") ProductionBatchStatus status);

    /** 按批次结束时间半开区间 [from, to) 取批次 (AI 成本查询与成本分析页同口径: 按结束日落期)。 */
    java.util.List<ProductionBatch> findByFactoryIdAndEndTimeGreaterThanEqualAndEndTimeLessThan(
            String factoryId, LocalDateTime from, LocalDateTime to);

    /**
     * 获取时间范围内的批次（用于成本分析和绩效计算）
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.factoryId = :factoryId AND b.startTime BETWEEN :startTime AND :endTime ORDER BY b.startTime DESC")
    java.util.List<ProductionBatch> findBatchesInDateRange(@Param("factoryId") String factoryId,
                                                           @Param("startTime") LocalDateTime startTime,
                                                           @Param("endTime") LocalDateTime endTime);

    /**
     * 查询已完成且有开始和结束时间的批次（用于计算平均生产周期）
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.factoryId = :factoryId AND b.status = 'COMPLETED' " +
           "AND b.startTime IS NOT NULL AND b.endTime IS NOT NULL AND b.createdAt >= :startDate")
    java.util.List<ProductionBatch> findCompletedBatchesWithTimes(@Param("factoryId") String factoryId,
                                                                   @Param("startDate") LocalDateTime startDate);

    /**
     * 根据批次号查找（**仅用于公开溯源查询**, trace_public tool 等）.
     *
     * @deprecated 对于内部业务 tool, 请使用 L30 的 {@code findByFactoryIdAndBatchNumber}
     *             (Spring Data derived method) 避免跨工厂数据泄露. 保留此 method
     *             仅为兼容 trace_public (消费者扫码 C 端).
     */
    @Deprecated
    @Query("SELECT b FROM ProductionBatch b WHERE b.batchNumber = :batchNumber")
    Optional<ProductionBatch> findByBatchNumber(@Param("batchNumber") String batchNumber);

    /**
     * 批量查询多个生产批次 - 解决 N+1 查询问题
     * @param ids 生产批次ID集合
     * @return 生产批次列表
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.id IN :ids")
    java.util.List<ProductionBatch> findByIdIn(@Param("ids") Collection<Long> ids);

    /**
     * 批量查询多个生产批次（带工厂ID过滤）- 解决 N+1 查询问题
     * @param ids 生产批次ID集合
     * @param factoryId 工厂ID
     * @return 生产批次列表
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.id IN :ids AND b.factoryId = :factoryId")
    java.util.List<ProductionBatch> findByIdInAndFactoryId(@Param("ids") Collection<Long> ids, @Param("factoryId") String factoryId);

    /**
     * 调度 Dashboard 今日排程里的工作流批次: 本厂 {@code day} 当天<b>有活动</b>的正式批次 (状态在 statuses 内)。
     * 「有活动」= 当天开工 / 当天完工 (COMPLETED 且 endTime 落在当天) / 当天有报工 (production_reports.report_date)
     * / 当天有加工环节记录 (processing_stage_records 的开始、结束或录入时间落在当天)。子查询都带 factory_id。
     * 不含 CLERK_WIP 中间工件 (同 {@link #findByFactoryIdAndProductionPlanIdIn} 口径)。软删由实体 @Where 过滤。
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.factoryId = :factoryId AND b.status IN :statuses "
           + "AND (b.batchType IS NULL OR b.batchType <> 'CLERK_WIP') AND ("
           + "  (b.startTime >= :dayStart AND b.startTime < :dayEnd) "
           + "  OR (b.status = :completed AND b.endTime >= :dayStart AND b.endTime < :dayEnd) "
           + "  OR EXISTS (SELECT 1 FROM ProductionReport r WHERE r.factoryId = :factoryId AND r.batchId = b.id "
           + "             AND r.reportDate = :day AND r.deletedAt IS NULL) "
           + "  OR EXISTS (SELECT 1 FROM ProcessingStageRecord s WHERE s.factoryId = :factoryId "
           + "             AND s.productionBatchId = b.id AND ((s.startTime >= :dayStart AND s.startTime < :dayEnd) "
           + "             OR (s.endTime >= :dayStart AND s.endTime < :dayEnd) "
           + "             OR (s.createdAt >= :dayStart AND s.createdAt < :dayEnd)))"
           + ") ORDER BY b.startTime, b.id")
    java.util.List<ProductionBatch> findActiveOnDayForDashboard(
            @Param("factoryId") String factoryId,
            @Param("statuses") Collection<com.cretas.aims.entity.enums.ProductionBatchStatus> statuses,
            @Param("completed") com.cretas.aims.entity.enums.ProductionBatchStatus completed,
            @Param("day") java.time.LocalDate day,
            @Param("dayStart") java.time.LocalDateTime dayStart,
            @Param("dayEnd") java.time.LocalDateTime dayEnd);

    /**
     * 调度 Dashboard「跨日在产」计数的候选: 本厂在 {@code before} 之前开工、此刻仍在产 (statuses) 的正式批次。
     * 调用方再减去当天有活动的那些。不含 CLERK_WIP。软删由实体上的 @Where 过滤。
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.factoryId = :factoryId AND b.status IN :statuses "
           + "AND b.startTime IS NOT NULL AND b.startTime < :before "
           + "AND (b.batchType IS NULL OR b.batchType <> 'CLERK_WIP') ORDER BY b.startTime, b.id")
    java.util.List<ProductionBatch> findRunningForDashboard(
            @Param("factoryId") String factoryId,
            @Param("statuses") Collection<com.cretas.aims.entity.enums.ProductionBatchStatus> statuses,
            @Param("before") java.time.LocalDateTime before);

    /**
     * 单元 F (F006 REQ-21): 查工厂下属于一组生产计划的全部批次 (按订单聚合出成率用).
     * 调用方先用 {@code ProductionPlanRepository.findByFactoryIdAndSourceOrderId} 取订单的计划 ids,
     * 再用本方法取这些计划下的全部批次。空集合 → 空列表 (Spring Data IN-空 行为)。
     *
     * <p><b>排除 CLERK_WIP</b> (2026-08-11): 逐道报工的中间半成品批次现在也挂 planId
     * (见 {@code ClerkProcessEntryServiceImpl#createProductionBatch} 注释) —— 它们是画布内部的
     * 中间工件, 原料成本已经沿 MaterialConsumption 边被成品批次回溯计入, 计进来会**重复计成本**。
     * 这个排除对存量是**行为不变**的: 在 WIP 挂 planId 之前, CLERK_WIP 批次的 production_plan_id
     * 恒为 NULL (prod 实测 40 行历史数据 CLERK_WIP 带计划数 = 0), 本查询本就返回不到它们。
     * batchType 允许 null (历史空值行不被误排除), 与 {@link #findRecentPricedBatches} 口径一致。
     *
     * @param factoryId 工厂ID (工厂隔离)
     * @param planIds   生产计划ID集合
     * @return 这些计划下的全部正式生产批次 (不含 CLERK_WIP 中间工件)
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.factoryId = :factoryId AND b.productionPlanId IN :planIds "
           + "AND (b.batchType IS NULL OR b.batchType <> 'CLERK_WIP')")
    java.util.List<ProductionBatch> findByFactoryIdAndProductionPlanIdIn(
            @Param("factoryId") String factoryId, @Param("planIds") Collection<String> planIds);

    /**
     * 完工链 GAP 6 (F006 — 2026-06-02): 查某工厂下关联指定生产计划的全部批次.
     * 计划级 {@code completeProduction} 用此方法找到关联批次并级联完成 + 发 BatchCompletedEvent (建成品).
     *
     * <p>命名遵循本仓库既有约定 (其它 finder 均不带 {@code AndDeletedAtIsNull} 后缀);
     * 调用方依赖批次 status 守卫, 不依赖软删除过滤。空 → 空列表。
     *
     * <p><b>排除 CLERK_WIP</b> (2026-08-11): 理由与行为不变性证明同
     * {@link #findByFactoryIdAndProductionPlanIdIn}。本方法的调用方尤其不能看到中间工件 ——
     * 计划级 {@code completeProduction} 会把查出来的批次级联完成并发 BatchCompletedEvent(建成品),
     * 把中间半成品批次当成品完工会凭空造出不存在的成品。
     * {@code OrderCostBreakdownService#computeByPlan} / {@code ProductionSummaryService} /
     * {@code InterimSettleServiceImpl} / {@code PrintController} 也走这条。
     *
     * @param factoryId        工厂ID (工厂隔离)
     * @param productionPlanId 生产计划ID
     * @return 关联该计划的全部正式生产批次 (不含 CLERK_WIP 中间工件)
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.factoryId = :factoryId "
           + "AND b.productionPlanId = :productionPlanId "
           + "AND (b.batchType IS NULL OR b.batchType <> 'CLERK_WIP')")
    java.util.List<ProductionBatch> findByFactoryIdAndProductionPlanId(
            @Param("factoryId") String factoryId, @Param("productionPlanId") String productionPlanId);

    /**
     * 质检放行 (缺口 11 第二轮审查 M2): 这些计划 (或计划 id 以 {@code planIdPrefix} 开头的计划, 给逐道录入锚号用)
     * 里有多少生产批次不合格未解除 (与 QualityStatus#isDispositionLocked 同一集合: 处置判返工 / 报废后
     * 状态不再是 FAILED, 但货一样不能放)。>0 ⇒ 这些计划的产出 (半成品行 / 在制批次 / 成品) 都不能放行。
     * 调用方用哨兵值代替空集合/空前缀 (IN () 与 LIKE '' 都会出错)。
     */
    @Query("SELECT COUNT(b) FROM ProductionBatch b WHERE b.factoryId = :factoryId AND b.deletedAt IS NULL "
           + "AND b.qualityStatus IN (com.cretas.aims.entity.enums.QualityStatus.FAILED, "
           + "com.cretas.aims.entity.enums.QualityStatus.REWORK_REQUIRED, "
           + "com.cretas.aims.entity.enums.QualityStatus.REWORKING, "
           + "com.cretas.aims.entity.enums.QualityStatus.REWORK_COMPLETED, "
           + "com.cretas.aims.entity.enums.QualityStatus.SCRAPPED) "
           + "AND (b.productionPlanId IN :planIds OR b.productionPlanId LIKE :planIdPrefixPattern ESCAPE '\\')")
    long countQcFailedInPlans(@Param("factoryId") String factoryId,
                              @Param("planIds") java.util.Collection<String> planIds,
                              @Param("planIdPrefixPattern") String planIdPrefixPattern);

    /**
     * 同上的计划范围里, 判了报废 (SCRAPPED) 的生产批次 (Owner 2026-11-09: 报废批次不挡同计划其它批次的放行,
     * 只有它自己的货留下)。质检放行用它把「不合格未解除」里的报废批次挑出来, 再按归属判这次要放的货是不是报废批的。
     */
    @Query("SELECT b.id AS id, b.batchNumber AS batchNumber FROM ProductionBatch b "
           + "WHERE b.factoryId = :factoryId AND b.deletedAt IS NULL "
           + "AND b.qualityStatus = com.cretas.aims.entity.enums.QualityStatus.SCRAPPED "
           + "AND (b.productionPlanId IN :planIds OR b.productionPlanId LIKE :planIdPrefixPattern ESCAPE '\\') "
           + "ORDER BY b.id")
    java.util.List<ScrappedBatchRef> findScrappedInPlans(@Param("factoryId") String factoryId,
                                                        @Param("planIds") java.util.Collection<String> planIds,
                                                        @Param("planIdPrefixPattern") String planIdPrefixPattern);

    /** 一次取出这些生产批次的计划 id (质检放行反查计划, 第三轮审查 L-6: 不逐个 findById)。 */
    @Query("SELECT DISTINCT b.productionPlanId FROM ProductionBatch b WHERE b.factoryId = :factoryId "
           + "AND b.id IN :ids AND b.productionPlanId IS NOT NULL")
    java.util.List<String> findPlanIdsByIds(@Param("factoryId") String factoryId,
                                           @Param("ids") java.util.Collection<Long> ids);

    /** Cleanup-only lineage lookup: includes CLERK_WIP batches for reversal repair. */
    java.util.List<ProductionBatch> findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(
            String factoryId, String productionPlanId);

    /**
     * 三价对比看板 (per-SKU): 某产品最近一条已算出 {@code unitCost} 的批次 (按创建时间倒序).
     *
     * <p>{@code unitCost} 由 {@link ProductionBatch#calculateMetrics()} 诚实计算 (元/产出单位, 跨单位也照算;
     * 无成本输入时留 null, 见实体注释) — 本查询只取有值的行, 调用方用最新一条作为「实际成本」看板取数,
     * 空列表即诚实缺数据 (不臆造 0)。排除 CLERK_WIP 内部工件批次, 与 {@link #findByFactoryId} 口径统一
     * (batchType 允许 null, 与既有排除写法不同 — 避免历史空 batchType 记录被误排除)。
     *
     * @param factoryId     工厂ID
     * @param productTypeId 产品类型ID
     * @param pageable      调用方传 {@code PageRequest.of(0, 1)} 只取最近一条
     * @return 按 createdAt 倒序的批次列表 (通常调用方只用第 0 条)
     */
    @Query("SELECT p FROM ProductionBatch p WHERE p.factoryId = :factoryId AND p.productTypeId = :productTypeId " +
           "AND p.unitCost IS NOT NULL AND (p.batchType IS NULL OR p.batchType <> 'CLERK_WIP') " +
           "ORDER BY p.createdAt DESC")
    java.util.List<ProductionBatch> findRecentPricedBatches(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            Pageable pageable);

    /**
     * 统计关联生产计划中未完成的批次数量
     * 用于供应链联动：批次报工后判断PP是否全部完成
     *
     * <p><b>排除 CLERK_WIP</b> (2026-08-11): 中间半成品批次常年停在 IN_PROGRESS (它没有"完工"
     * 这个语义, 见 {@code ClerkProcessEntryServiceImpl} 建批时写死 IN_PROGRESS)。WIP 挂上 planId
     * 之后若不排除, 本计数永远 &gt; 0 → **计划永远判不出"全部完成"**, 供应链联动直接失效。
     * 对存量行为不变: WIP 之前 production_plan_id 恒为 NULL, 本就统计不到。
     *
     * @param productionPlanId 生产计划ID
     * @param status 排除的状态（通常为 COMPLETED）
     * @return 未处于指定状态的正式批次数量 (不含 CLERK_WIP 中间工件)
     */
    @Query("SELECT COUNT(b) FROM ProductionBatch b WHERE b.productionPlanId = :productionPlanId "
           + "AND b.status <> :status "
           + "AND (b.batchType IS NULL OR b.batchType <> 'CLERK_WIP')")
    long countByProductionPlanIdAndStatusNot(
            @Param("productionPlanId") String productionPlanId,
            @Param("status") ProductionBatchStatus status);

    /**
     * 按产品类型统计生产数量
     * 返回: [productTypeId, productName, SUM(actualQuantity), unit]
     *
     * @param factoryId 工厂ID
     * @param startTime 开始时间
     * @param endTime 结束时间
     * @return 统计结果列表
     */
    @Query("SELECT b.productTypeId, b.productName, SUM(b.actualQuantity), b.unit " +
           "FROM ProductionBatch b " +
           "WHERE b.factoryId = :factoryId " +
           "AND b.status = 'COMPLETED' " +
           "AND b.createdAt >= :startTime " +
           "AND b.createdAt < :endTime " +
           "GROUP BY b.productTypeId, b.productName, b.unit " +
           "ORDER BY SUM(b.actualQuantity) DESC")
    java.util.List<Object[]> findProductionByProduct(
            @Param("factoryId") String factoryId,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 查询工厂最近已完成的生产批次（最多50条）
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.factoryId = :factoryId AND b.status = 'COMPLETED' " +
           "ORDER BY b.endTime DESC NULLS LAST")
    java.util.List<ProductionBatch> findRecentCompletedByFactory(
            @Param("factoryId") String factoryId,
            org.springframework.data.domain.Pageable pageable);

    default java.util.List<ProductionBatch> findRecentCompletedByFactory(String factoryId) {
        return findRecentCompletedByFactory(factoryId,
                org.springframework.data.domain.PageRequest.of(0, 50));
    }

    /**
     * 查询工厂下某产品最近 N 个已完成批次 (按 endTime 倒序, endTime null 降最后).
     *
     * <p>BOM 出成率评估服务 ({@link com.cretas.aims.service.bom.impl.BomYieldEstimateServiceImpl})
     * 用此方法取同工厂、同 SKU 的正式已完成批次。查询不限 Workflow，试产批次和
     * CLERK_WIP 内部中间批次不纳入系统历史出成率.</p>
     *
     * @param factoryId     工厂 ID (租户隔离)
     * @param productTypeId 产品类型 ID
     * @param pageable      分页；历史出成率传 {@code Pageable.unpaged()} 取全部正式批次
     * @return 已完成批次列表, 按 endTime DESC NULLS LAST
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.factoryId = :factoryId "
            + "AND b.productTypeId = :productTypeId AND b.status = 'COMPLETED' "
            + "AND (b.isTrial IS NULL OR b.isTrial = false) "
            + "AND (b.batchType IS NULL OR b.batchType <> 'CLERK_WIP') "
            + "ORDER BY b.endTime DESC NULLS LAST")
    java.util.List<ProductionBatch> findRecentCompletedByFactoryAndProductType(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            org.springframework.data.domain.Pageable pageable);

    /**
     * SP9-M3: 查询时间区间内已完工批次, 可选产品类型过滤.
     *
     * <p>CAST(:productTypeId AS string) IS NULL 处理可选过滤参数 (PG 严格类型推断兜底).
     * 结果按 createdAt 倒序.</p>
     *
     * @param factoryId     工厂 ID (租户隔离)
     * @param startDate     区间开始 (inclusive)
     * @param endDate       区间结束 (inclusive, end-of-day)
     * @param productTypeId 产品类型 ID 过滤 (null = 全部)
     */
    @Query("SELECT b FROM ProductionBatch b WHERE b.factoryId = :factoryId "
            + "AND b.status = 'COMPLETED' "
            + "AND b.createdAt >= :startDate AND b.createdAt <= :endDate "
            + "AND (CAST(:productTypeId AS string) IS NULL OR b.productTypeId = :productTypeId) "
            + "ORDER BY b.createdAt DESC")
    java.util.List<ProductionBatch> findCompletedBatchesForLaborComparison(
            @Param("factoryId") String factoryId,
            @Param("startDate") java.time.LocalDateTime startDate,
            @Param("endDate") java.time.LocalDateTime endDate,
            @Param("productTypeId") String productTypeId);

    /**
     * 成品出厂核算 — 已完工批次列表 (含关联订单 ID).
     *
     * <p>LEFT JOIN production_plans 获取 source_order_id (存货生产无关联订单时为 null).
     * 只返回非试产 (is_trial=false)、非文员WIP (batchType &lt;&gt; 'CLERK_WIP') 的正式批次.
     * 可选按 productTypeId 过滤.
     *
     * @param factoryId     工厂 ID (租户隔离)
     * @param since         完工时间下限 (endTime &gt;= since)
     * @param productTypeId 产品类型过滤 (null = 全部)
     * @return Object[] 每行: [batchNumber, orderId, productName, plannedQty, actualQty, unit, endTime, totalCost]
     */
    @Query(value = "SELECT b.batch_number, pp.source_order_id, b.product_name, " +
                   "       b.planned_quantity, b.actual_quantity, b.unit, b.end_time, b.total_cost " +
                   "FROM production_batches b " +
                   "LEFT JOIN production_plans pp ON pp.id::text = b.production_plan_id " +
                   "WHERE b.factory_id = :factoryId " +
                   "  AND b.status = 'COMPLETED' " +
                   "  AND b.batch_type <> 'CLERK_WIP' " +
                   NON_TRIAL_BATCH_SQL +
                   "  AND b.end_time >= :since " +
                   "  AND (CAST(:productTypeId AS text) IS NULL OR b.product_type_id = :productTypeId) " +
                   "ORDER BY b.end_time DESC NULLS LAST",
           nativeQuery = true)
    java.util.List<Object[]> findFinishedBatchSummaries(
            @Param("factoryId") String factoryId,
            @Param("since") java.time.LocalDateTime since,
            @Param("productTypeId") String productTypeId);

    /**
     * 同上的计划范围里「不合格未解除、且不是报废」的批次数 —— 一条语句 (#1548 第二轮审查 4: 原来拿计数减报废清单长度,
     * 两条语句之间能被插进来)。质检放行据此整计划拒绝; 报废批次另按归属判。
     */
    @Query("SELECT COUNT(b) FROM ProductionBatch b WHERE b.factoryId = :factoryId AND b.deletedAt IS NULL "
           + "AND b.qualityStatus IN (com.cretas.aims.entity.enums.QualityStatus.FAILED, "
           + "com.cretas.aims.entity.enums.QualityStatus.REWORK_REQUIRED, "
           + "com.cretas.aims.entity.enums.QualityStatus.REWORKING, "
           + "com.cretas.aims.entity.enums.QualityStatus.REWORK_COMPLETED) "
           + "AND (b.productionPlanId IN :planIds OR b.productionPlanId LIKE :planIdPrefixPattern ESCAPE '\\')")
    long countUnclearedNotScrappedInPlans(@Param("factoryId") String factoryId,
                                          @Param("planIds") java.util.Collection<String> planIds,
                                          @Param("planIdPrefixPattern") String planIdPrefixPattern);

    /**
     * 给计划下<b>所有</b>生产批次 (含逐道录入的 CLERK_WIP, 与 countQcFailedInPlans 同一范围) 加行锁, 按 id 顺序。
     * 计划级放行在读兄弟批次状态之前先拿这把锁 (#1548 第二轮审查 1/3): 质检判 FAILED 写批次状态要等它, 不会出现
     * 「放行读到兄弟批合格、同时兄弟批被判不合格」的丢失更新。锁顺序: 生产批次 → 成品行, 与既有路径一致。
     * 原生 SQL 只取 id: 锁本身不需要实体, 状态在拿到锁之后用 {@link #findQcStatesInPlan} 重新读。
     */
    @Query(value = "SELECT id FROM production_batches WHERE factory_id = :factoryId "
           + "AND production_plan_id = :planId AND deleted_at IS NULL ORDER BY id FOR UPDATE", nativeQuery = true)
    java.util.List<Long> lockAllIdsInPlan(@Param("factoryId") String factoryId, @Param("planId") String planId);

    /** 计划下所有生产批次 (含 CLERK_WIP) 的质检状态, 拿到 {@link #lockAllIdsInPlan} 的锁之后读。 */
    @Query("SELECT b.id AS id, b.batchNumber AS batchNumber, b.qualityStatus AS qualityStatus FROM ProductionBatch b "
           + "WHERE b.factoryId = :factoryId AND b.productionPlanId = :planId AND b.deletedAt IS NULL ORDER BY b.id")
    java.util.List<PlanBatchQcState> findQcStatesInPlan(@Param("factoryId") String factoryId,
                                                         @Param("planId") String planId);

    /** 计划内批次的质检状态投影。 */
    interface PlanBatchQcState {
        Long getId();

        String getBatchNumber();

        com.cretas.aims.entity.enums.QualityStatus getQualityStatus();
    }

    /** 报废批次的最小投影 (只要 id 和批号; 不取整实体, 免得把 jsonb 等无关列读回来)。 */
    interface ScrappedBatchRef {
        Long getId();

        String getBatchNumber();
    }
}
