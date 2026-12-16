"""Price authorization and text checks for the public SmartBI insight routes."""
import logging
import math
import os
import re
import unicodedata

import httpx

from common.smartbi_analysis_cache import request_scope
from smartbi.services.chat_session_service import parse_trusted_user_id
from smartbi.services.factory_charts.finance_auth import java_base_url

logger = logging.getLogger(__name__)
_CURRENCY = (
    r"[¥$€£]|元|人民币|美元|港元|日元|欧元|"
    r"(?:CNY|RMB|USD|EUR|HKD|JPY|GBP|yuan|renminbi|euros?|dollars?|dollari|pounds?|sterling|sterline)(?![a-z])"
)
_DIGITS = r"[0-9]+(?:[,.][0-9]+|[ '’][0-9]{3}(?![0-9]))*"
_NUMBER = rf"{_DIGITS}|[零〇一二两三四五六七八九十百千万亿壹贰叁肆伍陆柒捌玖拾佰仟]+"
_SCALE = r"\s*(?:万亿|[万亿千])"
_PRICE_LABEL = (
    r"售价|单价|价格|成本|金额|营业额|销售额|营收|总额|利润|毛利|实付|应收|应付|"
    r"\b(?:prices?|costs?|amounts?|revenues?|profits?|sales|turnover|margins?|"
    r"prezz[oi]|cost[oi]|import[oi]|ricav[oi]|fatturat[oi]|util[ei]|profitt[oi]|margin[ei]|vendit[ae])\b"
)
_PRICE_LABEL_RE = re.compile(_PRICE_LABEL, re.IGNORECASE)
_MONEY = re.compile(
    rf"(?:{_CURRENCY})\s*[-+−]?\s*(?:{_NUMBER})(?:{_SCALE}(?:\s*[元块])?)?"
    # Keep the shared upload vocabulary unchanged: 块 can also count objects.
    rf"|(?:{_NUMBER}){_SCALE}\s*块"
    rf"|(?:{_NUMBER})(?:{_SCALE})?\s*(?:{_CURRENCY})"
    rf"|(?:{_PRICE_LABEL})[^0-9\n。！？;；]{{0,14}}?[-+]?\s*(?:{_NUMBER})"
    rf"(?:{_SCALE}(?:\s*(?:{_CURRENCY}|块))?)?"
    r"(?![0-9]|[,.][0-9]|[ '’][0-9]{3})(?!\s*(?:%|个百分点|年|月|日))",
    re.IGNORECASE,
)
_UNQUALIFIED = re.compile(
    rf"{_DIGITS}(?![0-9]|[,.][0-9]|[ '’][0-9]{{3}})"
    r"(?!\s*(?:%|笔|单|家|件|次|个|项|倍|条|"
    r"(?:orders?|stores?|units?|items?|pieces?|ordin[ei]|negoz[io]|unità|pezz[oi]|voc[ei])\b))",
    re.IGNORECASE,
)
_SPELLED_SCALE = re.compile(
    r"\b(?:hundreds?|thousands?|millions?|billions?|\w*cento\w*|mille\w*|\w+mila|milion[ei]|miliard[oi])\b",
    re.IGNORECASE,
)
_SPELLED_NUMBER = (
    # Chart prose can join a Latin number word directly to Chinese text.
    r"(?:\b|(?<=[一-鿿]))(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|"
    r"thirteen|fourteen|fifteen|sixteen|seventeen|eighteen|nineteen|twenty|thirty|forty|fifty|sixty|seventy|eighty|ninety|"
    r"un|una|uno|due|tre|quattro|cinque|sei|sette|otto|nove|dieci|undici|dodici|"
    r"tredici|quattordici|quindici|sedici|diciassette|diciotto|diciannove|"
    r"(?:vent|trent|quarant|cinquant|sessant|settant|ottant|novant)(?:uno|otto)|"
    r"(?:venti|trenta|quaranta|cinquanta|sessanta|settanta|ottanta|novanta)"
    r"(?:due|tr[eé]|quattro|cinque|sei|sette|nove)?)(?:\b|(?=[一-鿿]))"
)
# Python re has no \p{Sc}. Keep the Unicode currency symbols local to prose.
_SPELLED_SYMBOL = (
    r"[$¢-¥\u058f\u060b\u07fe\u07ff\u09f2\u09f3\u09fb\u0af1\u0bf9\u0e3f\u17db"
    r"\u20a0-\u20c0\ua838\ufdfc\ufe69\uff04\uffe0\uffe1\uffe5\uffe6"
    r"\U00011fdd-\U00011fe0\U0001e2ff\U0001ecb0]"
)
_SPELLED_CURRENCY_AMOUNT = re.compile(
    rf"{_SPELLED_NUMBER}(?:\s*{_SPELLED_SYMBOL}|\s+(?:{_CURRENCY}))"
    rf"|{_SPELLED_SYMBOL}\s*{_SPELLED_NUMBER}"
    rf"|(?<![a-z])(?:{_CURRENCY})\s+{_SPELLED_NUMBER}",
    re.IGNORECASE,
)
# Uploaded columns may have arbitrary names. Only explicit operational measures
# are eligible when the configured price check denies access.
OPERATING_MEASURE = re.compile(
    r"^(?:quantity|qty|count|order_count|bill_count|store_count|production_quantity|sales_quantity|output_quantity"
    r"|数量|产量|销量|销售数量|生产数量|完成数量|合格数量|订单数|账单数|门店数|件数|重量)$",
    re.IGNORECASE,
)
_OPERATING_NUMBER = re.compile(r"[-+]?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?")
_CURRENCY_RE = re.compile(rf"(?:{_CURRENCY}|{_SPELLED_SYMBOL})", re.IGNORECASE)
_DATE_OR_CODE = re.compile(
    r"\b\d{4}[-/]\d{1,2}(?:[-/]\d{1,2})?\b|\d{4}\s*年(?:\s*\d{1,2}\s*月(?:\s*\d{1,2}\s*[日号])?)?"
    r"|(?:\bSKU|产品编码|工单号|批次号)\s*[:#-]?\s*[A-Za-z0-9_-]+", re.IGNORECASE,
)


def parse_operating_quantity(value) -> int | float | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, str):
        value = unicodedata.normalize("NFKC", value).strip()
        if not _OPERATING_NUMBER.fullmatch(value):
            return None
        value = float(value.replace(",", ""))
    if isinstance(value, (int, float)) and math.isfinite(value):
        return value
    return None


def contains_amount(text: str, *, include_unqualified: bool = False) -> bool:
    normalized = unicodedata.normalize("NFKC", text)
    return bool(_MONEY.search(normalized) or (include_unqualified and _UNQUALIFIED.search(normalized)))


def is_price_label(text: str) -> bool:
    return bool(_PRICE_LABEL_RE.search(unicodedata.normalize("NFKC", text)))


def contains_amount_label(text: str) -> bool:
    """Treat a reference that combines a price label with an unqualified value as sensitive."""
    normalized = unicodedata.normalize("NFKC", text)
    price_label = _PRICE_LABEL_RE.search(normalized)
    return bool(
        _MONEY.search(normalized)
        or _SPELLED_CURRENCY_AMOUNT.search(normalized)
        or (price_label and _UNQUALIFIED.search(_DATE_OR_CODE.sub("", normalized)))
        or (_SPELLED_SCALE.search(normalized) and (price_label or _CURRENCY_RE.search(normalized)))
    )


def redact_amounts(text: str, *, include_unqualified: bool = False) -> str:
    normalized = unicodedata.normalize("NFKC", text)
    masked = _MONEY.sub("（金额已隐藏）", normalized)
    return _UNQUALIFIED.sub("（数值已隐藏）", masked) if include_unqualified else masked


def restricted_chat_scope(request):
    role = str(getattr(request.state, "role", "") or "").strip().lower()
    return request_scope(request, permission=f"general-analysis:price-hidden:{role}")


def financial_chart_scope(request):
    role = str(getattr(request.state, "role", "") or "").strip().lower()
    return request_scope(request, permission=f"financial-chart:price-visible:{role}")


def insight_tier_scope(request, can_view_prices: bool, surface: str = "insight"):
    """Cache scope of the price-tiered insight / cross-sheet routes (B149/B150/B648).

    Single source for the writers (insight.py, cross_sheet.py) and the feedback route,
    so a downvote finds the entry in the caller's own tier and never in the other one.
    """
    role = str(getattr(request.state, "role", "") or "").strip().lower()
    tier = "price-visible" if can_view_prices else "price-hidden"
    return request_scope(request, permission=f"{surface}:{tier}:{role}")


TIERED_SURFACES = ("insight", "cross-sheet")


async def can_view_insight_prices(request) -> bool:
    spec = "UPLOAD" if getattr(request.state, "upload_price_scope", False) is True else "SALES_OR_FINANCE"
    return await can_view_insight_prices_for_spec(request, spec)


async def can_view_upload_prices(request) -> bool:
    """Ask Java for the factory user's configured general price permission."""
    return await can_view_insight_prices_for_spec(request, "UPLOAD")


async def can_view_insight_prices_for_spec(request, spec: str) -> bool:
    """Check a whitelisted policy via Java without caching grants (unknown counts as denied)."""
    return await insight_price_grant_for_spec(request, spec) is True


async def insight_price_grant_for_spec(request, spec: str):
    """True = allowed, False = Java answered no (or the caller has no identity), None = unknown.

    None covers a missing Java address/secret, timeouts, 5xx, a malformed body and
    a PURCHASE answer that does not confirm the spec. A caller that records the
    result (B335 answer history) must not store None as "denied".
    """
    if spec not in {"SALES_OR_FINANCE", "PURCHASE", "AR_AP", "UPLOAD"}:
        return False
    state = request.state
    if getattr(state, "auth_method", None) not in {"internal", "jwt"}:
        return False
    factory = getattr(state, "factory_id", None)
    role = getattr(state, "role", None)
    user_id = parse_trusted_user_id(getattr(state, "user_id", None))
    base = java_base_url()
    secret = os.getenv("INTERNAL_API_SECRET")
    if not (factory and role and user_id):
        return False
    if not (base and secret):
        return None

    targets = [base]
    if base == "http://127.0.0.1:10010" and not (os.getenv("JAVA_API_BASE_URL") or os.getenv("BACKEND_BASE_URL")):
        targets.append("http://127.0.0.1:10020")
    try:
        async with httpx.AsyncClient(timeout=4, follow_redirects=False) as client:
            for index, target in enumerate(targets):
                try:
                    response = await client.get(
                        f"{target}/api/internal/permissions/insight-price-view",
                        params={"factoryId": factory, "userId": user_id, "role": role, **({"spec": spec} if spec != "SALES_OR_FINANCE" else {})},
                        headers={"X-Internal-Key": secret},
                    )
                except httpx.ConnectError:
                    if index + 1 < len(targets):
                        continue
                    raise
                response.raise_for_status()
                if spec != "SALES_OR_FINANCE" and response.headers.get("X-Insight-Price-Spec") != spec:
                    return None
                body = response.json()
                allowed = body["data"]["allowed"]
                if body["success"] is not True or not isinstance(allowed, bool):
                    return None
                if spec == "AR_AP" and allowed:
                    state.ar_ledger = body["data"].get("arLedger")
                return allowed
    except (httpx.HTTPError, KeyError, ValueError, TypeError) as exc:
        logger.warning("Insight price check unavailable (%s); using restricted data", type(exc).__name__)
    return None
