package com.cretas.aims.service.execution;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 读工具新路径的首批工具 (ARCH-LLM-TOOLS-P2): 工具名 → 绑定的意图码。
 *
 * <p>入选条件 (缺一不进): 只读; 已有 B567 读权限声明 (工具级, 见 {@code ToolReadPermissionRegistry});
 * 「说了条件却查宽了」已修或本来就按条件失败 (P0-3); 没有字段级敏感声明 (金额 / 成本 / 单价 / 应收)。
 * 一致性由 {@code ReadToolPathContractTest} 对真实工具类逐个核。
 *
 * <p>执行仍按绑定意图走旧的统一入口, 所以这里必须写明意图码; 运行时意图不在用 / 绑定的工具对不上 = 该工具不给模型看。
 */
final class ReadToolPathCatalog {

    private ReadToolPathCatalog() {
    }

    static final Map<String, String> FIRST_BATCH;

    static {
        Map<String, String> batch = new LinkedHashMap<>();
        batch.put("production_batch_count", "PRODUCTION_BATCH_COUNT_QUERY");
        batch.put("material_batch_query", "MATERIAL_BATCH_QUERY");
        batch.put("material_low_stock_alert", "MATERIAL_LOW_STOCK_ALERT");
        batch.put("quality_stats_query", "QUALITY_STATS");
        batch.put("customer_search", "CUSTOMER_SEARCH");
        FIRST_BATCH = Collections.unmodifiableMap(batch);
    }

    static boolean contains(String toolName) {
        return toolName != null && FIRST_BATCH.containsKey(toolName);
    }
}
