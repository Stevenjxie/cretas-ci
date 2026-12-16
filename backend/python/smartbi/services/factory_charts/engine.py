"""Approved factory catalogue: semantic eligibility before chart/AI selection.

No restaurant templates and no arbitrary numeric-column recommendations.
"""
import re
import hashlib
import json
import logging
from dataclasses import dataclass, field

import pandas as pd

import smartbi.services.charts  # register the existing strategies
from smartbi.services.charts.registry import get_strategy
from smartbi.services.financial import metrics as M
from smartbi.services.financial.base import _sanitize_for_json
from smartbi.services.financial_dashboard import FinancialDashboardService
from .alerts import ratio_alert
from .metrics import Series, display, grouped, number
from .display_text import source_display
from .newstock_buckets import CONTRACT_KEY, contract as stock_count_contract, positive_balance, prepare_rows as prepare_stock_rows


logger = logging.getLogger(__name__)


ALIASES = {
    'date': ('日期', '月份', '生产日期', '入库日期', '销售日期', '会计期间'),
    'product': ('产品', '产品名称', 'SKU', '品类'),
    'process': ('工序', '工序名称', '产线'),
    'material': ('原料', '原料名称', '物料'),
    'supplier': ('供应商', '供应商名称'),
    'unit': ('单位', '数量单位'),
    'output': ('产量', '实际产量', '产出数量'),
    'planned': ('计划产量', '计划数量'),
    'input': ('投入量', '投入数量'),
    'good': ('良品数', '合格数'),
    'defect': ('不良数', '缺陷数', '不合格数'),
    'inspected': ('检验数', '检验数量'),
    'cost': ('总成本',),
    'material_cost': ('材料成本', '原料成本'),
    'labor_cost': ('人工成本',),
    'equipment_cost': ('设备成本',),
    'other_cost': ('其他成本',),
    'sales': ('销售金额', '销售额'),
    'inflow': ('入库数量', '实收数量'),
    'purchase': ('采购金额', '入库金额'),
    'stock': ('库存数量', '可用数量'),
    'age': ('库龄天数',),
    'expiry': ('距到期天数', '临期天数'),
}
OPTIONAL_FINANCIAL = {'cost_flow_sankey', 'hr_cost_analysis', 'bullet_chart', 'small_multiples'}
FINANCIAL_NAMES = {'budget_achievement', 'yoy_mom_comparison', 'pnl_waterfall',
    'expense_yoy_budget', 'category_yoy_comparison', 'gross_margin_trend',
    'category_structure_donut', 'variance_analysis', 'channel_analysis',
    'product_ranking', 'business_unit_analysis', 'kpi_scorecard'} | OPTIONAL_FINANCIAL


@dataclass
class Dataset:
    frame: pd.DataFrame
    source: str
    financial: bool = False
    sheet_name: str = ''
    currency: str = ''
    # Quantity-only rows that a view may need beside ``frame`` (sales-sku: every
    # order line, while the priced frame keeps reconciled orders only).
    quantity_lines: object = field(default=None, compare=False, repr=False)


_UNSCOPABLE_SUBJECT_SOURCES = ('cashflow', 'allfactorycash', 'oee', 'oee-sheet',
                               'receivables', 'historical-inventory')
_GUIDED_SPECIALIZED_PREFIXES = ('cost.dual', 'cost.distribution', 'cost.scatter',
                                 'production.fused', 'production.anomaly')
_TRUSTED_SOURCE_PREFIXES = frozenset({
    'customer-source-sales', 'purchase-batch-lineage',
    'finished-goods-shipment', 'finished-goods-inventory', 'wip-inventory',
    'commerce-joint',
})
# B064 (2026-12-11): fixed, server-owned planner descriptions for native charts whose
# id alone does not say which business metric they answer.  The native sales source
# (sources.SALES_SQL) is the only income figure a native factory has: saved sales-order
# totals.  It only exists when the caller may see amounts ('元' charts are dropped
# without price permission), so naming it here adds no amount to a no-price catalogue.
NATIVE_METRIC_LABELS = {'sales.sales.trend': '营业收入（销售订单口径）'}
NATIVE_METRIC_DESCRIPTIONS = {
    'sales.sales.trend': NATIVE_METRIC_LABELS['sales.sales.trend'] + '按日趋势：销售订单已保存总额，含订单折扣，'
                         '不含草稿、取消、财务驳回单，未扣退货，非开票确认收入；单位元',
}

_FAMILY_LABELS = {
    'production.output': '产量趋势', 'production.products': '产品产量',
    'production.product-share': '按产品的产量占比（同单位总产量为分母）',
    'production.product-trend': '各产品月度产量趋势（月×产品）',
    'sales.product-quantity-trend': '各产品月度销售订单数量趋势（月×产品，订单口径，非发货出库）',
    'sales.product-amount-trend': '各产品月度销售金额趋势（月×产品，逐单对账的订单行折后金额）',
    'order.material-quantity': '采购订单口径·按原料订购数量', 'order.material-amount': '采购订单口径·按原料订单金额',
    'order.material-amount-share': '采购订单口径·各原料金额占总采购金额比例',
    'order.material-monthly-quantity': '采购订单口径·各原料月度订购数量（月×原料）',
    'order.material-monthly-amount': '采购订单口径·各原料月度订单金额（月×原料）',
    'order.material-monthly-price': '采购订单口径·各原料月加权平均单价（月×原料）',
    'order.material-supplier-price': '采购订单口径·同一原料不同供应商加权单价（原料×供应商）',
    'order.line-fulfillment': '采购订单口径·各订单行订购数量与实收数量对比',
    'production.quality': '生产良品率', 'production.yield': '生产出成率',
    'quality.pass': '检验合格率', 'quality.defect': '检验不良率',
    'quality.counts': '不良排名', 'sales.trend': '销售金额趋势',
    'sales.products': '产品销售结构', 'purchase.trend': '采购入库金额趋势',
    'purchase.suppliers': '供应商入库金额', 'purchase.quantity': '采购入库数量',
    'stock.materials': '可用库存数量', 'cost.structure': '生产成本结构',
    'cost.unit': '产品单位成本', 'production.plan': '计划与实际产量',
    'production.heatmap': '日期与维度产量', 'production.oee': '设备OEE',
    'finance': '财务指标',
    'cost.dual': '产量与单位成本双轴', 'cost.distribution': '批次单位成本分布',
    'cost.scatter': '批次产量与单位成本关联', 'production.fused': '生产质量成本联合趋势',
    'production.anomaly': '批次产量偏离观察', 'production.slope': '两期产品变化',
    'production.plan-rate': '累计计划达成率', 'stock.turnover': '库存金额周转',
    'stock.history': '历史库存余额',
    'stock.age': '库存账龄', 'stock.expiry': '库存效期',
    'finished_goods.inventory.current': '当前成品库存',
    'finished_goods.shipment': '成品发货数量',
    'purchase.inventory': '采购入库与批次库存',
    'sales.customer_source': '客户来源获客归因',
    'sales.stock': '销售-发货-库存', 'customer.channel': '客户-显式渠道-产品',
    'production.inspection_fused': '生产-检验-成本联合',
    'plan-flow': '普通Web在制过账流',
}
_PRODUCT_ID_NAMES = {
    '产品id', '产品编号', '产品编码', 'sku', 'sku编码', 'product_id',
    'productid', 'product_type_id', 'producttypeid', '产品类型id',
}


def _product_columns(frame, source):
    """Return product name and identity columns without treating names as IDs."""
    # Trusted relationship frames may carry both the raw product label and a
    # display-safe ``产品（单位）`` dimension.  Prefer the exact raw label so
    # the catalogue remains subject-selectable instead of treating the
    # normalized aliases as an ambiguous duplicate.
    product_name = (next((column for column in frame.columns if str(column).strip() == '产品'), None)
                    if frame.attrs.get('commerce_trusted') is True or source == 'finished-goods-inventory' else None)
    product_name = product_name or columns(frame).get('product')
    identity = None
    for column in frame.columns:
        normalized = re.sub(r'[（(].*?[）)]', '', str(column)).strip().lower()
        if normalized in _PRODUCT_ID_NAMES:
            identity = column
            break
    # A lone SKU is the only safe dual-purpose column: it is both the exact
    # displayed label and the source identity.
    if identity is not None and product_name == identity:
        return identity, identity
    return product_name, identity


def _subject_identity(identity, name):
    if identity not in (None, '') and pd.notna(identity):
        return 'id:' + str(identity).strip()
    return 'name:' + str(name)


def _subject_id(identity_kind, identity_value, *, material_stock=False):
    namespace = 'smartbi-material-subject-v1' if material_stock else 'smartbi-subject-v2'
    return 'product-' + hashlib.sha256(
        f'{namespace}:{identity_kind}:{identity_value}'.encode('utf-8')).hexdigest()[:16]


def _blacklake_sku_source(source):
    from smartbi.services.external_production import SOURCE_KEY
    from .blacklake_cost import SOURCE_KEY as COST_SOURCE_KEY

    return source in (SOURCE_KEY, COST_SOURCE_KEY)


def _subject_columns(frame, material_stock, source):
    if material_stock:
        return ("原料" if "原料" in frame else None, "物料ID" if "物料ID" in frame else None)
    return _product_columns(frame, source)


def _catalog_entries(datasets, can_price, *, material_stock=False):
    entries = {}
    names_to_ids = {}
    for dataset in datasets:
        source = str(dataset.source).split(' · ', 1)[0].lower()
        if material_stock and source != "inventory":
            continue
        if source.startswith(_UNSCOPABLE_SUBJECT_SOURCES):
            continue
        if getattr(dataset, 'financial', False) and not can_price:
            continue
        blacklake_sku = _blacklake_sku_source(source)
        name_col, id_col = _subject_columns(dataset.frame, material_stock, source)
        if not name_col or name_col not in dataset.frame:
            continue
        for _, row in dataset.frame.iterrows():
            name = row.get(name_col)
            if pd.isna(name) or not str(name).strip():
                continue
            name = str(name)
            if material_stock and name == "未关联物料":
                continue
            identity = row.get(id_col) if id_col is not None else None
            if identity is not None and pd.notna(identity) and str(identity).strip():
                kind, value = 'id', str(identity).strip()
            else:
                kind, value = 'name', name
            sid = _subject_id(kind, value, material_stock=material_stock)
            sku = row.get('产品编码') if blacklake_sku else None
            if blacklake_sku and not sku:
                continue
            label = f'{name} · {sku}' if sku and name != sku else name
            entry = {'id': sid, 'label': label, 'name': name, 'kind': kind, 'value': value}
            if sku:
                entry['sku'] = sku
            entries.setdefault(sid, entry)
            if not sku:
                names_to_ids.setdefault(name, set()).add(sid)
    # Name-only rows are aliases only when exactly one ID-backed identity owns
    # that exact name.  This prevents a dead name-only subject and prevents
    # silently combining two same-name SKUs.
    id_by_name = {}
    for sid, entry in entries.items():
        if entry['kind'] == 'id' and not entry.get('sku'):
            id_by_name.setdefault(entry['name'], set()).add(sid)
    for sid, entry in list(entries.items()):
        if entry['kind'] != 'name':
            continue
        ids = id_by_name.get(entry['name'], set())
        if len(ids) == 1:
            names_to_ids[entry['name']] = set(ids)
            entries.pop(sid, None)
        elif len(ids) > 1:
            names_to_ids[entry['name']] = set(ids)
            entries.pop(sid, None)
    # Name-only records may join an ID-backed subject only when that name has
    # exactly one canonical identity in the authorized catalogue.
    return entries, names_to_ids


def _family_key(candidate_id):
    """Return a semantic family before the per-unit/product opaque suffix."""
    raw = str(candidate_id or '').split('@', 1)[0]
    raw = raw.split(':', 1)[0]
    # Specialized financial IDs have a stable chart type after finance.
    return raw


def _analysis_metadata(candidate):
    family_id = _family_key(candidate.get('id'))
    label = _FAMILY_LABELS.get(family_id)
    if not label:
        # Titles can contain product names, so they are intentionally not used
        # as the family label.  Keep an opaque, stable fallback for new views.
        label = candidate.get('metric') or family_id.rsplit('.', 1)[-1].replace('_', ' ')
    analysis = {'familyId': family_id, 'familyLabel': label}
    source_unit = candidate.get('engine', {}).get('sourceQuantityUnit')
    if source_unit is not None and str(source_unit).strip():
        analysis['sourceQuantityUnit'] = str(source_unit).strip()
    candidate['analysis'] = analysis
    if candidate.get('source'):
        candidate['sourceDisplay'] = source_display(candidate['source'])
    return candidate


def analysis_subjects(datasets, can_price, *, material_stock=False):
    """Build the guided product catalogue from already-authorized data only."""
    found, names_to_ids = _catalog_entries(datasets, can_price, material_stock=material_stock)
    labels = {}
    for name, ids in names_to_ids.items():
        if len(ids) > 1:
            for sid in ids:
                if not found[sid].get('sku'):
                    labels[sid] = f'{name} · {sid[-6:]}'
    return sorted(({ 'id': sid, 'label': labels.get(sid, entry['label']),
                     **({'sku': entry['sku']} if entry.get('sku') else {}) }
                   for sid, entry in found.items()), key=lambda item: (item['label'], item['id']))


def scope_datasets(datasets, request, subjects, can_price, *, material_stock=False):
    """Apply an opaque subject to product-bearing frames before build()."""
    if not getattr(request, 'guided', False):
        return list(datasets), None, '全厂范围'
    if not getattr(request, 'analysis_subject', None):
        return list(datasets), None, '全厂范围'
    requested = str(request.analysis_subject)
    entries, names_to_ids = _catalog_entries(datasets, can_price, material_stock=material_stock)
    chosen = entries.get(requested)
    if not chosen:
        return [], {'id': 'analysis.subject', 'title': '分析主题',
                    'missing': ['所选分析主题不在当前授权数据目录中']}, '所选产品当前无数据'
    label = chosen['label']
    scoped = []
    product_data_found = False
    excluded_sources = []
    for dataset in datasets:
        source = str(dataset.source).split(' · ', 1)[0].lower()
        if material_stock and source != "inventory":
            continue
        if bool(chosen.get('sku')) != _blacklake_sku_source(source):
            # External SKU identity is not a verified join to native products.
            excluded_sources.append(source)
            continue
        product_col, identity_col = _subject_columns(dataset.frame, material_stock, source)
        if source.startswith(_UNSCOPABLE_SUBJECT_SOURCES):
            # A product-scoped answer must not retain full-factory OEE/cash
            # frames: they cannot prove the selected product and would leak
            # unrelated factory scope into the response.
            excluded_sources.append(source)
            continue
        if not product_col:
            excluded_sources.append(source)
            continue
        def matches(row):
            name = row.get(product_col)
            if pd.isna(name):
                return False
            identity = row.get(identity_col) if identity_col is not None else None
            if identity is not None and pd.notna(identity) and str(identity).strip():
                return _subject_id('id', str(identity).strip(), material_stock=material_stock) == requested
            # A name-only source can join only when its exact name maps to one
            # canonical catalog identity; ambiguous names are excluded.
            name = str(name)
            return len(names_to_ids.get(name, set())) == 1 and requested in names_to_ids.get(name, set())
        mask = dataset.frame.apply(matches, axis=1)
        frame = dataset.frame.loc[mask].copy()
        if not frame.empty:
            product_data_found = True
            scoped.append(Dataset(frame, dataset.source, dataset.financial,
                                  dataset.sheet_name, dataset.currency))
    if not product_data_found:
        return [], {'id': 'analysis.subject.data', 'title': '分析主题',
                    'missing': ['所选产品当前没有可按产品限定的明细数据']}, '所选产品当前无数据'
    gap = None
    if excluded_sources:
        names = '、'.join(sorted(set(excluded_sources)))
        gap = {'id': 'analysis.subject.scope', 'title': '分析主题范围',
               'missing': [f'以下来源无法按产品限定，已从本次主题分析排除：{names}']}
    return scoped, gap, f'已选择分析主题：{label}'


def columns(frame):
    clean = [(re.sub(r'[（(].*?[）)]', '', str(c)).strip(), c) for c in frame.columns]
    return {key: matches[0] if len(matches := [c for name, c in clean if name in names]) == 1 else None
            for key, names in ALIASES.items()}


def money_allowed(dataset):
    frame = dataset.frame
    headers = ' '.join(map(str, frame.columns)) + ' ' + dataset.sheet_name
    normalized = [re.sub(r'[（(].*?[）)]', '', str(c)).strip() for c in frame.columns]
    if len(set(normalized)) != len(normalized):
        return False
    if re.search(r'美元|欧元|港元|日元|USD|EUR|HKD|JPY', headers, re.I):
        return False
    if '币种' in frame:
        return frame['币种'].notna().all() and set(frame['币种'].astype(str)).issubset({'CNY', '元', '人民币'})
    return dataset.currency == 'CNY' or bool(re.search(r'（(?:人民币|[千万元亿]*)元）|\((?:人民币|[千万元亿]*)元\)', headers))


def is_financial(frame):
    text = ' '.join(str(c) for c in frame.columns)
    explicit = re.search(r'营业收入|营业成本|毛利|净利|费用', text)
    return bool(explicit or (re.search(r'预算|目标|本年|上年', text)
                            and not re.search(r'产量|库存|入库|检验|工序', text)))


def _financial_findings(chart, detail, mapping):
    from smartbi.services import financial_findings as F
    out = F._Findings()
    t = chart['chartType']
    perf = M.performance_view(detail)
    if t in ('budget_achievement', 'variance_analysis', 'bullet_chart'):
        F._budget(perf, out)
    elif t == 'expense_yoy_budget':
        F._expenses(detail, out)
    elif t in ('yoy_mom_comparison', 'cashflow_trend'):
        F._yoy(perf, out)
        F._mom(perf, out)
    elif t in ('category_structure_donut', 'category_yoy_comparison', 'product_ranking'):
        F._categories(perf, out)
    elif t == 'business_unit_analysis':
        F._units(perf, out)
    elif t in ('pnl_waterfall', 'cost_flow_sankey'):
        F._pnl(detail, out)
    facts = {'good': list(out.good), 'attention': list(out.attention), 'suggestions': list(out.suggestions)}
    if not any(facts.values()):
        for k in chart.get('kpis', []):
            if k.get('value') not in (None, '-', ''):
                text = f"{k['label']} {k['value']}{k.get('unit', '')}"
                facts['attention' if k.get('trend') == 'down' else 'good'].append(text)
        if facts['good'] or facts['attention']:
            facts['suggestions'].append('与来源明细核对：' + (facts['attention'] or facts['good'])[0])
    note = chart.get('metadata', {}).get('note')
    if note:
        facts['attention'].append(note)
        facts['limitations'] = [note]
    return facts


def financial_candidates(dataset, request, can_price):
    service = FinancialDashboardService()
    if not can_price:
        return [], [{'id': 'finance', 'title': '财务指标', 'missing': ['当前身份无金额指标查看权限']}]
    detail, mapping, period = service._prepare(dataset.frame, request.year, request.period_type,
        request.start_month, request.end_month, dataset.sheet_name)
    if mapping.value_kind != 'ratio' and not money_allowed(dataset):
        return [], [{'id': 'finance.currency', 'title': '财务金额', 'missing': ['明确且唯一的人民币币种或金额单位；未知币种或单位同义列冲突不能标为元']}]
    results = service.registry.build_all_available(detail, mapping, period, request.year)
    eligible, gaps = [], []
    built = {c['chartType']: c for c in results}
    for info in service.registry.list_all():
        t = info['chartType']
        if t not in FINANCIAL_NAMES:
            continue
        c = built.get(t)
        key = f'finance.{t}'
        optional = t in OPTIONAL_FINANCIAL
        category_limit = {'category_yoy_comparison': 8, 'small_multiples': 9}.get(t)
        if category_limit and 'category' in detail and detail['category'].nunique() > category_limit:
            gaps.append({'id': key, 'title': info['displayName'], 'missing': [f'该图最多{category_limit}个完整品类，请先明确筛选范围；不静默截断品类']})
            continue
        if not c or not c.get('success'):
            if c and (c.get('error') or c.get('metadata', {}).get('dataQuality') == 'error'):
                gaps.append({'id': key, 'title': info['displayName'], 'missing': ['图表生成失败，请刷新重试或联系管理员'], 'error': True})
                continue
            gap = next((g for g in service.registry.list_unavailable(mapping) if g['chartType'] == t), {})
            reason = (c or {}).get('metadata', {}).get('reason') or gap.get('reason') or '缺少这张图所需的可计算指标'
            gaps.append({'id': key, 'title': info['displayName'], 'missing': [reason]})
            continue
        if optional and not request.include_optional:
            continue
        eligible.append({'id': key, 'title': info['displayName'], 'metric': info['displayName'],
            'domain': '财务', 'priority': 'optional' if optional else 'required',
            'reason': f"{period['label']}的来源表已满足{info['displayName']}计算条件",
            'source': dataset.source, 'unit': '',
            'findings': _financial_findings(c, detail, mapping),
            'kpis': c.get('kpis', []), 'tableData': c.get('tableData'),
            'chart': {'chartType': t, 'echartsOption': c['echartsOption']}})
        _analysis_metadata(eligible[-1])
    return eligible, gaps


def _option(series, kind):
    points = series.points
    if kind in ('pareto', 'bar_horizontal'):
        points = sorted(points, key=lambda p: p[1], reverse=True)
    frame = pd.DataFrame(points, columns=['项目', f'{series.title}（{series.unit}）'])
    field = frame.columns[1]
    option = get_strategy(kind).build(frame, x_field='项目', y_fields=[field])
    if kind in ('line', 'area'):
        for line in option.get('series', []):
            # Smoothing would draw weekend dips as steep curves between days.
            line['smooth'] = False
        # The generic strategy may rescale large monetary values to 万/千.
        # Factory cards must retain the source unit and exact source values;
        # only the date-axis completion below may add None for an absent day.
        option.setdefault('series', [{}])[0]['data'] = [value for _, value in points]
        y_axis = option.get('yAxis')
        if isinstance(y_axis, list):
            if y_axis:
                y_axis[0]['name'] = series.unit
        elif isinstance(y_axis, dict):
            y_axis['name'] = series.unit
    if kind in ('bar', 'bar_horizontal') and series.unit == '%' and points and all(0 <= v <= 100 for _, v in points):
        # B484: 良品率/合格率这类占比柱图, 数据最高 100 时 ECharts 自动把轴顶推到 120; 百分比封顶 100。
        # 只在每个点都落在 0-100 时封顶: 出成率可以超过 100, 那种图不能被截。
        value_axes = option.get('xAxis' if kind == 'bar_horizontal' else 'yAxis')
        for axis in value_axes if isinstance(value_axes, list) else [value_axes]:
            if isinstance(axis, dict) and axis.get('type', 'value') == 'value':
                axis.update(min=0, max=100)
    if series.key.startswith('stock.history@'):
        return option
    if kind == 'bar_horizontal':
        # Long batch/SKU labels can leave a narrow value axis in a chart card.
        option.setdefault('xAxis', {}).setdefault('axisLabel', {})['hideOverlap'] = True
    if kind in ('line', 'area') and all(re.fullmatch(r'\d{4}-\d{2}-\d{2}', label) for label, _ in points):
        observed = dict(points)
        axis = pd.date_range(min(observed), max(observed), freq='D')
        if len(axis) <= 1000:
            labels = axis.strftime('%Y-%m-%d').tolist()
            rendered = dict(points)
            option['xAxis']['data'] = labels
            option['series'][0]['data'] = [rendered.get(label) for label in labels]
            option['series'][0]['connectNulls'] = False
        else:
            option['_factoryUnavailable'] = '日期跨度超过连续轴安全上限，请先按月汇总或缩小期间'
    elif kind in ('line', 'area') and all(re.fullmatch(r'\d{1,2}月', label) for label, _ in points):
        rendered = dict(points)
        months = [int(label[:-1]) for label, _ in points]
        labels = [f'{m}月' for m in range(min(months), max(months) + 1)]
        option['xAxis']['data'] = labels
        option['series'][0]['data'] = [rendered.get(label) for label in labels]
        option['series'][0]['connectNulls'] = False
    if kind == 'pareto':
        # Both the graph and any cumulative facts use this one metrics object.
        ordered = Series(**{**series.__dict__, 'points': points})
        option['series'][1]['data'] = ordered.cumulative
    option['animation'] = False
    option.setdefault('tooltip', {'trigger': 'axis'})
    option.setdefault('grid', {'left': '8%', 'right': '8%', 'top': 45, 'bottom': 65, 'containLabel': True})
    return option


def series_candidate(series, kind, optional=False):
    total = series.total
    candidate = {'id': f'{series.key}:{kind}', 'title': series.title,
        'metric': series.metric_name or series.title, 'domain': series.domain,
        'priority': 'optional' if optional else 'required',
        'reason': f'看{series.title}（{series.unit}）的变化，点图可查看原始明细',
        'source': series.source, 'unit': series.unit, 'findings': series.findings(),
        'chart': {'chartType': kind, 'echartsOption': _option(series, kind)},
        'kpis': [] if total is None else [{'label': '累计口径' if series.aggregate != 'sum' else '合计', 'value': series.display(total), 'unit': series.unit}],
        'tableData': [{'label': label, 'value': value} for label, value in series.points]}
    alert = ratio_alert(series)
    if alert:
        candidate['alert'] = alert
    if kind in ('line', 'area'):
        limitation = '没有记录的日期不画，不代表停产'
        candidate['findings']['attention'].append(limitation)
        candidate['findings'].setdefault('limitations', []).append(limitation)
    return _analysis_metadata(candidate)


def quantity_ratio_series(frame, cols, source, key, title, value_key, denominator_key):
    """Build unit-scoped ratios from the same observations as the chart bars."""
    value, denominator, unit = (cols[name] for name in (value_key, denominator_key, 'unit'))
    if key == 'production.quality' and value and denominator and any(
        frame[col].map(number).dropna().lt(0).any() for col in (value, denominator)
    ):
        value = None
    if not (value and denominator and unit):
        return [], [{'id': key, 'title': title,
                     'missing': [ALIASES[value_key][0], ALIASES[denominator_key][0], '同一数量单位']}]
    readings, gaps = [], []
    for u, group in frame.groupby(unit, dropna=False):
        if pd.isna(u) or not str(u).strip():
            gaps.append({'id': key, 'title': title, 'missing': ['明确的分子分母单位']})
            continue
        points = grouped(group, cols['product'] or cols['date'] or '', value,
                         ratio_denominator=denominator, bounded=key != 'production.yield')
        if not points:
            gaps.append({'id': key, 'title': title, 'missing': ['完整的分子分母，分母需大于零且数量关系有效']})
            continue
        readings.append((str(u).strip(), Series(
            f'{key}@{u}', f'{title}（{u}口径）', '质量' if key.startswith('quality') else '生产', '%',
            points, source, 'ratio', M.total(group[value].map(number)), M.total(group[denominator].map(number)),
        )))
    return readings, gaps


def _production_product_views(frame, cols, source):
    """Aggregate the authorized completed-batch observations by SKU and unit."""
    product, product_id = _product_columns(frame, 'production')
    output, unit, day = (cols[key] for key in ('output', 'unit', 'date'))
    if not (product and output and unit):
        return []
    data = pd.DataFrame({
        'product': frame[product].astype('string').str.strip(),
        'unit': frame[unit].astype('string').str.strip(),
        'quantity': frame[output].map(number),
    })
    if data.isna().any().any() or data[['product', 'unit']].eq('').any().any():
        return []
    if product_id and product_id != product:
        ids = frame[product_id].astype('string').str.strip().replace('', pd.NA)
        if ids.isna().any():
            return []
        labels = data.assign(identity=ids).drop_duplicates('identity', keep='last').set_index('identity')['product']
        duplicates = labels.duplicated(keep=False)
        labels.loc[duplicates] += ' · ' + labels.index[duplicates]
        data['product'] = ids.map(labels)
    if day:
        data['month'] = pd.to_datetime(frame[day], errors='coerce').dt.strftime('%Y-%m')

    candidates = []
    for quantity_unit, rows in data.groupby('unit'):
        totals = rows.groupby('product')['quantity'].sum()
        unit_note = f'按{quantity_unit}分组，不同数量单位分别统计'
        if totals.sum() > 0:
            points = [(name, M.ratio(quantity, totals.sum()).value) for name, quantity in totals.items()]
            value = Series(f'production.product-share@{quantity_unit}', f'各产品产量占比（{quantity_unit}）',
                           '生产', '%', points, source, 'nonadditive', quantity_places=2)
            share = series_candidate(value, 'bar_horizontal')
            share['kpis'] = [{'label': name, 'value': value.display(percent), 'unit': '%'}
                             for name, percent in points]
            share['findings']['limitations'] = [unit_note + '；分母为相同单位的所有产品产量']
            candidates.append(share)
        if 'month' not in rows or rows['month'].isna().any():
            continue
        from .cross_dimension import month_trend_candidate
        trend = month_trend_candidate(
            rows.rename(columns={'product': 'label', 'quantity': 'value'}),
            f'production.product-trend@{quantity_unit}', f'各产品月度产量趋势（{quantity_unit}）',
            '生产', quantity_unit, source, unit_note + '；没有记录的产品月份留空')
        if trend is not None:
            candidates.append(trend)
    for candidate in candidates:
        candidate['pointSummary'] = {'count': len(candidate['tableData']), 'order': 'listed'}
        candidate.setdefault('engine', {})['sourceQuantityUnit'] = candidate['id'].split('@', 1)[1].split(':', 1)[0]
    return candidates


def factory_candidates(dataset, request, can_price):
    frame = dataset.frame.copy()
    cols = columns(frame)
    eligible, gaps = [], []
    monetary = {'总成本','材料成本','原料成本','人工成本','设备成本','其他成本','销售金额','销售额','采购金额','入库金额',
                '平均库存金额','同期销货成本','同期领料成本','订单行小计','SKU折后金额','订单总额','销售订单总额','入库单价','采购单价'}
    sheet_factor = 1e8 if '亿元' in dataset.sheet_name else 1e4 if '万元' in dataset.sheet_name else 1e3 if '千元' in dataset.sheet_name else 1
    for col in frame.columns:
        if re.sub(r'[（(].*?[）)]','',str(col)).strip() in monetary:
            factor = (1e8 if '亿元' in str(col) else 1e4 if '万元' in str(col) else 1e3 if '千元' in str(col)
                      else 1 if re.search(r'[（(](?:人民币)?元[）)]',str(col)) else sheet_factor)
            frame[col] = frame[col].map(lambda v: None if number(v) is None else number(v)*factor)
    if not money_allowed(dataset):
        can_price = False
        gaps.append({'id': 'currency', 'title': '金额指标', 'missing': ['明确且一致的人民币币种列或人民币单位表头；不能把外币或未知币种标为元']})
    # Negative physical facts are invalid observations; keep monetary/stock
    # anomalies separate rather than letting cancellations hide bad rows.
    for key in ('output', 'planned', 'input', 'good', 'defect', 'inspected', 'inflow'):
        col = cols[key]
        if col and frame[col].map(number).dropna().lt(0).any():
            frame[col] = None
            gaps.append({'id': key, 'title': ALIASES[key][0], 'missing': ['非负物理量；来源含负数，不能作为正常产量或收货量展示']})
    if frame.empty:
        return [], [{'id': dataset.source, 'title': dataset.source, 'missing': ['该期间没有来源记录']}]
    date_col = cols['date']
    if request.period_type != 'all' and not date_col:
        return [], [{'id': dataset.source, 'title': dataset.source, 'missing': ['日期列；无法用无日期的数据声称已按期间筛选']}]
    if request.period_type != 'all' and date_col:
        texts = frame[date_col].astype(str)
        if not texts.str.match(r'^\d{4}[-/]').all():
            return [], [{'id': dataset.source, 'title': dataset.source, 'missing': ['日期缺少年份，无法核对所选期间']}]
        dates = pd.to_datetime(texts, errors='coerce')
        if dates.isna().any():
            return [], [{'id': dataset.source, 'title': dataset.source, 'missing': ['日期包含无效值']}]
        frame = frame[(dates.dt.year == request.year) & dates.dt.month.between(request.start_month, request.end_month)]
    if frame.empty:
        return [], [{'id': dataset.source, 'title': dataset.source, 'missing': ['所选期间没有记录']}]

    def add(key, title, domain, value_key, dimension_key, unit, kinds, denominator_key='', *, metric_name=None):
        value, dim = cols.get(value_key), cols.get(dimension_key)
        denominator = cols.get(denominator_key) if denominator_key else None
        missing = [ALIASES[k][0] for k in (value_key, dimension_key) if not cols.get(k)]
        if denominator_key and not denominator:
            missing.append(ALIASES[denominator_key][0])
        if unit == 'quantity' and not cols['unit']:
            missing.append('明确的数量单位')
        if unit == '元' and not can_price:
            missing.append('金额指标查看权限')
        if missing:
            gaps.append({'id': key, 'title': title, 'missing': missing})
            return
        if unit == 'quantity' and (frame[cols['unit']].isna().any() or frame[cols['unit']].astype(str).str.strip().eq('').any()):
            gaps.append({'id': key, 'title': title, 'missing': ['部分数量缺少单位，不能混加']})
            return
        units = frame.groupby(cols['unit'], dropna=False) if unit == 'quantity' else [(unit, frame)]
        for actual_unit, group in units:
            points = grouped(group, dim, value, ratio_denominator=denominator or '')
            if not points:
                gaps.append({'id': key, 'title': title, 'missing': ['数值/维度缺失，或分母无效；没有补零']})
                continue
            s = Series(f'{key}@{actual_unit}', title, domain, str(actual_unit), points, dataset.source,
                       'ratio' if denominator else 'sum',
                       M.total(group[value].map(number)) if denominator else None,
                       M.total(group[denominator].map(number)) if denominator else None, metric_name=metric_name)
            for kind, optional in kinds:
                if optional and not request.include_optional:
                    continue
                # Optional variants must add a specific, readable view, not just another shape.
                valid = len(points) >= 2
                if kind in ('donut', 'pie', 'pareto'):
                    valid = valid and all(v >= 0 for _, v in points) and s.total is not None and s.total > 0
                if kind in ('pie', 'donut'):
                    valid = valid and len(points) <= 6
                if kind == 'area':
                    valid = valid and s.aggregate == 'sum' and all(v >= 0 for _, v in points)
                if valid:
                    eligible.append(series_candidate(s, kind, optional))
                else:
                    gaps.append({'id': f'{s.key}:{kind}', 'title': title, 'missing': ['至少两个有效分组；结构图还需非负值和有效总额，饼图最多六类']})

    add('production.output', '产量趋势', '生产', 'output', 'date', 'quantity', [('line', False), ('area', True)],
        metric_name='产量')
    add('production.products', '产品产量', '生产', 'output', 'product', 'quantity', [('bar_horizontal', False)])
    if (dataset.source.startswith('production · ') and getattr(request, 'guided', False)
            and not getattr(request, 'analysis_subject', None)):
        eligible.extend(_production_product_views(frame, cols, dataset.source))
    if dataset.source.startswith('sales-sku · '):
        from .cross_dimension import sales_product_month
        extra, extra_gaps = sales_product_month(frame, request, dataset.source, can_price,
                                                dataset.quantity_lines)
        eligible.extend(extra)
        gaps.extend(extra_gaps)
    # Unit grouping precedes rates, so kg and boxes never share a denominator.
    for value_key, denominator_key, key, title in [
        ('good', 'output', 'production.quality', '生产良品率'),
        ('good', 'inspected', 'quality.pass', '检验合格率'),
        ('output', 'input', 'production.yield', '生产出成率'),
        ('defect', 'inspected', 'quality.defect', '检验不良率'),
    ]:
        readings, ratio_gaps = quantity_ratio_series(
            frame, cols, dataset.source, key, title, value_key, denominator_key)
        gaps.extend(ratio_gaps)
        for unit, series in readings:
            candidate = series_candidate(series, 'bar')
            candidate.setdefault('engine', {})['sourceQuantityUnit'] = unit
            eligible.append(candidate)
    # Rank defects by rate, not count: the biggest product always has the most defects.
    defect_base = cols['inspected'] or cols['output']
    defect_rate_added = False
    if cols['defect'] and cols['product'] and defect_base and cols['unit']:
        for u, group in frame.groupby(cols['unit'], dropna=False):
            if pd.isna(u) or not str(u).strip():
                continue
            points = grouped(group, cols['product'], cols['defect'], ratio_denominator=defect_base)
            if points and len(points) >= 2:
                s = Series(f'quality.counts@{u}', f'不良率排名（{u}口径）', '质量', '%', points, dataset.source,
                           'ratio', M.total(group[cols['defect']].map(number)), M.total(group[defect_base].map(number)),
                           metric_name='不良率')
                candidate = series_candidate(s, 'bar_horizontal')
                candidate.setdefault('engine', {})['sourceQuantityUnit'] = str(u).strip()
                eligible.append(candidate)
                defect_rate_added = True
    if not defect_rate_added:
        add('quality.counts', '不良数量排名', '质量', 'defect', 'product', 'quantity',
            [('bar_horizontal', False), ('pareto', False)], metric_name='不良数量')
    add('sales.trend', '销售金额趋势', '销售', 'sales', 'date', '元', [('line', False), ('area', True)],
        metric_name='销售金额')
    add('sales.products', '产品销售结构', '销售', 'sales', 'product', '元',
        [('bar_horizontal', False), ('donut', False), ('pie', True)], metric_name='销售金额')
    add('purchase.trend', '采购入库金额趋势', '采购', 'purchase', 'date', '元', [('line', False)],
        metric_name='采购入库金额')
    add('purchase.suppliers', '供应商入库金额', '采购', 'purchase', 'supplier', '元', [('bar_horizontal', False), ('pareto', False)])
    add('purchase.quantity', '采购入库数量', '采购', 'inflow', 'date', 'quantity', [('line', False)])
    add('stock.materials', '可用库存数量', '库存', 'stock', 'material', 'quantity', [('bar_horizontal', False)])

    components = [cols[k] for k in ('material_cost', 'labor_cost', 'equipment_cost', 'other_cost')]
    if can_price and all(components) and all(frame[c].map(number).notna().all() for c in components):
        values = [(ALIASES[k][0], M.total(frame[cols[k]].map(number))) for k in ('material_cost', 'labor_cost', 'equipment_cost', 'other_cost')]
        total = M.total(v for _, v in values)
        recorded = M.total(frame[cols['cost']].map(number)) if cols['cost'] and frame[cols['cost']].map(number).notna().all() else None
        if recorded is not None and abs(recorded - total) <= max(0.01, abs(total) * 1e-6) and all(v >= 0 for _, v in values) and total > 0:
            s = Series('cost.structure', '生产成本结构', '成本', '元', values, dataset.source,
                       metric_name='生产成本')
            eligible += [series_candidate(s, 'donut'), series_candidate(s, 'pareto')]
        else:
            gaps.append({'id': 'cost.structure', 'title': '生产成本结构', 'missing': ['非负分项与总成本对账一致']})
    else:
        gaps.append({'id': 'cost.structure', 'title': '生产成本结构', 'missing': ['材料/人工/设备/其他/总成本完整分项及金额权限']})

    # Unit cost is a quotient of totals for each SKU/unit, never an average of row costs.
    if all(cols[k] for k in ('cost', 'output', 'product', 'unit')) and can_price:
        for unit, group in frame.groupby(cols['unit'], dropna=False):
            if pd.isna(unit) or not str(unit).strip() or any(group[cols[k]].map(number).isna().any() for k in ('cost', 'output')):
                gaps.append({'id': 'cost.unit', 'title': '产品单位成本', 'missing': ['完整成本/产量和单位快照']})
                continue
            points = []
            for sku, rows in group.groupby(cols['product'], dropna=False):
                numerator, denominator = M.total(rows[cols['cost']].map(number)), M.total(rows[cols['output']].map(number))
                if pd.isna(sku) or denominator <= 0 or numerator < 0:
                    points = []
                    break
                points.append((str(sku), M.ratio(numerator, denominator, 1).value))
            if points:
                s = Series(f'cost.unit@{unit}', '产品单位成本', '成本', f'元/{unit}', points, dataset.source, 'unit_cost',
                           M.total(group[cols['cost']].map(number)), M.total(group[cols['output']].map(number)))
                eligible.append(series_candidate(s, 'bar_horizontal'))
    else:
        gaps.append({'id': 'cost.unit', 'title': '产品单位成本', 'missing': ['产品、完整产量、成本、单位及金额权限']})

    for key, title in [('age', '库存账龄'), ('expiry', '库存效期')]:
        col = cols[key]
        if col and cols['stock']:
            all_rows = frame.to_dict('records')
            positive_rows = [row for row in all_rows if positive_balance(row.get(cols['stock']))]
            bucket_column = '库存库龄桶' if key == 'age' else '库存效期桶'
            metadata = stock_count_contract(key, cols['stock'], col, bucket_column)
            prepared_rows, _ = prepare_stock_rows(all_rows, metadata)
            # A positive balance with a malformed age/expiry is a source
            # quality failure. It must invalidate the whole candidate rather
            # than silently disappearing from the batch count.
            if not positive_rows or len(prepared_rows) != len(positive_rows):
                gaps.append({'id': key, 'title': title, 'missing': ['正可用余额与完整日期，不用零补未知日期']})
                continue
            labels = ['不超过30天', '31–90天', '91–180天', '超过180天'] if key == 'age' else ['已到期', '7天内', '8–30天', '超过30天']
            counts = {label: 0 for label in labels}
            for row in prepared_rows:
                counts[row[bucket_column]] += 1
            points = [(label, counts[label]) for label in labels]
            s = Series(f'stock.{key}', title + '（有余额批次）', '库存', '批', points, dataset.source)
            candidate = series_candidate(s, 'bar')
            candidate.setdefault('engine', {})[CONTRACT_KEY] = metadata
            eligible.append(candidate)
        else:
            gaps.append({'id': f'stock.{key}', 'title': title, 'missing': ['可用库存余额及库龄/到期日期']})
    from .advanced import build as advanced
    extra, extra_gaps = advanced(frame, cols, request, can_price, dataset.source)
    eligible.extend(extra)
    gaps.extend(extra_gaps)
    from .optional import build as specialized
    extra, extra_gaps = specialized(frame, cols, request, can_price, dataset.source)
    eligible.extend(extra)
    gaps.extend(extra_gaps)
    from .business_metrics import build as business_metrics
    extra, extra_gaps = business_metrics(frame, cols, request, can_price, dataset.source)
    eligible.extend(extra)
    gaps.extend(extra_gaps)
    allowed = {
        'production': ('production.', 'cost.', 'quality.counts'), 'quality': ('quality.',),
        'sales': ('sales.',), 'purchase': ('purchase.',), 'inventory': ('stock.',), 'process': ('process.',),
    }.get(dataset.source.split(' · ')[0])
    if allowed:
        eligible = [c for c in eligible if c['id'].startswith(allowed)]
        gaps = [g for g in gaps if g['id'].startswith(allowed)]
    return eligible, gaps


def wip_plan_flow_candidates(dataset, request):
    """Build unit-isolated Sankey/table candidates from posted MC edges only."""
    if not getattr(request, 'include_optional', False):
        return [], []
    frame = dataset.frame.copy()
    required = {'来源节点', '去向节点', '流量', '单位', '过账日期', 'MC凭证'}
    if not required.issubset(frame.columns):
        return [], [{'id': 'plan-flow', 'title': '普通Web在制过账流',
                     'missing': ['来源/去向、过账数量、单位、过账日期和MC凭证不完整']}]
    frame['流量'] = frame['流量'].map(number)
    if frame['流量'].isna().any() or frame['流量'].le(0).any():
        return [], [{'id': 'plan-flow', 'title': '普通Web在制过账流',
                     'missing': ['所有已过账流量必须为正且可解析']}]
    charts, gaps = [], []
    for unit, rows in frame.groupby('单位', dropna=False):
        if pd.isna(unit) or not str(unit).strip():
            gaps.append({'id': 'plan-flow', 'title': '普通Web在制过账流', 'missing': ['每条流转必须有明确单位']})
            continue
        unit = str(unit).strip()
        grouped = rows.groupby(['来源节点', '去向节点'], dropna=False)['流量'].sum().reset_index()
        if grouped.empty:
            continue
        work = grouped.rename(columns={'来源节点': 'source', '去向节点': 'target', '流量': 'value'})
        option = get_strategy('sankey').build(work, 'source', ['value'], 'target')
        # WIP batch numbers are often long and share the same prefix. Keep the
        # canonical node names for links/tooltips, but use a bounded unique
        # alias for the label painted inside a narrow card.
        series = option.get('series', [{}])[0]
        nodes = series.get('data', []) if isinstance(series, dict) else []
        canonical_names = {str(node.get('name', '')) for node in nodes if isinstance(node, dict)}
        used_aliases = set(canonical_names)
        for node in nodes:
            if not isinstance(node, dict):
                continue
            name = str(node.get('name', ''))
            if len(name) <= 16:
                continue
            tail = re.split(r'[-_/]', name)[-1].strip() or name[-6:]
            base = f'#{tail[-6:]}'
            alias = base[:10]
            ordinal = 2
            while alias in used_aliases:
                suffix = f'-{ordinal}'
                alias = f'#{tail[-(9 - len(suffix)):]}{suffix}'
                ordinal += 1
            used_aliases.add(alias)
            node['label'] = {
                'formatter': alias, 'width': 66, 'overflow': 'truncate',
                'position': 'inside', 'align': 'center', 'verticalAlign': 'middle',
                'fontSize': 10, 'color': '#172b4d',
                'textBorderColor': '#fff', 'textBorderWidth': 2,
            }
        if isinstance(series, dict):
            series.update({
                'nodeWidth': 14,
                'nodeGap': 14,
                'left': 36,
                'right': 36,
                'top': 20,
                'bottom': 20,
                'layoutIterations': 32,
            })
            series.setdefault('label', {}).update({
                'fontSize': 10, 'color': '#172b4d',
                'width': 88,
                'overflow': 'truncate',
                'lineHeight': 12, 'position': 'inside', 'align': 'center',
                'verticalAlign': 'middle', 'textBorderColor': '#fff', 'textBorderWidth': 2,
            })
        has_short_aliases = any(isinstance(node, dict) and 'label' in node for node in nodes)
        option['animation'] = False
        option.setdefault('tooltip', {})['renderMode'] = 'richText'
        total = rows['流量'].sum()
        table_rows = rows[['过账日期', '来源节点', '去向节点', '流量', '单位', 'MC凭证']].values.tolist()
        candidate = {
            'id': f'plan-flow:sankey@{unit}',
            'title': f'工序在制品流转（{unit}）',
            'metric': '工序在制品流转', 'domain': '生产',
            'reason': '已过账领料，来源库存与领料凭证数量核对一致',
            'source': dataset.source, 'unit': unit,
            'priority': 'optional',
            'findings': {'good': [f'已过账跨工序流转量 {display(total)} {unit}'],
                         'attention': (['该累计口径仅代表已核对的跨工序流转，不是原料投入总量，也不是当前库存余额']
                                       + (['图内 # 为批次短号，完整批次号见提示或原始明细'] if has_short_aliases else [])),
                         'suggestions': []},
            'kpis': [
                {'label': '已过账跨工序流转量', 'value': display(total), 'unit': unit},
                {'label': '独立流转条数', 'value': len(rows), 'unit': '条'},
            ],
            'tableData': {'headers': ['过账日期', '来源批次', '目标批次', '数量', '单位', 'MC凭证'], 'rows': table_rows},
            'chart': {'chartType': 'sankey', 'echartsOption': option},
            'engine': {'pointDimension': None, 'pointDrilldown': False,
                       'detail': '原始MC凭证、来源/目标生产批次、过账日期与数量；日期为过账日期，不含价格；图中长批次号使用唯一#短号，完整批次号请查看节点/连线提示或原始明细'},
        }
        charts.append(_analysis_metadata(candidate))
    return charts, gaps


def _card_layout(option, chart_id=''):
    """Reserve room for axis units and a separate legend in mounted/exported cards."""
    pies = [s for s in option.get('series', []) if s.get('type') == 'pie']
    for series in pies:
        label = series.setdefault('label', {})
        if label.get('position', 'outside') not in ('inside', 'inner', 'center'):
            # Keep outside category/percentage text within narrow card edges.
            label.update({'alignTo': 'edge', 'edgeDistance': 8, 'bleedMargin': 4})
    if len(pies) == 1 and isinstance(option.get('legend'), dict):
        pies[0].setdefault('center', ['50%', '42%'])
        legend = option['legend']
        legend.pop('top', None)
        legend.pop('right', None)
        legend.update({'orient': 'horizontal', 'left': 'center', 'bottom': 0})
    if 'xAxis' not in option or 'yAxis' not in option:
        return
    grid = option.setdefault('grid', {})
    if not isinstance(grid, dict):
        return  # Multi-panel charts own their individual grid layouts.
    for series in option.get('series', []):
        if isinstance(series, dict) and isinstance(series.get('label'), dict) and series['label'].get('show'):
            layout = series.setdefault('labelLayout', {})
            if isinstance(layout, dict):
                layout.setdefault('hideOverlap', True)
        if (isinstance(series, dict) and series.get('name') == '达成率'
                and len(series.get('data', [])) > 4):
            # A phone's short plot cannot fit every percentage and both
            # reference-line labels. Keep all points/reference values and
            # their tooltip, reserving painted text for the axes instead.
            series.setdefault('label', {})['show'] = False
            mark_line = series.get('markLine', {})
            if isinstance(mark_line, dict):
                for reference in mark_line.get('data', []):
                    if isinstance(reference, dict):
                        reference.setdefault('label', {})['show'] = False

    def reserve(value, minimum):
        if isinstance(value, (int, float)):
            return max(value, minimum)
        # Cards are at least about 320px; retain larger intentional percentage margins.
        if isinstance(value, str) and value.endswith('%'):
            try:
                if float(value[:-1]) * 3.2 >= minimum:
                    return value
            except ValueError:
                pass
        return minimum

    minimum_right = 140 if 'channel_analysis' in str(chart_id) else 40
    for side, minimum in [('left', 12), ('right', minimum_right), ('top', 40), ('bottom', 64)]:
        grid[side] = reserve(grid.get(side), minimum)
    grid['containLabel'] = True
    legend = option.get('legend')
    if isinstance(legend, dict) and legend.get('orient', 'horizontal') == 'horizontal':
        legend.pop('top', None)
        legend['bottom'] = 0
    zooms = option.get('dataZoom', [])
    zooms = zooms if isinstance(zooms, list) else [zooms]
    for zoom in zooms:
        if (isinstance(zoom, dict) and zoom.get('type') == 'slider'
                and (zoom.get('orient') == 'horizontal' or (
                    not zoom.get('orient') and not (
                        'yAxisIndex' in zoom and 'xAxisIndex' not in zoom)))
                and zoom.get('show', True)):
            # Slider controls and the legend need separate footer rows.
            zoom.pop('top', None)
            zoom['bottom'] = reserve(zoom.get('bottom'), 32)
            zoom['height'] = 18
            grid['bottom'] = reserve(grid.get('bottom'), 88)
    axes = option['xAxis'] if isinstance(option['xAxis'], list) else [option['xAxis']]
    y_axes = option['yAxis'] if isinstance(option['yAxis'], list) else [option['yAxis']]
    category_axes = [(axis, 'x') for axis in axes] + [(axis, 'y') for axis in y_axes]
    def edge_pixels(value):
        if isinstance(value, (int, float)):
            return value
        if isinstance(value, str) and value.endswith('%'):
            try:
                return float(value[:-1]) * 3.2
            except ValueError:
                pass
        return 0
    x_label_budget = max(64, 320 - edge_pixels(grid.get('left')) - edge_pixels(grid.get('right')) - 64)
    for axis, orientation in category_axes:
        if not isinstance(axis, dict) or axis.get('type') != 'category':
            continue
        data = axis.get('data')
        if not isinstance(data, list):
            continue
        raw_values = [str(value) for value in data]
        if orientation == 'x' and raw_values and all(
                re.fullmatch(r'\d{4}[-/]\d{2}[-/]\d{2}', value) for value in raw_values):
            continue  # Keep complete date tokens, even for only 2–4 periods.
        longest = max((sum(12 if ord(char) > 127 else 7 for char in str(value))
                       for value in data), default=48)
        if orientation == 'x' and len(data) > 4:
            # Dense long categories (for example shipment batch UUIDs) need
            # bounded labels and ECharts' automatic interval selection. Keep
            # the complete axis data/tooltip values; only the painted labels
            # are abbreviated to fit the card.
            if longest <= 48 or max(map(len, raw_values), default=0) < 16:
                continue
            labels = axis.setdefault('axisLabel', {})
            labels.update({'interval': 'auto', 'hideOverlap': True,
                           'overflow': 'truncate', 'lineHeight': 16,
                           'width': min(96, max(48, int(x_label_budget / len(data))))})
            continue
        if len(data) > (8 if orientation == 'y' else 4):
            continue
        width = min(140, max(48, longest)) if orientation == 'y' else min(96, max(16, int(x_label_budget / max(1, len(data)))))
        labels = axis.setdefault('axisLabel', {})
        labels.update({'interval': 0, 'hideOverlap': False,
                       'overflow': 'breakAll' if orientation == 'x' or len(data) <= 2 else 'truncate',
                       'lineHeight': 16,
                       'width': width})
    # containLabel already reserves wrapped text on both axes; adding that
    # size to left/bottom as well would consume the plot on a physical phone.
    for axis in [*axes, *y_axes]:
        if isinstance(axis, dict) and axis.get('type') == 'value':
            axis.setdefault('axisLabel', {}).setdefault('hideOverlap', True)
            axis.setdefault('splitNumber', 3)
    for index, axis in enumerate(y_axes):
        if (isinstance(axis, dict) and axis.get('type') == 'value' and axis.get('name')
                and axis.get('nameLocation', 'end') != 'middle'
                and axis.get('nameRotate', 0) in (None, 0)):
            # End captions must extend into the card instead of across its edge.
            style = axis.setdefault('nameTextStyle', {})
            if isinstance(style, dict):
                position = axis.get('position', 'left' if index == 0 else 'right')
                style.setdefault('align', 'right' if position == 'right' else 'left')
    for axis in axes:
        if axis.get('type') == 'value' and axis.get('name'):
            # End-position names extend beyond the final tick and can be cropped.
            axis['nameLocation'] = 'middle'
            axis['nameGap'] = 28


def _build_dataset(dataset, request, can_price):
    from . import blacklake_cost, blacklake_production, blacklake_yield

    source_key = dataset.source.split(' · ', 1)[0]
    trusted_source = source_key in _TRUSTED_SOURCE_PREFIXES
    if dataset.frame.empty:
        lines = dataset.quantity_lines
        if source_key == 'sales-sku' and lines is not None and not lines.empty:
            # No reconciled amount row does not mean no order quantity.
            from .cross_dimension import sales_product_month
            charts, gaps = sales_product_month(dataset.frame, request, dataset.source, can_price, lines)
            return charts, [{'id': 'sales.sku.reconciliation', 'title': 'SKU销售金额（逐单对账）',
                             'missing': ['所选期间有销售订单行，但没有可对账金额']}] + gaps
        return [], [{'id': dataset.source, 'title': dataset.source, 'missing': ['所选期间没有来源记录']}]
    if source_key == 'purchase-order':
        # Money columns exist only when purchase_order_sources read them under
        # the PURCHASE price policy; the builder never derives amounts itself.
        from .purchase_order_sources import build as build_purchase_orders
        return build_purchase_orders(dataset, request)
    if dataset.source.startswith(('cashflow ·', 'receivables ·')):
        # Native sources have separate Java statement and AR_AP grants.
        from .financial_addons import build as financial_addons
        return financial_addons(dataset, request, can_price=True)
    if dataset.source.startswith(('production-inspection-fused ·', 'uploaded-production-inspection-fused ·')):
        charts, gaps = [], []
    elif dataset.source.startswith('historical-inventory ·'):
        charts, gaps = historical_inventory(dataset, can_price)
    elif dataset.source.startswith('commerce-joint ·'):
        from .commerce_joint import build as build_commerce_joint
        charts, gaps = build_commerce_joint(dataset.frame, request, can_price)
    elif dataset.source.startswith('wip-plan-flow ·'):
        charts, gaps = wip_plan_flow_candidates(dataset, request)
    elif dataset.source.startswith(blacklake_production.SOURCE_KEY + ' · '):
        charts, gaps = blacklake_production.build(dataset)
    elif source_key == blacklake_cost.SOURCE_KEY:
        charts, gaps = blacklake_cost.build(dataset) if can_price else ([], [])
    elif source_key == blacklake_cost.ISSUE_SOURCE_KEY:
        charts, gaps = blacklake_cost.build_issues(dataset) if can_price else ([], [])
    elif source_key == blacklake_yield.SOURCE_KEY:
        charts, gaps = blacklake_yield.build(dataset)
    elif (dataset.source.startswith('purchase-batch-lineage ·')
          and {"批次已用数量", "批次预留数量", "批次入库数量", "批次数量单位"}
          .issubset({str(column) for column in dataset.frame.columns})):
        from .trusted_business_metrics import build as trusted_business_metrics
        from .purchase_inventory import build as build_purchase_inventory
        charts, gaps = trusted_business_metrics(
            dataset.frame, columns(dataset.frame), request, can_price, dataset.source, dataset
        )
        optional, optional_gaps = build_purchase_inventory(dataset.frame, request, can_price, dataset.source)
        charts.extend(optional)
        gaps.extend(optional_gaps)
    elif trusted_source:
        from .trusted_business_metrics import build as trusted_business_metrics
        charts, gaps = trusted_business_metrics(
            dataset.frame, columns(dataset.frame), request, can_price, dataset.source, dataset
        )
    elif dataset.financial:
        charts, gaps = financial_candidates(dataset, request, can_price)
    else:
        charts, gaps = factory_candidates(dataset, request, can_price)
    business_source = trusted_source or source_key in {
        'production', 'sales', 'purchase', 'quality', 'process', 'inventory', 'historical-inventory',
        'production-inspection-fused', 'uploaded-production-inspection-fused', 'wip-plan-flow',
        blacklake_production.SOURCE_KEY, blacklake_cost.SOURCE_KEY, blacklake_cost.ISSUE_SOURCE_KEY,
        blacklake_yield.SOURCE_KEY,
    }
    if not business_source:
        from .financial_addons import build as financial_addons
        extra, extra_gaps = financial_addons(dataset, request, can_price)
        charts.extend(extra)
        gaps.extend(extra_gaps)
    return charts, gaps


def build(datasets, request, can_price):
    from . import blacklake_cost, blacklake_production

    candidates, unavailable = [], []
    for dataset in datasets:
        source_key = dataset.source.split(' · ', 1)[0]
        try:
            charts, gaps = _build_dataset(dataset, request, can_price)
        except Exception:
            logger.exception('Factory chart build failed for source %s', source_key)
            charts, gaps = [], [{
                'id': 'dataset-build', 'title': dataset.source,
                'missing': ['该数据源的图表生成失败，请重试或联系管理员'], 'error': True,
            }]
        if getattr(request, 'guided', False) and not getattr(request, 'analysis_subject', None):
            charts = [chart for chart in charts if not str(chart.get('id', '')).startswith(_GUIDED_SPECIALIZED_PREFIXES)]
        # Sources with the same metric stay distinct and auditable.
        prefix = re.sub(r'[^a-z0-9]+', '-', source_key.lower()).strip('-')
        for chart in charts:
            _analysis_metadata(chart)
            if chart['chart']['echartsOption'].get('_factoryUnavailable'):
                gaps.append({'id': chart['id'], 'title': chart['title'], 'missing': [chart['chart']['echartsOption']['_factoryUnavailable']]})
                continue
            # Each material/unit history is independently selectable and bounded.
            if chart_size(chart) > 100 or (source_key != 'historical-inventory' and len(charts) > 100):
                gaps.append({'id': chart['id'], 'title': chart['title'], 'missing': ['图表超过100个分组或候选，请缩小期间或先按明确粒度汇总；没有截断或补数']})
                continue
            # Uploaded names are untrusted text. Keep tooltip rendering on canvas;
            # the legacy HTML formatters interpolate names without escaping.
            def safe_tooltips(node):
                if isinstance(node, dict):
                    tooltip = node.get('tooltip')
                    if isinstance(tooltip, dict):
                        tooltip['renderMode'] = 'richText'
                        if str(tooltip.get('formatter', '')).startswith('__FMT__'):
                            tooltip.pop('formatter')
                    for value in node.values(): safe_tooltips(value)
                elif isinstance(node, list):
                    for value in node: safe_tooltips(value)
            safe_tooltips(chart['chart']['echartsOption'])
            chart['chart']['echartsOption'].setdefault('tooltip', {})['renderMode'] = 'richText'
            _card_layout(chart['chart']['echartsOption'], chart.get('id', ''))
            if '@' in chart['id']:
                head, suffix = chart['id'].split('@', 1)
                chart['id'] = head + '@' + hashlib.sha256(suffix.encode()).hexdigest()[:12]
            chart['id'] = f'{prefix}.{chart["id"]}' if prefix else chart['id']
            # Keep source provenance in the family key while retaining one
            # family across chart variants and units from that source.
            family = chart.get('analysis', {}).get('familyId')
            if family and prefix and not str(family).startswith(prefix + '.'):
                chart['analysis']['familyId'] = f'{prefix}.{family}'
            # The Blacklake builders supply fixed, server-owned metric descriptions.
            # Other sources must not send titles or source-row values to the planner.
            if source_key not in {blacklake_production.SOURCE_KEY, blacklake_cost.SOURCE_KEY,
                                  'blacklake-yield'} or not chart.get('aiMetric'):
                chart['aiMetric'] = chart['id'].split('@')[0]
                description = NATIVE_METRIC_DESCRIPTIONS.get(chart['aiMetric'])
                if description:
                    chart['aiMetric'] += '：' + description
            candidates.append(chart)
        for gap in gaps:
            gap['id'] = f'{prefix}.{gap["id"]}' if prefix else gap['id']
        unavailable.extend(gaps)
    # This is the sole fixed multi-source relationship.  It consumes the
    # already tenant-scoped production/quality frames; it never constructs SQL
    # or treats separate single-source charts as joined evidence.
    from .cross_table import build as build_cross_table
    cross_candidates, cross_gaps = build_cross_table(datasets, request, can_price)
    for chart in cross_candidates:
        chart['chart']['echartsOption'].setdefault('tooltip', {})['renderMode'] = 'richText'
        chart['aiMetric'] = chart['id'].split('@')[0]
    if len(cross_candidates) > 100:
        cross_gaps.append({'id': 'production.inspection_fused', 'title': '生产-检验-成本联合分析',
                           'missing': ['联合候选超过100个安全上限，请缩小产品和单位范围']})
    else:
        for chart in cross_candidates:
            if chart_size(chart) <= 100:
                candidates.append(chart)
            else:
                cross_gaps.append({'id': 'production.inspection_fused', 'title': '生产-检验-成本联合分析',
                                   'missing': ['联合图表日期点超过100个安全上限，请缩小期间后重试']})
    unavailable.extend(cross_gaps)
    candidates.sort(key=lambda c: (c['priority'] != 'required', c['domain'], c['id']))
    unique_gaps = {}
    for gap in unavailable:
        key = gap['id'] + ':' + hashlib.sha256(json.dumps(gap['missing'], ensure_ascii=False).encode()).hexdigest()[:8]
        unique_gaps[key] = {**gap, 'id': key}
    return _sanitize_for_json(candidates), _sanitize_for_json(list(unique_gaps.values()))


def historical_inventory(dataset, can_price=False):
    """Balances across months are observations, never summed as inventory."""
    frame = dataset.frame
    gaps, notices = [], []
    missing_periods = {}
    if 'period_status' in frame:
        unavailable = frame['period_status'].notna()
        for _, row in frame.loc[unavailable].iterrows():
            day = str(row['日期'])
            label = row['快照状态']
            gaps.append({'id': 'stock.history.' + row['period_status'] + '.' + day, 'title': day, 'missing': [label]})
            if row['period_status'] == 'CLOSED_NO_SNAPSHOT':
                missing_periods[day] = label
        frame = frame.loc[~unavailable]
        if frame.empty:
            return [], gaps
    if '快照状态' in frame:
        skipped = frame['快照状态'].str.startswith('未计入', na=False)
        if skipped.any():
            omitted = frame.loc[skipped]
            notice = f"{omitted['原料'].nunique()} 个物料未计入，详见快照状态"
            notices.append(notice)
            gaps.append({'id': 'stock.history.skips', 'title': notice, 'missing': [
                f"{r['日期']} {r['原料']} {r['快照状态']}" for _, r in omitted.iterrows()]})
            frame = frame.loc[~skipped]
            if frame.empty:
                return [], gaps
    required = ['日期', '原料', '单位', '库存数量']
    if any(c not in frame for c in required) or frame[required].isna().any().any():
        return [], [{'id': 'stock.history', 'title': '历史库存', 'missing': ['完整关账期间、原料、单位和余额快照']}]
    work = frame.copy()
    work['库存数量'] = work['库存数量'].map(number)
    if work['库存数量'].isna().any() or work.duplicated(['日期', '原料', '单位']).any():
        return [], [{'id': 'stock.history', 'title': '历史库存', 'missing': ['每原料每单位每期间唯一且有效的余额快照']}]
    charts = []
    for (material, unit), group in work.groupby(['原料', '单位']):
        group = group.sort_values('日期')
        points = [(str(r['日期']), float(r['库存数量'])) for _, r in group.iterrows()]
        name = next((str(v).strip() for v in group.get('原料名称', ())
                     if pd.notna(v) and str(v).strip()), '')
        label = name or str(material)
        series = Series('stock.history@'+str(material)+'@'+str(unit), label+'关账库存余额', '库存', str(unit), points, dataset.source, 'nonadditive')
        chart = series_candidate(series, 'line' if len(points) > 1 else 'bar')
        chart['kpis'] = [{'label': '最后关账余额', 'value': display(points[-1][1]), 'unit': str(unit)}]
        chart.setdefault('engine', {})['historyMaterial'] = str(material)
        chart['findings']['attention'].extend(notices)
        if '客供数量' in group:
            option = chart['chart']['echartsOption']
            # Period snapshots are discrete month ends, not a daily time series.
            option['xAxis']['data'] = [label for label, _ in points]
            for entry, (_, row) in zip(chart['tableData'], group.iterrows()):
                for field in ('客供数量', '自有数量', '快照状态'):
                    entry[field] = None if pd.isna(row[field]) else str(row[field])
                if can_price and pd.notna(row.get('期末库存金额')):
                    entry['期末自有库存金额'] = str(row['期末库存金额'])
            names = ['实物总量', '客供数量', '自有数量']
            option['legend'] = {'data': names, 'bottom': 0, 'type': 'scroll',
                                'formatter': label + ' · {name}'}
            option['series'] = [
                {'name': name, 'type': chart['chart']['chartType'], 'smooth': False,
                 'connectNulls': False, 'data': [None if pd.isna(v) else float(v) for v in group[col]]}
                for name, col in zip(names, ['库存数量', '客供数量', '自有数量'])]
            legacy = group.loc[group['客供数量'].isna(), '日期']
            if not legacy.empty:
                chart['findings']['attention'].append('旧口径，无法拆分：' + '、'.join(map(str, legacy)))
            chart['kpis'][0]['label'] = '期末实物总量'
            last = group.iloc[-1]
            if can_price and pd.notna(last.get('期末库存金额')):
                chart['kpis'].append({'label': '期末自有库存金额', 'unit': '元',
                                      'value': display(last['期末库存金额'])})
        if missing_periods:
            warnings = [f'{day} · {message}' for day, message in missing_periods.items()]
            chart['findings']['attention'].extend(warnings)
            chart['findings'].setdefault('limitations', []).extend(warnings)
            latest = max(missing_periods)
            if latest > points[-1][0]:
                # Never present an earlier observation as the closing balance.
                chart['kpis'] = [{'label': latest, 'value': missing_periods[latest]}]
        if not name:
            chart['findings'].setdefault('limitations', []).append('原料名称缺失，显示原料ID')
        limitation = '关账期间余额快照；不同月份余额不累加，不代表当前可用库存'
        chart['findings']['attention'].append(limitation)
        chart['findings'].setdefault('limitations', []).append(limitation)
        charts.append(chart)
    return charts, gaps


def chart_size(chart):
    table = chart.get('tableData') or []
    counts = [len(table.get('rows', [])) if isinstance(table, dict) else len(table)]
    option = chart['chart']['echartsOption']
    for series in option.get('series', []):
        counts.extend(len(series.get(k, [])) for k in ('data', 'links'))
    for key in ('xAxis', 'yAxis'):
        axes = option.get(key, [])
        if isinstance(axes, dict): axes = [axes]
        counts.extend(len(axis.get('data', [])) for axis in axes)
    return max(counts, default=0)
