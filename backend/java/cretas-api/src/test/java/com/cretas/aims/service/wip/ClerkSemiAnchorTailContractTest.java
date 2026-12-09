package com.cretas.aims.service.wip;

import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ClerkSemiAnchorTailContractTest {
    private ProductionPlan plan(String id) { ProductionPlan p = new ProductionPlan(); p.setId(id); return p; }

    @Test void shortIdDoesNotStealAmbiguousLegacyAnchor() {
        var repo = mock(ProductionPlanRepository.class);
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH"))
                .thenReturn(List.of(plan("ABCDEFGH"), plan("ABCDEFGH-long")));
        assertThat(ClerkSemiAnchors.owner(repo, "F", ClerkSemiAnchors.current("ABCDEFGH", "PRODUCT1")).resolved()).isFalse();
    }

    @Test void existingIdenticalShortAnchorMustBeOwnedBeforePostingOrDeducting() {
        var repo = mock(ProductionPlanRepository.class);
        var stocks = mock(SemiFinishedInventoryRepository.class);
        String shortId = "ABCDEFGH";
        String anchor = ClerkSemiAnchors.current(shortId, "PRODUCT1");
        when(stocks.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("F", anchor))
                .thenReturn(Optional.of(mock(SemiFinishedInventory.class)));
        when(repo.findByFactoryIdAndIdStartingWith("F", shortId))
                .thenReturn(List.of(plan(shortId), plan("ABCDEFGH-long")));
        assertThatThrownBy(() -> ClerkSemiAnchors.resolve(stocks, repo, "F", shortId, "PRODUCT1"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo("SEMI_ANCHOR_OWNER_UNKNOWN");
                });
        assertThatThrownBy(() -> ClerkSemiAnchors.resolveForDeduction(stocks, repo, "F", shortId, "PRODUCT1", BigDecimal.ONE))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        when(repo.findByFactoryIdAndIdStartingWith("F", shortId)).thenReturn(List.of(plan(shortId)));
        assertThat(ClerkSemiAnchors.resolve(stocks, repo, "F", shortId, "PRODUCT1")).isEqualTo(anchor);
    }

    @Test void shortAnchorCannotBeCreatedWhenItsLegacyOwnerIsAlreadyAmbiguous() {
        var repo = mock(ProductionPlanRepository.class);
        var stocks = mock(SemiFinishedInventoryRepository.class);
        String shortId = "ABCDEFGH";
        when(repo.findByFactoryIdAndIdStartingWith("F", shortId))
                .thenReturn(List.of(plan(shortId), plan("ABCDEFGH-long")));
        assertThatThrownBy(() -> ClerkSemiAnchors.resolve(stocks, repo, "F", shortId, "PRODUCT1"))
                .isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getCode()).isEqualTo(409));
        when(repo.findByFactoryIdAndIdStartingWith("F", shortId)).thenReturn(List.of(plan(shortId)));
        assertThat(ClerkSemiAnchors.resolve(stocks, repo, "F", shortId, "PRODUCT1"))
                .isEqualTo(ClerkSemiAnchors.current(shortId, "PRODUCT1"));
    }

    @Test void overlappingLegacyAndNewAnchorIsNeverSelectedAsLegacy() {
        var repo = mock(ProductionPlanRepository.class);
        var stocks = mock(SemiFinishedInventoryRepository.class);
        var cutover = java.time.LocalDateTime.of(2026, 12, 2, 12, 0);
        var a = plan("ABCDEFGH-old-plan"); a.setCreatedAt(cutover.minusDays(1));
        var b = plan("ABCDEFGH-X"); b.setCreatedAt(cutover.plusDays(1));
        when(repo.findFullIdClerkAnchorCutover()).thenReturn(cutover);
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH")).thenReturn(List.of(a, b));
        String legacy = ClerkSemiAnchors.legacy(a.getId(), "X-1234");
        when(stocks.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("F", legacy))
                .thenReturn(Optional.of(mock(SemiFinishedInventory.class)));
        assertThat(ClerkSemiAnchors.resolve(stocks, repo, "F", a.getId(), "X-1234"))
                .isEqualTo(ClerkSemiAnchors.current(a.getId(), "X-1234"));
    }

    @Test void completeLongAnchorBelongsToLongPlanDespiteEightCharacterPlan() {
        var repo = mock(ProductionPlanRepository.class);
        String longId = "ABCDEFGH-long";
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH"))
                .thenReturn(List.of(plan("ABCDEFGH"), plan(longId)));
        assertThat(ClerkSemiAnchors.owner(repo, "F", ClerkSemiAnchors.current(longId, "PRODUCT1")).planId())
                .isEqualTo(longId);
    }

    @Test void deletedPrefixCannotBeClaimedByLiveShortPlan() {
        var repo = mock(ProductionPlanRepository.class);
        var cutover = java.time.LocalDateTime.of(2026, 12, 2, 12, 0);
        var shortPlan = plan("ABCDEFGH"); shortPlan.setCreatedAt(cutover.minusDays(1));
        when(repo.findFullIdClerkAnchorCutover()).thenReturn(cutover);
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH")).thenReturn(List.of(shortPlan));
        // 删除计划在分界之后创建，不算旧锚写入者，但其新锚仍不能归到在册短计划。
        when(repo.findDeletedIdsByFactoryAndLiteralPrefix("F", "ABCDEFGH")).thenReturn(List.of("ABCDEFGH-X"));
        assertThat(ClerkSemiAnchors.owner(repo, "F", "CLK-SEMI-ABCDEFGH-X-1234").resolved()).isFalse();
    }

    @Test void deletedLongerIdWithEarlyDashDoesNotBecomeTheShortPlan() {
        var repo = mock(ProductionPlanRepository.class);
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABC")).thenReturn(List.of(plan("ABC")));
        when(repo.findDeletedIdsByFactoryAndLiteralPrefix("F", "ABC")).thenReturn(List.of("ABC-X"));
        assertThat(ClerkSemiAnchors.owner(repo, "F", ClerkSemiAnchors.current("ABC-X", "1234")).resolved()).isFalse();
    }

    @Test void emptyPlanSegmentDoesNotBecomeCompanyOwned() {
        var result = ClerkSemiAnchors.owner(mock(ProductionPlanRepository.class), "F", "CLK-SEMI--PRODUCT1");
        assertThat(result.clerkAnchor()).isTrue();
        assertThat(result.resolved()).isFalse();
    }

    @Test void unrelatedDeletedPlanWithSameHeadDoesNotBlockDistinctCurrentAnchor() {
        var repo = mock(ProductionPlanRepository.class);
        String id = "ABCDEFGH-long-plan-a";
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH")).thenReturn(List.of(plan(id)));
        when(repo.findDeletedIdsByFactoryAndLiteralPrefix("F", "ABCDEFGH")).thenReturn(List.of("ABCDEFGH-long-plan-b"));
        assertThat(ClerkSemiAnchors.owner(repo, "F", ClerkSemiAnchors.current(id, "PRODUCT1")).planId()).isEqualTo(id);
    }

    @Test void identicalCurrentAnchorsForShortAndLongIdsAreAmbiguous() {
        var repo = mock(ProductionPlanRepository.class);
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH"))
                .thenReturn(List.of(plan("ABCDEFGH"), plan("ABCDEFGH-X")));
        String anchor = ClerkSemiAnchors.current("ABCDEFGH-X", "1234");
        assertThat(anchor).isEqualTo(ClerkSemiAnchors.current("ABCDEFGH", "X-1234"));
        assertThat(ClerkSemiAnchors.owner(repo, "F", anchor).resolved()).isFalse();
    }

    @Test void shortLongIdCurrentAnchorMayAlsoBeAnotherPlansLegacyAnchor() {
        var repo = mock(ProductionPlanRepository.class);
        var a = plan("ABCDEFGH-X");
        var b = plan("ABCDEFGH-other");
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH")).thenReturn(List.of(a, b));
        String anchor = ClerkSemiAnchors.current(a.getId(), "1234");
        assertThat(anchor).isEqualTo(ClerkSemiAnchors.legacy(b.getId(), "X-1234"));
        assertThat(ClerkSemiAnchors.owner(repo, "F", anchor).resolved()).isFalse();
    }

    @Test void shortPlanCreatedAfterCutoverStillOwnsItsUncontestedAnchor() {
        var repo = mock(ProductionPlanRepository.class);
        var cutover = java.time.LocalDateTime.of(2026, 12, 2, 12, 0);
        var shortPlan = plan("ABCDEFGH");
        shortPlan.setCreatedAt(cutover.plusDays(1));
        when(repo.findFullIdClerkAnchorCutover()).thenReturn(cutover);
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH")).thenReturn(List.of(shortPlan));
        assertThat(ClerkSemiAnchors.owner(repo, "F", ClerkSemiAnchors.current("ABCDEFGH", "PRODUCT1")).planId())
                .isEqualTo("ABCDEFGH");
    }

    @Test void insufficientCurrentAndAmbiguousLegacyMustReject() {
        var plans = mock(ProductionPlanRepository.class);
        var stocks = mock(SemiFinishedInventoryRepository.class);
        String id = "ABCDEFGH-long";
        String current = ClerkSemiAnchors.current(id, "PRODUCT1");
        String legacy = ClerkSemiAnchors.legacy(id, "PRODUCT1");
        var newStock = mock(SemiFinishedInventory.class);
        var oldStock = mock(SemiFinishedInventory.class);
        when(newStock.computeBalance()).thenReturn(BigDecimal.ONE);
        when(oldStock.computeBalance()).thenReturn(BigDecimal.TEN);
        when(stocks.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("F", current)).thenReturn(Optional.of(newStock));
        when(stocks.findForUpdateByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("F", current)).thenReturn(Optional.of(newStock));
        when(stocks.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("F", legacy)).thenReturn(Optional.of(oldStock));
        when(plans.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH"))
                .thenReturn(List.of(plan(id), plan("ABCDEFGH-other")));
        assertThatThrownBy(() -> ClerkSemiAnchors.resolveForDeduction(stocks, plans, "F", id, "PRODUCT1", BigDecimal.TEN))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo("SEMI_LEGACY_ANCHOR_OWNER_UNKNOWN");
                });
        assertThat(ClerkSemiAnchors.resolveForDeduction(stocks, plans, "F", id, "PRODUCT1", BigDecimal.ONE)).isEqualTo(current);
    }
    @Test void settlementAnchorAfterCutoverResolvesCompletePlan() {
        var repo = mock(ProductionPlanRepository.class);
        var cutover = java.time.LocalDateTime.of(2026, 12, 2, 12, 0);
        String id = "12345678-1234-1234-1234-123456789abc";
        var p = plan(id); p.setCreatedAt(cutover.plusDays(1));
        when(repo.findFullIdClerkAnchorCutover()).thenReturn(cutover);
        when(repo.findByFactoryIdAndIdStartingWith("F", "12345678")).thenReturn(List.of(p));
        String anchor = com.cretas.aims.service.production.SettlementSemiStockingService.anchor(id, "abcdef12-1234-1234-1234-123456789abc", 0);
        assertThat(ClerkSemiAnchors.owner(repo, "F", anchor).planId()).isEqualTo(id);
        assertThat(ClerkSemiAnchors.matchesCurrentAnchor(anchor, id)).isTrue();
        var guard = new com.cretas.aims.service.processentry.IntermediateOwnershipGuard(repo,
                mock(com.cretas.aims.repository.ProductionBatchRepository.class),
                mock(com.cretas.aims.repository.CustomerRepository.class));
        assertThat(guard.ofClerkAnchor("F", anchor)).isNotNull();
    }

    @Test void insufficientCurrentBalanceCannotBeRecordedAsFullDeduction() {
        var plans = mock(ProductionPlanRepository.class);
        var stocks = mock(SemiFinishedInventoryRepository.class);
        String id = "ABCDEFGH-long";
        var row = mock(SemiFinishedInventory.class);
        when(row.computeBalance()).thenReturn(BigDecimal.ONE);
        when(plans.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH")).thenReturn(List.of(plan(id)));
        String current = ClerkSemiAnchors.current(id, "PRODUCT1");
        when(stocks.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("F", current)).thenReturn(Optional.of(row));
        when(stocks.findForUpdateByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull("F", current)).thenReturn(Optional.of(row));
        assertThatThrownBy(() -> ClerkSemiAnchors.resolveForDeduction(stocks, plans, "F", id, "PRODUCT1", BigDecimal.TEN))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(409);
                    assertThat(e.getErrorCode()).isEqualTo("SEMI_ANCHOR_INSUFFICIENT");
                    assertThat(e.getActionHint()).isNotBlank();
                });
    }
    @Test void settlementLegacyCannotBeClaimedByShortPlan() {
        var repo = mock(ProductionPlanRepository.class);
        var shortPlan = plan("ABCDEFGH");
        var longPlan = plan("ABCDEFGH-long-plan");
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH")).thenReturn(List.of(shortPlan, longPlan));
        assertThat(ClerkSemiAnchors.owner(repo, "F", "CLK-SEMI-ABCDEFGH-abcdef12-0").resolved()).isFalse();
    }
    @Test void settlementSegmentMayBeNonHex() {
        assertThat(ClerkSemiAnchors.matchesCurrentAnchor("CLK-SEMI-plan-SETTLE01-0", "plan")).isTrue();
    }
}
