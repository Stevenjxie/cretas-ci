package com.cretas.aims.entity.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.MapKeyColumn;
import java.util.HashMap;
import java.util.Map;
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
    @Column(name = "unstamped_report_qty", precision = 18, scale = 6)
    private BigDecimal unstampedReportQty = BigDecimal.ZERO;

    public void preserveUnstampedReport(Integer reportId, BigDecimal quantity) {
        unstampedReportQty = unstampedReportQty.add(quantity.subtract(coverage.get(reportId)));
    }
    @Column(name = "interim")
    private Boolean interim;
    @ElementCollection
    @CollectionTable(name = "settlement_reversal_report_coverage", joinColumns = @JoinColumn(name = "reversal_id"))
    @MapKeyColumn(name = "consumption_id")
    @Column(name = "covered_qty", nullable = false, precision = 18, scale = 6)
    private Map<Integer, BigDecimal> coverage = new HashMap<>();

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
                                      String settlementId, Long detailId, BigDecimal netPostedQty,
                                      Map<Integer, BigDecimal> coverage) {
        this(factoryId, materialTypeId, batchId, postedAt, reversedAt, postedQty, restoredQty);
        this.interim = false;
        this.productionPlanId = planId;
        this.settlementId = settlementId;
        this.detailId = detailId;
        this.netPostedQty = netPostedQty;
        this.coverage.putAll(coverage);
    }
}
