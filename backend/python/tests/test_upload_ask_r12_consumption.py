"""Final review evidence for numerals, operational binding, and group totals."""
from decimal import Decimal

import pytest

from smartbi.services.upload_ask import answer_upload
from smartbi.services.upload_ask.entity_scan import scan
from smartbi.services.upload_ask.executor import execute
from smartbi.services.upload_ask.numeric_literal import parse_literal
from smartbi.services.upload_ask.plan import Claim, Filter, Group, Rejected, Time
from smartbi.services.upload_ask.plan_validate import PlanError, require_consumption
from tests.test_upload_ask_r12_rollout import plan, setup, upload


@pytest.mark.parametrize(("literal", "value"), [
    pytest.param("1.2万", "12000", id="ten-thousand"), ("2.4万", "24000"),
    pytest.param("一百二", None, id="ambiguous-hundred"), ("二百五", None),
    ("3成", "0.3"), ("4成", "0.4"), ("5千", "5000"),
    ("正１２点五万件", "125000"), ("负两千零五", "-2005"), ("千分之七", "0.007"),
    ("七点五折", "0.75"), ("三千六", None), ("１．５‰", "0.0015"), ("百分之三十五", "0.35"),
    ("万分之六", "0.0006"),
])
async def test_whole_chinese_numeral_is_selected_and_consumed(literal, value):
    threshold = Decimal(value) if value is not None else Decimal(1)
    source = upload([{"Quantity": threshold - 1}, {"Quantity": threshold + 1}],
                    ({"original_name": "Quantity", "is_measure": True},))
    question = "超过" + literal
    entity, = scan(question, source.schema(), locale="zh-CN")
    assert entity.kind == "number" and entity.quote == literal
    assert entity.value == (threshold if value is not None else None)
    assert question[entity.start:entity.end] == literal
    assert parse_literal(entity.quote, "zh-CN") == (threshold if value is not None else None)
    proposed = plan(filters=[Filter(col="Quantity", op="gt", ent=[entity.id], quote=literal)])
    factory, _ = setup(proposed)
    result = await answer_upload(factory, [source], question, (), "zh-CN")
    if value is None:
        assert result.status == "clarify" and result.reason == "numeric_span" and result.result is None
    else:
        assert result.status == "result" and result.result.matched_rows == 1
        assert result.result.rows[0].cells[0].value == threshold + 1
        assert result.result.consumed_entities == (entity.id,)


@pytest.mark.parametrize("query", [
    pytest.param("一共卖了多少", id="ordinary-total"), "给我一个概览", "帮我看一下总量",
    "万一数据不全也请看总量", "这个汇总十分重要",
    "一起核对总量", "一般怎么查看总量", "给我一览", "一直想查总量", "一并给出汇总",
    "总量一眼能看明白吗", "一向关注总量", "给出唯一口径", "统一看总量", "一定要核对汇总",
    "这次一律汇总", "一贯关心总量", "看半成品的汇总",
    "进一步看合计", "让总量一目了然", "一步到位看总量", "一键查看总量",
    "从一开始就看总体", "请一如既往地汇总", "看一看总量", "问一问总量",
    "按一贯的习惯看合计", "汇总一并给我", "这就看一眼总量", "唯一要知道的是总量",
], ids=[f"ordinary-{i:02d}" for i in range(30)])
async def test_explicit_ignore_allows_ordinary_questions(query):
    source = upload([{"Quantity": 7}])
    entities = scan(query, source.schema(), locale="zh-CN")
    assert entities and all(e.kind == "number" for e in entities)
    factory, stages = setup(plan())
    outcome = await answer_upload(factory, [source], query, (), "zh-CN")
    assert outcome.status == "result" and outcome.result.rows[0].cells[0].value == 7
    assert stages.count("span_uses") == 1
    assert outcome.result.abandoned_entities == tuple(e.id for e in entities)


def test_find_every_numeral_including_real_quantity_lookalikes():
    source = upload([{"Quantity": 12}])
    query = "看看一个月内超过五千件但低于一万二的明细，再查十分钟"
    entities = scan(query, source.schema(), locale="zh-CN")
    assert [e.quote for e in entities if e.kind == "number"] == ["一个月", "五千件", "一万二", "十分钟"]
    first = plan(filters=[Filter(col="Quantity", op="gt", ent=["E2"], quote="五千件")])
    with pytest.raises(PlanError) as exc:
        execute(source.frame, source.schema(), first, entities, question=query, locale="zh-CN")
    assert exc.value.code == "numeric_span"


@pytest.mark.parametrize(("query", "want"), [
    pytest.param("只查10月", 21, id="october"), ("仅看11月", 39),
    ("看看九月的数字", 8), ("汇总二〇二六年十月", 21),
    ("把十一月列出来", 39), ("2026-09-01至2026-10-31的记录", 29),
    ("只筛十月十日", 21),
])
async def test_date_is_consumed_by_filter_or_period_never_rejected(query, want):
    source = upload([{"Date": "2026-09-03", "Quantity": 8}, {"Date": "2026-10-10", "Quantity": 21},
                     {"Date": "2026-11-05", "Quantity": 39}])
    e, = scan(query, source.schema(), locale="zh-CN")
    assert e.kind == "date" and e.value is not None
    for why in ("table_reference", "negated_alternative", "not_candidate"):
        factory, stages = setup(plan(rejected=[Rejected(ent=[e.id], quote=e.quote, why=why)]))
        refused = await answer_upload(factory, [source], query, (), "zh-CN")
        assert refused.status == "clarify" and refused.reason == "date_span" and refused.result is None
        assert stages == ["proposal"]
    for proposed in (plan(time=Time(col="Date", ent=[e.id])), plan(group_by=[Group(grain="month", ent=[e.id])])):
        factory, _ = setup(proposed)
        out = await answer_upload(factory, [source], query, (), "zh-CN")
        assert out.status == "result"
        assert sum(r.cells[0].value for r in out.result.rows) == want
        assert out.result.consumed_entities == (e.id,)


@pytest.mark.parametrize(("query", "kind", "code"), [
    ("发生在十月", "trend", "date_span"), ("超过四成", "threshold", "numeric_span"),
])
def test_descriptive_claim_does_not_execute_numeric_or_temporal_condition(query, kind, code):
    source = upload([{"Date": "2026-10-01", "Quantity": 21}])
    entities = scan(query, source.schema(), locale="zh-CN")
    proposed = plan(claims=[Claim(kind=kind, col="Quantity", ent=[entities[0].id])])
    with pytest.raises(PlanError) as exc:
        execute(source.frame, source.schema(), proposed, entities, question=query, locale="zh-CN")
    assert exc.value.code == code


def test_executor_requires_exact_consumption_report():
    source = upload([{"Date": "2026-10-01", "Quantity": 21}])
    e, = scan("十月", source.schema(), locale="zh-CN")
    require_consumption((e,), (e.id,))
    for wrong in ((), (e.id, e.id)):
        with pytest.raises(PlanError) as exc:
            require_consumption((e,), wrong)
        assert exc.value.code == "date_span"


@pytest.mark.parametrize("grain", ["day", "month"])
async def test_34_total_retained_at_daily_and_monthly_result_scopes(grain):
    rows = [{"Date": d, "Quantity": v, "Row type": status} for d, v, status in [
        ("2026-10-03", 14, "Detail"), ("2026-10-17", 20, "Detail"), ("2026-10-31", 34, "Subtotal"),
    ]]
    proposed = plan(group_by=[Group(grain=grain)])
    for registered in (False, True):
        field_meta = ({"original_name": "Row type", "is_group_key": True,
                       "subtotal_labels": ["Subtotal"]},) if registered else ()
        factory, _ = setup(proposed)
        outcome = await answer_upload(factory, [upload(rows, field_meta)], "请汇总", (), "zh-CN")
        assert outcome.result.matched_rows == (2 if registered else 3)
        assert sum(row.cells[0].value for row in outcome.result.rows) == (34 if registered else 68)
        assert outcome.result.suspected_subtotals is not registered
        assert outcome.status == ("result" if registered else "clarify")


@pytest.mark.parametrize(("query", "groups", "days"), [
    pytest.param("按周看汇总", [Group(grain="week")], ("2026-10-05", "2026-10-06", "2026-10-11"), id="week"),
    ("请按月合计", [Group(grain="month")], ("2026-10-04", "2026-10-12", "2026-10-31")),
    ("请按产品汇总", [Group(col="Product")], ("2026-10-04", "2026-11-12", "2026-12-31")),
    ("我要逐日数据", [Group(grain="day")], ("2026-10-04", "2026/10/4", "2026-10-04T09:00:00Z")),
    ("分产品和月份汇总", [Group(col="Product"), Group(grain="month")],
     ("2026-10-06", "2026-10-11", "2026-10-25")),
])
async def test_each_final_group_detects_its_own_suspicion(query, groups, days):
    rows = [{"Date": d, "Quantity": v, "Product": "茶"} for d, v in zip(days, (9, 13, 22))]
    # Unrelated row prevents the whole-table scope from detecting the equality.
    rows.append({"Date": "2026-09-01", "Quantity": 101, "Product": "糖"})
    factory, _ = setup(plan(group_by=groups))
    out = await answer_upload(factory, [upload(rows)], query, (), "zh-CN")
    assert out.status == "clarify" and out.reason == "suspected_subtotals"
    assert out.result.matched_rows == 4 and out.result.suspected_subtotals
    assert sorted(row.cells[0].value for row in out.result.rows) == [44, 101]
