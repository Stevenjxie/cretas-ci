package com.cretas.aims.service.config.aiconfig;

import com.cretas.aims.exception.BusinessException;

import java.util.Arrays;
import java.util.List;

import static com.cretas.aims.service.inventory.TradeCaliberSettings.*;

public record TradeCaliberChoice(Policy policy, String value) {
    public TradeCaliberChoice {
        if (policy == null || !policy.accepts(value)) {
            throw new BusinessException(400, "请选择该贸易口径支持的目标值");
        }
    }

    public static TradeCaliberChoice from(String key, String value) {
        return new TradeCaliberChoice(Policy.fromKey(key), value);
    }

    public enum Policy {
        LEDGER(LEDGER_KEY, LEDGER_DEFAULT, "往来台账汇总", "CounterpartyLedgerSummaryService.ledger",
                "按当前设置查看汇总。受限账号仅看可见归属范围的汇总，或隐藏该汇总。明细、应收和余额权限仍按现有规则。"),
        PURCHASE_PRICE(PURCHASE_PRICE_KEY, PURCHASE_PRICE_DEFAULT, "采购单价来源",
                "PurchaseServiceImpl.createPurchaseOrder / updateDraftOrder",
                "影响后续创建和修改采购草稿时记录的单价来源标记。仅改表头时保留原行、数量和单价。"),
        CUSTOMER_AVERAGE(CUSTOMER_AVERAGE_KEY, CUSTOMER_AVERAGE_DEFAULT, "客户成交均价",
                "CustomerPriceOverviewService.list",
                "成交价总览按当前算法重新查询历史。缺少可用数量的成交仍按现有规则处理，原单据保留。");

        private final Definition definition;

        Policy(String key, Enum<?> defaultMode, String label, String reader, String impact) {
            definition = new Definition(key, defaultMode.name(), Arrays.stream(
                    defaultMode.getDeclaringClass().getEnumConstants()).map(Enum::name).toList(), label, reader, impact);
        }

        public Definition definition() {
            return definition;
        }

        boolean accepts(String value) {
            return value != null && definition.allowedValues().contains(value);
        }

        static Policy fromKey(String key) {
            return Arrays.stream(values()).filter(policy -> policy.definition.key().equals(key))
                    .findFirst().orElseThrow(() -> new BusinessException(400, "仅支持已列出的三项贸易口径"));
        }
    }

    public record Definition(String key, String defaultValue, List<String> allowedValues,
                             String label, String reader, String impact) {}
}
