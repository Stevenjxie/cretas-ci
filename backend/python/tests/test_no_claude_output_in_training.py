"""Gate: Claude output never becomes training data (Steve 2026-12-10).

Anthropic's terms do not allow Claude outputs to be used to train our own models. The product may still
call Claude to answer users (common/llm_anthropic.py, gated at corpus export by teacher_provenance), but
no training / distillation / labelling tool may call Anthropic, and the shared distillation helpers must
refuse Claude as generator, teacher or judge. Rule: .claude/rules/no-claude-output-in-training.md.
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

import pytest

REPO = Path(__file__).resolve().parents[3]
FINETUNE = REPO / "scripts" / "finetune"

# Directories whose code produces or curates training / distillation / labelling data.
TRAINING_DIRS = (
    FINETUNE,
    REPO / "backend" / "python" / "blacklake",
    REPO / "backend" / "python" / "scripts",
)
SDK_IMPORT = re.compile(r"^\s*(import anthropic\b|from anthropic\b)", re.M)
API_HOST = "api.anthropic.com"


def _py_files(root: Path):
    return [p for p in root.rglob("*.py") if "node_modules" not in p.parts and ".venv" not in p.parts]


def test_training_dirs_exist():
    # positive control: the scan below must actually look at files
    for d in TRAINING_DIRS:
        assert d.is_dir(), d
    assert len(_py_files(FINETUNE)) > 20


def test_no_anthropic_sdk_import_anywhere():
    hits = [str(p.relative_to(REPO)) for root in (REPO / "backend", REPO / "scripts")
            for p in _py_files(root) if SDK_IMPORT.search(p.read_text(encoding="utf-8", errors="ignore"))]
    assert hits == [], "anthropic SDK imported (training/labelling with Claude is forbidden): %s" % hits


def test_training_tools_never_call_anthropic():
    hits = [str(p.relative_to(REPO)) for root in TRAINING_DIRS for p in _py_files(root)
            if API_HOST in p.read_text(encoding="utf-8", errors="ignore")]
    assert hits == [], "training/labelling code points at %s: %s" % (API_HOST, hits)


def test_removed_claude_teacher_tools_stay_removed():
    assert not (FINETUNE / "distill_claude_teacher.py").exists()
    assert not (REPO / "backend" / "python" / "blacklake" / "teacher_eval.py").exists()


@pytest.fixture()
def dc(monkeypatch):
    monkeypatch.syspath_prepend(str(FINETUNE))
    sys.modules.pop("distill_common", None)
    import distill_common
    return distill_common


@pytest.mark.parametrize("model", ["claude-opus-5-5", "claude-haiku-5-5", "claude-fable-5-2", "anthropic/claude-sonnet-5-5"])
def test_forbid_anthropic_refuses_every_claude_model(dc, model):
    with pytest.raises(dc.ClaudeOutputForbidden):
        dc.forbid_anthropic(model)


@pytest.mark.parametrize("model", ["gpt-6-sol", "qwen3-max", "deepseek-v4.1-flash", "kimi-k3", None])
def test_forbid_anthropic_lets_other_teachers_through(dc, model):
    dc.forbid_anthropic(model)


def test_has_anthropic_label_reads_every_provenance_field(dc):
    assert dc.has_anthropic_label({"teacher_set": "gpt-6-luna+gpt-6.1-terra@low+claude-fable-5-2@high(2of3)|rubric-v1"})
    assert dc.has_anthropic_label({"teachers": {"main": {"model": "claude-opus-5-5"}}})
    assert dc.has_anthropic_label({"generator_plan": {"gen_model": "claude-haiku-5-5"}})
    assert dc.has_anthropic_label({"claude": {"dialogue_act": "NEW_TASK"}})
    assert not dc.has_anthropic_label({"teacher_set": "gpt-6-luna+gpt-6.1-terra@low|rubric-v1",
                                       "teachers": {"main": {"model": "gpt-6.1-terra"}}})
