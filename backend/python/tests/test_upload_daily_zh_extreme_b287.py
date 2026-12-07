"""B287: 「每天总产量的最高值」 must answer like its EN/IT paraphrases (day totals, then the maximum)."""
import pytest

from smartbi.services.upload_daily_ask import daily_refusal
from tests.test_upload_daily_ask import assert_complete, number, post
from tests.test_upload_daily_planner import daily_plan

# Same-date rows must be summed first: 08-08 = 376.32, 08-09 = 416.10, 08-10 = 200.00.
ROWS = [
    {"日期": "2026-08-08", "产品名称": "A", "单位": "公斤", "产量": 120, "良品数": 4},
    {"日期": "2026-08-08", "产品名称": "B", "单位": "公斤", "产量": 116.1, "良品数": 4},
    {"日期": "2026-08-08", "产品名称": "C", "单位": "公斤", "产量": 140.22, "良品数": 4},
    {"日期": "2026-08-09", "产品名称": "A", "单位": "公斤", "产量": 130, "良品数": 4},
    {"日期": "2026-08-09", "产品名称": "B", "单位": "公斤", "产量": 150.1, "良品数": 4},
    {"日期": "2026-08-09", "产品名称": "C", "单位": "公斤", "产量": 136, "良品数": 4},
    {"日期": "2026-08-10", "产品名称": "A", "单位": "公斤", "产量": 200, "良品数": 4},
]
MAX_PLAN = daily_plan(stats=("max",))


@pytest.mark.parametrize("locale,question", [
    ("zh-CN", "每天总产量的最高值是多少？"),
    ("zh-CN", "每天总产量的最大值是多少？"),
    ("zh-CN", "每日总产量最高是多少？"),
    ("en-US", "What is the highest value of the total production per day?"),
    ("it-IT", "Qual è il valore massimo della produzione totale al giorno?"),
])
async def test_daily_total_maximum_answers_416_10(monkeypatch, locale, question):
    events, done, freeform, planner = await post(monkeypatch, question, ROWS, locale=locale, plans=[MAX_PLAN])
    assert_complete(events, done)
    assert planner and not freeform
    unit = "公斤" if locale == "zh-CN" else "kg"
    assert f"{number('416.10', locale)} {unit}" in done["answer"]
    assert "2026-08-09" in done["answer"]
    assert done["answer"] != daily_refusal(question, locale).text


@pytest.mark.parametrize("question", [
    "每天总产量的最高值是多少，只算A线？",
    "每天总产量的最高值是多少？只算产品A",
    "每天总产量的最高值乘以2是多少？",
])
async def test_uncovered_restriction_still_refused(monkeypatch, question):
    events, done, freeform, planner = await post(monkeypatch, question, ROWS, plans=[MAX_PLAN], answer="416.10")
    assert_complete(events, done)
    assert planner and not freeform and not done["charts"] and not done.get("blocks")
    assert done["answer"] == daily_refusal(question, "zh-CN").text


async def test_missing_metric_is_not_invented(monkeypatch):
    question = "每天总蒸汽压力的最高值是多少？"
    events, done, freeform, planner = await post(
        monkeypatch, question, ROWS, plans=[daily_plan("蒸汽压力", stats=("max",))], answer="416.10",
    )
    assert_complete(events, done)
    assert "416.10" not in done["answer"] and not done["charts"]
