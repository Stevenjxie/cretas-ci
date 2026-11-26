"""Shared model defaults for direct vision clients and model configuration scripts."""

import os

DEFAULT_VISION_MODEL = "qwen4-max"


def vision_model() -> str:
    return os.getenv("LLM_VL_MODEL", DEFAULT_VISION_MODEL)
