package com.cretas.aims.service.yield.costview;

import com.cretas.aims.entity.CostLaborRateRule;
import com.cretas.aims.entity.CostLaborRateRule.RevocationReason;
import com.cretas.aims.entity.CostLaborRateRule.Source;
import com.cretas.aims.entity.CostLaborRateRule.Status;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.CostLaborRateRuleRepository;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.PieceRateRuleRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.WorkProcessRepository;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import com.cretas.aims.service.unit.CanonicalUnit;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.UnitDimension;
import com.cretas.aims.service.yield.costview.CostLaborReviewService.Basis;
import com.cretas.aims.service.yield.WeighingEntryRules;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class CostLaborRateRuleService {
    static final String PAYROLL_UNIT = "件";
    static final String HOUR_UNIT = "hour";
    private static final BigDecimal MAX_RATE = new BigDecimal("999999.9999");
    private static final Set<UnitDimension> OUTPUT_UNITS = Set.of(UnitDimension.MASS, UnitDimension.VOLUME,
            UnitDimension.LENGTH, UnitDimension.AREA, UnitDimension.COUNT, UnitDimension.PACKAGE);

    private final CostLaborRateRuleRepository rules;
    private final FactoryRepository factories;
    private final PieceRateRuleRepository payroll;
    private final ProductTypeRepository products;
    private final WorkProcessRepository processes;
    private final UnitContractService units;
    private final ProcessSecretAccessService secretAccess;

    public record Edit(Integer expectedVersion, String name, String processId, String processStageType,
                       String productTypeId, Basis basis, BigDecimal rate, String unit, Integer priority,
                       LocalDate effectiveFrom, LocalDate effectiveTo) {}

    public record Revoke(Integer expectedVersion, RevocationReason reason, String detail) {}

    public record CopyReceipt(String factoryId, List<String> keyFields, int copied, int skipped) {}

    public record Version(UUID ruleId, int version, String name, String processId, String processStageType,
                          String productTypeId, Basis basis, BigDecimal rate, String unit, Integer priority,
                          Integer tier1Threshold, Integer tier2Threshold, BigDecimal tier2Rate, BigDecimal tier3Rate,
                          LocalDate effectiveFrom, LocalDate effectiveTo, Status status, Source source,
                          Long sourcePayrollRuleId, RevocationReason revocationReason, String revocationDetail,
                          long createdBy, LocalDateTime createdAt) {
        public static Version of(CostLaborRateRule rule, boolean mask) {
            return new Version(rule.getRuleId(), rule.getRevision(), rule.getName(), rule.getProcessId(),
                    rule.getProcessStageType(), rule.getProductTypeId(), rule.getBasis(), mask ? null : rule.getRate(),
                    rule.getUnit(), rule.getPriority(), rule.getTier1Threshold(), rule.getTier2Threshold(),
                    mask ? null : rule.getTier2Rate(), mask ? null : rule.getTier3Rate(), rule.getEffectiveFrom(),
                    rule.getEffectiveTo(), rule.getStatus(), rule.getSource(), rule.getSourcePayrollRuleId(),
                    rule.getRevocationReason(), rule.getRevocationDetail(), rule.getCreatedBy(), rule.getCreatedAt());
        }
    }

    public record RuleList(boolean amountsMasked, LocalDate businessDate, List<Version> versions) {}

    @Transactional(readOnly = true)
    public RuleList list(String factoryId, boolean mask) {
        var protectedProducts = secretAccess.protectedProductTypeIds(factoryId);
        return new RuleList(mask, today(), rules.findByFactoryIdOrderByRuleIdAscRevisionDesc(factoryId).stream()
                .filter(rule -> rule.getProductTypeId() == null || !protectedProducts.contains(rule.getProductTypeId()))
                .map(rule -> Version.of(rule, mask)).toList());
    }

    @Transactional
    public CostLaborRateRule create(String factoryId, long actor, Edit edit) {
        lockFactory(factoryId);
        return saveEdit(factoryId, actor, edit, null);
    }

    @Transactional
    public CostLaborRateRule edit(String factoryId, UUID ruleId, long actor, Edit edit) {
        lockFactory(factoryId);
        var latest = latest(factoryId, ruleId, edit.expectedVersion());
        if (edit.effectiveFrom() == null || edit.effectiveFrom().isBefore(today())
                || (latest.getEffectiveFrom() != null && edit.effectiveFrom().isBefore(latest.getEffectiveFrom()))) {
            throw error(400, "revisionDate");
        }
        return saveEdit(factoryId, actor, edit, latest);
    }

    @Transactional
    public CostLaborRateRule revoke(String factoryId, UUID ruleId, long actor, Revoke revoke) {
        lockFactory(factoryId);
        var latest = latest(factoryId, ruleId, revoke.expectedVersion());
        String detail = clean(revoke.detail());
        if (revoke.reason() == null || (revoke.reason() == RevocationReason.OTHER && detail == null)
                || (detail != null && detail.length() > 500)) {
            throw error(400, "reason");
        }
        return rules.save(CostLaborRateRule.builder().factoryId(factoryId).ruleId(ruleId)
                .revision(latest.getRevision() + 1).name(latest.getName()).description(latest.getDescription())
                .processId(latest.getProcessId()).processStageType(latest.getProcessStageType())
                .payrollWorkTypeId(latest.getPayrollWorkTypeId()).productTypeId(latest.getProductTypeId())
                .basis(latest.getBasis()).unit(latest.getUnit()).rate(latest.getRate()).priority(latest.getPriority())
                .tier1Threshold(latest.getTier1Threshold()).tier2Threshold(latest.getTier2Threshold())
                .tier2Rate(latest.getTier2Rate()).tier3Rate(latest.getTier3Rate()).maxTierCount(latest.getMaxTierCount())
                .effectiveFrom(today()).status(Status.REVOKED).source(latest.getSource())
                .sourcePayrollRuleId(latest.getSourcePayrollRuleId()).revocationReason(revoke.reason())
                .revocationDetail(detail).createdBy(actor).build());
    }

    @Transactional
    public CopyReceipt copyFromPayroll(String factoryId, long actor) {
        lockFactory(factoryId);
        var copiedIds = new HashSet<>(rules.findCopiedPayrollIds(factoryId));
        var latestCopies = new HashMap<Long, CostLaborRateRule>();
        for (var version : rules.findByFactoryIdOrderByRuleIdAscRevisionDesc(factoryId)) {
            if (version.getSourcePayrollRuleId() != null) {
                latestCopies.putIfAbsent(version.getSourcePayrollRuleId(), version);
            }
        }
        var originals = payroll.findByFactoryId(factoryId);
        LocalDate copyDate = today();
        int copied = 0;
        for (var original : originals) {
            var latest = latestCopies.get(original.getId());
            boolean firstCopy = copiedIds.add(original.getId());
            if (!firstCopy && (latest == null || latest.getStatus() != Status.REVOKED
                    || !Boolean.TRUE.equals(original.getIsActive())
                    || (original.getEffectiveTo() != null && original.getEffectiveTo().isBefore(copyDate)))) {
                continue;
            }
            LocalDate from = original.getEffectiveFrom();
            if (!firstCopy && (from == null || from.isBefore(copyDate))) from = copyDate;
            rules.save(CostLaborRateRule.builder().factoryId(factoryId)
                    .ruleId(firstCopy ? UUID.randomUUID() : latest.getRuleId())
                    .revision(firstCopy ? 1 : latest.getRevision() + 1)
                    .name(original.getName()).description(original.getDescription())
                    .processStageType(original.getProcessStageType()).productTypeId(original.getProductTypeId())
                    .payrollWorkTypeId(original.getWorkTypeId()).basis(Basis.PIECE).unit(PAYROLL_UNIT)
                    .rate(original.getTier1Rate()).tier1Threshold(original.getTier1Threshold())
                    .tier2Threshold(original.getTier2Threshold()).tier2Rate(original.getTier2Rate())
                    .tier3Rate(original.getTier3Rate()).maxTierCount(original.getMaxTierCount())
                    .priority(original.getPriority()).effectiveFrom(from)
                    .effectiveTo(original.getEffectiveTo())
                    .status(Boolean.TRUE.equals(original.getIsActive()) ? Status.ACTIVE : Status.DISABLED)
                    .source(Source.COPIED_FROM_PAYROLL).sourcePayrollRuleId(original.getId()).createdBy(actor).build());
            copied++;
        }
        return new CopyReceipt(factoryId, List.of("factoryId", "sourcePayrollRuleId"), copied, originals.size() - copied);
    }

    private CostLaborRateRule saveEdit(String factoryId, long actor, Edit edit, CostLaborRateRule latest) {
        String name = clean(edit.name());
        String process = clean(edit.processId());
        String stage = clean(edit.processStageType());
        String product = clean(edit.productTypeId());
        if (name == null || name.length() > 100 || edit.basis() == null || edit.rate() == null
                || edit.rate().signum() <= 0 || edit.rate().compareTo(MAX_RATE) > 0
                || edit.rate().stripTrailingZeros().scale() > 4 || edit.priority() == null || edit.effectiveFrom() == null
                || (edit.effectiveTo() != null && edit.effectiveTo().isBefore(edit.effectiveFrom()))) {
            throw error(400, "fields");
        }
        if ((process != null && (stage != null || process.length() > 191
                || processes.findByFactoryIdAndId(factoryId, process).isEmpty()))
                || (stage != null && (stage.length() > 50
                || (latest == null || !stage.equals(latest.getProcessStageType()))))
                || (product != null && (product.length() > 191
                || products.findByIdAndFactoryId(product, factoryId).isEmpty()))) {
            throw error(400, "scope");
        }
        requireVisible(factoryId, product);
        String rawUnit = clean(edit.unit());
        CanonicalUnit unit = (rawUnit == null ? Optional.<CanonicalUnit>empty() : units.describe(factoryId, rawUnit))
                .filter(CanonicalUnit::active).orElseThrow(() -> error(400, "unit"));
        if ((edit.basis() == Basis.TIME && (unit.dimension() != UnitDimension.TIME
                || !units.areEquivalent(factoryId, rawUnit, HOUR_UNIT)))
                || (edit.basis() == Basis.PIECE && !OUTPUT_UNITS.contains(unit.dimension()))) {
            throw error(400, "unit");
        }
        String storedUnit = edit.basis() == Basis.TIME ? HOUR_UNIT : units.storageUnit(factoryId, rawUnit);
        if (storedUnit.length() > 64) {
            throw error(400, "unit");
        }
        return rules.save(CostLaborRateRule.builder().factoryId(factoryId)
                .ruleId(latest == null ? UUID.randomUUID() : latest.getRuleId())
                .revision(latest == null ? 1 : latest.getRevision() + 1).name(name)
                .processId(process).processStageType(stage).productTypeId(product).basis(edit.basis())
                .rate(edit.rate()).unit(storedUnit).priority(edit.priority())
                .effectiveFrom(edit.effectiveFrom()).effectiveTo(edit.effectiveTo())
                .status(Status.ACTIVE).source(Source.MANUAL)
                .sourcePayrollRuleId(latest == null ? null : latest.getSourcePayrollRuleId()).createdBy(actor).build());
    }

    private CostLaborRateRule latest(String factoryId, UUID ruleId, Integer expectedVersion) {
        var latest = rules.findFirstByFactoryIdAndRuleIdOrderByRevisionDesc(factoryId, ruleId)
                .orElseThrow(() -> error(404, "notFound"));
        requireVisible(factoryId, latest.getProductTypeId());
        if (expectedVersion == null || expectedVersion != latest.getRevision() || latest.getStatus() == Status.REVOKED) {
            throw error(409, "stale");
        }
        return latest;
    }

    private void requireVisible(String factoryId, String product) {
        if (product != null && secretAccess.protectedProductTypeIds(factoryId).contains(product)) {
            throw error(404, "notFound");
        }
    }

    private void lockFactory(String factoryId) {
        // Serialize copies and append operations within the tenant, including first writes.
        factories.findByIdForUpdate(factoryId).orElseThrow(() -> error(404, "notFound"));
    }

    private static LocalDate today() {
        return LocalDate.now(WeighingEntryRules.FACTORY_ZONE);
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    public static BusinessException error(int status, String reason) {
        String key = "costLaborRules." + reason;
        return new BusinessException(status, ErrorMessages.text(key)).withHint(ErrorMessages.text(key + ".hint"));
    }
}
