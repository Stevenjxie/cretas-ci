package com.cretas.aims.ai.tool.impl.report;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Filters a whole-scope report tool cannot apply. They are declared in the tool schema so the
 * model's parameter extraction surfaces them, and the tool then refuses instead of answering
 * with an unfiltered figure. The decision is made on extracted parameters only.
 */
final class UnsupportedScopeFilters {

    static final String CHANNEL = "channel";
    static final String OTHER = "otherFilter";
    /** Customer and product selectors. */
    static final List<String> ENTITY = List.of("customerId", "customerName", "productId", "productName", "sku", "skuId");

    private static final Map<String, String> DESCRIPTIONS = Map.of(
            CHANNEL, "用户指定的销售渠道原文；没有指定时省略。此工具不能按渠道筛选，传入后会明确拒绝",
            "customerId", "用户指定的客户编号；没有指定时省略。此工具不能按客户筛选，传入后会明确拒绝",
            "customerName", "用户指定的客户名称；没有指定时省略。此工具不能按客户筛选，传入后会明确拒绝",
            "productId", "用户指定的产品编号；没有指定时省略。此工具不能按产品筛选，传入后会明确拒绝",
            "productName", "用户指定的产品名称；没有指定时省略。此工具不能按产品筛选，传入后会明确拒绝",
            "sku", "用户指定的 SKU；没有指定时省略。此工具不能按 SKU 筛选，传入后会明确拒绝",
            "skuId", "用户指定的 SKU 编号；没有指定时省略。此工具不能按 SKU 筛选，传入后会明确拒绝",
            OTHER, "用户指定的、除时间以外会缩小统计范围的其他条件原文（如地区、业务员、仓库、订单）；"
                    + "没有指定时省略，全厂、本厂、整体、全部不算筛选条件。此工具不能按这些条件筛选，传入后会明确拒绝");

    private UnsupportedScopeFilters() {
    }

    /** Supported properties followed by the declared-but-refused filters. */
    static Map<String, Object> withDeclared(Map<String, Object> supported, List<String> refused) {
        Map<String, Object> properties = new LinkedHashMap<>(supported);
        for (String key : refused) {
            properties.put(key, Map.of("type", "string", "description", DESCRIPTIONS.get(key)));
        }
        return properties;
    }

    /** True when extraction produced a non-blank value for any refused filter. */
    static boolean requested(Map<String, Object> params, List<String> refused) {
        if (params == null) return false;
        for (String key : refused) {
            Object value = params.get(key);
            if (value != null && !value.toString().isBlank()) return true;
        }
        return false;
    }

    static List<String> all() {
        List<String> keys = new java.util.ArrayList<>();
        keys.add(CHANNEL);
        keys.addAll(ENTITY);
        keys.add(OTHER);
        return List.copyOf(keys);
    }
}
