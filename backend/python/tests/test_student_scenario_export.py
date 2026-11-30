"""Offline checks at the scenario export CLI boundary."""
import hashlib
import json
import sqlite3
from contextlib import closing
from subprocess import CompletedProcess, TimeoutExpired
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

from common.llm_egress_text import Result
from common.llm_redactor import RedactionResult
from scripts.finetune import student_scenarios as scenarios


AUTHORIZED_AT = "2026-11-28T12:00:00"
ACTIVE = ["private", AUTHORIZED_AT]
TURN = ["TEXT", "请问订单合计？"]
RAW = "请问合成客户私密编号 CX-16521 的订单合计？"
SECRECY_PREDICATE = (
    "NOT EXISTS ( SELECT 1 FROM public.factory_secrecy_settings s WHERE s.factory_id = f.id "
    "AND s.item_code IN ('PROCESS_SECRET','EGRESS_REDACTION','TRAINING_FILTER','CUSTOMER_HELD') "
    "AND s.enabled IS TRUE )"
)


@pytest.fixture
def psql(monkeypatch):
    stub = Mock(side_effect=AssertionError("Unexpected psql call"))
    monkeypatch.setattr(scenarios.subprocess, "run", stub)
    return stub


def result(*rows, returncode=0, mode="on"):
    lines = [mode, *(json.dumps(row) for row in rows)] if mode else []
    return CompletedProcess([], returncode, "\n".join(lines), RAW if returncode else "")


def assert_aborted(capsys):
    assert scenarios.main() == 1
    captured = capsys.readouterr()
    assert captured.out == ""
    assert captured.err == "Scenario export aborted.\n"


def sql_of(call):
    return " ".join(call.kwargs["input"].split())


def assert_consent_predicates(sql):
    assert "SELECT json_build_array(consent_scope, authorized_at)" in sql
    assert "FROM public.training_consent WHERE factory_id = 'F006'" in sql
    assert "withdrawn_at IS NULL" in sql
    assert "authorized_at IS NOT NULL" in sql
    assert "nullif(btrim(contract_no), '') IS NOT NULL" in sql


@pytest.mark.parametrize("scope", ["private", "shared_anon"])
def test_cli_exports_only_after_both_rechecks(psql, capsys, scope):
    consent = [scope, AUTHORIZED_AT]
    psql.side_effect = [
        result(consent), result(TURN, TURN, ["FOLLOWUP", "张三丰"]),
        result(True), result(consent),
    ]

    assert scenarios.main() == 0
    captured = capsys.readouterr()
    assert captured.err == ""
    line, = captured.out.splitlines()
    payload = json.loads(line)
    card, = payload["scenario_cards"]
    assert card["structure"] == ["request", "domain", "totals", "question_end"]
    assert payload["audit"] == {
        "transaction_read_only": True, "scope": "F006", "consent_scope": scope,
        "by_factory": {"F006": 3}, "read": 3, "discarded": 2, "emitted": 1,
        "redaction_or_structure_rejected": 1, "duplicate": 1,
    }

    first, data, secrecy, final = psql.call_args_list
    assert [call.args[0][-1] for call in (first, data, secrecy, final)] == [
        "smartbi_prod_db", "cretas_prod_db", "cretas_prod_db", "smartbi_prod_db",
    ]
    for call in psql.call_args_list:
        assert call.kwargs["capture_output"]
        assert "ON_ERROR_STOP=1" in call.args[0]
        assert sql_of(call).startswith(
            "BEGIN ISOLATION LEVEL REPEATABLE READ; SET TRANSACTION READ ONLY; "
            "SET LOCAL statement_timeout = '12s'; SHOW transaction_read_only;"
        )
        assert sql_of(call).endswith(" ROLLBACK;")
    assert sql_of(first) == sql_of(final)
    assert_consent_predicates(sql_of(first))
    assert "SELECT json_build_array(t.input_kind,t.user_input_export)" in sql_of(data)
    assert "JOIN public.factories f ON f.id = t.factory_id" in sql_of(data)
    assert "WHERE t.factory_id = 'F006' AND t.input_kind IN ('TEXT','FOLLOWUP')" in sql_of(data)
    assert "t.secrecy_mode = 'PLAIN'" in sql_of(data)
    assert SECRECY_PREDICATE in sql_of(data)
    assert f"SELECT to_json({SECRECY_PREDICATE}) FROM public.factories f WHERE f.id = 'F006'" in sql_of(secrecy)


def test_cli_success_output_excludes_source_values(psql, capsys):
    first_values = ("张三", "PO-20261129-07", "85.25", "12.75")
    second_values = ("李四", "PO-20261129-08", "92.25", "18.75")
    template = "请问{}经手的 {} 订单，按 {}℃ 保温 {} 分钟，合计多少？"
    first = template.format(*first_values)
    second = template.format(*second_values)
    psql.side_effect = [
        result(ACTIVE),
        result(["TEXT", first], ["TEXT", second], ["FOLLOWUP", first]),
        result(True),
        result(ACTIVE),
    ]

    assert scenarios.main() == 0
    captured = capsys.readouterr()
    assert captured.err == ""
    payload = json.loads(captured.out)
    assert payload.keys() == {"scenario_cards", "audit"}
    cards = payload["scenario_cards"]
    assert len(cards) == 2
    assert payload["audit"]["emitted"] == 2
    assert payload["audit"]["duplicate"] == 1

    allowed_slot_types = {
        "redacted_entity", "date", "identifier", "numeric_value", "entity_type", "opaque_slot",
    }
    for card in cards:
        assert card.keys() == {"id", "turn_kind", "structure", "slot_types"}
        structure = card["structure"]
        assert card["slot_types"]
        assert set(card["slot_types"]) <= set(structure) & allowed_slot_types
        identity = json.dumps([card["turn_kind"], structure], separators=(",", ":"))
        assert card["id"] == hashlib.sha256(identity.encode("utf-8")).hexdigest()
    assert {card["turn_kind"] for card in cards} == {"TEXT", "FOLLOWUP"}
    assert cards[0]["structure"] == cards[1]["structure"]

    # Decode JSON escapes so the full-output check also covers non-ASCII source values.
    decoded_stdout = json.dumps(payload, ensure_ascii=False)
    for value in (*first_values, *second_values):
        assert value not in captured.out
        assert value not in decoded_stdout


@pytest.mark.parametrize("rows", [
    pytest.param([], id="absent"),
    pytest.param([["none", AUTHORIZED_AT]], id="none"),
    pytest.param([ACTIVE, ACTIVE], id="multiple"),
])
def test_cli_rejects_invalid_initial_authorization(monkeypatch, psql, capsys, rows):
    project = Mock(wraps=scenarios.project)
    monkeypatch.setattr(scenarios, "project", project)
    psql.side_effect = [result(*rows), result(TURN), result(True), result(*rows)]

    assert_aborted(capsys)
    assert psql.call_count == 1
    assert_consent_predicates(sql_of(psql.call_args))
    project.assert_not_called()


def test_cli_rejects_blank_contract(psql, capsys):
    # PostgreSQL excludes the F006 row with a whitespace-only contract.
    psql.side_effect = [result()]
    assert_aborted(capsys)
    assert psql.call_count == 1
    assert "nullif(btrim(contract_no), '') IS NOT NULL" in sql_of(psql.call_args)


@pytest.mark.parametrize("outcome", [
    pytest.param(result(ACTIVE, mode="off"), id="read-only-off"),
    pytest.param(result(mode=""), id="missing-read-only-result"),
    pytest.param(result(ACTIVE, returncode=2), id="psql-error"),
    pytest.param(TimeoutExpired(["psql"], 30, output=RAW), id="psql-timeout"),
])
def test_cli_rejects_psql_errors_before_data_query(monkeypatch, psql, capsys, outcome):
    project = Mock(wraps=scenarios.project)
    monkeypatch.setattr(scenarios, "project", project)
    psql.side_effect = [outcome, result(TURN), result(True), result(ACTIVE)]

    assert_aborted(capsys)
    psql.assert_called_once()
    assert_consent_predicates(sql_of(psql.call_args))
    assert psql.call_args.args[0] == [
        "sudo", "-n", "-u", "postgres", "psql", "-XAtq",
        "-v", "ON_ERROR_STOP=1", "-d", "smartbi_prod_db",
    ]
    project.assert_not_called()


@pytest.mark.parametrize("final", [
    pytest.param([], id="withdrawn"),
    pytest.param([["private", "2026-11-29T12:00:00"]], id="reauthorized"),
    pytest.param([["shared_anon", AUTHORIZED_AT]], id="scope-changed"),
    pytest.param(RuntimeError(RAW), id="query-failed"),
])
def test_cli_aborts_if_consent_changes_after_projection(monkeypatch, psql, capsys, final):
    project = Mock(wraps=scenarios.project)
    monkeypatch.setattr(scenarios, "project", project)
    calls = Mock()
    calls.attach_mock(psql, "query")
    calls.attach_mock(project, "project")
    psql.side_effect = [result(ACTIVE), result(TURN), result(True),
                        final if isinstance(final, Exception) else result(*final)]

    assert_aborted(capsys)
    assert [call[0] for call in calls.mock_calls] == ["query", "query", "project", "query", "query"]


@pytest.mark.parametrize("verification", [
    pytest.param(result(False), id="switch-enabled"),
    pytest.param(result(), id="factory-missing"),
    pytest.param(result(True, returncode=1), id="query-failed"),
])
def test_cli_aborts_if_secrecy_cannot_be_cleared_after_projection(monkeypatch, psql, capsys, verification):
    project = Mock(wraps=scenarios.project)
    monkeypatch.setattr(scenarios, "project", project)
    calls = Mock()
    calls.attach_mock(psql, "query")
    calls.attach_mock(project, "project")

    def respond(_command, *, input, **_kwargs):
        if "public.training_consent" in input:
            return result(ACTIVE)
        if "public.ai_intent_flywheel_turns" in input:
            return result(TURN)
        return verification

    psql.side_effect = respond

    assert_aborted(capsys)
    assert [call[0] for call in calls.mock_calls] == ["query", "query", "project", "query"]


@pytest.mark.parametrize("change_after,expected_exit", [
    ("initial-consent", 1),
    ("final-consent", 0),
    ("secrecy-recheck", 0),
])
def test_cli_follows_snapshot_contract_for_in_flight_changes(psql, capsys, change_after, expected_exit):
    withdrawn = False
    secrecy_enabled = False
    checks = []

    def respond(_command, *, input, **_kwargs):
        nonlocal withdrawn, secrecy_enabled
        if "public.training_consent" in input:
            check = "final-consent" if checks else "initial-consent"
            snapshot = result() if withdrawn else result(ACTIVE)
        elif "public.ai_intent_flywheel_turns" in input:
            check = "source"
            snapshot = result() if secrecy_enabled else result(TURN)
        else:
            check = "secrecy-recheck"
            snapshot = result(not secrecy_enabled)
        checks.append(check)
        # Capture the query result first, then commit the simulated change.
        if check == change_after:
            withdrawn = check != "secrecy-recheck"
            secrecy_enabled = check == "secrecy-recheck"
        return snapshot

    psql.side_effect = respond

    # Steve's 2026-11-29 contract: the current export uses the captured
    # snapshots. It still aborts if the final check observes the withdrawal.
    assert scenarios.main() == expected_exit
    assert checks == ["initial-consent", "source", "secrecy-recheck", "final-consent"]
    assert withdrawn or secrecy_enabled
    captured = capsys.readouterr()
    if expected_exit == 1:
        assert captured.out == ""
        assert captured.err == "Scenario export aborted.\n"
    else:
        assert captured.err == ""
        line, = captured.out.splitlines()
        payload = json.loads(line)
        card, = payload["scenario_cards"]
        assert card["structure"] == ["request", "domain", "totals", "question_end"]
        assert payload["audit"]["emitted"] == 1


def test_cli_does_not_read_business_text_when_consent_was_already_withdrawn(psql, capsys):
    # The initial snapshot excludes the withdrawn grant.
    psql.side_effect = [result()]

    assert_aborted(capsys)
    assert psql.call_count == 1
    assert_consent_predicates(sql_of(psql.call_args))
    assert "public.ai_intent_flywheel_turns" not in sql_of(psql.call_args)


@pytest.fixture
def source_db():
    with closing(sqlite3.connect(":memory:")) as db:
        db.create_function("json_build_array", 2, lambda *values: json.dumps(values))
        db.executescript("""
            ATTACH DATABASE ':memory:' AS public;
            CREATE TABLE public.factories (id TEXT);
            CREATE TABLE public.factory_secrecy_settings (factory_id TEXT, item_code TEXT, enabled BOOLEAN);
            CREATE TABLE public.ai_intent_flywheel_turns
                (id INTEGER, factory_id TEXT, input_kind TEXT, user_input_export TEXT, secrecy_mode TEXT);
            INSERT INTO public.factories VALUES ('F006'), ('F007');
            INSERT INTO public.ai_intent_flywheel_turns VALUES
                (2, 'F007', 'TEXT', '请问另一工厂工单合计？', 'PLAIN'),
                (3, 'F006', 'VOICE', '请问订单合计？', 'PLAIN'),
                (4, 'F006', 'TEXT', '请问保密库存合计？', 'REDACTED');
        """)
        db.execute("INSERT INTO public.ai_intent_flywheel_turns VALUES (1, 'F006', ?, ?, 'PLAIN')", TURN)
        yield db


def source_rows(db, transaction):
    sql = transaction.split("SHOW transaction_read_only;", 1)[1].rsplit("ROLLBACK;", 1)[0]
    return [json.loads(row[0]) for row in db.execute(sql)]


def test_cli_source_excludes_other_factory_and_ineligible_turns(monkeypatch, psql, capsys, source_db):
    project = Mock(wraps=scenarios.project)
    monkeypatch.setattr(scenarios, "project", project)

    def respond(_command, *, input, **_kwargs):
        if "public.ai_intent_flywheel_turns" in input:
            return result(*source_rows(source_db, input))
        if "public.training_consent" in input:
            return result(ACTIVE)
        return result(True)

    psql.side_effect = respond
    assert scenarios.main() == 0
    project.assert_called_once_with(TURN[1], "F006")
    captured = capsys.readouterr()
    assert captured.err == ""
    assert json.loads(captured.out)["audit"]["read"] == 1


@pytest.mark.parametrize("item", ["PROCESS_SECRET", "EGRESS_REDACTION", "TRAINING_FILTER", "CUSTOMER_HELD"])
def test_cli_does_not_read_business_text_when_secrecy_is_already_enabled(monkeypatch, psql, capsys, item, source_db):
    project = Mock(wraps=scenarios.project)
    monkeypatch.setattr(scenarios, "project", project)

    def run_source(_command, *, input, **_kwargs):
        assert source_rows(source_db, input) == [TURN]
        source_db.execute("INSERT INTO public.factory_secrecy_settings VALUES ('F006', ?, TRUE)", (item,))
        return result(*source_rows(source_db, input))

    responses = iter([result(ACTIVE), run_source, result(False)])

    def respond(*args, **kwargs):
        response = next(responses)
        return response(*args, **kwargs) if callable(response) else response

    psql.side_effect = respond
    assert_aborted(capsys)

    project.assert_not_called()
    first, source, secrecy = psql.call_args_list
    assert_consent_predicates(sql_of(first))
    assert "FROM public.ai_intent_flywheel_turns" in sql_of(source)
    assert SECRECY_PREDICATE in sql_of(source)
    assert f"SELECT to_json({SECRECY_PREDICATE}) FROM public.factories" in sql_of(secrecy)


@pytest.mark.parametrize("layer,failure", [
    ("redact_texts", Result(refusal=RAW)),
    ("redact_texts", ValueError(RAW)),
    ("redact_text", ValueError(RAW)),
], ids=["refusal", "egress-exception", "placeholder-exception"])
def test_cli_discards_entire_batch_after_any_redaction_failure(monkeypatch, psql, capsys, layer, failure):
    clean = Result(texts=[TURN[1]]) if layer == "redact_texts" else RedactionResult(text=TURN[1])
    redact = Mock(side_effect=[clean, failure])
    monkeypatch.setattr(scenarios, layer, redact)
    # Valid final checks ensure a regression that skips the bad row would print
    # the first card and a success audit.
    psql.side_effect = [
        result(ACTIVE), result(TURN, ["FOLLOWUP", RAW]), result(True), result(ACTIVE),
    ]

    assert_aborted(capsys)
    assert redact.call_count == 2
    assert psql.call_count == 2
