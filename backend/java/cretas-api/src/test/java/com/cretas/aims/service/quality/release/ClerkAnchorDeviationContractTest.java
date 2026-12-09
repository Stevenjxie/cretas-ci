package com.cretas.aims.service.quality.release;

import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.entity.foodsafety.HaccpMonitoringRecord;
import com.cretas.aims.repository.*;
import com.cretas.aims.repository.foodsafety.HaccpMonitoringRecordRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.service.foodsafety.ccp.CcpDeviationScope;
import com.cretas.aims.service.foodsafety.ccp.CcpOpenDeviationLookup;
import com.cretas.aims.service.wip.ClerkSemiAnchors;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ClerkAnchorDeviationContractTest {
    private static final String F = "F", A = "ABCDEFGH-plan-a", B = "ABCDEFGH-plan-b", P = "PRODUCT1";
    private static ProductionPlan plan(String id) { var p = new ProductionPlan(); p.setId(id); return p; }
    private static SemiFinishedInventory semi(long id, String no) {
        return SemiFinishedInventory.builder().id(id).factoryId(F).productTypeId(P).intermediateBatchNo(no)
                .producedQuantity(BigDecimal.TEN).consumedQuantity(BigDecimal.ZERO).availableQuantity(BigDecimal.TEN)
                .status(SemiFinishedInventory.Status.AVAILABLE).build();
    }
    private static ProductionPlanRepository plans() {
        var repo = mock(ProductionPlanRepository.class);
        when(repo.findByFactoryIdAndIdStartingWith(F, "ABCDEFGH")).thenReturn(List.of(plan(A), plan(B)));
        return repo;
    }

    @Test void lookupUsesTheCompleteOwnerInsteadOfTheCommonPrefix() {
        var records = mock(HaccpMonitoringRecordRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var lookup = new CcpOpenDeviationLookup(records, batches);
        lookup.setPlanRepo(plans());
        when(records.findOpenDeviationsByBatchNumbers(eq(F), anyCollection())).thenReturn(List.of());
        when(records.findOpenDeviationsByPlanIds(eq(F), anyCollection())).thenAnswer(inv -> {
            Set<?> ids = Set.copyOf(inv.getArgument(1));
            return ids.contains(B) ? List.of(HaccpMonitoringRecord.builder().id(1L).build()) : List.of();
        });
        assertThat(lookup.openDeviationsForSemi(F, semi(1, ClerkSemiAnchors.current(A, P)))).isZero();
        verify(records, never()).findOpenDeviationsByPlanIdPrefix(anyString(), anyString());
        assertThat(lookup.openDeviationsForSemi(F, semi(2, ClerkSemiAnchors.current(B, P)))).isEqualTo(1);
    }

    @Test void holdDoesNotTakeTheOtherPlansOrAmbiguousLegacyStock() {
        var stock = mock(SemiFinishedInventoryRepository.class);
        var materials = mock(MaterialBatchRepository.class);
        var finished = mock(FinishedGoodsBatchRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var scope = mock(CcpDeviationScope.class);
        when(scope.of(eq(F), eq(A), isNull(), isNull(), isNull())).thenReturn(CcpDeviationScope.Scope.WHOLE_PLAN);
        var own = semi(1, ClerkSemiAnchors.current(A, P));
        var other = semi(2, ClerkSemiAnchors.current(B, P));
        var legacy = semi(3, ClerkSemiAnchors.legacy(A, P));
        when(stock.findByFactoryIdAndBatchNoOrAnchorPrefixForHold(eq(F), anyCollection(), anyString()))
                .thenReturn(List.of(own, other, legacy));
        when(stock.lockForDeviationHold(eq(F), anyCollection())).thenAnswer(inv -> {
            java.util.Collection<?> ids = inv.getArgument(1);
            return List.of(own, other, legacy).stream().filter(s -> ids.contains(s.getId())).toList();
        });
        when(batches.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(F, A)).thenReturn(List.of());
        when(finished.lockForDeviationHold(eq(F), anyCollection(), anyCollection())).thenReturn(List.of());
        var hold = new QcDeviationHold(stock, materials, finished, batches, scope);
        hold.setPlanRepo(plans());
        assertThat(hold.holdForDeviation(F, null, null, A, null).semiRows()).isEqualTo(1);
        verify(stock).save(own);
        verify(stock, never()).save(other);
        verify(stock, never()).save(legacy);
    }

    @Test void holdFindsUncontestedShortPlanCreatedAfterCutover() {
        String id = "ABCDEFGH";
        var stock = mock(SemiFinishedInventoryRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var materials = mock(MaterialBatchRepository.class);
        var finished = mock(FinishedGoodsBatchRepository.class);
        var scope = mock(CcpDeviationScope.class);
        var plans = mock(ProductionPlanRepository.class);
        var cutover = java.time.LocalDateTime.of(2026, 12, 2, 12, 0);
        var p = plan(id); p.setCreatedAt(cutover.plusDays(1));
        when(plans.findFullIdClerkAnchorCutover()).thenReturn(cutover);
        when(plans.findByFactoryIdAndIdStartingWith(F, id)).thenReturn(List.of(p));
        when(scope.of(eq(F), eq(id), isNull(), isNull(), isNull())).thenReturn(CcpDeviationScope.Scope.WHOLE_PLAN);
        var own = semi(4, ClerkSemiAnchors.current(id, P));
        when(stock.findByFactoryIdAndBatchNoOrAnchorPrefixForHold(eq(F), anyCollection(), anyString()))
                .thenReturn(List.of(own));
        when(stock.lockForDeviationHold(eq(F), anyCollection())).thenReturn(List.of(own));
        when(batches.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(F, id)).thenReturn(List.of());
        when(finished.lockForDeviationHold(eq(F), anyCollection(), anyCollection())).thenReturn(List.of());
        var hold = new QcDeviationHold(stock, materials, finished, batches, scope);
        hold.setPlanRepo(plans);
        assertThat(hold.holdForDeviation(F, null, null, id, null).semiRows()).isEqualTo(1);
    }

    @Test void holdEscapesWildcardCharactersBeforeQueryingCurrentAnchors() {
        String id = "AB_%CDEFGH-other";
        var stock = mock(SemiFinishedInventoryRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var scope = mock(CcpDeviationScope.class);
        when(scope.of(eq(F), eq(id), isNull(), isNull(), isNull())).thenReturn(CcpDeviationScope.Scope.WHOLE_PLAN);
        when(batches.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(F, id)).thenReturn(List.of());
        var hold = new QcDeviationHold(stock, mock(MaterialBatchRepository.class),
                mock(FinishedGoodsBatchRepository.class), batches, scope);
        hold.setPlanRepo(mock(ProductionPlanRepository.class));
        hold.holdForDeviation(F, null, null, id, null);
        verify(stock).findByFactoryIdAndBatchNoOrAnchorPrefixForHold(eq(F), anyCollection(),
                eq("CLK-SEMI-AB\\_\\%CDEFGH-other-"));
    }

    @Test void legacyStockThatAlsoFitsAnotherPlansCurrentAnchorIsConservativelyHeld() {
        var stock = mock(SemiFinishedInventoryRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var scope = mock(CcpDeviationScope.class);
        var repo = mock(ProductionPlanRepository.class);
        var cutover = java.time.LocalDateTime.of(2026, 12, 2, 12, 0);
        var oldPlan = plan(A); oldPlan.setCreatedAt(cutover.minusDays(1));
        var newPlan = plan("ABCDEFGH-X"); newPlan.setCreatedAt(cutover.plusDays(1));
        when(repo.findFullIdClerkAnchorCutover()).thenReturn(cutover);
        when(repo.findByFactoryIdAndIdStartingWith(F, "ABCDEFGH")).thenReturn(List.of(oldPlan, newPlan));
        when(scope.of(eq(F), eq(A), isNull(), isNull(), isNull())).thenReturn(CcpDeviationScope.Scope.WHOLE_PLAN);
        var shared = semi(5, ClerkSemiAnchors.legacy(A, "X-1234"));
        shared.setProductTypeId("X-1234");
        when(stock.findByFactoryIdAndBatchNoOrAnchorPrefixForHold(eq(F), anyCollection(), anyString())).thenReturn(List.of());
        when(stock.findExactLegacyAnchorsForHold(F, "CLK-SEMI-ABCDEFGH-")).thenReturn(List.of(shared));
        when(batches.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(F, A)).thenReturn(List.of());
        var hold = new QcDeviationHold(stock, mock(MaterialBatchRepository.class), mock(FinishedGoodsBatchRepository.class), batches, scope);
        hold.setPlanRepo(repo);
        when(stock.lockForDeviationHold(eq(F), anyCollection())).thenReturn(List.of(shared));
        assertThat(hold.holdForDeviation(F, null, null, A, null).semiRows()).isEqualTo(1);
        verify(stock).save(shared);
    }
    @Test void settlementAnchorAfterCutoverIsHeld() {
        String id = "12345678-1234-1234-1234-123456789abc";
        var repo = mock(ProductionPlanRepository.class);
        var cutover = java.time.LocalDateTime.of(2026, 12, 2, 12, 0);
        var p = plan(id); p.setCreatedAt(cutover.plusDays(1));
        when(repo.findFullIdClerkAnchorCutover()).thenReturn(cutover);
        when(repo.findByFactoryIdAndIdStartingWith(F, "12345678")).thenReturn(List.of(p));
        var stock = mock(SemiFinishedInventoryRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var scope = mock(CcpDeviationScope.class);
        when(scope.of(eq(F), eq(id), isNull(), isNull(), isNull())).thenReturn(CcpDeviationScope.Scope.WHOLE_PLAN);
        String anchor = com.cretas.aims.service.production.SettlementSemiStockingService.anchor(id, "abcdef12-1234-1234-1234-123456789abc", 0);
        var row = semi(6, anchor);
        when(stock.findByFactoryIdAndBatchNoOrAnchorPrefixForHold(eq(F), anyCollection(), anyString())).thenReturn(List.of(row));
        when(stock.lockForDeviationHold(eq(F), anyCollection())).thenReturn(List.of(row));
        var hold = new QcDeviationHold(stock, mock(MaterialBatchRepository.class), mock(FinishedGoodsBatchRepository.class), batches, scope);
        hold.setPlanRepo(repo);
        assertThat(hold.holdForDeviation(F, null, null, id, null).semiRows()).isEqualTo(1);
        verify(stock).save(row);
    }
    @Test void ambiguousAnchorDoesNotPreventSavingDeviation() {
        var stock = mock(SemiFinishedInventoryRepository.class);
        var batches = mock(ProductionBatchRepository.class);
        var scope = mock(CcpDeviationScope.class);
        when(scope.of(eq(F), eq(A), isNull(), isNull(), eq("BATCH"))).thenReturn(CcpDeviationScope.Scope.WHOLE_PLAN);
        var shared = semi(7, ClerkSemiAnchors.legacy(A, P));
        when(stock.findExactLegacyAnchorsForHold(F, "CLK-SEMI-ABCDEFGH-")).thenReturn(List.of(shared));
        when(stock.lockForDeviationHold(eq(F), anyCollection())).thenReturn(List.of(shared));
        var hold = new QcDeviationHold(stock, mock(MaterialBatchRepository.class), mock(FinishedGoodsBatchRepository.class), batches, scope);
        hold.setPlanRepo(plans());
        var cps = mock(com.cretas.aims.repository.foodsafety.HaccpCheckpointRepository.class);
        var records = mock(HaccpMonitoringRecordRepository.class);
        var cp = com.cretas.aims.entity.foodsafety.HaccpCheckpoint.builder().id(1L).criticalLimitMin(BigDecimal.TEN).build();
        when(cps.findByFactoryIdAndWorkProcessIdAndActiveTrueOrderByCheckpointCodeAsc(F, "WP")).thenReturn(List.of(cp));
        when(cps.findAllById(any())).thenReturn(List.of(cp));
        when(records.save(any())).thenAnswer(inv -> inv.getArgument(0));
        var service = new com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService(cps, records, batches, mock(FinishedGoodsBatchRepository.class), hold);
        var cmd = new com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService.RecordCommand("BATCH", null, A, "WP", null, "WEB", List.of(new com.cretas.aims.service.foodsafety.ccp.CcpMonitoringService.Reading(1L, BigDecimal.ONE, null)));
        var result = service.record(F, cmd, 1L, "operator");
        assertThat(result.deviationCount()).isEqualTo(1);
        assertThat(result.heldOutputs()).isEqualTo(1);
        verify(records).save(argThat(r -> Boolean.TRUE.equals(r.getIsDeviation())));
        verify(stock).save(shared);
    }
}
