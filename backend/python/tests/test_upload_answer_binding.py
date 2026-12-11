import json

import pytest

from smartbi.api import chat
from smartbi.services.llm_answer_cache import LlmAnswerCache
from tests import test_weimei_retest_r4 as wire
from tests.analysis_cache_fixtures import analysis_cache


UPLOAD = 5336
ROWS = [
    {"日期": "2026-05-01", "产品": "A01", "观测重量(kg)": 1234.5, "备用重量(kg)": 999},
    {"日期": "2026-05-02", "产品": "B02", "观测重量(kg)": 1234.5, "备用重量(kg)": 888},
]
FIELDS = [("日期", False, False, True), ("产品", False, True, False),
          ("观测重量(kg)", True, False, False), ("备用重量(kg)", True, False, False)]
PLAN = {
    "intent": "compute",
    "filters": [{"col": "产品", "op": "==", "value": "A01"}],
    "metrics": [{"func": "sum", "col": "观测重量(kg)"}],
}


@pytest.mark.asyncio
@pytest.mark.parametrize(("locale", "query", "value"), [
    ("zh-CN", "A01 的观测重量是多少？", "1,234.50 kg"),
    ("en-US", "What is the observed weight for A01?", "1,234.50 kg"),
    ("it-IT", "Qual è il peso osservato per A01?", "1.234,50 kg"),
])
async def test_bound_plan_is_rendered_after_completion_without_narrative(monkeypatch, locale, query, value):
    sent = []

    async def select(_generator, prompt, _system):
        assert all(event not in {"chunk", "done"} for event, _ in sent)
        candidate, = json.loads(prompt)["candidates"]
        assert candidate["unit"] == "kg"
        assert candidate["numerator"][0]["filters"] == [["产品", "==", "A01"]]
        # A mistaken secondary selection and arbitrary advice cannot add prose.
        return json.dumps({"decision": "match", "selections": [
            {"id": candidate["id"]}, {"id": "unsupported", "text": "日均 99000 kg"},
        ]})

    monkeypatch.setattr(chat, "_select_upload_facts", select)
    events, done, narrative, _ = await wire.ask(
        monkeypatch, query, {UPLOAD: (ROWS, FIELDS)}, sheet_id=str(UPLOAD),
        plans=[PLAN], answer="先发未绑定 77777 kg", post=True, locale=locale, observe_event=sent.append,
    )
    assert not narrative
    assert "A01" in done["answer"] and value in done["answer"]
    assert "B02" not in done["answer"]
    assert "".join(body for event, body in events if event == "chunk") == done["answer"]
    assert "77777" not in str(events) and "99000" not in str(events)


@pytest.mark.asyncio
async def test_chart_guard_failure_keeps_the_verified_upload_answer(monkeypatch, analysis_cache, caplog):
    from smartbi.services import upload_answer_binding

    seen = []
    def fail_on_chart(selection, _result, _locale):
        seen.append(selection.facts[0].value)
        raise ValueError("chart guard could not verify the generated chart")

    monkeypatch.setattr(upload_answer_binding, "_chart_selection", fail_on_chart)
    events, done, narrative, _ = await wire.ask(
        monkeypatch, "A01 的观测重量是多少？", {UPLOAD: (ROWS, FIELDS)}, sheet_id=str(UPLOAD),
        plans=[{**PLAN, "publish": "exact"}], answer="未核对 88000 kg", post=True,
    )
    assert seen == [1234.5] and "chart guard could not verify the generated chart" in caplog.text
    assert not narrative and not done.get("incompleteReason") and done["charts"] == []
    assert "A01" in done["answer"] and "1,234.50 kg" in done["answer"]
    assert [event for event, _ in events].count("done") == 1
    assert all(event not in ("error", "charts") for event, _ in events)
    assert "".join(body for event, body in events if event == "chunk") == done["answer"]
    assert all(value not in str(events) for value in ("99000", "88000"))
    _, retried, _, _ = await wire.ask(
        monkeypatch, "A01 的观测重量是多少？", {UPLOAD: (ROWS, FIELDS)}, sheet_id=str(UPLOAD),
        plans=[{**PLAN, "publish": "exact"}], post=True,
    )
    assert seen == [1234.5, 1234.5]
    assert retried["answer"] == done["answer"] and retried["charts"] == []


GROUPED = {**PLAN, "publish": "exact", "group_by": ["产品"], "filters": [
    *PLAN["filters"], {"col": "日期", "op": "==", "value": "2026-05-01"},
]}


@pytest.mark.asyncio
async def test_out_of_scope_question_cannot_replay_unrelated_sales_advice(monkeypatch, analysis_cache):
    rows = [{"产品": "卤鸭掌", "销售额(元)": 476000}, {"产品": "酱牛肉", "销售额(元)": 988000}]
    fields = [("产品", False, True, False), ("销售额(元)", True, False, False)]
    events, done, narrative, planner_calls = await wire.ask(
        monkeypatch, "明天伦敦天气怎么样？", {UPLOAD: (rows, fields)}, sheet_id=str(UPLOAD),
        plans=[{"intent": "none"}], answer="建议调整卤鸭掌定价，销售额 476000 元。", post=True,
    )
    assert any("问题与当前表无关" in prompt and "明天伦敦天气怎么样？" in prompt for prompt in planner_calls)
    assert not narrative and done["incompleteReason"] == "no_usable_plan"
    assert done["charts"] == [] and all(event != "charts" for event, _ in events)
    assert "".join(payload for event, payload in events if event == "chunk") == done["answer"]
    assert all(term not in str(events) for term in ("卤鸭掌", "酱牛肉", "476000", "定价"))


@pytest.mark.asyncio
@pytest.mark.parametrize("plan, reason", [
    ({"intent": "none"}, "no_usable_plan"),
    ({"intent": "no_metric", "missing": "不存在的重量"}, "missing_metric"),
    ({**GROUPED, "metrics": [{"func": "sum", "col": "不存在的重量"}]}, "no_usable_plan"),
    (GROUPED, None),
])
async def test_terminal_chart_has_the_bound_measure_date_and_source(monkeypatch, analysis_cache, plan, reason):
    from tests.test_general_analysis_answer_grounding import post_upload

    question = "2026-05-01 A01 的观测重量按产品列出，不存在的重量不计"
    tables = {UPLOAD: (ROWS, FIELDS)}
    events, sse, narrative, _ = await wire.ask(
        monkeypatch, question, tables, sheet_id=str(UPLOAD), plans=[plan], post=True,
    )
    body = post_upload(monkeypatch, question, ROWS, "", plan=plan)
    assert not narrative and sse.get("incompleteReason") == reason
    assert body["answer"] == sse["answer"]
    assert body["charts"] == sse["charts"]
    assert [payload for event, payload in events if event == "charts"] == ([sse["charts"]] if not reason else [])
    assert "999" not in str(sse["charts"]) and "B02" not in str(sse["charts"])
    if reason:
        assert sse["charts"] == []
        assert not any(char.isdecimal() for char in sse["answer"])
    else:
        [chart] = sse["charts"]
        data = [row["观测重量(kg)"] for row in ROWS if row["产品"] == "A01" and row["日期"] == "2026-05-01"]
        assert "2026-05-01" in chart["title"] and "2026-05-02" not in chart["title"]
        assert chart["option"]["yAxis"]["name"] == "kg"
        assert chart["option"]["xAxis"]["data"] == ["A01"]
        assert chart["option"]["series"] == [{"type": "bar", "name": "观测重量(kg)", "data": data}]
        assert f"产品=A01 = {sum(data):,.2f} kg" in body["answer"]


@pytest.mark.asyncio
async def test_warm_chart_cannot_publish_for_another_source(monkeypatch):
    from common import smartbi_analysis_cache as storage
    from tests.analysis_cache_fixtures import MemoryCache

    cache = MemoryCache()
    monkeypatch.setattr(storage, "get_cache", lambda: cache)
    inputs = {"sheet_id": str(UPLOAD), "plans": [GROUPED], "post": True}
    question = "2026-05-01 A01 的观测重量按产品列出"
    table = {UPLOAD: (ROWS, FIELDS)}
    _, cold, _, _ = await wire.ask(monkeypatch, question, table, **inputs)
    hot_frames, hot, _, _ = await wire.ask(monkeypatch, question, table, **inputs)
    assert cold["charts"] and hot["cacheHit"]
    assert all(cold.get(key) == hot.get(key) for key in ("answer", "charts", "blocks"))
    assert [value for event, value in hot_frames if event == "charts"] == [cold["charts"]]
    [entry] = [value for _, value in cache.values.values() if value.get("schema") == "upload-bound-result-v6"]
    entry["chart_source_id"] = UPLOAD + 1
    stale_frames, stale, _, _ = await wire.ask(monkeypatch, question, table, **inputs)
    assert stale["cacheHit"] and stale["answer"] == cold["answer"]
    assert stale["charts"] == [] and all(event != "charts" for event, _ in stale_frames)


def test_refusal_never_publishes_even_if_a_chart_is_carried():
    from smartbi.services.upload_answer_binding import BoundUploadAnswer, publish_upload_charts

    carried = [{"type": "bar", "option": {"series": [{"data": [88888]}]}}]
    for reason in ("missing_metric", "no_usable_plan", "deadline_exceeded", "provider_incomplete",
                   "restricted", "no_source", "future_reason"):
        assert publish_upload_charts(BoundUploadAnswer("", reason, True, charts=carried,
                                                       chart_source_id=UPLOAD), UPLOAD) == []
    assert publish_upload_charts(BoundUploadAnswer("", charts=carried, chart_source_id=UPLOAD), UPLOAD) == []
    assert publish_upload_charts(BoundUploadAnswer("", computed=True, charts=carried,
                                                   chart_source_id=UPLOAD), UPLOAD, restricted=True) == []


@pytest.mark.asyncio
@pytest.mark.parametrize(("mismatch", "locale"), [
    ("unit", "zh-CN"), ("group", "en-US"), ("window", "it-IT"),
])
async def test_equal_number_does_not_authorize_a_stale_scope(monkeypatch, mismatch, locale):
    from smartbi.services.row_level_qa import RowLevelOutcome, execute_plan, validate_plan
    from smartbi.services.upload_answer_binding import _executed_selections
    import pandas as pd

    frame = pd.DataFrame(ROWS)
    foreign_plan = {**PLAN}
    if mismatch == "unit":
        frame = frame.rename(columns={"观测重量(kg)": "观测重量(吨)"})
        foreign_plan["metrics"] = [{"func": "sum", "col": "观测重量(吨)"}]
    elif mismatch == "group":
        foreign_plan["filters"] = [{"col": "产品", "op": "==", "value": "B02"}]
    else:
        foreign_plan["filters"] = [*PLAN["filters"], {"col": "日期", "op": "==", "value": "2026-05-01"}]
    validated = validate_plan(foreign_plan, frame)
    result = execute_plan(frame, validated)
    assert float(result.facts[0].value) == 1234.5
    prior, = _executed_selections(RowLevelOutcome("computed", plan=validated, result=result))

    async def select(*_):
        return json.dumps({"decision": "match", "selections": [{"id": prior.id}]})

    monkeypatch.setattr(chat, "_select_upload_facts", select)
    events, done, narrative, _ = await wire.ask(
        monkeypatch, "Report the total observed weight for A01 alone.", {UPLOAD: (ROWS, FIELDS)}, sheet_id=str(UPLOAD),
        plans=[PLAN], answer="1234.50 kg", post=True, locale=locale,
    )
    assert not narrative and done["incompleteReason"] == "no_usable_plan"
    assert not any(character.isdecimal() for character in done["answer"])
    assert "".join(body for event, body in events if event == "chunk") == done["answer"]


@pytest.mark.asyncio
@pytest.mark.parametrize(("failure", "reason"), [
    ("no_plan", "no_usable_plan"),
    ("incomplete", "provider_incomplete"),
    ("deadline", "deadline_exceeded"),
    ("no_selection", None),
])
async def test_sse_failure_and_fallback_skip_legacy_text_cache(monkeypatch, failure, reason):
    cache_reads = []

    async def old_cache(*_args, **_kwargs):
        cache_reads.append(True)
        return {"answer_text": "之前是 99000 kg", "charts": [], "hit_count": 4}

    async def select(*_):
        if failure == "deadline":
            raise TimeoutError
        if failure == "incomplete":
            return ""
        return '{"decision":"match","selections":[]}'

    monkeypatch.setattr(LlmAnswerCache, "get", old_cache)
    monkeypatch.setattr(chat, "_select_upload_facts", select)
    events, done, narrative, _ = await wire.ask(
        monkeypatch, "A01 的观测重量是多少？", {UPLOAD: (ROWS, FIELDS)}, sheet_id=str(UPLOAD),
        plans=[{"intent": "none"} if failure == "no_plan" else PLAN], answer="猜测 88000 kg",
    )
    assert not narrative and not cache_reads
    assert done.get("incompleteReason") == reason
    assert ("1,234.50 kg" in done["answer"]) is (reason is None)
    assert "99000" not in str(events) and "88000" not in str(events)


@pytest.mark.asyncio
async def test_missing_upload_rows_cannot_fall_through_to_direct_text(monkeypatch):
    events, done, narrative, calls = await wire.ask(
        monkeypatch, "请计算 A01 的观测重量", {UPLOAD: ([], FIELDS)}, sheet_id=str(UPLOAD),
        request_options={"upload_explicitly_selected": True}, plans=[PLAN], answer="无源猜测 88000 kg",
    )
    assert not narrative and not calls
    assert done["incompleteReason"] == "no_source"
    assert "88000" not in str(events)


@pytest.mark.asyncio
async def test_literal_null_filter_cannot_publish_as_a_missing_count(monkeypatch):
    null_plan = {**PLAN, "filters": [{"col": "备用重量(kg)", "op": "==", "value": None}]}

    async def select(*_):
        return '{"decision":"match","selections":[]}'

    monkeypatch.setattr(chat, "_select_upload_facts", select)
    events, done, _, _ = await wire.ask(
        monkeypatch, "备用重量没填的记录有几条？", {UPLOAD: (ROWS, FIELDS)}, sheet_id=str(UPLOAD),
        plans=[null_plan],
    )
    assert done["incompleteReason"] == "no_usable_plan"
    assert not any(character.isdecimal() for character in done["answer"])


@pytest.mark.asyncio
async def test_exact_plan_does_not_require_a_second_model_to_publish(monkeypatch):
    async def fail(*_):
        pytest.fail("An explicitly resolved, executed plan reached a second model")

    monkeypatch.setattr(chat, "_select_upload_facts", fail)
    events, done, _, _ = await wire.ask(
        monkeypatch, "请合计 A01 的观测重量", {UPLOAD: (ROWS, FIELDS)}, sheet_id=str(UPLOAD),
        plans=[{**PLAN, "publish": "exact"}],
    )
    assert "A01" in done["answer"] and "1,234.50 kg" in done["answer"] and "B02" not in done["answer"]
    assert "".join(text for event, text in events if event == "chunk") == done["answer"]


def test_calendar_day_total_averages_days_and_returns_all_extreme_ties():
    from smartbi.services.row_level_qa import execute_plan, validate_plan
    import pandas as pd

    frame = pd.DataFrame({"日期": ["2026-05-01", "2026-05-01", "2026-05-02", "2026-05-03"],
                          "重量(kg)": [4, 5, 9, 3]})
    base = {"kind": "calendar", "col": "重量(kg)", "window": {"col": "日期"}}

    def facts(operation):
        plan = validate_plan({"intent": "compute", "operation": {**base, "aggregate": operation}}, frame)
        return execute_plan(frame, plan).facts

    mean, = facts("mean_day_total")
    assert mean.value == 7 and mean.unit == "kg"
    winners = facts("max_day_total")
    assert [(fact.group, fact.value, fact.unit) for fact in winners] == [
        ((("日期", "2026-05-01"),), 9, "kg"), ((("日期", "2026-05-02"),), 9, "kg"),
    ]


@pytest.mark.asyncio
async def test_plain_plan_uses_the_typed_null_predicate_on_the_full_source(monkeypatch):
    query = "数出已经登记产出、但检查值留空的记录"
    rows = [
        {"产出": 0, "检查值": "", "标签": "included-zero"},
        {"产出": 8, "检查值": "  ", "标签": "included-whitespace"},
        {"产出": 7, "检查值": 0, "标签": "excluded-present-zero"},
        {"产出": None, "检查值": None, "标签": "excluded-no-output"},
    ]
    fields = [(name, name != "标签", name == "标签", False) for name in rows[0]]
    plan = {"intent": "compute", "publish": "exact", "filters": [
        {"col": "产出", "op": "present"}, {"col": "检查值", "op": "is_null"},
    ], "metrics": [{"func": "count", "col": None}]}
    outcomes = []
    events, done, narrative, _ = await wire.ask(
        monkeypatch, query, {UPLOAD: (rows, fields)}, sheet_id=str(UPLOAD), plans=[plan],
        computed_blocks=outcomes,
    )
    assert "命中 2 / 4 行" in outcomes[0]
    # Both conditions are stated in the reader's words, not as plan tokens (B418).
    assert "产出 有值" in done["answer"] and "检查值 为空" in done["answer"]
    assert "present" not in done["answer"] and "is_null" not in done["answer"].replace("\\", "")
    assert "2 行" in done["answer"] and not done.get("incompleteReason") and not narrative
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]


@pytest.mark.asyncio
async def test_text_fact_keeps_deliberately_selected_long_cell_and_row_limit(monkeypatch):
    note = "工位 A01 复核记录：" + "已核对交接标签和工装。" * 9
    hidden = "工位 B02 不在这次筛选内"
    rows = [{"工位": "A01", "备注": note}, {"工位": "A01", "备注": "限行后不展示"}, {"工位": "B02", "备注": hidden}]
    fields = [("工位", False, True, False), ("备注", False, False, False)]
    plan = {"intent": "compute", "publish": "exact", "filters": [{"col": "工位", "op": "==", "value": "A01"}],
            "columns": ["工位", "备注"], "limit": 1}
    events, done, _, _ = await wire.ask(
        monkeypatch, "列出 A01 的一条交接情况", {UPLOAD: (rows, fields)}, sheet_id=str(UPLOAD), plans=[plan],
    )
    assert "命中 2 / 3 行" in done["answer"] and note in done["answer"]
    assert hidden not in done["answer"] and "限行后不展示" not in done["answer"]
    assert "".join(text for kind, text in events if kind == "chunk") == done["answer"]


@pytest.mark.asyncio
@pytest.mark.parametrize("from_source", [False, True], ids=["asked-range", "threshold-column"])
async def test_explicit_threshold_publishes_only_measured_violations(monkeypatch, from_source):
    rows = [
        {"点位": "A", "温度(℃)": 37, "温度上限(℃)": 40},
        {"点位": "B", "温度(℃)": 43, "温度上限(℃)": 41},
        {"点位": "C", "温度(℃)": None, "温度上限(℃)": 40},
        {"点位": "D", "温度(℃)": 44, "温度上限(℃)": None},
    ]
    fields = [("点位", False, True, False), ("温度(℃)", True, False, False), ("温度上限(℃)", True, False, False)]
    op, bound = (">", {"column": "温度上限(℃)"}) if from_source else ("outside", {"lower": 30, "upper": 42})
    query = "数一数并列出超过源表温度上限的点位" if from_source else "数一数并列出超出 30 到 42℃ 的点位"
    plan = {"intent": "compute", "publish": "exact", "columns": list(rows[0]), "limit": 10,
            "filters": [{"col": "温度(℃)", "op": op, "value": bound}]}
    executed = []
    events, done, narrative, _ = await wire.ask(
        monkeypatch, query, {UPLOAD: (rows, fields)}, sheet_id=str(UPLOAD), plans=[plan],
        executed_outcomes=executed, answer="所有点位均正常。根因是设备老化。",
    )
    body = done["answer"]
    expected = [["B", 43, 41]] if from_source else [["B", 43, 41], ["D", 44, None]]
    assert [row[:2] for row in executed[0].result.rows] == [row[:2] for row in expected]
    assert not done.get("incompleteReason") and not narrative
    assert f"命中 {len(expected)} / 4 行" in body and "点位: B · 温度(℃): 43" in body
    assert ("点位: D" in body) is not from_source
    assert ("温度(℃) \\> 温度上限(℃)" if from_source else "outside \\[30, 42\\]") in body
    forbidden = ("点位: A", "点位: C", "均正常", "设备老化")
    assert all(word not in body for word in forbidden)
    assert all(word not in chunk for kind, chunk in events if kind == "chunk" for word in forbidden)


@pytest.mark.asyncio
async def test_writeback_records_only_the_published_bound_answer(monkeypatch):
    class WithUser(wire._Request):
        def __init__(self):
            super().__init__()
            self.state.user_id = 98

    written = []

    async def select(*_):
        return '{"decision":"match","selections":[]}'

    monkeypatch.setattr(wire, "_Request", WithUser)
    monkeypatch.setattr(chat, "_select_upload_facts", select)
    monkeypatch.setattr(chat, "_v2_writeback_bg", lambda *args, **kwargs: written.append(kwargs))
    _, done, _, _ = await wire.ask(
        monkeypatch, "A01 的观测重量是多少？", {UPLOAD: (ROWS, FIELDS)}, sheet_id=str(UPLOAD),
        request_options={"session_id": "bound-test"}, plans=[PLAN], answer="未发布文本 88888 kg",
    )
    assert len(written) == 1
    assert written[0]["answer"] == done["answer"] and written[0]["upload_id"] == UPLOAD
    assert "88888" not in written[0]["answer"]


@pytest.mark.asyncio
async def test_missing_metric_emits_fixed_reason_without_echoing_model_label(monkeypatch):
    events, done, _, _ = await wire.ask(
        monkeypatch, "A01 的观测重量是多少？", {UPLOAD: (ROWS, FIELDS)}, sheet_id=str(UPLOAD),
        plans=[{"intent": "no_metric", "missing": "替代结果 88888 kg"}], post=True, locale="en-US",
    )
    assert done["incompleteReason"] == "missing_metric"
    assert "lacks the required fields" in done["answer"] and "88888" not in str(events)


@pytest.mark.asyncio
@pytest.mark.parametrize(("prices", "poison_plan", "poison_render"), [
    (True, None, False), (False, None, False), (False, "售价773311元", False), (False, 773311, False),
    (False, None, True),
], ids=["priced", "restricted", "price-string", "unrequested-number", "final-money"])
async def test_json_upload_and_restricted_stream_bypass_narrative(monkeypatch, prices, poison_plan, poison_render):
    from fastapi import FastAPI
    from httpx import ASGITransport, AsyncClient
    from auth_middleware import JWTAuthMiddleware
    from tests.analysis_cache_fixtures import text_with_stop
    from tests.test_chart_insight_answer_cache import SECRET, headers

    rows = [{"产品": "A01", "销量": 7, "收入": 998877}] * 200 + [
        {"产品": "665544", "销量": 5, "收入": 887766},
    ]
    tables = {UPLOAD: (rows, [("销量", True, False, False), ("收入", True, False, False)])}

    async def pool():
        return wire._Pool(wire.FakeConn(tables, []))

    async def permission(_):
        return prices

    captured = []

    async def select(_generator, prompt, _system):
        captured.append(prompt)
        if not prices:
            assert all(value not in prompt for value in ("998877", "887766", "665544", "773311"))
        if "candidates" in prompt:
            assert not poison_plan
            return '{"decision":"match","selections":[]}'
        if not prices:
            assert "收入" not in prompt
        if poison_plan:
            return json.dumps({"intent": "compute", "metrics": [{"func": "sum", "col": "销量"}],
                               "filters": [{"col": "销量", "op": ">=", "value": poison_plan}]})
        return '{"intent":"compute","metrics":[{"func":"sum","col":"销量"}]}'

    async def forbidden(*args, **kwargs):
        pytest.fail("The owned upload reached the free-text model")

    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    monkeypatch.setattr(chat, "can_view_insight_prices", permission)
    monkeypatch.setattr(chat, "_select_upload_facts", select)
    monkeypatch.setattr(chat, "text_with_finish_reason", text_with_stop)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", forbidden)
    if poison_render:
        monkeypatch.setattr("smartbi.services.upload_answer_binding._render_selected", lambda *_: "$773311.00")
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(chat.router, prefix="/api/chat")
    request = {"query": "What is the sum of the sales volume column?", "sheet_id": str(UPLOAD),
               "upload_explicitly_selected": True}
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        reply = await client.post("/api/chat/general-analysis", json=request,
                                  headers={**headers(wire.FACTORY, stream=True), "Accept-Language": "en-US"})
        assert reply.status_code == 200
        body = reply.json()["answer"]
        assert ("1,405.00" in body) is (poison_plan is None and not poison_render)
        assert all(value not in body for value in ("998877", "887766", "665544", "773311"))
        if not prices:
            reply = await client.post("/api/chat/general-analysis-stream", json=request,
                                      headers={**headers(wire.FACTORY, stream=True), "Accept-Language": "en-US"})
            events = wire._parse_sse(reply.text)
            assert next(body for event, body in events if event == "done")["answer"] == body
            assert all(value not in reply.text for value in ("998877", "887766", "665544", "773311"))
    if not prices:
        assert all(value not in prompt for prompt in captured for value in ("998877", "887766", "665544", "773311"))
    if poison_plan:
        assert len(captured) == 2 and all("candidates" not in prompt for prompt in captured)


@pytest.mark.asyncio
async def test_hot_bound_cache_cannot_publish_after_price_revocation(monkeypatch, analysis_cache):
    from fastapi import FastAPI
    from httpx import ASGITransport, AsyncClient
    from auth_middleware import JWTAuthMiddleware
    from tests.analysis_cache_fixtures import text_with_stop
    from tests.test_chart_insight_answer_cache import SECRET, headers

    rows = [{"产品": "A01", "销量": 7, "销售金额(元)": 987654321}]
    fields = [("产品", False, True, False), ("销量", True, False, False), ("销售金额(元)", True, False, False)]
    can_view_prices = True

    async def pool():
        return wire._Pool(wire.FakeConn({UPLOAD: (rows, fields)}, []))

    async def permission(_):
        return can_view_prices

    async def plan(_generator, prompt, _system):
        if not can_view_prices:
            assert "987654321" not in prompt and "销售金额" not in prompt
            return '{"intent":"no_metric","missing":"requested amount"}'
        return '{"intent":"compute","publish":"exact","metrics":[{"func":"sum","col":"销售金额(元)"}]}'

    async def call(generator, prompt, system, **_options):
        return await plan(generator, prompt, system)

    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    monkeypatch.setattr(chat, "can_view_insight_prices", permission)
    monkeypatch.setattr(chat, "_select_upload_facts", plan)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm", call)
    monkeypatch.setattr(chat, "text_with_finish_reason", text_with_stop)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(chat.router, prefix="/api/chat")
    request = {"query": "请计算销售金额合计", "sheet_id": str(UPLOAD), "upload_explicitly_selected": True}

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        async def fetch():
            response = await client.post("/api/chat/general-analysis-stream", json=request,
                                         headers=headers(wire.FACTORY, stream=True))
            assert response.status_code == 200
            events = wire._parse_sse(response.text)
            done = next(payload for event, payload in events if event == "done")
            assert "".join(payload for event, payload in events if event == "chunk") == done["answer"]
            return events, done

        _, cold = await fetch()
        assert not cold["cacheHit"] and cold["cacheToken"]
        assert "987,654,321" in cold["answer"] and "元" in cold["answer"]
        _, warm = await fetch()
        assert warm["cacheHit"] and warm["cacheToken"] == cold["cacheToken"]
        assert warm["answer"] == cold["answer"]
        can_view_prices = False
        events, restricted = await fetch()
        assert not restricted["cacheHit"] and restricted.get("cacheToken") != warm["cacheToken"]
        assert all(value not in str(events) for value in ("987654321", "987,654,321"))
