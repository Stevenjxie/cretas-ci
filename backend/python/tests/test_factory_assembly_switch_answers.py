"""建厂对话第二批厂规开关: 问了才写阈值, 没问到/按系统默认不出现; 题面与选项原文和 Java 访谈一致。"""
import re
from pathlib import Path

from factory_assembly import generation as g

JAVA = Path(__file__).resolve().parents[2] / "java/cretas-api/src/main/java/com/cretas/aims/blueprint/interview/FactoryBuildInterviewService.java"


def _items(d):
    items, skipped = g._factory_switch_thresholds(d)
    return {t["key"]: t["value"] for t in items}, skipped


def test_every_asked_switch_becomes_its_threshold_value():
    d = ("按袋、盒下的计划能不能核对产线产能：按产品净含量折成公斤核对\n"
         "缺料补齐后缺料处理怎么收尾：补齐后系统自动关闭并留痕\n"
         "质检表里次要项不合格怎么判：只有关键项不合格整张才算不合格\n"
         "关键控制点出偏离又分不出工序时扣多少货：只扣出事那一批和用它做出来的货\n"
         "财务批准后的销售订单还能不能取消：能取消，要写原因\n"
         "成品入库实收比报工多怎么办：可以多收，但要写原因\n"
         "插单要不要一律审批：一律审批\n"
         "客供料收货能不能多收：可以多收，按多收规则处理\n")
    got, skipped = _items(d)
    assert got == {
        "production.capacity.package_unit_mode": "NET_CONTENT",
        "shortage.case.close_mode": "AUTO",
        "quality.inspection.fail_scope": "CRITICAL_ONLY",
        "quality.ccp_deviation.hold_scope": "AFFECTED_BATCH_ONLY",
        "sales.order.cancel_after_approval": "1",
        "production.receipt.over_receive_mode": "ALWAYS_WITH_REASON",
        "production.urgent_insert.always_approval": "1",
        "inventory.customer_supplied.allow_over_receive": "1",
    }
    assert skipped == []


def test_negative_choices_are_written_as_explicit_values():
    got, _ = _items("财务批准后的销售订单还能不能取消：不能取消，只能走驳回或退款\n"
                    "插单要不要一律审批：只有影响大的才审批\n"
                    "客供料收货能不能多收：不能多收\n")
    assert got == {"sales.order.cancel_after_approval": "0",
                   "production.urgent_insert.always_approval": "0",
                   "inventory.customer_supplied.allow_over_receive": "0"}


def test_default_or_unasked_answers_write_nothing():
    assert _items("") == ({}, [])
    d = "".join(f"{label}：按系统默认\n" for label in (
        "按袋、盒下的计划能不能核对产线产能", "缺料补齐后缺料处理怎么收尾", "质检表里次要项不合格怎么判", "关键控制点出偏离又分不出工序时扣多少货",
        "财务批准后的销售订单还能不能取消", "成品入库实收比报工多怎么办", "插单要不要一律审批",
        "客供料收货能不能多收"))
    assert _items(d) == ({}, [])
    # 认不出的说法不猜
    assert _items("财务批准后的销售订单还能不能取消：差不多吧") == ({}, [])


def test_over_receive_rate_only_with_the_rate_option_and_as_a_fraction():
    got, skipped = _items("成品入库实收比报工多怎么办：多收不超过一定比例可以收\n允许多收的比例：5%\n")
    assert got == {"production.receipt.over_receive_mode": "WITHIN_RATE",
                   "production.receipt.over_receive_rate": "0.05"}
    assert skipped == []
    got, _ = _items("成品入库实收比报工多怎么办：多收不超过一定比例可以收\n允许多收的比例：12.5%\n")
    assert got["production.receipt.over_receive_rate"] == "0.125"


def test_over_receive_rate_that_cannot_land_is_reported_not_guessed():
    # 没选按比例那一项 -> 不写比例, 如实报告
    got, skipped = _items("成品入库实收比报工多怎么办：不允许多收\n允许多收的比例：5%\n")
    assert got == {"production.receipt.over_receive_mode": "BLOCK"}
    assert skipped == ["允许多收的比例:5%"]
    for ans in ("150%", "0%", "5%到10%", "差不多"):
        got, skipped = _items("成品入库实收比报工多怎么办：多收不超过一定比例可以收\n允许多收的比例：" + ans)
        assert "production.receipt.over_receive_rate" not in got, ans
        assert skipped == ["允许多收的比例:" + ans], ans
    # 没说 / 说没有 = 不报告
    assert _items("成品入库实收比报工多怎么办：多收不超过一定比例可以收\n允许多收的比例：没有\n")[1] == []


def test_labels_and_option_texts_match_the_java_interview():
    """python 按题面 label 和选项原文解析; Java 改了任何一边而这边没跟, 答案就会静默落空。"""
    java = JAVA.read_text(encoding="utf-8")
    for pat, key, options in g._FACTORY_SWITCHES:
        label = pat.pattern.split("[：:]")[0]
        assert f'"{label}"' in java, label
        for prefix, _value in options:
            assert f'"{prefix}"' in java, (label, prefix)
    assert '"允许多收的比例"' in java
    assert re.search(r'"按系统默认"', java)


def test_model_invented_switch_values_never_leak_when_the_user_chose_the_default():
    model = [{"key": "sales.order.cancel_after_approval", "value": "1"},
             {"key": "production.receipt.over_receive_rate", "value": "0.5"},
             {"key": "inventory.turnover.red", "value": "6"}]
    # 用户没问到 / 选按系统默认: 开关 key 一个都不留, 其它阈值原样保留
    assert g._merge_switch_thresholds(model, []) == [{"key": "inventory.turnover.red", "value": "6"}]
    # 用户明确选了: 用户的值覆盖模型的
    items, _ = g._factory_switch_thresholds("财务批准后的销售订单还能不能取消：不能取消，只能走驳回或退款\n")
    merged = g._merge_switch_thresholds(model, items)
    assert {"key": "sales.order.cancel_after_approval", "value": "0"} in merged
    assert {"key": "sales.order.cancel_after_approval", "value": "1"} not in merged
    assert {"key": "production.receipt.over_receive_rate", "value": "0.5"} not in merged
    assert g._merge_switch_thresholds(None, []) == []


def test_the_wiring_uses_the_merge_even_when_no_switch_was_answered():
    import inspect
    src = inspect.getsource(g.generate_configuration)
    assert "_merge_switch_thresholds(parsed['suggestedData'].get('thresholds'), switch_items)" in src


def test_ccp_hold_scope_whole_plan_is_an_explicit_value_and_default_writes_nothing():
    """QC-HOLD-SCOPE-CONFIG-1201: 选「整个计划」写 WHOLE_PLAN; 按系统默认 = 不写 (服务端缺省就是整个计划)。"""
    assert _items("关键控制点出偏离又分不出工序时扣多少货：整个计划的货都扣下待检\n")[0] == {
        "quality.ccp_deviation.hold_scope": "WHOLE_PLAN"}
    assert _items("关键控制点出偏离又分不出工序时扣多少货：按系统默认\n") == ({}, [])
    assert _items("关键控制点出偏离又分不出工序时扣多少货：看情况吧\n") == ({}, [])


def test_quarantine_move_mode_each_choice_and_default_writes_nothing():
    """QC-F4-QUARANTINE-WH-1202: 三个选项各写一个值; 按系统默认 / 认不出 = 不写 (服务端缺省 BLOCK)。"""
    label = "出了问题被扣着的成品挪不挪进隔离仓："
    for answer, value in (("不挪，原地扣着等处理", "BLOCK"),
                          ("可以挪进隔离仓，挪过去仍按原来的扣留记着", "INHERIT_AND_ALLOW"),
                          ("只能走「移入隔离仓」专门操作，挪进去就记成不合格", "QUARANTINE_CHANNEL")):
        assert _items(label + answer + "\n")[0] == {"quality.hold.quarantine_move_mode": value}
    assert _items(label + "按系统默认\n") == ({}, [])
    assert _items(label + "看情况吧\n") == ({}, [])
    # 模型自己编的模式值, 用户没选时不能漏进来
    assert g._merge_switch_thresholds([{"key": "quality.hold.quarantine_move_mode", "value": "QUARANTINE_CHANNEL"}], []) == []


def test_quarantine_warehouse_is_passed_through_verbatim_and_never_guessed():
    assert g._quarantine_warehouse("哪个仓是隔离仓：质检仓\n") == "质检仓"
    assert g._quarantine_warehouse("哪个仓是隔离仓： WH-QC \n") == "WH-QC"
    for ans in ("没有", "按系统默认", "", "不用"):
        assert g._quarantine_warehouse("哪个仓是隔离仓：" + ans + "\n") is None, ans
    assert g._quarantine_warehouse("") is None
    import inspect
    src = inspect.getsource(g.generate_configuration)
    assert "parsed['suggestedData'].pop('quarantineWarehouse', None)" in src
    java = JAVA.read_text(encoding="utf-8")
    assert '"哪个仓是隔离仓"' in java
