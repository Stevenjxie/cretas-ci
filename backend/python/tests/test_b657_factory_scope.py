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


@pytest.fixture
def memory_repo(repo):
    repo._use_database = False
    repo._camera_topology = {}
    repo._scene_understandings = {}
    repo._change_history = {}
    repo._cost_records = []
    return repo


def save_camera_data(repo, factory, value):
    now = datetime.utcnow()
    repo.save_camera_topology(factory, "cam", "next", value)
    repo.save_scene_understanding("cam", factory, factory, [], [], [], "", 1, now)
    repo.save_scene_change("cam", factory, factory, {}, "", "low", [], 1, now)
    repo.save_cost_record("model", value, 0, 1, factory)


@pytest.mark.parametrize("method,args", [
    ("get_camera_topology", ()),
    ("get_current_scene_understanding", ("cam",)),
    ("get_scene_change_history", ("cam",)),
    ("get_cost_summary", ()),
    ("save_camera_topology", ("B", "cam", "next")),
    ("save_scene_understanding", ("cam", "B", "", [], [], [], "", 1, datetime.utcnow())),
    ("save_scene_change", ("cam", "B", "", {}, "", "low", [], 1, datetime.utcnow())),
    ("save_cost_record", ("model", 1, 0, 1, "B")),
])
def test_memory_non_tracking_requires_factory(memory_repo, method, args):
    from smartbi.database.factory_scope import tracking_sync_maintenance

    token = ctx.set_factory_id("A")
    try:
        save_camera_data(memory_repo, "A", 10)
        if method.startswith("save_"):
            with pytest.raises(ctx.TenantContextMissingError):
                getattr(memory_repo, method)(*args)
    finally:
        ctx.reset_factory_id(token)
    with pytest.raises(ctx.TenantContextMissingError):
        getattr(memory_repo, method)(*args)
    with tracking_sync_maintenance(), pytest.raises(ctx.TenantContextMissingError):
        getattr(memory_repo, method)(*args)


def test_memory_shared_camera_isolation(memory_repo):
    for factory, value in (("A", 10), ("B", 20)):
        token = ctx.set_factory_id(factory)
        try:
            save_camera_data(memory_repo, factory, value)
        finally:
            ctx.reset_factory_id(token)
    token = ctx.set_factory_id("A")
    try:
        assert [t["transition_time_seconds"] for t in memory_repo.get_camera_topology()] == [10]
        assert memory_repo.get_camera_topology("B") == []
        assert memory_repo.get_current_scene_understanding("cam")["scene_description"] == "A"
        assert [c["change_summary"] for c in memory_repo.get_scene_change_history("cam")] == ["A"]
        assert memory_repo.get_cost_summary()["total_tokens"] == 10
        assert memory_repo.get_cost_summary(factory_id="B")["total_calls"] == 0
        memory_repo.save_cost_record("model", 3, 0, 1)
        assert memory_repo.get_cost_summary(factory_id="A")["total_tokens"] == 13
    finally:
        ctx.reset_factory_id(token)


@pytest.fixture
def tracking_repo(repo):
    repo._use_database = False
    repo._tracking_records = {}
    repo._trajectories = {}
    return repo


@pytest.mark.parametrize("maintenance", [False, True])
@pytest.mark.parametrize("tracking_id", ["B", "missing"])
def test_memory_trajectory_requires_matching_record(tracking_repo, maintenance, tracking_id):
    from contextlib import nullcontext
    from copy import deepcopy
    from smartbi.database.factory_scope import tracking_sync_maintenance

    repo = tracking_repo
    now = datetime.utcnow()
    with tracking_sync_maintenance():
        repo.save_tracking_feature("B", "B", {}, "cam", now)
        repo.save_trajectory_point("B", "B", "cam", now)

    token = None if maintenance else ctx.set_factory_id("A")
    try:
        with tracking_sync_maintenance() if maintenance else nullcontext():
            repo.save_tracking_feature("A", "A", {}, "cam", now)
            repo.save_trajectory_point("A", "A", "cam", now)
            assert len(repo.get_trajectory("A")) == 1
            before = deepcopy(repo._trajectories)
            stats = repo.get_tracking_statistics()
            with pytest.raises(ctx.TenantContextMissingError):
                repo.save_trajectory_point(tracking_id, "A", "wrong", now)
            assert repo._trajectories == before
            assert repo.get_tracking_statistics() == stats
    finally:
        if token is not None:
            ctx.reset_factory_id(token)


def test_memory_tracking_scope(tracking_repo):
    from smartbi.database.factory_scope import tracking_sync_maintenance

    repo = tracking_repo
    now = datetime.utcnow()
    with tracking_sync_maintenance():
        for factory in ("A", "B"):
            repo.save_tracking_feature(factory, factory, {}, "cam", now)
            repo.save_trajectory_point(factory, factory, factory, now)
        assert len(repo.get_all_tracking_records()) == 2
        assert [r["factory_id"] for r in repo.get_all_tracking_records("B")] == ["B"]

    with pytest.raises(ctx.TenantContextMissingError):
        repo.get_all_tracking_records()
    with pytest.raises(ctx.TenantContextMissingError):
        repo.save_trajectory_point("A", "A", "cam", now)

    token = ctx.set_factory_id("A")
    try:
        assert [r["factory_id"] for r in repo.get_all_tracking_records()] == ["A"]
        assert repo.get_all_tracking_records("B") == []
        assert [r["factory_id"] for r in repo.get_recent_tracking_candidates("cam")] == ["A"]
        assert repo.get_tracking_record("B") is None
        assert not repo.link_tracking_to_worker("B", 1)
        assert repo.link_tracking_to_worker("A", 1)
        assert [p["camera_id"] for p in repo.get_trajectory("A")] == ["A"]
        assert repo.get_trajectory("B") == []
        # Legacy points under the same ID must still be filtered individually.
        repo._trajectories["shared"] = repo._trajectories["A"] + repo._trajectories["B"]
        assert [p["camera_id"] for p in repo.get_trajectory("shared")] == ["A"]
        del repo._trajectories["shared"]
        stats = repo.get_tracking_statistics()
        assert stats["total_tracks"] == stats["total_trajectory_points"] == 1
        with pytest.raises(ctx.TenantContextMissingError):
            repo.save_tracking_feature("B", "A", {}, "cam", now)
        with pytest.raises(ctx.TenantContextMissingError):
            repo.save_trajectory_point("B", "B", "cam", now)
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


@pytest.mark.parametrize("kwargs", [{}, {"factory_id": "F001"}])
def test_db_cost_uses_current_factory(repo, kwargs):
    token = ctx.set_factory_id("F001")
    try:
        repo.save_cost_record("m", 1, 2, 0.1, **kwargs)
        session = repo.SessionLocal.return_value
        session.add.assert_called_once()
        assert session.add.call_args.args[0].factory_id == "F001"
        session.commit.assert_called_once()
    finally:
        ctx.reset_factory_id(token)


@pytest.mark.parametrize("target", ["F002", "", " "])
def test_db_cost_rejects_wrong_factory_before_add(repo, target):
    token = ctx.set_factory_id("F001")
    try:
        with pytest.raises(ctx.TenantContextMissingError):
            repo.save_cost_record("m", 1, 2, 0.1, target)
        repo.SessionLocal.return_value.add.assert_not_called()
    finally:
        ctx.reset_factory_id(token)


@pytest.mark.parametrize("factory", [None, "F001"])
def test_db_cost_requires_context_even_in_maintenance(repo, factory):
    from smartbi.database.factory_scope import tracking_sync_maintenance

    with pytest.raises(ctx.TenantContextMissingError):
        repo.save_cost_record("m", 1, 2, 0.1, factory)
    with tracking_sync_maintenance(), pytest.raises(ctx.TenantContextMissingError):
        repo.save_cost_record("m", 1, 2, 0.1, factory)
    repo.SessionLocal.return_value.add.assert_not_called()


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


@pytest.fixture
def db_repo(repo):
    from sqlalchemy import create_engine
    from sqlalchemy.orm import sessionmaker

    from efficiency_recognition.database.models import WorkerTrackingFeature, WorkerTrajectory
    from smartbi.database.factory_scope import tracking_sync_maintenance

    engine = create_engine("sqlite://")
    # Adapt PostgreSQL syntax locally, without simulating tenant row filtering.
    engine.dialect.type_compiler.visit_JSONB = lambda *args, **kwargs: "JSON"
    with engine.connect() as conn:
        conn.connection.create_function("set_config", 3, lambda key, value, local: value)
        conn.exec_driver_sql("PRAGMA foreign_keys=ON")
    WorkerTrackingFeature.__table__.create(engine)
    WorkerTrajectory.__table__.create(engine)
    from efficiency_recognition.database.models import CameraSceneUnderstanding, SceneChangeHistory
    CameraSceneUnderstanding.__table__.create(engine)
    SceneChangeHistory.__table__.create(engine)
    from efficiency_recognition.database.models import CameraTopology, EfficiencyCostRecord
    CameraTopology.__table__.create(engine)
    EfficiencyCostRecord.__table__.create(engine)
    repo.SessionLocal = sessionmaker(bind=engine, autoflush=False)
    try:
        now = datetime.utcnow()
        with tracking_sync_maintenance():
            for factory in ("A", "B"):
                repo.save_tracking_feature(factory, factory, {}, "cam", now)
                repo.save_trajectory_point(factory, factory, "cam", now)
            repo.save_trajectory_point("B", "B", "cam2", now)
        yield repo
    finally:
        engine.dispose()


@pytest.mark.parametrize("factory,other,count", [("A", "B", 1), ("B", "A", 2)])
def test_db_tenant_scope(db_repo, factory, other, count):
    token = ctx.set_factory_id(factory)
    try:
        assert [r["factoryId"] for r in db_repo.get_all_tracking_records()] == [factory]
        assert db_repo.get_all_tracking_records(other) == []
        assert [r["factoryId"] for r in db_repo.get_recent_tracking_candidates("cam")] == [factory]
        assert db_repo.get_tracking_record(other) is None
        assert not db_repo.link_tracking_to_worker(other, 42)
        assert db_repo.link_tracking_to_worker(factory, 42)
        assert db_repo.get_trajectory(other) == []
        assert len(db_repo.get_trajectory(factory)) == count
        stats = db_repo.get_tracking_statistics()
        assert stats["total_tracks"] == stats["linked_to_workers"] == 1
        assert stats["total_trajectory_points"] == count
        other_stats = db_repo.get_tracking_statistics(other)
        assert other_stats["total_tracks"] == other_stats["total_trajectory_points"] == 0
    finally:
        ctx.reset_factory_id(token)


@pytest.mark.parametrize("existing", [False, True])
def test_db_topology_write_scope(db_repo, existing):
    from efficiency_recognition.database.models import CameraTopology
    from smartbi.database.factory_scope import tracking_sync_maintenance

    if existing:
        token = ctx.set_factory_id("B")
        try:
            db_repo.save_camera_topology("B", "C1", "C2", 20)
        finally:
            ctx.reset_factory_id(token)
    token = ctx.set_factory_id("A")
    try:
        with pytest.raises(ctx.TenantContextMissingError):
            db_repo.save_camera_topology("B", "C1", "C2", 60)
        db_repo.save_camera_topology("A", "C1", "C2", 10)
        db_repo.save_camera_topology("A", "C1", "C2", 15)
    finally:
        ctx.reset_factory_id(token)
    with tracking_sync_maintenance(), pytest.raises(ctx.TenantContextMissingError):
        db_repo.save_camera_topology("B", "C1", "C2", 60)
    with db_repo.SessionLocal() as session:
        rows = session.query(CameraTopology).order_by(CameraTopology.factory_id).all()
        assert [(r.factory_id, r.transition_time_seconds) for r in rows] == (
            [("A", 15), ("B", 20)] if existing else [("A", 15)]
        )


@pytest.mark.parametrize("target", [None, "A", "B", ""])
def test_db_topology_read_scope(db_repo, target):
    for factory in ("A", "B"):
        token = ctx.set_factory_id(factory)
        try:
            db_repo.save_camera_topology(factory, "C1", "C2")
        finally:
            ctx.reset_factory_id(token)
    token = ctx.set_factory_id("A")
    try:
        rows = db_repo.get_camera_topology(target)
        assert [r["factoryId"] for r in rows] == (["A"] if target in (None, "A") else [])
    finally:
        ctx.reset_factory_id(token)


@pytest.mark.parametrize("target", [None, "A", "B", ""])
def test_db_cost_summary_scope(db_repo, target):
    from efficiency_recognition.database.models import EfficiencyCostRecord

    with db_repo.SessionLocal.begin() as session:
        for i, factory in enumerate(("A", "B", None), 1):
            session.add(EfficiencyCostRecord(
                id=i, factory_id=factory, model_name="model", total_tokens=i * 10,
                cost_rmb=i, skipped_by_preprocess=i > 1,
            ))
    token = ctx.set_factory_id("A")
    try:
        count = int(target in (None, "A"))
        assert db_repo.get_cost_summary(factory_id=target) == {
            "total_calls": count, "total_tokens": 10 * count, "total_cost_rmb": count,
            "skipped_calls": 0, "database_enabled": True,
        }
    finally:
        ctx.reset_factory_id(token)


def test_db_scene_shared_camera(db_repo):
    now = datetime.utcnow()
    ids = {}
    for factory in ("B", "A", "A"):
        token = ctx.set_factory_id(factory)
        try:
            ids[factory] = db_repo.save_scene_understanding(
                "cam", factory, factory, [], [], [], "", 1, now
            )
            db_repo.save_scene_change("cam", factory, factory, {}, "", "low", [], 1, now)
        finally:
            ctx.reset_factory_id(token)

    for factory, count in (("B", 1), ("A", 2)):
        token = ctx.set_factory_id(factory)
        try:
            scene = db_repo.get_current_scene_understanding("cam")
            assert scene and scene["id"] == ids[factory]
            history = db_repo.get_scene_change_history("cam", only_applied=False)
            assert [row["factoryId"] for row in history] == [factory] * count
        finally:
            ctx.reset_factory_id(token)


def test_db_scene_other_factory_invisible(db_repo):
    now = datetime.utcnow()
    token = ctx.set_factory_id("B")
    try:
        db_repo.save_scene_understanding("cam", "B", "", [], [], [], "", 1, now)
        db_repo.save_scene_change("cam", "B", "", {}, "", "low", [], 1, now)
    finally:
        ctx.reset_factory_id(token)
    token = ctx.set_factory_id("A")
    try:
        assert db_repo.get_scene_change_history("cam", limit=1) == []
        assert db_repo.get_current_scene_understanding("cam") is None
    finally:
        ctx.reset_factory_id(token)


@pytest.mark.parametrize("method,args", [
    ("save_scene_understanding", ("cam", "B", "", [], [], [], "", 1, datetime.utcnow())),
    ("save_scene_change", ("cam", "B", "", {}, "", "low", [], 1, datetime.utcnow())),
])
def test_db_scene_wrong_factory_before_session(repo, method, args):
    token = ctx.set_factory_id("A")
    try:
        with pytest.raises(ctx.TenantContextMissingError):
            getattr(repo, method)(*args)
        repo.SessionLocal.assert_not_called()
    finally:
        ctx.reset_factory_id(token)


def test_db_maintenance_statistics(db_repo):
    from smartbi.database.factory_scope import tracking_sync_maintenance

    with tracking_sync_maintenance():
        assert db_repo.get_tracking_statistics()["total_trajectory_points"] == 3
        for factory, count in (("A", 1), ("B", 2)):
            stats = db_repo.get_tracking_statistics(factory)
            assert stats["total_tracks"] == 1
            assert stats["total_trajectory_points"] == count
    with pytest.raises(ctx.TenantContextMissingError):
        db_repo.get_tracking_statistics()


@pytest.mark.parametrize("maintenance,target", [(False, "B"), (False, "A"), (True, "A")])
@pytest.mark.parametrize("feature", [True, False])
def test_db_write_guard(db_repo, maintenance, target, feature):
    from contextlib import nullcontext
    from smartbi.database.factory_scope import tracking_sync_maintenance

    token = None if maintenance else ctx.set_factory_id("A")
    try:
        with tracking_sync_maintenance() if maintenance else nullcontext():
            with pytest.raises(ctx.TenantContextMissingError):
                if feature:
                    db_repo.save_tracking_feature("B", target, {}, "wrong", datetime.utcnow())
                else:
                    db_repo.save_trajectory_point("B", target, "wrong", datetime.utcnow())
    finally:
        if token is not None:
            ctx.reset_factory_id(token)
    with tracking_sync_maintenance():
        assert db_repo.get_tracking_record("B")["totalSightings"] == 1
        assert len(db_repo.get_trajectory("B")) == 2
        db_repo.save_tracking_feature("B", "B", {}, "updated", datetime.utcnow())
        assert db_repo.get_tracking_record("B")["totalSightings"] == 2
