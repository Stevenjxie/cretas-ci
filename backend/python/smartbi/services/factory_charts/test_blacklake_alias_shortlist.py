"""B130-R4: zh/en/it questions keep the right Blacklake chart through the 60 -> 40 shortlist cut."""
import pandas as pd
import pytest

from . import blacklake_alias, blacklake_production, conversation
from .engine import Dataset
from .planner_catalog import catalog_limit, shortlist

_UNITS = ["KG", "盒", "件", "袋", "箱", "瓶", "桶"]
_QUESTIONS = {
    "process.good": [
        "分切工序良品多少",
        "How much good output did the slicing process produce?",
        "Quanta produzione conforme ha avuto il processo di taglio?",
    ],
    "process.defects": [
        "各工序不良数量是多少",
        "How many defects did each process have?",
        "Quanti pezzi non conforme ha ogni processo?",
    ],
    "finished.defect_rate": [
        "成品入库不良率趋势",
        "Show the finished goods defect rate trend",
        "Mostra il tasso di difettosità giornaliero del prodotto finito",
    ],
}


def _catalog():
    rows = [(f"2026-11-{day}", "A", "甲", process, unit, 10.0 + day, 1.0)
            for unit in _UNITS for day in (18, 19) for process in ("成品入库", "分切", "包装")]
    frame = pd.DataFrame(rows, columns=["日期", "产品编码", "产品", "工序", "单位", "良品数", "不良数"])
    candidates, _ = blacklake_production.build(Dataset(frame, "blacklake-production · fixture"))
    return conversation.semantic_catalog(candidates)


def _shortlisted(question, catalog):
    # Ties fall back to catalogue order, so the worst case for a route is the end of the catalogue.
    limit = catalog_limit(conversation.MAX_PLANNER_CATALOG)
    assert len(catalog) > limit, "the catalogue must be large enough to trigger the cut"
    return [item["id"].split("@")[0] for item in shortlist(question, catalog, set(), limit)]


@pytest.mark.parametrize("route,question", [(r, q) for r, qs in _QUESTIONS.items() for q in qs])
def test_route_survives_the_shortlist_cut_in_three_languages(route, question):
    catalog = _catalog()
    expected = sum(item["id"].split("@")[0] == route for item in catalog)
    assert expected == len(_UNITS)
    for ordered in (catalog, catalog[::-1]):
        # Every unit variant of the route must survive, not just one of them.
        assert _shortlisted(question, ordered).count(route) == expected


def test_aliases_are_en_it_text_on_every_production_candidate_kind():
    catalog = _catalog()
    assert {item["id"].split("@")[0] for item in catalog} <= set(blacklake_alias.ALIASES)
    assert all(" / " in item["metric"] for item in catalog)
