"""Language instructions and validation for user-visible AI prose."""
from __future__ import annotations

import json
import re
from pathlib import Path

from common.locale import ACCEPT_LANGUAGE, DEFAULT_LANGUAGE, LOCALES, resolve_locale


DEFAULT_AI_LOCALE = DEFAULT_LANGUAGE
PROFILES = {
    code: json.loads(Path(__file__).with_name(f"ai_output_{code}.json").read_text(encoding="utf-8"))
    for code in LOCALES
}
_GLOSSARY = json.loads(Path(__file__).with_name("ai_output_glossary.json").read_text(encoding="utf-8"))
_HAN = re.compile(r"[\u3400-\u9fff\U00020000-\U000323af]")
_MARKDOWN = re.compile(r"\*\*|\x60|(?m:^\s*(?:#{1,6}|\*)\s)")
_WORDS = re.compile(r"[^\W\d_]+", re.UNICODE)
_LANGUAGE_WORDS = {code: set(profile["pythonWords"]) for code, profile in PROFILES.items()}
_MAX_FOREIGN_HAN_SHARE = 0.05


def request_ai_locale(request) -> str:
    """Read the supported language selected by the caller or its Java gateway."""
    return resolve_locale(getattr(request, "headers", {}).get(ACCEPT_LANGUAGE))


def output_prompt(prompt: str | None, locale: str) -> str:
    fallback = LOCALES[locale]["fallback"] or DEFAULT_LANGUAGE
    glossary = "\n".join(f"{term} = {row.get(locale) or row.get(fallback) or row[DEFAULT_LANGUAGE]}"
                         for term, row in _GLOSSARY.items())
    decimal = "Use a decimal comma, with no thousands separators." if PROFILES[locale]["decimalSeparator"] == "," else (
        "Use a decimal point, with no thousands separators."
    )
    foreign_prose = (
        "Translate all source-language metric labels and ordinary words. "
        "In foreign-language prose, keep Chinese characters only in exact business names and codes. "
        if locale != DEFAULT_AI_LOCALE else ""
    )
    return (
        f"{prompt or ''}\n\nWrite all user-visible prose in {LOCALES[locale]['modelName']} ({locale}), "
        "even if the question and source data use another language. This overrides conflicting prose language "
        "and formatting instructions while preserving the requested output structure. Lead with the answer. "
        "Use short, complete sentences, name what each figure measures, explain why an action helps, "
        "and omit Markdown formatting. "
        "Preserve field keys, verified figures, units, ISO dates, and exact business names and codes. "
        f"{foreign_prose}{decimal}\nWhen using the following terms, use the approved wording:\n{glossary}"
    )


def valid_output(text: str, locale: str, *, names=()) -> bool:
    if not isinstance(text, str) or not text.strip():
        return False
    # Business labels remain verbatim for attribution, even in foreign-language prose.
    prose = text
    for name in sorted(set(names) - {""}, key=len, reverse=True):
        prose = prose.replace(name, "")
    if _MARKDOWN.search(prose):
        return False
    if locale == DEFAULT_AI_LOCALE:
        return bool(_HAN.search(prose))
    letters = sum(char.isalpha() for char in prose)
    if not letters or len(_HAN.findall(prose)) / letters > _MAX_FOREIGN_HAN_SHARE:
        return False
    words = set(_WORDS.findall(prose.casefold()))
    matches = len(words & _LANGUAGE_WORDS[locale])
    if not matches or any(len(words & markers) >= matches for code, markers in _LANGUAGE_WORDS.items() if code != locale):
        return False
    return all(
        not re.search(rf"(?<!\w){re.escape(alias)}(?!\w)", prose, re.IGNORECASE)
        for row in _GLOSSARY.values()
        for alias in row.get("disallowed", {}).get(locale, [])
    )
