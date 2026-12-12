"""Daily synthetic probes may only narrow their own existing registry."""
from common import llm_router as router


def decision_pairs(registry):
    active = set(router._build_chain(router.SLOT.DECISION))
    return [pair for pair in registry
            if pair[0].startswith("aliyun_") and pair in active
            and router._slot_refuse_reason(router.SLOT.DECISION, *pair) is None]
