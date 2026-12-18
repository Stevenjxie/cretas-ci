package com.cretas.aims.service.quality;

import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.QualityInspection.InspectionObjectType;
import com.cretas.aims.entity.QualityInspection.InspectionStage;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.QualityCheckItemRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.repository.inventory.SalesDeliveryRecordRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class InspectionStageService {
    public static final String UNASSIGNED = "UNASSIGNED";

    private final ProductionBatchRepository productionBatches;
    private final MaterialBatchRepository materialBatches;
    private final FinishedGoodsBatchRepository finishedGoods;
    private final SalesDeliveryRecordRepository deliveries;
    private final QualityCheckItemRepository checkItems;

    public record InspectionObject(InspectionObjectType type, String id, String number) {
        public void applyTo(QualityInspection inspection, InspectionStage stage) {
            inspection.setInspectionStage(stage);
            inspection.setInspectionObjectType(type);
            inspection.setInspectionObjectId(id);
            inspection.setInspectionObjectNumber(number);
        }
    }

    public static InspectionStage parseStage(Object value) {
        return parse(InspectionStage.class, value, "stage");
    }

    public InspectionObject findByNumber(String factoryId, String rawType, String rawNumber) {
        InspectionObjectType type = parse(InspectionObjectType.class, rawType, "object");
        String number = value(rawNumber);
        Optional<InspectionObject> found = switch (type) {
            case PRODUCTION_BATCH -> productionBatches.findByFactoryIdAndBatchNumber(factoryId, number)
                    .map(InspectionStageService::productionObject);
            case MATERIAL_BATCH -> {
                var matches = findMaterialBatchesByNumber(factoryId, number);
                if (matches.size() > 1) {
                    throw invalid("duplicateMaterialBatch", "QUALITY_INSPECTION_DUPLICATE_MATERIAL_BATCH");
                }
                yield Optional.of(matches.get(0));
            }
            case FINISHED_GOODS_BATCH -> finishedGoods.findByFactoryIdAndBatchNumber(factoryId, number)
                    .map(row -> new InspectionObject(type, row.getId(), row.getBatchNumber()));
            case SALES_DELIVERY -> deliveries.findByFactoryIdAndDeliveryNumber(factoryId, number)
                    .map(row -> new InspectionObject(type, row.getId(), row.getDeliveryNumber()));
        };
        return found.filter(row -> row.number() != null && !row.number().isBlank())
                .orElseThrow(() -> invalid("object"));
    }

    public List<InspectionObject> findMaterialBatchesByNumber(String factoryId, String rawNumber) {
        String number = value(rawNumber);
        if (number.isEmpty()) throw invalid("object");
        var matches = materialBatches.findAllByFactoryIdAndBatchNumberOrderById(factoryId, number);
        if (matches.isEmpty()) throw invalid("object");
        return matches.stream()
                .map(row -> new InspectionObject(InspectionObjectType.MATERIAL_BATCH, row.getId(), row.getBatchNumber()))
                .toList();
    }

    /** 返回质检新建表的可选关联对象，按工厂隔离且最多返回最近 100 条。 */
    public List<InspectionObject> findCandidates(String factoryId, String rawStage, String rawType, String rawKeyword) {
        InspectionStage stage = parseStage(rawStage);
        InspectionObjectType type = parse(InspectionObjectType.class, rawType, "object");
        if (!accepts(stage, type)) throw invalid("object");
        String keyword = value(rawKeyword);
        var page = PageRequest.of(0, 100, Sort.by(Sort.Direction.DESC, "createdAt"));
        return switch (type) {
            case PRODUCTION_BATCH -> (keyword.isEmpty() ? productionBatches.findByFactoryId(factoryId, page)
                    : productionBatches.findByFactoryIdAndBatchNumberContainingIgnoreCase(factoryId, keyword, page)).stream()
                    .map(InspectionStageService::productionObject).toList();
            case MATERIAL_BATCH -> (keyword.isEmpty() ? materialBatches.findByFactoryId(factoryId, page)
                    : materialBatches.findByFactoryIdAndBatchNumberContainingIgnoreCase(factoryId, keyword, page)).stream()
                    .map(row -> new InspectionObject(type, row.getId(), row.getBatchNumber())).toList();
            case FINISHED_GOODS_BATCH -> (keyword.isEmpty() ? finishedGoods.findByFactoryIdOrderByCreatedAtDesc(factoryId, page)
                    : finishedGoods.findByFactoryIdAndBatchNumberContainingIgnoreCaseOrderByCreatedAtDesc(factoryId, keyword, page)).stream()
                    .map(row -> new InspectionObject(type, row.getId(), row.getBatchNumber())).toList();
            case SALES_DELIVERY -> (keyword.isEmpty() ? deliveries.findByFactoryIdOrderByCreatedAtDesc(factoryId, page)
                    : deliveries.findByFactoryIdAndDeliveryNumberContainingIgnoreCaseOrderByCreatedAtDesc(factoryId, keyword, page)).stream()
                    .map(row -> new InspectionObject(type, row.getId(), row.getDeliveryNumber())).toList();
        };
    }

    public InspectionObject resolve(String factoryId, InspectionStage stage, Object rawType, Object rawId) {
        InspectionObjectType type = parse(InspectionObjectType.class, rawType, "object");
        if (!accepts(stage, type)) throw invalid("object");
        String id = value(rawId);
        Optional<InspectionObject> found = switch (type) {
            case PRODUCTION_BATCH -> productionById(factoryId, id).map(InspectionStageService::productionObject);
            case MATERIAL_BATCH -> materialBatches.findByIdAndFactoryId(id, factoryId)
                    .map(row -> new InspectionObject(type, row.getId(), row.getBatchNumber()));
            case FINISHED_GOODS_BATCH -> finishedGoods.findByFactoryIdAndIdIn(factoryId, List.of(id))
                    .stream().findFirst().map(row -> new InspectionObject(type, row.getId(), row.getBatchNumber()));
            case SALES_DELIVERY -> deliveries.findByIdAndFactoryId(id, factoryId)
                    .map(row -> new InspectionObject(type, row.getId(), row.getDeliveryNumber()));
        };
        return found.filter(row -> row.number() != null && !row.number().isBlank())
                .orElseThrow(() -> invalid("object"));
    }

    public static InspectionObject productionObject(ProductionBatch batch) {
        if (batch.getBatchNumber() == null || batch.getBatchNumber().isBlank()) throw invalid("object");
        return new InspectionObject(InspectionObjectType.PRODUCTION_BATCH, batch.getId().toString(), batch.getBatchNumber());
    }

    public static void applyProductionSelection(QualityInspection inspection, ProductionBatch batch,
                                                Object stage, Object type, Object id) {
        if (stage == null && type == null && id == null) return;
        if (parseStage(stage) != InspectionStage.IN_PROCESS) throw invalid("stage");
        InspectionObject object = productionObject(batch);
        if (!object.type().name().equals(value(type)) || !object.id().equals(value(id))) {
            throw invalid("object");
        }
        object.applyTo(inspection, InspectionStage.IN_PROCESS);
    }

    private Optional<ProductionBatch> productionById(String factoryId, String id) {
        try {
            return productionBatches.findByIdAndFactoryId(Long.valueOf(id), factoryId);
        } catch (NumberFormatException e) {
            throw invalid("object");
        }
    }

    private static boolean accepts(InspectionStage stage, InspectionObjectType type) {
        return switch (stage) {
            case INCOMING -> type == InspectionObjectType.MATERIAL_BATCH;
            case IN_PROCESS -> type == InspectionObjectType.PRODUCTION_BATCH;
            case WAREHOUSE_IN -> type == InspectionObjectType.FINISHED_GOODS_BATCH;
            case OUTBOUND -> type == InspectionObjectType.SALES_DELIVERY;
            case OTHER -> type != InspectionObjectType.PRODUCTION_BATCH;
        };
    }

    public Map<String, Object> snapshot(String factoryId, Object rawItemId, Object rawVersion) {
        String id = value(rawItemId);
        var item = checkItems.lockFactoryItem(id, factoryId)
                .filter(row -> Boolean.TRUE.equals(row.getEnabled()))
                .orElseThrow(() -> invalid("standard"));
        if (item.getVersion() == null || !Objects.equals(item.getVersion().toString(), value(rawVersion))) {
            throw new BusinessException(409, ErrorMessages.text("inspectionStage.stale"))
                    .withCode("QUALITY_STANDARD_STALE")
                    .withHint(ErrorMessages.text("inspectionStage.staleHint"));
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("basis", "QUALITY_CHECK_ITEM");
        snapshot.put("itemId", item.getId());
        snapshot.put("itemCode", item.getItemCode());
        snapshot.put("itemVersion", item.getVersion());
        snapshot.put("label", item.getItemName());
        snapshot.put("valueType", item.getValueType());
        snapshot.put("standardReference", item.getStandardReference());
        snapshot.put("checkMethod", item.getCheckMethod());
        snapshot.put("standardValue", item.getStandardValue());
        snapshot.put("minValue", item.getMinValue());
        snapshot.put("maxValue", item.getMaxValue());
        snapshot.put("unit", item.getUnit());
        snapshot.put("tolerance", item.getTolerance());
        snapshot.put("samplingStrategy", item.getSamplingStrategy() == null ? null : item.getSamplingStrategy().name());
        snapshot.put("samplingRatio", item.getSamplingRatio());
        snapshot.put("minSampleSize", item.getMinSampleSize());
        snapshot.put("aqlLevel", item.getAqlLevel());
        return snapshot;
    }

    public static BusinessException invalid(String field) {
        return invalid(field, "QUALITY_INSPECTION_" + field.toUpperCase(java.util.Locale.ROOT) + "_INVALID");
    }

    public static BusinessException productionBatchRequiresProductionStage() {
        return invalid("productionBatchStage", "QUALITY_INSPECTION_PRODUCTION_BATCH_STAGE_REQUIRED");
    }

    private static BusinessException invalid(String field, String code) {
        String key = "inspectionStage." + field;
        return new BusinessException(400, ErrorMessages.text(key))
                .withCode(code)
                .withHint(ErrorMessages.text(key + "Hint"));
    }

    public static void requireProductionDisposition(QualityInspection inspection) {
        if (inspection.getInspectionStage() != null && inspection.getProductionBatchId() == null) {
            throw new BusinessException(409, ErrorMessages.text("inspectionStage.productionOnly"))
                    .withCode("QUALITY_INSPECTION_PRODUCTION_ONLY")
                    .withHint(ErrorMessages.text("inspectionStage.productionOnlyHint"));
        }
    }

    private static <T extends Enum<T>> T parse(Class<T> type, Object raw, String field) {
        try {
            return Enum.valueOf(type, value(raw));
        } catch (IllegalArgumentException e) {
            throw invalid(field);
        }
    }

    private static String value(Object raw) {
        return raw == null ? "" : raw.toString().trim();
    }
}
