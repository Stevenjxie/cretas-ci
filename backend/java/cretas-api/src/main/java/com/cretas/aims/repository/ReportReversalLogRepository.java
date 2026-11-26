package com.cretas.aims.repository;

import com.cretas.aims.entity.ReportReversalLog;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Collection;
import java.util.Optional;

/**
 * 整单撤回审批日志 Repository — SP2。
 *
 * <p>查询历史时按申请 ID 取最新代次，历史修复更新 updatedAt 不改变代次。
 */
@Repository
public interface ReportReversalLogRepository extends JpaRepository<ReportReversalLog, Long> {

    /**
     * Lock the approval row together with its tenant predicate. Approval, rejection and cancellation are
     * mutually exclusive state transitions; the lock must be acquired before reading status so
     * a concurrent second decision observes the committed terminal state.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ReportReversalLog r "
            + "WHERE r.id = :logId AND r.factoryId = :factoryId AND r.deletedAt IS NULL")
    Optional<ReportReversalLog> findByIdAndFactoryIdForUpdate(@Param("logId") Long logId,
                                                               @Param("factoryId") String factoryId);

    /**
     * 按可处理状态查询同厂同批的最新代次。
     */
    Optional<ReportReversalLog> findFirstByFactoryIdAndBatchIdAndReversalScopeAndStatusInAndDeletedAtIsNullOrderByIdDesc(
            String factoryId,
            Long batchId,
            ReportReversalLog.ReversalScope reversalScope,
            Collection<ReportReversalLog.ReversalStatus> statuses);

    /**
     * 列出工厂所有待审批的撤回申请 (主管审批页面)。
     */
    List<ReportReversalLog> findByFactoryIdAndStatusAndDeletedAtIsNullOrderByCreatedAtDesc(
            String factoryId,
            ReportReversalLog.ReversalStatus status);

    /**
     * 列出工厂所有撤回记录 (审计历史页面), 按创建时间倒序。
     */
    List<ReportReversalLog> findByFactoryIdAndDeletedAtIsNullOrderByCreatedAtDesc(String factoryId);

    /**
     * 检查给定批次是否已有 PENDING 状态的撤回申请 (守卫: 禁止并发申请)。
     */
    boolean existsByBatchIdAndStatusAndDeletedAtIsNull(
            Long batchId,
            ReportReversalLog.ReversalStatus status);

    /**
     * 查询给定批次的所有撤回记录 (batch detail 关联展示)。
     */
    @Query("SELECT r FROM ReportReversalLog r WHERE r.batchId = :batchId AND r.deletedAt IS NULL "
            + "ORDER BY r.createdAt DESC")
    List<ReportReversalLog> findByBatchIdAndDeletedAtIsNull(@Param("batchId") Long batchId);
}
