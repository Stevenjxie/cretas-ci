package com.cretas.aims.service;

import com.cretas.aims.entity.PieceRateRule;
import com.cretas.aims.repository.PieceRateRuleRepository;

import java.time.LocalDate;
import java.util.Optional;

/** Selects a piece rate without creating wage or payroll records. */
public final class PieceRateRuleSelection {
    private PieceRateRuleSelection() {}

    public static Optional<PieceRateRule> findApplicableRule(PieceRateRuleRepository repository, String factoryId,
            String processStageType, String productTypeId, LocalDate date) {
        if (processStageType != null && productTypeId != null) {
            var match = repository.findBestMatchingRule(factoryId, processStageType, productTypeId, date);
            if (match.isPresent()) {
                return match;
            }
        }

        if (processStageType != null) {
            var processRules = repository.findEffectiveRulesByProcessStage(factoryId, processStageType, date);
            if (!processRules.isEmpty()) {
                return Optional.of(processRules.get(0));
            }
        }

        return repository.findEffectiveRules(factoryId, date).stream().findFirst();
    }
}
