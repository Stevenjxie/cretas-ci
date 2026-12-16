package com.cretas.aims.dto.inventory;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;

/** No entity, valuation or customer data crosses the stock diagnostic boundary. */
public record HeldBatchNotice(String batchId, String batchNumber, String status, BigDecimal quantity, String unit,
                              String reason, @JsonInclude(JsonInclude.Include.NON_NULL) String releasePath) {
}
