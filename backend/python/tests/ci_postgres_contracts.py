"""Explicit real-PG selection for Python Gate, inside run-with-test-postgres.sh."""
import os
import re
import sys
import uuid
from collections import Counter
from pathlib import Path
from urllib.parse import urlsplit

import psycopg2
import pytest


def prepare():
    sys.path.append(str(Path(__file__).resolve().parents[1] / "smartbi"))
    # Do not let libpq environment defaults (especially PGHOSTADDR or a
    # service file) redirect a connection away from the validated URL.
    for key in list(os.environ):
        if key.startswith("PG"):
            del os.environ[key]
    from smartbi.services.factory_charts._test_postgres import workflow_dsn

    dsn = workflow_dsn()
    if not dsn:
        raise RuntimeError("run inside run-with-test-postgres.sh")
    url = urlsplit(dsn)
    redis = os.environ["SMARTBI_TEST_ANALYSIS_REDIS_URL"]
    if not re.fullmatch(r"redis://127\.0\.0\.1:[1-9][0-9]{0,4}/0", redis) or not urlsplit(redis).port:
        raise ValueError("expected job-local Redis")

    runtime = dsn.replace("cretas_ci@", "smartbi_user@")
    schema = "fadctx27_validation_" + uuid.uuid4().hex[:16]
    os.environ.update(
        POSTGRES_HOST=url.hostname, POSTGRES_PORT=str(url.port), POSTGRES_DB=url.path[1:],
        POSTGRES_USER="smartbi_user", POSTGRES_PASSWORD="", POSTGRES_ADMIN_USER="cretas_ci",
        POSTGRES_ADMIN_PASSWORD="", SMARTBI_RLS_PG_TEST="1",
        FACTORY_ANALYSIS_CONVERSATION_SCHEMA_DSN=runtime, FACTORY_ANALYSIS_CONVERSATION_SCHEMA=schema,
        BLACKLAKE_TEST_ADMIN_DSN=dsn.rsplit("/", 1)[0] + "/blacklake_connector_test_ci",
        BLACKLAKE_TEST_REDIS_URL=redis, TEST_SMARTBI_DSN=runtime, INTEGRATION_PG_DSN=runtime,
    )
    from tests.test_smartbi_sqlalchemy_tenant_guc import migrate_smartbi

    admin = psycopg2.connect(dsn)
    try:
        admin.autocommit = True
        with admin.cursor() as cur:
            cur.execute("CREATE ROLE smartbi_user LOGIN NOSUPERUSER NOBYPASSRLS")
            cur.execute(f"CREATE SCHEMA {schema} AUTHORIZATION smartbi_user")
            cur.execute("CREATE DATABASE blacklake_connector_test_ci")
            migrate_smartbi(cur)
            cur.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO smartbi_user")
            cur.execute("GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO smartbi_user")
            cur.execute("INSERT INTO smart_bi_pg_excel_uploads (id, factory_id) VALUES (3971, 'F001')")
    finally:
        admin.close()


class RequirePass:
    # Guard against selectors silently losing a file or a parametrized case.
    minimum = {
        "test_conversation_store_postgres.py": 1,
        "test_smartbi_sqlalchemy_tenant_guc.py": 27,
        "test_blacklake_storage.py": 25,
        "test_persistence.py": 1,
        "test_data_fabric_e2e.py": 31,
        "test_data_accuracy.py": 6,
    }

    def pytest_sessionfinish(self, session, exitstatus):
        if exitstatus:
            return
        reporter = session.config.pluginmanager.get_plugin("terminalreporter")
        passed = reporter.stats.get("passed", [])
        counts = Counter(Path(report.nodeid.split("::")[0]).name for report in passed)
        skipped = len(reporter.stats.get("skipped", []))
        reporter.write_line(f"PG_CONTRACTS passed={len(passed)} skipped={skipped} files={dict(counts)}")
        if skipped or len(passed) != session.testscollected or any(
            counts[name] < minimum for name, minimum in self.minimum.items()
        ):
            session.exitstatus = pytest.ExitCode.TESTS_FAILED


if __name__ == "__main__":
    prepare()
    raise SystemExit(pytest.main([
        "-v", "--tb=short", "--timeout=90",
        "-k", "not test_smartbi_sqlalchemy_tenant_guc or integration",
        "smartbi/services/factory_charts/test_conversation_store_postgres.py::test_postgres_schema_only_runner_fixture",
        "tests/test_smartbi_sqlalchemy_tenant_guc.py",
        "tests/test_blacklake_storage.py",
        "smartbi/services/materialized_analytics/tests/test_persistence.py::test_persistence_roundtrip_real_db",
        "tests/test_data_fabric_e2e.py",
        "tests/test_data_accuracy.py",
    ], plugins=[RequirePass()]))
