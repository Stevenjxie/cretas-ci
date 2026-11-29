package com.cretas.aims.ai.tool;

import com.cretas.aims.service.MaterialBatchService.LowStockAssessment;
import com.cretas.aims.service.MaterialBatchService.UnconfiguredMaterial;

import java.util.Map;
import java.util.stream.Collectors;

/** Renders the same inventory assessment for each low-stock reply. */
public final class LowStockAlertText {
    private static final int MAX_MATERIAL_NAMES = 10;

    private LowStockAlertText() {}

    public static String message(LowStockAssessment assessment, Map<String, Object> data) {
        return message(assessment, data, "共有 %d 种原材料库存低于安全水平。".formatted(assessment.warnings().size()));
    }

    public static String message(LowStockAssessment assessment, Map<String, Object> data, String warningMessage) {
        var missing = assessment.missingThresholds();
        data.put("missingThresholds", missing);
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

        String names = missing.stream().limit(MAX_MATERIAL_NAMES)
                .map(LowStockAlertText::materialLabel)
                .collect(Collectors.joining("、"));
        if (missing.size() > MAX_MATERIAL_NAMES) {
            names += "等 %d 种".formatted(missing.size());
        }
        boolean allMissing = missing.size() == visibleCount;
        String notice = "%d 种物料%s，无法判断这些物料的库存是否充足：%s"
                .formatted(missing.size(), allMissing ? "均未设置安全库存" : "未设安全库存", names);
        data.put("thresholdNotice", notice);
        return allMissing ? notice : summary + "\n" + notice;
    }

    private static String materialLabel(UnconfiguredMaterial material) {
        String name = material.materialName();
        return name == null || name.isBlank() ? material.materialTypeId() : name;
    }
}
