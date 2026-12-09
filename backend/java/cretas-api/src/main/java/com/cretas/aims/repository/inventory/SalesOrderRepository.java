package com.cretas.aims.repository.inventory;

import com.cretas.aims.entity.enums.SalesOrderStatus;
import com.cretas.aims.entity.inventory.SalesOrder;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface SalesOrderRepository extends JpaRepository<SalesOrder, String> {

    Page<SalesOrder> findByFactoryIdOrderByCreatedAtDesc(String factoryId, Pageable pageable);

    /** Task badge (S6-09): orders still needing action = not in a terminal status; a real COUNT, never a page. */
    @Query("SELECT COUNT(o) FROM SalesOrder o WHERE o.factoryId = :factoryId AND o.status NOT IN :terminal")
    long countActionable(@Param("factoryId") String factoryId,
                         @Param("terminal") Collection<SalesOrderStatus> terminal);

    @Query("SELECT COUNT(o) FROM SalesOrder o WHERE o.factoryId = :factoryId AND o.createdBy = :createdBy "
            + "AND o.status NOT IN :terminal")
    long countActionableCreatedBy(@Param("factoryId") String factoryId, @Param("createdBy") Long createdBy,
                                  @Param("terminal") Collection<SalesOrderStatus> terminal);

    @Query("SELECT COUNT(o) FROM SalesOrder o WHERE o.factoryId = :factoryId AND o.createdBy IN :createdByList "
            + "AND o.status NOT IN :terminal")
    long countActionableCreatedByIn(@Param("factoryId") String factoryId,
                                    @Param("createdByList") Collection<Long> createdByList,
                                    @Param("terminal") Collection<SalesOrderStatus> terminal);

    /**
     * Sprint 5 Track G (RBAC DataScope SELF) — 仅查当前用户创建的销售单.
     * Used by {@link com.cretas.aims.service.inventory.SalesService#getSalesOrders} when
     * {@link com.cretas.aims.security.DataScopeContext#current()} scope is SELF.
     */
    Page<SalesOrder> findByFactoryIdAndCreatedByOrderByCreatedAtDesc(
            String factoryId, Long createdBy, Pageable pageable);

    /**
     * Sprint 6 W2-B (RBAC DataScope DEPT_AND_BELOW / SELF_AND_BELOW) — IN list 过滤.
     * Used when DataScopeContext scope resolves to a chain of subordinate userIds.
     */
    Page<SalesOrder> findByFactoryIdAndCreatedByInOrderByCreatedAtDesc(
            String factoryId, Collection<Long> createdByList, Pageable pageable);

    /**
     * Sprint 6 W2-B (RBAC DataScope SELF + keyword combo) — DB-side filter, avoid in-memory.
     * Mirrors {@link #searchByFactoryAndKeyword} + AND so.createdBy = :createdBy.
     */
    @Query("SELECT so FROM SalesOrder so LEFT JOIN Customer c ON c.id = so.customerId " +
            "WHERE so.factoryId = :factoryId AND so.createdBy = :createdBy AND (" +
            "LOWER(so.orderNumber) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(so.salesperson, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(c.name, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(so.remark, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\'" +
            ") ORDER BY so.createdAt DESC")
    Page<SalesOrder> searchByFactoryAndKeywordAndCreatedBy(
            @Param("factoryId") String factoryId,
            @Param("keyword") String keyword,
            @Param("createdBy") Long createdBy,
            Pageable pageable);

    /**
     * Sprint 6 W2-B (RBAC DataScope DEPT_AND_BELOW / SELF_AND_BELOW + keyword combo).
     */
    @Query("SELECT so FROM SalesOrder so LEFT JOIN Customer c ON c.id = so.customerId " +
            "WHERE so.factoryId = :factoryId AND so.createdBy IN :createdByList AND (" +
            "LOWER(so.orderNumber) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(so.salesperson, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(c.name, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(so.remark, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\'" +
            ") ORDER BY so.createdAt DESC")
    Page<SalesOrder> searchByFactoryAndKeywordAndCreatedByIn(
            @Param("factoryId") String factoryId,
            @Param("keyword") String keyword,
            @Param("createdByList") Collection<Long> createdByList,
            Pageable pageable);

    Page<SalesOrder> findByFactoryIdAndStatusOrderByCreatedAtDesc(String factoryId, SalesOrderStatus status, Pageable pageable);

    /**
     * R23 audit I6: JPQL push-down replacement for ProductionPlanController.findAll().stream().filter(...)
     * which loaded ALL factories' SOs into JVM heap before filtering — full table scan + multi-tenant
     * data leak risk. Now WHERE-clause filtered at DB level.
     */
    List<SalesOrder> findByFactoryIdAndStatusInOrderByCreatedAtDesc(
            String factoryId, Collection<SalesOrderStatus> statuses, Pageable pageable);

    Page<SalesOrder> findByFactoryIdAndCreatedByInAndStatusInOrderByCreatedAtDesc(
            String factoryId, Collection<Long> createdByList,
            Collection<SalesOrderStatus> statuses, Pageable pageable);

    Optional<SalesOrder> findByFactoryIdAndOrderNumber(String factoryId, String orderNumber);

    List<SalesOrder> findByFactoryIdAndCustomerId(String factoryId, String customerId);

    /** Sprint 4 W1 S-CUSTOMER-TAB-1 (tab 7): paginated by customer, newest first. */
    Page<SalesOrder> findByFactoryIdAndCustomerIdOrderByCreatedAtDesc(
            String factoryId, String customerId, Pageable pageable);

    Page<SalesOrder> findByFactoryIdAndCustomerIdAndCreatedByInOrderByCreatedAtDesc(
            String factoryId, String customerId, Collection<Long> createdByList, Pageable pageable);

    @Query("SELECT so FROM SalesOrder so WHERE so.factoryId = :factoryId " +
            "AND so.orderDate BETWEEN :startDate AND :endDate ORDER BY so.orderDate DESC")
    List<SalesOrder> findByFactoryIdAndDateRange(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    Page<SalesOrder> findByFactoryIdInOrderByCreatedAtDesc(List<String> factoryIds, Pageable pageable);

    /**
     * 销售订单列表的条件筛选 (状态 / 订单日期 / DataScope), 全部在分页之前由数据库过滤 (S6 验收 2026-11-03:
     * 「查询上个月的销售订单」返回全部 538 条; 状态那条路径还绕过了 DataScope)。
     *
     * <p>每个条件可选 (null = 不限)。⛔ 不用 {@code CAST(:x AS string) IS NULL}: null 的 LocalDate / 枚举
     * 在 PostgreSQL 上绑不出类型 (#1357 实测「Unknown Types value.」), 所以拆成布尔标志 + 永远非空的值。
     *
     * @param createdByList DataScope 可见的创建人; null = 不限 (ALL)
     */
    default Page<SalesOrder> searchFiltered(String factoryId, Collection<Long> createdByList, SalesOrderStatus status,
                                            LocalDate orderDateFrom, LocalDate orderDateTo, Pageable pageable) {
        return searchFilteredBound(factoryId,
                createdByList != null, createdByList != null && !createdByList.isEmpty() ? createdByList : List.of(-1L),
                status != null, status != null ? status : SalesOrderStatus.DRAFT,
                orderDateFrom != null, orderDateFrom != null ? orderDateFrom : LocalDate.of(1970, 1, 1),
                orderDateTo != null, orderDateTo != null ? orderDateTo : LocalDate.of(9999, 12, 31),
                pageable);
    }

    /**
     * 列表页「关键词 + 状态 + 订单日期 + DataScope」服务端搜索 (原型统一 DECISIONS 十九: 以前只在前端对当前页做 includes,
     * 翻页后的数据搜不到)。关键词匹配 订单号 / 客户名 / 销售员 / 备注, 与 searchByFactoryAndKeyword 同口径;
     * {@code keyword} 必须已转义 LIKE 通配符 (% _ \), 空串 = 不按关键词过滤。条件全部在分页之前由数据库过滤,
     * 总数随过滤变化, 永远带 factory_id。
     */
    default Page<SalesOrder> searchListPage(String factoryId, Collection<Long> createdByList, SalesOrderStatus status,
                                            String escapedKeyword, LocalDate orderDateFrom, LocalDate orderDateTo,
                                            Pageable pageable) {
        boolean byKeyword = escapedKeyword != null && !escapedKeyword.isBlank();
        return searchListPageBound(factoryId,
                createdByList != null, createdByList != null && !createdByList.isEmpty() ? createdByList : List.of(-1L),
                status != null, status != null ? status : SalesOrderStatus.DRAFT,
                byKeyword, byKeyword ? escapedKeyword : "",
                orderDateFrom != null, orderDateFrom != null ? orderDateFrom : LocalDate.of(1970, 1, 1),
                orderDateTo != null, orderDateTo != null ? orderDateTo : LocalDate.of(9999, 12, 31),
                pageable);
    }

    @Query("SELECT so FROM SalesOrder so LEFT JOIN Customer c ON c.id = so.customerId " +
            "WHERE so.factoryId = :factoryId " +
            "AND (:scoped = false OR so.createdBy IN :createdByList) " +
            "AND (:byStatus = false OR so.status = :status) " +
            "AND (:byKeyword = false OR (" +
            "LOWER(so.orderNumber) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(so.salesperson, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(c.name, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(so.remark, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\')) " +
            "AND (:byFrom = false OR so.orderDate >= :orderDateFrom) " +
            "AND (:byTo = false OR so.orderDate <= :orderDateTo) " +
            "ORDER BY so.createdAt DESC")
    Page<SalesOrder> searchListPageBound(@Param("factoryId") String factoryId,
                                         @Param("scoped") boolean scoped,
                                         @Param("createdByList") Collection<Long> createdByList,
                                         @Param("byStatus") boolean byStatus,
                                         @Param("status") SalesOrderStatus status,
                                         @Param("byKeyword") boolean byKeyword,
                                         @Param("keyword") String keyword,
                                         @Param("byFrom") boolean byFrom,
                                         @Param("orderDateFrom") LocalDate orderDateFrom,
                                         @Param("byTo") boolean byTo,
                                         @Param("orderDateTo") LocalDate orderDateTo,
                                         Pageable pageable);

    /** 只由 {@link #searchFiltered} 调用: 值参数都非空, 是否生效看布尔标志。 */
    @Query("SELECT so FROM SalesOrder so WHERE so.factoryId = :factoryId " +
            "AND (:scoped = false OR so.createdBy IN :createdByList) " +
            "AND (:byStatus = false OR so.status = :status) " +
            "AND (:byFrom = false OR so.orderDate >= :orderDateFrom) " +
            "AND (:byTo = false OR so.orderDate <= :orderDateTo) " +
            "ORDER BY so.createdAt DESC")
    Page<SalesOrder> searchFilteredBound(@Param("factoryId") String factoryId,
                                         @Param("scoped") boolean scoped,
                                         @Param("createdByList") Collection<Long> createdByList,
                                         @Param("byStatus") boolean byStatus,
                                         @Param("status") SalesOrderStatus status,
                                         @Param("byFrom") boolean byFrom,
                                         @Param("orderDateFrom") LocalDate orderDateFrom,
                                         @Param("byTo") boolean byTo,
                                         @Param("orderDateTo") LocalDate orderDateTo,
                                         Pageable pageable);

    @Query("SELECT COUNT(so) FROM SalesOrder so WHERE so.factoryId = :factoryId AND so.orderDate = :date")
    long countByFactoryIdAndDate(@Param("factoryId") String factoryId, @Param("date") LocalDate date);

    /**
     * 计算指定下单日期范围内的平均交付周期(天) = 实际交付日 - 下单日.
     * 仅统计 DELIVERED 的交付记录. 无符合记录返 null.
     * native query: PostgreSQL date - date = integer 天数.
     */
    @Query(value = "SELECT AVG(dr.delivery_date - so.order_date) " +
            "FROM sales_orders so JOIN sales_delivery_records dr ON dr.sales_order_id = so.id " +
            "WHERE so.factory_id = :factoryId AND dr.status = 'DELIVERED' " +
            "AND dr.delivery_date >= so.order_date " +
            "AND so.order_date BETWEEN :startDate AND :endDate", nativeQuery = true)
    Double calculateAvgLeadTimeDays(@Param("factoryId") String factoryId,
                                    @Param("startDate") LocalDate startDate,
                                    @Param("endDate") LocalDate endDate);

    /**
     * Find max orderNumber by prefix (e.g. 'SO-20260411-') so order number generation
     * is based on actual DB state, not by business orderDate which may be past/future.
     * Mirrors PurchaseOrderRepository pattern to avoid duplicate-key collisions.
     */
    @Query(value = "SELECT MAX(order_number) FROM sales_orders " +
            "WHERE factory_id = :factoryId AND order_number LIKE :prefix", nativeQuery = true)
    String findMaxOrderNumberByPrefix(@Param("factoryId") String factoryId, @Param("prefix") String prefix);

    /**
     * Bug G fix: keyword search (qa-prompt v2.3 Rule 12.1).
     * Searches orderNumber + salesperson + remark (display fields visible in list).
     * customerName is @Formula and not directly queryable, so we JOIN customer entity.
     * Audit H1: ESCAPE '\' so user-typed % and _ are literal (service layer pre-escapes).
     */
    @Query("SELECT so FROM SalesOrder so LEFT JOIN Customer c ON c.id = so.customerId " +
            "WHERE so.factoryId = :factoryId AND (" +
            "LOWER(so.orderNumber) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(so.salesperson, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(c.name, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(so.remark, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\'" +
            ") ORDER BY so.createdAt DESC")
    Page<SalesOrder> searchByFactoryAndKeyword(@Param("factoryId") String factoryId, @Param("keyword") String keyword, Pageable pageable);

    /**
     * Sprint 4 W2 S-REMIND-1 — Reminder scanner 用. 查找未结清且 requiredDeliveryDate
     * 在 [today - 365d, today + thresholdDays] 区间的订单. 用 paidAmount &lt; totalAmount
     * (NULL paidAmount 视为 0) 判定未结清, 排除草稿 / 已取消状态.
     */
    @Query("SELECT so FROM SalesOrder so WHERE so.factoryId = :factoryId " +
            "AND so.status NOT IN (com.cretas.aims.entity.enums.SalesOrderStatus.DRAFT, " +
            "                       com.cretas.aims.entity.enums.SalesOrderStatus.CANCELLED) " +
            "AND so.requiredDeliveryDate IS NOT NULL " +
            "AND so.requiredDeliveryDate BETWEEN :startDate AND :endDate " +
            "AND so.totalAmount IS NOT NULL " +
            "AND COALESCE(so.paidAmount, 0) < so.totalAmount " +
            "AND so.salespersonId IS NOT NULL")
    List<SalesOrder> findUnpaidForReminderScan(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    /** Scanner: 列出所有工厂 (distinct), 供 per-factory 扫描. */
    @Query("SELECT DISTINCT so.factoryId FROM SalesOrder so WHERE so.status NOT IN " +
            "(com.cretas.aims.entity.enums.SalesOrderStatus.DRAFT, " +
            " com.cretas.aims.entity.enums.SalesOrderStatus.CANCELLED)")
    List<String> findDistinctFactoryIds();

    /**
     * 收款登记双击去重 TOCTOU 收窄 (headed audit 2026-07-03): 60s 时间窗
     * check-then-insert (见 {@link com.cretas.aims.repository.PaymentRecordRepository
     * #findRecentDuplicatePayments}) 在两个并发请求同毫秒抵达时各自都读不到对方未提交的
     * PENDING 行 → 双双通过检查 → 2 条重复收款记录 (network-proven: rapid double-click
     * 两个 POST 都返 200)。取该销售单的 PESSIMISTIC_WRITE 行锁, 让第二个并发请求阻塞至
     * 第一个事务提交, 再重新可见第一个已插入的 PENDING 收款行, 60s 窗口 dedup 查询才能
     * 真正拦下第二笔。镜像 {@link com.cretas.aims.service.yield.impl.InterimSettleReversalServiceImpl
     * #reverseInterimSettle} 的悲观锁串行化范式。
     *
     * <p>只锁本销售单这一行, 不影响其它订单的并发收款 — 锁粒度按业务 key 收窄, 不是全表锁。
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT so FROM SalesOrder so WHERE so.id = :id AND so.factoryId = :factoryId")
    Optional<SalesOrder> findByIdAndFactoryIdForUpdate(
            @Param("id") String id, @Param("factoryId") String factoryId);

    /**
     * 锁住这一行并返回它<b>已提交的最新</b>状态 (手工建计划 / 合并计划读销售单状态用)。
     * 原生 SQL: 不经持久化上下文, 同一事务早先读过的旧对象不会挡住最新状态; 行锁与取消、建发货单、
     * 收款用的是同一把 ({@link #findByIdAndFactoryIdForUpdate}), 取消先提交的话这里读到 CANCELLED。
     * 软删的订单读不到 (与实体上的 {@code @Where(deleted_at IS NULL)} 一致): 原生 SQL 不带实体过滤, 要自己写。
     */
    @Query(value = "SELECT status FROM sales_orders WHERE id = :id AND factory_id = :factoryId "
            + "AND deleted_at IS NULL FOR UPDATE", nativeQuery = true)
    Optional<String> lockStatusForUpdate(@Param("id") String id, @Param("factoryId") String factoryId);

    Optional<SalesOrder> findByIdAndFactoryId(String id, String factoryId);

    List<SalesOrder> findByFactoryIdAndIdIn(String factoryId, java.util.Collection<String> ids);

    /** Only explicitly marked completions are candidates; historical nulls are never scanned. */
    @Query("SELECT so FROM SalesOrder so WHERE so.status = " +
            "com.cretas.aims.entity.enums.SalesOrderStatus.COMPLETED " +
            "AND so.invoiceTodoStatus IN ('PENDING', 'FAILED', 'PROCESSING') " +
            "AND COALESCE(so.invoiceTodoAttempts, 0) < :maxAttempts " +
            "AND ((so.invoiceTodoStatus IN ('PENDING', 'FAILED') " +
            "AND (so.invoiceTodoNextAttemptAt IS NULL OR so.invoiceTodoNextAttemptAt <= :now)) " +
            "OR (so.invoiceTodoStatus = 'PROCESSING' AND so.invoiceTodoNextAttemptAt <= :now)) " +
            "ORDER BY so.invoiceTodoNextAttemptAt ASC, so.updatedAt ASC")
    List<SalesOrder> findInvoiceTodoCandidates(@Param("now") LocalDateTime now,
                                                @Param("maxAttempts") int maxAttempts,
                                                Pageable pageable);

    /**
     * Close an expired lease that has already consumed the retry budget.  This
     * update intentionally runs before candidate claiming: an exhausted crash
     * lease must become a visible terminal failure and must never call the
     * invoice service again.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE SalesOrder so SET so.invoiceTodoStatus = 'FAILED', " +
            "so.invoiceTodoNextAttemptAt = NULL, " +
            "so.invoiceTodoLastError = :error " +
            "WHERE so.status = com.cretas.aims.entity.enums.SalesOrderStatus.COMPLETED " +
            "AND so.invoiceTodoStatus = 'PROCESSING' " +
            "AND so.invoiceTodoNextAttemptAt IS NOT NULL " +
            "AND so.invoiceTodoNextAttemptAt <= :now " +
            "AND COALESCE(so.invoiceTodoAttempts, 0) >= :maxAttempts")
    int markExpiredInvoiceTodosFailed(@Param("now") LocalDateTime now,
                                      @Param("maxAttempts") int maxAttempts,
                                      @Param("error") String error);

    /** Claim one todo with a short lease, so a crashed process is retried after restart. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE SalesOrder so SET so.invoiceTodoStatus = 'PROCESSING', " +
            "so.invoiceTodoAttempts = COALESCE(so.invoiceTodoAttempts, 0) + 1, " +
            "so.invoiceTodoNextAttemptAt = :leaseUntil " +
            "WHERE so.id = :id AND so.factoryId = :factoryId " +
            "AND so.status = com.cretas.aims.entity.enums.SalesOrderStatus.COMPLETED " +
            "AND COALESCE(so.invoiceTodoAttempts, 0) < :maxAttempts " +
            "AND ((so.invoiceTodoStatus IN ('PENDING', 'FAILED') " +
            "AND (so.invoiceTodoNextAttemptAt IS NULL OR so.invoiceTodoNextAttemptAt <= :now)) " +
            "OR (so.invoiceTodoStatus = 'PROCESSING' AND so.invoiceTodoNextAttemptAt <= :now))")
    int claimInvoiceTodo(@Param("id") String id, @Param("factoryId") String factoryId,
                         @Param("now") LocalDateTime now, @Param("leaseUntil") LocalDateTime leaseUntil,
                         @Param("maxAttempts") int maxAttempts);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE SalesOrder so SET so.invoiceTodoStatus = 'DONE', " +
            "so.invoiceTodoNextAttemptAt = NULL, so.invoiceTodoLastError = NULL " +
            "WHERE so.id = :id AND so.factoryId = :factoryId AND so.invoiceTodoStatus = 'PROCESSING'")
    int markInvoiceTodoDone(@Param("id") String id, @Param("factoryId") String factoryId);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE SalesOrder so SET so.invoiceTodoStatus = " +
            "CASE WHEN COALESCE(so.invoiceTodoAttempts, 0) >= :maxAttempts THEN 'FAILED' ELSE 'PENDING' END, " +
            "so.invoiceTodoNextAttemptAt = :nextAttemptAt, so.invoiceTodoLastError = :error " +
            "WHERE so.id = :id AND so.factoryId = :factoryId AND so.invoiceTodoStatus = 'PROCESSING'")
    int markInvoiceTodoFailure(@Param("id") String id, @Param("factoryId") String factoryId,
                               @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                               @Param("error") String error, @Param("maxAttempts") int maxAttempts);

    /** Read the post-claim attempt number for an observable bounded-retry decision. */
    @Query("SELECT COALESCE(so.invoiceTodoAttempts, 0) FROM SalesOrder so " +
            "WHERE so.id = :id AND so.factoryId = :factoryId")
    Optional<Integer> findInvoiceTodoAttempts(@Param("id") String id, @Param("factoryId") String factoryId);

    /** Explicit finance-admin recovery after a durable todo reaches FAILED. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE SalesOrder so SET so.invoiceTodoStatus = 'PENDING', " +
            "so.invoiceTodoAttempts = 0, so.invoiceTodoNextAttemptAt = NULL, " +
            "so.invoiceTodoLastError = NULL " +
            "WHERE so.id = :id AND so.factoryId = :factoryId AND so.invoiceTodoStatus = 'FAILED'")
    int retryFailedInvoiceTodo(@Param("id") String id, @Param("factoryId") String factoryId);

    /** Finance-visible dead letters that exhausted the bounded automatic-invoice retry policy. */
    List<SalesOrder> findByFactoryIdAndInvoiceTodoStatusAndInvoiceTodoAttemptsGreaterThanEqualOrderByUpdatedAtDesc(
            String factoryId, String invoiceTodoStatus, Integer invoiceTodoAttempts,
            Pageable pageable);

    @Query(value = "SELECT so FROM SalesOrder so WHERE so.factoryId = :factoryId "
            + "AND so.createdBy IN :owners "
            + "AND so.status = com.cretas.aims.entity.enums.SalesOrderStatus.COMPLETED "
            + "AND so.invoiceTodoStatus = 'FAILED' "
            + "AND COALESCE(so.invoiceTodoAttempts, 0) >= :maxAttempts "
            + "ORDER BY so.updatedAt DESC",
            countQuery = "SELECT COUNT(so) FROM SalesOrder so WHERE so.factoryId = :factoryId "
            + "AND so.createdBy IN :owners "
            + "AND so.status = com.cretas.aims.entity.enums.SalesOrderStatus.COMPLETED "
            + "AND so.invoiceTodoStatus = 'FAILED' "
            + "AND COALESCE(so.invoiceTodoAttempts, 0) >= :maxAttempts")
    Page<SalesOrder> findFailedInvoiceTodosInScope(@Param("factoryId") String factoryId,
                                                    @Param("owners") Collection<Long> owners,
                                                    @Param("maxAttempts") int maxAttempts,
                                                    Pageable pageable);
}
