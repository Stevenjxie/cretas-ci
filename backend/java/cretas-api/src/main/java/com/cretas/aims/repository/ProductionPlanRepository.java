package com.cretas.aims.repository;

import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.enums.PlanSourceType;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.entity.enums.ProductionPlanType;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 生产计划数据访问接口
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Repository
public interface ProductionPlanRepository extends JpaRepository<ProductionPlan, String>,
        JpaSpecificationExecutor<ProductionPlan> {

    /**
     * 根据计划编号查找
     */
    Optional<ProductionPlan> findByPlanNumber(String planNumber);

    /**
     * 根据工厂ID和计划编号查找（工厂隔离）
     */
    Optional<ProductionPlan> findByFactoryIdAndPlanNumber(String factoryId, String planNumber);

    /**
     * 根据ID和工厂ID查找（工厂隔离）
     */
    Optional<ProductionPlan> findByIdAndFactoryId(String id, String factoryId);

    boolean existsByIdAndFactoryIdAndIsForceInsertedTrue(String id, String factoryId);

    @Query("SELECT COUNT(p) > 0 FROM ProductionPlan p WHERE p.factoryId = :factoryId "
            + "AND p.startTime = :start AND p.status <> :cancelled AND p.deletedAt IS NULL "
            + "AND (p.suggestedProductionLineId = :lineId OR p.suggestedProductionLineId IS NULL)")
    boolean existsActivePlanAtInsertSlotStart(@Param("factoryId") String factoryId,
                                              @Param("lineId") String lineId,
                                              @Param("start") LocalDateTime start,
                                              @Param("cancelled") ProductionPlanStatus cancelled);

    /** 批量按 id 取本厂计划 (避免逐个 findByIdAndFactoryId 的 N+1)。 */
    List<ProductionPlan> findByFactoryIdAndIdIn(String factoryId, Collection<String> ids);

    Optional<ProductionPlan> findByFactoryIdAndCreatedByAndClientRequestId(
            String factoryId, Long createdBy, String clientRequestId);

    Optional<ProductionPlan> findTopByFactoryIdAndProductTypeIdAndSourceTypeAndPlannedDateAndPlannedQuantityAndCreatedAtAfterOrderByCreatedAtDesc(
            String factoryId,
            String productTypeId,
            PlanSourceType sourceType,
            LocalDate plannedDate,
            BigDecimal plannedQuantity,
            LocalDateTime createdAtAfter);

    /**
     * R6 (2026-06-14): 悲观写锁取计划, 用于 createBatchFromPlan / startProduction 串行化状态推进.
     *
     * <p>并发双击/重试时, 第二个请求拿锁后看到计划已 IN_PROGRESS → 状态校验抛 409, 不再双建批次。
     * 不引入 @Version (避免改表 = Flyway 红线), 用行级悲观锁达到同样的"PENDING→IN_PROGRESS"原子性。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM ProductionPlan p WHERE p.id = :id")
    Optional<ProductionPlan> findByIdForUpdate(@Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM ProductionPlan p WHERE p.id = :id AND p.factoryId = :factoryId")
    Optional<ProductionPlan> findByIdAndFactoryIdForUpdate(@Param("id") String id, @Param("factoryId") String factoryId);

    /**
     * 锁住这条计划并返回它已提交的最新状态 (原生 SQL, 不经持久化上下文)。
     * 排程落库前用: 与「取消生产计划」(同一行 FOR UPDATE) 串行, 取消之后不会再长出未开工的排程行。
     */
    @Query(value = "SELECT status FROM production_plans WHERE id = :id AND factory_id = :factoryId FOR UPDATE",
            nativeQuery = true)
    Optional<String> lockStatusForUpdate(@Param("id") String id, @Param("factoryId") String factoryId);

    /**
     * 查找工厂的所有生产计划
     */
    List<ProductionPlan> findByFactoryId(String factoryId);

    /** Database-level creator filter for unpaged alternate production-plan cards. */
    List<ProductionPlan> findByFactoryIdAndCreatedByIn(String factoryId, Collection<Long> creatorIds);

    /**
     * 按 id 前缀查计划 (①d 复用半成品前段血缘: SFI 锚 {@code CLK-SEMI-{planId8}-...} 只留 planId 前 8 位,
     * 需按前缀反查生产它的来源计划)。唯一命中才用于前段接续, 多命中=歧义 → 诚实不接。
     */
    List<ProductionPlan> findByFactoryIdAndIdStartingWith(String factoryId, String idPrefix);

    /**
     * 完整计划 id 半成品锚第一次落库的时刻是判断旧锚可能写入者的分界，不是旧锚最后写入时间。
     * 旧计划可以继续使用已有旧锚；仅在全部写入口切到新代码、旧版本不再并行写入且未回滚的前提下，严格晚于分界
     * 新建的计划才可视为不可能写过旧锚。新旧版本并行写入或回滚后，这一推断不再可靠，须先停用旧写入口并核对存量。
     * 等于分界或创建时间未知时保守计为可能写入者，避免同一时间戳的顺序无法证明。
     * {@code null} = 还没有任何完整 id 锚 (新代码还没写过, 分界未知)。长度 > 40 只挑完整 UUID 锚
     * (旧锚连结单序号最长约 30 位), 计划 id 短的新锚不计入, 只会让分界偏晚 (偏保守)。
     * ⚠ 回滚到修复前的代码会给分界之后建的计划写旧锚，不能继续按该分界认定旧锚归属。
     */
    @Query("SELECT MIN(s.createdAt) FROM SemiFinishedInventory s "
            + "WHERE s.intermediateBatchNo LIKE 'CLK-SEMI-%' AND LENGTH(s.intermediateBatchNo) > 40")
    LocalDateTime findFullIdClerkAnchorCutover();

    /**
     * 本厂计划 id 前 8 位等于 {@code head8} 的<b>已软删</b>计划数 (原生 SQL 绕开实体上的 deleted_at 过滤)。
     * 软删掉的同前缀计划当年也可能在旧锚上留过行, 不能因为它删了就把旧锚判给剩下那个。
     */
    @Query(value = "SELECT COUNT(*) FROM production_plans WHERE factory_id = :factoryId AND LEFT(id, 8) = :head8 "
            + "AND deleted_at IS NOT NULL", nativeQuery = true)
    long countDeletedByFactoryIdAndIdHead8(@Param("factoryId") String factoryId, @Param("head8") String head8);

    /** 包含软删计划；前缀按字面值比较，避免 % / _ 变成通配符。 */
    @Query(value = "SELECT id FROM production_plans WHERE factory_id = :factoryId AND deleted_at IS NOT NULL "
            + "AND LEFT(id, CHAR_LENGTH(:prefix)) = :prefix", nativeQuery = true)
    List<String> findDeletedIdsByFactoryAndLiteralPrefix(@Param("factoryId") String factoryId,
                                                          @Param("prefix") String prefix);

    /** 同 {@link #countDeletedByFactoryIdAndIdHead8}，数不晚于分界和创建时间未知的计划。 */
    @Query(value = "SELECT COUNT(*) FROM production_plans WHERE factory_id = :factoryId AND LEFT(id, 8) = :head8 "
            + "AND deleted_at IS NOT NULL AND (created_at IS NULL OR created_at <= :cutover)", nativeQuery = true)
    long countDeletedByFactoryIdAndIdHead8CreatedBefore(@Param("factoryId") String factoryId,
                                                        @Param("head8") String head8,
                                                        @Param("cutover") LocalDateTime cutover);

    /**
     * 查找工厂的生产计划（分页）
     */
    Page<ProductionPlan> findByFactoryId(String factoryId, Pageable pageable);

    /**
     * 根据状态查找生产计划
     */
    List<ProductionPlan> findByFactoryIdAndStatus(String factoryId, ProductionPlanStatus status);

    /**
     * 根据状态查找生产计划（分页）
     */
    Page<ProductionPlan> findByFactoryIdAndStatus(String factoryId, ProductionPlanStatus status, Pageable pageable);

    List<ProductionPlan> findByFactoryIdAndStatusIn(String factoryId, Collection<ProductionPlanStatus> statuses);

    /**
     * Counts non-terminal plan references before a Workflow activation is disabled.
     * The selected workflow is an immutable creation-time authority and must not be
     * orphaned while the plan is still running.
     */
    long countByFactoryIdAndSelectedWorkflowIdAndStatusIn(
            String factoryId,
            Long selectedWorkflowId,
            Collection<ProductionPlanStatus> statuses);

    /** Counts every physical immutable plan snapshot, including soft-deleted history. */
    @Query(value = "SELECT COUNT(*) FROM production_plans " +
            "WHERE factory_id = :factoryId AND selected_workflow_id = :selectedWorkflowId",
            nativeQuery = true)
    long countAllPhysicalByFactoryIdAndSelectedWorkflowId(
            @Param("factoryId") String factoryId,
            @Param("selectedWorkflowId") Long selectedWorkflowId);

    /** Exact Workflow row bindings used by version history and zero-report automatic repin. */
    List<ProductionPlan> findByFactoryIdAndSelectedWorkflowIdIn(
            String factoryId,
            Collection<Long> selectedWorkflowIds);

    Page<ProductionPlan> findByFactoryIdAndStatusIn(String factoryId, Collection<ProductionPlanStatus> statuses, Pageable pageable);

    /**
     * 生产计划列表搜索 (headed-audit 修复, 2026-07-03): 按计划编号/产品名称模糊匹配, 配合状态过滤/全量.
     *
     * <p>keyword 为 null/空时不过滤 (CAST 给 PG 类型 hint, 见 database-entity-sync.md 参数-side IS NULL 规范)。
     * productType 走只读 LEFT JOIN (与 {@link ProductionPlan#getProductType()} 同一 product_type_id 列),
     * 避免 FK 脏数据丢行。
     */
    @Query("SELECT p FROM ProductionPlan p LEFT JOIN p.productType pt " +
           "WHERE p.factoryId = :factoryId " +
           "AND (CAST(:keyword AS string) IS NULL " +
           "     OR LOWER(p.planNumber) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')) " +
           "     OR LOWER(pt.name) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')))")
    Page<ProductionPlan> findByFactoryIdAndKeyword(@Param("factoryId") String factoryId,
                                                    @Param("keyword") String keyword,
                                                    Pageable pageable);

    @Query("SELECT p FROM ProductionPlan p LEFT JOIN p.productType pt " +
           "WHERE p.factoryId = :factoryId AND p.status = :status " +
           "AND (CAST(:keyword AS string) IS NULL " +
           "     OR LOWER(p.planNumber) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')) " +
           "     OR LOWER(pt.name) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')))")
    Page<ProductionPlan> findByFactoryIdAndStatusAndKeyword(@Param("factoryId") String factoryId,
                                                             @Param("status") ProductionPlanStatus status,
                                                             @Param("keyword") String keyword,
                                                             Pageable pageable);

    @Query("SELECT p FROM ProductionPlan p LEFT JOIN p.productType pt " +
           "WHERE p.factoryId = :factoryId AND p.status IN :statuses " +
           "AND (CAST(:keyword AS string) IS NULL " +
           "     OR LOWER(p.planNumber) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')) " +
           "     OR LOWER(pt.name) LIKE LOWER(CONCAT('%', CAST(:keyword AS string), '%')))")
    Page<ProductionPlan> findByFactoryIdAndStatusInAndKeyword(@Param("factoryId") String factoryId,
                                                               @Param("statuses") Collection<ProductionPlanStatus> statuses,
                                                               @Param("keyword") String keyword,
                                                               Pageable pageable);

    /**
     * 查找指定日期范围内的生产计划
     * 暂时注释 - 数据库表中没有planned_date字段
     */
    // @Query("SELECT p FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
    //        "AND p.plannedDate BETWEEN :startDate AND :endDate")
    // List<ProductionPlan> findByDateRange(@Param("factoryId") String factoryId,
    //                                      @Param("startDate") LocalDate startDate,
    //                                      @Param("endDate") LocalDate endDate);

    /**
     * 查找今日的生产计划
     * 暂时注释 - 数据库表中没有planned_date字段
     */
    // @Query("SELECT p FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
    //        "AND p.plannedDate = CURRENT_DATE")
    // List<ProductionPlan> findTodayPlans(@Param("factoryId") String factoryId);

    /**
     * 根据产品类型查找生产计划
     */
    List<ProductionPlan> findByFactoryIdAndProductTypeId(String factoryId, String productTypeId);

    /**
     * 根据客户订单号查找
     */
    Optional<ProductionPlan> findByCustomerOrderNumber(String customerOrderNumber);

    /**
     * 统计生产计划状态
     */
    /**
     * 交货预警查询 (M-DELIVERY-WARN-1, Sprint 4 W2).
     * 查找当前未完成且 expectedCompletionDate &lt; today + windowDays 的生产计划。
     * 包括已超期 (expectedCompletionDate &lt; today) — 由 Service 分级。
     */
    @Query("SELECT p FROM ProductionPlan p " +
           "WHERE p.factoryId = :factoryId " +
           "AND p.expectedCompletionDate IS NOT NULL " +
           "AND p.expectedCompletionDate < :upperBound " +
           "AND p.status NOT IN ('COMPLETED', 'CANCELLED') " +
           "ORDER BY p.expectedCompletionDate ASC NULLS LAST")
    List<ProductionPlan> findDeliveryWarnPlans(@Param("factoryId") String factoryId,
                                                @Param("upperBound") java.time.LocalDate upperBound);

    @Query("SELECT p.status, COUNT(p) FROM ProductionPlan p " +
           "WHERE p.factoryId = :factoryId GROUP BY p.status")
    List<Object[]> countByStatus(@Param("factoryId") String factoryId);

    /**
     * 获取需要执行的计划（待处理且到达计划日期）
     * 暂时注释 - 数据库表中没有planned_date字段
     */
    // @Query("SELECT p FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
    //        "AND p.status = 'PENDING' AND p.plannedDate <= CURRENT_DATE " +
    //        "ORDER BY p.priority DESC, p.plannedDate ASC")
    // List<ProductionPlan> findPendingPlansToExecute(@Param("factoryId") String factoryId);

    /**
     * 计算总成本
     */
    @Query("SELECT SUM(COALESCE(p.actualMaterialCost, 0) + " +
           "COALESCE(p.actualLaborCost, 0) + " +
           "COALESCE(p.actualEquipmentCost, 0) + " +
           "COALESCE(p.actualOtherCost, 0)) " +
           "FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.status = 'COMPLETED'")
    Double calculateTotalCost(@Param("factoryId") String factoryId);

    /**
     * 统计工厂的生产计划数量
     */
    long countByFactoryId(String factoryId);

    /**
     * 查找待匹配的未来计划
     * 条件：PENDING状态 + FUTURE类型 + 指定产品类型 + 创建时间早于批次入库时间 + 未完全匹配
     */
    @Query("SELECT p FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.planType = :planType " +
           "AND p.status = :status " +
           "AND p.productTypeId IN :productTypeIds " +
           "AND p.createdAt < :batchCreatedAt " +
           "AND (p.isFullyMatched = false OR p.isFullyMatched IS NULL) " +
           "ORDER BY p.createdAt ASC")
    List<ProductionPlan> findPendingFuturePlansForMatching(
            @Param("factoryId") String factoryId,
            @Param("planType") ProductionPlanType planType,
            @Param("status") ProductionPlanStatus status,
            @Param("productTypeIds") List<String> productTypeIds,
            @Param("batchCreatedAt") LocalDateTime batchCreatedAt);

    /**
     * 统计工厂指定状态的生产计划数量
     */
    long countByFactoryIdAndStatus(String factoryId, ProductionPlanStatus status);

    /**
     * 计算工厂的总产量
     */
    @Query("SELECT SUM(p.actualQuantity) FROM ProductionPlan p WHERE p.factoryId = :factoryId")
    BigDecimal calculateTotalOutput(@Param("factoryId") String factoryId);

    /**
     * 计算指定日期范围内的产量
     */
    @Query("SELECT SUM(p.actualQuantity) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.endTime BETWEEN :startDate AND :endDate")
    BigDecimal calculateOutputBetweenDates(@Param("factoryId") String factoryId,
                                           @Param("startDate") LocalDateTime startDate,
                                           @Param("endDate") LocalDateTime endDate);

    /**
     * 计算指定日期范围内的计划产量
     * 用于 KPI 计算：产量完成率 = 实际产量 / 计划产量
     */
    @Query("SELECT SUM(p.plannedQuantity) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.endTime BETWEEN :startDate AND :endDate")
    BigDecimal calculatePlannedOutputBetweenDates(@Param("factoryId") String factoryId,
                                                   @Param("startDate") LocalDateTime startDate,
                                                   @Param("endDate") LocalDateTime endDate);

    /**
     * 计算指定日期范围内的总成本
     */
    @Query("SELECT SUM(COALESCE(p.actualMaterialCost, 0) + " +
           "COALESCE(p.actualLaborCost, 0) + " +
           "COALESCE(p.actualEquipmentCost, 0) + " +
           "COALESCE(p.actualOtherCost, 0)) " +
           "FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.endTime BETWEEN :startDate AND :endDate")
    BigDecimal calculateTotalCostBetweenDates(@Param("factoryId") String factoryId,
                                              @Param("startDate") LocalDateTime startDate,
                                              @Param("endDate") LocalDateTime endDate);

    /**
     * 结束时间在区间内的计划数 (含端点), 口径与 {@link #calculateTotalCostBetweenDates} 一致,
     * 用来算「完工计划数 / 平均每计划成本」(LSM-COSTBI 第 12 项)。
     */
    @Query("SELECT COUNT(p) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.endTime BETWEEN :startDate AND :endDate")
    long countEndedBetweenDates(@Param("factoryId") String factoryId,
                                @Param("startDate") LocalDateTime startDate,
                                @Param("endDate") LocalDateTime endDate);

    /**
     * {@link #countEndedBetweenDates} 里四项实际成本至少录了一项的计划数。
     * 只有它等于完工计划数时, 平均每计划成本才有意义 (没录成本的计划不能当 0 进分母)。
     */
    @Query("SELECT COUNT(p) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.endTime BETWEEN :startDate AND :endDate " +
           "AND (p.actualMaterialCost IS NOT NULL OR p.actualLaborCost IS NOT NULL " +
           "OR p.actualEquipmentCost IS NOT NULL OR p.actualOtherCost IS NOT NULL)")
    long countCostRecordedEndedBetweenDates(@Param("factoryId") String factoryId,
                                            @Param("startDate") LocalDateTime startDate,
                                            @Param("endDate") LocalDateTime endDate);

    /**
     * 计算指定日期范围内的原材料成本
     */
    @Query("SELECT SUM(p.actualMaterialCost) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.endTime BETWEEN :startDate AND :endDate")
    BigDecimal calculateMaterialCostBetweenDates(@Param("factoryId") String factoryId,
                                                 @Param("startDate") LocalDateTime startDate,
                                                 @Param("endDate") LocalDateTime endDate);

    /**
     * 计算指定日期范围内的人工成本
     */
    @Query("SELECT SUM(p.actualLaborCost) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.endTime BETWEEN :startDate AND :endDate")
    BigDecimal calculateLaborCostBetweenDates(@Param("factoryId") String factoryId,
                                              @Param("startDate") LocalDateTime startDate,
                                              @Param("endDate") LocalDateTime endDate);

    /**
     * 计算指定日期范围内的设备成本
     */
    @Query("SELECT SUM(p.actualEquipmentCost) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.endTime BETWEEN :startDate AND :endDate")
    BigDecimal calculateEquipmentCostBetweenDates(@Param("factoryId") String factoryId,
                                                  @Param("startDate") LocalDateTime startDate,
                                                  @Param("endDate") LocalDateTime endDate);

    /**
     * 计算指定日期范围内的其他成本
     */
    @Query("SELECT SUM(p.actualOtherCost) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.endTime BETWEEN :startDate AND :endDate")
    BigDecimal calculateOtherCostBetweenDates(@Param("factoryId") String factoryId,
                                              @Param("startDate") LocalDateTime startDate,
                                              @Param("endDate") LocalDateTime endDate);

    /**
     * 统计指定日期范围内的生产计划数量
     * 暂时注释 - 数据库表中没有planned_date字段
     */
    // @Query("SELECT COUNT(p) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
    //        "AND p.plannedDate BETWEEN :startDate AND :endDate")
    // long countByFactoryIdAndDateRange(@Param("factoryId") String factoryId,
    //                                   @Param("startDate") LocalDate startDate,
    //                                   @Param("endDate") LocalDate endDate);

    /**
     * 统计指定日期范围内指定状态的生产计划数量
     * 暂时注释 - 数据库表中没有planned_date字段
     */
    // @Query("SELECT COUNT(p) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
    //        "AND p.status = :status AND p.plannedDate BETWEEN :startDate AND :endDate")
    // long countByFactoryIdAndStatusAndDateRange(@Param("factoryId") String factoryId,
    //                                            @Param("status") ProductionPlanStatus status,
    //                                            @Param("startDate") LocalDate startDate,
    //                                            @Param("endDate") LocalDate endDate);

    // ==================== 调度员模块扩展方法 ====================

    /**
     * 根据计划来源类型查找生产计划
     *
     * @param factoryId 工厂ID
     * @param sourceType 来源类型
     * @param pageable 分页参数
     * @return 生产计划分页数据
     * @since 2025-12-28
     */
    Page<ProductionPlan> findByFactoryIdAndSourceType(
            String factoryId,
            PlanSourceType sourceType,
            Pageable pageable);

    /**
     * 根据多个来源类型查找生产计划
     *
     * @param factoryId 工厂ID
     * @param sourceTypes 来源类型列表
     * @param pageable 分页参数
     * @return 生产计划分页数据
     * @since 2025-12-28
     */
    Page<ProductionPlan> findByFactoryIdAndSourceTypeIn(
            String factoryId,
            List<PlanSourceType> sourceTypes,
            Pageable pageable);

    /**
     * 查找混批计划
     *
     * @param factoryId 工厂ID
     * @param isMixedBatch 是否混批
     * @param pageable 分页参数
     * @return 生产计划分页数据
     * @since 2025-12-28
     */
    Page<ProductionPlan> findByFactoryIdAndIsMixedBatch(
            String factoryId,
            Boolean isMixedBatch,
            Pageable pageable);

    /**
     * 查找紧急计划 (CR < 1)
     *
     * @param factoryId 工厂ID
     * @param crThreshold CR阈值
     * @return 紧急计划列表
     * @since 2025-12-28
     */
    @Query("SELECT p FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.crValue IS NOT NULL AND p.crValue < :crThreshold " +
           "AND p.status NOT IN ('COMPLETED', 'CANCELLED') " +
           "ORDER BY p.crValue ASC")
    List<ProductionPlan> findUrgentPlans(
            @Param("factoryId") String factoryId,
            @Param("crThreshold") BigDecimal crThreshold);

    /**
     * 按CR值排序查找待处理计划
     *
     * @param factoryId 工厂ID
     * @param status 状态
     * @param pageable 分页参数
     * @return 生产计划分页数据
     * @since 2025-12-28
     */
    @Query("SELECT p FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.status = :status " +
           "ORDER BY CASE WHEN p.crValue IS NULL THEN 999 ELSE p.crValue END ASC, " +
           "CASE WHEN p.priority IS NULL THEN 0 ELSE p.priority END DESC")
    Page<ProductionPlan> findByFactoryIdAndStatusOrderByCrValue(
            @Param("factoryId") String factoryId,
            @Param("status") ProductionPlanStatus status,
            Pageable pageable);

    /**
     * 查找客户订单计划
     *
     * @param factoryId 工厂ID
     * @param sourceOrderId 订单ID
     * @return 关联的生产计划列表
     * @since 2025-12-28
     */
    List<ProductionPlan> findByFactoryIdAndSourceOrderId(
            String factoryId,
            String sourceOrderId);

    /**
     * 查找AI预测计划（按置信度筛选）
     *
     * @param factoryId 工厂ID
     * @param minConfidence 最低置信度
     * @return 满足条件的AI预测计划列表
     * @since 2025-12-28
     */
    @Query("SELECT p FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.sourceType = 'AI_FORECAST' " +
           "AND p.aiConfidence >= :minConfidence " +
           "ORDER BY p.aiConfidence DESC")
    List<ProductionPlan> findAiForecastPlansWithMinConfidence(
            @Param("factoryId") String factoryId,
            @Param("minConfidence") Integer minConfidence);

    /**
     * 统计各来源类型的计划数量
     *
     * @param factoryId 工厂ID
     * @return 来源类型与数量的映射
     * @since 2025-12-28
     */
    @Query("SELECT p.sourceType, COUNT(p) FROM ProductionPlan p " +
           "WHERE p.factoryId = :factoryId " +
           "GROUP BY p.sourceType")
    List<Object[]> countBySourceType(@Param("factoryId") String factoryId);

    /**
     * 统计混批计划数量
     *
     * @param factoryId 工厂ID
     * @return 混批计划数量
     * @since 2025-12-28
     */
    long countByFactoryIdAndIsMixedBatch(String factoryId, Boolean isMixedBatch);

    /**
     * 统计紧急计划数量
     *
     * @param factoryId 工厂ID
     * @param crThreshold CR阈值
     * @return 紧急计划数量
     * @since 2025-12-28
     */
    @Query("SELECT COUNT(p) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.crValue IS NOT NULL AND p.crValue < :crThreshold " +
           "AND p.status NOT IN ('COMPLETED', 'CANCELLED')")
    long countUrgentPlans(
            @Param("factoryId") String factoryId,
            @Param("crThreshold") BigDecimal crThreshold);

    /**
     * 综合筛选查询（支持来源类型、状态、混批标记）
     *
     * @param factoryId 工厂ID
     * @param sourceType 来源类型（可为空）
     * @param status 状态（可为空）
     * @param isMixedBatch 是否混批（可为空）
     * @param pageable 分页参数
     * @return 生产计划分页数据
     * @since 2025-12-28
     */
    @Query("SELECT p FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND (:sourceType IS NULL OR p.sourceType = :sourceType) " +
           "AND (:status IS NULL OR p.status = :status) " +
           "AND (:isMixedBatch IS NULL OR p.isMixedBatch = :isMixedBatch)")
    Page<ProductionPlan> findByFactoryIdWithFilters(
            @Param("factoryId") String factoryId,
            @Param("sourceType") PlanSourceType sourceType,
            @Param("status") ProductionPlanStatus status,
            @Param("isMixedBatch") Boolean isMixedBatch,
            Pageable pageable);

    /**
     * 查找预计完成日期在指定范围内的计划
     *
     * @param factoryId 工厂ID
     * @param startDate 开始日期
     * @param endDate 结束日期
     * @param pageable 分页参数
     * @return 生产计划分页数据
     * @since 2025-12-28
     */
    @Query("SELECT p FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.expectedCompletionDate BETWEEN :startDate AND :endDate " +
           "ORDER BY p.expectedCompletionDate ASC")
    Page<ProductionPlan> findByFactoryIdAndExpectedCompletionDateBetween(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate,
            Pageable pageable);

    /**
     * 查找指定状态和预计完成日期范围内的计划（用于紧急状态监控）
     * 不分页，返回所有符合条件的计划用于实时概率计算和紧急状态判断
     *
     * @param factoryId 工厂ID
     * @param status 计划状态
     * @param startDate 开始日期
     * @param endDate 结束日期
     * @return 符合条件的生产计划列表
     * @since 2025-12-29
     */
    List<ProductionPlan> findByFactoryIdAndStatusAndExpectedCompletionDateBetween(
            String factoryId,
            ProductionPlanStatus status,
            LocalDate startDate,
            LocalDate endDate);

    /**
     * 按状态查「未定日期」(预计完成日为空) 的生产计划。
     *
     * <p>D-S411-03: 上面那条 BETWEEN 对 NULL 恒不命中, 没有交期的待处理计划 (如订单没填交期时
     * 财审自动生成的 PP-AUTO-*) 会被排程候选列表静默丢掉; 排程页用这条把它们单独补上。
     */
    List<ProductionPlan> findByFactoryIdAndStatusAndExpectedCompletionDateIsNull(
            String factoryId,
            ProductionPlanStatus status);

    /**
     * 统计指定时间范围内创建的生产计划数量
     * 用于预测报表的置信度计算
     *
     * @param factoryId 工厂ID
     * @param startDateTime 开始时间
     * @param endDateTime 结束时间
     * @return 创建的计划数量
     */
    @Query("SELECT COUNT(p) FROM ProductionPlan p WHERE p.factoryId = :factoryId " +
           "AND p.createdAt >= :startDateTime AND p.createdAt < :endDateTime")
    long countByFactoryIdAndCreatedAtBetween(
            @Param("factoryId") String factoryId,
            @Param("startDateTime") LocalDateTime startDateTime,
            @Param("endDateTime") LocalDateTime endDateTime);

    // ==================== 强制插单审批查询 ====================

    /**
     * 查找待审批的强制插单计划
     * 替代 findAll() + stream filter，避免全表扫描
     *
     * @param factoryId 工厂ID
     * @param isForceInserted 是否强制插单
     * @param requiresApproval 是否需要审批
     * @param approvalStatus 审批状态
     * @return 待审批的强制插单计划列表
     * @since 2026-01-22
     */
    List<ProductionPlan> findByFactoryIdAndIsForceInsertedAndRequiresApprovalAndApprovalStatus(
            String factoryId,
            Boolean isForceInserted,
            Boolean requiresApproval,
            ProductionPlan.ApprovalStatus approvalStatus);

    /**
     * 备货看板已排产量聚合 — 按产品类型 + 状态集合汇总计划数量。
     *
     * <p>典型调用传入 {@code [PLANNED, PENDING]}，排除 IN_PROGRESS（产出已在 WIP/FG 中计算）、
     * COMPLETED 和 CANCELLED。COALESCE(..., 0) 保证空集返回 0。
     *
     * <p>注意：虽然 {@link ProductionPlan} 类级带有 {@code @Where(clause="deleted_at IS NULL")}，
     * 但 Hibernate 对自定义 {@code @Query} 不自动应用 {@code @Where} 过滤（仅标准派生查询生效）。
     * 因此在 JPQL 中显式加 {@code AND p.deletedAt IS NULL}（与同 repo 其他自定义 @Query 保持一致）。
     *
     * @param factoryId     工厂 ID
     * @param productTypeId 产品类型 ID
     * @param statuses      要纳入的计划状态集合
     * @return 符合条件的计划总量 (≥0)
     */
    @Query("SELECT COALESCE(SUM(p.plannedQuantity), 0) FROM ProductionPlan p " +
           "WHERE p.factoryId = :factoryId AND p.productTypeId = :productTypeId " +
           "AND p.status IN :statuses AND p.deletedAt IS NULL")
    BigDecimal sumPlannedQuantityByProductAndStatuses(
            @Param("factoryId") String factoryId,
            @Param("productTypeId") String productTypeId,
            @Param("statuses") Collection<ProductionPlanStatus> statuses);

    // ==================== SP5 多 SO 合并工单双向检索 ====================

    /**
     * SP5 双向检索 — 销售单 → 生产单 (精确 sourceOrderId).
     *
     * <p>兼容旧数据 (sourceOrderIds 未迁移): 查 sourceOrderId 单列。
     *
     * @param factoryId   工厂 ID
     * @param salesOrderId 销售订单 ID
     * @return 关联的生产计划列表 (含历史单 SO 工单)
     */
    @Query("SELECT p FROM ProductionPlan p " +
           "WHERE p.factoryId = :factoryId " +
           "AND p.sourceOrderId = :salesOrderId " +
           "AND p.deletedAt IS NULL " +
           "ORDER BY p.createdAt DESC")
    List<ProductionPlan> findByFactoryIdAndSourceOrderIdExact(
            @Param("factoryId") String factoryId,
            @Param("salesOrderId") String salesOrderId);

    /** Row-scoped variant used by the production-plan alternate lookup entry point. */
    @Query("SELECT p FROM ProductionPlan p " +
           "WHERE p.factoryId = :factoryId " +
           "AND p.createdBy IN :creatorIds " +
           "AND p.sourceOrderId = :salesOrderId " +
           "AND p.deletedAt IS NULL " +
           "ORDER BY p.createdAt DESC")
    List<ProductionPlan> findByFactoryIdAndCreatedByInAndSourceOrderIdExact(
            @Param("factoryId") String factoryId,
            @Param("creatorIds") Collection<Long> creatorIds,
            @Param("salesOrderId") String salesOrderId);

    /**
     * SP5 双向检索 — 销售单 → 合并生产单 (JSONB @> containment, 依赖 GIN 索引 V20261023_01).
     *
     * <p>此查询用原生 SQL 的 JSONB 包含运算符 {@code @>}; JPQL 不支持 JSONB 运算符,
     * 因此使用 nativeQuery=true。工厂隔离通过 AND factory_id = :factoryId 保证。
     * deleted_at IS NULL 对齐 @Where 过滤 (nativeQuery 不自动应用 @Where)。
     *
     * @param factoryId    工厂 ID
     * @param salesOrderId 销售订单 ID
     * @return 在 source_order_ids 列表中包含该 SO ID 的生产计划 (多 SO 合并场景)
     */
    @Query(value = "SELECT * FROM production_plans " +
                   "WHERE factory_id = :factoryId " +
                   "AND source_order_ids @> CAST(:soIdJson AS jsonb) " +
                   "AND deleted_at IS NULL " +
                   "ORDER BY created_at DESC",
           nativeQuery = true)
    List<ProductionPlan> findByFactoryIdAndSourceOrderIdsContaining(
            @Param("factoryId") String factoryId,
            @Param("soIdJson") String soIdJson);   // caller passes: "[\"<soId>\"]"

    /** Native row-scoped variant; callers must short-circuit an empty creator list. */
    @Query(value = "SELECT * FROM production_plans " +
                   "WHERE factory_id = :factoryId " +
                   "AND created_by IN (:creatorIds) " +
                   "AND source_order_ids @> CAST(:soIdJson AS jsonb) " +
                   "AND deleted_at IS NULL " +
                   "ORDER BY created_at DESC",
           nativeQuery = true)
    List<ProductionPlan> findByFactoryIdAndCreatedByInAndSourceOrderIdsContaining(
            @Param("factoryId") String factoryId,
            @Param("creatorIds") Collection<Long> creatorIds,
            @Param("soIdJson") String soIdJson);   // caller passes: "[\"<soId>\"]"

    /**
     * 🔴🔒 幽灵预扣根修 (BUG-GHOST-PENDING-FEED-DELETED-PLANS, 2026-09-06): 批量取
     * {@code (planId, status)} —— 给 {@code PendingInterimFeedServiceImpl} 判断一条待结投料行
     * 「将来还结不结得掉」。
     *
     * <p><b>只返回「还够得着」的计划</b>: 走 JPQL ⇒ 实体上的
     * {@code @Where(deleted_at IS NULL)} 自动生效, 软删计划天然不在结果里; 硬删计划本来就没有行。
     * ⇒ <b>请求的 id 没在返回里 = 这个计划任何结算路径都够不着了</b> (两种成因在此不可区分,
     * 也不需要区分 —— 行为后果完全相同, 见调用方 javadoc)。
     *
     * <p>⛔ 不要改成 nativeQuery 「顺便把软删的也捞回来」: 那会让本方法的返回集与
     * {@code settleProduction} / {@code interimSettle} 实际能加载到的计划集<b>不一致</b>,
     * 而这两者一致正是本方法唯一的用处。
     *
     * @return 每行 {@code [String planId, ProductionPlanStatus status]}
     */
    @Query("SELECT p.id, p.status FROM ProductionPlan p "
            + "WHERE p.factoryId = :factoryId AND p.id IN :planIds")
    List<Object[]> findPlanStatusesByFactoryIdAndIdIn(
            @Param("factoryId") String factoryId,
            @Param("planIds") Collection<String> planIds);

    /**
     * 调度 Dashboard: 工作流批次所属计划的编号与建议产线 (批次本身不存产线 id)。
     *
     * @return 每行 {@code [String planId, String planNumber, String suggestedProductionLineId]}
     */
    @Query("SELECT p.id, p.planNumber, p.suggestedProductionLineId FROM ProductionPlan p "
            + "WHERE p.factoryId = :factoryId AND p.id IN :planIds")
    List<Object[]> findDashboardPlanRefsByFactoryIdAndIdIn(
            @Param("factoryId") String factoryId,
            @Param("planIds") Collection<String> planIds);

    /**
     * 本厂有没有一份未取消的计划从这个时刻开始 —— 插单时段没有存计划 id,
     * 确认插单时计划的 startTime 取自时段 (与强制插单被拒时找时段的判据同一个)。
     */
    boolean existsByFactoryIdAndStartTimeAndStatusNot(
            String factoryId, LocalDateTime startTime, ProductionPlanStatus status);
}
