"""Select, measure and aggregate nightly Java shards. Run from the repository root."""
import argparse
import base64
from collections import Counter, defaultdict
from contextlib import redirect_stdout
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import sys
from types import SimpleNamespace
from xml.etree import ElementTree as ET
import zlib


def script(name):
    return SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name(name))))


selector = script("pr-test-selection.py")
split = script("shard-tests.py")
ratchet = script("java-test-ratchet.py")
ROOT = Path("backend/java/cretas-api")
BASELINE = ROOT / "known-failing-tests.txt"
R10 = "com.cretas.aims.service.config.impl.FactoryConfigServiceImplReorderIT"
N = 6
STATES = ("passed", "failed", "errored", "skipped")
VERDICT = {0: "OK", 1: "NEW FAILURES"}


def partition(classes, weights):
    normal = classes - {R10}
    owners = split.assign_balanced(normal, N, {
        name: weights.get(name.split(".")[-1], split.DEFAULT_WEIGHT) for name in normal
    })
    owners[R10] = 0
    return [sorted(c for c, owner in owners.items() if owner == i) for i in range(N)]


def check_coverage(parts, classes, required):
    assigned = Counter(c for part in parts for c in part)
    if len(parts) != N or not all(parts) or assigned != Counter(classes):
        raise ValueError("partition is not a disjoint cover of discovered classes")
    if not required or any(assigned[c] != 1 for c in required) or R10 not in parts[0]:
        raise ValueError("unselected baseline or R10 coverage mismatch")


PG_GATE = re.compile(
    r'EnabledIfEnvironmentVariable\(\s*named\s*=\s*"CRETAS_WORKFLOW_PG_VERIFY"'
    r'|assumeTrue\(\s*(?:"true"\.equals\(\s*)?System\.getenv\("CRETAS_WORKFLOW_PG_VERIFY"'
)


def declared_name(src, stem):
    # Package-private tests need not match the file name.
    if re.search(r"\bclass\s+" + re.escape(stem) + r"\b", src):
        return stem
    declarations = re.findall(r"(?m)^(?:public\s+)?(?:final\s+)?class\s+(\w+)", src)
    if len(declarations) != 1:
        raise ValueError(f"ambiguous test declaration: {stem}")
    return declarations[0]


def plan(pg=None):
    # Include inherited tests with no annotations of their own (Surefire pom includes).
    paths = set(selector.test_classes("."))
    names = {}
    for path in Path(selector.TEST_ROOT).rglob("*.java"):
        key = path.as_posix()
        if key not in paths and not path.name.endswith(("Test.java", "Tests.java", "IT.java")):
            continue
        src = path.read_text(encoding="utf-8", errors="replace")
        if re.search(r"\babstract\s+class\s+" + re.escape(path.stem) + r"\b", src):
            continue
        package = re.search(r"(?m)^\s*package\s+([\w.]+)\s*;", src)
        names[key] = package[1] + "." + declared_name(src, path.stem)
        if pg is not None and PG_GATE.search(src):
            pg.add(names[key])
    classes = set(names.values())
    if len(classes) != len(names):
        raise ValueError("duplicate fully qualified test name")
    required = [names[p] for p in selector.read_lines(selector.BASELINE)]
    parts = partition(classes, split.read_weights(split.WEIGHTS_FILE) or {})
    check_coverage(parts, classes, required)
    return parts, len(required)


def digest(parts):
    tree = subprocess.check_output(["git", "rev-parse", "HEAD^{tree}"], text=True).strip()
    return hashlib.sha256(json.dumps([tree, parts]).encode()).hexdigest()


def section(title, rows):
    print(f"\n### {title} ({len(rows)})\n")
    for row in rows:
        print("    " + " ".join(row.splitlines()))


def measure(index, assigned, fingerprint, reports, resources, success, pg=frozenset()):
    files = sorted(reports.glob("TEST-*.xml"))
    seen, invalid = set(), []
    skipped_pg = set()
    counts, failures = Counter(), defaultdict(list)
    for path in files:
        try:
            suite = ET.parse(path).getroot()
            cases = list(suite.iter("testcase"))
            if suite.tag != "testsuite" or int(suite.get("tests", "-1")) != len(cases):
                raise ValueError("invalid case count")
        except (ET.ParseError, OSError, ValueError):
            invalid.append(path.name)
            continue
        outer = path.stem.removeprefix("TEST-").split("$")[0]
        # Only a nonempty report credits a class, including its $Nested reports.
        if cases:
            seen.add(outer)
        if outer in pg and (suite.get("skipped", "0") != "0" or suite.find(".//skipped") is not None):
            skipped_pg.add(outer)
        for case in cases:
            cls = case.get("classname") or suite.get("name") or path.stem[5:]
            state = next((label for tag, label in [("error", "errored"), ("failure", "failed"),
                         ("skipped", "skipped")] if case.find(tag) is not None), "passed")
            counts[state] += 1
            if state in ("failed", "errored"):
                failures[cls].append(f"{case.get('name', '?')} ({state})")

    missing = sorted(set(assigned) - seen)
    rss = re.findall(r"Maximum resident set size \(kbytes\):\s*(\d+)", resources)
    peak = max(map(int, rss), default=0)
    failing, total, executed = ratchet.collect(reports) if not invalid else (set(), 0, set())
    known = ratchet.read_baseline(BASELINE)
    rc = int(bool(failing - known))
    if skipped_pg or not success or missing or invalid or not total or not peak or seen - set(assigned):
        rc = 2
    print(f"## Java full suite · shard {index} · **{VERDICT.get(rc, 'NOT MEASURED')}**")
    print(f"Head {os.getenv('HEAD_SHA')} · suite {os.getenv('SUITE_OUTCOME')} · gates {os.getenv('GATE_STATUS')}")
    print(f"\nAssigned {len(assigned)} · reported {len(assigned)-len(missing)} · max RSS {peak or 'unknown'} KiB")
    print(f"\nReports {len(files)} · total {sum(counts.values())} · passed {counts['passed']} · "
          f"failed {counts['failed']} · errored {counts['errored']} · skipped {counts['skipped']}")
    section("Failing classes and methods", [c + " — " + ", ".join(failures[c]) for c in sorted(failures)])
    print(f"\nPG assigned {len(pg)} · reported {len(pg & seen)} · classes with skips {len(skipped_pg)}")
    section("PG classes with skipped tests", sorted(skipped_pg))
    section("Assigned classes without a readable report", missing)
    if invalid or seen - set(assigned):
        section("Invalid or unexpected reports", invalid + sorted(seen - set(assigned)))
    return dict(index=index, digest=fingerprint, assigned=len(assigned), reported=len(assigned)-len(missing),
                counts=dict(counts), rss=peak, rc=rc, failing=sorted(failing), observed=sorted(known & executed))


def encode(row):
    # One env var per child in aggregate. Stay below Linux MAX_ARG_STRLEN and job output limits.
    value = base64.b64encode(zlib.compress(json.dumps(row).encode())).decode()
    if len(value) > 120000:
        raise ValueError("oversized shard output")
    return value


def aggregate(parts, fingerprint, outputs, result, write):
    counts, failing, observed = Counter(), set(), set()
    known = ratchet.read_baseline(BASELINE)
    problems = [] if result == "success" else [f"matrix result {result}"]
    print("|Shard|Assigned|Reported|Cases|Failed|Errors|Skipped|Max RSS KiB|Verdict|")
    print("|---|---|---|---|---|---|---|---|---|")
    for i, part in enumerate(parts):
        if not outputs.get(i):
            problems.append(f"missing shard {i}")
            print(f"|{i}|{len(part)}|?|?|?|?|?|?|NOT MEASURED|")
            continue
        row = json.loads(zlib.decompress(base64.b64decode(outputs[i], validate=True)))
        c = Counter(row["counts"])
        rc = row["rc"]
        if (row["index"] != i or row["digest"] != fingerprint or row["assigned"] != len(part)
                or row["reported"] != len(part) or not sum(c.values()) or not row["rss"] or rc not in VERDICT
                or rc != int(bool(set(row["failing"]) - known))):
            problems.append(f"invalid shard {i}")
            rc = 2
        print(f"|{i}|{len(part)}|{row['reported']}|{sum(c.values())}|{c['failed']}|{c['errored']}|"
              f"{c['skipped']}|{row['rss']}|{VERDICT.get(rc, 'NOT MEASURED')}|")
        counts.update(c)
        failing.update(row["failing"])
        observed.update(row["observed"])
    total = sum(counts.values())
    print(f"\nTotal {total} · " + " · ".join(f"{k} {counts[k]}" for k in STATES))
    section("New failures", sorted(failing - known))
    if problems:
        section("NOT MEASURED", problems)
        return 2
    args = SimpleNamespace(baseline=BASELINE, write_baseline=write, min_tests=ratchet.MIN_TESTS, min_ratio=ratchet.MIN_RATIO)
    return ratchet.evaluate(args, failing, total, observed | failing)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["select", "measure", "aggregate"])
    parser.add_argument("--write-baseline", action="store_true")
    args = parser.parse_args()
    env = os.environ
    if args.action == "aggregate":
        with open(env["GITHUB_STEP_SUMMARY"], "a", encoding="utf8") as summary, redirect_stdout(summary):
            parts, required = plan()
            fingerprint = digest(parts)
            print(f"## Java full suite · {sum(map(len, parts))} assigned · {required} PR unselected covered\n")
            rc = aggregate(parts, fingerprint, {i: env.get(f"S{i}") for i in range(N)},
                           env["MATRIX_RESULT"], args.write_baseline)
            print(f"\n**{VERDICT.get(rc, 'NOT MEASURED')}**")
        print(Path(env["GITHUB_STEP_SUMMARY"]).read_text(encoding="utf8"))
        return rc
    gated = set()
    parts, _ = plan(gated)
    fingerprint = digest(parts)
    i = int(env["SHARD"])
    pg = gated.intersection(parts[i])
    pg_tests = ",".join(sorted(pg))
    selected = ",".join(c for c in parts[i] if c != R10 and c not in pg)
    if args.action == "select":
        print("NIGHTLY_TESTS=" + selected)
        print("NIGHTLY_PG_TESTS=" + pg_tests)
        return 0
    path = Path(env["RUNNER_TEMP"]) / "java-full-resources.txt"
    ok = env["SUITE_OUTCOME"] == env["GATE_STATUS"] == "success" and env.get("NIGHTLY_TESTS") == selected
    ok = ok and env.get("PG_OUTCOME") == "success" and env.get("NIGHTLY_PG_TESTS") == pg_tests
    pg_path = path.with_name("java-pg-resources.txt")
    resources = "\n".join(p.read_text() for p in (path, pg_path) if p.exists())
    row = measure(i, parts[i], fingerprint, ROOT / "target/surefire-reports",
                  resources, ok and path.exists() and pg_path.exists(), pg)
    with open(env["GITHUB_OUTPUT"], "a") as out:
        print(f"s{i}={encode(row)}", file=out)
    return 2 if row["rc"] == 2 else 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"NOT MEASURED: {exc}")
        if os.getenv("GITHUB_STEP_SUMMARY") and "aggregate" in sys.argv:
            with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf8") as summary:
                print(f"**NOT MEASURED** {exc}", file=summary)
        raise SystemExit(2)
