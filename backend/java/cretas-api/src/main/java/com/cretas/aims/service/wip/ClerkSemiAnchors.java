package com.cretas.aims.service.wip;

import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;

import java.util.ArrayList;
import java.util.List;

/**
 * 逐道录入半成品锚 {@code CLK-SEMI-<计划>-<产品前8位>} 的唯一造锚 / 认锚处 (PLAN-ANCHOR-COLLISION-1202)。
 *
 * <p><b>为什么要改</b>: 旧锚只取计划 id 前 8 位。同一工厂两个计划 id 前 8 位相同 (UUID 按生日碰撞, 同厂 1 万个计划约 1%),
 * 就共用一个锚 —— 也就是共用一行半成品库存: B 计划能领走 A 留下的「成本待补」池, 停产判据和成本也会读到 A 的数。
 *
 * <p><b>现在</b>: 新锚用<b>完整计划 id</b> ({@link #current})。计划 id ≤ 8 位时新旧两种格式本来就一样。
 *
 * <p><b>存量兼容</b>: 已按旧锚 ({@link #legacy}) 建的行, 只有在「本厂内前 8 位只对应本计划一个 (已软删的计划也算在内)」时才算本计划的
 * ({@link #legacyOwnedSolelyBy}), 本计划继续在那一行上入 / 出 / 冲销; 前缀撞了的旧行认不出是谁的, 两个计划都不认,
 * 各自走新锚。
 */
public final class ClerkSemiAnchors {

    public static final String PREFIX = "CLK-SEMI-";

    /** 批号列 intermediate_batch_no 是 64 位; 结单入库行还要再挂 {@code -<序号>}, 计划段留足余量。 */
    static final int MAX_PLAN_ID_LENGTH = 44;

    private static final String NULL_SEGMENT = "00000000";

    private ClerkSemiAnchors() {
    }

    /** 新锚: 完整计划 id + 产品前 8 位。 */
    public static String current(String planId, String productTypeId) {
        return PREFIX + planSegment(planId) + "-" + head8(productTypeId);
    }

    /**
     * 新锚的计划段: 完整计划 id。超过 {@link #MAX_PLAN_ID_LENGTH} 位 (生产是 36 位 UUID, 不会出现) 时取前 35 位 +
     * {@code ~} + 完整 id 的 8 位十六进制哈希, 仍按完整 id 区分, 且放得进 64 位批号列。
     */
    static String planSegment(String planId) {
        if (planId == null) {
            return NULL_SEGMENT;
        }
        if (planId.length() <= MAX_PLAN_ID_LENGTH) {
            return planId;
        }
        return planId.substring(0, 35) + "~" + String.format("%08x", planId.hashCode());
    }

    /** 旧锚 (2026-12-02 之前写入的行): 计划 id 只取前 8 位。只用于读存量, ⛔ 不再用来建新行。 */
    public static String legacy(String planId, String productTypeId) {
        return PREFIX + head8(planId) + "-" + head8(productTypeId);
    }

    /**
     * 本计划自己的锚 (入库 / 出库 / 冲销前定位): 新锚上已有行 ⇒ 新锚; 否则旧锚上有行且旧锚只属于本计划 ⇒ 旧锚;
     * 其余 ⇒ 新锚。仓库为 null (单测未接) ⇒ 新锚。
     */
    public static String resolve(SemiFinishedInventoryRepository sfiRepo, ProductionPlanRepository planRepo,
                                 String factoryId, String planId, String productTypeId) {
        String current = current(planId, productTypeId);
        String legacy = legacy(planId, productTypeId);
        if (legacy.equals(current) || sfiRepo == null || planRepo == null || factoryId == null) {
            return current;
        }
        if (sfiRepo.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(factoryId, current).isPresent()) {
            return current;
        }
        if (sfiRepo.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(factoryId, legacy).isEmpty()) {
            return current;
        }
        return legacyOwnedSolelyBy(planRepo, factoryId, planId) ? legacy : current;
    }

    /** 本厂内计划 id 前 8 位只命中本计划 ⇒ 旧锚上的行是本计划的。命中多个 = 认不出, 返回 false。 */
    public static boolean legacyOwnedSolelyBy(ProductionPlanRepository planRepo, String factoryId, String planId) {
        if (planRepo == null || factoryId == null || planId == null) {
            return false;
        }
        List<ProductionPlan> plans = planRepo.findByFactoryIdAndIdStartingWith(factoryId, head8(planId));
        return plans != null && plans.size() == 1 && planId.equals(plans.get(0).getId())
                && legacyPrefixUnique(planRepo, factoryId, head8(planId));
    }

    /**
     * 旧锚前缀在本厂是否只对应一个计划 —— <b>已软删的计划也算</b>: 它当年也可能在同一个旧锚上留过行, 删了计划不等于
     * 那一行变成了剩下那个计划的。实体查询带 deleted_at 过滤, 这里用含软删的计数再核一遍。
     */
    static boolean legacyPrefixUnique(ProductionPlanRepository planRepo, String factoryId, String head8) {
        return planRepo.countByFactoryIdAndIdHead8IncludingDeleted(factoryId, head8) <= 1;
    }

    /**
     * 锚属于本厂哪个计划: 新锚按完整 id 精确认; 旧锚按前 8 位, 本厂只命中一个才认。
     *
     * @return 计划 id; 不是逐道录入锚或计划段是占位 ⇒ {@link Owner#NOT_CLERK}; 认不出 / 不唯一 ⇒ {@link Owner#AMBIGUOUS}
     */
    public static Owner owner(ProductionPlanRepository planRepo, String factoryId, String anchor) {
        if (anchor == null || !anchor.startsWith(PREFIX)) {
            return Owner.NOT_CLERK;
        }
        String rest = anchor.substring(PREFIX.length());
        int dash = rest.indexOf('-');
        String lookup = dash >= 0 ? rest.substring(0, Math.min(dash, 8)) : head8(rest);
        if (lookup.isEmpty() || rest.startsWith(NULL_SEGMENT + "-")) {
            return Owner.NOT_CLERK;   // 计划 id 为空时造锚的占位段
        }
        List<ProductionPlan> candidates = planRepo.findByFactoryIdAndIdStartingWith(factoryId, lookup);
        if (candidates == null || candidates.isEmpty()) {
            return Owner.AMBIGUOUS;
        }
        ProductionPlan exact = null;
        List<ProductionPlan> legacyMatches = new ArrayList<>();
        for (ProductionPlan plan : candidates) {
            String id = plan.getId();
            if (id == null) {
                continue;
            }
            if (anchor.startsWith(PREFIX + planSegment(id) + "-")) {
                // 一个计划 id 恰好是另一个的「id-」前缀时取更长的那个 (更具体)
                if (exact == null || id.length() > exact.getId().length()) {
                    exact = plan;
                }
            } else if (id.length() > 8 && anchor.startsWith(PREFIX + head8(id) + "-")) {
                legacyMatches.add(plan);
            }
        }
        if (exact != null) {
            return Owner.of(exact);
        }
        // 旧锚: 本厂所有前 8 位相同的计划都算候选, 只有一个才认
        if (legacyMatches.size() == 1) {
            ProductionPlan only = legacyMatches.get(0);
            List<ProductionPlan> samePrefix = planRepo.findByFactoryIdAndIdStartingWith(factoryId, head8(only.getId()));
            if (samePrefix != null && samePrefix.size() == 1
                    && legacyPrefixUnique(planRepo, factoryId, head8(only.getId()))) {
                return Owner.of(only);
            }
        }
        return Owner.AMBIGUOUS;
    }

    /** {@link #owner} 的结果。 */
    public record Owner(ProductionPlan plan, boolean clerkAnchor) {
        public static final Owner NOT_CLERK = new Owner(null, false);
        public static final Owner AMBIGUOUS = new Owner(null, true);

        static Owner of(ProductionPlan plan) {
            return new Owner(plan, true);
        }

        public boolean resolved() {
            return plan != null;
        }

        public String planId() {
            return plan == null ? null : plan.getId();
        }
    }

    static String head8(String s) {
        if (s == null) {
            return NULL_SEGMENT;
        }
        return s.length() <= 8 ? s : s.substring(0, 8);
    }
}
