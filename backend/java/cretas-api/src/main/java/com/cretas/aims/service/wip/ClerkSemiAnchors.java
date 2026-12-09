package com.cretas.aims.service.wip;

import com.cretas.aims.entity.ProductionPlan;
import com.cretas.aims.entity.SemiFinishedInventory;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.ProductionPlanRepository;
import com.cretas.aims.repository.SemiFinishedInventoryRepository;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * 逐道录入半成品锚 {@code CLK-SEMI-<计划>-<产品前8位>} 的唯一造锚 / 认锚处 (PLAN-ANCHOR-COLLISION-1202)。
 *
 * <p><b>为什么要改</b>: 旧锚只取计划 id 前 8 位。同一工厂两个计划 id 前 8 位相同 (UUID 按生日碰撞, 同厂 1 万个计划约 1%),
 * 就共用一个锚 —— 也就是共用一行半成品库存: B 计划能领走 A 留下的「成本待补」池, 停产判据和成本也会读到 A 的数。
 *
 * <p><b>现在</b>: 新锚用<b>完整计划 id</b> ({@link #current})。计划 id ≤ 8 位时新旧两种格式本来就一样。
 *
 * <p><b>存量兼容</b>: 已按旧锚 ({@link #legacy}) 建的行, 只有在「本厂内<b>可能写过旧锚</b>的同前缀计划只有本计划一个」时
 * 才算本计划的 ({@link #legacyOwnedSolelyBy}), 本计划继续在那一行上入 / 出 / 冲销; 前缀撞了的旧行认不出是谁的, 两个计划
 * 都不认, 各自走新锚。「可能写过旧锚」= 完整 id 锚第一次落库 (分界) 时或之前建的计划，以及创建时间未知的计划，
 * 已软删的也算；在不回滚旧代码的前提下，严格晚于分界创建的计划不参与旧锚归属判定。
 */
public final class ClerkSemiAnchors {

    public static final String PREFIX = "CLK-SEMI-";

    /**
     * 计划段上限: 批号列 intermediate_batch_no / process_sheet_rows.batch_number 都是 64 位;
     * 64 − 前缀 9 − 「-」1 − 产品段 8 − 结单入库行的「-<序号>」预留 4 (序号 ≤ 999) = 42。
     */
    static final int MAX_PLAN_ID_LENGTH = 42;

    /** 超长 id 截断时保留的前段长度: 25 + 「~」1 + 16 位十六进制哈希 = 42。 */
    private static final int TRUNCATED_HEAD_LENGTH = 25;

    private static final String NULL_SEGMENT = "00000000";

    private ClerkSemiAnchors() {
    }

    /** 新锚: 完整计划 id + 产品前 8 位。 */
    public static String current(String planId, String productTypeId) {
        return PREFIX + planSegment(planId) + "-" + head8(productTypeId);
    }

    /**
     * 新锚的计划段: 完整计划 id。超过 {@link #MAX_PLAN_ID_LENGTH} 位 (生产是 36 位 UUID, 不会出现) 时取前 25 位 +
     * {@code ~} + 完整 id 的 SHA-256 前 16 位十六进制 (64 位), 仍按完整 id 区分, 且连结单序号放得进 64 位批号列。
     */
    static String planSegment(String planId) {
        if (planId == null) {
            return NULL_SEGMENT;
        }
        if (planId.length() <= MAX_PLAN_ID_LENGTH) {
            return planId;
        }
        return planId.substring(0, TRUNCATED_HEAD_LENGTH) + "~" + sha256Hex16(planId);
    }

    private static String sha256Hex16(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** 旧锚: 计划 id 只取前 8 位。只用于读存量, ⛔ 不再用来建新行。 */
    public static String legacy(String planId, String productTypeId) {
        return PREFIX + head8(planId) + "-" + head8(productTypeId);
    }

    /**
     * 本计划自己的锚 (入库 / 出库 / 冲销前定位): 当前锚已有行时必须能证明归属；否则仅认归属唯一的旧锚，
     * 其余走新锚。新旧格式相同时也不能跳过归属检查。仓库为 null (单测未接) ⇒ 新锚。
     */
    public static String resolve(SemiFinishedInventoryRepository sfiRepo, ProductionPlanRepository planRepo,
                                 String factoryId, String planId, String productTypeId) {
        String current = current(planId, productTypeId);
        String legacy = legacy(planId, productTypeId);
        if (sfiRepo == null || planRepo == null || factoryId == null || planId == null) {
            return current;
        }
        if (sfiRepo.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(factoryId, current).isPresent()) {
            Owner owner = owner(planRepo, factoryId, current);
            if (!owner.resolved() || !planId.equals(owner.planId())) {
                throw unknownAnchorOwner(current);
            }
            return current;
        }
        if (legacy.equals(current)) {
            // 八位及更短计划的当前锚与旧锚相同；即使尚无库存行，也不能创建以后无法区分归属的行。
            Owner owner = owner(planRepo, factoryId, current);
            if (!owner.resolved() || !planId.equals(owner.planId())) {
                throw unknownAnchorOwner(current);
            }
            return current;
        }
        if (sfiRepo.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(factoryId, legacy).isEmpty()) {
            return current;
        }
        if (legacyOwnedSolelyBy(planRepo, factoryId, planId)) {
            Owner owner = owner(planRepo, factoryId, legacy);
            if (owner.resolved() && planId.equals(owner.planId())) {
                return legacy;
            }
        }
        return current;
    }

    /**
     * 扣减前锁定选中的锚；余额不足时返回 409，避免小结按未扣出的数量记账。
     * 带数量的调用在判断余额前锁定当前锚；不带数量的重载保留原先仅检查新锚是否存在的语义。
     */
    public static String resolveForDeduction(SemiFinishedInventoryRepository sfiRepo, ProductionPlanRepository planRepo,
                                             String factoryId, String planId, String productTypeId) {
        return resolveForDeduction(sfiRepo, planRepo, factoryId, planId, productTypeId, null);
    }

    public static String resolveForDeduction(SemiFinishedInventoryRepository sfiRepo, ProductionPlanRepository planRepo,
                                             String factoryId, String planId, String productTypeId, BigDecimal quantity) {
        String anchor = resolve(sfiRepo, planRepo, factoryId, planId, productTypeId);
        String legacy = legacy(planId, productTypeId);
        if (sfiRepo == null || planRepo == null || factoryId == null) {
            return anchor;
        }
        Optional<SemiFinishedInventory> current = quantity == null
                ? sfiRepo.findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(factoryId, anchor)
                : sfiRepo.findForUpdateByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(factoryId, anchor);
        if (current.isPresent() && (quantity == null || current.get().computeBalance().compareTo(quantity) >= 0)) {
            return anchor;
        }
        Optional<SemiFinishedInventory> stranded = sfiRepo
                .findByFactoryIdAndIntermediateBatchNoAndDeletedAtIsNull(factoryId, legacy);
        if (stranded.isPresent() && positive(stranded.get().computeBalance())
                && !(owner(planRepo, factoryId, legacy).resolved()
                     && planId.equals(owner(planRepo, factoryId, legacy).planId()))) {
            throw unknownLegacyOwner(legacy);
        }
        if (quantity != null && quantity.signum() > 0) {
            throw new BusinessException(409, ErrorMessages.text("semiAnchor.insufficient"))
                    .withCode("SEMI_ANCHOR_INSUFFICIENT")
                    .withHint(ErrorMessages.text("semiAnchor.insufficient.hint"));
        }
        return anchor;
    }

    /**
     * 本厂内可能写过旧锚的同前缀计划只有本计划 ⇒ 旧锚上的行是本计划的。多个 / 本计划不在其中 = 认不出, 返回 false。
     */
    public static boolean legacyOwnedSolelyBy(ProductionPlanRepository planRepo, String factoryId, String planId) {
        if (planRepo == null || factoryId == null || planId == null) {
            return false;
        }
        List<ProductionPlan> writers = legacyWriters(planRepo, factoryId, head8(planId));
        return writers != null && writers.size() == 1 && planId.equals(writers.get(0).getId());
    }

    /**
     * 本厂前 8 位 = {@code head8} 且可能写过旧锚的<b>在册</b>计划; 有同前缀且可能写过旧锚的<b>已软删</b>计划时返回
     * {@code null} (那一行可能是它的, 认不出)。分界 = 完整 id 锚第一次落库的时刻，严格晚于分界创建的计划不参与；
     * 还没有分界 (null) 或计划没有建档时间 ⇒ 按可能写过算 (偏保守)。分界是全库第一条长度大于 40 的完整锚的
     * 创建时间，并非部署时间；若回滚到会写旧锚的版本，这一推断失效，必须停止按此分界认旧锚并先核对存量。
     */
    private static List<ProductionPlan> legacyWriters(ProductionPlanRepository planRepo, String factoryId, String head8) {
        LocalDateTime cutover = planRepo.findFullIdClerkAnchorCutover();
        long deleted = cutover == null
                ? planRepo.countDeletedByFactoryIdAndIdHead8(factoryId, head8)
                : planRepo.countDeletedByFactoryIdAndIdHead8CreatedBefore(factoryId, head8, cutover);
        if (deleted > 0) {
            return null;
        }
        List<ProductionPlan> live = planRepo.findByFactoryIdAndIdStartingWith(factoryId, head8);
        if (live == null) {
            return List.of();
        }
        List<ProductionPlan> writers = new ArrayList<>();
        for (ProductionPlan plan : live) {
            if (plan.getId() == null || !head8.equals(head8(plan.getId()))) {
                continue;
            }
            if (cutover == null || plan.getCreatedAt() == null || !plan.getCreatedAt().isAfter(cutover)) {
                writers.add(plan);
            }
        }
        return writers;
    }

    /**
     * 锚属于本厂哪个计划: 新锚按完整 id 精确认; 旧锚按前 8 位, 本厂可能写过旧锚的计划只有一个才认。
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
        if (rest.startsWith(NULL_SEGMENT + "-")) {
            return Owner.NOT_CLERK;   // 计划 id 为空时造锚的占位段
        }
        if (lookup.isEmpty()) {
            return Owner.AMBIGUOUS;   // 空段或以连字符开头的 id 不能冒充公司自有
        }
        List<ProductionPlan> candidates = planRepo.findByFactoryIdAndIdStartingWith(factoryId, lookup);
        if (candidates == null || candidates.isEmpty()) {
            return Owner.AMBIGUOUS;
        }
        ProductionPlan exact = null;
        boolean legacyShaped = false;
        String legacyHead = null;
        for (ProductionPlan plan : candidates) {
            String id = plan.getId();
            if (id == null) {
                continue;
            }
            if (matchesCurrentAnchor(anchor, id)) {
                // 一串锚号也可能同时是短计划和长计划的完整锚，不能以最长前缀猜归属。
                if (exact != null) {
                    return Owner.AMBIGUOUS;
                }
                exact = plan;
            } else if (id.length() > 8 && anchor.startsWith(PREFIX + head8(id) + "-")) {
                legacyShaped = true;
                legacyHead = head8(id);
            }
        }
        if (exact != null) {
            // 已删除计划的完整锚也可能以在册计划 id 加连字符开头，按真实 id 检查，不把其他同前缀计划误拦。
            for (String deletedId : planRepo.findDeletedIdsByFactoryAndLiteralPrefix(factoryId, lookup)) {
                if (matchesCurrentAnchor(anchor, deletedId)) {
                    return Owner.AMBIGUOUS;
                }
            }
            // 任何新锚只要也能表示为旧锚，都必须排除别的旧写入者，包括长度略大于八位的计划。
            String oldPrefix = PREFIX + head8(exact.getId()) + "-";
            if (anchor.startsWith(oldPrefix) && (anchor.length() - oldPrefix.length() <= 8 || legacyShaped)) {
                List<ProductionPlan> writers = legacyWriters(planRepo, factoryId, head8(exact.getId()));
                if (writers == null || writers.size() > 1
                        || (writers.size() == 1 && !exact.getId().equals(writers.get(0).getId()))) {
                    return Owner.AMBIGUOUS;
                }
            }
            return Owner.of(exact);
        }
        // 旧锚: 本厂可能写过旧锚的同前缀计划 (含软删) 只有一个才认
        if (legacyShaped) {
            List<ProductionPlan> writers = legacyWriters(planRepo, factoryId, legacyHead);
            if (writers != null && writers.size() == 1 && writers.get(0).getId().length() > 8) {
                return Owner.of(writers.get(0));
            }
        }
        return Owner.AMBIGUOUS;
    }

    /** 产品段最多八位；结单段为结单 id 的前 1 至 8 位（不含连字符）、连字符及非负序号。 */
    public static boolean matchesCurrentAnchor(String anchor, String planId) {
        if (anchor == null || planId == null) return false;
        String prefix = PREFIX + planSegment(planId) + "-";
        if (!anchor.startsWith(prefix)) return false;
        String suffix = anchor.substring(prefix.length());
        return suffix.length() <= 8 || suffix.matches("[^-]{1,8}-[0-9]+");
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

    private static boolean positive(BigDecimal value) {
        return value != null && value.signum() > 0;
    }

    private static BusinessException unknownLegacyOwner(String anchor) {
        return new BusinessException(409, ErrorMessages.text("semiAnchor.legacyOwnerUnknown", "anchor", anchor))
                .withCode("SEMI_LEGACY_ANCHOR_OWNER_UNKNOWN")
                .withHint(ErrorMessages.text("semiAnchor.legacyOwnerUnknown.hint", "anchor", anchor));
    }

    private static BusinessException unknownAnchorOwner(String anchor) {
        return new BusinessException(409, ErrorMessages.text("semiAnchor.ownerUnknown", "anchor", anchor))
                .withCode("SEMI_ANCHOR_OWNER_UNKNOWN")
                .withHint(ErrorMessages.text("semiAnchor.ownerUnknown.hint", "anchor", anchor));
    }

    static String head8(String s) {
        if (s == null) {
            return NULL_SEGMENT;
        }
        return s.length() <= 8 ? s : s.substring(0, 8);
    }
}
