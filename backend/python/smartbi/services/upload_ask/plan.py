"""Versioned plan contract shared by all decision providers."""
from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field

Probability = Annotated[float, Field(ge=0, le=1, allow_inf_nan=False)]
Agg = Literal["sum", "mean", "min", "max", "count", "nunique", "ratio"]
Grain = Literal["day", "week", "month"]
Per = Literal["row", "day", "week", "month"]
Operator = Literal["eq", "ne", "in", "not_in", "gt", "ge", "lt", "le", "is_null", "not_null"]
Denominator = Literal["all_rows", "same_filters", "parent_group"]
Kind = Literal["scalar", "grouped", "ranking", "detail", "analysis"]


class Node(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True, populate_by_name=True)


class Evidence(Node):
    ent: tuple[str, ...] = ()


class Confidence(Node):
    # JSON decisions have no native probability.
    p: Probability | None = None


class Measure(Evidence, Confidence):
    id: str
    col: str
    agg: Agg
    per: Per = "row"
    num: tuple[str, ...] = ()
    den: tuple[str, ...] = ()


class Time(Evidence, Confidence):
    col: str


class Filter(Evidence, Confidence):
    col: str
    op: Operator
    quote: str = ""
    # An enumerated candidate selected for a partial literal; verified locally.
    candidate: str | None = None


class Group(Evidence):
    col: str | None = None
    grain: Grain | None = None


class Share(Evidence, Confidence):
    of: str
    denominator: Denominator
    base_col: str | None = None


class Order(Evidence):
    by: str
    dir: Literal["asc", "desc"]
    limit: int = Field(gt=0, strict=True)


class Rejected(Evidence):
    quote: str
    why: Literal["negated_alternative", "table_reference", "not_candidate"]


class Claim(Evidence):
    kind: Literal["threshold", "trend"]
    col: str


class Plan(Node):
    v: Literal[1] = 1
    kind: Kind = "scalar"
    measures: tuple[Measure, ...] = Field(min_length=1)
    time: Time | None = None
    filters: tuple[Filter, ...] = ()
    group_by: tuple[Group, ...] = ()
    share: Share | None = None
    order: Order | None = None
    rejected: tuple[Rejected, ...] = ()
    claims: tuple[Claim, ...] = ()
    ask: Confidence = Confidence()
    complete: Confidence = Confidence()
