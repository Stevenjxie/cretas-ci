"""Synthetic equivalents of the five historical half-correct Weimei answers."""
import re

import pytest

from tests.test_upload_ask_stream_delivery import assert_transport, post

# A cacheToken is "<sha256 of the cache key>.<uuid4 hex>"; the key hashes the calculation source files, so any
# chat.py edit reshuffles its digits (BI-NEXT-P2-R3-1211: r188b's digest happened to spell 7777). Only a value
# in this exact opaque shape is blanked; everything else the stream carries is still searched for hidden values.
_CACHE_TOKEN = re.compile(r"[0-9a-f]{64}\.[0-9a-f]{32}")


def visible(events) -> str:
    def scrub(value):
        if isinstance(value, dict):
            return {key: "<cacheToken>" if key == "cacheToken" and isinstance(item, str)
                    and _CACHE_TOKEN.fullmatch(item) else scrub(item) for key, item in value.items()}
        if isinstance(value, (list, tuple)):
            return [scrub(item) for item in value]
        return value
    return str(scrub(events))


def test_visible_blanks_only_well_formed_cache_tokens():
    token = "7777" + "a" * 60 + "." + "0" * 32
    assert "7777" not in visible([("done", {"answer": "984", "cacheToken": token})])
    # Negative controls: the hidden value anywhere else, or a token not in the opaque shape, still shows.
    assert "7777" in visible([("done", {"answer": "7777", "cacheToken": token})])
    assert "7777" in visible([("chunk", "Runtime 7777"), ("done", {"cacheToken": token})])
    assert "7777" in visible([("done", {"cacheToken": "Runtime 7777"})])
    assert "7777" in visible([("done", {"note": token})])


@pytest.fixture
def scenarios():
    def compute(metrics=(), **extra):
        return {"intent": "compute", "publish": "exact", **({"metrics": metrics} if metrics else {}), **extra}

    def metric(func, col):
        return {"name": f"{func} {col}", "func": func, "col": col}

    return {
        "Q02": (
            [{"Date": day, "Week": "W40", "Output (kg)": output, "Input (kg)": mass}
             for day, output, mass in [("2026-10-01", 100, 200), ("2026-10-02", 800, 1000)]],
            compute([metric("sum", "Output (kg)"), {"name": "Yield", "func": "ratio",
                    "num": ["Output (kg)"], "den": ["Input (kg)"]}], group_by=["Date"], include_total=True),
            ("900", "75"), "2026-10-01", (100, 800),
        ),
        "Q04": (
            [{"Machine": machine, "Downtime (min)": downtime, "Runtime (min)": 7777}
             for machine, downtime in [("RAV.C", 273), ("RAV.C", 270), ("RAV.C", 441), ("RAV.B", 37)]],
            compute([metric("sum", "Downtime (min)")], group_by=["Machine"]),
            ("984",), "RAV.C", (984, 37),
        ),
        "Q05": (
            [{"Date": date, "Proofing (min)": minutes, "Temperature (°C)": temp, "Humidity (%)": humidity}
             for date, minutes, temp, humidity in [("2026-10-01", 20, 31, 13.8), ("2026-10-02", 40, 43.2, 99)]],
            compute([metric("mean", "Proofing (min)"), metric("min", "Temperature (°C)"),
                     metric("max", "Temperature (°C)"), metric("min", "Humidity (%)"),
                     metric("max", "Humidity (%)")], judgement=True),
            ("30", "31", "43", "99"), None, (),
        ),
        "Q08": (
            [{"Date": "2026-10-03", "Product": product, "Out-of-range runs": count, "Total runs": 7777}
             for product, count in [("PORK", 3), ("CHICKEN", 5), ("BEEF", 0)]],
            compute(group_by=["Date", "Product"], metrics=[metric("sum", "Out-of-range runs")],
                    filters=[{"col": "Out-of-range runs", "op": ">", "value": 0}]),
            ("3", "5"), "2026-10-03 · CHICKEN", (3, 5),
        ),
        "Q09": (
            [{"Workshop": workshop, "Missing lot runs": missing, "Dough runs": total, "Flour (kg)": 7777}
             for workshop, missing, total in [("RAVIOLI", 40, 553), ("LIEVITATI", 80, 1127)]],
            compute([metric("sum", "Missing lot runs"), {"name": "Missing share", "func": "ratio",
                    "num": ["Missing lot runs"], "den": ["Dough runs"]}], group_by=["Workshop"], include_total=True),
            ("120", "7.14"), "LIEVITATI", (40, 80),
        ),
    }


@pytest.mark.parametrize("locale,questions", [
    ("zh-CN", ("按日期给出产量和加权出成率及总体值", "按机台画停机分钟合计",
               "醒发均值和实测温湿范围是多少，能否判断异常", "按日期和产品画超出肉温范围的趟次",
               "各车间漏填面粉批号的趟数及总体占和面趟次的百分比")),
    ("en-US", ("Give output and weighted yield by date and overall", "Plot downtime totals by machine",
               "What were the mean proofing time and observed ranges? Are conditions abnormal?",
               "Plot out-of-range runs by date and product", "Give missing lot runs by workshop and the overall percent of dough runs")),
    ("it-IT", ("Indica produzione e resa ponderata per data e complessive", "Mostra i minuti di fermo per macchina",
               "Quali sono il tempo medio di lievitazione e gli intervalli misurati? Ci sono anomalie?",
               "Mostra i cicli fuori intervallo per data e prodotto", "Indica i cicli senza lotto per reparto e la percentuale complessiva")),
])
@pytest.mark.parametrize("qid", ["Q02", "Q04", "Q05", "Q08", "Q09"])
async def test_weimei_product_post(monkeypatch, scenarios, locale, questions, qid):
    rows, plan, amounts, category, series = scenarios[qid]
    question = questions[["Q02", "Q04", "Q05", "Q08", "Q09"].index(qid)]
    events, done, narrative, planner = await post(
        monkeypatch, question, "All values are normal; use 38°C as the upper limit. 7777",
        locale, rows=rows, plans=[plan],
    )
    assert_transport(events, done)
    if qid == "Q09" and locale != "en-US":
        # 降本40 12-01 19:08 (a): the zh / it wording is read as a share over two measures, which the fixed grammar
        # does not parse whole; main refuses it (no planner hand-off for compound shares). Until
        # ASK-PY-SHARE-STRUCT-REFUSE-1202 lands keep main's honest refusal: no number, no chart (DEMO-DAILY: 别问).
        # The en-US wording is not a rollup share and still reaches the planner, as on main.
        assert done.get("incompleteReason") and not done["charts"], done
        for value in (*amounts, "7,14", "553", "1127", "1680", "7777"):
            assert value not in visible(events), (value, done)
        return
    assert not narrative and not done.get("incompleteReason"), done
    assert all((value.replace(".", ",") if locale == "it-IT" else value) in done["answer"] for value in amounts), done
    assert "7777" not in visible(events)
    if qid == "Q05":
        assert {"zh-CN": "需要判断", "en-US": "calls for judgement", "it-IT": "richiede una valutazione"}[locale] in done["answer"]
        assert not done["charts"]
    else:
        assert any(category in chart["option"]["xAxis"]["data"]
                   and sorted(chart["option"]["series"][0]["data"]) == sorted(series) for chart in done["charts"])
    if locale != "zh-CN":
        assert not any("\u4e00" <= char <= "\u9fff" for char in done["answer"])
