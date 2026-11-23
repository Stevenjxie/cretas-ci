package com.cretas.aims.service.config.aiconfig;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.cretas.aims.service.config.aiconfig.TradeCaliberChoice.Policy.*;
import static com.cretas.aims.service.inventory.TradeCaliberSettings.*;

final class TradeCaliberGrounding {
    private static final Pattern SPACES = Pattern.compile("[\\p{Z}\\s]+");
    private static final Pattern FINAL_PUNCTUATION = Pattern.compile("[。！!.]$");
    private static final String REQUEST_PREFIX = "(?:请帮我|帮我|请)?";

    private static final Map<TradeCaliberChoice, Form> FORMS = Map.of(
            choice(LEDGER, LedgerMode.SCOPED),
            new Form(List.of("按可见归属范围汇总", "按可见归属范围", "按归属范围汇总"), List.of()),
            choice(LEDGER, LedgerMode.HIDDEN),
            new Form(List.of("隐藏受限账号汇总", "隐藏受限账号的汇总"),
                    List.of("隐藏受限账号往来台账汇总", "隐藏受限账号的往来台账汇总")),
            choice(PURCHASE_PRICE, PurchasePriceMode.SERVER_DETERMINED),
            new Form(List.of("服务端判定", "由服务端判定", "服务端判定单价来源"),
                    List.of("创建采购单时由服务端判定单价来源")),
            choice(PURCHASE_PRICE, PurchasePriceMode.CLIENT_PRESERVED),
            new Form(List.of("保留客户端的单价来源标记", "保留客户端提交的单价来源标记", "客户端兼容"),
                    List.of("创建采购单时保留客户端的单价来源标记", "创建采购单时保留客户端提交的单价来源标记")),
            choice(CUSTOMER_AVERAGE, CustomerAverageMode.QUANTITY_WEIGHTED),
            new Form(List.of("按成交数量加权", "成交数量加权", "数量加权", "加权平均"), List.of()),
            choice(CUSTOMER_AVERAGE, CustomerAverageMode.SIMPLE),
            new Form(List.of("简单平均", "按每笔价格简单平均"), List.of()));

    private static final Map<TradeCaliberChoice.Policy, List<String>> SETTING_NAMES = Map.of(
            LEDGER, List.of("往来台账汇总", "往来台账汇总范围", "台账汇总口径", "台账汇总"),
            PURCHASE_PRICE, List.of("采购单价来源", "采购单价来源口径"),
            CUSTOMER_AVERAGE, List.of("客户成交均价", "客户成交均价算法", "客户成交均价口径"));

    private TradeCaliberGrounding() {}

    /**
     * The reasoning result and the source must independently identify the same explicit selection.
     * Unrecognized phrasing stays at clarification and can be completed with the typed options.
     */
    static boolean supports(TradeCaliberChoice choice, String utterance, String evidence) {
        Form form = FORMS.get(choice);
        if (form == null) {
            return false;
        }
        List<String> settings = Stream.concat(SETTING_NAMES.get(choice.policy()).stream(),
                Stream.of(choice.policy().definition().key())).toList();
        List<String> values = Stream.concat(form.values().stream(), Stream.of(choice.value())).toList();
        String directive = REQUEST_PREFIX + "(?:把|将)?" + alternatives(settings)
                + "(?:改为|改成|调整为|设置为|设为|切换为|切换到|使用|采用)" + alternatives(values);
        String text = FINAL_PUNCTUATION.matcher(normalize(utterance)).replaceFirst("");
        boolean matchedDirective = text.matches(directive);
        boolean matchedStandalone = !form.standalone().isEmpty()
                && text.matches(REQUEST_PREFIX + alternatives(form.standalone()));
        String chosenEvidence = normalize(evidence);
        return (matchedDirective || matchedStandalone)
                && Stream.concat(values.stream(), form.standalone().stream())
                        .map(TradeCaliberGrounding::normalize)
                        .anyMatch(chosenEvidence::contains);
    }

    private static TradeCaliberChoice choice(TradeCaliberChoice.Policy policy, Enum<?> value) {
        return new TradeCaliberChoice(policy, value.name());
    }

    private static String alternatives(List<String> entries) {
        return entries.stream().map(TradeCaliberGrounding::normalize).map(Pattern::quote)
                .collect(Collectors.joining("|", "(?:", ")"));
    }

    private static String normalize(String text) {
        return SPACES.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC)).replaceAll("")
                .toLowerCase(Locale.ROOT);
    }

    private record Form(List<String> values, List<String> standalone) {}
}
