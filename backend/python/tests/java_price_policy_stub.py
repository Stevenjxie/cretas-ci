"""按 spec 严格作答的 Java 金额权限桩 (/api/internal/permissions/insight-price-view)。

新测试用它, 不要再手写「谁问都给同一个答案」的桩 (B715: 路由问错了 spec, 测试照样绿)。

    policy = install_price_policy(monkeypatch, {"UPLOAD": False})
    ...  # 走真实路由
    assert policy.asked == ["UPLOAD"]

没声明的 spec 一律当测试失败 (AssertionError), 不给默认答案: 路由问了别的 spec 当场就红。
"""
from __future__ import annotations

from typing import Dict, List, Optional

import httpx
from httpx import AsyncClient as _RealAsyncClient  # 取在任何 monkeypatch 之前

PATH = "/api/internal/permissions/insight-price-view"
SPECS = ("SALES_OR_FINANCE", "UPLOAD", "PURCHASE", "AR_AP")


class PricePolicy:
    def __init__(self, grants: Dict[str, Optional[bool]], identity: Optional[Dict[str, str]] = None):
        unknown = set(grants) - set(SPECS)
        assert not unknown, f"unknown spec in grants: {sorted(unknown)}"
        self.grants = dict(grants)
        self.identity = identity
        self.asked: List[str] = []

    def handle(self, request: httpx.Request) -> httpx.Response:
        assert request.url.path == PATH, request.url.path
        params = dict(request.url.params)
        spec = params.pop("spec", "SALES_OR_FINANCE")
        self.asked.append(spec)
        if self.identity is not None:
            assert params == self.identity, params
        assert spec in self.grants, (
            f"route asked Java for spec={spec}, but the test only declared {sorted(self.grants)}")
        grant = self.grants[spec]
        if grant is None:  # 声明为「Java 答不上来」
            return httpx.Response(503)
        return httpx.Response(200, headers={"X-Insight-Price-Spec": spec},
                              json={"success": True, "data": {"allowed": grant}})


def install_price_policy(monkeypatch, grants: Dict[str, Optional[bool]],
                         identity: Optional[Dict[str, str]] = None) -> PricePolicy:
    from smartbi.services import insight_price_visibility

    policy = PricePolicy(grants, identity)
    monkeypatch.setenv("JAVA_API_BASE_URL", "http://127.0.0.1:10010")
    monkeypatch.setenv("INTERNAL_API_SECRET", "synthetic-price-policy-key")
    transport = httpx.MockTransport(policy.handle)
    monkeypatch.setattr(insight_price_visibility.httpx, "AsyncClient",
                        lambda **kwargs: _RealAsyncClient(transport=transport, **kwargs))
    return policy
