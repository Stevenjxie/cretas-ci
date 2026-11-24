"""Calendar boundaries and relative-period tokens shared by factory ask paths."""
import re
from datetime import date, timedelta

LAST_WEEK = {"上周", "上一周", "上星期", "上个星期", "上礼拜"}
THIS_WEEK = {"本周", "这周", "本星期", "这个星期", "本礼拜"}

FOREIGN_PERIOD_WORDS = {
    "today": "今天", "oggi": "今天", "yesterday": "昨天", "ieri": "昨天",
    "last week": "上周", "settimana scorsa": "上周", "this week": "本周", "questa settimana": "本周",
    "this month": "本月", "questo mese": "本月", "last month": "上月", "mese scorso": "上月",
    "current month": "本月", "mese corrente": "本月", "mese attuale": "本月",
}
FOREIGN_PERIOD = re.compile(r"\b(?:" + "|".join(FOREIGN_PERIOD_WORDS) + r")\b", re.I)
FOREIGN_RECENT = re.compile(r"\b(?:(?:last|past)\s+(\d{1,3})\s+days?|ultim[io]\s+(\d{1,3})\s+giorn[io])\b", re.I)


def rolling_day_bounds(count: int, today: date) -> tuple[date, date]:
    """Inclusive Shanghai calendar days ending today."""
    if not 1 <= count <= 366:
        raise ValueError("rolling window must contain 1 to 366 days")
    return today - timedelta(days=count - 1), today


def week_bounds(token: str, today: date) -> tuple[date, date]:
    """Shanghai natural week, Monday to Sunday; the current week ends today."""
    monday = today - timedelta(days=today.weekday())
    if token in LAST_WEEK:
        return monday - timedelta(days=7), monday - timedelta(days=1)
    if token in THIS_WEEK:
        return monday, today
    raise ValueError(f"not a week token: {token}")
