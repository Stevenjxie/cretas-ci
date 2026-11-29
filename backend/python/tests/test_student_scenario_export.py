"""Offline checks at the scenario export CLI boundary."""
import json
from subprocess import CompletedProcess, TimeoutExpired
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


@pytest.mark.parametrize("rows", [
    pytest.param([], id="absent"),
    pytest.param([["none", AUTHORIZED_AT]], id="none"),
    pytest.param([ACTIVE, ACTIVE], id="multiple"),
])
def test_cli_rejects_invalid_initial_authorization(psql, capsys, rows):
    psql.side_effect = [result(*rows)]
    assert_aborted(capsys)
    assert psql.call_count == 1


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
def test_cli_rejects_psql_errors_before_data_query(psql, capsys, outcome):
    psql.side_effect = [outcome]
    assert_aborted(capsys)
    assert psql.call_count == 1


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
