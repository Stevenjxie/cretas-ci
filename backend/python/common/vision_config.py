"""Shared model defaults for direct vision clients and model configuration scripts."""

import os

DEFAULT_VISION_MODEL = "kimi-k3.1-pro"


def vision_model() -> str:
    return os.getenv("LLM_VL_MODEL", DEFAULT_VISION_MODEL)
