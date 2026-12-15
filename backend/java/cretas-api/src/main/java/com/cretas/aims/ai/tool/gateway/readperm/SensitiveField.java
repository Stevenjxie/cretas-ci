package com.cretas.aims.ai.tool.gateway.readperm;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * 字段级读权限的四类敏感字段 (AI-LLM-TOOLS-P01 ②)。判定口径见 {@link ToolReadPermissionGate#canView}:
 * 与页面同一判定 (PriceVisibility / StatementAmountAccess), 不写死角色。
 *
 * <p>{@link #global()} 为 true 的类不管工具是否声明都扫 (B365 应收、B382 采购价这类真敏感);
 * 其余只在工具声明了该类时扫, 避免「数量 amount」这类误报。
 */
public enum SensitiveField {
    /** 应收/应付/预收 (AR/AP 页面判定)。 */
    RECEIVABLE(true, List.of("receivable", "payable", "arbalance", "apbalance", "aramount", "apamount",
            "advancereceipt", "应收", "应付", "预收", "余额", "balance")),
    /** 采购单价/采购价 (采购价可见性按权限配置, B382)。 */
    UNIT_PRICE(true, List.of("unitprice", "purchaseprice", "unitcost", "单价", "采购价", "均价", "price", "价")),
    /** 成本。 */
    COST(false, List.of("cost", "成本")),
    /** 报表金额 (收入/利润/毛利/金额, 三张财务报表金额权限)。 */
    AMOUNT(false, List.of("revenue", "profit", "grossmargin", "amount", "收入", "利润", "毛利", "金额", "total", "合计", "总计"));

    private final boolean global;
    private final List<String> keyFragments;

    SensitiveField(boolean global, List<String> keyFragments) {
        this.global = global;
        this.keyFragments = keyFragments;
    }

    public boolean global() {
        return global;
    }

    // Only literal, non-financial keys. Check before normalization so variants remain protected.
    static final List<String> ALLOWLIST = List.of(
            "costume",     // garment
            "收入库时间"    // warehouse receipt timestamp
    );

    public static Optional<SensitiveField> classify(String key) {
        return classify(key, field -> true);
    }

    static Optional<SensitiveField> classify(String key, Predicate<SensitiveField> applies) {
        return classify(key, false, applies);
    }

    static Optional<SensitiveField> classify(String key, boolean purchase, Predicate<SensitiveField> applies) {
        if (key == null || key.isBlank() || ALLOWLIST.contains(key)) return Optional.empty();
        // LeaveBalanceQueryTool reports earnedHours minus usedHours.
        if ("balanceHours".equals(key)) return Optional.empty();
        String normalized = key.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "").replace(" ", "");
        if (purchase && (AMOUNT.keyFragments.stream().anyMatch(normalized::contains)
                || normalized.contains("tax") || normalized.contains("税")) && applies.test(UNIT_PRICE)) {
            return Optional.of(UNIT_PRICE);
        }
        for (SensitiveField field : values()) {
            if (field.keyFragments.stream().anyMatch(normalized::contains) && applies.test(field)) {
                return Optional.of(field);
            }
        }
        return Optional.empty();
    }
}
