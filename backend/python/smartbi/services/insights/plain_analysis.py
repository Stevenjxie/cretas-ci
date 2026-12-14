"""Render computed facts separately from model commentary for Chinese reports."""
import re
from decimal import Decimal, ROUND_HALF_UP

from smartbi.services.domain_standard_fields import STANDARD_FIELDS

STYLE = (
    "用中文短段落，结论先行，再解释依据和可执行建议。不要寒暄、自问自答、展示演算、"
    "使用 Markdown 或字段代码。仅引用系统提供的数字，不估算或补造数字。"
)
_LABELS = {key: field["synonyms"][0] for key, field in STANDARD_FIELDS.items() if field["synonyms"]}
_LABELS["bom"] = "物料清单"
_LABELS["sales_revenue"] = _LABELS["revenue"]


def field_key(name: str) -> str:
    return re.sub(r"(?<=[a-z])(?=[A-Z])", "_", name.strip()).lower()


def business_text(text: str) -> str:
    return re.sub(r"[a-zA-Z][a-zA-Z0-9_]*", lambda m: _LABELS.get(field_key(m[0]), m[0]), text)


def commentary(text: str, *, computed: bool) -> str:
    """With system facts, keep only qualitative explanations.

    Checking membership in a set of numbers would still allow swapping two
    products' margins. Only the system renderer may bind figures to subjects.
    """
    lines = []
    rejected = 0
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
            if computed and re.search(
                r"\d|[%％‰]|百分之|为零|[零一二三四五六七八九十百千万亿]+元|排名|第[一二三]|最高|最低|高于|低于|合计|总计|相加",
                sentence,
            ):
                rejected += 1
                # Repeated unsupported claims leave disconnected headings and
                # conclusions. Fall back to the complete statistics block.
                if rejected >= 2:
                    return ""
                continue
            kept.append(sentence)
        clean = "".join(kept)
        if clean and not clean.endswith(("：", ":")) and re.search(r"\w", clean):
            lines.append(business_text(clean))
    return "\n".join(lines)


def batch_conclusion(text: str) -> str:
    """Read AIAnalysisService's enhanced/basic cost blocks, excluding period totals."""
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
    ratios = re.match(r"\s*([\d.]+)% \| 人工:?\s*([\d.]+)% \| 设备:?\s*([\d.]+)%", detail)
    if ratios and total > 0:
        conclusion += f"。原料占 {ratios[1]}%，人工占 {ratios[2]}%，设备占 {ratios[3]}%"
    return conclusion + "。"
