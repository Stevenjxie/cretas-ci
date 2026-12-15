"""Contract tests for the Source Hygiene pytest plugin."""
from pathlib import Path

from scripts.ci.script_collection import direct_tests, inventory, orphans


def test_inventory_includes_itself_and_both_patterns(tmp_path):
    assert Path(__file__).resolve() in inventory(Path.cwd())
    for name in ("scripts/test_root.py", "scripts/new/sub/orphan_test.py",
                 "scripts/new/test_sub.py", "scripts/new/helper.py"):
        path = tmp_path / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.touch()
    assert {p.name for p in inventory(tmp_path)} == {
        "test_root.py", "orphan_test.py", "test_sub.py",
    }


def test_direct_runner_requires_real_blocking_command(tmp_path):
    flow = tmp_path / "flow.yml"
    flow.write_text("""
on: pull_request
jobs:
  check:
    steps:
      - run: python3 scripts/test_good.py
      - run: echo python scripts/test_echo.py
      - run: python scripts/test_masked.py || true
      - run: python scripts/test_disabled.py
        if: false
      - run: python scripts/test_optional.py
        continue-on-error: true
      - run: python -m pytest --collect-only scripts/test_dry.py
""", encoding="utf-8")
    assert direct_tests(flow) == {"scripts/test_good.py"}


def test_orphan_until_collected_or_directly_invoked(tmp_path):
    flows = tmp_path / ".github/workflows"
    flows.mkdir(parents=True)
    (flows / "source-hygiene.yml").write_text("jobs: {}", encoding="utf-8")
    ops = flows / "ops-script-tests.yml"
    ops.write_text("jobs: {}", encoding="utf-8")
    dummy = tmp_path / "scripts/ci/test_dummy.py"
    dummy.parent.mkdir(parents=True)
    dummy.touch()
    assert orphans(tmp_path, set()) == ["scripts/ci/test_dummy.py"]
    assert not orphans(tmp_path, {dummy})
    ops.write_text("jobs: {check: {steps: [{run: python scripts/ci/test_dummy.py}]}}", encoding="utf-8")
    assert not orphans(tmp_path, set())
