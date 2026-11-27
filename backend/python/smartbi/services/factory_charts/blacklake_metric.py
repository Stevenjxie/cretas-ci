"""Structured Blacklake metric answers for the unified AI entry (B476).

The Java tool already has the decision model's structured parameters (metric, dates, scope), so
this module never reads the user's sentence: no ``recognize``. The numbers come from the same
functions as the factory-analysis ask flow (``production_totals`` / ``_report_answer`` /
``blacklake_yield``), so both entries give the same reading for the same period.

Metric conventions (data definitions, not sentence rules):
- ``defects`` defaults to every stage and lists only non-zero entries (``_defect_summary``).
- ``good`` and ``defect_rate`` default to finished goods receipt (成品入库); ``defect_rate`` for
  finished goods is the whole-period rate.
- ``yield`` is the factory-wide work order yield shown on the production cost page; scope is ignored.
- ``process`` and ``all_stages`` both mean the per-stage breakdown (it includes 成品入库 as a stage).
"""
from dataclasses import dataclass
from datetime import date
from functools import partial

from common.ai_output_language import DEFAULT_AI_LOCALE
from smartbi.services import external_production as snapshots

from . import blacklake_ask, blacklake_gaps, blacklake_yield, configured_blacklake_ask

METRICS = ("good", "defects", "defect_rate", "yield")
SCOPES = ("finished", "process", "all_stages")
_DEFAULT_SCOPE = {"good": "finished", "defects": "all_stages", "defect_rate": "finished", "yield": "finished"}
MAX_DAYS = 366


@dataclass(frozen=True)
class MetricQuery:
    metric: str
    start: date
    end: date
    scope: str | None = None
    unit: str = ""

    def resolved_scope(self) -> str:
        return self.scope or _DEFAULT_SCOPE[self.metric]

    def validate(self) -> None:
        if self.metric not in METRICS:
            raise ValueError(f"unsupported metric: {self.metric}")
        if self.scope is not None and self.scope not in SCOPES:
            raise ValueError(f"unsupported scope: {self.scope}")
        if self.start > self.end:
            raise ValueError("startDate must not be after endDate")
        if (self.end - self.start).days + 1 > MAX_DAYS:
            raise ValueError(f"date range longer than {MAX_DAYS} days")


@dataclass(frozen=True)
class MetricAnswer:
    status: str  # answered | no_data | denied | not_configured
    text: str
    scope: str
    collected_at: str | None = None
    stale: bool = False


def _engine_scope(start: date, end: date) -> dict:
    # Rows are already limited to [start, end]; the chart engine only needs a month window that covers them.
    if start.year == end.year:
        return {"source": "business", "period_type": "month_range", "year": start.year,
                "start_month": start.month, "end_month": end.month}
    return {"source": "business", "period_type": "all", "year": end.year, "start_month": 1, "end_month": 12}


def _period(start: date, end: date, tr) -> dict:
    scope = _engine_scope(start, end)
    label = tr(f"{start} 至 {end}", f"{start} to {end}", f"Dal {start} al {end}")
    return configured_blacklake_ask._period_metadata(scope, label, start, end)


async def answer(http_request, factory_id: str, query: MetricQuery, locale: str = DEFAULT_AI_LOCALE) -> MetricAnswer:
    query.validate()
    scope = query.resolved_scope()
    tr = partial(blacklake_ask.localized_text, locale)
    if not await snapshots.has_configured_blacklake(factory_id):
        return MetricAnswer("not_configured", tr("本厂未启用黑湖生产来源。", "This factory does not use Blacklake.",
                                                 "Questa fabbrica non usa Blacklake."), scope)
    period = _period(query.start, query.end, tr)
    label = blacklake_ask.period_name(period, locale, exact_dates=True)

    if query.metric == "yield":
        reading = await blacklake_yield.read(http_request, factory_id, query.start, query.end, configured_source=True)
        if isinstance(reading, blacklake_yield.Denied):
            return MetricAnswer("denied", blacklake_yield.denied_text(reading, locale), scope)
        if reading is None:
            return MetricAnswer("no_data", blacklake_ask.no_data_answer(label, locale), scope)
        collected = blacklake_yield.collected_at(reading)
        text, answered = blacklake_yield.answer(reading, label, None, locale)
        coverage = await blacklake_gaps.coverage_notice(factory_id, query.start, query.end, tr)
        return MetricAnswer("answered" if answered else "no_data",
                            text + configured_blacklake_ask._provenance(collected, reading["stale"], tr) + coverage, scope,
                            _iso(collected), bool(reading["stale"]))

    data = await snapshots.load_external_production(factory_id, query.start, query.end, configured_source=True)
    rows = data.rows if data else []
    collected = data.collected_at if data else None
    stale = bool(data and data.stale)
    unit = blacklake_ask._unit(query.unit) if query.unit else ""
    if query.metric == "good":
        text = configured_blacklake_ask.production_totals(
            rows, tr, stages=scope != "finished", unit_scope=unit, metric="good", locale=locale)
        if text:
            text = period["label"] + tr("：", ": ", ": ") + text
    else:
        kind = "finished" if scope == "finished" else "process"
        intent = blacklake_ask.ReportQuestion(kind, query.metric, unit)
        text, _, _ = configured_blacklake_ask._report_answer(
            "", _engine_scope(query.start, query.end), period, data, rows, None, locale,
            intent=intent, overall=query.metric == "defect_rate" and kind == "finished")
    provenance = configured_blacklake_ask._provenance(collected, stale, tr)
    provenance += await blacklake_gaps.coverage_notice(factory_id, query.start, query.end, tr)
    if not text:
        return MetricAnswer("no_data", blacklake_ask.no_data_answer(label, locale) + provenance, scope,
                            _iso(collected), stale)
    return MetricAnswer("answered", text + provenance, scope, _iso(collected), stale)


def _iso(value) -> str | None:
    return value.isoformat() if value else None
