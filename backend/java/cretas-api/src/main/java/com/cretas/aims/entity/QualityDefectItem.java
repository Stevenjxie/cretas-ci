package com.cretas.aims.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Entity
@Table(name = "quality_defect_items")
@Getter
@Setter
public class QualityDefectItem {
    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @Column(name = "factory_id", nullable = false, length = 50, updatable = false)
    private String factoryId;

    @Column(nullable = false, length = 30)
    private String code;

    @Column(nullable = false, length = 80)
    private String name;

    @Column(length = 60)
    private String category;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "work_process_ids", nullable = false)
    private List<String> workProcessIds = List.of();

    @Column(nullable = false)
    private boolean enabled = true;

    @Enumerated(EnumType.STRING)
    @Column(name = "status_reason", length = 40)
    private StatusReason statusReason;

    @Column(name = "status_note", length = 500)
    private String statusNote;

    @Column(name = "status_changed_by", nullable = false)
    private Long statusChangedBy;

    @Column(name = "status_changed_at", nullable = false)
    private LocalDateTime statusChangedAt;

    public boolean appliesTo(String processId) {
        return workProcessIds.isEmpty() || workProcessIds.contains(processId);
    }

    public enum StatusReason {
        DUPLICATE, PROCESS_CHANGED, INCORRECT_DEFINITION, NO_LONGER_USED, RESTORED, OTHER
    }
}
