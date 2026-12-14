"""SHORTLIST-LUNA-1215: 粗选 (决策层候选的 LLM 粗选) 的健康检查, 不发任何模型调用。

12-10 ~ 12-15 线上 ``decision shortlist failed`` 124 次, 没有任何告警: 粗选槽里的模型全部额度用完时,
非中文的句子候选全错, 一路安静地答错。这里只读决策日志行尾的 ``shortlist=ok|failed|skipped``:

  rc 0  正常 (日志是新的、窗口里没有决策流量也算: 仪器在、且为空, 不喊)
  rc 1  粗选不可用: 窗口内失败 >= ``AI_SHORTLIST_HEALTH_MIN_FAILED`` 次且占粗选次数一半以上
  rc 2  没量到: 日志读不到 / 日志文件在窗口内没被写过 (日志挪走了) / 有决策日志行但时间戳一行都认不出 (格式变了) /
        窗口里有决策日志却一行都没有 shortlist= 字段 / 告警文件写不了。
        这几种都会让「窗口里 0 行」看起来像空闲, 所以单独判 (measurement-and-wiring 硬约束 4)。

告警文件 ``ai-shortlist-alerts.log`` (文件名含 alert ⇒ scripts/cron/alert-digest.sh 自动发现), 状态变了写一行,
非 0 状态持续时每 ``AI_SHORTLIST_HEALTH_REPEAT_MIN`` 分钟再写一行。

用法 (cron, 与 llm_egress_health --check-state 同一种挂法):
    python -m ai.shortlist_health --check
"""
from __future__ import annotations

import json
import os
import re
import sys
import time
from typing import Any, Dict, List, Optional, Tuple

ALERT_FILE = "ai-shortlist-alerts.log"
STATE_FILE = "ai-shortlist-health.json"
ALERT_FILE_PREFIX = "AI SHORTLIST"
DEFAULT_LOG = "/www/wwwroot/cretas/python-prod.log"
TAIL_BYTES = 8 * 1024 * 1024
KINDS = {0: "RECOVERED", 1: "DOWN", 2: "NOT MEASURED"}
_FIELD = re.compile(r" shortlist=(ok|failed|skipped)\b")


def _env_int(name: str, default: int) -> int:
    try:
        return int((os.getenv(name) or "").strip() or default)
    except ValueError:
        return default


def state_dir() -> str:
    from common.llm_egress_health import state_dir as egress_state_dir
    return (os.getenv("AI_SHORTLIST_HEALTH_DIR") or "").strip() or egress_state_dir()


def read_window(log_path: str, now: float, window_s: int) -> Dict[str, int]:
    """窗口内决策日志行按 shortlist= 字段计数; 读不到文件向上抛 OSError。"""
    counts = {"lines": 0, "ok": 0, "failed": 0, "skipped": 0, "no_field": 0, "unparsed": 0,
              "log_age_s": int(max(0, now - os.path.getmtime(log_path)))}
    with open(log_path, "rb") as f:
        f.seek(0, os.SEEK_END)
        size = f.tell()
        f.seek(max(0, size - TAIL_BYTES))
        text = f.read().decode("utf-8", errors="replace")
    for line in text.splitlines():
        if "intent_decision_result " not in line:
            continue
        try:
            stamp = time.mktime(time.strptime(line[:19], "%Y-%m-%d %H:%M:%S"))
        except ValueError:
            counts["unparsed"] += 1
            continue
        if not (now - window_s <= stamp <= now + 60):
            continue
        counts["lines"] += 1
        found = _FIELD.search(line)
        counts[found.group(1) if found else "no_field"] += 1
    return counts


def judge(counts: Dict[str, int], min_failed: int, window_s: int) -> Tuple[int, str]:
    if counts["log_age_s"] > window_s:
        return 2, "log_stale"
    if not counts["lines"] and counts["unparsed"]:
        return 2, "timestamp_unparsed"
    if counts["lines"] and counts["no_field"] == counts["lines"]:
        return 2, "field_missing"
    attempts = counts["ok"] + counts["failed"]
    if counts["failed"] >= min_failed and counts["failed"] * 2 >= attempts:
        return 1, "shortlist_failing"
    return 0, "ok" if attempts else "idle"


def _alert(dir_: str, kind: str, detail: Dict[str, Any]) -> None:
    line = (f"{ALERT_FILE_PREFIX} {kind} {time.strftime('%Y-%m-%d %H:%M:%S')} "
            f"{json.dumps(detail, ensure_ascii=False, sort_keys=True)}\n")
    # 写不了就让它抛: check() 把这一轮记成没量到 (rc=2), ⛔ 不吞
    with open(os.path.join(dir_, ALERT_FILE), "a", encoding="utf-8", newline="") as f:
        f.write(line)


def check(log_path: Optional[str] = None, dir_: Optional[str] = None, now: Optional[float] = None) -> int:
    log_path = log_path or (os.getenv("AI_SHORTLIST_HEALTH_LOG") or "").strip() or DEFAULT_LOG
    d = dir_ or state_dir()
    now = time.time() if now is None else now
    window_s = _env_int("AI_SHORTLIST_HEALTH_WINDOW_MIN", 30) * 60
    repeat_s = _env_int("AI_SHORTLIST_HEALTH_REPEAT_MIN", 60) * 60
    try:
        counts = read_window(log_path, now, window_s)
        rc, reason = judge(counts, _env_int("AI_SHORTLIST_HEALTH_MIN_FAILED", 3), window_s)
    except OSError as ex:
        counts, rc, reason = {}, 2, f"log_unreadable:{type(ex).__name__}"
    state_path = os.path.join(d, STATE_FILE)
    try:
        with open(state_path, encoding="utf-8") as f:
            state = json.load(f)
        if not isinstance(state, dict):
            state = {}
    except (OSError, ValueError):
        state = {}
    last_rc, last_alert = state.get("rc", 0), float(state.get("alerted_at") or 0)
    detail = {"reason": reason, "window_min": window_s // 60, **counts}
    print(json.dumps({"rc": rc, **detail}, ensure_ascii=False, sort_keys=True))
    try:
        if rc != last_rc or (rc != 0 and now - last_alert >= repeat_s):
            _alert(d, KINDS[rc], detail)
            last_alert = now
        with open(state_path, "w", encoding="utf-8", newline="") as f:
            json.dump({"rc": rc, "alerted_at": last_alert, "checked_at": now}, f)
    except OSError as ex:
        print(f"{ALERT_FILE_PREFIX} INSTRUMENT DEAD cannot write alert/state: {type(ex).__name__}", file=sys.stderr)
        return 2
    return rc


def _main(argv: Optional[List[str]] = None) -> int:
    import argparse

    p = argparse.ArgumentParser(description="AI shortlist health (reads the decision log; no model calls)")
    p.add_argument("--check", action="store_true", help="read the log window, alert on change, exit 0/1/2")
    p.add_argument("--log", default=None)
    p.add_argument("--dir", default=None)
    args = p.parse_args(argv)
    if not args.check:
        p.print_help()
        return 2
    return check(args.log, args.dir)


if __name__ == "__main__":
    sys.exit(_main())
