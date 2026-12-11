"""B335: stored ask-data answers and their read-time price masking.

Stored payloads are the rendered answer the writer already saw (text, chart
options, table, cache token, feedback state). They are only ever returned to the
same (factory, user, session). Because price permission can be revoked after the
answer was stored, every read re-checks the caller's current price policies:

* the caller lost a policy the writer held, or the current policies could not be
  determined  -> strong mask: drop chart options, KPI/insight blocks,
  structured blocks and the whole factory-analysis answer (factoryAnswer), mask
  non-operating numeric table columns, and hide amounts plus unqualified numbers
  in prose;
* the caller holds no price policy at all (and the writer held none either)
  -> light mask: hide currency/label anchored amounts in prose and mask
  price-labelled table columns.

A row is only written when the writer's policies are known (see the API): an
unknown lookup must never be recorded as "held nothing".
"""
from __future__ import annotations

import json
import re
from typing import Any, Iterable, Optional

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
# Same values as smartbi.tenant_ctx.PLATFORM_SCOPE / app.smartbi_platform_scope (B655).
PLATFORM_SCOPE = "__platform__"

# Only these keys of the client message are persisted; everything else (loading
# flags, analysis requests, pagination tokens, download handles) is dropped.
STORED_KEYS = (
    "id", "role", "content", "timestamp", "query", "origQuery", "source", "templateCode",
    "logId", "cacheToken", "feedbackTarget", "feedbackValue", "incompleteAnswer",
    "incompleteReason", "warning", "autoSourceLabel", "autoSourceUploadId", "sourceUploadId",
    "chartConfig", "charts", "blockCharts", "blocks", "table", "insights", "factoryAnswer",
)
CHART_KEYS = ("chart", "chartConfig", "charts", "blockCharts", "blocks", "insights", "kpis")
# A question is text only: it never carries rendered data.
_ANSWER_ONLY_KEYS = frozenset(CHART_KEYS) | {"table", "factoryAnswer"}
# Factory-analysis answers (FactoryAnalysisChat) keep their structured response as the
# writer saw it. It was already masked by the writer's permission when generated, so it
# has no per-field read mask: it is returned whole when the reader still holds every
# policy the writer held, and removed whole otherwise (see mask_message).
FACTORY_ANALYSIS_SOURCE = "factory-analysis"
FACTORY_ANSWER_KEYS = (
    "recommendations", "facts", "metadata", "scopeKey", "status", "limitations",
    "sourceErrors", "followUps", "clarification", "clarificationHasSubjects",
)
MAX_FACTORY_ANSWER_BYTES = 256 * 1024
FEEDBACK_KEYS = ("feedbackTarget", "feedbackValue")
_UNIT_SUFFIX = re.compile(r"\s*[（(][^）)]*[）)]\s*$")
_DIGIT = re.compile(r"\d")


def sanitize_message(raw: Any) -> dict[str, Any]:
    if not isinstance(raw, dict):
        raise ValueError("message must be an object")
    role = raw.get("role")
    if role not in {"user", "assistant"} or not isinstance(raw.get("content"), str):
        raise ValueError("message role/content invalid")
    message = {
        key: raw[key] for key in STORED_KEYS
        if key in raw and raw[key] is not None and not (role == "user" and key in _ANSWER_ONLY_KEYS)
    }
    if "factoryAnswer" in message:
        answer = _factory_answer(message["factoryAnswer"]) if raw.get("source") == FACTORY_ANALYSIS_SOURCE else None
        if answer is None:
            message.pop("factoryAnswer")
        else:
            message["factoryAnswer"] = answer
    if len(json.dumps(message, ensure_ascii=False)) > MAX_PAYLOAD_CHARS:
        raise ValueError("message too large")
    return message


def _factory_answer(raw: Any) -> Optional[dict[str, Any]]:
    """Allow-listed factory-analysis fields; None when absent, malformed or over the size cap.

    Over the cap only the text is kept: a partial structure could not be told apart
    from a complete one on read-back.
    """
    if not isinstance(raw, dict):
        return None
    answer = {key: raw[key] for key in FACTORY_ANSWER_KEYS if raw.get(key) is not None}
    if not answer or len(json.dumps(answer, ensure_ascii=False).encode("utf-8")) > MAX_FACTORY_ANSWER_BYTES:
        return None
    return answer


def feedback_patch(raw: Any) -> dict[str, Any]:
    """Feedback fields of a message that was read back masked (the only part written back)."""
    if not isinstance(raw, dict):
        raise ValueError("message must be an object")
    patch = {key: raw[key] for key in FEEDBACK_KEYS if raw.get(key) is not None}
    if len(json.dumps(patch, ensure_ascii=False)) > 2_000:
        raise ValueError("feedback too large")
    return patch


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
                # A cell past the header has no label to clear it: hidden under the strong mask.
                cells = [
                    _mask_cell(cell) if col in hidden or (strong and col >= len(header)) else cell
                    for col, cell in enumerate(cells)
                ]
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
    rows = table.get("data") if isinstance(table.get("data"), list) else []
    # Decide per row key, not per declared column: a key missing from `columns` is judged the same way.
    return {
        "columns": table["columns"],
        "data": [
            {key: (_mask_cell(value) if _column_hidden(key, strong) else value) for key, value in row.items()}
            for row in rows if isinstance(row, dict)
        ],
    }


def mask_message(payload: dict[str, Any], *, strong: bool) -> dict[str, Any]:
    message = dict(payload)
    if message.get("role") != "assistant":
        # The user's own question text stays; rendered data never belongs on a question.
        for key in _ANSWER_ONLY_KEYS:
            message.pop(key, None)
        return message
    if isinstance(message.get("content"), str):
        message["content"] = mask_text(message["content"], strong=strong)
    if strong:
        for key in CHART_KEYS:
            message.pop(key, None)
        # A policy the writer held is gone (or unknown): the factory answer was generated
        # under it, so none of it is returned. The page shows the masked text only and
        # asks the user to ask again.
        if message.pop("factoryAnswer", None) is not None:
            message["factoryAnswerRemoved"] = True
    if "table" in message:
        masked = mask_table(message["table"], strong=strong)
        if masked is None:
            message.pop("table")
        else:
            message["table"] = masked
    message["priceMasked"] = True
    return message


def read_mask_mode(stored_specs: Iterable[str], current_specs: Optional[Iterable[str]]) -> str:
    """'none' | 'light' | 'strong' for one stored row and the caller's current policies.

    ``current_specs`` is None when the current policies could not be determined:
    every row is then strongly masked.
    """
    if current_specs is None:
        return "strong"
    stored, current = set(stored_specs or ()), set(current_specs)
    if not stored <= current:
        return "strong"
    if not current:
        return "light"
    return "none"


async def prune_expired(pool) -> int:
    """Delete expired rows of every factory. Raises when the delete could not run.

    Binds the platform scope for this one transaction. The table's policy lets
    that scope see and delete expired rows only, so a live answer of any factory
    is out of reach here even if the WHERE clause were dropped.
    """
    async with pool.acquire() as connection, connection.transaction():
        await connection.execute(
            "SELECT set_config('app.factory_id', $1, true), set_config('app.smartbi_platform_scope', 'on', true)",
            PLATFORM_SCOPE,
        )
        result = await connection.execute("DELETE FROM smart_bi_ask_answer_history WHERE expires_at < now()")
    return int(result.split()[1])
