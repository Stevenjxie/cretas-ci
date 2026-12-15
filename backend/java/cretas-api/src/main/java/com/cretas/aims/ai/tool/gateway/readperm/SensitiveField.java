package com.cretas.aims.ai.tool.gateway.readperm;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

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
            "advancereceipt", "应收", "应付", "预收")),
    /** 采购单价/采购价 (采购价可见性按权限配置, B382)。 */
    UNIT_PRICE(true, List.of("unitprice", "purchaseprice", "unitcost", "单价", "采购价")),
    /** 成本。 */
    COST(false, List.of("cost", "成本")),
    /** 报表金额 (收入/利润/毛利/金额, 三张财务报表金额权限)。 */
    AMOUNT(false, List.of("revenue", "profit", "grossmargin", "amount", "收入", "利润", "毛利", "金额"));

    private final boolean global;
    private final List<String> keyFragments;

    SensitiveField(boolean global, List<String> keyFragments) {
        this.global = global;
        this.keyFragments = keyFragments;
    }

    public boolean global() {
        return global;
    }

    // Split JSON keys into words before applying the ordered field classifications.
    private static final java.util.regex.Pattern CAMEL = java.util.regex.Pattern.compile("([a-z0-9])([A-Z])");
    private static final java.util.regex.Pattern ACRONYM = java.util.regex.Pattern.compile("([A-Z])([A-Z][a-z])");
    private static final java.util.regex.Pattern SEPARATOR = java.util.regex.Pattern.compile("[^a-z\\p{IsHan}]+");

    public static Optional<SensitiveField> classify(String key) {
        if (key == null || key.isBlank()) {
            return Optional.empty();
        }
        // Split before folding case. In particular yearAmount is not AR + amount.
        String spaced = CAMEL.matcher(key).replaceAll("$1 $2");
        String[] words = SEPARATOR.split(ACRONYM.matcher(spaced).replaceAll("$1 $2").toLowerCase(Locale.ROOT));
        for (SensitiveField field : values()) {
            for (int i = 0; i < words.length; i++) {
                String word = words[i];
                if (field.keyFragments.contains(word)
                        || i + 1 < words.length && field.keyFragments.contains(word + words[i + 1])) {
                    return Optional.of(field);
                }
            }
        }
        return switch (key) {
            case "应收账款", "应付账款", "预收款", "应收余额", "应付余额", "应收金额", "应付金额" -> Optional.of(RECEIVABLE);
            case "采购单价", "平均单价", "含税单价", "采购价格", "最新单价", "90天均价" -> Optional.of(UNIT_PRICE);
            case "总成本", "单位成本", "生产成本", "材料成本" -> Optional.of(COST);
            case "总金额", "销售金额", "销售收入", "营业收入", "净利润", "毛利率", "毛利额" -> Optional.of(AMOUNT);
            default -> Optional.empty();
        };
    }
}
