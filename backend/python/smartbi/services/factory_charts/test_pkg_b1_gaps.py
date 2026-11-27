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


def test_latest_reporting_day_can_make_fresh_snapshot_stale():
    text = blacklake_gaps.notice(date(2026, 11, 21), date(2026, 11, 22), NOW,
                                 {date(2026, 11, 24): 100}, NOW, TR)
    assert '快照过期' in text and '没有报工' not in text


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
