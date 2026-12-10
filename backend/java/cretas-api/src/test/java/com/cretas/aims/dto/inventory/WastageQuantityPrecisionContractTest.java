package com.cretas.aims.dto.inventory;

import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class WastageQuantityPrecisionContractTest {
    @Test
    void allowsOneMicroUnitButRejectsZero() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            var request = new CreateWastageReportRequest();
            request.setWastageQty(new BigDecimal("0.000001"));
            assertThat(validator.validateProperty(request, "wastageQty")).isEmpty();
            request.setWastageQty(BigDecimal.ZERO);
            assertThat(validator.validateProperty(request, "wastageQty")).hasSize(1);
        }
    }
}
