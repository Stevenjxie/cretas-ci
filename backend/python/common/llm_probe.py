"""Daily synthetic probes may only narrow their own existing registry."""
import json
import re
import subprocess

from common import llm_router as router


def audit_pairs(*, billing=False):
    """Synthetic cron only. Exclude workspace, paid and slot-specific grants."""
    pairs = []
    b_account = router.ALIYUN_B_DECISION_PAIR[0]
    for account, model in router._ALIYUN_FREE_QUOTA:
        if account not in {"aliyun_a_vl", b_account, "aliyun_c_vl"}:
            continue
        if router.is_paid_denied(model):
            continue
        # B GLM quota is reserved. Only the daily registry audit checks it.
        if billing and (account, model) == (b_account, "glm-5.4"):
            continue
        token = router._CHOICE_PAIR.set((account, model))
        try:
            reason = router._slot_refuse_reason(router.SLOT.DECISION, account, model)
        finally:
            router._CHOICE_PAIR.reset(token)
        if reason is None:
            pairs.append((account, model))
    return pairs


def reserve(job, cap, account, model):
    result = subprocess.run(["/bin/bash", "-c", 'cron_probe_reserve "$@"',
                             "probe", job, str(cap), f"{account}/{model}"])
    if result.returncode:
        print(f"NOT-MEASURED rc=2 reservation failed {account}/{model}", flush=True)
        raise SystemExit(2)


def log_response(account, model, response):
    try:
        data = json.loads(response.text)
        code = (data.get("error") or {}).get("code") or data.get("code") or "-"
    except (ValueError, AttributeError):
        code = "-"
    code = re.sub(r"[^A-Za-z0-9_.:-]", "_", str(code))[:96]
    print(f"{account}/{model} HTTP={response.status_code} error_code={code}", flush=True)


def decision_pairs(registry):
    active = set(router._build_chain(router.SLOT.DECISION))
    return [pair for pair in registry
            if pair[0].startswith("aliyun_") and pair in active
            and router._slot_refuse_reason(router.SLOT.DECISION, *pair) is None]
