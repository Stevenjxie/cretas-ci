import hashlib
import json
from pathlib import Path

import pytest

from food_kb.services import knowledge_retriever as kb


@pytest.mark.parametrize("doc_id", [42106, 42108])
def test_reviewed_versions_are_paired_with_their_document_id(doc_id):
    bodies = json.loads(Path(__file__).with_name("b042_new_bodies.json").read_text(encoding="utf-8"))
    body = bodies[str(doc_id)]
    params = ["existing"]
    sql = kb._public_regulation_predicate(params)
    pairs = set(zip(params[1], params[2]))
    digest = lambda value: hashlib.sha256(value.encode("utf-8")).hexdigest()
    old = {
        42106: "d55ac79ff266b9ce70ca0ed186cf28fa3a489224924f7aa20c44b8e6683bc737",
        42108: "de596565ff5e440f1d46ebeb075562357852d8619fdf67890d074d19b44583a8",
    }
    assert (doc_id, old[doc_id]) in pairs
    assert (doc_id, digest(body)) in pairs
    assert (doc_id, digest(body + "字")) not in pairs
    assert (42109, digest(body)) not in pairs
    assert (42108 if doc_id == 42106 else 42106, digest(body)) not in pairs
    assert "unnest($2::bigint[], $3::text[])" in sql
    assert "approved.doc_id = id" in sql
    assert "sha256(convert_to(content, 'UTF8'))" in sql
    assert "metadata->>'factory_id' IS NULL" in sql
    assert "subcategory IS NULL" in sql and "category = 'regulation'" in sql
