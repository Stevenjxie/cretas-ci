package com.cretas.aims.entity.inventory;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/** Source-batch evidence retained when the settlement and its consumption stamps are removed. */
@Entity
@Table(name = "material_settlement_reversals", indexes =
        @Index(name = "idx_material_settlement_reversal_scope", columnList = "factory_id,material_type_id"))
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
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

    public MaterialSettlementReversal(String factoryId, String materialTypeId, String batchId,
                                      LocalDateTime postedAt, LocalDateTime reversedAt,
                                      BigDecimal postedQty, BigDecimal restoredQty) {
        this(UUID.randomUUID().toString(), factoryId, materialTypeId, batchId,
                postedAt, reversedAt, postedQty, restoredQty);
    }
}
