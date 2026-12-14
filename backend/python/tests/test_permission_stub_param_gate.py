"""闸: 测试里的 Java 权限桩不许「不看参数、谁问都给同一个答案」(FABLE-AI-RECURRING-1214 第 3 项)。

判据与出口清单见 tests/permission_stub_audit.py。存量盲桩登记在 permission_stub_baseline.json, 只许减少:
新增一个就红; 修掉一个后跑 ``python tests/permission_stub_audit.py --write-baseline`` 把登记数降下来。
"""
import json
import types
from pathlib import Path

import pytest

from tests import permission_stub_audit as audit
from tests.java_price_policy_stub import PricePolicy, install_price_policy

ROOT = Path(__file__).resolve().parents[1]
BASELINE = Path(__file__).with_name("permission_stub_baseline.json")

# B715 修前 tests/test_live_insight_price_permission.py 里的桩, 原样 (两个 spec 同一个答案)。
B715_BLIND_STUB = '''
def check(request):
    assert request.url.path == "/api/internal/permissions/insight-price-view"
    params = dict(request.url.params)
    spec = params.pop("spec", "SALES_OR_FINANCE")
    assert spec in {"UPLOAD", "SALES_OR_FINANCE"}
    policy.calls.append(params)
    return httpx.Response(200, headers={"X-Insight-Price-Spec": spec},
                          json={"success": True, "data": {"allowed": policy.allowed}})
'''


def kinds(source):
    return [f.kind for f in audit.audit_source(source, "x.py")]


def test_no_new_parameter_blind_permission_stub():
    found = audit.audit_tree(ROOT)
    current = audit.counts(found)
    allowed = json.loads(BASELINE.read_text(encoding="utf-8"))
    # 必然发生: 仪器真的扫到了桩 (扫到 0 个 = 没量到, 不是没问题)
    scanned = [p for p in audit.test_files(ROOT)
               if any(t in p.read_text(encoding="utf-8") for t in (*audit.ENDPOINTS, *audit.SPEC_FUNCTIONS, *audit.WRAPPERS))]
    assert len(scanned) >= 20, f"only {len(scanned)} test files mention a Java permission decision; scanner broken?"
    over = {key: (count, allowed.get(key, 0)) for key, count in current.items() if count > allowed.get(key, 0)}
    detail = "\n".join(f"  {f.kind} {f.path}:{f.line} {f.detail}" for f in found if f.key() in over)
    assert not over, (
        "新增了不看判别参数的 Java 权限桩 (现有数, 登记数): %s\n%s\n"
        "改用 tests/java_price_policy_stub.install_price_policy, 或让替身按 spec/codes 分支。" % (over, detail))


def test_b715_stub_shape_is_flagged():
    assert kinds(B715_BLIND_STUB) == ["http"]


@pytest.mark.parametrize("body", [
    'grant = {"UPLOAD": policy.upload, "SALES_OR_FINANCE": policy.allowed}[spec]',   # 每个 spec 各有答案
    'assert spec == "UPLOAD"\n    grant = policy.allowed',                            # 只接受一个 spec
    'grant = policy.upload if spec == "UPLOAD" else policy.allowed',
    'policy.asked.append(spec)\n    grant = policy.allowed',                          # 记下来由正文断言
])
def test_spec_aware_http_stubs_pass(body):
    source = f'''
def check(request):
    assert request.url.path == "/api/internal/permissions/insight-price-view"
    spec = dict(request.url.params).get("spec", "SALES_OR_FINANCE")
    {body}
    return grant
'''
    assert kinds(source) == []


def test_exact_params_assertion_counts_as_strict():
    source = '''
def price_policy(request):
    assert request.url.path == "/api/internal/permissions/insight-price-view"
    assert dict(request.url.params) == {"factoryId": F, "userId": "42", "role": "finance_manager"}
    return ok
'''
    assert kinds(source) == []


@pytest.mark.parametrize("name,stub,expected", [
    ("can_view_insight_prices_for_spec", "async def stub(request, spec):\n    return True", ["spec_fn"]),
    ("can_view_insight_prices_for_spec", "async def stub(request, spec):\n    assert spec in {'PURCHASE', 'AR_AP'}\n    return True", ["spec_fn"]),
    ("can_view_insight_prices_for_spec", "async def stub(request, spec):\n    return request.state.role == 'finance_manager'", ["spec_fn"]),
    ("can_view_insight_prices_for_spec", "async def stub(request, spec):\n    return spec == 'PURCHASE'", []),
    ("can_view_insight_prices_for_spec", "async def stub(request, spec):\n    assert (request.state.user_id, spec) == (19, 'PURCHASE')\n    return True", []),
    ("insight_price_grant_for_spec", "async def stub(request, spec):\n    seen.append(spec)\n    return None", []),
    ("insight_price_grant_for_spec", "async def stub(_request, _spec):\n    raise AssertionError('must not ask')", []),
    ("_java_user_has_any_permission", "async def stub(*_args):\n    return True", ["spec_fn"]),
    ("_java_user_has_any_permission", "async def stub(factory, user, codes):\n    return 'procurement:read' in codes", []),
    ("_java_user_has_any_permission", "async def stub(factory, user, codes):\n    checked.append((factory, user, codes))\n    return False", []),
    ("can_view_insight_prices", "async def stub(request):\n    return False", ["wrapper"]),
    ("can_view_upload_prices", "async def stub(request):\n    return False", ["wrapper"]),
])
def test_function_level_stubs(name, stub, expected):
    source = f"{stub}\n\ndef test_x(monkeypatch):\n    monkeypatch.setattr(module, '{name}', stub)\n"
    assert kinds(source) == expected
    dotted = f"{stub}\n\ndef test_x(monkeypatch):\n    monkeypatch.setattr('smartbi.services.insight_price_visibility.{name}', stub)\n"
    assert kinds(dotted) == expected


def test_constant_mock_is_blind():
    source = "def test_x(monkeypatch):\n    monkeypatch.setattr(m, 'can_view_insight_prices_for_spec', AsyncMock(return_value=True))\n"
    assert kinds(source) == ["spec_fn"]


def test_same_named_stubs_resolve_to_the_nearest_definition():
    source = '''
def test_a(monkeypatch):
    async def permission(factory, user, codes):
        checked.append(codes)
        return False
    monkeypatch.setattr(cc, "_java_user_has_any_permission", permission)

def test_b(monkeypatch):
    async def permission(*_args):
        return False
    monkeypatch.setattr(cc, "_java_user_has_any_permission", permission)
'''
    found = audit.audit_source(source, "x.py")
    assert [(f.kind, f.line) for f in found] == [("spec_fn", 11)]


@pytest.mark.asyncio
async def test_strict_policy_stub_fails_on_an_undeclared_spec(monkeypatch):
    """B715 的形状走一遍真实客户端: 路由该问 UPLOAD 却问了默认 spec —— 严格桩当场红, 盲桩是绿的。"""
    from smartbi.services import insight_price_visibility as visibility

    request = types.SimpleNamespace(state=types.SimpleNamespace(
        auth_method="jwt", factory_id="F006", role="viewer", user_id=42, upload_price_scope=False))
    policy = install_price_policy(monkeypatch, {"UPLOAD": False})
    with pytest.raises(AssertionError, match="spec=SALES_OR_FINANCE"):
        await visibility.can_view_insight_prices(request)      # 问错了 (默认 spec)
    assert await visibility.can_view_upload_prices(request) is False
    assert policy.asked == ["SALES_OR_FINANCE", "UPLOAD"]

    granted = install_price_policy(monkeypatch, {"UPLOAD": True, "SALES_OR_FINANCE": False})
    assert await visibility.can_view_upload_prices(request) is True
    assert await visibility.can_view_insight_prices(request) is False
    assert granted.asked == ["UPLOAD", "SALES_OR_FINANCE"]


def test_policy_rejects_unknown_spec_names():
    with pytest.raises(AssertionError):
        PricePolicy({"UPLOADS": True})
