"""Decision contracts frozen against bfb777588c. No real HTTP or credentials."""
import ast
import asyncio
from collections import Counter
import datetime
import sys
import importlib.util
import json
from pathlib import Path

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from common import llm_router as r
from common.llm_client import _RedactingLLMClient
from common.llm_router import SLOT


@pytest.fixture(autouse=True)
def defaults(monkeypatch):
    for key in ("LLM_ALIYUN_ENABLED", "LLM_ALIYUN_DECISION_ENABLED", "LLM_PAID_GENERATIVE",
                "LLM_ACTION_POOL_B_QWEN4", "LLM_EGRESS_PROXY", "LLM_OPENAI_API_KEY"):
        monkeypatch.delenv(key, raising=False)


def test_decision_main_golden(monkeypatch):
    from ai.matcher.fallback_combo import FallbackThresholds

    snapshot = (Path(__file__).parent / "golden/llm_router_chains.txt").read_text(encoding="utf8")
    expected = [tuple(line.split()[-1].split("/")) for line in
                snapshot.split("== decision (len=9)\n")[1].splitlines()]
    assert r.ALIYUN_DECISION_PAIRS == (("aliyun_b_vl", "decision-model"),
                                      ("aliyun_c_vl", "decision-model"))
    assert r._build_chain(SLOT.DECISION) == expected
    assert r._action_logprob_chain() == [(a, "qwen4-35b-a3b") for a in ("aliyun_a_vl", "aliyun_c_vl")]
    monkeypatch.setenv("LLM_ACTION_POOL_B_QWEN4", "1")
    assert r._action_logprob_chain() == [(a, "qwen4-35b-a3b") for a in
                                         ("aliyun_a_vl", "aliyun_c_vl", "aliyun_b_vl")]
    t = FallbackThresholds()
    assert (t.clarify, t.read, t.margin, t.f2p_min_lead, t.write, t.decisive_write,
            t.decisive_write_margin, t.unavailable_action_read) == (.2, .05, .3, .25, .4, .9, .3, .5)
    for value in ("false", " 0", "1", ""):
        monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", value)
        assert r.SLOT_MODELS[SLOT.DECISION] == expected
    monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", "0")
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    assert r.SLOT_MODELS[SLOT.DECISION] == [r._LOCAL_PAIR]
    assert not r._action_logprob_chain()
    assert r._refuse_reason(*r.ALIYUN_B_DECISION_PAIR, workspace=True) == "provider_disabled"
    assert r.SLOT_MODELS[SLOT.CHAT][0][0].startswith("aliyun")


@pytest.mark.parametrize("model", ["", "configured-27b"])
def test_base_slots(model, monkeypatch):
    monkeypatch.setenv("LLM_LOCAL_27B_MODEL", model)
    spec = importlib.util.spec_from_file_location("switch_test_router", r.__file__)
    router = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(router)
    for slot in router.SLOT:
        if slot.value == "decision":
            chain = router._build_chain(slot)
            assert chain[-1] == router._LOCAL_PAIR
            assert all(a.startswith("aliyun") for a, _ in chain[:-1])
            continue
        expected = [] if slot.value in ("vl", "warehouse_vl") else [("local_canada", "qwen3:8b")]
        if slot.value in ("chat", "insights"):
            expected = []
        if model and slot.value in ("chat", "insights", "review"):  # extraction: 8B only since B803
            expected.insert(0, ("local_canada", model))
        assert router._build_chain(slot) == expected, slot


@pytest.mark.asyncio
async def test_no_generation_exemption(monkeypatch, egress_as_factory_request):
    from common import llm_egress_audit, llm_metrics

    hits = []
    audit = []
    monkeypatch.setattr(llm_metrics, "_enabled", True)
    monkeypatch.setattr(llm_metrics, "_enqueue", lambda _: None)
    monkeypatch.setattr(llm_egress_audit, "record_egress", audit.append)

    def respond(req):
        body = json.loads(req.content)
        hits.append((req.url.host, body["model"]))
        if "questions" in body:
            return httpx.Response(200, json={"answers": {"intent": {"probabilities": {"A": 1, "B": 0}}}})
        return httpx.Response(200, json={"choices": [{"message": {"content": "ok"}}]})

    monkeypatch.setenv("LLM_ALIYUN_DECISION_URL", "https://ws-b.maas.aliyuncs.com/v1/systemone")
    monkeypatch.setattr(r, "_provider_config", lambda a: ("https://dashscope.aliyuncs.com/v1", "offline"))
    monkeypatch.setattr(r, "_quota_should_skip", lambda _: False)
    payload = {"messages": [{"role": "user", "content": "test"}]}
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond),
                                 event_hooks={"response": [llm_metrics.metrics_response_hook]}) as raw:
        client = _RedactingLLMClient(raw)
        monkeypatch.setattr(r, "get_llm_http_client", lambda: client)
        decision = r._build_chain(SLOT.DECISION)
        assert decision[-1] == r._LOCAL_PAIR
        for pair in (*r.ALIYUN_DECISION_PAIRS, *decision[:-1]):
            assert r._slot_refuse_reason(SLOT.CHAT, *pair) == "provider_disabled"
            with pytest.raises(r.LLMChainExhausted, match="provider_disabled"):
                await r.call_chain(SLOT.CHAT, payload, chain=[pair[0]])
        assert hits == []
        await r.call_chain(SLOT.DECISION, payload)
        await r.call_aliyun_decision_choice("test", [("A", "A"), ("B", "B")], name="intent", timeout=2)
        with pytest.raises(r.AliyunDisabledError):
            await client.post("https://ws-b.maas.aliyuncs.com/v1/systemone", json={})
        assert hits == [("dashscope.aliyuncs.com", "qwen4-max"),
                        ("ws-b.maas.aliyuncs.com", "decision-model")]
        monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
        await client.post("https://dashscope.aliyuncs.com/v1/chat/completions",
                          json={**payload, "model": "qwen4-max"})
        assert [(record.model, record.slot) for record in audit] == [
            ("qwen4-max", "decision"), ("decision-model", "decision"), ("qwen4-max", None)]


def _slot_routes():
    from llm.api.endpoints import router

    for route in router.routes:
        params = route.dependant
        for field in params.body_params + params.query_params:
            if field.alias == "slot" or "slot" in getattr(field.type_, "model_fields", {}):
                for method in route.methods:
                    yield pytest.param(method, route.path, field in params.query_params,
                                       id=f"{method} {route.path}")
                break


@pytest.mark.parametrize("method,path,query", list(_slot_routes()))
def test_generic_clients_cannot_claim_decision(method, path, query, monkeypatch):
    from llm.api import endpoints

    async def forbidden(*args, **kwargs):
        raise AssertionError("generic request reached router")

    monkeypatch.setattr(endpoints, "call_chain", forbidden)
    monkeypatch.setattr(endpoints, "call_chain_stream", forbidden)
    app = FastAPI()
    app.include_router(endpoints.router, prefix="/api/llm")
    url = "/api/llm" + path
    content = app.openapi()["paths"][url][method.lower()].get("requestBody", {}).get("content", {})
    slot = {"slot": "decision"}
    kwargs = {}
    if query:
        kwargs["params"] = slot
    elif "multipart/form-data" in content:
        kwargs.update(data={**slot, "prompt": "test"}, files={"image": ("test.png", b"image", "image/png")})
    else:
        kwargs["json"] = {**slot, "messages": [{"role": "user", "content": "write a poem"}]}
    with TestClient(app) as client:
        response = client.request(method, url, **kwargs)
    assert response.status_code == 400, response.text
    assert response.json()["detail"] == "决策模型仅供意图识别使用"


def test_decision_source_allowlist():
    # Only these modules can reference the privileged slot, workspace or wire grant.
    root = Path(__file__).resolve().parents[1]
    matcher = {"ai/matcher/decision.py", "ai/matcher/fallback_combo.py"}
    probes = {"scripts/probe_llm_registry.py", "smartbi/scripts/minimal_safe_set_liveness.py"}
    client = {"common/llm_client.py"}
    guard = {"llm/api/endpoints.py"}
    allowed = {
        "DECISION": probes | guard | {"ai/matcher/decision.py", "common/llm_probe.py"},
        "call_aliyun_decision_choice": matcher | {"smartbi/services/upload_auto_select.py"},
        "decision_cloud_enabled": matcher | probes | guard | client,
        "routed_send": client,
        "_decision_target": client,
        "_call_aliyun_decision_pair": set(),
        "_ACTION_LOGPROB_CONTEXT": {"ai/matcher/fallback_combo.py"},
        "_action_logprob_chain": set(),
        "_cloud_enabled": set(),
        "decision_pairs": probes | {"common/llm_probe.py"},
    }
    violations = []
    for path in root.rglob("*.py"):
        rel = path.relative_to(root)
        if any(part in {"tests", "venv", "venv-current", ".venv", "site-packages"} for part in rel.parts):
            continue
        module = rel.as_posix()
        if module == "common/llm_router.py":
            continue
        source = path.read_text(encoding="utf-8-sig")
        if not any(token in source for token in (*allowed, "decision", "workspace")):
            continue
        for node in ast.walk(ast.parse(source, filename=module)):
            if isinstance(node, ast.Attribute):
                name = node.attr
            elif isinstance(node, ast.Name):
                name = node.id
            elif isinstance(node, ast.alias):
                name = node.name
            elif isinstance(node, ast.Call):
                func = getattr(node.func, "attr", getattr(node.func, "id", ""))
                if func == "SLOT" and node.args and getattr(node.args[0], "value", None) == "decision":
                    name = "DECISION"
                elif func == "_refuse_reason" and any(
                    kw.arg == "workspace" or (kw.arg == "fallback_slot" and
                                               getattr(kw.value, "value", None) == "decision")
                    for kw in node.keywords
                ):
                    name = "_cloud_enabled"
                else:
                    continue
            else:
                continue
            if name in allowed and module not in allowed[name]:
                violations.append(f"{module}:{node.lineno} {name}")
    assert not violations, violations


def test_decision_probe_budget(monkeypatch, tmp_path):
    from common.llm_probe import decision_pairs
    from scripts import probe_llm_registry as registry
    from smartbi.scripts import minimal_safe_set_liveness as live

    monkeypatch.setattr(r, "_today", lambda: datetime.date(2026, 12, 12))
    monkeypatch.setattr(r, "_REGISTRY_AUDIT_DATE", datetime.date.today())
    monkeypatch.setattr(r, "_provider_config", lambda a: (f"https://{a}.test", "offline"))
    expected = {
        ("aliyun_a_vl", "kimi-k3.1-pro"): 7,
        ("aliyun_c_vl", "kimi-k3.1-pro"): 7,
        ("aliyun_b_vl", "kimi-k3.1-pro"): 8,
        ("aliyun_b_vl", "qwen4-max"): 8,
        ("aliyun_b_vl", "deepseek-v4.1-flash-1017"): 8,
    }
    calls = Counter()

    def respond(request):
        calls[request.url.host.split(".")[0], json.loads(request.content)["model"]] += 1
        return httpx.Response(200, json={"choices": [{"message": {"content": "ok"}}]})

    transport = httpx.MockTransport(respond)
    sync, async_client = httpx.Client, httpx.AsyncClient
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kw: async_client(transport=transport, **kw))
    monkeypatch.setattr(httpx, "Client", lambda **kw: sync(transport=transport, **kw))
    assert registry.main(decision_only=True) == 0
    assert calls == expected

    calls.clear()
    wrapper = Path(__file__).resolve().parents[3] / "scripts/deploy/llm-router-billing-canary.sh"
    script = wrapper.read_text(encoding="utf8").split("out=$(python - <<'PY'\n")[1].split("\nPY\n")[0]
    monkeypatch.setattr(sys, "excepthook", sys.excepthook)
    with pytest.raises(SystemExit) as result:
        exec(compile(script, str(wrapper), "exec"), {})
    assert result.value.code == 0
    assert calls == {pair: 1 for pair in expected}

    calls.clear()

    async def send(slot, payload, *, chain, timeout):
        assert slot is SLOT.DECISION
        pair, = r.SLOT_MODELS[slot]
        assert chain == [pair[0]]
        calls[pair] += 1
        return {"choices": [{"message": {"content": "{}"}}]}

    monkeypatch.setattr(r, "call_chain", send)
    monkeypatch.setattr(sys, "argv", ["liveness", "--decision-only"])
    monkeypatch.setenv("PROBE_OUT", str(tmp_path / "result.json"))
    assert asyncio.run(live.main()) == 0
    assert calls == {pair: 6 for pair in expected}
    monkeypatch.setenv("LLM_ALIYUN_DECISION_ENABLED", "0")
    assert decision_pairs(r._SAFE_MODELS) == []
