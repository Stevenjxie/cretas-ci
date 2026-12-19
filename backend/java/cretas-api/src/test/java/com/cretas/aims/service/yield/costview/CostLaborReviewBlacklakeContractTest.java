package com.cretas.aims.service.yield.costview;

import com.cretas.aims.dto.yield.CostLaborReport;
import com.cretas.aims.entity.config.FactoryCostSettings;
import com.cretas.aims.entity.integration.ExternalSourceSnapshot;
import com.cretas.aims.repository.ProductionReportRepository;
import com.cretas.aims.repository.config.FactoryCostSettingsRepository;
import com.cretas.aims.repository.integration.ExternalSourceSnapshotRepository;
import com.cretas.aims.service.integration.ExternalIntegrationService;
import com.cretas.aims.service.integration.ExternalSystem;
import com.cretas.aims.service.processsecret.ProcessSecretAccessService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CostLaborReviewBlacklakeContractTest {
    private final LocalDate day = LocalDate.of(2026, 12, 1);
    @Mock ProductionReportRepository reports;
    @Mock FactoryCostSettingsRepository settings;
    @Mock ExternalIntegrationService integrations;
    @Mock ExternalSourceSnapshotRepository snapshots;
    @Mock ProcessSecretAccessService access;
    @Mock com.cretas.aims.repository.CostLaborRateRuleRepository costRules;
    @Mock com.cretas.aims.repository.PieceRateRuleRepository rules;
    @InjectMocks CostLaborReviewService service;
    private final CostLaborReviewService.Filter filter = new CostLaborReviewService.Filter(day, day, "", "", "");

    private CostLaborReport report(long id, String order, String process) {
        return new CostLaborReport(id, day, "HOURS", null, "p", process, null, "sku", null,
                "internal", order, 1L, null, null, null, 60, 1, null);
    }

    private void source(CostLaborReport... rows) {
        when(reports.findForLaborReview(eq("F"), eq(day), eq(day), anyString(), anyString(), anyString(),
                any(), any(), any())).thenReturn(List.of(rows));
    }

    private void snapshot(String factory) {
        when(integrations.hasActiveIntegration("F", ExternalSystem.BLACKLAKE)).thenReturn(true);
        when(snapshots.findFirstByFactoryIdAndSystemAndDatasetOrderByCollectedAtDesc(
                "F", "blacklake", "project_cost_process")).thenReturn(Optional.of(ExternalSourceSnapshot.builder()
                .factoryId(factory).system("blacklake").dataset("project_cost_process").rowCount(6).payload("""
                [{"detailId":"1","costDate":"2026-12-01","workOrderCode":"WO","processName":"Pack","laborAmount":"12.45","durationSeconds":60},
                 {"detailId":"3","costDate":"2026-12-01","workOrderCode":"D","processName":"Pack","laborAmount":"9","durationSeconds":60},
                 {"detailId":"4","costDate":"2026-12-01","workOrderCode":"D","processName":"Pack","laborAmount":"7","durationSeconds":60},
                 {"detailId":"5","costDate":"2026-12-01","workOrderCode":"Z","processName":"Pack","laborAmount":0,"durationSeconds":0},
                 {"detailId":"6","costDate":"2026-12-01","workOrderCode":"R","processName":"Pack","laborAmount":"3.335","durationSeconds":null},
                 {"detailId":"2","costDate":"2026-12-02","workOrderCode":"OTHER","processName":"Pack","laborAmount":99,"durationSeconds":60}]
                """).build()));
    }

    @Test void matchesOnlyExactTripleAndTotalsComparableRows() {
        source(report(1, "WO", "Pack"), report(2, "WO", "Cut"), report(3, "OTHER", "Pack"),
                report(4, "X", "Pack"), report(5, null, "Pack"));
        snapshot("F");
        var rates = mock(FactoryCostSettings.class);
        when(rates.getLaborHourlyRate()).thenReturn(new BigDecimal("20"));
        when(settings.findByFactoryId("F")).thenReturn(Optional.of(rates));
        var result = service.review("F", filter, false);
        assertThat(result.rows().getFirst().externalAmount()).isEqualByComparingTo("12.45");
        assertThat(result.rows().getFirst().difference()).isEqualByComparingTo("7.55");
        assertThat(result.externalTotal()).isEqualByComparingTo("12.45");
        assertThat(result.differenceTotal()).isEqualByComparingTo("7.55");
        assertThat(result.rows().subList(1, 5)).allSatisfy(row -> {
            assertThat(row.externalStatus().name()).isEqualTo("UNLINKABLE");
            assertThat(row.externalAmount()).isNull();
            assertThat(row.difference()).isNull();
        });
        var masked = service.review("F", filter, true);
        assertThat(masked.externalTotal()).isNull();
        assertThat(masked.differenceTotal()).isNull();
        assertThat(masked.rows()).allMatch(row -> row.externalAmount() == null && row.difference() == null);
    }

    @Test void duplicateExternalDetailsAreAmbiguousButZeroIsEvidence() {
        source(report(1, "D", "Pack"), report(2, "Z", "Pack"), report(3, "R", "Pack"));
        snapshot("F");
        var result = service.review("F", filter, false);
        assertThat(result.rows().getFirst().externalStatus().name()).isEqualTo("UNLINKABLE");
        assertThat(result.rows().getFirst().externalAmount()).isNull();
        assertThat(result.rows().get(1).externalAmount()).isEqualByComparingTo("0.00");
        assertThat(result.rows().get(2).externalAmount()).isEqualByComparingTo("3.34");
        assertThat(result.externalTotal()).isEqualByComparingTo("3.34");
    }

    @Test void filteredReviewKeepsUniqueCostButRejectsDuplicateOnNextPage() {
        var unique = report(10001, "WO", "Pack");
        var shared = report(10000, "R", "Pack");
        var all = new java.util.ArrayList<>(List.of(unique, shared));
        for (int id = 9999; id > 1; id--) all.add(report(id, "OTHER", "Cut"));
        all.add(report(1, "R", "Pack"));
        when(reports.findForLaborReview(eq("F"), eq(day), eq(day), eq(""), eq(""), eq(""),
                any(), any(), any())).thenAnswer(call -> {
            org.springframework.data.domain.Pageable page = call.getArgument(8);
            return all.stream().skip(page.getOffset()).limit(page.getPageSize()).toList();
        });
        when(reports.findForLaborReview(eq("F"), eq(day), eq(day), eq("p"), eq(""), eq(""),
                any(), any(), any())).thenReturn(List.of(unique, shared));
        snapshot("F");
        var rates = mock(FactoryCostSettings.class);
        when(rates.getLaborHourlyRate()).thenReturn(new BigDecimal("20"));
        when(settings.findByFactoryId("F")).thenReturn(Optional.of(rates));

        var result = service.review("F", new CostLaborReviewService.Filter(day, day, "p", "", ""), false);
        assertThat(result.rows().getFirst().externalAmount()).isEqualByComparingTo("12.45");
        assertThat(result.rows().getFirst().difference()).isEqualByComparingTo("7.55");
        assertThat(result.rows().get(1).externalStatus().name()).isEqualTo("UNLINKABLE");
        assertThat(result.rows().get(1).externalAmount()).isNull();
        assertThat(result.externalTotal()).isEqualByComparingTo("12.45");
        assertThat(result.differenceTotal()).isEqualByComparingTo("7.55");
    }

    @Test void filteredReportCannotClaimSharedCost() {
        var one = report(1, "WO", "Pack");
        source(one, report(2, "WO", "Pack"));
        when(reports.findForLaborReview(eq("F"), eq(day), eq(day), eq("p"), eq(""), eq(""),
                any(), any(), any())).thenReturn(List.of(one));
        snapshot("F");
        var result = service.review("F", new CostLaborReviewService.Filter(day, day, "p", "", ""), false);
        assertThat(result.rows()).hasSize(1);
        assertThat(result.rows().getFirst().externalStatus().name()).isEqualTo("UNLINKABLE");
        assertThat(result.externalTotal()).isNull();
    }

    @Test void noCrossFactoryOrUnauthorizedReadAndNoDuplicateAllocation() {
        source(report(1, "WO", "Pack"));
        assertThat(service.review("F", filter, false).externalTotal()).isNull();
        verifyNoInteractions(snapshots);
        snapshot("X");
        assertThat(service.review("F", filter, false).externalTotal()).isNull();
        snapshot("F");
        var missingRate = service.review("F", filter, false);
        assertThat(missingRate.externalTotal()).isEqualByComparingTo("12.45");
        assertThat(missingRate.differenceTotal()).isNull();
        source(report(1, "WO", "Pack"), report(2, "WO", "Pack"));
        assertThat(service.review("F", filter, false).rows())
                .allMatch(row -> row.externalStatus().name().equals("UNLINKABLE") && row.externalAmount() == null);
    }
}
