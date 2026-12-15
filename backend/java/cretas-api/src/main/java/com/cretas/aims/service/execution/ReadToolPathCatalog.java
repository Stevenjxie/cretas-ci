package com.cretas.aims.service.execution;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 读工具新路径的工具清单 (ARCH-LLM-TOOLS-P2): 工具名 → 绑定的意图码。
 *
 * <p>首批入选条件 (缺一不进): 只读; 已有 B567 读权限声明 (工具级, 见 {@code ToolReadPermissionRegistry});
 * 「说了条件却查宽了」已修或本来就按条件失败 (P0-3); 没有字段级敏感声明 (金额 / 成本 / 单价 / 应收)。
 * 一致性由 {@code ReadToolPathContractTest} 对真实工具类逐个核。
 *
 * <p>第二批 ({@link #SECOND_BATCH}) 是带字段级敏感声明的读工具 (采购单价 / 报表金额)。新路径只负责「选」,
 * 金额能不能看仍由工具自己用现有判定决定 (采购价 = {@code PriceVisibility} 的采购价口径; 报表金额 =
 * {@code StatementAmountAccess}), 这里不另设名单。入选条件: 只读、有工具级读权限声明、工具自身按现有判定拒绝或隐藏金额、
 * 进 {@link #CONDITION_CHECKED} (用户说了本工具表达不了的条件 → 如实拒绝)。
 * 一致性由 {@code ReadToolPathBatch2ContractTest} 核。
 *
 * <p>执行仍按绑定意图走旧的统一入口, 所以这里必须写明意图码; 运行时意图不在用 / 绑定的工具对不上 = 该工具不给模型看。
 */
final class ReadToolPathCatalog {

    private ReadToolPathCatalog() {
    }

    static final Map<String, String> FIRST_BATCH;
    static final Map<String, String> SECOND_BATCH;
    /** 新路径给模型看的全部工具 (首批 + 第二批 + 入库期间汇总), 顺序固定。 */
    static final Map<String, String> OFFERED;

    static final String MEASURE = "measure";
    static final String MEASURE_BATCH_COUNT = "batch_count";
    static final String MEASURE_OUTPUT_QUANTITY = "output_quantity";
    static final String QUERY_MODE = "queryMode";
    static final String MODE_MATERIAL_HISTORY = "material_history";
    static final String MODE_RISE_RANKING = "rise_ranking";

    /**
     * 只在选工具时给模型看的判别参数 (不在工具自己的 schema 里): 模型用枚举说出这句话问的是哪一种,
     * 程序只按枚举值走, 不看句子里的词。
     *
     * @param executable 这些取值本工具能答; 其余取值 = 这句话不归本工具, 回落旧管线
     * @param required   必填: 模型没填 = 没判出 = 回落
     * @param carried    是否随参数带到统一执行入口 (执行入口用完即从参数里拿掉, 不进工具)
     */
    record Discriminator(String name, List<String> values, Set<String> executable, boolean required,
                         boolean carried, String description) {
        Map<String, Object> definition() {
            return Map.of("type", "string", "enum", values, "description", description);
        }
    }

    static final Map<String, Discriminator> DISCRIMINATORS = Map.of(
            "inventory_inbound_summary", new Discriminator(MEASURE,
                    List.of("period_total", "batch_weight"), Set.of("period_total"), true, false,
                    "必填。按入库日期汇总期间原料或成品的入库总重量、数量、批次数选 period_total；"
                            + "指定单个批次的称重记录或重量选 batch_weight（本函数不支持）。"),
            "production_batch_count", new Discriminator(MEASURE,
                    List.of(MEASURE_BATCH_COUNT, MEASURE_OUTPUT_QUANTITY), Set.of(MEASURE_BATCH_COUNT), true, false,
                    "必填。用户要的统计量: 批次的个数选 " + MEASURE_BATCH_COUNT + "; 产量、重量、数量 (公斤、吨、件、箱等) 选 "
                            + MEASURE_OUTPUT_QUANTITY + " (本函数只统计批次个数, 不统计产量)。"),
            "price_history_query", new Discriminator(QUERY_MODE,
                    List.of(MODE_MATERIAL_HISTORY, MODE_RISE_RANKING), Set.of(MODE_MATERIAL_HISTORY, MODE_RISE_RANKING),
                    true, true,
                    "必填。用户问某一种原料的历史采购价 / 报价是否合理选 " + MODE_MATERIAL_HISTORY
                            + " (用户没说是哪种原料也选它, 原料参数留空, 不要猜); 用户问全厂哪些原料涨价最多 / 涨幅排名选 "
                            + MODE_RISE_RANKING + "。"));

    /**
     * 新路径上执行前必须核对「用户有没有提本工具表达不了的条件」的第二批工具 (首批沿用统一执行入口原有的那一份名单)。
     * 没判出来 = 不执行。
     */
    static final Set<String> CONDITION_CHECKED = Set.of("price_history_query", "income_statement_query",
            "inventory_inbound_summary");

    static {
        Map<String, String> first = new LinkedHashMap<>();
        first.put("production_batch_count", "PRODUCTION_BATCH_COUNT_QUERY");
        first.put("material_batch_query", "MATERIAL_BATCH_QUERY");
        first.put("material_low_stock_alert", "MATERIAL_LOW_STOCK_ALERT");
        first.put("quality_stats_query", "QUALITY_STATS");
        first.put("customer_search", "CUSTOMER_SEARCH");
        FIRST_BATCH = Collections.unmodifiableMap(first);
        Map<String, String> second = new LinkedHashMap<>();
        second.put("price_history_query", "PRICE_HISTORY_QUERY");
        second.put("income_statement_query", "INCOME_STATEMENT_QUERY");
        SECOND_BATCH = Collections.unmodifiableMap(second);
        Map<String, String> offered = new LinkedHashMap<>(first);
        offered.putAll(second);
        offered.put("inventory_inbound_summary", "INVENTORY_INBOUND_PERIOD_SUMMARY");
        OFFERED = Collections.unmodifiableMap(offered);
    }

    static boolean contains(String toolName) {
        return toolName != null && OFFERED.containsKey(toolName);
    }
}
