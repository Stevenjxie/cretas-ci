package com.cretas.aims.service.quality;

import com.cretas.aims.exception.BusinessException;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.Set;

/** Shared validation for quality sample amount and its optional unit. */
public final class QualitySampleRules {
    private static final Set<String> UNITS = Set.of("kg", "g", "mg", "t", "斤", "千克", "公斤", "克", "毫克", "吨",
            "ml", "l", "毫升", "升", "pcs", "pc", "piece", "个", "件", "只", "盒", "箱", "袋", "包", "瓶", "桶", "盘", "托", "份", "数量");
    private static final Set<String> COUNT_UNITS = Set.of("pcs", "pc", "piece", "个", "件", "只", "盒", "箱", "袋", "包", "瓶", "桶", "盘", "托", "份", "数量");
    private QualitySampleRules() { }

    public static String normalizeUnit(Object raw) {
        if (raw == null || raw.toString().isBlank()) return null;
        String unit = raw.toString().trim().toLowerCase(Locale.ROOT);
        if (!UNITS.contains(unit)) throw new BusinessException(400, "不支持的抽样量单位: " + raw).withHintTarget("sampleUnit");
        return unit;
    }

    public static void validateAmount(BigDecimal value, String field, String unit) {
        if (value == null || value.scale() > 2 || (unit != null && COUNT_UNITS.contains(unit) && value.stripTrailingZeros().scale() > 0)) {
            throw new BusinessException(400, "质检抽样量单位精度不合法").withHintTarget(field);
        }
    }
}
