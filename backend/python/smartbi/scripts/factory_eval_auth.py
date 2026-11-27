"""工厂 AI 评测（读/写电池）的登录：用租户自己的账号，不用免密 demo-login。

🔴 2026-08-18 起这两道电池每天 04:40 在 `/auth/demo-login?tenant=factory` 上吃 403
   （`cretas.demo.enabled` 默认值 08-17 由 true 改成 false，prod 无覆盖 ⇒ 入口关闭，
   Java 抛 BusinessException(403, "演示模式未开启")）。电池没有捕获，直接 traceback、
   rc=1，和「断言失败」混在一起，78 天没读数。

⛔ 不把 `CRETAS_DEMO_ENABLED` 打开：demo-login 在 JwtAuthInterceptor 免鉴权白名单里，
   开了就是免密入口（见 application.properties 的 2026-08-17 注释）。
⛔ 目标租户不再是 DEMO_FACTORY2（租户收敛后已不存在），改为 F006「六膳门食品科技」——
   团队自己的测试/演示租户。⚠️ LIUSHANMEN 是真客户，评测账号必须指向 F006。

凭证只从环境变量取。viewer 使用 FACTORY_EVAL_USERNAME / FACTORY_EVAL_PASSWORD；
预览评测使用由私有 .env.test 注入的 FACTORY_EVAL_PREVIEW_USERNAME / FACTORY_EVAL_PREVIEW_PASSWORD。
缺了或登录失败返回 None，
调用方按「没量到」退 2，⛔ 不回落到任何免密路径。
"""
from __future__ import annotations

import os
import random
import string
import urllib.error
from typing import Any, Callable, Dict, Optional

from smartbi.scripts.factory_eval_http import FACTORY_ID, Unmeasured


def factory_login(base: str, post_json: Callable[..., Dict[str, Any]], *,
                  preview: bool = False) -> Optional[Dict[str, str]]:
    """返回 Authorization 头；任何一步没成功都打印原因并返回 None（调用方退 2）。"""
    prefix = "FACTORY_EVAL_PREVIEW" if preview else "FACTORY_EVAL"
    username = os.environ.get(f"{prefix}_USERNAME", "").strip()
    password = os.environ.get(f"{prefix}_PASSWORD", "")
    if not username or not password:
        print(f"NOT-MEASURED: 缺少 {prefix}_USERNAME / {prefix}_PASSWORD")
        return None
    if preview and username.casefold() == os.environ.get("FACTORY_EVAL_USERNAME", "").strip().casefold():
        print("NOT-MEASURED: 预览评测与 viewer 必须使用独立账号")
        return None
    tail = "".join(random.choices(string.ascii_lowercase + string.digits, k=8))
    try:
        login = post_json(f"{base}/api/mobile/auth/unified-login", {
            "username": username,
            "password": password,
            "deviceInfo": {"deviceId": f"feval-device-{tail}", "deviceModel": "regression-eval",
                           "platform": "android", "osVersion": "1"},
        })
    except urllib.error.HTTPError as exc:
        print(f"NOT-MEASURED: {prefix} 登录被拒 HTTP {exc.code}")
        return None
    except Unmeasured as exc:
        print(f"NOT-MEASURED: {prefix} 登录未取得读数 ({exc})")
        return None
    except Exception as exc:  # noqa: BLE001
        print(f"NOT-MEASURED: {prefix} 登录请求失败 ({type(exc).__name__})")
        return None
    data = login.get("data") if isinstance(login, dict) else None
    if not isinstance(data, dict) or login.get("success") is False:
        print(f"NOT-MEASURED: {prefix} 登录失败或缺少登录数据")
        return None
    tokens = data.get("tokens")
    token = data.get("token") or (tokens.get("token") if isinstance(tokens, dict) else None)
    if not isinstance(token, str) or not token.strip():
        print(f"NOT-MEASURED: {prefix} 登录未返回令牌")
        return None
    if data.get("factoryId") != FACTORY_ID:
        # 登进了别的租户 = 后面断言全部量错了对象; 宁可停下。
        print(f"NOT-MEASURED: {prefix} 登录租户不匹配 {FACTORY_ID}")
        return None
    actual_username = data.get("username")
    if not isinstance(actual_username, str) or actual_username.casefold() != username.casefold():
        print(f"NOT-MEASURED: {prefix} 登录身份不匹配")
        return None
    if preview:
        levels = data.get("modulePermissions")
        # V20261119_88 declares production:read_write OR system:read_write
        # on PRODUCT_CREATE_FLYWHEEL. Require a scoped grant for this fixture.
        if (not isinstance(levels, dict) or "*" in levels
                or not any(levels.get(module) == "rw" for module in ("production", "system"))):
            print("NOT-MEASURED: F006 预览评测账号缺少所需的模块写权限")
            return None
    elif str(data.get("role")).casefold() != "viewer":
        print("NOT-MEASURED: F006 基础评测账号必须为 viewer")
        return None
    return {"Authorization": f"Bearer {token}"}
