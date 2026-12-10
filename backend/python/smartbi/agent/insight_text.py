"""Format dashboard narratives against the facts for the requested window."""

import re


_MARKDOWN_PREFIX = re.compile(r"(?m)^[ \t]*(?:#{1,6}[ \t]+|[-*+•][ \t]+|\d+[.)][ \t]+)")
_MARKDOWN_EMPHASIS = re.compile(r"(?<!\w)([*_])([^*_\n]+)\1(?!\w)")
_SENTENCE_END = re.compile(r"(?<=[。！？!?])|(?<=\.)(?=\s|$)|(?=\n)")
_WINDOW_CLAIM = re.compile(r"(?:这|這)(?:个|個)?[ \t]*([\d零〇一二两兩三四五六七八九十百]+)[ \t]*天")
_RESTAURANT_TERMS = re.compile(
    r"门店|門店|营业日|營業日|堂食|外卖|外賣|菜品|餐桌|翻台|"
    r"\b(?:stores?|restaurants?|trading days?|negozi[oa]?|ristorant[ei]|giorni di apertura)\b",
    re.IGNORECASE,
)


def strip_markdown(text: str) -> str:
    text = _MARKDOWN_PREFIX.sub("", text)
    text = text.replace("**", "").replace("__", "")
    return _MARKDOWN_EMPHASIS.sub(r"\2", text).strip()


def validate_coverage(text: str, window_days: int, data_days: int) -> str:
    """Qualify ambiguous window references or drop sentences with unverified counts."""
    sentences = []
    for sentence in _SENTENCE_END.split(text):
        claims = list(_WINDOW_CLAIM.finditer(sentence))
        if any(not match[1].isdecimal() or int(match[1]) not in (window_days, data_days) for match in claims):
            continue

        def qualify(match):
            count = int(match[1])
            if count == window_days:
                return f"所选区间的 {count} 天"
            return f"有销售数据的 {count} 天"

        sentences.append(_WINDOW_CLAIM.sub(qualify, sentence))
    return "".join(sentences).strip()


def sales_coverage(coverage: dict, locale: str) -> str:
    window, days = coverage["window_days"], coverage["data_days"]
    if locale == "en-US":
        return (f"The selected period spans {window} days. "
                + (f"Sales data is available for {days} days." if days else "No sales data is available."))
    if locale == "it-IT":
        return (f"Il periodo selezionato comprende {window} giorni. "
                + (f"I dati di vendita coprono {days} giorni." if days else "Non sono disponibili dati di vendita."))
    return f"所选区间共 {window} 天，" + (f"其中 {days} 天有销售数据。" if days else "该区间无销售数据。")


def amounts_hidden_notice(locale: str) -> str:
    return {
        "en-US": "Amounts are not shown with your current permissions",
        "it-IT": "Gli importi non sono visibili con le autorizzazioni attuali",
    }.get(locale, "当前权限下不显示金额")


def dashboard_text(answer: str, coverage: dict, locale: str) -> str:
    text = strip_markdown(answer)
    text = validate_coverage(text, coverage["window_days"], coverage["data_days"])
    if not coverage["restaurant"]:
        text = "".join(part for part in _SENTENCE_END.split(text) if not _RESTAURANT_TERMS.search(part)).strip()
    return text or sales_coverage(coverage, locale)
