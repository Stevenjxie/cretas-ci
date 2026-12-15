package com.cretas.aims.repository;

import com.cretas.aims.entity.ProductionLineCapacityConfig;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface ProductionLineCapacityConfigRepository extends JpaRepository<ProductionLineCapacityConfig, Long> {

    // Strictly newer only: a legacy tie must still reach the scheduler's ambiguity check.
    String NO_NEWER_AT = """
             and not exists (select n.id from ProductionLineCapacityConfig n
                 where n.factoryId = c.factoryId and n.productionLineId = c.productionLineId
                   and n.deletedAt is null
                   and (n.productTypeId = c.productTypeId or (n.productTypeId is null and c.productTypeId is null))
                   and n.effectiveFrom > c.effectiveFrom and n.effectiveFrom <= :at)
            """;

    @Query("select c from ProductionLineCapacityConfig c where c.factoryId = :factoryId "
            + NO_NEWER_AT + " order by c.productionLineId, c.productTypeId, c.effectiveFrom")
    List<ProductionLineCapacityConfig> findCurrentAndUpcoming(@Param("factoryId") String factoryId,
                                                              @Param("at") LocalDateTime at);

    /** 本厂对该产品生效的产能行: 产品专用行 + 通用行 (product_type_id 为空), 已生效的。 */
    @Query("select c from ProductionLineCapacityConfig c where c.factoryId = :factoryId"
            + " and (c.productTypeId = :productTypeId or c.productTypeId is null)"
            + " and c.effectiveFrom <= :at " + NO_NEWER_AT)
    List<ProductionLineCapacityConfig> findEffectiveForProduct(@Param("factoryId") String factoryId,
                                                              @Param("productTypeId") String productTypeId,
                                                              @Param("at") LocalDateTime at);

    List<ProductionLineCapacityConfig> findByFactoryId(String factoryId);

    Optional<ProductionLineCapacityConfig> findByIdAndFactoryId(Long id, String factoryId);

    boolean existsByFactoryIdAndProductionLineIdAndProductTypeIdAndEffectiveFrom(
            String factoryId, String productionLineId, String productTypeId, LocalDateTime effectiveFrom);

    List<ProductionLineCapacityConfig> findByFactoryIdAndProductionLineIdAndProductTypeIdAndEffectiveFromLessThanEqual(
            String factoryId, String productionLineId, String productTypeId, LocalDateTime at);

    default Optional<ProductionLineCapacityConfig> findByFactoryIdAndProductionLineIdAndProductTypeId(
            String factoryId, String productionLineId, String productTypeId) {
        return findEffectiveForProduct(factoryId, productTypeId, LocalDateTime.now()).stream()
                .filter(c -> productionLineId.equals(c.getProductionLineId())
                        && java.util.Objects.equals(productTypeId, c.getProductTypeId()))
                .findFirst();
    }
}
