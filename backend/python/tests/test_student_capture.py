"""Real ASGI → router (fake HTTP) → disposable PostgreSQL, including FORCE RLS."""
import asyncio
import json
from contextlib import asynccontextmanager
import os
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import urlparse
from uuid import uuid4

import asyncpg
from fastapi import FastAPI
from fastapi.testclient import TestClient
import httpx
import jwt
import psycopg2
import pytest

from auth_middleware import JWTAuthMiddleware
from common import llm_router as router, smartbi_analysis_cache
from smartbi import config, tenant_ctx
from smartbi.api import chat
from smartbi.services import student_capture as capture
from smartbi.services.teacher_provenance import verified_teacher
from tests.analysis_cache_fixtures import MemoryCache
from tests.distill_fixtures import issuer  # noqa: F401

PAIR = ("local_canada", "qwen3.5:27b")
AURORA = ("local_aurora_27b", "aurora-test-27b")
QUERY = "客户：虚构商行，电话13812345678，金额9876元，如何跟进？"
ANSWER = "建议核实客户：虚构商行，确认金额9876元及电话13812345678后再联系。"
MIGRATION = Path(__file__).parents[1] / "smartbi/database/migrations/V20261213_01__smart_bi_student_candidates.sql"


@pytest.fixture
def db():
    dsn = os.getenv("SMARTBI_PG_DSN", "")
    if not dsn:
        pytest.skip("run with scripts/ci/run-with-test-postgres.sh")
    assert urlparse(dsn).hostname in {"localhost", "127.0.0.1"}
    assert urlparse(dsn).path.endswith("_test")
    schema = "student_" + uuid4().hex
    conn = psycopg2.connect(dsn)
    conn.autocommit = True
    cur = conn.cursor()
    cur.execute(f"CREATE SCHEMA {schema}; SET search_path TO {schema}")
    try:
        cur.execute("""
            DO $$ BEGIN CREATE ROLE smartbi_user; EXCEPTION WHEN duplicate_object THEN NULL; END $$;
            GRANT USAGE ON SCHEMA """ + schema + """ TO smartbi_user;
            CREATE TABLE training_consent(factory_id text PRIMARY KEY, consent_scope text, withdrawn_at timestamp);
            INSERT INTO training_consent VALUES ('F006','shared_anon',NULL);
            CREATE TABLE users(id bigint, username text, factory_id text, role_code text,
                               full_name text, is_active boolean, deleted_at timestamp);
            INSERT INTO users VALUES (5,'operator','F006','sales','虚构员工',true,NULL);
            CREATE TABLE factories(id text, type text);
            INSERT INTO factories VALUES ('F006','FACTORY');
            CREATE TABLE customers(factory_id text,name text,contact_name text,contact_person text);
            INSERT INTO customers VALUES ('F006','目录客户',NULL,NULL);
            CREATE TABLE suppliers(LIKE customers);
            CREATE TABLE product_types(id text, factory_id text, code text, name text, category text, product_category text);
            CREATE TABLE process_secret_policies(factory_id text, product_type_id text, aliases text);
            CREATE TABLE factory_secrecy_settings(factory_id text, item_code text, enabled boolean);
            INSERT INTO factory_secrecy_settings VALUES ('F006','TRAINING_FILTER',true),('F006','EGRESS_REDACTION',true);
            GRANT SELECT, UPDATE ON ALL TABLES IN SCHEMA """ + schema + """ TO smartbi_user;
        """)
        cur.execute(MIGRATION.read_text(encoding="utf8"))
        cur.execute(MIGRATION.read_text(encoding="utf8"))

        class Pool:
            @asynccontextmanager
            async def acquire(self):
                c = await asyncpg.connect(dsn, server_settings={"search_path": schema})
                try:
                    await c.execute("SET ROLE smartbi_user")
                    await c.fetchval("SELECT set_config('app.factory_id',$1,false)", tenant_ctx.get_factory_id())
                    yield c
                finally:
                    await c.close()

        async def pool():
            return Pool()

        yield cur, pool
    finally:
        cur.execute(f"RESET ROLE; DROP SCHEMA {schema} CASCADE")
        conn.close()


@pytest.fixture
def entry(db, monkeypatch, egress_as_factory_request):
    cur, pool = db
    for name, value in dict(DISTILL_CAPTURE_ENABLED="1", DISTILL_CAPTURE_FACTORIES="F006",
                            DISTILL_CAPTURE_ACCOUNTS="operator", DISTILL_CAPTURE_HMAC_KEY=uuid4().hex,
                            SMARTBI_DISTILL_CAPTURE="1").items():
        monkeypatch.setenv(name, value)
    monkeypatch.setattr(config, "get_pg_pool", pool)
    monkeypatch.setattr(config, "get_cretas_pool", pool)
    state = SimpleNamespace(answer=ANSWER, reason="stop", tools=None, calls=0, grants=0, allow=True,
                            cache=MemoryCache(), cur=cur, legacy=[])
    monkeypatch.setattr(smartbi_analysis_cache, "get_cache", lambda: state.cache)
    monkeypatch.setattr(capture, "COUNTS", capture.Counter())
    monkeypatch.setattr(router, "_LOCAL_27B_MODEL", PAIR[1])
    monkeypatch.setattr(router, "_LOCAL_27B_PAIR", PAIR)
    monkeypatch.delenv("LLM_ALIYUN_ENABLED", raising=False)
    monkeypatch.delenv("LLM_LOCAL_AURORA_27B_MODEL", raising=False)
    monkeypatch.setattr(router, "_Q1_LOCAL_27B", [PAIR])
    monkeypatch.setattr(router, "_aurora_first", {})
    monkeypatch.setattr(router, "_aurora_quiet_hours", lambda: False)
    monkeypatch.setattr(router, "_f006_lease_is_idle", lambda: True)
    monkeypatch.setattr(router, "_local_inflight", {})
    monkeypatch.setattr(router, "_provider_config", lambda account: ("http://fake.invalid", "fixture"))
    for name in ("_refuse_reason", "_cb_should_skip", "_quota_should_skip", "_log_cache_and_record_budget"):
        monkeypatch.setattr(router, name, lambda *args, **kwargs: None)

    class Transport:
        async def post(self, url, **kwargs):
            state.calls += 1
            msg = {"content": state.answer, "tool_calls": state.tools}
            return httpx.Response(200, json={**getattr(state, "metadata", {}), "choices": [{"message": msg, "finish_reason": state.reason}]},
                                  request=httpx.Request("POST", url))

    async def grant(request):
        state.grants += 1
        return state.grants == 1 or state.allow

    async def legacy(*args, **kwargs):
        state.legacy.append(1)

    monkeypatch.setattr(router, "_client_for", lambda account: Transport())
    monkeypatch.setattr(chat, "can_view_insight_prices", grant)
    monkeypatch.setattr(chat, "_capture_qa_distillation", legacy)
    secret = uuid4().hex
    app = FastAPI()
    app.add_middleware(JWTAuthMiddleware, jwt_secret=secret, enabled=True)
    app.include_router(chat.router)
    token = jwt.encode(dict(factoryId="F006", userId=5, role="sales", sub="operator"), secret, algorithm="HS256")
    with TestClient(app) as client:
        def post(query=QUERY, *, stream=False, headers=None, **extra):
            body = dict(query=query, allow_tenant_data_fallback=False, turn_id=state.turn)
            body.update(extra)
            response = client.post("/general-analysis" + ("-stream" if stream else ""), json=body,
                                   headers={"Authorization": "Bearer " + token, **(headers or {})})
            assert response.status_code == 200
            return response

        def rows():
            cur.execute("SELECT * FROM smart_bi_student_candidates")
            return [dict(zip([d.name for d in cur.description], row)) for row in cur.fetchall()]

        def sampled():
            while True:
                turn = str(uuid4())
                if capture._sampled(capture._digest("F006", "chat:5:" + turn)):
                    return turn

        state.post, state.rows, state.sampled, state.turn = post, rows, sampled, sampled()
        yield state


@pytest.mark.parametrize("tracked", [False, True])
def test_rollback_and_reapply(entry, tracked):
    cur = entry.cur
    down = MIGRATION.parents[1] / "rollback/drop_smart_bi_student_candidates.sql"
    if tracked:
        tracker = MIGRATION.with_name("V20260507_01__smartbi_migrations_tracker.sql")
        cur.execute(tracker.read_text(encoding="utf8"))
        record = "INSERT INTO smartbi_migrations(filename,version,checksum) VALUES (%s,'20261213_01','test')"
        cur.executemany(record, [(MIGRATION.name,), ("V20261213_01__other.sql",)])
    cur.execute(down.read_text(encoding="utf8"))
    if tracked:
        cur.execute("SELECT filename FROM smartbi_migrations")
        assert cur.fetchall() == [("V20261213_01__other.sql",)]
    cur.execute("""SELECT to_regprocedure('purge_unsigned_student()'),
                   to_regclass('smart_bi_student_candidates'), to_regclass('smart_bi_student_daily'),
                   to_regclass('smart_bi_student_total')""")
    assert cur.fetchone() == (None,) * 4
    cur.execute("UPDATE training_consent SET withdrawn_at=now() RETURNING factory_id")
    assert cur.fetchall() == [("F006",)]
    cur.execute("UPDATE training_consent SET withdrawn_at=NULL")
    cur.execute(MIGRATION.read_text(encoding="utf8"))
    if tracked:
        cur.execute(record, (MIGRATION.name,))
    entry.post()
    assert len(entry.rows()) == 1
    cur.execute("DELETE FROM training_consent")
    assert not entry.rows()


def test_exporter_rejects_staged_row(entry, issuer, tmp_path):  # noqa: F811
    from scripts import export_distillation_dataset as exporter

    entry.post()
    staged, = entry.rows()
    lists = {"F006": capture.lists_from_rows([], ["目录客户"])}
    signed = issuer(dict(factory_id="F006", source="chat_qa", business_type="factory",
                         input_text="本月产量多少", teacher_output="请核对生产报表。",
                         metadata={"training_rule": capture.consent.RULE_VERSION, "desensitized": True}))
    for rows, expected in (([staged], 0), ([staged, signed], 1)):
        selected = exporter.gate_shared_rows(rows, {"F006": "shared_anon"}, lists)
        assert [r["row"] for r in selected] == [signed] * expected
        path = tmp_path / "out.jsonl"
        exporter._write_jsonl(path, (exporter._to_sft_line(**r) for r in selected))
        assert len(path.read_bytes().splitlines()) == expected


async def test_worker_report(entry, caplog, monkeypatch):
    entry.post()
    entry.post("杀菌温度怎么调整更好", turn_id=entry.sampled())
    ticks = []

    async def tick(seconds):
        ticks.append(seconds)
        if len(ticks) == 2:
            raise asyncio.CancelledError

    with monkeypatch.context() as patch, caplog.at_level("INFO", logger=capture.__name__):
        patch.setattr(capture, "asyncio", SimpleNamespace(sleep=tick))
        with pytest.raises(asyncio.CancelledError):
            await capture.report_outcomes()
    line, = [r.getMessage() for r in caplog.records if "[student-capture]" in r.getMessage()]
    assert ticks == [1800, 1800]
    assert "'reached_sampling': 2" in line and "'staged': 1" in line and "'protected': 1" in line
    assert all(t not in line for t in (QUERY, ANSWER, "杀菌", "F006", "operator"))


async def test_disabled_heartbeat(caplog, monkeypatch):
    monkeypatch.setenv("DISTILL_CAPTURE_ENABLED", "0")
    monkeypatch.setattr(capture, "COUNTS", capture.Counter())
    intervals = iter([{}, {"disabled": 2}, {"error": 1}, {"disabled": 1}, None])

    async def tick(seconds):
        delta = next(intervals)
        if delta is None:
            raise asyncio.CancelledError
        capture.COUNTS.update(delta)

    monkeypatch.setattr(capture, "asyncio", SimpleNamespace(sleep=tick))
    with caplog.at_level("INFO", logger=capture.__name__), pytest.raises(asyncio.CancelledError):
        await capture.report_outcomes()
    line, = [r.getMessage() for r in caplog.records if "[student-capture]" in r.getMessage()]
    assert "'error': 1" in line and "'disabled': 2" in line


@pytest.mark.parametrize("text", [
    "青禾批发部的订单", "蓝天超市的账单", "明湖有限责任公司的货款", "赵六的发货单", "周杰的报价",
    "欧阳锋的交期", "请查陈大文的记录", "客户：“云峰”", '供应商："云峰"', "客户：「云峰」",
    "zhang san的报价", "ZS公司的订单", "ZSJ的货款", "小李的排班", "老王的订单",
    "客 户 虚 构 商 行", "陈\u200b大文的订单", "星光酒店的账款", "朝阳饭店的订单",
    "盒马的库存", "沃尔玛的订单", "京东的交期", "张家港仓库的发货单", "速冻隧道风速",
    "John Smith asked for a discount", "Reply to Alice Wong politely", "Acme Foods Ltd 的报价",
    "通知John Smith核对订单", "请联系Ａｌｉｃｅ　Ｗｏｎｇ", "Acme Foods Ltd asked for a quote",
    "请联系周杰处理订单", "请联系欧阳锋处理订单", "找一下大刘", "给刘哥回电话", "联系Tom处理",
    "联系ZSJ", "联系京东采购", "给阿里巴巴发货", "联系东方食品", "订单给了宏发",
    "让小李确认", "通知老王", "交给王姐", "由周杰处理", "跟京东核对", "和小陈确认",
    "与东方食品核实", "打给Ａｌｉｃｅ", "问问小赵", "催一下大刘", "联系 Z S J", "订单是赵六下的",
    "联系KPI王", "客户宏发", "请联系：周杰", "告诉Tom", "请联系张总", "订单给了老王",
    "跟进周杰", "通知订单王", "联系SKUtom", "通知小Z", "催一下刘姐", "联系订单和周杰",
    "欧阳锋说货不对", "司徒雷说要加急", "邮件抄送周杰", "同周杰核对一下", "约周杰明天见面",
    "Mike说货不对", "Lisa那边还没付款", "约好利来明天见面", "同老李核对", "抄送阿强",
    "小李说货不对", "老王那边还没付款", "昨天上官明讲过", "今天诸葛亮反馈缺货",
    "刚才慕容云要补货", "刚才令狐冲问价格", "请Mike处理", "请Lisa确认", "刚才阿强反馈延迟",
    "给设备周杰", "发给华为", "转给美团", "抄给阿强", "汇报给宏发", "对接好利来",
    "和周杰核对", "与皇甫明核对", "由尉迟明核对", "给夏侯明发货", "跟Lisa确认", "是大刘",
])
async def test_residual_bypasses(entry, text):
    for pair in ((text, "请查看订单状态。"), ("如何核对订单？", text)):
        with pytest.raises(capture._Skip, match="protected|residual_name|residual"):
            await capture._sanitize("F006", 5, "sales", *pair)


@pytest.mark.parametrize("text", [
    "客户虚构商行最近下单变少怎么办", "客户：虚构商行的订单怎么跟进", "建议联系虚构商行的负责人了解情况",
    "供应商虚构粮油公司涨价怎么办", "李四经理说价格太高怎么办", "员工陈大文迟到怎么处理",
    "王小明反馈交期延迟怎么办", "上海虚构食品有限公司...", "杀菌温度怎么调整更好",
    "供应商：春风的订单怎么跟进", "春风的订单怎么跟进", "请联系徐总", "钱老板", "请问林师傅",
    "春风合作社", "春风厂", "春风店", "春风集团", "目录客户", "虚构员工", "灭菌时间", "盐度",
])
async def test_privacy_controls(entry, text):
    for pair in ((text, "请查看订单状态。"), ("如何核对订单？", text)):
        with pytest.raises(capture._Skip, match="protected|residual_name|residual"):
            await capture._sanitize("F006", 5, "sales", *pair)


@pytest.mark.parametrize("query", ["如何核对库存？", "本月产量有变化吗？", "订单延迟怎么处理？"])
def test_ordinary_questions_stage(entry, query):
    entry.answer = "建议先核对报表，再检查异常记录。"
    entry.post(query)
    row, = entry.rows()
    assert (row["input_text"], row["student_output"]) == (query, entry.answer)


@pytest.mark.parametrize("answer", [
    "本月的销售额为<数值>元，比上月增长<数值>%。建议按渠道查看增长来源。",
    "本周的产量为<数值>吨。请对比各班次的实际产量和计划值。",
    "库存偏低的物料有<数值>种。建议先核对在途数量，再安排补货。",
    "合格率最低的批次为<数值>%。请查看对应的质检记录，确认异常原因。",
    "已经逾期的订单有<数值>笔。建议按承诺日期排序，优先跟进最早到期的订单。",
    "本月退货率为<数值>%。可先核对退货较多的品类，再查看退货原因。",
    "已完成的采购单有<数值>笔。请对照入库记录，检查尚未到货的物料。",
    "设备的开机率为<数值>%。建议同时查看 KPI OEE 和停机记录。",
    "请核对 SKU BOM 的版本。当前有<数值>项差异，建议逐项复核。",
    "本周的检查发现<数值>项异常。请对照 HACCP CCP 记录确认整改进度。",
])
def test_realistic_answer_stages(entry, answer):
    entry.answer = answer
    entry.post("请分析本期报表。")
    row, = entry.rows()
    assert row["student_output"] == answer


# Reconstructed review mix. Count even deliberately protected process answers
# in the denominator. Each case gets a fresh daily budget and sampled turn.
@pytest.mark.parametrize("answer,stage", [
    ("本月的销售额同比增长<数值>%。建议按渠道核对回款。", True),
    ("库存偏低的批次有<数值>批。请优先核对到货日期。", True),
    ("毛利率为<数值>%，高于上月。建议对比品类结构。", True),
    ("客户复购率下降了<数值>个百分点。可按月份复核。", True),
    ("本周的工序记录缺少<数值>项。请及时补录。", False),
    ("本期的损耗为<数值>吨。建议按批次核对。", True),
    ("设备的停机时长有所下降。请继续记录异常。", True),
    ("请查看本期生产报表。", True),
    ("一、产量增长<数值>%。二、合格率保持稳定。", True),
    ("分类汇总如下。冷藏品占总量的<数值>%，其余为常温品。", True),
    ("客户数为<数值>家。客户订单总计<数值>笔。", True),
    ("本期退货集中在两类。包装破损占比为<数值>%。", True),
    ("按品类统计，食品和饮料合计<数值>件。请核实库存。", True),
    ("逾期的订单有<数值>笔。接下来的重点是订单复核。", True),
    ("异常分两类。搅拌记录不全，解冻记录缺失。", False),
    ("速冻品占比<数值>%。请核对分类。", False),
    ("汇总本周的订单，已发货<数值>笔。其余仍在备货。", True),
    ("高于上月的指标有<数值>项。请查看明细。", True),
    ("客户的复购率为<数值>%。建议分组比较。", True),
    ("本月新增<数值>个客户。请查看分布。", True),
    ("总计<数值>箱。请对比库存和订单。", True),
    ("建议对照 SKU 与 BOM。请复核数据。", True),
    ("逾期的应收款占总额的<数值>%。请按账龄排序。", True),
    ("本月的生产工序有变更。建议查看记录。", False),
])
def test_review_mix(entry, answer, stage):
    entry.answer = answer
    entry.post("请分析本期报表。")
    _, expected = capture.desensitize_for_training("请分析本期报表。", answer)
    assert [row["student_output"] for row in entry.rows()] == ([expected] if stage else [])
    assert capture.COUNTS["staged" if stage else "protected"] == 1


# New long-form mix, separate from the shorter reconstructed review set.
@pytest.mark.parametrize("answer,stage", [
    ("本周实际产量与计划产量对比，缺口主要集中在夜班。建议按班次核对停机记录，确认是否需要调整下周排班。", True),
    ("本月退货集中在配送延误和包装破损两类，后者占比上升。建议按线路拆分退货记录，核实破损是否集中在同一批次。", True),
    ("采购支出增加主要由原料价格上涨引起，采购数量变化不大。建议分品类对比近期报价，再复核在途采购单。", True),
    ("本期毛利率低于上月，渠道折扣增加是主要原因。可以先核对促销期间各渠道销量，再评估折扣对回款进度的影响。", True),
    ("目前库存还能覆盖约<数值>天出库需求，部分品类已接近下限。建议按补货周期给出预警，并核对在途物料到货日期。", True),
    ("本周重点是：提升周转，减少临期积压。请按剩余保质期排序，优先安排临期批次出库并记录去向。", True),
    ("请将本月实际发货量跟上月同期对比，排除节假日天数差异。若日均发货量仍然下降，建议分渠道检查未发货订单。", True),
    ("本周设备开机率回升，但产量没有同步增加。请把停机时长与换班记录放在一起看，核实空转时段是否增加。", True),
    # Anonymization leaves 客户A数, which is intentionally not a standalone placeholder.
    ("本月新增客户数比上月增加<数值>家，复购率却略有下降。建议分开统计首次下单和重复下单金额，再比较渠道表现。", False),
    ("本月逾期的应收款占总额的<数值>%，其中大部分已超过约定账期。建议按账龄分组列出未结订单，并核对最近一次收款记录。", True),
    ("本期合格率保持稳定，抽检数量与上月基本持平。建议对照各品类抽检比例，确认是否存在漏检批次。", True),
    ("仓库盘点发现账面数量和实际结存存在差异，主要集中在退货入库环节。请核对退货单据和入库时间，再安排复盘。", True),
    ("本周订单总量有所增加，延迟交付主要集中在周末。建议按承诺日期与实际发货日期计算延迟天数，分渠道汇总结果。", True),
    ("当前生产报表缺少部分工序记录，暂时无法判断损耗集中在哪个环节。建议补齐对应批次记录后重新汇总。", False),
    ("本周搅拌记录与批次台账存在差异，部分批次缺少完整记录。建议先核实对应批次，再重新统计异常数量。", False),
    ("本月速冻品退货占比高于上月，异常集中在夜间配送时段。请按配送线路拆分订单，并核对交接记录。", False),
])
def test_long_answer_mix(entry, answer, stage):
    entry.answer = answer
    query = "请分析本期经营报表。"
    entry.post(query)
    _, expected = capture.desensitize_for_training(query, answer)
    assert [row["student_output"] for row in entry.rows()] == ([expected] if stage else [])
    reason = "residual_name" if "客户A数" in expected else "protected"
    assert capture.COUNTS["staged" if stage else reason] == 1


def test_supplier_directory_is_scoped(entry):
    entry.cur.execute("INSERT INTO suppliers VALUES ('F006','春风',NULL,NULL), ('F007','秋雨',NULL,NULL)")
    entry.post("春风最近交货怎么样")
    assert not entry.rows() and capture.COUNTS["protected"] == 1
    entry.post("秋雨最近交货怎么样", turn_id=entry.sampled())
    assert len(entry.rows()) == 1


def test_wrong_connection_scope(entry, db, monkeypatch):
    @asynccontextmanager
    async def mismatch():
        async with (await db[1]()).acquire() as conn:
            await conn.execute("SET app.factory_id='F007'")
            yield conn

    async def pool():
        return SimpleNamespace(acquire=mismatch)

    monkeypatch.setattr(config, "get_pg_pool", pool)
    entry.post()
    assert entry.grants == 1  # no permission recheck or budget reservation after scope mismatch
    assert not entry.rows() and capture.COUNTS == {"reached_sampling": 1, "scope": 1}


@pytest.mark.parametrize("pair", [PAIR, AURORA], ids=["canada", "aurora"])
def test_default_off_local_27b_stages_one(entry, monkeypatch, pair):
    assert not router.aliyun_enabled()
    # Restoring a dynamic mapping item after changing the node config can pin a stale override.
    monkeypatch.setattr(router.SLOT_MODELS, "overrides", {})
    router.SLOT_MODELS[router.SLOT.INSIGHTS] = []
    if pair == AURORA:
        monkeypatch.setenv("LLM_LOCAL_AURORA_27B_MODEL", AURORA[1])
        monkeypatch.setattr(router, "_Q1_LOCAL_27B", [])
    assert entry.post().json()["answer"] == ANSWER
    assert entry.calls == 1 and not entry.legacy
    row, = entry.rows()
    assert row["factory_id"] == "F006"
    assert row["student_served_by"] == "/".join(pair)


async def test_cloud_snapshot_keeps_served_by(entry, monkeypatch):
    entry.metadata = {"model": "gpt-4o-2024-08-06"}
    monkeypatch.setattr(router, "_request_chain", lambda slot, level_chain: [("openai", "gpt-4o")])
    holder = router.begin_served_capture()
    result = await router.call_chain(router.SLOT.REASONING, {"messages": [{"role": "user", "content": "hello"}]})
    assert entry.calls == 1 and result["model"] == entry.metadata["model"]
    assert holder["served_by"] == "openai/gpt-4o"


@pytest.mark.parametrize("reported, expected", [
    (PAIR[1], 1), ("QWEN3.5:27B ", 1), (" qwen3.5:27b:latest ", 1), ("", 1), ("different-27b", 0),
])
def test_reported_model(entry, caplog, reported, expected):
    entry.metadata = {"model": reported}
    assert entry.post().json()["answer"] == ANSWER
    assert entry.calls == 1 and len(entry.rows()) == expected
    assert ("model mismatch" in caplog.text) == (expected == 0)


def test_aurora_student_requires_configured_model(entry, monkeypatch):
    monkeypatch.setenv("LLM_LOCAL_AURORA_27B_MODEL", AURORA[1])
    assert not capture.local_student({"served_by": f"{AURORA[0]}/{PAIR[1]}"})


def test_stage_cache_retry_rls_revoke(entry):
    s = entry
    assert s.post().json()["answer"] == ANSWER
    assert s.calls == 1 and not s.legacy
    row, = s.rows()
    assert row["factory_id"] == "F006" and row["student_served_by"] == "/".join(PAIR)
    assert row["teacher_output"] is None and not verified_teacher(row, text_export=True)
    for field in ("input_text", "student_output"):
        assert all(t not in row[field] for t in ("13812345678", "9876", "虚构商行"))
        assert "<数值>" in row[field]
    assert s.post(turn_id=s.sampled()).json()["cacheHit"] and s.calls == 1
    s.cache.values.clear()
    s.post()
    assert s.calls == 2 and len(s.rows()) == 1
    s.cur.execute("SELECT used FROM smart_bi_student_total")
    assert s.cur.fetchall() == [(1,)]
    s.cur.execute("SET ROLE smartbi_user; SET app.factory_id='F007'")
    assert not s.rows()
    s.cur.execute("SET app.factory_id='F006'")
    assert len(s.rows()) == 1
    s.cur.execute("UPDATE training_consent SET withdrawn_at=now(); RESET ROLE")
    assert not s.rows()


@pytest.fixture
def secret_entry(entry):
    entry.cur.execute("""
        INSERT INTO process_secret_policies VALUES ('F006','product-42','["秘方甲"]');
        INSERT INTO product_types VALUES ('product-42','F006','PT00642','保密品种2号',NULL,NULL);
    """)
    return entry


def test_unrelated_sample_at_secret_factory_stages(secret_entry):
    secret_entry.answer = "香菇肉丸，" + ANSWER
    secret_entry.post("香菇肉丸，" + QUERY)
    row, = secret_entry.rows()
    assert row["factory_id"] == "F006" and capture.COUNTS["staged"] == 1
    for field in ("input_text", "student_output"):
        assert "香菇肉丸" in row[field]
        assert all(term not in row[field].casefold() for term in ("保密品种2号", "秘方甲", "pt00642", "product-42"))


@pytest.mark.parametrize("query,answer", [
    pytest.param("保密品种2号，" + QUERY, ANSWER, id="query-name"),
    pytest.param(QUERY, "保密品种2号，" + ANSWER, id="answer-name"),
    pytest.param("秘方甲，" + QUERY, ANSWER, id="query-alias"),
    pytest.param("查询 PT00642，" + QUERY, ANSWER, id="query-code"),
    pytest.param("查询 product-42，" + QUERY, ANSWER, id="query-id"),
    pytest.param(QUERY, "秘方甲，" + ANSWER, id="answer-alias"),
    pytest.param(QUERY, "PT00642，" + ANSWER, id="answer-code-upper"),
    pytest.param(QUERY, "pt00642，" + ANSWER, id="answer-code-lower"),
    pytest.param(QUERY, "product-42，" + ANSWER, id="answer-id"),
])
def test_secret_terms_block_capture(secret_entry, query, answer):
    secret_entry.answer = answer
    assert secret_entry.post(query).json()["answer"] == answer
    assert not secret_entry.rows()
    assert capture.COUNTS["protected"] == 1
    secret_entry.cur.execute("SELECT count(*) FROM smart_bi_student_daily")
    assert secret_entry.cur.fetchone() == (0,)


@pytest.mark.parametrize("query,answer", [
    ("查询 pt，" + QUERY, ANSWER),
    (QUERY, "PT，" + ANSWER),
], ids=["query", "answer"])
def test_raw_short_code(secret_entry, query, answer):
    secret_entry.cur.execute("UPDATE product_types SET code='PT'")
    secret_entry.answer = answer
    assert secret_entry.post(query).json()["answer"] == answer
    assert not secret_entry.rows()
    assert capture.COUNTS["protected"] == 1


def test_short_code_requires_raw_boundary(secret_entry):
    secret_entry.cur.execute("UPDATE product_types SET code='PT'")
    secret_entry.post("查询 APTX，" + QUERY)
    row, = secret_entry.rows()
    assert "APTX" in row["input_text"]


@pytest.mark.parametrize("variant", [
    "老卤 鸭脖王", "老卤·鸭脖王", "老卤\u200b鸭脖王", "ＰＴＸ",
    "老卤\u200c\u200d\u2060\ufeff鸭脖王", "老卤・-_/.★鸭脖王", "秘方乙", "product42",
], ids=["space", "dot", "zero-width", "wide-code", "invisible", "symbols", "alias", "id"])
def test_normalized_secret(secret_entry, variant):
    secret_entry.cur.execute("""
        UPDATE product_types SET name='老卤鸭脖王', code='PTX';
        UPDATE process_secret_policies SET aliases='["秘·方乙"]';
    """)
    secret_entry.answer = variant + "，" + ANSWER
    assert secret_entry.post().json()["answer"] == secret_entry.answer
    assert not secret_entry.rows()
    assert capture.COUNTS["protected"] == 1


def test_normalized_secret_in_query_from_other_factory(entry):
    entry.cur.execute("""
        INSERT INTO product_types VALUES ('other-id','F999','XYZ','Ｓtraße',NULL,NULL);
        INSERT INTO process_secret_policies VALUES ('F999','other-id',NULL);
    """)
    assert entry.post("查询 STRA-SSE，" + QUERY).json()["answer"] == ANSWER
    assert not entry.rows()
    assert capture.COUNTS["protected"] == 1


@pytest.mark.parametrize("name,aliases", [("牛腱", "[]"), ("鸭", None), ("398", '["鸭","１２３"]')])
def test_unnamed_secret(secret_entry, name, aliases):
    # The fixture already has a second, well-named product in this factory.
    secret_entry.cur.execute("INSERT INTO product_types VALUES ('other-id','F006','XYZ',%s,NULL,NULL)", (name,))
    secret_entry.cur.execute("INSERT INTO process_secret_policies VALUES ('F006','other-id',%s)", (aliases,))
    assert secret_entry.post().json()["answer"] == ANSWER
    assert not secret_entry.rows()
    assert capture.COUNTS["unnamed_secret"] == 1


@pytest.mark.parametrize("factory,aliases", [("F999", None), ("F006", '["专属别名"]')])
def test_unnamed_exclusion_is_local_and_accepts_alias(entry, factory, aliases):
    entry.cur.execute("INSERT INTO product_types VALUES ('other-id',%s,'XYZ','鸭',NULL,NULL)", (factory,))
    entry.cur.execute("INSERT INTO process_secret_policies VALUES (%s,'other-id',%s)", (factory, aliases))
    entry.post()
    assert len(entry.rows()) == 1
    assert capture.COUNTS["staged"] == 1


@pytest.mark.parametrize("case", [
    "off", "kill", "allowlist", "consent", "withdrawn", "qa", "probe", "account", "synthetic", "eval",
    "process_secret", "incomplete", "other_secret", "directory", "cross", "upload", "template", "tools", "missing", "short",
    "truncated", "oversize", "revoked", "total", "policy", "audit", "filter", "not27", "unsampled",
])
def test_no_stage(entry, monkeypatch, case):
    s = entry
    env = {"off": ("DISTILL_CAPTURE_ENABLED", "0"), "kill": ("SMARTBI_DISTILL_CAPTURE", "0"),
           "allowlist": ("DISTILL_CAPTURE_FACTORIES", "F007"), "account": ("DISTILL_CAPTURE_ACCOUNTS", "")}
    if case in env:
        monkeypatch.setenv(*env[case])
    sql = {
        "consent": "UPDATE training_consent SET consent_scope='private'",
        "withdrawn": "UPDATE training_consent SET withdrawn_at=now()",
        "qa": "UPDATE users SET username='QA-operator'",
        "probe": "UPDATE users SET username='probe'",
        "process_secret": "INSERT INTO factory_secrecy_settings VALUES ('F006','PROCESS_SECRET',true)",
        "incomplete": "INSERT INTO process_secret_policies VALUES ('F006','missing','[]')",
        "other_secret": """INSERT INTO process_secret_policies VALUES ('F999','pp','[]');
                         INSERT INTO product_types VALUES ('pp','F999','pp','虚构商行',NULL,NULL)""",
        "policy": "INSERT INTO factory_secrecy_settings VALUES ('F006','CUSTOMER_HELD',true)",
        "audit": "INSERT INTO factory_secrecy_settings VALUES ('F006','AI_SECRECY_AUDIT',true)",
        "filter": "UPDATE factory_secrecy_settings SET enabled=false",
        "total": "INSERT INTO smart_bi_student_total VALUES ((now() AT TIME ZONE 'Asia/Shanghai')::date,25)",
    }
    if case in sql:
        s.cur.execute(sql[case])
    if case in {"qa", "probe"}:
        monkeypatch.setenv("DISTILL_CAPTURE_ACCOUNTS", "QA-operator,probe")
    if case == "tools":
        s.tools = [{"type": "function"}]
    if case == "truncated":
        s.reason = "length"
    if case == "revoked":
        s.allow = False
    if case == "missing":
        monkeypatch.setattr(router, "_note_served", lambda *args: None)
    if case == "not27":
        # Inject a non-student response that the default-off chain normally excludes.
        monkeypatch.setattr(router, "_request_chain", lambda slot, level_chain: [router._LOCAL_PAIR])
    if case == "short":
        s.answer = ""
        # Exercise the capture guard with an empty answer. Otherwise off-mode
        # output validation exhausts the chain and raises busy before capture.
        monkeypatch.setattr(router, "_validate_output", lambda slot, content: None)
    if case == "oversize":
        s.answer = "超长回答。" * 600
    if case == "unsampled":
        while capture._sampled(capture._digest("F006", "chat:5:" + s.turn)):
            s.turn = str(uuid4())
    options = {"cross": {"factoryId": "F007"}, "upload": {"sheet_id": "9"},
               "template": {"template_code": "report"}, "directory": {"query": "目录客户如何跟进？"},
               "synthetic": {"query": "QATEST_请分析"}, "eval": {"headers": {"X-Eval": "1"}}}
    if case == "upload":
        async def owned(*args):
            return 9
        monkeypatch.setattr(chat, "_require_owned_upload_id", owned)
    s.post(**options.get(case, {}))
    assert s.calls == 1
    assert not s.rows()
    if case in {"process_secret", "policy", "audit", "filter"}:
        assert capture.COUNTS["policy"] == 1
    if case == "incomplete":
        assert capture.COUNTS["incomplete"] == 1
    if case == "other_secret":
        assert capture.COUNTS["protected"] == 1
    s.cur.execute("SELECT count(*) FROM smart_bi_student_daily")
    assert s.cur.fetchone() == (0,)


def test_sixth(entry):
    s = entry
    for index in range(6):
        s.post(QUERY + str(index), turn_id=s.sampled())
        assert len(s.rows()) == min(5, index + 1)
    assert s.calls == 6 and capture.COUNTS["cap"] == 1


def test_capture_failure_identical(entry, monkeypatch, caplog):
    s = entry
    monkeypatch.setattr(chat, "time", SimpleNamespace(time=lambda: 100))
    revision = uuid4()
    monkeypatch.setattr("tests.analysis_cache_fixtures.uuid4", lambda: revision)
    monkeypatch.delenv("DISTILL_CAPTURE_ENABLED")
    expected = s.post().content
    s.cache.values.clear()
    monkeypatch.setenv("DISTILL_CAPTURE_ENABLED", "1")

    def broken(*args):
        raise ValueError(QUERY)

    monkeypatch.setattr(capture, "desensitize_for_training", broken)
    assert s.post().content == expected
    assert s.calls == 2 and capture.COUNTS["error"] == 1 and not s.rows()
    assert QUERY not in caplog.text


@pytest.mark.parametrize("exc, message", [
    (router.LocalModelBusy("insights", ["local_busy"]), "AI 正忙，请稍后再试"),
    (router.LLMChainExhausted("insights", ["failed"]), "AI对话处理失败，请稍后重试"),
    (TimeoutError(), "AI对话处理失败，请稍后重试"),
    (None, "AI 服务暂时不可用，请联系管理员。"),
], ids=["busy", "exhausted", "timeout", "unconfigured"])
def test_stream_before_first_chunk(entry, monkeypatch, exc, message):
    if exc is None:
        monkeypatch.setattr(router, "_Q1_LOCAL_27B", [])
    else:
        async def fail(*args, **kwargs):
            raise exc
            yield
        monkeypatch.setattr(chat, "_stream_llm_response", fail)
    response = entry.post(stream=True, turn_id=None)
    done, = [json.loads(event.split("data: ", 1)[1]) for event in response.text.split("\n\n")
             if event.startswith("event: done")]
    assert done["success"] is False
    assert done["answer"] == done["error"] == message
    assert "暂无可分析的数据" not in response.text
    assert not entry.rows() and not entry.legacy


def test_direct_timeout(entry, monkeypatch):
    async def fail(self, text):
        raise TimeoutError()

    monkeypatch.setattr(chat.InsightGenerator, "generate_text_analysis", fail)
    body = entry.post().json()
    assert body["success"] is False
    assert body["answer"] == body["error"] == "AI对话处理失败，请稍后重试"
    assert not entry.rows() and not entry.legacy


@pytest.mark.parametrize("locale, expected", [
    ("en-US", "contact your administrator"),
    ("it-IT", "Contatta l’amministratore"),
])
def test_unconfigured_locale(entry, monkeypatch, locale, expected):
    monkeypatch.setattr(router, "_Q1_LOCAL_27B", [])
    response = entry.post(stream=True, turn_id=None, headers={"Accept-Language": locale})
    assert "event: error" in response.text and expected in response.text
    assert not entry.calls and not entry.rows()


def test_direct_no_data(entry):
    body = entry.post(query="", turn_id=None).json()
    assert body["success"] is True and "暂无可分析的数据" in body["answer"]
    assert not entry.calls and not entry.rows()


def test_stream_no_data(entry):
    response = entry.post(query="", stream=True, turn_id=None)
    done, = [json.loads(event.split("data: ", 1)[1]) for event in response.text.split("\n\n")
             if event.startswith("event: done")]
    assert done["success"] is True and "暂无可分析的数据" in done["answer"]
    assert not entry.calls and not entry.rows()


def test_stream(entry, monkeypatch):
    async def stream(*args, **kwargs):
        yield ANSWER
    monkeypatch.setattr(chat, "_stream_llm_response", stream)
    assert ANSWER in entry.post(stream=True, turn_id=None).text
    assert not entry.rows()


async def test_concurrent_reservations_and_expiry(entry, db):
    s = entry
    token = tenant_ctx.set_factory_id("F006")
    try:
        async def body():
            return {"query": QUERY}

        async def allowed(http):
            return True

        http = SimpleNamespace(state=SimpleNamespace(factory_id="F006", auth_method="jwt"),
                               headers={}, query_params={}, json=body)
        receipt = {"served_by": "/".join(PAIR), "student_final": "1"}
        await asyncio.gather(*(capture.capture(
            http, chat.GeneralAnalysisRequest(query=QUERY, turn_id=s.sampled()), receipt, ANSWER, 5, "sales", allowed
        ) for _ in range(9)))
        assert len(s.rows()) == 5 and capture.COUNTS["cap"] == 4
        s.cur.execute("SELECT used FROM smart_bi_student_total")
        assert s.cur.fetchall() == [(5,)]
        s.cur.execute("UPDATE smart_bi_student_candidates SET expires_at=now()-interval '1 second' "
                      "WHERE sample_id=(SELECT sample_id FROM smart_bi_student_candidates LIMIT 1)")
        s.cur.execute("SET ROLE smartbi_user; SET app.factory_id='F006'")
        assert len(s.rows()) == 4
        s.cur.execute("RESET ROLE")
        await capture.prune_expired(await db[1]())
        assert len(s.rows()) == 4
    finally:
        tenant_ctx.reset_factory_id(token)


def test_validation_fallback(entry, monkeypatch):
    monkeypatch.setenv("LLM_LOCAL_AURORA_27B_MODEL", AURORA[1])
    original = router._validate_output
    monkeypatch.setattr(router, "_validate_output",
                        lambda slot, content: "invalid" if entry.calls == 1 else original(slot, content))
    assert entry.post().json()["answer"] == ANSWER
    assert entry.calls == 2 and not entry.rows()


def test_sampling_and_text_only_browser_retry(entry, monkeypatch):
    assert sum(capture._sampled(i.to_bytes(32, "big")) for i in range(100)) == 5
    query = QUERY
    while not capture._sampled(capture._digest("F006", "chat:5:" + repr((None, query)))):
        monkeypatch.setenv("DISTILL_CAPTURE_HMAC_KEY", uuid4().hex)
    entry.post(query, turn_id=None)
    entry.cache.values.clear()
    entry.post(query, turn_id=None)
    assert entry.calls == 2 and len(entry.rows()) == 1
