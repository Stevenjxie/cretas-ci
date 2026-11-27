package com.cretas.aims.entity;

import com.cretas.aims.service.yield.costview.CostLaborReviewService.Basis;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.SQLDelete;
import org.hibernate.annotations.Where;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

@Entity
@Table(name = "cost_labor_rate_rules")
@Immutable
@SQLDelete(sql = "UPDATE cost_labor_rate_rules SET deleted_at = NOW() WHERE id = ?")
@Where(clause = "deleted_at IS NULL")
@Getter
@SuperBuilder
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class CostLaborRateRule extends BaseEntity {
    public enum Status { ACTIVE, DISABLED, REVOKED }
    public enum Source { COPIED_FROM_PAYROLL, MANUAL }
    public enum RevocationReason { INCORRECT_RATE, PROCESS_CHANGED, PRODUCT_DISCONTINUED, NO_LONGER_APPLIES, OTHER }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "rule_id", nullable = false)
    private UUID ruleId;
    @Column(name = "revision", nullable = false)
    private int revision;
    @Column(name = "factory_id", nullable = false, length = 191)
    private String factoryId;
    @Column(name = "name", nullable = false, length = 100)
    private String name;
    @Column(name = "description", columnDefinition = "text")
    private String description;
    @Column(name = "process_id", length = 191)
    private String processId;
    @Column(name = "process_stage_type", length = 50)
    private String processStageType;
    @Column(name = "payroll_work_type_id", length = 191)
    private String payrollWorkTypeId;
    @Column(name = "product_type_id", length = 191)
    private String productTypeId;
    @Enumerated(EnumType.STRING)
    @Column(name = "basis", nullable = false, length = 10)
    private Basis basis;
    @Column(name = "rate", precision = 10, scale = 4)
    private BigDecimal rate;
    @Column(name = "unit", nullable = false, length = 64)
    private String unit;
    @Column(name = "tier1_threshold")
    private Integer tier1Threshold;
    @Column(name = "tier2_threshold")
    private Integer tier2Threshold;
    @Column(name = "tier2_rate", precision = 10, scale = 4)
    private BigDecimal tier2Rate;
    @Column(name = "tier3_rate", precision = 10, scale = 4)
    private BigDecimal tier3Rate;
    @Column(name = "max_tier_count")
    private Integer maxTierCount;
    @Column(name = "priority")
    private Integer priority;
    @Column(name = "effective_from")
    private LocalDate effectiveFrom;
    @Column(name = "effective_to")
    private LocalDate effectiveTo;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 10)
    private Status status;
    @Enumerated(EnumType.STRING)
    @Column(name = "source", nullable = false, length = 24)
    private Source source;
    @Column(name = "source_payroll_rule_id")
    private Long sourcePayrollRuleId;
    @Enumerated(EnumType.STRING)
    @Column(name = "revocation_reason", length = 24)
    private RevocationReason revocationReason;
    @Column(name = "revocation_detail", length = 500)
    private String revocationDetail;
    @Column(name = "created_by", nullable = false)
    private long createdBy;

    public BigDecimal calculatePieceAmount(BigDecimal quantity) {
        if (source == Source.MANUAL) {
            return rate.multiply(quantity);
        }
        return PieceRateRule.builder().tier1Threshold(tier1Threshold).tier1Rate(rate)
                .tier2Threshold(tier2Threshold).tier2Rate(tier2Rate).tier3Rate(tier3Rate)
                .maxTierCount(maxTierCount).build().calculateWage(quantity.intValueExact());
    }
}
