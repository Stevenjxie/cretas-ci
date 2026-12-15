package com.cretas.aims.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import org.hibernate.annotations.SQLRestriction;

import java.time.LocalDateTime;

@Entity
@Table(name = "collaboration_documents")
@SQLRestriction("deleted_at IS NULL")
@Getter
@Setter
public class CollaborationDocument extends BaseEntity {
    public enum Status { OPEN, DONE, CANCELLED }

    @Id @Column(name = "id", length = 36)
    private String id;
    @Column(name = "factory_id", length = 50, nullable = false)
    private String factoryId;
    @Column(name = "task_id", length = 191, nullable = false)
    private String taskId;
    @Column(name = "title", length = 200, nullable = false)
    private String title;
    @Column(name = "owner_role", length = 64, nullable = false)
    private String ownerRole;
    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 16, nullable = false)
    private Status status = Status.OPEN;
    @Column(name = "closed_at")
    private LocalDateTime closedAt;
    @Version @Column(name = "version")
    private Long version;
}
