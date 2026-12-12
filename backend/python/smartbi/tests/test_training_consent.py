"""Unit tests for the training-consent foundation (data-sovereignty enforcement).

Covers:
  1. anonymize_for_shared — value bucketing of absolute ¥ + label pseudonymization
     + KEEPS %/ratios/shape intact (analytical meaning preserved).
  2. export shared-gating — synthetic ALWAYS in (unconditional); consented
     shared_anon real rows in (anonymized); none/private real rows EXCLUDED
     (default-deny).
  3. export private mode — consented 'private' → RAW; non-consented → refuse.
  4. migration version > frontier + table/policy present.

🔒 Default-deny + synthetic-always + analytical-meaning-preserved are asserted.
"""
from __future__ import annotations
import importlib.util
from smartbi.services.corpus_anonymize import (
    anonymize_for_shared,
    _bucket_amount,
    _bucket_amounts_in_text,
)
import pytest

from tests.distill_fixtures import issuer  # noqa: F401

import ast
import os
import re
import sys

TESTS_DIR = os.path.dirname(__file__)
PYTHON_ROOT = os.path.normpath(os.path.join(TESTS_DIR, "..", ".."))  # backend/python
if PYTHON_ROOT not in sys.path:
    sys.path.insert(0, PYTHON_ROOT)


# Import the export script as a module (path: backend/python/scripts).

_EXPORT_PATH = os.path.join(PYTHON_ROOT, "scripts", "export_distillation_dataset.py")
_spec = importlib.util.spec_from_file_location("export_distillation_dataset", _EXPORT_PATH)
export_mod = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(export_mod)


@pytest.fixture(autouse=True)
def _no_protected_products(monkeypatch):
    """The export reads the factories' lists (process-secret terms, people,
    customers) from the Cretas database; unit tests have none (tests about the
    rule set their own)."""
    async def _none_map(*_a, **_k):
        return {}
    monkeypatch.setattr(export_mod, "all_factory_lists", _none_map)


def _lists(names_by_factory):
    """{factory: [product name, ...]} -> {factory: FactoryLists}."""
    from smartbi.services.process_secret_names import lists_from_rows
    return {f: lists_from_rows([{"name": n} for n in names], ())
            for f, names in names_by_factory.items()}


# ===========================================================================
# 1. Anonymization: bucket absolute ¥, pseudonymize labels, KEEP %/shape
# ===========================================================================

class TestAnonymizeBucketing:
    def test_bucket_amount_ranges(self):
        assert _bucket_amount(500) == "¥1千以内"
        assert _bucket_amount(5_000) == "¥1千-1万"
        assert _bucket_amount(50_000) == "¥1-10万"
        assert _bucket_amount(300_000) == "¥10-50万"
        assert _bucket_amount(2_000_000) == "¥100-500万"
        assert _bucket_amount(200_000_000) == "¥1亿以上"

    def test_absolute_yuan_bucketed(self):
        txt = "本月营收¥1234567，成本¥456789。"
        out = _bucket_amounts_in_text(txt)
        # exact numbers gone, magnitude buckets present
        assert "1234567" not in out
        assert "456789" not in out
        assert "¥100-500万" in out  # 1,234,567
        assert "¥10-50万" in out    # 456,789

    def test_wan_unit_bucketed(self):
        txt = "毛利123.4万元"
        out = _bucket_amounts_in_text(txt)
        assert "123.4" not in out
        assert "¥100-500万" in out  # 123.4万 = 1,234,000

    def test_percent_and_ratio_preserved(self):
        """🔒 analytical SHAPE must survive: %/ratios are NOT bucketed."""
        txt = "毛利率为45.6%，环比增长12%，是去年的2.3倍。"
        out = _bucket_amounts_in_text(txt)
        assert "45.6%" in out
        assert "12%" in out
        assert "2.3倍" in out

    def test_bare_number_without_currency_not_bucketed(self):
        # "前5名" / "3个门店" are counts/ranks, not financial amounts → keep.
        txt = "前5名门店贡献了60%的销售额"
        out = _bucket_amounts_in_text(txt)
        assert "前5名" in out
        assert "60%" in out


class TestAnonymizePseudonymize:
    def test_store_dish_supplier_pseudonymized(self):
        in_txt = "和府捞面门店销量第一，麻辣香锅菜品最畅销，鲜丰水果供应商供货稳定。"
        out_txt = "建议和府捞面门店加大备货。"
        a_in, a_out = anonymize_for_shared(in_txt, out_txt, "restaurant")
        # tenant entity names gone
        assert "和府捞面" not in a_in
        assert "麻辣香锅" not in a_in
        assert "鲜丰水果" not in a_in
        # placeholders present
        assert re.search(r"门店[A-Z]", a_in)
        assert re.search(r"菜品[A-Z]", a_in)
        assert re.search(r"供应商[A-Z]", a_in)

    def test_consistent_mapping_within_sample(self):
        """Same entity name → same placeholder across input AND output."""
        in_txt = "甲乙丙门店表现最好"
        out_txt = "甲乙丙门店应继续投入"
        a_in, a_out = anonymize_for_shared(in_txt, out_txt, "restaurant")
        m_in = re.search(r"门店([A-Z])", a_in)
        m_out = re.search(r"门店([A-Z])", a_out)
        assert m_in and m_out
        assert m_in.group(1) == m_out.group(1)

    def test_shape_preserved_end_to_end(self):
        """🔒 Combined: names → placeholders, ¥ → buckets, %/ranking kept."""
        in_txt = "星巴克门店本月营收¥2500000，占比35%，排名第1。"
        out_txt = "星巴克门店环比增长18%。"
        a_in, a_out = anonymize_for_shared(in_txt, out_txt, "restaurant")
        assert "星巴克" not in a_in and "星巴克" not in a_out
        assert "2500000" not in a_in
        assert "¥100-500万" in a_in   # 2.5M bucketed
        assert "35%" in a_in          # ratio kept
        assert "第1" in a_in          # ranking kept
        assert "18%" in a_out         # trend kept


# ===========================================================================
# 2. Export shared-gating (rule 2026-10-24): synthetic in; real rows only if
#    captured under the rule; desensitized in; shared_anon anonymized in;
#    private / none raw out; process content out for everyone
# ===========================================================================

RULE = {"training_rule": "2026-10-24"}


@pytest.fixture
def signed_row(issuer):
    def make(*args, **kwargs):
        return issuer(_row(*args, **kwargs), "aliyun_batch")
    return make


def _row(factory_id, *, metadata=None, input_text="问题X", teacher_output="答案Y",
         business_type="factory", system_prompt=None, rule=True):
    """Real-tenant rows carry the capture-time rule tag unless rule=False."""
    real = factory_id and factory_id not in ("SEED_R", "SEED_F")
    if rule and real:
        metadata = {**RULE, **(metadata or {})}
    return {
        "id": 1,
        "source": "chat_qa",
        "business_type": business_type,
        "factory_id": factory_id,
        "task_type": "qa",
        "template_codes": None,
        "system_prompt": system_prompt,
        "input_text": input_text,
        "teacher_model": "qwen3-max",
        "teacher_output": teacher_output,
        "created_at": None,
        "metadata": metadata,
    }


class TestSharedGating:
    def test_synthetic_unconditional_by_sentinel_factory(self, signed_row):
        rows = [signed_row("SEED_R"), signed_row("SEED_F")]
        gated = export_mod.gate_shared_rows(rows, consent={})
        assert len(gated) == 2
        assert all(g["consent_class"] == "synthetic" for g in gated)
        # raw text untouched for synthetic
        assert all(g["input_text"] is None for g in gated)

    def test_metadata_never_makes_a_factoryless_row_synthetic(self, signed_row):
        # Only the sentinel factory id makes a row synthetic (2026-10-29 review):
        # metadata is caller-supplied, so a factory-less row tagged synthetic_seed /
        # seeded is still a real row — and a real row without a factory is never
        # exported (2026-10-29 option A: it cannot be matched against any factory's
        # lists, and the union of every factory's lists is no longer used).
        lists = _lists({"F001": ["秘制牛肉干"]})
        tagged = {"source_kind": "synthetic_seed", "seeded": True}
        rows = [
            signed_row(None, metadata=tagged),                                       # no rule tag -> out
            signed_row(None, metadata={**RULE, **tagged, "desensitized": True},
                 input_text="秘制牛肉干本月销量"),                                  # no factory -> out
            signed_row(None, metadata={**RULE, **tagged, "desensitized": True}),     # no factory -> out
            signed_row("SEED_R", input_text="秘制牛肉干本月销量"),  # protected even for seeds
            signed_row("SEED_R", input_text="普通牛肉干本月销量"),
        ]
        assert [export_mod._is_synthetic(r) for r in rows] == [False, False, False, True, True]
        gated = export_mod.gate_shared_rows(rows, consent={}, factory_lists=lists)
        assert [(g["row"]["factory_id"], g["consent_class"]) for g in gated] == [("SEED_R", "synthetic")]
        assert gated[0]["row"]["input_text"] == "普通牛肉干本月销量"

    def test_real_tenant_row_is_never_synthetic_by_metadata(self, signed_row):
        # metadata is caller-supplied; a row tagged with a real tenant stays that
        # tenant's data and needs that tenant's consent (2026-10-22).
        rows = [signed_row("F001", metadata={"source_kind": "synthetic_seed"}),
                signed_row("F001", metadata={"seeded": True})]
        assert export_mod.gate_shared_rows(rows, consent={}) == []

    def test_real_none_excluded_default_deny(self, signed_row):
        rows = [signed_row("F001")]  # no metadata, real tenant
        gated = export_mod.gate_shared_rows(rows, consent={})  # absent → 'none'
        assert gated == []  # default-deny

    def test_real_private_excluded_from_shared(self, signed_row):
        rows = [signed_row("F001")]
        gated = export_mod.gate_shared_rows(rows, consent={"F001": "private"})
        assert gated == []  # private does NOT go into shared export

    def test_real_shared_anon_included_and_anonymized(self, signed_row):
        rows = [signed_row("F001",
                     input_text="星巴克门店营收¥2500000，占比35%",
                     teacher_output="星巴克门店环比增长18%")]
        gated = export_mod.gate_shared_rows(rows, consent={"F001": "shared_anon"})
        assert len(gated) == 1
        item = gated[0]
        assert item["consent_class"] == "shared_anon"
        # anonymized text present (not None) + transformed
        assert item["input_text"] is not None
        assert "星巴克" not in item["input_text"]
        assert "2500000" not in item["input_text"]
        # numbers masked in shared exports too (Steve 2026-10-24)
        assert item["input_text"] == "门店A营收¥<数值>，占比<数值>%"
        assert item["teacher_output"] == "门店A环比增长<数值>%"

    def test_desensitized_row_of_unauthorized_factory_is_included(self, signed_row):
        rows = [signed_row("F001", metadata={"desensitized": True}, input_text="门店A营收¥10-50万")]
        gated = export_mod.gate_shared_rows(rows, consent={})
        assert [g["consent_class"] for g in gated] == ["desensitized"]

    def test_row_captured_before_the_rule_is_excluded_even_when_authorized(self, signed_row):
        rows = [signed_row("F001", rule=False), signed_row("F002", rule=False, metadata={"desensitized": True})]
        assert export_mod.gate_shared_rows(rows, consent={"F001": "shared_anon"}) == []

    def test_process_content_is_excluded_even_for_shared_anon(self, signed_row):
        # a process word WITH a value (2026-10-29 option A) is out for every factory
        rows = [signed_row("F001", input_text="产品配方表如下：盐 3%、糖 5%", teacher_output="已读取"),
                signed_row("F001", input_text="怎么提升出成率", teacher_output="把腌制时间延长到 24 小时"),
                signed_row("F002", metadata={"desensitized": True}, input_text="返工 3 次是什么原因")]
        assert export_mod.gate_shared_rows(rows, consent={"F001": "shared_anon"}) == []
        # control: the same words without a value are not blocked
        words_only = [signed_row("F002", metadata={"desensitized": True}, input_text="为什么返工多")]
        assert len(export_mod.gate_shared_rows(words_only, consent={})) == 1

    def test_mixed_population(self, signed_row):
        rows = [
            signed_row("SEED_R"),                                    # synthetic → in
            signed_row(None, metadata={"seeded": True}),             # metadata ≠ synthetic, no rule tag → out
            signed_row("F005", metadata={"seeded": True}),           # real tenant, no consent → out
            signed_row("F002"),                                      # none → out
            signed_row("F003"),                                      # private → out
            signed_row("F004"),                                      # shared_anon → in
            signed_row("F006", metadata={"desensitized": True}),     # desensitized → in
            signed_row("F007", rule=False),                          # pre-rule row → out
        ]
        consent = {"F002": "none", "F003": "private", "F004": "shared_anon", "F007": "shared_anon"}
        gated = export_mod.gate_shared_rows(rows, consent)
        classes = sorted(g["consent_class"] for g in gated)
        assert classes == ["desensitized", "shared_anon", "synthetic"]
        assert len(gated) == 3


# ===========================================================================
# 3. Private export mode: consented private → raw; non-consented → refuse
# ===========================================================================

class _FakeConn:
    def __init__(self, consent_rows, sample_rows):
        self._consent = consent_rows
        self._samples = sample_rows

    async def fetch(self, sql, *args):
        if "training_consent" in sql:
            return self._consent
        return self._samples

    async def __aenter__(self):
        return self

    async def __aexit__(self, *a):
        return False


class _FakePool:
    def __init__(self, conn):
        self._conn = conn

    def acquire(self):
        return self._conn


class _Args:
    def __init__(self, **kw):
        self.out = kw.get("out", os.path.join(TESTS_DIR, "_tmp_consent_out"))
        self.source = None
        self.business_type = None
        self.min_quality = None
        self.factory = kw["factory"]


@pytest.mark.asyncio
async def test_private_export_refused_without_consent(tmp_path, caplog):
    conn = _FakeConn(consent_rows=[], sample_rows=[])  # no consent for F001
    pool = _FakePool(conn)
    args = _Args(factory="F001", out=str(tmp_path))
    import logging
    with caplog.at_level(logging.ERROR):
        await export_mod._export_private(args, pool)
    assert any("REFUSED" in r.message for r in caplog.records)
    # no file written
    assert not os.path.exists(os.path.join(str(tmp_path), "dataset_private_F001.jsonl"))


@pytest.mark.asyncio
async def test_private_export_raw_when_consented(tmp_path, signed_row):
    consent = [{"factory_id": "F001", "consent_scope": "private"}]
    samples = [signed_row("F001", input_text="星巴克门店营收¥2500000",
                    teacher_output="保持增长")]
    conn = _FakeConn(consent_rows=consent, sample_rows=samples)
    pool = _FakePool(conn)
    args = _Args(factory="F001", out=str(tmp_path))
    await export_mod._export_private(args, pool)
    path = os.path.join(str(tmp_path), "dataset_private_F001.jsonl")
    assert os.path.exists(path)
    content = open(path, encoding="utf-8").read()
    # RAW — tenant's exact values preserved (NOT anonymized) for private model
    assert "星巴克" in content
    assert "2500000" in content
    assert '"consent_class": "private"' in content


@pytest.mark.asyncio
async def test_private_export_skips_process_content_and_pre_rule_rows(tmp_path, signed_row):
    consent = [{"factory_id": "F001", "consent_scope": "private"}]
    samples = [signed_row("F001", input_text="本月营收多少", teacher_output="128 万"),
               signed_row("F001", input_text="产品配方表如下：盐 3%", teacher_output="已读取"),
               signed_row("F001", input_text="上月库存", teacher_output="350 箱", rule=False)]
    conn = _FakeConn(consent_rows=consent, sample_rows=samples)
    await export_mod._export_private(_Args(factory="F001", out=str(tmp_path)), _FakePool(conn))
    lines = open(os.path.join(str(tmp_path), "dataset_private_F001.jsonl"), encoding="utf-8").read().splitlines()
    assert len(lines) == 1 and "本月营收多少" in lines[0]


@pytest.mark.asyncio
async def test_private_export_refused_when_shared_anon_only(tmp_path, caplog, signed_row):
    # shared_anon is NOT private → private raw export must refuse
    consent = [{"factory_id": "F001", "consent_scope": "shared_anon"}]
    conn = _FakeConn(consent_rows=consent, sample_rows=[signed_row("F001")])
    pool = _FakePool(conn)
    args = _Args(factory="F001", out=str(tmp_path))
    import logging
    with caplog.at_level(logging.ERROR):
        await export_mod._export_private(args, pool)
    assert any("REFUSED" in r.message for r in caplog.records)
    assert not os.path.exists(os.path.join(str(tmp_path), "dataset_private_F001.jsonl"))


# ===========================================================================
# 4. Migration: version > frontier + table/policy present
# ===========================================================================

class TestMigration:
    MIGRATIONS_DIR = os.path.join(PYTHON_ROOT, "smartbi", "database", "migrations")

    def _frontier(self):
        versions = []
        for fn in os.listdir(self.MIGRATIONS_DIR):
            m = re.match(r"V(\d{8})_(\d{2})__", fn)
            if m:
                versions.append((m.group(1), m.group(2)))
        return max(versions)

    def test_migration_defines_table_and_policy(self):
        target = os.path.join(self.MIGRATIONS_DIR, "V20261001_01__training_consent.sql")
        sql = open(target, encoding="utf-8").read()
        assert "CREATE TABLE IF NOT EXISTS training_consent" in sql
        assert "consent_scope" in sql
        assert "DEFAULT 'none'" in sql  # default-deny baked into schema
        assert "'private'" in sql and "'shared_anon'" in sql
        assert "GRANT" in sql and "smartbi_user" in sql


# ===========================================================================
# 5. Scripts parse OK
# ===========================================================================

class TestParse:
    def test_all_scripts_parse(self):
        for rel in (
            os.path.join("scripts", "export_distillation_dataset.py"),
            os.path.join("smartbi", "services", "corpus_anonymize.py"),
            os.path.join("scripts", "set_training_consent.py"),
        ):
            p = os.path.join(PYTHON_ROOT, rel)
            ast.parse(open(p, encoding="utf-8").read())


def test_customer_names_are_pseudonymized_but_generic_customer_words_kept():
    from smartbi.services.corpus_anonymize import anonymize_for_shared

    a_in, a_out = anonymize_for_shared("张记食品客户本月回款 ¥250000", "客户：张记食品 欠款；大客户占比 35%")
    assert "张记" not in a_in and "张记" not in a_out
    assert "客户A" in a_in and "客户A" in a_out          # same customer, same placeholder
    assert "大客户占比 35%" in a_out                      # generic word untouched


def test_withdrawn_factory_is_excluded_from_shared_export(signed_row):
    rows = [signed_row("F001", metadata={"desensitized": True}),
            signed_row("F002", metadata={"desensitized": True})]
    gated = export_mod.gate_shared_rows(rows, consent={"F001": "withdrawn"})
    assert [g["row"]["factory_id"] for g in gated] == ["F002"]


def test_effective_scope_sql_reads_withdrawal():
    from smartbi.services import training_consent as tc

    assert "WHEN withdrawn_at IS NOT NULL THEN 'withdrawn'" in tc.SELECT_SCOPE_SQL
    assert "WHEN withdrawn_at IS NOT NULL THEN 'withdrawn'" in tc.SELECT_ALL_SQL
    assert tc.normalize_scope("withdrawn") == "withdrawn"
    assert tc.desensitize_utterance("withdrawn", "库存多少", directory=()) == (False, None)


def test_registration_requires_a_contract_and_withdraw_is_exclusive():
    import pytest as _pytest
    from scripts import set_training_consent as cli

    cli.validate("private", "HT-2026-001", False)
    cli.validate("none", None, False)
    cli.validate(None, None, True)
    for args in [("private", None, False), ("shared_anon", "  ", False),
                 ("none", None, True), (None, None, False)]:
        with _pytest.raises(ValueError):
            cli.validate(*args)


def test_migration_enforces_contract_and_adds_withdrawal_columns():
    mig = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "database",
                       "migrations", "V20261101_17__training_consent_contract_and_withdrawal.sql")
    sql = open(mig, encoding="utf-8").read()
    for col in ("contract_no", "withdrawn_at", "withdrawn_by", "withdrawal_note"):
        assert f"ADD COLUMN IF NOT EXISTS {col}" in sql
    assert "CHECK (consent_scope = 'none' OR (contract_no IS NOT NULL" in sql


def test_rows_naming_a_process_secret_product_are_not_exported(signed_row):
    lists = _lists({"F001": ["秘制牛肉干"]})
    rows = [signed_row("F001", metadata={"desensitized": True}, input_text="秘制牛肉干本月销量"),
            signed_row("F001", metadata={"desensitized": True}, input_text="普通牛肉干本月销量"),
            signed_row("F002", metadata={"desensitized": True}, input_text="秘制牛肉干本月销量")]
    gated = export_mod.gate_shared_rows(rows, consent={}, factory_lists=lists)
    # the shared set crosses factories: F001's protected product is out of F002's rows too
    assert [(g["row"]["factory_id"], g["row"]["input_text"]) for g in gated] == [
        ("F001", "普通牛肉干本月销量")]
