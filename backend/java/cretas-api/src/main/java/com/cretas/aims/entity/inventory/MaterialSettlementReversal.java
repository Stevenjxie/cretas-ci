package com.cretas.aims.entity.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/** Source-batch evidence retained when the settlement and its consumption stamps are removed. */
@Entity
@Table(name = "material_settlement_reversals", indexes =
        @Index(name = "idx_material_settlement_reversal_scope", columnList = "factory_id,material_type_id"))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MaterialSettlementReversal {
    @Id
    @Column(length = 36)
    private String id;
    @Column(name = "factory_id", nullable = false, length = 64)
    private String factoryId;
    @Column(name = "material_type_id", nullable = false, length = 191)
    private String materialTypeId;
    @Column(name = "batch_id", nullable = false, length = 191)
    private String batchId;
    @Column(name = "posted_at", nullable = false)
    private LocalDateTime postedAt;
    @Column(name = "reversed_at", nullable = false)
    private LocalDateTime reversedAt;
    @Column(name = "posted_qty", nullable = false, precision = 18, scale = 6)
    private BigDecimal postedQty;
    @Column(name = "restored_qty", nullable = false, precision = 18, scale = 6)
    private BigDecimal restoredQty;

    @Column(name = "production_plan_id", length = 191)
    private String productionPlanId;
    @Column(name = "settlement_id", length = 191)
    private String settlementId;
    @Column(name = "detail_id")
    private Long detailId;
    @Column(name = "net_posted_qty", precision = 18, scale = 6)
    private BigDecimal netPostedQty;
    @Column(name = "consumption_id")
    private Integer consumptionId;
    @lombok.Getter
    @Column(name = "covered_qty", precision = 18, scale = 6)
    private BigDecimal coveredQty;
    @Column(name = "interim")
    private Boolean interim;

    /** Interim settlement undo has no formal detail. Existing database rows retain a null discriminator. */
    public MaterialSettlementReversal(String factoryId, String materialTypeId, String batchId,
                                      LocalDateTime postedAt, LocalDateTime reversedAt,
                                      BigDecimal postedQty, BigDecimal restoredQty) {
        this.id = UUID.randomUUID().toString();
        this.factoryId = factoryId;
        this.materialTypeId = materialTypeId;
        this.batchId = batchId;
        this.postedAt = postedAt;
        this.reversedAt = reversedAt;
        this.postedQty = postedQty;
        this.restoredQty = restoredQty;
        this.netPostedQty = postedQty;
        this.interim = true;
    }

    public MaterialSettlementReversal(String factoryId, String materialTypeId, String batchId,
                                      LocalDateTime postedAt, LocalDateTime reversedAt,
                                      BigDecimal postedQty, BigDecimal restoredQty, String planId,
                                      String settlementId, Long detailId, BigDecimal netPostedQty) {
        this(factoryId, materialTypeId, batchId, postedAt, reversedAt, postedQty, restoredQty);
        this.interim = false;
        this.productionPlanId = planId;
        this.settlementId = settlementId;
        this.detailId = detailId;
        this.netPostedQty = netPostedQty;
    }

    /** A surviving stamp still posts on the report itself. Only replay its net when the stamp is cleared. */
    public static MaterialSettlementReversal report(String factoryId, String materialId, String batchId,
            LocalDateTime stamp, LocalDateTime reversedAt, BigDecimal quantity, String planId,
            String settlementId, Integer consumptionId, BigDecimal coveredQty) {
        var row = new MaterialSettlementReversal(factoryId, materialId, batchId, stamp, reversedAt,
                quantity, BigDecimal.ZERO, planId, settlementId, null, BigDecimal.ZERO);
        row.consumptionId = consumptionId;
        row.coveredQty = coveredQty;
        return row;
    }

    public void preserveUnstampedReport() {
        netPostedQty = postedQty.subtract(coveredQty);
    }
}
