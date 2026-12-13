"""Review staged samples. --list stdout is reviewer-only. Never log or redirect it.
Set SMARTBI_PG_DSN to override the app database environment.
Exit codes: 0 success, 1 operation failed, 2 measurement failed, 3 invalid usage.
All-factory --stats emits one factory at a time. If consent is withdrawn mid-run,
exit 2 can leave partial results on stdout. Discard them and retry.
"""
import argparse
import asyncio
import json
import logging
import os
from pathlib import Path
import re
import sys
from uuid import UUID

for root in (Path(__file__).resolve().parents[1], Path(__file__).resolve().parents[1] / "smartbi"):
    if str(root) not in sys.path:
        sys.path.insert(0, str(root))

logger = logging.getLogger("student_review")

_LIST = """
    SELECT sample_id, created_at, expires_at, input_text, student_output
    FROM smart_bi_student_candidates
    WHERE factory_id=$1 AND expires_at > now()
    ORDER BY created_at, sample_id LIMIT $2
"""
_STATS = """
    SELECT count(*) AS live, count(r.sample_id) AS reviewed,
           count(*) FILTER (WHERE r.sample_id IS NULL) AS unreviewed,
           count(*) FILTER (WHERE r.sample_id IS NULL AND
                            c.created_at < now() - interval '6 days') AS older_than_6d
    FROM smart_bi_student_candidates c
    LEFT JOIN smart_bi_student_reviews r
      ON r.factory_id=c.factory_id AND r.sample_id=c.sample_id AND r.reason='approved'
    WHERE c.factory_id=$1 AND c.expires_at > now()
"""
_DELETE = """
    DELETE FROM smart_bi_student_candidates
    WHERE factory_id=$1 AND sample_id=$2 AND expires_at > now()
"""
_AUDIT = """
    INSERT INTO smart_bi_student_reviews(factory_id, sample_id, reviewed_by, reason)
    VALUES ($1, $2, $3, $4)
    RETURNING factory_id, sample_id, reviewed_by, reason, reviewed_at
"""


class OperationFailed(Exception):
    pass


class MeasurementFailed(Exception):
    pass


async def _review(conn, factory, args):
    sample = args.reject or args.approve
    # Serialize decisions for this UUID without granting UPDATE on candidate text.
    await conn.execute("SELECT pg_advisory_xact_lock(hashtextextended($1, 0))", str(sample))
    if args.reject:
        if await conn.execute(_DELETE, factory, sample) != "DELETE 1":
            raise OperationFailed
    elif not await conn.fetchval("""
        SELECT 1 FROM smart_bi_student_candidates
        WHERE factory_id=$1 AND sample_id=$2 AND expires_at > now() LIMIT 1
    """, factory, sample):
        raise OperationFailed
    return await conn.fetchrow(_AUDIT, factory, sample, args.by, args.reason or "approved")


async def _factory(conn, factory, args):
    async with conn.transaction():
        await conn.execute("SELECT set_config('app.factory_id', $1, true)", factory)
        if not await conn.fetchval("""
            SELECT 1 FROM training_consent WHERE factory_id=$1
            AND consent_scope='shared_anon' AND withdrawn_at IS NULL FOR SHARE
        """, factory):
            raise MeasurementFailed
        if args.list:
            rows = await conn.fetch(_LIST, factory, args.limit)
        elif args.stats:
            counts = dict(await conn.fetchrow(_STATS, factory))
        else:
            try:
                audit = await _review(conn, factory, args)
            except Exception as exc:
                raise OperationFailed from exc

    # Emit only committed decisions. Keep reviewer text off the logging path.
    if args.list:
        for row in rows:
            print(json.dumps(dict(row), default=str, ensure_ascii=False))
    elif args.stats:
        print(json.dumps(dict(factory_id=factory, **counts)))
        if counts["older_than_6d"]:
            logger.warning("factory=%s unreviewed_older_than_6d=%d", factory, counts["older_than_6d"])
    else:
        logger.info("%s", json.dumps(dict(audit), default=str, ensure_ascii=False))


async def _pool(dsn):
    if dsn:
        import asyncpg
        return await asyncpg.create_pool(dsn, min_size=1, max_size=2)
    from smartbi.config import get_pg_pool
    return await get_pg_pool()


async def run(args):
    try:
        pool = await _pool(os.getenv("SMARTBI_PG_DSN"))
        if pool is None:
            raise MeasurementFailed
        try:
            async with pool.acquire() as conn:
                if args.factory:
                    await _factory(conn, args.factory, args)
                else:
                    factories = await conn.fetch("""
                        SELECT factory_id FROM training_consent
                        WHERE consent_scope='shared_anon' AND withdrawn_at IS NULL
                        ORDER BY factory_id
                    """)
                    if not factories:
                        raise MeasurementFailed
                    for row in factories:
                        await _factory(conn, row["factory_id"], args)
        finally:
            await pool.close()
    except OperationFailed:
        logger.error("Review failed. Check live sample, previous decisions and audit access.")
        return 1
    except Exception:
        # Driver errors can contain DSNs or row details.
        logger.error("Measurement failed. Check database access and shared_anon consent.")
        return 2
    return 0


class ReviewParser(argparse.ArgumentParser):
    def error(self, message):
        # argparse can echo credentials or pasted text in its error messages.
        self.print_usage(sys.stderr)
        self.exit(3, "Invalid review arguments. See --help.\n")


def main(argv=None):
    parser = ReviewParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--factory", type=str.strip)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--list", action="store_true")
    action.add_argument("--stats", action="store_true")
    action.add_argument("--reject", type=UUID)
    action.add_argument("--approve", type=UUID)
    parser.add_argument("--limit", type=int, help="list 1 to 200 rows (default 20)")
    parser.add_argument("--by", help="reviewer ID, 1-64 ASCII letters, digits, underscores or hyphens")
    parser.add_argument("--reason", choices=("name", "uncertain", "other"))
    args = parser.parse_args(argv)
    if not args.factory and (not args.stats or args.factory is not None):
        parser.error("--factory required except for all-factory --stats")
    if args.by is not None and not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", args.by):
        parser.error("invalid reviewer ID")
    if bool(args.reject or args.approve) != bool(args.by):
        parser.error("provide --by only and always for a decision")
    if bool(args.reject) != bool(args.reason):
        parser.error("--reason required only for --reject")
    if args.limit is not None and (not args.list or not 1 <= args.limit <= 200):
        parser.error("--limit requires --list and an integer from 1 to 200")
    args.limit = args.limit or 20
    return asyncio.run(run(args))


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    sys.exit(main())
