package com.cretas.aims.dto.yield;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Tenant-scoped facts for a single report. No persisted labor amount is selected. */
public record CostLaborReport(Long id, LocalDate reportDate, String reportType, String reportKind,
                              String processId, String processName, String processCategory,
                              String productId, String productName, String orderId, String orderNumber,
                              Long reporterId, String reporterName, BigDecimal goodQuantity,
                              String outputUnit, Integer workMinutes, Integer workers,
                              Object laborSegments) {
}
