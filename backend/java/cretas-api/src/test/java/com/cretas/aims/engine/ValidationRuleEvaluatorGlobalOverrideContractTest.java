package com.cretas.aims.engine;

import com.cretas.aims.entity.config.FactoryValidationRule;
import com.cretas.aims.repository.config.FactoryValidationRuleRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ValidationRuleEvaluatorGlobalOverrideContractTest {

    @Mock FactoryValidationRuleRepository ruleRepository;
    @Mock SpelConditionEvaluator spelEvaluator;

    @Test
    void tenantRuleWithSameCodeIsNotSkipped() {
        FactoryValidationRule tenantRule = FactoryValidationRule.builder()
                .factoryId("F006").moduleCode("sales_order").operation("UPDATE")
                .ruleCode("DRAFT_ONLY_EDIT").condition("true")
                .errorMessage("tenant rule").severity("BLOCK").build();
        when(ruleRepository.findByFactoryIdAndModuleCodeAndOperationAndEnabledTrueOrderBySortOrder(
                eq("F006"), eq("sales_order"), eq("UPDATE"))).thenReturn(List.of(tenantRule));
        when(spelEvaluator.evaluateCondition(eq("true"), anyMap())).thenReturn(true);

        ValidationRuleEvaluator evaluator = new ValidationRuleEvaluator(ruleRepository, spelEvaluator);

        assertThatThrownBy(() -> evaluator.validate("F006", "sales_order", "UPDATE",
                Map.of("status", "FINANCE_REJECTED"), java.util.Set.of("DRAFT_ONLY_EDIT")))
                .hasMessageContaining("tenant rule");
    }

    @Test
    void globalBuiltInRuleCanBeSkippedPrecisely() {
        FactoryValidationRule globalRule = FactoryValidationRule.builder()
                .moduleCode("sales_order").operation("UPDATE")
                .ruleCode("DRAFT_ONLY_EDIT").condition("true")
                .errorMessage("built-in rule").severity("BLOCK").build();
        when(ruleRepository.findByFactoryIdAndModuleCodeAndOperationAndEnabledTrueOrderBySortOrder(
                eq("F006"), eq("sales_order"), eq("UPDATE"))).thenReturn(List.of());
        when(ruleRepository.findGlobalRules("sales_order", "UPDATE")).thenReturn(List.of(globalRule));

        ValidationRuleEvaluator evaluator = new ValidationRuleEvaluator(ruleRepository, spelEvaluator);

        evaluator.validate("F006", "sales_order", "UPDATE",
                Map.of("status", "FINANCE_REJECTED"), java.util.Set.of("DRAFT_ONLY_EDIT"));
    }
}
