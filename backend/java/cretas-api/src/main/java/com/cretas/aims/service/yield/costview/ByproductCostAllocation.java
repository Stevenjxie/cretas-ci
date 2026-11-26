package com.cretas.aims.service.yield.costview;

import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Mode;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Policy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static java.math.BigDecimal.ZERO;

public final class ByproductCostAllocation {
    private ByproductCostAllocation() {}

    public enum Source { CRETAS_WEIGHING, MISSING }
    public enum Reason {
        MISSING_MAIN_WEIGHT, MISSING_BYPRODUCT_WEIGHT, INCOMPARABLE_UNIT, MULTIPLE_MAIN_PRODUCTS,
        MISSING_COST, ESTIMATED_COST, PRICE_MASKED, SECRET_HIDDEN
    }

    public record Weight(BigDecimal kg, Reason reason) {
        public static Weight measured(BigDecimal quantity, String unit, Reason whenMissing) {
            if (quantity == null || quantity.signum() <= 0 || unit == null || unit.isBlank()) {
                return new Weight(null, whenMissing);
            }
            return switch (UnitContractServiceImpl.crossLanguageCode(unit)) {
                case "kg" -> new Weight(quantity, null);
                case "g" -> new Weight(quantity.movePointLeft(3), null);
                default -> new Weight(null, Reason.INCOMPARABLE_UNIT);
            };
        }
    }

    public record Inputs(Weight main, List<MeasuredByproduct> byproducts) {}
    public record MeasuredByproduct(String productTypeId, String name, Weight weight) {
        public MeasuredByproduct(String name, Weight weight) {
            this(null, name, weight);
        }
    }
    public record Share(String name, BigDecimal weightKg, BigDecimal amount) {}
    public record Result(Policy policy, Source source, Reason unknownReason, BigDecimal mainWeightKg,
                         BigDecimal denominatorKg, BigDecimal totalCost, BigDecimal mainCost,
                         BigDecimal mainCostPerKg, List<Share> byproducts) {}

    static Result allocate(Policy policy, Inputs inputs, BigDecimal total, Reason costReason) {
        Weight main = inputs == null ? new Weight(null, Reason.MISSING_MAIN_WEIGHT) : inputs.main();
        Reason weightIssue = main.reason();
        // Normalize first so legacy g and kg rows for the same product share one allocation line.
        Map<String, MeasuredByproduct> byproducts = new TreeMap<>();
        if (inputs != null) {
            for (MeasuredByproduct line : inputs.byproducts()) {
                Weight weight = line.weight();
                String key = line.productTypeId() == null ? "name:" + line.name() : "id:" + line.productTypeId();
                byproducts.merge(key, line, (first, next) -> new MeasuredByproduct(first.productTypeId(),
                        first.name() == null ? next.name() : first.name(), sum(first.weight(), next.weight())));
                // NONE keeps the whole cost on the main product, so a by-product weight cannot block it.
                if (weightIssue == null && policy.mode() != Mode.NONE) weightIssue = weight.reason();
            }
        }
        if (weightIssue == null && policy.mode() == Mode.FIXED_RATIO && byproducts.isEmpty()
                && policy.mainSharePct().compareTo(BigDecimal.valueOf(100)) < 0) {
            // Without a measured recipient, the remainder cannot be allocated.
            weightIssue = Reason.MISSING_BYPRODUCT_WEIGHT;
        }
        List<Share> shares = new ArrayList<>();
        byproducts.values().forEach(line -> shares.add(new Share(line.name(), line.weight().kg(), null)));
        Source source = weightIssue == null ? Source.CRETAS_WEIGHING : Source.MISSING;
        BigDecimal byproductKg = weightIssue == null && policy.mode() != Mode.NONE
                ? shares.stream().map(Share::weightKg).reduce(ZERO, BigDecimal::add) : null;
        BigDecimal denominator = weightIssue == null
                ? (policy.mode() == Mode.WEIGHT ? main.kg().add(byproductKg) : main.kg()) : null;
        Reason reason = costReason != null ? costReason : weightIssue;
        if (reason != null) {
            return new Result(policy, source, reason, main.kg(), denominator, null, null, null, shares);
        }

        int scale = Math.max(2, total.scale());
        BigDecimal mainCost;
        if (policy.mode() == Mode.NONE || byproducts.isEmpty()) {
            mainCost = total;
        } else if (policy.mode() == Mode.FIXED_RATIO) {
            mainCost = total.multiply(policy.mainSharePct().movePointLeft(2)).setScale(scale, RoundingMode.HALF_UP);
        } else {
            mainCost = total.multiply(main.kg()).divide(denominator, scale, RoundingMode.HALF_UP);
        }
        BigDecimal remainder = total.subtract(mainCost);
        BigDecimal allocated = ZERO;
        BigDecimal cumulativeKg = ZERO;
        for (int i = 0; i < shares.size(); i++) {
            Share share = shares.get(i);
            if (policy.mode() == Mode.NONE) {
                shares.set(i, new Share(share.name(), share.weightKg(), ZERO));
                continue;
            }
            cumulativeKg = cumulativeKg.add(share.weightKg());
            BigDecimal throughThisShare = remainder.multiply(cumulativeKg)
                    .divide(byproductKg, scale, RoundingMode.HALF_UP);
            shares.set(i, new Share(share.name(), share.weightKg(), throughThisShare.subtract(allocated)));
            allocated = throughThisShare;
        }
        if (mainCost.add(allocated).compareTo(total) != 0) {
            throw new IllegalStateException("By-product allocation does not conserve cost");
        }
        return new Result(policy, source, null, main.kg(), denominator, total, mainCost,
                mainCost.divide(main.kg(), 4, RoundingMode.HALF_UP), List.copyOf(shares));
    }

    public static Weight sum(Weight left, Weight right) {
        if (left.reason() != null) return left;
        if (right.reason() != null) return right;
        return new Weight(left.kg().add(right.kg()), null);
    }
}
