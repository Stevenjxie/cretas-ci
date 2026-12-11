from .configured_blacklake_ask import _metric, _production_answer
from .test_blacklake_metric_contract import _rows
from . import blacklake_production
from . import conversation
from types import SimpleNamespace
from datetime import datetime, timezone


def test_legacy_ask_defects_cover_all_stages():
    rows = [row for row in _rows() if row["report_date"].day <= 22]
    question = "上周不良数量有哪些"
    # B130 / B130-R2: _metric is the keyword FALLBACK; answer() consults it only after the model gave no decision
    # (test_blacklake_route_language_contract.py proves the model is asked first).
    assert _metric(question) == "production"
    answer = _production_answer(rows, question, lambda zh, en, it: zh)
    assert "砍排修油 523 KG" in answer
    assert "其余 2 道工序为 0" in answer
    assert "成品入库 0" not in answer


def test_legacy_ask_states_zero_defects_for_all_reported_stages():
    rows = [{**row, "defect_qty": 0} for row in _rows()]
    question = "上周不良有哪些"
    answer = _production_answer(rows, question, lambda zh, en, it: zh)
    assert answer == "有报工记录的 3 道工序均未记录到不良。"
    assert _production_answer([], question, lambda zh, en, it: zh) is None


def test_explicit_finished_scope_is_retained():
    answer = _production_answer(_rows(), "成品入库不良", lambda zh, en, it: zh)
    assert "成品入库不良数量：0 KG" in answer


def test_zero_defect_rate_findings_report_count_without_extrema_or_suggestions():
    rows = [{**row, "defect_qty": 0} for row in _rows()]
    dataset = blacklake_production.dataset_for(SimpleNamespace(
        collected_at=datetime(2026, 11, 27, tzinfo=timezone.utc), stale=False), rows)
    charts, _ = blacklake_production.build(dataset)
    rates = [chart for chart in charts if ".defect_rate@" in chart["id"]]
    assert rates
    for chart in rates:
        count_unit = "天" if chart["id"].startswith("finished.") else "个点"
        assert chart["findings"]["attention"] == [
            f'{chart["metric"]}全部为 0（共 {len(chart["tableData"])} {count_unit}）'
        ]
        assert not chart["findings"].get("suggestions")
    positive = blacklake_production.dataset_for(SimpleNamespace(
        collected_at=datetime(2026, 11, 27, tzinfo=timezone.utc), stale=False), _rows())
    charts, _ = blacklake_production.build(positive)
    assert any(
        "最高为" in line and "最低为" in line
        for chart in charts if ".defect_rate@" in chart["id"]
        for line in chart["findings"]["attention"]
    )


def test_snapshot_cross_stage_candidate_exposes_defects_and_zero_stages():
    rows = [row for row in _rows() if row['report_date'].day <= 22]
    dataset = blacklake_production.dataset_for(SimpleNamespace(
        collected_at=datetime(2026, 11, 27, tzinfo=timezone.utc), stale=False), rows)
    charts, _ = blacklake_production.build(dataset)
    chart = next(item for item in charts if item['id'].startswith('process.defects@KG'))
    facts = conversation.facts_for([chart])
    answer = conversation.render_answer('上周不良有哪些', [chart], facts, [])
    assert '砍排修油不良数量为523KG' in answer
    assert '不良数量为零的其余工序为2道' in answer
    assert '全部工序' in conversation.semantic_catalog([chart])[0]['metric']
