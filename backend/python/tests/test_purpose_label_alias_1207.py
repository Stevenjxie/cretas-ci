import json
import logging
import re
import pytest

from ai.matcher.decision import RequestPurpose, parse_request_purpose
from tests.test_purpose_unavailable_write import _app, _post, WRITE


def entry(monkeypatch, raw, no_choice=False):
    app = _app(monkeypatch, 'unresolved')
    matcher = app.state.ai_orchestrator.decision_matcher
    original = matcher._call
    async def call(payload, **kwargs):
        if payload['max_tokens'] == 32:
            return {'choices': [{'message': {'content': raw}}]}
        if payload['max_tokens'] == 1 and no_choice:
            letter = re.search(r'^([A-T])\. CLARIFY：', payload['messages'][1]['content'], re.M).group(1)
            return {'choices': [{'logprobs': {'content': [{'top_logprobs': [{'token': letter, 'logprob': 0.0}]}]}}]}
        return await original(payload, **kwargs)
    monkeypatch.setattr(matcher, '_call', call)
    return _post(app)


@pytest.mark.parametrize('label', ['CLARIFY', 'NEED_CLARIFY', ' clarify '])
def test_alias_entry_restricts_write(monkeypatch, caplog, label):
    with caplog.at_level(logging.INFO):
        result = entry(monkeypatch, json.dumps({'purpose': label}))
    assert result['decisionTrace']['decisionAttempts'][0]['purpose'] == 'UNRESOLVED'
    assert result['bestMatch'] is None and result['requiresConfirmation']
    assert result['timingMs']['purposeConfirmationOnly'] == 1
    assert not result['timingMs'].get('purposeUnavailableWriteToConfirm')
    assert any('purpose_parse=alias' in r.message for r in caplog.records)


@pytest.mark.parametrize('raw', ['{"purpose":"FOO"}', '{"purpose":42}', '{"purpose":"CLARIFY","extra":1}',
                                  '{"purpose":"CLARIFY","write_intent_code":"WORK_PROCESS_TASK_COMPLETE"}'])
def test_invalid_entry_is_unavailable(monkeypatch, raw):
    result = entry(monkeypatch, raw)
    assert result['decisionTrace']['decisionAttempts'][0]['purpose'] == 'UNAVAILABLE'
    assert result['bestMatch']['intentCode'] == WRITE
    assert result['timingMs']['purposeUnavailableWriteToConfirm'] == 1
    assert parse_request_purpose(raw, {WRITE: '报工'}) is None


def test_alias_disabled(monkeypatch):
    monkeypatch.setenv('REQUEST_PURPOSE_LABEL_ALIAS_ENABLED', 'false')
    result = entry(monkeypatch, '{"purpose":"CLARIFY"}')
    assert result['decisionTrace']['decisionAttempts'][0]['purpose'] == 'UNAVAILABLE'


@pytest.mark.parametrize('raw,expected', [('{"purpose":"CLARIFY"}', 'UNRESOLVED'),
                                         ('{"purpose":"NEED_CLARIFY"}', 'UNRESOLVED'),
                                         ('{"purpose":"FOO"}', 'UNAVAILABLE'),
                                         ('{"purpose":42}', 'UNAVAILABLE'),
                                         ('{"purpose":"CLARIFY","extra":1}', 'UNAVAILABLE'),
                                         ('{"purpose":"CLARIFY","write_intent_code":"WORK_PROCESS_TASK_COMPLETE"}', 'UNAVAILABLE')])
def test_clarification_message_from_real_entry(monkeypatch, raw, expected):
    result = entry(monkeypatch, raw, no_choice=True)
    assert result['decisionTrace']['decisionAttempts'][0]['purpose'] == expected
    assert result['requiresConfirmation']
    assert ('稍后重试' in result['clarificationQuestion']) == (expected == 'UNAVAILABLE')


def test_alias_null_code_only_with_catalog():
    raw = '{"purpose":"CLARIFY","write_intent_code":null}'
    assert parse_request_purpose(raw) is None
    assert parse_request_purpose(raw, {WRITE: '报工'}) is RequestPurpose.UNRESOLVED
