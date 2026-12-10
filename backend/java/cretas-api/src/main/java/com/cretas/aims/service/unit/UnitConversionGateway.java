package com.cretas.aims.service.unit;

import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.Optional;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** Business entry point for unit conversions. The contract engine remains the source of factors. */
@Service
public class UnitConversionGateway {
    private static final MathContext CONVERSION_CONTEXT = MathContext.DECIMAL128;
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
        return requireConverted(tryConvert(quantity, context), context, subjectName);
    }

    public BigDecimal requireConverted(UnitConversionResult result, UnitConversionContext context, String subjectName) {
        if (context.factoryId() == null || context.factoryId().isBlank()) {
            throw new IllegalArgumentException("factoryId is required");
        }
        if (!result.succeeded() || result.quantity() == null) {
            boolean ambiguous = result.status() == UnitConversionStatus.AMBIGUOUS_CONVERSION;
            String messageKey = ambiguous ? "unitConversion.ambiguous" : "unitConversion.unconfigured";
            throw new BusinessException(409, ErrorMessages.text(messageKey,
                    "subject", subjectName, "from", context.fromUnit(), "to", context.toUnit()))
                    .withCode(ambiguous ? "UNIT_CONVERSION_AMBIGUOUS" : "UNIT_CONVERSION_MISSING")
                    .withHint(ErrorMessages.text("unitConversion.hint"));
        }
        return result.quantity();
    }

    /** Conversion from a recorded per-unit mass, retaining the existing two-decimal contract. */
    public static BigDecimal kilogramsToRecordedUnits(BigDecimal kilograms, BigDecimal gramsPerUnit) {
        if (kilograms == null || gramsPerUnit == null || gramsPerUnit.signum() <= 0) return null;
        BigDecimal rounded = kilograms.multiply(BigDecimal.valueOf(1000))
                .divide(gramsPerUnit, 2, java.math.RoundingMode.HALF_UP);
        return kilograms.signum() > 0 && rounded.signum() == 0 ? null : rounded;
    }

    /** A recorded per-unit mass cannot be borrowed for a different stock unit. */
    public static BigDecimal recordedMassForUnit(String recordedUnit, BigDecimal gramsPerUnit, String sourceUnit) {
        if (recordedUnit == null || recordedUnit.isBlank() || sourceUnit == null || sourceUnit.isBlank()
                || UnitContractServiceImpl.describeBuiltIn(recordedUnit).isEmpty()
                || UnitContractServiceImpl.describeBuiltIn(sourceUnit).isEmpty()) return null;
        return UnitContractServiceImpl.crossLanguageCode(recordedUnit)
                .equals(UnitContractServiceImpl.crossLanguageCode(sourceUnit)) ? gramsPerUnit : null;
    }

    public static BigDecimal convertWithRecordedGrams(BigDecimal qty, String fromUnit, String toUnit, BigDecimal gramsPerUnit) {
        if (qty == null) {
            return null;
        }
        if (fromUnit == null || fromUnit.isBlank() || toUnit == null || toUnit.isBlank()) {
            // 一方单位未知 → 无法确定是否需要换算, 诚实失败.
            return null;
        }
        if (UnitContractServiceImpl.crossLanguageCode(fromUnit)
                .equals(UnitContractServiceImpl.crossLanguageCode(toUnit))) {
            return qty;
        }
        Optional<CanonicalUnit> from = UnitContractServiceImpl.describeBuiltIn(fromUnit);
        Optional<CanonicalUnit> to = UnitContractServiceImpl.describeBuiltIn(toUnit);
        if (from.isEmpty() || to.isEmpty()) {
            return null;
        }

        CanonicalUnit source = from.get();
        CanonicalUnit target = to.get();
        if (source.code().equals(target.code())) {
            return qty;
        }

        boolean sourceCountLike = isCountLike(source);
        boolean targetCountLike = isCountLike(target);
        if (sourceCountLike || targetCountLike) {
            if (sourceCountLike && targetCountLike) {
                // Distinct count/package units have no implicit 1:1 relationship.
                return null;
            }
            if ((sourceCountLike && requiresPackagingSnapshot(source)
                    && target.dimension() == UnitDimension.MASS)
                    || (targetCountLike && requiresPackagingSnapshot(target)
                    && source.dimension() == UnitDimension.MASS)) {
                // An outer case/carton has no intrinsic net weight; expand it via
                // the recorded packaging snapshot before applying gramsPerUnit.
                return null;
            }
            if (gramsPerUnit == null || gramsPerUnit.signum() <= 0) {
                return null;
            }
            if (source.dimension() != UnitDimension.MASS && !sourceCountLike
                    || target.dimension() != UnitDimension.MASS && !targetCountLike) {
                // In particular, volume ↔ package/count must never borrow SKU mass.
                return null;
            }
            if (sourceCountLike && target.dimension() == UnitDimension.MASS
                    && target.factorToBase() != null) {
                return qty.multiply(gramsPerUnit, CONVERSION_CONTEXT)
                        .divide(target.factorToBase(), CONVERSION_CONTEXT);
            }
            if (source.dimension() == UnitDimension.MASS && source.factorToBase() != null
                    && targetCountLike) {
                return qty.multiply(source.factorToBase(), CONVERSION_CONTEXT)
                        .divide(gramsPerUnit, CONVERSION_CONTEXT);
            }
            return null;
        }

        if (source.dimension() != target.dimension()
                || source.factorToBase() == null || target.factorToBase() == null
                || (source.dimension() != UnitDimension.MASS
                    && source.dimension() != UnitDimension.VOLUME
                    && source.dimension() != UnitDimension.LENGTH)) {
            return null;
        }
        return qty.multiply(source.factorToBase(), CONVERSION_CONTEXT)
                .divide(target.factorToBase(), CONVERSION_CONTEXT);
    }

    private static boolean isCountLike(CanonicalUnit unit) {
        return unit.dimension() == UnitDimension.COUNT || unit.dimension() == UnitDimension.PACKAGE;
    }

    private static boolean requiresPackagingSnapshot(CanonicalUnit unit) {
        return unit.dimension() == UnitDimension.PACKAGE && "箱".equals(unit.code());
    }

}
