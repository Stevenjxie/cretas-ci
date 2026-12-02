"""模型 / 提供商名出口闸 (AI-NAME-EXIT-GATE-1130; Steve 11-24「AI 按能力等级卖, 不露模型名」)。

输出安全闸, 不是句意规则: 不看用户问了什么、不拦截提问, 只把发给前端的 **AI 回答文字** 里出现的模型名 /
提供商名改写成中性称呼 (模型 → 「白垩纪 AI」, 提供商 → 「白垩纪」)。业务数据一律不动。

名单与规则只在 ``model_name_exit_gate.json`` 一处; 它是 Java ``resources/ai/model-name-exit-gate.json`` 的逐字副本,
``tests/test_model_name_exit_gate.py`` 钉住两份一致。正则拼法与 Java ``ModelNameExitGate`` 一一对应 (always 名整词改;
context_only 名只在「我是 X」「X 大模型」「由 X 开发」「厂商的 X」「带版本尾巴」这些明确语境改)。

出口 (r2, 复审 P1-1/P1-2): :class:`ModelNameExitGateMiddleware` 只管 :data:`AI_TEXT_ROUTES` 里点名的 AI 文字路由
(精确路径, 不再按前缀覆盖 /api/smartbi 全部)。

- ``answer`` 路由: JSON 只改 ``answer_fields`` 键 (answer/finding/content/message/text…) 的字符串值, 键与其它字段
  (客户名、产品名、表头、previewData、charts、sources…) 一律不动; SSE 里只有「增量」字段 (chunk/token/delta 事件的
  文字, 或 ``{"type": "delta", "text": ...}``) 才跨事件扣尾拼接, 扣住的尾巴在下一个非增量事件前 / 流结束时作为一条同形
  增量事件补发; 其它事件各自整段改写自己的 answer 字段, 不跨事件挪字。
- ``completion`` 路由 (/api/llm/chat、/api/llm/chat-stream, 只有 Java 调): 只改 ``choices[].message.content`` /
  delta 文字, 且内容看起来是 JSON (``{`` ``[`` 或 ```` ``` ```` 开头) 时整条不动 —— Java 拿它当数据解析 (多轮澄清、
  表单解析、画布方案), 改了会改业务数据; tool_calls 参数从不碰。

Java 内部调用 (带内部密钥) 不跳过: 改写是幂等的 (「白垩纪 AI」不含任何名单词), Java 出口再过一遍不会二次变化;
而 insights/custom/stream 等是 Java 原样转发的, 跳过就漏了。

可观测: 每次改写一行 ``[model-name-gate]`` 日志 (出口名、个数、累计数, 不打印回答); :func:`rewrite_count`。
"""
from __future__ import annotations

import codecs
import copy
import json
import logging
import re
import threading
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

logger = logging.getLogger(__name__)

_TERMS_FILE = Path(__file__).with_name("model_name_exit_gate.json")
_MAX_LATIN_HOLD = 80
_CONTEXT_CHARS = 2


def _load() -> Dict[str, Any]:
    with open(_TERMS_FILE, "r", encoding="utf-8") as f:
        return json.load(f)


_CFG = _load()
NEUTRAL_MODEL: str = _CFG["neutral"]["model"]
NEUTRAL_PROVIDER: str = _CFG["neutral"]["provider"]


def _low(xs: List[str]) -> List[str]:
    return [x.lower() for x in xs]


_A = _CFG["always"]
_C = _CFG["context_only"]
_ALWAYS_LATIN_MODEL = _low(_A["latin"]["model"])
_ALWAYS_LATIN_PROVIDER = _low(_A["latin"]["provider"])
_ALWAYS_CJK_MODEL = list(_A["cjk"]["model"])
_ALWAYS_CJK_PROVIDER = list(_A["cjk"]["provider"])
_CTX_LATIN_MODEL = _low(_C["latin"]["model"])
_CTX_LATIN_PROVIDER = _low(_C["latin"]["provider"])
_CTX_CJK_MODEL = list(_C["cjk"]["model"])
_CTX_CJK_PROVIDER = list(_C["cjk"]["provider"])
_SELF = list(_C["self_prefix"])
# r7b: 叫做 / 名叫 (命名前缀) 后面只改拉丁型号名, 不按自报身份改中文名 (这种面点叫做豆包 / 他名叫百度 原样)
_NAMING = list(_C["naming_prefix"])
_SUFFIX = list(_C["model_suffix"])
_VERBS = list(_C["maker_verbs"])
_LINKS = list(_C["provider_links"])
_LEFT_OK = re.sub(r"[\\\[\]^-]", "", _C["cjk_left_ok"])# r7c: 「叫做」按两字词整体认, 不是单字「做」(这台机器做豆包模型 原样); 每个词一个独立定宽后顾
_LEFT_OK_WORDS = "".join(r"|(?<=" + re.escape(w) + r")" for w in _C["cjk_left_ok_words"])
_VERSION_SUFFIXES = _low(_CFG["version_suffixes"])
_NOT_BEFORE = list(_CFG["not_before"])
ANSWER_FIELDS: Tuple[str, ...] = tuple(_CFG["answer_fields"])

_REPLACEMENT: Dict[str, str] = {}
for _t in _ALWAYS_LATIN_MODEL + _ALWAYS_CJK_MODEL + _CTX_LATIN_MODEL + _CTX_CJK_MODEL:
    _REPLACEMENT[_t] = NEUTRAL_MODEL
for _t in _ALWAYS_LATIN_PROVIDER + _ALWAYS_CJK_PROVIDER + _CTX_LATIN_PROVIDER + _CTX_CJK_PROVIDER:
    _REPLACEMENT[_t] = NEUTRAL_PROVIDER

_LATIN_TERMS = sorted(_ALWAYS_LATIN_MODEL + _ALWAYS_LATIN_PROVIDER + _CTX_LATIN_MODEL + _CTX_LATIN_PROVIDER,
                      key=len, reverse=True)
_CTX_LATIN = _CTX_LATIN_MODEL + _CTX_LATIN_PROVIDER
_CTX_CJK = _CTX_CJK_MODEL + _CTX_CJK_PROVIDER
_CTX_ALL = _CTX_LATIN + _CTX_CJK
_PROVIDERS_ALL = _ALWAYS_LATIN_PROVIDER + _CTX_LATIN_PROVIDER + _ALWAYS_CJK_PROVIDER + _CTX_CJK_PROVIDER
_MODELS_LATIN = _ALWAYS_LATIN_MODEL + _CTX_LATIN_MODEL
_MODELS_CJK = _ALWAYS_CJK_MODEL + _CTX_CJK_MODEL


def _alt(terms: List[str]) -> str:
    return "|".join(re.escape(t) for t in sorted(terms, key=len, reverse=True))


_LLB = r"(?<![A-Za-z0-9_/\\])(?<![A-Za-z0-9][-.])"
_RB = r"(?![A-Za-z0-9_/\\])(?![-.][A-Za-z0-9])"
_CJK_LETTER = r"[一-鿿]"
# r7 (P2-1/P2-2): 空白 = 半角空格 / Tab / 全角 U+3000, 一段最多 _MAX_WS 个。整句正则与流式扣尾用同一个上限:
# 流式扣尾时把结尾的每段空白折叠成一个半角空格再查触发前缀表 (_collapsed_ws), 超过上限的空白段整句不认、流式也不扣,
# 所以扣住的长度有界 (≤ _MAX_TRIGGER + 2 段空白 × (_MAX_WS - 1)), 不会无限扣住输出。
_MAX_WS = 16
_WS_CHARS = " \t　"
_WS = r"[ \t　]"
_SP = _WS + r"{0," + str(_MAX_WS) + r"}"
_SEG_NUM = r"(?:[vkra]?(?:0|[1-9][0-9]{0,2})(?:\.[0-9]{1,2})*[obks]?(?![0-9]))"
_SEG_WORD = r"(?:" + _alt(_VERSION_SUFFIXES) + r")(?![A-Za-z])"
# r3 P1: 日期段 (0902 / 20241022 / 2026-01-23) 只认在第一段之后, 所以 Luna-2024-001 这种首段即年份的批号不动
_SEG_DATE = r"(?:[0-9]{4}-[0-9]{2}-[0-9]{2}|[0-9]{4,8})(?![0-9])"
_TAIL = (r"(?:[-_]?" + _SEG_NUM + r"|[-_]" + _SEG_WORD + r")(?:[-_]" + _SEG_NUM + r"|[-_]" + _SEG_WORD
         + r"|[-_]" + _SEG_DATE + r")*")
# r3 P3: 带空格的写法。「数字 + 已知词」(Claude 3.5 Sonnet) 到处认; 光一个数字 (Llama 3) 只在已确定的模型语境里认
_SP_WORD_TAIL = r"(?: " + _SEG_NUM + r"(?: " + _SEG_WORD + r")+)"
_SP_NUM_TAIL = r"(?: " + _SEG_NUM + r")"
_TAIL_ANY = r"(?:" + _TAIL + r"|" + _SP_WORD_TAIL + r"|" + _SP_NUM_TAIL + r")"
_TAIL_WORD = r"(?:" + _TAIL + r"|" + _SP_WORD_TAIL + r")"
# r4: 拉丁型号词后面 (可隔空格) 紧跟「牌 / 品牌 / 牌子」或多字食品品类词 = 品牌 / 商品名, 不改。
# r5 (复审 P1): 豁免只挂在「单独出现、不带版本尾巴」的 always 名 (_LATIN) 和单独出现 / 我是 + 不带尾巴的
# context_only 名上; 「我是 + always 名」「厂商的 X」「带数字/版本/日期尾巴的 always 名」一律不豁免;
# 单字品类词 (油/面/酱/奶/酒/茶/醋/汁) 已从名单去掉 (会命中 面向/面临/面板/油腻/酒店/茶话会/奶茶)
# r6 (复审 P1): 自报身份 (我是/我叫/我的名字是 ...) 后面的任何型号名一律不豁免, 含 context_only 名 (我是 Luna 饮品助手)
_NB = r"(?!" + _SP + r"(?:" + _alt(_NOT_BEFORE) + r"))"
_SUFFIX_RE = "|".join(re.escape(s) + (r"(?![A-Za-z])" if s[-1].isascii() and s[-1].isalpha() else "")
                      for s in sorted(_SUFFIX, key=len, reverse=True))

_PV = (_LLB + r"(?P<pvp>(?:" + _alt(_PROVIDERS_ALL) + r")" + _SP + r"(?:" + _alt(_LINKS) + r")" + _SP
       + r")(?:(?P<pvl>" + _alt(_MODELS_LATIN) + r")" + _TAIL_ANY + r"?" + _RB
       + r"|(?P<pvc>" + _alt(_MODELS_CJK) + r"))")
# r7 (P2-3): 英文前缀 (I am / I'm / I’m) 左边不能是字母数字 (Hi am / AIM 不算); 中文前缀不加左边界
def _prefix_alt(prefixes: List[str]) -> str:
    return "|".join((r"(?<![A-Za-z0-9_])" if p[0].isascii() and p[0].isalpha() else "") + re.escape(p)
                    for p in sorted(prefixes, key=len, reverse=True))


_SELF_ALT = _prefix_alt(_SELF)
# r7 (P2-4): 自报身份前缀之后一律不豁免, 中文型号名后面紧跟汉字也改 (我是豆包饮料助手); 无前缀的「豆包子」不走这条。
# selfc 同时列 always 中文名并按长度优先, 免得「我是讯飞星火」只吃到 context_only 的「讯飞」留下「星火」
_SELF_RE = (r"(?P<selfp>(?:" + _SELF_ALT + r")" + _SP + r")(?:(?P<sela>"
            + _alt(_ALWAYS_LATIN_MODEL + _ALWAYS_LATIN_PROVIDER) + r")" + _TAIL_WORD + r"?" + _RB
            + r"|(?P<selfl>" + _alt(_CTX_LATIN) + r")" + _TAIL_ANY + r"?" + _RB
            + r"|(?P<selfc>" + _alt(_CTX_CJK + _ALWAYS_CJK_MODEL + _ALWAYS_CJK_PROVIDER) + r"))")
# r7b (复审: 「这种面点叫做豆包」「这道菜名叫豆包」被改写): 命名前缀 叫做 / 名叫 也用来给食品、产品、人起名,
# 后面只改拉丁型号名 (拉丁规则与自报身份相同: 叫做 Claude / 名叫 Luna 的助手), 没有中文名分支。中文名两类:
#   always 中文名 (通义千问 千问 通义 文心一言 文心 智谱清言 腾讯混元 讯飞星火 / 月之暗面 深度求索 智谱 百川智能 阶跃星辰
#     零一万物 科大讯飞): 本来就由 _CJK 在任何位置改, 叫做通义 照样改;
#   context_only 中文名 (豆包 混元 星火 百川 / 字节跳动 火山引擎 阿里云 阿里巴巴 百炼 百度 腾讯 讯飞): 只在语境里改,
#     命名前缀不算语境 (这种面点叫做豆包 / 他名叫百度 / 这款酱叫做百川牌 原样); 「我叫做」「我名叫」是自报身份前缀, 照改。
_NAMING_RE = (r"(?P<namp>(?:" + _prefix_alt(_NAMING) + r")" + _SP + r")(?:(?P<nama>"
              + _alt(_ALWAYS_LATIN_MODEL + _ALWAYS_LATIN_PROVIDER) + r")" + _TAIL_WORD + r"?" + _RB
              + r"|(?P<naml>" + _alt(_CTX_LATIN) + r")" + _TAIL_ANY + r"?" + _RB + r")")
_MAKER = (r"(?P<mkp>由" + _SP + r")(?:(?P<mkl>" + _alt(_CTX_LATIN) + r")|(?P<mkc>" + _alt(_CTX_CJK)
          + r"))(?=" + _SP + r"(?:公司)?(?:" + _alt(_VERBS) + r"))")
_LATIN = (_LLB + r"(?P<lat>" + _alt(_ALWAYS_LATIN_MODEL + _ALWAYS_LATIN_PROVIDER) + r")(?:" + _TAIL_WORD + _RB
          + r"|" + _RB + _NB + r")")
_CJK = r"(?P<cjk>" + _alt(_ALWAYS_CJK_MODEL + _ALWAYS_CJK_PROVIDER) + r")"
_SFX = (r"(?:" + _LLB + r"(?P<sfxl>" + _alt(_CTX_LATIN) + r")" + _TAIL_WORD + r"?|(?:(?<!" + _CJK_LETTER
        + r")|(?<=[" + _LEFT_OK + r"])" + _LEFT_OK_WORDS + r")(?P<sfxc>" + _alt(_CTX_CJK) + r"))(?=" + _SP + r"(?:" + _SUFFIX_RE + r"))")
_VERSIONED = _LLB + r"(?P<verl>" + _alt(_CTX_LATIN) + r")" + _TAIL_WORD + _RB + _NB

_PATTERN = re.compile("|".join([_PV, _SELF_RE, _NAMING_RE, _MAKER, _LATIN, _CJK, _SFX, _VERSIONED]), re.IGNORECASE)
# 流式: 结尾是「名字 + 空格 [+ 数字 [+ 词]]」或「名字 + 品类词的开头」(「Kimi 品」+「牌番茄酱」) 时先扣住
_NOT_BEFORE_HEADS = [w[:i] for w in _NOT_BEFORE for i in range(1, len(w))]
_SPACED_HOLD = re.compile(_LLB + r"(?P<term>" + _alt(_LATIN_TERMS) + r")(?:" + _TAIL
                          + r")?(?: [0-9][0-9.]*[a-z]?(?: [a-z]*){0,2}|" + _SP + r"(?:" + _alt(_NOT_BEFORE_HEADS)
                          + r")|" + _WS + r"{1," + str(_MAX_WS) + r"})\Z", re.IGNORECASE)


def _build_trigger_prefixes() -> Tuple[set, int]:
    triggers: List[str] = list(_ALWAYS_CJK_MODEL + _ALWAYS_CJK_PROVIDER)
    # 表里只放 0 / 1 个半角空格; 结尾任意空白 (≤ _MAX_WS 个空格/Tab/U+3000) 查表前先折成一个半角空格 (_collapsed_ws)
    spaces = ("", " ")
    # r5: 「我是 + always 名」不豁免, 所以「我是 」也要扣住等名字 (不然后片「Kimi 品牌」单独看会被豁免)
    triggers += [p + s + t for p in _SELF for s in spaces
                 for t in _CTX_ALL + _ALWAYS_LATIN_MODEL + _ALWAYS_LATIN_PROVIDER]
    # r7b: 命名前缀后面只有拉丁名才改, 所以只为拉丁名扣住 (「叫做豆」不因命名前缀扣)
    triggers += [p + s + t for p in _NAMING for s in spaces
                 for t in _CTX_LATIN + _ALWAYS_LATIN_MODEL + _ALWAYS_LATIN_PROVIDER]
    triggers += [t + s + x for t in _CTX_ALL for s in spaces for x in _SUFFIX]
    triggers += ["由" + s1 + t + s2 + co + v for s1 in spaces for t in _CTX_ALL for s2 in spaces
                 for co in ("", "公司") for v in _VERBS]
    triggers += [pr + s1 + l + s2 + m for pr in _PROVIDERS_ALL for s1 in spaces for l in _LINKS for s2 in spaces
                 for m in _MODELS_LATIN + _MODELS_CJK]
    prefixes = set()
    longest = 0
    for t in triggers:
        low = t.lower()
        longest = max(longest, len(low))
        for i in range(1, len(low) + 1):
            prefixes.add(low[:i])
    return prefixes, longest


_TRIGGER_PREFIXES, _MAX_TRIGGER = _build_trigger_prefixes()
# 触发组合最多两段空白 (厂商 _ 的 _ 模型 / 由 _ X _ 开发), 每段原文最多 _MAX_WS 个、折叠后 1 个: 原文扣尾上限。
# r7b: 不是死代码。名字 / 前缀内部的单个空格 (mistral ai / I am) 在整句正则里只认 1 个, 但 _collapsed_ws 会把
# 「Mistral{16 空格}AI」也折成触发前缀, 不设总上限时会多扣 (测试 test_r7b_stream_hold_total_cap_is_pinned 钉 59 / 12 / 0)
_MAX_TRIGGER_RAW = _MAX_TRIGGER + 2 * (_MAX_WS - 1)


def _collapsed_ws(s: str) -> Optional[str]:
    """每段空白 (空格/Tab/U+3000) 折成一个半角空格再查触发前缀表; 有一段超过 _MAX_WS 个返回 None
    (整句正则 _SP 也只认到 _MAX_WS 个, 超过的不扣, 扣尾有界)。与 Java ``collapsedWs`` 相同。"""
    if not any(c in _WS_CHARS for c in s):
        return s
    out: List[str] = []
    run = 0
    for c in s:
        if c in _WS_CHARS:
            run += 1
            if run > _MAX_WS:
                return None
            if run == 1:
                out.append(" ")
        else:
            run = 0
            out.append(c)
    return "".join(out)


def _trigger_at(s: str) -> bool:
    c = _collapsed_ws(s)
    return c is not None and c in _TRIGGER_PREFIXES

_lock = threading.Lock()
_rewrites = 0


def rewrite_count() -> int:
    """进程内累计改写个数。"""
    return _rewrites


def _count(hits: int, exit_name: str) -> None:
    global _rewrites
    with _lock:
        _rewrites += hits
        total = _rewrites
    logger.info("[model-name-gate] rewrote %d model/provider name(s) exit=%s total=%d", hits, exit_name, total)


def _neutral(term: str) -> str:
    return _REPLACEMENT.get(term.lower(), NEUTRAL_MODEL)


def _replacement(m: "re.Match[str]") -> str:
    g = m.group
    if g("pvp") is not None:
        return _neutral(g("pvl") or g("pvc"))
    if g("selfp") is not None:
        return g("selfp") + _neutral(g("sela") or g("selfl") or g("selfc"))
    if g("namp") is not None:
        return g("namp") + _neutral(g("nama") or g("naml"))
    if g("mkp") is not None:
        return g("mkp") + _neutral(g("mkl") or g("mkc"))
    if g("lat") is not None:
        return _neutral(g("lat"))
    if g("cjk") is not None:
        return _neutral(g("cjk"))
    if g("sfxl") is not None or g("sfxc") is not None:
        return _neutral(g("sfxl") or g("sfxc"))
    return _neutral(g("verl"))


def _rewrite_from(text: str, start: int, exit_name: str) -> str:
    """只改写 ``text[start:]`` (前面的字符只作左边界上下文), 返回改写后的这一段。"""
    parts: List[str] = []
    last = start
    hits = 0
    for m in _PATTERN.finditer(text, start):
        parts.append(text[last:m.start()])
        parts.append(_replacement(m))
        last = m.end()
        hits += 1
    if not hits:
        return text if start == 0 else text[start:]
    parts.append(text[last:])
    # r2: 不再合并相邻的「白垩纪 AI」: 合并会跨流式分片, 让流式与整段结果不一致
    out = "".join(parts)
    _count(hits, exit_name)
    return out


def rewrite(text: Any, exit_name: str = "python") -> Any:
    """改写一段完整文字; 非字符串 / 没命中时原样返回同一个对象。"""
    if not isinstance(text, str) or not text:
        return text
    return _rewrite_from(text, 0, exit_name)


def _is_letter(c: str) -> bool:
    return ("A" <= c <= "Z") or ("a" <= c <= "z")


def _is_run(c: str) -> bool:
    return _is_letter(c) or ("0" <= c <= "9") or c in "._-"


def _is_term_prefix(s: str) -> bool:
    return any(t.startswith(s) for t in _LATIN_TERMS)


def _full_term_at_start(s: str) -> Optional[str]:
    for t in _LATIN_TERMS:
        if s.startswith(t) and (len(s) == len(t) or not _is_letter(s[len(t)])):
            return t
    return None


def _with_leading_trigger(low: str, p: int, full: str, hold: int) -> int:
    """「阿里云的」+「qwen3.8-fl」: 名字前面的厂商 / 我是 / 由 也要一起扣住。"""
    n = len(low)
    virtual = low[:p] + full
    vlen = len(virtual)
    for ln in range(min(_MAX_TRIGGER_RAW, vlen), len(full), -1):
        if _trigger_at(virtual[vlen - ln:]):
            return max(hold, n - (vlen - ln))
    return hold


def hold_length(buf: str) -> int:
    """结尾可能是名字 / 语境组合开头的长度 (要先扣住等下一片)。与 Java ``ModelNameExitGate.holdLength`` 相同。"""
    n = len(buf)
    low = buf.lower()
    hold = 0
    run_start = n
    while run_start > 0 and _is_run(low[run_start - 1]) and n - run_start < _MAX_LATIN_HOLD:
        run_start -= 1
    for p in range(run_start, n):
        if p > run_start and _is_letter(low[p - 1]):
            continue
        run = low[p:]
        full = _full_term_at_start(run)
        if full is not None or _is_term_prefix(run):
            hold = n - p
            if full is not None:
                hold = _with_leading_trigger(low, p, full, hold)
            break
    spaced = _SPACED_HOLD.search(low, max(0, n - _MAX_LATIN_HOLD))
    if spaced is not None and n - spaced.start() > hold:
        hold = _with_leading_trigger(low, spaced.start(), spaced.group("term").lower(), n - spaced.start())
    for ln in range(min(_MAX_TRIGGER_RAW, n), hold, -1):
        if _trigger_at(low[n - ln:]):
            hold = ln
            break
    return hold


def _safe_cut(buf: str, cut: int) -> int:
    """切口不能落在一个已成形的匹配中间 (「字节跳动的豆包」+「大」): 落在里面就退到匹配开头。"""
    for m in _PATTERN.finditer(buf):
        if m.start() >= cut:
            break
        if m.end() > cut:
            return m.start()
    return cut


class StreamRewriter:
    """一条增量文字流一个实例: feed 返回可安全下发的部分, flush 放出扣住的结尾。"""

    def __init__(self, exit_name: str) -> None:
        self._exit = exit_name
        self._pending = ""
        self._emitted = ""

    @property
    def pending(self) -> str:
        return self._pending

    def _release(self, ready: str) -> str:
        with_ctx = self._emitted + ready
        out = _rewrite_from(with_ctx, len(self._emitted), self._exit)
        self._emitted = with_ctx[-_CONTEXT_CHARS:]
        return out

    def feed(self, chunk: str) -> str:
        buf = self._pending + (chunk or "")
        cut = _safe_cut(buf, len(buf) - hold_length(buf))
        self._pending = buf[cut:]
        ready = buf[:cut]
        return self._release(ready) if ready else ""

    def flush(self) -> str:
        rest, self._pending = self._pending, ""
        return self._release(rest) if rest else ""


# ---------------------------------------------------------------- JSON answer fields

#: 不往下走的子树: 图表 / 数据行 / 表头 / 引用来源 / 工具调用参数 —— 都是业务数据或机器读的结构。
SKIP_SUBTREES = frozenset({
    "charts", "chart", "chartConfig", "chart_config", "alerts", "sources", "data_source", "dataSource", "rows",
    "previewData", "preview_data", "headers", "columns", "series", "dataset", "data_summary_compact",
    "tool_calls", "function", "arguments", "usage", "messages", "related_questions", "relatedQuestions",
})


def rewrite_answer_fields(node: Any, exit_name: str) -> Tuple[Any, bool]:
    """只改 ``ANSWER_FIELDS`` 键下的字符串 (或字符串列表) 值; 键、其它字段、跳过的子树原样。返回 (新结构, 是否改动)。"""
    if isinstance(node, dict):
        changed = False
        res: Dict[Any, Any] = {}
        for k, v in node.items():
            nv = v
            if k in SKIP_SUBTREES:
                pass
            elif k in ANSWER_FIELDS and isinstance(v, str):
                nv = rewrite(v, exit_name)
            elif k in ANSWER_FIELDS and isinstance(v, list) and all(isinstance(x, str) for x in v):
                nv = [rewrite(x, exit_name) for x in v]
                if all(a is b for a, b in zip(nv, v)):
                    nv = v
            elif isinstance(v, (dict, list)):
                nv, _ = rewrite_answer_fields(v, exit_name)
            changed |= nv is not v
            res[k] = nv
        return (res if changed else node), changed
    if isinstance(node, list):
        changed = False
        out = []
        for v in node:
            nv, c = rewrite_answer_fields(v, exit_name) if isinstance(v, (dict, list)) else (v, False)
            changed |= c
            out.append(nv)
        return (out if changed else node), changed
    return node, False


def _looks_like_json(text: str) -> bool:
    s = text.lstrip()
    return s.startswith("{") or s.startswith("[") or s.startswith("```")


def rewrite_completion(obj: Any, exit_name: str) -> Tuple[Any, bool]:
    """/api/llm/chat 响应: 只改 choices[].message.content (非 JSON 样内容); tool_calls 等一概不动。"""
    if not isinstance(obj, dict) or not isinstance(obj.get("choices"), list):
        return obj, False
    changed = False
    new = obj
    for i, choice in enumerate(obj["choices"]):
        msg = choice.get("message") if isinstance(choice, dict) else None
        content = msg.get("content") if isinstance(msg, dict) else None
        if not isinstance(content, str) or _looks_like_json(content):
            continue
        out = rewrite(content, exit_name)
        if out is content:
            continue
        if not changed:
            new = copy.deepcopy(obj)
            changed = True
        new["choices"][i]["message"]["content"] = out
    return new, changed


def rewrite_related(obj: Any, exit_name: str) -> Tuple[Any, bool]:
    """/api/food-kb/manual-chat/related 响应: 只改顶层 ``related_questions`` (模型生成的追问) 字符串列表。"""
    if not isinstance(obj, dict) or not isinstance(obj.get("related_questions"), list):
        return obj, False
    questions = obj["related_questions"]
    out = [rewrite(q, exit_name) if isinstance(q, str) else q for q in questions]
    if all(a is b for a, b in zip(out, questions)):
        return obj, False
    new = dict(obj)
    new["related_questions"] = out
    return new, True


# ---------------------------------------------------------------- SSE

#: 事件名就说明「这是增量文字」(data 是字符串)。
INCREMENTAL_EVENTS = frozenset({"chunk", "token", "delta"})
#: data 是对象时, type 是这些之一且下面这个字段是字符串 → 增量文字。
INCREMENTAL_TYPES = frozenset({"delta", "token", "chunk"})
INCREMENTAL_FIELDS = ("text", "delta", "token", "content")


class _Event:
    """一个 SSE 事件: 非 data 行原样保留, data 行合起来解析 (JSON 或纯文字)。"""

    def __init__(self, raw: str) -> None:
        self.raw = raw
        self.name = "message"
        self.lines: List[str] = []  # 非 data 行, data 行位置用 None 占
        data_lines: List[str] = []
        for line in raw.split("\n"):
            if line.startswith("data:"):
                d = line[5:]
                data_lines.append(d[1:] if d.startswith(" ") else d)
                if not self.lines or self.lines[-1] is not None:
                    self.lines.append(None)  # type: ignore[arg-type]
                continue
            if line.startswith("event:"):
                self.name = line[6:].strip()
            self.lines.append(line)
        self.has_data = bool(data_lines)
        self.is_json = False
        self.obj: Any = None
        if data_lines:
            data = "\n".join(data_lines)
            try:
                self.obj = json.loads(data)
                self.is_json = True
            except ValueError:
                self.obj = data

    def render(self, obj: Any) -> str:
        data = json.dumps(obj, ensure_ascii=False) if self.is_json else str(obj)
        out: List[str] = []
        for line in self.lines:
            if line is None:
                out += ["data: " + d for d in data.split("\n")]
            else:
                out.append(line)
        return "\n".join(out)

    def incremental_key(self) -> Optional[Tuple[str, Optional[str]]]:
        """(stream key, 字段名); 字段名 None 表示 data 本身是增量字符串。"""
        if not self.has_data:
            return None
        if isinstance(self.obj, str) and self.name in INCREMENTAL_EVENTS:
            return (self.name, None)
        if isinstance(self.obj, dict) and self.obj.get("type") in INCREMENTAL_TYPES:
            for f in INCREMENTAL_FIELDS:
                if isinstance(self.obj.get(f), str):
                    return (self.name + "/" + str(self.obj.get("type")), f)
        return None


class SseRewriter:
    """按事件改写 SSE 文字流 (输入输出都是 str; 事件以空行分隔)。

    ``completion=True``: /api/llm/chat-stream 口径 —— 只改 delta 文字; 第一段 delta 像 JSON 时整条流不动。
    """

    def __init__(self, exit_name: str, completion: bool = False) -> None:
        self._exit = exit_name
        self._completion = completion
        self._buf = ""
        # stream key -> (rewriter, 模板事件, 字段名)
        self._streams: Dict[str, Tuple[StreamRewriter, _Event, Optional[str]]] = {}
        self._json_stream: Optional[bool] = None

    def _with_text(self, ev: _Event, field: Optional[str], text: str) -> str:
        if field is None:
            return ev.render(text)
        obj = dict(ev.obj)
        obj[field] = text
        return ev.render(obj)

    def _flush_streams(self) -> str:
        out = ""
        for rw, template, field in self._streams.values():
            tail = rw.flush()
            if tail:
                out += self._with_text(template, field, tail) + "\n\n"
        self._streams = {}
        return out

    def _process(self, ev: _Event) -> str:
        key = ev.incremental_key()
        if key is not None:
            name, field = key
            text = ev.obj if field is None else ev.obj[field]
            if self._completion:
                if self._json_stream is None and text.strip():
                    self._json_stream = _looks_like_json(text)
                if self._json_stream is not False:
                    return ev.raw + "\n\n"
            entry = self._streams.get(name)
            if entry is None:
                entry = (StreamRewriter(self._exit), ev, field)
            rw = entry[0]
            self._streams[name] = (rw, ev, field)
            ready = rw.feed(text)
            if ready == text:
                return ev.raw + "\n\n"
            return self._with_text(ev, field, ready) + "\n\n"
        out = self._flush_streams()
        if not ev.has_data or not ev.is_json or self._completion:
            # 非增量且不是 JSON 的 data (如 [DONE]、纯文字状态): 原样; completion 路由非 delta 事件也原样
            return out + ev.raw + "\n\n"
        if isinstance(ev.obj, str):
            new = rewrite(ev.obj, self._exit)
            changed = new is not ev.obj
        else:
            new, changed = rewrite_answer_fields(ev.obj, self._exit)
        return out + (ev.render(new) if changed else ev.raw) + "\n\n"

    def feed(self, text: str) -> str:
        self._buf += text
        out = ""
        while True:
            i = self._buf.find("\n\n")
            if i < 0:
                break
            raw, self._buf = self._buf[:i], self._buf[i + 2:]
            out += self._process(_Event(raw))
        return out

    def finish(self) -> str:
        out = ""
        if self._buf:
            raw, self._buf = self._buf, ""
            # 末尾没有空行分隔的残段: 照常处理, 不补分隔符
            rendered = self._process(_Event(raw))
            out += rendered[:-2] if rendered.endswith("\n\n") else rendered
            tail = self._flush_streams()
            if tail:
                out += "\n\n" + tail
            return out
        return self._flush_streams()


# ---------------------------------------------------------------- ASGI middleware

#: 点名的 AI 文字路由 (精确路径) → 口径。新增 AI 文字出口要显式加在这里 (复审 P1-1: 不再按前缀覆盖)。
AI_TEXT_ROUTES: Dict[str, str] = {
    "/api/smartbi/chart-insight": "answer",
    "/api/smartbi/synthesis/comprehensive": "answer",
    "/api/smartbi/synthesis/comprehensive-stream": "answer",
    "/api/chat/general-analysis": "answer",
    "/api/chat/general-analysis-stream": "answer",
    "/api/smartbi/insights/custom": "answer",
    "/api/smartbi/insights/custom/stream": "answer",
    "/api/insight/generate": "answer",
    "/api/insight/generate-stream": "answer",
    "/api/food-kb/manual-chat": "answer",
    "/api/food-kb/manual-chat/stream": "answer",
    # r3 P3: 回答之后另取的追问 (模型生成); 只改 related_questions
    "/api/food-kb/manual-chat/related": "related",
    "/api/llm/chat": "completion",
    "/api/llm/chat-stream": "completion",
}


def _header(headers: List[Tuple[bytes, bytes]], name: bytes) -> str:
    for k, v in headers:
        if k.lower() == name:
            return v.decode("latin-1")
    return ""


class ModelNameExitGateMiddleware:
    """纯 ASGI 中间件 (不用 BaseHTTPMiddleware, 免得把 SSE 攒成整包)。"""

    def __init__(self, app, routes: Optional[Dict[str, str]] = None, exit_name: str = "python-http") -> None:
        self.app = app
        self.routes = dict(AI_TEXT_ROUTES if routes is None else routes)
        self.exit_name = exit_name

    async def __call__(self, scope, receive, send):
        profile = self.routes.get(scope.get("path", "").rstrip("/") or "/") if scope.get("type") == "http" else None
        if profile is None:
            await self.app(scope, receive, send)
            return
        completion = profile == "completion"
        state: Dict[str, Any] = {"mode": None, "start": None, "body": [], "sse": None, "decoder": None}

        async def send_wrapper(message):
            mtype = message["type"]
            if mtype == "http.response.start":
                headers = list(message.get("headers") or [])
                ctype = _header(headers, b"content-type").lower()
                if _header(headers, b"content-encoding"):
                    state["mode"] = "pass"
                elif "text/event-stream" in ctype:
                    state["mode"] = "sse"
                    state["sse"] = SseRewriter(self.exit_name + "-sse", completion=completion)
                    state["decoder"] = codecs.getincrementaldecoder("utf-8")(errors="replace")
                    message = dict(message)
                    message["headers"] = [(k, v) for k, v in headers if k.lower() != b"content-length"]
                elif "application/json" in ctype:
                    state["mode"] = "json"
                    state["start"] = message
                    return
                else:
                    state["mode"] = "pass"
                await send(message)
                return
            if mtype != "http.response.body":
                await send(message)
                return
            mode = state["mode"]
            more = message.get("more_body", False)
            body = message.get("body", b"")
            if mode == "json":
                state["body"].append(body)
                if more:
                    return
                raw = b"".join(state["body"])
                out = raw
                try:
                    obj = json.loads(raw.decode("utf-8"))
                    if completion:
                        new, changed = rewrite_completion(obj, self.exit_name + "-completion")
                    elif profile == "related":
                        new, changed = rewrite_related(obj, self.exit_name + "-related")
                    else:
                        new, changed = rewrite_answer_fields(obj, self.exit_name + "-json")
                    if changed:
                        out = json.dumps(new, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
                except (ValueError, UnicodeDecodeError):
                    out = raw
                start = dict(state["start"])
                start["headers"] = [(k, v) for k, v in (start.get("headers") or []) if k.lower() != b"content-length"]
                start["headers"].append((b"content-length", str(len(out)).encode("latin-1")))
                await send(start)
                await send({"type": "http.response.body", "body": out, "more_body": False})
                return
            if mode == "sse":
                text = state["decoder"].decode(body, final=not more)
                out = state["sse"].feed(text)
                if not more:
                    out += state["sse"].finish()
                await send({"type": "http.response.body", "body": out.encode("utf-8"), "more_body": more})
                return
            await send(message)

        await self.app(scope, receive, send_wrapper)
