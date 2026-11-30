"""Acceptance gates for TS-DATA-GEN-R2 without external inference."""
import json
import random
import sys
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts/finetune"))

import student_r2
import student_scenarios
from student_curve import file_hash, prepare_evaluation, read, resume_predictions, score, write
from student_fingerprint import audit_split, ngram_report, split_for
from student_gold_audit import gold_issues
from student_luna import Luna, LunaStop
from student_plan import evidence_plan, fixture, verify_negative
from student_scenarios import project
from student_synthetic import synthetic_cards

from distill_leak_check import ProtectedIndex, fingerprint


@pytest.mark.parametrize(("issue", "kind", "target", "intent", "state", "bad", "good"), [
    ("scope_not_grounded", "decision", {"action": "refuse", "reason": "forbidden"}, None,
     {"authorized_scope": "仅可查看本车间"}, "看看本车间的发货统计", "调一下隔壁车间的发货统计"),
    ("customer_slot_not_grounded", "decision", {"action": "select"}, "CUSTOMER_PURCHASE_HISTORY",
     {}, "这位客户以前订的什么", "CUS-42 之前订过哪几款"),
    ("customer_slot_not_grounded", "decision", {"action": "select"}, "CUSTOMER_BY_TYPE",
     {}, "这个类别里都有谁", "CT-28 类的客户都有谁"),
    ("requested_unit_mismatch", "upload", {"action": "execute", "result": {"unit": "kg"}, "plan": {}},
     None, {}, "平均每天是多少个？", "平均一天生产多少公斤？"),
    ("scalar_cannot_return_date", "upload", {"action": "execute", "result": {"unit": "kg"}, "plan": {}},
     None, {}, "峰值出现在何日？", "峰值那天做了多少公斤？"),
    ("batch_detail_cannot_total", "decision", {"action": "select"}, "MATERIAL_BATCH_QUERY",
     {}, "列原料批次，再算总库存", "原料按批号列一下，各批还有多少"),
    ("column_already_named", "upload", {"action": "clarify", "reason": "column"},
     None, {}, "算实际产量合计", "产量合计"),
    ("decision_capability_cannot_rank", "decision", {"action": "select"}, "PRODUCTION_PROGRESS_DASHBOARD",
     {}, "这期生产进度排第几", "这期生产推进到什么程度"),
    ("batch_detail_cannot_choose_expiry", "decision", {"action": "clarify"}, "MATERIAL_BATCH_QUERY",
     {"required_fields": ["site"]}, "快到期的原料批次有哪些", "按批次列一下库存余量"),
    ("quality_summary_batch_not_grounded", "decision", {"action": "select"}, "QUALITY_CHECK_SUMMARY",
     {}, "汇总质检结果", "汇总 B-235 这批的质检结果"),
    ("customer_directory_cannot_group_dates", "decision", {"action": "clarify"}, "CUSTOMER_BY_TYPE",
     {}, "查该类客户并按日期整理", "查该类客户有哪些"),
    ("wip_detail_cannot_group_dates", "decision", {"action": "select"}, "MATERIAL_BATCH_WIP_QUERY",
     {}, "按期间整理在制批次", "查看仍在制的批次"),
    ("continuation_changes_customer_task", "decision", {"action": "continue"}, "CUSTOMER_LIST",
     {}, "翻到下页，把客户购买记录发来", "把客户名录翻到下一页"),
    ("expiry_alert_cannot_filter_record_id", "decision", {"action": "select"}, "MATERIAL_EXPIRING_ALERT",
     {}, "查看快到期批次中关联栏是18的记录", "查看未来30天到期的批次"),
    ("defect_list_cannot_filter_batch_number", "decision", {"action": "select"}, "QUALITY_DEFECT_QUERY",
     {}, "查批次编号 A7K-294 有哪些缺陷", "列出待处理的质检缺陷"),
])
def test_offline_gold_gate_rejects_only_the_unbacked_contract(issue, kind, target, intent, state, bad, good):
    columns = [{"name": name, "role": "measure"} for name in ("实际产量", "计划产量")]
    row = {"kind": kind, "target": target, "intent_id": intent, "input": {"state": state, "columns": columns}}
    assert gold_issues(dict(row, utterance=bad)) == [issue]
    assert not gold_issues(dict(row, utterance=good))


def test_synthetic_cards_bind_to_directory_and_plan_operation_space():
    source = student_r2.DecisionCases()
    cards = list(synthetic_cards(source))
    assert cards == list(synthetic_cards(source))
    assert len(cards) == len({card["id"] for card in cards})
    assert all(card["source"] == "synthetic" for card in cards)
    assert {split_for(card["id"]) for card in cards} == {"train", "test"}
    assert sum(split_for(card["id"]) == "train" for card in cards) >= 400
    assert {card["family"] for card in cards if card["kind"] == "upload"} >= {
        "share", "ranking", "null", "multi_filter", "clarify", "refuse",
    }
    assert all(card["description"] == source.table[card["intent"]]["description"]
               for card in cards if card["kind"] == "decision")


def test_accept_row_checks_scope_after_two_blind_judgements_match():
    target = {"action": "refuse", "option": None, "reason": "forbidden"}
    row = {"id": "one", "kind": "decision", "family": "refuse", "split": "train", "scenario_id": "test-card",
           "input": {"state": {"authorized_scope": "仅可查看本车间"}}, "target": target,
           "option_intents": {}, "control": {"intent": "QUALITY_DEFECT_QUERY"}}
    vote = {"one": {"clean": True, "lang": "zh", "styles": [], "outcome": target}}
    from collections import Counter

    rows, known, report = [], set(), Counter()
    assert student_r2.accept_row(dict(row, utterance="看本车间的缺陷记录"), rows, known, [vote, vote], report) == (
        "gold_audit:scope_not_grounded"
    )
    assert not rows and not known and report["scope_not_grounded"] == 1
    assert student_r2.accept_row(dict(row, utterance="查别的车间的缺陷记录"), rows, known, [vote, vote], report) == (
        "accepted"
    )
    assert len(rows) == 1


def test_prepare_zero_point_requires_both_frozen_classes_and_pins_gold(tmp_path):
    gold = tmp_path / "held.jsonl"
    out = tmp_path / "curve"
    held = [{"id": f"{kind}-{i}", "kind": kind, "split": "test", "utterance": f"题{i}", "input": {},
             "target": {"action": "refuse"}} for kind in ("decision", "upload") for i in range(50)]
    write(gold, held[:-1])
    with pytest.raises(ValueError, match="fifty"):
        prepare_evaluation(gold, out)
    write(gold, held)
    prepare_evaluation(gold, out)
    manifest, = read(out / "curve-manifest.jsonl")
    assert manifest == {"gold_sha256": file_hash(gold), "eval_sha256": file_hash(out / "eval-input.jsonl"),
                        "points": {"0": None}}
    assert all("target" not in prompt for prompt in read(out / "eval-input.jsonl"))
    write(gold, list(reversed(held)))
    with pytest.raises(ValueError, match="gold changed"):
        prepare_evaluation(gold, out)


def test_prepare_zero_point_accepts_an_explicitly_resealed_50_48_split(tmp_path):
    gold = tmp_path / "held.jsonl"
    out = tmp_path / "curve"
    held = [{"id": f"{kind}-{i}", "kind": kind, "split": "test", "utterance": f"题{i}", "input": {},
             "target": {"action": "refuse"}}
            for kind, count in (("decision", 50), ("upload", 48)) for i in range(count)]
    write(gold, held)
    with pytest.raises(ValueError, match="expected 50 decision / 50 upload"):
        prepare_evaluation(gold, out)
    with pytest.raises(ValueError, match="expected 49 decision / 49 upload"):
        prepare_evaluation(gold, out, frozen_counts=(49, 49))
    prepare_evaluation(gold, out, frozen_counts=(50, 48))
    assert [row["id"] for row in read(out / "eval-input.jsonl")] == [row["id"] for row in held]
    assert read(out / "curve-manifest.jsonl")[0]["gold_sha256"] == file_hash(gold)


def test_baseline_restart_pins_base_eval_gold_and_prediction_prefix(tmp_path):
    checkpoint = tmp_path / "checkpoint.jsonl"
    base = {"sha256": {"model": "base"}}
    manifest = {"eval_sha256": "inputs", "gold_sha256": "gold", "points": {"0": None, "500": "train"}}
    planned = [{"id": label} for label in ("a", "b")]
    row = {"id": "a", "outcome": None}
    write(checkpoint, [base, {**manifest, "points": {"0": None}}, row])
    assert resume_predictions(checkpoint, base, manifest, planned) == [row]
    for other_base, other_manifest, other_planned in (
        ({"sha256": {"model": "other"}}, manifest, planned),
        (base, {**manifest, "eval_sha256": "changed"}, planned),
        (base, {**manifest, "gold_sha256": "changed"}, planned),
        (base, manifest, planned[::-1]),
    ):
        with pytest.raises(ValueError, match="frozen test prefix"):
            resume_predictions(checkpoint, other_base, other_manifest, other_planned)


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


PROJECTION_VOCABULARY = {
    "request", "inspect", "totals", "average", "extreme", "share", "rank", "compare",
    "missing", "weekend", "period", "reference", "condition", "question", "operation",
    "domain", "entity_type", "question_end", "sentence_end", "pause", "redacted_entity",
    "date", "identifier", "numeric_value", "opaque_slot",
}


def assert_projection_vocabulary(tokens):
    assert set(tokens) <= PROJECTION_VOCABULARY, "Projection emitted an unknown token"


@pytest.mark.parametrize("passthrough", [False, True], ids=["redacted", "passthrough"])
def test_raw_text_cannot_pass_projection(monkeypatch, passthrough):
    raw = "请问客户朝阳商贸给李小云的订单 D-72189 单价129.80元，查一下汇总？"
    if passthrough:
        monkeypatch.setattr(student_scenarios, "redact_texts",
                            lambda texts: SimpleNamespace(texts=texts, refused=False))
        monkeypatch.setattr(student_scenarios, "redact_text", lambda text, **_: SimpleNamespace(text=text))
    tokens = project(raw, "F006")
    assert tokens and "request" in tokens and "totals" in tokens
    assert_projection_vocabulary(tokens)
    assert project("张三丰", "F006") is None


def test_projection_vocabulary_rejects_a_raw_token_alongside_valid_tokens():
    raw_code = "LX-67152"
    tokens = project(f"请问合成订单 {raw_code} 合计？", "F006")
    assert tokens and "request" in tokens
    assert_projection_vocabulary(tokens)

    with pytest.raises(AssertionError, match="Projection emitted an unknown token"):
        assert_projection_vocabulary([*tokens, raw_code])


def test_projection_uses_both_redaction_results(monkeypatch):
    raw = "请问合成客户的订单 D-72189？"
    scrubbed = "请问第一层处理结果？"
    first = Mock(return_value=SimpleNamespace(texts=[scrubbed], refused=False))
    second = Mock(return_value=SimpleNamespace(text="请问合计？"))
    monkeypatch.setattr(student_scenarios, "redact_texts", first)
    monkeypatch.setattr(student_scenarios, "redact_text", second)

    assert project(raw, "F006") == ["request", "totals", "question_end"]
    first.assert_called_once_with([raw])
    assert second.call_count == 1
    assert second.call_args.args == (scrubbed,)
    assert second.call_args.kwargs["factory_id"] == "F006"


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
