"""Month × dimension trends built from one already-authorized dataset.

A cell without a record stays empty and an incomplete operand invalidates the
whole view: neither is ever rendered as zero. Quantities are never summed
across units, and amounts are only built when the caller holds price access.
"""
from __future__ import annotations

from typing import Any

import pandas as pd

from .metrics import Series, number

MAX_CELLS = 100
SALES_QUANTITY = 'sales.product-quantity-trend'
SALES_AMOUNT = 'sales.product-amount-trend'
_SALES_BASIS = '销售订单行口径（不含已取消、草稿和财务驳回订单）；不是发货出库量，未扣退货'


def month_trend_candidate(data: pd.DataFrame, key: str, title: str, domain: str, unit: str,
                          source: str, note: str):
    """Return one multi-series line chart, or ``None`` when it cannot be drawn.

    ``data`` holds validated ``month`` (YYYY-MM), ``label`` and ``value``.
    """
    from .engine import series_candidate

    if data.empty or data[['month', 'label', 'value']].isna().any().any():
        return None
    monthly = data.groupby(['month', 'label'])['value'].sum()
    months = pd.period_range(data['month'].min(), data['month'].max(), freq='M')
    if len(monthly) > MAX_CELLS or len(months) > MAX_CELLS:
        return None
    months = months.astype(str).tolist()
    names = list(data.groupby('label')['value'].sum().index)
    points = [(f'{month} · {name}', value) for (month, name), value in monthly.items()]
    candidate = series_candidate(Series(key, title, domain, unit, points, source, 'nonadditive'), 'line')
    option = candidate['chart']['echartsOption']
    option['xAxis']['data'] = months
    option['legend'] = {'type': 'scroll'}
    option['series'] = [
        {'name': name, 'type': 'line', 'showSymbol': True, 'connectNulls': False,
         'data': [monthly.get((month, name)) for month in months]}
        for name in names
    ]
    candidate['findings']['limitations'] = [note]
    candidate['pointSummary'] = {'count': len(candidate['tableData']), 'order': 'listed'}
    return candidate


def _text(series: pd.Series) -> pd.Series:
    return series.astype('string').str.strip().replace('', pd.NA)


def sales_product_month(frame: pd.DataFrame, source: str, can_price: bool
                        ) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Product × month order quantity, plus the reconciled line amount when priced."""
    from .engine import _analysis_metadata

    def gap(key, title, reason):
        return {'id': key, 'title': title, 'missing': [reason]}

    quantity_title, amount_title = '各产品月度销售订单数量趋势', '各产品月度销售金额趋势'
    required = ['日期', '产品ID', '产品', '单位', '数量']
    if any(column not in frame for column in required):
        return [], [gap(SALES_QUANTITY, quantity_title, '销售订单行的日期、产品、单位和数量')]
    identity = _text(frame['产品ID'])
    name = _text(frame['产品'])
    month = pd.to_datetime(frame['日期'], errors='coerce').dt.strftime('%Y-%m')
    if identity.isna().any() or month.isna().any():
        return [], [gap(SALES_QUANTITY, quantity_title, '部分订单行缺少产品或日期，无法按产品和月份归集')]
    # Names are display labels only; a shared or absent name falls back to the SKU identity.
    labels = pd.DataFrame({'identity': identity, 'name': name.fillna(identity)}).drop_duplicates(
        'identity', keep='last').set_index('identity')['name']
    shared = labels.duplicated(keep=False)
    labels.loc[shared] += ' · ' + labels.index[shared]
    data = pd.DataFrame({'month': month, 'label': identity.map(labels), 'unit': _text(frame['单位']),
                         'value': frame['数量'].map(number)})
    candidates, gaps = [], []
    if data[['unit', 'value']].isna().any().any():
        gaps.append(gap(SALES_QUANTITY, quantity_title, '部分订单行缺少数量或单位，无法计算；没有按 0 处理'))
    else:
        for unit, rows in data.groupby('unit'):
            candidate = month_trend_candidate(
                rows, f'{SALES_QUANTITY}@{unit}', f'{quantity_title}（{unit}）', '销售', unit, source,
                f'{_SALES_BASIS}；按{unit}分组，不同数量单位分别统计；没有记录的产品月份留空')
            if candidate is None:
                gaps.append(gap(SALES_QUANTITY, quantity_title, '产品月份组合超过图表上限，请缩小期间'))
                continue
            candidate.setdefault('engine', {})['sourceQuantityUnit'] = unit
            candidates.append(_analysis_metadata(candidate))
    if not can_price or '订单行小计' not in frame:
        return candidates, gaps
    amounts = data.assign(value=frame['订单行小计'].map(number))
    if amounts['value'].isna().any():
        gaps.append(gap(SALES_AMOUNT, amount_title, '部分订单行缺少可对账金额，无法计算；没有按 0 处理'))
        return candidates, gaps
    candidate = month_trend_candidate(
        amounts, SALES_AMOUNT, amount_title, '销售', '元', source,
        f'{_SALES_BASIS}；金额为逐单对账后的订单行折后小计，未对账订单不计入；没有记录的产品月份留空')
    if candidate is None:
        gaps.append(gap(SALES_AMOUNT, amount_title, '产品月份组合超过图表上限，请缩小期间'))
    else:
        candidate.setdefault('engine', {})['detailUnitPolicy'] = 'currency_rows'
        candidates.append(candidate)
    return candidates, gaps
