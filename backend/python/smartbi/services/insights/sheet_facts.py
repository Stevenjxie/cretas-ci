"""Compute sheet-local facts. Different sheets can describe the same sales."""
from itertools import islice
from math import isfinite

import pandas as pd

from smartbi.services.domain_standard_fields import STANDARD_FIELDS
from .plain_analysis import business_text, field_key


def _aliases(*keys):
    return {name.lower() for key in keys for name in [key, *STANDARD_FIELDS[key]["synonyms"]]}


_RATES = _aliases(*(k for k, v in STANDARD_FIELDS.items() if v["category"] == "rate"))
_REVENUE = _aliases("revenue", "sales_amount") | {"sales_revenue"}
_GROSS = _aliases("gross_profit")
_PRODUCT = _aliases("product") | {"product_name", "品名", "商品名称"}


def is_rate(name: str) -> bool:
    label = field_key(str(name))
    return label in _RATES or label.endswith(("_rate", "_ratio", "%", "％")) or "率" in label


def _unique(keys, aliases):
    matches = [k for k in keys if field_key(str(k)) in aliases]
    return matches[0] if len(matches) == 1 else None


def _margin(frame, revenue, profit):
    amounts = frame[[revenue, profit]].apply(pd.to_numeric, errors="coerce")
    if amounts.isna().any().any():
        return None
    sales, gross = amounts.sum()
    if sales > 0 and isfinite(sales) and isfinite(gross):
        return gross / sales * 100
    return None


def sheet_facts(comparison, sheets, *, can_view_prices):
    lines, names = [], []
    has_margin = False
    for item, sheet in zip(comparison, sheets):
        kpis = item["kpis"]
        values = [f"{business_text(str(k))} {v:,.2f}" for k, v in kpis.items()
                  if isfinite(v) and not is_rate(k)]
        frame = pd.DataFrame(sheet["data"])
        revenue = _unique(frame, _REVENUE)
        profit = _unique(frame, _GROSS)
        product = _unique(frame, _PRODUCT)
        details = []
        if can_view_prices and revenue and profit:
            rate = _margin(frame, revenue, profit)
            if rate is not None:
                values.append(f"毛利率 {rate:.1f}%")
                has_margin = True
            if product:
                # Group repeated product rows before dividing, never sum or average rates.
                groups = frame.groupby(product, sort=False)
                for name, group in islice(groups, 10):
                    rate = _margin(group, revenue, profit)
                    if rate is not None:
                        names.append(str(name))
                        details.append(f"{name} {rate:.1f}%")
                        has_margin = True
        lines.append(f"{item['sheetName']}：" + ("，".join(values) or "暂无可汇总指标") + "。")
        if details:
            scope = "（按表中顺序列前十项）" if groups.ngroups > 10 else ""
            lines.append(f"产品毛利率{scope}：" + "，".join(details) + "。")
    if not lines:
        return "无可用数据进行综合分析", []
    if can_view_prices:
        lines.append("各表可能覆盖同一笔业务，按表分别列示，收入不相加。")
    if has_margin:
        lines.append("毛利率按同一范围的毛利合计除以收入合计计算。")
    return "\n".join(lines), names
