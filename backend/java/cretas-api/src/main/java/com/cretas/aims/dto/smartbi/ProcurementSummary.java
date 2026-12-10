package com.cretas.aims.dto.smartbi;

import java.math.BigDecimal;

/** Purchase amounts cover only batches whose amount can be calculated. */
public record ProcurementSummary(
        int batchCount, int pricedBatchCount, int unpricedBatchCount,
        BigDecimal totalAmount, BigDecimal averageBatchAmount, boolean amountsHidden
) {
    public ProcurementSummary hideAmounts() {
        return new ProcurementSummary(batchCount, pricedBatchCount, unpricedBatchCount, null, null, true);
    }
}
