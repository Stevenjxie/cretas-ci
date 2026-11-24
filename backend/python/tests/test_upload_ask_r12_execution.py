"""Offline calculation contracts; plans here are inputs, not model accuracy measurements."""
from decimal import Decimal

import pandas as pd
import pytest

from smartbi.services.upload_ask.entity_scan import scan
from smartbi.services.upload_ask.executor import execute
from smartbi.services.upload_ask.plan import Filter, Group, Measure, Order, Plan, Rejected, Share, Time
from smartbi.services.upload_ask.plan_validate import PlanError, SpanUse, validate
from smartbi.services.upload_ask.render import render
from smartbi.services.upload_ask.schema_card import build_card
from tests.test_upload_daily_ask import FIXTURE, number, post, source_rows as frozen_source_rows  # noqa: F401
from tests.test_upload_daily_scopes import F006


def metric(col, agg="sum", **kw):
    return Measure(id=kw.pop("id", "m1"), col=col, agg=agg, **kw)


def source(rows, **attributes):
    frame = pd.DataFrame(rows)
    meta = [{"original_name": col, **spec} for col, spec in attributes.items()]
    return frame, build_card(frame, meta, version="fixture")


def series(wire):
    result = {}
    for chart in wire["charts"]:
        option = chart["option"]
        for item in option["series"]:
            result[item["name"]] = (option["xAxis"]["data"], item["data"], option["yAxis"][item["yAxisIndex"]]["name"])
    return result


@pytest.mark.parametrize("case", FIXTURE["questions"], ids=lambda c: f"{c['locale']}-{c['id']}")
async def test_frozen_upload_old_and_new(monkeypatch, frozen_source_rows, case):  # noqa: F811
    source_rows = frozen_source_rows
    frame, card = source(source_rows)
    locale, qid = case["locale"], case["id"]
    _, old, _, _ = await post(monkeypatch, case["question"], source_rows, locale=locale,
                              answer=case["recordedBody"], complete=case["complete"],
                              plans=[{"intent": "no_metric", "missing": "蒸汽压力"}] if qid == "Q5" else None)
    assert old["success"]
    assert list(frame) == ["日期", "产品ID", "产品名称", "单位", "产量", "良品数", "来源主键"]
    assert len(frame) == 270
    if qid == "Q5":
        assert not old["charts"]
        with pytest.raises(PlanError, match="unknown column"):
            execute(frame, card, Plan(measures=[metric("蒸汽压力")]))
        return
    total = metric("产量")
    if qid == "Q1":
        result = execute(frame, card, Plan(measures=[total]))
        val = result.rows[0].cells[0].value
        assert result.matched_rows == 270 and val == Decimal("35640")
        assert number(str(val), locale) in old["answer"]
    elif qid in {"Q2", "Q3"}:
        group = Group(col="产品ID") if qid == "Q2" else Group(grain="day")
        result = execute(frame, card, Plan(measures=[total], group_by=[group]))
        expected = FIXTURE["byCode" if qid == "Q2" else "byDay"]
        assert {r.keys[0]: r.cells[0].value for r in result.rows} == {k: Decimal(v) for k, v in expected.items()}
        opt = old["charts"][0]["option"]
        assert opt["xAxis"]["data"] == [r.keys[0] for r in result.rows]
        assert opt["series"][0]["data"] == [float(r.cells[0].value) for r in result.rows]
    else:
        result = execute(frame, card, Plan(measures=[metric("产量", "min", per="day")]))
        val = result.rows[0].cells[0]
        assert "2026-08-08" in val.periods and val.value == Decimal("376.32")
        assert number(str(val.value), locale) in old["answer"]


def test_day_first_not_mean_of_rows():
    frame, card = source([{"日期": d, "产量": v} for d, v in [
        ("2026-09-01", 10), ("2026-09-01", 10), ("2026-09-03", 4), (None, 800)]])
    cell = execute(frame, card, Plan(measures=[metric("产量", "mean", per="day")])).rows[0].cells[0]
    assert cell.value == 12 and cell.denominator == 2


def test_q02_rate_and_time_axis():
    name = "出成率(良品/(良品+废品+次品))"
    frame, card = source([{"日期": d, "周": "W40", "良品kg": g, "废品kg": w, "次品kg": s, name: 0.8}
                          for d, g, w, s in [("2026-10-01", 16868.2, 153, 0), ("2026-10-02", 300405.1, 7484.3, 771.6)]])
    c = card.fields[name]
    rate = metric(name, "ratio", num=c.num, den=c.den)
    assert c.den == ("良品kg", "废品kg", "次品kg")
    whole = execute(frame, card, Plan(measures=[rate])).rows[0].cells[0]
    assert whole.denominator == Decimal("325682.2") and float(whole.value) == pytest.approx(317273.3 / 325682.2)
    wire = render(execute(frame, card, Plan(kind="analysis", measures=[rate], group_by=[Group(grain="day")])), "zh-CN")
    x, values, unit = series(wire)[name]
    assert x == ["2026-10-01", "2026-10-02"] and unit == "%"
    assert values == pytest.approx([100 * 16868.2 / 17021.2, 100 * 300405.1 / 308661])
    assert "97.42 %" in wire["answer"]
    assert "稳定" not in wire["answer"]


def test_q04_downtime_and_all_ties():
    frame, card = source([{"机台": n, "停机分钟": t, "开机分钟": 999} for n, t in
                          [("甲机", 273), ("甲机", 270), ("甲机", 441), ("乙机", 37), ("丙机", 984)]])
    plan = Plan(kind="ranking", measures=[metric("停机分钟")], group_by=[Group(col="机台")],
                order=Order(by="m1", dir="desc", limit=1))
    wire = render(execute(frame, card, plan), "zh-CN")
    assert set(series(wire)) == {"停机分钟"} and set(series(wire)["停机分钟"][0]) == {"甲机", "丙机"}
    assert series(wire)["停机分钟"][1:] == ([984, 984], "min")
    assert "984" in wire["answer"] and "缺" not in wire["answer"]


@pytest.mark.parametrize("locale", ["zh-CN", "it-IT", "en-US"])
def test_q05_axes_split_and_no_judgment(locale):
    frame, card = source([{"日期": "2026-10-01", "醒发分钟": 50, "温度℃": 31, "湿度%": 13.8},
                          {"日期": "2026-10-02", "醒发分钟": 56.7, "温度℃": 43.2, "湿度%": 99}])
    measures = [metric(n, "mean", id=f"m{i}") for i, n in enumerate(frame.columns[1:])]
    plan = Plan(kind="analysis", measures=measures, group_by=[Group(grain="day")])
    wire = render(execute(frame, card, plan), locale)
    assert [len(c["option"]["yAxis"]) for c in wire["charts"]] == [2, 1]
    assert {k: v[2] for k, v in series(wire).items()} == {"醒发分钟": "min", "温度℃": "℃", "湿度%": "%"}
    assert series(wire)["湿度%"][1] == [13.8, 99]
    assert all(s not in wire["answer"].lower() for s in ("无异常", "稳定", "no anomalies", "nessuna anomalia"))
    assert {"zh-CN": "没有阈值", "en-US": "no threshold", "it-IT": "una soglia"}[locale] in wire["answer"]


def test_q08_all_result_rows_drive_render():
    frame, card = source([{"产品": n, "肉温超标趟次": t, "拌馅趟次": all_trips} for n, t, all_trips in
                          [("品项甲", 3, 8), ("品项乙", 5, 16), ("品项丙", 0, 6)]])
    plan = Plan(measures=[metric("肉温超标趟次", "sum")], group_by=[Group(col="产品")])
    result = execute(frame, card, plan)
    assert sum(r.cells[0].value for r in result.rows) == 8
    wire = render(result, "zh-CN")
    rows = wire["blocks"]["items"][0]["rows"]
    assert len(rows) == 3
    assert set(series(wire)) == {"肉温超标趟次"}
    assert dict(zip(*series(wire)["肉温超标趟次"][:2])) == {"品项甲": 3, "品项乙": 5, "品项丙": 0}
    assert [r[1]["value"] for r in rows] == series(wire)["肉温超标趟次"][1]
    assert all(r[0] in wire["answer"] for r in rows)
    assert "肉温超标趟次: 8.00" in wire["answer"]


def test_q09_share_uses_requested_base_column():
    frame, card = source([{"车间": "甲", "漏填趟次": 80, "和面趟次": 1127}, {"车间": "乙", "漏填趟次": 40, "和面趟次": 553}])
    plan = Plan(measures=[metric("漏填趟次")], group_by=[Group(col="车间")],
                share=Share(of="m1", denominator="same_filters", base_col="和面趟次"))
    result = execute(frame, card, plan)
    assert result.overall_share.denominator == 1680
    assert result.overall_share.value == Decimal(120) / 1680
    wire = render(result, "zh-CN")
    assert "7.14%" in wire["answer"] and "1,680.00" in wire["answer"]
    assert set(series(wire)) == {"漏填趟次"}
    for row, table in zip(result.rows, wire["blocks"]["items"][0]["rows"]):
        assert table[-2]["value"] == pytest.approx(float(100 * row.share.value))
        assert table[-1]["value"] == row.share.denominator == {"甲": 1127, "乙": 553}[row.keys[0]]


@pytest.mark.parametrize("scope,total", [("all_rows", 60), ("same_filters", 30), ("parent_group", 30)])
def test_share_scope_respects_filter_and_parent(scope, total):
    frame, card = source([{"工厂区域": "北区", "产品": "A01", "产量": 10},
                          {"工厂区域": "北区", "产品": "B02", "产量": 20},
                          {"工厂区域": "南区", "产品": "A01", "产量": 30}])
    entities = scan("北区", card)
    plan = Plan(measures=[metric("产量")], filters=[Filter(col="工厂区域", op="eq", ent=["E1"])],
                group_by=[Group(col="工厂区域"), Group(col="产品")],
                share=Share(of="m1", denominator=scope))
    result = execute(frame, card, plan, entities)
    assert [r.share.denominator for r in result.rows] == [total, total]
    assert [r.share.value for r in result.rows] == [Decimal(10) / total, Decimal(20) / total]


def test_threshold_comparison_uses_selected_spans():
    frame, card = source([{"温度℃": 3}, {"温度℃": 4}, {"温度℃": 5}, {"温度℃": 6}])
    entities = scan("3到5度", card)
    assert [(e.quote, e.value) for e in entities] == [("3", 3), ("5度", 5)]
    plan = Plan(measures=[metric("温度℃", "count")], filters=[
        Filter(col="温度℃", op="ge", ent=["E1"]), Filter(col="温度℃", op="le", ent=["E2"])])
    result = execute(frame, card, plan, entities)
    assert result.matched_rows == result.rows[0].cells[0].value == 3


@pytest.mark.parametrize("mixed", ["产量", "抽检件数"])
def test_ratio_rejects_any_mixed_operand(mixed):
    rate = "合格率(产量/抽检件数)"
    frame, card = source([{"单位": "kg", "产量": 3, "抽检件数": 10, rate: .3},
                          {"单位": "箱", "产量": 4, "抽检件数": 8, rate: .5}],
                         产量={"uses_row_unit": mixed == "产量"}, 抽检件数={"uses_row_unit": mixed == "抽检件数"})
    plan = Plan(measures=[metric(rate, "ratio", num=("产量",), den=("抽检件数",))])
    assert {col.name for col in card.columns if col.mixed_units} == {mixed}
    with pytest.raises(PlanError, match="incompatible ratio units") as error:
        execute(frame, card, plan)
    assert error.value.code == "mixed_units"


def test_subtotal_uses_group_structure_and_equal_totals():
    frame, card = source([{"产品": n, "产量": v, "备注": note} for n, v, note in [
        ("A", 3, "小计"), ("B", 5, ""), ("小计", 8, ""), ("C", 1, ""), ("C", 2, ""), ("C", 3, ""),
        ("D", 4, ""), ("D", 4, ""),
    ]], 产品={"subtotal_labels": ["小计"]})
    plan = Plan(measures=[metric("产量")], group_by=[Group(col="产品")])
    result = execute(frame, card, plan)
    assert result.matched_rows == 7 and result.excluded_subtotals == 1 and result.suspected_subtotals
    assert {r.keys[0]: r.cells[0].value for r in result.rows} == {"A": 3, "B": 5, "C": 6, "D": 8}


@pytest.mark.parametrize("locale", ["zh-CN", "en-US", "it-IT"])
def test_missing_groups_are_visible_and_blank_counts_and_denominators_are_consistent(locale):
    frame, card = source([{"产品": n, "产量": qty, "抽检件数": den, "批号": batch} for n, qty, den, batch in [
        ("A", 10, 4, "  "), ("A", 5, None, None), ("  ", 90, 50, 5), (None, 1, 1, ""),
    ]])
    plan = Plan(measures=[metric("产量"), metric("批号", "count", id="m2")], group_by=[Group(col="产品")],
                share=Share(of="m1", denominator="same_filters", base_col="抽检件数"))
    result = execute(frame, card, plan)
    assert result.matched_rows == 4 and result.overall[0].value == 106
    assert [r.keys for r in result.rows] == [("A",), (None,)]
    assert [r.cells[1].value for r in result.rows] == [0, 1]
    assert result.overall_share.value is result.rows[0].share.value is None
    assert result.rows[1].share.denominator == 51
    view = render(result, locale)
    missing = {"zh-CN": "未填写", "en-US": "Unspecified", "it-IT": "Non specificato"}[locale]
    assert view["blocks"]["items"][0]["rows"][1][0] == missing
    assert series(view)["产量"][0] == ["A", missing] and missing in view["answer"]


@pytest.mark.parametrize("missing", [None, 0])
def test_invalid_ratio_denominator_excluded_from_rank(missing):
    name = "合格率(良品数/抽检件数)"
    frame, card = source([{"产品": n, "良品数": a, "抽检件数": b, name: 1} for n, a, b in
                          [("A", 1, missing), ("B", 2, 4), ("C", 3, 6)]])
    m = metric(name, "ratio", num=("良品数",), den=("抽检件数",))
    plan = Plan(measures=[m], group_by=[Group(col="产品")])
    assert execute(frame, card, plan).rows[0].cells[0].value is None
    ranked = execute(frame, card, plan.model_copy(update={"order": Order(by="m1", dir="desc", limit=1)}))
    assert [r.keys for r in ranked.rows] == [("B",), ("C",)]


def test_duplicates_subtotals_missing_zero_and_absent():
    frame, card = source([{"产品": n, "产量": v} for n, v in [("A", 3), ("A", 3), ("A", None), ("小计", 6), ("B", None)]],
                         产品={"subtotal_labels": ["小计"]})
    result = execute(frame, card, Plan(measures=[metric("产量")], group_by=[Group(col="产品")]))
    assert result.matched_rows == 4 and [r.cells[0].value for r in result.rows] == [6, None]
    frame, card = source([{"日期": "2026-10-01", "产量": 4}])
    entities = scan("2026-11", card)
    with pytest.raises(PlanError, match="no matching"):
        execute(frame, card, Plan(measures=[metric("产量")], time=Time(col="日期", ent=["E1"])), entities)


def test_entity_must_be_placed():
    _, card = source([{"产品": "A01", "产量": 12}])
    entities = scan("A01", card)
    assert [e.quote for e in entities] == ["A01", "01"]
    uses = {"E2": SpanUse("reference")}
    plan = Plan(measures=[metric("产量")])
    with pytest.raises(PlanError, match="bound exactly once"):
        validate(plan, card, entities, number_uses=uses)
    valid = plan.model_copy(update={"filters": (Filter(col="产品", op="eq", ent=["E1"]),)})
    assert validate(valid, card, entities, number_uses=uses) == valid
    with pytest.raises(PlanError, match="bound exactly once"):
        validate(valid.model_copy(update={"filters": valid.filters * 2}), card, entities, number_uses=uses)


def test_column_enum_rejects_unknown_field():
    _, card = source([{"产量": 2}])
    # A measure lookup that happens to exist in a stale card must not be executed.
    with pytest.raises(PlanError, match="unknown column") as exc:
        validate(Plan(measures=[metric("停机时间")]), card, ())
    assert exc.value.code == "unknown_column" and "停机时间" not in str(exc.value)


def test_period_extrema_keep_every_tied_date(frozen_source_rows):  # noqa: F811
    frame, card = source(frozen_source_rows)
    plan = Plan(measures=[metric("产量", agg, per="day", id=agg) for agg in ("max", "min")])
    hi, lo = execute(frame, card, plan).rows[0].cells
    for cell, val in [(hi, Decimal("416.10")), (lo, Decimal("376.32"))]:
        assert cell.value == val
        assert cell.periods == tuple(d for d, n in FIXTURE["byDay"].items() if Decimal(n) == val)
        assert len(cell.periods) == 10


def scoped_plan(card, question, *, agg="mean", code=None, grouped=False):
    entities = scan(question, card)
    dated = [e for e in entities if e.kind == "date"]
    named = [e for e in entities if e.kind == "column"]
    metric_refs = [e.id for e in named if e.value == "产量"]
    group_refs = [e.id for e in named if e.value == "产品ID"]
    filters = []
    if code:
        e = next(e for e in entities if ("产品ID", code) in e.candidates)
        filters.append(Filter(col="产品ID", op="eq", ent=[e.id, *group_refs]))
    plan = Plan(measures=[metric("产量", agg, per="day" if agg == "mean" else "row", ent=metric_refs)],
                group_by=[Group(col="产品ID", ent=group_refs)] if grouped else [],
                filters=filters, time=Time(col="日期", ent=[e.id for e in dated]) if dated else None)
    used = {e for n in (*plan.measures, *plan.filters, *plan.group_by, *((plan.time,) if plan.time else ())) for e in n.ent}
    # Overlapping candidate spans and repeated/negated wording use explicit
    # replayed decisions. No sentence interpretation is asserted by this helper.
    plan = plan.model_copy(update={"rejected": tuple(
        Rejected(quote=e.quote, ent=[e.id], why="not_candidate") for e in entities if e.id not in used)})
    uses = {e.id: SpanUse("reference") for e in entities if e.kind == "number"}
    return plan, entities, uses


@pytest.mark.parametrize("locale,question,expected,scope,days", F006)
async def test_legacy_scope_parity(monkeypatch, frozen_source_rows, locale, question, expected, scope, days):  # noqa: F811
    frame, card = source(frozen_source_rows)
    code = scope if scope in FIXTURE["byCode"] else None
    plan, entities, uses = scoped_plan(card, question, code=code, grouped=len(expected) > 1)
    result = execute(frame, card, plan, entities, question=question, number_uses=uses)
    assert sorted(float(r.cells[0].value) for r in result.rows) == pytest.approx(sorted(expected))
    assert all(r.cells[0].denominator == days for r in result.rows)
    _, old, _, _ = await post(monkeypatch, question, frozen_source_rows, locale=locale)
    for row in result.rows:
        assert number(str(row.cells[0].value), locale) in old["answer"]


@pytest.mark.parametrize("question,code,grouped,agg,total", [
    ("只看2026年10月，产量平均到每天是多少？", None, False, "mean", 12251.28 / 31),
    ("仅统计产品ID A01，平均每日做出多少产量？", "A01", False, "mean", 132),
    ("分产品ID分别给出每日平均产量。", None, True, "mean", 396),
    ("我想查的是产量合计，不是平均每天的产量。", None, False, "sum", 35640),
    ("筛选2026年10月且仅限产品ID A01，求日均产量。", "A01", False, "mean", None),
    ("2026-10-01 到 2026-10-31 的生产量按天平均是多少？", None, False, "mean", 12251.28 / 31),
    ("For October 2026 alone, how much production was recorded per day on average?", None, False, "mean", 12251.28 / 31),
    ("For product ID A01 alone, calculate the average production per day.", "A01", False, "mean", 132),
    ("Break down average daily production by product ID.", None, True, "mean", 396),
    ("Give me total production, not average daily production.", None, False, "sum", 35640),
    ("Suddividi la produzione media giornaliera per codice prodotto.", None, True, "mean", 396),
    ("Nel mese di ottobre 2026, quanto si è prodotto in media al giorno per il solo codice A01?", "A01", False, "mean", None),
])
def test_historical_recoveries(frozen_source_rows, question, code, grouped, agg, total):  # noqa: F811
    frame, card = source(frozen_source_rows)
    plan, entities, uses = scoped_plan(card, question, agg=agg, code=code, grouped=grouped)
    values = [float(r.cells[0].value) for r in execute(frame, card, plan, entities, question=question, number_uses=uses).rows]
    if total is None:
        # Cross-filter expectation comes from synthetic detail, whose marginal
        # totals match the archive but whose intersection is reconstructed.
        matching = [r["产量"] for r in frozen_source_rows if r["产品ID"] == code and r["日期"].startswith("2026-10")]
        assert len(matching) == 31
        total = sum(matching) / 31
    if grouped:
        assert values == [132, 113.52, 150.48]
    assert sum(values) == pytest.approx(total)
