"""Exercise the actual nightly summary with synthetic Surefire reports."""
import os
from pathlib import Path
import shutil
import subprocess

import pytest
import yaml


WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/java-full-nightly.yml"
STEPS = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["full-suite"]["steps"]
SUMMARY, UPLOAD = STEPS[-2:]


def test_diagnostics_after_verdict():
    assert "steps.ratchet.outputs.rc == '1'" in STEPS[-3]["if"]
    for step in (SUMMARY, UPLOAD):
        assert step.get("if") == "always()"
        assert step["continue-on-error"] is True
    assert '$GITHUB_STEP_SUMMARY' in SUMMARY["run"]
    assert UPLOAD["with"]["name"] == "java-full-surefire-xml"
    assert UPLOAD["with"]["retention-days"] == 7
    assert UPLOAD["with"]["compression-level"] > 0


@pytest.mark.parametrize("rc,verdict", [("0", "OK"), ("1", "NEW FAILURES"),
                                        ("127", "NOT MEASURED"), ("", "NOT MEASURED")])
def test_summary(tmp_path, rc, verdict):
    baseline = tmp_path / "scripts/ci/pr-unselected-tests-baseline.txt"
    baseline.parent.mkdir(parents=True)
    baseline.write_text("# baseline\nsrc/test/java/a/T.java\nsrc/test/java/b/T.java\n")
    reports = tmp_path / "backend/java/cretas-api/target/surefire-reports"
    reports.mkdir(parents=True)
    if rc:
        (reports / "TEST-a.T$Inner.xml").write_text(
            '<testsuite><testcase name="p"/><testcase name="s"><skipped/></testcase>'
            '<testcase classname="a.T$Inner" name="f"><failure/></testcase>'
            '<testcase classname="a.T$Inner" name="e"><error/></testcase></testsuite>')
    env = dict(os.environ, GITHUB_STEP_SUMMARY="summary.md", HEAD_SHA="abc123",
               RATCHET_RC=rc, SUITE_OUTCOME="success", GATE_STATUS="failure")
    script = tmp_path / "summary.sh"
    script.write_bytes(SUMMARY["run"].encode("utf-8"))
    result = subprocess.run([shutil.which("bash"), "-e", script.name], cwd=tmp_path, env=env)
    assert result.returncode == (0 if rc else 2)
    summary = (tmp_path / "summary.md").read_text(encoding="utf-8")
    assert "abc123" in summary and f"**{verdict}**" in summary
    assert "b.T" in summary
    if rc:
        assert "Reports 1 · total 4 · passed 1 · failed 1 · errored 1 · skipped 1" in summary
        assert "a.T$Inner — f (failed), e (errored)" in summary
        assert "without a readable report (1)" in summary
    else:
        assert "Reports 0" in summary and "a.T" in summary
