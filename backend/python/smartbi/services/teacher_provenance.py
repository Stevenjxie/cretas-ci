"""Which provider produced a distillation sample's teacher output.

Anthropic's terms do not allow Claude outputs to be used as training data for our own
models, so a row whose teacher is an Anthropic model never leaves the training export
(Steve 2026-11-29). Claude may still answer users in the product; only the corpus
export is gated.

Three states (measurement rule E): ``anthropic`` -> excluded; ``other`` -> a named
non-Anthropic model (or no model at all); ``unknown`` -> the row only recorded a
router slot (``router:INSIGHTS``, ``review``, ``chart``) or nothing, so the provider
cannot be proven. Unknown rows are counted and reported by the exporter instead of
being treated as fine silently.
"""
from __future__ import annotations

import json
from typing import Any, Dict, Mapping

ANTHROPIC = "anthropic"
OTHER = "other"
UNKNOWN = "unknown"

_ANTHROPIC_MARKERS = ("claude", "anthropic")

# Named non-Anthropic model families (lower-case prefixes) plus "no model" outputs.
_OTHER_PREFIXES = (
    "qwen", "glm", "zhipu", "chatglm", "deepseek", "gpt", "o1", "o3", "o4",
    "kimi", "moonshot", "doubao", "ernie", "hunyuan", "llama", "gemma", "mistral",
)
_NO_MODEL = frozenset({"deterministic-template"})

# Metadata keys a capture site may use to record the provider.
_PROVIDER_KEYS = ("provider", "teacher_provider", "llm_provider", "account")


def _metadata(row: Mapping[str, Any]) -> Dict[str, Any]:
    meta = row.get("metadata")
    if isinstance(meta, str):
        try:
            meta = json.loads(meta)
        except (ValueError, TypeError):
            meta = None
    return meta if isinstance(meta, dict) else {}


def teacher_provenance(row: Mapping[str, Any]) -> str:
    model = str(row.get("teacher_model") or "").strip().lower()
    meta = _metadata(row)
    provider = " ".join(str(meta.get(k) or "") for k in _PROVIDER_KEYS).lower()
    if any(m in model for m in _ANTHROPIC_MARKERS) or any(m in provider for m in _ANTHROPIC_MARKERS):
        return ANTHROPIC
    # capture sites now record the router's "account/model" (e.g. "aliyun_a/qwen3-max")
    model_name = model.split("/", 1)[1] if "/" in model else model
    if model in _NO_MODEL or model_name.startswith(_OTHER_PREFIXES):
        return OTHER
    return UNKNOWN


def is_anthropic_teacher(row: Mapping[str, Any]) -> bool:
    return teacher_provenance(row) == ANTHROPIC
