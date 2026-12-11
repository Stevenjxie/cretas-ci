"""Request-language wording for the fixed finance-analysis texts (profit metric descriptions).

Mirrors the Java ``finance-report`` catalog (``i18n/finance-report_<locale>.properties``): zh-CN is the
original text byte for byte, other locales are added next to it. The language is the highest-weight
supported ``Accept-Language`` of the request (the same contract as ``common.locale``).
"""
from __future__ import annotations

from contextvars import ContextVar
from typing import Optional

from common.locale import ACCEPT_LANGUAGE, DEFAULT_LANGUAGE, resolve_locale

_TEXTS: dict[str, dict[str, str]] = {
    "zh-CN": {
        "GROSS_PROFIT": "销售收入减去销售成本",
        "GROSS_MARGIN": "毛利额占销售收入的比例",
        "NET_PROFIT": "毛利减去各项费用后的利润",
        "NET_MARGIN": "净利润占销售收入的比例",
        "ROI": "毛利额与成本的比率",
        "MISSING": "所选期间缺少收入或成本数据，无法计算",
    },
    "en-US": {
        "GROSS_PROFIT": "Sales revenue minus cost of sales",
        "GROSS_MARGIN": "Gross profit as a share of sales revenue",
        "NET_PROFIT": "Profit after expenses are deducted from gross profit",
        "NET_MARGIN": "Net profit as a share of sales revenue",
        "ROI": "Ratio of gross profit to cost",
        "MISSING": "Revenue or cost data is missing for the selected period, so this cannot be calculated",
    },
    "it-IT": {
        "GROSS_PROFIT": "Ricavi di vendita meno costo del venduto",
        "GROSS_MARGIN": "Margine lordo in percentuale dei ricavi di vendita",
        "NET_PROFIT": "Utile dopo la detrazione delle spese dal margine lordo",
        "NET_MARGIN": "Utile netto in percentuale dei ricavi di vendita",
        "ROI": "Rapporto tra margine lordo e costo",
        "MISSING": "Nel periodo selezionato mancano i dati di ricavi o costi, quindi non è possibile calcolarlo",
    },
}

_LANGUAGE: ContextVar[str] = ContextVar("finance_report_language", default=DEFAULT_LANGUAGE)


def bind_request_language(request) -> str:
    """Remember the request's language for the rest of this request's task."""
    language = resolve_locale(getattr(request, "headers", {}).get(ACCEPT_LANGUAGE))
    _LANGUAGE.set(language)
    return language


def current_language() -> str:
    return _LANGUAGE.get()


def say(key: str, language: Optional[str] = None) -> str:
    table = _TEXTS.get(language or _LANGUAGE.get()) or _TEXTS[DEFAULT_LANGUAGE]
    return table.get(key) or _TEXTS[DEFAULT_LANGUAGE][key]
