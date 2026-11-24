"""Decode the proposer transport's candidate into the shared plan contract."""
from pydantic import ValidationError

from .plan import Plan


def assemble(payload):
    try:
        return Plan.model_validate(payload)
    except ValidationError:
        return None
