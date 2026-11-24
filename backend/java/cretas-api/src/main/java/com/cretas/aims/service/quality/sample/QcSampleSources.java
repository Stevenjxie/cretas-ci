package com.cretas.aims.service.quality.sample;

import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.entity.MaterialConsumption;
import com.cretas.aims.entity.ProcessingStageRecord;
import com.cretas.aims.entity.ProductType;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.ProductionReport;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.SemiFinishedInventoryTransaction;
import com.cretas.aims.entity.enums.ProductionBatchStatus;
import com.cretas.aims.entity.foodsafety.FoodSample;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.entity.quality.QcSampleConsumption.SampleType;
import com.cretas.aims.entity.quality.QcSampleConsumption.StockType;
import com.cretas.aims.entity.quality.SemiQcHoldLot;
import com.cretas.aims.entity.quality.firstarticle.FirstArticleInspection;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProcessingStageRecordRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import com.cretas.aims.repository.SemiFinishedInventoryTransactionRepository;
import com.cretas.aims.repository.foodsafety.FoodSampleRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.repository.quality.firstarticle.FirstArticleInspectionRepository;
import com.cretas.aims.service.lineage.LineageEdgeRecorder;
import com.cretas.aims.service.quality.PlanGoodsOwnership;
import com.cretas.aims.service.quality.release.MaterialQcRejectionGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 抽样来源: 检验记录 → 本厂哪些库存批次可以认作样品来源。
 *
 * <p>只认查得到的业务关系 (消耗记录 / 在制批次来源 / 报工入账流水 / 血缘边 / 检验单自带的原料批次),
 * ⛔ 不按品名、批号或时间猜。认不出来源的检验记录没有候选, 登记会被拒绝。
 */
@Component
@RequiredArgsConstructor
public class QcSampleSources {

    static final String CODE_SOURCE_NOT_FOUND = "QC_SAMPLE_SOURCE_NOT_FOUND";

    private final ProcessingStageRecordRepository stageRepository;
    private final QualityInspectionRepository inspectionRepository;
    private final FirstArticleInspectionRepository firstArticleRepository;
    private final FoodSampleRepository foodSampleRepository;
    private final ProductionBatchRepository productionBatchRepository;
    private final MaterialBatchRepository materialBatchRepository;
    private final MaterialConsumptionRepository consumptionRepository;
    private final SemiFinishedInventoryRepository semiRepository;
    private final SemiFinishedInventoryTransactionRepository semiTransactionRepository;
    private final ProductionReportRepository reportRepository;
    private final FinishedGoodsBatchRepository finishedGoodsRepository;
    private final BatchLineageEdgeRepository lineageRepository;
    private final RawMaterialTypeRepository materialTypeRepository;
    private final ProductTypeRepository productTypeRepository;

    /** 一条检验记录。productionBatchId 可空 (原料留样)。 */
    public record Source(SampleType type, String recordId, Long productionBatchId, String productionPlanId,
                         String productTypeId, String materialBatchId, String batchNumber, String productName) {}

    /** 与检验记录有关系的库存批次 id。 */
    public record Related(Set<String> materialBatchIds, Set<Long> semiIds, Set<String> finishedGoodsIds) {
        boolean contains(StockType type, String stockId) {
            return switch (type) {
                case MATERIAL_BATCH -> materialBatchIds.contains(stockId);
                case SEMI_FINISHED -> semiIds.stream().anyMatch(id -> String.valueOf(id).equals(stockId));
                case FINISHED_GOODS -> finishedGoodsIds.contains(stockId);
            };
        }
    }

    Source resolve(String factoryId, SampleType type, String recordId) {
        return switch (type) {
            case INSPECTION, QUALITY_CHECK, METAL_DETECTION, WEIGHT_CHECK -> {
                ProcessingStageRecord stage = stageRepository.findById(longId(recordId))
                        .filter(s -> factoryId.equals(s.getFactoryId()) && s.getDeletedAt() == null
                                && s.getStageType() != null && s.getStageType().name().equals(type.name()))
                        .orElseThrow(() -> notFound("检验环节记录"));
                yield fromBatch(factoryId, type, recordId, stage.getProductionBatchId(), null);
            }
            case QUALITY_INSPECTION -> {
                QualityInspection inspection = inspectionRepository.findById(recordId)
                        .filter(i -> factoryId.equals(i.getFactoryId()))
                        .orElseThrow(() -> notFound("质检单"));
                if (inspection.getInspectionMode() != QualityInspection.InspectionMode.SAMPLING) {
                    throw new BusinessException(409, "只有抽检的质检单才登记抽样")
                            .withCode("QC_SAMPLE_NOT_SAMPLING")
                            .withHint("全检不取走样品；抽检请把质检单的检验方式选为抽检");
                }
                yield fromBatch(factoryId, type, recordId, inspection.getProductionBatchId(),
                        inspection.getMaterialBatchId());
            }
            case FIRST_ARTICLE -> {
                FirstArticleInspection inspection = firstArticleRepository
                        .findByFactoryIdAndId(factoryId, longId(recordId))
                        .filter(i -> i.getVoidedAt() == null)
                        .orElseThrow(() -> notFound("首件检验单"));
                yield fromBatch(factoryId, type, recordId, inspection.getProductionBatchId(), null);
            }
            case FOOD_SAMPLE -> {
                FoodSample sample = foodSampleRepository.findById(longId(recordId))
                        .filter(s -> factoryId.equals(s.getFactoryId()))
                        .orElseThrow(() -> notFound("留样记录"));
                yield fromBatch(factoryId, type, recordId, null, sample.getMaterialBatchId());
            }
        };
    }

    Related related(String factoryId, Source source) {
        Set<String> materials = new LinkedHashSet<>();
        Set<Long> semis = new LinkedHashSet<>();
        Set<String> goods = new LinkedHashSet<>();
        if (source.materialBatchId() != null) {
            materials.add(source.materialBatchId());
        }
        Long batchId = source.productionBatchId();
        if (batchId == null || source.type() == SampleType.FOOD_SAMPLE) {
            return new Related(materials, semis, goods);   // 留样登记时已指定批次, 只认那一批
        }
        for (MaterialConsumption row : consumptionRepository.findByProductionBatchIdAndFactoryId(batchId, factoryId)) {
            if (row.getBatchId() != null && row.getQuantity() != null && row.getQuantity().signum() > 0) {
                materials.add(row.getBatchId());
            }
        }
        for (MaterialBatch wip : materialBatchRepository.findWipBatchesByFactoryIdAndSourceDocIdIn(
                factoryId, List.of(String.valueOf(batchId)))) {
            materials.add(wip.getId());
        }
        for (SemiFinishedInventory row : semiRepository.findByFactoryIdAndBatchIdAndDeletedAtIsNull(factoryId, batchId)) {
            semis.add(row.getId());
        }
        for (ProductionReport report : reportRepository.findYieldReportsByBatch(factoryId, batchId)) {
            for (SemiFinishedInventoryTransaction txn
                    : semiTransactionRepository.findByFactoryIdAndReportId(factoryId, report.getId())) {
                if (SemiFinishedInventoryTransaction.TxnType.IN.equals(txn.getTxnType())) {
                    semis.add(txn.getSemiFinishedId());
                }
            }
        }
        goods.addAll(finishedGoodsOf(factoryId, batchId, source.productionPlanId()));
        return new Related(materials, semis, goods);
    }

    /** 待检分笔属于别的生产批次 ⇒ 不是这次检验的样品。分笔没记批次的 (逐道录入) 不拦。 */
    static boolean lotBelongsTo(SemiQcHoldLot lot, Source source) {
        return lot.getProductionBatchId() == null || Objects.equals(lot.getProductionBatchId(), source.productionBatchId());
    }

    String itemName(String factoryId, MaterialBatch batch) {
        if (batch.getMaterialTypeId() != null) {
            return materialTypeRepository.findByIdAndFactoryId(batch.getMaterialTypeId(), factoryId)
                    .map(type -> type.getName()).orElse(null);
        }
        return productName(factoryId, batch.getProductTypeId());
    }

    String productName(String factoryId, String productTypeId) {
        return productTypeId == null ? null : productTypeRepository.findByIdAndFactoryId(productTypeId, factoryId)
                .map(ProductType::getName).orElse(null);
    }

    private Source fromBatch(String factoryId, SampleType type, String recordId, Long productionBatchId,
                             String materialBatchId) {
        MaterialBatch material = null;
        if (materialBatchId != null && !materialBatchId.isBlank()) {
            material = materialBatchRepository.findByIdAndFactoryId(materialBatchId, factoryId)
                    .orElseThrow(() -> notFound("检验记录关联的原料批次"));
        }
        Long batchId = productionBatchId;
        if (batchId == null && MaterialQcRejectionGuard.isWipBatch(material)) {
            batchId = longId(material.getSourceDocId());
        }
        ProductionBatch batch = null;
        if (batchId != null) {
            batch = productionBatchRepository.findByIdAndFactoryId(batchId, factoryId)
                    .orElseThrow(() -> notFound("检验记录所在的生产批次"));
        }
        return new Source(type, recordId, batchId,
                batch == null ? null : batch.getProductionPlanId(),
                batch != null ? batch.getProductTypeId() : material == null ? null : material.getProductTypeId(),
                material == null ? null : material.getId(),
                batch != null ? batch.getBatchNumber() : material == null ? null : material.getBatchNumber(),
                batch != null ? batch.getProductName() : material == null ? null : itemName(factoryId, material));
    }

    private Set<String> finishedGoodsOf(String factoryId, Long batchId, String planId) {
        Set<String> result = new LinkedHashSet<>();
        for (BatchLineageEdge edge : lineageRepository.findByFactoryIdAndSourceIdAndSourceType(
                factoryId, String.valueOf(batchId), LineageEdgeRecorder.NODE_PRODUCTION_BATCH)) {
            if (LineageEdgeRecorder.EDGE_PRODUCTION_TO_FINISHED.equals(edge.getEdgeType())
                    && LineageEdgeRecorder.NODE_FINISHED_BATCH.equals(edge.getTargetType())) {
                result.add(edge.getTargetId());
            }
        }
        if (planId == null) {
            return result;
        }
        List<FinishedGoodsBatch> goods = finishedGoodsRepository
                .findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(factoryId, planId).stream()
                .filter(g -> !FinishedGoodsBatch.Status.REVERSED.equals(g.getStatus()))
                .toList();
        if (goods.isEmpty()) {
            return result;
        }
        List<ProductionBatch> planBatches = new ArrayList<>(
                productionBatchRepository.findByFactoryIdAndProductionPlanId(factoryId, planId));
        planBatches.removeIf(b -> b.getStatus() == ProductionBatchStatus.CANCELLED);
        PlanGoodsOwnership.Ownership ownership =
                PlanGoodsOwnership.attribute(lineageRepository, factoryId, goods, planBatches);
        for (Map.Entry<String, Set<Long>> owner : ownership.byGoods().entrySet()) {
            if (owner.getValue().contains(batchId)) {
                result.add(owner.getKey());
            }
        }
        return result;
    }

    private static Long longId(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            throw notFound("检验记录");
        }
    }

    private static BusinessException notFound(String what) {
        return new BusinessException(404, what + "不存在或不属于当前工厂")
                .withCode(CODE_SOURCE_NOT_FOUND)
                .withHint("请刷新检验记录后重新选择");
    }
}
