"""Preview and repair the exact 15 LSMDEMO display snapshots left by R2."""

import argparse
import json
from collections import Counter
from pathlib import Path

from r2_apply import backup_sources, packet, read_committed, save, target, transaction, write_window
from readback import PILOT, open_actor, require
from scan import DATABASES, FACTORY, HERE, MARKER, ScopedDatabase, catalog, local_hits, owner_paths, unresolved

TASK = "LSMDEMO-DATA-1128-P2R8-R3"
RUNWAY_MINUTES = 2
APPROVAL = "approval_workflow_instances"
RETURNS = "return_order_items"
VOUCHERS = "voucher_entries"
COLUMNS = {APPROVAL: "context_json", RETURNS: "item_name", VOUCHERS: "description"}
EXPECTED = {
    APPROVAL: {"上海连锁餐饮": 5, "杭州团餐中心": 1, "南京食品经销商": 1, "苏州精品商超": 1},
    RETURNS: {"香辣鸡丁300g": 1, "藤椒掌中宝200g": 1, "酱卤牛肉250g": 3},
    VOUCHERS: {"收款-上海连锁餐饮": 1, "冲减应收-上海连锁餐饮": 1},
}
TIMESTAMP_TRIGGERS = {
    APPROVAL: ("trigger_aw_instances_updated_at", "update_aw_instances_updated_at"),
    RETURNS: ("trigger_return_order_items_updated_at", "update_return_order_items_updated_at"),
}


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def check_baseline(reports):
    expected = {f"{table}.{COLUMNS[table]}": sum(names.values()) for table, names in EXPECTED.items()}
    require(tuple(report["database"] for report in reports) == DATABASES
            and local_hits(reports[0]) == expected and not local_hits(reports[1])
            and not any(unresolved(report) for report in reports), "Fresh scan did not find exactly the reviewed A cohort")


def plan(schema, rows):
    require(owner_paths(schema, APPROVAL) == [()]
            and owner_paths(schema, RETURNS) == [(('return_orders', (('return_order_id', 'id'),)),)]
            and owner_paths(schema, VOUCHERS) == [(('vouchers', (('voucher_id', 'id'),)),)]
            and schema[APPROVAL]["columns"]["context_json"] == "jsonb", "R3 table ownership or JSON type changed")
    changes, counts = {}, {table: Counter() for table in COLUMNS}
    seen = set()
    for row in rows:
        table, row_id, old, current = (row[key] for key in ("table", "id", "old", "current"))
        require(row["source_matches"] is True and current and (table, row_id) not in seen,
                f"Missing or ambiguous LSMDEMO source for {table}/{row_id}")
        seen.add((table, row_id))
        if table == VOUCHERS:
            prefix = next((value for value in ("收款-", "冲减应收-") if old == value + MARKER + current), None)
            require(prefix is not None, f"Unreviewed voucher description for {row_id}")
            replacement = prefix + current
        else:
            require(old == MARKER + current, f"Unreviewed exact name for {table}/{row_id}")
            replacement = current
        require(replacement in EXPECTED[table], f"Unreviewed live master name for {table}/{row_id}")
        counts[table][replacement] += 1
        value = [{"path": ["customerName"], "old": old, "new": replacement}] if table == APPROVAL else replacement
        changes.setdefault(table, []).append({"id": row_id, "digest": row["digest"], "patch": {COLUMNS[table]: value}})
    require(counts == EXPECTED, "Live display snapshots differ from the reviewed 8/5/2 name cohort")
    return changes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env", required=True, type=Path)
    parser.add_argument("--baseline", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--reviewed-plan", type=Path)
    parser.add_argument("--confirm", choices=[TASK])
    args = parser.parse_args()
    if args.confirm and not args.reviewed_plan:
        parser.error("--confirm requires the previously reviewed --reviewed-plan")
    check_baseline(read(args.baseline))
    args.output.mkdir()
    actor, tenant = open_actor(args.env)
    actor.session.close()
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        schema = catalog(db, DATABASES[0])
        rows = db.rows((HERE / "r3_inspect.sql").read_text(encoding="utf-8"))
        changes = plan(schema, rows)
        evidence = {"tenant": tenant, "sources": rows, "changes": changes}
        save(args.output / "plan.json", evidence)
        if args.confirm:
            require(evidence == read(args.reviewed_plan), "Live row digests or sources changed since review")
            sources = {table: ("id", "FROM " + target(schema, table, only=True).format(source=packet(rows)))
                       for table, rows in changes.items()}
            manifest = backup_sources(sources, "display", campaign="p2r8-r3", runway_minutes=RUNWAY_MINUTES)
            require({entry["table"]: set(entry["ids"]) for entry in manifest["files"]}
                    == {table: {row["id"] for row in rows} for table, rows in changes.items()},
                    "Verified backup does not contain all 15 exact rows")
            save(args.output / "backup.json", manifest)
            write_window(runway_minutes=RUNWAY_MINUTES)
            probe = db.rows(transaction(schema, changes, timestamp_triggers=TIMESTAMP_TRIGGERS,
                                        runway_minutes=RUNWAY_MINUTES))
            save(args.output / "rollback-probe.json", probe)
            write_window(runway_minutes=RUNWAY_MINUTES)
            save(args.output / "write-intent.json", {"factoryId": FACTORY, "task": TASK})
            expected = {entry["table"]: entry["digests"] for entry in probe}
            sql = transaction(schema, changes, commit=True, timestamp_triggers=TIMESTAMP_TRIGGERS,
                              runway_minutes=RUNWAY_MINUTES, expected_digests=expected)
            try:
                committed = db.rows(sql)
            except RuntimeError as commit_error:
                # A lost acknowledgement must be reconciled from a new session before any retry.
                with ScopedDatabase(PILOT["DB_HOST"]) as recovery:
                    try:
                        observed = read_committed(recovery, schema, probe, only=True)
                    except RuntimeError:
                        raise commit_error from None
                committed = probe
                save(args.output / "commit-reconciliation.json", {"acknowledged": False, "readback": observed})
            else:
                observed = read_committed(db, schema, committed, only=True)
            save(args.output / "committed.json", committed)
            save(args.output / "readback.json", observed)
            require(committed == probe, "Committed row digests differ from the rollback probe")
        print(json.dumps({"written": bool(args.confirm), "rows": {table: len(rows) for table, rows in changes.items()}}))


if __name__ == "__main__":
    main()
