"""HTTP and response evidence for the F006 evaluation batteries."""
from __future__ import annotations

import http.client
import json
import re
import time
import urllib.error
import urllib.request

FACTORY_ID = "F006"


class Unmeasured(ValueError):
    """The evaluator could not obtain a usable measurement."""


_SECRET_FIELD = re.compile(
    r'("(?:[\w-]*token|password|authorization)"\s*:\s*)"(?:[^"\\]|\\.)*"', re.I
)


def post_json(url, payload, headers=None, timeout=240, *, evidence=None):
    request = urllib.request.Request(
        url, data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json", **(headers or {})}, method="POST",
    )
    for attempt in (1, 2):
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                status, body = response.status, response.read()
        except urllib.error.HTTPError as exc:
            with exc:
                if evidence is not None:
                    evidence(exc.code, exc.read())
            raise Unmeasured(f"HTTP {exc.code}") from exc
        except (OSError, http.client.HTTPException) as exc:
            if attempt == 2:
                raise Unmeasured(f"传输失败: {type(exc).__name__}") from exc
            time.sleep(20)
        else:
            if evidence is not None:
                evidence(status, body)
            try:
                return json.loads(body.decode("utf-8"))
            except ValueError as exc:
                raise Unmeasured("响应不是有效的 UTF-8 JSON") from exc


def execute(base, auth, payload, post=post_json, *, allow_empty_failure=False):
    """Log each response before decoding, including refusals and clarification turns."""
    def evidence(status, body):
        raw = body.decode("utf-8", errors="backslashreplace")
        safe = _SECRET_FIELD.sub(r'\1"[REDACTED]"', raw)
        bearer = auth.get("Authorization", "").removeprefix("Bearer ")
        if bearer:
            safe = safe.replace(bearer, "[REDACTED]")
        print(f"[{payload['sessionId']}] HTTP {status} response:\n{safe}")

    envelope = post(f"{base}/api/mobile/{FACTORY_ID}/ai-intents/execute", payload,
                    headers=auth, evidence=evidence)
    if not isinstance(envelope, dict) or type(envelope.get("success")) is not bool:
        raise Unmeasured("响应缺少有效的 success/data 封装")
    data = envelope.get("data")
    if isinstance(data, dict) and data:
        return envelope
    code, message = envelope.get("code"), envelope.get("message")
    if (allow_empty_failure and not envelope["success"] and data is None
            and type(code) is int and 400 <= code < 600
            and isinstance(message, str) and message.strip()):
        return envelope
    raise Unmeasured("响应缺少有效的 success/data 封装")


def business_problems(envelope):
    if not envelope["success"]:
        data = envelope.get("data")
        status = data.get("status") if data is not None else None
        return [f"业务未成功: code={envelope.get('code')}, status={status}"]
    return []
