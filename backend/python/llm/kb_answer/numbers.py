"""回答里的数字必须来自被引用条目原文 (L4 review-fix N1/N2, race-fix 补全)。

比对 (带符号数值, 归并后的单位), 不比裸数字:
  * 先 NFKC (全角数字/符号归半角), 大写数字 (壹贰叁肆伍陆柒捌玖拾佰仟) 折成小写;
  * 中文数字 (二十四、三千、一万二千、两) 折成阿拉伯数字; 中文数字必须紧跟单位才算数字 (「一般」「第一」不算),
    例外: 带十/百/千/万/亿的 (三十个) 后面跟「个」也算;
  * 阿拉伯数字后的 十/百/千/万/亿 当倍数 (2百万=2000000, 3万=30000, 「千克」的千不算倍数);
  * 数字与单位之间可隔「个」(二十四个小时); 半 (半小时=0.5小时, 一个半月=1.5月); 成 (九成=90%); 零下N=-N;
  * 单位归并: 日=天, 度=摄氏度=°C=℃, 个月=月, h/H/hr=小时, min/分=分钟, 公斤=千克=kg, 星期=周;
  * 负号保留; 前面紧挨数字/字母的横线是范围符号不是负号;
  * 方括号数字只有「等于检索到的条目 id 且后面不直接跟单位」才算引用被摘掉; 「[24]个月」当作 24个月 校验。
"""
from __future__ import annotations

import re
import unicodedata
from decimal import Decimal
from typing import Collection, List, Optional, Set, Tuple

_ALIAS = {
    "日": "天", "度": "℃", "摄氏度": "℃", "°C": "℃", "°c": "℃", "℃": "℃",
    "h": "小时", "H": "小时", "hr": "小时", "hrs": "小时", "min": "分钟", "分": "分钟",
    "公斤": "kg", "千克": "kg", "KG": "kg", "Kg": "kg", "星期": "周", "％": "%",
    "g": "克", "ml": "毫升", "mL": "毫升", "ML": "毫升",
}
_UNITS_CN = ["工作日", "小时", "分钟", "分", "公斤", "千克", "毫升", "毫克", "摄氏度", "星期",
             "日", "天", "月", "年", "周", "秒", "级", "次", "倍", "种", "项", "条", "批", "箱",
             "克", "吨", "升", "度", "元", "%", "℃"]
_UNITS_ASCII = ["°C", "°c", "hrs", "hr", "min", "mg", "kg", "KG", "Kg", "ml", "mL", "ML", "h", "H", "g"]
_CN_PART = sorted(_UNITS_CN, key=len, reverse=True)
_UNIT = (r"(?:" + "|".join(re.escape(u) if u != "分" else r"分(?!之)" for u in _CN_PART)
         + r"|(?:" + "|".join(re.escape(u) for u in sorted(_UNITS_ASCII, key=len, reverse=True))
         + r")(?![A-Za-z]))")
_CNCH = r"(?:[零〇一二两三四五六七八九十百万亿]|千(?!克))"
_CN = _CNCH + "+"
_DIGIT = {"零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
_MULT = {"十": 10, "百": 100, "千": 1000, "万": 10000, "亿": 100000000}
_UPPER = str.maketrans("壹贰叁肆伍陆柒捌玖拾佰仟", "一二三四五六七八九十百千")

_TOKEN = re.compile(
    r"百分之(?P<pc>" + _CN + r"|\d+(?:\.\d+)?)"
    r"|(?P<hpre>" + _CN + r"|\d+)?\s*个?半\s*个?(?P<hu>" + _UNIT + r")"
    r"|(?P<ch>" + _CN + r"|\d+(?:\.\d+)?)成"
    r"|(?P<negc>零下)?(?P<cn>" + _CN + r")(?:\s*个?\s*(?P<ucn>" + _UNIT + r")|(?P<gcn>个))"
    r"|(?P<nega>零下)?(?P<sign>(?<![0-9A-Za-z])[-−])?(?P<ar>\d+(?:,\d{3})*(?:\.\d+)?)"
    r"(?P<mul>(?:[十百万亿]|千(?!克))+)?(?:\s*个?\s*(?P<uar>" + _UNIT + r"))?"
)
_BRACKET = re.compile(r"\[(\d+)\](?P<tail>\s*个?(?:" + _UNIT + r"))?")

Item = Tuple[Decimal, Optional[str]]


def cn_to_decimal(text: str) -> Decimal:
    if not any(ch in _MULT for ch in text):  # 「二四」「一〇」按位读
        return Decimal("".join(str(_DIGIT[ch]) for ch in text))
    total, section, cur, last = 0, 0, 0, 0
    for ch in text:
        if ch in _DIGIT:
            cur = _DIGIT[ch]
        elif ch in ("万", "亿"):
            total += (section + cur or 1) * _MULT[ch]
            section = cur = 0
            last = _MULT[ch]
        else:  # 十百千
            section += (cur or 1) * _MULT[ch] if (cur or ch == "十") else _MULT[ch]
            cur = 0
    if cur and not section and last:  # 「一万二」= 12000
        return Decimal(total + cur * last // 10)
    return Decimal(total + section + cur)


def _unit(raw: Optional[str]) -> Optional[str]:
    return None if raw is None else _ALIAS.get(raw, raw)


def _mult(raw: Optional[str]) -> int:
    value = 1
    for ch in raw or "":
        value *= _MULT[ch]
    return value


def _num(raw: str) -> Decimal:
    return Decimal(raw.replace(",", "")) if raw[0].isdigit() else cn_to_decimal(raw)


def _unbracket(ids: Set[int]):
    def repl(match: "re.Match[str]") -> str:
        tail = match.group("tail") or ""
        if int(match.group(1)) in ids and not tail:
            return ""  # 引用
        return match.group(1) + tail  # 数字: 「[24]个月」读作 24个月
    return repl


def extract(text: str, citation_ids: Collection[int] = ()) -> List[Item]:
    """抽出 (数值, 单位) 列表; citation_ids 里的 [id] (后面不直接跟单位) 先摘掉。"""
    text = unicodedata.normalize("NFKC", text).translate(_UPPER)
    text = _BRACKET.sub(_unbracket(set(citation_ids)), text)
    items: List[Item] = []
    for match in _TOKEN.finditer(text):
        if match.group("pc") is not None:
            items.append((_num(match.group("pc")), "%"))
        elif match.group("hu") is not None:
            pre = match.group("hpre")
            items.append((_num(pre) + Decimal("0.5") if pre else Decimal("0.5"), _unit(match.group("hu"))))
        elif match.group("ch") is not None:
            items.append((_num(match.group("ch")) * 10, "%"))
        elif match.group("cn") is not None:
            raw = match.group("cn")
            if match.group("ucn") is None and not any(ch in _MULT for ch in raw):
                continue  # 「一个」「两个」不当数字
            value = cn_to_decimal(raw)
            items.append((-value if match.group("negc") else value, _unit(match.group("ucn"))))
        else:
            value = Decimal(match.group("ar").replace(",", "")) * _mult(match.group("mul"))
            if match.group("sign") or match.group("nega"):
                value = -value
            items.append((value, _unit(match.group("uar"))))
    return items


def _key(value: Decimal) -> Decimal:
    return value.normalize() if value != 0 else Decimal(0)


def first_unsupported(answer: str, source: str, citation_ids: Collection[int]) -> Optional[Item]:
    """回答里第一个出处撑不住的 (数值, 单位); 全撑得住返回 None。"""
    src = extract(source)
    pairs: Set[Tuple[Decimal, Optional[str]]] = {(_key(v), u) for v, u in src}
    values: Set[Decimal] = {_key(v) for v, _ in src}
    for value, unit in extract(answer, citation_ids):
        ok = (_key(value), unit) in pairs if unit is not None else _key(value) in values
        if not ok:
            return value, unit
    return None
