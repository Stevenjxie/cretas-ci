package com.cretas.aims.service.impl;

import com.cretas.aims.dto.quality.DynamicQualityInspectionRequest;
import com.cretas.aims.entity.ProductionBatch;
import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.config.QualityCheckItem;
import com.cretas.aims.entity.config.QualityCheckItemBinding;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.*;
import com.cretas.aims.service.*;
import com.cretas.aims.service.alerts.InventoryLowStockEventPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProcessingServiceImplDynamicQualityStandardContractTest {
    @Mock private ProductionBatchRepository productionBatchRepository;
    @Mock private MaterialBatchRepository materialBatchRepository;
    @Mock private MaterialConsumptionRepository materialConsumptionRepository;
    @Mock private QualityInspectionRepository qualityInspectionRepository;
    @Mock private EquipmentRepository equipmentRepository;
    @Mock private EquipmentAlertRepository equipmentAlertRepository;
    @Mock private BatchEquipmentUsageRepository batchEquipmentUsageRepository;
    @Mock private ProductionPlanRepository productionPlanRepository;
    @Mock private SystemLogRepository systemLogRepository;
    @Mock private RawMaterialTypeRepository rawMaterialTypeRepository;
    @Mock private BatchWorkSessionRepository batchWorkSessionRepository;
    @Mock private UserRepository userRepository;
    @Mock private SupplierRepository supplierRepository;
    @Mock private ProductTypeRepository productTypeRepository;
    @Mock private AIAnalysisService aiAnalysisService;
    @Mock private CacheService cacheService;
    @Mock private ProcessingStageRecordService processingStageRecordService;
    @Mock private ApplicationEventPublisher applicationEventPublisher;
    @Mock private QualityInspectionService qualityInspectionService;
    @Mock private ProductionAlertRepository productionAlertRepository;
    @Mock private ProductionPlanBatchUsageRepository productionPlanBatchUsageRepository;
    @Mock private QualityCheckItemBindingRepository bindingRepository;

    @InjectMocks private ProcessingServiceImpl service;

    private static final String FACTORY = "F006";
    private static final String OTHER_FACTORY = "F007";
    private static final String BATCH = "1885";
    private QualityCheckItemBinding binding;
    private ProductionBatch batch;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(service, "qualityCheckItemBindingRepository", bindingRepository);
        QualityCheckItem item = QualityCheckItem.builder().id("item-temp").factoryId(FACTORY)
                .itemCode("TEMP").itemName("中心温度").version(3).valueType("RANGE")
                .unit("°C").minValue(BigDecimal.ZERO).maxValue(BigDecimal.TEN)
                .isRequired(true).enabled(true).build();
        binding = QualityCheckItemBinding.builder().id("binding-temp").factoryId(FACTORY)
                .productTypeId("QA-PRODUCT").qualityCheckItemId("item-temp").qualityCheckItem(item)
                .enabled(true).overrideIsRequired(true).build();
        batch = ProductionBatch.builder().id(1885L).factoryId(FACTORY).batchNumber("PB-1885")
                .productTypeId("QA-PRODUCT").productName("QA product").build();
        lenient().when(productionBatchRepository.findByIdAndFactoryId(1885L, FACTORY)).thenReturn(Optional.of(batch));
        lenient().when(bindingRepository.findByProductTypeIdWithItems("QA-PRODUCT")).thenReturn(List.of(binding));
        lenient().when(qualityInspectionService.createInspection(eq(FACTORY), any(QualityInspection.class)))
                .thenAnswer(invocation -> invocation.getArgument(1));
    }

    private DynamicQualityInspectionRequest request(String revision, String bindingId, String itemId, Integer version, Object value) {
        DynamicQualityInspectionRequest request = new DynamicQualityInspectionRequest();
        request.setStandardRevision(revision);
        request.setSampleSize(BigDecimal.ONE);
        DynamicQualityInspectionRequest.Answer answer = new DynamicQualityInspectionRequest.Answer();
        answer.setBindingId(bindingId); answer.setItemId(itemId); answer.setItemVersion(version); answer.setValue(value);
        request.setAnswers(List.of(answer));
        return request;
    }

    private void assertFailNoteRequired(DynamicQualityInspectionRequest request) {
        BusinessException error = assertThrows(BusinessException.class,
                () -> service.submitDynamicInspection(FACTORY, BATCH, request, 1557L));
        assertEquals(400, error.getCode());
        assertEquals("QUALITY_FAIL_NOTE_REQUIRED", error.getErrorCode());
        assertTrue(error.getMessage().contains("中心温度"), error.getMessage());
    }

    @Test
    void requireNoteOnFailRejectsMissingOrBlankReasonBeforeAnythingIsSaved() {
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        // null / 空串 / 半角空格 / 全角空格 / 不换行空格 / 换行: 都不算写了原因
        for (String blank : new String[]{null, "", "   ", "\u3000\u3000", "\u00A0", " \n\t"}) {
            DynamicQualityInspectionRequest request = request(revision, "binding-temp", "item-temp", 3, "15");
            request.setNotes(blank);
            request.getAnswers().get(0).setNote(blank);
            assertFailNoteRequired(request);
        }
        verify(qualityInspectionService, never()).createInspection(anyString(), any());
    }

    @Test
    void reasonOnTheInspectionOrOnTheItemIsEnoughAndItemReasonIsKept() {
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");

        DynamicQualityInspectionRequest overall = request(revision, "binding-temp", "item-temp", 3, "15");
        overall.setNotes("  中心温度偏高, 冷链断了  ");
        assertEquals("FAIL", ((QualityInspection) service.submitDynamicInspection(FACTORY, BATCH, overall, 1557L)
                .get("inspection")).getResult());

        DynamicQualityInspectionRequest perItem = request(revision, "binding-temp", "item-temp", 3, "15");
        perItem.getAnswers().get(0).setNote("探针读数 15 度");
        QualityInspection saved = (QualityInspection) service.submitDynamicInspection(FACTORY, BATCH, perItem, 1557L)
                .get("inspection");
        Map<?, ?> item = (Map<?, ?>) ((List<?>) saved.getCustomFields().get("items")).get(0);
        assertEquals("探针读数 15 度", item.get("note"));
    }

    @Test
    void passedItemNeedsNoReason() {
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        DynamicQualityInspectionRequest request = request(revision, "binding-temp", "item-temp", 3, "5");
        request.setNotes("");
        assertEquals("PASS", ((QualityInspection) service.submitDynamicInspection(FACTORY, BATCH, request, 1557L)
                .get("inspection")).getResult());
    }

    @Test
    void itemThatDoesNotRequireNoteMayFailWithoutOne() {
        binding.getQualityCheckItem().setRequireNoteOnFail(false);
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        assertEquals("FAIL", ((QualityInspection) service.submitDynamicInspection(FACTORY, BATCH,
                request(revision, "binding-temp", "item-temp", 3, "15"), 1557L).get("inspection")).getResult());
    }

    @Test
    void passingItemWithRequireNoteDoesNotDemandReasonForAnotherFailingItem() {
        QualityCheckItem optional = QualityCheckItem.builder().id("item-sense").factoryId(FACTORY)
                .itemCode("SENSE").itemName("感官评分").version(1).valueType("RANGE")
                .minValue(new BigDecimal("60")).maxValue(new BigDecimal("100"))
                .requireNoteOnFail(false).isRequired(true).enabled(true).build();
        QualityCheckItemBinding sense = QualityCheckItemBinding.builder().id("binding-sense").factoryId(FACTORY)
                .productTypeId("QA-PRODUCT").qualityCheckItemId("item-sense").qualityCheckItem(optional)
                .enabled(true).overrideIsRequired(true).build();
        when(bindingRepository.findByProductTypeIdWithItems("QA-PRODUCT")).thenReturn(List.of(binding, sense));
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");

        DynamicQualityInspectionRequest request = request(revision, "binding-temp", "item-temp", 3, "5");
        DynamicQualityInspectionRequest.Answer failing = new DynamicQualityInspectionRequest.Answer();
        failing.setBindingId("binding-sense"); failing.setItemId("item-sense"); failing.setItemVersion(1); failing.setValue("10");
        request.setAnswers(List.of(request.getAnswers().get(0), failing));

        assertEquals("FAIL", ((QualityInspection) service.submitDynamicInspection(FACTORY, BATCH, request, 1557L)
                .get("inspection")).getResult());
    }

    @Test
    void formTellsClientsWhichItemsRequireAReason() {
        List<?> items = (List<?>) service.getDynamicQualityForm(FACTORY, BATCH).get("items");
        assertEquals(true, ((Map<?, ?>) items.get(0)).get("requireNoteOnFail"));
    }

    @Test
    void responseSaysTheBatchStillNeedsDispositionAfterALaterPass() {
        batch.setQualityStatus(com.cretas.aims.entity.enums.QualityStatus.FAILED);
        when(productionBatchRepository.findById(any())).thenReturn(Optional.of(batch));
        when(qualityInspectionService.createInspection(eq(FACTORY), any(QualityInspection.class))).thenAnswer(call -> {
            QualityInspection row = call.getArgument(1);
            row.setProductionBatchId(1885L);
            return row;
        });
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");

        Map<String, Object> result = service.submitDynamicInspection(FACTORY, BATCH,
                request(revision, "binding-temp", "item-temp", 3, "5"), 1557L);

        assertEquals("FAILED", result.get("batchQualityStatus"));
        assertEquals(true, result.get("dispositionRequired"));
    }

    @Test
    void outOfRangeMeasurementPersistsServerFailAndCompleteSnapshot() {
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        DynamicQualityInspectionRequest failing = request(revision, "binding-temp", "item-temp", 3, "15");
        failing.setNotes("中心温度超标");
        Map<String, Object> result = service.submitDynamicInspection(FACTORY, BATCH, failing, 1557L);
        QualityInspection saved = (QualityInspection) result.get("inspection");
        assertEquals("FAIL", saved.getResult());
        assertEquals(BigDecimal.ONE, saved.getFailCount());
        Map<?, ?> snapshot = (Map<?, ?>) saved.getCustomFields();
        assertEquals("DYNAMIC_PRODUCT_BINDING", snapshot.get("standardBasis"));
        Map<?, ?> item = (Map<?, ?>) ((List<?>) snapshot.get("items")).get(0);
        assertEquals("RANGE", item.get("valueType"));
        assertEquals("°C", item.get("unit"));
        assertEquals("FAIL", item.get("status"));
        assertEquals("15", item.get("value"));
    }

    @Test
    void inRangeMeasurementPersistsLegalPass() {
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        Map<String, Object> result = service.submitDynamicInspection(FACTORY, BATCH,
                request(revision, "binding-temp", "item-temp", 3, "5"), 1557L);

        QualityInspection saved = (QualityInspection) result.get("inspection");
        assertEquals("PASS", saved.getResult());
        assertEquals(BigDecimal.ONE, saved.getPassCount());
        assertEquals(BigDecimal.ZERO, saved.getFailCount());
        verify(qualityInspectionService).createInspection(eq(FACTORY), any(QualityInspection.class));
    }

    @Test
    void blankBooleanStandardInheritsAcrossFormEvaluationAndNewSnapshot() {
        QualityCheckItem booleanItem = QualityCheckItem.builder().id("item-boolean").factoryId(FACTORY)
                .itemCode("BOOL").itemName("包装完整").version(4).valueType("BOOLEAN")
                .standardValue("true").isRequired(true).enabled(true).build();
        binding.setQualityCheckItem(booleanItem);
        binding.setQualityCheckItemId(booleanItem.getId());
        for (String blankOverride : new String[]{null, "", " \t"}) {
            binding.setOverrideStandardValue(blankOverride);
            Map<String, Object> blankForm = service.getDynamicQualityForm(FACTORY, BATCH);
            Map<?, ?> blankItem = (Map<?, ?>) ((List<?>) blankForm.get("items")).get(0);
            assertEquals("true", blankItem.get("effectiveStandardValue"));
        }
        binding.setOverrideIsRequired(null);
        when(bindingRepository.findByProductTypeIdWithItems("QA-PRODUCT")).thenReturn(List.of(binding));

        Map<String, Object> form = service.getDynamicQualityForm(FACTORY, BATCH);
        assertEquals("true", ((Map<?, ?>) ((List<?>) form.get("items")).get(0)).get("effectiveStandardValue"));
        assertEquals(true, ((Map<?, ?>) ((List<?>) form.get("items")).get(0)).get("effectiveIsRequired"));

        binding.setOverrideStandardValue("false");
        Map<String, Object> falseForm = service.getDynamicQualityForm(FACTORY, BATCH);
        assertEquals("false", ((Map<?, ?>) ((List<?>) falseForm.get("items")).get(0)).get("effectiveStandardValue"));
        String falseRevision = (String) falseForm.get("standardRevision");
        Map<String, Object> falseResult = service.submitDynamicInspection(FACTORY, BATCH,
                request(falseRevision, "binding-temp", "item-boolean", 4, false), 1557L);
        QualityInspection falseInspection = (QualityInspection) falseResult.get("inspection");
        assertEquals("PASS", falseInspection.getResult());
        Map<?, ?> falseSnapshotItem = (Map<?, ?>) ((List<?>) falseInspection.getCustomFields().get("items")).get(0);
        assertEquals("false", falseSnapshotItem.get("effectiveStandardValue"));

        binding.setOverrideStandardValue("0");
        Map<String, Object> zeroForm = service.getDynamicQualityForm(FACTORY, BATCH);
        assertEquals("0", ((Map<?, ?>) ((List<?>) zeroForm.get("items")).get(0)).get("effectiveStandardValue"));

        binding.setOverrideStandardValue(null);
        String whitespaceRevision = (String) form.get("standardRevision");
        assertThrows(BusinessException.class, () -> service.submitDynamicInspection(FACTORY, BATCH,
                request(whitespaceRevision, "binding-temp", "item-boolean", 4, true), 1557L));
        Map<String, Object> inheritedForm = service.getDynamicQualityForm(FACTORY, BATCH);
        String revision = (String) inheritedForm.get("standardRevision");
        DynamicQualityInspectionRequest request = request(revision, "binding-temp", "item-boolean", 4, true);
        Map<String, Object> result = service.submitDynamicInspection(FACTORY, BATCH, request, 1557L);

        QualityInspection saved = (QualityInspection) result.get("inspection");
        assertEquals("PASS", saved.getResult());
        Map<?, ?> snapshotItem = (Map<?, ?>) ((List<?>) saved.getCustomFields().get("items")).get(0);
        assertEquals("true", snapshotItem.get("effectiveStandardValue"));
        assertEquals(true, snapshotItem.get("isRequired"));
        assertEquals("PASS", snapshotItem.get("status"));
    }

    @Test
    void missingRequiredOrInactiveStandardIsRejectedBeforeSave() {
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        DynamicQualityInspectionRequest missing = request(revision, "binding-temp", "item-temp", 3, "");
        assertThrows(BusinessException.class, () -> service.submitDynamicInspection(FACTORY, BATCH, missing, 1557L));

        when(bindingRepository.findByProductTypeIdWithItems("QA-PRODUCT")).thenReturn(List.of());
        DynamicQualityInspectionRequest noActive = request(revision, "binding-temp", "item-temp", 3, "5");
        assertThrows(BusinessException.class, () -> service.submitDynamicInspection(FACTORY, BATCH, noActive, 1557L));
        verify(qualityInspectionService, never()).createInspection(anyString(), any(QualityInspection.class));
    }

    @Test
    void optionalUnansweredItemIsSavedAsNotAnsweredInCompleteSnapshot() {
        binding.setOverrideIsRequired(false);
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        DynamicQualityInspectionRequest request = request(revision, "binding-temp", "item-temp", 3, "");
        Map<String, Object> result = service.submitDynamicInspection(FACTORY, BATCH, request, 1557L);

        QualityInspection saved = (QualityInspection) result.get("inspection");
        Map<?, ?> snapshot = (Map<?, ?>) saved.getCustomFields();
        Map<?, ?> item = (Map<?, ?>) ((List<?>) snapshot.get("items")).get(0);
        assertEquals("NOT_ANSWERED", item.get("status"));
        assertNull(item.get("value"));
        assertEquals(false, item.get("isRequired"));
        verify(qualityInspectionService).createInspection(eq(FACTORY), any(QualityInspection.class));
    }

    @Test
    void staleRevisionUnknownAnswerAndDuplicateAnswerAreRejectedBeforeSave() {
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        assertThrows(BusinessException.class, () -> service.submitDynamicInspection(FACTORY, BATCH,
                request(revision + "-stale", "binding-temp", "item-temp", 3, "5"), 1557L));
        assertThrows(BusinessException.class, () -> service.submitDynamicInspection(FACTORY, BATCH,
                request(revision, "unknown", "item-temp", 3, "5"), 1557L));
        DynamicQualityInspectionRequest duplicate = request(revision, "binding-temp", "item-temp", 3, "5");
        DynamicQualityInspectionRequest.Answer second = new DynamicQualityInspectionRequest.Answer();
        second.setBindingId("binding-temp"); second.setItemId("item-temp"); second.setItemVersion(3); second.setValue("6");
        duplicate.setAnswers(List.of(duplicate.getAnswers().get(0), second));
        assertThrows(BusinessException.class, () -> service.submitDynamicInspection(FACTORY, BATCH, duplicate, 1557L));
        verify(qualityInspectionService, never()).createInspection(anyString(), any(QualityInspection.class));
    }

    @Test
    void crossFactoryBatchAndLegacyBoundProductAreRejectedWithoutSave() {
        when(productionBatchRepository.findByIdAndFactoryId(1885L, OTHER_FACTORY)).thenReturn(Optional.empty());
        assertThrows(RuntimeException.class, () -> service.getDynamicQualityForm(OTHER_FACTORY, BATCH));
        when(productionBatchRepository.findById(1885L)).thenReturn(Optional.of(batch));
        Map<String, Object> legacy = Map.of("sampleSize", 1, "passCount", 1, "failCount", 0, "result", "PASS");
        assertThrows(BusinessException.class, () -> service.submitInspection(FACTORY, BATCH, legacy));
        verify(qualityInspectionService, never()).createInspection(anyString(), any(QualityInspection.class));
    }

    @Test
    void revisionIsBoundToBatchAndCannotBeReplayedOnAnotherBatch() {
        String revisionA = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        ProductionBatch batchB = ProductionBatch.builder().id(1886L).factoryId(FACTORY).batchNumber("PB-1886")
                .productTypeId("QA-PRODUCT").productName("QA product").build();
        when(productionBatchRepository.findByIdAndFactoryId(1886L, FACTORY)).thenReturn(Optional.of(batchB));
        assertThrows(BusinessException.class, () -> service.submitDynamicInspection(FACTORY, "1886",
                request(revisionA, "binding-temp", "item-temp", 3, "5"), 1557L));
        verify(qualityInspectionService, never()).createInspection(anyString(), any(QualityInspection.class));
    }

    // ------------------------------------------- 工厂开关 quality.inspection.fail_scope (2026-11-11)

    private QualityInspection submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity severity, String scope) {
        binding.getQualityCheckItem().setSeverity(severity);
        // 阈值中心桩: 只回答这一个 key; scope == null = 没有任何行 (按代码默认 = 迁移默认)
        com.cretas.aims.service.canvas.ThresholdResolverService thresholds =
                mock(com.cretas.aims.service.canvas.ThresholdResolverService.class);
        lenient().when(thresholds.getString(eq(FACTORY), eq(com.cretas.aims.service.canvas.ThresholdKeys.QUALITY_INSPECTION_FAIL_SCOPE), any()))
                .thenAnswer(inv -> scope != null ? scope : inv.getArgument(2));
        ReflectionTestUtils.setField(service, "disciplinePolicy",
                new com.cretas.aims.service.discipline.FactoryDisciplinePolicy(thresholds));
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        DynamicQualityInspectionRequest failing = request(revision, "binding-temp", "item-temp", 3, "15");
        failing.setNotes("中心温度超标");
        Map<String, Object> result = service.submitDynamicInspection(FACTORY, BATCH, failing, 1557L);
        lastResult = result;
        return (QualityInspection) result.get("inspection");
    }

    private Map<String, Object> lastResult;

    @Test
    void defaultScopeMinorOnlyFailureIsConditionalAndFlaggedForTheQualityManager() {
        QualityInspection saved = submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.MINOR, null);

        assertEquals("CONDITIONAL", saved.getResult());
        // 计数跟整张结论走: 不判整张不合格 ⇒ 合格率 100, 处置建议才不会按 0% 给「报废」(独立审查 F1)
        assertEquals(BigDecimal.ZERO, saved.getFailCount());
        assertEquals(0, new BigDecimal("100").compareTo(saved.getPassRate()));
        Map<?, ?> snapshot = (Map<?, ?>) saved.getCustomFields();
        assertEquals(true, snapshot.get("reviewRequired"));
        assertEquals(List.of("中心温度"), snapshot.get("reviewItems"));
        assertEquals("MINOR_FOR_REVIEW", snapshot.get("failScope"));
        Map<?, ?> item = (Map<?, ?>) ((List<?>) snapshot.get("items")).get(0);
        assertEquals("FAIL", item.get("status"));
        assertEquals("MINOR", item.get("severity"));
        assertEquals(true, item.get("reviewRequired"));
        assertEquals(true, lastResult.get("reviewRequired"));
        assertTrue(((String) lastResult.get("reviewMessage")).contains("质量经理"));
    }

    @Test
    void defaultScopeMajorFailureStillFailsTheWholeSheet() {
        QualityInspection saved = submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.MAJOR, null);
        assertEquals("FAIL", saved.getResult());
        assertNull(((Map<?, ?>) saved.getCustomFields()).get("reviewRequired"));
        assertNull(lastResult.get("reviewRequired"));
    }

    @Test
    void defaultScopeCriticalOrUnratedFailureFailsTheWholeSheet() {
        assertEquals("FAIL", submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.CRITICAL, null).getResult());
        assertEquals("FAIL", submitOutOfRange(null, null).getResult());
    }

    @Test
    void anyItemScopeRestoresTheOldRuleMinorFailureFailsTheSheet() {
        QualityInspection saved = submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.MINOR, "ANY_ITEM");
        assertEquals("FAIL", saved.getResult());
        assertNull(((Map<?, ?>) saved.getCustomFields()).get("reviewRequired"));
    }

    @Test
    void criticalOnlyScopeSendsMajorFailureToReviewButCriticalAndUnratedStillFail() {
        assertEquals("CONDITIONAL", submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.MAJOR, "CRITICAL_ONLY").getResult());
        assertEquals("FAIL", submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.CRITICAL, "CRITICAL_ONLY").getResult());
        assertEquals("FAIL", submitOutOfRange(null, "CRITICAL_ONLY").getResult());
    }

    @Test
    void anUnrecognisedScopeIsReadAsTheStrictestRule() {
        assertEquals("FAIL", submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.MINOR, "LENIENT").getResult());
    }

    @Test
    void reviewOnlySheetNotifiesTheConfiguredQualityManagerButAFailDoesNot() {
        com.cretas.aims.service.NotificationService notifications = mock(com.cretas.aims.service.NotificationService.class);
        ReflectionTestUtils.setField(service, "reviewNotificationService", notifications);

        submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.MINOR, null);
        verify(notifications).sendByPolicy(eq(FACTORY),
                eq(com.cretas.aims.service.canvas.ThresholdKeys.QUALITY_NOTIFY_INSPECTION_REVIEW),
                eq(List.of(com.cretas.aims.entity.enums.FactoryUserRole.quality_manager)),
                contains("PB-1885"), contains("中心温度"), any(), eq("QUALITY_INSPECTION_REVIEW"), any());

        org.mockito.Mockito.clearInvocations(notifications);
        submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.MAJOR, null);   // 整张 FAIL: 走原来的告警, 不发这条
        verify(notifications, never()).sendByPolicy(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void conditionalInspectionResolvesTheNotificationNameAfterCreatingTheInspection() {
        NotificationService notifications = mock(NotificationService.class);
        ReflectionTestUtils.setField(service, "reviewNotificationService", notifications);
        binding.getQualityCheckItem().setSeverity(com.cretas.aims.entity.enums.QualitySeverity.MINOR);
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        String snapshot = "__RAW_WORKFLOW_OWNER__RMT-F006";
        batch.setProductName(snapshot);
        RawMaterialType rawType = new RawMaterialType();
        rawType.setName("鲜牛腱");
        when(rawMaterialTypeRepository.findByIdAndFactoryId("RMT-F006", FACTORY))
                .thenReturn(Optional.of(rawType));
        DynamicQualityInspectionRequest failing = request(revision, "binding-temp", "item-temp", 3, "15");
        failing.setNotes("中心温度超标");

        Map<String, Object> result = service.submitDynamicInspection(FACTORY, BATCH, failing, 1557L);

        assertEquals("CONDITIONAL", ((QualityInspection) result.get("inspection")).getResult());
        var ordered = inOrder(qualityInspectionService, rawMaterialTypeRepository, notifications);
        ordered.verify(qualityInspectionService).createInspection(eq(FACTORY), any(QualityInspection.class));
        ordered.verify(rawMaterialTypeRepository).findByIdAndFactoryId("RMT-F006", FACTORY);
        ordered.verify(notifications).sendByPolicy(eq(FACTORY), any(), any(),
                eq("质检待决定：鲜牛腱 (PB-1885)"), any(), any(), eq("QUALITY_INSPECTION_REVIEW"), any());
        verify(rawMaterialTypeRepository).findByIdAndFactoryId("RMT-F006", FACTORY);
        assertEquals(snapshot, batch.getProductName());
    }

    @Test
    void insideATransactionTheNotificationWaitsForCommitAndRunsInItsOwnNewTransaction() {
        com.cretas.aims.service.NotificationService notifications = mock(com.cretas.aims.service.NotificationService.class);
        org.springframework.transaction.PlatformTransactionManager txm = mock(org.springframework.transaction.PlatformTransactionManager.class);
        when(txm.getTransaction(any())).thenReturn(new org.springframework.transaction.support.SimpleTransactionStatus());
        ReflectionTestUtils.setField(service, "reviewNotificationService", notifications);
        ReflectionTestUtils.setField(service, "reviewNotificationTx", txm);
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.MINOR, null);
            // 提交前一条都不发 (质检事务可能回滚)
            verify(notifications, never()).sendByPolicy(any(), any(), any(), any(), any(), any(), any(), any());

            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                    .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);

            org.mockito.ArgumentCaptor<org.springframework.transaction.TransactionDefinition> def =
                    org.mockito.ArgumentCaptor.forClass(org.springframework.transaction.TransactionDefinition.class);
            verify(txm).getTransaction(def.capture());
            // 原事务已提交: 必须新开 (REQUIRES_NEW), 否则通知行加入一个不再提交的事务而静默丢失 (复审 A1)
            assertEquals(org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW,
                    def.getValue().getPropagationBehavior());
            verify(notifications).sendByPolicy(eq(FACTORY), any(), any(), any(), any(), any(), any(), any());
            verify(txm).commit(any());
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void aFailingNotificationDoesNotFailTheSubmission() {
        com.cretas.aims.service.NotificationService notifications = mock(com.cretas.aims.service.NotificationService.class);
        when(notifications.sendByPolicy(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("通知服务挂了"));
        ReflectionTestUtils.setField(service, "reviewNotificationService", notifications);

        assertEquals("CONDITIONAL", submitOutOfRange(com.cretas.aims.entity.enums.QualitySeverity.MINOR, null).getResult());
    }

    @Test
    void aPassingMinorItemIsStillAPlainPass() {
        binding.getQualityCheckItem().setSeverity(com.cretas.aims.entity.enums.QualitySeverity.MINOR);
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        Map<String, Object> result = service.submitDynamicInspection(FACTORY, BATCH,
                request(revision, "binding-temp", "item-temp", 3, "5"), 1557L);
        assertEquals("PASS", ((QualityInspection) result.get("inspection")).getResult());
        assertNull(result.get("reviewRequired"));
    }

    // ---- 2026-11-14 逐项上下限判定边界: 等于上限/下限合格, 超出一点即不合格, 缺上限/缺下限只判有的那一侧 ----

    private String verdictFor(BigDecimal min, BigDecimal max, String value) {
        binding.getQualityCheckItem().setMinValue(min);
        binding.getQualityCheckItem().setMaxValue(max);
        String revision = (String) service.getDynamicQualityForm(FACTORY, BATCH).get("standardRevision");
        DynamicQualityInspectionRequest request = request(revision, "binding-temp", "item-temp", 3, value);
        request.setNotes("边界测试");
        Map<String, Object> result = service.submitDynamicInspection(FACTORY, BATCH, request, 1557L);
        return ((QualityInspection) result.get("inspection")).getResult();
    }

    @Test
    void valueEqualToUpperOrLowerLimitPasses() {
        assertEquals("PASS", verdictFor(BigDecimal.ZERO, BigDecimal.TEN, "10"));
        assertEquals("PASS", verdictFor(BigDecimal.ZERO, BigDecimal.TEN, "0"));
        assertEquals("PASS", verdictFor(BigDecimal.ZERO, BigDecimal.TEN, "10.0000"));
    }

    @Test
    void valueJustOutsideEitherLimitFails() {
        assertEquals("FAIL", verdictFor(BigDecimal.ZERO, BigDecimal.TEN, "10.01"));
        assertEquals("FAIL", verdictFor(BigDecimal.ZERO, BigDecimal.TEN, "-0.01"));
    }

    @Test
    void missingUpperLimitOnlyChecksLowerSide() {
        assertEquals("PASS", verdictFor(new BigDecimal("5"), null, "9999"));
        assertEquals("PASS", verdictFor(new BigDecimal("5"), null, "5"));
        assertEquals("FAIL", verdictFor(new BigDecimal("5"), null, "4.99"));
    }

    @Test
    void missingLowerLimitOnlyChecksUpperSide() {
        assertEquals("PASS", verdictFor(null, new BigDecimal("5"), "-9999"));
        assertEquals("PASS", verdictFor(null, new BigDecimal("5"), "5"));
        assertEquals("FAIL", verdictFor(null, new BigDecimal("5"), "5.01"));
    }
}
