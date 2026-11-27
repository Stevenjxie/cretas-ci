"""Locale contract shared with the Java API."""

import json
import re
from pathlib import Path
from typing import Optional

ACCEPT_LANGUAGE = "Accept-Language"
CONTENT_LANGUAGE = "Content-Language"
_MANIFEST = json.loads(Path(__file__).with_name("locales.json").read_text(encoding="utf-8"))
DEFAULT_LANGUAGE = _MANIFEST["defaultLocale"]
LOCALES = {entry["code"]: entry for entry in _MANIFEST["locales"]}
_SUPPORTED = {code.lower(): code for code in LOCALES}
_RANGE = re.compile(
    r"([a-z]{2,8}(?:-[a-z0-9]{1,8})*)(?:[ \t]*;[ \t]*q=(0(?:\.[0-9]{0,3})?|1(?:\.0{0,3})?))?"
)


def resolve_locale(
    accept_language: Optional[str] = None,
    preferred_language: Optional[str] = None,
    factory_language: Optional[str] = None,
) -> str:
    """Select the highest-weight supported tag or the configured default."""
    selected = None
    best_weight = 0.0
    for candidate in (accept_language or "").lower().split(","):
        match = _RANGE.fullmatch(candidate.strip(" \t"))
        if match is None:
            continue
        language = _SUPPORTED.get(match[1])
        weight = float(match[2]) if match[2] is not None else 1.0
        if language is not None and weight > best_weight:
            selected, best_weight = language, weight

    return (
        selected
        or _SUPPORTED.get((preferred_language or "").lower())
        or _SUPPORTED.get((factory_language or "").lower())
        or DEFAULT_LANGUAGE
    )
