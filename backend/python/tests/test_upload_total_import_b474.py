"""Exercise the CSV import payload Java persists, then ask against the stored rows."""

from contextlib import closing
import json
from pathlib import Path
import sqlite3

from fastapi import UploadFile
import pytest

from tests.test_upload_r9_overview_permission import _route


@pytest.mark.parametrize("case,amounts", [("CONFLICT", [10, 2, 14, 4, 31]), ("EQUAL", [10, 14])])
async def test_csv_import(monkeypatch, case, amounts):
    from smartbi.api.excel import auto_parse_excel

    path = Path(__file__).parent / "fixtures" / f"QA-ACC-C1211-B474-{case}.csv"
    with path.open("rb") as source:
        parsed = await auto_parse_excel(
            file=UploadFile(filename=path.name, file=source), factory_id="TEST", use_cache=False,
            max_rows=500000, skip_empty_rows=True, calculate_stats=False, transpose=False,
            sheet_index=None, sheetIndex=None, sheet_name=None, sheetName=None, business_type=None,
            header_rows_override=None, headerRowsOverride=None, selected_region_start=None,
            selected_region_end=None, selectedRegionStart=None, selectedRegionEnd=None,
        )
    assert parsed.success, parsed.errorMessage

    # Stand in for DynamicDataPersistenceServiceImpl, which writes previewData.
    with closing(sqlite3.connect(":memory:")) as db:
        db.execute("CREATE TABLE rows (payload TEXT)")
        db.executemany("INSERT INTO rows VALUES (?)", [(json.dumps(row),) for row in parsed.previewData])
        rows = [json.loads(value) for value, in db.execute("SELECT payload FROM rows ORDER BY rowid")]
    assert len(rows) == len(amounts)
    assert [float(row["量"]) for row in rows] == amounts
    if case == "CONFLICT":
        assert rows[-1]["项目"] == "总计"
    plan = {"intent": "compute", "metrics": [{"func": "sum", "col": "量", "name": "量"}], "publish": "exact"}
    answer, _, raw = await _route(monkeypatch, "量合计多少？", rows, plan, granted=True, stream=False)
    assert ("表里可能有合计行，未剔除" in raw) == (case == "CONFLICT")
    if case == "EQUAL":
        assert "24" in answer


def test_parser_keeps_prefixes_and_checks_all_measures_after_skipping_notes():
    from smartbi.services.excel.parser import ExcelParser

    parser = ExcelParser()
    csv = "项目,数量,金额\n合计部,1,20\nTotal Tools,3,30\n注：参考,9,9\n"
    for amount, count in [(50, 2), (51, 3)]:
        parsed = parser.parse_csv((csv + f"合计,4,{amount}\n").encode())
        assert parsed["success"], parsed.get("error")
        assert parsed["rows"] == [["合计部", 1, 20], ["Total Tools", 3, 30], ["合计", 4, amount]][:count]
