package com.cretas.aims.service.unit;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import java.math.BigDecimal;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** Business entry point for unit conversions. The contract engine remains the source of factors. */
@Service
public class UnitConversionGateway {
    private final UnitContractService contract;

    public UnitConversionGateway(UnitContractService contract) {
        this.contract = contract;
    }

    public UnitConversionResult tryConvert(BigDecimal quantity, UnitConversionContext context) {
        return contract.convert(Objects.requireNonNull(quantity), Objects.requireNonNull(context));
    }

    public BigDecimal convertOrThrow(BigDecimal quantity, UnitConversionContext context, String subjectName) {
        if (context.factoryId() == null || context.factoryId().isBlank()) {
            throw new IllegalArgumentException("factoryId is required");
        }
        UnitConversionResult result = tryConvert(quantity, context);
        if (!result.succeeded() || result.quantity() == null) {
            throw new BusinessException(409, ErrorMessages.text("unitConversion.unconfigured",
                    "subject", subjectName, "from", context.fromUnit(), "to", context.toUnit()))
                    .withCode("UNIT_CONVERSION_MISSING");
        }
        return result.quantity();
    }
}
