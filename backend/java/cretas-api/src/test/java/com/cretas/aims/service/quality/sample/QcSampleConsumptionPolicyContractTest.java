package com.cretas.aims.service.quality.sample;

import com.cretas.aims.dto.FactorySettingsDTO;
import com.cretas.aims.entity.quality.QcSampleConsumption.SampleType;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 抽样消耗设置: 默认不消耗、坏数据不消耗、旧客户端整块覆盖不清配置、没配置的工厂返回不变。 */
class QcSampleConsumptionPolicyContractTest {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "{}", "{\"defaultBatchSize\":100}", "not json", "[]", "{\"qcSampleConsumptionByType\":null}",
            "{\"qcSampleConsumptionByType\":\"on\"}", "{\"qcSampleConsumptionByType\":{\"WEIGHT_CHECK\":\"true\"}}",
            "{\"qcSampleConsumptionByType\":{\"WEIGHT_CHECK\":false,\"UNKNOWN\":true}}"})
    void nothingConsumesUnlessExplicitlyTurnedOn(String settings) {
        assertThat(policy(settings).consumingTypes("F")).isEmpty();
    }

    @Test
    void onlyTheConfiguredTypesConsume() {
        assertThat(policy("{\"qcSampleConsumptionByType\":{\"WEIGHT_CHECK\":true,\"FIRST_ARTICLE\":true}}").consumingTypes("F"))
                .containsExactlyInAnyOrder(SampleType.WEIGHT_CHECK, SampleType.FIRST_ARTICLE);
    }

    @Test
    void anOlderSettingsClientKeepsTheStoredPolicyAndANewOneCanChangeIt() {
        String stored = "{\"qcSampleConsumptionByType\":{\"WEIGHT_CHECK\":true}}";
        assertThat(QcSampleConsumptionPolicy.preserveOnUpdate(stored, "{\"defaultBatchSize\":9}"))
                .contains("\"defaultBatchSize\":9").contains("\"WEIGHT_CHECK\":true");
        assertThat(QcSampleConsumptionPolicy.preserveOnUpdate(stored, "{\"qcSampleConsumptionByType\":{}}"))
                .isEqualTo("{\"qcSampleConsumptionByType\":{}}");
        // 从没配过的工厂: 一个字节都不变
        assertThat(QcSampleConsumptionPolicy.preserveOnUpdate("{\"a\":1}", "{\"b\":2}")).isEqualTo("{\"b\":2}");
    }

    @Test
    void unknownTypesAndNullValuesAreRejected() {
        assertThatCode(() -> QcSampleConsumptionPolicy.validate(null)).doesNotThrowAnyException();
        assertThatCode(() -> QcSampleConsumptionPolicy.validate(Map.of("WEIGHT_CHECK", false))).doesNotThrowAnyException();
        assertThatThrownBy(() -> QcSampleConsumptionPolicy.validate(Map.of("LABEL_PHOTO", true)))
                .isInstanceOf(BusinessException.class);
        Map<String, Boolean> missing = new HashMap<>();
        missing.put("WEIGHT_CHECK", null);
        assertThatThrownBy(() -> QcSampleConsumptionPolicy.validate(missing)).isInstanceOf(BusinessException.class);
    }

    @Test
    void factoriesWithoutAPolicySeeTheSameSettingsResponse() throws Exception {
        assertThat(new ObjectMapper().writeValueAsString(
                FactorySettingsDTO.ProductionSettings.builder().defaultBatchSize(100).build()))
                .doesNotContain("qcSampleConsumptionByType");
    }

    private static QcSampleConsumptionPolicy policy(String settings) {
        FactorySettingsRepository repository = mock(FactorySettingsRepository.class);
        when(repository.findProductionSettingsByFactoryId("F")).thenReturn(settings);
        return new QcSampleConsumptionPolicy(repository);
    }
}
