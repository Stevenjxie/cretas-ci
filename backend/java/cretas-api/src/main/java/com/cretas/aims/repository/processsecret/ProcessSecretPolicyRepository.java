package com.cretas.aims.repository.processsecret;

import com.cretas.aims.entity.processsecret.ProcessSecretPolicy;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;

@Repository
public interface ProcessSecretPolicyRepository extends JpaRepository<ProcessSecretPolicy, Long> {

    Optional<ProcessSecretPolicy> findByFactoryIdAndProductTypeId(String factoryId, String productTypeId);

    List<ProcessSecretPolicy> findByFactoryIdOrderByProductTypeIdAsc(String factoryId);

    interface NotePolicy {
        ProcessSecretPolicy getPolicy();
        boolean getGranted();
    }

    // Keep policies without a matching grant, including revoked/expired grants, in the result.
    @Query("""
            select distinct p as policy, case when g.id is null then false else true end as granted
            from ProcessSecretPolicy p left join ProcessSecretGrant g
              on g.factoryId = p.factoryId and g.productTypeId = p.productTypeId
             and g.granteeType = :type and g.granteeId = :actorId
             and g.revokedAt is null and g.expiresAt > :now and g.canViewFull = true
            where p.factoryId = :factoryId and p.productTypeId in :ids
            """)
    List<NotePolicy> findNotePolicies(@Param("factoryId") String factoryId,
                                      @Param("ids") java.util.Set<String> ids,
                                      @Param("type") com.cretas.aims.entity.processsecret.ProcessSecretGranteeType type,
                                      @Param("actorId") Long actorId,
                                      @Param("now") java.time.LocalDateTime now);

    boolean existsByFactoryId(String factoryId);

    boolean existsByFactoryIdAndOwnerUserId(String factoryId, Long ownerUserId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM ProcessSecretPolicy p WHERE p.factoryId = :factoryId AND p.productTypeId = :productTypeId")
    Optional<ProcessSecretPolicy> findForUpdate(@Param("factoryId") String factoryId,
                                                @Param("productTypeId") String productTypeId);
}
