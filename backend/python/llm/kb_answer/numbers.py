"""回答里的数字必须来自被引用条目原文 (L4 review-fix N1/N2)。

比对的是 (带符号的数值, 单位) 而不是裸数字:
  * 中文数字 (二十四、三十、一百二十、两) 先折成阿拉伯数字; 中文数字必须紧跟单位才算数字 (「一般」「第一」不算);
  * 负号保留 (「-18℃」不能用「18℃」的出处通过); 前面紧挨数字/字母的横线是范围符号不是负号 (「10-20」);
  * 数字带单位时, 出处里必须有同值同单位 (「24日」不能用「24小时」通过); 不带单位的数字只比数值;
  * 方括号里的数字只有等于检索到的条目 id 才算引用 (被摘掉), 其余按普通数字校验。
"""
from __future__ import annotations

import re
from decimal import Decimal
from typing import Collection, List, Optional, Set, Tuple

_UNITS = sorted([
    "工作日", "小时", "分钟", "个月", "公斤", "千克", "毫升", "万元", "°C", "℃", "kg", "mg", "KG",
    "日", "天", "月", "年", "周", "秒", "级", "次", "倍", "种", "项", "条", "批", "箱", "克", "吨", "升",
    "度", "元", "%", "％",
], key=len, reverse=True)
_UNIT_RE = "|".join(re.escape(u) for u in _UNITS)
_CN = "零〇一二两三四五六七八九十百"
_TOKEN = re.compile(
    r"百分之(?P<pc>[" + _CN + r"]+|\d+(?:\.\d+)?)"
    r"|(?P<cn>[" + _CN + r"]+)\s*(?P<ucn>" + _UNIT_RE + r")"
    r"|(?P<sign>(?<![0-9A-Za-z])[-−－])?(?P<ar>\d+(?:,\d{3})*(?:\.\d+)?)\s*(?P<uar>" + _UNIT_RE + r")?"
)
_BRACKET = re.compile(r"\[(\d+)\]")
_UNIT_ALIAS = {"％": "%", "°C": "℃", "千克": "kg", "公斤": "kg", "KG": "kg"}
_DIGIT = {"零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}

Item = Tuple[Decimal, Optional[str]]


def cn_to_decimal(text: str) -> Decimal:
    if not any(ch in "十百" for ch in text):  # 「二四」「一〇」按位读
        return Decimal("".join(str(_DIGIT[ch]) for ch in text))
    total, cur = 0, 0
    for ch in text:
        if ch in _DIGIT:
            cur = _DIGIT[ch]
        elif ch == "十":
            total += (cur or 1) * 10
            cur = 0
        else:  # 百
            total += (cur or 1) * 100
            cur = 0
    return Decimal(total + cur)


def _unit(raw: Optional[str]) -> Optional[str]:
    return None if raw is None else _UNIT_ALIAS.get(raw, raw)


def extract(text: str, citation_ids: Collection[int] = ()) -> List[Item]:
    """抽出 (数值, 单位) 列表; citation_ids 里的 [id] 先摘掉 (那是引用不是数字)。"""
    ids = set(citation_ids)
    text = _BRACKET.sub(lambda m: "" if int(m.group(1)) in ids else m.group(0), text)
    items: List[Item] = []
    for match in _TOKEN.finditer(text):
        if match.group("pc") is not None:
            raw = match.group("pc")
            value = Decimal(raw) if raw[0].isdigit() else cn_to_decimal(raw)
            items.append((value, "%"))
        elif match.group("cn") is not None:
            items.append((cn_to_decimal(match.group("cn")), _unit(match.group("ucn"))))
        else:
            value = Decimal(match.group("ar").replace(",", ""))
            if match.group("sign"):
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
