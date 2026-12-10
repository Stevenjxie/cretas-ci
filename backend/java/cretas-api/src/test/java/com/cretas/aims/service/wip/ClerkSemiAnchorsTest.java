package com.cretas.aims.service.wip;

import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.repository.ProductionPlanRepository;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PLAN-ANCHOR-COLLISION-1202 终审 R-7: 新锚连结单入库行的「-序号」都放得进 64 位批号列; 超长计划 id 截断后仍按完整 id 区分。
 * 归属的分界判定 (R-1) 在单测层的形状也钉一下; 真库读数在 ClerkSemiAnchorCollisionPostgresContractTest。
 */
class ClerkSemiAnchorsTest {

    private static final int BATCH_NO_COLUMN = 64;

    @Test
    void anchorsWithTheSettlementSliceSuffixFitTheBatchNumberColumn() {
        String product = "PRODUCT-TYPE-WITH-A-LONG-ID";
        for (String planId : List.of(UUID.randomUUID().toString(), "x".repeat(ClerkSemiAnchors.MAX_PLAN_ID_LENGTH),
                "y".repeat(ClerkSemiAnchors.MAX_PLAN_ID_LENGTH + 1), "z".repeat(200))) {
            String anchor = ClerkSemiAnchors.current(planId, product);
            assertThat(anchor.length()).as(planId).isLessThanOrEqualTo(BATCH_NO_COLUMN - "-999".length());
            assertThat((anchor + "-999").length()).isLessThanOrEqualTo(BATCH_NO_COLUMN);
        }
        String uuid = UUID.randomUUID().toString();
        assertThat(ClerkSemiAnchors.planSegment(uuid)).as("生产的 36 位 UUID 原样保留").isEqualTo(uuid);
    }

    @Test
    void overlongPlanIdsThatShareTheKeptHeadStillGetDistinctAnchors() {
        String head = "P".repeat(30);
        String a = head + "-tail-aaaaaaaaaaaaaaaaaaaa";
        String b = head + "-tail-aaaaaaaaaaaaaaaaaaab";
        String segA = ClerkSemiAnchors.planSegment(a);
        String segB = ClerkSemiAnchors.planSegment(b);
        assertThat(segA).hasSize(ClerkSemiAnchors.MAX_PLAN_ID_LENGTH).contains("~");
        assertThat(segA.substring(0, 25)).isEqualTo(segB.substring(0, 25));
        assertThat(segA).isNotEqualTo(segB);
        // 哈希段 16 位十六进制 (64 位), 不是 32 位
        assertThat(segA.substring(segA.indexOf('~') + 1)).matches("[0-9a-f]{16}");
    }

    @Test
    void overlongPlanIdIsStillRecognisedAsTheOwnerOfItsAnchor() {
        String id = "Q".repeat(60);
        ProductionPlan plan = new ProductionPlan();
        plan.setId(id);
        ProductionPlanRepository repo = mock(ProductionPlanRepository.class);
        when(repo.findByFactoryIdAndIdStartingWith("F", id.substring(0, 8))).thenReturn(List.of(plan));
        assertThat(ClerkSemiAnchors.owner(repo, "F", ClerkSemiAnchors.current(id, "SFI-1")).planId()).isEqualTo(id);
    }

    /** R-1 形状: 分界之后建的同前缀计划不算「可能写过旧锚」; 分界之前建的算。 */
    @Test
    void onlyPlansCreatedBeforeTheCutoverCompeteForALegacyAnchor() {
        LocalDateTime cutover = LocalDateTime.of(2026, 12, 2, 12, 0);
        ProductionPlan a = plan("ABCDEFGH-1111", cutover.minusDays(30));
        ProductionPlan b = plan("ABCDEFGH-2222", cutover.plusMinutes(1));
        ProductionPlanRepository repo = mock(ProductionPlanRepository.class);
        when(repo.findFullIdClerkAnchorCutover()).thenReturn(cutover);
        when(repo.countDeletedByFactoryIdAndIdHead8CreatedBefore(anyString(), anyString(), any())).thenReturn(0L);
        when(repo.findByFactoryIdAndIdStartingWith("F", "ABCDEFGH")).thenReturn(List.of(a, b));

        assertThat(ClerkSemiAnchors.legacyOwnedSolelyBy(repo, "F", a.getId())).isTrue();
        assertThat(ClerkSemiAnchors.legacyOwnedSolelyBy(repo, "F", b.getId())).isFalse();
        assertThat(ClerkSemiAnchors.owner(repo, "F", ClerkSemiAnchors.legacy(a.getId(), "SFI-1")).planId())
                .isEqualTo(a.getId());

        b.setCreatedAt(cutover.minusDays(1));
        assertThat(ClerkSemiAnchors.legacyOwnedSolelyBy(repo, "F", a.getId())).as("对照: B 也早于分界").isFalse();
        b.setCreatedAt(cutover);
        assertThat(ClerkSemiAnchors.legacyOwnedSolelyBy(repo, "F", a.getId())).as("同时间戳不能证明先后").isFalse();
    }

    private static ProductionPlan plan(String id, LocalDateTime createdAt) {
        ProductionPlan plan = new ProductionPlan();
        plan.setId(id);
        plan.setCreatedAt(createdAt);
        return plan;
    }
}
