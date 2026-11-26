package com.cretas.aims.service.yield.impl;

import com.cretas.aims.dto.yield.StepYieldDTO;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Weight;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class YieldAnalysisWeightContractTest {
    @Test
    void configuredFinalStepCannotBorrowAnIntermediateMeasurement() {
        var intermediate = step(1, "10");
        assertThat(YieldReportServiceImpl.analysisWeightAtStep(List.of(intermediate), 2)).isNull();
        assertThat(YieldReportServiceImpl.analysisWeightAtStep(
                List.of(intermediate, step(2, "3"), step(2, "4")), 2).kg()).isEqualByComparingTo("7");
    }

    private static StepYieldDTO step(int order, String kg) {
        return StepYieldDTO.builder().processOrder(order)
                .analysisMainWeight(new Weight(new BigDecimal(kg), null)).build();
    }
}
