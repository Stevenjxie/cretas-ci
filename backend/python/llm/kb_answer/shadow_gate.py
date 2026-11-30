"""影子任务让路 (AI-LLM-TOOLS-P01-1130 L4 review-fix B1)。

默认 shadow 时, 通用问答答完后会再跑一遍新路径; 它和 F006 老板问答共用同一把进程内锁 (`f006_mini_provider._inflight`)
与主机租约 (`f006_mini_lease`)。影子必须给真实请求让路:
  * 影子抢锁/抢租约不等待, 抢不到就跳过 (ShadowSkipped, 日志 skipped_busy);
  * 影子持有期间在租约目录里放一个 active 标记; 真实请求遇到忙时 `preempt_shadow()` 写 preempt 标记,
    影子每 0.1s 看一次, 发现就取消自己的 HTTP 请求、放掉锁和租约 (ShadowPreempted, 日志 preempted)。
标记走文件, 所以多 worker 进程之间同样生效 (租约本来就是跨进程的)。
"""
from __future__ import annotations

import asyncio
import os
import tempfile
import time
from pathlib import Path

STALE_S = 70  # 影子最长约 55s; 超过说明上一个影子进程崩了, 标记作废


class ShadowSkipped(Exception):
    """影子没抢到锁/租约, 没有跑。"""


class ShadowPreempted(Exception):
    """影子跑到一半被真实请求取消。"""


def _dir() -> Path:
    return Path(tempfile.gettempdir()) / "cretas-f006-mini-pilot"


def _active() -> Path:
    return _dir() / "shadow.active"


def _preempt() -> Path:
    return _dir() / "shadow.preempt"


def mark_active() -> int:
    """影子拿到锁和租约后调用; 返回基准时间 (ns), 之后的 preempt 标记才算数。"""
    _dir().mkdir(mode=0o700, exist_ok=True)
    path = _active()
    path.write_text(str(os.getpid()), encoding="utf-8")
    return path.stat().st_mtime_ns


def clear_active() -> None:
    try:
        _active().unlink()
    except FileNotFoundError:
        pass


def preempt_requested(since_ns: int) -> bool:
    try:
        return _preempt().stat().st_mtime_ns >= since_ns
    except FileNotFoundError:
        return False


def shadow_active() -> bool:
    try:
        return time.time() - _active().stat().st_mtime < STALE_S
    except FileNotFoundError:
        return False


async def preempt_shadow(wait_s: float = 3.0) -> bool:
    """真实请求遇到忙时调用: 若有影子在跑, 请它让路并等它放锁。返回 True = 有影子且已让出。"""
    if not shadow_active():
        return False
    _dir().mkdir(mode=0o700, exist_ok=True)
    _preempt().write_text(str(time.time_ns()), encoding="utf-8")
    deadline = time.monotonic() + wait_s
    while shadow_active() and time.monotonic() < deadline:
        await asyncio.sleep(0.05)
    return not shadow_active()
