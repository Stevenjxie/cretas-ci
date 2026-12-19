"""B413: inspect the actual model inputs without calling a provider."""
import json
from pathlib import Path

import pytest

from ai.matcher import decision, fallback_combo


@pytest.mark.parametrize("role", ["procurement_manager", "viewer"])
@pytest.mark.parametrize("question", ["2026年11月采购订单有多少单", "2026年12月采购金额是多少"])
def test_purchase_metrics_are_distinct_in_model_options(role, question):
    catalog = Path(decision.__file__).resolve().parents[1] / "data" / "factory-intent-catalog.json"
    rows = json.loads(catalog.read_text(encoding="utf-8"))["canonical_intents"]
    by_code = {row["intent_code"]: row for row in rows if row["is_active"]}
    options = [by_code[code] for code in (
        "PURCHASE_ORDER_LIST", "PURCHASE_ORDER_PERIOD_SUMMARY", "ORDER_LIST"
    )]
    messages = decision.build_choice_messages(question, role, options)
    shortlist = decision.build_shortlist_messages(question, role, options)
    state, choices = fallback_combo.build_aliyun_intent_prompt(
        decision.DecisionMatcher(), question, role, options, None
    )
    criteria = dict(choices)
    assert "单数是筛选后总数" in criteria["PURCHASE_ORDER_LIST"]
    assert "仅查单数选采购订单查询" in criteria["PURCHASE_ORDER_PERIOD_SUMMARY"]
    for prompt in (messages[1]["content"], state,
                   "\n".join(msg["content"] for msg in shortlist)):
        assert question in prompt
        lines = prompt.splitlines()
        count = next(line for line in lines if "PURCHASE_ORDER_LIST" in line)
        amount = next(line for line in lines if "PURCHASE_ORDER_PERIOD_SUMMARY" in line)
        assert "按下单日期" in count and "明细或单数" in count and "单数是筛选后总数" in count
        assert "按下单月份" in amount
        assert "未税采购金额" in amount and "仅查单数选采购订单查询" in amount
        assert "销售订单" in prompt
