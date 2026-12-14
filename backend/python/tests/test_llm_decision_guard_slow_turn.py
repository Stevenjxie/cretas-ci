"""LUNA-TIMEOUTS-1214 (第 6 项): 一轮慢的对话不该单独把 Luna 的熔断打开。

47 生产 12-14 19:25 之后一个 worker 的计数: decision_choice 超时 3 次、cb_open 8 次; decision_predicate 超时 3 次、
cb_open 2 次。一轮对话同时发「选意图」和「判先问」两个请求, Luna 慢的时候两个一起超时, 记成 2 次失败 = 熔断阈值,
于是这一轮自己就把熔断打开, 接下来 5 秒里的问题全跳过 Luna 去走退路。

这里用真的 DecisionsGuard, 和 llm_router._post_decisions 调它的方式一样: admit → finish(healthy, timeout)。
"""
import pytest

from common import llm_decision_guard as g

ENDPOINT = ("https://api.test/v1/decisions", "http://egress.test:8080")


@pytest.fixture
def clock(monkeypatch):
    class Clock:
        now = 1000.0

        def monotonic(self):
            return self.now

        def tick(self, seconds=0.01):
            self.now += seconds
    clock = Clock()
    monkeypatch.setattr(g, "time", clock)
    return clock


def admit(guard, slot="decision_choice"):
    admission, reason = guard.admit(ENDPOINT, slot)
    return admission, reason


def is_open(guard):
    admission, reason = admit(guard)
    if admission is not None:
        guard.finish(admission, healthy=None)       # 只是探一下, 不算结果
    return reason == "cb_open"


def test_one_slow_turn_timing_out_twice_at_once_does_not_open_the_circuit(clock):
    guard = g.DecisionsGuard()
    choice, _ = admit(guard, "decision_choice")
    predicate, _ = admit(guard, "decision_predicate")
    clock.tick(3.0)
    guard.finish(choice, healthy=False, timeout=True)
    guard.finish(predicate, healthy=False, timeout=True)
    assert not is_open(guard)


def test_a_second_slow_turn_after_the_first_does_open_it(clock):
    """连着两轮都超时才是真的慢: 第二轮是在第一轮的失败已经知道之后才发的, 照常计数, 熔断打开。"""
    guard = g.DecisionsGuard()
    for _ in range(2):
        choice, _ = admit(guard, "decision_choice")
        predicate, _ = admit(guard, "decision_predicate")
        clock.tick(3.0)
        guard.finish(choice, healthy=False, timeout=True)
        guard.finish(predicate, healthy=False, timeout=True)
        clock.tick(0.1)
    assert is_open(guard)


def test_two_hard_failures_at_once_still_open_it(clock):
    """断开 / 429 / 5xx 不是「慢」: 同一轮两个一起失败仍然各算一次, 熔断照旧一轮就开。"""
    guard = g.DecisionsGuard()
    choice, _ = admit(guard, "decision_choice")
    predicate, _ = admit(guard, "decision_predicate")
    clock.tick(0.2)
    guard.finish(choice, healthy=False)
    guard.finish(predicate, healthy=False)
    assert is_open(guard)


def test_a_timeout_next_to_a_hard_failure_still_counts_the_hard_one(clock):
    guard = g.DecisionsGuard()
    choice, _ = admit(guard, "decision_choice")
    predicate, _ = admit(guard, "decision_predicate")
    clock.tick(3.0)
    guard.finish(choice, healthy=False, timeout=True)
    guard.finish(predicate, healthy=False)              # 同一轮另一个是硬失败
    assert is_open(guard)


def test_a_success_between_two_slow_turns_starts_the_count_again(clock):
    guard = g.DecisionsGuard()
    slow, _ = admit(guard)
    clock.tick(3.0)
    guard.finish(slow, healthy=False, timeout=True)
    clock.tick(0.1)
    fine, _ = admit(guard)
    clock.tick(0.3)
    guard.finish(fine, healthy=True)
    clock.tick(0.1)
    slow, _ = admit(guard)
    clock.tick(3.0)
    guard.finish(slow, healthy=False, timeout=True)
    assert not is_open(guard)


def test_the_probe_after_cooldown_timing_out_reopens_at_once(clock):
    guard = g.DecisionsGuard()
    for _ in range(2):
        slow, _ = admit(guard)
        clock.tick(3.0)
        guard.finish(slow, healthy=False, timeout=True)
        clock.tick(0.1)
    assert is_open(guard)
    clock.tick(g.DECISIONS_COOLDOWN_SECONDS + 0.1)
    probe, reason = admit(guard)
    assert probe is not None, reason
    clock.tick(3.0)
    guard.finish(probe, healthy=False, timeout=True)
    assert is_open(guard)


def test_router_tells_the_guard_which_failures_were_timeouts():
    """接线: _post_decisions 把「这次是超时」传给 guard (源码里只有这一处 finish)。"""
    import inspect

    from common import llm_router
    source = inspect.getsource(llm_router._post_decisions)
    assert source.count("_decisions_guard.finish(") == 1
    assert '_decisions_guard.finish(admission, healthy=healthy, timeout=outcome == "timeout")' in source
