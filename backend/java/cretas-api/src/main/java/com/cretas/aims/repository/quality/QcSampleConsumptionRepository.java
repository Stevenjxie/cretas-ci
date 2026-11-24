package com.cretas.aims.repository.quality;

import com.cretas.aims.entity.quality.QcSampleConsumption;
import com.cretas.aims.entity.quality.QcSampleConsumption.SampleType;
import com.cretas.aims.entity.quality.QcSampleConsumption.Status;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface QcSampleConsumptionRepository extends JpaRepository<QcSampleConsumption, Long> {

    Optional<QcSampleConsumption> findByFactoryIdAndRequestId(String factoryId, String requestId);

    @Query("SELECT c FROM QcSampleConsumption c WHERE c.factoryId = :factoryId AND c.sampleType = :sampleType "
            + "AND c.sourceRecordId = :sourceRecordId AND c.stockType = :stockType AND c.stockId = :stockId "
            + "AND c.status IN :statuses")
    Optional<QcSampleConsumption> findInStatus(@Param("factoryId") String factoryId,
                                               @Param("sampleType") SampleType sampleType,
                                               @Param("sourceRecordId") String sourceRecordId,
                                               @Param("stockType") StockType stockType,
                                               @Param("stockId") String stockId,
                                               @Param("statuses") Collection<Status> statuses);

    @Query("SELECT c FROM QcSampleConsumption c WHERE c.factoryId = :factoryId "
            + "AND c.sampleType IN :sampleTypes AND c.status IN :statuses "
            + "AND LOWER(c.stockBatchNumber) LIKE :batch ESCAPE '!' "
            + "AND (c.productTypeId IS NULL OR c.productTypeId NOT IN :excludedProducts) "
            + "AND (c.productionPlanId IS NULL OR c.productionPlanId NOT IN :excludedPlans) "
            + "ORDER BY c.registeredAt DESC, c.id DESC")
    Page<QcSampleConsumption> search(@Param("factoryId") String factoryId,
                                     @Param("sampleTypes") Collection<SampleType> sampleTypes,
                                     @Param("statuses") Collection<Status> statuses,
                                     @Param("batch") String batch,
                                     @Param("excludedProducts") Collection<String> excludedProducts,
                                     @Param("excludedPlans") Collection<String> excludedPlans,
                                     Pageable pageable);

    List<QcSampleConsumption> findByFactoryIdAndSampleTypeAndSourceRecordIdOrderByIdDesc(
            String factoryId, SampleType sampleType, String sourceRecordId);
}
