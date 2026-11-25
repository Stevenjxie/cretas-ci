"""Replay the bilingual gateway contract through JWT-authenticated SmartBI routes."""
import json
import os
import re
from decimal import Decimal
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
from fastapi import FastAPI
from httpx import ASGITransport, AsyncClient

from auth_middleware import JWTAuthMiddleware
from common.ai_output_language import valid_output
from smartbi.api import chart_insight, chat
from smartbi.services.insights import chart_insight_service
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401
from tests.test_chart_insight_answer_cache import PATH, SECRET, headers, payload


LOCALES = ("zh-CN", "en-US", "it-IT")
FACTORY = "FOOD_0000_001"
ANSWERS = {
    "zh-CN": (
        "这批投入了6300 kg。", "这批产出了3087 kg。", "第一张表的成品出成率是49.0%。",
        "数量合计 · 2026-11-17较图中上一期2026-11-16，下降 51.0%。",
        "数量合计 · BCP2026100003占图内合计的 73.0%。",
    ),
    "en-US": (
        "The input for this batch was 6300 kg.", "The output for this batch was 3087 kg.",
        "The production yield was 49.0%.",
        "Quantity total · In 2026-11-17 compared with the previous plotted period 2026-11-16, down 51.0%.",
        "Quantity total · BCP2026100003 accounted for 73.0% of the chart total.",
    ),
    "it-IT": (
        "Il peso in ingresso per il lotto è di 6300 kg.", "Il peso in uscita per il lotto è di 3087 kg.",
        "La resa di produzione è del 49,0%.",
        "Quantità totale · Nel periodo 2026-11-17 rispetto al precedente nel grafico 2026-11-16, in calo di 51,0%.",
        "Quantità totale · BCP2026100003 rappresenta il 73,0% del totale del grafico.",
    ),
}


def _events(response):
    assert response.status_code == 200, response.text
    events = {}
    for frame in response.text.strip().split("\n\n"):
        event_line, data_line = frame.splitlines()
        event = event_line.removeprefix("event: ")
        value = json.loads(data_line.removeprefix("data: "))
        events[event] = events.get(event, "") + value if event == "chunk" else value
    return events


@pytest.fixture
async def entry(monkeypatch, analysis_cache):
    from common import llm_router

    async def configured_price_grant(request):
        return request.state.role == "finance_manager"

    monkeypatch.setattr(chart_insight, "can_view_insight_prices", configured_price_grant)
    from smartbi.services.insights.chart_source import ChartMeasure

    async def registered(upload, *_):
        return ChartMeasure("quantity", "", "operating", "sum", upload == 75)

    monkeypatch.setattr(chart_insight, "resolve_upload_chart", registered)
    monkeypatch.setattr(chat, "can_view_insight_prices", configured_price_grant)
    monkeypatch.delenv("CHART_INSIGHT_DETERMINISTIC_FIRST", raising=False)
    budget = SimpleNamespace(check_budget=AsyncMock(return_value=SimpleNamespace(blocked=False)), consume=AsyncMock())
    captured = AsyncMock()
    monkeypatch.setattr(chart_insight_service, "persist_distillation_sample", captured)
    monkeypatch.setattr(chat, "_capture_qa_distillation", AsyncMock())
    monkeypatch.setattr(chat, "_v2_writeback_bg", lambda *args, **kwargs: None)
    calls = []

    async def chart_model(_slot, request):
        prompt, data = (message["content"] for message in request["messages"])
        locale = next(locale for locale in LOCALES if f"({locale})" in prompt)
        assert "工序 =" in prompt
        facts = json.loads(data)["facts"]
        by_relation = {fact["relation"]: fact["id"] for fact in facts}
        chart_num = 3 if "adjacent_percent" in by_relation else 4
        calls.append((locale, chart_num))
        fact_id = by_relation["adjacent_percent" if chart_num == 3 else "share"]
        return {"choices": [{"finish_reason": "stop", "message": {"content": json.dumps({"selections": [{"id": fact_id}]})}}]}


    async def chat_stream(self, user, system, *, completion, **kwargs):
        locale = next((locale for locale in LOCALES if f"({locale})" in (system or "")), "zh-CN")
        assert locale == "zh-CN" or "出成率 =" in system
        if locale == "it-IT":
            assert "投入 = quantità in ingresso" in system
            assert "产出 = quantità prodotta" in system
        question_num = ("投入", "产出", "出成率").index(user.split("？", 1)[0])
        calls.append((locale, question_num))
        yield ANSWERS[locale][question_num]
        completion.completed = True

    monkeypatch.setattr(llm_router, "call_chain", chart_model)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", chat_stream)
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET)
    app.include_router(chart_insight.router, prefix="/api/smartbi")
    app.include_router(chat.router, prefix="/api/chat")
    monkeypatch.setattr(chart_insight, "_service",
                        chart_insight_service.ChartInsightService(pool=None, budget_tracker=budget))
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        yield client, calls, captured, budget


async def test_five_questions_and_charts_share_data_but_never_share_a_language_entry(entry, monkeypatch):
    client, calls, _, budget = entry
    artifact = {}
    fixtures = [
        payload(factory_id=FACTORY, chart_type="LINE", x_dim="time", dataset_id=75,
                series_values=[6300, 3087], series_labels=["2026-11-16", "2026-11-17"]),
        payload(factory_id=FACTORY, series_values=[730, 270],
                series_labels=["BCP2026100003", "BCP2026100004"]),
    ]
    for locale in LOCALES:
        auth = {**headers(FACTORY), "Accept-Language": locale}
        artifact[locale] = []
        for index in (3, 4, 0, 1, 2):
            before = len(calls)
            for refresh in range(4):
                if index < 3:
                    message = ("投入", "产出", "出成率")[index] + "？原表：投入 6300 kg，产出 3087 kg，出成率 49.0%。"
                    response = await client.post("/api/chat/general-analysis-stream", headers=auth, json={
                        "message": message, "allow_tenant_data_fallback": False,
                    })
                    events = _events(response)
                    assert "done" in events, events
                    result = events["done"]
                    assert events["chunk"] == result["answer"]
                    text = result["answer"]
                else:
                    response = await client.post(PATH, headers=auth, json=fixtures[index - 3])
                    assert response.status_code == 200
                    result = response.json()["data"]
                    assert result is not None and result["source"] == "llm", response.text
                    text = result["finding"]
                assert text == ANSWERS[locale][index]
                assert result["cacheHit"] is bool(refresh)
                assert len(calls) - before == 1
            artifact[locale].append({"case": index, "text": text, "first_model_calls": 1, "three_refresh_model_calls": 0})

    # Rebuild the service instance and use a fresh Redis client through the route.
    monkeypatch.setattr(chart_insight, "_service",
                        chart_insight_service.ChartInsightService(pool=None, budget_tracker=budget))
    for locale in LOCALES:
        response = await client.post(PATH, json=fixtures[0], headers={**headers(FACTORY), "Accept-Language": locale})
        assert response.json()["data"]["cacheHit"]
        assert response.json()["data"]["finding"] == ANSWERS[locale][3]
    denied = await client.post(PATH, json=fixtures[0], headers={**headers("LIUSHANMEN"), "Accept-Language": "it-IT"})
    assert denied.status_code == 403 and denied.json()["code"] == "FACTORY_MISMATCH"
    assert len(calls) == 15
    print(json.dumps({"samples": artifact, "provider_calls": len(calls), "cross_factory_status": denied.status_code},
                     ensure_ascii=False))
    output = os.getenv("SMARTBI_I18N_SAMPLE_JSON")
    if output:
        Path(output).write_text(json.dumps(artifact, ensure_ascii=False, indent=2), encoding="utf-8")


async def test_chart_feedback_cannot_invalidate_a_different_language(entry):
    client, calls, _, _ = entry
    fixture = payload(factory_id=FACTORY, series_values=[730, 270], series_labels=["BCP2026100003", "BCP2026100004"])
    auth = {locale: {**headers(FACTORY), "Accept-Language": locale} for locale in LOCALES}
    answers = {locale: (await client.post(PATH, json=fixture, headers=auth[locale])).json()["data"] for locale in LOCALES}
    english = answers["en-US"]
    vote = {"input_hash": english["input_hash"], "cache_token": english["cacheToken"],
            "vote": "down", "factory_id": FACTORY}
    feedback = "/api/smartbi/insight/feedback"
    wrong = await client.post(feedback, headers=auth["it-IT"], json=vote)
    assert wrong.json()["code"] == "ROW_NOT_FOUND"
    right = await client.post(feedback, headers=auth["en-US"], json=vote)
    assert right.json()["data"]["invalidated"]
    for locale in LOCALES:
        answer = (await client.post(PATH, json=fixture, headers=auth[locale])).json()["data"]
        assert answer["finding"] == answers[locale]["finding"]
        assert answer["cacheHit"] is (locale != "en-US")
    assert len(calls) == 4


@pytest.mark.parametrize(("locale", "text"), [
    ("en-US", "P1 makes up 73.0% of the total. P1 is valued at 730 pounds."),
    ("it-IT", "La quota di P1 è del 73,0%. P1 vale 730 dollari."),
])
async def test_foreign_currency_does_not_bypass_price_visibility(entry, monkeypatch, locale, text):
    from common import llm_router

    client, _, _, _ = entry
    monkeypatch.setattr(llm_router, "call_chain", AsyncMock(return_value={
        "choices": [{"finish_reason": "stop", "message": {"content": json.dumps({"finding": text})}}]
    }))
    fixture = payload(factory_id=FACTORY, series_values=[730, 270], series_labels=["P1", "P2"])
    visible = await client.post(PATH, json=fixture, headers={**headers(FACTORY), "Accept-Language": locale})
    assert visible.json()["code"] == "RESULT_UNAVAILABLE"
    hidden = await client.post(PATH, json=fixture,
                               headers={**headers(FACTORY, role="warehouse_worker"), "Accept-Language": locale})
    assert hidden.json()["code"] == "RESULT_UNAVAILABLE"
    assert text not in hidden.text and text not in visible.text


async def test_italian_chart_retries_incomplete_provider_output_before_caching(entry, monkeypatch):
    from common import llm_router

    client, _, _, _ = entry
    model = AsyncMock(side_effect=[
        {"choices": [{"finish_reason": reason, "message": {"content": json.dumps({"selections": [{"id": "F4"}]})}}]}
        for reason in ("length", "stop")
    ])
    monkeypatch.setattr(llm_router, "call_chain", model)
    fixture = payload(factory_id=FACTORY, series_values=[730, 270], series_labels=["BCP2026100003", "BCP2026100004"])
    auth = {**headers(FACTORY), "Accept-Language": "it-IT"}
    monkeypatch.setattr(chart_insight_service, "_FAILURE_TTL_SECONDS", -1)
    partial = (await client.post(PATH, json=fixture, headers=auth)).json()
    assert partial["data"] is None and partial["code"] == "RESULT_UNAVAILABLE"
    complete = (await client.post(PATH, json=fixture, headers=auth)).json()["data"]
    assert complete["source"] == "llm" and not complete["cacheHit"] and complete["cacheToken"]
    cached = (await client.post(PATH, json=fixture, headers=auth)).json()["data"]
    assert cached["cacheHit"] and cached["finding"] == complete["finding"]
    assert model.await_count == 2


async def test_wrong_language_chat_is_neither_emitted_nor_cached(entry, monkeypatch):
    client, calls, _, _ = entry

    async def wrong_stream(self, *args, completion, **kwargs):
        calls.append("invalid")
        yield "这批投入了6300公斤。"
        completion.completed = True

    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", wrong_stream)
    auth = {**headers(FACTORY), "Accept-Language": "it-IT"}
    for _ in range(2):
        result = await client.post("/api/chat/general-analysis-stream", headers=auth, json={
            "message": "这批投入多少？已知投入6300公斤。", "allow_tenant_data_fallback": False,
        })
        events = _events(result)
        assert "error" in events and "chunk" not in events and "done" not in events
        assert "6300" not in result.text
    assert calls == ["invalid", "invalid"]
    chat._capture_qa_distillation.assert_not_awaited()


RANGE_PLAN = {"intent": "compute", "publish": "exact",
              "metrics": [{"name": "min", "func": "min", "col": "温度℃"},
                          {"name": "max", "func": "max", "col": "温度℃"}]}


@pytest.mark.parametrize("query,finish", [
    ("Qual è l'intervallo della temperatura?", "stop"),
    ("温度的范围是多少？", "stop"),
    ("温度的范围是多少？", "length"),
    ("温度的范围是多少？", "advice"),
    ("温度的范围是多少？", "names"),
    ("温度的范围是多少？", "mixed"),
    ("温度的范围是多少？", "grounding"),
    ("温度的范围是多少？", "numeric"),
    ("温度的范围是多少？", "recheck"),
])
async def test_italian_upload_stream_keeps_verified_numbers(entry, monkeypatch, query, finish):
    from tests.analysis_cache_fixtures import text_with_stop
    from tests.test_weimei_retest_r4 import FakeConn, _Pool

    client, calls, _, _ = entry
    rows = [{"日期": f"2026-10-{day:02}", "温度℃": temperature, "产品": "手工菠菜芝士馅团"}
            for day, temperature in enumerate((31, 42, 43.2), 1)]
    if finish == "mixed":
        rows.append({"日期": "2026-10-04", "温度℃": "1,200", "产品": "手工菠菜芝士馅团"})
    fields = [("日期", False, True, True), ("温度℃", True, False, False), ("产品", False, True, False)]

    async def pool():
        return _Pool(FakeConn({5336: (rows, fields)}, []))

    async def plan(self, *args, **kwargs):
        # The planner is the only model call. "length" models a provider cut-off
        # (text instead of a plan); the other cases return the same range plan.
        if finish == "length":
            return "La temperatura è di 999 °C."
        return json.dumps(RANGE_PLAN)

    async def stream(self, user, system, *, completion, **kwargs):
        # The visible upload answer is rendered by the server; this prose stub only
        # exists so that any leak of model text into the answer is detectable.
        calls.append(user)
        if "English (en-US)" in system:
            yield "The temperature ranged from 31 to 43.2 °C."
            completion.completed = True
            return
        assert "Italian (it-IT)" in system
        if finish not in {"length", "mixed"}:
            yield "La temperatura va da **31** a **43,2** °C."
            if finish == "advice":
                yield "\n\n**Azioni**\n- Ridurre la temperatura entro 7 giorni."
            if finish == "names":
                yield " Il prodotto è 手工菠菜芝士馅团."
            completion.completed = True
        else:
            yield "La temperatura è di 999 °C."

    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
    monkeypatch.setattr(chat, "can_view_insight_prices", AsyncMock(return_value=True))
    monkeypatch.setattr(chat, "text_with_finish_reason", text_with_stop)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm", plan)
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", stream)
    if finish == "grounding":
        from smartbi.services import general_analysis_grounding

        def unavailable(*args, **kwargs):
            raise RuntimeError("forced grounding failure")

        monkeypatch.setattr(general_analysis_grounding, "reconcile_free_answer", unavailable)
    if finish == "numeric":
        monkeypatch.setattr(chat, "detect_numeric_hallucination", lambda *args: "forced numeric guard")
    if finish == "recheck":
        monkeypatch.setattr(chat, "localize_answer", AsyncMock(side_effect=chat.AnswerLanguageError))
    auth = {**headers(FACTORY), "Accept-Language": "it-IT"}
    path = "/api/chat/general-analysis-stream"
    payload = {"query": query, "sheet_id": "5336"}
    response = await client.post(path, headers=auth, json=payload)
    events = _events(response)
    assert "error" not in events, response.text
    assert response.headers["Content-Language"] == "it-IT"
    assert events["chunk"] == events["done"]["answer"]
    # No model prose is ever requested or shown for an upload answer.
    assert not calls and "La temperatura va" not in response.text and "7 giorni" not in response.text
    if finish == "length":
        # A provider cut-off is not a plan: refuse, never show the cut-off number.
        assert "999" not in response.text and "charts" not in events
        assert "Minimo" not in events["chunk"] and "Non ho potuto calcolare" in events["chunk"]
        assert not events["done"].get("cacheHit")
        chat._capture_qa_distillation.assert_not_awaited()
    elif finish == "mixed":
        # As on main: a column that mixes notations ("1,200" next to 43.2) shows no maximum
        # (and no number that depends on the cell); the reason names the column and the cell count.
        chunk = events["chunk"]
        assert "Massimo" not in chunk and "1.200" not in chunk and "1200" not in chunk and "43,20" not in chunk
        assert "«温度℃»" in chunk and "1 celle con notazione incoerente" in chunk and "mixed_notation" in chunk
        assert "charts" not in events and not events["done"].get("cacheHit")
        assert events["done"].get("incompleteReason") == "no_usable_plan"
    else:
        # Facts recomputed from the rows: range 31 .. 43.2, in Italian number format.
        assert "31,00" in events["chunk"] and "Massimo · 温度℃ = 43,20" in events["chunk"]
        assert "43.2" not in events["chunk"] and "999" not in events["chunk"]
        assert events["done"]["success"] and not events["done"].get("incomplete")
        if finish == "names":
            english = _events(await client.post(path, headers={**auth, "Accept-Language": "en-US"}, json=payload))
            assert not english["done"]["cacheHit"] and "43.2" in english["chunk"]
            repeated = _events(await client.post(path, headers=auth, json=payload))
            assert repeated["done"]["cacheHit"] and repeated["chunk"] == events["chunk"]
            assert not calls


def test_italian_total_correction_uses_decimal_comma_without_grouping():
    from smartbi.services import row_level_qa as rowqa

    result = rowqa.ExecResult(columns=["Peso kg"], rows=[[1234.25]], total_rows=1, matched_rows=1,
                              totals={"Peso kg": 1234.25}, asks_total=True)
    rendered, changed = rowqa.reconcile_answer_with_totals("Il peso del lotto è stato misurato.", result, locale="it-IT")
    assert changed and "Totale della fonte (Peso kg) = 1234,25." in rendered
    assert "1,234" not in rendered


@pytest.mark.parametrize("locale,text", [
    ("it-IT", "Il totale è di 12 34,25 rotoli."),
    ("it-IT", "Il totale è di 1'234,25 rotoli."),
    ("it-IT", "In totale si contano 4 settimane."),
    ("it-IT", "In totale sono stati usati 500 rotoli di A."),
    ("en-US", "The total was 1.2 thousand rolls."),
])
def test_foreign_total_does_not_rewrite_ambiguous_numbers(locale, text):
    from smartbi.services import row_level_qa as rowqa

    result = rowqa.ExecResult(columns=["Uso (卷)"], rows=[[1234.25]], total_rows=2, matched_rows=2,
                              totals={"Uso (卷)": 1234.25}, asks_total=True)
    rendered, changed = rowqa.reconcile_answer_with_totals(text, result, locale=locale)
    assert changed and rendered.startswith(text + "\n\n")
    assert ("1234,25" if locale == "it-IT" else "1234.25") in rendered[len(text):]

@pytest.mark.parametrize("locale,total,claim,expected", [
    ("it-IT", 1234.25, "1234,25", "1.234,25"),
    ("it-IT", 1234.25, "1.234,25", "1.234,25"),
    ("it-IT", 1234.25, "999,5", "1.234,25"),
    ("it-IT", 1234, "1,234", "1.234,00"),
    ("en-US", 1234.25, "999.5", "1,234.25"),
    ("en-US", 1234.25, "1,234.25", "1,234.25"),
    ("en-US", 1234, "1,234", "1,234.00"),
])
async def test_upload_total_correction_uses_the_stream_locale(entry, monkeypatch, locale, total, claim, expected):
    # `claim` is what a prose model would have written; the server renders the total
    # recomputed from the rows in the stream locale's number format instead.
    line = "Il totale è di {} rotoli." if locale == "it-IT" else "The total was {} rolls."
    events = await _post_film_total(entry, monkeypatch, locale, total, line.format(claim), plan=TOTAL_PLAN)
    label = "Totale" if locale == "it-IT" else "Total"
    assert events["chunk"] == f"{label} · 用量(卷) = {expected} 卷"
    assert line.format(claim) not in events["chunk"]


@pytest.mark.parametrize("locale,claim,correct_total", [
    ("it-IT", "In totale 52 rotoli di FIL20-C.", False),
    ("it-IT", "In totale sono stati registrati 8 codici.", False),
    ("en-US", "In total 31 days.", False),
    ("en-US", "In total 8 film codes were used, 133 rolls altogether.", True),
    ("it-IT", "Sono stati usati 133 rotoli in totale.", True),
])
async def test_upload_total_preserves_different_quantities(entry, monkeypatch, locale, claim, correct_total):
    # The per-code figure (52 for FIL20-C) and the overall total (133) are different
    # quantities: both are rendered from the rows, neither replaces the other, and the
    # prose claim (right or wrong) is never part of the answer.
    from tests.test_weimei_retest_r3b import FILM_PLAN

    plan = {**FILM_PLAN, "include_total": True, "publish": "exact"}
    events = await _post_film_total(entry, monkeypatch, locale, 133, claim, plan=plan)
    chunk = events["chunk"]
    assert claim not in chunk
    decimal_mark = "," if locale == "it-IT" else "."
    assert f"52{decimal_mark}00" in chunk and f"133{decimal_mark}00" in chunk
    assert chunk.index(f"52{decimal_mark}00") < chunk.index(f"133{decimal_mark}00")


TOTAL_PLAN = {"intent": "compute", "publish": "exact",
              "metrics": [{"name": "用量(卷)", "func": "sum", "col": "用量(卷)"}]}


async def _post_film_total(entry, monkeypatch, locale, total, answer, *, plan):
    from tests.analysis_cache_fixtures import text_with_stop
    from tests.test_weimei_retest_r3b import FILM_FIELDS, FILM_Q
    from tests.test_weimei_retest_r4 import FakeConn, _Pool

    client, calls, _, _ = entry
    quantities = [52, 31, 8, 8, 8, 8, 8, 10] if total == 133 else [total - 100, 100]
    rows = [{"日期": f"2026-10-{day:02}", "周": "2026-W40", "卷膜编码": "FIL20-C" if day == 1 else f"FIL{day}",
             "用量(卷)": quantity} for day, quantity in enumerate(quantities, 1)]
    if total == 133:
        rows.extend({"日期": f"2026-10-{day:02}", "周": "2026-W40", "卷膜编码": "FIL20-C", "用量(卷)": 0}
                    for day in range(9, 32))
    assert sum(Decimal(str(row["用量(卷)"])) for row in rows) == Decimal(str(total))

    async def pool():
        return _Pool(FakeConn({5321: (rows, FILM_FIELDS)}, []))

    async def stream(self, user, system, *, completion, **kwargs):
        calls.append(user)
        yield answer
        completion.completed = True

    monkeypatch.setattr("smartbi.config.get_pg_pool", pool)
    monkeypatch.setattr("smartbi.services.template_rag.cosine_topk", AsyncMock(return_value=[]))
    monkeypatch.setattr(chat, "text_with_finish_reason", text_with_stop)
    monkeypatch.setattr(chat, "can_view_insight_prices", AsyncMock(return_value=True))
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm", AsyncMock(return_value=json.dumps(plan)))
    monkeypatch.setattr(chat.InsightGenerator, "_call_llm_stream_text", stream)
    response = await client.post("/api/chat/general-analysis-stream", json={"query": FILM_Q, "sheet_id": "5321"},
                                 headers={**headers(FACTORY), "Accept-Language": locale})
    events = _events(response)
    assert not calls and "error" not in events, response.text
    assert events["chunk"] == events["done"]["answer"]
    return events


@pytest.mark.parametrize(("locale", "valid", "invented", "wrong_terminology"), [
    ("en-US", "On 2026-11-17 the share of BCP2026100003 was 73.0%.", "The total was 991,234 kg.",
     "The share was 73.0%. Check the ordine di lavoro."),
    ("it-IT", "Il 2026-11-17 la quota di BCP2026100003 è del 73,0%.", "Il totale è di 991.234 kg.",
     "Il totale è del 73,0%. Verifica l'ordine di lavoro."),
])
def test_foreign_numbers_still_require_evidence(locale, valid, invented, wrong_terminology):
    context = chart_insight_service.ChartInsightContext(
        "BAR", "product", "quantity", "sum", "factory", "rank", "finance_visible", FACTORY,
        [730, 270], ["BCP2026100003", "BCP2026100004"], locale=locale,
    )
    assert chart_insight_service._validate_claims({"finding": valid}, context)
    assert not chart_insight_service._validate_claims({"finding": valid + " " + invented}, context)
    assert not valid_output(wrong_terminology, locale)
    assert not valid_output("Il totale è del 73,0%。请检查实际产量与工序记录。", locale)
def test_java_disallowed_aliases_match_python_glossary():
    backend = Path(__file__).resolve().parents[2]
    java = (backend / "java/cretas-api/src/main/java/com/cretas/aims/i18n/AiOutputLanguage.java").read_text(encoding="utf-8")
    glossary = json.loads((backend / "python/common/ai_output_glossary.json").read_text(encoding="utf-8"))
    expected = {}
    for term in glossary.values():
        for locale, aliases in term.get("disallowed", {}).items():
            expected.setdefault(locale, set()).update(aliases)
    declaration = java.split("DISALLOWED_TERMS = Map.of(", 1)[1].split(");", 1)[0]
    actual = {
        locale: set(re.findall(r'"([^"]+)"', aliases))
        for locale, aliases in re.findall(r'"([^"]+)",\s*Set\.of\(([^)]+)\)', declaration)
    }
    assert actual == expected
