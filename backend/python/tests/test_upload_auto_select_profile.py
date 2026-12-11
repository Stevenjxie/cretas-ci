"""WEIMEI-ASK-SRC-1208: 自动选表要把「表里有什么」交给决策模型, 拿不准时把候选表列给用户。

味美 12-08 线上: 「10月有哪些计划外生产？」回「无法确定哪张上传表能回答」(5337 有 9 行、22,709 kg)。
原因: 给决策模型的 state 只有表名和列名, 「计划外」只作为 5334 的一个计数列名出现, 真正列得出明细的
5337 里「计划外生产」只是「结论」列的一个取值, 模型看不到。

表结构取自 prod 上传 5334 / 5337 的真实列, 行数据为脱敏合成 (数字沿用 r3b/r4 的夹具: 计划 75 / 产出 55,
计划外 9 行合计 22709 kg)。决策模型用「只按它看到的内容判断」的替身, 不是真模型, 不验证模型本身。
"""
from __future__ import annotations

import json
import logging
import re
from collections import defaultdict

import pytest

import smartbi.api.chat as chat_mod
from smartbi.services import upload_auto_select
from smartbi.services.upload_auto_select import UploadCandidate, decide_upload, load_profiles
from tests.test_weimei_retest_r3b import PLAN_FIELDS, plan_rows
from tests.test_weimei_retest_r4 import (FakeConn, PLAN_DAY_FIELDS, _clean_agg_cache,  # noqa: F401
                                         _isolate_test_answer_cache, ask, ask_facts, plan_day_rows)

DAY, DETAIL, MACHINE = 5334, 5337, 5320
SECRET_PRODUCT = "秘制酱香肉"
CANDIDATES = [
    UploadCandidate(MACHINE, "机台开机停机", "机台.xlsx", 177,
                    ["日期", "实际开机", "实际开机分钟", "机台", "计划开机", "计划开机分钟", "停机分钟"]),
    UploadCandidate(DAY, "计划品项达成率_按日", "08a.xlsx", 27,
                    ["日期", "已产出计划品项数", "计划品项达成率", "计划外生产品项数", "备注", "原表计划品项数", "实产良品kg"]),
    UploadCandidate(DETAIL, "计划vs实产_品项", "07.xlsx", 12,
                    ["日期", "周", "产品编码", "结论", "计划产线", "计划内", "实产良品kg"]),
]
TABLES = {DAY: (plan_day_rows(), PLAN_DAY_FIELDS), DETAIL: (plan_rows(), PLAN_FIELDS)}
Q10, Q11 = "10月计划与实际差多少？", "10月有哪些计划外生产？"
NUMBER, DATE = re.compile(r"^-?[0-9]+(\.[0-9]+)?$"), re.compile(r"^[0-9]{4}-[0-9]{2}-[0-9]{2}")


def profile_rows(tables):
    """What the profile SQL returns for these tables (same grouping / typing rules, computed in Python)."""
    out = []
    for uid, (rows, _fields) in tables.items():
        cells = defaultdict(list)
        for row in rows:
            for col, value in row.items():
                if value is not None and str(value) != "":
                    cells[col].append(str(value))
        for col, values in cells.items():
            nums = [v for v in values if NUMBER.match(v)]
            dates = [v for v in values if DATE.match(v)]
            out.append({
                "upload_id": uid, "col": col, "n": len(values), "nd": len(set(values)),
                "num_n": len(nums), "num_min": min(map(float, nums), default=None),
                "num_max": max(map(float, nums), default=None), "date_n": len(dates),
                "date_min": min(dates, default=None), "date_max": max(dates, default=None),
                "sample": sorted(set(values))[:13],
            })
    return out


def fresh_candidates():
    return [UploadCandidate(c.upload_id, c.sheet_name, c.file_name, c.row_count, list(c.field_names))
            for c in CANDIDATES]


class Pg:
    def __init__(self, tables):
        self.tables, self.sql = tables, []

    async def fetch(self, sql, *args):
        self.sql.append(sql)
        assert "jsonb_each_text" in sql and args[0] == "FOOD_0000_001"
        assert "d.factory_id = $1" in sql and "u.factory_id = $1" in sql     # 租户条件走 smart_bi_dynamic_data 自己的列
        return profile_rows(self.tables)


async def profiled():
    cands = fresh_candidates()
    await load_profiles(Pg(TABLES), "FOOD_0000_001", cands)
    return cands


def evidence_model(needle):
    """Decision-model double: judges only from the state it receives, like the real one must.

    Values naming the needle (a table that can list the rows) -> confident pick. Only a column name naming it
    (a bare count) or nothing -> unsure, so ``none`` leads. A table with plan and output columns answers
    the plan-vs-actual question.
    """
    seen = []

    async def choose(messages, choices, *, name):
        assert name == "upload_table"
        context = json.loads(messages[-1]["content"])
        seen.append({"messages": messages, "choices": choices, "context": context})
        strong, weak = [], []
        for key, table in context["tables"].items():
            values = [v for item in table.get("values", {}).values() for v in item.get("values", [])]
            columns = " ".join(table["columns"])
            if any(needle in v for v in values) or (needle == "计划与实际" and table.get("plan_item_count_pair")):
                strong.append(key)
            elif needle.split("与")[0] in columns:
                weak.append(key)
        keys = [k for k, _ in choices]
        if len(strong) == 1:
            return {k: 0.9 if k == strong[0] else 0.02 for k in keys}
        return {k: 0.5 if k == "none" else (0.2 if k in weak else 0.01) for k in keys}

    choose.seen = seen
    return choose


@pytest.fixture(autouse=True)
def _fresh_profile_cache():
    upload_auto_select._PROFILE_CACHE.clear()
    yield
    upload_auto_select._PROFILE_CACHE.clear()


@pytest.fixture
def decision(monkeypatch):
    from common import llm_router

    def install(needle):
        model = evidence_model(needle)
        monkeypatch.setattr(llm_router, "call_decision_choice", model)
        return model
    return install


# ---------- 选表: 表里有什么要进 state, 不进选项描述 ----------

async def test_q11_picks_the_table_whose_values_hold_the_asked_rows(decision):
    model = decision("计划外")
    selection = await decide_upload(Q11, await profiled(), allow_numeric=True)
    assert selection.candidate is not None and selection.candidate.upload_id == DETAIL, selection
    table = next(t for t in model.seen[0]["context"]["tables"].values() if "计划vs实产" in t["table"])
    assert table["rows"] == 12 and "计划外生产" in table["values"]["结论"]["values"]
    assert table["values"]["实产良品kg"]["range"] == [100.0, 4708.0]
    assert table["values"]["日期"]["range"][0].startswith("2026-10")


async def test_state_values_never_enter_option_descriptions(decision):
    model = decision("计划外")
    await decide_upload(Q11, await profiled())
    for _key, description in model.seen[0]["choices"]:
        assert re.fullmatch(r"使用表 table_\d+|没有可确定的合适上传表", description), description


async def test_numeric_ranges_follow_price_permission(decision):
    model = decision("计划外")
    await decide_upload(Q11, await profiled(), allow_numeric=False)
    tables = model.seen[0]["context"]["tables"].values()
    assert all(col not in t.get("values", {}) for t in tables for col in ("实产良品kg", "已产出计划品项数"))
    detail = next(t for t in tables if "计划vs实产" in t["table"])
    assert "实产良品kg" not in detail["values"] and "计划外生产" in detail["values"]["结论"]["values"]


async def test_new_sample_values_go_through_the_egress_redaction():
    """The profile rides in the user message, so the egress choke point sees the sample values too."""
    from common.llm_redactor import redact_payload_for_egress

    cands = fresh_candidates()
    rows = plan_rows()
    rows[0] = {**rows[0], "计划产线": SECRET_PRODUCT, "结论": f"{SECRET_PRODUCT}13812345678"}
    await load_profiles(Pg({DETAIL: (rows, PLAN_FIELDS)}), "FOOD_0000_001", cands)
    sent = []

    async def capture(messages, choices, *, name):
        sent.extend(messages)
        return {k: 0.01 for k, _ in choices}

    from common import llm_router
    original = llm_router.call_decision_choice
    llm_router.call_decision_choice = capture
    try:
        await decide_upload(Q11, cands, allow_numeric=True)
    finally:
        llm_router.call_decision_choice = original
    assert SECRET_PRODUCT in sent[-1]["content"]          # 保密产品名由出站脱敏器按名单处理, 新增样例确实在外发内容里
    assert "13812345678" not in sent[-1]["content"]       # 电话本模块发送前就已脱敏
    redacted, _meta = redact_payload_for_egress({"model": "m", "messages": sent}, [SECRET_PRODUCT])
    text = json.dumps(redacted, ensure_ascii=False)
    assert SECRET_PRODUCT not in text and "13812345678" not in text, text


async def test_profile_failure_falls_back_to_names_only(decision, caplog):
    class Broken:
        async def fetch(self, *_args):
            raise RuntimeError("db down")

    model = decision("计划外")
    cands = fresh_candidates()
    with caplog.at_level(logging.WARNING):
        await load_profiles(Broken(), "FOOD_0000_001", cands)
    assert all(not c.profile for c in cands) and "profile load failed" in caplog.text
    await decide_upload(Q11, cands)
    assert all("values" not in t and "rows" in t for t in model.seen[0]["context"]["tables"].values())


# ---------- H / M1: 敏感列、金额列不外发 ----------

PEOPLE_FIELDS = [("日期", False, False, True), ("客户简称", False, True, False), ("联系人", False, True, False),
                 ("销售额文本", False, False, False), ("结论", True, False, False)]
PEOPLE_ROWS = [{"日期": "2026-10-01", "客户简称": "华润万家", "联系人": "张三丰", "销售额文本": "¥12,800",
                "结论": "计划外生产"},
               {"日期": "2026-10-02", "客户简称": "永辉超市", "联系人": "李四光", "销售额文本": "3.5万元",
                "结论": "按计划产出"}]


def people_candidate():
    return UploadCandidate(7001, "客户订单", "a.xlsx", 2, [f[0] for f in PEOPLE_FIELDS],
                           measure_names=("销售额文本",))


async def sent_prompt(allow_numeric):
    from common import llm_router

    cand = people_candidate()
    await load_profiles(Pg({7001: (PEOPLE_ROWS, PEOPLE_FIELDS)}), "FOOD_0000_001", [cand])
    sent = []

    async def capture(messages, choices, *, name):
        sent.append(json.dumps(messages, ensure_ascii=False))
        return {k: 0.01 for k, _ in choices}

    original = llm_router.call_decision_choice
    llm_router.call_decision_choice = capture
    try:
        await decide_upload("有哪些计划外生产？", [cand], allow_numeric=allow_numeric)
    finally:
        llm_router.call_decision_choice = original
    return cand, sent[0]


@pytest.mark.parametrize("allow_numeric", [False, True])
async def test_person_and_customer_columns_are_never_sent(allow_numeric):
    cand, prompt = await sent_prompt(allow_numeric)
    for original in ("华润万家", "永辉超市", "张三丰", "李四光"):
        assert original not in prompt
    assert "客户简称" not in cand.profile and "联系人" not in cand.profile      # 取值阶段就不留
    assert "计划外生产" in prompt                                                   # 非敏感列照常给


@pytest.mark.parametrize("allow_numeric", [False, True])
async def test_amount_text_column_values_are_never_sent(allow_numeric):
    _cand, prompt = await sent_prompt(allow_numeric)
    assert "12,800" not in prompt and "3.5万元" not in prompt


AMOUNT_FORMATS = ["¥12,800", "3.5万元", "1,234.50", "1.2千元", "3亿", "5美元", "RMB 100", "人民币100", "100k", "35.20"]


@pytest.mark.parametrize("value", AMOUNT_FORMATS)
async def test_every_amount_format_in_an_unflagged_text_column_is_withheld_without_price_permission(value):
    cand = UploadCandidate(7002, "t", "b.xlsx", 2, ["备注"], profile={"备注": {"kind": "text", "values": [value, "无"]}})
    state = upload_auto_select._table_state(cand, with_profile=True, allow_numeric=False)
    assert "values" not in state and value not in json.dumps(state, ensure_ascii=False)


async def test_mixed_column_with_a_dash_and_plain_numbers_is_withheld_without_price_permission():
    """「单价」夹「—」: 不是纯数值列 (num_n != n), 走文本分支, 纯数字不能当枚举值发出。"""
    rows = [{"单价": "—"}, {"单价": "35.2"}, {"单价": "41"}]
    cand = UploadCandidate(7003, "t", "c.xlsx", 3, ["单价"])
    await load_profiles(Pg({7003: (rows, [("单价", False, False, False)])}), "FOOD_0000_001", [cand])
    assert cand.profile["单价"]["kind"] == "text"                                   # 确实落在文本分支
    denied = upload_auto_select._table_state(cand, with_profile=True, allow_numeric=False)
    assert "values" not in denied and "35.2" not in json.dumps(denied)
    allowed = upload_auto_select._table_state(cand, with_profile=True, allow_numeric=True)
    assert "35.2" in allowed["values"]["单价"]["values"]


async def test_text_enum_values_pass_the_egress_scrubber_before_sending():
    cand = UploadCandidate(7004, "t", "d.xlsx", 2, ["备注"],
                           profile={"备注": {"kind": "text", "values": ["联系13812345678", "正常"]}})
    state = upload_auto_select._table_state(cand, with_profile=True, allow_numeric=True)
    assert "13812345678" not in json.dumps(state, ensure_ascii=False)


async def test_numeric_permission_defaults_to_denied(decision):
    model = decision("计划外")
    await decide_upload(Q11, await profiled())
    detail = next(t for t in model.seen[0]["context"]["tables"].values() if "计划vs实产" in t["table"])
    assert "实产良品kg" not in detail["values"]


# ---------- H: 表头名单补全 ----------

NEW_HEADERS = ["Client", "Vendor", "Operator", "Staff", "机长", "班长", "操作人", "制单人", "质检员",
               "司机", "所属公司", "收货单位", "对方单位", "客户简称", "单位简称", "对方简称", "供应商简称"]


@pytest.mark.parametrize("header", NEW_HEADERS)
async def test_person_and_party_headers_are_sensitive_and_never_profiled(header):
    from common.llm_redactor import sensitive_type_for_column

    assert sensitive_type_for_column(header), header
    rows = [{header: "张三"}, {header: "李四"}]
    cand = UploadCandidate(7005, "t", "e.xlsx", 2, [header])
    await load_profiles(Pg({7005: (rows, [(header, False, False, False)])}), "FOOD_0000_001", [cand])
    assert header not in cand.profile
    cand.profile = {header: {"kind": "text", "values": ["张三", "李四"]}}              # 即使概况被别处塞进来
    assert "values" not in upload_auto_select._table_state(cand, with_profile=True, allow_numeric=True)


# ---------- N1: 共享名单收窄, 本模块口径保持宽 ----------

@pytest.mark.parametrize("header", ["产品简称", "物料简称", "Name", "name"])
async def test_shared_redactor_list_does_not_flag_product_short_names_or_name(header):
    from common.llm_redactor import sensitive_type_for_column

    assert sensitive_type_for_column(header) is None, header


@pytest.mark.parametrize("header", ["产品简称", "物料简称", "Name", "name", "简称"])
async def test_this_module_still_never_sends_enum_values_for_wide_headers(header):
    rows = [{header: "鸡腿"}, {header: "鸡胸"}]
    cand = UploadCandidate(7006, "t", "f.xlsx", 2, [header])
    await load_profiles(Pg({7006: (rows, [(header, False, False, False)])}), "FOOD_0000_001", [cand])
    assert header not in cand.profile
    cand.profile = {header: {"kind": "text", "values": ["鸡腿", "鸡胸"]}}
    assert "values" not in upload_auto_select._table_state(cand, with_profile=True, allow_numeric=True)


# ---------- M3: 缓存 ----------

async def test_misclassified_measure_enums_and_permission_safe_cached_profile():
    rows = [
        {"结论": "按计划产出", "计划内": "是", "实产良品kg": "100", "价格文本": "单价123元", "客户简称": "秘密客户"},
        {"结论": "计划表缺这一周", "计划内": "是", "实产良品kg": "200", "价格文本": "单价456元", "客户简称": "另一客户"},
        {"结论": "计划了未生产", "计划内": "是", "实产良品kg": "300", "价格文本": "单价123元", "客户简称": "秘密客户"},
        {"结论": "计划外生产", "计划内": "否", "实产良品kg": "400", "价格文本": "单价456元", "客户简称": "另一客户"},
    ]
    columns = list(rows[0])
    def candidate(version):
        c = UploadCandidate(5337, "计划vs实产_品项", "07.xlsx", 4, columns,
                            measure_names=("结论", "计划内", "实产良品kg", "价格文本"))
        c.version = version
        return c
    pg = Pg({5337: (rows, [])})
    first, second = candidate((4, "v1")), candidate((4, "v1"))
    await load_profiles(pg, "FOOD_0000_001", [first])
    await load_profiles(pg, "FOOD_0000_001", [second])
    assert len(pg.sql) == 1
    denied = upload_auto_select._table_state(second, with_profile=True, allow_numeric=False)
    assert "计划外生产" in denied["values"]["结论"]["values"]
    assert set(denied["values"]["计划内"]["values"]) == {"是", "否"}
    assert all(c not in denied.get("values", {}) for c in ("实产良品kg", "价格文本", "客户简称"))
    assert "秘密客户" not in json.dumps(denied, ensure_ascii=False)
    allowed = upload_auto_select._table_state(first, with_profile=True, allow_numeric=True)
    assert allowed["values"]["实产良品kg"]["range"] == [100.0, 400.0]
    assert "实产良品kg" not in upload_auto_select._table_state(first, with_profile=True, allow_numeric=False)["values"]
    changed = candidate((4, "v2"))
    await load_profiles(pg, "FOOD_0000_001", [changed])
    assert len(pg.sql) == 2


async def test_measure_enum_digit_after_truncation_is_never_sent():
    rows = [{"备注": "甲" * 25 + "1"}, {"备注": "正常"}]
    cand = UploadCandidate(7010, "t", "f.xlsx", 2, ["备注"], measure_names=("备注",))
    await load_profiles(Pg({7010: (rows, [])}), "FOOD_0000_001", [cand])
    assert "values" not in upload_auto_select._table_state(cand, with_profile=True, allow_numeric=False)


async def test_profile_is_cached_per_upload_and_invalidated_by_a_new_version():
    pg = Pg(TABLES)
    cands = fresh_candidates()
    for c in cands:
        c.version = (c.row_count, "t1")
    await load_profiles(pg, "FOOD_0000_001", cands)
    again = fresh_candidates()
    for c in again:
        c.version = (c.row_count, "t1")
    await load_profiles(pg, "FOOD_0000_001", again)
    assert len(pg.sql) == 1 and again[2].profile == cands[2].profile                  # 数据没变: 不再查库
    changed = fresh_candidates()
    for c in changed:
        c.version = (c.row_count, "t2")                                                # 上传更新: 重新取
    await load_profiles(pg, "FOOD_0000_001", changed)
    assert len(pg.sql) == 2


async def test_cache_is_scoped_by_factory():
    pg = Pg(TABLES)
    c1 = fresh_candidates()
    await load_profiles(pg, "FOOD_0000_001", c1)
    assert upload_auto_select._profile_cache_get("OTHER", c1[2]) is None


# ---------- L: 解析失败要有 warning ----------

async def test_unparseable_profile_rows_are_counted_not_silently_skipped(caplog):
    class Bad:
        async def fetch(self, sql, *args):
            return [{"upload_id": DETAIL, "col": "结论", "n": "x", "nd": 1, "num_n": 0, "date_n": 0, "sample": []}]

    cands = fresh_candidates()
    with caplog.at_level(logging.WARNING):
        await load_profiles(Bad(), "FOOD_0000_001", cands)
    assert "unparseable" in caplog.text and "1 of 1" in caplog.text
    assert upload_auto_select._profile_cache_get("FOOD_0000_001", cands[2]) is None    # 不缓存残缺结果


# ---------- 观察点: 每个候选的分数和决定 ----------

async def test_decision_is_logged_with_every_score_and_no_row_values(decision, caplog):
    decision("计划外")
    with caplog.at_level(logging.INFO, logger=upload_auto_select.logger.name):
        await decide_upload(Q11, await profiled())
    lines = [r.getMessage() for r in caplog.records if r.getMessage().startswith("[upload_auto_select] ")]
    assert len(lines) == 1
    event = json.loads(lines[0].split(" ", 1)[1])
    assert event["decision"] == "upload_table" and event["picked"] == "table_3"
    assert set(event["scores"]) == {"table_1", "table_2", "table_3", "none"}
    assert event["scores"]["table_3"] == 0.9 and event["tables"] == {"table_1": MACHINE, "table_2": DAY, "table_3": DETAIL}
    assert "计划vs实产" not in lines[0] and "07.xlsx" not in lines[0]       # 表名 / 文件名不进日志
    assert "计划外生产" not in lines[0] and "4708" not in lines[0]


# ---------- 拿不准: 把候选表列给用户 ----------

@pytest.mark.parametrize("scores, reason, listed", [
    ({"table_1": 0.02, "table_2": 0.45, "table_3": 0.4, "none": 0.13}, "choose_upload",
     ("计划品项达成率_按日", "计划vs实产_品项")),
    ({"table_1": 0.01, "table_2": 0.1, "table_3": 0.1, "none": 0.79}, "no_matching_upload", ()),
])
async def test_close_call_lists_candidates_instead_of_giving_up(monkeypatch, scores, reason, listed):
    from common import llm_router

    async def choose(messages, choices, *, name):
        return scores

    monkeypatch.setattr(llm_router, "call_decision_choice", choose)
    selection = await decide_upload(Q11, fresh_candidates())
    assert selection.candidate is None and selection.reason == reason and selection.tables == listed


# ---------- 产品入口: 选对表后数字由现有计算链算出 ----------

async def pick_and_compute(monkeypatch, decision, question, needle, plan, runner=ask_facts, **options):
    model = decision(needle)

    async def fake_profiles(conn, factory_id, candidates):
        await load_profiles(Pg(TABLES), factory_id, candidates)

    monkeypatch.setattr(upload_auto_select, "load_profiles", fake_profiles)
    monkeypatch.setattr(upload_auto_select, "load_candidates", _candidates_stub)
    events, done, outcomes, _ = await runner(
        monkeypatch, question, TABLES, candidates=CANDIDATES,
        request_options={"auto_select_upload": True}, **({"plans": [plan]} | options))
    return model, events, done, outcomes


async def _candidates_stub(conn, factory_id):
    return fresh_candidates()


async def test_q11_end_to_end_lists_the_nine_unplanned_rows(monkeypatch, decision):
    plan = {"intent": "compute", "filters": [{"col": "结论", "op": "==", "value": "计划外生产"},
                                              {"col": "日期", "op": "==", "value": "2026-10"}]}
    model, events, done, outcomes = await pick_and_compute(monkeypatch, decision, Q11, "计划外", plan)
    assert any(e == "data_source" and d["uploadId"] == DETAIL and d["autoSelected"] for e, d in events), events
    assert done["success"] and done["uploadId"] == DETAIL and done["sourceScope"] == "automatic_upload"
    assert "无法确定哪张上传表" not in done["answer"]
    assert "共有 9 笔计划外生产" in done["answer"] and "良品合计 22,709.0 kg" in done["answer"]
    assert done["answer"].count(" kg") == 10                 # 9 行 + 合计, 逐行来自 5337 的数据


async def test_q10_end_to_end_plan_vs_actual_numbers(monkeypatch, decision):
    blocks = []
    model, events, done, _ = await pick_and_compute(
        monkeypatch, decision, Q10, "计划与实际", {"intent": "none"}, computed_blocks=blocks)
    assert any(e == "data_source" and d["uploadId"] == DAY and d["autoSelected"] for e, d in events), events
    assert done["success"] and done["uploadId"] == DAY
    machine, daily, detail = model.seen[0]["context"]["tables"].values()
    assert daily["plan_item_count_pair"] == {
        "planned": "原表计划品项数", "produced_within_plan": "已产出计划品项数",
    }
    assert "plan_item_count_pair" not in machine and "plan_item_count_pair" not in detail
    assert "| 75 | 55 | 20 | 73.33% | 9 |" in blocks[0]


async def test_negative_metric_in_neither_table_is_not_invented(monkeypatch, decision):
    plan = {"intent": "none"}
    model, events, done, outcomes = await pick_and_compute(
        monkeypatch, decision, "10月客诉率是多少？", "客诉", plan, runner=ask)
    assert not any(e == "data_source" for e, _ in events) and done["success"] is False
    assert done["incompleteReason"] == "no_matching_upload" and not outcomes
    assert not re.search(r"\d+(\.\d+)?%", done["answer"])


# 保留给静态检查: chat 入口用到的符号存在
assert chat_mod.GeneralAnalysisRequest and FakeConn
