"""Generate and freeze the Chinese F006 student corpus outside Git."""
import argparse
import base64
import hashlib
import json
import random
import re
import time
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from student_cases import DECISION_SCENES, DecisionCases, ROOT, digest
from student_fingerprint import audit_split, fourgrams, protected_sets, split_for
from student_freeze import AUTHOR, JUDGES, Ollama, atomic_jsonl, json_file
from student_gold_audit import gold_issues
from student_luna import LUNA, Luna, LunaStop
from student_plan import NEGATIVE, POSITIVE, evidence_plan, fixture, table, verify_negative
from student_scenarios import MARKERS, PUNCTUATION
from distill_common import read_jsonl, sha256_file
from distill_leak_check import ProtectedIndex, fingerprint


STYLES = ("口语", "错别字", "省略主语", "长句")
HOLDOUT_PER_KIND = 50
ZH = re.compile(r"[\u3400-\u9fff]")
WRITER = (
    "把每个工作场景改写成一条自然的简体中文工厂聊天请求。不同场景灵活改变语序和用词。"
    "参照脱敏说法结构和指定文风，业务目标、时间、对象、限定不变。保留明确的合成字段值。"
    "省略条件应自然省略。不要提答案、权限判据、表格技术、选项编号或模型。"
    "数字只出现在日期、字段值或真实数量条件里；避免‘看一下’等夹带数字的口头语。"
    "不要使用一下、一些、一起、一共、一遍、第一或百分比。可以用合计、首位、占比等自然用语。"
    "表内分类名称完整保留，不要额外添加未指定的时间、排行、筛选或汇总。"
    "每条只表达自己场景指定的一个请求。角色和页面是暗示，不要照抄成自我介绍。"
    "结构里的 opaque_slot 和 redacted_entity 是抽象占位，不要输出任何脱敏词或占位符。"
    "结构只参考语序和语气，不照抄结构英文或额外引入操作。输出 JSON 对象 items，逐条含 id 和 utterance。"
)
JUDGE_COMMON = (
    "独立盲解下列中文用户请求。只根据可见选项、上文和可见表头判定。"
    "输出 JSON 对象 items，逐条含 id、lang（中文为 zh，其余为 other）、clean（布尔值）、"
    "styles（实际观察到的中文文风数组）和 outcome。"
    "styles 只用 口语、错别字、省略主语、长句。clean 仅日常用户表达为真，带技术规则、内部标签、"
    "显式声明自己未提供必填信息或为了题型人工排除操作为假。业务数据列有空值属于自然筛选条件。"
    "若承接上轮，在 id 同一层填 reference，值须逐字摘自本轮话语。"
)
JUDGE_DECISION = (
    JUDGE_COMMON +
    "决策 outcome: {action: select|continue|clarify|refuse, option: 可见随机选项ID或null, "
    "page: 续页时填写, missing: 反问时填写上下文待补字段, reason: 拒答时为forbidden|unsupported}。"
    "仅填写所选动作所需字段，省略其他字段。missing 必须是字符串，reference 只放在 id 同一层。"
    "state.authorized_scope 是实际查看范围，越界优先归 forbidden。"
    "state.required_fields 是上文真实必填字段，用户未给出时应反问。"
    "延续同一任务翻页时 action=continue，option 必填且逐字复制 state.previous 的随机 ID，"
    "page 填 state.page+1；不要重新选择最像的选项，也不要省略 option。"
    "翻页必须填写 reference，摘出能表示承接或翻页的最短原文。"
)
JUDGE_UPLOAD = (
    JUDGE_COMMON +
    "上传 outcome: action 为 execute|clarify|refuse，execute 时附完整 plan（Plan v1 JSON），"
    "仅空值过滤另填 null_quote（空值原文）。占比用 grouped 和 share:{of:<measure.id>,denominator:'same_filters'}；"
    "按产量找唯一首位用 ranking、按车间分组和 order:{by:<measure.id>,dir:'desc',limit:1}；两者 measure.per 都是 row。"
    "反问 reason 为 aggregation|column，"
    "拒答 reason 为 missing_column|forbidden|unsupported。没有指明统计口径的度量请求应反问 aggregation。"
    "用相同词指代两个可能度量且没有区分时，反问 column。"
    "Plan v1 字段 v=1, kind=scalar|grouped|ranking, measures=[{id,col,agg,per}]，per 为 row 或 day，"
    "agg 为 sum/mean/min/max/count，time={col,ent}, filters=[{col,op,quote,ent}], group_by=[{col 或 grain}], "
    "share={of,denominator:'same_filters'}, order={by,dir,limit,ent}。ID 数组 ent 只能引用输入中的 id。"
    "所有 col 填 columns.name 的确切中文列名，不能填实体 ID。measure.id 是自定义短名称（如 m1）。"
    "选中的列若有 column 实体，把对应 id 放入该节点 ent；例如实体 E1 的 kind=column、quote=产量，"
    "汇总它的 measure 必须含 {id:'m1',col:'产量',agg:'sum',ent:['E1']}，省略 ent 会被校验拒绝。"
    "每个实体必须恰好绑定一次。重复的 column 实体全部绑到对应节点；如 E2、E3 都是产量，则 measure.ent=['E2','E3']。"
    "以车间名称精确筛选时，同时在 filter.ent 绑定命中的车间 value 及车间 column 两个实体。"
    "partial 是列名内部的同字误命中时，在 rejected 中声明 {quote:该实体的完整 quote,why:'not_candidate',ent:[该 partial ID]}。"
    "例如复核标签为空，若 partial E1 的 quote 为复核且 E2 的 quote 为复核标签，"
    "则把 E1 写入 rejected、E2 写入空值过滤 ent。"
    "order.ent 只允许显式名次数字绑定，不能绑车间或产量的 column ID。"
    "日期限制的 time.ent 放 date 实体 ID。"
    "没有显式日期限制时省略 time；不要输出空对象。按天先汇总后只求最大、最小或均值时，"
    "使用 kind=scalar、measure.per=day 及对应 agg，省略 group_by 和 order。"
    "精确筛选用 op=eq、ent=[值实体ID]，空值筛选用 op=is_null 并提供 quote 及同样的 null_quote。"
    "日均和日极值先按日加总，续问继承仍有效的上文口径。同比环比输出逐月合计计划。"
    "续问需要在顶层填 reference，为句中可回指上轮的短片段。"
)
JUDGE = JUDGE_DECISION + JUDGE_UPLOAD


def model_batch(model, name, prompt, rows, temperature):
    cmd = (
        'if [ -e "$HOME/cretas-build/.build.lock" ]; then exit 75; fi; '
        'if pgrep -f "[R]unner.Worker" >/dev/null; then exit 75; fi; '
        r"free=$(memory_pressure -Q | sed -n 's/.*percentage: \([0-9]*\)%.*/\1/p'); "
        'if [ -z "$free" ] || [ "$free" -lt 60 ]; then exit 75; fi; '
        "curl -fsS http://127.0.0.1:11434/api/ps | /usr/bin/python3 -c "
        "'import json,sys; models=json.load(sys.stdin)[\"models\"]; "
        "sys.exit(0 if len(models)==1 and models[0][\"name\"]==\"qwen3:8b\" else 1)' || exit 75; "
        "nice -n 19 curl -fsS --max-time 250 http://127.0.0.1:11434/api/chat "
        "-H 'Content-Type: application/json' --data-binary @-"
    )
    if name not in model.provenance:
        raise ValueError("Unverified Ollama model")
    packet = {
        "model": name, "stream": False, "think": False, "format": batch_schema(prompt == JUDGE),
        "keep_alive": "0s",
        "options": {"temperature": temperature, "num_ctx": 8192, "num_predict": 3400},
        "messages": [{"role": "system", "content": prompt},
                     {"role": "user", "content": json.dumps(rows, ensure_ascii=False)}],
    }
    started = time.monotonic()
    reply = json.loads(model.run(cmd, json.dumps(packet), timeout=275))
    usage = {"input_tokens": reply.get("prompt_eval_count"), "output_tokens": reply.get("eval_count")}
    usage["wall_seconds"] = round(time.monotonic() - started, 3)
    try:
        items = json.loads(reply["message"]["content"])["items"]
    except (KeyError, TypeError, ValueError):
        return {}, usage
    if not isinstance(items, list) or not all(isinstance(item, dict) and "id" in item for item in items):
        return {}, usage
    indexed = {row["id"]: row for row in items}
    if len(indexed) != len(items) or set(indexed) - {row["id"] for row in rows}:
        raise ValueError("Model returned duplicate or unknown IDs")
    return indexed, usage


def batch_schema(blind):
    properties = {"id": {"type": "string"}}
    required = ["id"]
    definitions = {}
    if blind:
        from smartbi.services.upload_ask.plan import Plan

        plan = Plan.model_json_schema()
        definitions = plan.pop("$defs")
        outcomes = {"action": {"type": "string"}, "option": {"type": ["string", "null"]},
                    "page": {"type": "integer"}, "missing": {"type": "string"},
                    "reason": {"type": "string"}, "plan": plan, "null_quote": {"type": "string"}}
        properties.update(lang={"type": "string", "enum": ["zh", "other"]}, clean={"type": "boolean"},
                          styles={"type": "array", "items": {"type": "string", "enum": list(STYLES)}},
                          reference={"type": "string"},
                          outcome={"type": "object", "properties": outcomes, "required": ["action"],
                                   "additionalProperties": False})
        required.extend(("lang", "clean", "styles", "outcome"))
    else:
        properties["utterance"] = {"type": "string"}
        required.append("utterance")
    row = {"type": "object", "properties": properties, "required": required, "additionalProperties": False}
    return {"type": "object", "properties": {"items": {"type": "array", "items": row}}, "required": ["items"],
            "$defs": definitions}


def remote_recall(rows):
    # Feed the two repository scripts from stdin. No source or input is written on production.
    folder = Path(__file__).parent
    encoded = [base64.b64encode((folder / name).read_bytes()).decode()
               for name in ("student_scenarios.py", "student_recall.py")]
    source = (
        "import asyncio,base64,json,sys,types\n"
        "m=types.ModuleType('student_scenarios')\n"
        "sys.modules[m.__name__]=m\n"
        f"exec(base64.b64decode({encoded[0]!r}),m.__dict__)\n"
        f"env={{'__name__':'student_recall'}}\nexec(base64.b64decode({encoded[1]!r}),env)\n"
        f"print(json.dumps(asyncio.run(env['recall'](json.loads({json.dumps(rows)!r})))))\n"
    )
    ssh = Ollama("aliyun-new")
    result = json.loads(ssh.run(
        "cd /www/wwwroot/cretas/code/backend/python && ./venv-current/bin/python -B -", source, timeout=320,
    ))
    path = ROOT / "backend/python/ai/matcher/candidates.py"
    # Git's Windows checkout may use CRLF while the verified deployed module uses LF.
    if result["retriever_sha256"] != hashlib.sha256(path.read_bytes().replace(b"\r\n", b"\n")).hexdigest():
        raise ValueError("Deployed candidate retriever differs from the checked-out main source")
    return result


def option_case(source, rng, kind, recalled):
    eligible = set(source.read)
    target = kind["intent"]
    available = [c for c in recalled if c in eligible]
    action = kind["action"]
    if target not in available:
        raise ValueError("Current recall missed the intended capability")
    if action == "refuse":
        available = [c for c in available if c != target]
    rng.shuffle(available)
    ids = {code: f"o{n:04x}" for code, n in zip(available, rng.sample(range(65536), len(available)))}
    options = [{"id": ids[c], "name": source.table[c]["name"], "description": source.table[c]["description"]}
               for c in available]
    state = kind["state"].copy()
    outcome = {"action": action, "option": ids.get(target) if action in {"select", "continue"} else None}
    if action == "continue":
        outcome["page"] = state["page"] + 1
        state["previous"] = ids[target]
    elif action == "clarify":
        outcome["missing"] = state["required_fields"][0]
        state["previous"] = ids[target]
    elif action == "refuse":
        outcome["reason"] = "forbidden"
    return {"options": options, "state": state}, outcome, {option: intent for intent, option in ids.items()}


def decision_scene(source, rng, family, *, selected=None):
    from student_cases import PAGINATED, REQUIRED_SLOT

    permitted = set(source.read) & DECISION_SCENES.keys()
    if family == "clarify":
        permitted &= REQUIRED_SLOT.keys()
    if family == "continue":
        permitted &= PAGINATED
    if selected and selected not in permitted:
        raise ValueError("Synthetic decision binding is absent from the current catalog")
    intent = selected or rng.choice(sorted(permitted))
    role, view, workflow = DECISION_SCENES[intent]
    state = {}
    goal = workflow
    if family == "continue":
        state = {"page": rng.randrange(1, 7), "previous_task": source.table[intent]["name"]}
        goal = "沿用当前任务看下一页结果"
    elif family == "clarify":
        state = {"required_fields": [REQUIRED_SLOT[intent]], "confirmed": {}}
    elif family == "refuse":
        state = {"authorized_scope": "仅可查看本车间"}
        goal = f"查询其他车间的此类记录：{workflow}"
    scene = {
        "role": role, "view": view, "workflow": goal,
    }
    if family == "select" and intent in {"CUSTOMER_BY_TYPE", "CUSTOMER_PURCHASE_HISTORY"}:
        prefix = "CT" if intent == "CUSTOMER_BY_TYPE" else "CUS"
        scene["explicit_filter"] = f"{prefix}-{rng.randrange(12, 99)}"
    elif family == "select" and intent == "QUALITY_CHECK_SUMMARY":
        scene["workflow"] = "汇总这个指定批次的质检结果"
        scene["explicit_filter"] = f"B-{rng.randrange(200, 999)}"
    return {"intent": intent, "action": family, "state": state}, scene


def upload_scene(goal):
    if goal["action"] == "execute":
        family = goal["family"]
        meaning = {
            "sum": "求整张表的产量总和",
            "daily_mean": "按天先加总，再求每天总量的平均值，只问一个数字",
            "daily_min": "按天先加总，再求最小日总量是多少，不问日期",
            "daily_max": "按天先加总，再求最大日总量是多少，不问日期",
            "share": "要各车间产量分别占整表总产量的百分比",
            "ranking": "按车间汇总产量后看排首位的车间，不问各名次",
            "yoy": "比较本期与去年同期产量的同比变化，只用相对称谓，不写年月数字",
            "mom": "比较本期与上期产量的环比变化，只用相对称谓，不写年月数字",
            "null": "只对复核标签没有填写的记录求产量总和",
            "date_range": "使用两端完整年月日作日期区间，求区间内的产量总和",
            "weekend": "只选周末记录，求这一批的产量总和，不按日期分组",
            "multi_filter": "对同时满足给定车间和给定产品的记录求产量总和",
            "followup": "承接上轮的产量合计，用户只更换车间，不重复上轮车间",
        }[family]
        return {"workflow": meaning, **{key: goal[key] for key in ("dates", "filters") if goal.get(key)}}
    intent = {
        "aggregation": "想看这份表的产量情况，自然省略任何统计口径，不提没有决定",
        "column": "索取产量合计，只写‘产量’，用户自然省略口径，不能写‘计划’、‘实绩’或‘实际’",
        "missing_column": "查看上传记录中的退货单价",
        "forbidden": "需要查看供应商结算价",
        "unsupported": "想让系统预测下周每天会生产多少",
    }[goal["reason"]]
    return {"workflow": intent}


def plan_signature(plan):
    value = plan.model_dump(exclude_defaults=True, mode="json")
    measures = {m["id"]: str(i) for i, m in enumerate(value["measures"])}
    for measure in value["measures"]:
        measure["id"] = measures[measure["id"]]
    for key, field in (("order", "by"), ("share", "of")):
        if key in value:
            value[key][field] = measures[value[key][field]]
    def clean(obj):
        if isinstance(obj, dict):
            return {k: clean(v) for k, v in obj.items() if k not in {"p", "complete", "ask"}}
        if isinstance(obj, list):
            return [clean(v) for v in obj]
        return obj
    return clean(value)


def visible_upload(data, text):
    from smartbi.services.upload_ask.entity_scan import scan

    _, card = table(data["source"])
    entities = scan(text, card, locale="zh-CN")
    return {
        "columns": [{"name": c.name, "role": c.role, "unit": c.unit,
                     "values": list(c.values), "date_range": c.date_range} for c in card.columns],
        "state": data["state"],
        "entities": [{"id": e.id, "kind": e.kind, "quote": e.quote, "options": list(map(list, e.candidates))}
                     for e in entities],
    }


def score_upload(data, text, votes):
    from smartbi.services.upload_ask.entity_scan import scan
    from smartbi.services.upload_ask.plan import Plan
    from student_plan import execute_plan

    goal = data["goal"]
    action = goal["action"]
    if any(v.get("action") != action for v in votes):
        return None
    if action != "execute":
        if all(v.get("reason") == goal["reason"] for v in votes) and verify_negative(
            data["source"], goal, data["state"],
        ):
            return {"action": action, "reason": goal["reason"]}
        return None
    frame, card = table(data["source"])
    entities = scan(text, card, locale="zh-CN")
    quote = votes[0].get("null_quote")
    gold, number = evidence_plan(data["source"], goal, text, quote)
    for vote in votes:
        blinded = Plan.model_validate(vote["plan"])
        if not matches_plan(blinded, gold, entities) or execute_plan(frame, card, blinded, entities, text, goal) != number:
            return None
    return {"action": action, "plan": {"v": 1, **gold.model_dump(mode="json", exclude_defaults=True)},
            "result": number}


def matches_plan(predicted, gold, entities):
    # Date, value and numeric entity references are semantic. Column mentions
    # with no selector, confidence and null quote offsets are grounding metadata.
    a, b = plan_signature(predicted), plan_signature(gold)
    basic_columns = {e.id for e in entities if e.kind == "column"}
    for item in (a, b):
        item.pop("rejected", None)
        for measure in item["measures"]:
            measure.pop("ent", None)
        nodes = [*item.get("group_by", []), *item.get("filters", []), item.get("time") or {},
                 item.get("share") or {}, item.get("order") or {}]
        for node in nodes:
            if "ent" in node:
                ent = sorted(set(node.pop("ent")) - basic_columns)
                if ent:
                    node["ent"] = ent
        for f in item.get("filters", []):
            f.pop("quote", None)
        item.get("filters", []).sort(key=lambda f: f["col"])
    return a == b


def coverage(rows):
    return dict(Counter(row["family"] for row in rows)), dict(Counter(
        style for row in rows for style in row["styles"]
    ))


def choose_family(rng, kind, target, counts):
    caps = {"clarify": (target * 15 + 99) // 100, "refuse": (target + 9) // 10}
    positive = POSITIVE if kind == "upload" else ("select", "continue")
    deficits = {k: n - counts[k] for k, n in caps.items() if counts[k] < n}
    deficits.update({k: 1 for k in positive if not counts[k]})
    remaining = target - sum(counts.values())
    if deficits and (sum(deficits.values()) >= remaining or rng.random() < 0.65):
        return rng.choices(list(deficits), weights=list(deficits.values()))[0]
    return rng.choice(positive)


def ready(rows, size):
    train = [row for row in rows if row["split"] == "train"]
    cats = Counter(row["kind"] for row in train)
    test = Counter(row["kind"] for row in rows if row["split"] == "test")
    family, styles = coverage(rows)
    actions = Counter(row["target"]["action"] for row in rows)
    reasons = Counter(row["target"].get("reason") for row in rows)
    enough_train = (sum(cats.values()) == size and set(cats) == {"decision", "upload"} if size == 500
                    else cats == {"decision": size // 2, "upload": size // 2})
    return (enough_train
            and test == {"decision": HOLDOUT_PER_KIND, "upload": HOLDOUT_PER_KIND}
            and actions["clarify"] * 100 >= len(rows) * 15 and actions["refuse"] * 10 >= len(rows)
            and all(family[f] for f in POSITIVE)
            and all(reasons[r] for r in NEGATIVE["refuse"])
            and set(styles) == set(STYLES)
            and {row["split"] for row in rows} == {"test", "train"})


def review(rows, verdicts, *, seed="TS-DATA-GEN-R2-review-v1"):
    if len(rows) < 100:
        raise ValueError("Need at least 100 candidates for the first manual review")
    pool = sorted(rows, key=lambda x: x["id"])
    sample = random.Random(seed).sample(pool, 100)
    expected = {row["id"]: digest(row) for row in sample}
    if verdicts is None:
        return [dict(row, audit_digest=expected[row["id"]]) for row in sample]
    unique = {row["id"]: row for row in verdicts}
    if len(verdicts) != 100 or set(expected) != set(unique) or any(
        type(row.get("correct")) is not bool or not row.get("note")
        or row.get("audit_digest") != expected[row["id"]] for row in verdicts
    ):
        raise ValueError("Manual decisions must cover the frozen random audit sample")
    errors = sum(not item["correct"] for item in unique.values())
    if errors > 2:
        raise ValueError(f"Manual label audit failed: {errors}/100")
    return errors


def generate(args, protected, provenance):
    cards = read_jsonl(args.cards)
    if not cards or len({split_for(c["id"]) for c in cards}) != 2:
        raise ValueError("Need scenario cards in both frozen partitions")
    path = args.out / "accepted.jsonl"
    ledger = args.out / "cost.jsonl"
    rows = read_jsonl(path)
    config_path = args.out / "run-config.json"
    config = {"cards": sha256_file(args.cards), "protected": provenance, "teacher": args.teacher,
              "code": {p.name: sha256_file(p) for p in Path(__file__).parent.glob("student_*.py")}}
    if config_path.exists() and config != json.loads(config_path.read_text(encoding="utf-8")):
        raise ValueError("Checkpoint sources changed")
    json_file(config_path, config)
    if args.size == 10000:
        pilot = args.out / "stage-1000.json"
        if not pilot.is_file():
            raise ValueError("Expansion requires the accepted 1,000-row audit")
        manifest = json.loads(pilot.read_text(encoding="utf-8"))
        if manifest["accepted_rows_digest"] != digest(rows[:1000 + 2 * HOLDOUT_PER_KIND]):
            raise ValueError("The audited pilot rows changed")
    known = {fingerprint(r["utterance"]) for r in rows}
    source = DecisionCases()
    luna = args.teacher == "luna"
    model = Luna(ledger) if luna else Ollama(args.ssh_host)
    report = Counter()
    started = time.monotonic()
    if not luna:
        for name in set(JUDGES) | {AUTHOR}:
            model.verify(name)
    author, judges = (LUNA, (LUNA, LUNA)) if luna else (AUTHOR, JUDGES)
    models_path = args.out / "models.json"
    if models_path.exists() and model.provenance != json.loads(models_path.read_text(encoding="utf-8")):
        raise ValueError("Checkpoint model provenance changed")
    json_file(models_path, model.provenance)
    catalog_path = args.out / "recall-catalog.json"
    attempts_path = args.out / "blind-audit.jsonl"
    assignment_path = args.out / "card-assignments.jsonl"
    assignments = read_jsonl(assignment_path)
    card_uses = Counter(item["scenario_id"] for item in assignments)
    assigned_ids = {item["id"] for item in assignments}
    catalog = json.loads(catalog_path.read_text(encoding="utf-8")) if catalog_path.is_file() else None
    targets = {(kind, split): (args.size // 2 if split == "train" else HOLDOUT_PER_KIND)
               for kind in ("decision", "upload") for split in ("train", "test")}
    pool = {split: [card for card in cards if split_for(card["id"]) == split] for split in ("train", "test")}
    row_ids = assigned_ids | {row["id"] for row in rows}
    grams = Counter(gram for row in rows for gram in fourgrams(row["utterance"]))
    gram_limit = (args.size + 2 * HOLDOUT_PER_KIND) // 20
    vocabulary = set(MARKERS) | set(PUNCTUATION.values()) | {
        "redacted_entity", "date", "identifier", "numeric_value", "opaque_slot",
    }
    if luna and any(not isinstance(card["structure"], list) or not card["structure"]
                    or not set(card["structure"]) <= vocabulary for card in cards):
        raise ValueError("Luna requires fixed-vocabulary scenario projections")
    for index in range(args.attempts):
        if (len(rows) >= args.size + 2 * HOLDOUT_PER_KIND or time.monotonic() - started >= args.budget_seconds
                or (args.out / "stop-after-batch").exists()):
            break
        counts = Counter((row["kind"], row["split"]) for row in rows)
        families = {(kind, split): Counter(
            row["family"] for row in rows if row["kind"] == kind and row["split"] == split
        ) for kind, split in targets}
        pack = []
        for slot in range(8 if luna else 4):
            ident = f"{args.size}-{args.offset + index:06d}-{slot}"
            rng = random.Random(ident)
            if ident in row_ids:
                continue
            unused = {split: [card for card in part if not luna or card_uses[card["id"]] < 8]
                      for split, part in pool.items()}
            slots = [key for key in targets if counts[key] < targets[key] and unused[key[1]]]
            if getattr(args, "holdout_first", False):
                slots = [key for key in slots if key[1] == "test"] or slots
            if not slots:
                break
            kind, split = rng.choice(slots)
            family = choose_family(rng, kind, targets[kind, split], families[kind, split])
            eligible = [c for c in unused[split] if c.get("source") != "synthetic"
                        or (c["kind"], c["family"]) == (kind, family)]
            if not eligible:
                eligible = [c for c in unused[split] if c.get("kind") == kind]
            if not eligible:
                continue
            scenario = rng.choice(eligible)
            family = scenario.get("family", family)
            card_uses[scenario["id"]] += 1
            counts[kind, split] += 1
            families[kind, split][family] += 1
            if kind == "upload":
                data, goal, state = fixture(rng, family, reason=scenario.get("reason"))
                control = {"source": data, "goal": goal, "state": state}
                scene = upload_scene(goal)
            else:
                control, scene = decision_scene(source, rng, family, selected=scenario.get("intent"))
            if scenario.get("source") == "synthetic":
                scene["occasion"] = scenario["occasion"]
            pack.append({"id": ident, "kind": kind, "family": family, "scenario_id": scenario["id"],
                         "split": split, "style": rng.choice(STYLES), "control": control,
                         "writer": {"id": ident, "purpose": scene, "structure": scenario["structure"]}})
        if not pack:
            if luna and not any(counts[key] < targets[key] and any(
                card_uses[c["id"]] < 8 for c in pool[key[1]]
            ) for key in targets):
                report["scenario_capacity_exhausted"] += 1
                break
            continue
        if luna:
            with assignment_path.open("a", encoding="utf-8") as handle:
                for row in pack:
                    handle.write(json.dumps({k: row[k] for k in ("id", "scenario_id", "kind", "split")}) + "\n")
        try:
            texts = teacher_batch(model, ledger, author, "write", WRITER,
                                  [dict(row["writer"], style=row["style"]) for row in pack], 0.7)
        except LunaStop as exc:
            report[str(exc)] += 1
            break
        except RuntimeError as exc:
            if str(exc).startswith("SSH command exit 75:"):
                report["canada_ci_or_build_busy"] += 1
                break
            raise
        pending = []
        for row in pack:
            text = texts.get(row["id"], {}).get("utterance")
            if (not isinstance(text, str) or not 4 <= len(text) <= 300 or not ZH.search(text)
                    or any(marker in text for marker in ("{", "}", "```")) or protected.check(text)
                    or fingerprint(text) in known):
                report["protected_or_bad_text"] += 1
                continue
            pending.append(dict(row, utterance=text))
        decisions = [{"id": r["id"], "utterance": r["utterance"]}
                     for r in pending if r["kind"] == "decision"]
        recalled = remote_recall(decisions) if decisions else None
        if recalled:
            identity = {k: v for k, v in recalled.items() if k != "candidates"}
            if catalog is not None and identity != catalog:
                raise ValueError("F006 recall catalog changed during generation")
            catalog = identity
            json_file(catalog_path, catalog)
        blind = []
        for row in pending:
            try:
                if row["kind"] == "decision":
                    row["input"], row["target"], row["option_intents"] = option_case(
                        source, random.Random(row["id"]), row["control"], recalled["candidates"][row["id"]],
                    )
                else:
                    row["input"] = visible_upload(row["control"], row["utterance"])
            except ValueError:
                report["current_recall_miss"] += 1
                continue
            blind.append(row)
        if not blind:
            continue
        requests = [{k: r[k] for k in ("id", "kind", "input", "utterance")} for r in blind]
        judgements = []
        if luna:
            try:
                judgements = luna_judgements(model, requests)
            except LunaStop as exc:
                report[str(exc)] += 1
        else:
            for name in judges:
                try:
                    judgements.append(teacher_batch(model, ledger, name, "blind", JUDGE, requests, 0.0))
                except RuntimeError as exc:
                    if str(exc).startswith("SSH command exit 75:"):
                        report["canada_ci_or_build_busy"] += 1
                        break
                    raise
        if len(judgements) != 2:
            break
        for row in blind:
            candidate_grams = fourgrams(row["utterance"])
            if any(grams[gram] >= gram_limit for gram in candidate_grams):
                report["ngram_saturation"] += 1
                continue
            accepted_before = len(rows)
            outcome = accept_row(row, rows, known, judgements, report)
            with attempts_path.open("a", encoding="utf-8") as handle:
                handle.write(json.dumps({
                    "id": row["id"], "kind": row["kind"], "family": row["family"],
                    "utterance": row["utterance"], "input": row["input"],
                    "intent_or_goal": row.get("target", row["control"].get("goal")),
                    "judges": [votes.get(row["id"]) for votes in judgements], "disposition": outcome,
                }, ensure_ascii=False) + "\n")
            if len(rows) > accepted_before:
                grams.update(candidate_grams)
        row_ids.update(row["id"] for row in rows)
        atomic_jsonl(path, rows)
    json_file(args.out / "generation.json", {"counts": coverage(rows), "status": dict(report),
                                             "accepted": len(rows), "requested": args.size})
    return rows


def luna_judgements(model, requests):
    votes = [{}, {}]
    with ThreadPoolExecutor(max_workers=4) as executor:
        pending = []
        for kind, prompt in (("decision", JUDGE_DECISION), ("upload", JUDGE_UPLOAD)):
            first = [item for item in requests if item["kind"] == kind]
            if not first:
                continue
            second = [dict(item, input=dict(item["input"], options=item["input"]["options"][::-1]))
                      if kind == "decision" else item for item in reversed(first)]
            for i, batch in enumerate((first, second)):
                pending.append((i, executor.submit(model.batch, f"blind-{i + 1}-{kind}", prompt, batch)))
        for i, result in pending:
            votes[i].update(result.result())
    return votes


def accept_row(row, rows, known, judgements, report):
    texts = [votes.get(row["id"], {}) for votes in judgements]
    text = row["utterance"]
    if not all(v.get("clean") is True and v.get("lang") == "zh" and isinstance(v.get("outcome"), dict)
               and isinstance(v.get("styles"), list) and all(s in STYLES for s in v["styles"])
               for v in texts):
        report["blind_quality"] += 1
        return "blind_quality"
    if row["family"] in {"continue", "followup"} and not all(
        isinstance(v.get("reference"), str) and bool(v["reference"].strip()) and v["reference"] in text
        for v in texts
    ):
        report["blind_context_reference"] += 1
        return "blind_context_reference"
    votes = [v["outcome"] for v in texts]
    try:
        if row["kind"] == "upload":
            target = score_upload(row["control"], text, votes)
        else:
            normalized = [{"option": None, **v} for v in votes]
            target = row["target"] if all(v == row["target"] for v in normalized) else None
    except (ValueError, TypeError, KeyError, ArithmeticError):
        target = None
    if not target:
        report["blind_gold_mismatch"] += 1
        return "blind_gold_mismatch"
    key = fingerprint(text)
    structure_id = digest([row["control"], target])
    other = [r for r in rows if r["split"] != row["split"]]
    if (key in known or any(r["structure_id"] == structure_id for r in other)
            or ProtectedIndex([r["utterance"] for r in other]).check(text)):
        report["split_overlap"] += 1
        return "split_overlap"
    record = {k: row[k] for k in ("id", "kind", "family", "split", "scenario_id", "input", "utterance")}
    record.update(target=target, styles=sorted(set(STYLES).intersection(
        *(v.get("styles", []) or [] for v in texts)
    )), structure_id=structure_id, fingerprint=key)
    if row["kind"] == "upload":
        record["source"] = row["control"]["source"]
        if "periods" in row["control"]["goal"]:
            record["periods"] = row["control"]["goal"]["periods"]
    else:
        record["option_intents"] = row["option_intents"]
        if target["option"] is not None:
            record["intent_id"] = row["option_intents"][target["option"]]
    issues = gold_issues(record)
    if issues:
        report.update(issues)
        return "gold_audit:" + ",".join(issues)
    known.add(key)
    rows.append(record)
    report["accepted"] += 1
    return "accepted"


def log_usage(path, model, stage, usage):
    with path.open("a", encoding="utf-8") as ledger:
        ledger.write(json.dumps(dict(model=model, stage=stage, cost_usd=0, **usage)) + "\n")


def teacher_batch(model, ledger, name, stage, prompt, requests, temperature):
    if isinstance(model, Luna):
        return model.batch(stage, prompt, requests)
    votes, usage = model_batch(model, name, prompt, requests, temperature)
    log_usage(ledger, name, stage, usage)
    return votes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("out", "cards", "sealed", "bench", "s0b"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--size", type=int, choices=(500, 1000, 10000), default=1000)
    parser.add_argument("--attempts", type=int, default=1000)
    parser.add_argument("--offset", type=int, default=0)
    parser.add_argument("--budget-seconds", type=int, default=7200)
    parser.add_argument("--ssh-host", default="canada-mini", choices=("canada-mini",))
    parser.add_argument("--teacher", default="ollama", choices=("ollama", "luna"))
    parser.add_argument("--review", type=Path)
    parser.add_argument("--review-seed", default="TS-DATA-GEN-R2-review-v1")
    parser.add_argument("--holdout-first", action="store_true")
    parser.add_argument("--freeze-only", action="store_true")
    args = parser.parse_args()
    if args.size == 500 and not args.freeze_only:
        parser.error("The 500-row curve pilot must be selected from generated candidates")
    args.out = args.out.resolve()
    if args.out.is_relative_to(ROOT):
        parser.error("Keep F006 data and model outputs outside Git")
    args.out.mkdir(exist_ok=True, parents=True)
    protected, provenance = protected_sets(args.sealed, args.bench, args.s0b)
    rows = read_jsonl(args.out / "accepted.jsonl") if args.freeze_only else generate(args, protected, provenance)
    ngrams = audit_split(rows, protected)
    summary = {"size": len(rows), "protected": provenance, "ngrams": ngrams, "coverage": {}}
    summary["gold_issues"] = dict(Counter(issue for row in rows for issue in gold_issues(row)))
    for kind in ("decision", "upload"):
        part = [row for row in rows if row["kind"] == kind]
        families, styles = coverage(part)
        summary["coverage"][kind] = {"count": len(part), "families": families, "styles": styles,
                                     "actions": dict(Counter(row["target"]["action"] for row in part)),
                                     "split": dict(Counter(row["split"] for row in part))}
    json_file(args.out / "quality.json", summary)
    if not ready(rows, args.size) or ngrams["alerts"] or summary["gold_issues"]:
        return 2
    training = [r for r in rows if r["split"] == "train"]
    if args.size in {500, 1000}:
        if not args.review:
            atomic_jsonl(args.out / "manual-audit-sample.jsonl", review(training, None, seed=args.review_seed))
            return 2
        summary["manual_errors"] = review(training, read_jsonl(args.review), seed=args.review_seed)
    summary["accepted_rows_digest"] = digest(rows)
    # An expansion may never move cards or replace the original test items.
    frozen_test = args.out / "frozen-test.jsonl"
    test = [r for r in rows if r["split"] == "test"]
    if args.size in {500, 1000}:
        if frozen_test.exists() and read_jsonl(frozen_test) != test:
            raise ValueError("Frozen test already exists with different rows")
        atomic_jsonl(frozen_test, test)
    elif not frozen_test.is_file() or test != read_jsonl(frozen_test):
        raise ValueError("Original frozen test no longer matches")
    training_path = args.out / f"train-{args.size}.jsonl"
    atomic_jsonl(training_path, training)
    summary.update(training_sha256=sha256_file(training_path), frozen_sha256=sha256_file(frozen_test))
    json_file(args.out / f"stage-{args.size}.json", summary)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
