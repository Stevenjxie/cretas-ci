package com.cretas.aims.service.finance;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class InventorySnapshotSkipQuery {
    private final JdbcTemplate jdbc;
    private static final Set<String> REASONS = Set.of("INVALID_SETTLEMENT_REVERSAL",
            "OWNERSHIP_UNRESOLVED", "LEGACY_OWNERSHIP_UNKNOWN", "NEGATIVE_OWN_STOCK");

    // Match finance_sources.SKIPS_SQL. Pick one audit before expansion so an empty rebuild clears old skips.
    private static final String SQL = """
            SELECT p.id, item.key, item.value
            FROM accounting_periods p
            CROSS JOIN LATERAL (
                SELECT o.new_value FROM operation_logs o
                WHERE o.factory_id = p.factory_id AND o.module = 'FINANCE'
                  AND o.entity_type = 'AccountingPeriod'
                  AND o.action IN ('CREATE_INVENTORY_SNAPSHOTS', 'REGENERATE_INVENTORY_SNAPSHOTS')
                  AND o.success AND o.deleted_at IS NULL
                  AND o.entity_id = CASE WHEN length(p.id) <= 100 THEN p.id
                      ELSE 'sha256:' || encode(sha256(convert_to(p.id, 'UTF8')), 'hex') END
                ORDER BY o.created_at DESC, o.id DESC LIMIT 1
            ) audit
            CROSS JOIN LATERAL jsonb_each_text(audit.new_value->'skippedMaterials') item
            WHERE p.factory_id = ? AND p.deleted_at IS NULL AND p.status = 'CLOSED'
              AND NOT EXISTS (
                  SELECT 1 FROM inventory_ledger_snapshots live
                  WHERE live.factory_id = p.factory_id AND live.accounting_period_id = p.id
                    AND live.deleted_at IS NULL AND live.snapshot_type = 'PERIOD_CLOSE'
                    AND live.material_type_id = item.key
              )
            ORDER BY p.year, p.month, item.key LIMIT 10001
            """;

    public record Skip(String periodId, String materialId, String reason) {}

    @Transactional(readOnly = true)
    public List<Skip> list(String factoryId) {
        List<Skip> rows = jdbc.query(SQL, (rs, index) -> {
            String reason = rs.getString(3);
            return new Skip(rs.getString(1), rs.getString(2),
                    reason != null && REASONS.contains(reason) ? reason : "UNKNOWN");
        }, factoryId);
        if (rows.size() > 10000) {
            throw new IllegalStateException("Inventory snapshot skip limit exceeded");
        }
        return rows;
    }
}
