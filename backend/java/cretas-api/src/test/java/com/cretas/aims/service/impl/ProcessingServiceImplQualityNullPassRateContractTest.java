package com.cretas.aims.service.impl;

import com.cretas.aims.entity.QualityInspection;
import com.cretas.aims.repository.BatchEquipmentUsageRepository;
import com.cretas.aims.repository.BatchWorkSessionRepository;
import com.cretas.aims.repository.EquipmentAlertRepository;
import com.cretas.aims.repository.EquipmentRepository;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.MaterialConsumptionRepository;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.ProductionAlertRepository;
import com.cretas.aims.repository.ProductionBatchRepository;
import com.cretas.aims.repository.ProductionPlanBatchUsageRepository;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.QualityInspectionRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierRepository;
import com.cretas.aims.repository.SystemLogRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.service.AIAnalysisService;
import com.cretas.aims.service.CacheService;
import com.cretas.aims.service.ProcessingStageRecordService;
import com.cretas.aims.service.QualityInspectionService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageImpl;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;

/**
 * B469: 本月没有检验 / 检验全部没有 pass_rate（待检）时，质量统计与看板的合格率不得是 0
 * （否则看板出现 合格率 0 / 缺陷率 100 / 等级 D）。有检验且 pass_rate 真为 0 时仍是 0。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProcessingServiceImplQualityNullPassRateContractTest {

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
    @Mock private com.cretas.aims.util.BackdateWindowValidator backdateWindowValidator;

    @InjectMocks
    private ProcessingServiceImpl service;

    private static final String F_ID = "F006";

    private QualityInspection inspection(String result, BigDecimal passRate) {
        return QualityInspection.builder()
                .id(java.util.UUID.randomUUID().toString())
                .factoryId(F_ID)
                .inspectionDate(LocalDate.now())
                .sampleSize(BigDecimal.TEN)
                .passRate(passRate)
                .result(result)
                .build();
    }

    private void givenInspections(List<QualityInspection> inspections) {
        lenient().when(qualityInspectionRepository.findByFactoryIdAndDateRange(anyString(), any(), any()))
                .thenReturn(inspections);
        lenient().when(qualityInspectionRepository.findByFactoryId(anyString(), any()))
                .thenReturn(new PageImpl<>(List.of()));
    }

    private Map<String, Object> statistics() {
        LocalDate today = LocalDate.now();
        return service.getQualityStatistics(F_ID, today.withDayOfMonth(1), today);
    }

    private void assertDashboardRatesAreNull(Map<String, Object> dashboard) {
        assertThat(dashboard).containsKeys("passRate", "avgPassRate", "defectRate", "qualityGrade");
        assertThat(dashboard.get("passRate")).isNull();
        assertThat(dashboard.get("avgPassRate")).isNull();
        assertThat(dashboard.get("defectRate")).isNull();
        assertThat(dashboard.get("qualityGrade")).isNull();
    }

    @Test
    @DisplayName("本月无检验：averagePassRate/passRate/defectRate/qualityGrade 为 null，计数为 0")
    void noInspectionsGivesNullRates() {
        givenInspections(List.of());

        Map<String, Object> stats = statistics();
        assertThat(stats).containsKey("averagePassRate");
        assertThat(stats.get("averagePassRate")).isNull();
        assertThat(stats).containsEntry("totalInspections", 0);

        Map<String, Object> dashboard = service.getQualityDashboard(F_ID);
        assertDashboardRatesAreNull(dashboard);
        assertThat(dashboard).containsEntry("totalInspections", 0)
                .containsEntry("passedInspections", 0L)
                .containsEntry("failedInspections", 0L);
    }

    @Test
    @DisplayName("全部待检（pass_rate 全 null）：合格率 null，待检计数保留")
    void allPendingGivesNullRates() {
        givenInspections(List.of(inspection("PENDING", null), inspection("PENDING", null),
                inspection("PENDING", null)));

        Map<String, Object> stats = statistics();
        assertThat(stats.get("averagePassRate")).isNull();
        assertThat(stats).containsEntry("totalInspections", 3).containsEntry("pendingBatches", 3L);

        Map<String, Object> dashboard = service.getQualityDashboard(F_ID);
        assertDashboardRatesAreNull(dashboard);
        assertThat(dashboard).containsEntry("totalInspections", 3);
    }

    @Test
    @DisplayName("真 0（有检验且 pass_rate 都是 0）：仍是 0 / 缺陷率 100 / 等级 D，不被当成 null")
    void realZeroStaysZero() {
        givenInspections(List.of(inspection("FAIL", BigDecimal.ZERO), inspection("FAIL", BigDecimal.ZERO)));

        Map<String, Object> stats = statistics();
        assertThat((BigDecimal) stats.get("averagePassRate")).isEqualByComparingTo("0");

        Map<String, Object> dashboard = service.getQualityDashboard(F_ID);
        assertThat((BigDecimal) dashboard.get("passRate")).isEqualByComparingTo("0");
        assertThat((BigDecimal) dashboard.get("avgPassRate")).isEqualByComparingTo("0");
        assertThat((BigDecimal) dashboard.get("defectRate")).isEqualByComparingTo("100");
        assertThat(dashboard).containsEntry("qualityGrade", "D");
    }

    @Test
    @DisplayName("趋势：无检验日 / 全待检日 passRate 为 null（日期保留），有读数日正常，真 0 仍是 0")
    void trendPointsAreNullWhenNoComputablePassRate() {
        LocalDate today = LocalDate.now();
        LocalDate pendingDay = today.minusDays(1);
        LocalDate zeroDay = today.minusDays(2);
        QualityInspection pending = inspection("PENDING", null);
        pending.setInspectionDate(pendingDay);
        QualityInspection zero = inspection("FAIL", BigDecimal.ZERO);
        zero.setInspectionDate(zeroDay);
        QualityInspection normal = inspection("PASS", BigDecimal.valueOf(90));
        givenInspections(List.of(pending, zero, normal));

        List<Map<String, Object>> trends = service.getQualityTrends(F_ID, 5);

        assertThat(trends).hasSize(6);
        Map<LocalDate, Map<String, Object>> byDate = new java.util.HashMap<>();
        for (Map<String, Object> point : trends) byDate.put((LocalDate) point.get("date"), point);
        assertThat(byDate.get(today.minusDays(5))).containsKey("passRate");
        assertThat(byDate.get(today.minusDays(5)).get("passRate")).isNull();
        assertThat(byDate.get(today.minusDays(5))).containsEntry("inspectionCount", 0);
        assertThat(byDate.get(pendingDay).get("passRate")).isNull();
        assertThat(byDate.get(pendingDay)).containsEntry("inspectionCount", 1);
        assertThat((BigDecimal) byDate.get(zeroDay).get("passRate")).isEqualByComparingTo("0");
        assertThat((BigDecimal) byDate.get(today).get("passRate")).isEqualByComparingTo("90");
    }

    @Test
    @DisplayName("待检混入真读数：只按有 pass_rate 的记录求平均，正常出等级")
    void normalAveragesOnlyReportedRates() {
        givenInspections(List.of(inspection("PASS", BigDecimal.valueOf(100)),
                inspection("PASS", BigDecimal.valueOf(90)), inspection("PENDING", null)));

        Map<String, Object> stats = statistics();
        assertThat((BigDecimal) stats.get("averagePassRate")).isEqualByComparingTo("95");

        Map<String, Object> dashboard = service.getQualityDashboard(F_ID);
        assertThat((BigDecimal) dashboard.get("passRate")).isEqualByComparingTo("95");
        assertThat((BigDecimal) dashboard.get("avgPassRate")).isEqualByComparingTo("95");
        assertThat((BigDecimal) dashboard.get("defectRate")).isEqualByComparingTo("5");
        assertThat(dashboard).containsEntry("qualityGrade", "A");
    }
}
