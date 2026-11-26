"""Deterministic warning rules for factory chart cards (no LLM involved).

Thresholds live here only. There is no per-factory config store for them yet;
when one exists, ``thresholds()`` is the single place to read it from.
"""
import re
from typing import Optional

from .metrics import HIGHER_IS_BETTER, LOWER_IS_BETTER, display

# Plan achievement below this percentage raises a warning.
PLAN_ACHIEVEMENT_WARN_BELOW = 95.0
# A ratio period/item that is worse than the overall ratio by more than this
# many percentage points raises a warning.
RATIO_DEVIATION_WARN_POINTS = 3.0


def thresholds() -> dict:
    return {'planAchievementBelow': PLAN_ACHIEVEMENT_WARN_BELOW,
            'ratioDeviationPoints': RATIO_DEVIATION_WARN_POINTS}


def _short_label(label: str) -> str:
    match = re.fullmatch(r'\d{4}-(\d{2}-\d{2})', str(label))
    return match.group(1) if match else str(label)


def plan_alert(rate, target, achieved, unit) -> Optional[dict]:
    if rate is None or target is None or achieved is None or rate >= PLAN_ACHIEVEMENT_WARN_BELOW:
        return None
    gap = target - achieved
    return {'level': 'warning', 'kind': 'plan_shortfall',
            'message': f'计划达成 {display(rate)}%，比计划少 {display(gap)} {unit}'}


def ratio_alert(series) -> Optional[dict]:
    """Flag the worst period/item when it sits well off the overall ratio."""
    if series.aggregate != 'ratio' or not series.points or series.unit != '%':
        return None
    overall = series.total
    if overall is None:
        return None
    key = series.key
    name = re.sub(r'[（(].*?[）)]', '', series.title).strip()
    if key.startswith(HIGHER_IS_BETTER):
        label, value = min(series.points, key=lambda p: p[1])
        diff, word = overall - value, '低'
    elif key.startswith(LOWER_IS_BETTER) or key.startswith('quality.counts'):
        label, value = max(series.points, key=lambda p: p[1])
        diff, word = value - overall, '高'
    else:
        return None
    if diff <= RATIO_DEVIATION_WARN_POINTS:
        return None
    return {'level': 'warning', 'kind': 'ratio_deviation',
            'message': f'{_short_label(label)} {name} {display(round(value, 1))}%，比整体（{display(round(overall, 1))}%）{word} {display(round(diff, 1))} 个百分点'}
