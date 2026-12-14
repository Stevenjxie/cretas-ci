package com.cretas.aims.entity.inventory;

import com.cretas.aims.entity.BaseEntity;
import com.cretas.aims.entity.enums.SnapshotType;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.Where;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * SP11: 库存台账期末快照.
 *
 * <p>在月结时({@code AccountingPeriodServiceImpl.confirmClose()})触发写入,
 * 冻结每种物料的期末数量/单价/金额. 下期查询时作为期初数据来源.
 *
 * <p>精度约定(对齐 CostRollupUtil):
 * <ul>
 *   <li>closingQty, customerClosingQty: scale-6 (NUMERIC(18,6))</li>
 *   <li>closingUnitPrice: scale-4 (NUMERIC(18,4))</li>
 *   <li>closingAmount: scale-2 (NUMERIC(18,2)), ROUND_HALF_UP</li>
 * </ul>
 */
@Data
@EqualsAndHashCode(callSuper = true)
@Builder
@AllArgsConstructor
@NoArgsConstructor
@Entity
// 唯一性只管活行: (factory_id, accounting_period_id, material_type_id, snapshot_type) WHERE deleted_at IS NULL,
// 由迁移 V20261211_70 的部分唯一索引 uk_ils_live_factory_period_material_type 承担。
// JPA 表达不了部分唯一, 这里声明 @UniqueConstraint 会建出把软删行也算进去的全量键,
// 「软删旧快照再插入新快照」(regenerate) 会撞键, 所以不在实体上声明。
@Table(name = "inventory_ledger_snapshots",
        indexes = {
                @Index(name = "idx_ils_factory_period", columnList = "factory_id, accounting_period_id"),
                @Index(name = "idx_ils_material", columnList = "material_type_id")
        })
@Where(clause = "deleted_at IS NULL")
public class InventoryLedgerSnapshot extends BaseEntity {

    @Id
    @Column(name = "id", nullable = false, length = 191)
    private String id;

    @PrePersist
    void assignId() {
        if (id == null) {
            id = UUID.randomUUID().toString();
        }
    }

    @Column(name = "factory_id", nullable = false, length = 191)
    private String factoryId;

    @Column(name = "accounting_period_id", nullable = false, length = 191)
    private String accountingPeriodId;

    @Column(name = "material_type_id", nullable = false, length = 191)
    private String materialTypeId;

    @Column(name = "material_code", length = 64)
    private String materialCode;

    @Column(name = "material_name", length = 128)
    private String materialName;

    @Column(name = "unit", length = 32)
    private String unit;

    /** 期末实物总数量 (scale-6, 对齐 CostRollupUtil) */
    @Column(name = "closing_qty", precision = 18, scale = 6, nullable = false)
    @Builder.Default
    private BigDecimal closingQty = BigDecimal.ZERO;

    /** 客户料期末数量；null 表示未按归属拆分的旧快照。 */
    @Column(name = "customer_closing_qty", precision = 18, scale = 6)
    private BigDecimal customerClosingQty;

    /** 自有库存期末移动均价 (scale-4)，无法计算时为 null。 */
    @Column(name = "closing_unit_price", precision = 18, scale = 4)
    private BigDecimal closingUnitPrice;

    /** 自有库存期末金额 (scale-2, ROUND_HALF_UP)。 */
    @Column(name = "closing_amount", precision = 18, scale = 2)
    private BigDecimal closingAmount;

    @Enumerated(EnumType.STRING)
    @Column(name = "snapshot_type", nullable = false, length = 32)
    @Builder.Default
    private SnapshotType snapshotType = SnapshotType.PERIOD_CLOSE;
}
