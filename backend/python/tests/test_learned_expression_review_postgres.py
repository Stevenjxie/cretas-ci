"""Exercise the learner and recall entry points against PostgreSQL and pgvector."""
from contextlib import asynccontextmanager
import os
from unittest.mock import AsyncMock
from urllib.parse import urlparse

import asyncpg
import pytest
import pytest_asyncio

from ai.learning import expression_learner, keyword_learner
from ai.orchestrator import Orchestrator
from ai.rag import retrieval
from ai.rag.evaluator import RAGEvaluator
from smartbi.services.process_secret_names import lists_from_rows


class ConnectionPool:
    def __init__(self, conn):
        self.conn = conn

    @asynccontextmanager
    async def acquire(self):
        yield self.conn


@pytest_asyncio.fixture
async def conn():
    dsn = os.getenv("SMARTBI_PG_DSN")
    if not dsn:
        pytest.skip("requires the disposable PostgreSQL CI database")
    target = urlparse(dsn)
    assert target.hostname in {"127.0.0.1", "localhost"}
    assert target.path.startswith("/cretas_workflow_verify_")
    connection = await asyncpg.connect(dsn)
    try:
        async with connection.transaction():
            await connection.execute("CREATE EXTENSION IF NOT EXISTS vector")
        await connection.execute("""
            CREATE TEMP TABLE ai_learned_expressions (
                id text PRIMARY KEY, intent_code text NOT NULL, expression text NOT NULL,
                expression_hash text NOT NULL, source_type text NOT NULL,
                embedding_vec vector(2), factory_id text, is_active boolean,
                is_verified boolean, confidence numeric, created_at timestamptz,
                updated_at timestamptz, UNIQUE (expression_hash, factory_id)
            );
            CREATE TEMP TABLE intent_match_records (
                user_input text, matched_intent_code text, factory_id text,
                confidence_score numeric, created_at timestamptz, deleted_at timestamptz
            );
            CREATE TEMP TABLE ai_training_samples (
                user_input text, matched_intent_code text, factory_id text,
                confidence numeric, is_correct boolean, created_at timestamptz
            );
            CREATE TEMP TABLE ai_intent_configs (
                intent_code text, factory_id text, keywords jsonb, deleted_at timestamptz,
                updated_at timestamptz
            );
            CREATE TEMP TABLE factory_ai_learning_config (
                factory_id text, auto_learn_enabled boolean
            );
        """)
        yield connection
    finally:
        await connection.close()


async def consent_scope(_factory_id):
    return "none"


async def factory_lists(_factory_id):
    return lists_from_rows((), ())


@pytest.mark.asyncio
async def test_expression_cron_stages_high_confidence_and_counts_only_new_rows(conn, monkeypatch):
    monkeypatch.setattr(expression_learner, "get_embedding", AsyncMock(return_value=[1.0, 0.0]))
    await conn.execute("""
        INSERT INTO intent_match_records VALUES
            ('Check stock levels', 'INVENTORY_QUERY', 'FA', 0.99, NOW(), NULL),
            ('Deleted stock level query', 'INVENTORY_QUERY', 'FA', 0.99, NOW(), NOW())
    """)
    learner = expression_learner.ExpressionLearner(
        ConnectionPool(conn), consent_scope=consent_scope, factory_lists=factory_lists,
    )

    assert await learner.run_once() == 1
    assert await learner.run_once() == 0
    rows = await conn.fetch("""
        SELECT expression, factory_id, source_type, is_active, is_verified, embedding_vec IS NOT NULL AS has_vec
        FROM ai_learned_expressions
    """)
    assert [tuple(row) for row in rows] == [
        ("check stock levels", "FA", "SEMANTIC_HIGH", False, False, True),
    ]


@pytest.mark.asyncio
async def test_keyword_cron_stages_full_sentence_without_updating_live_keywords(conn):
    await conn.execute("""
        INSERT INTO ai_training_samples VALUES ('查询仓库库存', 'INVENTORY_QUERY', 'FA', 0.99, true, NOW());
        INSERT INTO ai_intent_configs VALUES ('INVENTORY_QUERY', 'FA', '["库存"]', NULL, NOW());
    """)
    learner = keyword_learner.KeywordLearner(
        ConnectionPool(conn), existing_keywords={},
        consent_scope=consent_scope, factory_lists=factory_lists,
    )

    result = await learner.run_once()
    assert "仓库" in result[("FA", "INVENTORY_QUERY")]
    assert await conn.fetchval("SELECT keywords::text FROM ai_intent_configs") == '["库存"]'
    rows = await conn.fetch("""
        SELECT expression, factory_id, source_type, is_active, is_verified FROM ai_learned_expressions
    """)
    assert [tuple(row) for row in rows] == [("查询仓库库存", "FA", "KEYWORD_MATCH", False, False)]


@pytest.mark.asyncio
@pytest.mark.parametrize("keyword_first", [True, False])
async def test_pipeline_order_keeps_first_source_and_fills_vector_without_review_changes(
    conn, monkeypatch, keyword_first,
):
    phrase = "查看仓库库存数量"
    monkeypatch.setattr(expression_learner, "get_embedding", AsyncMock(return_value=[1.0, 0.0]))
    monkeypatch.setattr(retrieval, "get_embedding_cached", AsyncMock(return_value=[1.0, 0.0]))
    await conn.execute("""
        INSERT INTO intent_match_records VALUES ($1, 'INVENTORY_QUERY', 'FA', 0.99, NOW(), NULL)
    """, phrase)
    await conn.execute("""
        INSERT INTO ai_training_samples VALUES ($1, 'INVENTORY_QUERY', 'FA', 0.99, true, NOW())
    """, phrase)
    await conn.execute("""INSERT INTO ai_intent_configs VALUES ('INVENTORY_QUERY', 'FA', '[]', NULL, NOW())""")
    pool = ConnectionPool(conn)
    expression = expression_learner.ExpressionLearner(pool, consent_scope=consent_scope, factory_lists=factory_lists)
    keyword = keyword_learner.KeywordLearner(pool, existing_keywords={},
                                            consent_scope=consent_scope, factory_lists=factory_lists)
    runners = (keyword, expression) if keyword_first else (expression, keyword)
    await runners[0].run_once()
    first = await conn.fetchrow("SELECT id, source_type, embedding_vec, is_active, is_verified FROM ai_learned_expressions")
    assert first["source_type"] == ("KEYWORD_MATCH" if keyword_first else "SEMANTIC_HIGH")
    assert (first["embedding_vec"] is None) == keyword_first
    await runners[1].run_once()
    rows = await conn.fetch("SELECT id, source_type, embedding_vec, is_active, is_verified FROM ai_learned_expressions")
    assert [tuple(row) for row in rows] == [(first["id"], first["source_type"], "[1,0]", False, False)]
    retriever = retrieval.RAGRetriever(pool)
    assert await retriever.retrieve(phrase, "FA") == []
    await conn.execute("UPDATE ai_learned_expressions SET is_active = true, is_verified = true")
    assert [case.query for case in await retriever.retrieve(phrase, "FA")] == [phrase]
    assert await retriever.retrieve(phrase, "FB") == []


@pytest.mark.asyncio
async def test_match_retrieves_only_reviewed_or_manual_cases_and_preserves_null_confidence(conn, monkeypatch):
    monkeypatch.setattr(retrieval, "get_embedding_cached", AsyncMock(return_value=[1.0, 0.0]))
    cases = [
        ("legacy null", "FA", "SEMANTIC_HIGH", True, None, None, "[1,0]"),
        ("legacy false", "FA", "SEMANTIC_HIGH", True, False, 0.98, "[1,0]"),
        ("approved no confidence", "FA", "USER_FEEDBACK", True, True, None, "[1,0]"),
        ("manual example", "FA", "MANUAL", True, False, 0.86, "[0.99,0.1]"),
        ("disabled manual", "FA", "MANUAL", False, False, 0.87, "[1,0]"),
        ("other factory", "FB", "SEMANTIC_HIGH", True, True, 0.88, "[1,0]"),
        ("global automatic", None, "SEMANTIC_HIGH", True, True, 0.89, "[1,0]"),
        ("星号工厂旧自动表达", "*", "SEMANTIC_HIGH", True, True, 0.89, "[1,0]"),
        ("空白工厂旧自动表达", " ", "SEMANTIC_HIGH", True, True, 0.89, "[1,0]"),
        ("global manual", None, "MANUAL", True, None, 0.90, "[0.98,0.2]"),
    ]
    await conn.executemany("""
        INSERT INTO ai_learned_expressions (
            id, expression_hash, expression, intent_code, factory_id, source_type,
            is_active, is_verified, confidence, embedding_vec
        )
        VALUES ($1, $1, $1, 'INVENTORY_QUERY', $2, $3, $4, $5, $6, $7::vector)
    """, cases)
    semantic = AsyncMock()
    semantic.match.return_value = []
    classifier = AsyncMock()
    classifier.match.return_value = []
    llm = AsyncMock()
    llm.match.return_value = []
    orchestrator = Orchestrator(
        semantic, classifier, llm,
        rag_retriever=retrieval.RAGRetriever(ConnectionPool(conn)), rag_evaluator=RAGEvaluator(),
    )
    await orchestrator.match(
        "show inventory", "FA", "FACTORY", "test-user", "operator",
        [{"intent_code": "INVENTORY_QUERY"}], [], 0.5,
    )

    llm.match.assert_awaited_once()
    retrieved = llm.match.await_args.kwargs["rag_cases"]
    assert [case.query for case in retrieved] == [
        "approved no confidence", "manual example", "global manual",
    ]
    assert retrieved[0].confidence is None
    assert retrieved[1].confidence == pytest.approx(0.86)
    for scope in ("*", " "):
        assert [case.query for case in await orchestrator.rag_retriever.retrieve(
            "查看库存", scope,
        )] == ["global manual"]


PSEUDO_FACTORY_IDS = ("\t", "\t*\t", "\u3000", "\xa0", "*", "", None)


@pytest.mark.asyncio
@pytest.mark.parametrize("scope", (*PSEUDO_FACTORY_IDS, "FA"))
async def test_rag_uses_only_null_manual_seeds_for_pseudo_factories(conn, monkeypatch, scope):
    monkeypatch.setattr(retrieval, "get_embedding_cached", AsyncMock(return_value=[1.0, 0.0]))
    rows = [
        (f"历史自动表达{index}", factory_id, "SEMANTIC_HIGH", True, "[1,0]")
        for index, factory_id in enumerate(PSEUDO_FACTORY_IDS)
    ]
    rows.extend([
        ("本厂已审核表达", "FA", "SEMANTIC_HIGH", True, "[1,0]"),
        ("别厂已审核表达", "FB", "SEMANTIC_HIGH", True, "[1,0]"),
        ("全局人工种子", None, "MANUAL", False, "[0.8,0.6]"),
    ])
    await conn.executemany("""
        INSERT INTO ai_learned_expressions (
            id, expression_hash, expression, intent_code, factory_id, source_type,
            is_active, is_verified, embedding_vec
        )
        VALUES ($1, $1, $1, 'INVENTORY_QUERY', $2, $3, true, $4, $5::vector)
    """, rows)
    retriever = retrieval.RAGRetriever(ConnectionPool(conn))
    expected = ["本厂已审核表达", "全局人工种子"] if scope == "FA" else ["全局人工种子"]
    assert [case.query for case in await retriever.retrieve("查看库存", scope)] == expected
