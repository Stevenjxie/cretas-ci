package com.cretas.aims.repository;

import com.cretas.aims.entity.SupplierMaterialPurchaseSpec;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.Optional;

public interface SupplierMaterialPurchaseSpecRepository extends JpaRepository<SupplierMaterialPurchaseSpec, String> {
    Optional<SupplierMaterialPurchaseSpec> findByIdAndFactoryId(String id, String factoryId);
    List<SupplierMaterialPurchaseSpec> findByFactoryIdAndSupplierMaterialIdOrderByActiveDescDefaultSpecDescCreatedAtDesc(
            String factoryId, String supplierMaterialId);
    List<SupplierMaterialPurchaseSpec> findByFactoryIdAndSupplierMaterialIdAndActiveTrue(
            String factoryId, String supplierMaterialId);

    /** Explicit rebind path: normal entity queries intentionally hide archived rows. */
    @Query(value = "SELECT * FROM supplier_material_purchase_specs WHERE factory_id = :factoryId "
            + "AND supplier_material_id = :supplierMaterialId AND name = :name "
            + "ORDER BY deleted_at DESC NULLS LAST LIMIT 1", nativeQuery = true)
    Optional<SupplierMaterialPurchaseSpec> findByIdentityIncludingArchived(
            @Param("factoryId") String factoryId,
            @Param("supplierMaterialId") String supplierMaterialId,
            @Param("name") String name);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    List<SupplierMaterialPurchaseSpec> findByFactoryIdAndSupplierMaterialIdAndActiveTrueOrderByCreatedAtAsc(
            String factoryId, String supplierMaterialId);
}
