package com.cretas.aims.service.yield.costview;

import com.cretas.aims.dto.yield.CostLaborReport;
import com.cretas.aims.entity.CostLaborRateRule;
import com.cretas.aims.entity.PieceRateRule;
import com.cretas.aims.entity.config.FactoryCostSettings;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.CostLaborRateRuleRepository;
import com.cretas.aims.repository.PieceRateRuleRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.config.FactoryCostSettingsRepository;
import com.cretas.aims.repository.integration.ExternalSourceSnapshotRepository;
import com.cretas.aims.service.integration.ExternalDataset;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import com.cretas.aims.service.integration.ExternalSystem;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.cretas.aims.service.PieceRateRuleSelection;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.processsecret.ProcessSecretAggregateExclusions;
import com.cretas.aims.service.unit.CanonicalUnit;
import com.cretas.aims.service.unit.UnitContractService;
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
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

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
    private final CostLaborRateRuleRepository costRules;
    private final UnitContractService units;
    private final ExternalIntegrationService integrations;
    private final ExternalSourceSnapshotRepository snapshots;

    public enum Status {
        MATCHED, UNMATCHED_RULE, MISSING_HOURS, MISSING_UNIT, INCOMPARABLE_UNIT, MISSING_QUANTITY,
        INVALID_QUANTITY, RULE_DISABLED, RULE_REVOKED
    }

    public enum ExternalStatus { NO_EXTERNAL_DATA, LINKED, UNLINKABLE }

    public enum Basis { PIECE, TIME }

    public enum RuleSource { COST_RULE, PAYROLL_FALLBACK, FACTORY_HOURLY_SETTINGS }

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
                      ExternalStatus externalStatus, BigDecimal ruleAmount, BigDecimal externalAmount,
                      BigDecimal difference, RuleSource ruleSource, UUID costRuleId, Integer costRuleVersion,
                      CostLaborRateRule.RevocationReason revocationReason, String revocationDetail) {}

    public record Result(Filter filter, Instant dataAsOf, String currency, boolean amountsMasked,
                         boolean protectedReportsExcluded, Map<Status, Long> statusCounts,
                         Map<ExternalStatus, Long> externalStatusCounts, BigDecimal ruleTotal,
                         BigDecimal externalTotal, BigDecimal differenceTotal, List<Row> rows) {}

    private record RuleKey(String stage, String productId, LocalDate date) {}

    private record LaborKey(String order, String process, LocalDate date) {
        static LaborKey from(CostLaborReport report) {
            return new LaborKey(clean(report.orderNumber()), clean(report.processName()), report.reportDate());
        }
    }

    private static final ObjectReader LABOR_ROWS = new ObjectMapper()
            .readerFor(new TypeReference<List<Map<String, String>>>() {});

    // An absent snapshot differs from a snapshot with no verifiable one-to-one link.
    private Optional<Map<LaborKey, BigDecimal>> externalLabor(String factoryId, Filter filter,
            List<CostLaborReport> source, ProcessSecretAggregateExclusions.Scope scope) {
        var system = ExternalSystem.BLACKLAKE;
        if (source.isEmpty() || !integrations.hasActiveIntegration(factoryId, system)) return Optional.empty();
        String dataset = ExternalDataset.PROJECT_COST_PROCESS.code();
        var snapshot = snapshots.findFirstByFactoryIdAndSystemAndDatasetOrderByCollectedAtDesc(
                        factoryId, system.code(), dataset)
                .filter(s -> factoryId.equals(s.getFactoryId()) && system.code().equals(s.getSystem())
                        && dataset.equals(s.getDataset()));
        if (snapshot.isEmpty()) return Optional.empty();

        List<Map<String, String>> details;
        try {
            details = LABOR_ROWS.readValue(snapshot.get().getPayload());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Invalid Blacklake process cost snapshot", e);
        }
        if (details.isEmpty()) return Optional.empty();
        Map<LaborKey, BigDecimal> amounts = new HashMap<>();
        var ambiguous = new HashSet<LaborKey>();
        for (var detail : details) {
            String order = clean(detail.get("workOrderCode"));
            String process = clean(detail.get("processName"));
            if (order.isEmpty() || process.isEmpty() || detail.get("costDate") == null) continue;
            var key = new LaborKey(order, process, LocalDate.parse(detail.get("costDate")));
            String value = detail.get("laborAmount");
            if (value == null || amounts.putIfAbsent(key, new BigDecimal(value)) != null) ambiguous.add(key);
        }

        // A narrower filter must never turn a shared cost into a unique allocation.
        amounts.keySet().removeAll(ambiguous);
        amounts.keySet().retainAll(source.stream().map(LaborKey::from).collect(Collectors.toSet()));
        boolean filtered = !filter.process().isEmpty() || !filter.productId().isEmpty() || !filter.order().isEmpty();
        var seen = new HashSet<LaborKey>();
        // The display limit applies to source only. Check later pages for hidden duplicates.
        for (int page = 0; !amounts.isEmpty(); page++) {
            var candidates = filtered
                    ? reports.findForLaborReview(factoryId, filter.startDate(), filter.endDate(),
                            "", "", "", scope.productTypeIdsOrSentinel(), scope.planIdsOrSentinel(),
                            PageRequest.of(page, MAX_REPORTS))
                    : source;
            for (var candidate : candidates) {
                var key = LaborKey.from(candidate);
                if (amounts.containsKey(key) && !seen.add(key)) amounts.remove(key);
            }
            if (!filtered || candidates.size() < MAX_REPORTS) break;
        }
        amounts.keySet().retainAll(seen);
        return Optional.of(amounts);
    }

    private record CostRuleKey(String processId, String stage, String productId, LocalDate date, Basis basis) {
        private int selectionStep(CostLaborRateRule rule) {
            boolean hasProcess = rule.getProcessId() != null || rule.getProcessStageType() != null;
            boolean compatibleProcess = (rule.getProcessId() == null || rule.getProcessId().equals(processId))
                    && (rule.getProcessStageType() == null || rule.getProcessStageType().equals(stage));
            if ((processId != null || stage != null) && productId != null && compatibleProcess
                    && (rule.getProductTypeId() == null || rule.getProductTypeId().equals(productId))) return 0;
            if (hasProcess && compatibleProcess) return 1;
            return 2;
        }

        private boolean coversScope(CostLaborRateRule rule) {
            return (rule.getProcessId() == null || rule.getProcessId().equals(processId))
                    && (rule.getProcessStageType() == null || rule.getProcessStageType().equals(stage))
                    && (rule.getProductTypeId() == null || rule.getProductTypeId().equals(productId));
        }
    }

    private record CostSelection(CostLaborRateRule applicable, CostLaborRateRule inactive) {
        private Status unavailableStatus() {
            if (inactive == null) return Status.UNMATCHED_RULE;
            return inactive.getStatus() == CostLaborRateRule.Status.REVOKED ? Status.RULE_REVOKED : Status.RULE_DISABLED;
        }
    }

    private record UnitPair(String reportUnit, String ruleUnit) {}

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

        var versionsByRule = costRules.findByFactoryIdOrderByRuleIdAscRevisionDesc(factoryId).stream()
                .collect(Collectors.groupingBy(CostLaborRateRule::getRuleId));
        boolean hasCostRules = !versionsByRule.isEmpty();
        List<PieceRateRule> disabledRules = hasCostRules || source.isEmpty()
                ? List.of() : rules.findByFactoryIdAndIsActive(factoryId, false);
        Map<RuleKey, Optional<PieceRateRule>> selectedRules = new HashMap<>();
        Map<CostRuleKey, CostSelection> selectedCostRules = new HashMap<>();
        Map<LocalDate, List<CostLaborRateRule>> costRulesByDate = new HashMap<>();
        Map<UnitPair, Boolean> equivalentUnits = new HashMap<>();
        BigDecimal hourlyRate = settings.findByFactoryId(factoryId)
                .map(FactoryCostSettings::getLaborHourlyRate).orElse(null);

        EnumMap<Status, Long> counts = new EnumMap<>(Status.class);
        for (Status status : Status.values()) counts.put(status, 0L);
        List<Row> rows = new ArrayList<>(source.size());
        BigDecimal ruleTotal = null;
        var external = externalLabor(factoryId, filter, source, scope);
        EnumMap<ExternalStatus, Long> externalCounts = new EnumMap<>(ExternalStatus.class);
        for (ExternalStatus status : ExternalStatus.values()) externalCounts.put(status, 0L);
        BigDecimal externalTotal = null;
        BigDecimal differenceTotal = null;
        for (CostLaborReport report : source) {
            Basis basis = "HOURS".equals(report.reportType()) || "SEGMENT".equals(report.reportKind())
                    ? Basis.TIME : Basis.PIECE;
            Long personMinutes = personMinutes(report);
            BigDecimal hours = personMinutes == null ? null : BigDecimal.valueOf(personMinutes)
                    .divide(MINUTES_PER_HOUR, 4, RoundingMode.HALF_UP);
            Calculation rule;
            RuleSource ruleSource;
            CostLaborRateRule costRule = null;
            CostLaborRateRule revokedRule = null;
            if (basis == Basis.TIME || hasCostRules) {
                var effective = costRulesByDate.computeIfAbsent(report.reportDate(),
                        date -> effectiveCostRules(versionsByRule, date));
                var key = new CostRuleKey(report.processId(), stage(report), report.productId(), report.reportDate(), basis);
                var selected = selectedCostRules.computeIfAbsent(key, lookup -> selectCostRule(effective, lookup));
                costRule = selected.applicable();
                if (basis == Basis.TIME) {
                    rule = hourly(personMinutes, costRule == null ? hourlyRate : costRule.getRate());
                    ruleSource = costRule == null ? RuleSource.FACTORY_HOURLY_SETTINGS : RuleSource.COST_RULE;
                } else {
                    ruleSource = RuleSource.COST_RULE;
                    rule = costRule == null ? Calculation.unavailable(selected.unavailableStatus())
                            : costPiece(factoryId, report, costRule, equivalentUnits);
                    if (rule.status() == Status.RULE_REVOKED) revokedRule = selected.inactive();
                }
            } else {
                rule = piece(factoryId, report, selectedRules, disabledRules);
                ruleSource = RuleSource.PAYROLL_FALLBACK;
            }
            counts.merge(rule.status(), 1L, Long::sum);
            BigDecimal linked = external.map(values -> values.get(LaborKey.from(report))).orElse(null);
            ExternalStatus externalStatus = external.isEmpty() ? ExternalStatus.NO_EXTERNAL_DATA
                    : linked == null ? ExternalStatus.UNLINKABLE : ExternalStatus.LINKED;
            externalCounts.merge(externalStatus, 1L, Long::sum);
            BigDecimal externalAmount = maskAmounts || linked == null ? null : linked.setScale(2, RoundingMode.HALF_UP);
            BigDecimal amount = maskAmounts ? null : rule.amount();
            BigDecimal difference = amount == null || externalAmount == null ? null : amount.subtract(externalAmount);
            if (externalAmount != null) externalTotal = externalTotal == null ? externalAmount : externalTotal.add(externalAmount);
            if (difference != null) differenceTotal = differenceTotal == null ? difference : differenceTotal.add(difference);
            if (amount != null) ruleTotal = ruleTotal == null ? amount : ruleTotal.add(amount);
            rows.add(new Row(report.id(), report.reportDate(), report.processId(), report.processName(),
                    report.productId(), report.productName(), report.orderId(), report.orderNumber(),
                    report.reporterId(), report.reporterName(), basis, report.goodQuantity(), report.outputUnit(),
                    report.workMinutes(), hours, rule.status(), externalStatus, amount, externalAmount, difference,
                    ruleSource, costRule == null ? null : costRule.getRuleId(),
                    costRule == null ? null : costRule.getRevision(),
                    revokedRule == null ? null : revokedRule.getRevocationReason(),
                    revokedRule == null ? null : revokedRule.getRevocationDetail()));
        }
        return new Result(filter, dataAsOf, "CNY", maskAmounts, !protectedIds.isEmpty(), counts,
                externalCounts, ruleTotal, externalTotal, differenceTotal, List.copyOf(rows));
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
        var key = new RuleKey(stage(report), report.productId(), report.reportDate());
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

    private static String stage(CostLaborReport report) {
        return report.processCategory() == null ? report.processId() : report.processCategory();
    }

    private static List<CostLaborRateRule> effectiveCostRules(Map<UUID, List<CostLaborRateRule>> versionsByRule,
                                                             LocalDate date) {
        // Resolve the version before checking the end date to avoid reviving superseded versions.
        return versionsByRule.values().stream()
                .flatMap(history -> history.stream()
                        .filter(rule -> rule.getEffectiveFrom() == null || !date.isBefore(rule.getEffectiveFrom()))
                        .findFirst().stream())
                .filter(rule -> rule.getEffectiveTo() == null || !date.isAfter(rule.getEffectiveTo()))
                .toList();
    }

    private static CostSelection selectCostRule(List<CostLaborRateRule> versions, CostRuleKey key) {
        // Match the three payroll query steps and PostgreSQL's default NULLS FIRST for DESC.
        var ranking = Comparator.comparingInt(key::selectionStep)
                .thenComparing(CostLaborRateRule::getPriority, Comparator.nullsFirst(Comparator.reverseOrder()))
                .thenComparing(CostLaborRateRule::getSourcePayrollRuleId, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(CostLaborRateRule::getId);
        CostLaborRateRule applicable = null;
        CostLaborRateRule inactive = null;
        for (var rule : versions) {
            if (rule.getBasis() != key.basis()) continue;
            if (key.basis() == Basis.TIME && !key.coversScope(rule)) continue;
            if (rule.getStatus() == CostLaborRateRule.Status.ACTIVE) {
                if (applicable == null || ranking.compare(rule, applicable) < 0) applicable = rule;
            } else if (key.coversScope(rule) && (inactive == null || ranking.compare(rule, inactive) < 0)) {
                inactive = rule;
            }
        }
        return new CostSelection(applicable, inactive);
    }

    private Calculation costPiece(String factoryId, CostLaborReport report, CostLaborRateRule rule,
            Map<UnitPair, Boolean> equivalentUnits) {
        if (report.outputUnit() == null || report.outputUnit().isBlank()) {
            return Calculation.unavailable(Status.MISSING_UNIT);
        }
        boolean comparable = rule.getSource() == CostLaborRateRule.Source.COPIED_FROM_PAYROLL
                ? UnitContractServiceImpl.describeBuiltIn(report.outputUnit()).filter(PIECE_UNIT::equals).isPresent()
                : equivalentUnits.computeIfAbsent(new UnitPair(report.outputUnit(), rule.getUnit()),
                        pair -> units.areEquivalent(factoryId, pair.reportUnit(), pair.ruleUnit()));
        if (!comparable) {
            return Calculation.unavailable(Status.INCOMPARABLE_UNIT);
        }
        if (report.goodQuantity() == null) return Calculation.unavailable(Status.MISSING_QUANTITY);
        if (report.goodQuantity().signum() < 0) return Calculation.unavailable(Status.INVALID_QUANTITY);
        if (rule.getRate() == null) return Calculation.unavailable(Status.UNMATCHED_RULE);
        try {
            return Calculation.matched(rule.calculatePieceAmount(report.goodQuantity()).setScale(2, RoundingMode.HALF_UP));
        } catch (ArithmeticException exception) {
            return Calculation.unavailable(Status.INVALID_QUANTITY);
        }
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
