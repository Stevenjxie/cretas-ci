from datetime import date, datetime, timedelta, timezone
from functools import partial

from . import blacklake_ask, blacklake_gaps

NOW = datetime(2026, 11, 27, 8, tzinfo=timezone(timedelta(hours=8)))
TR = partial(blacklake_ask.localized_text, 'zh-CN')


def test_coverage_warns_on_missing_and_low_days_and_has_negative_control():
    counts = {date(2026, 10, 20) + timedelta(days=i): 100 for i in range(38)}
    counts.pop(date(2026, 11, 21))
    counts.pop(date(2026, 11, 22))
    counts[date(2026, 11, 20)] = 19
    text = blacklake_gaps.notice(date(2026, 11, 16), date(2026, 11, 22), NOW, counts, NOW, TR)
    assert '11-21, 11-22 没有报工' in text and '11-20 报工偏少' in text
    assert blacklake_gaps.notice(date(2026, 11, 10), date(2026, 11, 12), NOW, counts, NOW, TR) == ''


def test_missing_and_stale_snapshots_never_claim_no_reports():
    counts = {date(2026, 11, 26): 100}
    for collected in (None, NOW - timedelta(hours=37)):
        text = blacklake_gaps.notice(date(2026, 11, 21), date(2026, 11, 22), collected, counts, NOW, TR)
        assert ('未采到' in text if collected is None else '快照过期' in text)
        assert '没有报工' not in text


def test_quiet_recent_days_with_fresh_snapshot_do_not_make_history_stale():
    """11-29 线上：快照 11-28 08:00 采集（不到 36h），工厂 11-27/11-28 没报工，上周区间不能报「快照过期」。"""
    now = datetime(2026, 11, 29, 12, tzinfo=timezone(timedelta(hours=8)))
    collected = datetime(2026, 11, 28, 8, tzinfo=timezone(timedelta(hours=8)))
    counts = {date(2026, 11, 10) + timedelta(days=i): 100 for i in range(17)}  # 11-10..11-26
    states = blacklake_gaps.classify(date(2026, 11, 16), date(2026, 11, 22), counts, collected, now, date(2026, 11, 26))
    assert 'stale' not in states and states == {'ok': [date(2026, 11, 16) + timedelta(days=i) for i in range(7)]}
    text = blacklake_gaps.notice(date(2026, 11, 16), date(2026, 11, 22), collected, counts, now, TR)
    assert '快照过期' not in text and text == ''
    # 区间覆盖到没报工的 11-27：快照覆盖期内，如实说「没有报工」，不说过期。
    text = blacklake_gaps.notice(date(2026, 11, 16), date(2026, 11, 29), collected, counts, now, TR)
    assert '快照过期' not in text and '11-27 没有报工' in text


def test_old_snapshot_is_stale_even_when_reports_are_recent():
    now = datetime(2026, 11, 29, 12, tzinfo=timezone(timedelta(hours=8)))
    collected = now - timedelta(hours=37)
    counts = {date(2026, 11, 26): 100}
    states = blacklake_gaps.classify(date(2026, 11, 21), date(2026, 11, 22), counts, collected, now, date(2026, 11, 26))
    assert states == {'stale': [date(2026, 11, 21), date(2026, 11, 22)]}


def test_future_days_are_not_gaps_and_days_after_the_snapshot_are_not_called_no_reports():
    """11 月问到 11-30 时，11-28 之后还没到、11-27 是快照采集当天：都不能说成「没有报工」。"""
    counts = {date(2026, 10, 20) + timedelta(days=i): 100 for i in range(38)}
    text = blacklake_gaps.notice(date(2026, 11, 1), date(2026, 11, 30), NOW, counts, NOW, TR)
    assert '没有报工' not in text
    assert '11-27 快照还没采到' in text
    for future in ('11-28', '11-29', '11-30'):
        assert future not in text
    # 阳性对照：快照覆盖期内真的空了的日子照样报「没有报工」。
    counts.pop(date(2026, 11, 21))
    assert '11-21 没有报工' in blacklake_gaps.notice(date(2026, 11, 1), date(2026, 11, 30), NOW, counts, NOW, TR)
