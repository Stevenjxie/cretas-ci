package com.cretas.aims.repository;

import com.cretas.aims.entity.CostLaborRateRule;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface CostLaborRateRuleRepository extends JpaRepository<CostLaborRateRule, Long> {
    List<CostLaborRateRule> findByFactoryIdOrderByRuleIdAscRevisionDesc(String factoryId);

    Optional<CostLaborRateRule> findFirstByFactoryIdAndRuleIdOrderByRevisionDesc(String factoryId, UUID ruleId);

    @Query(value = """
            SELECT source_payroll_rule_id FROM cost_labor_rate_rules
            WHERE factory_id = :factoryId AND revision = 1 AND source_payroll_rule_id IS NOT NULL
            """, nativeQuery = true)
    List<Long> findCopiedPayrollIds(String factoryId);
}
