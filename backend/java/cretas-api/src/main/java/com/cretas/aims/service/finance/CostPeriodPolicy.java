package com.cretas.aims.service.finance;

import com.cretas.aims.dto.finance.VoucherEntrySpec;
import com.cretas.aims.entity.enums.VoucherType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.service.voucher.VoucherService;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Steve 12-16: preserve reported figures by default. Only cost entry treats pending close as open. */
public record CostPeriodPolicy(Mode mode, boolean freezePending) {
    public enum Mode { A, B, C }

    static CostPeriodPolicy read(JdbcTemplate jdbc, String factory) {
        return jdbc.query("SELECT mode,freeze_pending FROM cost_period_policy WHERE factory_id=?",
                (rs,n) -> new CostPeriodPolicy(effectiveMode(rs.getString(1)),rs.getBoolean(2)),factory)
                .stream().findFirst().orElse(new CostPeriodPolicy(Mode.A,false));
    }

    private static Mode effectiveMode(String value) {
        return "C".equals(value) ? Mode.C : Mode.A; // Legacy B cannot restate a closed month.
    }

    static CostPeriodPolicy submitted(JdbcTemplate jdbc, String factory, String entry) {
        return jdbc.queryForObject("""
                SELECT context_json->>'costMode', (context_json->>'freezePending')::boolean
                FROM approval_workflow_instances w
                WHERE w.factory_id=? AND w.business_entity_id=? AND w.status='APPROVED'
                  AND w.module_code='INVENTORY_ADJUSTMENT'
                """, (rs,n) -> new CostPeriodPolicy(effectiveMode(rs.getString(1)),rs.getBoolean(2)),factory,entry);
    }

    void requireAdjustment() {
        if (mode==Mode.C) throw blocked("REOPEN");
    }

    private static BusinessException blocked(String reason) {
        return new BusinessException(409,ErrorMessages.text("fgCost."+reason))
                .withCode("COST_"+reason).withHint(ErrorMessages.text("fgCost."+reason+".hint"));
    }

    // Only initially unknown lots are priced. Their previous posted COGS contribution was zero.
    // A sales quote or a stale order price is never the basis of the journal.
    void adjust(JdbcTemplate jdbc, VoucherService vouchers, String factory, String entry, long reviewer) {
        requireAdjustment();
        String effects = entry.startsWith("FC-") ? "pending_finished_cost_effects" : "pending_semi_cost_effects";
        record Delta(LocalDate month, BigDecimal amount, boolean valid) {}
        // Retain the submitted pending-close rule, but always respect actual closures and postings.
        String locks = freezePending ? """
                SELECT * FROM cost_hard_locked_months UNION
                SELECT factory_id,make_date(year,month,1) FROM accounting_periods
                WHERE deleted_at IS NULL AND status='PENDING_CLOSE'
                """ : "SELECT * FROM cost_hard_locked_months";
        var deltas = jdbc.query("""
                WITH cost_locked_months AS (%s)
                SELECT c.month_start,round(sum(m.quantity_used*(e.new_price-coalesce(e.old_price,0))),2),
                       bool_and(m.quantity_used IS NOT NULL AND m.quantity_used>0)
                FROM semi_cost_shipments m JOIN %s e ON e.target_id=m.batch_id AND e.kind='FINISHED' AND e.entry_id=?
                JOIN cost_locked_months c ON c.factory_id=m.factory_id AND c.month_start=date_trunc('month',m.delivery_date)
                WHERE m.factory_id=? GROUP BY c.month_start ORDER BY c.month_start
                """.formatted(locks,effects),(rs,n) -> new Delta(rs.getDate(1).toLocalDate(),rs.getBigDecimal(2),
                rs.getBoolean(3)),entry,factory);
        LocalDate today = LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"));
        if (deltas.stream().anyMatch(d -> d.amount()!=null && d.amount().signum()>0) && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM cost_locked_months WHERE factory_id=? AND month_start=?)
                """,Boolean.class,factory,today.withDayOfMonth(1)))) throw blocked("NO_OPEN_MONTH");
        for (var d : deltas) {
            if (!d.valid() || d.amount()==null || d.amount().signum()<0) throw blocked("DELTA");
            if (d.amount().signum()==0) {
                jdbc.update("INSERT INTO cost_period_adjustments VALUES(?,?,?,?,NULL,0)",factory,entry,d.month(),today);
                continue;
            }
            String month = java.time.YearMonth.from(d.month()).toString();
            String text = month+" 销售成本补差";
            var voucher = vouchers.createManual(factory,VoucherType.COST_CARRYOVER,today,List.of(
                    new VoucherEntrySpec("6401","主营业务成本",d.amount(),null,text),
                    new VoucherEntrySpec("1405","库存商品",null,d.amount(),text)),
                    "COST_ADJUSTMENT",entry+"-"+month,text,reviewer);
            jdbc.update("INSERT INTO cost_period_adjustments VALUES(?,?,?,?,?,?)",
                    factory,entry,d.month(),today,voucher.getId(),d.amount());
        }
        // Preserve the historical shipment separately from the order-date projection.
        jdbc.update("""
                WITH cost_locked_months AS (%s)
                UPDATE batch_lineage_edges b SET meta=b.meta ||
                  jsonb_strip_nulls(jsonb_build_object('costAdjustedMonth',CASE WHEN c.month_start IS NOT NULL
                    THEN to_char(CAST(? AS date),'YYYY-MM') END,'costOrderAdjustedMonth',to_char(CAST(? AS date),'YYYY-MM'),
                    'costOrderFrozen',true,'costEntryId',CAST(? AS text)))
                FROM semi_cost_shipments m JOIN %s e ON e.target_id=m.batch_id AND e.kind='FINISHED' AND e.entry_id=?
                LEFT JOIN cost_locked_months c ON c.factory_id=m.factory_id AND c.month_start=date_trunc('month',m.delivery_date)
                WHERE m.factory_id=? AND b.factory_id=m.factory_id AND b.source_id=m.batch_id
                  AND b.edge_type='FINISHED_TO_SHIPMENT' AND b.deleted_at IS NULL
                  AND b.meta->>'deliveryItemId'=CAST(m.line_id AS text)
                  AND (c.month_start IS NOT NULL OR EXISTS (SELECT 1 FROM cost_locked_months k
                    WHERE k.factory_id=m.factory_id AND k.month_start=date_trunc('month',m.order_date)))
                """.formatted(locks,effects),today,today,entry,entry,factory);
    }
}
