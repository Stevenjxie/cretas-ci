"""AI-NAME-EXIT-GATE-1130: Python 侧 AI 文字出口 (ModelNameExitGateMiddleware) 不得把模型 / 提供商名发给前端。

入口测试跑在挂了真实中间件的 ASGI 应用上, 读的是客户端收到的响应体 (JSON 与 SSE), 不是工具函数返回值;
另钉住: main.py 真的挂了这个中间件 (在 GZip 里层), 名单与 Java 资源文件逐字一致。
"""
from __future__ import annotations

import ast
import json
from pathlib import Path

from fastapi import FastAPI
from fastapi.responses import JSONResponse, StreamingResponse
from fastapi.testclient import TestClient

from common import model_name_exit_gate as gate
from common.model_name_exit_gate import ModelNameExitGateMiddleware

PY_ROOT = Path(__file__).resolve().parents[1]
JAVA_TERMS = PY_ROOT.parent / "java" / "cretas-api" / "src" / "main" / "resources" / "ai" / "model-name-exit-gate.json"

# 任务卡给的最小名单 (独立于 json, 删词不会让测试跟着变绿)
FORBIDDEN = ["kimi", "moonshot", "月之暗面", "qwen", "通义", "千问", "deepseek", "深度求索", "openai", "gpt",
             "chatgpt", "luna", "claude", "anthropic", "decision-model", "文心", "豆包", "glm", "智谱"]
UPSTREAM = "我是 Kimi（kimi-k3.1-pro），由月之暗面（Moonshot AI）提供。"
BUSINESS = "当前库存 1,200 公斤，批次 B-1130 已入库"


def leaks(text: str) -> list:
    low = text.lower()
    return [w for w in FORBIDDEN if w in low]


def _sse(event: str, payload) -> str:
    # 与 smartbi/api/chart_insight.py::_insight_event、synthesis._sse 同一格式
    return f"event: {event}\ndata: {json.dumps(payload, ensure_ascii=False)}\n\n"


def _app() -> FastAPI:
    app = FastAPI()
    app.add_middleware(ModelNameExitGateMiddleware)

    @app.post("/api/smartbi/chart-insight")
    async def insight(body: dict):
        return JSONResponse({"success": True, "data": {"finding": body["text"], "source": "llm"}})

    @app.post("/api/smartbi/stream")
    async def stream(body: dict):
        async def gen():
            for piece in body["chunks"]:
                yield _sse("chunk", {"text": piece})
            yield _sse("done", {"answer": "".join(body["chunks"])})
        return StreamingResponse(gen(), media_type="text/event-stream")

    @app.post("/api/smartbi/admin/llm-usage")
    async def admin(body: dict):
        return JSONResponse({"success": True, "data": {"model": body["text"]}})

    return app


def _stream_text(resp_text: str):
    chunks, done = [], None
    for frame in resp_text.split("\n\n"):
        if not frame.strip():
            continue
        name = frame.split("\n")[0].removeprefix("event: ")
        data = json.loads(frame.split("\n", 1)[1].removeprefix("data: "))
        if name == "chunk":
            chunks.append(data["text"])
        elif name == "done":
            done = data["answer"]
    return "".join(chunks), done


def test_bd003_json_answer_reaches_the_client_without_model_or_provider_names():
    before = gate.rewrite_count()
    resp = TestClient(_app()).post("/api/smartbi/chart-insight", json={"text": UPSTREAM})
    assert resp.status_code == 200
    finding = resp.json()["data"]["finding"]
    assert leaks(resp.text) == [], resp.text
    assert finding == "我是 白垩纪 AI（白垩纪 AI），由白垩纪（白垩纪 AI）提供。"
    assert int(resp.headers["content-length"]) == len(resp.content)
    assert gate.rewrite_count() - before >= 3


def test_bd003_sse_name_split_between_ki_and_mi_is_rewritten():
    resp = TestClient(_app()).post("/api/smartbi/stream", json={"chunks": ["我是 Ki", "mi，由月之", "暗面提供。"]})
    assert resp.status_code == 200
    streamed, done = _stream_text(resp.text)
    assert streamed == "我是 白垩纪 AI，由白垩纪提供。"
    assert leaks(resp.text) == [], resp.text
    assert leaks(done) == []


def test_business_answer_is_byte_identical_json_and_sse():
    client = TestClient(_app())
    direct = JSONResponse({"success": True, "data": {"finding": BUSINESS, "source": "llm"}}).body
    resp = client.post("/api/smartbi/chart-insight", json={"text": BUSINESS})
    assert resp.content == direct
    assert resp.json()["data"]["finding"] == BUSINESS

    chunks = ["当前库存 1,2", "00 公斤，批次 B-11", "30 已入库"]
    resp = client.post("/api/smartbi/stream", json={"chunks": chunks})
    expected = "".join(_sse("chunk", {"text": c}) for c in chunks) + _sse("done", {"answer": BUSINESS})
    assert resp.text == expected


def test_admin_usage_route_is_not_rewritten():
    resp = TestClient(_app()).post("/api/smartbi/admin/llm-usage", json={"text": "qwen-plus"})
    assert resp.json()["data"]["model"] == "qwen-plus"


def test_gate_rules_word_boundaries_and_food_word():
    assert gate.rewrite("deepseekEnabled=true, chatgpts, Q1 库存") == "deepseekEnabled=true, chatgpts, Q1 库存"
    assert gate.rewrite("基于 qwen3.8-flash 和 GPT-4o 回答") == "基于 白垩纪 AI 和 白垩纪 AI 回答"
    assert gate.rewrite("今天生产红豆包 500 个，豆包库存充足") == "今天生产红豆包 500 个，豆包库存充足"
    assert gate.rewrite("我是豆包，字节跳动的豆包大模型") == "我是白垩纪 AI，字节跳动的白垩纪 AI大模型"


def test_term_list_is_byte_identical_to_the_java_resource():
    assert JAVA_TERMS.is_file(), f"Java term list missing: {JAVA_TERMS}"
    assert (PY_ROOT / "common" / "model_name_exit_gate.json").read_bytes() == JAVA_TERMS.read_bytes()


def test_main_app_mounts_the_gate_inside_gzip():
    tree = ast.parse((PY_ROOT / "main.py").read_text(encoding="utf-8"))
    order = [node.args[0].id for node in ast.walk(tree)
             if isinstance(node, ast.Call) and getattr(node.func, "attr", "") == "add_middleware"
             and node.args and isinstance(node.args[0], ast.Name)]
    assert "ModelNameExitGateMiddleware" in order, order
    # Starlette: 先 add 的在里层; 闸必须在 GZip 里层才看得到未压缩正文
    assert order.index("ModelNameExitGateMiddleware") < order.index("GZipMiddleware"), order
