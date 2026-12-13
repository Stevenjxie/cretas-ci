"""Short-lived, unsigned student answers. Never publish to the teacher corpus.

Protected terms block samples across factories. A factory cannot contribute
if any of its protected products lacks a usable name or alias. Unregistered
short forms (e.g. 老卤鸭脖 for 老卤鸭脖王) are not detectable.
"""
import asyncio
from collections import Counter
from contextlib import contextmanager
import hmac
import logging
import os
import re
import unicodedata

from common import factory_secrecy as secrecy, llm_router
from common.process_secret_sql import ALL_PROTECTED_TERMS_SQL, FACTORY_DIRECTORY_SQL
from common.process_secret_terms import secret_terms, secret_terms_from_policy_rows
from common.sample_text_rules import _ORG_SUFFIX, _PERSON_ROLE, _SURNAMES
from smartbi import config, tenant_ctx
from smartbi.services import training_consent as consent
from smartbi.services.corpus_anonymize import desensitize_for_training
from smartbi.services.process_secret_names import cannot_be_shared, lists_from_rows
from smartbi.services.teacher_provenance import has_forbidden_trace

COUNTS = Counter()
_DIRECTORY = FACTORY_DIRECTORY_SQL + """
    UNION SELECT name FROM suppliers WHERE factory_id = $1 AND name IS NOT NULL
"""
_PROCESS = tuple(m.casefold() for m in (*consent.QA_INPUT_PROCESS_MARKERS, "成本明细", "单位成本"))
# Capture-only privacy checks. A partial pseudonym (e.g. a name left before
# 的客户A) is unsafe. Keep short unknown possessors at token boundaries,
# embedded surnames and nicknames, without rejecting every modifier ending in 的.
_COMPOUND = r"(?:欧阳|司徒|上官|诸葛|东方|皇甫|令狐|慕容|夏侯|尉迟|西门|司马|长孙|南宫)"
_PERSON = rf"(?!毛利率|高于上)(?:{_COMPOUND}|[{_SURNAMES}])[\u3400-\u9fff]{{1,2}}"
_NICKNAME = r"(?:[小老阿大][\u3400-\u9fffA-Za-z]|[\u3400-\u9fff][哥姐])"
_RESIDUAL_NAME = re.compile(
    rf"{_ORG_SUFFIX}|厂|店|合作社|供应商|供货商|供货方|{_PERSON_ROLE}"
    rf"|客户(?!$|[,。;!?、]|的|数|订单|复购)"
    rf"|经理|老板|师傅|先生|女士|[{_SURNAMES}]总|(?!汇|占)[\u3400-\u9fff]总(?!计|量|额|数)"
    rf"|(?<![\u3400-\u9fff]){_PERSON}"
    rf"|(?:{_PERSON}|{_NICKNAME})(?=说|那边|讲|反馈|要|问|的|处理|确认)"
)
_LATIN_SUBJECT = re.compile(r"(?<![A-Za-z])([A-Za-z]{2,})(?=说|那边|讲|反馈|要|问|处理|确认)")
_SHORT_POSSESSOR = re.compile(
    r"(?:^|[^\u3400-\u9fff]|联系|核对|跟进|来自|关于|通知|给|查看|查询|确认)"
    r"([\u3400-\u9fff]{2,3})(?=的)"
)
_COMMON_MODIFIERS = re.compile(
    r"[本上当下这][周月年季期]|[本上下]季度|[今昨明前]天|目前|当前|近期|对应|相关|"
    r"[偏较最更][高低多少快慢]|[已未待](?:完成|入库|发货|到货|付款|审核|处理)|"
    r"设备|库存|订单|物料|产品|批次|报表|数据|产量|销量|销售额|合格率|毛利率|客户|逾期|接下来|总量|总额"
)
_ABBREVIATIONS = frozenset("KPI SKU OEE BOM CCP HACCP ERP MES WMS SOP QA QC FIFO".split())
# Inspect the object even when there is no title or possessive suffix.
# Match mixed scripts together so a known acronym cannot hide a longer name.
# Twelve characters already exceed every allowed object. Bound lookahead work.
_OBJECT = re.compile(
    r"(联系|找|让|通知|交给|跟进|打给|问问|催|告诉|叫|抄送|发给|转给|抄给|汇报给|对接|给了|"
    r"同(?!时|比|期|步|一)|约(?!定|占)|和|与|由|是|给|跟)"
    r"(?=(?:了|一下|下)?[:、]*([A-Za-z\u3400-\u9fff]{2,12}))"
)
# Short connectives also introduce ordinary clauses. Retain known bare
# brands and embedded names (e.g. 给设备周杰) when relaxing those prefixes.
_NAME_OBJECT = re.compile(rf"{_PERSON}|{_NICKNAME}|[A-Za-z]{{2,}}|京东|阿里巴巴|宏发|华为|美团|好利来")
_COMMON_OBJECT = re.compile(
    r"(?:(?:最早|最晚)?(?:到期|逾期)的)?"
    r"(?:订单|库存|停机记录|计划值|实际值|饮料|物料|产量|销量|销售额|毛利率|合格率|"
    r"客户(?:数|订单|复购)?|设备|数据|报表|产品|批次|数量|金额|质量|成本|采购单)"
    r"(?:复核|合计|总计|汇总|明细|记录|状态)?"
)
_LATIN_NAME = re.compile(r"(?<![A-Za-z])[A-Z][A-Za-z]*(?:\s+[A-Z][A-Za-z]*)+(?![A-Za-z])")
_PLACEHOLDER = re.compile(r"(?:客户|供应商)[A-Z](?=$|[,。;!?])|金额<数值>")


def _has_residual_name(text):
    # Preserve word boundaries until after checking Latin names.
    normalized = unicodedata.normalize("NFKC", text)
    for match in _LATIN_NAME.finditer(normalized):
        if any(word not in _ABBREVIATIONS for word in match.group().split()):
            return True
    compact = _PLACEHOLDER.sub("", _compact(normalized))
    if _RESIDUAL_NAME.search(compact):
        return True
    if any(m[1] not in _ABBREVIATIONS for m in _LATIN_SUBJECT.finditer(compact)):
        return True
    for prefix, obj in _OBJECT.findall(compact):
        if obj in _ABBREVIATIONS or _COMMON_OBJECT.fullmatch(obj):
            continue
        if prefix not in {"和", "与", "由", "是", "给", "跟"}:
            return True
        common = _COMMON_OBJECT.match(obj)
        if _NAME_OBJECT.match(obj, common.end() if common else 0):
            return True
    if any(not _COMMON_MODIFIERS.fullmatch(m[1]) for m in _SHORT_POSSESSOR.finditer(compact)):
        return True
    return any(word not in _ABBREVIATIONS for word in re.findall(r"(?<![A-Za-z])[A-Za-z]+(?=\s*的)", normalized))


def _compact(text):
    return "".join(unicodedata.normalize("NFKC", text).split())


async def report_outcomes():
    """Cumulative per-worker heartbeat. Suppress disabled-only intervals."""
    logger = logging.getLogger(__name__)
    previous = Counter()
    while True:
        await asyncio.sleep(1800)
        totals = COUNTS.copy()
        if _enabled() or any(n > previous[key] for key, n in totals.items() if key != "disabled"):
            logger.info("[student-capture] pid=%d totals=%s", os.getpid(), dict(totals))
        previous = totals


_ACCOUNT = """
    SELECT u.username FROM users u JOIN factories f ON f.id = u.factory_id
    WHERE u.factory_id = $1 AND u.id = $2 AND u.is_active AND u.deleted_at IS NULL
      AND f.type = 'FACTORY' AND lower(u.role_code) = $3
"""
_INSERT = """
    INSERT INTO smart_bi_student_candidates
        (factory_id, turn_digest, input_digest, input_text, student_output, student_served_by, training_rule)
    VALUES ($1,$2,$3,$4,$5,$6,$7)
    ON CONFLICT (factory_id, turn_digest) DO NOTHING RETURNING sample_id
"""
_TOTAL = """
    INSERT INTO smart_bi_student_total VALUES ($1,1)
    ON CONFLICT (budget_day) DO UPDATE SET used = smart_bi_student_total.used + 1
    WHERE smart_bi_student_total.used < 25 RETURNING used
"""
_FACTORY = """
    INSERT INTO smart_bi_student_daily VALUES ($1,$2,1)
    ON CONFLICT (budget_day,factory_id) DO UPDATE SET used = smart_bi_student_daily.used + 1
    WHERE smart_bi_student_daily.used < 5 RETURNING used
"""


class _Skip(Exception):
    """Abort the whole transaction, including earlier reservations."""


def _enabled():
    return os.getenv("DISTILL_CAPTURE_ENABLED") == "1" and os.getenv("SMARTBI_DISTILL_CAPTURE", "1") != "0"


def _configured(name):
    return {v.strip() for v in os.getenv(name, "").split(",") if v.strip()}


@contextmanager
def bind_student_call():
    # Preserve any enclosing observer even on cancellation. Never retry generation.
    token = llm_router._served_holder.set(None)
    try:
        try:
            receipt = llm_router.begin_served_capture()
            receipt["student_watch"] = "1"
        except Exception:
            COUNTS["error"] += 1
            receipt = {}
        yield receipt
    finally:
        llm_router._served_holder.reset(token)


def local_student(receipt):
    account, _, model = receipt.get("served_by", "").partition("/")
    if account == llm_router._AURORA_ACCOUNT:
        # Aurora can serve a different 27B model ID from Canada's.
        return (account, model) == llm_router._aurora_pair()
    return (account in {"local_canada", "local_aurora"}
            and model == llm_router._LOCAL_27B_MODEL and "27b" in model.lower())


def _digest(factory, message):
    secret = os.environ["DISTILL_CAPTURE_HMAC_KEY"].encode()
    if len(secret) < 32:
        raise _Skip("configuration")
    key = hmac.digest(secret, factory.encode(), "sha256")
    return hmac.digest(key, message.encode(), "sha256")


def _sampled(digest):
    return int.from_bytes(digest, "big") % 100 < 5


def _marked(text):
    normalized = unicodedata.normalize("NFKC", text).upper()
    return any(marker in normalized for marker in ("QA-", "QATEST_", "PROBE", "ACCEPTANCE", "SYNTHETIC", "EVAL"))


def _secret_key(text):
    return "".join(
        ch for ch in unicodedata.normalize("NFKC", text).casefold()
        if not ch.isspace() and ch not in "\u200b\u200c\u200d\u2060\ufeff"
        and unicodedata.category(ch)[0] not in "PS"
    )


def _capture_keys(factory, products):
    keys = set()
    for row in products:
        # Keep the origins separate: a short code may also be a valid alias.
        names = secret_terms_from_policy_rows([{"name": row["name"], "aliases": row["aliases"]}])
        if row["factory_id"] == factory and not names:
            raise _Skip("unnamed_secret")
        for term in names | secret_terms([{"id": row["id"]}]):
            keys.add(_secret_key(term))
        for code in secret_terms([{"code": row["code"]}]):
            key = _secret_key(code)
            if len(key) >= 3:
                keys.add(key)
    keys.discard("")
    return keys


async def _sanitize(factory, user, role, query, answer):
    pool = await config.get_cretas_pool()
    async with pool.acquire() as conn, conn.transaction(isolation="repeatable_read", readonly=True):
        account = await conn.fetchval(_ACCOUNT, factory, user, role)
        # Positive enrollment of real accounts only. Probe and acceptance users stay out.
        if not account or _marked(account) or account not in _configured("DISTILL_CAPTURE_ACCOUNTS"):
            raise _Skip("account")
        settings = {r["item_code"]: r["enabled"] for r in await conn.fetch(secrecy.SETTINGS_SQL, factory)}
        if (any(secrecy.resolve(settings, c) for c in (
                secrecy.PROCESS_SECRET, secrecy.PLATFORM_RECIPE_BLOCK, secrecy.CUSTOMER_HELD,
                secrecy.AI_SECRECY_AUDIT))
                or not all(secrecy.resolve(settings, c) for c in (
                    secrecy.EGRESS_REDACTION, secrecy.TRAINING_FILTER))):
            raise _Skip("policy")
        products = await conn.fetch(ALL_PROTECTED_TERMS_SQL)
        if len(products) != await conn.fetchval("SELECT count(*) FROM process_secret_policies"):
            raise _Skip("incomplete")
        people = await conn.fetch(_DIRECTORY, factory)
        lists = lists_from_rows([dict(row) for row in products], [row["name"] for row in people])
    keys = _capture_keys(factory, products)
    texts = [_compact(t).casefold() for t in (query, answer)]
    if (not lists.directory or consent.qa_has_blocked_content(query, answer, directory=lists.directory)
            or cannot_be_shared(lists, query, answer)
            or any(key in text for text in map(_secret_key, (query, answer)) for key in keys)
            or any(word in t for t in texts for word in _PROCESS)):
        raise _Skip("protected")
    # Keep explicit labels at a word boundary, including at the start.
    # Otherwise the suffix matcher consumes "核实客户" before the colon.
    def separate_labels(text):
        return re.sub(r'((?:客户|供应商|供货商|供货方)(?:名称|名)?)(?=\s*[:：「“"『])', r' \1', text).strip()

    pair = desensitize_for_training(separate_labels(query), separate_labels(answer))
    if any(_has_residual_name(t) for t in pair):
        raise _Skip("residual_name")
    if (not all(t.strip() for t in pair) or sum(len(t.encode()) for t in pair) > 8192
            or any(re.search(r"[\d@]|https?://", t) or consent.mask_numbers(t) != t for t in pair)
            or has_forbidden_trace(pair)):
        raise _Skip("residual")
    return pair


async def _stage(http, request, receipt, answer, user, role, permission):
    factory = http.state.factory_id
    if (http.state.auth_method != "jwt" or not user or not role or role.startswith("platform")
            or getattr(http.state, "platform_view_marker", False)
            or factory != tenant_ctx.get_factory_id() or tenant_ctx.get_cross_tenant_reason()
            or factory not in _configured("DISTILL_CAPTURE_FACTORIES")
            or not consent.is_training_tenant(factory) or consent.is_synthetic_factory(factory)
            or _marked(factory) or http.query_params or http.headers.get("x-no-training-capture")
            or any(h.startswith(("x-eval", "x-probe", "x-synthetic", "x-qa-", "x-acceptance")) for h in http.headers)):
        raise _Skip("identity")
    # Reject ignored extra keys too (including body tenant overrides), history and tool context.
    body = await http.json()
    if (set(body) - {"query", "message", "turn_id", "allow_tenant_data_fallback", "session_id",
                     "upload_explicitly_selected", "data", "fields"}
            or request.upload_explicitly_selected or request.data or request.fields
            or bool(request.query) == bool(request.message)
            or request.session_id and _marked(request.session_id)):
        raise _Skip("source")
    query = request.effective_query
    if _marked(query) or _marked(answer) or has_forbidden_trace([query, answer]):
        raise _Skip("source")
    # chatAnalysis currently omits turn_id. Collapse repeated questions in the
    # same session rather than re-sampling them on transport retries.
    logical = str(request.turn_id) if request.turn_id else repr((request.session_id, query.strip()))
    turn = _digest(factory, f"chat:{user}:{logical}")
    COUNTS["reached_sampling"] += 1
    if not _sampled(turn):
        raise _Skip("sampling")
    pool = await config.get_pg_pool()
    async with pool.acquire() as conn, conn.transaction():
        if await conn.fetchval("SELECT current_setting('app.factory_id', true)") != factory:
            raise _Skip("scope")
        # Serialize withdrawal with insertion; the revocation trigger purges earlier rows.
        scope = await conn.fetchval(consent.SELECT_SCOPE_SQL + " FOR SHARE", factory)
        if scope != "shared_anon":
            raise _Skip("consent")
        clean, output = await _sanitize(factory, user, role, query, answer)
        if not await permission(http) or not _enabled():
            raise _Skip("permission")
        day = await conn.fetchval("SELECT (now() AT TIME ZONE 'Asia/Shanghai')::date")
        if not await conn.fetchval(_FACTORY, day, factory) or not await conn.fetchval(_TOTAL, day):
            raise _Skip("cap")
        digest = _digest(factory, "chat_qa:chat-general-text-v2:" + clean)
        if not await conn.fetchval(_INSERT, factory, turn, digest, clean, output,
                                   receipt["served_by"], consent.RULE_VERSION):
            raise _Skip("duplicate")


async def capture(http, request, receipt, answer, user, role, permission):
    try:
        if not _enabled():
            raise _Skip("disabled")
        if receipt.get("student_final") != "1" or not local_student(receipt):
            raise _Skip("receipt")
        await asyncio.wait_for(_stage(http, request, receipt, answer, user, role, permission), timeout=2)
        COUNTS["staged"] += 1
    except _Skip as exc:
        COUNTS[exc.args[0]] += 1
    except Exception:
        # Never stringify the exception: database and transport errors may include raw values.
        COUNTS["error"] += 1


async def prune_expired(pool):
    """Keep purging after the pilot stops. Platform RLS admits expired rows only."""
    async with pool.acquire() as conn, conn.transaction():
        await conn.execute("SELECT set_config('app.factory_id','__platform__',true), "
                           "set_config('app.smartbi_platform_scope','on',true)")
        await conn.execute("DELETE FROM smart_bi_student_candidates WHERE expires_at <= now()")
