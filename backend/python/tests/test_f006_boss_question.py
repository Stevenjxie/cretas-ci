"""Pilot auth/stream acceptance; all model traffic uses an in-process transport."""
import asyncio
import importlib.util
import json
from pathlib import Path
import sys
from types import ModuleType

import httpx
import pytest
from fastapi import FastAPI

from auth_middleware import JWTAuthMiddleware
from food_kb.api import knowledge as knowledge_api
from food_kb.services import knowledge_retriever as kb
from llm.api.f006_boss_question import router
from llm import f006_mini_provider as provider

PATH = "/api/llm/f006-boss-question-stream"
SECRET = "unit-test-internal-secret-only"
ASGI_CLIENT = httpx.AsyncClient
RECALL_QUESTION = "一级召回多久内启动、多久完成"
RECALL_SOURCE = "《食品召回管理办法》（国家市场监督管理总局令第122号，2026-12-01起施行）"
RECALL_EXCERPT = "发现食品安全风险后24小时内完成召回启动；自报送召回计划之日起10日内完成召回。"


@pytest.fixture(autouse=True)
def knowledge_search(monkeypatch):
    class Retriever:
        docs = []
        error = None

        def __init__(self):
            self.calls = []

        async def retrieve(self, **kwargs):
            self.calls.append(kwargs)
            if self.error:
                raise self.error
            return self.docs

    retriever = Retriever()
    monkeypatch.setattr(kb, "get_knowledge_retriever", lambda: retriever)
    return retriever


@pytest.fixture
def gateway(monkeypatch):
    if sys.platform == "win32":
        # The validation function is portable. Do not exercise the POSIX
        # process supervisor when importing it on Windows.
        monkeypatch.setitem(sys.modules, "fcntl", ModuleType("fcntl"))
    path = Path(__file__).resolve().parents[3] / "scripts" / "ops" / "f006_aurora_runtime.py"
    spec = importlib.util.spec_from_file_location("f006_test_gateway", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def app():
    api = FastAPI()
    api.include_router(router, prefix="/api/llm")
    api.include_router(knowledge_api.router, prefix="/api/food-kb")
    api.add_middleware(JWTAuthMiddleware, jwt_secret="unit-test-jwt-only", enabled=False)
    return api


def headers(**overrides):
    result = {"X-Internal-Secret": SECRET, "X-Factory-Id": "F006",
              "X-User-Id": "7", "X-User-Role": "factory_super_admin"}
    result.update(overrides)
    return result


def request(api, auth=None, body=None, path=PATH):
    async def call():
        async with ASGI_CLIENT(transport=httpx.ASGITransport(app=api), base_url="http://unit") as client:
            return await client.post(path, headers=auth or {}, json=body or {"question": "如何检查冷链？"})
    return asyncio.run(call())


@pytest.mark.parametrize("secret", [None, "", "wrong"])
def test_exact_route_never_inherits_public_prefix_or_disabled_auth(monkeypatch, secret):
    if secret is None:
        monkeypatch.delenv("INTERNAL_API_SECRET", raising=False)
    else:
        monkeypatch.setenv("INTERNAL_API_SECRET", secret)
    monkeypatch.setenv("F006_BOSS_MINI_ENABLED", "1")
    assert request(app(), headers()).status_code == 401


@pytest.mark.parametrize("auth", [{}, headers(**{"X-Internal-Secret": ""}),
                                  headers(**{"X-Internal-Secret": "wrong"})])
def test_missing_or_incorrect_service_secret_rejected(monkeypatch, auth):
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    assert request(app(), auth).status_code == 401


@pytest.mark.parametrize("override", [{"X-Factory-Id": "F007"}, {"X-Factory-Id": ""},
    {"X-User-Role": "finance_manager"}, {"X-User-Role": "platform_admin"},
    {"X-User-Id": ""}, {"X-User-Id": "zero"}, {"X-User-Id": "0"},
    {"X-User-Id": "9223372036854775808"}])
def test_wrong_principal_rejected_before_model(monkeypatch, override):
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    monkeypatch.setenv("F006_BOSS_MINI_ENABLED", "1")
    assert request(app(), headers(**override)).status_code == 403


def test_feature_is_default_off(monkeypatch):
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    monkeypatch.delenv("F006_BOSS_MINI_ENABLED", raising=False)
    assert request(app(), headers()).status_code == 503


@pytest.mark.parametrize("body", [{"question": " "}, {"question": "x" * 2001},
    {"question": "问题", "factory_id": "F007"}, {"question": "问题", "model": "other"},
    {"question": "问题", "tools": []}, {"question": "问题", "images": []},
    {"question": "问题", "url": "https://outside.invalid"}])
def test_request_cannot_override_identity_model_tools_or_egress(monkeypatch, body):
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    monkeypatch.setenv("F006_BOSS_MINI_ENABLED", "1")
    assert request(app(), headers(), body).status_code == 422


class Lines(httpx.AsyncByteStream):
    def __init__(self, frames, slow=False):
        self.frames = frames
        self.slow = slow

    async def __aiter__(self):
        if self.slow:
            await asyncio.sleep(0.2)
        for frame in self.frames:
            yield (json.dumps(frame, ensure_ascii=False) + "\n").encode()


def frame(text="", **extra):
    result = {"model": provider.MODEL, "message": {"role": "assistant", "content": text},
              "done": False, **extra}
    if result.get("done") is True and "done_reason" not in extra:
        result["done_reason"] = "stop"
    return result


def install_model(monkeypatch, frames, status=200, slow=False):
    real_client = httpx.AsyncClient
    observed = {"requests": [], "metrics": [], "audits": [], "client": []}

    async def handler(req):
        observed["requests"].append(req)
        return httpx.Response(status, stream=Lines(frames, slow), request=req)

    def factory(**kwargs):
        observed["client"].append(kwargs)
        return real_client(transport=httpx.MockTransport(handler), **kwargs)

    monkeypatch.setattr(provider.httpx, "AsyncClient", factory)
    monkeypatch.setattr(provider, "record_stream_usage", lambda *a, **kw: observed["metrics"].append((a, kw)))
    monkeypatch.setattr(provider, "record_egress", lambda record: observed["audits"].append(record))
    return observed


def collect(thinking=False):
    async def run():
        return [event async for event in provider.stream_question("如何检查冷链？", thinking, factory_id="F006")]
    return asyncio.run(run())


def test_real_deltas_terminal_usage_and_fixed_server_model(monkeypatch):
    observed = install_model(monkeypatch, [frame("先检查"), frame("温度。", done=True,
                            prompt_eval_count=10, eval_count=4, done_reason="stop")])
    events = collect(True)
    assert [event["type"] for event in events] == ["meta", "delta", "delta", "done"]
    assert events[-1]["content"] == "先检查温度。"
    assert events[-1]["usage"] == {"inputTokens": 10, "outputTokens": 4, "totalTokens": 14}
    assert observed["metrics"][0][0] == ("mac-mini", provider.MODEL, 10, 4, 14)
    req = observed["requests"][0]
    payload = json.loads(req.content)
    assert str(req.url) == "http://127.0.0.1:11435/api/chat"
    assert payload["model"] == provider.MODEL and payload["think"] is True
    assert set(payload) == {"model", "messages", "stream", "think", "options"}
    assert observed["client"][0]["trust_env"] is False
    audit = observed["audits"][0]
    assert audit.factory_id == "F006" and audit.status_code == 200
    assert audit.prompt_sha256 and not hasattr(audit, "prompt")


def test_system_prompt_sent_to_model_is_factory_persona_without_business_numbers(monkeypatch):
    # 2026-11-14: 识别不出时闲聊自称「专注古生物学与地球历史的白垩纪AI Agent」、并编出「同比增长 8%」。
    # 读的是真正发给模型的那条 system 消息, 不是常量本身。
    observed = install_model(monkeypatch, [frame("先检查温度。", done=True,
                            prompt_eval_count=10, eval_count=4, done_reason="stop")])
    collect()
    messages = json.loads(observed["requests"][0].content)["messages"]
    assert messages[0]["role"] == "system" and messages[1]["content"] == "如何检查冷链？"
    system = messages[0]["content"]
    assert "食品工厂" in system and "只是本系统的品牌名" in system
    assert "与古生物学、恐龙、地质年代没有任何关系" in system
    assert "不得给出任何业务数字或业务事实" in system and "同比" in system
    assert "需要先查一下真实数据" in system


def test_missing_usage_remains_unknown_not_zero(monkeypatch):
    observed = install_model(monkeypatch, [frame("检查温度。", done=True)])
    terminal = collect()[-1]
    assert terminal["type"] == "done" and terminal["usageAvailable"] is False
    assert terminal["usage"] is None and observed["metrics"] == []


@pytest.mark.parametrize("frames,status", [([], 200), ([frame("半个回答")], 200),
    ([frame(done=True)], 200), ([{"error": "sensitive upstream detail"}], 200),
    ([frame("答案", model="other", done=True)], 200), ([], 500),
    ([frame("x", message={"tool_calls": [{}]})], 200),
    ([frame("答案", done=True, prompt_eval_count=-1, eval_count=2)], 200)])
def test_stream_failures_do_not_report_completion_or_cloud_fallback(monkeypatch, frames, status):
    observed = install_model(monkeypatch, frames, status)
    events = collect()
    assert events[-1]["type"] == "error"
    assert not any(event["type"] == "done" for event in events)
    assert observed["audits"][0].status_code == 502
    assert len(observed["requests"]) == 1
    assert observed["metrics"] == []
    assert "sensitive upstream detail" not in str(events)


@pytest.mark.parametrize("reason", ["missing", None, 13, "length", "unexpected"])
def test_incomplete_terminal_after_real_delta_never_reports_done(monkeypatch, reason):
    terminal = frame("", done=True, prompt_eval_count=10, eval_count=4)
    if reason == "missing":
        terminal.pop("done_reason")
    else:
        terminal["done_reason"] = reason
    observed = install_model(monkeypatch, [frame("半个回答"), terminal])
    events = collect()
    assert any(event.get("content") == "半个回答" for event in events if event["type"] == "delta")
    assert events[-1]["type"] == "error" and events[-1]["code"] == "MINI_INCOMPLETE"
    assert not any(event["type"] in ("done", "result", "complete") for event in events)
    assert observed["audits"][0].status_code == 502
    assert len(observed["requests"]) == 1 and observed["metrics"] == []
    assert not provider._inflight.locked()


def test_total_timeout_and_lock_release(monkeypatch):
    observed = install_model(monkeypatch, [frame("慢", done=True)], slow=True)
    monkeypatch.setattr(provider, "TOTAL_TIMEOUT_S", 0.01)
    assert collect()[-1]["code"] == "MINI_TIMEOUT"
    assert not provider._inflight.locked()
    assert observed["audits"][0].status_code == 504


def test_busy_rejects_without_any_outbound_model_request(monkeypatch):
    observed = install_model(monkeypatch, [])

    async def run():
        await provider._inflight.acquire()
        try:
            return [event async for event in provider.stream_question("问题", False, factory_id="F006")]
        finally:
            provider._inflight.release()

    assert asyncio.run(run())[0]["code"] == "MINI_BUSY"
    assert observed["requests"] == [] and observed["audits"] == []


@pytest.mark.parametrize("usage", [{"prompt_eval_count": 1}, {"eval_count": 1},
    {"prompt_eval_count": True, "eval_count": 2}, {"prompt_eval_count": "10", "eval_count": 2},
    {"prompt_eval_count": None, "eval_count": None}])
def test_present_but_corrupt_usage_is_not_an_unknown_success(monkeypatch, usage):
    observed = install_model(monkeypatch, [frame("答案", done=True, **usage)])
    assert collect()[-1]["type"] == "error"
    assert observed["metrics"] == []


def test_audit_failure_does_not_replace_answer_or_hold_pilot_lock(monkeypatch):
    install_model(monkeypatch, [frame("答案", done=True)])

    def fail(_record):
        raise RuntimeError("private audit failure")

    monkeypatch.setattr(provider, "record_egress", fail)
    events = collect()
    assert events[-1]["type"] == "done"
    assert not provider._inflight.locked()
    assert "private audit failure" not in str(events)


def test_usage_record_failure_preserves_real_usage_and_done(monkeypatch):
    install_model(monkeypatch, [frame("答案", done=True, prompt_eval_count=10, eval_count=3)])

    def fail(*_args, **_kwargs):
        raise RuntimeError("private metrics failure")

    monkeypatch.setattr(provider, "record_stream_usage", fail)
    terminal = collect()[-1]
    assert terminal["type"] == "done" and terminal["usage"]["totalTokens"] == 13
    assert not provider._inflight.locked()


def test_other_process_lease_or_lock_failure_never_calls_model(monkeypatch):
    observed = install_model(monkeypatch, [])

    def busy():
        raise provider.MiniBusy()

    monkeypatch.setattr(provider, "acquire_host_lease", busy)
    assert collect()[-1]["code"] == "MINI_BUSY"
    assert not provider._inflight.locked() and observed["requests"] == []

    def unavailable():
        raise OSError("private lock path")

    monkeypatch.setattr(provider, "acquire_host_lease", unavailable)
    assert collect()[-1]["code"] == "MINI_UNAVAILABLE"
    assert not provider._inflight.locked() and observed["requests"] == []


def test_closing_generator_after_first_event_releases_lock_and_connection(monkeypatch):
    observed = install_model(monkeypatch, [frame("答案", done=True)])

    async def run():
        generator = provider.stream_question("问题", False, factory_id="F006")
        assert (await anext(generator))["type"] == "meta"
        assert provider._inflight.locked()
        await generator.aclose()

    asyncio.run(run())
    assert not provider._inflight.locked()
    assert len(observed["requests"]) == 1
    assert observed["metrics"] == []
    assert observed["audits"][0].status_code == 502


def test_authenticated_f006_route_streams_without_body_identity(monkeypatch):
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    monkeypatch.setenv("F006_BOSS_MINI_ENABLED", "1")
    from llm.api import f006_boss_question as endpoint
    observed = []

    async def fake(question, thinking, *, factory_id):
        observed.append((question, thinking, factory_id))
        yield {"type": "delta", "content": "检查冷链。"}
        yield {"type": "done", "content": "检查冷链。"}

    monkeypatch.setattr(endpoint, "stream_question", fake)
    result = request(app(), headers(), {"question": "  如何检查冷链？  ", "enable_thinking": True})
    assert result.status_code == 200 and "检查冷链。" in result.text
    assert observed == [("如何检查冷链？", True, "F006")]


def test_production_parent_router_mounts_exact_authenticated_pilot(monkeypatch):
    from llm.api.endpoints import router as production_router
    from llm.api import f006_boss_question as endpoint

    api = FastAPI()
    api.include_router(production_router, prefix="/api/llm")
    api.add_middleware(JWTAuthMiddleware, jwt_secret="unit-test-jwt-only", enabled=False)
    routes = [route for route in api.routes if getattr(route, "path", None) == PATH]
    assert len(routes) == 1 and routes[0].methods == {"POST"}
    observed = []

    async def fake(question, thinking, *, factory_id):
        observed.append((question, thinking, factory_id))
        yield {"type": "done", "content": "检查冷链。"}

    monkeypatch.setattr(endpoint, "stream_question", fake)
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    monkeypatch.setenv("F006_BOSS_MINI_ENABLED", "1")
    assert request(api).status_code == 401
    assert request(api, headers(**{"X-Factory-Id": "F007"})).status_code == 403
    assert observed == []
    result = request(api, headers())
    assert result.status_code == 200 and "检查冷链。" in result.text
    assert observed == [("如何检查冷链？", False, "F006")]


def test_upstream_http_error_logs_status_and_body_prefix(monkeypatch, caplog):
    # 2026-11-19: 网关 400 invalid_request 之前只记 HTTPStatusError 类型, 看不出上游拒绝了什么。
    # 真流式响应(与生产一致): 错误体必须在流关闭前读出来。
    install_model(monkeypatch, [{"error": "invalid_request", "pad": "x" * 400}], status=400)
    with caplog.at_level("WARNING", logger=provider.logger.name):
        events = collect()
    assert events[-1]["code"] == "MINI_UNAVAILABLE"
    text = " ".join(r.getMessage() for r in caplog.records)
    assert "upstream_status=400" in text and "invalid_request" in text
    assert "x" * 201 not in text


def test_client_read_timeout_outlasts_gateway_wall_but_not_total_deadline(monkeypatch):
    # 2026-11-19: 网关回 200 头后要等提问处理完才出第一行 (Aurora 实测 18-24s, 长问题更久);
    # 读超时 28s 会在网关 50s 期限内先断。真实传给 httpx 的读超时必须在 (50, 55) 之间。
    observed = install_model(monkeypatch, [frame("先检查温度。", done=True, done_reason="stop")])
    assert collect()[-1]["type"] == "done"
    timeout = observed["client"][0]["timeout"]
    assert provider.GATEWAY_WALL_S < timeout.read < provider.TOTAL_TIMEOUT_S
    assert timeout.connect == 3 and timeout.pool == 1


def _authenticated_app(monkeypatch):
    monkeypatch.setenv("INTERNAL_API_SECRET", SECRET)
    monkeypatch.setenv("F006_BOSS_MINI_ENABLED", "1")
    return app()


def _sse_events(response):
    assert response.status_code == 200
    return [json.loads(line.removeprefix("data: ")) for line in response.text.splitlines()
            if line.startswith("data: ")]


def test_recall_answer_is_grounded_at_the_gateway_and_cites_the_retrieved_source(
    monkeypatch, gateway, knowledge_search,
):
    api = _authenticated_app(monkeypatch)
    title = "食品召回管理办法 - 三级召回制度"
    knowledge_search.docs = [kb.KnowledgeDocument({
        "id": 1, "title": title, "source": RECALL_SOURCE, "content": RECALL_EXCERPT + "余" * 1500,
        "similarity": 0.74,
    })]
    observed = install_model(monkeypatch, [frame(RECALL_EXCERPT + " [KB"), frame("1]", done=True)])
    response = request(api, headers(), {"question": RECALL_QUESTION})
    events = _sse_events(response)

    tool_response = request(api, headers(), {"query": RECALL_QUESTION, "top_k": 5, "similarity_threshold": 0.55},
                            path="/api/food-kb/query")
    assert tool_response.json()["data"][0]["source"] == RECALL_SOURCE
    assert knowledge_search.calls == [{
        "query": RECALL_QUESTION, "factory_id": "F006", "categories": None, "top_k": 5,
        "similarity_threshold": 0.55, "include_expired": False, "scoped": True,
    }] * 2

    raw = observed["requests"][0].content
    actual_prompt = gateway.validate_request(raw)["messages"]
    assert actual_prompt[1]["content"] == RECALL_QUESTION
    assert actual_prompt[0]["content"].startswith(gateway.SYSTEM)
    assert RECALL_EXCERPT in actual_prompt[0]["content"]
    assert RECALL_SOURCE in actual_prompt[0]["content"]
    assert len(json.loads(raw)["knowledge"]["excerpt"]) == provider.MAX_KB_CONTENT_CHARS
    assert [event["type"] for event in events] == ["meta", "delta", "done"]
    assert events[1]["content"] == events[2]["content"] == f"{RECALL_EXCERPT} （来源：{title}；{RECALL_SOURCE}）"


def test_no_knowledge_match_keeps_the_original_prompt_and_answer(monkeypatch, gateway, knowledge_search):
    api = _authenticated_app(monkeypatch)
    question = "怎样做一次简短的班前沟通？"
    observed = install_model(monkeypatch, [frame("先说明今日任务与安全重点。", done=True)])
    events = _sse_events(request(api, headers(), {"question": question}))

    assert len(knowledge_search.calls) == 1
    assert knowledge_search.calls[0]["query"] == question
    raw = observed["requests"][0].content
    assert "knowledge" not in json.loads(raw)
    assert gateway.validate_request(raw)["messages"] == [
        {"role": "system", "content": gateway.EFFECTIVE_SYSTEM}, {"role": "user", "content": question},
    ]
    assert events[-1]["content"] == "先说明今日任务与安全重点。"


def test_gateway_rejects_oversized_knowledge(monkeypatch, gateway):
    observed = install_model(monkeypatch, [frame("先检查温度。", done=True)])
    assert collect()[-1]["type"] == "done"
    payload = json.loads(observed["requests"][0].content)
    payload["knowledge"] = {"title": "标题", "source": "", "effective_date": "",
                            "excerpt": "字" * (provider.MAX_KB_CONTENT_CHARS + 1)}
    with pytest.raises(ValueError, match="request_knowledge"):
        gateway.validate_request(json.dumps(payload).encode())


def test_knowledge_failure_is_logged_and_does_not_send_an_unverified_answer(
    monkeypatch, caplog, knowledge_search,
):
    api = _authenticated_app(monkeypatch)
    knowledge_search.error = kb.FoodKnowledgeUnavailable("private database information")
    observed = install_model(monkeypatch, [frame("不应返回此回答。", done=True)])
    events = _sse_events(request(api, headers(), {"question": RECALL_QUESTION}))

    assert events == [{"type": "error", "code": "MINI_KB_UNAVAILABLE",
                       "message": "食品知识库暂时无法查询，本次未能核实出处，请稍后重试。"}]
    assert observed["requests"] == []
    assert "knowledge_lookup_failed correlation=" in caplog.text
    assert "private database information" not in caplog.text
    assert len(knowledge_search.calls) == 1
    assert not provider._inflight.locked()


def test_unverified_factory_header_cannot_scope_the_ordinary_knowledge_query(monkeypatch, knowledge_search):
    api = _authenticated_app(monkeypatch)
    response = request(api, {"X-Factory-Id": "F006"}, {"query": RECALL_QUESTION},
                       path="/api/food-kb/query")
    assert response.json()["success"] is True
    assert knowledge_search.calls[0]["factory_id"] is None
