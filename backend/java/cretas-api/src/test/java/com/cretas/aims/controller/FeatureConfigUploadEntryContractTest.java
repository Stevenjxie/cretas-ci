package com.cretas.aims.controller;

import com.cretas.aims.entity.FactoryFeatureConfig;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.FactoryFeatureConfigRepository;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.execution.UploadAnalysisEntryService;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import com.cretas.aims.service.platform.FactoryFeatureMenuWriteLock;
import com.cretas.aims.service.secrecy.FactorySecrecyConfig;
import com.cretas.aims.repository.secrecy.FactorySecrecySettingRepository;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B355-S1B: feature-config 只读下发 {@code ai_upload_entry: {uploadEntry: {enabled}}}, 值与服务端流入口同一判定;
 * 库里同名行不下发, 工厂端 PUT 改不了。
 */
class FeatureConfigUploadEntryContractTest {

    static final String F = "F-FC-UPE";

    final FactoryFeatureConfigRepository repository = mock(FactoryFeatureConfigRepository.class);
    final ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
    final FeatureConfigController controller = new FeatureConfigController(repository,
            mock(FactoryFeatureMenuWriteLock.class),
            new FactorySecrecyConfig(mock(FactorySecrecySettingRepository.class),
                    (org.springframework.transaction.PlatformTransactionManager) null),
            mock(ExternalIntegrationService.class), thresholds);

    @SuppressWarnings("unchecked")
    Map<String, Object> uploadRow() {
        List<Object> data = controller.getAll(F).getData();
        return (Map<String, Object>) data.get(data.size() - 1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rowCarriesTheSwitchValueFromTheSameJudgementAsTheServerEntry() {
        FactoryFeatureConfig forged = config("ai_upload_entry",
                new HashMap<>(Map.of("uploadEntry", Map.of("enabled", true))));
        when(repository.findByFactoryIdAndDeletedAtIsNull(F)).thenReturn(List.of(forged));
        when(thresholds.getString(F, ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED, "false")).thenReturn("false");

        List<Object> all = controller.getAll(F).getData();
        assertThat(all).doesNotContain(forged);   // 库里同名行不下发
        Map<String, Object> off = uploadRow();
        assertThat(off).containsEntry("moduleId", "ai_upload_entry").containsEntry("readOnly", true);
        assertThat((Map<String, Object>) off.get("uploadEntry")).containsEntry("enabled", false);
        assertThat((Map<String, Object>) ((Map<String, Object>) off.get("config")).get("uploadEntry"))
                .containsEntry("enabled", false);

        when(thresholds.getString(F, ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED, "false")).thenReturn(" TRUE ");
        Map<String, Object> on = uploadRow();
        assertThat((Map<String, Object>) on.get("uploadEntry")).containsEntry("enabled", true);
        // 与服务端同一判定: 同样的阈值读数, 静态判定同值
        assertThat(UploadAnalysisEntryService.isEnabled(thresholds, F)).isTrue();
        assertThat(controller.getOne(F, "ai_upload_entry").getData()).isEqualTo(on);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aFailedThresholdReadMeansOff() {
        when(repository.findByFactoryIdAndDeletedAtIsNull(F)).thenReturn(List.of());
        when(thresholds.getString(eq(F), eq(ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED), any()))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("slow"));
        assertThat((Map<String, Object>) uploadRow().get("uploadEntry")).containsEntry("enabled", false);
    }

    @Test
    void aFactorySidePutCannotChangeTheSwitch() {
        FactoryFeatureConfig existing = config("production", new HashMap<>());
        when(repository.findByFactoryIdAndModuleIdAndDeletedAtIsNull(F, "production")).thenReturn(Optional.of(existing));
        when(repository.findByFactoryIdAndModuleIdAndDeletedAtIsNull(F, "ai_upload_entry"))
                .thenReturn(Optional.of(config("ai_upload_entry", new HashMap<>())));

        assertThatThrownBy(() -> controller.update(F, "ai_upload_entry",
                new HashMap<>(Map.of("uploadEntry", Map.of("enabled", true)))))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(403));
        assertThatThrownBy(() -> controller.update(F, "production",
                new HashMap<>(Map.of("uploadEntry", Map.of("enabled", true)))))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(403));
        verify(repository, never()).save(any());

        // 阳性对照: 普通字段照常能改
        controller.update(F, "production", new HashMap<>(Map.of("analysisDimensions", List.of("cost"))));
        verify(repository).save(existing);
    }

    static FactoryFeatureConfig config(String moduleId, Map<String, Object> cfg) {
        FactoryFeatureConfig c = new FactoryFeatureConfig();
        c.setFactoryId(F);
        c.setModuleId(moduleId);
        c.setEnabled(true);
        c.setConfig(cfg);
        return c;
    }
}
