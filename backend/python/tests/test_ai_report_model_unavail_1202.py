"""AI-REPORT-MODEL-UNAVAIL-1202: 文本槽(经营报告 / 一图一分析 / 对话出图 / 问数)全部 All providers exhausted。

生产形态(2026-12-02 47 只读读数 + 17 次只读探测):
  · A、C 的 qwen4-max / deepseek-v4.1-flash(-1017) → 403 insufficient_quota (免费额度用完)
  · B 的 qwen4-max / deepseek-v4.1-flash(-1017) / kimi-k3.1-pro → 200; A、C 的 kimi-k3.1-pro → 200
  · kimi-k3 temperature=0.4 → 400; 不传 / 0 / 1.0 → 200
  · local_canada/qwen3:8b 超时
  · request_purpose 带写操作目录时 B qwen4-max 回 ```json 围栏

真实入口: /api/llm/chat 路由(Java 经营报告 PythonLLMClient 打的就是它)、问数的 insights `call_llm`、
一图一分析 `ChartInsightService._call_llm`、决策 `DecisionMatcher.request_purpose`。
只替换最外层的 HTTP 客户端(`llm_router._client_for`); 路由、计费闸、参数规整、脱敏客户端都是真的。
"""
import asyncio
import datetime

import httpx
import pytest
from fastapi import FastAPI
from fastapi.testclient import TestClient

from common import llm_client, llm_router
from common.llm_metrics import _llm_factory

pytestmark = pytest.mark.usefixtures("aliyun_enabled_offline")

KEYS = {"aliyun_a_vl": "fake-a-key", "aliyun_b_vl": "fake-b-key", "aliyun_c_vl": "fake-c-key"}
FREE_TIER_EXHAUSTED = {"error": {"message": "Free quota exhausted. To continue accessing the model on a paid basis, "
                                            "please add funds or disable the \"use free tier only\" mode in the "
                                            "management console.", "type": "insufficient_quota",
                                 "code": "insufficient_quota"}}
KIMI_TEMPERATURE = {"error": {"message": "Parameter 'temperature'=0.4 is not supported for kimi-k3 model.",
                              "type": "invalid_request_error", "code": "invalid_parameter_error"}}
#: 2026-12-02 探测: 今天真的还能答的组合
UP_1202 = {("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
           ("aliyun_b_vl", "deepseek-v4.1-flash"), ("aliyun_b_vl", "kimi-k3.1-pro"),
           ("aliyun_a_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "kimi-k3.1-pro")}
FORBIDDEN = ("qwen3.8-flash", "qwen-max", "qwen3.8-max-0902")


def _resp(status, body, url):
    return httpx.Response(status, json=body, request=httpx.Request("POST", url))


def _owner(headers):
    auth = (headers or {}).get("Authorization", "")
    return next((a for a, k in KEYS.items() if auth == f"Bearer {k}"), None)


class FakeProvider:
    """最外层 HTTP。``up`` 里的 (账号, 型号) 能答, 其余 403 额度用完; 本地 mini 一律超时。"""

    def __init__(self, up, content='{"ok": true}'):
        self.up, self.content, self.sent = set(up), content, []

    async def post(self, url, *, json=None, headers=None, timeout=None, **_kw):
        url = str(url)
        acct = _owner(headers)
        if acct is None:
            raise httpx.ConnectTimeout("mini offline", request=httpx.Request("POST", url))
        self.sent.append((acct, json["model"], json))
        if (acct, json["model"]) not in self.up:
            return _resp(403, FREE_TIER_EXHAUSTED, url)
        if json["model"].startswith("kimi-k3") and "temperature" in json and json["temperature"] not in (0, 1):
            return _resp(400, KIMI_TEMPERATURE, url)
        content = self.content(json) if callable(self.content) else self.content
        return _resp(200, {"model": json["model"], "choices": [{"message": {"content": content},
                                                                "finish_reason": "stop"}],
                           "usage": {"prompt_tokens": 10, "completion_tokens": 5}}, url)

    async def aclose(self):
        return None

    def cloud_sends(self):
        return [(a, m) for a, m, _ in self.sent]


@pytest.fixture
def prod_1202(monkeypatch, egress_as_factory_request):
    for k in ("LLM_EGRESS_PROXY", "LLM_OPENAI_API_KEY", "LLM_ANTHROPIC_API_KEY", "LLM_PAID_GENERATIVE",
              "CHART_INSIGHT_LLM_SLOT"):
        monkeypatch.delenv(k, raising=False)
    for acct, env in (("aliyun_a_vl", "A"), ("aliyun_b_vl", "B"), ("aliyun_c_vl", "C")):
        monkeypatch.setenv(f"LLM_ALIYUN_{env}_API_KEY", KEYS[acct])

    async def _on(_factory):
        return True
    monkeypatch.setattr(llm_client, "_egress_redaction_on", _on)
    monkeypatch.setattr(llm_client, "_process_secret_clause_needed", _on)
    monkeypatch.setattr(llm_router, "_today", lambda: datetime.date(2026, 12, 2))
    llm_router._CB_FAILURES.clear()
    llm_router._QUOTA_EXHAUSTED_UNTIL.clear()

    def use(provider):
        client = llm_client._RedactingLLMClient(provider)
        monkeypatch.setattr(llm_router, "_client_for", lambda account: client)
        return provider
    token = _llm_factory.set("F006")
    yield use
    _llm_factory.reset(token)
    llm_router._CB_FAILURES.clear()
    llm_router._QUOTA_EXHAUSTED_UNTIL.clear()


def _assert_only_allowlisted(provider):
    for acct, model in provider.cloud_sends():
        assert model in llm_router.DECISION_ALIYUN_ALLOWLIST.get(acct, {}), (acct, model)
        assert not any(model.startswith(f) for f in FORBIDDEN), (acct, model)


def _llm_app():
    from llm.api.endpoints import router
    app = FastAPI()
    app.include_router(router, prefix="/api/llm")
    return app


def _report_request(slot="chat"):
    # 与 Java PythonLLMClient.chatForAnalysis 同形: system + user, slot=chat
    return {"messages": [{"role": "system", "content": "你是经营分析助手"},
                         {"role": "user", "content": "根据快照写本周经营解读"}], "slot": slot}


# ── 经营报告: /api/llm/chat slot=chat ─────────────────────────────────────────────────────────

def test_operating_report_chat_route_answers_from_allowlisted_model_today(prod_1202):
    """12-02 的真实可用面(UP_1202): 链头 A kimi 就能答 —— 前提是 kimi 不再收到会 400 的 temperature。"""
    provider = prod_1202(FakeProvider(UP_1202, content="本周销售额环比上升。"))
    with TestClient(_llm_app()) as client:
        res = client.post("/api/llm/chat", json=dict(_report_request(), temperature=0.4))
    assert res.status_code == 200, res.text
    body = res.json()
    assert body["choices"][0]["message"]["content"] == "本周销售额环比上升。"
    # 一定会发生: 模型调用真的发出, 落在白名单型号上
    sends = provider.cloud_sends()
    assert sends == [("aliyun_a_vl", "kimi-k3.1-pro")], sends
    assert all("temperature" not in body or body["temperature"] in (0, 1) for _a, _m, body in provider.sent)
    _assert_only_allowlisted(provider)


def test_operating_report_falls_through_ac_kimi_to_b_allowlist_in_order(prod_1202):
    """A/C 的 kimi 也用完时, 报告接着走 B 白名单(修复前链在 A/C kimi 之后只剩超时的本地 8B ⇒ MODEL_UNAVAILABLE)。"""
    provider = prod_1202(FakeProvider({("aliyun_b_vl", "deepseek-v4.1-flash")}, content="解读"))
    with TestClient(_llm_app()) as client:
        res = client.post("/api/llm/chat", json=_report_request())
    assert res.status_code == 200, res.text
    assert res.json()["choices"][0]["message"]["content"] == "解读"
    assert provider.cloud_sends() == [
        ("aliyun_a_vl", "kimi-k3.1-pro"), ("aliyun_c_vl", "kimi-k3.1-pro"),
        ("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017"),
        ("aliyun_b_vl", "kimi-k3.1-pro"), ("aliyun_b_vl", "deepseek-v4.1-flash")]
    _assert_only_allowlisted(provider)


def test_negative_injected_forbidden_models_are_refused_before_any_request(prod_1202, monkeypatch):
    """阴性对照: 有人把 qwen3.8-flash / qwen-max / 过期的 qwen3.8-max-0902 塞进 chat 链, 闸在发请求前拒,
    报告入口拿到的是失败, 不是生成出来的报告。"""
    provider = prod_1202(FakeProvider({("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_a_vl", "qwen-max"),
                                       ("aliyun_a_vl", "qwen3.8-flash"), ("aliyun_c_vl", "qwen3.8-max-0902")}))
    monkeypatch.setitem(llm_router.SLOT_MODELS, llm_router.SLOT.CHAT,
                        [("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_a_vl", "qwen-max"),
                         ("aliyun_a_vl", "qwen3.8-flash"), ("aliyun_c_vl", "qwen3.8-max-0902")])
    with TestClient(_llm_app(), raise_server_exceptions=False) as client:
        res = client.post("/api/llm/chat", json=_report_request())
    assert res.status_code >= 500
    assert provider.sent == []
    reasons = {p: llm_router._refuse_reason(*p) for p in llm_router.SLOT_MODELS[llm_router.SLOT.CHAT]}
    assert reasons == {("aliyun_b_vl", "qwen3.8-flash"): "paid_denylist",
                       ("aliyun_a_vl", "qwen-max"): "paid_denylist",
                       ("aliyun_a_vl", "qwen3.8-flash"): "paid_denylist",
                       ("aliyun_c_vl", "qwen3.8-max-0902"): "expired"}


def test_text_slots_contain_only_allowlisted_aliyun_pairs_and_no_expired_model():
    for slot in (llm_router.SLOT.CHAT, llm_router.SLOT.SIMPLE_TEXT, llm_router.SLOT.CHART, llm_router.SLOT.MAPPER,
                 llm_router.SLOT.INSIGHTS, llm_router.SLOT.REVIEW, llm_router.SLOT.REASONING,
                 llm_router.SLOT.DECISION):
        chain = llm_router._build_chain(slot)
        aliyun = [p for p in chain if p[0].startswith("aliyun")]
        assert aliyun, (slot, chain)
        # chat 保留 c2 的 A→C kimi 在前、B 白名单兜底; reasoning 只用 A/C kimi(仍有额度); 其余 B 在前
        if slot is llm_router.SLOT.CHAT:
            assert [p for p in aliyun if p[0] == "aliyun_b_vl"], (slot, chain)
        elif slot is not llm_router.SLOT.REASONING:
            assert aliyun[0][0] == "aliyun_b_vl", (slot, chain)
        for pair in aliyun:
            assert llm_router._in_decision_allowlist(pair) or (
                slot in (llm_router.SLOT.CHAT, llm_router.SLOT.INSIGHTS, llm_router.SLOT.REVIEW,
                         llm_router.SLOT.CHART, llm_router.SLOT.MAPPER, llm_router.SLOT.DECISION)
                and pair in (("aliyun_c_vl", "qwen4-35b-a3b"), ("aliyun_b_vl", "qwen4-35b-a3b"))
            ), (slot, pair)
            # 链里允许留着到期样本，但调用时只能因到期被拒。
            assert llm_router._slot_refuse_reason(slot, *pair, datetime.date(2026, 12, 2)) in (None, "expired"), (slot, pair)
    # main 把过期的 C qwen3.8-max-0902 留在名单/顺序表里当「有到期日」的样本(调用时到期闸跳过, 不发请求;
    # 见上面经营报告两条用例的发送序列里都没有它)。这里量: 12-02 名单里被拒的只能是到期(一定会发生: 0902 在其中)。
    today = datetime.date(2026, 12, 2)
    expired = set()
    for account, models in llm_router.DECISION_ALIYUN_ALLOWLIST.items():
        for model in models:
            if model == "decision-model":
                continue  # 工作空间决策模型别名, 不走到期表
            reason = llm_router._refuse_reason(account, model, today=today)
            if model == "glm-5.4":
                assert reason == "choice_only"
                continue
            assert reason in (None, "expired"), (account, model, reason)
            if reason == "expired":
                expired.add((account, model))
    assert ("aliyun_c_vl", "qwen3.8-max-0902") in expired


# ── 问数 / 驾驶舱解读: insights `call_llm` (temperature=0.4) ─────────────────────────────────────

def test_ask_data_insights_kimi_gets_no_unsupported_temperature(prod_1202):
    from smartbi.services.insights import llm_client as insights_llm
    provider = prod_1202(FakeProvider({("aliyun_a_vl", "kimi-k3.1-pro")},
                                      content='{"summary": "本月毛利率下降 2 个百分点"}'))
    out = asyncio.run(insights_llm.call_llm("分析本月毛利", max_tokens=200))
    assert "毛利率" in out
    sends = provider.sent
    assert [(a, m) for a, m, _ in sends] == [
        ("aliyun_b_vl", "qwen4-max"), ("aliyun_b_vl", "deepseek-v4.1-flash-1017"), ("aliyun_b_vl", "kimi-k3.1-pro"),
        ("aliyun_b_vl", "deepseek-v4.1-flash"), ("aliyun_a_vl", "kimi-k3.1-pro")]
    kimi = [body for a, m, body in sends if m == "kimi-k3.1-pro"]
    assert kimi and all("temperature" not in body for body in kimi), kimi
    # 非 kimi 照旧带调用方的 temperature
    assert [body["temperature"] for a, m, body in sends if m == "qwen4-max"] == [0.4]
    _assert_only_allowlisted(provider)


def test_kimi_temperature_rule_keeps_measured_values_only():
    p = llm_router._apply_slot_params
    S = llm_router.SLOT
    assert "temperature" not in p(S.INSIGHTS, "aliyun_b_vl", "kimi-k3.1-pro", {"temperature": 0.4})
    assert p(S.DECISION, "aliyun_c_vl", "kimi-k3.1-pro", {})["temperature"] == 0
    assert p(S.CHAT, "aliyun_a_vl", "kimi-k3.1-pro", {"temperature": 1.0})["temperature"] == 1.0
    assert p(S.INSIGHTS, "aliyun_b_vl", "qwen4-max", {"temperature": 0.4})["temperature"] == 0.4
    # B 已登记为阿里云账号: 关思考照常下发
    assert p(S.CHAT, "aliyun_b_vl", "deepseek-v4.1-flash-1017", {})["enable_thinking"] is False


# ── 一图一分析 / 对话出图: SLOT.CHART ───────────────────────────────────────────────────────────

def _chart_ctx():
    from smartbi.services.insights.chart_insight_service import ChartInsightContext
    return ChartInsightContext(chart_type="BAR", x_dim="product", y_metric="revenue", aggregation="sum",
                               domain="factory", data_pattern="ranking:top-share:65-80:cat-count:4-8",
                               permission_tier="finance_visible", factory_id="F006",
                               series_values=[120.0, 80.0, 40.0], series_labels=["甲", "乙", "丙"])


def test_chart_insight_answers_from_allowlisted_b_when_ac_exhausted(prod_1202):
    from smartbi.services.insights.chart_insight_service import ChartInsightService
    answer = '{"claims": [], "finding": "甲占比最高", "implication": null, "suggestion": null}'
    provider = prod_1202(FakeProvider(UP_1202, content=answer))
    parsed = asyncio.run(ChartInsightService(None, None)._call_llm(_chart_ctx()))
    assert parsed is not None and parsed["finding"] == "甲占比最高"
    assert provider.cloud_sends() == [("aliyun_b_vl", "qwen4-max")]
    _assert_only_allowlisted(provider)


def test_chart_insight_negative_forbidden_chain_gives_no_insight(prod_1202, monkeypatch):
    from smartbi.services.insights import chart_insight_service as cis
    provider = prod_1202(FakeProvider({("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_a_vl", "qwen-max")}))
    monkeypatch.setitem(llm_router.SLOT_MODELS, llm_router.SLOT.CHART,
                        [("aliyun_b_vl", "qwen3.8-flash"), ("aliyun_a_vl", "qwen-max")])
    with pytest.raises(cis._IncompleteChartAnswer):
        asyncio.run(cis.ChartInsightService(None, None)._call_llm(_chart_ctx()))
    assert provider.sent == []


# ── 决策: request_purpose 带写操作目录 ─────────────────────────────────────────────────────────

WRITE_OPTIONS = {"MATERIAL_BATCH_CREATE": "新建原料批次", "SHIPMENT_CREATE": "新建发货单"}


def _purpose(prod_1202, content):
    from ai.matcher.decision import DecisionMatcher
    provider = prod_1202(FakeProvider({("aliyun_b_vl", "qwen4-max")}, content=content))
    out = asyncio.run(DecisionMatcher().request_purpose("帮我看一下今天的产量", "operator", [], WRITE_OPTIONS))
    return out, provider


def test_request_purpose_accepts_fenced_json_from_b_qwen4_max(prod_1202):
    from ai.matcher.decision import RequestPurpose
    out, provider = _purpose(prod_1202, '```json\n{"purpose": "CURRENT"}\n```')
    assert out is RequestPurpose.CURRENT
    assert provider.cloud_sends() == [("aliyun_b_vl", "qwen4-max")]


def test_request_purpose_accepts_null_write_code_on_non_write_purpose(prod_1202):
    from ai.matcher.decision import RequestPurpose
    out, _ = _purpose(prod_1202, '{"purpose": "CONSULTATION", "write_intent_code": null}')
    assert out is RequestPurpose.CONSULTATION


def test_request_purpose_still_rejects_extra_fields_and_prose(prod_1202):
    """阴性对照: 只放宽外层围栏与 null 写码; 多余字段、夹带说明文字照旧判无效(链走完 → None)。"""
    out, provider = _purpose(prod_1202, '{"purpose": "CURRENT", "reason": "用户在查产量"}')
    assert out is None and provider.sent
    out, _ = _purpose(prod_1202, '好的，结果如下：```json\n{"purpose": "CURRENT"}\n```')
    assert out is None


def test_request_purpose_non_write_purpose_with_real_write_code_stays_invalid(prod_1202):
    """阴性对照(放宽边界 a): 只放宽值为 null 的写码; 非写目的带了真写码是自相矛盾, 照旧判无效, 不能变成 CURRENT。"""
    from ai.matcher.decision import parse_request_purpose
    content = '{"purpose": "CURRENT", "write_intent_code": "MATERIAL_BATCH_CREATE"}'
    assert parse_request_purpose(content, WRITE_OPTIONS) is None
    out, provider = _purpose(prod_1202, content)
    assert out is None and provider.sent  # 真入口: 模型被调用了, 每一跳都判无效, 链走完 → None


def test_request_purpose_null_write_code_without_write_catalog_is_not_relaxed():
    """阴性对照(放宽边界 b): 本轮没有写操作目录时, 回 write_intent_code 本身就是多余字段, 按原逻辑判无效。"""
    from ai.matcher.decision import RequestPurpose, parse_request_purpose
    content = '{"purpose": "CONSULTATION", "write_intent_code": null}'
    assert parse_request_purpose(content, None) is None
    assert parse_request_purpose(content) is None
    # 阳性对照: 同一段内容在带写操作目录的轮次照常接受 —— 证明上面的 None 来自「无目录」这一条件
    assert parse_request_purpose(content, WRITE_OPTIONS) is RequestPurpose.CONSULTATION
    assert parse_request_purpose('{"purpose": "CONSULTATION"}', None) is RequestPurpose.CONSULTATION
