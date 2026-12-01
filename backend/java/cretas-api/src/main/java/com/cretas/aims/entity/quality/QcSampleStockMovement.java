package com.cretas.aims.entity.quality;

import com.cretas.aims.entity.BaseEntity;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 抽样消耗的库存流水, 只增不改。扣减一条负数, 冲销一条正数并指向它冲的那条。
 * 一条登记最多一条扣减、一条冲销 (唯一约束); 三本账 (原料 / 半成品 / 成品) 都记在这里。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@NoArgsConstructor
@AllArgsConstructor
@SuperBuilder
@Entity
@Table(name = "qc_sample_stock_movements",
        uniqueConstraints = {
                @UniqueConstraint(name = "ux_qc_sample_movement", columnNames = {"consumption_id", "movement_type"}),
                @UniqueConstraint(name = "ux_qc_sample_reversal", columnNames = {"reversal_of_id"})
        },
        indexes = {
                @Index(name = "idx_qc_sample_move_stock", columnList = "factory_id,stock_type,stock_id"),
                @Index(name = "idx_qc_sample_move_time", columnList = "factory_id,occurred_at")
        })
public class QcSampleStockMovement extends BaseEntity {

    /** 流水类型: 抽样消耗。 */
    public static final String CONSUMPTION = "QC_SAMPLE_CONSUMPTION";
    /** 流水类型: 抽样消耗冲销 (样品退回)。 */
    public static final String REVERSAL = "QC_SAMPLE_CONSUMPTION_REVERSAL";

    @jakarta.persistence.PreRemove
    protected void preventRemove() {
        throw new UnsupportedOperationException("QcSampleStockMovement is append-only; removal not allowed");
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "factory_id", nullable = false, length = 64)
    private String factoryId;

    @Column(name = "consumption_id", nullable = false)
    private Long consumptionId;

    @Column(name = "movement_type", nullable = false, length = 40)
    private String movementType;

    @Enumerated(EnumType.STRING)
    @Column(name = "stock_type", nullable = false, length = 32)
    private StockType stockType;

    @Column(name = "stock_id", nullable = false, length = 191)
    private String stockId;

    /** 冗余: 物料类型 (仅原料), 进销存台账按物料汇总用。 */
    @Column(name = "material_type_id", length = 191)
    private String materialTypeId;

    @Column(name = "production_batch_id")
    private Long productionBatchId;

    /** 扣减为负, 冲销为正 (库存批次单位)。 */
    @Column(name = "quantity", nullable = false, precision = 18, scale = 6)
    private BigDecimal quantity;

    @Column(name = "unit", nullable = false, length = 20)
    private String unit;

    @Column(name = "balance_before", nullable = false, precision = 18, scale = 6)
    private BigDecimal balanceBefore;

    @Column(name = "balance_after", nullable = false, precision = 18, scale = 6)
    private BigDecimal balanceAfter;

    /** 仅冲销: 被冲的那条流水。 */
    @Column(name = "reversal_of_id")
    private Long reversalOfId;

    /**
     * 仅冲销: 这次退样把已用完的原料 / 在制批次记回了不良品隔离 (召回或本计划质检不合格) ⇒ true; 其余 null。
     * 判定当时写下, 之后不改; 报损审批只认带这个标记的冲销 (QC-B290-N3-R2 B-1)。
     */
    @Column(name = "return_quarantined")
    private Boolean returnQuarantined;

    @Column(name = "operator_id", nullable = false)
    private Long operatorId;

    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;
}
