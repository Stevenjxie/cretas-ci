"""Claude outputs never leave the training export (Steve 2026-11-29).

Driven through the exporter's real entries (_export_private and gate_shared_rows) with
the same world as test_training_filter_switch, so the gate is proven on the path the
export command runs, not only on the helper.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

from tests.distill_fixtures import issuer  # noqa: F401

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


async def test_private_export_drops_claude_rows_and_keeps_verified(world, tmp_path, issuer):  # noqa: F811
    world.set("default_no_row")
    rows = [issuer(_plain(1, None)), issuer(_plain(2, "claude-haiku-5-5")), issuer(_plain(3, None), "aliyun_batch")]
    pool = _Pool({"training_consent": [{"factory_id": F, "consent_scope": "private"}],
                  "smart_bi_distillation_samples": rows})
    args = argparse.Namespace(factory=F, out=str(tmp_path), source=None, business_type=None, min_quality=None)
    await export_mod._export_private(args, pool)
    lines = (tmp_path / f"dataset_private_{F}.jsonl").read_text(encoding="utf-8").splitlines()
    ids = {json.loads(line)["meta"]["id"] for line in lines}
    assert ids == {1, 3}   # positive control: the non-Claude rows still go out


async def test_shared_export_drops_claude_rows_synthetic_included(world, issuer):  # noqa: F811
    world.set("default_no_row")
    lists = await psn.all_factory_lists()
    rows = [
        issuer(_plain(1, None)),
        issuer(_plain(2, "claude-sonnet-5-5")),
        {**_row("plain", row_id=3, factory_id="SEED_F"), "teacher_model": "claude-haiku-5-5"},
        issuer(_row("plain", row_id=4, factory_id="SEED_F"), "aliyun_batch"),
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


@pytest.fixture
def loaders(monkeypatch):
    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[3] / "scripts/finetune"))
    import ctx_student
    import distill_v4
    monkeypatch.setattr(distill_v4, "TABLE_REF", [{"dummy": {}}])
    return ctx_student, distill_v4


def _sample(factory=F, index=1):
    return dict(_row("plain", row_id=index, factory_id=factory), teacher_output="target-" + str(index),
                utterance="fiction", state=None, family="group-a", split_known="train",
                intent=None, dialogue_act="NEED_CLARIFY",
                v1=dict(dialogue_act="NEED_CLARIFY", intent=None, agreed=True))


async def _private(tmp_path, rows):
    pool = _Pool({"training_consent": [{"factory_id": F, "consent_scope": "private"}],
                  "smart_bi_distillation_samples": rows})
    args = argparse.Namespace(factory=F, out=str(tmp_path), source=None, business_type=None, min_quality=4)
    await export_mod._export_private(args, pool)
    path = tmp_path / f"dataset_private_{F}.jsonl"
    return [json.loads(x) for x in path.read_text(encoding="utf-8").splitlines()] if path.exists() else []


def _load(tmp_path, rows, loaders, *, forbidden=False):
    cs, v4 = loaders
    path = tmp_path / "silver-train.jsonl"
    path.write_text("".join(json.dumps(r) + "\n" for r in rows), encoding="utf-8")
    for name in ("silver-validation", "silver-calibration", "review-queue"):
        (tmp_path / (name + ".jsonl")).write_text("", encoding="utf-8")
    if forbidden:
        with pytest.raises(v4.ClaudeOutputForbidden):
            cs.load_splits(tmp_path, verify=False, mode="unseen")
        assert cs.load_splits.dropped == {"claude_output": 1}
        with pytest.raises(v4.ClaudeOutputForbidden):
            cs.load_pool(path)
        assert cs.load_pool.dropped == {"claude_output": 1}
        assert not v4.build_dataset([("fiction", path, None, "fixture")], [], set(), {})
        return
    return (cs.load_splits(tmp_path, verify=False, mode="unseen")["train"],
            cs.load_pool(path)["train"],
            v4.build_dataset([("fiction", path, None, "fixture")], [], set(), {}))


async def test_real_export_and_load(world, issuer, loaders, tmp_path, monkeypatch):
    import sys
    from smartbi import config
    from smartbi.services.teacher_provenance import verified_teacher
    world.set("on")
    rows = [issuer(_sample(index=i), kind) for i, kind in
            enumerate(("human_steve", "business_edit", "aliyun_batch"), 1)]
    seeds = [issuer(_sample("SEED_F", 4))]
    pool = _Pool({"training_consent": [], "smart_bi_distillation_samples": rows + seeds})

    async def get_pool():
        return pool

    monkeypatch.setattr(config, "get_pg_pool", get_pool)
    monkeypatch.setattr(sys, "argv", ["export", "--out", str(tmp_path)])
    await export_mod.main()
    shared = [json.loads(x) for x in (tmp_path / "dataset_factory.jsonl").read_text(encoding="utf-8").splitlines()]
    private = await _private(tmp_path, rows)
    for lines, n in ((shared, 4), (private, 3)):
        assert [r["messages"][-1]["content"] for r in lines] == ["target-" + str(i) for i in range(1, n + 1)]
        assert all(verified_teacher(r) for r in lines)
        lines[0]["messages"][-1]["content"] = "substitution"
        assert not verified_teacher(lines[0])
    for loaded in _load(tmp_path, rows, loaders):
        assert [r["id"] for r in loaded] == [1, 2, 3]


CASES = {
    "missing": lambda r, m, p: m.pop("teacher_provenance"),
    "null": lambda r, m, p: m.update(teacher_provenance=None),
    "blank": lambda r, m, p: m.update(teacher_provenance="  "),
    "unknown": lambda r, m, p: m.update(teacher_provenance="unknown"),
    "other": lambda r, m, p: m.update(teacher_provenance="other"),
    "eval_only": lambda r, m, p: r.update(provenance="openai_codex_eval_only"),
    "eval_only_nested": lambda r, m, p: m.update(audit='{"provenance":"openai_codex_eval_only"}'),
    "eval_only_enum": lambda r, m, p: (m.update(teacher_provenance="openai_codex_eval_only"),
                                      p.update(kind="openai_codex_eval_only")),
    "qwen_only": lambda r, m, p: r.update(teacher_model="qwen-fiction"),
    "slot": lambda r, m, p: r.update(teacher_model="router:CHAT"),
    "student": lambda r, m, p: r.update(self_label=True),
    "nested_student": lambda r, m, p: r.update(teachers={"main": {"model": "student"}}),
    "empty_receipt": lambda r, m, p: p.clear(),
    "wrong_pair": lambda r, m, p: p.update(pair="aliyun_a/qwen-unlisted"),
    "mixed": lambda r, m, p: m.update(notes="aNThRoPiC"),
    "fable": lambda r, m, p: r.update(input_text="Fable"),
    "unicode": lambda r, m, p: m.update(notes={"ＦＡ\u200bＢＬＥ": None}),
    "nested": lambda r, m, p: r.update(audit=[{"judge": r'{"model":"cl\u0061ude"}'}]),
    "body": lambda r, m, p: r.update(teacher_output="SONNET"),
    "ancestor": lambda r, m, p: p.update(ancestors=["Haiku"]),
    "unknown_ancestor": lambda r, m, p: p.update(ancestors=["unknown"]),
    "provider": lambda r, m, p: m.update(provider="pretend"),
    "duplicate": lambda r, m, p: m.update(notes='{"abc":1,"abc":2}'),
    "factory": lambda r, m, p: p.update(factory_id="F_ELSE"),
    "withdrawn": lambda r, m, p: m.update(consent="withdrawn"),
    "process": lambda r, m, p: m.update(process="restricted"),
    "upload": lambda r, m, p: m.update(upload="residue"),
    "frozen": lambda r, m, p: m.update(eval_frozen=True),
    "near_duplicate": lambda r, m, p: m.update(near_duplicate=True),
    "thumb": lambda r, m, p: p.update(kind="business_thumb_up"),
    "readback": lambda r, m, p: p.update(readback=False),
    "production": lambda r, m, p: p.update(production_sku=True),
    "nested_unknown": lambda r, m, p: r.update(trace='{"ancestors":["unknown"]}'),
    "nested_upload": lambda r, m, p: r.update(trace={"upload_id": "upload-a"}),
    "quota": lambda r, m, p: p.update(quota_conflict=True),
    "reservation": lambda r, m, p: p.update(quota_reserved=False),
    "disabled": lambda r, m, p: p.update(enabled=False),
    "forged": None, "tampered": None,
}


@pytest.mark.parametrize("case", CASES)
async def test_reject_every_outlet(case, world, tmp_path, issuer, loaders, monkeypatch):
    world.set("on")
    kind = "aliyun_batch" if case in {"production", "quota", "reservation", "disabled", "wrong_pair"} else (
        "business_edit" if case in {"readback", "thumb"} else "human_reviewer")
    rows = [issuer(_sample(f), kind, mutate=CASES[case]) for f in (F, "SEED_F")]
    for row in rows:
        if case == "forged":
            row["metadata"]["signature"] = "0" * 64
        if case == "tampered":
            row["teacher_output"] += "!"
    assert not export_mod.gate_shared_rows(rows, {F: "shared_anon"}, await psn.all_factory_lists())
    assert not await _private(tmp_path, rows)
    for row in rows:
        with pytest.raises(ValueError):
            export_mod._to_sft_line(row)
    if case in {"mixed", "fable", "unicode", "nested", "body", "ancestor"}:
        _load(tmp_path, rows, loaders, forbidden=True)
    else:
        assert _load(tmp_path, rows, loaders) == ([], [], [])
    _, v4 = loaders
    monkeypatch.setattr(v4, "DollarClient", lambda *a, **kw: pytest.fail("client created"))
    assert v4.label_rows(rows, {}, tmp_path, 0, 0, pair=[("fiction", "low")])["stopped"]


async def test_private_factory_scope(world, issuer, tmp_path):
    world.set("on")
    assert not await _private(tmp_path, [issuer(_sample("F_ELSE"))])


async def test_historical_count(world, tmp_path, loaders):
    world.set("on")
    rows = [dict(_sample(f, i), teacher_model=model) for f in (F, "SEED_F")
            for i, model in enumerate((None, "router:CHAT", "qwen-fiction", "deterministic-template"))]
    assert len(rows) == 8
    assert not export_mod.gate_shared_rows(rows, {}, await psn.all_factory_lists())
    assert not await _private(tmp_path, rows)
    assert _load(tmp_path, rows, loaders) == ([], [], [])


@pytest.mark.parametrize("overrides,expected", [
    ({}, 0), (dict(eligible=0, exported=0), 2), (dict(exported=0), 2),
    (dict(controls_ok=False), 2), (dict(dependencies_ok=False), 2),
    (dict(eligible=None, exported=None), 2), (dict(reconciled=False), 1), (dict(exported=2), 1),
    (dict(violation=True, controls_ok=False), 1),
])
def test_nightly(overrides, expected):
    counts = dict(eligible=1, exported=1, controls_ok=True, reconciled=True)
    published = []
    assert export_mod.run_nightly(lambda: {**counts, **overrides}, lambda: published.append(True)) == expected
    assert bool(published) == (expected == 0)


def test_nightly_unavailable():
    def unavailable():
        raise OSError
    assert export_mod.run_nightly(unavailable, lambda: pytest.fail("published")) == 2


async def test_current_secrets_and_withdrawal(world, issuer, tmp_path):
    world.set("default_no_row")
    lists = await psn.all_factory_lists()
    rows = [issuer(dict(_sample(factory), system_prompt="秘制牛肉干")) for factory in (F, "SEED_F")]
    assert not export_mod.gate_shared_rows(rows, {}, lists)
    assert not await _private(tmp_path, rows)
    clean = issuer(_sample())
    assert not export_mod.gate_shared_rows([clean], {F: export_mod.WITHDRAWN}, lists)
    with pytest.raises(ValueError):
        export_mod._to_sft_line(clean, teacher_output="replacement")


def test_decision_only(loaders, issuer, tmp_path):
    def decision(r, m, p):
        r.update(task_type="decision", candidates=["fake"], teacher_probs=[1.0], intent="fake")
        p.update(task="decision", options_version="one", options=["fake"], probabilities=[1.0], choice="fake")
    row = issuer(_sample(), "aliyun_decision", mutate=decision)
    assert export_mod.verified_teacher(row)
    assert not export_mod.gate_shared_rows([row], {}, {})
    with pytest.raises(ValueError):
        export_mod._to_sft_line(row)
    assert _load(tmp_path, [row], loaders)[0][0]["intent"] == "fake"


@pytest.mark.parametrize("trace", [
    "cl\u3164aude", "cl\u1160aude", "cl\u115faude", "cl\uffa0aude", "cl\u0640aude",
    "сlaude", "ϲlaude", "οpus", "clаude", "%63%6C%61%75%64%65", "cl&#97;ude", "cl&#x61;ude",
    "%26%2399%3Blaude", "ＣＬＡＵＤＥ", "cl\u200baude", "cl\u00adaude", "cl\u0301aude",
    "cl\U000e0061aude", "cl\ufe0faude", "cl\u202eaude", "𝐜𝐥𝐚𝐮𝐝𝐞", r"\u0063laude",
    "sonnet", "opus", "haiku", "fable", "[note] claude",
    "haıku", "clɑude", "cłaude", "øpus", "claᴜde", "օpus", "anthгopic", "clɐude",
    "claudeopus", "ClaudeOpus", "myclaude", "claudex", "cl-aude", "c.l.a.u.d.e", "Cl aude",
    "myopus", "sonnetx", "myfable", "haikux", "myanthropic",
])
def test_disguised_trace(trace, issuer):
    from smartbi.services.teacher_provenance import has_forbidden_trace, verified_teacher
    row = issuer(dict(_sample(), teacher_output=trace))
    assert has_forbidden_trace(row)
    assert has_forbidden_trace({"model": trace})
    assert not verified_teacher(row)


@pytest.mark.parametrize("key", ["teachers", "generator_plan", "label_source"])
def test_identifier_trace(key):
    from smartbi.services.teacher_provenance import has_forbidden_trace
    assert has_forbidden_trace({key: "prefixhaikusuffix"})


def test_nested_trace():
    from smartbi.services.teacher_provenance import has_forbidden_trace
    for value in ({"claude"}, frozenset({"opus"}), b"claude", {b"claude": None}, {"claude": None}):
        for _ in range(10):
            value = [value]
        assert has_forbidden_trace(value)
    assert has_forbidden_trace({"teacher_model": "Cl aude"})
    assert not has_forbidden_trace({b"ordinary"})


@pytest.mark.parametrize("text", [
    "to push the button", "go push it", "capable of able work", "of able", "the hai ku poem",
    "to.push", "of-able", "octopus", "[note] hello", "{draft", '"quote', '{"abc":',
])
def test_plain_text_passes(text, issuer):
    assert export_mod.verified_teacher(issuer(dict(_sample(), teacher_output=text)))


def test_extra_gate(loaders, tmp_path, issuer):
    cs, v4 = loaders
    _load(tmp_path, [], loaders)
    path = tmp_path / "extra.jsonl"
    v4.write_jsonl(path, [issuer(_sample()), _sample(index=2)])

    def load():
        return cs.load_splits(tmp_path, extra=[path], verify=False, mode="unseen")["train"]

    assert [r["id"] for r in load()] == [1]
    assert cs.load_splits.dropped == {"unverified_teacher": 1}
    v4.write_jsonl(path, [_sample(), issuer(dict(_sample(), teacher_set="claude"))])
    with pytest.raises(v4.ClaudeOutputForbidden):
        load()
    assert cs.load_splits.dropped == {"unverified_teacher": 1, "claude_output": 1}


def test_assemble_input_gate(loaders, tmp_path, issuer, monkeypatch):
    _, v4 = loaders
    seen = []
    pair_of = v4.pair_of

    def observe(row):
        seen.append(row["id"])
        return pair_of(row)

    monkeypatch.setattr(v4, "pair_of", observe)
    row = dict(_sample(), pair=[["first", "low"], ["second", "low"]], candidates=[],
               read_only=True, generator_plan={}, luna={}, hard={"first": {"issue": True}, "second": {}})
    v4.write_jsonl(tmp_path / "labeled-raw.jsonl", [issuer(row), dict(row, id=2)])
    assert v4.assemble(tmp_path, {}) == {"no_luna": 1}
    assert seen == [1]
    assert [r["id"] for r in v4.read_jsonl(tmp_path / "review-queue.jsonl")] == [1]


def test_assemble_default_teacher_gate(loaders, tmp_path, issuer, monkeypatch):
    _, v4 = loaders
    monkeypatch.setattr(v4, "OLD_PAIR", (("first", "low"), ("claude", "low")))
    v4.write_jsonl(tmp_path / "labeled-raw.jsonl", [issuer(_sample())])
    with pytest.raises(v4.ClaudeOutputForbidden):
        v4.assemble(tmp_path, {})


def test_dataset_default_teacher_gate(loaders, tmp_path):
    _, v4 = loaders
    path = tmp_path / "empty.jsonl"
    path.touch()
    with pytest.raises(v4.ClaudeOutputForbidden):
        v4.build_dataset([("fiction", path, None, "anthropic")], [], set(), {})


def test_atomic_writer_permissions(tmp_path):
    from stat import S_IMODE
    ordinary = tmp_path / "ordinary"
    ordinary.write_bytes(b"")
    path = tmp_path / "dataset.jsonl"
    export_mod._write_jsonl(path, [{"ok": 1}])
    assert S_IMODE(path.stat().st_mode) == S_IMODE(ordinary.stat().st_mode)


def test_atomic_writer(tmp_path, monkeypatch):
    path = tmp_path / "dataset.jsonl"
    path.write_bytes(b"original")
    with pytest.raises(TypeError):
        export_mod._write_jsonl(path, [{"ok": 1}, {"bad": object()}])
    assert path.read_bytes() == b"original"

    def fail_replace(src, dst):
        assert Path(src).parent == tmp_path
        assert Path(src).read_text(encoding="utf-8").splitlines() == ['{"ok": 1}']
        raise OSError

    monkeypatch.setattr(export_mod.os, "replace", fail_replace)
    with pytest.raises(OSError):
        export_mod._write_jsonl(path, [{"ok": 1}])
    assert path.read_bytes() == b"original"
    assert list(tmp_path.iterdir()) == [path]


@pytest.mark.parametrize("measure", [lambda: {}, lambda: None, lambda: {}["missing"], lambda: 1 / 0])
def test_nightly_broken_measurement(measure):
    assert export_mod.run_nightly(measure, lambda: pytest.fail("published")) == 2
