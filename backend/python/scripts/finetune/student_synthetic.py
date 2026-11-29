"""Build scenario cards from the F006 catalog and upload Plan v1 fixtures."""
import argparse
from itertools import product
from pathlib import Path

from smartbi.services.upload_ask.plan import Plan
from student_cases import DECISION_SCENES, PAGINATED, REQUIRED_SLOT, ROOT, DecisionCases, digest
from student_freeze import atomic_jsonl
from student_plan import NEGATIVE, POSITIVE
from distill_common import read_jsonl


OCCASIONS = ("交接班", "班中核对", "准备周报", "临时对账", "车间巡查", "跨岗协作")
FORMS = (
    ("request", "domain", "question_end"),
    ("domain", "pause", "inspect", "sentence_end"),
    ("period", "pause", "domain", "question", "question_end"),
    ("inspect", "entity_type", "pause", "question_end"),
)
UPLOAD_MARKERS = {
    "sum": "totals", "daily_mean": "average", "daily_min": "extreme", "daily_max": "extreme",
    "share": "share", "ranking": "rank", "yoy": "compare", "mom": "compare", "null": "missing",
    "date_range": "period", "weekend": "weekend", "multi_filter": "condition", "followup": "reference",
}


def synthetic_cards(source):
    plan = Plan.model_json_schema()
    plan_fields = set(plan["properties"])
    if not {"measures", "share", "filters", "time", "order", "group_by"} <= plan_fields:
        raise ValueError("Plan v1 capabilities changed")
    for intent in sorted(set(source.read) & DECISION_SCENES.keys()):
        actions = ["select", "refuse"]
        if intent in REQUIRED_SLOT:
            actions.append("clarify")
        if intent in PAGINATED:
            actions.append("continue")
        for action in actions:
            yield from variants("decision", action, "reference" if action == "continue" else "domain",
                                intent=intent, description=source.table[intent]["description"])
    for family in POSITIVE:
        yield from variants("upload", family, UPLOAD_MARKERS[family])
    for family, reasons in NEGATIVE.items():
        for reason in reasons:
            yield from variants("upload", family, "question", reason=reason)


def variants(kind, family, marker, **binding):
    for occasion, form in product(OCCASIONS, FORMS):
        structure = [*form[:-1], marker, form[-1]]
        card = {"source": "synthetic", "kind": kind, "family": family, "occasion": occasion,
                "structure": structure, **binding}
        yield {"id": digest(card), **card}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("real_cards", type=Path)
    parser.add_argument("out", type=Path)
    args = parser.parse_args()
    if args.out.resolve().is_relative_to(ROOT) or args.out.resolve() == args.real_cards.resolve():
        parser.error("Write a new combined scenario file outside Git")
    cards = [dict(card, source="real") for card in read_jsonl(args.real_cards)]
    cards.extend(synthetic_cards(DecisionCases()))
    if len({card["id"] for card in cards}) != len(cards):
        raise ValueError("Scenario card IDs must be unique")
    atomic_jsonl(args.out, cards)


if __name__ == "__main__":
    main()
