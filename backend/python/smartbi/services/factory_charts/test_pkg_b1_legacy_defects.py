from .configured_blacklake_ask import _metric, _production_answer
from .test_blacklake_metric_contract import _rows


def test_legacy_ask_defects_cover_all_stages():
    rows = [row for row in _rows() if row["report_date"].day <= 22]
    question = "上周不良数量有哪些"
    assert _metric(question) == "production"
    answer = _production_answer(rows, question, lambda zh, en, it: zh)
    assert "砍排修油 523 KG" in answer
    assert "其余 2 道工序为 0" in answer
    assert "成品入库 0" not in answer


def test_explicit_finished_scope_is_retained():
    answer = _production_answer(_rows(), "成品入库不良", lambda zh, en, it: zh)
    assert "成品入库不良数量：0 KG" in answer
