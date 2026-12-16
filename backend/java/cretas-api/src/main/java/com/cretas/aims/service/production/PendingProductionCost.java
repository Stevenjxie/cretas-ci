package com.cretas.aims.service.production;

import com.cretas.aims.entity.ProductionInterimSettlement;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The pending mark belongs to the active interim settlement of a stopped stock plan. */
@Component
@RequiredArgsConstructor
public class PendingProductionCost {
    public static final String SUMMARY_KEY = "stopCostPending";
    public static final String ANCHORS_KEY = "stopCostPendingSemiAnchors";
    private static final String PENDING_PLANS = """
            SELECT DISTINCT p.id
            FROM production_plans p
            JOIN production_interim_settlement s
              ON s.factory_id = p.factory_id AND s.production_plan_id = p.id
            WHERE p.factory_id = :factoryId AND p.status = 'COMPLETED'
              AND p.deleted_at IS NULL AND s.deleted_at IS NULL
              AND jsonb_extract_path_text(s.summary, CAST(:summaryKey AS text)) = 'true'
            """;
    private static final String PENDING_SHIPMENT_LINES = """
            WITH pending_anchors AS (
                SELECT DISTINCT jsonb_array_elements_text(s.summary -> CAST(:anchorsKey AS text)) AS anchor
                FROM production_interim_settlement s
                JOIN production_plans p ON p.id = s.production_plan_id AND p.factory_id = s.factory_id
                WHERE s.factory_id = :factoryId AND p.status = 'COMPLETED'
                  AND s.deleted_at IS NULL AND p.deleted_at IS NULL
                  AND jsonb_extract_path_text(s.summary, CAST(:summaryKey AS text)) = 'true'
            )
            SELECT DISTINCT i.id AS shipment_line_id, COALESCE(shipped.meta->>'costAdjustedMonth',shipped.meta->>'costOrderAdjustedMonth') adjusted_month, COALESCE(explicit_item.id, legacy_item.id) AS sales_order_item_id
            FROM sales_delivery_records r
            JOIN sales_delivery_items i ON i.delivery_record_id = r.id AND i.deleted_at IS NULL
            LEFT JOIN sales_orders so ON so.id = r.sales_order_id AND so.factory_id = r.factory_id AND so.deleted_at IS NULL
            LEFT JOIN sales_order_items explicit_item ON explicit_item.id = i.sales_order_item_id
                AND explicit_item.sales_order_id = so.id AND explicit_item.product_type_id = i.product_type_id
                AND explicit_item.deleted_at IS NULL
            LEFT JOIN LATERAL (
                SELECT MIN(only_item.id) AS id FROM sales_order_items only_item
                WHERE only_item.sales_order_id = so.id AND only_item.product_type_id = i.product_type_id
                    AND only_item.deleted_at IS NULL
                HAVING COUNT(*) = 1
            ) legacy_item ON i.sales_order_item_id IS NULL
            JOIN batch_lineage_edges shipped ON shipped.factory_id = r.factory_id AND shipped.target_id = r.id
                AND shipped.target_type = 'SHIPMENT_RECORD' AND shipped.source_type = 'FINISHED_BATCH'
                AND shipped.edge_type = 'FINISHED_TO_SHIPMENT' AND shipped.deleted_at IS NULL
                AND shipped.meta ->> 'shipmentCarrier' = 'SALES_DELIVERY_RECORD'
                AND shipped.meta ->> 'origin' = 'SALES_DELIVERY_SHIPMENT'
                AND shipped.meta ->> 'deliveryItemId' = CAST(i.id AS text)
            JOIN finished_goods_batches f ON f.factory_id = r.factory_id AND f.id = shipped.source_id
                AND f.product_type_id = i.product_type_id AND f.deleted_at IS NULL
            LEFT JOIN process_sheet_rows ps ON ps.factory_id = f.factory_id AND ps.plan_id = f.production_plan_id
                AND ps.row_payload ->> 'productTypeId' = f.product_type_id
                AND ps.row_payload ->> 'finished' = 'true' AND ps.deleted_at IS NULL
                AND CASE WHEN jsonb_typeof(ps.row_payload -> 'outputQuantity') = 'number'
                    AND COALESCE(jsonb_typeof(ps.row_payload -> 'sampleRetainQuantity'), 'null') IN ('number', 'null')
                    THEN (ps.row_payload ->> 'outputQuantity')::numeric
                        > COALESCE((ps.row_payload ->> 'sampleRetainQuantity')::numeric, 0)
                    ELSE FALSE END
            LEFT JOIN production_interim_settlement downstream ON downstream.factory_id = ps.factory_id
                AND downstream.production_plan_id = ps.plan_id AND downstream.posted_at = ps.interim_settled_at
                AND downstream.deleted_at IS NULL
                AND jsonb_exists(downstream.summary -> 'finishedGoodsBatchNumbers', f.batch_number)
            WHERE r.factory_id = :factoryId AND r.deleted_at IS NULL
                AND COALESCE(r.record_role, 'LEGACY') <> 'MASTER' AND r.status IN ('SHIPPED', 'DELIVERED')
                AND i.delivered_quantity > 0 AND %s BETWEEN :startDate AND :endDate
                AND (shipped.meta->>'costOrderFrozen'='true' OR (f.unit_cost IS NULL AND (f.production_plan_id IS NULL OR (downstream.id IS NOT NULL AND EXISTS (
                    SELECT 1 FROM jsonb_array_elements(CASE
                        WHEN jsonb_typeof(ps.row_payload -> 'upstreamSources') = 'array'
                        THEN ps.row_payload -> 'upstreamSources' ELSE '[]'::jsonb END) AS src(value)
                    JOIN pending_anchors a ON a.anchor = src.value ->> 'sourceBatchNumber'
                    WHERE src.value ->> 'semiFinished' = 'true'
                )))))
            """;

    private final JdbcTemplate jdbc;

    public static boolean isPending(ProductionInterimSettlement session) {
        return session.getSummary() != null && Boolean.TRUE.equals(session.getSummary().get(SUMMARY_KEY));
    }

    public Set<String> findPendingPlans(String factoryId, Collection<String> planIds) {
        if (planIds.isEmpty()) return Set.of();
        var namedJdbc = new NamedParameterJdbcTemplate(jdbc);
        return new HashSet<>(namedJdbc.queryForList(PENDING_PLANS + " AND p.id IN (:planIds)",
                Map.of("factoryId", factoryId, "summaryKey", SUMMARY_KEY, "planIds", planIds), String.class));
    }

    public int countStoppedPlans(String factoryId, LocalDate start, LocalDate end) {
        var namedJdbc = new NamedParameterJdbcTemplate(jdbc);
        return namedJdbc.queryForObject("SELECT COUNT(*) FROM (" + PENDING_PLANS
                        + " AND p.end_time >= :start AND p.end_time < :end) pending",
                Map.of("factoryId", factoryId, "summaryKey", SUMMARY_KEY, "start", start.atStartOfDay(),
                        "end", end.plusDays(1).atStartOfDay()), Integer.class);
    }

    public static String message(int count) {
        return com.cretas.aims.service.finance.FinanceReportText.say("production.costPending", count);
    }

    public record PendingShipmentLine(long shipmentLineId, Long salesOrderItemId, String adjustedMonth) {
        public PendingShipmentLine(long shipmentLineId, Long salesOrderItemId) {
            this(shipmentLineId,salesOrderItemId,null);
        }
    }

    public List<PendingShipmentLine> findPendingShipmentLines(String factoryId, LocalDate start, LocalDate end) {
        return findPendingShipmentLines(factoryId, start, end, "r.delivery_date");
    }

    public List<PendingShipmentLine> findPendingShipmentLinesByOrderDate(String factoryId, LocalDate start, LocalDate end) {
        return findPendingShipmentLines(factoryId, start, end, "so.order_date");
    }

    private List<PendingShipmentLine> findPendingShipmentLines(String factoryId, LocalDate start, LocalDate end,
                                                               String dateColumn) {
        // Delivery reports already handle missing physical costs as COST_INCOMPLETE.
        // Order reports must additionally suppress a stale sales_order_items price.
        String sql = PENDING_SHIPMENT_LINES.formatted(dateColumn)
                + ("r.delivery_date".equals(dateColumn) ? " AND ((f.production_plan_id IS NOT NULL AND f.unit_cost IS NULL) OR shipped.meta->>'costAdjustedMonth' IS NOT NULL)" : "");
        return new NamedParameterJdbcTemplate(jdbc).query(sql,
                Map.of("factoryId", factoryId, "summaryKey", SUMMARY_KEY, "anchorsKey", ANCHORS_KEY,
                        "startDate", start, "endDate", end),
                (rs, row) -> new PendingShipmentLine(rs.getLong("shipment_line_id"),
                        rs.getObject("sales_order_item_id", Long.class),rs.getString("adjusted_month")));
    }
}
