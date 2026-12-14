package com.cretas.aims.dto.scheduling;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/** Ratios are fractions of the selected line's calendar days. SKU ceilings are alternatives, never additive. */
public record StandardCapacityPreview(String productionLineId, String lineName, LocalDate firstDay, int days,
                                      BigDecimal occupiedDays, BigDecimal loadRate, List<Item> items) {
    public record Request(LocalDate firstDay, int days, String productionLineId, List<String> planIds) {}

    public record Item(String planId, String planNumber, String productTypeId, String productName, String unit,
                       String standardUnit, BigDecimal standardPerDay, BigDecimal theoretical,
                       BigDecimal historyPerDay, boolean rawInputHistory, BigDecimal remaining,
                       BigDecimal suggested, String status) {}
}
