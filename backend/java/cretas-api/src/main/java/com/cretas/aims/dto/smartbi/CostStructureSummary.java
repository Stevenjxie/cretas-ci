package com.cretas.aims.dto.smartbi;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Cost-structure block of the customer dashboard (B692, Steve 2026-12-12).
 *
 * <p>Only four totals: material, labour, overhead and their sum. Material is carried as one total; no
 * per-material line, unit price or purchase price belongs here. Amounts are null when the data is
 * unavailable ({@link #unavailableReason}) or hidden by permission ({@link #amountsHidden}), never 0.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
public class CostStructureSummary {

    private String period;
    private LocalDate startDate;
    private LocalDate endDate;

    /** How the totals were built, in the request language. */
    private String basis;

    private BigDecimal materialCost;
    private BigDecimal laborCost;
    private BigDecimal overheadCost;
    private BigDecimal totalCost;

    /** False when the period has no usable cost records; the amounts are then null. */
    private boolean available;

    /** Why the totals are unavailable, in the request language. Null when available. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String unavailableReason;

    /** True when the reader's permissions do not cover these amounts (same flag as the other sections). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Boolean amountsHidden;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String hiddenReason;

    public static CostStructureSummary unavailable(String reason) {
        return CostStructureSummary.builder().available(false).unavailableReason(reason).build();
    }

    /** The same block without any amount; availability stays, it is not an amount. */
    public CostStructureSummary hideAmounts(String reason) {
        return toBuilder()
                .materialCost(null).laborCost(null).overheadCost(null).totalCost(null)
                .amountsHidden(true).hiddenReason(reason)
                .build();
    }
}
