package com.cretas.aims.service.report.impl;

import com.cretas.aims.dto.report.DashboardStatisticsDTO;
import com.cretas.aims.repository.*;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** B469: 没有可算合格率 / 一次通过率时不编造 98.0 / 96.0, 返回 null；有真读数时原样返回。 */
class DashboardStatisticsQualityNullContractTest {

    private static final String FACTORY = "F006";

    private DashboardStatisticsDTO.QualityStatistics quality(BigDecimal avgPassRate, Double firstPassRate) {
        QualityInspectionRepository repo = mock(QualityInspectionRepository.class);
        when(repo.calculateAveragePassRate(eq(FACTORY), any(), any())).thenReturn(avgPassRate);
        when(repo.calculateFirstPassRate(eq(FACTORY), any(), any())).thenReturn(firstPassRate);
        DashboardStatisticsServiceImpl service = new DashboardStatisticsServiceImpl(mock(ProductionPlanRepository.class),
                mock(MaterialBatchRepository.class), mock(UserRepository.class), mock(EquipmentRepository.class),
                mock(SupplierRepository.class), mock(CustomerRepository.class), mock(ProductionBatchRepository.class),
                repo, mock(ShipmentRecordRepository.class));
        return service.getQualityStatisticsAsync(FACTORY).join();
    }

    @Test
    void noPassRateAndNoFirstPassRateAreNullNotFabricated() {
        DashboardStatisticsDTO.QualityStatistics stats = quality(null, null);
        assertThat(stats.getQualityRate()).isNull();
        assertThat(stats.getFirstPassRate()).isNull();
    }

    @Test
    void realReadingsPassThroughIncludingRealZero() {
        DashboardStatisticsDTO.QualityStatistics stats = quality(new BigDecimal("87.50"), 91.0);
        assertThat(stats.getQualityRate()).isEqualTo(87.5);
        assertThat(stats.getFirstPassRate()).isEqualTo(91.0);

        DashboardStatisticsDTO.QualityStatistics zero = quality(BigDecimal.ZERO, 0.0);
        assertThat(zero.getQualityRate()).isEqualTo(0.0);
        assertThat(zero.getFirstPassRate()).isEqualTo(0.0);
    }
}
