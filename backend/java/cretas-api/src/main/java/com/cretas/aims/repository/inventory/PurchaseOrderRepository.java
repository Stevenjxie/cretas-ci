package com.cretas.aims.repository.inventory;

import com.cretas.aims.entity.enums.PurchaseInvoiceStatus;
import com.cretas.aims.entity.enums.PaymentRequestStatus;
import com.cretas.aims.entity.enums.PurchaseOrderStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import jakarta.persistence.LockModeType;

@Repository
public interface PurchaseOrderRepository extends JpaRepository<PurchaseOrder, String> {

    Page<PurchaseOrder> findByFactoryIdOrderByCreatedAtDesc(String factoryId, Pageable pageable);

    /**
     * 采购订单列表「关键词 + 状态 + 订单日期 + 创建人范围」服务端搜索 (原型统一 DECISIONS 十九: 以前只在前端对当前页
     * 做 includes)。关键词匹配 订单号 / 供应商名; {@code escapedKeyword} 必须已转义 LIKE 通配符, 空串 = 不过滤。
     * 全部在分页之前由数据库过滤, 总数随过滤变化, 永远带 factory_id。
     * ⛔ 不用 {@code CAST(:x AS string) IS NULL} (null 的 LocalDate/枚举在 PG 上绑不出类型), 用布尔标志 + 永远非空的值。
     */
    default Page<PurchaseOrder> searchListPage(String factoryId, java.util.Collection<Long> createdByList,
                                               PurchaseOrderStatus status, String escapedKeyword,
                                               LocalDate orderDateFrom, LocalDate orderDateTo, Pageable pageable) {
        Sort sort = Sort.by(Sort.Direction.DESC, "createdAt").and(pageable.getSort());
        Pageable ordered = pageable.isPaged() ? PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), sort)
                : Pageable.unpaged(sort);
        return searchListPage(factoryId, createdByList, status, escapedKeyword, orderDateFrom, orderDateTo,
                false, ordered);
    }

    default Page<PurchaseOrder> searchListPage(String factoryId, java.util.Collection<Long> createdByList,
                                              PurchaseOrderStatus status, String escapedKeyword,
                                              LocalDate orderDateFrom, LocalDate orderDateTo,
                                              boolean excludePendingFinanceReview, Pageable pageable) {
        boolean byKeyword = escapedKeyword != null && !escapedKeyword.isBlank();
        return searchListPageBound(factoryId,
                createdByList != null, createdByList != null && !createdByList.isEmpty() ? createdByList : List.of(-1L),
                status != null, status != null ? status : PurchaseOrderStatus.DRAFT,
                excludePendingFinanceReview, PurchaseOrderStatus.PENDING_FINANCE_REVIEW,
                byKeyword, byKeyword ? escapedKeyword : "",
                orderDateFrom != null, orderDateFrom != null ? orderDateFrom : LocalDate.of(1970, 1, 1),
                orderDateTo != null, orderDateTo != null ? orderDateTo : LocalDate.of(9999, 12, 31),
                pageable);
    }

    @Query("SELECT po FROM PurchaseOrder po LEFT JOIN Supplier s ON s.id = po.supplierId " +
            "WHERE po.factoryId = :factoryId " +
            "AND (:scoped = false OR po.createdBy IN :createdByList) " +
            "AND (:byStatus = false OR po.status = :status) " +
            "AND (:excludeStatus = false OR po.status <> :excludedStatus) " +
            "AND (:byKeyword = false OR (" +
            "LOWER(po.orderNumber) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\' OR " +
            "LOWER(COALESCE(s.name, '')) LIKE LOWER(CONCAT('%', :keyword, '%')) ESCAPE '\\')) " +
            "AND (:byFrom = false OR po.orderDate >= :orderDateFrom) " +
            "AND (:byTo = false OR po.orderDate <= :orderDateTo)")
    Page<PurchaseOrder> searchListPageBound(@Param("factoryId") String factoryId,
                                            @Param("scoped") boolean scoped,
                                            @Param("createdByList") java.util.Collection<Long> createdByList,
                                            @Param("byStatus") boolean byStatus,
                                            @Param("status") PurchaseOrderStatus status,
                                            @Param("excludeStatus") boolean excludeStatus,
                                            @Param("excludedStatus") PurchaseOrderStatus excludedStatus,
                                            @Param("byKeyword") boolean byKeyword,
                                            @Param("keyword") String keyword,
                                            @Param("byFrom") boolean byFrom,
                                            @Param("orderDateFrom") LocalDate orderDateFrom,
                                            @Param("byTo") boolean byTo,
                                            @Param("orderDateTo") LocalDate orderDateTo,
                                            Pageable pageable);

    /**
     * 某工厂某天已经存在多少张自动采购建议单 —— 用来接着编号, ⛔ 不要每次从 1 开始。
     *
     * <p>🔴 2026-08-28: 编号原来是「本次调用内的下标」, 每次调用都从 1 开始,
     * 而 {@code uk_po_factory_order UNIQUE (factory_id, order_number)} 是真实存在的约束。
     * ⇒ <b>同一天第二张有缺料的生产计划, 生成建议时必然撞唯一键。</b>
     *
     * <p>🔴 <b>必须用 nativeQuery</b>: {@code PurchaseOrder} 带
     * {@code @Where(deleted_at IS NULL)}, 而唯一索引
     * {@code uk_po_factory_order UNIQUE (factory_id, order_number)} <b>不是部分索引</b> ——
     * 软删掉的行仍然占着那个编号。走 JPQL 会漏数软删行, 于是下一次重新用 -1,
     * 直接撞上一个"看不见但还在"的行。⛔ 不要改回 JPQL。
     *
     * <p>⚠️ 这一条是清理测试数据时才发现的: 我本来准备软删自己建的
     * PO-AUTO-20260828-1/2/3, 那正好会触发它。
     *
     * <p>⚠️ 这个坑此前一直被另一个坑挡着: supplier_id 写死占位值 "PENDING" 会先撞
     * {@code fk_po_supplier}, 所以这张表里 {@code PO-AUTO%} 一行都没有(prod 实测 0 行),
     * 撞号自然也从没发生过。修好 supplier 之后它才变得<b>可达</b> —— 一个缺陷被另一个缺陷遮住了。
     */
    @Query(value = "SELECT COUNT(*) FROM purchase_orders WHERE factory_id = :factoryId "
            + "AND order_number LIKE ('PO-AUTO-' || CAST(:dateStr AS VARCHAR) || '-%')",
            nativeQuery = true)
    long countAutoSuggestionsOn(@Param("factoryId") String factoryId,
                                @Param("dateStr") String dateStr);

    /**
     * 某原料最近几次真实采购的供应商 (新的在前): 自动采购草稿预填供应商的第二来源 (2026-11-11)。
     * 排除草稿 (还没采购)、已取消、财务驳回 (都不算一次采购), 只取有供应商的单。
     */
    @Query("SELECT po.supplierId FROM PurchaseOrder po, PurchaseOrderItem i "
            + "WHERE i.purchaseOrderId = po.id AND po.factoryId = :factoryId "
            + "AND i.materialTypeId = :materialTypeId AND i.deletedAt IS NULL "
            + "AND po.supplierId IS NOT NULL AND po.status NOT IN :excludedStatuses "
            + "ORDER BY po.orderDate DESC, po.createdAt DESC, po.id DESC")
    List<String> findRecentSupplierIdsForMaterial(@Param("factoryId") String factoryId,
                                                  @Param("materialTypeId") String materialTypeId,
                                                  @Param("excludedStatuses") java.util.Collection<PurchaseOrderStatus> excludedStatuses,
                                                  Pageable pageable);

    /**
     * Sprint 6 W2-B (RBAC DataScope SELF) — 仅查当前用户创建的采购单.
     * Used by {@link com.cretas.aims.service.inventory.PurchaseService#getPurchaseOrders} when
     * {@link com.cretas.aims.security.DataScopeContext#current()} scope is SELF.
     */
    Page<PurchaseOrder> findByFactoryIdAndCreatedByOrderByCreatedAtDesc(
            String factoryId, Long createdBy, Pageable pageable);

    /**
     * Sprint 6 W2-B (RBAC DataScope DEPT_AND_BELOW / SELF_AND_BELOW) — IN list 过滤.
     */
    Page<PurchaseOrder> findByFactoryIdAndCreatedByInOrderByCreatedAtDesc(
            String factoryId, List<Long> createdByList, Pageable pageable);

    Page<PurchaseOrder> findByFactoryIdAndStatusOrderByCreatedAtDesc(String factoryId, PurchaseOrderStatus status, Pageable pageable);

    Page<PurchaseOrder> findByFactoryIdAndStatusAndCreatedByInOrderByCreatedAtDesc(
            String factoryId, PurchaseOrderStatus status, List<Long> createdByList, Pageable pageable);

    /**
     * 销售下单「发得出货吗」的<b>在途采购</b>一档 —— 按租户 + 一组状态取采购单.
     *
     * <p>调用方 {@code SalesOrderStockAvailabilityService} 只用它做<b>只读明示</b>,
     * 状态清单见该类的 {@code INBOUND_PURCHASE_STATUSES}(已批准/待财审/财审通过/部分到货)。
     * 派生查询, 无 JPQL 字面量。
     */
    List<PurchaseOrder> findByFactoryIdAndStatusIn(
            String factoryId, java.util.Collection<PurchaseOrderStatus> statuses);

    /** W-12 fix: SO detail "关联采购" tab filter. */
    Page<PurchaseOrder> findByFactoryIdAndSalesOrderId(String factoryId, String salesOrderId, Pageable pageable);

    Optional<PurchaseOrder> findByFactoryIdAndOrderNumber(String factoryId, String orderNumber);

    /**
     * 按 ID + factoryId 查 PO（租户隔离安全查法）.
     *
     * <p>防止跨工厂 ID 猜测：先查 ID，再断言 factoryId 匹配。
     * 等价于 {@code findById} + {@code !factoryId.equals(po.getFactoryId())} 检查，
     * 但以单个 SQL 完成，消除 audit 扫描的 "findById without factoryId guard" 误报。
     */
    Optional<PurchaseOrder> findByIdAndFactoryId(String id, String factoryId);

    Optional<PurchaseOrder> findByIdAndFactoryIdAndCreatedByIn(String id, String factoryId, List<Long> creators);

    Optional<PurchaseOrder> findByFactoryIdAndOrderNumberAndCreatedByIn(String factoryId, String orderNumber, List<Long> creators);

    /**
     * OA submit boundary lock.  The purchase order and its workflow instance must be
     * created as one atomic transition; two browser tabs must not both observe DRAFT.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT po FROM PurchaseOrder po WHERE po.id = :id AND po.factoryId = :factoryId")
    Optional<PurchaseOrder> findByIdAndFactoryIdForUpdate(
            @Param("id") String id,
            @Param("factoryId") String factoryId);

    List<PurchaseOrder> findByFactoryIdAndSupplierId(String factoryId, String supplierId);

    /**
     * 防呆 R4 (幂等防双击): 60s 窗口内同 工厂/供应商/创建人 的 DRAFT 采购单 → 视为重复点击。
     * 键收窄到 createdBy: 误拦面 = 同一买手 60s 内对同供应商重复建单 (几乎必是双击),
     * 不同买手/超 60s 的合法重复下单不受影响 (reviewer ISSUE-2 经验)。
     */
    @Query("SELECT po FROM PurchaseOrder po WHERE po.factoryId = ?1 AND po.supplierId = ?2 "
            + "AND po.createdBy = ?3 AND po.status = com.cretas.aims.entity.enums.PurchaseOrderStatus.DRAFT "
            + "AND po.deletedAt IS NULL AND po.createdAt >= ?4 ORDER BY po.createdAt DESC")
    List<PurchaseOrder> findRecentDuplicateOrders(String factoryId, String supplierId,
            Long createdBy, java.time.LocalDateTime cutoff);

    @Query("SELECT po FROM PurchaseOrder po WHERE po.factoryId = :factoryId " +
            "AND po.orderDate BETWEEN :startDate AND :endDate ORDER BY po.orderDate DESC")
    List<PurchaseOrder> findByFactoryIdAndDateRange(
            @Param("factoryId") String factoryId,
            @Param("startDate") LocalDate startDate,
            @Param("endDate") LocalDate endDate);

    /** 多组织聚合查询（总部视图） */
    Page<PurchaseOrder> findByFactoryIdInOrderByCreatedAtDesc(List<String> factoryIds, Pageable pageable);

    /** 生成订单号：统计当天该工厂的采购单数量 */
    @Query("SELECT COUNT(po) FROM PurchaseOrder po WHERE po.factoryId = :factoryId AND po.orderDate = :date")
    long countByFactoryIdAndDate(@Param("factoryId") String factoryId, @Param("date") LocalDate date);

    /** 生成订单号：查找当天最大订单号（避免并发冲突） */
    @Query("SELECT MAX(po.orderNumber) FROM PurchaseOrder po WHERE po.factoryId = :factoryId AND po.orderNumber LIKE :prefix")
    Optional<String> findMaxOrderNumberByPrefix(@Param("factoryId") String factoryId, @Param("prefix") String prefix);
    @Query("SELECT DISTINCT po.factoryId FROM PurchaseOrder po WHERE po.deletedAt IS NULL")
    List<String> findDistinctFactoryIds();

    @Query("""
            SELECT po
              FROM PurchaseOrder po
             WHERE po.factoryId = :factoryId
               AND (
                    po.status IN :statuses
                    OR EXISTS (
                        SELECT pr.id
                          FROM PaymentRequest pr
                         WHERE pr.purchaseOrderId = po.id
                           AND pr.status = :paidStatus
                           AND pr.deletedAt IS NULL
                    )
               )
               AND (po.invoiceStatus IS NULL OR po.invoiceStatus = :invoiceStatus)
               AND po.deletedAt IS NULL
               AND NOT EXISTS (
                    SELECT pi.id
                      FROM PurchaseInvoice pi
                     WHERE pi.purchaseOrderId = po.id
                       AND pi.deletedAt IS NULL
               )
             ORDER BY po.orderDate ASC
            """)
    List<PurchaseOrder> findInvoiceChaseCandidates(
            @Param("factoryId") String factoryId,
            @Param("statuses") List<PurchaseOrderStatus> statuses,
            @Param("paidStatus") PaymentRequestStatus paidStatus,
            @Param("invoiceStatus") PurchaseInvoiceStatus invoiceStatus);

    default List<PurchaseOrder> findInvoiceChaseCandidates(String factoryId) {
        return findInvoiceChaseCandidates(
                factoryId,
                List.of(PurchaseOrderStatus.COMPLETED, PurchaseOrderStatus.CLOSED),
                PaymentRequestStatus.PAID,
                PurchaseInvoiceStatus.NOT_RECEIVED);
    }
}
