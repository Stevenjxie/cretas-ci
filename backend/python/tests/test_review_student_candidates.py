"""Exercise the CLI against disposable PostgreSQL, with and without FORCE RLS."""
from datetime import datetime
import json
import logging
import os
from pathlib import Path
from types import SimpleNamespace
from urllib.parse import urlparse
from uuid import uuid4

import psycopg2
import pytest

from scripts import review_student_candidates as cli

DB = Path(__file__).parents[1] / "smartbi/database"
REVIEW = DB / "migrations/V20261213_02__smart_bi_student_reviews.sql"


@pytest.fixture
def db(monkeypatch):
    dsn = os.getenv("SMARTBI_PG_DSN")
    if not dsn:
        pytest.skip("requires disposable test PostgreSQL")
    url = urlparse(dsn)
    assert url.hostname in ("localhost", "127.0.0.1") and url.path.endswith("_test") and not url.query
    schema = "review_" + uuid4().hex
    conn = psycopg2.connect(dsn)
    conn.autocommit = True
    cur = conn.cursor()
    cur.execute("SELECT rolsuper OR rolbypassrls FROM pg_roles WHERE rolname = current_user")
    if cur.fetchone() != (True,):
        conn.close()
        pytest.fail("SMARTBI_PG_DSN must use a superuser or BYPASSRLS role for admin controls")
    cur.execute(f"CREATE SCHEMA {schema}; SET search_path TO {schema}")
    try:
        cur.execute(f"""
            DO $$ BEGIN CREATE ROLE smartbi_user; EXCEPTION WHEN duplicate_object THEN NULL; END $$;
            GRANT USAGE ON SCHEMA {schema} TO smartbi_user;
            CREATE TABLE training_consent(factory_id text PRIMARY KEY, consent_scope text, withdrawn_at timestamp);
            GRANT SELECT, UPDATE ON training_consent TO smartbi_user;
            INSERT INTO training_consent VALUES ('F006','shared_anon',NULL),('F007','shared_anon',NULL),
                ('F008','private',NULL),('F009','shared_anon',now());
        """)
        for migration in (DB / "migrations/V20261213_01__smart_bi_student_candidates.sql", REVIEW, REVIEW):
            cur.execute(migration.read_text(encoding="utf8"))

        def seed(factory, age):
            cur.execute("""
                INSERT INTO smart_bi_student_candidates
                (factory_id, turn_digest, input_digest, training_rule, input_text, student_output,
                 student_served_by, created_at, expires_at)
                VALUES (%s, gen_random_uuid()::text::bytea, 'x', 'test', 'input-marker', 'output-marker',
                        'fixture', now() - %s * interval '1 hour', now() + (168-%s) * interval '1 hour')
                RETURNING sample_id::text
            """, (factory, age, age))
            return cur.fetchone()[0]

        def call(*args, admin=False):
            target = dsn + "?search_path=" + schema + ("" if admin else "&role=smartbi_user")
            monkeypatch.setenv("SMARTBI_PG_DSN", target)
            return cli.main(list(args))

        yield SimpleNamespace(cur=cur, call=call, old=seed("F006", 150), fresh=seed("F006", 2),
                              expired=seed("F006", 180), other=seed("F007", 151))
    finally:
        cur.execute(f"DROP SCHEMA {schema} CASCADE")
        conn.close()


def reject(db, factory, admin=False):
    return db.call("--factory", factory, "--reject", db.old, "--by", "reviewer",
                   "--reason", "name", admin=admin)


@pytest.mark.parametrize("admin", [False, True])
def test_wrong_factory(db, admin):
    assert reject(db, "F007", admin) == 1
    db.cur.execute("SELECT count(*) FROM smart_bi_student_candidates WHERE sample_id=%s", (db.old,))
    assert db.cur.fetchone() == (1,)
    db.cur.execute("SELECT count(*) FROM smart_bi_student_reviews")
    assert db.cur.fetchone() == (0,)


def test_reject_and_audit(db, caplog):
    caplog.set_level(logging.INFO, logger=cli.logger.name)
    assert reject(db, "F006") == 0
    db.cur.execute("SELECT count(*) FROM smart_bi_student_candidates WHERE sample_id=%s", (db.old,))
    assert db.cur.fetchone() == (0,)
    db.cur.execute("SELECT * FROM smart_bi_student_reviews")
    assert [c.name for c in db.cur.description] == [
        "factory_id", "sample_id", "reviewed_by", "reason", "reviewed_at"]
    row, = db.cur.fetchall()
    assert row[:4] == ("F006", db.old, "reviewer", "name") and row[4]
    record, = [json.loads(r.message) for r in caplog.records if r.name == cli.logger.name]
    assert datetime.fromisoformat(record.pop("reviewed_at")) == row[4]
    assert record == {c.name: str(value) for c, value in zip(db.cur.description, row[:4])}
    assert reject(db, "F006") == 1


def test_audit_failure_rolls_back(db):
    db.cur.execute("REVOKE INSERT ON smart_bi_student_reviews FROM smartbi_user")
    assert reject(db, "F006") == 1
    db.cur.execute("SELECT count(*) FROM smart_bi_student_candidates WHERE sample_id=%s", (db.old,))
    assert db.cur.fetchone() == (1,)


@pytest.mark.parametrize("admin", [False, True])
def test_list(db, admin, capsys, caplog):
    caplog.set_level(logging.INFO)
    assert db.call("--factory", "F006", "--list", admin=admin) == 0
    rows = [json.loads(line) for line in capsys.readouterr().out.splitlines()]
    assert [r["sample_id"] for r in rows] == [db.old, db.fresh]
    assert set(rows[0]) == {"sample_id", "created_at", "expires_at", "input_text", "student_output"}
    assert rows[0]["input_text"] == "input-marker" and rows[0]["student_output"] == "output-marker"
    assert "marker" not in caplog.text
    assert db.call("--factory", "F006", "--list", "--limit", "1", admin=admin) == 0
    assert json.loads(capsys.readouterr().out)["sample_id"] == db.old


@pytest.mark.parametrize("admin", [False, True])
def test_stats_approve_then_reject(db, caplog, capsys, admin):
    assert db.call("--stats", admin=admin) == 0
    rows = [json.loads(line) for line in capsys.readouterr().out.splitlines()]
    assert rows == [dict(factory_id=f, live=n, unreviewed=n, reviewed=0, older_than_6d=1)
                    for f, n in (("F006", 2), ("F007", 1))]
    assert "factory=F006 unreviewed_older_than_6d=1" in caplog.text
    caplog.clear()
    for sample, rc in [(db.other, 1), (db.expired, 1), (db.old, 0), (db.old, 1)]:
        assert db.call("--factory", "F006", "--approve", sample, "--by", "reviewer", admin=admin) == rc
    assert db.call("--factory", "F006", "--stats", admin=admin) == 0
    assert json.loads(capsys.readouterr().out) == dict(
        factory_id="F006", live=2, reviewed=1, unreviewed=1, older_than_6d=0)
    assert "older_than_6d" not in caplog.text
    assert reject(db, "F006") == 0
    db.cur.execute("SELECT reason FROM smart_bi_student_reviews ORDER BY reason")
    assert db.cur.fetchall() == [("approved",), ("name",)]


@pytest.mark.parametrize("factory", ["F008", "F009", "missing"])
def test_consent_required(db, factory, capsys):
    assert db.call("--factory", "F006", "--list", "--limit", "200") == 0
    assert [json.loads(line)["sample_id"] for line in capsys.readouterr().out.splitlines()] == [db.old, db.fresh]
    assert reject(db, factory) == 2
    assert db.call("--factory", factory, "--list") == 2
    assert not capsys.readouterr().out


@pytest.mark.parametrize("options", [["--limit", "0"], ["--limit", "201"], ["--dsn", "secret-marker"]])
def test_usage_error(options, capsys):
    with pytest.raises(SystemExit) as exc:
        cli.main(["--factory", "F006", "--list", *options])
    assert exc.value.code == 3
    assert "secret-marker" not in capsys.readouterr().err


def test_reviewer_id(db, capsys):
    for invalid in ("a" * 65, "sample text", "a\nb", "样本"):
        with pytest.raises(SystemExit) as exc:
            db.call("--factory", "F006", "--approve", db.old, "--by", invalid)
        assert exc.value.code == 3
        assert invalid not in capsys.readouterr().err
        with pytest.raises(psycopg2.errors.CheckViolation) as violation:
            db.cur.execute("INSERT INTO smart_bi_student_reviews(factory_id,sample_id,reviewed_by,reason) "
                           "VALUES ('F006',%s,%s,'approved')", (db.old, invalid))
        assert violation.value.diag.constraint_name == "student_review_reviewer_id"
    assert db.call("--factory", "F006", "--approve", db.old, "--by", "A_1-" + "x" * 60) == 0


def test_connection_failure(monkeypatch):
    async def unavailable(dsn):
        raise ConnectionError

    monkeypatch.setattr(cli, "_pool", unavailable)
    assert cli.main(["--stats"]) == 2


def test_rollback(db):
    db.cur.execute((DB / "rollback/drop_smart_bi_student_reviews.sql").read_text(encoding="utf8"))
    db.cur.execute("SELECT to_regclass('smart_bi_student_reviews'), count(*) FROM smart_bi_student_candidates")
    assert db.cur.fetchone() == (None, 4)
