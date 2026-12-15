"""Real JWT-protected route calls across two Python processes and a restart."""
import json
import multiprocessing
import os
from contextlib import ExitStack, contextmanager, suppress
from functools import lru_cache
from io import BytesIO

import pytest

from common import smartbi_analysis_cache as storage
from common.ai_output_language import valid_output
from tests.analysis_cache_fixtures import MemoryCache, analysis_cache  # noqa: F401
from tests.analysis_cache_worker import serve
from tests.test_chart_insight_answer_cache import FACTORY, OTHER_FACTORY, PATH, SECRET, headers, payload


@contextmanager
def worker(url, namespace):
    context = multiprocessing.get_context("spawn")
    local, remote = context.Pipe()
    process = context.Process(target=serve, args=(remote, url, namespace, SECRET))
    process.start()
    remote.close()
    try:
        assert local.poll(45), f"worker {process.pid} did not start"
        assert local.recv() == process.pid
        yield local, process.pid
    finally:
        if process.is_alive():
            with suppress(BrokenPipeError, OSError):
                local.send(None)
        process.join(10)
        local.close()
        if process.is_alive():
            process.terminate()
            process.join(5)


def records(n):
    return [{"产品": "甲", "产量": n, "成本": n * 2},
            {"产品": "乙", "产量": n + 10, "成本": n + 30}]


@lru_cache
def workbook(n, title="产量表"):
    from openpyxl import Workbook

    output = BytesIO()
    document = Workbook()
    document.active.title = title
    document.active.append(["产品", "产量"])
    document.active.append(["甲", n])
    document.active.append(["乙", n + 1])
    document.save(output)
    document.close()
    return {"file_bytes": output.getvalue()}


CASES = {
    "chart": ("POST", PATH, lambda n: payload(series_values=[n, 40]), "finding"),
    "factory-analysis": ("POST", "/api/smartbi/financial-dashboard/factory-analysis",
                         lambda n: {"question": "查看生产情况", "year": 2025, "periodType": "year"}, "answer"),
    "factory-ranking": ("POST", "/api/smartbi/financial-dashboard/factory-recommendations",
                        lambda n: {"year": 2025, "use_ai": True, "detail_candidate_ids": []}, "recommendations"),
    "dashboard-json": ("GET", "/api/smartbi/insights/custom?start_date=2025-01-01&end_date=2025-01-31",
                       lambda n: None, "answer"),
    "dashboard-sse": ("GET", "/api/smartbi/insights/custom/stream?start_date=2025-02-01&end_date=2025-02-28",
                      lambda n: None, "answer"),
    "insight-json": ("POST", "/api/insight/generate", lambda n: {"data": records(n)}, "insights"),
    "insight-sse": ("POST", "/api/insight/generate-stream",
                    lambda n: {"data": records(n), "analysisContext": "核对产量和成本"}, "insights"),
    "insight-metrics": ("POST", "/api/insight/analyze-metrics",
                        lambda n: [{"name": "本月", "value": n}, {"name": "上月", "value": n - 5}], "insights"),
    "financial-analysis": ("POST", "/api/smartbi/financial-dashboard/analyze",
                           lambda n: {"chart_type": "line", "analysis_context": f"成本合计 {n} 元"}, "analysis"),
    "cross-sheet-summary": ("POST", "/api/smartbi/cross-sheet-analysis",
                            lambda n: {"upload_ids": [11, 12], "sheet_names": ["生产一部", "生产二部"]}, "aiSummary"),
    "materialized-summary": ("POST", "/api/smartbi/analytics/materialize/11", lambda n: None, "_saved"),
    "synthesis-json": ("POST", "/api/smartbi/synthesis/comprehensive",
                       lambda n: {"question": "看本月生产情况", "start_date": "2025-03-01", "end_date": "2025-03-31"}, "answer"),
    "synthesis-sse": ("POST", "/api/smartbi/synthesis/comprehensive-stream",
                      lambda n: {"question": "看本月生产情况", "start_date": "2025-04-01", "end_date": "2025-04-30"}, "answer"),
    "chat-text-json": ("POST", "/api/chat/general-analysis",
                       lambda n: {"message": f"分析数据 {n} 的变化", "allow_tenant_data_fallback": False}, "answer"),
    "chat-text-sse": ("POST", "/api/chat/general-analysis-stream",
                      lambda n: {"message": f"分析数据 {n} 的变化", "allow_tenant_data_fallback": False}, "answer"),
    "chat-insight-json": ("POST", "/api/chat/general-analysis",
                          lambda n: {"query": "分析数据", "data": records(n), "allow_tenant_data_fallback": False}, "answer"),
    "chat-insight-sse": ("POST", "/api/chat/general-analysis-stream",
                         lambda n: {"query": "如何改进经营", "data": records(n), "allow_tenant_data_fallback": False}, "answer"),
    "drill-down-sse": ("POST", "/api/chat/drill-down-stream",
                       lambda n: {"sheet_id": "11", "dimension": "产品", "data": records(n)}, "answer"),
    "root-cause-sse": ("POST", "/api/chat/root-cause-stream",
                        lambda n: {"sheet_id": "11", "kpi": "产量", "data": records(n)}, "answer"),
    "benchmark-sse": ("POST", "/api/chat/benchmark-stream",
                      lambda n: {"sheet_id": "11", "industry": "food", "metrics": {"产量": n}}, "answer"),
    "multi-dimension-sse": ("POST", "/api/chat/multi-dimension-stream",
                            lambda n: {"sheet_id": "11", "data": records(n)}, "answer"),
    "excel-structure": ("POST", "/api/excel/analyze-structure", workbook, "insights"),
    "excel-smart-analysis": ("POST", "/api/excel/smart-analyze", workbook, "llm_insights"),
    "excel-workbook": ("POST", "/api/excel/analyze-workbook", workbook, "sheetResults"),
    "excel-workbook-sse": ("POST", "/api/excel/analyze-workbook-stream", workbook, "insights"),
    "excel-export-review": ("POST", "/api/excel/export/validate",
                            lambda n: workbook(n, "导出核对"), "review"),
    "excel-export-fix-review": ("POST", "/api/excel/export/validate-fix",
                                lambda n: workbook(n, "导出修复"), "review"),
    "excel-export-batch-review": ("POST", "/api/excel/export/batch/validate",
                                  lambda n: workbook(n, "批量核对"), "review"),
}


def request(worker_handle, method, path, body=None, *, data=100, generation="初次结论", auth=None):
    channel, pid = worker_handle
    if auth is None and path.startswith("/api/smartbi/insights/custom"):
        # Exercise the dashboard's Java-relayed, streaming price-visible path.
        auth = {"X-Internal-Secret": SECRET, "X-Factory-Id": FACTORY,
                "X-User-Role": "finance_manager", "X-User-Id": "42", "X-SmartBI-Price-View": "true"}
    channel.send((method, path, auth if auth is not None else headers(), body, data, generation))
    assert channel.poll(45), f"{pid} timed out on {path}"
    status, raw, calls, saved = channel.recv()
    return status, raw, calls, saved


def analysis_response(case, worker_handle, data=100, *, generation="初次结论"):
    method, path, body, normalized = CASES[case]
    status, raw, calls, saved = request(worker_handle, method, path, body(data), data=data, generation=generation)
    assert status == 200, (case, status, raw)
    if case == "dashboard-sse":
        frames = [json.loads(line.removeprefix("data: ")) for line in raw.splitlines() if line.startswith("data: ")]
        result = next((entry for entry in frames if entry["type"] == "done"), None)
        assert result, (case, frames)
        result["answer"] = "".join(entry["text"] for entry in frames if entry["type"] == "delta")
    elif case.endswith("-sse"):
        frames = [frame.splitlines() for frame in raw.strip().split("\n\n")]
        final = next((lines[1][6:] for lines in frames if lines[0] == "event: done"), None)
        assert final, (case, frames)
        result = json.loads(final)
        if case == "excel-workbook-sse":
            sheet = next(json.loads(lines[1][6:]) for lines in frames if lines[0] == "event: sheet")
            result["insights"] = sheet["result"]["insights"]
    else:
        result = json.loads(raw)
    if case in {"chart", "factory-analysis", "factory-ranking"}:
        assert result["success"] and result["data"], (case, result)
        result = result["data"]
    if case.startswith("excel-export-"):
        review = result.get("validation") or (result.get("validation_results") or [{}])[0]
        result["review"] = review.get("llm_review")
    if case == "excel-export-fix-review":
        assert len(result["cacheTokens"]) == 2
        result["cacheToken"] = result["cacheTokens"][-1]
        result["review"] = result["fix_log"]
    if normalized == "_saved":
        result["_saved"] = saved
    assert result.get("success", True) and result.get(normalized), (case, result)
    assert isinstance(result.get("cacheHit"), bool) and result.get("cacheToken"), (case, result)
    return result, calls, result[normalized]


def downvote(case, target, answer):
    if case == "chart":
        path = "/api/smartbi/insight/feedback"
        body = {"input_hash": answer["input_hash"], "vote": "down", "factory_id": FACTORY,
                "cache_token": answer["cacheToken"]}
    else:
        path = "/api/smartbi/analysis-feedback"
        body = {"cache_token": answer["cacheToken"]}
    status, raw, calls, _ = request(target, "POST", path, body)
    assert status == 200 and json.loads(raw)["success"] and calls == 0, (case, status, raw)


@pytest.mark.timeout(180)
async def test_route_across_workers_restart_and_negative_feedback(analysis_cache):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("set SMARTBI_TEST_ANALYSIS_REDIS_URL to a private Redis for process evidence")
    url = os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"]
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}

    initial = {}
    failures = []
    with ExitStack() as stack:
        secondary = stack.enter_context(worker(url, namespace))
        with worker(url, namespace) as primary:
            initial_pid = primary[1]
            assert initial_pid != secondary[1]
            for case in CASES:
                try:
                    answer, first, content = analysis_response(case, primary)
                    # Grounded chat plans then drafts. Exports first detect structure;
                    # the repair route also reviews and suggests fixes.
                    expected_calls = {
                        "factory-analysis": 2,  # scope, then chart selection; both reused on warm requests
                        "chat-insight-sse": 2,
                        "excel-export-review": 2,
                        "excel-export-fix-review": 3,
                        "excel-export-batch-review": 2,
                    }.get(case, 1)
                    assert first == expected_calls and answer["cacheHit"] is False, (case, first)
                    refreshed, refresh, same = analysis_response(case, primary)
                    alternate, alternate_calls, another = analysis_response(case, secondary)
                    assert refreshed["cacheHit"] and alternate["cacheHit"] and same == content == another
                    assert refresh == alternate_calls == 0
                    initial[case] = (answer, content, first, refresh, alternate_calls)
                except (AssertionError, KeyError) as error:
                    failures.append(f"{case} before restart: {error}")
            if "insight-json" in initial:
                status, raw, calls, _ = request(
                    secondary, "POST", "/api/insight/generate-stream", {"data": records(100)},
                )
                frames = [frame.splitlines() for frame in raw.strip().split("\n\n")]
                final = next(json.loads(line[1][6:]) for line in frames if line[0] == "event: done")
                assert status == 200 and calls == 0 and final["cacheHit"]
                assert final["cacheToken"] == initial["insight-json"][0]["cacheToken"]
        restarted = stack.enter_context(worker(url, namespace))
        assert restarted[1] not in {initial_pid, secondary[1]}
        for case, (answer, content, first, refresh, alternate_calls) in initial.items():
            try:
                reused, restart_calls, after_restart = analysis_response(case, restarted)
                assert reused["cacheHit"] and after_restart == content and restart_calls == 0
                changed, changed_calls, _ = analysis_response(case, restarted, 101)
                assert not changed["cacheHit"] and changed_calls == first, (case, changed, changed_calls)
                downvote(case, secondary, answer)
                regenerated, bad_calls, after_vote = analysis_response(case, restarted, generation="更新结论")
                assert not regenerated["cacheHit"] and bad_calls == 1
                assert regenerated["cacheToken"] != answer["cacheToken"] and after_vote != content, (case, after_vote)
                final, model_calls, new_content = analysis_response(case, secondary)
                assert final["cacheHit"] and model_calls == 0 and new_content == after_vote
                print("ANALYSIS_CALLS", json.dumps({
                    "entry": case, "first": first, "refresh": refresh, "other_worker": alternate_calls,
                    "restarted_worker": restart_calls, "changed": changed_calls, "downvote_then_other_worker": bad_calls,
                    "refresh_after_regeneration": model_calls, "workers": [initial_pid, secondary[1], restarted[1]],
                }))
            except (AssertionError, KeyError) as error:
                failures.append(f"{case} after restart: {error}")
    assert not failures, "\n".join(failures)
    assert len(initial) == len(CASES)


@pytest.mark.timeout(150)
async def test_chart_language_entries_survive_api_worker_restart(analysis_cache):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("set SMARTBI_TEST_ANALYSIS_REDIS_URL to a private Redis for process evidence")
    url = os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"]
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    languages = ("zh-CN", "en-US", "it-IT")
    first = {}

    def chart(worker_handle, language):
        status, raw, calls, _ = request(
            worker_handle, "POST", PATH, payload(),
            auth={**headers(), "Accept-Language": language},
        )
        assert status == 200
        result = json.loads(raw)["data"]
        assert result["source"] == "llm", result
        return result, calls

    with worker(url, namespace) as primary:
        for language in languages:
            result, calls = chart(primary, language)
            assert calls == 1 and result["cacheHit"] is False
            first[language] = result
    assert len({result["finding"] for result in first.values()}) == 3
    assert len({result["cacheToken"] for result in first.values()}) == 3

    with worker(url, namespace) as restarted:
        assert primary[1] != restarted[1]
        for language in languages:
            result, calls = chart(restarted, language)
            assert calls == 0 and result == {**first[language], "cacheHit": True}
            print(f"LOCALE_RESTART language={language} first=1 restart=0 pids={primary[1]},{restarted[1]}")


@pytest.mark.timeout(150)
async def test_review_2055_factory_and_synthesis_use_locale_and_reuse_results(analysis_cache):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        for case in ("factory-analysis", "synthesis-json", "synthesis-sse"):
            method, path, build, _ = CASES[case]
            body = build(100)
            if case == "synthesis-sse":
                body["question"] += "（综合说明）"
            answers = {}
            for locale in ("zh-CN", "en-US", "it-IT"):
                auth = {**headers(), "Accept-Language": locale}
                for index, count in enumerate((2 if case == "factory-analysis" else 1, 0)):
                    status, raw, calls, _ = request(handle, method, path, body, auth=auth, generation="review-locale")
                    assert status == 200 and calls == count, (case, locale, index, status, calls, raw)
                    if case == "synthesis-sse":
                        frames = [frame.splitlines() for frame in raw.strip().split("\n\n")]
                        result = next(json.loads(frame[1][6:]) for frame in frames if frame[0] == "event: done")
                        chunks = "".join(json.loads(frame[1][6:]) for frame in frames if frame[0] == "event: chunk")
                        assert chunks == result["answer"]
                    else:
                        result = json.loads(raw)
                        if case == "factory-analysis":
                            result = result["data"]
                            assert result["facts"][0]["value"] == 100
                    answer = result["answer"]
                    assert "100" in answer and valid_output(answer, locale), (case, locale, answer)
                    assert result["cacheHit"] is bool(index), (case, locale, result)
                    if index == 0:
                        answers[locale] = answer
                    else:
                        assert answer == answers[locale]
            assert len(set(answers.values())) == 3

        for _ in range(2):
            method, path, build, _ = CASES["synthesis-json"]
            body = {**build(100), "question": "错误语种阴性对照"}
            status, raw, calls, _ = request(handle, method, path, body,
                auth={**headers(), "Accept-Language": "it-IT"}, generation="review-invalid-language")
            result = json.loads(raw)
            assert status == 200 and calls == 1 and result["cacheHit"] is False
            assert result["source"] == "deterministic_fallback" and "Non è disponibile" in result["answer"]


async def test_review_2055_r2_blacklake_localizes_rule_answers(analysis_cache):
    """B130-R3: a configured Blacklake factory is answered from the real Blacklake catalogue by the decision model, never from native/upload data."""
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    method, path, build, _ = CASES["factory-analysis"]
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        # The daily question is answered from the decision model's pick over the real configured-Blacklake
        # catalogue (generic renderer wording); the yield / defect questions run with the model unavailable
        # and keep the keyword fallback's localized wording.
        model_daily = {"zh-CN": "2025-01-01为100kg", "en-US": "2025-01-01: 100 kg", "it-IT": "2025-01-01: 100 kg"}
        for locale, daily, reading, limit, unavailable in (
            ("zh-CN", "成品入库每日良品量", "100.00 kg", "黑湖快照读取失败，请重试",
             "黑湖没有可用于回答本问题的报工数据"),
            ("en-US", "Daily figures", "100.00 kg",
             "Could not read the Blacklake snapshot", "has no production records that can answer this question"),
            ("it-IT", "Dati giornalieri", "100,00 kg",
             "Impossibile leggere lo snapshot di Blacklake", "non dispone di registrazioni di produzione"),
        ):
            auth = headers() if locale == "zh-CN" else {**headers(), "Accept-Language": locale}
            for question, expected_answer, expected_status in (
                ("成品入库每日良品量趋势", daily, "answered"),
                # Yield now reads the cost source; this worker's stub pool has no cost reader, so the read fails honestly.
                ("出成率是多少？", limit, "unavailable"),
                ("成品入库每日不良数量趋势", unavailable, "unavailable"),
            ):
                body = {**build(100), "question": question}
                status, raw, calls, _ = request(handle, method, path, body, auth=auth, generation="review-r2-blacklake")
                # The decision model is consulted exactly twice (period, then chart) for the one question it answers;
                # the fallback questions never reach it.
                assert status == 200 and calls == (2 if expected_answer == daily else 0), (locale, question, status, calls, raw)
                result = json.loads(raw)["data"]
                assert result["plannerMode"]["mode"] == ("ai" if expected_answer == daily else "rule")
                assert result["status"] == expected_status
                answer = result["answer"]
                assert expected_answer in answer and valid_output(answer, locale), (locale, question, answer)
                if expected_answer == daily:
                    assert result["sourceLabel"] == "黑湖" and result["recommendations"][0]["source"].startswith("blacklake-production"), result
                    assert "2025" in answer and model_daily[locale] in answer
                    assert (result["facts"][0]["value"], result["facts"][0]["unit"]) == (100, "kg")
                    # Blacklake candidate only: the native probe source (999) never reaches the catalogue or the answer.
                    assert [item["id"] for item in result["recommendations"]] == ["blacklake-good"], result["recommendations"]
                    assert "999" not in answer and "native-probe" not in raw
                else:
                    assert result["facts"] == []


@pytest.mark.parametrize("locale, source_label, message", [
    ("zh-CN", "生产来源待核实", "暂时无法核实本厂生产数据来源，请重试"),
    ("en-US", "Production source unverified", "Could not verify this factory's production source"),
    ("it-IT", "Fonte di produzione da verificare", "non è possibile verificare la fonte dei dati di produzione"),
])
async def test_blacklake_source_probe_failure_localizes_unavailable(analysis_cache, locale, source_label, message):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    method, path, build, _ = CASES["factory-analysis"]
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        status, raw, calls, _ = request(
            handle, method, path, {**build(100), "question": "成品入库每日良品量趋势"},
            auth={**headers(), "Accept-Language": locale}, generation="review-r2-blacklake-source-unavailable",
        )
    assert status == 200 and calls == 0, raw
    result = json.loads(raw)["data"]
    assert result["status"] == "unavailable" and result["sourceLabel"] == source_label
    assert message in result["answer"] and valid_output(result["answer"], locale)
    assert result["facts"] == [] and result["recommendations"] == []


async def test_review_2055_r2_factory_preserves_daily_series(analysis_cache):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    method, path, build, _ = CASES["factory-analysis"]
    body = {**build(100), "question": "查看每日生产趋势"}
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        for locale, day_one, day_two in (
            ("zh-CN", "2025-01-01为100件", "2025-01-02为90件"),
            ("en-US", "2025-01-01: 100 pieces", "2025-01-02: 90 pieces"),
            ("it-IT", "2025-01-01: 100 pezzi", "2025-01-02: 90 pezzi"),
        ):
            auth = {**headers(), "Accept-Language": locale}
            first_answer = None
            for cached, expected_calls in ((False, 2), (True, 0)):
                status, raw, calls, _ = request(handle, method, path, body, auth=auth, generation="review-r2-daily")
                assert status == 200 and calls == expected_calls, (locale, status, calls, raw)
                result = json.loads(raw)["data"]
                assert result["cacheHit"] is cached and result["facts"][0]["value"] == 190
                answer = result["answer"]
                assert day_one in answer and day_two in answer and "190" in answer, (locale, answer)
                assert valid_output(answer, locale)
                if cached:
                    assert answer == first_answer
                first_answer = answer


@pytest.mark.parametrize("case", ["synthesis-json", "synthesis-sse"])
async def test_review_2055_r2_synthesis_caches_only_completed_text(analysis_cache, case):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    method, path, build, _ = CASES[case]
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        for locale, expected_answer in (
            ("zh-CN", "营业收入为100元。"),
            ("en-US", "The revenue is 100 CNY."),
            ("it-IT", "Il fatturato è di 100 CNY."),
        ):
            auth = headers() if locale == "zh-CN" else {**headers(), "Accept-Language": locale}
            body = {**build(100), "question": f"核对生产情况（{case}）"}
            token = None
            for generation, expected_calls, cached in (
                ("review-r2-synthesis-length", 1, False),
                ("review-r2-synthesis-filter", 1, False),
                ("review-r2-synthesis-missing", 1, False),
                ("review-r2-synthesis-complete", 1, False),
                ("review-r2-synthesis-complete", 0, True),
            ):
                status, raw, calls, _ = request(handle, method, path, body, auth=auth, generation=generation)
                assert status == 200 and calls == expected_calls, (locale, generation, status, calls, raw)
                if case == "synthesis-sse":
                    frames = [frame.splitlines() for frame in raw.strip().split("\n\n")]
                    result = next(json.loads(frame[1][6:]) for frame in frames if frame[0] == "event: done")
                    assert result["answer"] == "".join(
                        json.loads(frame[1][6:]) for frame in frames if frame[0] == "event: chunk"
                    )
                else:
                    result = json.loads(raw)
                assert result["cacheHit"] is cached
                if generation != "review-r2-synthesis-complete":
                    assert result["source"] == "deterministic_fallback" and not result.get("cacheToken"), (
                        locale, generation, result["answer"], result["source"], result.get("cacheToken"),
                    )
                    assert "后续说明" not in result["answer"]
                else:
                    assert result["source"] == ("cache" if cached else "llm")
                    assert result["answer"] == expected_answer
                    assert result["cacheToken"]
                    if cached:
                        assert result["cacheToken"] == token
                    token = result["cacheToken"]


@pytest.mark.parametrize("case", ["synthesis-json", "synthesis-sse"])
@pytest.mark.parametrize("guard", ["calendar", "cutoff"])
async def test_review_2064_synthesis_dates_at_http_entry(analysis_cache, case, guard):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    method, path, _, _ = CASES[case]
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        def fetch(body, auth, statement, mode="current"):
            status, raw, calls, _ = request(
                handle, method, path, body, auth=auth, generation=f"review-postdeploy-date-{mode}|{statement}",
            )
            assert status == 200, raw
            if case == "synthesis-json":
                return json.loads(raw), calls
            frames = [frame.splitlines() for frame in raw.strip().split("\n\n")]
            result = next(json.loads(frame[1][6:]) for frame in frames if frame[0] == "event: done")
            assert result["answer"] == "".join(
                json.loads(frame[1][6:]) for frame in frames if frame[0] == "event: chunk"
            )
            return result, calls

        examples = {
            "calendar": [
                ("it-IT", ("Controllare entro il 31/11/2026.", "Controllare entro il 31 novembre 2026."),
                 "Il periodo di analisi termina il 31/10/2026."),
                ("en-US", ("Review the records by Nov. 31, 2026.",),
                 "The reporting period ends on Oct. 31, 2026."),
                ("zh-CN", ("实际数据统计截至2月29日。",), "实际数据统计截至2月28日。"),
            ],
            "cutoff": [
                ("it-IT", ("Il periodo di analisi termina il 30 novembre 2026.",),
                 "Il periodo di analisi termina il 31 ott. 2026. Il periodo precedente termina il 30 set. 2026. "
                 "Controllare i registri entro il 30 novembre 2026."),
                ("en-US", ("The reporting period ends on November 30, 2026.",),
                 "The reporting period ends on 31 Oct. 2026. The previous analysis period ended on 30 Sep. 2026. "
                 "Review the records by November 30, 2026."),
                ("zh-CN", ("实际数据统计截至2026年11月30日。",),
                 "实际数据统计截至10月31日。上期数据截至9月30日。建议在11月30日核对记录。"),
            ],
        }
        for locale, invalid_statements, valid_statement in examples[guard]:
            start, end = ("2026-02-01", "2026-02-28") if (locale, guard) == ("zh-CN", "calendar") else (
                "2026-10-01", "2026-10-31",
            )
            body = {"question": "综合分析所选窗口的生产情况，说明主要变化。", "start_date": start, "end_date": end}
            auth = headers() if locale == "zh-CN" else {**headers(), "Accept-Language": locale}
            old_tokens = set()
            if (locale, guard) == ("it-IT", "calendar"):
                for version, stale in zip(("legacy-v1", "legacy-v2"), reversed(invalid_statements)):
                    old, calls = fetch(body, auth, valid_statement, mode=version)
                    assert calls == 1 and old["source"] == "llm" and valid_statement in old["answer"]
                    old_tokens.add(old["cacheToken"])
                    old_digest = old["cacheToken"].split(".")[0].encode()
                    entries = await analysis_cache.hgetall(namespace["_VALUES"])
                    old_field, = [field for field in entries if field.endswith(b":" + old_digest)]
                    record = json.loads(entries[old_field])
                    record["value"]["answer"] = stale
                    await analysis_cache.hset(namespace["_VALUES"], old_field, json.dumps(record))
            for invalid in invalid_statements:
                result, calls = fetch(body, auth, invalid)
                assert invalid not in result["answer"], (locale, result["answer"])
                assert calls == 1 and result["source"] == "deterministic_fallback"
                assert result["cacheHit"] is False and not result.get("cacheToken")
            result, calls = fetch(body, auth, valid_statement)
            assert calls == 1 and result["source"] == "llm" and result["cacheHit"] is False
            assert valid_statement in result["answer"] and valid_output(result["answer"], locale)
            assert result.get("cacheToken") and result["cacheToken"] not in old_tokens
            cached, calls = fetch(body, auth, valid_statement)
            assert calls == 0 and cached["source"] == "cache" and cached["cacheHit"] is True
            assert (cached["answer"], cached["cacheToken"]) == (result["answer"], result["cacheToken"])

            if (locale, guard) == ("it-IT", "cutoff"):
                other_auth = {**headers(factory=OTHER_FACTORY), "Accept-Language": locale}
                status, _, calls, _ = request(handle, method, path, {**body, "factory_id": FACTORY}, auth=other_auth)
                assert status == 403 and calls == 0
                other, calls = fetch(body, other_auth, valid_statement)
                assert calls == 1 and other["cacheHit"] is False and other.get("cacheToken")
                assert other["cacheToken"] != cached["cacheToken"]


@pytest.mark.parametrize("case", ["synthesis-json", "synthesis-sse"])
@pytest.mark.parametrize(("locale", "narrative"), [
    ("en-US", "The reporting period ends on June 30, 2026. Review the records in July. "
     "40 CNY is the verified revenue for this period."),
    ("it-IT", "Il periodo di analisi termina il 30 giugno 2026. Controlla i registri in luglio. "
     "40 CNY è il fatturato verificato per questo periodo."),
], ids=["english", "italian"])
async def test_review_2064_r2_month_sentence_does_not_block_reuse(analysis_cache, case, locale, narrative):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    method, path, _, _ = CASES[case]
    body = {"question": "综合分析所选窗口的生产情况，说明主要变化。",
            "start_date": "2026-06-01", "end_date": "2026-06-30"}
    auth = {**headers(), "Accept-Language": locale}
    token = None
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        for source, expected_calls in (("llm", 1), ("cache", 0)):
            status, raw, calls, _ = request(
                handle, method, path, body, data=40, auth=auth, generation=f"review-2064-r2-verbatim|{narrative}",
            )
            assert status == 200
            if case == "synthesis-sse":
                frames = [frame.splitlines() for frame in raw.strip().split("\n\n")]
                result = next(json.loads(frame[1][6:]) for frame in frames if frame[0] == "event: done")
                assert result["answer"] == "".join(
                    json.loads(frame[1][6:]) for frame in frames if frame[0] == "event: chunk"
                )
            else:
                result = json.loads(raw)
            assert result["source"] == source, (case, locale, result["source"], result["answer"])
            assert result["answer"] == narrative and calls == expected_calls
            assert result["cacheHit"] is (source == "cache") and result.get("cacheToken")
            if source == "cache":
                assert result["cacheToken"] == token
            token = result["cacheToken"]


@pytest.mark.parametrize("case", ["synthesis-json", "synthesis-sse"])
@pytest.mark.parametrize(("locale", "narrative"), [
    ("en-US", "Revenue in Mar. 40 CNY is the verified figure for this period."),
    ("it-IT", "Il fatturato a mar. 40 EUR è il dato verificato per questo periodo."),
], ids=["english", "italian"])
async def test_month_abbreviation_amount_is_not_replaced_at_http_entry(analysis_cache, case, locale, narrative):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    method, path, _, _ = CASES[case]
    body = {"question": "综合分析所选窗口的生产情况，说明主要变化。",
            "start_date": "2026-06-01", "end_date": "2026-06-30"}
    auth = {**headers(), "Accept-Language": locale}
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        status, raw, calls, _ = request(
            handle, method, path, body, data=40, auth=auth, generation=f"review-2064-r2-verbatim|{narrative}",
        )
    assert status == 200 and calls == 1
    if case == "synthesis-sse":
        frames = [frame.splitlines() for frame in raw.strip().split("\n\n")]
        result = next(json.loads(frame[1][6:]) for frame in frames if frame[0] == "event: done")
    else:
        result = json.loads(raw)
    assert result["source"] == "llm" and result["answer"] == narrative, result


@pytest.mark.timeout(120)
async def test_review_2055_internal_dashboard_without_role_uses_its_own_locale_cache(analysis_cache):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        for case in ("dashboard-json", "dashboard-sse"):
            method, path, _, _ = CASES[case]
            for factory, role in ((FACTORY, "finance_manager"), (FACTORY, None), (OTHER_FACTORY, None)):
                auth = {"X-Internal-Secret": SECRET, "X-Factory-Id": factory,
                        "Accept-Language": "it-IT", "X-SmartBI-Price-View": "true"}
                if role:
                    auth.update({"X-User-Role": role, "X-User-Id": "42"})
                expected = "Il fatturato è di 100 CNY." if role else "Controlla gli ordini nei negozi."
                for index, count in enumerate((1, 0)):
                    status, raw, calls, _ = request(handle, method, path, auth=auth, generation="review-locale")
                    assert status == 200 and calls == count, (case, factory, role, index, status, calls, raw)
                    if case == "dashboard-sse":
                        frames = [json.loads(line[6:]) for line in raw.splitlines() if line.startswith("data: ")]
                        result = next(frame for frame in frames if frame["type"] == "done")
                        answer = "".join(frame["text"] for frame in frames if frame["type"] == "delta")
                    else:
                        result = json.loads(raw)
                        answer = result["answer"]
                    assert result["cacheHit"] is bool(index) and answer == expected


async def test_review_2055_llm_http_stream_only_signals_normal_completion(analysis_cache):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("requires private Redis for process evidence")
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    with worker(os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"], namespace) as handle:
        for generation in ("provider-complete", "provider-length", "provider-filter", "provider-missing"):
            status, raw, calls, _ = request(handle, "POST", "/api/llm/chat-stream",
                {"messages": [{"role": "user", "content": "fixture"}]},
                auth={"X-Internal-Secret": SECRET, "X-Factory-Id": FACTORY}, generation=generation)
            assert status == 200 and calls == 1, raw
            events = [json.loads(line[6:]) for line in raw.splitlines()
                      if line.startswith("data: ") and line != "data: [DONE]"]
            assert any(event["type"] == "delta" for event in events)
            assert [event.get("finish_reason") for event in events if event["type"] == "complete"] == (
                ["stop"] if generation == "provider-complete" else [])


async def test_feedback_tokens_are_tenant_role_and_revision_bound(analysis_cache):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("set SMARTBI_TEST_ANALYSIS_REDIS_URL to a private Redis for process evidence")
    url = os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"]
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    with worker(url, namespace) as handle:
        result, _, _ = analysis_response("financial-analysis", handle)
        path = "/api/smartbi/analysis-feedback"
        body = {"cache_token": result["cacheToken"]}
        for auth in (headers(factory=OTHER_FACTORY), headers(role="warehouse_worker")):
            assert request(handle, "POST", path, body, auth=auth)[0] == 404
        assert analysis_response("financial-analysis", handle)[1] == 0
        downvote("financial-analysis", handle, result)
        assert analysis_response("financial-analysis", handle)[1] == 1
        assert request(handle, "POST", path, body)[0] == 404
        assert analysis_response("financial-analysis", handle)[1] == 0


@pytest.mark.timeout(180)
async def test_partial_upstream_stream_never_enters_analysis_cache(analysis_cache):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("set SMARTBI_TEST_ANALYSIS_REDIS_URL to a private Redis for streaming evidence")
    url = os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"]
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    with worker(url, namespace) as handle:
        for case in ("chat-insight-sse", "drill-down-sse", "dashboard-sse", "insight-sse"):
            method, path, body, _ = CASES[case]
            for failure in ("provider-timeout", "provider-error", "provider-eof", "provider-length"):
                status, partial, calls, _ = request(handle, method, path, body(100), generation=failure)
                assert status == 200 and calls > 0 and failure in partial, (case, failure, partial)
                assert '"cacheToken"' not in partial and '"cacheHit": false' in partial, (case, failure, partial)
            fresh, calls, content = analysis_response(case, handle, generation="provider-complete")
            assert calls == 1 and not fresh["cacheHit"], (case, calls)
            warm, calls, reused = analysis_response(case, handle, generation="provider-complete")
            assert calls == 0 and warm["cacheHit"] and reused == content, (case, calls)


@pytest.mark.parametrize("case", ["dashboard-json", "dashboard-sse", "chat-text-json", "chat-text-sse",
                                  "chart", "chat-insight-json"])
async def test_model_stop_is_cached(analysis_cache, case):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("set SMARTBI_TEST_ANALYSIS_REDIS_URL to a private Redis for route evidence")
    url = os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"]
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    with worker(url, namespace) as handle:
        fresh, calls, content = analysis_response(case, handle, generation="provider-complete")
        assert calls == 1 and not fresh["cacheHit"]
        warm, calls, reused = analysis_response(case, handle)
        assert calls == 0 and warm["cacheHit"] and reused == content
        assert warm["cacheToken"] == fresh["cacheToken"]


@pytest.mark.parametrize("case,generation", [
    (case, generation)
    for generation in ("provider-length", "provider-missing", "provider-filter", "provider-timeout")
    for case in ("dashboard-json", "dashboard-sse", "chat-text-json", "chat-text-sse", "chart", "chat-insight-json")
    if generation != "provider-timeout" or case.startswith("dashboard-")
])
async def test_incomplete_model_answer_is_regenerated(analysis_cache, case, generation):
    if isinstance(analysis_cache, MemoryCache):
        pytest.skip("set SMARTBI_TEST_ANALYSIS_REDIS_URL to a private Redis for route evidence")
    url = os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"]
    namespace = {name: getattr(storage, name) for name in ("_VALUES", "_INDEX", "_SEQUENCE", "_REVOKED")}
    method, path, body, _ = CASES[case]
    with worker(url, namespace) as handle:
        for attempt in range(2):
            status, raw, calls, _ = request(handle, method, path, body(100), generation=generation)
            assert status == 200 and calls == (0 if case == "chart" and attempt else 1), (case, calls, raw)
            if case == "dashboard-sse":
                frames = [json.loads(line[6:]) for line in raw.splitlines() if line.startswith("data: ")]
                reply = next(frame for frame in frames if frame["type"] == "done")
                assert reply["incomplete"] and "AI 分析未完整生成" in raw
            elif case == "chat-text-sse":
                reply = next(json.loads(frame.splitlines()[1][6:]) for frame in raw.strip().split("\n\n")
                             if frame.startswith("event: done\n"))
                assert reply["incomplete"] and "AI 分析未完整生成" in reply["answer"]
            elif case == "chart":
                reply = json.loads(raw)
                assert reply["data"] is None and reply["code"] == "RESULT_UNAVAILABLE"
                assert "cacheHit" not in reply and "cacheToken" not in reply
                continue
            elif case == "chat-insight-json":
                reply = json.loads(raw)
                assert all(item.get("source") != "llm" for item in reply["insights"])
                assert generation not in reply["answer"]
            else:
                reply = json.loads(raw)
                if case == "dashboard-json":
                    assert reply["source"] == "degraded"
                else:
                    assert reply["warning"] == "AI 分析未完整生成，请重试。"
                if generation != "provider-timeout":
                    assert generation in reply["answer"] and "AI 分析未完整生成" in reply["answer"]
            assert reply["cacheHit"] is False and not reply.get("cacheToken"), reply

        if case == "chart":
            recovered = {**body(100), "data_version": "recovery-snapshot"}
            status, raw, calls, _ = request(handle, method, path, recovered, generation="provider-complete")
            assert status == 200 and calls == 1 and json.loads(raw)["data"]["source"] == "llm"
            return
        _, calls, _ = analysis_response(case, handle, generation="provider-complete")
        assert calls == 1
