"""Shared fixtures for upload questions answered from the server-bound plan.

Since the binding step, an upload answer is rendered by the server from a plan the
decision model emits; the model never writes the visible text. Tests therefore stub
the *planner* reply (a structured plan) instead of a prose answer, and assert facts
recomputed here from the rows (never copied from the product output) plus language
and format properties.
"""

from decimal import Decimal

from tests import test_weimei_retest_r4 as fixture

OVERVIEW = {"intent": "overview"}


def field_defs(rows, *, measures=(), dimensions=(), times=()):
    return [(name, name in measures, name in dimensions, name in times) for name in rows[0]]


def sum_by(group, measure, **extra):
    """Plan: total of `measure` per `group`, largest first."""
    return {"intent": "compute", "group_by": [group],
            "metrics": [{"name": "合计", "func": "sum", "col": measure}],
            "sort_by": "合计", "descending": True, **extra}


def total_of(measure):
    return {"intent": "compute", "metrics": [{"name": "合计", "func": "sum", "col": measure}]}


def top_row(sort_col, columns, *, descending=True, limit=1):
    return {"intent": "compute", "columns": list(columns), "sort_by": sort_col,
            "descending": descending, "limit": limit}


def true_sum_by(rows, group, measure):
    """Independent truth from the source rows."""
    totals = {}
    for row in rows:
        totals[row[group]] = totals.get(row[group], Decimal(0)) + Decimal(str(row[measure]))
    return totals


async def ask_planned(monkeypatch, question, rows, plan, *, fields=None, locale="zh-CN", **options):
    """Run the real POST/SSE path with the planner stubbed to `plan`.

    The prose model must never be asked for visible text: any prompt other than the
    planner's would show up in the returned list, and this helper asserts it is empty.
    """
    fields = fields if fields is not None else field_defs(rows)
    events, done, prompts, _ = await fixture.ask(
        monkeypatch, question, {71: (rows, fields)}, sheet_id="71", locale=locale, post=True,
        plans=[{**plan, "publish": "exact"} if plan.get("intent") == "compute" else plan],
        answer="MODEL-PROSE-MUST-NOT-APPEAR", **options,
    )
    assert not prompts
    assert "MODEL-PROSE-MUST-NOT-APPEAR" not in done["answer"]
    return events, done
