"""Source Hygiene: require actual pytest items for every offline script test."""
from collections import Counter
from pathlib import Path
import re

import pytest
import yaml


# Exact paths only. Never import device/service clients during pytest discovery.
EXCLUDED = {
    "scripts/test_all_roles.py": "ADB device logins and screenshots",
    "scripts/test_role.py": "ADB device login and logout",
    "scripts/test_role_simple.py": "ADB device login",
    "scripts/test_discriminator.py": "live HTTP metrics reset and inference",
    "scripts/test_intent_e2e.py": "HTTP intent calls at import",
    "scripts/test_response_quality.py": "HTTP model calls at import",
    "scripts/test_v11_optimization.py": "live HTTP login and inference",
    "scripts/tests/test_vision_scheduled_launcher.py": "Windows PowerShell only",
    "scripts/demo-sandbox/tests/test_postgres_restore.py": "needs a dedicated disposable reset database",
}


def inventory(root):
    return {path for pattern in ("test_*.py", "*_test.py")
            for path in (root / "scripts").rglob(pattern) if path.is_file()}


def direct_tests(flow):
    """The two PostgreSQL harnesses run as programs, outside pytest."""
    paths = set()
    for job in yaml.safe_load(flow.read_text(encoding="utf-8"))["jobs"].values():
        if job.get("continue-on-error") or job.get("if") is False:
            continue
        for step in job.get("steps", []):
            if "if" in step or step.get("continue-on-error") or "working-directory" in step:
                continue
            match = re.fullmatch(r"python3? (scripts/(?:[\w.-]+/)*[\w.-]+\.py)",
                                 step.get("run", "").strip())
            if match:
                paths.add(match[1])
    return paths


def orphans(root, collected):
    flows = root / ".github/workflows"
    direct = direct_tests(flows / "ops-script-tests.yml") | direct_tests(flows / "source-hygiene.yml")
    missing = sorted(path.relative_to(root).as_posix() for path in inventory(root) - collected)
    return [name for name in missing if name not in EXCLUDED and name not in direct]


def pytest_collection_finish(session):
    missing = orphans(Path.cwd(), {item.path for item in session.items})
    if missing:
        pytest.exit("Uncollected script tests:\n" + "\n".join(missing), returncode=1)


def pytest_sessionfinish(session, exitstatus):
    reporter = session.config.pluginmanager.get_plugin("terminalreporter")
    counts = Counter(item.path for item in session.items)
    passed = {report.nodeid for report in reporter.stats.get("passed", [])}
    by_file = Counter(item.path for item in session.items if item.nodeid in passed)
    for path, count in sorted(counts.items()):
        reporter.write_line(f"{path.relative_to(Path.cwd())}: collected={count} PASSED={by_file[path]}")
    skipped = len(reporter.stats.get("skipped", []))
    reporter.write_line(f"Script tests: Skipped={skipped}")
    if not exitstatus and (skipped or len(passed) != len(session.items)):
        session.exitstatus = pytest.ExitCode.TESTS_FAILED
