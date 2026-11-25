"""Twenty ways of asking for an overview, answered through the real Ask SSE route.

The planner reply is frozen to the explicit overview intent (the decision model's job), so
this guards the server side: every such sentence in every locale is answered from the rows,
with independently computed row count and total, and never refused or written by the model.
"""

from decimal import Decimal

import pytest

from tests.test_upload_daily_ask import assert_complete, post

ROWS = [{"日期": f"2026-10-{day:02}", "产品": "甲" if day % 2 else "乙", "产量kg": quantity}
        for day, quantity in enumerate((10, 32.5, 7, 12.25, 8, 9, 14, 20, 5.5, 6), 1)]
TRUE_TOTAL = sum(Decimal(str(row["产量kg"])) for row in ROWS)

SENTENCES = [
    ("zh-CN", "请概述源表记录。"), ("zh-CN", "这份表有什么数据？"), ("zh-CN", "分析经营情况"),
    ("zh-CN", "介绍一下这张表"), ("zh-CN", "总体情况怎么样？"), ("zh-CN", "帮我看看这份数据"),
    ("zh-CN", "这个文件里有什么？"), ("zh-CN", "简单描述一下数据"), ("zh-CN", "数据概况"),
    ("zh-CN", "给我一个整体概览"),
    ("en-US", "Describe the source records."), ("en-US", "What is in this table?"),
    ("en-US", "Give me an overview of the data."), ("en-US", "Summarize this sheet."),
    ("en-US", "What does this file contain?"),
    ("it-IT", "Descrivi i dati della fonte."), ("it-IT", "Cosa contiene questa tabella?"),
    ("it-IT", "Dammi una panoramica dei dati."), ("it-IT", "Riassumi questo foglio."),
    ("it-IT", "Cosa c'è in questo file?"),
]


def formatted(value, locale):
    text = f"{value:,.2f}"
    return text.translate(str.maketrans(",.", ".,")) if locale == "it-IT" else text


@pytest.mark.parametrize("locale,question", SENTENCES)
async def test_overview_sentence_is_answered_from_the_rows(monkeypatch, locale, question):
    events, done, prompts, _ = await post(monkeypatch, question, ROWS, locale=locale, answer="MODEL-PROSE",
                                          plans=[{"intent": "overview"}])
    assert_complete(events, done)
    assert not prompts and not done.get("incompleteReason") and "MODEL-PROSE" not in done["answer"]
    assert done["source"] == "upload_bound_facts" and done["operation"] == "overview"
    assert f" {len(ROWS)} " in done["answer"]
    assert f"{formatted(TRUE_TOTAL, locale)} kg" in done["answer"]
