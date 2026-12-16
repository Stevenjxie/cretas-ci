package com.cretas.aims.service.finance;

import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.workflow.ApprovalWorkflowInstance;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.workflow.WorkflowEngineService;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PendingFinishedCostService {
    private final UnitContractService units;
    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final UserRepository users;
    private final PermissionService permissions;
    private final WorkflowEngineService workflow;
    private final ProductionCostConsistency consistency;
    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private com.cretas.aims.service.voucher.VoucherService vouchers;

    public CostPeriodPolicy policy(String factory) {
        actor(factory);
        return CostPeriodPolicy.read(jdbc,factory);
    }

    @Transactional
    public CostPeriodPolicy configure(String factory,CostPeriodPolicy policy) {
        long author = actor(factory);
        users.findByIdAndFactoryId(author,factory)
                .filter(u -> "factory_super_admin".equalsIgnoreCase(u.getRoleCode()))
                .orElseThrow(() -> error(403,"POLICY_ADMIN"));
        if (policy.mode()==CostPeriodPolicy.Mode.B) throw error(400,"RESTATE_DISABLED");
        if (policy.mode()==null) throw error(400,"INVALID");
        ProductionCostConsistency.lockFactory(em,factory);
        var old = CostPeriodPolicy.read(jdbc,factory);
        if (old.equals(policy)) return old;
        jdbc.update("""
                INSERT INTO cost_period_policy_history(factory_id,changed_by,old_mode,new_mode,old_freeze_pending,new_freeze_pending)
                VALUES(?,?,?,?,?,?)
                """,factory,author,old.mode().name(),policy.mode().name(),old.freezePending(),policy.freezePending());
        jdbc.update("""
                INSERT INTO cost_period_policy(factory_id,mode,freeze_pending,updated_by) VALUES(?,?,?,?)
                ON CONFLICT(factory_id) DO UPDATE SET mode=excluded.mode,freeze_pending=excluded.freeze_pending,
                    updated_by=excluded.updated_by,updated_at=now()
                """,factory,policy.mode().name(),policy.freezePending(),author);
        return policy;
    }

    public record Pool(String stockId, String batch, String product, BigDecimal quantity,
                       String unit, long version, long shipments) {}

    private static final String POOL = """
            SELECT b.id,b.batch_number,b.product_type_id,b.produced_quantity,b.unit,b.version,
                (SELECT count(DISTINCT m.line_id) FROM semi_cost_shipments m
                 WHERE m.factory_id=b.factory_id AND m.batch_id=b.id) shipments
            FROM finished_goods_batches b
            WHERE b.factory_id=? AND b.production_plan_id IS NULL AND b.unit_cost IS NULL
              AND b.deleted_at IS NULL AND NOT EXISTS (
                SELECT 1 FROM pending_finished_cost_entries a WHERE a.factory_id=b.factory_id AND a.batch_id=b.id AND a.rejected_at IS NULL)
            """;

    private static final String HAS_SOURCE = """
            EXISTS (SELECT 1 FROM finished_cost_sources s WHERE s.factory_id=b.factory_id AND s.batch_id=b.id)
            """;

    public record Waiting(String stockId, String batch, String sourceId, boolean ready) {}

    @Transactional(readOnly = true)
    public List<Waiting> waiting(String factory) {
        actor(factory);
        return jdbc.query("""
                SELECT b.id,b.batch_number,s.source_id,coalesce(src.unit_cost>0 AND src.unit=b.unit,false)
                FROM finished_goods_batches b
                JOIN finished_cost_sources s ON s.factory_id=b.factory_id AND s.batch_id=b.id
                LEFT JOIN finished_goods_batches src ON s.can_inherit AND src.factory_id=b.factory_id AND src.id=s.source_id
                    AND src.deleted_at IS NULL AND src.product_type_id=b.product_type_id
                WHERE b.factory_id=? AND b.unit_cost IS NULL AND b.deleted_at IS NULL AND b.production_plan_id IS NULL
                  AND NOT EXISTS (SELECT 1 FROM pending_finished_cost_entries a WHERE a.factory_id=b.factory_id
                    AND a.batch_id=b.id AND a.rejected_at IS NULL)
                ORDER BY b.id,s.source_id
                """,(rs,n) -> new Waiting(rs.getString(1),rs.getString(2),rs.getString(3),rs.getBoolean(4)),factory);
    }

    // Only a server-resolved source can price a descendant. In particular, a rejected
    // return adjustment can be resubmitted without opening the batch to manual pricing.
    @Transactional
    public PendingSemiCostService.Result inherit(String factory,String id) {
        long author = actor(factory);
        ProductionCostConsistency.lockFactory(em,factory);
        record Source(Pool row,String source,BigDecimal price) {}
        var sources = jdbc.query("""
                SELECT b.id,b.batch_number,b.product_type_id,b.produced_quantity,b.unit,b.version,
                       src.id,src.unit_cost
                FROM finished_goods_batches b JOIN finished_cost_sources s
                  ON s.factory_id=b.factory_id AND s.batch_id=b.id
                JOIN finished_goods_batches src ON s.can_inherit AND src.factory_id=b.factory_id AND src.id=s.source_id
                  AND src.deleted_at IS NULL AND src.product_type_id=b.product_type_id
                WHERE b.factory_id=? AND b.id=? AND b.deleted_at IS NULL AND b.unit_cost IS NULL
                  AND b.production_plan_id IS NULL AND src.unit_cost>0 AND src.unit=b.unit
                  AND NOT EXISTS (SELECT 1 FROM pending_finished_cost_entries a WHERE a.factory_id=b.factory_id
                    AND a.batch_id=b.id AND a.rejected_at IS NULL)
                FOR UPDATE OF b,src
                """,(rs,n) -> new Source(new Pool(rs.getString(1),rs.getString(2),rs.getString(3),
                        rs.getBigDecimal(4),rs.getString(5),rs.getLong(6),0),rs.getString(7),rs.getBigDecimal(8)),factory,id);
        if (sources.size()!=1) throw error(409,"STALE");
        var source = sources.getFirst();
        var row = source.row();
        return record(factory,id,new PendingSemiCostService.Entry(source.price(),source.source(),null,
                row.version(),"inherit-"+UUID.randomUUID(),row.unit()),author,row);
    }

    public static BusinessException knownCost() {
        return error(409,"KNOWN");
    }

    public static BusinessException invalidInbound() {
        return error(400,"INVALID");
    }

    private static BusinessException error(int status, String reason) {
        String key = "fgCost." + reason;
        return new BusinessException(status, ErrorMessages.text(key))
                .withCode("FG_COST_" + reason).withHint(ErrorMessages.text(key + ".hint"));
    }

    private long actor(String factory) {
        var actor = AuthenticatedActor.fromCurrentExecution()
                .filter(a -> !a.isPlatformAdmin() && factory.equals(a.factoryId()))
                .orElseThrow(() -> error(403,"DENIED"));
        users.findByIdAndFactoryId(actor.id(),factory)
                .filter(u -> Boolean.TRUE.equals(u.getIsActive()) && permissions.hasPermission(u,"finance:read_write"))
                .orElseThrow(() -> error(403,"DENIED"));
        return actor.id();
    }

    private List<Pool> pools(String factory, String id) {
        return jdbc.query(POOL + " AND NOT " + HAS_SOURCE + (id == null ? " ORDER BY b.id" : " AND b.id=? FOR UPDATE OF b"),
                (rs,n) -> new Pool(rs.getString(1),rs.getString(2),rs.getString(3),rs.getBigDecimal(4),
                        rs.getString(5),rs.getLong(6),rs.getLong(7)),
                id == null ? new Object[]{factory} : new Object[]{factory,id});
    }

    @Transactional(readOnly = true)
    public List<Pool> list(String factory) {
        actor(factory);
        return pools(factory,null);
    }

    // The caller owns the receipt transaction. Use the actual persisted stock unit and version.
    @Transactional
    public void atInbound(FinishedGoodsBatch batch, BigDecimal cost, String document) {
        actor(batch.getFactoryId());
        if (batch.getUnitCost()!=null || batch.getProductionPlanId()!=null) throw knownCost();
        em.flush();
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM finished_cost_sources WHERE factory_id=? AND batch_id=?)",
                Boolean.class,batch.getFactoryId(),batch.getId()))) throw knownCost();
        enter(batch.getFactoryId(),batch.getId(),new PendingSemiCostService.Entry(
                cost,document,null,batch.getVersion(),"inbound-"+UUID.randomUUID(),batch.getUnit()));
        if (em.contains(batch)) em.refresh(batch);
    }

    @Transactional
    public PendingSemiCostService.Result enter(String factory, String id, PendingSemiCostService.Entry input) {
        long author = actor(factory);
        BigDecimal price = input.unitCost();
        if (price == null || price.signum() <= 0 || price.scale()>4 || price.precision()-price.scale()>10
                || input.documentRef()==null || input.documentRef().isBlank() || input.documentRef().length()>200
                || input.idempotencyKey()==null || input.idempotencyKey().isBlank() || input.idempotencyKey().length()>100
                || input.version()==null || input.version()<0 || id==null || id.isBlank()
                || (input.attachmentRef()!=null && input.attachmentRef().length()>500)) throw error(400,"INVALID");
        ProductionCostConsistency.lockFactory(em,factory);
        String key = input.idempotencyKey().trim();
        var replay = jdbc.query("""
                SELECT id,effective_version,workflow_id,
                    batch_id=? AND unit_cost=? AND document_ref=? AND attachment_ref IS NOT DISTINCT FROM ?
                    AND effective_version=? AND request_unit=? AND entered_by=? AS identical
                FROM pending_finished_cost_entries WHERE factory_id=? AND idempotency_key=?
                """,(rs,n) -> {
                    if (!rs.getBoolean("identical")) throw error(409,"DUPLICATE");
                    String workflowId = rs.getString("workflow_id");
                    return new PendingSemiCostService.Result(rs.getString("id"),rs.getLong("effective_version"),
                            workflowId==null ? 1 : 0,workflowId,List.of());
                },id,price,input.documentRef().trim(),input.attachmentRef(),input.version()+1,input.unit(),author,factory,key);
        if (!replay.isEmpty()) return replay.getFirst();
        var candidates = pools(factory,id);
        if (candidates.size()!=1 || candidates.getFirst().version()!=input.version()) throw error(409,"STALE");
        Pool row = candidates.getFirst();
        if (row.quantity()==null || row.quantity().signum()<=0 || row.unit()==null || row.unit().isBlank()
                || input.unit()==null || input.unit().length()>16 || !units.areEquivalent(factory,row.unit(),input.unit())) throw error(409,"UNIT");

        return record(factory,id,input,author,row);
    }

    // A return carries the source price. No warehouse operator can select a different price.
    // If its inventory period is frozen, hold that inherited value for approval.
    @Transactional
    public void holdClosedReturn(FinishedGoodsBatch batch,String reference) {
        String factory = batch.getFactoryId();
        ProductionCostConsistency.lockFactory(em,factory);
        em.flush();
        if (!closed(factory,batch.getId())) return;
        long author = AuthenticatedActor.fromCurrentExecution()
                .filter(a -> !a.isPlatformAdmin() && factory.equals(a.factoryId()))
                .orElseThrow(() -> error(403,"DENIED")).id();
        BigDecimal price = batch.getUnitCost();
        batch.setUnitCost(null);
        em.flush();
        var row = new Pool(batch.getId(),batch.getBatchNumber(),batch.getProductTypeId(),
                batch.getProducedQuantity(),batch.getUnit(),batch.getVersion(),0);
        record(factory,batch.getId(),new PendingSemiCostService.Entry(price,reference,null,
                row.version(),"return-"+UUID.randomUUID(),row.unit()),author,row);
    }

    private PendingSemiCostService.Result record(String factory,String id,PendingSemiCostService.Entry input,
                                                  long author,Pool row) {
        BigDecimal price = input.unitCost();
        String key = input.idempotencyKey().trim();
        String entry = "FC-"+UUID.randomUUID();
        long version = row.version()+1;
        jdbc.update("""
                INSERT INTO pending_finished_cost_entries(id,factory_id,batch_id,unit,quantity,unit_cost,
                  document_ref,attachment_ref,effective_version,idempotency_key,entered_by,request_unit)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """,entry,factory,id,row.unit(),row.quantity(),price,input.documentRef().trim(),
                input.attachmentRef(),version,key,author,input.unit());
        var posted = PendingSemiCostService.postedShipment(jdbc,factory,id,true);
        if (posted!=null || closed(factory,id)) {
            var policy = CostPeriodPolicy.read(jdbc,factory);
            policy.requireAdjustment();
            var instance = workflow.startWorkflowIfConfigured(factory,"INVENTORY_ADJUSTMENT",entry,
                    Map.of("costMode",policy.mode().name(),"freezePending",policy.freezePending(),
                            "requestType","FINISHED_COST_ADJUSTMENT","batch",row.batch(),"batchId",id,
                            "unit",row.unit(),"quantity",row.quantity()),author)
                    .filter(w -> w.getStatus()==ApprovalWorkflowInstance.InstanceStatus.RUNNING && w.getId()!=null)
                    .orElseThrow(() -> posted==null ? error(409,"APPROVAL") : posted.unavailable());
            jdbc.update("UPDATE pending_finished_cost_entries SET workflow_id=? WHERE factory_id=? AND id=?",
                    instance.getId(),factory,entry);
            return new PendingSemiCostService.Result(entry,version,0,instance.getId(),List.of());
        }
        apply(factory,entry,id,price,row.version(),null);
        return new PendingSemiCostService.Result(entry,version,1,null,List.of());
    }

    // Called inside the OA idempotency transaction. Intermediate nodes have no financial effect.
    @Transactional
    public void decide(ApprovalWorkflowInstance instance,long reviewer,
                       com.cretas.aims.entity.workflow.ApprovalHistory.HistoryAction action,
                       String role,String notes,String node) {
        if (instance.getInitiatedBy().equals(reviewer)) throw error(403,"SELF_APPROVAL");
        String factory = instance.getFactoryId();
        String entry = instance.getBusinessEntityId();
        ProductionCostConsistency.lockFactory(em,factory);
        var requests = jdbc.query("""
                SELECT a.batch_id,a.unit_cost,a.quantity,a.unit FROM pending_finished_cost_entries a
                WHERE a.factory_id=? AND a.id=? AND a.workflow_id=? AND a.entered_by=? AND a.rejected_at IS NULL
                FOR UPDATE
                """,(rs,n) -> new Request(rs.getString(1),rs.getBigDecimal(2),rs.getBigDecimal(3),rs.getString(4)),
                factory,entry,instance.getId(),instance.getInitiatedBy());
        if (requests.size()!=1) throw error(409,"STALE");
        var decision = workflow.transitionNode(instance.getId(),reviewer,role,action,notes,node);
        if (decision.getStatus()==ApprovalWorkflowInstance.InstanceStatus.REJECTED) {
            jdbc.update("UPDATE pending_finished_cost_entries SET rejected_at=now() WHERE factory_id=? AND id=?",factory,entry);
        } else if (decision.getStatus()==ApprovalWorkflowInstance.InstanceStatus.APPROVED) {
            em.flush();
            var request = requests.getFirst();
            // Shipping can advance the stock version during review. Revalidate the cost basis under lock.
            var versions = jdbc.queryForList("""
                    SELECT version FROM finished_goods_batches WHERE factory_id=? AND id=?
                    AND produced_quantity=? AND unit=? FOR UPDATE
                    """,Long.class,factory,request.id(),request.quantity(),request.unit());
            if (versions.size()!=1) throw error(409,"STALE");
            apply(factory,entry,request.id(),request.price(),versions.getFirst(),reviewer);
        }
    }

    private record Request(String id,BigDecimal price,BigDecimal quantity,String unit) {}

    private void apply(String factory,String entry,String id,BigDecimal price,long version,Long reviewer) {
        if (jdbc.update("""
                UPDATE finished_goods_batches SET unit_cost=?,version=version+1,updated_at=now()
                WHERE factory_id=? AND id=? AND version=? AND deleted_at IS NULL
                  AND production_plan_id IS NULL AND unit_cost IS NULL
                """,price,factory,id,version)!=1) throw error(409,"STALE");
        jdbc.update("INSERT INTO pending_finished_cost_effects VALUES(?,'FINISHED',?,NULL,?)",entry,id,price);
        if (reviewer!=null) CostPeriodPolicy.submitted(jdbc,factory,entry).adjust(jdbc,vouchers,factory,entry,reviewer);
        PendingSemiCostService.refreshOrderItems(jdbc,factory,entry,true);
        consistency.invalidateCostIndicators(factory);
    }

    private boolean closed(String factory,String id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                WITH affected AS (SELECT * FROM semi_cost_shipments WHERE factory_id=? AND batch_id=?),
                dates(d) AS (
                    SELECT production_date FROM finished_goods_batches WHERE factory_id=? AND id=?
                    UNION SELECT occurred_at FROM finished_goods_inbound_ledger
                        WHERE factory_id=? AND finished_goods_batch_id=? AND deleted_at IS NULL
                    UNION SELECT order_date FROM affected
                    UNION SELECT delivery_date FROM affected
                    UNION SELECT event_time FROM affected
                    UNION SELECT r.delivery_date FROM sales_delivery_records r
                        JOIN sales_delivery_items i ON i.delivery_record_id=r.id AND i.deleted_at IS NULL
                        WHERE r.factory_id=? AND r.deleted_at IS NULL AND r.status IN ('SHIPPED','DELIVERED')
                          AND (i.finished_goods_batch_id=? OR EXISTS (
                            SELECT 1 FROM sales_delivery_item_batch_allocations a WHERE a.factory_id=r.factory_id
                              AND a.delivery_item_id=CAST(i.id AS varchar) AND a.finished_goods_batch_id=?
                              AND a.deleted_at IS NULL))
                )
                SELECT EXISTS(SELECT 1 FROM dates JOIN cost_locked_months p
                    ON p.month_start=date_trunc('month',d) WHERE p.factory_id=?)
                """,Boolean.class,factory,id,factory,id,factory,id,factory,id,id,factory));
    }
}
