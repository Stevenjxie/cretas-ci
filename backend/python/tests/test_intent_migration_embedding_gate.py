"""CI 闸 (INTENT-EMBED-BACKFILL-1204): 新增的在用意图必须能进候选池。

候选召回只看向量: ai_intent_configs.embedding 非 NULL, 或 ai_intent_examples 里有带向量的例句。
启动自动回填 (ai/intent_embedding_backfill.py) 对「源文本 < MIN_TEXT_LEN」的意图不写向量,
所以这类意图必须在迁移里带 ai_intent_examples 例句 (启动回填会给例句补向量), 否则客户问句永远到不了它。

本闸静态扫 Flyway 迁移里每条 INSERT INTO ai_intent_configs, 沿用 r3 前的历史判据
(name + category + description + keywords + example_queries); 它与运行时文本规则不同。
历史文本不到 MIN_TEXT_LEN 且
同一迁移或更晚迁移没有该 intent_code 的 INSERT INTO ai_intent_examples → 失败, 报意图和迁移文件名。

⚠️ 解析覆盖范围 (诚实缺口):
  · 只解析 `INSERT INTO <table> (列...) VALUES (...), (...)` 形式 (迁移实际用的形式)。
    `INSERT ... SELECT` / 动态 SQL / DO $$ 块里的插入不解析, 按「未解析」计数并在断言里钉死数量。
  · 行内自带 embedding 值 (ARRAY[...]::vector) 的意图视为可达, 不要求文本长度。
  · 取值表达式只理解: 字符串字面量 (含 '' 转义)、`||` 拼接、`::jsonb` 等类型转换、NULL、true/false、数字;
    函数调用/子查询为「不透明」, 按空值处理 (description 不透明时文本会偏短, 宁可误报进白名单也不漏报)。
  · 后续迁移里 UPDATE ... SET description/example_queries 补长文本不被识别 (会被当成仍然偏短, 需进白名单或加例句)。
  · is_active 省略时按在用处理 (列默认值未解析)。后续 `UPDATE ai_intent_configs SET is_active = false`
    只识别 `WHERE intent_code = 'X'` / `IN ('X', ...)` 两种写法。
"""
import json
import re
from pathlib import Path
from typing import Dict, List, Optional, Tuple

from ai.intent_embedding_backfill import MIN_TEXT_LEN

MIGRATION_DIRS = [
    Path(__file__).resolve().parents[2] / "java" / "cretas-api" / "src" / "main" / "resources" / "db" / "flyway",
    Path(__file__).resolve().parents[2] / "java" / "cretas-api" / "src" / "main" / "resources" / "db" / "migration",
]

# 只许缩小: 每条写明原因。意图补了例句 / 被停用 / 文本变长后, 必须从这里删除 (见 test_allowlist_has_no_stale_entries)。
# 空 = 目前没有已知违规。(扫描结果见 test_real_migrations_have_no_unexplained_offenders)
ALLOWLIST: Dict[str, str] = {}

# 迁移里 INSERT INTO ai_intent_configs 但本闸解析不了的语句数 (INSERT..SELECT 等), 钉死, 只许减少。
KNOWN_UNPARSED_CONFIG_INSERTS = 0

_OPAQUE = object()
_STR = re.compile(r"'(?:[^']|'')*'")


def _strip_comments(sql: str) -> str:
    out, i, n = [], 0, len(sql)
    while i < n:
        c = sql[i]
        if c == "'":
            m = _STR.match(sql, i)
            j = m.end() if m else n
            out.append(sql[i:j])
            i = j
        elif sql.startswith("--", i):
            j = sql.find("\n", i)
            i = n if j < 0 else j
        elif sql.startswith("/*", i):
            j = sql.find("*/", i + 2)
            i = n if j < 0 else j + 2
        else:
            out.append(c)
            i += 1
    return "".join(out)


def _eval_expr(raw: str):
    s = raw.strip()
    s = re.sub(r"::\s*\w+(\[\])?", "", s)
    toks = re.findall(r"'(?:[^']|'')*'|\|\||\(|\)|[A-Za-z_][A-Za-z_0-9]*(?:\([^()]*\))?|-?\d+(?:\.\d+)?", s)
    if not toks:
        return _OPAQUE
    rest = re.sub(r"'(?:[^']|'')*'|\|\||\(|\)|\s+", "", s)
    if all(t.startswith("'") or t in ("||", "(", ")") for t in toks):
        return "".join(t[1:-1].replace("''", "'") for t in toks if t.startswith("'"))
    if len(toks) == 1:
        t = toks[0].lower()
        if t == "null":
            return None
        if t in ("true", "false"):
            return t == "true"
        if re.fullmatch(r"-?\d+(\.\d+)?", t):
            return float(t)
    del rest
    return _OPAQUE


def _split_top(s: str, start: int) -> Tuple[List[str], int]:
    """s[start] == '(': 返回括号内按顶层逗号切开的表达式文本, 以及右括号之后的位置。"""
    assert s[start] == "("
    depth, i, cur, parts = 0, start, [], []
    while i < len(s):
        c = s[i]
        if c == "'":
            m = _STR.match(s, i)
            j = m.end() if m else len(s)
            cur.append(s[i:j])
            i = j
            continue
        if c in "([":
            depth += 1
            if depth > 1 or c == "[":
                cur.append(c)
        elif c in ")]":
            depth -= 1
            if c == "]":
                cur.append(c)
                i += 1
                continue
            if depth == 0:
                parts.append("".join(cur))
                return parts, i + 1
            cur.append(c)
        elif c == "," and depth == 1:
            parts.append("".join(cur))
            cur = []
        else:
            cur.append(c)
        i += 1
    raise ValueError("unbalanced parentheses")


def parse_inserts(sql: str, table: str) -> Tuple[List[Dict[str, object]], int]:
    """返回 (行列表, 未解析语句数)。"""
    s = _strip_comments(sql)
    rows: List[Dict[str, object]] = []
    unparsed = 0
    for m in re.finditer(r"INSERT\s+INTO\s+" + table + r"\s*\(", s, flags=re.I):
        try:
            cols_raw, pos = _split_top(s, m.end() - 1)
            cols = [c.strip().strip('"').lower() for c in cols_raw]
            vm = re.compile(r"\s*VALUES\s*", re.I).match(s, pos)
            if not vm:
                unparsed += 1
                continue
            pos = vm.end()
            while pos < len(s) and s[pos] == "(":
                vals, pos = _split_top(s, pos)
                if len(vals) != len(cols):
                    raise ValueError("column/value count mismatch")
                rows.append({c: _eval_expr(v) for c, v in zip(cols, vals)})
                nxt = re.compile(r"\s*,\s*").match(s, pos)
                if not nxt:
                    break
                pos = nxt.end()
        except ValueError:
            unparsed += 1
    return rows, unparsed


def _version_key(path: Path):
    m = re.match(r"V(\d+)(?:[._](\d+))?", path.name)
    return (int(m.group(1)), int(m.group(2) or 0)) if m else (0, 0)


def _deactivated_codes(sql: str) -> set:
    s = _strip_comments(sql)
    out = set()
    for m in re.finditer(r"UPDATE\s+ai_intent_configs\s+SET\s+[^;]*?is_active\s*=\s*false[^;]*?;", s, flags=re.I | re.S):
        w = re.search(r"WHERE[^;]*", m.group(0), flags=re.I | re.S)
        if not w:
            continue
        out.update(re.findall(r"'([A-Z0-9_]+)'", w.group(0)))
    return out


def _as_jsonish(v):
    if v is _OPAQUE:
        return None
    return v


def _gate_text(row):
    """Preserve the pre-r3 migration criterion independently of runtime text."""
    def items(value):
        if isinstance(value, str):
            try:
                value = json.loads(value)
            except json.JSONDecodeError:
                return []
        return [str(x).strip() for x in value if str(x).strip()] if isinstance(value, list) else []

    name, category, desc = ((row.get(k) or "").strip() for k in
                            ("intent_name", "intent_category", "description"))
    parts = [v for v in (name, category) if v]
    if desc and desc != name:
        parts.append(desc)
    parts.extend(items(row.get("keywords")))
    parts.extend(items(row.get("example_queries")))
    return " ".join(parts)


def scan(dirs, mutate_skip_min_len: bool = False) -> Tuple[List[Tuple[str, str]], int, int]:
    """返回 (违规 [(intent_code, 迁移文件名)], 未解析的 config 插入数, 已扫的 config 行数)。"""
    files = sorted((p for d in dirs if d.is_dir() for p in d.glob("V*.sql")), key=_version_key)
    config_rows: List[Tuple[str, Path, dict]] = []
    example_at: Dict[str, List[Tuple[int, int]]] = {}
    deactivated: set = set()
    unparsed_total = 0
    for p in files:
        sql = p.read_text(encoding="utf-8", errors="replace")
        if "ai_intent" not in sql:
            continue
        rows, un = parse_inserts(sql, "ai_intent_configs")
        unparsed_total += un
        for r in rows:
            code = r.get("intent_code")
            if isinstance(code, str):
                config_rows.append((code, p, r))
        ex_rows, _ = parse_inserts(sql, "ai_intent_examples")
        for r in ex_rows:
            code = r.get("intent_code")
            if isinstance(code, str):
                example_at.setdefault(code, []).append(_version_key(p))
        deactivated |= _deactivated_codes(sql)

    by_code: Dict[str, List[Tuple[Path, dict]]] = {}
    for code, p, r in config_rows:
        by_code.setdefault(code, []).append((p, r))

    violations: List[Tuple[str, str]] = []
    for code, inserts in by_code.items():
        if code in deactivated:
            continue
        active = [(p, r) for p, r in inserts if r.get("is_active", True) is not False]
        if not active:
            continue
        reachable = False
        first_file = active[0][0]
        for p, r in active:
            row = {
                "intent_name": _as_jsonish(r.get("intent_name")),
                "intent_category": _as_jsonish(r.get("intent_category")),
                "description": _as_jsonish(r.get("description")),
                "keywords": _as_jsonish(r.get("keywords")),
                "example_queries": _as_jsonish(r.get("example_queries")),
            }
            for k in ("intent_name", "intent_category", "description"):
                row[k] = row[k] if isinstance(row[k], str) else ""
            ok = len(_gate_text(row)) >= MIN_TEXT_LEN
            if mutate_skip_min_len:  # 仅测试用: 模拟「闸里丢了 MIN_TEXT_LEN 判断」
                ok = True
            later_examples = any(v >= _version_key(p) for v in example_at.get(code, []))
            inline_embedding = r.get("embedding") is not None  # ARRAY[...]::vector 等: 行自带向量
            if ok or later_examples or inline_embedding:
                reachable = True
                break
        if not reachable:
            violations.append((code, first_file.name))
    return sorted(violations), unparsed_total, len(by_code)


# ---------------------------------------------------------------- 夹具 (阴性/阳性对照)

_FIXTURE_HEAD = ("INSERT INTO ai_intent_configs (id, intent_code, intent_name, intent_category, tool_name, "
                 "description, is_active, created_at, updated_at)\nVALUES (gen_random_uuid(), '{code}', '{name}', "
                 "'QUERY', NULL, '{desc}', {active}, NOW(), NOW())\nON CONFLICT (intent_code) DO NOTHING;\n")


def _write(dirpath: Path, fname: str, body: str) -> None:
    (dirpath / fname).write_text(body, encoding="utf-8")


def test_negative_control_short_intent_without_examples_is_flagged(tmp_path):
    _write(tmp_path, "V29990101_01__bad.sql", _FIXTURE_HEAD.format(code="FIXTURE_SHORT", name="短", desc="短描述", active="true"))
    violations, unparsed, n = scan([tmp_path])
    assert n == 1 and unparsed == 0
    assert violations == [("FIXTURE_SHORT", "V29990101_01__bad.sql")], violations


def test_gate_failure_message_names_intent_and_file(tmp_path):
    _write(tmp_path, "V29990101_02__bad.sql", _FIXTURE_HEAD.format(code="FIXTURE_MSG", name="短", desc="短", active="true"))
    violations, _, _ = scan([tmp_path])
    msg = _format(violations)
    assert "FIXTURE_MSG" in msg and "V29990101_02__bad.sql" in msg


def test_positive_controls_pass(tmp_path):
    long_desc = "这是一条足够长的意图描述文字, 用来保证拼接后的文本超过三十个字符的最小长度要求"
    _write(tmp_path, "V29990101_03__long.sql", _FIXTURE_HEAD.format(code="FIXTURE_LONG", name="长", desc=long_desc, active="true"))
    _write(tmp_path, "V29990101_04__inactive.sql", _FIXTURE_HEAD.format(code="FIXTURE_OFF", name="短", desc="短", active="false"))
    _write(tmp_path, "V29990101_05__short_with_examples.sql",
           _FIXTURE_HEAD.format(code="FIXTURE_EX", name="短", desc="短", active="true")
           + "INSERT INTO ai_intent_examples (intent_code, example_text, source) VALUES\n"
             "  ('FIXTURE_EX', '例句一', 'MIGRATION'), ('FIXTURE_EX', '例句二', 'MIGRATION');\n")
    _write(tmp_path, "V29990101_06__later_examples.sql", _FIXTURE_HEAD.format(code="FIXTURE_LATER", name="短", desc="短", active="true"))
    _write(tmp_path, "V29990101_07__later_examples_b.sql",
           "INSERT INTO ai_intent_examples (intent_code, example_text, source) VALUES ('FIXTURE_LATER', 'x', 'MIGRATION');\n")
    violations, unparsed, n = scan([tmp_path])
    assert n == 4 and unparsed == 0
    assert violations == [], violations


def test_example_in_earlier_migration_does_not_count(tmp_path):
    """例句早于意图插入: Flyway 按版本顺序, 回填只补已存在的行, 但闸按「同一或更晚」判, 早于的不算。"""
    _write(tmp_path, "V29990101_01__ex.sql",
           "INSERT INTO ai_intent_examples (intent_code, example_text, source) VALUES ('FIXTURE_EARLY', 'x', 'M');\n")
    _write(tmp_path, "V29990101_02__cfg.sql", _FIXTURE_HEAD.format(code="FIXTURE_EARLY", name="短", desc="短", active="true"))
    violations, _, _ = scan([tmp_path])
    assert [v[0] for v in violations] == ["FIXTURE_EARLY"]


def test_parser_handles_concat_cast_comment_and_multirow():
    sql = ("INSERT INTO ai_intent_configs (id, intent_code, intent_name, keywords, description, is_active)\nVALUES\n"
           "  -- c1, (x)\n  (gen_random_uuid(), 'A_1', 'it''s', '[\"k1\",\"k2\"]'::jsonb, 'a' ||\n 'b', true),\n"
           "  (gen_random_uuid(), 'B_2', 'n', NULL, 'd', false);\n")
    rows, un = parse_inserts(sql, "ai_intent_configs")
    assert un == 0 and len(rows) == 2
    assert rows[0]["intent_name"] == "it's" and rows[0]["description"] == "ab" and rows[0]["keywords"] == '["k1","k2"]'
    assert rows[1]["is_active"] is False and rows[1]["keywords"] is None


def test_gate_counts_historical_category_and_keywords_from_sql(tmp_path):
    _write(tmp_path, "V29990101_08__keywords.sql",
           "INSERT INTO ai_intent_configs (intent_code, intent_name, intent_category, description, keywords, is_active) "
           "VALUES ('FIXTURE_KEYWORDS', '短', 'QUERY', '短', '[\"足够长的关键词用于验证历史迁移文本长度判断仍然包含关键词\"]'::jsonb, true);")
    violations, unparsed, n = scan([tmp_path])
    assert n == 1 and unparsed == 0 and violations == []


# ---------------------------------------------------------------- 真实迁移

def _format(violations) -> str:
    return "\n".join(
        f"intent {c} (first inserted in {f}) is active but its text is shorter than {MIN_TEXT_LEN} chars and no "
        f"ai_intent_examples row is inserted by the same or a later migration; "
        f"add examples (see V20261204_41) or put it on ALLOWLIST with a reason"
        for c, f in violations)


def test_real_migrations_have_no_unexplained_offenders():
    violations, unparsed, n = scan(MIGRATION_DIRS)
    assert n > 50, f"scanned only {n} intents - wrong directory or parser broke"
    assert unparsed <= KNOWN_UNPARSED_CONFIG_INSERTS, f"{unparsed} unparsed ai_intent_configs inserts (known {KNOWN_UNPARSED_CONFIG_INSERTS})"
    fresh = [v for v in violations if v[0] not in ALLOWLIST]
    assert not fresh, "\n" + _format(fresh)


def test_allowlist_has_no_stale_entries():
    """白名单只许缩小: 已不再违规的意图必须删掉。"""
    violations, _, _ = scan(MIGRATION_DIRS)
    offending = {c for c, _ in violations}
    stale = sorted(set(ALLOWLIST) - offending)
    assert not stale, f"remove from ALLOWLIST (no longer offending): {stale}"
    assert all(ALLOWLIST.values()), "every allowlist entry needs a reason"
