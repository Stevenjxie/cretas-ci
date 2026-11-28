"""Check a finished month's source IDs in the real SmartBI ETL projections."""

import argparse
import json
import runpy
from calendar import monthrange
from datetime import date
from pathlib import Path

from p2r3_db import ScopedDatabase


HERE = Path(__file__).resolve().parent
EXPAND = runpy.run_path(str(HERE / "p2r3-expand.py"))
PILOT = EXPAND["PILOT"]
require = PILOT["require"]
save = PILOT["atomically_write"]


def read_month(directory, month, db):
    start = date(2026, month, 1)
    end = min(date(2026, month, monthrange(2026, month)[1]), EXPAND["LAST_DAY"])
    all_batches, all_reports = [], []
    for day, ordinal in EXPAND["lots"](start, end):
        key = f"LSM-{day:%Y%m%d}-{ordinal:02d}"
        source = directory if (day, ordinal) == (PILOT["PILOT_DAY"], 1) else directory / "p2r3-chains" / key
        ledger = json.loads((source / "p2-created-ids.json").read_text(encoding="utf-8"))
        require(ledger["factory_id"] == "LSMDEMO", "Source ledger belongs to a different factory")
        batch = ledger["chains"][key]["batch"]["returned_id"]
        reports = {row["id"] for row in ledger["ids"] if row["key"] == key and row["type"] == "report"}
        require(isinstance(batch, int) and len(reports) == 6 and all(isinstance(ident, int) for ident in reports),
                f"Expected real batch ID and six registered reports for {key}")
        all_batches.append(f"{batch}-{day:%Y%m%d}")
        all_reports.extend(f"{item}-{day:%Y%m%d}" for item in sorted(reports))
    product = PILOT["read_master"](directory / "master-sample.json")["productId"]
    sql = """BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;
        WITH input AS (SELECT split_part(pair, '-', 1) AS src, to_date(split_part(pair, '-', 2), 'YYYYMMDD') AS day
                       FROM unnest(string_to_array(:'batches', '_')) AS pair)
        SELECT jsonb_build_object('kind', 'batch_facts', 'expected', count(*), 'matched', count(f.source_pk),
            'first', min(f.stat_date), 'last', max(f.stat_date), 'missing', coalesce(jsonb_agg(i.src)
              FILTER (WHERE f.source_pk IS NULL OR f.stat_date IS DISTINCT FROM i.day), '[]'))
        FROM input i LEFT JOIN public.fact_production_batch f ON f.factory_id = 'LSMDEMO' AND f.source_pk = i.src;
        WITH input AS (SELECT split_part(pair, '-', 1) AS src, to_date(split_part(pair, '-', 2), 'YYYYMMDD') AS day
                       FROM unnest(string_to_array(:'reports', '_')) AS pair)
        SELECT jsonb_build_object('kind', 'report_facts', 'expected', count(*), 'matched', count(f.source_pk),
            'first', min(f.report_date), 'last', max(f.report_date), 'missing', coalesce(jsonb_agg(i.src)
              FILTER (WHERE f.source_pk IS NULL OR f.report_date IS DISTINCT FROM i.day), '[]'))
        FROM input i LEFT JOIN public.fact_production_report f ON f.factory_id = 'LSMDEMO' AND f.source_pk = i.src;
        SELECT jsonb_build_object('kind', 'daily_gold', 'days', count(DISTINCT stat_date), 'expected', :'days'::int,
            'first', min(stat_date), 'last', max(stat_date), 'batch_count', sum(batch_count))
        FROM public.agg_factory_batch_daily WHERE factory_id = 'LSMDEMO' AND product_type_id = :'product'
          AND stat_date BETWEEN :'start' AND :'end';
        ROLLBACK;"""
    rows = db.rows(sql, {"batches": "_".join(all_batches), "reports": "_".join(all_reports), "start": start.isoformat(),
                         "end": end.isoformat(), "days": (end - start).days + 1, "product": product},
                   database="smartbi_prod_db")
    save(directory / f"p2r3-month-facts-{start:%Y-%m}.json", rows)
    return rows


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("month", type=int, choices=range(6, 12))
    args = parser.parse_args()
    with ScopedDatabase(PILOT["DB_HOST"]) as db:
        rows = read_month(args.directory, args.month, db)
    print(json.dumps(rows, ensure_ascii=True))
    require(all(row["expected"] == row["matched"] and not row["missing"] for row in rows[:2])
            and rows[2]["days"] == rows[2]["expected"], "SmartBI fact membership or per-day coverage differs")


if __name__ == "__main__":
    main()
