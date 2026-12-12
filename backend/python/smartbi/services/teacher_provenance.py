"""Offline provenance boundary. The legacy classifier is diagnostic only.

DISTILL_TRUST_JSON is supplied out of band, indexed by factory. Each entry
has a hex HMAC key and exact approved batch/decision model lists. No defaults.
A trusted issuer attests eligibility and lineage over the entire canonical row.
Only deterministic projections of verified rows may be sealed again locally.
"""
from __future__ import annotations

import hashlib
import hmac
import html
import json
import os
import re
import unicodedata
from datetime import datetime
from typing import Any, Dict, Mapping
from urllib.parse import unquote

ANTHROPIC = "anthropic"
OTHER = "other"
UNKNOWN = "unknown"

_ANTHROPIC_MARKERS = ("claude", "anthropic", "fable", "opus", "sonnet", "haiku")
_EVAL_ONLY = "openai_codex_eval_only"
_DENIED_MODEL_MARKER = "qwen38flash"  # Match even versioned and separator-normalized aliases.

# Named non-Anthropic model families (lower-case prefixes) plus "no model" outputs.
_OTHER_PREFIXES = (
    "qwen", "glm", "zhipu", "chatglm", "deepseek", "gpt", "o1", "o3", "o4",
    "kimi", "moonshot", "doubao", "ernie", "hunyuan", "llama", "gemma", "mistral",
)
_NO_MODEL = frozenset({"deterministic-template"})


def _metadata(row: Mapping[str, Any]) -> Dict[str, Any]:
    meta = row.get("metadata")
    if isinstance(meta, str):
        try:
            meta = strict_json(meta)
        except (ValueError, TypeError):
            meta = None
    return meta if isinstance(meta, dict) else {}


def teacher_provenance(row: Mapping[str, Any]) -> str:
    model = str(row.get("teacher_model") or "").strip().lower()
    if has_forbidden_trace(row):
        return ANTHROPIC
    # capture sites now record the router's "account/model" (e.g. "aliyun_a/qwen3-max")
    model_name = model.split("/", 1)[1] if "/" in model else model
    if model in _NO_MODEL or model_name.startswith(_OTHER_PREFIXES):
        return OTHER
    return UNKNOWN


def is_anthropic_teacher(row: Mapping[str, Any]) -> bool:
    return teacher_provenance(row) == ANTHROPIC


def strict_json(raw):
    def unique(items):
        obj = dict(items)
        if len(obj) != len(items):
            raise ValueError("duplicate JSON key")
        return obj
    return json.loads(raw, object_pairs_hook=unique)


# Skeleton for common lookalikes in provider and model names.
_CONFUSABLES = str.maketrans({
    c: latin for latin, variants in {
        "a": "аαɑɐ", "b": "вβ", "c": "с", "d": "ԁ", "e": "еε", "f": "ϝ",
        "h": "нһη", "i": "іιı", "k": "кκ", "l": "ӏł", "n": "пν", "o": "оοøօ",
        "p": "рρ", "r": "г", "s": "ѕ", "t": "тτ", "u": "υսᴜ",
    }.items() for c in variants
})
_IDENTIFIER_KEYS = {"model", "teachermodel", "genmodel", "teacherset", "provider", "pair",
                    "teachers", "generatorplan", "labelsource"}
# Only join visible separators within the name Claude. Joining arbitrary
# prose would turn "of able" into a Fable hit.
_CLAUDE = r"[\s._-]*".join("claude")
_SPLIT_CLAUDE = re.compile(rf"(?<![a-z]){_CLAUDE}|{_CLAUDE}(?![a-z])")
_WORD = re.compile("[a-z]+")


def _trace_in_text(text):
    if _SPLIT_CLAUDE.search(text):
        return True
    for word in _WORD.findall(text):
        if word != "octopus" and (word.startswith(_ANTHROPIC_MARKERS) or word.endswith(_ANTHROPIC_MARKERS)):
            return True
    return False


def _skeleton(value):
    # NFKC would otherwise turn lunate sigma into ordinary sigma.
    for _ in range(8):
        decoded = html.unescape(unquote(value)).replace("ϲ", "c").replace("Ϲ", "C")
        decoded = unicodedata.normalize("NFKC", decoded)
        decoded = re.sub(r"\\u([0-9a-fA-F]{4})", lambda m: chr(int(m[1], 16)), decoded)
        if decoded == value:
            break
        value = decoded
    else:
        raise ValueError("too many encoding layers")
    text = unicodedata.normalize("NFD", value.casefold()).translate(_CONFUSABLES)
    return "".join(c for c in text if c not in "\u115f\u1160\u3164\uffa0\u0640\u2800"
                   and unicodedata.category(c) not in {"Cf", "Mn", "Me", "Mc"})


def _normalized(value):
    return "".join(c for c in _skeleton(value) if c.isalnum())


_UNTRUSTED_FIELDS = {
    "teacherprovider", "provider", "llmprovider", "account", "judge", "ancestors",
    "labelsource", "studentmodel", "studentoutput", "uploadid", "uploadname",
    "filename", "selflabel", "upstream", "lineage", "teacherprovenance",
    "withdrawn", "revoked", "evalfrozen", "nearduplicate", "secrecyrejected", "secrecyrecheck",
}


def _walk(value, depth=0, *, check_fields=False):
    if depth > 48:
        raise ValueError("nested provenance too deep")
    if isinstance(value, dict):
        for k, v in value.items():
            field = _normalized(k) if isinstance(k, str) else None
            if (check_fields and field in {"model", "teacherset", "genmodel", "source"}
                    and isinstance(v, str) and _normalized(v).startswith(("student", "selflabel", "unknown", "other"))):
                raise ValueError("untrusted teacher")
            if check_fields and field in _UNTRUSTED_FIELDS:
                raise ValueError("unexpected provenance field")
            # Keep the stricter historical check on explicit model identifiers.
            if field in _IDENTIFIER_KEYS and isinstance(v, str):
                identifier = _normalized(v)
                yield from (m for m in _ANTHROPIC_MARKERS if m in identifier)
            yield from _walk(k, depth + 1, check_fields=check_fields)
            yield from _walk(v, depth + 1, check_fields=check_fields)
    elif isinstance(value, (bytes, bytearray)):
        yield from _walk(value.decode("utf-8"), depth + 1, check_fields=check_fields)
    elif isinstance(value, (list, tuple, set, frozenset)):
        for item in value:
            yield from _walk(item, depth + 1, check_fields=check_fields)
    elif isinstance(value, str):
        yield _skeleton(value)
        raw = value.strip()
        if raw.startswith(("{", "[", '"')):
            try:
                parsed = strict_json(raw)
            except json.JSONDecodeError:
                return  # Brackets and quotes can also start plain prose.
            except ValueError:
                if check_fields:
                    raise
                # Inspect even overwritten values without miscounting duplicates as Claude labels.
                parsed = json.loads(raw, object_pairs_hook=list)
            yield from _walk(parsed, depth + 1, check_fields=check_fields)


def has_forbidden_trace(value):
    try:
        return any(_trace_in_text(token) for token in _walk(value))
    except (ValueError, RecursionError):
        return True


HUMAN = {"human_steve", "human_reviewer"}
CLOUD = {"aliyun_batch", "aliyun_decision"}
SUPERVISED = HUMAN | CLOUD | {"business_edit", "business_confirm"}
# Cancel and votes are feedback only. No feedback outlet in this slice.
_POLICY = {"consent": "active", "process": "clear", "upload": "clear",
           "split": "train", "eval_frozen": False, "near_duplicate": False}


def _trust(factory):
    return strict_json(os.environ.get("DISTILL_TRUST_JSON", "{}"))[factory]


def _signature(row, trust):
    key = bytes.fromhex(trust["key"])
    if len(key) < 32:
        raise ValueError("invalid trust configuration")
    meta = dict(_metadata(row))
    meta.pop("signature", None)
    body = dict(row, metadata=meta)
    if isinstance(body.get("created_at"), datetime):
        body["created_at"] = body["created_at"].isoformat()
    payload = json.dumps(body, ensure_ascii=False, sort_keys=True, separators=(",", ":"),
                         allow_nan=False).encode("utf-8")
    return hmac.new(key, b"distill-v1\0" + payload, hashlib.sha256).hexdigest()


def _valid_source(row, meta, proof, trust):
    kind = proof["kind"]
    if kind not in SUPERVISED or meta.get("teacher_provenance") != kind:
        return False
    if not all(isinstance(proof[k], str) and proof[k].strip()
               for k in ("sample_id", "event_id", "version")):
        return False
    if proof["ancestors"] != []:  # slice 0 accepts independently issued roots only
        return False
    model = row.get("teacher_model")
    if kind in HUMAN:
        return model is None and proof["role"] == kind and proof["independent"] is True
    if kind.startswith("business_"):
        return (model is None and proof["deterministic"] is True and proof["readback"] is True
                and proof["final"] is True)
    if (teacher_provenance(row) != OTHER or proof["provider"] != "aliyun"
            or model != proof["pair"] or not isinstance(trust[kind], list)
            or model not in trust[kind] or not model.startswith(("aliyun_a/", "aliyun_c/"))
            or _DENIED_MODEL_MARKER in _normalized(model)):
        return False
    if kind == "aliyun_decision":
        return (row.get("task_type") == "decision" and "utterance" in row and "messages" not in row
                and proof["task"] == row["task_type"] and proof["options_version"]
                and proof["options"] == row["candidates"] and bool(row["candidates"])
                and proof["probabilities"] == row["teacher_probs"] and bool(row["teacher_probs"])
                and proof["choice"] == row["intent"])
    return (proof["enabled"] is True and proof["production_sku"] is False
            and proof["quota_reserved"] is True and proof["quota_conflict"] is False
            and proof["independent"] is True and bool(proof["batch_id"]))


def verified_teacher(row, *, factory=None, text_export=False):
    """Fail closed before splitting, projecting or consuming a training row."""
    try:
        if not isinstance(row, dict) or has_forbidden_trace(row):
            return False
        meta = _metadata(row)
        proof = meta["receipt"]
        tenant = row["factory_id"]
        if not isinstance(tenant, str) or not tenant.strip() or tenant != proof["factory_id"]:
            return False
        if factory is not None and tenant != factory:
            return False
        if text_export and proof["kind"] == "aliyun_decision":
            return False
        if row.get("batch") == "v2-adjudicated":
            return False
        if any(type(meta.get(k)) is not type(v) or meta[k] != v for k, v in _POLICY.items()):
            return False
        # No second source of truth, including serialized/nested aliases.
        extra = {k: v for k, v in row.items() if k != "metadata"}
        extra["metadata"] = {k: v for k, v in meta.items()
                             if k not in {*_POLICY, "receipt", "teacher_provenance"}}
        extra["receipt"] = {k: v for k, v in proof.items()
                            if k != "ancestors" and not (k == "provider" and proof["kind"] in CLOUD)}
        # Eval keys can accompany an otherwise valid signed teacher. Check
        # nested provenance and receipt.kind independently of SUPERVISED.
        if any(token.strip() == _EVAL_ONLY for token in _walk(extra, check_fields=True)):
            return False
        trust = _trust(tenant)
        return (_valid_source(row, meta, proof, trust) is True
                and hmac.compare_digest(meta["signature"], _signature(row, trust)))
    except (KeyError, TypeError, ValueError, AttributeError, RecursionError):
        return False


def verified_projection(parent, projected):
    """Bind a deterministic export to its verified parent, never raw student output."""
    if not verified_teacher(parent):
        raise ValueError("unverified teacher input")
    meta = dict(_metadata(parent))
    if "messages" in projected:
        # Never copy arbitrary capture metadata into a cross-tenant artifact.
        meta = {k: meta[k] for k in (*_POLICY, "teacher_provenance", "receipt", "signature")}
        allowed = {"kind", "sample_id", "event_id", "factory_id", "version", "ancestors",
                   "role", "independent", "deterministic", "readback", "final", "provider",
                   "pair", "enabled", "production_sku", "quota_reserved", "quota_conflict", "batch_id"}
        meta["receipt"] = {k: v for k, v in meta["receipt"].items() if k in allowed}
    meta["parent_digest"] = meta.pop("signature")
    result = dict(projected, metadata=meta, factory_id=parent["factory_id"],
                  teacher_model=parent.get("teacher_model"))
    meta["signature"] = _signature(result, _trust(result["factory_id"]))
    if not verified_teacher(result):
        raise ValueError("invalid teacher projection")
    return result
