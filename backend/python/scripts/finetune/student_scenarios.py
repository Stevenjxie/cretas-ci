"""Run on the production host via stdin. Only fixed-vocabulary projections leave it.

Snapshot contract (Steve, 2026-11-29): an export may finish if the initial F006
authorization is valid and all four secrecy switches are off in the source
query's snapshot. Withdrawal and secrecy changes govern subsequent exports.
The pre-output rechecks still abort when they detect a change that blocks
export. Each recheck narrows the window, and a change after its snapshot can
still occur before stdout without aborting the current export.
"""
import hashlib
import json
import re
import subprocess
import sys
from collections import Counter

from common.llm_egress_text import LOOSE_TOKEN, redact_texts
from common.llm_redactor import PlaceholderAllocator, redact_text


# Every emitted word is an enum below, never copied from the source string.
MARKERS = {
    "request": ("麻烦", "帮忙", "帮我", "请问", "给我", "能不能"),
    "inspect": ("查一下", "看一下", "看下", "查查", "看看", "想看", "查询", "查看"),
    "totals": ("一共", "合计", "总共", "汇总", "总量"),
    "average": ("平均", "日均"),
    "extreme": ("最高", "最低", "最多", "最少"),
    "share": ("占比", "比例", "份额"),
    "rank": ("排名", "排前", "排行"),
    "compare": ("同比", "环比", "相比", "对比", "比较"),
    "missing": ("空白", "缺失", "为空", "没填"),
    "weekend": ("周末", "星期六", "星期日"),
    "period": ("日期", "本月", "上月", "今天", "昨天", "去年", "本周", "上周", "最近"),
    "reference": ("上一轮", "刚才", "接着", "还有呢", "其他呢", "那个", "这批", "下一页"),
    "condition": ("按照", "只看", "仅看", "条件", "并且", "同时"),
    "question": ("怎么样", "情况", "多少", "哪些", "有没有", "怎么样了", "吗"),
    "operation": ("新增", "删除", "修改", "调拨"),
    "domain": ("原材料", "原料", "入库", "出库", "库存", "批次", "订单", "工单", "质检", "生产", "发货"),
    "entity_type": ("客户", "供应商", "车间", "产品", "账号", "单号", "单价"),
}
PUNCTUATION = {"？": "question_end", "?": "question_end", "。": "sentence_end",
               "，": "pause", ",": "pause", "、": "pause", "；": "pause"}
WORD_TYPES = {word: kind for kind, words in MARKERS.items() for word in words}
ANCHORS = re.compile("|".join(re.escape(word) for word in sorted(WORD_TYPES, key=len, reverse=True)))
DATES = re.compile(r"\d{4}[-./年]\d{1,2}(?:[-./月]\d{1,2}日?)?")
NUMBERS = re.compile(r"[+-]?\d+(?:\.\d+)?(?:[%％元块])?")
CODES = re.compile(r"[a-zA-Z][a-zA-Z0-9_.@/-]*")
CJK = re.compile(r"[\u3400-\u9fff]")
SECRECY_DISABLED_SQL = """NOT EXISTS (
    SELECT 1 FROM public.factory_secrecy_settings s WHERE s.factory_id = f.id
    AND s.item_code IN ('PROCESS_SECRET','EGRESS_REDACTION','TRAINING_FILTER','CUSTOMER_HELD')
    AND s.enabled IS TRUE
)"""


def project(text, factory_id):
    if not text or not 3 <= len(text) <= 300 or not CJK.search(text):
        return None
    scrubbed = redact_texts([text])
    if scrubbed.refused:
        raise RuntimeError("Scenario redaction refused")
    clean = redact_text(
        scrubbed.texts[0], allocator=PlaceholderAllocator(), factory_id=factory_id,
    ).text
    structure = []
    pos = 0
    while pos < len(clean):
        value = clean[pos]
        if value.isspace():
            pos += 1
            continue
        for pattern, kind in ((LOOSE_TOKEN, "redacted_entity"), (DATES, "date"),
                              (CODES, "identifier"), (NUMBERS, "numeric_value"), (ANCHORS, None)):
            match = pattern.match(clean, pos)
            if match:
                token = kind or WORD_TYPES[match.group()]
                pos = match.end()
                break
        else:
            token = PUNCTUATION.get(value, "opaque_slot")
            pos += 1
        if token != "opaque_slot" or not structure or structure[-1] != token:
            structure.append(token)
    if not any(token in MARKERS for token in structure):
        return None
    return structure


def query_rows(database, sql):
    command = ["sudo", "-n", "-u", "postgres", "psql", "-XAtq",
               "-v", "ON_ERROR_STOP=1", "-d", database]
    transaction = (
        "BEGIN ISOLATION LEVEL REPEATABLE READ; SET TRANSACTION READ ONLY; "
        "SET LOCAL statement_timeout = '12s'; SHOW transaction_read_only; "
        + sql + " ROLLBACK;"
    )
    result = subprocess.run(command, input=transaction, capture_output=True, text=True,
                            encoding="utf-8", timeout=30)
    if result.returncode:
        raise RuntimeError("Production read-only projection query failed")
    lines = result.stdout.splitlines()
    if not lines or lines[0] != "on":
        raise RuntimeError("Production session failed read-only verification")
    return [json.loads(row) for row in lines[1:]]


def current_consent():
    rows = query_rows("smartbi_prod_db", """
        SELECT json_build_array(consent_scope, authorized_at) FROM public.training_consent
        WHERE factory_id = 'F006' AND withdrawn_at IS NULL AND authorized_at IS NOT NULL
          AND nullif(btrim(contract_no), '') IS NOT NULL;
    """)
    if len(rows) != 1:
        raise RuntimeError("F006 has no effective training authorization")
    scope, authorized_at = rows[0]
    if scope not in ("private", "shared_anon") or not authorized_at:
        raise RuntimeError("F006 has no effective training authorization")
    return scope, authorized_at


def export():
    consent = current_consent()
    source = query_rows("cretas_prod_db", f"""
        SELECT json_build_array(t.input_kind,t.user_input_export)
        FROM public.ai_intent_flywheel_turns t
        JOIN public.factories f ON f.id = t.factory_id
        WHERE t.factory_id = 'F006' AND t.input_kind IN ('TEXT','FOLLOWUP')
          AND t.secrecy_mode = 'PLAIN'
          AND {SECRECY_DISABLED_SQL}
        ORDER BY t.id;
    """)
    cards = {}
    counts = Counter()
    for kind, text in source:
        structure = project(text, "F006")
        if structure is None:
            counts["rejected"] += 1
            continue
        identity = json.dumps([kind, structure], separators=(",", ":"))
        key = hashlib.sha256(identity.encode()).hexdigest()
        if key in cards:
            counts["duplicate"] += 1
            continue
        slots = {"redacted_entity", "date", "identifier", "numeric_value", "entity_type", "opaque_slot"}
        cards[key] = {"id": key, "turn_kind": kind, "structure": structure,
                      "slot_types": sorted(set(structure) & slots)}
    # Refresh both database snapshots after projection. Changes can still occur
    # between these checks and stdout.
    secrecy = query_rows("cretas_prod_db", f"""
        SELECT to_json({SECRECY_DISABLED_SQL}) FROM public.factories f WHERE f.id = 'F006';
    """)
    if len(secrecy) != 1 or secrecy[0] is not True:
        raise RuntimeError("F006 secrecy verification failed")
    if current_consent() != consent:
        raise RuntimeError("F006 training authorization changed")
    return {
        "scenario_cards": list(cards.values()),
        "audit": {"transaction_read_only": True, "scope": "F006",
                  "consent_scope": consent[0], "by_factory": {"F006": len(source)},
                  "read": len(source), "discarded": len(source) - len(cards), "emitted": len(cards),
                  "redaction_or_structure_rejected": counts["rejected"], "duplicate": counts["duplicate"]},
    }


def main():
    try:
        payload = json.dumps(export(), ensure_ascii=True)
    except Exception:
        # Query output and redactor exceptions can contain source text.
        print("Scenario export aborted.", file=sys.stderr)
        return 1
    print(payload)
    return 0


if __name__ == "__main__":
    sys.exit(main())
