"""B335: read back / store ask-data answers for the authenticated user's own session.

Identity comes only from the verified JWT (request.state): factory, user. The
session id is client generated (sessionStorage) and is never trusted alone: every
statement filters factory_id + user_id + session_id, and the table's RLS policy
binds factory_id to the transaction-local app.factory_id. A session that exists
for another user or factory is indistinguishable from a missing one (404).
"""
from __future__ import annotations

import json
import logging
import re

from typing import Optional

from fastapi import APIRouter, Body, HTTPException, Request

from smartbi.config import get_pg_pool
from smartbi.services import insight_price_visibility
from smartbi.services.ask_answer_history import (
    MAX_MESSAGES_PER_SESSION,
    MESSAGE_ID,
    PRICE_SPECS,
    SESSION_ID,
    feedback_patch,
    mask_message,
    read_mask_mode,
    sanitize_message,
)
from smartbi.services.chat_session_service import parse_trusted_user_id

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/api/smartbi/ask-history", tags=["Ask Answer History"])
_FACTORY = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{0,49}$")


def _owner(request: Request, session_id: str) -> tuple[str, int]:
    state = request.state
    user_id = parse_trusted_user_id(getattr(state, "user_id", None))
    factory = str(getattr(state, "factory_id", None) or "")
    if getattr(state, "auth_method", None) != "jwt" or not user_id:
        raise HTTPException(403, "Authenticated user required")
    if not _FACTORY.fullmatch(factory) or factory.upper() == "PLATFORM":
        raise HTTPException(403, "Factory user required")
    if not SESSION_ID.fullmatch(session_id or ""):
        raise HTTPException(400, "Invalid session")
    return factory, user_id


async def _pool():
    pool = await get_pg_pool()
    if pool is None:
        raise HTTPException(503, "Answer history unavailable")
    return pool


async def current_price_specs(request: Request) -> Optional[list[str]]:
    """Policies the caller holds right now; None when any of them could not be determined.

    "Denied" and "unknown" are different answers: a write records the list, so an
    unknown lookup (Java restarting, timeout, 5xx) must not be stored as "held nothing".
    """
    held = []
    for spec in PRICE_SPECS:
        grant = await insight_price_visibility.insight_price_grant_for_spec(request, spec)
        if grant is None:
            return None
        if grant is True:
            held.append(spec)
    return held


@router.get("/{session_id}")
async def read_history(request: Request, session_id: str):
    factory, user_id = _owner(request, session_id)
    pool = await _pool()
    async with pool.acquire() as connection, connection.transaction():
        await connection.execute("SELECT set_config('app.factory_id', $1, true)", factory)
        rows = await connection.fetch(
            """SELECT payload, price_specs FROM smart_bi_ask_answer_history
               WHERE factory_id = $1 AND user_id = $2 AND session_id = $3 AND expires_at > now()
               ORDER BY seq, created_at""",
            factory, user_id, session_id,
        )
    if not rows:
        raise HTTPException(404, "No history")
    # Unknown current policies (None) mask every row strongly: see read_mask_mode.
    current = await current_price_specs(request)
    messages, masked = [], False
    for row in rows:
        payload = row["payload"]
        payload = json.loads(payload) if isinstance(payload, str) else dict(payload)
        mode = read_mask_mode(row["price_specs"], current)
        if mode != "none":
            payload = mask_message(payload, strong=mode == "strong")
            masked = masked or payload.get("priceMasked", False)
        messages.append(payload)
    return {"success": True, "data": {"messages": messages, "priceMasked": masked}}


@router.put("/{session_id}/messages/{message_id}")
async def save_message(request: Request, session_id: str, message_id: str, body: dict = Body(...)):
    factory, user_id = _owner(request, session_id)
    if not MESSAGE_ID.fullmatch(message_id or ""):
        raise HTTPException(400, "Invalid message")
    raw = body.get("message")
    if isinstance(raw, dict) and raw.get("priceMasked") is True:
        # The client is holding the masked read-back, not the answer: storing it would
        # replace the original with "(hidden)" text for good. Only feedback is taken.
        return await _save_feedback_only(factory, user_id, session_id, message_id, raw)
    seq = body.get("seq")
    if not isinstance(seq, int) or isinstance(seq, bool) or not 0 <= seq < 100_000:
        raise HTTPException(400, "Invalid seq")
    try:
        message = sanitize_message(body.get("message"))
    except ValueError as error:
        raise HTTPException(400, str(error)) from error
    message["id"] = message_id
    specs = await current_price_specs(request)
    if specs is None:
        # Not stored at all: there is no safe permission tier to record for this answer.
        raise HTTPException(503, "Price permission unavailable; answer not stored")
    pool = await _pool()
    async with pool.acquire() as connection, connection.transaction():
        await connection.execute("SELECT set_config('app.factory_id', $1, true)", factory)
        await connection.execute(
            """INSERT INTO smart_bi_ask_answer_history
                   (factory_id, user_id, session_id, message_id, seq, payload, price_specs)
               VALUES ($1, $2, $3, $4, $5, $6::jsonb, $7)
               ON CONFLICT (factory_id, user_id, session_id, message_id) DO UPDATE
               SET seq = EXCLUDED.seq, payload = EXCLUDED.payload,
                   price_specs = ARRAY(SELECT DISTINCT unnest(
                       smart_bi_ask_answer_history.price_specs || EXCLUDED.price_specs)),
                   updated_at = now(), expires_at = now() + INTERVAL '7 days'""",
            factory, user_id, session_id, message_id, seq,
            json.dumps(message, ensure_ascii=False), specs,
        )
        await connection.execute(
            """DELETE FROM smart_bi_ask_answer_history
               WHERE factory_id = $1 AND user_id = $2 AND session_id = $3
                 AND message_id NOT IN (
                     SELECT message_id FROM smart_bi_ask_answer_history
                     WHERE factory_id = $1 AND user_id = $2 AND session_id = $3
                     ORDER BY seq DESC, created_at DESC LIMIT $4)""",
            factory, user_id, session_id, MAX_MESSAGES_PER_SESSION,
        )
    return {"success": True}


async def _save_feedback_only(factory: str, user_id: int, session_id: str, message_id: str, raw: dict):
    try:
        patch = feedback_patch(raw)
    except ValueError as error:
        raise HTTPException(400, str(error)) from error
    pool = await _pool()
    async with pool.acquire() as connection, connection.transaction():
        await connection.execute("SELECT set_config('app.factory_id', $1, true)", factory)
        status = await connection.execute(
            """UPDATE smart_bi_ask_answer_history
               SET payload = (payload - 'feedbackValue') || $5::jsonb, updated_at = now()
               WHERE factory_id = $1 AND user_id = $2 AND session_id = $3 AND message_id = $4
                 AND expires_at > now()""",
            factory, user_id, session_id, message_id, json.dumps(patch, ensure_ascii=False),
        )
    if status != "UPDATE 1":
        raise HTTPException(404, "No history")
    return {"success": True, "feedbackOnly": True}
