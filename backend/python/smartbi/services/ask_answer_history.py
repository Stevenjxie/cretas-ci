"""B335: stored ask-data answers and their read-time price masking.

Stored payloads are the rendered answer the writer already saw (text, chart
options, table, cache token, feedback state). They are only ever returned to the
same (factory, user, session). Because price permission can be revoked after the
answer was stored, every read re-checks the caller's current price policies:

* the caller lost a policy the writer held  -> strong mask: drop chart options,
  KPI/insight blocks and structured blocks, mask non-operating numeric table
  columns, and hide amounts plus unqualified numbers in prose;
* the caller holds no price policy at all     -> light mask (defence in depth for
  a write-time check that could not be confirmed): hide currency/label anchored
  amounts in prose and mask price-labelled table columns.
"""
from __future__ import annotations

import json
import re
from typing import Any, Iterable

from smartbi.services.insight_price_visibility import (
    OPERATING_MEASURE,
    is_price_label,
    redact_amounts,
)

PRICE_SPECS = ("SALES_OR_FINANCE", "PURCHASE")
SESSION_ID = re.compile(r"^[A-Za-z0-9-]{8,64}$")
MESSAGE_ID = re.compile(r"^[A-Za-z0-9_.:-]{1,80}$")
MAX_PAYLOAD_CHARS = 400_000
MAX_MESSAGES_PER_SESSION = 60
HIDDEN_CELL = "（已隐藏）"

# Only these keys of the client message are persisted; everything else (loading
# flags, analysis requests, pagination tokens, download handles) is dropped.
STORED_KEYS = (
    "id", "role", "content", "timestamp", "query", "origQuery", "source", "templateCode",
    "logId", "cacheToken", "feedbackTarget", "feedbackValue", "incompleteAnswer",
    "incompleteReason", "warning", "autoSourceLabel", "autoSourceUploadId", "sourceUploadId",
    "chartConfig", "charts", "blockCharts", "blocks", "table", "insights",
)
CHART_KEYS = ("chart", "chartConfig", "charts", "blockCharts", "blocks", "insights", "kpis")
_UNIT_SUFFIX = re.compile(r"\s*[（(][^）)]*[）)]\s*$")
_DIGIT = re.compile(r"\d")


def sanitize_message(raw: Any) -> dict[str, Any]:
    if not isinstance(raw, dict):
        raise ValueError("message must be an object")
    role = raw.get("role")
    if role not in {"user", "assistant"} or not isinstance(raw.get("content"), str):
        raise ValueError("message role/content invalid")
    message = {key: raw[key] for key in STORED_KEYS if key in raw and raw[key] is not None}
    if len(json.dumps(message, ensure_ascii=False)) > MAX_PAYLOAD_CHARS:
        raise ValueError("message too large")
    return message


def _operating_column(header: Any) -> bool:
    name = _UNIT_SUFFIX.sub("", str(header or "")).strip()
    return bool(name) and not is_price_label(name) and bool(OPERATING_MEASURE.match(name))


def _column_hidden(header: Any, strong: bool) -> bool:
    return not _operating_column(header) if strong else is_price_label(str(header or ""))


def _mask_cell(value: Any) -> Any:
    if isinstance(value, bool) or value is None:
        return value
    if isinstance(value, (int, float)) or _DIGIT.search(str(value)):
        return HIDDEN_CELL
    return value


def _split_row(line: str) -> list[str]:
    body = line.strip()
    body = body[1:] if body.startswith("|") else body
    body = body[:-1] if body.endswith("|") else body
    return [cell.strip() for cell in body.split("|")]


def _mask_markdown_tables(lines: list[str], strong: bool) -> tuple[list[str], set[int]]:
    out = list(lines)
    table_lines: set[int] = set()
    index = 0
    while index < len(lines):
        if lines[index].lstrip().startswith("|") and index + 1 < len(lines) \
                and re.fullmatch(r"\s*\|?[\s:|-]+\|?\s*", lines[index + 1]) and "-" in lines[index + 1]:
            header = _split_row(lines[index])
            hidden = {col for col, name in enumerate(header) if _column_hidden(name, strong)}
            table_lines.update((index, index + 1))
            row = index + 2
            while row < len(lines) and lines[row].lstrip().startswith("|"):
                cells = _split_row(lines[row])
                cells = [_mask_cell(cell) if col in hidden else cell for col, cell in enumerate(cells)]
                out[row] = "| " + " | ".join(str(cell) for cell in cells) + " |"
                table_lines.add(row)
                row += 1
            index = row
        else:
            index += 1
    return out, table_lines


def mask_text(text: str, *, strong: bool) -> str:
    lines, table_lines = _mask_markdown_tables(text.split("\n"), strong)
    return "\n".join(
        line if number in table_lines else redact_amounts(line, include_unqualified=strong)
        for number, line in enumerate(lines)
    )


def mask_table(table: Any, *, strong: bool) -> Any:
    if not isinstance(table, dict) or not isinstance(table.get("columns"), list):
        return None
    columns = table["columns"]
    hidden = {name for name in columns if _column_hidden(name, strong)}
    rows = table.get("data") if isinstance(table.get("data"), list) else []
    return {
        "columns": columns,
        "data": [
            {key: (_mask_cell(value) if key in hidden else value) for key, value in row.items()}
            for row in rows if isinstance(row, dict)
        ],
    }


def mask_message(payload: dict[str, Any], *, strong: bool) -> dict[str, Any]:
    message = dict(payload)
    if message.get("role") != "assistant":
        return message
    if isinstance(message.get("content"), str):
        message["content"] = mask_text(message["content"], strong=strong)
    if strong:
        for key in CHART_KEYS:
            message.pop(key, None)
    if "table" in message:
        masked = mask_table(message["table"], strong=strong)
        if masked is None:
            message.pop("table")
        else:
            message["table"] = masked
    message["priceMasked"] = True
    return message


def read_mask_mode(stored_specs: Iterable[str], current_specs: Iterable[str]) -> str:
    """'none' | 'light' | 'strong' for one stored row and the caller's current policies."""
    stored, current = set(stored_specs or ()), set(current_specs or ())
    if not stored <= current:
        return "strong"
    if not current:
        return "light"
    return "none"
