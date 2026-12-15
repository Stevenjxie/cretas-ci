import pytest

from ._test_postgres import workflow_dsn


def test_workflow_requires_wrapper(monkeypatch):
    monkeypatch.delenv("CRETAS_WORKFLOW_PG_VERIFY", raising=False)
    monkeypatch.delenv("REQUIRE_FACTORY_CHARTS_PG", raising=False)
    assert workflow_dsn() is None
    monkeypatch.setenv("REQUIRE_FACTORY_CHARTS_PG", "1")
    with pytest.raises(AssertionError):
        workflow_dsn()


@pytest.mark.parametrize("dsn", [
    "",
    "postgresql://cretas_ci@example.invalid:55439/cretas_workflow_verify_test",
    "postgresql://other@127.0.0.1:55439/cretas_workflow_verify_test",
    "postgresql://cretas_ci@127.0.0.1:55439/other",
    "postgresql://cretas_ci@127.0.0.1:55439/cretas_workflow_verify_test?host=example.invalid",
    "postgresql://cretas_ci@127.0.0.1:55440/cretas_workflow_verify_test",
])
def test_workflow_rejects_unverified_dsn(monkeypatch, dsn):
    monkeypatch.setenv("CRETAS_WORKFLOW_PG_VERIFY", "true")
    monkeypatch.setenv("CRETAS_WORKFLOW_PG_URL", "jdbc:postgresql://127.0.0.1:55439/cretas_workflow_verify_test")
    monkeypatch.setenv("SMARTBI_PG_DSN", dsn)
    with pytest.raises(AssertionError):
        workflow_dsn()
