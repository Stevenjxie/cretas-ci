package com.cretas.aims.service.quality.sample;

import com.cretas.aims.entity.quality.QcSampleConsumption.SampleType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 抽样是否消耗库存: 按工厂 + 检验类型配置, 默认不消耗 (Steve 2026-11-23)。
 * 存在 {@code factory_settings.production_settings} 的 {@value #KEY}, 走既有 {@code PUT /settings/production}。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QcSampleConsumptionPolicy {

    public static final String KEY = "qcSampleConsumptionByType";
    /** 没配置的检验类型: 不消耗。 */
    static final boolean CONSUMES_BY_DEFAULT = false;

    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final FactorySettingsRepository settingsRepository;

    public boolean consumes(String factoryId, SampleType type) {
        return consumingTypes(factoryId).contains(type);
    }

    /** 这家工厂当前配置为「消耗」的检验类型。 */
    public Set<SampleType> consumingTypes(String factoryId) {
        ObjectNode settings = parse(settingsRepository.findProductionSettingsByFactoryId(factoryId));
        JsonNode configured = settings == null ? null : settings.get(KEY);
        if (settings == null || (configured != null && !configured.isNull() && !configured.isObject())) {
            log.warn("Malformed qc sample consumption settings, treated as not consuming: factoryId={}", factoryId);
        }
        Set<SampleType> result = EnumSet.noneOf(SampleType.class);
        for (SampleType type : SampleType.values()) {
            JsonNode value = configured == null ? null : configured.get(type.name());
            boolean on = value != null && value.isBoolean() ? value.booleanValue() : CONSUMES_BY_DEFAULT;
            if (on) {
                result.add(type);
            }
        }
        return result;
    }

    /** 写设置时校验: 只认已知检验类型, 值只能是 true / false。null = 没传, 不校验。 */
    public static void validate(Map<String, Boolean> configured) {
        if (configured == null) {
            return;
        }
        configured.forEach((name, on) -> {
            if (on == null || Arrays.stream(SampleType.values()).noneMatch(type -> type.name().equals(name))) {
                throw new BusinessException(400, "抽样消耗设置里的检验类型或取值不认识: " + name)
                        .withCode("QC_SAMPLE_POLICY_INVALID")
                        .withHint("请从列出的检验类型里选择，并明确选择「消耗」或「不消耗」")
                        .withHintTarget(KEY);
            }
        });
    }

    /** 旧设置客户端整块覆盖生产设置时不带这个键 ⇒ 保留已存的配置。 */
    public static String preserveOnUpdate(String previous, String incoming) {
        ObjectNode before = parse(previous);
        ObjectNode after = parse(incoming);
        if (before == null || after == null || !before.hasNonNull(KEY) || after.hasNonNull(KEY)) {
            return incoming;
        }
        after.set(KEY, before.get(KEY));
        return after.toString();
    }

    private static ObjectNode parse(String json) {
        if (json == null || json.isBlank()) {
            return JSON.createObjectNode();
        }
        try {
            return JSON.readTree(json) instanceof ObjectNode node ? node : null;
        } catch (JsonProcessingException e) {
            return null;
        }
    }
}
