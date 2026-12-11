package com.cretas.aims.service.inventory;

import java.util.List;

/**
 * SP11: 进销存台账期末快照服务.
 *
 * <p>在月结 (AccountingPeriod confirmClose) 时调用 {@link #createForPeriod},
 * 快照当期各物料期末结存, 作为下一期期初.
 */
public interface InventoryLedgerSnapshotService {

    /**
     * 为指定会计期创建期末快照 (幂等: 同 factoryId + accountingPeriodId + materialTypeId 唯一键 upsert).
     *
     * @param factoryId         工厂 ID
     * @param accountingPeriodId 会计期 ID
     */
    void createForPeriod(String factoryId, String accountingPeriodId);

    /**
     * Repair a CLOSED period that has no inventory snapshots. The operation is
     * idempotent: an existing snapshot set is returned as-is and is never
     * overwritten.
     */
    RepairResult repairMissingInventorySnapshots(String factoryId, String accountingPeriodId);

    record RepairResult(String factoryId, String accountingPeriodId, int created,
                        int existing, List<String> materialTypeIds) {
    }

    /** Opening came from the previous month's live PERIOD_CLOSE snapshots. */
    String OPENING_PREVIOUS_PERIOD_SNAPSHOT = "PREVIOUS_PERIOD_SNAPSHOT";

    /**
     * No earlier live PERIOD_CLOSE snapshot exists, so the opening came from the
     * ledger's own no-snapshot resolution (batch balances rolled back to the period start).
     */
    String OPENING_LEDGER_NO_SNAPSHOT = "LEDGER_NO_SNAPSHOT_RESOLUTION";

    /**
     * Regenerate the PERIOD_CLOSE inventory snapshots of an already CLOSED period
     * from the strict ledger: the period's live rows are soft-deleted and a fresh
     * set is inserted, in one transaction, under the same accounting-period row
     * lock that {@link #repairMissingInventorySnapshots} takes. Period status,
     * vouchers and batches are not written. Before the period row it takes the
     * factory-level lock that confirm-close and reopen take, so it does not
     * interleave with a close of another period of the same factory.
     *
     * <p>Only this one period is rewritten. Regenerating June does not change
     * July: callers run the months in ascending order, and a later month whose
     * opening no longer equals the regenerated closing is corrected by
     * regenerating that later month.
     *
     * <p>Idempotent: a second call leaves the same live quantities and reports
     * {@code changedRows == 0}.
     *
     * @param operatorUserId authenticated user recorded in the audit trail
     */
    RegenerateResult regenerateInventorySnapshots(String factoryId, String accountingPeriodId,
                                                  Long operatorUserId);

    /**
     * @param month         the period as {@code yyyy-MM}
     * @param softDeleted   live rows retired by this call
     * @param inserted      rows written by this call
     * @param changedRows   materials whose closing quantity differs between the retired
     *                      and the inserted set (a material present on one side only counts)
     * @param openingSource {@link #OPENING_PREVIOUS_PERIOD_SNAPSHOT} or
     *                      {@link #OPENING_LEDGER_NO_SNAPSHOT}
     */
    record RegenerateResult(String periodId, String month, int softDeleted, int inserted,
                            int changedRows, String openingSource) {
    }
}
