import asyncio
import os
import pathlib
import socket
import subprocess
import sys
import tempfile
import secrets

import asyncpg

bin_dir = pathlib.Path(r'C:\Program Files\PostgreSQL\17\bin')
root = pathlib.Path(__file__).resolve().parents[3]
python_dir = root / 'backend/python'


async def prepare(dsn, guard, data):
    conn = await asyncpg.connect(dsn.rsplit('/', 1)[0] + '/postgres')
    if pathlib.Path(await conn.fetchval('SHOW data_directory')).resolve() != data.resolve():
        await conn.close()
        raise RuntimeError('PostgreSQL data directory does not match the temporary instance')
    await conn.execute('CREATE DATABASE foodkb_isolated_test')
    await conn.execute('CREATE DATABASE cretas_workflow_verify_test')
    await conn.close()
    conn = await asyncpg.connect(dsn)
    if pathlib.Path(await conn.fetchval('SHOW data_directory')).resolve() != data.resolve():
        await conn.close()
        raise RuntimeError('PostgreSQL data directory does not match the temporary instance')
    await conn.execute('CREATE TABLE foodkb_test_guard (marker text NOT NULL)')
    await conn.execute('INSERT INTO foodkb_test_guard VALUES ($1)', guard)
    await conn.execute('CREATE EXTENSION vector')
    await conn.execute('''CREATE TABLE food_knowledge_documents (
        id bigserial PRIMARY KEY, title varchar(500), content text, category varchar(50),
        source varchar(200), source_url varchar(500), version varchar(50), effective_date date,
        embedding vector(3), chunk_index int, parent_doc_id bigint, metadata jsonb,
        search_tokens text, subcategory varchar(64), is_active boolean DEFAULT true,
        expiry_date date, updated_at timestamp DEFAULT CURRENT_TIMESTAMP)''')
    await conn.execute('''CREATE TABLE food_knowledge_audit_log (
        id bigserial PRIMARY KEY, document_id bigint, action text, new_version text,
        reason text, operator text)''')
    await conn.execute('''CREATE TABLE food_kb_feedback (
        id bigserial PRIMARY KEY, factory_id text, query text, answer text,
        retrieved_doc_ids bigint[], retrieved_doc_titles text[], rating int,
        feedback_type text, feedback_detail jsonb, session_id text, user_id bigint,
        intent_code text, refined_from text, response_time_ms int)''')
    await conn.execute('''CREATE TABLE food_kb_query_log (
        id bigserial PRIMARY KEY, factory_id text, query text, session_id text,
        user_id bigint, top1_doc_id bigint, top1_similarity double precision,
        num_results int, response_time_ms int, created_at timestamptz DEFAULT now())''')
    migration = (python_dir / 'food_kb/database/migrations/V20261130_01_food_kb_document_owner.sql').read_text(encoding='utf-8')
    await conn.execute("INSERT INTO food_knowledge_documents (id, title, content, category) VALUES (-1, 'legacy', 'migrationneedle legacy text', 'regulation')")
    await conn.execute(migration)
    await conn.execute("INSERT INTO food_knowledge_documents (id, title, content, category) VALUES (-2, 'new', 'migrationneedle new text', 'regulation')")
    await conn.execute(migration)
    await conn.close()


def main():
    with tempfile.TemporaryDirectory(prefix='foodkb-pg-') as temp:
        folder = pathlib.Path(temp)
        data = folder / 'data'
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = sock.getsockname()[1]
        subprocess.run([str(bin_dir / 'initdb.exe'), '-D', str(data), '-U', 'foodkb_test', '-A', 'trust', '--no-locale', '-E', 'UTF8'], check=True, stdout=subprocess.DEVNULL)
        try:
            subprocess.run([str(bin_dir / 'pg_ctl.exe'), '-D', str(data), '-l', str(folder / 'server.log'), '-o', f'-p {port} -h 127.0.0.1', '-w', 'start'], check=True)
            dsn = f'postgresql://foodkb_test@127.0.0.1:{port}/foodkb_isolated_test'
            guard = secrets.token_hex(32)
            asyncio.run(prepare(dsn, guard, data))
            env = os.environ.copy()
            env['FOOD_KB_ISOLATED_TEST_DSN'] = dsn
            env['FOOD_KB_ISOLATED_TEST_GUARD'] = guard
            env['SMARTBI_PG_DSN'] = dsn.rsplit('/', 1)[0] + '/cretas_workflow_verify_test'
            result = subprocess.run([sys.executable, '-m', 'pytest', 'tests/test_food_kb_ingest_postgres.py', 'tests/test_f006_boss_question.py', '-q', '--disable-warnings'], cwd=python_dir, env=env)
            print('isolated postgres pytest exit=', result.returncode, flush=True)
            if result.returncode:
                sys.exit(result.returncode)
        finally:
            status = subprocess.run([str(bin_dir / 'pg_ctl.exe'), '-D', str(data), 'status'], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if status.returncode == 0:
                subprocess.run([str(bin_dir / 'pg_ctl.exe'), '-D', str(data), '-m', 'fast', '-w', 'stop'], check=True)


if __name__ == '__main__':
    main()
