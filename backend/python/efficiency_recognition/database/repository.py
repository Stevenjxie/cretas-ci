"""
Efficiency Recognition Database Repository

Provides database operations for tracking and scene understanding data.
Falls back to in-memory storage if PostgreSQL is not available.
"""

import os
import uuid
import logging
from datetime import datetime, timedelta
from typing import Dict, List, Optional, Any, Tuple
from contextlib import contextmanager
from urllib.parse import quote

from smartbi import tenant_ctx
from smartbi.database.factory_scope import bind_factory, bind_tracking, require_factory, tracking_factory

logger = logging.getLogger(__name__)

# Try to import database dependencies
try:
    from sqlalchemy import create_engine, text  # noqa: F401 — re-exported for downstream usage
    from sqlalchemy.orm import sessionmaker, Session  # noqa: F401 — re-exported for downstream usage
    from sqlalchemy.pool import QueuePool
    SQLALCHEMY_AVAILABLE = True
except ImportError:
    SQLALCHEMY_AVAILABLE = False
    logger.warning("SQLAlchemy not available, using in-memory storage")

from .models import (  # noqa: E402
    Base,
    WorkerTrackingFeature,
    WorkerTrajectory,
    CameraTopology,
    CameraSceneUnderstanding,
    SceneChangeHistory,
    EfficiencyCostRecord
)


class EfficiencyRepository:
    """
    Repository for efficiency recognition data.
    Supports both PostgreSQL and in-memory storage.
    """

    def __init__(self, database_url: Optional[str] = None):
        """
        Initialize repository.

        Args:
            database_url: PostgreSQL connection URL. If None, uses env vars or in-memory.
        """
        self.engine = None
        self.SessionLocal = None
        self._use_database = False

        # Try to connect to database
        if SQLALCHEMY_AVAILABLE:
            db_url = database_url or self._get_database_url()
            if db_url:
                try:
                    self.engine = create_engine(
                        db_url,
                        poolclass=QueuePool,
                        pool_size=5,
                        max_overflow=10,
                        pool_pre_ping=True,
                        echo=os.getenv("DEBUG", "false").lower() == "true"
                    )
                    self.SessionLocal = sessionmaker(autocommit=False, autoflush=False, bind=self.engine)

                    # Test connection and create tables
                    self._init_tables()
                    self._use_database = True
                    logger.info("PostgreSQL connected for efficiency recognition")
                except Exception as e:
                    logger.error(f"Failed to connect to PostgreSQL: {e}")
                    self._use_database = False

        if not self._use_database:
            logger.warning("Using in-memory storage for efficiency recognition data")
            # In-memory fallback
            self._tracking_records: Dict[str, Dict] = {}
            self._trajectories: Dict[str, List[Dict]] = {}
            self._camera_topology: Dict[Tuple[str, str, str], Dict] = {}
            self._scene_understandings: Dict[Tuple[str, str], Dict] = {}
            self._change_history: Dict[Tuple[str, str], List[Dict]] = {}
            self._cost_records: List[Dict] = []

    def _get_database_url(self) -> Optional[str]:
        """Get database URL from environment variables."""
        enabled = os.getenv("POSTGRES_ENABLED", "false").lower() == "true"
        if not enabled:
            return None

        host = os.getenv("POSTGRES_HOST", "localhost")
        port = os.getenv("POSTGRES_PORT", "5432")
        db = os.getenv("POSTGRES_DB", "smartbi_db")
        user = os.getenv("POSTGRES_USER", "smartbi_user")
        password = os.getenv("POSTGRES_PASSWORD", "")

        if not password:
            # Try alternative env var
            password = os.getenv("POSTGRES_SMARTBI_PASSWORD", "")

        if not password:
            logger.warning("PostgreSQL password not set, skipping database connection")
            return None

        # ⛔ 密码必须 percent-encode 后再拼进 URL。生产密码里含 `/`，裸拼会让 `/`
        #    在 `@` 之前就截断 netloc → 驱动把「密码首段」当端口去 int() → 当场炸，
        #    且异常文本里裹着凭证。(2026-08-28 在 completeness_calculator 上实测)
        #    ⚠️ 这里走 SQLAlchemy，必须是 URL 串，所以只能 quote；能分参数传的地方
        #    一律分参数传（见 client_requirement/completeness_calculator._pool_kwargs）。
        return (
            f"postgresql://{quote(user, safe='')}:{quote(password, safe='')}"
            f"@{host}:{port}/{db}"
        )

    def _init_tables(self):
        """Create tables if they don't exist."""
        if self.engine:
            Base.metadata.create_all(bind=self.engine)
            logger.info("Efficiency recognition tables initialized")

    def get_session(self):
        """General sessions always require a real factory."""
        return self._session(tracking=False)

    @contextmanager
    def _session(self, *, tracking: bool):
        if not self._use_database or not self.SessionLocal:
            raise RuntimeError("Database not available")

        session = self.SessionLocal()
        try:
            if tracking:
                bind_tracking(session)
            else:
                bind_factory(session, tenant_ctx.get_factory_id())
            yield session
            session.commit()
        except Exception:
            session.rollback()
            raise
        finally:
            session.close()

    @property
    def is_database_enabled(self) -> bool:
        """Check if database is enabled."""
        return self._use_database

    # ==================== Tracking Features ====================

    @staticmethod
    def _require_tracking_write(factory_id):
        tracking_factory()
        require_factory(factory_id)

    @staticmethod
    def _tracking_query(session, model, factory_id=None):
        query = session.query(model)
        scope = tracking_factory()
        if scope is not None:
            query = query.filter(model.factory_id == scope)
        if factory_id is not None and factory_id != scope:
            query = query.filter(model.factory_id == factory_id)
        return query

    def _tracking_for_write(self, session, tracking_id, factory_id):
        record = self._tracking_query(session, WorkerTrackingFeature, factory_id).filter_by(
            tracking_id=tracking_id
        ).first()
        if record is None:
            # IDs are globally unique. Check for a collision without loading another factory's data.
            occupied = session.query(WorkerTrackingFeature).filter_by(tracking_id=tracking_id).exists()
            if session.query(occupied).scalar():
                raise tenant_ctx.TenantContextMissingError("Tracking factory mismatch")
        return record

    def save_tracking_feature(
        self,
        tracking_id: str,
        factory_id: str,
        features: Dict[str, Any],
        camera_id: str,
        timestamp: datetime,
        confidence: float = 0.0
    ) -> str:
        """Save or update tracking feature."""
        self._require_tracking_write(factory_id)
        if self._use_database:
            with self._session(tracking=True) as session:
                existing = self._tracking_for_write(session, tracking_id, factory_id)

                if existing:
                    # Update existing
                    existing.badge_number = features.get("badge_number")
                    existing.clothing_upper = features.get("clothing_upper", "")
                    existing.clothing_lower = features.get("clothing_lower", "")
                    existing.body_type = features.get("body_type", "")
                    existing.height_estimate = features.get("height_estimate", "")
                    existing.safety_gear = features.get("safety_gear", {})
                    existing.last_seen_camera = camera_id
                    existing.last_seen_time = timestamp
                    existing.total_sightings = (existing.total_sightings or 0) + 1
                    existing.feature_confidence = confidence
                    existing.updated_at = datetime.utcnow()
                else:
                    # Create new
                    record = WorkerTrackingFeature(
                        id=str(uuid.uuid4()),
                        factory_id=factory_id,
                        tracking_id=tracking_id,
                        badge_number=features.get("badge_number"),
                        clothing_upper=features.get("clothing_upper", ""),
                        clothing_lower=features.get("clothing_lower", ""),
                        body_type=features.get("body_type", ""),
                        height_estimate=features.get("height_estimate", ""),
                        safety_gear=features.get("safety_gear", {}),
                        last_seen_camera=camera_id,
                        last_seen_time=timestamp,
                        first_seen_time=timestamp,
                        total_sightings=1,
                        feature_confidence=confidence
                    )
                    session.add(record)

                return tracking_id
        else:
            if tracking_id in self._tracking_records:
                record = self._tracking_records[tracking_id]
                if record.get("factory_id") != factory_id:
                    raise tenant_ctx.TenantContextMissingError("Tracking factory mismatch")
                record.update({
                    "features": features,
                    "last_camera_id": camera_id,
                    "last_seen_time": timestamp,
                    "total_sightings": record.get("total_sightings", 0) + 1,
                    "confidence": confidence
                })
            else:
                self._tracking_records[tracking_id] = {
                    "tracking_id": tracking_id,
                    "factory_id": factory_id,
                    "features": features,
                    "last_camera_id": camera_id,
                    "last_seen_time": timestamp,
                    "first_seen_time": timestamp,
                    "total_sightings": 1,
                    "confidence": confidence,
                    "worker_id": None
                }
            return tracking_id

    def save_trajectory_point(
        self,
        tracking_id: str,
        factory_id: str,
        camera_id: str,
        timestamp: datetime,
        position: str = "",
        action: str = "",
        confidence: float = 0.0
    ):
        """Save trajectory point."""
        self._require_tracking_write(factory_id)
        if self._use_database:
            with self._session(tracking=True) as session:
                if self._tracking_for_write(session, tracking_id, factory_id) is None:
                    raise tenant_ctx.TenantContextMissingError("Matching tracking feature required")
                point = WorkerTrajectory(
                    id=str(uuid.uuid4()),
                    factory_id=factory_id,
                    tracking_id=tracking_id,
                    camera_id=camera_id,
                    enter_time=timestamp,
                    position_in_frame=position,
                    action_description=action,
                    confidence=confidence
                )
                session.add(point)
        else:
            record = self._tracking_records.get(tracking_id)
            if record is None or record.get("factory_id") != factory_id:
                raise tenant_ctx.TenantContextMissingError("Matching tracking feature required")
            if tracking_id not in self._trajectories:
                self._trajectories[tracking_id] = []
            self._trajectories[tracking_id].append({
                "factory_id": factory_id,
                "camera_id": camera_id,
                "timestamp": timestamp,
                "position": position,
                "action": action,
                "confidence": confidence
            })

    def get_tracking_record(self, tracking_id: str) -> Optional[Dict]:
        """Get tracking record by ID."""
        if self._use_database:
            with self._session(tracking=True) as session:
                record = self._tracking_query(session, WorkerTrackingFeature).filter_by(
                    tracking_id=tracking_id
                ).first()
                return record.to_dict() if record else None
        else:
            scope = tracking_factory()
            record = self._tracking_records.get(tracking_id)
            return record if scope is None or (record and record.get("factory_id") == scope) else None

    def get_recent_tracking_candidates(
        self,
        camera_id: str,
        time_window_seconds: int = 300,
        factory_id: Optional[str] = None
    ) -> List[Dict]:
        """Get recent tracking records for matching."""
        cutoff_time = datetime.utcnow() - timedelta(seconds=time_window_seconds)

        if self._use_database:
            with self._session(tracking=True) as session:
                query = self._tracking_query(session, WorkerTrackingFeature, factory_id).filter(
                    WorkerTrackingFeature.last_seen_time >= cutoff_time,
                    WorkerTrackingFeature.deleted_at.is_(None)
                )

                return [r.to_dict() for r in query.all()]
        else:
            results = []
            for record in self.get_all_tracking_records(factory_id):
                if record.get("last_seen_time", datetime.min) >= cutoff_time:
                    results.append(record)
            return results

    def get_all_tracking_records(self, factory_id: Optional[str] = None) -> List[Dict]:
        """Get all tracking records."""
        if self._use_database:
            with self._session(tracking=True) as session:
                query = self._tracking_query(session, WorkerTrackingFeature, factory_id).filter(
                    WorkerTrackingFeature.deleted_at.is_(None)
                )
                return [r.to_dict() for r in query.all()]
        else:
            scope = tracking_factory()
            return [
                record for record in self._tracking_records.values()
                if (scope is None or record.get("factory_id") == scope)
                and (factory_id is None or record.get("factory_id") == factory_id)
            ]

    def link_tracking_to_worker(self, tracking_id: str, worker_id: int) -> bool:
        """Link tracking record to system worker."""
        if self._use_database:
            with self._session(tracking=True) as session:
                record = self._tracking_query(session, WorkerTrackingFeature).filter_by(
                    tracking_id=tracking_id
                ).first()
                if record:
                    record.worker_id = worker_id
                    return True
                return False
        else:
            record = self.get_tracking_record(tracking_id)
            if record is not None:
                record["worker_id"] = worker_id
                return True
            return False

    def get_trajectory(self, tracking_id: str) -> List[Dict]:
        """Get trajectory for tracking ID."""
        if self._use_database:
            with self._session(tracking=True) as session:
                points = self._tracking_query(session, WorkerTrajectory).filter_by(
                    tracking_id=tracking_id
                ).order_by(WorkerTrajectory.enter_time).all()
                return [p.to_dict() for p in points]
        else:
            scope = tracking_factory()
            return [point for point in self._trajectories.get(tracking_id, [])
                    if scope is None or point.get("factory_id") == scope]

    def get_tracking_statistics(self, factory_id: Optional[str] = None) -> Dict[str, Any]:
        """Get tracking statistics."""
        now = datetime.utcnow()
        active_threshold = now - timedelta(minutes=30)

        if self._use_database:
            with self._session(tracking=True) as session:
                query = self._tracking_query(session, WorkerTrackingFeature, factory_id).filter(
                    WorkerTrackingFeature.deleted_at.is_(None)
                )

                records = query.all()
                total = len(records)
                active = sum(1 for r in records if r.last_seen_time and r.last_seen_time >= active_threshold)
                linked = sum(1 for r in records if r.worker_id is not None)
                badge_identified = sum(1 for r in records if r.badge_number)

                # Trajectory count
                traj_count = self._tracking_query(session, WorkerTrajectory, factory_id).count()

                return {
                    "total_tracks": total,
                    "active_tracks": active,
                    "linked_to_workers": linked,
                    "unlinked_tracks": total - linked,
                    "badge_identified": badge_identified,
                    "total_trajectory_points": traj_count,
                    "database_enabled": True
                }
        else:
            records = self.get_all_tracking_records(factory_id)
            total = len(records)
            active = sum(1 for r in records if r.get("last_seen_time", datetime.min) >= active_threshold)
            linked = sum(1 for r in records if r.get("worker_id") is not None)

            return {
                "total_tracks": total,
                "active_tracks": active,
                "linked_to_workers": linked,
                "unlinked_tracks": total - linked,
                "total_trajectory_points": sum(
                    1 for key in self._trajectories for point in self.get_trajectory(key)
                    if factory_id is None or point.get("factory_id") == factory_id
                ),
                "database_enabled": False
            }

    # ==================== Camera Topology ====================

    @staticmethod
    def _memory_factory():
        # Non-tracking operations have the same scope as get_session().
        return require_factory(tenant_ctx.get_factory_id())

    def save_camera_topology(
        self,
        factory_id: str,
        camera_a_id: str,
        camera_b_id: str,
        transition_time_seconds: int = 30,
        direction: str = "BIDIRECTIONAL"
    ):
        """Save camera topology relationship."""
        scope = require_factory(tenant_ctx.get_factory_id())
        require_factory(factory_id)

        if self._use_database:
            with self.get_session() as session:
                existing = session.query(CameraTopology).filter_by(
                    factory_id=scope,
                    camera_a_id=camera_a_id,
                    camera_b_id=camera_b_id
                ).first()

                if existing:
                    existing.transition_time_seconds = transition_time_seconds
                    existing.direction = direction
                    existing.updated_at = datetime.utcnow()
                else:
                    topology = CameraTopology(
                        id=str(uuid.uuid4()),
                        factory_id=scope,
                        camera_a_id=camera_a_id,
                        camera_b_id=camera_b_id,
                        transition_time_seconds=transition_time_seconds,
                        direction=direction
                    )
                    session.add(topology)
        else:
            self._camera_topology[scope, camera_a_id, camera_b_id] = {
                "camera_a_id": camera_a_id,
                "camera_b_id": camera_b_id,
                "transition_time_seconds": transition_time_seconds,
                "direction": direction
            }

    def get_camera_topology(self, factory_id: Optional[str] = None) -> List[Dict]:
        """Get all camera topology relationships."""
        if self._use_database:
            with self.get_session() as session:
                scope = tenant_ctx.get_factory_id()
                query = session.query(CameraTopology).filter(
                    CameraTopology.factory_id == scope,
                    CameraTopology.deleted_at.is_(None)
                )
                if factory_id is not None:
                    query = query.filter(CameraTopology.factory_id == factory_id)
                return [t.to_dict() for t in query.all()]
        else:
            scope = self._memory_factory()
            if factory_id is not None and factory_id != scope:
                return []
            return [row for (factory, _, _), row in self._camera_topology.items()
                    if factory == scope]

    # ==================== Scene Understanding ====================

    def save_scene_understanding(
        self,
        camera_id: str,
        factory_id: str,
        scene_description: str,
        equipment: List[Dict],
        workstations: List[Dict],
        zones: List[Dict],
        workflow: str,
        confidence: float,
        captured_at: datetime
    ) -> str:
        """Save scene understanding."""
        scope = require_factory(tenant_ctx.get_factory_id())
        require_factory(factory_id)
        scene_id = str(uuid.uuid4())

        if self._use_database:
            with self.get_session() as session:
                # Mark previous as not current
                session.query(CameraSceneUnderstanding).filter_by(
                    factory_id=scope,
                    camera_id=camera_id,
                    is_current=True
                ).update({"is_current": False})

                # Save new
                understanding = CameraSceneUnderstanding(
                    id=scene_id,
                    factory_id=factory_id,
                    camera_id=camera_id,
                    scene_description=scene_description,
                    detected_equipment=equipment,
                    detected_workstations=workstations,
                    detected_zones=zones,
                    workflow_understanding=workflow,
                    confidence=confidence,
                    is_current=True,
                    captured_at=captured_at
                )
                session.add(understanding)
        else:
            self._scene_understandings[scope, camera_id] = {
                "scene_id": scene_id,
                "camera_id": camera_id,
                "factory_id": factory_id,
                "scene_description": scene_description,
                "equipment": equipment,
                "workstations": workstations,
                "zones": zones,
                "workflow_understanding": workflow,
                "confidence": confidence,
                "captured_at": captured_at
            }

        return scene_id

    def get_current_scene_understanding(self, camera_id: str) -> Optional[Dict]:
        """Get current scene understanding for camera."""
        if self._use_database:
            with self.get_session() as session:
                scope = require_factory(tenant_ctx.get_factory_id())
                record = session.query(CameraSceneUnderstanding).filter_by(
                    factory_id=scope,
                    camera_id=camera_id,
                    is_current=True
                ).first()
                return record.to_dict() if record else None
        else:
            return self._scene_understandings.get((self._memory_factory(), camera_id))

    def save_scene_change(
        self,
        camera_id: str,
        factory_id: str,
        change_summary: str,
        change_details: Dict,
        impact_assessment: str,
        impact_level: str,
        suggested_actions: List[Dict],
        confidence: float,
        detected_at: datetime
    ) -> str:
        """Save scene change detection result."""
        scope = require_factory(tenant_ctx.get_factory_id())
        require_factory(factory_id)
        change_id = str(uuid.uuid4())

        if self._use_database:
            with self.get_session() as session:
                change = SceneChangeHistory(
                    id=change_id,
                    factory_id=factory_id,
                    camera_id=camera_id,
                    change_summary=change_summary,
                    change_details=change_details,
                    impact_assessment=impact_assessment,
                    impact_level=impact_level,
                    suggested_actions=suggested_actions,
                    change_confidence=confidence,
                    detected_at=detected_at
                )
                session.add(change)
        else:
            self._change_history.setdefault((scope, camera_id), []).append({
                "change_id": change_id,
                "camera_id": camera_id,
                "factory_id": factory_id,
                "change_summary": change_summary,
                "change_details": change_details,
                "impact_assessment": impact_assessment,
                "impact_level": impact_level,
                "suggested_actions": suggested_actions,
                "confidence": confidence,
                "detected_at": detected_at,
                "applied": False
            })

        return change_id

    def get_scene_change_history(
        self,
        camera_id: str,
        limit: int = 50,
        only_applied: Optional[bool] = None
    ) -> List[Dict]:
        """Get scene change history for camera."""
        if self._use_database:
            with self.get_session() as session:
                scope = require_factory(tenant_ctx.get_factory_id())
                query = session.query(SceneChangeHistory).filter_by(
                    factory_id=scope, camera_id=camera_id
                )
                if only_applied is not None:
                    query = query.filter_by(applied=only_applied)
                query = query.order_by(SceneChangeHistory.detected_at.desc()).limit(limit)
                return [c.to_dict() for c in query.all()]
        else:
            changes = self._change_history.get((self._memory_factory(), camera_id), [])
            if only_applied is not None:
                changes = [c for c in changes if c.get("applied") == only_applied]
            return sorted(changes, key=lambda c: c.get("detected_at", datetime.min), reverse=True)[:limit]

    # ==================== Cost Records ====================

    def save_cost_record(
        self,
        model_name: str,
        input_tokens: int,
        output_tokens: int,
        cost_rmb: float,
        factory_id: Optional[str] = None,
        analysis_type: Optional[str] = None,
        camera_id: Optional[str] = None,
        optimization_mode: Optional[str] = None,
        skipped: bool = False
    ):
        """Save API cost record."""
        scope = require_factory(tenant_ctx.get_factory_id())
        if factory_id is not None:
            require_factory(factory_id)
        if self._use_database:
            with self.get_session() as session:
                record = EfficiencyCostRecord(
                    factory_id=scope,
                    model_name=model_name,
                    analysis_type=analysis_type,
                    camera_id=camera_id,
                    input_tokens=input_tokens,
                    output_tokens=output_tokens,
                    total_tokens=input_tokens + output_tokens,
                    cost_rmb=cost_rmb,
                    skipped_by_preprocess=skipped,
                    optimization_mode=optimization_mode
                )
                session.add(record)
        else:
            self._cost_records.append({
                "model_name": model_name,
                "input_tokens": input_tokens,
                "output_tokens": output_tokens,
                "total_tokens": input_tokens + output_tokens,
                "cost_rmb": cost_rmb,
                "factory_id": scope,
                "analysis_type": analysis_type,
                "camera_id": camera_id,
                "optimization_mode": optimization_mode,
                "skipped": skipped,
                "recorded_at": datetime.utcnow()
            })

    def get_cost_summary(self, days: int = 1, factory_id: Optional[str] = None) -> Dict[str, Any]:
        """Get cost summary for recent days."""
        cutoff = datetime.utcnow() - timedelta(days=days)

        if self._use_database:
            with self.get_session() as session:
                scope = tenant_ctx.get_factory_id()
                query = session.query(EfficiencyCostRecord).filter(
                    EfficiencyCostRecord.factory_id == scope,
                    EfficiencyCostRecord.recorded_at >= cutoff
                )
                if factory_id is not None:
                    query = query.filter(EfficiencyCostRecord.factory_id == factory_id)

                records = query.all()
                total_calls = len(records)
                total_tokens = sum(r.total_tokens for r in records)
                total_cost = sum(r.cost_rmb for r in records)
                skipped = sum(1 for r in records if r.skipped_by_preprocess)

                return {
                    "total_calls": total_calls,
                    "total_tokens": total_tokens,
                    "total_cost_rmb": round(total_cost, 4),
                    "skipped_calls": skipped,
                    "database_enabled": True
                }
        else:
            scope = self._memory_factory()
            records = [
                r for r in self._cost_records
                if r.get("factory_id") == scope
                and (factory_id is None or factory_id == scope)
                and r.get("recorded_at", datetime.min) >= cutoff
            ]
            return {
                "total_calls": len(records),
                "total_tokens": sum(r.get("total_tokens", 0) for r in records),
                "total_cost_rmb": round(sum(r.get("cost_rmb", 0) for r in records), 4),
                "skipped_calls": sum(1 for r in records if r.get("skipped")),
                "database_enabled": False
            }


# Global repository instance
_repository: Optional[EfficiencyRepository] = None


def get_repository() -> EfficiencyRepository:
    """Get global repository instance."""
    global _repository
    if _repository is None:
        _repository = EfficiencyRepository()
    return _repository
