from datetime import date

import pytest

from smartbi.agent.synthesis_dates import factory_window, narrative_date_error, unconsumed_factory_period


OCTOBER = (date(2026, 10, 1), date(2026, 10, 31))


@pytest.mark.parametrize("question", ["11月16日到22日", "2026年11月16日至22日", "11月16日到11月22日"])
def test_chinese_day_ranges_resolve_and_are_fully_consumed(question):
    assert factory_window(question, date(2026, 11, 23)) == (date(2026, 11, 16), date(2026, 11, 22))
    assert unconsumed_factory_period(question) is None


@pytest.mark.parametrize("question", ["11月26日到3日", "11月16日到31日"])
def test_invalid_short_ranges_are_rejected(question):
    with pytest.raises(ValueError):
        factory_window(question, date(2026, 11, 23))


@pytest.mark.parametrize(("locale", "valid", "invalid"), [
    ("zh-CN", "2026年10月31日", "2026年11月31日"),
    ("en-US", "October 31, 2026", "November 31, 2026"),
    ("en-US", "Oct. 31, 2026", "Nov. 31, 2026"),
    ("en-US", "30 Nov. 2026", "31 Nov. 2026"),
    ("en-US", "29th of Feb., 2024", "29th of Feb., 2026"),
    ("it-IT", "31 ottobre 2026", "31 novembre 2026"),
    ("it-IT", "30 nov. 2026", "31 nov. 2026"),
    ("it-IT", "31/10/2026", "31/11/2026"),
    ("en-US", "2026-11-30", "2026-11-31"),
    ("zh-CN", "2024-02-29", "2026-02-29"),
    ("it-IT", "29 febbraio 2024", "29 febbraio 2026"),
    ("zh-CN", "2月28日", "2月29日"),
])
def test_calendar_accepts_valid_month_end_and_rejects_impossible_date(locale, valid, invalid):
    assert narrative_date_error(valid, OCTOBER, locale) is None
    assert narrative_date_error(invalid, OCTOBER, locale) == "calendar"


@pytest.mark.parametrize(("start", "end", "answer", "error"), [
    ("2026-02-01", "2026-02-28", "截至2月29日", "calendar"),
    ("2024-02-01", "2024-02-29", "截至2月29日", None),
    ("2023-12-01", "2024-02-29", "实际数据统计截至2月29日", None),
    ("2024-02-01", "2025-02-28", "上期包含2月29日", None),
    ("2025-12-01", "2026-02-28", "截至2月29日", "calendar"),
    ("2026-11-30", "2026-12-01", "分析期间结束于12月1日", None),
    ("2026-11-30", "2027-01-31", "分析期间截至12月31日", "cutoff"),
])
def test_yearless_date_resolves_using_window_years(start, end, answer, error):
    window = (date.fromisoformat(start), date.fromisoformat(end))
    assert narrative_date_error(answer, window, "zh-CN") == error


@pytest.mark.parametrize(("locale", "invalid", "allowed"), [
    ("zh-CN", "实际数据统计截至11月30日。", "上期数据统计截至11月30日。建议11月30日复查。"),
    ("en-US", "The report cutoff is November 30, 2026.", "The prior report cutoff is November 30, 2026."),
    ("en-US", "Data as of Nov. 30, 2026.", "Compare data as of Nov. 30, 2026."),
    ("it-IT", "Il periodo di analisi termina il 30 novembre 2026.",
     "Confronto con il periodo precedente al 30 novembre 2026. Revisione entro il 30 novembre 2026."),
    ("it-IT", "I dati aggiornati al 30/11/2026.", "Per il confronto, i dati aggiornati al 30/11/2026."),
])
def test_only_current_cutoff_claims_are_checked(locale, invalid, allowed):
    assert narrative_date_error(invalid, OCTOBER, locale) == "cutoff"
    assert narrative_date_error(allowed, OCTOBER, locale) is None


@pytest.mark.parametrize(("locale", "answer"), [
    ("en-US", "Revenue in Mar. 40 CNY is verified."),
    ("en-US", "Review the records in Mar. 40 CNY, then compare."),
    ("it-IT", "Il ricavo a mar. 40 EUR è verificato."),
    ("it-IT", "Il fatturato di ago. 99 EUR è verificato."),
])
def test_month_abbreviation_before_an_amount_is_not_a_date(locale, answer):
    assert narrative_date_error(answer, OCTOBER, locale) is None


@pytest.mark.parametrize(("locale", "answer"), [
    ("en-US", "The sale closed on Feb. 30."),
    ("en-US", "The sale closed on Nov. 31, 2026."),
    ("it-IT", "La vendita è del nov. 31."),
    ("en-US", "The sale closed on November 32, 2026."),
    ("en-US", "The sale closed on Nov. 32, 2026."),
    ("en-US", "The sale closed on Nov. 32nd."),
    ("it-IT", "La vendita è del novembre 32, 2026."),
    ("it-IT", "La vendita è del nov. 32, 2026."),
])
def test_impossible_abbreviated_day_up_to_31_is_still_a_calendar_error(locale, answer):
    assert narrative_date_error(answer, OCTOBER, locale) == "calendar"


def test_reporting_months_are_not_interpreted_as_days():
    assert narrative_date_error("October 2026, novembre 2026, 2026年2月，2026-11", OCTOBER, "it-IT") is None


@pytest.mark.parametrize(("locale", "answer"), [
    ("en-US", "Review the records in July. 40 CNY is the verified revenue."),
    ("it-IT", "Controlla i registri in luglio. 40 CNY è il fatturato verificato."),
    ("en-US", "Review the records in May. 40 CNY is the verified revenue."),
    ("en-US", "The reporting period ends on 31 October. 2025 figures are shown for comparison."),
    ("it-IT", "Il periodo di analisi termina il 31 ottobre. 2025 è l'anno di confronto."),
])
def test_full_month_period_ends_the_sentence(locale, answer):
    assert narrative_date_error(answer, OCTOBER, locale) is None


@pytest.mark.parametrize("question", ["综合分析上周", "last week", "settimana scorsa"])
def test_factory_week_crossing_new_year_uses_shanghai_calendar(question):
    assert factory_window(question, date(2027, 1, 4)) == (date(2026, 12, 28), date(2027, 1, 3))


@pytest.mark.parametrize("question", ["综合分析上月和本周", "2026-13", "2026-02-29"])
def test_factory_bad_or_conflicting_period_is_not_replaced_with_default(question):
    with pytest.raises(ValueError):
        factory_window(question, date(2026, 11, 23))
