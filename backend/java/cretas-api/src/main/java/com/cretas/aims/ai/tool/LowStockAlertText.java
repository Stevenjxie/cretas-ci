package com.cretas.aims.ai.tool;

import com.cretas.aims.service.MaterialBatchService.LowStockAssessment;
import com.cretas.aims.service.MaterialBatchService.UnconfiguredMaterial;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Renders the same inventory assessment for each low-stock reply. */
public final class LowStockAlertText {
    private static final int MAX_MISSING_THRESHOLD_ITEMS = 10;

    private LowStockAlertText() {}

    public static String message(LowStockAssessment assessment, Map<String, Object> data) {
        return message(assessment, data, "共有 %d 种原材料库存低于安全水平。".formatted(assessment.warnings().size()));
    }

    public static String message(LowStockAssessment assessment, Map<String, Object> data, String warningMessage) {
        String source = "来源：当前可见原料库存与安全库存设置，快照 " + java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        data.put("stockSource", source);
        return describe(assessment, data, warningMessage) + "\n" + source;
    }

    private static String describe(LowStockAssessment assessment, Map<String, Object> data, String warningMessage) {
        var missing = assessment.missingThresholds();
        int missingCount = missing.size();
        var preview = List.copyOf(missing.subList(0, Math.min(missingCount, MAX_MISSING_THRESHOLD_ITEMS)));
        data.put("missingThresholds", preview);
        data.put("missingThresholdCount", missingCount);
        int visibleCount = assessment.visibleMaterialCount();
        if (visibleCount == 0) {
            return "当前可见范围内没有原材料，无法判断库存是否充足。";
        }

        String summary = assessment.warnings().isEmpty()
                ? "已设置安全库存的原材料暂无低库存预警项。"
                : warningMessage;
        if (missing.isEmpty()) {
            return assessment.warnings().isEmpty()
                    ? "当前可见原材料库存均达到安全库存，暂无低库存预警项。"
                    : summary;
        }

        String names = preview.stream()
                .map(LowStockAlertText::materialLabel)
                .collect(Collectors.joining("、"));
        if (missingCount > preview.size()) {
            names += "等 %d 种".formatted(missingCount);
        }
        boolean allMissing = missingCount == visibleCount;
        String notice = "%d 种物料%s，无法判断这些物料的库存是否充足：%s"
                .formatted(missingCount, allMissing ? "均未设置安全库存" : "未设安全库存", names);
        data.put("thresholdNotice", notice);
        return allMissing ? notice : summary + "\n" + notice;
    }

    private static String materialLabel(UnconfiguredMaterial material) {
        String name = material.materialName();
        return name == null || name.isBlank() ? material.materialTypeId() : name;
    }
}
