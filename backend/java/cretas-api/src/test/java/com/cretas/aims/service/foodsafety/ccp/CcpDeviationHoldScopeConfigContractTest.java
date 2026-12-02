package com.cretas.aims.service.foodsafety.ccp;

import com.cretas.aims.blueprint.interview.AssemblyThresholdWriter;
import com.cretas.aims.blueprint.interview.FactoryBuildApplyService;
import com.cretas.aims.blueprint.interview.FactoryBuildPlanService;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.ApplyAIInitRequest;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.ApplyAIInitResult;
import com.cretas.aims.controller.PlatformAssemblyInterviewController.PlannedChange;
import com.cretas.aims.controller.QualityHoldSettingsController;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.canvas.FactoryThreshold;
import com.cretas.aims.entity.canvas.ThresholdValueType;
import com.cretas.aims.entity.lineage.BatchLineageEdge;
import com.cretas.aims.entity.processentry.ProcessSheetRow;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProcessSheetRowRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.canvas.FactoryThresholdRepository;
import com.cretas.aims.repository.lineage.BatchLineageEdgeRepository;
import com.cretas.aims.repository.workflow.WorkflowTaskPortRepository;
import com.cretas.aims.repository.workprocess.WorkProcessTaskRepository;
import com.cretas.aims.service.canvas.FactoryThresholdValueWriter;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy;
import com.cretas.aims.service.discipline.FactoryDisciplinePolicy.CcpDeviationHoldScope;
import com.cretas.aims.service.lineage.LineageEdgeRecorder;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * QC-HOLD-SCOPE-CONFIG-1201 F1: 「CCP 偏离分不出工序时扣到哪儿」做成工厂开关 quality.ccp_deviation.hold_scope。
 *
 * <ul>
 *   <li>默认 = 原行为 (没配 / 认不出 → WHOLE_PLAN, 判据对象就是原来那个 {@link CcpDeviationScope.Scope#WHOLE_PLAN});</li>
 *   <li>AFFECTED_BATCH_ONLY 只在「计划没工艺单行 或 偏离没写第几道」时生效; 有工艺单行且知道第几道 → 与开关无关;</li>
 *   <li>配置页与建厂 AI 落库走<b>同一个</b> service 方法 {@link FactoryThresholdValueWriter#upsert};</li>
 *   <li>建厂 AI: 预览只算不写 (取消 = 没写), 确认后才写。</li>
 * </ul>
 */
class CcpDeviationHoldScopeConfigContractTest {

    private static final String F = "F-HOLDSCOPE";
    private static final String PLAN = "plan-hold-scope";
    private static final String KEY = ThresholdKeys.QUALITY_CCP_DEVIATION_HOLD_SCOPE;

    // ------------------------------------------------------------------ 开关读取: 默认 = 原行为

    private static FactoryDisciplinePolicy policyReturning(String configured) {
        ThresholdResolverService resolver = mock(ThresholdResolverService.class);
        when(resolver.getString(eq(F), eq(KEY), anyString())).thenAnswer(inv ->
                configured == null ? inv.getArgument(2) : configured);
        return new FactoryDisciplinePolicy(resolver);
    }

    @Test
    void unconfiguredOrUnrecognisedValueMeansWholePlanWhichIsTheOldBehaviour() {
        assertEquals(CcpDeviationHoldScope.WHOLE_PLAN, FactoryDisciplinePolicy.DEFAULT_CCP_DEVIATION_HOLD_SCOPE);
        assertEquals(CcpDeviationHoldScope.WHOLE_PLAN, policyReturning(null).ccpDeviationHoldScope(F));
        assertEquals(CcpDeviationHoldScope.WHOLE_PLAN, policyReturning("AFFECTED").ccpDeviationHoldScope(F));
        assertEquals(CcpDeviationHoldScope.WHOLE_PLAN, policyReturning("").ccpDeviationHoldScope(F));
        assertEquals(CcpDeviationHoldScope.AFFECTED_BATCH_ONLY,
                policyReturning("AFFECTED_BATCH_ONLY").ccpDeviationHoldScope(F));
        assertEquals(CcpDeviationHoldScope.WHOLE_PLAN, policyReturning("WHOLE_PLAN").ccpDeviationHoldScope(F));
    }

    @Test
    void theSwitchIsAGatingKeyWithExactlyTheTwoCodes() {
        assertThat(ThresholdKeys.GATING_KEYS).contains(KEY);
        assertThat(ThresholdKeys.validateSemantics(KEY, "WHOLE_PLAN")).isNull();
        assertThat(ThresholdKeys.validateSemantics(KEY, "AFFECTED_BATCH_ONLY")).isNull();
        assertThat(ThresholdKeys.validateSemantics(KEY, "AFFECTED")).isNotNull();
        assertThat(Arrays.stream(CcpDeviationHoldScope.values()).map(Enum::name).toList())
                .containsExactly("WHOLE_PLAN", "AFFECTED_BATCH_ONLY");
    }

    // ------------------------------------------------------------------ 判据 (CcpDeviationScope.of)

    private final ProductionBatchRepository pbRepo = mock(ProductionBatchRepository.class);
    private final WorkProcessTaskRepository taskRepo = mock(WorkProcessTaskRepository.class);
    private final WorkflowTaskPortRepository portRepo = mock(WorkflowTaskPortRepository.class);
    private final ProcessSheetRowRepository sheetRepo = mock(ProcessSheetRowRepository.class);
    private final BatchLineageEdgeRepository lineageRepo = mock(BatchLineageEdgeRepository.class);

    private CcpDeviationScope scope(String configured) {
        CcpDeviationScope s = new CcpDeviationScope(pbRepo, taskRepo, portRepo, sheetRepo);
        s.setPolicy(policyReturning(configured));
        s.setLineageRepo(lineageRepo);
        return s;
    }

    private static ProductionBatch pb(long id, String no) {
        ProductionBatch b = new ProductionBatch();
        b.setId(id);
        b.setBatchNumber(no);
        return b;
    }

    private static BatchLineageEdge edge(String st, String sid, String tt, String tid) {
        BatchLineageEdge e = new BatchLineageEdge();
        e.setFactoryId(F);
        e.setSourceType(st);
        e.setSourceId(sid);
        e.setTargetType(tt);
        e.setTargetId(tid);
        return e;
    }

    /** 计划里两批: 1 (出事) → 成品 FG-1; 2 (别的批) → 成品 FG-2。没有工艺单行。 */
    private void twoBatchPlanWithoutSheetRows() {
        when(pbRepo.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(F, PLAN))
                .thenReturn(List.of(pb(1L, "B-1"), pb(2L, "B-2")));
        when(sheetRepo.findByFactoryIdAndPlanId(F, PLAN)).thenReturn(List.of());
        when(lineageRepo.findByFactoryIdAndSourceIdIn(eq(F), anyCollection())).thenAnswer(inv -> {
            java.util.Collection<String> ids = inv.getArgument(1);
            List<BatchLineageEdge> out = new ArrayList<>();
            if (ids.contains("1")) {
                out.add(edge(LineageEdgeRecorder.NODE_PRODUCTION_BATCH, "1", LineageEdgeRecorder.NODE_FINISHED_BATCH, "FG-1"));
            }
            if (ids.contains("2")) {
                out.add(edge(LineageEdgeRecorder.NODE_PRODUCTION_BATCH, "2", LineageEdgeRecorder.NODE_FINISHED_BATCH, "FG-2"));
            }
            return out;
        });
    }

    @Test
    void defaultKeepsTheVeryWholePlanScopeObjectAndNeverWalksLineage() {
        twoBatchPlanWithoutSheetRows();
        CcpDeviationScope.Scope s = scope(null).of(F, PLAN, null, 1L, "B-1");
        assertSame(CcpDeviationScope.Scope.WHOLE_PLAN, s);
        assertThat(s.covers(null, Set.of(2L), Set.of("B-2"), "FG-2")).isTrue();
        verifyNoInteractions(lineageRepo);
    }

    @Test
    void affectedBatchOnlyHoldsTheAffectedBatchAndItsDownstreamButNotTheOtherBatch() {
        twoBatchPlanWithoutSheetRows();
        CcpDeviationScope.Scope s = scope("AFFECTED_BATCH_ONLY").of(F, PLAN, null, 1L, "B-1");
        assertThat(s.affected()).isNotNull();
        // 出事这一批 / 它的成品
        assertThat(s.covers(null, Set.of(1L), Set.of("B-1"))).isTrue();
        assertThat(s.covers(null, Set.of(), Set.of(), "FG-1")).isTrue();
        // 能证明是别的批次的: 不扣
        assertThat(s.covers(null, Set.of(2L), Set.of())).isFalse();
        assertThat(s.covers(null, Set.of(), Set.of("B-2"))).isFalse();
        assertThat(s.covers(null, Set.of(), Set.of(), "FG-2")).isFalse();
        // 来历不明: 照扣
        assertThat(s.covers(null, Set.of(), Set.of(), "FG-UNKNOWN")).isTrue();
        assertThat(s.covers(null, Set.of(), Set.of())).isTrue();
    }

    @Test
    void affectedBatchOnlyFallsBackToWholePlanWhenTheAffectedBatchCannotBeIdentified() {
        twoBatchPlanWithoutSheetRows();
        CcpDeviationScope.Scope s = scope("AFFECTED_BATCH_ONLY").of(F, PLAN, null, null, "NOT-IN-PLAN");
        assertSame(CcpDeviationScope.Scope.WHOLE_PLAN, s);
        // 血缘仓储没注入 (算不出下游) 也按整计划扣
        CcpDeviationScope noLineage = new CcpDeviationScope(pbRepo, taskRepo, portRepo, sheetRepo);
        noLineage.setPolicy(policyReturning("AFFECTED_BATCH_ONLY"));
        assertSame(CcpDeviationScope.Scope.WHOLE_PLAN, noLineage.of(F, PLAN, null, 1L, "B-1"));
    }

    @Test
    void whenThePlanHasSheetRowsAndTheOrderIsKnownTheSwitchDoesNotApply() {
        twoBatchPlanWithoutSheetRows();
        when(sheetRepo.findByFactoryIdAndPlanId(F, PLAN)).thenReturn(List.of(new ProcessSheetRow()));
        CcpDeviationScope.Scope s = scope("AFFECTED_BATCH_ONLY").of(F, PLAN, 2, 1L, "B-1");
        assertThat(s.affected()).isNull();
        assertEquals(2, s.order());
        // 偏离没写第几道: 即使有工艺单行也分不出工序 ⇒ 开关生效
        assertThat(scope("AFFECTED_BATCH_ONLY").of(F, PLAN, null, 1L, "B-1").affected()).isNotNull();
    }

    // ------------------------------------------------------------------ 同一个写入口

    private static FactoryThresholdRepository rowsWithGlobalStringRow() {
        FactoryThresholdRepository rows = mock(FactoryThresholdRepository.class);
        when(rows.findByFactoryIdAndThresholdKey("*", KEY)).thenReturn(Optional.of(FactoryThreshold.builder()
                .factoryId("*").thresholdKey(KEY).valueType(ThresholdValueType.STRING)
                .thresholdValue("WHOLE_PLAN").defaultValue("WHOLE_PLAN").build()));
        when(rows.findByFactoryIdAndThresholdKey(F, KEY)).thenReturn(Optional.empty());
        return rows;
    }

    @Test
    void configPageAndFactoryBuildAiCallTheSameWriterMethod() throws Exception {
        FactoryThresholdValueWriter writer = mock(FactoryThresholdValueWriter.class);
        QualityHoldSettingsController page = page(policyReturning(null), writer);
        AssemblyThresholdWriter ai = new AssemblyThresholdWriter(writer);

        page.update(F, Map.of("ccpDeviationHoldScope", "affected_batch_only"));
        ai.upsert(F, KEY, "WHOLE_PLAN");

        verify(writer).upsert(F, KEY, "AFFECTED_BATCH_ONLY");
        verify(writer).upsert(F, KEY, "WHOLE_PLAN");
        // 结构上也只有这一条路: 两边各自只持有一个 FactoryThresholdValueWriter, 没有别的阈值写入依赖
        assertThat(fieldTypes(QualityHoldSettingsController.class))
                .contains(FactoryThresholdValueWriter.class)
                .doesNotContain(FactoryThresholdRepository.class, AssemblyThresholdWriter.class);
        assertThat(fieldTypes(AssemblyThresholdWriter.class)).containsExactly(FactoryThresholdValueWriter.class);
    }

    /** QC-F4-QUARANTINE-WH-1202 起卡片同一个 controller 还管隔离仓; 这里只测扣留范围, 隔离仓两个依赖用 mock。 */
    private static QualityHoldSettingsController page(com.cretas.aims.service.discipline.FactoryDisciplinePolicy policy,
                                                      FactoryThresholdValueWriter writer) {
        return new QualityHoldSettingsController(policy, writer,
                mock(com.cretas.aims.service.quality.quarantine.QuarantineSettingsService.class),
                mock(com.cretas.aims.service.quality.quarantine.QuarantineMoveService.class));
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

    @Test
    void configPageRejectsMissingOrUnknownCodesAndNeverWritesTheGlobalRow() {
        FactoryThresholdRepository rows = rowsWithGlobalStringRow();
        ThresholdResolverService resolver = mock(ThresholdResolverService.class);
        QualityHoldSettingsController page = page(policyReturning(null),
                new FactoryThresholdValueWriter(rows, resolver));
        assertEquals(400, assertThrows(BusinessException.class, () -> page.update(F, Map.of())).getCode());
        assertEquals(400, assertThrows(BusinessException.class,
                () -> page.update(F, Map.of("ccpDeviationHoldScope", "AFFECTED"))).getCode());
        assertEquals(403, assertThrows(BusinessException.class,
                () -> page.update("*", Map.of("ccpDeviationHoldScope", "AFFECTED_BATCH_ONLY"))).getCode());
        verify(rows, never()).saveAndFlush(any());

        page.update(F, Map.of("ccpDeviationHoldScope", "AFFECTED_BATCH_ONLY"));
        org.mockito.ArgumentCaptor<FactoryThreshold> saved = org.mockito.ArgumentCaptor.forClass(FactoryThreshold.class);
        verify(rows).saveAndFlush(saved.capture());
        assertEquals(F, saved.getValue().getFactoryId());
        assertEquals("AFFECTED_BATCH_ONLY", saved.getValue().getThresholdValue());
        assertEquals("WHOLE_PLAN", saved.getValue().getDefaultValue());
        verify(resolver).invalidate(F, KEY);
    }

    @Test
    void getShowsTheEffectiveValueFromThePolicy() {
        QualityHoldSettingsController page = page(
                policyReturning("AFFECTED_BATCH_ONLY"), mock(FactoryThresholdValueWriter.class));
        Map<String, Object> data = page.get(F).getData();
        assertEquals("AFFECTED_BATCH_ONLY", data.get("ccpDeviationHoldScope"));
        assertEquals("WHOLE_PLAN", data.get("ccpDeviationHoldScopeDefault"));
        assertEquals("WHOLE_PLAN", page(policyReturning(null),
                mock(FactoryThresholdValueWriter.class)).get(F).getData().get("ccpDeviationHoldScope"));
    }

    // ------------------------------------------------------------------ 建厂 AI: 预览确认

    private static ApplyAIInitRequest aiAnswer(String value) {
        ApplyAIInitRequest r = new ApplyAIInitRequest();
        ApplyAIInitRequest.SuggestedData sd = new ApplyAIInitRequest.SuggestedData();
        ApplyAIInitRequest.ThresholdItem t = new ApplyAIInitRequest.ThresholdItem();
        t.setKey(KEY);
        t.setValue(value);
        sd.setThresholds(List.of(t));
        r.setSuggestedData(sd);
        return r;
    }

    @Test
    void factoryBuildPreviewShowsTheChoiceWithoutWritingAndConfirmWritesIt() {
        FactoryThresholdRepository rows = rowsWithGlobalStringRow();
        FactoryThresholdValueWriter writer = mock(FactoryThresholdValueWriter.class);
        FactoryBuildPlanService planner = new FactoryBuildPlanService();
        ReflectionTestUtils.setField(planner, "thresholdRepository", rows);
        FactoryBuildApplyService apply = new FactoryBuildApplyService();
        ReflectionTestUtils.setField(apply, "assemblyThresholdWriter", new AssemblyThresholdWriter(writer));
        ApplyAIInitRequest req = aiAnswer("AFFECTED_BATCH_ONLY");

        // 预览: 看得到这一项, 一笔都不写 (用户此时取消 = 什么都没写)
        List<PlannedChange> plan = planner.planChanges(F, req, true);
        assertThat(plan).singleElement().satisfies(c -> {
            assertThat(c.getGroup()).isEqualTo("预警阈值");
            assertThat(c.getKey()).isEqualTo(KEY);
            assertThat(c.getDetail()).isEqualTo("设为 AFFECTED_BATCH_ONLY");
        });
        verifyNoInteractions(writer);
        verify(rows, never()).saveAndFlush(any());

        // 确认: 落库走同一个写入口
        ApplyAIInitResult result = new ApplyAIInitResult();
        ReflectionTestUtils.invokeMethod(apply, "applyTableAnswers", F, req, result);
        verify(writer).upsert(F, KEY, "AFFECTED_BATCH_ONLY");
        assertThat(result.getWrittenThresholds()).containsExactly(KEY + "=AFFECTED_BATCH_ONLY");
    }

    @Test
    void factoryBuildAnswerOfSystemDefaultCarriesNoThresholdSoNothingIsWritten() {
        FactoryThresholdValueWriter writer = mock(FactoryThresholdValueWriter.class);
        FactoryBuildApplyService apply = new FactoryBuildApplyService();
        ReflectionTestUtils.setField(apply, "assemblyThresholdWriter", new AssemblyThresholdWriter(writer));
        ApplyAIInitRequest req = new ApplyAIInitRequest();
        req.setSuggestedData(new ApplyAIInitRequest.SuggestedData());
        ReflectionTestUtils.invokeMethod(apply, "applyTableAnswers", F, req, new ApplyAIInitResult());
        verify(writer, never()).upsert(anyString(), anyString(), anyString());
    }
}
