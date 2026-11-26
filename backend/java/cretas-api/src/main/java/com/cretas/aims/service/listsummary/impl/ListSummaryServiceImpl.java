package com.cretas.aims.service.listsummary.impl;

import com.cretas.aims.dto.listsummary.ListSummaryRequest;
import com.cretas.aims.dto.listsummary.ListSummaryResponse;
import com.cretas.aims.dto.listsummary.ListSummaryResponse.SummaryStat;
import com.cretas.aims.entity.enums.ProductionPlanStatus;
import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.i18n.SupportedLocale;
import com.cretas.aims.annotation.DataScope;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.BusinessRowScope;
import com.cretas.aims.utils.SecurityUtils;
import com.cretas.aims.service.MaterialBatchService;
import com.cretas.aims.service.listsummary.ListSummaryService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.security.access.AccessDeniedException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sprint 2 Track I — U-FOOTER-1.
 * Native SQL aggregation per entity type. Keeps logic in one file vs spreading
 * @Query annotations across 5 repos. Tenant-scoped via factoryId in WHERE clause
 * (smartbi_user has no BYPASSRLS; this entity manager is the main cretas pool
 * which is also tenant-scoped via the JWT middleware GUC).
 *
 * Optimization later: if any entity becomes hot (>1000 rows/page), promote its
 * aggregation to a dedicated repo @Query with optimized index hints.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ListSummaryServiceImpl implements ListSummaryService {

    @PersistenceContext
    private EntityManager em;

    // KPI-vs-list drift fix (2026-07): 低库存 footer stat must use the SAME
    // definition as the 低库存预警 KPI card on warehouse/inventory/index.vue
    // (materialType-level, compared against RawMaterialType.minStock threshold
    // via MaterialBatchServiceImpl#getLowStockWarnings). The previous inline
    // SQL here counted individual BATCHES with available qty < a hardcoded 10
    // units — an unrelated, arbitrary definition that produced wildly
    // different numbers (e.g. footer "808项" vs KPI card near-zero) even
    // though both claim to show "低库存".
    private final MaterialBatchService materialBatchService;
    private final DataScopeResolver dataScopeResolver;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BusinessRowScope businessRowScope;

    private static final Set<String> SUPPORTED = Set.of(
            "salesOrder", "purchaseOrder", "inventory", "wastage", "attendance",
            "returnOrder", "internalTransfer", "qualityInspection",
            "productionPlan", "shipment");

    @Override
    @Transactional(readOnly = true)
    @DataScope("created_by")
    public ListSummaryResponse computeSummary(String factoryId, String entityType, ListSummaryRequest request) {
        requireAuthenticatedDataScopeContext();
        if (!SUPPORTED.contains(entityType)) {
            throw new IllegalArgumentException(
                    "Unsupported entityType: " + entityType + ". Day 2 supports: " + SUPPORTED);
        }
        Map<String, Object> filter = request.getFilterConditions() != null
                ? request.getFilterConditions() : Map.of();
        LocalDate dateFrom = request.getDateFrom();
        LocalDate dateTo = request.getDateTo();
        return switch (entityType) {
            case "salesOrder"        -> computeSalesOrderSummary(factoryId, filter, dateFrom, dateTo);
            case "purchaseOrder"     -> computePurchaseOrderSummary(factoryId, filter, dateFrom, dateTo);
            case "inventory"         -> computeInventorySummary(factoryId, filter);
            case "wastage"           -> computeWastageSummary(factoryId, filter, dateFrom, dateTo);
            case "attendance"        -> computeAttendanceSummary(factoryId, filter, dateFrom, dateTo);
            case "returnOrder"       -> computeReturnOrderSummary(factoryId, filter, dateFrom, dateTo);
            case "internalTransfer"  -> computeInternalTransferSummary(factoryId, filter, dateFrom, dateTo);
            case "qualityInspection" -> computeQualityInspectionSummary(factoryId, filter, dateFrom, dateTo);
            case "productionPlan"    -> computeProductionPlanSummary(factoryId, filter, dateFrom, dateTo);
            case "shipment"          -> computeShipmentSummary(factoryId, filter, dateFrom, dateTo);
            default -> throw new IllegalStateException("unreachable");
        };
    }

    // ==================== 销售订单 ====================

    private ListSummaryResponse computeSalesOrderSummary(String factoryId, Map<String, Object> filter,
                                                          LocalDate from, LocalDate to) {
        String keyword = literalKeywordPattern(filter);
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*), COALESCE(SUM(total_amount), 0) FROM sales_orders o");
        sql.append(" WHERE o.factory_id = :fid AND o.deleted_at IS NULL");
        List<Long> createdByIds = createdByFilter();
        appendCreatedByScope(sql, createdByIds);
        appendStatusFilter(sql, filter);
        appendDateRange(sql, "o.order_date", from, to);
        if (keyword != null) {
            sql.append(" AND (LOWER(COALESCE(o.order_number, '')) LIKE LOWER(:keyword) ESCAPE '\\'")
                            .append(" OR EXISTS (SELECT 1 FROM customers party WHERE party.id = o.customer_id "
                            + "AND party.factory_id = :fid AND party.deleted_at IS NULL AND LOWER(COALESCE(party.name, '')) LIKE LOWER(:keyword) ESCAPE '\\')")
                            .append(" OR LOWER(COALESCE(o.salesperson, '')) LIKE LOWER(:keyword) ESCAPE '\\'")
                            .append(" OR LOWER(COALESCE(o.remark, '')) LIKE LOWER(:keyword) ESCAPE '\\')");
        }
        Query q = em.createNativeQuery(sql.toString());
        bindParams(q, factoryId, filter, from, to, createdByIds);
        if (keyword != null) q.setParameter("keyword", keyword);
        Object[] row = (Object[]) q.getSingleResult();
        long count = ((Number) row[0]).longValue();
        BigDecimal total = (BigDecimal) row[1];
        BigDecimal avg = count > 0
                ? total.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "条", false));
        stats.add(stat("totalAmount", total, "currency", "¥", true));
        stats.add(stat("averageAmount", avg, "currency", "¥", true));
        return ListSummaryResponse.builder().entityType("salesOrder").stats(stats).build();
    }

    // ==================== 采购订单 ====================

    private ListSummaryResponse computePurchaseOrderSummary(String factoryId, Map<String, Object> filter,
                                                             LocalDate from, LocalDate to) {
        PurchaseOrderTotals totals = purchaseOrderTotals(factoryId, filter, from, to, createdByFilter(), false, true);
        long count = totals.count();
        BigDecimal total = totals.totalAmount();
        BigDecimal avg = count > 0
                ? total.divide(BigDecimal.valueOf(count), 2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "条", false));
        stats.add(stat("totalAmount", total, "currency", "¥", true));
        stats.add(stat("averageAmount", avg, "currency", "¥", true));
        return ListSummaryResponse.builder().entityType("purchaseOrder").stats(stats).build();
    }

    private static String literalKeywordPattern(Map<String, Object> filter) {
        Object value = filter.get("keyword");
        if (!(value instanceof String keyword) || keyword.isBlank()) return null;
        return "%" + keyword.trim()
                .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
    }

    // ==================== 库存 (material_batches) ====================

    private ListSummaryResponse computeInventorySummary(String factoryId, Map<String, Object> filter) {
        // available = receipt_quantity - used_quantity - reserved_quantity
        // total value = SUM(available * unit_price)  (NULL unit_price → 0)
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*), " +
                "       COALESCE(SUM(receipt_quantity - used_quantity - reserved_quantity), 0) AS avail_qty, " +
                "       COALESCE(SUM((receipt_quantity - used_quantity - reserved_quantity) * COALESCE(unit_price, 0)), 0) AS total_value " +
                "FROM material_batches WHERE factory_id = :fid AND deleted_at IS NULL");
        List<Long> createdByIds = createdByFilter();
        appendCreatedByScope(sql, createdByIds);
        appendStatusFilter(sql, filter);
        String keyword = literalKeywordPattern(filter);
        if (keyword != null) {
            sql.append(" AND (batch_number LIKE SUBSTRING(:keyword, 2) ESCAPE '\\'")
                    .append(" OR contract_number LIKE :keyword ESCAPE '\\'")
                    .append(" OR supplier_batch_number LIKE :keyword ESCAPE '\\'")
                    .append(" OR factory_number LIKE :keyword ESCAPE '\\'")
                    .append(" OR EXISTS (SELECT 1 FROM raw_material_types mt WHERE mt.id = material_batches.material_type_id")
                    .append(" AND mt.factory_id = :fid AND mt.deleted_at IS NULL AND mt.name LIKE :keyword ESCAPE '\\'))");
        }
        Query q = em.createNativeQuery(sql.toString());
        bindParams(q, factoryId, filter, null, null, createdByIds);
        if (keyword != null) q.setParameter("keyword", keyword);
        Object[] row = (Object[]) q.getSingleResult();
        long count = ((Number) row[0]).longValue();
        BigDecimal availQty = (BigDecimal) row[1];
        BigDecimal totalValue = (BigDecimal) row[2];
        // KPI-vs-list drift fix: delegate to the exact same materialType-level
        // minStock-threshold definition used by the 低库存预警 KPI card
        // (getInventoryStatistics -> getLowStockWarnings), instead of a
        // hardcoded per-batch "<10 units" threshold that had no relation to
        // any configured business threshold.
        long lowStock = materialBatchService.getLowStockWarnings(factoryId).size();
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "批", false));
        stats.add(stat("availableQuantity", availQty, "number", "", false));
        stats.add(stat("totalValue", totalValue, "currency", "¥", true));
        stats.add(stat("lowStock", lowStock, "number", "项", false));
        return ListSummaryResponse.builder().entityType("inventory").stats(stats).build();
    }

    @Override
    @Transactional(readOnly = true)
    public PurchaseOrderTotals summarizePurchaseOrders(String factoryId, LocalDate from, LocalDate to,
                                                       List<Long> owners, boolean excludePendingFinanceReview,
                                                       boolean includeAmount) {
        return purchaseOrderTotals(factoryId, Map.of(), from, to, owners, excludePendingFinanceReview, includeAmount);
    }

    private PurchaseOrderTotals purchaseOrderTotals(String factoryId, Map<String, Object> filter, LocalDate from,
                                                    LocalDate to, List<Long> createdByIds,
                                                    boolean excludePendingFinanceReview, boolean includeAmount) {
        String keyword = literalKeywordPattern(filter);
        StringBuilder sql = new StringBuilder(
                includeAmount ? "SELECT COUNT(*), COALESCE(SUM(total_amount), 0) FROM purchase_orders o"
                        : "SELECT COUNT(*) FROM purchase_orders o");
        sql.append(" WHERE o.factory_id = :fid AND o.deleted_at IS NULL");
        appendCreatedByScope(sql, createdByIds);
        appendStatusFilter(sql, filter);
        if (excludePendingFinanceReview) {
            sql.append(" AND o.status <> :pendingFinanceReview");
        }
        appendDateRange(sql, "o.order_date", from, to);
        if (keyword != null) {
            sql.append(" AND (LOWER(COALESCE(o.order_number, '')) LIKE LOWER(:keyword) ESCAPE '\\'")
                            .append(" OR EXISTS (SELECT 1 FROM suppliers party WHERE party.id = o.supplier_id "
                            + "AND party.factory_id = :fid AND party.deleted_at IS NULL AND LOWER(COALESCE(party.name, '')) LIKE LOWER(:keyword) ESCAPE '\\'))");
        }
        Query q = em.createNativeQuery(sql.toString());
        bindParams(q, factoryId, filter, from, to, createdByIds);
        if (keyword != null) q.setParameter("keyword", keyword);
        if (excludePendingFinanceReview) {
            q.setParameter("pendingFinanceReview", com.cretas.aims.entity.enums.PurchaseOrderStatus.PENDING_FINANCE_REVIEW.name());
        }
        Object result = q.getSingleResult();
        if (!includeAmount) {
            return new PurchaseOrderTotals(((Number) result).longValue(), null);
        }
        Object[] row = (Object[]) result;
        return new PurchaseOrderTotals(((Number) row[0]).longValue(), (BigDecimal) row[1]);
    }

    private void requireAuthenticatedDataScopeContext() {
        if (DataScopeContext.current() == null && SecurityUtils.currentUserId() != null) {
            throw new AccessDeniedException("Unable to resolve authenticated data scope");
        }
    }

    private List<Long> createdByFilter() {
        DataScopeContext ctx = DataScopeContext.current();
        if (ctx == null || !ctx.isFiltered()) {
            return null;
        }
        List<Long> chain = dataScopeResolver.resolveCreatedByChain(ctx);
        return chain == null ? List.of() : chain;
    }

    private static void appendCreatedByScope(StringBuilder sql, List<Long> chain) {
        if (chain == null) {
            return;
        }
        if (chain.isEmpty()) {
            sql.append(" AND 1 = 0");
        } else {
            sql.append(" AND created_by IN (:createdByIds)");
        }
    }

    // ==================== 餐饮损耗 ====================

    private ListSummaryResponse computeWastageSummary(String factoryId, Map<String, Object> filter,
                                                       LocalDate from, LocalDate to) {
        // KPI-vs-list drift fix (2026-07): restaurant/wastage/list.vue's loadData()
        // sends status + type + date-range to getWastageRecords(), but this method
        // previously only applied the date range — status/type filters selected in
        // the UI were silently dropped here, so the footer "共" count would diverge
        // from the paginator total as soon as a filter was applied.
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*), COALESCE(SUM(quantity), 0) FROM wastage_records " +
                "WHERE factory_id = :fid AND deleted_at IS NULL");
        appendStatusFilter(sql, filter);
        if (filter.containsKey("type") && filter.get("type") != null) {
            sql.append(" AND UPPER(type) = UPPER(:typeFilter)");
        }
        appendDateRange(sql, "wastage_date", from, to);
        Query q = em.createNativeQuery(sql.toString());
        bindParams(q, factoryId, filter, from, to);
        if (filter.containsKey("type") && filter.get("type") != null) {
            q.setParameter("typeFilter", String.valueOf(filter.get("type")));
        }
        Object[] row = (Object[]) q.getSingleResult();
        long count = ((Number) row[0]).longValue();
        BigDecimal totalQty = (BigDecimal) row[1];
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "条", false));
        stats.add(stat("wasteQuantity", totalQty, "number", "", false));
        return ListSummaryResponse.builder().entityType("wastage").stats(stats).build();
    }

    // ==================== 考勤 ====================

    private ListSummaryResponse computeAttendanceSummary(String factoryId, Map<String, Object> filter,
                                                          LocalDate from, LocalDate to) {
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*), COUNT(DISTINCT user_id) FROM time_clock_records " +
                "WHERE factory_id = :fid AND deleted_at IS NULL");
        appendStatusFilter(sql, filter);
        appendDateRange(sql, "clock_date", from, to);
        Query q = em.createNativeQuery(sql.toString());
        bindParams(q, factoryId, filter, from, to);
        Object[] row = (Object[]) q.getSingleResult();
        long count = ((Number) row[0]).longValue();
        long distinctUsers = ((Number) row[1]).longValue();
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "条", false));
        stats.add(stat("peopleClockedIn", distinctUsers, "number", "人", false));
        return ListSummaryResponse.builder().entityType("attendance").stats(stats).build();
    }

    // ==================== 退货单 ====================

    private ListSummaryResponse computeReturnOrderSummary(String factoryId, Map<String, Object> filter,
                                                           LocalDate from, LocalDate to) {
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*), COALESCE(SUM(total_amount), 0) FROM return_orders " +
                "WHERE factory_id = :fid AND deleted_at IS NULL");
        appendStatusFilter(sql, filter);
        appendDateRange(sql, "return_date", from, to);
        Query q = em.createNativeQuery(sql.toString());
        bindParams(q, factoryId, filter, from, to);
        Object[] row = (Object[]) q.getSingleResult();
        long count = ((Number) row[0]).longValue();
        BigDecimal total = (BigDecimal) row[1];
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "条", false));
        stats.add(stat("returnAmount", total, "currency", "¥", true));
        return ListSummaryResponse.builder().entityType("returnOrder").stats(stats).build();
    }

    // ==================== 内部调拨 (multi-tenant: source 或 target = factory) ====================

    private ListSummaryResponse computeInternalTransferSummary(String factoryId, Map<String, Object> filter,
                                                                LocalDate from, LocalDate to) {
        // 调拨单 source_factory_id 或 target_factory_id 等于当前 factory 都算
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*), COALESCE(SUM(total_amount), 0), " +
                "       COUNT(*) FILTER (WHERE source_factory_id = :fid) AS outbound_cnt, " +
                "       COUNT(*) FILTER (WHERE target_factory_id = :fid) AS inbound_cnt " +
                "FROM internal_transfers WHERE (source_factory_id = :fid OR target_factory_id = :fid) " +
                "AND deleted_at IS NULL");
        appendStatusFilter(sql, filter);
        appendDateRange(sql, "transfer_date", from, to);
        Query q = em.createNativeQuery(sql.toString());
        bindParams(q, factoryId, filter, from, to);
        Object[] row = (Object[]) q.getSingleResult();
        long count = ((Number) row[0]).longValue();
        BigDecimal total = (BigDecimal) row[1];
        long outbound = ((Number) row[2]).longValue();
        long inbound = ((Number) row[3]).longValue();
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "条", false));
        stats.add(stat("outbound", outbound, "number", "条", false));
        stats.add(stat("inbound", inbound, "number", "条", false));
        stats.add(stat("totalAmount", total, "currency", "¥", true));
        return ListSummaryResponse.builder().entityType("internalTransfer").stats(stats).build();
    }

    // ==================== 质检 ====================

    private ListSummaryResponse computeQualityInspectionSummary(String factoryId, Map<String, Object> filter,
                                                                  LocalDate from, LocalDate to) {
        // result 字段值: PASS / FAIL / PENDING
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*), " +
                "       COUNT(*) FILTER (WHERE result = 'PASS') AS pass_cnt, " +
                "       COUNT(*) FILTER (WHERE result = 'FAIL') AS fail_cnt, " +
                "       COUNT(*) FILTER (WHERE result = 'CONDITIONAL') AS cond_cnt " +
                "FROM quality_inspections WHERE factory_id = :fid AND deleted_at IS NULL");
        // deleted_at IS NULL: 与列表(QualityInspection 实体 @Where)同口径, 软删记录列表看不到, 汇总也不数。
        // 2026-11-19 LSMDEMO: 列表 39 条、页脚 71 条, 差的 32 条是软删(F006 QA 清理后复制进来的)。
        // quality_inspections 用 result 不是 status — 用专用 filter
        if (filter.containsKey("result") && filter.get("result") != null) {
            sql.append(" AND result = :resultFilter");
        }
        String keyword = filter.get("keyword") instanceof String value
                ? value.replaceAll("[%_\\\\]", "").trim().toUpperCase(java.util.Locale.ROOT) : "";
        List<String> batchNos = filter.get("batchNos") instanceof List<?> list
                ? list.stream().filter(String.class::isInstance).map(String.class::cast)
                      .map(String::trim).filter(value -> !value.isEmpty()).distinct().toList()
                : List.of();
        if (!keyword.isEmpty()) {
            sql.append(" AND (UPPER(inspection_number) LIKE :containsKeyword OR UPPER(id) LIKE :prefixKeyword")
                    .append(" OR UPPER(inspection_object_number) LIKE :containsKeyword")
                    .append(" OR EXISTS (SELECT 1 FROM production_batches b WHERE b.id = quality_inspections.production_batch_id")
                    .append(" AND b.factory_id = :fid AND b.deleted_at IS NULL AND UPPER(b.batch_number) LIKE :containsKeyword))");
        }
        if (!batchNos.isEmpty()) {
            sql.append(" AND EXISTS (SELECT 1 FROM production_batches b WHERE b.id = quality_inspections.production_batch_id")
                    .append(" AND b.factory_id = :fid AND b.deleted_at IS NULL AND b.batch_number IN (:batchNos))");
        }
        appendDateRange(sql, "inspection_date", from, to);
        Query q = em.createNativeQuery(sql.toString());
        q.setParameter("fid", factoryId);
        if (filter.containsKey("result") && filter.get("result") != null) {
            q.setParameter("resultFilter", String.valueOf(filter.get("result")));
        }
        if (from != null) q.setParameter("dateFrom", from);
        if (to != null) q.setParameter("dateTo", to);
        if (!keyword.isEmpty()) {
            q.setParameter("containsKeyword", "%" + keyword + "%");
            q.setParameter("prefixKeyword", keyword + "%");
        }
        if (!batchNos.isEmpty()) q.setParameter("batchNos", batchNos);
        Object[] row = (Object[]) q.getSingleResult();
        long count = ((Number) row[0]).longValue();
        long pass = ((Number) row[1]).longValue();
        long fail = ((Number) row[2]).longValue();
        long conditional = ((Number) row[3]).longValue();
        // 其余 (PENDING 待检 / 空值 / 历史别名) 一并计入, 保证 合格+不合格+有条件放行+待判定 == 共
        long other = count - pass - fail - conditional;
        // 口径: 合格率 = 合格 / 全部 (含待判定、有条件放行), 与此前一致; 页面上标明口径。
        double passRate = count > 0 ? (pass * 100.0 / count) : 0.0;
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "项", false));
        stats.add(stat("passed", pass, "number", "项", false));
        stats.add(stat("failed", fail, "number", "项", false));
        stats.add(stat("conditional", conditional, "number", "项", false));
        stats.add(stat("pendingResult", other, "number", "项", false));
        stats.add(stat("passRate", BigDecimal.valueOf(passRate).setScale(1, RoundingMode.HALF_UP),
                "percent", "%", false));
        return ListSummaryResponse.builder().entityType("qualityInspection").stats(stats).build();
    }

    // ==================== 生产计划 ====================

    private ListSummaryResponse computeProductionPlanSummary(String factoryId, Map<String, Object> filter,
                                                              LocalDate from, LocalDate to) {
        // Keep the footer on exactly the same search/status semantics as
        // ProductionPlanServiceImpl#getProductionPlanList. In particular,
        // UNFINISHED/ACTIVE are virtual filters and keyword searches both the
        // plan number and product name. Quantities are grouped by canonical
        // unit so kg/box/case are never silently added together.
        String canonicalUnitSql = "CASE lower(btrim(p.planned_unit)) " +
                "WHEN '盒' THEN 'box' WHEN '箱' THEN 'case' WHEN '片' THEN 'slice' " +
                "WHEN '公斤' THEN 'kg' WHEN '千克' THEN 'kg' WHEN '克' THEN 'g' " +
                "ELSE lower(btrim(p.planned_unit)) END";
        StringBuilder sql = new StringBuilder(
                "SELECT " + canonicalUnitSql + " AS canonical_unit, COUNT(*), " +
                "COALESCE(SUM(p.planned_quantity), 0), COALESCE(SUM(p.actual_quantity), 0) " +
                "FROM production_plans p " +
                "LEFT JOIN product_types pt ON pt.id = p.product_type_id AND pt.factory_id = p.factory_id " +
                "WHERE p.factory_id = :fid AND p.deleted_at IS NULL");

        String keyword = filter.get("keyword") == null ? null : String.valueOf(filter.get("keyword")).trim();
        if (keyword != null && !keyword.isBlank()) {
            // CAST(... AS text) 不可省: 这是 native SQL, :keyword 只出现在 CONCAT 里, 而 CONCAT 是
            // variadic "any" —— PostgreSQL 推不出占位符类型, 直接报
            // 「could not determine data type of parameter $2」(SQLGrammarException)。
            // 现象: 生产计划列表只要用了搜索框, 底部汇总条就整条挂掉弹「数据服务暂时不可用」。
            // JPQL @Query 里同样写法没事 (Hibernate 从实体元模型知道类型), 只有 native 才需要显式 CAST。
            sql.append(" AND (LOWER(p.plan_number) LIKE LOWER(CONCAT('%', CAST(:keyword AS text), '%'))")
                    .append(" OR LOWER(pt.name) LIKE LOWER(CONCAT('%', CAST(:keyword AS text), '%')))");
        }

        String status = filter.get("status") == null ? null : String.valueOf(filter.get("status")).trim();
        boolean bindStatus = false;
        if (status != null && !status.isBlank()) {
            String normalized = status.toUpperCase(java.util.Locale.ROOT);
            if ("UNFINISHED".equals(normalized) || "ACTIVE".equals(normalized)) {
                sql.append(" AND UPPER(p.status) IN ('PENDING', 'IN_PROGRESS')");
            } else {
                try {
                    ProductionPlanStatus.valueOf(normalized);
                    sql.append(" AND UPPER(p.status) = UPPER(:status)");
                    bindStatus = true;
                    status = normalized;
                } catch (IllegalArgumentException ignored) {
                    // Match the list endpoint: an unknown status falls back to
                    // the unfiltered list instead of returning a misleading 0.
                }
            }
        }
        appendDateRange(sql, "p.planned_date", from, to);
        sql.append(" GROUP BY ").append(canonicalUnitSql).append(" ORDER BY canonical_unit");

        List<Long> creatorIds = BusinessRowScope.creators(businessRowScope, factoryId);
        if (creatorIds != null) {
            if (creatorIds.isEmpty()) {
                sql.insert(sql.indexOf(" GROUP BY"), " AND 1 = 0");
            } else {
                sql.insert(sql.indexOf(" GROUP BY"), " AND p.created_by IN (:creatorIds)");
            }
        }

        Query q = em.createNativeQuery(sql.toString());
        q.setParameter("fid", factoryId);
        if (creatorIds != null && !creatorIds.isEmpty()) q.setParameter("creatorIds", creatorIds);
        if (keyword != null && !keyword.isBlank()) q.setParameter("keyword", keyword);
        if (bindStatus) q.setParameter("status", status);
        if (from != null) q.setParameter("dateFrom", from);
        if (to != null) q.setParameter("dateTo", to);

        @SuppressWarnings("unchecked")
        List<Object[]> rows = q.getResultList();
        long count = rows.stream().mapToLong(row -> ((Number) row[1]).longValue()).sum();
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "条", false));
        boolean multipleUnits = rows.size() > 1;
        for (Object[] row : rows) {
            String canonicalUnit = row[0] == null ? "unknown" : String.valueOf(row[0]);
            String displayUnit = displayUnit(canonicalUnit);
            BigDecimal planned = toBigDecimal(row[2]);
            BigDecimal actual = toBigDecimal(row[3]);
            BigDecimal completionRate = planned.signum() > 0
                    ? actual.multiply(BigDecimal.valueOf(100)).divide(planned, 1, RoundingMode.HALF_UP)
                    : BigDecimal.ZERO;
            String groupUnit = multipleUnits ? displayUnit : null;
            stats.add(stat("plannedQuantity", planned, "number", displayUnit, false, groupUnit));
            stats.add(stat("completedQuantity", actual, "number", displayUnit, false, groupUnit));
            stats.add(stat("completionRate", completionRate, "percent", "%", false, groupUnit));
        }
        return ListSummaryResponse.builder().entityType("productionPlan").stats(stats).build();
    }

    private static BigDecimal toBigDecimal(Object value) {
        if (value == null) return BigDecimal.ZERO;
        return value instanceof BigDecimal decimal ? decimal : new BigDecimal(value.toString());
    }

    private static String displayUnit(String canonicalUnit) {
        return switch (canonicalUnit.toLowerCase(java.util.Locale.ROOT)) {
            case "box" -> "盒";
            case "case" -> "箱";
            case "slice" -> "片";
            case "unknown", "" -> "未归类";
            default -> canonicalUnit;
        };
    }

    // ==================== 发货 ====================

    private ListSummaryResponse computeShipmentSummary(String factoryId, Map<String, Object> filter,
                                                        LocalDate from, LocalDate to) {
        // KPI-vs-list drift fix (2026-07): 出货记录 page (sales/shipments/list.vue,
        // GET /{factoryId}/shipments) is backed by ShipmentController ->
        // ShipmentRecordService -> the `shipment_records` table (plain lowercase
        // status string: pending/shipped/delivered/returned/cancelled).
        //
        // This method previously queried `sales_delivery_records` instead — an
        // entirely DIFFERENT entity (SalesDeliveryRecord, used by the separate
        // 仓库确认发货 flow, enum values DRAFT/PENDING_WAREHOUSE_CONFIRM/PICKED/
        // SHIPPED/DELIVERED/RETURNED) filtered against status literals
        // ('PENDING','SUBMITTED','COMPLETED') that don't even exist in EITHER
        // entity's vocabulary. Result: the footer "共" count reflected a
        // completely unrelated table (explaining "共41条" vs paginator "共7条"),
        // and "待发货"/"已完成" were always 0 regardless of real data.
        //
        // Fix: query the actual list-backing table, and case-insensitively
        // match status (UPPER()) since the frontend status <el-select> sends
        // uppercase values (PENDING/SHIPPED/...) while shipment_records.status
        // is stored lowercase.
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*), COALESCE(SUM(total_amount), 0), " +
                "       COUNT(*) FILTER (WHERE UPPER(status) = 'PENDING') AS pending_cnt, " +
                "       COUNT(*) FILTER (WHERE UPPER(status) = 'DELIVERED') AS completed_cnt " +
                "FROM shipment_records WHERE factory_id = :fid AND deleted_at IS NULL");
        appendStatusFilter(sql, filter);
        appendDateRange(sql, "shipment_date", from, to);
        Query q = em.createNativeQuery(sql.toString());
        bindParams(q, factoryId, filter, from, to);
        Object[] row = (Object[]) q.getSingleResult();
        long count = ((Number) row[0]).longValue();
        BigDecimal total = (BigDecimal) row[1];
        long pending = ((Number) row[2]).longValue();
        long completed = ((Number) row[3]).longValue();
        List<SummaryStat> stats = new ArrayList<>();
        stats.add(stat("total", count, "number", "条", false));
        stats.add(stat("pendingShipment", pending, "number", "条", false));
        stats.add(stat("completed", completed, "number", "条", false));
        stats.add(stat("totalAmount", total, "currency", "¥", true));
        return ListSummaryResponse.builder().entityType("shipment").stats(stats).build();
    }

    // ==================== Helpers ====================

    private static void appendStatusFilter(StringBuilder sql, Map<String, Object> filter) {
        if (filter.containsKey("status") && filter.get("status") != null) {
            // UPPER() on both sides: case-insensitive match. Some tables store
            // status as a plain lowercase string (e.g. shipment_records.status:
            // "pending"/"shipped"/...) while the frontend <el-select> always
            // sends uppercase filter values (PENDING/SHIPPED/...) shared across
            // pages. Functionally identical to `status = :status` for tables
            // that already store uppercase enum names (no behavior change
            // there); fixes the mismatch for lowercase-stored tables.
            sql.append(" AND UPPER(status) = UPPER(:status)");
        }
    }

    private static void appendDateRange(StringBuilder sql, String column, LocalDate from, LocalDate to) {
        if (from != null) sql.append(" AND ").append(column).append(" >= :dateFrom");
        if (to != null) sql.append(" AND ").append(column).append(" <= :dateTo");
    }

    private static void bindParams(Query q, String factoryId, Map<String, Object> filter,
                                    LocalDate from, LocalDate to) {
        bindParams(q, factoryId, filter, from, to, null);
    }

    private static void bindParams(Query q, String factoryId, Map<String, Object> filter,
                                    LocalDate from, LocalDate to, List<Long> createdByIds) {
        q.setParameter("fid", factoryId);
        if (createdByIds != null && !createdByIds.isEmpty()) {
            q.setParameter("createdByIds", createdByIds);
        }
        if (filter.containsKey("status") && filter.get("status") != null) {
            q.setParameter("status", String.valueOf(filter.get("status")));
        }
        if (from != null) q.setParameter("dateFrom", from);
        if (to != null) q.setParameter("dateTo", to);
    }

    private static SummaryStat stat(String labelKey, Object value, String format, String unit, boolean priceRelated) {
        return stat(labelKey, value, format, unit, priceRelated, null);
    }

    private static SummaryStat stat(String labelKey, Object value, String format, String unit,
                                    boolean priceRelated, String groupUnit) {
        String language = RequestLocaleContext.currentLanguage();
        return SummaryStat.builder()
                .label(summaryLabel(SupportedLocale.DEFAULT, labelKey, groupUnit))
                .localizedLabel(summaryLabel(language, labelKey, groupUnit))
                .value(value)
                .format(format)
                .unit(unit)
                .localizedUnit(summaryUnit(language, unit))
                .canViewPrice(priceRelated)
                .build();
    }

    private static String summaryLabel(String language, String key, String groupUnit) {
        String label = OutputMessages.render("list-summary", language, key);
        return groupUnit == null ? label
                : label + OutputMessages.render("list-summary", language, "unitSuffix", summaryUnit(language, groupUnit).strip());
    }

    private static String summaryUnit(String language, String unit) {
        String key = switch (unit) {
            case "条" -> "unit.record";
            case "批" -> "unit.batch";
            case "项" -> "unit.item";
            case "人" -> "unit.person";
            case "盒" -> "unit.box";
            case "箱" -> "unit.case";
            case "片" -> "unit.slice";
            case "未归类" -> "unit.unknown";
            default -> null;
        };
        return key == null ? unit : OutputMessages.render("list-summary", language, key);
    }
}
