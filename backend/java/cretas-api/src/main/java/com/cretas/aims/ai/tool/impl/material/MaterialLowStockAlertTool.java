package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.service.MaterialBatchService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.*;

/**
 * 低库存预警工具
 *
 * 查询当前工厂所有低于安全库存水平的原材料。
 * 返回包含原材料类型、当前库存量、安全库存量、缺口数量等关键信息。
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-07
 */
@Slf4j
@Component
public class MaterialLowStockAlertTool extends AbstractBusinessTool {

    @Autowired
    private MaterialBatchService materialBatchService;

    /** 复合问法「库存快不够了？有没有快过期的？」第二问的触发词; 同样的临期口径见 MaterialExpiringAlertTool (默认 7 天)。 */
    private static final java.util.regex.Pattern EXPIRY_WORDS =
            java.util.regex.Pattern.compile("过期|临期|保质期|到期");
    private static final int EXPIRING_DAYS = 7;

    @Override
    public String getToolName() {
        return "material_low_stock_alert";
    }

    @Override
    public String getDescription() {
        return "查询低库存预警。返回所有低于安全库存水平的原材料列表，包括原材料名称、" +
                "当前库存量、安全库存量、缺口数量等。适用于采购计划制定、库存补货提醒、" +
                "供应链管理等场景。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        // 无参数
        Map<String, Object> properties = new HashMap<>();
        schema.put("properties", properties);

        // 无必需字段
        schema.put("required", Collections.emptyList());

        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        // 无必需参数
        return Collections.emptyList();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params, Map<String, Object> context) throws Exception {
        log.info("查询低库存预警: factoryId={}", factoryId);

        var assessment = materialBatchService.assessLowStock(factoryId);
        List<Map<String, Object>> lowStockWarnings = assessment.warnings();
        List<MaterialBatchService.UnconfiguredMaterial> missing = assessment.missingThresholds();

        Map<String, Object> result = new HashMap<>();
        result.put("total", lowStockWarnings.size());
        result.put("warnings", formatWarnings(lowStockWarnings));
        result.put("missingThresholds", missing);

        String message;
        if (!lowStockWarnings.isEmpty()) {
            message = String.format("共有 %d 种原材料库存低于安全水平", lowStockWarnings.size());
        } else if (assessment.visibleMaterialCount() == 0) {
            message = "当前可见范围内没有原材料，无法判断库存是否充足";
        } else if (missing.isEmpty()) {
            message = "当前可见原材料库存均达到安全库存，暂无低库存预警项";
        } else {
            message = "已设置安全库存的原材料暂无低库存预警项";
        }
        if (!missing.isEmpty()) {
            String names = String.join("、", missing.stream()
                    .map(material -> material.materialName() == null || material.materialName().isBlank()
                            ? material.materialTypeId() : material.materialName())
                    .toList());
            result.put("thresholdNotice", String.format("%d 种物料未设安全库存，无法判断这些物料的库存是否充足：%s", missing.size(), names));
        }
        result.put("message", result.containsKey("thresholdNotice") ? message + "。\n" + result.get("thresholdNotice") : message + "。");

        // 同一句话里还问了「快过期」: 同步给出临期批次 (与 material_expiring_alert 同一服务、同一 7 天口径)
        Object said = params.get("originalUserInput") != null ? params.get("originalUserInput") : params.get("userInput");
        if (said instanceof String text && EXPIRY_WORDS.matcher(text).find()) {
            List<Map<String, Object>> expiring = new ArrayList<>();
            for (var batch : materialBatchService.getExpiringBatches(factoryId, EXPIRING_DAYS)) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("batchNumber", batch.getBatchNumber());
                row.put("materialName", batch.getMaterialName());
                row.put("expireDate", batch.getExpireDate() != null ? batch.getExpireDate().toString() : null);
                row.put("remainingDays", batch.getRemainingDays());
                row.put("currentQuantity", batch.getCurrentQuantity());
                row.put("unit", batch.getUnit());
                expiring.add(row);
            }
            expiring.sort(Comparator.comparing(r -> (Integer) r.get("remainingDays"), Comparator.nullsLast(Comparator.naturalOrder())));
            result.put("expiringBatches", expiring);
            result.put("expiringWarningDays", EXPIRING_DAYS);
        }
        return result;
    }

    /**
     * 格式化预警数据（确保字段顺序和格式一致）
     */
    private List<Map<String, Object>> formatWarnings(List<Map<String, Object>> warnings) {
        List<Map<String, Object>> formatted = new ArrayList<>();

        for (Map<String, Object> warning : warnings) {
            Map<String, Object> item = new LinkedHashMap<>();

            // 原材料信息
            item.put("materialTypeId", warning.get("materialTypeId"));
            item.put("materialName", warning.get("materialName"));
            item.put("materialCode", warning.get("materialCode"));
            item.put("category", warning.get("category"));

            // 库存信息
            item.put("currentStock", warning.get("currentStock"));
            item.put("safetyStock", warning.get("safetyStock"));
            item.put("unit", warning.get("unit"));

            // 缺口信息
            Object currentStock = warning.get("currentStock");
            Object safetyStock = warning.get("safetyStock");
            if (currentStock instanceof Number && safetyStock instanceof Number) {
                double current = ((Number) currentStock).doubleValue();
                double safety = ((Number) safetyStock).doubleValue();
                double gap = safety - current;
                item.put("gap", gap > 0 ? gap : 0);
                // 计算库存占比
                if (safety > 0) {
                    double ratio = (current / safety) * 100;
                    item.put("stockRatio", String.format("%.1f%%", ratio));
                }
            }

            // 预警级别（可选，如果服务返回了的话）
            if (warning.containsKey("warningLevel")) {
                item.put("warningLevel", warning.get("warningLevel"));
            }

            // 供应商信息（如果有）
            if (warning.containsKey("preferredSupplier")) {
                item.put("preferredSupplier", warning.get("preferredSupplier"));
            }

            formatted.add(item);
        }

        return formatted;
    }

    /** spec §8.2 只读查询, 无副作用 */
    @Override
    public AccessMode getAccessMode() {
        return AccessMode.READ;
    }

    /**
     * S6 gated-data rule (2026-10-29): the AI / Skill path admits exactly who the direct API admits
     * for the same data; pinned by GatedDataToolAiPathPermissionTest.
     */
    @Override
    public java.util.Set<String> getRequiredPermissions() {
        return java.util.Set.of("inventory:read", "inventory:read_write", "warehouse:read", "warehouse:read_write");
    }
}
