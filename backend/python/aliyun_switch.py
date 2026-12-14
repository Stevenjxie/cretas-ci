"""Single runtime opt-in for the service and standalone Python jobs."""
import os
import sys


def aliyun_enabled() -> bool:
    return os.environ.get("LLM_ALIYUN_ENABLED") == "1"


def decision_cloud_enabled() -> bool:
    """Independent of base generation. Only decision calls use the main routing policy."""
    return os.environ.get("LLM_ALIYUN_DECISION_ENABLED") != "0"


def glm_choice_enabled() -> bool:
    return os.environ.get("AI_DECISION_GLM_ENABLED") == "1"


def require_aliyun_script() -> None:
    if not aliyun_enabled():
        print("Aliyun is switched off (LLM_ALIYUN_ENABLED != 1)", file=sys.stderr)
        raise SystemExit(2)
