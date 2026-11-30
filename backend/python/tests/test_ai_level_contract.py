"""AI level routing through signed requests, shared egress and real cache keys."""
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
import json
from uuid import UUID, uuid4

from fastapi import FastAPI
from fastapi.responses import StreamingResponse
from httpx import ASGITransport, AsyncClient, MockTransport, Response
import jwt
import pytest

from auth_middleware import JWTAuthMiddleware
from common import factory_secrecy, llm_client, llm_metrics, llm_router
from common.ai_level_context import LevelTurn, current_level_turn, level_evidence
from common.llm_cache import cache_key
from common.smartbi_analysis_cache import AnalysisScope, result_key
from smartbi.services import ai_levels
from tests.analysis_cache_fixtures import analysis_cache  # noqa: F401

SECRET = "ai-level-fixture-signing-secret-longer-than-32"
FACTORY = "LEVEL_TEST_1"
OTHER = "LEVEL_TEST_2"
LOW = {"version": "v1", "location": "fixture-local", "decision": [["test", "decision-v1"]],
       "generation": [["test", "generation-v1"]]}
HIGH = {"version": "v1", "location": "fixture-cloud", "decision": [["test", "decision-v2"]],
        "generation": [["test", "generation-v2"]]}
REQUEST = {"messages": [{"role": "user", "content": "测试问题"}]}


def catalog():
    return ai_levels.Catalog.model_validate({"levels": [
        {"id": "basic", "customer_name": "基础", "status": "on", "order": 1,
         "scenes": {scene: LOW for scene in ai_levels.SCENES}},
        {"id": "standard", "customer_name": "标准", "status": "on", "order": 2,
         "scenes": {scene: HIGH for scene in ai_levels.SCENES}},
        {"id": "advanced", "customer_name": "高级", "status": "shadow", "order": 3,
         "scenes": {scene: HIGH for scene in ai_levels.SCENES}},
    ]})


def auth_headers(factory=FACTORY, role="operator", **headers):
    claims = {"factoryId": factory, "role": role, "userId": 19, "sub": "ai-level-test",
              "exp": datetime.now(timezone.utc) + timedelta(minutes=3)}
    if factory == "PLATFORM":
        claims["actorType"] = "PLATFORM_ADMIN"
    return {"Authorization": f"Bearer {jwt.encode(claims, SECRET, algorithm='HS256')}", **headers}


def app_with_auth(snapshot=None):
    app = FastAPI()
    if snapshot is None:
        snapshot = ai_levels.EnrollmentSnapshot()
        snapshot.factories = frozenset({FACTORY})
    app.add_middleware(ai_levels.AILevelMiddleware, snapshot=snapshot, signing_key=SECRET.encode())
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    return app


def policy(ceiling="standard"):
    return ai_levels.FactoryPolicy(default_level="basic", max_level=ceiling)


def test_turn_identity_binds_ticket_and_client_id_to_authenticated_actor():
    key = SECRET.encode()
    nonce = str(uuid4())
    turn, signed = ai_levels.turn_ticket(key, FACTORY, "19", None, None, client_turn=nonce)
    assert ai_levels.turn_ticket(key, FACTORY, "19", None, signed) == (turn, signed)
    assert ai_levels.turn_ticket(key, FACTORY, "19", None, signed, client_turn=str(uuid4()))[0] != turn
    for factory, user in ((OTHER, "19"), (FACTORY, "20")):
        assert ai_levels.turn_ticket(key, factory, user, None, signed)[0] != turn
        assert ai_levels.turn_ticket(key, factory, user, None, signed, client_turn=nonce)[0] != turn
    assert ai_levels.turn_ticket(key, FACTORY, "19", "/baseline/a", signed)[0] != turn


@contextmanager
def enrolled(level="basic", scene="upload", *, protected=False, version=None):
    chosen = catalog().levels[0 if level == "basic" else 1]
    route = chosen.scenes[scene]
    if version:
        route = route.model_copy(update={"version": version})
    turn = LevelTurn(uuid4(), FACTORY, scene, level, level, "legacy" if protected else level,
                     "secrecy" if protected else "requested", None if protected else route.runtime(),
                     baseline_namespace=protected)
    token = current_level_turn.set(turn)
    try:
        yield turn
    finally:
        current_level_turn.reset(token)


@pytest.fixture
def upstream(monkeypatch):
    sent = []

    async def handle(request):
        sent.append(request.content)
        payload = json.loads(request.content)
        if payload["model"] == "invalid-output":
            return Response(200, json={"choices": [{"message": {"content": ""}}],
                                       "usage": {"prompt_tokens": 3, "total_tokens": 3}})
        if payload["model"] == "upstream-error":
            return Response(200, json={"error": {"code": "fixture-error"}, "usage": {"total_tokens": 2}})
        if payload.get("stream"):
            events = [
                {"choices": [{"delta": {"content": "ready"}, "finish_reason": "stop"}]},
                {"choices": [], "usage": {"prompt_tokens": 10, "completion_tokens": 2, "total_tokens": 12}},
            ]
            return Response(200, text="".join(f"data: {json.dumps(event)}\n\n" for event in events) + "data: [DONE]\n\n")
        return Response(200, json={"choices": [{"message": {"content": "ready"}}],
                                   "usage": {"prompt_tokens": 10, "completion_tokens": 2, "total_tokens": 12}})

    async def names():
        return []

    raw = AsyncClient(transport=MockTransport(handle), event_hooks={"response": [llm_metrics.metrics_response_hook]})
    client = llm_client._RedactingLLMClient(raw)
    monkeypatch.setattr(llm_router, "_client_for", lambda _: client)
    monkeypatch.setattr(llm_router, "get_llm_http_client", lambda: client)
    monkeypatch.setattr(llm_router, "_refuse_reason", lambda *_: None)
    monkeypatch.setattr(llm_router, "_cb_should_skip", lambda *_: False)
    monkeypatch.setattr(llm_router, "_quota_should_skip", lambda *_: False)
    monkeypatch.setattr(llm_router, "_quota_record_success", lambda *_: None)
    monkeypatch.setattr(llm_router, "_provider_config", lambda _: ("https://fixture.invalid/v1", "fixture"))
    monkeypatch.setitem(llm_router.SLOT_MODELS, llm_router.SLOT.CHAT, [("test", "legacy-model")])
    monkeypatch.setattr(llm_client, "_protected_names_for_egress", names)
    return sent


async def stream_text(slot=llm_router.SLOT.CHAT):
    return "".join([event["text"] async for event in _stream_deltas(slot)])


async def _stream_deltas(slot):
    async for event in llm_router.call_chain_stream(slot, REQUEST):
        if event["type"] == "delta":
            yield event


@pytest.mark.asyncio
@pytest.mark.parametrize("error", ["08006", "57014", "42P01", "42501"])
async def test_unconfigured_wire_and_cache_snapshot(monkeypatch, upstream, error):
    import asyncio
    import asyncpg
    from unittest.mock import AsyncMock
    errors = {"08006": asyncpg.ConnectionFailureError, "57014": asyncio.TimeoutError,
              "42P01": asyncpg.UndefinedTableError, "42501": asyncpg.InsufficientPrivilegeError}
    pool = AsyncMock(side_effect=errors[error]())
    monkeypatch.setattr(ai_levels, "get_pg_pool", pool)
    snapshot = ai_levels.EnrollmentSnapshot()
    await snapshot.refresh()
    assert pool.await_count == 1 and not snapshot.factories

    queue = asyncio.Queue()
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_usage_queue", queue)
    app = app_with_auth(snapshot)

    @app.post("/api/chat/general-analysis")
    async def answer():
        assert current_level_turn.get() is None
        return await llm_router.call_chain(llm_router.SLOT.CHAT, REQUEST)

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://app") as client:
        response = await client.post("/api/chat/general-analysis", headers=auth_headers(**{"X-AI-Level": "advanced"}))
    assert response.status_code == 200
    assert "X-AI-Turn-Id" not in response.headers
    assert pool.await_count == 1
    assert queue.qsize() == 1 and "turn_id" not in queue.get_nowait()
    assert upstream == ['{"messages":[{"role":"user","content":"测试问题"}],"model":"legacy-model"}'.encode()]
    assert cache_key("fixture", "chat") == "a32f947df325aa94f226b02a74d739ab"


def test_invalid_request_defaults_and_ceiling_wins():
    cfg = catalog()
    for requested in ("missing", "!invalid", "advanced"):
        chosen, actual, reason, route = ai_levels.resolve_level(cfg, policy(), "chart", requested, protected=False)
        assert (chosen, actual, reason) == ("basic", "basic", "invalid_level")
        assert route.generation == (("test", "generation-v1"),)
    assert ai_levels.resolve_level(cfg, policy("advanced"), "chart", "advanced", protected=False)[:3] == (
        "advanced", "legacy", "shadow")


@pytest.mark.asyncio
async def test_refresh_failure_retains_last_valid_snapshot(monkeypatch, caplog):
    from types import SimpleNamespace
    from unittest.mock import AsyncMock, MagicMock

    connection = MagicMock()
    connection.fetch = AsyncMock(side_effect=[
        PermissionError(), [{"factory_id": FACTORY}], PermissionError(), PermissionError(), [],
    ])
    context = MagicMock()
    context.__aenter__ = AsyncMock(return_value=connection)
    context.__aexit__ = AsyncMock(return_value=False)
    pool = MagicMock()
    pool.acquire.return_value = context
    monkeypatch.setattr(ai_levels, "get_pg_pool", AsyncMock(return_value=pool))
    clock = SimpleNamespace(monotonic=lambda: tick, time=lambda: 1000 + tick)
    tick = 0
    monkeypatch.setattr(ai_levels, "time", clock)
    caplog.set_level("INFO", logger=ai_levels.__name__)
    snapshot = ai_levels.EnrollmentSnapshot()
    await snapshot.refresh()
    assert not snapshot.factories and snapshot.last_success_at is None
    await snapshot.refresh()
    assert snapshot.factories == {FACTORY} and snapshot.last_success_at == 1000
    tick = ai_levels.STALE_SECONDS
    await snapshot.refresh()
    await snapshot.refresh()
    assert snapshot.factories == {FACTORY} and snapshot.last_success_at == 1000
    assert sum("snapshot stale" in item.message for item in caplog.records) == 1
    await snapshot.refresh()
    assert not snapshot.factories and snapshot.last_success_at == 1000 + tick
    assert sum("snapshot refreshed" in item.message for item in caplog.records) == 2


@pytest.mark.asyncio
async def test_secrecy_unavailable_disables_selected_chain_and_forces_full_redaction(monkeypatch):
    async def unreadable(_):
        raise RuntimeError("policy offline")

    monkeypatch.setattr(factory_secrecy, "_read", unreadable)
    protected = await ai_levels.secrecy_required(FACTORY)
    selected, actual, reason, route = ai_levels.resolve_level(catalog(), policy(), "upload", "standard",
                                                             protected=protected)
    assert (selected, actual, reason, route) == ("standard", "legacy", "secrecy", None)
    with enrolled(protected=True):
        assert await llm_client._egress_redaction_on(FACTORY) is True


@pytest.mark.asyncio
async def test_catalog_outage_uses_exact_legacy_key_and_marks_fallback(monkeypatch):
    async def broken_catalog(_):
        raise RuntimeError("catalog offline")

    monkeypatch.setattr(ai_levels, "load_factory_catalog", broken_catalog)
    app = app_with_auth()
    old_key = cache_key("same", "chat")

    @app.post("/api/chat/general-analysis")
    async def answer():
        turn = current_level_turn.get()
        assert turn is not None and turn.route is None
        assert cache_key("same", "chat") == old_key
        return turn.evidence()

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://app") as client:
        response = await client.post("/api/chat/general-analysis", headers=auth_headers(**{"X-AI-Level": "advanced"}))
    assert response.json()["reason"] == "config_unavailable"
    assert response.headers["X-AI-Level-Reason"] == "config_unavailable"


def test_cache_namespaces_use_actual_level_and_chain_version():
    scope = AnalysisScope(FACTORY, "operator")

    def keys():
        return (
            result_key(scope, "chart-insight", ["fixture"], prompt_version="p", model_version="m").field,
            cache_key("fixture", "chat"),
        )

    legacy = keys()
    with enrolled("basic"):
        basic = keys()
    with enrolled("standard"):
        standard = keys()
    with enrolled("basic", version="v2"):
        changed = keys()
    with enrolled("standard", protected=True):
        protected = keys()
    assert all(len(set(values)) == 5 for values in zip(legacy, basic, standard, changed, protected))


@pytest.mark.asyncio
async def test_configured_both_transports_route_and_meter_real_attempts(monkeypatch, upstream):
    import asyncio
    queue = asyncio.Queue()
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_usage_queue", queue)
    with enrolled("standard") as turn:
        await llm_router.call_chain(llm_router.SLOT.CHAT, REQUEST)
        assert await stream_text() == "ready"
    assert [json.loads(payload)["model"] for payload in upstream] == ["generation-v2"] * 2
    attempts = [queue.get_nowait(), queue.get_nowait()]
    assert queue.empty()
    assert {r["turn_id"] for r in attempts} == {turn.id}
    assert len({r["attempt_id"] for r in attempts}) == 2
    assert all((r["actual_level"], r["total_tokens"], r["usage_failed"]) == ("standard", 12, False)
               for r in attempts)


@pytest.mark.asyncio
async def test_paid_provider_gate_in_configured_chain(monkeypatch, upstream):
    monkeypatch.delenv("LLM_PAID_GENERATIVE", raising=False)
    with enrolled() as turn:
        from common.ai_level_context import LevelRoute
        turn.route = LevelRoute("fixture", "fixture", (("test", "decision"),), (("openai", "refused"),))
        with pytest.raises(llm_router.LLMChainExhausted, match="paid_generative_disabled"):
            await llm_router.call_chain(llm_router.SLOT.CHAT, REQUEST)
    assert upstream == []


@pytest.mark.asyncio
async def test_model_rejections_keep_cost_and_record_failed_attempts(monkeypatch, upstream):
    import asyncio
    from common.ai_level_context import LevelRoute

    queue = asyncio.Queue()
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_usage_queue", queue)
    with enrolled() as turn:
        turn.route = LevelRoute("fixture", "fixture", (("test", "decision"),),
                                (("test", "invalid-output"), ("test", "upstream-error"), ("test", "accepted")))
        await llm_router.call_chain(llm_router.SLOT.CHAT, REQUEST)
    assert len(upstream) == 3
    records = [queue.get_nowait() for _ in upstream]
    assert [(r["model"], r["usage_failed"], r["total_tokens"]) for r in records] == [
        ("invalid-output", True, 3), ("upstream-error", True, 2), ("accepted", False, 12),
    ]


@pytest.mark.parametrize(("body", "failed"), [
    (b'event: done\ndata: {"success":false}\n\n', True),
    (b'event: final\ndata: {"success": false}\n\n', True),
    (b'event: done\ndata: {"success":true,"incomplete":true}\n\n', True),
    (b'event: done\ndata: {"success":true,"incompleteReason":"verification_failed"}\n\n', True),
    (b'data: {"type":"final","success":true,"data":null}\n\n', True),
    (b'event: done\ndata: {"answer":""}\n\n', True),
    (b'event: error\ndata: {}\n\n', True),
    (b'event: verified-upload-answer\ndata: {"success":true,"incomplete":true}\n\n', True),
    (b'event: done\ndata: {"success":true}\n\n', False),
    (b'event: final\ndata: {"success":true,"incompleteReason":"","answer":"complete"}\n\n', False),
])
def test_stream_protocol_failure(body, failed):
    assert ai_levels.failed_event(body) is failed


@pytest.mark.asyncio
async def test_unknown_dynamic_route_cannot_touch_legacy_analysis_caches():
    from unittest.mock import MagicMock

    from common.ai_level_context import cache_identity
    from smartbi.agent.narrative_cache import NarrativeCacheService
    from smartbi.services.llm_answer_cache import LlmAnswerCache

    app = app_with_auth()
    pool = MagicMock()
    narratives = NarrativeCacheService(pool)
    answers = LlmAnswerCache(pool)
    scope = AnalysisScope(FACTORY, "operator")
    baseline = result_key(scope, "dynamic-fixture", {}, prompt_version="1", model_version="1")

    @app.get("/new-analytics/{upload_id}")
    async def new_analytics(upload_id: int):
        assert cache_identity() == (FACTORY, "basic", "legacy")
        key = result_key(scope, "dynamic-fixture", {}, prompt_version="1", model_version="1")
        assert key != baseline
        assert not await narratives.get(FACTORY, "legacy-question")
        assert not await narratives.get_semantic(FACTORY, [1.0], "window", "plan")
        await narratives.put(FACTORY, "legacy-question", "new narrative", None, 1)
        assert not await answers.get(FACTORY, "问题", upload_id)
        await answers.set(FACTORY, "问题", upload_id, "长回答" * 30)
        return {"success": True}

    @app.get("/api/smartbi/analytics/cached/{upload_id}")
    async def registered_template(upload_id: int):
        return {"success": True, "upload_id": upload_id}

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
        unknown = await client.get("/new-analytics/573", headers=auth_headers())
        registered = await client.get("/api/smartbi/analytics/cached/573", headers=auth_headers())
        outsider = await client.get("/api/smartbi/analytics/cached/573", headers=auth_headers(OTHER))
    assert unknown.json() == {"success": True} and "x-ai-turn-id" not in unknown.headers
    assert "x-ai-turn-id" not in registered.headers
    assert registered.json() == outsider.json() and "x-ai-turn-id" not in outsider.headers
    pool.acquire.assert_not_called()


@pytest.mark.asyncio
async def test_signed_identity_stream_and_post_share_turn_id(monkeypatch):
    import asyncio
    queue = asyncio.Queue()
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_usage_queue", queue)

    async def config_for(factory):
        assert factory == FACTORY
        return ai_levels.FactoryCatalog(catalog(), policy())

    async def public_policy(_):
        return {}

    monkeypatch.setattr(ai_levels, "load_factory_catalog", config_for)
    monkeypatch.setattr(factory_secrecy, "_read", public_policy)
    app = app_with_auth()

    @app.post("/api/chat/general-analysis")
    async def post():
        return level_evidence()

    @app.post("/api/chat/general-analysis-stream")
    async def stream():
        async def events():
            from common.ai_level_context import note_cache_hit
            note_cache_hit()
            yield json.dumps(level_evidence())
        return StreamingResponse(events(), media_type="text/event-stream")

    headers = auth_headers(**{"X-AI-Level": "advanced", "X-Factory-Id": OTHER, "X-AI-Turn-Id": str(uuid4())})
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://app") as client:
        post_response = await client.post("/api/chat/general-analysis", headers=headers)
        assert post_response.headers["X-AI-Turn-Id"] != headers["X-AI-Turn-Id"]
        headers["X-AI-Turn-Id"] = post_response.headers["X-AI-Turn-Id"]
        stream_response = await client.post("/api/chat/general-analysis-stream", headers=headers)
    assert stream_response.text.startswith("event: ai_turn\n")
    assert headers["X-AI-Turn-Id"] in stream_response.text
    assert post_response.json()["actualLevel"] == "basic"
    assert post_response.json()["reason"] == "invalid_level"
    normal, streamed = queue.get_nowait(), queue.get_nowait()
    assert normal["turn_id"] == streamed["turn_id"] == UUID(post_response.json()["turnId"])
    assert normal["attempt_id"] != streamed["attempt_id"]
    assert streamed["cache_hit"] is True
    assert current_level_turn.get() is None


@pytest.mark.asyncio
async def test_real_chart_entry_never_reuses_other_level_or_version(monkeypatch, analysis_cache):
    from types import SimpleNamespace
    from unittest.mock import AsyncMock
    from smartbi.api import chart_insight
    from smartbi.services.insights.chart_insight_service import ChartInsightService
    from tests.test_chart_insight_answer_cache import answer, model_result, payload

    cfg = catalog()

    async def config_for(factory):
        assert factory == FACTORY
        return ai_levels.FactoryCatalog(cfg, policy())

    monkeypatch.delenv("CHART_INSIGHT_DETERMINISTIC_FIRST", raising=False)
    monkeypatch.setattr(ai_levels, "load_factory_catalog", config_for)
    monkeypatch.setattr(factory_secrecy, "_read", AsyncMock(return_value={}))
    monkeypatch.setattr(chart_insight, "can_view_insight_prices", AsyncMock(return_value=True))
    service = ChartInsightService(pool=None, budget_tracker=SimpleNamespace(
        check_budget=AsyncMock(return_value=SimpleNamespace(blocked=False)), consume=AsyncMock(),
    ))
    model = AsyncMock(side_effect=model_result)
    monkeypatch.setattr(service, "_call_llm", model)
    monkeypatch.setattr(chart_insight, "_service", service)
    app = app_with_auth()
    app.include_router(chart_insight.router, prefix="/api/smartbi")
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://app") as client:
        async def ask(level):
            response = await client.post("/api/smartbi/chart-insight", json=payload(factory_id=FACTORY),
                                         headers=auth_headers(**{"X-AI-Level": level}))
            return answer(response)

        basic = await ask("basic")
        standard = await ask("standard")
        assert not basic["cacheHit"] and not standard["cacheHit"]
        assert basic["cacheToken"] != standard["cacheToken"]
        assert (await ask("basic"))["cacheHit"] is True
        cfg.levels[0].scenes["chart"].version = "v2"
        assert (await ask("basic"))["cacheHit"] is False
    assert model.await_count == 3


@pytest.mark.asyncio
async def test_financial_chart_registered_partitions_and_legacy_fallback(monkeypatch, analysis_cache):
    from unittest.mock import AsyncMock
    from smartbi.api import financial_dashboard

    snapshot = ai_levels.EnrollmentSnapshot()
    loader = AsyncMock(return_value=ai_levels.FactoryCatalog(catalog(), policy()))
    monkeypatch.setattr(ai_levels, "load_factory_catalog", loader)
    monkeypatch.setattr(factory_secrecy, "_read", AsyncMock(return_value={}))
    monkeypatch.setattr(financial_dashboard, "can_view_insight_prices", AsyncMock(return_value=True))

    async def analyze(_):
        evidence = level_evidence()
        return {"success": True, "analysis": evidence["actualLevel"] if evidence else "legacy"}

    generator = AsyncMock(side_effect=analyze)
    monkeypatch.setattr(financial_dashboard, "_analyze_chart", generator)
    app = app_with_auth(snapshot)
    app.include_router(financial_dashboard.router, prefix="/api/smartbi/financial-dashboard")
    body = {"chart_type": "bar", "analysis_context": "同一张图", "chart_result": {"values": [1, 2]}}
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://app") as client:
        async def ask(level):
            response = await client.post("/api/smartbi/financial-dashboard/analyze", json=body,
                                         headers=auth_headers(**{"X-AI-Level": level}))
            assert response.status_code == 200
            return response.json()

        assert (await ask("basic"))["analysis"] == "legacy"
        assert loader.await_count == 0
        snapshot.factories = frozenset({FACTORY})
        assert (await ask("basic"))["analysis"] == "basic"
        assert (await ask("standard"))["analysis"] == "standard"
        assert (await ask("basic"))["cacheHit"] is True
        loader.side_effect = ConnectionError()
        recovered = await ask("standard")
        assert recovered["analysis"] == "legacy" and recovered["cacheHit"] is True
        assert generator.await_count == 3


@pytest.mark.asyncio
async def test_unrated_drilldown_uses_basic_cache_with_no_catalog_read(monkeypatch):
    from unittest.mock import AsyncMock
    from common.insight_cache import InsightResultCache

    loader = AsyncMock(side_effect=AssertionError("unrated surface queried the catalog"))
    monkeypatch.setattr(ai_levels, "load_factory_catalog", loader)
    memory = InsightResultCache()
    memory.set("fixture", "unpartitioned")
    app = app_with_auth()

    @app.post("/api/chat/drill-down")
    async def baseline():
        assert current_level_turn.get().route is None
        existing = memory.get("fixture")
        memory.set("fixture", "basic")
        return {"stored": existing.insights if existing else None, "evidence": level_evidence()}

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://app") as client:
        hdr = auth_headers(**{"X-AI-Level": "standard"})
        first = (await client.post("/api/chat/drill-down", headers=hdr)).json()
        assert first["stored"] is None and first["evidence"]["actualLevel"] == "basic"
        assert (await client.post("/api/chat/drill-down", headers=hdr)).json()["stored"] == "basic"
    assert memory.get("fixture").insights == "unpartitioned"
    loader.assert_not_awaited()


@pytest.mark.asyncio
async def test_disconnected_asgi_stream_records_failure(monkeypatch):
    import asyncio
    from unittest.mock import AsyncMock

    snapshot = ai_levels.EnrollmentSnapshot()
    snapshot.factories = frozenset({FACTORY})
    monkeypatch.setattr(ai_levels, "load_factory_catalog",
                        AsyncMock(return_value=ai_levels.FactoryCatalog(catalog(), policy())))
    monkeypatch.setattr(factory_secrecy, "_read", AsyncMock(return_value={}))
    queue = asyncio.Queue()
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_usage_queue", queue)
    first_body = asyncio.Event()

    async def app(scope, receive, send):
        async def content():
            yield 'data: {"type":"delta","text":"部分内容"}\n\n'
            await asyncio.Future()
        await StreamingResponse(content(), media_type="text/event-stream")(scope, receive, send)

    async def receive():
        await first_body.wait()
        return {"type": "http.disconnect"}

    async def send(message):
        if message["type"] == "http.response.body":
            first_body.set()

    middleware = ai_levels.AILevelMiddleware(app, snapshot=snapshot, signing_key=SECRET.encode())
    await asyncio.wait_for(middleware({
        "type": "http", "method": "POST", "path": "/api/chat/general-analysis-stream", "headers": [],
        "route": type("Route", (), {"path": "/api/chat/general-analysis-stream"})(),
        "state": {"auth_method": "jwt", "factory_id": FACTORY, "user_id": 3},
        "asgi": {"version": "3.0", "spec_version": "2.3"},
    }, receive, send), timeout=1)
    assert queue.get_nowait()["usage_failed"] is True


@pytest.mark.asyncio
async def test_corpus_level_evidence_uses_existing_consent_and_keeps_separate_hashes(monkeypatch):
    from smartbi.services.distillation_capture import persist_distillation_sample
    from tests.test_distillation_capture import _RecordingPool

    monkeypatch.setenv("SMARTBI_DISTILL_CAPTURE", "1")
    sink = []
    args = dict(source="chat_qa", task_type="qa", input_text="件数 27", teacher_output="数量为 27",
                factory_id=FACTORY)
    for level in ("basic", "standard", "basic"):
        with enrolled(level) as turn:
            await persist_distillation_sample(_RecordingPool(sink, consent={FACTORY: "private"}), **args)
            if sink:
                assert json.loads(sink[-1][1][-1])["aiLevel"] == turn.evidence()
    assert len(sink) == 3
    assert len({params[9] for _, params in sink}) == 3
    for consent in ({}, {FACTORY: "none"}):
        anonymous = []
        with enrolled():
            await persist_distillation_sample(_RecordingPool(anonymous, consent=consent), **args)
        assert "aiLevel" not in json.loads(anonymous[0][1][-1])
        assert "27" not in anonymous[0][1][6] and "27" not in anonymous[0][1][8]
    with enrolled():
        await persist_distillation_sample(_RecordingPool(sink, consent={FACTORY: "withdrawn"}), **args)
    assert len(sink) == 3


@pytest.mark.asyncio
async def test_decision_entry_flywheel_trace_and_usage_share_turn(monkeypatch):
    import asyncio
    from tests.test_intent_flywheel_decision_trace import _app

    queue = asyncio.Queue()
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_usage_queue", queue)
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)

    async def assignment(factory):
        assert factory == "F006"
        return ai_levels.FactoryCatalog(catalog(), policy())

    async def public_policy(_):
        return {}

    monkeypatch.setattr(ai_levels, "load_factory_catalog", assignment)
    monkeypatch.setattr(factory_secrecy, "_read", public_policy)
    app = _app(monkeypatch)
    snapshot = ai_levels.EnrollmentSnapshot()
    snapshot.factories = frozenset({"F006"})
    app.add_middleware(ai_levels.AILevelMiddleware, snapshot=snapshot, signing_key=SECRET.encode())
    app.add_middleware(JWTAuthMiddleware, jwt_secret=SECRET, enabled=True)
    headers = {"X-Internal-Secret": SECRET, "X-Factory-Id": "F006", "X-User-Id": "1686",
               "X-AI-Level": "standard", "X-AI-Turn-Id": str(uuid4())}
    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://app") as client:
        response = await client.post("/api/ai/intent/match", headers=headers, json={
            "query": "请查当前原料的可用库存", "factoryId": "F006", "businessType": "FACTORY",
            "userId": "1686", "role": "operator", "history": [],
        })
    assert response.status_code == 200 and response.json()["success"]
    trace = response.json()["data"]["decisionTrace"]
    assert trace["optionSetHash"].startswith("os-sha256:")
    assert trace["aiLevel"]["actualLevel"] == "standard"
    recorded = queue.get_nowait()
    assert recorded["turn_id"] == UUID(trace["aiLevel"]["turnId"])
    assert recorded["chain_version"] == trace["aiLevel"]["chainVersion"]


_REAL_REFUSE = llm_router._refuse_reason


@pytest.mark.asyncio
@pytest.mark.parametrize("banned", [("aliyun_a_vl", "qwen3.8-flash"), ("aliyun_c_vl", "Qwen3.8-Flash"),
                                    # 2026-11-30 (AI-DECISION-HOTFIX-1130) B 恢复, 但只放行白名单型号:
                                    # B + 停用型号 / B + 名单外型号 / 旧逻辑名 aliyun_b 都必须 0 次请求
                                    ("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_b_vl", "glm-4.7"),
                                    ("aliyun_b", "qwen4-max")])
async def test_level_chain_cannot_bring_back_banned_models_or_off_allowlist_b_models(monkeypatch, upstream, banned):
    """2026-11-25 Steve 定 (B467) 停用型号; 2026-11-30 B 恢复后只放行白名单: 数据库里的等级链配了它们, 两条传输都 0 次请求。"""
    import datetime as dt
    from common.ai_level_context import LevelRoute

    monkeypatch.setattr(llm_router, "_refuse_reason", _REAL_REFUSE)
    monkeypatch.setattr(llm_router, "_today", lambda: dt.date(2026, 11, 25))
    monkeypatch.setitem(llm_router._SAFE_MODELS, banned, None)  # 就算有人同时登记了
    with enrolled() as turn:
        turn.route = LevelRoute("fixture", "fixture", (("test", "decision"),), (banned,))
        with pytest.raises(llm_router.LLMChainExhausted):
            await llm_router.call_chain(llm_router.SLOT.CHAT, REQUEST)
        with pytest.raises(RuntimeError, match="All providers exhausted"):
            await stream_text()
        assert upstream == []
        # 对照: 同一条链里的合格型号照常发, 而且只发它
        turn.route = LevelRoute("fixture", "fixture", (("test", "decision"),), (banned, ("aliyun_a_vl", "qwen4-max")))
        await llm_router.call_chain(llm_router.SLOT.CHAT, REQUEST)
        assert await stream_text() == "ready"
    assert [json.loads(p)["model"] for p in upstream] == ["qwen4-max"] * 2


@pytest.mark.asyncio
async def test_level_chain_sends_an_allowlisted_b_model(monkeypatch, upstream):
    """阳性对照 (AI-DECISION-HOTFIX-1130): B 白名单内的 qwen4-max 经等级链照常发, 证明上面的拒绝来自白名单而不是 B 整体被停。"""
    import datetime as dt
    from common.ai_level_context import LevelRoute

    monkeypatch.setattr(llm_router, "_refuse_reason", _REAL_REFUSE)
    monkeypatch.setattr(llm_router, "_today", lambda: dt.date(2026, 11, 30))
    pair = ("aliyun_b_vl", "qwen4-max")
    assert llm_router._refuse_reason(*pair) is None
    with enrolled() as turn:
        turn.route = LevelRoute("fixture", "fixture", (("test", "decision"),), (pair,))
        await llm_router.call_chain(llm_router.SLOT.CHAT, REQUEST)
    assert [json.loads(p)["model"] for p in upstream] == ["qwen4-max"]
