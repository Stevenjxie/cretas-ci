"""Natural-week tokens and boundaries shared by the Blacklake and native ask paths."""
from datetime import date, timedelta

LAST_WEEK = {"上周", "上一周", "上星期", "上个星期", "上礼拜"}
THIS_WEEK = {"本周", "这周", "本星期", "这个星期", "本礼拜"}


def week_bounds(token: str, today: date) -> tuple[date, date]:
    """Shanghai natural week, Monday to Sunday; the current week ends today."""
    monday = today - timedelta(days=today.weekday())
    if token in LAST_WEEK:
        return monday - timedelta(days=7), monday - timedelta(days=1)
    if token in THIS_WEEK:
        return monday, today
    raise ValueError(f"not a week token: {token}")
