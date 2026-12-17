"""POST /api/ai/intent/match endpoint — Phase 2B-α.

Java AIIntentService.matchIntent() proxies stages 5-8 (SEMANTIC / CLASSIFIER /
FUSION / LLM) to this endpoint after its own stages 1-4 + cache miss.

Auth model (per spec §5.2):
- /api/ai/* is in auth_middleware.PUBLIC_PREFIXES → JWT skipped
- Middleware checks X-Internal-Secret header → sets request.state.auth_method
  = "internal" + request.state.factory_id from X-Factory-Id header
- This endpoint additionally verifies body.factoryId == request.state.factory_id
  to reject smuggled cross-tenant requests at the application layer.

Wire shape: ApiResponse<IntentMatchResultDto> envelope (per
.claude/rules/api-response-handling.md → { success, data, message, code? }).
Java's ApiResponse<T> wrapper deserializes this directly.
"""
from __future__ import annotations

import logging

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse

from ai.db import filter_intents_for_request, get_current_snapshot
from ai.dto import (
    ApiResponse,
    IntentMatchRequest,
    IntentMatchResultDto,
)
from ai.embedding import _request_embedding_cache
from ai.orchestrator import Orchestrator

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/api/ai", tags=["AI Intent"])


# ======================================================================
# β W6: request-scoped embedding cache reset
# ======================================================================
#
# ai.embedding._request_embedding_cache is a ContextVar holding a per-request
# {text → vector} cache that lets multiple match() calls within one request
# share embedding lookups. FastAPI runs each request in its own asyncio task
# context, so ContextVar values *should* be naturally isolated — but route
# handlers reuse the same anyio worker and the default value is a mutable dict
# shared across requests. Resetting via this Depends() seam guarantees a clean
# {} per request and prevents cross-request leakage of cached vectors.


async def reset_embedding_cache() -> None:
    """β W6: reset request-scoped embedding cache before each /api/ai/* call."""
    _request_embedding_cache.set({})


# ======================================================================
# Helpers
# ======================================================================


def _err(code: str, message: str, status_code: int) -> JSONResponse:
    """Build error JSONResponse with project ApiResponse envelope shape."""
    return JSONResponse(
        status_code=status_code,
        content={
            "success": False,
            "data": None,
            "message": message,
            "code": code,
        },
    )


def _get_orchestrator(request: Request) -> Orchestrator:
    """Resolve orchestrator from app.state.

    main.py startup hook is responsible for constructing the Orchestrator
    (with its 3 matchers wired) and storing it on app.state.ai_orchestrator.
    Tests bypass this entirely by mocking _do_match.
    """
    orch = getattr(request.app.state, "ai_orchestrator", None)
    if orch is None:
        raise RuntimeError(
            "ai_orchestrator not registered on app.state — main.py startup hook required"
        )
    return orch


async def _do_match(
    request: Request,
    body: IntentMatchRequest,
) -> IntentMatchResultDto:
    """Pure match logic — separated from the route handler so tests can mock
    this seam directly without spinning up a full app + orchestrator wiring.

    Tests patch `ai.api._do_match` to short-circuit orchestrator resolution
    and DB reads. Production path:
    1. Resolve orchestrator from request.app.state (configured at startup).
    2. Read snapshot (held by db module singleton — periodically refreshed by
       main.py startup background task).
    3. Filter intents by factory_id + business_type (visibility rules).
    4. Resolve thresholds from request options or AIConfig defaults.
    5. Delegate to orchestrator.match() to run stages 5-8 short-circuit.
    """
    orchestrator = _get_orchestrator(request)

    snap = get_current_snapshot()
    visible_rows = filter_intents_for_request(
        snap.rows,
        factoryId=body.factoryId,
        businessType=body.businessType,
    )
    # P1 读写分块 (2026-07-23 spec §4.3): 咨询 tab 剔除写意图 / 操作 tab
    # 剔除无权限写意图。mode 为 None (老客户端) 时零行为变化。
    from ai.db import _is_write_row, filter_rows_by_rw_mode
    write_options = None
    if (body.mode or "").upper() == "READ":
        write_options = {
            row["intent_code"]: row.get("intent_name") or row["intent_code"]
            for row in visible_rows if _is_write_row(row)
        }
    visible_rows = filter_rows_by_rw_mode(visible_rows, body.mode, body.userPermissions)
    allowed_reads = body.allowedReadIntentCodes
    if allowed_reads is not None:
        allowed = set(allowed_reads)
        visible_rows = [row for row in visible_rows if row["intent_code"] in allowed]
    if (body.businessType or "").upper() == "RESTAURANT":
        # R30: RESTAURANT_OPS_* 分析家族已由 tiered-first 反转接管 —
        # LLM 候选里保留它们只会制造误匹配面 (审计 S 类: 该家族描述互相
        # 0.4-0.7 相似)。剔除后候选更小更准; delegate:false 的兜底路由
        # 走 phrase shortcut / EXACT / 关键词层, 不依赖 LLM 候选。
        visible_rows = [
            r for r in visible_rows
            if not str(r.get("intent_code") or "").startswith("RESTAURANT_OPS_")
        ]

    # options has defaults via Field(default_factory) — always non-None.
    # minConfidence default comes from the request envelope (0.70) which
    # mirrors AIConfig.min_confidence_default; honour caller's value as-is.
    # 意图飞轮: 这次给决策层的候选集合摘要 (同一句话候选集合变了, 蒸馏时不能当同一道题)
    from ai.legacy_exit_metrics import note_trace

    # B355-S1A: 请求带了 Java 验过的上传源才多一个 UPLOAD_ANALYSIS 候选 (读能力, 读写过滤之后加, 不是写意图);
    # 没带 = 候选集与改动前逐字相同。选不选由决策层定, 这里不判句子。
    upload_candidate = body.uploadSource is not None and allowed_reads is None
    if upload_candidate:
        from ai.upload_candidate import has_upload_candidate, upload_analysis_row
        if not has_upload_candidate(visible_rows):
            visible_rows = [*visible_rows, upload_analysis_row(body.factoryId, body.businessType)]
    # 候选集合摘要含上传候选 (同一句话候选集合变了, 蒸馏 / 飞轮不能当同一道题)
    note_trace("optionSetHash", option_set_hash(visible_rows))

    # WEIMEI-ASK-1212: Java 每次识别都带 Accept-Language (RequestLocaleContext)。语言只用于两件事:
    # ① 决策层自己说的固定话术 (以上都不是 / 先问清楚) 按这个语言取 (ai/replies.py);
    # ② 候选召回的向量/重排只覆盖中文时, 别的语言并上 LLM 粗选 (见 orchestrator._recall_covers)。⛔ 不改选哪个功能。
    from ai.replies import REPLY_LOCALE
    from common.ai_output_language import request_ai_locale
    from common.locale import DEFAULT_LANGUAGE
    locale = request_ai_locale(request)
    locale_token = REPLY_LOCALE.set(locale)
    try:
        result = await _orchestrate(orchestrator, body, visible_rows, allowed_reads, upload_candidate, write_options,
                                    locale if locale != DEFAULT_LANGUAGE else None)
    finally:
        REPLY_LOCALE.reset(locale_token)
    if allowed_reads is not None:
        result.timingMs = {**(result.timingMs or {}), "authorizedReadOptions": 1}
    return result


async def _orchestrate(orchestrator, body, visible_rows, allowed_reads, upload_candidate, write_options, locale):
    options = body.options
    min_confidence = options.minConfidence
    enable_llm = options.enableLlmFallback
    return await orchestrator.match(
        query=body.query,
        factoryId=body.factoryId,
        businessType=body.businessType,
        userId=body.userId,
        role=body.role,
        visible_intents=visible_rows,
        history=body.history,
        # 任务状态单独一个字段 (INTENT-DISTILL-20261111 第二批): 只进决策层提示词, 不占最近对话轮数、不影响重排
        task_state=body.taskState,
        ask_policy=body.askPolicy,
        fallback_accept_threshold=body.fallbackAcceptThreshold,
        # PR-4: 业务域表版本, 决策层按它决定要不要按业务域缩小候选
        catalog_version=body.catalogVersion,
        **({"phrase_candidate_codes": body.phraseCandidateCodes} if body.phraseCandidateCodes else {}),
        **({"require_decision": True} if body.requireDecision or allowed_reads is not None else {}),
        **({"upload_candidate": True} if upload_candidate else {}),
        **({"write_options": write_options} if write_options is not None else {}),
        # 默认语言不传: 与改动前的调用逐字相同 (老的假编排器签名不受影响)
        **({"locale": locale} if locale is not None else {}),
        **({"multi_read": True} if body.multiReadCapable else {}),
        min_confidence=min_confidence,
        enable_llm=enable_llm,
    )


def option_set_hash(visible_rows) -> str:
    """候选意图集合的摘要: 可见意图码排序后 sha256 前 16 位。"""
    import hashlib

    codes = sorted({str(r.get("intent_code") or "") for r in (visible_rows or []) if r.get("intent_code")})
    return "os-sha256:" + hashlib.sha256(",".join(codes).encode("utf-8")).hexdigest()[:16]


def attach_decision_trace(result, trace) -> None:
    """把这次识别的决策痕迹挂到结果上 (已有的不覆盖); 失败不影响回答。"""
    try:
        if result is not None and trace and getattr(result, "decisionTrace", None) is None:
            result.decisionTrace = dict(trace)
    except Exception:  # noqa: BLE001
        logger.debug("attach decision trace failed", exc_info=True)


# 「为什么先问 / 为什么直接办」的标记 (orchestrator 写进 timingMs 的名字), 按出现顺序进日志的 why= 字段。
DECISION_WHY_MARKS = (
    'lunaPredicateUnavailable', 'lunaAskMissingRead', 'lunaAsk', 'lunaTwoWay', 'lunaWriteWeak', 'lunaWriteNearTie',
    'lunaReadWithDefaults', 'lunaWriteToConfirm', 'decisionClarify', 'decisionModelAbstained',
    'decisionNoSelection', 'decisionNone', 'purposeReadOnly', 'purposeConfirmationOnly',
)


def _decision_corr(request):
    import re
    from common.middleware.correlation import get_correlation_id

    corr = getattr(request, "headers", {}).get("X-Correlation-ID") or get_correlation_id()
    return corr if corr != "-" and re.fullmatch(r"[A-Za-z0-9_-]{1,80}", corr) else None


def _log_decision(request, body, result, detail):
    """Log only bounded identifiers and numeric model output, never request text."""
    import math
    import re
    import hashlib
    import json
    from ai.matcher.decision import sanitize_task_state

    def token(value):
        value = str(value or '-')
        return value if re.fullmatch(r'[A-Za-z0-9_-]{1,80}', value) else '-'

    def number(value):
        return ('%.4f' % value) if isinstance(value, (int, float)) and math.isfinite(value) else '-'

    detail = detail or {}
    probs = detail.get('probabilities') or {}
    b_probs = probs if detail.get('b_available') else {}
    ranked = sorted(((token(k), v) for k, v in b_probs.items()
                     if k not in ('__NONE__', '__CLARIFY__', '__ASK__', '__ASK_UNAVAILABLE__') and token(k) != '-'
                     and isinstance(v, (int, float)) and math.isfinite(v)), key=lambda x: -x[1])[:5]
    # LUNA-DECISION-LOG-1214: 主路 (Luna / 读概率链) 作决定时上面的 top / none / clarify_b 全是空的 (只在 B 作答时填),
    # 线上看不出它为什么先问。这里补主路自己的前五、不选 / 先问清楚 / 判先问概率, 以及是哪条规则压成先问的。
    # 只有意图码、数字和我们自己的标记名, 没有原话。字段加在行尾, 旧字段位置和含义不变。
    special = ('__NONE__', '__CLARIFY__', '__ASK__', '__ASK_UNAVAILABLE__')
    main_probs = {} if detail.get('b_available') else probs
    main_ranked = sorted(((token(k), v) for k, v in main_probs.items()
                          if k not in special and token(k) != '-'
                          and isinstance(v, (int, float)) and math.isfinite(v)), key=lambda x: -x[1])[:5]
    marks = getattr(result, 'timingMs', None) or {}
    why = [name for name in DECISION_WHY_MARKS if marks.get(name)]
    candidates = getattr(result, 'topCandidates', None) or []
    returned = [token(getattr(c, 'intentCode', None)) for c in candidates]
    final = ('NONE' if result is None else
             'CLARIFY_CANDIDATES' if getattr(result, 'requiresConfirmation', False) and returned else
             'CLARIFY' if getattr(result, 'requiresConfirmation', False) else
             'EXECUTE' if getattr(result, 'bestMatch', None) is not None else 'NONE')
    tasks = sanitize_task_state(body.taskState)
    state = [(t['intentCode'], sorted(t['params'])) for t in tasks]
    fp = hashlib.sha256(json.dumps(state, ensure_ascii=True, separators=(',', ':')).encode()).hexdigest()[:16] if state else '-'
    logger.info('intent_decision_result corr=%s factory=%s purpose=%s purpose_parse=%s cands=%s top=[%s] none=%s clarify_b=%s clarify_a=%s fallback=%s/%s gate=%s f2_prime=%s model_abstained=%s final=%s returned_cands=[%s] history_turns=%s purpose_source=%s query_len=%s task_state_fp=%s main_top=[%s] main_none=%s main_clarify=%s main_ask=%s why=%s shortlist=%s',
                token(_decision_corr(request)), token(body.factoryId), token(detail.get('purpose')),
                detail.get('purpose_parse') if detail.get('purpose_parse') in ('strict', 'alias', 'fail', 'workspace_fallback', 'write_choice_fail') else 'fail',
                len(detail.get('codes') or []), ','.join(f'{c}:{number(p)}' for c, p in ranked),
                number(b_probs.get('__NONE__')), number(b_probs.get('__CLARIFY__')), number(detail.get('clarify_a')),
                token(detail.get('fallback_outcome')), token(detail.get('fallback_intent')),
                detail.get('gate', 'not_evaluated'), int(detail.get('f2_prime', 0)),
                int((getattr(result, 'timingMs', None) or {}).get('decisionModelAbstained') == 1), final, ','.join(returned), len(body.history or []),
                detail.get('purposeSource') if detail.get('purposeSource') in ('generative', 'workspace', 'workspace_decision_fallback', 'none') else 'none', len(body.query), fp,
                ','.join(f'{c}:{number(p)}' for c, p in main_ranked), number(main_probs.get('__NONE__')),
                number(main_probs.get('__CLARIFY__')), number(main_probs.get('__ASK__')), ','.join(why) or '-',
                'skipped' if 'shortlistOk' not in marks else 'ok' if marks.get('shortlistOk') else 'failed')


# ======================================================================
# POST /api/ai/intent/match
# ======================================================================


@router.post("/intent/match", dependencies=[Depends(reset_embedding_cache)])
async def match_intent(request: Request, body: IntentMatchRequest):
    """Match user query → IntentMatchResultDto.

    Returns ApiResponse<IntentMatchResultDto>.

    Errors:
    - 401 AUTH_INTERNAL_SECRET_MISMATCH — middleware did not set
      request.state.auth_method == "internal" (wrong/missing X-Internal-Secret).
    - 403 AUTH_FACTORY_ID_MISMATCH — body factoryId disagrees with header
      X-Factory-Id (smuggled cross-tenant).
    - 500 INTERNAL_ERROR — orchestrator threw or app.state not configured.
    """
    auth_method = getattr(request.state, "auth_method", None)
    if auth_method != "internal":
        return _err(
            "AUTH_INTERNAL_SECRET_MISMATCH",
            "X-Internal-Secret header missing or invalid",
            401,
        )

    header_factory = getattr(request.state, "factory_id", None)
    if header_factory is not None and header_factory != body.factoryId:
        logger.warning(
            "Factory ID mismatch: header=%s body=%s",
            header_factory, body.factoryId,
        )
        return _err(
            "AUTH_FACTORY_ID_MISMATCH",
            f"Body factoryId={body.factoryId} does not match header X-Factory-Id={header_factory}",
            403,
        )

    trace = {}
    try:
        # _do_match is the mockable seam — handles orchestrator resolution
        # + DB read + match. Tests patch `ai.api._do_match` directly to
        # bypass app.state wiring.
        from ai.legacy_exit_metrics import start_decision_trace
        trace = start_decision_trace()
        from common.ai_level_context import level_evidence
        level = level_evidence()
        if level is not None:
            trace["aiLevel"] = level
        from common.stage_decision import decision_turn
        with decision_turn():
            result = await _do_match(request, body)
        detail = trace.pop('_decision_log', None)
        reason = trace.pop("_degraded_reason", None)
        attach_decision_trace(result, trace)
        response = ApiResponse.ok(
            data=result.model_dump(mode="json"),
            message="OK",
        ).model_dump()
        # Keep request metadata outside the match DTO (cached by Java).
        corr = _decision_corr(request)
        if corr:
            response["corrId"] = corr
        if reason:
            response.update(degraded=True, degradedReason=reason)
        try:
            _log_decision(request, body, result, detail)
        except Exception:  # logging must never change the decision
            logger.warning('intent decision logging failed')
        return response
    except Exception:  # pragma: no cover — defensive top-level handler
        try:
            _log_decision(request, body, None, trace.pop('_decision_log', None))
        except Exception:
            logger.warning('intent decision logging failed')
        # B615: 异常分支也不记用户原话 (保密厂的句子会进日志), 只记长度; 堆栈照旧保留
        logger.exception("Intent match failed for query_len=%d factory=%s",
                         len(body.query or ""), body.factoryId)
        return _err("INTERNAL_ERROR", "Intent matching failed", 500)


# ======================================================================
# POST /api/ai/intent/selection —— 澄清按钮点选 = 学习样本
# ======================================================================

SELECTION_INSERT_SQL = """
INSERT INTO ai_intent_selection_log
    (factory_id, user_id, role, query_text, normalized_text, chosen_intent, candidates)
VALUES ($1, $2, $3, $4, $5, $6, $7::jsonb)
"""


@router.post("/intent/selection")
async def record_selection(request: Request):
    """Java 流式路径在「澄清按钮点选后执行」时异步回写。只追加, 不影响识别。

    Body: {factoryId, userId?, role?, query, chosenIntent, candidates?: [code...]}
    归一化与精确表同一套 (ai.registry.normalize), 以后按归一化键聚合「多人多次选同一个意图」。
    """
    import json as _json

    from ai.registry import get_registry, normalize

    if getattr(request.state, "auth_method", None) != "internal":
        return _err("AUTH_INTERNAL_SECRET_MISMATCH", "X-Internal-Secret header missing or invalid", 401)
    try:
        body = await request.json()
    except Exception:  # noqa: BLE001
        return _err("BAD_REQUEST", "invalid json", 400)
    factory_id = str(body.get("factoryId") or "")
    query = str(body.get("query") or "").strip()
    chosen = str(body.get("chosenIntent") or "").strip()
    header_factory = getattr(request.state, "factory_id", None)
    if not factory_id or not query or not chosen:
        return _err("BAD_REQUEST", "factoryId / query / chosenIntent required", 400)
    if header_factory is not None and header_factory != factory_id:
        return _err("AUTH_FACTORY_ID_MISMATCH", "factoryId does not match X-Factory-Id", 403)
    pool = getattr(request.app.state, "pg_pool", None)
    if pool is None:
        return _err("NO_DB", "no pg_pool", 503)
    candidates = [str(c) for c in (body.get("candidates") or [])][:10]
    snap = get_registry()
    key = normalize(query, snap.lexicon.get(factory_id, []))[:500]
    async with pool.acquire() as conn:
        await conn.execute(SELECTION_INSERT_SQL, factory_id, body.get("userId"), body.get("role"),
                           query[:500], key, chosen[:100], _json.dumps(candidates, ensure_ascii=False))
    return ApiResponse.ok(data={"recorded": True, "normalized": key}, message="OK").model_dump()


# ======================================================================
# POST /api/ai/intent/cache/invalidate (optional admin endpoint)
# ======================================================================


@router.post("/intent/cache/invalidate")
async def invalidate_cache(request: Request):
    """Force-reload ai_intent_configs snapshot.

    Called by Java web-admin after intent CRUD so Python doesn't have to wait
    AI_CONFIG_REFRESH_S seconds for the periodic refresh.

    Auth: same internal-secret check as /intent/match. Returns ApiResponse.
    """
    auth_method = getattr(request.state, "auth_method", None)
    if auth_method != "internal":
        return _err(
            "AUTH_INTERNAL_SECRET_MISMATCH",
            "X-Internal-Secret header missing or invalid",
            401,
        )

    pool = getattr(request.app.state, "pg_pool", None)
    if pool is None:
        # No DB pool wired (e.g. tests, smoke env without DB). Treat as no-op
        # success — caller doesn't need to retry.
        return ApiResponse.ok(
            data={"reloaded": False, "reason": "no pg_pool"},
            message="No-op: no pg_pool registered",
        ).model_dump()

    try:
        from ai.db import load_snapshot
        from ai.registry import load_registry
        snap = await load_snapshot(pool)
        reg = await load_registry(pool)
        return ApiResponse.ok(
            data={
                "reloaded": True,
                "rows": len(snap.rows),
                "max_config_version": snap.max_config_version,
                "registry_available": reg.available,
                "registry_phrases": sum(len(v) for v in reg.phrases.values()),
            },
            message="Snapshot reloaded",
        ).model_dump()
    except Exception:  # pragma: no cover — defensive
        logger.exception("Cache invalidate failed")
        return _err("INTERNAL_ERROR", "Cache invalidate failed", 500)


__all__ = ["router"]
