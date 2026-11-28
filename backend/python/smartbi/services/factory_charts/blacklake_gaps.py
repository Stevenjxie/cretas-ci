"""Production reporting coverage, independent of the requested metric."""
from datetime import datetime, timedelta, timezone
from collections import defaultdict

from smartbi import config


def classify(start, end, counts, collected_at, now, latest_day):
    """Classify each calendar day using the previous 14 reporting days as baseline."""
    counts = {day: count or 0 for day, count in counts.items()}
    missing = collected_at is None
    stale = not missing and (now.astimezone(timezone.utc) - collected_at.astimezone(timezone.utc) > timedelta(hours=36)
                             or latest_day is None or (now.date() - latest_day).days > 2)
    result = defaultdict(list)
    # 今天之后的日子还没到，不算缺口；快照采集当天及之后的日子是「快照还没覆盖」，不是「没有报工」。
    last_day = min(end, now.date())
    covered_until = None if missing else collected_at.astimezone(now.tzinfo).date() - timedelta(days=1)
    day = start
    while day <= last_day:
        if missing:
            state = 'missing'
        elif stale:
            state = 'stale'
        elif day > covered_until:
            state = 'pending'
        elif not counts.get(day, 0):
            state = 'empty'
        else:
            previous = sorted((d for d, n in counts.items() if d < day and n > 0), reverse=True)[:14]
            state = 'low' if len(previous) == 14 and counts[day] * 14 * 5 < sum(counts[d] for d in previous) else 'ok'
        result[state].append(day)
        day += timedelta(days=1)
    return dict(result)


async def read(factory_id, start, end):
    """Read one consistent current snapshot and reporting-day counts."""
    pool = await config.get_pg_pool()
    if pool is None:
        raise RuntimeError('SmartBI database unavailable')
    async with pool.acquire() as conn, conn.transaction(readonly=True, isolation='repeatable_read'):
        await conn.execute("SELECT set_config('app.factory_id', $1, true)", factory_id)
        snapshot = await conn.fetchrow("""SELECT snapshot_collected_at FROM external_production_snapshot_state
            WHERE factory_id = $1 AND source_system = 'blacklake'""", factory_id)
        rows = await conn.fetch("""SELECT report_date, SUM(report_count) AS n FROM fact_external_production_daily
            WHERE factory_id = $1 AND source_system = 'blacklake'
            GROUP BY report_date ORDER BY report_date""", factory_id)
    return snapshot['snapshot_collected_at'] if snapshot else None, {r['report_date']: r['n'] for r in rows}


def notice(start, end, collected, counts, now, tr):
    states = classify(start, end, counts, collected, now,
                      max((day for day, count in counts.items() if count and count > 0), default=None))
    names = {
        'missing': tr('快照未采到', 'snapshot unavailable', 'snapshot non disponibile'),
        'stale': tr('快照过期', 'snapshot stale', 'snapshot non aggiornato'),
        'pending': tr('快照还没采到', 'not yet in the snapshot', 'non ancora nello snapshot'),
        'empty': tr('没有报工', 'no reports', 'nessuna registrazione'),
        'low': tr('报工偏少', 'few reports', 'poche registrazioni'),
    }
    parts = [f"{', '.join(d.strftime('%m-%d') for d in states[key])} {names[key]}"
             for key in ('missing', 'stale', 'pending', 'empty', 'low') if states.get(key)]
    if not parts:
        return ''
    return tr(' 数据缺口：', ' Data gaps: ', ' Dati mancanti: ') + '; '.join(parts) + tr(
        '。源头缺少数据时不能视为产量为 0。', '. Missing source data is not zero production.',
        '. I dati mancanti non indicano produzione zero.')


async def coverage_notice(factory_id, start, end, tr):
    try:
        collected, counts = await read(factory_id, start, end)
        now = datetime.now(timezone(timedelta(hours=8)))
        counts = {day: count for day, count in counts.items() if day <= now.date()}
        return notice(start, end, collected, counts, now, tr)
    except Exception:
        return tr(' 数据缺口：无法核实黑湖报工覆盖情况。',
                  ' Data gaps: Blacklake reporting coverage could not be verified.',
                  ' Dati mancanti: impossibile verificare la copertura delle registrazioni Blacklake.')
