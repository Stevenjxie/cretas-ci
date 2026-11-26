"""Choose a compact default set while keeping every qualified view selectable."""
import re


def metric_group(candidate, guided=True):
    analysis = candidate.get('analysis') or {}
    if guided and analysis.get('familyId'):
        return str(analysis['familyId'])
    key = candidate['id'].split(':')[0]
    for name in ('budget_achievement', 'variance_analysis', 'bullet_chart'):
        if name in key:
            return key.split(name)[0] + 'budget-main'
    return key


# "Overall picture" slots, in display order: volume trend, plan attainment,
# a quality rate, and product mix. Each slot lists acceptable families.
OVERVIEW_SLOTS = (
    ('production.output',),
    ('production.plan',),
    ('production.quality', 'quality.pass', 'production.yield'),
    ('production.products',),
)
# A heatmap with more categories than this is unreadable, so it is never a default.
HEATMAP_DEFAULT_MAX_CATEGORIES = 8


def _family(candidate):
    return str((candidate.get('analysis') or {}).get('familyId') or candidate['id'].split(':')[0].split('@')[0])


def _dense_heatmap(candidate):
    chart = candidate.get('chart') or {}
    if 'heatmap' not in str(chart.get('chartType', '')):
        return False
    option = chart.get('echartsOption') or {}
    counts = []
    for key in ('xAxis', 'yAxis'):
        axis = option.get(key)
        axis = axis[0] if isinstance(axis, list) and axis else axis
        data = axis.get('data') if isinstance(axis, dict) else None
        if isinstance(data, list) and not all(re.fullmatch(r'\d{4}-\d{2}-\d{2}', str(v)) for v in data):
            counts.append(len(data))
    return bool(counts) and max(counts) > HEATMAP_DEFAULT_MAX_CATEGORIES


def default_selection(candidates, limit=6, guided=False):
    seen, selected = set(), []
    for families in OVERVIEW_SLOTS:
        for family in families:
            match = next((c for c in candidates
                          if c['id'] not in selected and not _dense_heatmap(c)
                          and (_family(c) == family or _family(c).endswith('.' + family))), None)
            if match:
                selected.append(match['id'])
                seen.add(metric_group(match, guided=guided))
                break
    for candidate in candidates:
        if len(selected) >= limit:
            break
        group = metric_group(candidate, guided=guided)
        if group in seen or candidate['id'] in selected or _dense_heatmap(candidate):
            continue
        seen.add(group)
        selected.append(candidate['id'])
    return selected[:limit]
