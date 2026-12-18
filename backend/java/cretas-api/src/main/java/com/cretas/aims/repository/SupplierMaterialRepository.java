package com.cretas.aims.repository;

import com.cretas.aims.entity.SupplierMaterial;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface SupplierMaterialRepository extends JpaRepository<SupplierMaterial, String> {
    Optional<SupplierMaterial> findByIdAndFactoryId(String id, String factoryId);
    Optional<SupplierMaterial> findByFactoryIdAndSupplierIdAndMaterialTypeId(
            String factoryId, String supplierId, String materialTypeId);

    /** Used only by controlled restore after an archived relation is explicitly rebound. */
    @Query(value = "SELECT * FROM supplier_materials WHERE factory_id = :factoryId AND supplier_id = :supplierId "
            + "AND material_type_id = :materialTypeId ORDER BY deleted_at DESC NULLS LAST LIMIT 1", nativeQuery = true)
    Optional<SupplierMaterial> findIdentityIncludingArchived(@Param("factoryId") String factoryId,
                                                               @Param("supplierId") String supplierId,
                                                               @Param("materialTypeId") String materialTypeId);
    List<SupplierMaterial> findByFactoryIdAndSupplierIdOrderByActiveDescPreferredDescCreatedAtDesc(
            String factoryId, String supplierId);
    List<SupplierMaterial> findByFactoryIdAndMaterialTypeIdOrderByActiveDescPreferredDescCreatedAtDesc(
            String factoryId, String materialTypeId);
    boolean existsByFactoryIdAndSupplierIdAndMaterialTypeIdAndActiveTrue(
            String factoryId, String supplierId, String materialTypeId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<SupplierMaterial> findByFactoryIdAndMaterialTypeIdAndActiveTrue(
            String factoryId, String materialTypeId);
}
