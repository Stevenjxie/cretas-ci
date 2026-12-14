"""
JWT Authentication Middleware for Python Services

Verifies JWT tokens issued by the Java backend (HS256).
Extracts factoryId and injects it into request.state for downstream endpoints.

Whitelist paths (no auth required):
- /health, /docs, /redoc, /openapi.json, / (root)
- /api/public/* (public endpoints)
- /api/chart/*, /api/smartbi/chart/* (stateless data processing)
- /api/insight/* (stateless LLM analysis)

Protected paths:
- /api/smartbi/excel/*, /api/forecast/*,
  /api/statistical/*, /api/chat/*, /api/analysis/*,
  /api/ml/*, /api/linucb/*, /api/finance/*, /api/food-kb/*
"""
from __future__ import annotations

import hmac
import json
import logging
import os
import re
from typing import Optional, Set

import jwt as pyjwt
from fastapi import Request
from starlette.types import ASGIApp, Receive, Scope, Send

from smartbi_compat._auth_envelope import (
    build_unauthorized_body,
    is_smartbi_java_envelope_path,
)

logger = logging.getLogger(__name__)

# Paths that do NOT require authentication
PUBLIC_PATHS: Set[str] = {
    "/",
    "/health",
    "/docs",
    "/redoc",
    "/openapi.json",
    "/metrics",  # v4 E (Apr 26 2026): Prometheus scraper endpoint
    # 外部平台回调: 路径里没有 factoryId, 由端点自身做 IP 白名单 + HMAC 验签
    # + 时间窗/nonce 防重放三层校验 (smartbi/api/platform_callback.py)。
    # 走 PUBLIC_PATHS 是因为调用方是外部平台, 没有我们的 JWT —— 但它**不是**无鉴权。
    # 用精确路径而非前缀: 只放行已支持的平台, 未来加平台必须显式再加一条。
    "/api/platform-callback/keruyun",
}

# Path prefixes that do NOT require authentication
PUBLIC_PREFIXES = (
    "/api/public/",
    "/api/ai/",          # AI proxy — called by Java backend internally
    "/api/classifier/",  # Classifier — called by Java backend internally
    # "/api/client-requirement/" — removed 2026-10-22: anonymous callers could list every
    #   surveyed company (contacts/phones), rewrite feedback, link a company to any factory
    #   and create factories. Now JWT; management routes are platform-only (wizard_api.py).
    "/api/chart/",       # Chart building — stateless data processing, no user context needed
    "/api/smartbi/chart/",  # SmartBI chart endpoints (same reason)
    "/api/insight/",     # Insight endpoints — stateless LLM analysis, no user context needed
    "/api/excel/",       # Excel parsing — called by Java backend internally (no JWT forwarded)
    # "/api/smartbi/analysis-cache/" — removed 2026-10-22: requires JWT + own-factory upload (IDOR fix)
    # "/api/smartbi/cross-sheet", "/api/smartbi/yoy-" — removed 2026-10-22: they read
    #   uploads by a client-supplied factory_id (yoy even set the RLS tenant from it).
    "/api/smartbi/benchmark",  # Industry benchmarks
    # "/api/smartbi/layouts" — removed 2026-10-22: read/write/delete keyed by client factory_id.
    # "/api/smartbi/restaurant-analytics/" — removed: requires JWT auth (IDOR fix)
    "/api/statistical/",  # Statistical analysis
    "/api/analysis/",  # Analysis endpoints
    "/api/forecast/",  # Forecast endpoints
    # "/api/efficiency/" — moved to INTERNAL_ONLY_PREFIXES 2026-10-22: camera tracking / scene / stream
    #   state is global (not per factory) and was readable anonymously through the gateway.
    "/api/food-kb/manual-chat",  # Operation manual chat — public (HTML page)
    # "/api/smartbi/financial-dashboard/" — removed: requires JWT auth (IDOR fix)
    "/api/llm/",              # LLM router — called by Java backend internally (no JWT forwarded)
    # OTA (self-hosted Expo Updates v1 server). All public paths exposed to
    # the `expo-updates` client running on customer devices, which does NOT
    # send JWTs (the protocol is JWT-agnostic; signed manifests are the auth
    # mechanism). The `/api/ota/admin/*` subset has its own OTA_ADMIN_TOKEN
    # bearer gate via `ota.api.endpoints._require_admin` (hmac.compare_digest),
    # so dropping the JWT layer here does NOT broaden the admin attack
    # surface — both the JWT path and the OTA_ADMIN_TOKEN path use 32-byte
    # random secrets. Decision rationale: see PR #<P0 fix> body §2.
    "/api/ota/",
)

# 公开前缀里「内容不是某一家工厂的数据」的接口 (操作手册问答): 没有工厂上下文时外发按所有工厂的保密产品名
# 脱敏, 不拒绝 (common.llm_client._egress_all_factories, Steve 2026-10-29 复审 H3)。
ALL_FACTORIES_EGRESS_PREFIXES = (
    "/api/food-kb/manual-chat",
)

# Exact internal-only routes that need stricter service-auth semantics than the
# ordinary authenticated API surface. Keep this list exact so sibling routes
# cannot accidentally inherit the internal-service bypass.
INTERNAL_ONLY_PATHS = frozenset({
    "/api/llm/f006-boss-question-stream",
    "/api/llm/kb-answer",
    # 2026-10-22 隔离排查: 下面两条没有任何调用方, 却在公开前缀下 —— 匿名即可往服务器任意目录写文件 /
    # 从任意本地路径加载模型。收为仅内部 (需 X-Internal-Secret)。
    "/api/excel/export/batch/save",
    "/api/classifier/load",
})
INTERNAL_ONLY_PREFIXES = (
    "/api/internal/smartbi/agent/runs",
    # B476: Java unified AI entry reads Blacklake metrics here; never reachable by a user token.
    "/api/internal/smartbi/blacklake-metric",
    "/api/label-qc",
    # 效率识别 (摄像头轨迹/场景/录像/视频流): 数据不分工厂, 只允许 Java 带 X-Internal-Secret 调用;
    # 普通登录用户也不行 (任何一家工厂的用户都会看到全部工厂的轨迹)。2026-10-22 工厂隔离。
    "/api/efficiency",
)
REFRESH_TOKEN_TYPE = "refresh"
_FACTORY_VIEW_MARKERS = ("platformFactoryView", "viewFactoryId", "viewReadOnly")
_FACTORY_VIEW_KEY_LABEL = b"cretas-platform-factory-view-v1"
_FACTORY_VIEW_READ_PREFIXES = (
    "/api/client-requirement/gap-analysis/",
    "/api/client-requirement/guide-config/",
)
_INTERNAL_IDENTITY = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")


class _ForbiddenViewWrite(Exception):
    """A valid access signature never authorizes a view-marked write."""


def _verified_platform_view_target(claims: dict) -> Optional[str]:
    """Target from a signed, read-only platform view token issued by Java."""
    from smartbi.tenant_ctx import is_real_factory

    target = claims.get("viewFactoryId")
    issued, expires = claims.get("iat"), claims.get("exp")
    if (
        claims.get("platformFactoryView") is True
        and claims.get("viewReadOnly") is True
        and claims.get("role") in ("super_admin", "platform_admin")
        and is_real_factory(target)
        and len(target) <= 64 and _INTERNAL_IDENTITY.fullmatch(target)
        and type(issued) is int and type(expires) is int
        and 0 < expires - issued <= 900
    ):
        return target
    return None


def _bounded_internal_identity(headers: dict[str, str], name: str) -> Optional[str]:
    value = headers.get(name)
    if value is None or not _INTERNAL_IDENTITY.fullmatch(value):
        return None
    return value

# Demo tenants (mirror Java `cretas.demo.factory-ids`). The public /mobile-ai/rest/
# page hands one of these JWTs (role factory_super_admin) to ANY anonymous visitor.
# That token is otherwise valid against the whole Python service, where some
# endpoints trust a client-supplied factory_id (cross-tenant IDOR) and Java's
# DemoReadOnlyInterceptor has no effect. Contain the blast radius at this single
# chokepoint: (a) reject any request whose query carries a factory_id != the
# token's own; (b) read-only except an explicit read-analysis allowlist.
DEMO_FACTORY_IDS = frozenset({"DEMO_REST", "DEMO_FACTORY2"})
DEMO_WRITE_ALLOW_PREFIXES = (
    "/api/smartbi/synthesis/",   # the mobile Q&A page (POST, factory from token)
    "/api/chat/",                # general-analysis / drill-down (read-analysis POSTs)
    "/api/smartbi/analysis",     # analysis POSTs
    "/api/smartbi/cross-sheet",
    "/api/smartbi/yoy",
    "/api/smartbi/benchmark",
    "/api/statistical/",
    "/api/analysis/",
    "/api/forecast/",
    "/api/insight/",
    "/api/smartbi/chart/",
    "/api/classifier/",
)
# Read-analysis POSTs whose route carries the tenant id in the MIDDLE of the path
# (`/api/smartbi/{factory_id}/revenue-report/...`), so a static startswith prefix
# can't match. These compute + return/stream a report from the tenant's own data.
# Their only persistent write is a best-effort audit-log row, which is skipped for
# demo tenants (_revenue_report_helpers._log_audit) so the demo path is a genuine
# read-only compute and an anonymous visitor can't grow the audit table. `/upload`
# (real ingestion write) is deliberately NOT here and stays blocked. Exact suffix.
#
# 2026-07-29 (spec §3.2 卡 C2): 月度报告的 preview/export 是同一类
# read-analysis POST —— 执行 sealed QuerySpec 批量取数后直接返回 JSON / 文件流,
# 不落任何业务写。路径里不带租户 id (租户来自 JWT), 本可以走 prefix, 但这里
# 仍然逐个列出**精确 suffix**: 该 router 未来若新增真写端点 (模板保存 / 订阅
# 配置), prefix 会把它一并放行, 精确列举则默认 fail-closed —— 与上面 `/upload`
# 被刻意排除是同一个理由。
# ⚠️ 已知差异 (与 revenue-report 不完全对等): 报告的每个 section 走
# `tiered_answer`, 它的 fire-and-forget `log_intent_capture` **没有** demo 跳过
# (`_log_audit` 有), 所以 demo 出一份 6 节报告会写 6 行 llm_fallback_logger。
# 这是延长 demo 问答**既有**的捕获行为 (demo 聊天今天每问一句就写一行), 不是
# 本次新开的口子; 是否给 demo 租户整体关掉捕获另议, 不混进本次改动。
DEMO_WRITE_ALLOW_SUFFIXES = (
    "/revenue-report/prepare",    # LLM-tool path: metadata + download_url
    "/revenue-report/generate",   # web-UI path: streams xlsx
    "/monthly-report/preview",    # 月度报告: 执行计划返回 JSON, 不渲染文件
    "/monthly-report/export",     # 月度报告: 执行计划 + 渲染 xlsx/pdf 文件流
    "/feedback",                  # 👍/👎 反馈是每用户信号数据, demo 也要能提
                                  # (对齐 Java Sprint 11 R2 同款豁免决策)
)


class JWTAuthMiddleware:
    """
    Pure ASGI middleware that validates JWT Bearer tokens on protected endpoints.

    Compatible with Java JwtUtil.java:
    - Algorithm: HS256
    - Claims: userId, factoryId, username, role
    - Secret: raw UTF-8 bytes (>=32 bytes for HS256)
    """

    def __init__(self, app: ASGIApp, jwt_secret: str, enabled: bool = True):
        self.app = app
        self.enabled = enabled
        # Match Java's key derivation only when a real secret is configured.
        # A blank secret must not become the valid 32-byte all-zero HS256 key.
        # Keep startup healthy, but make every JWT verification fail closed.
        if jwt_secret and jwt_secret.strip():
            key_bytes = jwt_secret.encode("utf-8")
            if len(key_bytes) < 32:
                key_bytes = key_bytes + b"\x00" * (32 - len(key_bytes))
            self.jwt_secret: Optional[bytes] = key_bytes
        else:
            self.jwt_secret = None
        self.factory_view_key = (
            hmac.digest(self.jwt_secret, _FACTORY_VIEW_KEY_LABEL, "sha256")
            if self.jwt_secret is not None else None
        )
        logger.info(f"JWTAuthMiddleware initialized, enabled={enabled}")

    async def __call__(self, scope: Scope, receive: Receive, send: Send):
        if scope["type"] not in ("http", "websocket"):
            await self.app(scope, receive, send)
            return

        path = scope.get("path", "")

        # Extract headers from scope (needed by both internal-secret + JWT branches)
        headers = dict(
            (k.decode("latin-1").lower(), v.decode("latin-1"))
            for k, v in scope.get("headers", [])
        )

        # Allow legacy X-Internal-Secret for Java->Python internal calls.
        # Apr 22 2026: also propagate X-Factory-Id header so RLS still
        # scopes properly for per-tenant internal jobs. Absent header →
        # INTERNAL sentinel (RLS will return 0 rows; caller must BYPASSRLS
        # or pass X-Factory-Id explicitly).
        # May 1 2026: moved BEFORE PUBLIC_PREFIXES skip so paths under
        # /api/ai/, /api/efficiency/, etc. (which are PUBLIC_PREFIXES so
        # browser/RN can call them without JWT) can still surface
        # auth_method=internal when called by Java with the header. Some
        # handlers (e.g. ai/api.py:154) require auth_method=="internal" and
        # used to fail with 401 because the secret check was skipped first.
        # 2026-07-08 security fix (fail-closed): NO hardcoded fallback secret.
        # The old public fallback meant that if
        # INTERNAL_API_SECRET was ever unset on the Python process, the public
        # fallback (this repo is public on GitHub) became live — any external
        # caller reaching Python via the gateway could send that known constant
        # + arbitrary X-Factory-Id / X-User-Role and get cross-tenant,
        # RBAC-bypassing access (the internal branch below trusts those headers).
        # Now: env unset/blank →
        # expected_secret is falsy → this whole internal branch is unreachable
        # and the request falls through to the JWT / public-prefix checks.
        # hmac.compare_digest = constant-time compare (mirrors the OTA
        # admin-token gate). prod + test .env.prod both set INTERNAL_API_SECRET
        # (verified 2026-07-08), so fail-closed breaks no live Java→Python call;
        # a missing secret is a misconfiguration that MUST fail closed, never
        # silently accept a public constant.
        internal_secret = headers.get("x-internal-secret", "")
        expected_secret = os.environ.get("INTERNAL_API_SECRET") or ""
        # Printing uses the forwarded JWT to retain tenant and platform identity.
        # The limiter can still use the service credential after JWT authentication.
        if (
            not path.startswith("/api/printing/")
            and expected_secret
            and internal_secret
            and hmac.compare_digest(
                internal_secret.encode("utf-8"),
                expected_secret.encode("utf-8"),
            )
        ):
            if "state" not in scope:
                scope["state"] = {}
            internal_factory = _bounded_internal_identity(headers, "x-factory-id")
            scope["state"]["factory_id"] = internal_factory
            scope["state"]["user_id"] = _bounded_internal_identity(
                headers, "x-user-id"
            )
            scope["state"]["auth_method"] = "internal"
            scope["state"]["business_type"] = _bounded_internal_identity(
                headers, "x-business-type"
            )
            # May 29 2026: forward the originating user's role so RBAC money-strip
            # (_apply_rbac_strip) respects price-view permission on internal
            # Java→Python calls. Absent header → None → money stripped (safe
            # default). Java GoldFinanceClient sets X-User-Role from the request
            # SecurityContext. Fixes 总营收 ¥0 on restaurant dashboards (the Java
            # dashboard build called finance-summary with no role → all money nulled).
            scope["state"]["role"] = _bounded_internal_identity(
                headers, "x-user-role"
            )
            try:
                from smartbi.tenant_ctx import set_factory_id, reset_factory_id
                tenant_token = set_factory_id(internal_factory)
            except Exception:
                tenant_token = None
            # 外发脱敏的工厂 (Steve 2026-10-29): 以前内部分支从不设 _llm_factory, Java 带了 X-Factory-Id 的调用也按
            # 「没有工厂」原名发出。带了就按那家; 没带 (Java 内部调用不针对某一家) 就按所有工厂的保密产品名脱敏。
            llm_token = egress_token = None
            try:
                from common.llm_metrics import _llm_factory
                from common.llm_client import _egress_all_factories
                if internal_factory and internal_factory.strip().upper() != "PLATFORM":
                    llm_token = _llm_factory.set(internal_factory)
                else:
                    egress_token = _egress_all_factories.set(True)
            except Exception:
                pass
            try:
                await self.app(scope, receive, send)
            finally:
                if tenant_token is not None:
                    try:
                        reset_factory_id(tenant_token)
                    except Exception:
                        pass
                try:
                    if llm_token is not None:
                        from common.llm_metrics import _llm_factory
                        _llm_factory.reset(llm_token)
                    if egress_token is not None:
                        from common.llm_client import _egress_all_factories
                        _egress_all_factories.reset(egress_token)
                except Exception:
                    pass
            return

        # An internal-only route must not fall through into PUBLIC_PREFIXES when
        # the secret is missing, blank, incorrect, or the server is misconfigured
        # without INTERNAL_API_SECRET. Return one indistinguishable response so
        # callers cannot use the status/body as a secret-validity oracle.
        if path in INTERNAL_ONLY_PATHS or any(
            path == prefix or path.startswith(f"{prefix}/")
            for prefix in INTERNAL_ONLY_PREFIXES
        ):
            await self._send_json_response(send, 401, {
                "success": False,
                "message": "Internal authentication required",
                "code": "INTERNAL_AUTH_REQUIRED",
            })
            return

        # Disabling general JWT auth must never disable the exact internal-only
        # route gate above. All other routes retain the historical disabled-mode
        # behavior.
        if not self.enabled:
            await self.app(scope, receive, send)
            return

        # Skip public paths after the internal identity branch so a legitimate
        # Java call still receives tenant context even on a public endpoint.
        if path in PUBLIC_PATHS:
            await self.app(scope, receive, send)
            return

        # The workbook stream requires authentication before multipart parsing.
        workbook_stream = path.rstrip("/") == "/api/excel/analyze-workbook-stream"
        if not workbook_stream and any(
            path.startswith(prefix) for prefix in PUBLIC_PREFIXES
        ):
            await self._run_public(scope, receive, send, headers, path)
            return

        # Extract Bearer token
        auth_header = headers.get("authorization", "")
        if not auth_header.startswith("Bearer "):
            if is_smartbi_java_envelope_path(path):
                # Issue #530: 3 SmartBI analysis endpoints emit Java-mirrored
                # 188B envelope so customer frontend axios interceptor sees a
                # uniform shape across Python and Java upstreams.
                await self._send_smartbi_unauthorized(send)
            else:
                await self._send_json_response(send, 401, {
                    "success": False,
                    "message": "Missing or invalid Authorization header",
                    "code": "UNAUTHORIZED",
                })
            return

        token = auth_header[7:]  # Strip "Bearer "

        # Verify JWT
        try:
            claims = self._verify_token(token, method=scope.get("method"))
        except _ForbiddenViewWrite:
            await self._send_json_response(send, 403, {
                "success": False,
                "message": "Platform view is read-only",
                "code": "PLATFORM_VIEW_SCOPE_REQUIRED",
            })
            return
        if claims is None:
            if is_smartbi_java_envelope_path(path):
                await self._send_smartbi_unauthorized(send)
            else:
                await self._send_json_response(send, 401, {
                    "success": False,
                    "message": "Invalid or expired token",
                    "code": "TOKEN_INVALID",
                })
            return

        factory_id = claims.get("factoryId")
        if factory_id is not None and not isinstance(factory_id, str):
            await self._send_json_response(send, 400, {
                "success": False,
                "data": None,
                "message": "factoryId claim must be a string",
                "code": "INVALID_FACTORY_ID",
            })
            return

        # Inject claims into scope state for downstream access via request.state
        if "state" not in scope:
            scope["state"] = {}
        scope["state"]["factory_id"] = factory_id
        scope["state"]["user_id"] = claims.get("userId")
        scope["state"]["username"] = claims.get("sub")
        scope["state"]["role"] = claims.get("role")
        scope["state"]["auth_method"] = "jwt"
        if workbook_stream:
            from smartbi.services.ai_levels import enrollments
            from smartbi.tenant_ctx import is_real_factory
            if is_real_factory(factory_id) and factory_id in enrollments.factories:
                scope["state"]["ai_verified_factory"] = factory_id
        scope["state"]["platform_view_marker"] = any(
            key in claims for key in _FACTORY_VIEW_MARKERS
        )
        # Mirror Java's explicit platform actor namespace after verifying the signature.
        # Factory roles, the platform-view target, and internal headers cannot set this identity.
        user_id = claims.get("userId")
        scope["state"]["verified_platform_actor"] = (
            factory_id == "PLATFORM" and claims.get("actorType") == "PLATFORM_ADMIN"
            and type(user_id) is int and user_id > 0
            and "exp" in claims and claims.get("type") != "refresh"
        )
        verified_platform = scope["state"]["verified_platform_actor"]
        platform_view = scope["state"]["platform_view_marker"]
        if platform_view:
            target = _verified_platform_view_target(claims) if verified_platform else None
            if not target or scope.get("method") != "GET" or not any(
                path == prefix + target for prefix in _FACTORY_VIEW_READ_PREFIXES
            ):
                await self._send_json_response(send, 403, {
                    "success": False,
                    "message": "Platform view requires its signed factory and a read route",
                    "code": "PLATFORM_VIEW_SCOPE_REQUIRED",
                })
                return
            scope["state"]["verified_platform_view_target"] = target

        # ---- Demo-tenant containment (defense-in-depth chokepoint) ----------
        # See DEMO_FACTORY_IDS note. Only JWT-authenticated demo tokens reach
        # here (internal-secret Java calls returned earlier and are trusted).
        if factory_id in DEMO_FACTORY_IDS:
            # (a) no cross-tenant: a factory_id/factoryId in the query differing
            #     from the token's own factory -> 403.
            try:
                from urllib.parse import parse_qs
                _qs = parse_qs(scope.get("query_string", b"").decode("latin-1"))
                _foreign = any(
                    v and v != factory_id
                    for k in ("factory_id", "factoryId")
                    for v in _qs.get(k, [])
                )
            except Exception:
                _foreign = False
            if _foreign:
                await self._send_json_response(send, 403, {
                    "success": False, "code": "DEMO_TENANT_SCOPE",
                    "message": "演示账号只能访问本演示租户的数据",
                })
                return
            # (b) read-only except the read-analysis allowlist (blocks the
            #     ETL-trigger / sku-form / monthly-purchase write IDORs).
            _method = scope.get("method", "GET")
            if _method not in ("GET", "HEAD", "OPTIONS") and not any(
                path.startswith(p) for p in DEMO_WRITE_ALLOW_PREFIXES
            ) and not any(
                path.endswith(s) for s in DEMO_WRITE_ALLOW_SUFFIXES
            ):
                await self._send_json_response(send, 403, {
                    "success": False, "code": "DEMO_READ_ONLY",
                    "message": "演示账号为只读，无法执行该写操作",
                })
                return

        # Propagate factory_id to contextvars:
        #  (1) llm_metrics _llm_factory — LLM usage rows tagged with factory
        #  (2) tenant_ctx current_factory_id — asyncpg pool setup callback
        #      reads this to SET app.factory_id on every borrowed connection
        #      (RLS policies key off this; see smartbi/tenant_ctx.py)
        try:
            from common.llm_metrics import _llm_factory
            # 平台账号 token 里的 PLATFORM 照常记进用量行; 外发脱敏不把它当工厂
            # (common.llm_client._egress_factory: 没有工厂 → 外发拒绝, 2026-10-29)
            llm_token = _llm_factory.set(factory_id)
        except Exception:
            llm_token = None
        platform_token = None
        if factory_id and factory_id.strip().upper() == "PLATFORM":
            try:
                from common.llm_client import _egress_platform_caller
                platform_token = _egress_platform_caller.set(True)  # 只影响拒绝说明 (复审 M2)
            except Exception:
                platform_token = None
        try:
            from smartbi.tenant_ctx import set_factory_id, reset_factory_id
            tenant_token = set_factory_id(factory_id)
        except Exception:
            tenant_token = None
        # A tenant-free SQLAlchemy checkout requires the signed platform actor
        # namespace. A factory-view token can only bind its signed target at a
        # route that explicitly accepts it.
        platform_db_scope = None
        if verified_platform and not platform_view:
            from smartbi.tenant_ctx import cross_tenant_scope
            platform_db_scope = cross_tenant_scope(f"verified platform JWT request {path}")
            platform_db_scope.__enter__()
        try:
            await self.app(scope, receive, send)
        finally:
            if platform_db_scope is not None:
                platform_db_scope.__exit__(None, None, None)
            if llm_token is not None:
                try:
                    from common.llm_metrics import _llm_factory
                    _llm_factory.reset(llm_token)
                except Exception:
                    pass
            if platform_token is not None:
                try:
                    from common.llm_client import _egress_platform_caller
                    _egress_platform_caller.reset(platform_token)
                except Exception:
                    pass
            if tenant_token is not None:
                try:
                    from smartbi.tenant_ctx import reset_factory_id
                    reset_factory_id(tenant_token)
                except Exception:
                    pass
        return

    async def _run_public(self, scope: Scope, receive: Receive, send: Send,
                          headers: dict, path: str) -> None:
        """公开前缀: 不要求登录 (没带 / 验不过的 Bearer 照旧放行, 不新增 401)。

        2026-10-29 (复审 H3): 以前公开前缀完全不看 Bearer, 登录了的工厂用户调 /api/insight/*、
        /api/food-kb/manual-chat* 时外发脱敏拿不到工厂 —— 现在没有工厂就拒绝外发, 这些请求会被拒。
        带了能验过的 Bearer: 按 token 的工厂设外发脱敏工厂 (_llm_factory) 和 RLS 租户 (PLATFORM 不算工厂)。
        操作手册问答 (ALL_FACTORIES_EGRESS_PREFIXES) 的内容是产品手册、不是某一家工厂的数据: 没有工厂时按
        所有工厂的保密产品名脱敏, 不拒绝。SmartBI 洞察也使用已验证工厂与角色隔离持久缓存。"""
        factory_id = None
        platform_caller = False
        auth_header = headers.get("authorization", "")
        if auth_header.startswith("Bearer "):
            claims = self._verify_token(auth_header[7:])
            if claims and not any(key in claims for key in _FACTORY_VIEW_MARKERS):
                raw = claims.get("factoryId")
                if isinstance(raw, str) and raw.strip() and raw.strip().upper() != "PLATFORM":
                    factory_id = raw
                    from smartbi.services.ai_levels import enrollments, route_template
                    from smartbi.services.ai_level_routes import ROUTES
                    enrolled = factory_id in enrollments.factories
                    if enrolled:
                        scope.setdefault("state", {})["ai_verified_factory"] = factory_id
                    if (enrolled and route_template(scope) in ROUTES) or path.startswith("/api/insight/") or path in {
                        "/api/excel/detect-regions",
                        "/api/excel/detect-header",
                        "/api/excel/preview",
                        "/api/excel/auto-parse",
                        "/api/excel/smart-parse",
                        "/api/excel/analyze-structure",
                        "/api/excel/smart-analyze",
                        "/api/excel/analyze-workbook",
                        "/api/excel/uploads",
                        "/api/excel/list-sheets",
                        "/api/excel/analyze-sheets",
                        "/api/excel/extract-context",
                        "/api/excel/export",
                        "/api/excel/export/json",
                        "/api/excel/export/markdown",
                        "/api/excel/export/csv",
                        "/api/excel/export/metadata",
                        "/api/excel/export/batch",
                        "/api/excel/raw-export",
                        "/api/excel/raw-export/all-sheets",
                        "/api/excel/export/validate",
                        "/api/excel/export/validate-fix",
                        "/api/excel/export/batch/validate",
                    }:
                        scope.setdefault("state", {}).update(
                            factory_id=factory_id, role=claims.get("role"),
                            user_id=claims.get("userId"), auth_method="jwt",
                        )
                elif isinstance(raw, str) and raw.strip().upper() == "PLATFORM":
                    platform_caller = True
        llm_token = all_token = tenant_token = platform_token = None
        try:
            from common.llm_metrics import _llm_factory
            from common.llm_client import _egress_all_factories, _egress_platform_caller
            if platform_caller:
                # 平台账号: 外发照样按「没有工厂」拒绝, 只是拒绝说明讲清楚是平台账号 (复审 M2)
                platform_token = _egress_platform_caller.set(True)
            if factory_id:
                llm_token = _llm_factory.set(factory_id)
            if any(path.startswith(p) for p in ALL_FACTORIES_EGRESS_PREFIXES):
                all_token = _egress_all_factories.set(True)
        except Exception:
            pass
        if factory_id:
            try:
                from smartbi.tenant_ctx import set_factory_id
                tenant_token = set_factory_id(factory_id)
            except Exception:
                tenant_token = None
        try:
            await self.app(scope, receive, send)
        finally:
            try:
                if llm_token is not None:
                    from common.llm_metrics import _llm_factory
                    _llm_factory.reset(llm_token)
                if all_token is not None:
                    from common.llm_client import _egress_all_factories
                    _egress_all_factories.reset(all_token)
                if platform_token is not None:
                    from common.llm_client import _egress_platform_caller
                    _egress_platform_caller.reset(platform_token)
                if tenant_token is not None:
                    from smartbi.tenant_ctx import reset_factory_id
                    reset_factory_id(tenant_token)
            except Exception:
                pass

    def _verify_token(self, token: str, *, method: Optional[str] = None) -> Optional[dict]:
        """Verify JWT token and return claims, or None if invalid."""
        if self.jwt_secret is None:
            logger.error("JWT verification rejected: JWT secret is not configured")
            return None
        try:
            try:
                payload = pyjwt.decode(token, self.jwt_secret, algorithms=["HS256"])
            except pyjwt.InvalidSignatureError:
                payload = pyjwt.decode(token, self.factory_view_key, algorithms=["HS256"])
                if payload.get("platformFactoryView") is not True:
                    return None
            else:
                if any(key in payload for key in _FACTORY_VIEW_MARKERS):
                    # Never grant view access on the ordinary key. Distinguish
                    # a forbidden write from invalid credentials before dispatch.
                    if (method in ("POST", "PUT", "PATCH", "DELETE")
                            and payload.get("type") != REFRESH_TOKEN_TYPE):
                        raise _ForbiddenViewWrite
                    return None
            # 续期令牌 (7 天, 没有 factoryId / role) 只能换新的访问令牌, 不能当访问令牌用 —— 与 Java 侧
            # JwtUtil.isRefreshToken 同一判据。
            if payload.get("type") == REFRESH_TOKEN_TYPE:
                logger.warning("JWT verification rejected: refresh token used as access token")
                return None
            return payload
        except pyjwt.ExpiredSignatureError:
            logger.warning("JWT token expired")
            return None
        except pyjwt.InvalidTokenError as e:
            logger.warning(f"JWT verification failed: {e}")
            return None

    @staticmethod
    async def _send_json_response(send: Send, status_code: int, body: dict):
        """Send a JSON error response directly via ASGI."""
        body_bytes = json.dumps(body).encode("utf-8")
        await send({
            "type": "http.response.start",
            "status": status_code,
            "headers": [
                [b"content-type", b"application/json"],
                [b"access-control-allow-origin", b"*"],
            ],
        })
        await send({
            "type": "http.response.body",
            "body": body_bytes,
        })

    @staticmethod
    async def _send_smartbi_unauthorized(send: Send):
        """Send the Java-mirrored 188-byte 401 envelope (issue #530).

        Compact separators + ensure_ascii=False so the on-wire bytes match
        Jackson's default output (no inter-token spaces, raw UTF-8 Chinese).
        Content-type advertises UTF-8 charset for clients that key off it.
        """
        body_bytes = json.dumps(
            build_unauthorized_body(),
            separators=(",", ":"),
            ensure_ascii=False,
        ).encode("utf-8")
        await send({
            "type": "http.response.start",
            "status": 401,
            "headers": [
                [b"content-type", b"application/json; charset=utf-8"],
                [b"access-control-allow-origin", b"*"],
            ],
        })
        await send({
            "type": "http.response.body",
            "body": body_bytes,
        })


def get_factory_id_from_request(request: Request) -> Optional[str]:
    """Helper to extract factory_id from request state (set by middleware)."""
    return getattr(request.state, "factory_id", None)
