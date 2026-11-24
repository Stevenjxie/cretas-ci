"""One decision request for every lexical number in the question."""
import json
from decimal import Decimal

from .decide import Ambiguous, Unavailable, WireRequest, _try_transport
from .plan_validate import SpanUse


async def decide_number_uses(decisions, cards):
    spans = {}
    for d, _ in cards.values():
        for e in d.entities:
            if e.kind == "number":
                spans[e.start, e.end] = e
    if not spans:
        return {tid: {} for tid in cards}

    choices = [
        (SpanUse("ignore"), "不是条件"),
        (SpanUse("reference"), "表名或列名引用（含编码字面量的一部分）"),
        (SpanUse("top_n"), "限制排名的条数"),
    ]
    for tid, (d, title) in cards.items():
        for column in d.card.columns:
            if column.role == "time":
                use, description = "period", "分组期间"
            elif column.role in {"measure", "rate", "dimension"}:
                use, description = "filter", "比较或筛选"
            else:
                continue
            choices.append((SpanUse(use, tid, column.name), f"{description}：{title} / {column.name}［{column.role}］"))

    offered = [(f"o{i}", label) for i, (_, label) in enumerate(choices)]
    names = {f"span{i}": position for i, position in enumerate(sorted(spans), 1)}
    batch = {name: list(offered) for name in names}
    prompt = (
        "分别选择每个完整数词在原问中的用途。根据语义判断，不能因片段写法就自动忽略。"
        "片段若不构成条件，明确选择相应选项。\n"
        + json.dumps({"question": decisions.question, "locale": decisions.locale, "spans": [
            {"id": name, "start": a, "end": b, "quote": spans[a, b].quote,
             "value": str(spans[a, b].value) if spans[a, b].value is not None else None}
            for name, (a, b) in names.items()
        ]}, ensure_ascii=False)
    )
    request = WireRequest(prompt, (), False, "span_uses", decisions.pair, batch)
    answer = await _try_transport(decisions.decision_transport, request)
    if answer is None:
        raise Unavailable("number-use decision unavailable")
    if not isinstance(answer, dict) or set(answer) != set(names):
        raise Ambiguous("numeric_span", ())

    by_position = {}
    ids = {key: choices[i][0] for i, (key, _) in enumerate(offered)}
    for name, position in names.items():
        distribution = answer[name]
        if (not isinstance(distribution, dict) or set(distribution) != set(ids)
                or any(type(p) not in {int, float} or not 0 <= p <= 1 for p in distribution.values())):
            raise Ambiguous("numeric_span", ())
        first, second, *_ = sorted(ids, key=distribution.__getitem__, reverse=True)
        best, runner_up = distribution[first], distribution[second]
        gap = Decimal(str(best)) - Decimal(str(runner_up))
        if best == runner_up or best < decisions.gates.minimum or gap < Decimal(str(decisions.gates.margin)):
            raise Ambiguous("numeric_span", ())
        by_position[position] = ids[first]
    return {tid: {e.id: by_position[e.start, e.end] for e in d.entities if e.kind == "number"}
            for tid, (d, _) in cards.items()}
