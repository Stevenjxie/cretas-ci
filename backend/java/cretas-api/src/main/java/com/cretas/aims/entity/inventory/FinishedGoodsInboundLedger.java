package com.cretas.aims.entity.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.Set;

/**
 * B291 成品入库流水 (finished_goods_inbound_ledger, DDL 在 V20261202_74)。
 *
 * <p>每次新建成品批次、或给已有成品批次追加实收, 在同一个事务里写一行: 哪个批次、多少、什么单位、
 * 从哪条路径进来 ({@link SourceType})、什么时候发生。期间入库汇总只读这张表, 不再用
 * 「当前 produced_quantity 减调整日志」倒推 (调拨 / 移隔离 / 追加实收都会改数量却不写调整日志)。
 *
 * <p>只追加。唯一会改已有行的地方: 小结撤销后「复活」同一批次时, 旧行打 deleted_at 作废, 再写一行新的
 * (同一批次的入库量以复活那次为准)。数量变化 (报损 / 盘点 / 发货 / 投料 / 调整) 不写这里。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "finished_goods_inbound_ledger",
        indexes = {
                @Index(name = "idx_fgil_factory_occurred", columnList = "factory_id, occurred_at"),
                @Index(name = "idx_fgil_factory_batch", columnList = "factory_id, finished_goods_batch_id")
        })
public class FinishedGoodsInboundLedger {

    /** 入库来源。生产入库只算 {@link #PRODUCTION_SOURCES}。 */
    public enum SourceType {
        /** 生产首次实收: 结单仓库确认实收 / 逐行实收新建批次 / 报工完工自动入库 / 生产小结入库 (含撤销后复活)。 */
        PRODUCTION_RECEIPT,
        /** 同批号追加实收: 已有成品批次上再收一笔 (按这一笔发生的时间计入期间)。 */
        PRODUCTION_RECEIPT_APPEND,
        /** 委外收货建成品批次。 */
        OUTSOURCE_RECEIPT,
        /** 销售退货回库。 */
        SALES_RETURN_IN,
        /** 调拨转入 (调入方新建批次)。 */
        TRANSFER_IN,
        /** 移入隔离仓 (隔离仓新建批次)。 */
        QUARANTINE_IN,
        /** 期初录入。 */
        OPENING,
        /** 手工直接新建成品批次。 */
        MANUAL_CREATE
    }

    public static final Set<SourceType> PRODUCTION_SOURCES =
            EnumSet.of(SourceType.PRODUCTION_RECEIPT, SourceType.PRODUCTION_RECEIPT_APPEND);

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    @Column(name = "factory_id", nullable = false, length = 191)
    private String factoryId;

    @Column(name = "finished_goods_batch_id", nullable = false, length = 191)
    private String finishedGoodsBatchId;

    @Column(name = "batch_number", length = 64)
    private String batchNumber;

    @Column(name = "product_type_id", length = 191)
    private String productTypeId;

    /** 这一笔入库的数量 (追加实收是本次增量)。不为 0。 */
    @Column(name = "quantity", nullable = false, precision = 15, scale = 4)
    private BigDecimal quantity;

    @Column(name = "unit", nullable = false, length = 20)
    private String unit;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_type", nullable = false, length = 40)
    private SourceType sourceType;

    /** 来源单据类型, 如 PRODUCTION_PLAN / TRANSFER / RETURN_ORDER / OUTSOURCE_ORDER。 */
    @Column(name = "source_ref_type", length = 50)
    private String sourceRefType;

    /** 来源单据号或 id, 如计划号、调拨单号。 */
    @Column(name = "source_ref_id", length = 191)
    private String sourceRefId;

    @Column(name = "occurred_at", nullable = false)
    private LocalDateTime occurredAt;

    @Column(name = "created_by")
    private Long createdBy;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    @Column(name = "deleted_at")
    private LocalDateTime deletedAt;

    @PrePersist
    void prePersist() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (occurredAt == null) {
            occurredAt = now;
        }
    }
}
