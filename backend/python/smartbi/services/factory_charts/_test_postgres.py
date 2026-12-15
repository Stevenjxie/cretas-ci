"""Disposable PostgreSQL supplied by scripts/ci/run-with-test-postgres.sh."""
import os
from urllib.parse import urlsplit


def workflow_dsn() -> str | None:
    if os.getenv("CRETAS_WORKFLOW_PG_VERIFY") != "true":
        if os.getenv("REQUIRE_FACTORY_CHARTS_PG") == "1":
            raise AssertionError("factory chart tests must run under run-with-test-postgres.sh")
        return None

    dsn = os.getenv("SMARTBI_PG_DSN", "")
    port = urlsplit(dsn).port
    # Match the entire URL, including the random port in the wrapper's JDBC
    # URL. In particular, never allow query parameters to override the host.
    if not port or dsn != f"postgresql://cretas_ci@127.0.0.1:{port}/cretas_workflow_verify_test":
        raise AssertionError("expected the disposable workflow PostgreSQL DSN")
    if os.getenv("CRETAS_WORKFLOW_PG_URL") != f"jdbc:postgresql://127.0.0.1:{port}/cretas_workflow_verify_test":
        raise AssertionError("workflow PostgreSQL endpoints disagree")
    return dsn
