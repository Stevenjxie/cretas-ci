"""Append the P2R6 outcome to the private P2 receipt without replacing prior sections."""

import argparse
import hashlib
import json
import os
import subprocess
from datetime import datetime, timezone
from pathlib import Path

from display import EXEMPTIONS, unexpected_hits
from inspect_live import DATABASES, ORIGINAL_SCAN_SHA256
from run import read


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def make_section(work):
    def evidence(name, default=None):
        path = work / f"{name}.json"
        return read(path) if path.exists() else default

    before, after = evidence("scan-before", {}), evidence("scan-gate-pass", evidence("scan-after", {}))
    outcomes = evidence("verification", {})
    api_before, api_after = evidence("api-before", {}), evidence("api-after", {})
    backup = work / "display-backup.json"
    affected = evidence("display-backup", {})
    applied = {database: evidence(f"commit-{database}", []) for database in DATABASES}
    failures = [name for name in ("scope_unchanged", "full_scan_passed", "trace_api_passed", "production_api_passed")
                if not outcomes.get(name)]
    production = api_after.get("production", {})
    blocked_reason = None
    if failures == ["production_api_passed"] and set(production.get("fields", {})) == {"$[].sourceProcessName"}:
        blocked_reason = ("生产批次列表实时从 work_processes.process_name 填充 sourceProcessName。"
                          "按任务裁定保留沙盒报工所依赖的工序名，接口全响应零命中无法通过。")
    return {
        "id": "LSMDEMO-DATA-1128-P2R6",
        "status": "blocked" if failures else "done",
        "blocked_reason": blocked_reason or (f"Incomplete or failed verification: {', '.join(failures)}" if failures else None),
        "recorded_at": datetime.now(timezone.utc).astimezone().isoformat(),
        "worktree": str(Path.cwd()),
        "branch": git("branch", "--show-current"),
        "base_sha": git("rev-parse", "HEAD^"),
        "commit": git("rev-parse", "HEAD"),
        "changed_files": git("diff-tree", "--no-commit-id", "--name-only", "-r", "HEAD").splitlines(),
        "pr": 2371,
        "pr_state_before_delivery": "MERGED",
        "delivery_ref": "refs/heads/codex/lsmdemo-data-1128-p2r5",
        "tenant_proof": evidence("tenant"),
        "full_scan": {
            "query": "scripts/demo-data/lsmdemo/p2r6/fullscan.sql",
            "predicate": "public base tables and views with factory_id; text, varchar and char columns; exact 演示· substring",
            "before_coverage": "The catalog pre-scan covered both databases' tables. The original main database scan also covered both recipe views.",
            "organizer_sql_normalized_sha256": ORIGINAL_SCAN_SHA256,
            "organizer_scan_before": evidence("organizer-rescan"),
            "organizer_scan_after": evidence("organizer-rescan-after"),
            "before": before,
            "after": after,
            "non_exempt_after": unexpected_hits(after),
            "exemptions": {database: {field: {
                "reason": reason, "before": before.get(database, {}).get("hits", {}).get(field),
                "after": after.get(database, {}).get("hits", {}).get(field),
            } for field, reason in fields.items()} for database, fields in EXEMPTIONS.items()},
        },
        "backup": {"path": str(backup), "sha256": hashlib.sha256(backup.read_bytes()).hexdigest() if backup.exists() else None,
                   "rows": {database: len(rows) for database, rows in affected.items()},
                   "retired_rows": {database: sum(row["retired"] for row in rows) for database, rows in affected.items()}},
        "dry_run": evidence("dry-run-verified"),
        "applied": applied,
        "sandbox_baseline": {"evidence": str(work / "sandbox-baseline-verified.json"),
                             "manifest_sha256": evidence("sandbox-baseline-verified", {}).get("manifestSha256"),
                             "dependency": "The six baseline workflow nodes supply processName in sandbox reports. "
                                           "ClerkProcessEntryServiceImpl resolves WorkProcess by exact name first."},
        "smartbi": {"sales_uploads": evidence("provenance", {}).get("sales"),
                    "dynamic_uploads": evidence("provenance", {}).get("uploaded"),
                    "source": "上传 5304 的销售展示名称与上传 5332 的分类展示列已清理。"
                              "保留销售统计用 product_id 和上传原始 row_data。生产事实由租户 ETL 刷新。",
                    "etl": evidence("etl"), "facts_before": evidence("smartbi-facts-before"),
                    "facts_after": evidence("smartbi-facts-after")},
        "api": {"before": api_before, "after": api_after},
        "scope_and_side_effects": {"verdicts": outcomes, "side_effects": evidence("side-effects"),
                                   "write_window": str(work / "write-intent.json"),
                                   "counts_before": str(work / "scope-before.json"),
                                   "counts_after": str(work / "scope-after.json")},
        "evidence_directory": str(work),
    }


def append(path, section):
    original = path.read_bytes()
    source = original.decode("utf-8-sig")
    existing = json.loads(source)
    if "p2r6" in existing:
        raise RuntimeError("Receipt already has p2r6")
    end = source.rfind("}")
    entry = json.dumps({"p2r6": section}, ensure_ascii=False, indent=2)
    updated = source[:end].rstrip() + ",\n" + entry[2:] + source[end + 1:]
    expected = {**existing, "p2r6": section}
    if json.loads(updated) != expected:
        raise RuntimeError("Receipt append changed earlier fields")
    pending = path.with_suffix(".p2r6.tmp")
    encoding = "utf-8-sig" if original.startswith(b"\xef\xbb\xbf") else "utf-8"
    with pending.open("xb") as handle:
        handle.write(updated.encode(encoding))
        handle.flush()
        os.fsync(handle.fileno())
    if path.read_bytes() != original:
        pending.unlink()
        raise RuntimeError("Receipt changed concurrently")
    pending.replace(path)
    if read(path) != expected:
        raise RuntimeError("Receipt readback differs")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", required=True, type=Path)
    args = parser.parse_args()
    section = make_section(args.work / "p2r6")
    append(args.work / "RECEIPT-P2.json", section)
    print(f"p2r6 receipt appended: {section['status']}")


if __name__ == "__main__":
    main()
