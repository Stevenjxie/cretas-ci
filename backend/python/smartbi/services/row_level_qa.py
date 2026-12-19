"""问数据 (AI) 的行级确定性计算。

背景 (味美 FOOD_0000_001 实测 17 条只对 3 条): 问答链只给 LLM「全表列统计 + 前几行样本」,
LLM 无法逐行定位 / 筛选 / 分组, 于是把别行字段拼在一起 (A1)、编日期 (A2)、
只从样本里挑 (A3)、用别的列冒充没有的指标 (A4)、对比率做简单平均 (A5)、
拒答时字段列表不全 (A10)。

做法: LLM 只负责把问题翻译成结构化查询计划 (JSON, 不含任何数值结论),
服务端用 pandas 在整份数据 (全部行) 上确定性执行 filter / groupby / sort / argmax /
加权比率, 把真实结果行交给 LLM 措辞。数值与行定位只来自计算结果;
算不出就明说, 不退回「样本里猜」。

本模块不依赖数据库驱动: DataFrame 由调用方给出 (或由 load_upload_frame 用 asyncpg 连接读出)。
"""
from __future__ import annotations

import json
import logging
import math
import re
import unicodedata
from contextlib import nullcontext
from contextvars import ContextVar
from dataclasses import asdict, dataclass, field, replace
from datetime import date
from decimal import Decimal
from itertools import islice
from typing import Any, Awaitable, Callable, Dict, List, Literal, Optional, Sequence

import pandas as pd

logger = logging.getLogger(__name__)

# 单次问答最多载入的行数。超过则明说「算不了」, 不退回样本。
MAX_ROWS = 200_000
# 结果表最多展示行数 (其余只给计数)。
MAX_RESULT_ROWS = 30
# A trend over a date column shows at most this many points (a month of days).
TIME_POINT_LIMIT = 31
# 并列最大值/最小值最多额外带出的行数。
MAX_TIE_ROWS = 20

LlmCall = Callable[[str, str], Awaitable[str]]


# ---------------------------------------------------------------------------
# 数据载入
# ---------------------------------------------------------------------------

class TooManyRows(Exception):
    pass


async def load_upload_frame(conn, upload_id: int, factory_id: str,
                            max_rows: int = MAX_ROWS) -> pd.DataFrame:
    """读出某次上传的全部行 (按租户 factory_id 过滤), 超过 max_rows 抛 TooManyRows。"""
    cnt = await conn.fetchval(
        """SELECT COUNT(*) FROM smart_bi_dynamic_data d
           JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
           WHERE d.upload_id = $1 AND u.factory_id = $2""",
        upload_id, factory_id,
    )
    if cnt is not None and int(cnt) > max_rows:
        raise TooManyRows(f"{int(cnt)} 行超过上限 {max_rows}")
    rows = await conn.fetch(
        """SELECT d.row_data FROM smart_bi_dynamic_data d
           JOIN smart_bi_pg_excel_uploads u ON u.id = d.upload_id
           WHERE d.upload_id = $1 AND u.factory_id = $2
           ORDER BY d.row_index NULLS LAST, d.id""",
        upload_id, factory_id,
    )
    data = [json.loads(r["row_data"]) if isinstance(r["row_data"], str) else r["row_data"]
            for r in rows]
    frame = pd.DataFrame(data)
    frame.attrs["source_sheet"] = upload_id
    frame.attrs["source_columns"] = tuple(frame.columns)
    return frame


def all_field_names(field_meta: Optional[Sequence[dict]], df: Optional[pd.DataFrame]) -> List[str]:
    """全部字段名 (不只 is_measure): 字段定义里的 + 数据框里实际有的, 保序去重。"""
    names: List[str] = []
    for f in field_meta or []:
        n = f.get("original_name")
        if n and n not in names:
            names.append(str(n))
    if df is not None:
        for c in df.columns:
            if c not in names:
                names.append(str(c))
    return names


# ---------------------------------------------------------------------------
# A4: 字段-问题匹配校验 (确定性)
# ---------------------------------------------------------------------------

# (指标名, 问题里出现即视为在问它的词, 字段名里出现任一即视为数据源有它)
_CONCEPTS = [
    ("产量/产出", ("产量", "产出", "生产了多少", "总产量"),
     ("产量", "产出", "良品", "出品", "成品", "产能")),
    ("出成率/良率", ("出成率", "良率"),
     ("出成率", "良率", "良品")),
    ("卷膜用量", ("卷膜",), ("卷膜",)),
    ("停机", ("停机",), ("停机",)),
    ("肉温", ("肉温",), ("肉温",)),
    ("成本/毛利", ("成本", "毛利", "利润"), ("成本", "毛利", "利润", "费用")),
    ("出勤/人数", ("出勤", "人均"), ("出勤", "人数")),
]


def find_missing_concept(question: str, field_names: Sequence[str]) -> Optional[str]:
    """问题点名了某指标, 而整个数据源没有任何字段名含它 -> 返回指标名。

    只看字段名关键词, 不看 is_measure (温度/分钟/架次不是 measure 也算有)。
    """
    q = question or ""
    joined = "".join(field_names)
    for label, triggers, col_tokens in _CONCEPTS:
        if any(t in q for t in triggers) and not any(tok in joined for tok in col_tokens):
            return label
    return None


def build_refusal(missing: str, field_names: Sequence[str]) -> str:
    """拒答: 明说没有该指标, 并列出数据源的全部字段。"""
    names = "、".join(field_names) if field_names else "(无)"
    return (
        "## 数据范围说明\n\n"
        f"当前数据源**没有「{missing}」这个指标**, 无法回答这个问题, 也不会拿别的字段代替。\n\n"
        f"**当前数据源的全部字段 (共 {len(field_names)} 个)**: {names}。\n\n"
        "**建议**: 换问上述字段能回答的问题, 或切换到含该指标的数据源再问。"
    )


# ---------------------------------------------------------------------------
# 计划: 提示词 / 解析 / 校验
# ---------------------------------------------------------------------------

PLAN_SYSTEM = (
    "你是数据查询规划器。只输出一个 JSON 对象, 不要输出任何数值结论, 不要回答问题本身。"
)


def _col_profile(df: pd.DataFrame, col: str) -> str:
    s = df[col]
    num = pd.to_numeric(s, errors="coerce")
    if num.notna().sum() >= max(1, int(0.8 * s.notna().sum())) and s.notna().sum() > 0:
        return f"数值, 范围 {num.min():g} ~ {num.max():g}"
    uniq = s.dropna().astype(str).unique()
    if len(uniq) <= 12:
        return "文本, 取值: " + " / ".join(v[:20] for v in uniq)
    return f"文本, {len(uniq)} 个不同值, 例: " + " / ".join(v[:20] for v in uniq[:3])


def build_plan_prompt(question: str, df: pd.DataFrame, *, daily: bool = False, bind_answer: bool = False,
                      previous_question: str | None = None, field_meta=None) -> str:
    cols = "\n".join(f"- {c} ({_col_profile(df, c)})" for c in df.columns)
    previous = f"同一来源的上一轮问题（只用于理解本轮指代）：{previous_question}\n" if previous_question else ""
    answer_contract = _PLAN_ANSWER_CONTRACT if bind_answer else ""
    if daily:
        return f"""数据表共 {len(df)} 行。全部字段:
{cols}
{previous}用户问题: {question}

只输出 JSON。无分组无筛选的例子:
{{"intent":"compute","daily":{{"metric":"原字段名","stat":["mean"],"bucket":"none","filters":[]}}}}

日级统计优先用下方 operation.calendar（日期列、起止日可靠且明确时），否则用 daily。
前者把时间条件放 window，后者由服务端绑定日期。两者互斥，不要把连接词或统计粒度当作产品筛选值。
一天可能多行，先对同日明细
合计，再对有记录的日期求统计量。不要用单行 sort_by + limit，也不要用普通 metrics。
stat 使用 mean、max、min 或 total，例如 ["mean"] 或 ["max","min"]。
"最高的日合计"只写 ["max"]；只问列出日合计时写 ["total"]。
没要求分组用 none；按月或周用 month 或 week；按产品等源字段分组用 field。
只有 field 带 group_col。按产品但未指定字段，优先用产品名称列。不要把指定月份当分组。
使用 daily 时，服务端从原话读取明确的月份、日期或连续日期区间。不要输出日期筛选、不要推断日期和年份。
例如「只看九月的日均产量」与 “daily average production from 2026-02-01 to 2026-02-06”
都使用 "bucket":"none","filters":[]；filters 这里只放产品等维度条件。
单个产品编码或名称筛选用 {{"col":"原字段名","op":"==","value":"原话明确指定的值"}}，
即使只写了编码而没有写字段名，也要按已列出的实际字段绑定。不要补猜取值。
如果有第二个筛选条件或否定条件，输出 {{"intent":"none"}}，不能省略任何筛选。
对于率，metric 填源表率列，程序仅按源表可验证的分子、分母计算。字段名必须原样取自列表。
多指标或无法确认的指标或筛选，输出 {{"intent":"none"}}，不要替代。
{_OPERATION_PROMPT}
{answer_contract}"""
    from smartbi.services.upload_summary_rows import summary_rows

    summary = summary_rows(df, field_meta)
    scope = (
        f"Default aggregate input: {len(df) - len(summary.positions)} rows. "
        f"Verified subtotal/total rows automatically excluded: {len(summary.positions)}. "
        "Unverified rows remain included. Detail is the default aggregation scope, not a filter value. "
        "Only select a reported total row if specifically requested. "
        "For a single additive measure over all detail rows, use the original column name in place of COLUMN: "
        '{"intent":"compute","metrics":[{"func":"sum","col":"COLUMN","name":"COLUMN"}],"filters":[]'
        + (',"publish":"exact"' if bind_answer else "") + '}. '
        "Keep all requested restrictions and groupings."
    )
    hint = ""
    if WEEK_ROLLUP_COL in df.columns and _WEEK_ASK_RE.search(question or ""):
        hint = (f"\n周汇总或排名使用「{WEEK_ROLLUP_COL}」分组。它是 ISO 周标签，"
                "如有日期范围，先用原日期字段筛选，再按周聚合。\n")
    elif asks_week_on_non_week_table(question, df):
        hint = ("\n注意: 数据表没有「周」列, 是按日表。不要 group_by 周 (字段不存在); "
                "直接在日期行上排序/定位, 并在 note 写明「当前是按日表」。\n")
    return f"""数据表共 {len(df)} 行。全部字段:
{cols}
{scope}
{hint}
{previous}用户问题: {question}

输出 JSON, 字段如下 (不用的可省略):
{{
 "intent": "compute" | "no_metric" | "overview" | "none",
 "judgement": true  (问题是在问原因、建议、安排或两件事的关系，表里的数据不能直接得出结论时写 true，否则省略),
 "missing": "intent=no_metric 时写缺的指标名",
 "filters": [{{"col": "字段名", "op": "==|!=|>|>=|<|<=|outside|contains|present|is_null", "value": 值}}],
 "group_by": ["字段名"],
 "metrics": [{{"name": "结果列名", "func": "sum|mean|count|count_rows|min|max|nunique|ratio|difference", "col": "字段名", "num": ["分子字段"], "den": ["分母字段(可多个, 求和)"], "left": "被减数列", "right": "减数列"}}],
 "sort_by": "结果列名或字段名", "descending": true, "limit": 10, "include_ties": false,
 "columns": ["需要展示的原始列名，仅用于明细查询"],
 "include_total": false,
 "include_group_share": false,
 "breakdown_by": "对排名第一的分组再按该字段拆解 (如问原因)",
 "breakdown_groups": ["用户明确点名、要求合并小计及占比的分项原值；未点名则省略"],
 "note": "口径说明 (如原表没有该数量, 改按品项数回答)"
}}
规则:
1. 问「最大/最小/最高/最低/哪一天/哪一行」且不要求分组汇总: 不写 group_by 和 metrics, 只写 sort_by + descending + limit(1) (服务端会返回整行)。
2. 问「哪台/哪个产品 ... 最多/累计」: group_by + metrics(sum/count) + sort_by。
3. 问「哪些 ... 没/超标/未」: 先用 filters 筛选, 再按需 group_by / 直接列行。
4. 同范围、同量纲的合计比用 func=ratio，num/den 填组成它的数量列，不对率列求 mean。份额或量纲率用下列 operation。
   要求扣除、差额或毛利额时用 func=difference，只填 left/right 两个同单位的数值列。筛选后在同一批明细上求 Σ(left) − Σ(right)，可用 group_by 按组执行。毛利额用 difference、毛利率用 ratio，两者不能相互替代。任一组成字段缺失时用 no_metric。
5. 字段名必须原样取自上面的列表。
   问题与当前表无关，或请求依赖表外信息且无法用表内证据回答时，选 intent=none。不要沿用历史话题，也不要改为介绍这张表或给无关建议。
   相关业务指标在表里没有相应字段时，选 intent=no_metric。用户明确要求概括当前整表时，选 intent=overview，由服务端按整表事实生成概述，不要自己写数值。具体的比较、比值或图表无法用上述运算表达时，选 intent=none。
   对当前表所涉业务的原因、建议、安排或关系，设 judgement=true，并选 intent=overview（概述整表），或在上述运算能给出可核实的相关数据时选 intent=compute；服务端会说明判断边界并给出可核实的数据，不要自己写结论。
6. 全部筛选/聚合都针对整张表, 不要自己估算数值。
7. 可加指标合计用 sum，不取最大值。数明细行用 count_rows 且不传 col，不数非空值、不对订单去重。
8. is_null 匹配空白、空串和 null；present 匹配有值（零也有值）。两者都不带 value。明细可以选择源表的文字列。
9. 同时询问排名和覆盖范围的整体合计时，设置 include_total=true。只问每组的合计时不要设置。
10. 超限筛选只能用问题中给的界限或绑定源表阈值列：范围外用 outside 且 value={{"lower": 下限, "upper": 上限}}；逐行阈值比较用 >、< 等且 value={{"column":"源表阈值列名"}}。要列超限行和计数时用明细计划，服务端给出命中数。无依据的判定只给所测量的主数据。
11. 明确要求各组的合计或计数占整个筛选范围的比例时，设置 include_group_share=true。
12. 日趋势按实际日期分组，周趋势先按周聚合；不要用重复周标签表示日值。按各组及整体给出比率时，保留 ratio 和 include_total=true，程序分别按各自口径合计分子与分母。
13. 已有事件计数列时用该列计算。例如停机时长不能由开机时长替代，越界或漏填次数不能用总趟次替代。漏填率的分母是同范围的总趟次，不是各组漏填次数的合计。
{_OPERATION_PROMPT}
{answer_contract}"""


_OPERATION_PROMPT = """
独立运算只输出 intent 和 operation，不能和 metrics 或 daily 混用。operation 的 kind 及字段：
- share: numerator、denominator 各是 {col, filters?, window?}，分别求和后相除。同口径放 operation 的 filters/window，两侧独有条件只放各自作用域。
- rate: 同 share 的两侧结构，另填 coverage ("independent" 分别合计有效值，"paired" 只合计双方都有值的同一行)，source_unit、output_unit（分子单位/分母单位）。
- missing_count: col 为目标字段，predicate 为 is_null 或 present，filters 可带前提字段的 present；空串和空白为空，0 有值。
- missing_count 数的是记录行。若字段储存汇总数量，不能用有值或空白的行数代替所问数量。
- 所问的数量本身就是记录条数（有几条、几行、几笔、几车没填或填了这个字段）时，加 "counts":"rows"；问的是字段里存的数量时不要加，也不要用 missing_count。
- 同时有前提和缺值判定时，前提放 filters（例如已完成的数量 > 0），目标字段及 is_null 放在 operation，不要因目标缺值删除该行。
- calendar: col 为度量字段，aggregate 为 sum、count、nunique、min 或 max，bucket 为 none、iso_week 或 month。min/max 用日期列时返回日期。
- 时间窗口内的指标合计用 calendar 的 sum 和原度量列。数上传明细行用 count_rows，col 必须与 window.col 相同；
  这会数窗口内所有明细，包含度量值空白的行。不同于 count（非空字段）、nunique（去重）或汇总数量列的 sum。
- 单行最高/最低用 max/min，不能用它代替按日汇总后的极值。连接词不表示维度条件；明确的产品、班次等必须保留。
- 日合计的平均、最高、最低、同时取最高和最低分别用 mean_day_total、max_day_total、min_day_total、extremes_day_total。bucket 用 none。程序先按日期合计再运算；分母是有效记录日数，极值保留并列日期。即使提问使用自然语言而没有说「日均」或「日极值」，也按所需粒度选择运算。
- 跨月分别合计用一个 calendar 计划：bucket=month，window 用原日期字段覆盖完整所问月份，不能 group_by 一个不存在的月份列。年份需由原话或已绑定的源表日期范围唯一确定。
- unsupported_calendar: 请求需要调休工作日历才可计算。
问题里的限定条件（班次、客户、时段等）若找不到可绑定的字段或取值，不得忽略它去算全表，
也不要猜一个近似字段：在计划里写 "unresolved_condition":"原话里的条件"，服务端会据此如实拒答。
filters 元素为 {col, op, value}，is_null/present 无 value。window 为 {col, start?, end?, weekdays?}，
col 是日期字段，start/end 是 YYYY-MM-DD（含端点）；weekdays 用 ISO 1–7，周末填 [6,7]。
calendar 必带 window，纯分桶只需日期列。不要省略作用域或推断数据里没有依据的字段、年份、单位。
"""

_PLAN_ANSWER_CONTRACT = """
输出可直接回答主问题的执行计划时，在最外层加 "publish":"exact"（operation 计划也允许此字段）。
先检查主指标、单位、行粒度、日期区间、分组和筛选是否都与用户所问相符。
只规划能够计算的主答案，不追加用户未问的均值、分组或其他指标。
不确定主指标、范围或单位时不要声明 exact，也不要用相近口径代替。
总产出与其中的合格产出是两个不同的指标。总量使用源表的总产出列；子集问题才使用对应子集列。
有两个业务口径且用户没有指定其中一个时，可同时计算并用真实列名标示两种口径。
按日期合并后求日均或找并列极值时，需要先按日期汇总，不可用逐行均值或单行极值。
需完整展示分组排序的并列时，设置 include_ties=true。
若全部行记录已覆盖所问指标，合计不需要增加剔除空值的独立筛选。
"""


# ---------------------------------------------------------------------------
# 确定性规则 (不经 LLM, 同一问题每次结果一致): 计划数量 / 缺口 / 周粒度 / 编码列
# ---------------------------------------------------------------------------

_WEEK_ASK_RE = re.compile(r"(哪一?周|每周|各周|按周|第[几一二三四五六七八九十\d]+周|周达成|周产量)")
TOTAL_WORDS = ("一共", "总共", "合计", "总计", "共计", "总数", "加起来")
_CODE_NAME_RE = re.compile(r"(编码|编号|代码|批号|单号|工号|货号|条码|(?<![A-Za-z])(?:id|ID|Id)(?![a-z]))")


def asks_total(question: str) -> bool:
    return any(w in (question or "") for w in TOTAL_WORDS)


def is_code_column(name: str) -> bool:
    return bool(_CODE_NAME_RE.search(str(name)))


def identifier_columns(columns: Sequence[str], field_meta: Optional[Sequence[dict]],
                       df: Optional[pd.DataFrame] = None) -> set:
    """编码/批号类标识列: 按字段角色判断 (字段定义里是维度、不是指标也不是时间), 没有角色信息的列才退回列名词表。

    标识列的数值不是量: 不加千分位 (22002 不能写成 22,002), 不做求和/均值/首尾变化。
    给了 df 时, 角色是维度的数值列还要求值都是 >=1000 的整数才算标识: 小整数 (如被误标成维度的计数列)
    不会被格式化出千分位, 没有需要保护的东西, 也不该因此丢掉它的统计。
    字段定义说是指标的列, 即使列名带「编号」也仍按列名挡 (旧上传把批号存成数值时角色是指标)。
    """
    roles = {str(f.get("original_name")): f for f in (field_meta or []) if f.get("original_name")}
    out = set()
    for c in columns:
        f = roles.get(str(c))
        if f is not None and f.get("is_dimension") and not f.get("is_measure") and not f.get("is_time"):
            if df is not None and c in df.columns:
                num = pd.to_numeric(df[c], errors="coerce").dropna()
                if len(num) and (num != num.round()).any() | (num.abs().max() < 1000):
                    # 数值列但不像标识 (带小数 / 都是小数): 不挡
                    if not is_code_column(str(c)):
                        continue
            out.add(c)
        elif is_code_column(str(c)):
            out.add(c)
    return out


def asks_week_on_non_week_table(question: str, df: pd.DataFrame) -> bool:
    if not _WEEK_ASK_RE.search(question or ""):
        return False
    return not any(("周" in str(c) or "week" in str(c).lower()) for c in df.columns)


def _plan_count_columns(columns: Sequence[str]) -> Optional[tuple[str, str]]:
    """(计划数列, 已产出数列): 两个都唯一才返回, 认不准不猜。"""
    def ok_plan(c: str) -> bool:
        return ("计划" in c and "数" in c and not any(w in c for w in ("已", "外", "率", "达成", "缺口")))
    def ok_done(c: str) -> bool:
        return ("计划" in c and "数" in c and "缺口" not in c
                and any(w in c for w in ("已产出", "已完成", "已达成")))
    plans = [c for c in columns if ok_plan(str(c))]
    dones = [c for c in columns if ok_done(str(c))]
    if len(plans) == 1 and len(dones) == 1:
        return plans[0], dones[0]
    return None


def plan_item_count_columns(columns: Sequence[str]) -> tuple[str, str] | None:
    """Return the source columns for comparing planned and produced item counts."""
    pair = _plan_count_columns(columns)
    return pair if pair and all("品项" in column for column in pair) else None


def with_gap_columns(df: pd.DataFrame) -> pd.DataFrame:
    """有「计划数 / 已产出数」成对列时加一列 缺口 = 计划 − 已产出 (逐行现算, 不是计划数本身)。"""
    pair = _plan_count_columns([str(c) for c in df.columns])
    if not pair:
        return df
    name = gap_column_name(pair)
    if name in df.columns:
        return df
    out = df.copy()
    out[name] = _to_num(df[pair[0]]) - _to_num(df[pair[1]])
    return out


def gap_column_name(pair: tuple) -> str:
    return f"缺口数({pair[0]}-{pair[1]})"


WEEK_ROLLUP_COL = "周(按日期折算)"
MONTH_SCOPE_COL = "月份(按日期折算)"
_LOW_WORDS = ("最低", "最少", "最小", "最差", "最弱", "最短")
_HIGH_WORDS = ("最高", "最多", "最大", "最好", "最强", "最长")
_MONTH_PREFIX = r"(?:(?P<month>1[0-2]|[1-9])\s*月\s*[,，]?\s*)?"
_DAY_VALUE_RE = re.compile(r"^(\d{4}[-/]\d{1,2}[-/]\d{1,2})(?=$|[T ])")
_RANK_WORD = "|".join(_LOW_WORDS + _HIGH_WORDS)
_TEXT_LIST_QUESTION = re.compile(
    _MONTH_PREFIX + r"(?P<column>[^「」\n，,？?]*?(?:说明|备注|附注))"
    r"\s*(?:有什么特殊情况|有哪些|有什么内容|有什么)[？?]?"
)
_TEXT_MARKDOWN_CHARS = re.compile(r"[\\\x60*_\[\]<>|&~]")
_PRODUCTION_DETAIL_QUESTION = re.compile(
    _MONTH_PREFIX + r"(?:(?P<miss>哪些产品计划了但没有生产)"
    r"(?:[？?，,]\s*哪个最多)?|(?P<outside>有哪些计划外生产))"
    r"(?:[？?，,。]?\s*(?:列出\s*)?(?:前|top\s*)\s*(?P<limit>[1-9][0-9]{0,3})\s*(?:个|笔|项)?)?"
    r"[？?。]?", re.IGNORECASE,
)
_PLAN_ITEM_RATE = "计划品项达成率"
_ISO_WEEK_LABEL = r"(?:\d{4}-)?W(?:0[1-9]|[1-4][0-9]|5[0-3])"

# 原始列头，来源为 test_weimei_retest_r4b.py 的 weekly_additive_flow 阳性。
_WEEKLY_SUM_COLUMNS = frozenset({"良品产量kg"})

# 原始比率列头 -> (分子原始列头, 分母原始列头)。带公式的键也逐字核对公式。
_WEEKLY_RATIO_COLUMNS = {
    # 味美上线修复，test_weimei_retest_r4.py 的 test_4_week_question_on_daily_table_is_rolled_up_by_the_program。
    _PLAN_ITEM_RATE: ("已产出计划品项数", "原表计划品项数"),
    # test_weimei_retest_r4b.py 的 r3_weekly_ratio 阳性。
    "计划品项达成率(合格品项数/抽检品项数)": ("合格品项数", "抽检品项数"),
    # test_weimei_retest_r4b.py 的 weekly_header_ratio 阳性。
    "良品率(良品件数/生产件数)": ("良品件数", "生产件数"),
    # REVIEW-1981R4 的完好件数对照，test_weimei_retest_r4b.py 的 weekly_ratio_registered_box_totals。
    "完好率(完好件数/抽检件数)": ("完好件数", "抽检件数"),
}


def _date_column(df: pd.DataFrame, field_meta: Optional[Sequence[dict]] = None, *,
                 allow_missing: bool = False):
    """Resolve a unique date column, optionally leaving undated rows as NaT."""
    roles = {f.get("original_name"): f for f in (field_meta or [])}
    dates = []
    for c in df.columns:
        if not _has_date_role(df[c], roles.get(c)):
            continue
        s = df[c]
        text = s.astype(str).str.strip().where(s.notna())
        # Validate timestamp suffixes while allowing legacy slash dates.
        valid = text.str.match(_DAY_VALUE_RE, na=False) & text.str.replace(
            _DAY_VALUE_RE, "2000-01-01", regex=True
        ).str.fullmatch(_ISO_DATE_VALUE_RE, na=False)
        if not valid.any() or (not allow_missing and not valid[text.notna()].all()):
            continue
        days = text.where(valid).str.extract(_DAY_VALUE_RE, expand=False).str.replace("/", "-", regex=False)
        d = pd.to_datetime(days, format="%Y-%m-%d", errors="coerce")
        dates.append((c, d))
    if len(dates) == 1:
        col, parsed = dates[0]
        if pd.api.types.is_datetime64_any_dtype(parsed.dtype) and (allow_missing or parsed.notna().all()):
            return col, parsed
    return None, None


def _text_listing_answer(
    question: str, df: pd.DataFrame, field_meta: Optional[Sequence[dict]],
) -> Optional[str]:
    """逐行回答明确点名的说明/备注列。列名、类型或月份不明确时由规划器判断。"""
    match = _TEXT_LIST_QUESTION.fullmatch(question.strip())
    if match is None:
        return None
    column = match["column"]
    if column not in df.columns:
        return None
    if any(f.get("original_name") == column and (f.get("is_measure") or f.get("is_time"))
           for f in field_meta or []):
        return None
    notes = df[column].reset_index(drop=True).dropna()
    if not notes.map(lambda value: isinstance(value, str)).all():
        return None
    notes = notes.map(str.strip)
    notes = notes[notes.ne("")]

    _, dates = _date_column(df, field_meta)
    if dates is not None:
        dates = dates.reset_index(drop=True)
    month = match["month"]
    if month:
        if dates is None or dates.dt.year.nunique() != 1:
            return None
        notes = notes[dates.loc[notes.index].dt.month.eq(int(month))]

    scope = f"{month}月" if month else "当前数据"
    label = _TEXT_MARKDOWN_CHARS.sub(r"\\\g<0>", column)
    lines = [f"{scope}「{label}」共有 {len(notes)} 条非空记录。"]
    if not notes.empty:
        lines.append("")
    for index, value in notes.head(MAX_RESULT_ROWS).items():
        label = dates.iloc[index].date().isoformat() if dates is not None else f"第 {index + 1} 行"
        text = _TEXT_MARKDOWN_CHARS.sub(r"\\\g<0>", " ".join(value.splitlines()))
        lines.append(f"- {label}：{text}")
    if len(notes) > MAX_RESULT_ROWS:
        lines.extend(["", f"以上列出前 {MAX_RESULT_ROWS} 条。"])
    return "\n".join(lines)


def _with_calendar_columns(
    df: pd.DataFrame, question: str, field_meta: Optional[Sequence[dict]],
) -> tuple[pd.DataFrame, bool]:
    """Expose ISO weeks to the planner even when a natural month is ambiguous."""
    _, dates = _date_column(df, field_meta)
    if dates is None:
        return df, False
    cross_year = dates.dt.year.nunique() > 1
    month = re.match(_MONTH_PREFIX, question.strip()).group("month")
    add_week = asks_week_on_non_week_table(question, df)
    add_month = (month and not cross_year and MONTH_SCOPE_COL not in df.columns
                 and dates.dt.month.eq(int(month)).any())
    if not (add_week or add_month):
        return df, cross_year
    out = df.copy()
    if add_week:
        iso = dates.dt.isocalendar()
        out[WEEK_ROLLUP_COL] = iso["year"].astype(str) + "-W" + iso["week"].astype(str).str.zfill(2)
    if add_month:
        out[MONTH_SCOPE_COL] = dates.dt.month.astype("Int64")
    return out, cross_year


def _rule_month_filters(match: re.Match, df: pd.DataFrame) -> Optional[list]:
    month = match.group("month")
    if month is None:
        return []
    if MONTH_SCOPE_COL not in df.columns:
        return None
    return [{"col": MONTH_SCOPE_COL, "op": "==", "value": int(month)}]


def _metric_base(column: str) -> str:
    label = re.split(r"[（(]", column, maxsplit=1)[0].strip()
    return re.sub(r"(?:kg|℃|[%％])$", "", label, flags=re.IGNORECASE).strip()


def _valid_weekly_values(column: str, df: pd.DataFrame, roles: dict, *, counts_only: bool = False,
                         allow_empty: bool = False) -> bool:
    if column not in df.columns:
        return False
    role = roles.get(column, {})
    if role.get("is_time") or (role.get("is_dimension") and not role.get("is_measure")):
        return False
    values = _to_num(df[column].dropna())
    if (values.empty and not allow_empty) or not values.notna().all():
        return False
    return not counts_only or (len(values) == len(df) and (values.ge(0) & values.mod(1).eq(0)).all())


def _valid_plan_item_counts(df: pd.DataFrame, num: str, den: str, roles: dict) -> bool:
    if not all(_valid_weekly_values(c, df, roles, allow_empty=True) for c in (num, den)):
        return False
    produced, planned = _to_num(df[num]), _to_num(df[den])
    return (
        all((values.ge(0) & values.mod(1).eq(0)).all() for values in (produced.dropna(), planned.dropna()))
        and produced[planned.gt(0)].notna().all()
        and produced[~planned.gt(0)].fillna(0).eq(0).all()
    )


def week_rollup_plan(question: str, df: pd.DataFrame, field_meta: Optional[Sequence[dict]]) -> Optional[dict]:
    """Match a complete single-metric ranking or total question."""
    week_col = WEEK_ROLLUP_COL if WEEK_ROLLUP_COL in df.columns else "周"
    if week_col not in df.columns:
        return None
    match = re.fullmatch(
        _MONTH_PREFIX + rf"(?:哪一?周\s*(?P<rank_metric>.+?)\s*(?P<rank>{_RANK_WORD})"
        rf"|(?:每周|各周)\s*(?P<total_metric>.+?)\s*(?:合计|总计|总量))"
        r"\s*(?:[?？]\s*是多少)?[?？。]?", question.strip(),
    )
    if not match:
        return None
    filters = _rule_month_filters(match, df)
    if filters is None:
        return None
    requested = (match["rank_metric"] or match["total_metric"]).strip()
    columns = [str(c) for c in df.columns]
    named = [c for c in columns if requested in (_metric_base(c), c)]
    if len(named) != 1:
        return None
    column = named[0]
    roles = {f.get("original_name"): f for f in (field_meta or [])}
    label = _metric_base(column)
    pair = _WEEKLY_RATIO_COLUMNS.get(column)
    plan_item_rank = column == _PLAN_ITEM_RATE and match["rank"]
    if week_col == "周" and (not plan_item_rank or not df[week_col].astype(str).str.fullmatch(_ISO_WEEK_LABEL).all()):
        return None
    if pair and match["rank"]:
        num, den = pair
        if plan_item_rank:
            if not _valid_plan_item_counts(df, num, den, roles):
                return None
        elif not all(_valid_weekly_values(c, df, roles, counts_only=True) for c in pair):
            return None
        metrics = [{"name": label + "(按周加权)", "func": "ratio", "num": [num], "den": [den]}]
        if plan_item_rank:
            metrics.extend({"name": c, "func": "sum", "col": c} for c in pair)
        how = f"按周加权 = Σ{num} / Σ{den}, 不是逐日比率的平均"
    else:
        if column not in _WEEKLY_SUM_COLUMNS or not _valid_weekly_values(column, df, roles):
            return None
        metrics = [{"name": label + "(按周合计)", "func": "sum", "col": column}]
        how = f"按周求和「{column}」"
    scope = f"只统计 {match['month']} 月的日期 (跨月的周只算该月的天); " if filters else ""
    if week_col == WEEK_ROLLUP_COL:
        basis = "这张表是按日表 (没有「周」列), 已由日期折算 ISO 周 (周一至周日) 后按周汇总"
        scope += "回答须说明是按日表按周汇总的结果; "
    else:
        basis = "按原表周汇总"
    return {
        "intent": "compute", "filters": filters, "group_by": [week_col], "metrics": metrics,
        "sort_by": metrics[0]["name"] if match["rank"] else week_col,
        "descending": match["rank"] in _HIGH_WORDS,
        "limit": MAX_RESULT_ROWS if plan_item_rank or not match["rank"] else 10,
        "note": f"{basis}: {how}; {scope}"
                "没有数据的周 (值为空) 不参与排名",
    }


_PLAN_QUESTION_RE = re.compile(
    _MONTH_PREFIX + r"(?:"
    r"(?P<quantity>哪(?:一)?天\s*计划\s*(?:产量|数量|产出)\s*(?:最高|最多|最大))"
    r"|(?P<comparison>计划\s*(?:与|和|跟|对比|对照|vs)\s*实际\s*差(?:了)?多少)"
    r"|(?P<gap>哪些产品\s*(?:没按计划完成|未按计划完成)|计划缺口(?:是多少|有多少)?)"
    r")\s*[?？。]?", re.IGNORECASE,
)
_PLAN_QTY_WORDS = ("产量", "数量", "kg", "公斤", "重量")

_DAY_WITH_COMPANION = re.compile(
    _MONTH_PREFIX + rf"哪(?:一)?天(?P<metric>[^，。？?]+?)(?P<rank>{_RANK_WORD})[？?，,]\s*"
    r"(?:是?多少[？?，,]\s*)?(?:当天|当日|同一天)(?P<companion>[^，。？?]+?)"
    r"(?:是?多少)(?P<unit>公斤|kg|千克|件|批|箱|吨|分钟|人)?[。？?]?", re.I,
)
_BATCH_TOTAL_QUESTION = re.compile(
    _MONTH_PREFIX + r"(?:一共|总共|合计|共)?(?:生产|完成)了?多少批[？?，,、]\s*"
    r"(?:总产量|良品(?:总)?产量)(?:是)?多少(?:公斤|kg|千克)?[。？?]?", re.I,
)


def _daily_source_answer(question: str, frame: pd.DataFrame, field_meta) -> Optional[RowLevelOutcome]:
    rank = _DAY_WITH_COMPANION.fullmatch(question.strip())
    batches = _BATCH_TOTAL_QUESTION.fullmatch(question.strip())
    match = rank or batches
    if not match or not frame.columns.is_unique:
        return None
    from smartbi.services.upload_summary_rows import summary_rows, summary_warning

    source_rows = len(frame)
    summary = summary_rows(frame, field_meta)
    retained = summary.retained_index(frame)
    if summary.ambiguous:
        return _ambiguous_total_refusal(frame, field_meta)
    frame = summary.details(frame)
    date_col, dates = _date_column(frame, field_meta)
    if dates is None or dates.duplicated().any() or (match["month"] and dates.dt.year.nunique() != 1):
        return None
    if match["month"]:
        dates = dates[dates.dt.month.eq(int(match["month"]))]
        frame = frame.loc[dates.index]
    if frame.empty:
        return None

    def column(labels, unit=""):
        if unit in {"公斤", "千克", "kg"}:
            unit = "kg|公斤|千克"
        candidates = [name for name in frame if _metric_base(name) in labels
                      and (not unit or re.search(unit, name, re.I))]
        return candidates[0] if len(candidates) == 1 else None

    count = column({"批次数", "生产批数", "生产批次", "生产批次数"})
    if rank:
        metric = column({rank["metric"].strip()})
        companion = column({rank["companion"].strip()}, (rank["unit"] or "").lower())
        if not metric or not companion:
            return None
        values = _to_num(frame[metric]).replace([float("inf"), -float("inf")], float("nan"))
        if _metric_base(metric) == "出成率":
            stopped = _to_num(frame[count]).eq(0) if count else pd.Series(False, index=frame.index)
            formula = derive_ratio_from_header(metric, frame.columns)
            if formula and "-" not in metric:
                inputs = frame[formula[1]].apply(_to_num)
                known = inputs.ge(0).all(axis=1) & inputs.lt(float("inf")).all(axis=1)
                stopped = inputs.eq(0).all(axis=1).where(known, stopped)
            values = values[~stopped]
            dates = dates.loc[values.index]
            if dates.empty:
                return RowLevelOutcome("text_listing", "所问日期范围内没有生产日，无法比较出成率。")
        if not values.notna().any():
            return None
        target = values.min() if rank["rank"] in _LOW_WORDS else values.max()
        winners = dates[values.eq(target)].sort_values()
        paired = _to_num(frame[companion]).replace([float("inf"), -float("inf")], float("nan"))
        metric_value = _fmt(float(target), pct=metric in _rate_cols(frame, [metric]))
        lines = [f"{date:%Y-%m-%d}，{_metric_base(metric)}{rank['rank']}，为 {metric_value}。"
                 + (f"当天{rank['companion']}为 {_fmt(float(paired.at[index]))} {rank['unit'] or ''}。"
                    if pd.notna(paired.at[index]) else f"当天{rank['companion']}未记录。")
                 for index, date in winners.head(MAX_TIE_ROWS).items()]
        if len(winners) > MAX_TIE_ROWS:
            lines.append(f"共有 {len(winners)} 天并列，仅列出前 {MAX_TIE_ROWS} 天。")
        if summary.uncertain:
            lines.append(summary_warning("zh-CN"))
        charts = []
        if metric != companion and values.notna().all() and paired.loc[dates.index].notna().all():
            from services.chart_builder import ChartBuilder
            from smartbi.services.question_chart import build_general_axis_chart

            daily = pd.DataFrame({date_col: dates.dt.strftime("%Y-%m-%d"),
                                  metric: values, companion: paired.loc[dates.index]}).sort_values(date_col)
            title = f"每日{_metric_base(metric)}与{_metric_base(companion)}"
            chart = build_general_axis_chart(ChartBuilder(), "line", daily.to_dict("records"), daily,
                                             date_col, [metric, companion], title)
            if chart.get("success"):
                from smartbi.services.upload_summary_rows import affected_total_columns

                if affected_total_columns(daily, [metric, companion], retained=retained):
                    chart["config"]["possibleTotalRow"] = True
                charts.append({"type": "line", "title": title, "option": chart["config"]})
        text = "\n".join(lines)
        selected = frame.loc[winners.head(MAX_TIE_ROWS).index]
        result = ExecResult(list(selected.columns), selected.values.tolist(), source_rows, len(dates))
        return RowLevelOutcome("computed", text=text, result=result, answer=text, charts=charts, direct_computed=True)

    good = column({"良品", "良品产量", "良品重量"}, "kg|公斤|千克")
    total_output = column({"总产量", "总生产量", "实产总量"}, "kg|公斤|千克")
    output = good if "良品" in question else total_output
    if not count or not output:
        return None
    counts = _to_num(frame[count])
    weights = _to_num(frame[output])
    if not (counts.notna() & counts.ge(0) & counts.mod(1).eq(0) & weights.ge(0)
            & weights.lt(float("inf"))).all():
        return None
    calendar = dates.dt.isocalendar()
    weeks = counts.groupby([calendar["year"], calendar["week"]]).sum()
    highest = weeks.max()
    leaders = "、".join(f"{year}-W{week:02d}" for year, week in weeks.index[weeks.eq(highest)])
    text = (f"共生产 {_fmt(int(counts.sum()))} 批，{_metric_base(output)}合计 {_fmt(float(weights.sum()))} kg。\n"
            f"{len(weeks)} 个有记录的 ISO 周平均 {_fmt(float(weeks.mean()))} 批，"
            f"最高单周 {_fmt(int(highest))} 批（{leaders}）。")
    if match["month"]:
        text += " 周批次仅计所问月份的日期，跨月周可能不完整。"
    if summary.uncertain:
        text += "\n" + summary_warning("zh-CN")

    rate_fields = [name for name in frame if _metric_base(name) == "出成率" and _FORMULA_RE.search(name)]
    if len(rate_fields) == 1 and "-" not in rate_fields[0]:
        formula = derive_ratio_from_header(rate_fields[0], frame.columns)
        if formula and all(re.search(r"kg|公斤|千克", field, re.I) for field in (*formula[0], *formula[1])):
            sums = {}
            for field in set(formula[0]) | set(formula[1]):
                values = _to_num(frame[field])
                if not (values.ge(0) & values.lt(float("inf"))).all():
                        return RowLevelOutcome("text_listing", text, direct_computed=True)
                sums[field] = values.sum()
            numerator, denominator = (sum(sums[field] for field in side) for side in formula)
            if denominator > 0 and numerator <= denominator:
                text += f"\n整体加权出成率 {_fmt(float(numerator / denominator), pct=True)}，按源表公式的分子、分母分别求和。"
    return RowLevelOutcome("text_listing", text, direct_computed=True)


def rule_based_plan(question: str, df: pd.DataFrame) -> Optional[tuple]:
    """('refuse', 指标名) | ('plan', 原始计划 dict) | None。

    1. 问「计划产量/计划数量」: 表里没有计划数量列 -> 有计划品项数就固定按品项数答 (并说明),
       没有就拒答; 不拿「实产良品」顶替。
    2. 问「没按计划完成/缺口」: 有 计划数+已产出数 成对列 -> 缺口 = 计划−已产出 逐行现算。
    """
    match = _PLAN_QUESTION_RE.fullmatch(question.strip())
    if not match:
        return None
    scope = _rule_month_filters(match, df)
    if scope is None:
        return None
    cols = [str(c) for c in df.columns]
    if match["quantity"]:
        has_qty = any("计划" in c and any(w in c for w in _PLAN_QTY_WORDS) and "外" not in c for c in cols)
        if not has_qty:
            pair = _plan_count_columns(cols)
            if not pair:
                return ("refuse", "计划产量")
            return ("plan", {
                "intent": "compute", "filters": scope, "sort_by": pair[0], "descending": True, "limit": 1,
                "note": f"原表计划没有数量列 (只有「{pair[0]}」), 按计划品项数回答, 不是计划产量; "
                        "不得拿实产良品顶替计划产量",
            })
    if match["comparison"]:
        pair = plan_item_count_columns(cols)
        if pair:
            gap = gap_column_name(pair)
            metrics = [
                {"name": "计划品项数合计", "func": "sum", "col": pair[0]},
                {"name": "已产出品项数合计", "func": "sum", "col": pair[1]},
            ]
            if gap in cols:
                metrics.append({"name": "缺口合计(计划-产出)", "func": "sum", "col": gap})
            metrics.append({"name": "品项达成率(按合计加权)", "func": "ratio", "num": [pair[1]], "den": [pair[0]]})
            outside = [c for c in cols if "计划外" in c and "数" in c]
            if len(outside) == 1:
                metrics.append({"name": "计划外品项数合计", "func": "sum", "col": outside[0]})
            return ("plan", {
                "intent": "compute", "metrics": metrics, "filters": scope,
                "note": f"原表计划没有数量, 按品项数回答: 达成率 = Σ{pair[1]} / Σ{pair[0]} (不是逐日达成率的平均); "
                        "不得给逐日均值或自行推算天数",
            })
    if match["gap"]:
        pair = _plan_count_columns(cols)
        if pair:
            gap = gap_column_name(pair)
            return ("plan", {
                "intent": "compute",
                "filters": [*scope, {"col": gap, "op": ">", "value": 0}],
                "sort_by": gap, "descending": True, "limit": 10,
                "note": f"缺口 = {pair[0]} − {pair[1]} (逐行现算, 不是计划数本身); "
                        "本表每行是一个时间段的品项数, 不含具体产品名",
            })
    return None


def parse_plan(text: str) -> Optional[dict]:
    if not text:
        return None
    t = text.strip()
    t = re.sub(r"^```(?:json)?\s*|\s*```$", "", t, flags=re.S)
    m = re.search(r"\{.*\}", t, flags=re.S)
    if not m:
        return None
    try:
        obj = json.loads(m.group(0))
    except (ValueError, TypeError):
        return None
    return obj if isinstance(obj, dict) else None


class PlanError(Exception):
    pass


class AggregateRowCount(PlanError):
    code = "aggregate_row_count"

    def __init__(self, col):
        self.col = col
        super().__init__(f"字段「{col}」存的是汇总数量，不能以记录行数代替所问数量")


def _resolve_col(name: Any, columns: Sequence[str]) -> str:
    if not isinstance(name, str) or not name.strip():
        raise PlanError("列引用必须是非空字符串")
    n = name.strip()
    if n in columns:
        return n
    low = [c for c in columns if c.lower() == n.lower()]
    if len(low) == 1:
        return low[0]
    if n in (WEEK_ROLLUP_COL, MONTH_SCOPE_COL):
        raise PlanError(f"字段不存在: {n}")
    sub = [c for c in columns if n and (n in c or c in n)]
    if len(sub) == 1:
        return sub[0]
    raise PlanError(f"字段不存在: {n}")


def _to_num(s: pd.Series) -> pd.Series:
    if s.dtype == object:
        s = s.astype(str).str.replace(",", "", regex=False).str.strip().str.rstrip("%")
    return pd.to_numeric(s, errors="coerce")


_FORMULA_RE = re.compile(r"[（(]\s*(.+)\s*[）)]\s*$")


def derive_ratio_from_header(col: str, columns: Sequence[str]) -> Optional[tuple]:
    """列头自带公式 (如 出成率(良品/(良品+废品+次品))) 时, 解出 (分子列, 分母列)。

    允许唯一前缀匹配 (良品 -> 良品kg)。解不出返回 None。
    """
    m = _FORMULA_RE.search(col)
    if not m or "/" not in m.group(1):
        return None
    body = m.group(1)
    num_s, _, den_s = body.partition("/")

    def tokens(expr: str) -> List[str]:
        return [t for t in re.split(r"[+\-()（）\s]+", expr) if t]

    def to_cols(toks: List[str]) -> Optional[List[str]]:
        out: List[str] = []
        for t in toks:
            cands = [c for c in columns if c != col and c.startswith(t)]
            if len(cands) != 1:
                return None
            out.append(cands[0])
        return out or None

    nc, dc = to_cols(tokens(num_s)), to_cols(tokens(den_s))
    if nc and dc:
        return nc, dc
    return None


def validate_plan(plan: dict, df: pd.DataFrame) -> dict:
    """校验并规范化计划; 任何字段对不上都抛 PlanError (不猜)。"""
    _plan_intent(plan)
    if "operation" in plan:
        if set(plan) - {"intent", "operation", "publish"}:
            raise PlanError("独立运算不能与普通或日级计划混用")
        if not df.columns.is_unique:
            raise PlanError("源表字段重名")
        return {"operation": _validate_operation(plan["operation"], df)}
    cols = [str(c) for c in df.columns]
    out: Dict[str, Any] = {"note": str(plan.get("note") or "").strip()}
    out["filters"] = []
    for f in _plan_list(plan, "filters"):
        if not isinstance(f, dict):
            raise PlanError("筛选条件必须是对象")
        op = f.get("op", "==")
        if op not in ("==", "!=", ">", ">=", "<", "<=", "outside", "contains", "notnull", "is_null", "present"):
            raise PlanError(f"不支持的筛选运算: {op}")
        col = _resolve_col(f.get("col"), cols)
        value = f.get("value")
        if op == "outside":
            if not isinstance(value, dict) or set(value) != {"lower", "upper"}:
                raise PlanError("outside 需要明确的上下限")
            lower, upper = (_numeric_literal(value[edge]) for edge in ("lower", "upper"))
            if lower is None or upper is None or lower > upper:
                raise PlanError("上下限必须是依序排列的有限数值")
            value = {"lower": lower, "upper": upper}
        elif isinstance(value, dict) and set(value) == {"column"} and op in (">", ">=", "<", "<="):
            value = {"column": _resolve_col(value["column"], cols)}
            if value["column"] == col:
                raise PlanError("阈值列必须与测量列不同")
        else:
            value = _filter_value(df[col], op, value, legacy=True)
        out["filters"].append({"col": col, "op": op, "value": value})
    out["group_by"] = [_resolve_col(g, cols) for g in _plan_list(plan, "group_by")]
    metrics = []
    for m in _plan_list(plan, "metrics"):
        if not isinstance(m, dict):
            raise PlanError("聚合项必须是对象")
        func = m.get("func", "sum")
        if func == "count_rows":
            _shape(m, "func name")
            func = "count"  # Existing detail-row reducer: no column, no non-null or distinct count.
        if func not in ("sum", "mean", "count", "min", "max", "nunique", "ratio", "difference"):
            raise PlanError(f"不支持的聚合: {func}")
        spec: Dict[str, Any] = {"func": func}
        if func == "ratio":
            spec["num"] = [_resolve_col(c, cols) for c in _plan_list(m, "num")]
            spec["den"] = [_resolve_col(c, cols) for c in _plan_list(m, "den")]
            if not spec["num"] or not spec["den"]:
                raise PlanError("ratio 缺分子/分母")
            spec["name"] = str(m.get("name") or "比率")
        elif func == "difference":
            _shape(m, "func name left right")
            spec["left"] = _operation_col(m.get("left"), df.columns)
            spec["right"] = _operation_col(m.get("right"), df.columns)
            if spec["left"] == spec["right"]:
                raise PlanError("差值需要两个不同的字段")
            spec["name"] = str(m.get("name") or "差值")
        else:
            if func == "count" and m.get("col") in (None, ""):
                spec["col"] = None
            else:
                spec["col"] = _resolve_col(m.get("col"), cols)
            spec["name"] = str(m.get("name") or f"{func}({spec['col'] or '行数'})")
        # A5: 对率列求平均 = 逐行比率的简单平均, 改为按列头公式加权。
        if func == "mean" and spec.get("col") and "率" in spec["col"]:
            derived = derive_ratio_from_header(spec["col"], cols)
            if derived:
                spec = {"func": "ratio", "num": derived[0], "den": derived[1],
                        "name": spec["name"],
                        "reweighted_from": spec["col"]}
        if spec["func"] == "ratio" and sorted(spec["num"]) == sorted(spec["den"]):
            raise PlanError("分子分母列与作用域相同，不能用同一口径除以自身")
        metrics.append(spec)
    out["metrics"] = metrics
    if plan.get("columns") is not None:
        if metrics:
            raise PlanError("汇总运算不能选择明细列")
        out["columns"] = list(dict.fromkeys(_resolve_col(c, cols) for c in _plan_list(plan, "columns")))
    if plan.get("include_total") is True:
        out["include_total"] = True
    if plan.get("include_group_share") is True:
        if not out["group_by"] or not metrics or any(m["func"] not in ("sum", "count") for m in metrics):
            raise PlanError("各组占比需要分组和可加指标")
        out["include_group_share"] = True
    sb = plan.get("sort_by")
    if sb is not None and not isinstance(sb, str):
        raise PlanError("排序列必须是字符串")
    out["sort_by"] = sb or None
    out["descending"] = bool(plan.get("descending", True))
    if plan.get("include_ties") is True:
        out["include_ties"] = True
    try:
        out["limit"] = max(1, min(int(plan.get("limit") or 10), MAX_RESULT_ROWS))
    except (TypeError, ValueError):
        out["limit"] = 10
    out["limit_explicit"] = bool(plan.get("limit"))
    out["sort_explicit"] = bool(plan.get("sort_by"))
    if plan.get("judgement") is True:
        out["judgement"] = True
    bb = plan.get("breakdown_by")
    out["breakdown_by"] = _resolve_col(bb, cols) if bb else None
    breakdown_groups = _plan_list(plan, "breakdown_groups")
    if breakdown_groups:
        if (not bb or not out["group_by"] or not metrics or metrics[0]["func"] not in ("sum", "count")
                or len(breakdown_groups) > 8
                or any(not isinstance(label, str) or not label.strip() for label in breakdown_groups)):
            raise PlanError("分项小计需要有效的分项原值、分组及可加指标")
        out["breakdown_groups"] = tuple(dict.fromkeys(breakdown_groups))
    if out["sort_by"]:
        known = set(cols) | {m["name"] for m in metrics}
        if out["sort_by"] not in known:
            out["sort_by"] = _resolve_col(out["sort_by"], cols)
    return out


def _plan_list(node, key):
    value = node.get(key)
    if value is None:
        return []
    if not isinstance(value, (list, tuple)):
        raise PlanError(f"{key} 必须是列表")
    return value


def _plan_intent(plan):
    if not isinstance(plan, dict):
        raise PlanError("计划必须是对象")
    intent = plan.get("intent", "compute")
    # Historical ordinary plans use "query" as an alias for "compute".
    allowed = ("compute",) if "operation" in plan else ("compute", "query", "none", "no_metric", "overview")
    if not isinstance(intent, str) or intent not in allowed:
        raise PlanError("计划 intent 无效")
    return intent


# ---------------------------------------------------------------------------
# 执行
# ---------------------------------------------------------------------------

@dataclass
class ExecResult:
    columns: List[str]
    rows: List[List[Any]]
    total_rows: int
    matched_rows: int
    filters_desc: List[str] = field(default_factory=list)
    notes: List[str] = field(default_factory=list)
    summary_uncertain: bool = False
    # Non-empty when the computed rows add an ambiguous total-like row to other rows: the answer must refuse.
    ambiguous_total: str = ""
    breakdown: Optional[str] = None
    group_by: List[str] = field(default_factory=list)
    mode: str = "rows"
    pct_cols: set = field(default_factory=set)
    code_cols: set = field(default_factory=set)
    totals: Dict[str, Any] = field(default_factory=dict)
    total_columns: Dict[str, str] = field(default_factory=dict)
    metric_functions: Dict[str, str] = field(default_factory=dict)
    breakdown_values: Optional[tuple[str, Any, list]] = None
    supplemental_facts: dict[str, list[UploadFact]] = field(default_factory=dict)
    verification_scope: Optional[tuple[pd.DataFrame, dict]] = field(default=None, repr=False, compare=False)
    all_group_labels: Optional[list] = None
    asks_total: bool = False
    hash_cols: set = field(default_factory=set)      # 整列带「#」转义前缀的编码列: 展示时去掉一个 #
    incomplete_pair_coverage: Optional[tuple[int, int, int]] = None
    facts: list[UploadFact] = field(default_factory=list)
    # Cells holding a blank marker (无 - — / 空) that no total counted, per measure column.
    skipped_cells: Dict[str, int] = field(default_factory=dict)
    # Display cut of a grouped result: groups in the table / groups shown / how they were ordered.
    group_count: int = 0
    group_shown: int = 0
    group_order: str = ""          # "time" | name of the sort column
    group_descending: bool = True
    group_order_func: str = ""     # server-side operation behind the ranking ("" for a plain column)
    group_order_col: str = ""      # server-side column behind the ranking
    possible_total_columns: set = field(default_factory=set)
    possible_total_groups: set = field(default_factory=set)
    group_ranked: bool = False     # the plan asked for an order/limit (a ranking), not a plain breakdown


def strip_code_hash(s: str) -> str:
    """去掉一个「#」转义前缀 (#21014C -> 21014C)。只对整列都带「#」的编码列调用 (见 hash_escaped_column)。"""
    value = s.strip()
    return value[1:] if len(value) > 1 and value.startswith("#") else s


def hash_escaped_column(s: pd.Series, role: Optional[dict] = None) -> bool:
    """兼容旧导入约定：明确命名的编码列，且所有非空值统一加了一个 #。"""
    if not is_code_column(str(s.name)) or not pd.api.types.is_string_dtype(s.dtype):
        return False
    if role and (role.get("is_measure") or role.get("is_time")):
        return False
    v = s.dropna().astype(str).str.strip()
    v = v[v != ""]
    return len(v) > 0 and bool(v.str.fullmatch(r"#[^#\s].*").all())


_MONTH_PREFIX_RE = re.compile(r"\d{4}-\d{2}(-\d{2})?")
_ISO_DATE_VALUE_RE = re.compile(
    r"\d{4}-\d{2}-\d{2}(?:[T ](?:[01]\d|2[0-3]):[0-5]\d"
    r"(?::[0-5]\d(?:\.\d+)?)?(?:Z|[+-](?:[01]\d|2[0-3]):?[0-5]\d)?)?"
)
_DATE_NAME_RE = re.compile(r"日期|(?<![A-Za-z])date(?![A-Za-z])", re.IGNORECASE)


def _has_date_role(s: pd.Series, role: Optional[dict]) -> bool:
    name = str(s.name)
    if is_code_column(name) or re.search(r"(?<![A-Za-z])sku(?![A-Za-z])", name, re.IGNORECASE):
        return False
    if role and role.get("is_time"):
        return True
    if role and (role.get("is_measure") or role.get("is_dimension")):
        return False
    return bool(_DATE_NAME_RE.search(name)) or pd.api.types.is_datetime64_any_dtype(s.dtype)


def _valid_date_prefix(s: pd.Series, value: str) -> bool:
    """仅对有效 ISO 日期值允许按月或按日匹配。"""
    return _is_iso_date_column(s) and pd.notna(pd.to_datetime(value, errors="coerce"))


def _is_iso_date_column(s: pd.Series) -> bool:
    values = s.dropna().astype(str).str.strip()
    if values.empty or not values.str.fullmatch(_ISO_DATE_VALUE_RE).all():
        return False
    dates = pd.to_datetime(values.str[:10], format="%Y-%m-%d", errors="coerce")
    return dates.notna().all()


class ValueNotFound(PlanError):
    """等值筛选的取值在该列里根本没出现 (多半是规划器把「10月」写成 日期=='2026-10' 这类)。"""


def _apply_filter(
    df: pd.DataFrame, f: dict, strict_values: bool = True, *,
    role: Optional[dict] = None, hash_escaped: bool = False,
) -> pd.Series:
    col, op, val = f["col"], f["op"], f["value"]
    s = df[col]
    if op in ("is_null", "present"):
        from smartbi.services.upload_ask.schema_card import present

        return ~present(s) if op == "is_null" else present(s)
    if op == "in":  # Internal scopes only, built from actual grouped keys.
        return s.isin(val)
    if op == "outside":
        values = s.map(_numeric_literal)
        return values.lt(val["lower"]) | values.gt(val["upper"])
    if isinstance(val, dict):
        values, limits = s.map(_numeric_literal), df[val["column"]].map(_numeric_literal)
        comparable = values.notna() & limits.notna()
        measured, threshold = values[comparable], limits[comparable]
        compare = {">": measured.gt, ">=": measured.ge, "<": measured.lt, "<=": measured.le}[op]
        return compare(threshold).reindex(s.index, fill_value=False)
    if op in ("==", "!=") and isinstance(val, str) and (
        pd.api.types.is_string_dtype(s.dtype) or pd.api.types.is_datetime64_any_dtype(s.dtype)
    ):
        sv0, v0 = s.astype(str).str.strip(), val.strip()
        if (_MONTH_PREFIX_RE.fullmatch(v0) and _has_date_role(s, role)
                and _valid_date_prefix(s, v0)):
            matches = s.notna() & (sv0.str[:len(v0)] == v0)
            if matches.any() or op == "!=" or not strict_values:
                return matches if op == "==" else ~matches
        if v0 and not (sv0 == v0).any():
            if hash_escaped and not v0.startswith("#"):
                m = sv0 == "#" + v0
                if m.any():
                    return m if op == "==" else ~m
            if strict_values and op == "==" and s.notna().any():
                uniq = list(dict.fromkeys(sv0[s.notna()].tolist()))
                shown = " / ".join(u[:20] for u in uniq[:12])
                raise ValueNotFound(
                    f"字段「{col}」没有取值「{v0}」(现有取值: {shown}{' …' if len(uniq) > 12 else ''})")
    if op == "notnull":
        return s.notna() & (s.astype(str).str.strip() != "")
    if op == "contains":
        return s.astype(str).str.contains(str(val), regex=False, na=False)
    if isinstance(val, Decimal):
        values = s.map(_numeric_literal)
        result = getattr(values, {"==": "eq", "!=": "ne", ">": "gt", ">=": "ge", "<": "lt", "<=": "le"}[op])(val)
        return result & values.notna()
    if isinstance(val, (int, float)) and not isinstance(val, bool):
        n = _to_num(s)
        return {"==": n == val, "!=": n != val, ">": n > val, ">=": n >= val,
                "<": n < val, "<=": n <= val}[op]
    sv = s.astype(str).str.strip()
    v = str(val).strip()
    if op == "==":
        return sv == v
    if op == "!=":
        return sv != v
    # A date-only boundary applies to the entire calendar day of a real date field.
    if re.fullmatch(r"\d{4}-\d{2}-\d{2}", v) and _has_date_role(s, role) and _valid_date_prefix(s, v):
        sv = sv.str[:10]
    # 日期时间边界与其他字符串仍按原始值比较。
    return {">": sv > v, ">=": sv >= v, "<": sv < v, "<=": sv <= v}[op].where(s.notna(), False)


def _metric_value(sub: pd.DataFrame, m: dict, roles=None):
    func = m["func"]
    if func == "difference":
        left, right, _ = _difference_values(sub, m, roles)
        return left - right if left is not None else None
    if func == "ratio":
        units = {_measure_values(sub, col, roles or {}, legacy=True).unit for col in m["num"] + m["den"]} - {""}
        if len(units) > 1:
            raise PlanError("不同源单位的比率需要显式量纲率与换算")
        columns = {col: _legacy_measure(sub, col, roles) for col in set(m["num"] + m["den"])}
        if any(not series.notna().any() for series in columns.values()):
            return None
        num = sum(columns[c].sum() for c in m["num"])
        den = sum(columns[c].sum() for c in m["den"])
        return None if not den else num / den
    if func == "count":
        return int(len(sub)) if m["col"] is None else int(sub[m["col"]].notna().sum())
    if func == "nunique":
        return int(sub[m["col"]].nunique(dropna=True))
    n = _legacy_measure(sub, m["col"], roles)
    if n.notna().sum() == 0:
        return None
    return float({"sum": n.sum, "mean": n.mean, "min": n.min, "max": n.max}[func]())


def _difference_values(frame, metric, roles):
    left, right = (_measure_values(frame, metric[side], roles or {}, legacy=True) for side in ("left", "right"))
    for side, measure in (("left", left), ("right", right)):
        if measure.issue:
            raise UnreadableReading(metric[side], measure.issue, measure.cells)
    if left.unit != right.unit or left.unit == "%":
        raise PlanError("差值需要使用相同的非百分比字段单位")
    if frame.empty or left.values.isna().any() or right.values.isna().any():
        return None, None, left.unit
    totals = (sum(Decimal(str(value)) for value in measure.values) for measure in (left, right))
    return (*totals, left.unit)


def _fmt(v: Any, pct: bool = False, code: bool = False, strip_hash: bool = False) -> str:
    if v is None or (isinstance(v, float) and pd.isna(v)):
        return "(空)"
    if code:  # 编码/ID 类列: 原样, 不加千分位, 不带 .0
        if isinstance(v, float) and v == int(v):
            return str(int(v))
        return strip_code_hash(str(v)) if strip_hash else str(v)
    if pct:
        return f"{v * 100:.2f}%"
    if isinstance(v, bool):
        return str(v)
    if isinstance(v, int):
        return str(v)
    if isinstance(v, float):
        return f"{v:,.2f}".rstrip("0").rstrip(".") if abs(v) < 1e15 else str(v)
    s = str(v)
    return s if len(s) <= 40 else s[:40] + "…"


@dataclass(frozen=True)
class UploadWindow:
    col: str
    start: date | None = None
    end: date | None = None
    weekdays: tuple[int, ...] = ()


@dataclass(frozen=True)
class UploadScope:
    col: str
    filters: tuple[tuple[str, str, Any], ...] = ()
    window: UploadWindow | None = None


@dataclass(frozen=True)
class UploadOperation:
    kind: Literal["share", "rate", "missing_count", "calendar", "unsupported_calendar"]
    numerator: UploadScope | None = None
    denominator: UploadScope | None = None
    aggregate: str = "sum"
    bucket: str = "none"
    coverage: str = "independent"
    source_unit: str = ""
    output_unit: str = ""


@dataclass(frozen=True)
class UploadOperand:
    scope: UploadScope
    matched_rows: int
    valid_rows: int
    value: Decimal | int | str | None
    covered_dates: tuple[str, str] | None
    unit: str = ""


@dataclass(frozen=True)
class UploadFact:
    id: str
    sheet: int | None
    source_fingerprint: str
    operation: str
    numerator: UploadOperand
    denominator: UploadOperand | None
    value: Decimal | int | str | None
    unit: str
    precision: int
    group: tuple[tuple[str, str], ...] = ()
    coverage: str = ""
    source_dates: tuple[str, str] | None = None
    unavailable: str = ""


def _shape(value, allowed):
    if not isinstance(value, dict) or set(value) - set(allowed.split()):
        raise PlanError("运算参数无效")
    return value


def _window(raw, columns):
    raw = _shape(raw, "col start end weekdays")
    bounds = []
    for key in ("start", "end"):
        value = raw.get(key)
        if value is None:
            bounds.append(None)
            continue
        if not isinstance(value, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", value):
            raise PlanError("日期边界须为 YYYY-MM-DD")
        try:
            bounds.append(date.fromisoformat(value))
        except ValueError as exc:
            raise PlanError("日期边界无效") from exc
    weekdays = raw.get("weekdays", [])
    if not isinstance(weekdays, list) or any(type(day) is not int or not 1 <= day <= 7 for day in weekdays):
        raise PlanError("星期须使用 ISO 1–7")
    start, end = bounds
    if start and end and start > end:
        raise PlanError("开始日期晚于结束日期")
    days = tuple(sorted(set(weekdays)))
    return UploadWindow(_operation_col(raw.get("col"), columns), start, end, () if len(days) == 7 else days)


def _numeric_literal(value):
    from smartbi.services.upload_ask.schema_card import numeric

    return None if isinstance(value, bool) else numeric(value)


def _filter_value(series, op, value, *, legacy=False):
    if op in ("notnull", "present", "is_null"):
        if value is not None:
            raise PlanError("空值谓词无需 value")
        return None
    if value is None and legacy and op in ("==", "!="):
        return None  # Keep the historical literal-equality behavior.
    if type(value) not in (str, int, float) or not str(value).strip():
        raise PlanError("无效的筛选值类型")
    if isinstance(value, float) and _numeric_literal(value) is None:
        raise PlanError("数值阈值必须有限")
    if op == "contains":
        if not isinstance(value, str):
            raise PlanError("contains 需要文本筛选值")
        return value
    numeric_column = pd.api.types.is_numeric_dtype(series.dtype) and not pd.api.types.is_bool_dtype(series.dtype)
    if not numeric_column and not _has_date_role(series, None):
        from smartbi.services.upload_ask.schema_card import present

        nonblank = series[present(series)]
        numeric_column = not nonblank.empty and nonblank.map(_numeric_literal).notna().all()
    if numeric_column:
        threshold = _numeric_literal(value)
        if threshold is None:
            raise PlanError(f"数值字段「{series.name}」的阈值必须是有效数字")
        return value if legacy and type(value) in (int, float) else threshold
    return value.strip() if isinstance(value, str) and not legacy else value


def _operation_col(name, columns):
    if not isinstance(name, str) or name not in columns:
        raise PlanError("独立运算列引用必须是源表字段名")
    return name


def _scope(raw, frame, common=None):
    columns = list(frame.columns)
    scope_filters = list(common.filters) if common else []
    filters = raw.get("filters", [])
    if not isinstance(filters, list):
        raise PlanError("filters 须为列表")
    for item in filters:
        item = _shape(item, "col op value")
        col, op, value = _operation_col(item.get("col"), columns), item.get("op"), item.get("value")
        if op in ("present", "is_null"):
            if "value" in item:
                raise PlanError("空值谓词无需 value")
        elif op not in ("==", "!=", ">", ">=", "<", "<=", "contains"):
            raise PlanError("无效的筛选条件")
        scope_filters.append((col, op, _filter_value(frame[col], op, value)))
    window = _window(raw["window"], columns) if "window" in raw else None
    if common and common.window:
        shared = common.window
        if window and window.col != shared.col:
            raise PlanError("共同和独立窗口须使用同一日期列")
        if window:
            start = max(filter(None, (shared.start, window.start)), default=None)
            end = min(filter(None, (shared.end, window.end)), default=None)
            days = tuple(sorted(set(shared.weekdays or range(1, 8)) & set(window.weekdays or range(1, 8))))
            if not days or (start and end and start > end):
                raise PlanError("共同和独立窗口不相交")
            window = UploadWindow(window.col, start, end, () if len(days) == 7 else days)
        else:
            window = shared
    return UploadScope(_operation_col(raw.get("col"), columns) if "col" in raw else "",
                       tuple(dict.fromkeys(scope_filters)), window)


def _same_scope(left, right):
    return (left.col == right.col and frozenset(left.filters) == frozenset(right.filters)
            and left.window == right.window)


def _validate_operation(raw, frame):
    if not isinstance(raw, dict):
        raise PlanError("需要独立运算参数")
    kind = raw.get("kind")
    if kind == "unsupported_calendar":
        _shape(raw, "kind")
        return UploadOperation(kind)
    if kind in ("share", "rate"):
        _shape(raw, "kind filters window numerator denominator" +
               (" coverage source_unit output_unit" if kind == "rate" else ""))
        common = _scope(raw, frame)
        left = _shape(raw.get("numerator"), "col filters window")
        right = _shape(raw.get("denominator"), "col filters window")
        _operation_col(left.get("col"), frame.columns)
        _operation_col(right.get("col"), frame.columns)
        numerator, denominator = _scope(left, frame, common), _scope(right, frame, common)
        if _same_scope(numerator, denominator):
            raise PlanError("分子分母列与作用域相同，不能用同一口径除以自身")
        if kind == "share":
            return UploadOperation(kind, numerator, denominator)
        coverage = raw.get("coverage")
        if coverage not in ("independent", "paired"):
            raise PlanError("率须注明有效行覆盖策略")
        source, output = (_rate_unit(raw.get(key)) for key in ("source_unit", "output_unit"))
        _rate_factor(source, output)
        return UploadOperation(kind, numerator, denominator, coverage=coverage, source_unit=source, output_unit=output)
    if kind == "missing_count":
        from smartbi.services.upload_ask.schema_card import ADDITIVE, present

        _shape(raw, "kind col filters window predicate counts")
        _operation_col(raw.get("col"), frame.columns)
        target = _scope(raw, frame)
        predicate = raw.get("predicate")
        if predicate not in ("is_null", "present"):
            raise PlanError("缺值计数须声明 is_null 或 present")
        counts = raw.get("counts")
        if counts not in (None, "rows"):
            raise PlanError("缺值计数的 counts 只能是 rows")
        # A quantity column can store the asked amount itself (未写批号趟次 0 / 2 / 5): counting its rows would
        # answer a different question. Only the planner knows which one was asked, so it must declare that the
        # asked amount is the number of record rows; without the declaration the plan stays refused (B418).
        if counts != "rows" and ADDITIVE.search(target.col):
            series = frame[target.col]
            populated = series[present(series)]
            # Legacy uploads can mark numeric totals as text dimensions. Check the cells too.
            if not populated.empty and populated.map(_numeric_literal).notna().all():
                raise AggregateRowCount(target.col)
        scope = UploadScope(target.col, (*target.filters, (target.col, predicate, None)), target.window)
        return UploadOperation(kind, scope, aggregate="count_rows")
    if kind == "calendar":
        _shape(raw, "kind col filters window aggregate bucket")
        _operation_col(raw.get("col"), frame.columns)
        scope = _scope(raw, frame)
        agg, bucket = raw.get("aggregate"), raw.get("bucket", "none")
        permitted = {"sum", "count", "nunique", "min", "max"}
        if scope.window and scope.col == scope.window.col:
            permitted.add("count_rows")
        if bucket == "none":
            permitted.update(("mean_day_total", "max_day_total", "min_day_total", "extremes_day_total"))
        if not scope.window or not isinstance(agg, str) or agg not in permitted or bucket not in ("none", "iso_week", "month"):
            raise PlanError("日历运算需要有效的日期窗口、运算与分桶")
        return UploadOperation(kind, scope, aggregate=agg, bucket=bucket)
    raise PlanError("不支持的独立运算")


# Registered units and their scales relative to the base unit of each dimension.
_RATE_UNITS = {
    "kg": ("mass", "1"), "g": ("mass", ".001"), "t": ("mass", "1000"),
    "s": ("time", "1"), "min": ("time", "60"), "h": ("time", "3600"),
    "kWh": ("energy", "1"), "Wh": ("energy", ".001"), "pcs": ("count", "1"),
}
_RATE_UNIT_ALIASES = {
    "公斤": "kg", "千克": "kg", "克": "g", "吨": "t", "秒": "s", "分钟": "min",
    "小时": "h", "minutes": "min", "minute": "min", "hours": "h", "hour": "h",
    "seconds": "s", "second": "s", "度": "kWh", "千瓦时": "kWh", "件": "pcs",
    **{unit.casefold(): unit for unit in _RATE_UNITS},
}


def _rate_unit(raw):
    terms = raw.split("/") if isinstance(raw, str) else []
    if len(terms) != 2 or any(term.strip().casefold() not in _RATE_UNIT_ALIASES for term in terms):
        raise PlanError("不支持的量纲率单位")
    return "/".join(_RATE_UNIT_ALIASES[term.strip().casefold()] for term in terms)


def _rate_factor(source, output):
    src_num, src_den = (_RATE_UNITS[unit] for unit in source.split("/"))
    out_num, out_den = (_RATE_UNITS[unit] for unit in output.split("/"))
    if src_num[0] != out_num[0] or src_den[0] != out_den[0]:
        raise PlanError("率的输入和输出单位量纲不一致")
    return Decimal(src_num[1]) / Decimal(out_num[1]) * Decimal(out_den[1]) / Decimal(src_den[1])


def _source_unit(frame, col, roles):
    return _measure_values(frame, col, roles, legacy=True).unit if col else ""


@dataclass(frozen=True)
class NumericMeasure:
    values: pd.Series
    unit: str
    issue: str = ""
    explicit_readings: bool = False
    skipped: int = 0          # blank-marker cells, treated as missing
    cells: int = 0            # cells behind the issue (unreadable cells / cells with a unit conflict)


# A cell that says "nothing here" is a missing value, not an unreadable reading.
_BLANK_MARKS = frozenset({"无", "-", "—", "–", "/", "空"})


def _is_blank_mark(value) -> bool:
    return isinstance(value, str) and unicodedata.normalize("NFKC", value).strip() in _BLANK_MARKS


def _notation_conflicts(series, has_value) -> int:
    """Cells written with a comma-grouped number in a column that also uses decimal points.

    "1,200" next to 43.2 can be twelve hundred or one point two: the column does not say, so no
    figure that depends on it is shown. A column that is consistent (all grouped, or no decimals) is read as before.
    """
    from smartbi.services.upload_ask.schema_card import GROUPED

    cells = series[has_value]
    text = cells.map(lambda v: v.strip() if isinstance(v, str) else None)
    # "1,200" (a comma and exactly three digits, no decimals) can be twelve hundred or one point two.
    ambiguous = text.map(lambda v: bool(v) and bool(re.fullmatch(r"[+-]?\d{1,3},\d{3}", v)))
    # A cell like "1,234.50" proves the comma is a thousands separator for the whole column.
    proven = text.map(lambda v: bool(v) and bool(GROUPED.fullmatch(v)) and "." in v)
    point = cells.map(lambda v: (isinstance(v, float) and v % 1 != 0)
                      or (isinstance(v, str) and bool(re.fullmatch(r"[+-]?\d*\.\d+", v.strip()))))
    return int(ambiguous.sum()) if ambiguous.any() and point.any() and not proven.any() else 0


class UnreadableReading(PlanError):
    """A measure column has cells that cannot be read as numbers: names the column, the cells and the code."""

    def __init__(self, col, code, cells):
        self.col, self.code, self.cells = col, code, cells
        super().__init__(f"字段「{col}」不可算（{code}，{cells} 格），{_FACT_UNAVAILABLE[code][0]}")


_SKIPPED_CELLS: ContextVar = ContextVar("upload_skipped_cells", default=None)
# Set by _execute_plan when its matched rows add an ambiguous total-like row (upload_summary_rows) to other rows.
_AMBIGUOUS_INCLUDED: ContextVar = ContextVar("upload_ambiguous_included", default=None)


_READING_WITH_UNIT = re.compile(r"^([+-]?(?:[\d,.]+)(?:[eE][+-]?\d+)?)\s*([^\d\s].*)$")


def _unit_parts(raw):
    # One normalisation for every unit comparison: full/half width, case,
    # and the registered aliases (kg = 千克 = 公斤). Different dimensions
    # stay different strings, so they are still refused as mixed units.
    key = unicodedata.normalize("NFKC", str(raw)).strip().casefold()
    return _RATE_UNIT_ALIASES.get(key, key)


def _measure_values(frame, col, roles, *, legacy=False):
    from smartbi.services.upload_ask.schema_card import present
    from smartbi.services.upload_daily_ask import _declared_unit, _UNIT_HEADER, _USES_ROW_UNIT

    series = frame[col]
    marks = series.map(_is_blank_mark).astype(bool)
    skipped = int((present(series) & marks).sum())
    has_value = present(series) & ~marks
    declared = roles.get(col, {}).get("unit") or _declared_unit(col)
    if not declared:
        suffix = re.search(r"[（(]([^()（）]+)[）)]\s*$", col)
        declared = _RATE_UNIT_ALIASES.get(suffix[1].strip().casefold(), "") if suffix else ""
    unit = _unit_parts(declared)
    row_columns = [name for name in frame if _UNIT_HEADER.fullmatch(name)]
    # A header that states its own unit is not overridden by a unit column that describes another column.
    uses_row_unit = not declared or roles.get(col, {}).get("uses_row_unit")
    if row_columns and uses_row_unit and has_value.any():
        row_units = frame.loc[has_value, row_columns].apply(lambda col: col.fillna("").map(_unit_parts))
        distinct = set(row_units.to_numpy().flat)
        if distinct != {""}:
            available = distinct - {""}
            if len(row_columns) > 1 or len(available) > 1 or (unit and available != {unit}) or ("" in distinct and not unit):
                return NumericMeasure(series[[]], unit, "mixed_units", skipped=skipped, cells=int(has_value.sum()))
            unit = unit or next(iter(available))

    if legacy and pd.api.types.is_numeric_dtype(series.dtype) and not pd.api.types.is_bool_dtype(series.dtype):
        values = _to_num(series).replace([float("inf"), -float("inf")], float("nan"))
        return NumericMeasure(values, unit, "invalid_reading" if (has_value & values.isna()).any() else "",
                              cells=int((has_value & values.isna()).sum()))

    has_explicit = False

    def parse(raw):
        nonlocal has_explicit
        value = _numeric_literal(raw)
        if value is not None:
            return value
        match = _READING_WITH_UNIT.fullmatch(str(raw).strip()) if isinstance(raw, str) else None
        if not match:
            return None
        magnitude, raw_unit = match.groups()
        value = _numeric_literal(magnitude)
        if value is None:
            return None
        source = _unit_parts(raw_unit)
        if source == unit and unit:
            has_explicit = True
            return value
        if source in _RATE_UNITS and unit in _RATE_UNITS:
            src_dim, src_scale = _RATE_UNITS[source]
            dst_dim, dst_scale = _RATE_UNITS[unit]
            if src_dim == dst_dim:
                has_explicit = True
                return value * Decimal(src_scale) / Decimal(dst_scale)
        return None

    values = series.map(parse)
    conflicting = _notation_conflicts(series, has_value)
    if conflicting:
        return NumericMeasure(series[[]], unit, "mixed_notation", skipped=skipped, cells=conflicting)
    invalid = has_value & values.isna()
    if legacy and invalid.any() and invalid.equals(has_value) and not unit and (
        series[has_value].astype(str).str.strip().str.fullmatch(r"[+\-]?[\d.,]+%").all()
    ):
        # Preserve homogeneous percentage text in existing plans.
        return NumericMeasure(_to_num(series), "%", skipped=skipped)
    return NumericMeasure(values, unit, "invalid_reading" if invalid.any() else "", has_explicit,
                          skipped=skipped, cells=int(invalid.sum()))


def _legacy_measure(frame, col, roles=None):
    measure = _measure_values(frame, col, roles or {}, legacy=True)
    if measure.issue:
        if measure.issue == "invalid_reading" and not measure.values.notna().any() and not _to_num(frame[col]).notna().any():
            return _to_num(frame[col])
        raise UnreadableReading(col, measure.issue, measure.cells)
    bag = _SKIPPED_CELLS.get()
    if bag is not None and measure.skipped:
        bag[col] = max(bag.get(col, 0), measure.skipped)
    if measure.explicit_readings:
        return pd.to_numeric(measure.values, errors="coerce")
    return _to_num(frame[col])


def _date_range(days):
    if days is None or not days.notna().any():
        return None
    return days.min().date().isoformat(), days.max().date().isoformat()


def _select_upload_scope(frame, scope, roles, hash_cols, source_days):
    days = source_days
    selected = pd.Series(True, index=frame.index)
    if scope.window:
        window = scope.window
        _, days = _date_column(frame[[window.col]], list(roles.values()), allow_missing=True)
        if days is None or not days.notna().any():
            raise PlanError(f"日期字段「{window.col}」没有有效日期")
        selected &= days.notna()
        if window.start:
            selected &= days.dt.date.ge(window.start)
        if window.end:
            selected &= days.dt.date.le(window.end)
        if window.weekdays:
            selected &= (days.where(selected).dt.weekday + 1).isin(window.weekdays)
    for col, op, val in scope.filters:
        selected &= _apply_filter(frame, {"col": col, "op": op, "value": val},
                                  role=roles.get(col), hash_escaped=col in hash_cols)
    return selected, days


def _fact_source(frame):
    from common.smartbi_analysis_cache import fingerprint

    columns = list(frame.attrs.get("source_columns", frame.columns))
    return frame.attrs.get("source_sheet"), fingerprint((columns, frame[columns].to_dict("records")))


def _upload_fact(source, operation, numerator, denominator, value, unit, precision, **kwargs):
    from common.smartbi_analysis_cache import fingerprint

    fact = UploadFact("", *source, operation, numerator, denominator, value, unit, precision, **kwargs)
    return replace(fact, id="upload-" + fingerprint(asdict(fact)))


def _scoped_ratio_fact(source, operation, num, den, unit, factor, issue, precision, **kwargs):
    reason = issue or ("no_coverage" if not num.valid_rows or not den.valid_rows else
                       "zero_denominator" if not den.value else "")
    value = None if reason else Decimal(str(num.value)) * factor / Decimal(str(den.value))
    return _upload_fact(source, operation, num, den, value, unit, precision, unavailable=reason, **kwargs)


def _execute_operation(frame, operation, roles, hash_cols, retained=()):
    from smartbi.services.upload_summary_rows import affected_total_columns
    from smartbi.services.upload_ask.schema_card import present

    affected = set()
    affected_groups = set()

    if operation.kind == "unsupported_calendar":
        return ExecResult([], [], len(frame), 0, mode="unsupported_calendar")
    # Distinct physical rows must remain distinct under paired coverage and bucket alignment.
    if not frame.index.is_unique:
        frame = frame.reset_index(drop=True)
    scope = operation.numerator
    _, source_days = _date_column(frame, list(roles.values()), allow_missing=True)
    mask, days = _select_upload_scope(frame, scope, roles, hash_cols, source_days)
    if len(retained):
        affected.update(affected_total_columns(frame.loc[mask], [scope.col], retained=retained))
    source = _fact_source(frame)

    def operand(side, rows, side_days, value, valid, unit=""):
        return UploadOperand(side, int(rows.sum()), valid, value,
                             _date_range(side_days[rows] if side_days is not None else None), unit)

    if operation.denominator:
        other = operation.denominator
        den_mask, den_days = _select_upload_scope(frame, other, roles, hash_cols, source_days)
        if len(retained):
            affected.update(affected_total_columns(frame.loc[den_mask], [other.col], retained=retained))
        left_measure = _measure_values(frame.loc[mask], scope.col, roles)
        right_measure = _measure_values(frame.loc[den_mask], other.col, roles)
        left_unit, right_unit = left_measure.unit, right_measure.unit
        issue = left_measure.issue or right_measure.issue
        covered = left_measure.values.notna().any() and right_measure.values.notna().any()
        if covered and not issue and operation.kind == "rate" and (left_unit, right_unit) != tuple(operation.source_unit.split("/")):
            raise PlanError("源列单位无法验证，不能计算量纲率")
        if covered and not issue and operation.kind == "share" and (
            left_unit != right_unit or (scope.col != other.col and not left_unit)
        ):
            raise PlanError("不同列的占比必须有一致的源单位")
        left, right = left_measure.values.dropna(), right_measure.values.dropna()
        if operation.coverage == "paired":
            # Pair only rows eligible on both sides and with two numeric values.
            paired = left.index.intersection(right.index)
            left, right = left.loc[paired], right.loc[paired]
        num = operand(scope, mask, days, sum(left) if len(left) and not issue else None, len(left), left_unit)
        den = operand(other, den_mask, den_days, sum(right) if len(right) and not issue else None, len(right), right_unit)
        unit = "%" if operation.kind == "share" else operation.output_unit
        factor = _rate_factor(operation.source_unit, operation.output_unit) if operation.kind == "rate" else 1
        facts = [_scoped_ratio_fact(source, operation.kind, num, den, unit, factor, issue, 2,
                                    coverage=operation.coverage, source_dates=_date_range(days))]
    elif operation.aggregate in ("mean_day_total", "max_day_total", "min_day_total", "extremes_day_total"):
        measure = _measure_values(frame.loc[mask], scope.col, roles)
        values = measure.values.dropna()
        dates = days.loc[values.index].dt.strftime("%Y-%m-%d")
        totals = values.groupby(dates).sum()
        reducer = operation.aggregate
        reducers = ("max_day_total", "min_day_total") if reducer == "extremes_day_total" else (reducer,)
        if measure.issue or totals.empty:
            outputs = [(reducer, None, None)]
        elif reducer == "mean_day_total":
            outputs = [(reducer, None, sum(totals) / len(totals))]
        else:
            outputs = []
            for stat in reducers:
                extreme = (max if stat == "max_day_total" else min)(totals)
                outputs.extend((stat, day, value) for day, value in totals.items() if value == extreme)
        facts = []
        for stat, day, value in outputs:
            rows = days.dt.strftime("%Y-%m-%d").eq(day) & mask if day else mask
            if day and affected and dates.loc[dates.index.isin(retained)].eq(day).any():
                affected_groups.add(((scope.window.col, day),))
            valid = int(dates.eq(day).sum()) if day else len(values)
            num = operand(scope, rows, days, value, valid, measure.unit)
            facts.append(_upload_fact(source, stat, num, None, value, measure.unit, 2,
                                      group=((scope.window.col, day),) if day else (),
                                      source_dates=_date_range(days),
                                      unavailable=measure.issue or ("no_coverage" if value is None else "")))
    else:
        if operation.bucket == "month":
            keys = days[mask].dt.strftime("%Y-%m")
        elif operation.bucket == "iso_week":
            iso = days[mask].dt.isocalendar()
            keys = iso.year.astype(str) + "-W" + iso.week.astype(str).str.zfill(2)
        else:
            keys = pd.Series("", index=frame.index[mask])
        facts = []
        for key in sorted(keys.unique()) if len(keys) else [""]:
            rows = mask & keys.reindex(frame.index).eq(key)
            values = frame.loc[rows, scope.col]
            agg = operation.aggregate
            unit = ""
            issue = ""
            if agg == "count_rows":
                valid = int(rows.sum())
                value, unit = valid, "rows"
            elif agg in ("count", "nunique"):
                data = values[present(values)]
                valid = len(data)
                value, unit = (valid if agg == "count" else data.nunique()), "rows" if agg == "count" else "distinct"
            elif agg in ("min", "max") and scope.window and scope.col == scope.window.col:
                data = days[rows]
                valid = len(data)
                value, unit = (getattr(data, agg)().date().isoformat() if valid else None), "date"
            else:
                measure = _measure_values(frame.loc[rows], scope.col, roles)
                data = measure.values.dropna()
                valid = len(data)
                issue, unit = measure.issue, measure.unit
                value = {"sum": sum, "min": min, "max": max}[agg](data) if valid and not issue else None
            numerator = operand(scope, rows, days, value, valid, unit)
            group = ((operation.bucket, key),) if key else ()
            if group and affected and frame.index[rows].isin(retained).any():
                affected_groups.add(group)
            facts.append(_upload_fact(source, agg, numerator, None, value, unit, 2 if isinstance(value, Decimal) else 0,
                                      group=group, source_dates=_date_range(days),
                                      unavailable=issue or ("no_coverage" if value is None else "")))
    return ExecResult(["value"], [[fact.value] for fact in facts], len(frame), int(mask.sum()),
                      mode="operation", facts=facts, possible_total_columns=affected,
                      possible_total_groups=affected_groups)


_FACT_LABELS = {
    "zh-CN": ("分子/取值", "分母", "条件", "请求窗口", "实际覆盖", "全表覆盖", "命中/有效行", "来源工作表", "结果"),
    "en-US": ("Numerator/input", "Denominator", "Filters", "Requested window", "Matched coverage", "Source coverage",
              "Matched/valid rows", "Source sheet", "Result"),
    "it-IT": ("Numeratore/dato", "Denominatore", "Filtri", "Intervallo richiesto", "Copertura selezionata",
              "Copertura della fonte", "Righe selezionate/valide", "Foglio di origine", "Risultato"),
}
_FACT_UNAVAILABLE = {
    "mixed_units": ("所选范围存在无法统一的行单位", "Incompatible units in the selected rows",
                    "Unità incompatibili nelle righe selezionate"),
    "invalid_reading": ("存在无法解析或与源单位不兼容的读数", "Invalid readings or incompatible source units",
                       "Valori non validi o incompatibili con l’unità della fonte"),
    "mixed_notation": ("同一列里数字的写法不一致（如千分位逗号与小数点混用）",
                       "The column mixes number notations (thousands comma and decimal point)",
                       "La colonna mescola notazioni numeriche (virgola delle migliaia e punto decimale)"),
    "no_coverage": ("不可算：没有有效数据", "Unavailable: no valid data", "Non calcolabile: mancano dati validi"),
    "zero_denominator": ("不可算：分母为零", "Unavailable: zero denominator", "Non calcolabile: denominatore zero"),
    "adjusted_workdays": ("无法确定调休工作日：当前数据不含调休工作日历",
                          "Adjusted workdays require a work calendar that is absent from the source",
                          "I giorni lavorativi compensativi richiedono un calendario assente dalla fonte"),
}


def _format_fact_number(value, unit, precision, locale="zh-CN", *, as_fraction=False):
    from smartbi.services.insights.chart_facts import format_fact_number

    if isinstance(value, str):
        return value
    if value is None:
        return "—"
    number = Decimal(str(value))
    if unit == "%" and as_fraction:
        number *= 100
    rendered = format_fact_number(number, precision, locale)
    if locale == "zh-CN":
        unit = {"rows": "行", "distinct": "项", "kWh/min": "度/分钟", "kWh/h": "度/小时"}.get(unit, unit)
    return rendered + ("%" if unit == "%" else f" {unit}" if unit else "")


def _fact_window(window):
    if window is None:
        return "—"
    days = f" ISO {','.join(map(str, window.weekdays))}" if window.weekdays else ""
    return f"{window.col} [{window.start or '…'}, {window.end or '…'}]{days}"


def render_upload_facts(facts, locale="zh-CN", *, for_prompt=False):
    labels = _FACT_LABELS.get(locale, _FACT_LABELS["zh-CN"])
    lang = {"en-US": 1, "it-IT": 2}.get(locale, 0)
    num, den, filters, window, covered, source_dates, rows, sheet, result = labels
    lines = []
    for fact in facts:
        value = ((("不可算", "Unavailable", "Non calcolabile")[lang] + " · " + _FACT_UNAVAILABLE[fact.unavailable][lang])
                 if fact.unavailable in {"mixed_units", "invalid_reading"} else
                 _FACT_UNAVAILABLE[fact.unavailable][lang] if fact.unavailable else
                 _format_fact_number(fact.value, fact.unit, fact.precision, locale,
                                     as_fraction=fact.operation in {"share", "ratio"}))
        group = " · ".join(f"{key}={val}" for key, val in fact.group)
        provenance = f" | {fact.id}" if for_prompt else ""
        lines.append(f"{result} · {fact.operation} {group} = {value}{provenance}")
        for label, operand in ((num, fact.numerator), (den, fact.denominator)):
            if operand is None:
                continue
            scope = operand.scope
            conditions = ", ".join(f"{col} {op}" + (f" {val!r}" if val is not None else "")
                                   for col, op, val in scope.filters)
            subtotal = _format_fact_number(operand.value, operand.unit, fact.precision, locale)
            lines.append(f"{label} {scope.col} = {subtotal} | {filters} {conditions or '—'} | "
                         f"{window} {_fact_window(scope.window)} | {covered} {operand.covered_dates or '—'} | "
                         f"{rows} {operand.matched_rows}/{operand.valid_rows}")
            if fact.value is not None and operand.valid_rows < operand.matched_rows:
                lines.append(("仅覆盖有效读数", "Partial coverage: valid readings only",
                              "Copertura parziale: solo valori validi")[lang] +
                             f" {operand.valid_rows}/{operand.matched_rows}")
        if fact.coverage:
            label = ("有效行策略", "Coverage strategy", "Criterio di copertura")[lang]
            lines.append(f"{label}: {fact.coverage}")
    if facts:
        source = facts[0]
        digest = f" | SHA-256 {source.source_fingerprint}" if for_prompt else ""
        lines.insert(0, f"{sheet} {source.sheet if source.sheet is not None else '—'}{digest}")
        if source.source_dates:
            lines.insert(1, f"{source_dates} {source.source_dates[0]} – {source.source_dates[1]}")
    return "\n".join(lines)


def execute_plan(df: pd.DataFrame, plan: dict, question: str = "",
                 field_meta: Optional[Sequence[dict]] = None, strict_values: bool = True) -> ExecResult:
    from smartbi.services.upload_summary_rows import ambiguous_total_note, summary_rows

    summary = summary_rows(df, field_meta)
    roles = {f.get("original_name"): f for f in (field_meta or [])}
    hash_cols = {c for c in df.columns if hash_escaped_column(df[c], roles.get(c))}
    if "operation" in plan:
        res = _execute_operation(summary.details(df), plan["operation"], roles, hash_cols,
                                 summary.retained_index(df))
        res.summary_uncertain = summary.uncertain
        if summary.ambiguous:
            # A share / ratio reads its operands over the table: an ambiguous total row may be in any of them.
            res.ambiguous_total = ambiguous_total_note(summary)
        return res
    bag: dict = {}
    included: list = []
    token = _SKIPPED_CELLS.set(bag)
    ambiguous_token = _AMBIGUOUS_INCLUDED.set(included)
    try:
        res = _execute_plan(df, plan, question, strict_values, roles, hash_cols, summary)
    finally:
        _SKIPPED_CELLS.reset(token)
        _AMBIGUOUS_INCLUDED.reset(ambiguous_token)
    res.skipped_cells = dict(bag)
    res.summary_uncertain = summary.uncertain
    if included:
        res.ambiguous_total = ambiguous_total_note(summary)
    res.asks_total = asks_total(question)
    res.code_cols = set(identifier_columns(res.columns, field_meta, df))
    res.hash_cols = res.code_cols & hash_cols
    if asks_week_on_non_week_table(question, df):
        res.notes.append(
            "当前数据源是按日表 (没有「周」列), 未按周汇总; 以下是按日结果, "
            "回答须明说「这张是按日表」, 不得把某一天说成某一周")
    elif (_WEEK_ASK_RE.search(question or "") and WEEK_ROLLUP_COL in df.columns
          and WEEK_ROLLUP_COL not in res.group_by):
        res.notes.append("本结果未按 ISO 周汇总，回答不得把逐日数据或全表合计当作周结果")
    return res


def _data_precision(values) -> int:
    """Places to show: at least 2, and as many as the data itself carries (at most 4), so 0.0032 stays 0.0032."""
    places = 2
    for value in values.dropna():
        value = float(value)
        if math.isfinite(value) and value % 1:
            places = max(places, min(4, -Decimal(repr(value)).as_tuple().exponent))
    return places


def _legacy_aggregate_facts(df, groups, metrics, filters, roles):
    source = _fact_source(df)
    _, days = _date_column(df, list(roles.values()), allow_missing=True)
    source_cover = _date_range(days)
    conditions = tuple((f["col"], f["op"], f["value"]) for f in filters)
    facts = []
    for group, sub, values in groups:
        coverage = _date_range(days.loc[sub.index] if days is not None else None)

        def operand(cols, value, valid, unit=""):
            return UploadOperand(UploadScope(" + ".join(cols), conditions), len(sub), valid, value, coverage, unit)

        for metric, value in zip(metrics, values):
            func = metric["func"]
            if pd.isna(value) or (isinstance(value, float) and not Decimal(str(value)).is_finite()):
                value = None
            den, unit = None, ""
            if func == "difference":
                left, right, unit = _difference_values(sub, metric, roles)
                valid = len(sub) if left is not None else 0
                num = operand([metric["left"]], left, valid, unit)
                den = operand([metric["right"]], right, valid, unit)
            elif func == "ratio":
                sides = []
                for names in (metric["num"], metric["den"]):
                    data = pd.concat([_legacy_measure(sub, name, roles) for name in names], axis=1)
                    valid = data.notna()
                    units = {_source_unit(sub, name, roles) for name in names} - {""}
                    sides.append(operand(names, float(data.sum().sum()) if valid.any().all() else None,
                                         int(valid.any(axis=1).sum()), next(iter(units)) if len(units) == 1 else ""))
                num, den = sides
                unit = "%"
            else:
                col = metric["col"]
                unit = ("rows" if func == "count" else "distinct" if func == "nunique" else _source_unit(sub, col, roles))
                count = (len(sub) if col is None else int(sub[col].notna().sum()) if func in ("count", "nunique")
                         else int(_legacy_measure(sub, col, roles).notna().sum()))
                num = operand([col] if col else [], value, count, unit)
            reason = ("zero_denominator" if func == "ratio" and den.value == 0 and num.value is not None
                      else "no_coverage") if value is None else ""
            precision = (0 if func in ("count", "nunique") else
                         _data_precision(_legacy_measure(sub, metric["col"], roles))
                         if func in ("sum", "mean", "min", "max") else 2)
            facts.append(_upload_fact(source, func, num, den, value, unit, precision, group=group,
                                      source_dates=source_cover, unavailable=reason,
                                      coverage="paired" if func == "difference" else "independent" if den else ""))
    return facts


def _breakdown_facts(df, parent, top_filters, top, column, metric, groups, details, named, roles):
    is_code = bool(identifier_columns([column], list(roles.values()), df))
    display = {key: _fmt(key, code=is_code) for key in groups}
    selected = [key for key, label in display.items() if label in named]
    chosen = named and len(selected) == len(named) and {display[key] for key in selected} == set(named)
    visible = list(dict.fromkeys([key for key, _, _ in details[:8]] + (selected if chosen else [])))
    amounts = {key: amount for key, amount, _ in details}
    facts = _legacy_aggregate_facts(
        df, [(parent.group + ((column, display[key]),), groups[key], [amounts[key]]) for key in visible],
        [metric], top_filters, roles,
    )
    if not chosen:
        return facts

    selected_scope = UploadScope(column, ((column, "in", tuple(selected)),))
    selected_mask, _ = _select_upload_scope(top, selected_scope, roles, set(), None)
    selected_frame = top[selected_mask]
    selected_filters = [*top_filters, {"col": column, "op": "in", "value": tuple(selected)}]
    [subtotal] = _legacy_aggregate_facts(
        df, [(parent.group, selected_frame, [_metric_value(selected_frame, metric, roles)])],
        [metric], selected_filters, roles,
    )
    source = (parent.sheet, parent.source_fingerprint)
    total_scope = replace(parent.numerator.scope,
                          filters=tuple((f["col"], f["op"], f["value"]) for f in top_filters))
    total = replace(parent.numerator, scope=total_scope)
    issue = subtotal.unavailable or parent.unavailable
    if subtotal.unit != total.unit:
        issue = "mixed_units"
    facts.extend((
        _upload_fact(source, "subtotal", subtotal.numerator, None, subtotal.value, subtotal.unit, subtotal.precision,
                     group=parent.group, source_dates=parent.source_dates, unavailable=subtotal.unavailable),
        _scoped_ratio_fact(source, "share", subtotal.numerator, total, "%", 1, issue, 1,
                           group=parent.group, source_dates=parent.source_dates, coverage="independent"),
    ))
    return facts


def _group_filters(filters, columns, keys):
    return [*filters, *({"col": col, "op": "in", "value": (key,)} for col, key in zip(columns, keys))]


def _execute_plan(df: pd.DataFrame, plan: dict, question: str, strict_values: bool,
                  roles: dict, hash_cols: set, summary) -> ExecResult:
    from smartbi.services.upload_summary_rows import total_label

    total = len(df)
    notes: List[str] = []
    if plan["note"]:
        notes.append(plan["note"])
    for m in plan["metrics"]:
        if m.get("reweighted_from"):
            notes.append(
                f"「{m['reweighted_from']}」不能逐行取平均, 已按其列头公式用全部行加权计算 "
                f"(Σ{'+'.join(m['num'])} / Σ{'+'.join(m['den'])})"
            )
    matched_mask = pd.Series(True, index=df.index)
    explicit_summary = pd.Series(False, index=df.index)
    fdesc: List[str] = []
    for f in plan["filters"]:
        col = f["col"]
        # 校验各条件在原表中的取值，再求交集；空交集是有效的计算结果。
        selected = _apply_filter(
            df, f, strict_values, role=roles.get(col), hash_escaped=col in hash_cols,
        )
        matched_mask &= selected
        values = f["value"] if f["op"] == "in" else [f["value"]]
        if summary.positions and f["op"] in {"==", "in", "contains"} and any(map(total_label, values)):
            explicit_summary |= selected & df[col].map(total_label)
        fdesc.append(f"{f['col']} {f['op']} {f['value']!r}" if f["op"] != "notnull"
                     else f"{f['col']} 非空")
    if summary.positions and (plan["metrics"] or plan["sort_by"] or asks_total(question)):
        matched_mask.iloc[list(summary.positions)] &= explicit_summary.iloc[list(summary.positions)].to_numpy()
    work = df[matched_mask] if fdesc or not matched_mask.all() else df
    matched = len(work)
    included = _AMBIGUOUS_INCLUDED.get()
    if included is not None and matched > 1:
        # an ambiguous total-like row computed together with other rows (filtering on its own value alone is fine)
        included.extend(row for row, *_ in summary.ambiguous if matched_mask.iloc[row])
    gb, metrics = plan["group_by"], plan["metrics"]
    pct_cols: set = set()

    if gb and metrics:
        # Per-group sums may have homogeneous units even when their grand total cannot.
        for metric in metrics:
            if metric["func"] in ("sum", "mean", "min", "max"):
                _legacy_measure(work, metric["col"], roles)
            elif metric["func"] == "ratio":
                for col in set(metric["num"] + metric["den"]):
                    _legacy_measure(work, col, roles)
        recs = []
        grouped_frames = {}
        for key, sub in work.groupby(gb, dropna=True, sort=False):
            key = key if isinstance(key, tuple) else (key,)
            grouped_frames[key] = sub
            recs.append(list(key) + [_metric_value(sub, m, roles) for m in metrics])
        cols = gb + [m["name"] for m in metrics]
        out = pd.DataFrame(recs, columns=cols)
        pct_cols = {m["name"] for m in metrics if m["func"] == "ratio"}
        sb = plan["sort_by"] if plan["sort_by"] in cols else (metrics[0]["name"])
        # Dates are compared as parsed dates. If any group's date cannot be read there is no time order:
        # the ranking below is used as before and nothing claims "in time order".
        when = None
        if len(gb) == 1 and not plan.get("all_week_groups") and _has_date_role(work[gb[0]], roles.get(gb[0])):
            parsed = pd.to_datetime(out[gb[0]], errors="coerce")
            if len(parsed) and parsed.notna().all():
                when = parsed
        date_sorted = when is not None and bool(plan.get("sort_explicit")) and plan["sort_by"] == gb[0]
        # No ranking asked for a listing or trend over dates: the latest points, oldest first.
        trend = (when is not None and not plan.get("sort_explicit") and not plan.get("limit_explicit")
                 and not plan.get("include_ties"))
        order_func = order_col = ""
        if date_sorted:
            # The planner's own order (column and direction) is followed as given.
            out = out.assign(_when=when).sort_values("_when", ascending=not plan["descending"], kind="stable")                 .drop(columns="_when")
            shown = out.head(min(plan["limit"], TIME_POINT_LIMIT) if plan.get("limit_explicit") else TIME_POINT_LIMIT)
            order_col = gb[0]
        elif trend:
            out = out.assign(_when=when).sort_values("_when", kind="stable").drop(columns="_when")
            shown = out.tail(TIME_POINT_LIMIT)
        else:
            out = out.sort_values(sb, ascending=not plan["descending"], na_position="last")
            shown = out if plan.get("all_week_groups") else out.head(plan["limit"])
            metric = next((m for m in metrics if m["name"] == sb), None)
            if metric:
                order_func = metric["func"]
                if order_func == "ratio":
                    order_col = "+".join(metric["num"]) + " / " + "+".join(metric["den"])
                elif order_func == "difference":
                    order_col = metric["left"] + " − " + metric["right"]
                else:
                    order_col = metric["col"] or ""
            else:
                order_col = sb
        if plan.get("include_ties") and 0 < len(shown) < len(out):
            boundary = shown[sb].iloc[-1]
            shown = out.loc[out.index.isin(shown.index) | out[sb].eq(boundary)]
        # astype(object): 混合 int/float 列 .values 会整体升成 float (编码 22002 -> 22002.0 -> 22,002)
        res = ExecResult(cols, shown.astype(object).values.tolist(), total, matched, fdesc, notes,
                         group_by=gb, mode="grouped", metric_functions={m["name"]: m["func"] for m in metrics},
                         group_count=len(out), group_shown=len(shown),
                         group_order="time" if trend else sb, group_descending=bool(plan["descending"]),
                         group_order_func=order_func, group_order_col=order_col,
                         group_ranked=bool(plan.get("sort_explicit") or plan.get("limit_explicit")
                                           or plan.get("all_week_groups")))
        code_groups = set(identifier_columns(gb, list(roles.values()), df))
        groups = []
        for row in res.rows:
            key = tuple(row[:len(gb)])
            labels = tuple((column, _fmt(value, code=True) if column in code_groups else str(value))
                           for column, value in zip(gb, key))
            groups.append((labels, grouped_frames[key], row[len(gb):]))
        if summary.uncertain or summary.ambiguous:
            from smartbi.services.upload_summary_rows import affected_total_columns

            retained = summary.retained_index(df)
            for labels, rows, _ in groups:
                affected = affected_total_columns(rows, rows.columns, retained=retained)
                if affected:
                    res.possible_total_columns.update(affected)
                    res.possible_total_groups.add(labels)
        res.facts = _legacy_aggregate_facts(
            df, groups, metrics, plan["filters"], roles)
        if plan.get("include_total") or plan.get("include_group_share"):
            whole_metrics = [metric for metric in metrics if metric["func"] in (
                {"sum", "count", "ratio", "difference"} if plan.get("include_total") else {"sum", "count"}
            )]
            values = [_metric_value(work, metric, roles) for metric in whole_metrics]
            total_facts = _legacy_aggregate_facts(df, [((), work, values)], whole_metrics, plan["filters"], roles)
            if plan.get("include_group_share"):
                additive_columns = {
                    i: whole for metric, whole in zip(whole_metrics, total_facts)
                    if metric["func"] in ("sum", "count")
                    for i in (metrics.index(metric),)
                }
                for index, row in enumerate(res.rows):
                    filters = _group_filters(plan["filters"], gb, row[:len(gb)])
                    conditions = tuple((f["col"], f["op"], f["value"]) for f in filters)
                    group_facts = res.facts[index * len(metrics):(index + 1) * len(metrics)]
                    for column, whole in additive_columns.items():
                        part = group_facts[column]
                        operand = replace(part.numerator, scope=replace(part.numerator.scope, filters=conditions))
                        issue = part.unavailable or whole.unavailable
                        if part.unit != whole.unit:
                            issue = "mixed_units"
                        share = _scoped_ratio_fact(
                            (part.sheet, part.source_fingerprint), "share", operand, whole.numerator, "%", 1, issue, 2,
                            group=part.group, source_dates=part.source_dates, coverage="independent",
                        )
                        res.supplemental_facts.setdefault(part.id, []).append(share)
            if plan.get("include_total"):
                res.facts.extend(total_facts)
        if len(gb) == len(metrics) == 1 and metrics[0]["func"] == "count" and metrics[0]["col"] is None:
            res.verification_scope = (work, metrics[0])
        if asks_total(question):
            res.all_group_labels = [label for group in gb for label in out[group].drop_duplicates()]
        res.notes.append(f"共 {len(out)} 个分组, 展示前 {len(shown)} 个")
        res.pct_cols = pct_cols
        for m in metrics:  # 一共/总共/合计: 全部分组的求和, 不是排名第一的那一项
            if m["func"] in ("sum", "count"):
                t = out[m["name"]].sum(skipna=True)
                res.totals[m["name"]] = int(t) if float(t) == int(t) else float(t)
                res.total_columns[m["name"]] = m["col"] or ""
        res.notes.append(f"全部 {len(out)} 个分组共 {matched} 行")
        if plan["breakdown_by"] and len(shown):
            bcol = plan["breakdown_by"]
            first = metrics[0]
            named = plan.get("breakdown_groups", ())
            if any(label not in question for label in named):
                raise PlanError("分项小计只允许使用用户点名的原值")
            top_rows = shown[shown[sb].eq(shown[sb].iloc[0])] if plan.get("include_ties") else shown.iloc[:1]
            for rank, row in enumerate(top_rows.astype(object).values.tolist()):
                top_key = tuple(row[:len(gb)])
                top = grouped_frames[top_key]
                by_component = dict(tuple(top.groupby(bcol, dropna=True, sort=False)))
                lines = [(key, _metric_value(sub, first, roles), len(sub)) for key, sub in by_component.items()]
                lines.sort(key=lambda t: (t[1] is None, -(t[1] or 0)))
                parent = res.facts[rank * len(metrics)]
                top_filters = _group_filters(plan["filters"], gb, top_key)
                res.supplemental_facts.setdefault(parent.id, []).extend(_breakdown_facts(
                    df, parent, top_filters, top, bcol, first, by_component, lines, named, roles,
                ))
                if rank == 0:
                    res.breakdown_values = (first["name"], parent.value, lines[:8])
                    res.breakdown = (
                        f"排名第一 ({', '.join(str(k) for k in top_key)}) 按「{bcol}」拆解 "
                        f"({first['name']}): "
                        + "; ".join(f"{b}={_fmt(v)} (行数 {c})" for b, v, c in lines[:8])
                    )
        return res

    if metrics:  # 无分组: 对筛选后全表求一行汇总
        if plan.get("plan_item_comparison") and matched:
            has_plan = _to_num(work[metrics[0]["col"]]).abs().lt(float("inf")).fillna(False)
            has_made = _to_num(work[metrics[1]["col"]]).abs().lt(float("inf")).fillna(False)
            paired = int((has_plan & has_made).sum())
            if paired != matched:
                return ExecResult([m["name"] for m in metrics], [[None] * len(metrics)],
                                  total, matched, fdesc, notes, mode="aggregate",
                                  incomplete_pair_coverage=(int(has_plan.sum()), int(has_made.sum()), paired))
        vals = [_metric_value(work, m, roles) for m in metrics]
        res = ExecResult([m["name"] for m in metrics], [vals], total, matched, fdesc, notes,
                         mode="aggregate", metric_functions={m["name"]: m["func"] for m in metrics})
        res.facts = _legacy_aggregate_facts(df, [((), work, vals)], metrics, plan["filters"], roles)
        if len(metrics) == 1 and metrics[0]["func"] in ("count", "sum") and vals[0] is not None:
            res.verification_scope = (work, metrics[0])
        res.pct_cols = {m["name"] for m in metrics if m["func"] == "ratio"}
        return res

    # 行模式: 返回整行 (argmax / argmin / 列出满足条件的行)
    sb = plan["sort_by"]
    show_cols = plan.get("columns") or [c for c in work.columns if not _is_long_text(work[c])]
    if sb:
        key = _to_num(work[sb]) if sb in work.columns else None
        if key is None:
            raise PlanError(f"排序字段不存在: {sb}")
        if key.notna().sum() == 0:  # 文本列: 按文本排
            key = work[sb].astype(str)
        nan_n = int(key.isna().sum())
        valid = work[key.notna()]
        key = key[key.notna()]
        order = key.sort_values(ascending=not plan["descending"], kind="stable").index
        ordered = valid.loc[order]
        head = ordered.head(plan["limit"])
        if not plan.get("columns") and len(head) and len(ordered) > len(head):
            thr = key.loc[head.index[-1]]
            ties = ordered[key.loc[ordered.index] == thr]
            extra = ties[~ties.index.isin(head.index)].head(MAX_TIE_ROWS)
            if len(extra):
                head = pd.concat([head, extra])
                notes.append(f"并列: 另有 {len(extra)} 行与末位同值 ({_fmt(thr)}), 已一并列出, "
                             "回答须把并列的行全部说出来, 不得只说其中一个")
        if nan_n:
            notes.append(f"排序字段「{sb}」有 {nan_n} 行为空, 已排除出比较 (不是 0)")
        shown = head[show_cols]
        res = ExecResult(show_cols, shown.values.tolist(), total, matched, fdesc, notes, mode="rows",
                         pct_cols=_rate_cols(work, show_cols))
        res.notes.append(f"按「{sb}」{'降序' if plan['descending'] else '升序'}取前 {plan['limit']} 行")
        if asks_total(question) and _to_num(work[sb]).notna().any():
            tot = float(_legacy_measure(work, sb, roles).sum())
            res.totals[f"{sb}合计"] = int(tot) if tot == int(tot) else tot
            res.total_columns[f"{sb}合计"] = sb
        return res
    shown = work[show_cols].head(plan["limit"] if plan.get("columns") else MAX_RESULT_ROWS)
    res = ExecResult(show_cols, shown.values.tolist(), total, matched, fdesc, notes, mode="rows",
                     pct_cols=_rate_cols(work, show_cols))
    if matched > len(shown):
        res.notes.append(f"命中 {matched} 行, 仅展示前 {len(shown)} 行")
    return res


def _rate_cols(work: pd.DataFrame, cols: Sequence[str]) -> set:
    """列头含「率」且是 0~1.5 的小数 -> 展示时同时给百分数, 避免 0.6875 被读成 0.69。"""
    out = set()
    for c in cols:
        if "率" in c:
            n = _to_num(work[c])
            if n.notna().any() and n.dropna().abs().max() <= 1.5:
                out.add(c)
    return out


def _is_long_text(s: pd.Series) -> bool:
    if s.dtype != object:
        return False
    v = s.dropna().astype(str)
    return len(v) > 0 and v.str.len().mean() > 60


def render_block(question: str, res: ExecResult) -> str:
    if res.mode == "unsupported_calendar":
        return _FACT_UNAVAILABLE["adjusted_workdays"][0]
    if res.mode == "operation":
        return ("## 全表精确计算事实\n"
                "使用同一事实的数值和口径，保留单位、窗口和覆盖。分子分母是计算依据，不能替代结果。\n"
                + render_upload_facts(res.facts, for_prompt=True))
    pct = res.pct_cols
    head = "| " + " | ".join(res.columns) + " |"
    sep = "|" + "---|" * len(res.columns)
    body = []
    for r in res.rows:
        body.append("| " + " | ".join(
            ("编码缺失" if (c in res.code_cols and (v is None or (isinstance(v, float) and pd.isna(v))))
             else _fmt(v, pct=(c in pct), code=(c in res.code_cols), strip_hash=(c in res.hash_cols)))
            for c, v in zip(res.columns, r)) + " |")
    lines = [
        f"## 全表精确计算结果 (权威: 服务端在该数据集全部 {res.total_rows} 行上计算)",
        "回答规则: 数字、日期、产品、机台等只能取自下表同一行, 不得改写、拼接别的行的字段、"
        "不得补充表里没有的日期/名称; 表里没有的信息直接说「数据里没有」。"
        "编码/编号/批号类的值原样书写, 不加千分位逗号。",
    ]
    if res.totals:
        tt = "; ".join(f"{k} = {_fmt(v)}" for k, v in res.totals.items())
        lines.append(f"全部分组合计 (所有行求和): {tt}")
        if res.asks_total:
            top = (f"; 排名第一的分组「{'/'.join(str(v) for v in res.rows[0][:len(res.group_by)])}」"
                   "只是最大项, 不是总数"
                   if res.mode == "grouped" and res.rows else "")
            lines.append(f"问题问的是「一共/总共/合计」: 总数以上面的合计为准{top}。")
    if res.filters_desc:
        lines.append("筛选条件: " + "; ".join(res.filters_desc))
    lines.append(f"命中 {res.matched_rows} / {res.total_rows} 行")
    lines += [head, sep] + body
    if not res.rows:
        lines.append("(无满足条件的行: 如实回答「没有」, 不要编造)")
    for n in res.notes:
        lines.append(f"口径: {n}")
    if res.summary_uncertain:
        from smartbi.services.upload_summary_rows import summary_warning

        lines.append(summary_warning("zh-CN"))
    if res.breakdown:
        lines.append(res.breakdown)
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------
# 回答校验: 「一共/总共」的总数必须是代码算的合计
# ---------------------------------------------------------------------------

_CLAUSE_SPLIT_RE = re.compile(r"(?<=[，,；;。！？!?\n])")
_SENTENCE_SPLIT_RE = re.compile(r"(?<=[；;。！？!?])|(?<=\.)(?=\s|$)")
_THOUSANDS_COMMA_RE = re.compile(r"(?<=\d),(?=\d)")
_PROTECT = "\x01"
_TOTAL_SCOPE_RE = re.compile(r"(?:全月|整月|全表)\s*(?:所有\s*)?|所有\s*")
_TOTAL_VERB = r"(?:一共|总共|合计|总计|共计|共)"
_CLAIM_NUMBER = r"(?P<number>[+-]?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?)"
_CLAIM_END = r"\s*[，,；;。.!！?？\n]?"
_UNIT_RE = re.compile(r"[（(]([^()（）]+)[）)]$|((?i:kg)|公斤|吨|元|卷|箱|分钟|台|批|人|次|件|个)$")
_LOCAL_TOTAL_MARKER_RE = re.compile(r"方面|其中|中的|这一类|的话")
_RANK_ANSWER_RE = re.compile(rf"(?:{_RANK_WORD})\s*的是\s*[「“\"]?\s*$")


def _group_total_topic(labels: Optional[list], answer: str) -> Optional[re.Pattern]:
    text = answer.casefold()
    names = {name for label in labels or [] if (name := str(label).strip()) and name.casefold() in text}
    if not names:
        return None
    group = "(?:" + "|".join(re.escape(name) for name in sorted(names, key=len, reverse=True)) + ")"
    return re.compile(rf"(?<![A-Za-z0-9_]){group}\s*[」”\"]?\s*[，,]$", re.IGNORECASE)


def _all_groups_prefix(claim: str, labels: Optional[list]) -> int:
    """An explicit enumeration qualifies only when it names every group exactly once."""
    if not labels or len(labels) < 2 or any(not isinstance(label, str) for label in labels):
        return 0
    names = [label.strip() for label in labels]
    if len(set(names)) != len(names) or any(not label or re.search(r"和|及|、", label) for label in names):
        return 0
    match = re.match(rf"(?P<groups>.+?)\s*(?={_TOTAL_VERB})", claim)
    if match and sorted(re.split(r"\s*(?:和|及|、)\s*", match["groups"])) == sorted(names):
        return match.end()
    return 0


_FOREIGN_TOTAL = {
    "it-IT": re.compile(
        r"^\s*(?:\*{1,2})?(?:in totale\s+(?:(?:sono stati (?:usati|prodotti|registrati)|sono|si contano)\s+)?"
        r"|il totale\s+(?:è\s+(?:di\s+)?|ammonta a\s+)|totale\s*:\s*)(?:\*{1,2})?"
        r"(?P<number>[+-]?(?:\d{1,3}(?:\.\d{3})+|\d+)(?:,\d+)?)\s+(?P<unit>[a-z]+)\s*[.!?]?\s*$", re.I,
    ),
    "en-US": re.compile(
        r"^\s*(?:\*{1,2})?(?:in total\s+|(?:the )?total\s+(?:is\s+|was\s+|amounts to\s+)|total\s*:\s*)"
        r"(?:\*{1,2})?(?P<number>[+-]?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?)\s+"
        r"(?P<unit>[a-z]+)\s*[.!?]?\s*$", re.I,
    ),
}
_FOREIGN_TOTAL_TRAILING = {
    "it-IT": re.compile(
        r"^\s*(?:(?:sono stat[ie] )?(?:usat[ie]|prodott[ie]|registrat[ie]|consumat[ie])\s+)?"
        r"(?P<number>[+-]?(?:\d{1,3}(?:\.\d{3})+|\d+)(?:,\d+)?)\s+(?P<unit>[a-z]+)"
        r"\s+in totale\s*[.!?]?\s*$", re.I,
    ),
    "en-US": re.compile(
        r"^\s*(?P<number>[+-]?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?)\s+(?P<unit>[a-z]+)"
        r"(?:\s+(?:were|was)\s+(?:used|produced|recorded|consumed))?\s+(?:in total|altogether)\s*[.!?]?\s*$", re.I,
    ),
}
_FOREIGN_TOTAL_UNITS = {
    "kg": {"it-IT": {"kg", "chilogrammi"}, "en-US": {"kg", "kilograms"}},
    "公斤": {"it-IT": {"kg", "chilogrammi"}, "en-US": {"kg", "kilograms"}},
    "卷": {"it-IT": {"rotolo", "rotoli"}, "en-US": {"roll", "rolls"}},
}


def _reconcile_foreign_total(answer: str, res: ExecResult, locale: str) -> tuple:
    def formatted(value):
        number = format(value, ".15g")
        return number.replace(".", ",") if locale == "it-IT" else number

    def value_of(match):
        raw = match["number"]
        return Decimal(raw.replace(".", "").replace(",", ".") if locale == "it-IT" else raw.replace(",", ""))

    def normalize_grouping(text):
        grouping = "." if locale == "it-IT" else ","
        return re.sub(r"(?<![\d.,'])\d{1,3}(?P<sep>[ \u00a0\u202f])\d{3}(?:(?P=sep)\d{3})*(?!\d|[ \u00a0\u202f]\d)",
                      lambda match: match[0].replace(match["sep"], grouping), text)

    if len(res.totals) == 1 and res.matched_rows == res.total_rows:
        name, value = next(iter(res.totals.items()))
        unit = _UNIT_RE.search(res.total_columns.get(name) or name)
        source_unit = (unit[1] or unit[2]).casefold() if unit else ""
        units = _FOREIGN_TOTAL_UNITS.get(source_unit, {}).get(locale, set())
        expected = Decimal(formatted(value).replace(",", "."))
        labels = [re.escape(str(label)) for label in res.all_group_labels or [] if str(label).strip()]
        groups = re.compile(r"(?<!\w)(?:" + "|".join(labels) + r")(?!\w)", re.I) if labels else None

        normalized = normalize_grouping(answer)
        match = _FOREIGN_TOTAL[locale].fullmatch(normalized)
        if match and match["unit"].casefold() in units and not (groups and groups.search(answer)):
            if value_of(match) == expected:
                return answer, False
            start, end = match.span("number")
            return f"{answer[:start]}{formatted(value)}{answer[end:]}", True

        stated_totals = []
        conjunction = "e" if locale == "it-IT" else "and"
        for sentence in _SENTENCE_SPLIT_RE.split(normalized):
            if groups and groups.search(sentence):
                continue
            for line in sentence.splitlines():
                first, *rest = re.split(rf",\s+(?:{conjunction}\s+)?|\s+{conjunction}\s+", line, flags=re.I)
                shared_scope = (locale == "it-IT" and re.match(r"\s*in totale\s+", first, re.I)
                                and _FOREIGN_TOTAL[locale].fullmatch(first))
                for i, clause in enumerate([first, *rest]):
                    match = _FOREIGN_TOTAL[locale].fullmatch(clause) or _FOREIGN_TOTAL_TRAILING[locale].fullmatch(clause)
                    if not match and i and shared_scope:
                        match = _FOREIGN_TOTAL[locale].fullmatch(f"in totale {clause.strip()}")
                    if match and match["unit"].casefold() in units:
                        stated_totals.append(value_of(match))
        if stated_totals and all(total == expected for total in stated_totals):
            return answer, False

    prefix = {"en-US": "Source total", "it-IT": "Totale della fonte"}[locale]
    lines = [f"{prefix} ({name}) = {formatted(value)}." for name, value in res.totals.items()]
    return append_program_correction(answer, "\n".join(lines), locale), True


def reconcile_answer_with_totals(answer: str, res: Optional[ExecResult], *, locale: str = "zh-CN") -> tuple:
    """Correct explicit totals with a uniquely identified metric."""
    if res is None or not res.asks_total or not res.totals or not answer:
        return answer, False

    if locale != "zh-CN":
        return _reconcile_foreign_total(answer, res, locale)
    protected = _THOUSANDS_COMMA_RE.sub(_PROTECT, answer)
    group_topic = _group_total_topic(res.all_group_labels, answer)
    parts = []
    for sentence in _SENTENCE_SPLIT_RE.split(protected):
        local = False
        for clause in _CLAUSE_SPLIT_RE.split(sentence):
            if not clause:
                continue
            part = clause.replace(_PROTECT, ",")
            parts.append((part, local))
            topic = group_topic.search(part) if group_topic else None
            local = local or bool(_LOCAL_TOTAL_MARKER_RE.search(part))
            # 「最大的是 X」回答的是排名子问，同句后续仍可给出全表合计。
            if topic and not _RANK_ANSWER_RE.search(part[:topic.start()]):
                local = True
    units = {}
    for name, column in res.total_columns.items():
        match = _UNIT_RE.search(column)
        if match:
            units[name] = (match[1] or match[2]).lower()

    seen = set()
    updated = []
    for index, (part, is_local) in enumerate(parts):
        if is_local:
            updated.append(part)
            continue
        claim_start = len(part) - len(part.lstrip())
        scope = _TOTAL_SCOPE_RE.match(part, claim_start)
        if scope:
            claim_start = scope.end()
            if "所有" in scope[0] and len(res.group_by) == 1:
                claim_start += _all_groups_prefix(part[claim_start:], res.all_group_labels)
        elif index != 0 or not part[claim_start:].startswith("总计"):
            updated.append(part)
            continue

        claim = part[claim_start:]
        candidates = {}
        for name, value in res.totals.items():
            unit = units.get(name)
            column = res.total_columns.get(name, "")
            aliases = {name}
            if unit:
                aliases.add(_UNIT_RE.sub("", column))
            if column in ("用量(卷)", "用量（卷）") and res.group_by == ["卷膜编码"]:
                aliases.add("卷膜用量")
            metric = "|".join(re.escape(alias) for alias in sorted(aliases - {""}, key=len, reverse=True))
            suffix = rf"(?:\s*{re.escape(unit)})?" if unit else ""
            named = rf"(?:{metric})\s*(?:{_TOTAL_VERB}\s*)?(?:[=:：为]|是)?\s*"
            match = re.fullmatch(named + _CLAIM_NUMBER + suffix + _CLAIM_END, claim, re.IGNORECASE)
            if match is None and unit and list(units.values()).count(unit) == 1:
                unnamed = rf"{_TOTAL_VERB}\s*(?:(?:使用了|用了|用掉了|为|是)\s*)?"
                match = re.fullmatch(unnamed + _CLAIM_NUMBER + rf"\s*{re.escape(unit)}" + _CLAIM_END,
                                     claim, re.IGNORECASE)
            if match:
                candidates[name] = (match, value)
        if len(candidates) == 1:
            name, (match, value) = next(iter(candidates.items()))
            left, right = match.span("number")
            if not _LOCAL_TOTAL_MARKER_RE.search(part[:claim_start + left]):
                seen.add(name)
                expected = _fmt(value)
                if float(match["number"].replace(",", "")) != float(expected.replace(",", "")):
                    part = part[:claim_start + left] + expected + part[claim_start + right:]
        updated.append(part)
    out = "".join(updated)
    # A requested total absent from the answer is supplied separately without editing an ambiguous claim.
    missing = [f"全表 {name} = {_fmt(v)}" for name, v in res.totals.items() if name not in seen]
    if missing:
        out = append_program_correction(out, "。\n".join(missing) + "。")
    return out, out != answer


def append_program_correction(answer: str, message: str, locale: str = "zh-CN") -> str:
    heading = {"zh-CN": "**更正（程序核对）**", "en-US": "Correction (source verification)",
               "it-IT": "Correzione (verifica dei dati)"}[locale]
    return f"{answer.rstrip()}\n\n{heading}\n{message}".lstrip()


def strip_code_separators(answer: str, res: Optional[ExecResult]) -> tuple:
    """回答里的编码/批号值被模型写成带千分位 (22,002) 时, 改回原样 (22002)。

    只改结果表里标识列出现过的值, 不碰同样位数的普通数量。返回 (新回答, 是否改了)。
    """
    if res is None or not answer or not res.code_cols:
        return answer, False
    values = set()
    for r in res.rows:
        for c, v in zip(res.columns, r):
            if c in res.code_cols and v is not None and not (isinstance(v, float) and pd.isna(v)):
                t = _fmt(v, code=True, strip_hash=c in res.hash_cols)
                if t.isdigit() and len(t) >= 4:
                    values.add(t)
    out = answer
    for t in sorted(values, key=len, reverse=True):
        grouped = f"{int(t):,}"
        out = re.sub(r"(?<![\d.,])" + re.escape(grouped) + r"(?![\d]|,\d|\.\d)(?!\s*(?:kg|KG|公斤|吨|元|%|个|卷|箱|分钟|台|批|人|天|次|趟))", t, out)
    return out, out != answer


# ---------------------------------------------------------------------------
# 总入口
# ---------------------------------------------------------------------------

@dataclass
class RowLevelOutcome:
    kind: str                      # refuse | text_listing | computed | uncomputed | none
    text: str = ""                 # refuse/text_listing: 完整答复; computed/uncomputed: 注入提示词的段落
    plan: Optional[dict] = None
    result: Optional[ExecResult] = None
    answer: Optional[str] = None  # 可直接发布的确定性正文
    charts: List[dict] = field(default_factory=list)
    blocks: Optional[dict] = None
    missing: Optional[str] = None
    facts: list[UploadFact] = field(default_factory=list)
    direct_computed: bool = False
    exact_plan: bool = False
    native_refusal: bool = False
    overview: bool = False          # 规划器显式选择 intent="overview"（kind 仍为 none）
    refusal: Optional[dict] = None  # 拒答的具体原因：{"code", "col", "cells", "detail"}


def _missing_iso_week(df, plan):
    """Validate only the planner's typed filter against actual ISO week labels."""
    filters = [(item["col"], item["op"], item["value"]) for item in plan.get("filters", ())]
    if operation := plan.get("operation"):
        for scope in (operation.numerator, operation.denominator):
            if scope:
                filters.extend(scope.filters)
    for col, op, value in filters:
        if op not in ("==", "contains") or not isinstance(value, str) or not re.fullmatch(_ISO_WEEK_LABEL, value):
            continue
        labels = df[col].dropna().astype(str).str.strip()
        if labels.empty or not labels.str.fullmatch(_ISO_WEEK_LABEL).all():
            continue
        weeks = sorted(set(labels))
        if any(w == value or (len(value) == 3 and w.endswith(value)) for w in weeks):
            continue
        if len({w[:-3] for w in weeks}) != 1:
            continue
        if len(weeks[0]) == 3 and len(value) > 3:
            continue
        contiguous = int(weeks[-1][-2:]) - int(weeks[0][-2:]) + 1 == len(weeks)
        covered = f"{weeks[0]}–{weeks[-1][-3:]}" if contiguous and len(weeks) > 1 else ", ".join(weeks)
        return {"code": "missing_week", "col": value, "detail": covered}
    return None


def _refusal_of(error) -> dict:
    return {"code": getattr(error, "code", "plan_invalid"), "col": getattr(error, "col", None),
            "cells": getattr(error, "cells", 0), "detail": str(error)}


def _production_detail_answer(
    question: str, df: pd.DataFrame, field_meta: Optional[Sequence[dict]],
) -> Optional[RowLevelOutcome]:
    match = _PRODUCTION_DETAIL_QUESTION.fullmatch(question.strip())
    if match is None:
        return None
    code, status, weight = "产品编码", "结论", "实产良品kg"
    if not {code, status, weight}.issubset(df.columns):
        return None
    from smartbi.services.upload_summary_rows import summary_rows, summary_warning

    summary = summary_rows(df, field_meta)
    if summary.ambiguous:
        return _ambiguous_total_refusal(df, field_meta)
    df = summary.details(df)
    _, dates = _date_column(df, field_meta)
    if dates is None or (match["month"] and dates.dt.year.nunique() != 1):
        return None

    month = match["month"]
    scope = f"{month}月" if month else "当前数据中"
    label = "计划了未生产" if match["miss"] else "计划外生产"
    selected = df[status].eq(label)
    if month:
        selected &= dates.dt.month.eq(int(month))
    work = df.loc[selected]
    limit = min(int(match["limit"] or MAX_RESULT_ROWS), MAX_RESULT_ROWS)
    roles = {f.get("original_name"): f for f in (field_meta or [])}
    strip_hash = hash_escaped_column(df[code], roles.get(code))
    codes = work[code].map(lambda v: _fmt(v, code=True, strip_hash=strip_hash)
                           if pd.notna(v) and str(v).strip() else None)

    def display_code(value):
        return _TEXT_MARKDOWN_CHARS.sub(r"\\\g<0>", value) if value else "编码缺失"

    if match["miss"]:
        counts = codes.value_counts(sort=False).sort_values(ascending=False, kind="stable")
        lines = [f"{scope}有 {len(work)} 条计划了未生产的记录，涉及 {len(counts)} 个产品编码。"]
        if not counts.empty:
            top = "、".join(display_code(c) for c in counts[counts.eq(counts.iloc[0])].head(limit).index)
            lines.append(f"次数最多：{top}（{counts.iloc[0]} 次）。")
        shown = counts.head(limit)
        lines.extend(f"- {display_code(c)}：{n} 次" for c, n in shown.items())
        missing = int(codes.isna().sum())
        if missing:
            lines.append(f"另有 {missing} 条记录缺少产品编码。")
        result = ExecResult([code, "次数"], list(shown.items()), len(df), len(work),
                            group_by=[code], mode="grouped", code_cols={code})
        available = len(counts)
    else:
        weights = _to_num(work[weight])

        def kg(value):
            return f"{value:,.2f}".removesuffix("0") + " kg"

        lines = [f"{scope}共有 {len(work)} 笔计划外生产。"]
        if weights.notna().any():
            prefix = "良品合计" if weights.notna().all() else "有重量记录的良品合计"
            lines.append(f"{prefix} {kg(weights.sum())}。")
        entries = zip(dates.loc[selected].dt.date, codes, weights)
        lines.extend(
            f"- {day} · {display_code(c)} · {kg(w) if pd.notna(w) else '重量缺失'}"
            for day, c, w in islice(entries, limit)
        )
        result = None
        available = len(work)
    if available > limit:
        lines.append(f"以上列出前 {limit} 项，共 {available} 项。")
    if summary.uncertain:
        lines.append(summary_warning("zh-CN"))
    return RowLevelOutcome("computed", result=result, answer="\n".join(lines), direct_computed=True)


def _plan_item_comparison_answer(res: ExecResult, month: Optional[str]) -> str:
    scope = f"{month}月" if month else "当前数据"
    if not res.matched_rows:
        return f"{scope}没有计划品项记录。"
    if res.incomplete_pair_coverage is not None:
        planned_rows, made_rows, paired_rows = res.incomplete_pair_coverage
        period = "完整月份" if month else "当前数据范围"
        return (f"{scope}共 {res.matched_rows} 条记录，计划品项数有值 {planned_rows} 条，"
                f"计划内已产出数有值 {made_rows} 条，两列均有值 {paired_rows} 条。"
                f"记录中有缺失或不可用的数值，无法计算{period}的缺口和达成率。")
    planned, made, gap, rate, *outside = res.rows[0]
    if planned is None or made is None or gap is None or gap != planned - made:
        return f"{scope}的计划品项数或计划内已产出数缺失，无法计算缺口。"
    answer = f"{scope}计划 {_fmt(planned)} 个品项，计划内已产出 {_fmt(made)} 个，缺口 {_fmt(gap)} 个。"
    answer += f"计划品项达成率为 {_fmt(rate, pct=True)}。" if rate is not None else "计划品项数为 0，达成率不适用。"
    if outside and outside[0] is not None:
        answer += f"\n\n另有 {_fmt(outside[0])} 个计划外生产品项，单独统计。达成率以计划内已产出数和计划数计算。"
    return answer


def _plan_item_week_answer(res: ExecResult, descending: bool, month: Optional[str]) -> tuple[str, list]:
    valid = [r for r in res.rows if pd.notna(r[1])]
    excluded = [r[0] for r in res.rows if pd.isna(r[1])]
    scope = f"{month}月内" if month else "当前数据中"
    if res.group_by == [WEEK_ROLLUP_COL]:
        scope = f"按日表汇总到周后，{scope}"
    rank = "最高" if descending else "最低"
    lines = []
    if valid:
        best_rate = valid[0][1]
        for week, rate, made, planned in valid:
            if rate != best_rate:
                break
            lines.append(f"{scope}，{week} 的计划品项达成率{rank}，为 {_fmt(rate, pct=True)}"
                         f"（{_fmt(made)}/{_fmt(planned)}，缺口 {_fmt(planned - made)} 个品项）。")
    else:
        lines.append(f"{scope}没有可比较计划品项达成率的周。")
    if excluded:
        lines.append(f"{'、'.join(excluded)} 的原表计划品项数为空或为 0，已排除排名。")
        res.notes.append(f"分母为零或为空的周有 {len(excluded)} 行为空，不参与排名")
    if not valid:
        return "\n".join(lines), []

    weeks = sorted(res.rows, key=lambda r: r[0])
    rates = {r[0]: round(r[1] * 100, 2) for r in valid}
    title = "各周计划品项达成率"
    chart = {"type": "bar", "title": title, "option": {
        "tooltip": {"trigger": "axis"},
        "xAxis": {"type": "category", "name": "周", "data": [r[0] for r in weeks]},
        "yAxis": {"type": "value", "name": "%", "axisLabel": {"formatter": "{value}%"}},
        "series": [{"type": "bar", "name": _PLAN_ITEM_RATE, "data": [rates.get(r[0]) for r in weeks]}],
    }}
    return "\n".join(lines), [chart]


UNRESOLVED_CONDITION_NOTE = "无法识别条件「{condition}」：表里没有可对应的字段或取值，因此没有计算。请改用表里已有的字段或取值提问。"
UNRESOLVED_CONDITION_GENERIC = "问题里的限定条件"


def _unresolved_condition_name(condition) -> str | None:
    """Return a display name when the planner marked any unresolved condition, else None.

    Any non-empty marker counts, whatever its JSON type: a planner that answers ["夜班"], {"班次": "夜班"}
    or true still told us it could not bind a restriction, and computing over every row would answer a
    different question. Only absent / blank / empty / false markers let the plan compute.
    """
    if condition is None or condition is False:
        return None
    if isinstance(condition, str):
        return condition.strip() or None
    if isinstance(condition, (list, tuple, set, dict)):
        if not _has_marker(condition):
            return None
        names = _scalar_names(condition)
        # Never show a Python repr to the customer: only plain scalar values become names.
        return "、".join(dict.fromkeys(names)) if names else UNRESOLVED_CONDITION_GENERIC
    return UNRESOLVED_CONDITION_GENERIC


def _has_marker(value) -> bool:
    """True when a container holds anything other than blanks / empty containers / None / False."""
    if value is None or value is False:
        return False
    if isinstance(value, str):
        return bool(value.strip())
    if isinstance(value, dict):
        return bool(value)  # any key at all is the planner naming a restriction: refuse (safer than a wrong number)
    if isinstance(value, (list, tuple, set)):
        return any(_has_marker(item) for item in value)
    return True


def _scalar_names(value) -> list[str]:
    """Plain text values only (numbers / bools / None carry no readable name)."""
    if isinstance(value, bool) or value is None:
        return []
    if isinstance(value, str):
        return [value.strip()] if value.strip() else []
    if isinstance(value, dict):
        return [name for item in value.values() for name in _scalar_names(item)]
    if isinstance(value, (list, tuple, set)):
        return [name for item in value for name in _scalar_names(item)]
    return []


# ---------------------------------------------------------------------------
# Post-check: a value the question names must show up in the plan the model wrote.
# Runs only after the planner answered; it never reads the sentence for intent and never changes the plan.
# ---------------------------------------------------------------------------

DROPPED_VALUE_NOTE = ("问题里提到「{value}」，但本次计算没有按它筛选或分组，因此没有计算。"
                      "请把条件写成表里已有的字段和取值再问一次。")
# Only these plan positions count as "the plan uses a value": the value side of a filter / compared items,
# the dimension a result is grouped by, and the table column a measure is read from. Names the model invents
# (metrics[].name, sort_by, alias, note) never count.
_PLAN_VALUE_KEYS = frozenset({"value", "values", "items", "in", "compare", "groups", "breakdown_groups"})
_PLAN_DIMENSION_KEYS = frozenset({"group_by", "group_col", "breakdown_by", "by", "dimension"})
_PLAN_SOURCE_COLUMN_KEYS = frozenset({"col", "num", "den", "metric", "column"})
_NUMBER_OR_DATE = re.compile(r"[\d\s.,:/\-+%年月日号时分秒]+")
_VALUE_COLUMN_MAX_UNIQUE = 500
_VALUE_MAX_LEN = 24


def _is_summary_label(value: str, *, observed_detail: bool) -> bool:
    """合计 / Total / 平均 ... rows of an upload are summary rows, not categories a question can name.

    Only the existing shared recognisers: upload_summary_rows (合计/总计/小计/Total, 平均 ...) and the chart
    label recogniser (Totale / Subtotale / 本页小计 / Grand Total ...). No list of its own.
    """
    from smartbi.services import upload_summary_rows as summary
    from smartbi.services.insights.chart_facts import is_summary_label

    return (summary.total_label(value) or (not observed_detail and summary._label(value) in summary._AVERAGES)
            or is_summary_label(value))


def _category_columns(df: pd.DataFrame, field_meta: Optional[Sequence[dict]]) -> list:
    """Text columns of this table that are not declared as time.

    A column declared as a measure is skipped only through its dtype: the header classifier calls 产量状态 / 成本中心
    measures by keyword, but a text column holds categories whatever its header says, so it is still checked.
    """
    roles = {f.get("original_name"): f for f in (field_meta or [])}
    out = []
    for col in df.columns:
        role = roles.get(col) or roles.get(str(col)) or {}
        series = df[col]
        if role.get("is_time"):
            continue
        if not (pd.api.types.is_object_dtype(series) or pd.api.types.is_string_dtype(series)
                or isinstance(series.dtype, pd.CategoricalDtype)):
            continue  # numeric / bool / datetime dtype: a real measure (or time), never a named category
        out.append(col)
    return out


def _blank(series: pd.Series) -> pd.Series:
    return series.isna() | series.astype(str).str.strip().eq("")


def _summary_row_mask(df: pd.DataFrame, field_meta: Optional[Sequence[dict]], text_cols: list):
    """Rows that are summary rows by the table's own structure, whatever their label language.

    1. rows the shared detector (upload_summary_rows.summary_rows) verified as totals;
    2. a row whose label is the only filled category cell while the other category columns are filled elsewhere
       (Totale / Grand Total / 汇总 rows leave 车间 / 班次 blank);
    3. with a single category column (so 2 cannot apply): the first or last row, in a table of at least 4 rows,
       whose every readable measure equals the sum of all other rows (a trailing / leading grand total);
    4. a group subtotal (一车间小计 / Totale Linea 1 / Subtotale with 车间 / Reparto filled): a row that leaves a real
       category column blank, and for one of its filled cells (the label), every readable measure equals the sum
       of at least two other rows that agree with it on all its other filled cells and fill the blank column.
    """
    import numpy as np

    from smartbi.services import upload_summary_rows as summary

    size = len(df)
    mask = np.zeros(size, dtype=bool)
    found = summary.summary_rows(df, field_meta)
    if found.positions:
        mask[list(found.positions)] = True
    roles = {f.get("original_name"): f for f in (field_meta or [])}
    numeric = [c for c in df.columns
               if pd.api.types.is_numeric_dtype(df[c].dtype) and not pd.api.types.is_bool_dtype(df[c].dtype)
               and not (roles.get(c) or roles.get(str(c)) or {}).get("is_time")]
    values = df[numeric].to_numpy(dtype=float, na_value=np.nan) if numeric else None
    if len(text_cols) >= 2:
        blank = {col: _blank(df[col]).to_numpy() for col in text_cols}
        filled = np.stack([~blank[c] for c in text_cols], axis=1)
        cells = {col: df[col].astype(str).str.strip().to_numpy() for col in text_cols}
        lone = filled.sum(axis=1) == 1
        for i in range(size):
            others = [j for j, c in enumerate(text_cols) if not filled[i, j]]
            rest = np.ones(size, dtype=bool)
            rest[i] = False
            # the blank columns must be real categories: filled in most of the other rows
            if not (others and all(filled[rest, j].mean() >= 0.5 for j in others)):
                continue
            if lone[i]:
                mask[i] = True
                continue
            if values is None or mask[i]:
                continue
            own = np.isfinite(values[i])
            if not own.any():
                continue
            filled_cols = [j for j in range(len(text_cols)) if filled[i, j]]
            for label in filled_cols:
                group = rest & ~mask & filled[:, others].all(axis=1)
                for j in filled_cols:
                    if j != label:
                        group &= cells[text_cols[j]] == cells[text_cols[j]][i]
                if group.sum() < 2:
                    continue
                expected = np.where(np.isfinite(values[group]), values[group], 0.0).sum(axis=0)[own]
                if np.any(expected != 0) and bool(np.all(summary._matches(values[i, own], expected))):
                    mask[i] = True
                    break
    if len(text_cols) == 1 and size >= 4:
        if values is not None:
            finite = np.isfinite(values)
            totals = np.where(finite, values, 0.0).sum(axis=0)
            for i in (0, size - 1):
                cols = finite[i]
                if not cols.any():
                    continue
                expected = totals[cols] - values[i, cols]
                if np.any(expected != 0) and bool(np.all(summary._matches(values[i, cols], expected))):
                    mask[i] = True
    return mask


def _named_categorical_values(question: str, df: pd.DataFrame,
                              field_meta: Optional[Sequence[dict]]) -> Dict[str, set]:
    """Values of text columns of THIS table that the question spells out, mapped to the columns holding them.

    Longest value first; an occurrence is dropped only when it lies inside a header of this table typed in the
    question (夜班 inside 夜班产量), so a value that merely contains a header (二车间 / 车间) still counts.
    Numbers, dates, summary labels / summary rows and short values (one CJK char / under 3 ASCII chars) are
    never matched.
    """
    if df is None or df.empty or not question:
        return {}
    text_cols = _category_columns(df, field_meta)
    if not text_cols:
        return {}
    from smartbi.services.upload_summary_rows import _AVERAGES, _label

    summary_mask = _summary_row_mask(df, field_meta, text_cols)
    dated_details = None
    candidates: Dict[str, set] = {}
    summary_values: set = set()  # labels of summary rows: never named, but still mask a shorter value inside them
    for col in text_cols:
        labels = df[col].astype(object).where(df[col].notna(), None)
        detail = {str(v).strip() for v in labels[~summary_mask] if v is not None}
        uniques = {str(v).strip() for v in labels if v is not None}
        if len(uniques) > _VALUE_COLUMN_MAX_UNIQUE:
            continue  # free text / identifiers, not a category
        # Only check dates when an average label could be a detail category.
        dated_counts = {}
        if any(_label(value) in _AVERAGES for value in detail):
            if dated_details is None:
                _, dates = _date_column(df, field_meta, allow_missing=True)
                dated_details = dates.notna().to_numpy() & ~summary_mask if dates is not None else summary_mask & False
            dated_counts = labels[dated_details].dropna().astype(str).str.strip().value_counts().to_dict()
        for value in uniques:
            if not value or len(value) > _VALUE_MAX_LEN or _NUMBER_OR_DATE.fullmatch(value):
                continue
            cjk = re.search(r"[㐀-鿿]", value) is not None
            if len(value) < (2 if cjk else 3):
                continue
            if value not in detail or _is_summary_label(value, observed_detail=dated_counts.get(value, 0) >= 2):
                summary_values.add(value)
                continue
            candidates.setdefault(value, set()).add(str(col))
    if not candidates:
        return {}
    text = question.casefold()
    header_spans = []
    for name in {str(c).casefold() for c in df.columns if len(str(c)) >= 2}:
        start = text.find(name)
        while start != -1:
            header_spans.append((start, start + len(name)))
            start = text.find(name, start + 1)
    named: Dict[str, set] = {}
    # longest first, so a shorter value inside it is masked (a summary label masks too, but is never named)
    for value in sorted(set(candidates) | summary_values, key=lambda v: (-len(v), v)):
        key = value.casefold()
        start = text.find(key)
        hit = False
        while start != -1:
            end = start + len(key)
            ascii_word = key.isascii()
            inside_word = ascii_word and ((start and text[start - 1].isalnum() and text[start - 1].isascii())
                                          or (end < len(text) and text[end].isalnum() and text[end].isascii()))
            in_header = any(h0 <= start and end <= h1 for h0, h1 in header_spans)
            if not inside_word and not in_header:
                hit = True
            if not inside_word:
                text = text[:start] + " " * len(key) + text[end:]
            start = text.find(key, end)
        if hit and value in candidates:
            named[value] = candidates[value]
    return named


def _plan_used(node, used: dict, key=None, op=None, col=None) -> None:
    """Sort the plan's strings into exact values / contains-filters / dimensions / source / listed columns."""
    if isinstance(node, dict):
        node_op = node.get("op") if isinstance(node.get("op"), str) else None
        node_col = node.get("col") if isinstance(node.get("col"), str) else None
        for k, item in node.items():
            if not isinstance(k, str):
                continue
            _plan_used(item, used, k, node_op, node_col)
    elif isinstance(node, (list, tuple, set)):
        for item in node:
            _plan_used(item, used, key, op, col)
    elif isinstance(node, str):
        text = node.strip()
        if key in _PLAN_VALUE_KEYS:
            if op == "contains":
                used["contains"].append((col, text))
            else:
                used["values"].append(text)
        elif key in _PLAN_DIMENSION_KEYS:
            used["dimensions"].append(text)
        elif key in _PLAN_SOURCE_COLUMN_KEYS:
            used["columns"].append(text)
        elif key == "columns":
            used["listed"].append(text)
    elif isinstance(node, (int, float)) and not isinstance(node, bool) and key in _PLAN_VALUE_KEYS:
        used["values"].append(str(node))


def _plan_column(name: str, columns: Sequence[str]) -> Optional[str]:
    """The table column a plan reference resolves to, exactly as execution resolves it (_resolve_col)."""
    try:
        return _resolve_col(name, columns)
    except PlanError:
        return None


def _contains_covers(key: str, col: Optional[str], text: str, df: pd.DataFrame, holders: set,
                     columns: Sequence[str]) -> bool:
    """A contains-filter covers the named value only if it keeps that value and nothing broader.

    With a resolvable column, every value of that column the filter keeps must itself contain the named value
    (contains 车间 keeps 一车间 too, so it does not cover 二车间). Without a column, the filter text must contain
    the named value.
    """
    t = text.casefold()
    if len(t) < 2:
        return False
    resolved = _plan_column(col, columns) if col else None
    if resolved is None or resolved not in holders:
        return key in t
    kept = {str(v).strip().casefold() for v in df[resolved].dropna().astype(str).unique()
            if t in str(v).strip().casefold()}
    return key in kept and all(key in v for v in kept)


# Plan keys that rank, cut or total the rows: a plan carrying any of them is not a plain listing.
_NOT_PLAIN_LISTING_KEYS = ("metrics", "operation", "daily", "group_by", "sort_by", "limit", "include_total",
                           "include_group_share", "include_ties", "breakdown_by", "breakdown_groups")


def _plain_listing(plan, result) -> bool:
    """A listing that shows every matched row as it is: nothing ranked, cut, totalled or aggregated.

    Only then does the listed column show each of its values on the rows the answer prints. Judged from the plan's
    structure and the executed result, never from the sentence.
    """
    if not isinstance(plan, dict) or result is None:
        return False
    if any(plan.get(k) for k in _NOT_PLAIN_LISTING_KEYS):
        return False
    return (getattr(result, "mode", None) == "rows" and not getattr(result, "totals", None)
            and len(getattr(result, "rows", None) or ()) == getattr(result, "matched_rows", -1))


def dropped_named_value(question: str, df: pd.DataFrame, field_meta: Optional[Sequence[dict]],
                        plan: dict, result=None) -> Optional[str]:
    """A value of this table that the question names but the plan neither filters on nor groups by, else None.

    ``result`` is the executed result of the plan; without it (daily path) no listing counts as using a value.
    """
    named = _named_categorical_values(question, df, field_meta)
    if not named:
        return None
    used = {"values": [], "contains": [], "dimensions": [], "columns": [], "listed": []}
    _plan_used(plan, used)
    columns = [str(c) for c in df.columns]
    exact = {t.casefold() for t in used["values"]}
    # Column references count by the column execution resolves them to (产品名称 / product -> 产品 / Product).
    dimensions = {c for c in (_plan_column(d, columns) for d in used["dimensions"]) if c}
    source_columns = [c.casefold() for c in (_plan_column(s, columns) for s in used["columns"]) if c]
    # A plain listing shows the listed column on every matched row, so each of its values is in the answer.
    # A sorted / cut / totalled one computes over rows it does not show (夜班最高的一条, 列出夜班产量总共多少).
    listing = _plain_listing(plan, result)
    listed = {c for c in (_plan_column(s, columns) for s in used["listed"]) if c} if listing else set()
    for value, holders in named.items():
        key = value.casefold()
        if key in exact:
            continue  # filtered / compared by that very value (whole-value comparison)
        if any(_contains_covers(key, col, text, df, holders, columns) for col, text in used["contains"]):
            continue  # a contains-filter that keeps this value and nothing broader
        if holders & dimensions or holders & listed:
            continue  # grouped by / listing the column that holds it: every value of it is in the answer
        if any(key in c for c in source_columns):
            continue  # measured from a real column whose header carries it (e.g. 夜班产量)
        return value
    return None


def _ambiguous_total_refusal(df, field_meta, plan=None, locale="zh-CN") -> Optional["RowLevelOutcome"]:
    """Refusal for a whole-table answer on a table with an ambiguous total-like first / last row, else None."""
    from smartbi.services.upload_summary_rows import ambiguous_total_note, summary_rows

    summary = summary_rows(df, field_meta)
    if not summary.ambiguous:
        return None
    return RowLevelOutcome("refuse", ambiguous_total_note(summary, locale), plan=plan, native_refusal=True)


def _dropped_value_refusal(value: str, plan: dict) -> "RowLevelOutcome":
    # native_refusal: grounding must not rewrite this into "the table has no field", the value does exist.
    return RowLevelOutcome("refuse", DROPPED_VALUE_NOTE.format(value=value), plan=plan, missing=value,
                           native_refusal=True)


UNCOMPUTED_NOTE = (
    "## 行级计算未完成\n"
    "本次未能对全表执行逐行计算 ({reason})。回答规则: 只可引用上面的全量聚合数字; "
    "不得指出具体是哪一天/哪一行/哪个产品/哪台机器, 不得对比率求平均; "
    "需要行级结论时明说「本次未能逐行计算, 请换种问法或稍后重试」。\n"
)


async def answer_row_level(
    question: str,
    df: pd.DataFrame,
    field_names: Sequence[str],
    llm_call: LlmCall,
    field_meta: Optional[Sequence[dict]] = None,
    *,
    upload_key: Optional[tuple[str, int]] = None,
    daily_locale: Optional[str] = None,
    required_calendar: Optional[dict] = None,
    execution_timer=nullcontext,
    bind_answer: bool = False,
    previous_question: str | None = None,
) -> RowLevelOutcome:
    """对整份数据做行级计算; 返回拒答 / 已计算段落 / 未能计算 / 无需计算。

    llm_call(prompt, system_role) -> 文本 (JSON)。只用来出查询计划。
    """
    if not (question or "").strip() or df is None or df.empty:
        return RowLevelOutcome("none")
    if daily_locale is not None and not df.columns.is_unique:
        return RowLevelOutcome("uncomputed")
    if required_calendar is None:
        daily_answer = _daily_source_answer(question, df, field_meta)
        if daily_answer is not None:
            return daily_answer

    if daily_locale is None:
        return await _answer_row_plan(question, df, field_names, llm_call, field_meta, upload_key, execution_timer,
                                      bind_answer, previous_question)
    return await _run_planner(question, df, field_names, llm_call, field_meta, upload_key, execution_timer, daily_locale,
                              bind_answer=bind_answer, required_calendar=required_calendar)


async def _answer_row_plan(question, df, field_names, llm_call, field_meta, upload_key, execution_timer,
                          bind_answer, previous_question):
    text_listing = _text_listing_answer(question, df, field_meta)
    if text_listing is not None:
        return RowLevelOutcome("text_listing", text_listing, direct_computed=True)
    production_detail = _production_detail_answer(question, df, field_meta)
    if production_detail is not None:
        return production_detail

    df = with_gap_columns(df)
    df, cross_year = _with_calendar_columns(df, question, field_meta)

    rule = None
    if not cross_year:
        rule = rule_based_plan(question, df)
        if rule is None:
            week = week_rollup_plan(question, df, field_meta)
            if week:
                rule = ("plan", week)
    if rule and rule[0] == "refuse":
        return RowLevelOutcome("refuse", build_refusal(rule[1], field_names), missing=rule[1])

    missing = find_missing_concept(question, field_names)
    if missing and not bind_answer:
        return RowLevelOutcome("refuse", build_refusal(missing, field_names), missing=missing)

    if rule and rule[0] == "plan":
        try:
            vplan = validate_plan(rule[1], df)
            metric_names = [m["name"] for m in vplan["metrics"]]
            vplan["all_week_groups"] = (
                bool(vplan["group_by"]) and tuple(metric_names[1:]) == _WEEKLY_RATIO_COLUMNS[_PLAN_ITEM_RATE]
            )
            vplan["plan_item_comparison"] = metric_names[:3] == [
                "计划品项数合计", "已产出品项数合计", "缺口合计(计划-产出)",
            ]
            with execution_timer():
                res = execute_plan(df, vplan, question, field_meta)
        except PlanError as e:
            return RowLevelOutcome("uncomputed", UNCOMPUTED_NOTE.format(reason=str(e)), plan=rule[1])
        answer = None
        charts = []
        month = re.match(_MONTH_PREFIX, question.strip()).group("month")
        if vplan["all_week_groups"]:
            answer, charts = _plan_item_week_answer(res, vplan["descending"], month)
        elif vplan["plan_item_comparison"]:
            answer = _plan_item_comparison_answer(res, month)
        return RowLevelOutcome("computed", render_block(question, res), plan=vplan, result=res, facts=res.facts,
                               answer=answer, charts=charts, direct_computed=answer is not None, exact_plan=True)

    return await _run_planner(question, df, field_names, llm_call, field_meta, upload_key, execution_timer,
                              bind_answer=bind_answer, previous_question=previous_question)


def _dropped_share_day(question, plan, frame, field_meta):
    """Check validated share scopes only. A note or a product filter cannot bind a day."""
    operation = plan.get("operation")
    if operation and operation.kind == "share":
        scopes = (operation.numerator, operation.denominator)
    elif plan.get("include_group_share"):
        scopes = (UploadScope("", tuple((f["col"], f["op"], f.get("value")) for f in plan["filters"])),)
    else:
        return None

    from smartbi.services.upload_daily_ask import _CALENDAR, _calendar_parts

    roles = {f.get("original_name"): f for f in field_meta or []}

    def named_date_column(prefix):
        # Prefer the longest explicit field name, e.g. 生产日期 over 日期.
        prefix = prefix.rstrip(" \t\n:：=<>≥≤为是在从自的")
        candidates = (col for col in frame.columns
                      if isinstance(col, str) and col and prefix.endswith(col)
                      and (_has_date_role(frame[col], roles.get(col)) or _is_iso_date_column(frame[col])))
        return max(candidates, key=len, default=None)

    requested = []
    ranges = set()
    previous = None
    # Keep offsets intact while exposing both ISO days to _CALENDAR's hyphen guards.
    iso_day = r"\d{4}-\d{1,2}-\d{1,2}"
    calendar_text = re.sub(rf"(?<![\d-])({iso_day})-({iso_day})(?![\d-])", r"\1–\2", question)
    for match in _CALENDAR.finditer(calendar_text):
        parts = _calendar_parts(match)
        if parts[2] is None:
            continue
        prefix = question[previous.end() if previous else 0:match.start()]
        comparison = re.search(r"([<>]=?|≥|≤)\s*$", prefix)
        suffix = question[match.end():].lstrip()
        allowed = None
        if comparison:
            symbol = comparison[1]
            allowed = ({"≥": ">=", "≤": "<="}.get(symbol, symbol),)
        elif suffix.startswith(("以后", "之后")):
            allowed = (">", ">=")
        elif suffix.startswith(("以前", "之前")):
            allowed = ("<", "<=")
        # Keep closed calendar intervals distinct from independently qualified days.
        if previous is not None and requested[-1][2] is None and allowed is None:
            connector = question[previous.end():match.start()].strip().lower()
            between = re.search(r"(?:介于|\b(?:between|tra|fra))\s*$", question[:previous.start()], re.I)
            if connector in {"到", "至", "-", "–", "—", "~", "～", "to", "through", "until", "al", "fino al"} or (
                    between and connector in {"和", "与", "and", "e"}):
                ranges.add(len(requested) - 1)
        requested.append((match[0], parts, allowed, named_date_column(prefix)))
        previous = match
    if not requested:
        return None

    # Only an explicit whole-table qualifier on the denominator separates
    # its scope. A bare total still shares every requested date.
    if operation and operation.kind == "share":
        left, separator, right = question.partition("占")
        if separator and previous.end() <= len(left) and "占" not in right:
            target = "".join(right.split())
            denominator = operation.denominator
            for qualifier in ("整张表", "整表", "全表"):
                if target.startswith(qualifier):
                    metric = target[len(qualifier):].removeprefix("的")
                    if metric.startswith((denominator.col, "总" + denominator.col)):
                        if denominator.filters or denominator.window:
                            return requested[0][0]
                        scopes = (operation.numerator,)
                    break

    def bound_days(scope):
        if scope.window:
            for boundary, op in ((scope.window.start, ">="), (scope.window.end, "<=")):
                if boundary:
                    yield scope.window.col, (boundary.year, boundary.month, boundary.day), op
        for col, op, value in scope.filters:
            if op not in ("==", "!=", ">", ">=", "<", "<=", "contains") or not isinstance(value, str):
                continue
            match = _CALENDAR.fullmatch(value)
            if match and _calendar_parts(match)[2] is not None and (
                    _has_date_role(frame[col], roles.get(col)) or _valid_date_prefix(frame[col], value)):
                yield col, _calendar_parts(match), op

    for scope in scopes:
        dates = {}
        for col, parts, op in bound_days(scope):
            dates.setdefault((col, parts), set()).add(op)
        for i, (literal, (year, month, day), allowed, required_col) in enumerate(requested):
            if i - 1 in ranges and i not in ranges:
                continue
            if i in ranges:
                end_literal, (ey, em, ed), _, _ = requested[i + 1]
                starts = {(col, y) for (col, (y, m, d)), ops in dates.items()
                          if (required_col is None or col == required_col)
                          and ">=" in ops and (year is None or year == y) and (month, day) == (m, d)}
                if not starts:
                    return literal
                if not any("<=" in ops and (ey is None or ey == y) and (em, ed) == (m, d)
                           and any(col == start_col and (sy or 0, month, day) <= (y or 0, m, d)
                                   for start_col, sy in starts)
                           for (col, (y, m, d)), ops in dates.items()):
                    return end_literal
                continue
            for (col, (y, m, d)), ops in dates.items():
                if required_col is not None and col != required_col:
                    continue
                if (year is not None and year != y) or (month, day) != (m, d):
                    continue
                if allowed is not None:
                    if ops.intersection(allowed):
                        break
                elif ops & {"==", "contains"} or {">=", "<="} <= ops:
                    break
            else:
                return literal
    return None


def _validate_plan_comparisons(plan, question, *, bound):
    filters = [(item["op"], item["value"]) for item in plan.get("filters", ())]
    if bound and (operation := plan.get("operation")):
        for scope in (operation.numerator, operation.denominator):
            if scope is not None:
                filters.extend((op, value) for _, op, value in scope.filters)
    required = set()
    for op, value in filters:
        if op == "outside":
            required.update(value.values())
        elif bound and op in (">", ">=", "<", "<=") and not isinstance(value, dict):
            literal = _numeric_literal(value)
            # A positive-count predicate checks for existing events in a
            # precomputed count column. Other numeric limits need a source.
            if literal is not None and not (op == ">" and literal == 0):
                required.add(literal)
    if not required:
        return
    tokens = re.findall(r"(?:(?<!\d)[+-])?\d+(?:[.,]\d+)*", question)
    stated = {_numeric_literal(token) for token in tokens}
    stated.update(_numeric_literal(token.replace(".", "").replace(",", "."))
                  for token in tokens if "," in token)
    if not required <= stated:
        raise PlanError("比较阈值须来自所问条件或源表字段")


def _value_kind(value) -> str:
    """What sort of thing a plan value is, never the value itself."""
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "bool"
    if isinstance(value, (int, float)):
        return "num"
    if isinstance(value, str):
        return "numstr" if _numeric_literal(value) is not None else "str"
    if isinstance(value, dict):
        if set(value) == {"column"}:
            return "column"
        parts = [f"{key}={_value_kind(value[key])}" for key in sorted(map(str, value))[:6]]
        lower, upper = (_numeric_literal(value.get(edge)) if not isinstance(value.get(edge), (dict, list)) else None
                        for edge in ("lower", "upper"))
        if lower is not None and upper is not None:
            parts.append("order=" + ("ok" if lower <= upper else "reversed"))
        return "{" + ",".join(parts) + "}"
    if isinstance(value, list):
        return f"list[{len(value)}]"
    return type(value).__name__


def plan_shape(plan) -> str:
    """Structure of a planner reply for the log: keys, operators, column names and value kinds. No cell or literal values."""
    if not isinstance(plan, dict):
        return f"type={type(plan).__name__}"
    shape = {"intent": plan.get("intent") if isinstance(plan.get("intent"), str) else _value_kind(plan.get("intent")),
             "keys": sorted(map(str, plan))[:20]}
    filters = plan.get("filters")
    if isinstance(filters, list):
        shape["filters"] = [
            {"col": str(f.get("col"))[:40], "op": str(f.get("op", "=="))[:20], "value": _value_kind(f.get("value"))}
            if isinstance(f, dict) else {"type": type(f).__name__} for f in filters[:12]]
    metrics = plan.get("metrics")
    if isinstance(metrics, list):
        shape["metrics"] = [
            {"func": str(m.get("func"))[:20], "col": str(m.get("col"))[:40]}
            if isinstance(m, dict) else {"type": type(m).__name__} for m in metrics[:12]]
    for key in ("group_by", "select"):
        if isinstance(plan.get(key), list):
            shape[key] = [str(item)[:40] for item in plan[key][:12]]
    if isinstance(plan.get("operation"), dict):
        shape["operation_keys"] = sorted(map(str, plan["operation"]))[:12]
    return json.dumps(shape, ensure_ascii=False, default=str)[:1200]


def _log_plan_exit(attempt: int, exit_code: str, plan, error=None) -> None:
    """One line per planner reply that did not become an answer (B1): which attempt, how it ended, and the reply's shape."""
    try:
        shape = plan_shape(plan)
    except Exception as exc:  # the log line must never break the answer path
        shape = f"unavailable:{type(exc).__name__}"
    logger.info("[row-level-qa] plan_exit attempt=%s exit=%s error=%s shape=%s", attempt, exit_code,
                type(error).__name__ + ":" + str(error)[:120] if error is not None else "-", shape)


def _log_final_plan_failure(error, plan, *, retry_unavailable: bool) -> None:
    """The user text carries only the code (plan_invalid); keep the concrete error and the rejected plan in the log (B309)."""
    try:
        shown = json.dumps(plan, ensure_ascii=False, default=str)[:1500]
    except (TypeError, ValueError):
        shown = repr(plan)[:1500]
    logger.warning("[row-level-qa] plan rejected: %s retry_unavailable=%s plan=%s", error, retry_unavailable, shown)


async def _run_planner(question, df, field_names, llm_call, field_meta, upload_key, execution_timer, daily_locale=None,
                       *, bind_answer=False, previous_question=None, required_calendar=None):
    from common.ai_level_context import cache_identity, decision_phase, note_cache_hit
    from common.smartbi_analysis_cache import UPLOAD_CALCULATION_SCHEMA_VERSION

    cache_key = None
    if upload_key is not None and required_calendar is None:
        schema = tuple((str(c), str(dtype)) for c, dtype in df.dtypes.items())
        roles = tuple((f.get("original_name"), f.get("standard_name"), bool(f.get("is_time")),
                       bool(f.get("is_dimension")), bool(f.get("is_measure"))) for f in (field_meta or []))
        cache_key = (upload_key, question.strip(), schema, roles, UPLOAD_CALCULATION_SCHEMA_VERSION)
        if daily_locale is not None:
            cache_key += ("daily-v2",)
        if bind_answer:
            cache_key += ("published-plan-v1", previous_question)
        if (partition := cache_identity()) is not None:
            cache_key += (partition,)
    prompt = build_plan_prompt(question, df, daily=daily_locale is not None, bind_answer=bind_answer,
                               previous_question=previous_question, field_meta=field_meta)
    if required_calendar is not None:
        prompt += "\n须验证以下运算是否完整回答原问；如有其他未满足的条件，返回 intent=none。\n" + json.dumps(
            required_calendar, ensure_ascii=False)
    raw = _PLAN_CACHE.get(cache_key) if cache_key is not None else None
    from_cache = raw is not None

    async def _ask_planner(extra: str = "") -> Optional[str]:
        try:
            with decision_phase():
                return await llm_call(prompt + extra, PLAN_SYSTEM)
        except Exception as e:  # LLM 不可用: 如实标记未计算, 不退回样本猜
            logger.warning("[row-level-qa] planner call failed: %s", e)
            return None

    if from_cache:
        note_cache_hit()
    else:
        raw = await _ask_planner()
        if raw is None:
            return RowLevelOutcome("uncomputed", UNCOMPUTED_NOTE.format(reason="查询规划不可用"))

    attempt = 1
    retry_scope = None
    while True:
        plan = parse_plan(raw)
        if plan is None:
            return RowLevelOutcome("uncomputed", UNCOMPUTED_NOTE.format(reason="查询规划无法解析"))
        try:
            intent = _plan_intent(plan)
        except PlanError as error:
            return RowLevelOutcome("uncomputed", UNCOMPUTED_NOTE.format(reason=str(error)), plan=plan,
                                   refusal=_refusal_of(error))
        condition = plan.pop("unresolved_condition", None)  # a blank marker is not a plan field
        condition_name = _unresolved_condition_name(condition)
        if condition_name is not None:
            # The planner named a restriction it could not bind to a field or value. Computing over the
            # whole table would answer a different question, so refuse by name (no retry: a retry could drop it).
            # Any non-empty marker refuses, whatever its JSON type (str / list / dict / true).
            return RowLevelOutcome("refuse", UNRESOLVED_CONDITION_NOTE.format(condition=condition_name),
                                   plan=plan, missing=condition_name)
        if retry_scope:
            operation = plan.get("operation", plan.get("daily"))
            if not isinstance(operation, dict) or any(operation.get(k) != v for k, v in retry_scope.items()):
                return RowLevelOutcome("uncomputed", plan=plan)
        if intent == "overview":
            # Only an explicit planner choice; intent=none stays "no usable plan" for bound answers.
            return RowLevelOutcome("none", plan=plan, overview=True)
        if intent == "none":
            _log_plan_exit(attempt, "intent_none", plan)
            return RowLevelOutcome("none", plan=plan)
        if intent == "no_metric":
            missing = str(plan.get("missing") or "被问的")
            return RowLevelOutcome("refuse", build_refusal(missing, field_names), plan=plan, missing=missing)
        try:
            if daily_locale is not None:
                from smartbi.services.upload_daily_ask import answer_daily_plan

                with execution_timer():
                    outcome = answer_daily_plan(plan, question, df, field_meta, daily_locale,
                                                bound_plan=bind_answer and plan.get("publish") == "exact",
                                                required_calendar=required_calendar)
                if outcome is not None and outcome.native_refusal and (
                        ambiguous := _ambiguous_total_refusal(df, field_meta, plan, daily_locale)) and (
                        outcome.text == ambiguous.text):
                    # the daily rows hold an ambiguous total-like row with other rows (answer_daily_plan decides
                    # by its computed rows, review3 F2); never cached
                    return ambiguous
                if outcome is not None and (outcome.answer or outcome.blocks):
                    # Same post-check on the daily path, only for a plan that would otherwise be answered
                    # (a plan the daily validator already rejects keeps its own refusal).
                    if intent in ("compute", "query") and (
                            dropped := dropped_named_value(question, df, field_meta, plan)):
                        return _dropped_value_refusal(dropped, plan)
                    if cache_key is not None:
                        _plan_cache_put(cache_key, raw)
                    return outcome
                return RowLevelOutcome("uncomputed", plan=plan)
            vplan = validate_plan(plan, df)
            if bind_answer and (dropped_day := _dropped_share_day(question, vplan, df, field_meta)):
                return _dropped_value_refusal(dropped_day, plan)
            _validate_plan_comparisons(vplan, question, bound=bind_answer)
            if bind_answer and (missing_week := _missing_iso_week(df, vplan)):
                # A valid but absent period must not be replanned into a different week.
                return RowLevelOutcome("uncomputed", plan=plan, refusal=missing_week)
            # 严格模式: 筛选值在列里不存在就报错, 交回规划器重写; 重写后 (第二次) 仍然没有 -> 如实按 0 行回答。
            # 缓存里取出的计划一律走严格模式。
            with execution_timer():
                res = execute_plan(df, vplan, question, field_meta, strict_values=(attempt == 1))
        except PlanError as e:
            operation = plan.get("operation", plan.get("daily"))
            if isinstance(operation, dict) and (operation.get("kind") == "calendar" or "daily" in plan):
                # Preserve explicit restrictions even when the planner changes daily to calendar.
                retry_scope = {k: operation[k] for k in ("filters", "window") if operation.get(k)}
            if from_cache:
                # 同上传的数据也可能变更：严格检查失败时，丢掉缓存并重新规划。
                logger.info("[row-level-qa] cached plan invalid for this upload (%s), re-planning", e)
                _PLAN_CACHE.pop(cache_key, None)
                from_cache = False
                raw = await _ask_planner()
                if raw is None:
                    return RowLevelOutcome("uncomputed", UNCOMPUTED_NOTE.format(reason="查询规划不可用"))
                attempt = 1
                continue
            if attempt == 1:
                # 字段/取值对不上 (如在按日表上 group_by 周): 把错误和真实字段交回规划器重写一次,
                # 不让「行定位时好时坏」停在 uncomputed。
                logger.info("[row-level-qa] plan invalid (%s), retrying once", e)
                _log_plan_exit(attempt, "invalid_retry", plan, e)
                raw = await _ask_planner(f"\n\n上一次的计划无效: {e}。只能使用上面列出的字段, 请重新输出 JSON。")
                if raw is None:
                    _log_final_plan_failure(e, plan, retry_unavailable=True)
                    return RowLevelOutcome("uncomputed", UNCOMPUTED_NOTE.format(reason=str(e)), plan=plan,
                                    refusal=_refusal_of(e))
                attempt = 2
                continue
            _log_plan_exit(attempt, "invalid_final", plan, e)
            _log_final_plan_failure(e, plan, retry_unavailable=False)
            return RowLevelOutcome("uncomputed", UNCOMPUTED_NOTE.format(reason=str(e)), plan=plan,
                                    refusal=_refusal_of(e))
        if intent in ("compute", "query") and (
                dropped := dropped_named_value(question, df, field_meta, plan, result=res)):
            # Post-check on a plan that is about to be answered (a plan the existing strict check sends back
            # for a wrong value keeps that retry): the question names a value of this very table that the plan
            # drops, so computing would answer a different question. Refuse by name; never cached.
            return _dropped_value_refusal(dropped, plan)
        if res.ambiguous_total and not _plain_listing(plan, res):
            # 降本40: a first / last 全部 row equal to the sum of the others may be the total or a detail row;
            # adding it to the other rows would count it twice or drop it silently. Refuse by row; never cached.
            return RowLevelOutcome("refuse", res.ambiguous_total, plan=plan, native_refusal=True)
        if attempt == 1 and cache_key is not None:
            # 只缓存「严格校验也通过」的计划: 取值确实存在于这份数据。第二次 (非严格) 才跑通的不缓存,
            # 否则同一个零结果问题第二次会因命中缓存而与第一次不同。
            _plan_cache_put(cache_key, raw)
        return RowLevelOutcome("computed", render_block(question, res), plan=vplan, result=res, facts=res.facts,
                               exact_plan=bind_answer and plan.get("publish") == "exact")


# 只在相同租户、上传、表结构与原问题下复用已严格执行的计划。
_PLAN_CACHE: Dict[tuple, str] = {}
_PLAN_CACHE_MAX = 256


def _plan_cache_put(key: tuple, raw: str) -> None:
    if len(_PLAN_CACHE) >= _PLAN_CACHE_MAX:
        _PLAN_CACHE.pop(next(iter(_PLAN_CACHE)))
    _PLAN_CACHE[key] = raw
