package com.cretas.aims.service.yield.costview;

import com.cretas.aims.dto.yield.CostLaborReport;
import com.cretas.aims.entity.PieceRateRule;
import com.cretas.aims.entity.config.FactoryCostSettings;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.PieceRateRuleRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.config.FactoryCostSettingsRepository;
import com.cretas.aims.service.PieceRateRuleSelection;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.unit.CanonicalUnit;
import com.cretas.aims.service.unit.impl.UnitContractServiceImpl;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class CostLaborReviewService {
    private static final int MAX_REPORTS = 10_000;
    private static final BigDecimal MINUTES_PER_HOUR = BigDecimal.valueOf(60);
    // PieceRateRule has no configurable unit. Its persisted rates are documented as CNY per 件.
    private static final CanonicalUnit PIECE_UNIT = UnitContractServiceImpl.describeBuiltIn("件").orElseThrow();

    private final ProductionReportRepository reports;
    private final PieceRateRuleRepository rules;
    private final FactoryCostSettingsRepository settings;
    private final ProcessSecretAccessService secretAccess;
    private final ProcessSecretAggregateExclusions secretExclusions;

    public enum Status {
        MATCHED, UNMATCHED_RULE, MISSING_HOURS, MISSING_UNIT, INCOMPARABLE_UNIT, MISSING_QUANTITY,
        INVALID_QUANTITY, RULE_DISABLED
    }

    public enum ExternalStatus { NO_EXTERNAL_DATA }

    public enum Basis { PIECE, TIME }

    public record Filter(
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate,
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate endDate,
            String process, String productId, String order) {
        public Filter {
            process = clean(process);
            productId = clean(productId);
            order = clean(order);
        }
    }

    public record Row(Long reportId, LocalDate reportDate, String processId, String processName,
                      String productId, String productName, String orderId, String orderNumber,
                      Long reporterId, String reporterName, Basis basis, BigDecimal goodQuantity,
                      String outputUnit, Integer workMinutes, BigDecimal personHours, Status ruleStatus,
                      ExternalStatus externalStatus, BigDecimal ruleAmount, BigDecimal externalAmount, BigDecimal difference) {}

    public record Result(Filter filter, Instant dataAsOf, String currency, boolean amountsMasked,
                         boolean protectedReportsExcluded, Map<Status, Long> statusCounts,
                         Map<ExternalStatus, Long> externalStatusCounts, BigDecimal ruleTotal,
                         BigDecimal externalTotal, BigDecimal differenceTotal, List<Row> rows) {}

    private record RuleKey(String stage, String productId, LocalDate date) {}

    private record Calculation(Status status, BigDecimal amount) {
        static Calculation unavailable(Status status) {
            return new Calculation(status, null);
        }

        static Calculation matched(BigDecimal amount) {
            return new Calculation(Status.MATCHED, amount);
        }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Result review(String factoryId, Filter filter, boolean maskAmounts) {
        if (filter.startDate() == null || filter.endDate() == null || filter.endDate().isBefore(filter.startDate())) {
            throw invalid("invalidDates");
        }
        Instant dataAsOf = Instant.now();
        // Full access to protected processes requires a persistent audit. This read-only report
        // uses the existing exclusion scope without opening protected processes.
        var protectedIds = secretAccess.protectedProductTypeIds(factoryId);
        var scope = hiddenScope(factoryId, protectedIds);
        List<CostLaborReport> source = reports.findForLaborReview(factoryId, filter.startDate(), filter.endDate(),
                filter.process(), filter.productId(), filter.order(), scope.productTypeIdsOrSentinel(),
                scope.planIdsOrSentinel(), PageRequest.of(0, MAX_REPORTS + 1));
        if (source.size() > MAX_REPORTS) {
            throw invalid("tooManyReports");
        }

        List<PieceRateRule> disabledRules = source.isEmpty() ? List.of() : rules.findByFactoryIdAndIsActive(factoryId, false);
        Map<RuleKey, Optional<PieceRateRule>> selectedRules = new HashMap<>();
        BigDecimal hourlyRate = settings.findByFactoryId(factoryId)
                .map(FactoryCostSettings::getLaborHourlyRate).orElse(null);

        EnumMap<Status, Long> counts = new EnumMap<>(Status.class);
        for (Status status : Status.values()) counts.put(status, 0L);
        List<Row> rows = new ArrayList<>(source.size());
        BigDecimal ruleTotal = null;
        for (CostLaborReport report : source) {
            Basis basis = "HOURS".equals(report.reportType()) || "SEGMENT".equals(report.reportKind())
                    ? Basis.TIME : Basis.PIECE;
            Long personMinutes = personMinutes(report);
            BigDecimal hours = personMinutes == null ? null : BigDecimal.valueOf(personMinutes)
                    .divide(MINUTES_PER_HOUR, 4, RoundingMode.HALF_UP);
            Calculation rule = basis == Basis.PIECE ? piece(factoryId, report, selectedRules, disabledRules)
                    : hourly(personMinutes, hourlyRate);
            counts.merge(rule.status(), 1L, Long::sum);
            // Blacklake's existing evidence is keyed by external project/task and has no verified
            // Java production-report ID mapping. A local recorded cost is not Blacklake evidence.
            ExternalStatus externalStatus = ExternalStatus.NO_EXTERNAL_DATA;
            BigDecimal amount = maskAmounts ? null : rule.amount();
            if (amount != null) ruleTotal = ruleTotal == null ? amount : ruleTotal.add(amount);
            rows.add(new Row(report.id(), report.reportDate(), report.processId(), report.processName(),
                    report.productId(), report.productName(), report.orderId(), report.orderNumber(),
                    report.reporterId(), report.reporterName(), basis, report.goodQuantity(), report.outputUnit(),
                    report.workMinutes(), hours, rule.status(), externalStatus, amount, null, null));
        }
        return new Result(filter, dataAsOf, "CNY", maskAmounts, !protectedIds.isEmpty(), counts,
                Map.of(ExternalStatus.NO_EXTERNAL_DATA, (long) rows.size()), ruleTotal,
                null, null, List.copyOf(rows));
    }

    ProcessSecretAggregateExclusions.Scope hiddenScope(String factoryId) {
        return hiddenScope(factoryId, secretAccess.protectedProductTypeIds(factoryId));
    }

    private ProcessSecretAggregateExclusions.Scope hiddenScope(String factoryId, java.util.Set<String> ids) {
        return ids.isEmpty() ? ProcessSecretAggregateExclusions.Scope.EMPTY
                : secretExclusions.forHidden(factoryId, ids).scope();
    }

    private Calculation piece(String factoryId, CostLaborReport report,
            Map<RuleKey, Optional<PieceRateRule>> selectedRules, List<PieceRateRule> disabledRules) {
        if (report.outputUnit() == null || report.outputUnit().isBlank()) {
            return Calculation.unavailable(Status.MISSING_UNIT);
        }
        if (UnitContractServiceImpl.describeBuiltIn(report.outputUnit()).filter(PIECE_UNIT::equals).isEmpty()) {
            return Calculation.unavailable(Status.INCOMPARABLE_UNIT);
        }
        if (report.goodQuantity() == null) {
            return Calculation.unavailable(Status.MISSING_QUANTITY);
        }
        if (report.goodQuantity().signum() < 0) {
            return Calculation.unavailable(Status.INVALID_QUANTITY);
        }
        int quantity;
        try {
            quantity = report.goodQuantity().intValueExact();
        } catch (ArithmeticException exception) {
            return Calculation.unavailable(Status.INVALID_QUANTITY);
        }
        String stage = report.processCategory() == null ? report.processId() : report.processCategory();
        var key = new RuleKey(stage, report.productId(), report.reportDate());
        var selected = selectedRules.computeIfAbsent(key, lookup -> PieceRateRuleSelection.findApplicableRule(
                rules, factoryId, lookup.stage(), lookup.productId(), lookup.date()));
        if (selected.isPresent()) {
            PieceRateRule rule = selected.get();
            if (rule.getTier1Rate() == null) return Calculation.unavailable(Status.UNMATCHED_RULE);
            return Calculation.matched(rule.calculateWage(quantity).setScale(2, RoundingMode.HALF_UP));
        }
        boolean disabled = disabledRules.stream().anyMatch(rule ->
                (rule.getProcessStageType() == null || Objects.equals(rule.getProcessStageType(), key.stage()))
                        && (rule.getProductTypeId() == null || Objects.equals(rule.getProductTypeId(), key.productId()))
                        && inPeriod(rule, key.date()));
        return Calculation.unavailable(disabled ? Status.RULE_DISABLED : Status.UNMATCHED_RULE);
    }

    private static boolean inPeriod(PieceRateRule rule, LocalDate date) {
        return (rule.getEffectiveFrom() == null || !date.isBefore(rule.getEffectiveFrom()))
                && (rule.getEffectiveTo() == null || !date.isAfter(rule.getEffectiveTo()));
    }

    private static Calculation hourly(Long minutes, BigDecimal rate) {
        if (minutes == null) return Calculation.unavailable(Status.MISSING_HOURS);
        if (rate == null || rate.signum() <= 0) return Calculation.unavailable(Status.UNMATCHED_RULE);
        return Calculation.matched(rate.multiply(BigDecimal.valueOf(minutes))
                .divide(MINUTES_PER_HOUR, 2, RoundingMode.HALF_UP));
    }

    private static Long personMinutes(CostLaborReport report) {
        if (report.laborSegments() != null && !(report.laborSegments() instanceof List<?>)) return null;
        if (report.laborSegments() instanceof List<?> segments && !segments.isEmpty()) {
            long total = 0;
            for (Object value : segments) {
                if (!(value instanceof Map<?, ?> segment)
                        || !(segment.get("headcount") instanceof Integer people) || people < 1
                        || !(segment.get("startTime") instanceof String start)
                        || !(segment.get("endTime") instanceof String end)) return null;
                try {
                    long minutes = java.time.Duration.between(LocalTime.parse(start), LocalTime.parse(end)).toMinutes();
                    total += Math.floorMod(minutes, 1440L) * people;
                } catch (DateTimeParseException exception) {
                    return null;
                }
            }
            return total;
        }
        if (report.workMinutes() == null || report.workMinutes() < 0) return null;
        if ("HOURS".equals(report.reportType())) return report.workMinutes().longValue();
        return report.workers() == null || report.workers() < 1
                ? null : (long) report.workMinutes() * report.workers();
    }

    private static String clean(String value) {
        return value == null ? "" : value.strip();
    }

    private static BusinessException invalid(String reason) {
        String key = "costLaborReview." + reason;
        return new BusinessException(400, ErrorMessages.text(key))
                .withHint(ErrorMessages.text(key + ".hint"));
    }
}
