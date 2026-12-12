"""Fictional offline issuer. Keys exist only for one test."""
import hashlib
import hmac
import json
import secrets

import pytest

PAIR = "aliyun_c/qwen-fiction"


@pytest.fixture
def issuer(monkeypatch):
    registry = {}

    def sign(row, kind="human_reviewer", *, mutate=None):
        row = dict(row)
        factory = row.setdefault("factory_id", "F_TEST")
        if factory not in registry:
            registry[factory] = dict(key=secrets.token_hex(32), aliyun_batch=[PAIR],
                                     aliyun_decision=[PAIR])
            monkeypatch.setenv("DISTILL_TRUST_JSON", json.dumps(registry))
        receipt = dict(kind=kind, factory_id=factory, sample_id="sample-a", event_id="event-a",
                       version="v1", ancestors=[])
        row.setdefault("teacher_model", None)
        if kind.startswith("human"):
            receipt.update(role=kind, independent=True)
        elif kind.startswith("business"):
            receipt.update(deterministic=True, readback=True, final=True)
        elif kind.startswith("aliyun"):
            row["teacher_model"] = PAIR
            receipt.update(provider="aliyun", pair=PAIR, enabled=True, production_sku=False,
                           quota_reserved=True, quota_conflict=False, independent=True, batch_id="batch-a")
        meta = row["metadata"] = dict(row.get("metadata") or {}, teacher_provenance=kind, receipt=receipt,
                                      consent="active", process="clear", upload="clear", split="train",
                                      eval_frozen=False, near_duplicate=False)
        if mutate:
            mutate(row, meta, receipt)
        payload = json.dumps(row, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode()
        meta["signature"] = hmac.new(bytes.fromhex(registry[factory]["key"]), b"distill-v1\0" + payload,
                                     hashlib.sha256).hexdigest()
        return row

    return sign
