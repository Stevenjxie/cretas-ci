package com.cretas.aims.entity.quality;

import com.cretas.aims.entity.BaseEntity;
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
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 消耗性抽样登记: 哪次检验、从哪个库存批次、实取多少、样品去了哪。
 *
 * <p>状态: REGISTERED (已登记, 库存没动) → DEDUCTED (样品确认不回库, 已扣) → REVERSED (样品退回, 已冲销);
 * REGISTERED 也可以 CANCELLED。库存只在 DEDUCTED / REVERSED 那两步动, 每一步一条 {@link QcSampleStockMovement}。
 *
 * <p>同一条检验记录 + 同一库存批次同时只能有一条「已登记或已扣减」的登记 —— 由迁移里的部分唯一索引
 * {@code ux_qc_sample_active} 兜底 (JPA 表达不了部分索引, 不在这里声明)。登记不删除, 删除直接拦下。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@NoArgsConstructor
@AllArgsConstructor
@SuperBuilder
@Entity
@Table(name = "qc_sample_consumptions",
        uniqueConstraints = @UniqueConstraint(name = "ux_qc_sample_request", columnNames = {"factory_id", "request_id"}),
        indexes = {
                @Index(name = "idx_qc_sample_factory_stock", columnList = "factory_id,stock_type,stock_id"),
                @Index(name = "idx_qc_sample_factory_batch", columnList = "factory_id,production_batch_id"),
                @Index(name = "idx_qc_sample_factory_time", columnList = "factory_id,registered_at")
        })
public class QcSampleConsumption extends BaseEntity {

    /** 检验类型 = 工厂配置「是否消耗」的粒度。前四个与加工环节的检验类型同名。 */
    public enum SampleType {
        INSPECTION, QUALITY_CHECK, METAL_DETECTION, WEIGHT_CHECK, QUALITY_INSPECTION, FIRST_ARTICLE, FOOD_SAMPLE
    }

    /** 扣哪本账: 原料 / 在制批次、半成品库、成品库。 */
    public enum StockType { MATERIAL_BATCH, SEMI_FINISHED, FINISHED_GOODS }

    public enum Status { REGISTERED, DEDUCTED, REVERSED, CANCELLED }

    /** 样品去向: 拆毁 / 留样移出可售库存 / 送检不回库。 */
    public enum Disposition { DESTROYED, RETAINED_OUT, SENT_OUT }

    /** 半成品行上从哪部分取: 已放行部分 / 待检分笔 / 没有分笔的待检部分 (CCP 整行扣留或旧数据)。 */
    public enum StockPortion { RELEASED, PENDING_LOT, PENDING_UNLOTTED }

    @jakarta.persistence.PreRemove
    protected void preventRemove() {
        throw new UnsupportedOperationException("QcSampleConsumption is kept as evidence; removal not allowed");
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Column(name = "factory_id", nullable = false, length = 64)
    private String factoryId;

    /** 客户端稳定请求标识: 同一标识重试返回同一条。 */
    @Column(name = "request_id", nullable = false, length = 64)
    private String requestId;

    @Enumerated(EnumType.STRING)
    @Column(name = "sample_type", nullable = false, length = 32)
    private SampleType sampleType;

    /** 检验记录主键 (环节 / 质检单 / 首件 / 留样)。 */
    @Column(name = "source_record_id", nullable = false, length = 191)
    private String sourceRecordId;

    @Column(name = "production_batch_id")
    private Long productionBatchId;

    @Column(name = "production_plan_id", length = 191)
    private String productionPlanId;

    @Column(name = "product_type_id", length = 191)
    private String productTypeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "stock_type", nullable = false, length = 32)
    private StockType stockType;

    @Column(name = "stock_id", nullable = false, length = 191)
    private String stockId;

    @Column(name = "stock_batch_number", nullable = false, length = 100)
    private String stockBatchNumber;

    @Column(name = "item_name", length = 200)
    private String itemName;

    /** 仅半成品: 从哪部分取。 */
    @Enumerated(EnumType.STRING)
    @Column(name = "stock_portion", length = 32)
    private StockPortion stockPortion;

    /** 仅 PENDING_LOT: semi_qc_hold_lots.id。 */
    @Column(name = "hold_lot_id")
    private Long holdLotId;

    /** 实取数量 (操作员填的单位)。 */
    @Column(name = "quantity", nullable = false, precision = 18, scale = 6)
    private BigDecimal quantity;

    @Column(name = "unit", nullable = false, length = 20)
    private String unit;

    /** 换算到库存批次单位后的数量。 */
    @Column(name = "stock_quantity", nullable = false, precision = 18, scale = 6)
    private BigDecimal stockQuantity;

    @Column(name = "stock_unit", nullable = false, length = 20)
    private String stockUnit;

    /** 登记时的配置快照: 之后改配置不影响这一条。 */
    @Column(name = "consumes_stock", nullable = false)
    private Boolean consumesStock;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private Status status;

    @Enumerated(EnumType.STRING)
    @Column(name = "disposition", length = 32)
    private Disposition disposition;

    @Column(name = "registered_by", nullable = false)
    private Long registeredBy;

    @Column(name = "registered_at", nullable = false)
    private LocalDateTime registeredAt;

    @Column(name = "confirmed_by")
    private Long confirmedBy;

    @Column(name = "confirmed_at")
    private LocalDateTime confirmedAt;

    @Column(name = "closed_by")
    private Long closedBy;

    @Column(name = "closed_at")
    private LocalDateTime closedAt;

    /** 冲销 / 取消原因。 */
    @Column(name = "close_reason", length = 500)
    private String closeReason;
}
