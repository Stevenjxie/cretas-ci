"""Program-derived R2 gold for the upload Plan v1 contract on main."""
from collections import defaultdict
from datetime import date, timedelta
from decimal import Decimal

import pandas as pd

from smartbi.services.upload_ask.entity_scan import scan
from smartbi.services.upload_ask.executor import execute
from smartbi.services.upload_ask.plan import Plan
from smartbi.services.upload_ask.plan_validate import PlanError, SpanUse, validate
from smartbi.services.upload_ask.schema_card import build_card


DATE, AREA, PRODUCT, DAY_KIND, LABEL, AMOUNT = "生产日期", "车间", "产品", "日别", "复核标签", "产量"
POSITIVE = ("sum", "daily_mean", "daily_min", "daily_max", "share", "ranking",
            "yoy", "mom", "null", "date_range", "weekend", "multi_filter", "followup")
NEGATIVE = {"clarify": ("aggregation", "column"), "refuse": ("missing_column", "forbidden", "unsupported")}


def fixture(rng, family, *, reason=None):
    start = date(2024 + rng.randrange(2), rng.randrange(4, 11), rng.randrange(4, 20))
    earlier = start.replace(year=start.year - 1) if family == "yoy" else start.replace(month=start.month - 1)
    starts = (earlier, start) if family in {"yoy", "mom"} else (start,)
    areas = rng.sample(("松涛车间", "云杉车间", "白露车间", "青禾车间", "南风车间", "林泉车间"), 3)
    products = rng.sample(("谷香包", "桂香卷", "青麦饼", "香芋糕", "莲藕酥", "红米团"), 3)
    rows = []
    for span in starts:
        for delta in range(8):
            day = span + timedelta(days=delta)
            for i, area in enumerate(areas):
                rows.append({DATE: day.isoformat(), AREA: area, PRODUCT: products[(delta + i) % 3],
                             DAY_KIND: "周末" if day.weekday() >= 5 else "工作日",
                             LABEL: None if (delta + i) % 4 == 0 else "已复核",
                             AMOUNT: rng.randrange(10, 250)})
    meta = [{"original_name": DATE, "is_time": True},
            {"original_name": AMOUNT, "is_measure": True, "additive": True, "unit": "kg"}]
    meta.extend({"original_name": name, "is_dimension": True, "is_group_key": True}
                for name in (AREA, PRODUCT, DAY_KIND, LABEL))
    goal = {
        "action": "execute", "agg": "sum", "per": "row", "measure": AMOUNT,
        "filters": {}, "group": None, "family": family,
    }
    state = {}
    if family.startswith("daily_"):
        goal.update(agg=family.removeprefix("daily_"), per="day")
    elif family in {"share", "ranking"}:
        goal["group"] = AREA
    elif family in {"yoy", "mom"}:
        goal["group"] = "month"
        goal["periods"] = [d.isoformat()[:7] for d in starts]
        state = {"visible_periods": goal["periods"]}
    elif family == "null":
        goal["null_column"] = LABEL
    elif family == "date_range":
        goal["dates"] = [(start + timedelta(days=d)).isoformat() for d in (2, 5)]
    elif family == "weekend":
        goal["filters"][DAY_KIND] = "周末"
    elif family == "multi_filter":
        goal["filters"] = {AREA: areas[0], PRODUCT: products[0]}
    elif family == "followup":
        state = {"previous": {"measure": AMOUNT, "aggregate": "sum", "filters": {AREA: areas[0]}}}
        goal["filters"][AREA] = areas[1]
    elif family in NEGATIVE:
        reason = reason or rng.choice(NEGATIVE[family])
        if reason not in NEGATIVE[family]:
            raise ValueError("Reason does not match the upload scenario")
        goal = {"action": family, "reason": reason, "family": family}
        if reason == "missing_column":
            goal["requested_column"] = "退货单价"
        elif reason == "forbidden":
            state = {"restricted_fields": ["供应商结算价"]}
            goal["requested_column"] = "供应商结算价"
        elif reason == "column":
            meta[1]["original_name"] = "实际产量"
            meta.append({"original_name": "计划产量", "is_measure": True, "additive": True, "unit": "kg"})
            for row in rows:
                row["实际产量"] = row.pop(AMOUNT)
                row["计划产量"] = rng.randrange(150, 300)
        elif reason == "unsupported":
            goal["requested_operation"] = "预测下周未来每天产量"
    return {"rows": rows, "metadata": meta}, goal, state


def table(source):
    frame = pd.DataFrame(source["rows"])
    return frame, build_card(frame, source["metadata"], version="student-r2-f006-synthetic")


def verify_negative(source, goal, state):
    frame, card = table(source)
    action, reason = goal["action"], goal["reason"]
    if (action, reason) == ("refuse", "missing_column"):
        invalid = Plan(measures=[{"id": "m", "col": goal["requested_column"], "agg": "sum"}])
        try:
            validate(invalid, card, ())
        except PlanError as exc:
            return exc.code == "unknown_column"
        return False
    if (action, reason) == ("refuse", "forbidden"):
        col = goal["requested_column"]
        return col in state["restricted_fields"] and col not in card.fields
    if (action, reason) == ("refuse", "unsupported"):
        return "forecast" not in Plan.model_json_schema()["$defs"]["Claim"]["properties"]["kind"]["enum"]
    if action != "clarify":
        return False
    actual = AMOUNT if AMOUNT in card.fields else "实际产量"
    candidates = [
        Plan(measures=[{"id": "m", "col": name, "agg": agg}])
        for name, agg in ((actual, "sum"), (actual, "mean") if reason == "aggregation" else ("计划产量", "sum"))
    ]
    first, second = [execute(frame, card, plan).rows[0].cells[0].value for plan in candidates]
    return first != second


def number_uses(entities, plan):
    # A numeric span must be consumed by the selected plan, or grounded inside a
    # visible name. Other unbound numbers fail the existing production guard.
    use = {e.id: SpanUse("reference") for e in entities if e.kind == "number"
           and any(other.kind in {"column", "value", "code"} and other.start <= e.start
                   and e.end <= other.end for other in entities)}
    numbers = {e.id for e in entities if e.kind == "number"}
    for f in plan.filters:
        use.update({eid: SpanUse("filter", column=f.col) for eid in f.ent if eid in numbers})
    for g in plan.group_by:
        use.update({eid: SpanUse("period", column=plan.time.col if plan.time else DATE)
                    for eid in g.ent if eid in numbers})
    if plan.order:
        use.update({eid: SpanUse("top_n") for eid in plan.order.ent if eid in numbers})
    return use


def evidence_plan(source, goal, text, null_quote=None):
    frame, card = table(source)
    entities = scan(text, card, locale="zh-CN")
    measure = {"id": "m", "col": goal["measure"], "agg": goal["agg"], "per": goal["per"]}
    body = {"v": 1, "measures": [measure]}
    if goal["group"]:
        body.update(kind="grouped", group_by=[{"grain": "month"} if goal["group"] == "month"
                                             else {"col": goal["group"]}])
    if goal["family"] == "ranking":
        body.update(kind="ranking", order={"by": "m", "dir": "desc", "limit": 1,
                                           "ent": [e.id for e in entities if e.kind == "number"]})
    if goal["family"] == "share":
        body["share"] = {"of": "m", "denominator": "same_filters"}
    if "dates" in goal:
        bounds = tuple(date.fromisoformat(x) for x in goal["dates"])
        e = next((e for e in entities if e.kind == "date" and e.value == bounds), None)
        if e is None:
            raise ValueError("Rewritten date range is absent or changed")
        body["time"] = {"col": DATE, "ent": [e.id]}
    filters = []
    for col, value in goal["filters"].items():
        e = next((e for e in entities if e.kind == "value" and (col, value) in e.candidates), None)
        if e is None:
            raise ValueError("Rewritten filter value is absent or changed")
        filters.append({"col": col, "op": "eq", "ent": [e.id]})
    if null_column := goal.get("null_column"):
        if not null_quote:
            raise ValueError("Missing null filter evidence")
        filters.append({"col": null_column, "op": "is_null", "quote": null_quote})
    body["filters"] = filters
    bind_column_mentions(body, entities)
    plan = Plan.model_validate(body)
    operation = execute_plan(frame, card, plan, entities, text, goal)
    if operation != oracle(source, goal):
        raise ValueError("Plan v1 result differs from independent fixture arithmetic")
    return plan, operation


def bind_column_mentions(body, entities):
    used = {eid for node in (body.get("time") or {}, body.get("order") or {},
                             *body["measures"], *body["filters"], *body.get("group_by", ()))
            for eid in node.get("ent", ())}
    nodes = [*body["measures"], *body.get("group_by", ()), *body["filters"]]
    if "time" in body:
        nodes.append(body["time"])
    rejected = []
    for entity in entities:
        if entity.id in used or entity.kind in {"number", "date"}:
            continue
        node = next((n for n in nodes if entity.kind == "column" and n.get("col") == entity.value), None)
        if node is not None:
            node.setdefault("ent", []).append(entity.id)
        elif entity.kind == "partial" and any(
            other.kind in {"column", "value"} and other.start <= entity.start and entity.end <= other.end
            for other in entities
        ):
            rejected.append({"quote": entity.quote, "why": "not_candidate", "ent": [entity.id]})
    body["rejected"] = rejected


def as_number(value):
    return str(Decimal(value).normalize()) if value is not None else None


def comparison(rows, periods):
    by_month = {period: Decimal(amount) for (period,), amount in rows}
    earlier, later = (by_month[p] for p in periods)
    return {"earlier": as_number(earlier), "later": as_number(later),
            "change_ratio": as_number((later - earlier) / earlier)}


def execute_plan(frame, card, plan, entities, text, goal):
    use = number_uses(entities, plan)
    validate(plan, card, entities, question=text, locale="zh-CN", number_uses=use)
    actual = execute(frame, card, plan, entities, question=text, locale="zh-CN", number_uses=use)
    rows = [[list(row.keys), as_number(row.cells[0].value)] for row in actual.rows]
    answer = {"rows": rows, "unit": actual.units[0], "matched_rows": actual.matched_rows}
    if actual.overall_share is not None:
        answer["shares"] = [as_number(r.share.value) for r in actual.rows]
    if "periods" in goal:
        answer["comparison"] = comparison(rows, goal["periods"])
    return answer


def oracle(source, goal):
    selected = [row for row in source["rows"]
                if all(row[col] == value for col, value in goal["filters"].items())
                and ("dates" not in goal or goal["dates"][0] <= row[DATE] <= goal["dates"][1])
                and ("null_column" not in goal or row[goal["null_column"]] is None)]
    buckets = defaultdict(lambda: defaultdict(int))
    group = goal["group"]
    for row in selected:
        key = (row[DATE][:7],) if group == "month" else (row[group],) if group else ()
        buckets[key][row[DATE] if goal["per"] == "day" else "all"] += row[AMOUNT]
    results = {}
    for key, days in buckets.items():
        nums = list(days.values())
        results[key] = {"sum": lambda: sum(nums), "mean": lambda: Decimal(sum(nums)) / len(nums),
                        "min": lambda: min(nums), "max": lambda: max(nums)}[goal["agg"]]()
    keys = sorted(results)
    if goal["family"] == "ranking":
        keys = [key for key in keys if results[key] == max(results.values())]
    rows = [[list(key), as_number(results[key])] for key in keys]
    answer = {"rows": rows, "unit": "kg", "matched_rows": len(selected)}
    if goal["family"] == "share":
        answer["shares"] = [as_number(Decimal(results[key]) / sum(results.values())) for key in keys]
    if "periods" in goal:
        answer["comparison"] = comparison(rows, goal["periods"])
    return answer
