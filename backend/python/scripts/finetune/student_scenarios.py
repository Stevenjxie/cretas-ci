"""Run on the production host via stdin. Only fixed-vocabulary projections leave it."""
import hashlib
import json
import re
import subprocess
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


def project(text, factory_id):
    if not text or not 3 <= len(text) <= 300 or not CJK.search(text):
        return None
    scrubbed = redact_texts([text])
    if scrubbed.refusal:
        return None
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
    mode, *rows = result.stdout.splitlines()
    if mode != "on":
        raise RuntimeError("Production session failed read-only verification")
    return [json.loads(row) for row in rows]


def export():
    # F006 permits private use. Other factories must positively authorize shared
    # anonymized use. Keep their cards out of this private F006 run in either case.
    consent = query_rows("smartbi_prod_db", """
        SELECT to_json(consent_scope) FROM public.training_consent
        WHERE factory_id = 'F006' AND withdrawn_at IS NULL AND authorized_at IS NOT NULL
          AND nullif(btrim(contract_no), '') IS NOT NULL;
    """)
    if consent not in (["private"], ["shared_anon"]):
        raise RuntimeError("F006 has no effective training authorization")
    source = query_rows("cretas_prod_db", """
        SELECT json_build_array(t.input_kind,t.user_input_export)
        FROM public.ai_intent_flywheel_turns t
        JOIN public.factories f ON f.id = t.factory_id
        WHERE t.factory_id = 'F006' AND t.input_kind IN ('TEXT','FOLLOWUP')
          AND t.secrecy_mode = 'PLAIN'
          AND NOT EXISTS (
            SELECT 1 FROM public.factory_secrecy_settings s WHERE s.factory_id = t.factory_id
            AND s.item_code IN ('PROCESS_SECRET','EGRESS_REDACTION','TRAINING_FILTER','CUSTOMER_HELD')
            AND s.enabled IS TRUE
          )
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
    return {
        "scenario_cards": list(cards.values()),
        "audit": {"transaction_read_only": True, "scope": "F006",
                  "consent_scope": consent[0], "by_factory": {"F006": len(source)},
                  "read": len(source), "discarded": len(source) - len(cards), "emitted": len(cards),
                  "redaction_or_structure_rejected": counts["rejected"], "duplicate": counts["duplicate"]},
    }


if __name__ == "__main__":
    print(json.dumps(export(), ensure_ascii=True))
