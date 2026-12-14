package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.i18n.OutputMessages;
import com.cretas.aims.i18n.RequestLocaleContext;

import com.alibaba.excel.EasyExcel;
import com.alibaba.excel.ExcelWriter;
import com.alibaba.excel.write.metadata.WriteSheet;
import com.cretas.aims.dto.inventory.InventoryLedgerLineDTO;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.enums.PurchaseReceiveStatus;
import com.cretas.aims.entity.enums.SnapshotType;
import com.cretas.aims.entity.finance.AccountingPeriod;
import com.cretas.aims.entity.inventory.InventoryLedgerSnapshot;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.finance.AccountingPeriodRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.inventory.InventoryLedgerSnapshotRepository;
import com.cretas.aims.service.inventory.InventoryLedgerService;
import com.cretas.aims.service.inventory.InventoryInboundSummaryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import jakarta.persistence.EntityManager;
import com.cretas.aims.entity.inventory.MaterialSettlementReversal;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * SP11: 进销存台账服务实现.
 *
 * <p>数据来源:
 * <ol>
 *   <li>期初: {@link InventoryLedgerSnapshot} (月结快照) 滚算至 startDate 前一天 — 若快照所在
 *       期与查询起点之间存在未结账缺口(缺口月无快照), 用同口径流水聚合把缺口补齐, 不直接
 *       透传"最近一次已结账快照"这个可能过期的值(见 {@link #resolveOpening} 2026-07 修复:
 *       之前 findLatestBeforePeriod 只按 year*100+month 找"≤ 查询月的最近快照", 若紧邻月未
 *       结账会静默跳过继续往前找更老的快照, 造成期初虚高/虚低且无任何提示); 若无任何快照则从
 *       MaterialBatch 全量聚合兜底</li>
 *   <li>入库: PurchaseReceiveItem (receiveDate BETWEEN start..end)</li>
 *   <li>出库(生产): MaterialConsumption / MaterialBatch.usedQuantity 变化</li>
 *   <li>出库(销售): SalesDeliveryItem (via SalesDeliveryRecord.deliveryDate)</li>
 *   <li>调拨: InternalTransferItem</li>
 *   <li>盘盈/损: MaterialBatchAdjustment (W8: 分列展示盘盈/盘损)</li>
 *   <li>期末 = 期初 + 入库 - 出库 +/- 调拨 +/- 盘盈损</li>
 * </ol>
 *
 * <p>精度: qty scale-6, unitPrice scale-4, amount scale-2, ROUND_HALF_UP (对齐 CostRollupUtil).
 *
 * <p>W8 盘盈/盘损分列: {@code adjustQty} 保留向后兼容; 新增 {@code stocktakeProfitQty} +
 * {@code stocktakeLossQty} 分列展示, 便于金蝶凭证导入区分借贷方向.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class InventoryLedgerServiceImpl implements InventoryLedgerService {

    private static final BigDecimal ZERO = BigDecimal.ZERO;
    private static final int QTY_SCALE = 6;
    private static final int PRICE_SCALE = 4;
    private static final int AMOUNT_SCALE = 2;

    private static final String REPORT_SOURCES = "('"
            + String.join("', '", MaterialConsumption.DEFERRED_REPORT_SOURCES) + "')";
    // 小结按实扣戳归期。旧版直接领用可能只保存了 consumptionTime。
    private static final String POSTED_AT = """
            (CASE WHEN c.sourceType IN %s
                  THEN c.interimSettledAt
                  WHEN c.sourceType IN ('PRODUCTION_ISSUE', 'MANUAL_ISSUE')
                    THEN COALESCE(c.consumedAt, c.consumptionTime)
                  ELSE COALESCE(c.interimSettledAt, c.consumedAt) END)
            """.formatted(REPORT_SOURCES);
    private static final String IS_PAIRED_RETURN = """
            (c.sourceType = 'MATERIAL_RETURN' AND EXISTS (
                SELECT i.id FROM FactoryMaterialRequisitionItem i JOIN i.requisition r, MaterialBatch w
                WHERE r.factoryId = c.factoryId AND i.materialTypeId = c.materialTypeId
                  AND w.factoryId = r.factoryId AND w.materialTypeId = i.materialTypeId
                  AND w.sourceDocType = 'MATERIAL_REQUISITION' AND w.sourceDocId = r.id
                  AND (c.notes = CONCAT('production material return: requisition=', r.id, ', item=', i.id)
                    OR c.notes LIKE CONCAT('production material return: requisition=', r.id, ', item=', i.id, ', reason=%'))
            ))
            """;
    private static final String PRODUCTION_POSTING = """
            (c.sourceType IS NULL OR
             (c.sourceType NOT IN ('TRANSFER_OUT', 'TRANSFER_IN') AND NOT %s))
            """.formatted(IS_PAIRED_RETURN);
    private static final String FORMAL_SETTLEMENT_LINES = """
            FROM ProductionSettlementConsumption l, ProductionSettlement s
            WHERE l.settlementId = s.id AND l.factoryId = s.factoryId AND l.productionPlanId = s.productionPlanId
              AND l.sourceType <> 'SEMI_FINISHED' AND l.quantity > 0
              AND l.deletedAt IS NULL AND s.deletedAt IS NULL
            """;

    // 非末道报工可能没有计划号。仅在工序批能唯一确定计划时补关联。
    private static final String REPORT_PLAN = """
            COALESCE(%1$s.productionPlanId, (SELECT MIN(pr.planId) FROM ProcessSheetRow pr
                WHERE pr.factoryId = %1$s.factoryId AND pr.batchId = %1$s.productionBatchId
                GROUP BY pr.batchId HAVING COUNT(DISTINCT pr.planId) = 1))
            """;
    // 已撤回周期的报工不能再次抵扣重结。清戳后重新盖戳的同一行属于新周期。
    private static final String CURRENT_REPORT = """
            NOT EXISTS (SELECT old.id FROM MaterialSettlementReversal old
                WHERE old.factoryId = %1$s.factoryId AND old.batchId = %1$s.batchId
                  AND old.consumptionId = %1$s.id AND %1$s.interimSettledAt = old.postedAt)
            """;
    // 同厂、同计划、同原料批的正式明细按报工戳和 ID 顺序抵扣一次。
    // 盖戳可能跨月，覆盖量不能按查询窗口重置。期初反推和当期出库共用此表达式。
    private static final String LIVE_COVERED_REPORT_QTY = """
            CASE WHEN c.sourceType IN %1$s AND c.interimSettledAt IS NOT NULL AND c.quantity > 0
            THEN (SELECT LEAST(c.quantity, GREATEST(0BD, COALESCE(SUM(l.quantity), 0BD) - COALESCE((
                    SELECT SUM(prev.quantity) FROM MaterialConsumption prev
                    WHERE prev.factoryId = c.factoryId AND prev.batchId = c.batchId
                      AND (prev.materialTypeId IS NULL OR prev.materialTypeId = :mid)
                      AND prev.sourceType IN %1$s AND prev.quantity > 0 AND prev.deletedAt IS NULL
                      AND (prev.interimSettledAt < c.interimSettledAt
                        OR (prev.interimSettledAt = c.interimSettledAt AND prev.id < c.id))
                      AND %2$s = %3$s AND %5$s
                ), 0BD)))
                %4$s
                  AND s.factoryId = c.factoryId AND s.productionPlanId = %3$s
                  AND l.materialBatchId = c.batchId AND s.settledAt <= c.interimSettledAt
                  AND EXISTS (SELECT mb.id FROM MaterialBatch mb WHERE mb.id = l.materialBatchId
                    AND mb.factoryId = l.factoryId AND mb.materialTypeId = :mid
                    AND mb.productTypeId IS NULL AND mb.byproductSourceReportId IS NULL)
                  AND NOT EXISTS (SELECT p.id FROM ProductionPlan p WHERE p.id = s.productionPlanId
                    AND p.factoryId = s.factoryId AND p.sourceType = 'SAFETY_STOCK'))
            ELSE 0BD END
            """.formatted(REPORT_SOURCES, REPORT_PLAN.formatted("prev"), REPORT_PLAN.formatted("c"),
                    FORMAL_SETTLEMENT_LINES, CURRENT_REPORT.formatted("prev"));

    // 撤回可能同时删除工序行。按原报工 ID 取当时实际覆盖量，重结后的新戳不使用旧覆盖。
    private static final String COVERED_REPORT_QTY = """
            COALESCE((SELECT ar.coveredQty FROM MaterialSettlementReversal ar
                WHERE ar.factoryId = c.factoryId AND ar.materialTypeId = :mid AND ar.batchId = c.batchId
                  AND ar.consumptionId = c.id AND c.interimSettledAt = ar.postedAt),
                %s)
            """.formatted(LIVE_COVERED_REPORT_QTY);

    // 先报工后结单时不改写已过账期间。两路各自累计，后到的一路只计超过对方的部分。
    // 同戳由正式明细优先，故这里严格小于；同次结单拆行时按明细 ID 分摊。
    private static final String NET_FORMAL_QTY = """
            l.quantity - LEAST(l.quantity, GREATEST(0BD, COALESCE((
                SELECT SUM(mc.quantity) FROM MaterialConsumption mc
                WHERE mc.factoryId = l.factoryId AND mc.batchId = l.materialBatchId
                  AND (mc.materialTypeId IS NULL OR mc.materialTypeId = :mid)
                  AND mc.sourceType IN %s AND mc.quantity > 0 AND mc.deletedAt IS NULL
                  AND mc.interimSettledAt < s.settledAt AND %s = l.productionPlanId AND %s
                  AND NOT EXISTS (SELECT p.id FROM ProductionPlan p WHERE p.id = s.productionPlanId
                    AND p.factoryId = s.factoryId AND p.sourceType = 'SAFETY_STOCK')
            ), 0BD) - COALESCE((
                SELECT SUM(pl.quantity) FROM ProductionSettlementConsumption pl, ProductionSettlement ps
                WHERE pl.factoryId = l.factoryId AND pl.materialBatchId = l.materialBatchId
                  AND pl.productionPlanId = l.productionPlanId AND pl.settlementId = ps.id
                  AND ps.factoryId = pl.factoryId AND ps.productionPlanId = pl.productionPlanId
                  AND pl.sourceType <> 'SEMI_FINISHED' AND pl.quantity > 0
                  AND pl.deletedAt IS NULL AND ps.deletedAt IS NULL
                  AND (ps.settledAt < s.settledAt OR (ps.settledAt = s.settledAt AND pl.id < l.id))
            ), 0BD)))
            """.formatted(REPORT_SOURCES, REPORT_PLAN.formatted("mc"), CURRENT_REPORT.formatted("mc"));

    public record Postings(Map<Long, BigDecimal> details, Map<Integer, MaterialSettlementReversal> reports) {}

    /** Read while the settlement and process rows are still live. Each report is archived once per batch. */
    public static Postings capturePostings(EntityManager em, String factoryId, String settlementId,
                                           Long batchId, LocalDateTime reversedAt) {
        var postings = new Postings(new HashMap<>(), new HashMap<>());
        var details = em.createQuery("""
                SELECT l.id, l.materialBatchId, %s
                FROM ProductionSettlementConsumption l, ProductionSettlement s, MaterialBatch raw
                WHERE s.factoryId = :fid AND s.id = :sid AND l.settlementId = s.id
                  AND l.factoryId = s.factoryId AND l.productionPlanId = s.productionPlanId
                  AND l.sourceType <> 'SEMI_FINISHED' AND l.quantity > 0
                  AND raw.factoryId = s.factoryId AND raw.id = l.materialBatchId
                  AND raw.productTypeId IS NULL AND raw.byproductSourceReportId IS NULL
                ORDER BY l.id
                """.formatted(NET_FORMAL_QTY.replace(":mid", "raw.materialTypeId")), Object[].class)
                .setParameter("fid", factoryId).setParameter("sid", settlementId).getResultList();
        for (Object[] row : details) {
            postings.details().put((Long) row[0], (BigDecimal) row[2]);
        }
        var reports = em.createQuery("""
                SELECT c.id, c.batchId, %s, raw.materialTypeId, c.interimSettledAt, c.quantity, origin.productionPlanId
                FROM MaterialConsumption c, MaterialBatch raw, ProductionSettlement origin
                WHERE origin.factoryId = :fid AND origin.id = :sid AND c.factoryId = origin.factoryId
                  AND raw.factoryId = c.factoryId AND raw.id = c.batchId
                  AND (c.materialTypeId IS NULL OR c.materialTypeId = raw.materialTypeId)
                  AND c.sourceType IN %s AND c.quantity > 0 AND c.interimSettledAt IS NOT NULL
                  AND (%s = origin.productionPlanId OR
                      (c.productionBatchId = :batch AND c.productionPlanId IS NULL AND %s IS NULL))
                  AND %s
                """.formatted(LIVE_COVERED_REPORT_QTY.replace(":mid", "raw.materialTypeId"),
                        REPORT_SOURCES, REPORT_PLAN.formatted("c"), REPORT_PLAN.formatted("c"),
                        CURRENT_REPORT.formatted("c")), Object[].class)
                .setParameter("fid", factoryId).setParameter("sid", settlementId)
                .setParameter("batch", batchId).getResultList();
        for (Object[] row : reports) {
            postings.reports().put((Integer) row[0], MaterialSettlementReversal.report(factoryId, (String) row[3],
                    (String) row[1], (LocalDateTime) row[4], reversedAt, (BigDecimal) row[5], (String) row[6],
                    settlementId, (Integer) row[0], (BigDecimal) row[2]));
        }
        return postings;
    }

    private static final String CUSTOMER_DOCS = "('"
            + String.join("', '", InventoryInboundSummaryService.CUSTOMER_MATERIAL_SOURCES) + "')";

    // 需求单的分配记录连接源批和生产仓批。委外单已经逐笔保存双方批次 ID。
    private static final String INTERNAL_MOVEMENTS = """
            WITH requisition_allocations AS (
                SELECT DISTINCT r.id AS requisition_id, i.id AS item_id, w.id AS workshop_batch_id,
                    %1$s AS customer, (s.id IS NULL OR w.id IS NULL OR %1$s <> %2$s
                        OR COALESCE(a->>'qty', a->>'quantity', a->>'pickedQty', a->>'issuedQty') IS NULL) AS conflicting,
                    COALESCE(w.warehouse_id, r.target_warehouse_id) AS workshop_warehouse_id,
                    w.inbound_date AS workshop_inbound_date,
                    s.id AS source_batch_id, s.warehouse_id AS source_warehouse_id, s.inbound_date AS source_inbound_date,
                    COALESCE(r.transferred_at, CAST(w.inbound_date AS timestamp)) AS moved_at,
                    CAST(COALESCE(a->>'qty', a->>'quantity', a->>'pickedQty', a->>'issuedQty') AS numeric) AS quantity
                FROM factory_material_requisitions r
                JOIN (
                    SELECT id, requisition_id, material_type_id, batch_numbers
                    FROM factory_material_requisition_items
                    WHERE deleted_at IS NULL
                ) i ON i.requisition_id = r.id
                LEFT JOIN LATERAL jsonb_array_elements(
                    CASE WHEN jsonb_typeof(i.batch_numbers) = 'array' THEN i.batch_numbers ELSE '[]' END) a ON true
                LEFT JOIN material_batches w ON w.factory_id = r.factory_id AND w.id = a->>'workshopBatchId'
                    AND w.source_doc_type = 'MATERIAL_REQUISITION' AND w.source_doc_id = r.id
                    AND w.material_type_id = i.material_type_id AND w.deleted_at IS NULL
                LEFT JOIN material_batches s ON s.factory_id = r.factory_id AND s.material_type_id = i.material_type_id
                    AND s.deleted_at IS NULL
                    AND (s.id = COALESCE(a->>'batchId', a->>'materialBatchId', a->>'id')
                      OR (COALESCE(a->>'batchId', a->>'materialBatchId', a->>'id') IS NULL
                          AND s.batch_number = COALESCE(a->>'batchNo', a->>'batchNumber')))
                WHERE r.factory_id = :fid AND i.material_type_id = :mid AND r.deleted_at IS NULL
            ),
            requisition_return_pairs AS (
                SELECT DISTINCT a.requisition_id, a.item_id, a.source_batch_id, a.source_warehouse_id,
                    a.customer, a.conflicting,
                    a.source_inbound_date, a.workshop_warehouse_id,
                    MIN(a.workshop_inbound_date) OVER (
                        PARTITION BY a.requisition_id, a.item_id, a.source_batch_id, a.workshop_warehouse_id
                    ) AS workshop_inbound_date
                FROM requisition_allocations a
            ),
            movements AS (
                SELECT moved_at, quantity, source_warehouse_id, workshop_warehouse_id AS target_warehouse_id,
                    source_inbound_date, workshop_inbound_date AS target_inbound_date,
                    TRUE AS creates_target, FALSE AS wastage, customer, conflicting
                FROM requisition_allocations
                UNION ALL
                SELECT COALESCE(c.consumed_at, c.consumption_time), -c.quantity,
                    a.workshop_warehouse_id, a.source_warehouse_id,
                    a.workshop_inbound_date, a.source_inbound_date, FALSE, FALSE, a.customer, a.conflicting
                FROM material_consumptions c JOIN requisition_return_pairs a ON a.source_batch_id = c.batch_id
                    AND (c.notes = CONCAT('production material return: requisition=', a.requisition_id, ', item=', a.item_id)
                        OR c.notes LIKE CONCAT('production material return: requisition=', a.requisition_id, ', item=', a.item_id, ', reason=%%'))
                WHERE c.factory_id = :fid AND c.material_type_id = :mid
                    AND c.source_type = 'MATERIAL_RETURN' AND c.deleted_at IS NULL
                UNION ALL
                SELECT r.closed_at, i.wastage_qty, a.workshop_warehouse_id, NULL,
                    MIN(a.workshop_inbound_date), NULL, FALSE, TRUE,
                    BOOL_OR(a.customer), BOOL_OR(a.conflicting) OR BOOL_OR(a.customer) <> BOOL_AND(a.customer)
                FROM requisition_allocations a
                JOIN (
                    SELECT id, material_type_id, wastage_qty
                    FROM factory_material_requisition_items
                ) i ON i.id = a.item_id
                JOIN factory_material_requisitions r ON r.id = a.requisition_id
                WHERE r.factory_id = :fid AND i.material_type_id = :mid
                  AND r.status = 'CLOSED' AND i.wastage_qty > 0
                GROUP BY r.closed_at, i.id, i.wastage_qty, a.workshop_warehouse_id
                UNION ALL
                SELECT CAST(o.biz_date AS timestamp), o.quantity, s.warehouse_id, t.warehouse_id,
                    s.inbound_date, t.inbound_date, o.movement_type = 'ISSUE', FALSE, %1$s,
                    s.id IS NULL OR t.id IS NULL OR %1$s <> %3$s
                FROM outsource_movements o
                LEFT JOIN material_batches s ON s.factory_id = o.factory_id AND s.id = o.source_batch_id
                    AND s.material_type_id = o.material_type_id AND s.deleted_at IS NULL
                LEFT JOIN material_batches t ON t.factory_id = o.factory_id AND t.id = o.target_batch_id
                    AND t.material_type_id = o.material_type_id AND t.deleted_at IS NULL
                WHERE o.factory_id = :fid AND o.material_type_id = :mid AND o.deleted_at IS NULL
                    AND o.movement_type IN ('ISSUE', 'MATERIAL_RETURN') AND o.product_type_id IS NULL
            )
            SELECT COALESCE(SUM(quantity) FILTER (WHERE NOT wastage AND target_warehouse_id = :warehouseId), 0),
                COALESCE(SUM(quantity) FILTER (WHERE NOT wastage AND source_warehouse_id = :warehouseId), 0),
                COALESCE(SUM(quantity) FILTER (WHERE wastage AND (:factoryWide OR source_warehouse_id = :warehouseId)), 0),
                COALESCE(SUM(
                    CASE WHEN source_inbound_date < :fromDay
                        AND (:factoryWide OR source_warehouse_id = :warehouseId) THEN quantity ELSE 0 END
                    - CASE WHEN NOT creates_target AND target_inbound_date < :fromDay
                        AND (:factoryWide OR target_warehouse_id = :warehouseId) THEN quantity ELSE 0 END
                ), 0), BOOL_OR(conflicting)
            FROM movements WHERE moved_at >= :fromTime AND moved_at < :untilTime
              AND (NOT :customerOnly OR customer)
            """.formatted(customerSql("s"), customerSql("w"), customerSql("t"));

    private record InternalMovement(BigDecimal inbound, BigDecimal outbound, BigDecimal wastage, BigDecimal openingUndo) {
    }

    private InternalMovement internalMovement(String factoryId, String materialTypeId, LocalDate from, LocalDate until,
                                              String warehouseId, boolean customerOnly) {
        // Look for source documents, not just destination batches. A missing
        // destination is itself evidence of a broken ownership link.
        var sources = em.createNativeQuery("""
                SELECT 1 FROM factory_material_requisition_items i
                JOIN factory_material_requisitions r ON r.id = i.requisition_id
                WHERE r.factory_id = :fid AND i.material_type_id = :mid
                  AND i.deleted_at IS NULL AND r.deleted_at IS NULL
                UNION ALL
                SELECT 1 FROM outsource_movements o WHERE o.factory_id = :fid AND o.material_type_id = :mid
                  AND o.deleted_at IS NULL AND o.product_type_id IS NULL
                """).setParameter("fid", factoryId).setParameter("mid", materialTypeId).setMaxResults(1).getResultList();
        if (sources.isEmpty()) {
            return new InternalMovement(ZERO, ZERO, ZERO, ZERO);
        }
        Object[] sums = (Object[]) em.createNativeQuery(INTERNAL_MOVEMENTS)
                .setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("warehouseId", warehouseId == null ? "" : warehouseId)
                .setParameter("factoryWide", warehouseId == null)
                .setParameter("customerOnly", customerOnly)
                .setParameter("fromDay", from).setParameter("fromTime", from.atStartOfDay())
                .setParameter("untilTime", until.atStartOfDay()).getSingleResult();
        if (Boolean.TRUE.equals(sums[4])) throw new UnknownBalance("OWNERSHIP_UNRESOLVED");
        return new InternalMovement(toBD(sums[0]), toBD(sums[1]), toBD(sums[2]), toBD(sums[3]));
    }

    @PersistenceContext
    private EntityManager em;

    private final InventoryLedgerSnapshotRepository snapshotRepo;
    private final RawMaterialTypeRepository materialTypeRepo;
    private final AccountingPeriodRepository accountingPeriodRepo;
    private final MaterialBatchRepository materialBatchRepo;

    /** required=false 仅为手工构造的单测; 没注入 = 没有抽样消耗。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.repository.quality.QcSampleStockMovementRepository sampleMovementRepo;

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.repository.factory.FactoryWarehouseRepository warehouseRepo;

    @org.springframework.beans.factory.annotation.Autowired
    private WarehouseLedgerStockPolicy warehouseStockPolicy;

    @Override
    public List<InventoryLedgerLineDTO> getWarehouseLedger(String factoryId, LocalDate start, LocalDate end,
                                                           String materialTypeId, String warehouseId) {
        warehouseRepo.findByIdAndFactoryIdAndDeletedAtIsNull(warehouseId, factoryId)
                .orElseThrow(() -> new BusinessException(404, "当前工厂下未找到该仓库"));
        var policy = warehouseStockPolicy.load(factoryId, warehouseId);
        return materialTypeRepo.findByFactoryId(factoryId).stream()
                .filter(mt -> materialTypeId == null || materialTypeId.equals(mt.getId()))
                .map(mt -> {
                    var line = buildLine(factoryId, mt, start, end, null, LedgerReadMode.NORMAL, warehouseId);
                    if (!line.isQuantityUnknown()) line.setWarehouseStock(policy.forMaterial(mt));
                    return line;
                })
                .toList();
    }

    @Override
    public List<InventoryLedgerLineDTO> getLedger(String factoryId, LocalDate startDate,
                                                   LocalDate endDate, String materialTypeId) {
        return getLedger(factoryId, startDate, endDate, materialTypeId,
                InventoryLedgerService.LedgerReadMode.NORMAL);
    }

    @Override
    public List<InventoryLedgerLineDTO> getLedger(String factoryId, LocalDate startDate,
                                                   LocalDate endDate, String materialTypeId,
                                                   InventoryLedgerService.LedgerReadMode mode) {
        Objects.requireNonNull(factoryId, "factoryId required");
        Objects.requireNonNull(startDate, "startDate required");
        Objects.requireNonNull(endDate, "endDate required");
        InventoryLedgerService.LedgerReadMode readMode = mode == null
                ? InventoryLedgerService.LedgerReadMode.NORMAL : mode;

        // 1. 确定需要计算的物料类型
        List<RawMaterialType> materials;
        if (materialTypeId != null) {
            materials = materialTypeRepo.findByFactoryId(factoryId)
                    .stream()
                    .filter(m -> m.getId().equals(materialTypeId))
                    .collect(Collectors.toList());
        } else {
            materials = materialTypeRepo.findByFactoryId(factoryId);
        }

        if (materials.isEmpty()) {
            return Collections.emptyList();
        }

        // 2. 查找最近一期快照用于期初 (startDate 前最近一个已结账期)
        int startYearMonth = startDate.getYear() * 100 + startDate.getMonthValue();
        Map<String, InventoryLedgerSnapshot> openingSnapshots = new HashMap<>();
        for (RawMaterialType mt : materials) {
            List<InventoryLedgerSnapshot> snaps = snapshotRepo.findLatestBeforePeriod(
                    factoryId, mt.getId(), SnapshotType.PERIOD_CLOSE, startYearMonth);
            if (!snaps.isEmpty()) {
                openingSnapshots.put(mt.getId(), snaps.get(0));
            }
        }

        // 3. 对每种物料聚合期间流水
        return materials.stream()
                .map(mt -> buildLine(factoryId, mt, startDate, endDate,
                        openingSnapshots.get(mt.getId()), readMode, null))
                .collect(Collectors.toList());
    }

    // ==================== P11: 按物料大类(原料/辅料/包材)筛选 ====================

    @Override
    public List<InventoryLedgerLineDTO> getLedgerByKind(String factoryId, LocalDate startDate,
                                                         LocalDate endDate, String materialKind) {
        Objects.requireNonNull(factoryId, "factoryId required");
        Objects.requireNonNull(startDate, "startDate required");
        Objects.requireNonNull(endDate, "endDate required");

        // 1. 按 category 字段过滤物料 (null/空 = 全部, 不区分大小写)
        List<RawMaterialType> materials = materialTypeRepo.findByFactoryId(factoryId);
        if (materialKind != null && !materialKind.isBlank()) {
            final String kindFilter = materialKind.trim();
            materials = materials.stream()
                    .filter(m -> kindFilter.equalsIgnoreCase(m.getCategory()))
                    .collect(Collectors.toList());
        }

        if (materials.isEmpty()) {
            return Collections.emptyList();
        }

        // 2. 查找期初快照
        int startYearMonth = startDate.getYear() * 100 + startDate.getMonthValue();
        Map<String, InventoryLedgerSnapshot> openingSnapshots = new HashMap<>();
        for (RawMaterialType mt : materials) {
            List<InventoryLedgerSnapshot> snaps = snapshotRepo.findLatestBeforePeriod(
                    factoryId, mt.getId(), SnapshotType.PERIOD_CLOSE, startYearMonth);
            if (!snaps.isEmpty()) {
                openingSnapshots.put(mt.getId(), snaps.get(0));
            }
        }

        // 3. 聚合期间流水
        return materials.stream()
                .map(mt -> buildLine(factoryId, mt, startDate, endDate,
                        openingSnapshots.get(mt.getId()), InventoryLedgerService.LedgerReadMode.NORMAL, null))
                .collect(Collectors.toList());
    }

    @Override
    public String exportInventoryLedgerByKind(String factoryId, LocalDate startDate, LocalDate endDate,
                                               String materialKind, boolean includePrices,
                                               OutputStream out) throws Exception {
        List<InventoryLedgerLineDTO> lines = getLedgerByKind(factoryId, startDate, endDate, materialKind);

        List<List<Object>> rows = new ArrayList<>();
        rows.add(buildHeaderRow(includePrices));
        for (InventoryLedgerLineDTO line : lines) {
            rows.add(buildDataRow(line, includePrices));
        }
        appendOptionalColumns(rows, lines);

        writeRawRows(out, rows);

        String kindSuffix = (materialKind != null && !materialKind.isBlank()) ? "_" + materialKind : "";
        String fileName = String.format("%s%s_%s_%s_%s_%s.xlsx",
                ledgerLabel("file"), kindSuffix, factoryId,
                startDate.toString().replace("-", ""),
                endDate.toString().replace("-", ""),
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")));
        log.info("[P11] exportInventoryLedgerByKind: factoryId={} materialKind={} rows={} file={}",
                factoryId, materialKind, lines.size(), fileName);
        return fileName;
    }

    // ==================== End P11 ====================

    @Override
    public String exportInventoryLedger(String factoryId, LocalDate startDate, LocalDate endDate,
                                        String materialTypeId, boolean includePrices,
                                        OutputStream out) throws Exception {
        return exportInventoryLedger(factoryId, startDate, endDate, materialTypeId, includePrices, out, null);
    }

    @Override
    public String exportInventoryLedger(String factoryId, LocalDate startDate, LocalDate endDate,
                                        String materialTypeId, boolean includePrices,
                                        OutputStream out, String warehouseId) throws Exception {
        List<InventoryLedgerLineDTO> lines = warehouseId == null
                ? getLedger(factoryId, startDate, endDate, materialTypeId)
                : getWarehouseLedger(factoryId, startDate, endDate, materialTypeId, warehouseId);

        List<List<Object>> rows = new ArrayList<>();
        rows.add(buildHeaderRow(includePrices));
        for (InventoryLedgerLineDTO line : lines) {
            rows.add(buildDataRow(line, includePrices));
        }
        appendOptionalColumns(rows, lines);

        writeRawRows(out, rows);

        String fileName = String.format("%s_%s_%s_%s_%s.xlsx",
                ledgerLabel("file"), warehouseId == null ? factoryId : factoryId + "_" + warehouseId,
                startDate.toString().replace("-", ""),
                endDate.toString().replace("-", ""),
                LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")));
        log.info("[SP11] exportInventoryLedger: factoryId={} rows={} includePrices={} file={}",
                factoryId, lines.size(), includePrices, fileName);
        return fileName;
    }

    /**
     * 进销存台账表头. 数量列全角色可见; 金额列仅 includePrices=true 写入.
     *
     * <p>W8: 盘盈损数量拆分为独立两列(盘盈数量/盘损数量), 便于金蝶凭证区分借贷方向.
     * <p>#730 SP12: includePrices=true 时追加「金蝶凭证摘要参考」列,
     *   由 {@link #buildKingdeeMovementSummary} 生成各变动类型的参考摘要字符串 (用于金蝶手工对账).
     */
    private List<Object> buildHeaderRow(boolean includePrices) {
        List<Object> header = new ArrayList<>(List.of(
                ledgerLabel("materialCode"), ledgerLabel("materialName"), ledgerLabel("unit"),
                ledgerLabel("openingQty"), ledgerLabel("inboundQty"), ledgerLabel("productionQty"),
                ledgerLabel("salesQty"), ledgerLabel("transferIn"), ledgerLabel("transferOut"),
                ledgerLabel("gainQty"), ledgerLabel("lossQty"), ledgerLabel("closingQty")));
        if (includePrices) {
            header.addAll(List.of(
                    ledgerLabel("openingAmount"), ledgerLabel("inboundAmount"), ledgerLabel("outboundAmount"),
                    ledgerLabel("gainAmount"), ledgerLabel("lossAmount"), ledgerLabel("closingAmount"),
                    ledgerLabel("averagePrice"),
                    // #730 SP12: 金蝶凭证摘要参考列 (入库/领用/出货/调拨入/调拨出/盘盈/盘损)
                    ledgerLabel("kingdeeReference")));
        }
        // B669-AMT: 末列「其中客户来料数量」— 入库数量里不计本厂成本的部分 (追加在末尾, 不移动既有列)
        header.add(ledgerLabel("customerSuppliedInboundQty"));
        header.add(ledgerLabel("customerOpeningQty"));
        header.add(ledgerLabel("customerOutboundProductionQty"));
        header.add(ledgerLabel("customerOutboundSalesQty"));
        header.add(ledgerLabel("customerTransferInQty"));
        header.add(ledgerLabel("customerTransferOutQty"));
        header.add(ledgerLabel("customerStocktakeProfitQty"));
        header.add(ledgerLabel("customerStocktakeLossQty"));
        header.add(ledgerLabel("customerSampleConsumptionQty"));
        header.add(ledgerLabel("customerClosingQty"));
        return header;
    }

    /**
     * #730 SP12: 为进销存台账行生成金蝶凭证摘要参考字符串.
     * 将本期各类变动汇总成一行可粘贴到金蝶摘要字段的文本, 方便财务手工对账.
     */
    private String buildKingdeeReferenceSummary(InventoryLedgerLineDTO line) {
        List<String> parts = new ArrayList<>();
        String name = nvlStr(line.getMaterialName());
        String unit = nvlStr(line.getUnit());
        Map<String, BigDecimal> own = new LinkedHashMap<>();
        own.put("inbound", nvl(line.getInboundQty()).subtract(nvl(line.getCustomerSuppliedInboundQty())));
        own.put("production", nvl(line.getOutboundProductionQty()).subtract(nvl(line.getCustomerOutboundProductionQty())));
        own.put("sales", nvl(line.getOutboundSalesQty()).subtract(nvl(line.getCustomerOutboundSalesQty())));
        own.put("transfer_in", nvl(line.getTransferInQty()).subtract(nvl(line.getCustomerTransferInQty())));
        own.put("transfer_out", nvl(line.getTransferOutQty()).subtract(nvl(line.getCustomerTransferOutQty())));
        own.put("stocktake_profit", nvl(line.getStocktakeProfitQty()).subtract(nvl(line.getCustomerStocktakeProfitQty())));
        own.put("stocktake_loss", nvl(line.getStocktakeLossQty()).subtract(nvl(line.getCustomerStocktakeLossQty())));
        own.forEach((kind, qty) -> {
            if (qty.signum() != 0) parts.add(buildKingdeeMovementSummary(kind, null, name, qty, unit));
        });
        return parts.isEmpty() ? "" : String.join("; ", parts);
    }

    private List<Object> buildDataRow(InventoryLedgerLineDTO line, boolean includePrices) {
        if (line.isQuantityUnknown()) {
            List<Object> blank = new ArrayList<>(Collections.nCopies(buildHeaderRow(includePrices).size(), ""));
            blank.set(0, nvlStr(line.getMaterialCode()));
            blank.set(1, nvlStr(line.getMaterialName()));
            blank.set(2, nvlStr(line.getUnit()));
            return blank;
        }
        List<Object> row = new ArrayList<>(List.of(
                nvlStr(line.getMaterialCode()),
                nvlStr(line.getMaterialName()),
                nvlStr(line.getUnit()),
                qtyCell(line.getOpeningQty()),
                qtyCell(line.getInboundQty()),
                qtyCell(line.getOutboundProductionQty()),
                qtyCell(line.getOutboundSalesQty()),
                qtyCell(line.getTransferInQty()),
                qtyCell(line.getTransferOutQty()),
                qtyCell(line.getStocktakeProfitQty()),
                qtyCell(line.getStocktakeLossQty()),
                qtyCell(line.getClosingQty())));
        if (includePrices) {
            row.addAll(List.of(
                    amountCell(line.getOpeningAmount()),
                    amountCell(line.getInboundAmount()),
                    amountCell(line.getOutboundAmount()),
                    amountCell(line.getStocktakeProfitAmount()),
                    amountCell(line.getStocktakeLossAmount()),
                    amountCell(line.getClosingAmount()),
                    amountCell(line.getMovingAvgUnitPrice()),
                    // #730 SP12: 金蝶凭证摘要参考 (buildKingdeeMovementSummary 汇总)
                    buildKingdeeReferenceSummary(line)));
        }
        row.add(qtyCell(line.getCustomerSuppliedInboundQty()));
        row.add(qtyCell(line.getCustomerOpeningQty()));
        row.add(qtyCell(line.getCustomerOutboundProductionQty()));
        row.add(qtyCell(line.getCustomerOutboundSalesQty()));
        row.add(qtyCell(line.getCustomerTransferInQty()));
        row.add(qtyCell(line.getCustomerTransferOutQty()));
        row.add(qtyCell(line.getCustomerStocktakeProfitQty()));
        row.add(qtyCell(line.getCustomerStocktakeLossQty()));
        row.add(qtyCell(line.getCustomerSampleConsumptionQty()));
        row.add(qtyCell(line.getCustomerClosingQty()));
        return row;
    }

    /** 数量单元格: null → 0 (scale-6). */
    private Object qtyCell(BigDecimal v) {
        return (v == null ? ZERO : v).setScale(QTY_SCALE, RoundingMode.HALF_UP);
    }

    /** 金额单元格: 诚实显示 — 无单价时写空串 (不伪造 0). */
    private Object amountCell(BigDecimal v) {
        return v == null ? "" : v.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    }

    private String nvlStr(Object v) {
        return v == null ? "" : v.toString();
    }

    /** 期间内有抽样消耗才多出一列 (放最后), 没有就和以前的导出一样。 */
    private void appendOptionalColumns(List<List<Object>> rows, List<InventoryLedgerLineDTO> lines) {
        if (lines.stream().anyMatch(InventoryLedgerLineDTO::isQuantityUnknown)) {
            rows.get(0).add(ledgerLabel("unknownReason"));
            for (int i = 0; i < lines.size(); i++) {
                var line = lines.get(i);
                rows.get(i + 1).add(line.isQuantityUnknown() ? ledgerLabel(switch (line.getUnknownReason()) {
                    case "LEGACY_OWNERSHIP_UNKNOWN" -> "legacyOwnership";
                    case "NEGATIVE_OWN_STOCK" -> "negativeStock";
                    case "OWNERSHIP_UNRESOLVED" -> "unknownOwnership";
                    default -> "invalidReversal";
                }) : "");
            }
        }
        if (lines.stream().noneMatch(line -> line.getSampleConsumptionQty() != null)) {
            return;
        }
        rows.get(0).add(ledgerLabel("sampleQty"));
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            rows.get(i + 1).add(line.isQuantityUnknown() ? "" : qtyCell(line.getSampleConsumptionQty()));
        }
    }

    private void writeRawRows(OutputStream out, List<List<Object>> rows) {
        if (rows.isEmpty()) {
            return;
        }
        List<Object> header = rows.get(0);
        List<List<Object>> dataRows = rows.subList(1, rows.size());

        List<List<String>> head = new ArrayList<>();
        for (Object h : header) {
            head.add(List.of(h.toString()));
        }

        ExcelWriter writer = EasyExcel.write(out).head(head).build();
        WriteSheet sheet = EasyExcel.writerSheet(ledgerLabel("sheet")).build();
        writer.write(dataRows, sheet);
        writer.finish();
    }

    private static String ledgerLabel(String key) {
        return OutputMessages.render("export", RequestLocaleContext.currentLanguage(), "ledger." + key);
    }

    // Native SQL intentionally reads soft-deleted source rows hidden by Hibernate @Where.
    @Override
    public boolean hasInvalidReversalLinks(String factoryId, String materialId, String warehouseId) {
        var query = em.createNativeQuery("""
                SELECT r.id FROM material_settlement_reversals r
                WHERE r.factory_id = :fid AND r.material_type_id = :mid
                  AND (r.interim IS NULL OR r.net_posted_qty IS NULL
                    OR (r.interim = false AND NOT EXISTS (
                      SELECT 1 FROM production_settlements s
                      WHERE s.id = r.settlement_id AND s.factory_id = r.factory_id
                        AND s.production_plan_id = r.production_plan_id AND s.deleted_at IS NOT NULL
                        AND ((r.consumption_id IS NULL AND EXISTS (
                            SELECT 1 FROM production_settlement_consumptions d
                            WHERE d.id = r.detail_id AND d.settlement_id = s.id AND d.factory_id = s.factory_id
                              AND d.production_plan_id = r.production_plan_id AND d.material_batch_id = r.batch_id
                              AND d.deleted_at IS NOT NULL))
                          OR (r.detail_id IS NULL AND r.covered_qty IS NOT NULL AND EXISTS (
                            SELECT 1 FROM material_consumptions c WHERE c.id = r.consumption_id
                              AND c.factory_id = r.factory_id AND c.batch_id = r.batch_id)))
                  )))
                """ + (warehouseId == null ? "" : """
                  AND EXISTS (SELECT 1 FROM material_batches b WHERE b.factory_id = r.factory_id
                      AND b.id = r.batch_id AND b.warehouse_id = :warehouseId)
                """)).setParameter("fid", factoryId).setParameter("mid", materialId);
        if (warehouseId != null) query.setParameter("warehouseId", warehouseId);
        return !query.setMaxResults(1).getResultList().isEmpty();
    }

    private InventoryLedgerLineDTO buildLine(String factoryId, RawMaterialType mt,
                                              LocalDate start, LocalDate end,
                                              InventoryLedgerSnapshot openingSnap,
                                              InventoryLedgerService.LedgerReadMode readMode, String warehouseId) {
        try {
            if (hasInvalidReversalLinks(factoryId, mt.getId(), warehouseId)) {
                throw new UnknownBalance("INVALID_SETTLEMENT_REVERSAL");
            }
            OpeningBalance opening = warehouseId == null
                    ? resolveOpening(factoryId, mt, start, openingSnap, readMode)
                    : reconstructOpening(factoryId, mt.getId(), start, warehouseId);
            return calculatePeriod(factoryId, mt, start, end, opening, openingSnap != null, readMode, warehouseId);
        } catch (UnknownBalance e) {
            return InventoryLedgerLineDTO.builder()
                    .materialTypeId(mt.getId()).materialCode(mt.getCode()).materialName(mt.getName()).unit(mt.getUnit())
                    .quantityUnknown(true).unknownReason(e.getMessage())
                    .openingAmountUnknown(true).inboundAmountUnknown(true).build();
        }
    }

    private static final class UnknownBalance extends RuntimeException {
        UnknownBalance(String reason) { super(reason); }
    }

    private record Movement(BigDecimal production, BigDecimal sales, BigDecimal transferIn, BigDecimal transferOut,
                            BigDecimal gain, BigDecimal loss, BigDecimal sample) {
        static final Movement EMPTY = new Movement(ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, ZERO);

        BigDecimal outbound() { return production.add(sales).add(transferOut); }

        BigDecimal closing(BigDecimal opening, BigDecimal inbound) {
            return opening.add(inbound).add(transferIn).subtract(outbound()).add(gain).subtract(loss)
                    .subtract(sample).setScale(QTY_SCALE, RoundingMode.HALF_UP);
        }
    }

    private Movement movements(String factoryId, String mid, LocalDate start, LocalDate end, boolean withSnapshot,
                               LedgerReadMode mode, String warehouseId, boolean customerOnly) {
        InternalMovement internal = internalMovement(factoryId, mid, start, end.plusDays(1), warehouseId, customerOnly);
        return new Movement(
                aggregateProductionOutQty(factoryId, mid, start, end, mode, warehouseId, customerOnly).add(internal.wastage()),
                aggregateSalesOutQty(factoryId, mid, start, end),
                aggregateTransferQty(factoryId, mid, start, end, true, mode, withSnapshot, warehouseId, customerOnly)
                        .add(internal.inbound()),
                aggregateTransferQty(factoryId, mid, start, end, false, mode, withSnapshot, warehouseId, customerOnly)
                        .add(internal.outbound()),
                aggregateStocktakeProfitQty(factoryId, mid, start, end, mode, warehouseId, customerOnly),
                aggregateStocktakeLossQty(factoryId, mid, start, end, mode, warehouseId, customerOnly),
                aggregateSampleConsumptionQty(factoryId, mid, start, end, warehouseId, customerOnly));
    }

    /** A gap and a visible period use identical postings, rounding and ownership checks. */
    private InventoryLedgerLineDTO calculatePeriod(String factoryId, RawMaterialType mt, LocalDate start, LocalDate end,
                                                   OpeningBalance opening, boolean withSnapshot,
                                                   LedgerReadMode mode, String warehouseId) {
        String mid = mt.getId();
        verifyAttribution(factoryId, mid, start, end);
        BigDecimal inboundQty = aggregateInboundQty(factoryId, mid, start, end, warehouseId);
        InboundValuation inbound = aggregateInboundAmount(factoryId, mid, start, end, warehouseId);
        Movement total = movements(factoryId, mid, start, end, withSnapshot, mode, warehouseId, false);
        Movement customer = hasCustomerOwnedHistory(factoryId, mid, end)
                ? movements(factoryId, mid, start, end, withSnapshot, mode, warehouseId, true) : Movement.EMPTY;
        BigDecimal profitAmount = aggregateStocktakeProfitAmount(factoryId, mid, start, end, mode, warehouseId);
        BigDecimal lossAmount = aggregateStocktakeLossAmount(factoryId, mid, start, end, mode, warehouseId);
        boolean adjustmentUnknown = (total.gain().compareTo(customer.gain()) != 0 && profitAmount == null)
                || (total.loss().compareTo(customer.loss()) != 0 && lossAmount == null);
        BigDecimal adjustAmount = !adjustmentUnknown && (profitAmount != null || lossAmount != null)
                ? nvl(profitAmount).subtract(nvl(lossAmount)).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP) : null;
        BigDecimal closingQty = total.closing(opening.qty(), inboundQty);
        BigDecimal customerClosing = customer.closing(opening.customer(), inbound.customerQty());
        BigDecimal ownClosing = closingQty.subtract(customerClosing);
        BigDecimal ownInbound = inboundQty.subtract(inbound.customerQty());
        BigDecimal ownOutbound = total.outbound().subtract(customer.outbound());
        BigDecimal ownTransferIn = total.transferIn().subtract(customer.transferIn());
        BigDecimal ownAvailable = opening.own().add(ownInbound);
        BigDecimal availableAmount = nvl(opening.amount()).add(nvl(inbound.amount()));
        if (opening.own().signum() < 0 || nvl(opening.amount()).signum() < 0 || nvl(inbound.amount()).signum() < 0
                || opening.customer().signum() < 0 || ownClosing.signum() < 0
                || customerClosing.signum() < 0 || ownInbound.signum() < 0 || availableAmount.signum() < 0) {
            throw new UnknownBalance("NEGATIVE_OWN_STOCK");
        }

        BigDecimal closingAmount = null;
        BigDecimal movingAvgUnitPrice = null;
        BigDecimal outboundAmount = null;
        if (!opening.unknown() && !inbound.unknown() && !adjustmentUnknown && ownAvailable.signum() > 0
                && (inbound.amount() != null || opening.amount() != null)) {
            // Preserve the ledger's rounding order: price first, then each movement category.
            BigDecimal issuePrice = availableAmount.divide(ownAvailable, PRICE_SCALE, RoundingMode.HALF_UP);
            BigDecimal ownTransferOut = total.transferOut().subtract(customer.transferOut());
            closingAmount = availableAmount
                    .subtract(ownOutbound.subtract(ownTransferOut).multiply(issuePrice).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP))
                    .add(ownTransferIn.multiply(issuePrice).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP))
                    .subtract(ownTransferOut.multiply(issuePrice).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP))
                    .add(nvl(adjustAmount))
                    .setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
            if (closingAmount.signum() < 0) throw new UnknownBalance("NEGATIVE_OWN_STOCK");
            // Sampling changes physical quantity only. Depleted stock has no closing unit price.
            BigDecimal beforeSample = ownClosing.add(total.sample()).subtract(customer.sample());
            if (beforeSample.signum() > 0) {
                movingAvgUnitPrice = closingAmount.divide(beforeSample, PRICE_SCALE, RoundingMode.HALF_UP);
            }
            outboundAmount = ownOutbound.multiply(movingAvgUnitPrice != null ? movingAvgUnitPrice : issuePrice)
                    .setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        }

        return InventoryLedgerLineDTO.builder()
                .materialTypeId(mid).materialCode(mt.getCode()).materialName(mt.getName()).unit(mt.getUnit())
                .openingQty(opening.qty()).openingAmount(opening.amount()).openingAmountUnknown(opening.unknown())
                .inboundQty(inboundQty).inboundAmount(inbound.amount()).inboundAmountUnknown(inbound.unknown())
                .adjustmentAmountUnknown(adjustmentUnknown)
                .ownOpeningQty(opening.own()).ownInboundQty(ownInbound).ownOutboundQty(ownOutbound).ownClosingQty(ownClosing)
                .customerOpeningQty(opening.customer())
                .customerSuppliedInboundQty(inbound.customerQty().signum() == 0 ? null : inbound.customerQty())
                .customerOutboundProductionQty(customer.production()).customerOutboundSalesQty(customer.sales())
                .customerTransferInQty(customer.transferIn()).customerTransferOutQty(customer.transferOut())
                .customerStocktakeProfitQty(customer.gain()).customerStocktakeLossQty(customer.loss())
                .customerSampleConsumptionQty(customer.sample()).customerClosingQty(customerClosing)
                .outboundProductionQty(total.production()).outboundSalesQty(total.sales())
                .transferInQty(total.transferIn()).transferOutQty(total.transferOut())
                .adjustQty(total.gain().subtract(total.loss()).setScale(QTY_SCALE, RoundingMode.HALF_UP))
                .adjustAmount(adjustAmount).stocktakeProfitQty(total.gain()).stocktakeLossQty(total.loss())
                .sampleConsumptionQty(total.sample().signum() == 0 ? null : total.sample())
                .stocktakeProfitAmount(profitAmount).stocktakeLossAmount(lossAmount)
                .closingQty(closingQty).closingAmount(closingAmount).outboundAmount(outboundAmount)
                .movingAvgUnitPrice(movingAvgUnitPrice).build();
    }

    private record OpeningBalance(BigDecimal qty, BigDecimal customer, BigDecimal amount) {
        BigDecimal own() { return qty.subtract(customer); }
        boolean unknown() { return amount == null && own().signum() != 0; }
    }


    /**
     * 解析期初结存 = startDate 前一天(含)的真实库存状态.
     *
     * <p><b>2026-07 修复背景</b>: 修复前直接把 {@code findLatestBeforePeriod} 找到的"最近一次
     * 已结账快照"当期初, 但该查询只按 {@code year*100+month < 查询月} 匹配, 不校验快照是不是
     * "紧邻查询起点的上一期". 若紧邻的上一期还没结账(常态 — 大多数查询发生在当月未结账时),
     * 会静默跳过继续往前找更老的快照, 导致期初把中间所有未结账期的入/出/调拨/盘点流水全部
     * 丢失(F006 DDY002 实测: 2026-07-01~03 查询期初错误回退到 05-31 快照 2009.12, 真实应为
     * 06-30 结存 1166.39, 虚高 72%). 同样地, 即使快照就是紧邻上一期, 若查询起点不是月初(如
     * 06-15), 也需要把该月 06-01~06-14 的流水补进期初, 否则漏计"半个月"的流水.
     *
     * <p>修复: 快照期末(period end) 到 startDate 前一天之间若存在缺口(含部分月), 用 buildLine
     * 同一套流水聚合方法(入库/生产领用/销售出货/调拨/盘盈损)把缺口滚算进期初, 而不是静默透传
     * 一个可能已经过期的数字. 若期间记录本身缺失(数据异常), 诚实退回原始快照值(不新增虚假精度),
     * 而不是抛异常阻断整张报表.
     */
    private OpeningBalance resolveOpening(String factoryId, RawMaterialType mt, LocalDate start,
                                           InventoryLedgerSnapshot openingSnap,
                                           InventoryLedgerService.LedgerReadMode readMode) {
        String materialTypeId = mt.getId();
        if (openingSnap == null) {
            if (readMode == InventoryLedgerService.LedgerReadMode.STRICT_REPAIR) {
                throw new IllegalStateException("Strict inventory ledger read requires a period-close opening snapshot for material "
                        + materialTypeId);
            }
            // STRICT_NO_SNAPSHOT_OPENING 与 NORMAL 走同一条无快照期初 (下面这两行), 不另立公式;
            // 它只在这一处与 STRICT_REPAIR 不同, 其余来源读取同样失败即抛。
            // 从当前旧批次实物余额倒推期初，撤回起点之后已过账的领用、调出、抽样和调整。
            // 查询期结束后的扣减也在当前余额里，撤回后只重放查询期内的流水。
            return reconstructOpening(factoryId, materialTypeId, start, null);
        }

        if (readMode.isStrict()
                && openingSnap.getClosingQty() == null) {
            throw new IllegalStateException("Strict inventory ledger read requires a non-null opening quantity for material "
                    + materialTypeId);
        }

        LocalDate periodEnd = resolveSnapshotPeriodEnd(openingSnap);
        if (openingSnap.getCustomerClosingQty() == null) {
            LocalDate cutoff = periodEnd == null ? start.minusDays(1) : periodEnd;
            if (hasCustomerOwnedHistory(factoryId, materialTypeId, cutoff)) {
                throw new UnknownBalance("LEGACY_OWNERSHIP_UNKNOWN");
            }
            verifyAttribution(factoryId, materialTypeId, LocalDate.of(1, 1, 1), cutoff);
        }
        OpeningBalance base = new OpeningBalance(nvl(openingSnap.getClosingQty()),
                nvl(openingSnap.getCustomerClosingQty()), openingSnap.getClosingAmount());
        if (periodEnd == null) {
            if (readMode.isStrict()) {
                throw new IllegalStateException("Strict inventory ledger read cannot resolve the accounting period for opening snapshot "
                        + openingSnap.getId());
            }
            // 防御: 快照关联的 AccountingPeriod 找不到(测试桩或数据异常) — 无法校验缺口,
            // 退回快照原始值(不是新 bug, 是维持旧行为而非抛异常阻断整张报表)
            log.warn("[InventoryLedger] AccountingPeriod {} not found for snapshot {} (material={}) "
                            + "— cannot verify opening-balance gap, falling back to raw snapshot value",
                    openingSnap.getAccountingPeriodId(), openingSnap.getId(), materialTypeId);
            return base;
        }

        LocalDate gapStart = periodEnd.plusDays(1);
        LocalDate gapEnd = start.minusDays(1);
        if (gapStart.isAfter(gapEnd)) {
            // 快照期末紧邻查询起点 (下期第 1 天开始查询) — 无缺口, 快照值即真实期初
            return base;
        }

        // 缺口存在 (跨未结账月 和/或 查询起点非月初) — 用同口径流水聚合滚算补齐
        return rollForwardOpening(factoryId, mt, base, gapStart, gapEnd, readMode);
    }

    /** 快照所属 AccountingPeriod 的期末日期 (该月最后一天); 期间记录缺失时返回 null. */
    private LocalDate resolveSnapshotPeriodEnd(InventoryLedgerSnapshot snap) {
        if (snap.getAccountingPeriodId() == null) {
            return null;
        }
        return accountingPeriodRepo.findById(snap.getAccountingPeriodId())
                .map(p -> YearMonth.of(p.getYear(), p.getMonth()).atEndOfMonth())
                .orElse(null);
    }

    // Alias and path arguments below are fixed query fragments, never request parameters.
    // Unordered gift/other notices use the same source code as customer arrivals.
    // Require positive same-factory evidence to make that exception to the legacy source rule.
    private static String customerSql(String alias) {
        return """
                (COALESCE(%1$s.ownership = 'CUSTOMER_OWNED', false)
                 OR (COALESCE(%1$s.source_doc_type IN %2$s, false) AND NOT EXISTS (
                    SELECT 1 FROM customer_material_arrival_notices n
                    WHERE %1$s.source_doc_type = 'CUSTOMER_MATERIAL_ARRIVAL'
                      AND n.id = %1$s.source_doc_id AND n.factory_id = %1$s.factory_id
                      AND n.inbound_reason IN ('GIFT','OTHER') AND n.deleted_at IS NULL)))
                """.formatted(alias, CUSTOMER_DOCS);
    }

    private static String customerHql(String alias, String owner, String docs) {
        return """
                ((%1$s.ownership IS NOT NULL AND %1$s.ownership = %2$s)
                 OR (%1$s.sourceDocType IS NOT NULL AND %1$s.sourceDocType IN %3$s AND NOT EXISTS (
                    SELECT n.id FROM CustomerMaterialArrivalNotice n
                    WHERE %1$s.sourceDocType = 'CUSTOMER_MATERIAL_ARRIVAL'
                      AND n.id = %1$s.sourceDocId AND n.factoryId = %1$s.factoryId
                      AND n.reason IN (com.cretas.aims.entity.enums.UnorderedInboundReason.GIFT,
                                       com.cretas.aims.entity.enums.UnorderedInboundReason.OTHER)
                      AND n.deletedAt IS NULL)))
                """.formatted(alias, owner, docs);
    }

    private static String customerBatch(String path) {
        return " EXISTS (SELECT cb.id FROM MaterialBatch cb WHERE cb.factoryId = :fid AND cb.materialTypeId = :mid"
                + " AND cb.id = " + path + " AND " + customerHql("cb",
                "com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED", CUSTOMER_DOCS) + ") ";
    }

    private static String customerFilter(boolean customerOnly, String path) {
        return customerOnly ? " AND " + customerBatch(path) : "";
    }

    // A cancelled receipt or workshop batch is absent only if its source was also deleted and no posting
    // in the interval still relies on that batch. A missing notice is not proof of cancellation.
    private static final String CANCELLED_RECEIPT = """
            (b.deleted_at IS NOT NULL AND CASE b.source_doc_type
               WHEN 'CUSTOMER_MATERIAL_ARRIVAL' THEN EXISTS (
                   SELECT 1 FROM customer_material_arrival_notices n
                   WHERE n.factory_id = b.factory_id AND n.id = b.source_doc_id AND n.deleted_at IS NOT NULL)
               WHEN 'SALES_ORDER_CUSTOMER_SUPPLIED' THEN EXISTS (
                   SELECT 1 FROM sales_order_supplied_material_requirements q
                   JOIN sales_orders s ON s.id = q.sales_order_id AND s.factory_id = q.factory_id
                   WHERE q.factory_id = b.factory_id AND q.id = b.source_doc_id AND q.material_type_id = b.material_type_id
                     AND q.deleted_at IS NOT NULL AND s.deleted_at IS NOT NULL)
               WHEN 'MATERIAL_REQUISITION' THEN EXISTS (
                   SELECT 1 FROM factory_material_requisitions r
                   WHERE r.factory_id = b.factory_id AND r.id = b.source_doc_id AND r.deleted_at IS NOT NULL
                     AND b.ownership = 'CUSTOMER_OWNED')
               ELSE false END
             AND NOT EXISTS (
                 SELECT 1 FROM factory_material_requisitions r
                 JOIN factory_material_requisition_items i ON i.requisition_id = r.id AND i.deleted_at IS NULL
                 WHERE r.factory_id = b.factory_id AND r.deleted_at IS NULL AND i.material_type_id = b.material_type_id
                   AND r.transferred_at >= :fromTime AND r.transferred_at < :untilTime
                   AND EXISTS (SELECT 1 FROM jsonb_array_elements(
                       CASE WHEN jsonb_typeof(i.batch_numbers) = 'array' THEN i.batch_numbers ELSE '[]' END) a
                       WHERE b.id IN (a->>'batchId', a->>'materialBatchId', a->>'id', a->>'workshopBatchId')))
             AND NOT EXISTS (SELECT 1 FROM postings p WHERE p.batch_id = b.id)
             AND NOT EXISTS (SELECT 1 FROM material_batch_adjustments a
                         WHERE a.material_batch_id = b.id AND a.deleted_at IS NULL
                           AND a.adjustment_time >= :fromTime AND a.adjustment_time < :untilTime)
             AND NOT EXISTS (SELECT 1 FROM material_consumptions c
                         WHERE c.factory_id = b.factory_id AND c.batch_id = b.id AND c.deleted_at IS NULL
                           AND (c.material_type_id IS NULL OR c.source_type = 'TRANSFER_IN')
                           AND COALESCE(c.interim_settled_at,c.consumed_at,c.consumption_time) >= :fromTime
                           AND COALESCE(c.interim_settled_at,c.consumed_at,c.consumption_time) < :untilTime)
             AND NOT EXISTS (SELECT 1 FROM warehouse_transfer_movements w
                         WHERE w.factory_id = b.factory_id AND b.id IN (w.source_batch_id,w.target_batch_id)
                           AND w.deleted_at IS NULL AND w.created_at >= :fromTime AND w.created_at < :untilTime)
             AND NOT EXISTS (SELECT 1 FROM internal_transfer_items i JOIN internal_transfers t ON t.id = i.transfer_id
                         WHERE i.deleted_at IS NULL AND t.deleted_at IS NULL
                           AND t.status IN ('SHIPPED','RECEIVED','CONFIRMED')
                           AND ((t.source_factory_id = b.factory_id AND i.source_batch_id = b.id
                                 AND COALESCE(t.shipped_at,t.confirmed_at,t.transfer_date) >= :fromTime
                                 AND COALESCE(t.shipped_at,t.confirmed_at,t.transfer_date) < :untilTime)
                             OR (t.target_factory_id = b.factory_id AND i.target_batch_id = b.id
                                 AND COALESCE(t.received_at,t.confirmed_at,t.transfer_date) >= :fromTime
                                 AND COALESCE(t.received_at,t.confirmed_at,t.transfer_date) < :untilTime))))
            """;

    @Override
    public boolean hasCustomerOwnedHistory(String factoryId, String materialId, LocalDate endInclusive) {
        return !em.createNativeQuery(POSTINGS + """
                SELECT b.id FROM material_batches b WHERE b.factory_id = :fid AND b.material_type_id = :mid
                  AND b.inbound_date < :untilTime AND
                """ + customerSql("b") + " AND NOT " + CANCELLED_RECEIPT)
                .setParameter("fid", factoryId).setParameter("mid", materialId)
                .setParameter("fromTime", LocalDate.of(1, 1, 1).atStartOfDay())
                .setParameter("untilTime", endInclusive.plusDays(1).atStartOfDay())
                .setMaxResults(1).getResultList().isEmpty();
    }

    private static final String POSTINGS = """
                WITH postings AS (
                    SELECT c.batch_id AS batch_id, c.source_type = 'TRANSFER_OUT' AS transfer FROM material_consumptions c
                    WHERE c.factory_id = :fid AND c.material_type_id = :mid AND c.deleted_at IS NULL
                      AND c.source_type IS DISTINCT FROM 'TRANSFER_IN'
                      AND (CASE WHEN c.source_type IN %s THEN c.interim_settled_at
                                WHEN c.source_type IN ('PRODUCTION_ISSUE','MANUAL_ISSUE','TRANSFER_OUT')
                                    THEN COALESCE(c.consumed_at,c.consumption_time)
                                ELSE COALESCE(c.interim_settled_at,c.consumed_at) END) >= :fromTime
                      AND (CASE WHEN c.source_type IN %s THEN c.interim_settled_at
                                WHEN c.source_type IN ('PRODUCTION_ISSUE','MANUAL_ISSUE','TRANSFER_OUT')
                                    THEN COALESCE(c.consumed_at,c.consumption_time)
                                ELSE COALESCE(c.interim_settled_at,c.consumed_at) END) < :untilTime
                    UNION ALL
                    SELECT l.material_batch_id, false FROM production_settlement_consumptions l
                    JOIN production_settlements s ON s.id = l.settlement_id AND s.factory_id = l.factory_id
                      AND s.production_plan_id = l.production_plan_id
                    WHERE l.factory_id = :fid AND l.material_type_id = :mid AND l.source_type <> 'SEMI_FINISHED'
                      AND l.quantity > 0 AND l.deleted_at IS NULL AND s.deleted_at IS NULL
                      AND s.settled_at >= :fromTime AND s.settled_at < :untilTime
                    UNION ALL
                    SELECT r.batch_id, false FROM material_settlement_reversals r
                    WHERE r.factory_id = :fid AND r.material_type_id = :mid
                      AND r.reversed_at >= :fromTime AND r.posted_at < :untilTime
                    UNION ALL
                    SELECT m.stock_id, false FROM qc_sample_stock_movements m
                    WHERE m.factory_id = :fid AND m.material_type_id = :mid AND m.deleted_at IS NULL
                      AND m.stock_type = 'MATERIAL_BATCH' AND m.occurred_at >= :fromTime AND m.occurred_at < :untilTime
                    UNION ALL
                    SELECT w.source_batch_id, false FROM warehouse_transfer_movements w
                    JOIN internal_transfer_items i ON i.id = w.transfer_item_id AND i.deleted_at IS NULL
                    WHERE w.factory_id = :fid AND i.material_type_id = :mid AND w.kind = 'DISPATCH'
                      AND w.deleted_at IS NULL AND w.created_at >= :fromTime AND w.created_at < :untilTime
                )
                """.formatted(REPORT_SOURCES, REPORT_SOURCES);

    /** Check the source side before any ownership join can silently drop an orphan. */
    private void verifyAttribution(String factoryId, String mid, LocalDate start, LocalDate end) {
        var missing = em.createNativeQuery(POSTINGS + """
                SELECT 1 FROM postings p WHERE NOT EXISTS (
                    SELECT 1 FROM material_batches b WHERE b.factory_id = :fid AND b.material_type_id = :mid
                      AND b.id = p.batch_id AND (b.deleted_at IS NULL OR (p.transfer
                        AND (b.ownership = 'COMPANY_OWNED' OR b.source_doc_type IN ('OPENING','PURCHASE_RECEIVE','FREE_GIFT'))
                        AND NOT %s)))
                UNION ALL
                SELECT 1 FROM material_batches b
                WHERE b.factory_id = :fid AND b.material_type_id = :mid
                  AND b.inbound_date < :untilTime
                  AND ((b.ownership IS NULL AND COALESCE(b.source_doc_type, '') NOT IN
                          ('OPENING','PURCHASE_RECEIVE','FREE_GIFT','CUSTOMER_MATERIAL_ARRIVAL','SALES_ORDER_CUSTOMER_SUPPLIED'))
                    OR (b.source_doc_type = 'CUSTOMER_MATERIAL_ARRIVAL' AND b.source_doc_id IS NOT NULL
                        AND NOT EXISTS (SELECT 1 FROM customer_material_arrival_notices n
                          WHERE n.id = b.source_doc_id AND n.factory_id = b.factory_id AND n.deleted_at IS NULL
                            AND ((n.inbound_reason IN ('GIFT','OTHER') AND b.ownership = 'COMPANY_OWNED')
                              OR (n.inbound_reason = 'CUSTOMER_MATERIAL' AND b.ownership IS DISTINCT FROM 'COMPANY_OWNED')))))
                  AND NOT %s
                """.formatted(customerSql("b"), CANCELLED_RECEIPT))
                .setParameter("fid", factoryId).setParameter("mid", mid)
                .setParameter("fromTime", start.atStartOfDay()).setParameter("untilTime", end.plusDays(1).atStartOfDay())
                .setMaxResults(1).getResultList();
        if (!missing.isEmpty()) throw new UnknownBalance("OWNERSHIP_UNRESOLVED");
    }

    private OpeningBalance reconstructOpening(String factoryId, String mid, LocalDate start, String warehouseId) {
        assertLegacyTransfersReconstructable(factoryId, mid, start);
        BigDecimal qty = aggregateBatchQtyBefore(factoryId, mid, start, warehouseId, false);
        BigDecimal customer = hasCustomerOwnedHistory(factoryId, mid, start.minusDays(1))
                ? aggregateBatchQtyBefore(factoryId, mid, start, warehouseId, true) : ZERO;
        return new OpeningBalance(qty, customer, null);
    }

    private OpeningBalance rollForwardOpening(String factoryId, RawMaterialType mt, OpeningBalance opening,
                                               LocalDate gapStart, LocalDate gapEnd, LedgerReadMode mode) {
        var line = calculatePeriod(factoryId, mt, gapStart, gapEnd, opening, true, mode, null);
        return new OpeningBalance(line.getClosingQty(), line.getCustomerClosingQty(), line.getClosingAmount());
    }


    // ========================= 聚合查询 =========================

    private Query scopedQuery(String hql, String warehouseId, String predicate) {
        return scopedQuery(hql, warehouseId, predicate, "");
    }

    private Query scopedQuery(String hql, String warehouseId, String predicate, String suffix) {
        if (warehouseId == null) return em.createQuery(hql + suffix);
        return em.createQuery(hql + " AND " + predicate + suffix).setParameter("warehouseId", warehouseId);
    }

    @SuppressWarnings("unchecked")
    private BigDecimal aggregateBatchQtyBefore(String factoryId, String materialTypeId, LocalDate before, String warehouseId, boolean customerOnly) {
        List<Object> result = scopedQuery("""
                SELECT COALESCE(SUM(b.receiptQuantity - b.usedQuantity + COALESCE((
                    SELECT SUM(c.quantity - (%s)) FROM MaterialConsumption c
                    WHERE c.factoryId = b.factoryId AND c.batchId = b.id
                      AND ((c.sourceType = 'TRANSFER_OUT'
                            AND COALESCE(c.consumedAt, c.consumptionTime) >= :beforeTime)
                        OR (%s AND (c.materialTypeId IS NULL OR c.materialTypeId = b.materialTypeId)
                            AND %s >= :beforeTime))
                      AND c.deletedAt IS NULL
                ), 0) + COALESCE((
                    SELECT SUM(%s) %s
                      AND s.factoryId = b.factoryId AND l.materialBatchId = b.id
                      AND b.productTypeId IS NULL AND b.byproductSourceReportId IS NULL
                      AND s.settledAt >= :beforeTime
                ), 0) + COALESCE((
                    SELECT SUM(
                        CASE WHEN r.postedAt >= :beforeTime THEN r.netPostedQty ELSE 0 END
                        - CASE WHEN r.reversedAt >= :beforeTime THEN r.restoredQty ELSE 0 END)
                    FROM MaterialSettlementReversal r
                    WHERE r.factoryId = b.factoryId AND r.materialTypeId = b.materialTypeId AND r.batchId = b.id
                      AND r.reversedAt >= :beforeTime
                ), 0) + COALESCE((
                    SELECT SUM(m.quantity) FROM WarehouseTransferMovement m, InternalTransferItem i, InternalTransfer t
                    WHERE m.sourceBatchId = b.id AND m.factoryId = b.factoryId AND m.kind = 'DISPATCH'
                      AND m.createdAt >= :beforeTime AND m.transferItemId = i.id AND m.transferId = t.id
                      AND i.transferId = t.id AND t.sourceFactoryId = m.factoryId
                      AND t.status IN ('SHIPPED', 'RECEIVED', 'CONFIRMED')
                      AND i.materialTypeId = b.materialTypeId AND i.deletedAt IS NULL AND t.deletedAt IS NULL
                      AND m.deletedAt IS NULL
                      AND NOT EXISTS (SELECT c.id FROM MaterialConsumption c
                        WHERE c.factoryId = b.factoryId AND c.batchId = b.id AND c.sourceType = 'TRANSFER_OUT'
                          AND c.notes = CONCAT('调拨出库 ', t.transferNumber) AND c.deletedAt IS NULL)
                ), 0) - COALESCE((
                    SELECT SUM(m.quantity) FROM QcSampleStockMovement m
                    WHERE m.factoryId = b.factoryId AND m.stockId = b.id
                      AND m.stockType = :materialStockType
                      AND m.occurredAt >= :beforeTime AND m.deletedAt IS NULL
                ), 0) - COALESCE((
                    SELECT SUM(CASE WHEN LOWER(a.adjustmentType) IN ('loss','damage','decrease')
                                    THEN -ABS(a.adjustmentQuantity) ELSE a.adjustmentQuantity END)
                    FROM MaterialBatchAdjustment a
                    WHERE a.materialBatchId = b.id AND a.adjustmentTime >= :beforeTime AND a.deletedAt IS NULL
                ), 0)), 0)
                FROM MaterialBatch b
                WHERE b.factoryId = :fid AND b.materialTypeId = :mid
                  AND b.receiptDate < :before AND b.deletedAt IS NULL
                """.formatted(COVERED_REPORT_QTY, PRODUCTION_POSTING, POSTED_AT, NET_FORMAL_QTY,
                        FORMAL_SETTLEMENT_LINES) + customerFilter(customerOnly, "b.id"), warehouseId,
                        "b.warehouseId = :warehouseId")
                .setParameter("fid", factoryId)
                .setParameter("mid", materialTypeId)
                .setParameter("before", before)
                .setParameter("beforeTime", before.atStartOfDay())
                .setParameter("materialStockType", com.cretas.aims.entity.quality.QcSampleConsumption.StockType.MATERIAL_BATCH)
                .getResultList();
        BigDecimal balance = result.isEmpty() ? ZERO : toBD(result.get(0));
        return balance.add(internalMovement(factoryId, materialTypeId, before, LocalDate.of(9999, 12, 31),
                warehouseId, customerOnly).openingUndo());
    }

    @SuppressWarnings("unchecked")
    private BigDecimal aggregateInboundQty(String factoryId, String materialTypeId,
                                            LocalDate start, LocalDate end, String warehouseId) {
        List<Object> result = scopedQuery(
                "SELECT COALESCE(SUM(i.receivedQuantity), 0) " +
                "FROM PurchaseReceiveItem i JOIN i.receiveRecord r " +
                "WHERE r.factoryId = :fid AND i.materialTypeId = :mid " +
                "  AND r.receiveDate BETWEEN :start AND :end " +
                "  AND r.status = :receiveStatus " +
                "  AND r.deletedAt IS NULL AND i.deletedAt IS NULL", warehouseId,
                        "(r.warehouseId = :warehouseId OR (r.warehouseId IS NULL AND EXISTS (SELECT wb.id FROM MaterialBatch wb WHERE wb.id = i.materialBatchId AND wb.factoryId = r.factoryId AND wb.warehouseId = :warehouseId)))")
                .setParameter("fid", factoryId)
                .setParameter("mid", materialTypeId)
                .setParameter("start", start)
                .setParameter("end", end)
                .setParameter("receiveStatus", PurchaseReceiveStatus.CONFIRMED)
                .getResultList();
        BigDecimal purchaseQty = result.isEmpty() ? ZERO : toBD(result.get(0));
        List<?> unknownGifts = scopedQuery(
                "SELECT COUNT(b) FROM MaterialBatch b WHERE b.factoryId = :fid AND b.materialTypeId = :mid "
                        + "AND b.receiptDate BETWEEN :start AND :end AND b.sourceDocType = 'FREE_GIFT' "
                        + "AND b.originalReceiptQuantity IS NULL AND b.deletedAt IS NULL", warehouseId,
                        "b.warehouseId = :warehouseId")
                .setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("start", start).setParameter("end", end).getResultList();
        if (!unknownGifts.isEmpty() && toBD(unknownGifts.get(0)).signum() > 0) {
            throw new BusinessException(409, "该期间存在原始入库数量未知的历史赠品，台账结果不完整，无法可靠计算")
                    .withCode("INVENTORY_LEDGER_GIFT_INCOMPLETE")
                    .withHint("请核对赠品原始入库凭据并联系管理员处理，勿将当前批次余额当作原始入库量");
        }
        List<Object> receipts = scopedQuery("""
                SELECT COALESCE(SUM(CASE WHEN b.sourceDocType = 'FREE_GIFT' THEN b.originalReceiptQuantity
                    ELSE COALESCE(b.originalReceiptQuantity, b.receiptQuantity - COALESCE((
                        SELECT SUM(a.quantityAfter - a.quantityBefore) FROM MaterialBatchAdjustment a
                        WHERE a.materialBatchId = b.id AND a.deletedAt IS NULL
                          AND LOWER(a.adjustmentType) IN ('increase', 'decrease', 'stocktake')
                    ), 0)) END), 0)
                FROM MaterialBatch b WHERE b.factoryId = :fid AND b.materialTypeId = :mid
                  AND b.receiptDate BETWEEN :start AND :end AND b.deletedAt IS NULL
                  AND (b.sourceDocType = 'FREE_GIFT' OR (
                    (b.sourceDocType = 'OPENING' OR b.sourceDocType IN :customerSources)
                    AND b.productTypeId IS NULL AND b.byproductSourceReportId IS NULL))
                """, warehouseId,
                        "b.warehouseId = :warehouseId")
                .setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("customerSources", InventoryInboundSummaryService.CUSTOMER_MATERIAL_SOURCES)
                .setParameter("start", start).setParameter("end", end).getResultList();
        return purchaseQty.add(receipts.isEmpty() ? ZERO : toBD(receipts.get(0)));
    }

    @SuppressWarnings("unchecked")
    private InboundValuation aggregateInboundAmount(String factoryId, String materialTypeId,
                                               LocalDate start, LocalDate end, String warehouseId) {
        List<Object[]> result = scopedQuery(
                "SELECT SUM(i.receivedQuantity * i.unitPrice), COUNT(i) - COUNT(i.unitPrice) " +
                "FROM PurchaseReceiveItem i JOIN i.receiveRecord r " +
                "WHERE r.factoryId = :fid AND i.materialTypeId = :mid " +
                "  AND r.receiveDate BETWEEN :start AND :end " +
                "  AND r.status = :receiveStatus " +
                "  AND r.deletedAt IS NULL AND i.deletedAt IS NULL" + " AND NOT " + customerBatch("i.materialBatchId"), warehouseId,
                        "(r.warehouseId = :warehouseId OR (r.warehouseId IS NULL AND EXISTS (SELECT wb.id FROM MaterialBatch wb WHERE wb.id = i.materialBatchId AND wb.factoryId = r.factoryId AND wb.warehouseId = :warehouseId)))")
                .setParameter("fid", factoryId)
                .setParameter("mid", materialTypeId)
                .setParameter("start", start)
                .setParameter("end", end)
                .setParameter("receiveStatus", PurchaseReceiveStatus.CONFIRMED)
                .getResultList();
        Object val = result.isEmpty() ? null : result.get(0)[0];
        boolean purchasePriceUnknown = !result.isEmpty() && toBD(result.get(0)[1]).signum() > 0;
        BigDecimal purchaseAmount = val == null ? null : toBD(val).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        List<Object[]> gifts = scopedQuery(
                "SELECT SUM(b.originalReceiptQuantity * b.unitPrice), COUNT(b) - COUNT(b.unitPrice) FROM MaterialBatch b "
                        + "WHERE b.factoryId = :fid AND b.materialTypeId = :mid "
                        + "AND b.receiptDate BETWEEN :start AND :end "
                        + "AND b.sourceDocType = 'FREE_GIFT' AND b.deletedAt IS NULL" + " AND NOT " + customerBatch("b.id"), warehouseId,
                        "b.warehouseId = :warehouseId")
                .setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("start", start).setParameter("end", end).getResultList();
        Object giftVal = gifts.isEmpty() ? null : gifts.get(0)[0];
        boolean giftPriceUnknown = !gifts.isEmpty() && toBD(gifts.get(0)[1]).signum() > 0;
        // B669-AMT: 期内 OPENING 建批与客户来料已计入入库数量 (B669), 金额同口径:
        //   本厂 OPENING 批 = 批次入库单价 × 原始入库量 (与入库数量同一表达式);
        //   客户来料 (客户来料登记 / 销售订单客户供料 / 归属客户自有) 不计本厂采购成本, 只报数量
        //   (沿用 OrderCostBreakdownDTO.customerSuppliedItems 客供口径: 已知不计成本, 不是「不知道」);
        //   本厂 OPENING 批缺单价 = 金额未知 → 整行入库金额 null (「—」), 不当 0.
        List<Object[]> openingRows = scopedQuery("""
                SELECT COALESCE(SUM(CASE WHEN %1$s THEN %2$s ELSE 0 END), 0),
                       SUM(CASE WHEN NOT (%1$s) AND b.unitPrice IS NOT NULL THEN %2$s * b.unitPrice ELSE 0 END),
                       COALESCE(SUM(CASE WHEN NOT (%1$s) AND b.unitPrice IS NULL THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN NOT (%1$s) THEN 1 ELSE 0 END), 0)
                FROM MaterialBatch b WHERE b.factoryId = :fid AND b.materialTypeId = :mid
                  AND b.receiptDate BETWEEN :start AND :end AND b.deletedAt IS NULL
                  AND (b.sourceDocType = 'OPENING' OR b.sourceDocType IN :customerSources)
                  AND b.productTypeId IS NULL AND b.byproductSourceReportId IS NULL
                """.formatted(CUSTOMER_SUPPLIED_BATCH, OPENING_RECEIPT_QTY), warehouseId,
                        "b.warehouseId = :warehouseId")
                .setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("customerSources", InventoryInboundSummaryService.CUSTOMER_MATERIAL_SOURCES)
                .setParameter("customerOwned", com.cretas.aims.entity.enums.InventoryOwnership.CUSTOMER_OWNED)
                .setParameter("start", start).setParameter("end", end).getResultList();
        Object[] opening = openingRows.isEmpty() ? new Object[]{ZERO, null, ZERO, ZERO} : openingRows.get(0);
        BigDecimal customerQty = opening[0] == null ? ZERO : toBD(opening[0]).setScale(QTY_SCALE, RoundingMode.HALF_UP);
        if (hasCustomerOwnedHistory(factoryId, materialTypeId, end)) {
            // A linked customer batch also overrides nominal purchase or gift pricing.
            BigDecimal customerPurchase = toBD(scopedQuery("""
                    SELECT SUM(i.receivedQuantity) FROM PurchaseReceiveItem i JOIN i.receiveRecord r
                    WHERE r.factoryId = :fid AND i.materialTypeId = :mid AND r.receiveDate BETWEEN :start AND :end
                      AND r.status = :receiveStatus AND r.deletedAt IS NULL AND i.deletedAt IS NULL
                    """ + customerFilter(true, "i.materialBatchId"), warehouseId,
                    "(r.warehouseId = :warehouseId OR (r.warehouseId IS NULL AND EXISTS (SELECT wb.id FROM MaterialBatch wb WHERE wb.id = i.materialBatchId AND wb.factoryId = r.factoryId AND wb.warehouseId = :warehouseId)))")
                    .setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                    .setParameter("start", start).setParameter("end", end)
                    .setParameter("receiveStatus", PurchaseReceiveStatus.CONFIRMED).getSingleResult());
            BigDecimal customerGift = toBD(scopedQuery("""
                    SELECT SUM(b.originalReceiptQuantity) FROM MaterialBatch b WHERE b.factoryId = :fid
                      AND b.materialTypeId = :mid AND b.receiptDate BETWEEN :start AND :end
                      AND b.sourceDocType = 'FREE_GIFT' AND b.deletedAt IS NULL
                    """ + customerFilter(true, "b.id"), warehouseId, "b.warehouseId = :warehouseId")
                    .setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                    .setParameter("start", start).setParameter("end", end).getSingleResult());
            customerQty = customerQty.add(customerPurchase).add(customerGift);
        }
        boolean openingPriceUnknown = opening[2] != null && toBD(opening[2]).signum() > 0;
        boolean hasCompanyOpening = opening[3] != null && toBD(opening[3]).signum() > 0;
        BigDecimal openingAmount = opening[1] == null ? ZERO : toBD(opening[1]);
        BigDecimal giftAmount = giftVal == null ? ZERO : toBD(giftVal);
        if (openingPriceUnknown || purchasePriceUnknown || giftPriceUnknown) {
            return new InboundValuation(null, true, customerQty);
        }
        if (purchaseAmount == null && giftVal == null && !hasCompanyOpening) {
            return new InboundValuation(null, false, customerQty);
        }
        return new InboundValuation((purchaseAmount == null ? ZERO : purchaseAmount).add(giftAmount)
                .add(openingAmount).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP), false, customerQty);
    }

    /**
     * 入库计价结果. amount null = 无价或未知; unknown = 有本厂入库批缺单价 (金额不可信, 期末/出库/均价一并 null);
     * customerQty = 入库数量里的客户来料部分 (金额不计本厂成本; 不参与本厂计价, 见 B669-AMT r2).
     */
    private record InboundValuation(BigDecimal amount, boolean unknown, BigDecimal customerQty) {
    }

    /** A null ownership value on an OPENING must not turn NOT(customer) into SQL NULL. */
    private static final String CUSTOMER_SUPPLIED_BATCH = customerHql("b", ":customerOwned", ":customerSources");

    /** OPENING/客户来料批的原始入库量 — 与 aggregateInboundQty 的数量表达式一致. */
    private static final String OPENING_RECEIPT_QTY = """
            COALESCE(b.originalReceiptQuantity, b.receiptQuantity - COALESCE((
                SELECT SUM(a.quantityAfter - a.quantityBefore) FROM MaterialBatchAdjustment a
                WHERE a.materialBatchId = b.id AND a.deletedAt IS NULL
                  AND LOWER(a.adjustmentType) IN ('increase', 'decrease', 'stocktake')
            ), 0))""";

    @SuppressWarnings("unchecked")
    private BigDecimal aggregateProductionOutQty(String factoryId, String materialTypeId,
                                                  LocalDate start, LocalDate end,
                                                  InventoryLedgerService.LedgerReadMode readMode, String warehouseId, boolean customerOnly) {
        // 调拨按调拨单明细汇总，排除重复留痕的调拨流水。历史领料允许 sourceType 为空。
        try {
            List<Object> result = scopedQuery(
                    """
                    SELECT COALESCE(SUM(c.quantity), 0) + COALESCE((
                        SELECT SUM(
                            CASE WHEN r.postedAt >= :start AND r.postedAt < :end
                                 THEN r.netPostedQty ELSE 0 END
                            - CASE WHEN r.reversedAt >= :start AND r.reversedAt < :end THEN r.restoredQty ELSE 0 END)
                        FROM MaterialSettlementReversal r
                        WHERE r.factoryId = :fid AND r.materialTypeId = :mid
                          AND r.reversedAt >= :start AND r.postedAt < :end
                    """ + customerFilter(customerOnly, "r.batchId") + (warehouseId == null ? "" : """
                          AND EXISTS (SELECT rb.id FROM MaterialBatch rb
                            WHERE rb.id = r.batchId AND rb.factoryId = r.factoryId AND rb.warehouseId = :warehouseId)
                    """) + "), 0) + COALESCE((SELECT SUM(" + NET_FORMAL_QTY + ") " + FORMAL_SETTLEMENT_LINES + """
                          AND s.factoryId = :fid AND s.settledAt >= :start AND s.settledAt < :end
                          AND EXISTS (SELECT b.id FROM MaterialBatch b
                            WHERE b.id = l.materialBatchId AND b.factoryId = s.factoryId
                              AND b.materialTypeId = :mid AND b.productTypeId IS NULL
                              AND b.byproductSourceReportId IS NULL
                    """ + customerFilter(customerOnly, "b.id") + (warehouseId == null ? "" : " AND b.warehouseId = :warehouseId") + ")), 0) " +
                    "- COALESCE(SUM(" + COVERED_REPORT_QTY + "), 0) FROM MaterialConsumption c " +
                    "WHERE c.factoryId = :fid AND (c.materialTypeId = :mid OR (c.materialTypeId IS NULL AND EXISTS "
                    + "(SELECT b.id FROM MaterialBatch b WHERE b.id = c.batchId AND b.factoryId = c.factoryId AND b.materialTypeId = :mid))) "
                    + " AND " + PRODUCTION_POSTING
                    + " AND " + POSTED_AT + " >= :start AND " + POSTED_AT + " < :end " +
                    "  AND c.deletedAt IS NULL" + customerFilter(customerOnly, "c.batchId"), warehouseId,
                        "EXISTS (SELECT wb.id FROM MaterialBatch wb WHERE wb.id = c.batchId AND wb.factoryId = c.factoryId AND wb.warehouseId = :warehouseId)")
                    .setParameter("fid", factoryId)
                    .setParameter("mid", materialTypeId)
                    .setParameter("start", start.atStartOfDay())
                    .setParameter("end", end.plusDays(1).atStartOfDay())
                    .getResultList();
            return result.isEmpty() ? ZERO : toBD(result.get(0));
        } catch (Exception e) {
            if (!readMode.isStrict()) throw new IllegalStateException("Ledger production query failed", e);
            throw new IllegalStateException("Strict inventory ledger read failed for production consumption", e);
        }
    }

    /** Old transfers predate consumption tracing; do not count a traced or staged transfer twice. */
    @SuppressWarnings("unchecked")
    private BigDecimal legacyTransferOut(String factoryId, String materialTypeId, LocalDate start, LocalDate end, String warehouseId) {
        List<Object[]> result = scopedQuery("""
                SELECT COALESCE(SUM(i.quantity), 0), i.sourceBatchId FROM InternalTransferItem i JOIN i.transfer t
                WHERE t.sourceFactoryId = :fid AND i.materialTypeId = :mid
                  AND i.itemType IN ('RAW_MATERIAL', 'PACKAGING_MATERIAL') AND t.status = 'CONFIRMED'
                  AND ((t.shippedAt IS NOT NULL AND t.shippedAt >= :startTime AND t.shippedAt < :endTime)
                    OR (t.shippedAt IS NULL AND t.confirmedAt IS NOT NULL AND t.confirmedAt >= :startTime AND t.confirmedAt < :endTime)
                    OR (t.shippedAt IS NULL AND t.confirmedAt IS NULL AND t.transferDate BETWEEN :start AND :end))
                  AND i.deletedAt IS NULL AND t.deletedAt IS NULL
                  AND NOT EXISTS (SELECT c.id FROM MaterialConsumption c
                    WHERE c.factoryId = t.sourceFactoryId AND (c.materialTypeId = i.materialTypeId OR (c.materialTypeId IS NULL AND EXISTS
                        (SELECT b.id FROM MaterialBatch b WHERE b.id = c.batchId AND b.factoryId = c.factoryId
                          AND b.materialTypeId = i.materialTypeId)))
                      AND c.sourceType = 'TRANSFER_OUT' AND c.notes = CONCAT('调拨出库 ', t.transferNumber)
                      AND c.deletedAt IS NULL)
                  AND NOT EXISTS (SELECT m.id FROM WarehouseTransferMovement m
                    WHERE m.factoryId = t.sourceFactoryId AND m.transferItemId = i.id
                      AND m.kind = 'DISPATCH' AND m.deletedAt IS NULL)
                """, warehouseId,
                        "(t.sourceWarehouseId = :warehouseId OR (t.sourceWarehouseId IS NULL AND EXISTS (SELECT wb.id FROM MaterialBatch wb WHERE wb.id = i.sourceBatchId AND wb.factoryId = t.sourceFactoryId AND wb.warehouseId = :warehouseId)))", " GROUP BY i.sourceBatchId")
                .setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("start", start).setParameter("end", end)
                .setParameter("startTime", start.atStartOfDay()).setParameter("endTime", end.plusDays(1).atStartOfDay())
                .getResultList();
        if (result.isEmpty()) return ZERO;
        // Legacy items only point at the first batch. The whole material must be
        // provably company-owned. Preserve evidence even after a source is archived.
        if (hasCustomerOwnedHistory(factoryId, materialTypeId, end)
                || result.stream().anyMatch(row -> row[1] == null)) {
            throw new UnknownBalance("OWNERSHIP_UNRESOLVED");
        }
        var sources = result.stream().map(row -> (String) row[1]).collect(Collectors.toSet());
        var verified = em.createNativeQuery("""
                SELECT id FROM material_batches WHERE factory_id = :fid AND material_type_id = :mid
                  AND id IN (:sources) AND inbound_date <= :end
                """).setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("sources", sources).setParameter("end", end).getResultList();
        if (verified.size() != sources.size()) throw new UnknownBalance("OWNERSHIP_UNRESOLVED");
        return result.stream().map(row -> toBD(row[0])).reduce(ZERO, BigDecimal::add);
    }

    /** A transfer without allocation-level evidence cannot be reversed from its first-batch hint. */
    private void assertLegacyTransfersReconstructable(String factoryId, String materialTypeId, LocalDate start) {
        assertTransferCoverage(factoryId, materialTypeId, start, LocalDate.of(9999, 12, 30), true);
        validateTransferBatchEvidence(factoryId, materialTypeId, start);
    }

    private void assertTransferCoverage(String factoryId, String materialTypeId, LocalDate start, LocalDate end,
                                        boolean requireTrace) {
        List<?> rows = em.createQuery("""
                SELECT COUNT(i) FROM InternalTransferItem i JOIN i.transfer t
                WHERE t.sourceFactoryId = :fid AND i.materialTypeId = :mid
                  AND i.itemType IN ('RAW_MATERIAL', 'PACKAGING_MATERIAL') AND t.status IN ('SHIPPED', 'RECEIVED', 'CONFIRMED')
                  AND ((t.shippedAt IS NOT NULL AND t.shippedAt >= :startTime AND t.shippedAt < :endTime)
                    OR (t.shippedAt IS NULL AND t.confirmedAt IS NOT NULL AND t.confirmedAt >= :startTime AND t.confirmedAt < :endTime)
                    OR (t.shippedAt IS NULL AND t.confirmedAt IS NULL AND (t.transferDate IS NULL OR t.transferDate BETWEEN :start AND :end)))
                  AND i.deletedAt IS NULL AND t.deletedAt IS NULL
                  AND (:requireTrace = true OR EXISTS (SELECT m.id FROM WarehouseTransferMovement m
                    WHERE m.factoryId = t.sourceFactoryId AND m.transferItemId = i.id AND m.kind = 'DISPATCH' AND m.deletedAt IS NULL)
                    OR EXISTS (SELECT c.id FROM MaterialConsumption c WHERE c.factoryId = t.sourceFactoryId
                      AND c.sourceType = 'TRANSFER_OUT' AND c.notes = CONCAT('调拨出库 ', t.transferNumber)
                      AND (c.materialTypeId = i.materialTypeId OR (c.materialTypeId IS NULL AND EXISTS
                        (SELECT b.id FROM MaterialBatch b WHERE b.id = c.batchId AND b.factoryId = c.factoryId
                          AND b.materialTypeId = i.materialTypeId))) AND c.deletedAt IS NULL))
                  AND COALESCE((SELECT SUM(c.quantity) FROM MaterialConsumption c
                    WHERE c.factoryId = t.sourceFactoryId AND c.sourceType = 'TRANSFER_OUT'
                      AND c.notes = CONCAT('调拨出库 ', t.transferNumber) AND c.deletedAt IS NULL
                      AND (c.materialTypeId = i.materialTypeId OR (c.materialTypeId IS NULL AND EXISTS
                        (SELECT b.id FROM MaterialBatch b WHERE b.id = c.batchId AND b.factoryId = c.factoryId
                          AND b.materialTypeId = i.materialTypeId AND (b.deletedAt IS NULL OR :requireTrace = false))))), 0)
                    + COALESCE((SELECT SUM(m.quantity) FROM WarehouseTransferMovement m, InternalTransferItem mi
                      WHERE m.factoryId = t.sourceFactoryId AND m.transferId = t.id AND m.transferItemId = mi.id
                        AND mi.transferId = t.id AND mi.materialTypeId = i.materialTypeId AND mi.deletedAt IS NULL
                        AND m.kind = 'DISPATCH' AND m.deletedAt IS NULL
                        AND NOT EXISTS (SELECT c.id FROM MaterialConsumption c WHERE c.factoryId = m.factoryId
                          AND c.batchId = m.sourceBatchId AND c.sourceType = 'TRANSFER_OUT'
                          AND c.notes = CONCAT('调拨出库 ', t.transferNumber) AND c.deletedAt IS NULL)), 0)
                    <> COALESCE((SELECT SUM(i2.quantity) FROM InternalTransferItem i2
                      WHERE i2.transferId = i.transferId AND i2.materialTypeId = i.materialTypeId
                        AND i2.itemType IN ('RAW_MATERIAL', 'PACKAGING_MATERIAL') AND i2.deletedAt IS NULL), 0)
                """).setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("start", start).setParameter("end", end)
                .setParameter("startTime", start.atStartOfDay()).setParameter("endTime", end.plusDays(1).atStartOfDay())
                .setParameter("requireTrace", requireTrace).getResultList();
        if (!rows.isEmpty() && toBD(rows.get(0)).signum() > 0) {
            throw new BusinessException(409, "该期间存在无法可靠重建的历史调拨，台账结果不完整")
                    .withCode("INVENTORY_LEDGER_TRANSFER_INCOMPLETE")
                    .withHint("请核对历史调拨来源批次和出库流水后再查询，不应将缺失流水计为零");
        }
    }

    private void validateTransferBatchEvidence(String factoryId, String materialTypeId, LocalDate start) {
        List<?> missingConsumptionBatches = em.createQuery("""
                SELECT COUNT(c) FROM MaterialConsumption c, InternalTransfer t, InternalTransferItem i
                WHERE c.factoryId = :fid AND t.sourceFactoryId = c.factoryId AND i.transferId = t.id
                  AND i.materialTypeId = :mid AND c.sourceType = 'TRANSFER_OUT'
                  AND c.notes = CONCAT('调拨出库 ', t.transferNumber)
                  AND (c.materialTypeId = i.materialTypeId OR (c.materialTypeId IS NULL AND c.batchId = i.sourceBatchId))
                  AND COALESCE(c.consumedAt, c.consumptionTime) >= :startTime
                  AND c.deletedAt IS NULL AND i.deletedAt IS NULL AND t.deletedAt IS NULL
                  AND NOT EXISTS (SELECT b.id FROM MaterialBatch b WHERE b.id = c.batchId
                    AND b.factoryId = c.factoryId AND b.materialTypeId = i.materialTypeId AND b.deletedAt IS NULL)
                """).setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("startTime", start.atStartOfDay()).getResultList();
        if (!missingConsumptionBatches.isEmpty() && toBD(missingConsumptionBatches.get(0)).signum() > 0) {
            throw new BusinessException(409, "该期间存在无法可靠重建的历史调拨，台账结果不完整")
                    .withCode("INVENTORY_LEDGER_TRANSFER_INCOMPLETE")
                    .withHint("请核对历史消费流水及其来源批次后再查询");
        }
        List<?> missingTypedBatches = em.createQuery("""
                SELECT COUNT(c) FROM MaterialConsumption c WHERE c.factoryId = :fid
                  AND (c.materialTypeId = :mid OR c.materialTypeId IS NULL)
                  AND c.sourceType = 'TRANSFER_OUT' AND COALESCE(c.consumedAt, c.consumptionTime) >= :startTime
                  AND c.deletedAt IS NULL AND NOT EXISTS (SELECT b.id FROM MaterialBatch b
                    WHERE b.id = c.batchId AND b.factoryId = c.factoryId
                      AND (c.materialTypeId IS NULL OR b.materialTypeId = c.materialTypeId) AND b.deletedAt IS NULL)
                """).setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("startTime", start.atStartOfDay()).getResultList();
        if (!missingTypedBatches.isEmpty() && toBD(missingTypedBatches.get(0)).signum() > 0) {
            throw new BusinessException(409, "该期间存在无法可靠重建的历史调拨，台账结果不完整")
                    .withCode("INVENTORY_LEDGER_TRANSFER_INCOMPLETE")
                    .withHint("请核对历史消费流水及其来源批次后再查询");
        }
        List<?> orphanMovements = em.createQuery("""
                SELECT COUNT(m) FROM WarehouseTransferMovement m
                WHERE m.factoryId = :fid AND m.kind = 'DISPATCH' AND m.createdAt >= :startTime
                  AND m.deletedAt IS NULL AND (NOT EXISTS (SELECT b.id FROM MaterialBatch b
                    WHERE b.id = m.sourceBatchId AND b.factoryId = m.factoryId AND b.deletedAt IS NULL)
                    OR NOT EXISTS (SELECT i.id FROM InternalTransferItem i JOIN i.transfer t
                      WHERE i.id = m.transferItemId AND t.id = m.transferId AND t.sourceFactoryId = m.factoryId
                        AND i.deletedAt IS NULL AND t.deletedAt IS NULL))
                """).setParameter("fid", factoryId).setParameter("startTime", start.atStartOfDay()).getResultList();
        if (!orphanMovements.isEmpty() && toBD(orphanMovements.get(0)).signum() > 0) {
            throw new BusinessException(409, "该期间存在无法可靠重建的历史调拨，台账结果不完整")
                    .withCode("INVENTORY_LEDGER_TRANSFER_INCOMPLETE")
                    .withHint("请核对历史发运流水及其来源批次和调拨明细后再查询");
        }
        List<?> unsafeMovements = em.createQuery("""
                SELECT COUNT(m) FROM WarehouseTransferMovement m, InternalTransferItem i, InternalTransfer t
                WHERE m.factoryId = :fid AND m.kind = 'DISPATCH' AND m.createdAt >= :startTime
                  AND m.transferItemId = i.id AND m.transferId = t.id AND i.transferId = t.id
                  AND t.sourceFactoryId = m.factoryId AND t.status IN ('SHIPPED', 'RECEIVED', 'CONFIRMED')
                  AND i.materialTypeId = :mid
                  AND m.deletedAt IS NULL AND i.deletedAt IS NULL AND t.deletedAt IS NULL
                  AND (NOT EXISTS (SELECT b.id FROM MaterialBatch b WHERE b.id = m.sourceBatchId
                         AND b.factoryId = m.factoryId AND b.materialTypeId = i.materialTypeId AND b.deletedAt IS NULL)
                    OR (EXISTS (SELECT c.id FROM MaterialConsumption c WHERE c.factoryId = m.factoryId
                         AND c.batchId = m.sourceBatchId AND c.sourceType = 'TRANSFER_OUT'
                         AND c.notes = CONCAT('调拨出库 ', t.transferNumber) AND c.deletedAt IS NULL)
                      AND (SELECT SUM(c.quantity) FROM MaterialConsumption c WHERE c.factoryId = m.factoryId
                         AND c.batchId = m.sourceBatchId AND c.sourceType = 'TRANSFER_OUT'
                         AND c.notes = CONCAT('调拨出库 ', t.transferNumber) AND c.deletedAt IS NULL)
                       <> (SELECT SUM(m2.quantity) FROM WarehouseTransferMovement m2
                         WHERE m2.factoryId = m.factoryId AND m2.transferId = m.transferId
                           AND m2.sourceBatchId = m.sourceBatchId AND m2.kind = 'DISPATCH' AND m2.deletedAt IS NULL)))
                """).setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("startTime", start.atStartOfDay()).getResultList();
        if (!unsafeMovements.isEmpty() && toBD(unsafeMovements.get(0)).signum() > 0) {
            throw new BusinessException(409, "该期间存在无法可靠重建的历史调拨，台账结果不完整")
                    .withCode("INVENTORY_LEDGER_TRANSFER_INCOMPLETE")
                    .withHint("请核对历史发运流水、来源批次和消费流水后再查询");
        }
    }

    /** 抽样消耗净额 (已扣 − 已冲)。读不到直接抛: 当成 0 会让期末数量悄悄偏大。 */
    private BigDecimal aggregateSampleConsumptionQty(String factoryId, String materialTypeId,
                                                     LocalDate start, LocalDate end, String warehouseId, boolean customerOnly) {
        if (warehouseId != null || customerOnly) {
            return toBD(scopedQuery("""
                    SELECT COALESCE(SUM(-m.quantity), 0)
                    FROM QcSampleStockMovement m, MaterialBatch b
                    WHERE m.factoryId = :fid AND m.materialTypeId = :mid
                      AND m.stockType = 'MATERIAL_BATCH' AND m.deletedAt IS NULL
                      AND m.occurredAt >= :from AND m.occurredAt < :until
                      AND b.id = m.stockId AND b.factoryId = m.factoryId AND b.materialTypeId = :mid
                    """ + customerFilter(customerOnly, "b.id"), warehouseId, "b.warehouseId = :warehouseId").setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                    .setParameter("from", start.atStartOfDay())
                    .setParameter("until", end.plusDays(1).atStartOfDay()).getSingleResult());
        }
        return sampleMovementRepo == null ? ZERO : nvl(sampleMovementRepo.netConsumedByMaterial(factoryId, materialTypeId,
                start.atStartOfDay(), end.plusDays(1).atStartOfDay()));
    }

    @SuppressWarnings("unchecked")
    private BigDecimal aggregateSalesOutQty(String factoryId, String materialTypeId,
                                             LocalDate start, LocalDate end) {
        // SalesDeliveryItem 里 product_type_id 是成品; 原料不从销售发货
        // 此处返回 ZERO — 原料不直接走销售出货 (成品库有独立 FinishedGoodsBatch 模型)
        return ZERO;
    }

    @SuppressWarnings("unchecked")
    private BigDecimal aggregateTransferQty(String factoryId, String materialTypeId,
                                            LocalDate start, LocalDate end, boolean isIn,
                                            InventoryLedgerService.LedgerReadMode readMode, boolean includeLegacy, String warehouseId, boolean customerOnly) {
        try {
            if (!isIn && includeLegacy && !customerOnly) assertTransferCoverage(factoryId, materialTypeId, start, end, false);
            List<Object> result = (isIn ? transferReceipts(start, end, warehouseId, customerOnly)
                    : transferDispatches(start, end, includeLegacy, warehouseId, customerOnly))
                    .setParameter("fid", factoryId)
                    .setParameter("mid", materialTypeId)
                    .getResultList();
            BigDecimal quantity = result.isEmpty() ? ZERO : toBD(result.get(0));
            if (isIn) return quantity;
            BigDecimal movementOnly = movementOnlyTransferOut(factoryId, materialTypeId, start, end, warehouseId, customerOnly);
            BigDecimal legacy = includeLegacy && !customerOnly
                    ? legacyTransferOut(factoryId, materialTypeId, start, end, warehouseId) : ZERO;
            return quantity.add(movementOnly).add(legacy);
        } catch (UnknownBalance e) {
            throw e;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            if (warehouseId != null || readMode.isStrict()) {
                throw new IllegalStateException("Strict inventory ledger read failed for transfer quantity", e);
            }
            throw new BusinessException(409, "调拨流水读取失败，台账结果不完整，请核对流水后重试", e)
                    .withCode("INVENTORY_LEDGER_TRANSFER_INCOMPLETE")
                    .withHint("请稍后重试；若仍无法查询，请联系管理员检查调拨流水及系统日志");
        }
    }

    private BigDecimal movementOnlyTransferOut(String factoryId, String materialTypeId, LocalDate start, LocalDate end, String warehouseId, boolean customerOnly) {
        List<?> rows = scopedQuery("""
                SELECT COALESCE(SUM(m.quantity), 0) FROM WarehouseTransferMovement m, InternalTransferItem i, InternalTransfer t
                WHERE m.factoryId = :fid AND m.kind = 'DISPATCH' AND m.createdAt >= :startTime AND m.createdAt < :endTime
                  AND m.transferItemId = i.id AND m.transferId = t.id AND i.transferId = t.id
                  AND t.sourceFactoryId = m.factoryId AND t.status IN ('SHIPPED', 'RECEIVED', 'CONFIRMED')
                  AND i.materialTypeId = :mid
                  AND m.deletedAt IS NULL AND i.deletedAt IS NULL AND t.deletedAt IS NULL
                  AND NOT EXISTS (SELECT c.id FROM MaterialConsumption c WHERE c.factoryId = m.factoryId
                    AND c.batchId = m.sourceBatchId AND c.sourceType = 'TRANSFER_OUT'
                    AND c.notes = CONCAT('调拨出库 ', t.transferNumber) AND c.deletedAt IS NULL)
                """ + customerFilter(customerOnly, "m.sourceBatchId"), warehouseId,
                        "EXISTS (SELECT wb.id FROM MaterialBatch wb WHERE wb.id = m.sourceBatchId AND wb.factoryId = m.factoryId AND wb.warehouseId = :warehouseId)").setParameter("fid", factoryId).setParameter("mid", materialTypeId)
                .setParameter("startTime", start.atStartOfDay()).setParameter("endTime", end.plusDays(1).atStartOfDay())
                .getResultList();
        return rows.isEmpty() ? ZERO : toBD(rows.get(0));
    }

    private Query transferReceipts(LocalDate start, LocalDate end, String warehouseId, boolean customerOnly) {
        // 按目标批次的入库日归期。分段收货量取逐次流水，原子收货量取已确认明细，
        // 避免之后盘点修改批次收货量时再次计入调拨。
        return scopedQuery("""
                SELECT COALESCE(SUM(COALESCE(m.quantity,
                    CASE WHEN t.id IS NOT NULL THEN COALESCE(i.receivedQuantity, i.quantity) END)), 0)
                FROM MaterialBatch b
                LEFT JOIN WarehouseTransferMovement m ON m.transferId = b.sourceDocId AND m.targetBatchId = b.id
                  AND m.factoryId = b.factoryId AND m.kind = 'RECEIPT' AND m.deletedAt IS NULL
                LEFT JOIN InternalTransferItem i ON m.id IS NULL AND i.targetBatchId = b.id AND i.deletedAt IS NULL
                LEFT JOIN i.transfer t ON t.targetFactoryId = b.factoryId AND t.status = 'CONFIRMED' AND t.deletedAt IS NULL
                WHERE b.factoryId = :fid AND b.materialTypeId = :mid AND b.deletedAt IS NULL
                  AND b.receiptDate BETWEEN :start AND :end
                """ + customerFilter(customerOnly, "b.id"), warehouseId,
                        "b.warehouseId = :warehouseId").setParameter("start", start).setParameter("end", end);
    }

    private Query transferDispatches(LocalDate start, LocalDate end, boolean withSnapshot, String warehouseId, boolean customerOnly) {
        // 无快照须与期初倒推使用相同在账批次；快照则保留后来软删批次的历史流水。
        String batchScope = withSnapshot ? " AND (c.materialTypeId = :mid OR (c.materialTypeId IS NULL AND EXISTS (SELECT b.id FROM MaterialBatch b WHERE b.id = c.batchId AND b.factoryId = c.factoryId AND b.materialTypeId = :mid)))" : """
                  AND EXISTS (SELECT b.id FROM MaterialBatch b WHERE b.id = c.batchId
                    AND b.factoryId = c.factoryId AND b.materialTypeId = :mid AND b.deletedAt IS NULL)
                """;
        return scopedQuery("""
                SELECT COALESCE(SUM(c.quantity), 0) FROM MaterialConsumption c
                WHERE c.sourceType = 'TRANSFER_OUT'
                  AND COALESCE(c.consumedAt, c.consumptionTime) >= :start
                  AND COALESCE(c.consumedAt, c.consumptionTime) < :end AND c.deletedAt IS NULL
                  AND c.factoryId = :fid
                """ + batchScope + customerFilter(customerOnly, "c.batchId"), warehouseId,
                        "EXISTS (SELECT wb.id FROM MaterialBatch wb WHERE wb.id = c.batchId AND wb.factoryId = c.factoryId AND wb.warehouseId = :warehouseId)")
                .setParameter("start", start.atStartOfDay()).setParameter("end", end.plusDays(1).atStartOfDay());
    }

    // ========================= 盘盈/盘损分列查询 (W8) =========================

    /**
     * 盘盈数量: correction / return / STOCKTAKE 等非 loss/damage 类型 **且实际调整量为正** (≥0).
     * 诚实 ZERO 当期间无盘盈记录.
     *
     * <p>2026-07 修复: 之前只按 {@code adjustmentType NOT IN ('loss','damage')} 分桶, 未校验
     * 符号. {@link com.cretas.aims.service.factory.impl.FactoryStocktakeServiceImpl} 的盘点
     * 生效路径把 {@code adjustmentType="STOCKTAKE"} 且 {@code adjustmentQuantity=差异值}(带符号,
     * 盘亏为负) 写入同一张表 — 负差异会被静默计入"盘盈"桶, 实测 F006 DZT001 出现
     * {@code stocktakeProfitQty=-0.02} 违反"盘盈≥0"不变式. 加 {@code adjustmentQuantity > 0}
     * 守卫, 负值调整量归入 {@link #aggregateStocktakeLossQty} (按符号而非仅按类型分桶).
     */
    @SuppressWarnings("unchecked")
    private BigDecimal aggregateStocktakeProfitQty(String factoryId, String materialTypeId,
                                                    LocalDate start, LocalDate end,
                                                    InventoryLedgerService.LedgerReadMode readMode, String warehouseId, boolean customerOnly) {
        try {
            List<Object> result = scopedQuery(
                    "SELECT COALESCE(SUM(a.adjustmentQuantity), 0) " +
                    "FROM MaterialBatchAdjustment a JOIN a.batch b " +
                    "WHERE b.factoryId = :fid AND b.materialTypeId = :mid " +
                    "  AND LOWER(a.adjustmentType) NOT IN ('loss','damage','decrease') " +
                    "  AND a.adjustmentQuantity > 0 " +
                    "  AND a.adjustmentTime >= :start AND a.adjustmentTime < :endPlus1 " +
                    "  AND a.deletedAt IS NULL AND b.deletedAt IS NULL" + customerFilter(customerOnly, "b.id"), warehouseId,
                        "b.warehouseId = :warehouseId")
                    .setParameter("fid", factoryId)
                    .setParameter("mid", materialTypeId)
                    .setParameter("start", start.atStartOfDay())
                    .setParameter("endPlus1", end.plusDays(1).atStartOfDay())
                    .getResultList();
            return result.isEmpty() ? ZERO : toBD(result.get(0)).setScale(QTY_SCALE, RoundingMode.HALF_UP);
        } catch (Exception e) {
            if (!readMode.isStrict()) throw new IllegalStateException("Ledger adjustment query failed", e);
            throw new IllegalStateException("Strict inventory ledger read failed for stocktake profit quantity", e);
        }
    }

    /**
     * 盘损数量: loss / damage 类型 (任意符号) **或** 其他类型但调整量为负 (盘亏) — 逐行取绝对值
     * 后求和, 取绝对值 (≥0). 诚实 ZERO 当期间无盘损记录.
     *
     * <p>2026-07 修复: 加 {@code OR a.adjustmentQuantity < 0} 分支, 承接 STOCKTAKE 等类型的负
     * 差异(见 {@link #aggregateStocktakeProfitQty} 注释); 并改为逐行 {@code ABS()} 后再
     * {@code SUM}(而非先 SUM 再对总和取绝对值), 避免同期正负混合调整互相抵消导致金额偏小.
     */
    @SuppressWarnings("unchecked")
    private BigDecimal aggregateStocktakeLossQty(String factoryId, String materialTypeId,
                                                  LocalDate start, LocalDate end,
                                                  InventoryLedgerService.LedgerReadMode readMode, String warehouseId, boolean customerOnly) {
        try {
            List<Object> result = scopedQuery(
                    "SELECT COALESCE(SUM(ABS(a.adjustmentQuantity)), 0) " +
                    "FROM MaterialBatchAdjustment a JOIN a.batch b " +
                    "WHERE b.factoryId = :fid AND b.materialTypeId = :mid " +
                    "  AND (LOWER(a.adjustmentType) IN ('loss','damage','decrease') OR a.adjustmentQuantity < 0) " +
                    "  AND a.adjustmentTime >= :start AND a.adjustmentTime < :endPlus1 " +
                    "  AND a.deletedAt IS NULL AND b.deletedAt IS NULL" + customerFilter(customerOnly, "b.id"), warehouseId,
                        "b.warehouseId = :warehouseId")
                    .setParameter("fid", factoryId)
                    .setParameter("mid", materialTypeId)
                    .setParameter("start", start.atStartOfDay())
                    .setParameter("endPlus1", end.plusDays(1).atStartOfDay())
                    .getResultList();
            return result.isEmpty() ? ZERO : toBD(result.get(0)).abs().setScale(QTY_SCALE, RoundingMode.HALF_UP);
        } catch (Exception e) {
            if (!readMode.isStrict()) throw new IllegalStateException("Ledger adjustment query failed", e);
            throw new IllegalStateException("Strict inventory ledger read failed for stocktake loss quantity", e);
        }
    }

    /**
     * 盘盈金额: correction / return / STOCKTAKE(正差异) × 批次单价 (诚实 null 当无单价).
     * 2026-07 修复: 同 {@link #aggregateStocktakeProfitQty} 加 {@code adjustmentQuantity > 0} 守卫.
     */
    @SuppressWarnings("unchecked")
    private BigDecimal aggregateStocktakeProfitAmount(String factoryId, String materialTypeId,
                                                       LocalDate start, LocalDate end,
                                                       InventoryLedgerService.LedgerReadMode readMode, String warehouseId) {
        try {
            List<Object> result = scopedQuery(
                    "SELECT SUM(a.adjustmentQuantity * b.unitPrice) " +
                    "FROM MaterialBatchAdjustment a JOIN a.batch b " +
                    "WHERE b.factoryId = :fid AND b.materialTypeId = :mid " +
                    "  AND LOWER(a.adjustmentType) NOT IN ('loss','damage','decrease') " +
                    "  AND a.adjustmentQuantity > 0 " +
                    "  AND a.adjustmentTime >= :start AND a.adjustmentTime < :endPlus1 " +
                    "  AND a.deletedAt IS NULL AND b.deletedAt IS NULL" + " AND NOT " + customerBatch("b.id"), warehouseId,
                        "b.warehouseId = :warehouseId", " GROUP BY b.materialTypeId HAVING COUNT(a) = COUNT(b.unitPrice)")
                    .setParameter("fid", factoryId)
                    .setParameter("mid", materialTypeId)
                    .setParameter("start", start.atStartOfDay())
                    .setParameter("endPlus1", end.plusDays(1).atStartOfDay())
                    .getResultList();
            Object val = result.isEmpty() ? null : result.get(0);
            return val == null ? null : toBD(val).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        } catch (Exception e) {
            if (!readMode.isStrict()) throw new IllegalStateException("Ledger adjustment query failed", e);
            throw new IllegalStateException("Strict inventory ledger read failed for stocktake profit amount", e);
        }
    }

    /**
     * 盘损金额: loss/damage 类型 或 负差异 × 批次单价, 逐行取绝对值后求和 (≥0, 诚实 null 当无单价).
     * 2026-07 修复: 同 {@link #aggregateStocktakeLossQty} 加 {@code OR adjustmentQuantity < 0} 分支
     * + 逐行 ABS 求和(避免同期正负混合抵消).
     */
    @SuppressWarnings("unchecked")
    private BigDecimal aggregateStocktakeLossAmount(String factoryId, String materialTypeId,
                                                     LocalDate start, LocalDate end,
                                                     InventoryLedgerService.LedgerReadMode readMode, String warehouseId) {
        try {
            List<Object> result = scopedQuery(
                    "SELECT SUM(ABS(a.adjustmentQuantity) * b.unitPrice) " +
                    "FROM MaterialBatchAdjustment a JOIN a.batch b " +
                    "WHERE b.factoryId = :fid AND b.materialTypeId = :mid " +
                    "  AND (LOWER(a.adjustmentType) IN ('loss','damage','decrease') OR a.adjustmentQuantity < 0) " +
                    "  AND a.adjustmentTime >= :start AND a.adjustmentTime < :endPlus1 " +
                    "  AND a.deletedAt IS NULL AND b.deletedAt IS NULL" + " AND NOT " + customerBatch("b.id"), warehouseId,
                        "b.warehouseId = :warehouseId", " GROUP BY b.materialTypeId HAVING COUNT(a) = COUNT(b.unitPrice)")
                    .setParameter("fid", factoryId)
                    .setParameter("mid", materialTypeId)
                    .setParameter("start", start.atStartOfDay())
                    .setParameter("endPlus1", end.plusDays(1).atStartOfDay())
                    .getResultList();
            Object val = result.isEmpty() ? null : result.get(0);
            // ABS() 已在 SQL 层逐行取绝对值; Java 侧 .abs() 作双重防御 (理论上 unitPrice 若为负会破坏此不变式)
            return val == null ? null : toBD(val).abs().setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        } catch (Exception e) {
            if (!readMode.isStrict()) throw new IllegalStateException("Ledger adjustment query failed", e);
            throw new IllegalStateException("Strict inventory ledger read failed for stocktake loss amount", e);
        }
    }

    // ========================= 金蝶 per-movement 摘要 (W8) =========================

    /**
     * 金蝶 per-movement 摘要: 为每笔库存变动生成金蝶凭证摘要字符串.
     *
     * <p>格式: {@code {movementType}[{docNo}] {materialName} {qty}{unit}}
     * 例:
     * <ul>
     *   <li>入库: {@code 入库[PO-2026-001] 猪舌 100.000000kg}</li>
     *   <li>出库: {@code 出库[DO-2026-001] 猪舌 20.000000kg}</li>
     *   <li>盘盈: {@code 盘盈 猪舌 +5.000000kg}</li>
     *   <li>盘损: {@code 盘损 猪舌 -3.000000kg}</li>
     *   <li>生产领用: {@code 领用[BATCH-001] 猪舌 50.000000kg}</li>
     *   <li>销售出货: {@code 出货[SO-001] 猪舌 30.000000kg}</li>
     *   <li>调拨入: {@code 调拨入[TR-001] 猪舌 10.000000kg}</li>
     *   <li>调拨出: {@code 调拨出[TR-001] 猪舌 10.000000kg}</li>
     *   <li>报损: {@code 报损[ADJ-001] 猪舌 -2.000000kg}</li>
     *   <li>退料/退货: {@code 退料[PO-001] 猪舌 -5.000000kg}</li>
     * </ul>
     *
     * <p>金蝶凭证方向约定 (sign 列):
     * <ul>
     *   <li>入库 / 盘盈 → 借 (库存增加, 正方向)</li>
     *   <li>出库 / 领用 / 出货 / 调拨出 / 盘损 / 报损 / 退料 → 贷 (库存减少, 负方向)</li>
     *   <li>调拨入 → 借 (库存增加)</li>
     * </ul>
     *
     * @param movementType 变动类型
     *                     <b>支持值</b>: inbound / outbound / stocktake_profit / stocktake_loss /
     *                     production / sales / transfer_in / transfer_out /
     *                     write_off / damage / return / purchase_return
     * @param docNo        单据号 (null 时省略括号)
     * @param materialName 物料名称
     * @param qty          数量 (绝对值, 由 movementType 决定方向展示)
     * @param unit         单位
     * @return 金蝶凭证摘要字符串
     */
    public static String buildKingdeeMovementSummary(String movementType, String docNo,
                                                      String materialName, BigDecimal qty,
                                                      String unit) {
        String typeLabel = switch (movementType == null ? "" : movementType.toLowerCase()) {
            case "inbound"                    -> "入库";
            case "outbound"                   -> "出库";
            case "stocktake_profit"           -> "盘盈";
            case "stocktake_loss"             -> "盘损";
            case "production"                 -> "领用";
            case "sales"                      -> "出货";
            case "transfer_in"                -> "调拨入";
            case "transfer_out"               -> "调拨出";
            case "write_off", "damage"        -> "报损";       // 库存报损 / 损坏核销
            case "return", "purchase_return"  -> "退料";       // 生产退料 / 采购退货
            default                           -> movementType != null ? movementType : "变动";
        };

        String docPart = (docNo != null && !docNo.isBlank()) ? "[" + docNo + "]" : "";
        String unitStr = unit != null ? unit : "";

        // 方向符号: 库存增加类型显示 +, 库存减少类型显示 -
        // 盘盈/入库/调拨入 = 借 (+); 其余出库类型 = 贷 (-)
        String sign = switch (movementType == null ? "" : movementType.toLowerCase()) {
            case "stocktake_profit"           -> "+";
            case "stocktake_loss",
                 "write_off", "damage",
                 "return", "purchase_return"  -> "-";
            default -> "";
        };

        String qtyStr = qty != null ? qty.toPlainString() : "0";
        return typeLabel + docPart + " " + (materialName != null ? materialName : "") +
               " " + sign + qtyStr + unitStr;
    }

    // ========================= 工具方法 =========================

    private BigDecimal nvl(BigDecimal v) {
        return v != null ? v : ZERO;
    }

    private BigDecimal toBD(Object o) {
        if (o == null) return ZERO;
        if (o instanceof BigDecimal bd) return bd;
        if (o instanceof Number n) return new BigDecimal(n.toString());
        return new BigDecimal(o.toString());
    }
}
