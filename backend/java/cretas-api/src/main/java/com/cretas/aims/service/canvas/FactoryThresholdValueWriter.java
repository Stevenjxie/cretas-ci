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

    public void validate(String factoryId, String key, String value) {
        if (factoryId == null || factoryId.isBlank() || "*".equals(factoryId)) {
            throw new BusinessException(403, "建厂阈值必须限定到目标工厂，不能修改全局标准");
        }
        ThresholdKeyCatalog.validateAndCategorize(key);
        if (value == null || value.isBlank() || value.length() > 100) {
            throw new BusinessException(400, "阈值必须填写，且不能超过100字");
        }
        // 与业务阈值页保存走同一道语义校验: 开关类 key 只认登记的代码 (打错字读取方会静默按默认/最严)
        String semantic = ThresholdKeys.validateSemantics(key, value.trim());
        if (semantic != null) {
            throw new BusinessException(400, semantic);
        }
        ThresholdValueType type = valueType(factoryId, key);
        try {
            switch (type) {
                case INTEGER -> Integer.parseInt(value);
                case DECIMAL, DOUBLE -> new BigDecimal(value);
                case STRING -> { }
            }
        } catch (NumberFormatException failure) {
            throw new BusinessException(400, "阈值“" + key + "”不符合已登记的数字类型");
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
