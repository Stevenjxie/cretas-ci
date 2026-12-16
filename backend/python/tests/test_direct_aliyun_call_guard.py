"""不经路由器的直连也只许用白名单内阿里云账号的免费额度模型。

看图的两条直连(video_analyzer / vl_client)发送前都过 llm_router.require_direct_call_allowed; 启动不发预热请求。
全部走 MockTransport, 数真正发出去的请求。
"""
import datetime
import importlib.util
import json
import sys
from io import BytesIO
from pathlib import Path

import httpx
import pytest
from fastapi import BackgroundTasks, UploadFile

from common import llm_client, llm_router, vl_client
from efficiency_recognition.services import video_analyzer

A, B, C = "key-of-a", "key-of-b", "key-of-c"
BASE = "https://dashscope.aliyuncs.com/compatible-mode/v1"
RETIRED = ["qwen3-vl-plus-2025-12-19", "qwen3.8-flash", "QWEN3.8-Flash", "qwen3.7-max-2026-06-08", "qwen3.5-flash"]


@pytest.fixture(autouse=True)
def _accounts(monkeypatch):
    monkeypatch.setenv("LLM_ALIYUN_ENABLED", "1")
    monkeypatch.setenv("LLM_ALIYUN_A_API_KEY", A)
    monkeypatch.setenv("LLM_API_KEY", A)
    monkeypatch.setenv("LLM_ALIYUN_B_API_KEY", B)
    monkeypatch.setenv("LLM_ALIYUN_C_API_KEY", C)
    for account in ("A", "B", "C"):
        monkeypatch.setenv(f"LLM_ALIYUN_{account}_BASE_URL", BASE)
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 11, 25))


@pytest.fixture
def wire():
    sent = []

    def handle(request):
        sent.append(json.loads(request.content))
        return httpx.Response(200, json={"choices": [{"message": {"content": "{}"}}]})

    return sent, httpx.Client(transport=httpx.MockTransport(handle))


@pytest.mark.parametrize("key,model,reason", [
    (B, "kimi-k3.1-pro", None),
    (A, "kimi-k3.1-pro", "not_allowlisted"),
    (C, "kimi-k3.1-pro", "not_allowlisted"),
    ("unknown-test-key", "qwen4-max", "unknown_api_key"),
    (A, "deepseek-v4.1-flash-1017", "not_allowlisted"),
    (B, "qwen4-max", None),
    (B, "qwen-plus", "not_allowlisted"),
    (B, "decision-model", "not_allowlisted"),
    ("", "qwen4-max", "empty_api_key"),
    (None, "qwen4-max", "empty_api_key"),
    (A, None, "not_allowlisted"),
    (A, "QWEN4-MAX", "not_allowlisted"),
] + [(A, m, "not_allowlisted") for m in RETIRED])
def test_direct_call_verdict(key, model, reason):
    assert llm_router.direct_call_refusal(key, model, BASE) == reason


def test_an_allowed_model_is_refused_from_its_expiry_day_on(monkeypatch):
    expiry = llm_router._SAFE_MODELS[("aliyun_b_vl", "deepseek-v4.1-flash")]
    monkeypatch.setattr(llm_router, "_registry_stale", lambda *a, **k: False)
    monkeypatch.setattr(llm_router, "_today", lambda: expiry - datetime.timedelta(days=1))
    assert llm_router.direct_call_refusal(B, "deepseek-v4.1-flash", BASE) is None
    monkeypatch.setattr(llm_router, "_today", lambda: expiry)
    assert llm_router.direct_call_refusal(B, "deepseek-v4.1-flash", BASE) == "expired"


def test_a_key_shared_with_b_is_still_refused(monkeypatch):
    """LLM_API_KEY 被填成 B 的 key: 按实际账号判, 不因为变量名是主 key 就放行。"""
    monkeypatch.setenv("LLM_API_KEY", B)
    monkeypatch.setenv("LLM_ALIYUN_A_API_KEY", B)
    monkeypatch.setenv("LLM_ALIYUN_C_API_KEY", B)
    assert llm_router.direct_call_refusal(B, "qwen4-max", BASE) == "ambiguous_api_key"


def test_direct_endpoint_must_match_the_key_account(monkeypatch):
    b_url = "https://dashscope-intl.aliyuncs.com/compatible-mode/v1"
    monkeypatch.setenv("LLM_ALIYUN_B_BASE_URL", b_url)
    assert llm_router.direct_call_refusal(B, "kimi-k3.1-pro", b_url + "/") is None
    assert llm_router.direct_call_refusal(B, "qwen4-max", BASE) == "base_url_mismatch"
    assert llm_router.direct_call_refusal(A, "qwen4-max", BASE + "?redirect=x") == "base_url_mismatch"


def test_legacy_alias_cannot_establish_account_identity(monkeypatch, caplog):
    unknown = "unknown-test-key"
    monkeypatch.setenv("LLM_API_KEY", unknown)
    with pytest.raises(llm_router.DirectCallRefused, match="unknown_api_key"):
        llm_router.require_direct_call_allowed(unknown, "qwen4-max", BASE)
    assert "Aliyun direct call refused: unknown_api_key" in caplog.text
    assert unknown not in caplog.text


def _analyzer(client, key=B, model=None):
    analyzer = video_analyzer.VideoEfficiencyAnalyzer(api_key=key, model=model)
    analyzer.client = client
    return analyzer


def _vl(client, key=B, model=None):
    vl = vl_client.QwenVLClient(api_key=key, default_model=model)
    vl.client = client
    return vl


CALLS = {
    "frame": lambda c, **k: _analyzer(c, **k).analyze_frame("aW1n", 0, {}),
    "ocr": lambda c, **k: _analyzer(c, **k).analyze_ocr("aW1n"),
    "counting": lambda c, **k: _analyzer(c, **k).analyze_counting("aW1n"),
    "vl": lambda c, **k: _vl(c, **k).analyze("aW1n", "看图"),
    "vl_task_type": lambda c, key=B, model=None: _vl(c, key=key).analyze("aW1n", "看图", task_type="ocr", model=model),
    "vl_context": lambda c, key=B, model=None: _vl(c, key=key).analyze_with_context("aW1n", "aW1n", "对比", model=model),
}


@pytest.mark.parametrize("name", CALLS)
@pytest.mark.parametrize("key,model", [(A, m) for m in RETIRED] + [
    (B, "qwen3.8-max-0902"), ("unknown", "qwen4-max"),
])
def test_vision_calls_send_nothing_and_raise_when_not_allowed(wire, name, key, model):
    sent, client = wire
    with pytest.raises(llm_router.DirectCallRefused):
        CALLS[name](client, key=key, model=model)
    assert sent == []


@pytest.mark.parametrize("name", CALLS)
def test_vision_defaults_are_sent_with_the_allowed_model(wire, monkeypatch, name):
    """阳性对照: 同一套仪器下, 缺省型号确实发送了在册的 Kimi。"""
    for var in ("LLM_VL_MODEL", "VL_MODEL_REALTIME", "VL_MODEL_HIGH_PRECISION", "VL_MODEL_DEEP_REASONING"):
        monkeypatch.delenv(var, raising=False)
    sent, client = wire
    CALLS[name](client)
    assert [p["model"] for p in sent] == ["kimi-k3.1-pro"]


@pytest.mark.parametrize("kind,method,args", [
    (_analyzer, "analyze_ocr", ("aW1n",)),
    (_vl, "analyze", ("aW1n", "看图")),
])
def test_vision_clients_send_nothing_to_a_mismatched_base_url(wire, kind, method, args):
    sent, client = wire
    analyzer = kind(client)
    analyzer.base_url = "https://unconfigured.example.invalid/v1"
    with pytest.raises(llm_router.DirectCallRefused, match="base_url_mismatch"):
        getattr(analyzer, method)(*args)
    assert sent == []


@pytest.mark.parametrize("call", ["ocr", "vl"])
def test_vision_clients_share_the_model_override(wire, monkeypatch, call):
    monkeypatch.setenv("LLM_VL_MODEL", "kimi-k3.1-pro")
    sent, client = wire
    CALLS[call](client)
    assert [payload["model"] for payload in sent] == ["kimi-k3.1-pro"]


@pytest.mark.asyncio
async def test_the_frame_api_reports_the_refusal_instead_of_zero_workers(wire, monkeypatch):
    """产品入口: 接口如实回失败与原因, 不回一份「0 人」的假结果。"""
    from efficiency_recognition.api import routes

    sent, client = wire
    monkeypatch.setattr(routes, "get_analyzer", lambda: _analyzer(client, model="qwen3-vl-plus-2025-12-19"))
    response = await routes.analyze_frame(routes.FrameAnalysisRequest(image_base64="aW1n"))
    assert response.success is False and "not_allowlisted" in response.error
    assert sent == []


@pytest.mark.asyncio
@pytest.mark.parametrize("key,status,requests", [("unknown", "failed", 0), (B, "completed", 1)])
async def test_uploaded_video_task_reaches_a_terminal_state(wire, monkeypatch, key, status, requests):
    from efficiency_recognition.api import routes

    sent, client = wire
    analyzer = _analyzer(client, key=key)
    monkeypatch.setattr(analyzer, "extract_frames", lambda *_: ["aW1n"])
    monkeypatch.setattr(routes, "get_analyzer", lambda: analyzer)
    monkeypatch.setattr(routes, "_analysis_cache", {})
    background = BackgroundTasks()
    submitted = await routes.analyze_video_upload(
        background, UploadFile(BytesIO(b"video"), filename="video.mp4"),
        interval_seconds=5, max_frames=1,
    )
    task_id = submitted["task_id"]
    assert (await routes.get_task_result(task_id))["status"] == "pending"
    await background()
    result = await routes.get_task_result(task_id)
    assert result["status"] == status
    assert result["success"] is (status == "completed")
    assert not Path(result["result"]["video_path"]).parent.exists()
    if status == "failed":
        assert "unknown_api_key" in result["result"]["error"]
    assert len(sent) == requests


@pytest.mark.asyncio
@pytest.mark.parametrize("key,refuse_ocr,status,requests", [
    ("unknown", False, "failed", 0),
    (B, False, "completed", 3),
    (B, True, "completed", 2),
])
async def test_recording_task_reports_when_every_analysis_is_refused(
    wire, monkeypatch, key, refuse_ocr, status, requests,
):
    from efficiency_recognition.api import recording_routes as routes

    sent, client = wire
    analyzer = _analyzer(client, key=key)
    if refuse_ocr:
        def reject_ocr(_):
            raise llm_router.DirectCallRefused("not_allowlisted")

        monkeypatch.setattr(analyzer, "analyze_ocr", reject_ocr)
    monkeypatch.setattr(video_analyzer, "VideoEfficiencyAnalyzer", lambda: analyzer)
    monkeypatch.setattr(routes, "_analysis_tasks", {})

    async def capture(*_):
        return "aW1n"

    monkeypatch.setattr(routes, "_capture_frame_from_playback", capture)
    background = BackgroundTasks()
    submitted = await routes.analyze_recording(routes.RecordingAnalysisRequest(
        playback_url="rtsp://camera.test/recording", max_frames=1, auto_submit=False,
        analysis_types=["efficiency", "ocr", "counting"],
    ), background)
    await background()
    task = (await routes.get_analysis_task(submitted["task_id"]))["task"]
    assert task["status"] == status
    assert task["completed_at"]
    if status == "failed":
        assert "unknown_api_key" in task["error_message"]
        assert task["failed_frames"] == 1 and task["analyzed_frames"] == 0
        assert task["summary"] is None
    assert len(sent) == requests


def test_vl_client_sends_nothing_when_the_verdict_cannot_be_loaded(wire, monkeypatch):
    sent, client = wire
    monkeypatch.setitem(sys.modules, "common.llm_router", None)  # import 必失败
    spec = importlib.util.spec_from_file_location("vl_client_without_guard", Path(vl_client.__file__))
    module = importlib.util.module_from_spec(spec)
    monkeypatch.setitem(sys.modules, spec.name, module)
    spec.loader.exec_module(module)
    vl = module.QwenVLClient(api_key=B)
    vl.client = client
    with pytest.raises(RuntimeError, match="判定加载失败"):
        vl.analyze("aW1n", "看图")
    with pytest.raises(RuntimeError, match="判定加载失败"):
        vl.analyze_with_context("aW1n", "aW1n", "对比")
    assert sent == []


@pytest.mark.asyncio
async def test_startup_builds_the_pool_and_sends_no_chat_request(monkeypatch):
    sent = []

    def handle(request):
        sent.append(str(request.url))
        return httpx.Response(200, json={})

    real = httpx.AsyncClient
    monkeypatch.setattr(llm_client.httpx, "AsyncClient",
                        lambda **kw: real(**{**kw, "transport": httpx.MockTransport(handle)}))
    monkeypatch.setattr(llm_client, "_client", None)

    await llm_client.init_llm_client("https://llm.test/v1", A)
    assert llm_client._client is not None
    assert [u for u in sent if u.endswith("/chat/completions")] == []
    # 阳性对照: 同一个客户端真发一次, 数得到。
    await llm_client._client.post("https://llm.test/v1/chat/completions", json={})
    assert len(sent) == 1
    await llm_client._client.aclose()


def test_synonym_script_default_model_is_allowed(monkeypatch):
    pytest.importorskip("openai")
    from scripts import generate_synonyms

    assert llm_router.direct_call_refusal(A, generate_synonyms.MODEL, BASE) == "not_allowlisted"
    assert llm_router.direct_call_refusal(B, generate_synonyms.MODEL, BASE) is None
    monkeypatch.setattr(generate_synonyms, "MODEL", "qwen3.7-max-2026-06-08")

    class _Client:  # 没有 .chat: 真走到发送会先炸 AttributeError
        api_key = A
        base_url = BASE

    with pytest.raises(llm_router.DirectCallRefused):
        generate_synonyms.generate_synonyms(_Client(), "X", ["a"])
