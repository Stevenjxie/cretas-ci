"""B275-ZH-INTENT-R2-1202: 选项说明补充 (decision._ORDER_OPTION_DESCRIPTIONS) 的契约测试。

只测说明本身的形状和接线: 意图码在目录里、读写口径和目录一致、两个提示词入口 (Choice 选项 / 粗选目录行)
都带上了说明、说明不被 80 字截断吃掉。⛔ 不测也不加任何句式规则。
"""
import json
from pathlib import Path

import pytest

from ai.matcher import decision

B275_CODES = ["EFFICIENCY_COMPARISON", "REPORT_EFFICIENCY", "SHIPMENT_CREATE", "SHIPMENT_CONFIRM_CREATE",
              "MATERIAL_BATCH_QUERY"]
WRITE_CODES = {"SHIPMENT_CREATE", "SHIPMENT_CONFIRM_CREATE"}
CATALOG = json.loads((Path(decision.__file__).resolve().parents[1] / "data" / "factory-intent-catalog.json")
                     .read_text(encoding="utf-8"))
BY_CODE = {r["intent_code"]: r for r in CATALOG["canonical_intents"]}


@pytest.mark.parametrize("code", B275_CODES)
def test_outline_targets_a_live_catalog_intent(code):
    assert code in BY_CODE and BY_CODE[code].get("is_active", True) is True
    assert code in decision._ORDER_OPTION_DESCRIPTIONS


@pytest.mark.parametrize("code", B275_CODES)
def test_outline_reaches_both_prompt_entrances_untruncated(code):
    row = BY_CODE[code]
    outline = decision._ORDER_OPTION_DESCRIPTIONS[code]
    assert outline in decision.intent_text(row)      # Choice 选项文本
    assert outline in decision._catalog_line(row)    # 粗选 / 合并理解目录行
    # 说明排在原描述 (被截到 80 字) 之前, 不会因为原描述很长而丢失
    assert decision.intent_text(row).split("：", 1)[1].startswith(outline)


def test_outlines_do_not_flip_read_write_direction():
    """读意图的说明不许出现创建/执行字样把它写成写操作, 写意图的说明必须仍是办理动作。"""
    for code in B275_CODES:
        outline = decision._ORDER_OPTION_DESCRIPTIONS[code]
        if code in WRITE_CODES:
            assert "发货单" in outline
        else:
            assert not any(w in outline for w in ("创建", "新建", "生成发货", "审批", "执行"))\
                or code == "REPORT_EFFICIENCY"  # 「生成…报表」是读


def test_confusable_shipment_pair_points_at_each_other():
    assert "确认发货" in decision._ORDER_OPTION_DESCRIPTIONS["SHIPMENT_CREATE"]
    assert "订单" in decision._ORDER_OPTION_DESCRIPTIONS["SHIPMENT_CONFIRM_CREATE"]
    assert "对比" in decision._ORDER_OPTION_DESCRIPTIONS["EFFICIENCY_COMPARISON"]
    assert "对比" in decision._ORDER_OPTION_DESCRIPTIONS["REPORT_EFFICIENCY"]


def test_purchase_order_list_keeps_count_semantics_without_outline():
    # test_ai_decision_layer 钉住它的「单数或列明细」原描述, 本轮不加说明
    assert "PURCHASE_ORDER_LIST" not in decision._ORDER_OPTION_DESCRIPTIONS


def test_existing_order_outlines_unchanged():
    assert decision._ORDER_OPTION_DESCRIPTIONS["ORDER_LIST"] == "列出或计数销售订单，可限定下单日期区间或筛选状态。"
