"""Acceptance gates for TS-DATA-GEN-R2 without external inference."""
import json
import random
import sys
from pathlib import Path
from types import SimpleNamespace

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts/finetune"))

import student_r2
from student_curve import file_hash, read, score, write
from student_fingerprint import audit_split, ngram_report, split_for
from student_luna import Luna, LunaStop
from student_plan import evidence_plan, fixture, verify_negative
from student_scenarios import project

from distill_leak_check import ProtectedIndex, fingerprint


@pytest.mark.parametrize("family", [
    "sum", "daily_mean", "daily_min", "daily_max", "share", "ranking", "yoy", "mom",
    "null", "date_range", "weekend", "multi_filter", "followup",
])
def test_all_plan_families_bind_real_entities_and_execute(family):
    source, goal, state = fixture(random.Random(28), family)
    conditions = goal["filters"]
    if family == "date_range":
        start, end = goal["dates"]
        text = f"{start}到{end}，这份表的产量加起来是多少？"
    elif family in {"multi_filter", "followup"}:
        suffix = "、".join(conditions.values())
        text = f"还是刚才的口径，这回看看{suffix}的产量合计。"
    else:
        text = {
            "sum": "这次的产量总共多少？",
            "daily_mean": "算到每天后，平均产量多少？",
            "daily_min": "每天先汇总，最低那天产量多少？",
            "daily_max": "先按日汇总，产量最高的那天有多少？",
            "share": "这几间车间的产量分别占多少？",
            "ranking": "按车间产量排序，排首位的是谁？",
            "yoy": "想了解本期产量跟上年同期比得怎么样。",
            "mom": "这个月跟上个月相比，产量差多少？",
            "null": "复核标签没填的，产量总共有多少？",
            "weekend": "单看看周末的产量加起来多少。",
        }[family]
    plan, result = evidence_plan(source, goal, text, "没填" if family == "null" else None)
    assert plan.v == 1 and result["matched_rows"] > 0 and result["unit"] == "kg"
    if family == "share":
        from decimal import Decimal

        assert abs(sum(map(Decimal, result["shares"])) - 1) < Decimal("1e-20")
    if family in {"yoy", "mom"}:
        assert len(result["rows"]) == 2
        assert state["visible_periods"] == goal["periods"]
    if family == "date_range":
        assert result["matched_rows"] == 12


@pytest.mark.parametrize("family", ["clarify", "refuse"])
def test_negative_constraints_have_program_evidence(family):
    cases = [fixture(random.Random(i), family) for i in range(30)]
    assert all(verify_negative(*case) for case in cases)
    assert len({goal["reason"] for _, goal, _ in cases}) == {"clarify": 2, "refuse": 3}[family]


def test_raw_text_cannot_pass_projection():
    raw = "请问客户朝阳商贸给李小云的订单 D-72189 单价129.80元，查一下汇总？"
    tokens = project(raw, "F006")
    assert tokens and "request" in tokens and "totals" in tokens
    assert all(piece not in " ".join(tokens) for piece in ("朝阳", "李小云", "72189", "129.80"))
    assert project("张三丰", "F006") is None


def test_protected_and_grouped_splits_reject_collisions_and_count_each_gram_once():
    group = "scenario-1"
    first = {"id": "a", "scenario_id": group, "structure_id": "structure1", "split": split_for(group),
             "utterance": "把合计数据看看把合计数据"}
    other = dict(first, id="b", structure_id="structure2", utterance="明早的库存还够多少",
                 split="train" if first["split"] == "test" else "test")
    with pytest.raises(ValueError, match="crosses"):
        audit_split([first, other], ProtectedIndex([]))
    protected = ProtectedIndex([]).attach_sealed({fingerprint(first["utterance"])})
    with pytest.raises(ValueError, match="protected"):
        audit_split([first], protected)
    assert ngram_report([first])["alerts"]["把合计数"] == 1


def test_score_replays_plan_and_keeps_false_refusal_in_denominator(tmp_path):
    source, goal, _ = fixture(random.Random(9), "sum")
    text = "这次的产量总共多少？"
    plan, number = evidence_plan(source, goal, text)
    cases = [{"kind": "upload", "id": i, "source": source, "utterance": text,
              "target": {"action": "execute", "plan": plan.model_dump(mode="json"), "result": number}}
             for i in ("a", "b")]
    gold = tmp_path / "gold.jsonl"
    predicted = tmp_path / "pred.jsonl"
    scored = tmp_path / "score.jsonl"
    write(gold, cases)
    write(predicted, [{"id": "a", "outcome": {"action": "execute", "plan": cases[0]["target"]["plan"]}},
                      {"id": "b", "outcome": {"action": "refuse", "reason": "unsupported"}}])
    write(predicted.with_suffix(".meta.jsonl"), [{"gold_sha256": file_hash(gold),
                                                 "predictions_sha256": file_hash(predicted)}])
    score(gold, predicted, scored)
    metrics = read(scored)[0]["metrics"]["upload"]
    assert metrics["valid_plan"] == metrics["correct_number"] == {"count": 1, "n": 2, "rate": 0.5}


def test_review_rejects_more_than_two_wrong_labels():
    rows = [{"id": str(i)} for i in range(120)]
    sampled = student_r2.review(rows, None)
    verdict = [{"id": r["id"], "audit_digest": r["audit_digest"], "correct": j > 2,
                "note": "fixture check"} for j, r in enumerate(sampled)]
    with pytest.raises(ValueError, match="3/100"):
        student_r2.review(rows, verdict)


def test_recalled_option_round_trips_to_catalog_intent():
    intent = "MATERIAL_BATCH_WIP_QUERY"
    source = SimpleNamespace(read=[intent], table={intent: {"name": "在制批次", "description": "查看在制品批次"}})
    control = {"intent": intent, "action": "select", "state": {}}
    visible, expected, mapping = student_r2.option_case(source, random.Random(1), control, [intent])
    assert visible["options"][0]["id"] == expected["option"]
    assert mapping[expected["option"]] == intent


def test_luna_counts_unsettled_reservation_on_restart(tmp_path, monkeypatch):
    ledger = tmp_path / "cost.jsonl"
    ledger.write_text(json.dumps({"call": 1, "cost_upper_usd": 11.999, "state": "pending"}) + "\n",
                      encoding="utf-8")
    monkeypatch.setenv("LLM_OPENAI_API_KEY", "synthetic-test-credential")

    def no_client(**_):
        pytest.fail("Budget stop must precede network access")

    monkeypatch.setattr("student_luna.httpx.Client", no_client)
    with pytest.raises(LunaStop, match=r"US\$12"):
        Luna(ledger).batch("write", "Return JSON", [{"id": "synthetic"}])
