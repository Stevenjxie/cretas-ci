"""Project the executor result into existing wire blocks and ECharts options."""
from decimal import Decimal
from numbers import Number

from smartbi.services.answer_blocks import MAX_TABLE_ROWS, AnswerBlocks, _display_label, conclusion

from .resources import NUMBER_SEPARATORS, OUTCOMES, WORDS


def _number(value, locale, *, fraction=False):
    scaled = Decimal(str(value)) * (100 if fraction else 1)
    display = f"{scaled:,.2f}"
    display = display.translate(str.maketrans(",.", "".join(NUMBER_SEPARATORS[locale])))
    return {"value": float(scaled), "display": display}


def render(result, locale):
    w = WORDS[locale]
    plan = result.plan
    labels = [m.col for m in plan.measures]
    formulas = [w["per"].format(agg=w[m.agg], grain=w[m.per]) for m in plan.measures]
    series_names = [f"{name} ({formula})" if labels.count(name) > 1 else name
                    for name, formula in zip(labels, formulas)]
    dimensions = [g.col or w[g.grain] for g in plan.group_by]
    columns = [AnswerBlocks.column(c) for c in dimensions]
    for label, unit in zip(series_names, result.units):
        columns.append(AnswerBlocks.column(label, "percent" if unit == "%" else "number", unit))
    if plan.share:
        columns.extend([AnswerBlocks.column(w["share"], "percent", "%"), AnswerBlocks.column(w["den"], "number")])
    table_rows, lines, x = [], [], []
    for row in result.rows:
        table = [OUTCOMES[locale]["unknown_group"] if key is None else key for key in row.keys]
        axis_label = " / ".join(map(str, table))
        parts = []
        for cell, label, unit, m in zip(row.cells, series_names, result.units, plan.measures):
            if isinstance(cell.value, (Number, Decimal)):
                value = _number(cell.value, locale, fraction=m.agg == "ratio" and plan.kind != "detail")
                description = value["display"] + (f" {unit}" if unit else "")
            else:
                value = w["none"] if cell.value is None else str(cell.value)
                description = value
            table.append(value)
            if cell.periods:
                description += " (" + ", ".join(cell.periods) + ")"
            parts.append(f"{label}: {description}")
        if row.share is not None:
            part = row.share
            den = _number(part.denominator, locale) if part.denominator is not None else w["none"]
            share = _number(part.value, locale, fraction=True) if part.value is not None else w["none"]
            table.extend([share, den])
            display = share["display"] + "%" if isinstance(share, dict) else share
            denominator = den["display"] if isinstance(den, dict) else den
            parts.append(f"{w['share']}: {display} ({w['den']}: {denominator})")
        x.append(axis_label)
        lines.append((axis_label + " — " if axis_label else "") + ", ".join(parts))
        table_rows.append(table)
    formula = ", ".join(f"{name} ({op})" for name, op in zip(labels, formulas))
    if plan.share:
        formula += f", {w['den']}: {w[plan.share.denominator]}"
    scope = ", ".join(result.scope) or w["whole"]
    details = {"type": "details", "kind": "calculation", "title": w["how"], "fields": labels,
               "formula": formula, "filter": scope, "scope": w["scope"].format(n=result.matched_rows)}
    if result.excluded_subtotals:
        details["scope"] += " · " + w["excluded_subtotals"].format(n=result.excluded_subtotals)
    if result.suspected_subtotals:
        details["scope"] += " · " + w["suspected_subtotals"]
    notices = [w["unfiltered"].format(value=value) for value in result.unfiltered_literals]
    if notices:
        details["filter"] = "\n".join([scope, *notices])
    overview = []
    if not plan.order:
        for m, unit, cell in zip(plan.measures, result.units, result.overall):
            if cell.value is not None and m.agg in {"sum", "count", "nunique", "ratio"}:
                display = _number(cell.value, locale, fraction=m.agg == "ratio")["display"]
                overview.append(f"{m.col}: {display}" + (f" {unit}" if unit else ""))
    summary = lines[0]
    if overview:
        summary = f"{w['whole']} · " + ", ".join(overview)
    if result.overall_share and result.overall_share.value is not None:
        pct = _number(result.overall_share.value, locale, fraction=True)["display"]
        den = _number(result.overall_share.denominator, locale)["display"]
        summary += f" · {w['sum']} {w['share']}: {pct}% ({w['den']}: {den})"
    if plan.kind == "analysis" and not any(c.kind == "threshold" for c in plan.claims):
        summary += " " + w["no_threshold"]
    table = {"type": "table", "columns": columns, "rows": table_rows[:MAX_TABLE_ROWS], "rowCount": len(table_rows),
             "previewRows": min(len(table_rows), 10), "initialView": "table", "tableCollapsed": False}
    time_series = any(g.grain for g in plan.group_by)
    if plan.group_by:
        table["chartRowIndices"] = list(range(min(len(table_rows), MAX_TABLE_ROWS)))
    if time_series:
        table.update(timeSeries=True, initialView="chart" if len(table_rows) >= 3 else "table",
                     tableCollapsed=len(table_rows) > 31)
    if len(table_rows) > MAX_TABLE_ROWS:
        table["truncated"] = True
    blocks = AnswerBlocks.payload(conclusion(summary), [table, details])
    charts = []
    if plan.group_by:
        units = list(dict.fromkeys(result.units))
        for start in range(0, len(units), 2):
            axes = units[start:start+2]
            series = []
            kind = "line" if time_series else "bar"
            for idx, (label, unit) in enumerate(zip(series_names, result.units)):
                if unit in axes:
                    values = [r[len(dimensions)+idx] for r in table_rows]
                    series.append({"type": kind, "name": label, "yAxisIndex": axes.index(unit),
                                   "data": [v["value"] if isinstance(v, dict) else None for v in values]})
            title = " / ".join(s["name"] for s in series)
            option = {"xAxis": {"type": "category", "data": x},
                      "yAxis": [{"type": "value", "name": unit} for unit in axes], "series": series}
            charts.append({"type": kind, "title": title, "option": option})
    preview = lines[:10] if overview else lines[1:10]
    text = "\n".join([summary, *preview, *notices, f"{w['how']}: {formula} · {scope} · {details['scope']}"])
    return {"answer": "\n".join(_display_label(line) for line in text.splitlines()),
            "blocks": blocks, "charts": charts}
