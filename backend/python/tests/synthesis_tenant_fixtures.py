"""Cretas metadata boundary for tests exercising the legacy narrative."""
from contextlib import asynccontextmanager
from types import SimpleNamespace


async def restaurant_metadata_pool():
    async def execute(sql, factory_id):
        assert "set_config" in sql and factory_id

    async def fetchrow(sql, factory_id):
        assert "FROM factories WHERE id = $1" in sql and factory_id
        return {"type": "RESTAURANT"}

    @asynccontextmanager
    async def transaction(*, readonly):
        assert readonly
        yield

    @asynccontextmanager
    async def acquire():
        yield SimpleNamespace(transaction=transaction, execute=execute, fetchrow=fetchrow)

    return SimpleNamespace(acquire=acquire)
