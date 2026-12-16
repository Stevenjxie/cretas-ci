package com.cretas.aims.service.canvas;

import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.canvas.ThresholdValueType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

/**
 * 给<b>本厂</b>写一条阈值 / 开关的值 —— 配置页的开关卡片与建厂 AI 落库共用的<b>同一个写入口</b>
 * (QC-HOLD-SCOPE-CONFIG-1201: 「配置页与 AI 配置走同一个 service 方法」)。
 *
 * <p>原先只在 {@code AssemblyThresholdWriter} 里 (建厂 AI 专用, 且挂在 factory-assembly 开关下);
 * 逻辑原样搬到这里, {@code AssemblyThresholdWriter} 改为委托本类, 行为不变:
 * <ul>
 *   <li>只写目标工厂的行, ⛔ 不改全局 '*' 默认行 (factoryId 为空或 '*' 直接 403);</li>
 *   <li>key 必须是登记过的 ({@link ThresholdKeyCatalog}), 开关类值必须是登记的代码 ({@link ThresholdKeys#validateSemantics});</li>
 *   <li>值类型取本厂行或全局行登记的类型, 没登记不猜 (409);</li>
 *   <li>写完失效本厂缓存。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class FactoryThresholdValueWriter {

    private final FactoryThresholdRepository rows;
    private final ThresholdResolverService resolver;

    public static int valueMaxLength(String key) {
        return ThresholdKeys.SALES_PERMISSION_AMOUNT_VIEW.equals(key) ? 512 : 100;
    }

    public void validate(String factoryId, String key, String value) {
        if (factoryId == null || factoryId.isBlank() || "*".equals(factoryId)) {
            throw new BusinessException(403, "建厂阈值必须限定到目标工厂，不能修改全局标准");
        }
        ThresholdKeyCatalog.validateAndCategorize(key);
        if (value == null || value.isBlank() || value.length() > valueMaxLength(key)) {
            throw new BusinessException(400, "阈值必须填写，且不能超过" + valueMaxLength(key) + "字")
                    .withHint("请填写一个不超过 " + valueMaxLength(key) + " 字的值后再保存")
                    .withSeverity("warning")
                    .withHintTarget(key);
        }
        validateValue(key, value, valueType(factoryId, key), key);
    }

    /**
     * 一个值能不能写进 key 这一行: 开关类只认登记的代码 ({@link ThresholdKeys#validateSemantics}), 数字类要能按登记类型解析。
     * <b>所有</b>改阈值值的入口共用这一道 (配置页开关卡片 / 建厂 AI 经 {@link #upsert}; 通用阈值页的新建、改值、改默认值、
     * 按类别重置直接调本方法 —— F1 审查 F-4: 以前通用页改默认值不校验, 重置会把非法默认值写回)。
     * 400 带 hint 与 hintTarget (F-3)。
     *
     * @param field 前端要高亮的字段名
     */
    public static void validateValue(String key, String value, ThresholdValueType type, String field) {
        if (value == null) {
            return;
        }
        String semantic = ThresholdKeys.validateSemantics(key, value.trim());
        if (semantic != null) {
            throw new BusinessException(400, semantic)
                    .withHint("请从可选值里选一个再保存")
                    .withSeverity("warning")
                    .withHintTarget(field);
        }
        if (type == null) {
            return;
        }
        try {
            switch (type) {
                case INTEGER -> Integer.parseInt(value.trim());
                case DECIMAL, DOUBLE -> new BigDecimal(value.trim());
                case STRING -> { }
            }
        } catch (NumberFormatException failure) {
            throw new BusinessException(400, "阈值“" + key + "”的 " + field + " (" + value + ") 不符合已登记的数字类型 (" + type + ")")
                    .withHint("请填写数字后再保存")
                    .withSeverity("warning")
                    .withHintTarget(field);
        }
    }

    private ThresholdValueType valueType(String factoryId, String key) {
        return rows.findByFactoryIdAndThresholdKey(factoryId, key)
                .or(() -> rows.findByFactoryIdAndThresholdKey("*", key))
                .map(FactoryThreshold::getValueType)
                .orElseThrow(() -> new BusinessException(409,
                        "标准“" + key + "”尚未登记值类型，不能通过建厂猜测类型；请先在正式阈值中心登记")
                        .withHint("请先在正式阈值中心登记该标准的值类型，再刷新建厂预览"));
    }

    @Transactional
    public void upsert(String factoryId, String key, String value) {
        validate(factoryId, key, value);
        FactoryThreshold row = rows.findByFactoryIdAndThresholdKey(factoryId, key).orElseGet(() -> {
            String initialDefault = rows.findByFactoryIdAndThresholdKey("*", key)
                    .map(FactoryThreshold::getDefaultValue).filter(v -> !v.isBlank()).orElse(value);
            return FactoryThreshold.builder().factoryId(factoryId).thresholdKey(key)
                    .category(ThresholdKeyCatalog.categoryOf(key)).valueType(valueType(factoryId, key))
                    .defaultValue(initialDefault).build();
        });
        row.setThresholdValue(value);
        rows.saveAndFlush(row);
        resolver.invalidate(factoryId, key);
    }
}
