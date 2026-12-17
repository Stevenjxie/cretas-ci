package com.cretas.aims.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import java.time.LocalDateTime;

@Entity
@Table(name = "material_issue_requests", uniqueConstraints =
        @UniqueConstraint(name = "uq_material_issue_request", columnNames = {"factory_id", "idempotency_key"}))
@Getter
@Setter
public class MaterialIssueRequest {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "factory_id", nullable = false, length = 64)
    private String factoryId;
    @Column(name = "idempotency_key", nullable = false, length = 64)
    private String idempotencyKey;
    @Column(name = "batch_id", nullable = false, length = 64)
    private String batchId;
    @Column(name = "request_digest", nullable = false, length = 64)
    private String requestDigest;
    @Column(name = "result_json", columnDefinition = "text")
    private String resultJson;
    @Column(name = "created_at", nullable = false)
    @org.hibernate.annotations.ColumnDefault("CURRENT_TIMESTAMP")
    private LocalDateTime createdAt;
}
