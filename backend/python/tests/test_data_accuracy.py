"""Offline ExcelParser → migrated PostgreSQL readback and quick-summary API."""
import json

import pytest
from sqlalchemy import create_engine, text


@pytest.fixture(scope="module")
def workbook(tmp_path_factory):
    from openpyxl import Workbook

    path = tmp_path_factory.mktemp("accuracy") / "Test.xlsx"
    book = Workbook()
    book.remove(book.active)
    for index in range(5):
        sheet = book.create_sheet(f"Store{index}")
        sheet.append(["Product", "Quantity", "Revenue"])
        for row in range(1, 7):
            sheet.append([f"Item{row}", index + row, 12.25 * row + index])
    book.save(path)
    return path


@pytest.fixture(scope="module")
def excel_ground_truth(workbook):
    # Read independently of the application's pandas parser.
    from openpyxl import load_workbook

    book = load_workbook(workbook, read_only=True)
    try:
        truth = {}
        for sheet in book:
            columns, *rows = sheet.values
            truth[sheet.title] = {
                "columns": list(columns), "row_count": len(rows), "col_count": len(columns),
                "numeric_sums": {columns[i]: sum(r[i] for r in rows) for i in (1, 2)},
                "sample_rows": [dict(zip(columns, row)) for row in rows],
            }
        return truth
    finally:
        book.close()


@pytest.fixture(scope="module")
def pg_engine(workbook):
    from smartbi.services.excel_parser import ExcelParser
    from smartbi.services.factory_charts._test_postgres import workflow_dsn

    dsn = workflow_dsn()
    if not dsn:
        pytest.skip("requires the migrated Python Gate cluster")
    engine = create_engine(dsn.replace("cretas_ci@", "smartbi_user@"),
                           connect_args={"options": "-c app.factory_id=F_ACCURACY"})
    try:
        parser = ExcelParser()
        with engine.begin() as conn:
            for index in range(5):
                name = f"Store{index}"
                parsed = parser.parse(workbook.read_bytes(), sheet_name=name)
                assert parsed["success"], parsed.get("error")
                uid = conn.execute(text("""
                    INSERT INTO smart_bi_pg_excel_uploads (factory_id, sheet_name, row_count)
                    VALUES ('F_ACCURACY', :name, :count) RETURNING id
                """), {"name": name, "count": parsed["rowCount"]}).scalar_one()
                for pos, column in enumerate(parsed["headers"]):
                    conn.execute(text("""
                        INSERT INTO smart_bi_pg_field_definitions (upload_id, original_name, display_order)
                        VALUES (:uid, :column, :pos)
                    """), {"uid": uid, "column": column, "pos": pos})
                for pos, row in enumerate(parsed["rows"]):
                    conn.execute(text("""
                        INSERT INTO smart_bi_dynamic_data (factory_id, upload_id, row_index, row_data)
                        VALUES ('F_ACCURACY', :uid, :pos, CAST(:data AS jsonb))
                    """), {"uid": uid, "pos": pos, "data": json.dumps(dict(zip(parsed["headers"], row)))})
        yield engine
    finally:
        engine.dispose()


class TestExcelGroundTruth:
    """8A.0: Verify ground truth fixture itself is valid."""

    def test_ground_truth_loaded(self, excel_ground_truth):
        """Ground truth has multiple sheets from Test.xlsx."""
        assert len(excel_ground_truth) >= 5, (
            f"Expected >=5 sheets, got {len(excel_ground_truth)}"
        )

    def test_ground_truth_structure(self, excel_ground_truth):
        """Each sheet has row_count, col_count, columns, numeric_sums."""
        for name, gt in excel_ground_truth.items():
            assert "row_count" in gt, f"Sheet '{name}' missing row_count"
            assert "col_count" in gt, f"Sheet '{name}' missing col_count"
            assert "columns" in gt, f"Sheet '{name}' missing columns"
            assert "numeric_sums" in gt, f"Sheet '{name}' missing numeric_sums"
            assert "sample_rows" in gt, f"Sheet '{name}' missing sample_rows"


class TestPostgresRowCounts:
    def test_pg_row_counts(self, pg_engine, excel_ground_truth):
        with pg_engine.connect() as conn:
            rows = conn.execute(text("SELECT sheet_name, row_count FROM smart_bi_pg_excel_uploads")).all()
            assert sorted(rows) == sorted((name, gt["row_count"]) for name, gt in excel_ground_truth.items())


class TestPostgresColumnDefinitions:
    def test_pg_columns_superset(self, pg_engine, excel_ground_truth):
        with pg_engine.connect() as conn:
            for name, gt in excel_ground_truth.items():
                columns = conn.execute(text("""
                    SELECT original_name FROM smart_bi_pg_field_definitions f
                    JOIN smart_bi_pg_excel_uploads u ON u.id = f.upload_id
                    WHERE u.sheet_name = :name ORDER BY display_order
                """), {"name": name}).scalars().all()
                assert columns == gt["columns"]


class TestPostgresDataAccuracy:
    def test_pg_sample_row_accuracy(self, pg_engine, excel_ground_truth):
        with pg_engine.connect() as conn:
            for name, gt in excel_ground_truth.items():
                rows = conn.execute(text("""
                    SELECT row_data FROM smart_bi_dynamic_data d
                    JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
                    WHERE u.sheet_name = :name ORDER BY row_index
                """), {"name": name}).scalars().all()
                assert rows == gt["sample_rows"], name


class TestQuickSummaryAccuracy:
    @pytest.mark.asyncio
    async def test_quick_summary_sums(self, monkeypatch, sample_quick_summary_data):
        from fastapi import FastAPI
        from httpx import ASGITransport, AsyncClient
        from smartbi.api import insight
        from tests.java_price_policy_stub import install_price_policy

        app = FastAPI()
        app.include_router(insight.router, prefix="/api/insight")

        @app.middleware("http")
        async def set_identity(request, call_next):
            request.state.auth_method = "jwt"
            request.state.factory_id = "F_ACCURACY"
            request.state.role = "viewer"
            request.state.user_id = 42
            request.state.upload_price_scope = False
            return await call_next(request)

        policy = install_price_policy(monkeypatch, {"UPLOAD": True})
        async with AsyncClient(transport=ASGITransport(app=app), base_url="http://test") as client:
            response = await client.post("/api/insight/quick-summary", json=sample_quick_summary_data)
        assert policy.asked == ["UPLOAD"]
        assert response.status_code == 200
        body = response.json()
        assert body["success"] is True
        sums = {column["name"]: column["sum"] for column in body["columns"] if column.get("sum") is not None}
        for key in ("revenue", "cost"):
            assert sums[key] == sum(row[key] for row in sample_quick_summary_data)
