from hashlib import sha256

from openpyxl import Workbook

from smartbi.services.import_recon_headers import workbook_header_signatures


def test_raw_workbook_identity_preserves_internal_blanks_and_all_sheets(tmp_path):
    book = Workbook()
    book.active.append(["日期", None, "箱数 ~*"])
    # Data can extend further than the header without changing the header signature.
    book.active.append([None, None, None, "extra cell"])
    book.create_sheet("第二张").append(["编码", "批号"])
    book.create_sheet("空表")
    path = tmp_path / "two-sources.xlsx"
    book.save(path)
    raw_day = "%E6%97%A5%E6%9C%9F||%E7%AE%B1%E6%95%B0+%7E*"
    raw_lot = "%E7%BC%96%E7%A0%81|%E6%89%B9%E5%8F%B7"
    assert workbook_header_signatures(path) == sorted(
        sha256(value.encode()).hexdigest() for value in [raw_day, raw_lot]
    )
