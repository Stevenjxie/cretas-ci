"""Raw workbook header identities for Java's import reconciliation guard."""

import hashlib
from pathlib import Path
from urllib.parse import quote_plus


# Same whitespace set as Java String.strip / Character.isWhitespace.
_JAVA_WHITESPACE = "\t\n\v\f\r\x1c\x1d\x1e\x1f \u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2008\u2009\u200a\u2028\u2029\u205f\u3000"
_MAX_COLUMNS = 256


def _signature(values):
    if any(value is not None and not isinstance(value, str) for value in values):
        return None
    columns = [(value or "").strip(_JAVA_WHITESPACE) for value in values]
    while columns and not columns[-1]:
        columns.pop()
    if not columns or len(columns) > _MAX_COLUMNS:
        return None
    # URLEncoder keeps '*' and escapes '~'; urllib quotes them the other way by default.
    encoded = "|".join(quote_plus(column, safe="*").replace("~", "%7E") for column in columns)
    return hashlib.sha256(encoded.encode("utf-8")).hexdigest()


def workbook_header_signatures(path):
    """Read only first physical rows. Keep blank columns between header cells."""
    suffix = Path(path).suffix.lower()
    if suffix == ".xlsx":
        from openpyxl import load_workbook

        book = load_workbook(path, read_only=True, data_only=False, keep_links=False)
        try:
            signatures = set()
            for sheet in book.worksheets:
                cells = next(sheet.iter_rows(min_row=1, max_row=1, max_col=_MAX_COLUMNS + 1), ())
                if any(cell.data_type == "f" for cell in cells):
                    continue
                signatures.add(_signature([cell.value for cell in cells]))
        finally:
            book.close()
    elif suffix == ".xls":
        import xlrd

        book = xlrd.open_workbook(path, on_demand=True)
        try:
            signatures = {
                _signature(sheet.row_values(0, end_colx=_MAX_COLUMNS + 1))
                for sheet in book.sheets() if sheet.nrows
            }
        finally:
            book.release_resources()
    else:
        return []
    return sorted(signatures - {None})
