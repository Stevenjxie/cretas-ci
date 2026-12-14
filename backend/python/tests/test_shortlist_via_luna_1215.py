"""SHORTLIST-LUNA-1215 (B750): 粗选先问 Luna 的选项题; 粗选没成时不拿错候选去选。

12-15 02:31–02:33 线上: 意大利语 5 条全部 ``decision shortlist failed: All providers exhausted`` (粗选走的 decision
槽里只有阿里云型号, 额度全用完), 候选只剩只懂中文的向量召回, Luna 的分布里根本没有生产类 ⇒ 答成无关选项 / 无关报表。

真入口 /api/ai/intent/match + 真 Orchestrator + 真 DecisionMatcher.shortlist; 只在路由器边界替换
(Luna 选项题 ``call_decision_choice_batch`` / 原 decision 槽 ``call_chain``)。
"""
import asyncio
import json
import os
import time
from types import SimpleNamespace

import httpx
import pytest
from fastapi import FastAPI, Request

from ai import api, registry, shortlist_health
from ai.config import AIConfig
from ai.db import IntentSnapshot
from ai.matcher import decision as decision_module
from ai.matcher.decision import DecisionMatcher
from ai.orchestrator import Orchestrator
from ai.replies import reply_text
from common import llm_router

FACTORY = "FOOD_0000_001"
COUNT = "PRODUCTION_BATCH_COUNT_QUERY"
IT = "Quanti lotti sono stati prodotti in ottobre?"
ZH = "十月一共生产了多少批"


def _row(i, code, name, factory_id=None):
    return {"id": str(i), "intent_code": code, "intent_name": name, "description": name + "的说明",
            "intent_category": "QUERY", "business_type": "FACTORY", "is_active": True,
            "sensitivity_level": "LOW", "factory_id": factory_id}


FILLER = [_row(i, f"FILLER_{i:03d}", f"其他功能{i}") for i in range(209)]
ROWS = [*FILLER, _row(900, COUNT, "生产批次数量"), _row(901, "OTHER_FACTORY_ONLY", "别厂功能", "F_OTHER")]
VISIBLE = {r["intent_code"] for r in ROWS if r["factory_id"] is None}
VEC = ["FILLER_001", "FILLER_002", "FILLER_003"]      # 中文向量按字面凑的候选: 没有生产类


class Matcher(DecisionMatcher):
    """粗选用真的; 细选取候选里概率最高的 —— 候选里没有生产类就选不到。"""

    def __init__(self):
        super().__init__(timeout_s=2.0)
        self.seen = None

    async def choose(self, query, role, options, history=None, special_options=False):
        self.seen = [o["intent_code"] for o in options]
        return {c: (0.9 if c == COUNT else 0.01) for c in self.seen}


class Vec:
    async def match(self, *args, **kwargs):
        return [SimpleNamespace(intentCode=c, confidence=0.5) for c in VEC]


class Empty:
    async def match(self, *args, **kwargs):
        return []


class Router:
    """路由器边界: Luna 选项题与原 decision 槽各自成 / 败, 并记下发出去的东西。"""

    def __init__(self, luna="ok", chain="fail"):
        self.luna, self.chain = luna, chain
        self.batches, self.chain_calls = [], 0

    async def batch(self, messages, choices, *, timeout=6.0, pair=None):
        self.batches.append((messages, choices))
        if self.luna != "ok":
            raise llm_router.LLMChainExhausted("decision_choice", ["openai/gpt-6-luna: http 400"])
        out = {}
        for name, options in choices.items():
            codes = [c for c, _d in options]
            hot = {COUNT: 0.45, "FILLER_000": 0.2, "FILLER_001": 0.2}
            out[name] = {c: hot.get(c, 0.0) for c in codes}
        return out

    async def call_chain(self, slot, payload, **kwargs):
        self.chain_calls += 1
        if self.chain != "ok":
            raise llm_router.LLMChainExhausted("decision", ["aliyun_b_vl/qwen4-max: quota_skip"])
        return {"choices": [{"message": {"content": json.dumps({"candidates": [COUNT, "FILLER_007"]})}}]}


@pytest.fixture
def wired(monkeypatch, egress_as_factory_request):
    registry.set_registry(registry.RegistrySnapshot())
    monkeypatch.setattr(api, "get_current_snapshot", lambda: IntentSnapshot(rows=ROWS))
    yield
    registry.set_registry(registry.RegistrySnapshot())


def turn(monkeypatch, caplog, router, locale=None, query=None):
    monkeypatch.setattr(llm_router, "decision_choice_available", lambda: router.luna != "off")
    monkeypatch.setattr(llm_router, "call_decision_choice_batch", router.batch)
    monkeypatch.setattr(llm_router, "call_chain", router.call_chain)
    matcher = Matcher()
    app = FastAPI()
    app.include_router(api.router)
    app.state.ai_orchestrator = Orchestrator(
        semantic_matcher=Empty(), classifier_matcher=Empty(), llm_matcher=Empty(),
        candidate_retriever=Vec(), decision_matcher=matcher,
        config=AIConfig(decision_business_types="FACTORY", decision_auto_threshold=0.7, decision_fallback="legacy"))

    @app.middleware("http")
    async def local_auth(request: Request, call_next):
        request.state.auth_method = "internal"
        request.state.factory_id = FACTORY
        return await call_next(request)

    async def run():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://local") as client:
            body = {"query": query or (IT if locale else ZH), "factoryId": FACTORY, "businessType": "FACTORY",
                    "role": "factory_super_admin", "userId": "1"}
            with caplog.at_level("INFO", logger="ai.api"):
                response = await client.post("/api/ai/intent/match", json=body,
                                             headers={"Accept-Language": locale} if locale else {})
            result = response.json()
            assert response.status_code == 200 and result["success"], result
            return result["data"]

    data = asyncio.run(run())
    lines = [r.getMessage() for r in caplog.records if r.getMessage().startswith("intent_decision_result ")]
    assert len(lines) == 1
    return data, matcher, lines[0]


@pytest.mark.usefixtures("wired")
def test_italian_batch_count_question_gets_the_production_candidate_from_the_luna_shortlist(monkeypatch, caplog):
    router = Router(luna="ok")
    data, matcher, line = turn(monkeypatch, caplog, router, "it-IT")
    assert COUNT in matcher.seen and data["bestMatch"]["intentCode"] == COUNT
    assert line.endswith(" shortlist=ok") and router.chain_calls == 0      # Luna 答了就不再问原来的槽
    assert len(router.batches) == 1
    messages, questions = router.batches[0]
    # 一题放不下整个目录 ⇒ 分成每题不超过上限的几题, 一次请求发出
    assert len(questions) == 2 and all(len(q) <= decision_module.SHORTLIST_CHOICE_CHUNK for q in questions.values())
    sent = [c for q in questions.values() for c, _d in q]
    # 只放调用者看得到的目录: 别厂的意图不出现, 也没有重复 / 遗漏
    assert sorted(sent) == sorted(VISIBLE) and "OTHER_FACTORY_ONLY" not in sent
    # 外发只有意图码、名称、说明 + 原话
    assert dict(questions["shortlist1"] + questions["shortlist2"])[COUNT].startswith("生产批次数量")
    assert IT in messages[-1]["content"] and FACTORY not in json.dumps(messages, ensure_ascii=False)


@pytest.mark.usefixtures("wired")
def test_when_luna_cannot_shortlist_the_old_slot_still_answers(monkeypatch, caplog):
    router = Router(luna="fail", chain="ok")
    data, matcher, line = turn(monkeypatch, caplog, router, "it-IT")
    assert len(router.batches) == 1 and router.chain_calls == 1
    assert COUNT in matcher.seen and data["bestMatch"]["intentCode"] == COUNT
    assert line.endswith(" shortlist=ok")


@pytest.mark.usefixtures("wired")
@pytest.mark.parametrize("luna", ["fail", "off"])
def test_failed_shortlist_in_an_uncovered_language_says_so_instead_of_choosing(monkeypatch, caplog, luna):
    router = Router(luna=luna, chain="fail")
    data, matcher, line = turn(monkeypatch, caplog, router, "it-IT")
    assert router.chain_calls == 1 and len(router.batches) == (1 if luna == "fail" else 0)
    assert matcher.seen is None                                             # 没拿向量凑的候选去选
    assert data["bestMatch"] is None and not data.get("topCandidates")
    assert data["conversationMessage"] == reply_text("shortlistUnavailable", "it-IT")
    assert data["timingMs"]["shortlistFailedNoRecall"] == 1
    assert " final=NONE " in line and line.endswith(" shortlist=failed")


@pytest.mark.usefixtures("wired")
def test_failed_shortlist_in_chinese_keeps_the_vector_candidates(monkeypatch, caplog):
    router = Router(luna="fail", chain="fail")
    data, matcher, line = turn(monkeypatch, caplog, router)
    assert matcher.seen == VEC                                              # 向量懂中文: 候选照用
    assert "shortlistFailedNoRecall" not in data["timingMs"]
    assert data.get("conversationMessage") != reply_text("shortlistUnavailable", "zh-CN")
    assert line.endswith(" shortlist=failed")


def test_every_question_keeps_its_leaders_and_the_rest_fill_by_probability(monkeypatch):
    """两题的概率不能直接比: 每题头两名必进, 其余按概率补足。"""
    rows = [_row(i, f"C{i:03d}", f"功能{i}") for i in range(300)]

    async def batch(messages, choices, *, timeout=6.0, pair=None):
        first, second = (dict.fromkeys((c for c, _d in q), 0.0) for q in choices.values())
        for i, c in enumerate(list(first)[:10]):
            first[c] = 0.09 - i * 0.001                                     # 这一题概率都高
        for i, c in enumerate(list(second)[:3]):
            second[c] = 0.02 - i * 0.001                                    # 这一题概率都低
        return {"shortlist1": first, "shortlist2": second}

    monkeypatch.setattr(llm_router, "decision_choice_available", lambda: True)
    monkeypatch.setattr(llm_router, "call_decision_choice_batch", batch)
    got = asyncio.run(DecisionMatcher(timeout_s=2.0)._shortlist_native("q", None, rows))
    assert len(got) == 8 and len(set(got)) == 8
    assert {"C001", "C003"} <= set(got)                                     # 第二题 (C001, C003, ...) 的头两名在
    assert got[:6] == ["C000", "C002", "C004", "C006", "C008", "C010"]      # 其余按概率


def test_the_reply_exists_in_each_language_and_is_not_the_generic_one():
    texts = {loc: reply_text("shortlistUnavailable", loc) for loc in ("zh-CN", "it-IT", "en-US")}
    assert len(set(texts.values())) == 3
    assert all(texts[loc] != reply_text("none", loc) for loc in texts)


# ───────────────────────── 健康检查: 三态 + 告警真的写出去 ─────────────────────────

def _log(tmp_path, now, entries):
    stamp = time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(now - 60))
    body = "".join(f"{stamp},000 - ai.api - INFO - [-] - intent_decision_result corr=x final=EXECUTE why=-{tail}\n"
                   for tail in entries)
    path = tmp_path / "python-prod.log"
    path.write_text(body, encoding="utf-8")
    os.utime(path, (now - 30, now - 30))                                    # 日志刚被写过
    return str(path)


def _alerts(tmp_path):
    path = tmp_path / shortlist_health.ALERT_FILE
    return path.read_text(encoding="utf-8").splitlines() if path.exists() else []


def test_health_check_three_states_reach_the_alert_file(tmp_path):
    now = time.time()
    assert "alert" in shortlist_health.ALERT_FILE                           # alert-digest 按文件名自动发现
    ok = _log(tmp_path, now, [" shortlist=ok"] * 5 + [" shortlist=failed"] + [" shortlist=skipped"] * 9)
    assert shortlist_health.check(ok, str(tmp_path), now) == 0 and _alerts(tmp_path) == []
    # 没有粗选的时段: 仪器在、且为空 ⇒ 不喊
    idle = _log(tmp_path, now, [" shortlist=skipped"] * 4)
    assert shortlist_health.check(idle, str(tmp_path), now) == 0 and _alerts(tmp_path) == []
    down = _log(tmp_path, now, [" shortlist=failed"] * 4 + [" shortlist=ok"] * 2)
    assert shortlist_health.check(down, str(tmp_path), now) == 1
    assert len(_alerts(tmp_path)) == 1 and _alerts(tmp_path)[0].startswith("AI SHORTLIST DOWN ")
    assert shortlist_health.check(down, str(tmp_path), now + 600) == 1 and len(_alerts(tmp_path)) == 1   # 不刷屏
    later = now + 3700
    down = _log(tmp_path, later, [" shortlist=failed"] * 4)
    assert shortlist_health.check(down, str(tmp_path), later) == 1 and len(_alerts(tmp_path)) == 2       # 持续则重喊
    ok = _log(tmp_path, later, [" shortlist=ok"] * 5)
    assert shortlist_health.check(ok, str(tmp_path), later) == 0
    assert _alerts(tmp_path)[-1].startswith("AI SHORTLIST RECOVERED ")


@pytest.mark.parametrize("kind, reason", [("missing_log", "log_unreadable"), ("field_missing", "field_missing"),
                                          ("stale_log", "log_stale"), ("bad_timestamps", "timestamp_unparsed")])
def test_health_check_not_measured_is_rc_2_and_alerts(tmp_path, kind, reason):
    """「窗口里 0 行」只有在日志是新的、且没有决策流量时才算空闲; 日志挪走了 / 时间戳格式变了都是没量到。"""
    now = time.time()
    if kind == "missing_log":
        log = str(tmp_path / "nope.log")
    elif kind == "field_missing":
        log = _log(tmp_path, now, [""] * 3)
    elif kind == "stale_log":
        log = _log(tmp_path, now - 7200, [" shortlist=ok"] * 3)            # 两小时前写的, 之后再没动过
    else:
        log = _log(tmp_path, now, [" shortlist=failed"] * 5)
        text = open(log, encoding="utf-8").read()
        with open(log, "w", encoding="utf-8") as f:                         # 时间戳换成认不出的格式
            f.write("".join("15/12/2026 02:33:05 " + ln[24:] + "\n" for ln in text.splitlines()))
        os.utime(log, (now - 30, now - 30))
    assert shortlist_health.check(log, str(tmp_path), now) == 2
    lines = _alerts(tmp_path)
    assert len(lines) == 1 and lines[0].startswith("AI SHORTLIST NOT MEASURED ")
    assert reason in lines[0]


def test_health_check_fresh_log_without_decision_traffic_is_idle(tmp_path):
    now = time.time()
    path = tmp_path / "python-prod.log"
    path.write_text("2026-12-15 02:00:00,000 - httpx - INFO - something else\n", encoding="utf-8")
    os.utime(path, (now - 30, now - 30))
    assert shortlist_health.check(str(path), str(tmp_path), now) == 0 and _alerts(tmp_path) == []


def test_health_check_that_cannot_write_its_alert_is_rc_2(tmp_path):
    now = time.time()
    down = _log(tmp_path, now, [" shortlist=failed"] * 4)
    assert shortlist_health.check(down, str(tmp_path / "no-such-dir"), now) == 2


def test_health_check_cli_exit_code_is_the_state(tmp_path):
    assert shortlist_health._main(["--check", "--log", str(tmp_path / "nope.log"), "--dir", str(tmp_path)]) == 2
    assert shortlist_health._main([]) == 2
