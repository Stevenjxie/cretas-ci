import pytest

from .display_text import source_display
from .metrics import Series

DEV_WORDS = ('分子', '分母', '仅比较有记录的两期', '不据此推测原因', '累计口径')


def all_text(findings):
    return ' '.join(text for items in findings.values() for text in items)


@pytest.mark.parametrize('labels, count_unit', [
    (('2026-01-01', '2026-01-03'), '天'),
    (('原料', '出料'), '个点'),
])
def test_all_zero_findings_only_report_metric_and_point_count(labels, count_unit):
    series = Series('quality.defect', '不良率趋势', '质量', '%',
                    [(labels[0], 0), (labels[1], 0.0)], 'fixture', metric_name='不良率')
    assert series.findings() == {
        'good': [], 'attention': [f'不良率全部为 0（共 2 {count_unit}）'], 'suggestions': [],
    }


def test_totals_are_not_unearned_success_and_domain_actions_are_specific():
    for key,domain,title,unit in [('cost.unit','成本','单位成本','元/kg'),
            ('quality.defect','质量','不良率','%'),('stock.expiry','库存','临期批次','批')]:
        findings=Series(key,title,domain,unit,[('甲',90),('乙',100)],'fixture').findings()
        assert findings['good']==[]
        assert any('190' in f for f in findings['attention'])
        expected={'成本':'成本归集','质量':'检验数量','库存':'到期日'}[domain]
        assert expected in findings['suggestions'][0]
        assert not any(word in all_text(findings) for word in DEV_WORDS)


def test_time_comparison_of_first_and_last_day_is_not_emitted():
    improved=Series('quality.pass','检验合格率','质量','%',
                    [('2026-01-01',90),('2026-01-03',95)],'fixture','ratio',185,200).findings()
    assert improved['good']==[]
    assert not any('较2026-01-01' in text or '两期' in text for text in all_text(improved).split('；'))
    worsening=Series('quality.defect','不良率','质量','%',
                    [('2026-01-01',1),('2026-01-03',10)],'fixture','ratio',11,200).findings()
    assert worsening['good']==[]
    assert '上升' not in all_text(worsening)


def test_ratio_findings_say_overall_without_numerator_denominator():
    findings=Series('production.quality','良品率','质量','%',
                    [('2026-10-30',97.1),('2026-10-31',99.55),('2026-11-01',95.2)],'fixture','ratio',317246.84,325655.73).findings()
    assert findings['attention'][0].startswith('整体良品率 ')
    assert '317,246.84' not in all_text(findings)
    assert not any(word in all_text(findings) for word in DEV_WORDS)


@pytest.mark.parametrize('key,title,unit', [('production.quality','良品率','%'), ('quality.pass','检验合格率','%'),
                                            ('production.yield','出成率','%')])
def test_higher_is_better_suggestion_points_at_lowest_point_not_best_day(key, title, unit):
    points=[('2026-10-30',97.1),('2026-10-31',99.55),('2026-11-01',95.2)]
    suggestion=Series(key,title,'质量',unit,points,'fixture','ratio',1,2).findings()['suggestions'][0]
    assert '先回查最低的2026-11-01（95.2%）' in suggestion
    assert '2026-10-31' not in suggestion


@pytest.mark.parametrize('key,title,domain', [('cost.unit','单位成本','成本'), ('quality.defect','不良率','质量'),
                                              ('process.loss','工序损耗','生产')])
def test_lower_is_better_suggestion_points_at_highest_point(key, title, domain):
    points=[('2026-10-30',3),('2026-10-31',9),('2026-11-01',2)]
    suggestion=Series(key,title,domain,'元',points,'fixture','unit_cost',1,2).findings()['suggestions'][0]
    assert '先回查最高的2026-10-31（9元）' in suggestion


@pytest.mark.parametrize('key,title,domain', [('production.output','产量','生产'), ('sales.trend','销量','销售'),
                                              ('purchase.quantity','采购量','采购'), ('stock.expiry','库存量','库存')])
def test_neutral_metrics_do_not_ask_for_recheck(key, title, domain):
    findings=Series(key,title,domain,'kg',[('2026-10-30',3),('2026-10-31',9)],'fixture').findings()
    assert '回查' not in all_text(findings)
    assert findings['suggestions'] and not findings['suggestions'][0].endswith('；')


def test_cost_decline_has_no_first_last_comparison():
    findings=Series('cost.unit','单位成本','成本','元/kg',
                    [('2026-01',3),('2026-02',2)],'fixture','unit_cost',500,200).findings()
    assert findings['good']==[]
    assert '2.5元/kg' in findings['attention'][0]


def test_candidate_carries_display_source_and_keeps_internal_key():
    from .engine import series_candidate
    raw = 'production · 已完成生产批次 · 保留批次单位快照 · 此期间最后同步：2026-11-26 08:21:37.849396'
    candidate = series_candidate(Series('production.output', '产量', '生产', 'kg', [('2026-01-01', 10)], raw), 'bar')
    assert candidate['source'] == raw
    assert candidate['sourceDisplay'] == '已完成生产批次 · 最后同步 2026-11-26 08:21'


def test_source_display_hides_key_snapshot_words_and_microseconds():
    shown=source_display('production · 已完成生产批次 · 保留批次单位快照 · 此期间最后同步：2026-11-26 08:21:37.849396')
    assert shown == '已完成生产批次 · 最后同步 2026-11-26 08:21'
    shown=source_display('process · 已报告工序材料/人工成本 · 无数量单位快照 · 此期间最后同步：未提供')
    assert shown == '已报告工序材料/人工成本 · 最后同步 未提供'
    for text in (source_display('sales · 订单已保存总额（含订单折扣）'), shown):
        assert not any(key in text for key in ('production', 'sales', 'process', '单位快照', '.8'))
