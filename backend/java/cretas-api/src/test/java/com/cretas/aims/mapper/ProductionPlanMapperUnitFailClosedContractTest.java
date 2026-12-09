package com.cretas.aims.mapper;

import com.cretas.aims.dto.production.CreateProductionPlanRequest;
import com.cretas.aims.entity.ProductionPlan;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProductionPlanMapperUnitFailClosedContractTest {

    private final ProductionPlanMapper mapper = new ProductionPlanMapper();

    @Test
    void newPlansUseReadableBusinessDateAndUniqueSuffix() {
        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setProductTypeId("PT-1");
        ZoneId businessZone = ZoneId.of("Asia/Shanghai");
        LocalDate before = LocalDate.now(businessZone);
        String first = mapper.toEntity(request, "F001", 1L).getPlanNumber();
        String second = mapper.toEntity(request, "F001", 1L).getPlanNumber();
        LocalDate after = LocalDate.now(businessZone);

        assertThat(first).matches("PLAN-[0-9]{8}-[0-9A-F]{8}").isNotEqualTo(second);
        assertThat(LocalDate.parse(first.substring(5, 13), DateTimeFormatter.BASIC_ISO_DATE))
                .isBetween(before, after);
    }

    @Test
    void entityAndMapperDoNotInventKilogramsWhenPlannedUnitIsMissing() {
        ProductionPlan fresh = new ProductionPlan();
        assertNull(fresh.getPlannedUnit());

        ProductionPlan existing = new ProductionPlan();
        existing.setPlannedUnit(null);
        assertNull(mapper.toDTO(existing).getPlannedUnit());

        CreateProductionPlanRequest request = new CreateProductionPlanRequest();
        request.setProductTypeId("PT-1");
        request.setPlannedUnit(null);
        assertNull(mapper.toEntity(request, "F001", 1L).getPlannedUnit());
    }

    @Test
    void projectsPlanNetWeightSnapshotWithoutReReadingSku() {
        ProductionPlan plan = new ProductionPlan();
        plan.setPlannedNetWeightGrams(new BigDecimal("200"));

        assertEquals(new BigDecimal("200"), mapper.toDTO(plan).getPlannedNetWeightGrams());
    }
}
