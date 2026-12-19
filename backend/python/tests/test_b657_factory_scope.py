import asyncio
import json
from datetime import date, datetime
from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest
from starlette.requests import Request

from efficiency_recognition.database.repository import EfficiencyRepository
from smartbi import tenant_ctx as ctx
from smartbi.api import data_sync, financial_ratios, rfm
from smartbi.database import connection
from smartbi_compat.api import analysis_drilldown as drill


@pytest.fixture
def repo():
    obj = EfficiencyRepository.__new__(EfficiencyRepository)
    obj._use_database = True
    obj.SessionLocal = MagicMock()
    return obj


def test_memory_tracking_scope(repo):
    from smartbi.database.factory_scope import tracking_sync_maintenance

    repo._use_database = False
    repo._tracking_records = {}
    repo._trajectories = {}
    now = datetime.utcnow()
    with tracking_sync_maintenance():
        for factory in ("A", "B"):
            repo.save_tracking_feature(factory, factory, {}, "cam", now)
            repo.save_trajectory_point("shared", factory, factory, now)
        assert len(repo.get_all_tracking_records()) == 2
        assert [r["factory_id"] for r in repo.get_all_tracking_records("B")] == ["B"]

    with pytest.raises(ctx.TenantContextMissingError):
        repo.get_all_tracking_records()
    with pytest.raises(ctx.TenantContextMissingError):
        repo.save_trajectory_point("shared", "A", "cam", now)

    token = ctx.set_factory_id("A")
    try:
        assert [r["factory_id"] for r in repo.get_all_tracking_records()] == ["A"]
        assert repo.get_all_tracking_records("B") == []
        assert [r["factory_id"] for r in repo.get_recent_tracking_candidates("cam")] == ["A"]
        assert repo.get_tracking_record("B") is None
        assert not repo.link_tracking_to_worker("B", 1)
        assert repo.link_tracking_to_worker("A", 1)
        assert [p["camera_id"] for p in repo.get_trajectory("shared")] == ["A"]
        stats = repo.get_tracking_statistics()
        assert stats["total_tracks"] == stats["total_trajectory_points"] == 1
        with pytest.raises(ctx.TenantContextMissingError):
            repo.save_tracking_feature("B", "A", {}, "cam", now)
        with pytest.raises(ctx.TenantContextMissingError):
            repo.save_trajectory_point("shared", "B", "cam", now)
    finally:
        ctx.reset_factory_id(token)


@pytest.mark.parametrize("factory", [None, " ", "__internal__", "PLATFORM", "__platform__"])
def test_no_implicit_platform(repo, factory):
    token = ctx.set_factory_id(factory)
    try:
        with pytest.raises(ctx.TenantContextMissingError):
            with repo.get_session():
                pass
        repo.SessionLocal.return_value.execute.assert_not_called()
    finally:
        ctx.reset_factory_id(token)


def test_efficiency_factory(repo):
    token = ctx.set_factory_id("A")
    try:
        with repo.get_session() as session:
            sql, params = session.execute.call_args.args
            assert "true" in str(sql)
            assert params == {"scope": "A", "platform": "off"}
    finally:
        ctx.reset_factory_id(token)


@pytest.mark.parametrize("module", [rfm, financial_ratios])
def test_reports_use_cretas_and_return_connection(monkeypatch, module):
    engine = MagicMock()
    monkeypatch.setattr(connection, "cretas_engine", engine)
    raw = engine.raw_connection.return_value
    cursor = raw.cursor.return_value
    cursor.fetchone.return_value = (100, 60)
    cursor.fetchall.return_value = [("C", "name", date.today(), 1, 100)]
    cursor.description = [(k,) for k in ("customer_id", "customer_name", "last_order_date",
                                         "order_count", "total_amount")]
    request = Request({"type": "http", "state": {"factory_id": "A", "auth_method": "internal"}})
    if module is rfm:
        response = asyncio.run(rfm.get_rfm_analysis(request, "A"))
        assert json.loads(response.body)["data"]["connected"]
    else:
        response = asyncio.run(financial_ratios.get_financial_ratios(request, factory_id="A"))
        assert response.status_code == 200
    bind, query = cursor.execute.call_args_list
    assert "set_config" in bind.args[0] and bind.args[1] == ("A",)
    assert query.args[1][0] == "A"
    raw.close.assert_called_once()


def test_sync_rejects_mixed_rows_before_delete(monkeypatch):
    create = MagicMock()
    monkeypatch.setattr("sqlalchemy.create_engine", create)
    with pytest.raises(ValueError):
        data_sync._persist_to_db("unused", "A", [{"factory_id": "B"}], [], [])
    create.assert_not_called()


def test_drilldown_binds_before_read(monkeypatch):
    engine = MagicMock()
    monkeypatch.setattr(drill, "_get_sync_engine", lambda: engine)
    conn = engine.connect.return_value.__enter__.return_value
    period = SimpleNamespace(start_date=date.today(), end_date=date.today())
    asyncio.run(drill._drilldown_get_province_ranking("A", "west", period))
    bind, query = conn.execute.call_args_list
    assert bind.args[1] == {"scope": "A", "platform": "off"}
    assert query.args[1]["factory_id"] == "A"


def test_offline_maintenance_is_narrow_and_resets(repo, monkeypatch):
    from smartbi.database.factory_scope import tracking_sync_maintenance
    session = MagicMock()
    monkeypatch.setattr("sqlalchemy.create_engine", MagicMock())
    monkeypatch.setattr("sqlalchemy.orm.sessionmaker", lambda **kw: lambda: session)
    with tracking_sync_maintenance():
        assert ctx.get_cross_tenant_reason() is None
        repo.get_all_tracking_records()
        tracking = repo.SessionLocal.return_value
        assert tracking.execute.call_args.args[1] == {"scope": "__platform__", "platform": "on"}
        tracking.query.assert_called_once()
        for factory in ("A", "B"):
            data_sync._persist_to_db("unused", factory, [], [], [])
            assert session.execute.call_args.args[1] == {"scope": factory, "platform": "off"}
    with pytest.raises(ctx.TenantContextMissingError):
        data_sync._persist_to_db("unused", "A", [], [], [])
    with pytest.raises(ctx.TenantContextMissingError):
        repo.get_all_tracking_records()
    with pytest.raises(ctx.TenantContextMissingError):
        with repo.get_session():
            pass


@pytest.mark.parametrize("method,args", [
    ("get_session", ()),
    ("get_cost_summary", ()),
    ("get_camera_topology", ()),
    ("get_current_scene_understanding", ("camera",)),
])
def test_maintenance_denies_unrelated_operations(repo, method, args):
    from smartbi.database.factory_scope import tracking_sync_maintenance

    with tracking_sync_maintenance(), pytest.raises(ctx.TenantContextMissingError):
        if method == "get_session":
            with repo.get_session():
                pass
        else:
            getattr(repo, method)(*args)
    session = repo.SessionLocal.return_value
    session.execute.assert_not_called()
    session.query.assert_not_called()
    session.rollback.assert_called_once()


def test_reject_before_thread_dispatch(monkeypatch):
    engine = MagicMock()
    monkeypatch.setattr(drill, "_get_sync_engine", engine)
    token = ctx.set_factory_id("B")
    try:
        with pytest.raises(ctx.TenantContextMissingError):
            asyncio.run(drill._drilldown_get_province_ranking("A", "west", None))
        engine.assert_not_called()
    finally:
        ctx.reset_factory_id(token)
