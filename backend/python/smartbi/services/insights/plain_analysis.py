"""Render computed facts separately from model commentary for Chinese reports."""
import re
from decimal import Decimal, ROUND_HALF_UP

from smartbi.services.domain_standard_fields import STANDARD_FIELDS

STYLE = (
    "用中文短段落，结论先行，再解释依据和可执行建议。不要寒暄、自问自答、展示演算、"
    "使用 Markdown 或字段代码。仅引用系统提供的数字，不估算或补造数字。"
)
# Matching the unit already covers trailing qualifiers such as 两万多 or 三千余.
_CHINESE_AMOUNT = re.compile(
    r"[零一二两三四五六七八九十百千万亿]\s*[亿万千百块元]|[几数]\s*[十百千万亿]|"
    r"[零一二两三四五六七八九十百千万亿]+\s*[wWkK]\b"
)
_LABELS = {key: field["synonyms"][0] for key, field in STANDARD_FIELDS.items() if field["synonyms"]}
_LABELS["bom"] = "物料清单"
_LABELS["sales_revenue"] = _LABELS["revenue"]


def field_key(name: str) -> str:
    return re.sub(r"(?<=[a-z])(?=[A-Z])", "_", name.strip()).lower()


def business_text(text: str) -> str:
    return re.sub(r"[a-zA-Z][a-zA-Z0-9_]*", lambda m: _LABELS.get(field_key(m[0]), m[0]), text)


def _citations(facts: str) -> set[str]:
    """Index complete subject/metric/value clauses, never a bag of numbers."""
    quotes = set()
    for line in facts.splitlines():
        scope, sep, body = line.partition("：")
        if not sep:
            for clause in re.split("[。，]", line):
                compact = clause.replace(" ", "")
                if re.search(r"\d", compact):
                    quotes.add(compact)
                    if "占" in compact:
                        quotes.add(compact.replace("占", "占比为"))
                        quotes.add(compact.replace("占", "占比"))
                        quotes.add(compact.replace("占", "占比达"))
                    if compact.startswith("本批次总成本为"):
                        quotes.add(compact.removeprefix("本批次"))
                    if compact.startswith("其他费用"):
                        quotes.add(compact.replace("其他费用", "其他费用为"))
            continue
        for item in body.rstrip("。").split("，"):
            label, space, value = item.rpartition(" ")
            if not space:
                continue
            if scope.startswith("产品毛利率") and value.endswith("%"):
                subject = label
                quotes.add(f"{label}（{value}）")
                quotes.add(label + value)
                metric = "毛利率"
            else:
                subject, metric = scope, label
            for link in ("", "为", "达"):
                quotes.add(f"{subject}{metric}{link}{value}".replace(" ", ""))
                quotes.add(f"{subject}的{metric}{link}{value}".replace(" ", ""))
    return quotes


def commentary(text: str, facts: str) -> str:
    """Retain independent explanations even after unsupported claims."""
    quotes = _citations(facts)
    exact_amounts = {
        clause.replace(" ", "") for clause in re.split(r"[。，\n]", facts)
        if _CHINESE_AMOUNT.search(clause)
    }
    lines = []
    for raw in text.splitlines():
        line = re.sub(r"[*#\x60~]|__|^\s*[-+>•]\s+", "", raw).strip()
        line = re.sub(r"^[-—]{3,}\s*|\s*[-—]{3,}$", "", line).strip()
        line = re.sub(r"^\d+[.、)](?!\d)\s*", "", line)
        if not line or re.fullmatch(r"[-_=—\s]+", line):
            continue
        kept = []
        for sentence in re.split(r"(?<=[。！？!?；])", line):
            sentence = sentence.strip()
            sentence = re.sub(r"^(?:您好|你好|好的)[，,！!。\s]*", "", sentence)
            if re.match(r"^(?:作为|我已|感谢|让我们|不[，,]|修正分析|重新计算)", sentence):
                continue
            if re.search(r"[？?]|重新计算|自问自答", sentence):
                continue
            if re.search(
                r"百分之|为零|[零一二两三四五六七八九十百千万亿]+(?:成|倍|个百分点)|排名|第[一二三]|最高|最低|最优|最差|"
                r"翻倍|过半|高于|低于|超过|领先|垫底|居首|居末|合计|总计|相加",
                sentence,
            ):
                continue
            # A quote must occupy the whole opening clause. Substring
            # matching would accept a different product with the same suffix.
            claim, _, rest = sentence.partition("，")
            if re.search(r"\d|[%％‰]", rest) or _CHINESE_AMOUNT.search(rest):
                continue
            compact = claim.rstrip("。；！!").replace(" ", "")
            if _CHINESE_AMOUNT.search(claim):
                if compact not in exact_amounts:
                    continue
            elif re.search(r"\d|[%％‰]", claim) and compact not in quotes:
                continue
            kept.append(sentence)
        clean = "".join(kept)
        if clean in {"高管摘要", "分析结果", "结论", "建议"}:
            continue
        if clean and not clean.endswith(("：", ":")) and re.search(r"\w", clean):
            lines.append(business_text(clean).replace("物料清单（物料清单）", "物料清单"))
    return "\n".join(lines)


def batch_conclusion(text: str, *, batch_cost: bool = False) -> str:
    """Only format a batch explicitly marked by AIAnalysisService."""
    if batch_cost is not True:
        return ""
    block = text.partition("【用户问题】")[0]
    match = re.search(
        r"(?m)^(?:【成本汇总】\s*总成本|成本): ¥(\d+(?:,\d{3})*(?:\.\d+)?)\s*\n[• ]*原料[: ]", block
    )
    if not match:
        return ""
    total = Decimal(match[1].replace(",", ""))
    conclusion = f"本批次总成本为 {total:,.2f} 元"
    detail = block[match.end():]
    unit = re.search(r"(?m)^单位成本: ¥([0-9,.]+)/kg", detail)
    quantity = re.search(r"(?m)^产量: (\d+(?:\.\d+)?)kg", detail)
    if unit:
        conclusion += f"，每公斤成本为 {unit[1]} 元"
    elif quantity and Decimal(quantity[1]) > 0:
        per_kg = (total / Decimal(quantity[1])).quantize(Decimal("0.01"), rounding=ROUND_HALF_UP)
        conclusion += f"，按产量 {quantity[1]} 公斤计算，每公斤成本为 {per_kg} 元"
    ratios = re.match(r"\s*(约?[\d.]+)% \| 人工:?\s*(约?[\d.]+)% \| 设备:?\s*(约?[\d.]+)%", detail)
    if ratios and total > 0:
        parts = []
        for label, ratio in zip(("原料", "人工", "设备"), ratios.groups()):
            approx = ratio.startswith("约") or "." not in ratio or ratio.endswith(".00")
            parts.append(f"{label}占{'约' if approx else ''} {ratio.lstrip('约')}%")
        conclusion += "。" + "，".join(parts)
    other = re.search(r"(?m)^其他费用: ¥([0-9,.]+)$", detail)
    if other:
        conclusion += f"，其他费用 {other[1]} 元"
    return conclusion + "。"
