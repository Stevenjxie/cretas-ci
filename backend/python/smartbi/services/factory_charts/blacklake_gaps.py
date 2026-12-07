"""Production reporting coverage, independent of the requested metric."""
from datetime import datetime, timedelta, timezone
from collections import defaultdict
from decimal import Decimal

from smartbi import config
from smartbi.services import external_production

from . import metrics


def classify(start, end, counts, collected_at, now, latest_day):
    """Classify each calendar day using the previous 14 reporting days as baseline."""
    counts = {day: count or 0 for day, count in counts.items()}
    missing = collected_at is None
    # 只有快照本身过期（采集超过 36 小时）才算 stale，与首页概览一致；
    # 工厂最近几天没报工不能把已完整的历史区间标成过期。
    stale = not missing and now.astimezone(timezone.utc) - collected_at.astimezone(timezone.utc) > timedelta(hours=36)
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


def comparison_covered(period, snapshot, overview, now):
    """Prove an empty period from the same fresh, non-repeated report snapshot."""
    if not snapshot or not overview or not snapshot.collected_at:
        return False
    collected = snapshot.collected_at
    earliest, latest = overview.get('snapshotReportStart'), overview.get('snapshotReportEnd')
    return bool(earliest and latest and overview.get('snapshotCollectedAt') == collected
                and overview.get('repeatedSnapshot') is False
                and overview.get('stale') is False
                and earliest <= period[0] <= period[1] <= latest
                and period[1] < collected.astimezone(now.tzinfo).date() <= now.date())


def compare_output(periods, snapshot, overview, rows, tr):
    now = datetime.now(timezone(timedelta(hours=8)))
    totals, statuses, lines = [], [], []
    for start, end in periods:
        data = defaultdict(Decimal)
        reports = [row for row in rows if start <= row['report_date'] <= end
                   and row['process_name'] == external_production.FINISHED_PROCESS]
        for row in reports:
            if row['unit']:
                data[row['unit']] += row['good_qty']
        covered = comparison_covered((start, end), snapshot, overview, now)
        missing_unit = any(not row['unit'] for row in reports)
        label = tr(f'{start} 至 {end}', f'{start} to {end}', f'Dal {start} al {end}')
        detail = ', '.join(f'{metrics.display(value)} {unit}' for unit, value in sorted(data.items()))
        if covered and not reports:
            status = 'zero'
            detail = tr('该时段无报工记录，按 0 计', 'No reports in this period, counted as 0',
                        'Nessuna registrazione nel periodo, conteggiata come 0')
        elif not covered or missing_unit:
            status = 'gap'
            warning = tr('该时段数据有缺口，缺口不计为 0', 'This period has data gaps, which are not counted as 0',
                         'Il periodo presenta dati mancanti, non conteggiati come 0')
            detail = f'{detail} · {warning}' if detail else warning
        else:
            status = 'complete'
        totals.append(data)
        statuses.append(status)
        lines.append(f'{label}：{detail}。')
    first, second = totals
    comparable = first.keys() & second.keys()
    if statuses[0] == 'zero':
        comparable = second.keys()
    if statuses[1] == 'zero':
        comparable = first.keys()
    changes = ', '.join(f'{unit} {metrics.display(second.get(unit, 0) - first.get(unit, 0))}' for unit in sorted(comparable))
    if changes:
        basis = (tr('已记录产量差额', 'Difference in recorded quantities', 'Differenza tra le quantità registrate')
                 if 'gap' in statuses else tr('同单位对比', 'Change by unit', 'Variazione per unità'))
        lines.append(tr(f'{basis}（后段减前段）：{changes}。', f'{basis} (second minus first): {changes}.',
                        f'{basis} (secondo periodo meno il primo): {changes}.'))
    elif statuses == ['zero', 'zero']:
        lines.append(tr('两段产量均为 0。', 'Both periods show zero production.', 'Entrambi i periodi mostrano produzione zero.'))
    else:
        lines.append(tr('已列出可用产量，两段没有可直接计算差额的同单位数据。',
                        'Available quantities are shown; there are no comparable units for a difference.',
                        'Sono riportate le quantità disponibili; mancano unità confrontabili per il calcolo della differenza.'))
    if 'zero' in statuses:
        collected = overview['snapshotCollectedAt'].astimezone(now.tzinfo).isoformat(timespec='minutes')
        lines.append(tr(f'依据：报工快照 {collected} 覆盖该时段，且未标记为重复采集。',
                        f'Report snapshot {collected} covers the period and is not marked as repeated.',
                        f'Lo snapshot {collected} copre il periodo e non risulta ripetuto.'))
    return '\n'.join(lines), bool(first or second or 'zero' in statuses)
