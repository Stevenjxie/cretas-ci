"""Language instructions and validation for user-visible AI prose."""
from __future__ import annotations

import json
import re
from pathlib import Path

from common.locale import ACCEPT_LANGUAGE, DEFAULT_LANGUAGE, resolve_locale


DEFAULT_AI_LOCALE = DEFAULT_LANGUAGE
_LANGUAGES = {"zh-CN": "Simplified Chinese", "en-US": "English", "it-IT": "Italian"}
_GLOSSARY = json.loads(Path(__file__).with_name("ai_output_glossary.json").read_text(encoding="utf-8"))
_HAN = re.compile(r"[\u3400-\u9fff\U00020000-\U000323af]")
_MARKDOWN = re.compile(r"\*\*|\x60|(?m:^\s*(?:#{1,6}|\*)\s)")
_WORDS = re.compile(r"[^\W\d_]+", re.UNICODE)
_LANGUAGE_WORDS = {
    "en-US": set(("a an and at batch by check cost for from in input is of on output packaging "
                  "production quantity revenue the this to was were with yield").split()),
    "it-IT": set(("a al alla che con confezionamento costo da dal dei del della di e è fatturato "
                  "gli i il la le lo lotto nel per produzione quantità resa si sono stati state totale tra un una").split()),
}
_MAX_FOREIGN_HAN_SHARE = 0.05


def request_ai_locale(request) -> str:
    """Read the supported language selected by the caller or its Java gateway."""
    return resolve_locale(getattr(request, "headers", {}).get(ACCEPT_LANGUAGE))


def output_prompt(prompt: str | None, locale: str) -> str:
    glossary = "\n".join(f"{term} = {row[locale]}" for term, row in _GLOSSARY.items())
    decimal = "Use a decimal comma, with no thousands separators." if locale == "it-IT" else (
        "Use a decimal point, with no thousands separators."
    )
    foreign_prose = (
        "Translate all source-language metric labels and ordinary words. "
        "In foreign-language prose, keep Chinese characters only in exact business names and codes. "
        if locale != DEFAULT_AI_LOCALE else ""
    )
    return (
        f"{prompt or ''}\n\nWrite all user-visible prose in {_LANGUAGES[locale]} ({locale}), "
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
    other = "en-US" if locale == "it-IT" else "it-IT"
    if len(words & _LANGUAGE_WORDS[locale]) <= len(words & _LANGUAGE_WORDS[other]):
        return False
    return all(
        not re.search(rf"(?<!\w){re.escape(alias)}(?!\w)", prose, re.IGNORECASE)
        for row in _GLOSSARY.values()
        for alias in row.get("disallowed", {}).get(locale, [])
    )
