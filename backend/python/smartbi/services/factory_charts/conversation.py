"""Authenticated, grounded factory chart conversations.

The conversation layer is intentionally a thin orchestrator around the existing
factory recommendation route.  It never creates a second data loader or a
free-form SQL path: recommendations, detail contexts, price masking and
tenant checks continue to be owned by the existing route.  The LLM only sees
an opaque semantic catalogue and can return existing candidate ids.
"""
from __future__ import annotations

import asyncio
import copy
import hashlib
import json
import logging
import os
import re
import secrets
import time
from dataclasses import dataclass, field
from datetime import date, datetime, timezone
from typing import Any, Callable, Mapping, Optional, Sequence

from fastapi import HTTPException

from common.ai_output_language import DEFAULT_AI_LOCALE, PROFILES
from common.smartbi_analysis_cache import AnalysisScope, analysis_result, normalize_question, result_key
from smartbi.services.insights.answer_language import ANSWER_TERMS as _ANSWER_TERMS
from . import native_period
from .blacklake_ask import UNIT_COST_LIMIT as _BLACKLAKE_UNIT_COST_GAP
from .blacklake_ask import explicit_code as blacklake_explicit_code
from .blacklake_ask import localized_text
from .planner_catalog import catalog_limit, rule_selection, shortlist

logger = logging.getLogger(__name__)

CONTEXT_TTL_SECONDS = 300.0
MAX_CONTEXTS = 128
MAX_HISTORY = 8
MAX_SELECTED_CHARTS = 4
MAX_PLANNER_CATALOG = 512
PLANNER_PROMPT_VERSION = "factory-chart-planner-v9"
SUBJECT_KINDS = ("none", "group", "named", "unknown")
PLANNER_MODEL_VERSION = "factory-chart-routing-v1"
PLANNER_DEADLINE_SECONDS = 20.0
BACKGROUND_PLANNER_DEADLINE_SECONDS = 60.0
RULE_FALLBACK_REASON = "按问题关键词从授权图表目录选择"


def rule_fallback_note(locale: str) -> str:
    """B064-R2 (review P2-b): a keyword-fallback answer cannot know whether a
    comparison was asked (no sentence rules), so it always says none was computed."""
    return localized_text(
        locale, "AI 规划暂不可用，本回答按关键词选图，只给所选期间的数据，未计算同比、环比等跨期比较。",
        "AI planning is unavailable; charts were chosen by keyword and show the selected period only. "
        "No year-on-year or other cross-period comparison was computed.",
        "La pianificazione AI non è disponibile; i grafici sono scelti per parola chiave e mostrano solo "
        "il periodo selezionato. Nessun confronto anno su anno o tra periodi è stato calcolato.")
_planner_monotonic = time.monotonic


class _OwnedHistory(list):
    """Carry the authenticated owner through the route's existing history argument.

    Only turns are serialized to the conversation store or the provider.
    """

    def __init__(self, turns, owner):
        super().__init__(turns)
        self.owner = owner


@dataclass
class ConversationContext:
    context_id: str
    factory_id: str
    user_id: int
    role: str
    source: str
    upload_id: Optional[int]
    scope: dict[str, Any]
    selected_ids: list[str] = field(default_factory=list)
    history: list[dict[str, Any]] = field(default_factory=list)
    unresolved_product: bool = False
    unresolved_period: bool = False
    period_error: Optional[str] = None
    expires_at: float = 0.0
    version: int = 0
    lock: Any = field(default_factory=asyncio.Lock, repr=False)
    lease_token: str = ""
    persisted_version: int = 0

    def __post_init__(self):
        self.history = _OwnedHistory(self.history, (self.user_id, self.role))


_CONTEXTS: dict[str, ConversationContext] = {}


def clear_contexts() -> None:
    """Clear in-process contexts for tests and worker lifecycle hooks."""
    _CONTEXTS.clear()


def _purge(now: Optional[float] = None) -> None:
    current = time.monotonic() if now is None else now
    for key, context in list(_CONTEXTS.items()):
        if context.expires_at <= current:
            _CONTEXTS.pop(key, None)


def _owner(request: Any) -> tuple[str, int, str]:
    factory_id = getattr(request.state, "factory_id", None)
    raw_user = getattr(request.state, "user_id", None)
    role = getattr(request.state, "role", None)
    try:
        user_id = int(raw_user)
    except (TypeError, ValueError):
        user_id = 0
    if not factory_id:
        raise HTTPException(401, "Authenticated tenant identity required")
    if user_id <= 0:
        raise HTTPException(401, "Authenticated user identity required")
    if not role:
        raise HTTPException(403, "Authenticated role required")
    return str(factory_id), user_id, str(role)


def _new_context(owner: tuple[str, int, str], source: str, upload_id: Optional[int],
                 scope: Mapping[str, Any], subjects: Sequence[Mapping[str, Any]],
                 recommendations: Sequence[Mapping[str, Any]] = (), catalog: Sequence[Mapping[str, Any]] = (),
                 question: str = "", unresolved_product: bool = False) -> ConversationContext:
    _purge()
    # Evict the oldest context.  This bound applies before inserting the new
    # value and prevents an unbounded conversation-memory cache.
    if len(_CONTEXTS) >= MAX_CONTEXTS:
        oldest = min(_CONTEXTS.values(), key=lambda item: item.expires_at)
        _CONTEXTS.pop(oldest.context_id, None)
    context_id = secrets.token_urlsafe(24)
    context = ConversationContext(
        context_id=context_id,
        factory_id=owner[0], user_id=owner[1], role=owner[2],
        source=source, upload_id=upload_id, scope=dict(scope),
        selected_ids=[],
        history=[],
        unresolved_product=bool(unresolved_product),
        expires_at=time.monotonic() + CONTEXT_TTL_SECONDS,
    )
    _CONTEXTS[context_id] = context
    return context


def _context_for(context_id: str, owner: tuple[str, int, str]) -> ConversationContext:
    _purge()
    context = _CONTEXTS.get(context_id)
    if context is None:
        raise HTTPException(410, "对话上下文已过期或不可用")
    if (context.factory_id, context.user_id, context.role) != owner:
        raise HTTPException(403, "无权访问该对话上下文")
    context.expires_at = time.monotonic() + CONTEXT_TTL_SECONDS
    return context


def _canonical_family(candidate: Mapping[str, Any]) -> str:
    analysis = candidate.get("analysis")
    if isinstance(analysis, Mapping) and analysis.get("familyId"):
        return str(analysis["familyId"])
    raw = str(candidate.get("id", ""))
    return raw.split("@", 1)[0].split(":", 1)[0]


def _public_family_label(value: Any, family_id: str, metric: str) -> Optional[str]:
    """Return only server-owned human metadata, never an opaque fallback."""
    if not isinstance(value, str):
        return None
    label = value.strip()
    if not label or label == family_id:
        return None
    # Unknown engine families currently fall back to an id-shaped metric or
    # the final technical segment.  Keep those out of both UI and planner.
    if re.fullmatch(r"[A-Za-z0-9_.:-]+", label) and re.search(r"[._:-]", label):
        return None
    family_suffix = re.sub(r"[_-]+", " ", family_id.rsplit(".", 1)[-1]).strip()
    if family_suffix and label.casefold() == family_suffix.casefold():
        return None
    return label


def semantic_catalog(recommendations: Sequence[Mapping[str, Any]]) -> list[dict[str, Any]]:
    """Strip values/rows while retaining the complete eligible chart catalogue."""
    from smartbi.services.external_production import SOURCE_KEY

    result: list[dict[str, Any]] = []
    for candidate in recommendations:
        cid = candidate.get("id")
        if not isinstance(cid, str) or not cid:
            continue
        chart = candidate.get("chart") if isinstance(candidate.get("chart"), Mapping) else {}
        analysis = candidate.get("analysis") if isinstance(candidate.get("analysis"), Mapping) else {}
        family_id = str(analysis.get("familyId") or _canonical_family(candidate))
        metric = str(candidate.get("aiMetric") or candidate.get("metric") or "")
        # Candidate titles may include a product value.  The planner does not
        # need them; IDs, family, chart type, domain and unit are sufficient.
        item = {
            "id": cid,
            "familyId": family_id,
            "chartType": str(chart.get("chartType") or ""),
            "domain": str(candidate.get("domain") or ""),
            "metric": metric,
            "unit": str(candidate.get("unit") or ""),
            "priority": str(candidate.get("priority") or ""),
            "sourceKey": str(candidate.get("source") or "").split(" · ", 1)[0],
        }
        # ``familyLabel`` is server-owned semantic metadata.  Keep it public
        # for catalogue rendering, but never derive it from candidate titles
        # (which may contain product values) or put those values in the planner
        # catalogue.
        family_label = _public_family_label(analysis.get("familyLabel"), family_id, metric)
        if family_label:
            item["familyLabel"] = family_label
        if item["sourceKey"] == SOURCE_KEY and analysis.get("sourceQuantityUnit"):
            item["sourceQuantityUnit"] = str(analysis["sourceQuantityUnit"])
        result.append(item)
    return result


def _catalog_by_id(recommendations: Sequence[Mapping[str, Any]]) -> dict[str, Mapping[str, Any]]:
    return {str(item.get("id")): item for item in recommendations if item.get("id")}


def _parse_llm_json(content: Any) -> Mapping[str, Any]:
    if not isinstance(content, str):
        raise ValueError("planner content is not text")
    text = content.strip()
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*|\s*```$", "", text).strip()
    value = json.loads(text)
    if not isinstance(value, Mapping):
        raise ValueError("planner response is not an object")
    return value


def _sanitized_history(history: Sequence[Mapping[str, Any]] | None,
                       aliases: Optional[Mapping[str, str]] = None) -> list[dict[str, Any]]:
    """Keep dialogue intent, not old values, rows, or numeric answers."""
    result = []
    for item in list(history or [])[-MAX_HISTORY:]:
        if not isinstance(item, Mapping):
            continue
        question = str(item.get("question", ""))[:240]
        question = re.sub(r"\d+(?:\.\d+)?%?", "[number]", question)
        ids = item.get("selectedIds")
        if not isinstance(ids, list):
            ids = []
        result.append({"question": question, "selectedIds": [aliases.get(str(value), "") if aliases else str(value)
                                                               for value in ids[:MAX_SELECTED_CHARTS]]})
    return result


async def plan(question: str, catalog: Sequence[Mapping[str, Any]],
               history: Sequence[Mapping[str, Any]] | None = None,
               factory_id: Optional[str] = None,
               authorized_subjects: Sequence[Mapping[str, Any]] = (),
               authorized_recommendations: Sequence[Mapping[str, Any]] = (),
               *, background: bool | None = None, data_version: Any = None,
               cache_scope: AnalysisScope | None = None, allow_cache: bool = True,
               period_context: Mapping[str, Any] | None = None,
               selection_cacheable: Callable[[Sequence[str]], bool] | None = None) -> tuple[list[str], dict[str, Any]]:
    question = normalize_question(question)
    if background is None:
        background = os.getenv("SMARTBI_CHART_PLANNER_BACKGROUND") == "1"
    limit = catalog_limit(MAX_PLANNER_CATALOG)
    owner = history.owner if isinstance(history, _OwnedHistory) else None
    prior_turns = list(history or [])
    while prior_turns and normalize_question(str(prior_turns[-1].get("question", ""))) == question:
        prior_turns.pop()
    if not allow_cache:
        cache_scope = None
    elif cache_scope is None and factory_id and owner:
        permission = str(owner[1]).strip().lower() if owner else "planner:service"
        cache_scope = AnalysisScope(factory_id, permission)
    key = result_key(cache_scope, "factory-analysis", {
        "owner": owner if prior_turns else None,
        "catalog": catalog,
        "recommendations": [
            {name: value for name, value in item.items()
             if name not in {"detailContext", "detailSnapshotKey", "detailStatus"}}
            for item in authorized_recommendations
        ],
        "subjects": authorized_subjects,
        "history": prior_turns,
        "dataVersion": data_version,
        **({"answerContract": 2} if isinstance(data_version, Mapping) and data_version.get("source") == "business" else {}),
        "limit": limit,
        "background": background,
        **({"periodContext": period_context} if period_context is not None else {}),
    }, prompt_version=PLANNER_PROMPT_VERSION, model_version=PLANNER_MODEL_VERSION, question=question)
    # Hash the normalized question with the tenant to prevent cross-factory correlation.
    audit_factory = factory_id or (cache_scope.factory if cache_scope else None)
    question_hash = (hashlib.sha256(json.dumps([audit_factory, question], ensure_ascii=False,
                                              separators=(",", ":")).encode("utf-8")).hexdigest()[:12]
                     if audit_factory else "no-factory")
    audit = {"catalogSize": len(catalog), "shortlistSize": None, "effectiveLimit": None}

    def log_plan(event, selected, mode, metadata):
        logger.info("Factory conversation planner %s factory_id=%s prompt_version=%s model_version=%s "
                    "catalog_size=%s shortlist_size=%s effective_limit=%s result_key=%s "
                    "question_hash=%s selected_count=%s plannerMode=%s selected_ids=%s shortlist_ids=%s",
                    event, audit_factory or "unknown", metadata.get("promptVersion") or "unknown",
                    metadata.get("modelVersion") or "unknown", metadata.get("catalogSize", "unknown"),
                    metadata.get("shortlistSize") if metadata.get("shortlistSize") is not None else "unknown",
                    metadata.get("effectiveLimit") if metadata.get("effectiveLimit") is not None else "unknown",
                    key.digest[:8] if key else "unknown", metadata.get("questionHash") or "unknown",
                    len(selected) if selected is not None else "unknown", mode or "unknown",
                    list(selected) if selected is not None else "unknown",
                    metadata.get("shortlistIds") if metadata.get("shortlistIds") is not None else "unknown")

    async with analysis_result(key) as cached:
        if cached.entry.hit:
            saved = cached.entry.value
            if selection_cacheable is None or selection_cacheable(saved["selected"]):
                log_plan("cache hit", saved["selected"], saved["mode"].get("mode"), saved)
                return saved["selected"], {**saved["mode"], "cache": "hit", **cached.response_fields}
            from redis.exceptions import RedisError

            try:
                await cached.cache.invalidate(key.scope, cached.entry.token)
            except RedisError:
                logger.warning("Invalid factory chart selection was bypassed but could not be evicted")
        selected, mode = await _plan_once(question, catalog, prior_turns, factory_id,
                                          authorized_subjects, authorized_recommendations, background, limit, audit,
                                          period_context,
                                          isinstance(data_version, Mapping) and data_version.get("source") == "business")
        if period_context and period_context.get("task") == "businessScope":
            mode["scopeModel"] = audit.get("scopeModel")
        audit.update({"promptVersion": PLANNER_PROMPT_VERSION, "modelVersion": PLANNER_MODEL_VERSION,
                      "questionHash": question_hash})
        if audit["shortlistSize"] is not None:
            log_plan(f"catalogue prefilter: {len(catalog)} -> {audit['shortlistSize']}", selected,
                     mode.get("mode"), audit)
        log_plan("plan complete", selected, mode.get("mode"), audit)
        if mode.get("mode") == "ai" and (selection_cacheable is None or selection_cacheable(selected)):
            await cached.store({"selected": selected, "mode": mode,
                                **{name: value for name, value in audit.items() if name != "shortlistIds"},
                                "createdAt": datetime.now(timezone.utc).isoformat()})
        if mode.get("mode") == "unavailable" or mode.get("unsupported"):
            return selected, mode
        fields = {"cacheHit": False} if cached.entry.hit else cached.response_fields
        return selected, {**mode, "cache": "miss", **fields}


def amount_permission_message(locale: str) -> str:
    return localized_text(
        locale, "当前账号没有金额查看权限，部分金额图表不可用；可改看数量类图表。",
        "Your account does not have permission to view amounts, so some amount charts are unavailable. You can view quantity charts instead.",
        "Il tuo account non ha l’autorizzazione a vedere gli importi, quindi alcuni grafici degli importi non sono disponibili. Puoi consultare i grafici delle quantità.",
    )


def unsupported_scope_message(unsupported: str, locale: str, condition: str = "") -> str:
    if unsupported == "filter" and condition:
        return localized_text(
            locale, f"当前数据无法按「{condition}」筛选，无法给出该范围的结果。",
            f"The available data cannot be filtered by “{condition}”.",
            f"I dati disponibili non possono essere filtrati per «{condition}».",
        )
    if unsupported == "purchase_order_denied":
        return localized_text(
            locale, "当前账号没有按采购订单口径查询的权限。",
            "Your account does not have permission to query on a purchase-order basis.",
            "Il tuo account non è autorizzato a eseguire analisi basate sugli ordini di acquisto.",
        )
    if unsupported == "purchase_order_unverified":
        return localized_text(
            locale, "暂时无法核实采购订单查询权限，未读取采购订单，请稍后重试。",
            "Purchase-order access could not be verified right now, so no purchase orders were read. Please try again later.",
            "Al momento non è possibile verificare l’accesso agli ordini di acquisto; nessun ordine è stato letto. Riprova più tardi.",
        )
    if unsupported == "purchase_order_read_failed":
        return localized_text(
            locale, "采购订单读取失败，请重试或联系管理员核对数据服务。",
            "Purchase orders could not be read. Please try again or ask an administrator to check the data service.",
            "Impossibile leggere gli ordini di acquisto. Riprova o chiedi a un amministratore di verificare il servizio dati.",
        )
    if unsupported == "purchase_order_too_many":
        return localized_text(
            locale, "采购订单明细超过安全上限，请缩小期间后重试。",
            "There are too many purchase-order lines for this period. Please narrow the period and try again.",
            "Le righe degli ordini di acquisto superano il limite di sicurezza. Restringi il periodo e riprova.",
        )
    if unsupported == "purchase_order":
        return localized_text(
            locale, "当前问数暂不支持按采购订单口径查询此指标。",
            "This analysis does not currently support the requested metric on a purchase-order basis.",
            "L’analisi non supporta ancora l’indicatore richiesto sulla base degli ordini di acquisto.",
        )
    if unsupported == "write":
        return localized_text(
            locale, "这里只能查询，不能执行修改；需要修改请到对应页面或用 AI 助手。",
            "This page can only run queries and cannot make changes; to change data, use the relevant page or the AI assistant.",
            "Qui è possibile solo consultare i dati, non modificarli; per modificare usa la pagina dedicata o l’assistente AI.",
        )
    if unsupported == "turnover_days":
        return localized_text(
            locale, "当前数据无法提供周转天数，库存库龄分布不能代替周转天数。",
            "Turnover days are unavailable. Stock age measures something different.",
            "I giorni di rotazione non sono disponibili. La durata di stoccaggio è una misura diversa.",
        )
    if unsupported == "unverified":
        return localized_text(
            locale, "暂时无法核实筛选条件和指标口径，未计算同比、环比等跨期比较，请稍后重试。",
            "The requested filters and metric could not be verified. Please retry later.",
            "Impossibile verificare i filtri e la misura richiesti. Riprova più tardi.",
        )
    if unsupported == "shipment":
        return localized_text(
            locale, "当前数据无法提供该期间的发货量。",
            "Shipment quantity is unavailable for this period.",
            "La quantità spedita non è disponibile per questo periodo.",
        )
    messages = {
        "filter": {
            "zh-CN": "当前数据无法应用你指定的筛选条件，无法给出该范围的结果。",
            "en-US": "The available data cannot apply the requested filter, so no result can be given for that scope.",
            "it-IT": "I dati disponibili non consentono di applicare il filtro richiesto, quindi non è possibile fornire un risultato per tale ambito.",
        },
        "metric": {
            "zh-CN": "当前数据无法提供你指定的指标或统计口径。",
            "en-US": "The available data cannot provide the requested metric or aggregation.",
            "it-IT": "I dati disponibili non consentono di fornire l’indicatore o il calcolo richiesto.",
        },
    }[unsupported]
    return messages.get(locale, messages["zh-CN"])


def unsupported_part_note(part: str, locale: str, text: str = "") -> str:
    """Honest note for the part of a mixed question the catalogue cannot answer."""
    if part == "write":
        return unsupported_scope_message("write", locale)
    if part == "filter":
        return localized_text(
            locale,
            f"以上结果未按「{text}」筛选，当前数据无法应用该条件。" if text
            else "以上结果未应用你指定的部分筛选条件，当前数据无法应用该条件。",
            f"The result above is not filtered by “{text}”; the available data cannot apply that condition." if text
            else "The result above does not apply part of the requested filter; the available data cannot apply it.",
            f"Il risultato sopra non è filtrato per «{text}»; i dati disponibili non possono applicare tale condizione." if text
            else "Il risultato sopra non applica parte del filtro richiesto; i dati disponibili non possono applicarlo.",
        )
    return localized_text(
        locale,
        f"当前数据无法提供「{text}」，以上只回答了可提供的部分。" if text
        else "当前数据无法提供你指定的部分指标，以上只回答了可提供的部分。",
        f"The available data cannot provide “{text}”; the answer above covers only what is available." if text
        else "The available data cannot provide part of the requested metrics; the answer above covers only what is available.",
        f"I dati disponibili non possono fornire «{text}»; la risposta sopra copre solo ciò che è disponibile." if text
        else "I dati disponibili non possono fornire parte degli indicatori richiesti; la risposta sopra copre solo ciò che è disponibile.",
    )


def _scope_format(candidate_id):
    """Ollama's OpenAI-compatible endpoint accepts a JSON Schema via response_format."""
    def record(**properties):
        return {"type": "object", "properties": properties, "required": list(properties),
                "additionalProperties": False}

    string = {"type": "string"}
    schema = record(
        selected_ids={"type": "array", "items": {"const": candidate_id}, "minItems": 1, "maxItems": 1},
        subjectKind={"type": "string", "enum": list(SUBJECT_KINDS)}, subjectText=string,
        periodKind={"type": "string", "enum": ["inherit", "range", "unknown"]}, periodText=string,
        requiredFilter=string,
        periods={"type": "array", "items": record(start=string, end=string, label=string)},
        metrics={"type": "array", "items": record(text=string, unit=string, familyId={"type": ["string", "null"]})},
    )
    return {"type": "json_schema", "json_schema": {"name": "factory_business_scope", "strict": True, "schema": schema}}


async def _plan_once(question, catalog, history, factory_id, authorized_subjects,
                     authorized_recommendations, background, catalog_limit_value, audit, period_context=None,
                     business_source=False):
    """Plan with Rex by default, or with Aurora for designated background callers."""
    started = _planner_monotonic()
    if not catalog:
        return [], {"mode": "unavailable", "reason": "当前授权数据没有合格图表"}
    authorized_catalog = list(catalog)
    semantic = authorized_catalog
    required_families: set[str] = set()
    if len(semantic) > MAX_PLANNER_CATALOG:
        return [], {"mode": "unavailable", "reason": "合格图表目录超过AI规划安全上限"}
    # The public catalog stays complete. For an explicit joint question, the
    # provider may choose only the already-validated relationship required by
    # that question. Separate charts cannot satisfy a real joint relation.
    # No candidate is invented or appended when that relationship is absent.
    if period_context is None and is_joint_intent(question):
        required_families = joint_family_requirements(question)
        if not required_families:
            return [], {"mode": "unavailable", "reason": "当前问题包含尚未验证的跨域关系，请分别选择已有联合分析"}
        if not required_families.issubset({item.get("familyId") for item in semantic}):
            return [], {"mode": "unavailable", "reason": "当前授权目录缺少本问题所需的已验证联合关系"}
        semantic = [item for item in semantic if item.get("familyId") in required_families]
    limit = max(len(required_families), catalog_limit_value)
    rule_catalog = semantic
    objects = native_period.business_objects(question)
    require_purchase_basis = (
        business_source and period_context is None and "purchase" in objects
        and "inbound" not in objects and not required_families
    )
    semantic = shortlist(question, semantic, required_families, limit)
    # Ids only (no values, no question text) so a later diagnosis can see what the cut kept.
    audit.update({"shortlistSize": len(semantic), "effectiveLimit": limit,
                  "shortlistIds": [str(item.get("id")) for item in semantic]})
    aliases = {str(item.get("id")): "chart_" + hashlib.sha256(str(item.get("id")).encode("utf-8")).hexdigest()[:16]
               for item in semantic if item.get("id")}
    provider_semantic = [{**item, "id": aliases[str(item["id"])]} for item in semantic]
    native_scope = period_context is not None and period_context.get("task") == "businessScope"
    payload = {
        "messages": [
            {
                "role": "system",
                "content": (
                    "你是工厂经营分析图表规划器。只能从给定目录选择真实id，不能新增、改写或猜测id，"
                    "最多选择4个不同familyId，selected_ids中每一项的familyId必须互异。只返回JSON对象："
                    '{"selected_ids":["目录中的id"],"reason":"简短规划理由"}。'
                    "不要计算数值，不要输出事实、SQL、表名或因果结论。"
                    "筛选约束必须由已应用的范围证明。已选择工厂或期间不等于已筛选品名、品类、规格或范围。"
                    '如无法落实约束，返回{"selected_ids":[],"unsupported":"filter","unsupportedFilter":"从原问逐字摘录无法落实的条件"}。'
                    + ((
                        "按目录的指标说明选择覆盖问题范围的候选，不附加未请求的指标。"
                        "如果目录缺少问题指定的指标或统计口径（如次数、周转天数、指定维度的最高或最低），返回"
                        '{"selected_ids":[],"unsupported":"metric"}，不要用数量合计或相近指标代答。'
                        + ('另填requestedMetric：发货量用shipment_quantity，周转天数用turnover_days，库龄分桶批数用age_batches。'
                           '其他指标省略。未落实的规格等条件另填requiredFilter，逐字摘录，即使选到相关图也必须填。'
                           if business_source else "")
                        + "发货量只用成品发货事实（sourceKey 为 finished-goods-shipment）；销量、订单量和销售金额不能代替发货量。"
                        '问当前在库数量的最小值时，选择相应的库存快照候选并返回"aggregation":"minimum"；'
                        "该字段只表示实际余额的最小值，库存不足或最低库存阈值属于其他口径。"
                        "问某指标与去年同期比较（同比）时，选择该指标按期间加总的候选，并返回"
                        '"comparison":"year_over_year"；本期与去年同期由系统分别读取并计算，你不要计算数值。'
                        "目录里没有该指标时仍按上面的规则返回unsupported metric，不要用相近指标代替。"
                        "区分合计、分项对比、按期趋势和降序排序。指定分组、占比或时间粒度时必须匹配，不用合计降级。"
                        "产品分组不是产品筛选。各产品占总产量用 production.product-share；"
                        "按产品看产量随时间变化用 production.product-trend（月×产品），而非全厂单线或产品合计。"
                        "本厂业务目录中的 purchase 及 purchase-batch-lineage 来源是确认收货或入库事实，"
                        "不代表采购订单。未明确要求实收/入库口径的采购量、采购金额或采购单价，"
                        "以及订购和到货的比较，都需要采购订单口径。"
                        "sourceKey 为 purchase-order 的候选是有效采购订单明细（订购数量、不含税订单金额、"
                        "加权订单单价、订单行订购与实收对比），即采购订单口径；选它们时返回 "
                        '"purchaseBasis":"purchase_order"，且只选符合所需原料、供应商、月份或订单行维度的候选。'
                        '仅限采购订单问题，没有符合所需维度的 purchase-order 候选时返回{"selected_ids":[],"unsupported":"purchase_order"}；'
                        "不得选入库、客户销售或发货图表代答。明确要求实收时仍须核对所需原料、供应商和月份维度。"
                        '当 purchaseBasisRequired 为 true，选图时明确返回 "purchaseBasis":"confirmed_receipts"，'
                        "且只能选择符合所需维度的确认收货候选；缺维度返回 unsupported:metric。"
                        "良品率是良品占比，与不良率、出成率不同；工单生产数量不同于工单数、工单成本。"
                        "如果提问限定了某个具体产品，而数据范围仍是全厂，不要用全厂统计代答。"
                        "目录没有的筛选条件（如销售渠道、客户）或指标（如毛利、批次数）不得用相近图表代答："
                        '整个问题都无法回答时返回上述 unsupported 拒答；只有部分无法回答时照常选择可回答的候选，'
                        '并额外返回"unsupportedPart":"metric"或"filter"，"unsupportedPartText":"从原问逐字摘录无法落实的部分"。'
                        "本页只读，问题要求新增、修改、标记、删除等写操作时，整个问题都是写操作返回"
                        '{"selected_ids":[],"unsupported":"write"}；'
                        '同时包含可查询部分时照常选择候选并额外返回"unsupportedPart":"write"。'
                        "不得假装已执行写操作。"
                        "不良数量未指定工序时选择全部工序，不要混入仅成品入库的数量或不良率；"
                        "只有问题明确限定成品入库时才选择仅成品入库的不良数量。"
                    ) if period_context is None else (
                        '当前步骤规划数据期间。黑湖直答只能落实日期和已核对的产品筛选；规格、产品类别等其他约束不可落实时返回上述筛选拒答。'
                        'JSON额外返回"periods":[{"start":"YYYY-MM-DD",'
                        '"end":"YYYY-MM-DD","label":"简短期间名称"}]。'
                        "日期含首尾两日。相对时间按periodContext.today的业务日期计算，无年份的月份参考referenceYear。"
                        "完整年月日表示单日，start 和 end 都填该日期。"
                        "自然周从周一至周日，本周截至业务日期。"
                        "分别返回用户要求的每个期间并保持提问顺序，不合并比较区间。"
                        "没有指定期间时返回空数组，沿用当前图表期间；提到了期间但无法确定日期时返回null。"
                        "选择对比候选仅限用户要求跨期间比较成品入库良品产量；其余问题选择普通候选。"
                    ))
                ),
            },
            {"role": "user", "content": json.dumps({
                "question": question,
                "history": _sanitized_history(history, aliases),
                "catalog": provider_semantic,
                **({"purchaseBasisRequired": True} if require_purchase_basis else {}),
                **({"periodContext": period_context} if period_context is not None else {}),
            }, ensure_ascii=False)},
        ],
        "temperature": 0,
        "max_tokens": 900,
        "enable_thinking": False,
    }
    if native_scope:
        payload["response_format"] = _scope_format(provider_semantic[0]["id"])
        payload["messages"][0]["content"] = (
            "只规划查询范围，不计算数值。选择唯一范围候选。仅返回JSON："
            '{"selected_ids":["候选id"],"subjectKind":"none","subjectText":"",'
            '"periodKind":"inherit","periodText":"","requiredFilter":"","periods":[],"metrics":[{"text":"原文片段","unit":"","familyId":null}]}。'
            "subjectKind只能是以下四个英文值。named：限定了具体商品或物料名称、品类名或SKU，"
            "无论目录是否有该商品，subjectText逐字摘录名称。group：按产品或物料分别统计、排名。"
            "none：未限定具体对象的总体指标、计数、库存或时间趋势。unknown：歧义或多个具名对象。"
            "分组维度、泛称、规格条件都不是名称。非named时subjectText必须为空串。"
            "periodText独立逐字摘录本问的时间表达，任何语言都要保留原文，只有无时间表达才填空串。"
            "requiredFilter逐字摘录产品名称、期间、指标和单位之外的筛选条件（包括规格范围），没有才填空串。"
            "库存库龄批数不能计算周转天数，缺少所求口径时对应familyId必须为null。"
            "periodKind：无期间或当前快照为inherit，日期不确定为unknown，两者periods均为[]。"
            "有期间为range。识别所有语言，未写年份用referenceYear。每段都填start、end、label。"
            "单个指定月份只填月份精度：start为YYYY-MM，end为空串，由系统计算整月。"
            "其他期间用YYYY-MM-DD含首尾，相对时间按today，本月从当月1日至today，本周从周一至today。"
            "metrics列全所求指标，包括无法回答的项。只有一项时text必须原样复制整个question，保留问号。"
            "多项如批数与重量必须分项，按顺序无损切分，逗号归前项，拼接必须等于完整question。"
            "unit照抄该项要求的单位，未指定填空串。familyId取periodContext.families中对应的指标，"
            "business.scope只是范围候选，不能作为指标。没有对应指标填null，不得用近似指标替代。"
        )
    from common.llm_router import (
        CHART_PLAN_ATTEMPT_TIMEOUT_SECONDS,
        CHART_PLAN_BACKGROUND_ATTEMPT_TIMEOUT_SECONDS,
        CHART_PLAN_BACKGROUND_CHAIN_TIMEOUT_SECONDS,
        CHART_PLAN_CHAIN_TIMEOUT_SECONDS,
        LLMChainExhausted,
        SLOT,
        call_chain,
    )
    if background:
        attempt_timeout = CHART_PLAN_BACKGROUND_ATTEMPT_TIMEOUT_SECONDS
        chain_timeout = CHART_PLAN_BACKGROUND_CHAIN_TIMEOUT_SECONDS
        deadline_seconds = BACKGROUND_PLANNER_DEADLINE_SECONDS
    else:
        attempt_timeout = CHART_PLAN_ATTEMPT_TIMEOUT_SECONDS
        chain_timeout = CHART_PLAN_CHAIN_TIMEOUT_SECONDS
        deadline_seconds = PLANNER_DEADLINE_SECONDS
    deadline = started + deadline_seconds
    unavailable_reason = "当前授权目录没有与问题匹配的图表"
    try:
        if len(json.dumps(payload, ensure_ascii=False).encode("utf-8")) > 50000:
            unavailable_reason = "图表规划请求超过安全上限，当前授权目录没有与问题匹配的图表"
            raise ValueError("planner payload exceeds 50000 bytes")
        from common.llm_metrics import llm_caller_context
        from common.llm_redactor import redaction_scope
        def _sensitive_values() -> dict[str, list[str]]:
            values: dict[str, list[str]] = {"product": [], "customer": [], "phone": [], "sensitive": []}
            for item in authorized_subjects:
                value = item.get("label") if isinstance(item, Mapping) else None
                if isinstance(value, str):
                    values["product"].append(value)
                    values["product"].append(value.split(" · ", 1)[0])
                    sku = item.get("sku")
                    if isinstance(sku, str) and sku:
                        values["product"].append(sku)
            for candidate in authorized_recommendations:
                for field in ("title", "label"):
                    value = candidate.get(field) if isinstance(candidate, Mapping) else None
                    if isinstance(value, str) and value.strip():
                        values["sensitive"].append(value)
                table = candidate.get("tableData") if isinstance(candidate, Mapping) else None
                rows = table.get("rows", []) if isinstance(table, Mapping) else []
                headers = table.get("headers", []) if isinstance(table, Mapping) else []
                for header in headers if isinstance(headers, list) else []:
                    if isinstance(header, str) and header.strip():
                        values["sensitive"].append(header)
                for row in rows if isinstance(rows, list) else []:
                    cells = list(zip(headers, row)) if isinstance(row, list) else list(row.items()) if isinstance(row, Mapping) else []
                    for key, value in cells:
                        if isinstance(value, str) and value.strip():
                            bucket = ("phone" if re.search(r"电话|手机|phone", str(key), re.I)
                                      else "customer" if re.search(r"客户|姓名|联系人|customer|name", str(key), re.I)
                                      else "product" if re.search(r"产品|sku|product", str(key), re.I)
                                      else "sensitive")
                            values[bucket].append(value)
                chart = candidate.get("chart") if isinstance(candidate, Mapping) else None
                def collect_chart_strings(value: Any) -> None:
                    if isinstance(value, str) and value.strip():
                        values["sensitive"].append(value)
                    elif isinstance(value, Mapping):
                        for child in value.values(): collect_chart_strings(child)
                    elif isinstance(value, list):
                        for child in value: collect_chart_strings(child)
                collect_chart_strings(chart)
            return {key: list(dict.fromkeys(items)) for key, items in values.items() if items}
        provider_lookup = {aliases[str(item["id"])]: item for item in semantic}

        def validated_selection(content: Any) -> tuple[list[str], int, dict[str, str], Any]:
            parsed = _parse_llm_json(content)
            scope_fields = ("periodKind", "periodText", "requiredFilter", "subjectKind", "subjectText", "metrics")
            fields = {"selected_ids", "selectedIds", "reason", "unsupported", "unsupportedFilter"}
            if period_context is not None:
                fields.add("periods")
                if native_scope:
                    fields.update(scope_fields)
                    if not {"periods", *scope_fields} <= parsed.keys():
                        raise ValueError("incomplete business scope")
            else:
                fields.update({"aggregation", "comparison", "unsupportedPart", "unsupportedPartText"})
                if business_source:
                    fields.update({"requestedMetric", "requiredFilter"})
            fields.add("purchaseBasis")
            if set(parsed) - fields:
                raise ValueError("planner envelope contains unknown fields")
            selected_aliases = parsed.get("selected_ids", parsed.get("selectedIds"))
            periods = parsed.get("periods", [])
            metric = parsed.get("requestedMetric")
            if metric not in (None, "shipment_quantity", "age_batches", "turnover_days"):
                raise ValueError("invalid requested metric")
            shipment = metric == "shipment_quantity"
            condition = parsed.get("requiredFilter")
            if business_source and isinstance(condition, str) and condition:
                refusal = {"unsupported": "filter"}
                if len(condition) <= 80 and condition in question:
                    refusal["unsupportedFilter"] = condition
                return [], 0, refusal, periods
            if metric == "turnover_days":
                return [], 0, {"unsupported": metric}, periods
            if "unsupported" in parsed or "unsupportedFilter" in parsed:
                unsupported = parsed.get("unsupported", "filter")
                if unsupported not in ("filter", "metric", "purchase_order", "write"):
                    raise ValueError("planner unsupported result requires a valid reason")
                # A refusal wins over stale selections returned in the same envelope.
                if shipment and unsupported in ("purchase_order", "metric"):
                    unsupported = "shipment"
                elif business_source and unsupported == "purchase_order" and not require_purchase_basis:
                    # A refusal by itself is not evidence for the order basis.
                    unsupported = "metric"
                decision = {"unsupported": unsupported}
                condition = parsed.get("unsupportedFilter")
                if unsupported == "filter" and isinstance(condition, str) and 0 < len(condition) <= 80 and condition in question:
                    decision["unsupportedFilter"] = condition
                return [], 0, decision, periods
            part = parsed.get("unsupportedPart")
            if part is not None and part not in ("write", "metric", "filter"):
                raise ValueError("planner unsupportedPart requires a valid reason")
            part_text = parsed.get("unsupportedPartText")
            part_decision = ({key: parsed[key] for key in scope_fields}
                             if native_scope else {})
            if part is not None:
                part_decision["unsupportedPart"] = part
                if isinstance(part_text, str) and 0 < len(part_text) <= 80 and part_text in question:
                    part_decision["unsupportedPartText"] = part_text
            basis = parsed.get("purchaseBasis")
            if basis is not None and basis not in ("confirmed_receipts", "purchase_order"):
                raise ValueError("invalid purchase basis")
            if require_purchase_basis and basis is None:
                return [], 0, {"unsupported": "purchase_order"}, periods
            if not isinstance(selected_aliases, list) or not selected_aliases:
                raise ValueError("planner selection count invalid")

            families: set[str] = set()
            selected: list[str] = []
            for alias in selected_aliases:
                if not isinstance(alias, str) or alias not in provider_lookup:
                    raise ValueError("planner alias outside eligible catalogue")
                item = provider_lookup[alias]
                if business_source and (item.get("id") == "inventory.stock.age:bar") != (metric == "age_batches"):
                    return [], 0, {"unsupported": "metric"}, periods
                if shipment and item.get("sourceKey") != "finished-goods-shipment":
                    return [], 0, {"unsupported": "shipment"}, periods
                if basis == "confirmed_receipts" and item.get("sourceKey") not in {"purchase", "purchase-batch-lineage"}:
                    return [], 0, {"unsupported": "metric"}, periods
                # Order-basis answers come only from order lines, and order lines
                # are used only under an explicit order basis.
                if (basis == "purchase_order") != (item.get("sourceKey") == "purchase-order"):
                    reason = "purchase_order" if require_purchase_basis or not business_source else "metric"
                    return [], 0, {"unsupported": reason}, periods
                family = str(item.get("familyId") or alias)
                if family not in families:
                    families.add(family)
                    selected.append(str(item["id"]))

            if not 1 <= len(selected) <= MAX_SELECTED_CHARTS:
                raise ValueError("planner selection count invalid")
            if not required_families.issubset(families):
                raise ValueError("planner omitted requested joint relationship")
            if "comparison" in parsed:
                # B064: the model decides that year-on-year was asked; the route
                # re-reads both spans and computes it.  Nothing else is accepted.
                if parsed["comparison"] != native_period.YEAR_OVER_YEAR or "aggregation" in parsed:
                    raise ValueError("planner comparison invalid")
                # BI-FA-ASK: an unsupported part asked alongside year-on-year is
                # still reported, never silently dropped.
                return selected, len(selected_aliases) - len(selected), {
                    "comparison": native_period.YEAR_OVER_YEAR, **part_decision}, periods
            if "aggregation" in parsed:
                if parsed["aggregation"] != "minimum" or any(
                    not provider_lookup[alias]["id"].startswith(native_period.QUANTITY_CHART_PREFIXES.get(
                        provider_lookup[alias].get("sourceKey"), ()))
                    or provider_lookup[alias].get("sourceKey") not in native_period.CURRENT_STOCK_SOURCES
                    for alias in selected_aliases
                ):
                    return [], 0, {"unsupported": "metric"}, periods
                return (selected, len(selected_aliases) - len(selected),
                        {"aggregation": "minimum", **part_decision}, periods)
            return selected, len(selected_aliases) - len(selected), part_decision, periods

        def content_validator(content: str) -> Optional[str]:
            try:
                validated_selection(content)
                return None
            except ValueError as exc:
                return str(exc)

        def _duplicate_family_failure(exc: Exception) -> bool:
            if not isinstance(exc, LLMChainExhausted):
                return False
            errors = getattr(exc, "errors", None)
            if not isinstance(errors, list) or not errors:
                return False
            return any(str(error).endswith(
                ": invalid_planner selected duplicate chart family") for error in errors)

        with redaction_scope() as scope, llm_caller_context("factory_chart_conversation", factory_id=factory_id):
            from common.ai_level_context import decision_phase
            scope.register_values(_sensitive_values())

            async def _call(request: Mapping[str, Any]) -> Mapping[str, Any]:
                remaining = deadline - _planner_monotonic()
                if remaining <= 0:
                    raise asyncio.TimeoutError()
                with decision_phase():
                    return await asyncio.wait_for(
                        call_chain(
                            SLOT.CHART,
                            request,
                            timeout=min(attempt_timeout, remaining),
                            total_timeout=min(chain_timeout, remaining),
                            content_validator=content_validator,
                            chart_background=background,
                        ),
                        timeout=remaining,
                    )

            if native_scope:
                from common.llm_router import begin_served_capture
                served = begin_served_capture()
            try:
                response = await _call(payload)
            except Exception as first_error:
                # Duplicate-family evidence plus fixed feedback permits one
                # correction. Other errors alone never trigger a second request.
                if not _duplicate_family_failure(first_error):
                    raise
                retry_payload = copy.deepcopy(payload)
                retry_payload["messages"].append({
                    "role": "user",
                    "content": (
                        "固定校验反馈：上次选择包含重复familyId。请仅从目录重新选择，"
                        "selected_ids每项familyId必须互异，最多4项；仍只返回原JSON格式。"
                    ),
                })
                if len(json.dumps(retry_payload, ensure_ascii=False).encode("utf-8")) > 50000:
                    unavailable_reason = "图表规划纠正请求超过安全上限，当前授权目录没有与问题匹配的图表"
                    raise ValueError("planner correction payload exceeds 50000 bytes") from first_error
                response = await _call(retry_payload)
            finally:
                if native_scope:
                    audit["scopeModel"] = served.get("served_by")
        choices = response.get("choices") if isinstance(response, Mapping) else None
        content = choices[0].get("message", {}).get("content") if choices else None
        selected, duplicate_count, decision, periods = validated_selection(content)
        if duplicate_count:
            logger.info("Factory conversation planner removed %d duplicate chart selections by family", duplicate_count)
        mode = {"mode": "unavailable"} if "unsupported" in decision else {
            "mode": "ai", "reason": "AI仅在当前授权目录中规划图表"}
        mode.update(decision)
        if period_context is not None:
            mode["periods"] = periods
    except Exception as exc:
        if native_scope:
            logger.warning("Factory scope planner failed (%s)", type(exc).__name__)
            return [], {"mode": "unavailable", "scopeFailure": "FA_MODEL_ERROR"}
        logger.warning("Factory conversation AI planner failed (%s): %s", type(exc).__name__, exc)
        if require_purchase_basis:
            # The legacy selector cannot distinguish order facts from receipts.
            return [], {"mode": "unavailable", "fallback": "refusal", "unsupported": "purchase_order"}
        if business_source:
            # A keyword match cannot certify the filters or the requested measure.
            return [], {"mode": "rule", "fallback": "refusal", "unsupported": "unverified"}
        selected = rule_selection(question, rule_catalog, required_families, MAX_SELECTED_CHARTS)
        if not selected:
            timed_out = isinstance(exc, asyncio.TimeoutError) or (
                isinstance(exc, LLMChainExhausted) and exc.timed_out
            )
            reason = "AI 规划超时，关键词规则未命中" if timed_out else unavailable_reason
            return [], {"mode": "unavailable", "reason": reason}
        mode = {"mode": "rule", "reason": RULE_FALLBACK_REASON}
    return selected, mode


def facts_for(selected: Sequence[Mapping[str, Any]], *, summarize: bool = False) -> list[dict[str, Any]]:
    """Render facts from trusted candidate KPIs, never from the planner."""
    facts: list[dict[str, Any]] = []
    for candidate in selected:
        candidate_id = str(candidate.get("id", ""))
        source = str(candidate.get("source", ""))
        kpis = candidate.get("summaryKpis") if summarize else None
        if not isinstance(kpis, list):
            kpis = candidate.get("kpis") if isinstance(candidate.get("kpis"), list) else []
        for index, kpi in enumerate(kpis):
            if not isinstance(kpi, Mapping) or "value" not in kpi:
                continue
            value = kpi.get("value")
            if isinstance(value, (dict, list, tuple, set)):
                continue
            facts.append({
                # Stable ids let the client reconcile a follow-up response
                # without treating the same trusted KPI as a new fact.
                "id": "fact-" + hashlib.sha256(
                    f"{candidate_id}:{index}:{kpi.get('label', '')}".encode("utf-8")
                ).hexdigest()[:16],
                "candidateId": candidate_id,
                "label": str(kpi.get("label") or candidate.get("metric") or candidate_id),
                "value": value,
                "unit": str(kpi.get("unit") or candidate.get("unit") or ""),
                "source": source,
            })
    return facts[:64]


def limitations_for(selected: Sequence[Mapping[str, Any]], catalog: Sequence[Mapping[str, Any]],
                    question: str = "") -> list[str]:
    from smartbi.services.external_production import SOURCE_KEY

    limitations: list[str] = []
    if re.search(r"单位成本|\bunit cost\b", question, re.I) and selected and all(
        str(candidate.get("source", "")).split(" · ", 1)[0] == SOURCE_KEY for candidate in selected
    ):
        limitations.append(_BLACKLAKE_UNIT_COST_GAP)
    for candidate in selected:
        findings = candidate.get("findings") if isinstance(candidate.get("findings"), Mapping) else {}
        explicit = findings.get("limitations") if isinstance(findings.get("limitations"), list) else []
        limitations.extend(str(item) for item in explicit if item)
    families = {_canonical_family(item) for item in selected}
    available = {str(item.get("familyId")) for item in catalog}
    # Only disclose a missing relationship when the question asks for a
    # combined view.  A stock-only question must not receive an unrelated
    # production/quality/cost warning.
    joint_requested = is_joint_intent(question)
    required_families = joint_family_requirements(question) if joint_requested else set()
    for required_family in sorted(required_families - families):
        relationship = {"commerce-joint.sales.stock": "销售-发货-库存",
                        "commerce-joint.customer.channel": "客户-显式渠道-产品"}.get(required_family, "生产-质量-成本")
        limitations.append(f"当前选择未包含已验证的{relationship}联合关系；分开的图表不能冒充已关联分析" if required_family in available
                           else f"当前授权目录没有已验证的{relationship}联合关系，相关维度将分别披露")
    if len(required_families) > 1:
        limitations.append("各类联合关系分别核验，并不代表已合成一张跨域明细表")
    return list(dict.fromkeys(limitations))[:16]


def render_quantity(value: str, unit: str, locale: str) -> str:
    if locale == DEFAULT_AI_LOCALE:
        return f"{value}{unit}"
    if PROFILES[locale]["decimalSeparator"] == ",":
        value = value.translate(str.maketrans(".,", ",."))
    return f"{value} {_ANSWER_TERMS[locale].get(unit, unit)}"


def quantity_fact(label: str, source: str, row: Mapping[str, Any], candidate_id: str) -> dict[str, Any]:
    digest = hashlib.sha256(f"{source}:{row['unit']}".encode("utf-8")).hexdigest()[:16]
    return {"id": f"fact-{digest}", "candidateId": candidate_id, "label": label,
            "value": row["value"], "unit": row["unit"], "source": source}


def stock_minimum_answer(datasets, catalog, selected_ids, locale):
    title = {"zh-CN": "最低库存", "en-US": "Lowest stock balance", "it-IT": "Giacenza minima"}[locale]
    sources = dict.fromkeys(item["sourceKey"] for item in catalog if item["id"] in selected_ids)
    candidates = {(item["sourceKey"], item["unit"]): item["id"] for item in catalog
                  if item["sourceKey"] in sources and item["id"].startswith(
                      native_period.QUANTITY_CHART_PREFIXES[item["sourceKey"]])}
    facts, lines = [], []
    for source in sources:
        label = f"{title} · {native_period.stock_label(source, locale)}"
        balances = native_period.named_stock_balances(datasets, {source})
        for unit, points in sorted(balances.items()):
            minimum = min(value for _, value in points)
            names = sorted({name for name, value in points if value == minimum})
            value = native_period.display_finished_quantity(minimum)
            facts.append(quantity_fact(label, source, {"unit": unit, "value": value}, candidates.get((source, unit), "")))
            lines.append(f"{label}: {', '.join(names)} · {render_quantity(value, unit, locale)}")
    return "\n".join(lines), facts


def render_stock_order(mode, balances, locale, *, finished=False):
    from .metrics import display

    format_quantity = native_period.display_finished_quantity if finished else display
    lines = []
    for unit, points in sorted(balances.items()):
        ordered = sorted(points, key=lambda item: (item[1] if mode == "least" else -item[1], item[0]))
        shown = ordered[:10] if mode == "rank" else [item for item in ordered if item[1] == ordered[0][1]]
        amounts = [f"{name} {render_quantity(format_quantity(value), unit, locale)}" for name, value in shown]
        lines.append(("；" if locale == DEFAULT_AI_LOCALE else "; ").join(amounts))
    return "\n".join(lines)


def render_stock_minimums(rows, locale):
    from .metrics import display

    masters, gaps = [], []
    for row in rows:
        if row["material_id"] is None:
            gaps.append(row)
        else:
            masters.append(row)
    configured, checked, low, unchecked = native_period.stock_minimum_status(masters)
    text = PROFILES[locale]["chartText"]
    limit_label = text["minimum"]
    lines = []
    for name, available, minimum, unit in low:
        actual = render_quantity(display(available), unit, locale)
        limit = render_quantity(display(minimum), unit, locale)
        lines.append(f"{name} {actual}（{limit_label} {limit}）")
    if not lines:
        key = "noShortage" if checked else "noComparable" if configured else "noSettings"
        lines.append(text[key])
    limitations = [f"{text[key]}：{'、'.join(names)}" for key, names in unchecked.items()]
    if gaps:
        quantities = [
            render_quantity(display(row["available"], places=6) if row["available"] is not None else "?",
                            row["stock_unit"] or "?", locale)
            for row in gaps
        ]
        limitations.append(text["unlinkedStock"].format(
            count=sum(row["batch_count"] for row in gaps), quantities=", ".join(quantities)))
    # The dashboard appends limitations to the answer for both response paths.
    return "\n".join(lines), limitations


def _daily_series(question, selected):
    if not selected or not re.search(r"每天|每日|逐日|\bdaily\b|\bper day\b|\bgiornalier[aoie]\b|\bogni giorno\b",
                                     question, re.I):
        return None
    first = selected[0]
    rows = first.get("tableData")
    title = first.get("title")
    if title and isinstance(rows, list) and 1 <= len(rows) <= 8 and all(
        isinstance(row, Mapping)
        and re.fullmatch(r"\d{4}-\d{2}-\d{2}", str(row.get("label", "")))
        and isinstance(row.get("value"), (int, float))
        for row in rows
    ):
        return title, first.get("unit") or "", rows
    return None


_STAGE_FAMILY = "blacklake-production.process."
_STAGE_METRIC_WORDS = {
    "良品数量": ("good quantity", "quantità conforme"),
    "不良数量": ("defective quantity", "quantità non conforme"),
}


def _stage_fact(candidate, fact_label):
    """(stage, locale words) for a per-stage Blacklake quantity fact such as ``分切良品数量``."""
    analysis = candidate.get("analysis") if isinstance(candidate.get("analysis"), Mapping) else {}
    if not str(analysis.get("familyId", "")).startswith(_STAGE_FAMILY):
        return None
    for suffix, words in _STAGE_METRIC_WORDS.items():
        if fact_label.endswith(suffix) and len(fact_label) > len(suffix):
            return fact_label[:-len(suffix)], words
    return None


def _fact_limit(selected):
    """A per-stage listing names every stage; other answers keep the short cap."""
    return 64 if any(_stage_fact_family(item) for item in selected) else 8


def _stage_fact_family(candidate):
    analysis = candidate.get("analysis") if isinstance(candidate.get("analysis"), Mapping) else {}
    return str(analysis.get("familyId", "")).startswith(_STAGE_FAMILY)


def _render_foreign_facts(selected, facts, limitations, locale, daily):
    text = PROFILES[locale]["chartText"]
    terms = _ANSWER_TERMS[locale]
    decimal_comma = PROFILES[locale]["decimalSeparator"] == ","

    def label(value, fallback):
        if value in terms:
            return terms[value]
        return fallback if not value or re.search(r"[\u3400-\u9fff]", value) else value

    def amount(value, unit):
        number = str(value)
        if decimal_comma and re.fullmatch(r"-?\d+(?:,\d{3})*(?:\.\d+)?", number):
            number = number.translate(str.maketrans(".,", ",."))
        return f"{number}{' ' if unit and unit != '%' else ''}{unit}"

    candidates = _catalog_by_id(selected)
    lines = []
    for fact in facts:
        value = fact["value"]
        if value is None or value == "" or re.search(r"[\u3400-\u9fff]", str(value)):
            continue
        candidate = candidates.get(fact["candidateId"], {})
        stage_fact = _stage_fact(candidate, fact["label"])
        if stage_fact:
            # Customer-defined stage names stay verbatim; only the metric wording follows the locale.
            stage, words = stage_fact
            unit = label(fact["unit"], text["unitFallback"]) if fact["unit"] else ""
            lines.append(f"{stage}, {words[0 if locale == 'en-US' else 1]}: {amount(value, unit)}.")
            if len(lines) == _fact_limit(selected):
                break
            continue
        aggregate = fact["label"] in {"合计", "累计口径"}
        name = (label(candidate.get("metric"), text["indicator"].capitalize()) if aggregate
                else label(candidate.get("title") or candidate.get("metric"), text["selectedChart"]))
        metric = label(fact["label"], text["indicator"])
        unit = label(fact["unit"], text["unitFallback"]) if fact["unit"] else ""
        lines.append(f"{name}, {metric}: {amount(value, unit)}.")
        if len(lines) == _fact_limit(selected):
            break
    if daily:
        from .metrics import display

        title, unit, rows = daily
        title = label(title, text["daily"])
        unit = terms.get(unit, unit)
        detail = "; ".join(f"{row['label']}: {amount(display(row['value']), unit)}" for row in rows)
        lines.insert(0, f"{title}: {detail}.")
    if not lines:
        lines.append(text["noValues"])
    if limitations:
        lines.append(text["limitations"])
    return "\n".join(lines)


def _point_scope(summary: Mapping[str, Any], shown: int) -> str:
    count = summary.get("count", shown)
    if summary.get("order") == "desc":
        return f"共{count}项，按数值从高到低" + (f"，列出前{shown}项" if shown < count else "")
    if summary.get("order") == "digest":
        return f"共{count}天，列出首尾和最高最低"
    return f"共{count}天，按日期"


def unit_partitions(selected_ids: Sequence[str], candidates: Sequence[Mapping[str, Any]],
                    limit: int = MAX_SELECTED_CHARTS) -> tuple[list[str], list[str]]:
    """Complete a selection with the other units of the same analysis.

    Quantities in different units cannot be added, so one analysis is built
    once per unit and every copy shares a familyId. The planner may name one
    chart per family, which used to leave the answer on a single arbitrary
    unit. Returns the completed ids and a notice for partitions that exceed
    ``limit``; a missing unit is always disclosed, never silently dropped.
    """
    by_id = _catalog_by_id(candidates)

    def family(item: Mapping[str, Any]) -> str:
        analysis = item.get("analysis") if isinstance(item.get("analysis"), Mapping) else {}
        return str(analysis.get("familyId") or "")

    def unit(item: Mapping[str, Any]) -> str:
        analysis = item.get("analysis") if isinstance(item.get("analysis"), Mapping) else {}
        return str(analysis.get("sourceQuantityUnit") or item.get("unit") or "")

    completed = [item_id for item_id in selected_ids]
    omitted: list[str] = []
    for item_id in selected_ids:
        chosen = by_id.get(item_id)
        # Scope: charts whose facts are their own points (``pointSummary``), where the
        # one-unit answer was observed. Series charts of other sources keep their selection.
        if (chosen is None or "@" not in item_id or not family(chosen)
                or not isinstance(chosen.get("pointSummary"), Mapping)):
            continue
        siblings = [str(item["id"]) for item in candidates
                    if "@" in str(item.get("id", "")) and family(item) == family(chosen)
                    and isinstance(item.get("pointSummary"), Mapping)
                    and str(item["id"]) not in completed]
        room = max(0, limit - len(completed))
        completed.extend(siblings[:room])
        left = [unit(by_id[sibling]) for sibling in siblings[room:]]
        if left:
            name = chosen.get("metric") or chosen.get("title") or family(chosen)
            omitted.append(f"{name}另有 {'、'.join(dict.fromkeys(left))} 单位的数据未在本次列出，不同单位不合并")
    return completed, omitted


def render_answer(question: str, selected: Sequence[Mapping[str, Any]], facts: Sequence[Mapping[str, Any]],
                  limitations: Sequence[str], *, locale: str = DEFAULT_AI_LOCALE) -> str:
    from smartbi.services.external_production import UNAVAILABLE_MESSAGE

    daily = _daily_series(question, selected)
    # Date and product are two views of the same native production quantity.
    # Keep the structured facts for both charts and state shared totals once.
    quantity_ids = {
        str(item["id"]) for item in selected
        if str(item.get("source", "")).split(" · ", 1)[0] == "production"
        and _canonical_family(item) in {"production.products", "production.output", "production.heatmap"}
    }
    compact = len(quantity_ids) > 1 and not is_joint_intent(question) and not native_period.stock_topic(question)
    stock_wording = (len(selected) == 1 and native_period.business_objects(question) == {"inventory"}
                     and not is_joint_intent(question))
    if compact:
        seen = set()
        unique = []
        for fact in facts:
            key = (fact["source"], fact["value"], fact["unit"])
            if fact["candidateId"] in quantity_ids and fact["label"] == "合计":
                if key in seen:
                    continue
                seen.add(key)
            unique.append(fact)
        facts = unique
    if locale != DEFAULT_AI_LOCALE:
        return _render_foreign_facts(selected, facts, limitations, locale, daily)

    candidates = _catalog_by_id(selected)
    readings = []
    stated = []
    sections: dict[str, list[str]] = {}
    for fact in facts:
        value = fact["value"]
        if value is None or value == "":
            continue
        label = fact["label"]
        candidate = candidates.get(fact["candidateId"], {})
        aggregate = label in {"合计", "累计口径"}
        if aggregate:
            metric = candidate.get("metric")
            analysis = candidate.get("analysis") if isinstance(candidate.get("analysis"), Mapping) else {}
            partition = analysis.get("sourceQuantityUnit")
            if metric and partition and sum(
                1 for other in selected if isinstance(other.get("analysis"), Mapping)
                and other["analysis"].get("familyId") == analysis.get("familyId")
            ) > 1:
                # Several units of one analysis are in this answer: each figure names its unit.
                metric = f"{metric}（按 {partition}）"
            if metric:
                label = f"{metric}合计" if label == "合计" else f"{metric}（{label}）"
        elif isinstance(candidate.get("pointSummary"), Mapping) and candidate["pointSummary"].get("count", 0) > 1:
            # Points of one chart stay under that chart's name: a bare
            # "code为数量" list says neither what is listed nor how it was chosen.
            points = sections.setdefault(fact["candidateId"], [])
            role = (("最早", "最近", "最高", "最低")[len(points)] + " "
                    if candidate["pointSummary"].get("order") == "digest" and len(points) < 4 else "")
            points.append(f"{role}{label}为{value}{fact['unit']}")
            continue
        # Two charts of one metric carry the same total; state it once.
        figure = (str(fact.get("source", "")), str(value), fact["unit"])
        if any(figure == seen and (name in label or label in name) for seen, name in stated):
            continue
        stated.append((figure, label))
        readings.append(f"{label}为{value}{fact['unit']}")
    shown = _fact_limit(selected)
    lines = ["；".join(readings[:shown]) + "。"] if readings else []
    if compact and readings:
        lines = [reading + "。" for reading in readings[:shown]]
    for candidate in selected:
        points = sections.get(str(candidate.get("id")))
        if points:
            lines.append(f"{candidate.get('title') or candidate.get('metric')}"
                         f"（{_point_scope(candidate['pointSummary'], len(points))}）：" + "；".join(points) + "。")
    if not lines:
        lines = ["暂无可直接汇总的数值，请查看下方图表明细。"]
    if _BLACKLAKE_UNIT_COST_GAP in limitations:
        lines.insert(0, _BLACKLAKE_UNIT_COST_GAP + "。")
    elif UNAVAILABLE_MESSAGE in limitations and re.search(r"出成率|\byield rate\b", question, re.I):
        lines.insert(0, UNAVAILABLE_MESSAGE + "出成率。")
    elif daily:
        from .metrics import display

        title, unit, rows = daily
        detail = "，".join(f"{row['label']}为{display(row['value'])}{unit}" for row in rows)
        lines.insert(0, f"{title}：{detail}。")
    findings = []
    multi_chart = len(selected) > 1
    grouped = {"good": [], "attention": [], "suggestions": []}
    labels = {"good": "做得好", "attention": "需关注", "suggestions": "建议"}
    for candidate in selected:
        raw_findings = candidate.get("findings") if isinstance(candidate.get("findings"), Mapping) else {}
        for bucket in ("good", "attention", "suggestions"):
            values = raw_findings.get(bucket) if isinstance(raw_findings.get(bucket), list) else []
            if compact or stock_wording:
                for value in values:
                    if not value or value in limitations or value in grouped[bucket]:
                        continue
                    if bucket == "attention" and candidate["id"] in quantity_ids and value.startswith(f"{candidate.get('metric')}合计 "):
                        continue
                    grouped[bucket].append(value)
                continue
            metric = str(candidate.get("metric") or "")
            for value in values[:2]:
                if not value:
                    continue
                if not multi_chart:
                    findings.append(f"{labels[bucket]}：{value}")
                    continue
                # Keep each reading tied to its metric while stating the section label once.
                entry = f"{metric}：{value}" if metric and metric not in value and value not in limitations else value
                if entry not in grouped[bucket] and sum(map(len, grouped.values())) < 8:
                    grouped[bucket].append(entry)
    if compact or stock_wording:
        findings = [f"{labels[bucket]}：" + "；".join(values[:2]) for bucket, values in grouped.items() if values]
    elif multi_chart:
        findings = [f"{labels[bucket]}：" + "；".join(values) for bucket, values in grouped.items() if values]
    if findings:
        if multi_chart and not compact:
            lines.extend(["分析：", *findings])
        else:
            lines.append("分析：" + "；".join(findings[:8]))
    if limitations:
        lines.append("限制：" + "；".join(limitations[:4]))
    return "\n".join(lines)


def _joint_axes(question: str) -> set[str]:
    patterns = {"production": r"生产|产量|\b(?:production|outputs?)\b",
                "quality": r"质量|质检|检验|良品|\b(?:quality|qc|good|yields?|inspections?)\b",
                "cost": r"成本|\bcosts?\b", "sales": r"销售|发货|\b(?:sales|shipments?)\b",
                "inventory": r"库存|\b(?:stocks?|inventory)\b", "purchase": r"采购|供应商收货|采购收货|采购入库|\b(?:purchases?|purchase\s+receipts?|supplier\s+(?:receipts?|inbound))\b",
                "customer": r"客户|\bcustomers?\b",
                "channel": r"渠道|\bchannels?\b"}
    return {axis for axis, pattern in patterns.items() if re.search(pattern, question, re.I)}


def is_joint_intent(question: str) -> bool:
    """Recognize a requested multi-axis relationship, not merely a chart word."""
    if re.search(r"不要(?:关联|联合)|不做(?:关联|联合)|分别(?:看|查看|分析)|do not (?:join|combine)|separately", question, re.I):
        return False
    return bool(re.search(r"关联|联合|综合|多维度|放一起|一起看|同时|compare|together|combined|multi[- ]?dimensional", question, re.I)
                and len(_joint_axes(question)) >= 2)


def joint_family_requirements(question: str) -> set[str]:
    """Return every proven relationship requested; an empty set is unsupported."""
    families: set[str] = set()
    axes = _joint_axes(question)
    covered: set[str] = set()
    if {"customer", "channel"}.issubset(axes):
        families.add("commerce-joint.customer.channel")
        covered.update({"customer", "channel", "sales"})
    if {"sales", "inventory"}.issubset(axes):
        families.add("commerce-joint.sales.stock")
        covered.update({"sales", "inventory"})
    if {"purchase", "inventory"}.issubset(axes):
        families.add("purchase-batch-lineage.purchase.inventory")
        covered.update({"purchase", "inventory"})
    if len(axes & {"production", "quality", "cost"}) >= 2:
        if re.search(r"多表|跨表|跨数据|质检|检验|\bqc\b|inspection|cross[- ]?table|multiple tables|across tables|across sources", question, re.I):
            families.add("production.inspection_fused")
        else:
            families.add("production.fused")
        covered.update({"production", "quality", "cost"})
    return families if axes.issubset(covered) else set()


def joint_family_requirement(question: str) -> str:
    """Compatibility for callers that only handle one relationship."""
    families = joint_family_requirements(question)
    return next(iter(families)) if len(families) == 1 else ""


async def business_scope(question, factory_id, scope, subjects, recommendations, history=(), *, cache_scope=None):
    """Cache scope separately from chart selection. Validate against fresh metadata even on a hit."""
    from smartbi.services.external_production import business_today

    families = {item["familyId"]: item["metric"] for item in semantic_catalog(recommendations)}
    candidate = {"id": "business.scope", "familyId": "business.scope", "metric": "查询范围"}
    _, mode = await plan(
        question, [candidate], history, factory_id=factory_id, authorized_subjects=subjects,
        authorized_recommendations=recommendations, cache_scope=cache_scope,
        allow_cache=cache_scope is not None, data_version={"businessScope": scope, "constraintsVersion": 2},
        period_context={"task": "businessScope", "today": business_today().isoformat(),
                        "referenceYear": scope["year"], "families": families,
                        "currentWindow": scope.get(native_period.WINDOW_KEY),
                        "currentChart": {key: scope[key] for key in ("year", "period_type", "start_month", "end_month")}})
    return mode


def planned_subject(mode, question, subjects, explicit):
    kind, text = mode.get("subjectKind"), mode.get("subjectText")
    if kind in ("group", "none"):
        if text != "":
            return None, "FA_GROUP_TEXT" if kind == "group" else "FA_NONE_TEXT", None
        if explicit and not any(str(item.get("id")) == explicit for item in subjects if item.get("id")):
            return None, "FA_SELECTION_MISSING", None
        return explicit, None, None
    if kind != "named":
        return None, "FA_SUBJECT_UNKNOWN" if kind == "unknown" else "FA_SUBJECT_KIND", None
    if not isinstance(text, str) or not text.strip():
        return None, "FA_NAME_EMPTY", None
    if text not in question:
        return None, "FA_NAME_UNGROUNDED", None
    matches = {str(item["id"]): item for item in subjects if item.get("id") and text in (
        item.get("label"), item.get("sku"), str(item.get("label") or "").split(" · ", 1)[0])}
    if not matches:
        return None, "FA_CATALOG_MISS", matches
    if len(matches) > 1:
        return None, "FA_MULTIPLE", matches
    if explicit and explicit not in matches:
        return None, "FA_SELECTION_CONFLICT", matches
    return next(iter(matches)), None, matches


def metric_items(mode, question):
    items = mode.get("metrics")
    if not isinstance(items, list) or not 1 <= len(items) <= 16:
        return None
    result = []
    for item in items:
        if not isinstance(item, dict) or set(item) != {"text", "unit", "familyId"}:
            return None
        text, unit, family = item["text"], item["unit"], item["familyId"]
        if (not isinstance(text, str) or not text.strip() or text not in question
                or not isinstance(unit, str) or len(unit) > 24 or unit not in text
                or (family is not None and (not isinstance(family, str) or not family))):
            return None
        result.append(item)
    # Lossless segmentation makes a dropped clause detectable without interpreting the sentence.
    if normalize_question("".join(item["text"] for item in result)) != normalize_question(question):
        return None
    return result


def metric_evidence(items, selected, facts, locale):
    from .planner_catalog import _unit
    from .blacklake_ask import localized_text

    families = {item["id"]: item["familyId"] for item in semantic_catalog(selected)}
    rows, notes = [], []
    for item in items:
        family, unit = item["familyId"], item["unit"]
        evidence = [fact for fact in facts if family and families.get(fact.get("candidateId")) == family and fact.get("id")
                    and fact.get("value") not in (None, "") and (not unit or _unit(fact.get("unit") or "") == _unit(unit))]
        status = "supported" if evidence else "missing" if family in families.values() else "unsupported"
        rows.append({"text": item["text"], "unit": unit, "status": status,
                     "factIds": [fact["id"] for fact in evidence]})
        label = item["text"] + (f" ({unit})" if unit and unit not in item["text"] else "")
        if evidence:
            detail = "、".join(f"{fact.get('label', '')} {fact['value']}{fact.get('unit') or ''}" for fact in evidence)
        elif status == "missing":
            detail = localized_text(locale, "本期没有对应单位的可核对数据", "No matching data in this unit",
                                    "Nessun dato disponibile in questa unità")
        else:
            detail = localized_text(locale, "当前无法提供该指标", "Metric unavailable", "Metrica non disponibile")
        notes.append(f"{label} — {detail}")
    return rows, notes


def resolve_subject(question: str, subjects: Sequence[Mapping[str, Any]], explicit: Optional[str] = None,
                    *, defer_bare: bool = False, grouping_ok: bool = False) -> tuple[Optional[str], Optional[str]]:
    """Resolve only an exact/unique authorized product; unknown is clarification."""
    entries = [(str(item.get("id")), str(item.get("label"))) for item in subjects if item.get("id") and item.get("label")]
    if explicit:
        if any(item_id == explicit for item_id, _ in entries):
            return explicit, None
        return None, "所选产品不在当前工厂授权数据目录中"
    exact = [(item_id, label) for item_id, label in entries if label and label in question]
    if len(exact) == 1:
        return exact[0][0], None
    if len(exact) > 1:
        return None, "产品名称对应多个授权产品，请选择明确的产品"
    sku_matches = [
        str(item["id"]) for item in subjects if item.get("id") and item.get("sku")
        and re.search(r"(?<![A-Za-z0-9])" + re.escape(str(item["sku"])) + r"(?![A-Za-z0-9])", question)
    ]
    if len(sku_matches) == 1:
        return sku_matches[0], None
    if sku_matches:
        return None, "问题中包含多个授权产品，请选择明确的产品"
    # A product/SKU marker makes an unknown product explicit.  Generic
    # analysis words are excluded so normal questions keep factory scope.
    generic = re.search(r"(?:按|以|从|看)?产品(?:维度|类别|名称|排名|比较|分析|成本|产量|质量)|哪个产品|哪些产品", question)
    marker = re.search(r"(?:(?<!哪几个)(?<!什么)(?<!多少)产品|SKU|sku)[：:\s-]*([^，。！？?\s]{1,40})", question)
    if grouping_ok and marker and re.search(r"(?:各|每个|每种)产品", question[max(0, marker.start() - 2):marker.start() + 2]):
        marker = None
    # grouping_ok: the authorized catalogue has a by-product chart, so 各/每个/每种+产品 is the grouping axis, not a name.
    generic_prefixes = (
        "分析", "趋势", "质量", "成本", "产量", "销售", "采购", "比较", "哪个", "哪些", "高", "低",
        "变化", "结构", "排名", "按", "类别", "名称", "维度", "哪几个", "是哪几个", "有哪些",
    )
    if marker and not generic and not marker.group(1).startswith(generic_prefixes):
        token = marker.group(1)
        # The possessive particle belongs to the product dimension, not the
        # name slot. An explicit name after a separator still requires grounding.
        if marker.group(0) == f"产品{token}" and token.startswith("的"):
            return None, None
        base_matches = [(item_id, label) for item_id, label in entries
                        if label.split(" · ", 1)[0] == token or token in label.split(" · ", 1)[0]]
        if len(base_matches) > 1:
            return None, "产品名称对应多个授权产品，请选择明确的产品"
        if len(base_matches) == 1:
            return base_matches[0][0], None
        if defer_bare and marker.group(0).startswith("产品") and not blacklake_explicit_code(question):
            # Blacklake's planner interprets unbound product wording. A bare
            # marker can refer to the grouping axis instead of naming an SKU.
            return None, None
        return None, "问题中的产品不在当前工厂授权数据目录中"
    return None, None


def resolve_period(question: str, scope: Mapping[str, Any], *, today=None) -> tuple[dict[str, Any], Optional[str]]:
    """Resolve common periods; unsupported period language fails closed."""
    from .native_period import LEGACY_RELATIVE, MONTH, YEAR

    if "季度" in question:
        return dict(scope), "季度表达暂不支持，请明确年份或月份区间"
    years = {int(value) for value in YEAR.findall(question)}
    months = [int(value) for value in MONTH.findall(question)]
    relative = LEGACY_RELATIVE.findall(question)
    if len(years) > 1 or len(relative) > 1:
        return dict(scope), "问题包含多个不明确期间，请明确一个期间"
    rolling = False
    if relative:
        token = relative[0]
        current = today or date.today()
        if token == "今年":
            years = {current.year}
        elif token == "去年":
            years = {current.year - 1}
        elif token == "前年":
            years = {current.year - 2}
        elif token in {"上月", "上个月"}:
            previous_year, previous_month = current.year, current.month - 1
            if previous_month == 0:
                previous_year, previous_month = current.year - 1, 12
            years, months = {previous_year}, [previous_month]
        else:
            match = re.search(r"(\d+|一|二|两|三|四|五|六|七|八|九|十)", token)
            count = {"一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9, "十": 10}.get(match.group(1), int(match.group(1)) if match and match.group(1).isdigit() else 1) if match else 1
            rolling = True
            if current.month - count + 1 < 1:
                return dict(scope), "最近期间跨年度，暂请明确一个年份和月份区间"
            years, months = {current.year}, list(range(current.month - count + 1, current.month + 1))
    if re.search(r"近\s*[一二两三四五六七八九十\d]+年|最近\s*[一二两三四五六七八九十\d]+年|近\s*[一二两三四五六七八九十\d]+天", question):
        return dict(scope), "近年或近天的滚动期间暂不支持，请明确年份或月份区间"
    if not years and not months and re.search(r"季度|期间|月份|年度", question):
        return dict(scope), "期间表达暂不支持，请明确年份或月份区间"
    if len(years) > 1:
        return dict(scope), "问题包含多个年份，请明确一个期间"
    if len(months) > 2 and not rolling:
        return dict(scope), "问题包含多个不明确月份，请明确期间"
    result = dict(scope)
    if years:
        result["year"] = next(iter(years))
        result["period_type"] = "year"
        result["start_month"], result["end_month"] = 1, 12
    if months:
        result["period_type"] = "month_range"
        result["start_month"] = min(months)
        result["end_month"] = max(months)
    return result, None


def apply_explicit_period(scope: Mapping[str, Any], *, year: Optional[int] = None,
                          period_type: Optional[str] = None, start_month: Optional[int] = None,
                          end_month: Optional[int] = None) -> tuple[dict[str, Any], Optional[str], bool]:
    """Apply explicit API period fields, rejecting incomplete/conflicting input."""
    supplied = any(value is not None for value in (year, period_type, start_month, end_month))
    result = dict(scope)
    if not supplied:
        return result, None, False
    if year is not None:
        result["year"] = int(year)
    chosen = period_type or result.get("period_type", "all")
    if chosen not in {"all", "year", "month_range"}:
        return result, "期间类型无效", True
    if chosen == "month_range":
        if start_month is None or end_month is None:
            return result, "月份区间必须同时提供开始和结束月份", True
        if int(start_month) > int(end_month):
            return result, "开始月份不能晚于结束月份", True
        result["start_month"], result["end_month"] = int(start_month), int(end_month)
    elif chosen == "year":
        if (start_month is not None and int(start_month) != 1) or (end_month is not None and int(end_month) != 12):
            return result, "全年期间必须为1至12月", True
        result["start_month"], result["end_month"] = 1, 12
    else:
        # Web/RN send the complete 1..12 defaults even for all-history.  They
        # are a soft baseline, not an explicit month constraint.
        if (start_month is not None and int(start_month) != 1) or (end_month is not None and int(end_month) != 12):
            return result, "全部历史期间不能指定月份", True
        result["start_month"], result["end_month"] = 1, 12
    result["period_type"] = chosen
    return result, None, True


def scope_for_context(context: ConversationContext, question: str, explicit_subject: Optional[str],
                      subjects: Sequence[Mapping[str, Any]] = (),
                      *, year: Optional[int] = None, period_type: Optional[str] = None,
                      start_month: Optional[int] = None, end_month: Optional[int] = None,
                      exact_ranges: bool = False, defer_bare_subject: bool = False) -> tuple[dict[str, Any], Optional[str], Optional[str]]:
    from . import native_period

    subject, subject_error = resolve_subject(question, subjects, explicit_subject, defer_bare=defer_bare_subject)
    period_question = question
    if subject:
        for item in subjects:
            if str(item.get("id")) == subject:
                period_question = period_question.replace(str(item.get("label", "")), " ")
                break
    window_scope, period_error = native_period.resolve(period_question, context.scope, source=context.source, exact_ranges=exact_ranges)
    question_scope = window_scope
    if not period_error:
        question_scope, period_error = resolve_period(native_period.strip(period_question, context.source, exact_ranges=exact_ranges), window_scope)
        if not period_error:
            question_scope, period_error = native_period.finish(period_question, window_scope, question_scope, context.source)
    scope, explicit_error, explicit_present = apply_explicit_period(
        context.scope, year=year, period_type=period_type,
        start_month=start_month, end_month=end_month)
    if period_error or explicit_error:
        return scope, None, period_error or explicit_error
    hard_explicit = (period_type in {"year", "month_range"} or
                     (period_type is None and any(value is not None for value in (year, start_month, end_month))))
    if hard_explicit and native_period.matches_explicit_calendar(period_question, scope, question_scope):
        question_scope = scope
    exact_within = hard_explicit and native_period.exact_range_within_explicit(period_question, scope, question_scope)
    if hard_explicit and question_scope != context.scope and question_scope != scope and not exact_within:
        return scope, None, "问题中的自然语言期间与显式期间不一致，请只指定一个期间"
    if exact_within or not explicit_present or (not hard_explicit and (native_period.stock_topic(question)
                                                       or context.scope.get(native_period.STOCK_KEY)
                                                       or context.source == "business" and native_period.has_foreign_period(period_question))
                                and question_scope != context.scope):
        scope = question_scope
    if subject:
        scope["analysis_subject"] = subject
        scope["guided"] = True
    return scope, subject, period_error


def public_catalog(catalog: Sequence[Mapping[str, Any]]) -> list[dict[str, Any]]:
    return [dict(item) for item in catalog]


def is_cancel(question: str) -> bool:
    return bool(re.search(r"(?:取消|放弃|退出|结束)(?:本轮|这次|分析|对话)?", question)
                # Only the suggested prompts; words like "cancelled orders" must stay questions.
                or re.fullmatch(r"\s*(?:cancel this analysis|annulla questa analisi)\s*[.!。]?\s*", question, re.I))


async def is_independent_after_subject_clarification(question: str, context: ConversationContext) -> bool:
    from common.ai_level_context import decision_phase
    from common.llm_router import call_decision_choice
    from common.process_secret_harness import PROCESS_SECRET_HARNESS

    choices = [
        ("reply", "The message supplies a product, corrects it, or continues the pending product-scoped request."),
        ("fresh", "The message is a self-contained new request that can be understood without the pending product."),
        ("unclear", "The message depends on prior context or does not clearly establish a new request."),
    ]
    payload = {"question": question, "pending": {"field": "product", "source": context.source,
               "question": context.history[-1].get("question") if context.history else None}}
    try:
        with decision_phase():
            scores = await call_decision_choice([
                {"role": "system", "content": PROCESS_SECRET_HARNESS + "\n"
                 "Decide how the latest message relates to the pending clarification. "
                 "Do not broaden the original request. Use fresh only for a complete independent request."},
                {"role": "user", "content": json.dumps(payload, ensure_ascii=False)},
            ], choices, name="factory_pending_subject")
        fresh = scores.get("fresh", 0)
        return fresh >= 0.65 and fresh > max(scores.get("reply", 0), scores.get("unclear", 0))
    except Exception:
        logger.warning("Factory subject clarification decision unavailable", exc_info=True)
        return False


def touch_context(context: ConversationContext, question: str, selected_ids: Sequence[str] = (),
                  *, unresolved_product: Optional[bool] = None,
                  scope: Optional[Mapping[str, Any]] = None,
                  unresolved_period: Optional[bool] = None,
                  period_error: Optional[str] = None) -> None:
    selected = [str(item) for item in selected_ids[:MAX_SELECTED_CHARTS]]
    context.history.append({"question": question[:1000], "selectedIds": selected})
    del context.history[:-MAX_HISTORY]
    context.selected_ids = selected
    if unresolved_product is not None:
        context.unresolved_product = bool(unresolved_product)
    if unresolved_period is not None:
        context.unresolved_period = bool(unresolved_period)
    if period_error is not None:
        context.period_error = period_error
    if scope is not None:
        context.scope = dict(scope)
    context.version += 1
    context.expires_at = time.monotonic() + CONTEXT_TTL_SECONDS


async def create_shared_context(owner, source, upload_id, scope, *, question="", unresolved_product=False):
    """Create production state in PostgreSQL; no in-process fallback."""
    from .conversation_store import get_store
    # Keep explicit uploaded role selection in the durable scope.  It is
    # authority for every follow-up, not a hint from which siblings may be
    # rediscovered.  The API validates values; this canonicalization prevents
    # aliases or omitted role ids being persisted by a caller.
    if isinstance(scope, Mapping) and isinstance(scope.get("uploadedJoinSelection"), Mapping):
        selected = scope["uploadedJoinSelection"]
        keys = ("uploadId", "inspectionUploadId", "costUploadId")
        if all(key in selected for key in keys):
            scope = {**dict(scope), "uploadedJoinSelection": {
                **{key: int(selected[key]) for key in keys},
                "roles": {
                    "production": int(selected["uploadId"]),
                    "inspection": int(selected["inspectionUploadId"]),
                    "cost": int(selected["costUploadId"]),
                },
            }}
    context = await get_store().create(owner, source, upload_id, scope, ConversationContext)
    # The accepted turn is recorded by touch_context after rendering; do not
    # pre-seed the same question here (which would duplicate history).
    return context


async def claim_shared_context(context_id, owner):
    from .conversation_store import get_store
    return await get_store().claim(context_id, owner, ConversationContext)


async def save_shared_context(context):
    from .conversation_store import get_store
    return await get_store().save(context)


async def release_shared_context(context):
    from .conversation_store import get_store
    return await get_store().release(context)


__all__ = [
    "ConversationContext", "CONTEXT_TTL_SECONDS", "MAX_CONTEXTS", "clear_contexts",
    "_new_context", "_context_for", "semantic_catalog", "plan", "facts_for",
    "limitations_for", "render_answer", "resolve_subject", "resolve_period",
    "scope_for_context", "apply_explicit_period", "public_catalog", "is_cancel", "touch_context", "is_joint_intent", "joint_family_requirement", "joint_family_requirements",
    "create_shared_context", "claim_shared_context", "save_shared_context", "release_shared_context",
]
