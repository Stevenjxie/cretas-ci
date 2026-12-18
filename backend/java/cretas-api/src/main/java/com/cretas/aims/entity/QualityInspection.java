package com.cretas.aims.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.hypersistence.utils.hibernate.type.json.JsonBinaryType;
import lombok.*;
import org.hibernate.annotations.Type;
import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import org.hibernate.annotations.Where;
/**
 * 质量检验实体类
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(exclude = {"productionBatch", "inspector"})
@AllArgsConstructor
@NoArgsConstructor
@Builder
@Entity
@Table(name = "quality_inspections",
       indexes = {
           @Index(name = "idx_inspection_factory", columnList = "factory_id"),
           @Index(name = "idx_inspection_batch", columnList = "production_batch_id"),
           @Index(name = "idx_inspection_date", columnList = "inspection_date"),
           @Index(name = "idx_inspection_material_batch", columnList = "material_batch_id")
       }
)
@Where(clause = "deleted_at IS NULL")
public class QualityInspection extends BaseEntity {
    @Id
    @Column(name = "id", nullable = false, length = 191)
    private String id;

    /**
     * 质检业务编号 QI-YYYYMMDD-NNNN (同厂同日递增, 含软删行不复用), 给用户看、可搜索。
     *
     * <p>由数据库 BEFORE INSERT 触发器 {@code trg_quality_inspection_number} 发号
     * (V20261119_86: 同厂同日 advisory 锁串行 + 唯一索引兜底), 所以这里 insertable/updatable=false,
     * Hibernate 插入后回读。应用代码不写也改不了它; 存量行由同一迁移按 created_at 回填。
     * 为 null = 没编上号 (H2 单测无触发器 / 两个日期都缺的历史行), 界面显示「未编号」, ⛔ 不拿 id 顶替。</p>
     */
    @org.hibernate.annotations.Generated(event = org.hibernate.generator.EventType.INSERT)
    @Column(name = "inspection_number", length = 40, insertable = false, updatable = false)
    private String inspectionNumber;

    @Column(name = "factory_id", nullable = false)
    private String factoryId;
    @Column(name = "production_batch_id")
    private Long productionBatchId;

    @Enumerated(EnumType.STRING)
    @Column(name = "inspection_stage", length = 20)
    private InspectionStage inspectionStage;

    @Enumerated(EnumType.STRING)
    @Column(name = "inspection_object_type", length = 24)
    private InspectionObjectType inspectionObjectType;

    @Column(name = "inspection_object_id", length = 191)
    private String inspectionObjectId;

    @Column(name = "inspection_object_number", length = 191)
    private String inspectionObjectNumber;

    @Type(JsonBinaryType.class)
    @Column(name = "standard_snapshot", columnDefinition = "jsonb")
    private Map<String, Object> standardSnapshot;

    public enum InspectionStage {
        INCOMING, IN_PROCESS, WAREHOUSE_IN, OUTBOUND, OTHER
    }

    public enum InspectionObjectType {
        MATERIAL_BATCH, PRODUCTION_BATCH, FINISHED_GOODS_BATCH, SALES_DELIVERY
    }

    /**
     * Sprint 9 P1.1 Fix 2: 关联 {@link MaterialBatch#getId()} (String, length 191, UUID).
     * Nullable for backwards-compat — 历史记录仅通过 {@code production_batch_id} 关联
     * {@link ProductionBatch}, 新记录可选用 material_batch_id 直接关联 MaterialBatch
     * (供 {@code QualityCheckSummaryTool} 按 batch_number 直查).
     */
    @Column(name = "material_batch_id", length = 191)
    private String materialBatchId;

    @Column(name = "inspector_id", nullable = false)
    private Long inspectorId;
    @Column(name = "inspection_date", nullable = false)
    private LocalDate inspectionDate;
    @Column(name = "sample_size", nullable = false, precision = 10, scale = 2)
    private BigDecimal sampleSize;

    /** 抽样量单位（可空，兼容历史质检记录；数量、重量等均按同一单位计算）。 */
    @Column(name = "sample_unit", length = 32)
    private String sampleUnit;
    @Column(name = "pass_count", nullable = false, precision = 10, scale = 2)
    private BigDecimal passCount;
    @Column(name = "fail_count", nullable = false, precision = 10, scale = 2)
    private BigDecimal failCount;
    @Column(name = "pass_rate", precision = 5, scale = 2)
    private BigDecimal passRate;
    @Column(name = "result", length = 20)
    private String result;  // PASS, FAIL, CONDITIONAL

    /**
     * Sprint 4 W1 Q-MODE-1: 检验模式 (全检 vs 抽检). nullable for backfill compat.
     * 全检 (FULL_INSPECTION) 意味 sample_size == 生产批量;
     * 抽检 (SAMPLING) 意味 sample_size < 生产批量, sampleSize 应反映实际抽样数.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "inspection_mode", length = 20)
    private InspectionMode inspectionMode;

    @Column(name = "notes", columnDefinition = "TEXT")
    private String notes;

    /**
     * 检验模式枚举.
     * <ul>
     *   <li>FULL_INSPECTION - 全检 (逐件检验, sample_size == 生产批量)</li>
     *   <li>SAMPLING - 抽检 (按抽样标准检验部分样本)</li>
     * </ul>
     */
    public enum InspectionMode {
        FULL_INSPECTION,
        SAMPLING
    }

    /**
     * 持久化前自动生成 ID
     */
    @PrePersist
    public void prePersist() {
        if (this.id == null || this.id.isEmpty()) {
            this.id = java.util.UUID.randomUUID().toString();
        }
    }

    // ==================== 计算字段 ====================

    /**
     * 缺陷率 (计算字段，不存储在数据库)
     * defectRate = failCount / sampleSize * 100
     */
    @Transient
    public java.math.BigDecimal getDefectRate() {
        if (sampleSize == null || sampleSize.compareTo(java.math.BigDecimal.ZERO) == 0) {
            return java.math.BigDecimal.ZERO;
        }
        if (failCount == null) {
            return java.math.BigDecimal.ZERO;
        }
        return failCount.multiply(java.math.BigDecimal.valueOf(100))
                .divide(sampleSize, 2, java.math.RoundingMode.HALF_UP);
    }

    /**
     * 质量等级 (计算字段，基于合格率)
     * A: >= 95%
     * B: >= 85%
     * C: >= 70%
     * D: < 70%
     */
    @Transient
    public String getQualityGrade() {
        if (passRate == null) {
            return null;
        }
        double rate = passRate.doubleValue();
        if (rate >= 95) return "A";
        if (rate >= 85) return "B";
        if (rate >= 70) return "C";
        return "D";
    }

    // AI-configured custom fields stored as JSONB
    @Type(JsonBinaryType.class)
    @Column(name = "custom_fields", columnDefinition = "jsonb")
    @Builder.Default
    private Map<String, Object> customFields = new HashMap<>();

    // 关联关系 (使用 @JsonIgnore 防止循环引用)
    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "production_batch_id", referencedColumnName = "id", insertable = false, updatable = false)
    private ProductionBatch productionBatch;

    /** Sprint 9 P1.1 Fix 2: optional MaterialBatch 关联. */
    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "material_batch_id", referencedColumnName = "id", insertable = false, updatable = false)
    private MaterialBatch materialBatch;

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "inspector_id", referencedColumnName = "id", insertable = false, updatable = false)
    private User inspector;
}
