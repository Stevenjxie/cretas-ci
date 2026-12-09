package com.cretas.aims.ai.tool.impl.report;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Filters a whole-scope report tool cannot apply. They are declared in the tool schema so the
 * model's parameter extraction surfaces them, and the tool then refuses instead of answering
 * with an unfiltered figure. The decision is made on extracted parameters only.
 *
 * <p>Every tool that declares these must also turn on optional extraction
 * ({@link ReportToolSchemas#withOptionalExtraction}): without it the dispatcher never asks the
 * model for optional parameters and the refusal cannot run on the stream path.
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
            OTHER, "用户原话里明确说出的、会把统计范围缩小到一部分数据的其他条件，照抄原文（如地区、业务员、仓库、某张订单）；"
                    + "没有就省略本参数，不要填“无”。以下都不是筛选条件，不要填："
                    + "全厂、本厂、整体、全部、合计；时间和期间（本月、上月、11月、今年、本季度）；"
                    + "指标（毛利、毛利率、销售额、收入、成本、利润）；"
                    + "统计口径和数据来源（已发货、发货口径、按发货、按订单明细、按上传的财务表、上传的销售表、含税、不含税、未税）。"
                    + "例如“按上传的财务表算本月毛利”“本月已发货的毛利”“按订单明细算上月毛利率”都没有筛选条件，应省略本参数。"
                    + "此工具不能按其他条件筛选，传入后会明确拒绝");

    /** Values a model may write to say "no filter". They are not a filter request. */
    private static final java.util.Set<String> NO_FILTER_VALUES = java.util.Set.of(
            "无", "没有", "不限", "未指定", "全厂", "本厂", "整体", "全部", "合计",
            "none", "null", "n/a", "na", "all", "-");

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

    /** True when extraction produced a real value (not blank, not a "no filter" placeholder) for any refused filter. */
    static boolean requested(Map<String, Object> params, List<String> refused) {
        if (params == null) return false;
        for (String key : refused) {
            Object value = params.get(key);
            if (value == null) continue;
            String text = value.toString().trim().toLowerCase(java.util.Locale.ROOT);
            if (!text.isEmpty() && !NO_FILTER_VALUES.contains(text)) return true;
        }
        return false;
    }

    /**
     * For a tool that does answer by product but not by channel, customer or anything else: the product
     * selectors stay the tool's own parameters and only the remaining filters are declared and refused.
     */
    static List<String> exceptProduct() {
        return List.of(CHANNEL, "customerId", "customerName", OTHER);
    }

    /** As {@link #withDeclared(Map, List)}, with extra guidance appended to the otherFilter description. */
    static Map<String, Object> withDeclared(Map<String, Object> supported, List<String> refused, String otherFilterNote) {
        Map<String, Object> properties = withDeclared(supported, refused);
        if (refused.contains(OTHER)) {
            properties.put(OTHER, Map.of("type", "string", "description", DESCRIPTIONS.get(OTHER) + "。" + otherFilterNote));
        }
        return properties;
    }

    static List<String> all() {
        List<String> keys = new java.util.ArrayList<>();
        keys.add(CHANNEL);
        keys.addAll(ENTITY);
        keys.add(OTHER);
        return List.copyOf(keys);
    }
}
