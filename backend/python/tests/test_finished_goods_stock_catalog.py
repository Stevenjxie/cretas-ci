import json
from pathlib import Path

from ai.db import _is_write_row, _load_tool_access_modes
from ai.factory_catalog import filter_runtime_rows
from ai.intent_embedding_backfill import build_text


def test_finished_goods_stock_is_an_active_read_candidate():
    data = Path(__file__).resolve().parents[1] / "ai" / "data"
    catalog = json.loads((data / "factory-intent-catalog.json").read_text(encoding="utf-8"))
    code = "REPORT_FINISHED_GOODS_STOCK"
    rows = [r for r in filter_runtime_rows(catalog["canonical_intents"]) if r["intent_code"] == code]
    assert len(rows) == 1
    row = rows[0]
    assert row["is_active"] and row["factory_id"] is None and row["business_type"] == "FACTORY"
    assert row["tool_name"] == "report_finished_goods_stock"
    assert _load_tool_access_modes()[row["tool_name"]] == "READ"
    assert not _is_write_row(row)
    assert build_text(row) is not None
    table = json.loads((data / "intent-domain-table.json").read_text(encoding="utf-8"))
    assert [(r["domain"], r["tool_name"]) for r in table["intents"]
            if r["intent_code"] == code] == [("WAREHOUSE", row["tool_name"])]
