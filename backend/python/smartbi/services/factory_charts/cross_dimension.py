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
_QUANTITY_COLUMNS = ['日期', '产品ID', '产品', '单位', '数量']


def month_trend_candidate(data: pd.DataFrame, key: str, title: str, domain: str, unit: str,
                          source: str, note: str, *, places: int | None = None):
    """Return one multi-series line chart, or ``None`` when it cannot be drawn.

    ``data`` holds validated ``month`` (YYYY-MM), ``label`` and ``value``.
    """
    from .engine import series_candidate

    if data.empty or data[['month', 'label', 'value']].isna().any().any():
        return None
    monthly = data.groupby(['month', 'label'])['value'].sum()
    if places is not None:
        # Float sums of cent amounts must not leak binary noise into charts or tables.
        monthly = monthly.round(places)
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


def _applies(request: Any) -> bool:
    return bool(getattr(request, 'guided', False)) and not getattr(request, 'analysis_subject', None)


def _attributed(frame: pd.DataFrame, request: Any):
    """Return (identity, name, month, kept-row mask), or ``None`` when a row cannot be attributed."""
    identity = _text(frame['产品ID'])
    dates = pd.to_datetime(frame['日期'], errors='coerce')
    if identity.isna().any() or dates.isna().any():
        return None
    keep = pd.Series(True, index=frame.index)
    if getattr(request, 'period_type', 'all') != 'all':
        keep = (dates.dt.year == request.year) & dates.dt.month.between(request.start_month, request.end_month)
    return identity, _text(frame['产品']), dates.dt.strftime('%Y-%m'), keep


def sales_product_month(frame: pd.DataFrame, request: Any, source: str, can_price: bool,
                        quantity_lines: pd.DataFrame | None = None
                        ) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """Product × month order quantity from every order line, plus reconciled amounts when priced.

    The priced sales-sku frame holds reconciled orders only; ``quantity_lines``
    (``Dataset.quantity_lines``) holds every order line so both price tiers count the same orders.
    """
    from .engine import _analysis_metadata
    if not _applies(request):
        return [], []

    def gap(key, title, reason):
        return {'id': key, 'title': title, 'missing': [reason]}

    quantity_title, amount_title = '各产品月度销售订单数量趋势', '各产品月度销售金额趋势'
    lines = frame if quantity_lines is None else quantity_lines
    if lines.empty:
        return [], []
    if any(column not in lines for column in _QUANTITY_COLUMNS):
        return [], [gap(SALES_QUANTITY, quantity_title, '销售订单行的日期、产品、单位和数量')]
    attributed = _attributed(lines, request)
    if attributed is None:
        return [], [gap(SALES_QUANTITY, quantity_title, '部分订单行缺少产品或日期，无法按产品和月份归集')]
    identity, name, month, keep = attributed
    # Names are display labels only; a shared or absent name falls back to the SKU identity.
    labels = pd.DataFrame({'identity': identity, 'name': name.fillna(identity)}).drop_duplicates(
        'identity', keep='last').set_index('identity')['name']
    shared = labels.duplicated(keep=False)
    labels.loc[shared] += ' · ' + labels.index[shared]
    data = pd.DataFrame({'month': month, 'label': identity.map(labels), 'unit': _text(lines['单位']),
                         'value': lines['数量'].map(number)})[keep]
    candidates, gaps = [], []
    if data[['unit', 'value']].isna().any().any():
        gaps.append(gap(SALES_QUANTITY, quantity_title, '部分订单行缺少数量或单位，无法计算；没有按 0 处理'))
    else:
        for unit, rows in data.groupby('unit'):
            candidate = month_trend_candidate(
                rows, f'{SALES_QUANTITY}@{unit}', f'{quantity_title}（{unit}）', '销售', unit, source,
                f'{_SALES_BASIS}；含全部有效订单行，与金额是否对账无关；按{unit}分组，不同数量单位分别统计；'
                '没有记录的产品月份留空')
            if candidate is None:
                gaps.append(gap(SALES_QUANTITY, quantity_title, '产品月份组合超过图表上限，请缩小期间'))
                continue
            candidate.setdefault('engine', {})['sourceQuantityUnit'] = unit
            candidates.append(_analysis_metadata(candidate))
    if not can_price:
        # The amount chart is withheld by the price permission, not because it cannot be drawn.
        gaps.append({**gap(SALES_AMOUNT, amount_title, '当前身份没有金额查看权限，未生成金额图表'), 'permission': 'amount'})
        return candidates, gaps
    if '订单行小计' not in frame or frame.empty:
        return candidates, gaps
    priced = _attributed(frame, request)
    values = frame['订单行小计'].map(number)
    if priced is None or values.isna().any():
        gaps.append(gap(SALES_AMOUNT, amount_title, '部分订单行缺少可对账金额，无法计算；没有按 0 处理'))
        return candidates, gaps
    amounts = pd.DataFrame({'month': priced[2], 'label': priced[0].map(labels), 'value': values})[priced[3]]
    candidate = month_trend_candidate(
        amounts, SALES_AMOUNT, amount_title, '销售', '元', source,
        f'{_SALES_BASIS}；仅含已逐单对账的订单，金额为订单行折后小计，对不上账的订单不计入金额'
        '（数量图仍含全部订单）；没有记录的产品月份留空', places=2)
    if candidate is None:
        gaps.append(gap(SALES_AMOUNT, amount_title, '没有可用的已对账金额，或产品月份组合超过图表上限'))
    else:
        candidate.setdefault('engine', {})['detailUnitPolicy'] = 'currency_rows'
        candidates.append(candidate)
    return candidates, gaps
