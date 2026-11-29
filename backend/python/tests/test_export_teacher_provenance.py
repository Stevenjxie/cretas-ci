"""Claude outputs never leave the training export (Steve 2026-11-29).

Driven through the exporter's real entries (_export_private and gate_shared_rows) with
the same world as test_training_filter_switch, so the gate is proven on the path the
export command runs, not only on the helper.
"""
from __future__ import annotations

import argparse
import json

import pytest

from scripts import export_distillation_dataset as export_mod
from smartbi.services import process_secret_names as psn
from smartbi.services.teacher_provenance import ANTHROPIC, OTHER, UNKNOWN, teacher_provenance
from tests.test_process_secret_corpus_scripts import _Pool
from tests.test_training_filter_switch import F, _row, world  # noqa: F401 (fixture)


@pytest.mark.parametrize("model,meta,expected", [
    ("claude-haiku-5-5", None, ANTHROPIC),
    ("Claude-Sonnet-5-5", None, ANTHROPIC),
    ("router:INSIGHTS", {"provider": "anthropic"}, ANTHROPIC),
    ("router:INSIGHTS", '{"llm_provider": "anthropic"}', ANTHROPIC),
    ("qwen3.7-max-2026-06-08", None, OTHER),
    ("gpt-6-luna", None, OTHER),
    ("glm-4", None, OTHER),
    ("deterministic-template", None, OTHER),
    ("anthropic/claude-haiku-5-5", None, ANTHROPIC),
    ("aliyun_a/qwen3-max", None, OTHER),
    ("openai/gpt-5.4-mini", None, OTHER),
    ("router:INSIGHTS", None, UNKNOWN),
    ("review", None, UNKNOWN),
    (None, None, UNKNOWN),
])
def test_provenance_three_states(model, meta, expected):
    assert teacher_provenance({"teacher_model": model, "metadata": meta}) == expected


def _plain(row_id, teacher):
    return _row("plain", row_id=row_id, teacher_model=teacher)


async def test_private_export_drops_claude_rows_and_keeps_the_rest(world, tmp_path):  # noqa: F811
    world.set("default_no_row")
    rows = [_plain(1, "qwen3-max"), _plain(2, "claude-haiku-5-5"), _plain(3, "gpt-6-luna")]
    pool = _Pool({"training_consent": [{"factory_id": F, "consent_scope": "private"}],
                  "smart_bi_distillation_samples": rows})
    args = argparse.Namespace(factory=F, out=str(tmp_path), source=None, business_type=None, min_quality=None)
    await export_mod._export_private(args, pool)
    lines = (tmp_path / f"dataset_private_{F}.jsonl").read_text(encoding="utf-8").splitlines()
    ids = {json.loads(line)["meta"]["id"] for line in lines}
    assert ids == {1, 3}   # positive control: the non-Claude rows still go out


async def test_shared_export_drops_claude_rows_synthetic_included(world):  # noqa: F811
    world.set("default_no_row")
    lists = await psn.all_factory_lists()
    rows = [
        _plain(1, "qwen3-max"),
        _plain(2, "claude-sonnet-5-5"),
        {**_row("plain", row_id=3, factory_id="SEED_F"), "teacher_model": "claude-haiku-5-5"},
        {**_row("plain", row_id=4, factory_id="SEED_F"), "teacher_model": "qwen3-max"},
    ]
    gated = export_mod.gate_shared_rows(rows, {}, lists)
    assert {g["row"]["id"] for g in gated} == {1, 4}


def test_unknown_rows_are_counted_not_hidden(caplog):
    caplog.set_level("INFO", logger="export_distill")
    counts = export_mod.log_teacher_provenance([
        {"teacher_model": "router:INSIGHTS"}, {"teacher_model": "qwen3-max"},
        {"teacher_model": "claude-haiku-5-5"},
    ])
    assert counts == {UNKNOWN: 1, OTHER: 1, ANTHROPIC: 1}
    assert any("no provable teacher provider" in r.getMessage() for r in caplog.records)
