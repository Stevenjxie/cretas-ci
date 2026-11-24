"""工艺保密产品名不许经由 Python 学习 / 检索出现在别的工厂 (Steve 2026-10-29, 复审 H2 / H3)。

假连接池只记录 SQL 与参数; 授权状态、保密产品名用注入的假查询函数。每组都有阴性对照。
"""
from __future__ import annotations

import pytest

from ai.learning import expression_learner as el
from ai.learning import keyword_learner as kl
from ai.learning.learning_rules import RetryQueue, Verdict, factory_learnable, is_global_factory, judge
from ai.rag import retrieval

SECRET = "秘制酱牛肉"


class _Conn:
    """按 SQL 分派的假连接: 样本行 / 本厂意图行 (intent_rows[(factory, intent)] = keywords JSON) /
    自动学习开关 (auto_learn[factory] = True/False/None, 不在表里 = 没有配置行)。"""

    def __init__(self, rows, intent_rows=None, auto_learn=None):
        self.rows = rows
        self.intent_rows = intent_rows or {}
        self.auto_learn = auto_learn or {}
        self.executed = []

    async def fetch(self, sql, *args):
        return self.rows

    async def fetchrow(self, sql, *args):
        if "factory_ai_learning_config" in sql:
            f = args[0]
            return {"auto_learn_enabled": self.auto_learn[f]} if f in self.auto_learn else None
        if "ai_intent_configs" in sql:
            intent, factory = args
            key = (factory, intent)
            return {"keywords": self.intent_rows[key]} if key in self.intent_rows else None
        raise AssertionError(sql)

    async def execute(self, sql, *args):
        self.executed.append((sql, args))
        return "INSERT 0 1"


class _Acquire:
    def __init__(self, conn):
        self.conn = conn

    async def __aenter__(self):
        return self.conn

    async def __aexit__(self, *exc):
        return False


class _Pool:
    def __init__(self, rows, **kw):
        self.conn = _Conn(rows, **kw)

    def acquire(self):
        return _Acquire(self.conn)


def _consent(scopes):
    async def lookup(factory_id):
        value = scopes.get(factory_id, "none")
        if isinstance(value, Exception):
            raise value
        return value
    return lookup


def _names(by_factory, directory=None):
    """{factory: {product name}} (+ {factory: [person / customer]}) -> a FactoryLists lookup;
    a value that is an Exception is raised (the lookup failed)."""
    from smartbi.services.process_secret_names import lists_from_rows

    async def lookup(factory_id):
        value = by_factory.get(factory_id, frozenset())
        if isinstance(value, Exception):
            raise value
        return lists_from_rows([{"name": n} for n in value], (directory or {}).get(factory_id, ()))
    return lookup


NAMES = _names({"FA": frozenset({SECRET})})
CONSENT = _consent({"F_GONE": "withdrawn", "F_ERR": RuntimeError("db down")})


# ------------------------------------------------------------------ rules

@pytest.mark.parametrize("factory", [None, "", "  ", "*"])
def test_global_factory_values(factory):
    assert is_global_factory(factory)
    assert not is_global_factory("FA")


async def test_factory_learnable_rules():
    async def ok(f, t):
        return await factory_learnable(f, t, consent_scope=CONSENT, factory_lists=NAMES)

    assert await ok("FA", "今天产量多少")                 # 阴性对照
    assert not await ok("FA", SECRET + "今天产量多少")      # 本厂保密产品
    assert await ok("FB", SECRET + "今天产量多少") is True   # 名单按厂: B 厂没有这个保密产品
    assert not await ok(None, "今天产量多少")               # 全局
    assert not await ok("F_GONE", "今天产量多少")           # 撤回
    assert not await ok("F_ERR", "今天产量多少")            # 查不到授权 → 不学
    assert not await ok("FA", "这个产品配方里盐放 3 克")     # 配方参数带数值
    assert await ok("FA", "这个产品配方里盐放多少")          # 2026-10-29 选 A: 只有词, 不拦


async def test_people_and_customers_are_matched_against_the_factorys_own_tables():
    lists = _names({}, directory={"FA": ["王五", "华联超市"]})

    async def verdict(f, t):
        return await judge(f, t, consent_scope=CONSENT, factory_lists=lists)

    assert await verdict("FA", "操作员王五报工") is Verdict.SKIP
    assert await verdict("FA", "华联超市还欠多少") is Verdict.SKIP
    assert await verdict("FB", "操作员王五报工") is Verdict.LEARN       # not FB's person
    assert await verdict("FA", "员工周报在哪看") is Verdict.LEARN        # names nobody


async def test_a_pay_or_attendance_word_with_a_number_is_never_learned():
    """Steve 2026-11-04: privacy, like names. The word alone is still learned (Q2)."""
    lists = _names({})

    async def verdict(t):
        return await judge("FA", t, consent_scope=CONSENT, factory_lists=lists)

    assert await verdict("本月工资 8000 元") is Verdict.SKIP
    assert await verdict("考勤异常 3 人次") is Verdict.SKIP
    assert await verdict("查一下本月工资") is Verdict.LEARN
    assert await verdict("看下考勤") is Verdict.LEARN


async def test_a_failed_lookup_is_retry_not_skip():
    lists = _names({"F_DOWN": RuntimeError("cretas db down"), "FA": frozenset({SECRET})})

    async def verdict(f, t):
        return await judge(f, t, consent_scope=CONSENT, factory_lists=lists)

    assert await verdict("F_DOWN", "今天产量多少") is Verdict.RETRY
    assert await verdict("F_ERR", "今天产量多少") is Verdict.RETRY     # consent lookup failed
    assert await verdict("FA", SECRET + "产量") is Verdict.SKIP          # control: a real "no"
    assert await verdict("FA", "今天产量多少") is Verdict.LEARN


# ------------------------------------------------------------------ H2 ExpressionLearner

@pytest.fixture
def fake_embedding(monkeypatch):
    async def embed(text):
        return [1.0, 0.0]
    monkeypatch.setattr(el, "get_embedding", embed)
    monkeypatch.setattr(el, "vec_to_pgvector_text", lambda v: "[1,0]")


async def test_expression_learner_writes_only_own_factory_learnable_rows(fake_embedding):
    pool = _Pool([
        {"query": "今天产量多少", "intent_code": "PRODUCTION_QUERY", "factory_id": "FA", "confidence": 0.97},
        {"query": SECRET + "今天产量", "intent_code": "PRODUCTION_QUERY", "factory_id": "FA", "confidence": 0.97},
        {"query": "今天产量多少", "intent_code": "PRODUCTION_QUERY", "factory_id": None, "confidence": 0.97},
        {"query": "库存多少", "intent_code": "INVENTORY_QUERY", "factory_id": "F_GONE", "confidence": 0.97},
    ])
    learner = el.ExpressionLearner(pool, consent_scope=CONSENT, factory_lists=NAMES)

    assert await learner.run_once() == 1
    assert len(pool.conn.executed) == 1
    sql, args = pool.conn.executed[0]
    assert args[1] == "今天产量多少" and args[4] == "FA"
    assert all(SECRET not in str(a) for _, a in pool.conn.executed)
    assert all(a[4] is not None for _, a in pool.conn.executed)


async def test_expression_learner_matches_java_hash(fake_embedding):
    """与 Java 同一去重键 (小写 + 去首尾空白后算 SHA-256)。"""
    import hashlib
    pool = _Pool([
        {"query": "  Check SKU 库存 ", "intent_code": "INVENTORY_QUERY", "factory_id": "FA", "confidence": 0.97},
        {"query": "查一下 SKU 出货", "intent_code": "SHIPMENT_QUERY", "factory_id": "FA", "confidence": 0.85},
    ])
    learner = el.ExpressionLearner(pool, consent_scope=CONSENT, factory_lists=NAMES)

    assert await learner.run_once(min_confidence=0.8) == 2
    (_, high), (_, low) = pool.conn.executed
    assert high[1] == "check sku 库存"
    assert high[2] == hashlib.sha256("check sku 库存".encode("utf-8")).hexdigest()
    assert high[5] == low[5] == "SEMANTIC_HIGH"


# ------------------------------------------------------------------ H2 KeywordLearner

async def test_keyword_learner_stages_only_full_utterances_for_each_factory():
    pool = _Pool([
        {"query": "出货情况", "intent_code": "SHIPMENT_QUERY", "factory_id": "FA", "confidence": 0.95},
        {"query": "退货情况", "intent_code": "SHIPMENT_QUERY", "factory_id": "FB", "confidence": 0.95},
        {"query": SECRET + "出货", "intent_code": "SHIPMENT_QUERY", "factory_id": "FA", "confidence": 0.95},
        {"query": "发货进度", "intent_code": "SHIPMENT_QUERY", "factory_id": None, "confidence": 0.95},
    ], intent_rows={("FA", "SHIPMENT_QUERY"): "[]", ("FB", "SHIPMENT_QUERY"): "[]"})
    learner = kl.KeywordLearner(pool, existing_keywords={}, consent_scope=CONSENT, factory_lists=NAMES)

    learned = await learner.run_once()

    assert set(learned) == {("FA", "SHIPMENT_QUERY"), ("FB", "SHIPMENT_QUERY")}
    assert "退货" not in "".join(learned[("FA", "SHIPMENT_QUERY")])     # B 厂的词不进 A 厂
    assert "出货" not in "".join(learned[("FB", "SHIPMENT_QUERY")])
    inserts = {args[4]: args[1] for _, args in pool.conn.executed}
    assert inserts == {"FA": "出货情况", "FB": "退货情况"}
    assert all(args[5] == "KEYWORD_MATCH" for _, args in pool.conn.executed)


# ------------------------------------------------------------------ H3 RAG

def test_rag_sql_serves_only_manual_global_rows():
    sql = " ".join(retrieval.RAG_SQL.split())
    assert "(factory_id = $2 OR (factory_id IS NULL AND source_type = 'MANUAL'))" in sql
    assert "OR factory_id IS NULL)" not in sql


# ------------------------------------------------------------------ L4 大小写

def test_ascii_names_match_case_insensitively():
    from smartbi.services.process_secret_names import mentions_any

    assert mentions_any({"SecretX"}, "secretx 今天产量")
    assert mentions_any({"secretx"}, "SECRETX 库存")      # 两边都要折叠, 只折叠名字测不出来
    assert mentions_any({SECRET}, SECRET + "库存")
    assert not mentions_any({"SecretX"}, "SecretY 今天产量")


# ------------------------------------------------------------------ L5 KeywordLearner: 本厂行现读 + 自动学习开关

async def test_keyword_learner_reads_own_row_and_respects_auto_learn_switch():
    rows = [
        {"query": "出货情况", "intent_code": "SHIPMENT_QUERY", "factory_id": "FA", "confidence": 0.95},
        {"query": "出货情况", "intent_code": "SHIPMENT_QUERY", "factory_id": "F_OFF", "confidence": 0.95},
        {"query": "出货情况", "intent_code": "SHIPMENT_QUERY", "factory_id": "F_NOROW", "confidence": 0.95},
    ]
    pool = _Pool(rows,
                 intent_rows={("FA", "SHIPMENT_QUERY"): '["出货"]', ("F_OFF", "SHIPMENT_QUERY"): "[]"},
                 auto_learn={"F_OFF": False})
    # 启动快照里同一意图代码有别厂的词: 不应影响 FA 的新词判断 (以本厂行为准)
    learner = kl.KeywordLearner(pool, existing_keywords={"SHIPMENT_QUERY": ["情况"]},
                                consent_scope=CONSENT, factory_lists=NAMES)

    learned = await learner.run_once()

    assert set(learned) == {("FA", "SHIPMENT_QUERY")}          # F_OFF 关了自动学习; F_NOROW 没有本厂行
    assert "情况" in learned[("FA", "SHIPMENT_QUERY")]           # 本厂行只有「出货」, 快照里的别厂词不算
    assert "出货" not in learned[("FA", "SHIPMENT_QUERY")]
    assert {args[4] for _, args in pool.conn.executed} == {"FA"}


# ------------------------------------------------------------------ 待办第 2 条: 学习任务续读

async def test_expression_learner_re_reads_rows_it_could_not_judge(fake_embedding):
    """A row whose lists lookup failed is not dropped: the next run judges it again,
    even after it left the 1-hour read window."""
    state = {"down": True}
    from smartbi.services.process_secret_names import lists_from_rows

    async def flaky(factory_id):
        if state["down"]:
            raise RuntimeError("cretas db down")
        return lists_from_rows((), ())

    row = {"query": "今天产量多少", "intent_code": "PRODUCTION_QUERY", "factory_id": "FA", "confidence": 0.97}
    pool = _Pool([row])
    learner = el.ExpressionLearner(pool, consent_scope=CONSENT, factory_lists=flaky)
    assert await learner.run_once() == 0 and len(learner.retry) == 1
    pool.conn.rows = []                      # the row left the read window
    state["down"] = False
    assert await learner.run_once() == 1     # judged again from the retry queue
    assert len(learner.retry) == 0 and pool.conn.executed[0][1][4] == "FA"


async def test_keyword_learner_re_reads_rows_it_could_not_judge():
    state = {"down": True}
    from smartbi.services.process_secret_names import lists_from_rows

    async def flaky(factory_id):
        if state["down"]:
            raise RuntimeError("cretas db down")
        return lists_from_rows((), ())

    pool = _Pool([{"query": "出货情况", "intent_code": "SHIPMENT_QUERY", "factory_id": "FA", "confidence": 0.95}],
                 intent_rows={("FA", "SHIPMENT_QUERY"): "[]"})
    learner = kl.KeywordLearner(pool, existing_keywords={}, consent_scope=CONSENT, factory_lists=flaky)
    assert await learner.run_once() == {} and len(learner.retry) == 1
    pool.conn.rows = []
    state["down"] = False
    assert set(await learner.run_once()) == {("FA", "SHIPMENT_QUERY")}
    assert len(learner.retry) == 0


def test_retry_queue_is_bounded_and_says_so(caplog):
    q = RetryQueue(limit=2)
    with caplog.at_level("WARNING", logger="ai.learning.learning_rules"):
        for i in range(3):
            q.add(i, {"i": i})
    assert [r["i"] for r in q.drain()] == [1, 2]
    assert any("retry queue full" in r.getMessage() for r in caplog.records)
