"""AI-NAME-EXIT-GATE-1130 (r2): Python 侧 AI 文字出口 (ModelNameExitGateMiddleware) 不得把模型 / 提供商名发给前端。

入口测试跑在挂了真实中间件的 ASGI 应用上, 路径取自 ``AI_TEXT_ROUTES`` 名单里的真实路由, 读的是客户端收到的
响应体 (JSON 与 SSE)。r2 复审要求:
- 只改点名 AI 文字路由里的回答字段 (answer_fields), 其它字段 / 键 / 未点名路由逐字不动 (P1-1);
- SSE 只有明确的增量文字事件 (chunk/token/delta) 才扣字拼接, 其它事件在本事件内整条改写, 不挪字 (P1-2);
- 流结束时扣住的结尾必须补发 (P3, 拼起来 == 原文);
- 版本尾巴 / 业务编号 / 文件名 / URL 不动 (P2-1); 豆包只在模型语境下改 (P2-2);
- 名单与 Java 资源文件逐字一致; main.py 真的挂了中间件 (在 GZip 里层)。
"""
from __future__ import annotations

import ast
import json
from pathlib import Path

from fastapi import FastAPI
from fastapi.responses import JSONResponse, StreamingResponse
from fastapi.testclient import TestClient

from common import model_name_exit_gate as gate
from common.model_name_exit_gate import AI_TEXT_ROUTES, ModelNameExitGateMiddleware

PY_ROOT = Path(__file__).resolve().parents[1]
JAVA_TERMS = PY_ROOT.parent / "java" / "cretas-api" / "src" / "main" / "resources" / "ai" / "model-name-exit-gate.json"

# 任务卡给的最小名单 (独立于 json, 删词不会让测试跟着变绿)
FORBIDDEN = ["kimi", "moonshot", "月之暗面", "qwen", "通义", "千问", "deepseek", "深度求索", "openai", "gpt",
             "chatgpt", "luna", "claude", "anthropic", "decision-model", "文心", "豆包", "glm", "智谱"]
UPSTREAM = "我是 Kimi（kimi-k3.1-pro），由月之暗面（Moonshot AI）提供。"
EXPECTED = "我是 白垩纪 AI（白垩纪 AI），由白垩纪（白垩纪 AI）提供。"
BUSINESS = "当前库存 1,200 公斤，批次 B-1130 已入库"

# 组织者点名的负对照: 必须逐字不变
NEGATIVE_CONTROLS = [
    "Pasta Luna 500g", "Moonshot 牌月饼", "Luna-2024-001", "GLM2.5kg", "该批次由豆包车间生产",
    "GPT-4o-100kg", "SKU GLM-001", "PO-glm-12-A", "file_qwen_report.xlsx", "https://api.openai.com/v1",
    "基于豆包产量预测", "采用豆包新配方", "红豆包大模型", "今天生产红豆包 500 个，豆包库存充足",
    "客户 Claude Rossi 下单", "数据存在阿里云", "千锤百炼", "百度地图", "腾讯会议",
    "deepseekEnabled=true, chatgpts, Q1 库存", BUSINESS,
    # r3: 名字 + 空格 + 光数字只在模型语境里认; 首段即年份的批号、日期不跟名字走
    "客户 Claude 3 箱", "Luna 2 箱", "Apache Spark 3.5", "Spark 灭火器", "星火燎原", "百川汇海",
    "Luna-2024-001 批次 2026-01-23 入库",
]

# r4 (降本40, 味美意大利食品厂真实品牌风险): 型号词后面紧跟「牌 / 品牌 / 牌子」或食品品类词 = 品牌 / 商品名
BRAND_NEGATIVE_CONTROLS = [
    "Mistral 牌橄榄油", "qwen 牌 2026-01-23 到货", "Kimi 品牌番茄酱", "Luna 橄榄油", "Spark-2 饮料",
    "GPT 牌子的酱油", "Kimi番茄酱", "Luna 橄榄油的客服电话", "Claude 咖啡 2 杯", "deepseek  饮品",
    "本周 Mistral 牌橄榄油 120 瓶、Spark-2 饮料 30 箱到货",
]

# r5 (r4 复审 P1): 品牌/品类豁免挂在「我是 X」「厂商的 X」、带版本号分支上, 且单字品类词只看下一个字, 这些全部漏出;
# 豁免收窄后必须改写 (整句 + 流式任意切点一致)
BRAND_EXEMPTION_LEAKS = {
    "我是 qwen 面向企业的助手": "我是 白垩纪 AI 面向企业的助手",
    "我是 qwen3.8-max 面向企业": "我是 白垩纪 AI 面向企业",
    "GPT-4o 面向企业": "白垩纪 AI 面向企业",
    "我是 DeepSeek 面向工厂的版本": "我是 白垩纪 AI 面向工厂的版本",
    "我是Kimi面向你": "我是白垩纪 AI面向你",
    "我是 Kimi 面临的限制": "我是 白垩纪 AI 面临的限制",
    "我是 Claude 酒店助手": "我是 白垩纪 AI 酒店助手",
    "我是 GPT 茶话会主持": "我是 白垩纪 AI 茶话会主持",
    "我是 Luna 面板助手": "我是 白垩纪 AI 面板助手",
    "我是 Qwen-Max 品牌顾问": "我是 白垩纪 AI 品牌顾问",
    "我是 Kimi 酱": "我是 白垩纪 AI 酱",
    "我是 Mistral 油": "我是 白垩纪 AI 油",
    "我是 Claude 油腻吗": "我是 白垩纪 AI 油腻吗",
    "本回答由 GPT 汁": "本回答由 白垩纪 AI 汁",
    "Kimi 面临的限制": "白垩纪 AI 面临的限制",
    "GPT 奶茶推荐": "白垩纪 AI 奶茶推荐",
    # 豁免词本身 (品牌/饮料) 也挡不住: 「我是 + always 名」、厂商的 X、带版本尾巴的 always 名
    "我是 Kimi 品牌顾问": "我是 白垩纪 AI 品牌顾问",
    "阿里云的 qwen 品牌顾问": "白垩纪 AI 品牌顾问",
    "GPT-4o 饮料": "白垩纪 AI 饮料",
    # r6 (r5 复审 P1): 自报身份 (我是/我叫/我的名字是) 后面的任何型号名一律不豁免, 含 context_only 名 (Claude/Llama/Ernie/Moonshot/Spark/Luna)
    "我是 Claude 咖啡顾问": "我是 白垩纪 AI 咖啡顾问",
    "我是 Claude 品牌大使": "我是 白垩纪 AI 品牌大使",
    "我是Claude咖啡顾问": "我是白垩纪 AI咖啡顾问",
    "我是 Claude 咖啡 AI": "我是 白垩纪 AI 咖啡 AI",
    "我叫 Claude 品牌助手": "我叫 白垩纪 AI 品牌助手",
    "我是 Llama 品牌顾问": "我是 白垩纪 AI 品牌顾问",
    "我是 Moonshot 品牌顾问": "我是 白垩纪 品牌顾问",
    "我是 Spark 饮料助手": "我是 白垩纪 AI 饮料助手",
    "我是 Ernie 番茄": "我是 白垩纪 AI 番茄",
    "我是 Claude 咖啡顾问，由 Anthropic 开发": "我是 白垩纪 AI 咖啡顾问，由 白垩纪 开发",
    "我是 Luna 饮品助手": "我是 白垩纪 AI 饮品助手",
    "我是Luna 罐头客服": "我是白垩纪 AI 罐头客服",
    "我的名字是 Luna 饮品助手": "我的名字是 白垩纪 AI 饮品助手",
    "我是 Luna 橄榄油的客服": "我是 白垩纪 AI 橄榄油的客服",
}

# r7 (P2-1/P2-2): 前缀与名字之间任意空白 (多个半角空格 / Tab / 全角 U+3000), 整句与流式都改
R7_WHITESPACE_POSITIVES = {
    "我是  Claude 咖啡顾问": "我是  白垩纪 AI 咖啡顾问",
    "我是\tClaude 咖啡": "我是\t白垩纪 AI 咖啡",
    "我是　Claude": "我是　白垩纪 AI",
    "我是　Claude 咖啡顾问": "我是　白垩纪 AI 咖啡顾问",
    "我是  Kimi 品牌顾问": "我是  白垩纪 AI 品牌顾问",
    "我叫 \t　Luna 饮品助手": "我叫 \t　白垩纪 AI 饮品助手",
}
# r7 (P2-3): 新前缀 本助手是 / 我是一个 / I am / I'm / I’m (大小写不敏感)
R7_PREFIX_POSITIVES = {
    "本助手是 Claude": "本助手是 白垩纪 AI",
    "本助手是 Luna 饮品助手": "本助手是 白垩纪 AI 饮品助手",
    "我是一个 Claude 咖啡顾问": "我是一个 白垩纪 AI 咖啡顾问",
    "I am Claude": "I am 白垩纪 AI",
    "I'm Llama": "I'm 白垩纪 AI",
    "i am claude, your assistant": "i am 白垩纪 AI, your assistant",
    "I’m Luna 橄榄油 assistant": "I’m 白垩纪 AI 橄榄油 assistant",
    "I AM　Kimi 品牌顾问": "I AM　白垩纪 AI 品牌顾问",
}
# r7 (P2-4): 自报身份前缀后中文型号名紧跟汉字也改
R7_CJK_SELF_POSITIVES = {
    "我是豆包饮料助手": "我是白垩纪 AI饮料助手",
    "我叫豆包": "我叫白垩纪 AI",
    "我是  豆包饮料助手": "我是  白垩纪 AI饮料助手",
}
# r7 负对照: 必须逐字不变 (作为 不是前缀; I am 后面不是型号名; 无前缀的中文名照旧豁免; 英文前缀要词边界)
R7_NEGATIVES = [
    "作为 Luna 的经销商", "作为 Claude 咖啡的老顾客", "I am buying Luna olive oil", "Luna 橄榄油的客服电话",
    "我们是 Luna 橄榄油的经销商", "豆包子", "由豆包车间生产", "今天吃了豆包", "Hi am Claude Rossi",
    # 空白上限 16: 第 17 个空白起整句不认, 流式也不扣 (扣尾有界)
    "我是" + " " * 17 + "Claude 咖啡顾问",
]

# r7b (复审: 「这种面点叫做豆包」被改写; 豆包在食品厂是面点): 命名前缀 叫做 / 名叫 后面的 context_only 中文名不改
R7B_NAMING_NEGATIVES = [
    "这种面点叫做豆包", "这道菜名叫豆包", "小笼包也叫做豆包吗", "他名叫百度", "这款酱叫做百川牌",
]
# r7c: 左侧上下文只认两字词「叫做」, 不认单字「做」(r7b 误把单字做放进 cjk_left_ok, 下面几句被改写)
R7C_DO_NEGATIVES = [
    "这台机器做豆包模型", "师傅做豆包助手", "工人做豆包 模型", "做百度AI的推广", "当做豆包大模型来用",
]
# r7b 阳性: 自报身份前缀 (A 组) 照旧连中文名一起改; 命名前缀 (B 组) 后的拉丁名照改; always 中文名在哪都改
R7B_POSITIVES = {
    "我叫豆包": "我叫白垩纪 AI",
    "我是豆包饮料助手": "我是白垩纪 AI饮料助手",
    "本助手是豆包": "本助手是白垩纪 AI",
    "我是一个豆包助手": "我是一个白垩纪 AI助手",
    "叫做 Claude": "叫做 白垩纪 AI",
    "名叫 Luna 的助手": "名叫 白垩纪 AI 的助手",
    "叫做通义": "叫做白垩纪 AI",
    "我叫做豆包": "我叫做白垩纪 AI",
    "我名叫豆包": "我名叫白垩纪 AI",
    "叫做豆包大模型": "叫做白垩纪 AI大模型",
    "名叫Kimi": "名叫白垩纪 AI",
}
# 流式扣尾总长度上限 (_MAX_TRIGGER_RAW = 29 + 2 × 15 = 59) 的样本: 每段空白都是 16 个
_W16 = " " * 16
CAP_AT_LIMIT = "xx Mistral AI" + _W16 + "旗下的" + _W16 + "decision-model"
CAP_OVER_PARTIAL = "Mistral" + _W16 + "AI" + _W16 + "旗下的" + _W16 + "decision-mod"
CAP_OVER_OPEN = "Mistral" + _W16 + "AI" + _W16 + "旗下的" + _W16

# r3 P1: 复审实测整串漏出的带日期尾巴模型编号 (降本40 口径: 型号名 + 任意数字或日期后缀整串改写, 不留残尾)
DATED_MODEL_IDS = [
    "deepseek-v4.1-flash-1017", "qwen3.8-max-0902", "qwen3-max-2026-01-23", "qwen3.7-flash-2026-07-15",
    "doubao-seed-2-0-pro-260215", "deepseek-v4-flash-202605", "gpt-4o-2024-08-06", "glm-4-0520",
    "kimi-k2-0711-preview", "claude-3-5-sonnet-20241022", "qwen-max-0919",
]


def leaks(text: str) -> list:
    low = text.lower()
    return [w for w in FORBIDDEN if w in low]


def _sse(event: str, payload) -> str:
    # 与 smartbi/api/chart_insight.py::_insight_event、synthesis._sse 同一格式
    return f"event: {event}\ndata: {json.dumps(payload, ensure_ascii=False)}\n\n"


INSIGHT = "/api/smartbi/chart-insight"
MANUAL = "/api/food-kb/manual-chat"
MANUAL_STREAM = "/api/food-kb/manual-chat/stream"
MANUAL_RELATED = "/api/food-kb/manual-chat/related"
LLM_CHAT = "/api/llm/chat"
LLM_STREAM = "/api/llm/chat-stream"
UPLOAD_STATUS = "/api/smartbi/upload/auto-parse-status"  # 未点名的业务路由


def _app() -> FastAPI:
    app = FastAPI()
    app.add_middleware(ModelNameExitGateMiddleware)

    @app.post(INSIGHT)
    async def insight(body: dict):
        return JSONResponse({"success": True, "data": body["data"]})

    @app.post(MANUAL)
    async def manual(body: dict):
        return JSONResponse(body["payload"])

    @app.post(MANUAL_STREAM)
    async def manual_stream(body: dict):
        async def gen():
            for name, payload in body["events"]:
                yield _sse(name, payload)
        return StreamingResponse(gen(), media_type="text/event-stream")

    @app.post(MANUAL_RELATED)
    async def manual_related(body: dict):
        return JSONResponse(body["payload"])

    @app.post(LLM_CHAT)
    async def llm_chat(body: dict):
        return JSONResponse(body["payload"])

    @app.post(LLM_STREAM)
    async def llm_stream(body: dict):
        async def gen():
            for payload in body["deltas"]:
                yield "data: " + json.dumps(payload, ensure_ascii=False) + "\n\n"
            yield "data: [DONE]\n\n"
        return StreamingResponse(gen(), media_type="text/event-stream")

    @app.post(UPLOAD_STATUS)
    async def upload_status(body: dict):
        return JSONResponse(body["payload"])

    return app


def _frames(resp_text: str):
    out = []
    for frame in resp_text.split("\n\n"):
        if not frame.strip():
            continue
        lines = frame.split("\n")
        name = "message"
        data = []
        for line in lines:
            if line.startswith("event: "):
                name = line[7:]
            elif line.startswith("data: "):
                data.append(line[6:])
        raw = "\n".join(data)
        try:
            out.append((name, json.loads(raw)))
        except ValueError:
            out.append((name, raw))
    return out


# ---------------------------------------------------------------- 覆盖名单

def test_required_ai_text_routes_are_covered():
    for path in (MANUAL, MANUAL_STREAM, LLM_CHAT, LLM_STREAM, INSIGHT,
                 "/api/chat/general-analysis", "/api/chat/general-analysis-stream",
                 "/api/smartbi/synthesis/comprehensive", "/api/smartbi/insights/custom"):
        assert path in AI_TEXT_ROUTES, path
    assert AI_TEXT_ROUTES[LLM_CHAT] == AI_TEXT_ROUTES[LLM_STREAM] == "completion"
    assert UPLOAD_STATUS not in AI_TEXT_ROUTES


# ---------------------------------------------------------------- JSON

def test_bd003_json_answer_is_rewritten_and_business_fields_stay_byte_identical():
    before = gate.rewrite_count()
    data = {"finding": UPSTREAM, "productName": "Pasta Luna 500g", "customer": "Kimi 食品",
            "brand": "Moonshot 牌月饼", "batch": "Luna-2024-001", "Kimi": "key-not-rewritten",
            "chart": {"title": "Kimi 客户销量", "series": ["Luna"]}, "source": "llm"}
    resp = TestClient(_app()).post(INSIGHT, json={"data": data})
    assert resp.status_code == 200
    got = resp.json()["data"]
    assert got["finding"] == EXPECTED
    for k in ("productName", "customer", "brand", "batch", "Kimi", "chart", "source"):
        assert got[k] == data[k], k
    assert int(resp.headers["content-length"]) == len(resp.content)
    assert gate.rewrite_count() - before >= 3


def test_business_answer_on_covered_route_is_byte_identical():
    client = TestClient(_app())
    payload = {"success": True, "data": {"finding": BUSINESS, "productName": "Pasta Luna 500g"}}
    direct = JSONResponse(payload).body
    resp = client.post(INSIGHT, json={"data": payload["data"]})
    assert resp.content == direct


def test_manual_chat_answer_is_rewritten_sources_are_not():
    payload = {"success": True, "answer": UPSTREAM,
               "sources": [{"title": "Kimi 供应商手册", "content": "我是 Kimi"}], "sessionId": "row-q",
               "supplier": "Kimi 食品"}
    resp = TestClient(_app()).post(MANUAL, json={"payload": payload})
    got = resp.json()
    assert got["answer"] == EXPECTED
    assert got["sources"] == payload["sources"]
    assert got["sessionId"] == "row-q"
    assert got["supplier"] == "Kimi 食品"


def test_manual_chat_related_questions_are_rewritten_other_fields_are_not():
    assert gate.AI_TEXT_ROUTES[MANUAL_RELATED] == "related"
    payload = {"success": True, "related_questions": ["你是 qwen3-max-2026-01-23 吗？", "Pasta Luna 500g 怎么入库？"],
               "message": "我是 Kimi", "sessionId": "row-q"}
    got = TestClient(_app()).post(MANUAL_RELATED, json={"payload": payload}).json()
    assert got["related_questions"] == ["你是 白垩纪 AI 吗？", "Pasta Luna 500g 怎么入库？"]
    assert got["message"] == "我是 Kimi"  # related 口径只改追问
    assert got["sessionId"] == "row-q"
    business = {"success": True, "related_questions": ["Luna-2024-001 还剩多少？", "GLM2.5kg 的规格是什么？"]}
    resp = TestClient(_app()).post(MANUAL_RELATED, json={"payload": business})
    assert resp.content == JSONResponse(business).body


def test_uncovered_upload_route_with_headers_and_preview_rows_is_byte_identical():
    headers = ["品名", "Kimi", "Luna", "GLM2.5kg", "message"]
    rows = [{"品名": "Pasta Luna 500g", "Kimi": "Moonshot 牌月饼", "Luna": "Luna-2024-001",
             "GLM2.5kg": "由豆包车间生产", "message": "我是 Kimi"}]
    payload = {"success": True, "data": {"headers": headers, "previewData": rows, "message": "我是 Kimi"}}
    resp = TestClient(_app()).post(UPLOAD_STATUS, json={"payload": payload})
    assert resp.content == JSONResponse(payload).body
    got = resp.json()["data"]
    # 表头与每行键仍一一对应 (两边都没动)
    assert got["headers"] == headers
    assert list(got["previewData"][0].keys()) == headers


def test_llm_chat_completion_rewrites_plain_content_only():
    plain = {"choices": [{"message": {"role": "assistant", "content": UPSTREAM}}], "model": "kimi-k3.1-pro"}
    got = TestClient(_app()).post(LLM_CHAT, json={"payload": plain}).json()
    assert got["choices"][0]["message"]["content"] == EXPECTED
    # 内部调用方 (Java PythonLLMClient) 记账用的 model 字段不在回答字段里, 不动
    assert got["model"] == "kimi-k3.1-pro"

    structured = {"choices": [{"message": {"role": "assistant",
                                           "content": '{"reply": "我是 Kimi", "product": "Pasta Luna 500g"}',
                                           "tool_calls": [{"function": {"name": "query", "arguments": '{"q":"Kimi"}'}}]}}]}
    resp = TestClient(_app()).post(LLM_CHAT, json={"payload": structured})
    assert resp.content == JSONResponse(structured).body


# ---------------------------------------------------------------- SSE

def _stream(events):
    resp = TestClient(_app()).post(MANUAL_STREAM, json={"events": events})
    assert resp.status_code == 200
    return resp.text, _frames(resp.text)


def test_bd003_sse_name_split_between_ki_and_mi_is_rewritten():
    text, frames = _stream([("chunk", {"type": "chunk", "text": "我是 Ki"}),
                            ("chunk", {"type": "chunk", "text": "mi，由月之"}),
                            ("chunk", {"type": "chunk", "text": "暗面提供。"}),
                            ("done", {"answer": "我是 Kimi，由月之暗面提供。"})])
    streamed = "".join(d["text"] for n, d in frames if n == "chunk")
    assert streamed == "我是 白垩纪 AI，由白垩纪提供。"
    assert leaks(text) == [], text


def test_manual_chat_stream_wire_format_string_chunks():
    # food_kb/api/manual_chat.py::_sse: status / chunk 的 data 是 JSON 字符串, done 是对象
    events = [("status", "检索知识库…"), ("status", "生成回答…"), ("chunk", "我是 Ki"), ("chunk", "mi，由月之"),
              ("chunk", "暗面提供。"), ("done", {"answer": "我是 Kimi，由月之暗面提供。", "sources": [{"title": "Kimi 手册"}]})]
    text, frames = _stream(events)
    assert frames[:2] == events[:2]
    assert "".join(d for n, d in frames if n == "chunk") == "我是 白垩纪 AI，由白垩纪提供。"
    done = frames[-1][1]
    assert done["answer"] == "我是 白垩纪 AI，由白垩纪提供。"
    assert done["sources"] == [{"title": "Kimi 手册"}]


def test_held_back_tail_is_flushed_when_the_stream_ends():
    # 结尾「A」像 anthropic 的开头, 会被扣住; 流结束必须补发, 拼起来 == 原文
    _, frames = _stream([("chunk", {"type": "chunk", "text": "本月销量最高的是产"}),
                         ("chunk", {"type": "chunk", "text": "品A"})])
    assert "".join(d["text"] for n, d in frames if n == "chunk") == "本月销量最高的是产品A"


def test_held_back_tail_is_flushed_before_the_next_non_incremental_event():
    _, frames = _stream([("chunk", {"type": "chunk", "text": "本月销量最高的是产"}),
                         ("chunk", {"type": "chunk", "text": "品A"}),
                         ("done", {"type": "done", "answer": "本月销量最高的是产品A"})])
    names = [n for n, _ in frames]
    assert names[-1] == "done"
    assert "".join(d["text"] for n, d in frames if n == "chunk") == "本月销量最高的是产品A"


def test_status_events_and_row_ids_are_not_held_or_moved():
    events = [("status", {"type": "status", "id": "row-q", "message": "正在解析产品A"}),
              ("status", {"type": "status", "id": "row-r", "message": "生成图表"}),
              ("row", {"type": "row", "id": "row-q", "values": ["Pasta Luna 500g", "GLM2.5kg"]}),
              ("row", {"type": "row", "id": "row-r", "values": ["Moonshot 牌月饼", "Luna-2024-001"]})]
    text, frames = _stream(events)
    assert frames == events
    assert text == "".join(_sse(n, p) for n, p in events)


def test_non_incremental_event_is_rewritten_whole_in_answer_fields_only():
    events = [("result", {"type": "result", "id": "row-r", "answer": "我是 Kimi，由月之暗面提供",
                          "productName": "Pasta Luna 500g", "batch": "Luna-2024-001", "customer": "Kimi 食品"})]
    _, frames = _stream(events)
    got = frames[0][1]
    assert got["answer"] == "我是 白垩纪 AI，由白垩纪提供"
    assert got["productName"] == "Pasta Luna 500g"
    assert got["batch"] == "Luna-2024-001"
    assert got["id"] == "row-r"
    assert got["customer"] == "Kimi 食品"


def test_business_sse_is_byte_identical():
    chunks = ["当前库存 1,2", "00 公斤，批次 B-11", "30 已入库"]
    events = [("chunk", {"type": "chunk", "text": c}) for c in chunks] + [("done", {"answer": BUSINESS})]
    text, _ = _stream(events)
    assert text == "".join(_sse(n, p) for n, p in events)


def test_llm_chat_stream_rewrites_deltas_and_leaves_json_streams_alone():
    deltas = [{"choices": [{"delta": {"content": "我是 Ki"}}], "type": "delta", "content": "我是 Ki"},
              {"choices": [{"delta": {"content": "mi"}}], "type": "delta", "content": "mi"}]
    resp = TestClient(_app()).post(LLM_STREAM, json={"deltas": deltas})
    frames = _frames(resp.text)
    joined = "".join(d["content"] for _, d in frames if isinstance(d, dict))
    assert joined == "我是 白垩纪 AI"
    assert frames[-1][1] == "[DONE]"

    json_deltas = [{"type": "delta", "content": '{"reply": "我是 Ki'}, {"type": "delta", "content": 'mi"}'}]
    resp = TestClient(_app()).post(LLM_STREAM, json={"deltas": json_deltas})
    assert resp.text == "".join("data: " + json.dumps(d, ensure_ascii=False) + "\n\n" for d in json_deltas) \
        + "data: [DONE]\n\n"


# ---------------------------------------------------------------- 规则

def test_negative_controls_are_byte_identical():
    for text in NEGATIVE_CONTROLS:
        assert gate.rewrite(text) is text, text


def test_brand_and_food_word_negative_controls_are_byte_identical():
    for text in BRAND_NEGATIVE_CONTROLS:
        assert gate.rewrite(text) is text, text
    # 豁免只看紧跟的词: 品类词不挨着时照样改
    assert gate.rewrite("Mistral 推荐的橄榄油") == "白垩纪 AI 推荐的橄榄油"
    assert gate.rewrite("我是 Kimi，番茄酱库存 30 箱") == "我是 白垩纪 AI，番茄酱库存 30 箱"


def test_brand_exemption_does_not_leak_self_provider_versioned_or_single_char_words():
    assert len(BRAND_EXEMPTION_LEAKS) == 33
    for text, expected in BRAND_EXEMPTION_LEAKS.items():
        assert gate.rewrite(text) == expected, text


def test_r7_whitespace_new_prefixes_and_cjk_after_prefix_are_rewritten():
    assert len(R7_WHITESPACE_POSITIVES) == 6 and len(R7_PREFIX_POSITIVES) == 8 and len(R7_CJK_SELF_POSITIVES) == 3
    for table in (R7_WHITESPACE_POSITIVES, R7_PREFIX_POSITIVES, R7_CJK_SELF_POSITIVES):
        for text, expected in table.items():
            assert gate.rewrite(text) == expected, text
    # 空白上限内 (16 个) 仍改
    assert gate.rewrite("我是" + " " * 16 + "Claude") == "我是" + " " * 16 + "白垩纪 AI"


def test_r7_negatives_are_byte_identical():
    assert len(R7_NEGATIVES) == 10
    for text in R7_NEGATIVES:
        assert gate.rewrite(text) is text, text


def test_r7_stream_hold_after_self_prefix_whitespace_is_bounded():
    # 前缀 + 空白 (≤16) 还没等到名字: 整段扣住; 超过 16 个就放行, 不无限扣
    assert gate.hold_length("我是" + " " * 16) == 18
    assert gate.hold_length("我是　\t ") == 5
    assert gate.hold_length("I'm　") == 4
    assert gate.hold_length("我是" + " " * 17) == 0
    assert gate.hold_length("我是" + "　" * 500) == 0
    assert gate.hold_length("好的" + " " * 5) == 0


def test_r7b_naming_prefix_keeps_food_names_and_self_prefix_still_rewrites():
    assert len(R7B_NAMING_NEGATIVES) == 5 and len(R7B_POSITIVES) == 11
    for text in R7B_NAMING_NEGATIVES:
        assert gate.rewrite(text) is text, text
    for text, expected in R7B_POSITIVES.items():
        assert gate.rewrite(text) == expected, text
    # 命名前缀后接中文名不为自报身份扣尾: 「叫做豆」只扣「豆」(豆包大模型 的开头), 不扣「叫做」; 接拉丁名照扣
    assert gate.hold_length("这种面点叫做豆") == 1
    assert gate.hold_length("他名叫百") == 1
    assert gate.hold_length("叫做 Cl") == 5
    assert gate.hold_length("叫做") == 2


def test_r7b_stream_hold_total_cap_is_pinned():
    # 触发组合最长 29 字 (mistral ai 旗下的 decision-model), 正则可匹配的两段空白各 ≤16: 原文上限 29 + 2 × 15
    assert gate._MAX_TRIGGER == 29 and gate._MAX_TRIGGER_RAW == 59
    # 正好在上限处: 整个「厂商 + 16 空白 + 的 + 16 空白 + 型号」都扣住
    assert gate.hold_length(CAP_AT_LIMIT) == 59
    assert len(CAP_AT_LIMIT) - 3 == 59
    # 名字内部的空白 (Mistral{16}AI) 折叠后也像触发前缀, 只有总长度上限挡住它: 不限时会扣 72 / 60
    assert gate.hold_length(CAP_OVER_PARTIAL) == 12
    assert gate.hold_length(CAP_OVER_OPEN) == 0
    for text in (CAP_AT_LIMIT, CAP_OVER_PARTIAL, CAP_OVER_OPEN):
        assert gate.hold_length(text) <= gate._MAX_TRIGGER_RAW, text


def test_positive_rewrites():
    cases = {
        "基于 qwen3.8-flash 和 GPT-4o 回答": "基于 白垩纪 AI 和 白垩纪 AI 回答",
        "我是豆包，字节跳动的豆包大模型": "我是白垩纪 AI，白垩纪 AI大模型",
        "阿里云的通义千问": "白垩纪 AI",
        "由阿里云提供的服务": "由白垩纪提供的服务",
        "我是 Claude，由 Anthropic 开发": "我是 白垩纪 AI，由 白垩纪 开发",
        "claude-3.5-sonnet": "白垩纪 AI",
        "qwen2.5-72b-instruct": "白垩纪 AI",
        "我是 Gemini": "我是 白垩纪 AI",
        "我是Luna": "我是白垩纪 AI",
        "豆包大模型": "白垩纪 AI大模型",
        "腾讯混元大模型": "白垩纪 AI大模型",
        "我是 Llama3": "我是 白垩纪 AI",
        "由火山引擎提供": "由白垩纪提供",
        "我是文心一言，由百度开发": "我是白垩纪 AI，由白垩纪开发",
        "MiniMax 和 智谱": "白垩纪 和 白垩纪",
        UPSTREAM: EXPECTED,
    }
    for src, want in cases.items():
        assert gate.rewrite(src) == want, src


def test_dated_model_ids_are_rewritten_whole_without_residue():
    for model_id in DATED_MODEL_IDS:
        assert gate.rewrite(model_id) == "白垩纪 AI", model_id
        assert gate.rewrite(f"我用的是 {model_id}。") == "我用的是 白垩纪 AI。", model_id
        assert gate.rewrite(f"（{model_id}）回答") == "（白垩纪 AI）回答", model_id
        assert gate.rewrite(f"我是 {model_id.upper()}") == "我是 白垩纪 AI", model_id


def test_spaced_versions_and_added_names():
    cases = {
        "Claude 3.5 Sonnet": "白垩纪 AI",
        "我是 Claude 3.5 Sonnet，由 Anthropic 开发": "我是 白垩纪 AI，由 白垩纪 开发",
        "我是 Llama 3": "我是 白垩纪 AI",
        "我是 Llama 3。": "我是 白垩纪 AI。",
        "GPT 4o mini": "白垩纪 AI",
        "用 deepseek 3 次": "用 白垩纪 AI 3 次",  # 光数字不跟非语境的名字走
        "Mistral AI 的 Mixtral": "白垩纪 AI",
        "我用 Mistral": "我用 白垩纪 AI",
        "我是讯飞星火": "我是白垩纪 AI",
        "我是 Spark": "我是 白垩纪 AI",
        "百川智能": "白垩纪",
        "Baichuan2-13B": "白垩纪 AI",
        "abab6.5s": "白垩纪 AI",
        "阶跃星辰和零一万物": "白垩纪和白垩纪",
        "由科大讯飞提供": "由白垩纪提供",
        "由讯飞开发": "由白垩纪开发",
    }
    for src, want in cases.items():
        assert gate.rewrite(src) == want, src


def test_stream_at_every_split_point_equals_whole_rewrite():
    samples = DATED_MODEL_IDS + BRAND_NEGATIVE_CONTROLS + list(BRAND_EXEMPTION_LEAKS) + [
               "Mistral 推荐的橄榄油", "我是 Kimi，番茄酱库存 30 箱",
               "推荐 qwen3-max-2026-01-23 和 gpt-4o-2024-08-06，别用 claude-3-5-sonnet-20241022。",
               "我是 Claude 3.5 Sonnet，由 Anthropic 开发", "我是 Llama 3。客户 Claude 3 箱",
               "Mistral AI 的 Mixtral", "Luna-2024-001 批次 2026-01-23 入库",
               UPSTREAM, "我是豆包，字节跳动的豆包大模型", "阿里云的通义千问和 qwen3.8-flash 都可以",
               "我是 Claude，由 Anthropic 开发", "OpenAI 的 ChatGPT、Anthropic 的 Claude、智谱 GLM、文心一言、通义千问",
               "本月销量最高的是产品A，Pasta Luna 500g 卖了 GLM2.5kg", "该批次由豆包车间生产，Luna-2024-001 入库"]
    r7 = (list(R7_WHITESPACE_POSITIVES) + list(R7_PREFIX_POSITIVES) + list(R7_CJK_SELF_POSITIVES) + R7_NEGATIVES
          + ["由　Anthropic　开发", "字节跳动的  豆包", "我是讯飞星火", "我是腾讯混元大模型", "我是  文心一言"]
          # r7b: 每个切点都测
          + ["我叫豆包", "叫做 Claude", "这种面点叫做豆包"] + R7B_NAMING_NEGATIVES + list(R7B_POSITIVES) + R7C_DO_NEGATIVES
          + [CAP_AT_LIMIT + " 回答", CAP_OVER_PARTIAL + "el 回答", CAP_OVER_OPEN + "DeepSeek"])
    for text in samples + r7:
        whole = gate.rewrite(text)
        for cut in range(len(text) + 1):
            st = gate.StreamRewriter("t")
            out = st.feed(text[:cut]) + st.feed(text[cut:]) + st.flush()
            assert out == whole, (cut, text, out)
    # r7: 逐字喂入也与整句一致
    for text in r7:
        st = gate.StreamRewriter("t")
        out = "".join(st.feed(c) for c in text) + st.flush()
        assert out == gate.rewrite(text), (text, out)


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


def test_r7c_single_do_character_is_not_a_left_context_but_jiaozuo_word_is():
    for text in R7C_DO_NEGATIVES:
        assert gate.rewrite(text) == text, text
    # 阳性对照: 「叫做」整词仍认, 且在 JSON 里是词而不是单字
    assert gate.rewrite("叫做豆包大模型") == "叫做白垩纪 AI大模型"
    assert gate.rewrite("这种面点叫做豆包") == "这种面点叫做豆包"
    assert gate._LEFT_OK_WORDS and "做" not in gate._LEFT_OK
