"""候选重排路 (2026-10-04): 向量 Top-N → 微调重排 → 前 K, 取代 LLM 粗选; 失败 / 带历史退回粗选。

每条「走了重排」都配一条「没走 / 退回」的对照。
"""
import asyncio
from dataclasses import replace

import pytest
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from ai import api, registry
from ai.config import AIConfig
from ai.db import IntentSnapshot
from ai.dto import CandidateIntentDto, MatchMethod
from ai.matcher.candidates import BlendRetriever, DESC_SQL
from ai.matcher.rerank import RerankClient
from ai.orchestrator import Orchestrator

ROWS = [
    {"id": str(i), "intent_code": c, "intent_name": n, "description": d, "keywords": None,
     "intent_category": "QUERY", "is_active": True}
    for i, (c, n, d) in enumerate([
        ("MATERIAL_LOW_STOCK_ALERT", "低库存预警", "库存低于安全线的原料"),
        ("MATERIAL_BATCH_CREATE", "原料入库", "新到原料登记入库"),
        ("CLOCK_OUT", "下班打卡", "员工下班签退"),
        ("ORDER_TODAY", "今日订单", "今天的订单"),
    ])
]
# 守候选来源 (重排 / 粗选); 假决策器只有旧 choose, 组合退路另测 (test_ai_decision_fallback_combo.py)
CFG = AIConfig(decision_business_types="FACTORY", decision_auto_threshold=0.7, decision_fallback="legacy")
CFG_RERANK = replace(CFG, decision_candidates="rerank", rerank_pool_k=50, rerank_top_k=2)


class FakeBlend(BlendRetriever):
    """isinstance(BlendRetriever) 才会走重排路; 记录调用时要的 top_k。"""

    def __init__(self, order):
        super().__init__(pool=None)
        self.order, self.calls = order, []

    async def match(self, query, factoryId, businessType, top_k=None, *, eligible_codes=None, ranking_trace=None):
        self.calls.append(top_k)
        return [CandidateIntentDto(intentCode=c, confidence=0.5, matchMethod=MatchMethod.SEMANTIC) for c in self.order]


class FakeRerank:
    def __init__(self, scores):
        self.scores_out, self.calls = scores, []

    async def scores(self, query, documents):
        self.calls.append(documents)
        return self.scores_out


class FakeDecision:
    def __init__(self):
        self.short_calls, self.seen = 0, None

    async def shortlist(self, query, role, visible, history=None):
        self.short_calls += 1
        return ["ORDER_TODAY"]

    async def choose(self, query, role, options, history=None, special_options=False):
        self.seen = [o["intent_code"] for o in options]
        return {self.seen[0]: 0.95, **{c: 0.01 for c in self.seen[1:]}}


class Empty:
    async def match(self, *a, **k):
        return []


class VectorPool:
    def __init__(self, rows):
        self.rows = rows

    def acquire(self):
        return self

    async def __aenter__(self):
        return self

    async def __aexit__(self, *args):
        pass

    async def fetch(self, sql, *args):
        return self.rows if sql == DESC_SQL else []


class ReadDecision(FakeDecision):
    async def request_purpose(self, query, role, history, *, write_options):
        return None


def _read_entry(monkeypatch, rows, modes, cfg, rerank, decision, query, **body):
    async def embedding(_query):
        return [1.0]

    monkeypatch.setattr("ai.matcher.candidates.get_embedding_cached", embedding)
    monkeypatch.setattr(api, "get_current_snapshot", lambda: IntentSnapshot(rows=rows))
    app = FastAPI()
    app.include_router(api.router)
    app.state.ai_orchestrator = _orch(BlendRetriever(VectorPool(rows)), rerank, cfg=cfg, dec=decision)

    @app.middleware("http")
    async def internal_request(request: Request, call_next):
        request.state.auth_method = "internal"
        request.state.factory_id = "F006"
        return await call_next(request)

    response = TestClient(app).post("/api/ai/intent/match", json={
        "factoryId": "F006", "businessType": "FACTORY", "userId": "7", "role": "hr_admin",
        "mode": "READ", "query": query, "readCandidateModes": modes, **body,
    })
    assert response.status_code == 200, response.text
    return response.json()["data"]


def _orch(retriever, rerank, cfg=CFG_RERANK, dec=None):
    return Orchestrator(semantic_matcher=Empty(), classifier_matcher=Empty(), llm_matcher=Empty(),
                        decision_matcher=dec or FakeDecision(), candidate_retriever=retriever, config=cfg,
                        rerank_client=rerank)


def _run(orch, query="盐快没了", history=None):
    return asyncio.run(orch.match(query=query, factoryId="F006", businessType="FACTORY", userId="u",
                                  role="warehouse_worker", visible_intents=ROWS, history=history or [],
                                  min_confidence=0.7, enable_llm=True))


@pytest.fixture(autouse=True)
def _empty_registry():
    registry.set_registry(registry.RegistrySnapshot())
    yield
    registry.set_registry(registry.RegistrySnapshot())


VEC = ["MATERIAL_BATCH_CREATE", "CLOCK_OUT", "MATERIAL_LOW_STOCK_ALERT", "ORDER_TODAY"]


def test_rerank_path_orders_candidates_and_skips_the_llm_shortlist():
    ret, rr, dec = FakeBlend(VEC), FakeRerank([0.1, 0.0, 0.9, 0.2]), FakeDecision()
    res = _run(_orch(ret, rr, dec=dec))
    assert ret.calls == [50]                                   # 向量取 50 个
    assert dec.short_calls == 0                                # 没调 LLM 粗选
    assert dec.seen == ["MATERIAL_LOW_STOCK_ALERT", "ORDER_TODAY"]   # 重排后前 2
    assert res.timingMs.get("rerankOk") == 1
    assert rr.calls[0][2].startswith("低库存预警：")            # 文档 = intent_text, 与训练同格式


def test_rerank_failure_falls_back_to_the_llm_shortlist():
    ret, rr, dec = FakeBlend(VEC), FakeRerank(None), FakeDecision()
    res = _run(_orch(ret, rr, dec=dec))
    assert dec.short_calls == 1
    assert res.timingMs.get("rerankFallback") == 1
    assert "rerankOk" not in res.timingMs
    assert dec.seen[0] == "ORDER_TODAY"                        # 粗选结果排在前面 (旧路)


def test_turns_with_history_keep_the_llm_shortlist():
    ret, rr, dec = FakeBlend(VEC), FakeRerank([0.1, 0.0, 0.9, 0.2]), FakeDecision()
    res = _run(_orch(ret, rr, dec=dec), query="好了",
               history=[{"role": "user", "content": "开始包装工序"}, {"role": "assistant", "content": "已开始"}])
    assert rr.calls == [] and dec.short_calls == 1
    assert res.timingMs.get("rerankSkippedHistory") == 1


def test_default_mode_never_calls_the_reranker():
    ret, rr, dec = FakeBlend(VEC), FakeRerank([0.1, 0.0, 0.9, 0.2]), FakeDecision()
    res = _run(_orch(ret, rr, cfg=CFG, dec=dec))
    assert rr.calls == [] and dec.short_calls == 1
    assert ret.calls == [None]                                 # 旧路: 用构造时的 top_k
    assert "rerankOk" not in res.timingMs and "rerankFallback" not in res.timingMs


@pytest.mark.parametrize("rerank_enabled", [True, False], ids=["rerank-pool", "shortlist-fill"])
def test_read_entry_filters_before_vector_cutoff_and_reports_ranks(monkeypatch, rerank_enabled):
    target = "REPORT_INVENTORY"
    hint = "ORDER_TODAY"
    write_codes = [f"TEST_WRITE_{i}" for i in range(58)]
    codes = [*write_codes, hint, target]
    rows = [
        {"id": str(i), "intent_code": code, "intent_name": code, "description": code,
         "tool_name": code.lower(), "business_type": "FACTORY", "is_active": True,
         "config_version": 1, "required_permission": "inventory:read_write", "similarity": 1 - i / 100}
        for i, code in enumerate(codes)
    ]
    modes = {
        f"{i}:1:{code}:{code.lower()}": "WRITE" if code in write_codes else "READ"
        for i, code in enumerate(codes)
    }

    cfg = CFG_RERANK if rerank_enabled else CFG
    rr, dec = FakeRerank([0.1, 0.9]), ReadDecision()
    data = _read_entry(monkeypatch, rows, modes, cfg, rr, dec, "库存汇总", phraseCandidateCodes=[hint])
    assert dec.seen == [hint, target]
    trace = data["decisionTrace"]
    assert trace["readEligibility"] == {"before": 60, "after": 2}
    ranking, = trace["candidateRetrieval"]
    vector = ranking["rerankVector" if rerank_enabled else "shortlistVector"]
    assert vector["beforeEligibilityCodes"].index(target) + 1 == 60
    assert vector["eligibleCount"] == 2
    assert vector["limit"] == (50 if rerank_enabled else 20)
    assert vector["poolCodes"] == [hint, target]
    if rerank_enabled:
        assert ranking["rerank"] == {"scoredCount": 2, "limit": 2, "boundary": {"code": hint, "score": 0.1}}
        assert ranking["beforePromptMergeCodes"] == [target, hint]
    else:
        assert ranking["beforePromptMergeCodes"] == [hint, target]
    assert ranking["afterPromptMergeCodes"] == [hint, target]
    attempt, = trace["decisionAttempts"]
    assert attempt["candidateCodes"] == dec.seen
    assert attempt["choice"] == hint


@pytest.mark.parametrize(("query", "target", "nearby", "outside"), [
    ("今天生产了几批", "PRODUCTION_BATCH_COUNT_QUERY", "REPORT_PRODUCTION", "ORDER_LIST"),
    ("查一下员工小王在哪个车间", "HR_EMPLOYEE_WORK_LOCATION_QUERY", "ATTENDANCE_HISTORY", "BUSINESS_LINK_QUERY"),
], ids=["batch-count", "work-location"])
def test_read_entry_keeps_the_vector_window_when_it_can_fill_the_rerank_cutoff(
    monkeypatch, query, target, nearby, outside,
):
    codes = ["UNKNOWN", target, nearby, *[f"WRITE_{i}" for i in range(47)], outside]
    rows = [
        {"id": str(i), "intent_code": code, "intent_name": code, "description": code,
         "tool_name": code.lower(), "business_type": "FACTORY", "is_active": True,
         "config_version": 1, "required_permission": "factory:read_write", "similarity": 1 - i / 100}
        for i, code in enumerate(codes)
    ]
    modes = {f"{i}:1:{code}:{code.lower()}": "WRITE" if code.startswith("WRITE_") else "READ"
             for i, code in enumerate(codes) if code != "UNKNOWN"}

    class RecordedRerank(FakeRerank):
        async def scores(self, query, documents):
            self.calls.append(documents)
            by_code = {target: 0.8, nearby: 0.7, outside: 0.9}
            return [by_code[doc.split("：", 1)[0]] for doc in documents]

    rr, dec = RecordedRerank(None), ReadDecision()
    data = _read_entry(monkeypatch, rows, modes, CFG_RERANK, rr, dec, query)
    assert dec.seen == [target, nearby]
    assert data["bestMatch"]["intentCode"] == target
    ranking, = data["decisionTrace"]["candidateRetrieval"]
    assert ranking["rerankVector"]["beforeEligibilityCodes"][50] == outside
    assert ranking["rerankVector"]["eligibleCount"] == 3
    assert ranking["rerankVector"]["poolCodes"] == [target, nearby]
    assert ranking["rerank"]["scoredCount"] == 2
    assert len(rr.calls) == 1


def test_read_entry_only_refills_empty_rerank_slots_behind_the_vector_window(monkeypatch):
    inside = [f"INSIDE_{i}" for i in range(6)]
    outside = [f"OUTSIDE_{i}" for i in range(44)]
    codes = [*inside, *[f"WRITE_{i}" for i in range(44)], *outside]
    rows = [
        {"id": str(i), "intent_code": code, "intent_name": code, "description": code,
         "tool_name": code.lower(), "business_type": "FACTORY", "is_active": True,
         "config_version": 1, "required_permission": "factory:read_write", "similarity": 1 - i / 100}
        for i, code in enumerate(codes)
    ]
    modes = {f"{i}:1:{code}:{code.lower()}": "WRITE" if code.startswith("WRITE_") else "READ"
             for i, code in enumerate(codes)}

    class RecordedRerank(FakeRerank):
        async def scores(self, query, documents):
            self.calls.append([doc.split("：", 1)[0] for doc in documents])
            scores = {**{code: i / 100 for i, code in enumerate(inside)},
                      **{code: 0.5 + i / 100 for i, code in enumerate(outside)}}
            return [scores[code] for code in self.calls[-1]]

    rr, dec = RecordedRerank(None), ReadDecision()
    cfg = replace(CFG_RERANK, rerank_top_k=10)
    data = _read_entry(monkeypatch, rows, modes, cfg, rr, dec, "查看经营情况")

    assert rr.calls == [[*inside, *outside[:4]]]
    assert dec.seen == [*reversed(inside), *reversed(outside[:4])]
    assert data["bestMatch"]["intentCode"] == inside[-1]
    ranking, = data["decisionTrace"]["candidateRetrieval"]
    assert ranking["rerankVector"]["eligibleCount"] == 50
    assert ranking["rerankVector"]["poolCodes"] == rr.calls[0]
    assert ranking["rerank"]["scoredCount"] == 10


# ---------------- RerankClient ----------------

class _Resp:
    def __init__(self, status, payload):
        self.status_code, self._p = status, payload

    def json(self):
        return self._p


def _patch_client(monkeypatch, resp=None, exc=None, seen=None):
    class _C:
        def __init__(self, timeout):
            seen.append(("timeout", timeout)) if seen is not None else None

        async def __aenter__(self):
            return self

        async def __aexit__(self, *a):
            return False

        async def post(self, url, json, headers):
            if seen is not None:
                seen.append(("post", url, headers.get("X-Rerank-Key"), len(json["documents"])))
            if exc:
                raise exc
            return resp

    monkeypatch.setattr("ai.matcher.rerank.httpx.AsyncClient", _C)


def test_client_returns_scores_in_document_order(monkeypatch):
    seen = []
    _patch_client(monkeypatch, _Resp(200, {"scores": [0.2, 0.7]}), seen=seen)
    out = asyncio.run(RerankClient("http://127.0.0.1:18190/rerank", "k", 0.5).scores("q", ["a", "b"]))
    assert out == [0.2, 0.7]
    assert ("post", "http://127.0.0.1:18190/rerank", "k", 2) in seen and ("timeout", 0.5) in seen


@pytest.mark.parametrize("resp,exc", [
    (_Resp(401, {"detail": "bad key"}), None),
    (_Resp(200, {"scores": [0.2]}), None),          # 条数不符
    (_Resp(200, {"oops": 1}), None),
    (None, TimeoutError("read timeout")),
])
def test_client_failures_return_none(monkeypatch, resp, exc):
    _patch_client(monkeypatch, resp, exc)
    assert asyncio.run(RerankClient("u", "k").scores("q", ["a", "b"])) is None
