package com.cretas.aims.service;

import com.cretas.aims.entity.CollaborationDocument;
import com.cretas.aims.entity.CollaborationDocument.Status;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.CollaborationDocumentRepository;
import jakarta.validation.constraints.*;
import lombok.RequiredArgsConstructor;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class CollaborationService {
    private final CollaborationDocumentRepository documents;
    private static final Set<FactoryUserRole> EXCLUDED = Set.of(FactoryUserRole.platform_admin,
            FactoryUserRole.unactivated, FactoryUserRole.viewer);

    public record Create(@NotBlank @Size(max = 191) String taskId,
                         @NotBlank @Size(max = 200) String title, @NotNull FactoryUserRole ownerRole) {}
    public record Change(@NotNull Status status, @NotNull Long version) {}

    @Transactional
    public CollaborationDocument create(String factory, Create request) {
        if (EXCLUDED.contains(request.ownerRole())) throw new BusinessException(400, TradeErrorCode.INVALID_OWNER.name());
        var doc = new CollaborationDocument();
        doc.setId(UUID.randomUUID().toString());
        doc.setFactoryId(factory);
        doc.setTaskId(request.taskId().strip());
        doc.setTitle(request.title().strip());
        doc.setOwnerRole(request.ownerRole().name());
        try {
            return documents.saveAndFlush(doc);
        } catch (DataIntegrityViolationException | ConstraintViolationException failure) {
            // Spring wraps Hibernate exceptions on proxied repositories.
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof ConstraintViolationException violation
                        && "23505".equals(violation.getSQLState())
                        && "uq_collaboration_live_task".equals(violation.getConstraintName())) {
                    throw new BusinessException(409, TradeErrorCode.TASK_CONFLICT.name(), failure)
                            .withHint(ErrorMessages.text("trade.taskDuplicateHint"));
                }
            }
            throw failure;
        }
    }

    @Transactional(readOnly = true)
    public List<CollaborationDocument> list(String factory, FactoryUserRole role, boolean coordinator) {
        return coordinator ? documents.findByFactoryIdOrderByUpdatedAtDesc(factory)
                : documents.findByFactoryIdAndOwnerRoleOrderByUpdatedAtDesc(factory, role.name());
    }

    @Transactional
    public CollaborationDocument change(String factory, String id, FactoryUserRole role, Change request) {
        var doc = documents.findByFactoryIdAndId(factory, id)
                .orElseThrow(() -> new BusinessException(404, TradeErrorCode.TASK_NOT_FOUND.name()));
        if (!doc.getOwnerRole().equals(role.name())) throw new BusinessException(403, TradeErrorCode.TASK_OWNER_ONLY.name());
        if (!request.version().equals(doc.getVersion()) || (doc.getStatus() == Status.OPEN) == (request.status() == Status.OPEN)) {
            throw new BusinessException(409, TradeErrorCode.TASK_CONFLICT.name())
                    .withHint(ErrorMessages.text("trade.taskStatusHint"));
        }
        doc.setStatus(request.status());
        doc.setClosedAt(request.status() == Status.OPEN ? null : LocalDateTime.now());
        return documents.saveAndFlush(doc);
    }
}
