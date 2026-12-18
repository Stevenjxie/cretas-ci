"""B484-FACTORY: default overview, deterministic warnings, rate-based defect ranking."""
import pandas as pd
import pytest

from smartbi.api.financial_dashboard import FactoryRecommendationRequest

from .engine import Dataset, factory_candidates
from .selection_groups import default_selection


def candidates(frame):
    charts, _ = factory_candidates(Dataset(frame, 'fixture'), FactoryRecommendationRequest(use_ai=False), True)
    return charts


def days(planned, outputs, good=None, defect=None):
    rows = []
    for i, output in enumerate(outputs):
        rows.append({'日期': f'2026-10-{i + 1:02d}', '单位': 'kg', '产量': output, '计划产量': planned,
                     '良品数': output if good is None else good[i], '不良数': 0 if defect is None else defect[i]})
    return pd.DataFrame(rows)


def plan_chart(frame):
    return next(c for c in candidates(frame) if c['id'].startswith('production.plan@') and c['id'].endswith(':budget_comparison'))


def test_plan_attainment_below_threshold_warns_with_gap():
    chart = plan_chart(days(100, [80, 85, 85]))  # 250 / 300 = 83.33%
    assert chart['alert']['level'] == 'warning'
    assert '83.33%' in chart['alert']['message'] and '50 kg' in chart['alert']['message']


@pytest.mark.parametrize('output', [80, 95, 110])
def test_plan_warning_follows_unit_across_chart_types(output):
    frame = pd.concat([days(100, [output] * 3), days(100, [100] * 3).assign(单位='盒')])
    plans = {c['id']: c for c in candidates(frame) if c['id'].startswith('production.plan')}
    for unit in ('kg', '盒'):
        for kind in ('budget_comparison', 'combination', 'bullet', 'gauge'):
            key = 'production.plan-rate' if kind == 'gauge' else 'production.plan'
            chart = plans[f'{key}@{unit}:{kind}']
            if unit == 'kg' and output == 80:
                assert chart['alert']['kind'] == 'plan_shortfall'
                assert '80%' in chart['alert']['message'] and '60 kg' in chart['alert']['message']
            else:
                assert 'alert' not in chart


def test_plan_attainment_met_has_no_warning():
    assert 'alert' not in plan_chart(days(100, [100, 100, 100]))


def test_lowest_ratio_day_is_named_in_warning():
    frame = days(100, [100] * 7, good=[99, 99, 99, 99, 99, 99, 90])
    quality = next(c for c in candidates(frame) if c['id'].startswith('production.quality@'))
    assert '10-07' in quality['alert']['message'] and '低' in quality['alert']['message']
    flat = days(100, [100] * 7, good=[99] * 7)
    assert 'alert' not in next(c for c in candidates(flat) if c['id'].startswith('production.quality@'))


def test_defect_ranking_is_by_rate_not_count():
    rows = [{'日期': '2026-10-01', '产品': 'A大批量', '单位': 'kg', '产量': 5000, '不良数': 100},
            {'日期': '2026-10-01', '产品': 'B小批量', '单位': 'kg', '产量': 100, '不良数': 20}]
    chart = next(c for c in candidates(pd.DataFrame(rows)) if c['id'].startswith('quality.counts@'))
    assert chart['unit'] == '%'
    axis = chart['chart']['echartsOption']['yAxis']
    assert axis['data'][0] == 'B小批量'


def test_line_charts_are_not_smoothed():
    chart = next(c for c in candidates(days(100, [100, 90, 95])) if c['id'].startswith('production.output@') and c['id'].endswith(':line'))
    assert all(s['smooth'] is False for s in chart['chart']['echartsOption']['series'])


def test_plan_axis_unit_matches_values():
    option = plan_chart(days(20000, [20000, 18000, 19000]))['chart']['echartsOption']
    assert option['yAxis'][0]['name'] == '数量（kg）' and '万' not in option['yAxis'][0]['name']


def test_default_overview_covers_trend_plan_quality_and_mix():
    rows = []
    for d in range(1, 4):
        for p in ('甲', '乙'):
            rows.append({'日期': f'2026-10-0{d}', '产品': p, '单位': 'kg', '产量': 100, '计划产量': 100,
                         '良品数': 95, '不良数': 5})
    items = candidates(pd.DataFrame(rows))
    ids = default_selection(items)[:4]
    families = [i.split('@')[0].split(':')[0] for i in ids]
    assert families == ['production.output', 'production.plan', 'production.quality', 'production.products']


def test_dense_heatmap_never_default():
    rows = [{'日期': f'2026-10-{d:02d}', '产品': f'P{p}', '单位': 'kg', '产量': 10 + p, '计划产量': 100,
             '良品数': 9, '不良数': 1} for d in range(1, 4) for p in range(12)]
    items = candidates(pd.DataFrame(rows))
    assert any('heatmap' in c['id'] for c in items)
    assert not any('heatmap' in i for i in default_selection(items, limit=20))
