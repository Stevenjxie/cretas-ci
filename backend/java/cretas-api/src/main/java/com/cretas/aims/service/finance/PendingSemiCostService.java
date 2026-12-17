package com.cretas.aims.service.finance;

import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import com.cretas.aims.service.yield.impl.InterimSettleServiceImpl;
import jakarta.persistence.EntityManager;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Service
@RequiredArgsConstructor
public class PendingSemiCostService {
    private final com.cretas.aims.service.unit.UnitContractService units;
    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final UserRepository users;
    private final PermissionService permissions;
    private final WorkflowEngineService workflow;
    private final InterimSettleServiceImpl settlement;
    private final ProductionCostConsistency consistency;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.cretas.aims.service.voucher.VoucherService vouchers;

    public record Pool(long stockId, String planId, String batch, String product, BigDecimal quantity,
                       String unit, long version, long outputs, long shipments) {}
    public record Entry(@NotNull @DecimalMin(value="0", inclusive=false) @Digits(integer=10, fraction=4) BigDecimal unitCost,
                        @NotBlank @Size(max=200) String documentRef, @Size(max=500) String attachmentRef,
                        @NotNull @PositiveOrZero Long version, @NotBlank @Size(max=100) String idempotencyKey,
                        @NotBlank @Size(max=16) String unit) {}
    public record PendingOutput(String batchId, List<String> missingAnchors, String reason) {}
    public record Result(String entryId, long effectiveVersion, int updatedBatches, String workflowId,
                         List<PendingOutput> pendingOutputs) {}
    private record Output(String id, String plan, String product, LocalDateTime posted, BigDecimal quantity) {}

    private static final String POOL = """
            SELECT i.id, p.id plan, i.intermediate_batch_no anchor, i.product_type_id, i.produced_quantity,
                   i.unit, i.version,
                   (SELECT count(DISTINCT o.batch_id) FROM pending_semi_outputs o
                    WHERE o.factory_id=i.factory_id AND o.anchor=i.intermediate_batch_no) outputs,
                   (SELECT count(DISTINCT m.line_id) FROM pending_semi_outputs o
                    JOIN semi_cost_shipments m ON m.factory_id=o.factory_id AND m.batch_id=o.batch_id
                    WHERE o.factory_id=i.factory_id AND o.anchor=i.intermediate_batch_no) shipments
            FROM semi_finished_inventory i
            JOIN production_interim_settlement s ON s.factory_id=i.factory_id AND s.deleted_at IS NULL
                AND CAST(s.id AS text)=(
                  SELECT min(CAST(src.id AS text)) FROM production_interim_settlement src
                  WHERE src.factory_id=i.factory_id AND src.deleted_at IS NULL AND (
                    (src.summary->>'stopCostPending'='true'
                     AND jsonb_exists(src.summary->'stopCostPendingSemiAnchors',i.intermediate_batch_no))
                    OR (EXISTS (
                        SELECT 1 FROM pending_semi_feeds feed JOIN finished_goods_batches fg
                          ON fg.factory_id=feed.factory_id AND fg.id=feed.batch_id AND fg.unit_cost IS NULL
                        WHERE feed.factory_id=i.factory_id AND feed.anchor=i.intermediate_batch_no AND feed.needs_price)
                      -- Materialized steps post the stock anchor in the settlement.
                      -- SAVED_SFI steps already posted at save time and carry it on the row.
                      AND (src.summary#>'{reversalDetail,sfiIn}' @>
                             jsonb_build_array(jsonb_build_object('anchor',i.intermediate_batch_no))
                        OR EXISTS (
                        SELECT 1 FROM process_sheet_rows r
                        WHERE r.factory_id=src.factory_id AND r.plan_id=src.production_plan_id
                          AND r.interim_settled_at=src.posted_at AND r.deleted_at IS NULL
                          AND r.batch_number=i.intermediate_batch_no AND r.row_payload->>'finished'='false')))
                  ) HAVING count(DISTINCT src.production_plan_id)=1)
            JOIN production_plans p ON p.id=s.production_plan_id AND p.factory_id=i.factory_id
                AND p.status='COMPLETED' AND p.deleted_at IS NULL
            WHERE i.factory_id=? AND i.deleted_at IS NULL AND i.unit_cost IS NULL
                AND NOT EXISTS (SELECT 1 FROM pending_semi_cost_entries a
                                WHERE a.factory_id=i.factory_id AND a.stock_id=i.id)
            """;

    private long actor(String factory) {
        var actor = AuthenticatedActor.fromCurrentExecution()
                .filter(a -> !a.isPlatformAdmin() && factory.equals(a.factoryId())).orElseThrow(this::denied);
        var user = users.findByIdAndFactoryId(actor.id(), factory)
                .filter(u -> Boolean.TRUE.equals(u.getIsActive())).orElseThrow(this::denied);
        if (!permissions.hasPermission(user, "finance:read_write")) throw denied();
        return actor.id();
    }

    private BusinessException denied() {
        return new BusinessException(403, ErrorMessages.text("semiCost.denied")).withCode("SEMI_COST_DENIED");
    }

    private BusinessException conflict(String reason) {
        String key = "semiCost." + reason;
        return new BusinessException(409, ErrorMessages.text(key))
                .withCode("SEMI_COST_" + reason)
                .withHint(ErrorMessages.text(key + ".hint"));
    }

    private void requireEquivalent(String factory, String valuation, String submitted) {
        if (submitted == null || !units.areEquivalent(factory, valuation, submitted)) {
            throw conflict("UNIT");
        }
    }

    private List<Pool> pools(String factory, Long id) {
        return jdbc.query(POOL + (id == null ? " ORDER BY i.id" : " AND i.id=? FOR UPDATE OF i,s,p"),
                (rs, n) -> new Pool(rs.getLong("id"), rs.getString("plan"), rs.getString("anchor"),
                        rs.getString("product_type_id"), rs.getBigDecimal("produced_quantity"), rs.getString("unit"),
                        rs.getLong("version"), rs.getLong("outputs"), rs.getLong("shipments")),
                id == null ? new Object[]{factory} : new Object[]{factory,id});
    }

    // Neither response includes prices, documents or historical financial amounts.
    @Transactional(readOnly = true)
    public List<Pool> list(String factory) {
        actor(factory);
        return pools(factory, null);
    }

    @Transactional
    public Result enter(String factory, long stock, Entry input) {
        long author = actor(factory);
        ProductionCostConsistency.lockFactory(em, factory);
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM pending_semi_cost_entries
                    WHERE factory_id=? AND stock_id=? AND idempotency_key=?)
                """, Boolean.class, factory, stock, input.idempotencyKey().trim()))) throw conflict("DUPLICATE");
        var candidates = pools(factory, stock);
        if (candidates.size()!=1 || candidates.getFirst().version()!=input.version()) throw conflict("STALE");
        Pool pool = candidates.getFirst();
        if (pool.unit()==null || pool.unit().isBlank() || pool.quantity()==null || pool.quantity().signum()<=0)
            throw conflict("INCOMPLETE");
        if (input.unitCost().signum() <= 0)
            throw new BusinessException(400, ErrorMessages.text("semiCost.positive")).withCode("SEMI_COST_POSITIVE");
        requireEquivalent(factory, pool.unit(), input.unit());
        // Check even closed and shared outputs before recording an entry. Legacy snapshots
        // have no unit field. Only accept their historical kg default for kg stock.
        for (String unit : jdbc.queryForList("""
                SELECT DISTINCT snapshot_unit FROM pending_semi_feeds
                WHERE factory_id=? AND anchor=? AND needs_price
                """, String.class, factory, pool.batch())) {
            requireEquivalent(factory, pool.unit(), unit == null ? "kg" : unit);
        }
        String entry = "SC-" + UUID.randomUUID();
        long version = pool.version()+1;
        jdbc.update("""
                INSERT INTO pending_semi_cost_entries(id,factory_id,stock_id,plan_id,anchor,unit,quantity,
                    old_unit_cost,unit_cost,document_ref,attachment_ref,effective_version,idempotency_key,entered_by)
                VALUES(?,?,?,?,?,?,?,NULL,?,?,?,?,?,?)
                """, entry,factory,stock,pool.planId(),pool.batch(),pool.unit(),pool.quantity(),input.unitCost(),
                input.documentRef().trim(),input.attachmentRef(),version,input.idempotencyKey().trim(),author);

        return replay(factory,stock,input,pool,entry,version,author,null);
    }

    @Transactional
    public void approve(String factory,String entry,String workflowId,long author,long reviewer) {
        ProductionCostConsistency.lockFactory(em,factory);
        em.flush();
        record Review(Pool pool,BigDecimal cost) {}
        var reviews = jdbc.query("""
                SELECT a.stock_id,a.plan_id,a.anchor,a.unit,a.quantity,i.version,a.unit_cost
                FROM pending_semi_cost_entries a JOIN semi_finished_inventory i ON i.factory_id=a.factory_id
                    AND i.id=a.stock_id AND i.intermediate_batch_no=a.anchor AND i.unit=a.unit
                    AND i.produced_quantity=a.quantity AND i.deleted_at IS NULL
                JOIN approval_workflow_instances w ON w.id=a.workflow_id AND w.factory_id=a.factory_id
                    AND w.business_entity_id=a.id AND w.status='APPROVED'
                WHERE a.factory_id=? AND a.id=? AND a.workflow_id=? AND a.entered_by=?
                    AND (i.unit_cost IS NULL OR i.unit_cost=a.unit_cost) FOR UPDATE OF a,i
                """,(rs,n) -> new Review(new Pool(rs.getLong(1),rs.getString(2),rs.getString(3),null,
                rs.getBigDecimal(5),rs.getString(4),rs.getLong(6),0,0),rs.getBigDecimal(7)),
                factory,entry,workflowId,author);
        if (reviews.size()!=1 || reviewer==author) throw conflict("STALE");
        var review = reviews.getFirst();
        var pool = review.pool();
        replay(factory,pool.stockId(),new Entry(review.cost(),null,null,pool.version(),null,pool.unit()),
                pool,entry,pool.version()+1,author,reviewer);
    }

    private Result replay(String factory,long stock,Entry input,Pool pool,String entry,long version,
                          long author,Long reviewer) {
        List<String> frozen = new ArrayList<>();
        // Freeze the entire replay before updating even the semi stock. A single anchor
        // may feed multiple plans and order items with different shipment months.
        var posted = reviewer==null ? postedShipment(jdbc,factory,pool.batch(),false) : null;
        boolean sourceClosed = reviewer==null && (posted!=null || closed(factory,pool.planId()));
        boolean alreadyApplied = reviewer!=null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT unit_cost IS NOT NULL FROM semi_finished_inventory WHERE factory_id=? AND id=?",
                Boolean.class,factory,stock));
        if (sourceClosed) frozen.add(pool.planId());
        else if (!alreadyApplied && jdbc.update("""
                UPDATE semi_finished_inventory SET unit_cost=?, accumulated_cost=round(produced_quantity*?,2),
                    updated_at=now(), version=version+1 WHERE factory_id=? AND id=? AND version=? AND unit_cost IS NULL
                """, input.unitCost(),input.unitCost(),factory,stock,pool.version())!=1) throw conflict("STALE");

        var outputs = jdbc.query("""
                SELECT o.* FROM pending_semi_outputs o JOIN finished_goods_batches f
                    ON f.id=o.batch_id AND f.factory_id=o.factory_id
                WHERE o.factory_id=? AND o.anchor=? AND f.unit_cost IS NULL ORDER BY f.id FOR UPDATE OF f
                """, (rs,n) -> new Output(rs.getString("batch_id"), rs.getString("production_plan_id"),
                rs.getString("product_type_id"),rs.getTimestamp("posted_at").toLocalDateTime(),
                rs.getBigDecimal("produced_quantity")),factory,pool.batch());
        record Price(String unit, BigDecimal amount) {}
        var prices = new HashMap<String,Price>();
        jdbc.query("""
                SELECT a.anchor,a.unit,a.unit_cost,a.valuation_unit FROM effective_semi_costs a
                WHERE a.factory_id=? AND (a.anchor=? OR EXISTS (
                    SELECT 1 FROM pending_semi_outputs o JOIN pending_semi_outputs shared
                      ON shared.factory_id=o.factory_id AND shared.batch_id=o.batch_id
                    WHERE o.factory_id=a.factory_id AND o.anchor=? AND shared.anchor=a.anchor))
                """, rs -> {
                    requireEquivalent(factory, rs.getString(4), rs.getString(2));
                    prices.put(rs.getString(1), new Price(rs.getString(2),rs.getBigDecimal(3)));
                },factory,pool.batch(),pool.batch());
        int updated = 0;
        List<PendingOutput> pending = new ArrayList<>();
        // Several pending pools may feed one output. Only the last price completes it.
        for (Output out : outputs) {
            if (reviewer==null && (sourceClosed || closed(factory,out.plan()))) {
                frozen.add(out.id());
                continue;
            }
            BigDecimal cost = settlement.replayFinishedCost(factory,out.plan(),out.posted(),out.product(),
                    out.quantity(), (anchor, snapshotUnit) -> {
                        Price price = prices.get(anchor);
                        if (price == null) return null;
                        requireEquivalent(factory, price.unit(), snapshotUnit == null ? "kg" : snapshotUnit);
                        return price.amount();
                    });
            if (cost == null) {
                var missing = jdbc.queryForList("""
                        SELECT DISTINCT anchor FROM pending_semi_feeds
                        WHERE factory_id=? AND batch_id=? AND needs_price ORDER BY anchor
                        """, String.class, factory, out.id()).stream().filter(a -> !prices.containsKey(a)).toList();
                if (missing.isEmpty()) throw conflict("REPLAY");
                pending.add(new PendingOutput(out.id(), missing, ErrorMessages.text("semiCost.otherInputs")));
                continue;
            }
            if (jdbc.update("""
                    UPDATE finished_goods_batches SET unit_cost=?,version=version+1,updated_at=now()
                    WHERE factory_id=? AND id=? AND unit_cost IS NULL AND deleted_at IS NULL
                    """,cost,factory,out.id())!=1) throw conflict("STALE");
            jdbc.update("INSERT INTO pending_semi_cost_effects VALUES(?,'FINISHED',?,NULL,?)",entry,out.id(),cost);
            updated++;
        }
        if (reviewer!=null) CostPeriodPolicy.submitted(jdbc,factory,entry).adjust(jdbc,vouchers,factory,entry,reviewer);
        if (updated>0) refreshOrderItems(factory,entry);
        String workflowId = null;
        if (!frozen.isEmpty()) {
            var policy = CostPeriodPolicy.read(jdbc,factory);
            policy.requireAdjustment();
            var instance = workflow.startWorkflowIfConfigured(factory,"INVENTORY_ADJUSTMENT",entry,
                    Map.of("costMode",policy.mode().name(),"freezePending",policy.freezePending(),
                            "requestType","SEMI_COST_ADJUSTMENT","batch",pool.batch(),"planId",pool.planId(),
                            "frozenTargets",frozen,"unit",pool.unit(),"quantity",pool.quantity()),author)
                    .filter(w -> w.getStatus()==ApprovalWorkflowInstance.InstanceStatus.RUNNING && w.getId()!=null)
                    .orElseThrow(() -> posted==null ? conflict("APPROVAL") : posted.unavailable());
            workflowId = instance.getId();
            jdbc.update("UPDATE pending_semi_cost_entries SET workflow_id=? WHERE factory_id=? AND id=?",
                    workflowId,factory,entry);
        }
        // Shipment reports (including SmartBI) mask legacy order prices via the stop marker
        // until all affected batches have a cost. The last co-feed can belong to another plan.
        if (frozen.isEmpty()) {
            for (String anchor : prices.keySet()) {
                jdbc.update("""
                    UPDATE production_interim_settlement SET summary=jsonb_set(
                        jsonb_set(summary,'{stopCostPendingSemiAnchors}',(summary->'stopCostPendingSemiAnchors')-CAST(? AS text)),
                        '{stopCostPending}',to_jsonb(jsonb_array_length(summary->'stopCostPendingSemiAnchors')>1))
                    WHERE factory_id=? AND production_plan_id IN (
                        SELECT plan_id FROM effective_semi_costs WHERE factory_id=? AND anchor=?)
                      AND deleted_at IS NULL
                      AND jsonb_exists(summary->'stopCostPendingSemiAnchors',?)
                      AND NOT EXISTS (
                        SELECT 1 FROM pending_semi_feeds feed JOIN finished_goods_batches fg
                          ON fg.factory_id=feed.factory_id AND fg.id=feed.batch_id
                        WHERE feed.factory_id=? AND feed.anchor=? AND feed.needs_price AND fg.unit_cost IS NULL)
                    """,anchor,factory,factory,anchor,anchor,factory,anchor);
            }
        }
        if (!sourceClosed || updated>0) consistency.invalidateCostIndicators(factory);
        return new Result(entry,version,updated,workflowId,pending);
    }

    private boolean closed(String factory, String plan) {
        try {
            consistency.assertAffectedPeriodsOpen(factory,plan,!CostPeriodPolicy.read(jdbc,factory).freezePending());
        } catch (BusinessException ex) {
            if ("COST_PERIOD_NOT_OPEN".equals(ex.getErrorCode())) return true;
            throw ex;
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                WITH dates(d) AS (
                    SELECT end_time FROM production_plans WHERE factory_id=? AND id=?
                    UNION SELECT posted_at FROM production_interim_settlement
                        WHERE factory_id=? AND production_plan_id=? AND deleted_at IS NULL
                    UNION SELECT dates.d FROM semi_cost_shipments m JOIN finished_goods_batches f
                      ON f.factory_id=m.factory_id AND f.id=m.batch_id
                      CROSS JOIN LATERAL (VALUES (m.order_date),(m.delivery_date),(m.event_time)) dates(d)
                      WHERE m.factory_id=? AND f.production_plan_id=?
                )
                SELECT EXISTS(SELECT 1 FROM dates JOIN cost_locked_months period
                  ON period.month_start=date_trunc('month',d) WHERE period.factory_id=?)
                """,Boolean.class,factory,plan,factory,plan,factory,plan,factory));
    }

    record PostedShipment(String period,String reference) {
        BusinessException unavailable() {
            return new BusinessException(409,ErrorMessages.text("fgCost.POSTED","period",period,"reference",reference))
                    .withCode("COST_POSTED_APPROVAL_REQUIRED").withHint(ErrorMessages.text("fgCost.POSTED.hint"));
        }
    }

    // CostCarryoverService books by delivery date. A reversal mirror is itself
    // POSTED but cancels the original. Revenue-only receipts have no COGS leg.
    static PostedShipment postedShipment(JdbcTemplate jdbc,String factory,String source,boolean finished) {
        String target = finished ? "SELECT CAST(? AS text) AS batch_id" : """
                SELECT o.batch_id FROM pending_semi_outputs o JOIN finished_goods_batches b
                  ON b.factory_id=o.factory_id AND b.id=o.batch_id AND b.unit_cost IS NULL AND b.deleted_at IS NULL
                WHERE o.anchor=? AND o.factory_id=?
                """;
        var hits = jdbc.query("""
                WITH targets AS (%s), affected AS (
                    SELECT m.item_id,m.delivery_date FROM semi_cost_shipments m
                    JOIN targets t ON t.batch_id=m.batch_id WHERE m.factory_id=?
                ), dates AS (
                    SELECT delivery_date AS d FROM affected
                    UNION SELECT delivery_date FROM semi_cost_shipments
                    WHERE factory_id=? AND item_id IN (SELECT item_id FROM affected)
                ), documents AS (
                    SELECT d,v.voucher_number AS ref FROM dates JOIN vouchers v
                      ON v.factory_id=? AND v.voucher_date>=date_trunc('month',d)
                      AND v.voucher_date<date_trunc('month',d)+interval '1 month'
                    WHERE v.deleted_at IS NULL AND v.status='POSTED' AND v.original_voucher_id IS NULL
                      AND v.source_business_type IS DISTINCT FROM 'VOUCHER_REVERSAL' AND v.source_business_type IS DISTINCT FROM 'COST_ADJUSTMENT' AND v.voucher_type='COST_CARRYOVER'
                    UNION ALL
                    SELECT d,x.id FROM dates JOIN voucher_export_records x
                      ON x.factory_id=? AND d BETWEEN x.period_start AND x.period_end
                    WHERE x.deleted_at IS NULL AND x.export_type IN ('INCOME_STATEMENT','SEQUENTIAL_LEDGER',
                        'CHRONOLOGICAL_LEDGER','GENERAL_LEDGER','SUBSIDIARY_LEDGER','KINGDEE_IMPORT_TEMPLATE',
                        'VOUCHER','VOUCHERS')
                )
                SELECT to_char(d,'YYYY-MM'),ref FROM documents ORDER BY d,ref LIMIT 1
                """.formatted(target),(rs,n) -> new PostedShipment(rs.getString(1),rs.getString(2)),
                finished ? new Object[]{source,factory,factory,factory,factory}
                        : new Object[]{source,factory,factory,factory,factory,factory});
        return hits.isEmpty() ? null : hits.getFirst();
    }

    private void refreshOrderItems(String factory,String entry) {
        refreshOrderItems(jdbc, factory, entry, false);
    }

    static void refreshOrderItems(JdbcTemplate jdbc, String factory, String entry, boolean finishedInbound) {
        String effects = finishedInbound ? "pending_finished_cost_effects" : "pending_semi_cost_effects";
        // A split delivery has one sales quantity but several physical cost movements.
        jdbc.update("""
                WITH lines AS (
                    SELECT item_id,line_id,delivered_quantity,sum(quantity_used*unit_cost) amount,
                           bool_and(unit_cost IS NOT NULL AND quantity_used IS NOT NULL AND quantity_used>0
                               AND order_unit IS NOT NULL AND unit IS NOT NULL AND order_unit=unit) complete
                    FROM semi_cost_shipments WHERE factory_id=? AND item_id IN (
                      SELECT m.item_id FROM semi_cost_shipments m JOIN %s e
                        ON e.target_id=m.batch_id AND e.kind='FINISHED' AND e.entry_id=? WHERE m.factory_id=?)
                    GROUP BY item_id,line_id,delivered_quantity
                ), prices AS (
                    SELECT item_id,CASE WHEN bool_and(complete) THEN round(sum(amount)/sum(delivered_quantity),4) END price
                    FROM lines GROUP BY item_id
                ), audit AS (
                    INSERT INTO %s
                    SELECT ?,'ORDER_ITEM',CAST(i.id AS text),i.cost_unit_price,p.price
                    FROM prices p JOIN sales_order_items i ON i.id=p.item_id
                    JOIN sales_orders so ON so.id=i.sales_order_id AND so.factory_id=?
                    WHERE NOT EXISTS (SELECT 1 FROM semi_cost_shipments s JOIN batch_lineage_edges b
                        ON b.factory_id=s.factory_id AND b.source_id=s.batch_id AND b.deleted_at IS NULL
                        AND b.meta->>'deliveryItemId'=CAST(s.line_id AS text)
                        WHERE s.factory_id=so.factory_id AND s.item_id=i.id AND b.meta->>'costOrderFrozen'='true')
                    RETURNING target_id,new_price
                )
                UPDATE sales_order_items i SET cost_unit_price=a.new_price,updated_at=now()
                FROM audit a WHERE i.id=CAST(a.target_id AS bigint)
                """.formatted(effects,effects),factory,entry,factory,entry,factory);
    }
}
