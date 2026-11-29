"""Plan R2 display changes from the reviewed name history and current masters."""

import argparse
import json
from collections import Counter
from pathlib import Path

from preflight import exact_names
from readback import PILOT
from scan import FACTORY, HERE, MARKER, ScopedDatabase, catalog, ident, literal, owner_paths, owner_select

TARGETS = {
    "factory_material_requisition_items": ("material_name",),
    "sales_delivery_items": ("product_name",),
    "return_order_items": ("item_name",),
    "sales_order_shortage_report": ("available", "total_required", "production_suggestions"),
    "purchase_requisitions": ("requested_items",),
    "purchase_requisition_approval_records": ("items_snapshot",),
    "approval_workflow_instances": ("context_json",),
    "voucher_entries": ("description",),
}
JSON_FIELDS = {"available", "total_required", "production_suggestions", "requested_items",
               "items_snapshot", "context_json"}
JSON_NAME_KEYS = {"productTypeName", "productName", "materialTypeName", "materialName"}


def names(db, root):
    """Check the prior old names by ID against the live LSMDEMO master rows."""
    process = exact_names(db, root / "p2r7-r2/backup.json")
    sources = json.loads((root / "p2r5/sources.json").read_text(encoding="utf-8-sig"))
    display = json.loads((root / "p2r5/display-backup.json").read_text(encoding="utf-8-sig"))
    mapping = {row["old_name"]: row["live_name"] for row in process}
    by_master = {}
    for table in ("product_types", "raw_material_types"):
        old = {row["id"]: row["name"] for row in sources if row.get("kind") == "master"
               and row["table"] == table and (table == "product_types" or MARKER in row["name"])}
        if not old:
            by_master[table] = 0
            continue
        ids = ", ".join(map(literal, old))
        rows = db.rows(f"""BEGIN READ ONLY;
SELECT jsonb_build_object('id', t.id, 'name', t.name) FROM public.{table} t
WHERE t.factory_id = '{FACTORY}' AND t.id IN ({ids}) AND t.deleted_at IS NULL;
ROLLBACK;""")
        if {row["id"] for row in rows} != old.keys():
            raise RuntimeError(f"Prior {table} name IDs do not match live LSMDEMO")
        if table == "product_types":
            certified = {row["name"] for row in rows if row["name"] == old[row["id"]]}
            for item in display:
                previous = item["before"].get("product_name")
                linked = item["sources"].get("product_name")
                current = item["after"].get("product_name")
                if previous and MARKER in previous and linked in certified:
                    # P2R5 intentionally retained the shorter product-family display name.
                    if not current or MARKER in current or mapping.setdefault(previous, current) != current:
                        raise RuntimeError("Conflicting P2R5 product display mapping")
            by_master[table] = len(rows)
            continue
        for row in rows:
            previous, current = old[row["id"]], row["name"]
            if not current or MARKER in current or mapping.setdefault(previous, current) != current:
                raise RuntimeError(f"Conflicting {table} old-to-current mapping")
        by_master[table] = len(rows)
    return mapping, {"work_processes": len(process), **by_master}


def owner_filter(schema, table):
    paths = owner_paths(schema, table)
    if paths == [()]:
        return f"t.factory_id = '{FACTORY}'"
    if not paths:
        raise RuntimeError(f"No tenant ownership for {table}")
    owners = " UNION ".join(owner_select(path) for path in sorted(set(paths)))
    return f"ARRAY({owners}) = ARRAY['{FACTORY}']::text[]"


def marker_filter(columns):
    return "(" + " OR ".join(f"strpos(t.{ident(col)}::text, {literal(MARKER)}) > 0" for col in columns) + ")"


def selection(schema, table, columns):
    return (f"FROM public.{ident(table)} t WHERE {owner_filter(schema, table)} "
            f"AND {marker_filter(columns)}")


def candidates(db, schema):
    sql = ["BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;"]
    for table, columns in TARGETS.items():
        values = ", ".join(f"{literal(col)}, t.{ident(col)}::text" for col in columns)
        sql.append(f"""SELECT jsonb_build_object('table', {literal(table)}, 'id', t.id::text,
    'values', jsonb_build_object({values}),
    'digest', encode(sha256(convert_to(to_jsonb(t)::text, 'UTF8')), 'hex'))
    {selection(schema, table, columns)} ORDER BY t.id;""")
    return db.rows("\n".join([*sql, "ROLLBACK;"]))


def marked_leaves(value, path=()):
    if isinstance(value, dict):
        for key, child in value.items():
            yield from marked_leaves(child, (*path, key))
    elif isinstance(value, list):
        for index, child in enumerate(value):
            yield from marked_leaves(child, (*path, str(index)))
    elif isinstance(value, str) and MARKER in value:
        yield path, value


def inventory(db):
    schema = catalog(db, "cretas_prod_db")
    rows = candidates(db, schema)
    result = Counter()
    for row in rows:
        for column, value in row["values"].items():
            if not value or MARKER not in value:
                continue
            if column in JSON_FIELDS:
                for path, old in marked_leaves(json.loads(value)):
                    pattern = tuple("*" if part.isdigit() else part for part in path)
                    result[row["table"], column, pattern, old] += 1
            else:
                result[row["table"], column, (), value] += 1
    return [{"table": table, "column": column, "path": path, "old": old, "count": count}
            for (table, column, path, old), count in sorted(result.items())]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--work", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    with ScopedDatabase(PILOT["DB_HOST"]) as database:
        mapping, sizes = names(database, args.work)
        shape = inventory(database)
        dependencies = database.rows((HERE / "r2_inspect.sql").read_text(encoding="utf-8"))
    with args.output.open("x", encoding="utf-8") as file:
        json.dump({"mapping": mapping, "inventory": shape, "dependency": dependencies}, file, ensure_ascii=False, indent=2)
    print(json.dumps({"master_counts": sizes, "snapshot_shapes": len(shape)}))
