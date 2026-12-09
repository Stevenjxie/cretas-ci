package com.cretas.aims.ai.tool.impl.material;

import com.cretas.aims.ai.tool.AbstractBusinessTool;
import com.cretas.aims.ai.tool.ToolParameterGroups;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.service.BatchConsumptionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Component
public class BatchConsumptionQueryTool extends AbstractBusinessTool {

    @Autowired
    private BatchConsumptionService batchConsumptionService;
    @Autowired
    private ProductionBatchRepository productionBatchRepository;

    @Override
    public String getToolName() {
        return "batch_consumption_query";
    }

    @Override
    public String getDescription() {
        return "查询生产批次的物料消耗明细和BOM达成率。当用户问'这批用了多少料'、'物料消耗情况'、'BOM达成率'时调用";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("batchNumber", Map.of("type", "string", "description", "生产批次号"));
        properties.put("batchId", Map.of("type", "integer", "description", "生产批次ID"));
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        // 批次号 / 批次 ID 二选一, 单个必填表达不了, 由 validateRequiredParams 判
        schema.put("required", List.of());
        // 没有必填项的只读工具默认不叫抽参模型, 原话里的批次号就到不了工具; 声明「至少给一个」组才会去抽
        schema.put(ToolParameterGroups.ANY_OF_KEY, List.of(List.of("batchNumber", "batchId")));
        return schema;
    }

    @Override
    protected List<String> getRequiredParameters() {
        return List.of(); // 至少需要 batchNumber 或 batchId 之一, 见 validateRequiredParams
    }

    /**
     * 批次号和批次 ID 一个都没给 ⇒ 报 batchNumber 缺失, 走基类标准的 NEED_MORE_INFO 追问。
     * 以前在 doExecute 里抛异常, 用户看到的是「参数验证失败」而不是一句追问 (12-09 F006 两次)。
     */
    @Override
    protected List<String> validateRequiredParams(Map<String, Object> params) {
        if (hasBatchReference(params)) {
            return new ArrayList<>();
        }
        return List.of("batchNumber");
    }

    private boolean hasBatchReference(Map<String, Object> params) {
        if (getLong(params, "batchId") != null) {
            return true;
        }
        String batchNumber = getString(params, "batchNumber");
        return batchNumber != null && !batchNumber.isBlank();
    }

    @Override
    protected Map<String, Object> doExecute(String factoryId, Map<String, Object> params,
                                            Map<String, Object> context) throws Exception {
        Long batchId = getLong(params, "batchId");
        if (batchId == null) {
            String batchNumber = getString(params, "batchNumber");
            if (batchNumber != null && !batchNumber.isBlank()) {
                batchId = productionBatchRepository.findByFactoryIdAndBatchNumber(factoryId, batchNumber)
                        .map(ProductionBatch::getId)
                        .orElseThrow(() -> new IllegalArgumentException("找不到批次: " + batchNumber));
            } else {
                // doExecute 被直接调用时的自保 (正常入口在 validateRequiredParams 就转成追问了)
                throw new IllegalArgumentException("物料消耗按生产批次查，请提供生产批次号");
            }
        }

        Map<String, Object> summary = batchConsumptionService.getConsumptionSummary(factoryId, batchId);
        return buildSimpleResult("查询成功", summary);
    }

    @Override
    protected String getParameterQuestion(String paramName) {
        return switch (paramName) {
            case "batchNumber" -> "物料消耗目前按生产批次查，请问要查哪个生产批次？说批次号就行。";
            default -> super.getParameterQuestion(paramName);
        };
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
        return java.util.Set.of("procurement:price:view", "production:read", "production:read_write");
    }
}
