"""Store and resolve the platform catalog and each factory's opt-in policy."""
import asyncio
from dataclasses import dataclass
import hashlib
import hmac
import json
import logging
import os
import re
import secrets
import time
from typing import Annotated, Literal
from uuid import UUID, uuid4

from pydantic import BaseModel, ConfigDict, Field, StringConstraints, model_validator
from starlette.datastructures import Headers
from starlette.routing import Match

from common import factory_secrecy
from common.ai_level_context import LevelRoute, LevelTurn, baseline_cache_factory, current_level_turn
from smartbi.config import get_pg_pool, get_settings
from smartbi.services.ai_level_routes import ROUTES

logger = logging.getLogger(__name__)
Scene = Literal["decision", "upload", "chart", "synthesis"]
SCENES = {"decision", "upload", "chart", "synthesis"}
LEVEL_PATTERN = r"^[a-z][a-z0-9_-]{0,31}$"
LevelId = Annotated[str, StringConstraints(pattern=LEVEL_PATTERN)]
Pair = tuple[Annotated[str, StringConstraints(pattern=r"^[a-z][a-z0-9_]{0,31}$")],
             Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9][A-Za-z0-9_./:@-]{0,127}$")]]
REFRESH_SECONDS = 15
STALE_SECONDS = 60
MAX_ENROLLMENTS = 10_000


class EnrollmentSnapshot:
    def __init__(self):
        self.factories: frozenset[str] = frozenset()
        self.last_success_at: float | None = None
        self._started = time.monotonic()
        self._last_success_tick: float | None = None
        self._stale = False

    async def refresh(self):
        async def read():
            pool = await get_pg_pool()
            if pool is None:
                raise RuntimeError("AI enrollment database unavailable")
            async with pool.acquire(timeout=1) as connection:
                rows = await connection.fetch("SELECT factory_id FROM smartbi_ai_level_enrollments()", timeout=1)
            if len(rows) > MAX_ENROLLMENTS:
                raise ValueError("AI enrollment snapshot limit exceeded")
            return frozenset(row["factory_id"] for row in rows)

        try:
            self.factories = await asyncio.wait_for(read(), timeout=2)
        except Exception as error:
            logger.debug("AI enrollment refresh failed: %s", type(error).__name__)
            age = time.monotonic() - (self._last_success_tick if self._last_success_tick is not None else self._started)
            if age >= STALE_SECONDS and not self._stale:
                self._stale = True
                logger.warning("AI enrollment snapshot stale age_seconds=%.0f last_success_unix=%s",
                               age, self.last_success_at)
        else:
            self.last_success_at = time.time()
            self._last_success_tick = time.monotonic()
            self._stale = False
            logger.info("AI enrollment snapshot refreshed last_success_unix=%.3f count=%d",
                        self.last_success_at, len(self.factories))

    async def run(self):
        while True:
            await self.refresh()
            await asyncio.sleep(REFRESH_SECONDS)


enrollments = EnrollmentSnapshot()
_PROCESS_SIGNING_KEY = secrets.token_bytes(32)


class RouteConfig(BaseModel):
    model_config = ConfigDict(extra="forbid")
    version: str = Field(pattern=r"^[A-Za-z0-9._-]{1,32}$")
    location: str = Field(min_length=1, max_length=256)
    decision: list[Pair] = Field(max_length=8)
    generation: list[Pair] = Field(max_length=8)

    @model_validator(mode="after")
    def unique_candidates(self):
        if len(set(self.decision)) != len(self.decision) or len(set(self.generation)) != len(self.generation):
            raise ValueError("a chain must not repeat a provider/model pair")
        return self

    def runtime(self) -> LevelRoute:
        # Include the effective parameters so a reused label never reads a stale result.
        raw = json.dumps(self.model_dump(), sort_keys=True, ensure_ascii=True)
        version = f"{self.version}:{hashlib.sha256(raw.encode()).hexdigest()[:24]}"
        return LevelRoute(version, self.location, tuple(self.decision), tuple(self.generation))


class LevelConfig(BaseModel):
    model_config = ConfigDict(extra="forbid")
    id: LevelId
    order: int = Field(ge=1, le=32767)
    customer_name: str = Field(min_length=1, max_length=100)
    status: Literal["draft", "shadow", "on"]
    scenes: dict[Scene, RouteConfig]

    @model_validator(mode="after")
    def check_routes(self):
        if self.id == "legacy":
            raise ValueError("legacy is reserved")
        if self.status != "draft" and (
            set(self.scenes) != SCENES
            or any(not r.decision or not r.generation or not r.location.strip() for r in self.scenes.values())
        ):
            raise ValueError("each scene requires both chains and a location")
        return self


class Catalog(BaseModel):
    model_config = ConfigDict(extra="forbid")
    levels: list[LevelConfig] = Field(min_length=1, max_length=64)

    @model_validator(mode="after")
    def check_unique(self):
        if len({level.id for level in self.levels}) != len(self.levels):
            raise ValueError("duplicate level ID")
        if len({level.order for level in self.levels}) != len(self.levels):
            raise ValueError("duplicate level order")
        return self


class FactoryPolicy(BaseModel):
    model_config = ConfigDict(extra="forbid")
    max_level: LevelId
    default_level: LevelId


class FactoryDefault(BaseModel):
    model_config = ConfigDict(extra="forbid")
    default_level: LevelId


def validate_policy(catalog: Catalog, policy: FactoryPolicy) -> None:
    levels = {level.id: level for level in catalog.levels}
    maximum = levels.get(policy.max_level)
    default = levels.get(policy.default_level)
    if not maximum or not default or default.order > maximum.order:
        raise ValueError("default level must exist and be within the factory ceiling")
    if default.status == "draft":
        raise ValueError("factory default must be shadow or on")


@dataclass(frozen=True)
class FactoryCatalog:
    catalog: Catalog
    policy: FactoryPolicy


async def load_factory_catalog(factory: str) -> FactoryCatalog | None:
    pool = await get_pg_pool()
    if pool is None:
        raise RuntimeError("AI level configuration database unavailable")
    async with pool.acquire(timeout=1.0) as connection:
        row = await connection.fetchrow(
            """SELECT p.max_level, p.default_level, c.config
               FROM smart_bi_ai_level_factory p CROSS JOIN smart_bi_ai_level_catalog c
               WHERE p.factory_id = $1 AND c.singleton""",
            factory, timeout=1.0,
        )
    if not row:
        return None
    catalog = Catalog.model_validate_json(row["config"])
    policy = FactoryPolicy(max_level=row["max_level"], default_level=row["default_level"])
    validate_policy(catalog, policy)
    return FactoryCatalog(catalog, policy)


async def secrecy_required(factory: str) -> bool:
    return await factory_secrecy.egress_redaction_on(factory) or not await factory_secrecy.process_secret_inert(factory)


def resolve_level(
    catalog: Catalog, policy: FactoryPolicy, scene: Scene, requested: str | None,
    *, protected: bool, personal_preference: LevelId | None = None,
) -> tuple[str, str, str, LevelRoute | None]:
    levels = {level.id: level for level in catalog.levels}
    default = levels[policy.default_level]
    maximum = levels[policy.max_level]
    preference = requested if requested is not None else personal_preference
    selected = levels.get(preference) if preference is not None else default
    reason = "requested" if preference is not None else "factory_default"
    if selected is None or selected.order > maximum.order or selected.status == "draft":
        selected, reason = default, "invalid_level"
    if protected:
        return selected.id, "legacy", "secrecy", None
    if selected.status == "shadow":
        return selected.id, "legacy", "shadow" if reason != "invalid_level" else reason, None
    return selected.id, selected.id, reason, selected.scenes[scene].runtime()


def turn_ticket(
    key: bytes, factory: str, user: str, scope: str | None, supplied: str | None,
    *, client_turn: str | None = None,
) -> tuple[UUID, str]:
    def issue(identifier: UUID) -> str:
        claims = json.dumps([factory, user, scope, str(identifier)], separators=(",", ":"))
        return f"{identifier}.{hmac.digest(key, claims.encode(), 'sha256').hex()}"

    if client_turn and len(client_turn) == 36:
        try:
            nonce = UUID(client_turn)
        except ValueError:
            pass
        else:
            if nonce.version == 4 and str(nonce) == client_turn:
                claims = json.dumps(["client-turn", factory, user, scope, client_turn], separators=(",", ":"))
                identifier = UUID(bytes=hmac.digest(key, claims.encode(), "sha256")[:16], version=4)
                return identifier, issue(identifier)

    if supplied and supplied.isascii() and len(supplied) == 101:
        try:
            identifier = UUID(supplied[:36])
            if hmac.compare_digest(supplied, issue(identifier)):
                return identifier, supplied
        except ValueError:
            pass
    identifier = uuid4()
    return identifier, issue(identifier)


def failed_event(body: bytes, *, disconnected: bool = False, empty: bool = False) -> bool:
    if disconnected or empty:
        return True
    event = b""
    if not body.lstrip().startswith(b"{"):
        lines = body.splitlines()
        event = next((line[6:].strip() for line in lines if line.startswith(b"event:")), b"")
        if event == b"error":
            return True
        body = b"\n".join(line[5:].lstrip() for line in lines if line.startswith(b"data:"))
    try:
        payload = json.loads(body)
    except (ValueError, UnicodeError):
        return False
    if not isinstance(payload, dict):
        return False
    result = payload.get("data")
    if (payload.get("success") is False or payload.get("incomplete") is True
            or bool(payload.get("incompleteReason")) or payload.get("type") == "error"
            or (isinstance(result, dict) and "bestMatch" in result and not result["bestMatch"])):
        return True
    if event in {b"done", b"final", b"verified-upload-answer"} or payload.get("success") is True:
        return ("data" in payload and result in (None, "", [], {})
                or "answer" in payload and not payload["answer"])
    return False


def route_template(scope, app=None) -> str | None:
    route = scope.get("route")
    if route is not None:
        return route.path
    # ASGI middleware runs before FastAPI sets scope["route"]. Use the same
    # ordered matcher, including converters and the HTTP method, on a child scope.
    router = getattr(scope.get("app") or app, "router", None)
    for candidate in getattr(router, "routes", ()):
        match, child_scope = candidate.matches(scope)
        if match is Match.FULL:
            matched_route = child_scope.get("route")
            return matched_route.path if matched_route is not None else None
    return None


class AILevelMiddleware:
    """Runs inside JWTAuthMiddleware, including while the ASGI stream is consumed."""

    def __init__(self, app, snapshot=None, signing_key=None):
        self.app = app
        self.snapshot = enrollments if snapshot is None else snapshot
        secret = get_settings().jwt_secret or os.getenv("INTERNAL_API_SECRET", "")
        self.signing_key = signing_key or secret.encode() or _PROCESS_SIGNING_KEY

    async def __call__(self, scope, receive, send):
        state = scope.get("state", {})
        factory = state.get("factory_id") or state.get("ai_verified_factory")
        user = state.get("user_id")
        if (scope["type"] != "http" or factory not in self.snapshot.factories
                or (state.get("auth_method") not in {"jwt", "internal"}
                    and state.get("ai_verified_factory") != factory)):
            return await self.app(scope, receive, send)

        path = route_template(scope, self.app)
        if path not in ROUTES:
            token = baseline_cache_factory.set(factory)
            try:
                return await self.app(scope, receive, send)
            finally:
                baseline_cache_factory.reset(token)

        scene = ROUTES[path] if user else None
        headers = Headers(scope=scope)
        raw = headers.get("x-ai-level")
        requested = raw if raw and re.fullmatch(LEVEL_PATTERN, raw) else "!invalid" if raw else None
        if scene is None:
            selected, actual, reason, route = "basic", "basic", "baseline_entry", None
        else:
            try:
                assignment = await asyncio.wait_for(load_factory_catalog(factory), timeout=1.5)
            except Exception as error:
                logger.warning("AI level config unavailable: %s", type(error).__name__)
                assignment = None
            if assignment is None:
                selected, actual, reason, route = "legacy", "legacy", "config_unavailable", None
            else:
                selected, actual, reason, route = resolve_level(
                    assignment.catalog, assignment.policy, scene, requested, protected=await secrecy_required(factory),
                )
        # These two stages belong to one single-entry turn. Other surfaces
        # retain their previous retry scope.
        ticket_scope = None if scene in {"decision", "upload"} else scene or path
        identifier, ticket = turn_ticket(self.signing_key, factory, str(user or "__internal__"),
                                         ticket_scope, headers.get("x-ai-turn-id"),
                                         client_turn=headers.get("x-ai-client-turn-id") if ticket_scope is None else None)
        turn = LevelTurn(identifier, factory, scene or "baseline", requested, selected, actual, reason, route,
                         baseline_namespace=scene is None, no_capture=headers.get("x-no-training-capture") == "1")
        if selected != requested and requested is not None:
            logger.info("AI level selection rejected factory=%s turn=%s", factory, turn.id)
        token = current_level_turn.set(turn)
        status = 500
        stream = False
        announced = False
        pending_event = b""
        completed = False
        disconnected = False
        sent_data = False

        async def observe_receive():
            nonlocal disconnected
            message = await receive()
            disconnected |= message["type"] == "http.disconnect"
            return message

        async def observe(message):
            nonlocal status, stream, announced, pending_event, completed, sent_data
            if message["type"] == "http.response.start":
                status = message["status"]
                stream = Headers(raw=message["headers"]).get("content-type", "").startswith("text/event-stream")
                message = {**message, "headers": [
                    *message["headers"], (b"x-ai-turn-id", ticket.encode()),
                    (b"x-ai-level-reason", reason.encode()),
                    (b"access-control-expose-headers", b"x-ai-turn-id, x-ai-level-reason"),
                ]}
            elif message["type"] == "http.response.body":
                if stream and not announced:
                    announced = True
                    data = json.dumps({"turnId": ticket, "actualLevel": actual, "reason": reason})
                    await send({"type": "http.response.body", "body": f"event: ai_turn\ndata: {data}\n\n".encode(),
                                "more_body": True})
                chunk = message.get("body", b"")
                if stream:
                    frames = (pending_event + chunk).replace(b"\r\n", b"\n").split(b"\n\n")
                    pending_event = frames.pop()
                    if not message.get("more_body"):
                        frames.append(pending_event)
                    elif len(pending_event) > 1024 * 1024:
                        pending_event = b""
                    sent_data |= any(
                        frame and not frame.startswith((b":", b"event: status\n", b"event: progress\n",
                                                         b"event: heartbeat\n", b"data: [DONE]"))
                        for frame in frames
                    )
                    turn.failed |= any(failed_event(frame) for frame in frames)
                else:
                    turn.failed |= failed_event(chunk)
            await send(message)
            if message["type"] == "http.response.body" and not message.get("more_body"):
                completed = True

        try:
            return await self.app(scope, observe_receive, observe)
        except BaseException:
            turn.failed = True
            raise
        finally:
            turn.failed |= failed_event(b"", disconnected=stream and disconnected and not completed,
                                        empty=stream and not sent_data)
            try:
                from common.llm_metrics import record_level_turn
                record_level_turn(turn, status)
            except Exception:
                logger.warning("AI level turn metering unavailable")
            finally:
                current_level_turn.reset(token)
