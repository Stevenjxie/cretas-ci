"""Offline decision boundary contracts. Transport doubles count no model readings."""
import ast
from pathlib import Path

import pandas as pd
import pytest

from smartbi.services.upload_ask.capability import Upload
from smartbi.services.upload_ask.decide import Ambiguous, Decisions, Gates, options
from smartbi.services.upload_ask.entity_scan import scan
from smartbi.services.upload_ask.schema_card import SchemaCache, build_card


GATES = Gates(.6, .15, .8, .8)
METRIC = "秘制品数量"
COLUMN = "内部品名"
NAME = "金桂和风味"
TITLE = "受保护的十月档案"


def sample():
    frame = pd.DataFrame([{COLUMN: NAME, METRIC: 24, "日期": "2026-10-01"},
                          {COLUMN: "焙茶的日期", METRIC: 12, "日期": "2026-10-02"}])
    return Upload("sheet", "factory", TITLE, "v1", frame, cache=SchemaCache())


@pytest.mark.parametrize("question", [
    "统计金桂和风味10月的2件", "Sum 2 pieces of 金桂和风味 in October", "Somma 2 pezzi di 金桂和风味 a ottobre",
    "金桂售出多少", "How much 金桂 sold?", "Quanto 金桂 è stato venduto?",
    "统计『同名店』", "Total for “同名店”", "Totale per «同名店»",
    "请看焙茶的日期", "Show 焙茶的日期", "Mostra 焙茶的日期",
    "统计「外部商号」", "Show “外部商号”", "Mostra «外部商号»",
])
def test_names_keep_options_in_three_languages(question):
    card = build_card(pd.DataFrame([
        {COLUMN: NAME, "客户甲": "同名店", "客户乙": "同名店", "日期": "2026-10-01"},
        {COLUMN: "焙茶的日期", "客户甲": "金桂", "客户乙": "金桂和", "日期": "2026-10-02"},
    ]), version="fixture")
    entities = scan(question, card)
    assert all(question[e.start:e.end] == e.quote for e in entities)
    if NAME in question:
        assert {NAME, "金桂", "金桂和"} <= {e.quote for e in entities}
        assert any(e.kind == "date" for e in entities)
    elif "同名店" in question:
        assert any({("客户甲", "同名店"), ("客户乙", "同名店")} <= set(e.candidates) for e in entities)
    elif "焙茶的日期" in question:
        assert {"焙茶的日期", "日期"} <= {e.quote for e in entities}
    elif "外部商号" in question:
        match = next(e for e in entities if e.kind == "literal")
        assert not match.candidates
        assert {"absent", "not_candidate"} <= {o.value[0] for o in options("entity", card, entity=match)}
    else:
        match = next(e for e in entities if e.quote == "金桂")
        offered = options("fuzzy", card, entity=match)
        assert offered[0].value[-1] == "金桂"
        assert any(o.value[-1] == NAME for o in offered)


async def test_close_name_options_ask():
    source = sample()
    card = source.schema()
    query = NAME
    entities = scan(query, card)
    named = options("fuzzy", card, entity=entities[0])

    async def probabilities(req):
        assert [key for key, _ in req.choices] == ["o0", "o1", "o2"]
        return {"o0": .62, "o1": .57, "o2": .01}

    d = Decisions(card, query, entities, GATES, decision_transport=probabilities)
    with pytest.raises(Ambiguous, match="fuzzy") as exc:
        await d.select("fuzzy", named)
    assert exc.value.options == (named[0].value, named[1].value)


def test_upload_ask_regex_is_entity_only_contract():
    root = Path(__file__).parents[1] / "smartbi" / "services" / "upload_ask"
    calls = set()
    for file in root.glob("*.py"):
        source = file.read_text(encoding="utf-8")
        lines = source.splitlines()
        for node in ast.walk(ast.parse(source)):
            if isinstance(node, ast.ImportFrom):
                assert node.module not in {"re", "regex"}
            if isinstance(node, ast.Import):
                for alias in node.names:
                    if alias.name in {"re", "regex"}:
                        assert file.stem in {"schema_card", "entity_scan"} and alias.asname is None
            if (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)
                    and isinstance(node.func.value, ast.Name) and node.func.value.id == "re"):
                assert file.stem in {"schema_card", "entity_scan"}
                if node.func.attr != "escape":
                    assert "# Entity:" in lines[node.lineno-2]
                    calls.add(file.stem)
    assert calls == {"schema_card", "entity_scan"}
