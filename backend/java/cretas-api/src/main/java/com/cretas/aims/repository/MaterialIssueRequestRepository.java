package com.cretas.aims.repository;

import com.cretas.aims.entity.MaterialIssueRequest;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.Optional;

public interface MaterialIssueRequestRepository extends JpaRepository<MaterialIssueRequest, Long> {
    @Modifying
    @Query(value = "INSERT INTO material_issue_requests (factory_id, idempotency_key, batch_id, request_digest) " +
            "VALUES (:factory, :key, :batch, :digest) ON CONFLICT (factory_id, idempotency_key) DO NOTHING", nativeQuery = true)
    int claim(@Param("factory") String factory, @Param("key") String key,
              @Param("batch") String batch, @Param("digest") String digest);

    Optional<MaterialIssueRequest> findByFactoryIdAndIdempotencyKey(String factoryId, String idempotencyKey);
}
