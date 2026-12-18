"""Regression coverage for the Java sales-order PDF payload contract."""
from __future__ import annotations

import pathlib
import sys
from io import BytesIO

import pytest

_REPO_ROOT_PY = pathlib.Path(__file__).resolve().parent.parent
if str(_REPO_ROOT_PY) not in sys.path:
    sys.path.insert(0, str(_REPO_ROOT_PY))

try:
    from pypdf import PdfReader
    from printing.services.pdf_renderer import render_sales_order
except ModuleNotFoundError as exc:  # pragma: no cover - optional PDF dependencies
    pytest.skip(f"PDF dependencies not available: {exc}", allow_module_level=True)


def _payload(item_count: int = 1) -> dict:
    return {
        "factoryName": "白垩纪食品 — F006",
        "orderNumber": "SO-2026-0001-<safe>",
        "orderDate": "2026-12-16",
        "customerName": "客户 <华东> & 直营店",
        "salesperson": "销售员 & 一组",
        "totalAmount": "12345678901234567890.10",
        "remark": "备注 <请勿当作标签> & 冷链配送",
        "items": [
            {
                "name": f"卤猪蹄-{index} " + "很长产品名" * 12,
                "spec": "规格 <200g> & 长规格" * 5,
                "qty": "1.2300",
                "unit": "袋",
                "unitPrice": "0.10",
                "subtotal": "0.123",
            }
            for index in range(item_count)
        ],
    }


def test_sales_order_uses_raw_java_amount_fields_and_escapes_text():
    pdf = render_sales_order(_payload())
    assert pdf.startswith(b"%PDF")
    text = "\n".join(page.extract_text() or "" for page in PdfReader(BytesIO(pdf)).pages)

    assert "¥12,345,678,901,234,567,890.10" in text
    assert "¥0.10" in text
    assert "¥0.12" in text
    assert "unitPriceFormatted" not in text
    assert "subtotalFormatted" not in text
    assert "<华东>" in text
    assert "&" in text


def test_sales_order_preserves_mask_and_repeats_table_header_across_pages():
    payload = _payload(70)
    payload["totalAmount"] = "—"
    payload["items"][0]["unitPrice"] = "—"
    payload["items"][0]["subtotal"] = "—"
    pdf = render_sales_order(payload)
    reader = PdfReader(BytesIO(pdf))

    assert len(reader.pages) > 1
    text = "\n".join(page.extract_text() or "" for page in reader.pages)
    assert text.count("产品") >= len(reader.pages)
    assert "—" in text


def test_sales_order_without_installed_cjk_font(monkeypatch):
    from printing.services import pdf_renderer
    from reportlab.pdfbase import ttfonts

    def missing_font(*args, **kwargs):
        raise OSError("no system font")

    monkeypatch.setattr(ttfonts, "TTFont", missing_font)
    monkeypatch.setattr(pdf_renderer, "_CHINESE_FONT", None)
    test_sales_order_uses_raw_java_amount_fields_and_escapes_text()
    test_sales_order_preserves_mask_and_repeats_table_header_across_pages()
