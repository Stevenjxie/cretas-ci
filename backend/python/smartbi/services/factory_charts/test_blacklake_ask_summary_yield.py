"""LSM-ASK-1125: defect summaries list only non-zero entries; yield answers share the cost page's reading."""
from datetime import date, datetime, timezone
from decimal import Decimal
import re
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from httpx import ASGITransport, AsyncClient

from smartbi.api import factory_production_gold
from smartbi.services import external_production
from smartbi.services.external_production import ExternalCost
from . import blacklake_ask, blacklake_yield, conversation, engine
from .cost_scope import FULL, SCOPED, UNAVAILABLE, CostScope
from .test_blacklake_production import FACTORY, PERIOD, PREFIX, _ask, _report, _QUESTIONS, blacklake_app  # noqa: F401

_HAN = re.compile(r"[一-鿿]")
OLD_REFUSAL = "黑湖数据不含投入量，无法计算出成率。"
SNAPSHOT = datetime(2026, 11, 23, 0, 1, tzinfo=timezone.utc)


# ── defect summary (pure function) ──────────────────────────────────────────

def _summary(rows, *, kind="process", metric="defects", locale="zh-CN", period="11 月"):
    intent = blacklake_ask.ReportQuestion(kind, metric)
    return blacklake_ask._defect_summary(intent, rows, period, locale, lambda label: label)


def _pts(**values):
    return [{"label": label, "value": value} for label, value in values.items()]


def test_three_states_are_counted_not_merged():
    text = _summary({"KG": _pts(切配=0, 蒸煮=2.5, 包装=None, 腌制=0, 装箱=7)})
    first, *rest = text.splitlines()
    assert "共 5 个分项，2 项有不良" in first and "装箱（7.00 KG）" in first
    assert rest[0] == "KG：装箱 7.00 KG；蒸煮 2.50 KG。"  # Non-zero only, descending.
    assert "另有 1 项没有可用的报工数据，未计入「为 0」。" in rest
    assert rest[-1] == "其余 2 项为 0。"  # None is not folded into the zeros.
    assert "切配" not in text and "包装" not in text and "腌制" not in text


def test_all_zero_says_so_and_lists_nothing():
    text = _summary({"KG": _pts(切配=0, 蒸煮=0)})
    assert text == "11 月各工序不良数量全部为 0（共 2 项）。"


def test_all_zero_with_unknown_entries_does_not_contradict_itself():
    text = _summary({"KG": _pts(切配=0, 蒸煮=0, 包装=None)})
    assert text.splitlines()[0] == "11 月各工序不良数量：有数据的 2 项全部为 0。"
    assert "另有 1 项没有可用的报工数据" in text and "全部为 0（" not in text


def test_no_data_at_all_is_not_reported_as_zero():
    text = _summary({"KG": _pts(切配=None)}, metric="defect_rate")
    assert "全部为 0" not in text and "没有可用的报工数据，无法计算" in text


def test_units_stay_separate_and_each_group_is_descending():
    text = _summary({"KG": _pts(甲=1, 乙=9), "盒": _pts(丙=3, 丁=40)})
    lines = text.splitlines()
    assert "按 KG 计，最高的是乙（9.00 KG）" in lines[0] and "按 盒 计，最高的是丁（40 盒）" in lines[0]
    assert lines[1] == "KG：乙 9.00 KG；甲 1.00 KG。" and lines[2] == "盒：丁 40 盒；丙 3 盒。"


@pytest.mark.parametrize("locale", ("en-US", "it-IT"))
def test_defect_summary_is_localized(locale):
    text = _summary({"KG": _pts(a=0, b=2, c=None, d=0)}, locale=locale, period="")
    assert not _HAN.search(text), text
    assert "1 of 4" in text and "The other 2 entries are 0." in text if locale == "en-US" else (
        "1 voce su 4 presenta" in text and "Le altre 2 voci sono 0." in text)
    assert ("not counted as 0" in text) if locale == "en-US" else ("non è conteggiata come 0" in text)


def test_finished_daily_all_zero_rate_says_so():
    text = _summary({"KG": _pts(**{"2026-11-01": 0, "2026-11-02": 0})}, kind="finished", metric="defect_rate")
    assert text == "11 月成品入库每日不良率全部为 0（共 2 项）。"


@pytest.mark.asyncio
async def test_all_zero_defects_through_the_ask_entry(blacklake_app):
    app, rows, _, _ = blacklake_app
    for row in rows:
        row["defect_qty"] = Decimal(0)
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        data = await _ask(client, _QUESTIONS[4], **PERIOD)
    assert data["answer"].startswith("11 月各工序不良数量全部为 0")
    assert "KG：" not in data["answer"] and data["status"] == "answered"




# ── yield, through the product entry (configured_blacklake_ask.answer) ──────

def _order(code, product, name, out, snap=SNAPSHOT):
    return {"work_order_code": code, "cost_date": date(2026, 11, 18), "product_code": product,
            "product_name": name, "output_unit": "KG", "output_qty": Decimal(out), "material_cost": Decimal(10),
            "labor_cost": Decimal(1), "total_cost": Decimal(11), "unit_cost": Decimal(1),
            "snapshot_collected_at": snap}


def _issue(order, qty, snap=SNAPSHOT):
    return {"line_id": f"{order}-L", "work_order_code": order, "issue_date": date(2026, 11, 18),
            "material_code": "M", "material_name": "料", "unit": "KG", "quantity": Decimal(qty),
            "effective_unit_price": Decimal(1), "issue_cost": Decimal(qty), "price_source": "x",
            "signed_cost_amount": Decimal(0), "snapshot_collected_at": snap}


def _cost(*, only=None):
    """甲产品 A: 80/100 comparable + one order without issues. 乙产品 B: 30/60. 丙产品 C00001: no issues at all."""
    orders = [_order("W1", "A", "甲产品", 80), _order("W2", "A", "甲产品", 50), _order("W3", "B", "乙产品", 30),
              _order("W4", "C00001", "丙产品", 5)]
    issues = [_issue("W1", 100), _issue("W3", 60)]
    if only:
        orders = [row for row in orders if row["product_code"] in only]
    return ExternalCost({"project_cost": SNAPSHOT, "production_issue": SNAPSHOT}, orders, issues)


@pytest.fixture
def cost_ask(blacklake_app, monkeypatch):
    app, *_ = blacklake_app
    state = SimpleNamespace(cost=_cost(), can_view=True, scope=CostScope(FULL), calls=[])

    async def read_cost(factory_id, start, end, *, configured_source=False):
        assert configured_source
        state.calls.append((start, end))
        if isinstance(state.cost, Exception):
            raise state.cost
        return state.cost

    monkeypatch.setattr(external_production, "has_configured_blacklake", AsyncMock(return_value=True))
    monkeypatch.setattr(external_production, "load_external_cost", read_cost)
    state.reports = [_report("2026-11-18", "A", "甲产品", "成品入库", "KG", 5, 0),
                     _report("2026-11-18", "B", "乙产品", "成品入库", "KG", 5, 0)]
    monkeypatch.setattr(external_production, "load_external_production", AsyncMock(
        side_effect=lambda *_, **__: external_production.ExternalProduction(SNAPSHOT, state.reports)))
    async def can_view(_request):
        return state.can_view

    monkeypatch.setattr(factory_production_gold, "_can_view_cost", can_view)
    monkeypatch.setattr(factory_production_gold.process_secret, "resolve_cost_scope",
                        AsyncMock(side_effect=lambda *_: state.scope))
    monkeypatch.setattr("common.llm_router.call_chain", AsyncMock(return_value=None))
    conversation.clear_contexts()
    return app, state


async def _yield_ask(app, question, locale="zh-CN", **scope):
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        response = await client.post(f"{PREFIX}/factory-analysis", headers={"Accept-Language": locale}, json={
            "source": "business", "question": question, "year": 2026, "periodType": "month_range",
            "startMonth": 11, "endMonth": 11, **scope})
    assert response.status_code == 200, response.text
    return response.json()["data"]


@pytest.mark.parametrize("defects", [0, 7], ids=["all-zero", "has-defects"])
async def test_q9_finished_defect_peak_at_configured_http_route(cost_ask, defects):
    app, state = cost_ask
    state.reports = [
        _report("2026-11-12", "A", "甲", "成品入库", "盒", 10, 0),
        _report("2026-11-24", "A", "甲", "成品入库", "盒", 10, defects),
        _report("2026-11-24", "B", "乙", "成品入库", "KG", 10, 9),
    ]
    data = await _yield_ask(app, "11 月按盒计量的成品入库里，哪天不良数量最多？")
    assert data["status"] == "answered" and data["plannerMode"]["mode"] == "rule", data
    summary = data["answer"].split("来源：")[0]
    chart, = data["recommendations"]
    assert chart["unit"] == "盒"
    if defects:
        assert "2026-11-24" in summary and "7 盒" in summary
        assert "全部为 0" not in summary
    else:
        assert "按盒计" in summary and "全部为 0（共 2 天）" in summary
        assert not re.search(r"\d{4}-\d{2}-\d{2}", summary)
        assert "全部为 0" in "".join(chart["findings"]["attention"])
        assert "最高为" not in "".join(chart["findings"]["attention"])


@pytest.mark.asyncio
async def test_short_date_range_through_configured_ask(cost_ask):
    app, _ = cost_ask
    data = await _yield_ask(app, "11月16日到22日不良有哪些")
    assert data["status"] != "clarification", data["answer"]
    assert "未识别的期间" not in data["answer"]
    assert data["period"]["startDate"] == "2026-11-16"
    assert data["period"]["endDate"] == "2026-11-22"


@pytest.mark.asyncio
@pytest.mark.parametrize("question", ["11月26日到3日不良有哪些", "11月16日到31日不良有哪些"])
async def test_invalid_short_date_range_still_clarifies(cost_ask, question):
    app, _ = cost_ask
    data = await _yield_ask(app, question)
    assert data["status"] == "clarification", data["answer"]


def _page_rate(state, product=None):
    payload = external_production.external_cost_payload(state.cost)
    row = payload["summary"] if product is None else next(r for r in payload["products"] if r["productCode"] == product)
    return f"{Decimal(row['yieldRate']).quantize(Decimal('0.1'))}%"


async def test_yield_equals_cost_page_and_names_scope(cost_ask):
    app, state = cost_ask
    data = await _yield_ask(app, "11 月出成率是多少？")
    answer = data["answer"]
    assert data["status"] == "answered", answer
    assert answer.startswith("2026-11-01 至 2026-11-30，全厂出成率为 " + _page_rate(state) + "，按 2 张可比工单计算（共 4 张工单）"), answer
    assert "没有领料记录 2 张" in answer and "2026-11-23" in answer and "2026-11-01 至 2026-11-30" in answer
    assert "黑湖数据不含投入量" not in answer


A_ID = engine._subject_id("id", "blacklake:A")


async def test_yield_for_the_chosen_product_never_gives_the_factory_figure(cost_ask):
    app, state = cost_ask
    data = await _yield_ask(app, "11 月出成率是多少？", analysisSubject=A_ID)
    first = data["answer"].split("。")[0]
    assert data["status"] == "answered", data["answer"]
    assert first.startswith("2026-11-01 至 2026-11-30，甲产品 · A出成率为 " + _page_rate(state, "A") + "，按 1 张可比工单计算（共 2 张工单）"), first
    assert "全厂" not in first and _page_rate(state) not in first
    # The next turn sends only the context: the product is still A.
    carried = await _yield_ask(app, "出成率是多少", contextId=data["contextId"])
    assert "甲产品 · A出成率为 " + _page_rate(state, "A") in carried["answer"], carried["answer"]


@pytest.mark.parametrize("question", ["11 月甲产品出成率是多少？", "11 月丙产品（大）出成率是多少？", "11 月C00001出成率是多少？"])
async def test_yield_naming_an_unresolved_product_asks_instead_of_giving_any_number(cost_ask, question):
    app, state = cost_ask
    data = await _yield_ask(app, question)
    assert data["status"] in {"clarification", "unavailable"}, data["answer"]
    assert "%" not in data["answer"] and "全厂" not in data["answer"], data["answer"]
    if data["status"] == "clarification":  # The open question also guards the next turn.
        follow = await _yield_ask(app, "出成率是多少", contextId=data["contextId"])
        assert follow["status"] == "clarification" and "%" not in follow["answer"], follow["answer"]


async def test_yield_for_a_chosen_product_is_held_back_when_the_question_names_another(cost_ask):
    app, state = cost_ask
    data = await _yield_ask(app, "11 月乙产品出成率是多少？", analysisSubject=A_ID)
    assert data["status"] == "clarification" and "%" not in data["answer"], data["answer"]
    same = await _yield_ask(app, "11 月甲产品出成率是多少？", analysisSubject=A_ID)
    assert same["status"] == "answered" and _page_rate(state, "A") in same["answer"], same["answer"]


@pytest.mark.parametrize("question", ["11 月产品出成率是多少？", "11 月各产品出成率", "11 月产品小龙虾出成率是多少？"])
async def test_yield_without_a_resolvable_product_keeps_the_existing_question(cost_ask, question):
    app, state = cost_ask
    data = await _yield_ask(app, question)
    assert data["status"] == "clarification" and "无法核实该产品" in data["answer"], data["answer"]
    # The unresolved product still guards the next turn: no factory-wide figure for another metric or for yield.
    for later in ("成品入库每日良品量是多少", "出成率是多少"):
        follow = await _yield_ask(app, later, contextId=data["contextId"])
        assert follow["status"] == "clarification" and not re.search(r"全厂|KG|%", follow["answer"]), follow["answer"]


async def test_yield_for_chosen_product_missing_from_the_period_keeps_it_for_the_next_turn(cost_ask):
    app, state = cost_ask
    data = await _yield_ask(app, "出成率是多少", analysisSubject=engine._subject_id("id", "blacklake:ZZ999999"))
    assert data["status"] == "unavailable"
    assert "没有找到所问的产品，不能给出出成率" in data["answer"] and "全厂" not in data["answer"]
    for later in ("成品入库每日良品量是多少", "出成率是多少"):
        follow = await _yield_ask(app, later, contextId=data["contextId"])
        assert not re.search(r"全厂|KG：|%", follow["answer"]), follow["answer"]


async def test_yield_zero_comparable_orders_says_cannot_calculate_and_why(cost_ask):
    app, state = cost_ask
    state.cost = _cost(only={"C00001"})
    data = await _yield_ask(app, "11 月出成率是多少？")
    assert data["status"] == "unavailable"
    assert "没有一张能算出出成率，所以不能给出出成率" in data["answer"] and "没有领料记录 1 张" in data["answer"]
    assert "%" not in data["answer"].split("原因")[0]


@pytest.mark.parametrize(("role", "scope", "expected"), [
    (False, CostScope(FULL), "当前身份没有查看成本数据的权限，不能显示出成率"),
    (True, CostScope(SCOPED, reason="只授权部分产品"), "当前成本授权范围没有覆盖全部黑湖工单，不能显示出成率"),
    (True, CostScope(UNAVAILABLE, reason="授权服务不可用"), "暂时无法核对成本权限"),
])
async def test_yield_denied_callers_get_the_reason_and_no_numbers(cost_ask, role, scope, expected):
    app, state = cost_ask
    state.can_view, state.scope = role, scope
    data = await _yield_ask(app, "11 月出成率是多少？")
    assert data["status"] == "unavailable" and expected in data["answer"]
    assert not re.search(r"\d+(\.\d)?%|张工单", data["answer"].split("来源")[0]), data["answer"]


@pytest.mark.parametrize(("locale", "question", "factory_wide", "orders"), [
    ("en-US", "11 月出成率是多少？", "factory-wide production yield was ", "comparable work orders out of 4"),
    ("it-IT", "11 月出成率是多少？", "intera fabbrica è ", "ordini confrontabili (ordini totali: 4"),
])
async def test_yield_answers_are_localized(cost_ask, locale, question, factory_wide, orders):
    app, state = cost_ask
    data = await _yield_ask(app, question, locale)
    answer = data["answer"]
    assert data["status"] == "answered", answer
    assert factory_wide in answer and orders in answer and not _HAN.search(answer), answer
    assert (_page_rate(state).replace(".", ",") if locale == "it-IT" else _page_rate(state)) in answer


async def test_yield_read_failure_is_unavailable_not_answered(cost_ask):
    app, state = cost_ask
    state.cost = RuntimeError("db down")
    data = await _yield_ask(app, "11 月出成率是多少？")
    assert data["status"] == "unavailable" and "黑湖快照读取失败" in data["answer"]


async def test_yield_by_stage_says_only_whole_work_orders_have_a_yield(cost_ask, monkeypatch):
    app, state = cost_ask
    monkeypatch.setattr(external_production, "load_external_production",
                        AsyncMock(return_value=external_production.ExternalProduction(SNAPSHOT, [])))
    data = await _yield_ask(app, "11 月各工序出成率是多少？")
    assert "没有按工序拆分" in data["answer"] and "%" not in data["answer"].split("来源")[0]
