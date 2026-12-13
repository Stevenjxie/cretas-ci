package com.cretas.aims.entity;

import com.cretas.aims.entity.enums.TaxRate;
import com.cretas.aims.security.PriceSensitive;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.*;
import jakarta.persistence.*;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.hibernate.annotations.Where;
/**
 * 产品类型实体类
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(exclude = {"factory", "createdBy", "conversions", "productionPlans", "notes"})
@AllArgsConstructor
@NoArgsConstructor
// Raw template/SKU responses have no per-actor projection. Only expose notes via the checked DTO.
@JsonIgnoreProperties({"hibernateLazyInitializer", "handler", "notes"})
@Entity
@Table(name = "product_types",
       uniqueConstraints = {
           // 显式命名: GlobalExceptionHandler 按约束名识别 SKU 编码冲突 (#1873); 不命名时 Hibernate 生成随机名
           @UniqueConstraint(name = "uk_product_types_factory_code", columnNames = {"factory_id", "code"})
       },
       indexes = {
           @Index(name = "idx_product_factory", columnList = "factory_id"),
           @Index(name = "idx_product_is_active", columnList = "is_active"),
           @Index(name = "idx_product_template", columnList = "template_id"),
           @Index(name = "idx_product_customer", columnList = "customer_id")
       }
)
@Where(clause = "deleted_at IS NULL")
public class ProductType extends BaseEntity {
    @Id
    @Column(name = "id", length = 100)
    private String id;

    @PrePersist
    void assignUUID() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
    }
    @Column(name = "factory_id", nullable = false)
    private String factoryId;
    @Column(name = "code", nullable = false, length = 50)
    private String code;
    @Column(name = "name", nullable = false)
    private String name;
    @Column(name = "category", length = 50)
    private String category;
    @Column(name = "unit", nullable = false, length = 20)
    private String unit;
    @PriceSensitive
    @Column(name = "unit_price", precision = 10, scale = 2)
    private BigDecimal unitPrice;
    @Column(name = "production_time_minutes")
    private Integer productionTimeMinutes;
    @Column(name = "shelf_life_days")
    private Integer shelfLifeDays;

    /**
     * 单锅产能 (六扇门 配料单 — 配料员按锅配料). 1 锅可产出本产品的数量, 与 plannedQuantity 同单位。
     * 配料单据此算: 锅数 = ceil(计划产量 / 单锅产能); 每锅料量 = 物料总需求 / 锅数。null = 未配置 (配料单显提示)。
     */
    @Column(name = "single_pot_capacity", precision = 14, scale = 3)
    private java.math.BigDecimal singlePotCapacity;

    /**
     * APS v2 人工日产能 (Steve 2026-10-28): 一天能做多少, 单位见 {@link #dailyCapacityUnit}
     * (与该产品计划的计划单位一致, 如 袋 / kg)。联产计划存在原料归属锚点这一行上 (这个计划一天能处理多少)。
     * null = 没填 —— 排程回落经验日产能, 两样都没有时排程页当场让人填。⛔ 不给默认值。
     * 只经 {@code ProductDailyCapacityService} 写入 (数值与单位成对, 数值 &gt; 0, 库里有 CHECK 钉住)。
     */
    @Column(name = "daily_capacity", precision = 12, scale = 2)
    private java.math.BigDecimal dailyCapacity;

    @Column(name = "daily_capacity_unit", length = 32)
    private String dailyCapacityUnit;

    @Column(name = "daily_capacity_updated_at")
    private java.time.LocalDateTime dailyCapacityUpdatedAt;

    @Column(name = "daily_capacity_updated_by")
    private Long dailyCapacityUpdatedBy;

    // ==================== Sprint 2 S2-1: Form Template Association ====================

    /**
     * Associated form template ID for this product type
     * Allows different product types to have specialized input forms
     */
    @Column(name = "form_template_id", length = 100)
    private String formTemplateId;

    // ==================== Sprint 2 S2-5: SOP Configuration Association ====================

    /**
     * Default SOP configuration ID for this product type
     * Links to SopConfig entity for standardized operating procedures
     */
    @Column(name = "default_sop_config_id", length = 50)
    private String defaultSopConfigId;

    // ==================== Phase 5: SKU Configuration Fields ====================

    /**
     * Standard work hours to produce one unit
     * Used by scheduling system for capacity planning
     */
    @Column(name = "work_hours", precision = 10, scale = 2)
    private BigDecimal workHours;

    /**
     * Processing steps as JSON array
     * Format: [{"stageType": "SLICING", "orderIndex": 1, "requiredSkillLevel": 3, "estimatedMinutes": 30}, ...]
     */
    @Column(name = "processing_steps", columnDefinition = "jsonb")
    private String processingSteps;

    /**
     * Skill requirements as JSON object
     * Format: {"minLevel": 2, "preferredLevel": 4, "specialSkills": ["knife_handling"]}
     */
    @Column(name = "skill_requirements", columnDefinition = "jsonb")
    private String skillRequirements;

    /**
     * Required equipment IDs as JSON array
     * Format: ["EQ-001", "EQ-002"]
     */
    @Column(name = "equipment_ids", columnDefinition = "jsonb")
    private String equipmentIds;

    /**
     * Associated quality check item IDs as JSON array
     * Format: ["QC-001", "QC-002"]
     */
    @Column(name = "quality_check_ids", columnDefinition = "jsonb")
    private String qualityCheckIds;

    /**
     * Production complexity score (1-5)
     * Used by LinUCB feature extraction for worker recommendation
     */
    @Column(name = "complexity_score")
    private Integer complexityScore;

    // ==================== End Phase 5 Fields ====================

    // ==================== Custom Form Schema Configuration ====================

    /**
     * Custom schema overrides for various entity types associated with this product type.
     * Allows each product type to define specialized input forms for different data entities.
     *
     * JSON Format:
     * {
     *   "MATERIAL_BATCH": {
     *     "additionalFields": [...],
     *     "requiredFields": [...],
     *     "fieldValidations": {...}
     *   },
     *   "QUALITY_CHECK": {
     *     "additionalFields": [...],
     *     "checkItems": [...]
     *   },
     *   "PRODUCTION_RECORD": {...}
     * }
     */
    @Column(name = "custom_schema_overrides", columnDefinition = "TEXT")
    private String customSchemaOverrides;

    // ==================== End Custom Form Schema Configuration ====================

    @Column(name = "package_spec", length = 100)
    private String packageSpec;

    // ==================== 产品信息管理增强字段 ====================

    /**
     * 产品大类: FINISHED_PRODUCT, RAW_MATERIAL, PACKAGING, SEASONING, CUSTOMER_MATERIAL
     */
    @Column(name = "product_category", length = 50)
    private String productCategory;

    /**
     * 规格（如 310g*42袋/箱）
     */
    @Column(name = "specification", length = 200)
    private String specification;

    /**
     * 关联客户
     */
    @Column(name = "related_customer", length = 100)
    private String relatedCustomer;

    /**
     * 产品图片URL
     */
    @Column(name = "image_url", length = 500)
    private String imageUrl;

    /**
     * 温区: 常温, 冷藏, 冷冻
     */
    @Column(name = "temperature_zone", length = 20)
    private String temperatureZone;

    /** 箱规转换系数 (如 10kg/箱 则系数为10) */
    @Column(name = "box_conversion_coefficient", precision = 10, scale = 4)
    private java.math.BigDecimal boxConversionCoefficient;

    /**
     * P0-2 标准克重: 1 份/盒 = X 克 (报工末道"份/盒→kg"折算整批出成率 + 成品入库换算用;
     * null=无标准克重, 跨单位出成率保持诚实 null, 不臆造).
     */
    @Column(name = "grams_per_unit", precision = 10, scale = 2)
    private java.math.BigDecimal gramsPerUnit;

    /**
     * SKU 每个基本销售单位的净含量快照。与 {@link #unit} 的销售/库存单位相互独立：
     * 例如 1 box = 800 g，或 1 bottle = 500 ml。
     * gramsPerUnit 仅作为历史质量桥保留，容量 SKU 不得写入 gramsPerUnit。
     */
    @Column(name = "net_content_quantity", precision = 15, scale = 6)
    private java.math.BigDecimal netContentQuantity;

    @Column(name = "net_content_unit", length = 20)
    private String netContentUnit;

    /** 在产半成品折成品下游出率系数 (备货看板 WIP 估算; null = 按 1.0). */
    @Column(name = "wip_to_fg_yield", precision = 5, scale = 4)
    private java.math.BigDecimal wipToFgYield;

    /**
     * SP9-M1: 研发预估人工成本(元/kg成品).
     * <p>null = 未填写; 前端必须显示"-"而非"0"; 不可将 null 解释为成本为零.</p>
     * <p>精度 NUMERIC(12,4) 与 CostRollupUtil 一致.</p>
     */
    @PriceSensitive
    @Column(name = "quoted_labor_cost_per_kg", precision = 12, scale = 4)
    private java.math.BigDecimal quotedLaborCostPerKg;

    /** 库存预警值 */
    @Column(name = "inventory_warning_threshold", precision = 15, scale = 2)
    private java.math.BigDecimal inventoryWarningThreshold;

    /** 起订量 (MOQ) */
    @Column(name = "minimum_order_quantity", precision = 15, scale = 2)
    private java.math.BigDecimal minimumOrderQuantity;

    /** 品牌 */
    @Column(name = "brand", length = 100)
    private String brand;

    /** 结算方式 (月结/现结/预付等) */
    @Column(name = "settlement_method", length = 50)
    private String settlementMethod;

    /** 含税单价 */
    @PriceSensitive
    @Column(name = "tax_included_unit_price", precision = 15, scale = 4)
    private java.math.BigDecimal taxIncludedUnitPrice;

    /**
     * SP4-A8: 出货税率枚举 (9%农产品 / 13%一般货物).
     * <p>设置后, 含税单价 → 未税单价自动换算并更新 {@link #unitPrice}.</p>
     * <p>null = 未配置税率 (不换算).</p>
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "tax_rate", length = 10)
    private TaxRate taxRate;

    // ==================== End 产品信息管理增强字段 ====================

    // ==================== SKU 组装模型 ====================

    /**
     * 模板ID：null=此记录是产品模板, 有值=此记录是SKU(指向模板ProductType.id)
     */
    @Column(name = "template_id", length = 100)
    private String templateId;

    /**
     * 客户ID：关联 Customer 实体 (六扇门要求每个SKU必须绑定客户)
     * 画布引擎可配置此字段是否必填
     */
    @Column(name = "customer_id", length = 191)
    private String customerId;

    /**
     * 配方版本标识：默认 "default"，用于同产品+同客户的不同配方变体
     */
    @Column(name = "recipe_version", length = 50)
    private String recipeVersion;

    // ==================== T123: 规格两级单位 + 名称分离 ====================

    /**
     * 一级单位 (如: 筐, 箱, 件, 袋, 桶, 盒).
     * 与 boxConversionCoefficient 联用: 1 level1Unit = boxConversionCoefficient 个 unit(二级单位).
     * 客户原话: "一级单位和二级单位的转换系数", "箱数嘛根据转换系数自动转好来"
     */
    @Column(name = "level1_unit", length = 20)
    private String level1Unit;

    /**
     * 产品基础名 (名称分离).
     * 如 "好食光卤猪蹄" — 不含规格/客户后缀.
     * RN 展示优先使用此字段, 无则 fallback 到 name.
     */
    @Column(name = "base_product_name", length = 200)
    private String baseProductName;

    // ==================== End T123 ====================

    // ==================== End SKU 组装模型 ====================

    // ==================== SP5 毛利红线字段 ====================

    /**
     * SP5 gap-fill (SP3 未落): 标准单位成本 (price-sensitive).
     * 用于毛利红线检查: minPrice = standardCost / (1 - targetGrossMargin).
     * null = 未配置成本 (毛利检查跳过).
     */
    @PriceSensitive
    @Column(name = "standard_cost", precision = 12, scale = 4)
    private java.math.BigDecimal standardCost;

    /**
     * SP5: 产品级目标毛利率 override (0-1, e.g. 0.30 = 30%).
     * null = 回退到工厂级 FactoryGrossMarginConfig 全局配置.
     */
    @Column(name = "target_gross_margin", precision = 6, scale = 4)
    private java.math.BigDecimal targetGrossMargin;

    // ==================== End SP5 毛利红线字段 ====================

    // ==================== 回料纯度 (哪些回料能投进这个产品) ====================

    /**
     * 回料纯度等级 —— <b>数越小辅料越少越"干净"</b> (美式汉堡饼=1 / 小吃吧汉堡饼=2 / 熟肉饼=3)。
     *
     * <p>回料可投入的判据是「回料的辅料集合 ⊆ 目标产品的辅料集合」, 在这条产线上这个包含关系
     * 是一个<b>全序</b>, 所以落成一个整数: 可投入 ⟺ {@code 来源.level <= 目标.level}。
     * 判定见 {@link com.cretas.aims.service.wip.ReworkPurityGuard}。
     *
     * <p>🔴 <b>null = 未配置, 不参与这道闸</b> (放行并在返回项上带标记), 不是「等级为 0」。
     * 存量所有产品都是 null —— 这道闸只在租户显式配了等级之后才对那两个产品生效。
     */
    @Column(name = "rework_purity_level")
    private Integer reworkPurityLevel;

    /**
     * 这个产品收不收回料。{@code false} (汉堡排) = <b>任何</b>来源的回料都不可投入,
     * 与来源是谁、来源配没配等级<b>无关</b>。DB 侧 {@code NOT NULL DEFAULT TRUE} = 维持现状
     * (见 {@code V20261101_05__product_types_rework_purity.sql})。
     *
     * <p>🔴 2026-09-02 prod hotfix: 字段初始值必须与 DB 默认值同步 —— Hibernate 插入时
     * 会把这一列显式列进 INSERT, 值为 {@code null} 时 DB 侧的 {@code DEFAULT TRUE} 不会生效
     * (只有列<b>完全不出现</b>在 INSERT 里才会用列默认值), 直接撞 NOT NULL 违例。
     */
    @Column(name = "accepts_rework")
    private Boolean acceptsRework = Boolean.TRUE;

    /**
     * 回料比例上限 (%): 一道工序回料投入 / 主料投入 的上限。null = 没设, 不拦。
     * 超限必须填原因才能正式提交 (见 ReworkRatioCheck)。
     */
    @Column(name = "max_rework_ratio_percent", precision = 6, scale = 2)
    private java.math.BigDecimal maxReworkRatioPercent;

    // ==================== End 回料纯度 ====================

    /**
     * 质检放行 (缺口 11, owner 2026-10-25): 本产品/半成品的产出是否「需检」。
     *
     * <p>{@code true} ⇒ 生产产出默认<b>待检</b>: 半成品待检时下道不能领用, 成品待检时不能分配/发货,
     * 放行时记录结论、放行人、放行时间 (见 {@code QcReleaseService})。
     * DB 侧 {@code NOT NULL DEFAULT FALSE} (V20261103_88) = 存量全部不受影响。
     *
     * <p>⚠️ 初始值必须与 DB 默认值同步为 FALSE —— 见上面 {@link #acceptsRework} 那次 prod hotfix:
     * Hibernate 会把 null 显式写进 INSERT, DB 默认值不生效, 直接撞 NOT NULL。
     */
    // 数据库层默认值与 V20261103_88 一致 (BOOLEAN NOT NULL DEFAULT FALSE): 由 Entity 生成表结构的测试库、
    // 以及任何不经过 JPA 的 INSERT (JDBC / SQL 夹具) 不写这一列时落 FALSE, 不撞 NOT NULL。
    @Column(name = "inspection_required", nullable = false, columnDefinition = "BOOLEAN DEFAULT FALSE")
    private Boolean inspectionRequired = Boolean.FALSE;

    @Column(name = "is_active", nullable = false)
    private Boolean isActive = true;
    @Column(name = "notes", columnDefinition = "TEXT")
    private String notes;
    @Column(name = "created_by")
    private Long createdBy;
    // 关联关系 (使用 @JsonIgnore 防止循环引用)
    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "factory_id", referencedColumnName = "id", insertable = false, updatable = false)
    private Factory factory;

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "created_by", referencedColumnName = "id", insertable = false, updatable = false)
    private User createdByUser;

    @JsonIgnore
    @OneToMany(mappedBy = "productType", cascade = CascadeType.ALL, fetch = FetchType.LAZY)
    private List<MaterialProductConversion> conversions = new ArrayList<>();

    @JsonIgnore
    @OneToMany(mappedBy = "productType", cascade = CascadeType.ALL, fetch = FetchType.LAZY)
    private List<ProductionPlan> productionPlans = new ArrayList<>();

    // Typed audit namespace for explicit platform assembly writes.
    @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
    @jakarta.persistence.Column(name = "actor_type", length = 32)
    private com.cretas.aims.security.AuthenticatedActorType actorType;

    @jakarta.persistence.Column(name = "actor_id")
    private Long actorId;

    public void setActor(com.cretas.aims.security.ActorRef actor) {
        java.util.Objects.requireNonNull(actor, "Actor identity is required");
        this.actorType = actor.type();
        this.actorId = actor.id();
        this.createdBy = actor.factoryUserId();
    }
}
