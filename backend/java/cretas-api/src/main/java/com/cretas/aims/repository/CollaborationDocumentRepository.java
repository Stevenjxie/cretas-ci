package com.cretas.aims.repository;

import com.cretas.aims.entity.CollaborationDocument;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface CollaborationDocumentRepository extends JpaRepository<CollaborationDocument, String> {
    Optional<CollaborationDocument> findByFactoryIdAndId(String factoryId, String id);
    List<CollaborationDocument> findByFactoryIdAndOwnerRoleOrderByUpdatedAtDesc(String factoryId, String ownerRole);
    List<CollaborationDocument> findByFactoryIdOrderByUpdatedAtDesc(String factoryId);
}
