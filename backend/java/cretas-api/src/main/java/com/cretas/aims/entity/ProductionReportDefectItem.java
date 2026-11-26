package com.cretas.aims.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.math.BigDecimal;
import java.util.UUID;

@Entity
@Table(name = "production_report_defect_items")
@IdClass(ProductionReportDefectItem.Key.class)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class ProductionReportDefectItem {
    @Id
    @Column(name = "report_id", nullable = false)
    private Long reportId;

    @Id
    @Column(name = "defect_item_id", nullable = false)
    private UUID defectItemId;

    @Column(name = "factory_id", nullable = false, length = 50)
    private String factoryId;

    @Column(name = "code_snapshot", nullable = false, length = 30)
    private String codeSnapshot;

    @Column(name = "name_snapshot", nullable = false, length = 80)
    private String nameSnapshot;

    @Column(nullable = false, precision = 12, scale = 2)
    private BigDecimal quantity;

    public ProductionReportDefectItem(ProductionReport report, QualityDefectItem item, BigDecimal quantity) {
        this.reportId = report.getId();
        this.defectItemId = item.getId();
        this.factoryId = report.getFactoryId();
        this.codeSnapshot = item.getCode();
        this.nameSnapshot = item.getName();
        this.quantity = quantity;
    }

    @NoArgsConstructor
    @AllArgsConstructor
    @EqualsAndHashCode
    public static class Key implements Serializable {
        private Long reportId;
        private UUID defectItemId;
    }
}
