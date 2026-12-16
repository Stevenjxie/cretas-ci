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

    public record Pool(String stockId, String batch, String product, BigDecimal quantity,
                       String unit, long version, long shipments) {}

    private static final String POOL = """
            SELECT b.id,b.batch_number,b.product_type_id,b.produced_quantity,b.unit,b.version,
                (SELECT count(DISTINCT m.line_id) FROM semi_cost_shipments m
                 WHERE m.factory_id=b.factory_id AND m.batch_id=b.id) shipments
            FROM finished_goods_batches b
            WHERE b.factory_id=? AND b.production_plan_id IS NULL AND b.unit_cost IS NULL
              AND b.deleted_at IS NULL AND NOT EXISTS (
                SELECT 1 FROM pending_finished_cost_entries a WHERE a.factory_id=b.factory_id AND a.batch_id=b.id)
            """;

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
        return jdbc.query(POOL + (id == null ? " ORDER BY b.id" : " AND b.id=? FOR UPDATE OF b"),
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
        em.flush();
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
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM pending_finished_cost_entries WHERE factory_id=? AND idempotency_key=?)
                """,Boolean.class,factory,key))) throw error(409,"DUPLICATE");
        var candidates = pools(factory,id);
        if (candidates.size()!=1 || candidates.getFirst().version()!=input.version()) throw error(409,"STALE");
        Pool row = candidates.getFirst();
        if (row.quantity()==null || row.quantity().signum()<=0 || row.unit()==null || row.unit().isBlank()
                || input.unit()==null || !units.areEquivalent(factory,row.unit(),input.unit())) throw error(409,"UNIT");

        String entry = "FC-"+UUID.randomUUID();
        long version = row.version()+1;
        jdbc.update("""
                INSERT INTO pending_finished_cost_entries(id,factory_id,batch_id,unit,quantity,unit_cost,
                  document_ref,attachment_ref,effective_version,idempotency_key,entered_by)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """,entry,factory,id,row.unit(),row.quantity(),price,input.documentRef().trim(),
                input.attachmentRef(),version,key,author);
        if (closed(factory,id)) {
            var instance = workflow.startWorkflowIfConfigured(factory,"INVENTORY_ADJUSTMENT",entry,
                    Map.of("requestType","FINISHED_COST_ADJUSTMENT","batch",row.batch(),"batchId",id,
                            "unit",row.unit(),"quantity",row.quantity()),author)
                    .filter(w -> w.getStatus()==ApprovalWorkflowInstance.InstanceStatus.RUNNING && w.getId()!=null)
                    .orElseThrow(() -> error(409,"APPROVAL"));
            jdbc.update("UPDATE pending_finished_cost_entries SET workflow_id=? WHERE factory_id=? AND id=?",
                    instance.getId(),factory,entry);
            return new PendingSemiCostService.Result(entry,version,0,instance.getId(),List.of());
        }
        if (jdbc.update("""
                UPDATE finished_goods_batches SET unit_cost=?,version=version+1,updated_at=now()
                WHERE factory_id=? AND id=? AND version=? AND deleted_at IS NULL
                  AND production_plan_id IS NULL AND unit_cost IS NULL
                """,price,factory,id,row.version())!=1) throw error(409,"STALE");
        jdbc.update("INSERT INTO pending_finished_cost_effects VALUES(?,'FINISHED',?,NULL,?)",entry,id,price);
        PendingSemiCostService.refreshOrderItems(jdbc,factory,entry,true);
        consistency.invalidateCostIndicators(factory);
        return new PendingSemiCostService.Result(entry,version,1,null,List.of());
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
                SELECT EXISTS(SELECT 1 FROM dates JOIN accounting_periods p
                    ON p.year=extract(year FROM d) AND p.month=extract(month FROM d)
                    WHERE p.factory_id=? AND p.deleted_at IS NULL AND p.status<>'OPEN')
                """,Boolean.class,factory,id,factory,id,factory,id,factory,id,id,factory));
    }
}
