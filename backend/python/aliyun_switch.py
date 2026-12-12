"""Single runtime opt-in for the service and standalone Python jobs."""
import os
import sys


def aliyun_enabled() -> bool:
    return os.environ.get("LLM_ALIYUN_ENABLED") == "1"


def require_aliyun_script() -> None:
    if not aliyun_enabled():
        print("Aliyun is switched off (LLM_ALIYUN_ENABLED != 1)", file=sys.stderr)
        raise SystemExit(2)
