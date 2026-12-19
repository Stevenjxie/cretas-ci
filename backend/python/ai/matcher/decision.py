"""第②层: 读概率决策 (decision-model 模式)。

2026-11-12: 配了加拿大出口(LLM_EGRESS_PROXY)+ OpenAI key 时, 细选先走 OpenAI Decisions
(gpt-6-luna, 原生全选项概率, `call_decision_choice`), 失败再回落下面第 2 步的读 logprobs 链;
没配时与原来完全一样, 只走阿里云 qwen 读 logprobs 链。粗选仍是 SLOT.DECISION 的短 JSON 生成。

两次快调用, 都走 SLOT.DECISION (2026-11-25 Steve 定: 阿里云只用 A、C 免费额度模型, 链见 llm_router._LOGPROB_ORDER):
  1. 粗选: 全目录 (代码｜名称) -> 最多 8 个候选 (短 JSON 生成; 目录是静态前缀, 吃隐式缓存)
  2. 细选: 候选 (粗选 + 向量补足, 最多 20 个) 编成字母 A-T, 前缀续写「答案：」,
     max_tokens=1, 读首 token 的 top_logprobs -> 每个候选一个概率

输出是**概率分布**, 不是一个答案: 置信够高才自动执行, 不够就把前几名交给第③层
(按钮澄清)。⛔ 拿不到概率时返回 None, 由编排器回落旧路径 —— 不猜「默认第一个」。

提示词起点是 2026-10-02 的离线评测 (scripts/jev-oss-eval/sim/mine_eval.py 的 Shortlist /
Chooser)。粗选 system 提示至今逐字相同; 之后线上加了最近对话 (#875) 和「以上都不是 /
需要先问清楚」出口 (#880), 评测脚本没有跟进, 两边已不再逐字一致。改这里要同步重跑评测。
"""
from __future__ import annotations

import asyncio
import json
import logging
import math
import os
from contextvars import ContextVar
import random
import re
import time
from enum import Enum
from dataclasses import dataclass, field
from typing import Any, Dict, List, Mapping, Optional, Union

from ai.legacy_exit_metrics import classify_exception, note_decision_failure

logger = logging.getLogger(__name__)


# ===== 第 1 层: 业务域 (意图蒸馏第③步 PR-4, 方案第 2 节) =====
# 先判这句话属于哪个 (或哪几个) 业务域, 再只把这些域的意图交给粗选 / 合并理解提示词。规则与兜底在 ai/intent_domain.py;
# 这里是决策层用的入口: 表读不了 ⇒ 不收窄 (宁可放宽), 不让识别因为业务域失败。
def domain_scope(query: str, visible: List[Dict[str, Any]], catalog_version: Optional[str],
                 contextual: bool = False):
    from ai import intent_domain
    try:
        table = intent_domain.get_table()
    except intent_domain.IntentDomainTableError as ex:
        logger.warning("intent domain table unavailable, not narrowing: %s", ex)
        table = None
    return intent_domain.scope(query, visible, table, catalog_version, contextual=contextual)


def intent_domain_of(code: Optional[str]) -> Dict[str, Optional[str]]:
    """决策层输出的业务域: 选中意图的主域 / 次域; 表外意图 (工厂自建) 两个都是 None。"""
    from ai import intent_domain
    if not code:
        return {"domain": None, "secondaryDomain": None}
    try:
        table = intent_domain.get_table()
    except intent_domain.IntentDomainTableError:
        return {"domain": None, "secondaryDomain": None}
    return {"domain": table.domain_of(code), "secondaryDomain": table.secondary_of(code)}


LETTERS = "ABCDEFGHIJKLMNOPQRST"

# 两个特殊出口 (2026-10-03): 没有它们时模型只能在候选里硬选一个 ——「先别入库」也得挑个功能,
# 这是曲解的主要来源。它们排在真实候选之后 (不参与打乱), 选项代码用 NONE / CLARIFY,
# 返回给调用方时换成不会与意图码撞名的键。
NONE_KEY = "__NONE__"
CLARIFY_KEY = "__CLARIFY__"
SPECIAL_OPTIONS = [
    {"intent_code": "NONE", "intent_name": "以上都不是",
     "description": "只问教程、定义或建议，明确不要办，或没有对应功能。询问具体业务对象的实际数据应选查询功能。"},
    {"intent_code": "CLARIFY", "intent_name": "需要先问清楚",
     "description": "要办的功能或指代仍不清楚，必须先问。明确要查什么且只缺可默认的筛选条件时，应选查询功能。"},
]
_SPECIAL_KEYS = {"NONE": NONE_KEY, "CLARIFY": CLARIFY_KEY}
# 第三批 (INTENT-DISTILL-20261111, 2026-11-14): Luna 判断题「这一轮是否必须先问」的概率, 和 Choice 分布放在同一个
# dict 里交给 orchestrator (不是选项, 不进按钮); 没问 / 没拿到就不出现这个键, orchestrator 照旧按 v1 规则。
ASK_KEY = "__ASK__"
ASK_UNAVAILABLE_KEY = "__ASK_UNAVAILABLE__"
NON_INTENT_KEYS = frozenset({NONE_KEY, CLARIFY_KEY, ASK_KEY, ASK_UNAVAILABLE_KEY})


def is_unique_choice_winner(winner: str, model_probs: Mapping[str, float]) -> bool:
    """Compare a present option against every other option, including abstentions."""
    return all(code == winner or p < model_probs[winner] for code, p in model_probs.items())


def log_luna_call(name: str, started: float, outcome: str) -> None:
    """每次 Luna 调用一行耗时 (只有调用名 / 毫秒 / 结果码, 没有原话), 用来量三次串行调用与总时限的关系。"""
    logger.info("luna_call name=%s ms=%d outcome=%s", name, int((time.monotonic() - started) * 1000), outcome)


class _PredicateStatus(Enum):
    BACKPRESSURE = "backpressure"


# 判断题说明 (保守档): 按史浩禾 300 题答案重校 (INTENT-DISTILL-20261111, 2026-11-19; 此前只按他前 39 题校, #1711 v3)。
# Steve 11-14 定: Steve 的答案是主金标 (激进档用), 史浩禾的是第二意见; 保守档 = 史浩禾口径 = 多问。
# 与 Steve 有争议的题 (两人答案不一致) 在金标里单列 status=disputed, 保守档仍按史浩禾的答案计分, 激进档不计分。
# 金标与逐题读数: tests/fixtures/ask_policy/ (gold300.json / s300_readings.json), 守门测试 test_ai_ask_policy_gold300.py。
# 规则里的例句都是改写过的, 没有照抄 300 题原话; 开发只用奇数题号, 偶数题号留作验证, 读数见该测试文件头。
# 改这里要重跑那份校准 (重新读判断题概率, 更新 s300_readings.json 的规则哈希), 否则 gold300 测试会红。
ASK_PREDICATE_NAME = "needs_clarification"
ASK_PREDICATE_RULES = (
    "判断食品厂业务系统这一轮是否必须先问用户一句才能办理（true=必须先问；false=可以直接办，或续接上一轮，或明确取消）。"
    "必须先问的情形："
    "①只有“弄一下/处理一下/整一下/搞一下/做一下”这类含糊动词，说不出要查看还是新建、修改、审批、提交；"
    "②用“这批/这个/那个/这家/这款/这张/那张/上次那单”指一个具体对象，而这句话和上文都没有说出是哪一个（批次号、编号、名称、哪一次、哪一款配方或产品）；"
    "③只说“最近的数据”“看看情况”，没说看什么：范围太宽，必须先问；"
    "④写操作（收货入库、盘盈、开票、审批、批准、退货、放行、建检查或单据）动作说得出，但要办哪一张、哪一批、多少数量、什么原因里有任何一项没给全；审批类没给单号也算没给全；"
    "⑤查询和录入/修改两种读法都说得通；"
    "⑥系统正在追问某个字段，这句话没有回答它，也没有换成别的事；"
    "⑦要看的范围系统算不了（比如按车间算利润），或者要算、要看的是某一次具体事件（某次召回、某次停线、某次投诉）却没说是哪一次，或者要导出、打印却没说是哪一份；"
    "⑧要改一个已有的设置（如排班、计划）却没说改成什么；"
    "⑨想反映使用问题、提意见，却没说是哪个功能哪里不好用。"
    "不用问，直接办："
    "只读查询，对象已经说清（给了编号或名称，或者是“今天/昨晚/本周/全部/各工序/某条产线/某个客户”这种具体范围），缺的只是条数、排序这类有默认值的条件（没说时间按最近7天）；"
    "上文能对上的续句、接着上一轮继续、翻页、换成另一个对象、纠正和明确的取消；"
    "问自己的信息、问怎么用、闲聊；"
    "说的是某台设备或某个报警现在什么情况，由系统先查再告诉用户。"
)

# 激进档 (少问, 默认档; Steve 2026-11-14: 金标以 Steve 自答 300 题为主): 能给合理默认就不问; 写操作动作与对象说得出
# 就交确认卡 (确认卡本身就是确认); 只有缺了无法默认的关键信息才问。保守档仍用上面的 ASK_PREDICATE_RULES。
# 档位与门槛见 ai/ask_policy.py; 读数见 Documents/Cretas意图蒸馏-20261111/steve300-calibrate-20261114.md。
ASK_PREDICATE_RULES_AGGRESSIVE = (
    "判断食品厂业务系统这一轮是否必须先问用户一句才能办理。只有下面几种情形是 true，其余一律 false："
    "①查看类的话用“这批/这个/这家/这款/那个/上次那单”指一个具体对象，却没有给编号、名字，也没有原料或产品名，上文也对不上——不知道查哪一个，必须先问（如“这批发到哪了”“这家报价多少”“看看这批检验结果”）。“这批+原料或产品名”（如“看下这批白砂糖”）不用问，列出这种东西的批次即可；"
    "②只有“弄一下/处理一下/搞一下/整一下/关一下”这类含糊动词，说不出要查看还是新建、修改、审批，上文也没有正在办的事；"
    "③查看和录入/修改两种读法都说得通（如“录下草莓酸奶下周要多少”）；"
    "④只有半句（如“快过期的”“上个月的”），上文没有能接上的事；"
    "⑤要导出、打印某份单据，却没说是哪一份或什么范围（如“把单子打出来”）。"
    "下面这些都是 false，不要因为细节没给全就问：只读查询说得出要看什么，没说的时间、范围、条数按默认办（最近7天、全部、同名的都列出），结果里写明默认；写操作（登记、录入、新建、审批、放行、冻结、入库、发货、退货、赔付、调整）说得出要做什么——缺的数量、批次、日期、人员由系统先出一张确认单让用户补全、核对，确认单本身就是确认，不另外先问；上文正在办一件事，这句是回答追问、改条件、纠正、换对象、翻页、接着办；问怎么用、反映问题、闲聊、取消。"
)


def ask_predicate_text(query: str, role: Optional[str], history: Optional[List[Dict[str, Any]]] = None) -> str:
    """判断题正文: 与粗选 / 合并理解同形 (身份行 + 最近对话/任务状态 + 用户说), 不带候选。"""
    return f"{role_line(role)}\n{history_block(history)}用户说：{query}"
INSTR = "用户这句话应该交给下面哪个系统功能来处理？"
STRICT_SYSTEM = "你是业务系统的请求分类器。只输出一个大写选项字母，不要换行、不要空格、不要任何其他字符。"
REQUEST_PURPOSE_RULES = (
    "先判断用户此刻想得到什么，再选功能；提到某功能不等于要求现在调用它。"
    "询问现有业务的事实、数量、状态、比较，或根据最近对话补充、纠正一个明确请求，"
    "属于当前业务请求；间接表达的真实查询也要理解，不要只因用了条件词就拒绝。"
    "只问界面位置、按钮怎么点、操作教程、应该找谁，或讨论尚未成立的条件、未来愿望、"
    "是否应该采取某个动作，不能改解成现在查询或更改业务数据。"
    "这类话选择 NONE（当前没有要调用的业务功能），意愿或指代仍不清楚则选 CLARIFY；"
    "不要擅自补出用户未表达的操作意愿。"
    "明确询问整个系统有什么功能可以选择使用帮助；它不是具体业务操作教程的替代答案。"
    "条件已经满足且明确要求现在办理，或上下文已确认要办理的请求，应选择对应业务功能。"
    "对当前业务请求，保留用户要处理的具体对象、动作和范围；"
    "不要把具体对象的数据查询扩大成全局总览，也不要把明确的登记或修改改解成查询已有记录。"
)

# 角色码 -> (称呼, 说明)。说明进提示词, 帮模型理解「同一句话不同人说意思不同」。
ROLE_LABELS: Dict[str, tuple] = {
    "operator": ("操作工", "车间操作工，文化程度一般，说话口语化、很短，常用语音输入"),
    "warehouse_worker": ("仓管员", "仓管员，年纪偏大，说话直接，常带数量和物料名"),
    "warehouse_manager": ("仓库主管", "仓库主管，关心库存、出入库和盘点"),
    "quality_inspector": ("质检员", "质检员，说话相对规范，会提批次号"),
    "quality_manager": ("质量主管", "质量主管，关心质检结果、不合格和整改"),
    "production_manager": ("生产主管", "生产主管/调度，关心进度、产能、人员、缺料"),
    "dispatcher": ("调度", "生产主管/调度，关心进度、产能、人员、缺料"),
    "workshop_supervisor": ("车间主任", "车间主任，关心本车间进度、人员和工序"),
    "factory_super_admin": ("厂长", "老板或厂长，关心经营数字、订单、发货、毛利"),
    "procurement_manager": ("采购员", "采购员，关心缺什么料、价格、供应商、下单"),
    "sales_manager": ("销售", "销售/发货员，关心订单、发货、客户"),
}


def role_line(role: Optional[str]) -> str:
    label, desc = ROLE_LABELS.get((role or "").strip(), (role or "员工", "工厂员工"))
    return f"用户身份：食品加工厂{label}（{desc}）"


_ORDER_OPTION_DESCRIPTIONS = {
    "PURCHASE_ORDER_PERIOD_SUMMARY": "按下单月份或日期范围汇总未税采购金额，可同时返回单数。仅查单数选采购订单查询。",
    "ORDER_LIST": "列出或计数销售订单，可限定下单日期区间或筛选状态。",
    "ORDER_STATUS": "查询一笔指定销售订单的当前状态。",
    "SHIPMENT_STATS": "汇总实际出货记录，按出货日期统计件数、数量或金额。",
    # B275-ZH-INTENT-R2-1202: 线上 LAB 回放中描述过短或与近邻意图边界不清的几项, 只补边界, 不含任何句式规则。
    # 注意: Choice 选项和兜底选项文本都截 intent_text()[:60] (含「名称：」前缀), 所以边界必须写在前 50 字内。
    "EFFICIENCY_COMPARISON": "跨时期或工人、班组对比效率，问有没有提升；单时段效率用效率报表。",
    "REPORT_EFFICIENCY": "某一时段（昨天、本周）的效率报表；跨时期对比用效率对比。",
    "SHIPMENT_CREATE": "新建发货单：登记客户、产品、数量；按订单确认发货用确认发货。",
    "SHIPMENT_CONFIRM_CREATE": "按销售订单确认发货并建发货单；说确认发货、按订单发货时选它。",
    "MATERIAL_BATCH_QUERY": "查原料或批次还剩多少；能定位就直接查询即可。",
}


def intent_text(row: Dict[str, Any]) -> str:
    kws = "、".join(_keywords(row)[:8])
    desc = " ".join(str(row.get("description") or "").split())[:80]
    if outline := _ORDER_OPTION_DESCRIPTIONS.get(row.get("intent_code")):
        desc = f"{outline} {desc}".strip()
    name = row.get("intent_name") or row.get("intent_code")
    return f"{name}：{desc}" + (f" 常见说法：{kws}" if kws else "")


def _keywords(row: Dict[str, Any]) -> List[str]:
    kw = row.get("keywords")
    if isinstance(kw, str):
        try:
            kw = json.loads(kw)
        except json.JSONDecodeError:
            kw = [kw]
    return [str(k) for k in kw] if isinstance(kw, list) else []


def _catalog_line(row: Dict[str, Any], n_keywords: int = 3) -> str:
    # 每行带前 3 个常见说法: 只看名称时「搞起酱鸭腿」找不到「开始工序」。
    # 2026-10-02 history 段离线实测 (未命中精确表的 1,645 次): 候选召回 65.3% -> 74.0%。
    line = f"{row['intent_code']}｜{row.get('intent_name') or ''}"
    if outline := _ORDER_OPTION_DESCRIPTIONS.get(row["intent_code"]):
        line += f"：{outline}"
    kws = _keywords(row)[:n_keywords]
    description = " ".join(str(row.get("description") or "").split())[:80]
    return line + (f"（{'、'.join(kws)}）" if kws else "") + (f"｜{description}" if description else "")


# 最近对话 (第 3b 步, 2026-10-03): 「好了」「就是六十箱」这种话离开上一句说不清。
# 只为消歧 —— 最多几轮、每轮截断, 与 Java 侧 SseStreamingService.recentTurns 的清洗同口径。
MAX_HISTORY_TURNS = 4
MAX_TURN_CHARS = 200
_SPEAKER = {"user": "用户", "assistant": "系统"}


# ===== 任务状态 (INTENT-DISTILL-20261111 第二批) =====
# 字段白名单写死, 与 Java TaskStateSummary.TOP_KEYS / TASK_KEYS 一致; 白名单外的字段一律丢掉, 不进提示词。
TASK_STATE_TOP_KEYS = frozenset({"tasks"})
TASK_STATE_TASK_KEYS = frozenset({"level", "intentCode", "params"})
TASK_STATE_ROLE = "task_state"
MAX_TASK_STATE_TASKS = 4
MAX_TASK_STATE_PARAMS = 8
MAX_TASK_STATE_VALUE_CHARS = 40
_TASK_INTENT = re.compile(r"^[A-Z][A-Z0-9_]{1,79}$")
_TASK_PARAM_KEY = re.compile(r"^[A-Za-z][A-Za-z0-9_]{0,39}$")


def sanitize_task_state(state: Any) -> List[Dict[str, Any]]:
    """按白名单重建任务列表; 结构不对的整层丢掉。返回 [] = 不带任务状态。"""
    if not isinstance(state, dict):
        return []
    tasks = state.get("tasks")
    if not isinstance(tasks, list):
        return []
    out: List[Dict[str, Any]] = []
    for task in tasks[:MAX_TASK_STATE_TASKS]:
        if not isinstance(task, dict):
            continue
        level, code, params = task.get("level"), task.get("intentCode"), task.get("params")
        if not isinstance(level, int) or isinstance(level, bool) or level < 0:
            continue
        if not isinstance(code, str) or not _TASK_INTENT.match(code):
            continue
        clean: Dict[str, Any] = {}
        for k, v in (params.items() if isinstance(params, dict) else []):
            if len(clean) >= MAX_TASK_STATE_PARAMS:
                break
            if not isinstance(k, str) or not _TASK_PARAM_KEY.match(k):
                continue
            if isinstance(v, bool):
                clean[k] = "是" if v else "否"
            elif isinstance(v, (int, float, str)):
                clean[k] = " ".join(str(v).split())[:MAX_TASK_STATE_VALUE_CHARS]
        out.append({"level": level, "intentCode": code, "params": clean})
    return out


def task_state_text(state: Any) -> str:
    """清洗后的任务状态 -> 提示词片段 (只有意图码、参数键值、层级); 没有任务时空串。"""
    tasks = sanitize_task_state(state)
    if not tasks:
        return ""
    lines = []
    for t in sorted(tasks, key=lambda x: x["level"]):
        where = "正在做" if t["level"] == 0 else f"被打断挂起（第{t['level']}层）"
        filled = "，".join(f"{k}={v}" for k, v in t["params"].items()) or "无"
        lines.append(f"{where}：{t['intentCode']}，已填 {filled}")
    return "任务状态（服务端记录，只用来判断这句话是不是在接着做某件事）：\n" + "\n".join(lines) + "\n"


def with_task_state(history: Optional[List[Dict[str, Any]]], state: Any) -> List[Dict[str, Any]]:
    """把任务状态作为一条特殊记录接在最近对话后面: 所有提示词都经 history_block, 不用改各处签名。"""
    turns = list(history or [])
    text = task_state_text(state)
    if text:
        turns.append({"role": TASK_STATE_ROLE, "content": text})
    return turns


def history_block(history: Optional[List[Dict[str, Any]]]) -> str:
    """最近对话 -> 提示词片段; 没有可用的轮次时返回空串 (提示词与不带上下文时逐字相同)。"""
    lines: List[str] = []
    state_text = ""
    for turn in history or []:
        if not isinstance(turn, dict):
            continue
        if turn.get("role") == TASK_STATE_ROLE:
            # 已在 with_task_state 里按白名单渲染过; 不占最近对话的轮数
            state_text = str(turn.get("content") or "")
            continue
        who = _SPEAKER.get(str(turn.get("role") or ""))
        text = " ".join(str(turn.get("content") or "").split())[:MAX_TURN_CHARS]
        if who and text:
            lines.append(f"{who}：{text}")
    lines = lines[-MAX_HISTORY_TURNS:]
    if not lines:
        return state_text
    return "最近对话（只用来理解下面这句话指的是什么）：\n" + "\n".join(lines) + "\n" + state_text


def build_shortlist_messages(query: str, role: Optional[str], visible: List[Dict[str, Any]],
                             size: int = 8, history: Optional[List[Dict[str, Any]]] = None) -> List[Dict[str, str]]:
    catalog = "\n".join(
        _catalog_line(r) for r in sorted(visible, key=lambda r: str(r.get("intent_code")))
    )
    system = ("你是食品加工厂业务系统的意图粗筛器。下面是全部意图目录（代码｜名称）：\n" + catalog +
              f'\n\n只输出 JSON：{{"candidates": ["代码1", "代码2", ...]}}，最多 {size} 个，按可能性从高到低；都不像就输出空数组。')
    return [{"role": "system", "content": system},
            {"role": "user", "content": f"{role_line(role)}\n{history_block(history)}用户说：{query}"}]


# SHORTLIST-LUNA-1215: 一道选项题最多放多少个意图 (Decisions API 实测上限在 247–265 之间, 留余量)
SHORTLIST_CHOICE_CHUNK = 200
SHORTLIST_CHOICE_INSTRUCTIONS = "你是食品加工厂业务系统的意图粗筛器。从选项里选出用户这句话最可能要办的功能。"


def parse_shortlist(raw: str, visible_codes: set, size: int = 8) -> Optional[List[str]]:
    txt = (raw or "").strip().strip("`")
    if txt[:4].lower() == "json":
        txt = txt[4:]
    try:
        obj = json.loads(txt.strip())
    except Exception:  # noqa: BLE001
        return None
    codes = obj.get("candidates") if isinstance(obj, dict) else None
    if not isinstance(codes, list):
        return None
    out: List[str] = []
    for c in codes:
        c = str(c)
        if c in visible_codes and c not in out:
            out.append(c)
    return out[:size]


def build_choice_messages(query: str, role: Optional[str], options: List[Dict[str, Any]],
                          history: Optional[List[Dict[str, Any]]] = None) -> List[Dict[str, Any]]:
    letters = LETTERS[: len(options)]
    opts = "\n".join(f"{L}. {r['intent_code']}：{intent_text(r)[:60]}" for L, r in zip(letters, options))
    user = f"{role_line(role)}\n{history_block(history)}用户说：{query}\n\n问题：{INSTR}\n选项：\n{opts}\n\n只输出一个选项字母。"
    return [{"role": "system", "content": STRICT_SYSTEM},
            {"role": "user", "content": user},
            {"role": "assistant", "content": "答案：", "partial": True}]


def letter_probs(body: Dict[str, Any], n_options: int) -> Optional[Dict[str, float]]:
    """首 token 的 top_logprobs -> {字母: 归一化概率}。拿不到任何选项字母 -> None。"""
    letters = LETTERS[:n_options]
    try:
        ch = (body.get("choices") or [{}])[0]
        content = ((ch.get("logprobs") or {}).get("content")) or []
        top = (content[0].get("top_logprobs") or []) if content else []
    except Exception:  # noqa: BLE001
        return None
    agg: Dict[str, float] = {}
    for t in top:
        L = str(t.get("token", "")).strip().upper()
        if len(L) == 1 and L in letters:
            agg[L] = agg.get(L, 0.0) + math.exp(float(t["logprob"]))
    z = sum(agg.values())
    if not agg or z <= 0:
        return None
    return {L: p / z for L, p in agg.items()}


@dataclass
class Decision:
    ranked: List[tuple] = field(default_factory=list)  # [(intent_code, prob)] 降序
    shortlist_ok: bool = False
    n_options: int = 0
    shortlist_ms: int = 0
    choose_ms: int = 0


class RequestPurpose(str, Enum):
    CURRENT = "CURRENT"
    CONSULTATION = "CONSULTATION"
    SOCIAL = "SOCIAL"
    INFORMATION_ONLY = "INFORMATION_ONLY"
    UNRESOLVED = "UNRESOLVED"


PURPOSE_LABEL_ALIASES = {"CLARIFY": "UNRESOLVED", "NEED_CLARIFY": "UNRESOLVED"}
PURPOSE_PARSE = ContextVar("purpose_parse", default="fail")
PURPOSE_SOURCE = ContextVar("purpose_source", default="none")
LUNA_TIMEOUT_DEFAULT_S = 3.0
LUNA_TIMEOUT_MAX_S = 10.0   # 配错 (比如多打一个 0) 也不会让一次 Luna 调用吃掉 Java 侧 35s 的大半
CALL_BUDGET: ContextVar[Optional[float]] = ContextVar("decision_call_budget", default=None)
PURPOSE_MIN_GENERATIVE_S = 0.3  # 选择题把整步预算用得只剩这么点时, 不再开生成链 (它来不及答)

PURPOSE_OPTIONS = (
    "CURRENT=请求查询现有业务事实/状态或实际办理操作，含委婉请求和已明确要办但缺参数的情况；"
    "CONSULTATION=要方法、建议、知识、解释原因或分析趋势，不是查询一个现有指标或要求执行操作；"
    "SOCIAL=只寒暄、致谢或道别；"
    "INFORMATION_ONLY=只是陈述、否定或告知已发生的事，没有提出咨询或办理请求；"
    "UNRESOLVED=无法判断要什么或指代不明。"
)

@dataclass(frozen=True)
class WriteRequest:
    intent_code: Optional[str]


def _write_purpose_options(write_options: Optional[Dict[str, str]]) -> str:
    if write_options is None:
        return ""
    catalog = "\n".join(f"{code}｜{name}" for code, name in write_options.items())
    return (
        "\n此入口只读。若用户实际要求新建、修改、删除、确认等业务变更，purpose=WRITE_REQUEST，"
        "即使还缺对象或参数。若只是问如何办理、查询已有数据、改变查询条件或明确取消，不选 WRITE_REQUEST。"
        "仅对 WRITE_REQUEST 增加 write_intent_code 字段，有确切对应的写操作才从下表取代码，否则填 null。"
        "下表仅供识别请求，不是可执行选项。\n" + catalog
    )


def _write_request(value: dict, write_options: Optional[Dict[str, str]]) -> Optional[WriteRequest]:
    if write_options is None or value.get("purpose") != "WRITE_REQUEST":
        return None
    code = value.get("write_intent_code")
    return WriteRequest(code if isinstance(code, str) and code in write_options else None)


_JSON_FENCE = re.compile(r"\A\s*```(?:json)?\s*\n?(.*?)\n?\s*```\s*\Z", re.DOTALL | re.IGNORECASE)


def _unfenced(content: str) -> str:
    """输出格式容错, 不碰句意: 整段被一层 markdown 代码围栏包住时取里面的 JSON。
    AI-REPORT-MODEL-UNAVAIL-1202 47 实测: B qwen4-max 带写操作目录时回 '```json\\n{"purpose": "CURRENT"}\\n```'。"""
    match = _JSON_FENCE.match(content or "")
    return match.group(1) if match else content


def parse_request_purpose(content: str, write_options: Optional[Dict[str, str]] = None
                          ) -> Optional[Union[RequestPurpose, WriteRequest]]:
    PURPOSE_PARSE.set("fail")
    try:
        value = json.loads(_unfenced(content))
        if not isinstance(value, dict):
            return None
        if set(value) <= {"purpose", "write_intent_code"}:
            write = _write_request(value, write_options)
            if write is not None:
                PURPOSE_PARSE.set("strict")
                return write
        keys = set(value)
        if write_options is not None and value.get("write_intent_code", "absent") is None:
            # 带写操作目录的轮次, 非写请求附带 "write_intent_code": null 与只有 purpose 等价; 其余多余字段照旧无效。
            keys.discard("write_intent_code")
        if keys != {"purpose"} or not isinstance(value.get("purpose"), str):
            return None
        label = value["purpose"]
        if os.getenv("REQUEST_PURPOSE_LABEL_ALIAS_ENABLED", "true").strip().lower() not in ("0", "false", "no", "off"):
            alias = PURPOSE_LABEL_ALIASES.get(label.strip().upper())
            if alias is not None:
                PURPOSE_PARSE.set("alias")
                return RequestPurpose(alias)
        result = RequestPurpose(label)
        PURPOSE_PARSE.set("strict")
        return result
    except (ValueError, TypeError):
        return None


def build_purpose_messages(query: str, role: Optional[str],
                           history: Optional[List[Dict[str, Any]]] = None,
                           write_options: Optional[Dict[str, str]] = None) -> List[Dict[str, str]]:
    system = ("判断用户当前的交际目的，不选业务功能，也不判定操作权限。" + REQUEST_PURPOSE_RULES +
              "礼貌、委婉和间接表达的实际办理请求仍是 CURRENT；已经确定办理意愿但缺少业务参数也仍是 CURRENT。"
              "只有对象和事情都清楚，且只是讲述已完成的事或致谢，才不是再次办理。"
              "简短状态回复若没有可用上文、无法判断在说哪件事，属于 UNRESOLVED，不能认定为单纯汇报。"
              "只输出 JSON，默认只有 purpose 字段：" + PURPOSE_OPTIONS + _write_purpose_options(write_options) +
              "只允许使用上述列出的目的值，需要澄清时使用 UNRESOLVED。")
    return [{"role":"system", "content":system},
            {"role":"user", "content":f"{role_line(role)}\n{history_block(history)}用户说：{query}"}]


# ===== 合并理解 (INTENT-DISTILL E, 2026-11-11) =====
# 「请求目的 / 候选粗选 / 对话动作 / 参数理解 / 是否要先问」原来是 2-3 次分开的生成调用
# (目的 ‖ 粗选, 之后再选), 合成一次结构化输出。⛔ 输出只是候选: 权限过滤、读写判定、
# 参数落地校验仍在 Java 侧照旧执行; 这里给出的参数只带原话证据, 不替 Java 绑定。
DIALOGUE_ACTS = ("NEW_TASK", "CHANGE_PARAM", "PAGE", "CANCEL", "NEED_CLARIFY")
PARAM_SOURCES = ("explicit_turn", "confirmed", "default")
UNDERSTAND_RULES = (
    "对话动作：NEW_TASK=开始新任务或换了目标；CHANGE_PARAM=沿用上一轮任务，只改条件/口径/对象，"
    "或回答系统正在追问的字段；PAGE=对上一轮结果翻页；CANCEL=放弃当前任务（算了/不查了/先别弄）；"
    "NEED_CLARIFY=必须先问用户才能办。"
    "需要先问的情形：只有含糊动词（弄/处理/整/搞/安排），说不出是查看还是新建、修改、审批，"
    "而这个对象既有查询功能又有改数据的功能；两个以上含义不同的功能都说得通且上文排除不了；"
    "用「这个/那批/这单」指代对象但上文对不上；系统正在追问某个字段，这句话却没有给出它；"
    "说法命中易混口径且没有限定词能分开。"
    "不需要问的情形：功能确定，缺的只是有默认值的条件（时间范围、条数、排序、页码），直接办；"
    "上文能对上的续句，按上一轮任务续接：CHANGE_PARAM 和 PAGE 的 target 就是上一轮在办的那个功能，"
    "翻页、改页码、改每页条数由系统换算，不需要目录里有翻页功能，也不要因此去问。"
    "动词决定读写方向：查询类与新建/修改/删除/确认类差一两个字意图就完全不同，不要替用户补出没说的操作意愿。"
)


def build_understand_messages(query: str, role: Optional[str], visible: List[Dict[str, Any]],
                              size: int = 8, history: Optional[List[Dict[str, Any]]] = None,
                              write_options: Optional[Dict[str, str]] = None) -> List[Dict[str, str]]:
    """一次调用的提示词。目录放 system 最前面 (与粗选同一份静态前缀, 吃隐式缓存), 规则随后。"""
    catalog = "\n".join(
        _catalog_line(r) for r in sorted(visible, key=lambda r: str(r.get("intent_code")))
    )
    system = (
        "你是食品加工厂业务系统的对话理解器。下面是全部意图目录（代码｜名称）：\n" + catalog + "\n\n"
        + REQUEST_PURPOSE_RULES
        + "purpose：" + PURPOSE_OPTIONS
        + UNDERSTAND_RULES
        + "只输出一个 JSON 对象，字段："
          '"purpose"；"dialogue_act"（' + "/".join(DIALOGUE_ACTS) + '）；'
          f'"candidates"（目录里的代码，最多 {size} 个，按可能性从高到低，都不像就给空数组）；'
          '"target"（最应该交给的代码，CANCEL 或拿不准时给 null）；'
          '"confidence"（0 到 1，你对 target 就是用户要的功能有多大把握）；'
          '"alternatives"（除 target 外同样说得通、含义不同的代码，没有就给空数组）；'
          '"clarify_probability"（0 到 1，这一轮必须先问用户才能办的可能性）；'
          '"clarify_reason"（一句话，不需要问就给空串）；'
          '"parameters"（数组，每项 {"name":条件名,"value":值,"source":"explicit_turn|confirmed|default",'
          '"evidence":本轮原话里对应的原文片段，source 不是 explicit_turn 时给空串}；'
          "explicit_turn=这句话明确说了，confirmed=沿用上文已确认的值，default=用户没说、按默认值；"
          "只列这句话或上文真的涉及的条件，不要编造）。"
        + _write_purpose_options(write_options)
    )
    return [{"role": "system", "content": system},
            {"role": "user", "content": f"{role_line(role)}\n{history_block(history)}用户说：{query}"}]


@dataclass
class Understanding:
    purpose: "RequestPurpose"
    act: str
    candidates: List[str]
    target: Optional[str]
    confidence: float
    alternatives: List[str]
    clarify_probability: float
    clarify_reason: str
    parameters: List[Dict[str, str]]
    write_request: Optional[WriteRequest] = None


def _unit(v: Any) -> Optional[float]:
    if isinstance(v, bool) or not isinstance(v, (int, float)) or not math.isfinite(float(v)):
        return None
    return float(v) if 0.0 <= float(v) <= 1.0 else None


def parse_understanding(raw: str, visible_codes: set, size: int = 8,
                        write_options: Optional[Dict[str, str]] = None) -> Optional[Understanding]:
    """严格解析: 字段缺失 / 类型不对 / 概率越界 -> None (调用方按「拿不到」处理, 不猜)。

    目录外的代码直接丢掉 (不让模型凭空造一个意图码); 证据不在原话里的参数由 Java 落地校验处理,
    这里只做形状检查。
    """
    txt = (raw or "").strip().strip("`")
    if txt[:4].lower() == "json":
        txt = txt[4:]
    try:
        obj = json.loads(txt.strip())
    except Exception:  # noqa: BLE001
        return None
    if not isinstance(obj, dict):
        return None
    write = _write_request(obj, write_options)
    try:
        purpose = RequestPurpose(obj.get("purpose")) if write is None else RequestPurpose.CURRENT
    except (ValueError, TypeError):
        return None
    act = obj.get("dialogue_act")
    conf, p_clarify = _unit(obj.get("confidence")), _unit(obj.get("clarify_probability"))
    cands, alts, params = obj.get("candidates"), obj.get("alternatives", []), obj.get("parameters", [])
    if act not in DIALOGUE_ACTS or conf is None or p_clarify is None:
        return None
    if not isinstance(cands, list) or not isinstance(alts, list) or not isinstance(params, list):
        return None
    target = obj.get("target")
    target = str(target) if target not in (None, "") else None
    if target is not None and target not in visible_codes:
        target = None
    out: List[str] = []
    for c in ([target] if target else []) + [str(x) for x in cands]:
        if c in visible_codes and c not in out:
            out.append(c)
    clean_params: List[Dict[str, str]] = []
    for p in params:
        if not isinstance(p, dict) or not p.get("name"):
            continue
        src = p.get("source") if p.get("source") in PARAM_SOURCES else None
        if src is None:
            continue
        clean_params.append({"name": str(p["name"])[:40], "value": str(p.get("value", ""))[:80], "source": src,
                             "evidence": str(p.get("evidence") or "")[:80]})
    return Understanding(
        purpose=purpose, act=act, candidates=out[:size], target=target, confidence=conf,
        alternatives=[str(a) for a in alts if str(a) in visible_codes and str(a) != target][:size],
        clarify_probability=p_clarify, clarify_reason=str(obj.get("clarify_reason") or "")[:120],
        parameters=clean_params[:12], write_request=write,
    )


class DecisionMatcher:
    def __init__(self, timeout_s: float = 6.0, k: int = 20, shortlist_size: int = 8):
        self.timeout_s = timeout_s
        self.k = min(k, len(LETTERS))
        self.shortlist_size = shortlist_size

    def luna_timeout_s(self) -> float:
        """Luna 选意图 / 判先问 单次最多等多久。

        没配 AI_DECISION_LUNA_TIMEOUT_S (或配了坏值: 非数字 / ≤0 / nan / inf) ⇒ 原样 min(3.0, timeout_s/2)。
        配了 ⇒ 就用配的值 (封顶 LUNA_TIMEOUT_MAX_S), 不再受 timeout_s/2 限制: 那个「留一半给回落链」的上限
        并不真的约束回落链 (回落链用自己的 AI_DECISION_FALLBACK_*_TIMEOUT_S), 留着它就得连带把
        AI_DECISION_TIMEOUT_S 调大, 生成链和目的一步的预算也跟着变长。每次调用现读, 改环境变量后重启生效。
        """
        default = min(LUNA_TIMEOUT_DEFAULT_S, self.timeout_s / 2)
        raw = os.environ.get("AI_DECISION_LUNA_TIMEOUT_S", "").strip()
        if not raw:
            return default
        try:
            value = float(raw)
        except ValueError:
            return default
        if not math.isfinite(value) or value <= 0:
            return default
        return min(value, LUNA_TIMEOUT_MAX_S)

    async def _call(self, payload: Dict[str, Any], body_validator=None, content_validator=None,
                    *, free_logprobs_only: bool = False) -> Dict[str, Any]:
        from common.llm_metrics import llm_caller_context  # type: ignore
        from common.llm_redactor import utterance_egress  # type: ignore
        from common.llm_router import SLOT, call_chain  # type: ignore

        # 按原话识别意图: 外发只抹号码, 不认公司名人名 (与 Java LlmEgressGuard.utterance 一致)
        # CALL_BUDGET: 调用方这一步还剩多少时间 (目的这一步的截止时间); 没设 = 整份 timeout_s。
        # 走上下文变量而不是新参数: 测试和别处替换 _call 的桩签名都不用动。
        left = CALL_BUDGET.get()
        budget = self.timeout_s if left is None else min(self.timeout_s, left)
        with llm_caller_context("ai_decision"), utterance_egress():
            return await call_chain(SLOT.DECISION, payload, timeout=budget,
                                    total_timeout=budget, body_validator=body_validator,
                                    content_validator=content_validator,
                                    free_decision_logprobs_only=free_logprobs_only)

    async def _choose_native(self, messages: List[Dict[str, Any]], letters: str,
                             opts: List[Dict[str, Any]]) -> Optional[Dict[str, float]]:
        """Decisions API 的原生选项概率 {字母: 概率}; 任何失败 -> None (由调用方回落读 logprobs 链)。"""
        from common.llm_metrics import llm_caller_context  # type: ignore
        from common.llm_decision_guard import record_decision_outcome
        from common.llm_redactor import utterance_egress  # type: ignore
        from common.llm_router import call_decision_choice, decision_choice_enabled  # type: ignore

        if not decision_choice_enabled():
            record_decision_outcome("decision_choice", "not_configured")
            return None  # 没有加拿大出口 / 没有 key: 就是线上原来的阿里云 qwen 读概率链, 不白等一跳

        # 选项说明与 E 线评测同形 (意图码：完整说明); 单次上限留出一半预算给回落链 (Luna 实测中位 0.37s)
        choices = [(L, f"{r['intent_code']}：{intent_text(r)}") for L, r in zip(letters, opts)]
        from ai import legacy_exit_metrics as exit_metrics  # 只计数 (INTENT-DISTILL-20261111)

        exit_metrics.record_luna_request()
        started = time.monotonic()
        try:
            with llm_caller_context("ai_decision"), utterance_egress():
                dist = await call_decision_choice(messages, choices, name="intent",
                                                  timeout=self.luna_timeout_s())
            log_luna_call("choice", started, "ok" if dist is not None else "no_probs")
        except Exception as ex:  # noqa: BLE001
            reason = exit_metrics.classify_exception(ex)
            log_luna_call("choice", started, reason)
            if reason not in ("busy", "cb_open"):
                logger.warning("decision native choice unavailable, falling back to logprobs: %s", str(ex)[:300])
            exit_metrics.set_luna_failure_reason(reason)
            return None
        if dist is None:
            exit_metrics.set_luna_failure_reason("no_probs")
        return dist

    async def ask_probability(self, query: str, role: Optional[str],
                              history: Optional[List[Dict[str, Any]]] = None,
                              rules: Optional[str] = None) -> Optional[float | _PredicateStatus]:
        """返回实测概率，准入拒绝和连接池等待超时单独标记，其余不可用情况保持 v1 规则。"""
        from ai import legacy_exit_metrics as exit_metrics
        from common.llm_metrics import llm_caller_context  # type: ignore
        from common.llm_decision_guard import record_decision_outcome
        from common.llm_redactor import utterance_egress  # type: ignore
        from common.llm_router import call_decision_predicate, decision_choice_enabled  # type: ignore

        if not decision_choice_enabled():
            record_decision_outcome("decision_predicate", "not_configured")
            return None
        started = time.monotonic()
        try:
            with llm_caller_context("ai_decision"), utterance_egress():
                p_ask = await call_decision_predicate(rules or ASK_PREDICATE_RULES,
                                                      ask_predicate_text(query, role, history),
                                                      name=ASK_PREDICATE_NAME, timeout=self.luna_timeout_s())
            log_luna_call("ask", started, "ok" if p_ask is not None else "no_probs")
            return p_ask
        except Exception as ex:  # noqa: BLE001
            reason = exit_metrics.classify_exception(ex)
            log_luna_call("ask", started, reason)
            if reason not in ("busy", "cb_open"):
                logger.warning("decision ask predicate unavailable: %s", str(ex)[:300])
            if reason in ("busy", "pool_timeout"):
                return _PredicateStatus.BACKPRESSURE
            return None

    async def request_purpose(self, query: str, role: Optional[str],
                              history: Optional[List[Dict[str, Any]]] = None,
                              write_options: Optional[Dict[str, str]] = None
                              ) -> Optional[Union[RequestPurpose, WriteRequest]]:
        """Generated semantic disposition, never an invented probability or permission grant.

        The function chooser owns reads and its explicit no-action decision.
        This independent signal can restrict writes and protect no-signal fallback.
        """
        PURPOSE_PARSE.set("fail")
        PURPOSE_SOURCE.set("none")
        def valid(content):
            return None if parse_request_purpose(content, write_options) is not None else "bad_request_purpose_json"
        from common.llm_router import REQUEST_PURPOSE_CALL, decision_choice_available  # type: ignore
        # AI-DECISION-HOTFIX3-1130: 目的先当选择题问 (取最大概率的目的); 生产上 DECISION 链生成目的 JSON 全报
        # bad_request_purpose_json。顺序: Luna (此刻能用时) → 工作空间决策模型 ①B → ②C → 下面的生成链。
        # PURPOSE-CHOICE-1214: 以前 Luna 能用时这一步直接跳过 (只问工作空间, 而工作空间又以 Luna 不能用为前提),
        # 目的只能靠生成链; 生成链上的免费模型额度用完时目的就是 UNAVAILABLE, Luna 自己从没被问过这道题。
        # 带写操作目录的轮次: Luna 能用就同样先问选择题 (两道: 目的, 再选写操作); 否则维持原顺序, 先生成链后选择题。
        from common.stage_decision import requested
        stage = requested()
        choice_first = stage or write_options is None or decision_choice_available()
        write_choice_failed = False
        # 选择题在前时整步共用一个截止时间 (= 一次决策调用的预算 timeout_s): 选择题用掉多少, 生成链只拿剩下的。
        # 不然最坏是 Luna 2s + 工作空间 2s + 生成链 6s = 10s, 写轮 14s (复审 r378 P1)。
        deadline = time.monotonic() + self.timeout_s if choice_first else None
        if choice_first:
            purpose = await self._request_purpose_workspace(query, role, history, write_options, deadline=deadline)
            if purpose is not None:
                PURPOSE_PARSE.set("strict")
                if PURPOSE_SOURCE.get() == "none":
                    PURPOSE_SOURCE.set("workspace")
                return purpose
            if stage:
                return None  # No unreserved generative fallback on stage.
            write_choice_failed = PURPOSE_PARSE.get() == "write_choice_fail"
            PURPOSE_PARSE.set("fail")
        payload = {"messages": build_purpose_messages(query, role, history, write_options),
                   "max_tokens": 64 if write_options is not None else 32}
        failure = None
        try:
            remaining = None if deadline is None else deadline - time.monotonic()
            if remaining is not None and remaining < PURPOSE_MIN_GENERATIVE_S:
                raise TimeoutError("purpose deadline spent before the generative chain")
            token = CALL_BUDGET.set(remaining)
            purpose_token = REQUEST_PURPOSE_CALL.set(True)
            try:
                body=await self._call(payload,content_validator=valid)
            finally:
                REQUEST_PURPOSE_CALL.reset(purpose_token)
                CALL_BUDGET.reset(token)
            content=((body.get("choices") or [{}])[0].get("message") or {}).get("content") or ""
            parsed = parse_request_purpose(content, write_options)
            if parsed is not None:
                PURPOSE_SOURCE.set("generative")
                return parsed
        except Exception as ex:  # noqa: BLE001
            PURPOSE_PARSE.set("fail")
            note_decision_failure(ex)
            failure = ex
        if write_options is not None and not choice_first:
            purpose = await self._request_purpose_workspace(query, role, history, write_options)
            if isinstance(purpose, (RequestPurpose, WriteRequest)):
                PURPOSE_PARSE.set("workspace_fallback")
                PURPOSE_SOURCE.set("workspace_decision_fallback")  # 这条路只在 Luna 不能用时走到, 标记保持原样
                logger.warning("request purpose generative unavailable; used workspace purpose purpose_source=workspace_decision_fallback")
                return purpose
        if failure is not None:
            logger.warning("request purpose unavailable: %s", classify_exception(failure))
        if write_choice_failed:
            PURPOSE_PARSE.set("write_choice_fail")
        if PURPOSE_PARSE.get() != "write_choice_fail":
            PURPOSE_PARSE.set("fail")
        return None

    async def _request_purpose_workspace(self, query, role, history, write_options=None, *,
                                         deadline: Optional[float] = None) -> Optional[Union[RequestPurpose, WriteRequest]]:
        """目的选择题 (写轮次再加一道「哪个写操作」)。PURPOSE_SOURCE 记的是**最后一道题**由谁答:
        Luna 答目的、工作空间答写操作 ⇒ 记 workspace; 两道都是 Luna ⇒ decision_choice。"""
        from common.llm_metrics import llm_caller_context  # type: ignore
        from common.llm_redactor import utterance_egress  # type: ignore
        from common.llm_router import (aliyun_decision_enabled, call_aliyun_decision_choice,  # type: ignore
                                       call_decision_choice, decision_choice_available)

        from common.llm_router import decision_cloud_enabled
        # 目的这道选择题谁来答: Luna 此刻能用就先问它, 拿不到再问工作空间决策模型 (与 read_set 同一顺序)。
        # 两个都没有 ⇒ None, 调用方走生成链 (本地模式下生成链落本地)。
        from common.stage_decision import enabled, requested, timeout_s
        stage = requested()
        if stage:
            if not enabled():
                return None
            native, workspace = False, True
        else:
            native = decision_choice_available()
            workspace = aliyun_decision_enabled()
            if not decision_cloud_enabled() or not (native or workspace):
                return None
        cap = min(2.0, self.timeout_s / 2)
        luna_failed = False

        def left() -> float:
            if stage:
                return timeout_s()  # The optional write choice gets a fresh budget too.
            remaining = cap if deadline is None else min(cap, deadline - time.monotonic())
            if remaining <= 0.05:
                raise TimeoutError("purpose deadline spent")
            return remaining

        async def ask(text, options, name):
            nonlocal luna_failed
            if native and not luna_failed:   # Luna 在这一轮已经答不上一道题, 下一道不再等它一次
                started = time.monotonic()
                try:
                    dist = await call_decision_choice([{"role": "user", "content": text}], options,
                                                      name=name, timeout=left())
                    usable = isinstance(dist, Mapping) and set(dist) == {value for value, _ in options}
                    log_luna_call("purpose", started, "ok" if usable else "no_probs")
                    if usable:
                        PURPOSE_SOURCE.set("decision_choice")
                        return dist
                    logger.warning("request purpose native choice returned no usable distribution name=%s", name)
                except Exception as ex:  # noqa: BLE001
                    from ai import legacy_exit_metrics as _exit_metrics
                    log_luna_call("purpose", started, _exit_metrics.classify_exception(ex))
                    logger.warning("request purpose native choice unavailable name=%s: %s", name, str(ex)[:200])
                luna_failed = True
            if not workspace:
                raise RuntimeError("no purpose choice model available")
            dist = await call_aliyun_decision_choice(text, options, name=name, timeout=left())
            PURPOSE_SOURCE.set("workspace")
            return dist
        # 选项说明 = 我们自己的目的清单 PURPOSE_OPTIONS (按「；」分条), 不是对用户原话的规则
        described = dict(item.split("=", 1) for item in PURPOSE_OPTIONS.rstrip("。").split("；"))
        choices = [(p.value, described[p.value]) for p in RequestPurpose]
        if write_options:
            choices.append(("WRITE_REQUEST", "用户要在系统里新建、修改、删除或提交业务数据，而不是查看或咨询"))
        messages = build_purpose_messages(query, role, history)
        state = f"判断用户当前的交际目的，不选业务功能，也不判定操作权限。{REQUEST_PURPOSE_RULES}\n{messages[1]['content']}"
        if write_options:
            state += "\n涉及实际业务数据变更时选择 WRITE_REQUEST；CURRENT 用于查询现有业务数据。"
        try:
            with llm_caller_context("ai_decision"), utterance_egress():
                dist = await ask(state, choices, "purpose")
                selected = max(choices, key=lambda c: dist[c[0]])[0]
                if selected == "WRITE_REQUEST":
                    write_choices = list(write_options.items())
                    try:
                        write_dist = await ask(
                            f"选择与用户请求对应的业务数据写操作，不判定权限。\n{messages[1]['content']}",
                            write_choices, "purpose_write_intent")
                        return WriteRequest(max(write_choices, key=lambda c: write_dist[c[0]])[0])
                    except Exception as ex:  # noqa: BLE001
                        note_decision_failure(ex)
                        PURPOSE_PARSE.set("write_choice_fail")
                        PURPOSE_SOURCE.set("none")
                        return None
        except Exception as ex:  # noqa: BLE001
            note_decision_failure(ex)
            logger.warning("request purpose choice unavailable: %s", classify_exception(ex))
            PURPOSE_SOURCE.set("none")
            return None
        return RequestPurpose(selected)

    async def understand(self, query: str, role: Optional[str], visible: List[Dict[str, Any]],
                         history: Optional[List[Dict[str, Any]]] = None,
                         write_options: Optional[Dict[str, str]] = None) -> Optional[Understanding]:
        """一次结构化调用代替「目的 + 粗选」两次; 拿不到合法输出 -> None (调用方回落旧的分开调用)。"""
        codes = {str(r.get("intent_code")) for r in visible}

        def valid(content: str) -> Optional[str]:
            return None if parse_understanding(content, codes, self.shortlist_size, write_options) is not None else "bad_understanding_json"

        payload = {"messages": build_understand_messages(query, role, visible, self.shortlist_size, history, write_options),
                   "max_tokens": 600, "response_format": {"type": "json_object"}}
        try:
            body = await self._call(payload, content_validator=valid)
        except Exception as ex:  # noqa: BLE001
            note_decision_failure(ex)
            logger.warning("decision understand failed: %s", classify_exception(ex))
            return None
        content = ((body.get("choices") or [{}])[0].get("message") or {}).get("content") or ""
        return parse_understanding(content, codes, self.shortlist_size, write_options)

    async def _shortlist_native(self, query: str, role: Optional[str], visible: List[Dict[str, Any]],
                                history: Optional[List[Dict[str, Any]]] = None) -> Optional[List[str]]:
        """SHORTLIST-LUNA-1215: 粗选先问 Luna 的选项题。调用者看得到的目录分成每题不超过
        ``SHORTLIST_CHOICE_CHUNK`` 个选项的几道题 (12-15 实测一题 247 个可以、265 个 HTTP 400), 一次请求发出,
        每题的头两名必进、其余按概率补足到 ``shortlist_size``。外发内容与原粗选提示词相同 (意图码、名称、说明 + 原话)。
        任何失败 -> None (调用方回落原来的 decision 槽), ⛔ 不编候选。"""
        from common.llm_metrics import llm_caller_context  # type: ignore
        from common.llm_redactor import utterance_egress  # type: ignore
        from common.llm_router import call_decision_choice_batch, decision_choice_available  # type: ignore

        rows = sorted((r for r in visible if r.get("intent_code")), key=lambda r: str(r["intent_code"]))
        if not rows or not decision_choice_available():
            return None
        n = -(-len(rows) // SHORTLIST_CHOICE_CHUNK)
        questions = {f"shortlist{i + 1}": [(str(r["intent_code"]), _catalog_line(r).split("｜", 1)[1]) for r in rows[i::n]]
                     for i in range(n)}
        messages = [{"role": "system", "content": SHORTLIST_CHOICE_INSTRUCTIONS},
                    {"role": "user", "content": f"{role_line(role)}\n{history_block(history)}用户说：{query}"}]
        left = CALL_BUDGET.get()
        timeout = self.luna_timeout_s() if left is None else min(self.luna_timeout_s(), left)
        try:
            with llm_caller_context("ai_decision"), utterance_egress():
                dists = await call_decision_choice_batch(messages, questions, timeout=timeout)
        except Exception as ex:  # noqa: BLE001
            logger.warning("decision shortlist via native choice unavailable, falling back: %s", str(ex)[:300])
            return None
        if not isinstance(dists, dict) or any(not isinstance(dists.get(name), dict) for name in questions):
            return None
        per_question = [sorted(((c, float(p)) for c, p in dists[name].items() if isinstance(p, (int, float)) and p > 0),
                               key=lambda kv: -kv[1]) for name in questions]
        keep = max(1, self.shortlist_size // (2 * n))
        picked = [kv for ranked in per_question for kv in ranked[:keep]]
        rest = sorted((kv for ranked in per_question for kv in ranked[keep:]), key=lambda kv: -kv[1])
        picked = sorted(picked + rest[: max(0, self.shortlist_size - len(picked))], key=lambda kv: -kv[1])
        return [c for c, _p in picked[: self.shortlist_size]]

    async def shortlist(self, query: str, role: Optional[str], visible: List[Dict[str, Any]],
                        history: Optional[List[Dict[str, Any]]] = None) -> Optional[List[str]]:
        from common.stage_decision import requested
        stage = requested()
        if not stage:
            native = await self._shortlist_native(query, role, visible, history)
            if native is not None:
                return native
        codes = {str(r.get("intent_code")) for r in visible}

        def valid(content: str) -> Optional[str]:
            return None if parse_shortlist(content, codes, self.shortlist_size) is not None else "bad_shortlist_json"

        payload = {"messages": build_shortlist_messages(query, role, visible, self.shortlist_size, history),
                   "max_tokens": 160}
        try:
            if stage:
                from common.llm_metrics import llm_caller_context
                from common.llm_redactor import utterance_egress
                from common.llm_router import call_stage_shortlist
                with llm_caller_context("ai_decision"), utterance_egress():
                    body = await call_stage_shortlist(payload, valid)
            else:
                body = await self._call(payload, content_validator=valid)
        except Exception as ex:  # noqa: BLE001
            note_decision_failure(ex)
            logger.warning("decision shortlist failed: %s", classify_exception(ex))
            return None
        content = ((body.get("choices") or [{}])[0].get("message") or {}).get("content") or ""
        return parse_shortlist(content, codes, self.shortlist_size)

    def _choice_setup(self, query: str, options: List[Dict[str, Any]], special_options: bool):
        """固定打乱后的选项表 (出口固定排最后) 与特殊选项个数; 选项为空 -> None。Luna / qwen / 阿里云共用。"""
        if not options:
            return None
        n_special = len(SPECIAL_OPTIONS) if special_options else 0
        opts = options[: self.k - n_special]
        opts = opts[:]
        random.Random(query).shuffle(opts)  # 固定打乱, 消除「爱选第一个」(与评测一致)
        if n_special:
            opts = opts + SPECIAL_OPTIONS  # 出口固定排在最后
        return opts, n_special

    @staticmethod
    def _by_code(probs: Dict[str, float], opts: List[Dict[str, Any]], n_special: int) -> Dict[str, float]:
        """{字母: 概率} -> {意图码 / NONE_KEY / CLARIFY_KEY: 概率}; 没给到的选项记 0 (⛔ 不归一化)。"""
        n = len(opts)
        out: Dict[str, float] = {}
        for i, (L, r) in enumerate(zip(LETTERS, opts)):
            code = str(r["intent_code"])
            if i >= n - n_special:
                code = _SPECIAL_KEYS[code]
            out[code] = probs.get(L, 0.0)
        return out

    async def choose_luna(self, query: str, role: Optional[str], options: List[Dict[str, Any]],
                          history: Optional[List[Dict[str, Any]]] = None,
                          special_options: bool = False, ask: bool = False,
                          ask_rules: Optional[str] = None) -> Optional[Dict[str, float]]:
        """只问 Luna (OpenAI Decisions)。没有 Choice 概率时返回 None；失败原因留在
        ``legacy_exit_metrics.get_luna_failure_reason()`` (没启用时为 None), 由调用方决定下一跳。

        ``ask=True`` 时与 Choice 并行问判断题。有 Choice 概率时，判断题概率放进 ``ASK_KEY``，
        判断题的准入拒绝或连接池等待超时用 ``ASK_UNAVAILABLE_KEY`` 传递，供 orchestrator 保守先问。"""
        from ai import legacy_exit_metrics as exit_metrics  # 只计数 (INTENT-DISTILL-20261111)

        exit_metrics.set_luna_failure_reason(None)
        setup = self._choice_setup(query, options, special_options)
        if setup is None:
            return None
        opts, n_special = setup
        messages = build_choice_messages(query, role, opts, history)
        ask_task = asyncio.ensure_future(self.ask_probability(query, role, history, ask_rules)) if ask else None
        try:
            probs = await self._choose_native(messages, LETTERS[:len(opts)], opts)
            if probs is None:
                return None
            exit_metrics.record_luna_outcome(None, None)  # 只有问了 Luna 且拿到概率才会走到这里
            out = self._by_code(probs, opts, n_special)
            if ask_task is not None:
                p_ask = await ask_task
                if p_ask is _PredicateStatus.BACKPRESSURE:
                    out[ASK_UNAVAILABLE_KEY] = True
                elif p_ask is not None:
                    out[ASK_KEY] = p_ask
            return out
        finally:
            if ask_task is not None and not ask_task.done():
                ask_task.cancel()
                await asyncio.gather(ask_task, return_exceptions=True)

    async def choose_qwen(self, query: str, role: Optional[str], options: List[Dict[str, Any]],
                          history: Optional[List[Dict[str, Any]]] = None,
                          special_options: bool = False, *, free_logprobs_only: bool = False) -> Dict[str, float]:
        """阿里云 qwen 读首 token logprobs (DECISION 链)。拿不到 -> 抛异常 (调用方计原因、走下一跳)。"""
        setup = self._choice_setup(query, options, special_options)
        if setup is None:
            raise ValueError("no options")
        opts, n_special = setup
        n = len(opts)

        from common.llm_router import decision_cloud_enabled, local_choice
        if not decision_cloud_enabled():
            from common.llm_redactor import utterance_egress
            from common.llm_metrics import llm_caller_context
            from ai.matcher.fallback_combo import _state_text
            choices = [(letter, intent_text(row)) for letter, row in zip(LETTERS, opts)]
            with llm_caller_context("ai_decision"), utterance_egress():
                probs = await local_choice(_state_text(query, role, history, opts), choices,
                                           name="intent", timeout=self.timeout_s)
            return self._by_code(probs, opts, n_special)

        def has_probs(body: Dict[str, Any]) -> Optional[str]:
            return None if letter_probs(body, n) else "no_option_letter_in_top_logprobs"

        payload = {"messages": build_choice_messages(query, role, opts, history), "max_tokens": 1,
                   "logprobs": True, "top_logprobs": 5}
        body = await self._call(payload, body_validator=has_probs, free_logprobs_only=free_logprobs_only)
        return self._by_code(letter_probs(body, n) or {}, opts, n_special)

    async def choose(self, query: str, role: Optional[str], options: List[Dict[str, Any]],
                     history: Optional[List[Dict[str, Any]]] = None,
                     special_options: bool = False) -> Optional[Dict[str, float]]:
        """返回 {intent_code: 概率}; 整条链都拿不到概率 -> None。

        special_options=True 时追加「以上都不是 / 需要先问清楚」两个选项, 它们的概率以
        NONE_KEY / CLARIFY_KEY 返回; 真实候选的概率**不重新归一化** —— 模型放在这两个出口上的
        把握会把真实候选的置信度拉低, 让「拿不准」自然落到按钮澄清。

        这是 ``AI_DECISION_FALLBACK=legacy`` (与合并理解路径) 用的旧链: Luna → qwen 读 logprobs。
        组合退路 (缺省) 由 orchestrator 用 ``choose_luna`` + ``ai.matcher.fallback_combo`` 自己串。
        """
        if not options:
            return None
        # 2026-11-12 (LLM-PROVIDER-SWITCH): 有出口时先问 OpenAI Decisions(gpt-6-luna) —— 原生全选项概率,
        # 一次调用; E 线同一套考题实测意图执行对 73.8%, 读 logprobs 的千问 64.7%。没出口 / 拿不到就走下面的
        # 阿里云 qwen 读 logprobs 链, 都拿不到 -> None。概率**不重新归一化**(与原契约一致)。
        from ai import legacy_exit_metrics as exit_metrics  # 只计数 (INTENT-DISTILL-20261111)

        out = await self.choose_luna(query, role, options, history, special_options)
        if out is not None:
            return out
        luna_reason = exit_metrics.get_luna_failure_reason()  # None = 没问 Luna
        try:
            out = await self.choose_qwen(query, role, options, history, special_options)
        except Exception as ex:  # noqa: BLE001
            note_decision_failure(ex)
            logger.warning("decision choose failed: %s", classify_exception(ex))
            if luna_reason is not None:
                exit_metrics.record_luna_outcome(luna_reason, "failed_" + exit_metrics.classify_exception(ex))
            return None
        if luna_reason is not None:
            exit_metrics.record_luna_outcome(luna_reason, "ok" if any(out.values()) else "no_probs")
        return out

    async def read_set(self, query: str, role: Optional[str], rows: List[Dict[str, Any]],
                       history: Optional[List[Dict[str, Any]]] = None,
                       timeout: float = 2.0) -> Optional[Dict[tuple, float]]:
        """WEIMEI-ASK-1212: 一句话要的数据需要哪一组只读功能 —— 工作空间决策模型给每个组合一个概率。

        返回 {意图码元组: 概率} (单项是 1 元组, 都不对是空元组); 拿不到 / 形状不对 ⇒ None (调用方保持原来的澄清)。
        ⛔ 句意全由模型判: 这里只把候选列成「单项 / 组合 / 都不对」几个选项, 不看原话里的任何词。
        """
        from common.llm_metrics import llm_caller_context  # type: ignore
        from common.llm_redactor import utterance_egress  # type: ignore
        from common.llm_router import (aliyun_decision_enabled, call_aliyun_decision_choice,  # type: ignore
                                       call_decision_choice, decision_choice_available)

        from common.llm_router import decision_cloud_enabled
        native = decision_choice_available()
        use_choice = not decision_cloud_enabled() or aliyun_decision_enabled()
        if len(rows) < 2 or not (native or use_choice):
            return None
        state, choices, sets = build_read_set_prompt(query, role, rows, history)
        dist = None
        # r2 (F5): 与其它决策题同一顺序 —— 原生决策 (Luna) 此刻能用就先问它, 拿不到再问工作空间决策模型
        if native:
            try:
                with llm_caller_context("ai_decision"), utterance_egress():
                    dist = await call_decision_choice([{"role": "user", "content": state}], choices,
                                                      name=READ_SET_NAME, timeout=timeout)
            except Exception as ex:  # noqa: BLE001
                logger.warning("decision read_set native unavailable: %s", str(ex)[:300])
                dist = None
        if dist is None and use_choice:
            try:
                with llm_caller_context("ai_decision"), utterance_egress():
                    dist = await call_aliyun_decision_choice(state, choices, name=READ_SET_NAME, timeout=timeout)
            except Exception as ex:  # noqa: BLE001
                note_decision_failure(ex)
                logger.warning("decision read_set unavailable: %s", classify_exception(ex))
                return None
        if not isinstance(dist, Mapping) or set(dist) != set(sets):
            return None
        return {sets[v]: float(p) for v, p in dist.items()}


# ===== WEIMEI-ASK-1212: 一句话同时要几项只读数据 =====
READ_SET_NAME = "read_set"
READ_SET_NONE = "NONE"
READ_SET_QUESTION = (
    "问题：用户这句话要得到的数据，需要用下面哪一组只读查询功能来查？"
    "一个功能就能给出全部要的数据，选那一个；一句话同时问了几项不同的数据、分别要用几个功能各查一项，选那个组合；"
    "说不清要查什么、只是在几个功能里二选一、或者这些功能都给不出，选都不对。"
)


def build_read_set_prompt(query: str, role: Optional[str], rows: List[Dict[str, Any]],
                          history: Optional[List[Dict[str, Any]]] = None):
    """-> (正文, [(选项值, 说明)], {选项值: 意图码元组})。选项 = 每个单项 + 每个两项以上的组合 + 都不对。"""
    from itertools import combinations

    codes = [str(r["intent_code"]) for r in rows]
    names = {str(r["intent_code"]): str(r.get("intent_name") or r["intent_code"]) for r in rows}
    listed = "\n".join(f"{r['intent_code']}：{intent_text(r)[:80]}" for r in rows)
    state = (f"{role_line(role)}\n{history_block(history)}用户说：{query}\n\n"
             f"可用的只读查询功能：\n{listed}\n\n{READ_SET_QUESTION}")
    choices, sets = [], {}
    for size in range(1, len(codes) + 1):
        for combo in combinations(codes, size):
            value = "+".join(combo)
            labels = "、".join(f"「{names[c]}」" for c in combo)
            desc = (f"只用{labels}这一个功能就能给出这句话要的全部数据" if size == 1 else
                    f"这句话同时要几项不同的数据，要用{labels}分别各查一项，再合在一起回答")
            choices.append((value, desc))
            sets[value] = combo
    choices.append((READ_SET_NONE, "都不对：说不清要查什么，或只是在几个功能里选一个，或这些功能给不出要的数据"))
    sets[READ_SET_NONE] = ()
    return state, choices, sets


__all__ = ["DecisionMatcher", "Decision", "letter_probs", "parse_shortlist", "build_choice_messages",
           "NONE_KEY", "CLARIFY_KEY", "ASK_KEY", "ASK_UNAVAILABLE_KEY", "NON_INTENT_KEYS", "SPECIAL_OPTIONS",
           "ASK_PREDICATE_RULES", "ASK_PREDICATE_RULES_AGGRESSIVE",
           "ask_predicate_text",
           "build_shortlist_messages", "intent_text", "role_line", "ROLE_LABELS", "history_block",
           "sanitize_task_state", "task_state_text", "with_task_state", "TASK_STATE_TOP_KEYS",
           "TASK_STATE_TASK_KEYS", "TASK_STATE_ROLE", "READ_SET_NAME", "READ_SET_NONE", "build_read_set_prompt"]
