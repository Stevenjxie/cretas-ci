"""B615: the match entry's failure branch must not write the user's sentence to the log.

Runs on the real entry function ``ai.api.match_intent``; only ``_do_match`` (model / DB IO) is made to
fail. The failure is still reported (500 INTERNAL_ERROR) and still logged with a stack trace, the
factory and the sentence length, so a broken matcher stays visible.
"""
import asyncio
import json
import logging
from types import SimpleNamespace

from ai import api
from ai.dto import IntentMatchRequest

FACTORY = "F_LOG_PRIVACY"
SENTENCE = "SENTINEL_PRIVATE_SENTENCE 给老张家下五十斤卤鸭腿"


def _call(monkeypatch, caplog):
    async def failing_match(_request, _body):
        raise RuntimeError("matcher down")

    monkeypatch.setattr(api, "_do_match", failing_match)
    request = SimpleNamespace(state=SimpleNamespace(auth_method="internal", factory_id=FACTORY),
                              headers={"X-Correlation-ID": "corr-b615"})
    body = IntentMatchRequest(query=SENTENCE, factoryId=FACTORY, userId="u", role="operator",
                              businessType="FACTORY")
    with caplog.at_level(logging.DEBUG, logger="ai.api"):
        response = asyncio.run(api.match_intent(request, body))
    return response


def test_match_failure_is_reported_and_logged_without_the_sentence(monkeypatch, caplog):
    response = _call(monkeypatch, caplog)

    assert response.status_code == 500
    assert json.loads(response.body)["success"] is False

    failures = [r for r in caplog.records if r.getMessage().startswith("Intent match failed")]
    # positive control: the failure branch really ran and kept the diagnosable facts
    assert len(failures) == 1
    assert failures[0].exc_info is not None
    assert f"factory={FACTORY}" in failures[0].getMessage()
    assert f"query_len={len(SENTENCE)}" in failures[0].getMessage()

    for record in caplog.records:
        assert "SENTINEL_PRIVATE_SENTENCE" not in record.getMessage()
        assert "老张家" not in record.getMessage()
