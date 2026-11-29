"""Verify the prior exact process-name mapping and inspect the live repair constraints."""

import argparse
import json
import re
from pathlib import Path

from readback import PILOT, require
from scan import HERE, MARKER, ScopedDatabase, literal


def exact_names(db, prior_backup):
    prior = json.loads(prior_backup.read_text(encoding="utf-8-sig"))
    expected = prior["changes"]
    require(len(expected) == 18 and all(re.fullmatch(r"[0-9a-f-]{36}", key) for key in expected),
            "Prior backup must contain the 18 reviewed work-process IDs")
    source = {row["id"]: row["name"] for row in prior["local"] if row["id"] in expected}
    require(source.keys() == expected.keys() and len(set(source.values())) == 18
            and all(name.startswith(MARKER) for name in source.values()), "Invalid prior exact names")
    ids = ", ".join(map(literal, sorted(expected)))
    live = db.rows(f"""BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
SELECT jsonb_build_object('id', id, 'name', process_name)
FROM public.work_processes WHERE factory_id = 'LSMDEMO' AND id IN ({ids})
  AND deleted_at IS NULL AND is_active IS TRUE ORDER BY id;
ROLLBACK;""")
    actual = {row["id"]: row["name"] for row in live}
    require(actual == {key: item["processName"] for key, item in expected.items()}
            and len(set(actual.values())) == 18 and all(MARKER not in name for name in actual.values()),
            "Live LSMDEMO names differ from the reviewed P2R7-R2 replacements")
    return [{"id": key, "old_name": source[key], "live_name": actual[key]} for key in sorted(expected)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--prior-backup", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        names = exact_names(db, args.prior_backup)
        inspection = db.rows((HERE / "inspect.sql").read_text(encoding="utf-8"))
    with args.output.open("x", encoding="utf-8") as file:
        json.dump({"exact_name_map": names, "inspection": inspection}, file, ensure_ascii=False, indent=2)
    print(json.dumps({"exact_names_verified": len(names), "inspection": inspection}, ensure_ascii=True))


if __name__ == "__main__":
    main()
