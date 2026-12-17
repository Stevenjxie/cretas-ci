package com.cretas.aims.entity;

import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.enums.QualityStatus;
import com.cretas.aims.security.PriceSensitive;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.hypersistence.utils.hibernate.type.json.JsonBinaryType;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Type;
import org.hibernate.annotations.Generated;
import org.hibernate.generator.EventType;
import jakarta.persistence.*;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import org.hibernate.annotations.SQLDelete;
import org.hibernate.annotations.Where;
/**
 * 生产批次实体
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Data
@EqualsAndHashCode(callSuper = true)  // 继承 BaseEntity，需要调用 super
@Entity
@Table(name = "production_batches",
       indexes = {
           @Index(name = "idx_batch_factory", columnList = "factory_id"),
           @Index(name = "idx_batch_number", columnList = "batch_number"),
           @Index(name = "idx_batch_status", columnList = "status"),
           @Index(name = "idx_batch_plan", columnList = "production_plan_id")
       }
)
@Builder
@NoArgsConstructor
@AllArgsConstructor
// 见 ProductionPlan 上的同一条说明: BaseEntity(@MappedSuperclass) 的 @SQLDelete 被
// Hibernate 静默忽略, 必须显式声明在子类上。
// 普查 (2026-09-06): 全仓对 ProductionBatchRepository 的 delete/deleteById/deleteAll
// **0 处调用**, 也没有任何 CascadeType.REMOVE/ALL 关联指向 ProductionBatch
// ⇒ 本注解今天是防御性的(运行时零行为变化), 守的是「以后谁写了 delete() 不会变成物理删」。
@SQLDelete(sql = "UPDATE production_batches SET deleted_at = NOW() WHERE id = ?")
@Where(clause = "deleted_at IS NULL")
public class ProductionBatch extends BaseEntity {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id", nullable = false)
    private Long id;
    /**
     * 工厂ID
     */
    @Column(name = "factory_id", nullable = false, length = 50)
    private String factoryId;
     /**
      * 批次号
      */
    @NotBlank(message = "批次号不能为空")
    @Column(name = "batch_number", nullable = false, unique = true, length = 50)
    private String batchNumber;
     /**
      * 生产计划ID
      */
    @Column(name = "production_plan_id", length = 191)
    private String productionPlanId;
     /**
      * 产品类型ID (关联 ProductType.id，类型为 String)
      */
    @NotBlank(message = "产品类型ID不能为空")
    @Column(name = "product_type_id", nullable = false, length = 100)
    private String productTypeId;

    /**
     * 批次的工艺来源 —— 2026-08-09 (Steve 拍板) 起<b>只剩画布工艺一种</b>。
     *
     * <p>原有 LEGACY 值代表「没有画布工艺时回落到 product_work_processes 工序模板」的老路。
     * 老路已整条下架: Java 侧两级回落删除、DB 触发器改 RAISE EXCEPTION (V20261029_77)、
     * 存量整行备份后清空 (V20261029_78, prod 实测清掉 20 个批次)。
     *
     * <p>不要把 LEGACY 加回来。枚举里存在这个值, 就意味着有代码路径能产出它, 而那条路径
     * 正是「两处口径打架」的来源。要放宽只能是产品决策, 不是补个枚举值。
     */
    public enum WorkflowSelectionMode {
        WORKFLOW
    }

    /** Immutable creation-time decision populated atomically by the PostgreSQL insert trigger. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Generated(event = EventType.INSERT)
    @Enumerated(EnumType.STRING)
    @Column(name = "workflow_selection_mode", insertable = false, updatable = false, length = 16)
    private WorkflowSelectionMode workflowSelectionMode;

    /** Exact published Workflow selected when this batch row was inserted. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Generated(event = EventType.INSERT)
    @Column(name = "selected_workflow_id", insertable = false, updatable = false)
    private Long selectedWorkflowId;

    /** Exact definition version selected when this batch row was inserted. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Generated(event = EventType.INSERT)
    @Column(name = "selected_workflow_version", insertable = false, updatable = false)
    private Integer selectedWorkflowVersion;

    /** Exact revision/hash copied atomically from the production plan by the insert trigger. */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Generated(event = EventType.INSERT)
    @Column(name = "selected_workflow_revision_id", insertable = false, updatable = false)
    private Long selectedWorkflowRevisionId;

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Generated(event = EventType.INSERT)
    @Column(name = "selected_workflow_revision_hash", insertable = false, updatable = false, length = 64)
    private String selectedWorkflowRevisionHash;

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Generated(event = EventType.INSERT)
    @Column(name = "selected_bom_family_id", insertable = false, updatable = false, length = 64)
    private String selectedBomFamilyId;

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Generated(event = EventType.INSERT)
    @Type(JsonBinaryType.class)
    @Column(name = "selected_bom_recipe_ids_by_product", insertable = false, updatable = false, columnDefinition = "jsonb")
    private Map<String, String> selectedBomRecipeIdsByProduct;

    @Generated(event = EventType.INSERT)
    @Type(JsonBinaryType.class)
    @Column(name = "selected_bom_versions_by_product", insertable = false, updatable = false, columnDefinition = "jsonb")
    private Map<String, Integer> selectedBomVersionsByProduct;

    @Generated(event = EventType.INSERT)
    @Type(JsonBinaryType.class)
    @Column(name = "workflow_output_units_by_product", insertable = false, updatable = false, columnDefinition = "jsonb")
    private Map<String, String> workflowOutputUnitsByProduct;

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Generated(event = EventType.INSERT)
    @Type(JsonBinaryType.class)
    @Column(name = "target_finished_good_ids", insertable = false, updatable = false, columnDefinition = "jsonb")
    private java.util.List<String> targetFinishedGoodIds;
     /**
      * 产品名称
      */
    @Column(name = "product_name", length = 100)
    private String productName;
     /**
      * 计划数量
      */
    @PositiveOrZero(message = "计划数量不能为负数")
    @Column(name = "planned_quantity", precision = 12, scale = 2)
    private BigDecimal plannedQuantity;
     /**
      * 批次目标数量 (数据库 NOT NULL 字段).
      *
      * <p>库存生产允许 0，表示不预设计划产量、按实际报工累计；实际报工数量仍由
      * 报工 DTO / Service 的正数约束独立校验。负数在任何场景都不合法。</p>
      */
    @NotNull(message = "数量不能为空")
    @PositiveOrZero(message = "数量不能为负数")
    @Column(name = "quantity", nullable = false, precision = 10, scale = 2)
    private BigDecimal quantity;
     /**
      * 单位 (数据库NOT NULL字段)
      */
    @NotBlank(message = "单位不能为空")
    @Column(name = "unit", nullable = false, length = 20)
    private String unit;
     /**
      * 实际产量
      */
    @PositiveOrZero(message = "实际产量不能为负数")
    @Column(name = "actual_quantity", precision = 12, scale = 2)
    private BigDecimal actualQuantity;
     /**
      * 良品数量
      */
    @PositiveOrZero(message = "良品数量不能为负数")
    @Column(name = "good_quantity", precision = 12, scale = 2)
    private BigDecimal goodQuantity;
     /**
      * 不良品数量
      */
    @PositiveOrZero(message = "不良品数量不能为负数")
    @Column(name = "defect_quantity", precision = 12, scale = 2)
    private BigDecimal defectQuantity;
     /**
      * 批次状态: PLANNED, IN_PROGRESS, PAUSED, COMPLETED, CANCELLED
      */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ProductionBatchStatus status;
     /**
      * 质量状态: PENDING_INSPECTION, INSPECTING, PASSED, FAILED, PARTIAL_PASS, REWORK_REQUIRED, etc.
      */
    @Enumerated(EnumType.STRING)
    @Column(name = "quality_status", length = 30)
    private QualityStatus qualityStatus;
     /**
      * 开始时间
      */
    @Column(name = "start_time")
    private LocalDateTime startTime;
     /**
      * 结束时间
      */
    @Column(name = "end_time")
    private LocalDateTime endTime;
     /**
      * 生产线/设备ID (关联 FactoryEquipment.id，类型为 Long)
      */
    @Column(name = "equipment_id")
    private Long equipmentId;
     /**
      * 生产线名称
      */
    @Column(name = "equipment_name", length = 100)
    private String equipmentName;
     /**
      * 负责人ID
      */
    @Column(name = "supervisor_id")
    private Long supervisorId;
     /**
      * 负责人名称
      */
    @Column(name = "supervisor_name", length = 50)
    private String supervisorName;
     /**
      * 操作工人数
      */
    @Column(name = "worker_count")
    private Integer workerCount;
     /**
      * 工作时长（分钟）
      */
    @Column(name = "work_duration_minutes")
    private Integer workDurationMinutes;
     /**
      * 原料成本
      */
    @PriceSensitive(permission = "finance:read_write")
    @Column(name = "material_cost", precision = 12, scale = 2)
    private BigDecimal materialCost;
     /**
      * 人工成本
      */
    @PriceSensitive(permission = "finance:read_write")
    @Column(name = "labor_cost", precision = 12, scale = 2)
    private BigDecimal laborCost;
     /**
      * 设备成本
      */
    @PriceSensitive(permission = "finance:read_write")
    @Column(name = "equipment_cost", precision = 12, scale = 2)
    private BigDecimal equipmentCost;
     /**
      * 其他成本
      */
    @PriceSensitive(permission = "finance:read_write")
    @Column(name = "other_cost", precision = 12, scale = 2)
    private BigDecimal otherCost;
     /**
      * 总成本
      */
    @PriceSensitive(permission = "finance:read_write")
    @Column(name = "total_cost", precision = 12, scale = 2)
    private BigDecimal totalCost;
     /**
      * 单位成本
      */
    @PriceSensitive(permission = "finance:read_write")
    @Column(name = "unit_cost", precision = 12, scale = 4)
    private BigDecimal unitCost;
    /**
     * 成本不完整: 有投入成本未知 (例如原料批次没有单价)。
     *
     * <p>为 true 时 totalCost / unitCost 是「不知道」, {@link #calculateMetrics()} 不得再用已知分项
     * (原料按 0 + 人工) 求和把它改回「已知」。分项仍按已知部分记录, 只是汇总诚实留空。
     * 由物化 / 多产出分摊写入 (V20261103_90_1)。</p>
     */
    @Builder.Default
    @org.hibernate.annotations.ColumnDefault("false")
    @Column(name = "cost_incomplete", nullable = false)
    private Boolean costIncomplete = false;
     /**
      * 良品率
      */
    @Column(name = "yield_rate", precision = 12, scale = 2)
    private BigDecimal yieldRate;
     /**
      * 效率（实际产量/计划产量）
      */
    @Column(name = "efficiency", precision = 5, scale = 2)
    private BigDecimal efficiency;
     /**
      * 备注
      */
    @Column(name = "notes", columnDefinition = "TEXT")
    private String notes;
     /**
      * 创建人ID
      */
    @Column(name = "created_by")
    private Long createdBy;

    // ==================== Sprint 2 S2-4: 拍照证据 ====================

    /**
     * 是否需要拍照证据
     * 来自 SopConfig.photoConfig 或 ProductType 配置
     */
    @Builder.Default
    @Column(name = "photo_required")
    private Boolean photoRequired = false;

    /**
     * 关联的 SOP 配置 ID
     */
    @Column(name = "sop_config_id", length = 50)
    private String sopConfigId;

    /**
     * 已完成拍照的环节列表 (JSON数组)
     * 格式: ["RECEIVING", "SLICING", "PACKAGING"]
     */
    @Column(name = "photo_completed_stages", columnDefinition = "jsonb")
    private String photoCompletedStages;

    // ==================== AI Onboarding: Custom Fields ====================

    /**
     * AI-configured custom fields stored as JSONB.
     * e.g. {"drying_temp": 85, "seasoning_code": "A-003"}
     */
    @Type(JsonBinaryType.class)
    @Column(name = "custom_fields", columnDefinition = "jsonb")
    @Builder.Default
    private Map<String, Object> customFields = new HashMap<>();

    // ==================== 报工 P0-2: 跨单位指标守卫 ====================

    /**
     * plannedQuantity 所属的原计划单位。
     *
     * <p>末道报工产出单位 (份/盒) 与批次原计划单位 (kg) 不同时, completeProduction 会把
     * {@code unit} 覆盖成产出单位 (份), 使 batch/成品入库单位一致。但此时 {@code plannedQuantity}
     * 仍是原 kg 数 → {@code efficiency = actualQuantity(份)/plannedQuantity(kg)} 跨单位无意义。</p>
     *
     * <p>completeProduction 覆盖 unit 前把原单位写入此列; {@link #calculateMetrics()}
     * 判出此列与 {@code unit} 不是同一个单位 (按单位契约归一, 千克 ≡ kg) 时把 efficiency
     * 置 null (诚实留空, 镜像 yield 层 cumulative=null 做法), 而非算出垃圾值。</p>
     *
     * <p>D-W-01 (2026-11-10): <b>所有</b>写 plannedQuantity 的建批路径都同时写此列 ——
     * 从计划拷数的 (转批次 / 文员逐道录入) 写计划单位; 按批次自己单位填数的 (手工建批 / AI 建批 /
     * 读时兜底) 写批次单位。之后任何一次 save 都知道计划量按哪个单位计。
     * 此列为 null 的是本次之前的存量行: 见 {@link #sourcePlanUnit}, 认不出就不算 (宁空不假)。
     * <b>unitCost 不受此列影响</b>: 它是 totalCost (金额) ÷ good/actual (产出单位), 两个操作数里都没有
     * plannedQuantity —— 跨单位时它就是「元/份」, 有意义。此前跨单位也把 unitCost 置 null, 那会让
     * 文员录入批次 (产出 袋/盒、计划 kg, 正是本系统的主路径) 一 save 就丢掉单盒成本。</p>
     *
     * <p><b>持久化原因</b>: {@code @PreUpdate onUpdate()} 每次 save 都重算 calculateMetrics —
     * 若仅瞬态, 完工后质检改 qualityStatus 等无关更新会用 plannedUnit=null 重新算出垃圾值,
     * 覆盖已诚实置 null 的结果。持久化保证跨单位事实在批次生命周期内稳定。</p>
     */
    @Column(name = "planned_unit", length = 20)
    private String plannedUnit;

    /**
     * D-W-01: 所挂计划的计划单位 (只读, 随批次一起查出; 不落库)。
     *
     * <p>只给 {@link #plannedUnit} 为 null 的存量行用: 那时不知道 plannedQuantity 是从计划拷来的 (计划单位)
     * 还是按批次自己的单位填的。只有计划单位与批次单位是同一个单位时两种情况才一样, 才能算效率;
     * 否则 (例: 计划 kg、批次 袋) 效率留 null —— 不猜。新建的批次都写了 plannedUnit, 用不到这里。</p>
     */
    @org.hibernate.annotations.Formula("(SELECT pp.planned_unit FROM production_plans pp WHERE pp.id = production_plan_id)")
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String sourcePlanUnit;

    // ==================== D-W-01: 效率按同单位算 ====================

    /**
     * efficiency 列是 numeric(5,2): 能存的绝对值上限 999.99。
     *
     * <p>🔴 2026-11-10 prod 实测: 返工计划 SEC-F006-20261109-4661D1 仓库实收, 实际 3 袋 ÷ 计划 0.3 kg
     * × 100 = 1000.00 ⇒ 更新 production_batches 时 PostgreSQL「numeric field overflow」, 整笔实收 409。
     * 算出来 ≥ 1000 的一律留 null 并记 warn: ⛔ 不截断 / 不封顶成 999.99 (那是假数), ⛔ 不写 0。</p>
     */
    static final BigDecimal EFFICIENCY_COLUMN_LIMIT = new BigDecimal("1000");

    /**
     * 单位感知的调用方 (仓库实收) 已经用单位契约核过「实际产出」与「计划量」是不是同一个单位:
     * true 时 {@link #calculateMetrics()} 用 {@link #efficiencyActualInPlannedUnit} 算效率,
     * 该值为 null = 换算不了, 效率留 null。false (默认) = 没人核过, 走 {@link #plannedUnit} 判跨单位。
     *
     * <p>瞬态: 只在本次持久化上下文里有效 (含 save 时 {@code @PreUpdate} 那次重算)。之后别的事务里
     * 再 save, 由持久化的 {@link #plannedUnit} 兜住: 跨单位 ⇒ null (实体自己不换算, 宁空不假)。</p>
     */
    @Transient
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient boolean efficiencyUnitChecked;

    /** 实际产出折成计划单位后的数量; 见 {@link #efficiencyUnitChecked}。 */
    @Transient
    @lombok.Getter(lombok.AccessLevel.NONE)
    @lombok.Setter(lombok.AccessLevel.NONE)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient BigDecimal efficiencyActualInPlannedUnit;

    /**
     * 调用方已用单位契约把实际产出折到了计划单位 (同单位就是原数)。
     *
     * @param actualInPlannedUnit 折到计划单位后的实际产出; {@code null} = 两个单位之间没有可用换算,
     *                            效率如实留 null (⛔ 不裸除)
     */
    public void useActualInPlannedUnitForEfficiency(BigDecimal actualInPlannedUnit) {
        this.efficiencyUnitChecked = true;
        this.efficiencyActualInPlannedUnit = actualInPlannedUnit;
    }

    // ==================== SP-D: WIP 批次判别 ====================

    /**
     * 批次类型判别列 (SP-D Fix 1a).
     *
     * <p>REGULAR (默认) — 常规生产批次, 计入仪表盘统计和批次列表.<br>
     * CLERK_WIP — 文员录入的中间半成品批次 (CLK-W- 前缀, isFinished=false 路径).
     * 这类批次是成本路由的内部工件, 不应出现在面向用户的统计和列表中,
     * 否则会虚增"今日批次""在制批次""总产量"等指标.
     * </p>
     *
     * <p>DB 列 batch_type VARCHAR(20) NOT NULL DEFAULT 'REGULAR' (V20261027_05).</p>
     */
    @Builder.Default
    @Column(name = "batch_type", nullable = false, length = 20)
    private String batchType = "REGULAR";

    /** Archived settlement carrier, retained for batch-detail and reversal audit reads. */
    @Column(name = "settlement_reversal_log_id")
    private Long settlementReversalLogId;

    @Column(name = "replacement_batch_id")
    private Long replacementBatchId;

    @Column(name = "replacement_settlement_number")
    private Integer replacementSettlementNumber;

    // ==================== SP10: 试制批次标记 ====================

    /**
     * 是否为研发试制批次 (SP10).
     * 试制批次用于中报价成本汇算, 不计入常规生产统计.
     */
    @Builder.Default
    @Column(name = "is_trial")
    private Boolean isTrial = false;

    /**
     * 关联的研发试样 ID (SP10).
     * FK → quotation_tasks.sample_id (业务键).
     * 非 null 时此批次属于指定试样的试制链路.
     */
    @Column(name = "trial_sample_id", length = 191)
    private String trialSampleId;

    // ==========================================
    // 注意: createdAt 和 updatedAt 字段已从 BaseEntity 继承
    // 不再需要在此定义，避免字段重复
    // ==========================================

    @PrePersist
    protected void onCreate() {
        super.onCreate();  // 调用 BaseEntity 的时间戳初始化
        if (status == null) {
            status = ProductionBatchStatus.PLANNED;
        }
    }
    @PreUpdate
    protected void onUpdate() {
        super.onUpdate();  // 调用 BaseEntity 的时间戳更新
        if (settlementReversalLogId == null) {
            calculateMetrics();
        }
    }

    /**
     * 计算各项指标
     */
    public void calculateMetrics() {
        // 报工 P0-2: 末道产出单位 (份/盒) ≠ 原计划单位 (kg) → 跨单位.
        // actualQuantity/goodQuantity 是产出单位计数, plannedQuantity 是原单位 →
        // efficiency 跨单位无意义, 置 null 诚实留空 (镜像 yield 层 cumulative=null).
        // D-W-01: 「不知道是不是同一个单位」也当跨单位 —— 效率宁空不假 (见 efficiencyComparable)。
        boolean crossUnit = !efficiencyComparable();

        // 成本不完整: 汇总是「不知道」, 不用已知分项求和伪造 (S3-13: 原料无单价被当 0 汇总成 114.80)
        if (Boolean.TRUE.equals(costIncomplete)) {
            totalCost = null;
            unitCost = null;
        } else if (materialCost != null || laborCost != null || equipmentCost != null || otherCost != null) {
            // 计算总成本
            totalCost = BigDecimal.ZERO;
            if (materialCost != null) totalCost = totalCost.add(materialCost);
            if (laborCost != null) totalCost = totalCost.add(laborCost);
            if (equipmentCost != null) totalCost = totalCost.add(equipmentCost);
            if (otherCost != null) totalCost = totalCost.add(otherCost);
        }

        // 计算单位成本 - 优先使用良品数量，如果没有则使用实际产量
        // D-W-01: 跨单位也照算 —— 金额 ÷ 产出单位数量 = 元/产出单位, 不涉及 plannedQuantity (见 plannedUnit 注释)
        BigDecimal quantityForUnitCost = goodQuantity != null && goodQuantity.compareTo(BigDecimal.ZERO) > 0
                ? goodQuantity : actualQuantity;
        if (totalCost != null && quantityForUnitCost != null && quantityForUnitCost.compareTo(BigDecimal.ZERO) > 0) {
            unitCost = totalCost.divide(quantityForUnitCost, 4, RoundingMode.HALF_UP);
        }

        // 计算良品率 — good/actual 同为产出单位, 跨单位下仍是同单位比值, 正常计算
        if (goodQuantity != null && actualQuantity != null && actualQuantity.compareTo(BigDecimal.ZERO) > 0) {
            yieldRate = goodQuantity.multiply(BigDecimal.valueOf(100))
                    .divide(actualQuantity, 2, RoundingMode.HALF_UP);
        } else {
            // ⛔ 算不出就说不知道, 不保留上一次算出来的值。
            //
            // 🔴 2026-08-28 生产实测: 40 个批次 good_quantity 为 NULL 而 yield_rate 有值,
            //    其中 39 个恰好 100.00。成因是 V20260826_05/_06 把编出来的 good_quantity
            //    (= actual, 声称零不良) 清成了 NULL, 而【派生的百分比列没跟着清】——
            //    上面那个 if 从此永远进不去, 旧值就冻在那里, 而且是永久冻结。
            //    可证伪的两条: 批次 10766 计划80/实际75 ⇒ 按定义 93.75%, 字段写 100.00;
            //                  批次 10786 计划5/实际4  ⇒ 按定义 80.00%,  字段写 100.00。
            //
            // ⚠️ 同一个方法里的邻居 efficiency 在跨单位时就是这么写的(置 null),
            //    ClerkProcessEntryServiceImpl:757 那条写路也是。本处此前是唯一的例外。
            yieldRate = null;
        }

        // 计算效率 — actual(产出单位) / planned(原单位), 跨单位时无意义 → 留空
        // D-W-01: 单位感知的调用方核过单位 ⇒ 用它折好的同单位数量; 换算不了 ⇒ null
        if (efficiencyUnitChecked) {
            efficiency = efficiencyActualInPlannedUnit == null
                    ? null
                    : efficiencyPercent(efficiencyActualInPlannedUnit, plannedQuantity);
        } else if (crossUnit) {
            efficiency = null;
        } else if (actualQuantity != null && plannedQuantity != null && plannedQuantity.compareTo(BigDecimal.ZERO) > 0) {
            efficiency = efficiencyPercent(actualQuantity, plannedQuantity);
        }

        // 计算工作时长
        if (startTime != null && endTime != null) {
            workDurationMinutes = (int) java.time.Duration.between(startTime, endTime).toMinutes();
        }
    }

    /**
     * D-W-01: plannedQuantity 与 actualQuantity 是不是按同一个单位计 —— 实体自己能判出来的部分。
     *
     * <ul>
     *   <li>记了 {@link #plannedUnit}: 它与 {@link #unit} 是同一个单位才可比;</li>
     *   <li>没记、也没挂计划: 计划量只能是按批次自己的单位填的, 可比 (旧行为);</li>
     *   <li>没记、挂了计划 (存量行): 计划单位与批次单位是同一个单位才可比 —— 两种来源此时一样;
     *       计划单位读不到或不同 ⇒ 不知道 ⇒ 不可比。</li>
     * </ul>
     * 「同一个单位」按单位契约的归一码判 (千克 ≡ 公斤 ≡ kg), ⛔ 不比原始字符串。
     */
    /**
     * 实际产量能不能和计划量直接比 (同一个单位, 按单位契约归一码判) —— 与效率计算同一份判据。
     * 纪律排查 A8 批次完工超产判断用它, ⛔ 不在服务里另写一份字符串比较 (独立审查 #1596)。
     */
    public boolean quantityComparableWithPlan() {
        return efficiencyComparable();
    }

    private boolean efficiencyComparable() {
        if (plannedUnit != null) {
            return sameUnitCode(plannedUnit, unit);
        }
        if (productionPlanId == null) {
            return true;
        }
        return sameUnitCode(sourcePlanUnit, unit);
    }

    /**
     * 两个写法是不是同一个单位 —— 实体这边<b>不比服务侧宽</b> (服务侧 = 单位契约 storageUnit 相同或
     * areEquivalent, 会看工厂单位目录)。实体拿不到工厂目录, 所以只认两种「服务侧一定也认」的情况:
     * <ol>
     *   <li>去空白后字面相同 (服务侧 storageUnit 相同, 必认);</li>
     *   <li>两个都是系统内置单位、内置码相同, 且不是 只/个 (Steve 2026-08-03: 只/个/件 是三个单位,
     *       crossLanguageCode 保留它们各自的字面): 千克 ≡ 公斤 ≡ kg。</li>
     * </ol>
     * 不在内置单位表里的自由文本只认字面相同, ⛔ 不做大小写折叠 —— 服务侧 storageUnit 也原样保留。
     * 服务侧比这里宽的地方 (只/个 折成 pcs、工厂目录别名) 只会让实体判「不可比」⇒ 效率留 null, 不会多算出数。
     * 已知缺口: 工厂目录若把某个内置别名改成冲突 / 另一单位, 这里仍按内置码认 (实体看不到目录)。
     */
    public static boolean sameUnitCode(String left, String right) {
        if (left == null || right == null || left.isBlank() || right.isBlank()) {
            return false;
        }
        String leftTrimmed = left.trim();
        String rightTrimmed = right.trim();
        if (leftTrimmed.equals(rightTrimmed)) {
            return true;
        }
        java.util.Optional<com.cretas.aims.service.unit.CanonicalUnit> leftBuiltIn =
                com.cretas.aims.service.unit.impl.UnitContractServiceImpl.describeBuiltIn(leftTrimmed);
        java.util.Optional<com.cretas.aims.service.unit.CanonicalUnit> rightBuiltIn =
                com.cretas.aims.service.unit.impl.UnitContractServiceImpl.describeBuiltIn(rightTrimmed);
        if (leftBuiltIn.isEmpty() || rightBuiltIn.isEmpty()) {
            return false;
        }
        String leftCode = com.cretas.aims.service.unit.impl.UnitContractServiceImpl.crossLanguageCode(leftTrimmed);
        String rightCode = com.cretas.aims.service.unit.impl.UnitContractServiceImpl.crossLanguageCode(rightTrimmed);
        return leftCode != null && leftCode.equals(rightCode)
                && leftBuiltIn.get().code().equals(rightBuiltIn.get().code());
    }

    /**
     * actual / planned × 100, 保留两位。计划量缺失或 ≤ 0 ⇒ null。
     *
     * <p>结果的绝对值 ≥ {@link #EFFICIENCY_COLUMN_LIMIT} 存不进 numeric(5,2) ⇒ null + warn:
     * 这种数在本仓几乎总是两个单位被直接相除 (袋 ÷ kg), 写进去要么让整笔写入失败, 要么是假数。</p>
     */
    private BigDecimal efficiencyPercent(BigDecimal actual, BigDecimal planned) {
        if (actual == null || planned == null || planned.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        BigDecimal percent = actual.multiply(BigDecimal.valueOf(100))
                .divide(planned, 2, RoundingMode.HALF_UP);
        if (percent.abs().compareTo(EFFICIENCY_COLUMN_LIMIT) >= 0) {
            EFFICIENCY_LOG.warn("生产批次效率 {}% 超出 efficiency numeric(5,2) 可存范围, 留空不写: "
                            + "batchId={}, batchNumber={}, actual={}, planned={}, unit={}, plannedUnit={}",
                    percent.toPlainString(), id, batchNumber, actual.toPlainString(), planned.toPlainString(),
                    unit, plannedUnit);
            return null;
        }
        return percent;
    }

    private static final org.slf4j.Logger EFFICIENCY_LOG = org.slf4j.LoggerFactory.getLogger(ProductionBatch.class);

    // ==================== 前端字段别名 ====================

    /**
     * productType 别名（兼容前端）
     * 前端使用 productType，后端使用 productName
     */
    @JsonProperty("productType")
    public String getProductType() {
        return productName;
    }

    /**
     * targetQuantity 别名（兼容前端）
     * 前端使用 targetQuantity，后端使用 plannedQuantity
     */
    @JsonProperty("targetQuantity")
    public BigDecimal getTargetQuantity() {
        return plannedQuantity;
    }

    /**
     * startDate 别名（兼容前端）
     * 前端使用 startDate (ISO日期字符串)，后端使用 startTime (LocalDateTime)
     */
    @JsonProperty("startDate")
    public LocalDate getStartDate() {
        return startTime != null ? startTime.toLocalDate() : null;
    }

    /**
     * endDate 别名（兼容前端）
     * 前端使用 endDate (ISO日期字符串)，后端使用 endTime (LocalDateTime)
     */
    @JsonProperty("endDate")
    public LocalDate getEndDate() {
        return endTime != null ? endTime.toLocalDate() : null;
    }

    /**
     * supervisor 别名（兼容前端）
     * 前端期望 { id: number, fullName: string } 对象
     * 后端只有 supervisorId 和 supervisorName
     */
    @JsonProperty("supervisor")
    public Map<String, Object> getSupervisor() {
        if (supervisorId == null && supervisorName == null) {
            return null;
        }
        // 使用 HashMap 替代 Map.of()，避免不可变 Map 序列化问题
        Map<String, Object> map = new java.util.HashMap<>();
        map.put("id", supervisorId != null ? supervisorId : 0);
        map.put("fullName", supervisorName != null ? supervisorName : "");
        return map;
    }

    /**
     * Sprint 10 AI invocation source tag — set when Workdesk AI 1-click create production batch.
     * Schema: {source: "sprint-10-loop-5", testRun: bool, createdAt: iso}.
     * NULL = manual UI create.
     */
    @Type(JsonBinaryType.class)
    @Column(name = "ai_invocation_metadata", columnDefinition = "jsonb")
    private Map<String, Object> aiInvocationMetadata;

    // ==================== BUG-2 修复: 批次来源类型 (计算字段, 非持久化) ====================

    /**
     * 批次来源类型 (非持久化 @Transient, 从关联 ProductionPlan.planSourceType 派生)。
     *
     * <p>在 ProcessingServiceImpl.getBatchById() 中按需填充。
     * "SECONDARY" 表示半成品/二次加工; "NORMAL" 表示正常生产计划。
     * null 表示无关联计划或计划已删除。</p>
     */
    @Transient
    private String batchSourceType;

    @Transient
    private String sourcePlanId;

    @Transient
    private String sourcePlanNumber;

    @Transient
    private Integer sourceProcessOrder;

    @Transient
    private String sourceProcessCode;

    /**
     * 来源工序的<b>真实名称</b>（如「焯水」「修油/分切」）。
     *
     * <p>⛔ 不要拿 {@link #sourceProcessCode} 当名字显示给用户 —— 它是
     * {@code ProcessSheetRow.processCode}，一个**内部 archetype 码**（xiuyou / chaoshui /
     * shuzhi / qidiao …），只用来决定录入表格显示哪几列。而且它是<b>多对一</b>的：
     * 前端 {@code ProcessSheet.vue} 把匹配不上关键词的工序一律归到 {@code 'chaoshui'}，
     * 所以界面上的 {@code chaoshui} 多数时候<b>根本不是「焯水」</b>，只是「没归到别的类」。
     * 映射单向（工序名 → archetype），反查不出来，所以只能按 processOrder 去查真名。
     *
     * <p>解析不出时保持 null，调用方只显示「第N道」——不编造名字。
     */
    @Transient
    private String sourceProcessName;
}
