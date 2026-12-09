"""B418: the wrong-answer families of the sealed 60-question upload benchmark, through the real ask routes.

Tables: the three sealed uploads of BENCH-R12-COMBO-1125 (F006 demo production report #5301, weighbridge,
packing machines). Expected values are the sealed truths of that benchmark, quoted as literals.
The planner is stubbed: each case pins what the server does with one plan. A plan the old path ran to a
wrong number must be refused; the plan that states the question must compute the sealed truth.
Which plan a real model picks is not measured here.
"""
import json
from pathlib import Path

import pandas as pd
import pytest

from smartbi.services.row_level_qa import PlanError, validate_plan
from tests import test_weimei_retest_r4 as wire
from tests.test_upload_r9_overview_permission import _fields, _route

_PACKED = json.loads((Path(__file__).parent / "fixtures/upload_ask_b418_sealed.json").read_text(encoding="utf-8"))
TABLES = {upload: [dict(zip(table["columns"], row)) for row in table["rows"]] for upload, table in _PACKED.items()}
REPORT, WEIGH, MACHINE = "5301", "910021", "910022"
REFUSED = "未能计算所问指标"


def m(func, col):
    return {"func": func, "col": col, "name": col}


def ratio(num, den):
    return {"func": "ratio", "num": [m("sum", num)], "den": [m("sum", den)], "name": "占比"}


def f(col, op, value=None):
    return {"col": col, "op": op} if op in ("present", "is_null") else {"col": col, "op": op, "value": value}


def legacy(metrics, filters=(), group_by=()):
    return {"intent": "compute", "filters": list(filters), "group_by": list(group_by), "metrics": metrics,
            "publish": "exact"}


def operation(**fields):
    return {"intent": "compute", "operation": fields, "publish": "exact"}


def window(start, end, weekdays=None):
    scope = {"col": "日期", "start": start, "end": end}
    return {**scope, "weekdays": weekdays} if weekdays else scope


def share(col, numerator=(), numerator_window=None, common_window=None):
    top = {"col": col, "filters": list(numerator)}
    if numerator_window:
        top["window"] = numerator_window
    plan = {"kind": "share", "numerator": top, "denominator": {"col": col}}
    if common_window:
        plan["window"] = common_window
    return operation(**plan)


def missing(col, *filters, counts=None):
    plan = {"kind": "missing_count", "col": col, "predicate": "is_null", "filters": list(filters)}
    if counts:
        plan["counts"] = counts
    return operation(**plan)


# id: (upload, question, plan that states the question, sealed truth as the answer prints it)
COMPUTED = {
    "Q19-share-of-all": (REPORT, "累计做出的货里，B01 大概占百分之几？",
                         share("产量", [f("产品ID", "==", "B01")]), ["28.67%"]),
    "Q20-share-of-good": (REPORT, "把合格货全放一个池子，C01 分走多少百分比？",
                          share("良品数", [f("产品ID", "==", "C01")]), ["37.61%"]),
    "Q21-share-inside-october": (REPORT, "What percent of all units made in October came from A01?",
                                 share("产量", [f("产品ID", "==", "A01")],
                                       common_window=window("2026-10-01", "2026-10-31")), ["33.16%"]),
    "Q22-september-of-whole-report": (REPORT, "9 月能交货的合格量，在整份日报的合格量里占多少百分比？",
                                      share("良品数", numerator_window=window("2026-09-01", "2026-09-30")),
                                      ["33.42%"]),
    "Q23-warehouse-share": (WEIGH, "到货总重量里东仓收走了百分之几？",
                            share("磅单毛重(吨)", [f("收货仓", "==", "东仓")]), ["33.96%"]),
    "Q24-machine-share": (MACHINE, "一号机占全车间累计耗电的百分之多少？",
                          share("电表增量(度)", [f("打包设备", "==", "一号机")]), ["24.86%"]),
    "Q30-rate-per-hour": (MACHINE, "把已记录的电量加起来，除以所有运行记录的总时长（没填电量的也算时长），平均一小时耗几度？",
                          operation(kind="rate", numerator={"col": "电表增量(度)"},
                                    denominator={"col": "运转时长(分钟)"}, coverage="independent",
                                    source_unit="度/分钟", output_unit="度/小时"), ["14.82 度/小时"]),
    "Q37-good-blank-where-made": (REPORT, "查下有几条记录做了货，却漏填了合格量。",
                                  missing("良品数", f("产量", "present"), counts="rows"), ["= 0 行"]),
    "Q38-output-blank-for-b01": (REPORT, "工单日报里 B01 有几笔忘记记实际做了多少？",
                                 missing("产量", f("产品ID", "==", "B01"), counts="rows"), ["= 0 行"]),
    "Q40-good-blank-for-a01": (REPORT, "Per A01, quante righe non riportano la quantità conforme? "
                                       "Conta soltanto le celle vuote.",
                               missing("良品数", f("产品ID", "==", "A01"), counts="rows"), ["= 0 行"]),
    "Q41-net-blank-where-weighed": (WEIGH, "有几车只过了毛重，留存净重那栏没记？数车次。",
                                    missing("留存净重(吨)", f("磅单毛重(吨)", "present")),
                                    ["= 9 行", "记录数 · ", "磅单毛重(吨) 有值", "留存净重(吨) 为空"]),
    "Q42-meter-blank-for-machine-2": (MACHINE, "二号机有几次跑完却没人抄电表？数没填用电的记录。",
                                      missing("电表增量(度)", f("打包设备", "==", "二号机")), ["= 2 行"]),
    "Q44-october-weekends": (REPORT, "把 10 月所有周六和周日挑出来，周末合格品一共多少？",
                             operation(kind="calendar", col="良品数", aggregate="sum", bucket="none",
                                       window=window("2026-10-01", "2026-10-31", [6, 7])), ["3,341.99", "周六/周日"]),
    "Q45-two-months": (REPORT, "按月份拆开报，9 月和 10 月实际做出来的总量各多少？",
                       operation(kind="calendar", col="产量", aggregate="sum", bucket="month",
                                 window=window("2026-09-01", "2026-10-31")), ["11,909.52", "12,251.28"]),
    "Q47-closed-date-range": (WEIGH, "4 月 9 日到 4 月 13 日两头算上，过磅一共几吨？",
                              legacy([m("sum", "磅单毛重(吨)")],
                                     [f("日期", ">=", "2026-04-09"), f("日期", "<=", "2026-04-13")]), ["61.30"]),
    "Q48-may-weekends": (MACHINE, "只看 5 月的周末，三台机一起跑了多少分钟？",
                         operation(kind="calendar", col="运转时长(分钟)", aggregate="sum", bucket="none",
                                   window=window("2026-05-01", "2026-05-31", [6, 7])), ["2,134.00"]),
}

# id: (upload, question, the plan the old path ran, the wrong figures it published)
REFUSE = {
    "Q19-self-ratio-after-filter": (REPORT, "累计做出的货里，B01 大概占百分之几？",
                                    legacy([ratio("产量", "产量")], [f("产品ID", "==", "A01")], ["产品ID"]),
                                    ["100", "11,880"]),
    "Q22-self-ratio-inside-september": (REPORT, "9 月能交货的合格量，在整份日报的合格量里占多少百分比？",
                                        legacy([ratio("良品数", "良品数")],
                                               [f("日期", ">=", "2026-09-01"), f("日期", "<=", "2026-09-30")]),
                                        ["100", "11,123.69"]),
    "Q23-self-ratio-one-warehouse": (WEIGH, "到货总重量里东仓收走了百分之几？",
                                     legacy([ratio("磅单毛重(吨)", "磅单毛重(吨)")], [f("收货仓", "==", "东仓")]),
                                     ["100", "113.8"]),
    "Q30-ratio-without-units": (MACHINE, "把已记录的电量加起来，除以所有运行记录的总时长（没填电量的也算时长），平均一小时耗几度？",
                                legacy([ratio("电表增量(度)", "运转时长(分钟)")]), ["24.70", "0.25"]),
    "Q41-literal-null-filter": (WEIGH, "有几车只过了毛重，留存净重那栏没记？数车次。",
                                legacy([{"func": "count", "col": "*", "name": "车次数"}],
                                       [{"col": "留存净重(吨)", "op": "==", "value": None}]), ["0 行", "= 0"]),
    "Q40-quantity-rows-undeclared": (REPORT, "Per A01, quante righe non riportano la quantità conforme?",
                                     missing("良品数", f("产品ID", "==", "A01")), ["= 0", "90"]),
}


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize("case", list(COMPUTED))
async def test_plan_that_states_the_question_computes_the_sealed_truth(monkeypatch, case, stream):
    upload, question, plan, truths = COMPUTED[case]
    answer, prompts, _ = await _route(monkeypatch, question, TABLES[upload], plan, granted=True, stream=stream)
    assert len(prompts) == 1, "one planner call, no retry"
    for truth in truths:
        assert truth in answer, answer
    assert REFUSED not in answer
    for token in ("count_rows", "is_null", "is\\_null", "present", " ISO "):
        assert token not in answer, answer


@pytest.mark.parametrize("stream", [False, True], ids=["json", "sse"])
@pytest.mark.parametrize("case", list(REFUSE))
async def test_plan_the_old_path_ran_to_a_wrong_number_is_refused(monkeypatch, case, stream):
    upload, question, plan, wrong = REFUSE[case]
    answer, prompts, raw = await _route(monkeypatch, question, TABLES[upload], plan, granted=True, stream=stream)
    assert prompts, "the planner must run"
    assert REFUSED in answer or "Could not calculate" in answer or "Non è possibile" in answer, answer
    for figure in wrong:
        assert figure not in answer, answer
    assert '"charts": [{' not in raw


def test_row_count_on_a_quantity_column_needs_the_planner_to_declare_rows():
    frame = pd.DataFrame(TABLES[REPORT])
    undeclared = missing("良品数", f("产品ID", "==", "A01"))
    with pytest.raises(PlanError) as refused:
        validate_plan(undeclared, frame)
    assert getattr(refused.value, "code", None) == "aggregate_row_count"
    assert validate_plan(missing("良品数", f("产品ID", "==", "A01"), counts="rows"), frame) is not None
    with pytest.raises(PlanError):
        validate_plan(missing("产品名称", counts="cells"), frame)  # not a quantity column: only the value is wrong
    # a stored count of events keeps its refusal when the planner does not claim that rows were asked
    stored = pd.DataFrame({"日期": ["2025-02-01", "2025-02-02", "2025-02-03"], "未写面粉批号趟次": ["0", "2", "5"]})
    with pytest.raises(PlanError):
        validate_plan(operation(kind="missing_count", col="未写面粉批号趟次", predicate="present"), stored)


def test_planner_prompt_offers_the_row_count_declaration():
    from smartbi.services.row_level_qa import build_plan_prompt

    prompt = build_plan_prompt("有几条没填良品数？", pd.DataFrame(TABLES[REPORT]))
    assert '"counts":"rows"' in prompt


# ---- follow-up window: the previous questions of the same upload reach the planner, the plan is recomputed ----
FOLLOW_UPS = {
    "Q49-same-product-and-days-other-metric": (
        REPORT, "A01 在 9 月 11 日到 18 日共生产多少？", "同一款还是那个时间段，换成能交货的量呢？",
        legacy([m("sum", "良品数")], [f("产品ID", "==", "A01"), f("日期", ">=", "2026-09-11"),
                                      f("日期", "<=", "2026-09-18")]), "992.16", "1,050"),
    "Q50-same-days-other-product": (
        REPORT, "B01 在 10 月 12 日到 20 日累计合格量是多少？", "刚才那套算法照搬一遍，换成 C01 看看。",
        legacy([m("sum", "良品数")], [f("产品ID", "==", "C01"), f("日期", ">=", "2026-10-12"),
                                      f("日期", "<=", "2026-10-20")]), "1,252.24", "954.76"),
    "Q54-same-days-other-machine": (
        MACHINE, "5 月 6 到 13 日一号机跑了几分钟？", "同一段时间，换到三号机。",
        legacy([m("sum", "运转时长(分钟)")], [f("打包设备", "==", "三号机"), f("日期", ">=", "2026-05-06"),
                                            f("日期", "<=", "2026-05-13")]), "652", "612"),
}


@pytest.mark.parametrize("case", list(FOLLOW_UPS))
async def test_follow_up_sends_the_previous_question_and_recomputes_on_the_full_table(monkeypatch, case):
    upload, parent, question, plan, truth, parent_value = FOLLOW_UPS[case]
    rows = TABLES[upload]
    history = [{"role": "user", "content": parent, "upload_id": 71},
               {"role": "assistant", "content": f"{parent} {parent_value}。", "upload_id": 71},
               {"role": "user", "content": "另一张表的问题", "upload_id": 72}]
    _, done, _, calls = await wire.ask(
        monkeypatch, question, {71: (rows, _fields(rows))}, sheet_id="71", plans=[plan], post=True,
        request_options={"upload_explicitly_selected": True, "context": {"history": history}},
    )
    assert calls and parent in calls[0] and "另一张表的问题" not in calls[0]
    assert truth in done["answer"] and parent_value not in done["answer"], done["answer"]
