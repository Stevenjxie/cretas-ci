"""Purchase-order basis for factory ask-data (B673 procurement rows 14-20).

The confirmed-receipt source (``purchase``) answers receipt questions.  This
source reads effective purchase-order lines so the planner can answer order
quantity, order amount, weighted order unit price and ordered-vs-received
questions on the purchase-order basis.

Access is decided by the existing Java checks only:
* order lines require ``procurement:read`` or ``procurement:read_write``;
* amounts and unit prices require the shared PURCHASE price policy
  (``insight_price_visibility.can_view_insight_prices_for_spec``).  Without it
  the SQL never selects a price column, so no chart can carry money.
Every statement is bound to ``po.factory_id = $1`` and runs inside the tenant
``app.factory_id`` transaction of ``sources._tenant_rows``.
"""
from __future__ import annotations

import logging

import pandas as pd
from fastapi import HTTPException

import smartbi.config as config
from smartbi.services.financial import metrics as M

from . import sources
from .engine import Dataset, Series, series_candidate
from .metrics import number

logger = logging.getLogger(__name__)

SOURCE_KEY = 'purchase-order'
PERMISSION_CODES = ['procurement:read', 'procurement:read_write']
ACCESS_STATE = 'purchase_order_access'
# Why an allowed turn has no order lines ('read_failed' / 'too_many'); read only by
# the order-basis refusal path, never put into the turn's shared source errors.
LOAD_FAILURE_STATE = 'purchase_order_load_failure'
# Whitelist: approved, executing or closed orders. CLOSED is reached only from
# an approved order whose receiving was closed (PurchaseServiceImpl
# closeReceiving, "含部分到货后关闭"), so its lines were really ordered.  Drafts,
# submitted/in-approval, finance-rejected and cancelled orders are not
# effective purchase orders.
EFFECTIVE_STATUSES = ('APPROVED', 'PENDING_FINANCE_REVIEW', 'FINANCE_APPROVED', 'PARTIAL_RECEIVED', 'COMPLETED',
                      'CLOSED')
# Order-line fulfilment chart: at most this many lines, largest ordered first.
MAX_FULFILLMENT_LINES = 50
PRICE_COLUMNS_READ = frozenset({'价格单位', '计价数量', '订单单价', '订单金额'})

_SELECT = """
SELECT po.order_date AS "日期", po.id AS "订单ID", po.order_number AS "订单号", poi.id AS "订单行ID",
       poi.material_type_id AS "物料ID",
       COALESCE(NULLIF(BTRIM(rmt.name), ''), NULLIF(BTRIM(poi.material_name), ''), poi.material_type_id) AS "原料",
       po.supplier_id AS "供应商ID", COALESCE(NULLIF(BTRIM(s.name), ''), po.supplier_id, '未登记供应商') AS "供应商",
       poi.unit AS "单位", poi.quantity AS "订购数量",
       rc.received AS "实收数量", rc.unit_mismatch AS "收货单位不一致行数",
       rc.unlinked AS "未关联订单行收货行数"{price}
FROM purchase_orders po
JOIN purchase_order_items poi ON poi.purchase_order_id = po.id AND poi.deleted_at IS NULL
LEFT JOIN raw_material_types rmt ON rmt.id = poi.material_type_id AND rmt.factory_id = po.factory_id
 AND rmt.deleted_at IS NULL
LEFT JOIN suppliers s ON s.id = po.supplier_id AND s.factory_id = po.factory_id AND s.deleted_at IS NULL
LEFT JOIN LATERAL (
    SELECT COALESCE(SUM(pri.received_quantity)
                    FILTER (WHERE pri.purchase_order_item_id = poi.id AND pri.unit = poi.unit), 0) AS received,
           COUNT(pri.id) FILTER (WHERE pri.purchase_order_item_id = poi.id AND pri.unit <> poi.unit) AS unit_mismatch,
           COUNT(pri.id) FILTER (WHERE pri.purchase_order_item_id IS NULL) AS unlinked
    FROM purchase_receive_items pri
    JOIN purchase_receive_records pr ON pr.id = pri.receive_record_id AND pr.factory_id = po.factory_id
     AND pr.purchase_order_id = po.id AND pr.deleted_at IS NULL AND pr.status = 'CONFIRMED'
    WHERE pri.deleted_at IS NULL
      AND (pri.purchase_order_item_id = poi.id
           -- Legacy receipt lines without the order-line link: Java resolves them by
           -- the same material on the same order (PurchaseServiceImpl
           -- resolvePurchaseOrderItem) and converts units; they are counted here
           -- so the line is reported as a gap instead of showing a missing receipt as 0.
           OR (pri.purchase_order_item_id IS NULL AND pri.material_type_id = poi.material_type_id))
) rc ON TRUE
WHERE po.factory_id = $1 AND po.deleted_at IS NULL
  AND po.status IN ({statuses})
  AND ($2::date IS NULL OR po.order_date >= $2) AND ($3::date IS NULL OR po.order_date <= $3)
ORDER BY po.order_date, po.id, poi.id LIMIT 10001
"""
_STATUSES = ', '.join(f"'{status}'" for status in EFFECTIVE_STATUSES)
QUANTITY_SQL = _SELECT.format(price='', statuses=_STATUSES)
_PRICE_SELECT = """,
       poi.price_unit AS "价格单位", poi.quantity * poi.quantity_to_price_factor AS "计价数量",
       poi.unit_price AS "订单单价",
       COALESCE(poi.untaxed_amount_snapshot,
                ROUND(poi.quantity * poi.quantity_to_price_factor * poi.unit_price, 2)) AS "订单金额\""""
PRICED_SQL = _SELECT.format(price=_PRICE_SELECT, statuses=_STATUSES)


async def _read_rows(factory_id, sql, params):
    return await sources._tenant_rows(config.get_cretas_pool, factory_id, sql, params)


async def order_access(factory_id, auth_request):
    """Return True/False from Java, or None when the check could not be made.

    The answer is kept on the request so the turn's refusal path reuses it.
    """
    state = auth_request.state
    if hasattr(state, ACCESS_STATE):
        return getattr(state, ACCESS_STATE)
    from client_requirement import completeness_calculator
    from common.tenant_identity import caller_user_id

    user_id = caller_user_id(auth_request)
    if user_id is None or user_id <= 0:
        allowed = False
    else:
        try:
            allowed = await completeness_calculator._java_user_has_any_permission(
                factory_id, user_id, list(PERMISSION_CODES))
        except HTTPException:
            allowed = None
    setattr(state, ACCESS_STATE, allowed)
    return allowed


async def load(factory_id, request, auth_request):
    allowed = await order_access(factory_id, auth_request)
    if not allowed:
        # None (Java unreachable) reads nothing too.  The source is loaded on
        # every business ask turn, so "cannot verify" is not a source error of
        # unrelated questions; the order-basis refusal path reports it from the
        # cached state (purchase_order_unverified).
        return [], [], []
    from smartbi.services import insight_price_visibility

    can_amount = await insight_price_visibility.can_view_insight_prices_for_spec(auth_request, 'PURCHASE')
    start, end = sources.dates(request)
    # Loaded on every business ask turn: a failure here must not become a shared
    # source error (it would change caching and empty-window answers of unrelated
    # questions).  The order-basis refusal path reports it from the request state.
    try:
        rows = await _read_rows(factory_id, PRICED_SQL if can_amount else QUANTITY_SQL, (factory_id, start, end))
    except Exception:
        logger.exception('purchase-order source read failed for factory %s', factory_id)
        setattr(auth_request.state, LOAD_FAILURE_STATE, 'read_failed')
        return [], [], []
    if len(rows) > 10000:
        setattr(auth_request.state, LOAD_FAILURE_STATE, 'too_many')
        return [], [], []
    frame = pd.DataFrame([dict(row) for row in rows])
    gaps = []
    if not can_amount:
        frame = frame.drop(columns=[c for c in frame if c in PRICE_COLUMNS_READ or '金额' in c or '单价' in c])
        gaps.append({'id': 'purchase-order.amount', 'title': '采购订单金额与单价',
                     'missing': ['采购价查看权限；仅提供订购数量与到货数量']})
    title = '有效采购订单明细（已审批、执行中、已完成及已关闭） · 订购数量与订单行确认收货数量'
    if can_amount:
        title += ' · 不含税订单金额'
    dataset = Dataset(frame, f'{SOURCE_KEY} · {title}', currency='CNY') if can_amount else         Dataset(frame, f'{SOURCE_KEY} · {title}')
    return [dataset], [], gaps


def _labels(frame, name_col, id_col):
    """Same display name with different master-data IDs stays distinguishable."""
    names = frame[name_col].astype('string').str.strip().fillna('')
    ids = frame[id_col].astype('string').str.strip().fillna('') if id_col in frame else names
    per_name = pd.DataFrame({'n': names, 'i': ids}).drop_duplicates().groupby('n')['i'].nunique()
    duplicated = names.map(per_name).gt(1)
    return names.where(~duplicated, names + ' · ' + ids.str[-6:])


def _monthly(rows, label_col, value, key, title, unit, source):
    months = pd.period_range(rows['月份'].min(), rows['月份'].max(), freq='M').astype(str).tolist()
    totals = rows.groupby(['月份', label_col])[value].sum() if isinstance(value, str) else value
    if len(months) > 100 or len(totals) > 100:
        return None
    names = list(dict.fromkeys(rows[label_col]))
    points = [(f'{month} · {name}', amount) for (month, name), amount in totals.items()]
    candidate = series_candidate(Series(key, title, '采购', unit, points, source, 'nonadditive'), 'line')
    option = candidate['chart']['echartsOption']
    option['xAxis']['data'] = months
    option['legend'] = {'type': 'scroll'}
    option['series'] = [{'name': name, 'type': 'line', 'showSymbol': True, 'connectNulls': False,
                         'data': [None if pd.isna(totals.get((month, name))) else totals.get((month, name))
                                  for month in months]} for name in names]
    candidate['findings'].setdefault('limitations', []).append('没有订单的原料月份留空，不代表为 0')
    return candidate


def build(dataset, request):
    """Order-basis candidates; money views exist only when price columns were read."""
    frame = dataset.frame.copy()
    source = dataset.source
    required = {'日期', '订单号', '订单行ID', '原料', '供应商', '单位', '订购数量', '实收数量', '收货单位不一致行数',
                '未关联订单行收货行数'}
    if frame.empty:
        return [], [{'id': SOURCE_KEY, 'title': '采购订单', 'missing': ['所选期间没有有效采购订单']}]
    if not required.issubset(frame.columns):
        return [], [{'id': SOURCE_KEY, 'title': '采购订单', 'missing': sorted(required - set(frame.columns))}]
    gaps = []
    frame['订购数量'] = frame['订购数量'].map(number)
    frame['实收数量'] = frame['实收数量'].map(number)
    frame['单位'] = frame['单位'].astype('string').str.strip()
    invalid = frame['订购数量'].isna() | frame['订购数量'].lt(0) | frame['单位'].isna() | frame['单位'].eq('')
    if invalid.any():
        gaps.append({'id': 'order.quantity', 'title': '采购订单数量',
                     'missing': [f'{int(invalid.sum())}行订购数量或单位无效，未计入']})
        frame = frame[~invalid]
    if frame.empty:
        return [], gaps
    frame['原料'] = _labels(frame, '原料', '物料ID')
    frame['供应商'] = _labels(frame, '供应商', '供应商ID')
    frame['月份'] = pd.to_datetime(frame['日期'], errors='coerce').dt.strftime('%Y-%m')
    candidates = []
    for unit, rows in frame.groupby('单位'):
        totals = rows.groupby('原料')['订购数量'].sum()
        quantity = Series(f'order.material-quantity@{unit}', f'各原料采购订单订购数量（{unit}）', '采购', unit,
                          list(totals.items()), source, 'sum', metric_name='采购订单订购数量')
        candidates.append(series_candidate(quantity, 'bar_horizontal'))
        if not rows['月份'].isna().any():
            monthly = _monthly(rows, '原料', '订购数量', f'order.material-monthly-quantity@{unit}',
                               f'各原料月度采购订单订购数量（{unit}）', unit, source)
            if monthly:
                candidates.append(monthly)
        candidates.extend(_fulfillment(rows, unit, source, gaps))
    if '订单金额' in frame.columns:
        candidates.extend(_amount_views(frame, source, gaps))
    for candidate in candidates:
        candidate['priority'] = 'required'
        candidate.setdefault('engine', {})['sourceQuantityUnit'] = candidate['unit']
    return candidates, gaps


def _fulfillment(rows, unit, source, gaps):
    unit_mismatch = rows['收货单位不一致行数'].map(number).fillna(0).gt(0) | rows['实收数量'].isna()
    # Unknown counts are not 0: a missing column value excludes the line too.
    unlinked = rows['未关联订单行收货行数'].map(number)
    unlinked = unlinked.isna() | unlinked.gt(0)
    missing = []
    if unit_mismatch.any():
        missing.append(f'{int(unit_mismatch.sum())}行收货单位与订单单位不同，未折算，未计入对比')
    if (unlinked & ~unit_mismatch).any():
        missing.append(f'{int((unlinked & ~unit_mismatch).sum())}行有未关联订单行的确认收货，无法按订单行核实实收，未计入对比')
    if missing:
        gaps.append({'id': f'order.line-fulfillment@{unit}', 'title': '订单行订购与到货对比', 'missing': list(missing)})
    rows = rows[~(unit_mismatch | unlinked)]
    if rows.empty:
        return []
    labels = rows['订单号'].astype(str) + ' · ' + rows['原料'].astype(str)
    labels = labels.where(~labels.duplicated(keep=False), labels + ' · 行' + rows['订单行ID'].astype(str))
    total_ordered, total_received = float(rows['订购数量'].sum()), float(rows['实收数量'].sum())
    if len(rows) > MAX_FULFILLMENT_LINES:
        cap_note = (f'订单行共{len(rows)}行，图表只列订购数量最大的{MAX_FULFILLMENT_LINES}行；'
                    '合计与整体完成率按全部可核实行计算')
        # Own gap entry only (the excluded-lines entry holds a copy, not this list),
        # so the note appears once among gaps and once among the limitations.
        gaps.append({'id': f'order.line-fulfillment-cap@{unit}', 'title': '订单行订购与到货对比',
                     'missing': [cap_note]})
        missing.append(cap_note)
        shown = (rows['订购数量'].rank(method='first', ascending=False) <= MAX_FULFILLMENT_LINES).to_numpy()
        rows, labels = rows[shown], labels[shown]
    ordered, received = rows['订购数量'].tolist(), rows['实收数量'].tolist()
    rates = [M.ratio(r, o).value for o, r in zip(ordered, received)]
    series = Series(f'order.line-fulfillment@{unit}', f'各采购订单行订购数量与实收数量（{unit}）', '采购', unit,
                    list(zip(labels, ordered)), source, 'nonadditive', metric_name='订单行订购与实收')
    candidate = series_candidate(series, 'bar_horizontal')
    option = candidate['chart']['echartsOption']
    option['yAxis'] = {'type': 'category', 'data': labels.tolist(), 'inverse': True}
    option['xAxis'] = {'type': 'value', 'name': unit}
    option['legend'] = {'data': ['订购数量', '实收数量']}
    option['series'] = [{'name': '订购数量', 'type': 'bar', 'data': ordered},
                        {'name': '实收数量', 'type': 'bar', 'data': received}]
    candidate['tableData'] = [{'label': label, 'value': o, 'ordered': o, 'received': r, 'completionRate': rate}
                              for label, o, r, rate in zip(labels, ordered, received, rates)]
    overall = M.ratio(total_received, total_ordered).value
    candidate['kpis'] = [
        {'label': '订购数量合计', 'value': series.display(total_ordered), 'unit': unit},
        {'label': '实收数量合计', 'value': series.display(total_received), 'unit': unit},
        *([{'label': '整体到货完成率', 'value': series.display(overall), 'unit': '%'}] if overall is not None else []),
    ]
    # Excluded or capped lines are stated on the answer itself, not only as gaps.
    candidate['findings'].setdefault('limitations', []).extend(
        ['实收为订单行关联的已确认收货数量（同单位），有未关联订单行收货的行不计入，未扣采购退货', *missing])
    return [candidate]


def _amount_views(frame, source, gaps):
    frame = frame.assign(金额=frame['订单金额'].map(number), 计价=frame['计价数量'].map(number))
    missing = frame['金额'].isna() | frame['金额'].lt(0)
    if missing.any():
        gaps.append({'id': 'order.material-amount', 'title': '采购订单金额',
                     'missing': [f'{int(missing.sum())}行订单未填单价或金额无效，未计入金额与单价']})
    priced = frame[~missing]
    if priced.empty:
        return []
    candidates = []
    totals = priced.groupby('原料')['金额'].sum()
    amount = Series('order.material-amount', '各原料采购订单金额（不含税）', '采购', '元', list(totals.items()),
                    source, 'sum', metric_name='采购订单金额')
    candidates.append(series_candidate(amount, 'bar_horizontal'))
    grand = float(totals.sum())
    if grand > 0:
        shares = [(name, M.ratio(value, grand).value) for name, value in totals.items()]
        share = Series('order.material-amount-share', '各原料采购金额占比（不含税订单金额）', '采购', '%', shares,
                       source, 'nonadditive', metric_name='原料采购金额占比')
        chart = series_candidate(share, 'donut' if len(shares) <= 8 else 'bar_horizontal')
        chart['kpis'] = [{'label': name, 'value': share.display(value), 'unit': '%'} for name, value in shares]
        chart['findings'].setdefault('limitations', []).append('分母为全部原料的有效采购订单金额（不含税）')
        candidates.append(chart)
    if not priced['月份'].isna().any():
        monthly = _monthly(priced, '原料', '金额', 'order.material-monthly-amount',
                           '各原料月度采购订单金额（不含税）', '元', source)
        if monthly:
            candidates.append(monthly)
    unit_rows = priced[priced['价格单位'].notna() & priced['计价'].gt(0)]
    for price_unit, rows in unit_rows.groupby(unit_rows['价格单位'].astype(str).str.strip()):
        if not price_unit:
            continue
        price_label = f'元/{price_unit}'
        if not rows['月份'].isna().any():
            grouped = rows.groupby(['月份', '原料'])[['金额', '计价']].sum()
            prices = grouped.apply(lambda r: M.ratio(r['金额'], r['计价'], 1).value, axis=1)
            monthly = _monthly(rows, '原料', prices, f'order.material-monthly-price@{price_unit}',
                               f'各原料月加权平均采购单价（{price_label}，不含税）', price_label, source)
            if monthly:
                monthly['findings']['limitations'].append('月加权均价＝当月订单金额合计÷当月计价数量合计')
                candidates.append(monthly)
        by_supplier = rows.groupby(['原料', '供应商'])[['金额', '计价']].sum()
        prices = by_supplier.apply(lambda r: M.ratio(r['金额'], r['计价'], 1).value, axis=1)
        materials = list(dict.fromkeys(rows['原料']))
        suppliers = list(dict.fromkeys(rows['供应商']))
        points = [(f'{material} · {supplier}', value) for (material, supplier), value in prices.items()]
        series = Series(f'order.material-supplier-price@{price_unit}',
                        f'同一原料不同供应商加权平均采购单价（{price_label}，不含税）', '采购', price_label,
                        points, source, 'nonadditive', metric_name='原料供应商单价差异')
        chart = series_candidate(series, 'bar_horizontal')
        chart['chart']['chartType'] = 'scatter'
        chart['id'] = f'{series.key}:scatter'
        chart['chart']['echartsOption'] = {
            'tooltip': {'trigger': 'item'}, 'legend': {'type': 'scroll', 'data': suppliers},
            'xAxis': {'type': 'category', 'data': materials},
            'yAxis': {'type': 'value', 'name': price_label},
            'series': [{'name': supplier, 'type': 'scatter', 'symbolSize': 12,
                        'data': [prices.get((material, supplier)) for material in materials]}
                       for supplier in suppliers],
        }
        spread = []
        for material in materials:
            values = prices.xs(material, level=0).dropna()
            if len(values) > 1:
                spread.append({'label': f'{material} 供应商单价差', 'value': series.display(values.max() - values.min()),
                               'unit': price_label})
        chart['kpis'] = spread
        chart['findings'].setdefault('limitations', []).append('供应商均价＝该供应商该原料订单金额合计÷计价数量合计')
        candidates.append(chart)
    return candidates
