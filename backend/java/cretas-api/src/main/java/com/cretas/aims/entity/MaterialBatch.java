package com.cretas.aims.entity;

import com.cretas.aims.entity.enums.InventoryOwnership;
import com.cretas.aims.entity.enums.MaterialBatchStatus;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.security.PriceSensitive;
import io.hypersistence.utils.hibernate.type.json.JsonBinaryType;
import lombok.*;
import org.hibernate.annotations.Formula;
import org.hibernate.annotations.Type;
import org.hibernate.annotations.SQLDelete;
import org.hibernate.annotations.Where;
import jakarta.persistence.*;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
/**
 * 原材料批次实体类
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Data
@EqualsAndHashCode(callSuper = true)
@ToString(exclude = {"factory", "materialType", "productType", "supplier", "createdBy", "consumptions", "adjustments", "planBatchUsages"})
@AllArgsConstructor
@NoArgsConstructor
@Entity
@Table(name = "material_batches",
       indexes = {
           @Index(name = "idx_batch_factory", columnList = "factory_id"),
           @Index(name = "idx_batch_status", columnList = "status"),
           @Index(name = "idx_batch_expire", columnList = "expire_date"),
           @Index(name = "idx_batch_material", columnList = "material_type_id"),
           @Index(name = "idx_batch_product", columnList = "product_type_id"),
           @Index(name = "idx_material_batch_warehouse", columnList = "factory_id, warehouse_id")
       }
)
@SQLDelete(sql = "UPDATE material_batches SET deleted_at = NOW() WHERE id = ? AND version = ?")
@Where(clause = "deleted_at IS NULL")
public class MaterialBatch extends BaseEntity {
    @Id
    @Column(name = "id", nullable = false, length = 191)
    private String id;
    @Column(name = "factory_id", nullable = false)
    private String factoryId;
    @Column(name = "batch_number", nullable = false, unique = true, length = 64)
    private String batchNumber;
    @Column(name = "material_type_id")
    private String materialTypeId;  // 修改为String类型以匹配MaterialType的UUID

    /**
     * 半成品/成品库存身份。原料批次继续使用 materialTypeId，生产形成的 WIP 使用本字段；
     * 两者不可再把 ProductType ID 塞进 raw_material_types 外键列。
     */
    @Column(name = "product_type_id", length = 191)
    private String productTypeId;
    @Column(name = "supplier_id")
    private String supplierId;  // 修改为String类型以匹配Supplier的UUID
    @Column(name = "inbound_date", nullable = false)
    private LocalDate receiptDate;  // 映射到inbound_date (入库日期)

    @Column(name = "production_date")
    private LocalDate productionDate;  // 生产日期

    @Column(name = "purchase_date")
    private LocalDate purchaseDate;
    @Column(name = "expire_date")
    private LocalDate expireDate;

    /**
     * D1 双仓流转 (2026-05-10 spec, PR #309 A1=A).
     * FK to factory_warehouses.id. 默认 WH-LOG (物流仓) — 原料默认在物流仓持久库存,
     * 调拨进车间才到 WH-WKS.
     */
    @Column(name = "warehouse_id", nullable = false, length = 64)
    private String warehouseId;

    @Version
    @Column(name = "version", nullable = false)
    private Long version = 0L;

    // Hibernate version generation NPEs when legacy SQL-seeded rows load a null version.
    // DB backfill/default covers persisted rows; this keeps already-loaded entities safe.
    public Long getVersion() {
        return version != null ? version : 0L;
    }

    // ===================================================================
    // 核心字段 - 存储在数据库
    // ===================================================================

    /**
     * Apr 24 2026: @Positive 改为 @PositiveOrZero — adjustBatchQuantity 消耗完批次
     * 时 receiptQuantity 会减到 0 (实现把消耗写回 receiptQuantity 而非 usedQuantity,
     * 见 MaterialBatchServiceImpl.adjustBatchQuantity:515-519), validation 原本严格
     * >0 导致整事务 rollback. 消耗完批次 receiptQuantity=0 + status=USED_UP 是合法态.
     * 创建校验走 DTO 层 (CreateMaterialBatchRequest 仍 @Positive), entity 层放宽为 ≥0.
     */
    @NotNull(message = "入库数量不能为空")
    @PositiveOrZero(message = "入库数量不能为负数")
    @Column(name = "receipt_quantity", nullable = false, precision = 18, scale = 6)
    private BigDecimal receiptQuantity;

    /** Immutable original quantity for new gift receipts; historical rows remain unknown. */
    @Column(name = "original_receipt_quantity", precision = 18, scale = 6, updatable = false)
    private BigDecimal originalReceiptQuantity;

    @NotBlank(message = "数量单位不能为空")
    @Column(name = "quantity_unit", nullable = false, length = 20)
    private String quantityUnit;

    /**
     * T145: 粗略统计用箱数, 与称重 kg 并存。
     * 仅用于展示/粗略统计, 不参与任何库存充足性/可用量/成本/换算计算
     * (kg 库存校验由 receiptQuantity + quantity_unit=kg 负责, 见 validateMaterialStockSufficient)。
     * 可空 — 未填写时为 null, 不从 kg 推导。
     */
    @PositiveOrZero(message = "箱数不能为负数")
    @Column(name = "box_count")
    private Integer boxCount;

    @PositiveOrZero(message = "每单位重量不能为负数")
    @Column(name = "weight_per_unit", precision = 10, scale = 3)
    private BigDecimal weightPerUnit;

    @PositiveOrZero(message = "已用数量不能为负数")
    @Column(name = "used_quantity", nullable = false, precision = 18, scale = 6)
    private BigDecimal usedQuantity = BigDecimal.ZERO;

    @PositiveOrZero(message = "预留数量不能为负数")
    @Column(name = "reserved_quantity", nullable = false, precision = 18, scale = 6)
    private BigDecimal reservedQuantity = BigDecimal.ZERO;

    @PriceSensitive(permission = PriceSensitive.PURCHASE_OR_FINANCE)
    @Column(name = "unit_price", precision = 10, scale = 2)
    private BigDecimal unitPrice;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private MaterialBatchStatus status = MaterialBatchStatus.AVAILABLE;

    /**
     * 扣留 (冻结 / CCP 偏离扣留 / 冷链转待检 / 仓库页改成质检中) 之前的状态; 解除扣留 (放行) 时据此还原
     * (#1590 遗留 M5)。只经 {@link com.cretas.aims.service.quality.release.MaterialBatchHoldService} 写。
     *
     * <p>不变式: 只有状态是质检中 (INSPECTING) 时才可能非空 —— {@link #setStatus} 改成任何别的状态都会清掉它,
     * 所以判不合格 / 报废 / 放行之后不会留下一个过期的「原状态」。为空的质检中 = 收货 / 产出后的首检 (不是扣留)。
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "hold_prior_status", length = 32)
    private MaterialBatchStatus holdPriorStatus;

    private static final String BEFORE_DEPLETED = "statusBeforeDepleted";

    /** 预留或预留转消耗才记录冻品状态。已耗尽的预留转消耗时保留原标记。 */
    public void applyReservationStatus(MaterialBatchStatus next) {
        if (status == MaterialBatchStatus.FROZEN && next == MaterialBatchStatus.DEPLETED) {
            customFields = customFields == null ? new HashMap<>() : new HashMap<>(customFields);
            customFields.put(BEFORE_DEPLETED, MaterialBatchStatus.FROZEN.name());
        }
        setStatus(next);
    }

    /** 释放预留或退料后沿用质检结论。预览和写入共用，读取不消耗标记。 */
    public MaterialBatchStatus statusAfterRelease(MaterialBatchStatus qcStatus) {
        return qcStatus == MaterialBatchStatus.AVAILABLE && status == MaterialBatchStatus.DEPLETED
                && customFields != null && MaterialBatchStatus.FROZEN.name().equals(customFields.get(BEFORE_DEPLETED))
                ? MaterialBatchStatus.FROZEN : qcStatus;
    }

    /** 离开耗尽或质检中时清除对应的原状态。 */
    public void setStatus(MaterialBatchStatus status) {
        if (status != MaterialBatchStatus.DEPLETED && customFields != null && customFields.containsKey(BEFORE_DEPLETED)) {
            customFields = new HashMap<>(customFields);
            customFields.remove(BEFORE_DEPLETED);
        }
        this.status = status;
        if (status != MaterialBatchStatus.INSPECTING) {
            this.holdPriorStatus = null;
        }
    }

    @Column(name = "storage_location", length = 100)
    private String storageLocation;
    @Column(name = "quality_certificate", length = 100)
    private String qualityCertificate;
    @Column(name = "notes", columnDefinition = "TEXT")
    private String notes;

    /** 迁移 P5 (R35): 建批次时到期日已早于今天、仍确认要建的原因; null = 建时没过期。 */
    @Column(name = "expired_on_create_reason", length = 200)
    private String expiredOnCreateReason;

    /**
     * SP4-A4: 生产厂家编号 (factory_number) — 用于一物一码标签.
     * Nullable; 六扇门仓管入库时填写供应商厂家批号.
     */
    @Column(name = "factory_number", length = 100)
    private String factoryNumber;

    /**
     * SP4-A4: 产地 (origin_place) — 用于一物一码标签.
     * Nullable; 例如"山东省青岛市". 最长 200 字符.
     */
    @Column(name = "origin_place", length = 200)
    private String originPlace;

    /**
     * 来源个体档案 ID ({@code source_individuals.id}) —— 加法式, 可空。
     *
     * <p>只有<b>按个体投产</b>的批次才挂它(屠宰分割: 一头牛 → 若干原料批次)。
     * 绝大多数批次(面粉/包材/调料)根本没有「源头个体」这个概念, 所以这一列
     * ⛔ 不加 NOT NULL、⛔ 不加 DEFAULT —— 给「不适用」一个默认值就是把它翻译成
     * 一个看起来正常的值。
     *
     * <p>⚠️ 存的是 {@code id} 而不是 {@code individualCode}: 编号是人看的、可以改,
     * id 是引用用的。V20261101_42 建列时也没加 FK, 与本表既有的
     * {@code supplier_id} / {@code material_type_id} 口径一致。
     *
     * @since 2026-09-14 (V20261101_42__source_individual.sql)
     */
    @Column(name = "source_individual_id", length = 191)
    private String sourceIndividualId;

    /**
     * 合同号 —— 从收货行带入 (V20261029_61)。
     *
     * <p>客户按合同号追溯来料是常态; 同一张采购单的不同来料批可以是不同合同号,
     * 所以记在批次上而不是订单上。</p>
     */
    @Column(name = "contract_number", length = 100)
    private String contractNumber;

    /**
     * 供应商/客户给的批次号 —— 从收货行带入。
     *
     * <p>⚠️ 与 {@link #batchNumber} 是两件事: 那个是<b>系统生成</b>的库存批次号
     * (MT-20260806-9583), 这个是外部标识 (20251029)。占用会让两个语义打架。</p>
     */
    @Column(name = "supplier_batch_number", length = 100)
    private String supplierBatchNumber;

    /** 发起单类型 (P0-17): PURCHASE_RECEIVE / MATERIAL_REQUISITION_RETURN / SALES_RETURN / MANUAL_ADJUST / BYPRODUCT */
    @Column(name = "source_doc_type", length = 32)
    private String sourceDocType;

    /**
     * 副产来源报工 ID; <b>非 null 即表示这是一条副产批次</b>。
     *
     * <p>副产走这张表与 WIP 半成品同一条路 —— prod 实测 {@code source_doc_type='PRODUCTION_BATCH'}
     * 的 255 条里 249 条 {@code material_type_id} 指向原料字典。副产与 WIP 是同类东西
     * (产出物 + 可再投入)，另起炉灶会变成第二套「产出物字典」。</p>
     */
    @Column(name = "byproduct_source_report_id")
    private Long byproductSourceReportId;

    /**
     * 副产单价(元/单位)，<b>盘点时</b>确认。
     *
     * <p>🔴 null = 未确认，不参与抵扣、展示为「未抵扣」。<b>不要在报工时写这个字段</b> ——
     * 那时候没人知道这批副产值多少，写任何值都是臆造。确认为 0 是另一回事，那是真实的确认结果。</p>
     */
    @PriceSensitive
    @Column(name = "byproduct_unit_price", precision = 15, scale = 4)
    private java.math.BigDecimal byproductUnitPrice;

    /**
     * 副产单价确认时间。与单价<b>一起</b>判定是否已确认 ——
     * 有价无时间 = BOM 带过来的参考价，还没人拍板，不算确认。
     *
     * <p>@PriceSensitive: 与单价一起隐去 —— 单独暴露"何时确认过价"仍然是
     * 价格协商链的一部分，客户原话不让仓管员参与"价格类"的任何信息。</p>
     */
    @PriceSensitive
    @Column(name = "byproduct_price_confirmed_at")
    private java.time.LocalDateTime byproductPriceConfirmedAt;

    /**
     * 确认副产单价的用户 ID。
     *
     * <p>@PriceSensitive: 同上 —— 谁拍的板也是价格决策链信息，与单价一并隐去。</p>
     */
    @PriceSensitive
    @Column(name = "byproduct_price_confirmed_by")
    private Long byproductPriceConfirmedBy;

    /** 发起单ID (P0-17) */
    @Column(name = "source_doc_id", length = 64)
    private String sourceDocId;

    /**
     * 收货单号 (2026-09-01, owner 原话「一次一个单入库…应该放在一个组里边」)。
     *
     * <p>只在 {@code sourceDocType='PURCHASE_RECEIVE'} 时非空 —— {@link #sourceDocId} 本身是
     * {@code purchase_receive_records.id}(UUID), 直接露给用户不可读。「已入库批次」按收货单分组
     * 展示时用这个字段做表头, 与 {@link com.cretas.aims.entity.inventory.PurchaseReceiveRecord}
     * 的 {@code purchaseOrderNumber}/{@code supplierName} 同一个只读关联子查询惯用法 ——
     * 不新增列、不迁移，只在读时把已经存在的关联解成人能读的单号。</p>
     *
     * <p>其它 {@code sourceDocType}(TRANSFER_IN / OPENING / CUSTOMER_MATERIAL_RECEIPT / …)
     * 的子查询天然查不到匹配的 {@code purchase_receive_records} 行, 恒为 null ——
     * 前端据此走「无关联单据」/按单据类型的 fallback 展示, 见
     * {@code web-admin/src/views/warehouse/materials/list.vue} 的 groupedByDocument。</p>
     */
    @Formula("(SELECT prr.receive_number FROM purchase_receive_records prr "
            + "WHERE prr.id = source_doc_id AND source_doc_type = 'PURCHASE_RECEIVE')")
    private String sourceDocNumber;

    /** Idempotency identity of one inbound event; multiple partial receipts use distinct keys. */
    @Column(name = "source_event_key", length = 64)
    private String sourceEventKey;

    /**
     * Legal ownership snapshot for this inventory batch.
     *
     * <p>New batches are company-owned unless an authoritative upstream
     * document explicitly supplies customer ownership. Persisted legacy rows
     * remain nullable and are not inferred.</p>
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "ownership", length = 32)
    private InventoryOwnership ownership = InventoryOwnership.COMPANY_OWNED;

    /** Customer that legally owns the batch when {@link #ownership} is customer-owned. */
    @Column(name = "owner_customer_id", length = 191)
    private String ownerCustomerId;

    /** Sales-order lineage snapshot; opaque across factories, so intentionally no FK. */
    @Column(name = "source_sales_order_id", length = 191)
    private String sourceSalesOrderId;

    /** Sales-order-line lineage snapshot; opaque across factories, so intentionally no FK. */
    @Column(name = "source_sales_order_item_id", length = 191)
    private String sourceSalesOrderItemId;

    @Column(name = "created_by", nullable = false)
    private Long createdBy;
    @Column(name = "last_used_at")
    private LocalDateTime lastUsedAt;
    // 关联关系
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "factory_id", referencedColumnName = "id", insertable = false, updatable = false)
    @org.hibernate.annotations.BatchSize(size = 10)
    private Factory factory;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "material_type_id", referencedColumnName = "id", insertable = false, updatable = false)
    @org.hibernate.annotations.BatchSize(size = 20)
    private RawMaterialType materialType;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_type_id", referencedColumnName = "id", insertable = false, updatable = false)
    @org.hibernate.annotations.BatchSize(size = 20)
    private ProductType productType;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "supplier_id", referencedColumnName = "id", insertable = false, updatable = false)
    @org.hibernate.annotations.BatchSize(size = 10)
    private Supplier supplier;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "created_by", referencedColumnName = "id", insertable = false, updatable = false)
    private User createdByUser;

    @OneToMany(mappedBy = "batch", cascade = CascadeType.ALL, fetch = FetchType.LAZY)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private List<MaterialConsumption> consumptions = new ArrayList<>();

    @OneToMany(mappedBy = "batch", cascade = CascadeType.ALL, fetch = FetchType.LAZY)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private List<MaterialBatchAdjustment> adjustments = new ArrayList<>();

    @OneToMany(mappedBy = "materialBatch", cascade = CascadeType.ALL, fetch = FetchType.LAZY)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private List<ProductionPlanBatchUsage> planBatchUsages = new ArrayList<>();

    // ===================================================================
    // 计算属性 - 不存储在数据库，动态计算
    // ===================================================================

    /**
     * 获取当前可用数量
     * 计算公式: receiptQuantity - usedQuantity - reservedQuantity
     */
    @Transient
    public BigDecimal getCurrentQuantity() {
        if (receiptQuantity == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal used = usedQuantity != null ? usedQuantity : BigDecimal.ZERO;
        BigDecimal reserved = reservedQuantity != null ? reservedQuantity : BigDecimal.ZERO;
        return receiptQuantity.subtract(used).subtract(reserved);
    }

    /**
     * 🔒 库存完整性不变式守卫 (全局兜底): {@code usedQuantity + reservedQuantity ≤ receiptQuantity}。
     *
     * <p><b>用法</b>: 在<b>任何</b>增加 {@code usedQuantity} 或 {@code reservedQuantity} 的写入点,
     * 在 mutation <b>之后、save 之前</b>调用。违反即 loud-fail (409 {@code BATCH_OVER_CONSUMED}),
     * 回滚事务, 拒绝把批次扣成"负库存"(凭空多消耗)。防呆 Rule 1: 预先拦截而非事后腐蚀。
     *
     * <p><b>为什么用后置校验 (post-mutation) 而非"预检 used+reserved+newQty≤receipt"</b>:
     * 后置校验对已 mutation 的实体断言全局不变式, 天然<b>误伤-proof</b> —— 任何合法态 (含
     * 预留转消耗 {@code reserved−=q; used+=q} 净额不变) 必满足此式; 唯有真超扣才触发。
     * 无需 caller 知道增量, 对 used / reserved 两侧增量统一生效。
     *
     * <p>这是应用层的友好 loud-fail; 数据库层另有 CHECK 约束
     * {@code ck_material_batch_no_overconsume} 作为任何漏接写入点 / 未来回归的最硬兜底
     * (见 Flyway {@code V20261027_42})。两层互补: 应用层给具体批次/数量的防呆文案,
     * DB 层保证物理不可能落库超扣。
     */
    public void assertConsumptionInvariant() {
        BigDecimal receipt = receiptQuantity != null ? receiptQuantity : BigDecimal.ZERO;
        BigDecimal used = usedQuantity != null ? usedQuantity : BigDecimal.ZERO;
        BigDecimal reserved = reservedQuantity != null ? reservedQuantity : BigDecimal.ZERO;
        BigDecimal committed = used.add(reserved);
        if (committed.compareTo(receipt) > 0) {
            throw new BusinessException(409, String.format(
                    "批次 %s 库存超扣: 已用 %s + 预留 %s = %s 超过收货量 %s (超 %s)",
                    batchNumber,
                    used.stripTrailingZeros().toPlainString(),
                    reserved.stripTrailingZeros().toPlainString(),
                    committed.stripTrailingZeros().toPlainString(),
                    receipt.stripTrailingZeros().toPlainString(),
                    committed.subtract(receipt).stripTrailingZeros().toPlainString()))
                    .withCode("BATCH_OVER_CONSUMED")
                    .withHint("请核对消耗/预留数量, 或先补充该原料批次库存")
                    .withSeverity("BLOCKING")
                    .withHintTarget(batchNumber);
        }
    }

    /**
     * 获取货架实物数量 (physical shelf quantity)。
     *
     * <p>计算公式: {@code receiptQuantity − usedQuantity} —— <b>不</b>扣减 reservedQuantity。
     *
     * <p>与 {@link #getCurrentQuantity()} 的关键区别: 预留 (reserved) 是<b>逻辑占用</b>
     * (下游订单/生产计划挂占), 货物<b>物理上仍在货架上</b>, 没有离开仓库; 而已领用
     * (used) 的货物是<b>物理离开</b>了。因此:
     * <ul>
     *   <li>可用量 {@code getCurrentQuantity()} = receipt − used − reserved (可再分配给新需求)</li>
     *   <li>货架实物 {@code getPhysicalQuantity()} = receipt − used (仓管盘点时肉眼看到的量)</li>
     * </ul>
     *
     * <p>盘点 (stocktake) 快照/差异对账<b>必须</b>用本方法 (货架实物), 不能用可用量 ——
     * 否则每个有 reserved 的批次会凭空产生 {@code reserved} 数量的假盘盈 (仓管数到货架实物,
     * 系统账面却已扣掉预留, 实物 > 账面 → 假盘盈 → 虚假 借1403/贷6301 营业外收入凭证 +
     * 后续预留转消耗时同一批货二次扣减, 库存与损益永久虚增 reserved)。
     */
    @Transient
    public BigDecimal getPhysicalQuantity() {
        if (receiptQuantity == null) {
            return BigDecimal.ZERO;
        }
        BigDecimal used = usedQuantity != null ? usedQuantity : BigDecimal.ZERO;
        return receiptQuantity.subtract(used);
    }

    /**
     * 获取剩余数量（与getCurrentQuantity相同）
     */
    @Transient
    public BigDecimal getRemainingQuantity() {
        return getCurrentQuantity();
    }

    /**
     * 获取总数量（与receiptQuantity相同）
     */
    @Transient
    public BigDecimal getTotalQuantity() {
        return receiptQuantity;
    }

    /**
     * 获取初始数量（与receiptQuantity相同）
     */
    @Transient
    public BigDecimal getInitialQuantity() {
        return receiptQuantity;
    }

    /**
     * 获取总价
     * 计算公式: unitPrice × receiptQuantity
     * Price-sensitive: returns null when unitPrice stripped for warehouse_manager.
     */
    @Transient
    @PriceSensitive(permission = PriceSensitive.PURCHASE_OR_FINANCE)
    public BigDecimal getTotalPrice() {
        // Defensive null guard — unitPrice is @PriceSensitive, stripped to null
        // for warehouse_manager. Return null (not ZERO) to avoid leaking "free".
        if (unitPrice == null || receiptQuantity == null) {
            return null;
        }
        return unitPrice.multiply(receiptQuantity);
    }

    /**
     * 获取总价值（与getTotalPrice相同）. Price-sensitive — see {@link #getTotalPrice()}.
     */
    @Transient
    @PriceSensitive(permission = PriceSensitive.PURCHASE_OR_FINANCE)
    public BigDecimal getTotalValue() {
        return getTotalPrice();
    }

    /**
     * 获取总重量
     * 计算公式: weightPerUnit × receiptQuantity
     *
     * <p>🔴 2026-08-27: 算不出来时返回 <b>null</b>，⛔ 不返回 {@code BigDecimal.ZERO}。</p>
     *
     * <p>原来那个 ZERO 把「这批多重我不知道」翻译成了「这批重 0 公斤」，而这两件事
     * 对下游完全不同。0 是一个**合法的重量读数**，所以消费方无从分辨。</p>
     *
     * <p><b>它已经炸过一次</b> —— 见 {@code MaterialBatchServiceImpl} 里移动加权平均那段的注释：
     * 「早期实现用 getTotalWeight() = weightPerUnit × receiptQuantity, 但 weightPerUnit
     * 是可选字段, 大部分批次未填, 退化成 0 → 加权公式失效成"最新单价覆盖"」。
     * 那次是就地换成 {@code getCurrentQuantity} 绕开的，根上的 ZERO 一直留着。</p>
     *
     * <p><b>生产实测（2026-08-27，{@code cretas_prod_db} 只读）</b>：
     * {@code material_batches} 共 177 行（8-09 ~ 8-25），{@code weight_per_unit}
     * <b>非空 0 行</b> —— 因为线上批次来自采购收货 / 期初 / 调拨 / 客供料 / 车间领料 等
     * <b>7 条不走 {@code MaterialBatchMapper} 的创建路径</b>，那些路径手上就没有重量
     * （{@code PurchaseServiceImpl} 建批次时只有 数量 / 单位 / 包装换算系数）。
     * ⇒ 线上每一个批次的「总重量」都是这个兜底出来的 0。</p>
     *
     * <p>⚠️ 两个调用方都已经是 null 安全的：{@code MaterialBatchMapper} 的
     * {@code effectiveTotalWeight != null && > 0} 守卫（此前恒不为 null，是条死守卫，现在它活了），
     * 以及 {@code MaterialBatchServiceImpl.numericEquals}（null 双侧都判）。</p>
     *
     * @return 重量；{@code weightPerUnit} 或 {@code receiptQuantity} 缺失时返回 {@code null}（未知）
     */
    @Transient
    public BigDecimal getTotalWeight() {
        if (weightPerUnit == null || receiptQuantity == null) {
            return null;
        }
        return weightPerUnit.multiply(receiptQuantity);
    }

    // ===================================================================
    // 前端兼容别名 - 统一字段命名
    // ===================================================================

    /**
     * 获取入库数量 (前端使用 inboundQuantity)
     */
    @Transient
    public BigDecimal getInboundQuantity() {
        return receiptQuantity;
    }

    /**
     * 获取过期日期 (前端使用 expiryDate)
     */
    @Transient
    public LocalDate getExpiryDate() {
        return expireDate;
    }

    /**
     * 获取入库日期 (前端使用 inboundDate)
     */
    @Transient
    public LocalDate getInboundDate() {
        return receiptDate;
    }

    // AI-configured custom fields stored as JSONB
    @Type(JsonBinaryType.class)
    @Column(name = "custom_fields", columnDefinition = "jsonb")
    private Map<String, Object> customFields = new HashMap<>();

    /**
     * 获取质量等级 (前端使用 qualityGrade)
     */
    @Transient
    public String getQualityGrade() {
        return qualityCertificate;
    }

    /**
     * 获取总成本 (前端使用 totalCost). Price-sensitive — delegates to
     * {@link #getTotalPrice()} which already returns {@code null} when
     * {@code unitPrice} has been stripped. Marked {@code @PriceSensitive}
     * so Jackson's {@code PriceSensitiveSerializerModifier} short-circuits
     * the getter at serialization time for users lacking
     * {@code procurement:price:view} — defense-in-depth alongside the
     * delegate's defensive null guard. See PR #443 follow-up F3.
     */
    @Transient
    @PriceSensitive(permission = PriceSensitive.PURCHASE_OR_FINANCE)
    public BigDecimal getTotalCost() {
        return getTotalPrice();
    }
}
