package com.cretas.aims.service.yield.costview;

import com.cretas.aims.dto.yield.OrderCostBreakdownDTO;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.service.processsecret.ProcessSecretCostMask;
import com.cretas.aims.service.yield.OrderCostBreakdownService;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Mode;
import com.cretas.aims.service.yield.costview.ByproductAnalysisPolicyService.Policy;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Inputs;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.MeasuredByproduct;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Reason;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Result;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Share;
import com.cretas.aims.service.yield.costview.ByproductCostAllocation.Weight;
import com.cretas.aims.service.yield.impl.YieldCalculationServiceImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static com.cretas.aims.service.yield.costview.ByproductCostAllocation.Reason.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ByproductAllocationContractTest {
    private static final String F = "F1";
    private static final String ORDER = "ORDER";
    private final OrderCostBreakdownService breakdown = mock(OrderCostBreakdownService.class);
    private final ProcessSecretCostMask secrets = mock(ProcessSecretCostMask.class);
    private final ProductCostViewService service = new ProductCostViewService(null, breakdown, secrets);

    @Test
    void noneKeepsEntireGrossCostOnMainProduct() {
        Result result = analyze(Mode.NONE);
        assertAmounts(result, "8", "120", "15", "0", "0");
    }

    @Test
    void weightNormalizesLegacyGramsAndChineseUnits() {
        Result result = analyze(Mode.WEIGHT);
        assertAmounts(result, "12", "80", "10", "30", "10");
        assertThat(result.source()).isEqualTo(ByproductCostAllocation.Source.CRETAS_WEIGHING);
        assertThat(result.byproducts().getFirst().weightKg()).isEqualByComparingTo("3");
    }

    @Test
    void fixedRatioApportionsResidualByWeightAndConservesCost() {
        Result result = analyze(Mode.FIXED_RATIO);
        assertAmounts(result, "8", "90", "11.25", "22.50", "7.50");
    }

    @ParameterizedTest
    @ValueSource(strings = {"box", "case", "盒", "箱"})
    void countUnitsCannotBecomeMeasuredWeight(String unit) {
        var cb = known();
        cb.setAnalysisInputs(new Inputs(Weight.measured(BigDecimal.TEN, unit, MISSING_MAIN_WEIGHT), List.of()));
        Result result = analyze(cb, Mode.WEIGHT, false);
        assertThat(result.unknownReason()).isEqualTo(INCOMPARABLE_UNIT);
        assertThat(result.mainCostPerKg()).isNull();
    }

    @Test
    void aMissingMeasurementInOneLineBlocksAnOtherwiseKnownByproduct() {
        var cb = known();
        cb.setAnalysisInputs(new Inputs(cb.getAnalysisInputs().main(), List.of(
                cb.getAnalysisInputs().byproducts().getFirst(),
                new MeasuredByproduct("A", Weight.measured(null, "kg", MISSING_BYPRODUCT_WEIGHT)))));
        Result result = analyze(cb, Mode.WEIGHT, false);
        assertThat(result.unknownReason()).isEqualTo(MISSING_BYPRODUCT_WEIGHT);
        assertThat(result.denominatorKg()).isNull();
        assertThat(result.byproducts().getFirst().weightKg()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"盒", "missing"})
    void noneStillPricesTheMainProductWhenAByproductHasNoWeight(String unit) {
        var cb = known();
        Weight unmeasured = "missing".equals(unit)
                ? Weight.measured(null, "kg", MISSING_BYPRODUCT_WEIGHT)
                : Weight.measured(BigDecimal.TEN, unit, MISSING_BYPRODUCT_WEIGHT);
        cb.setAnalysisInputs(new Inputs(cb.getAnalysisInputs().main(), List.of(
                cb.getAnalysisInputs().byproducts().getFirst(), new MeasuredByproduct("Z", unmeasured))));
        Result result = analyze(cb, Mode.NONE, false);
        assertAmounts(result, "8", "120", "15", "0", "0");
        assertThat(result.byproducts().get(1).weightKg()).isNull();
        // The same input still blocks modes that need the by-product weight.
        assertThat(analyze(cb, Mode.WEIGHT, false).unknownReason()).isNotNull();
    }

    @Test
    void fixedRatioNeedsAMeasuredRecipientForTheRemainder() {
        var cb = known();
        cb.setAnalysisInputs(new Inputs(cb.getAnalysisInputs().main(), List.of()));
        Result result = analyze(cb, Mode.FIXED_RATIO, false);
        assertThat(result.unknownReason()).isEqualTo(MISSING_BYPRODUCT_WEIGHT);
        assertThat(result.mainCost()).isNull();
    }

    @Test
    void plannedOrConvertedOutputNeverSubstitutesForMissingMainWeight() {
        var cb = known();
        cb.setAnalysisInputs(null);
        cb.setConvertedOutputKg(BigDecimal.TEN);
        Result result = analyze(cb, Mode.NONE, false);
        assertThat(result.unknownReason()).isEqualTo(MISSING_MAIN_WEIGHT);
        assertThat(result.mainCost()).isNull();
    }

    @Test
    void partialKnownTotalDoesNotHideMissingMaterialPrice() {
        var cb = known();
        cb.setRawMaterialDetails(List.of(OrderCostBreakdownDTO.RawMaterialDetail.builder()
                .collectionStatus("MISSING_PRICE").build()));
        Result result = analyze(cb, Mode.WEIGHT, false);
        assertThat(result.unknownReason()).isEqualTo(MISSING_COST);
        assertThat(result.totalCost()).isNull();
        assertThat(result.mainCostPerKg()).isNull();
    }

    @Test
    void estimatedCostIsNotAllocated() {
        var cb = known();
        cb.setEstimatedAuxItemCount(1);
        assertThat(analyze(cb, Mode.FIXED_RATIO, false).unknownReason()).isEqualTo(ESTIMATED_COST);
    }

    @Test
    void maskIsAppliedEvenIfTheSourceReturnsAmounts() {
        Result result = analyze(known(), Mode.WEIGHT, true);
        assertThat(result.unknownReason()).isEqualTo(PRICE_MASKED);
        assertThat(result.denominatorKg()).isEqualByComparingTo("12");
        assertThat(result.totalCost()).isNull();
        assertThat(result.mainCost()).isNull();
        assertThat(result.mainCostPerKg()).isNull();
        assertThat(result.byproducts()).allMatch(share -> share.amount() == null);
    }

    @Test
    void secretCostSuppressesEvidenceRows() {
        when(secrets.hiddenFor(F, Set.of("P1"), ProductCostViewService.SECRET_REF)).thenReturn(Set.of("P1"));
        Result result = analyze(Mode.WEIGHT);
        assertThat(result.unknownReason()).isEqualTo(SECRET_HIDDEN);
        assertThat(result.mainWeightKg()).isNull();
        assertThat(result.byproducts()).isEmpty();
        assertThat(result.mainCost()).isNull();
    }

    @Test
    void measuredFinalOutputNormalizesEachReportBeforeAddingAndExcludesEarlierSteps() {
        var calc = new YieldCalculationServiceImpl();
        var result = calc.calculateBatchYield(List.of(report(1, "20", "kg"),
                report(2, "5000", "g"), report(2, "3", "千克")), null);
        assertThat(result.getAnalysisMainWeight().kg()).isEqualByComparingTo("8");
        var mixed = calc.calculateBatchYield(List.of(report(2, "5000", "g"), report(2, "3", "盒")), null);
        assertThat(mixed.getAnalysisMainWeight().reason()).isEqualTo(INCOMPARABLE_UNIT);
    }

    @Test
    void sameNameDoesNotMergeDifferentCatalogItems() {
        var cb = known();
        var weight = new Weight(BigDecimal.ONE, null);
        cb.setAnalysisInputs(new Inputs(cb.getAnalysisInputs().main(), List.of(
                new MeasuredByproduct("ID-A", "Trim", weight), new MeasuredByproduct("ID-B", "Trim", weight))));
        Result result = analyze(cb, Mode.WEIGHT, false);
        assertThat(result.byproducts()).hasSize(2).allMatch(line -> line.amount().compareTo(new BigDecimal("12")) == 0);
    }

    private static ProductionReport report(int step, String quantity, String unit) {
        var report = new ProductionReport();
        report.setProcessOrder(step);
        report.setOutputQuantity(new BigDecimal(quantity));
        report.setOutputUnit(unit);
        report.setReportKind("OUTPUT");
        return report;
    }

    private Result analyze(Mode mode) {
        return analyze(known(), mode, false);
    }

    private Result analyze(OrderCostBreakdownDTO cb, Mode mode, boolean masked) {
        when(breakdown.computeForAnalysis(F, ORDER, false, masked)).thenReturn(cb);
        return service.byproductAllocation(F, ORDER, false,
                new Policy(4, null, mode, mode == Mode.FIXED_RATIO ? new BigDecimal("75") : null), masked);
    }

    private static OrderCostBreakdownDTO known() {
        return OrderCostBreakdownDTO.builder().hasData(true).productTypeId("P1").totalCost(new BigDecimal("120.00"))
                .analysisInputs(new Inputs(Weight.measured(new BigDecimal("8000"), "克", MISSING_MAIN_WEIGHT), List.of(
                        new MeasuredByproduct("A", Weight.measured(new BigDecimal("2500"), "g", MISSING_BYPRODUCT_WEIGHT)),
                        new MeasuredByproduct("A", Weight.measured(new BigDecimal("0.5"), "公斤", MISSING_BYPRODUCT_WEIGHT)),
                        new MeasuredByproduct("B", Weight.measured(BigDecimal.ONE, "kg", MISSING_BYPRODUCT_WEIGHT)))))
                .build();
    }

    private static void assertAmounts(Result result, String denominator, String main, String perKg,
                                      String first, String second) {
        assertThat(result.unknownReason()).isNull();
        assertThat(result.denominatorKg()).isEqualByComparingTo(denominator);
        assertThat(result.mainCost()).isEqualByComparingTo(main);
        assertThat(result.mainCostPerKg()).isEqualByComparingTo(perKg);
        assertThat(result.byproducts().get(0).amount()).isEqualByComparingTo(first);
        assertThat(result.byproducts().get(1).amount()).isEqualByComparingTo(second);
        assertThat(result.byproducts().stream().map(Share::amount).reduce(result.mainCost(), BigDecimal::add))
                .isEqualByComparingTo(result.totalCost());
    }
}
