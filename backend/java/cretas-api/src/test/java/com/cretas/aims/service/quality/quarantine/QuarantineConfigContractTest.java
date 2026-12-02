package com.cretas.aims.service.quality.quarantine;

import com.cretas.aims.blueprint.interview.AssemblyThresholdWriter;
import com.cretas.aims.blueprint.interview.FactoryBuildApplyService;
import com.cretas.aims.blueprint.interview.FactoryBuildPlanService;
import com.cretas.aims.blueprint.interview.FactoryBuildQuarantineStep;
import com.cretas.aims.controller.CanvasThresholdsController;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.ApplyAIInitRequest;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.ApplyAIInitResult;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.PlannedChange;
import com.cretas.aims.controller.QualityHoldSettingsController;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.canvas.ThresholdCategory;
import com.cretas.aims.entity.canvas.ThresholdValueType;
import com.cretas.aims.entity.factory.FactoryWarehouse;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseDefaultRepository;
import com.cretas.aims.service.canvas.FactoryThresholdValueWriter;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.factory.WarehouseResolver;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * QC-F4-QUARANTINE-WH-1202 配置面 (单元): 两个入口同一个写方法、建厂 AI 预览不写 / 确认才写、
 * 写入口 400 带 hint 与 hintTarget (F-3)、通用阈值页改默认值与按类别重置都过写入口校验且重置保留工厂选择 (F-4)。
 * 真 PG 下的读回见 {@code QuarantineMovePostgresContractTest}。
 */
class QuarantineConfigContractTest {

    private static final String F = "F-QRT";
    private static final String MODE_KEY = ThresholdKeys.QUALITY_HOLD_QUARANTINE_MOVE_MODE;

    private static FactoryWarehouse wh(String id, String code, String name) {
        FactoryWarehouse w = new FactoryWarehouse();
        w.setId(id);
        w.setFactoryId(F);
        w.setCode(code);
        w.setName(name);
        w.setIsActive(true);
        return w;
    }

    private static ApplyAIInitRequest aiRequest(String quarantineWarehouse, String modeValue) {
        ApplyAIInitRequest r = new ApplyAIInitRequest();
        ApplyAIInitRequest.SuggestedData sd = new ApplyAIInitRequest.SuggestedData();
        ApplyAIInitRequest.WarehouseItem item = new ApplyAIInitRequest.WarehouseItem();
        item.setCode("WH-QC");
        item.setName("质检仓");
        item.setType("QC");
        sd.setWarehouses(List.of(item));
        sd.setQuarantineWarehouse(quarantineWarehouse);
        if (modeValue != null) {
            ApplyAIInitRequest.ThresholdItem t = new ApplyAIInitRequest.ThresholdItem();
            t.setKey(MODE_KEY);
            t.setValue(modeValue);
            sd.setThresholds(List.of(t));
        }
        r.setSuggestedData(sd);
        return r;
    }

    /** 保存后页面回显当前生效值: 扣留范围读策略。 */
    private static FactoryDisciplinePolicy policy() {
        FactoryDisciplinePolicy policy = mock(FactoryDisciplinePolicy.class);
        when(policy.ccpDeviationHoldScope(F)).thenReturn(FactoryDisciplinePolicy.CcpDeviationHoldScope.WHOLE_PLAN);
        return policy;
    }

    private static List<Class<?>> fieldTypes(Class<?> c) {
        List<Class<?>> out = new ArrayList<>();
        for (Field f : c.getDeclaredFields()) {
            if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                out.add(f.getType());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ 两个入口, 一个写方法

    @Test
    void configPageAndFactoryBuildAiDesignateThroughTheSameServiceMethodAndWriteTheModeThroughTheSameWriter() {
        QuarantineSettingsService settings = mock(QuarantineSettingsService.class);
        FactoryThresholdValueWriter writer = mock(FactoryThresholdValueWriter.class);
        when(settings.findByCodeOrName(F, "质检仓")).thenReturn(Optional.of(wh("wh-qc", "WH-QC", "质检仓")));
        QualityHoldSettingsController page = new QualityHoldSettingsController(
                policy(), writer, settings, mock(QuarantineMoveService.class));
        FactoryBuildQuarantineStep step = new FactoryBuildQuarantineStep(settings, mock(WarehouseResolver.class));
        AssemblyThresholdWriter aiWriter = new AssemblyThresholdWriter(writer);

        Map<String, Object> body = new HashMap<>();
        body.put("quarantineMoveMode", "inherit_and_allow");
        body.put("quarantineWarehouseId", "wh-qc");
        page.update(F, body);
        ApplyAIInitResult result = new ApplyAIInitResult();
        step.apply(F, aiRequest("质检仓", null).getSuggestedData(), result);
        aiWriter.upsert(F, MODE_KEY, "QUARANTINE_CHANNEL");

        verify(settings, times(2)).designateQuarantineWarehouse(F, "wh-qc");
        verify(writer).upsert(F, MODE_KEY, "INHERIT_AND_ALLOW");
        verify(writer).upsert(F, MODE_KEY, "QUARANTINE_CHANNEL");
        assertThat(result.getWrittenWarehouseDefaults()).containsExactly("QUARANTINE_DEFAULT→WH-QC");
        // 结构: 两边都没有自己的默认仓表写入依赖, 只能经 QuarantineSettingsService
        assertThat(fieldTypes(QualityHoldSettingsController.class)).contains(QuarantineSettingsService.class)
                .doesNotContain(FactoryWarehouseDefaultRepository.class, FactoryThresholdRepository.class);
        assertThat(fieldTypes(FactoryBuildQuarantineStep.class)).contains(QuarantineSettingsService.class)
                .doesNotContain(FactoryWarehouseDefaultRepository.class);
    }

    @Test
    void configPageClearsWithNullAndRejectsAnInvalidModeBeforeTouchingTheWarehouse() {
        QuarantineSettingsService settings = mock(QuarantineSettingsService.class);
        FactoryThresholdRepository rows = mock(FactoryThresholdRepository.class);
        when(rows.findByFactoryIdAndThresholdKey("*", MODE_KEY)).thenReturn(Optional.of(FactoryThreshold.builder()
                .factoryId("*").thresholdKey(MODE_KEY).valueType(ThresholdValueType.STRING)
                .thresholdValue("BLOCK").defaultValue("BLOCK").build()));
        FactoryThresholdValueWriter writer = new FactoryThresholdValueWriter(rows, mock(ThresholdResolverService.class));
        QualityHoldSettingsController page = new QualityHoldSettingsController(
                policy(), writer, settings, mock(QuarantineMoveService.class));

        Map<String, Object> bad = new HashMap<>();
        bad.put("quarantineMoveMode", "INHERIT");
        bad.put("quarantineWarehouseId", "wh-qc");
        BusinessException e = assertThrows(BusinessException.class, () -> page.update(F, bad));
        assertEquals(400, e.getCode());
        assertNotNull(e.getActionHint());
        verifyNoInteractions(settings);
        verify(rows, never()).saveAndFlush(any());

        Map<String, Object> clear = new HashMap<>();
        clear.put("quarantineWarehouseId", null);
        page.update(F, clear);
        verify(settings).clearQuarantineWarehouse(F);
        verify(settings, never()).designateQuarantineWarehouse(anyString(), anyString());
    }

    // ------------------------------------------------------------------ 建厂 AI: 预览不写, 确认才写, 对不上不猜

    @Test
    void factoryBuildPreviewShowsTheQuarantineRowWithoutWritingAndConfirmWrites() {
        QuarantineSettingsService settings = mock(QuarantineSettingsService.class);
        WarehouseResolver resolver = mock(WarehouseResolver.class);
        when(resolver.resolveQuarantineWarehouseId(F)).thenReturn(Optional.empty());
        when(settings.findByCodeOrName(F, "质检仓")).thenReturn(Optional.empty(),
                Optional.of(wh("wh-qc", "WH-QC", "质检仓")));
        FactoryBuildQuarantineStep step = new FactoryBuildQuarantineStep(settings, resolver);
        FactoryBuildPlanService planner = new FactoryBuildPlanService();
        ReflectionTestUtils.setField(planner, "quarantineStep", step);
        ReflectionTestUtils.setField(planner, "factoryWarehouseService",
                mock(com.cretas.aims.service.factory.FactoryWarehouseService.class));
        ApplyAIInitRequest req = aiRequest("质检仓", null);

        // 预览 (= 用户此时取消, 没有取消端点): 看得到「隔离仓」这一行 (必然读数), 一笔都不写 (零写读数)
        List<PlannedChange> plan = planner.planChanges(F, req, false);
        assertThat(plan).filteredOn(c -> "隔离仓".equals(c.getGroup())).singleElement().satisfies(c -> {
            assertThat(c.getKey()).isEqualTo("质检仓");
            assertThat(c.getDetail()).contains("质检仓(WH-QC)");
            assertThat(c.getAction()).isEqualTo("新建");
        });
        verify(settings, never()).designateQuarantineWarehouse(anyString(), anyString());
        verify(settings, never()).clearQuarantineWarehouse(anyString());

        // 确认: 存放区落库之后按名字认出本次新建的仓, 经同一个方法指定
        FactoryBuildApplyService apply = new FactoryBuildApplyService();
        ReflectionTestUtils.setField(apply, "quarantineStep", step);
        ApplyAIInitResult result = new ApplyAIInitResult();
        ReflectionTestUtils.invokeMethod(apply, "applyQuarantineWarehouse", F, req, result);
        verify(settings).designateQuarantineWarehouse(F, "wh-qc");
        assertThat(result.getWrittenWarehouseDefaults()).containsExactly("QUARANTINE_DEFAULT→WH-QC");
    }

    @Test
    void factoryBuildWithoutAnAnswerWritesNothingAndAnUnmatchedAnswerIsAProblemNotAGuess() {
        QuarantineSettingsService settings = mock(QuarantineSettingsService.class);
        FactoryBuildQuarantineStep step = new FactoryBuildQuarantineStep(settings, mock(WarehouseResolver.class));
        FactoryBuildApplyService apply = new FactoryBuildApplyService();
        ReflectionTestUtils.setField(apply, "quarantineStep", step);

        ReflectionTestUtils.invokeMethod(apply, "applyQuarantineWarehouse", F, aiRequest(null, null), new ApplyAIInitResult());
        ReflectionTestUtils.invokeMethod(apply, "applyQuarantineWarehouse", F, aiRequest("  ", null), new ApplyAIInitResult());
        verifyNoInteractions(settings);

        when(settings.findByCodeOrName(eq(F), anyString())).thenReturn(Optional.empty());
        assertNull(step.problem(F, aiRequest("WH-QC", null).getSuggestedData()), "本次存放区编号对得上");
        assertNull(step.problem(F, aiRequest("质检仓", null).getSuggestedData()), "本次存放区名字对得上");
        String problem = step.problem(F, aiRequest("后面那个冷库", null).getSuggestedData());
        assertThat(problem).contains("后面那个冷库").contains("不替你挑仓");
        verify(settings, never()).designateQuarantineWarehouse(anyString(), anyString());
    }

    @Test
    void theApplyFlowDesignatesTheQuarantineAfterTheWarehousesAreWritten() throws Exception {
        String src = Files.readString(Path.of("src/main/java/com/cretas/aims/blueprint/interview/FactoryBuildApplyService.java"));
        int warehouses = src.indexOf("applyWarehouses(factoryId, request, result);");
        int quarantine = src.indexOf("applyQuarantineWarehouse(factoryId, request, result);");
        assertTrue(warehouses > 0 && quarantine > warehouses, "隔离仓必须在存放区落库之后写");
    }

    // ------------------------------------------------------------------ F-3: 写入口的 400 带 hint 与 hintTarget

    @Test
    void writerRejectionsCarryAHintAndTheFieldToHighlight() {
        FactoryThresholdRepository rows = mock(FactoryThresholdRepository.class);
        when(rows.findByFactoryIdAndThresholdKey("*", MODE_KEY)).thenReturn(Optional.of(FactoryThreshold.builder()
                .factoryId("*").thresholdKey(MODE_KEY).valueType(ThresholdValueType.STRING).build()));
        FactoryThresholdValueWriter writer = new FactoryThresholdValueWriter(rows, mock(ThresholdResolverService.class));
        for (String bad : new String[]{"INHERIT", " ", "X".repeat(101)}) {
            BusinessException e = assertThrows(BusinessException.class, () -> writer.validate(F, MODE_KEY, bad), bad);
            assertEquals(400, e.getCode());
            assertNotNull(e.getActionHint(), bad);
            assertEquals(MODE_KEY, e.getHintTarget(), bad);
        }
        BusinessException number = assertThrows(BusinessException.class, () ->
                FactoryThresholdValueWriter.validateValue("inventory.turnover.red", "abc", ThresholdValueType.DECIMAL, "defaultValue"));
        assertNotNull(number.getActionHint());
        assertEquals("defaultValue", number.getHintTarget());
        assertDoesNotThrow(() -> writer.validate(F, MODE_KEY, "QUARANTINE_CHANNEL"));
    }

    // ------------------------------------------------------------------ F-4: 通用阈值页改默认值 / 按类别重置

    private static FactoryThreshold row(String key, String value, String defaultValue, ThresholdValueType type) {
        FactoryThreshold t = new FactoryThreshold();
        t.setId(UUID.randomUUID());
        t.setFactoryId(F);
        t.setThresholdKey(key);
        t.setCategory(ThresholdCategory.QUALITY);
        t.setValueType(type);
        t.setThresholdValue(value);
        t.setDefaultValue(defaultValue);
        t.setEnabled(true);
        t.setVersion(0L);
        return t;
    }

    @Test
    void genericPutOfAMistypedDefaultValueIsRefusedWithAHint() {
        FactoryThresholdRepository repo = mock(FactoryThresholdRepository.class);
        ThresholdResolverService resolver = mock(ThresholdResolverService.class);
        CanvasThresholdsController controller = new CanvasThresholdsController(repo, resolver);
        FactoryThreshold mode = row(MODE_KEY, "INHERIT_AND_ALLOW", "BLOCK", ThresholdValueType.STRING);
        when(repo.findById(mode.getId())).thenReturn(Optional.of(mode));

        BusinessException e = assertThrows(BusinessException.class,
                () -> controller.update(F, mode.getId(), Map.of("defaultValue", "INHERIT")));
        assertEquals(400, e.getCode());
        assertEquals("defaultValue", e.getHintTarget());
        assertNotNull(e.getActionHint());
        assertEquals("BLOCK", mode.getDefaultValue());
        verify(repo, never()).save(any());
        verify(repo, never()).saveAndFlush(any());
    }

    @Test
    void categoryResetKeepsFactoryChoicesAndInvalidDefaultsButResetsOrdinaryRows() {
        FactoryThresholdRepository repo = mock(FactoryThresholdRepository.class);
        ThresholdResolverService resolver = mock(ThresholdResolverService.class);
        CanvasThresholdsController controller = new CanvasThresholdsController(repo, resolver);
        FactoryThreshold mode = row(MODE_KEY, "QUARANTINE_CHANNEL", "BLOCK", ThresholdValueType.STRING);
        FactoryThreshold scope = row(ThresholdKeys.QUALITY_CCP_DEVIATION_HOLD_SCOPE, "AFFECTED_BATCH_ONLY", "WHOLE_PLAN",
                ThresholdValueType.STRING);
        FactoryThreshold dirty = row(ThresholdKeys.QUALITY_INSPECTION_FAIL_SCOPE, "ANY_ITEM", "MINOR", ThresholdValueType.STRING);
        FactoryThreshold ordinary = row("quality.some_rate", "9", "6", ThresholdValueType.DECIMAL);
        when(repo.findByFactoryIdAndCategoryOrderByThresholdKey(F, ThresholdCategory.QUALITY))
                .thenReturn(List.of(mode, scope, dirty, ordinary));

        var resp = controller.resetCategoryToDefault(F, "QUALITY");

        // 必然读数: 普通行真的被重置了 (仪器在跑)
        assertEquals(1, resp.getData());
        assertEquals("6", ordinary.getThresholdValue());
        verify(resolver).invalidate(F, "quality.some_rate");
        // 工厂选择 / 非法默认值: 不动, 回执里列出
        assertEquals("QUARANTINE_CHANNEL", mode.getThresholdValue());
        assertEquals("AFFECTED_BATCH_ONLY", scope.getThresholdValue());
        assertEquals("ANY_ITEM", dirty.getThresholdValue());
        assertThat(resp.getMessage()).contains(MODE_KEY).contains(ThresholdKeys.QUALITY_CCP_DEVIATION_HOLD_SCOPE)
                .contains(ThresholdKeys.QUALITY_INSPECTION_FAIL_SCOPE);
        verify(repo, times(1)).save(any(FactoryThreshold.class));
        verify(resolver, never()).invalidate(F, MODE_KEY);
    }
}
