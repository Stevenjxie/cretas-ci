"""Exercise nightly selection, Surefire diagnostics and the global verdict without Java."""
import os
from pathlib import Path

import pytest
import yaml

import java_nightly as nightly
import nightly_pg


WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/java-full-nightly.yml"
FLOW = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))
JOB = FLOW["jobs"]["full-suite"]
AGG = FLOW["jobs"]["aggregate"]
SUMMARY, UPLOAD = JOB["steps"][-2:]


def test_call_and_matrix():
    assert FLOW[True]["workflow_call"] == {"inputs": {"write_baseline": {"type": "boolean", "default": False}}}
    assert JOB["strategy"] == {"fail-fast": False, "matrix": {"shard": list(range(nightly.N))}}
    assert AGG["needs"] == "full-suite" and AGG["if"] == "always()"
    assert JOB["steps"][:2] == AGG["steps"][:2]
    assert JOB["env"]["CRETAS_JAVA_NIGHTLY_XMX"] == "6g"
    run = next(step["run"] for step in JOB["steps"] if step.get("id") == "full-suite")
    assert "run-with-test-postgres.sh" in run and "/usr/bin/time -v" in run
    assert 'NIGHTLY_TESTS:+,$NIGHTLY_TESTS' in run and 'SHARD:-0' in run
    assert run.count("spring.test.context.cache.maxSize=2") == 2
    ratchet = next(step for step in AGG["steps"] if step.get("id") == "ratchet")
    assert "github.event_name != 'pull_request' && inputs.write_baseline" in ratchet["run"]
    assert "steps.ratchet.outputs.rc == '1'" in AGG["steps"][-1]["if"]
    assert "exit 2" in AGG["steps"][-2]["run"]
    for i in range(nightly.N):
        assert JOB["outputs"][f"s{i}"] == "${{ steps.measure.outputs.s%d }}" % i
        assert ratchet["env"][f"S{i}"] == "${{ needs.full-suite.outputs.s%d }}" % i


def test_diagnostics_after_verdict():
    for step in (SUMMARY, UPLOAD):
        assert step["if"] == "always()"
    assert UPLOAD["continue-on-error"] is True
    assert '$GITHUB_STEP_SUMMARY' in SUMMARY["run"]
    assert UPLOAD["with"]["name"] == "java-full-surefire-xml-${{ matrix.shard }}"
    assert UPLOAD["with"]["retention-days"] == 7
    assert UPLOAD["with"]["compression-level"] > 0


def test_maven_retries():
    runs = [s.get("run", "") for s in JOB["steps"]]
    calls = [line for run in runs for line in run.splitlines() if '"$MVN"' in line and "-B" in line]
    assert len(calls) == 4 and "validate" in calls[0]
    for call in calls:
        assert "-Daether.connector.http.retryHandler.count=3" in call
        assert "-Daether.connector.http.connectionMaxTtl=60" in call
    assert "nightly_pg.py" in calls[-1]
    assert SUMMARY["env"]["PG_OUTCOME"] == "${{ steps.pg-suite.outcome }}"


def test_discovery():
    assert nightly.declared_name("class ProcessTimeLimitControllerViewTest {",
                                 "ProcessTimeLimitControllerViewContractTest") == "ProcessTimeLimitControllerViewTest"
    assert nightly.PG_GATE.search('@EnabledIfEnvironmentVariable(named = "CRETAS_WORKFLOW_PG_VERIFY", matches="true")')
    assert nightly.PG_GATE.search('Assumptions.assumeTrue("true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY")),')
    assert nightly.PG_GATE.search('assumeTrue(System.getenv("CRETAS_WORKFLOW_PG_VERIFY") != null,')
    assert not nightly.PG_GATE.search('boolean verify = "true".equals(System.getenv("CRETAS_WORKFLOW_PG_VERIFY"));')


@pytest.mark.parametrize("mode", ["nested", "missing", "empty", "skipped", "skip-count"])
def test_pg_coverage(tmp_path, mode):
    (tmp_path / "TEST-a.Unit.xml").write_text(
        '<testsuite tests="1"><testcase classname="a.Unit" name="u"><skipped/></testcase></testsuite>')
    if mode != "missing":
        (tmp_path / "TEST-a.Pg.xml").write_text('<testsuite tests="0"/>')
    if mode not in ("missing", "empty"):
        skip = "<skipped/>" if mode == "skipped" else ""
        count = int(mode == "skip-count")
        (tmp_path / "TEST-a.Pg$Inner.xml").write_text(
            f'<testsuite tests="1" skipped="{count}"><testcase classname="a.Pg$Inner" name="p">{skip}</testcase></testsuite>')
    row = nightly.measure(1, ["a.Unit", "a.Pg"], "tree", tmp_path,
                          "Maximum resident set size (kbytes): 123", True, {"a.Pg"})
    assert row["rc"] == (0 if mode == "nested" else 2)


def test_pg_step(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    reports = Path("target/surefire-reports")
    reports.mkdir(parents=True)
    (reports / "TEST-a.Unit.xml").touch()
    calls = []

    def fake_run(args, check):
        assert check and args[1].name == "run-with-test-postgres.sh"
        calls.append(args[-1])
        (reports / "TEST-a.Pg.xml").touch()

    monkeypatch.setattr(nightly_pg.subprocess, "run", fake_run)
    nightly_pg.run(["mvn"], {"a.Pg"})
    assert calls == ["-Dtest=a.Pg"]
    with pytest.raises(ValueError, match="already present"):
        nightly_pg.run(["mvn"], {"a.Pg"})
    with pytest.raises(ValueError, match="coverage mismatch"):
        nightly_pg.run(["mvn"], {"a.Missing"})


def test_pg_fresh_batches_preserve_coverage(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    reports = Path("target/surefire-reports")
    reports.mkdir(parents=True)
    classes = {f"pkg{i}.SameNameTest" for i in range(41)}
    calls = []

    def fake_run(args, check):
        assert check and args[1].name == "run-with-test-postgres.sh"
        assert args[2:-1] == ["mvn", "test", "-DargLine=-Xmx6g"]
        batch = args[-1].removeprefix("-Dtest=").split(",")
        calls.append(batch)
        for name in batch:
            (reports / f"TEST-{name}.xml").touch()
            (reports / f"TEST-{name}$Nested.xml").touch()

    monkeypatch.setattr(nightly_pg.subprocess, "run", fake_run)
    nightly_pg.run(["mvn", "test", "-DargLine=-Xmx6g"], classes)
    assert list(map(len, calls)) == [16, 16, 9]
    assert [name for batch in calls for name in batch] == sorted(classes)


@pytest.mark.parametrize("fault", ["missing", "overwrite", "unexpected"])
def test_pg_batch_fails_before_next_fork(tmp_path, monkeypatch, fault):
    monkeypatch.chdir(tmp_path)
    reports = Path("target/surefire-reports")
    reports.mkdir(parents=True)
    monkeypatch.setattr(nightly_pg, "PG_BATCH_SIZE", 1)
    calls = []

    def fake_run(args, check):
        calls.append(args[-1])
        if len(calls) == 1:
            (reports / "TEST-a.A.xml").touch()
        elif fault != "missing":
            (reports / "TEST-a.B.xml").touch()
            if fault == "overwrite":
                os.utime(reports / "TEST-a.A.xml", (1, 1))
            else:
                (reports / "TEST-a.C.xml").touch()

    monkeypatch.setattr(nightly_pg.subprocess, "run", fake_run)
    with pytest.raises(ValueError, match="coverage mismatch"):
        nightly_pg.run(["mvn"], {"a.A", "a.B", "a.C"})
    assert calls == ["-Dtest=a.A", "-Dtest=a.B"]


def test_restore_uses_owned_cluster_once(tmp_path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    special = "a.Restore"
    calls = []

    def owned(pg_bin, *, nightly_command):
        calls.append(nightly_command)
        path = Path("target/surefire-reports/TEST-a.Restore.xml")
        path.parent.mkdir(parents=True)
        path.touch()

    monkeypatch.setattr(nightly_pg.runpy, "run_path", lambda path: {"TEST_CLASS": special, "run": owned})
    monkeypatch.setattr(nightly_pg.subprocess, "run", lambda args, check: calls.append(args[2]))
    nightly_pg.run(["mvn", "-B", "test"], {special})
    assert calls == ["pip", ["mvn", "-B", "test"]]


def test_partition():
    classes = {f"pkg{i}.SameNameTest" for i in range(200)} | {nightly.R10}
    parts = nightly.partition(classes, {})
    assert parts == nightly.partition(set(reversed(sorted(classes))), {})
    nightly.check_coverage(parts, classes, classes)
    assert sum(map(len, parts)) == len(classes)
    assert set().union(*parts) == classes
    with pytest.raises(ValueError):
        nightly.check_coverage(parts, classes, ["absent"])
    parts[2].append(parts[0][0])
    with pytest.raises(ValueError):
        nightly.check_coverage(parts, classes, classes)
    parts[2].pop()
    parts[2].pop()
    with pytest.raises(ValueError):
        nightly.check_coverage(parts, classes, classes)


@pytest.mark.parametrize("mode", ["complete", "dropped", "empty", "invalid", "instrument"])
def test_summary(tmp_path, mode, monkeypatch, capsys):
    monkeypatch.setenv("HEAD_SHA", "abc123")
    if mode != "empty":
        (tmp_path / "TEST-a.T$Inner.xml").write_text(
            '<testsuite tests="4"><testcase classname="a.T" name="p"/>'
            '<testcase classname="a.T" name="s"><skipped/></testcase>'
            '<testcase classname="a.T$Inner" name="f"><failure/></testcase>'
            '<testcase classname="a.T$Inner" name="e"><error/></testcase></testsuite>')
    if mode == "invalid":
        (tmp_path / "TEST-b.T.xml").write_text("<broken")
    assigned = ["a.T"] if mode != "dropped" else ["a.T", "b.T"]
    row = nightly.measure(0, assigned, "tree", tmp_path, "Maximum resident set size (kbytes): 123",
                          mode != "instrument")
    summary = capsys.readouterr().out
    assert "abc123" in summary and "max RSS 123 KiB" in summary
    assert row["rc"] == (1 if mode == "complete" else 2)
    assert ("**NEW FAILURES**" if mode == "complete" else "**NOT MEASURED**") in summary
    if mode != "empty":
        assert "total 4 · passed 1 · failed 1 · errored 1 · skipped 1" in summary
        assert "a.T$Inner — f (failed), e (errored)" in summary
    else:
        assert "Reports 0" in summary and "a.T" in summary
    if mode == "dropped":
        assert "without a readable report (1)" in summary and "b.T" in summary


@pytest.fixture
def rows(tmp_path, monkeypatch):
    monkeypatch.setattr(nightly, "BASELINE", tmp_path / "known.txt")
    nightly.BASELINE.write_text("a.T.old\n", encoding="utf8")
    return [dict(index=i, digest="tree", assigned=1, reported=1, counts={"passed": 20},
                 rc=0, rss=1000, failing=[], observed=[]) for i in range(nightly.N)]


def combine(rows, write=False, result="success"):
    return nightly.aggregate([["T"]] * nightly.N, "tree",
                             {r["index"]: nightly.encode(r) for r in rows}, result, write)


def test_missing(rows):
    assert combine(rows[:-1]) == 2
    assert combine(rows, result="cancelled") == 2


@pytest.mark.parametrize("change", [dict(reported=0), dict(rc=127), dict(rc=2), dict(digest="other")])
def test_dropped_or_invalid(rows, change):
    rows[2].update(change)
    assert combine(rows, write=True) == 2
    assert nightly.BASELINE.read_text() == "a.T.old\n"


@pytest.mark.parametrize("index", range(nightly.N))
def test_new_red(rows, index, capsys):
    rows[0]["failing"] = ["a.T.old"]
    assert combine(rows) == 0
    rows[index]["failing"].append("b.T.new")
    rows[index]["rc"] = 1
    assert combine(rows) == 1
    assert "b.T.new" in capsys.readouterr().out
    assert combine(rows, write=True) == 0
    assert nightly.ratchet.read_baseline(nightly.BASELINE) == {"a.T.old", "b.T.new"}
    assert nightly.ratchet.read_baseline_total(nightly.BASELINE) == 120


def test_global_minimum(rows):
    nightly.BASELINE.write_text("# 本次共跑 200 个测试\n", encoding="utf8")
    assert combine(rows) == 2



def test_cli_round_trip(tmp_path, monkeypatch, capsys):
    """Run select -> XML -> real output keys -> aggregate, including a destroyed runner."""
    import sys

    parts = [[f"a.T{i}"] for i in range(nightly.N)]
    def plan(pg=None):
        if pg is not None:
            pg.add("a.Pg")
        return [part + ["a.Pg"] if i == 0 else part for i, part in enumerate(parts)], 5

    monkeypatch.setattr(nightly, "plan", plan)
    monkeypatch.setattr(nightly, "digest", lambda _: "tree")
    monkeypatch.setattr(nightly, "ROOT", tmp_path)
    monkeypatch.setattr(nightly, "BASELINE", tmp_path / "known.txt")
    nightly.BASELINE.write_text("", encoding="utf8")
    reports = tmp_path / "target/surefire-reports"
    reports.mkdir(parents=True)
    output = tmp_path / "output"
    summary = tmp_path / "summary"
    for key, value in dict(GITHUB_OUTPUT=output, GITHUB_STEP_SUMMARY=summary, RUNNER_TEMP=tmp_path,
                           MATRIX_RESULT="success", GATE_STATUS="success", SUITE_OUTCOME="success").items():
        monkeypatch.setenv(key, str(value))
    monkeypatch.setenv("PG_OUTCOME", "success")
    for lane in ("full", "pg"):
        (tmp_path / f"java-{lane}-resources.txt").write_text("Maximum resident set size (kbytes): 123")
    for i, (name,) in enumerate(parts):
        monkeypatch.setenv("SHARD", str(i))
        monkeypatch.setattr(sys, "argv", ["nightly", "select"])
        assert nightly.main() == 0
        pg = "a.Pg" if i == 0 else ""
        assert capsys.readouterr().out.splitlines() == [f"NIGHTLY_TESTS={name}", f"NIGHTLY_PG_TESTS={pg}"]
        monkeypatch.setenv("NIGHTLY_PG_TESTS", pg)
        pg_xml = reports / "TEST-a.Pg.xml"
        if pg:
            pg_xml.write_text('<testsuite tests="1"><testcase classname="a.Pg" name="ok"/></testsuite>')
        monkeypatch.setenv("NIGHTLY_TESTS", name)
        xml = reports / f"TEST-{name}.xml"
        xml.write_text('<testsuite tests="20">' + "".join(
            f'<testcase classname="{name}" name="test{n}"/>' for n in range(20)) + '</testsuite>')
        monkeypatch.setattr(sys, "argv", ["nightly", "measure"])
        assert nightly.main() == 0
        xml.unlink()
        pg_xml.unlink(missing_ok=True)
        assert "**OK**" in capsys.readouterr().out
    for line in output.read_text().splitlines():
        key, value = line.split("=", 1)
        monkeypatch.setenv(key.upper(), value)
    monkeypatch.setattr(sys, "argv", ["nightly", "aggregate"])
    assert nightly.main() == 0
    assert "Total 121" in summary.read_text(encoding="utf8")
    monkeypatch.delenv("S2")
    assert nightly.main() == 2
    assert "missing shard 2" in summary.read_text(encoding="utf8")
